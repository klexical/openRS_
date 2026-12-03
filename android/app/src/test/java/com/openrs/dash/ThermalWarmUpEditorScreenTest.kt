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
import com.openrs.dash.ui.Bg
import com.openrs.dash.ui.SettingsDialog
import com.openrs.dash.ui.Surf
import com.openrs.dash.ui.ThermalProfile
import com.openrs.dash.ui.UserPrefsStore
import org.junit.After
import org.junit.Assert.assertEquals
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
 * #803 on the production Settings → THERMAL page, read by what it says: a built-in shows 70 for oil and coolant warm-up
 * and "none" for the RDU and the AWD clutches; a Custom profile saved with an RDU minimum opens with that number in its
 * field and an empty field where it has none.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w360dp-h720dp-xxhdpi")
class ThermalWarmUpEditorScreenTest {

    @After fun tearDown() {
        UserPrefsStore.resetForTest()
        RuntimeEnvironment.getApplication().getSharedPreferences("openrs_settings", 0).edit().clear().commit()
        idle(8)
    }

    private fun idle(frames: Int) = repeat(frames) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16)) }

    private fun textOf(n: SemanticsNode): String? = n.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }
        ?: n.children.firstNotNullOfOrNull { textOf(it) }

    private fun nodes(root: SemanticsNode): List<SemanticsNode> = listOf(root) + root.children.flatMap { nodes(it) }

    private fun windows(): List<View> {
        val wmg = Class.forName("android.view.WindowManagerGlobal").getMethod("getInstance").invoke(null)
        @Suppress("UNCHECKED_CAST")
        return (wmg.javaClass.getDeclaredField("mViews").apply { isAccessible = true }.get(wmg) as List<View>).toList()
    }

    /** The Settings dialog's own Compose root (a dialog is a window of its own, not part of the activity's tree). */
    private fun findDialog(): ViewRootForTest? {
        fun find(v: View): ViewRootForTest? = v as? ViewRootForTest
            ?: (v as? ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { find(g.getChildAt(it)) } }
        return windows().asReversed().filter { it.isAttachedToWindow }.mapNotNull { find(it) }.firstOrNull { root ->
            // CANCEL and RESET: on every Settings page (the search field is on the first page only, #789)
            nodes(root.semanticsOwner.unmergedRootSemanticsNode).let { n -> n.any { textOf(it) == "CANCEL" } && n.any { textOf(it) == "RESET" } }
        }
    }

    private fun dialogRoot(): SemanticsNode {
        repeat(100) { findDialog()?.let { return it.semanticsOwner.unmergedRootSemanticsNode }; idle(5) }
        error("Settings dialog not shown")
    }

    /** Settings → THERMAL as it opens under the saved preferences: every node of the page. */
    private fun thermalPage(read: (List<SemanticsNode>) -> Unit) {
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        controller.get().setContent {
            MaterialTheme(colorScheme = darkColorScheme(background = Bg, surface = Surf, primary = Accent)) {
                SettingsDialog(onDismiss = {})
            }
        }
        idle(20)
        nodes(dialogRoot()).first { it.config.getOrNull(SemanticsActions.OnClick) != null && textOf(it)?.startsWith("THERMAL") == true }
            .config[SemanticsActions.OnClick].action!!.invoke()
        idle(40)
        try { read(nodes(dialogRoot())) } finally {
            controller.pause().stop().destroy()
            idle(8)
        }
    }

    @Test fun `a built-in reads 70 for oil and coolant warm-up and none for RDU and AWD clutches`() {
        UserPrefsStore.update(RuntimeEnvironment.getApplication()) { it.copy(tempUnit = "C") }
        thermalPage { page -> builtInBlocks(page) }
    }

    private fun builtInBlocks(page: List<SemanticsNode>) {
        val texts = page.mapNotNull { n -> n.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text } }
        // STREET, read only. One block per reading: its name, then the three column captions and values
        fun block(name: String) = texts.dropWhile { it != name }.drop(1).take(6)
        assertEquals("$texts", listOf("Warm-up", "70", "Warning", "120", "Critical", "130"), block("Oil"))
        assertEquals("$texts", listOf("Warm-up", "70", "Warning", "105", "Critical", "115"), block("Coolant"))
        assertEquals("$texts", listOf("Warm-up", "40", "Warning", "95", "Critical", "110"), block("PTU"))
        assertEquals("$texts", listOf("Warm-up", "none", "Warning", "90", "Critical", "100"), block("RDU"))
        assertEquals("$texts", listOf("Warm-up", "none", "Warning", "90", "Critical", "120"), block("AWD clutches"))
    }

    @Test fun `a Custom profile opens with its saved RDU minimum and an empty clutch minimum`() {
        val ctx = RuntimeEnvironment.getApplication()
        UserPrefsStore.update(ctx) {
            it.copy(tempUnit = "C", tempPreset = "custom", customThermal = ThermalProfile.STREET.copy(rduMinC = 30.0), customThermalBase = "street")
        }
        thermalPage { page ->
            fun field(name: String) = page.first { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(name) == true }
                .config.getOrNull(SemanticsProperties.EditableText)?.text
            assertEquals("70", field("Oil Warm-up"))
            assertEquals("30", field("RDU Warm-up"))
            assertEquals("", field("AWD clutches Warm-up"))
        }
    }
}
