package com.openrs.dash

import com.openrs.dash.data.AutoStopWatch
import com.openrs.dash.data.AutoStopWatch.Event
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The auto-stop watch's rule on made-up readings (#799). What an engine auto-stop looks like on CAN is the rule's own
 * reading (0x090 keeps arriving and reads the engine stopped, then running): no capture of a car where start-stop runs
 * stands behind these.
 */
class AutoStopWatchTest {
    private val w = AutoStopWatch()
    private var t = 1_000_000L

    @Test fun prolongedUnconfirmedMotionOrAnInvalidClockDropsTheStand() {
        at(0)
        repeat(5) {
            t += 1_000
            assertEquals(emptyList<Event>(), w.onSample(t, true, 40.0, 0, 800.0, 0, 7, pendingSpeed = true))
        }
        assertEquals(emptyList<Event>(), at(1_000, kph = 40.0))
        at(100)
        assertEquals(emptyList<Event>(), at(6_000, kph = 10.0, speedAge = -1))
        at(100)
        assertEquals(emptyList<Event>(), at(6_000, kph = 10.0, rpmAge = -1))
    }

    /** One reading [afterMs] later, with speed and rpm frames just heard unless an age says otherwise. */
    private fun at(afterMs: Long, switchOn: Boolean? = true, kph: Double = 0.0, rpm: Double = 800.0,
                   speedAge: Long? = 100, rpmAge: Long? = 100, ign: Int = 7): List<Event> {
        t += afterMs
        return w.onSample(t, switchOn, kph, speedAge, rpm, rpmAge, ign)
    }

    @Test fun `a standstill of 5 s with the switch on is one stop, counted when the car moves off`() {
        assertEquals(emptyList<Event>(), at(0))
        assertEquals("still standing: nothing yet", emptyList<Event>(), at(6_000))
        assertEquals(listOf(Event.Stop(standMs = 6_500, autoStops = 0)), at(500, kph = 4.0))
        assertEquals("the next reading starts nothing new while moving", emptyList<Event>(), at(500, kph = 20.0))
    }

    @Test fun `a standstill shorter than 5 s is not counted`() {
        at(0); at(4_000)
        assertEquals(emptyList<Event>(), at(900, kph = 3.0))
    }

    @Test fun `the engine stopping and running again while standing is an auto-stop, seen at the restart`() {
        at(0, ign = 7)
        at(3_000, rpm = 0.0, ign = 7)                       // 0x090 keeps arriving and reads the engine stopped
        assertEquals(emptyList<Event>(), at(4_000, rpm = 0.0, ign = 6))
        assertEquals(listOf(Event.AutoStop(offMs = 8_000, intoStandMs = 3_000, ignition = setOf(6, 7))), at(4_000, rpm = 850.0))
        assertEquals(listOf(Event.Stop(standMs = 12_000, autoStops = 1)), at(1_000, kph = 5.0))
    }

    @Test fun `a short standstill in which the engine stopped and ran again is counted as a stop too`() {
        at(0); at(1_000, rpm = 0.0)
        assertEquals(listOf(Event.AutoStop(offMs = 1_600, intoStandMs = 1_000, ignition = setOf(7))), at(1_600, rpm = 800.0))
        assertEquals(listOf(Event.Stop(standMs = 3_000, autoStops = 1)), at(400, kph = 5.0))
    }

    @Test fun `one low reading between two running ones is not an auto-stop`() {
        at(0); at(2_000, rpm = 0.0)
        assertEquals(emptyList<Event>(), at(500, rpm = 800.0))
        assertEquals(listOf(Event.Stop(standMs = 6_000, autoStops = 0)), at(3_500, kph = 5.0))
    }

    @Test fun `cranking speed is neither stopped nor running`() {
        at(0); at(2_000, rpm = 0.0); at(2_000, rpm = 250.0)
        assertEquals("the stop is timed to the first running reading", listOf(Event.AutoStop(2_500, 2_000, setOf(7))), at(500, rpm = 700.0))
    }

    @Test fun `the switch off or unknown starts no stop`() {
        at(0, switchOn = false); at(8_000, switchOn = false)
        assertEquals(emptyList<Event>(), at(500, switchOn = false, kph = 5.0))
        at(0, switchOn = null); at(8_000, switchOn = null)
        assertEquals(emptyList<Event>(), at(500, switchOn = null, kph = 5.0))
    }

    @Test fun `switching off while standing ends the stop there - an engine stop after it is not an auto-stop`() {
        at(0)
        assertEquals(listOf(Event.Stop(standMs = 6_000, autoStops = 0)), at(6_000, switchOn = false))
        at(1_000, switchOn = false, rpm = 0.0)
        assertEquals(emptyList<Event>(), at(5_000, switchOn = false, rpm = 800.0))
    }

    /**
     * The switch's report going unknown (0x2D8 older than its freshness limit) ends the standstill like the switch
     * going off: a stop is counted only while the car says the switch is on. If a car pauses 0x2D8 while its engine is
     * auto-stopped, no auto-stop can be seen there; whether one does is not checked (#799).
     */
    @Test fun `the switch's report going unknown while standing ends the stop there - an engine stop after it is not seen`() {
        at(0)
        assertEquals(listOf(Event.Stop(standMs = 6_000, autoStops = 0)), at(6_000, switchOn = null))
        at(1_000, switchOn = null, rpm = 0.0)
        assertEquals(emptyList<Event>(), at(5_000, switchOn = null, rpm = 800.0))
        assertEquals("nothing more is counted when it moves off", emptyList<Event>(), at(1_000, switchOn = null, kph = 5.0))
    }

    @Test fun `an engine stop under way when the switch's report goes unknown is not an auto-stop`() {
        at(0); at(2_000, rpm = 0.0)
        assertEquals(listOf(Event.Stop(standMs = 6_000, autoStops = 0)), at(4_000, switchOn = null, rpm = 0.0))
        assertEquals(emptyList<Event>(), at(2_000, switchOn = true, rpm = 800.0))
    }

    @Test fun `a standstill that begins with the engine off is not a stop (key on, engine not started)`() {
        at(0, rpm = 0.0); at(8_000, rpm = 0.0)
        assertEquals(emptyList<Event>(), at(500, kph = 5.0, rpm = 0.0))
    }

    @Test fun `0x090 silent 10 s is the ignition going off - the standstill is dropped uncounted`() {
        at(0); at(6_000)
        assertEquals(emptyList<Event>(), at(10_000, rpmAge = 10_100))
        assertEquals("nothing is left to count", emptyList<Event>(), at(500, kph = 5.0))
    }

    @Test fun `the speed no longer heard drops the standstill uncounted`() {
        at(0); at(6_000)
        assertEquals(emptyList<Event>(), at(3_500, speedAge = 3_600))
        assertEquals(emptyList<Event>(), at(500, kph = 5.0))
    }

    @Test fun `no speed or rpm frame on this connection starts nothing`() {
        at(0, speedAge = null); at(8_000, rpmAge = null)
        assertEquals(emptyList<Event>(), at(500, kph = 5.0))
    }

    @Test fun `a new connection drops a standstill under way`() {
        at(0); at(6_000)
        w.reset()
        assertEquals(emptyList<Event>(), at(500, kph = 5.0))
    }
}
