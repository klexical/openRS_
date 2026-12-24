package com.openrs.dash.can

/**
 * The longest adapter line any transport passes on (#253). Above every legal line: an SLCAN data frame is at most 30
 * characters (`T` + 8 ID + DLC + 16 data + 4 timestamp) and the longest documented adapter line is the ~84-character
 * `AT+FRS?` state reply. A longer line is refused whole and counted, never delivered cut short: `OPENRS:` / `+FRS:` lines
 * are matched by prefix, so a truncated one would still read as a reply.
 */
internal const val MAX_SLCAN_LINE_CHARS = 256

/** One socket read can supply part of a report, several reports, or both. Sample the ordering
 * clock before calling the session clock, and keep the three values together through assembly. */
internal class LineReceipt {
    private val nanos = System.nanoTime()
    private val elapsedNanos = android.os.SystemClock.elapsedRealtimeNanos()
    private val wallMs = com.openrs.dash.diagnostics.DiagnosticLogger.sessionClock()

    fun line(text: String) = ReceivedLine(text, wallMs, nanos, elapsedNanos)
}

/** Time at the first app-owned buffer. Wall time dates samples, nanos orders commands and elapsedNanos includes sleep. */
class ReceivedLine(
    val text: String,
    val wallMs: Long = com.openrs.dash.diagnostics.DiagnosticLogger.sessionClock(),
    val nanos: Long = System.nanoTime(),
    val elapsedNanos: Long = android.os.SystemClock.elapsedRealtimeNanos(),
)

/**
 * One physical attempt. A producer can end it before a buffered reader sees EOF.
 * Ending it never calls into the link or recorder locks, and cannot affect a replacement.
 */
class TransportAttempt internal constructor() {
    @Volatile internal var ended = false
        private set

    internal fun end() { ended = true }
}

/**
 * Abstraction over the physical transport used to exchange SLCAN frames
 * with a WiCAN / MeatPi adapter.
 *
 * Implementations: [TcpSlcanTransport] (raw TCP), [WebSocketSlcanTransport]
 * (WebSocket over TCP), and BLE GATT.
 *
 * All SLCAN lines are `\r`-delimited (0x0D). The transport handles any
 * framing overhead (WebSocket masking, BLE packet boundaries, etc.)
 * transparently.
 */
interface SlcanTransport {
    /** A callback transport owns the lifetime. For a synchronous reader the connection supplies it. */
    val lifetime: TransportAttempt? get() = null

    /** Wi-Fi controls use this attempt's endpoint, including a probe hand-over or a retry after settings changed. */
    val commandHost: String? get() = null

    /** Open the underlying connection. Throws on failure. */
    suspend fun open()

    /**
     * Read one `\r`-delimited SLCAN line.
     * Returns `null` on EOF / disconnect.
     */
    suspend fun readLine(): String?

    /** Buffered transports capture this before enqueueing, rather than when the consumer resumes. */
    suspend fun readReceivedLine(): ReceivedLine? = readLine()?.let { ReceivedLine(it) }

    /**
     * Write a raw SLCAN frame string.
     * The transport handles any framing (WebSocket wrapping, etc.).
     * Must be thread-safe — callers may write from multiple coroutines.
     */
    suspend fun writeLine(frame: String)

    /**
     * [writeLine] with what it established about delivery (#248). A transport that can only succeed or throw keeps this
     * default; a failure is still thrown (see [WriteFailure] for the not-sent / uncertain prefixes).
     */
    suspend fun write(frame: String): WriteOutcome { writeLine(frame); return WriteOutcome.SENT }

    /** Register reply ownership after any wait for the writer, immediately before submitting the bytes that complete the line. */
    suspend fun writeDiagnostic(frame: String, beforeSubmit: () -> Unit): WriteOutcome {
        beforeSubmit()
        return write(frame)
    }

    /** Close the connection and release resources. */
    fun close()

    /** Human-readable label for debug output (e.g. "TCP 192.168.0.10:35000"). */
    val label: String

    /** Default firmware label when the openRS_ probe times out. */
    val stockFirmwareLabel: String

    /** Transport kind for diagnostic events — never an address or device name (#220). */
    val kind: String get() = "adapter"

    /** This attempt's MTU request and answer; only a Bluetooth transport has one (#253). */
    val bleMtu: BleMtuTrace? get() = null

    /**
     * What this transport knows about why its read side ended (#374), or null: fixed text with at most a status's digits,
     * never an address, a device name or an exception's message. Only a Bluetooth transport has one.
     */
    val readEnd: String? get() = null

    /** This attempt's notification and line counts for the export's UI timing; only a Bluetooth transport has them (#421). */
    val bleDelivery: BleDeliveryCounts? get() = null
}

/**
 * A transport that is already open (#324: the adapter network's probe opened it and the adapter answered): its first
 * attempt uses it as it is, so the adapter sees one connection. Everything else goes to [inner].
 */
class AlreadyOpenTransport(private val inner: SlcanTransport) : SlcanTransport by inner {
    override suspend fun open() {}
}
