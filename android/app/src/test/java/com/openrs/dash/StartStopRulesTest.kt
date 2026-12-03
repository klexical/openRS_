package com.openrs.dash

import com.openrs.dash.can.CanDecoder
import com.openrs.dash.can.FirmwareFailure
import com.openrs.dash.data.StartStop
import com.openrs.dash.data.VehicleState
import com.openrs.dash.can.StartStopCommand
import com.openrs.dash.data.AutoStopRecord
import com.openrs.dash.ui.StartStopRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The start-stop tile's wording and option rule (#642; the tile's wording is the owner's, #799). */
class StartStopRulesTest {
    private val t = 1_700_000_000_000L
    private val blank = VehicleState(isConnected = true)
    private fun frame(vs: VehicleState, off: Boolean, at: Long) =
        CanDecoder.stampFresh(0x2D8, vs, CanDecoder.decode(0x2D8, byteArrayOf(if (off) 0x80.toByte() else 0), vs)!!, at)

    /**
     * The receipt is stamped at most once a second, so while the car is heard its stamp can be a throttle period plus one
     * frame gap old. On one car, parked, over Bluetooth, 0x2D8 gaps reached 1.1 s with the link up (#748): a 2 s limit
     * read such a moment as "the frames stopped".
     */
    @Test fun `a 1,1 s gap in 0x2D8 right after the stamp throttle keeps the report known (#748)`() {
        val stamped = frame(blank, off = true, at = t)
        val held = frame(stamped, off = true, at = t + 950)                // inside the throttle: the stamp stays at t
        assertEquals(t, held.fieldLastUpdateMs[StartStop.TAG])
        assertEquals("just before the next frame, 1.1 s after the last one", true, StartStop.reported(held, t + 950 + 1_100 - 1))
    }

    @Test fun `the car's start-stop report is its 0x2D8 frame while that frame's stamp is at most FRESH_MS old (#748)`() {
        assertNull("no 0x2D8 on this connection", StartStop.reported(blank, t))
        val first = frame(blank, off = true, at = t)
        assertEquals(true, StartStop.reported(first, t))
        assertEquals(true, StartStop.reported(first, t + StartStop.FRESH_MS))
        assertNull("the frames stopped: a held value is not the car's report", StartStop.reported(first, t + StartStop.FRESH_MS + 1))
        assertEquals("DIAG's raw value is still the held one", true, first.startStop.latched)
        assertNull("the phone's clock stepped back", StartStop.reported(first, t - 1))
        // Frames that keep arriving keep it known: the receipt is stamped again once the 1 s throttle has passed
        val later = frame(frame(first, off = true, at = t + 500), off = false, at = t + 1_500)
        assertEquals(false, StartStop.reported(later, t + 1_500 + StartStop.FRESH_MS))
        assertNull("a value with no receipt", StartStop.reported(blank.copy(startStop = StartStop(latched = true)), t))
    }

    @Test fun `0x2D8 bit 7 set is the switch off, clear is on, no frame is unknown`() {
        assertEquals(false, StartStopRules.switchOn(true))
        assertEquals(true, StartStopRules.switchOn(false))
        assertNull(StartStopRules.switchOn(null))
    }

    @Test fun `both options can be tapped once the car reported, with a command path`() {
        assertTrue(StartStopRules.optionEnabled(latched = false, canControl = true, hasCommandPath = true))
        assertTrue("the reported state saves the choice", StartStopRules.optionEnabled(true, canControl = true, hasCommandPath = true))
        assertFalse("unknown", StartStopRules.optionEnabled(null, canControl = true, hasCommandPath = true))
        assertFalse("view only", StartStopRules.optionEnabled(false, canControl = false, hasCommandPath = true))
        assertFalse("no firmware", StartStopRules.optionEnabled(false, canControl = true, hasCommandPath = false))
    }

    @Test fun `the state line names the switch, never the feature - waiting, then what the car reports`() {
        assertEquals("OFF SENT, WAITING FOR CAR", StartStopRules.switchLine(latched = false, pendingOn = false))
        assertEquals("ON SENT, WAITING FOR CAR", StartStopRules.switchLine(latched = true, pendingOn = true))
        assertEquals("SWITCH OFF", StartStopRules.switchLine(latched = true, pendingOn = null))
        assertEquals("SWITCH ON", StartStopRules.switchLine(latched = false, pendingOn = null))
        assertEquals("WAITING FOR CAR", StartStopRules.switchLine(latched = null, pendingOn = null))
    }

    @Test fun `what was seen is a count, never a verdict`() {
        assertEquals("Engine auto-stop not seen yet on this car", StartStopRules.seenLine(AutoStopRecord.Totals()))
        assertEquals("No engine auto-stop in 1 stop with the switch on. A tune can remove start-stop and leave the switch working.",
            StartStopRules.seenLine(AutoStopRecord.Totals(stops = 1)))
        assertEquals("No engine auto-stop in 12 stops with the switch on. A tune can remove start-stop and leave the switch working.",
            StartStopRules.seenLine(AutoStopRecord.Totals(stops = 12)))
        // One stall restarted in place reads as an auto-stop: the line states what was read, never "seen" (#799 review)
        assertEquals("Engine stopped and restarted 1 time in 40 stops with the switch on. A stall reads the same.",
            StartStopRules.seenLine(AutoStopRecord.Totals(stops = 40, autoStops = 1)))
        assertEquals("Engine stopped and restarted 3 times in 1 stop with the switch on. A stall reads the same.",
            StartStopRules.seenLine(AutoStopRecord.Totals(stops = 1, autoStops = 3)))
        assertEquals("before its standstill has ended", "Engine stopped and restarted 1 time with the switch on. A stall reads the same.",
            StartStopRules.seenLine(AutoStopRecord.Totals(stops = 0, autoStops = 1)))
        for (n in listOf(0, 1, 7)) for (m in listOf(0, 1, 7)) {
            val line = StartStopRules.seenLine(AutoStopRecord.Totals(stops = m, autoStops = n))
            assertFalse("no verdict in \"$line\"", line.contains("seen on this car") || line.contains("✓") || line.contains("works"))
        }
    }

    @Test fun `outcome messages - none on success, the car's state when it didn't flip`() {
        assertNull(StartStopRules.outcomeMessage(false, StartStopCommand.Outcome.Confirmed(400)))
        assertEquals("Car still reports start-stop on",
            StartStopRules.outcomeMessage(false, StartStopCommand.Outcome.NotConfirmed(3_300)))
        assertEquals(FirmwareFailure.LINK_DEFAULTS,
            StartStopRules.outcomeMessage(true, StartStopCommand.Outcome.Failed(FirmwareFailure.LINK_DEFAULTS)))
        assertEquals("Start-stop state unknown — nothing sent",
            StartStopRules.outcomeMessage(true, StartStopCommand.Outcome.Refused))
    }

    @Test fun `unsupported firmware names the firmware it needs`() =
        assertEquals("Needs adapter firmware USB v1.63 / PRO v1.4 or newer",
            StartStopRules.outcomeMessage(true, StartStopCommand.Outcome.Unsupported))

    @Test fun `already in the asked state says the choice is kept`() =
        assertEquals("Start-stop is already off — kept for every drive",
            StartStopRules.outcomeMessage(false, StartStopCommand.Outcome.Already))

    @Test fun `the keep note says the adapter sets the choice each drive`() =
        assertEquals("The adapter sets your choice at the start of every drive", StartStopRules.KEEP_NOTE)
}
