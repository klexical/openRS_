package com.openrs.dash

import com.openrs.dash.data.BoostReading
import com.openrs.dash.data.BoostSource
import com.openrs.dash.data.PerformanceTimer
import com.openrs.dash.data.PerformanceTimer.State
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/** The timer's start and end (#718): a launch with no frame between 3 and 5 km/h, and a run that never finishes. */
class PerformanceTimerLaunchTest {
    private val none = BoostReading(BoostSource.NONE, null)
    private var nowMs = 0L

    @Before fun setUp() {
        PerformanceTimer.resetSession()
        nowMs = 1_000L
        PerformanceTimer.nanoTime = { nowMs * 1_000_000L }
    }
    @After fun tearDown() { PerformanceTimer.nanoTime = System::nanoTime; PerformanceTimer.resetSession() }

    private fun frame(kph: Double) = PerformanceTimer.onSpeedUpdate(kph, 3000.0, none)

    @Test fun `a launch from rest starts the run when no frame lands between 3 and 5 kph`() {
        PerformanceTimer.arm()
        frame(0.0); frame(2.9)
        frame(5.1)                                   // the next frame is already past the old window: it cancelled the run
        assertEquals(State.RUNNING, PerformanceTimer.state.value)
    }

    @Test fun `armed while already moving still disarms`() {
        PerformanceTimer.arm()
        frame(40.0)
        assertEquals(State.IDLE, PerformanceTimer.state.value)
    }

    @Test fun `a run that never reaches 60 mph is abandoned with no result`() {
        PerformanceTimer.arm()
        frame(0.0); frame(3.5)
        nowMs += 30_000L; frame(40.0)
        assertEquals(State.RUNNING, PerformanceTimer.state.value)
        nowMs += PerformanceTimer.MAX_RUN_MS; frame(50.0)
        assertEquals(State.IDLE, PerformanceTimer.state.value)
        nowMs += 1_000L; frame(100.0)                // 60 mph reached later is not a 0-60 time
        assertNull(PerformanceTimer.result.value)
        assertNull(PerformanceTimer.best60Ms.value)
    }

    @Test fun `a normal run is timed on the run's clock`() {
        PerformanceTimer.arm()
        frame(0.0); frame(4.0)
        nowMs += 5_200L; frame(97.0)
        assertEquals(5_200L, PerformanceTimer.best60Ms.value)
    }

    @Test fun `frames that resume at road speed after a gap do not start a run`() {
        PerformanceTimer.arm()
        frame(0.0)
        nowMs += 20_000L; frame(80.0)                // the link was down; the car pulled away unseen
        assertEquals(State.IDLE, PerformanceTimer.state.value)
        nowMs += 1_000L; frame(97.0)
        assertNull(PerformanceTimer.best60Ms.value)
    }

    @Test fun `after a gap a frame still inside the 3 to 5 kph window starts the run, as before`() {
        PerformanceTimer.arm()
        frame(0.0)
        nowMs += 20_000L; frame(4.0)
        assertEquals(State.RUNNING, PerformanceTimer.state.value)
    }

    // ── #746: a run that goes back to rest, and a run that has its 0-60 split ──

    @Test fun `a run that returns to rest before 60 mph starts over at the next launch`() {
        PerformanceTimer.arm()
        frame(0.0); frame(4.0)                       // rolling forward to the line starts the clock
        assertEquals(State.RUNNING, PerformanceTimer.state.value)
        nowMs += 1_000L; frame(0.0)                  // stopped at the line: no run
        assertEquals(State.ARMED, PerformanceTimer.state.value)
        assertEquals(0L, PerformanceTimer.elapsedMs.value)
        nowMs += 20_000L; frame(0.0)
        nowMs += 10L; frame(4.0)                     // the launch
        assertEquals(State.RUNNING, PerformanceTimer.state.value)
        nowMs += 5_000L; frame(97.0)
        assertEquals("timed from the launch, not from the roll to the line", 5_000L, PerformanceTimer.best60Ms.value)
    }

