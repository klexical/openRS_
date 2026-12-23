package com.openrs.dash

import com.openrs.dash.can.CanDecoder
import com.openrs.dash.can.ObdResponseParser
import com.openrs.dash.data.ControlReceipts
import com.openrs.dash.data.DriveMode
import com.openrs.dash.data.EscStatus
import com.openrs.dash.data.ObdMerge
import com.openrs.dash.data.ThermalPredictor
import com.openrs.dash.data.VehicleState
import com.openrs.dash.demo.DemoScenario
import com.openrs.dash.demo.DemoSimulator
import com.openrs.dash.ui.HeatLevel
import com.openrs.dash.ui.TempAvail
import com.openrs.dash.ui.ThermalLimits
import com.openrs.dash.ui.ThermalReadinessEngine
import com.openrs.dash.ui.ThermalSensor
import com.openrs.dash.ui.ThermalState
import com.openrs.dash.ui.ThermalVerdict
import com.openrs.dash.ui.UserPrefs
import com.openrs.dash.ui.CheckMark
import com.openrs.dash.ui.Level
import com.openrs.dash.ui.accentTriadFor
import com.openrs.dash.ui.checklist
import com.openrs.dash.ui.forecastBanner
import com.openrs.dash.ui.forecastMinutes
import com.openrs.dash.ui.vehicleAdvisory
import com.openrs.dash.ui.legibleAccent
import com.openrs.dash.ui.parseThermalInput
import com.openrs.dash.ui.reason
import com.openrs.dash.ui.rsPaintAccent
import com.openrs.dash.ui.shortReason
import com.openrs.dash.ui.tempAvail
import com.openrs.dash.ui.whenDisconnected
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Shared THERMAL readiness — DRIVE row, THERMAL card and the recorder marker all read this verdict.
 * The engine is driven with explicit clocks: wall `now` (freshness stamps, predictor samples) and
 * monotonic `mono` (holds), one evaluation per simulated second unless a test says otherwise.
 */
class ThermalReadinessTest {

    private val t0 = 1_700_000_000_000L
    private val street = ThermalLimits.from(UserPrefs(tempPreset = "street"))
    private val track = ThermalLimits.from(UserPrefs(tempPreset = "track"))
    private val fahrenheit = UserPrefs(tempUnit = "F")
    private val celsius = UserPrefs(tempUnit = "C")

    private lateinit var engine: ThermalReadinessEngine
    private var sec = 0L                     // simulated seconds since t0
    private val now get() = t0 + sec * 1000L

    private fun ThermalVerdict.row(label: String, p: UserPrefs = celsius) = checklist(p).first { it.label == label }

    @Before fun setUp() { engine = ThermalReadinessEngine(); sec = 0L }

    /** Readings stamped [ageMs] before `now` unless [ages] overrides per tag; -99 = never reported. */
    private fun car(
        oil: Double = 95.0, coolant: Double = 90.0, ptu: Double = 60.0, rdu: Double = 45.0,
        clutchL: Double = -99.0, clutchR: Double = -99.0,
        ageMs: Long = 500L, ages: Map<String, Long> = emptyMap(), connected: Boolean = true,
    ): VehicleState {
        val values = mapOf("oilTempC" to oil, "coolantTempC" to coolant, "ptuTempC" to ptu, "rduTempC" to rdu,
            "awdClutchTempL" to clutchL, "awdClutchTempR" to clutchR)
        val stamps = values.filter { it.value > -90 || it.key in ages }.mapValues { now - (ages[it.key] ?: ageMs) }
        return VehicleState(
            isConnected = connected, oilTempC = oil, coolantTempC = coolant, ptuTempC = ptu, rduTempC = rdu,
            awdClutchTempL = clutchL, awdClutchTempR = clutchR, fieldLastUpdateMs = stamps,
        )
    }

    private fun eval(vs: VehicleState, limits: ThermalLimits = street): ThermalVerdict =
        engine.evaluate(vs, limits, now, sec * 1000L)

    // Give transport time its own origin, independent of both other clocks.
    private fun arrival(elapsedMs: Long) = -10_000_000_000L + elapsedMs * 1_000_000L

    /** One evaluation per second for [n] seconds; returns the last verdict. */
    private fun run(n: Int, limits: ThermalLimits = street, vs: () -> VehicleState): ThermalVerdict {
        var v: ThermalVerdict? = null
        repeat(n) { sec++; v = eval(vs(), limits) }
        return v!!
    }

    // ── TEMPS READY ─────────────────────────────────────────────────────────

    @Test
    fun `a transient early degree cannot retire a later crossing at the same temperature`() {
        // 3 C/min. Through second 64 an extra degree appears every seventh
        // report. Two following lower reports disprove each early change.
        for (t in 0..200) {
            val extra = if (t <= 64 && t % 7 == 1) 1 else 0
            val c = 95 + t / 20 + extra
            val v = run(1) { car(coolant = c.toDouble()) }
            val r = v.reading(ThermalSensor.COOLANT)!!
            val message = "second $t, $c C"
            if (t < 100) {
                assertFalse(message, r.forecastLive)
                assertFalse(message, r.forecastRecovering)
            } else if (t < 200) {
                assertTrue(message, r.forecastLive)
                if (t == 100) assertEquals(message, 5.0, requireNotNull(v.banners.single().timeToCriticalMin), 1e-9)
            } else {
                assertEquals(message, ThermalState.TEMPERATURE_HIGH, v.state)
            }
        }
    }

    @Test
    fun `two disproved highs cannot retire the next genuine timed rise early`() {
        for (highs in listOf(emptySet(), setOf(42), setOf(46), setOf(42, 43, 46), setOf(42, 46))) {
            setUp()
            // Two reports at 42 and 43 establish a real high. Its deadline
            // stays at 62 even with another dip and return through second 50.
            val established = 43 in highs
            for (t in 0..80) {
                val c = when {
                    t in highs -> 100
                    t < 50 -> 95 + t / 10
                    t < 70 -> 100
                    else -> 101 + (t - 70) / 10
                }
                val v = run(1) { car(coolant = c.toDouble()) }
                if (t < 48) continue
                val r = v.reading(ThermalSensor.COOLANT)!!
                val message = "early reports $highs, second $t"
                val expired = established && t in 62..79
                assertEquals(message, !expired, r.forecastLive)
                assertEquals(message, expired && t < 72, r.forecastRecovering)
                if (!established && t in 50..69) {
                    assertEquals(message, 2.5, v.banners.single().timeToCriticalMin!!, 1e-9)
                }
                val state = if (expired && t >= 72) ThermalState.TEMPS_READY else ThermalState.HEAT_RISING
                assertEquals(message, state, v.state)
            }
        }
    }

    @Test
    fun `separate disproved highs cannot repeatedly lift a regression ceiling`() {
        for (step in 1..2) {
            setUp()
            val interval = 20 * step
            val first = 2 * interval + 3
            val second = first + 9
            var previous = 0.0
            for (t in 0..second + 22) {
                val c = when {
                    t < interval -> 102 - 2 * step
                    t < 2 * interval -> 102 - step
                    t == first || t == second -> 103
                    else -> 102
                }
                val v = run(1) { car(coolant = c.toDouble()) }
                val r = v.reading(ThermalSensor.COOLANT)!!
                val message = "step $step, second $t"
                if (t == first - 1) {
                    previous = r.rateCPerMin!!
                    assertTrue(message, previous in 0.1..2.59)
                }
                if (t in first + 2 until second || t >= second + 2) {
                    assertFalse(message, r.forecastLive)
                    r.rateCPerMin?.let { assertTrue(message, it <= previous + 1e-10) }
                }
                if (t >= second + 12) assertEquals(message, ThermalState.TEMPS_READY, v.state)
            }
        }
    }

    @Test
    fun `an extra degree cannot raise a regression ceiling on return to the previous high`() {
        for (duration in 0..2) {
            setUp()
            var previous = 0.0
            for (t in 0..82) {
                val c = when {
                    t < 20 -> 100
                    t < 40 -> 101
                    t in 43 until 43 + duration -> 103
                    t == 82 -> 105
                    else -> 102
                }
                val v = run(1) { car(coolant = c.toDouble()) }
                val r = v.reading(ThermalSensor.COOLANT)!!
                val message = "duration $duration, second $t"
                when {
                    t == 82 -> assertEquals(message, ThermalState.TEMPERATURE_HIGH, v.state)
                    t == 42 -> {
                        assertFalse(message, r.forecastLive)
                        previous = r.rateCPerMin!!
                        assertEquals(2.4041811846689893, previous, 1e-10)
                    }
                    duration == 0 -> assertFalse(message, r.forecastLive)
                    t in 43..44 || duration == 2 && t in 45..50 -> assertTrue(message, r.forecastLive)
                    // The second lower report disproves the extra degree.
                    duration == 1 && t >= 45 -> {
                        assertFalse(message, r.forecastLive)
                        r.rateCPerMin?.let { assertTrue(message, it <= previous + 1e-10) }
                        val state = if (t < 55) ThermalState.HEAT_RISING else ThermalState.TEMPS_READY
                        assertEquals(message, state, v.state)
                    }
                }
            }
        }
    }

    @Test
    fun `a one degree dip or return cannot postpone the end of a flat climb`() {
        // Relative to 104 C, the preceding intervals were 10, 27 and
        // 43 seconds. The plateau ends the rise at twice their median.
        for (pattern in listOf("steady", "return", "dip", "alternating", "early")) {
            setUp()
            for (t in -105..90) {
                val c = when {
                    t < -80 -> 98
                    t < -70 -> 99
                    t < -43 -> 100
                    t < 0 -> 102
                    t == 90 -> 105
                    pattern == "return" && t == 53 -> 103
                    pattern == "dip" && t in 54..59 -> 103
                    pattern == "alternating" && t >= 53 && t % 2 == 1 -> 103
                    pattern == "early" && t in 45..52 -> 103
                    else -> 104
                }
                val v = run(1) { car(coolant = c.toDouble()) }
                if (t < 0) continue
                val message = "$pattern at second $t"
                val r = v.reading(ThermalSensor.COOLANT)!!
                assertEquals(message, t < 54, r.forecastLive)
                val expected = when {
                    t == 90 -> ThermalState.TEMPERATURE_HIGH
                    t < 64 -> ThermalState.HEAT_RISING // includes the ten-second hold
                    else -> ThermalState.TEMPS_READY
                }
                assertEquals(message, expected, v.state)
            }
        }
    }

    @Test
    fun `a return from a dip at the window edge cannot create a crossing`() {
        for ((low, advance) in listOf(0 to 140, 1 to 140, 2 to 140, 9 to 140, 20 to 140, 1 to 139, 9 to 134)) {
            setUp()
            // At second 140 the window starts at second 20 with 98 C.
            // Only the full 97 C baseline makes that report a new high.
            // For earlier advances part of the dip is still in the window.
            for (t in 0..220) {
                val c = when {
                    t in 20 - low until 20 -> 97
                    t < 65 -> 98
                    t < 95 -> 100
                    t < advance -> 101
                    else -> 103
                }
                val v = run(1) { car(coolant = c.toDouble()) }
                if (t < advance) continue
                val r = v.reading(ThermalSensor.COOLANT)!!
                val msg = "lower reports $low, advance $advance, second $t"
                assertEquals(msg, low == 20 && t < 200, r.forecastLive)
                if (low < 20) {
                    assertFalse(msg, r.forecastRecovering)
                    assertTrue(msg, v.banners.isEmpty())
                } else if (t == 140) {
                    assertEquals(msg, 34.0 / 7, v.banners.single().timeToCriticalMin!!, 1e-10)
                }
            }
        }
    }

    @Test
    fun `an ordinary advance keeps a corrected oil crossing after a one degree dip`() {
        for (extra in listOf(false, true)) for (dip in 0..2) {
            setUp()
            for (t in 0..225) {
                val c = when {
                    extra && t == 134 -> 117
                    t == 141 -> 116 - dip
                    else -> 110 + 2 * (t / 45)
                }
                val v = run(1) { car(oil = c.toDouble()) }
                if (t < 180) continue
                val msg = "extra $extra, dip $dip, second $t"
                if (t == 225) {
                    assertEquals(msg, ThermalState.TEMPERATURE_HIGH, v.state)
                } else {
                    assertEquals(msg, dip < 2, v.reading(ThermalSensor.OIL)!!.forecastLive)
                    if (dip < 2) assertEquals(msg, 4.5, v.banners.single().timeToCriticalMin!!, 1e-10)
                }
            }
        }
    }

    @Test
    fun `an expiring isolated degree cannot erase or create the first crossing`() {
        for (first in listOf(98, 99, 84)) for (extra in listOf(false, true)) {
            for (advance in 164..166) {
                setUp()
                for (t in 0..advance + 40) {
                    val c = when {
                        extra && t == 44 -> 100
                        t < 45 -> first
                        t < 85 -> 99
                        t < 125 -> 101
                        t < advance -> 102
                        t < advance + 40 -> 104
                        else -> 105
                    }
                    val v = run(1) { car(coolant = c.toDouble()) }
                    val r = v.reading(ThermalSensor.COOLANT)!!
                    val message = "first $first, extra $extra, advance $advance, second $t"
                    // 99 is a fresh crossing only from 98, while second 45
                    // still belongs to the window. 84 is below the floor.
                    when {
                        t == advance + 40 -> assertEquals(message, ThermalState.TEMPERATURE_HIGH, v.state)
                        t < advance || first != 98 || advance > 165 -> assertFalse(message, r.forecastLive)
                        else -> {
                            assertEquals(message, ThermalState.HEAT_RISING, v.state)
                            assertTrue(message, r.forecastLive)
                            val rate = if (advance == 165) 2.4 else 2.417282619040066
                            assertEquals(message, rate, r.rateCPerMin!!, 1e-10)
                            assertEquals(message, 11.0 / rate, v.banners.single().timeToCriticalMin!!, 1e-10)
                        }
                    }
                }
            }
        }
    }


    @Test
    fun `warm on the first fresh sample is ready at once and names the preset`() {
        val v = eval(car())
        assertEquals(ThermalState.TEMPS_READY, v.state)
        assertTrue(v.isReady)
        // Says what is true — monitored temps meet the selected profile — not "ready for track use"
        assertEquals("Monitored temperatures meet the STREET profile", v.reason(fahrenheit))
        assertEquals("within TRACK profile", eval(car(), track).shortReason(fahrenheit))
    }

    // ── Warm-up ─────────────────────────────────────────────────────────────

    @Test
    fun `normal warm-up needs minimum plus 1 C held 10 s and the reason names that target`() {
        // Small steps: a 20 °C jump in seconds would (correctly) trip the existing heat forecast
        assertEquals(ThermalState.ENGINE_WARMING, eval(car(oil = 79.6)).state)
        val atMin = run(3) { car(oil = 80.4) }                     // at the minimum, under min + 1
        assertEquals(ThermalState.ENGINE_WARMING, atMin.state)
        assertTrue(atMin.reason(celsius), "Oil warming · ready at 81°C" in atMin.reason(celsius))
        val counting = run(9) { car(oil = 81.0) }                  // 0 … 8 s above the target
        assertEquals(ThermalState.ENGINE_WARMING, counting.state)
        assertTrue(counting.reason(celsius), "Oil steady above 81°C · 8\u00A0of\u00A010\u00A0s" in counting.reason(celsius))
        assertEquals(ThermalState.ENGINE_WARMING, run(1) { car(oil = 81.0) }.state)   // 9 s
        assertEquals(ThermalState.TEMPS_READY, run(1) { car(oil = 81.0) }.state)      // 10 s
    }

    @Test
    fun `a delayed evaluation never counts as several passing seconds`() {
        eval(car(oil = 79.6))
        sec++; eval(car(oil = 82.0))                               // hold starts
        sec += 9; val late = eval(car(oil = 82.0))                 // one evaluation 9 s later: hold restarts
        assertEquals(ThermalState.ENGINE_WARMING, late.state)
        assertEquals(ThermalState.ENGINE_WARMING, run(9) { car(oil = 82.0) }.state)
        assertEquals(ThermalState.TEMPS_READY, run(1) { car(oil = 82.0) }.state)
    }

    @Test
    fun `dropping below a warm-up minimum ends TEMPS READY on the next evaluation`() {
        assertEquals(ThermalState.TEMPS_READY, eval(car()).state)
        sec++
        val v = eval(car(oil = 79.0))
        assertEquals(ThermalState.ENGINE_WARMING, v.state)
        assertTrue(v.reason(celsius), "Oil warming · ready at 81°C" in v.reason(celsius))
        // Polled sensor too — no margin, no delay
        engine.reset(); sec++; eval(car()); sec++
        assertEquals(ThermalState.DRIVETRAIN_WARMING, eval(car(rdu = 29.0)).state)
    }

    @Test
    fun `a polled drivetrain reading warms up on one fresh poll`() {
        assertEquals(ThermalState.DRIVETRAIN_WARMING, eval(car(rdu = 25.0)).state)
        sec++
        assertEquals(ThermalState.DRIVETRAIN_WARMING, eval(car(rdu = 30.5)).state)     // under min + 1
        sec++
        assertEquals(ThermalState.TEMPS_READY, eval(car(rdu = 31.0)).state)
    }

    // ── Heat ────────────────────────────────────────────────────────────────

    @Test
    fun `worsening is immediate and a fresh warn blocks ready`() {
        assertEquals(ThermalState.TEMPS_READY, eval(car()).state)
        sec++
        val high = eval(car(oil = 121.0))
        assertEquals(ThermalState.TEMPERATURE_HIGH, high.state)
        assertFalse(high.isReady)
        sec++
        assertEquals(ThermalState.OVERHEATING, eval(car(oil = 130.0)).state)            // at crit = critical
    }

    @Test
    fun `high but cooling holds until 2 C under warn for 10 s and says what it waits for`() {
        eval(car(oil = 125.0))
        val falling = run(12) { car(oil = 125.0 - sec * 0.4) }    // 120.2 °C after 12 s, cooling 24 °C/min
        assertEquals(ThermalState.TEMPERATURE_HIGH, falling.state)
        assertTrue(falling.reason(celsius), "cooling" in falling.reason(celsius))
        val margin = run(2) { car(oil = 119.0) }                   // under warn, not under warn − 2
        assertEquals(ThermalState.TEMPERATURE_HIGH, margin.state)
        assertTrue(margin.reading(ThermalSensor.OIL)!!.heatRecovering)
        assertEquals("Oil cooling — confirming recovery · needs below 118°C", margin.reason(celsius))
        assertFalse(margin.reason(celsius), "≥" in margin.reason(celsius))           // no comparison that's no longer true
        assertEquals("Oil 119°C, needs <118°C", margin.row("Below STREET warning").value)   // exact target in the checklist
        val holding = run(5) { car(oil = 117.0) }
        assertTrue(holding.reason(celsius), "Oil cooling — confirming recovery · 4\u00A0of\u00A010\u00A0s" == holding.reason(celsius))
        assertEquals("Oil cooling 4/10", holding.shortReason(celsius))       // DRIVE: same progress, compact
        assertEquals(ThermalState.TEMPERATURE_HIGH, run(5) { car(oil = 117.0) }.state)   // 9 s
        assertEquals(ThermalState.TEMPS_READY, run(1) { car(oil = 117.0) }.state)        // 10 s
    }

