package com.openrs.dash

import com.openrs.dash.can.EngineAtIngress
import com.openrs.dash.can.ReceivedLine
import com.openrs.dash.data.BoostRule
import com.openrs.dash.data.ControlReceipts
import com.openrs.dash.data.VehicleState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineAtIngressTest {
    private val input = EngineAtIngress()
    private val live = VehicleState(isConnected = true, rpm = 5000.0, barometricPressure = 100.0,
        fieldLastUpdateMs = mapOf("rpm" to 1000L), controlReceipts = ControlReceipts(obdNanos = 888L, obdElapsedNanos = 999L))

    private fun accept(rpm: Int, stamp: Long, state: VehicleState = live) {
        val raw = rpm / 2
        val bytes = byteArrayOf(0, 0, 198.toByte(), 0, (raw shr 8).toByte(), raw.toByte())
        val line = ReceivedLine("", 1000L + stamp, stamp, stamp * 1_000_000L)
        input.accept(bytes, line.wallMs, line, state)
    }

    @Test fun resetFencesIngressAndOldAttemptsSupplyNoContext() {
        assertNull(input.snapshot(live).rpmForHistory(1000))
        accept(700, 10)
        val state = live.copy(controlReceipts = live.controlReceipts.copy(userResetNanos = 20L))
        assertNull(input.snapshot(state).rpmAgeMs(1010L))
        accept(1800, 20, state)
        assertNull(input.snapshot(state).rpmAgeMs(1020L))
        accept(1800, 25, state)
        val reply = input.snapshot(state)
        assertEquals(1800.0, requireNotNull(reply.rpmForHistory(1025, 25_000_000L)), 0.0)
        assertEquals(99.0, requireNotNull(BoostRule.baroKpa(reply, 1025, 25_000_000L)), 0.0)
        assertEquals(888L, reply.controlReceipts.obdNanos)
        assertEquals(999L, reply.controlReceipts.obdElapsedNanos)
        assertNull(EngineAtIngress().snapshot(reply).rpmForHistory(1025, 25_000_000L))
    }

    @Test fun bothConfirmingReportsMustFollowPeakReset() {
        accept(800, 10)
        accept(2200, 15)
        assertFalse(input.snapshot(live).recordRpm)
        val cleared = live.withPeaksReset(20L)
        accept(2200, 19, cleared)
        accept(2200, 25, cleared)
        assertFalse(input.snapshot(cleared).recordRpm)
        accept(2250, 31, cleared)
        assertTrue(input.snapshot(cleared).recordRpm)
    }
}
