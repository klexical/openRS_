package com.openrs.dash.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.max

/**
 * Acceleration timer using CAN speed (0x130, ~100 Hz). Every run times four marks (#469): 0-60 mph, 0-100 km/h,
 * 0-100 mph and 0-200 km/h (100-200 km/h is the difference of the two km/h marks). PERF shows the speed unit's pair.
 *
 * State machine: IDLE → ARMED → RUNNING → FINISHED
 *
 * CAN speed is more accurate than GPS-based timers (Dragy) because it's
 * filtered by the ABS module and updates at ~100 Hz vs 10 Hz GPS.
 *
 * Usage: call [arm] from UI, then feed speed updates via [onSpeedUpdate].
 * The timer starts on the first frame at or above 3 km/h after the car was seen below it (so the time is from
 * 3 km/h, not from rest). A run that reads below 3 km/h again before 60 mph was no launch: the timer goes back to armed
 * and the next launch starts the clock (#746). It finishes at 200 km/h, its last mark. A run that has its 0-60 split
 * finishes earlier with the marks it has reached: by hand ([finishAt60]), once the speed falls [LIFT_KPH] under the
 * run's peak (the driver lifted), or when [MAX_RUN_MS] passes; a mark reached after [MAX_RUN_MS] is not a time. A run
 * with no split is abandoned after [MAX_RUN_MS].
 *
 * [arm], [cancel], [finishAt60], [resetSession] (main thread) and [onSpeedUpdate] (the frame path) hold one lock, so
 * a run is finished by exactly one of them and saved once.
 */
object PerformanceTimer {

    enum class State { IDLE, ARMED, RUNNING, FINISHED }

    data class TimerResult(
        val zeroTo60Ms: Long,
        val zeroTo100Ms: Long? = null,
        val peakRpm: Double = 0.0,
        /** Peak gauge psi per measurement during the run (#207) — no entry = that source gave no reading. */
        val boostPeaks: Map<BoostSource, Double> = emptyMap(),
        val launchRpm: Double = 0.0,
        /** 0-100 km/h, ms from the start; null = the run never reached it (#469). */
        val zeroTo100KmhMs: Long? = null,
        /** 0-200 km/h, ms from the start; with [zeroTo100KmhMs] it gives 100-200 km/h (#469). */
        val zeroTo200KmhMs: Long? = null,
    ) {
        /** 100-200 km/h: the time between the two km/h marks; null unless the run reached both. */
        val hundredTo200KmhMs: Long? get() = if (zeroTo100KmhMs != null && zeroTo200KmhMs != null) zeroTo200KmhMs - zeroTo100KmhMs else null
        /** The peak shown for the run: TIP if it read, else CAN 0x0F8 (the gauge's order), with its source. */
        val shownBoostPeak: Pair<BoostSource, Double>? get() =
            boostPeaks[BoostSource.TIP_033E]?.let { BoostSource.TIP_033E to it }
                ?: boostPeaks[BoostSource.CAN_0F8]?.let { BoostSource.CAN_0F8 to it }
    }

    private val _state = MutableStateFlow(State.IDLE)
    val state = _state.asStateFlow()

    private val _result = MutableStateFlow<TimerResult?>(null)
    val result = _result.asStateFlow()

    private val _elapsedMs = MutableStateFlow(0L)
    val elapsedMs = _elapsedMs.asStateFlow()

    private val _currentSpeedMph = MutableStateFlow(0.0)
    val currentSpeedMph = _currentSpeedMph.asStateFlow()

    // Session bests
    private val _best60Ms = MutableStateFlow<Long?>(null)
    val best60Ms = _best60Ms.asStateFlow()

    private val _best100Ms = MutableStateFlow<Long?>(null)
    val best100Ms = _best100Ms.asStateFlow()

    private val _best100KmhMs = MutableStateFlow<Long?>(null)
    val best100KmhMs = _best100KmhMs.asStateFlow()

    private val _best100To200KmhMs = MutableStateFlow<Long?>(null)
    val best100To200KmhMs = _best100To200KmhMs.asStateFlow()

    @Volatile private var mark100KmhMs: Long? = null
    @Volatile private var mark100MphMs: Long? = null
    @Volatile private var mark200KmhMs: Long? = null
    @Volatile private var trackPeakKph = 0.0

