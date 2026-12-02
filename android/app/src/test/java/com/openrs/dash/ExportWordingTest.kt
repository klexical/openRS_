package com.openrs.dash

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.openrs.dash.data.DriveEntity
import com.openrs.dash.ui.UserPrefs
import com.openrs.dash.ui.trip.DriveSummarySheet
import com.openrs.dash.ui.trip.SwipeDriveCard
import org.junit.Assert.assertEquals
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
 * #770 (UI review item 19): one action, one name. TRIP's drive card and the drive summary called their export button
 * SHARE; both now say EXPORT (the owner's wording). The export sheet itself keeps its EXPORT LOGS heading and button,
 * the name GARAGE's "Export logs" card uses (#708). The production card and sheet, read by what they show in every
 * window (a sheet is a window of its own); the drive is synthetic.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w411dp-h914dp-xxhdpi", application = OpenRSDashApp::class)
class ExportWordingTest {

    private val drive = DriveEntity(id = 1L, startTime = 1_000_000L, endTime = 2_000_000L, name = "Sample", distanceKm = 20.0)

    private fun idle(frames: Int) = repeat(frames) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16)) }

    private fun nodes(n: SemanticsNode): List<SemanticsNode> = listOf(n) + n.children.flatMap { nodes(it) }

    private fun roots(): List<SemanticsNode> {
        val wmg = Class.forName("android.view.WindowManagerGlobal").getMethod("getInstance").invoke(null)
        @Suppress("UNCHECKED_CAST")
        val views = (wmg.javaClass.getDeclaredField("mViews").apply { isAccessible = true }.get(wmg) as List<View>).toList()
        fun find(v: View): ViewRootForTest? = v as? ViewRootForTest
            ?: (v as? ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { find(g.getChildAt(it)) } }
        return views.filter { it.isAttachedToWindow }.mapNotNull { find(it) }.map { it.semanticsOwner.unmergedRootSemanticsNode }
    }

    /** Every text of every window while [content] is shown, after [act] ran on them. */
    private fun shown(act: (List<SemanticsNode>) -> Unit = {}, content: @Composable () -> Unit): List<String> {
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        controller.get().setContent { Box(Modifier.fillMaxSize()) { content() } }
        idle(30)
        act(roots())
        idle(10)
        val out = roots().flatMap { r -> nodes(r).flatMap { n -> n.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } } }
        controller.pause().stop().destroy()
        idle(8)
        return out
    }

    @Test fun `the drive card's export button says EXPORT and opens the export`() {
        var exports = 0
        val said = shown(act = { roots ->
            var n: SemanticsNode? = roots.flatMap { nodes(it) }.first { m ->
                m.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "EXPORT" } }
            while (n != null && !n.config.contains(SemanticsActions.OnClick)) n = n.parent
            n!!.config[SemanticsActions.OnClick].action!!.invoke()
        }) {
            SwipeDriveCard(drive = drive, prefs = UserPrefs(), isSelected = true, onClick = {}, onSummary = {},
                onExport = { exports++ }, onDelete = {}, onRename = {})
        }
        assertTrue("no SHARE on the card: $said", "SHARE" !in said)
        assertEquals("EXPORT opened the export once", 1, exports)
    }

    @Test fun `the drive summary's export button says EXPORT`() {
        val said = shown { DriveSummarySheet(drive = drive, prefs = UserPrefs(), onShare = {}, onDismiss = {}, trendDrives = emptyList()) }
        assertTrue("EXPORT on the summary: $said", "EXPORT" in said)
        assertTrue("no SHARE on the summary: $said", "SHARE" !in said)
    }
}
