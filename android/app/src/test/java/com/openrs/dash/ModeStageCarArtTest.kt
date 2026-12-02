package com.openrs.dash

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.test.core.app.ApplicationProvider
import com.openrs.dash.ui.SIL
import com.openrs.dash.ui.STAGE_CAR_ART
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The Mode stage's car art blends into the scene: no box around the car. The splash art the stage used to draw carries
 * its own near-black backdrop (an opaque rectangle with a soft frame), which showed on the stage as a dark square around
 * the car. Outside the car's body outline ([SIL], the same outline the stage draws the dark body with), the stage's art
 * may only add light: drawn over a grey scene brighter than any of the stage's own backdrop it never makes it darker
 * (by luminance: coloured light over grey lowers the other channels a little, the eye reads the sum), and it is fully
 * see-through at its own edges.
 * Decodes the art the stage actually draws ([STAGE_CAR_ART]).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = OpenRSDashApp::class)
class ModeStageCarArtTest {

    private val art: Bitmap by lazy {
        val res = ApplicationProvider.getApplicationContext<android.content.Context>().resources
        BitmapFactory.decodeResource(res, STAGE_CAR_ART, BitmapFactory.Options().apply { inScaled = false })
    }

    private val outline: List<Pair<Double, Double>> by lazy {
        val right = SIL.map { (x, y) -> x + .5 to y + .5 }
        right + SIL.reversed().map { (x, y) -> 300 - x + .5 to y + .5 }
    }

    private fun inside(x: Double, y: Double): Boolean {
        var c = false
        var j = outline.size - 1
        for (i in outline.indices) {
            val (xi, yi) = outline[i]; val (xj, yj) = outline[j]
            if ((yi > y) != (yj > y) && x < (xj - xi) * (y - yi) / (yj - yi) + xi) c = !c
            j = i
        }
        return c
    }

    /** Clear of the body by at least 2 px (its antialiased edge belongs to neither side). */
    private fun outsideBody(x: Int, y: Int): Boolean {
        val cx = x + .5; val cy = y + .5
        return (-2..2).all { dx -> (-2..2).all { dy -> !inside(cx + dx, cy + dy) } }
    }

    @Test fun `the art is the car's own size`() {
        assertEquals(300, art.width)
        assertEquals(360, art.height)
    }

    @Test fun `outside the body the art never darkens the scene behind it`() {
        val scene = 32.0 // grey, brighter than the stage's dark backdrop, so a dark rectangle shows as darker
        var worst = 0.0
        var at = ""
        for (y in 0 until art.height) for (x in 0 until art.width) {
            if (!outsideBody(x, y)) continue
            val p = art.getPixel(x, y)
            val a = (p ushr 24) / 255.0
            val lum = .3 * ((p shr 16) and 0xFF) + .59 * ((p shr 8) and 0xFF) + .11 * (p and 0xFF)
            val drop = scene - (a * lum + (1 - a) * scene)
            if (drop > worst) { worst = drop; at = "($x, $y)" }
        }
        assertTrue("the art darkens the scene by ${"%.1f".format(worst)} levels at $at outside the car: a box shows " +
            "around it", worst <= 2.0)
    }

    @Test fun `the art's edges are fully see-through`() {
        val ring = 4
        for (y in 0 until art.height) for (x in 0 until art.width) {
            if (minOf(x, y, art.width - 1 - x, art.height - 1 - y) >= ring) continue
            assertEquals("alpha at ($x, $y), in the art's outer $ring px: its edge would show", 0, art.getPixel(x, y) ushr 24)
        }
    }
}
