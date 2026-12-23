package com.openrs.dash

import com.openrs.dash.can.BusyException
import com.openrs.dash.can.CanDecoder
import com.openrs.dash.can.FirmwareCommandException
import com.openrs.dash.can.FirmwareCommandSender
import com.openrs.dash.can.FirmwareFailure
import com.openrs.dash.can.StartStopCommand
import com.openrs.dash.data.StartStop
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
 * frames go through the production decode and stamping ([CanDecoder.decode], [CanDecoder.stampFresh], as LinkSession
 * does) on the test clock.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class StartStopCommandTest {
    private class Api(private val result: Result<Unit> = Result.success(Unit), private val ackDelayMs: Long = 0L) : FirmwareCommandSender {
        val sent = mutableListOf<Boolean>()
        var answeredAtMs = -1L
        override suspend fun setDriveMode(mode: Int) = Result.success(Unit)
        override suspend fun setEscMode(mode: Int) = Result.success(Unit)
        override suspend fun setStartStop(on: Boolean): Result<Unit> { sent += on; delay(ackDelayMs); return result }
    }

    private var vs = VehicleState(isConnected = true)
    private var gen = 1
    /** The wall clock the frames are stamped by and the command reads: the test's time on a wall-clock base. */
    private var wallMs = WALL_BASE_MS
    private fun TestScope.wall(): Long { wallMs = WALL_BASE_MS + testScheduler.currentTime; return wallMs }
    /** One 0x2D8 frame: byte 0 bit 7 set when [off], clear when on; every other bit zero. */
    private fun frame(off: Boolean) {
        val decoded = CanDecoder.decode(0x2D8, byteArrayOf(if (off) 0x80.toByte() else 0x00, 0), vs)!!
        vs = CanDecoder.stampFresh(0x2D8, vs, decoded, wallMs)
    }
    /** The car sending 0x2D8 every 150 ms (the owner's export) until [untilMs]. */
    private fun TestScope.broadcast(off: () -> Boolean, untilMs: Long = 20_000L) = launch {
        while (testScheduler.currentTime < untilMs) { wall(); frame(off()); delay(150L) }
    }
    private suspend fun TestScope.run(api: Api, on: Boolean) =
        StartStopCommand.execute(api, on, { vs }, connectionId = { gen }, clock = { wall() }, supported = { true })

    private companion object { const val WALL_BASE_MS = 1_700_000_000_000L }

    // ── #748: a lost answer, a slow answer, a held state ───────────────────────────────────────────────────────────
    private val noReply = Result.failure<Unit>(FirmwareCommandException(FirmwareFailure.NO_REPLY))

    @Test fun `an unanswered request whose 0x2D8 flips is confirmed, with the missing answer named (#748)`() = runTest {
        var off = false
        frame(off)
        val bus = broadcast({ off })
        launch { delay(1_300L); off = true }                              // the adapter acted; only its answer was lost
        val api = Api(noReply, ackDelayMs = 5_000L)                        // the sender gives an answer up after 5 s
        val o = run(api, on = false)
        assertEquals(StartStopCommand.Outcome.Confirmed(5_400L, FirmwareFailure.NO_REPLY), o)
        assertEquals("nothing sent again", listOf(false), api.sent)
        assertTrue(StartStopCommand.describe(false, o).contains("the adapter's answer was missing"))
        bus.cancel()
    }

    @Test fun `an unanswered request is watched for the whole window from its failure, then is that failure (#748)`() = runTest {
        var off = false
        frame(off)
        val bus = broadcast({ off })
        val api = Api(noReply, ackDelayMs = 5_000L)
        launch { delay(5_000L + 2_300L); off = true }                     // a press the adapter started as its answer was given up
        assertEquals(StartStopCommand.Outcome.Confirmed(7_800L, FirmwareFailure.NO_REPLY), run(api, on = false))
        bus.cancel()

        off = false; wall(); frame(off)
        val quiet = broadcast({ false }, untilMs = 60_000L)
        val before = testScheduler.currentTime
        assertEquals(StartStopCommand.Outcome.Failed(FirmwareFailure.NO_REPLY), run(Api(noReply, ackDelayMs = 5_000L), on = false))
        assertEquals("watched until the window ended", 5_000L + StartStopCommand.WINDOW_MS, testScheduler.currentTime - before)
        quiet.cancel()
    }

    @Test fun `an unanswered request with the car already on the asked state is that failure, no wait (#748)`() = runTest {
        frame(off = true)
        assertEquals(StartStopCommand.Outcome.Failed(FirmwareFailure.NO_REPLY), run(Api(noReply), on = false))
        assertEquals(0L, testScheduler.currentTime)
    }

    @Test fun `a failure that cannot be carried out ends at once (#748)`() = runTest {
        frame(off = false)
        val notSent = Result.failure<Unit>(FirmwareCommandException(FirmwareFailure.NOT_SENT))
        assertEquals(StartStopCommand.Outcome.Failed(FirmwareFailure.NOT_SENT), run(Api(notSent), on = false))
        assertEquals(0L, testScheduler.currentTime)
    }

    @Test fun `a slow answer does not use up the window (#748)`() = runTest {
        // The firmware needs up to 2.3 s after it accepts: 1 s for a fresh 0x2D8, a 0.3 s press, 1 s to see the flip
        var off = false
        frame(off)
        val bus = broadcast({ off })
        launch { delay(2_500L + 2_300L); off = true }
        val o = run(Api(ackDelayMs = 2_500L), on = false)
        assertTrue("$o", o is StartStopCommand.Outcome.Confirmed && o.afterMs in 5_200L..5_400L)
        bus.cancel()
    }

    @Test fun `a state held after 0x2D8 stopped is unknown — refused, nothing sent (#748)`() = runTest {
        frame(off = false)
        delay(StartStop.FRESH_MS + 100L)                                   // the link stays up, 0x2D8 has stopped
        val api = Api()
        assertEquals(StartStopCommand.Outcome.Refused, run(api, on = false))
        assertTrue(api.sent.isEmpty())
        // "Already" is never answered from a held value either
        assertEquals(StartStopCommand.Outcome.Refused, run(api, on = true))
        assertTrue(api.sent.isEmpty())
    }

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
        val o = StartStopCommand.execute(api, false, { vs }, connectionId = { gen }, clock = { wall() },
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
        val o = StartStopCommand.execute(old, false, { vs }, connectionId = { gen }, clock = { wall() }, supported = { true })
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
            StartStopCommand.execute(null, false, { vs }, connectionId = { gen }, clock = { wall() }, supported = { true }))
    }

    @Test fun queuedSwitchFlipDoesNotConfirmStartStop() = runTest {
        wall()
        frame(false)
        val queuedAt = System.nanoTime()
        launch {
            delay(50)
            val next = CanDecoder.decode(0x2D8, byteArrayOf(0x80.toByte(), 0), vs)!!
            vs = CanDecoder.stampFresh(0x2D8, vs, next, wall(), queuedAt)
        }
        assertTrue(run(Api(), on = false) is StartStopCommand.Outcome.NotConfirmed)
    }
}
