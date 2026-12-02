package com.openrs.dash.can

import com.openrs.dash.data.VehicleState
import kotlinx.coroutines.delay
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Start-stop on / off with confirmation from the car (#642, owner decisions). The car's state is CAN 0x2D8 byte 0 bit 7
 * ([com.openrs.dash.data.StartStop.latched]: set = switched off, the button lit). The app sends nothing while that state
 * is unknown; when the car already reads the asked state it sends the request without waiting, so the adapter saves the
 * choice it keeps for every drive (owner: the choice persists) and presses nothing. The firmware also reads 0x2D8
 * itself and presses the 0x260 button at most once. The adapter's OK is acceptance only: success is the car reading the asked state on the same connection within
 * [WINDOW_MS], held for [HOLD_MS] (a press the car counts twice flips the bit and flips it back; the firmware needs two
 * 0x2D8 frames in a row too). Since a request goes out only while the car reads the other state, reading the asked state
 * later can only follow a change after the request. One request at a time in the app.
 */
object StartStopCommand {
    sealed interface Outcome {
        /** 0x2D8 reads the asked state and held it for [HOLD_MS]. */
        data class Confirmed(val afterMs: Long) : Outcome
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
     * 0x2D8 frame (about every 150 ms in the owner's export) to reach the app. Reaching the end is NOT CONFIRMED.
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
        clock: () -> Long = System::currentTimeMillis,
        supported: () -> Boolean = { FirmwareStartStop.supported(com.openrs.dash.OpenRSDashApp.instance.firmwareVersionLabel.value) },
    ): Outcome {
        if (api == null || !supported()) return Outcome.Unsupported
        val wantLatched = !on   // latched = switched off
        state().startStop.latched ?: return Outcome.Refused
        if (!inFlight.compareAndSet(false, true)) return Outcome.Busy
        try {
            // #720: any wait inside the sender happens here, before the starting state and the request time are read
            api.readyToSend()
            val now = state().startStop.latched ?: return Outcome.Refused
            val link = connectionId()
            val requestedAt = clock()
            api.setStartStop(on).exceptionOrNull()?.let { e ->
                return if (e is BusyException) Outcome.Busy else Outcome.Failed(FirmwareFailure.textOf(e))   // fixed text (#604)
            }
            if (now == wantLatched) return Outcome.Already
            var heldSince = -1L
            while (true) {
                val vs = state()
                val elapsed = clock() - requestedAt
                if (!vs.isConnected || connectionId() != link) return Outcome.ConnectionLost
                if (vs.startStop.latched == wantLatched) {
                    if (heldSince < 0) heldSince = elapsed
                    if (elapsed - heldSince >= HOLD_MS) return Outcome.Confirmed(elapsed)
                } else {
                    heldSince = -1L
                }
                if (elapsed >= WINDOW_MS + HOLD_MS || (heldSince < 0 && elapsed >= WINDOW_MS)) return Outcome.NotConfirmed(elapsed)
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
            is Outcome.Confirmed -> "CONFIRMED start-stop $asked by CAN 0x2D8 (${o.afterMs} ms)"
            is Outcome.NotConfirmed -> "NOT CONFIRMED — adapter accepted start-stop $asked, 0x2D8 didn't read it in ${o.waitedMs} ms"
            Outcome.Already -> "ALREADY — 0x2D8 reads start-stop $asked: sent to save the choice, nothing to press"
            Outcome.Refused -> "REFUSED — start-stop state unknown (no 0x2D8 report): nothing sent"
            Outcome.Busy -> "BUSY — a 0x260 press is already in progress"
            is Outcome.Failed -> "FAILED — ${o.message}"
            Outcome.ConnectionLost -> "CONNECTION LOST or replaced while waiting for the car"
            Outcome.Unsupported -> "UNSUPPORTED — no openRS_ firmware with the start-stop command: nothing sent"
        }
    }
}
