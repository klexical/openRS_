package com.openrs.dash

import com.openrs.dash.data.ThermalPredictor
import com.openrs.dash.data.ThermalPredictor.ClimbTrend
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class ThermalPredictorTest {

    @Test
    fun `a disproved extra degree cannot extend a plateau as earlier intervals expire`() {
        for (start in listOf(49, 52, 53)) for (duration in 0..2) {
            val p = ThermalPredictor()
            for (t in -105..88) {
                val c = when {
                    t < -80 -> 97
                    t < -70 -> 98
                    t < -43 -> 99
                    t < 0 -> 101
                    t in start until start + duration -> 104
                    else -> 103
                }
                p.recordSample("C", 1_000_000L + t * 1_000L, c.toDouble(), 85.0)
                val eta = p.predict("C", 115.0, 85.0)?.timeToCriticalMin
                val message = "start $start, duration $duration at second $t"
                when {
                    t in 0 until start -> assertNotNull(message, eta)
                    // Two reports at 104 establish a new high. A single
                    // report is disproved only after two lower readings.
                    duration == 2 && t == 58 -> assertNotNull(message, eta)
                    duration < 2 && t >= maxOf(54, start + 2) -> assertNull(message, eta)
                }
            }
        }
    }

    @Test
    fun `a corrected crossing cannot postpone an established plateau as the window advances`() {
        for (extra in listOf(false, true)) {
            for (period in listOf(1_000L, 1_015L)) {
                val p = ThermalPredictor()
                val end = if (period == 1_000L) 120_501L else 120_000L
                val second = if (period == 1_000L) 66_000L else 63_000L
                for (i in -40..120) {
                    val time = i * period
                    if (time >= end - period / 2) break
                    val c = when {
                        extra && i == -1 -> 100
                        time < 0 -> 98
                        time < 27_000 -> 99
                        time < second -> 101
                        else -> 103
                    }
                    p.recordSample("C", 1_000_000L + time, c.toDouble(), 85.0)
                }
                // A full pause of twice the median interval ended the
                // climb. A subsequent single degree cannot start it again.
                p.recordSample("C", 1_000_000L + end, 104.0, 85.0)
                assertNull("extra $extra, period $period", p.predict("C", 115.0, 85.0)?.timeToCriticalMin)
            }
        }
    }

    @Test
    fun `a disproved first warm reading cannot conceal a plateau at the operating floor`() {
        for (extra in listOf(false, true)) {
            val p = ThermalPredictor()
            for (i in -40..122) {
                val c = when {
                    extra && i == -1 -> 100
                    i < 0 -> 84
                    i < 25 -> 99
                    i < 77 -> 101
                    else -> 103
                }
                p.recordSample("C", 1_000_000L + i * 975L, c.toDouble(), 85.0)
            }
            p.recordSample("C", 1_000_000L + 120_000L, 104.0, 85.0)
            assertFalse("extra $extra", p.shouldAlert("C", 115.0, 85.0))
        }
    }


    @Test
    fun `a later wobble keeps corrected intervals but a real reversal retires them`() {
        for (extra in listOf(false, true)) for (wobble in listOf(1, -1, -2)) {
            val p = ThermalPredictor()
            for (t in 0..179) {
                val c = when {
                    extra && t == 134 -> 117
                    t == 141 -> 116 + wobble
                    t == 179 -> 119
                    else -> 110 + 2 * (t / 45)
                }
                p.recordSample("Oil", t * 1_000L, c.toDouble(), 80.0)
            }
            val eta = p.predict("Oil", 130.0, 80.0)?.timeToCriticalMin
            val message = "extra $extra, wobble $wobble"
            if (wobble == -2) {
                assertNull(message, eta)
            } else {
                assertNotNull(message, eta)
                assertEquals(message, 4.125, eta!!, 1e-10)
            }
        }
    }


    @Test
    fun `a second lower report confirms the timing at the first lower report`() {
        for (extra in listOf(false, true)) {
            val p = ThermalPredictor()
            // The first of the three crossings leaves the window between
            // the return to 116 and the confirmation one second later.
            for (t in 0..238) {
                val c = when {
                    extra && t == 179 -> 117
                    t == 238 -> 119
                    else -> 110 + 2 * (t / 60)
                }
                p.recordSample("Oil", t * 1_000L, c.toDouble(), 80.0)
            }
            assertEquals(2.0, p.predict("Oil", 129.0, 80.0)!!.climbRateCPerMin, 1e-10)
            assertTrue(p.shouldAlert("Oil", 129.0, 80.0))
            assertFalse(p.shouldAlert("Oil", 129.01, 80.0))
        }
    }


    @Test
    fun `alert horizon handles converted Fahrenheit limits without rounding the time`() {
        val p = ThermalPredictor(minSamples = 3, polled = true)
        for (i in 0..2) p.recordSample("RDU", 1_000L + 36_000L * i, 81.0 + 2 * i, 40.0)
        val crit = (215.0 - 32) * 5 / 9
        assertTrue(p.shouldAlert("RDU", crit, 40.0))
        assertFalse(p.shouldAlert("RDU", crit, 40.0, horizonMin = 4.999999))
        assertFalse(p.shouldAlert("RDU", crit + 1e-8, 40.0))
        assertEquals((crit - 85) / (120.0 / 36), p.predict("RDU", crit, 40.0)!!.timeToCriticalMin!!, 0.0)
    }

    @Test
    fun droppingTheFirstObservationCannotStartAForecastOnAnUnsupportedStep() {
        val p = ThermalPredictor()
        // The final step follows a plateau. At 1001 ms per report the
        // oldest reading expires during the hold, changing the earlier fit.
        val history = listOf(99) + List(20) { 98 } + List(20) { 99 } + List(12) { 100 } + List(28) { 101 }
        history.forEachIndexed { i, c -> p.recordSample("C", i * 1001L, c.toDouble(), 85.0) }
        repeat(65) { i ->
            p.recordSample("C", (history.size + i) * 1001L, 102.0, 85.0)
            assertFalse("repeat $i", p.shouldAlert("C", 115.0, 85.0))
        }
    }

    @Test fun aReturningRecorderChannelMustStartOverAfterItsLastReadingExpires() {
        for (next in listOf(100.0, 101.0)) {
            val p = ThermalPredictor()
            for (i in 0..10) p.recordSample("Oil", i * 1_000L, 90.0 + i)
            p.recordSample("Oil", 11_000L, 100.0)
            assertTrue(p.shouldAlert("Oil", 130.0, 80.0))
            assertNull(p.slopeCPerMin("Oil", 132_000L))
            assertNull(p.predict("Oil", 130.0, 80.0))

            for (i in 0..9) {
                val now = 133_000L + i * 1_000L
                p.recordSample("Oil", now, next + i * 0.5)
                val slope = p.slopeCPerMin("Oil", now)
                if (i < 9) assertNull(slope) else assertEquals(30.0, slope!!, 1e-9)
            }
        }
    }

    @Test fun repeatedDriveSummariesAllowOneSourceToExpireWhileOthersContinue() {
        val p = ThermalPredictor()
        for (i in 0..202) {
            val now = i * 1_000L
            val oil = when (i) {
                in 0..10 -> 90.0 + i
                in 11..71 -> 100.0
                in 72..192 -> -99.0
                else -> 91.0 + i - 193
            }
            p.recordSample("Oil", now, oil)
            p.recordSample("Coolant", now, 90.0)
            val current = p.slopeCPerMin("Oil", now)
            if (i >= 9) assertEquals(0.0, p.slopeCPerMin("Coolant", now)!!, 0.0)
            if (i in 192..201) assertNull(current)
            if (i == 202) assertEquals(60.0, current!!, 0.0)
        }
    }

    @Test fun anExpiredWindowHasNoPredictionUntilAnotherReading() {
        val p = ThermalPredictor()
        p.recordSample("Oil", 1_000L, 110.0)
        assertNull(p.slopeCPerMin("Oil", 150_000L))
        assertNull(p.predict("Oil", 130.0, 80.0))
        p.recordSample("Oil", 151_000L, 130.0)
        assertTrue(p.predict("Oil", 130.0, 80.0)!!.reached)
    }

    @Test fun aSilentSensorCannotSupplyAnExpiredEndSlope() {
        val p = ThermalPredictor()
        repeat(10) { p.recordSample("Oil", it * 1000L, 90.0 + it) }
        assertNotNull(p.slopeCPerMin("Oil", 9000))
        assertNull(p.slopeCPerMin("Oil", 150000))
    }

    private lateinit var predictor: ThermalPredictor

    @Before
    fun setUp() {
        predictor = ThermalPredictor(windowMs = 120_000L, minSamples = 10)
    }

    // ── Prediction logic ────────────────────────────────────────────────────

    @Test
    fun `constant rise predicts correct time to critical`() {
        // 2 °C/min rise from 100°C → 130°C threshold → 15 min
        val t0 = 1_000_000L
        for (i in 0 until 60) {
            val temp = 100.0 + (2.0 / 60.0) * i  // +2°C/min at 1Hz
            predictor.recordSample("OIL", t0 + i * 1000L, temp)
        }
        val pred = predictor.predict("OIL", critThresholdC = 130.0, operatingFloorC = 80.0)
        assertNotNull(pred)
        assertEquals(2.0, pred!!.climbRateCPerMin, 0.1)
        assertNotNull(pred.timeToCriticalMin)
        assertEquals(15.0, pred.timeToCriticalMin!!, 1.0)
    }

    @Test
    fun `warmup gate prevents false alerts below operating floor`() {
        val t0 = 1_000_000L
        for (i in 0 until 30) {
            predictor.recordSample("OIL", t0 + i * 1000L, 40.0 + i * 0.5)
        }
        val pred = predictor.predict("OIL", critThresholdC = 130.0, operatingFloorC = 80.0)
        assertNull("Should return null when current temp is below operating floor", pred)
    }

    @Test
    fun `cooling returns no time to critical`() {
        val t0 = 1_000_000L
        for (i in 0 until 30) {
            predictor.recordSample("OIL", t0 + i * 1000L, 120.0 - i * 0.5)
        }
        val pred = predictor.predict("OIL", critThresholdC = 130.0, operatingFloorC = 80.0)
        assertNotNull(pred)
        assertNull("Cooling should have no time-to-critical", pred!!.timeToCriticalMin)
    }

    @Test
    fun `already at critical returns zero time`() {
        val t0 = 1_000_000L
        for (i in 0 until 15) {
            predictor.recordSample("OIL", t0 + i * 1000L, 130.0 + i * 0.1)
        }
        val pred = predictor.predict("OIL", critThresholdC = 130.0, operatingFloorC = 80.0)
        assertNotNull(pred)
        assertEquals(0.0, pred!!.timeToCriticalMin!!, 0.01)
    }

    @Test
    fun `insufficient samples returns null`() {
        val t0 = 1_000_000L
        for (i in 0 until 5) {
            predictor.recordSample("OIL", t0 + i * 1000L, 100.0 + i)
        }
        assertNull(predictor.predict("OIL", critThresholdC = 130.0, operatingFloorC = 80.0))
    }

    @Test
    fun `unknown sensor returns null`() {
        assertNull(predictor.predict("NONEXISTENT", critThresholdC = 130.0, operatingFloorC = 80.0))
    }

    @Test
    fun `sentinel values are ignored`() {
        val t0 = 1_000_000L
        for (i in 0 until 20) {
            predictor.recordSample("OIL", t0 + i * 1000L, -99.0)
        }
        assertNull(predictor.predict("OIL", critThresholdC = 130.0, operatingFloorC = 80.0))
    }

    // ── Trend classification ────────────────────────────────────────────────

    @Test
    fun `rising trend classified correctly`() {
        val t0 = 1_000_000L
        for (i in 0 until 30) {
            predictor.recordSample("OIL", t0 + i * 1000L, 90.0 + i * (2.0 / 60.0))
        }
        assertEquals(ClimbTrend.RISING, predictor.trend("OIL"))
    }

    @Test
    fun `cooling trend classified correctly`() {
        val t0 = 1_000_000L
        for (i in 0 until 30) {
            predictor.recordSample("OIL", t0 + i * 1000L, 120.0 - i * (2.0 / 60.0))
        }
        assertEquals(ClimbTrend.COOLING, predictor.trend("OIL"))
    }

    @Test
    fun `stable trend classified correctly`() {
        val t0 = 1_000_000L
        for (i in 0 until 30) {
            predictor.recordSample("OIL", t0 + i * 1000L, 100.0 + i * 0.001)
        }
        assertEquals(ClimbTrend.STABLE, predictor.trend("OIL"))
    }

    @Test
    fun `unknown sensor trend is stable`() {
        assertEquals(ClimbTrend.STABLE, predictor.trend("NONEXISTENT"))
    }

    // ── Dismiss / snooze ────────────────────────────────────────────────────

    @Test
    fun `shouldAlert returns true when approaching critical`() {
        val t0 = 1_000_000L
        for (i in 0 until 30) {
            predictor.recordSample("OIL", t0 + i * 1000L, 120.0 + i * (5.0 / 60.0))
        }
        assertTrue(predictor.shouldAlert("OIL", 130.0, 80.0, horizonMin = 5.0))
    }

    @Test
    fun `shouldAlert returns false after dismiss`() {
        val t0 = 1_000_000L
        for (i in 0 until 30) {
            predictor.recordSample("OIL", t0 + i * 1000L, 120.0 + i * (5.0 / 60.0))
        }
        predictor.dismiss("OIL")
        assertFalse(predictor.shouldAlert("OIL", 130.0, 80.0))
    }

    @Test
    fun `shouldAlert returns false when cooling`() {
        val t0 = 1_000_000L
        for (i in 0 until 30) {
            predictor.recordSample("OIL", t0 + i * 1000L, 120.0 - i * 0.5)
        }
        assertFalse(predictor.shouldAlert("OIL", 130.0, 80.0))
    }

    // ── Reset ───────────────────────────────────────────────────────────────

    @Test
    fun `reset clears all state`() {
        val t0 = 1_000_000L
        for (i in 0 until 20) {
            predictor.recordSample("OIL", t0 + i * 1000L, 100.0 + i)
        }
        predictor.dismiss("OIL")
        predictor.reset()
        assertNull(predictor.predict("OIL", 130.0, 80.0))
        assertEquals(ClimbTrend.STABLE, predictor.trend("OIL"))
    }

    // ── Window trimming ─────────────────────────────────────────────────────

    @Test
    fun `old samples are trimmed from window`() {
        val t0 = 1_000_000L
        // Feed 200 seconds of data (window is 120s)
        for (i in 0 until 200) {
            predictor.recordSample("OIL", t0 + i * 1000L, 90.0 + i * (1.0 / 60.0))
        }
        val pred = predictor.predict("OIL", critThresholdC = 130.0, operatingFloorC = 80.0)
        assertNotNull(pred)
        // Current temp should be near 90 + 200/60 ≈ 93.3, not the first sample
        assertTrue(pred!!.currentC > 92.0)
    }

    // ── Multiple sensors ────────────────────────────────────────────────────

    @Test
    fun `multiple sensors tracked independently`() {
        val t0 = 1_000_000L
        for (i in 0 until 30) {
            predictor.recordSample("OIL", t0 + i * 1000L, 100.0 + i * (2.0 / 60.0))
            predictor.recordSample("COOLANT", t0 + i * 1000L, 95.0 - i * (1.0 / 60.0))
        }
        assertEquals(ClimbTrend.RISING, predictor.trend("OIL"))
        assertEquals(ClimbTrend.COOLING, predictor.trend("COOLANT"))
    }
}
