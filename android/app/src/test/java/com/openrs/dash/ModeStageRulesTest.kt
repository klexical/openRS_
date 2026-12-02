package com.openrs.dash

import androidx.compose.ui.graphics.Color
import com.openrs.dash.can.EscCommand
import com.openrs.dash.data.DriveMode
import com.openrs.dash.data.EscStatus
import com.openrs.dash.ui.ModeStageRules
import com.openrs.dash.ui.ModeStageRules.FordSystem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Mode stage's rules (ModeStageRules): Ford's per-mode table exactly as the owner chose it (Ford's 2015 chart, with
 * the 2016 launch values for Sport AWD and Drift steering), the owner's fixed mode colours, the countdown that never
 * claims the car confirmed, and the 1 s ESC Off hold.
 */
class ModeStageRulesTest {

    private fun row(m: DriveMode) = FordSystem.entries.map { ModeStageRules.fordSetting(m, it) }

    @Test fun `Ford's table - AWD, dampers, steering, engine, exhaust, ESC per mode`() {
        assertEquals(listOf("NORMAL", "NORMAL", "NORMAL", "NORMAL", "NORMAL", "NORMAL"), row(DriveMode.NORMAL))
        assertEquals(listOf("SPORT", "NORMAL", "SPORT", "SPORT", "SPORT", "NORMAL"), row(DriveMode.SPORT))
        assertEquals(listOf("SPORT", "SPORT", "SPORT", "SPORT", "SPORT", "SPORT"), row(DriveMode.TRACK))
        assertEquals(listOf("DRIFT", "NORMAL", "NORMAL", "SPORT", "SPORT", "SPORT"), row(DriveMode.DRIFT))
    }

    @Test fun `the two owner-chosen 2016 cells - Sport AWD Sport, Drift steering Normal`() {
        assertEquals("SPORT", ModeStageRules.fordSetting(DriveMode.SPORT, FordSystem.AWD))
        assertEquals("NORMAL", ModeStageRules.fordSetting(DriveMode.DRIFT, FordSystem.STEERING))
    }

    @Test fun `every table value is one of the settings Ford lists for that system`() {
        for (m in ModeStageRules.MODES) for (s in FordSystem.entries)
            assertTrue("$m $s", ModeStageRules.fordSetting(m, s) in s.settings)
    }

    @Test fun `no Ford row for a mode the chart doesn't list`() {
        assertNull(ModeStageRules.fordSetting(DriveMode.UNKNOWN, FordSystem.AWD))
        assertNull(ModeStageRules.fordSetting(DriveMode.CUSTOM, FordSystem.ESC))
        assertNull(ModeStageRules.fordUse(DriveMode.UNKNOWN))
    }

    @Test fun `the traction note only for Track and Drift, and only when the live ESC agrees`() {
        val note = "TRACTION OFF, E-DIFF ON"
        assertNull(ModeStageRules.fordTractionNote(DriveMode.NORMAL, EscStatus.PARTIAL, connected = true))
        assertNull(ModeStageRules.fordTractionNote(DriveMode.SPORT, EscStatus.OFF, connected = true))
        assertEquals(note, ModeStageRules.fordTractionNote(DriveMode.TRACK, EscStatus.PARTIAL, connected = true))
        assertEquals(note, ModeStageRules.fordTractionNote(DriveMode.DRIFT, EscStatus.OFF, connected = true))
        // Never beside a live reading that contradicts it, or one the app doesn't have
        assertNull(ModeStageRules.fordTractionNote(DriveMode.TRACK, EscStatus.ON, connected = true))
        assertNull(ModeStageRules.fordTractionNote(DriveMode.DRIFT, EscStatus.UNKNOWN, connected = true))
        assertNull(ModeStageRules.fordTractionNote(DriveMode.TRACK, EscStatus.UNRECOGNIZED, connected = true))
        assertNull(ModeStageRules.fordTractionNote(DriveMode.TRACK, EscStatus.PARTIAL, connected = false))
    }

    @Test fun `the owner's mode colours, fixed`() {
        assertEquals(Color(0xFF0091EA), ModeStageRules.modeColor(DriveMode.NORMAL))
        assertEquals(Color(0xFF7CDB2A), ModeStageRules.modeColor(DriveMode.SPORT))
        assertEquals(Color(0xFFFF2F2F), ModeStageRules.modeColor(DriveMode.TRACK))
        assertEquals(Color(0xFFFF7A00), ModeStageRules.modeColor(DriveMode.DRIFT))
        assertNull(ModeStageRules.modeColor(DriveMode.UNKNOWN))
    }

    @Test fun `presses go forward in the button's order and wrap`() {
        assertEquals(1, ModeStageRules.scrollPresses(DriveMode.NORMAL, DriveMode.SPORT))
        assertEquals(3, ModeStageRules.scrollPresses(DriveMode.NORMAL, DriveMode.DRIFT))
        assertEquals(1, ModeStageRules.scrollPresses(DriveMode.DRIFT, DriveMode.NORMAL))
        assertEquals(2, ModeStageRules.scrollPresses(DriveMode.TRACK, DriveMode.NORMAL))
        assertNull(ModeStageRules.scrollPresses(DriveMode.UNKNOWN, DriveMode.NORMAL))
    }

