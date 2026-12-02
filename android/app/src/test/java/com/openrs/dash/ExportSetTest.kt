package com.openrs.dash

import android.os.Looper
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.openrs.dash.data.DriveEntity
import com.openrs.dash.diagnostics.ExportComponent
import com.openrs.dash.diagnostics.ExportSet
import com.openrs.dash.ui.UserPrefs
import com.openrs.dash.ui.trip.ExportOptionsContent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import java.time.Duration

/**
 * TRIP's export of one drive asks for one of three sets (#708): what each set puts in the ZIP is [ExportSet]'s rule, and
 * the production sheet content opens on "A drive" (the owner's choice) and hands that rule's files to the export.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w411dp-h914dp-xxhdpi")
class ExportSetTest {

    private val driveFiles = setOf(
        ExportComponent.DRIVE_CSV, ExportComponent.DRIVE_GPX, ExportComponent.SUMMARY, ExportComponent.PROFILE_JSON
    )
    private val carFiles = setOf(ExportComponent.DIAGNOSTICS, ExportComponent.SLCAN_LOG, ExportComponent.DTC_REPORT)
    private val lapFiles = setOf(ExportComponent.RACECHRONO_CSV, ExportComponent.TRACKADDICT_CSV)

    @Test fun `each set holds its files and every export file belongs to a set`() {
        assertEquals(driveFiles, ExportSet.DRIVE.components(lapTimerFormats = false))
        assertEquals(carFiles, ExportSet.CAR_CHECK.components(lapTimerFormats = false))
        assertEquals(driveFiles + carFiles, ExportSet.EVERYTHING.components(lapTimerFormats = false))
        assertEquals("a new export file must join a set", ExportComponent.entries.toSet(), driveFiles + carFiles + lapFiles)
    }

    @Test fun `lap-timer formats join only a set that holds the drive`() {
        assertEquals(driveFiles + lapFiles, ExportSet.DRIVE.components(lapTimerFormats = true))
        assertEquals(ExportComponent.entries.toSet(), ExportSet.EVERYTHING.components(lapTimerFormats = true))
        assertEquals(carFiles, ExportSet.CAR_CHECK.components(lapTimerFormats = true))
    }

    // ── the production sheet content ─────────────────────────────────────────

    private var exported: Set<ExportComponent>? = null

    private fun compose(): Pair<ActivityController<ComponentActivity>, () -> SemanticsNode> {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        activity.setContent {
            ExportOptionsContent(
                drive = DriveEntity(id = 1, startTime = 0, endTime = 60_000),
                onExport = { exported = it }, onDismiss = {}, prefs = UserPrefs()
            )
        }
        idleFrames(6)
        val compose = activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as ViewGroup
        return controller to { (compose.getChildAt(0) as ViewRootForTest).semanticsOwner.rootSemanticsNode }
    }

    private fun idleFrames(n: Int) = repeat(n) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16)) }

    private fun SemanticsNode.all(): List<SemanticsNode> = listOf(this) + children.flatMap { it.all() }
    private fun SemanticsNode.texts() = config.getOrNull(SemanticsProperties.Text)?.map { it.text }.orEmpty()
    private fun find(root: SemanticsNode, text: String) =
        root.all().first { n -> n.config.contains(SemanticsActions.OnClick) && n.texts().any { it == text } }
    private fun press(root: () -> SemanticsNode, text: String) {
        find(root(), text).config[SemanticsActions.OnClick].action!!.invoke()
        idleFrames(4)
    }

    private fun run(body: (root: () -> SemanticsNode) -> Unit) {
        val (controller, root) = compose()
        try { body(root) } finally { controller.pause().stop().destroy(); idleFrames(8) }
    }

    @Test fun `the sheet opens on A drive and exports the drive's files only`() = run { root ->
        val said = root().all().flatMap { it.texts() }
        assertTrue("the sheet's title: $said", ExportSet.SHEET_TITLE in said)
        for (set in ExportSet.entries) assertTrue("${set.title}: $said", set.title in said && set.detail in said)
        assertEquals(true, find(root(), "A drive").config[SemanticsProperties.Selected])
        press(root, ExportSet.EXPORT_BUTTON)
        assertEquals(driveFiles, exported)
    }

    @Test fun `picking Everything with lap-timer formats exports every file`() = run { root ->
        press(root, "Everything")
        press(root, ExportSet.LAP_TIMER_TITLE)
        press(root, ExportSet.EXPORT_BUTTON)
        assertEquals(ExportComponent.entries.toSet(), exported)
    }

    @Test fun `Car check drops a lap-timer choice made before it`() = run { root ->
        press(root, ExportSet.LAP_TIMER_TITLE)
        press(root, "Car check")
        press(root, ExportSet.EXPORT_BUTTON)
        assertEquals(carFiles, exported)
    }
}
