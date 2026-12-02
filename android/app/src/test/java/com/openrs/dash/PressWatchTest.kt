package com.openrs.dash

import com.openrs.dash.diagnostics.PressWatch
import com.openrs.dash.diagnostics.PressWatch.Phase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * "Press what you want found" (#708): a bit that moves by itself during the hands-off baseline is never reported, a bit
 * that first moves afterwards is, with its ID, byte, bit and count, and the watch costs nothing and records nothing
 * while it is off.
 */
class PressWatchTest {
    private fun frame(vararg b: Int) = ByteArray(b.size) { b[it].toByte() }

    @Test fun `a counter that ticks during the baseline is left out and a button pressed after it is found`() {
        val w = PressWatch(baselineMs = 1_000L)
        w.start(0L)
        assertEquals(Phase.BASELINE, w.snapshot(10L).phase)
        // 0x2D8: byte 1 low nibble is a counter; byte 0 bit 7 is the button, untouched for now
        for (t in 0..9) w.onFrame(0x2D8, frame(0x00, t and 0x0F), t * 100L)
        assertEquals(Phase.WATCHING, w.snapshot(1_000L).phase)
        w.onFrame(0x2D8, frame(0x00, 0x0A), 1_100L)                     // the counter again: not a press
        assertEquals(emptyList<PressWatch.Change>(), w.snapshot(1_200L).changes)
        w.onFrame(0x2D8, frame(0x80, 0x0B), 2_000L)                     // pressed
        w.onFrame(0x2D8, frame(0x00, 0x0C), 2_500L)                     // released
        w.onFrame(0x2D8, frame(0x80, 0x0D), 3_000L)                     // pressed again
        val change = w.snapshot(3_100L).changes.single()
        assertEquals("0x2D8 byte 0 bit 7", change.label)
        assertEquals(3, change.count); assertEquals(3_000L, change.lastAtMs); assertEquals(0x80, change.bits)
    }

    @Test fun `a value spread over several bits is one row for its byte, newest first`() {
        val w = PressWatch(baselineMs = 100L)
        w.start(0L)
        w.onFrame(0x080, frame(0x00, 0x00), 0L); w.onFrame(0x252, frame(0x00), 0L)
        w.onFrame(0x252, frame(0x01), 500L)
        w.onFrame(0x080, frame(0x00, 0x13), 600L); w.onFrame(0x080, frame(0x00, 0x2C), 700L)
        val changes = w.snapshot(800L).changes
        assertEquals(listOf("0x080 byte 1", "0x252 byte 0 bit 0"), changes.map { it.label })
        assertEquals(2, changes[0].count)
    }

    @Test fun `off, it follows nothing, and stopping returns what it saw once`() {
        val w = PressWatch(baselineMs = 0L)
        w.onFrame(0x100, frame(1), 0L); w.onFrame(0x100, frame(2), 1L)
        assertEquals(Phase.OFF, w.snapshot(2L).phase); assertTrue(!w.active)
        w.start(10L)
        w.onFrame(0x100, frame(1), 11L); w.onFrame(0x100, frame(3), 12L)
        assertEquals(1, w.stop(13L).changes.size)
        assertEquals(Phase.OFF, w.snapshot(14L).phase)
        assertEquals(emptyList<PressWatch.Change>(), w.stop(15L).changes)
    }

    @Test fun `IDs past the cap are counted, not followed`() {
        val w = PressWatch(baselineMs = 0L)
        w.start(0L)
        for (id in 0 until PressWatch.MAX_IDS + 3) w.onFrame(id, frame(0), 1L)
        assertEquals(3, w.snapshot(2L).idsNotFollowed)
    }
}
