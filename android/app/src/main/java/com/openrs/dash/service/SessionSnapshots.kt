package com.openrs.dash.service

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * One connection session's row and its periodic snapshots (#719). The session's job exists before it runs, so a
 * [stop] right after a [start] cancels it: the id and the job used to be set later, from inside an IO coroutine, and a
 * stop that came first cancelled nothing, leaving a snapshot loop writing for the life of the service. One job at a
 * time: a new [start] ends the one before. The job that opened a session closes it, whatever ends it.
 *
 * [open] writes the session's row and returns its id; [snapshot] writes one snapshot for it; [close] writes its end.
 * A failure in any of them is theirs to log; here it only ends that step.
 */
internal class SessionSnapshots(
    private val scope: CoroutineScope,
    private val dispatcher: CoroutineDispatcher,
    private val periodMs: Long = 5_000L,
    private val open: suspend () -> Long,
    private val snapshot: suspend (Long) -> Unit,
    private val close: suspend (Long) -> Unit,
) {
    private val lock = Any()
    private var job: Job? = null

    /** The open session's id, or -1 when there is none (not started, stopped, or its row not yet written). */
    @Volatile var sessionId: Long = -1L
        private set

    fun start() = synchronized(lock) {
        stopLocked()
        val j = scope.launch(dispatcher, start = CoroutineStart.LAZY) {
            val me = coroutineContext.job
            var id = -1L
            try {
                id = open()
                synchronized(lock) { if (job === me) sessionId = id }
                while (isActive) {
                    delay(periodMs)
                    try { snapshot(id) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { }
                }
            } finally {
                if (id >= 0) withContext(NonCancellable) { try { close(id) } catch (_: Exception) { } }
            }
        }
        job = j
        j.start()
    }

    fun stop() = synchronized(lock) { stopLocked() }

    private fun stopLocked() {
        job?.cancel()
        job = null
        sessionId = -1L
    }
}
