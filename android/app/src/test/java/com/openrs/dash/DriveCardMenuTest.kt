package com.openrs.dash

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.Modifier
import com.openrs.dash.data.DriveEntity
import com.openrs.dash.ui.UserPrefs
import com.openrs.dash.ui.trip.DELETE_TRIP_CONFIRM
import com.openrs.dash.ui.trip.DELETE_TRIP_TEXT
import com.openrs.dash.ui.trip.SwipeDriveCard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * #772 (UI review item 18): a drive's actions appeared only after a tap on its card, delete was a swipe and multi-select a
 * long press, and nothing on the card said so. The production [SwipeDriveCard], not selected: a visible "Drive actions"
 * button opens one menu with every action (summary, export, rename, replay, compare, the tags, delete); each item calls
 * the card's own callback, the tags toggle in place, and DELETE asks with the same confirmation as the swipe. A drive
 * still recording offers no DELETE.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w360dp-h720dp-xxhdpi", application = OpenRSDashApp::class)
class DriveCardMenuTest {

    private val drive = DriveEntity(id = 5, startTime = 1_000_000L, endTime = 2_800_000L, name = "Test drive", distanceKm = 20.0,
        hasGps = true, maxSpeedKph = 104.0, peakRpm = 4800)

    private val calls = mutableListOf<String>()

    private fun card(d: DriveEntity, block: TripUiProbe.() -> Unit) = TripUiProbe.with({
        Box(Modifier.fillMaxWidth()) {
            SwipeDriveCard(
                drive = d, prefs = UserPrefs(), isSelected = false, onClick = { calls += "select" },
                onSummary = { calls += "summary" }, onExport = { calls += "export" }, onDelete = { calls += "delete" },
                onRename = { calls += "rename" }, onTagsChanged = { calls += "tags:$it" }, onReplay = { calls += "replay" },
                onCompare = { calls += "compare" },
            )
        }
    }, block)

    private fun TripUiProbe.openMenu() {
        val button = byDescription("Drive actions")
        assertEquals("one visible Drive actions button on the card", 1, button.size)
        tapNode(button.single())
    }

    @Test fun `the menu holds every action and each calls the card's own`() = card(drive) {
        openMenu()
        val menu = windowWith("EXPORT")!!
        val items = texts(menu)
        for (a in listOf("SUMMARY", "EXPORT", "RENAME", "REPLAY", "COMPARE", "TRACK", "COMMUTE", "CRUISE", "SPIRITED", "RAIN", "DELETE"))
            assertTrue("the menu offers $a: $items", a in items)
        for ((item, call) in listOf("SUMMARY" to "summary", "EXPORT" to "export", "RENAME" to "rename",
                                    "REPLAY" to "replay", "COMPARE" to "compare")) {
            calls.clear()
            tap(item)
            assertEquals(item, listOf(call), calls)
            assertTrue("the menu closes after $item", windowWith("COMPARE") == null)
            openMenu()
        }
    }

    @Test fun `a tag toggles in place and the menu stays open`() = card(drive) {
        openMenu()
        tap("TRACK")
        assertEquals(listOf("tags:TRACK"), calls)
        assertTrue("still open for the next tag", windowWith("SPIRITED") != null)
    }

    @Test fun `DELETE asks first, as the swipe does`() = card(drive) {
        openMenu()
        tap("DELETE")
        assertTrue("nothing deleted yet", "delete" !in calls)
        tap(DELETE_TRIP_CONFIRM, windowWith(DELETE_TRIP_TEXT))
        assertEquals(listOf("delete"), calls)
    }

    @Test fun `a drive still recording offers no DELETE`() = card(drive.copy(endTime = 0L)) {
        openMenu()
        val items = texts(windowWith("EXPORT")!!)
        assertFalse("no DELETE for the open drive: $items", "DELETE" in items)
        assertFalse("no SUMMARY before it ends: $items", "SUMMARY" in items)
    }
}
