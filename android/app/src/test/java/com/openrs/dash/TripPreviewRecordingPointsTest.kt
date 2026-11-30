package com.openrs.dash

import com.openrs.dash.demo.TripPreview
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * #520: the emulator smoke's TRIP frame check (scripts/demo-smoke.sh) sends `--es trippreview recording:3600`, a recording
 * whose recent points hold an hour at 1 Hz, the size the recorder republishes on a real drive. Plain `recording` keeps the
 * screenshot frames' 160 points 5 s apart.
 */
@RunWith(RobolectricTestRunner::class)
class TripPreviewRecordingPointsTest {
    @After fun off() { TripPreview.apply("off") }

    @Test fun `recording 3600 - an hour of 1 Hz points, all in the past`() {
        assertTrue(TripPreview.apply("recording:3600"))
        val now = 1_800_000_000_000L
        val s = TripPreview.driveState(paused = false, now = now)
        assertEquals(3600, s.recentPoints.size)
        assertEquals(3600, s.totalPointCount)
        val steps = s.recentPoints.zipWithNext { a, b -> b.timestamp - a.timestamp }.toSet()
        assertEquals(setOf(1_000L), steps)
        assertTrue("a point after now", s.recentPoints.last().timestamp < now)
        assertTrue("the drive starts after its first point", s.startTime <= s.recentPoints.first().timestamp)
    }

    @Test fun `plain recording stays 160 points 5 s apart, and a later value clears the count`() {
        assertTrue(TripPreview.apply("recording:3600"))
        assertTrue(TripPreview.apply("off"))
        assertNull(TripPreview.recordingPoints)
        assertTrue(TripPreview.apply("recording"))
        val s = TripPreview.driveState(paused = false, now = 1_800_000_000_000L)
        assertEquals(160, s.recentPoints.size)
        assertEquals(5_000L, s.recentPoints[1].timestamp - s.recentPoints[0].timestamp)
    }

    @Test fun `a count out of range or not a number is refused`() {
        for (bad in listOf("recording:1", "recording:0", "recording:7201", "recording:x", "recording:")) {
            assertFalse(bad, TripPreview.apply(bad))
        }
        assertTrue(TripPreview.apply("recording:7200"))
    }
}
