package com.openrs.dash

import com.openrs.dash.can.ObdConstants
import com.openrs.dash.can.SlcanConnection
import com.openrs.dash.can.SlcanTransport
import com.openrs.dash.data.VehicleState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * When the PCM poller starts on a new connection (#358). It waited a fixed 20 s, so a drive that resumed after a lost
 * link, engine running, had no TIP, TIP desired, wastegate, knock or MAP replies for its first 20 s. With the engine
 * running it now starts once the firmware probe has settled (an `OPENRS:` reply, or the 13 s give-up), at 3 s at the
 * earliest, so its traffic never shares a probe window; with the engine off it keeps the 20 s wait, and starts as soon as
 * the engine runs. The BCM / AWD poller's first cycle (the four TPMS sensor-ID reads) and the extended-session
 * poller's odometer read still go out on the same connection.
 *
 * Production [SlcanConnection] at its transport seam, JVM, virtual time; the fake ECUs answer every Mode 22 read.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PcmPollStartTest {

    /**
     * [answerProbe]: which `OPENRS?` probe (1, 2, 3) the adapter answers, after [probeReplyMs]; 0 = stock firmware, never.
     */
    private class Ecus(
        private val scope: CoroutineScope, private val now: () -> Long,
        private val answerProbe: Int = 1, private val probeReplyMs: Long = 300L,
    ) : SlcanTransport {
        private val lines = Channel<String>(Channel.UNLIMITED).apply { trySend("t09080000C1FF617D0000") }
        /** Mode 22 reads written, as (time, request ID, DID). */
        val reads = mutableListOf<Triple<Long, Int, String>>()
        private var probes = 0
        /** When the adapter's `OPENRS:` reply was sent; -1 = never. */
        var probeReplyAt = -1L

        override suspend fun open() = Unit
        override suspend fun readLine(): String? = lines.receive()
        override suspend fun writeLine(frame: String) {
            if (frame.startsWith("OPENRS?") && ++probes == answerProbe) {
                scope.launch { delay(probeReplyMs); probeReplyAt = now(); lines.send("OPENRS:TEST v1") }
            }
            if (!frame.startsWith("t") || frame.length < 13) return      // SLCAN set-up lines, firmware probe
            val id = frame.substring(1, 4).toInt(16)
            val data = frame.substring(5).trimEnd('\r')
            if (data.startsWith("0322")) {
                val did = data.substring(4, 8).uppercase()
                reads += Triple(now(), id, did)
                scope.launch { delay(20L); lines.send("t%03X8".format(id + 8) + "0562${did}00000000".take(16)) }
            } else if (data.startsWith("021003")) {
                scope.launch { delay(15L); lines.send("t%03X8".format(id + 8) + "0250030000000000") }
            }
        }

        override fun close() { lines.close() }
        override val label = "scripted"
        override val stockFirmwareLabel = "scripted fw"

        fun pcmReads() = reads.filter { it.second == 0x7E0 }
    }

    /** Firmware verdicts published, as (time, openRS_ firmware, still probing). */
    private val firmware = mutableListOf<Triple<Long, Boolean, Boolean>>()

    private fun TestScope.connect(ecus: Ecus, rpm: () -> Double) {
        val conn = SlcanConnection(
            transportFactory = { ecus }, maxRetries = 1, rpmProvider = rpm,
            ioDispatcher = StandardTestDispatcher(testScheduler), debugSink = {}, clock = { currentTime },
            monotonicClock = { currentTime }, gapLog = { _, _, _ -> },
            firmwareSink = { st -> firmware += Triple(currentTime, st.openRs, st.probing) },
        )
        backgroundScope.launch { conn.connectHybrid({}, { VehicleState(rpm = rpm()) }).collect {} }
    }

    @Test fun `engine running at connect - the fast group starts within a few seconds, not after 20 s`() = runTest {
        val ecus = Ecus(backgroundScope, { currentTime })
        connect(ecus) { 900.0 }
        advanceTimeBy(FIRST_FAST_MAX_MS + 1)
        val first = ecus.pcmReads().firstOrNull()
        assertTrue("no PCM request in the first $FIRST_FAST_MAX_MS ms", first != null)
        assertEquals("the first PCM request is TIP actual (the fast group)", "033E", first!!.third)
    }

    @Test fun `engine running at connect - the one-time reads at connect still go out`() = runTest {
        val ecus = Ecus(backgroundScope, { currentTime })
        connect(ecus) { 900.0 }
        advanceTimeBy(ObdConstants.PCM_INITIAL_DELAY_MS + 2_000L)
        val bcmDids = ecus.reads.filter { it.second == 0x726 }.map { it.third }.toSet()
        val awdDids = ecus.reads.filter { it.second == 0x703 }.map { it.third }.toSet()
        val expectedBcm = (ObdConstants.BCM_TPMS_ID_QUERIES + ObdConstants.BCM_QUERIES).map { ObdConstants.extractDid(it)!!.toDid() }
        val expectedAwd = ObdConstants.AWD_QUERIES.map { ObdConstants.extractDid(it)!!.toDid() }
        assertTrue("BCM reads missing: ${expectedBcm - bcmDids}", bcmDids.containsAll(expectedBcm))
        assertTrue("AWD reads missing: ${expectedAwd - awdDids}", awdDids.containsAll(expectedAwd))
        assertTrue("the odometer read (0xDD01) goes out", "DD01" in bcmDids)
        assertTrue("the fast group kept running", ecus.pcmReads().count { it.third == "033E" } > 10)
    }

    @Test fun `engine off at connect - the PCM poller still waits 20 s`() = runTest {
        val ecus = Ecus(backgroundScope, { currentTime })
        connect(ecus) { 0.0 }
        advanceTimeBy(ObdConstants.PCM_INITIAL_DELAY_MS - 100L)
        assertTrue("PCM requests before 20 s with the engine off: ${ecus.pcmReads()}", ecus.pcmReads().isEmpty())
        advanceTimeBy(1_000L)
        assertTrue("the engine-off sweep starts at 20 s", ecus.pcmReads().isNotEmpty())
    }

    @Test fun `engine started during the wait - the fast group starts within about a second`() = runTest {
        val ecus = Ecus(backgroundScope, { currentTime })
        val startAt = 8_000L
        connect(ecus) { if (currentTime >= startAt) 900.0 else 0.0 }
        advanceTimeBy(startAt)
        assertTrue("no PCM request while the engine is off", ecus.pcmReads().isEmpty())
        advanceTimeBy(1_500L)
        val first = ecus.pcmReads().firstOrNull()
        assertTrue("the fast group starts within 1.5 s of the engine starting", first != null)
        assertEquals("033E", first!!.third)
    }

    @Test fun `stock firmware - no PCM request before the probe gives up, the fast group starts then`() = runTest {
        val ecus = Ecus(backgroundScope, { currentTime }, answerProbe = 0)
        connect(ecus) { 900.0 }
        advanceTimeBy(PROBE_GIVE_UP_MS - 1)
        assertTrue("PCM requests while the probe was outstanding: ${ecus.pcmReads()}", ecus.pcmReads().isEmpty())
        advanceTimeBy(1_000L)
        val first = ecus.pcmReads().firstOrNull()
        assertTrue("the fast group starts within 1 s of the give-up", first != null)
        assertEquals("033E", first!!.third)
    }

    /**
     * The review's case: the adapter is openRS_ firmware but answers only the second probe (3 s), late. No PCM request
     * goes out before that reply, so the fast group can't delay it, and the connection ends with openRS_ firmware
     * detected (car controls enabled), never a stock verdict.
     */
    @Test fun `a late reply to the second probe - no PCM request before it, firmware detected`() = runTest {
        val ecus = Ecus(backgroundScope, { currentTime }, answerProbe = 2, probeReplyMs = 2_500L)
        connect(ecus) { 900.0 }
        advanceTimeBy(ObdConstants.PCM_INITIAL_DELAY_MS)
        assertTrue("the adapter replied", ecus.probeReplyAt > 0)
        val first = ecus.pcmReads().first()
        assertTrue("first PCM request at ${first.first} ms, reply at ${ecus.probeReplyAt} ms", first.first > ecus.probeReplyAt)
        assertTrue("PCM request within 1 s of the reply", first.first <= ecus.probeReplyAt + 1_000L)
        assertTrue("openRS_ firmware detected", firmware.any { it.second })
        assertTrue("never a stock verdict: $firmware", firmware.none { !it.second && !it.third })
    }

    private fun Int.toDid() = "%04X".format(this)

    private companion object {
        /** Stated bound for the first fast-group request after the connection, engine running (#358): well under 20 s. */
        const val FIRST_FAST_MAX_MS = 5_000L
        /** SlcanConnection's PROBE_GIVE_UP_MS (private there). */
        const val PROBE_GIVE_UP_MS = 13_000L
    }
}
