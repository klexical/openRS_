package com.openrs.dash.can

import kotlinx.coroutines.CompletableDeferred

/**
 * Outstanding PCM Mode 22 requests, oldest first (#216). A service-0x22 negative response (`7F 22 xx`) doesn't echo
 * the DID, so it can only be charged to a request when *which* request it answers is unambiguous:
 *  - a request registered before its write is [withdraw]n when the write fails — it never reached the bus;
 *  - a positive reply echoes its DID and resolves only that DID's oldest request;
 *    it also ends the poller's wait ([Request.paced]) for that DID's newest request (#736);
 *  - a request unanswered for [maxAgeMs] **lapses**: it stops pacing the poller but stays a possible owner of every later
 *    NRC. No timeout releases it (a configured time is not a bound on when an ECU answers). It is released only by its
 *    own positive reply or by the **reply order** below;
 *  - **reply order (#366):** the module answers its requests one at a time, in the order they reach it, so once a
 *    request is answered, every request that was on the bus before it was sent can no longer be answered. A positive
 *    reply to request R therefore releases every request whose write had returned ([written]) before R was registered:
 *    R's write came after theirs. R is the oldest request of the answered DID, lapsed or waiting: a lapsed request may
 *    answer late, so the answer may be its. A request whose write was still under way when R was registered (the poller and a
 *    probe write from different coroutines) is not released by R. Evidence: in five sessions' raw logs (four over
 *    Bluetooth, one over Wi-Fi) every positive came within 1.15 s of its DID's newest request, no DID ever got two
 *    replies between two of its requests, replies never came out of request order, and no `7F 22 78` was seen (#366);
 *  - a request that got `7F 22 78` (response pending) [pending] keeps waiting for its final reply without a time limit,
 *    and the reply order does not release it (the module may still be working on it);
 *  - the queues are capped (memory, not ownership): an evicted request leaves the ledger **unresolved** until the
 *    reply order releases it like any other (a request evicted before its write returned: until [clear]);
 *  - an NRC is attributed only when none of the above applies and every request still waiting is for one DID.
 * Consequence: after an unanswered request, NRC suppression pauses only until a later request is answered; positive
 * replies keep updating readings regardless. [REPLY_WINDOW_MS] only paces the poller — it is a resource limit, not
 * proof of which request a reply answers. The poller and the frame loop run on different coroutines, hence the lock.
 */
class PcmRequestLedger(private val maxAgeMs: Long = 2_000L) {
    class Request internal constructor(val did: Int, val sentAtMs: Long, internal val seq: Long) {
        /** Completed when a final reply (positive, or an NRC attributed to it) arrives. */
        val reply = CompletableDeferred<Unit>()
        /**
         * The poller's wait ([REPLY_WINDOW_MS]): completed with [reply], and also when a positive for this DID resolves an
         * older request of it while this is its newest (#736). After one lost reply of a DID polled more often than
         * [maxAgeMs] (TIP, twice per round), each answer resolves the request before it, so waiting on [reply] would cost
         * the whole window for every later request of that DID. Pacing only: which request a reply answers is unchanged.
         */
        val paced = CompletableDeferred<Unit>()
        internal fun finish() { reply.complete(Unit); paced.complete(Unit) }
        /** Got a response-pending: waits for its final reply without a time limit. */
        internal var awaitingFinal = false
        /** The ledger's order number when this request's write returned ([written]); 0 = not yet. */
        internal var writtenSeq = 0L
    }

    private val outstanding = ArrayDeque<Request>()
    private val lapsed = ArrayDeque<Request>()        // unanswered requests, oldest first
    private var seq = 0L                              // order of registrations and returned writes
    /** Dropped unresolved (queue cap): the latest [Request.writtenSeq] among them, [Long.MAX_VALUE] if one wasn't written. */
    private var evictedUpTo = 0L
    private val evicted get() = evictedUpTo != 0L

    /** [did] is being written to the bus at [nowMs]; [withdraw] it if the write fails. */
    @Synchronized fun sent(did: Int, nowMs: Long): Request {
        val r = Request(did, nowMs, ++seq)
        outstanding.addLast(r)
        if (outstanding.size > MAX_TRACKED) evict(outstanding.removeFirst())
        return r
    }

    /**
     * [r]'s write returned (sent or possibly delivered, or failed uncertain): it is on the bus, or never will be, before
     * any request registered from now on. Only a written request can be released by the reply order.
     */
    @Synchronized fun written(r: Request) { if (r.writtenSeq == 0L) r.writtenSeq = ++seq }

