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
import androidx.compose.ui.text.TextLayoutResult
import com.openrs.dash.ui.Accent
import com.openrs.dash.ui.Bg
import com.openrs.dash.ui.SettingsDialog
import com.openrs.dash.ui.Surf
import com.openrs.dash.ui.UserPrefsStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowChoreographer
import java.time.Duration

/**
 * #789, from the UI review (items 17 and 20, owner approved): Settings has a DASHBOARDS category, second in the list, holding
 * the floating HUD (before: the bottom of DISPLAY) and the Custom Dashboard (before: ABOUT). A category page starts at its
 * breadcrumb: the version strip and the search field are the first page's and search results' only. The breadcrumb never
 * splits a category name inside the word (font 2.0 drew "DISPL" / "AY"). The production [SettingsDialog] at 360 dp, each
 * category opened as a user opens it.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w360dp-h720dp-xxhdpi")
class SettingsCategoryPageTest {

    private class Shown(val text: String, val lines: Int, val clickable: Boolean, val wDp: Float, val hDp: Float)

    private val categories = listOf("DISPLAY", "DASHBOARDS", "UNITS", "THERMAL", "CONNECTION", "DRIVES", "DIAGNOSTICS", "ABOUT")
    private val version = "9.9.9-test · Build 1"   // the strip draws "openRS_ v<label> · <channel>"

    @After fun tearDown() {
        RuntimeEnvironment.setFontScale(1f)
        UserPrefsStore.resetForTest()
        RuntimeEnvironment.getApplication().getSharedPreferences("openrs_settings", 0).edit().clear().commit()
        idle(8)
    }

    private fun idle(frames: Int) = repeat(frames) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16)) }

    /** The Settings dialog's own Compose root (a dialog is a window of its own, not part of the activity's tree). */
    private fun dialogView(): ViewRootForTest {
        repeat(100) { findDialog()?.let { return it }; idle(5) }
        return findDialog() ?: error("Settings dialog not shown")
    }

    private fun windows(): List<View> {
        val wmg = Class.forName("android.view.WindowManagerGlobal").getMethod("getInstance").invoke(null)
        @Suppress("UNCHECKED_CAST")
        return (wmg.javaClass.getDeclaredField("mViews").apply { isAccessible = true }.get(wmg) as List<View>).toList()
    }

    /** Windows other test classes left behind can still be listed: the attached one that holds Settings. */
    private fun findDialog(): ViewRootForTest? {
        fun find(v: View): ViewRootForTest? = v as? ViewRootForTest
            ?: (v as? ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { find(g.getChildAt(it)) } }
        return windows().asReversed().filter { it.isAttachedToWindow }.mapNotNull { find(it) }.firstOrNull { root ->
            // CANCEL and RESET: always there (the search field is on the first page only, #789)
            nodes(root.semanticsOwner.unmergedRootSemanticsNode).let { n -> n.any { textOf(it) == "CANCEL" } && n.any { textOf(it) == "RESET" } }
        }
    }

    /** Lays the dialog out again: a click recomposes it, but the dialog window gets no traversal of its own here. */
    private fun relayout() {
        val v = dialogView() as View
        v.requestLayout()
        v.rootView.measure(View.MeasureSpec.makeMeasureSpec(v.rootView.width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(v.rootView.height, View.MeasureSpec.EXACTLY))
        v.rootView.layout(v.rootView.left, v.rootView.top, v.rootView.right, v.rootView.bottom)
    }

    private fun dialogRoot(): SemanticsNode = dialogView().semanticsOwner.unmergedRootSemanticsNode

    private fun textOf(n: SemanticsNode): String? = n.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }
        ?: n.children.firstNotNullOfOrNull { textOf(it) }

    private fun nodes(root: SemanticsNode): List<SemanticsNode> = listOf(root) + root.children.flatMap { nodes(it) }

    private fun click(match: (SemanticsNode) -> Boolean) {
        val n = nodes(dialogRoot()).first { it.config.getOrNull(SemanticsActions.OnClick) != null && match(it) }
        n.config[SemanticsActions.OnClick].action!!.invoke()
        idle(40); relayout(); idle(4)
    }

    private fun shown(density: Float): List<Shown> = nodes(dialogRoot()).mapNotNull { n ->
        val clickable = n.config.getOrNull(SemanticsActions.OnClick) != null
        val text = if (clickable) textOf(n) else n.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }
        if (text == null) return@mapNotNull null
        val layouts = mutableListOf<TextLayoutResult>()
        n.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(layouts)
        Shown(text, layouts.firstOrNull()?.lineCount ?: 0, clickable, n.size.width / density, n.size.height / density)
    }

    private fun texts(): List<String> = nodes(dialogRoot()).mapNotNull { n -> n.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text } }

    private fun openCategory(name: String) = click { n ->
        n.config.getOrNull(SemanticsActions.OnClick)?.label != "All settings" && textOf(n) == name
    }
    private fun back() = click { it.config.getOrNull(SemanticsActions.OnClick)?.label == "All settings" }

    /** The dialog at [fontScale]; [body] runs against it, then the activity is torn down. */
    private fun withSettings(fontScale: Float = 1f, body: (density: Float) -> Unit) {
        RuntimeEnvironment.setFontScale(fontScale)
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        controller.get().setContent {
            MaterialTheme(colorScheme = darkColorScheme(background = Bg, surface = Surf, primary = Accent)) {
                SettingsDialog(onDismiss = {}, versionLabel = version)
            }
        }
        idle(20)
        try { body(controller.get().resources.displayMetrics.density) } finally {
            controller.pause().stop().destroy()
            idle(8)
        }
    }

    @Test fun `DASHBOARDS is second in the list and holds the floating HUD and the Custom Dashboard`() = withSettings {
        val listed = texts().filter { it in categories }
        assertEquals(categories, listed.take(categories.size))
        openCategory("DASHBOARDS")
        val dash = texts()
        assertTrue("floating HUD on DASHBOARDS: $dash", "FLOATING HUD" in dash)
        assertTrue("Custom Dashboard on DASHBOARDS: $dash", "Custom Dashboard" in dash)
        back()
        openCategory("DISPLAY")
        assertFalse("no floating HUD on DISPLAY", "FLOATING HUD" in texts())
        back()
        openCategory("ABOUT")
        assertFalse("no Custom Dashboard on ABOUT", "Custom Dashboard" in texts())
    }

    @Test fun `a category page starts at its breadcrumb - the version strip and search are the first page's only`() = withSettings {
        val first = texts()
        assertTrue("version on the first page", first.any { it.contains(version) })
        assertTrue("search on the first page", "Search settings…" in first)
        for (c in categories) {
            openCategory(c)
            val page = texts()
            assertFalse("$c: no version strip", page.any { it.contains(version) })
            assertFalse("$c: no search field", "Search settings…" in page)
            back()
        }
        val again = texts()
        assertTrue("back on the first page: version and search again", again.any { it.contains(version) } && "Search settings…" in again)
    }

    @Test fun `search results keep the version strip and the search field`() = withSettings {
        val field = nodes(dialogRoot()).first { it.config.getOrNull(SemanticsActions.SetText) != null }
        field.config[SemanticsActions.SetText].action!!.invoke(androidx.compose.ui.text.AnnotatedString("hud"))
        idle(40); relayout(); idle(4)
        val shown = texts()
        assertTrue("a result: $shown", "FLOATING HUD" in shown)
        assertTrue("version strip over the results", shown.any { it.contains(version) })
    }

    @Test fun `the breadcrumb keeps each category name whole - font 1_0 1_3 2_0`() {
        val broken = mutableListOf<String>()
        for (fs in listOf(1.0f, 1.3f, 2.0f)) withSettings(fs) {
            for (c in categories) {
                openCategory(c)
                val crumb = nodes(dialogRoot()).filter { n ->
                    n.config.getOrNull(SemanticsActions.OnClick) == null &&
                        n.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text } == c
                }
                val layouts = mutableListOf<TextLayoutResult>()
                crumb.firstOrNull()?.config?.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(layouts)
                val lines = layouts.firstOrNull()?.lineCount
                if (lines != 1) broken += "font $fs $c: ${lines ?: "not found"} lines"
                back()
            }
        }
        assertEquals(emptyList<String>(), broken)
    }
}
