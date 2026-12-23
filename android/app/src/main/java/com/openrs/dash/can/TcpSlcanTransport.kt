package com.openrs.dash.can

import com.openrs.dash.diagnostics.DiagnosticLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Raw TCP SLCAN transport for the MeatPi Pro (WiCAN PRO) adapter.
 *
 * Connects to the device's TCP SLCAN socket (default 192.168.0.10:35000).
 * SLCAN frames are delimited by `\r` (0x0D) — no framing overhead.
 *
 * [socketSource] and [resolve] bind the connection to one Wi-Fi network (#324: the adapter network's socket factory and
 * name lookup); the defaults are the process's own.
 */
class TcpSlcanTransport(
    private val host: String = "192.168.0.10",
    private val port: Int = 35000,
    private val socketSource: () -> Socket = { Socket() },
    private val resolve: (String) -> InetAddress = InetAddress::getByName,
) : SlcanTransport {
    override val commandHost: String? get() = socket?.inetAddress?.hostAddress

    /** Assigned before connect(), so [close] from another thread (an abort) ends a blocking connect at once (#212). */
    @Volatile private var socket: Socket? = null
    @Volatile private var closed = false
    private var inp: InputStream? = null
    // One socket read can complete many lines. Keep their receipt time even if the collector
    // pauses between them and a control request goes out while those bytes are already here.
    private val chunk = ByteArray(DEFAULT_BUFFER_SIZE)
    private var cursor = 0
    private var count = 0
    private lateinit var chunkReceipt: LineReceipt
    @Volatile private var out: OutputStream? = null
    /** Reused per-line buffer — SLCAN frames cap at 30 chars, adapter lines at [MAX_SLCAN_LINE_CHARS]. */
    private val lineBuf = StringBuilder(32)

    override val label: String get() = "TCP $host:$port"
    override val kind: String get() = "Wi-Fi TCP"
    override val stockFirmwareLabel: String get() = "MeatPi Pro"

    override suspend fun open() = withContext(Dispatchers.IO) {
        val s = socketSource()
        socket = s
        if (closed) { s.close(); throw IOException("Transport closed") }   // closed before the socket existed
        s.connect(InetSocketAddress(resolve(host), port), 5_000)
        s.soTimeout = 20_000
        cursor = 0
        count = 0
        inp = s.getInputStream()
        out = s.getOutputStream()
    }

    override suspend fun readLine(): String? = readReceivedLine()?.text

    override suspend fun readReceivedLine(): ReceivedLine? = withContext(Dispatchers.IO) {
        val input = inp ?: return@withContext null
        lineBuf.setLength(0)
        var first: LineReceipt? = null
        while (true) {
            if (cursor >= count) {
                count = input.read(chunk)
                if (count < 0) return@withContext null
                if (count == 0) continue
                chunkReceipt = LineReceipt()
                cursor = 0
            }
            val b = chunk[cursor++].toInt() and 0xFF
            if (b == 0x0D) break
            // Guard runaway lines (#127): the attempt ends and SlcanConnection reconnects. Was 33 characters, which read the
            // adapter's legal AT+FRS? state reply as a lost link (#253).
            if (lineBuf.length >= MAX_SLCAN_LINE_CHARS) {
                DiagnosticLogger.countOverlongLine()
                return@withContext null
            }
            // A leading LF belongs to the previous CRLF. A later read completing this line cannot redate it.
            if (first == null && (b != 0x0A || lineBuf.isNotEmpty())) first = chunkReceipt
            lineBuf.append(b.toChar())
        }
        (first ?: chunkReceipt).line(lineBuf.toString())
    }

    override suspend fun writeLine(frame: String) { writeDiagnostic(frame) {} }

    override suspend fun writeDiagnostic(frame: String, beforeSubmit: () -> Unit) = withContext(Dispatchers.IO) {
        val output = out ?: throw WriteFailure.notSent("Wi-Fi disconnected")
        synchronized(output) {
            if (closed || out !== output) throw WriteFailure.notSent("Wi-Fi disconnected")
            beforeSubmit()
            output.write(frame.toByteArray(Charsets.ISO_8859_1))
            output.flush()
        }
        WriteOutcome.SENT
    }

    override fun close() {
        closed = true
        try { socket?.close() } catch (_: Exception) { }
        socket = null
        inp = null
        out = null
    }
}
