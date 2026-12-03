package com.openrs.dash

import com.openrs.dash.data.PerformanceTimer.TimerResult
import com.openrs.dash.ui.timerMarks
import com.openrs.dash.ui.timerTitle
import org.junit.Assert.assertEquals
import org.junit.Test

/** PERF's timer card shows the speed unit's pair of the same run (#469); mph keeps its wording. */
class PerfTimerMarksTest {
    private val run = TimerResult(zeroTo60Ms = 4_600, zeroTo100Ms = 11_100, zeroTo100KmhMs = 5_000, zeroTo200KmhMs = 18_000)

    @Test fun `mph shows 0-60 and 0-100 mph, unchanged`() {
        assertEquals("0-60 MPH · 0-100 MPH TIMER", timerTitle(kmh = false))
        assertEquals(("0-60 MPH" to 4_600L) to ("0-100 MPH" to 11_100L), timerMarks(run, kmh = false))
    }

    @Test fun `km h shows 0-100 and 100-200 km h of the same run`() {
        assertEquals("0-100 · 100-200 KM/H TIMER", timerTitle(kmh = true))
        assertEquals(("0-100 KM/H" to 5_000L) to ("100-200 KM/H" to 13_000L), timerMarks(run, kmh = true))
    }

    @Test fun `a mark the run never reached is null, never a converted mph time`() {
        val short = TimerResult(zeroTo60Ms = 4_600)
        assertEquals(("0-100 KM/H" to null) to ("100-200 KM/H" to null), timerMarks(short, kmh = true))
    }
}
