package com.openrs.dash

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.openrs.dash.ui.Accent
import com.openrs.dash.ui.AppSettings
import com.openrs.dash.ui.Bg
import com.openrs.dash.ui.LogSettingsText
import com.openrs.dash.ui.SettingsDialog
import com.openrs.dash.ui.Surf
import com.openrs.dash.ui.UserPrefsStore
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
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowChoreographer
import java.io.File
import java.io.RandomAccessFile
import java.time.Duration

/**
 * Settings → DIAGNOSTICS → "Data & logs" (#767) in the production [SettingsDialog] at 360 dp: the two limits are staged
 * and SAVE stores them, the section says what the saved logs take, and "Clear saved logs" asks before it deletes.
 * The files are made-up ones of a chosen size in the test's own files folder.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w360dp-h720dp-xxhdpi")
class DataAndLogsSettingsTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val logs get() = File(ctx.filesDir, "diagnostics")
    private var controller: ActivityController<ComponentActivity>? = null

    @Before fun files() {
        logs.mkdirs()
        RandomAccessFile(File(logs, "openrs_diag_20260101_000000.zip"), "rw").use { it.setLength(3L * 1024 * 1024) }
    }

    @After fun tearDown() {
        controller?.pause()?.stop()?.destroy()
        idle(8)
        UserPrefsStore.resetForTest()
        ctx.getSharedPreferences("openrs_settings", 0).edit().clear().commit()
        logs.deleteRecursively()
        idle(8)
    }

    private fun idle(frames: Int) = repeat(frames) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16)) }

    /** Turns the main looper until [done], for work that finishes on a background thread (the usage read, the clear). */
    private fun until(what: String, done: () -> Boolean) {
        repeat(200) { if (done()) return; Thread.sleep(10); idle(4); relayout() }
        assertTrue(what, done())
    }

    private fun windows(): List<View> {
        val wmg = Class.forName("android.view.WindowManagerGlobal").getMethod("getInstance").invoke(null)
        @Suppress("UNCHECKED_CAST")
        return (wmg.javaClass.getDeclaredField("mViews").apply { isAccessible = true }.get(wmg) as List<View>).toList()
    }

    /** The Settings dialog's own Compose root: a dialog is a window of its own, and other classes can leave windows behind. */
    private fun findDialog(): ViewRootForTest? {
        fun find(v: View): ViewRootForTest? = v as? ViewRootForTest
            ?: (v as? ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { find(g.getChildAt(it)) } }
        return windows().asReversed().filter { it.isAttachedToWindow }.mapNotNull { find(it) }.firstOrNull { root ->
            nodes(root.semanticsOwner.unmergedRootSemanticsNode).any { textOf(it) == "Search settings…" }
        }
    }

    private fun dialogView(): ViewRootForTest {
        repeat(100) { findDialog()?.let { return it }; idle(5) }
        return findDialog() ?: error("Settings dialog not shown")
    }

    /** Lays the dialog out again: a click recomposes it, but the dialog window gets no traversal of its own here. */
    private fun relayout() {
        val v = dialogView() as View
        v.requestLayout()
        v.rootView.measure(View.MeasureSpec.makeMeasureSpec(v.rootView.width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(v.rootView.height, View.MeasureSpec.EXACTLY))
        v.rootView.layout(v.rootView.left, v.rootView.top, v.rootView.right, v.rootView.bottom)
    }

    private fun nodes(root: SemanticsNode): List<SemanticsNode> = listOf(root) + root.children.flatMap { nodes(it) }
    private fun textOf(n: SemanticsNode): String? = n.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }
        ?: n.children.firstNotNullOfOrNull { textOf(it) }
    private fun texts(): List<String> = nodes(dialogView().semanticsOwner.unmergedRootSemanticsNode)
        .mapNotNull { it.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { t -> t.text } }
    private fun selected(text: String): Boolean = nodes(dialogView().semanticsOwner.unmergedRootSemanticsNode)
        .any { it.config.getOrNull(SemanticsProperties.Selected) == true && textOf(it) == text }

    private fun click(what: String, match: (SemanticsNode) -> Boolean = { textOf(it) == what }) {
        val n = nodes(dialogView().semanticsOwner.unmergedRootSemanticsNode)
            .firstOrNull { it.config.getOrNull(SemanticsActions.OnClick) != null && match(it) } ?: error("nothing to tap: $what")
        n.config[SemanticsActions.OnClick].action!!.invoke()
        idle(40); relayout(); idle(4)
    }

    private var dismissed = 0

    private fun openSection() {
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().also {
            it.get().setContent {
                MaterialTheme(colorScheme = darkColorScheme(background = Bg, surface = Surf, primary = Accent)) {
                    SettingsDialog(onDismiss = { dismissed++ })
                }
            }
        }
        idle(20)
        click("DIAGNOSTICS") { textOf(it)?.startsWith("DIAGNOSTICS") == true }
    }

    @Test fun `the section shows the defaults, what the logs take and what logs are`() {
        openSection()
        assertTrue(LogSettingsText.SECTION in texts())
        assertTrue(selected("30 days")); assertTrue(selected("1 GB"))
        until("the usage line") { "Using 3 MB of 1 GB" in texts() }
        assertTrue(LogSettingsText.COVERS in texts())
        click("2 GB")
        assertTrue("the limit in the line is the staged one", "Using 3 MB of 2 GB" in texts())
    }

    /** Before: the usage line, the note, the question and its buttons stood line on line, and the question read as the note's last sentence. */
    @Test fun `the usage line, the note and the clear question stand apart`() {
        openSection()
        until("the usage line") { "Using 3 MB of 1 GB" in texts() }
        val gap = 6 * 3                                              // 6 dp at xxhdpi
        fun node(text: String) = nodes(dialogView().semanticsOwner.unmergedRootSemanticsNode)
            .first { it.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { t -> t.text } == text }
        fun top(text: String) = node(text).positionInRoot.y
        fun bottom(text: String) = node(text).let { it.positionInRoot.y + it.size.height }
        assertTrue("usage to note", top(LogSettingsText.COVERS) - bottom("Using 3 MB of 1 GB") >= gap)
        assertTrue("note to button", top(LogSettingsText.CLEAR) - bottom(LogSettingsText.COVERS) >= gap)
        click(LogSettingsText.CLEAR)
        assertTrue("note to question", top(LogSettingsText.CLEAR_CONFIRM) - bottom(LogSettingsText.COVERS) >= gap)
        assertTrue("question to buttons", top(LogSettingsText.CLEAR_YES) - bottom(LogSettingsText.CLEAR_CONFIRM) >= gap)
    }

    @Test fun `a choice is stored by SAVE and by nothing before it`() {
        openSection()
        click("7 days"); click("2 GB")
        assertTrue(selected("7 days")); assertFalse(selected("30 days"))
        assertEquals("staged only", AppSettings.DEFAULT_LOG_KEEP_DAYS, UserPrefsStore.prefs.value.logKeepDays)
        click("SAVE")
        assertEquals(1, dismissed)
        assertEquals(7, UserPrefsStore.prefs.value.logKeepDays)
        assertEquals(2048, UserPrefsStore.prefs.value.logStorageLimitMb)
        assertEquals(7, AppSettings.getLogKeepDays(ctx)); assertEquals(2048, AppSettings.getLogStorageLimitMb(ctx))
    }

    @Test fun `until storage is full is stored as no age limit`() {
        openSection()
        click(LogSettingsText.KEEP_FOREVER)
        click("SAVE")
        assertEquals(0, AppSettings.getLogKeepDays(ctx))
    }

    @Test fun `clear saved logs asks first - CANCEL deletes nothing, CLEAR deletes and says so`() {
        openSection()
        val zip = File(logs, "openrs_diag_20260101_000000.zip")
        click(LogSettingsText.CLEAR)
        assertTrue(LogSettingsText.CLEAR_CONFIRM in texts())
        assertTrue("nothing is deleted by the first tap", zip.exists())
        click(LogSettingsText.CLEAR_NO)
        assertFalse(LogSettingsText.CLEAR_CONFIRM in texts())
        assertTrue(zip.exists())

        click(LogSettingsText.CLEAR)
        click(LogSettingsText.CLEAR_YES)
        until("the ZIP is deleted") { !zip.exists() }
        until("the section says it is done") { LogSettingsText.CLEARED in texts() && "Using 0 MB of 1 GB" in texts() }
    }
}