    @Test
    fun `overheating steps down to temperature high only after crit minus 2 C for 10 s`() {
        eval(car(oil = 132.0))
        assertEquals(ThermalState.OVERHEATING, run(5) { car(oil = 129.0) }.state)        // under crit, inside margin
        assertEquals(ThermalState.OVERHEATING, run(10) { car(oil = 127.0) }.state)       // 0 … 9 s
        assertEquals(ThermalState.TEMPERATURE_HIGH, run(1) { car(oil = 127.0) }.state)   // still ≥ warn
        // Any new rise above the limit is immediate again
        sec++
        assertEquals(ThermalState.OVERHEATING, eval(car(oil = 131.0)).state)
    }

    @Test
    fun `predictive warning gives HEAT RISING below warn, then holds 10 s after it clears`() {
        // Coolant climbing 6 °C/min from 95 °C: STREET warn 105, crit 115 → crit in < 5 min
        val rising = run(30) { car(coolant = 95.0 + sec * 0.1) }
        assertEquals(ThermalState.HEAT_RISING, rising.state)
        val f = rising.reading(ThermalSensor.COOLANT)!!.forecast!!
        assertTrue(f.minutesToCrit <= 5.0)
        assertTrue(rising.reason(celsius), "Coolant rising — could reach critical in" in rising.reason(celsius))
        // Flat for the predictor's 120 s window: the forecast clears, held 10 s
        val flat = run(150) { car(coolant = 98.0) }
        assertEquals(ThermalState.TEMPS_READY, flat.state)
    }

    @Test
    fun `cooling below warning clears the heat hold without predicting the previous climb`() {
        run(90) { car(oil = 90.0) }
        val high = run(13) { car(oil = 125.0) }
        assertEquals(ThermalState.TEMPERATURE_HIGH, high.state)
        val first = run(1) { car(oil = 117.0) }
        assertTrue(first.reading(ThermalSensor.OIL)!!.heatRecovering)
        assertFalse(first.banners.any { it.sensorLabel == "OIL" })
        assertNotEquals(ThermalPredictor.ClimbTrend.RISING, first.reading(ThermalSensor.OIL)!!.trend)
        assertEquals(ThermalState.TEMPERATURE_HIGH, run(9) { car(oil = 117.0) }.state)
        val after = run(1) { car(oil = 117.0) }
        assertEquals(ThermalState.TEMPS_READY, after.state)
        assertNull(after.reading(ThermalSensor.OIL)!!.forecast)
        assertTrue(after.banners.isEmpty())
        assertNull(after.vehicleAdvisory())
    }

    @Test
    fun `a short bounce across the forecast floor cannot turn a gentle climb into a fast countdown`() {
        run(20) { car(coolant = 84.0) }
        run(18) { car(coolant = 85.0) }
        run(12) { car(coolant = 84.0) }
        run(4) { car(coolant = 85.0) }
        run(5) { car(coolant = 86.0) }
        val v = run(1) { car(coolant = 87.0) }
        assertTrue(v.reading(ThermalSensor.COOLANT)!!.rateCPerMin!! < 5.6)
        assertNull(v.reading(ThermalSensor.COOLANT)!!.forecast)
        assertTrue(v.banners.isEmpty())
    }

    @Test
    fun `return to a previous temperature cannot start accelerating on the flat`() {
        run(45) { car(coolant = 104.0) }
        run(75) { car(coolant = 100.0) }
        repeat(90) {
            val level = run(1) { car(coolant = 104.0) }
            assertNull("second $sec", level.reading(ThermalSensor.COOLANT)!!.forecast)
            assertTrue(level.banners.isEmpty())
        }
    }

    @Test
    fun `a single four degree step after two steady minutes cannot accelerate into a forecast`() {
        run(120) { car(coolant = 100.0) }
        repeat(90) {
            val v = run(1) { car(coolant = 104.0) }
            assertTrue("second $sec", v.banners.isEmpty())
        }
    }

    @Test
    fun `a rebound after a four second dip cannot become a new climb by staying level`() {
        run(30) { car(coolant = 101.0) }
        run(4) { car(coolant = 97.0) }
        repeat(30) {
            assertTrue(run(1) { car(coolant = 101.0) }.banners.isEmpty())
        }
    }

    @Test
    fun `sliding older samples out of a flat tail cannot shorten its countdown`() {
        run(90) { car(coolant = 99.0) }
        run(25) { car(coolant = 100.0 + (sec - 91) * 4 / 25) }
        val first = run(1) { car(coolant = 104.0) }.banners.single()
        var earliest = first.timeToCriticalMin!!
        repeat(35) {
            val next = run(1) { car(coolant = 104.0) }.banners.singleOrNull()?.timeToCriticalMin
            assertTrue("second $sec", next == null || next >= earliest)
            earliest = next ?: Double.POSITIVE_INFINITY
        }
    }

    @Test
    fun `three short steps after a steady oil reading do not establish a new fast pace`() {
        run(120) { car(oil = 86.0) }
        run(5) { car(oil = 87.0) }
        run(7) { car(oil = 88.0) }
        repeat(11) {
            assertTrue(run(1) { car(oil = 89.0) }.banners.isEmpty())
        }
        assertTrue(run(1) { car(oil = 88.0) }.banners.isEmpty())
    }

    @Test
    fun `a sustained rapid rise is timed from the climb after two steady minutes`() {
        run(120) { car(coolant = 85.0) }
        val v = run(10) { car(coolant = 85.0 + sec - 120) }
        val forecast = v.banners.single()
        assertEquals(60.0, forecast.climbRateCPerMin, 0.0001)
        assertEquals(20.0, forecast.timeToCriticalMin!! * 60, 0.0001)
    }

    @Test
    fun `a one degree dip cannot turn the previous flat shelf into an accelerating climb`() {
        run(45) { car(coolant = 101.0) }
        run(10) { car(coolant = 104.0) }
        repeat(30) {
            val v = run(1) { car(coolant = 103.0) }
            assertTrue("second $sec", v.banners.isEmpty())
            assertNull(v.reading(ThermalSensor.COOLANT)!!.forecast)
        }
        repeat(10) {
            val v = run(1) { car(coolant = 103.0 + sec % 2) }
            assertTrue("second $sec", v.banners.isEmpty())
        }
    }

    @Test
    fun `a brief two step rebound cannot build a countdown from a stationary temperature`() {
        run(30) { car(coolant = 103.0) }
        run(1) { car(coolant = 101.0) }
        run(1) { car(coolant = 102.0) }
        repeat(20) {
            val v = run(1) { car(coolant = 103.0) }
            assertTrue("second $sec", v.banners.isEmpty())
            assertNull(v.reading(ThermalSensor.COOLANT)!!.forecast)
        }
    }

    @Test
    fun `an old one degree wobble cannot bury a recent rapid rise under a steady minute`() {
        run(120) { car(coolant = if (sec == 61L) 86.0 else 85.0) }
        val v = run(10) { car(coolant = 85.0 + sec - 120) }
        assertEquals(20.0, v.banners.single().timeToCriticalMin!! * 60, 0.0001)
    }

    @Test
    fun `a single wobble within a sustained climb cannot reset the forecast to a long flat period`() {
        run(120) { car(coolant = 90.0) }
        repeat(40) {
            val v = run(1) { car(coolant = if (sec == 137L) 93.0 else 91.0 + (sec - 121) / 5) }
            if (sec >= 136) {
                assertTrue("second $sec", v.reading(ThermalSensor.COOLANT)!!.forecastLive)
                assertEquals(12.0, v.banners.single().climbRateCPerMin, 0.01)
            }
        }
    }

    @Test
    fun `a climb which ended on a long shelf cannot set the pace of the next one`() {
        run(20) { car(coolant = 85.0 + sec / 5) }
        val shelf = run(80) { car(coolant = 89.0) }
        assertTrue(shelf.banners.isEmpty())
        val first = run(1) { car(coolant = 90.0) }
        assertTrue(first.banners.isEmpty())
        val fast = run(9) { car(coolant = 89.0 + sec - 100) }
        assertEquals(16.0, fast.banners.single().timeToCriticalMin!! * 60, 0.0001)
    }

    @Test
    fun `a brief return to the baseline preserves the first climb interval on either side of a step`() {
        for (dip in listOf(10, 11)) {
            setUp()
            run(120) { car(oil = 100.0) }
            repeat(49) { t ->
                val v = run(1) { car(oil = if (t == dip) 100.0 else 101.0 + t / 12) }
                if (t < 48) assertTrue("dip $dip, second $t", v.banners.isEmpty())
                else assertEquals(5.0, v.banners.single().timeToCriticalMin!!, 0.001)
            }
        }
    }

    @Test
    fun `a new degree cannot revive a climb that cleared after an uneven staircase`() {
        run(8) { car(coolant = 99.0) }
        run(8) { car(coolant = 100.0) }
        run(13) { car(coolant = 101.0) }
        run(25) { car(coolant = 102.0) }
        run(1) { car(coolant = 101.0) }
        val flat = run(50) { car(coolant = 103.0) }
        assertNull(flat.reading(ThermalSensor.COOLANT)!!.forecast)
        val once = run(1) { car(coolant = 104.0) }
        assertTrue(once.banners.isEmpty())
    }

    @Test
    fun `a single old rise before a long shelf cannot slow a new sustained climb`() {
        run(40) { car(oil = 85.0) }
        run(80) { car(oil = 86.0) }
        repeat(40) { t ->
            val v = run(1) { car(oil = 87.0 + t / 5) }
            if (t >= 15) assertEquals("second $t", 12.0, v.banners.single().climbRateCPerMin, 0.01)
        }
    }

    @Test
    fun `a one degree dip and return cannot disprove a high already reported repeatedly`() {
        run(20) { car(coolant = 102.0) }
        val high = run(10) { car(coolant = 104.0) }
        assertTrue(high.banners.isEmpty())
        for (c in listOf(103.0, 104.0, 103.0, 103.0, 104.0)) {
            val v = run(1) { car(coolant = c) }
            assertTrue("second $sec, ${v.banners}", v.banners.isEmpty())
            assertFalse(v.reading(ThermalSensor.COOLANT)!!.forecastLive)
        }
    }

    @Test
    fun `an earlier climb cannot reverse the sign of a later cooling trend`() {
        val first = listOf(111, 111, 110, 109, 108, 107, 106, 107) + List(8) { 108 }
        val second = listOf(109, 110, 111, 111, 110, 109, 108, 107, 106)
        val values = first + second
        val v = run(values.size) { car(coolant = values[sec.toInt() - 1].toDouble()) }
        assertEquals(106.0, v.reading(ThermalSensor.COOLANT)!!.valueC!!, 0.0)
        assertEquals(ThermalState.TEMPERATURE_HIGH, v.state)
        assertNotEquals(ThermalPredictor.ClimbTrend.RISING, v.reading(ThermalSensor.COOLANT)!!.trend)
        assertFalse(v.reason(celsius).contains("rising"))
    }

    @Test
    fun `the PTU oscillating on the Race critical boundary cannot establish a climb`() {
        val race = ThermalLimits.from(UserPrefs(tempPreset = "race"))
        repeat(6) { n ->
            run(2, race) { car(ptu = 89.0) }
            val v = run(2, race) { car(ptu = 90.0) }
            assertEquals(ThermalState.OVERHEATING, v.state)
            assertTrue(v.banners.single().reached)
            assertNotEquals("step $n", ThermalPredictor.ClimbTrend.RISING, v.reading(ThermalSensor.PTU)!!.trend)
            assertFalse(v.reason(celsius).contains("above critical"))
        }
    }

    @Test
    fun `a critical hold says what is pending without claiming that a steady PTU is cooling`() {
        run(1) { car(ptu = 110.0) }
        val v = run(14) { car(ptu = 109.0) }
        assertEquals(ThermalState.OVERHEATING, v.state)
        assertTrue(v.reading(ThermalSensor.PTU)!!.heatRecovering)
        assertTrue(v.reason(celsius).contains("confirming recovery · needs below 108°C"))
        assertFalse(v.reason(celsius).contains("cooling"))
        assertFalse(v.shortReason(celsius).contains("cooling"))
        assertTrue(v.banners.isEmpty())
    }

    @Test
    fun `the same isolated degree every third second cannot accelerate into a forecast`() {
        run(120) { car(coolant = 97.0) }
        repeat(60) {
            for (temp in listOf(101.0, 102.0, 101.0)) {
                val v = run(1) { car(coolant = temp) }
                assertTrue("second $sec, ${v.banners}", v.banners.isEmpty())
                assertNull(v.reading(ThermalSensor.COOLANT)!!.forecast)
            }
        }
    }

    @Test
    fun `a single two degree spike every ten seconds cannot keep renewing the recovery hold`() {
        run(120) { car(coolant = 101.0) }
        repeat(24) {
            run(9) { car(coolant = 101.0) }
            val v = run(1) { car(coolant = 103.0) }
            assertTrue("second $sec, ${v.banners}", v.banners.isEmpty())
            assertNull(v.reading(ThermalSensor.COOLANT)!!.forecast)
        }
    }

    @Test
    fun `repeating two-step oscillations do not keep the alert active every ten seconds`() {
        run(120) { car(coolant = 101.0) }
        repeat(16) { cycle ->
            run(8) { car(coolant = 101.0) }
            run(1) { car(coolant = 102.0) }
            val v = run(1) { car(coolant = 103.0) }
            if (cycle >= 3) {
                assertNull("cycle $cycle", v.reading(ThermalSensor.COOLANT)!!.forecast)
                assertTrue(v.banners.isEmpty())
            }
        }
        // A rise beyond the repeating range is new evidence.
        assertTrue(run(1) { car(coolant = 104.0) }.reading(ThermalSensor.COOLANT)!!.forecastLive)
    }

    @Test
    fun `a newly reported hot step warns without claiming a steady temperature`() {
        run(90) { car(coolant = 98.0) }
        val hot = run(3) { car(coolant = 116.0) }
        assertEquals(ThermalState.OVERHEATING, hot.state)
        assertTrue(hot.banners.single().reached)
        assertFalse(hot.reason(fahrenheit), "steady" in hot.reason(fahrenheit))
        assertNull(hot.reading(ThermalSensor.COOLANT)!!.trend)
    }

    @Test
    fun `a rise to critical cannot inherit a cooling rate from an earlier one degree dip`() {
        run(12) { car(coolant = 102.0 + sec) }
        run(35) { car(coolant = 113.0) }
        run(35) { car(coolant = 112.0) }
        run(1) { car(coolant = 114.0) }
        repeat(3) {
            val v = run(1) { car(coolant = 115.0) }
            assertEquals(ThermalState.OVERHEATING, v.state)
            assertTrue(v.banners.single().reached)
            assertFalse(v.reason(celsius), v.reason(celsius).contains("cooling"))
            assertFalse(v.shortReason(celsius).contains("↓"))
            assertNotEquals(ThermalPredictor.ClimbTrend.COOLING, v.reading(ThermalSensor.COOLANT)!!.trend)
        }
    }

    @Test
    fun `a drop to the critical boundary cannot inherit a rising rate from an earlier step`() {
        run(30) { car(coolant = 120.0) }
        for (c in 119 downTo 112) run(1) { car(coolant = c.toDouble()) }
        run(30) { car(coolant = 116.0) }
        run(30) { car(coolant = 117.0) }
        repeat(5) {
            val v = run(1) { car(coolant = 115.0) }
            assertEquals(ThermalState.OVERHEATING, v.state)
            assertTrue(v.banners.single().reached)
            assertFalse(v.reason(celsius), v.reason(celsius).contains("rising"))
            assertFalse(v.shortReason(celsius).contains("↑"))
            assertNotEquals(ThermalPredictor.ClimbTrend.RISING, v.reading(ThermalSensor.COOLANT)!!.trend)
        }
    }

    @Test
    fun `rising through warning cannot show cooling on the last two steps before critical`() {
        run(30) { car(coolant = 111.0) }
        run(30) { car(coolant = 110.0) }
        for (c in 112..115) {
            val v = run(1) { car(coolant = c.toDouble()) }
            assertEquals(if (c < 115) ThermalState.TEMPERATURE_HIGH else ThermalState.OVERHEATING, v.state)
            assertFalse(v.reason(celsius), v.reason(celsius).contains("cooling"))
            assertFalse(v.shortReason(celsius).contains("↓"))
        }
    }

    @Test
    fun `a merged clutch warning respects equality on either side`() {
        for (limit in listOf(90.0, 120.0)) {
            for (left in listOf(limit, limit + 1)) {
                setUp()
                val v = eval(car(clutchL = left, clutchR = 2 * limit + 1 - left))
                val severity = if (limit == 90.0) "warning" else "critical"
                assertEquals("Both clutches reached $severity limit · ${limit.toInt() + 1}°C", v.reason(celsius))
            }
        }
    }

    @Test
    fun `an expired RDU fit cannot claim that the last rise is easing`() {
        for (temp in listOf(65.0, 73.0)) {
            val report = car(rdu = temp)
            run(37) { report }
        }
        val last = car(rdu = 81.0)
        assertTrue(run(1) { last }.reading(ThermalSensor.RDU)!!.forecastLive)
        val v = run(49) { last }
        assertEquals(ThermalState.HEAT_RISING, v.state)
        assertFalse(v.reading(ThermalSensor.RDU)!!.forecastLive)
        assertTrue(v.banners.isEmpty())
        assertTrue(v.reason(celsius), "RDU forecast on hold" in v.reason(celsius))
        assertEquals("RDU hold", v.shortReason(celsius))
        val row = v.row("No heat forecast")
        assertEquals(CheckMark.ALERT, row.mark)
        assertTrue(row.value, "RDU hold" in row.value)
        assertNull(run(10) { last }.reading(ThermalSensor.RDU)!!.forecast)
    }

    @Test
    fun `returning to the critical PTU limit after a single fall cannot claim cooling`() {
        run(15) { car(ptu = 107.0) }
        run(75) { car(ptu = 111.0) }
        run(30) { car(ptu = 109.0) }
        val v = run(1) { car(ptu = 110.0) }
        assertEquals(ThermalState.OVERHEATING, v.state)
        assertTrue(v.banners.single().reached)
        assertFalse(v.reason(celsius), "cooling" in v.reason(celsius))
        assertFalse("↓" in v.shortReason(celsius))
    }

