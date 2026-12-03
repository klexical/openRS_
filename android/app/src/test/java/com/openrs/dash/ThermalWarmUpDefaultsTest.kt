package com.openrs.dash

import com.openrs.dash.data.VehicleState
import com.openrs.dash.ui.CheckMark
import com.openrs.dash.ui.ThermalLimits
import com.openrs.dash.ui.ThermalProfile
import com.openrs.dash.ui.ThermalReadinessEngine
import com.openrs.dash.ui.ThermalSensor
import com.openrs.dash.ui.ThermalState
import com.openrs.dash.ui.ThermalVerdict
import com.openrs.dash.ui.UserPrefs
import com.openrs.dash.ui.checklist
import com.openrs.dash.ui.optionalMinCells
import com.openrs.dash.ui.validateOptionalMins
import com.openrs.dash.ui.withOptionalMins
import com.openrs.dash.ui.reason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

/**
 * The built-in warm-up minimums (#803): oil 70 °C, coolant 70 °C, PTU 40 °C, and none for the RDU and
 * the AWD clutches. With the earlier 80 / 85 / 30 / 25 °C a fully warm car in winter kept leaving
 * TEMPS READY: its coolant regulates between 80 and 89 °C, its oil settles at 80 to 83 °C in town and
 * its RDU sits 31 to 39 °C above the outside air (recorded drives, #803). The engine is driven as in
 * [ThermalReadinessTest]: one evaluation per simulated second.
 */
class ThermalWarmUpDefaultsTest {

    private val t0 = 1_700_000_000_000L
    private val celsius = UserPrefs(tempUnit = "C")
    private val builtIns = listOf("street", "track", "race").map { ThermalLimits.from(UserPrefs(tempPreset = it)) }
    private val street = builtIns.first()

    private lateinit var engine: ThermalReadinessEngine
    private var sec = 0L
    private val now get() = t0 + sec * 1000L

    @Before fun setUp() { engine = ThermalReadinessEngine(); sec = 0L }

    private fun car(
        oil: Double = 85.0, coolant: Double = 86.0, ptu: Double = 80.0, rdu: Double = -99.0,
        clutchL: Double = -99.0, clutchR: Double = -99.0, rduAgeMs: Long = 500L,
    ): VehicleState {
        val values = mapOf("oilTempC" to oil, "coolantTempC" to coolant, "ptuTempC" to ptu, "rduTempC" to rdu,
            "awdClutchTempL" to clutchL, "awdClutchTempR" to clutchR)
        val stamps = values.filter { it.value > -90 }.mapValues { (k, _) -> now - if (k == "rduTempC") rduAgeMs else 500L }
        return VehicleState(
            isConnected = true, oilTempC = oil, coolantTempC = coolant, ptuTempC = ptu, rduTempC = rdu,
            awdClutchTempL = clutchL, awdClutchTempR = clutchR, fieldLastUpdateMs = stamps,
        )
    }

    private fun eval(vs: VehicleState, limits: ThermalLimits = street): ThermalVerdict =
        engine.evaluate(vs, limits, now, sec * 1000L)

    @Test
    fun `built-in minimums are oil 70, coolant 70, PTU 40 and none for RDU and clutches`() {
        for (l in builtIns) {
            assertEquals(l.preset, 70.0, l.profile.oilMinC, 0.0)
            assertEquals(l.preset, 70.0, l.profile.coolMinC, 0.0)
            assertEquals(l.preset, 40.0, l.profile.ptuMinC, 0.0)
            assertNull(l.preset, l.profile.rduMinC)
            assertNull(l.preset, l.profile.clutchMinC)
        }
    }

    @Test
    fun `a fully warm winter car is ready on every built-in and stays ready while coolant cycles`() {
        // Town in winter: coolant swings slowly through 81 to 88 °C, oil sits at 80 to 83 °C, RDU at 24 °C.
        // PTU 72 °C: RACE warns at 75 °C, which a warm PTU reaches on the highway (the limits are #804's subject)
        for (l in builtIns) {
            setUp()
            repeat(600) { i ->
                sec++
                val coolant = 84.5 + 3.5 * sin(2 * PI * i / 480)
                val oil = 81.5 + 1.5 * sin(2 * PI * i / 300)
                val v = eval(car(oil = oil, coolant = coolant, ptu = 72.0, rdu = 24.0), l)
                assertEquals("${l.preset} at $i s: ${v.reason(celsius)}", ThermalState.TEMPS_READY, v.state)
            }
        }
    }

