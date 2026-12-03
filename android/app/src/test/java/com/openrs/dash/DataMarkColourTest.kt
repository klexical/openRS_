package com.openrs.dash

import com.openrs.dash.data.DrivePointEntity
import com.openrs.dash.ui.DataMark
import com.openrs.dash.ui.DataMarkMid
import com.openrs.dash.ui.Level
import com.openrs.dash.ui.Ok
import com.openrs.dash.ui.Orange
import com.openrs.dash.ui.RsPaints
import com.openrs.dash.ui.ThemeMode
import com.openrs.dash.ui.ThermalState
import com.openrs.dash.ui.Warn
import com.openrs.dash.ui.levelColor
import com.openrs.dash.ui.setThemeMode
import com.openrs.dash.ui.thermalStateColor
import com.openrs.dash.ui.thresholdFillColor
import com.openrs.dash.ui.trip.ColorMode
import com.openrs.dash.ui.trip.PLAIN_SCALE_ALPHAS
import com.openrs.dash.ui.trip.colorLegend
import com.openrs.dash.ui.trip.NO_READING_LEGEND
import com.openrs.dash.ui.trip.buildRouteOverlay
import com.openrs.dash.ui.trip.RoutePalette
import com.openrs.dash.ui.trip.pointColor
import com.openrs.dash.ui.UserPrefs
import androidx.compose.ui.graphics.Color
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * UI review item 10 (owner): data marks are one neutral that no paint theme changes, so amber and orange on a reading
 * only ever mean a crossed limit. In Race Red the healthy bars were red; in Deep Orange the throttle bar and a warming
 * engine were the critical-alert orange. Item 33 (owner): lateral G and the AWD wheel-speed difference on the TRIP map
 * are plain scales (no band of either has a source that makes it healthy or a warning).
 */
class DataMarkColourTest {
    private val modes = listOf(ThemeMode.NIGHT, ThemeMode.DAY)
    private val alarms = listOf(Warn, Orange)

    @After fun reset() = setThemeMode(ThemeMode.NIGHT)

    private fun assertNeutral(what: String, c: Color) {
        for (paint in RsPaints) assertTrue("$what is the ${paint.name} paint", c != paint.accent)
        assertTrue("$what is an alarm colour", c !in alarms)
        assertTrue("$what is the OK green", c != Ok)
    }

    @Test fun `a gauge inside its limits fills with the neutral data mark`() {
        for (mode in modes) {
            setThemeMode(mode)
            assertEquals(DataMarkMid, thresholdFillColor(Level.NORMAL))
            assertNeutral("$mode NORMAL fill", thresholdFillColor(Level.NORMAL))
            assertEquals("past a limit the fill still says so", levelColor(Level.WARN), thresholdFillColor(Level.WARN))
            assertEquals(levelColor(Level.CRIT), thresholdFillColor(Level.CRIT))
        }
    }

    @Test fun `a warming engine or drivetrain reads neutral, never the paint`() {
        for (mode in modes) {
            setThemeMode(mode)
            for (s in listOf(ThermalState.ENGINE_WARMING, ThermalState.DRIVETRAIN_WARMING)) {
                assertEquals("$mode $s", DataMark, thermalStateColor(s))
                assertNeutral("$mode $s", thermalStateColor(s))
            }
            assertEquals(Orange, thermalStateColor(ThermalState.OVERHEATING))
            assertEquals(Warn, thermalStateColor(ThermalState.TEMPERATURE_HIGH))
        }
    }

    @Test fun `the TRIP map draws lateral G and the AWD wheel-speed difference as plain scales`() {
        for (mode in modes) {
            setThemeMode(mode)
            for (g in listOf(0.1, 0.4, 0.7, 1.2)) {
                val p = DrivePointEntity(driveId = 1, timestamp = 0L, lat = 0.0, lng = 0.0, lateralG = g)
                assertNeutral("$mode lateral G $g", pointColor(p, ColorMode.LATERAL_G))
            }
            for (delta in listOf(0.2, 1.0, 3.0, 6.0)) {
                val p = DrivePointEntity(driveId = 1, timestamp = 0L, lat = 0.0, lng = 0.0,
                    wheelSpeedFL = 50.0, wheelSpeedFR = 50.0, wheelSpeedRL = 50.0 + delta, wheelSpeedRR = 50.0 + delta)
                assertNeutral("$mode AWD delta $delta", pointColor(p, ColorMode.AXLE_DELTA))
            }
            for (m in listOf(ColorMode.LATERAL_G, ColorMode.AXLE_DELTA)) {
                val full = colorLegend(m, UserPrefs(), com.openrs.dash.ui.trip.MapOilLimits.NONE)
                assertEquals("the key names the stretch with no reading last", NO_READING_LEGEND, full.last().first)
                val legend = full.dropLast(1)
                assertEquals(PLAIN_SCALE_ALPHAS.size, legend.size)
                legend.forEach { (label, c) -> assertNeutral("$mode $m legend $label", c) }
                legend.zip(PLAIN_SCALE_ALPHAS).forEach { (e, a) ->
                    assertEquals("one hue, more opaque for more: ${e.first}", a, e.second.alpha, 0.01f)
                }
            }
        }
    }

    @Test fun `on the plain scales a stretch with no reading is drawn dashed and thin, never as a step of the scale`() {
        // Fable review of #782: Dim sat between the ink steps, so a stretch with no lateral G read as a moderate value
        for (mode in modes) {
            setThemeMode(mode)
            val palette = RoutePalette.current()
            fun pt(i: Int, g: Double?) = DrivePointEntity(driveId = 1, timestamp = i * 1_000L, lat = 51.0 + i * 1e-4, lng = 0.0,
                lateralG = g ?: 0.0, noReading = if (g == null) com.openrs.dash.data.PointGap.LAT_G else 0)
            val noG = DrivePointEntity(driveId = 1, timestamp = 0L, lat = 0.0, lng = 0.0, noReading = com.openrs.dash.data.PointGap.LAT_G)
            val shown = com.openrs.dash.ui.trip.pointColor(noG, ColorMode.LATERAL_G)
            val pts = listOf(pt(0, 0.4), pt(1, 0.4), pt(2, null), pt(3, null), pt(4, 0.4), pt(5, 0.4))
            val segs = buildRouteOverlay(pts, ColorMode.LATERAL_G, palette).segments
            assertTrue("$mode $segs", segs.any { it.noReading })
            segs.forEach { assertEquals("$mode ${it.color}", it.color == palette.dim, it.noReading) }
            val speed = buildRouteOverlay(pts, ColorMode.SPEED, palette).segments
            assertTrue("other modes keep their own no-reading colour (#749)", speed.none { it.noReading })
            assertEquals(palette.dim, shown)
        }
    }
}
