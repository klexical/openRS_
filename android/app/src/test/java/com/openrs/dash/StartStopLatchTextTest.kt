package com.openrs.dash

import com.openrs.dash.ui.startStopLatchText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * DIAG's S/S LATCH readout (#642): the raw 0x2D8 bit as SET / CLEAR, UNKNOWN before the first frame. DIAG is a raw
 * readout, so the text never says on or off; set = start-stop off is in CLAUDE.md's 0x2D8 line.
 */
class StartStopLatchTextTest {
    @Test fun `latched reads SET`() = assertEquals("SET", startStopLatchText(true))
    @Test fun `not latched reads CLEAR`() = assertEquals("CLEAR", startStopLatchText(false))
    @Test fun `no 0x2D8 frame yet reads UNKNOWN`() = assertEquals("UNKNOWN", startStopLatchText(null))

    @Test fun `no value names start-stop on or off`() {
        listOf(true, false, null).map(::startStopLatchText).forEach {
            assertFalse(it, Regex("\\bON\\b|\\bOFF\\b", RegexOption.IGNORE_CASE).containsMatchIn(it))
        }
    }
}
