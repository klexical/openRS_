package com.openrs.dash

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.openrs.dash.ui.Accent
import com.openrs.dash.ui.Bg
import com.openrs.dash.ui.Surf
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowChoreographer
import java.time.Duration

/**
 * #772: composes TRIP content in a Robolectric activity and reads or taps it through the semantics tree of every window
 * (dialogs and menus are windows of their own), the way TalkBack reaches it. Teardown as `android-general.md` says:
 * destroy, then drain the main looper.
 */
internal class TripUiProbe private constructor(private val controller: org.robolectric.android.controller.ActivityController<ComponentActivity>) {

    companion object {
        fun <T> with(content: @Composable () -> Unit, block: TripUiProbe.() -> T): T {
            ShadowChoreographer.setPaused(true)
            ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
            val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
            controller.get().setContent {
                MaterialTheme(colorScheme = darkColorScheme(background = Bg, surface = Surf, primary = Accent)) { content() }
            }
            val probe = TripUiProbe(controller)
            try {
                probe.settle()
                return probe.block()
            } finally {
                probe.drain()
                controller.pause().stop().destroy()
                probe.drain()
            }
        }
    }

    fun idle(frames: Int) = repeat(frames) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16)) }

    /** Entrance animations, then IO work (TRIP's Room reads) answered on the main looper. */
    fun settle() {
        idle(60)
        drain()
    }

    private fun drain() {
        repeat(8) {
            Thread.sleep(20)
            shadowOf(Looper.getMainLooper()).idle()
        }
        idle(8)
    }

    private fun windows(): List<View> {
        val wmg = Class.forName("android.view.WindowManagerGlobal").getMethod("getInstance").invoke(null)
        @Suppress("UNCHECKED_CAST")
        return (wmg.javaClass.getDeclaredField("mViews").apply { isAccessible = true }.get(wmg) as List<View>)
            .toList().filter { it.isAttachedToWindow }
    }

    private fun composeRoot(v: View): ViewRootForTest? = v as? ViewRootForTest
        ?: (v as? ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { composeRoot(g.getChildAt(it)) } }

    /** Every window's Compose root, topmost (last added) first, laid out now (Robolectric draws no frame under a dialog). */
    fun roots(): List<SemanticsNode> = windows().asReversed().mapNotNull { composeRoot(it) }
        .onEach { it.measureAndLayoutForTest() }
        .map { it.semanticsOwner.unmergedRootSemanticsNode }

    fun nodes(n: SemanticsNode): List<SemanticsNode> =
        if (!n.layoutInfo.isPlaced) emptyList() else listOf(n) + n.children.flatMap { nodes(it) }

    fun textOf(n: SemanticsNode): String? = n.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }

    fun texts(root: SemanticsNode): List<String> = nodes(root).mapNotNull { textOf(it) }

    /** All texts on screen, every window. */
    fun allTexts(): List<String> = roots().flatMap { texts(it) }

    /** The topmost window whose texts include [text], or null. */
    fun windowWith(text: String): SemanticsNode? = roots().firstOrNull { text in texts(it) }

    /** The first node (topmost window first) showing exactly [text]. */
    fun nodeWithText(text: String): SemanticsNode? = roots().firstNotNullOfOrNull { r -> nodes(r).firstOrNull { textOf(it) == text } }

    /** The nearest clickable node at or above [n]. */
    fun clickable(n: SemanticsNode): SemanticsNode? {
        var m: SemanticsNode? = n
        while (m != null && !m.config.contains(SemanticsActions.OnClick)) m = m.parent
        return m
    }

    /** Taps the clickable node showing [text] in [root] (default: the topmost window that shows it). */
    fun tap(text: String, root: SemanticsNode? = windowWith(text)) {
        val r = checkNotNull(root) { "no window shows \"$text\": ${allTexts()}" }
        val n = nodes(r).first { textOf(it) == text }
        checkNotNull(clickable(n)) { "\"$text\" is not clickable" }.config[SemanticsActions.OnClick].action!!.invoke()
        settle()
    }

    /** Nodes (every window) whose content description is [desc]. */
    fun byDescription(desc: String): List<SemanticsNode> = roots().flatMap { r ->
        nodes(r).filter { desc in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }
    }

    fun tapNode(n: SemanticsNode) {
        checkNotNull(clickable(n)) { "node is not clickable" }.config[SemanticsActions.OnClick].action!!.invoke()
        settle()
    }

    val density: Float get() = controller.get().resources.displayMetrics.density
}
