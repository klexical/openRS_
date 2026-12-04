package com.openrs.dash

import com.openrs.dash.can.NrcTracker
import com.openrs.dash.can.ObdConstants
import com.openrs.dash.can.PcmRequestLedger
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class NrcTrackerTest {

    private lateinit var tracker: NrcTracker

    @Before
    fun setUp() {
        tracker = NrcTracker()
    }

    // ── NRC 0x31 (requestOutOfRange) ────────────────────────────────────────

    @Test
    fun `NRC 0x31 suppresses after 2 consecutive attributed occurrences`() {
        assertFalse(tracker.recordNrc(0x03ED, NrcTracker.NRC_REQUEST_OUT_OF_RANGE, 500L))   // one alone never suppresses (#216)
        val suppressed = tracker.recordNrc(0x03ED, NrcTracker.NRC_REQUEST_OUT_OF_RANGE, 1000L)
        assertTrue(suppressed)
        assertTrue(tracker.isSuppressed(0x03ED))
    }

    // ── NRC 0x33 (securityAccessDenied) ─────────────────────────────────────

    @Test
    fun `NRC 0x33 suppresses after 2 consecutive attributed occurrences`() {
        assertFalse(tracker.recordNrc(0x1E8A, NrcTracker.NRC_SECURITY_ACCESS_DENIED, 1500L))
        val suppressed = tracker.recordNrc(0x1E8A, NrcTracker.NRC_SECURITY_ACCESS_DENIED, 2000L)
        assertTrue(suppressed)
        assertTrue(tracker.isSuppressed(0x1E8A))
    }

    // ── NRC 0x22 (conditionsNotCorrect) ─────────────────────────────────────

    @Test
    fun `NRC 0x22 suppresses after 3 consecutive occurrences`() {
        assertFalse(tracker.recordNrc(0x0462, NrcTracker.NRC_CONDITIONS_NOT_CORRECT, 1000L))
        assertFalse(tracker.isSuppressed(0x0462))

        assertFalse(tracker.recordNrc(0x0462, NrcTracker.NRC_CONDITIONS_NOT_CORRECT, 2000L))
        assertFalse(tracker.isSuppressed(0x0462))

        assertTrue(tracker.recordNrc(0x0462, NrcTracker.NRC_CONDITIONS_NOT_CORRECT, 3000L))
        assertTrue(tracker.isSuppressed(0x0462))
    }

    // ── Unknown NRC codes ───────────────────────────────────────────────────

    @Test
    fun `unknown NRC codes do not suppress`() {
        assertFalse(tracker.recordNrc(0x03EC, 0x12, 1000L))
        assertFalse(tracker.recordNrc(0x03EC, 0x14, 2000L))
        assertFalse(tracker.recordNrc(0x03EC, 0x72, 3000L))
        assertFalse(tracker.isSuppressed(0x03EC))
    }

    // ── isSuppressed edge cases ─────────────────────────────────────────────

    @Test
    fun `isSuppressed returns false for unknown DIDs`() {
        assertFalse(tracker.isSuppressed(0xFFFF))
        assertFalse(tracker.isSuppressed(0x0000))
    }

    // ── reset ───────────────────────────────────────────────────────────────

    @Test
    fun `reset clears all suppressed state`() {
        repeat(2) { tracker.recordNrc(0x03ED, NrcTracker.NRC_REQUEST_OUT_OF_RANGE, 1000L) }
        repeat(2) { tracker.recordNrc(0x03EE, NrcTracker.NRC_REQUEST_OUT_OF_RANGE, 2000L) }
        assertTrue(tracker.isSuppressed(0x03ED))
        assertTrue(tracker.isSuppressed(0x03EE))

        tracker.reset()
        assertFalse(tracker.isSuppressed(0x03ED))
        assertFalse(tracker.isSuppressed(0x03EE))
        assertTrue(tracker.getSuppressed().isEmpty())
    }

    @Test
    fun `reset clears consecutive counts for NRC 0x22`() {
        // Accumulate 2 of 3 needed
        tracker.recordNrc(0x0462, NrcTracker.NRC_CONDITIONS_NOT_CORRECT, 1000L)
        tracker.recordNrc(0x0462, NrcTracker.NRC_CONDITIONS_NOT_CORRECT, 2000L)

        tracker.reset()

        // Should need 3 fresh occurrences again
        assertFalse(tracker.recordNrc(0x0462, NrcTracker.NRC_CONDITIONS_NOT_CORRECT, 3000L))
        assertFalse(tracker.recordNrc(0x0462, NrcTracker.NRC_CONDITIONS_NOT_CORRECT, 4000L))
        assertTrue(tracker.recordNrc(0x0462, NrcTracker.NRC_CONDITIONS_NOT_CORRECT, 5000L))
    }

    // ── getSuppressed snapshot ──────────────────────────────────────────────

    @Test
    fun `getSuppressed returns correct records`() {
        repeat(2) { tracker.recordNrc(0x03ED, NrcTracker.NRC_REQUEST_OUT_OF_RANGE, 1000L) }
        repeat(2) { tracker.recordNrc(0xF422, NrcTracker.NRC_REQUEST_OUT_OF_RANGE, 2000L) }

        val map = tracker.getSuppressed()
        assertEquals(2, map.size)

        val rec = map[0x03ED]!!
        assertEquals(0x03ED, rec.did)
        assertEquals(NrcTracker.NRC_REQUEST_OUT_OF_RANGE, rec.nrcCode)
        assertEquals(1000L, rec.firstSeenMs)
        assertEquals(2, rec.suppressedAfterCount)
    }

    // ── Duplicate and idempotency ───────────────────────────────────────────

    @Test
    fun `recordNrc returns false for already-suppressed DID`() {
        assertFalse(tracker.recordNrc(0x03ED, NrcTracker.NRC_REQUEST_OUT_OF_RANGE, 500L))
        assertTrue(tracker.recordNrc(0x03ED, NrcTracker.NRC_REQUEST_OUT_OF_RANGE, 1000L))
        assertFalse(tracker.recordNrc(0x03ED, NrcTracker.NRC_REQUEST_OUT_OF_RANGE, 2000L))

        // Record stays unchanged
        assertEquals(1000L, tracker.getSuppressed()[0x03ED]!!.firstSeenMs)
    }

    @Test
    fun `negative DID values are rejected`() {
        assertFalse(tracker.recordNrc(-1, NrcTracker.NRC_REQUEST_OUT_OF_RANGE, 1000L))
        assertFalse(tracker.isSuppressed(-1))
    }

    // ── extractDid (ObdConstants helper) ────────────────────────────────────

    @Test
    fun `extractDid parses SLCAN query strings`() {
        assertEquals(0x03ED, ObdConstants.extractDid("t7E08032203ED00000000\r"))
        assertEquals(0x03EE, ObdConstants.extractDid("t7E08032203EE00000000\r"))
        assertEquals(0xF422, ObdConstants.extractDid("t7E080322F42200000000\r"))
        assertEquals(0x4028, ObdConstants.extractDid("t72680322402800000000\r"))
    }

    @Test
    fun `extractDid returns null for short strings`() {
        assertNull(ObdConstants.extractDid("t7E0803"))
        assertNull(ObdConstants.extractDid(""))
    }

    @Test
    fun `a positive reply clears the count and recovers a suppressed DID`() {
        tracker.recordNrc(0x03EF, NrcTracker.NRC_REQUEST_OUT_OF_RANGE, 1000L)
        tracker.recordPositive(0x03EF)
        assertFalse("count reset by the positive reply", tracker.recordNrc(0x03EF, NrcTracker.NRC_REQUEST_OUT_OF_RANGE, 2000L))
        assertTrue(tracker.recordNrc(0x03EF, NrcTracker.NRC_REQUEST_OUT_OF_RANGE, 3000L))
        assertTrue(tracker.recordPositive(0x03EF))
        assertFalse(tracker.isSuppressed(0x03EF))
    }

    @Test
    fun `a suppressed DID is re-probed after REPROBE_MS and one more rejection suppresses it again`() {
        repeat(2) { tracker.recordNrc(0x03ED, NrcTracker.NRC_REQUEST_OUT_OF_RANGE, 1000L) }
        assertFalse(tracker.shouldPoll(0x03ED, 1000L + NrcTracker.REPROBE_MS - 1))
        assertTrue(tracker.shouldPoll(0x03ED, 1000L + NrcTracker.REPROBE_MS))
        assertTrue(tracker.recordNrc(0x03ED, NrcTracker.NRC_REQUEST_OUT_OF_RANGE, 70_000L))
    }

    @Test
    fun `response pending 0x78 never counts`() {
        repeat(5) { assertFalse(tracker.recordNrc(0x0466, NrcTracker.NRC_RESPONSE_PENDING, 1000L)) }
        assertFalse(tracker.isSuppressed(0x0466))
    }

    @Test
    fun `ledger — the A, B, C counterexample — while A's write has not returned, a late NRC for A is never attributed to C`() {
        val l = PcmRequestLedger()
        l.sent(0x0A0A, 0); l.sent(0x0B0B, 100)
        assertTrue(l.positive(0x0B0B))                                // B answered: only B is resolved
        l.sent(0x0C0C, 200)
        assertNull(l.negative(300))                                   // A or C? ambiguous — nobody is charged
    }

    @Test
    fun `ledger — a single outstanding request owns the NRC`() {
        val l = PcmRequestLedger()
        l.sent(0x03ED, 0)
        assertEquals(0x03ED, l.negative(160))
        assertNull(l.negative(170))                                   // nothing outstanding any more
    }

    @Test
    fun `ledger — repeated queries of one DID are unambiguous`() {
        val l = PcmRequestLedger()
        l.sent(0x03ED, 0); l.sent(0x03ED, 1_000)
        assertEquals(0x03ED, l.negative(1_100))
        assertEquals(0x03ED, l.negative(1_200))
        assertNull(l.negative(1_300))
    }

    @Test
    fun `ledger — a positive reply resolves only its own DID, unanswered requests age out`() {
        val l = PcmRequestLedger(maxAgeMs = 2_000L)
        l.sent(0x0466, 0); l.sent(0x0462, 100)
        assertTrue(l.positive(0x0462))
        assertEquals(0x0466, l.negative(500))                         // 0466 is still the only one waiting
        l.sent(0x0461, 1_000)
        assertFalse(l.positive(0x9999))                               // unsolicited — changes nothing
        assertEquals(0x0461, l.negative(3_500 - 600))
        l.sent(0x0318, 4_000)
        assertNull(l.negative(6_100))                                 // older than maxAge: no reply ever came
    }

    @Test
    fun `ledger — after a lost reply, the DID's next answer ends the newest request's pacing wait, ownership unchanged (#736)`() {
        val l = PcmRequestLedger(maxAgeMs = 2_000L)
        val lost = l.sent(0x033E, 0); val next = l.sent(0x033E, 600)  // TIP twice per round, the first one lost
        assertTrue(l.positive(0x033E))
        assertTrue(lost.reply.isCompleted); assertFalse(next.reply.isCompleted)   // the oldest is resolved, as before
        assertTrue("the poller waits no longer for the newest", next.paced.isCompleted)
        assertEquals(listOf(0x033E), l.waiting(700))                  // the newest still owns a later reply
        assertTrue(l.positive(0x033E)); assertTrue(next.reply.isCompleted)
    }

    // ── Expiry never creates ownership (2026-10-29 corrections): the ledger boundary counterexample ──

    @Test
    fun `ledger — A at 0, B at 1900, A's late NRC at 2101 is not charged to B`() {
        val l = PcmRequestLedger(maxAgeMs = 2_000L)
        l.sent(0x0A0A, 0); l.sent(0x0B0B, 1_900)
        // Before: A was pruned at 2 s, leaving B as the only request waiting — A's rejection was charged to B
        assertNull(l.negative(2_101))
        assertEquals(listOf(0x0A0A, 0x0B0B), l.waiting(2_101))        // A is still a possible owner, B still waiting
    }

    @Test
    fun `ledger — response pending then a late final NRC after B was sent is ambiguous`() {
        val l = PcmRequestLedger(maxAgeMs = 2_000L)
        l.sent(0x0A0A, 0)
        l.pending(50)                                                 // 7F 22 78 — the server is still working on A
        l.sent(0x0B0B, 1_900)
        assertNull(l.negative(2_101))                                 // A's final reply or B's? nobody is charged
    }

    @Test
    fun `ledger — an unanswered request blocks attribution until its own positive reply, never until a time passes`() {
        val l = PcmRequestLedger(maxAgeMs = 2_000L)
        l.sent(0x0A0A, 0)
        l.sent(0x0B0B, 2_500)
        assertNull(l.negative(2_600))                                 // A lapsed but may still answer
        l.sent(0x0B0B, 3_000)
        assertTrue(l.positive(0x0A0A))                                // A's late positive: A is resolved
        assertEquals(0x0B0B, l.negative(3_100))                       // only B (repeats) can own it now
        l.sent(0x0C0C, 4_000)                                         // C never answers
        assertNull(l.negative(6_200))                                 // C lapsed at 6 s: ambiguous
        // The 2026-10-29 version released C after a 5 s hold and charged the next lone request; no hold any more
        l.sent(0x0D0D, 60_000)
        assertNull(l.negative(60_100))
        assertNull(l.negative(600_000))
        assertTrue(l.unresolved(600_000))
    }

    // ── Follow-up (2026-10-29 review): no time-based release of uncertainty at all ──

    @Test
    fun `ledger — A at 0, B at 6900, A's late NRC at 7101 is not charged to B (beyond the old 5 s hold)`() {
        val l = PcmRequestLedger(maxAgeMs = 2_000L)
        l.sent(0x0A0A, 0); l.sent(0x0B0B, 6_900)
        assertEquals(listOf(0x0A0A, 0x0B0B), l.waiting(7_101))
        assertNull(l.negative(7_101))
    }

    @Test
    fun `ledger — repeated response-pending never lets a later request take the final NRC`() {
        val l = PcmRequestLedger(maxAgeMs = 2_000L)
        l.sent(0x0A0A, 0)
        for (t in listOf(50L, 4_000L, 9_000L, 14_000L)) l.pending(t)  // 7F 22 78 again and again
        l.sent(0x0B0B, 20_000)
        assertNull(l.negative(20_100))
        l.sent(0x0C0C, 39_000)                                        // long after every former hold: still A's?
        assertNull(l.negative(39_100))
    }

    @Test
    fun `ledger — a lone request that got response-pending owns the final NRC however late`() {
        val l = PcmRequestLedger(maxAgeMs = 2_000L)
        l.sent(0x03EE, 0)
        l.pending(50)
        assertEquals(0x03EE, l.negative(30_000))                      // it never lapses while pending, nothing else waits
    }

    @Test
    fun `ledger — queue eviction leaves the session unresolved, later positives can't clear it`() {
        val l = PcmRequestLedger(maxAgeMs = 2_000L)
        for (i in 0 until 40) l.sent(0x1000 + i, i.toLong())          // 40 unanswered requests: 8 evicted
        for (i in 0 until 40) l.positive(0x1000 + i)                   // every DID answers late
        l.sent(0x0B0B, 100)
        assertNull(l.negative(150))                                   // an evicted request could still own it
        assertTrue(l.unresolved(150))
        l.clear()                                                     // a new connection starts a new ledger
        l.sent(0x0B0B, 200)
        assertEquals(0x0B0B, l.negative(250))
    }

    // ── Reply order (#366): the PCM answers its requests in the order they reach it ──────────────────────────────────

    private fun PcmRequestLedger.sentAndWritten(did: Int, nowMs: Long) = sent(did, nowMs).also { written(it) }

    @Test
    fun `ledger — reply order — B answered after A's write returned, so A can't answer any more and C owns the NRC`() {
        val l = PcmRequestLedger()
        l.sentAndWritten(0x0A0A, 0); l.sentAndWritten(0x0B0B, 100)
        assertTrue(l.positive(0x0B0B))
        l.sentAndWritten(0x0C0C, 200)
        assertEquals(listOf(0x0C0C), l.waiting(250))
        assertEquals(0x0C0C, l.negative(300))
    }

    @Test
    fun `ledger — reply order — a lapsed request is released by the next answer to a later request, never by time`() {
        val l = PcmRequestLedger(maxAgeMs = 2_000L)
        l.sentAndWritten(0x0462, 0)                                   // never answered
        l.sentAndWritten(0x03ED, 60_000)
        assertNull("lapsed, nothing later answered yet: ambiguous", l.negative(60_100))
        assertTrue(l.unresolved(60_100))
        l.sentAndWritten(0x033E, 61_000)
        assertTrue(l.positive(0x033E))
        assertFalse("a later request was answered", l.unresolved(61_100))
        l.sentAndWritten(0x03ED, 62_000)
        assertEquals(0x03ED, l.negative(62_100))
    }

    @Test
    fun `ledger — reply order — an answer for a DID with a lapsed request releases only what was written before its oldest request`() {
        // The answer may be the lapsed A's (late) rather than the newer A's: B, written between them, may still answer
        val l = PcmRequestLedger(maxAgeMs = 2_000L)
        l.sentAndWritten(0x0A0A, 0); l.sentAndWritten(0x0B0B, 100)
        l.waiting(2_500)                                              // both lapse
        l.sentAndWritten(0x0A0A, 3_000)
        assertTrue(l.positive(0x0A0A))
        l.sentAndWritten(0x0C0C, 3_100)
        assertTrue("B may still answer", l.unresolved(3_150))
        assertNull(l.negative(3_150))
    }

    @Test
    fun `ledger — reply order — a request whose write was still under way when the answered one was registered is kept`() {
        val l = PcmRequestLedger()
        val probe = l.sent(0xABCD, 0)                                 // the prober registers, its write not yet returned
        l.sentAndWritten(0x033E, 10)                                  // the poller's request may reach the bus first
        l.written(probe)
        assertTrue(l.positive(0x033E))
        assertEquals(listOf(0xABCD), l.waiting(50))
        l.sentAndWritten(0x03ED, 60)
        assertNull("the probe may still own it", l.negative(100))
    }

    @Test
    fun `ledger — reply order — a request that got response-pending is not released by a later answer`() {
        val l = PcmRequestLedger()
        l.sentAndWritten(0x0A0A, 0)
        l.pending(50)
        l.sentAndWritten(0x0B0B, 100)
        assertTrue(l.positive(0x0B0B))
        l.sentAndWritten(0x0C0C, 200)
        assertNull("A's final reply may still come", l.negative(300))
    }

    @Test
    fun `ledger — reply order — a request never written is not released`() {
        val l = PcmRequestLedger()
        l.sent(0x0A0A, 0)                                             // a caller that never reported the write
        l.sentAndWritten(0x0B0B, 100)
        assertTrue(l.positive(0x0B0B))
        assertEquals(listOf(0x0A0A), l.waiting(150))
    }

    @Test
    fun `ledger — reply order — queue eviction is released by an answer to a request registered after the evicted writes`() {
        val l = PcmRequestLedger(maxAgeMs = 2_000L)
        for (i in 0 until 40) l.sentAndWritten(0x1000 + i, i.toLong())   // 40 unanswered requests: 8 evicted
        assertTrue(l.unresolved(50))
        assertTrue(l.positive(0x1027))                                // the newest answered: everything before it is gone
        assertFalse(l.unresolved(60))
        l.sentAndWritten(0x0B0B, 100)
        assertEquals(0x0B0B, l.negative(150))
    }

    @Test
    fun `ledger — reply order — eviction of a request whose write never returned stays unresolved until clear`() {
        val l = PcmRequestLedger()
        l.sent(0x0A0A, 0)                                             // not written, then pushed out of the queue
        repeat(32) { l.sentAndWritten(0x1000 + it, 1) }
        assertTrue(l.positive(0x101F))
        assertTrue(l.unresolved(10))
        l.clear()
        assertFalse(l.unresolved(10))
    }
}
