package com.openrs.dash.can

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.Socket

/** Firmware rejected the command because a mode change is already in progress. */
class BusyException : RuntimeException("Drive mode change already in progress")

/**
 * The text of a failed firmware command (#604): fixed wording chosen by the app, shown in the drive mode dock and written
 * to the DM_CMD / ESC_CMD events and the export. Never the adapter's reply, its status line's reason text or another
 * exception's message — at most the HTTP status code's three digits ([http]).
 */
object FirmwareFailure {
    const val NOT_CONNECTED = "Not connected to the adapter"
    const val NOT_REACHED = "Couldn't reach the adapter"
    const val NO_REPLY = "The adapter didn't answer"
    const val NOT_SENT = "The command couldn't be sent"
    const val MAYBE_NOT_DELIVERED = "The adapter may not have received the command"
    const val ADAPTER_ERROR = "The adapter reported an error"
    const val UNEXPECTED_REPLY = "Unexpected reply from the adapter"
    const val FAILED = "The command failed"
    /**
     * The adapter refuses car commands while its Wi-Fi password or Bluetooth PIN is still a factory default (#640, the
     * owner's decision and wording): `+FRS:LOCKED` over the SLCAN link, `{"locked":true}` over REST.
     */
    const val LINK_DEFAULTS = "The adapter takes no drive-mode or ESC commands until its Wi-Fi password and " +
        "Bluetooth PIN are changed from the defaults (adapter settings page)."

    /**
     * True for the one failure after which the request may still be carried out and the car can still be watched
     * (#694): no answer in time after the write went out ([NO_REPLY]). The drive-mode and ESC flows then watch the car
     * and send nothing again. A Bluetooth write whose delivery is unknown ([MAYBE_NOT_DELIVERED]) is not one: that
     * write fails without confirming the vehicle. If the link remains open, its possible reply is quarantined
     * before another write (`BleCommandSendFailureTest`). A command failure never triggers an automatic resend.
     */
    fun mayBeCarriedOut(text: String): Boolean = text == NO_REPLY

    /** A reply whose status was not 200: the code's three digits only, or [UNEXPECTED_REPLY] for a line with none. */
    fun http(code: Int?): String = code?.let { "The adapter refused the command (HTTP $it)" } ?: UNEXPECTED_REPLY

    fun uncertain(reason: String) = reason.startsWith(MAYBE_NOT_DELIVERED) || reason == UNEXPECTED_REPLY

    /** The drive mode dock's line for a failed request. */
    fun driveModeFailed(reason: String): String =
        if (uncertain(reason)) "Mode change unconfirmed — $reason"
        else "Mode change failed — $reason"

    /**
     * The text for a failed command's exception: a [FirmwareCommandException]'s fixed text, any other [FAILED] with its
     * [gattTail]. No other part of a foreign exception's message is read.
     */
    fun textOf(e: Throwable?): String = (e as? FirmwareCommandException)?.message ?: (FAILED + gattTail(e))

    /**
     * " (GATT 133)" when [e]'s message names a Bluetooth GATT status, else "": the status digits are the one part of a
     * write failure's text that the export keeps as its diagnostic tail (#263), never the rest of the message (#604).
     */
    fun gattTail(e: Throwable?): String =
        GATT_STATUS.find(e?.message.orEmpty())?.groupValues?.get(1)?.let { " (GATT $it)" } ?: ""

    private val GATT_STATUS = Regex("""\bGATT (\d{1,3})\b""")
}

/** A failed firmware command. [message] is always one of the [FirmwareFailure] texts (#604). */
class FirmwareCommandException(text: String) : RuntimeException(text)

/**
 * Transport-agnostic interface for sending firmware commands.
 *
 * Two implementations:
 * - [FirmwareApi] (WiFi): REST POST to `/api/frs` over WiFi
 * - [BleFirmwareApi] (BLE): `AT+FRS=key,value\r` via SLCAN transport
 *
 * Both route to the same firmware handler functions — different entry points,
 * identical behaviour.
 */
