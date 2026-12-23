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
import java.security.SecureRandom

/**
 * WebSocket SLCAN transport for the WiCAN (USB-C3) adapter.
 *
 * Connects to ws://host:port/ws, performs the HTTP upgrade handshake,
 * then exchanges SLCAN frames inside WebSocket text frames.
 * Ping/pong handling is transparent to the caller.
 *
 * [socketSource] and [resolve] bind the connection to one Wi-Fi network (#324: the adapter network's socket factory and
 * name lookup); the defaults are the process's own.
 */
class WebSocketSlcanTransport(
    private val host: String = "192.168.80.1",
    private val port: Int = 80,
    private val socketSource: () -> Socket = { Socket() },
    private val resolve: (String) -> InetAddress = InetAddress::getByName,
) : SlcanTransport {
    override val commandHost: String? get() = socket?.inetAddress?.hostAddress

    private companion object {
        const val WS_PATH = "/ws"
        /** Far above an ESP-IDF httpd upgrade response; a peer that never ends its headers can't grow this for ever. */
        const val MAX_HTTP_HEADER_CHARS = 16 * 1024
    }

    private val rng = SecureRandom()
    /** Assigned before connect(), so [close] from another thread (an abort) ends a blocking connect at once (#212). */
    @Volatile private var socket: Socket? = null
    @Volatile private var closed = false
    private var inp: InputStream? = null
    @Volatile private var out: OutputStream? = null

    override val label: String get() = "WebSocket ws://$host:$port$WS_PATH"
    override val kind: String get() = "Wi-Fi WebSocket"
    override val stockFirmwareLabel: String get() = "WiCAN stock"

    override suspend fun open() = withContext(Dispatchers.IO) {
        val s = socketSource()
        socket = s
        if (closed) { s.close(); throw IOException("Transport closed") }   // closed before the socket existed
        s.connect(InetSocketAddress(resolve(host), port), 5_000)
        s.soTimeout = 20_000
        inp = s.getInputStream()
        out = s.getOutputStream()

        sendHttpUpgrade(out!!)
        // Only the status line's code is read: the reason text and the headers are the adapter's, and reach the STATE
        // event, GARAGE's debug lines and the export through the failure (#604). AdapterProbe reads the "Upgrade failed" prefix
        val code = WicanApi.httpStatusCode(readHttpHeaders(inp!!).substringBefore("\r\n"))
        if (code != 101) {
            throw IOException("Upgrade failed: ${code?.let { "HTTP $it" } ?: "no HTTP status code"}")
        }
    }

    override suspend fun readLine(): String? = readReceivedLine()?.text

    override suspend fun readReceivedLine(): ReceivedLine? = withContext(Dispatchers.IO) {
        val input = inp ?: return@withContext null
        val output = out ?: return@withContext null
        nextLine(input, output)
    }

    /** One WS message = one line. An overlong one is refused and counted; the next message starts clean. */
    private fun nextLine(input: InputStream, output: OutputStream): ReceivedLine? {
        while (true) {
            val (opcode, payload, receipt) = readWsFrame(input, output) ?: return null
            if (opcode == 0x8) return null  // close frame
            val line = payload.toString(Charsets.UTF_8).trimEnd()
            if (line.length <= MAX_SLCAN_LINE_CHARS) return receipt.line(line)
            DiagnosticLogger.countOverlongLine()
        }
    }

    override suspend fun writeLine(frame: String) { writeDiagnostic(frame) {} }

    override suspend fun writeDiagnostic(frame: String, beforeSubmit: () -> Unit) = withContext(Dispatchers.IO) {
        val output = out ?: throw WriteFailure.notSent("Wi-Fi disconnected")
        sendWsText(output, frame, beforeSubmit)
        WriteOutcome.SENT
    }

    override fun close() {
        closed = true
        try { socket?.close() } catch (_: Exception) { }
        socket = null
        inp = null
        out = null
    }

    // ── WebSocket helpers ───────────────────────────────────────────────────

    private fun sendHttpUpgrade(out: OutputStream) {
        val keyBytes = ByteArray(16).also { rng.nextBytes(it) }
        val key = android.util.Base64.encodeToString(keyBytes, android.util.Base64.NO_WRAP)
        val req = "GET $WS_PATH HTTP/1.1\r\n" +
            "Host: $host\r\n" +
            "Upgrade: websocket\r\n" +
            "Connection: Upgrade\r\n" +
            "Sec-WebSocket-Key: $key\r\n" +
            "Sec-WebSocket-Version: 13\r\n" +
            "\r\n"
        out.write(req.toByteArray(Charsets.ISO_8859_1))
        out.flush()
    }

    private fun readHttpHeaders(inp: InputStream): String {
        val sb = StringBuilder()
        while (true) {
            val b = inp.read()
            if (b == -1) break
            sb.append(b.toChar())
            if (sb.endsWith("\r\n\r\n")) break
            if (sb.length >= MAX_HTTP_HEADER_CHARS) throw IOException("Upgrade failed: response headers over $MAX_HTTP_HEADER_CHARS bytes")
        }
        return sb.toString()
    }

    private fun sendWsText(out: OutputStream, text: String, beforeSubmit: () -> Unit) {
        val payload = text.toByteArray(Charsets.UTF_8)
        check(payload.size <= 125) { "Payload too large for single-frame send" }
        synchronized(out) {
            val mask  = ByteArray(4).also { rng.nextBytes(it) }
            val frame = ByteArray(6 + payload.size)
            frame[0] = 0x81.toByte()
            frame[1] = (0x80 or payload.size).toByte()
            mask.copyInto(frame, 2)
            for (i in payload.indices) frame[6 + i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
            if (closed || this.out !== out) throw WriteFailure.notSent("Wi-Fi disconnected")
            beforeSubmit()
            out.write(frame); out.flush()
        }
    }

    private fun sendWsPong(out: OutputStream, payload: ByteArray) {
        synchronized(out) {
            val mask  = ByteArray(4).also { rng.nextBytes(it) }
            val frame = ByteArray(6 + payload.size)
            frame[0] = 0x8A.toByte()
            frame[1] = (0x80 or payload.size).toByte()
            mask.copyInto(frame, 2)
            for (i in payload.indices) frame[6 + i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
            out.write(frame); out.flush()
        }
    }

    private fun readExactly(inp: InputStream, n: Int): ByteArray {
        if (n == 0) return ByteArray(0)
        val buf = ByteArray(n); var off = 0
        while (off < n) {
            val r = inp.read(buf, off, n - off)
            if (r == -1) throw IOException("Stream closed")
            off += r
        }
        return buf
    }

    private data class Frame(val opcode: Int, val payload: ByteArray, val receipt: LineReceipt)

    /** Header and mask bytes carry no adapter data. Keep the first payload read across socket refills,
     * even if the final CR arrives after a command. A lone leading LF belongs to the preceding CRLF. */
    private fun readPayload(inp: InputStream, opcode: Int, length: Int, mask: ByteArray?): Frame {
        val payload = ByteArray(length)
        var first: LineReceipt? = null
        var offset = 0
        while (offset < length) {
            val count = inp.read(payload, offset, length - offset)
            if (count < 0) throw IOException("Stream closed")
            if (count == 0) continue
            if (first == null) {
                val leadingLf = offset == 0 && count == 1 &&
                    (payload[0].toInt() xor (mask?.get(0)?.toInt() ?: 0)) == 0x0A
                if (!leadingLf) first = LineReceipt()
            }
            offset += count
        }
        if (mask != null) {
            for (i in payload.indices) payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
        }
        return Frame(opcode, payload, first ?: LineReceipt())
    }

    private fun readWsFrame(inp: InputStream, out: OutputStream): Frame? {
        while (true) {
            val b0 = inp.read(); if (b0 == -1) return null
            val b1 = inp.read(); if (b1 == -1) return null

            val opcode = b0 and 0x0F
            val masked = (b1 and 0x80) != 0
            var len    = (b1 and 0x7F)

            len = when {
                len == 126 -> {
                    val ext = readExactly(inp, 2)
                    ((ext[0].toInt() and 0xFF) shl 8) or (ext[1].toInt() and 0xFF)
                }
                len == 127 -> {
                    val lenBytes = readExactly(inp, 8)
                    val bigLen = lenBytes.fold(0L) { acc, b -> (acc shl 8) or (b.toLong() and 0xFF) }
                    if (bigLen < 0 || bigLen > 1_048_576L) {
                        DiagnosticLogger.countOverlongLine()
                        throw IOException("WS frame too large: $bigLen bytes")
                    }
                    bigLen.toInt()
                }
                else -> len
            }

            val frame = readPayload(inp, opcode, len, if (masked) readExactly(inp, 4) else null)
            when (opcode) {
                0x9 -> { sendWsPong(out, frame.payload); continue }
                0xA -> continue
                else -> return frame
            }
        }
    }
}
