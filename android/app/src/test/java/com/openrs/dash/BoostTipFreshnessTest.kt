package com.openrs.dash

import com.openrs.dash.can.ObdConstants
import com.openrs.dash.can.PcmRequestLedger
import com.openrs.dash.can.PcmPollSchedule
import com.openrs.dash.data.BoostRule
import com.openrs.dash.data.BoostSource
import com.openrs.dash.data.PolledFreshness
import com.openrs.dash.data.VehicleState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #357 — over Bluetooth 10–30 % of the fast group's replies did not arrive (one car, parked). While a drive records, the
 * fast group with MAP plus one slow DID at the 150 ms gap is a 1.35 s batch, so one missed TIP reply makes TIP's interval
 * 2.7 s; the old 2.5 s limit then switched the recorded source TIP → CAN 0x0F8 and back on every miss (53 changes in a
 * 4.5 minute idle run). On a link whose writes report sent (Wi-Fi, a Bluetooth adapter whose write succeeds) the missed
 * request also holds its slot for the poller's reply window (300 ms) instead of the gap. The limit tolerates one missed
 * reply on either path, and a real loss of TIP still switches the source, before the recorder's own 4 s limit (#279) is
 * reached. Pure, fixed times; BleWriteOutcomeTest measures the interval on the real poller.
 *
 * #846: boost no longer reads TIP (the pressure before the throttle); the limit now holds TIP's own diagnostic reading
 * ([BoostRule.tipGaugeKpa], the TIP peak) and MAP 0xF40B's ([BoostRule.MAP_FRESH_MS], the vacuum side), while boost
 * itself stays on the manifold rule through a TIP gap.
 */
class BoostTipFreshnessTest {
    private val t0 = 1_000_000L
    /** Engine running, baro measured, TIP decoded at [tipAt], CAN 0x0F8 arriving with the link frames at [now]. */
    private fun vs(tipAt: Long, now: Long) = VehicleState(
        isConnected = true, rpm = 900.0, barometricPressure = 96.5, tipActualKpa = 158.2, boostKpa = 0.0,
        lastUpdate = now,
        fieldLastUpdateMs = mapOf(BoostRule.TIP_TAG to tipAt, BoostRule.CAN_TAG to now, "rpm" to now),
    )
    /** The recording batch from the schedule itself: the fast group with MAP, then one slow DID, at the batch's gap. */
    private val batch = PcmPollSchedule.nextBatch(slowIndex = 0, engineRunning = true, mapPoll = true)
    private val batchMs = batch.queries.size * batch.gapMs

    @Test fun `the recording batch the limit is stated from is 1,5 s (fast group with MAP, TIP twice, one slow DID, 150 ms each)`() {
        assertEquals(1_500L, batchMs)                                       // 1.35 s before TIP's second request (#736)
        assertEquals(batchMs, PcmPollSchedule.recordingBatchMs())
    }

    @Test fun `one missed TIP reply at the recording batch period keeps TIP's reading fresh`() {
        val next = t0 + 2 * batchMs + ObdConstants.PCM_FAST_GAP_MS / 2   // the reply after the missed one, a little late
        assertNotNull(BoostRule.tipGaugeKpa(vs(tipAt = t0, now = next - 1), next - 1))
    }

    @Test fun `one missed TIP reply on a reply-waiting link (the slot held for the reply window) keeps TIP's reading fresh`() {
        // 2 batches, the missed request's slot at the reply window instead of the gap, and a 10 ms write
        val next = t0 + 2 * batchMs + (PcmRequestLedger.REPLY_WINDOW_MS - ObdConstants.PCM_FAST_GAP_MS) + 10L
        assertNotNull(BoostRule.tipGaugeKpa(vs(tipAt = t0, now = next), next))
    }

    @Test fun `TIP exactly at the limit is still fresh`() {
        val at = t0 + BoostRule.TIP_FRESH_MS
        assertNotNull(BoostRule.tipGaugeKpa(vs(tipAt = t0, now = at), at))
    }

    @Test fun `TIP absent for longer than the stated limit has no TIP reading, and boost stays on the manifold rule`() {
        val past = t0 + BoostRule.TIP_FRESH_MS + 1
        assertNull(BoostRule.tipGaugeKpa(vs(tipAt = t0, now = past), past))
        val r = BoostRule.read(vs(tipAt = t0, now = past), past)
        assertEquals(BoostSource.MANIFOLD, r.source)
        assertEquals(0.0, r.gaugeKpa!!, 1e-9)                              // byte 5 at 0, no MAP: 0, never TIP
    }

    @Test fun `the limit is 3,3 s - two recording batches plus the reply window - and stays below the recorder's own limit (#279)`() {
        assertEquals(3_300L, BoostRule.TIP_FRESH_MS)                       // 3 s before TIP's second request (#736)
        assertTrue(BoostRule.TIP_FRESH_MS < 2 * PolledFreshness.FAST_REFRESH_MS)
        assertEquals("MAP 0xF40B rides the same batch as TIP's first request", BoostRule.TIP_FRESH_MS, BoostRule.MAP_FRESH_MS)
    }
}
