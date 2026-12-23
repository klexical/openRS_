package com.openrs.dash.diagnostics

import com.openrs.dash.can.CanDecoder
import com.openrs.dash.can.DriveCommandResult
import com.openrs.dash.can.DriveModeRequests
import com.openrs.dash.can.EscCommand
import com.openrs.dash.can.FirmwareStartupRestore
import com.openrs.dash.can.StartStopCommand
import com.openrs.dash.data.DriveMode
import com.openrs.dash.data.EscStatus
import com.openrs.dash.data.VehicleState
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReferenceArray

/**
 * A control of the car the event log follows (#252): its name in the log and how the car's own report of it reads from
 * [VehicleState], in the words a command's target uses, so a script compares the two as text. null = no report on this
 * connection. A new command (dampers, the OK button) adds one entry here, one line in
 * [com.openrs.dash.can.LoggedCommandSender] and its own confirmation rule; the log lines come from [CommandLog].
 */
enum class CarControl(
    val key: String,
    /** Whether this adapter may change the control with no request from the app; decides `likely` on an unrequested change. */
    val adapterMayActAlone: () -> Boolean,
    val read: (VehicleState) -> String?,
    /** What else the report was read with, when the changing frame alone doesn't decide it; written as `with`. */
    val readWith: () -> String? = { null },
) {
    /** 0x1B0, resolved with the last 0x420 detail (Sport and Track share a 0x1B0 value). */
    DRIVE_MODE("driveMode", ::mayRestoreModes, { vs -> vs.driveMode.takeIf { it in CAR_MODES }?.label },
        readWith = { if (CanDecoder.has420Received) "0x420=" + CanDecoder.modeDetail420Hex else null }),
    /** 0x1C0. Raw 3 is a report the app can't name (#288), not a missing one. */
    ESC("esc", ::mayRestoreModes, { vs ->
        when (vs.escStatus) {
            EscStatus.UNKNOWN -> null
            EscStatus.UNRECOGNIZED -> "unrecognized"
            else -> vs.escStatus.label
        }
    }),
    /** 0x2D8 byte 0 bit 7: set reads "off" (start-stop switched off, #642). The adapter's drive watch presses it by itself. */
    START_STOP("startStop", { true }, { vs -> vs.startStop.latched?.let { if (it) "off" else "on" } });

    companion object {
        /** The target of a drive-mode command, as [read] would report it. */
        fun driveModeTarget(firmwareMode: Int): String =
            CAR_MODES.firstOrNull { it.toFirmwareInt() == firmwareMode }?.label ?: "mode$firmwareMode"
        /** The target of an ESC command, as [read] would report it. */
        fun escTarget(firmwareMode: Int): String =
            EscStatus.entries.firstOrNull { it.firmwareMode == firmwareMode }?.label ?: "mode$firmwareMode"
        fun startStopTarget(on: Boolean): String = if (on) "on" else "off"
    }
}

private val CAR_MODES = listOf(DriveMode.NORMAL, DriveMode.SPORT, DriveMode.TRACK, DriveMode.DRIFT)

/**
 * Firmware older than USB v1.62 / PRO v1.3 set the drive mode and ESC by itself at start-up (#628). An adapter not
 * identified as newer is not ruled out: the probe's answer can be lost.
 */
private fun mayRestoreModes(): Boolean =
    !DiagnosticLogger.isOpenRsFirmware || FirmwareStartupRestore.mayRestoreModes(DiagnosticLogger.firmwareVersion)

/**
 * The event log's lines about the car's controls and the app's commands (#252). One request reads, in order:
 *
 *     ui          the driver's tap                         what, target, tap
 *     cmd.sent    the command is handed to the sender      id, what, target, tap
 *     cmd.reply   the adapter's answer, or its failure     id, what, ok, ms, err
 *     change      the car reports the control changed      what, from, to, frame, data, with, then req + onTarget, or likely
 *     cmd.result  the app's verdict                        what, tap, id, outcome, ms, detail
 *
 * A `change` is written for every change the car reports, asked for or not, with the CAN ID of the frame that reported
 * it and that frame's data as the raw log holds it (the raw log's own masking applies; an earlier session keeps its event
 * log and no raw log, so the bytes travel with the line). `req` is the id of the app's last command
 * for that control when it went out at most [REQUEST_WINDOW_MS] before the change (the rule and the window of
 * [DriveModeRequests], #628), and `onTarget` whether the car now reads what that command asked. Without one, `likely`
 * is a guess and says so by its name: `console` (the car's own controls) when this adapter sends nothing by itself,
 * else `console-or-adapter`. Another client on the bus looks the same as the console. A change that follows a request
 * is the car's state after it, never proof the request caused it.
 *
 * `err` and `detail` are the app's own fixed texts ([com.openrs.dash.can.FirmwareFailure]), never an adapter's reply.
 */
object CommandLog {
    const val REQUEST_WINDOW_MS = DriveModeRequests.REQUEST_WINDOW_MS

