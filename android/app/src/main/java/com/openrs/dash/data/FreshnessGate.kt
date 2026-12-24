package com.openrs.dash.data

/**
 * Per-drive freshness gate for polled (Mode 22) fields (rc.5, #184 / #187).
 *
 * The drive recorder samples at 1 Hz, but PCM DIDs refresh slower and VehicleState
 * keeps the last decoded value forever. Recording that held value every second
 * repeats one observation many times and, at drive start, can replay a reading
 * from before the drive existed.
 *
 * Live feeds use the elapsed arrival time to exclude reports received before or during
 * a pause. A wall clock correction cannot make those reports eligible or hide the next
 * decode. [takeIfFresh] retains wall-time ordering for feeds without transport receipts.
 *
 * The drive recorder also (N1, issue to be filed) raises the floor with [skip] on every fix it skips (paused, disconnected): a
 * decode made before the gap is never stored at the first fix after it. And it reads through [takeIfCurrent], which refuses a
 * decode older than twice the field's poll budget ([PolledFreshness], the rule the UI uses for STALE) — a long gap with the
 * link up can't store a held reading either.
 *
 * Not thread-safe — owned by the recorder's single sampling coroutine.
 */
class FreshnessGate(notBeforeMs: Long, notBeforeElapsedNanos: Long? = null) {
    private val consumed = HashMap<String, Long>()
    private val consumedSeq = HashMap<String, Long>()
    private var floorMs = notBeforeMs
    private var floorElapsed = notBeforeElapsedNanos

    /**
     * True exactly once per new decode of [tag] made after the floor; with [nowMs] and [maxAgeMs], also only while the decode is
     * at most [maxAgeMs] old (an older one is refused and left unconsumed).
     */
    fun takeIfFresh(tag: String, stamps: Map<String, Long>, nowMs: Long? = null, maxAgeMs: Long? = null): Boolean {
        val ts = stamps[tag] ?: return false
        if (ts <= floorMs) return false
        if (nowMs != null && maxAgeMs != null && nowMs - ts > maxAgeMs) return false
        val last = consumed[tag]
        if (last != null && ts <= last) return false
        consumed[tag] = ts
        return true
    }

    /** Use the receipt for the start or resume boundary and decode order for identity. An
     * adapter buffer can hold several reports. Its time alone cannot distinguish them. */
    internal fun takeReceipt(tag: String, vs: VehicleState, received: Long?): Boolean {
        val stamp = vs.fieldLastUpdateMs[tag] ?: return false
        val floor = floorElapsed
        if (received == null) return takeIfFresh(tag, vs.fieldLastUpdateMs)
        val eligible = if (floor != null) received > floor else stamp > floorMs
        if (!eligible) return false
        val seq = vs.decodeSeq[tag]
        if (seq == null) {
            if (stamp <= (consumed[tag] ?: Long.MIN_VALUE)) return false
        } else {
            if (seq <= (consumedSeq[tag] ?: 0L)) return false
            consumedSeq[tag] = seq
        }
        consumed[tag] = stamp
        return true
    }

    /** [takeIfFresh] with the poll-schedule age limit for [tag]: twice its refresh period at the current engine state. */
    fun takeIfCurrent(tag: String, vs: VehicleState, nowMs: Long, elapsedNow: Long? = null): Boolean {
        val maxAge = 2 * PolledFreshness.refreshMs(tag, vs.rpm > com.openrs.dash.can.ObdConstants.FAST_POLL_MIN_RPM)
        vs.fieldAgeMs(tag, nowMs, elapsedNow)?.let { if (it !in 0L..maxAge) return false }
        return takeReceipt(tag, vs, vs.polledElapsedNanos(tag))
    }

    /** A fix was skipped at [nowMs] (paused, disconnected): nothing decoded up to then may be taken afterwards. */
    fun skip(nowMs: Long, elapsedNanos: Long? = null) {
        if (nowMs > floorMs) floorMs = nowMs
        if (elapsedNanos != null && elapsedNanos > (floorElapsed ?: Long.MIN_VALUE)) floorElapsed = elapsedNanos
    }
}
