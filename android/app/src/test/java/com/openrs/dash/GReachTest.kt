package com.openrs.dash

import com.openrs.dash.data.GReach
import com.openrs.dash.data.VehicleState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The G-force chart's session reach: which direction sector a reading lights, what each peak keeps, and that it is fed
 * and reset with the session's other peaks (the production path: [VehicleState.withPeaksUpdated] / withPeaksReset).
 */
class GReachTest {

    private fun receivedPair(gap: Long, reverse: Boolean = false): GReach = receivedState(gap, reverse).session.gReach

    private fun receivedState(gap: Long, reverse: Boolean = false): VehicleState {
        val start = 10_000_000_000L
        val stream = com.openrs.dash.data.LiveTelemetry(wallClock = { 100_000L }, elapsedClock = { start + 30_000_000_000L })
        stream.setLink(true, false)
        val axes = listOf(0x180 to byteArrayOf(2, 0, 3, 0, 8, 0, 0, 0),
            0x160 to byteArrayOf(0, 0, 0, 0, 0, 0, 3, 0))
        val awake = System.nanoTime()
        for ((i, entry) in (if (reverse) axes.reversed() else axes).withIndex()) {
            val (id, bytes) = entry
            stream.onCanFrame(id, 1.0, awake + i * 100_000_000L, start + i * gap) {
                checkNotNull(com.openrs.dash.can.CanDecoder.decode(id, bytes, it))
            }
        }
        return stream.readings.value
    }

    @Test fun combinedReadoutUsesTheSameReceiptPairAsThePeak() {
        for (reverse in listOf(false, true)) for (gap in listOf(5_000_000_000L, 2_000_000_001L, -1L, 2_000_000_000L, 0L)) {
            val state = receivedState(gap, reverse)
            val valid = gap in 0L..2_000_000_000L
            for (report in listOf(state, state.copy(lastUpdate = state.lastUpdate + 500).withPeaksUpdated(0x090))) {
                val corners = com.openrs.dash.ui.gForceCorners(report, review = false)
                assertEquals(listOf("1.00", "1.00"), corners.take(2).map { it.value })
                assertEquals(if (valid) "1.41" else "— —", corners[2].value)
                assertEquals(if (valid) "PEAK 1.41" else "PEAK 0.00", corners[2].sub)
            }
        }
    }

    @Test fun combinedPeakAndSectorCannotBridgeSleep() {
        for (reverse in listOf(false, true)) for (gap in listOf(5_000_000_000L, 2_000_000_001L, -1L)) {
            val reach = receivedPair(gap, reverse)
            assertEquals(1f, reach.peakRight, 0f)
            assertEquals(1f, reach.peakAccel, 0f)
            assertEquals(0f, reach.peakCombined, 0f)
            assertTrue(reach.sectors.all { it == 0f })
        }
    }

    @Test fun exactElapsedPairStillCountsAfterCollectorDelay() {
        for (gap in listOf(0L, 2_000_000_000L)) {
            val reach = receivedPair(gap)
            assertEquals(1.414214f, reach.peakCombined, 0.00001f)
            assertEquals(1, reach.sectors.count { it > 0f })
        }
    }


    @Test fun resetRequiresBothAxesAndTheirOwnReceipts() {
        val held = VehicleState(lateralG = 0.8, longitudinalG = 0.6, yawRate = 15.0, steeringAngle = 35.0, lastUpdate = 1000)
            .markFresh("lateralG", "longitudinalG", now = 1000).withPeaksReset()
        assertEquals(GReach(), held.withPeaksUpdated(0x090).session.gReach)
        val lat = held.withPeaksUpdated(0x180)
        assertEquals(0f, lat.session.gReach.peakCombined, 0f)
        assertEquals(1f, lat.withPeaksUpdated(0x160).session.gReach.peakCombined, 0.0001f)
        assertEquals(0f, lat.copy(lastUpdate = 4000).withPeaksUpdated(0x160).session.gReach.peakCombined, 0f)
    }

