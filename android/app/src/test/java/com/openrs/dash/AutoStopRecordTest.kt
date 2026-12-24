package com.openrs.dash

import com.openrs.dash.can.CanDecoder
import com.openrs.dash.data.AutoStopRecord
import com.openrs.dash.data.AutoStopWatch.Event
import com.openrs.dash.data.FuelEconomy
import com.openrs.dash.data.LiveTelemetry
import com.openrs.dash.data.PerformanceTimer
import com.openrs.dash.data.VehicleState
import com.openrs.dash.diagnostics.DiagnosticLogger
import com.openrs.dash.service.LinkOwnership
import com.openrs.dash.service.LinkSession
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * What the auto-stop watch saw is kept, logged and exported (#799): the totals GARAGE's tile shows, an event-log line
 * and a session event per stop and per engine auto-stop. The frame path is the production one ([LinkSession.onCanFrame],
 * real decode and stamping) on a made-up clock with synthetic frames.
 */
class AutoStopRecordTest {
    private class Rec : LinkSession.Recorder { override val activeDriveId: Long? = null }

    private val h = EventLogHarness()
    private val saved = mutableListOf<AutoStopRecord.Totals>()

    @Before fun start() {
        AutoStopRecord.resetForTest()
        AutoStopRecord.save = { saved += it }
        h.start()
        FuelEconomy.reset(); PerformanceTimer.resetSession(); CanDecoder.resetSessionState()
    }
    @After fun end() { h.close(); AutoStopRecord.resetForTest() }

    @Test fun `each stop and auto-stop moves the totals, is saved, and is in the event log with the totals after it`() {
        AutoStopRecord.load = { AutoStopRecord.Totals(stops = 4, autoStops = 0) }
        AutoStopRecord.onEvent(Event.AutoStop(offMs = 8_000, intoStandMs = 3_000, ignition = setOf(6, 7)))
        AutoStopRecord.onEvent(Event.Stop(standMs = 12_500, autoStops = 1))
        assertEquals(AutoStopRecord.Totals(stops = 5, autoStops = 1), AutoStopRecord.totals.value)
        assertEquals(listOf(AutoStopRecord.Totals(4, 1), AutoStopRecord.Totals(5, 1)), saved)
        val (auto, stop) = h.events()
        assertEquals("ss.autostop", auto.getString("k"))
        assertEquals(8_000L, auto.getLong("offMs")); assertEquals(3_000L, auto.getLong("intoStandMs"))
        assertEquals("6,7", auto.getString("ignition")); assertEquals(1L, auto.getLong("autoStopsTotal"))
        assertEquals("ss.stop", stop.getString("k"))
        assertEquals(12_500L, stop.getLong("standMs")); assertEquals(1L, stop.getLong("autoStops"))
        assertEquals(5L, stop.getLong("stops")); assertEquals(1L, stop.getLong("autoStopsTotal"))
        val session = DiagnosticLogger.sessionEvents.map { it.type to it.message }
        assertEquals(listOf("SS_AUTOSTOP", "SS_STOP"), session.map { it.first }.filter { it.startsWith("SS_") })
        assertTrue(session.toString(), session.any { it.second == "stood 12.5 s with the start-stop switch on, engine auto-stops in it: 1. " +
            "Totals: 5 stops, 1 auto-stops" })
    }

    @Test fun `demo mode counts nothing and writes nothing`() = EventLogHarness.inDemoMode {
        AutoStopRecord.onEvent(Event.Stop(standMs = 9_000, autoStops = 0))
        assertEquals(AutoStopRecord.Totals(), AutoStopRecord.totals.value)
        assertEquals(emptyList<AutoStopRecord.Totals>(), saved)
        assertEquals(0, h.events().size)
    }

    // ── The production frame path ─────────────────────────────────────────────────────────────────────────────────────

    private var now = 1_700_000_000_000L
    private val state = MutableStateFlow(VehicleState(isConnected = true))
    private val own = LinkOwnership()
    private val gen = own.transition { own.begin() }
    private val seen = mutableListOf<Event>()
    private val link = LinkSession(own, gen, LiveTelemetry(state), Rec(), onFrameCounted = {}, perfRunSink = {},
        onAutoStopEvent = { seen += it; AutoStopRecord.onEvent(it) }, clock = { now })

    @Test fun unconfirmedMovementCannotSplitAStand() {
        drive(6.0, 800, 0.0)
        drive(0.1, 800, 20.48)
        assertEquals(20.48, state.value.speedKph, 0.0)
        assertTrue(saved.isEmpty())
        drive(0.1, 800, 0.0)
        assertTrue(seen.isEmpty())
        drive(5.5, 800, 0.0)
        drive(0.1, 800, 20.48)
        assertTrue(saved.isEmpty())
        drive(0.1, 800, 21.0)
        assertEquals(listOf(Event.Stop(11_800, 0)), seen)
        assertEquals(listOf(AutoStopRecord.Totals(1, 0)), saved)
    }

    @Test fun pendingMovementDoesNotHideSwitchOffOrCarryThroughReconnect() {
        drive(6.0, 800, 0.0)
        drive(0.1, 800, 20.48, switchOff = true)
        assertEquals(listOf(Event.Stop(6_000, 0)), seen)
        drive(6.0, 800, 0.0)
        drive(0.1, 800, 20.48)
        link.onConnectionBack()
        drive(1.0, 800, 21.0)
        assertEquals(1, saved.size)
    }

    @Test fun missingConfirmationAndLostSpeedDropAStand() {
        drive(6.0, 800, 0.0)
        drive(0.1, 800, 20.48)
        repeat(33) {
            now += 100
            link.onCanFrame(0x090, rpm(800), 0.0)
            link.onCanFrame(0x2D8, ByteArray(8), 0.0)
        }
        drive(1.0, 800, 25.0)
        assertTrue(saved.isEmpty())
    }

    @Test fun pendingRpmCannotDelayARealDepartureIntoACountedStand() {
        drive(4.9, 800, 0.0)
        drive(0.1, 2200, 1.0)
        drive(0.1, 800, 1.0)
        assertTrue(seen.isEmpty())
        drive(5.0, 800, 0.0)
        drive(0.1, 2200, 1.0)
        assertEquals(listOf(Event.Stop(5000, 0)), seen)
    }

    @Test fun pendingSpeedCannotLengthenAnEngineOffInterval() {
        drive(1.0, 800, 0.0)
        drive(0.8, 0, 0.0)
        drive(0.1, 0, 20.48)
        now += 100
        link.onCanFrame(0x090, rpm(800), 0.0)
        drive(0.1, 800, 0.0)
        assertTrue(seen.isEmpty())
        drive(4.0, 800, 0.0)
        drive(0.1, 800, 1.0)
        assertEquals(listOf(Event.Stop(6100, 0)), seen)
    }

    private fun rpm(v: Int) = (v / 2).let { byteArrayOf(0, 0, 0xC8.toByte(), 0, (it shr 8).toByte(), it.toByte(), 0, 0) }
    private fun speed(kph: Double) = (kph * 100).toInt().let { byteArrayOf(0, 0, 0, 0, 0, 0, (it shr 8).toByte(), it.toByte()) }
    /** [seconds] of the car's broadcasts, every 100 ms: 0x090, 0x130 and 0x2D8 with these readings. */
    private fun drive(seconds: Double, rpm: Int, kph: Double, switchOff: Boolean = false) {
        repeat((seconds * 10).toInt()) {
            now += 100
            link.onCanFrame(0x090, rpm(rpm), 0.0)
            link.onCanFrame(0x130, speed(kph), 0.0)
            link.onCanFrame(0x2D8, byteArrayOf(if (switchOff) 0x80.toByte() else 0, 0, 0, 0, 0, 0, 0, 0), 0.0)
        }
    }

    @Test fun `frames of a stop with the engine running count one stop and no auto-stop`() {
        drive(2.0, rpm = 2_000, kph = 40.0)
        drive(8.0, rpm = 800, kph = 0.0)
        drive(1.0, rpm = 1_500, kph = 10.0)
        assertEquals(1, seen.size)
        assertTrue(seen.toString(), seen[0] is Event.Stop && (seen[0] as Event.Stop).autoStops == 0)
        assertEquals(AutoStopRecord.Totals(stops = 1, autoStops = 0), AutoStopRecord.totals.value)
    }

    @Test fun `frames of a stop where the engine stops and runs again count one auto-stop`() {
        drive(2.0, rpm = 2_000, kph = 40.0)
        drive(2.0, rpm = 800, kph = 0.0)
        drive(6.0, rpm = 0, kph = 0.0)
        drive(1.0, rpm = 850, kph = 0.0)
        drive(1.0, rpm = 1_500, kph = 10.0)
        assertEquals(listOf(true, false), seen.map { it is Event.AutoStop })
        assertEquals(AutoStopRecord.Totals(stops = 1, autoStops = 1), AutoStopRecord.totals.value)
    }

    @Test fun `frames of a stop with the switch off count nothing`() {
        drive(2.0, rpm = 2_000, kph = 40.0, switchOff = true)
        drive(8.0, rpm = 800, kph = 0.0, switchOff = true)
        drive(1.0, rpm = 1_500, kph = 10.0, switchOff = true)
        assertEquals(emptyList<Event>(), seen)
    }

    @Test fun `a reconnect during a standstill drops it uncounted`() {
        drive(6.0, rpm = 800, kph = 0.0)
        link.onConnectionBack()
        drive(1.0, rpm = 1_500, kph = 10.0)
        assertEquals(emptyList<Event>(), seen)
    }
}
