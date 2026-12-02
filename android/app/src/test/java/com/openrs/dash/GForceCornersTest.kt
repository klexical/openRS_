package com.openrs.dash

import com.openrs.dash.data.VehicleState
import com.openrs.dash.ui.gForceCorners
import com.openrs.dash.ui.gForceHint
import com.openrs.dash.ui.liveOrRest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The four readings in the corners of PERF's G-force chart: live with the session peak under it, the two swapped in
 * review, and dashes with no peak while disconnected (a held last frame must not read as live).
 */
class GForceCornersTest {

    private val driving = VehicleState(isConnected = true, lateralG = -0.7, longitudinalG = 0.2, yawRate = -15.0)
        .withPeaksUpdated()
        .copy(lateralG = 0.25, longitudinalG = -0.4, yawRate = 6.0)
        .withPeaksUpdated()

    /** Magnitudes only: no L / R or ACC / BRK letter, because the g signs have no named source (ChassisPage, gForceCorners). */
    @Test fun `live shows the reading and the session peak under it, with no side letter`() {
        val (lat, lon, combined, yaw) = gForceCorners(driving, review = false)
        assertEquals(listOf("LAT G", "0.25", "PEAK 0.70"), listOf(lat.label, lat.value, lat.sub))
        assertEquals(listOf("LON G", "0.40", "PEAK 0.40"), listOf(lon.label, lon.value, lon.sub))
        assertEquals(listOf("COMBINED", "0.47", "PEAK 0.73"), listOf(combined.label, combined.value, combined.sub))
        assertEquals(listOf("YAW °/s", "6.0", "PEAK 15.0"), listOf(yaw.label, yaw.value, yaw.sub))
    }

    @Test fun `review shows the peak large and the live reading under it`() {
        val (lat, lon, combined, yaw) = gForceCorners(driving, review = true)
        assertEquals(listOf("PEAK LAT G", "0.70", "LIVE 0.25"), listOf(lat.label, lat.value, lat.sub))
        assertEquals(listOf("PEAK LON G", "0.40", "LIVE 0.40"), listOf(lon.label, lon.value, lon.sub))
        assertEquals("0.73", combined.value)
        assertEquals("15.0", yaw.value)
    }

    @Test fun `disconnected shows dashes and no peak`() {
        val corners = gForceCorners(driving.copy(isConnected = false).liveOrRest(), review = true)
        assertEquals(listOf("LAT G", "LON G", "COMBINED", "YAW °/s"), corners.map { it.label })
        assertTrue(corners.all { it.value == "— —" && it.sub.isEmpty() })
    }

    @Test fun `the line under the chart names the view and the tap`() {
        assertEquals("LIVE · TAP CHART FOR REVIEW", gForceHint(live = true, review = false))
        assertEquals("REVIEW · TAP CHART FOR LIVE", gForceHint(live = true, review = true))
        assertEquals("CONNECT TO SEE G-FORCE", gForceHint(live = false, review = true))
    }
}
