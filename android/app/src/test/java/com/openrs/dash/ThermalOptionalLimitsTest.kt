package com.openrs.dash

import com.openrs.dash.data.DriveThermalRecord
import com.openrs.dash.data.DriveThermalSensor
import com.openrs.dash.data.DrivePointEntity
import com.openrs.dash.data.TempLimits
import com.openrs.dash.data.ThermalSegment
import com.openrs.dash.ui.ExtraTemp
import com.openrs.dash.ui.Frost
import com.openrs.dash.ui.Level
import com.openrs.dash.ui.Orange
import com.openrs.dash.ui.OptionalLimitCell
import com.openrs.dash.ui.TempAvail
import com.openrs.dash.ui.TempSpec
import com.openrs.dash.ui.ThermalProfile
import com.openrs.dash.ui.UserPrefs
import com.openrs.dash.ui.Warn
import com.openrs.dash.ui.critKey
import com.openrs.dash.ui.extraLimitCells
import com.openrs.dash.ui.extraLimitsFrom
import com.openrs.dash.ui.level
import com.openrs.dash.ui.trip.ColorMode
import com.openrs.dash.ui.trip.MapOilLimits
import com.openrs.dash.ui.trip.NO_LIMIT_SAVED
import com.openrs.dash.ui.trip.colorLegend
import com.openrs.dash.ui.trip.pointColor
import com.openrs.dash.ui.tyreTempLevel
import com.openrs.dash.ui.validateExtraLimits
import com.openrs.dash.ui.warnKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * UI review item 2 (owner: "go with the proposal", #781): the readings no built-in judges (tyre air, cabin, ambient,
 * battery, charge air, catalytic, trans oil) and the TRIP map's oil colouring have no fixed limit. A limit exists only
 * where a Custom profile sets one; with none the reading is never amber or orange, and the screen says so.
 */
@RunWith(RobolectricTestRunner::class)   // org.json is Android's
class ThermalOptionalLimitsTest {

    private fun spec(tempC: Double, limits: TempLimits?) = TempSpec("CATALYTIC", "%.0f".format(tempC), "°C", tempC,
        limits?.warnC, limits?.critC, "", avail = TempAvail.AVAILABLE)

    @Test fun `no built-in profile sets an optional limit`() {
        for (p in listOf(ThermalProfile.STREET, ThermalProfile.TRACK, ThermalProfile.RACE))
            ExtraTemp.entries.forEach { assertNull("$it", p.limitsFor(it)) }
    }

    @Test fun `a reading with no limit is never judged, however high`() {
        // The old fixed catalytic warning was 700 °C; a normal drive reads above it
        assertEquals(Level.NORMAL, spec(760.0, null).level())
        assertEquals(Level.NORMAL, spec(-20.0, null).level())   // and never COLD either: no limit, no band
        assertEquals(Level.WARN, spec(760.0, TempLimits(750.0, 850.0)).level())
        assertEquals(Level.CRIT, spec(900.0, TempLimits(750.0, 850.0)).level())
    }

    @Test fun `a tyre temperature with no limit is never judged`() {
        assertEquals("45 °C was the old fixed CRITICAL band", Level.NORMAL, tyreTempLevel(45.0, null))
        assertEquals(Level.NORMAL, tyreTempLevel(5.0, null))
        assertEquals(Level.WARN, tyreTempLevel(45.0, TempLimits(40.0, 50.0)))
        assertEquals(Level.CRIT, tyreTempLevel(55.0, TempLimits(40.0, 50.0)))
    }

    @Test fun `optional limits round-trip, and a profile saved before them still loads`() {
        val p = ThermalProfile.TRACK.copy(extra = mapOf(ExtraTemp.CATALYTIC to TempLimits(750.0, 850.0),
            ExtraTemp.TYRE to TempLimits(40.5, 50.0)))
        val (back, base) = ThermalProfile.fromJson(p.toJson("track"))!!
        assertEquals("track", base)
        assertEquals(p, back)
        val old = ThermalProfile.TRACK.toJson("track")
        assertTrue("no key written when nothing is set", "extra" !in old)
        assertEquals(ThermalProfile.TRACK to "track", ThermalProfile.fromJson(old))
    }

    @Test fun `an unreadable optional limit is dropped, never guessed`() {
        val json = org.json.JSONObject(ThermalProfile.STREET.toJson("street")).put("extra", org.json.JSONObject()
            .put("cabin", org.json.JSONObject().put("warnC", 40.0).put("critC", 30.0))       // critical below warning
            .put("battery", org.json.JSONObject().put("warnC", 45.0))                       // one value only
            .put("ambient", org.json.JSONObject().put("warnC", 35.0).put("critC", 45.0))).toString()
        val (p, _) = ThermalProfile.fromJson(json)!!
        assertEquals(mapOf(ExtraTemp.AMBIENT to TempLimits(35.0, 45.0)), p.extra)
    }