    @Test
    fun `waiting at a lower level after one step cannot start a cooling trend`() {
        run(120) { car(ptu = 111.0) }
        repeat(30) {
            val v = run(1) { car(ptu = 109.0) }
            assertEquals(ThermalState.OVERHEATING, v.state)
            assertTrue(v.reading(ThermalSensor.PTU)!!.heatRecovering)
            assertFalse("second $sec " + v.reason(celsius), "cooling" in v.reason(celsius))
            assertFalse("cooling" in v.shortReason(celsius))
        }
    }

    @Test
    fun `a sustained climb in two degree steps can slow without losing every interval`() {
        for (step in 0..9) {
            val c = 86.0 + step * 2
            val v = run(10 + step) { car(coolant = c) }
            if (step >= 4) {
                assertTrue("step $step", v.reading(ThermalSensor.COOLANT)!!.forecastLive)
                assertTrue(v.banners.single().timeToCriticalMin!! in 1.0..5.0)
            }
        }
        val stopped = run(60) { car(coolant = 104.0) }
        assertTrue(stopped.banners.isEmpty())
        assertNull(stopped.reading(ThermalSensor.COOLANT)!!.forecast)
    }

    @Test
    fun `a live countdown above warning stays on the checklist when the early hold ends`() {
        for (t in 0..45) {
            val v = run(1) { car(coolant = 100.0 + t / 3) }
            if (t in 15..44) {
                assertEquals(ThermalState.TEMPERATURE_HIGH, v.state)
                val eta = v.banners.single().timeToCriticalMin!!
                val row = v.row("No heat forecast")
                assertEquals("second $t", CheckMark.ALERT, row.mark)
                assertEquals("second $t", "Coolant 115°C in ${forecastMinutes(eta)}", row.value)
                assertTrue(v.row("No heat forecast", fahrenheit).value.contains("239°F"))
            } else if (t == 45) {
                assertEquals(ThermalState.OVERHEATING, v.state)
                assertTrue(v.banners.single().reached)
                assertFalse(" in " in v.row("No heat forecast").value)
            }
        }
    }

    @Test
    fun `a small rebound to critical pauses a supported cooling label`() {
        run(20) { car(ptu = 112.0) }
        run(10) { car(ptu = 110.0) }
        val lower = run(1) { car(ptu = 109.0) }
        assertEquals(ThermalPredictor.ClimbTrend.COOLING, lower.reading(ThermalSensor.PTU)!!.trend)
        val back = run(1) { car(ptu = 110.0) }
        assertTrue(back.banners.single().reached)
        assertFalse(back.reason(celsius), "cooling" in back.reason(celsius))
    }

    @Test
    fun `a two degree poll gap has no intermediate reports to support a longer countdown`() {
        for (temp in listOf(65.0, 73.0, 75.0)) {
            val report = car(rdu = temp)
            val v = run(37) { report }
            if (temp == 75.0) assertTrue(v.reading(ThermalSensor.RDU)!!.forecastLive)
        }
        val flat = run(1) { car(rdu = 75.0) }
        assertTrue(flat.banners.isEmpty())
        assertTrue(flat.reading(ThermalSensor.RDU)!!.forecastRecovering)
    }

    @Test
    fun `an expired climb stays expired as old intervals leave the window`() {
        run(20) { car(coolant = 97.0) }
        run(20) { car(coolant = 99.0) }
        run(36) { car(coolant = 101.0) }
        val peak = run(1) { car(coolant = 103.0) }
        assertTrue(peak.reading(ThermalSensor.COOLANT)!!.forecastLive)
        val end = run(64) { car(coolant = 103.0) }
        assertNull(end.reading(ThermalSensor.COOLANT)!!.forecast)
        repeat(15) {
            val v = run(1) { car(coolant = 104.0) }
            assertTrue("second $sec", v.banners.isEmpty())
            assertNull(v.reading(ThermalSensor.COOLANT)!!.forecast)
        }
    }

    @Test
    fun `a larger advance can start three new measured crossing intervals`() {
        run(120) { car(coolant = 85.0) }
        for (value in listOf(86, 87, 88, 89, 92, 93, 94)) run(5) { car(coolant = value.toDouble()) }
        val v = run(1) { car(coolant = 95.0) }
        assertEquals(ThermalState.HEAT_RISING, v.state)
        assertEquals(12.0, v.banners.single().climbRateCPerMin, 0.0001)
    }

    @Test
    fun `a repeated value below the peak cannot start a countdown as the window slides`() {
        val custom = ThermalLimits("custom", street.profile.copy(coolWarnC = 113.0, coolCritC = 116.0))
        for (limits in listOf(street, custom)) {
            setUp()
            run(12, limits) { car(coolant = 110.0) }
            run(30, limits) { car(coolant = 109.0) }
            run(40, limits) { car(coolant = 111.0) }
            run(20, limits) { car(coolant = 112.0) }
            repeat(65) { n ->
                val v = run(1, limits) { car(coolant = 111.0) }
                if (n >= 10) {
                    assertTrue("second $sec, $limits", v.banners.isEmpty())
                    assertNull(v.reading(ThermalSensor.COOLANT)!!.forecast)
                    assertEquals(if (limits == street) ThermalState.TEMPERATURE_HIGH else ThermalState.TEMPS_READY, v.state)
                }
            }
        }
    }

    @Test
    fun `a cooling pause ending in a return to the starting temperature cannot create a new forecast`() {
        val race = ThermalLimits.from(UserPrefs(tempPreset = "race"))
        // Symmetric synthetic descent to the operating floor and back.
        for (value in listOf(87, 86, 85, 86)) run(15, race) { car(coolant = value.toDouble()) }
        repeat(30) {
            val v = run(1, race) { car(coolant = 87.0) }
            assertNull(v.reading(ThermalSensor.COOLANT)!!.forecast)
        }
    }

    @Test
    fun `an established climb cannot become ready during a larger advance`() {
        run(120) { car(coolant = 85.0) }
        for (value in 86..89) run(5) { car(coolant = value.toDouble()) }
        for (value in 92..96) repeat(5) {
            val v = run(1) { car(coolant = value.toDouble()) }
            assertEquals("second $sec", ThermalState.HEAT_RISING, v.state)
            assertTrue("second $sec", v.reading(ThermalSensor.COOLANT)!!.forecastLive)
            assertEquals(12.0, v.banners.single().climbRateCPerMin, 0.0001)
        }
    }

    @Test
    fun `successive larger advances cannot erase an established approach to a limit`() {
        run(120) { car(coolant = 85.0) }
        for (value in 86..89) run(4) { car(coolant = value.toDouble()) }
        for (value in listOf(92, 95, 96, 97, 98)) repeat(4) {
            val v = run(1) { car(coolant = value.toDouble()) }
            assertEquals("second $sec", ThermalState.HEAT_RISING, v.state)
            assertTrue("second $sec", v.reading(ThermalSensor.COOLANT)!!.forecastLive)
            assertEquals("second $sec", 15.0, v.banners.single().climbRateCPerMin, 0.0001)
        }
    }

    @Test
    fun `uneven intervals after repeated dips no longer depend on a distant starting pace`() {
        for (alternate in listOf(false, true)) {
            val rates = listOf(15, 25, 30).map { interval ->
                setUp()
                val highs = listOf(
                    100 - 3 * interval, 100 - 2 * interval, 100 - interval, 100,
                    129, 158, 212, 258, 312, 358, 412
                )
                var rate: Double? = null
                for (t in 0..412) {
                    val i = highs.count { it <= t }
                    val dip = i >= 4 && (!alternate || i % 2 == 0) && t + 1 == highs.getOrNull(i)
                    val c = 85 + minOf(i, 4) + 2 * maxOf(i - 4, 0) - if (dip) 1 else 0
                    val v = run(1) { car(coolant = c.toDouble()) }
                    if (t == 412) rate = v.reading(ThermalSensor.COOLANT)!!.rateCPerMin
                }
                checkNotNull(rate)
            }
            for (rate in rates) assertEquals("alternate $alternate", rates.first(), rate, 1e-10)
        }
    }

    @Test
    fun `recurring dips cannot renew an old pace on each new two degree high`() {
        for (interval in listOf(15, 25, 30)) for (alternate in listOf(false, true)) {
            setUp()
            // The early pace is 4, 2.4 or 2 C/min. From second 100 all
            // versions of each trace have the same measured highs.
            val highs = listOf(
                100 - 3 * interval, 100 - 2 * interval, 100 - interval, 100,
                129, 158, 208, 258, 308, 358, 408, 458
            )
            for (t in 0..458) {
                val i = highs.count { it <= t }
                val dip = i >= 4 && (!alternate || i % 2 == 0) && t + 1 == highs.getOrNull(i)
                val c = 85 + minOf(i, 4) + 2 * maxOf(i - 4, 0) - if (dip) 1 else 0
                val v = run(1) { car(coolant = c.toDouble()) }
                val r = v.reading(ThermalSensor.COOLANT)!!
                val msg = "interval $interval, alternate $alternate, second $t"
                when {
                    t == 129 -> assertEquals(msg, 60.0 / interval, r.rateCPerMin!!, 1e-10)
                    t in 308..407 -> {
                        assertEquals(msg, ThermalState.TEMPS_READY, v.state)
                        assertFalse(msg, r.forecastRecovering)
                        assertTrue(msg, v.banners.isEmpty())
                        if (!dip) assertEquals(msg, 2.4, r.rateCPerMin!!, 1e-10)
                    }
                    t in 408..456 -> {
                        assertTrue(msg, r.forecastLive)
                        assertEquals(msg, 5.0, v.banners.single().timeToCriticalMin!!, 1e-10)
                    }
                    t == 458 -> assertEquals(msg, ThermalState.TEMPERATURE_HIGH, v.state)
                }
            }
        }
    }

    @Test
    fun `successive larger advances cannot manufacture an earlier countdown`() {
        for (value in listOf(85, 86, 87, 88, 89, 92)) run(18) { car(coolant = value.toDouble()) }
        repeat(18) {
            val v = run(1) { car(coolant = 95.0) }
            assertEquals("second $sec", ThermalState.TEMPS_READY, v.state)
            assertTrue(v.banners.isEmpty())
        }
    }

    @Test
    fun `trimming the first steady period cannot break a sequence of measured crossings`() {
        for (value in 94..97) run(23) { car(oil = value.toDouble()) }
        for (value in listOf(98, 101, 102, 103)) run(10) { car(oil = value.toDouble()) }
        // The 95..98 readings still span three complete 23 s intervals.
        // Only the first period at 94 has been cut by the window.
        val v = run(1) { car(oil = 106.0) }
        assertEquals(ThermalState.TEMPS_READY, v.state)
        assertTrue(v.banners.isEmpty())
        assertEquals(60.0 / 23.0, v.reading(ThermalSensor.OIL)!!.rateCPerMin!!, 0.0001)
    }

    @Test
    fun `losing the original baseline cannot turn a large step into a warning or a recovery hold`() {
        for (value in listOf(85, 86, 87, 88, 89, 92, 93, 94, 95)) repeat(20) {
            val v = run(1) { car(coolant = value.toDouble()) }
            if (value >= 87) assertEquals("second $sec", ThermalState.TEMPS_READY, v.state)
            assertNull(v.reading(ThermalSensor.COOLANT)!!.forecast)
        }
    }

    @Test
    fun `an older crossing leaving the window cannot accelerate two large steps`() {
        for (value in listOf(85, 86, 87, 88, 89, 93)) run(25) { car(coolant = value.toDouble()) }
        for (value in 97..99) repeat(4) {
            val v = run(1) { car(coolant = value.toDouble()) }
            assertEquals("second $sec", ThermalState.TEMPS_READY, v.state)
            assertNull(v.reading(ThermalSensor.COOLANT)!!.forecast)
        }
        // Three new intervals support the faster rate independently of the old pace.
        val v = run(1) { car(coolant = 100.0) }
        assertEquals(ThermalState.HEAT_RISING, v.state)
        assertEquals(15.0, v.banners.single().climbRateCPerMin, 0.0001)
    }

    @Test
    fun `a second jump preserves a slower interval between the two advances`() {
        for (value in 94..97) run(4) { car(oil = value.toDouble()) }
        for (value in listOf(98, 101, 102)) run(5) { car(oil = value.toDouble()) }
        val v = run(1) { car(oil = 105.0) }
        assertEquals(12.0, v.banners.single().climbRateCPerMin, 0.0001)
    }

    @Test
    fun `a large step cannot cap a new climb after a plateau or a cooldown`() {
        for (cool in listOf(true, false)) {
            setUp()
            for (value in listOf(85, 86, 87, 88, 89, 93)) run(20) { car(coolant = value.toDouble()) }
            val start = if (cool) 90.0 else 93.0
            run(if (cool) 35 else 22) { car(coolant = start) }
            run(12) { car(coolant = start + 2) }
            run(12) { car(coolant = start + 4) }
            val v = run(1) { car(coolant = start + 6) }
            assertEquals(ThermalState.HEAT_RISING, v.state)
            assertTrue(v.banners.single().climbRateCPerMin > 3.0)
        }
    }

    @Test
    fun `crossing the two minute boundary cannot change earlier timing on a slow climb`() {
        for (value in 94..97) run(32) { car(oil = value.toDouble()) }
        for (value in listOf(98, 101, 102, 103)) run(30) { car(oil = value.toDouble()) }
        val v = run(1) { car(oil = 106.0) }
        assertEquals(60.0 / 32, v.reading(ThermalSensor.OIL)!!.rateCPerMin!!, 0.0001)
        assertEquals(ThermalState.TEMPS_READY, v.state)
    }

    @Test
    fun `an RDU poll returning to the previous high cannot supply the first gain`() {
        for (dip in listOf(false, true)) {
            setUp()
            // At 89 C a preceding 85 C has just left the fit. With that
            // poll the return from 84 C to 85 C only recovers the dip.
            val prior = if (dip) listOf(85.0) else emptyList()
            for (c in prior + listOf(84.0, 85.0, 85.0)) {
                val poll = car(rdu = c)
                run(37) { poll }
            }
            val latest = car(rdu = 89.0)
            repeat(20) {
                val v = run(1) { latest }
                val r = v.reading(ThermalSensor.RDU)!!
                assertEquals("dip $dip, second $sec", !dip, r.forecastLive)
                assertFalse(r.forecastRecovering)
                if (dip) {
                    assertTrue(v.banners.isEmpty())
                    assertEquals(ThermalState.TEMPS_READY, v.state)
                } else {
                    assertEquals(11.0 * 37 / 90, v.banners.single().timeToCriticalMin!!, 1e-9)
                }
            }
            assertEquals(ThermalState.TEMPERATURE_HIGH, run(1) { car(rdu = 90.0) }.state)
        }
    }

    @Test
    fun `a held RDU forecast stays anchored to the last poll until evidence expires`() {
        for (temp in listOf(84.0, 85.0, 85.0)) {
            val report = car(rdu = temp)
            run(37) { report }
        }
        val latest = car(rdu = 89.0)
        val first = run(1) { latest }.banners.single()
        assertEquals("RDU", first.sensorLabel)
        // The oldest of four polls expires during this hold. Three are
        // still current. Removing the oldest would change the fitted rate.
        assertEquals(first, run(22) { latest }.banners.single())
        val expired = run(25) { latest }
        assertTrue(expired.banners.isEmpty())
        assertTrue(expired.reading(ThermalSensor.RDU)!!.fresh)
    }

    @Test
    fun `a dip before a capped advance cannot shorten its observed plateau as the window moves`() {
        for (split in listOf(false, true)) for (dip in 0..2) for (stopped in listOf(true, false)) {
            setUp()
            // The degree at 156 can split an interval. At 207 a one-degree
            // dip makes the next two-degree advance a three-degree receipt.
            // The rate cap still applies. The 102 C plateau must allow the
            // next ordinary increase at 260 even as earlier intervals expire.
            for (t in 0..312) {
                val rise = if (stopped) minOf(t / 52, 4) else t / 52
                val c = when {
                    split && t == 156 -> 99
                    t == 207 -> 100 - dip
                    else -> 94 + 2 * rise
                }
                val v = run(1) { car(coolant = c.toDouble()) }
                val r = v.reading(ThermalSensor.COOLANT)!!
                val msg = "split $split, dip $dip, stopped $stopped, second $t"
                val expect = !stopped && dip < 2 && t in 260..311
                assertEquals(msg, expect, r.forecastLive)
                if (expect && split && dip == 1) {
                    assertEquals(msg, 4.8125, v.banners.single().timeToCriticalMin!!, 1e-9)
                }
                if (stopped && t >= 310) {
                    assertFalse(msg, r.forecastRecovering)
                    assertTrue(msg, (r.rateCPerMin ?: 0.0) <= 0.0)
                } else if (!stopped && t == 312) {
                    assertEquals(msg, ThermalState.TEMPERATURE_HIGH, v.state)
                }
            }
        }
    }

    @Test
    fun `a brief intermediate degree cannot conceal a sustained two degree climb`() {
        for (period in listOf(20, 24)) for (brief in listOf(0, 1, 4)) {
            setUp()
            val start = if (period == 20) 87 else 90
            val end = if (period == 20) 160 else 168
            val v = run(end + 1) {
                val elapsed = sec - 1
                val extra = if (elapsed % period >= period - brief) 1 else 0
                car(coolant = start.toDouble() + 2 * (elapsed / period) + extra)
            }
            assertEquals("period $period, brief $brief", ThermalState.HEAT_RISING, v.state)
            val b = v.banners.single()
            assertEquals(120.0 / period, b.climbRateCPerMin, 0.001)
            assertEquals((115 - b.currentC) * period / 120, b.timeToCriticalMin!!, 0.001)
        }
    }

    @Test
    fun `two matching slow intervals can establish a pace when three cannot fit`() {
        for (value in 87..101 step 2) run(49) { car(coolant = value.toDouble()) }
        repeat(49) {
            val v = run(1) { car(coolant = 103.0) }
            assertEquals("second $sec", ThermalState.HEAT_RISING, v.state)
            assertEquals(4.9, v.banners.single().timeToCriticalMin!!, 0.001)
        }
        assertEquals(ThermalState.TEMPERATURE_HIGH, run(1) { car(coolant = 105.0) }.state)
    }

