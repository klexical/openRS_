package com.openrs.dash

import com.openrs.dash.data.DrivePhase
import com.openrs.dash.data.DriveState
import com.openrs.dash.data.VehicleState
import com.openrs.dash.ui.UserPrefs
import com.openrs.dash.ui.trip.TripPage
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * #772 (UI review item 5): while the app was connected or recording, TRIP's lower panel showed only the live readings and
 * START / STOP, so a drive just saved could not be opened without disconnecting. The production [TripPage], connected:
 * a LIVE | HISTORY switch heads the panel, LIVE first; HISTORY shows the drive history, LIVE brings the readings back.
 * Disconnected and not recording there is nothing live to show: the history alone, no switch.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w360dp-h720dp-xxhdpi", application = OpenRSDashApp::class)
class TripLiveHistorySwitchTest {

    private val connected = VehicleState(isConnected = true, speedKph = 0.0, rpm = 900.0)

    @Test fun `connected, the panel opens on LIVE and HISTORY reaches the saved drives`() =
        TripUiProbe.with({ TripPage(DriveState(), connected, UserPrefs(), settled = false) }) {
            val start = allTexts()
            assertTrue("LIVE first: START is shown: $start", "START" in start)
            assertFalse("LIVE first: the history is not: $start", "DRIVE HISTORY" in start)
            assertTrue("a HISTORY choice is on screen: $start", nodeWithText("HISTORY") != null)
            tap("HISTORY")
            val history = allTexts()
            assertTrue("HISTORY shows the drive history: $history", "DRIVE HISTORY" in history)
            assertFalse("HISTORY hides START: $history", "START" in history)
            tap("LIVE")
            val back = allTexts()
            assertTrue("LIVE brings START back: $back", "START" in back)
        }

    @Test fun `while a drive records, HISTORY still reaches the history and the switch keeps STOP one tap away`() =
        TripUiProbe.with({
            TripPage(DriveState(phase = DrivePhase.RECORDING, startTime = 1L, driveId = 7), connected, UserPrefs(), settled = false)
        }) {
            assertTrue("STOP on LIVE: ${allTexts()}", "STOP" in allTexts())
            tap("HISTORY")
            assertTrue("DRIVE HISTORY: ${allTexts()}", "DRIVE HISTORY" in allTexts())
            tap("LIVE")
            assertTrue("STOP is back: ${allTexts()}", "STOP" in allTexts())
        }

    @Test fun `disconnected and idle, TRIP shows the history with no switch`() =
        TripUiProbe.with({ TripPage(DriveState(), VehicleState(), UserPrefs(), settled = false) }) {
            val t = allTexts()
            assertTrue("the history: $t", "DRIVE HISTORY" in t)
            assertFalse("no LIVE choice: $t", "LIVE" in t)
        }
}
