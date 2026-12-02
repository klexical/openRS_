package com.openrs.dash

import com.openrs.dash.can.SlcanConnection
import com.openrs.dash.can.SlcanTransport
import com.openrs.dash.data.ModuleScanStatus
import com.openrs.dash.data.VehicleState
import com.openrs.dash.diagnostics.DtcScanner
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
 * "Scan all modules" with the engine running and polling on (#693). In the owner's stationary Bluetooth session the PCM
 * answered 0x19 02 with a first frame of a long reply, the app kept sending its Mode 22 polls to 0x7E0, the PCM answered
 * the poll instead and never sent the rest, and the flow control went out ~0.45 s after the first frame because the
 * receiver only starts after every module's request. The PCM ended TIMEOUT in both scans, so neither was clean.
 *
 * This adapter models the PCM as an ISO-TP sender: a first frame waits for flow control, and a new request from the
 * tester before it abandons the transfer (what the car did). Every other module answers a single-frame "no codes".
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DtcScanPollQuietTest {

    private class IsoTpPcmAdapter(private val scope: CoroutineScope, private val now: () -> Long, private val records: Int) : SlcanTransport {
        private val lines = Channel<String>(Channel.UNLIMITED).apply { trySend("t09080000C1FF617D0000") }
        private var awaitingFc = false
        var ffAt = -1L
        var fcAt = -1L
        var scanRequestAt = -1L
        var scanEndAt = Long.MAX_VALUE
        /** Times of Mode 22 polls written to the PCM. */
        val pcmPolls = mutableListOf<Long>()

        private val payload: List<Int> = listOf(0x59, 0x02, 0xFF) +
            (0 until records).flatMap { listOf(0x01, it and 0xFF, 0x00, 0x08) }   // P01xx-00, confirmed

        /** Times of Mode 22 reads written to any other module, with the module's request ID and the DID. */
        val moduleReads = mutableListOf<Triple<Long, Int, String>>()
        /** When set, the first Mode 22 read to the BCM is held in the transport until this time and never answered. */
        var holdFirstBcmReadUntil = -1L
        var bcmSessionAt = -1L
        private var bcmReadHeld = false

        override suspend fun open() = Unit
        override suspend fun readLine(): String? = lines.receive()
        override suspend fun writeLine(frame: String) {
            if (!frame.startsWith("t") || frame.length < 13) return      // SLCAN set-up lines, firmware probe
            val id = frame.substring(1, 4).toInt(16)
            val data = frame.substring(5).trimEnd('\r')
            if (id != 0x7E0 && data.startsWith("0322")) {
                if (id == 0x726 && holdFirstBcmReadUntil > 0 && !bcmReadHeld) { bcmReadHeld = true; delay(holdFirstBcmReadUntil - now()) }
                moduleReads += Triple(now(), id, data.substring(4, 8))
            }
            if (id == 0x726 && data.startsWith("021003") && bcmSessionAt < 0) bcmSessionAt = now()
            if (id == 0x7E0) pcm(data) else if (data.startsWith("031902FF")) {
                // Any other module: a valid reply with no codes
                scope.launch { delay(20L); lines.send("t%03X8".format(id + 8) + "035902FF00000000") }
            } else if (data.startsWith("021003")) {
                scope.launch { delay(15L); lines.send("t%03X8".format(id + 8) + "0250030000000000") }
            }
        }

        private fun pcm(data: String) {
            when {
                data.startsWith("031902FF") -> {
                    scanRequestAt = now()
                    scope.launch {
                        delay(40L)
                        ffAt = now(); awaitingFc = true
                        val len = payload.size
                        val first = listOf(0x10 or (len shr 8), len and 0xFF) + payload.take(6)
                        lines.send("t7E88" + first.joinToString("") { "%02X".format(it) })
                    }
                }
                data.startsWith("30") -> {
                    if (!awaitingFc) return                                   // the transfer was abandoned
                    awaitingFc = false; fcAt = now()
                    scope.launch {
                        var sn = 1
                        payload.drop(6).chunked(7).forEach { chunk ->
                            delay(2L)
                            val cf = listOf(0x20 or (sn and 0x0F)) + chunk + List(7 - chunk.size) { 0 }
                            lines.send("t7E88" + cf.joinToString("") { "%02X".format(it) })
                            sn++
                        }
                    }
                }
                data.startsWith("0322") -> {
                    pcmPolls += now()
                    awaitingFc = false                                        // a new request: the long reply is dropped
                    val did = data.substring(4, 8)
                    scope.launch { delay(20L); lines.send("t7E88" + "0562${did}00000000".take(16)) }
                }
            }
        }

        override fun close() { lines.close() }
        override val label = "scripted"
        override val stockFirmwareLabel = "scripted fw"
    }

    private suspend fun TestScope.connected(adapter: IsoTpPcmAdapter, pollersRunning: Boolean): SlcanConnection {
        val conn = SlcanConnection(
            transportFactory = { adapter }, maxRetries = 1, rpmProvider = { 900.0 },
            ioDispatcher = StandardTestDispatcher(testScheduler), debugSink = {},
        )
        backgroundScope.launch { conn.connectHybrid({}, { VehicleState(rpm = 900.0) }).collect {} }
        // Past PCM_INITIAL_DELAY_MS so the PCM poller is sending its fast group, as on the car with the engine idling
        advanceTimeBy(if (pollersRunning) 22_000L else 100L)
        return conn
    }

    @Test fun `a PCM poll during the scan doesn't break the PCM's multi-frame reply`() = runTest {
        val adapter = IsoTpPcmAdapter(backgroundScope, { currentTime }, records = 20)
        val conn = connected(adapter, pollersRunning = true)
        assertTrue("the PCM poller runs before the scan", adapter.pcmPolls.isNotEmpty())
        val r = DtcScanner.runScan(conn, DtcScanner.MODULES)
        adapter.scanEndAt = currentTime
        assertEquals(ModuleScanStatus.OK, r.moduleStatuses["PCM"])
        assertEquals(20, r.codes.count { it.module == "PCM" })
        // No Mode 22 poll reached the PCM between its 0x19 request and its flow control
        assertTrue(adapter.pcmPolls.none { it > adapter.scanRequestAt && it < adapter.fcAt })
        // Polling comes back once the scan is over
        advanceTimeBy(2_000L)
        assertTrue("PCM polling resumes after the scan", adapter.pcmPolls.any { it > adapter.scanEndAt })
    }

    @Test fun `flow control follows the first frame at once, not after every module's request`() = runTest {
        val adapter = IsoTpPcmAdapter(backgroundScope, { currentTime }, records = 20)
        val conn = connected(adapter, pollersRunning = false)
        val r = DtcScanner.runScan(conn, DtcScanner.MODULES)
        assertEquals(ModuleScanStatus.OK, r.moduleStatuses["PCM"])
        val fcDelay = adapter.fcAt - adapter.ffAt
        assertTrue("flow control ${fcDelay} ms after the first frame", fcDelay in 0..FC_MAX_DELAY_MS)
    }

    /**
     * The BCM poller and the extended-session poller take turns on one module: a read waits, up to the reply window, for
     * the other poller's unanswered read. A poll that passed the quiet check and then waited its turn must check again,
     * or it writes into a scan that began meanwhile. Here the BCM poller's first read reaches the bus late and gets no
     * answer, so the extended-session poller's odometer read (DID 0xDD01) is waiting its turn when the scan starts.
     */
    @Test fun `a poll waiting its module turn when the scan starts is not written during the scan`() = runTest {
        val adapter = IsoTpPcmAdapter(backgroundScope, { currentTime }, records = 20)
        adapter.holdFirstBcmReadUntil = 15_100L
        val conn = connected(adapter, pollersRunning = false)
        while (adapter.bcmSessionAt < 0) { advanceTimeBy(10L); assertTrue("the extended-session poller starts", currentTime < 20_000L) }
        advanceTimeBy(200L)
        assertTrue("the odometer read is still waiting its turn", adapter.moduleReads.none { it.third == "DD01" })
        val scanStart = currentTime
        val r = DtcScanner.runScan(conn, DtcScanner.MODULES)
        val scanEnd = currentTime
        assertEquals(ModuleScanStatus.OK, r.moduleStatuses["PCM"])
        val during = adapter.moduleReads.filter { it.first in scanStart until scanEnd }
        assertTrue("Mode 22 reads written during the scan: $during", during.isEmpty())
        advanceTimeBy(2_000L)
        assertTrue("the odometer read goes out after the scan", adapter.moduleReads.any { it.third == "DD01" && it.first >= scanEnd })
    }

    private companion object {
        /** The scan's request spacing: flow control never waits behind the next module's request. */
        const val FC_MAX_DELAY_MS = 50L
    }
}
