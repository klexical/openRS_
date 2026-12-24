package com.openrs.dash

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.openrs.dash.data.DriveMode
import com.openrs.dash.data.DriveState
import com.openrs.dash.data.EscStatus
import com.openrs.dash.data.VehicleState
import com.openrs.dash.demo.DemoMode
import com.openrs.dash.demo.DemoScenario
import com.openrs.dash.demo.DemoSimulator
import com.openrs.dash.demo.TripPreview
import com.openrs.dash.ui.AppHeader
import com.openrs.dash.ui.Bg
import com.openrs.dash.ui.BottomNavBar
import com.openrs.dash.ui.DemoControlStrip
import com.openrs.dash.ui.LinkUi
import com.openrs.dash.ui.LocalThemeAccent
import com.openrs.dash.ui.LocalWallClock
import com.openrs.dash.ui.Surf
import com.openrs.dash.ui.UserPrefs
import com.openrs.dash.ui.UserPrefsStore
import com.openrs.dash.ui.legibleAccent
import com.openrs.dash.ui.trip.MAP_LOCATE_LABEL
import com.openrs.dash.ui.trip.MAP_MARK_LABEL
import com.openrs.dash.ui.trip.MAP_NOTE_LABEL
import com.openrs.dash.ui.trip.MAP_SF_CLEAR_LABEL
import com.openrs.dash.ui.trip.MAP_SF_SET_LABEL
import com.openrs.dash.ui.trip.MAP_VIEW_LABEL
import com.openrs.dash.ui.trip.TRIP_MAP_TAG
import com.openrs.dash.ui.trip.TripPage
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource
import org.junit.After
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
 * #293 (its TRIP comment, and the emulator's large-font pass in #685): TRIP while a drive records or is paused, at the
 * system font 1.0, 1.3 and 2.0, 360 × 720 and 411 × 914 dp, under the app's header and tab bar. At font 2.0 the map's
 * overlays ran into each other: the colour legend under the zoom buttons and SAT, the REC / PAUSED chip over the route
 * stats card, and the lower controls (locate, SET S/F, MARK) pushed off the bottom of the map. The legend, the zoom
 * buttons and the stats card have since left the map (#802); the same checks hold for what is on it now:
 * - every map control's 48 dp touch area lies whole inside the map;
 * - no overlay text lies under a map control, and every overlay text lies whole inside the map;
 * - [TextFitAudit] on the whole screen: no text over another, cut, or broken inside a word.
 * The replay drawn over TRIP: the page under it is out of the accessibility tree (the emulator's text check, #685, read
 * its texts under the replay, and so would TalkBack), and the replay's text passes [TextFitAudit].
 * The Google map itself is not drawn (`settled = false`: it needs Play services); its overlays are.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = OpenRSDashApp::class)
class TripLargeFontFitTest {

    @After fun tearDown() {
        TripPreview.set(null)
        OpenRSDashApp.instance.liveTelemetry.showForTest(VehicleState())
        RuntimeEnvironment.setFontScale(1f)
        UserPrefsStore.resetForTest()
        idle(8)
    }