    @Test fun `a run with its 0-60 split finishes by itself once the car is clearly below 60 mph`() {
        PerformanceTimer.arm()
        frame(0.0); frame(4.0)
        nowMs += 5_200L; frame(97.0)                 // 60 mph
        nowMs += 500L; frame(95.0)                   // a gear change's dip just under 60 mph keeps the run open for 100
        assertEquals(State.RUNNING, PerformanceTimer.state.value)
        nowMs += 3_000L; frame(80.0)                 // lifted: the run is its 0-60
        assertEquals(State.FINISHED, PerformanceTimer.state.value)
        assertEquals(5_200L, PerformanceTimer.result.value?.zeroTo60Ms)
        assertNull(PerformanceTimer.result.value?.zeroTo100Ms)
        assertEquals("a tap on STOP AT 60 a moment later finishes nothing, so nothing is saved twice", false, PerformanceTimer.finishAt60())
        assertEquals("ARM is offered again", true, PerformanceTimer.arm())
    }

    @Test fun `the frame that ends a run hands the run over, so an ARM tap right after cannot lose it`() {
        PerformanceTimer.arm()
        frame(0.0); frame(4.0)
        nowMs += 5_200L; frame(97.0)
        nowMs += 3_000L
        val closed = frame(80.0)                     // the run closes on its split
        PerformanceTimer.arm()                       // the tap lands before the frame path saves: the shown result is cleared
        assertNull(PerformanceTimer.result.value)
        assertEquals(5_200L, closed.finishedRun?.zeroTo60Ms)

        frame(0.0); frame(4.0)
        nowMs += 5_000L; frame(97.0)
        nowMs += 6_000L; frame(161.0)
        nowMs += 4_000L
        val twoHundred = frame(201.0)                // 200 km/h ends the run (#469)
        PerformanceTimer.arm()
        assertEquals(11_000L, twoHundred.finishedRun?.zeroTo100Ms)
        assertNull("a frame that ends nothing hands nothing over", frame(0.0).finishedRun)
    }

    @Test fun `finishing at 60 by hand says it finished the run`() {
        PerformanceTimer.arm()
        frame(0.0); frame(4.0)
        assertEquals("no split yet", false, PerformanceTimer.finishAt60())
        nowMs += 5_200L; frame(97.0)
        assertEquals(true, PerformanceTimer.finishAt60())
        assertEquals(false, PerformanceTimer.finishAt60())
    }

    @Test fun `a gear change's dip does not cost the 0-100`() {
        PerformanceTimer.arm()
        frame(0.0); frame(4.0)
        nowMs += 5_200L; frame(97.0)
        nowMs += 300L; frame(95.5)
        nowMs += 6_000L; frame(161.0)
        nowMs += 4_000L; frame(201.0)
        assertEquals(State.FINISHED, PerformanceTimer.state.value)
        assertEquals(11_500L, PerformanceTimer.result.value?.zeroTo100Ms)
    }

    @Test fun `a captured 0-60 split is the result once the time limit passes`() {
        PerformanceTimer.arm()
        frame(0.0); frame(4.0)
        nowMs += 5_200L; frame(97.0)
        nowMs += PerformanceTimer.MAX_RUN_MS; frame(120.0)           // still above 60 mph, never reached 100
        assertEquals(State.FINISHED, PerformanceTimer.state.value)
        assertEquals(5_200L, PerformanceTimer.result.value?.zeroTo60Ms)
        assertNull(PerformanceTimer.result.value?.zeroTo100Ms)
    }

    @Test fun `100 mph reached after the time limit is no 0-100 time - the run is its 0-60`() {
        PerformanceTimer.arm()
        frame(0.0); frame(4.0)
        nowMs += 5_200L; frame(97.0)
        nowMs += PerformanceTimer.MAX_RUN_MS; frame(165.0)
        assertNull(PerformanceTimer.best100Ms.value)
        assertEquals(State.FINISHED, PerformanceTimer.state.value)
        assertEquals(5_200L, PerformanceTimer.result.value?.zeroTo60Ms)
        assertNull(PerformanceTimer.result.value?.zeroTo100Ms)
    }
}