    @Test
    fun `a cold RDU or clutch pair does not hold the verdict on a built-in`() {
        // First minutes of a winter drive: engine and PTU warm, the rear unit still near outside air
        val v = eval(car(rdu = 5.0, clutchL = 4.0, clutchR = 6.0))
        assertEquals(v.reason(celsius), ThermalState.TEMPS_READY, v.state)
        assertTrue(v.reading(ThermalSensor.RDU)!!.warm)
    }

    @Test
    fun `oil decides - warming below 70, ready once it holds 71 for 10 s`() {
        assertEquals(ThermalState.ENGINE_WARMING, eval(car(oil = 69.0)).state)
        var v: ThermalVerdict? = null
        repeat(10) { sec++; v = eval(car(oil = 71.0)) }                 // 0 … 9 s at the target
        assertEquals(ThermalState.ENGINE_WARMING, v!!.state)
        assertTrue(v!!.reason(celsius), "Oil steady above 71°C" in v!!.reason(celsius))
        sec++
        assertEquals(ThermalState.TEMPS_READY, eval(car(oil = 71.0)).state)
        // … and the minimum still ends it at once
        sec++
        assertEquals(ThermalState.ENGINE_WARMING, eval(car(oil = 69.5)).state)
    }

    @Test
    fun `coolant below 70 is still engine warming`() {
        val v = eval(car(coolant = 60.0))
        assertEquals(ThermalState.ENGINE_WARMING, v.state)
        assertTrue(v.reason(celsius), "Coolant warming · ready at 71°C" in v.reason(celsius))
    }

    @Test
    fun `the checklist has no warm-up row for a reading without a minimum`() {
        val rows = eval(car(rdu = 24.0, clutchL = 20.0, clutchR = 21.0)).checklist(celsius).associateBy { it.label }
        assertEquals("85 / min 70°C", rows.getValue("Oil warm-up").value)
        assertEquals(CheckMark.OK, rows.getValue("PTU warm-up").mark)
        assertNull(rows["RDU warm-up"])
        assertNull(rows["Clutches warm-up"])
        // The readings are still judged against their limits and for freshness
        assertEquals(CheckMark.OK, rows.getValue("Below STREET warning").mark)
        assertEquals(CheckMark.OK, rows.getValue("Clutches below 90°C").mark)
    }

    @Test
    fun `an RDU without a minimum still blocks when its reading goes stale or passes a limit`() {
        assertEquals(ThermalState.TEMPS_READY, eval(car(rdu = 24.0)).state)
        sec++
        assertEquals(ThermalState.CHECKING, eval(car(rdu = 24.0, rduAgeMs = 111_000L)).state)
        sec++
        assertEquals(ThermalState.TEMPERATURE_HIGH, eval(car(rdu = 91.0)).state)       // STREET warn 90 °C
    }

    // ── A profile that sets the optional minimum ────────────────────────────

    /** A Custom profile as saved before #803: every minimum a number, the earlier defaults among them. */
    private val savedBefore = "{\"base\":\"street\",\"oilMinC\":80,\"oilWarnC\":120,\"oilCritC\":130," +
        "\"coolMinC\":85,\"coolWarnC\":105,\"coolCritC\":115,\"ptuMinC\":40,\"ptuWarnC\":95,\"ptuCritC\":110," +
        "\"rduMinC\":30,\"rduWarnC\":90,\"rduCritC\":100,\"clutchMinC\":25,\"clutchWarnC\":90,\"clutchCritC\":120," +
        "\"intakeWarnC\":65,\"intakeCritC\":80}"

