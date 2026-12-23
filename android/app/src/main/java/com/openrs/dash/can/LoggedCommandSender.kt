package com.openrs.dash.can

import com.openrs.dash.diagnostics.CarControl
import com.openrs.dash.diagnostics.CommandLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Follows one command across dispatcher changes. Check again at the actual write, after any queue or connect. */
internal class CommandPermit(
    private val accepted: () -> Unit = {},
    val valid: () -> Boolean,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<CommandPermit> {
        /** A readiness check may itself observe cancellation. Reuse it at the post-preparation boundary. */
        fun eligible(context: CoroutineContext): Boolean {
            context.ensureActive()
            val eligible = context[Key]?.valid?.invoke() != false
            context.ensureActive()
            return eligible
        }

        /** Evaluate under the transport's final lock. No attribution if the local stack refuses submission. */
        suspend fun submit(write: () -> Boolean): Boolean {
            val context = kotlin.coroutines.coroutineContext
            if (!eligible(context)) return false
            // Never hold the event log lock across a socket write or a call into the Bluetooth stack.
            if (!write()) return false
            context[Key]?.accepted?.invoke()
            return true
        }

        fun refused() = Result.failure<Unit>(FirmwareCommandException(FirmwareFailure.NOT_CONNECTED))
    }
}

/**
 * The production transports call [CommandPermit.submit] after the BLE queue or HTTP connect. Until then
 * the tap has no command id, and a manual mode change has no new request to be attributed to (#252).
 * Only fixed failure text enters the log. A plain test sender has no transport queue, so dispatch is its write.
 */
internal class LoggedCommandSender(
    private val inner: FirmwareCommandSender,
    private val permit: CommandPermit? = null,
) : FirmwareCommandSender {
    override suspend fun setDriveMode(mode: Int): Result<Unit> = setDriveMode(mode) {}

    suspend fun setDriveMode(mode: Int, onWrite: (Long) -> Unit): Result<Unit> =
        logged(CarControl.DRIVE_MODE, CarControl.driveModeTarget(mode), onWrite) { inner.setDriveMode(mode) }

    override suspend fun setEscMode(mode: Int): Result<Unit> = setEscMode(mode) { true }

    suspend fun setEscMode(mode: Int, onWrite: (Long) -> Unit = {}, ready: () -> Boolean): Result<Unit> =
        logged(CarControl.ESC, CarControl.escTarget(mode), onWrite, ready = ready) { inner.setEscMode(mode) }

    override suspend fun setStartStop(on: Boolean): Result<Unit> = setStartStop(on) { true }

    suspend fun setStartStop(on: Boolean, onWrite: (Long) -> Unit = {}, ready: () -> Boolean): Result<Unit> =
        logged(CarControl.START_STOP, CarControl.startStopTarget(on), onWrite, ready = ready) { inner.setStartStop(on) }

    override suspend fun readyToSend() = inner.readyToSend()

    private suspend fun logged(
        control: CarControl, target: String, onWrite: (Long) -> Unit = {},
        ready: () -> Boolean = { true }, send: suspend () -> Result<Unit>,
    ): Result<Unit> {
        inner.readyToSend()
        var sent: CommandLog.Sent? = null
        val attempt = CommandLog.attemptId()
        fun accepted() {
            synchronized(CommandLog) {
                if (CommandLog.attemptId() != attempt) return
                val submitted = System.nanoTime()
                onWrite(submitted)
                sent = CommandLog.sent(control, target, submitted)
            }
        }
        val write = CommandPermit(::accepted) { sent == null && CommandLog.attemptId() == attempt &&
            permit?.valid?.invoke() != false && ready() }
        val result = try {
            if (permit == null) {
                if (!ready()) return CommandPermit.refused()
                accepted()
                send()
            } else if (!permit.valid()) CommandPermit.refused()
            else withContext(write) { send() }
        } catch (e: CancellationException) {
            sent?.let { CommandLog.reply(it, CANCELLED) }
            throw e
        }
        sent?.let { attempt ->
            CommandLog.reply(attempt, result.exceptionOrNull()?.let { if (it is BusyException) BUSY else FirmwareFailure.textOf(it) })
        }
        return result
    }

    companion object {
        const val BUSY = "The adapter is busy with another change"
        const val CANCELLED = "The app stopped waiting for the answer"
    }
}