    // Internal run state — @Volatile for memory visibility across CAN
    // processing thread (onSpeedUpdate) and Main thread (arm/cancel).
    @Volatile private var startNanos = 0L
    @Volatile private var trackLaunchRpm = 0.0
    @Volatile private var trackPeakRpm = 0.0
    @Volatile private var trackBoostPeaks: Map<BoostSource, Double> = emptyMap()
    @Volatile private var split60Captured = false
    @Volatile private var split60Ms: Long = 0
    /** Armed and seen below [START_THRESHOLD_KPH] since: the car was at rest, so a faster frame right after is the launch. */
    @Volatile private var seenAtRest = false
    /** [nanoTime] of the latest frame below [START_THRESHOLD_KPH] while armed. */
    @Volatile private var restAtNanos = 0L

    private const val SPEED_60_MPH_KPH = 96.5606
    private const val SPEED_100_MPH_KPH = 160.934
    private const val SPEED_100_KPH = 100.0
    private const val SPEED_200_KPH = 200.0
    /**
     * A run with its 0-60 split finishes by itself once the speed reads this far under the run's peak (#469; before it,
     * below 55 mph, #746): a lift ends the run wherever it happens, and a gear change's dip keeps it open. A chosen value.
     */
    const val LIFT_KPH = 8.0
    private const val ARM_MAX_SPEED_KPH = 5.0
    private const val START_THRESHOLD_KPH = 3.0
    /**
     * A run that has not reached 60 mph after this long is abandoned (#718): it stayed RUNNING for the rest of the
     * connection, and a 60 mph reached minutes later was recorded as a 0-60 time. A run that has its 0-60 split by then
     * finishes with it (#746). A chosen value, several times a real 0-60 mph run.
     */
    const val MAX_RUN_MS = 60_000L
    /**
     * A frame faster than [ARM_MAX_SPEED_KPH] is the launch only when it comes at most this long after a frame at rest
     * (#718). After a longer gap in frames (a link drop while armed) the car's speed at rest is not known to be recent,
     * and the timer disarms as it does when armed while moving. A chosen value: about 50 frames of 0x130.
     */
    const val LAUNCH_GAP_MS = 500L

    /** The run's clock; tests replace it. */
    @Volatile internal var nanoTime: () -> Long = System::nanoTime

    @Synchronized
    fun arm(): Boolean {
        if (_state.value != State.IDLE && _state.value != State.FINISHED) return false
        _result.value = null
        _elapsedMs.value = 0
        startNanos = 0
        trackLaunchRpm = 0.0
        trackPeakRpm = 0.0
        trackBoostPeaks = emptyMap()
        split60Captured = false
        split60Ms = 0
        mark100KmhMs = null; mark100MphMs = null; mark200KmhMs = null; trackPeakKph = 0.0
        seenAtRest = false
        restAtNanos = 0L
        _state.value = State.ARMED
        return true
    }

    @Synchronized
    fun cancel() {
        _state.value = State.IDLE
        _elapsedMs.value = 0
    }

    /**
     * What one speed frame did: the 60 mph split just captured, 100 mph just reached, and [finishedRun] when this frame
     * ended the run with a result (200 km/h, or a run closed with the marks it reached, #746, #469) — the caller saves that run. The
     * run is handed over here, read under the lock: [result] can be cleared by an ARM tap before the caller reads it.
     */
    data class SpeedOutcome(val sixty: Boolean = false, val hundred: Boolean = false, val finishedRun: TimerResult? = null) {
        val finished: Boolean get() = finishedRun != null
    }

    private val NOTHING = SpeedOutcome()