interface FirmwareCommandSender {
    suspend fun setDriveMode(mode: Int): Result<Unit>
    suspend fun setEscMode(mode: Int): Result<Unit>
    /**
     * Returns once a command can be written at once. A caller that times the car's answer from its request
     * ([executeDriveModeChange], [EscCommand]) calls this before it reads the car's state and takes its request time, so
     * a wait inside the sender never uses up its confirmation window (#720). Never throws, except cancellation.
     */
    suspend fun readyToSend() {}

    /**
     * Start-stop on or off (#642). The firmware reads 0x2D8 first and presses the button once only when the car reads the
     * other state; OK is acceptance only — [StartStopCommand] confirms from 0x2D8. A sender without the command (older
     * firmware has none) fails with [FirmwareFailure.ADAPTER_ERROR] and sends nothing.
     */
    suspend fun setStartStop(on: Boolean): Result<Unit> =
        Result.failure(FirmwareCommandException(FirmwareFailure.ADAPTER_ERROR))
}

/**
 * BLE firmware command sender — sends `AT+FRS` commands via the SLCAN transport.
 *
 * Commands are written to the same transport (BLE GATT, TCP, or WebSocket) that
 * carries SLCAN frames. Responses (`+FRS:OK`, `+FRS:BUSY`, `+FRS:LOCKED`, `+FRS:ERROR,msg`) are
 * routed to [SlcanConnection.commandResponseChannel] by the frame dispatch loop.
 *
 * A reply does not name its command, so one command is out at a time, and after a command that got no answer in
 * [REPLY_WAIT_MS] the next one is held until that answer arrives late (it is discarded) or [LATE_ANSWER_MS] have passed
 * since the unanswered write (#720): a late `OK` is never read as the next command's acceptance. An answer later than
 * that can still be misread. The hold is taken in [readyToSend], before the caller starts timing the car's answer.
 * [clock] is a monotonic millisecond clock.
 */