    @Test
    fun `a clipped interval cannot withdraw a live estimate during a regular climb`() {
        for (value in 87..103 step 2) {
            run(38) { car(coolant = value.toDouble()) }
            repeat(16) {
                val v = run(1) { car(coolant = value + 1.0) }
                if (value == 103) {
                    assertTrue(v.reading(ThermalSensor.COOLANT)!!.forecastLive)
                    assertEquals(4.95, v.banners.single().timeToCriticalMin!!, 0.001)
                }
            }
        }
    }

    @Test
    fun `different two degree intervals cannot be treated as a regular pair`() {
        val race = ThermalLimits.from(UserPrefs(tempPreset = "race"))
        // Synthetic warm-up interrupted by a dip back below the floor.
        for (value in listOf(83, 84, 85, 84)) run(15, race) { car(coolant = value.toDouble()) }
        for (value in 85..87) run(5 * (value - 84), race) { car(coolant = value.toDouble()) }
        repeat(30) {
            val v = run(1, race) { car(coolant = 88.0) }
            assertNull("second $sec", v.reading(ThermalSensor.COOLANT)!!.forecast)
        }
    }

    @Test
    fun `one split interval cannot hide a regular climb before the measured warning`() {
        for ((start, end, period) in listOf(Triple(89, 99, 33), Triple(97, 103, 45))) {
            setUp()
            for (value in start..end - 2 step 2) {
                run(if (value == end - 2) period - 1 else period) {
                    car(coolant = value.toDouble())
                }
            }
            run(1) { car(coolant = end - 1.0) }
            repeat(period) {
                val v = run(1) { car(coolant = end.toDouble()) }
                assertTrue("period $period, second $sec", v.reading(ThermalSensor.COOLANT)!!.forecastLive)
                assertEquals((115.0 - end) * period / 120, v.banners.single().timeToCriticalMin!!, 0.001)
            }
        }
    }

    @Test
    fun `a large step cannot accelerate a steady climb with sparse polls`() {
        for (value in 72..81) {
            val report = car(rdu = value.toDouble())
            run(37) { report }
        }
        val v = run(1) { car(rdu = 85.0) }
        assertEquals(ThermalState.TEMPS_READY, v.state)
        assertEquals(60.0 / 37, v.reading(ThermalSensor.RDU)!!.rateCPerMin!!, 0.001)
    }

    @Test
    fun `a large step retains the slower fitted rate before four highs are available`() {
        for (value in 95..97) run(20) { car(coolant = value.toDouble()) }
        val v = run(1) { car(coolant = 101.0) }
        assertEquals(ThermalState.TEMPS_READY, v.state)
        assertTrue(v.reading(ThermalSensor.COOLANT)!!.rateCPerMin!! in 2.4..2.405)
    }

    @Test
    fun `two successive faster polls can confirm a change of pace`() {
        for (value in listOf(77, 78, 79, 81, 85)) {
            val report = car(rdu = value.toDouble())
            val v = run(37) { report }
            assertEquals("RDU $value", ThermalState.TEMPS_READY, v.state)
            assertTrue(v.banners.isEmpty())
        }
        val confirmed = run(1) { car(rdu = 89.0) }
        assertTrue(confirmed.reading(ThermalSensor.RDU)!!.forecastLive)
        assertTrue(confirmed.banners.single().timeToCriticalMin!! < 3.0)
    }

    @Test
    fun `a partial first interval leaving the window cannot end a steady climb`() {
        for (seconds in listOf(1, 22, 44)) {
            setUp()
            run(45 - seconds) { car(coolant = 97.0) }
            run(seconds) { car(coolant = 98.0) }
            run(45) { car(coolant = 99.0) }
            run(45) { car(coolant = 101.0) }
            repeat(45) {
                val v = run(1) { car(coolant = 103.0) }
                assertTrue("intermediate $seconds, second $sec", v.reading(ThermalSensor.COOLANT)!!.forecastLive)
                assertEquals(4.5, v.banners.single().timeToCriticalMin!!, 0.001)
            }
        }
    }

    @Test
    fun `a large poll outside the window cannot limit a later regular RDU climb`() {
        for (prefix in listOf(listOf(77, 78, 79), listOf(79, 80, 81))) {
            setUp()
            for (value in prefix + listOf(82, 83, 85, 86, 88, 89)) {
                val report = car(rdu = value.toDouble())
                val v = run(37) { report }
                if (value >= 88) {
                    val eta = if (value == 88) 4.625 else 11 * 37 / (1.4 * 60)
                    assertTrue("$prefix, $value", v.reading(ThermalSensor.RDU)!!.forecastLive)
                    assertEquals(eta, v.banners.single().timeToCriticalMin!!, 0.001)
                }
            }
        }
    }

    @Test
    fun `two matching intervals remain comparable when both intermediate degrees are reported`() {
        for ((temp, count) in listOf(97 to 20, 98 to 40, 99 to 10, 100 to 20, 101 to 30)) {
            run(count) { car(coolant = temp.toDouble()) }
        }
        val before = run(1) { car(coolant = 102.0) }
        assertEquals(2.4, before.reading(ThermalSensor.COOLANT)!!.rateCPerMin!!, 0.001)
        assertTrue(before.banners.isEmpty())
        run(39) { car(coolant = 102.0) }
        run(10) { car(coolant = 103.0) }
        repeat(20) {
            val v = run(1) { car(coolant = 104.0) }
            assertTrue("second $sec", v.reading(ThermalSensor.COOLANT)!!.forecastLive)
            assertEquals(11.0 / 2.4, v.banners.single().timeToCriticalMin!!, 0.001)
        }
        assertEquals(ThermalState.TEMPERATURE_HIGH, run(1) { car(coolant = 105.0) }.state)
    }

    @Test
    fun `the fifth high can rule an estimate in or out near the horizon`() {
        for ((period, first, second) in listOf(Triple(30, 1, 29), Triple(48, 47, 24))) {
            setUp()
            for (value in 90..94 step 2) run(period) { car(coolant = value.toDouble()) }
            run(first) { car(coolant = 96.0) }
            run(period - first) { car(coolant = 97.0) }
            run(second) { car(coolant = 98.0) }
            run(period - second) { car(coolant = 99.0) }
            repeat(period) {
                val v = run(1) { car(coolant = 100.0) }
                val r = v.reading(ThermalSensor.COOLANT)!!
                if (period == 30) {
                    assertTrue("second $sec", r.forecastLive)
                    assertEquals(3.75, v.banners.single().timeToCriticalMin!!, 0.001)
                } else {
                    assertTrue("second $sec", v.banners.isEmpty())
                    assertFalse(r.forecastLive)
                }
            }
        }
    }

    @Test
    fun `an early intermediate degree still allows one full preceding interval`() {
        for (value in 90..94 step 2) run(30) { car(coolant = value.toDouble()) }
        run(24) { car(coolant = 96.0) }
        run(6) { car(coolant = 97.0) }
        run(2) { car(coolant = 98.0) }
        run(28) { car(coolant = 99.0) }
        repeat(30) {
            val v = run(1) { car(coolant = 100.0) }
            assertTrue("second $sec", v.reading(ThermalSensor.COOLANT)!!.forecastLive)
            assertEquals(3.75, v.banners.single().timeToCriticalMin!!, 0.001)
        }
    }

    @Test
    fun `an isolated high cannot keep limiting a normal climb after two lower reports`() {
        for (extra in listOf(false, true)) {
            setUp()
            repeat(226) { t ->
                val c = if (extra && t == 134) 103.0 else 96.0 + 2 * (t / 45)
                val v = run(1) { car(coolant = c) }
                if (t in 180..224) {
                    assertTrue("extra $extra second $t", v.reading(ThermalSensor.COOLANT)!!.forecastLive)
                    assertEquals(4.125, v.banners.single().timeToCriticalMin!!, 0.001)
                }
                if (t == 225) assertEquals(ThermalState.TEMPERATURE_HIGH, v.state)
            }
        }
    }

    @Test
    fun `the size of a new rise after a dip uses the previous observation`() {
        for (v in 96..99) run(24) { car(coolant = v.toDouble()) }
        run(10) { car(coolant = 100.0) }
        run(10) { car(coolant = 99.0) }
        repeat(12) {
            val v = run(1) { car(coolant = 102.0) }
            assertTrue("second $sec", v.banners.isEmpty())
            assertEquals(2.5, v.reading(ThermalSensor.COOLANT)!!.rateCPerMin!!, 0.001)
        }
    }

    @Test
    fun `sliding the window cannot restart cooling on either critical recovery summary`() {
        for ((value, n) in listOf(116 to 40, 117 to 70, 116 to 30, 115 to 3)) {
            run(n) { car(coolant = value.toDouble()) }
        }
        repeat(60) { held ->
            val v = run(1) { car(coolant = 114.0) }
            assertEquals(ThermalState.OVERHEATING, v.state)
            assertTrue(v.reading(ThermalSensor.COOLANT)!!.heatRecovering)
            if (held >= 10) {
                assertFalse("THERMAL after $held seconds", "cooling" in v.reason(celsius))
                assertFalse("DRIVE after $held seconds", "cooling" in v.shortReason(celsius))
                assertNotEquals(ThermalPredictor.ClimbTrend.COOLING, v.reading(ThermalSensor.COOLANT)!!.trend)
            }
        }
    }

    @Test
    fun `a correction keeps a limit supported independently of the extra degree`() {
        for (priorJump in listOf(false, true)) {
            setUp()
            for (v in 90..94) run(24) { car(coolant = v.toDouble()) }
            if (priorJump) run(9) { car(coolant = 97.0) }
            val corrected = if (priorJump) 99.0 else 97.0
            run(1) { car(coolant = corrected + 1) }
            run(8) { car(coolant = corrected) }
            val v = run(1) { car(coolant = corrected + 1) }
            assertEquals(2.5, v.reading(ThermalSensor.COOLANT)!!.rateCPerMin!!, 0.001)
            assertTrue(v.banners.isEmpty())
        }
    }

    @Test
    fun `allow two observation intervals before expiring a split two degree climb`() {
        for (late in 0..2) {
            setUp()
            for ((c, n) in listOf(92 to 20, 94 to 20, 96 to 10, 97 to 10, 98 to 20 + late)) {
                run(n) { car(coolant = c.toDouble()) }
            }
            repeat(20) {
                val v = run(1) { car(coolant = 100.0) }
                val r = v.reading(ThermalSensor.COOLANT)!!
                assertTrue("late $late, second $sec", r.forecastLive)
                assertEquals((40 + late) / 16.0, v.banners.single().timeToCriticalMin!!, 0.001)
            }
        }
    }

    @Test
    fun `a disproved degree on a flat baseline cannot hide the first real step`() {
        for (early in listOf(false, true)) {
            setUp()
            repeat(65) { t ->
                run(1) { car(coolant = if (early && t == 10) 101.0 else 100.0) }
            }
            for (c in 101..103) run(15) { car(coolant = c.toDouble()) }
            repeat(15) {
                val v = run(1) { car(coolant = 104.0) }
                assertTrue("extra $early, second $sec", v.reading(ThermalSensor.COOLANT)!!.forecastLive)
                assertEquals(2.75, v.banners.single().timeToCriticalMin!!, 0.001)
            }
            assertEquals(ThermalState.TEMPERATURE_HIGH, run(1) { car(coolant = 105.0) }.state)
        }
    }

    @Test
    fun `a disproved degree cannot become the baseline at the exact window boundary`() {
        repeat(121) { t -> run(1) { car(coolant = if (t == 16) 101.0 else 100.0) } }
        for (c in 101..103) run(5) { car(coolant = c.toDouble()) }
        repeat(5) {
            val v = run(1) { car(coolant = 104.0) }
            assertTrue("second $sec", v.reading(ThermalSensor.COOLANT)!!.forecastLive)
            assertEquals(55 / 60.0, v.banners.single().timeToCriticalMin!!, 0.001)
        }
    }

    @Test
    fun `a disproved single degree above a larger jump must keep the previous limit`() {
        for (extra in listOf(false, true)) {
            setUp()
            for (c in 93..97) run(24) { car(coolant = c.toDouble()) }
            run(3) { car(coolant = 100.0) }
            run(1) { car(coolant = if (extra) 101.0 else 100.0) }
            run(5) { car(coolant = 100.0) }
            for (c in 101..102) {
                val v = run(9) { car(coolant = c.toDouble()) }
                assertEquals(2.5, v.reading(ThermalSensor.COOLANT)!!.rateCPerMin!!, 0.001)
                assertNull("extra $extra, second $sec", v.reading(ThermalSensor.COOLANT)!!.forecast)
            }
            val confirmed = run(1) { car(coolant = 103.0) }
            assertEquals(1.8, confirmed.banners.single().timeToCriticalMin!!, 0.001)
        }
    }

    @Test
    fun `repeated disproved highs cannot let one early degree accelerate a slow climb`() {
        repeat(79) { t ->
            val extra = if (t % 7 == 1) 1 else 0
            val v = run(1) { car(coolant = 96.0 + t / 25 + extra) }
            assertNull("second $sec", v.reading(ThermalSensor.COOLANT)!!.forecast)
            assertTrue(v.banners.isEmpty())
        }
    }

    @Test
    fun `a matching pair cannot turn into a slower fit while the latest report stays unchanged`() {
        for ((c, n) in listOf(98 to 54, 100 to 36, 101 to 18, 102 to 45, 103 to 9)) {
            run(n) { car(coolant = c.toDouble()) }
        }
        repeat(36) {
            val v = run(1) { car(coolant = 104.0) }
            assertTrue("second $sec", v.reading(ThermalSensor.COOLANT)!!.forecastLive)
            assertEquals(4.95, v.banners.single().timeToCriticalMin!!, 0.001)
        }
        assertEquals(ThermalState.TEMPERATURE_HIGH, run(1) { car(coolant = 105.0) }.state)
    }

    @Test
    fun `holding an early degree must retain the slower full fit across the operating floor`() {
        repeat(41) { t ->
            val c = 84 + t / 10 + if (t == 1 || t == 14) 1 else 0
            run(1) { car(coolant = c.toDouble()) }
        }
        repeat(5) {
            val v = run(1) { car(coolant = 89.0) }
            val r = v.reading(ThermalSensor.COOLANT)!!
            assertEquals("second $sec", 6.0, r.rateCPerMin!!, 0.001)
            assertEquals(26 / 6.0, v.banners.single().timeToCriticalMin!!, 0.001)
        }
    }

    @Test
    fun `two complete matching spans support their timing even with older isolated highs`() {
        repeat(10) { t -> run(1) { car(coolant = if (t == 2 || t == 6) 95.0 else 94.0) } }
        for ((c, n) in listOf(96 to 10, 98 to 10, 100 to 1, 101 to 9, 102 to 4, 103 to 6)) {
            run(n) { car(coolant = c.toDouble()) }
        }
        repeat(10) {
            val v = run(1) { car(coolant = 104.0) }
            assertTrue(v.reading(ThermalSensor.COOLANT)!!.forecastLive)
            assertEquals(55 / 60.0, v.banners.single().timeToCriticalMin!!, 0.001)
        }
    }

    @Test
    fun `disproved highs cannot split a steady baseline before a two degree rise`() {
        for (noise in 0..2) {
            setUp()
            repeat(91) { t ->
                val extra = t % 30 == 29 || (noise == 1 && t == 15) || (noise == 2 && t % 30 == 15)
                val c = 98.0 + 2 * (t / 30) + if (extra) 1.0 else 0.0
                val v = run(1) { car(coolant = c) }
                if (t == 59 || t == 60 || t == 90) {
                    assertTrue("noise $noise, second $t", v.reading(ThermalSensor.COOLANT)!!.forecastLive)
                    if (t == 60 || t == 90) {
                        assertEquals((115.0 - c) / 4.0, v.banners.single().timeToCriticalMin!!, 0.001)
                    }
                }
            }
        }
    }

    @Test
    fun `a second faster RDU poll can corroborate a jump even at two degrees`() {
        for (c in listOf(77, 78, 79, 84)) {
            val report = car(rdu = c.toDouble())
            val v = run(37) { report }
            assertTrue("RDU $c", v.banners.isEmpty())
            if (c == 84) assertEquals(60.0 / 37, v.reading(ThermalSensor.RDU)!!.rateCPerMin!!, 0.001)
        }
        val nextPoll = car(rdu = 86.0)
        val v = run(1) { nextPoll }
        assertTrue(v.reading(ThermalSensor.RDU)!!.forecastLive)
        assertEquals(120.0 / 37, v.banners.single().climbRateCPerMin, 0.001)
        assertEquals(14.0 * 37 / 120, v.banners.single().timeToCriticalMin!!, 0.001)
    }

    @Test
    fun `an on time intermediate degree must keep the measured pace`() {
        for ((c, n) in listOf(96 to 20, 97 to 20, 98 to 20, 99 to 1, 100 to 39, 101 to 20)) {
            run(n) { car(coolant = c.toDouble()) }
        }
        for (c in 102..103) {
            repeat(20) {
                val v = run(1) { car(coolant = c.toDouble()) }
                assertTrue("second $sec", v.reading(ThermalSensor.COOLANT)!!.forecastLive)
                assertEquals((115.0 - c) / 3.0, v.banners.single().timeToCriticalMin!!, 0.001)
            }
        }
    }

    @Test
    fun `alternating RDU gains cannot inherit an expired slower pace`() {
        for (prefix in listOf(emptyList(), listOf(71, 72, 73))) {
            setUp()
            for (c in prefix + listOf(76, 77, 80, 81, 84, 85, 88, 89)) {
                val report = car(rdu = c.toDouble())
                val v = run(37) { report }
                if (c == 89) {
                    assertTrue("prefix $prefix", v.reading(ThermalSensor.RDU)!!.forecastLive)
                    assertEquals(11.0 * 37 / 120, v.banners.single().timeToCriticalMin!!, 0.001)
                }
            }
        }
    }

    @Test
    fun `alternating larger reports also renew a fit with just three current polls`() {
        for (seconds in listOf(41, 48, 55)) {
            setUp()
            for (c in listOf(71, 72, 73, 76, 77, 80, 81, 84, 85, 88)) {
                val report = car(rdu = c.toDouble())
                run(seconds) { report }
            }
            val nextPoll = car(rdu = 89.0)
            val v = run(1) { nextPoll }
            val r = v.reading(ThermalSensor.RDU)!!
            assertEquals(120.0 / seconds, r.rateCPerMin!!, 0.001)
            assertEquals(11.0 * seconds <= 600, r.forecastLive)
        }
    }

    @Test
    fun `a crossing remains timed at the exact start of the window`() {
        for ((c, n) in listOf(98 to 30, 99 to 30, 100 to 30, 101 to 45, 102 to 15, 103 to 30, 104 to 30)) {
            run(n) { car(coolant = c.toDouble()) }
        }
        val v = run(1) { car(coolant = 105.0) }
        assertEquals(ThermalState.TEMPERATURE_HIGH, v.state)
        assertEquals(5.0, v.banners.single().timeToCriticalMin!!, 0.001)
    }

