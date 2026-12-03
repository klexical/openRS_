package com.openrs.dash.can

/**
 * One CAN frame the connection passes on: its ID, its data, and [atRelMs], the session time its line was read from the
 * link (`DiagnosticLogger.sessionRelMs()` there, #767). The frame reaches its collector through a buffer, so the time it
 * is applied and logged is later than the time it arrived; the raw log, the trace and the inventory use [atRelMs].
 * Destructures as `(id, data)`.
 */
class ReceivedFrame(val id: Int, val data: ByteArray, val atRelMs: Long) {
    operator fun component1(): Int = id
    operator fun component2(): ByteArray = data
}
