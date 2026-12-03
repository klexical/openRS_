package com.openrs.dash

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.openrs.dash.data.DriveState
import com.openrs.dash.data.VehicleState
import com.openrs.dash.demo.TripPreview
import com.openrs.dash.ui.UserPrefs
import com.openrs.dash.ui.trip.TripPage
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * #772 (UI review item 6, the owner's choice of a confirmation over a hold): STOP sat beside PAUSE and ended and saved the
 * drive on one tap. The production [TripPage] in the debug preview's recording state, whose STOP moves the preview to
 * SUMMARY exactly where the real page calls the recorder's stopDrive(): STOP now only asks. KEEP RECORDING (first, and
 * holding the focus) and Back keep the drive; only STOP & SAVE ends it. Both are 48 dp touch targets, as in the delete dialog.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w360dp-h720dp-xxhdpi", application = OpenRSDashApp::class)
class TripStopConfirmTest {

    private val connected = VehicleState(isConnected = true, speedKph = 60.0, rpm = 2500.0)

    @After fun tearDown() { TripPreview.set(null) }

    private fun recording(block: TripUiProbe.() -> Unit) {
        TripPreview.set(TripPreview.Mode.RECORDING)
        TripUiProbe.with({ TripPage(DriveState(), connected, UserPrefs(), settled = false) }, block)
    }

    @Test fun `STOP asks first and KEEP RECORDING keeps the drive`() = recording {
        tap("STOP")
        assertEquals("one tap on STOP must not end the drive", TripPreview.Mode.RECORDING, TripPreview.mode.value)
        val dialog = windowWith("KEEP RECORDING")
        assertNotNull("STOP shows the confirmation: ${allTexts()}", dialog)
        assertTrue("it names the destructive choice: ${texts(dialog!!)}", "STOP & SAVE" in texts(dialog))
        tap("KEEP RECORDING")
        assertEquals(TripPreview.Mode.RECORDING, TripPreview.mode.value)
        assertNull("the dialog closes", windowWith("KEEP RECORDING"))
    }

    @Test fun `only STOP & SAVE ends the drive`() = recording {
        tap("STOP")
        tap("STOP & SAVE")
        assertEquals(TripPreview.Mode.SUMMARY, TripPreview.mode.value)
    }

    @Test fun `the safe choice comes first, holds the focus, and both buttons are 48 dp targets`() = recording {
        tap("STOP")
        val dialog = windowWith("KEEP RECORDING")!!
        val keep = clickable(nodes(dialog).first { textOf(it) == "KEEP RECORDING" })!!
        val stop = clickable(nodes(dialog).first { textOf(it) == "STOP & SAVE" })!!
        val order = nodes(dialog).filter { it.id == keep.id || it.id == stop.id }.map { it.id }
        assertEquals("KEEP RECORDING comes before STOP & SAVE (TalkBack reads it first)", listOf(keep.id, stop.id), order)
        assertEquals("KEEP RECORDING has the focus", true, keep.config.getOrNull(SemanticsProperties.Focused))
        for (b in listOf(keep, stop)) assertTrue("buttons at least 48 dp tall: ${b.size.height / density} dp",
            b.size.height / density >= 47.5f)
    }
}