    /** Called on every CAN speed update (~100 Hz from 0x130). */
    @Synchronized
    fun onSpeedUpdate(speedKph: Double, rpm: Double, boost: BoostReading): SpeedOutcome {
        _currentSpeedMph.value = speedKph * 0.621371

        return when (_state.value) {
            State.ARMED -> {
                val now = nanoTime()
                if (speedKph < START_THRESHOLD_KPH) {
                    seenAtRest = true
                    restAtNanos = now
                    return NOTHING
                }
                // A frame above the 3-5 km/h window is the launch only right after a frame at rest: a hard launch can
                // pass the window with no frame in it (#718). Armed while already moving, or frames that resume at speed
                // after a gap, are no clean run: disarm
                val justAtRest = seenAtRest && (now - restAtNanos) / 1_000_000 <= LAUNCH_GAP_MS
                if (speedKph > ARM_MAX_SPEED_KPH && !justAtRest) {
                    cancel()
                    return NOTHING
                }
                startNanos = now
                trackLaunchRpm = rpm
                trackPeakRpm = rpm
                trackBoostPeaks = emptyMap()
                trackBoost(boost)
                _state.value = State.RUNNING
                NOTHING
            }
            State.RUNNING -> {
                val now = nanoTime()
                val elapsed = (now - startNanos) / 1_000_000
                if (!split60Captured) {
                    if (elapsed > MAX_RUN_MS) {                   // never reached 60 mph: abandoned, no result
                        cancel()
                        return NOTHING
                    }
                    if (speedKph < START_THRESHOLD_KPH) {         // back at rest: that was no launch (#746). Armed again,
                        seenAtRest = true                         // and the next launch starts the clock
                        restAtNanos = now
                        _elapsedMs.value = 0
                        _state.value = State.ARMED
                        return NOTHING
                    }
                } else if (speedKph < trackPeakKph - LIFT_KPH || elapsed > MAX_RUN_MS) {
                    // The run has its 0-60 and the driver lifted (#746, #469): it finishes with its marks, without a tap
                    return SpeedOutcome(finishedRun = finishWithSplit())
                }
                _elapsedMs.value = elapsed
                trackPeakRpm = max(trackPeakRpm, rpm)
                trackBoost(boost)

                var sixty = false
                var hundred = false

                // 0-60 split
                if (!split60Captured && speedKph >= SPEED_60_MPH_KPH) {
                    split60Captured = true
                    split60Ms = elapsed
                    sixty = true
                    val cur = _best60Ms.value
                    if (cur == null || elapsed < cur) _best60Ms.value = elapsed
                }

                trackPeakKph = max(trackPeakKph, speedKph)
                if (elapsed <= MAX_RUN_MS) {
                    if (mark100KmhMs == null && speedKph >= SPEED_100_KPH) { mark100KmhMs = elapsed; keepBest(_best100KmhMs, elapsed) }
                    if (mark100MphMs == null && speedKph >= SPEED_100_MPH_KPH) {
                        mark100MphMs = elapsed; hundred = true; keepBest(_best100Ms, elapsed)
                    }
                    if (mark200KmhMs == null && speedKph >= SPEED_200_KPH) {
                        mark200KmhMs = elapsed
                        mark100KmhMs?.let { keepBest(_best100To200KmhMs, elapsed - it) }
                    }
                }
                // The run ends at 200 km/h, its last mark (#469)
                if (mark200KmhMs != null) return SpeedOutcome(sixty, hundred, finishWithSplit())

                SpeedOutcome(sixty, hundred)
            }
            else -> NOTHING
        }
    }

    private fun keepBest(best: MutableStateFlow<Long?>, ms: Long) { if (best.value.let { it == null || ms < it }) best.value = ms }

    /** A reading's own peak; no reading sets nothing (never a 0). */
    private fun trackBoost(b: BoostReading) {
        val psi = b.psi ?: return
        val cur = trackBoostPeaks[b.source]
        if (cur == null || psi > cur) trackBoostPeaks = trackBoostPeaks + (b.source to psi)
    }

    /**
     * Finish the run by hand once it has the speed unit's first mark — 60 mph, or 100 km/h when [kmh] (#469) — with the
     * marks reached so far. True when this call finished the run: the caller saves it then, and only then (a run that
     * closed by itself a moment earlier is already saved, #746).
     */
    @Synchronized
    fun finishAt60(kmh: Boolean = false): Boolean {
        if (_state.value != State.RUNNING || !split60Captured || (kmh && mark100KmhMs == null)) return false
        finishWithSplit()
        return true
    }

    /** The run ends with the marks it has reached and the peaks up to here. */
    private fun finishWithSplit(): TimerResult {
        val run = TimerResult(
            zeroTo60Ms = split60Ms,
            zeroTo100Ms = mark100MphMs,
            peakRpm = trackPeakRpm,
            boostPeaks = trackBoostPeaks,
            launchRpm = trackLaunchRpm,
            zeroTo100KmhMs = mark100KmhMs,
            zeroTo200KmhMs = mark200KmhMs,
        )
        _result.value = run
        _state.value = State.FINISHED
        return run
    }

    /** Reset session bests (called on adapter disconnect). */
    @Synchronized
    fun resetSession() {
        cancel()
        _result.value = null
        _best60Ms.value = null
        _best100Ms.value = null
        _best100KmhMs.value = null
        _best100To200KmhMs.value = null
    }
}