class BleFirmwareApi(
    private val connection: SlcanConnection,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
) : FirmwareCommandSender {
    private val oneAtATime = Mutex()
    /** A reply belongs only to this connection's submitted command, never merely to a wait on its channel. */
    private data class PendingReply(val transport: SlcanTransport, val attempt: Int, val submittedNanos: Long, val writtenAt: Long)
    private var unanswered: PendingReply? = null

    private fun current(pending: PendingReply) =
        connection.transport === pending.transport && connection.isCurrentAttempt(pending.attempt)

    private suspend fun nextReply(pending: PendingReply): SlcanConnection.FirmwareReply? {
        while (current(pending)) {
            val reply = connection.commandResponseChannel.receive()
            if (!current(pending)) return null
            if (reply.transport === pending.transport && reply.attempt == pending.attempt &&
                reply.receivedNanos - pending.submittedNanos > 0L) return reply
        }
        return null
    }

    override suspend fun setDriveMode(mode: Int): Result<Unit> =
        sendCommand("driveMode", mode.toString())

    override suspend fun setEscMode(mode: Int): Result<Unit> =
        sendCommand("escMode", mode.toString())

    override suspend fun setStartStop(on: Boolean): Result<Unit> =
        sendCommand("startStop", if (on) "1" else "0")   // 19 bytes: one ATT write at MTU 23 ("off" would be 21)

    override suspend fun readyToSend() = oneAtATime.withLock { awaitLateAnswer() }

    /** An earlier command's answer may still be on its way: wait for it or for the end of its window, and discard it. */
    private suspend fun awaitLateAnswer() {
        val pending = unanswered ?: return
        val left = LATE_ANSWER_MS - (clock() - pending.writtenAt)
        if (left > 0 && current(pending)) withTimeoutOrNull(left) { nextReply(pending) }
        unanswered = null
    }

    private suspend fun sendCommand(key: String, value: String): Result<Unit> = oneAtATime.withLock {
        val transport = connection.transport
            ?: return Result.failure(FirmwareCommandException(FirmwareFailure.NOT_CONNECTED))

        val attempt = connection.frameAttempt
        awaitLateAnswer()   // a caller did this in readyToSend(); here for one that did not, or another command got in between

        if (connection.transport !== transport || !connection.isCurrentAttempt(attempt)) return CommandPermit.refused()

        // Drain any stale responses
        while (connection.commandResponseChannel.tryReceive().isSuccess) { }

        // A failed send is a failed command, never an exception out of the Result contract: the UI launches have no
        // catch. BleGattCore throws IOException when a write is refused, fails or isn't acknowledged (#218 closes the
        // link then). Cancellation isn't an IOException — it still ends the caller.
        val sender = kotlin.coroutines.coroutineContext
        var pending: PendingReply? = null
        try {
            transport.writeDiagnostic("AT+FRS=$key,$value\r") {
                // A previous GATT operation may have held the writer while a stale answer arrived.
                while (connection.commandResponseChannel.tryReceive().isSuccess) { }
                // GATT invokes this after preparing the characteristic, immediately before writeCharacteristic.
                // Recheck the caller and car after clock bookkeeping, before opening the reply window.
                val writtenAt = clock()
                if (!CommandPermit.eligible(sender) || connection.transport !== transport ||
                    !connection.isCurrentAttempt(attempt)) throw WriteFailure.notSent("Command no longer eligible")
                pending = PendingReply(transport, attempt, System.nanoTime(), writtenAt)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            // If a non-BLE transport cancels after submission, retain the same unanswered-request hold.
            unanswered = pending
            throw e
        } catch (e: java.io.IOException) {
            // A failure after submission may still produce an unlabelled answer. Quarantine it on this attempt only.
            if (!WriteFailure.isNotSent(e)) unanswered = pending
            return Result.failure(FirmwareCommandException(
                (if (WriteFailure.isNotSent(e)) FirmwareFailure.NOT_SENT else FirmwareFailure.MAYBE_NOT_DELIVERED) +
                    FirmwareFailure.gattTail(e)))
        }

        // Outstanding from the write on, not from the end of the wait (#747): a caller cancelled while it waits (the
        // Mode stage closing) leaves the mark set, as an unanswered command does, and the next command is held for it
        val sent = pending ?: return Result.failure(FirmwareCommandException(FirmwareFailure.NOT_SENT))
        unanswered = sent
        val response = withTimeoutOrNull(REPLY_WAIT_MS) { nextReply(sent) }
            ?: return Result.failure(FirmwareCommandException(FirmwareFailure.NO_REPLY))
        unanswered = null
        return classifyReply(response.text).onSuccess { FirmwareAnswer.accepted(response.elapsedNanos) }
    }

    companion object {
        /** How long a command waits for its answer. */
        const val REPLY_WAIT_MS = 5_000L
        /** After an unanswered command's write, how long its answer is still expected. A chosen value: no adapter timing was measured. */
        const val LATE_ANSWER_MS = 10_000L
    }

    /**
     * A `+FRS:` reply by its status word alone (#607): `OK` accepted; `BUSY` busy and `ERROR` failed, each alone or
     * before a comma; anything else unexpected. Never by "OK" anywhere in the line: an error whose reason text holds the
     * letters is not an acceptance. The firmware's own text after `ERROR,`, and any other reply, stay out of the
     * failure (#604).
     */
    private fun classifyReply(response: String): Result<Unit> {
        val status = response.removePrefix("+FRS:").trimEnd()
        return when {
            status == "OK" -> Result.success(Unit)
            status == "BUSY" || status.startsWith("BUSY,") -> Result.failure(BusyException())
            status == "LOCKED" -> Result.failure(FirmwareCommandException(FirmwareFailure.LINK_DEFAULTS))
            status == "ERROR" || status.startsWith("ERROR,") ->
                Result.failure(FirmwareCommandException(FirmwareFailure.ADAPTER_ERROR))
            else -> Result.failure(FirmwareCommandException(FirmwareFailure.UNEXPECTED_REPLY))
        }
    }
}

/**
 * WiFi firmware command sender — REST POST to `/api/frs`.
 * Wraps the existing [FirmwareApi] static methods.
 */
class WiFiFirmwareApi(
    private val ctx: Context,
    private val host: String
) : FirmwareCommandSender {
    override suspend fun setDriveMode(mode: Int): Result<Unit> =
        FirmwareApi.setDriveMode(ctx, host, mode)

    override suspend fun setEscMode(mode: Int): Result<Unit> =
        FirmwareApi.setEscMode(ctx, host, mode)

    override suspend fun setStartStop(on: Boolean): Result<Unit> =
        FirmwareApi.setStartStop(ctx, host, on)
}

/**
 * Thin HTTP client for the openrs-fw REST API (`POST /api/frs`).
 *
 * Creates sockets through the WiFi [Network]'s socket factory so
 * Android routes traffic to the WiCAN AP even when it has no internet.
 * Without explicit binding, Android 10+ silently routes new sockets
 * through cellular, causing all commands to time out.
 */
object FirmwareApi {

    suspend fun setDriveMode(ctx: Context, host: String, mode: Int): Result<Unit> =
        post(ctx, host, """{"token":"openrs","driveMode":$mode}""", checkBusy = true)

    // Busy is reported like a drive-mode request (#125); OK is request acceptance only — callers confirm on CAN
    suspend fun setEscMode(ctx: Context, host: String, mode: Int): Result<Unit> =
        post(ctx, host, """{"token":"openrs","escMode":$mode}""", checkBusy = true)

    // Busy and locked as for ESC (#642); OK is acceptance only — StartStopCommand confirms on CAN 0x2D8
    suspend fun setStartStop(ctx: Context, host: String, on: Boolean): Result<Unit> =
        post(ctx, host, """{"token":"openrs","startStop":$on}""", checkBusy = true)

    /** A failed request's fixed text by the exception's kind; its message is never read (#604). */
    private fun failureText(e: Exception): String = when (e) {
        is java.net.SocketTimeoutException -> FirmwareFailure.NO_REPLY   // a read timeout only: post() turns a connect timeout into NOT_REACHED
        is WicanApi.ReplyHeadTooLongException -> FirmwareFailure.UNEXPECTED_REPLY
        is java.io.IOException -> FirmwareFailure.NOT_REACHED
        else -> FirmwareFailure.FAILED
    }

    /**
     * The Wi-Fi network the open connection runs on (#324): `CanDataService` sets it when a Wi-Fi connection starts and
     * clears it when the connection ends; null over Bluetooth and with no connection.
     */
    @Volatile var connectionNetwork: Network? = null

    /**
     * The network a request to the adapter is sent on: the connection's own adapter network while one is open (#751),
     * so drive-mode, ESC and start-stop requests, the status request and the reboot reach the adapter the dashboard is
     * reading and not whatever answers at its address on another joined Wi-Fi network. With no Wi-Fi connection (the
     * reboot from GARAGE while disconnected or on Bluetooth): the default network if it is Wi-Fi, else the first Wi-Fi
     * network listed, as before.
     */
    internal fun findWifiNetwork(ctx: Context): Network? {
        connectionNetwork?.let { return it }
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val active = cm.activeNetwork
        if (active != null) {
            val caps = cm.getNetworkCapabilities(active)
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) return active
        }
        @Suppress("DEPRECATION")
        for (net in cm.allNetworks) {
            val caps = cm.getNetworkCapabilities(net) ?: continue
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return net
        }
        return null
    }

    internal suspend fun post(
        ctx: Context, host: String, json: String, checkBusy: Boolean = false,
        createSocket: (Context) -> Socket = { findWifiNetwork(it)?.socketFactory?.createSocket() ?: Socket() }
    ): Result<Unit> = withContext(Dispatchers.IO) {
        var writing = false
        var flushed = false
        try {
            // Commands on a verified network use the peer's numeric address, including an IPv6 literal.
            val hasPort = host.count { it == ':' } == 1
            val port = if (hasPort) host.substringAfter(':').toInt() else 80
            val hostname = if (hasPort) host.substringBefore(':') else host

            val s = createSocket(ctx)
            try {
                // A connection never made is "not reached", not "no answer": NO_REPLY means the request was written,
                // and the drive-mode flow watches the car on it (#694).
                try { s.connect(InetSocketAddress(hostname, port), 3_000) }
                catch (_: java.net.SocketTimeoutException) { throw java.net.ConnectException() }
                s.soTimeout = 5_000

                val request = "POST /api/frs HTTP/1.1\r\n" +
                    "Host: ${if (!hasPort && ':' in host) "[$host]" else host}\r\n" +
                    "Content-Type: application/json\r\n" +
                    "Content-Length: ${json.toByteArray(Charsets.ISO_8859_1).size}\r\n" +
                    "Connection: close\r\n" +
                    "\r\n" +
                    json

                val output = s.getOutputStream()
                val bytes = request.toByteArray(Charsets.ISO_8859_1)
                val accepted = CommandPermit.submit {
                    writing = true
                    output.write(bytes)
                    true
                }
                if (!accepted) return@withContext CommandPermit.refused()
                output.flush()
                flushed = true

                val reader = BufferedReader(InputStreamReader(s.getInputStream()))
                val head = WicanApi.HeadReader(reader)   // status line + headers: at most MAX_HEAD_CHARS, else it throws
                // Only the status code is read: the reason text after it is the adapter's (#604)
                val code = WicanApi.httpStatusCode(head.readLine() ?: "")
                if (code != 200)
                    return@withContext Result.failure(FirmwareCommandException(FirmwareFailure.http(code)))

                // Read response body to check for busy status.
                // Parse Content-Length from headers and read that many characters (the reader counts characters,
                // Content-Length counts bytes: the same for the firmware's ASCII reply) — do NOT loop until EOF,
                // because the ESP-IDF HTTP server may keep the connection open longer than our soTimeout.
                // The claimed length never sizes a buffer: at most MAX_REPLY_CHARS are read (an Int.MAX_VALUE claim was
                // an OutOfMemoryError, an Error this catch does not hold).
                if (checkBusy) {
                    var contentLength = -1
                    while (true) {
                        val hdr = head.readLine() ?: break
                        if (hdr.isBlank()) break
                        if (hdr.startsWith("Content-Length:", ignoreCase = true))
                            contentLength = hdr.substringAfter(":").trim().toIntOrNull() ?: -1
                    }
                    if (contentLength > 0) {
                        val body = WicanApi.readUpTo(reader, minOf(contentLength, WicanApi.MAX_REPLY_CHARS))
                        if (body.contains("\"busy\":true"))
                            return@withContext Result.failure(BusyException())
                        if (body.contains("\"locked\":true"))   // #640: a link default is in place
                            return@withContext Result.failure(FirmwareCommandException(FirmwareFailure.LINK_DEFAULTS))
                    }
                }

                // Capture the accepted response before closing the socket or resuming the caller.
                FirmwareAnswer.accepted()
                Result.success(Unit)
            } finally {
                // Closing a completed exchange cannot change its answer, receipt or original failure.
                try { s.close() } catch (_: java.io.IOException) { }
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            // A reset while reading says nothing about whether the adapter carried out the POST.
            val reason = when {
                e is WicanApi.ReplyHeadTooLongException -> FirmwareFailure.UNEXPECTED_REPLY
                e is java.io.IOException && flushed -> FirmwareFailure.NO_REPLY
                e is java.io.IOException && writing -> FirmwareFailure.MAYBE_NOT_DELIVERED
                else -> failureText(e)
            }
            Result.failure(FirmwareCommandException(reason))
        }
    }
}

/**
 * Parsed response from the WiCAN `/check_status` endpoint.
 *
 * Fields map directly to the JSON keys returned by the device.
 * [obdPortVoltage] is the adapter's ADC reading of the OBD-II port supply —
 * this is NOT the car battery voltage from the PCM (DID 0x0304).
 */
data class DeviceStatus(
    val firmwareVersion: String,
    val hardwareVersion: String,
    val deviceId: String,
    val canDatarate: String,
    val canMode: String,
    val protocol: String,
    val bleStatus: String,
    val obdPortVoltage: Double,
    val sleepStatus: String,
    val sleepVolt: String,
    val wifiMode: String
) {
    companion object {
        fun fromJson(json: JSONObject): DeviceStatus {
            val voltStr = json.optString("batt_voltage", "0")
                .replace("V", "").trim()
            return DeviceStatus(
                firmwareVersion = json.optString("fw_version", ""),
                hardwareVersion = json.optString("hw_version", ""),
                deviceId        = json.optString("device_id", ""),
                canDatarate     = json.optString("can_datarate", ""),
                canMode         = json.optString("can_mode", ""),
                protocol        = json.optString("protocol", ""),
                bleStatus       = json.optString("ble_status", ""),
                obdPortVoltage  = voltStr.toDoubleOrNull() ?: 0.0,
                sleepStatus     = json.optString("sleep_status", ""),
                sleepVolt       = json.optString("sleep_volt", ""),
                wifiMode        = json.optString("wifi_mode", "")
            )
        }
    }
}

/**
 * Client for the stock WiCAN HTTP API (both USB and Pro).
 *
 * Uses the same WiFi network binding as [FirmwareApi] to ensure traffic
 * routes through the adapter's AP even when cellular is available.
 */
object WicanApi {

    /**
     * The most of an adapter HTTP reply's body that is read into memory, in characters. The adapter's replies are a
     * few hundred characters. A reply's own `Content-Length` never sizes a buffer, so a body that claims or sends more
     * cannot ask for an arbitrary allocation (`FirmwareHttpBodyLimitTest`). The head is bounded by [MAX_HEAD_CHARS].
     */
    const val MAX_REPLY_CHARS = 65_536

    /**
     * The most of an adapter HTTP reply's head (status line, header lines and the blank line, line ends included) that
     * is read, in characters: the WebSocket upgrade's header bound, far above an ESP-IDF httpd head. Read through
     * [HeadReader], so one endless header line cannot grow a buffer for ever (`FirmwareHttpBodyLimitTest`).
     */
    const val MAX_HEAD_CHARS = 16 * 1024

    /** A reply's head ran past [MAX_HEAD_CHARS]. Its message is fixed text, never the adapter's. */
    class ReplyHeadTooLongException : java.io.IOException("reply head over $MAX_HEAD_CHARS characters")

    /**
     * Reads a reply's head line by line from [reader], [MAX_HEAD_CHARS] in all across every line it returns. A line
     * ends at LF; a CR before it is dropped. Leaves [reader] at the first body character after the blank line.
     */
    internal class HeadReader(private val reader: BufferedReader) {
        private var used = 0

        /** The next line without its line end; null at the end of the reply before any character. */
        fun readLine(): String? {
            val sb = StringBuilder()
            while (true) {
                val c = reader.read()
                if (c < 0) return if (sb.isEmpty()) null else sb.toString()
                if (++used > MAX_HEAD_CHARS) throw ReplyHeadTooLongException()
                if (c == '\n'.code) return sb.removeSuffix("\r").toString()
                sb.append(c.toChar())
            }
        }
    }

    /** Reads at most [limit] characters from [reader], fewer if the reply ends first. [limit] is at most [MAX_REPLY_CHARS] + 1. */
    internal fun readUpTo(reader: BufferedReader, limit: Int): String {
        require(limit in 0..MAX_REPLY_CHARS + 1)
        val buf = CharArray(limit)
        var read = 0
        while (read < limit) {
            val n = reader.read(buf, read, limit - read)
            if (n < 0) break
            read += n
        }
        return String(buf, 0, read)
    }

    private const val TOO_LONG = "reply over $MAX_REPLY_CHARS characters"
    private const val HEAD_TOO_LONG = "reply head over $MAX_HEAD_CHARS characters"

    /**
     * Query the device's `/check_status` endpoint.
     * Returns null on any failure (timeout, parse error, not on WiFi).
     *
     * The reply carries the adapter's Wi-Fi and MQTT passwords in plain text, so no part of it is logged (#370): a
     * failure logs the HTTP status code or the exception's class name, never the exception, its message or the status
     * line's reason text. Android's `org.json` repeats its whole input in a parse error's message.
     */
    suspend fun checkStatus(ctx: Context, host: String): DeviceStatus? =
        withContext(Dispatchers.IO) {
            try {
                val port = if (':' in host) host.substringAfter(':').toInt() else 80
                val hostname = host.substringBefore(':')

                val wifi = FirmwareApi.findWifiNetwork(ctx)
                val socket = wifi?.socketFactory?.createSocket() ?: Socket()

                socket.use { s ->
                    s.connect(InetSocketAddress(hostname, port), 3_000)
                    s.soTimeout = 5_000

                    val request = "GET /check_status HTTP/1.1\r\n" +
                        "Host: $host\r\n" +
                        "Connection: close\r\n" +
                        "\r\n"

                    s.getOutputStream().apply {
                        write(request.toByteArray(Charsets.ISO_8859_1))
                        flush()
                    }

                    val reader = BufferedReader(InputStreamReader(s.getInputStream()))
                    val head = HeadReader(reader)
                    val statusLine = head.readLine() ?: return@withContext null
                    val code = httpStatusCode(statusLine)
                    if (code != 200) {
                        logFailure("check_status", httpStatusText(code))
                        return@withContext null
                    }

                    // Skip headers until blank line
                    var contentLength = -1
                    while (true) {
                        val hdr = head.readLine() ?: break
                        if (hdr.isBlank()) break
                        if (hdr.startsWith("Content-Length:", ignoreCase = true))
                            contentLength = hdr.substringAfter(":").trim().toIntOrNull() ?: -1
                    }

                    // Read body: never more than MAX_REPLY_CHARS, whatever the reply claims or sends
                    if (contentLength > MAX_REPLY_CHARS) {
                        logFailure("check_status", TOO_LONG)
                        return@withContext null
                    }
                    val body = if (contentLength > 0) {
                        readUpTo(reader, contentLength)
                    } else {
                        readUpTo(reader, MAX_REPLY_CHARS + 1).also {
                            if (it.length > MAX_REPLY_CHARS) {
                                logFailure("check_status", TOO_LONG)
                                return@withContext null
                            }
                        }
                    }

                    DeviceStatus.fromJson(JSONObject(body))
                }
            } catch (e: ReplyHeadTooLongException) {
                logFailure("check_status", HEAD_TOO_LONG)   // fixed text: R8 renames the app's own class names
                null
            } catch (e: Exception) {
                logFailure("check_status", e.javaClass.simpleName)
                null
            }
        }

    /**
     * Reboot the WiCAN device via `POST /system_reboot`.
     * Returns true if the device acknowledged the reboot.
     */
    suspend fun reboot(ctx: Context, host: String): Boolean =
        withContext(Dispatchers.IO) {
            try {
                val port = if (':' in host) host.substringAfter(':').toInt() else 80
                val hostname = host.substringBefore(':')

                val wifi = FirmwareApi.findWifiNetwork(ctx)
                val socket = wifi?.socketFactory?.createSocket() ?: Socket()

                socket.use { s ->
                    s.connect(InetSocketAddress(hostname, port), 3_000)
                    s.soTimeout = 5_000

                    val request = "POST /system_reboot HTTP/1.1\r\n" +
                        "Host: $host\r\n" +
                        "Content-Length: 0\r\n" +
                        "Connection: close\r\n" +
                        "\r\n"

                    s.getOutputStream().apply {
                        write(request.toByteArray(Charsets.ISO_8859_1))
                        flush()
                    }

                    val reader = BufferedReader(InputStreamReader(s.getInputStream()))
                    val statusLine = HeadReader(reader).readLine() ?: return@withContext false
                    val code = httpStatusCode(statusLine)
                    if (code != 200) logFailure("reboot", httpStatusText(code))
                    code == 200
                }
            } catch (e: ReplyHeadTooLongException) {
                logFailure("reboot", HEAD_TOO_LONG)
                false
            } catch (e: Exception) {
                logFailure("reboot", e.javaClass.simpleName)
                false
            }
        }

    /**
     * The one log line for a failed adapter request (#370): [what] is the HTTP status code's three digits, an
     * exception's class name or one of the fixed over-limit texts (body, head), never other text the adapter sent. No throwable: its
     * message can repeat the reply.
     */
    private fun logFailure(request: String, what: String) =
        android.util.Log.d("WicanApi", "$request failed: $what")

    /**
     * The status line's three-digit code, or null when the line has none. Only the code is read: the reason text after
     * it comes from the adapter, and a "200" inside it (`HTTP/1.1 500 x200`) is not a success.
     */
    internal fun httpStatusCode(statusLine: String): Int? =
        Regex("""^HTTP/\S+\s+(\d{3})(?:\s|$)""").find(statusLine)?.groupValues?.get(1)?.toInt()

    /** "HTTP 500", or "no HTTP status code" for a line that has none: the log text for [httpStatusCode]'s result. */
    private fun httpStatusText(code: Int?): String = code?.let { "HTTP $it" } ?: "no HTTP status code"
}
