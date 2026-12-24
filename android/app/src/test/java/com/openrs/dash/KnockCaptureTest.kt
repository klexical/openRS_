package com.openrs.dash

import com.openrs.dash.can.ObdResponseParser
import com.openrs.dash.data.ObdMerge
import com.openrs.dash.data.FreshnessGate
import com.openrs.dash.data.KnockCapture
import com.openrs.dash.data.VehicleState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * KnockCapture — rc.5 (#186 / #187): one event per cylinder per fresh KR decode,
 * retard positive, never from a pre-drive reading.
 */
class KnockCaptureTest {

    // #337: this pins the software convention only. The sign on the Focus RS is unverified.
    @Test fun raw03EcSignInTheResearchLogger() {
        val base = VehicleState(isConnected = true, rpm = 2500.0)
        for (raw in listOf(0x0034, 0xFFCC)) {
            val bytes = byteArrayOf(5, 0x62, 3, 0xEC.toByte(), (raw shr 8).toByte(), raw.toByte())
            var reply: VehicleState? = null
            ObdResponseParser.parsePcmResponse(bytes, base) { reply = it }
            val merged = ObdMerge.merge(base, requireNotNull(reply))
            val expected = if (raw == 0x0034) -52.0 / 512 else 52.0 / 512
            assertEquals(expected, merged.ignCorrCyl1, 0.0)
            val events = KnockCapture.eventsFrom(merged, FreshnessGate(0L), 1, System.currentTimeMillis(), null, null)
            assertEquals(if (expected > 0) listOf(expected) else emptyList<Double>(), events.map { it.krDeg })
        }
    }

    @Test fun `constant PCM replies cannot establish a cylinder event`() {
        // Observed widths and values, plus a short 03EC with nonzero padding.
        val base = VehicleState(isConnected = true)
        for ((did, payload) in listOf(0x03EC to 0, 0x03EF to 0, 0x05AC to 1, 0x05AD to 0, 0x05AE to 0, 0x05AF to 0,
            0x03EC to 0xFF)) {
            val word = did < 0x0500 && payload == 0
            val bytes = byteArrayOf(if (word) 5 else 4, 0x62, (did shr 8).toByte(), did.toByte(),
                payload.toByte(), if (word) 0 else 0xCC.toByte(), 0, 0)
            var state = base
            ObdResponseParser.parsePcmResponseAt(bytes, base, 1000L) { state = ObdMerge.merge(base, it) }
            assertEquals(word && did == 0x03EC, "ignCorrCyl1" in state.fieldLastUpdateMs)
            assertTrue(KnockCapture.eventsFrom(state, FreshnessGate(0L), 1, 1001L, null, null).isEmpty())
        }
    }

    private val driveStart = 10_000L

    @Test fun researchRowsKeepRealZeroAndOmitMissingOrExpiredRpmAndDerivedGear() {
        fun event(state: VehicleState) =
            KnockCapture.eventsFrom(state, FreshnessGate(driveStart), 1, 11_100, null, null).single()
        val first = VehicleState(isConnected = true, ignCorrCyl1 = 2.5).markFresh("ignCorrCyl1", now = 11_000L)
        assertEquals(-1, event(first).rpm)
        assertEquals(0, event(first.markFresh("rpm", now = 11_000L)).rpm)
        val moving = first.copy(rpm = 3000.0, speedKph = 60.0)
        val expired = event(moving.markFresh("rpm", now = 9_099L).markFresh("speedKph", now = 11_000L))
        assertEquals(-1, expired.rpm)
        assertEquals(0, expired.gearEst)
        val running = moving.markFresh("rpm", now = 9_100L)
        assertEquals(3000, event(running).rpm)
        assertEquals(0, event(running).gearEst)
        assertTrue(event(running.markFresh("speedKph", now = 11_000L)).gearEst > 0)
    }

    private fun vs(
        kr: DoubleArray,
        stamps: LongArray
    ) = VehicleState(
        isConnected = true, rpm = 5200.0,
        ignCorrCyl1 = kr[0], ignCorrCyl2 = kr[1], ignCorrCyl3 = kr[2],
        fieldLastUpdateMs = KnockCapture.KR_TAGS.zip(stamps.toList())
            .filter { it.second > 0 }.toMap()
    )

    @Test
    fun `fresh retard on several cylinders yields one event per cylinder`() {
        val gate = FreshnessGate(driveStart)
        val s = vs(doubleArrayOf(2.5, 0.0, 4.25, 0.0), longArrayOf(11_000, 11_000, 11_000, 11_000))
            .markFresh("rpm", now = 11_000L)
        val events = KnockCapture.eventsFrom(s, gate, driveId = 7, now = 11_100, lat = null, lng = null)
        assertEquals(listOf(1, 3), events.map { it.cylinder })
        assertEquals(listOf(2.5, 4.25), events.map { it.krDeg })
        assertTrue(events.all { it.driveId == 7L && it.rpm == 5200 })
    }

    @Test
    fun `reading stamped before drive start is not logged`() {
        val gate = FreshnessGate(driveStart)
        val s = vs(doubleArrayOf(3.0, 0.0, 0.0, 0.0), longArrayOf(9_500, 0, 0, 0))
        assertTrue(KnockCapture.eventsFrom(s, gate, 1, 10_500, null, null).isEmpty())
    }

    @Test
    fun `same decode is logged once, identical value on next poll is logged again`() {
        val gate = FreshnessGate(driveStart)
        val first = vs(doubleArrayOf(1.5, 0.0, 0.0, 0.0), longArrayOf(11_000, 0, 0, 0))
        assertEquals(1, KnockCapture.eventsFrom(first, gate, 1, 11_100, null, null).size)
        // Next 1 Hz sample, no new poll yet → nothing
        assertEquals(0, KnockCapture.eventsFrom(first, gate, 1, 12_100, null, null).size)
        // New poll, same retard value → a second, genuine event
        val second = vs(doubleArrayOf(1.5, 0.0, 0.0, 0.0), longArrayOf(12_300, 0, 0, 0))
        assertEquals(1, KnockCapture.eventsFrom(second, gate, 1, 13_100, null, null).size)
    }

    @Test
    fun `negative or sub-threshold KR is not an event`() {
        val gate = FreshnessGate(driveStart)
        val s = vs(doubleArrayOf(-1.5, 0.05, 0.1, 0.0), longArrayOf(11_000, 11_000, 11_000, 11_000))
        val events = KnockCapture.eventsFrom(s, gate, 1, 11_100, null, null)
        assertEquals(listOf(3), events.map { it.cylinder })   // only 0.1° meets KNOCK_MIN_DEG
    }

    @Test
    fun `throttle snapshot falls back to pedal when 0x076 is absent`() {
        val gate = FreshnessGate(driveStart)
        val s = vs(doubleArrayOf(2.0, 0.0, 0.0, 0.0), longArrayOf(11_000, 0, 0, 0))
            .copy(throttlePct = 0.0, throttleHasSource = false, accelPedalPct = 97.0)
        val ev = KnockCapture.eventsFrom(s, gate, 1, 11_100, null, null).single()
        assertEquals(97.0, ev.throttlePct, 0.0)
    }
}
