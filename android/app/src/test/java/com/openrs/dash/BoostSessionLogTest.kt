package com.openrs.dash

import com.openrs.dash.data.BoostRule
import com.openrs.dash.data.BoostSession
import com.openrs.dash.data.BoostSessionLog
import com.openrs.dash.data.BoostSource
import com.openrs.dash.data.ControlReceipts
import com.openrs.dash.data.FreshnessGate
import com.openrs.dash.data.LiveTelemetry
import com.openrs.dash.data.ObdMerge
import com.openrs.dash.data.VehicleState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * BoostSessionLog — rc.6 (#175): live window feeding the POWER boost sweep chart.
 */
class BoostSessionLogTest {

    private val sessionStart = 100_000L

    @Before fun setUp() = BoostSessionLog.reset(sessionStart)

    private fun vs(
        tipStamp: Long, actual: Double = 200.0,
        targetStamp: Long? = tipStamp, target: Double = 210.0,
        wgdcStamp: Long? = tipStamp, wgdc: Double = 55.0,
        rpm: Double = 4500.0
    ) = VehicleState(
        isConnected = true, rpm = rpm, tipActualKpa = actual, tipDesiredKpa = target, wgdcDesired = wgdc,
        fieldLastUpdateMs = buildMap {
            put("rpm", tipStamp)
            put("tipActualKpa", tipStamp)
            targetStamp?.let { put("tipDesiredKpa", it) }
            wgdcStamp?.let { put("wgdcDesired", it) }
        }
    )

    @Test fun laterTipAfterClockRollbackIsRecordedOnce() {
        fun sample(at: Long, elapsed: Long): VehicleState {
            val state = vs(at)
            return state.copy(controlReceipts = state.controlReceipts.copy(
                obdElapsedNanos = elapsed, rpmElapsedNanos = elapsed,
            )).markFresh("tipActualKpa", "rpm", now = at)
        }
        val first = sample(102_000, 50_000_000_000)
        val next = sample(101_500, 50_500_000_000)
        BoostSessionLog.onState(first, 102_000, 50_000_000_000)
        BoostSessionLog.onState(next, 102_000, 51_000_000_000)
        BoostSessionLog.onState(next, 102_000, 51_000_000_000)
        assertEquals(listOf(102_000L, 101_500L), BoostSessionLog.samples.value.map { it.tMs })
    }

    @Test fun queuedTipPairsTheLastEarlierCommandEvenWhenParsedBeforeItsMerge() {
        var wall = sessionStart + 3000
        val received = 50_000_000_000L
        val live = LiveTelemetry(wallClock = { wall }, elapsedClock = { received + 500_000_000L })
        live.setLink(true, false)
        fun command(snapshot: VehicleState, tag: String, value: Double, at: Long): VehicleState {
            val updated = if (tag == "wgdcDesired") snapshot.copy(wgdcDesired = value)
                else snapshot.copy(tipDesiredKpa = value)
            return updated.copy(controlReceipts = snapshot.controlReceipts.copy(obdElapsedNanos = at))
                .markFresh(tag, now = wall)
        }
        fun tip(snapshot: VehicleState, at: Long, now: Long) = snapshot.copy(
            rpm = 3100.0, barometricPressure = 99.0, tipActualKpa = 165.0,
            controlReceipts = snapshot.controlReceipts.copy(
                baroReceiptMs = wall, rpmElapsedNanos = received - 100, obdElapsedNanos = at,
            ),
        ).markFresh(BoostRule.TIP_TAG, now = now)

        val empty = live.readings.value
        live.onObdReply(command(empty, "wgdcDesired", 25.0, received - 2_000_000_000))
        live.onObdReply(command(empty, "tipDesiredKpa", 118.0, received - 2_000_000_000))
        val shared = live.readings.value
        // Main is busy. The duty, target and TIP parse against the same previous sweep.
        val duty = command(shared, "wgdcDesired", 0.0, received - 100)
        val target = command(shared, "tipDesiredKpa", 180.0, received)
        val first = tip(shared, received, wall)
        live.onObdReply(duty)
        live.onObdReply(target)
        live.onObdReply(first)
        val sample = BoostSessionLog.samples.value.single()
        assertEquals(0.0, requireNotNull(sample.wgdcPct), 0.0)
        assertEquals(180.0, requireNotNull(sample.targetKpa), 0.0)
        // Even if callbacks arrive out of order, a later decode from the same buffer cannot be borrowed.
        val current = live.readings.value
        wall += 1
        val second = tip(current, received + 1, wall)
        live.onObdReply(command(current, "wgdcDesired", 98.0, received + 1))
        live.onObdReply(command(current, "tipDesiredKpa", 209.0, received + 2))
        live.onObdReply(second)
        val samples = BoostSessionLog.samples.value
        assertEquals(listOf(0.0, 0.0), samples.map { it.wgdcPct })
        assertEquals(listOf(180.0, 180.0), samples.map { it.targetKpa })
    }

    @Test fun sweepAndTipPeakUseElapsedAgeAtReceiptAndAllowAValidQueuedPair() {
        val start = 42_000_000_000L
        var clock = start
        var wall = sessionStart
        val live = LiveTelemetry(wallClock = { wall }, elapsedClock = { clock })
        live.setLink(true, false)
        fun reply(age: Long, queue: Long) {
            val received = clock
            val v = live.readings.value.copy(
                rpm = 4500.0, barometricPressure = 99.0, tipActualKpa = 180.0,
                controlReceipts = ControlReceipts(
                    baroReceiptMs = wall - 500, rpmElapsedNanos = received - age,
                    rpmReceiptNanos = 10_000L, obdNanos = 20_000L, obdElapsedNanos = received,
                ),
            ).markFresh(BoostRule.TIP_TAG, now = wall)
            clock += queue
            wall += 100
            live.onObdReply(v)
        }
        BoostSession.reset()
        try {
            wall += 1000
            reply(3_500_000_000L, 0L)
            reply(2_000_000_001L, 0L)
            reply(-1L, 0L)
            reply(100_000_000L, BoostRule.TIP_FRESH_MS * 1_000_000L + 1L)
            assertTrue(BoostSessionLog.samples.value.isEmpty())
            assertNull(BoostSession.peakKpa(BoostSource.TIP_033E))
            val at = wall
            reply(2_000_000_000L, 2_100_000_000L)
            val sample = BoostSessionLog.samples.value.single()
            assertEquals(at, sample.tMs)
            assertEquals(4500.0, sample.rpm, 0.0)
            assertEquals(99.0, requireNotNull(sample.baroKpa), 0.0)
            assertEquals(81.0, requireNotNull(BoostSession.peakKpa(BoostSource.TIP_033E)), 0.0)
        } finally {
            BoostSession.reset()
            BoostSessionLog.reset()
        }
    }

    @Test fun queuedSweepFieldsKeepTheirOwnElapsedReceiptsAcrossOtherMerges() {
        val received = 10_000_000_000L
        val stamp = sessionStart + 1000
        val initial = VehicleState(isConnected = true, rpm = 3000.0)
        fun reply(v: VehicleState, field: String, at: Long) = v.copy(
            tipActualKpa = 180.0, wgdcDesired = 0.0, tipDesiredKpa = 200.0,
            controlReceipts = v.controlReceipts.copy(obdElapsedNanos = at),
        ).markFresh(field, now = stamp)
        val zero = ObdMerge.merge(initial, reply(initial, "wgdcDesired", received - 2_500_000_000L))
        val target = ObdMerge.merge(zero, reply(zero, "tipDesiredKpa", received - 2_500_000_001L))
        val tip = reply(target, BoostRule.TIP_TAG, received).markFresh("rpm", now = stamp)
        BoostSessionLog.onState(tip, stamp, received + 10)
        val sample = BoostSessionLog.samples.value.single()
        assertEquals(0.0, requireNotNull(sample.wgdcPct), 0.0)
        assertNull(sample.targetKpa)
        val resolved = ObdMerge.merge(target, tip)
        val merged = ObdMerge.merge(resolved, reply(resolved, "shortFuelTrim", received + 500))
        assertNull(merged.controlReceipts.obdElapsedNanos)
        val gate = FreshnessGate(sessionStart)
        val later = received + 1_500_000_000L
        assertTrue(gate.takeIfCurrent("wgdcDesired", merged, stamp, later))
        assertTrue(!gate.takeIfCurrent("tipDesiredKpa", merged, stamp, later))
        assertTrue(!gate.takeIfCurrent(BoostRule.TIP_TAG, merged, stamp, received + 4_000_000_001L))
    }

    @Test fun wallCorrectionCannotKeepTheLiveMarkerOrOldBins() {
        val at = sessionStart + 500
        val elapsed = android.os.SystemClock.elapsedRealtimeNanos()
        for (oldMs in listOf(95_000L, 5_000L)) {
            val receipt = elapsed - oldMs * 1_000_000
            val reply = vs(at + (95_000 - oldMs) / 1000).copy(controlReceipts = ControlReceipts(obdElapsedNanos = receipt))
            BoostSessionLog.onState(reply, at + 100, receipt)
        }
        val history = BoostSessionLog.samples.value
        val chart = com.openrs.dash.ui.BoostSweepMath
        assertNull(chart.marker(history, at + 1000))
        assertEquals(listOf(at + 90), chart.window(history, at + 1000).map { it.tMs })
        val latest = vs(at + 200).copy(controlReceipts = ControlReceipts(obdElapsedNanos = elapsed))
        BoostSessionLog.onState(latest, at + 200, elapsed)
        assertEquals(listOf(at + 90, at + 200), BoostSessionLog.samples.value.map { it.tMs })
    }

    @Test fun outOfRangeDutyDoesNotJoinATipSample() {
        BoostSessionLog.onState(vs(101_000, wgdc = 199.21875), 101_050)
        BoostSessionLog.onState(vs(101_100, wgdc = 0.0), 101_150)
        assertEquals(listOf(null, 0.0), BoostSessionLog.samples.value.map { it.wgdcPct })
    }

    @Test
    fun `one sample per fresh TIP decode, held values skipped`() {
        BoostSessionLog.onState(vs(101_000), 101_050)
        BoostSessionLog.onState(vs(101_000), 101_200)   // same decode
        val s = BoostSessionLog.samples.value
        assertEquals(1, s.size)
        assertEquals(101_000L, s[0].tMs)
        assertEquals(200.0, s[0].actualKpa, 0.0)
        assertEquals(210.0, s[0].targetKpa!!, 0.0)
        assertEquals(55.0, s[0].wgdcPct!!, 0.0)
    }

    @Test
    fun `stale or missing target and wgdc ride along as null`() {
        BoostSessionLog.onState(vs(110_000, targetStamp = 105_000, wgdcStamp = null), 110_000)
        val s = BoostSessionLog.samples.value.single()
        assertNull(s.targetKpa)
        assertNull(s.wgdcPct)
    }

    @Test
    fun `TIP stamped before the session is rejected`() {
        BoostSessionLog.onState(vs(99_000), 100_500)
        assertTrue(BoostSessionLog.samples.value.isEmpty())
    }

    @Test
    fun `implausible TIP below 50 kPa is dropped`() {
        BoostSessionLog.onState(vs(101_000, actual = 14.7), 101_000)   // old /903.81 scale
        assertTrue(BoostSessionLog.samples.value.isEmpty())
    }

    @Test
    fun `window keeps only the last 90 s`() {
        BoostSessionLog.onState(vs(101_000), 101_000)
        BoostSessionLog.onState(vs(150_000), 150_000)
        BoostSessionLog.onState(vs(191_500), 191_500)   // 101_000 is now > 90 s old
        assertEquals(listOf(150_000L, 191_500L), BoostSessionLog.samples.value.map { it.tMs })
    }

    @Test fun `a reply snapshot already carrying a later 090 cannot seed the earlier sweep`() {
        BoostSessionLog.onState(vs(101_000).markFresh("rpm", now = 103_990), 104_000)
        assertTrue(BoostSessionLog.samples.value.isEmpty())
    }

    @Test fun `sweep rejects stale RPM and late TIP and never pairs future targets`() {
        BoostSessionLog.onState(vs(101_000).markFresh("rpm", now = 98_999), 101_000)
        BoostSessionLog.onState(vs(102_000).markFresh("rpm", now = 106_000), 106_000)
        assertTrue(BoostSessionLog.samples.value.isEmpty())
        BoostSessionLog.onState(vs(107_000, targetStamp = 107_001), 107_000)
        assertNull(BoostSessionLog.samples.value.single().targetKpa)
    }

    @Test
    fun `reset clears the window`() {
        BoostSessionLog.onState(vs(101_000), 101_000)
        BoostSessionLog.reset(200_000)
        assertTrue(BoostSessionLog.samples.value.isEmpty())
    }
}
