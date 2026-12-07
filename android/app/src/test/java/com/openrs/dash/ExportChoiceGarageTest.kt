package com.openrs.dash

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.SnackbarHostState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.openrs.dash.data.VehicleState
import com.openrs.dash.diagnostics.DiagnosticLogger
import com.openrs.dash.diagnostics.RawLogStore
import com.openrs.dash.ui.EXPORT_LOGS_BUTTON
import com.openrs.dash.ui.ExportChoiceText
import com.openrs.dash.ui.GaragePage
import com.openrs.dash.ui.UserPrefs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import java.io.File
import java.time.Duration
import java.util.zip.ZipFile

/**
 * GARAGE's EXPORT button with the raw log choice (#767), on the production GaragePage and exporter: with an earlier
 * session's raw log kept on the phone the button asks first and exports nothing until EXPORT in the dialog; with
 * nothing to choose it exports at once, as before. The kept session is a made-up one written by [RawLogStore].
 */
@RunWith(RobolectricTestRunner::class)
// GaragePage reads OpenRSDashApp.instance (android-general.md, "Robolectric runs a plain Application")
@Config(qualifiers = "w360dp-h720dp-xxhdpi", application = OpenRSDashApp::class)
class ExportChoiceGarageTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val logs get() = File(app.filesDir, "diagnostics")
    private var controller: ActivityController<ComponentActivity>? = null
    private lateinit var page: ViewGroup

    @Before fun fresh() {
        DiagnosticLogger.dtcScans.newSession()
        DiagnosticLogger.sessionStart("test", 0, prefs = null, logDir = logs)   // this session: no frame, so no raw log of its own
    }

    @After fun tearDown() {
        com.openrs.dash.testing.awaitIoAnswers()
        controller?.pause()?.stop()?.destroy()
        idle(8)
        DiagnosticLogger.sessionEnd()
        logs.deleteRecursively()
    }

    private fun idle(frames: Int) = repeat(frames) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16)) }

    /** Runs the main looper in real time until [done]: the offer and the export are made on a background thread. */
    private fun until(what: String, done: () -> Boolean) {
        repeat(300) { if (done()) return; Thread.sleep(10); idle(4) }
        assertTrue(what, done())
    }

    /** An earlier session's raw log on the phone: [lines] made-up frames. Returns its number. */
    private fun keptSession(lines: Int = 50): Int {
        val s = RawLogStore(File(logs, RawLogStore.DIR), listOf("# made-up header", "# Session started: 1700000000000 ms epoch"))
        repeat(lines) { s.write(it * 1000L, "(%d.000) can0 123#%04X\n".format(it, it), received = true) }
        s.close(lines * 1000L)
        return s.session!!.number
    }

    private fun openGarage() {
        controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().also {
            it.get().setContent {
                Box(Modifier.fillMaxSize()) {
                    GaragePage(debugLines = emptyList(), vs = VehicleState(), p = UserPrefs(), snackbarHostState = SnackbarHostState())
                }
            }
        }
        idle(6)
        page = controller!!.get().findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as ViewGroup
    }

    private fun nodes(root: SemanticsNode): List<SemanticsNode> = listOf(root) + root.children.flatMap { nodes(it) }
    private fun textsOf(n: SemanticsNode) = nodes(n).flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { t -> t.text } }
    private fun pageRoot() = (page.getChildAt(0) as ViewRootForTest).semanticsOwner.unmergedRootSemanticsNode
    private fun tap(root: SemanticsNode, text: String) {
        nodes(root).single { it.config.getOrNull(SemanticsActions.OnClick) != null && text in textsOf(it) }
            .config[SemanticsActions.OnClick].action!!.invoke()
        idle(4)
    }

    /** The choice dialog's own Compose root: a dialog is a window of its own. null while it is not shown. */
    private fun dialog(): SemanticsNode? {
        val wmg = Class.forName("android.view.WindowManagerGlobal").getMethod("getInstance").invoke(null)
        @Suppress("UNCHECKED_CAST")
        val views = (wmg.javaClass.getDeclaredField("mViews").apply { isAccessible = true }.get(wmg) as List<View>).toList()
        fun find(v: View): ViewRootForTest? = v as? ViewRootForTest
            ?: (v as? ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { find(g.getChildAt(it)) } }
        return views.asReversed().filter { it.isAttachedToWindow }.mapNotNull { find(it) }
            .map { it.semanticsOwner.unmergedRootSemanticsNode }.firstOrNull { ExportChoiceText.INTRO in textsOf(it) }
    }

    private fun zips() = logs.listFiles { f -> f.name.startsWith("openrs_diag_") && f.name.endsWith(".zip") }.orEmpty().toList()
    private fun buttonReads(text: String) = text in textsOf(pageRoot())

    @Test fun `with an earlier session kept, EXPORT asks first - CANCEL exports nothing`() {
        keptSession()
        openGarage()
        tap(pageRoot(), EXPORT_LOGS_BUTTON)
        until("the choice is shown") { dialog() != null }
        val said = textsOf(dialog()!!)
        assertTrue("$said", ExportChoiceText.EARLIER in said && "Raw logs in this export: 0 MB" in said)
        assertFalse("this session has no raw log to choose a part of: $said", ExportChoiceText.THIS_SESSION in said)
        assertEquals("nothing is written while the choice is open", emptyList<File>(), zips())
        tap(dialog()!!, ExportChoiceText.CANCEL)
        until("the choice is closed") { dialog() == null }
        com.openrs.dash.testing.awaitIoAnswers()
        assertEquals(emptyList<File>(), zips())
        assertTrue("the button is ready again", buttonReads(EXPORT_LOGS_BUTTON))
    }

    @Test fun `a ticked earlier session is in the ZIP that EXPORT writes`() {
        val n = keptSession()
        openGarage()
        tap(pageRoot(), EXPORT_LOGS_BUTTON)
        until("the choice is shown") { dialog() != null }
        val row = nodes(dialog()!!).single { it.config.getOrNull(SemanticsProperties.ToggleableState) != null }
        row.config[SemanticsActions.OnClick].action!!.invoke(); idle(4)
        tap(dialog()!!, ExportChoiceText.EXPORT)
        until("the ZIP is written and the button is ready again") { zips().size == 1 && dialog() == null && buttonReads(EXPORT_LOGS_BUTTON) }
        val names = ZipFile(zips().single()).use { z -> z.entries().asSequence().map { it.name }.toList() }
        assertEquals("$names", 1, names.count { it.startsWith("slcan_log_") && it.endsWith("_s$n.log") })
    }

    /** As before the choice: one tap, one ZIP. */
    @Test fun `with nothing to choose, EXPORT exports at once`() {
        openGarage()
        tap(pageRoot(), EXPORT_LOGS_BUTTON)
        until("the ZIP is written and the button is ready again") { zips().size == 1 && buttonReads(EXPORT_LOGS_BUTTON) }
        assertEquals(null, dialog())
    }
}
