package com.openrs.dash

import android.os.Looper
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import com.openrs.dash.data.DriveMode
import com.openrs.dash.data.EscStatus
import com.openrs.dash.demo.DemoScenario
import com.openrs.dash.demo.DemoSimulator
import com.openrs.dash.data.VehicleState
import com.openrs.dash.ui.Bg
import com.openrs.dash.ui.BottomNavBar
import com.openrs.dash.ui.Surf
import com.openrs.dash.ui.DrivePage
import com.openrs.dash.ui.LinkUi
import com.openrs.dash.ui.UserPrefs
import dev.chrisbanes.haze.HazeState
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
 * #293 (DRIVE at the largest system font, 2.0: hero captions and units wrapped a letter or two per line, PEAK values
 * wrapped, the tab labels were clipped) and the DRIVE part of #508 (at 360 dp, font 1.3 a hero's caption and unit
 * touched: "ENGINERPM", "SPEEDkm/h").
 *
 * The production [DrivePage] and [BottomNavBar], at 360 and 411 dp, font 1.0 / 1.3 / 2.0, in every speed and boost
 * unit, read by what they place:
 * - each hero's caption and unit are one line each, side by side on one row, at least 4 dp apart;
 * - each hero's PEAK line and the gear module's BRAKE / THROTTLE captions are one line, not cut;
 * - each tab label is one line, inside its tab's width and inside the bar's height (not clipped).
 * Values are a demo frame (DRIVING, mid-pull), synthetic.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
// DrivePage reads OpenRSDashApp.instance: start the app here, or the class passes only after another one has
@Config(application = OpenRSDashApp::class)
class DriveLargeFontFitTest {

    private class Shown(val text: String, val lines: Int, val cut: Boolean, val bounds: Rect)

    @After fun resetFont() = RuntimeEnvironment.setFontScale(1f)

