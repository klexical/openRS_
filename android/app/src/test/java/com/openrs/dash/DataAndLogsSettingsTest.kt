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

    /**
     * The Settings dialog's own Compose root: a dialog is a window of its own, and other classes can leave windows behind.
     * Found by its RESET action, shown on every page (search is on the first page only since #789).
     */
    private fun findDialog(): ViewRootForTest? {
        fun find(v: View): ViewRootForTest? = v as? ViewRootForTest
            ?: (v as? ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { find(g.getChildAt(it)) } }
        return windows().asReversed().filter { it.isAttachedToWindow }.mapNotNull { find(it) }.firstOrNull { root ->
            nodes(root.semanticsOwner.unmergedRootSemanticsNode).any { textOf(it) == "RESET" }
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
        until("the usage line") { "3 MB of 1 GB" in texts() }
        assertTrue("with its per cent beside it", "under 1%" in texts())
        assertTrue(LogSettingsText.COVERS in texts())
        click("2 GB")
        assertTrue("the limit in the line is the staged one", "3 MB of 2 GB" in texts())
    }

    /** Before: the usage line, the note, the question and its buttons stood line on line, and the question read as the note's last sentence. */
    @Test fun `the usage line, the note and the clear question stand apart`() {
        openSection()
        until("the usage line") { "3 MB of 1 GB" in texts() }
        val gap = 6 * 3                                              // 6 dp at xxhdpi
        fun node(text: String) = nodes(dialogView().semanticsOwner.unmergedRootSemanticsNode)
            .first { it.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { t -> t.text } == text }
        fun top(text: String) = node(text).positionInRoot.y
        fun bottom(text: String) = node(text).let { it.positionInRoot.y + it.size.height }
        assertTrue("usage to note", top(LogSettingsText.COVERS) - bottom("3 MB of 1 GB") >= gap)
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
        // A shorter time is checked against the logs first (off the main thread); nothing here is old enough to go
        until("saved with no question") { dismissed == 1 }
        assertEquals(7, UserPrefsStore.prefs.value.logKeepDays)
        assertEquals(2048, UserPrefsStore.prefs.value.logStorageLimitMb)
        assertEquals(7, AppSettings.getLogKeepDays(ctx)); assertEquals(2048, AppSettings.getLogStorageLimitMb(ctx))
    }

    // ── the usage bar ───────────────────────────────────────────────────────

    private fun barFraction(): Float? = nodes(dialogView().semanticsOwner.unmergedRootSemanticsNode)
        .firstNotNullOfOrNull { it.config.getOrNull(SemanticsProperties.ProgressBarRangeInfo) }?.current

    @Test fun `a bar shows how full the limit is, and follows the staged limit`() {
        big("openrs_diag_20260101_000001.zip", 509)                      // with the 3 MB one: 512 MB, half of 1 GB
        openSection()
        until("the usage line") { "512 MB of 1 GB" in texts() }
        assertTrue("50%" in texts())
        assertEquals(0.5f, barFraction()!!, 1e-3f)
        click("2 GB")
        assertTrue("512 MB of 2 GB" in texts() && "25%" in texts())
        assertEquals(0.25f, barFraction()!!, 1e-3f)
        click("500 MB")
        assertTrue("past the staged limit the figure says so", "512 MB of 500 MB" in texts() && "102%" in texts())
        assertEquals("and the bar is full", 1f, barFraction()!!, 0f)
    }

    // ── SAVE asks before it deletes ─────────────────────────────────────────

    /** A made-up ZIP of [mb] MB, old enough for the limits to delete (a ZIP younger than an hour never is). */
    private fun big(name: String, mb: Long, ageMs: Long = 2 * 60 * 60 * 1000L) = File(logs, name).also {
        RandomAccessFile(it, "rw").use { r -> r.setLength(mb * 1024 * 1024) }
        it.setLastModified(System.currentTimeMillis() - ageMs)
    }

    /** Every Compose window's texts: the question is a dialog window of its own, above Settings. */
    private fun roots(): List<ViewRootForTest> {
        fun find(v: View): ViewRootForTest? = v as? ViewRootForTest
            ?: (v as? ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { find(g.getChildAt(it)) } }
        return windows().filter { it.isAttachedToWindow }.mapNotNull { find(it) }
    }
    private fun allTexts(): List<String> = roots().flatMap { r -> nodes(r.semanticsOwner.unmergedRootSemanticsNode) }
        .mapNotNull { it.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { t -> t.text } }
    /** Taps [text] in the topmost window that has it: Settings has a CANCEL of its own under the question's. */
    private fun clickAnywhere(text: String) {
        val n = roots().asReversed().flatMap { r -> nodes(r.semanticsOwner.unmergedRootSemanticsNode) }
            .firstOrNull { it.config.getOrNull(SemanticsActions.OnClick) != null && textOf(it) == text } ?: error("nothing to tap: $text")
        n.config[SemanticsActions.OnClick].action!!.invoke()
        idle(40)
    }
    private val question = "Saving these settings deletes about 600 MB of saved logs now."

    @Test fun `SAVE with a smaller limit that deletes logs asks first - CANCEL saves and deletes nothing, DELETE does both`() {
        val old = big("openrs_diag_20260101_000001.zip", 600)
        openSection()
        click("500 MB")
        click("SAVE")
        until("the question, with the size") { question in allTexts() }
        assertTrue(LogSettingsText.SAVE_DELETES_TITLE in allTexts())
        assertEquals("nothing is saved by SAVE's first tap", AppSettings.DEFAULT_LOG_STORAGE_LIMIT_MB, AppSettings.getLogStorageLimitMb(ctx))
        assertTrue(old.exists()); assertEquals(0, dismissed)

        clickAnywhere(LogSettingsText.SAVE_DELETES_NO)
        until("the question is gone") { question !in allTexts() }
        assertEquals(AppSettings.DEFAULT_LOG_STORAGE_LIMIT_MB, AppSettings.getLogStorageLimitMb(ctx))
        assertTrue("CANCEL deletes nothing", old.exists())
        assertEquals("and Settings stays open with the choice still staged", 0, dismissed)
        assertTrue(selected("500 MB"))

        click("SAVE")
        until("the question again") { question in allTexts() }
        clickAnywhere(LogSettingsText.SAVE_DELETES_YES)
        until("saved") { dismissed == 1 }
        assertEquals(500, AppSettings.getLogStorageLimitMb(ctx)); assertEquals(500, UserPrefsStore.prefs.value.logStorageLimitMb)
    }

    @Test fun `SAVE with a shorter time that deletes an old export asks first`() {
        big("openrs_diag_20260101_000001.zip", 40, ageMs = 10L * 24 * 60 * 60 * 1000)      // ten days old
        openSection()
        click("3 days")
        click("SAVE")
        until("the question") { "Saving these settings deletes about 40 MB of saved logs now." in allTexts() }
        assertEquals(AppSettings.DEFAULT_LOG_KEEP_DAYS, AppSettings.getLogKeepDays(ctx))
    }

    @Test fun `SAVE with a larger limit or a longer time never asks`() {
        big("openrs_diag_20260101_000001.zip", 600)
        openSection()
        click("2 GB"); click("90 days")
        click("SAVE")
        assertEquals("saved at once", 1, dismissed)
        assertEquals(2048, AppSettings.getLogStorageLimitMb(ctx)); assertEquals(90, AppSettings.getLogKeepDays(ctx))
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
        until("the section says it is done") { LogSettingsText.CLEARED in texts() && "0 MB of 1 GB" in texts() && "0%" in texts() }
    }
}