    @Test
    fun `a precise midpoint carries more weight than two nearly matching spans`() {
        for ((c, n) in listOf(94 to 20, 95 to 20, 96 to 20, 97 to 18, 98 to 22, 99 to 20)) {
            run(n) { car(coolant = c.toDouble()) }
        }
        repeat(20) {
            val v = run(1) { car(coolant = 100.0) }
            assertTrue(v.reading(ThermalSensor.COOLANT)!!.forecastLive)
            assertEquals(5.0, v.banners.single().timeToCriticalMin!!, 0.001)
        }
    }

    @Test
    fun `a held RDU reading cannot seed a new wall clock after rollback`() {
        for (shift in listOf(0, -29, -30, -40, 15)) {
            setUp()
            var stamp = t0
            for (elapsed in 0..111) {
                sec = (elapsed + if (elapsed >= 30) shift else 0).toLong()
                if (elapsed % 37 == 0) stamp = now
                val vs = car(rdu = 79.0 + 2 * (elapsed / 37), ages = mapOf("rduTempC" to now - stamp))
                    .copy(controlReceipts = ControlReceipts(rduReceiptNanos = arrival(elapsed / 37 * 37_000L)))
                val v = engine.evaluate(vs, street, now, elapsed * 1000L, nowNanos = arrival(elapsed * 1000L))
                val r = v.reading(ThermalSensor.RDU)!!
                if (elapsed < 111) {
                    assertFalse("shift $shift at $elapsed", r.forecastLive)
                    if (shift != 0) assertNull("shift $shift at $elapsed", r.rateCPerMin)
                    assertTrue(v.banners.isEmpty())
                } else {
                    assertTrue("third poll, shift $shift", r.forecastLive)
                    assertEquals(120.0 / 37, r.rateCPerMin!!, 0.001)
                }
            }
        }
    }

    @Test
    fun `a poll seen between samples cannot seed a new fit after a forward clock jump`() {
        val report = car(rdu = 77.0, ageMs = 0)
        engine.evaluate(report, street, now, 0L)
        val poll = car(rdu = 79.0, ageMs = -100)
        engine.evaluate(poll, street, now + 100, 100L)
        var stamp = now + 100
        for (elapsed in 1..74) {
            sec = elapsed + 5L
            if (elapsed % 37 == 0) stamp = now
            val vs = car(rdu = 79.0 + 2 * (elapsed / 37), ages = mapOf("rduTempC" to now - stamp))
            val v = engine.evaluate(vs, street, now, elapsed * 1000L)
            assertNull(v.reading(ThermalSensor.RDU)!!.rateCPerMin)
            assertTrue(v.banners.isEmpty())
        }
        val hot = car(rdu = 100.0, ageMs = 0)
        val v = engine.evaluate(hot, street, now, 75_000L)
        assertEquals(ThermalState.OVERHEATING, v.state)
        assertTrue(v.banners.single().reached)
        assertTrue(engine.evaluate(hot, street, now + 5_000, 76_000L).banners.single().reached)
    }

    @Test
    fun `a plateau at an observed crossing keeps its timing without using the previous pace`() {
        for (prefix in listOf(24, 25)) {
            setUp()
            run(prefix) { car(coolant = 98.0) }
            run(50) { car(coolant = 100.0) }
            run(50) { car(coolant = 102.0) }
            repeat(50) {
                val v = run(1) { car(coolant = 104.0) }
                assertTrue("prefix $prefix at $it", v.reading(ThermalSensor.COOLANT)!!.forecastLive)
                assertEquals(11 / 2.4, v.banners.single().timeToCriticalMin!!, 0.001)
            }
            assertEquals(ThermalState.TEMPERATURE_HIGH, run(1) { car(coolant = 106.0) }.state)
        }
    }

    @Test
    fun `a cold predecessor cannot time a warm crossing through a later dip`() {
        val race = ThermalLimits.from(UserPrefs(tempPreset = "race"))
        for ((c, n) in listOf(84 to 66, 85 to 11, 86 to 11, 87 to 22, 88 to 11)) {
            run(n, race) { car(coolant = c.toDouble()) }
        }
        val v = run(17, race) { car(coolant = 87.0) }
        assertFalse(v.reading(ThermalSensor.COOLANT)!!.forecastLive)
        assertFalse(v.reading(ThermalSensor.COOLANT)!!.forecastRecovering)
        assertTrue(v.banners.isEmpty())
    }

    @Test
    fun `a pre-rollback coolant receipt cannot count toward ten new CAN observations`() {
        val held = car(coolant = 92.0, ageMs = 0)
        repeat(5) { engine.evaluate(held, street, now + 1000L * it, 1000L * it) }
        // The held report now looks 100 ms old. Keep that offset on
        // subsequent evaluations so there is only one clock change.
        engine.evaluate(held, street, now + 100L, 5000L, nowNanos = arrival(5000L))
        for (elapsed in 1..10) {
            sec = elapsed.toLong()
            val ms = (elapsed + 5) * 1000L
            val fresh = car(coolant = 92.0 + elapsed, ageMs = 0)
            val timed = CanDecoder.stampFresh(CanDecoder.ID_COOLANT, held, fresh, now, arrival(ms - 100L))
            val v = engine.evaluate(timed, street, now + 100L, ms, nowNanos = arrival(ms))
            assertEquals("fresh sample $elapsed", elapsed == 10, v.reading(ThermalSensor.COOLANT)!!.forecastLive)
        }
    }

    @Test
    fun `a second correction after a rollback excludes the receipt at that evaluation too`() {
        val held = car(coolant = 92.0, ageMs = 0)
        repeat(5) { engine.evaluate(held, street, now + 1000L * it, 1000L * it) }
        engine.evaluate(held, street, now + 100L, 5000L, nowNanos = arrival(5000L))
        // At elapsed 1 the wall advances only 900 ms while a full
        // second has passed. Ten unambiguous reports follow this one.
        for (elapsed in 1..11) {
            sec = elapsed.toLong()
            val ms = (elapsed + 5) * 1000L
            val fresh = car(coolant = 92.0 + elapsed, ageMs = 0)
            val timed = CanDecoder.stampFresh(CanDecoder.ID_COOLANT, held, fresh, now, arrival(ms - 100L))
            val v = engine.evaluate(timed, street, now, ms, nowNanos = arrival(ms))
            assertEquals("sample $elapsed", elapsed == 11, v.reading(ThermalSensor.COOLANT)!!.forecastLive)
        }
    }

    @Test
    fun `equal alternating RDU gains keep their measured pace through the smaller step`() {
        for (seconds in 32..40) {
            setUp()
            for (c in listOf(71, 72, 73, 76, 77, 80, 81, 84, 85, 88, 89)) {
                val poll = car(rdu = c.toDouble(), ageMs = 0)
                repeat(seconds) {
                    val v = run(1) { poll }
                    val r = v.reading(ThermalSensor.RDU)!!
                    if (c >= 80) {
                        val expected = (100 - c) * seconds / 120.0
                        assertEquals("RDU $c at $seconds s", expected <= 5.0, r.forecastLive)
                        if (r.forecastLive) assertEquals(expected, v.banners.single().timeToCriticalMin!!, 0.001)
                    } else {
                        assertTrue(v.banners.isEmpty())
                    }
                }
            }
            if (seconds == 40) {
                // Third newest receipt was exactly 120 s old at the last tick.
                val held = car(rdu = 89.0, ages = mapOf("rduTempC" to 40_000))
                val expired = run(1) { held }.reading(ThermalSensor.RDU)!!
                assertFalse(expired.forecastLive)
                assertNull(expired.rateCPerMin)
            }
            assertEquals(ThermalState.TEMPERATURE_HIGH, run(1) { car(rdu = 91.0) }.state)
        }
    }

    @Test
    fun `RDU startup can confirm alternating gains without an earlier rate limit`() {
        for (climb in listOf(listOf(80, 81, 84, 85, 88), listOf(75, 76, 80, 81, 85))) {
            setUp()
            val twoPollRise = climb[2] - climb[0]
            for ((index, c) in climb.withIndex()) {
                val poll = car(rdu = c.toDouble(), ageMs = 0)
                repeat(37) {
                    val v = run(1) { poll }
                    val r = v.reading(ThermalSensor.RDU)!!
                    assertEquals("RDU $c at $it", index >= 2, r.forecastLive)
                    if (index >= 2) {
                        val expected = (100.0 - c) * 74 / (60 * twoPollRise)
                        assertEquals(expected, v.banners.single().timeToCriticalMin!!, 0.001)
                    }
                }
            }
        }
    }

    @Test
    fun `an exact five minute RDU estimate stays in range without rounding a longer one down`() {
        for (interval in 49_999L..50_001L) {
            setUp()
            for (i in 0..100) {
                sec = i.toLong()
                val index = i / 50
                val value = listOf(76.0, 81.0, 82.0)[index]
                val age = 100L + 1000L * i - index * interval
                val v = eval(car(rdu = value, ages = mapOf("rduTempC" to age)))
                if (i == 100) {
                    assertEquals("interval $interval", interval <= 50_000, v.reading(ThermalSensor.RDU)!!.forecastLive)
                    if (interval == 50_000L) assertEquals(5.0, v.banners.single().timeToCriticalMin!!, 0.0)
                }
            }
        }
    }

    @Test
    fun `custom Fahrenheit RDU limit includes exactly five minutes between millisecond neighbours`() {
        val crit = parseThermalInput("215", "F")!!
        val limits = ThermalLimits("custom", street.profile.copy(rduCritC = crit))
        for (interval in 35_999L..36_001L) {
            setUp()
            for (i in 0..72) {
                sec = i.toLong()
                val index = i / 36
                val age = 100L + 1000L * i - index * interval
                val v = eval(car(rdu = 81.0 + 2 * index, ages = mapOf("rduTempC" to age)), limits)
                val expected = i == 72 && interval <= 36_000L
                assertEquals("interval $interval at $i", expected, v.reading(ThermalSensor.RDU)!!.forecastLive)
                assertEquals(expected, v.banners.isNotEmpty())
                if (expected) {
                    assertEquals(ThermalState.HEAT_RISING, v.state)
                    assertEquals(interval / 7200.0, v.banners.single().timeToCriticalMin!!, 1e-12)
                }
            }
        }
    }

    @Test
    fun `custom coolant countdown uses full precision at a Fahrenheit limit`() {
        for (text in listOf("241.999999", "242", "242.000001")) {
            setUp()
            val limits = ThermalLimits("custom", street.profile.copy(coolCritC = parseThermalInput(text, "F")!!))
            val v = run(91, limits) { car(coolant = 95.0 + (sec - 1L) / 18L) }
            val expected = text.toDouble() <= 242.0
            assertEquals(text, expected, v.reading(ThermalSensor.COOLANT)!!.forecastLive)
            assertEquals(expected, v.banners.isNotEmpty())
            if (text == "242") {
                assertEquals(5.0, v.banners.single().timeToCriticalMin!!, 1e-12)
                assertTrue(v.row("No heat forecast", fahrenheit).value.contains("242°F"))
            }
        }
    }

    @Test
    fun `a subsecond wall clock correction retires the earlier RDU receipt while both clocks advance`() {
        for (correction in listOf(-900L, 900L, 0L)) {
            setUp()
            for (i in 0L..114L) {
                sec = i
                val elapsed = i * 1000L
                val index = elapsed / 37_800L
                val shift = if (i >= 30) correction else 0L
                val receipt = index * 37_800L + if (index > 0) correction else 0L
                val vs = car(rdu = 80.0 + 2 * index, ageMs = -shift, ages = mapOf("rduTempC" to elapsed - receipt))
                val v = engine.evaluate(vs, street, now + shift, elapsed)
                val r = v.reading(ThermalSensor.RDU)!!
                if (index < 3L) {
                    assertFalse("shift $correction at $i", r.forecastLive)
                    if (correction != 0L) assertNull(r.rateCPerMin)
                    assertTrue(v.banners.isEmpty())
                } else {
                    assertTrue(r.forecastLive)
                    assertEquals(120.0 / 37.8, r.rateCPerMin!!, 1e-10)
                }
            }
        }
    }

    @Test
    fun `a short wall clock step cannot compress two coolant intervals into an early forecast`() {
        for (correction in listOf(-900L, 900L, 0L)) {
            setUp()
            run(64) { car(coolant = 92.0 + (sec - 1L) / 16L, ageMs = 0) }
            sec++
            val v = engine.evaluate(car(coolant = 96.0, ageMs = -correction), street, now + correction, sec * 1000)
            assertFalse(v.reading(ThermalSensor.COOLANT)!!.forecastLive)
            assertTrue(v.banners.isEmpty())
            if (correction != 0L) assertNull(v.reading(ThermalSensor.COOLANT)!!.rateCPerMin)
            val hot = engine.evaluate(car(coolant = 115.0), street, now, sec * 1000 + 1_000)
            assertTrue(hot.banners.single().reached)
            assertEquals(ThermalState.OVERHEATING, hot.state)
        }
    }

    @Test
    fun `clock sampling jitter preserves a climb but accumulating corrections require fresh evidence`() {
        for (drifting in listOf(false, true)) {
            setUp()
            for (i in 0L..111L) {
                sec = i
                val shift = if (drifting) -4L * minOf(i, 20) else i % 4
                val poll = (i / 37) * 37
                val receiptShift = if (drifting) -4L * minOf(poll, 20) else poll % 4
                val age = (i - poll) * 1_000 - receiptShift
                val vs = car(rdu = 80.0 + 2 * (i / 37), ageMs = -shift, ages = mapOf("rduTempC" to age))
                val v = engine.evaluate(vs, street, now + shift, i * 1000)
                val expected = i >= if (drifting) 111 else 74
                assertEquals("drift $drifting at $i", expected, v.reading(ThermalSensor.RDU)!!.forecastLive)
            }
        }
    }

    @Test
    fun `a dip just before an isolated high cannot interrupt an established two degree pace`() {
        for (dip in 0..2) for (duration in 0..2) {
            setUp()
            for (t in 0..225) {
                val c = when {
                    t == 161 -> 102 - dip
                    t in 162 until 162 + duration -> 103
                    else -> 96 + 2 * (t / 45)
                }
                val v = run(1) { car(coolant = c.toDouble()) }
                val r = v.reading(ThermalSensor.COOLANT)!!
                val msg = "dip $dip, duration $duration, second $t"
                when {
                    t == 225 -> assertEquals(msg, ThermalState.TEMPERATURE_HIGH, v.state)
                    t in 163..179 && dip < 2 && duration < 2 -> {
                        assertTrue(msg, r.forecastLive)
                        assertFalse(msg, r.forecastRecovering)
                        assertEquals(msg, 4.875, v.banners.single().timeToCriticalMin!!, 1e-10)
                    }
                    t == 180 && dip < 2 && duration < 2 -> assertTrue(msg, r.forecastLive)
                    t == 179 -> assertEquals(msg, ThermalState.TEMPS_READY, v.state)
                }
            }
        }
    }

    @Test
    fun `a dip just before an isolated high cannot retain its faster pace on return`() {
        for (dip in 0..1) {
            setUp()
            for (t in 0..94) {
                val c = when (t) {
                    90 -> 98 - dip
                    91 -> 99
                    else -> 94 + t / 20
                }
                val v = run(1) { car(coolant = c.toDouble()) }
                val r = v.reading(ThermalSensor.COOLANT)!!
                val msg = "dip $dip, second $t"
                if (t == 91) assertTrue(msg, r.forecastLive)
                if (t >= 92) {
                    assertFalse(msg, r.forecastLive)
                    assertTrue(msg, r.forecastRecovering)
                    assertEquals(msg, 3.0, r.rateCPerMin!!, 1e-10)
                }
            }
        }
    }

    @Test
    fun `a one degree excursion cannot erase the established crossing pace on return`() {
        for (extra in listOf(false, true)) {
            setUp()
            for (t in 0..180) {
                val atHigh = extra && t == 162
                val c = 96 + 2 * (t / 45) + if (atHigh) 1 else 0
                val v = run(1) { car(coolant = c.toDouble()) }
                if (t in 135..180) {
                    val r = v.reading(ThermalSensor.COOLANT)!!
                    assertTrue("extra $extra at $t", r.forecastLive)
                    assertFalse(r.forecastRecovering)
                    if (!atHigh) {
                        assertEquals(120.0 / 45, r.rateCPerMin!!, 1e-10)
                        assertEquals((115 - c) * 45 / 120.0, v.banners.single().timeToCriticalMin!!, 1e-10)
                    }
                }
            }
        }
    }

    @Test
    fun `an RDU poll first visible on a wall clock correction cannot seed the next series`() {
        for (shift in listOf(-900L, 900L)) {
            setUp()
            eval(car(rdu = -99.0, ageMs = 0))
            for (i in 1L..114L) {
                sec = i
                val elapsed = i * 1_000
                val index = (elapsed - 50L) / 37_800
                val stamp = 50L + index * 37_800 + if (index > 0) shift else 0L
                val vs = car(rdu = 80.0 + 2 * index, ageMs = -shift, ages = mapOf("rduTempC" to elapsed - stamp))
                val v = engine.evaluate(vs, street, now + shift, elapsed)
                val r = v.reading(ThermalSensor.RDU)!!
                if (i < 114) {
                    assertFalse("shift $shift at $i", r.forecastLive)
                    assertNull(r.rateCPerMin)
                    assertTrue(v.banners.isEmpty())
                } else {
                    assertTrue(r.forecastLive)
                    assertEquals(120.0 / 37.8, r.rateCPerMin!!, 1e-10)
                }
            }
        }
    }

    @Test
    fun `a coolant receipt first seen during a correction cannot supply one of ten samples`() {
        for (shift in listOf(-900L, 900L)) {
            setUp()
            eval(car(coolant = 91.0, ageMs = 0))
            sec++
            val ambiguous = car(coolant = 92.0, ageMs = -shift, ages = mapOf("coolantTempC" to 950L))
            engine.evaluate(ambiguous, street, now + shift, 1_000)
            for (i in 1..10) {
                sec++
                val vs = car(coolant = 92.0 + i, ageMs = -shift)
                val v = engine.evaluate(vs, street, now + shift, sec * 1_000)
                assertEquals("shift $shift, sample $i", i == 10, v.reading(ThermalSensor.COOLANT)!!.forecastLive)
            }
            val hot = car(rdu = 100.0, ageMs = 0)
            val v = engine.evaluate(hot, street, now, (sec + 1) * 1_000)
            assertTrue(v.banners.single { it.sensorLabel == "RDU" }.reached)
            assertEquals(ThermalState.OVERHEATING, v.state)
        }
    }