    private fun idle(frames: Int) = repeat(frames) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16)) }

    private fun driving(frameTimeMs: Long) = DemoSimulator.apply(
        VehicleState(), DemoScenario.DRIVING, 9_500, DriveMode.SPORT, EscStatus.fromInt(0), frameTimeMs, stamp = true,
    ).copy(vin = "")

    /** The map controls, by their click labels (#802: VIEW, locate, and SET S/F, NOTE and MARK while a drive records). */
    private fun isControl(label: String?) = label in setOf(MAP_VIEW_LABEL, MAP_LOCATE_LABEL, MAP_SF_SET_LABEL,
        MAP_SF_CLEAR_LABEL, MAP_NOTE_LABEL, MAP_MARK_LABEL)

    private fun all(n: SemanticsNode): List<SemanticsNode> =
        if (!n.layoutInfo.isPlaced) emptyList() else listOf(n) + n.children.flatMap { all(it) }

    private fun windows(): List<View> {
        val wmg = Class.forName("android.view.WindowManagerGlobal").getMethod("getInstance").invoke(null)
        @Suppress("UNCHECKED_CAST")
        return (wmg.javaClass.getDeclaredField("mViews").apply { isAccessible = true }.get(wmg) as List<View>)
            .filter { it.isAttachedToWindow }
    }

    private fun composeRoot(v: View): ViewRootForTest? = v as? ViewRootForTest
        ?: (v as? ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { composeRoot(g.getChildAt(it)) } }

    private fun Rect.inside(o: Rect, slack: Float) =
        left >= o.left - slack && top >= o.top - slack && right <= o.right + slack && bottom <= o.bottom + slack

    // Map text must fit before clipping. Transform both corners as in TextFitAudit, since FitLabel can
    // scale the demo clock and scenario above the map and their unscaled heights would overlap it.
    private fun SemanticsNode.textRect(): Rect = with(layoutInfo.coordinates) {
        Rect(localToWindow(Offset.Zero), localToWindow(Offset(size.width.toFloat(), size.height.toFloat())))
    }

    private fun check(
        qualifiers: String, fontScale: Float, mode: TripPreview.Mode, failures: MutableList<String>,
        preview: Boolean = true, demo: Boolean = false,
    ) {
        RuntimeEnvironment.setQualifiers(qualifiers)
        RuntimeEnvironment.setFontScale(fontScale)
        UserPrefsStore.resetForTest()
        // Measure one frame. Slow layout must not age the preview's GPS fix past 2 s and remove the locate button.
        val frameTimeMs = System.currentTimeMillis()
        val vs = driving(frameTimeMs)
        OpenRSDashApp.instance.liveTelemetry.showForTest(vs)
        TripPreview.set(mode.takeIf { preview })
        val drive = if (preview) DriveState() else TripPreview.driveState(paused = mode == TripPreview.Mode.PAUSED, now = frameTimeMs)
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val case = "$qualifiers font $fontScale $mode preview=$preview demo=$demo"
        try {
            controller.get().setContent {
                val prefs = UserPrefs()
                val accent = legibleAccent(prefs.themeAccent, false)
                CompositionLocalProvider(LocalThemeAccent provides accent, LocalWallClock provides { frameTimeMs }) {
                    MaterialTheme(colorScheme = darkColorScheme(background = Bg, surface = Surf, primary = accent)) {
                        val haze = remember { HazeState() }
                        Box(Modifier.fillMaxSize().background(Bg)) {
                            Box(Modifier.fillMaxSize().background(Bg).hazeSource(haze)) {
                                Column(Modifier.fillMaxSize()) {
                                    AppHeader(vs = vs, prefs = prefs, onSettings = {}, onConnect = {}, onDisconnect = {},
                                        onReconnect = {}, link = LinkUi.LIVE, demoActive = demo)
                                    if (demo) DemoControlStrip(
                                        status = DemoMode.Status(active = true, paused = true, elapsedMs = 9_500),
                                        onScenario = {}, onTogglePause = {}, onReset = {}, onExit = {},
                                    )
                                    Box(Modifier.weight(1f)) { TripPage(drive, vs, prefs, settled = false) }
                                }
                            }
                            BottomNavBar(selected = 3, onSelect = {}, hazeState = haze, modifier = Modifier.align(Alignment.BottomCenter))
                        }
                    }
                }
            }
            idle(80)
            val window = windows().first { composeRoot(it) != null }
            composeRoot(window)!!.measureAndLayoutForTest()   // the replay opens after the first frames: lay it out
            val nodes = all(composeRoot(window)!!.semanticsOwner.unmergedRootSemanticsNode)
            val density = window.resources.displayMetrics.density
            val map = nodes.firstOrNull { it.config.getOrNull(SemanticsProperties.TestTag) == TRIP_MAP_TAG }?.boundsInWindow
            if (mode == TripPreview.Mode.REPLAY) {
                // The replay covers the page: TalkBack and the emulator's text check read the merged tree, and must not
                // reach the page under it
                val merged = all(composeRoot(window)!!.semanticsOwner.rootSemanticsNode)
                if (merged.none { it.config.getOrNull(SemanticsActions.OnClick)?.label == "Close replay" })
                    failures += "[$case] the replay is not shown"
                if (merged.any { it.config.getOrNull(SemanticsProperties.TestTag) == TRIP_MAP_TAG })
                    failures += "[$case] the TRIP page under the replay is still in the accessibility tree"
                // TextFitAudit walks the unmerged tree, which keeps the covered page: leave that page out
                fun tagged(n: SemanticsNode): Boolean =
                    n.config.getOrNull(SemanticsProperties.TestTag) == TRIP_MAP_TAG || n.children.any { tagged(it) }
                failures += TextFitAudit.audit(listOf(window)) { it.config.isClearingSemantics && tagged(it) }
                    .map { "[$case] $it" }
                return
            }
            if (map == null) { failures += "[$case] no map area"; return }
            println("#293 [$case] map ${map.height / density} dp tall")
            fun checkTarget(label: String, button: SemanticsNode?) {
                val bounds = button?.boundsInWindow
                if (bounds == null || minOf(bounds.height, bounds.width) < 48 * density - 1)
                    failures += "[$case] '$label' needs a visible 48 dp target, got $bounds"
            }
            if (demo) {
                for (description in listOf("Resume demo", "Restart scenario", "Exit demo mode")) {
                    checkTarget(description, nodes.singleOrNull {
                        it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(description) == true
                    })
                }
            }
            val action = if (mode == TripPreview.Mode.PAUSED) "resume" else "pause"
            for (label in listOf(action, "stop")) {
                checkTarget(label, nodes.singleOrNull { it.config.getOrNull(SemanticsActions.OnClick)?.label == label })
            }
            val controls = nodes.filter { isControl(it.config.getOrNull(SemanticsActions.OnClick)?.label) }
            if (controls.size != 5) failures += "[$case] ${controls.size} map controls placed, expected 5"
            for (c in controls) {
                val label = c.config[SemanticsActions.OnClick].label
                // unclipped: where the control is laid out, whether or not anything shows it
                val r = Rect(c.positionInWindow, androidx.compose.ui.geometry.Size(c.size.width.toFloat(), c.size.height.toFloat()))
                if (!r.inside(map, 0.5f)) failures += "[$case] control '$label' at ${r.top / density}..${r.bottom / density} dp " +
                    "is not inside the map (${map.top / density}..${map.bottom / density} dp)"
            }
            // Overlay texts: every text laid out inside the map's area that is not a control's own label
            val controlIds = controls.flatMap { all(it) }.map { it.id }.toSet()
            val texts = nodes.filter { n ->
                n.id !in controlIds && !n.config.getOrNull(SemanticsProperties.Text).isNullOrEmpty() &&
                    n.textRect().let { it.top < map.bottom && it.bottom > map.top }
            }
            for (t in texts) {
                val text = t.config[SemanticsProperties.Text].joinToString("") { it.text }
                val r = t.textRect()
                if (!r.inside(map, 0.5f)) failures += "[$case] \"$text\" runs out of the map"
                for (c in controls) {
                    val cr = c.boundsInWindow
                    val v = minOf(r.bottom, cr.bottom) - maxOf(r.top, cr.top)
                    val h = minOf(r.right, cr.right) - maxOf(r.left, cr.left)
                    if (v > density && h > density)
                        failures += "[$case] \"$text\" lies under the control '${c.config[SemanticsActions.OnClick].label}'"
                }
            }
            failures += TextFitAudit.audit(listOf(window)).map { "[$case] $it" }
        } finally {
            controller.pause().stop().destroy()
            idle(8)
            TripPreview.set(null)
        }
    }

    @Test fun `while a drive records or is paused, the map's overlays stay apart and inside the map at every font`() {
        val failures = mutableListOf<String>()
        for (q in listOf("w360dp-h720dp-xxhdpi", "w411dp-h914dp-xxhdpi"))
            for (fs in listOf(1.0f, 1.3f, 2.0f))
                for (m in listOf(TripPreview.Mode.RECORDING, TripPreview.Mode.PAUSED)) check(q, fs, m, failures)
        assertTrue(failures.distinct().joinToString("\n"), failures.isEmpty())
    }

    @Test fun `ordinary recording and pause keep the live map and controls at every font without the preview banner`() {
        val failures = mutableListOf<String>()
        for (q in listOf("w360dp-h720dp-xxhdpi", "w411dp-h914dp-xxhdpi"))
            for (fs in listOf(1.0f, 1.3f, 2.0f))
                for (m in listOf(TripPreview.Mode.RECORDING, TripPreview.Mode.PAUSED))
                    check(q, fs, m, failures, preview = false)
        assertTrue(failures.distinct().joinToString("\n"), failures.isEmpty())
    }

    @Test fun `preview controls fit with the demo strip and the sample banner at double font size`() {
        val failures = mutableListOf<String>()
        // The emulator's 720 dp screen gives the app 672 dp between its two 24 dp system bars.
        for (mode in listOf(TripPreview.Mode.RECORDING, TripPreview.Mode.PAUSED))
            check("w360dp-h672dp-xxhdpi", 2f, mode, failures, demo = true)
        assertTrue(failures.distinct().joinToString("\n"), failures.isEmpty())
    }

    @Test fun `the replay hides the page it covers from TalkBack and its text fits at every font`() {
        val failures = mutableListOf<String>()
        for (q in listOf("w360dp-h720dp-xxhdpi", "w411dp-h914dp-xxhdpi"))
            for (fs in listOf(1.0f, 1.3f, 2.0f)) check(q, fs, TripPreview.Mode.REPLAY, failures)
        assertTrue(failures.distinct().joinToString("\n"), failures.isEmpty())
    }
}
