package com.openrs.dash

import com.openrs.dash.can.ObdResponseParser
import com.openrs.dash.data.ObdMerge
import com.openrs.dash.data.VehicleState
import com.openrs.dash.diagnostics.FreezeFrameParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** #528. The live duty command and a fault snapshot have separate layouts. Synthetic replies. */
class WgdcDecodeTest {

    private fun receive(vararg bytes: Int, state: VehicleState = VehicleState(), at: Long = 1000): VehicleState? {
        var out: VehicleState? = null
        ObdResponseParser.parsePcmResponseAt(ByteArray(bytes.size) { bytes[it].toByte() }, state, at) {
            out = ObdMerge.merge(state, it)
        }
        return out
    }

    @Test fun commandKeepsLowByteAndDistinguishesZero() {
        val a = requireNotNull(receive(5, 0x62, 4, 0x62, 0x40, 0))
        assertEquals(50.0, a.wgdcDesired, 0.0)
        val b = requireNotNull(receive(5, 0x62, 4, 0x62, 0x40, 0x80, 0xFF, 0xFF, state = a, at = 1100))
        assertEquals(50.390625, b.wgdcDesired, 0.0)
        val zero = requireNotNull(receive(5, 0x62, 4, 0x62, 0, 0, state = b, at = 1200))
        assertEquals(0.0, zero.wgdcDesired, 0.0)
        assertEquals(1200L, zero.fieldLastUpdateMs["wgdcDesired"])
        assertEquals(100.0, receive(5, 0x62, 4, 0x62, 0x80, 0)!!.wgdcDesired, 0.0)
    }

    @Test fun invalidPercentageCannotBecomeOrRefreshACommand() {
        val prior = requireNotNull(receive(5, 0x62, 4, 0x62, 0x40, 0))
        assertNull(receive(5, 0x62, 4, 0x62, 0x80, 1, state = prior, at = 2000))
        assertNull(receive(5, 0x62, 4, 0x62, 0xFF, 0xFF, state = prior, at = 3000))
    }

    @Test fun commandNeedsExactlyTwoDeclaredBytes() {
        assertNull(receive(4, 0x62, 4, 0x62, 0x40, 0x80, 0, 0))
        assertNull(receive(5, 0x62, 4, 0x62, 0x40))
        assertNull(receive(6, 0x62, 4, 0x62, 0x40, 0x80, 0))
    }

    @Test
    fun `snapshot retains possible wastegate and speed bytes without assuming live widths or units`() {
        val dtc = byteArrayOf(0x02, 0x34, 0x00)
        val reply = byteArrayOf(0x59, 4) + dtc + byteArrayOf(8, 1, 2, 4, 0x62, 0x40, 0x1A, 0xF4.toByte(), 0x0D, 0x50)
        val frame = requireNotNull(FreezeFrameParser.parseRecord(dtc, 1, reply))
        assertEquals(2, frame.identifierCount)
        assertEquals(7, frame.dataLength)
        assertEquals(reply.toList(), frame.rawResponse().toList())
    }
}