    /** The write for [r] failed: it can't own a reply. */
    @Synchronized fun withdraw(r: Request) { outstanding.remove(r) }

    /**
     * A positive reply echoed [did]: its oldest waiting request is answered — or, if none is waiting, a lapsed one (a
     * late answer). False = neither (unsolicited, or an evicted request's).
     */
    @Synchronized fun positive(did: Int): Boolean {
        // Which of this DID's requests the answer is for isn't said (a lapsed one may answer late), so the reply order
        // releases only what was written before the oldest of them, lapsed or waiting
        val oldest = (lapsed.filter { it.did == did } + outstanding.filter { it.did == did }).minByOrNull { it.seq }
        val i = outstanding.indexOfFirst { it.did == did }
        if (i >= 0) {
            val r = outstanding.removeAt(i)
            r.finish()
            outstanding.lastOrNull { it.did == did }?.paced?.complete(Unit)
            releaseBefore(oldest ?: r)
            return true
        }
        val j = lapsed.indexOfFirst { it.did == did }
        if (j >= 0) { val r = lapsed.removeAt(j); releaseBefore(oldest ?: r); return true }
        return false
    }

    /**
     * Reply order (#366): [answered] (or a newer request of its DID) was answered, so no request written before [answered]
     * was registered can be any more.
     */
    private fun releaseBefore(answered: Request) {
        val gone = { q: Request -> q.writtenSeq != 0L && q.writtenSeq < answered.seq && !q.awaitingFinal }
        outstanding.filter(gone).forEach { outstanding.remove(it); it.finish() }
        lapsed.removeAll(gone)
        if (evictedUpTo < answered.seq) evictedUpTo = 0L
    }

    private fun evict(r: Request) {
        val upTo = if (r.writtenSeq == 0L) Long.MAX_VALUE else r.writtenSeq
        if (upTo > evictedUpTo) evictedUpTo = upTo
    }

    /** `7F 22 78` (response pending): which request it belongs to isn't said — every waiting request keeps waiting. */
    @Synchronized fun pending(nowMs: Long) {
        prune(nowMs)
        outstanding.forEach { it.awaitingFinal = true }
    }

    /**
     * A final negative reply at [nowMs]: the DID it answers, or null when nothing is waiting, the waiting requests are
     * for different DIDs, or an unanswered (lapsed / evicted) request may still be answering — ambiguous, it must not
     * count against any of them.
     */
    @Synchronized fun negative(nowMs: Long): Int? {
        prune(nowMs)
        if (evicted || lapsed.isNotEmpty()) return null
        val first = outstanding.firstOrNull() ?: return null
        if (outstanding.any { it.did != first.did }) return null
        outstanding.removeFirst().finish()
        return first.did
    }

    /** The requests still waiting for a final reply, oldest first (request capture's turn, #209). */
    @Synchronized fun outstandingRequests(): List<Request> = outstanding.toList()

    /** DIDs that may own a reply at [nowMs], lapsed first (diagnostics for an ambiguous NRC). */
    @Synchronized fun waiting(nowMs: Long): List<Int> { prune(nowMs); return lapsed.map { it.did } + outstanding.map { it.did } }

    /** True while an earlier request is unresolved (lapsed or evicted): NRCs are charged to nobody. */
    @Synchronized fun unresolved(nowMs: Long): Boolean { prune(nowMs); return evicted || lapsed.isNotEmpty() }

    @Synchronized fun clear() { outstanding.clear(); lapsed.clear(); evictedUpTo = 0L }

    private fun prune(nowMs: Long) {
        val expired = outstanding.filter { !it.awaitingFinal && nowMs - it.sentAtMs > maxAgeMs }
        expired.forEach { outstanding.remove(it); lapsed.addLast(it) }
        while (lapsed.size > MAX_TRACKED) evict(lapsed.removeFirst())
    }

    companion object {
        /**
         * Poll pacing: how long the poller waits for a reply before sending the next PCM request — only after a write the
         * transport reported as sent; a possibly delivered one is paced by the batch gap alone (#333). Not ownership.
         */
        const val REPLY_WINDOW_MS = 300L
        /** Queue cap (memory). Overflow marks the ledger unresolved until the reply order releases the dropped requests. */
        const val MAX_TRACKED = 32
    }
}