    @Test
    fun `an RDU reply queued until after a clock correction cannot shorten the climb`() {
        for (shift in listOf(-900L, 900L)) {
            for (arrival in listOf(900L, 950L)) {
                setUp()
                for (i in 0L..115L) {
                    sec = i
                    val elapsed = i * 1_000
                    val offset = if (i == 0L) 0L else shift
                    // No RDU reading is visible at the evaluation that detects the correction.
                    val vs = if (i < 2) car(rdu = -99.0, ageMs = -offset) else {
                        val index = (elapsed - arrival) / 37_800
                        val stamp = arrival + index * 37_800 + if (index > 0) shift else 0L
                        car(rdu = 80.0 + 2 * index, ageMs = -shift, ages = mapOf("rduTempC" to elapsed - stamp))
                    }
                    val v = engine.evaluate(vs, street, now + offset, elapsed)
                    val r = v.reading(ThermalSensor.RDU)!!
                    if (i < 115) {
                        assertFalse("shift $shift at $i, ETA ${r.forecast?.minutesToCrit}", r.forecastLive)
                        assertNull(r.rateCPerMin)
                        assertTrue(v.banners.isEmpty())
                    } else {
                        assertTrue(r.forecastLive)
                        assertEquals(120.0 / 37.8, r.rateCPerMin!!, 1e-10)
                    }
                }
            }
        }
    }

    @Test
    fun `a queued coolant report first delivered after a clock correction cannot supply a sample`() {
        for (shift in listOf(-900L, 900L)) {
            setUp()
            eval(car(coolant = -99.0, ageMs = 0))
            sec++
            engine.evaluate(car(coolant = -99.0, ageMs = -shift), street, now + shift, 1_000)
            sec++
            val queued = car(coolant = 92.0, ageMs = -shift, ages = mapOf("coolantTempC" to 1_050L))
            engine.evaluate(queued, street, now + shift, 2_000)
            for (i in 1..10) {
                sec++
                val vs = car(coolant = 92.0 + i, ageMs = -shift)
                val v = engine.evaluate(vs, street, now + shift, sec * 1_000)
                assertEquals("shift $shift, sample $i", i == 10, v.reading(ThermalSensor.COOLANT)!!.forecastLive)
            }
        }
    }

    @Test
    fun `three new RDU arrivals after a rollback count even if the first repeats the queued wall stamp`() {
        fun reply(c: Int, ms: Long, wall: Long): VehicleState {
            val snapshot = car(rdu = -99.0).copy(controlReceipts = ControlReceipts(obdNanos = arrival(ms)))
            val bytes = byteArrayOf(4, 0x62, 0x1E, 0x8A.toByte(), (c + 40).toByte())
            lateinit var result: VehicleState
            ObdResponseParser.parseAwdResponseAt(bytes, snapshot, t0 + wall) { result = it }
            return result
        }
        val queued = reply(80, 900, 900)
        var live = car(rdu = -99.0, ageMs = 0)
        for (i in 0L..78L) {
            val ms = i * 1_000
            val wall = t0 + ms - if (i == 0L) 0L else 900L
            live = when (i) {
                2L -> ObdMerge.merge(live, queued)
                3L -> ObdMerge.merge(live, reply(82, 1_800, 900))
                40L -> ObdMerge.merge(live, reply(84, 39_600, 38_700))
                78L -> ObdMerge.merge(live, reply(86, 77_400, 76_500))
                else -> live
            }
            val v = engine.evaluate(live, street, wall, ms, nowNanos = arrival(ms))
            val r = v.reading(ThermalSensor.RDU)!!
            assertEquals("elapsed $i", i == 78L, r.forecastLive)
            if (i == 78L) assertEquals(120.0 / 37.8, r.rateCPerMin!!, 1e-10) else assertNull(r.rateCPerMin)
        }
    }

    @Test
    fun `transport time fences delayed oil PTU and coolant at the correction boundary`() {
        for (old in listOf(950L, 1_000L, 1_001L)) {
            setUp()
            var live = car(ageMs = 0)
            for (i in 0L..12L) {
                val ms = i * 1_000
                val wall = t0 + ms - if (i == 0L) 0L else 900L
                if (i >= 2) {
                    val received = if (i == 2L) old else ms - 500L
                    val stamp = t0 + received - if (received > 1_000L) 900L else 0L
                    val level = (i - 2).toInt()
                    val temps = ByteArray(8).apply { this[1] = (110 + level).toByte(); this[7] = (155 + level).toByte() }
                    val coolant = ByteArray(8).apply { this[5] = (150 + level).toByte() }
                    for ((id, bytes) in listOf(CanDecoder.ID_ENGINE_TEMPS to temps, CanDecoder.ID_COOLANT to coolant)) {
                        val decoded = CanDecoder.decode(id, bytes, live)!!
                        live = CanDecoder.stampFresh(id, live, decoded, stamp, arrival(received))
                    }
                }
                val v = engine.evaluate(live, street, wall, ms, nowNanos = arrival(ms))
                for (sensor in listOf(ThermalSensor.OIL, ThermalSensor.PTU, ThermalSensor.COOLANT)) {
                    val expected = i >= if (old > 1_000L) 11 else 12
                    assertEquals("$sensor arrival $old, tick $i", expected, v.reading(sensor)!!.forecastLive)
                }
            }
        }
    }

    @Test
    fun `queued measurements still report heat even when their time excludes a forecast`() {
        eval(car(ageMs = 0))
        engine.evaluate(car(ageMs = 0), street, t0 + 100L, 1_000L, nowNanos = arrival(1_000L))
        val hot = car(coolant = 115.0, rdu = 100.0, ageMs = -950L)
            .copy(controlReceipts = ControlReceipts(rduReceiptNanos = arrival(950L)))
        val v = engine.evaluate(hot, street, t0 + 1_100L, 2_000L, nowNanos = arrival(2_000L))
        assertEquals(ThermalState.OVERHEATING, v.state)
        assertEquals(setOf("COOLANT", "RDU"), v.banners.filter { it.reached }.map { it.sensorLabel }.toSet())
        assertTrue(v.sensors.all { it.rateCPerMin == null })
    }

    @Test
    fun `one low degree cannot cap a supported crossing after the earlier interval expires`() {
        for (dip in listOf(false, true)) {
            setUp()
            for (t in 0..216) {
                val low = dip && t == 175
                val c = 98 + 2 * (t / 54) - if (low) 1 else 0
                val v = run(1) { car(coolant = c.toDouble()) }
                val r = v.reading(ThermalSensor.COOLANT)!!
                if (t in 162..215 && !low) {
                    assertTrue("dip $dip, second $t, rate ${r.rateCPerMin}", r.forecastLive)
                    assertEquals(120.0 / 54, r.rateCPerMin!!, 1e-10)
                    assertEquals(4.95, v.banners.single().timeToCriticalMin!!, 1e-10)
                }
                if (low) assertTrue(r.forecastRecovering)
                if (t == 216) assertEquals(ThermalState.TEMPERATURE_HIGH, v.state)
            }
        }
    }

    @Test
    fun `a measured warning cannot say steady while showing a supported slow countdown`() {
        val level = run(100) { car(coolant = 111.0) }
        assertTrue("steady" in level.reason(celsius))
        assertTrue(level.banners.isEmpty())
        run(20) { car(coolant = 112.0) }
        repeat(31) {
            val v = run(1) { car(coolant = 113.0) }
            assertEquals(ThermalState.TEMPERATURE_HIGH, v.state)
            assertEquals(4.433033033033, v.banners.single().timeToCriticalMin!!, 1e-9)
            assertEquals(ThermalPredictor.ClimbTrend.RISING, v.reading(ThermalSensor.COOLANT)!!.trend)
            assertTrue(v.reason(celsius), "rising" in v.reason(celsius))
            assertFalse("steady" in v.reason(fahrenheit))
        }
        val critical = run(1) { car(coolant = 115.0) }
        assertTrue(critical.banners.single().reached)
        assertEquals(ThermalState.OVERHEATING, critical.state)
    }

    @Test
    fun `a dip just before the next two degree advance preserves the measured pace`() {
        for (dip in listOf(-1, 179, 224)) {
            setUp()
            for (t in 0..270) {
                val c = 94 + 2 * (t / 45) - if (t == dip) 1 else 0
                val v = run(1) { car(coolant = c.toDouble()) }
                val r = v.reading(ThermalSensor.COOLANT)!!
                if (t in 180..269 && t != dip) {
                    assertTrue("dip $dip at $t, rate ${r.rateCPerMin}", r.forecastLive)
                    assertEquals(120.0 / 45, r.rateCPerMin!!, 1e-10)
                    assertEquals((115 - c) * 45 / 120.0, v.banners.single().timeToCriticalMin!!, 1e-10)
                }
                if (t == 270) assertEquals(ThermalState.TEMPERATURE_HIGH, v.state)
            }
        }
    }

    @Test
    fun `an early dip cannot suppress the entire warning on a sustained climb`() {
        for (dipSeconds in listOf(0, 1, 3)) {
            setUp()
            for (t in 0..450) {
                val c = 86 + 2 * (t / 45) - if (t in 135 - dipSeconds until 135) 1 else 0
                val v = run(1) { car(coolant = c.toDouble()) }
                val r = v.reading(ThermalSensor.COOLANT)!!
                val message = "dip $dipSeconds at $t, rate ${r.rateCPerMin}"
                when {
                    t < 360 -> assertFalse(message, r.forecastLive)
                    t < 450 -> {
                        assertEquals(message, ThermalState.HEAT_RISING, v.state)
                        assertTrue(message, r.forecastLive)
                        assertEquals(120.0 / 45, r.rateCPerMin!!, 1e-10)
                        assertEquals((115 - c) * 45 / 120.0, v.banners.single().timeToCriticalMin!!, 1e-10)
                    }
                    else -> assertEquals(message, ThermalState.TEMPERATURE_HIGH, v.state)
                }
            }
        }
    }

    @Test
    fun `corrected crossing intervals limit the next jump without speeding up a repeated report`() {
        for (extra in listOf(false, true)) {
            setUp()
            var atCorrection = 0.0
            for (t in 0..210) {
                val c = when {
                    t < 45 -> 110
                    t < 90 -> 112
                    extra && t == 135 -> 117
                    t < 136 -> 114
                    t < 180 -> 116
                    t < 210 -> 119
                    else -> 120
                }
                val v = run(1) { car(oil = c.toDouble()) }
                val r = v.reading(ThermalSensor.OIL)!!
                val message = "extra $extra at $t, rate ${r.rateCPerMin}"
                if (t == 136) atCorrection = r.rateCPerMin!!
                if (t in 137..179) assertTrue(message, r.rateCPerMin!! <= atCorrection)
                when {
                    t < 180 -> assertFalse(message, r.forecastLive)
                    t < 210 -> {
                        // The two corrected spans lasted 45 and 46 seconds.
                        assertEquals(message, ThermalState.HEAT_RISING, v.state)
                        assertTrue(message, r.forecastLive)
                        assertEquals(240.0 / 91, r.rateCPerMin!!, 1e-10)
                        assertEquals(11 * 91 / 240.0, v.banners.single().timeToCriticalMin!!, 1e-10)
                    }
                    else -> assertEquals(message, ThermalState.TEMPERATURE_HIGH, v.state)
                }
            }
        }
    }


    @Test
    fun `two matching intervals after a jump can set the pace without using the jump itself`() {
        for (second in listOf(15, 16, 18, 20, 21)) {
            setUp()
            // The initial 4°C advance cannot speed up the previous fit. Nor can the next rise alone.
            for (c in listOf(86, 88, 90)) run(45) { car(coolant = c.toDouble()) }
            val jump = run(18) { car(coolant = 94.0) }
            val rate = jump.reading(ThermalSensor.COOLANT)!!.rateCPerMin!!
            assertTrue("jump rate $rate", rate in 2.06..2.07)
            val one = run(second) { car(coolant = 96.0) }
            assertEquals(rate, one.reading(ThermalSensor.COOLANT)!!.rateCPerMin!!, 1e-10)
            val two = run(1) { car(coolant = 98.0) }
            // At 1 Hz two seconds is still within the observation tolerance. Three is outside it.
            val expected = if (second in 16..20) 240.0 / (18 + second) else rate
            assertEquals("second $second", expected, two.reading(ThermalSensor.COOLANT)!!.rateCPerMin!!, 1e-10)
        }
    }

    @Test
    fun `a jump cap preserves both observations of timing tolerance for the next pair`() {
        for (span in 18..23) {
            setUp()
            for (c in 94..96) run(10) { car(coolant = c.toDouble()) }
            run(20) { car(coolant = 99.0) }
            val before = run(span) { car(coolant = 101.0) }
            val supported = span <= 22
            assertEquals("second interval $span", supported, before.reading(ThermalSensor.COOLANT)!!.forecastLive)
            repeat(20) { i ->
                val v = run(1) { car(coolant = 103.0) }
                val r = v.reading(ThermalSensor.COOLANT)!!
                val msg = "second interval $span, second $i at 103 C"
                assertEquals(msg, supported, r.forecastLive)
                if (supported) {
                    assertEquals(msg, 240.0 / (20 + span), r.rateCPerMin!!, 1e-10)
                    assertEquals(msg, (20 + span) / 20.0, v.banners.single().timeToCriticalMin!!, 1e-10)
                } else {
                    assertTrue(msg, v.banners.isEmpty())
                }
            }
            assertEquals(ThermalState.TEMPERATURE_HIGH, run(1) { car(coolant = 105.0) }.state)
        }
    }

    @Test
    fun `an expired jump cannot still cap an uneven climb on the next fresh high`() {
        val control = ThermalReadinessEngine()
        val changes = listOf(0, 45, 90, 135, 176, 225, 266, 315, 356, 405, 446)
        var oldCap = 0.0
        for (t in 0..446) {
            val c = 86.0 + 2 * changes.indexOfLast { it <= t }
            val observed = run(1) { car(coolant = if (t == 134) c - 1 else c) }
            val ref = control.evaluate(car(coolant = c), street, now, sec * 1000L)
            val rate = observed.reading(ThermalSensor.COOLANT)!!.rateCPerMin
            // The two intervening intervals differ by eight seconds. They cannot establish
            // a matched pair. Waiting at 96°C must not unlock a faster rate on its own.
            if (t == 225) oldCap = rate!!
            if (t in 226..265) assertEquals("second $t", oldCap, rate!!, 1e-10)
            if (t >= 266) {
                val expected = ref.reading(ThermalSensor.COOLANT)!!
                assertEquals("second $t", expected.rateCPerMin, rate)
                assertEquals("second $t", ref.state, observed.state)
                assertEquals("second $t", ref.banners, observed.banners)
            }
            if (t == 405) assertEquals(ThermalState.HEAT_RISING, observed.state)
            if (t == 446) assertEquals(ThermalState.TEMPERATURE_HIGH, observed.state)
        }
    }

    @Test
    fun `two degree spans compare against the unrounded mean observation interval`() {
        for (late in 30..32) {
            setUp()
            for (i in 0L..116) {
                sec = i
                val offset = (if (i >= 62) 30L else 0L) + if (i == 116L) late else 0
                val c = when {
                    i < 10 -> 98.0
                    i < 62 -> 100.0
                    i < 116 -> 102.0
                    else -> 104.0
                }
                val v = engine.evaluate(car(coolant = c, ageMs = -offset), street, now + offset, i * 1000 + offset)
                if (i == 116L) {
                    // Two observation intervals span just over 2001 ms. A 2002 ms difference is outside.
                    val r = v.reading(ThermalSensor.COOLANT)!!
                    assertEquals("late $late, rate ${r.rateCPerMin}", late <= 31, r.forecastLive)
                    if (late <= 31) {
                        val pace = 240_000.0 / (106_030 + late)
                        assertEquals(pace, r.rateCPerMin!!, 1e-10)
                        assertEquals(11.0 / pace, v.banners.single().timeToCriticalMin!!, 1e-10)
                    }
                }
            }
        }
    }

    @Test
    fun `midpoint comparison also keeps the fractional sampling interval`() {
        for (i in 0L..86) {
            sec = i
            val offset = when {
                i < 60 -> 0L
                i < 86 -> 41L
                else -> 62L
            }
            val c = when {
                i < 10 -> 100.0
                i < 34 -> 101.0
                i < 60 -> 102.0
                i < 86 -> 103.0
                else -> 104.0
            }
            val v = engine.evaluate(car(coolant = c, ageMs = -offset), street, now + offset, i * 1000 + offset)
            if (i == 86L) {
                // 2 * 26021 - 50041 = 2001 ms. The two full spans differ by 2021 ms.
                assertEquals(120_000.0 / 50_041, v.reading(ThermalSensor.COOLANT)!!.rateCPerMin!!, 1e-10)
            }
        }
    }

    @Test
    fun `a single early degree during a slow sustained rise does not erase the warning`() {
        repeat(75) { t ->
            val v = run(1) { car(coolant = if (t == 31) 103.0 else 100.0 + t / 15) }
            if (t >= 30) assertTrue("second $t", v.reading(ThermalSensor.COOLANT)!!.forecastLive)
        }
    }

    @Test
    fun `a two degree advance during a sustained climb does not erase its earlier crossings`() {
        run(120) { car(coolant = 90.0) }
        val v = run(13) {
            val elapsed = sec - 121
            car(coolant = 90.0 + elapsed / 2 + if (elapsed == 4L) 1.0 else 0.0)
        }
        assertTrue(v.reading(ThermalSensor.COOLANT)!!.forecastLive)
        assertTrue(v.banners.single().timeToCriticalMin!! < 1.0)
    }

    @Test
    fun `two subsequent readings can disprove an early degree without blocking a genuine return`() {
        repeat(60) { t ->
            val v = run(1) { car(coolant = if (t == 16) 102.0 else 100.0 + t / 15) }
            if (t in 19..29) assertTrue("second $t", v.banners.isEmpty())
            if (t >= 30) assertTrue("second $t", v.reading(ThermalSensor.COOLANT)!!.forecastLive)
        }
    }

    @Test
    fun `sensor silence ending just before the next tick still retires the previous fit`() {
        val last = run(9) { car(coolant = 97.0) }.reading(ThermalSensor.COOLANT)!!
        assertTrue(last.fresh)
        val held = car(coolant = 97.0)
        run(9) { held }
        val back = run(1) { car(coolant = 101.0, ageMs = 400) }
        assertNull(back.reading(ThermalSensor.COOLANT)!!.trend)
        assertTrue(back.banners.isEmpty())
    }

