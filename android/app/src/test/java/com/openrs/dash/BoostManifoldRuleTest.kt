package com.openrs.dash

import com.openrs.dash.diagnostics.toJsonObject
import com.openrs.dash.can.CanDecoder
import com.openrs.dash.data.BoostReading
import com.openrs.dash.data.BoostRule
import com.openrs.dash.data.BoostSession
import com.openrs.dash.data.FuelEconomy
import com.openrs.dash.data.ObdMerge
import com.openrs.dash.data.PerfRunEntity
import com.openrs.dash.data.PerformanceTimer
import com.openrs.dash.data.VehicleState
import com.openrs.dash.diagnostics.DiagnosticLogger
import com.openrs.dash.service.LinkOwnership
import com.openrs.dash.service.LinkSession
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Boost as an analog boost / vacuum gauge reads it (owner's decision "Boost and vacuum"): manifold pressure against
 * outside air. Above zero: CAN 0x0F8 byte 5; at byte 5 = 0 (the byte has no vacuum): MAP 0xF40B − measured baro.
 * Through the production paths: CAN frames through [LinkSession.onCanFrame], TIP 0x033E and MAP 0xF40B through the PCM
 * parser and [ObdMerge]. The readings are the shapes seen in the owner's exports (sanitized): a parked rev where TIP read
 * about +2.4 psi above baro while the manifold sat at 20–25 kPa absolute and byte 5 stayed 0; idle MAP 25–33 kPa; a pull
 * where byte 5 read 140 kPa while TIP sat far higher.
 */
class BoostManifoldRuleTest {
    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private val state = MutableStateFlow(VehicleState(isConnected = true))
    private val own = LinkOwnership()
    private lateinit var link: LinkSession

    private class NoRecorder : LinkSession.Recorder { override val activeDriveId: Long? = null }

    @Before fun fresh() {
        CanDecoder.resetSessionState(); FuelEconomy.reset(); PerformanceTimer.resetSession()
        DiagnosticLogger.sessionStart("test", 0, prefs = null)
        BoostSession.reset(); BoostSession.log = {}
        link = LinkSession(own, own.begin(), com.openrs.dash.data.LiveTelemetry(state), NoRecorder(), onFrameCounted = {}, perfRunSink = { _: PerfRunEntity -> })
    }

    @After fun clean() { BoostSession.reset(); BoostSession.log = {} }

    /** 0x090: baro byte C2 = 97.0 kPa, rpm bytes (617D ≈ 3,100 rpm). */
    private fun rpmFrame(rpm: String = "617D") = link.onCanFrame(0x090, hex("0000C2FF${rpm}0000"), 50.0)
    private fun boostFrame(byte5: Int) = link.onCanFrame(0x0F8, hex("0042000000%02X1052".format(byte5)), 50.0)
    private val clock = DecodeClock()
    private fun pcm(payload: String) {
        parsePcmAt(hex(payload), state.value, clock.next()) { obd -> state.update { ObdMerge.merge(it, obd) } }
    }
    private fun tip(kpaAbs: Double) = pcm("0562033E%04X".format((kpaAbs * 128).toInt()))
    private fun map(kpaAbs: Int) = pcm("0462F40B%02X".format(kpaAbs))
    private fun now() = System.currentTimeMillis()
    private fun gauge(atMs: Long = now()) = BoostSession.gauge(state.value, atMs)

    @Test fun `0x090 loss removes the reference even with fresh boost MAP TIP and link traffic`() {
        rpmFrame(); boostFrame(0); tip(150.0); map(32)
        val old = state.value
        val at = old.fieldLastUpdateMs.getValue(CanDecoder.RPM_TAG) + BoostRule.LINK_FRESH_MS
        fun reading(now: Long) = old.copy(lastUpdate = now)
            .markFresh("boostKpa", "tipActualKpa", "mapKpa", now = now)
        assertEquals(-65.0, BoostRule.read(reading(at), at).gaugeKpa!!, 1e-9)
        val now = at + 1
        val stale = reading(now)
        assertEquals(null, BoostRule.mapGaugeKpa(stale, now))
        assertEquals(null, BoostRule.tipGaugeKpa(stale, now))
        assertEquals(0.0, BoostRule.read(stale, now).gaugeKpa!!, 1e-9)
        assertEquals(41.0, BoostRule.read(stale.copy(boostKpa = 142.325), now).gaugeKpa!!, 1e-9)
        val recovered = CanDecoder.stampFresh(0x090, stale, stale, now)
        assertEquals(-65.0, BoostRule.read(recovered, now).gaugeKpa!!, 1e-9)
        assertEquals(53.0, BoostRule.tipGaugeKpa(recovered, now)!!, 1e-9)
        assertEquals(null, BoostRule.mapGaugeKpa(CanDecoder.stampFresh(0x090, recovered, recovered, now + 1), now))
        assertEquals(null, BoostRule.mapGaugeKpa(recovered.copy(isConnected = false), now))
    }

    @Test fun `pressure age follows each 090 frame even when RPM tag writes are throttled`() {
        fun frame(vs: VehicleState, at: Long, raw: String): VehicleState {
            val decoded = CanDecoder.decode(0x090, hex("0000" + raw + "FF617D0000"), vs)!!
            return CanDecoder.stampFresh(0x090, vs, decoded, at)
        }
        val first = frame(VehicleState(isConnected = true), 10_000L, "C1")
        val next = frame(first, 10_900L, "C2")
        assertEquals(10_000L, next.fieldLastUpdateMs[CanDecoder.RPM_TAG])
        assertEquals(97.0, BoostRule.baroKpa(next, 12_001L)!!, 0.0)
        val json = next.toJsonObject(12_001L)
        assertEquals(1101L, json.getJSONObject("fieldAgesMs").getLong("barometricPressure"))
        assertTrue(json.getBoolean("baroCurrent"))
        assertEquals(null, BoostRule.baroKpa(next, 10_899L))
        assertEquals(null, BoostRule.baroKpa(next, 12_901L))
        assertEquals(false, next.toJsonObject(12_901L).getBoolean("baroCurrent"))
    }

    @Test fun `wrong response widths cannot refresh MAP or TIP`() {
        pcm("0562F40B2060")
        pcm("0662033E4F1A00")
        pcm("066204664F1A00")
        for (tag in listOf("mapKpa", "tipActualKpa", "tipDesiredKpa")) {
            assertEquals(null, state.value.fieldLastUpdateMs[tag])
        }
    }

    @Test fun `parked rev - manifold vacuum is shown, not the pressure before the throttle`() {
        rpmFrame(); boostFrame(0); tip(97.0 + 16.5); map(22)            // TIP +16.5 kPa (2.4 psi), manifold 22 kPa abs
        val g = gauge()
        assertEquals(22.0 - 97.0, g.gaugeKpa!!, 1e-9)                   // was +16.5 (TIP − baro)
        assertTrue("vacuum reads below zero, like a boost / vacuum gauge", g.psi!! < 0)
    }

    @Test fun `the recorded reading is the gauge's reading`() {
        rpmFrame(); boostFrame(0); tip(97.0 + 16.5); map(22)
        assertEquals(gauge(), BoostSession.read(state.value, now()))
        assertEquals(22.0 - 97.0, BoostSession.read(state.value, now()).gaugeKpa!!, 1e-9)
    }

    @Test fun `engine off - MAP's 1 kPa steps against baro's 0,5 kPa steps read 0, not a made-up vacuum`() {
        rpmFrame(rpm = "0000"); boostFrame(0)
        map(96)                                                         // 96 vs 97.0: one MAP step below baro
        assertEquals(0.0, gauge().gaugeKpa!!, 1e-9)
        map(97)
        assertEquals(0.0, gauge().gaugeKpa!!, 1e-9)
        map(95)                                                         // more than one step below: real vacuum
        assertEquals(95.0 - 97.0, gauge().gaugeKpa!!, 1e-9)
    }

    @Test fun `under boost - CAN byte 5, never TIP`() {
        rpmFrame(); boostFrame(140); tip(97.0 + 165.0); map(238)
        assertEquals(140.0, gauge().gaugeKpa!!, 1e-9)
    }

    @Test fun `MAP at its 255 ceiling does not cap boost - byte 5 goes on`() {
        rpmFrame(); boostFrame(167); map(255)
        assertEquals(167.0, gauge().gaugeKpa!!, 1e-9)
    }

    @Test fun `byte 5 at 0 with no fresh MAP - 0, never TIP`() {
        rpmFrame(); boostFrame(0); tip(97.0 + 16.5)
        assertEquals(0.0, gauge().gaugeKpa!!, 1e-9)
        map(30)
        assertEquals(30.0 - 97.0, gauge().gaugeKpa!!, 1e-9)
        // The same MAP decoded longer ago than MAP_FRESH_MS, byte 5 still fresh: no vacuum, 0
        parsePcmAt(hex("0462F40B1E"), state.value, now() - BoostRule.MAP_FRESH_MS - 100) { obd ->
            state.update { it.copy(genericValues = obd.genericValues, fieldLastUpdateMs = obd.fieldLastUpdateMs) } }
        assertEquals("a stale MAP gives no vacuum", 0.0, gauge().gaugeKpa!!, 1e-9)
    }

    @Test fun `byte 5 at 0 and MAP just above baro - 0, never a positive MAP value`() {
        rpmFrame(); boostFrame(0); map(99)
        assertEquals(0.0, gauge().gaugeKpa!!, 1e-9)
    }

    @Test fun `no fresh CAN 0x0F8 - no reading, even with fresh TIP and MAP`() {
        rpmFrame(); tip(97.0 + 16.5); map(30)
        assertEquals(BoostReading.NONE, gauge())
        rpmFrame(); boostFrame(0)
        val t0 = now()
        assertEquals(BoostReading.NONE, gauge(t0 + BoostRule.CAN_FRESH_MS + 1_000))
    }

    @Test fun `session peak follows the shown reading`() {
        rpmFrame(); boostFrame(0); tip(97.0 + 40.0); map(30)
        Thread.sleep(5)                                                   // the frame comes after the MAP decode's stamp
        boostFrame(0)                                                     // feeds BoostSession.onState
        val shown = gauge()
        val peak = BoostSession.peakKpa(shown.source)
        // The highest manifold reading this session: 0 (byte 5 before the MAP reply), then vacuum — never TIP's +40
        assertEquals(0.0, peak!!, 1e-9)
    }
}
