package com.openrs.dash

import com.openrs.dash.data.BoostReading
import com.openrs.dash.data.BoostSource
import com.openrs.dash.data.PerformanceTimer
import com.openrs.dash.data.PerformanceTimer.State
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Every run times four marks from the same speed frames (#469): 0-60 mph, 0-100 km/h, 0-100 mph and 0-200 km/h, with
 * 100-200 km/h the time between the two km/h marks. The run ends at 200 km/h, or with the marks it has once the driver
 * lifts ([PerformanceTimer.LIFT_KPH] under the run's peak). Synthetic traces on the run's own clock.
 */
class PerformanceTimerKmhTest {
    private val none = BoostReading(BoostSource.NONE, null)
    private var nowMs = 0L

    @Before fun setUp() {
        PerformanceTimer.resetSession()
        nowMs = 1_000L
        PerformanceTimer.nanoTime = { nowMs * 1_000_000L }
    }
    @After fun tearDown() { PerformanceTimer.nanoTime = System::nanoTime; PerformanceTimer.resetSession() }

    private fun frame(kph: Double) = PerformanceTimer.onSpeedUpdate(kph, 6000.0, none)
    private var launchMs = 0L
    private fun at(ms: Long, kph: Double) = run { nowMs = launchMs + ms; frame(kph) }

    /** Armed at rest, launched at t = 0 of the run (10 ms after the frame at rest). */
    private fun launch() { PerformanceTimer.arm(); nowMs += 1_000L; frame(0.0); launchMs = nowMs + 10L; at(0, 4.0) }

    @Test fun `one run times all four marks - each the first frame at or past it`() {
        launch()
        at(4_500, 96.0); at(4_600, 96.6)              // 60 mph = 96.56 km/h
        at(4_900, 99.9); at(5_000, 100.0)             // 100 km/h, exactly on the mark
        at(11_000, 160.9); at(11_100, 161.0)          // 100 mph = 160.93 km/h
        assertEquals("100 mph is no longer the end", State.RUNNING, PerformanceTimer.state.value)
        at(17_900, 199.9)
        val end = at(18_000, 200.0)                   // 200 km/h ends the run
        val run = end.finishedRun!!
        assertEquals(State.FINISHED, PerformanceTimer.state.value)
        assertEquals(4_600L, run.zeroTo60Ms)
        assertEquals(5_000L, run.zeroTo100KmhMs)
        assertEquals(11_100L, run.zeroTo100Ms)
        assertEquals(18_000L, run.zeroTo200KmhMs)
        assertEquals(13_000L, run.hundredTo200KmhMs)
    }

    @Test fun `a lift between the marks ends the run with the marks it reached`() {
        launch()
        at(4_600, 97.0); at(5_000, 100.5)
        at(8_000, 140.0)
        at(8_300, 133.0)                              // a gear change's dip, 7 km/h under the peak: still running
        assertEquals(State.RUNNING, PerformanceTimer.state.value)
        at(9_000, 145.0)
        val end = at(10_000, 136.9)                   // 8.1 km/h under the 145 peak: lifted
        val run = end.finishedRun!!
        assertEquals(4_600L, run.zeroTo60Ms)
        assertEquals(5_000L, run.zeroTo100KmhMs)
        assertNull("never reached 100 mph", run.zeroTo100Ms)
        assertNull("never reached 200 km/h", run.zeroTo200KmhMs)
        assertNull(run.hundredTo200KmhMs)
    }

    @Test fun `a lift past 60 mph but short of 100 kph ends the run with no km h time`() {
        launch()
        at(4_600, 97.0); at(5_000, 98.0)
        val run = at(6_000, 89.0).finishedRun!!       // 9 km/h under the peak
        assertEquals(4_600L, run.zeroTo60Ms)
        assertNull(run.zeroTo100KmhMs)
    }

    @Test fun `a km h mark reached after the time limit is no time`() {
        launch()
        at(4_600, 97.0); at(5_000, 100.0)
        at(PerformanceTimer.MAX_RUN_MS + 1, 201.0)    // past the limit: the run ends with what it had
        val run = PerformanceTimer.result.value!!
        assertEquals(State.FINISHED, PerformanceTimer.state.value)
        assertEquals(5_000L, run.zeroTo100KmhMs)
        assertNull(run.zeroTo200KmhMs)
        assertNull(PerformanceTimer.best100To200KmhMs.value)
    }

    @Test fun `stopping by hand under km h needs the 100 km h mark - under mph the 60 mph mark, as before`() {
        launch()
        at(4_600, 97.0)                               // 60 mph, short of 100 km/h
        assertFalse(PerformanceTimer.finishAt60(kmh = true))
        assertEquals(State.RUNNING, PerformanceTimer.state.value)
        at(5_000, 100.0)
        assertTrue(PerformanceTimer.finishAt60(kmh = true))
        assertEquals(5_000L, PerformanceTimer.result.value?.zeroTo100KmhMs)

        launch()
        at(4_600, 97.0)
        assertTrue("mph: the 60 mph mark is enough", PerformanceTimer.finishAt60())
    }

    @Test fun `session bests are kept per mark and cleared with the session`() {
        launch(); at(5_000, 100.0); at(10_000, 161.0); at(18_000, 200.0)       // 0-100 5.0, 100-200 13.0
        launch(); at(4_800, 100.0); at(9_000, 161.0); at(19_000, 200.0)        // 0-100 4.8, 100-200 14.2
        assertEquals(4_800L, PerformanceTimer.best100KmhMs.value)
        assertEquals(13_000L, PerformanceTimer.best100To200KmhMs.value)
        assertEquals(9_000L, PerformanceTimer.best100Ms.value)
        PerformanceTimer.resetSession()
        assertNull(PerformanceTimer.best100KmhMs.value)
        assertNull(PerformanceTimer.best100To200KmhMs.value)
    }
}
