package com.openrs.dash

import com.openrs.dash.can.CanDecoder
import com.openrs.dash.can.ObdConstants
import com.openrs.dash.can.ObdResponseParser
import com.openrs.dash.data.ObdMerge
import com.openrs.dash.data.VehicleState
import com.openrs.dash.data.defaultCellFor
import com.openrs.dash.data.resolveValue
import com.openrs.dash.ui.Level
import com.openrs.dash.ui.TempSpec
import com.openrs.dash.ui.UserPrefs
import com.openrs.dash.ui.level
import com.openrs.dash.service.forRecording
import com.openrs.dash.ui.TempAvail
import com.openrs.dash.ui.tempAvail
import org.junit.Assert.*
import org.junit.Test

class AirTemperatureTest {
    private val connected = VehicleState(isConnected = true)
    private val start = 1_000_000L

    private fun pcm(vararg bytes: Int, at: Long = start, state: VehicleState = connected): VehicleState? {
        var result: VehicleState? = null
        ObdResponseParser.parsePcmResponseAt(ByteArray(bytes.size) { bytes[it].toByte() }, state, at) {
            assertNull(result)
            result = it
        }
        return result
    }

    @Test fun iat2UsesTheExistingSlowSlotOnly() {
        val iat2 = "t7E08032203CA00000000\r"
        assertEquals(20, ObdConstants.PCM_SLOW_QUERIES.size)
        assertEquals(iat2, ObdConstants.PCM_SLOW_QUERIES[3])
        assertEquals(1, ObdConstants.PCM_QUERIES.count { it == iat2 })
        assertFalse(ObdConstants.PCM_QUERIES.any { "03220461" in it })
        assertFalse(ObdConstants.pcmFastQueries(true).contains(iat2))
        assertFalse(ObdConstants.pcmFastQueries(false).contains(iat2))
    }

    @Test fun iat2DecodesOneUnsignedByteWithOrWithoutPadding() {
        for ((raw, expected) in listOf(0 to -40.0, 39 to -1.0, 40 to 0.0, 67 to 27.0, 130 to 90.0)) {
            for (s in listOf(pcm(4, 98, 3, 202, raw), pcm(4, 98, 3, 202, raw, 255, 1, 2))) {
                assertNotNull(s)
                assertEquals(expected, s!!.manifoldChargeTempC, 0.0)
                assertEquals(mapOf("manifoldChargeTempC" to start), s.fieldLastUpdateMs)
                assertEquals(-99.0, s.chargeAirTempC, 0.0)
                assertEquals(-99.0, s.intakeTempC, 0.0)
                assertEquals(-99.0, s.withPeaksUpdated().session.peakChargeAirTempC, 0.0)
            }
        }
    }

    @Test fun customDashKeepsLegacyAndIat2SeparateAndInformational() {
        val live = requireNotNull(pcm(4, 98, 3, 202, 140))
        val prefs = UserPrefs(tempUnit = "C")
        val cell = requireNotNull(defaultCellFor("manifoldChargeTempC"))
        val legacy = requireNotNull(defaultCellFor("chargeAirTempC"))
        assertEquals("IAT2 TRIAL", cell.label)
        assertEquals(100.0, resolveValue(live, prefs, cell, start).second, 0.0)
        assertEquals("— —", resolveValue(live, prefs, legacy, start).first)
        assertEquals("— —", resolveValue(live, prefs, cell, start + 60_001).first)
        assertEquals("— —", resolveValue(live.copy(isConnected = false), prefs, cell, start).first)
        val spec = TempSpec("IAT2", "100", "°C", live.manifoldChargeTempC, sub = "TRIAL")
        assertEquals(Level.NORMAL, spec.level())
        assertEquals(Level.STALE, spec.copy(avail = TempAvail.STALE).level())
    }

    @Test fun malformedAirRepliesNeverRefreshEitherReading() {
        assertNull(pcm(3, 98, 3, 202, 64))
        assertNull(pcm(4, 98, 3, 202))
        assertNull(pcm(5, 98, 3, 202, 64, 0))
        assertNull(pcm(4, 127, 3, 202, 64))
        assertNull(pcm(4, 98, 4, 97, 64))
        assertNull(pcm(6, 98, 4, 97, 16, 0, 0))
        assertNull(pcm(5, 98, 4, 97, 0, 0, 0, 0))
    }