    /** A command that went to the adapter: its id, what it asked, when (session clock) and the tap it answers (0 = none). */
    class Sent internal constructor(val control: CarControl, val id: Long, val target: String, val tMs: Long,
                                    val tap: Long, internal val session: Long, internal val nanos: Long, internal val elapsedNanos: Long)

    /** Identity is private to the attempt. The exported number can start at one in each file. */
    class Tap internal constructor(internal val id: Long) {
        internal var submission: Sent? = null
    }

    /** One reported change, found on the frame path and written after the state update is applied. */
    class Change internal constructor(val control: CarControl, val from: String?, val to: String?)

    private val ids = AtomicLong()
    private val taps = AtomicLong()
    private val lastSent = AtomicReferenceArray<Sent?>(CarControl.entries.size)
    private val pending = arrayOfNulls<Tap>(CarControl.entries.size)
    private var session = 0L
    private var closing = false
    private var attempt = 0L
    @Synchronized internal fun attemptId(): Long = attempt

    /** Resolve outstanding taps before closing the old log. Ignore replies and results that resume later. */
    @Synchronized private fun endSession() {
        closing = true
        for (control in CarControl.entries) pending[control.ordinal]?.let { result(control, it, "connection-lost") }
        session++
        resetAttribution()
    }

    /** End admission only for the interval in which the file is closing. Demo has no session file. */
    fun closeSession() {
        endSession()
        try { EventLog.sessionEnd() } finally { synchronized(this) { closing = false } }
    }

    /** A transport retry keeps the file and the pending tap, but prior requests cannot explain new observations. */
    @Synchronized fun resetAttribution() {
        attempt++
        DriveModeRequests.lastSentAtMs = 0L
        for (i in 0 until lastSent.length()) lastSent.set(i, null)
    }

    /** A new session: its clock starts at zero, so no earlier command can be the cause of anything in it. */
    @Synchronized fun newSession() {
        endSession()
        ids.set(0); taps.set(0)
        closing = false
    }

    /** An older screen may still own a request while a new instance of the control is appearing. */
    @Synchronized fun tryTap(control: CarControl, target: String): Tap? {
        if (closing) return null
        if (pending[control.ordinal] != null) return null
        if (control != CarControl.START_STOP &&
            (pending[CarControl.DRIVE_MODE.ordinal] != null || pending[CarControl.ESC.ordinal] != null)) return null
        return tap(control, target)
    }

    /** The driver asked for [target]: returns the tap's number, which [result] takes. */
    @Synchronized fun tap(control: CarControl, target: String): Tap {
        pending[control.ordinal]?.let { result(control, it, ABANDONED) }
        val tap = Tap(taps.incrementAndGet())
        pending[control.ordinal] = tap
        EventLog.emit("ui") { put("what", control.key).put("target", target).put("tap", tap.id) }
        return tap
    }

    /** A command for [control] is about to be written to the adapter. */
    @Synchronized fun sent(
        control: CarControl, target: String, nanos: Long = System.nanoTime(),
        elapsedNanos: Long = android.os.SystemClock.elapsedRealtimeNanos(),
    ): Sent {
        val id = ids.incrementAndGet()
        val tap = pending[control.ordinal]?.id ?: 0L
        val t = EventLog.emit("cmd.sent") {
            put("id", id).put("what", control.key).put("target", target)
            if (tap > 0) put("tap", tap)
        }
        return Sent(control, id, target, t, tap, session, nanos, elapsedNanos).also {
            pending[control.ordinal]?.submission = it
            lastSent.set(control.ordinal, it)
        }
    }

    /** The adapter answered [sent], or the send failed with [failure] (a fixed text; null = accepted). */
    @Synchronized fun reply(sent: Sent, failure: String?) {
        if (sent.session != session) return
        EventLog.emit("cmd.reply") {
            put("id", sent.id).put("what", sent.control.key).put("ok", failure == null)
            put("ms", EventLog.relMs() - sent.tMs)
            if (failure != null) put("err", failure)
        }
    }

    /**
     * The changes between two states, in [CarControl] order; empty for nearly every frame. Called inside the state
     * update, which can run again: the caller writes ([changed]) only the list from the run that was applied.
     */
    fun changes(before: VehicleState, after: VehicleState): List<Change> {
        var out: ArrayList<Change>? = null
        for (c in CarControl.entries) {
            val a = c.read(before)
            val b = c.read(after)
            if (a != b) (out ?: ArrayList<Change>(1).also { out = it }).add(Change(c, a, b))
        }
        return out ?: emptyList()
    }

    // Awake receipt establishes strict ordering. Elapsed receipt bounds attribution even over
    // suspend. A queued report keeps its original receipt, independent of collector delay.
    private fun Sent.owns(orderedAge: Long, elapsedAt: Long?): Boolean {
        val limit = REQUEST_WINDOW_MS * 1_000_000L
        return orderedAge in 1L..limit && (elapsedAt == null || elapsedAt - elapsedNanos in 0L..limit)
    }

    internal fun modeRequested(
        receivedNanos: Long, elapsedAt: Long? = android.os.SystemClock.elapsedRealtimeNanos(),
    ): Boolean {
        val sent = lastSent.get(CarControl.DRIVE_MODE.ordinal) ?: return false
        return sent.owns(receivedNanos - sent.nanos, elapsedAt)
    }

