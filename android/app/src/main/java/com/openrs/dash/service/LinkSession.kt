package com.openrs.dash.service

import com.openrs.dash.can.CanDecoder
import com.openrs.dash.can.DriveModeRequests
import com.openrs.dash.can.TransportAttempt
import com.openrs.dash.data.AutoStopRecord
import com.openrs.dash.data.AutoStopWatch
import com.openrs.dash.data.LiveTelemetry
import com.openrs.dash.data.StartStop
import com.openrs.dash.data.PerfRunEntity
import com.openrs.dash.data.toPerfRun
import com.openrs.dash.data.VehicleState
import com.openrs.dash.demo.DemoMode
import com.openrs.dash.diagnostics.CommandLog
import com.openrs.dash.diagnostics.DiagnosticLogger

/**
 * The work one connection job ([gen]) does with live data (#212): raw CAN frames decoded and logged, then handed to
 * [LiveTelemetry] (which writes the readings and feeds the running figures), the session frame count, and auto-record's
 * start / resume / finalize decision. [CanDataService] calls it from the job's collectors; it holds no Android types,
 * so the production callers are unit-tested against stop / reconnect interleavings.
 *
 * Every apply runs inside [LinkOwnership.deliver] — the ownership check and the change are one step, so a stop or
 * reconnect can't land between them. Only in-memory work happens under that lock (the state CAS, the derived
 * calculators, the recorder calls, which just launch coroutines); the perf-run Room insert is handed to [perfRunSink]
 * after the lock is released.
 */
