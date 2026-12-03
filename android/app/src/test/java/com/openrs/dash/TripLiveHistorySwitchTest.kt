package com.openrs.dash

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.test.core.app.ApplicationProvider
import com.openrs.dash.data.DriveDatabase
import com.openrs.dash.data.DriveEntity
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

    /**
     * A drive picked in HISTORY while another records belongs to HISTORY: when the panel goes back to LIVE on its own (the
     * recording ends), the pick is dropped with it, so LIVE's map never shows a saved drive's route and HISTORY opens
     * with no card picked. (Review of #783: only a tap on LIVE used to drop it.)
     */
    @Test fun `a drive picked in HISTORY is dropped when the panel returns to LIVE on its own`() {
        val dao = DriveDatabase.getInstance(ApplicationProvider.getApplicationContext()).driveDao()
        java.util.concurrent.Executors.newSingleThreadExecutor().submit {   // Room refuses the main thread
            dao.insertDrive(DriveEntity(startTime = 1_000_000L, endTime = 2_800_000L, name = "Saved drive", distanceKm = 20.0,
                hasGps = true, maxSpeedKph = 100.0))
        }.get()
        var drive by mutableStateOf(DriveState(phase = DrivePhase.RECORDING, startTime = 1L, driveId = 7))
        TripUiProbe.with({ TripPage(drive, connected, UserPrefs(), settled = false) }) {
            tap("HISTORY")
            tapNode(nodeWithText("DIST")!!)         // the card itself: picks the drive (the selected card shows REPLAY)
            assertTrue("the drive is picked: ${allTexts()}", "REPLAY" in allTexts())
            drive = DriveState()                    // the recording ends (auto-record's stop): the panel goes back to LIVE
            settle()
            assertTrue("back on LIVE: ${allTexts()}", "START" in allTexts())
            tap("HISTORY")
            assertFalse("the pick was dropped with the return to LIVE: ${allTexts()}", "REPLAY" in allTexts())
        }
    }
}
