package com.openrs.dash

import com.openrs.dash.can.SlcanConnection
import com.openrs.dash.data.BoostSession
import com.openrs.dash.data.BoostSessionLog
import com.openrs.dash.data.BoostSource
import com.openrs.dash.data.LiveTelemetry
import com.openrs.dash.data.ObdMerge
import com.openrs.dash.data.PerfRunEntity
import com.openrs.dash.data.VehicleState
import com.openrs.dash.diagnostics.DiagnosticLogger
import com.openrs.dash.service.LinkOwnership
import com.openrs.dash.service.LinkSession
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * #767, what the raw log says about a received frame: its time is when its line was read from the link, a
 * connection's first frame is in it, and a frame refused as too short is in it as a comment line.
 *
 * Production path: [SlcanConnection] over a line transport into [LinkSession], on virtual time, with the session clock
 * on the same virtual time. SYNTHETIC lines only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FrameArrivalTimeTest {
    private companion object {
        const val RPM_FRAME = "t09080000C1FF617D0000"       // 0x090, eight bytes
        const val OIL_70 = "t0F88005A000000000082"          // 0x0F8 byte 7 0x82 − 60 = oil 70
        const val OIL_115 = "t0F8800BE0000000000AF"         // oil 115
        const val UNKNOWN = "t12320102"                     // an ID the app does not decode
        const val PCM_REPLY = "t7E880462F4057B000000"       // a module reply: logged by the frame loop itself
        const val SPLICED_0F8 = "t0F81AF"                   // one byte on an eight-byte ID: refused as short (#551)
        const val BASE = 1_000_000L
    }

    private val dir: File = Files.createTempDirectory("arrival").toFile()

    @Before fun fresh() { DiagnosticLogger.sessionClock = { BASE } }
    @After fun clean() {
        DiagnosticLogger.sessionEnd(); DiagnosticLogger.sessionClock = System::currentTimeMillis; dir.deleteRecursively()
    }

    private object NoRecorder : LinkSession.Recorder { override val activeDriveId: Long? = null }

    /** [lines] arrive 50 ms apart from 100 ms on; the collector takes [collectorMs] over each frame before it applies it. */
    private inner class Run(scope: TestScope, lines: List<String>, collectorMs: Long = 0L) {
        val state = MutableStateFlow(VehicleState(isConnected = true))
        init {
            DiagnosticLogger.sessionClock = { BASE + scope.testScheduler.currentTime }
            DiagnosticLogger.sessionStart("test", 0, prefs = null, logDir = dir)
            val own = LinkOwnership()
            val session = LinkSession(own, own.begin(), com.openrs.dash.data.LiveTelemetry(state), NoRecorder,
                onFrameCounted = {}, perfRunSink = { _: PerfRunEntity -> })
            val transport = ReplayTransport(scope.backgroundScope, lines.mapIndexed { i, l -> ReplayRow(100L + i * 50L, "RX", l) })
            val conn = SlcanConnection(
                transportFactory = { transport }, maxRetries = 3, rpmProvider = { 0.0 },
                ioDispatcher = StandardTestDispatcher(scope.testScheduler), debugSink = {},
                clock = { scope.testScheduler.currentTime }, monotonicClock = { scope.testScheduler.currentTime },
            )
            scope.backgroundScope.launch {
                conn.connectHybrid({ obd -> state.value = ObdMerge.merge(state.value, obd) }, { state.value })
                    .collect { frame -> delay(collectorMs); session.onCanFrame(frame.id, frame.data, 0.0, frame.atRelMs, frame.receivedMs, frame.receivedNanos) }
            }
            scope.advanceTimeBy(100L + lines.size * (50L + collectorMs) + 2_000L)
        }
        val log: List<String> get() = DiagnosticLogger.rawLogLines()
        fun frames(id: String) = log.filter { it.startsWith("(") && " $id#" in it }
    }

    /** Before: the time was taken when the frame was logged, after the buffer to the collector and the readings' update. */
    @Test fun `a frame's time in the raw log is when its line was read, however late it is applied`() = runTest {
        val run = Run(this, listOf(RPM_FRAME, OIL_70, UNKNOWN, OIL_115), collectorMs = 400L)
        assertEquals(listOf("(0.150) can0 0F8#005A000000000082", "(0.250) can0 0F8#00BE0000000000AF"), run.frames("0F8"))
        assertEquals("a frame the app does not decode too", listOf("(0.200) can0 123#0102"), run.frames("123"))
        assertEquals("and every one was applied", 115.0, run.state.value.oilTempC, 0.0)
        assertEquals("the trace carries the same time", listOf(150L, 250L),
            DiagnosticLogger.decodeTrace.filter { it.idHex == "0x0F8" }.map { it.relMs })
    }

    @Test fun `a module reply keeps the time its line was read`() = runTest {
        val run = Run(this, listOf(RPM_FRAME, PCM_REPLY))
        assertEquals(listOf("(0.150) can0 7E8#0462F4057B000000"), run.frames("7E8"))
    }

    /** A module reply is logged by the frame loop and a broadcast frame by the collector, so the file is not in time order. */
    @Test fun `lines are in the order they were logged and the header says to order by the time`() = runTest {
        val run = Run(this, listOf(RPM_FRAME, OIL_70, PCM_REPLY), collectorMs = 400L)
        val frames = run.log.filter { it.startsWith("(") }
        assertEquals("the reply read last is logged first", "(0.200) can0 7E8#0462F4057B000000", frames.first())
        assertEquals("by the time, the order they arrived in", listOf("090", "0F8", "7E8"),
            frames.sortedBy { it.substringAfter("(").substringBefore(")").toDouble() }.map { it.substringAfter("can0 ").substringBefore("#") })
        assertEquals(1, run.log.count { it == "# Lines are in the order they were logged, not in time order: order by the time" })
    }

    /** Before: the handshake took the first well-formed frame and nothing applied or logged it. */
    @Test fun `the frame that ends the handshake is the connection's first frame - applied and logged with its own time`() = runTest {
        val run = Run(this, listOf(OIL_70, OIL_115))
        assertEquals(listOf("(0.100) can0 0F8#005A000000000082", "(0.150) can0 0F8#00BE0000000000AF"), run.frames("0F8"))
        assertEquals(2L, DiagnosticLogger.frameInventorySnapshot.getValue(0x0F8).totalReceived)
    }

    @Test fun `a connection that heard one frame shows it`() = runTest {
        assertEquals(70.0, Run(this, listOf(OIL_70)).state.value.oilTempC, 0.0)
    }

    @Test fun `a firmware reply that ends the handshake is still no frame`() = runTest {
        val run = Run(this, listOf("OPENRS:USB v1.63", OIL_70))
        assertEquals(listOf("(0.150) can0 0F8#005A000000000082"), run.frames("0F8"))
        assertEquals(1, run.log.count { it.startsWith("(") })
    }

    /** Before: a refused short frame was a count only, and no reader could tell a spliced line from a short frame. */
    @Test fun `a frame refused as too short is a comment line with its bytes and the time it was read`() = runTest {
        val run = Run(this, listOf(RPM_FRAME, OIL_70, SPLICED_0F8))
        assertEquals(listOf("# RX (0.200) can0 0F8#AF refusedShort"), run.log.filter { it.startsWith("# RX ") })
        assertEquals("it is no frame line", listOf("(0.150) can0 0F8#005A000000000082"), run.frames("0F8"))
        assertEquals("nor an inventory count", 1L, DiagnosticLogger.frameInventorySnapshot.getValue(0x0F8).totalReceived)
        assertEquals(1, DiagnosticLogger.linkIntegrity.refusedShortFrames)
        assertEquals(70.0, run.state.value.oilTempC, 0.0)
        assertEquals("the header says what the line is", 1, run.log.count { it.startsWith("# A frame refused") && "# RX (relative_seconds)" in it })
    }

    @Test fun `a refused short frame's bytes go through the VIN mask like a frame's`() = runTest {
        val vin = "ABCDEFGHJKLMNPRST"                        // made up
        DiagnosticLogger.sessionStart("test", 0, prefs = null, logDir = dir)
        DiagnosticLogger.logFrame(0x0F8, ByteArray(8), VehicleState(vin = vin), "d", null)
        DiagnosticLogger.logRefusedShortFrame(0x0F8, "CDEF".toByteArray(Charsets.US_ASCII) + byteArrayOf(0x7A), atRelMs = 1_500L)
        assertEquals(listOf("# RX (1.500) can0 0F8#000000007A refusedShort"), DiagnosticLogger.rawLogLines().filter { it.startsWith("# RX ") })
    }

    @Test fun `the logger writes the time it is given, and now when it is given none`() {
        var now = BASE
        DiagnosticLogger.sessionClock = { now }
        DiagnosticLogger.sessionStart("test", 0, prefs = null, logDir = dir)
        now = BASE + 9_000L
        DiagnosticLogger.logFrame(0x0F8, byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8), VehicleState(), "d", null, atRelMs = 1_234L)
        DiagnosticLogger.logUnknownFrame(0x123, byteArrayOf(1), atRelMs = 2_345L)
        DiagnosticLogger.logObdFrame(0x7E8, byteArrayOf(4, 0x62, 0xF4.toByte(), 5, 0x7B, 0, 0, 0), atRelMs = 3_456L)
        DiagnosticLogger.logUnknownFrame(0x124, byteArrayOf(2))
        assertEquals(listOf("(1.234) can0 0F8#0102030405060708", "(2.345) can0 123#01", "(3.456) can0 7E8#0462F4057B000000", "(9.000) can0 124#02"),
            DiagnosticLogger.rawLogLines().filter { it.startsWith("(") })
    }

    @Test fun `two buffered mode reports keep their receipt times across a later request`() = runTest {
        val normal = "t1B080000000000000000"
        val run = Run(this, listOf(normal, normal), collectorMs = 400)
        val stamps = run.state.value.fieldLastUpdateMs
        assertEquals(BASE + 100, stamps[com.openrs.dash.can.CanDecoder.MODE_RUN_PREV_TAG])
        assertEquals(BASE + 150, stamps["driveMode"])
    }

    @Test fun `collector lag cannot freshen old brake pressure`() = runTest {
        val run = Run(this, listOf("t252300002A"), collectorMs = 2_500)
        val live = run.state.value
        assertEquals(BASE + 100, live.fieldLastUpdateMs[com.openrs.dash.can.CanDecoder.BRAKE_TAG])
        org.junit.Assert.assertNull(com.openrs.dash.data.PointGap.liveBrake(live, BASE + 2_600))
    }

    @Test fun resetExcludesFramesAlreadyReadBeforeCollectorDispatch() {
        val state = MutableStateFlow(VehicleState(isConnected = true))
        val telemetry = com.openrs.dash.data.LiveTelemetry(state)
        val own = LinkOwnership()
        val session = LinkSession(own, own.begin(), telemetry, NoRecorder, onFrameCounted = {}, perfRunSink = {})
        val old = System.nanoTime() - 1_000_000L
        telemetry.userReset()
        val (id, data) = requireNotNull(com.openrs.dash.can.SlcanParser.parse(OIL_70))
        session.onCanFrame(id, data, 0.0, receivedNanos = old)
        assertEquals(-99.0, state.value.oilTempC, 0.0)
        session.onCanFrame(id, data, 0.0, receivedNanos = System.nanoTime() + 1_000_000L)
        assertEquals(70.0, state.value.oilTempC, 0.0)
    }

    @Test fun connectionPreservesSleepAwareTimesFromTheAdapter() = runTest {
        val replay = ReplayTransport(backgroundScope, listOf(
            ReplayRow(100L, "RX", RPM_FRAME), ReplayRow(200L, "RX", "t13080000000000000190"),
            ReplayRow(300L, "RX", "t7E880562033E5A000000")))
        val transport = object : com.openrs.dash.can.SlcanTransport by replay {
            override suspend fun readReceivedLine(): com.openrs.dash.can.ReceivedLine? {
                val text = replay.readLine() ?: return null
                val elapsed = when (text) {
                    RPM_FRAME -> 42_000_000_000L
                    "t7E880562033E5A000000" -> 45_600_000_000L
                    else -> 45_500_000_000L
                }
                return com.openrs.dash.can.ReceivedLine(text, BASE + testScheduler.currentTime, elapsedNanos = elapsed)
            }
        }
        val conn = SlcanConnection(transportFactory = { transport }, maxRetries = 3, rpmProvider = { 0.0 },
            ioDispatcher = StandardTestDispatcher(testScheduler), debugSink = {},
            clock = { testScheduler.currentTime }, monotonicClock = { testScheduler.currentTime })
        val times = mutableListOf<Long>()
        val obd = mutableListOf<VehicleState>()
        backgroundScope.launch {
            conn.connectHybrid({ obd += it }, { VehicleState() }).collect { times += it.elapsedNanos }
        }
        advanceTimeBy(500L)
        assertEquals(listOf(42_000_000_000L, 45_500_000_000L), times)
        assertEquals(180.0, obd.single().tipActualKpa, 0.0)
        assertEquals(45_600_000_000L, obd.single().controlReceipts.obdElapsedNanos)
    }

    @Test fun resetExcludesUnparsedPcmReplyAndAcceptsTheNextAtReceiptTime() = runTest {
        val state = MutableStateFlow(VehicleState(isConnected = true))
        val telemetry = com.openrs.dash.data.LiveTelemetry(state)
        val old = com.openrs.dash.can.ReceivedLine("t7E88056203EFFC000000", BASE, System.nanoTime() - 1_000_000L)
        val rows = listOf(RPM_FRAME, old.text, "t7E88056203EF00120000")
        val replay = ReplayTransport(backgroundScope, rows.mapIndexed { i, l -> ReplayRow(100L + i * 100L, "RX", l) })
        val transport = object : com.openrs.dash.can.SlcanTransport by replay {
            override suspend fun readReceivedLine(): com.openrs.dash.can.ReceivedLine? {
                val text = replay.readLine() ?: return null
                if (text == old.text) {
                    telemetry.userReset()
                    return old
                }
                return com.openrs.dash.can.ReceivedLine(text, BASE + testScheduler.currentTime)
            }
        }
        val conn = SlcanConnection(transportFactory = { transport }, maxRetries = 3, rpmProvider = { 0.0 },
            ioDispatcher = StandardTestDispatcher(testScheduler), debugSink = {},
            clock = { testScheduler.currentTime }, monotonicClock = { testScheduler.currentTime })
        val replies = mutableListOf<VehicleState>()
        backgroundScope.launch {
            conn.connectHybrid({ replies += it }, { state.value }).collect {}
        }
        advanceTimeBy(500L)
        assertEquals(listOf(18.0), replies.map { it.pcm03EfRaw })
        assertEquals(BASE + 300L, replies.single().fieldLastUpdateMs["pcm03EfRaw"])
    }

    @Test fun bcmReplyCannotSpanResetEvenWhenTheSensorIsKnownAgain() = runTest {
        val state = MutableStateFlow(VehicleState(isConnected = true, tpmsSensorIdLF = 0x01020304L))
        val telemetry = com.openrs.dash.data.LiveTelemetry(state)
        val first = "t72E8100C62280B010203"
        val next = "t72E8210402BC46060000"
        val lines = listOf(RPM_FRAME, first, next, first, next)
        val replay = ReplayTransport(backgroundScope, lines.mapIndexed { i, l -> ReplayRow(100L + i * 100L, "RX", l) })
        val conn = SlcanConnection(transportFactory = { replay }, maxRetries = 3, rpmProvider = { 0.0 },
            ioDispatcher = StandardTestDispatcher(testScheduler), debugSink = {},
            clock = { testScheduler.currentTime }, monotonicClock = { testScheduler.currentTime })
        val replies = mutableListOf<VehicleState>()
        backgroundScope.launch {
            conn.connectHybrid({ replies += it }, { state.value }).collect {}
        }
        advanceTimeBy(250L)
        telemetry.userReset()
        state.value = state.value.copy(tpmsSensorIdLF = 0x01020304L)
        advanceTimeBy(100L)
        assertEquals(0, replies.size)
        advanceTimeBy(200L)
        assertEquals(30.0, replies.single().tireTempLF, 0.0)
        assertEquals(-1.0, replies.single().tirePressLF, 0.0)
    }

    @Test fun reconnectKeepsTheHandshakeRpmReceivedBeforeConnectedWasDelivered() = runTest {
        checkHandshake(connectedFirst = true)
    }

    @Test fun reconnectKeepsTheHandshakeRpmAppliedBeforeConnectedWasDelivered() = runTest {
        checkHandshake(connectedFirst = false)
    }

    private fun TestScope.checkHandshake(connectedFirst: Boolean) {
        val state = MutableStateFlow(VehicleState(isConnected = true))
        val own = LinkOwnership()
        val session = LinkSession(own, own.begin(), com.openrs.dash.data.LiveTelemetry(state), NoRecorder,
            onFrameCounted = {}, perfRunSink = {})
        session.onConnectionBack()
        val replay = ReplayTransport(backgroundScope, listOf(ReplayRow(100L, "RX", RPM_FRAME)))
        val conn = SlcanConnection(transportFactory = { replay }, maxRetries = 3, rpmProvider = { 0.0 },
            ioDispatcher = StandardTestDispatcher(testScheduler), debugSink = {},
            clock = { testScheduler.currentTime }, monotonicClock = { testScheduler.currentTime })
        backgroundScope.launch {
            conn.connectHybrid({}, { state.value }, onHandshake = session::onHandshake).collect { frame ->
                // The phase and frame collectors can run in either order.
                if (connectedFirst) session.onConnectionBack()
                session.onCanFrame(frame.id, frame.data, 0.0, frame.atRelMs, frame.receivedMs, frame.receivedNanos) {
                    frame.attempt == conn.frameAttempt
                }
                if (!connectedFirst) session.onConnectionBack()
            }
        }
        advanceTimeBy(500L)
        org.junit.Assert.assertTrue(state.value.rpm > 0.0)
    }

    @Test fun temperatureRepliesUseTransportTime() = runTest {
        val run = Run(this, listOf(RPM_FRAME, "t70B804621E8A50000000", "t72E80462402946000000", "t72E80462DD0440000000"))
        assertEquals(BASE + 150L, run.state.value.fieldLastUpdateMs["rduTempC"])
        assertEquals(BASE + 200L, run.state.value.fieldLastUpdateMs["batteryTempC"])
        assertEquals(BASE + 250L, run.state.value.fieldLastUpdateMs["cabinTempC"])
    }

    @Test fun tipUsesTheLastEngineReportInWireOrderEvenWhenTheCollectorLags() = runTest {
        val fast = "t09080000C6FF65DC0000"   // 3000 RPM, 99 kPa
        val stop = "t09080000CAFF60000000"   // 0 RPM, 101 kPa
        val idle = "t09080000C6FF61900000"   // 800 RPM
        val tip = "t7E880562033E5A000000"    // 180 kPa absolute
        val clock = { BASE + testScheduler.currentTime }
        val elapsed = { 42_000_000_000L + testScheduler.currentTime * 1_000_000L }
        val live = LiveTelemetry(wallClock = clock, elapsedClock = elapsed)
        live.setLink(true, false)
        val own = LinkOwnership()
        val session = LinkSession(own, own.begin(), live, NoRecorder, onFrameCounted = {}, perfRunSink = {}, clock = clock)
        val lines = listOf(
            fast, UNKNOWN, UNKNOWN, UNKNOWN, stop, tip,    // stop not yet applied when TIP arrives
            idle, fast, tip, fast, tip,                  // pending rise and then confirmation
            stop, "t09020000", tip, fast,                // short RPM rejected, future RPM cannot be borrowed
        )
        val replay = ReplayTransport(backgroundScope, lines.mapIndexed { i, line -> ReplayRow(100L + 50L * i, "RX", line) })
        val transport = object : com.openrs.dash.can.SlcanTransport by replay {
            override suspend fun readReceivedLine(): com.openrs.dash.can.ReceivedLine? {
                val line = replay.readLine() ?: return null
                return com.openrs.dash.can.ReceivedLine(line, clock(), elapsed(), elapsed())
            }
        }
        val conn = SlcanConnection(transportFactory = { transport }, maxRetries = 3, rpmProvider = { 0.0 },
            ioDispatcher = StandardTestDispatcher(testScheduler), debugSink = {},
            clock = { testScheduler.currentTime }, monotonicClock = { testScheduler.currentTime })
        val readings = mutableListOf<VehicleState>()
        val peaks = mutableListOf<Double?>()
        DiagnosticLogger.sessionClock = clock
        DiagnosticLogger.sessionStart("test", 0, prefs = null, logDir = dir)
        BoostSessionLog.reset(1L)
        BoostSession.reset()
        try {
            backgroundScope.launch {
                conn.connectHybrid({ reply ->
                    readings += reply
                    live.onObdReply(reply)
                    peaks += BoostSession.peakKpa(BoostSource.TIP_033E)
                }, { live.readings.value }).collect { frame ->
                    delay(110L)
                    session.onCanFrame(frame.id, frame.data, 0.0, frame.atRelMs, frame.receivedMs, frame.receivedNanos, frame.elapsedNanos)
                }
            }
            advanceTimeBy(3500L)
            assertEquals(listOf(0.0, 3000.0, 3000.0, 0.0), readings.map { it.rpm })
            assertEquals(listOf(true, false, true, true), readings.map { it.recordRpm })
            assertEquals(listOf(null, null, 81.0, 81.0), peaks)
            val samples = BoostSessionLog.samples.value
            assertEquals(listOf(0.0, 3000.0, 0.0), samples.map { it.rpm })
            assertEquals(listOf(101.0, 99.0, 101.0), samples.map { it.baroKpa })
            assertEquals(3000.0, live.readings.value.rpm, 0.0)
        } finally {
            BoostSessionLog.reset()
            BoostSession.reset()
        }
    }

    @Test fun parkedChargeReplyBehindAQueuedStopDoesNotAcquireRunningStamp() = runTest {
        val delayed = Run(this, listOf(RPM_FRAME, UNKNOWN, UNKNOWN, UNKNOWN, "t09080000C1FF60000000",
            "t7E880562030460000000", RPM_FRAME), collectorMs = 110L)
        val vs = delayed.state.value
        assertEquals(12.0, vs.batteryVoltage, 0.0)
        assertTrue(vs.rpm > 0)
        assertTrue("parked reply", "batteryVoltageRunning" !in vs.fieldLastUpdateMs)
    }
}