    @Test fun delayedRepliesCannotExchangeTemperatureValuesOrAges() {
        val old = requireNotNull(pcm(4, 98, 3, 202, 70))
        val legacy = requireNotNull(pcm(5, 98, 4, 97, 255, 128, at = start + 100))
        val current = requireNotNull(pcm(4, 98, 3, 202, 40, at = start + 200))
        val merged = ObdMerge.merge(ObdMerge.merge(ObdMerge.merge(connected, current), legacy), old)
        assertEquals(0.0, merged.manifoldChargeTempC, 0.0)
        assertEquals(-2.0, merged.chargeAirTempC, 0.0)
        assertEquals(start + 200, merged.fieldLastUpdateMs["manifoldChargeTempC"])
        assertEquals(start + 100, merged.fieldLastUpdateMs["chargeAirTempC"])
        fun VehicleState.avail(offset: Long) = tempAvail(manifoldChargeTempC, "manifoldChargeTempC", start + 200 + offset)
        assertEquals(TempAvail.AVAILABLE, merged.avail(60_000))
        assertEquals(TempAvail.STALE, merged.avail(60_001))
        assertEquals(TempAvail.STALE, merged.avail(-1))
        assertEquals(TempAvail.STALE, merged.copy(isConnected = false).avail(1))
    }

    private fun VehicleState.ambient(raw: Int, offset: Long, id: Int = 0x340, ns: Long? = null): VehicleState {
        val data = ByteArray(8)
        data[if (id == 0x340) 7 else 4] = raw.toByte()
        val decoded = requireNotNull(CanDecoder.decode(id, data, this))
        if (decoded === this) return this
        return CanDecoder.stampFresh(id, this, decoded, start + offset, ns)
    }

    @Test fun ambientJumpsAffectLiveOnlyUntilTheNextSimilarReport() {
        val base = connected.ambient(29, 0)
        for (raw in listOf(0, 16, 17, 41)) {
            val jump = base.ambient(raw, 500)
            assertEquals(raw / 4.0, jump.ambientTempC, 0.0)
            assertEquals(-99.0, jump.forRecording(start + 501).ambientTempC, 0.0)
            assertEquals(7.25, jump.ambient(29, 600).forRecording(start + 600).ambientTempC, 0.0)
            assertEquals(raw / 4.0, jump.ambient(raw, 600).forRecording(start + 600).ambientTempC, 0.0)
        }
        assertEquals(4.5, base.ambient(18, 500).forRecording(start + 500).ambientTempC, 0.0)
        assertEquals(0.0, base.ambient(0, 501).forRecording(start + 501).ambientTempC, 0.0)
    }

    @Test fun ambientJumpNeedsTwoReportsFromTheSameSource() {
        for ((first, second) in listOf(0x340 to 0x1A4, 0x1A4 to 0x340)) {
            val base = connected.ambient(40, 0)
            val jump = base.ambient(0, 100, first)
            val other = jump.ambient(4, 200, second)
            assertEquals(1.0, other.ambientTempC, 0.0)
            assertEquals(-99.0, other.ambientForHistory(start + 200), 0.0)
            assertEquals(-99.0, other.forRecording(start + 200).ambientTempC, 0.0)
            // A second report can arrive from either source, including when they alternate.
            assertEquals(0.0, other.ambient(0, 300, first).ambientForHistory(start + 300), 0.0)
            val reset = other.withPeaksReset()
            for (source in listOf(first, second)) {
                assertEquals(-99.0, reset.ambient(0, 300, source).ambientForHistory(start + 300), 0.0)
            }
            val repeat = other.ambient(0, 300, second)
            assertEquals(0.0, repeat.ambientForHistory(start + 300), 0.0)
            assertEquals(0.0, repeat.forRecording(start + 300).ambientTempC, 0.0)
        }
    }

    @Test fun aLaterConfirmationCannotQualifyAnEarlierSnapshot() {
        for (id in listOf(0x340, 0x1A4)) {
            val before = connected.ambient(40, 0, id).ambient(0, 100, id)
            val confirmed = before.ambient(0, 200, id)
            // The shared freshness stamp still belongs to the first reading.
            assertEquals(start, confirmed.fieldLastUpdateMs["ambientTempC"])
            assertEquals(-99.0, before.ambientForHistory(start + 200), 0.0)
            assertEquals(-99.0, confirmed.ambientForHistory(start + 199), 0.0)
            assertEquals(-99.0, confirmed.forRecording(start + 199).ambientTempC, 0.0)
            assertEquals(0.0, confirmed.ambientForHistory(start + 200), 0.0)
            assertEquals(0.0, confirmed.forRecording(start + 200).ambientTempC, 0.0)
        }
    }

    @Test fun ambientConfirmationHonoursReceiptClockAndReset() {
        val base = connected.ambient(244, 0, ns = 1L)
        assertEquals(-3.0, base.forRecording(start).ambientTempC, 0.0)
        val jump = base.ambient(0, 0, ns = 2L)
        assertEquals(-99.0, jump.ambient(0, 0, ns = 2L).forRecording(start).ambientTempC, 0.0)
        assertEquals(0.0, jump.ambient(0, 0, ns = 3L).forRecording(start).ambientTempC, 0.0)
        val reset = jump.withPeaksReset().ambient(0, 20, ns = 3L)
        assertEquals(-99.0, reset.forRecording(start + 20).ambientTempC, 0.0)
        assertSame(reset, reset.ambient(255, 30, 0x1A4, 4L))
    }
}
