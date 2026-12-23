package com.openrs.dash.can

import com.openrs.dash.data.StartStop
import com.openrs.dash.data.VehicleState
import kotlinx.coroutines.delay
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Start-stop on / off with confirmation from the car (#642, owner decisions). The car's state is CAN 0x2D8 byte 0 bit 7
 * ([com.openrs.dash.data.StartStop.latched]: set = switched off, the button lit). The app sends nothing while that state
 * is unknown (no 0x2D8 on this connection, or its frames stopped: [StartStop.reported], #748); when the car already
 * reads the asked state it sends the request without waiting, so the adapter saves the choice it keeps for every drive
 * (owner: the choice persists) and presses nothing. The firmware also reads 0x2D8 itself and presses the 0x260 button at
 * most once. The adapter's OK is acceptance only: success is the car reading the asked state on the same connection within
 * [WINDOW_MS], held for [HOLD_MS] (a press the car counts twice flips the bit and flips it back; the firmware needs two
 * 0x2D8 frames in a row too). Since a request goes out only while the car reads the other state, reading the asked state
 * later can only follow a change after the request. One request at a time in the app.
 *
 * The window is counted from the adapter's answer, since the firmware needs all of it after it accepts (#748). A
 * request that may still be carried out ([FirmwareFailure.mayBeCarriedOut]: the answer was lost after the write went
 * out) is watched the same way from its failure, as drive mode and ESC are (#694): the adapter saves the choice and
 * queues the press before it answers. Confirmed then names the missing answer; nothing seen is that failure. Nothing
 * is sent again.
 */
object StartStopCommand {
    sealed interface Outcome {
        /** 0x2D8 reads the asked state and held it for [HOLD_MS]. [unanswered]: the adapter's answer was missing (its failure text). */
        data class Confirmed(val afterMs: Long, val unanswered: String? = null) : Outcome
        /** Accepted, but 0x2D8 still read the other state when [waitedMs] ran out. */
        data class NotConfirmed(val waitedMs: Long) : Outcome
        /** The car already reads the asked state: sent only to save the choice (the adapter presses nothing). */
        data object Already : Outcome
        /** Nothing sent: the car's start-stop state is unknown (no 0x2D8 on this connection). */
        data object Refused : Outcome
        /** The adapter (or another request in this app) is busy with a 0x260 press. */
        data object Busy : Outcome
        /** The adapter refused or didn't answer. */
        data class Failed(val message: String) : Outcome
        /** The link dropped or was replaced while waiting for the car. */
        data object ConnectionLost : Outcome
        /** No command path: no openRS_ firmware, or firmware older than the start-stop command ([FirmwareStartStop]). */
        data object Unsupported : Outcome
    }

    /**
     * The firmware's read wait (≤ 1 s for a fresh 0x2D8) + its 300 ms press + its 1 s flip wait, plus 1 s for the next
     * 0x2D8 frame (about every 150 ms in the owner's export) to reach the app, counted from the adapter's answer (or
     * from the failure of a request that may still be carried out). Reaching the end is NOT CONFIRMED.
     */
    const val WINDOW_MS = 3_300L
    /** How long 0x2D8 must keep reading the asked state: more than two frames at the export's 150 ms. */
    const val HOLD_MS = 400L
    private const val POLL_MS = 100L

    private val inFlight = AtomicBoolean(false)

    suspend fun execute(
        api: FirmwareCommandSender?,
        on: Boolean,
        state: () -> VehicleState,
        connectionId: () -> Int = { com.openrs.dash.service.CanDataService.link.connectionEpoch },
        clock: (() -> Long)? = null,
        supported: () -> Boolean = { FirmwareStartStop.supported(com.openrs.dash.OpenRSDashApp.instance.firmwareVersionLabel.value) },
    ): Outcome {
        if (api == null || !supported()) return Outcome.Unsupported
        val wantLatched = !on   // latched = switched off
        fun wall() = clock?.invoke() ?: System.currentTimeMillis()
        StartStop.reported(state(), wall()) ?: return Outcome.Refused
        if (!inFlight.compareAndSet(false, true)) return Outcome.Busy
        try {
            // #720: any wait inside the sender happens here, before the starting state and the request time are read
            val link = connectionId()
            api.readyToSend()
            if (connectionId() != link) return Outcome.ConnectionLost
            var requestedAt = wall()
            var submittedNanos = System.nanoTime()
            var request = CommandTimer(clock)
            var now = StartStop.reported(state(), requestedAt) ?: return Outcome.Refused
            var refused = false
            val answer = FirmwareAnswer()
            val result = answer.send {
                if (api is LoggedCommandSender) api.setStartStop(on, onWrite = { submitted ->
                    submittedNanos = submitted
                    request = CommandTimer(clock)
                    requestedAt = wall()
                }) {
                    requestedAt = wall()
                    val live = StartStop.reported(state(), requestedAt)
                    refused = live == null || !supported()
                    if (live != null) now = live
                    !refused && connectionId() == link
                } else api.setStartStop(on)
            }
            if (refused) return Outcome.Refused
            if (connectionId() != link) return Outcome.ConnectionLost
            var unanswered: String? = null
            result.exceptionOrNull()?.let { e ->
                if (e is BusyException) return Outcome.Busy
                val text = FirmwareFailure.textOf(e)   // fixed text (#604)
                // With the car already on the asked state there is nothing to watch for: the failure stands
                if (now == wantLatched || !FirmwareFailure.mayBeCarriedOut(text)) return Outcome.Failed(text)
                unanswered = text
            }
            if (now == wantLatched) return Outcome.Already
            // An adapter wait must not consume the post-answer watch (#748).
            val watch = answer.watch(result, clock)
            var heldSince = -1L
            while (true) {
                val vs = state()
                val at = wall()
                val waited = watch.ms()
                if (!vs.isConnected || connectionId() != link) return Outcome.ConnectionLost
                // Live frames carry the arrival time, including those queued before the write.
                val after = vs.controlReceipts.startStop?.let { it - submittedNanos > 0L } ?: (api !is LoggedCommandSender)
                // The extra hold interval can finish an in-window match, never start a late one.
                if (waited > WINDOW_MS + HOLD_MS || (heldSince < 0 && waited > WINDOW_MS)) {
                    return unanswered?.let { Outcome.Failed(it) } ?: Outcome.NotConfirmed(request.ms())
                }
                if (after && StartStop.reported(vs, at) == wantLatched) {
                    if (heldSince < 0) heldSince = waited
                    if (waited - heldSince >= HOLD_MS) return Outcome.Confirmed(request.ms(), unanswered)
                } else {
                    heldSince = -1L
                }
                if (waited >= WINDOW_MS + HOLD_MS || (heldSince < 0 && waited >= WINDOW_MS)) {
                    return unanswered?.let { Outcome.Failed(it) } ?: Outcome.NotConfirmed(request.ms())
                }
                delay(POLL_MS)
            }
        } finally {
            inFlight.set(false)
        }
    }

    /** One line for the diagnostic log. */
    fun describe(on: Boolean, o: Outcome): String {
        val asked = if (on) "on" else "off"
        return when (o) {
            is Outcome.Confirmed -> "CONFIRMED start-stop $asked by CAN 0x2D8 (${o.afterMs} ms)" +
                (o.unanswered?.let { " — the adapter's answer was missing ($it); nothing sent again" } ?: "")
            is Outcome.NotConfirmed -> "NOT CONFIRMED — adapter accepted start-stop $asked, 0x2D8 didn't read it in ${o.waitedMs} ms"
            Outcome.Already -> "ALREADY — 0x2D8 reads start-stop $asked: sent to save the choice, nothing to press"
            Outcome.Refused -> "REFUSED — start-stop state unknown (no 0x2D8 report, or its frames stopped): nothing sent"
            Outcome.Busy -> "BUSY — a 0x260 press is already in progress"
            is Outcome.Failed -> "FAILED — ${o.message}"
            Outcome.ConnectionLost -> "CONNECTION LOST or replaced while waiting for the car"
            Outcome.Unsupported -> "UNSUPPORTED — no openRS_ firmware with the start-stop command: nothing sent"
        }
    }
}
