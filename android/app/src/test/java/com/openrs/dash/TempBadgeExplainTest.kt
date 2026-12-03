package com.openrs.dash

import android.os.Looper
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.openrs.dash.data.DriveEntity
import com.openrs.dash.data.DriveThermalReview
import com.openrs.dash.data.DriveThermalTracker
import com.openrs.dash.data.VehicleState
import com.openrs.dash.ui.ThermalProfile
import com.openrs.dash.ui.UserPrefs
import com.openrs.dash.ui.sample
import com.openrs.dash.ui.trip.SwipeDriveCard
import com.openrs.dash.ui.trip.TEMP_BADGE_EXPLAINED
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowChoreographer
import java.time.Duration

/**
 * #796, from the UI review (item 23, the owner's wording): a drive card's TEMP badge says what it means when tapped, in
 * one sentence under the title, and a second tap hides it. The owner asked that the badge follow the user's own limits:
 * the recorder saves the limits of the profile in effect (Custom included) with the drive, and the badge judges by those.
 * The production [SwipeDriveCard] and the recorder's own [DriveThermalTracker.sample]. Teardown as the Compose rule in
 * `.claude/rules/android-general.md` says.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w411dp-h914dp-xxhdpi", application = OpenRSDashApp::class)
class TempBadgeExplainTest {

    private fun idle(frames: Int) = repeat(frames) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16)) }
    private fun nodes(n: SemanticsNode): List<SemanticsNode> = listOf(n) + n.children.flatMap { nodes(it) }
    private fun texts(n: SemanticsNode) = nodes(n).flatMap { m -> m.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } }

    /** A drive whose oil reached [oilC], recorded under [prefs]' thermal profile by the recorder's own sample. */
    private fun recorded(oilC: Double, prefs: UserPrefs): String {
        val now = System.currentTimeMillis()
        val vs = VehicleState(isConnected = true, oilTempC = oilC, coolantTempC = 88.0,
            fieldLastUpdateMs = mapOf("oilTempC" to now, "coolantTempC" to now)).carValuesCurrent(now)
        return DriveThermalTracker().apply { sample(vs, prefs, now) }.toJson()!!
    }

    @Test fun `the flag follows the user's own limits - a Custom profile's critical, saved with the drive`() {
        val custom = UserPrefs(tempPreset = "custom", customThermal = ThermalProfile.STREET.copy(oilCritC = 110.0))
        // 106 °C: over 95 % of the Custom 110 °C (104.5), under 95 % of STREET's 130 °C (123.5)
        assertTrue("Custom critical 110 °C flags 106 °C", DriveThermalReview.from(recorded(106.0, custom)).flagged)
        assertFalse("STREET critical 130 °C does not", DriveThermalReview.from(recorded(106.0, UserPrefs(tempPreset = "street"))).flagged)
    }

    /** Composes the card for [drive]; [body] gets the card's semantics root and a tap on the node showing a text. */
    private fun card(drive: DriveEntity, body: (root: () -> SemanticsNode, tap: (String) -> Unit) -> Unit) {
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        activity.setContent {
            Box(Modifier.fillMaxWidth()) {
                SwipeDriveCard(drive = drive, prefs = UserPrefs(), isSelected = false, onClick = {}, onSummary = {},
                    onExport = {}, onDelete = {}, onRename = {})
            }
        }
        idle(6)
        try {
            val root = {
                val compose = activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as ViewGroup
                (compose.getChildAt(0) as ViewRootForTest).semanticsOwner.unmergedRootSemanticsNode
            }
            val tap = { text: String ->
                var n: SemanticsNode? = nodes(root()).first { m -> m.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == text } }
                while (n != null && !n.config.contains(SemanticsActions.OnClick)) n = n.parent
                n!!.config[SemanticsActions.OnClick].action!!.invoke()
                idle(10)
            }
            body(root, tap)
        } finally {
            controller.pause().stop().destroy()
            idle(8)
        }
    }

    @Test fun `tapping TEMP shows the sentence, tapping again hides it`() {
        val drive = DriveEntity(startTime = 1_000_000L, endTime = 2_000_000L, name = "Test drive",
            thermalPeaksJson = recorded(126.0, UserPrefs(tempPreset = "street")))   // 126 °C ≥ 123.5: flagged
        card(drive) { root, tap ->
            assertFalse("hidden at first", TEMP_BADGE_EXPLAINED in texts(root()))
            val badge = nodes(root()).first { n -> n.config.getOrNull(SemanticsActions.OnClick) != null &&
                n.config.getOrNull(SemanticsActions.OnClick)?.label == "What TEMP means" }
            assertEquals(listOf("TEMP"), texts(badge))
            tap("TEMP")
            assertTrue("shown after a tap", TEMP_BADGE_EXPLAINED in texts(root()))
            tap("TEMP")
            assertFalse("hidden after a second tap", TEMP_BADGE_EXPLAINED in texts(root()))
        }
    }

    @Test fun `a drive without the flag has no TEMP badge and no sentence`() {
        val drive = DriveEntity(startTime = 1_000_000L, endTime = 2_000_000L, name = "Test drive",
            thermalPeaksJson = recorded(100.0, UserPrefs(tempPreset = "street")))
        card(drive) { root, _ ->
            val shown = texts(root())
            assertFalse("no badge", "TEMP" in shown)
            assertFalse("no sentence", TEMP_BADGE_EXPLAINED in shown)
        }
    }
}