    @Test fun combinedReachUsesExactReceiptsEvenBetweenUiStamps() {
        val lat = VehicleState(lateralG = 0.8, longitudinalG = 0.6, lastUpdate = 1900)
            .markFresh("lateralG", now = 1000).withPeaksUpdated(0x180, 1_900_000_000L)
        val next = lat.copy(lastUpdate = 3100)
        assertEquals(1f, next.withPeaksUpdated(0x160, 3_100_000_000L).session.gReach.peakCombined, 0.0001f)
        val queued = next.copy(lastUpdate = 4100).withPeaksUpdated(0x160, 2_000_000_000L)
        assertEquals(1f, queued.session.gReach.peakCombined, 0.0001f)
        assertEquals(0f, next.withPeaksUpdated(0x160, 5_100_000_000L).session.gReach.peakCombined, 0f)
    }

    @Test fun axisElapsedReceiptsCannotCrossALinkDropOrReset() {
        val stream = com.openrs.dash.data.LiveTelemetry(wallClock = { 10_000L }, elapsedClock = { 1_000_000_000L })
        stream.setLink(true, false)
        fun axis(id: Int) = stream.onCanFrame(id, 1.0, elapsedNanos = 1_000_000_000L) {
            it.copy(lateralG = 1.0, longitudinalG = 1.0)
        }
        axis(0x180)
        stream.setLink(false, true)
        stream.setLink(true, false)
        axis(0x160)
        assertEquals(0f, stream.readings.value.session.gReach.peakCombined, 0f)
        stream.resetPeaks()
        axis(0x180)
        assertEquals(0f, stream.readings.value.session.gReach.peakCombined, 0f)
        axis(0x160)
        assertEquals(1.414214f, stream.readings.value.session.gReach.peakCombined, 0.00001f)
    }

    private fun reach(vararg readings: Pair<Double, Double>) =
        readings.fold(GReach()) { r, (lat, lon) -> r.updatedFrom(lat, lon, 0.0, 0.0) }

    @Test fun `each axis runs through the middle of a sector`() {
        assertEquals(0, GReach.sectorOf(-1f, 0f))    // left
        assertEquals(6, GReach.sectorOf(0f, -1f))    // brake
        assertEquals(12, GReach.sectorOf(1f, 0f))    // right
        assertEquals(18, GReach.sectorOf(0f, 1f))    // accel
        // 7 degrees either side of straight braking is still the brake sector (a sector is 15 degrees wide)
        assertEquals(6, GReach.sectorOf(0.12f, -1f))
        assertEquals(6, GReach.sectorOf(-0.12f, -1f))
        assertEquals(7, GReach.sectorOf(0.3f, -1f))  // toward the right
    }

    @Test fun `a reading lights only its own sector, to its combined g`() {
        val r = reach(0.6 to -0.8)                   // combined 1.0, braking into a right-hander
        val lit = r.sectors.withIndex().filter { it.value > 0f }
        assertEquals(1, lit.size)
        assertEquals(GReach.sectorOf(0.6f, -0.8f), lit[0].index)
        assertEquals(1.0f, lit[0].value, 1e-4f)
    }

    @Test fun `a sector keeps its furthest reading`() {
        val r = reach(0.0 to 0.4, 0.0 to 0.2, 0.0 to 0.3)
        assertEquals(0.4f, r.sectors[18], 1e-6f)
    }

    @Test fun `peaks are kept per half-axis and the best combined point is where it was read`() {
        val r = reach(-0.7 to 0.1, 0.5 to 0.0, 0.0 to 0.45, 0.3 to -0.9, 0.0 to 0.0)
        assertEquals(0.7f, r.peakLeft, 1e-6f)
        assertEquals(0.5f, r.peakRight, 1e-6f)
        assertEquals(0.45f, r.peakAccel, 1e-6f)
        assertEquals(0.9f, r.peakBrake, 1e-6f)
        assertEquals(Math.hypot(0.3, 0.9).toFloat(), r.peakCombined, 1e-5f)
        assertEquals(0.3f, r.bestLat, 1e-6f)
        assertEquals(-0.9f, r.bestLon, 1e-6f)
    }

    @Test fun `yaw and steering keep the largest each way`() {
        val r = GReach().updatedFrom(0.0, 0.0, -18.5, -120.0).updatedFrom(0.0, 0.0, 9.0, 45.0)
        assertEquals(18.5f, r.peakYaw, 1e-6f)
        assertEquals(120f, r.steerLeft, 1e-6f)
        assertEquals(45f, r.steerRight, 1e-6f)
    }

