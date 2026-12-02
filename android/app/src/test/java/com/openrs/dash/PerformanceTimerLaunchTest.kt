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

    @Test fun `a captured 0-60 split outlives the time limit and can still be taken`() {
        PerformanceTimer.arm()
        frame(0.0); frame(4.0)
        nowMs += 5_200L; frame(97.0)
        nowMs += PerformanceTimer.MAX_RUN_MS; frame(30.0)
        assertEquals(State.RUNNING, PerformanceTimer.state.value)
        PerformanceTimer.finishAt60()
        assertEquals(5_200L, PerformanceTimer.result.value?.zeroTo60Ms)
    }

    @Test fun `100 mph reached after the time limit is no 0-100 time - the 0-60 split can still be taken`() {
        PerformanceTimer.arm()
        frame(0.0); frame(4.0)
        nowMs += 5_200L; frame(97.0)
        nowMs += PerformanceTimer.MAX_RUN_MS; frame(165.0)
        assertNull(PerformanceTimer.best100Ms.value)
        assertEquals(State.RUNNING, PerformanceTimer.state.value)
        PerformanceTimer.finishAt60()
        assertEquals(5_200L, PerformanceTimer.result.value?.zeroTo60Ms)
        assertNull(PerformanceTimer.result.value?.zeroTo100Ms)
    }
}