    /** Writes one `change` line: the car's report, read from CAN [canId], whose data the raw log holds as [loggedData]. */
    fun changed(
        change: Change, canId: Int, loggedData: String, receivedAtRelMs: Long, receivedNanos: Long?,
        elapsedAt: Long? = android.os.SystemClock.elapsedRealtimeNanos(),
    ) {
        val c = change.control
        val last = lastSent.get(c.ordinal)
        // Receipt and submission are both on nanoTime in production. The export's wall clock may roll back.
        val elapsed = last?.let { sent ->
            receivedNanos?.minus(sent.nanos) ?: ((receivedAtRelMs - sent.tMs) * 1_000_000L)
        }
        val req = last?.takeIf { elapsed != null && it.owns(elapsed, elapsedAt) }
        EventLog.emit("change") {
            put("what", c.key).put("from", change.from).put("to", change.to).put("frame", "0x%03X".format(Locale.ROOT, canId)).put("data", loggedData)
            c.readWith()?.let { put("with", it) }
            when {
                req != null -> put("req", req.id).put("onTarget", change.to == req.target)
                // The first report on a connection is the state the app found, not a change anyone made
                change.from != null && (elapsed == null || elapsed > 0) -> put("likely", if (c.adapterMayActAlone()) "console-or-adapter" else "console")
            }
        }
    }

    /**
     * The app's verdict on the request that began with [tap]. `id` names its command when one went out; a request that
     * sent nothing (refused, busy in the app, no command path) has none.
     */
    @Synchronized fun result(control: CarControl, tap: Tap, outcome: String, detail: String? = null) {
        if (pending[control.ordinal] !== tap) return
        pending[control.ordinal] = null
        val sent = tap.submission
        EventLog.emit("cmd.result") {
            put("what", control.key).put("tap", tap.id)
            if (sent != null) put("id", sent.id).put("ms", EventLog.relMs() - sent.tMs)
            put("outcome", outcome)
            if (detail != null) put("detail", detail)
        }
    }

    // ── Each command's verdict, in the log's words ───────────────────────────
    // Written out (never a class name): release builds rename classes.

    const val ABANDONED = "abandoned"   // the wait ended with no verdict: the Mode stage closed, or the tab changed

    fun result(tap: Tap, r: DriveCommandResult) = when (r) {
        // Keep the existing outcome for readers. Only the observed state is confirmed (#252).
        is DriveCommandResult.Success -> result(CarControl.DRIVE_MODE, tap, "confirmed", "Vehicle state observed, origin unknown")
        is DriveCommandResult.Failed -> result(CarControl.DRIVE_MODE, tap,
            if (r.uncertain) "not-confirmed" else "failed", r.message)
        is DriveCommandResult.Busy -> result(CarControl.DRIVE_MODE, tap, "busy")
        is DriveCommandResult.NoConfirmation -> result(CarControl.DRIVE_MODE, tap, "not-confirmed")
        is DriveCommandResult.LandedElsewhere -> result(CarControl.DRIVE_MODE, tap, "landed-elsewhere", r.offer.observed.label)
        is DriveCommandResult.ConnectionLost -> result(CarControl.DRIVE_MODE, tap, "connection-lost")
    }

    fun result(tap: Tap, o: EscCommand.Outcome) = when (o) {
        is EscCommand.Outcome.Confirmed -> result(CarControl.ESC, tap, "confirmed", o.unanswered)
        is EscCommand.Outcome.NotConfirmed -> result(CarControl.ESC, tap, "not-confirmed", o.observed.label)
        EscCommand.Outcome.Busy -> result(CarControl.ESC, tap, "busy")
        is EscCommand.Outcome.Failed -> result(CarControl.ESC, tap, "failed", o.message)
        EscCommand.Outcome.ConnectionLost -> result(CarControl.ESC, tap, "connection-lost")
        EscCommand.Outcome.Unsupported -> result(CarControl.ESC, tap, "unsupported")
        EscCommand.Outcome.Refused -> result(CarControl.ESC, tap, "refused")
    }

    fun result(tap: Tap, o: StartStopCommand.Outcome) = when (o) {
        is StartStopCommand.Outcome.Confirmed -> result(CarControl.START_STOP, tap, "confirmed", o.unanswered)
        is StartStopCommand.Outcome.NotConfirmed -> result(CarControl.START_STOP, tap, "not-confirmed")
        StartStopCommand.Outcome.Already -> result(CarControl.START_STOP, tap, "already")
        StartStopCommand.Outcome.Refused -> result(CarControl.START_STOP, tap, "refused")
        StartStopCommand.Outcome.Busy -> result(CarControl.START_STOP, tap, "busy")
        is StartStopCommand.Outcome.Failed -> result(CarControl.START_STOP, tap, "failed", o.message)
        StartStopCommand.Outcome.ConnectionLost -> result(CarControl.START_STOP, tap, "connection-lost")
        StartStopCommand.Outcome.Unsupported -> result(CarControl.START_STOP, tap, "unsupported")
    }
}
