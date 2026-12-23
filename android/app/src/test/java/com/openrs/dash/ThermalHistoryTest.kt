package com.openrs.dash

import com.openrs.dash.can.CanDecoder
import com.openrs.dash.data.BoostSession
import com.openrs.dash.data.LiveTelemetry
import com.openrs.dash.data.VehicleState
import com.openrs.dash.service.forRecording
import com.openrs.dash.service.sessionSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Synthetic #251 reports through the production decoders, receipt stamps, session peaks and recording gates. */
class ThermalHistoryTest {
    private val live = LiveTelemetry(wallClock = { now })
    private var now = 100_000L
    private val state get() = live.readings.value
    private val saved get() = state.forRecording(now)

    @Test fun ordinaryTemperaturePairsNeedSeparateReceiptsWithinOneElapsedSecond() {
        // Recording must observe the same elapsed clock as the synthetic receipts.
        var elapsed = 0L
        fun recorded() = state.forRecording(now, elapsed)
        fun sample(delta: Int, awakeMs: Long, elapsedMs: Long) {
            elapsed = elapsedMs * 1_000_000L
            now += 100
            for (id in listOf(0x0F8, 0x2F0, 0x340)) {
                val data = ByteArray(8)
                when (id) {
                    0x0F8 -> data[7] = (150 + delta).toByte()
                    0x2F0 -> data[5] = (150 + delta).toByte()
                    else -> data[7] = ((10 + delta) * 4).toByte()
                }
                val ns = awakeMs * 1_000_000L
                live.onCanFrame(id, 5.0, ns) { old ->
                    CanDecoder.stampFresh(id, old, CanDecoder.decode(id, data, old)!!, now, ns, elapsed)
                }
            }
        }
        sample(0, 100, 100)
        sample(10, 200, 200)
        sample(11, 300, 3300)
        fun temps(v: VehicleState) = listOf(v.oilTempC, v.coolantTempC, v.ambientTempC)
        assertEquals(listOf(101.0, 101.0, 21.0), temps(state))
        assertEquals(listOf(-99.0, -99.0, -99.0), temps(recorded()))
        assertEquals(90.0, state.session.peakCoolantTempC, 0.0)
        sample(11, 400, 3300) // two lines in one elapsed receipt
        assertEquals(listOf(-99.0, -99.0, -99.0), temps(recorded()))
        sample(11, 500, 4300)
        assertEquals(temps(state), temps(recorded()))
        assertEquals(101.0, state.session.peakCoolantTempC, 0.0)
        assertEquals(List(3) { -99.0 }, temps(state.forRecording(now, elapsed - 1))) // future receipt
        assertEquals(List(3) { -99.0 }, temps(state.forRecording(now, elapsed + 60_000_000_001L)))
    }

    init {
        BoostSession.reset()
        live.setLink(true, false)
    }

    private fun send(id: Int, c: Int, nanos: Long? = null, ptu: Int = 43, boost: Int = 10) {
        val bytes = if (id == 0x0F8) byteArrayOf(0, (ptu + 50).toByte(), 0, 0, 0, boost.toByte(), 0, (c + 60).toByte())
            else byteArrayOf(0, 0, 0, 0, 0, (c + 60).toByte(), 2, 0)
        live.onCanFrame(id, 5.0, nanos) { old ->
            CanDecoder.stampFresh(id, old, CanDecoder.decode(id, bytes, old)!!, now, nanos)
        }
    }

    @Test fun `isolated changes stay live and return straight to the previous baseline`() {
        send(0x0F8, 70)
        send(0x2F0, 85)
        now += 20
        send(0x0F8, 75, ptu = 44, boost = 12)
        send(0x2F0, -60)
        assertEquals(75.0, state.oilTempC, 0.0)
        assertEquals(-60.0, state.coolantTempC, 0.0)
        assertEquals(70.0, state.session.peakOilTempC, 0.0)
        assertEquals(44.0, state.session.peakPtuTempC, 0.0)
        assertEquals(44.0, saved.ptuTempC, 0.0)
        assertEquals(1.0, saved.intakeTempC, 0.0)
        repeat(3) {
            val row = state.sessionSnapshot(1, now)!!
            assertEquals(-99.0, row.oilTempC, 0.0)
            assertEquals(-99.0, row.coolantTempC, 0.0)
            assertEquals(12.0 + 101.325, row.boostKpa, 1e-6)
            live.onCanFrame(0x090, 1.0) { it.copy(rpm = 2000.0) }
        }
        now += 50
        send(0x0F8, 69)
        send(0x2F0, 85)
        assertEquals(69.0, saved.oilTempC, 0.0)
        assertEquals(85.0, saved.coolantTempC, 0.0)
    }