    @Test
    fun `sensor timing rather than callback pace determines the slope`() {
        val v = run(10) {
            val c = when (sec) { 1L -> 95.0; 10L -> 97.0; else -> 96.0 }
            car(coolant = c, ageMs = if (sec <= 5) 5500 else 500)
        }
        assertEquals(3.111, v.reading(ThermalSensor.COOLANT)!!.rateCPerMin!!, 0.001)
        assertTrue(v.banners.isEmpty())
    }

    @Test
    fun `real receipts inside the CAN stamp throttle still support oil PTU and coolant trends`() {
        var held = car(oil = 90.0, coolant = 90.0, ptu = 55.0)
        val v = run(10) {
            val at = now - 100 - sec * 5
            val c = 90.0 + sec / 2
            held = frame(0x0F8, held.copy(ptuTempC = c - 35), c, at)
            held = frame(0x2F0, held, c, at)
            held
        }
        for (s in listOf(ThermalSensor.OIL, ThermalSensor.COOLANT, ThermalSensor.PTU)) {
            val r = v.reading(s)!!
            assertTrue(s.name, r.forecastLive)
            assertEquals(30.151, r.rateCPerMin!!, 1.0)
        }
    }

    @Test
    fun `a stopped clock cannot count a changed value twice but hot readings still warn`() {
        run(9) { car(coolant = 97.0) }
        val stopped = engine.evaluate(car(coolant = 101.0), street, now, 10_000L)
        assertNull(stopped.reading(ThermalSensor.COOLANT)!!.forecast)
        assertTrue(stopped.banners.isEmpty())
        val hot = engine.evaluate(car(coolant = 119.0), street, now, 11_000L)
        assertTrue(hot.banners.single().reached)
        assertEquals(ThermalState.OVERHEATING, hot.state)
    }

    @Test
    fun `cooling during a warning hold cannot display a rising banner for the same sensor`() {
        run(12) { car(oil = 116.0 + (sec - 1) / 3) }
        run(1) { car(oil = 120.0) }
        val v = run(1) { car(oil = 119.0) }
        assertTrue(v.reading(ThermalSensor.OIL)!!.heatRecovering)
        assertTrue(v.reason(celsius).contains("confirming recovery"))
        assertFalse(v.reason(celsius).contains("cooling"))
        assertFalse(v.shortReason(celsius).contains("cooling"))
        assertTrue(v.banners.isEmpty())
        assertFalse(v.reading(ThermalSensor.OIL)!!.forecastLive)
    }

    @Test
    fun `a warm-up slope cannot predict critical at the first operating reading`() {
        // Independent of how steeply it warmed before reaching 85 °C.
        run(120) { car(coolant = 65.0 + (sec - 1) / 6) }
        repeat(15) {
            val v = run(1) { car(coolant = 85.0) }
            assertNull(v.reading(ThermalSensor.COOLANT)!!.forecast)
            assertTrue(v.banners.isEmpty())
        }
        val v = run(20) { car(coolant = 85.0 + (sec - 135) / 5) }
        assertTrue(v.reading(ThermalSensor.COOLANT)!!.forecastLive)
    }

    @Test
    fun `one whole-degree PTU step after a restart is insufficient for a countdown`() {
        run(6) { car(ptu = 81.0) }
        val oneStep = run(4) { car(ptu = 82.0) }
        assertNull(oneStep.reading(ThermalSensor.PTU)!!.forecast)
        assertTrue(oneStep.banners.isEmpty())
        assertTrue(run(5) { car(ptu = 83.0) }.reading(ThermalSensor.PTU)!!.forecastLive)
    }

    @Test
    fun `a flat shelf ends an active forecast with its usual ten second confirmation`() {
        val rising = run(78) { car(coolant = 90.0 + sec / 6) }
        assertTrue(rising.reading(ThermalSensor.COOLANT)!!.forecastLive)
        var start: Long? = null
        repeat(90) {
            val v = run(1) { car(coolant = 103.0) }
            val reading = v.reading(ThermalSensor.COOLANT)!!
            if (!reading.forecastLive && start == null) start = sec
            start?.let { since ->
                assertFalse(reading.forecastLive)
                assertTrue(v.banners.isEmpty())
                assertNotEquals(ThermalPredictor.ClimbTrend.RISING, reading.trend)
                assertEquals(sec - since < 10, reading.forecastRecovering)
                assertEquals(sec - since < 10, v.state == ThermalState.HEAT_RISING)
            }
        }
        assertTrue("Long fit must stop extrapolating a plateau", (start ?: Long.MAX_VALUE) <= 98)
    }

    @Test
    fun `current critical on the first report and during recovery never borrows an old countdown`() {
        val hot = eval(car(oil = 130.0))
        assertEquals(ThermalState.OVERHEATING, hot.state)
        assertTrue(hot.banners.single().reached)
        run(12) { car(oil = 129.0) }
        val hotAgain = eval(car(oil = 132.0))
        assertTrue(hotAgain.banners.single().reached)
        val held = run(1) { car(oil = 129.0) }
        assertEquals(ThermalState.OVERHEATING, held.state)
        assertTrue(held.banners.isEmpty())
    }

    @Test
    fun `reading one held report repeatedly cannot invent a trend`() {
        val held = car(oil = 93.0)
        run(16) { held }
        val v = run(1) { car(oil = 113.0) }
        assertNull(v.reading(ThermalSensor.OIL)!!.trend)
        assertTrue(v.banners.isEmpty())
    }

    @Test
    fun `a held polled reading is one sample but three actual AWD polls can show a climb`() {
        var state = car(rdu = 56.0)
        val first = run(37) { state }
        assertNull(first.reading(ThermalSensor.RDU)!!.trend)
        state = car(rdu = 64.0)
        val next = run(37) { state }
        assertNull(next.reading(ThermalSensor.RDU)!!.trend)
        state = car(rdu = 72.0)
        val third = run(1) { state }
        val rdu = third.reading(ThermalSensor.RDU)!!
        assertTrue(rdu.forecastLive)
        assertEquals(8 * 60.0 / 37, rdu.rateCPerMin!!, 0.001)
    }

    @Test
    fun `a stale or invalid source restarts its own forecast without clearing other sensors`() {
        run(24) { car(coolant = 90.0 + sec / 4, oil = 87.0 + sec / 4) }
        val stale = run(1) { car(coolant = 96.0, oil = 93.0, ages = mapOf("coolantTempC" to 60_001)) }
        assertFalse(stale.reading(ThermalSensor.COOLANT)!!.fresh)
        val resumed = run(1) { car(coolant = 103.0, oil = 93.0) }
        assertNull(resumed.reading(ThermalSensor.COOLANT)!!.trend)
        assertTrue(resumed.reading(ThermalSensor.OIL)!!.forecastLive)
        assertEquals(listOf("OIL"), resumed.banners.map { it.sensorLabel })
        run(1) { car(oil = -99.0, ages = mapOf("oilTempC" to 0)) }
        val oil = run(1) { car(oil = 111.0) }.reading(ThermalSensor.OIL)!!
        assertNull(oil.trend)
        assertNull(oil.forecast)
    }

    @Test
    fun `a gap in evaluations restarts the fit and preserves a live heat warning`() {
        run(28) { car(oil = 90.0 + sec / 2) }
        sec += 25
        val back = eval(car(oil = 112.0, coolant = 118.0))
        assertEquals(ThermalState.OVERHEATING, back.state)
        assertTrue(back.banners.single().reached)
        assertNull(back.reading(ThermalSensor.OIL)!!.trend)
        assertFalse(back.reading(ThermalSensor.OIL)!!.forecastLive)
    }

    @Test
    fun `slow whole degree climbs remain forecastable and renewed heat gets a new trend`() {
        // At the second step, 102°C projects just outside five minutes. Waiting
        // at 102 cannot start a countdown. The next step to 103 supports one.
        repeat(60) {
            val v = run(1) { car(coolant = 100.0 + (sec - 1) / 20) }
            assertTrue("second $sec", v.banners.isEmpty())
        }
        repeat(20) {
            val v = run(1) { car(coolant = 100.0 + (sec - 1) / 20) }
            assertTrue("second $sec", v.reading(ThermalSensor.COOLANT)!!.forecastLive)
        }
        val cooling = run(14) { car(coolant = 95.0) }
        assertTrue(cooling.banners.isEmpty())
        val climbing = run(16) { car(coolant = 95.0 + (sec - 94) / 3) }
        assertTrue(climbing.reading(ThermalSensor.COOLANT)!!.forecastLive)
    }

    @Test
    fun `oscillating across one degree on a flat shelf cannot sustain a prediction`() {
        assertTrue(run(60) { car(coolant = 90.0 + sec / 5) }.reading(ThermalSensor.COOLANT)!!.forecastLive)
        run(25) { car(coolant = 102.0 + sec % 2) }
        repeat(60) {
            val v = run(1) { car(coolant = 102.0 + sec % 2) }
            assertNull(v.reading(ThermalSensor.COOLANT)!!.forecast)
            assertTrue(v.banners.isEmpty())
        }
    }

    @Test
    fun `small fluctuations during a sustained climb do not continually restart the predictor`() {
        repeat(58) {
            val v = run(1) { car(coolant = 90.0 + sec / 5 + if (sec % 7 == 1L) 1.0 else 0.0) }
            if (sec > 22) assertTrue("second $sec", v.reading(ThermalSensor.COOLANT)!!.forecastLive)
        }
    }

    @Test
    fun `ageing a held AWD reply cannot start a countdown without another reading`() {
        for (temp in listOf(92.0, 92.0, 93.0, 94.0)) {
            val report = car(rdu = temp)
            repeat(37) {
                val v = run(1) { report }
                assertEquals(ThermalState.TEMPERATURE_HIGH, v.state)
                assertTrue("second $sec", v.banners.isEmpty())
            }
        }
        assertEquals("RDU", run(1) { car(rdu = 95.0) }.banners.single().sensorLabel)
    }

    @Test
    fun `a missed AWD poll cannot extend the fit beyond two minutes or erase measured heat`() {
        for (temp in listOf(65.0, 73.0)) {
            val report = car(rdu = temp)
            run(37) { report }
        }
        val last = car(rdu = 81.0)
        assertTrue(run(1) { last }.reading(ThermalSensor.RDU)!!.forecastLive)
        // At t=121 the first of three reports has left the window. Last report is 47 s old.
        val few = run(46) { last }.reading(ThermalSensor.RDU)!!
        assertTrue(few.fresh)
        assertFalse(few.forecastLive)
        assertNull(few.trend)
        val hot = car(rdu = 96.0)
        val held = run(75) { hot }
        assertEquals(ThermalState.TEMPERATURE_HIGH, held.state)
        assertEquals(HeatLevel.WARN, held.reading(ThermalSensor.RDU)!!.heat)
    }

    @Test
    fun `a ten second CAN silence ends predictive evidence without holding back a measured warning`() {
        val active = run(26) { car(coolant = 90.0 + sec / 3) }
        assertTrue(active.reading(ThermalSensor.COOLANT)!!.forecastLive)
        val last = car(coolant = 98.0)
        val quiet = run(10) { last }
        assertTrue(quiet.reading(ThermalSensor.COOLANT)!!.fresh)
        assertNull(quiet.reading(ThermalSensor.COOLANT)!!.trend)
        assertTrue(quiet.banners.isEmpty())
        val back = run(9) { car(coolant = 101.0) }
        assertNull(back.reading(ThermalSensor.COOLANT)!!.trend)
        val hot = car(coolant = 119.0)
        assertEquals(ThermalState.OVERHEATING, run(33) { hot }.state)
    }

    @Test
    fun `a reversing source clock cancels its own old slope before it can reappear`() {
        run(20) { car(oil = 86.0 + sec / 2, coolant = 87.0 + sec / 2) }
        val earlier = run(1) { car(oil = 100.0, coolant = 97.0, ages = mapOf("oilTempC" to 3_000)) }
        assertNull(earlier.reading(ThermalSensor.OIL)!!.trend)
        assertFalse(earlier.reading(ThermalSensor.OIL)!!.forecastLive)
        assertTrue(earlier.reading(ThermalSensor.COOLANT)!!.forecastLive)
        val backwards = engine.evaluate(car(oil = 99.0), street, now - 200, (sec + 1) * 1000L)
        assertNull(backwards.reading(ThermalSensor.COOLANT)!!.trend)
        assertFalse(backwards.reading(ThermalSensor.COOLANT)!!.forecastLive)
    }

    @Test
    fun `a fresh critical value between samples takes priority and a newer cooler report drops the reached banner`() {
        run(10) { car(oil = 101.0 + sec) }
        val hot = eval(car(oil = 137.0, ageMs = 0))
        assertEquals(137.0, hot.banners.single().currentC, 0.0)
        assertTrue(hot.banners.single().reached)
        val cooler = eval(car(oil = 121.0, ageMs = 0))
        assertTrue(cooler.banners.isEmpty())
        assertTrue(cooler.reading(ThermalSensor.OIL)!!.heatRecovering)
    }

    @Test
    fun `all live summaries round a near two minute estimate to two minutes`() {
        val v = run(85) { car(coolant = 95.0 + sec * 0.1) }
        val minutes = v.reading(ThermalSensor.COOLANT)!!.forecast!!.minutesToCrit
        assertEquals(11.5 / 6, minutes, 0.0001)
        assertEquals("Coolant crit ETA ~2 min", v.shortReason(celsius))
        assertTrue(v.reason(fahrenheit).contains("in ~2 min"))
        assertTrue(v.row("No heat forecast").value.contains("in ~2 min"))
    }

    @Test
    fun `rounding the time never expands the five minute horizon`() {
        val v = run(20) { car(coolant = 88.0 + sec / 12.0) }
        assertTrue(v.banners.isEmpty())
        assertNull(v.reading(ThermalSensor.COOLANT)!!.forecast)
        val next = run(1) { car(coolant = 111.0) }
        assertTrue(next.banners.single().timeToCriticalMin!! < 1)
    }

    @Test
    fun `a fresh warning stays the headline while another reading is missing or stale`() {
        val noCoolant = eval(car(oil = 125.0, coolant = -99.0))
        assertEquals(ThermalState.TEMPERATURE_HIGH, noCoolant.state)
        assertTrue(noCoolant.reason(celsius), "Oil above warning limit · 125°C + Coolant not reporting" == noCoolant.reason(celsius))
        sec++
        val staleRdu = eval(car(oil = 131.0, ages = mapOf("rduTempC" to 120_000L)))
        assertEquals(ThermalState.OVERHEATING, staleRdu.state)
        assertTrue(staleRdu.reason(celsius), "RDU stale" in staleRdu.reason(celsius))
        assertEquals(1, staleRdu.extraCount)
    }

    @Test
    fun `missing data still blocks ready once the warning clears`() {
        val v = eval(car(coolant = -99.0))
        assertEquals(ThermalState.CHECKING, v.state)
        assertTrue(v.reason(celsius), "Coolant not reporting" == v.reason(celsius))
    }

    @Test
    fun `a warning on a reading that goes stale is dropped at once, not held as current`() {
        eval(car(oil = 125.0))
        sec++
        val stale = eval(car(oil = 125.0, ages = mapOf("oilTempC" to 61_000L)))   // CAN oil: 60 s window
        assertEquals(ThermalState.CHECKING, stale.state)
        assertEquals(HeatLevel.NONE, stale.reading(ThermalSensor.OIL)!!.heat)
        assertTrue(stale.reason(celsius), "Oil stale" in stale.reason(celsius))
        // Recovery mid-hold, then stale: same — no "recovering" warning from a stale value
        sec++; eval(car(oil = 125.0))
        sec++; eval(car(oil = 117.0))
        sec++
        assertEquals(ThermalState.CHECKING, eval(car(oil = 117.0, ages = mapOf("oilTempC" to 61_000L))).state)
    }

    @Test
    fun `invalid reading of a reported optional sensor blocks, never-reported is ignored`() {
        assertEquals(ThermalState.TEMPS_READY, eval(car(rdu = -99.0)).state)            // never reported
        sec++
        val invalid = eval(car(rdu = -99.0, ages = mapOf("rduTempC" to 5_000L)))       // stamped, but no value
        assertEquals(ThermalState.CHECKING, invalid.state)
        assertTrue(invalid.reason(celsius), "RDU unavailable" in invalid.reason(celsius))
    }

    // ── AWD clutches: the fixed card limits (90 / 120 °C), polled freshness ──

    @Test
    fun `clutch warn and crit use the fixed card limits and block ready`() {
        assertEquals(ThermalState.TEMPS_READY, eval(car(clutchL = 89.0, clutchR = 60.0)).state)
        sec++
        val warn = eval(car(clutchL = 95.0, clutchR = 60.0))
        assertEquals(ThermalState.TEMPERATURE_HIGH, warn.state)
        assertEquals("Left clutch above warning limit · 95°C", warn.reason(celsius))
        assertEquals("L 95°C ≥ 90°C", warn.row("Clutches below 90°C").value)
        assertEquals("Clutch L 95°C", warn.shortReason(celsius))
        assertEquals("TEMP HIGH", warn.state.headline)
        sec++
        assertEquals(ThermalState.OVERHEATING, eval(car(clutchL = 121.0, clutchR = 60.0)).state)
        // Same limits on every preset
        sec++
        assertEquals(ThermalState.OVERHEATING, eval(car(clutchL = 121.0, clutchR = 60.0), track).state)
        // Both clutches in the same state read as one subject, not "+1"
        sec++
        val both = eval(car(clutchL = 121.0, clutchR = 123.0))
        assertEquals("Both clutches above critical limit · 123°C", both.reason(celsius))
        assertEquals("Clutches 123°C", both.shortReason(celsius))
        assertEquals(0, both.extraCount)
        assertEquals("TEMP CRITICAL", both.state.headline)
    }

    /** Names after the first read mid-sentence: ordinary words lower-case, acronyms keep their capitals ("pTU" was the bug). */
    @Test
    fun `several readings past a limit keep PTU and RDU in capitals mid-sentence`() {
        // A fresh engine per case: a reading that drops back would otherwise add its recovery hold to the line
        fun reason(vs: VehicleState) = ThermalReadinessEngine().evaluate(vs, street, now, sec * 1000L).reason(celsius)
        assertEquals("Oil and PTU above critical limit", reason(car(oil = 135.0, ptu = 115.0)))
        assertEquals("Oil and RDU above critical limit", reason(car(oil = 135.0, rdu = 105.0)))
        assertEquals("Oil, coolant and PTU above warning limit", reason(car(oil = 125.0, coolant = 108.0, ptu = 100.0)))
        assertEquals("Oil and left clutch above warning limit", reason(car(oil = 125.0, clutchL = 95.0, clutchR = 60.0)))
    }

