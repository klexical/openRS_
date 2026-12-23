package com.openrs.dash

import android.os.SystemClock
import com.openrs.dash.can.BleFirmwareApi
import com.openrs.dash.can.BusyException
import com.openrs.dash.can.CanDecoder
import com.openrs.dash.can.FirmwareCommandSender
import com.openrs.dash.can.LoggedCommandSender
import com.openrs.dash.can.ReceivedLine
import com.openrs.dash.can.SlcanConnection
import com.openrs.dash.can.SlcanParser
import com.openrs.dash.can.SlcanTransport
import com.openrs.dash.can.StartStopCommand
import com.openrs.dash.can.TcpSlcanTransport
import com.openrs.dash.can.WebSocketSlcanTransport
import com.openrs.dash.data.ModuleScanStatus
import com.openrs.dash.data.StartStop
import com.openrs.dash.data.VehicleState
import com.openrs.dash.diagnostics.DiagnosticLogger
import com.openrs.dash.diagnostics.DtcScanner
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowSystemClock
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.InputStream
import java.net.Socket
import java.net.SocketAddress
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/** Real transport readers with a bounded in-memory socket. The application must request the
 * second chunk before the caller can advance the clock or exercise a command/recorder boundary. */
internal class SplitWifi(
    ws: Boolean, prefix: String, suffix: String = "\r", masked: Boolean = false,
    after: String = "", extended: Boolean = false,
) : Closeable {
    private val waiting = CountDownLatch(1)
    private val resume = CountDownLatch(1)
    private val input: SlcanTransport
    private val read = FutureTask { runBlocking { checkNotNull(transport().readReceivedLine()) } }
    private fun transport() = input

    init {
        val mask = if (masked) byteArrayOf(12, 99, 60, 49) else byteArrayOf()
        fun bytes(s: String) = s.toByteArray(Charsets.ISO_8859_1)
        fun frame(s: String): ByteArray {
            if (!ws) return bytes(s)
            val flag = if (masked) 128 else 0
            val len = if (extended) byteArrayOf((flag or 126).toByte(), 0, s.length.toByte())
                else byteArrayOf((flag or s.length).toByte())
            val body = bytes(s)
            if (masked) for (i in body.indices) body[i] = (body[i].toInt() xor mask[i % 4].toInt()).toByte()
            return byteArrayOf(0x81.toByte()) + len + mask + body
        }
        val upgrade = if (ws) bytes("HTTP/1.1 101 Switching Protocols\r\n\r\n") else byteArrayOf()
        val payload = frame(prefix + suffix)
        val split = payload.size - suffix.length
        val a = (upgrade + payload.copyOf(split)).inputStream()
        val b = (payload.copyOfRange(split, payload.size) + frame(after)).inputStream()
        val stream = object : InputStream() {
            override fun read(): Int {
                val one = ByteArray(1)
                return if (read(one, 0, 1) == -1) -1 else one[0].toInt() and 255
            }
            override fun read(out: ByteArray, off: Int, len: Int): Int {
                if (a.available() > 0) return a.read(out, off, len)
                waiting.countDown()
                check(resume.await(10, TimeUnit.SECONDS))
                return b.read(out, off, len)
            }
        }
        val socket = object : Socket() {
            override fun connect(endpoint: SocketAddress, timeout: Int) = Unit
            override fun getInputStream() = stream
            override fun getOutputStream() = ByteArrayOutputStream()
        }
        input = if (ws) WebSocketSlcanTransport("127.0.0.1", socketSource = { socket })
            else TcpSlcanTransport("127.0.0.1", socketSource = { socket })
        runBlocking { input.open() }
        Thread(read, "synthetic Wi-Fi read").start()
        check(waiting.await(5, TimeUnit.SECONDS))
    }

    fun finish(): ReceivedLine {
        resume.countDown()
        return read.get(5, TimeUnit.SECONDS)
    }

    fun next() = runBlocking { checkNotNull(input.readReceivedLine()) }
    override fun close() { resume.countDown(); input.close() }
}

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class WifiReceiptTest {
    @Test fun tcpPayloadOwnsAllClocksAcrossDelayedTerminator() = clocks(false)
    @Test fun webSocketPayloadOwnsAllClocksAcrossDelayedTerminator() = clocks(true)
    @Test fun maskedExtendedPayloadOwnsAllClocks() = clocks(true, true)

    private fun clocks(ws: Boolean, masked: Boolean = false) {
        val was = DiagnosticLogger.sessionClock
        var wall = 5100L
        DiagnosticLogger.sessionClock = { wall }
        try {
            val body = if (masked) "x".repeat(130) else "+FRS:OK"
            SplitWifi(ws, body, masked = masked, after = "t123100\r", extended = masked).use {
                val fence = System.nanoTime()
                val elapsed = SystemClock.elapsedRealtimeNanos()
                wall += 500
                ShadowSystemClock.advanceBy(Duration.ofMillis(500))
                val first = it.finish()
                assertEquals(body, first.text)
                assertEquals(5100L, first.wallMs)
                assertTrue(first.nanos <= fence)
                assertEquals(elapsed, first.elapsedNanos)
                val second = it.next()
                assertEquals("t123100", second.text)
                assertTrue(second.nanos > fence)
                assertEquals(wall, second.wallMs)
                assertEquals(SystemClock.elapsedRealtimeNanos(), second.elapsedNanos)
            }
        } finally { DiagnosticLogger.sessionClock = was }
    }

    @Test fun leadingLfDoesNotDateTheNextPayloadOnEitherTransport() {
        for (ws in listOf(false, true)) {
            SplitWifi(ws, "\n", "+FRS:OK\r").use {
                val fence = System.nanoTime()
                val received = it.finish()
                assertEquals("+FRS:OK", received.text.trim())
                assertTrue(received.nanos > fence)
            }
        }
    }

    @Test fun emptyAndCrlfLinesDoNotOwnCoalescedTcpPayload() {
        SplitWifi(false, "", "\r\n+FRS:OK\r\rt123100\r").use {
            assertEquals("", it.finish().text)
            val reply = it.next()
            assertEquals("+FRS:OK", reply.text.trim())
            assertEquals("", it.next().text)
            val next = it.next()
            assertEquals("t123100", next.text)
            assertEquals(reply.nanos, next.nanos)
        }
    }

    @Test fun tcpOldSwitchCannotConfirm() = switch(false)
    @Test fun webSocketOldSwitchCannotConfirm() = switch(true)

    private fun switch(ws: Boolean) = runTest {
        val wall = 10_000L
        var car = VehicleState(isConnected = true, startStop = StartStop(latched = false)).markFresh(StartStop.TAG, now = wall)
        SplitWifi(ws, "t2D888000000000000000").use { wire ->
            val sender = object : FirmwareCommandSender {
                override suspend fun setDriveMode(mode: Int) = error("unexpected mode")
                override suspend fun setEscMode(mode: Int) = error("unexpected ESC")
                override suspend fun setStartStop(on: Boolean): Result<Unit> {
                    val line = wire.finish()
                    val (id, bytes) = checkNotNull(SlcanParser.parse(line.text))
                    val next = checkNotNull(CanDecoder.decode(id, bytes, car))
                    car = CanDecoder.stampFresh(id, car, next, wall, line.nanos, line.elapsedNanos)
                    return Result.success(Unit)
                }
            }
            val answer = StartStopCommand.execute(LoggedCommandSender(sender), false, { car }, connectionId = { 1 },
                clock = { wall + testScheduler.currentTime }, supported = { true })
            assertEquals(true, car.startStop.latched)
            assertTrue("$answer", answer is StartStopCommand.Outcome.NotConfirmed)
        }
    }

    private suspend fun TestScope.link(wire: SplitWifi, extra: String): SlcanConnection {
        val lines = Channel<ReceivedLine>(Channel.UNLIMITED)
        lines.trySend(ReceivedLine("t09080000C1FF617D0000"))
        val adapter = object : SlcanTransport {
            override val label = "synthetic"
            override val stockFirmwareLabel = "synthetic"
            override suspend fun open() = Unit
            override fun close() { lines.close() }
            override suspend fun readLine() = lines.receive().text
            override suspend fun readReceivedLine() = lines.receive()
            override suspend fun writeLine(frame: String) {
                when {
                    frame.startsWith("t7E08031902FF") -> lines.send(ReceivedLine("t7E88035902FF00000000"))
                    frame.startsWith("t7268031902FF") || frame.startsWith("AT+FRS=") -> {
                        lines.send(wire.finish())
                        lines.send(ReceivedLine(extra))
                    }
                }
            }
        }
        val conn = SlcanConnection(transportFactory = { adapter }, maxRetries = 1,
            ioDispatcher = StandardTestDispatcher(testScheduler), debugSink = {})
        backgroundScope.launch { conn.connectHybrid({}, { VehicleState() }).collect {} }
        advanceTimeBy(100L)
        return conn
    }

    @Test fun tcpOldCleanCannotHideACurrentBcmFault() = scan(false)
    @Test fun webSocketOldCleanCannotHideACurrentBcmFault() = scan(true)

    private fun scan(ws: Boolean) = runTest {
        SplitWifi(ws, "t72E8035902FF00000000").use { wire ->
            val conn = link(wire, "t72E8075902FF01231C09")
            val modules = DtcScanner.MODULES.filter { it.name in listOf("PCM", "BCM") }
            val result = DtcScanner.runScan(conn, modules) { _, _ -> }
            assertEquals(ModuleScanStatus.OK, result.moduleStatuses["PCM"])
            assertEquals(ModuleScanStatus.OK, result.moduleStatuses["BCM"])
            assertEquals(listOf("P0123"), result.codes.map { it.code })
        }
    }

    @Test fun tcpBufferedOkCannotAnswerLaterRequest() = firmware(false)
    @Test fun webSocketBufferedOkCannotAnswerLaterRequest() = firmware(true)

    private fun firmware(ws: Boolean) = runTest {
        SplitWifi(ws, "+FRS:OK").use { wire ->
            val conn = link(wire, "+FRS:BUSY")
            val reply = BleFirmwareApi(conn).setEscMode(1)
            assertTrue("$reply", reply.exceptionOrNull() is BusyException)
        }
    }
}
