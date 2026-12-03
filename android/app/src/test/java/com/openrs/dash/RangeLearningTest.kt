package com.openrs.dash

import com.openrs.dash.data.DrivePointEntity
import com.openrs.dash.data.DriveState
import com.openrs.dash.data.FuelEconomy
import com.openrs.dash.data.VehicleState
import com.openrs.dash.ui.UserPrefs
import com.openrs.dash.ui.economyCells
import com.openrs.dash.ui.trip.dteText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TO EMPTY (DRIVE and TRIP's recording card) reads "—" and "learning" until a real fuel average exists (owner decision):
 * the range was computed from a fixed 15 L/100 km and shown as a reading. TRIP's line said "DTE" until #808: one plain
 * word on both screens.
 */
class RangeLearningTest {
    private val p = UserPrefs()
    private val moving = VehicleState(isConnected = true, rpm = 3000.0, speedKph = 80.0)

    @Test fun `DRIVE - no average reads a dash and learning`() {
        val econ = FuelEconomy.EconomyState(isValid = true)
        assertEquals(Triple("TO EMPTY", "—", "learning"), economyCells(moving, econ, p)[2])
    }

    @Test fun `DRIVE - not connected, nothing is being learned - a dash beside the unit`() {
        val econ = FuelEconomy.EconomyState(isValid = true)
        val cell = economyCells(moving.copy(isConnected = false), econ, p)[2]
        assertEquals("—", cell.second)
        assertEquals(economyCells(moving, FuelEconomy.EconomyState(avgL100km = 10.0, distanceToEmptyKm = 100.0, isValid = true), p)[2].third, cell.third)
    }

    @Test fun `DRIVE - a range reads its value and the distance unit`() {
        val econ = FuelEconomy.EconomyState(avgL100km = 10.0, distanceToEmptyKm = 100.0, isValid = true)
        val cell = economyCells(moving, econ, p)[2]
        assertEquals("TO EMPTY", cell.first); assertTrue(cell.third != "learning")
        assertTrue(cell.second != "—")
    }

    @Test fun `TRIP - a drive with no average has no range and says learning`() {
        val start = DriveState(startFuelPct = 60.0, recentPoints = listOf(point(60.0)), cumulativeDistanceKm = 5.0)
        assertEquals(0.0, start.distanceToEmptyKm, 0.0)      // was 60 % of the tank at a fixed 15 L/100 km
        assertEquals("TO EMPTY — learning", dteText(start.distanceToEmptyKm, p))
    }

    @Test fun `TRIP - a drive with its own average has a range`() {
        val d = DriveState(startFuelPct = 60.0, recentPoints = listOf(point(56.0)), cumulativeDistanceKm = 20.0)
        assertTrue("average, was ${d.avgFuelL100km}", d.avgFuelL100km > 0.5)
        assertEquals(56.0 / 100.0 * DriveState.TANK_L / d.avgFuelL100km * 100.0, d.distanceToEmptyKm, 0.01)
        assertTrue(dteText(d.distanceToEmptyKm, p).startsWith("TO EMPTY ") && !dteText(d.distanceToEmptyKm, p).contains("learning"))
    }

    private fun point(fuelPct: Double) = DrivePointEntity(driveId = 1, timestamp = 1L, lat = 0.0, lng = 0.0, fuelLevelPct = fuelPct)

    @Test fun `export - the stored mpg names its unit`() {
        val drive = com.openrs.dash.data.DriveEntity(startTime = 1L, avgFuelL100km = 10.0, avgFuelMpg = 28.248)
        val json = org.json.JSONObject(com.openrs.dash.diagnostics.DriveExportBuilder.buildProfileJson(drive, emptyList()))
        fun find(o: org.json.JSONObject, k: String): Any? {
            if (o.has(k)) return o.get(k)
            for (key in o.keys()) (o.get(key) as? org.json.JSONObject)?.let { find(it, k)?.let { v -> return v } }
            return null
        }
        assertEquals("mpg (UK)", find(json, "avgFuelMpgUnit"))
        assertEquals(28.248, (find(json, "avgFuelMpg") as Number).toDouble(), 1e-9)
    }
}
