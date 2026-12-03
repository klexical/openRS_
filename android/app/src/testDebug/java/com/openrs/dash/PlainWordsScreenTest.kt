package com.openrs.dash

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.openrs.dash.data.DriveMode
import com.openrs.dash.data.EscStatus
import com.openrs.dash.data.VehicleState
import com.openrs.dash.demo.DemoScenario
import com.openrs.dash.demo.DemoSimulator
import com.openrs.dash.ui.Dim
import com.openrs.dash.ui.DrivePage
import com.openrs.dash.ui.PerfPage
import com.openrs.dash.ui.Readout
import com.openrs.dash.ui.TempsPage
import com.openrs.dash.ui.ThermalReadinessSession
import com.openrs.dash.ui.UserPrefs
import com.openrs.dash.ui.UserPrefsStore
import com.openrs.dash.ui.WarnInk
import com.openrs.dash.ui.perfInfo
import com.openrs.dash.ui.tagColor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowChoreographer
import java.time.Duration

/**
 * Plain words on the main screens (#808), on the screens as composed from demo data: PERF shows the owner's captions and
 * no engineering ones, a tap on a reading opens its sentence, THERMAL's ENGINE OIL carries no "INFERRED", and a reading's
 * tag is amber only when it is a warning.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w360dp-h720dp-xxhdpi", application = OpenRSDashApp::class)
class PlainWordsScreenTest {

    @Before fun setUp() = UserPrefsStore.resetForTest()

    @After fun tearDown() {
        OpenRSDashApp.instance.liveTelemetry.userReset()
        com.openrs.dash.data.KnockSessionLog.reset()
        OpenRSDashApp.instance.liveTelemetry.showForTest(VehicleState())
        UserPrefsStore.resetForTest()
        idle(8)
    }

    private fun idle(frames: Int) = repeat(frames) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16)) }

    private fun demo(s: DemoScenario, t: Long) = DemoSimulator.apply(VehicleState(), s, t, DriveMode.SPORT,
        EscStatus.fromInt(0), System.currentTimeMillis(), stamp = true).copy(vin = "")

    private fun windows(): List<View> {
        val wmg = Class.forName("android.view.WindowManagerGlobal").getMethod("getInstance").invoke(null)
        @Suppress("UNCHECKED_CAST")
        return (wmg.javaClass.getDeclaredField("mViews").apply { isAccessible = true }.get(wmg) as List<View>)
            .filter { it.isAttachedToWindow }
    }

    private fun composeRoot(v: View): ViewRootForTest? = v as? ViewRootForTest
        ?: (v as? ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { composeRoot(g.getChildAt(it)) } }

    private fun all(n: SemanticsNode): List<SemanticsNode> = listOf(n) + n.children.flatMap { all(it) }

    private fun nodes() = windows().mapNotNull { composeRoot(it) }.flatMap { all(it.semanticsOwner.unmergedRootSemanticsNode) }

    private fun texts() = nodes().mapNotNull { n -> n.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text } }

    /** Composes [content] with [vs] as the live state, runs [check], then tears the activity down (android-general.md). */
    private fun compose(vs: VehicleState, content: @Composable () -> Unit, check: () -> Unit) {
        OpenRSDashApp.instance.liveTelemetry.showForTest(vs)
        ThermalReadinessSession.reset()
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        val c = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            c.get().setContent { content() }
            idle(80)
            check()
        } finally {
            c.pause().stop().destroy()
            idle(8)
        }
    }

    private val driving get() = demo(DemoScenario.DRIVING, 9_500)

    @Test fun `PERF shows the plain captions and none of the engineering ones`() = compose(driving,
        { PerfPage(driving, UserPrefs(), onReset = {}) }) {
        val shown = texts()
        listOf("THROTTLE", "THROTTLE TARGET", "BOOST", "BOOST TARGET", "WASTEGATE", "DENSITY ALTITUDE", "OCTANE ADJUST")
            .forEach { assertTrue("$it not on PERF", it in shown) }
        listOf("ETC ACT", "ETC DES", "TIP ACT", "TIP DES", "WGDC", "DENS ALT", "OAR")
            .forEach { assertTrue("$it still on PERF", it !in shown) }
        assertTrue(shown.none { "TIP" in it.split(' ', ',', '(', ')') })
    }

    @Test fun `a tap on a PERF reading opens its sentence, and TalkBack names the action`() = compose(driving,
        { PerfPage(driving, UserPrefs(), onReset = {}) }) {
        val sentence = perfInfo("OCTANE ADJUST")!!
        assertTrue(sentence !in texts())
        val action = nodes().first { it.config.getOrNull(SemanticsActions.OnClick)?.label == "What is OCTANE ADJUST" }
        action.config[SemanticsActions.OnClick].action!!.invoke()
        idle(40)
        assertTrue("the sentence is not shown", sentence in texts())
    }

    /** DRIVING mid-pull with knock retard read on cylinders 1 and 4, as a poller reply: counted and logged as before. */
    private fun knocking(): VehicleState {
        val vs = driving.copy(ignCorrCyl1 = 2.4, ignCorrCyl4 = 1.6)
            .markFresh("ignCorrCyl1", "ignCorrCyl2", "ignCorrCyl3", "ignCorrCyl4", now = System.currentTimeMillis())
        OpenRSDashApp.instance.liveTelemetry.onObdReply(vs)
        assertTrue("the knock count still runs", OpenRSDashApp.instance.knockEventCount.value > 0)
        return vs
    }

    @Test fun `PERF shows no knock reading, badge or chart while the readings are unconfirmed (#824)`() {
        val vs = knocking()
        compose(vs, { PerfPage(vs, UserPrefs(), onReset = {}) }) {
            val shown = texts()
            assertTrue("PERF composed", "TIMING" in shown)
            assertTrue(shown.filter { it.contains("KNOCK") || it.startsWith("CYL ") }.toString(),
                shown.none { it.contains("KNOCK") || it.startsWith("CYL ") })
        }
    }

    @Test fun `DRIVE shows no knock alert while the readings are unconfirmed (#824)`() {
        val vs = knocking()
        compose(vs, { DrivePage(vs = vs, p = UserPrefs(), link = com.openrs.dash.ui.LinkUi.LIVE) }) {
            val shown = texts()
            assertTrue("DRIVE composed", shown.any { it.contains("VEHICLE") })
            assertTrue(shown.filter { it.contains("KNOCK") }.toString(), shown.none { it.contains("KNOCK") })
        }
    }

    @Test fun `THERMAL - ENGINE OIL carries no INFERRED tag`() {
        val warm = demo(DemoScenario.WARNING, 50_000)
        compose(warm, { TempsPage(warm, UserPrefs()) }) {
            val shown = texts()
            assertTrue("ENGINE OIL" in shown)
            assertTrue(shown.none { it.contains("INFERRED") })
        }
    }

    @Test fun `a reading's tag is amber by default and grey when it is no warning`() {
        var stale = Color.Unspecified; var legacy = Color.Unspecified; var dim = Color.Unspecified; var warn = Color.Unspecified
        compose(VehicleState(), {
            stale = Readout("OIL LIFE", "68%", sub = "STALE 12s").tagColor()
            legacy = Readout("PEAK BOOST", "21.8 psi", sub = "source not recorded", subColor = Dim).tagColor()
            dim = Dim; warn = WarnInk
        }) {}
        assertEquals(warn, stale)
        assertEquals(dim, legacy)
    }
}
