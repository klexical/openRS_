package com.openrs.dash.data

import com.openrs.dash.can.CanDecoder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Live telemetry (GLOSSARY.md): what the app knows about the car on the current connection — the latest readings
 * ([readings]) and the running figures worked out from them (fuel economy, knock count, boost sweep, performance timer).
 *
 * The only writer of the live readings, and the only code that feeds or resets the running figures
 * (android/docs/adr/0001-live-telemetry-single-writer.md; `LiveTelemetryWriterGuardTest` fails on any other writer).
 * Everyone else reads [readings] / [knockCount], which are read-only views.
 *
 * The seam is on the domain side of decoding: the connection's frame path decodes and logs a CAN frame and hands the
 * decoded change in ([onCanFrame]); an OBD reply comes in with the recording drive's GPS fix ([onObdReply]); demo mode
 * hands its simulated state in ([onSimulated], [feedSimulated]). Nothing here touches Room, GPS or the drive recorder: a finished
 * performance run is returned to the caller, which saves it. The wall clock is passed in; the running-figure objects keep
 * their own clocks while they stay objects.
 *
 * Reset events, one function each: [newConnection], [userReset], [resetPeaks], [demoReplay], [demoExit]
 * (demo start = [demoExit]'s clearing, then [demoReplay]).
 * Thermal readiness stays an app-level object and is told through [Thermal].
 */
class LiveTelemetry(
    /** The backing store. Production passes none; tests may hand in their own to watch it. */
    private val state: MutableStateFlow<VehicleState> = MutableStateFlow(VehicleState()),
    private val knocks: MutableStateFlow<Int> = MutableStateFlow(0),
    private val wallClock: () -> Long = System::currentTimeMillis,
    private val thermal: Thermal = Thermal.NONE,
    private val elapsedClock: () -> Long = { android.os.SystemClock.elapsedRealtimeNanos() },
) {
    /**
     * Thermal readiness hears the two reset events it acts on. It also starts over by itself whenever the link goes
     * down (`ThermalReadinessEngine.evaluate`, while `isConnected` is false), so a reconnect after a drop starts it again.
     */
    interface Thermal {
        /** A new connection began (the app does nothing here: readiness has already started over if the link dropped). */
        fun newConnection() {}
        /** The user reset live telemetry (DIAG): readiness starts over. */
        fun userReset() {}

        companion object { val NONE = object : Thermal {} }
    }

    /** The latest readings — read-only. */
    val readings: StateFlow<VehicleState> = state.asStateFlow()

    /** Knock events this connection (header / PERF badge): one per freshly polled KR reading showing > 1° retard, per cylinder (#744). */
    val knockCount: StateFlow<Int> = knocks.asStateFlow()

    /** A 0–60 / 0–100 run that a frame just finished; the caller decides where it goes (the demo guard stays at the save). */
    data class FinishedRun(val result: PerformanceTimer.TimerResult, val ambientTempC: Double, val atMs: Long)

    /** Per cylinder (index 0 = cylinder 1): the stamp of its last KR reading already examined from a real OBD reply. */
    private val krCountedMs = LongArray(KnockCapture.KR_TAGS.size)
    /** The same for simulated replies (demo mode keeps its own, as it always did). */
    private val simKrCountedMs = LongArray(KnockCapture.KR_TAGS.size)

    private var peaksResetNanos: Long? = null
    private var peaksResetSeq = 0L

    private fun beforePeakReset(nanos: Long?): Boolean =
        nanos != null && peaksResetNanos?.let { nanos <= it } == true

    // ── Feeds ────────────────────────────────────────────────────────────────

    /**
     * One CAN frame, already decoded by the connection's frame path. [decode] maps the current readings to: the same
     * instance (recognized, nothing changed), a new state (stamped), or null (not a frame this app decodes). It runs
     * inside a compare-and-set loop and may run more than once, so it holds no side effects: the caller logs the frame
     * after this returns, from the run that was applied (#764).
     * Returns whether [decode] produced a new state, and a finished performance run, if this frame ended one.
     */
    // Decoding also maintains 0x420 detail and segmented VIN state outside the CAS snapshot.
    // A user reset must not clear those in the middle of decoding an old frame.
    @Synchronized fun onCanFrame(
        canId: Int, fps: Double, receivedNanos: Long? = null, elapsedNanos: Long? = null,
        decode: (VehicleState) -> VehicleState?,
    ): FrameOutcome {
        var newState: VehicleState? = null
        var decodedHere = false                     // set inside the CAS lambda: idempotent across retries
        state.update { current ->
            newState = null
            val decoded = decode(current)
            decodedHere = decoded != null
            when {
                decoded == null || decoded === current -> current
                beforePeakReset(receivedNanos) -> {
                    // A queued frame still reaches the live display and logs, but cannot seed a new pair.
                    val receipts = decoded.controlReceipts.withoutConfirmation()
                    val axis = canId == CanDecoder.ID_LAT_ACCEL || canId == CanDecoder.ID_LONG_ACCEL
                    decoded.copy(controlReceipts = (if (axis) receipts.withoutAxisPair() else receipts).copy(
                        oilHistory = current.controlReceipts.oilHistory, coolantHistory = current.controlReceipts.coolantHistory,
                        ambientHistory = current.controlReceipts.ambientHistory),
                        framesPerSecond = fps).also { newState = it }
                }
                else -> decoded.withPeaksUpdated(canId, receivedNanos, elapsedNanos).copy(framesPerSecond = fps).also { newState = it }
            }
        }
        // Side effects run exactly once, after the CAS succeeded — never inside the update{} lambda
        // A partial stall need not end with a speed frame. Use the timestamp on the ordered CAN
        // stream, even for an unchanged frame. A busy collector is not a gap at the adapter.
        val expired = if (receivedNanos != null && PerformanceTimer.state.value == PerformanceTimer.State.RUNNING) {
            val current = newState ?: state.value
            if (current.isConnected && current.acceptsReceipt(receivedNanos)) {
                PerformanceTimer.onOtherReceipt(receivedNanos, elapsedNanos)?.let {
                    val end = wallClock()
                    FinishedRun(it, current.ambientForHistory(end, elapsedNanos?.let { elapsedClock() }), end)
                }
            } else null
        } else null
        val wp = newState ?: return FrameOutcome(decodedHere, expired)
        val now = wallClock()
        val elapsedNow = if (elapsedNanos != null) elapsedClock() else null
        val boost = BoostSession.onState(wp, now,
            canPeak = canId == CanDecoder.ID_ENGINE_TEMPS && !beforePeakReset(receivedNanos),
            tipPeak = false, elapsedNow = elapsedNow)
        val economyInput = canId == ID_SPEED || canId == ID_FUEL
        if (economyInput) FuelEconomy.onLiveUpdate(wp, now, elapsedNow)
        var finished: FinishedRun? = expired
        if (expired == null && canId == ID_SPEED && wp.isConnected && DriveState.freshSpeedKph(wp, now, elapsedNow) != null) {
            // A run this frame ended (100 mph, or a 0-60 closed by itself, #746) is saved by the caller; one ended by
            // hand is saved where it was tapped (PERF)
            PerformanceTimer.onSpeedUpdate(wp.speedKph, wp.rpmAtSpeed(now, elapsedNow), boost,
                receivedNanos, elapsedNanos).finishedRun
                ?.let { finished = FinishedRun(it, wp.ambientForHistory(now, elapsedNow), now) }
        }
        return FrameOutcome(decodedHere, finished)
    }

    /** What [onCanFrame] did with a frame. */
    data class FrameOutcome(val decoded: Boolean, val finishedRun: FinishedRun?)

    /**
     * One OBD reply ([obdState] is the poller's state with the reply decoded) merged into the readings, then the knock
     * count, session knock log (#174), boost rule (#207) and boost sweep (#175) fed from the merged state.
     * [position] carries the recording drive's own fix and its ownership at lookup (#311).
     */
    @Synchronized fun onObdReply(obdState: VehicleState, position: KnockSessionLog.Position? = null) {
        val now = wallClock()
        val elapsedNow = if (obdState.controlReceipts.obdElapsedNanos != null) elapsedClock() else null
        var newTip = false
        var newMap = false
        // A posted reply can outlive Reset even on the same adapter connection. Check inside
        // the CAS loop and skip the logs, counts and calculators too when it belongs to older readings.
        state.update { current ->
            if (current.decodeSeq[VehicleState.READINGS_ID] != obdState.decodeSeq[VehicleState.READINGS_ID]) return
            val merged = ObdMerge.merge(current, obdState)
            fun newSample(tag: String): Boolean {
                val seq = merged.decodeSeq[tag] ?: return false
                return seq > peaksResetSeq && seq != current.decodeSeq[tag] && !beforePeakReset(obdState.controlReceipts.obdNanos)
            }
            newTip = newSample(BoostRule.TIP_TAG)
            newMap = newSample(MapF40b.TAG)
            fun peak(tag: String, held: Double, value: Double) =
                if (newSample(tag) && value > -90) maxOf(held, value) else held
            // Capture each wheel's first pressure on receipt. A later CAN frame can carry a stale
            // pressure, or one from before a reset, and must not set the new session baseline.
            fun start(tag: String, held: Double, psi: Double) =
                if (held < 0 && psi > 0 && newSample(tag) && PointGap.tyreCurrent(merged, tag, now, elapsedNow)) psi else held
            val marks = current.session
            merged.copy(session = marks.copy(
                tireStartLF = start("tirePressLF", marks.tireStartLF, merged.tirePressLF),
                tireStartRF = start("tirePressRF", marks.tireStartRF, merged.tirePressRF),
                tireStartLR = start("tirePressLR", marks.tireStartLR, merged.tirePressLR),
                tireStartRR = start("tirePressRR", marks.tireStartRR, merged.tirePressRR),
                peakRduTempC = peak("rduTempC", marks.peakRduTempC, merged.rduTempC),
                peakChargeAirTempC = peak("chargeAirTempC", marks.peakChargeAirTempC, merged.chargeAirTempC)
            ))
        }
        countKnock(obdState, krCountedMs)
        KnockSessionLog.onState(state.value, now, position, elapsedNow)
        // A Main-thread post can wait while CAN advances. Only the reply snapshot can
        // supply RPM and baro for that TIP. Never retry it against a later CAN state.
        val live = state.value
        val acceptedTip = newTip && live.isConnected && obdState.isConnected
        BoostSession.onState(live, now, canPeak = false, tipPeak = acceptedTip, mapPeak = newMap,
            tipContext = obdState, elapsedNow = elapsedNow)
        if (acceptedTip) BoostSessionLog.onState(obdState, now, elapsedNow, live)
    }

    /** The link's flags on the readings (the connection publishes its phase). */
    fun setLink(connected: Boolean, reconnecting: Boolean) {
        state.update {
            val receipts = if (connected) it.controlReceipts else it.controlReceipts.withoutConfirmation().withoutAxisPair().copy(fuelEpoch = null)
            it.copy(isConnected = connected, isReconnecting = reconnecting, controlReceipts = receipts)
        }
    }

    /**
     * Demo mode's tick, part 1: [simulate] maps the current readings to the simulated ones (it returns them unchanged
     * once demo mode is off).
     */
    fun onSimulated(simulate: (VehicleState) -> VehicleState) { state.update(simulate) }

    /**
     * Demo mode's tick, part 2 (a running, linked tick): the running figures are fed from the simulated readings as for
     * real frames; [feedLogs] adds the knock log, boost sweep and knock count (a stamped tick on a live simulated link).
     */
    fun feedSimulated(nowMs: Long, feedLogs: Boolean) {
        val vs = state.value
        FuelEconomy.onUpdate(vs.fuelLevelPct, vs.speedKph)
        val boost = BoostSession.onState(vs, nowMs)
        PerformanceTimer.onSpeedUpdate(vs.speedKph, vs.rpm, boost)
        if (feedLogs) {
            KnockSessionLog.onState(vs, nowMs)
            BoostSessionLog.onState(vs, nowMs)
            countKnock(vs, simKrCountedMs)
        }
    }

    /**
     * Counts each cylinder's KR reading that is newer than that cylinder's own mark in [countedMs] and shows > 1° retard
     * (retard is POSITIVE, raw / −512), and moves the mark. Per cylinder, as the knock log is ([KnockCapture]): a reply
     * is the poller's whole state, so it still holds the other cylinders' last readings, and one cylinder's fresh stamp
     * says nothing new about them (#744).
     */
    private fun countKnock(vs: VehicleState, countedMs: LongArray) {
        var fresh = 0
        for (i in KnockCapture.KR_TAGS.indices) {
            val stamp = vs.fieldLastUpdateMs[KnockCapture.KR_TAGS[i]] ?: 0L
            if (stamp <= countedMs[i]) continue
            countedMs[i] = stamp
            if (KnockCapture.krFor(vs, i + 1) > 1.0) fresh++
        }
        if (fresh > 0) knocks.update { it + fresh }
    }

    // ── Reset events ─────────────────────────────────────────────────────────

    /**
     * A new connection began (every start path: launch, Connect, RETRY, an automatic start, and the same job's reconnect
     * after a drop). Every reading is "not received" until this connection reads it again, polled and CAN alike, and the
     * running figures restart (android/docs/adr/0002-new-connection-forgets-every-reading.md, #600). Kept: the link
     * flags (the connection publishes them) and the session peaks (`VehicleState.session`; only the user's reset clears
     * those). The boost rule's per-source peaks restart with it (`BoostSession.reset`, as before #600). The session
     * knock log and knock count follow [start] (the owner's decision): an [Start.AUTOMATIC] start keeps them, so a drop does not
     * empty what the export and PERF show; a start the user asked for ([Start.USER]) begins them fresh. Thermal
     * readiness is not reset here: it starts over by itself whenever the link goes down (see [Thermal]).
     */
    @Synchronized fun newConnection(start: Start) {
        CanDecoder.resetSessionState()
        val fresh = VehicleState.newReadings()
        state.update {
            VehicleState(isConnected = it.isConnected, isReconnecting = it.isReconnecting, session = it.session,
                decodeSeq = fresh, controlReceipts = ControlReceipts(userResetNanos = it.controlReceipts.userResetNanos))
        }
        restartCalculators()
        if (start == Start.USER) restartKnocks()
        thermal.newConnection()
    }

    /** Who began a new connection: the user's Connect or RETRY, or the app (an automatic start, the same job's reconnect after a drop). */
    enum class Start { USER, AUTOMATIC }

    /** The user's reset (DIAG): every reading, the running figures, peaks and thermal readiness; the link is untouched. */
    @Synchronized fun userReset() {
        CanDecoder.resetSessionState()
        restartCalculators()
        restartKnocks()
        val fresh = VehicleState.newReadings()
        // Reset every live reading. An already published trip event still belongs to its drive,
        // even if the frame thread has not yet notified the recorder. No sample timestamp survives.
        state.update {
            VehicleState(isConnected = it.isConnected, decodeSeq = fresh, controlReceipts = ControlReceipts(
                userResetNanos = System.nanoTime(), tripRpm = it.controlReceipts.tripRpm))
        }
        thermal.userReset()
    }

    /** Peaks only (the readings and running figures stay). */
    @Synchronized fun resetPeaks() {
        peaksResetNanos = System.nanoTime()
        peaksResetSeq = VehicleState.currentDecodeSeq()
        state.update { it.withPeaksReset(peaksResetNanos) }
        BoostSession.resetPeaks()
    }

    /** Demo mode replays its scenario from t = 0 (a scenario switch, a reset, a replay to a time). */
    fun demoReplay() {
        knocks.value = 0
        restartLogsAndCalculators()
        state.value = VehicleState(isConnected = true)
    }

    /** Demo mode ends (and, first, demo mode starts): every simulated value is forgotten and the app shows nothing until a real connection. */
    fun demoExit() {
        CanDecoder.resetSessionState()
        state.value = VehicleState()
        knocks.value = 0
        restartLogsAndCalculators()
    }

    /** Every running figure but the knock record (fuel economy, performance timer, boost sweep and rule). */
    private fun restartCalculators() {
        FuelEconomy.reset()
        PerformanceTimer.resetSession()
        BoostSessionLog.reset(wallClock(), elapsedClock())
        BoostSession.reset()
    }

    /** The knock record: the session knock log and the header's knock count. */
    private fun restartKnocks() {
        knocks.value = 0
        KnockSessionLog.reset(wallClock(), elapsedClock())
    }

    private fun restartLogsAndCalculators() {
        KnockSessionLog.reset()
        BoostSessionLog.reset()
        BoostSession.reset()
        FuelEconomy.reset()
        PerformanceTimer.resetSession()
    }

    /**
     * Test-only: shows [vs] as the readings (screenshot goldens, connection tests that need a held reading from "the
     * previous link"). Production never calls it.
     */
    @androidx.annotation.VisibleForTesting
    fun showForTest(vs: VehicleState) { state.value = vs }

    private companion object {
        const val ID_SPEED = 0x130
        const val ID_FUEL = 0x380
    }
}
