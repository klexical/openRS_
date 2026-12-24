package com.openrs.dash

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.graphics.toArgb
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

    private lateinit var decor: View
    private val shown = androidx.compose.runtime.mutableStateOf(VehicleState())

    @After fun tearDown() = idle(8)

    private fun idle(frames: Int) = repeat(frames) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16)) }

    private fun nodes(root: SemanticsNode): List<SemanticsNode> = listOf(root) + root.children.flatMap { nodes(it) }

    private fun composeRoot(v: View): ViewRootForTest? = v as? ViewRootForTest
        ?: (v as? ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { composeRoot(g.getChildAt(it)) } }

    private fun <T> composed(vs: VehicleState, block: (all: () -> List<SemanticsNode>) -> T): T {
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        decor = controller.get().window.decorView
        shown.value = vs
        controller.get().setContent {
            MaterialTheme(colorScheme = darkColorScheme(background = Bg, surface = Surf, primary = Accent)) {
                Column { GForceSection(shown.value, onReset = {}) }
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
            assertTrue("NOT CONNECTED" in texts(all()))
            val chart = all().firstOrNull { it.config.getOrNull(SemanticsActions.OnClick)?.label == "Show the session review" }
            assertTrue(chart == null || chart.config.getOrNull(SemanticsProperties.Disabled) != null)
            assertTrue(texts(all()).none { it == "0.50" })
        }
    }

    private fun pair(gap: Long, lateral: Double = 0.16, longitudinal: Double = 0.16): VehicleState {
        val first = VehicleState(isConnected = true, lateralG = lateral, lastUpdate = 10_000)
            .withPeaksUpdated(0x180, 1_000_000_000L, 1_000_000_000L)
        return first.copy(longitudinalG = longitudinal, lastUpdate = 10_100)
            .withPeaksUpdated(0x160, 1_100_000_000L, 1_000_000_000L + gap)
    }

    @Test fun separatedMeasurementsKeepBothReadingsWithoutALiveDiagonal() {
        composed(pair(5_000_000_000L)) { all ->
            val labels = texts(all())
            assertEquals(2, labels.count { it == "0.16" })
            assertTrue("$labels", "— —" in labels && "0.23" !in labels && "PEAK 0.00" in labels)
            chartTap(all())!!.action!!.invoke()
            idle(8)
            assertTrue("LIVE — —" in texts(all()) && "LIVE 0.23" !in texts(all()))
        }
    }

    @Test fun plotDoesNotDrawTheUnsupportedDotWedgeOrReviewTrail() {
        // Keep the corner numbers and reach unchanged. Only a drawn vector in the chart
        // can distinguish these opposite lateral signs. Compare the real native Canvas.
        fun plot(lat: Double, gap: Long): List<IntArray> {
            val pixels = mutableListOf<IntArray>()
            val sample = pair(gap, lat)
            // Hold the independent left and right peak markers at the same positions in review.
            val history = sample.session.gReach.copy(peakLeft = 0.16f, peakRight = 0.16f)
            composed(sample.copy(session = sample.session.copy(gReach = history))) { all ->
                fun capture() { pixels += plotPixels(all()) }
                capture()
                chartTap(all())!!.action!!.invoke()
                idle(8)
                capture()
            }
            return pixels
        }
        fun differences(gap: Long): List<Int> = plot(0.16, gap).zip(plot(-0.16, gap)) { a, b ->
            assertEquals(a.size, b.size)
            a.indices.count { a[it] != b[it] }
        }
        val valid = differences(2_000_000_000L)
        assertTrue("$valid", valid.all { it > 0 })
        assertEquals(listOf(0, 0), differences(5_000_000_000L))
    }

    @Test fun exactTwoSecondPairStillRendersItsLiveAndPeakValues() {
        composed(pair(2_000_000_000L)) { all ->
            val labels = texts(all())
            assertTrue("$labels", "0.23" in labels && "PEAK 0.23" in labels)
        }
    }

    private fun plotPixels(all: List<SemanticsNode>, fraction: Float = 0.68f): IntArray {
        val tap = checkNotNull(chartTap(all)?.label)
        val bounds = all.single { it.config.getOrNull(SemanticsActions.OnClick)?.label == tap }.boundsInWindow
        val size = (bounds.width * fraction).toInt()
        val bitmap = android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(bitmap)
        canvas.translate(size / 2f - bounds.center.x, size / 2f - bounds.center.y)
        decor.draw(canvas)
        val pixels = IntArray(size * size).also { bitmap.getPixels(it, 0, size, 0, 0, size, size) }
        bitmap.recycle()
        return pixels
    }

    // Deliver both axes before recomposing so the intermediate unpaired frame is never observed by Compose.
    private fun endpoints(gap: Long, reconnect: Boolean = false): Pair<VehicleState, VehicleState> {
        val feed = com.openrs.dash.data.LiveTelemetry()
        feed.setLink(true, false)
        val awake = System.nanoTime()
        val start = 10_000_000_000L
        fun pair(dx: Double, dy: Double, ns: Long): VehicleState {
            val receipt = awake + minOf(ns, 100_000_000L)
            feed.onCanFrame(0x180, 1.0, receipt, start + ns) { it.copy(lateralG = dx) }
            feed.onCanFrame(0x160, 1.0, receipt, start + ns) { it.copy(longitudinalG = dy) }
            return feed.readings.value
        }
        val before = pair(0.16, 0.0, 0L)
        if (reconnect) feed.newConnection(com.openrs.dash.data.LiveTelemetry.Start.AUTOMATIC)
        return before to pair(0.0, 0.16, gap)
    }

    private fun trace(gap: Long, reconnect: Boolean = false) {
        val (from, to) = endpoints(gap, reconnect)
        val trail = com.openrs.dash.ui.GForceTrail()
        trail.observe(checkNotNull(from.controlReceipts.gVector))
        trail.observe(checkNotNull(to.controlReceipts.gVector))
        assertEquals(0.16f, to.session.gReach.peakRight, 0f)
        assertEquals(0.16f, to.session.gReach.peakAccel, 0f)
        val points = trail.points()
        assertEquals(0f to 0.16f, points.last())
        if (gap > 2_000_000_000L || reconnect) {
            assertTrue("$points", points.size == 1 || points[points.lastIndex - 1] == null)
        } else assertEquals(listOf(0.16f to 0f, 0f to 0.16f), points)
    }

    @Test fun coalescedAxisGapCannotCreateADiagonalTrail() = trace(5_000_000_000L)
    @Test fun coalescedAxisGapIsExactToOneNanosecond() = trace(2_000_000_001L)
    @Test fun coalescedAxisPairAtTwoSecondsIsContinuous() = trace(2_000_000_000L)
    @Test fun reconnectBreaksBeforeTheSamplingThrottle() = trace(20_000_000L, reconnect = true)

    private fun renderedTransition(gap: Long, reconnect: Boolean = false) {
        val (from, to) = endpoints(gap, reconnect)
        composed(from) { all ->
            val before = plotPixels(all())
            shown.value = to
            idle(4)
            val moving = plotPixels(all())
            idle(60)
            val settled = plotPixels(all())
            assertTrue("dot must move", !before.contentEquals(settled))
            assertEquals("the spring must restart only for a new trace", reconnect || gap > 2_000_000_000L,
                moving.contentEquals(settled))
        }
    }

    @Test fun renderedDotDoesNotAnimateAcrossMissedGap() = renderedTransition(5_000_000_000L)
    @Test fun renderedDotDoesNotAnimateAcrossMissedDisconnect() = renderedTransition(175_000_000L, true)
    @Test fun renderedDotStillAnimatesWithinAnUnbrokenPair() = renderedTransition(500_000_000L)

    /** Compare the actual outer-ring text against a supported reading at a known scale.
     * The ring label is drawn on the canvas, outside the semantics tree. */
    private class ReviewPlot(val labels: List<String>, val pixels: IntArray, val dp: Float) {
        private val side = kotlin.math.sqrt(pixels.size.toDouble()).toInt()
        private val mid = side / 2
        private val radius = mid - 18 * dp

        fun outerLabel(): List<Int> = ((mid + radius - 15 * dp).toInt() until (mid + radius - 2 * dp).toInt())
            .flatMap { y -> pixels.slice(y * side + mid - (32 * dp).toInt() until y * side + mid - (4 * dp).toInt()) }

        fun ink(x: Float, y: Float, belowDp: Float = 0f): Boolean {
            val col = (mid + radius * x).toInt()
            val row = (mid - radius * y + belowDp * dp).toInt()
            return pixels[row * side + col] == com.openrs.dash.ui.Frost.toArgb()
        }
    }

    private fun reviewPlot(state: VehicleState) = composed(state) { all ->
        check(chartTap(all())!!.action!!.invoke())
        idle(90) // settle the scale, ring flash and tap feedback
        ReviewPlot(texts(all()), plotPixels(all(), 1f), decor.resources.displayMetrics.density)
    }

    @Test fun separatedOneGPeaksUseTheOneGRingWithoutInventingABest() {
        val state = pair(5_000_000_000L, 1.0, 1.0)
        val reach = state.session.gReach
        assertEquals(0f, reach.peakCombined, 0f)
        assertTrue(reach.sectors.all { it == 0f })
        val plot = reviewPlot(state)
        assertEquals(2, plot.labels.count { it == "1.00" })
        assertTrue("LIVE — —" in plot.labels && "0.00" in plot.labels)
        assertTrue("both independent markers on the rim", plot.ink(1f, 0f) && plot.ink(0f, 1f))
        val one = reviewPlot(pair(0L, 1.0, 0.0)).outerLabel()
        assertTrue("control labels must differ", one != reviewPlot(pair(0L, 0.5, 0.0)).outerLabel())
        assertTrue("1.00 g markers require the 1.00 g label on the rim", one == plot.outerLabel())
    }

    @Test fun largerIndependentPeakLeavesEarlierHalfGBestAtHalfRadius() {
        val supported = pair(0L, 0.5, 0.0)
        val state = supported.copy(lateralG = 1.0, lastUpdate = 10_200)
            .withPeaksUpdated(0x180, 1_200_000_000L, 6_000_000_000L)
        assertEquals(null, state.controlReceipts.gVector)
        assertEquals(0.5f, state.session.gReach.peakCombined, 0f)
        val plot = reviewPlot(state)
        assertTrue("1.00" in plot.labels && "0.50" in plot.labels)
        assertTrue("1.00 g axis mark on the rim", plot.ink(1f, 0f))
        // BEST is the hollow 6 dp ring around the supported point, separate from the solid peak.
        assertTrue("0.50 g BEST at half radius", plot.ink(0.5f, 0f, 6f))
        assertTrue("no BEST ring around the independent mark", !plot.ink(1f, 0f, 6f))
    }

    @Test fun supportedPairAtTwoSecondsStillSetsTheScaleFromItsMagnitude() {
        val plot = reviewPlot(pair(2_000_000_000L, 1.0, 1.0))
        assertTrue("1.41" in plot.labels)
        // sqrt(2) rounds up to 1.50 g. Each 1.00 g axis mark belongs at two-thirds radius.
        assertTrue(plot.ink(2f / 3f, 0f) && plot.ink(0f, 2f / 3f))
        assertTrue(plot.outerLabel() == reviewPlot(pair(0L, 1.5, 0.0)).outerLabel())
    }
}
