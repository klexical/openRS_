package com.openrs.dash.can

import com.openrs.dash.diagnostics.CarControl
import com.openrs.dash.diagnostics.CommandLog
import kotlinx.coroutines.CancellationException

/**
 * Puts every command to the adapter, and its answer, in the event log (#252): `cmd.sent` when the command is handed to
 * the sender and `cmd.reply` when the answer or the failure is back, whoever the caller is. The sender's wait for an
 * earlier command's late answer ([FirmwareCommandSender.readyToSend]) is taken before `cmd.sent`, so the line's time is
 * the write's, and the 20 s request window starts there. One wait can still follow the line: Bluetooth sends one command
 * at a time, so a command handed over while another is in flight is written after it, and its `cmd.reply` `ms` holds
 * that wait. The connection wraps its sender in this
 * once, so a caller can't send a command the log doesn't hold. The answer's text is never logged: a failure reads its
 * fixed [FirmwareFailure] text (#604), as the screen does.
 *
 * A new command is one more line here and one [CarControl] entry.
 */
internal class LoggedCommandSender(private val inner: FirmwareCommandSender) : FirmwareCommandSender {
    override suspend fun setDriveMode(mode: Int): Result<Unit> =
        logged(CarControl.DRIVE_MODE, CarControl.driveModeTarget(mode)) { inner.setDriveMode(mode) }

    override suspend fun setEscMode(mode: Int): Result<Unit> =
        logged(CarControl.ESC, CarControl.escTarget(mode)) { inner.setEscMode(mode) }

    override suspend fun setStartStop(on: Boolean): Result<Unit> =
        logged(CarControl.START_STOP, CarControl.startStopTarget(on)) { inner.setStartStop(on) }

    override suspend fun readyToSend() = inner.readyToSend()

    private suspend fun logged(control: CarControl, target: String, send: suspend () -> Result<Unit>): Result<Unit> {
        inner.readyToSend()
        val sent = CommandLog.sent(control, target)
        val result = try {
            send()
        } catch (e: CancellationException) {
            CommandLog.reply(sent, CANCELLED)   // the caller went away mid-send: the write may have gone out
            throw e
        }
        CommandLog.reply(sent, result.exceptionOrNull()?.let { if (it is BusyException) BUSY else FirmwareFailure.textOf(it) })
        return result
    }

    companion object {
        const val BUSY = "The adapter is busy with another change"
        const val CANCELLED = "The app stopped waiting for the answer"
    }
}
