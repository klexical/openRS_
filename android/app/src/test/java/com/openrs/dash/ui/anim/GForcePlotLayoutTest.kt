package com.openrs.dash.ui.anim

import com.openrs.dash.data.GReach
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * PERF's round G-force chart and the steering bar under it: the production functions that GForcePlot / SteeringBar draw
 * with. The chart is centred in its card (#689), its scale steps out with the session's peaks, each direction wedge is
 * drawn where its readings point, and the steering bar never needs a full-lock figure for the car.
 */
class GForcePlotLayoutTest {

    @Test fun `the chart's top and bottom labels name the sign of longitudinal g and no direction of travel`() {
        // Owner rule: no car fact without a named source. Which sign of 0x160 is acceleration is unconfirmed on the car.
        assertEquals("LON +", G_LABEL_LON_POSITIVE)
        assertEquals("LON −", G_LABEL_LON_NEGATIVE)
        for (label in listOf(G_LABEL_LON_POSITIVE, G_LABEL_LON_NEGATIVE)) {
            assertFalse(label, Regex("ACC|BRAKE|BRK", RegexOption.IGNORE_CASE).containsMatchIn(label))
        }
    }

    @Test fun `circle is centred in the canvas with room for the labels above and below`() {
        val c = gForceCircle(width = 936f, height = 936f, labelBand = 54f)
        assertEquals(468f, c.cx, 0f)
        assertEquals(468f, c.cy, 0f)
        assertEquals(414f, c.radius, 0f)
    }

    @Test fun `circle on a wide canvas is still centred and round`() {
        val c = gForceCircle(width = 1600f, height = 900f, labelBand = 54f)
        assertEquals(800f, c.cx, 0f)
        assertEquals(396f, c.radius, 0f)
    }

    @Test fun `scale starts at half a g and steps out by a quarter past each ring`() {
        assertEquals(0.5f, gForceScale(0f), 0f)
        assertEquals(0.5f, gForceScale(0.5f), 0f)      // on the ring is not past it
        assertEquals(0.75f, gForceScale(0.51f), 0f)
        assertEquals(1.0f, gForceScale(0.93f), 0f)
        assertEquals(1.25f, gForceScale(1.01f), 0f)
    }

    @Test fun `a wedge is centred on its direction`() {
        fun centre(sector: Int) = gSectorStartAngle(sector) + G_SECTOR_DEG / 2f
        // Canvas angles: 0 = right, 90 = down, 180 = left, -90 = up
        assertEquals(180f, centre(GReach.sectorOf(-1f, 0f)), 1e-4f)   // left
        assertEquals(90f, centre(GReach.sectorOf(0f, -1f)), 1e-4f)    // brake, down
        assertEquals(0f, centre(GReach.sectorOf(1f, 0f)), 1e-4f)      // right
        assertEquals(-90f, centre(GReach.sectorOf(0f, 1f)), 1e-4f)    // accel, up
        assertEquals(360f, G_SECTOR_DEG * GReach.SECTORS, 1e-4f)
    }

    @Test fun `steering bar scale is the first round step that holds the largest angle seen`() {
        assertEquals(90f, steeringBarScale(0f), 0f)
        assertEquals(90f, steeringBarScale(90f), 0f)
        assertEquals(180f, steeringBarScale(91f), 0f)
        assertEquals(360f, steeringBarScale(200f), 0f)
        assertEquals(540f, steeringBarScale(400f), 0f)
        assertEquals(900f, steeringBarScale(5000f), 0f)   // never past the last step
    }

    @Test fun `steering bar lights segments in proportion and never past its end`() {
        assertEquals(0, steeringSegmentsLit(0f, 90f))
        assertEquals(STEER_SEGMENTS / 2, steeringSegmentsLit(-45f, 90f))
        assertEquals(STEER_SEGMENTS, steeringSegmentsLit(90f, 90f))
        assertEquals(STEER_SEGMENTS, steeringSegmentsLit(400f, 90f))
        assertEquals(0, steeringSegmentsLit(2f, 180f))     // under half a segment
    }

    @Test fun `steering angle reads with its side`() {
        assertEquals("0°", steeringAngleText(0.3f))
        assertEquals("34° R", steeringAngleText(34.2f))
        assertEquals("120° L", steeringAngleText(-119.6f))
    }
}
