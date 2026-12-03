package com.openrs.dash

import android.os.Looper
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import com.openrs.dash.data.DriveMode
import com.openrs.dash.data.EscStatus
import com.openrs.dash.data.VehicleState
import com.openrs.dash.demo.DemoScenario
import com.openrs.dash.demo.DemoSimulator
import com.openrs.dash.ui.Bg
import com.openrs.dash.ui.CompactTempPanel
import com.openrs.dash.ui.DrivePage
import com.openrs.dash.ui.DrivetrainPanel
import com.openrs.dash.ui.LinkUi
import com.openrs.dash.ui.Readout
import com.openrs.dash.ui.ReadoutGrid
import com.openrs.dash.ui.Surf
import com.openrs.dash.ui.TempSpec
import com.openrs.dash.ui.ThermalReadinessSession
import com.openrs.dash.ui.Tokens
import com.openrs.dash.ui.UserPrefs
import com.openrs.dash.ui.UserPrefsStore
import org.junit.After
import org.junit.Assert.assertEquals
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
import kotlin.math.abs

/**
 * #810: at a large font size the screens fitted by drawing single captions smaller, so different sizes sat side by side
 * (a tiny COOLANT beside a full-size OIL on TRIP, THROTTLE smaller than BRAKE on DRIVE), THERMAL's drivetrain names broke
 * one word per line and DRIVE's status line was cut mid-word. The owner's rule: from font 1.5 on a screen narrow for it
 * (width / font under 400 dp) the layout changes instead: two readings per row, at most two temperature columns, the
 * drivetrain name over its scale, the status headline on a line of its own (a warning keeps its value or reason on a
 * second line, any other state shows the headline alone). A wide landscape screen (800 dp) keeps its layout.
 *
 * The production composables at 360 dp (phone) and 800 x 480 dp landscape (a head unit), font 1.0 / 1.5 / 2.0, read
 * by what they place. Values are synthetic or a demo frame.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
// DrivePage reads OpenRSDashApp.instance: start the app here, or the class passes only after another one has
@Config(application = OpenRSDashApp::class)
class LargeTextLayoutTest {

    private companion object {
        const val PHONE = "w360dp-h720dp-xxhdpi"
        const val HEAD_UNIT = "w800dp-h480dp-land-hdpi"
    }

    private class Shown(val text: String, val lines: Int, val fontSp: Float, val bounds: Rect)

    @After fun tearDown() {
        OpenRSDashApp.instance.liveTelemetry.showForTest(VehicleState())
        RuntimeEnvironment.setFontScale(1f)
        UserPrefsStore.resetForTest()
        idle(8)
    }

    private fun idle(n: Int) = repeat(n) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16)) }

    private fun nodes(root: SemanticsNode): List<SemanticsNode> = listOf(root) + root.children.flatMap { nodes(it) }

    private fun shown(n: SemanticsNode): Shown? {
        val text = n.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text } ?: return null
        val layouts = mutableListOf<TextLayoutResult>()
        n.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(layouts)
        val l = layouts.firstOrNull()
        return Shown(text, l?.lineCount ?: 0, l?.layoutInput?.style?.fontSize?.value ?: 0f, n.boundsInRoot)
    }

    /** Composes [content] at [qualifiers] and [fontScale] and returns every placed text. */
    private fun render(qualifiers: String, fontScale: Float, content: @androidx.compose.runtime.Composable () -> Unit): List<Shown> {
        RuntimeEnvironment.setQualifiers(qualifiers)
        RuntimeEnvironment.setFontScale(fontScale)
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        try {
            activity.setContent { MaterialTheme(colorScheme = darkColorScheme(background = Bg, surface = Surf)) { content() } }
            idle(60)
            val compose = activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as ViewGroup
            val root = (compose.getChildAt(0) as ViewRootForTest).semanticsOwner.unmergedRootSemanticsNode
            return nodes(root).filter { it.layoutInfo.isPlaced }.mapNotNull { shown(it) }
        } finally {
            controller.pause().stop().destroy()
            idle(8)
        }
    }

    private fun Shown.level(o: Shown) = abs(bounds.top - o.bounds.top) < 0.5f
    private fun List<Shown>.named(t: String) = firstOrNull { it.text == t } ?: error("'$t' not placed: ${map { it.text }}")

    private fun scrolling(content: @androidx.compose.runtime.Composable () -> Unit) =
        @androidx.compose.runtime.Composable {
            Box(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = Tokens.PagePad)) { content() }
        }

    @Test fun `the rule - font 1_5 or more on a screen narrow for it`() {
        assertEquals(false, com.openrs.dash.ui.isLargeTextLayout(1.0f, 360))
        assertEquals(false, com.openrs.dash.ui.isLargeTextLayout(1.3f, 360))
        assertEquals(true, com.openrs.dash.ui.isLargeTextLayout(1.5f, 360))
        assertEquals(true, com.openrs.dash.ui.isLargeTextLayout(2.0f, 411))
        // A head unit in landscape keeps its layout, even at 2.0 (800 / 2.0 is 400, not under it)
        assertEquals(false, com.openrs.dash.ui.isLargeTextLayout(1.5f, 800))
        assertEquals(false, com.openrs.dash.ui.isLargeTextLayout(2.0f, 800))
        assertEquals(true, com.openrs.dash.ui.isLargeTextLayout(1.5f, 599))
        assertEquals(false, com.openrs.dash.ui.isLargeTextLayout(1.5f, 600))
    }

    private val fourReadings = listOf(listOf(
        Readout("COOLANT", "199°F"), Readout("OIL", "215°F"), Readout("AMBIENT", "70°F"), Readout("FUEL", "61%")))

    @Test fun `a reading grid takes two per row in large text, never a shrunk caption, and four on the head unit`() {
        val out = mutableListOf<String>()
        for ((q, fs, perRow) in listOf(Triple(PHONE, 1.0f, 4), Triple(PHONE, 1.5f, 2), Triple(PHONE, 2.0f, 2),
                Triple(HEAD_UNIT, 1.5f, 4), Triple(HEAD_UNIT, 2.0f, 4))) {
            val texts = render(q, fs, scrolling { ReadoutGrid(fourReadings) })
            val captions = listOf("COOLANT", "OIL", "AMBIENT", "FUEL").map { texts.named(it) }
            val first = captions[0]
            val level = captions.count { it.level(first) }
            if (level != perRow) out += "$q font $fs: $level captions in the first row, want $perRow"
            captions.filter { it.fontSp < 9.99f }.forEach { out += "$q font $fs: '${it.text}' drawn at ${it.fontSp} sp" }
        }
        assertEquals(emptyList<String>(), out)
    }

    private fun spec(label: String, sub: String) =
        TempSpec(label, "197", "°F", 92.0, 100.0, 120.0, sub, peakC = 95.0)

    @Test fun `drivetrain names stay on one line in large text`() {
        val items = listOf(spec("PTU", "TRANSFER"), spec("RDU", "REAR DRIVE"), spec("CLUTCH L", "AWD"),
            spec("CLUTCH R", "AWD"), spec("TRANS OIL", "AWD"))
        val out = mutableListOf<String>()
        for (fs in listOf(1.5f, 2.0f)) {
            val texts = render(PHONE, fs, scrolling { DrivetrainPanel(items) })
            items.forEach { s ->
                val t = texts.named(s.label)
                if (t.lines != 1) out += "font $fs: '${s.label}' on ${t.lines} lines"
            }
            // The reading sits on the name's line, right of it
            val name = texts.named("CLUTCH L"); val values = texts.filter { it.text == "197" }
            if (values.none { it.bounds.left > name.bounds.right && it.bounds.top < name.bounds.bottom + 40 * 3 })
                out += "font $fs: no reading beside CLUTCH L"
        }
        assertEquals(emptyList<String>(), out)
    }

    @Test fun `a temperature panel takes at most two columns in large text`() {
        val items = listOf(spec("CHARGE AIR", ""), spec("CATALYST", ""), spec("CABIN", ""))
        val narrow = render(PHONE, 2.0f, scrolling { CompactTempPanel(items, columns = 3) })
        val cabin = narrow.named("CABIN"); val charge = narrow.named("CHARGE AIR")
        assertTrue("CABIN should start a second row at font 2.0", cabin.bounds.top > charge.bounds.bottom)
        val normal = render(PHONE, 1.0f, scrolling { CompactTempPanel(items, columns = 3) })
        assertTrue("three columns at font 1.0", normal.named("CABIN").level(normal.named("CHARGE AIR")))
        narrow.filter { it.fontSp in 0.01f..9.99f && it.text in items.map { s -> s.label } }
            .forEach { error("'${it.text}' drawn at ${it.fontSp} sp") }
    }

    private fun frame(): VehicleState = DemoSimulator.apply(
        VehicleState(), DemoScenario.DRIVING, 9_500L, DriveMode.SPORT, EscStatus.fromInt(0), System.currentTimeMillis(),
        stamp = true,
    ).copy(vin = "")

    private fun drive(q: String, fs: Float, vs: VehicleState = frame(), link: LinkUi = LinkUi.LIVE): List<Shown> {
        OpenRSDashApp.instance.liveTelemetry.showForTest(vs)
        ThermalReadinessSession.reset()
        return render(q, fs) { Box(Modifier.fillMaxSize()) { DrivePage(vs = vs, p = UserPrefs(), link = link) } }
    }

    /** The demo's WARNING scenario with every alert on (oil and coolant past their limits, tyres, fuel, knock). */
    private fun warnings(): VehicleState = DemoSimulator.apply(
        VehicleState(), DemoScenario.WARNING, 50_000L, DriveMode.SPORT, EscStatus.fromInt(0), System.currentTimeMillis(),
        stamp = true,
    ).copy(vin = "")

    /** The status row's texts: every text shown above the RPM hero's caption, less the › and the +N badge. */
    private fun statusTexts(texts: List<Shown>): List<Shown> {
        val engine = texts.named("ENGINE")
        return texts.filter { it.bounds.height > 0f && it.bounds.bottom <= engine.bounds.top && it.text != "›" && !it.text.startsWith("+") }
    }

    @Test fun `a warning keeps its value or reason on a second line in large text, at one row height in every state`() {
        val warn = drive(PHONE, 2.0f, warnings())
        val lines = statusTexts(warn).sortedBy { it.bounds.top }
        assertTrue("headline and its value or reason at font 2.0: ${lines.map { it.text }}", lines.size >= 2)
        val (headline, detail) = lines[0] to lines[1]
        assertTrue("'${detail.text}' sits under '${headline.text}'", detail.bounds.top >= headline.bounds.bottom - 0.5f)
        assertTrue("'${detail.text}' is not empty", detail.text.isNotBlank())
        // The row's height doesn't follow the state or the link: the heroes start at the same place
        val tops = listOf(warn, drive(PHONE, 2.0f), drive(PHONE, 2.0f, VehicleState(), LinkUi.OFFLINE))
            .map { it.named("ENGINE").bounds.top }
        assertTrue("RPM hero tops $tops", tops.all { abs(it - tops[0]) < 0.5f })
    }

    @Test fun `DRIVE's status line shows a non-warning headline alone in large text, the reason otherwise`() {
        fun reason(texts: List<Shown>): List<String> {
            val headline = texts.named("TEMPS READY")
            return texts.filter { it !== headline && it.level(headline) || (it !== headline &&
                abs(it.bounds.center.y - headline.bounds.center.y) < 4f && it.bounds.left > headline.bounds.right) }
                .map { it.text }.filter { it != "›" && !it.startsWith("+") }
        }
        assertTrue("a reason beside the headline at font 1.0", reason(drive(PHONE, 1.0f)).isNotEmpty())
        assertEquals(emptyList<String>(), reason(drive(PHONE, 2.0f)))
        assertTrue("the head unit keeps the reason at font 2.0", reason(drive(HEAD_UNIT, 2.0f)).isNotEmpty())
    }

    @Test fun `BRAKE and THROTTLE are drawn at one size`() {
        val out = mutableListOf<String>()
        for ((q, fs) in listOf(PHONE to 1.0f, PHONE to 1.5f, PHONE to 2.0f, HEAD_UNIT to 2.0f)) {
            val texts = drive(q, fs)
            val brake = texts.named("BRAKE"); val throttle = texts.named("THROTTLE")
            if (abs(brake.bounds.height - throttle.bounds.height) > 0.5f)
                out += "$q font $fs: BRAKE ${brake.bounds.height} px tall, THROTTLE ${throttle.bounds.height} px"
        }
        assertEquals(emptyList<String>(), out)
    }
}