    @Test
    fun `a Custom profile saved earlier keeps every minimum it has and still waits for them`() {
        val (saved, base) = ThermalProfile.fromJson(savedBefore)!!
        assertEquals("street", base)
        assertEquals(80.0, saved.oilMinC, 0.0); assertEquals(85.0, saved.coolMinC, 0.0)
        assertEquals(30.0, saved.rduMinC!!, 0.0); assertEquals(25.0, saved.clutchMinC!!, 0.0)
        val custom = ThermalLimits.from(UserPrefs(tempPreset = "custom", customThermal = saved))
        val cold = eval(car(oil = 90.0, coolant = 90.0, rdu = 24.0, clutchL = 20.0, clutchR = 21.0), custom)
        assertEquals(ThermalState.DRIVETRAIN_WARMING, cold.state)
        assertEquals("Engine warm · RDU warming · ready at 31°C · Both clutches warming · ready at 26°C", cold.reason(celsius))
        val rows = cold.checklist(celsius).associateBy { it.label }
        assertEquals("24 → 31°C", rows.getValue("RDU warm-up").value)
        assertEquals(CheckMark.WAIT, rows.getValue("Clutches warm-up").mark)
        // … and the engine minimums it saved: 82 °C coolant is cold under its 85
        sec++
        assertEquals(ThermalState.ENGINE_WARMING, eval(car(oil = 90.0, coolant = 82.0), custom).state)
    }

    @Test
    fun `a saved profile without a minimum key is unreadable, an explicit null is no minimum`() {
        assertNull(ThermalProfile.fromJson(savedBefore.replace("\"rduMinC\":30,", "")))
        val (p, _) = ThermalProfile.fromJson(savedBefore.replace("\"rduMinC\":30,", "\"rduMinC\":null,"))!!
        assertNull(p.rduMinC)
        assertEquals(25.0, p.clutchMinC!!, 0.0)
    }

    // ── Editor: an empty cell is no minimum ─────────────────────────────────

    private fun values(p: ThermalProfile) = ThermalProfile.FIELDS.associate { it.key to it.get(p) as Double? }

    @Test
    fun `editor cells - empty for the built-ins, exact for a saved minimum, and back to a profile`() {
        val builtIn = optionalMinCells(ThermalProfile.STREET, "C")
        assertEquals(setOf("rduMinC", "clutchMinC"), builtIn.keys)
        assertTrue(builtIn.values.all { it.blank })
        assertTrue(validateOptionalMins(builtIn, values(ThermalProfile.STREET), "C").isEmpty())
        assertEquals(ThermalProfile.STREET, ThermalProfile.STREET.withOptionalMins(builtIn))

        val typed = builtIn + ("rduMinC" to builtIn.getValue("rduMinC").copy(text = "86"))      // typed in °F
            .let { (k, c) -> k to c.withUnit("F").copy(text = "86") }
        val saved = ThermalProfile.STREET.withOptionalMins(typed)
        assertEquals(30.0, saved.rduMinC!!, 1e-9)
        assertNull(saved.clutchMinC)
        // Shown again, cleared, saved: no minimum
        val cleared = optionalMinCells(saved, "C").mapValues { it.value.copy(text = "") }
        assertNull(ThermalProfile.STREET.copy(rduMinC = 30.0).withOptionalMins(cleared).rduMinC)
    }

    @Test
    fun `validation of an optional minimum - a number, in range, more than 3 C under warning`() {
        fun errors(text: String, unit: String = "C") = validateOptionalMins(
            optionalMinCells(ThermalProfile.STREET, unit).mapValues { it.value.copy(text = text) }, values(ThermalProfile.STREET), unit)
        assertTrue(errors("").isEmpty())
        assertTrue(errors("30").isEmpty())
        assertEquals("enter a number, or leave empty for none", errors("warm")["rduMinC"])
        assertTrue(errors("-41").getValue("clutchMinC"), "outside what the sensor can report" in errors("-41").getValue("clutchMinC"))
        assertEquals("must be more than 3°C below warning", errors("87")["rduMinC"])           // STREET RDU warn 90 °C
        assertNull(errors("86.9")["rduMinC"])
        assertEquals("must be more than 5.4°F below warning", errors("190", "F")["rduMinC"])   // 87.8 °C
    }

    @Test
    fun `a saved built-in copy round-trips with no RDU or clutch minimum`() {
        val (back, base) = ThermalProfile.fromJson(ThermalProfile.TRACK.toJson("track"))!!
        assertEquals(ThermalProfile.TRACK, back)
        assertEquals("track", base)
        assertNull(back.rduMinC)
        assertNull(back.clutchMinC)
    }
}
