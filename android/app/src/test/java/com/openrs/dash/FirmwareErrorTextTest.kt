package com.openrs.dash

import androidx.test.core.app.ApplicationProvider
import com.openrs.dash.can.DriveCommandResult
import com.openrs.dash.can.EscCommand
import com.openrs.dash.can.FirmwareApi
import com.openrs.dash.can.FirmwareCommandSender
import com.openrs.dash.can.FirmwareFailure
import com.openrs.dash.can.WebSocketSlcanTransport
import com.openrs.dash.can.WiFiFirmwareApi
import com.openrs.dash.can.executeDriveModeChange
import com.openrs.dash.data.DriveMode
import com.openrs.dash.data.EscStatus
import com.openrs.dash.data.VehicleState
import com.openrs.dash.diagnostics.DiagnosticLogger
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

/**
 * #604 — a failed firmware command or WebSocket upgrade showed text the app did not write: the reply's status line
 * (reason text included) and any exception's message reached the drive mode dock, the DM_CMD / ESC_CMD events and the
 * export, and up to 80 characters of a refused upgrade's headers reached the STATE event and GARAGE's debug lines.
 * Every such failure now reads one of the fixed [FirmwareFailure] texts, with at most the HTTP status code's three digits.
 *
 * Production path: [WiFiFirmwareApi] against a local HTTP server → [executeDriveModeChange] / [EscCommand.execute];
 * [WebSocketSlcanTransport.open] against a local server. [MARK] stands for anything an adapter could put in a reply.
 */
@RunWith(RobolectricTestRunner::class)
class FirmwareErrorTextTest {

    private companion object { const val MARK = "ZQXREPLYTEXT" }

    @Before fun session() { DiagnosticLogger.sessionStart("test", 0, prefs = null) }

    /** Serves [reply] verbatim to the first connection, after reading the request's head. */
    private fun serveOnce(reply: String): Int {
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        thread(isDaemon = true) {
            server.use { srv ->
                srv.accept().use { s ->
                    val r = BufferedReader(InputStreamReader(s.getInputStream()))
                    while (true) { val l = r.readLine() ?: break; if (l.isEmpty()) break }
                    try { s.getOutputStream().apply { write(reply.toByteArray(Charsets.ISO_8859_1)); flush() } }
                    catch (_: IOException) { }
                }
            }
        }
        return server.localPort
    }

