package com.openrs.dash

import com.openrs.dash.can.BusyException
import com.openrs.dash.can.CanDecoder
import com.openrs.dash.can.FirmwareCommandException
import com.openrs.dash.can.FirmwareCommandSender
import com.openrs.dash.can.FirmwareFailure
import com.openrs.dash.can.StartStopCommand
import com.openrs.dash.data.VehicleState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #642 (owner decisions): start-stop is read from CAN 0x2D8 byte 0 bit 7 (set = switched off). Nothing is sent while the
 * state is unknown or already the asked one; success is 0x2D8 reading the asked state on the same connection. 0x2D8
 * frames go through the production decode ([CanDecoder.decode]) on the test clock.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class StartStopCommandTest {
    private class Api(private val result: Result<Unit> = Result.success(Unit), private val ackDelayMs: Long = 0L) : FirmwareCommandSender {
        val sent = mutableListOf<Boolean>()
        override suspend fun setDriveMode(mode: Int) = Result.success(Unit)
        override suspend fun setEscMode(mode: Int) = Result.success(Unit)
        override suspend fun setStartStop(on: Boolean): Result<Unit> { sent += on; delay(ackDelayMs); return result }
    }

    private var vs = VehicleState(isConnected = true)
    private var gen = 1
    /** One 0x2D8 frame: byte 0 bit 7 set when [off], clear when on; every other bit zero. */
    private fun frame(off: Boolean) {
        vs = CanDecoder.decode(0x2D8, byteArrayOf(if (off) 0x80.toByte() else 0x00, 0), vs)!!
    }
    /** The car sending 0x2D8 every 150 ms (the owner's export) until [untilMs]. */
    private fun TestScope.broadcast(off: () -> Boolean, untilMs: Long = 20_000L) = launch {
        while (testScheduler.currentTime < untilMs) { frame(off()); delay(150L) }
    }
    private suspend fun TestScope.run(api: Api, on: Boolean) =
        StartStopCommand.execute(api, on, { vs }, connectionId = { gen }, clock = { testScheduler.currentTime }, supported = { true })

    @Test fun `on to off — confirmed when 0x2D8 flips after the request`() = runTest {
        var off = false
        frame(off)
        val bus = broadcast({ off })
        launch { delay(1_300L); off = true }                              // firmware read + press + the flip
        val api = Api()
        val o = run(api, on = false)
        assertTrue("$o", o is StartStopCommand.Outcome.Confirmed && o.afterMs in 1_700L..1_900L)
        assertEquals(listOf(false), api.sent)
        bus.cancel()
    }

    @Test fun `a flip that does not hold — not confirmed`() = runTest {
        // A press the car counts twice: 0x2D8 flips, then flips back 300 ms later
        var off = false
        frame(off)
        val bus = broadcast({ off })
        launch { delay(1_300L); off = true; delay(300L); off = false }
        val o = run(Api(), on = false)
        assertTrue("$o", o is StartStopCommand.Outcome.NotConfirmed)
        bus.cancel()
    }

    @Test fun `off to on — confirmed the same way`() = runTest {
        var off = true
        frame(off)
        val bus = broadcast({ off })
        launch { delay(900L); off = false }
        val api = Api()
        assertTrue(run(api, on = true) is StartStopCommand.Outcome.Confirmed)
        assertEquals(listOf(true), api.sent)
        bus.cancel()
    }

    @Test fun `firmware without the start-stop command — unsupported, nothing sent`() = runTest {
        // Older firmware over Wi-Fi answers OK to any key: the app must not send and then claim the choice was kept
        frame(off = true)
        val api = Api()
        val o = StartStopCommand.execute(api, false, { vs }, connectionId = { gen }, clock = { testScheduler.currentTime },
            supported = { false })
        assertEquals(StartStopCommand.Outcome.Unsupported, o)
        assertTrue(api.sent.isEmpty())
    }

    @Test fun `unknown state (no 0x2D8 on this connection) — refused, nothing sent`() = runTest {
        val api = Api()
        assertEquals(StartStopCommand.Outcome.Refused, run(api, on = false))
        assertTrue(api.sent.isEmpty())
    }

    @Test fun `already the asked state — sent once to save the choice, no wait`() = runTest {
        frame(off = true)
        val api = Api()
        assertEquals(StartStopCommand.Outcome.Already, run(api, on = false))
        assertEquals(listOf(false), api.sent)
        assertEquals("no confirmation wait", 0L, testScheduler.currentTime)
    }

    @Test fun `no flip inside the window — not confirmed, one request only`() = runTest {
        frame(off = false)
        val bus = broadcast({ false })
        val api = Api()
        val o = run(api, on = false)
        assertTrue("$o", o is StartStopCommand.Outcome.NotConfirmed && o.waitedMs >= StartStopCommand.WINDOW_MS)
        assertEquals(1, api.sent.size)
        bus.cancel()
    }

    @Test fun `a flip after the window never confirms`() = runTest {
        var off = false
        frame(off)
        val bus = broadcast({ off })
        launch { delay(StartStopCommand.WINDOW_MS + 500L); off = true }
        assertTrue(run(Api(), on = false) is StartStopCommand.Outcome.NotConfirmed)
        bus.cancel()
    }

    @Test fun `a reconnect while waiting is connection lost, even if the new link reads the asked state`() = runTest {
        frame(off = false)
        launch { delay(500L); gen = 2; frame(off = true) }
        assertEquals(StartStopCommand.Outcome.ConnectionLost, run(Api(), on = false))
    }

    @Test fun `adapter busy, locked and old firmware — fixed outcomes, no wait`() = runTest {
        frame(off = false)
        assertEquals(StartStopCommand.Outcome.Busy, run(Api(Result.failure(BusyException())), on = false))
        val locked = run(Api(Result.failure(FirmwareCommandException(FirmwareFailure.LINK_DEFAULTS))), on = false)
        assertEquals(StartStopCommand.Outcome.Failed(FirmwareFailure.LINK_DEFAULTS), locked)
        val old = object : FirmwareCommandSender {     // a sender with no start-stop command (older firmware path)
            override suspend fun setDriveMode(mode: Int) = Result.success(Unit)
            override suspend fun setEscMode(mode: Int) = Result.success(Unit)
        }
        val o = StartStopCommand.execute(old, false, { vs }, connectionId = { gen }, clock = { testScheduler.currentTime }, supported = { true })
        assertEquals(StartStopCommand.Outcome.Failed(FirmwareFailure.ADAPTER_ERROR), o)
    }

    @Test fun `overlapping requests — the second is busy and sends nothing`() = runTest {
        frame(off = false)
        val api1 = Api(ackDelayMs = 200L)
        val api2 = Api()
        val first = async { run(api1, on = false) }
        testScheduler.advanceTimeBy(50L)
        assertEquals(StartStopCommand.Outcome.Busy, run(api2, on = false))
        assertTrue(api2.sent.isEmpty())
        frame(off = true)
        assertTrue(first.await() is StartStopCommand.Outcome.Confirmed)
    }

    @Test fun `no command path — unsupported`() = runTest {
        frame(off = false)
        assertEquals(StartStopCommand.Outcome.Unsupported,
            StartStopCommand.execute(null, false, { vs }, connectionId = { gen }, clock = { testScheduler.currentTime }, supported = { true }))
    }
}