    @Test
    fun `clutch recovery is held like the other heat states`() {
        eval(car(clutchL = 122.0, clutchR = 60.0))
        assertEquals(ThermalState.OVERHEATING, run(3) { car(clutchL = 119.0, clutchR = 60.0) }.state)   // inside the margin
        assertEquals(ThermalState.OVERHEATING, run(10) { car(clutchL = 100.0, clutchR = 60.0) }.state)  // 0 … 9 s
        assertEquals(ThermalState.TEMPERATURE_HIGH, run(1) { car(clutchL = 100.0, clutchR = 60.0) }.state)
        assertEquals(ThermalState.TEMPERATURE_HIGH, run(10) { car(clutchL = 85.0, clutchR = 60.0) }.state)  // 0 … 9 s under 88
        assertEquals(ThermalState.TEMPS_READY, run(1) { car(clutchL = 85.0, clutchR = 60.0) }.state)
    }

    @Test
    fun `stale clutch drops its warning and never-reported clutches stay excluded`() {
        eval(car(clutchL = 95.0, clutchR = 60.0))
        sec++
        val stale = eval(car(clutchL = 95.0, clutchR = 60.0, ages = mapOf("awdClutchTempL" to 91_000L)))
        assertEquals(ThermalState.CHECKING, stale.state)
        assertEquals(HeatLevel.NONE, stale.reading(ThermalSensor.CLUTCH_L)!!.heat)
        sec++
        assertEquals(ThermalState.TEMPS_READY, eval(car()).state)                      // clutches never reported
    }

    @Test
    fun `trans oil shares the AWD poll window - one missed poll fresh, two stale, then recovers`() {
        val cycle = 37_000L
        fun trans(age: Long) = car().let { it.copy(transOilTempC = 60.0, fieldLastUpdateMs = it.fieldLastUpdateMs + ("transOilTempC" to now - age)) }
        assertEquals(TempAvail.AVAILABLE, trans(2 * cycle).tempAvail(60.0, "transOilTempC", now))
        assertEquals(TempAvail.STALE, trans(3 * cycle).tempAvail(60.0, "transOilTempC", now))
        assertEquals(TempAvail.AVAILABLE, trans(300L).tempAvail(60.0, "transOilTempC", now))
        // Not a readiness input: a stale trans oil doesn't block TEMPS READY
        assertEquals(ThermalState.TEMPS_READY, eval(trans(3 * cycle)).state)
    }

    // ── Consistent wording ──────────────────────────────────────────────────

    @Test
    fun `checklist never certifies an unavailable reading below its limit`() {
        val v = eval(car(clutchL = 50.0, clutchR = 52.0, ages = mapOf("rduTempC" to 100_000L)))
        val rows = v.checklist(celsius).associateBy { it.label }
        val preset = rows.getValue("Below STREET warning")
        assertEquals(CheckMark.WAIT, preset.mark)
        assertTrue(preset.value, "others below · RDU stale" == preset.value)
        assertEquals(CheckMark.OK, rows.getValue("Clutches below 90°C").mark)
        assertEquals(CheckMark.WAIT, rows.getValue("No heat forecast").mark)
    }

    @Test
    fun `VEHICLE summary gets the verdict's advisory - forecast, recovery hold, missing data`() {
        eval(car(oil = 125.0)); sec++
        val holding = eval(car(oil = 117.0))                      // cards normal, verdict still held
        assertEquals("TEMP HIGH" to Level.WARN, holding.vehicleAdvisory())
        engine.reset(); sec++
        assertEquals("STALE DATA", eval(car(ages = mapOf("rduTempC" to 100_000L))).vehicleAdvisory()!!.first)
        engine.reset(); sec++
        assertNull(eval(car()).vehicleAdvisory())                  // TEMPS READY: nothing to add
    }

    private fun frame(id: Int, old: VehicleState, c: Double, at: Long): VehicleState {
        val next = if (id == 0x0F8) old.copy(oilTempC = c) else old.copy(coolantTempC = c)
        return com.openrs.dash.can.CanDecoder.stampFresh(id, old, next, at)
    }

    @Test
    fun `one abrupt critical oil and coolant report warns before confirmation for history`() {
        val baseline = frame(0x2F0, frame(0x0F8, car(), 95.0, now - 50), 90.0, now - 50)
        val sudden = frame(0x2F0, frame(0x0F8, baseline, 132.0, now), 119.0, now)
        assertFalse(sudden.recordOil)
        assertFalse(sudden.recordCoolant)
        val verdict = eval(sudden)
        assertEquals(ThermalState.OVERHEATING, verdict.state)
        assertEquals("Oil and coolant above critical limit", verdict.reason(celsius))
    }

    @Test
    fun `unconfirmed heat warns and recovers normally without leaving a false rising forecast`() {
        run(30) { car() }
        val base = frame(0x2F0, frame(0x0F8, car(), 95.0, now - 50), 90.0, now - 50)
        val sudden = frame(0x2F0, frame(0x0F8, base, 132.0, now), 119.0, now)
        val hot = run(3) { sudden }
        assertEquals(ThermalState.OVERHEATING, hot.state)
        assertEquals(setOf("OIL", "COOLANT"), hot.banners.filter { it.reached }.map { it.sensorLabel }.toSet())
        for (sensor in listOf(ThermalSensor.OIL, ThermalSensor.COOLANT)) {
            assertNull(hot.reading(sensor)!!.trend)
        }
        val recovered = run(10) { car() }
        assertEquals(ThermalState.OVERHEATING, recovered.state) // 9 seconds into recovery
        assertTrue(recovered.banners.isEmpty())
        val ready = run(1) { car() }
        assertEquals(ThermalState.TEMPS_READY, ready.state)
        for (sensor in listOf(ThermalSensor.OIL, ThermalSensor.COOLANT)) {
            assertNull(ready.reading(sensor)!!.forecast)
            assertEquals(0.0, ready.reading(sensor)!!.rateCPerMin!!, 0.0001)
        }
    }

    @Test
    fun `a cold outlier cannot cancel a genuine rising forecast or its recovery hold`() {
        val rising = run(30) { car(coolant = 95.0 + sec * 0.1) }
        assertEquals(ThermalState.HEAT_RISING, rising.state)
        val base = frame(0x2F0, car(), 98.0, now - 100)
        val sudden = frame(0x2F0, base, -60.0, now)
        val held = run(2) { sudden }
        assertTrue(held.reading(ThermalSensor.COOLANT)!!.forecastRecovering)
        assertNull(held.reading(ThermalSensor.COOLANT)!!.trend)
        assertTrue(held.banners.isEmpty())
        val back = run(1) { car(coolant = 98.0) }
        assertTrue(back.reading(ThermalSensor.COOLANT)!!.forecastLive)
        assertEquals(ThermalState.HEAT_RISING, back.state)
    }

    @Test
    fun `a confirmed change enters forecasts and a pending change leaves the other sensor independent`() {
        run(30) { car() }
        val base = frame(0x2F0, frame(0x0F8, car(), 95.0, now - 50), 90.0, now - 50)
        val oil = frame(0x0F8, frame(0x0F8, base, 111.0, now), 111.0, now + 20)
        val state = frame(0x2F0, oil, 104.0, now)
        val step = run(4) { state }
        // Confirmation admits the step to the input, but a single step does
        // not yet establish a climb. A second advance of just 1 °C proves
        // the confirmed 111 °C reading was included in the fit.
        assertTrue(step.banners.isEmpty())
        assertTrue(state.recordOil)
        assertFalse(state.recordCoolant)
        val v = run(1) { frame(0x0F8, state, 112.0, now) }
        assertTrue(v.reading(ThermalSensor.OIL)!!.forecastLive)
        assertNull(v.reading(ThermalSensor.COOLANT)!!.forecast)
        assertEquals(listOf("OIL"), v.banners.map { it.sensorLabel })
    }

    @Test
    fun `a single hot oil sample warns immediately without replaying the previous forecast`() {
        run(12) { car(oil = 110.0 + sec) }
        val v = run(1) { car(oil = 180.0) }
        val banner = v.banners.single { it.sensorLabel == "OIL" }
        assertTrue(banner.reached)
        assertEquals(180.0, banner.currentC, 0.0)
        assertNull(v.reading(ThermalSensor.OIL)!!.trend)
        assertNull(v.reading(ThermalSensor.OIL)!!.forecast)
    }

    @Test
    fun `banner names reached readings apart from genuine forecasts`() {
        fun pred(label: String, c: Double, ttc: Double?) = ThermalPredictor.SensorPrediction(label, c, 5.0, ttc, 110.0)
        val b = forecastBanner(listOf(pred("RDU", 100.0, 2.0), pred("OIL", 126.0, 0.0), pred("PTU", 112.0, 0.0)))!!
        assertEquals("OIL", b.lead.sensorLabel)
        assertEquals(listOf("PTU"), b.alsoReached)
        assertEquals(listOf("RDU"), b.alsoForecast)
    }

    @Test
    fun `DRIVE shows the same target text as THERMAL`() {
        val v = eval(car(oil = 60.0))
        assertEquals("Oil 140 → 177.8°F", v.shortReason(fahrenheit))
        assertTrue(v.reason(fahrenheit), "ready at 177.8°F" in v.reason(fahrenheit))
        engine.reset(); sec++
        assertEquals("RDU → 87.8°F", eval(car(rdu = 20.0)).shortReason(fahrenheit))
        assertEquals("RDU → 31°C", eval(car(rdu = 20.0)).shortReason(celsius))
    }

    // ── Presets / resets ────────────────────────────────────────────────────

    @Test
    fun `preset change re-derives heat at once in both directions`() {
        val oil115 = car(oil = 115.0)                               // TRACK warn 110, STREET warn 120
        assertEquals(ThermalState.TEMPERATURE_HIGH, eval(oil115, track).state)
        sec++
        assertEquals(ThermalState.TEMPS_READY, eval(oil115, street).state)             // not "recovering"
        sec++
        assertEquals(ThermalState.TEMPERATURE_HIGH, eval(oil115, track).state)
        assertEquals("Oil 115°C ≥ 110°C", eval(oil115, track).row("Below TRACK warning").value)
    }

    @Test
    fun `offline clears holds and predictor history`() {
        run(30) { car(coolant = 95.0 + sec * 0.1) }                // HEAT RISING
        eval(car(oil = 125.0))                                     // + TEMPERATURE HIGH latched
        sec++
        assertEquals(ThermalState.NO_LIVE_DATA, eval(car(connected = false)).state)
        sec++
        val back = eval(car(oil = 100.0, coolant = 98.0))
        assertEquals(ThermalState.TEMPS_READY, back.state)         // no hold, no forecast from the old history
        assertNull(back.reading(ThermalSensor.COOLANT)!!.forecast)
        assertNull(back.reading(ThermalSensor.COOLANT)!!.trend)
    }

    @Test
    fun `reset drops a warm-up hold and the next live state is computed from scratch`() {
        eval(car(oil = 60.0))
        run(5) { car(oil = 82.0) }
        engine.reset()
        sec++
        assertEquals(ThermalState.TEMPS_READY, eval(car(oil = 82.0)).state)
    }

    // ── Freshness (AWD-polled RDU / clutches: 90 s; CAN: 60 s) ──────────────

    @Test
    fun `one missed AWD poll stays fresh, two go stale, a fresh poll recovers`() {
        val cycle = 37_000L
        assertEquals(ThermalState.TEMPS_READY, eval(car(clutchL = 40.0, ages = mapOf("rduTempC" to cycle))).state)
        sec++
        assertEquals(ThermalState.TEMPS_READY, eval(car(ages = mapOf("rduTempC" to 2 * cycle))).state)   // one missed
        sec++
        val two = eval(car(ages = mapOf("rduTempC" to 3 * cycle)))                                        // two missed
        assertEquals(ThermalState.CHECKING, two.state)
        assertTrue(two.reason(celsius), "RDU stale, last 111\u00A0s ago" in two.reason(celsius))
        sec++
        assertEquals(ThermalState.TEMPS_READY, eval(car(ages = mapOf("rduTempC" to 200L))).state)
    }

    @Test
    fun `the evaluator tick never refreshes a measurement timestamp`() {
        val stampedAt = now - 30_000L
        val frozen = car().let { it.copy(fieldLastUpdateMs = it.fieldLastUpdateMs + ("rduTempC" to stampedAt)) }
        // Same frame re-evaluated every second; CAN stamps kept current by hand, RDU's not touched
        var last: ThermalVerdict? = null
        for (i in 1..70) {
            sec++
            val vs = frozen.copy(fieldLastUpdateMs = frozen.fieldLastUpdateMs.mapValues { (k, v) -> if (k == "rduTempC") v else now })
            last = eval(vs)
            if (now - stampedAt <= 90_000L) assertEquals("t+${now - stampedAt}", ThermalState.TEMPS_READY, last.state)
        }
        assertEquals(ThermalState.CHECKING, last!!.state)
        assertEquals(stampedAt, frozen.fieldLastUpdateMs["rduTempC"])
    }

    @Test
    fun `availability policy is shared - RDU and clutches 90 s, CAN temps 60 s`() {
        val vs = car(ages = mapOf("rduTempC" to 75_000L, "ptuTempC" to 75_000L))
        assertEquals(TempAvail.AVAILABLE, vs.tempAvail(vs.rduTempC, "rduTempC", now))
        assertEquals(TempAvail.STALE, vs.tempAvail(vs.ptuTempC, "ptuTempC", now))
        assertEquals(TempAvail.STALE, vs.copy(isConnected = false).tempAvail(vs.oilTempC, "oilTempC", now))
    }

    // ── Units ───────────────────────────────────────────────────────────────

    @Test
    fun `temperatures, differences and rates convert separately`() {
        assertEquals("248", fahrenheit.displayTemp(120.0))
        assertEquals("16", fahrenheit.displayTempDelta(8.9))      // Δ × 1.8, no +32
        assertEquals("9", celsius.displayTempDelta(8.9))
        assertEquals("7.2", fahrenheit.displayTempRate(4.0))
        val v = eval(car(oil = 121.1))
        assertEquals("Oil above warning limit · 250°F", v.reason(fahrenheit))
        assertEquals("Oil 250°F ≥ 248°F", v.row("Below STREET warning", fahrenheit).value)
        assertEquals("Oil 250°F", v.shortReason(fahrenheit))
        // Bounds that aren't whole in °F keep a decimal; the reading keeps enough to stay on its side of it
        eval(car(oil = 125.0)); sec++
        val atBound = eval(car(oil = 118.0))                       // 244.4 °F = warn − 2 °C: not under it yet
        assertTrue(atBound.reason(fahrenheit), "Oil 244.4°F, needs <244.4°F" == atBound.row("Below STREET warning", fahrenheit).value)
        sec++
        val under = eval(car(oil = 117.9))
        assertTrue(under.reason(fahrenheit), under.row("Below STREET warning", fahrenheit).value.startsWith("Oil 244°F <244.4°F · 0"))
    }

    // ── Demo walk-through (the emulator evidence scenario) ──────────────────

    @Test
    fun `COOLDOWN demo walks through cooling, forecast, missing data, stale removal and warm-up loss`() {
        var vs = VehicleState(isConnected = true)
        val seen = mutableListOf<ThermalState>()
        var ms = 0L
        var withCoolantGap = false
        while (ms <= 285_000L) {
            // DemoMode's tick: 40 ms frames, stamps every 500 ms, readiness once a second
            vs = DemoSimulator.apply(vs, DemoScenario.COOLDOWN, ms, DriveMode.NORMAL, EscStatus.ON, t0 + ms, ms % 500 == 0L)
            if (ms % 1000 == 0L) {
                val v = engine.evaluate(vs, street, t0 + ms, ms)
                if (seen.lastOrNull() != v.state) seen += v.state
                if (v.state == ThermalState.TEMPERATURE_HIGH && v.gaps.any { it.sensor == ThermalSensor.COOLANT }) withCoolantGap = true
            }
            ms += 40
        }
        assertEquals(listOf(
            ThermalState.TEMPERATURE_HIGH,   // oil 126 °C cooling, then its recovery hold
            ThermalState.TEMPS_READY,
            ThermalState.HEAT_RISING,        // RDU climbing below warn
            ThermalState.TEMPERATURE_HIGH,   // RDU ≥ warn — coolant invalid meanwhile
            ThermalState.CHECKING,           // RDU replies stopped 90 s ago: warning dropped
            ThermalState.TEMPS_READY,        // fresh RDU poll
            ThermalState.ENGINE_WARMING,     // oil below its 80 °C minimum
            ThermalState.TEMPERATURE_HIGH,   // clutches past their fixed 90 °C warn
            ThermalState.OVERHEATING,        // … and 120 °C crit
            ThermalState.TEMPERATURE_HIGH,   // cooling: crit cleared after its 10 s hold, warn still held
            ThermalState.ENGINE_WARMING,
        ), seen)
        assertTrue(withCoolantGap)
    }

    // ── Kept from the old RaceReadiness tests ───────────────────────────────

    @Test
    fun `predictor marks a reached threshold as current, not a forecast`() {
        val p = ThermalPredictor(minSamples = 3)
        listOf(128.0, 130.0, 132.0).forEachIndexed { i, c -> p.recordSample("OIL", t0 + i * 1_000L, c) }
        assertTrue(p.predict("OIL", 130.0, 80.0)!!.reached)
        val q = ThermalPredictor(minSamples = 3)
        listOf(120.0, 121.0, 122.0).forEachIndexed { i, c -> q.recordSample("OIL", t0 + i * 1_000L, c) }
        assertEquals(false, q.predict("OIL", 130.0, 80.0)!!.reached)
    }

    @Test
    fun `held readings read as stale while disconnected`() {
        assertEquals(TempAvail.STALE, TempAvail.AVAILABLE.whenDisconnected(connected = false))
        assertEquals(TempAvail.AVAILABLE, TempAvail.AVAILABLE.whenDisconnected(connected = true))
        assertEquals(TempAvail.WARMING, TempAvail.WARMING.whenDisconnected(connected = false))
    }

    @Test
    fun `legible accent swaps only the paints that vanish on the mode surface`() {
        val white = rsPaintAccent("white")
        val black = rsPaintAccent("black")
        val blue  = rsPaintAccent("cyan")
        assertNotEquals(white, legibleAccent(white, isDay = true))
        assertEquals(white, legibleAccent(white, isDay = false))
        assertNotEquals(black, legibleAccent(black, isDay = false))
        assertEquals(blue, legibleAccent(blue, isDay = true))
        assertEquals(accentTriadFor(white, true), accentTriadFor(legibleAccent(white, true), true))
        assertEquals(accentTriadFor(black, false), accentTriadFor(legibleAccent(black, false), false))
    }
}
