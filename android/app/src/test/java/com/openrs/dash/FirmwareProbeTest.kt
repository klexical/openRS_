package com.openrs.dash

import com.openrs.dash.can.SlcanConnection
import com.openrs.dash.can.SlcanTransport
import com.openrs.dash.data.VehicleState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #220 — openRS_ firmware capability probe through the production connection. The 2026-10-28 exports show
 * "no openRS_ response in 3 s" at +3.0 / +3.3 s and nothing after: a late reply was ignored and the probe never
 * retried. Detection must accept a late reply, retry a bounded number of times, and say when it gave up.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FirmwareProbeTest {

    /**
     * Streams a 0x090 frame every 100 ms ([quiet]: only one, then silence — readLine blocks); answers the
     * [answerProbe]-th OPENRS? after [replyAfterMs] (0 = never).
     */
    private class Adapter(private val scope: CoroutineScope, private val answerProbe: Int, private val replyAfterMs: Long,
                          private val quiet: Boolean = false, private val reply: String = "OPENRS:v1.61") : SlcanTransport {
        private val lines = Channel<String>(Channel.UNLIMITED)
        var probes = 0
        override suspend fun open() {
            if (quiet) lines.send("t09080000C1FF617D0000")
            else scope.launch { while (isActive && lines.trySend("t09080000C1FF617D0000").isSuccess) delay(100L) }
        }
        override suspend fun readLine(): String? = lines.receive()
        override suspend fun writeLine(frame: String) {
            if (frame == "OPENRS?\r") {
                probes++
                if (answerProbe > 0 && probes == answerProbe) scope.launch { delay(replyAfterMs); lines.send(reply) }
            }
        }
        override fun close() { lines.close() }
        override val label = "scripted"
        override val stockFirmwareLabel = "MeatPi Pro"
    }

    private fun TestScope.connect(answerProbe: Int, replyAfterMs: Long, seconds: Long, quiet: Boolean = false,
                                  reply: String = "OPENRS:v1.61"): Pair<Adapter, List<SlcanConnection.FirmwareStatus>> {
        val adapter = Adapter(backgroundScope, answerProbe, replyAfterMs, quiet, reply)
        val seen = mutableListOf<SlcanConnection.FirmwareStatus>()
        val conn = SlcanConnection(
            transportFactory = { adapter }, maxRetries = 1, ioDispatcher = StandardTestDispatcher(testScheduler),
            debugSink = {}, clock = { testScheduler.currentTime }, firmwareSink = { seen += it },
        )
        backgroundScope.launch { conn.connectHybrid({}, { VehicleState() }).collect {} }
        advanceTimeBy(seconds * 1_000L)
        if (seen.lastOrNull()?.openRs == true) assertTrue(conn.commandTransport === adapter)
        else assertTrue(conn.commandTransport == null)
        conn.abort()
        assertTrue(conn.commandTransport == null)
        return adapter to seen
    }

    @Test fun `a reply arriving after the first 3 s window still enables controls`() = runTest {
        val (adapter, seen) = connect(answerProbe = 1, replyAfterMs = 4_000L, seconds = 20)
        assertTrue("detected: $seen", seen.last().openRs)
        assertEquals("openRS_ v1.61", seen.last().label)
        assertTrue("the stock label showed meanwhile", seen.none { it.openRs && it.probing })
        assertTrue(adapter.probes in 2..3)
    }

    @Test fun `a build-stamped version reaches the label whole`() = runTest {
        // firmware/patches/fw_version.py: release name + commits since it was set + source commit (+ ".dirty"). The
        // label is what Garage shows and every export carries, so no part of the stamp may be masked or cut.
        val (_, seen) = connect(answerProbe = 1, replyAfterMs = 200L, seconds = 20,
            reply = "OPENRS:USB v1.63-rc.1+99999.g1a2b3c4d5e.dirty")
        assertEquals("openRS_ USB v1.63-rc.1+99999.g1a2b3c4d5e.dirty", seen.last().label)
    }

    @Test fun `an adapter that only answers the second probe is detected`() = runTest {
        val (adapter, seen) = connect(answerProbe = 2, replyAfterMs = 200L, seconds = 20)
        assertTrue(seen.last().openRs)
        assertEquals(2, adapter.probes)
    }

    @Test fun `no reply — bounded probes, then not detected (not probing)`() = runTest {
        val (adapter, seen) = connect(answerProbe = 0, replyAfterMs = 0L, seconds = 20)
        assertEquals(3, adapter.probes)
        assertFalse(seen.last().openRs)
        assertFalse(seen.last().probing)
        assertEquals("MeatPi Pro", seen.last().label)
    }

    @Test fun `an immediate reply needs one probe`() = runTest {
        val (adapter, seen) = connect(answerProbe = 1, replyAfterMs = 50L, seconds = 20)
        assertTrue(seen.last().openRs)
        assertEquals(1, adapter.probes)
    }

    @Test fun `a quiet adapter (nothing after the handshake) still gets its probes and a verdict by 13 s`() = runTest {
        // readLine blocks: the old schedule only ran when a line arrived, so it never retried nor gave up
        val (adapter, seen) = connect(answerProbe = 0, replyAfterMs = 0L, seconds = 14, quiet = true)
        assertEquals(3, adapter.probes)
        assertFalse("verdict reached while silent: $seen", seen.last().probing)
        assertFalse(seen.last().openRs)
    }

    @Test fun `a quiet adapter that answers the third probe is detected`() = runTest {
        val (adapter, seen) = connect(answerProbe = 3, replyAfterMs = 300L, seconds = 14, quiet = true)
        assertEquals(3, adapter.probes)
        assertTrue(seen.last().openRs)
    }

    @Test fun `the same connection can recover after the initial verdict, with no later polls after success`() = runTest {
        val (adapter, seen) = connect(answerProbe = 4, replyAfterMs = 100L, seconds = 600)
        assertEquals(4, adapter.probes)
        assertEquals(listOf(false to true, false to false, true to false), seen.map { it.openRs to it.probing })
    }

    @Test fun `a degraded first 435 seconds still leaves a chance to detect firmware`() = runTest {
        val (adapter, seen) = connect(answerProbe = 6, replyAfterMs = 250L, seconds = 510)
        assertTrue(seen.last().openRs)
        assertEquals(6, adapter.probes)
    }

    @Test fun `recovery is finite, stays view only and a late unsolicited answer stops retries`() = runTest {
        val (quiet, statuses) = connect(answerProbe = 0, replyAfterMs = 0L, seconds = 1800, quiet = true)
        assertEquals(6, quiet.probes)
        assertTrue(statuses.none { it.openRs })
        assertFalse(statuses.last().probing)
        val (late, seen) = connect(answerProbe = 1, replyAfterMs = 25_000L, seconds = 510, quiet = true)
        assertTrue(seen.last().openRs)
        assertEquals(3, late.probes)
    }

    @Test fun `an empty or malformed version must never enable controls`() = runTest {
        for (reply in listOf("OPENRS:", "OPENRS:  ", "OPENRS:error", "OPENRS:PRO v1.2 garbage")) {
            val (_, seen) = connect(answerProbe = 1, replyAfterMs = 100L, seconds = 20, reply = reply)
            assertFalse(reply, seen.any { it.openRs })
        }
    }
}