    @Test fun `a parked car's noise lights no sector`() {
        val r = reach(0.01 to -0.02, -0.02 to 0.01)
        assertTrue(r.sectors.all { it == 0f })
    }

    @Test fun `a reading that moves nothing returns the same instance`() {
        val r = reach(0.5 to 0.5)
        assertSame(r, r.updatedFrom(0.2, 0.2, 0.0, 0.0))
        assertSame(r, r.updatedFrom(Double.NaN, 0.2, 0.0, 0.0))
    }

    @Test fun `the session feeds the reach from each state and reset clears it`() {
        val fed = VehicleState(lateralG = 0.6, longitudinalG = -0.8, yawRate = 12.0, steeringAngle = 90.0).withPeaksUpdated()
        val r = fed.session.gReach
        assertEquals(1.0f, r.peakCombined, 1e-4f)
        assertEquals(0.6f, r.peakRight, 1e-6f)
        assertEquals(90f, r.steerRight, 1e-6f)
        assertEquals(GReach(), fed.withPeaksReset().session.gReach)
    }

    @Test fun theTrailSamplesVectorReceiptsWithoutBridgingGapsOrRepeatingHeldPairs() {
        val trail = com.openrs.dash.ui.GForceTrail()
        val paired = receivedState(2_000_000_000L)
        val separated = receivedState(5_000_000_000L)
        fun add(state: VehicleState) {
            trail.observe(state.controlReceipts.gVector)
            trail.observe(state.copy(lastUpdate = state.lastUpdate + 500).withPeaksUpdated(0x090).controlReceipts.gVector)
        }
        add(separated)
        assertTrue(trail.points().isEmpty())
        add(paired)
        assertEquals(listOf(1f to 1f), trail.points())
        add(separated)
        add(separated)
        add(paired.copy(lateralG = -0.5).withPeaksUpdated(0x180, checkNotNull(paired.controlReceipts.longitudinalPeakReceipt?.nanos) +
            100_000_000L, 12_100_000_000L))
        assertEquals(listOf(1f to 1f, null, -0.5f to 1f), trail.points())
        assertEquals(null, paired.withPeaksReset().controlReceipts.gVector)
    }

    @Test fun oneElapsedReceiptDoesNotAuthorizeAPairOrEraseEitherPeak() {
        val first = VehicleState(isConnected = true, lateralG = 0.5, lastUpdate = 1000)
            .withPeaksUpdated(0x180, 100L, null)
        val second = first.copy(longitudinalG = 1.0, lastUpdate = 1100).withPeaksUpdated(0x160, 200L, 300L)
        assertEquals(null, second.controlReceipts.gVector)
        assertEquals(0.0f, second.session.gReach.peakCombined, 0f)
        assertEquals(0.5f, second.session.gReach.peakRight, 0f)
        assertEquals(1f, second.session.gReach.peakAccel, 0f)
        val valid = second.withPeaksUpdated(0x180, 300L, 400L)
        assertTrue(valid.controlReceipts.gVector != null)
        assertEquals("1.12", com.openrs.dash.ui.gForceCorners(valid, false)[2].value)
    }

    @Test fun missedContinuousInputStillCannotBridgeDistantObservedEndpoints() {
        val trail = com.openrs.dash.ui.GForceTrail()
        var state = VehicleState(isConnected = true)
        fun pair(ms: Long) {
            val ns = ms * 1_000_000L
            state = state.copy(lateralG = ms / 10_000.0, longitudinalG = 0.2)
                .withPeaksUpdated(0x180, ns, ns).withPeaksUpdated(0x160, ns, ns)
        }
        pair(1000)
        val first = checkNotNull(state.controlReceipts.gVector)
        val start = trail.observe(first)
        pair(2000)
        pair(3000)
        pair(4000)
        val last = checkNotNull(state.controlReceipts.gVector)
        assertSame(first.continuity, last.continuity) // Producer never stopped.
        assertTrue(start !== trail.observe(last))
        assertEquals(listOf(0.1f to 0.2f, null, 0.4f to 0.2f), trail.points())
    }
}
