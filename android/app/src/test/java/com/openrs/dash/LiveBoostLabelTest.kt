package com.openrs.dash

import com.openrs.dash.can.CanDecoder
import com.openrs.dash.data.BoostRule
import com.openrs.dash.data.BoostSession
import com.openrs.dash.data.BoostSource
import com.openrs.dash.data.DashCell
import com.openrs.dash.data.FuelEconomy
import com.openrs.dash.data.ObdMerge
import com.openrs.dash.data.PerfRunEntity
import com.openrs.dash.data.PerformanceTimer
import com.openrs.dash.data.VehicleState
import com.openrs.dash.data.defaultCellFor
import com.openrs.dash.data.resolveValue
import com.openrs.dash.diagnostics.DiagnosticLogger
import com.openrs.dash.service.LinkOwnership
import com.openrs.dash.service.LinkSession
import com.openrs.dash.ui.UserPrefs
import com.openrs.dash.ui.dashCellLabel
import com.openrs.dash.ui.liveGaugeLabel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * #207, #846 — the live gauge's name (plain BOOST, nothing under it) on the consumer paths, and its value: manifold boost
 * (CAN 0x0F8 byte 5 above 0), never TIP. CAN frames through [LinkSession.onCanFrame], TIP through the PCM parser and
 * [ObdMerge], then what DRIVE / TRIP / HUD / Custom Dashboard read ([BoostSession.gauge], [resolveValue], the HUD
 * format). TIP 0x033E raw 4F1A = 158.20 kPa at baro 96.5 kPa (0x090 byte 2 = C1) would read 8.9 psi; byte 5 = 0x14 is
 * 20 kPa ≈ 2.9 psi.
 */
class LiveBoostLabelTest {
    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private val state = MutableStateFlow(VehicleState(isConnected = true))
    private val own = LinkOwnership()
    private lateinit var link: LinkSession
    private val prefs = UserPrefs()                                      // PSI
    private val live = "BOOST"

    private class NoRecorder : LinkSession.Recorder {
        override val activeDriveId: Long? = null
    }

    @Before fun fresh() {
        CanDecoder.resetSessionState(); FuelEconomy.reset(); PerformanceTimer.resetSession()
        DiagnosticLogger.sessionStart("test", 0, prefs = null)
        BoostSession.reset(); BoostSession.log = {}
        link = LinkSession(own, own.begin(), com.openrs.dash.data.LiveTelemetry(state), NoRecorder(), onFrameCounted = {}, perfRunSink = { _: PerfRunEntity -> })
    }

    @After fun clean() { BoostSession.reset(); BoostSession.log = {} }

    private fun rpmFrame(rpm: String = "617D") = link.onCanFrame(0x090, hex("0000C1FF${rpm}0000"), 50.0)
    private fun boostFrame(byte5: Int) = link.onCanFrame(0x0F8, hex("0042000000%02X1052".format(byte5)), 50.0)
    private val clock = DecodeClock()
    private fun tip(raw: Int) {
        val at = clock.next()                                            // one decode per stamp, chosen here (#305)
        parsePcmAt(hex("0562033E%04X".format(raw)), state.value, at) { obd -> state.update { ObdMerge.merge(it, obd) } }
    }
    private fun now() = System.currentTimeMillis()
    private fun gauge(at: Long = now()) = BoostSession.gauge(state.value, at)
    private fun shown(at: Long = now()) = gauge(at).gaugeKpa?.let { prefs.displayGauge(it).first }
    private fun waitForStamp() = Thread.sleep(CanDecoder.CAN_STAMP_THROTTLE_MS + 20)

    @Test fun `normal, stale and recovered — the caption stays BOOST, the value follows byte 5, never TIP`() {
        rpmFrame(); boostFrame(0); tip(0x4F1A)
        assertEquals(live, liveGaugeLabel(gauge()))
        assertEquals("TIP far above baro, byte 5 at 0: no boost", 0.0, gauge().gaugeKpa!!, 1e-9)
        boostFrame(0x14)
        assertEquals("2.9", shown())
        val gap = now() + BoostRule.CAN_FRESH_MS + 100                   // 0x0F8 stops
        assertNull("stale → \"—\", never TIP in its place", shown(gap))
        assertEquals("the caption doesn't flip with freshness", live, liveGaugeLabel(gauge(gap)))
        waitForStamp(); boostFrame(0x14)                                 // recovered
        assertEquals("2.9", shown())
        assertEquals(live, liveGaugeLabel(gauge()))
    }

    @Test fun `the live gauge is the recorded reading — MANIFOLD reads BOOST, older TIP points keep TIP`() {
        rpmFrame(); boostFrame(0x14); tip(0x4F1A)
        val r = BoostSession.read(state.value, now())
        assertEquals(gauge(), r)
        assertEquals(BoostSource.MANIFOLD, r.source)
        assertEquals("BOOST", r.source.label)
        assertEquals("BOOST", liveGaugeLabel(r))
        assertEquals("recorded / exported name of older drives unchanged", "TIP", BoostSource.TIP_033E.label)
    }

    @Test fun `Custom Dashboard — saved TIP, older BOOST and new cells all read BOOST, values from byte 5`() {
        rpmFrame(); boostFrame(0x14); tip(0x4F1A)
        val saved = listOf(DashCell("boostKpa", "hero", "TIP"), DashCell("boostKpa", "number", "BOOST"),
            defaultCellFor("boostKpa")!!)
        for (cell in saved) {
            assertEquals("BOOST", dashCellLabel(cell))
            assertEquals("2.9", resolveValue(state.value, prefs, cell, now()).first)
        }
        assertEquals("— —", resolveValue(state.value, prefs, saved[0], now() + BoostRule.CAN_FRESH_MS + 100).first)
        val tipActual = DashCell("tipActualKpa", "number", "TIP ACTUAL")    // technical cell keeps its name
        assertEquals("TIP ACTUAL", dashCellLabel(tipActual))
    }

    @Test fun `a genuine 0 stays 0, not unavailable`() {
        rpmFrame(); boostFrame(0)                                        // byte 5 at 0, no MAP reply yet
        assertEquals(0.0, gauge().gaugeKpa!!, 1e-9)
        assertEquals(prefs.displayGauge(0.0).first, resolveValue(state.value, prefs, DashCell("boostKpa", "hero", "TIP"), now()).first)
        assertEquals(live, liveGaugeLabel(gauge()))
    }

    @Test fun `HUD line reads BOOST with the gauge's value and unit`() {
        val res = File("src/main/res/values/strings.xml").readText()
        val fmt = Regex("""<string name="hud_boost">([^<]*)</string>""").find(res)!!.groupValues[1]
        assertEquals("BOOST: %1\$s %2\$s", fmt)
        rpmFrame(); boostFrame(0x14)
        val (v, u) = prefs.displayGauge(gauge().gaugeKpa!!)
        assertEquals("BOOST: 2.9 psi", String.format(fmt, v, u))   // one spelling (#464)
    }
}