    @Test fun `editor - empty is no limit, both or neither, critical above warning, inside the sensor's range`() {
        val blank = extraLimitCells(ThermalProfile.STREET, "C")
        assertTrue(validateExtraLimits(blank, "C").isEmpty())
        assertTrue(extraLimitsFrom(blank).isEmpty())
        fun with(vararg kv: Pair<String, String>) = blank + kv.map { (k, t) -> k to blank.getValue(k).copy(text = t) }
        val t = ExtraTemp.CABIN
        assertEquals(setOf(t.critKey), validateExtraLimits(with(t.warnKey to "40"), "C").keys)
        assertEquals(setOf(t.critKey), validateExtraLimits(with(t.warnKey to "40", t.critKey to "40"), "C").keys)
        assertEquals(setOf(t.warnKey), validateExtraLimits(with(t.warnKey to "abc", t.critKey to "50"), "C").keys)
        assertEquals(setOf(ExtraTemp.AMBIENT.critKey),
            validateExtraLimits(with(ExtraTemp.AMBIENT.warnKey to "50", ExtraTemp.AMBIENT.critKey to "60"), "C").keys)
        val ok = with(t.warnKey to "104", t.critKey to "122")   // °F
        val okF = ok.mapValues { it.value.copy(unit = "F") }
        assertTrue(validateExtraLimits(okF, "F").isEmpty())
        assertEquals(mapOf(t to TempLimits(40.0, 50.0)), extraLimitsFrom(okF))
    }

    @Test fun `an optional cell keeps its exact value across unit switches`() {
        val c = OptionalLimitCell.of(40.3, "C")
        assertEquals(40.3, c.withUnit("F").withUnit("C").resolvedC!!, 1e-9)
        assertTrue(OptionalLimitCell.of(null, "C").withUnit("F").blank)
    }

    private fun oil(c: Double, ts: Long = 1_000L) = DrivePointEntity(driveId = 1, timestamp = ts, lat = 0.0, lng = 0.0, oilTempC = c)

    @Test fun `TRIP oil colours only at the limits in effect, plain ink without them`() {
        assertEquals("95 °C was amber under the old fixed 90 / 110 bands", Frost, pointColor(oil(95.0), ColorMode.OIL_TEMP))
        assertEquals(Frost, pointColor(oil(130.0), ColorMode.OIL_TEMP))
        assertEquals("a saved drive with no limits recorded", listOf(NO_LIMIT_SAVED to Frost), colorLegend(ColorMode.OIL_TEMP, UserPrefs(), MapOilLimits.NONE))
        val track = MapOilLimits.of(TempLimits(110.0, 120.0))
        assertEquals(Frost, pointColor(oil(105.0), ColorMode.OIL_TEMP, oilLimits = track))
        assertEquals(Warn, pointColor(oil(112.0), ColorMode.OIL_TEMP, oilLimits = track))
        assertEquals(Orange, pointColor(oil(121.0), ColorMode.OIL_TEMP, oilLimits = track))
        assertEquals(listOf("<110", "110–120", "120+"), colorLegend(ColorMode.OIL_TEMP, UserPrefs(tempUnit = "C"), track).map { it.first })
    }

    @Test fun `a saved drive's oil is judged against its own record, each part against its own profile`() {
        val json = DriveThermalRecord.encode(listOf(
            ThermalSegment("street", 0L, mapOf(DriveThermalSensor.OIL to TempLimits(120.0, 130.0))),
            ThermalSegment("race", 10_000L, mapOf(DriveThermalSensor.OIL to TempLimits(100.0, 110.0)))))
        val lim = MapOilLimits.forDrive(json)
        assertEquals(Frost, pointColor(oil(105.0, ts = 5_000L), ColorMode.OIL_TEMP, oilLimits = lim))
        assertEquals(Warn, pointColor(oil(105.0, ts = 15_000L), ColorMode.OIL_TEMP, oilLimits = lim))
        assertEquals("two sets of limits: the legend names the levels", listOf("Below warning", "Warning", "Critical"),
            colorLegend(ColorMode.OIL_TEMP, UserPrefs(), lim).map { it.first })
        assertTrue("a legacy record claims no limits", MapOilLimits.forDrive("[{\"sensor\":\"Oil\"}]").isEmpty)
        assertTrue(MapOilLimits.forDrive(null).isEmpty)
    }
}