    private fun idle(n: Int) = repeat(n) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16)) }

    private fun nodes(root: SemanticsNode): List<SemanticsNode> = listOf(root) + root.children.flatMap { nodes(it) }

    private fun shown(n: SemanticsNode): Shown? {
        val text = n.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text } ?: return null
        val layouts = mutableListOf<TextLayoutResult>()
        n.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(layouts)
        val l = layouts.firstOrNull() ?: return Shown(text, 0, false, n.boundsInRoot)
        // Cut: the last line's glyphs (baseline + the font's descent, 0.3 em for JetBrains Mono) run past the height the
        // text was given — a theme line taller than its slot, the tab names at font 1.3 / 2.0 before #293
        val fontPx = with(l.layoutInput.density) { l.layoutInput.style.fontSize.toPx() }
        val cut = l.getLineBaseline(l.lineCount - 1) + 0.3f * fontPx > l.size.height + 0.5f
        return Shown(text, l.lineCount, cut, n.boundsInRoot)
    }

    private fun frame(): VehicleState = DemoSimulator.apply(
        VehicleState(), DemoScenario.DRIVING, 9_500L, DriveMode.SPORT, EscStatus.fromInt(0), System.currentTimeMillis(),
        stamp = true,
    ).copy(vin = "")

    /** Composes [content] at [qualifiers] and [fontScale], then [read]s every placed node (and the density) while shown. */
    private fun <T> render(qualifiers: String, fontScale: Float, content: @androidx.compose.runtime.Composable () -> Unit,
                           read: (List<SemanticsNode>, Float) -> T): T {
        RuntimeEnvironment.setQualifiers(qualifiers)
        RuntimeEnvironment.setFontScale(fontScale)
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        try {
            // The app's MaterialTheme: its body text style (line height) is what every label inherits
            activity.setContent { MaterialTheme(colorScheme = darkColorScheme(background = Bg, surface = Surf)) { content() } }
            idle(30)
            val compose = activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as ViewGroup
            val root = (compose.getChildAt(0) as ViewRootForTest).semanticsOwner.unmergedRootSemanticsNode
            return read(nodes(root), activity.resources.displayMetrics.density)
        } finally {
            controller.pause().stop().destroy()
            idle(8)
        }
    }

    private val widths = listOf("w360dp-h720dp-xxhdpi", "w411dp-h914dp-xxhdpi")
    private val fonts = listOf(1.0f, 1.3f, 2.0f)

    private fun driveProblems(qualifiers: String, fontScale: Float, prefs: UserPrefs): List<String> {
        val (texts, density) = render(qualifiers, fontScale, {
            Box(Modifier.fillMaxSize()) { DrivePage(vs = frame(), p = prefs, link = LinkUi.LIVE) }
        }) { all, d -> all.mapNotNull { shown(it) } to d }
        val case = "$qualifiers font $fontScale ${prefs.speedUnit}/${prefs.boostUnit}"
        val out = mutableListOf<String>()
        fun one(t: Shown) { if (t.lines != 1 || t.cut) out += "$case: \"${t.text}\" ${t.lines} lines${if (t.cut) ", cut" else ""}" }
        val heroes = listOf("ENGINE" to "RPM", "BOOST" to prefs.displayGauge(0.0).second, "SPEED" to prefs.speedLabel)
        for ((caption, unit) in heroes) {
            val c = texts.firstOrNull { it.text == caption }
            val u = texts.firstOrNull { it.text == unit && c != null && it.bounds.left > c.bounds.left }
            if (c == null || u == null) { out += "$case: $caption / $unit not found"; continue }
            one(c); one(u)
            val gapDp = (u.bounds.left - c.bounds.right) / density
            val sameRow = u.bounds.top < c.bounds.bottom && c.bounds.top < u.bounds.bottom
            if (!sameRow) out += "$case: $caption and $unit not on one row"
            else if (gapDp < 4f - 0.05f) out += "$case: $caption-$unit gap ${"%.1f".format(gapDp)} dp"
        }
        val peaks = texts.filter { it.text.startsWith("PEAK") }
        if (peaks.size != 3) out += "$case: ${peaks.size} PEAK lines"
        peaks.forEach { one(it) }
        for (pedal in listOf("BRAKE", "THROTTLE")) {
            val t = texts.firstOrNull { it.text == pedal }
            if (t == null) out += "$case: $pedal not found" else one(t)
        }
        return out
    }

    private fun navProblems(qualifiers: String, fontScale: Float): List<String> {
        // Each tab (its bounds) with its label as placed
        val (tabs, density) = render(qualifiers, fontScale, {
            Box(Modifier.fillMaxSize()) {
                BottomNavBar(selected = 0, onSelect = {}, hazeState = remember { HazeState() },
                    modifier = Modifier.align(Alignment.BottomCenter))
            }
        }) { all, d ->
            all.filter { it.config.getOrNull(SemanticsProperties.Role) == Role.Tab }
                .map { tab -> tab.boundsInRoot to nodes(tab).drop(1).firstNotNullOfOrNull { shown(it) } } to d
        }
        val case = "$qualifiers font $fontScale"
        if (tabs.size != 5) return listOf("$case: ${tabs.size} tabs")
        val out = mutableListOf<String>()
        for ((b, label) in tabs) {
            if (label == null) { out += "$case: tab without a label"; continue }
            if (label.lines != 1 || label.cut) out += "$case: ${label.text} ${label.lines} lines${if (label.cut) ", cut" else ""}"
            if (label.bounds.left < b.left - 0.5f || label.bounds.right > b.right + 0.5f)
                out += "$case: ${label.text} ${"%.1f".format(label.bounds.width / density)} dp wide in a ${"%.1f".format(b.width / density)} dp tab"
            if (label.bounds.bottom > b.bottom + 0.5f || label.bounds.top < b.top - 0.5f)
                out += "$case: ${label.text} runs ${"%.1f".format((label.bounds.bottom - b.bottom) / density)} dp below its tab"
        }
        return out
    }

    @Test fun `DRIVE heroes, PEAK lines and pedal captions stay whole at 360 and 411 dp, font 1-0 to 2-0, every unit`() {
        val out = mutableListOf<String>()
        for (q in widths) for (f in fonts) {
            for (speed in listOf("MPH", "KPH")) out += driveProblems(q, f, UserPrefs(speedUnit = speed))
            for (boost in listOf("BAR", "KPA")) out += driveProblems(q, f, UserPrefs(boostUnit = boost))
        }
        assertEquals(out.joinToString("\n"), emptyList<String>(), out)
    }

    @Test fun `tab labels are one line inside their tab at 360 and 411 dp, font 1-0 to 2-0`() {
        val out = mutableListOf<String>()
        for (q in widths) for (f in fonts) out += navProblems(q, f)
        assertEquals(out.joinToString("\n"), emptyList<String>(), out)
    }
}
