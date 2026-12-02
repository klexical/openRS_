package com.openrs.dash

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import android.view.View
import android.view.ViewGroup
import com.openrs.dash.data.VehicleState
import com.openrs.dash.ui.Accent
import com.openrs.dash.ui.Bg
import com.openrs.dash.ui.GForceSection
import com.openrs.dash.ui.Surf
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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
 * PERF's G-force chart changes between live and review only on a tap of the chart, and offers no tap while disconnected.
 * Composes the production [GForceSection] at 360 dp and taps through the semantics tree, as TalkBack would.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w360dp-h720dp-xxhdpi", application = OpenRSDashApp::class)
class GForceReviewTapTest {

    @After fun tearDown() = idle(8)

    private fun idle(frames: Int) = repeat(frames) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16)) }

    private fun nodes(root: SemanticsNode): List<SemanticsNode> = listOf(root) + root.children.flatMap { nodes(it) }

    private fun composeRoot(v: View): ViewRootForTest? = v as? ViewRootForTest
        ?: (v as? ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { composeRoot(g.getChildAt(it)) } }

    private fun <T> composed(vs: VehicleState, block: (all: () -> List<SemanticsNode>) -> T): T {
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        controller.get().setContent {
            MaterialTheme(colorScheme = darkColorScheme(background = Bg, surface = Surf, primary = Accent)) {
                Column { GForceSection(vs, onReset = {}) }
            }
        }
        try {
            idle(60)
            val root = composeRoot(controller.get().window.decorView) ?: error("no compose root")
            return block { nodes(root.semanticsOwner.unmergedRootSemanticsNode) }
        } finally {
            controller.pause().stop().destroy()
            idle(8)
        }
    }

    private fun texts(all: List<SemanticsNode>) =
        all.mapNotNull { n -> n.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text } }

    private fun chartTap(all: List<SemanticsNode>) = all.mapNotNull { it.config.getOrNull(SemanticsActions.OnClick) }
        .firstOrNull { it.label == "Show the session review" || it.label == "Show the live view" }

    @Test fun `a tap on the chart shows review and a second tap returns to live`() {
        val driving = VehicleState(isConnected = true, lateralG = 0.5, longitudinalG = -0.3).withPeaksUpdated()
        composed(driving) { all ->
            assertTrue("LIVE · TAP CHART FOR REVIEW" in texts(all()))
            assertTrue("LAT G" in texts(all()))
            assertEquals("Show the session review", chartTap(all())?.label)

            chartTap(all())!!.action!!.invoke()
            idle(8)
            assertTrue("REVIEW · TAP CHART FOR LIVE" in texts(all()))
            assertTrue("PEAK LAT G" in texts(all()))
            assertEquals("Show the live view", chartTap(all())?.label)

            chartTap(all())!!.action!!.invoke()
            idle(8)
            assertTrue("LIVE · TAP CHART FOR REVIEW" in texts(all()))
        }
    }

    @Test fun `disconnected, the chart offers no tap and shows no reading`() {
        composed(VehicleState(isConnected = false, lateralG = 0.5).withPeaksUpdated()) { all ->
            assertTrue("CONNECT TO SEE G-FORCE" in texts(all()))
            val chart = all().firstOrNull { it.config.getOrNull(SemanticsActions.OnClick)?.label == "Show the session review" }
            assertTrue(chart == null || chart.config.getOrNull(SemanticsProperties.Disabled) != null)
            assertTrue(texts(all()).none { it == "0.50" })
        }
    }
}
