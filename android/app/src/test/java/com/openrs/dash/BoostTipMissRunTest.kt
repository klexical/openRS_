package com.openrs.dash

import com.openrs.dash.can.ObdConstants
import com.openrs.dash.can.PcmPollSchedule
import com.openrs.dash.data.BoostRule
import com.openrs.dash.data.BoostSession
import com.openrs.dash.data.BoostSource
import com.openrs.dash.data.PolledFreshness
import com.openrs.dash.data.VehicleState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * #736 (the #357 retest) — over Bluetooth about 29 % of TIP 0x033E requests went unanswered in an 11-minute idle with
 * recording on (one car, parked), and misses came in runs: two or three in a row, not only one. With TIP sent once per
 * 1.35 s batch, two misses made a 4.05 s gap and three 5.4 s, past the 3 s limit, so the recorded source went
 * TIP → CAN 0x0F8 → TIP 32 times. TIP is now sent twice per engine-running batch, so the limit (still 2 batches + the reply
 * window, below the recorder's 4 s, #279) covers three missed TIP replies in a row on a link that paces by the gap
 * (Bluetooth GATT 13, the case seen). Built from the real schedule; replies arrive 60 ms after their request.
 * #846: boost reads the manifold now, not TIP; the limit holds TIP's own diagnostic reading, and the recorded source
 * stays MANIFOLD through any TIP miss.
 */
class BoostTipMissRunTest {
    private val replyMs = 60L

    /** TIP request times (ms) over [batches] engine-running batches of the real schedule. */
    private fun tipRequestTimes(recording: Boolean, batches: Int): List<Long> {
        val out = mutableListOf<Long>()
        var t = 0L
        var slow = 0
        repeat(batches) {
            val b = PcmPollSchedule.nextBatch(slow, engineRunning = true, mapPoll = recording)
            slow = b.nextSlowIndex
            b.queries.forEach { q -> if (q == ObdConstants.PCM_QUERY_TIP_ACTUAL) out += t; t += b.gapMs }
        }
        return out
    }

    private fun vs(tipAt: Long, now: Long) = VehicleState(
        isConnected = true, rpm = 900.0, barometricPressure = 96.5, tipActualKpa = 158.2, boostKpa = 101.325,
        lastUpdate = now,
        fieldLastUpdateMs = mapOf(BoostRule.TIP_TAG to tipAt, BoostRule.CAN_TAG to now, "rpm" to now),
    )

    /** Whether TIP's reading is fresh at every 50 ms between the answered replies around a run of [misses] lost TIP replies. */
    private fun tipFreshAcrossMissRun(recording: Boolean, misses: Int): Set<Boolean> {
        val tips = tipRequestTimes(recording, batches = 8)
        val first = 4                                                // a steady state, away from the start
        val answered = tips[first] + replyMs
        val next = tips[first + misses + 1] + replyMs
        return (answered..next step 50L).map { now -> BoostRule.tipGaugeKpa(vs(tipAt = answered, now = now), now) != null }.toSet()
    }

    @Test fun `with MAP in the batch, one, two or three missed TIP replies in a row keep TIP's reading fresh`() {
        for (k in 1..3) assertEquals("$k missed", setOf(true), tipFreshAcrossMissRun(recording = true, misses = k))
    }

    @Test fun `without MAP in the batch, one, two or three missed TIP replies in a row keep TIP's reading fresh`() {
        for (k in 1..3) assertEquals("$k missed", setOf(true), tipFreshAcrossMissRun(recording = false, misses = k))
    }

    @Test fun `the limit stays below the recorder's own 4 s limit for polled values (#279)`() {
        assertTrue(BoostRule.TIP_FRESH_MS < 2 * PolledFreshness.FAST_REFRESH_MS)
    }

    private val events = mutableListOf<String>()
    @Before fun setUp() { BoostSession.reset(); BoostSession.log = { events += it } }
    @After fun tearDown() { BoostSession.reset(); BoostSession.log = {} }

    @Test fun `a five-minute Bluetooth idle with runs of up to three missed TIP replies records one source throughout (#357 acceptance)`() {
        // A fixed loss pattern in the shape the export showed: about 30 % of TIP requests unanswered, in runs of 1, 2 and 3
        val pattern = listOf(true, true, false, true, true, true, false, false, true, true, true, true, false, false, false,
            true, true, true, false, true)                           // true = answered; 20 requests, 7 missed
        val tips = tipRequestTimes(recording = true, batches = 5 * 60 * 1000 / PcmPollSchedule.recordingBatchMs().toInt() + 1)
        val replies = tips.withIndex().filter { (i, _) -> pattern[i % pattern.size] }.map { it.value + replyMs }
        val sources = mutableSetOf<BoostSource>()
        var last = replies.first()
        var r = 0
        var now = replies.first()
        val end = 5 * 60 * 1000L
        while (now <= end) {                                         // a CAN frame every 20 ms; the recorder reads at 1 Hz
            while (r < replies.size && replies[r] <= now) last = replies[r++]
            val s = BoostSession.onState(vs(tipAt = last, now = now), now).source
            if (now % 1_000L == 0L) sources += s
            now += 20L
        }
        assertEquals(setOf(BoostSource.MANIFOLD), sources)
        assertTrue(events.toString(), events.isEmpty())
    }
}