    /** A loopback port with nothing listening on it. */
    private fun closedPort(): Int = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }

    private fun wifi(port: Int) = WiFiFirmwareApi(ApplicationProvider.getApplicationContext(), "127.0.0.1:$port")

    private fun events(type: String) = DiagnosticLogger.sessionEvents.filter { it.type == type }.map { it.message }

    private fun driveMode(sender: FirmwareCommandSender) = runBlocking {
        executeDriveModeChange(sender, DriveMode.SPORT, DriveMode.NORMAL, state = { VehicleState(isConnected = true) },
            connectionId = { 1 }, clock = { 0L }, firmwareLabel = { "test" })
    }

    private fun failedText(r: DriveCommandResult): String {
        assertTrue("$r", r is DriveCommandResult.Failed)
        return (r as DriveCommandResult.Failed).message
    }

    private fun assertNoForeignText(what: String, text: String, vararg foreign: String) {
        for (f in foreign) assertFalse("$what carries \"$f\": $text", text.contains(f, ignoreCase = true))
    }

    // ── /api/frs over Wi-Fi ─────────────────────────────────────────────────────────────────────────────────────────

    @Test fun `a refused drive mode request shows the status code only, never the reply's reason text`() {
        val port = serveOnce("HTTP/1.1 403 $MARK\r\nContent-Length: 0\r\n\r\n")
        val text = failedText(driveMode(wifi(port)))
        assertEquals(FirmwareFailure.driveModeFailed(FirmwareFailure.http(403)), text)
        assertNoForeignText("screen", text, MARK)
        assertNoForeignText("DM_CMD", events("DM_CMD").joinToString("\n"), MARK)
        assertTrue(events("DM_CMD").toString(), events("DM_CMD").any { it == "FAILED: ${FirmwareFailure.http(403)}" })
    }

    @Test fun `a 200 inside the reason text is not acceptance`() {
        val port = serveOnce("HTTP/1.1 500 x200 $MARK\r\nContent-Length: 0\r\n\r\n")
        assertEquals(FirmwareFailure.driveModeFailed(FirmwareFailure.http(500)), failedText(driveMode(wifi(port))))
    }

    @Test fun `an adapter that cannot be reached reads fixed text, never the socket's message`() {
        val text = failedText(driveMode(wifi(closedPort())))
        assertEquals(FirmwareFailure.driveModeFailed(FirmwareFailure.NOT_REACHED), text)
        assertNoForeignText("screen", text, "127.0.0.1", "refused", "Exception")
        assertNoForeignText("DM_CMD", events("DM_CMD").joinToString("\n"), "127.0.0.1", "refused", "Exception")
    }

    // #694: a full listen queue can reset instead of timing out on macOS. Inject only the
    // socket so production connect, exception translation, drive-mode handling and logging run.
    @Test fun `a connect that times out reads not reached, and the car is not watched for it`() {
        val socket = object : java.net.Socket() {
            override fun connect(endpoint: java.net.SocketAddress, timeout: Int) {
                throw java.net.SocketTimeoutException(MARK)
            }
            override fun getOutputStream(): java.io.OutputStream = error("No write before connection")
        }
        val sender = object : FirmwareCommandSender by wifi(0) {
            override suspend fun setDriveMode(mode: Int) =
                FirmwareApi.post(ApplicationProvider.getApplicationContext(), "127.0.0.1", "{}") { socket }
        }
        val text = failedText(driveMode(sender))
        assertTrue(socket.isClosed)
        assertEquals(FirmwareFailure.driveModeFailed(FirmwareFailure.NOT_REACHED), text)
        assertTrue(events("DM_CMD").toString(), events("DM_CMD").any { it == "FAILED: ${FirmwareFailure.NOT_REACHED}" })
        assertFalse(events("DM_CMD").toString(), events("DM_CMD").any { it.startsWith("NO ANSWER") })
    }

    @Test fun `a refused ESC request logs the status code only`() {
        val port = serveOnce("HTTP/1.1 404 $MARK\r\nContent-Length: 0\r\n\r\n")
        val vs = VehicleState(isConnected = true, escStatus = EscStatus.ON)   // synthetic: ESC Normal reported
        val outcome = runBlocking { EscCommand.execute(wifi(port), EscStatus.OFF, { vs }, connectionId = { 1 }) }
        assertEquals(EscCommand.Outcome.Failed(FirmwareFailure.http(404)), outcome)
        assertEquals("FAILED — ${FirmwareFailure.http(404)}", EscCommand.describe(EscStatus.OFF, outcome))
    }

    // ── #640: an adapter whose Wi-Fi password or Bluetooth PIN is still a factory default refuses car commands ────

    @Test fun `a locked adapter's drive mode refusal reads the owner's text, not a busy or success`() {
        val body = "{\"ok\":false,\"locked\":true}"
        val port = serveOnce("HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\n\r\n$body")
        assertEquals(FirmwareFailure.driveModeFailed(FirmwareFailure.LINK_DEFAULTS), failedText(driveMode(wifi(port))))
        assertTrue(events("DM_CMD").toString(), events("DM_CMD").any { it == "FAILED: ${FirmwareFailure.LINK_DEFAULTS}" })
    }

    @Test fun `a locked adapter's ESC refusal reads the owner's text`() {
        val body = "{\"ok\":false,\"locked\":true}"
        val port = serveOnce("HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\n\r\n$body")
        val vs = VehicleState(isConnected = true, escStatus = EscStatus.ON)   // synthetic: ESC Normal reported
        val outcome = runBlocking { EscCommand.execute(wifi(port), EscStatus.OFF, { vs }, connectionId = { 1 }) }
        assertEquals(EscCommand.Outcome.Failed(FirmwareFailure.LINK_DEFAULTS), outcome)
    }

    // ── any sender: a foreign exception's message never reaches the screen or a log ────────────────────────────────

    private class Failing(val e: Throwable) : FirmwareCommandSender {
        override suspend fun setDriveMode(mode: Int): Result<Unit> = Result.failure(e)
        override suspend fun setEscMode(mode: Int): Result<Unit> = Result.failure(e)
    }

    @Test fun `a sender failing with another exception reads the generic fixed text`() {
        val text = failedText(driveMode(Failing(RuntimeException(MARK))))
        assertEquals(FirmwareFailure.driveModeFailed(FirmwareFailure.FAILED), text)
        assertNoForeignText("DM_CMD", events("DM_CMD").joinToString("\n"), MARK)

        val vs = VehicleState(isConnected = true, escStatus = EscStatus.ON)
        val outcome = runBlocking { EscCommand.execute(Failing(IOException(MARK)), EscStatus.OFF, { vs }, connectionId = { 1 }) }
        assertEquals(EscCommand.Outcome.Failed(FirmwareFailure.FAILED), outcome)
    }

    @Test fun `a Bluetooth GATT status is the one part of a foreign message that is kept`() {
        val text = failedText(driveMode(Failing(IOException("BLE write failed (GATT 133) $MARK"))))
        assertEquals(FirmwareFailure.driveModeFailed("${FirmwareFailure.FAILED} (GATT 133)"), text)
        assertNoForeignText("DM_CMD", events("DM_CMD").joinToString("\n"), MARK)
    }

    // ── WebSocket upgrade ───────────────────────────────────────────────────────────────────────────────────────────

    private fun upgradeError(reply: String): IOException {
        val t = WebSocketSlcanTransport("127.0.0.1", serveOnce(reply))
        try {
            runBlocking { t.open() }
        } catch (e: IOException) {
            return e
        } finally { t.close() }
        throw AssertionError("open() accepted: $reply")
    }

    @Test fun `a refused upgrade names the status code only, never the reply's headers`() {
        val e = upgradeError("HTTP/1.1 403 $MARK\r\nX-Info: $MARK\r\n\r\n")
        assertEquals("Upgrade failed: HTTP 403", e.message)
    }

    @Test fun `a 101 inside the reason text or a header is not an upgrade`() {
        assertEquals("Upgrade failed: HTTP 400", upgradeError("HTTP/1.1 400 x101\r\nX-Info: 101\r\n\r\n").message)
        assertEquals("Upgrade failed: no HTTP status code", upgradeError("$MARK 101\r\n\r\n").message)
    }

    @Test fun `a replaced connection cannot receive a queued Wi-Fi write`() {
        var current = true
        val socket = object : java.net.Socket() {
            override fun connect(endpoint: java.net.SocketAddress, timeout: Int) { current = false }
            override fun getOutputStream() = object : java.io.OutputStream() {
                override fun write(b: Int) = error("Unexpected write to replacement")
            }
        }
        val sender = object : FirmwareCommandSender by wifi(0) {
            override suspend fun setDriveMode(mode: Int) =
                FirmwareApi.post(ApplicationProvider.getApplicationContext(), "127.0.0.1", "{}") { socket }
        }
        val result = driveMode(com.openrs.dash.can.LoggedCommandSender(sender,
            com.openrs.dash.can.CommandPermit { current }))
        assertTrue(socket.isClosed)
        assertEquals(FirmwareFailure.driveModeFailed(FirmwareFailure.NOT_CONNECTED), failedText(result))
    }

    @Test fun `an HTTP reset after the write leaves mode delivery uncertain`() = runBlocking {
        val output = java.io.ByteArrayOutputStream()
        val socket = object : java.net.Socket() {
            override fun connect(endpoint: java.net.SocketAddress, timeout: Int) {}
            override fun getOutputStream() = output
            override fun getInputStream(): java.io.InputStream = throw java.net.SocketException(MARK)
        }
        val reply = FirmwareApi.post(ApplicationProvider.getApplicationContext(), "127.0.0.1", "{}") { socket }
        assertTrue(output.size() > 0)
        assertEquals(FirmwareFailure.NO_REPLY, FirmwareFailure.textOf(reply.exceptionOrNull()))
    }

    @Test fun `cancelling during an HTTP connect prevents writing a control`() = runBlocking {
        val job = kotlinx.coroutines.Job()
        val output = java.io.ByteArrayOutputStream()
        val socket = object : java.net.Socket() {
            override fun connect(endpoint: java.net.SocketAddress, timeout: Int) { job.cancel() }
            override fun getOutputStream() = output
            override fun getInputStream(): java.io.InputStream = throw java.net.SocketException(MARK)
        }
        val call = runCatching { kotlinx.coroutines.withContext(job) {
            FirmwareApi.post(ApplicationProvider.getApplicationContext(), "127.0.0.1", "{}") { socket }
        } }
        assertTrue(call.exceptionOrNull() is kotlinx.coroutines.CancellationException)
        assertEquals(0, output.size())
    }

    @Test fun `the Wi-Fi socket takes the command before its send event is emitted`() = runBlocking {
        val h = EventLogHarness()
        h.start()
        try {
            val output = java.io.ByteArrayOutputStream()
            var sentBeforeWrite = false
            com.openrs.dash.diagnostics.EventLog.position = {
                if (output.size() == 0) sentBeforeWrite = true
                null
            }
            val socket = object : java.net.Socket() {
                override fun connect(endpoint: java.net.SocketAddress, timeout: Int) {}
                override fun getOutputStream() = output
                override fun getInputStream() = "HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n".byteInputStream()
            }
            val sender = object : FirmwareCommandSender by wifi(0) {
                override suspend fun setDriveMode(mode: Int) =
                    FirmwareApi.post(ApplicationProvider.getApplicationContext(), "127.0.0.1", "{}") { socket }
            }
            val api = com.openrs.dash.can.LoggedCommandSender(sender, com.openrs.dash.can.CommandPermit { true })
            assertTrue(api.setDriveMode(1).isSuccess)
            assertTrue(output.size() > 0)
            assertFalse(sentBeforeWrite)
            assertEquals(listOf("cmd.sent", "cmd.reply"), h.events().map { it.getString("k") })
        } finally { h.close() }
    }
}
