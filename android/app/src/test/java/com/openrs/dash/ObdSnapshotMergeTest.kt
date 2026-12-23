package com.openrs.dash

import com.openrs.dash.can.ObdResponseParser
import com.openrs.dash.data.ControlReceipts
import com.openrs.dash.data.ObdMerge
import com.openrs.dash.data.VehicleState
import com.openrs.dash.data.PolledFreshness
import com.openrs.dash.ui.TempAvail
import com.openrs.dash.ui.tempAvail
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Two polled replies parsed against one snapshot, merged afterwards in order: the production path when the main thread
 * (where CanDataService merges) is behind the frame thread (where SlcanConnection parses), for example several lines in
 * one Bluetooth notification. The second reply's copy of the state still holds the first reply's old value; it must not
 * put it back under the new stamp.
 */
class ObdSnapshotMergeTest {
    private fun reply(vararg b: Int) = ByteArray(b.size) { b[it].toByte() }
    private fun tip(kpa: Int) = (kpa * 128).let { reply(0x05, 0x62, 0x03, 0x3E, it shr 8, it and 0xFF) }
    private fun kr1(raw: Int) = reply(0x05, 0x62, 0x03, 0xEC, (raw shr 8) and 0xFF, raw and 0xFF)
    private val rduTemp = reply(0x04, 0x62, 0x1E, 0x8A, 0x5A)

    @Test fun `only a winning RDU reply replaces the stored transport arrival`() {
        val live = VehicleState(isConnected = true, controlReceipts = ControlReceipts(mode = 70L))
        fun parse(time: Long?, stamp: Long, data: ByteArray): VehicleState {
            val snapshot = live.copy(controlReceipts = ControlReceipts(obdNanos = time))
            lateinit var result: VehicleState
            ObdResponseParser.parseAwdResponseAt(data, snapshot, stamp) { result = it }
            return result
        }
        val first = parse(100L, 9_000L, rduTemp)
        val newer = parse(200L, 1_000L, reply(4, 0x62, 0x1E, 0x8A, 0x78))
        val clutch = parse(300L, 1_100L, reply(4, 0x62, 0x1E, 0x8B, 0x59))
        val merged = listOf(newer, first, clutch).fold(live, ObdMerge::merge)
        assertEquals(80.0, merged.rduTempC, 0.0)
        assertEquals(1_000L, merged.fieldLastUpdateMs["rduTempC"])
        assertEquals(49.0, merged.awdClutchTempL, 0.0)
        assertEquals(ControlReceipts(mode = 70L, rduReceiptNanos = 200L), merged.controlReceipts)
        val untimed = ObdMerge.merge(merged, parse(null, 1_200L, rduTemp))
        assertEquals(50.0, untimed.rduTempC, 0.0)
        assertEquals(live.controlReceipts, untimed.controlReceipts)
    }

    /** Parses each frame against [snapshot] first, then merges the results into [live] in order. */
    private fun parsedTogether(live: VehicleState, snapshot: VehicleState, vararg parse: (VehicleState, (VehicleState) -> Unit) -> Unit): VehicleState {
        val pending = ArrayList<VehicleState>()
        parse.forEach { it(snapshot) { s -> pending += s } }
        return pending.fold(live) { acc, s -> ObdMerge.merge(acc, s) }
    }

    @Test fun `a later reply from the same snapshot does not put the older TIP back`() {
        var live = VehicleState(isConnected = true)
        ObdResponseParser.parsePcmResponse(tip(100), live) { live = ObdMerge.merge(live, it) }
        assertEquals(100.0, live.tipActualKpa, 0.01)

        val after = parsedTogether(live, live,
            { s, out -> ObdResponseParser.parsePcmResponse(tip(220), s, out) },
            { s, out -> ObdResponseParser.parsePcmResponse(kr1(0), s, out) })

        assertEquals(220.0, after.tipActualKpa, 0.01)
    }

    @Test fun `a later reply from the same snapshot does not erase a knock reading`() {
        val start = VehicleState(isConnected = true)
        val after = parsedTogether(start, start,
            { s, out -> ObdResponseParser.parsePcmResponse(kr1(-1024), s, out) },   // 2.0 degrees of retard
            { s, out -> ObdResponseParser.parsePcmResponse(tip(150), s, out) })
        assertEquals(2.0, after.ignCorrCyl1, 0.01)
        assertEquals(150.0, after.tipActualKpa, 0.01)
    }

