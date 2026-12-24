package com.openrs.dash.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 0-60 / 0-100 mph performance timer using CAN speed (0x130).
 *
 * State machine: IDLE → ARMED → RUNNING → FINISHED
 *
 * Splits use the first qualifying adapter receipt. Transport delay and sampling intervals limit precision.
 *
 * Usage: call [arm] from UI, then feed speed updates via [onSpeedUpdate].
 * The timer starts on the first frame at or above 3 km/h after the car was seen below it (so the time is from
 * 3 km/h, not from rest). A run that reads below 3 km/h again before 60 mph was no launch: the timer goes back to armed
 * and the next launch starts the clock (#746). It finishes at 100 mph. A run that has its 0-60 split and will not be a
 * 0-100 finishes with that split: by hand ([finishAt60]), once the car is clearly below 60 mph again
 * ([SPLIT_RELEASE_KPH]), or when [MAX_RUN_MS] passes. A run with no split is abandoned after [MAX_RUN_MS].
 *
 * [arm], [cancel], [finishAt60], [resetSession] (main thread) and [onSpeedUpdate] (the frame path) hold one lock, so
 * a run is finished by exactly one of them and saved once.
 */
object PerformanceTimer {

    enum class State { IDLE, ARMED, RUNNING, FINISHED }

    data class TimerResult(
        val zeroTo60Ms: Long,
        val zeroTo100Ms: Long? = null,
        val peakRpm: Double? = null,
        /** Peak gauge psi per measurement during the run (#207) — no entry = that source gave no reading. */
        val boostPeaks: Map<BoostSource, Double> = emptyMap(),
        val launchRpm: Double? = null
    ) {
        /** The peak shown for the run: boost ([BoostSource.MANIFOLD], the gauge's reading) with its source, or none. */
        val shownBoostPeak: Pair<BoostSource, Double>? get() =
            boostPeaks[BoostSource.MANIFOLD]?.let { BoostSource.MANIFOLD to it }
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

    // Internal run state — @Volatile for memory visibility across CAN
    // processing thread (onSpeedUpdate) and Main thread (arm/cancel).
    @Volatile private var startNanos = 0L
    private var armedAtNanos = 0L
    private var lastSpeedNanos = 0L
    private var usingElapsed = false
    private var trackLaunchRpm: Double? = null
    private var trackPeakRpm: Double? = null
    @Volatile private var trackBoostPeaks: Map<BoostSource, Double> = emptyMap()
    @Volatile private var split60Captured = false
    @Volatile private var split60Ms: Long = 0
    /** Armed and seen below [START_THRESHOLD_KPH] since: the car was at rest, so a faster frame right after is the launch. */
    @Volatile private var seenAtRest = false
    /** Receipt time of the latest frame below [START_THRESHOLD_KPH] while armed. */
    @Volatile private var restAtNanos = 0L

    private const val SPEED_60_MPH_KPH = 96.5606
    private const val SPEED_100_MPH_KPH = 160.934
    private const val ARM_MAX_SPEED_KPH = 5.0
    internal const val START_THRESHOLD_KPH = 3.0
    /**
     * A run that has not reached 60 mph after this long is abandoned (#718): it stayed RUNNING for the rest of the
     * connection, and a 60 mph reached minutes later was recorded as a 0-60 time. A run that has its 0-60 split by then
     * finishes with it (#746). A chosen value, several times a real 0-60 mph run.
     */
    const val MAX_RUN_MS = 60_000L
    /**
     * A run with its 0-60 split finishes by itself once the speed reads below this (#746): 55 mph, 5 mph under the
     * mark, so a gear change's dip just under 60 mph keeps the run open for 100. A chosen value.
     */
    const val SPLIT_RELEASE_KPH = 88.5139
    /**
     * A frame faster than [ARM_MAX_SPEED_KPH] is the launch only when it comes at most this long after a frame at rest
     * (#718). After a longer gap in frames (a link drop while armed) the car's speed at rest is not known to be recent,
     * and the timer disarms as it does when armed while moving.
     */
    const val LAUNCH_GAP_MS = 500L

    /** Clock for ordering frames against arm() and timing simulations. Tests replace it. */
    @Volatile internal var nanoTime: () -> Long = System::nanoTime

    @Synchronized
    fun arm(): Boolean {
        if (_state.value != State.IDLE && _state.value != State.FINISHED) return false
        _result.value = null
        _elapsedMs.value = 0
        startNanos = 0
        armedAtNanos = nanoTime()
        trackLaunchRpm = null
        trackPeakRpm = null
        trackBoostPeaks = emptyMap()
        split60Captured = false
        split60Ms = 0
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
     * ended the run with a result (100 mph, or a run closed on its 0-60 split, #746) — the caller saves that run. The
     * run is handed over here, read under the lock: [result] can be cleared by an ARM tap before the caller reads it.
     */
    data class SpeedOutcome(val sixty: Boolean = false, val hundred: Boolean = false, val finishedRun: TimerResult? = null) {
        val finished: Boolean get() = finishedRun != null
    }

    private val NOTHING = SpeedOutcome()

    /** A later frame on the same ordered CAN stream can establish a speed gap even if 0x130 never returns. */
    @Synchronized
    internal fun onOtherReceipt(receivedNanos: Long, elapsedNanos: Long?): TimerResult? {
        if (_state.value != State.RUNNING) return null
        val receipt = if (usingElapsed) elapsedNanos ?: return null else receivedNanos
        if (receipt - lastSpeedNanos <= BoostRule.LINK_FRESH_MS * 1_000_000L) return null
        return endInterruptedRun()
    }

    private fun endInterruptedRun(): TimerResult? {
        if (split60Captured) return finishWithSplit()
        cancel()
        return null
    }

    /**
     * Compare [receivedNanos] only with the arm time on the same System.nanoTime clock.
     * Live gaps and splits use [elapsedNanos] from the adapter, including time asleep.
     */
    @Synchronized
    fun onSpeedUpdate(
        speedKph: Double, rpm: Double?, boost: BoostReading, receivedNanos: Long? = null, elapsedNanos: Long? = null,
    ): SpeedOutcome {
        _currentSpeedMph.value = speedKph * 0.621371

        return when (_state.value) {
            State.ARMED -> {
                val receipt = receivedNanos ?: nanoTime()
                if (receipt - armedAtNanos < 0L) return NOTHING
                val now = elapsedNanos ?: receipt
                if (speedKph < START_THRESHOLD_KPH) {
                    seenAtRest = true
                    restAtNanos = now
                    return NOTHING
                }
                // A frame above the 3-5 km/h window is the launch only right after a frame at rest: a hard launch can
                // pass the window with no frame in it (#718). Armed while already moving, or frames that resume at speed
                // after a gap, are no clean run: disarm
                val justAtRest = seenAtRest && now - restAtNanos in 0L..LAUNCH_GAP_MS * 1_000_000L
                // If the first accepted report has already reached 60 mph, no start-to-split
                // interval was observed. A repeated report must not set a millisecond best.
                if (speedKph >= SPEED_60_MPH_KPH || (speedKph > ARM_MAX_SPEED_KPH && !justAtRest)) {
                    cancel()
                    return NOTHING
                }
                startNanos = now
                usingElapsed = elapsedNanos != null
                lastSpeedNanos = now
                trackLaunchRpm = rpm
                trackPeakRpm = rpm
                trackBoostPeaks = emptyMap()
                trackBoost(boost)
                _state.value = State.RUNNING
                NOTHING
            }
            State.RUNNING -> {
                val now = elapsedNanos ?: receivedNanos ?: nanoTime()
                // Other frames can keep the link up while speed stops. Never time a crossing over that gap.
                if (receivedNanos != null && (usingElapsed != (elapsedNanos != null) ||
                        now - lastSpeedNanos !in 0L..BoostRule.LINK_FRESH_MS * 1_000_000L)) {
                    return SpeedOutcome(finishedRun = endInterruptedRun())
                }
                lastSpeedNanos = now
                val elapsed = (now - startNanos) / 1_000_000
                if (receivedNanos != null && elapsed == 0L && speedKph >= SPEED_60_MPH_KPH) {
                    cancel()
                    return NOTHING
                }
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
                } else if (speedKph < SPLIT_RELEASE_KPH || elapsed > MAX_RUN_MS) {
                    // The run has its 0-60 and will not be a 0-100 (#746): it finishes with the split, without a tap
                    return SpeedOutcome(finishedRun = finishWithSplit())
                }
                _elapsedMs.value = elapsed
                if (rpm != null) trackPeakRpm = maxOf(trackPeakRpm ?: rpm, rpm)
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

                // 0-100 finish; past the time limit a run is kept only for its 0-60 split, and 100 mph then is no 0-100 time
                if (speedKph >= SPEED_100_MPH_KPH && elapsed <= MAX_RUN_MS) {
                    hundred = true
                    val cur = _best100Ms.value
                    if (cur == null || elapsed < cur) _best100Ms.value = elapsed
                    val run = TimerResult(
                        zeroTo60Ms = split60Ms,
                        zeroTo100Ms = elapsed,
                        peakRpm = trackPeakRpm,
                        boostPeaks = trackBoostPeaks,
                        launchRpm = trackLaunchRpm
                    )
                    _result.value = run
                    _state.value = State.FINISHED
                    return SpeedOutcome(sixty, hundred, run)
                }

                SpeedOutcome(sixty, hundred)
            }
            else -> NOTHING
        }
    }

    /** A reading's own peak; no reading sets nothing (never a 0). */
    private fun trackBoost(b: BoostReading) {
        val psi = b.psi ?: return
        val cur = trackBoostPeaks[b.source]
        if (cur == null || psi > cur) trackBoostPeaks = trackBoostPeaks + (b.source to psi)
    }

    /**
     * Manually finish at the 0-60 mark (user doesn't want to continue to 100). True when this call finished the run:
     * the caller saves it then, and only then (a run that closed by itself a moment earlier is already saved, #746).
     */
    @Synchronized
    fun finishAt60(): Boolean {
        if (_state.value != State.RUNNING || !split60Captured) return false
        finishWithSplit()
        return true
    }

    /** The run ends as a 0-60: its split and the peaks up to here. */
    private fun finishWithSplit(): TimerResult {
        val run = TimerResult(
            zeroTo60Ms = split60Ms,
            peakRpm = trackPeakRpm,
            boostPeaks = trackBoostPeaks,
            launchRpm = trackLaunchRpm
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
    }
}
