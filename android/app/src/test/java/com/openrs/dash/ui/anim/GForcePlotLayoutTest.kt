package com.openrs.dash.ui.anim

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * PERF's G-force square sits in the middle of its card, and the steering arc under it draws nothing offline.
 * Both run the production functions that GForcePlot / SteeringArc draw with.
 */
class GForcePlotLayoutTest {

    // A 360 dp phone at density 3: the plot canvas is ~312 dp square; "-0.50" at 9 sp + 4 dp gap ≈ 31 dp.
    private val width = 936f
    private val height = 936f
    private val label = 93f
    private val top = 66f
    private val bottom = 96f

    @Test fun `square is centred horizontally in the canvas`() {
        val sq = gForcePlotSquare(width, height, label, top, bottom)
        assertEquals(width / 2f, sq.left + sq.side / 2f, 0.5f)
    }

    @Test fun `scale numbers fit left of the square`() {
        val sq = gForcePlotSquare(width, height, label, top, bottom)
        assertTrue("left margin ${sq.left} < label $label", sq.left >= label - 0.01f)
    }

    @Test fun `square fits the height left by the label rows`() {
        val sq = gForcePlotSquare(width, height, label, top, bottom)
        assertEquals(top, sq.top, 0.01f)
        assertTrue(sq.top + sq.side <= height - bottom + 0.01f)
    }

    @Test fun `a wide canvas keeps the square centred`() {
        val sq = gForcePlotSquare(1600f, 900f, label, top, bottom)
        assertEquals(800f, sq.left + sq.side / 2f, 0.5f)
    }

    @Test fun `steering arc draws no track while offline`() {
        assertEquals(0f, steeringArcTrackAlpha(isConnected = false), 0f)
        assertTrue(steeringArcTrackAlpha(isConnected = true) > 0f)
    }
}