    @Test fun `a reply from another module does not put an older PCM value back`() {
        var live = VehicleState(isConnected = true)
        ObdResponseParser.parsePcmResponse(tip(100), live) { live = ObdMerge.merge(live, it) }
        val after = parsedTogether(live, live,
            { s, out -> ObdResponseParser.parsePcmResponse(tip(180), s, out) },
            { s, out -> ObdResponseParser.parseAwdResponse(rduTemp, s, out) })
        assertEquals(180.0, after.tipActualKpa, 0.01)
    }

    @Test fun `a reply merged alone still lands with its stamp`() {
        var live = VehicleState(isConnected = true)
        ObdResponseParser.parsePcmResponse(tip(140), live) { live = ObdMerge.merge(live, it) }
        assertEquals(140.0, live.tipActualKpa, 0.01)
        assert(live.fieldLastUpdateMs.containsKey("tipActualKpa"))
    }

    @Test fun `a reply decoded after the wall clock stepped back still lands`() {
        var live = VehicleState(isConnected = true)
        ObdResponseParser.parsePcmResponse(tip(100), live) { live = ObdMerge.merge(live, it) }
        // The held stamps are a minute ahead of the clock the next decode reads
        live = live.copy(fieldLastUpdateMs = live.fieldLastUpdateMs.mapValues { it.value + 60_000L })
        ObdResponseParser.parsePcmResponse(tip(220), live) { live = ObdMerge.merge(live, it) }
        assertEquals(220.0, live.tipActualKpa, 0.01)
    }

    @Test fun `new PCM and AWD replies recover immediately after rollback even across a delayed snapshot`() {
        val future = System.currentTimeMillis() + 120_000L
        val held = VehicleState(isConnected = true, afrActual = 12.0, rduTempC = 60.0)
            .markFresh("afrActual", "rduTempC", "rpm", now = future)
        var live = held.markFresh("rpm", now = future - 120_000L)
        val rpmAt = live.fieldLastUpdateMs.getValue("rpm")
        var pcm = held
        var awd = held
        var delayed = held
        ObdResponseParser.parsePcmResponse(tip(150), held) { delayed = it }
        ObdResponseParser.parsePcmResponse(reply(0x05, 0x62, 0xF4, 0x34, 0x80, 0), held) { pcm = it }
        ObdResponseParser.parseAwdResponse(reply(0x04, 0x62, 0x1E, 0x8A, 0x96), held) { awd = it }
        val now = System.currentTimeMillis()
        assertEquals(TempAvail.STALE, held.tempAvail(held.rduTempC, "rduTempC", now))
        assertEquals(false, PolledFreshness.isFresh(held, "afrActual", now))
        for (snapshot in listOf(pcm, awd, delayed)) live = ObdMerge.merge(live, snapshot)
        assertEquals(110.0, live.rduTempC, 0.01)
        assertEquals(TempAvail.AVAILABLE, live.tempAvail(live.rduTempC, "rduTempC", now))
        assertEquals(14.7, live.afrActual, 0.01)
        assertEquals(true, PolledFreshness.isFresh(live, "afrActual", now))
        assertEquals(false, PolledFreshness.isFresh(live, "afrActual", future))
        assertEquals(awd.fieldLastUpdateMs["rduTempC"], live.fieldLastUpdateMs["rduTempC"])
        assertEquals(pcm.fieldLastUpdateMs["afrActual"], live.fieldLastUpdateMs["afrActual"])
        assertEquals(rpmAt, live.fieldLastUpdateMs["rpm"])
    }

    @Test fun `an unrelated reply does not put back a value written without a stamp since its snapshot`() {
        val snapshot = VehicleState(isConnected = true, odometerKm = 1000)
        val live = snapshot.copy(odometerKm = 1001)             // CAN 0x360 moved it on; no stamp
        var merged = live
        ObdResponseParser.parsePcmResponse(tip(150), snapshot) { merged = ObdMerge.merge(live, it) }
        assertEquals(1001L, merged.odometerKm)
        assertEquals(150.0, merged.tipActualKpa, 0.01)
    }
}