internal class LinkSession(
    private val link: LinkOwnership,
    val gen: Int,
    /** Receives each decoded frame (the only writer of the live readings). */
    private val telemetry: LiveTelemetry,
    private val recorder: Recorder,
    /** Called once per frame applied to this session (the session record's frame count). */
    private val onFrameCounted: () -> Unit,
    /** Persists a finished 0–60 / 0–100 run. */
    private val perfRunSink: (PerfRunEntity) -> Unit,
    /** Test seam: runs right after a callback's ownership pre-check, before it applies anything. */
    private val afterOwnershipCheck: () -> Unit = {},
    /** Receives each counted stop and engine auto-stop seen with start-stop switched on ([AutoStopWatch]). */
    private val onAutoStopEvent: (AutoStopWatch.Event) -> Unit = AutoStopRecord::onEvent,
    /** The wall clock the frame path stamps readings with; tests pass their own. */
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** This connection's watch for an engine auto-stop; a standstill under way is dropped at [onConnectionBack]. */
    private val autoStop = AutoStopWatch()

    /** What a connection job reports to the drive recorder (#316: the recorder applies every rule itself). */
    interface Recorder {
        /** The drive a finished perf run belongs to, if one is open. */
        val activeDriveId: Long?
        /** One immutable recording interval and clock sample for all attempts to publish a motion report. */
        fun motionAdmission(): DriveRecorder.MotionAdmission? = null
        /** One decoded 0x090, after the telemetry update has succeeded. */
        fun onRpmFrame(frame: VehicleState) {}
        /** #316: this connection sees the engine running (reported once per established connection). */
        fun onEngineRunning(sessionId: Long) {}
        /** #316: the connection was lost at [atMs] (the drop's moment, or the closure's). */
        fun onConnectionLost(atMs: Long) {}
        fun onLocationLinkPending() {}
        /** #316: the connection is up again. */
        fun onConnectionBack() {}
        fun onConnectionBack(attempt: TransportAttempt) { onConnectionBack() }
    }

    /** "Engine running" was reported on the current connection; cleared by [onConnectionBack] (QA F3 on 3a4967b). */
    private var engineReported = false
    /**
     * A 0x090 (RPM) frame arrived on the current connection; cleared by [onConnectionBack] (QA F5 on 65c2421). VehicleState
     * keeps the last RPM across a drop and RPM has no freshness stamp, so the first state after CONNECTED carries the RPM
     * from before the drop: only this connection's own RPM frame makes its RPM a reading of the engine now.
     */
    private var rpmSeen = false

    /**
     * A raw CAN frame from this job's connection. [atRelMs] is the session time its line was read from the link, which
     * is its time in the raw log (#767); a caller that reads and applies in one step leaves it at now.
     */
    fun onCanFrame(
        canId: Int, data: ByteArray, fps: Double, atRelMs: Long? = null,
        receivedMs: Long? = null, receivedNanos: Long? = null, elapsedNanos: Long? = null,
        currentAttempt: () -> Boolean = { true },
    ) {
        if (!link.owns(gen)) return                                   // cheap pre-check; the real one is in deliver
        afterOwnershipCheck()
        var finishedRun: PerfRunEntity? = null
        link.deliver(gen) {
            if (!currentAttempt()) return@deliver
            val wall = receivedMs ?: atRelMs?.let { DiagnosticLogger.sessionStartMs + it } ?: clock()
            finishedRun = processCanFrame(canId, data, fps, atRelMs ?: DiagnosticLogger.sessionRelMs(), wall,
                receivedNanos, elapsedNanos)
        }
        finishedRun?.let(perfRunSink)                                 // blocking write, outside the lock
    }

    /**
     * #316: on the first state of an established connection with the engine running, "engine running" is reported to the
     * recorder, which applies auto-record and the link-pause rules. Once per connection: a reconnect on the same job
     * ([onConnectionBack]) reports again (QA F3 on 3a4967b: once per job left a link pause in place on that reconnect).
     * Only while connected: the recorder trusts the report to mean the connection is up. Only after this connection's own
     * RPM frame ([rpmSeen]): a held RPM is not the engine running.
     */
    fun onVehicleState(vs: VehicleState, sessionId: () -> Long) {
        if (engineReported || !rpmSeen || !link.owns(gen)) return
        if (!vs.isConnected) return
        if (vs.rpm <= AUTO_START_MIN_RPM) return
        afterOwnershipCheck()
        link.deliver(gen) {
            if (!engineReported && rpmSeen) {
                engineReported = true
                recorder.onEngineRunning(sessionId())
            }
        }
    }

    /**
     * #316: this job's connection was lost at [atMs] — an established connection dropped and the reconnect attempts
     * failed. Reaches the recorder only while this job owns the link.
     */
    fun onConnectionLost(atMs: Long) { link.deliver(gen) { recorder.onConnectionLost(atMs) } }

    /** Stop admitting locations as soon as the transport ends, before any retry delay. */
    fun onStreamEnd() { link.deliver(gen) {
        stream = Stream.ENDED
        recorder.onLocationLinkPending()
    } }

    private enum class Stream { DIRECT, HANDSHAKE_PENDING, ENDED, PHYSICAL }
    private var stream = Stream.DIRECT // Direct sources have no separate handshake callback.
    private var connectedBefore = false

    /** The physical handshake precedes both frames and presentation. A retry may never produce
     * a distinct CONNECTED value for a slow collector. The next attempt starts its own interval. */
    fun onHandshake(attempt: TransportAttempt) {
        link.establish(gen, attempt) {
            stream = Stream.PHYSICAL
            recorder.onLocationLinkPending()
            prepareConnection()
            telemetry.setLink(connected = true, reconnecting = false)
            recorder.onConnectionBack(attempt)
        }
    }

    /** Direct sources can signal the handshake and link separately. */
    fun onHandshake() { link.deliver(gen) {
        recorder.onLocationLinkPending()
        prepareConnection()
        stream = Stream.HANDSHAKE_PENDING
    } }

    private fun prepareConnection() {
        engineReported = false; rpmSeen = false
        autoStop.reset()
        if (connectedBefore) {
            // The handshake can beat publication of a dropped link. An export must still
            // distinguish the previous connection's readings until the next logged frame.
            DiagnosticLogger.invalidateLastConnection()
            CommandLog.resetAttribution()
            telemetry.newConnection(LiveTelemetry.Start.AUTOMATIC)   // a drop: the knock record is kept
        }
        connectedBefore = true
    }

    /** A direct connection without a separate handshake establishes its boundary here. */
    fun onConnectionBack() { link.deliver(gen) {
        when (stream) {
            Stream.PHYSICAL, Stream.ENDED -> return@deliver // A delayed CONNECTED cannot reopen a stream the reader already closed.
            Stream.HANDSHAKE_PENDING -> stream = Stream.DIRECT
            Stream.DIRECT -> prepareConnection()
        }
        recorder.onConnectionBack()
    } }

    /**
     * Applies one frame (caller holds ownership); returns a finished perf run to persist, if any. Decoding and its
     * diagnostic frame log stay here, in the connection's frame path; [telemetry] receives the decoded change
     * (android/docs/adr/0001-live-telemetry-single-writer.md). The frame is logged once, after the update (#764).
     */
    private fun processCanFrame(
        canId: Int, data: ByteArray, fps: Double, atRelMs: Long, receivedMs: Long, receivedNanos: Long?, elapsedNanos: Long?,
    ): PerfRunEntity? {
        if (DemoMode.isActive) return null   // late frame after demo took over
        onFrameCounted()
        // Set inside the update lambda, which can run again when another writer got in first: the event and the frame's
        // diagnostic log are written once, after the update, from the run that was applied (#764)
        var modeChange: String? = null
        var logAs: VehicleState? = null             // the state the frame is logged with; null = not a frame this app decodes
        var unchanged = false
        var controlChanges: List<CommandLog.Change> = emptyList()
        var discarded = false
        val admission = when (canId) {
            CanDecoder.ID_ENGINE_RPM, CanDecoder.ID_SPEED -> recorder.motionAdmission()
            else -> null
        }
        val outcome = telemetry.onCanFrame(canId, fps, receivedNanos, elapsedNanos) decode@{ current ->
            // Rechecked on a CAS retry if Reset won the race with this frame.
            discarded = receivedNanos != null && !current.acceptsReceipt(receivedNanos)
            if (discarded) return@decode null
            modeChange = null
            controlChanges = emptyList()
            val decoded = CanDecoder.decode(canId, data, current)
            when {
                decoded === current -> {
                    // Recognized frame, nothing changed (0x040, 0x300, rejected 0x1A4): logged as known, and no
                    // peaks/fps copy + emit (#189/#192). Checked before stamping, which would otherwise make a new copy.
                    logAs = current; unchanged = true
                    current
                }
                decoded != null -> {
                    // #194 — stamp CAN-sourced fields (unchanged reports ≤1/s per ID, see stampFresh) so THERMAL availability works
                    // A delayed collector cannot turn frames already read into post-command evidence.
                    val stamped = CanDecoder.stampFresh(canId, current, decoded, receivedMs, receivedNanos, elapsedNanos)
                    // No recorder call or side effect in the retryable decode. Only the winning
                    // publication carries the decision, before observers, resets or the callback.
                    val updated = admission?.stamp(canId, stamped) ?: stamped
                    modeChange = when {
                        current.driveMode == updated.driveMode -> null
                        receivedNanos == null -> DriveModeRequests.unrequestedChange(current.driveMode, updated.driveMode, receivedMs)
                        CommandLog.modeRequested(receivedNanos, elapsedNanos) -> null
                        else -> DriveModeRequests.unrequestedChange(current.driveMode, updated.driveMode, receivedMs, lastSent = 0L)
                    }
                    controlChanges = CommandLog.changes(current, updated)
                    logAs = updated; unchanged = false
                    updated
                }
                else -> { logAs = null; null }
            }
        }

        if (discarded) return null
        val logged = logAs
        // A collector of the latest state can miss a peak between two emissions.
        if (canId == CanDecoder.ID_ENGINE_RPM && logged != null && !unchanged) recorder.onRpmFrame(logged)
        // The frame's bytes as the raw log holds them (masked where the log masks), for the event log's change lines (#252)
        var loggedData = ""
        when {
            logged == null -> DiagnosticLogger.logUnknownFrame(canId, data, atRelMs)
            unchanged -> CanDecoder.describeUnchanged(canId, data).let { (desc, issue) -> DiagnosticLogger.logFrame(canId, data, logged, desc, issue, atRelMs) }
            else -> loggedData = DiagnosticLogger.logFrame(canId, data, logged, CanDecoder.describeDecoded(canId, logged, data),
                CanDecoder.validateDecoded(canId, logged), atRelMs)
        }

        // #628: log a mode change the app did not ask for (older firmware changed it at start-up unseen)
        modeChange?.let { DiagnosticLogger.event("DM_CHANGE", it) }
        // #252: every change the car reports on a control goes to the event log, asked for or not, with the frame's bytes
        // as the raw log holds them (an earlier session keeps its event log and no raw log)
        for (change in controlChanges) CommandLog.changed(change, canId, loggedData, atRelMs, receivedNanos, elapsedNanos)

        // The engine, the speed or the start-stop switch was heard: one reading for the auto-stop watch
        if (logged != null && (canId == CanDecoder.ID_ENGINE_RPM || canId == CanDecoder.ID_SPEED || canId == CanDecoder.ID_START_STOP_2D8)) {
            val now = clock()
            if (!logged.isConnected) autoStop.reset()
            else autoStop.onSample(
                now, StartStop.reported(logged, now)?.not(), logged.speedKph, logged.speedAgeMs(now),
                logged.rpm, logged.rpmAgeMs(now), logged.ignitionStatus,
                pendingSpeed = !logged.recordSpeed, pendingRpm = !logged.recordRpm,
            ).forEach(onAutoStopEvent)
        }

        // #316 F5: this connection's own RPM — a 0x090 that decoded (a short one is refused by the decoder and is no reading)
        if (canId == CanDecoder.ID_ENGINE_RPM && outcome.decoded) rpmSeen = true

        val run = outcome.finishedRun ?: return null
        return run.result.toPerfRun(recorder.activeDriveId, run.atMs, run.ambientTempC)
    }

    companion object {
        /** RPM threshold that signals the engine is actually running (not just ignition). */
        const val AUTO_START_MIN_RPM = 400.0
    }
}