    @Test fun `only a distinct similar reading within one second can confirm either stream`() {
        send(0x0F8, 0)
        send(0x2F0, -5)
        now += 500
        send(0x0F8, -5)
        send(0x2F0, 0)
        send(0x0F8, -5)
        assertEquals(-99.0, saved.oilTempC, 0.0)
        assertEquals(-5.0, state.session.peakCoolantTempC, 0.0)
        now += 1000
        send(0x0F8, -7)
        assertEquals(-7.0, saved.oilTempC, 0.0)
        assertEquals(-99.0, saved.coolantTempC, 0.0)
        send(0x2F0, 2)
        assertEquals(2.0, state.session.peakCoolantTempC, 0.0)
        now += 10
        send(0x2F0, 15)
        now++
        send(0x2F0, 18)
        assertEquals(-99.0, saved.coolantTempC, 0.0)
        now += 1001
        send(0x2F0, 18)
        assertEquals(-99.0, saved.coolantTempC, 0.0)
        now++
        send(0x2F0, 18)
        assertEquals(18.0, saved.coolantTempC, 0.0)
    }

    @Test fun `the half second window follows actual receipts even inside the one second stamp throttle`() {
        send(0x2F0, 30)
        now += 501
        send(0x2F0, 40)
        assertEquals(40.0, saved.coolantTempC, 0.0)
        now += 397
        send(0x2F0, 44)
        now += 2
        send(0x2F0, 49)
        assertEquals(44.0, state.session.peakCoolantTempC, 0.0)
        assertEquals(-99.0, saved.coolantTempC, 0.0)
    }

    @Test fun `receipt times must advance in the same clock domain`() {
        send(0x0F8, 70, 1)
        send(0x0F8, 78, 2)
        send(0x0F8, 78, 2)
        assertEquals(-99.0, saved.oilTempC, 0.0)
        send(0x0F8, 78, 1)
        assertEquals(-99.0, saved.oilTempC, 0.0)
        now++
        send(0x0F8, 78)
        assertEquals(-99.0, saved.oilTempC, 0.0)
        send(0x0F8, 78, 3)
        assertEquals(-99.0, saved.oilTempC, 0.0)
        send(0x0F8, 78, 4)
        assertEquals(78.0, saved.oilTempC, 0.0)
    }

    @Test fun `monotonic time sets the jump boundary and a high oil pair needs just two frames`() {
        send(0x0F8, 70, 1L)
        now += 500
        send(0x0F8, 75, 500_000_002L)
        assertEquals(75.0, saved.oilTempC, 0.0)
        now += 500
        send(0x0F8, 80, 1_000_000_002L)
        assertEquals(-99.0, saved.oilTempC, 0.0)
        now += 10
        send(0x0F8, 180, 1_010_000_002L)
        assertEquals(-99.0, saved.oilTempC, 0.0)
        now += 10
        send(0x0F8, 181, 1_020_000_002L)
        assertEquals(181.0, saved.oilTempC, 0.0)
        assertEquals(181.0, state.session.peakOilTempC, 0.0)
    }

    @Test fun `peak reset ignores queued evidence and held jumps stay unrecordable`() {
        val before = System.nanoTime()
        send(0x0F8, 70, before - 2)
        send(0x0F8, 80, before - 1)
        live.resetPeaks()
        assertEquals(-99.0, saved.oilTempC, 0.0)
        send(0x0F8, 80, before)
        assertEquals(-99.0, saved.oilTempC, 0.0)
        val after = System.nanoTime() + 1
        send(0x0F8, 80, after)
        assertEquals(-99.0, state.session.peakOilTempC, 0.0)
        send(0x0F8, 80, after + 1)
        assertEquals(80.0, state.session.peakOilTempC, 0.0)
    }

    @Test fun `a drop breaks the pair and a new connection has its own baseline`() {
        send(0x2F0, 80)
        now++
        send(0x2F0, 95)
        live.setLink(false, true)
        assertNull(state.sessionSnapshot(1, now))
        live.setLink(true, false)
        now++
        send(0x2F0, 95)
        assertEquals(-99.0, saved.coolantTempC, 0.0)
        live.newConnection(LiveTelemetry.Start.AUTOMATIC)
        send(0x2F0, 0)
        assertEquals(0.0, saved.coolantTempC, 0.0)
        assertEquals(80.0, state.session.peakCoolantTempC, 0.0)
    }

    @Test fun exactNanosecondEdgesForTemperatureCorroboration() {
        fun accept(delay: Long): Double {
            val original = VehicleState(isConnected = true)
            fun report(old: VehicleState, c: Double, i: Long, elapsed: Long) =
                CanDecoder.stampFresh(0x2F0, old, old.copy(coolantTempC = c), now + i, i * 1_000_000L, elapsed)
            val base = report(original, 90.0, 1L, 1L)
            val pending = report(base, 100.0, 2L, 2L)
            return report(pending, 101.0, 3L, 2L + delay).forRecording(now + 3, 2L + delay).coolantTempC
        }
        assertEquals(-99.0, accept(0), 0.0)
        assertEquals(101.0, accept(1), 0.0)
        assertEquals(101.0, accept(1_000_000_000L), 0.0)
        assertEquals(-99.0, accept(1_000_000_001L), 0.0)
    }
}
