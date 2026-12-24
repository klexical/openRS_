package com.openrs.dash

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.getOrNull
import com.openrs.dash.data.DrivePointEntity
import com.openrs.dash.ui.trip.DriveTimeSeries
import java.time.Duration
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** A real selector can still leave a sparse reading behind the chart border. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h914dp-xxhdpi")
class DriveTimeSeriesRenderTest {
    @Test fun firstAndLastIsolatedCommandsRemainVisibleInsideTheCard() {
        val points = listOf(0.0, -1.0, 50.0, 199.21875, 100.0).mapIndexed { i, duty ->
            DrivePointEntity(driveId = 1, timestamp = i * 1000L, lat = 0.0, lng = 0.0,
                boostSource = "NONE", wgdcPct = duty)
        }
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        fun settle() = repeat(8) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16)) }
        try {
            val activity = controller.get()
            var bottom = 0
            activity.setContent {
                Box(Modifier.fillMaxSize()) {
                    DriveTimeSeries(points, null, Modifier.onGloballyPositioned {
                        bottom = it.boundsInWindow().bottom.roundToInt()
                    })
                }
            }
            settle()
            val root = activity.window.decorView
            val density = activity.resources.displayMetrics.density
            val height = (200 * density).roundToInt()
            fun chart(): IntArray {
                val bmp = Bitmap.createBitmap(root.width, height, Bitmap.Config.ARGB_8888)
                root.draw(Canvas(bmp).apply { translate(0f, (height - bottom).toFloat()) })
                return IntArray(bmp.width * height).also {
                    bmp.getPixels(it, 0, bmp.width, 0, 0, bmp.width, height)
                }
            }
            val before = chart()
            val compose = activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as ViewGroup
            val owner = (compose.getChildAt(0) as ViewRootForTest).semanticsOwner
            fun toggle(n: SemanticsNode): Boolean {
                val click = n.config.getOrNull(SemanticsActions.OnClick)
                if (click?.label == "WGDC on") return click.action!!.invoke()
                return n.children.any { toggle(it) }
            }
            assertTrue(toggle(owner.unmergedRootSemanticsNode))
            settle()
            val after = chart()
            // Compare only the plot. Each real reading must paint near its time even at the
            // bottom left and top right. No connecting line may fill the two gaps.
            val changed = (0 until root.width).filter { x ->
                (x until before.size step root.width).any { before[it] != after[it] }
            }
            val bands = changed.map { (it * 4f / root.width).roundToInt() }.distinct()
            assertEquals(listOf(0, 2, 4), bands)
        } finally {
            controller.pause().stop().destroy()
            settle()
        }
    }
}