    @Test fun `estimate - the firmware's presses plus Ford's 4 s`() {
        // Sport → Track: opening press + 1 step = 2 presses (600 ms) + 1 gap (400 ms) + 4,000 ms
        assertEquals(5_000L, ModeStageRules.confirmEstimateMs(DriveMode.SPORT, DriveMode.TRACK))
        // Normal → Drift: 4 presses (1,200) + 3 gaps (1,200) + 4,000
        assertEquals(6_400L, ModeStageRules.confirmEstimateMs(DriveMode.NORMAL, DriveMode.DRIFT))
        // Unknown start: one step's worth
        assertEquals(5_000L, ModeStageRules.confirmEstimateMs(DriveMode.UNKNOWN, DriveMode.TRACK))
    }

    @Test fun `the countdown climbs to just short of the top and holds there - it never says confirmed`() {
        val start = ModeStageRules.countdown(0, 5_000)
        assertEquals(0f, start.fraction, 1e-6f); assertEquals(5f, start.secondsLeft!!, 1e-6f)
        val half = ModeStageRules.countdown(2_500, 5_000)
        assertEquals(ModeStageRules.COUNTDOWN_HOLD / 2f, half.fraction, 1e-6f); assertEquals(2.5f, half.secondsLeft!!, 1e-6f)
        for (late in listOf(5_000L, 9_000L, 60_000L)) {
            val c = ModeStageRules.countdown(late, 5_000)
            assertEquals(ModeStageRules.COUNTDOWN_HOLD, c.fraction, 1e-6f)
            assertNull("past the estimate the badge waits for the car", c.secondsLeft)
        }
        assertTrue(ModeStageRules.COUNTDOWN_HOLD < 1f)
    }

    @Test fun `ESC Off fires at a 1 s hold, not before`() {
        assertFalse(ModeStageRules.holdFires(999))
        assertTrue(ModeStageRules.holdFires(1_000))
        assertEquals(0.5f, ModeStageRules.holdFraction(500), 1e-6f)
        assertEquals(1f, ModeStageRules.holdFraction(4_000), 1e-6f)
    }

    @Test fun `ESC wait shown is EscCommand's own window`() {
        assertEquals(EscCommand.windowMs(EscStatus.ON, EscStatus.OFF), ModeStageRules.escEstimateMs(EscStatus.ON, EscStatus.OFF))
    }

    @Test fun `header ESC word - symbol alone for Normal, Ford's word otherwise, dash unknown`() {
        assertEquals("", ModeStageRules.headerEscWord(EscStatus.ON, true))
        assertEquals("SPORT", ModeStageRules.headerEscWord(EscStatus.PARTIAL, true))
        assertEquals("OFF", ModeStageRules.headerEscWord(EscStatus.OFF, true))
        assertEquals("—", ModeStageRules.headerEscWord(EscStatus.UNRECOGNIZED, true))
        assertEquals("—", ModeStageRules.headerEscWord(EscStatus.OFF, false))
    }

    @Test fun `ESC outcome messages - none on confirm, the car's word when it reports another`() {
        assertNull(ModeStageRules.escOutcomeMessage(EscStatus.OFF, EscCommand.Outcome.Confirmed(1_000)))
        assertEquals("Adapter accepted ESC Off, but the car reports ESC Sport",
            ModeStageRules.escOutcomeMessage(EscStatus.OFF, EscCommand.Outcome.NotConfirmed(EscStatus.PARTIAL, 8_000)))
        assertEquals("ESC state unknown — nothing sent", ModeStageRules.escOutcomeMessage(EscStatus.ON, EscCommand.Outcome.Refused))
        assertEquals("ESC command failed", ModeStageRules.escOutcomeMessage(EscStatus.ON, EscCommand.Outcome.Failed("x")))
    }

    // ── Swipe up to close (StageSwipeUp) ───────────────────────────────────────────────────────────────────────────

    @Test fun `an upward drag the stage did not scroll with closes it once at the threshold`() {
        val swipe = com.openrs.dash.ui.StageSwipeUp(thresholdPx = 100f)
        assertFalse(swipe.drag(consumedY = 0f, availableY = -60f))
        assertTrue("past the threshold", swipe.drag(0f, -50f))
        assertFalse("once per gesture", swipe.drag(0f, -200f))
    }

    @Test fun `a gesture that scrolled the stage never closes it, however far it goes on`() {
        val swipe = com.openrs.dash.ui.StageSwipeUp(100f)
        assertFalse(swipe.drag(consumedY = -40f, availableY = 0f))   // the content moved
        assertFalse("reached the end and kept dragging", swipe.drag(0f, -500f))
        swipe.end()
        assertTrue("the next swipe up, from the end, closes", swipe.drag(0f, -120f))
    }

    @Test fun `a downward drag, or a drag taken back, does not close`() {
        val swipe = com.openrs.dash.ui.StageSwipeUp(100f)
        assertFalse(swipe.drag(0f, 300f))
        assertFalse(swipe.drag(0f, -90f))
        assertFalse(swipe.drag(0f, 60f))     // back down
        assertFalse("90 up, 60 back, 60 up is 90", swipe.drag(0f, -60f))
        assertTrue(swipe.drag(0f, -10f))
    }

    @Test fun `lifting the finger starts over`() {
        val swipe = com.openrs.dash.ui.StageSwipeUp(100f)
        assertFalse(swipe.drag(0f, -90f))
        swipe.end()
        assertFalse(swipe.drag(0f, -90f))
    }
}
