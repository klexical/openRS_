package com.openrs.dash

import com.openrs.dash.can.ObdResponseParser
import com.openrs.dash.data.ObdMerge
import com.openrs.dash.data.VehicleState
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

    @Test fun `an unrelated reply does not put back a value written without a stamp since its snapshot`() {
        val snapshot = VehicleState(isConnected = true, odometerKm = 1000)
        val live = snapshot.copy(odometerKm = 1001)             // CAN 0x360 moved it on; no stamp
        var merged = live
        ObdResponseParser.parsePcmResponse(tip(150), snapshot) { merged = ObdMerge.merge(live, it) }
        assertEquals(1001L, merged.odometerKm)
        assertEquals(150.0, merged.tipActualKpa, 0.01)
    }
}
