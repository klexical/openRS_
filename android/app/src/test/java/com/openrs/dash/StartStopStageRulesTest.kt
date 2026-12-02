package com.openrs.dash

import com.openrs.dash.can.CanDecoder
import com.openrs.dash.can.FirmwareFailure
import com.openrs.dash.data.StartStop
import com.openrs.dash.data.VehicleState
import com.openrs.dash.can.StartStopCommand
import com.openrs.dash.ui.ModeStageRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Mode stage's start-stop wording and chip rule (#642, the owner's approved wording). */
class StartStopStageRulesTest {
    @Test fun `the car's start-stop report is its 0x2D8 frame while that frame is at most 2 s old (#748)`() {
        val t = 1_700_000_000_000L
        val blank = VehicleState(isConnected = true)
        fun frame(vs: VehicleState, off: Boolean, at: Long) =
            CanDecoder.stampFresh(0x2D8, vs, CanDecoder.decode(0x2D8, byteArrayOf(if (off) 0x80.toByte() else 0), vs)!!, at)
        assertNull("no 0x2D8 on this connection", StartStop.reported(blank, t))
        val first = frame(blank, off = true, at = t)
        assertEquals(true, StartStop.reported(first, t))
        assertEquals(true, StartStop.reported(first, t + StartStop.FRESH_MS))
        assertNull("the frames stopped: a held value is not the car's report", StartStop.reported(first, t + StartStop.FRESH_MS + 1))
        assertEquals("DIAG's raw value is still the held one", true, first.startStop.latched)
        assertNull("the phone's clock stepped back", StartStop.reported(first, t - 1))
        // Frames that keep arriving keep it known: the receipt is stamped again once the 1 s throttle has passed
        val later = frame(frame(first, off = true, at = t + 500), off = false, at = t + 1_500)
        assertEquals(false, StartStop.reported(later, t + 3_000))
        assertNull("a value with no receipt", StartStop.reported(blank.copy(startStop = StartStop(latched = true)), t))
    }

    @Test fun `0x2D8 bit 7 set is start-stop off, clear is on, no frame is unknown`() {
        assertEquals(false, ModeStageRules.startStopOn(true))
        assertEquals(true, ModeStageRules.startStopOn(false))
        assertNull(ModeStageRules.startStopOn(null))
    }

    @Test fun `both chips can be tapped once the car reported, with a command path`() {
        assertTrue(ModeStageRules.startStopChipEnabled(latched = false, canControl = true, hasCommandPath = true))
        assertTrue("the reported state saves the choice", ModeStageRules.startStopChipEnabled(true, canControl = true, hasCommandPath = true))
        assertFalse("unknown", ModeStageRules.startStopChipEnabled(null, canControl = true, hasCommandPath = true))
        assertFalse("view only", ModeStageRules.startStopChipEnabled(false, canControl = false, hasCommandPath = true))
        assertFalse("no firmware", ModeStageRules.startStopChipEnabled(false, canControl = true, hasCommandPath = false))
    }

    @Test fun `the line under the row - waiting, then what the car reports`() {
        assertEquals("Start-stop off sent. Waiting for the car", ModeStageRules.startStopLine(latched = false, pendingOn = false))
        assertEquals("Car reports start-stop off", ModeStageRules.startStopLine(latched = true, pendingOn = null))
        assertEquals("Car reports start-stop on", ModeStageRules.startStopLine(latched = false, pendingOn = null))
        assertNull(ModeStageRules.startStopLine(latched = null, pendingOn = null))
    }

    @Test fun `outcome messages - none on success, the car's state when it didn't flip`() {
        assertNull(ModeStageRules.startStopOutcomeMessage(false, StartStopCommand.Outcome.Confirmed(400)))
        assertEquals("Car still reports start-stop on",
            ModeStageRules.startStopOutcomeMessage(false, StartStopCommand.Outcome.NotConfirmed(3_300)))
        assertEquals(FirmwareFailure.LINK_DEFAULTS,
            ModeStageRules.startStopOutcomeMessage(true, StartStopCommand.Outcome.Failed(FirmwareFailure.LINK_DEFAULTS)))
        assertEquals("Start-stop state unknown — nothing sent",
            ModeStageRules.startStopOutcomeMessage(true, StartStopCommand.Outcome.Refused))
    }

    @Test fun `unsupported firmware names the firmware it needs`() =
        assertEquals("Needs adapter firmware USB v1.63 / PRO v1.4 or newer",
            ModeStageRules.startStopOutcomeMessage(true, StartStopCommand.Outcome.Unsupported))

    @Test fun `already in the asked state says the choice is kept`() =
        assertEquals("Start-stop is already off — kept for every drive",
            ModeStageRules.startStopOutcomeMessage(false, StartStopCommand.Outcome.Already))

    @Test fun `the keep note says the adapter keeps the choice`() =
        assertEquals("The adapter keeps your choice and sets it at the start of every drive", ModeStageRules.START_STOP_KEEP_NOTE)

    @Test fun `the tune note says what it is`() =
        assertEquals("With start-stop tuned out, this may only change the button light", ModeStageRules.START_STOP_TUNE_NOTE)
}
