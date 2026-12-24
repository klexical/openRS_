package com.openrs.dash

import com.openrs.dash.data.FreshnessGate
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * FreshnessGate — rc.5 (#184 / #187): polled DIDs are recorded once per decode and
 * never from a decode stamped before the drive started.
 */
class FreshnessGateTest {

    @Test fun elapsedStartPauseAndSkipBoundariesWinOverCorrectedWallTime() {
        val tags = listOf("wgdcDesired", "tipDesiredKpa", "tipActualKpa", "mapKpa", "shortFuelTrim", "longFuelTrim",
            "ignCorrCyl1", "ignCorrCyl2", "ignCorrCyl3")
        for (tag in tags) {
            val initial = com.openrs.dash.data.VehicleState(isConnected = true, rpm = 3000.0)
            fun report(stamp: Long, elapsed: Long): com.openrs.dash.data.VehicleState {
                val reply = initial.copy(controlReceipts = initial.controlReceipts.copy(obdElapsedNanos = elapsed))
                    .markFresh(tag, now = stamp)
                return com.openrs.dash.data.ObdMerge.merge(initial, reply)
            }
            val start = 50_000_000_000L
            val resume = start + 100_000_000
            val atFix = start + 700_000_000
            val gate = FreshnessGate(90_000, start)
            assertFalse(tag, gate.takeIfCurrent(tag, report(100_500, start), 100_600, atFix))
            gate.skip(100_000, resume)
            assertFalse(tag, gate.takeIfCurrent(tag, report(100_500, start + 1), 100_600, atFix))
            assertFalse(tag, gate.takeIfCurrent(tag, report(100_500, resume), 100_600, atFix))
            val fresh = report(99_999, resume + 1)
            assertFalse(tag, gate.takeIfCurrent(tag, fresh, 99_998, atFix))
            assertFalse(tag, gate.takeIfCurrent(tag, fresh, 100_600, resume))
            assertTrue(tag, gate.takeIfCurrent(tag, fresh, 100_600, atFix))
            assertFalse(tag, gate.takeIfCurrent(tag, fresh, 100_600, atFix))
            // Two separate decodes can share one adapter receipt.
            assertTrue(tag, gate.takeIfCurrent(tag, report(99_999, resume + 1), 100_600, atFix))
            gate.skip(99_000, atFix)
            gate.skip(100_000, resume)
            assertFalse(tag, gate.takeIfCurrent(tag, report(100_500, atFix - 1), 100_600, atFix))
        }
    }

    @Test fun wallRollbackDoesNotHideANewerDutyDecode() {
        val gate = FreshnessGate(90_000)
        fun duty(stamp: Long, elapsed: Long) = com.openrs.dash.data.VehicleState(
            rpm = 3000.0, wgdcDesired = 96.875,
            controlReceipts = com.openrs.dash.data.ControlReceipts(dutyElapsedNanos = elapsed),
        ).markFresh("wgdcDesired", now = stamp)
        val first = duty(100_500, 50_000_000_000)
        val other = duty(100_000, 50_600_000_000)
        assertTrue(gate.takeIfCurrent("wgdcDesired", first, 100_500, 50_100_000_000))
        assertTrue(gate.takeIfCurrent("wgdcDesired", other, 100_000, 50_700_000_000))
        assertFalse(gate.takeIfCurrent("wgdcDesired", other, 100_600, 50_800_000_000))
        assertFalse(gate.takeIfCurrent("wgdcDesired", first, 100_600, 50_800_000_000))
    }

    @Test fun futureReceiptsAreNeitherCurrentNorConsumed() {
        for (tag in listOf("wgdcDesired", "shortFuelTrim", "ignCorrCyl1")) {
            val vs = com.openrs.dash.data.VehicleState(rpm = 3000.0).markFresh(tag, now = 2000L)
            val gate = FreshnessGate(0L)
            assertFalse(tag, gate.takeIfCurrent(tag, vs, 1999L))
            assertTrue(tag, gate.takeIfCurrent(tag, vs, 2000L))
            assertFalse(tag, gate.takeIfCurrent(tag, vs, 2001L))
        }
    }

    @Test
    fun `stamp from before drive start is rejected`() {
        val gate = FreshnessGate(notBeforeMs = 10_000L)
        assertFalse(gate.takeIfFresh("ignCorrCyl1", mapOf("ignCorrCyl1" to 9_999L)))
        assertFalse(gate.takeIfFresh("ignCorrCyl1", mapOf("ignCorrCyl1" to 10_000L)))
    }

    @Test
    fun `same stamp is consumed only once`() {
        val gate = FreshnessGate(notBeforeMs = 0L)
        val stamps = mapOf("tipActualKpa" to 1_000L)
        assertTrue(gate.takeIfFresh("tipActualKpa", stamps))
        assertFalse(gate.takeIfFresh("tipActualKpa", stamps))
    }

    @Test
    fun `newer stamp is accepted again`() {
        val gate = FreshnessGate(notBeforeMs = 0L)
        assertTrue(gate.takeIfFresh("wgdcDesired", mapOf("wgdcDesired" to 1_000L)))
        assertTrue(gate.takeIfFresh("wgdcDesired", mapOf("wgdcDesired" to 2_200L)))
    }

    @Test
    fun `missing tag is rejected`() {
        val gate = FreshnessGate(notBeforeMs = 0L)
        assertFalse(gate.takeIfFresh("tipDesiredKpa", emptyMap()))
    }

    @Test
    fun `tags are tracked independently`() {
        val gate = FreshnessGate(notBeforeMs = 0L)
        val stamps = mapOf("tipActualKpa" to 1_000L, "tipDesiredKpa" to 1_000L)
        assertTrue(gate.takeIfFresh("tipActualKpa", stamps))
        assertTrue(gate.takeIfFresh("tipDesiredKpa", stamps))
    }
}
