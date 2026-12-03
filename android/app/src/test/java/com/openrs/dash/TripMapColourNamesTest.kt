package com.openrs.dash

import com.openrs.dash.data.DriveMode
import com.openrs.dash.data.DrivePointEntity
import com.openrs.dash.diagnostics.DiagnosticExporter
import com.openrs.dash.diagnostics.ExportSet
import com.openrs.dash.ui.Accent
import com.openrs.dash.ui.CONNECTION_METHOD_HELP
import com.openrs.dash.ui.Dim
import com.openrs.dash.ui.Ok
import com.openrs.dash.ui.UserPrefs
import com.openrs.dash.ui.Warn
import com.openrs.dash.ui.trip.ColorMode
import com.openrs.dash.ui.trip.colorLegend
import com.openrs.dash.ui.trip.legendLabel
import com.openrs.dash.ui.trip.legendUnit
import com.openrs.dash.ui.trip.pointColor
import com.openrs.dash.ui.units.UnitIds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #749 and #752: a point with no value is drawn dim on the TRIP map, the wheel-speed colouring is named for what it
 * measures, and the share text and one settings line say only what is so.
 */
class TripMapColourNamesTest {
    private fun point(mode: String = DriveMode.NORMAL.label, oilC: Double = 95.0) =
        DrivePointEntity(driveId = 1, timestamp = 1_000L, lat = 51.5, lng = -0.1, speedKph = 50.0, driveMode = mode, oilTempC = oilC)

    @Test fun `a point whose drive mode is not known is dim, never Normal's colour (#749)`() {
        assertEquals(Dim, pointColor(point(mode = DriveMode.UNKNOWN.label), ColorMode.DRIVE_MODE))
        assertEquals(Dim, pointColor(point(mode = ""), ColorMode.DRIVE_MODE))
        assertEquals(Accent, pointColor(point(mode = DriveMode.NORMAL.label), ColorMode.DRIVE_MODE))
        assertEquals(Warn, pointColor(point(mode = DriveMode.SPORT.label), ColorMode.DRIVE_MODE))
    }

    @Test fun `a point with no oil temperature is dim, and a cold reading is a reading (#749)`() {
        assertEquals(Dim, pointColor(point(oilC = -99.0), ColorMode.OIL_TEMP))
        // Oil is judged only against a profile's limits (#781); with limits, below zero is below warning, a reading
        val lim = com.openrs.dash.ui.trip.MapOilLimits.of(com.openrs.dash.data.TempLimits(110.0, 120.0))
        assertEquals(com.openrs.dash.ui.Frost, pointColor(point(oilC = -10.0), ColorMode.OIL_TEMP, oilLimits = lim))
        assertEquals(Warn, pointColor(point(oilC = 115.0), ColorMode.OIL_TEMP, oilLimits = lim))
        val legend = colorLegend(ColorMode.OIL_TEMP, UserPrefs(), lim).map { it.second }
        assertTrue("every colour a reading is drawn in is in the legend",
            pointColor(point(oilC = -10.0), ColorMode.OIL_TEMP, oilLimits = lim) in legend)
    }

    @Test fun `the wheel-speed colouring is named for what it measures, with its unit (#749)`() {
        assertTrue("no colour mode claims AWD activity", ColorMode.entries.none { "AWD" in it.label || "AWD" in it.spoken.uppercase() })
        assertEquals("F/R Δ", ColorMode.AXLE_DELTA.label)
        assertEquals("rear vs front wheel speed", ColorMode.AXLE_DELTA.spoken)
        assertEquals("REAR VS FRONT WHEEL SPEED", legendLabel(ColorMode.AXLE_DELTA, emptyList()))
        val kph = UserPrefs(speedUnit = UnitIds.KPH)
        val mph = UserPrefs(speedUnit = UnitIds.MPH)
        assertEquals("km/h", legendUnit(ColorMode.AXLE_DELTA, kph))
        assertEquals("mph", legendUnit(ColorMode.AXLE_DELTA, mph))
        // The bands are 0.5 / 2 / 4 km/h as stored; only the printed boundaries convert
        assertEquals(listOf("<0.5", "0.5–2.0", "2.0–4.0", "4.0+"), colorLegend(ColorMode.AXLE_DELTA, kph, com.openrs.dash.ui.trip.MapOilLimits.NONE).map { it.first }.dropLast(1))
        assertEquals(listOf("<0.3", "0.3–1.2", "1.2–2.5", "2.5+"), colorLegend(ColorMode.AXLE_DELTA, mph, com.openrs.dash.ui.trip.MapOilLimits.NONE).map { it.first }.dropLast(1))
    }

    @Test fun `the share text gives the distance in the user's unit (#752)`() {
        val files = ExportSet.DRIVE.components(lapTimerFormats = false)
        val mi = DiagnosticExporter.driveShareText("2.2.7", 120, 16.09344, files, UserPrefs(speedUnit = UnitIds.MPH))
        assertTrue(mi, "120 waypoints, 10.0 mi." in mi)
        val km = DiagnosticExporter.driveShareText("2.2.7", 120, 16.09344, files, UserPrefs(speedUnit = UnitIds.KPH))
        assertTrue(km, "120 waypoints, 16.1 km." in km)
        val batch = DiagnosticExporter.batchShareText("2.2.7", 3, 360, 16.09344, UserPrefs(speedUnit = UnitIds.MPH))
        assertTrue(batch, "3 drives, 360 waypoints, 10.0 mi total." in batch)
    }

    @Test fun `a car-check export's share text names no drive figures (#752)`() {
        val files = ExportSet.CAR_CHECK.components(lapTimerFormats = false)
        val text = DiagnosticExporter.driveShareText("2.2.7", 120, 16.09344, files, UserPrefs(speedUnit = UnitIds.KPH))
        assertFalse(text, "waypoints" in text || " km" in text || "drive export" in text)
        assertTrue(text, text.startsWith("openRS_ v2.2.7 car check export."))
        assertTrue(text, DiagnosticExporter.SHARE_NOTICE in text)
        assertEquals("openRS_ Car Check Export", DiagnosticExporter.driveShareSubject(files))
        assertEquals("openRS_ Drive Export", DiagnosticExporter.driveShareSubject(ExportSet.EVERYTHING.components(false)))
    }

    @Test fun `the connection method help does not say Wi-Fi keeps mobile data off (#752)`() {
        // Android 10 and later route other traffic over mobile data while the phone is on the adapter's Wi-Fi
        assertFalse(CONNECTION_METHOD_HELP, "LTE" in CONNECTION_METHOD_HELP)
        assertTrue(CONNECTION_METHOD_HELP, "Bluetooth lets the phone stay on normal WiFi for internet." in CONNECTION_METHOD_HELP)
    }
}
