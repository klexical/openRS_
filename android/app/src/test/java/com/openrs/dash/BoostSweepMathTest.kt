package com.openrs.dash

import com.openrs.dash.data.BoostSessionLog
import com.openrs.dash.ui.BoostSweepMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BoostSweepMath — rc.6 (#175): RPM binning behind the POWER boost sweep chart.
 */
class BoostSweepMathTest {

    @Test fun elapsedEdgesRespectEachClockAndTheExactWindowBoundary() {
        val at = 100_000_000_000L
        val sample = s(3000.0, 182.0).copy(elapsedNanos = at)
        val history = listOf(sample)
        val markerEnd = at + com.openrs.dash.data.BoostRule.TIP_FRESH_MS * 1_000_000L
        val windowEnd = at + BoostSessionLog.WINDOW_MS * 1_000_000L
        assertEquals(sample, BoostSweepMath.marker(history, 1000, markerEnd))
        assertNull(BoostSweepMath.marker(history, 1000, markerEnd + 1))
        assertNull(BoostSweepMath.marker(history, 1000, at - 1))
        assertEquals(history, BoostSweepMath.window(history, 1000, windowEnd - 1))
        assertTrue(BoostSweepMath.window(history, 1000, windowEnd).isEmpty())
        assertTrue(BoostSweepMath.window(history, -1, at + 1).isEmpty())
    }

    private fun s(rpm: Double, actual: Double, target: Double? = null, wgdc: Double? = null) =
        BoostSessionLog.Sample(tMs = 0L, rpm = rpm, actualKpa = actual, targetKpa = target, wgdcPct = wgdc)

    @Test
    fun `bin edges are half-open and out-of-range rpm is dropped`() {
        assertNull(BoostSweepMath.binIndex(1_499.0))
        assertEquals(0, BoostSweepMath.binIndex(1_500.0))
        assertEquals(0, BoostSweepMath.binIndex(1_749.9))
        assertEquals(1, BoostSweepMath.binIndex(1_750.0))
        assertEquals(BoostSweepMath.BIN_COUNT - 1, BoostSweepMath.binIndex(6_999.0))
        assertNull(BoostSweepMath.binIndex(7_000.0))
    }

    @Test
    fun `bins average each channel and ignore nulls per channel`() {
        val bins = BoostSweepMath.bins(listOf(
            s(4_010.0, 200.0, target = 220.0, wgdc = 50.0),
            s(4_200.0, 210.0, target = null, wgdc = 70.0)
        ))
        val b = bins[BoostSweepMath.binIndex(4_100.0)!!]!!
        assertEquals(2, b.samples)
        assertEquals(205.0 - 101.325, b.actualKpa, 1e-9)
        assertEquals(220.0 - 101.325, b.targetKpa!!, 1e-9)
        assertEquals(60.0, b.wgdcPct!!, 1e-9)
        assertEquals(4_125.0, b.rpmMid, 1e-9)
    }

    @Test fun `a silent OBD link ages the newest dot and the sweep independently`() {
        val sample = s(4000.0, 200.0).copy(tMs = 100L)
        val history = listOf(sample)
        assertNull(BoostSweepMath.marker(history, 99L))
        assertEquals(sample, BoostSweepMath.marker(history, 3400L))
        assertNull(BoostSweepMath.marker(history, 3401L))
        assertEquals(history, BoostSweepMath.window(history, 90099L))
        assertTrue(BoostSweepMath.window(history, 90100L).isEmpty())
        assertNull(BoostSweepMath.marker(listOf(sample.copy(rpm = 7000.0)), 100L))
    }

    @Test fun `the latest actual is inside the axis even when the bin average is far lower`() {
        val samples = listOf(100.0, 100.0, 220.0).map { s(4000.0, it).copy(baroKpa = 100.0) }
        val bins = BoostSweepMath.bins(samples)
        assertEquals(40.0, bins.filterNotNull().single().actualKpa, 0.0)
        assertEquals(120.0, BoostSweepMath.kpaRange(bins, BoostSweepMath.marker(samples, 0)).second, 0.0)
    }

    @Test fun `each sample uses its own baro before averaging and the target has its own gaps`() {
        val first = s(4000.0, 150.0, 170.0).copy(baroKpa = 96.5)
        val last = s(4010.0, 151.325)
        val b = BoostSweepMath.bins(listOf(first, last)).filterNotNull().single()
        assertEquals(51.75, b.actualKpa, 1e-9)
        assertEquals(73.5, b.targetKpa!!, 1e-9)
        assertEquals(50.0, BoostSweepMath.actualGauge(last), 1e-9)
    }

    @Test
    fun `empty bins are null so the chart draws a gap`() {
        val bins = BoostSweepMath.bins(listOf(s(2_000.0, 120.0), s(5_000.0, 230.0), s(800.0, 100.0)))
        assertEquals(BoostSweepMath.BIN_COUNT, bins.size)
        assertEquals(2, bins.count { it != null })   // 800 rpm dropped
        assertNull(bins[BoostSweepMath.binIndex(3_000.0)!!])
    }

    @Test
    fun `kpa range covers actual and target with a minimum span`() {
        val wide = BoostSweepMath.kpaRange(BoostSweepMath.bins(listOf(s(3_000.0, 110.0, target = 260.0))))
        assertEquals((110.0 - 101.325) to (260.0 - 101.325), wide)
        val flat = BoostSweepMath.kpaRange(BoostSweepMath.bins(listOf(s(2_000.0, 100.0))))
        assertTrue(flat.second - flat.first >= BoostSweepMath.MIN_SPAN_KPA)
        assertEquals(100.0 - 101.325, (flat.first + flat.second) / 2, 1e-9)
    }
}
