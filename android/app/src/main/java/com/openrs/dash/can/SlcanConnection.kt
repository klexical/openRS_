package com.openrs.dash.can

import com.openrs.dash.OpenRSDashApp
import com.openrs.dash.data.DtcModuleSpec
import com.openrs.dash.data.DtcRawScan
import com.openrs.dash.data.DtcStage
import com.openrs.dash.data.DtcSendFailure
import com.openrs.dash.data.DtcReply
import com.openrs.dash.data.ModuleScanStatus
import com.openrs.dash.data.VehicleState
import com.openrs.dash.diagnostics.DiagnosticLogger
import com.openrs.dash.diagnostics.FreezeFrameParser
import com.openrs.dash.diagnostics.LogText
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.ByteArrayOutputStream

/**
 * Transport-agnostic SLCAN connection.
 *
 * Manages the full connection lifecycle: retry loop, SLCAN init, firmware probe,
 * OBD pollers (BCM/PCM/AWD/PSCM/FENG/RSProt), and the main frame dispatch loop.
 * DTC scanning, clearing, and raw DID queries are also handled here.
 *
 * The underlying transport ([SlcanTransport]) is created via [transportFactory] on
 * each connection attempt, allowing transparent switching between TCP, WebSocket,
 * and (future) BLE GATT.
 */
class SlcanConnection(
    private val transportFactory: () -> SlcanTransport,
    private val maxRetries: Int = 3,
    private val reconnectDelayMs: Long = 5_000L,
    /** Live engine RPM — selects fast vs slow PCM polling (rc.5). */
    private val rpmProvider: () -> Double = { 0.0 },
    /**
     * True while the link must not be given up after [maxRetries] failures — an active drive recording. A recording
     * that lost its link is not an idle session: it keeps retrying (backoff capped at 30 s) until the link returns or the
     * connection is stopped. Polled every second during that backoff: once the recording ends, the ordinary bounded
     * policy applies again — its budget is already spent, so the job ends then rather than after another wait and
     * attempt. A connected link is never dropped because recording stopped.
     */
    private val keepRetrying: () -> Boolean = { false },
    /** True while a drive is recording, not paused: MAP 0xF40B joins the PCM fast group (#271). Read for every batch. */
    private val mapPoll: () -> Boolean = { false },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    /** Request capture (#209 Step B): the switch this connection reads, and turns off at every link up and down. */
    private val capture: RequestCapture = RequestCapture.shared,
    private val debugSink: (String) -> Unit = { OpenRSDashApp.instance.pushDebugLine(it) },
    /** Wall clock for NRC attribution / re-probe timing — tests pass the virtual clock. */
    private val clock: () -> Long = System::currentTimeMillis,
    /**
     * Ms that keep counting while the phone sleeps, for measuring gaps (#356): a wall-clock correction must not make or
     * hide one, and with the screen off the phone may sleep (System.nanoTime stops then; elapsedRealtime does not).
     */
    private val monotonicClock: () -> Long = { android.os.SystemClock.elapsedRealtime() },
    /** Where a gap is written: type, text and the wall time of its start (#356); tests capture it. */
    private val gapLog: (type: String, message: String, wallMs: Long) -> Unit = DiagnosticLogger::eventAt,
    /**
     * #316: an established connection dropped and the normal reconnect attempts have failed. Called once per dropped
     * connection, with the moment the drop was found ([clock]); never for attempts with no connection before them.
     */
    private val onLinkLost: (dropAtMs: Long) -> Unit = {},
    /**
     * #316 (b), owner "Yes, carry it": a drop handed over from the connection this one replaces (a manual reconnect during
     * that connection's attempts). Held from construction exactly as this connection's own drop would be: reported with
     * this moment once this job's attempts fail, cleared by a connect, takeable once by a closure or the next reconnect.
     */
    heldDropAtMs: Long? = null,
    /** Where firmware capability is published (#220) — the app's flags by default; tests capture it. */
    private val firmwareSink: (FirmwareStatus) -> Unit = { st ->
        OpenRSDashApp.instanceOrNull?.let { app ->
            app.isOpenRsFirmware.value = st.openRs
            app.firmwareProbing.value = st.probing
            app.firmwareVersionLabel.value = st.label
        }
    },
) {
    /**
     * What the `OPENRS?` probe has established (#220): [probing] during initial discovery, [openRs] once an
     * `OPENRS:<version>` reply arrived (at any time — a late reply still counts). No recognized reply is a
     * capability statement about this connection, not proof the firmware is stock.
     */
    data class FirmwareStatus(val openRs: Boolean, val probing: Boolean, val label: String)
    private fun addDebugLine(line: String) = debugSink(line)

    /** Set by [abort]: the connection is being stopped, so a read it ends writes no LINK_END line (#374). */
    @Volatile private var aborted = false

    /** The transport of the attempt in progress (opening, handshaking or connected) — closed by [abort]. */
    @Volatile private var attemptTransport: SlcanTransport? = null

    /**
     * Close the current attempt's transport from another thread so a blocking connect / read returns at once instead of
     * after its timeout. The caller cancels the collecting coroutine; this only makes that prompt.
     */
    fun abort() {
        aborted = true                  // the read this close ends is a stop, not a drop: no LINK_END (#374)
        lifetime?.end()
        try { attemptTransport?.close() } catch (_: Exception) { }
    }

    private val _state = MutableStateFlow<AdapterState>(AdapterState.Disconnected)
    val state: StateFlow<AdapterState> = _state.asStateFlow()

    private var frameCount  = 0
    private var lastFpsTime = System.currentTimeMillis()
    private var _fps        = 0.0
    val fps: Double get() = _fps

    @Volatile var firmwareVersion: String = ""
        private set

    /** Active transport reference — used by BleFirmwareApi to send AT+FRS commands. */
    val transport: SlcanTransport? get() = _transport

    // A reconnect keeps this SlcanConnection, but must earn its own permission to send controls.
    @Volatile internal var frameAttempt = 0
        private set
    @Volatile private var lifetime: TransportAttempt? = null
    @Volatile private var verifiedTransport: SlcanTransport? = null
    internal val commandTransport: SlcanTransport?
        get() = verifiedTransport?.takeIf { !aborted && it === _transport && lifetime?.ended != true }

    // ── Firmware command response channel (AT+FRS over BLE/TCP/WS) ────────────
    // Lines starting with "+FRS:" are routed here instead of to the SLCAN parser.
    // BleFirmwareApi reads from this channel with a timeout.
    internal data class FirmwareReply(
        val text: String, val receivedNanos: Long, val transport: SlcanTransport, val attempt: Int,
        val elapsedNanos: Long,
    )
    internal val commandResponseChannel = Channel<FirmwareReply>(16)

    // ── DTC scan infrastructure ───────────────────────────────────────────────
    @Volatile private var _transport: SlcanTransport? = null
    private val _dtcChannel    = Channel<ReceivedFrame>(128)
    private val _dtcMutex      = Mutex()
    @Volatile private var _dtcWatchIds: Set<Int> = emptySet()
    @Volatile private var _dtcScanActive: Boolean = false

    /**
     * Pollers wait here while a DTC scan, clear or freeze-frame read runs (#693). A Mode 22 poll written to a module while
     * it sends a multi-frame 0x19 reply makes it answer the poll and drop the rest (the PCM did, in both scans of a
     * stationary Bluetooth session), so no poll goes out until the operation ends. A poll already past this check when the
     * operation begins goes out before the operation's own requests, and its single-frame answer comes first.
     */
    private suspend fun awaitDtcQuiet() { while (_dtcScanActive) delay(DTC_QUIET_STEP_MS) }
    /**
     * Service the active DTC operation expects replies to (0x19 read DTC, 0x14 clear), −1 = none. Polling waits
     * during the operation ([awaitDtcQuiet]), but a reply to a poll sent just before it can still arrive, so only replies to this service — and the consecutive frames of a multi-frame reply that
     * started as one — are diverted; a `62` poll reply or the scan's own `50 03` session reply goes to the normal path
     * instead of finishing the module (#215). The DID prober no longer uses this channel (#250, [ProbeQuery]).
     */
    @Volatile private var _dtcExpectSid: Int = -1
    private val _dtcMultiFrameIds = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()

    /** Frame loop: should this frame from a watched ID go to the DTC channel? */
    private fun divertToDtc(id: Int, d: ByteArray): Boolean {
        val sid = _dtcExpectSid
        if (sid < 0) return false
        if (d.isEmpty()) return false
        return when ((d[0].toInt() and 0xF0) shr 4) {
            0 -> { _dtcMultiFrameIds.remove(id); d.size >= 2 && isReplyTo(sid, d, 1) }
            1 -> (d.size >= 3 && isReplyTo(sid, d, 2)).also { if (it) _dtcMultiFrameIds.add(id) else _dtcMultiFrameIds.remove(id) }
            2 -> id in _dtcMultiFrameIds
            else -> false
        }
    }

    /** Positive reply (SID + 0x40) or a negative reply to [sid] starting at payload index [i]. */
    private fun isReplyTo(sid: Int, d: ByteArray, i: Int): Boolean {
        val b = d[i].toInt() and 0xFF
        return b == sid + 0x40 || (b == 0x7F && d.size > i + 1 && (d[i + 1].toInt() and 0xFF) == sid)
    }

    /** Start a DTC-channel operation expecting replies to [sid] (−1 = any) from [ids]. */
    private fun beginDtcOperation(ids: Set<Int>, sid: Int) {
        _dtcExpectSid = sid
        _dtcMultiFrameIds.clear()
        _dtcWatchIds = ids
        _dtcScanActive = true
    }

    private fun endDtcOperation() {
        _dtcScanActive = false
        _dtcWatchIds = emptySet()
        _dtcExpectSid = -1
        _dtcMultiFrameIds.clear()
    }

    /**
     * The DID prober's one in-flight query (#250). Only its own reply is taken from the frame loop: a positive matched by
     * response ID + `62` + DID, or a `7F 22` the module's ledger attributes to its DID. Every other frame — poll replies,
     * NRCs another request could own — takes the normal path (parser, ledger, NRC tracker).
     */
    private class ProbeQuery(val responseId: Int, val did: Int, val ledger: PcmRequestLedger) {
        /** A `7F 22 78` came while this PCM probe waited: its capture timeout line says so (#209). */
        @Volatile var pending = false
        var writtenAt = 0L
        var submittedNanos = 0L // set before publishing through volatile _probe
        val reply = CompletableDeferred<ByteArray>()
        /** A `7F 22` arrived while another request could own it (charged to nobody). */
        @Volatile var ambiguousNrc: Int? = null
    }
    @Volatile private var _probe: ProbeQuery? = null

    /**
     * Request capture (#209 Step B): held by the PCM poller and by a PCM DID probe from the write until the answer or
     * [RequestCapture.WAIT_MS], while the capture is on, so the two never have requests waiting at once. A probe takes it
     * inside [_dtcMutex]; the poller never takes [_dtcMutex], so the order is fixed.
     */
    private val captureGate = Mutex()
    /** The poller's request waiting under the capture: ended by its DID's positive reply or any final `7F 22` (not 78). */
    private class CaptureWait(val did: Int) {
        var submittedNanos = 0L
        val answered = kotlinx.coroutines.CompletableDeferred<Unit>()
        /** A `7F 22 78` came: the timeout line then says the answer was pending (the spec review's N3). */
        @Volatile var pending = false
    }
    @Volatile private var captureWait: CaptureWait? = null
    /** C1 (owner, 2026-11-14): after a timed-out PCM request, nothing goes to the PCM before this ([clock] ms); 0 = no pause. */
    @Volatile private var captureLateUntil = 0L
    /** The DID of the request that opened the pause, whose late answer it waits for. */
    @Volatile private var captureLateDid: Int? = null
    /** DIDs whose capture request timed out and whose answer has not come: a later positive for one is counted late. */
    private val captureTimedOut: MutableSet<Int> = java.util.Collections.synchronizedSet(mutableSetOf())
    /** The capture this connection's turns belong to ([RequestCapture.switchOns]) and the clock when its first turn came. */
    @Volatile private var captureSeen = -1
    /** The last PCM probe, read after it returns: whether a response pending came for it. */
    @Volatile private var lastPcmProbe: ProbeQuery? = null

    /**
     * Request capture's turn, inside [captureGate] before any write to the PCM: the late-answer pause after a timeout
     * (C1), then any PCM request still waiting from before the switch, up to [RequestCapture.WAIT_MS] after its write.
     */
    private suspend fun awaitCaptureTurn() {
        val rest = captureLateUntil - clock()
        if (rest > 0) delay(rest)
        // The first turn of a capture marks its start: only requests sent before it are waited for (the capture's own
        // requests can stay outstanding after an unattributable rejection, and are not waited for again)
        val turn = capture.switchOns
        if (captureSeen == turn) return
        // The gate also covers a poll already queued at switch-on. Its submission can share
        // this millisecond, so take the ledger snapshot instead of comparing wall timestamps.
        _ledgerFor?.invoke(ObdConstants.PCM_RESPONSE_ID)?.outstandingRequests()?.forEach { r ->
            val left = r.sentAtMs + RequestCapture.WAIT_MS - clock()
            if (left > 0) withTimeoutOrNull(left.coerceAtMost(RequestCapture.WAIT_MS)) { r.reply.await() }
        }
        captureSeen = turn
    }

    /** A capture request for [did], written at [writtenAt], got no answer in time: the late-answer pause starts (C1). */
    private fun captureTimedOut(did: Int, writtenAt: Long) {
        captureLateUntil = writtenAt + RequestCapture.LATE_WINDOW_MS
        captureLateDid = did
        captureTimedOut += did
    }

    /**
     * A DTC scan, clear or freeze-frame read (C2, owner 2026-11-14): under [_dtcMutex] as always; while the capture is on
     * it also holds [captureGate] for the whole operation, after its turn, so the PCM poller pauses for its length.
     */
    private suspend inline fun <T> dtcOperation(block: () -> T): T = _dtcMutex.withLock {
        if (capture.on.value) captureGate.withLock { awaitCaptureTurn(); block() } else block()
    }
    /** This connection's Mode 22 request ledger for a response ID (the PCM's is the poller's own), null when offline. */
    @Volatile private var _ledgerFor: ((Int) -> PcmRequestLedger)? = null
    private val possiblyDeliveredNoted = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * A frame write outside the tracked requests (flow control, a DTC clear): its `# TX` line too, with
     * what the write established (#209). Through [SlcanTransport.write], never `writeLine`: on Bluetooth `writeLine` returns
     * normally for a possibly delivered write and drops that outcome.
     */
    private suspend fun writeLogged(transport: SlcanTransport, frame: String) {
        val at = DiagnosticLogger.txStamp()
        val outcome = try { transport.write(frame) } catch (e: Exception) { DiagnosticLogger.logTxLine(frame, at, failureKind(e)); throw e }
        DiagnosticLogger.logTxLine(frame, at, outcomeKind(outcome))
    }

    /** What a write that returned established, in the link-integrity counters' words (#248, #209). */
    private fun outcomeKind(outcome: WriteOutcome): String =
        if (outcome == WriteOutcome.POSSIBLY_DELIVERED) DiagnosticLogger.WRITE_POSSIBLY_DELIVERED else DiagnosticLogger.WRITE_SENT

    /** What a write that threw established, in the link-integrity counters' words (#253); a cancelled write may have gone out. */
    private fun failureKind(e: Exception): String = when {
        e is CancellationException -> DiagnosticLogger.WRITE_UNCERTAIN
        WriteFailure.isNotSent(e) -> DiagnosticLogger.WRITE_NOT_SENT
        WriteFailure.isUncertain(e) -> DiagnosticLogger.WRITE_UNCERTAIN
        else -> DiagnosticLogger.WRITE_OTHER_FAILURE
    }

    /**
     * A tracked request write that threw: counted by what it established (#253 diagnostics), and its `# TX` line written with
     * [atMs], the time taken before the write (#209).
     */
    private fun noteWriteFailure(frame: String, atMs: Long, e: Exception) {
        DiagnosticLogger.logTxLine(frame, atMs, failureKind(e))
        if (e is CancellationException) return
        DiagnosticLogger.countWrite(failureKind(e))
    }

    /**
     * A tracked request write that returned: counted, its `# TX` line written with [atMs] (taken before the write, #209), and
     * one bounded line per connection the first time a write comes back possibly delivered (#248).
     */
    private fun noteWrite(frame: String, atMs: Long, outcome: WriteOutcome) {
        val kind = outcomeKind(outcome)
        DiagnosticLogger.logTxLine(frame, atMs, kind)
        DiagnosticLogger.countWrite(kind)
        if (outcome == WriteOutcome.POSSIBLY_DELIVERED && possiblyDeliveredNoted.compareAndSet(false, true)) {
            DiagnosticLogger.event("BLE_WRITE", "Adapter answered a write with GATT 13 (longer than its declared maximum); " +
                "treated as possibly delivered — the request stays outstanding until its reply and is never resent")
        }
    }

    /**
     * Send one Mode 22 read ([frame], `tIII8 03 22 DH DL …`) for the DID prober and wait up to [timeoutMs] for ITS reply
     * from [responseId] (#250). The request is registered in that module's ledger like a poll (e1 decision B, #216): a
     * probe DID that never answers lapses like any unanswered request, so NRC suppression stays off until the next
     * connection — it can lose suppression, never charge an NRC to the wrong DID. Never retransmitted. Throws on a write
     * failure ([WriteFailure]: withdrawn only when certainly not sent) or [com.openrs.dash.diagnostics.QUERY_NOT_CONNECTED].
     */
    suspend fun sendRawQuery(
        responseId: Int,
        frame: String,
        timeoutMs: Long = 1_500L
    ): RawReply? {
        val transport = _transport ?: throw java.io.IOException(com.openrs.dash.diagnostics.QUERY_NOT_CONNECTED)
        return _dtcMutex.withLock { queryOnLink(transport, responseId, frame, timeoutMs) }
    }

    private suspend fun queryOnLink(transport: SlcanTransport, responseId: Int, frame: String, timeoutMs: Long): RawReply? {
        if (responseId != ObdConstants.PCM_RESPONSE_ID) return probeOnce(transport, responseId, frame, timeoutMs)
        // Choose the policy after acquiring the gate. Capture can switch on behind a poll.
        // Ordinary probes release after sending, captured ones after the reply or timeout (#209).
        captureGate.lock()
        var held = true
        fun release() {
            if (held) {
                held = false
                captureGate.unlock()
            }
        }
        try {
            if (!capture.on.value) return probeOnce(transport, responseId, frame, timeoutMs, ::release)
            awaitCaptureTurn()
            val waitMs = maxOf(timeoutMs, RequestCapture.WAIT_MS)
            return probeOnce(transport, responseId, frame, waitMs).also {
                if (it == null && _transport != null) {
                    DiagnosticLogger.logCaptureTimeout(frame, DiagnosticLogger.txStamp(), waitMs, lastPcmProbe?.pending == true)
                    lastPcmProbe?.let { captureTimedOut(it.did, it.writtenAt) }
                }
            }
        } finally {
            release()
        }
    }

    private suspend fun probeOnce(
        transport: SlcanTransport, responseId: Int, frame: String, timeoutMs: Long, afterWrite: () -> Unit = {},
    ): RawReply? {
        if (transport !== _transport) throw java.io.IOException(com.openrs.dash.diagnostics.QUERY_NOT_CONNECTED)
        val ledgerFor = _ledgerFor ?: throw java.io.IOException(com.openrs.dash.diagnostics.QUERY_NOT_CONNECTED)
        val did = Mode22.request(frame)?.second ?: throw WriteFailure.notSent("not a Mode 22 read request")
        val ledger = ledgerFor(responseId)
        val probe = ProbeQuery(responseId, did, ledger)
        if (responseId == ObdConstants.PCM_RESPONSE_ID) lastPcmProbe = probe
        var req: PcmRequestLedger.Request? = null
        try {
            var at = DiagnosticLogger.txStamp()
            try {
                val outcome = transport.writeDiagnostic(frame) {
                    if (transport !== _transport || ledgerFor !== _ledgerFor) throw WriteFailure.notSent("Adapter changed")
                    at = DiagnosticLogger.txStamp()
                    probe.writtenAt = clock()
                    val submitted = ledger.sent(did, probe.writtenAt)
                    req = submitted
                    probe.submittedNanos = submitted.submittedNanos
                    _probe = probe
                }
                afterWrite()
                noteWrite(frame, at, outcome)
            } catch (e: Exception) {
                noteWriteFailure(frame, at, e)
                // Withdrawn only when certainly not sent — an uncertain or cancelled write may have reached CAN (#248)
                if (e !is CancellationException && !WriteFailure.isUncertain(e)) req?.let(ledger::withdraw)
                throw e
            }
            return withTimeoutOrNull(timeoutMs) { probe.reply.await() }?.let { RawReply.Frame(it) }
                ?: probe.ambiguousNrc?.let { RawReply.AmbiguousNrc(it) }
        } finally {
            if (_probe === probe) _probe = null
        }
    }

    // ── Connection ────────────────────────────────────────────────────────────

    /**
     * #316: the moment an established connection dropped whose loss is not reported yet (the reconnect attempts are
     * still under way), handed over once: the service's closure reports that one loss with this time instead of its
     * own, and a manual reconnect hands it to the new connection (`heldDropAtMs`). Null when there is none.
     */
    fun takeUnreportedDrop(): Long? = synchronized(dropLock) { unreportedDropAtMs.also { unreportedDropAtMs = null } }

    private val dropLock = Any()
    /**
     * Guarded by [dropLock]: set when an established connection ends (or handed in at construction), cleared by a new
     * connection or a hand-over.
     */
    private var unreportedDropAtMs: Long? = heldDropAtMs

    fun connectHybrid(
        onObdUpdate: (VehicleState) -> Unit,
        getCurrentState: () -> VehicleState,
        onHandshake: (TransportAttempt) -> Unit = {},
    ): Flow<ReceivedFrame> = channelFlow<ReceivedFrame> {

        var failedAttempts = 0
        var consecutiveDrops = 0
        // Once this job has been connected, every later attempt (and its backoff) is a reconnect.
        var everConnected = false

        while (currentCoroutineContext().isActive) {
            var connectionSucceeded = false
            var captureToken: Any? = null                          // this attempt's link, for request capture (#209)
            var connectedAtMs = 0L
            _state.value = if (everConnected) AdapterState.Reconnecting else AdapterState.Connecting
            val transport = try {
                transportFactory()
            } catch (e: Exception) {
                if (e is CancellationException) { _state.value = AdapterState.Disconnected; throw e }
                // A transport that can't be built (#234 — Bluetooth selected with no device saved) is a failed attempt
                // like a refused connect: counted, reported, retried on the usual backoff. It used to escape the flow
                // and crash the app at every launch.
                UnbuiltTransport(LogText.sanitizeReason(e))
            }
            val physical = transport.lifetime ?: TransportAttempt()
            lifetime = physical
            attemptTransport = transport
            // The export's MTU context is this attempt's from here on; the previous attempt's is gone (#253). Its delivery
            // counts add to the session's (#421)
            DiagnosticLogger.connectionAttempt(transport.bleMtu, transport.bleDelivery)
            try {
                addDebugLine("--- ${transport.label} ---")
                addDebugLine("Connecting to ${transport.label}")

                val attemptStartMs = clock()
                transport.open()

                transport.writeLine(ObdConstants.SLCAN_INIT)
                addDebugLine("SLCAN init sent (C / S6 / O)")

                // Probe 1's outcome is logged at once (#220) — also when the write or the handshake then fails the
                // attempt. A failed write still fails the attempt, as before.
                val probeTotal = PROBE_TIMES_MS.size + 1
                val kind = transport.kind
                try {
                    transport.writeLine("OPENRS?\r")
                } catch (e: Exception) {
                    if (e !is CancellationException) DiagnosticLogger.event("FIRMWARE",
                        "Probe 1 of $probeTotal write FAILED ($kind, +${clock() - attemptStartMs} ms): ${LogText.sanitizeReason(e)}")
                    throw e
                }
                DiagnosticLogger.event("FIRMWARE", "Probe 1 of $probeTotal written ($kind, +${clock() - attemptStartMs} ms)")
                addDebugLine("Probing firmware...")
                var probeNoise = 0          // non-frame, non-empty lines seen before a verdict: counted, never logged (#220)

                // ── SLCAN handshake: wait for first valid response ────────
                // Non-SLCAN BLE devices (e.g. LED controllers sharing the
                // 0xFFE0 service UUID) will never send a valid frame.
                val HANDSHAKE_TIMEOUT_MS = 3_000L
                val handshakeDeadline = System.currentTimeMillis() + HANDSHAKE_TIMEOUT_MS
                var handshakeOk = false
                var firstLine: String? = null
                var firstReceipt: ReceivedLine? = null
                while (System.currentTimeMillis() < handshakeDeadline) {
                    val remaining = handshakeDeadline - System.currentTimeMillis()
                    if (remaining <= 0) break
                    val receipt = withTimeoutOrNull(remaining) {
                        try { transport.readReceivedLine() } catch (_: Exception) { null }
                    } ?: break
                    val line = receipt.text.removePrefix("\n") // an earlier CR LF must not consume the first CAN frame
                    // Accept firmware probe response OR any SLCAN data frame, plain or timestamped (#251: the framing
                    // mode is decided by the frame loop)
                    if (isFirmwareReply(line) || SlcanParser.shape(line) != null) {
                        handshakeOk = true
                        firstLine = line
                        firstReceipt = receipt
                        break
                    }
                    // A refused frame line counts here as in the frame loop; the handshake never logs a line (#253)
                    if (line.startsWith("t") || line.startsWith("T")) DiagnosticLogger.countRefusedFrameLine(otherShape = false)
                    // Some adapters echo back init commands — keep waiting
                    if (line.isNotEmpty()) probeNoise++
                }
                if (!handshakeOk) {
                    addDebugLine("No SLCAN response — device may not be a WiCAN adapter")
                    // Also reached when the read ended early (transport closed) — the limit is stated, not the time waited
                    DiagnosticLogger.event("FIRMWARE", "No probe verdict — the SLCAN handshake ended without a frame or reply " +
                        "(${HANDSHAKE_TIMEOUT_MS / 1000} s limit; $kind, +${clock() - attemptStartMs} ms); this attempt ends")
                    throw RuntimeException(
                        "Device did not respond to SLCAN init — may not be a CAN adapter"
                    )
                }
                addDebugLine("SLCAN handshake OK")

                if (physical.ended || aborted) throw java.io.IOException("Connection ended during handshake")
                frameAttempt++
                // The phase and frame collectors run independently. Retire old readings before
                // either sees this attempt, including its already received handshake frame.
                onHandshake(physical)
                _state.value = AdapterState.Connected
                _transport = transport
                captureToken = capture.linkUp()                        // every connection starts with request capture off (#209)
                captureLateUntil = 0L; captureLateDid = null; captureTimedOut.clear()
                connectionSucceeded = true
                everConnected = true
                connectedAtMs = System.currentTimeMillis()
                failedAttempts = 0
                synchronized(dropLock) { unreportedDropAtMs = null }   // the connection is back: no loss to report (#316)
                firmwareVersion = transport.stockFirmwareLabel
                var bcmReadings: Long? = null
                val engine = EngineAtIngress()
                val bcmIsoTp = IsoTpBuffer { DiagnosticLogger.countIsoTpRefused() }
                val nrcTracker = NrcTracker()
                val nrcLog = UnattributedNrcLog()
                // Requests waiting for a reply, oldest first: a 7F 22 NRC belongs to the oldest one (#216)
                val pcmRequests = PcmRequestLedger()
                val framing = SlcanFraming()                     // #251: plain unless the first frames are timestamped
                var framingNoted = false
                val gaps = ReceptionStall()                     // #356: gaps on this connection, named in the session log
                // Each gap is logged at its start: the wall time now, less the time counted since the gap began
                fun logGaps(reports: List<ReceptionStall.Report>) = reports.forEach { r ->
                    gapLog(r.type, r.message, clock() - (monotonicClock() - r.startMs))
                }
                // Other modules' Mode 22 requests (pollers + prober) by response ID: decides who may own a 7F 22 (#250)
                val moduleLedgers = java.util.concurrent.ConcurrentHashMap<Int, PcmRequestLedger>()
                fun ledgerFor(responseId: Int): PcmRequestLedger =
                    if (responseId == ObdConstants.PCM_RESPONSE_ID) pcmRequests
                    else moduleLedgers.getOrPut(responseId) { PcmRequestLedger() }
                _ledgerFor = ::ledgerFor
                possiblyDeliveredNoted.set(false)
                /** Writes [q]; a Mode 22 read ([target]) is registered first and returned, null if withdrawn or not a read. */
                suspend fun rawPollWrite(q: String, target: Pair<Int, Int>?): PcmRequestLedger.Request? {
                    val ledger = target?.let { ledgerFor(it.first + 8) }
                    var req: PcmRequestLedger.Request? = null
                    var at = DiagnosticLogger.txStamp()
                    try {
                        val outcome = transport.writeDiagnostic(q) {
                            at = DiagnosticLogger.txStamp()
                            if (target != null) req = ledger!!.sent(target.second, clock())
                        }
                        noteWrite(q, at, outcome)
                    } catch (e: Exception) {
                        noteWriteFailure(q, at, e)
                        if (WriteFailure.isUncertain(e) && target != null) {
                            // A failure before the final chunk still leaves the earlier bytes uncertain.
                            if (req == null) ledger!!.sent(target.second, clock())
                            DiagnosticLogger.countDidSent(target.first + 8, target.second)
                        } else req?.let { ledger!!.withdraw(it) }
                        throw e
                    }
                    target?.let { DiagnosticLogger.countDidSent(it.first + 8, it.second) }                     // inventory (#253)
                    return req
                }
                /**
                 * One turn per module between the two pollers (#633): the BCM poller and the extended-session poller both
                 * read the AWD module (0x703). A read waits, at most [PcmRequestLedger.REPLY_WINDOW_MS], for the other
                 * poller's previous read to that module to get its final reply, so normally one is outstanding and its
                 * NRC attributable. Two outstanding reads for different DIDs made every NRC ambiguous: neither was
                 * resolved, both lapsed, and the module's ledger attributed nothing for the rest of the connection. A
                 * poller never waits on its own read: its query gap already paces it, and its cycle stays as it was.
                 */
                class ModuleTurn { val lock = Mutex(); var last: PcmRequestLedger.Request? = null; var lastBy = "" }
                val moduleTurns = java.util.concurrent.ConcurrentHashMap<Int, ModuleTurn>()
                val BY_BCM = "bcm"; val BY_EXT = "ext"
                /**
                 * A non-PCM poll write: a Mode 22 read is registered in its module's ledger (response ID = request ID + 8
                 * for every polled module) and withdrawn only when certainly not sent (#248); other lines pass through.
                 */
                suspend fun pollWrite(q: String, by: String) {
                    awaitDtcQuiet()
                    val target = Mode22.request(q)
                    if (target == null) { rawPollWrite(q, null); return }
                    val turn = moduleTurns.getOrPut(target.first + 8) { ModuleTurn() }
                    turn.lock.withLock {
                        val prev = turn.last?.takeIf { turn.lastBy != by }
                        if (prev != null) withTimeoutOrNull(PcmRequestLedger.REPLY_WINDOW_MS) { prev.reply.await() }
                        awaitDtcQuiet()  // a DTC operation may have begun while this poll waited its turn (#693)
                        turn.last = null
                        turn.last = rawPollWrite(q, target)
                        turn.lastBy = by
                    }
                }
                /** Keeps a non-PCM module's ledger in step with its replies; true = the frame is the prober's NRC (taken). */
                fun moduleReply(ledger: PcmRequestLedger, id: Int, d: ByteArray, atRelMs: Long, nanos: Long): Boolean {
                    Mode22.positiveDid(d)?.let { ledger.positive(it, nanos); return false }
                    val code = Mode22.negativeCode(d) ?: return false
                    if (code == NrcTracker.NRC_RESPONSE_PENDING) { ledger.pending(clock(), nanos); return false }
                    val owner = ledger.negative(clock(), nanos)
                    val probing = _probe?.takeIf { it.responseId == id && nanos - it.submittedNanos > 0L }
                    if (owner != null && owner != probing?.did) DiagnosticLogger.countDidNrc(id, owner)          // inventory (#253)
                    probing ?: return false
                    if (owner == probing.did) { DiagnosticLogger.logObdFrame(id, d, atRelMs); probing.reply.complete(d); return true }
                    if (owner == null) probing.ambiguousNrc = code
                    return false
                }

                // ── BCM OBD poller ────────────────────────────────────────
                // TPMS sensor-ID reads (#518): all four on the first cycle, then only a position still unmapped in the
                // state and only after the BCM answered since its last read, each at most TPMS_ID_MAX_SENDS times on this
                // connection (read-only Mode 22 to 0x726)
                val tpmsIdReads = TpmsIdReads()
                val obdJob = launch {
                    delay(ObdConstants.BCM_INITIAL_DELAY_MS)
                    while (isActive) {
                        tpmsIdReads.due(getCurrentState()).forEach { q ->
                            try { pollWrite(q, BY_BCM) } catch (_: Exception) { }
                            delay(ObdConstants.BCM_QUERY_GAP_MS)
                        }
                        ObdConstants.BCM_QUERIES.forEach { q ->
                            try { pollWrite(q, BY_BCM) } catch (_: Exception) { }
                            delay(ObdConstants.BCM_QUERY_GAP_MS)
                        }
                        ObdConstants.AWD_QUERIES.forEach { q ->
                            try { pollWrite(q, BY_BCM) } catch (_: Exception) { }
                            delay(ObdConstants.BCM_QUERY_GAP_MS)
                        }
                        delay(ObdConstants.BCM_POLL_INTERVAL_MS)
                    }
                }

                // ── PCM OBD poller ────────────────────────────────────────
                // Engine running: fast group (TIP/WGDC/KR) every cycle + one slow DID.
                // Engine off: full sweep + 30 s idle. See PcmPollSchedule.
                val pcmJob = launch {
                    delay(ObdConstants.PCM_INITIAL_DELAY_MS)
                    var slowIndex = 0
                    while (isActive) {
                        val running = rpmProvider() > ObdConstants.FAST_POLL_MIN_RPM
                        val batch = PcmPollSchedule.nextBatch(slowIndex, running, mapPoll())
                        slowIndex = batch.nextSlowIndex
                        var sentAny = false
                        batch.queries.forEach { q ->
                            val did = ObdConstants.extractDid(q)
                            // Request capture (#209 Step B): one PCM request at a time, every DID (suppression skips none
                            // while it is on; shouldPoll is not asked, so its re-probe state is left as it was)
                            val capturing = did != null && capture.on.value
                            if (did != null && !capturing && !nrcTracker.shouldPoll(did, clock())) return@forEach
                            // #271: the batch was built while recording; a STOP / PAUSE since then sends no MAP request
                            if (q == ObdConstants.PCM_QUERY_MAP && !mapPoll()) return@forEach
                            // Registered before the write so an instant reply finds it; withdrawn if the write
                            // certainly didn't reach the bus (#216) — a BLE write that failed after it was handed to the
                            // stack may have, so it keeps its request (it lapses) and is never resent (#248)
                            val start = clock()
                            suspend fun writeAndWait(capturing: Boolean) {
                                var req: PcmRequestLedger.Request? = null
                                // Before the write, so an instant answer finds it (#209 Step B)
                                val wait = if (capturing) CaptureWait(did!!) else null
                                var outcome: WriteOutcome? = null
                                var at = DiagnosticLogger.txStamp()
                                var writtenAt = clock()
                                try {
                                    outcome = transport.writeDiagnostic(q) {
                                        writtenAt = clock()
                                        at = DiagnosticLogger.txStamp()
                                        req = did?.let { pcmRequests.sent(it, writtenAt) }
                                        if (wait != null) {
                                            wait.submittedNanos = System.nanoTime()
                                            captureWait = wait
                                        }
                                    }
                                    noteWrite(q, at, outcome)
                                } catch (e: Exception) {
                                    noteWriteFailure(q, at, e)
                                    if (!WriteFailure.isUncertain(e)) {
                                        req?.let { pcmRequests.withdraw(it) }
                                        req = null
                                    } else if (req == null && did != null) {
                                        writtenAt = clock()
                                        req = pcmRequests.sent(did, writtenAt)
                                    }
                                }
                                if (did != null && req != null) DiagnosticLogger.countDidSent(ObdConstants.PCM_RESPONSE_ID, did)   // inventory (#253)
                                if (wait != null) {
                                    // Request capture: the next request only after an answer or the set time, after a possibly
                                    // delivered write too; a certainly-not-sent write waits for nothing. The end of a wait with
                                    // no answer is a CAPTURE-TIMEOUT line, so a later answer reads as late.
                                    try {
                                        if (req != null && withTimeoutOrNull(RequestCapture.WAIT_MS) { wait.answered.await() } == null) {
                                            DiagnosticLogger.logCaptureTimeout(q, DiagnosticLogger.txStamp(), RequestCapture.WAIT_MS, wait.pending)
                                            captureTimedOut(did!!, writtenAt)
                                        }
                                    } finally { if (captureWait === wait) captureWait = null }
                                // Wait (bounded) for the reply, so normally one request is in flight and its NRC attributable.
                                // Not after a possibly delivered write (GATT 13, every Pro poll over Bluetooth): its request is
                                // kept and its reply still resolves it, but the gap alone paces the next one, as in rc.7 — the
                                // wait cost every reply's Bluetooth latency and halved the fast group's rate (#333). Replies
                                // slower than the gap then overlap, and the ledger charges their NRCs to nobody.
                                } else if (req != null && outcome != WriteOutcome.POSSIBLY_DELIVERED) {
                                    withTimeoutOrNull(PcmRequestLedger.REPLY_WINDOW_MS) { req?.paced?.await() }
                                }
                            }
                            awaitDtcQuiet()
                            // Reserve the writer before waiting for GATT, keeping response ownership
                            // separate until submission. A capture switched on meanwhile waits its turn.
                            captureGate.withLock {
                                val active = did != null && capture.on.value
                                if (active) awaitCaptureTurn()
                                writeAndWait(active)
                            }
                            sentAny = true
                            delay((batch.gapMs - (clock() - start)).coerceAtLeast(0L))
                        }
                        // Every DID of the batch suppressed: still suspend, never spin
                        if (!sentAny) delay(batch.gapMs)
                        // Idle in 1 s steps so an engine start switches to fast polling promptly
                        var idled = 0L
                        while (idled < batch.idleAfterMs && isActive &&
                               rpmProvider() <= ObdConstants.FAST_POLL_MIN_RPM) {
                            delay(1_000L)
                            idled += 1_000L
                        }
                    }
                }

                // ── Probe-timeout counters (shared with frame loop below) ──
                val fengMisses   = java.util.concurrent.atomic.AtomicInteger(0)
                val rsprotMisses = java.util.concurrent.atomic.AtomicInteger(0)
                val PROBE_TIMEOUT_CYCLES = 3

                // ── Extended session poller ───────────────────────────────
                val extJob = launch {
                    delay(ObdConstants.EXT_INITIAL_DELAY_MS)
                    var odometerPolled = false
                    while (isActive) {
                        if (!odometerPolled) {
                            try { pollWrite(ObdConstants.EXT_SESSION_BCM, BY_EXT);   delay(ObdConstants.EXT_SESSION_GAP_MS)
                                  pollWrite(ObdConstants.BCM_QUERY_ODOMETER, BY_EXT); delay(ObdConstants.EXT_QUERY_GAP_MS)
                                  odometerPolled = true } catch (_: Exception) { }
                        }
                        try { pollWrite(ObdConstants.EXT_SESSION_AWD, BY_EXT);   delay(ObdConstants.EXT_SESSION_GAP_MS)
                              pollWrite(ObdConstants.AWD_QUERY_RDU_STATUS, BY_EXT); delay(ObdConstants.EXT_QUERY_GAP_MS) } catch (_: Exception) { }
                        try { pollWrite(ObdConstants.EXT_SESSION_PSCM, BY_EXT);  delay(ObdConstants.EXT_SESSION_GAP_MS)
                              pollWrite(ObdConstants.PSCM_QUERY_PDC, BY_EXT);    delay(ObdConstants.EXT_QUERY_GAP_MS) } catch (_: Exception) { }
                        if (fengMisses.get() < PROBE_TIMEOUT_CYCLES) {
                            try { pollWrite(ObdConstants.EXT_SESSION_FENG, BY_EXT);  delay(ObdConstants.EXT_SESSION_GAP_MS)
                                  pollWrite(ObdConstants.FENG_QUERY_STATUS, BY_EXT); delay(ObdConstants.EXT_QUERY_GAP_MS) } catch (_: Exception) { }
                            if (fengMisses.incrementAndGet() >= PROBE_TIMEOUT_CYCLES) {
                                onObdUpdate(getCurrentState().copy(fengTimedOut = true))
                            }
                        }
                        if (rsprotMisses.get() < PROBE_TIMEOUT_CYCLES) {
                            ObdConstants.RSPROT_PROBE_QUERIES.forEach { q ->
                                try { pollWrite(ObdConstants.EXT_SESSION_RSPROT, BY_EXT); delay(ObdConstants.EXT_SESSION_GAP_MS)
                                      pollWrite(q, BY_EXT);                               delay(ObdConstants.EXT_QUERY_GAP_MS) } catch (_: Exception) { }
                            }
                            if (rsprotMisses.incrementAndGet() >= PROBE_TIMEOUT_CYCLES) {
                                onObdUpdate(getCurrentState().copy(rsprotTimedOut = true))
                            }
                        }
                        delay(ObdConstants.EXT_POLL_INTERVAL_MS)
                    }
                }

                val seenIds   = mutableSetOf<Int>()
                var debugCount = 0
                var debugTimer = System.currentTimeMillis()

                // ── Firmware capability probe (#220) ──────────────────────
                // OPENRS? went out with the SLCAN init. The initial round has PROBE_TIMES_MS.size + 1 probes. The stock label shows
                // after the first window as before, but a reply at any time still upgrades the capability (a late
                // reply was ignored and nothing retried, so a slow adapter stayed VIEW ONLY for the session).
                val probeStartMs = clock()
                // Shared by the read loop and the probe schedule (own coroutine). Attempted ≠ written (#220): a probe whose
                // write threw is logged as failed and doesn't count as written.
                val probesSent = java.util.concurrent.atomic.AtomicInteger(1)
                val probesWritten = java.util.concurrent.atomic.AtomicInteger(1)
                val recoveryProbe = java.util.concurrent.atomic.AtomicInteger(0)
                val firmwareDetected = java.util.concurrent.atomic.AtomicBoolean(false)
                val stockShown = java.util.concurrent.atomic.AtomicBoolean(false)
                val verdictDone = java.util.concurrent.atomic.AtomicBoolean(false)
                val noise = java.util.concurrent.atomic.AtomicInteger(probeNoise)
                fun fromAttempt() = clock() - attemptStartMs
                fun publish(st: FirmwareStatus) {
                    firmwareVersion = st.label
                    DiagnosticLogger.isOpenRsFirmware = st.openRs
                    DiagnosticLogger.firmwareVersion = st.label
                    firmwareSink(st)
                }
                // Probe events (#220): transport kind (never its label — a Bluetooth label carries name + MAC), probe N
                // of 3, time since the attempt began, written / failed, recognized or not. No adapter text beyond the
                // sanitized version; non-frame lines are only counted. Probe 1 was logged when it was written.
                fun detected(line: String) = synchronized(firmwareDetected) {
                    if (!firmwareDetected.compareAndSet(false, true)) return@synchronized
                    val version = LogText.sanitize(line.removePrefix("OPENRS:").trim(), 40)   // adapter text, in every export (#263)
                    verifiedTransport = transport
                    publish(FirmwareStatus(openRs = true, probing = false, label = "openRS_ $version"))
                    val ms = clock() - probeStartMs
                    val round = recoveryProbe.get()
                    val last = if (round == 0) "probe ${probesSent.get()} of $probeTotal"
                        else "recovery probe $round of ${RECOVERY_TIMES_MS.size}"
                    addDebugLine("Firmware: openRS_ $version \u2713 (${ms} ms, $last)")
                    DiagnosticLogger.event("FIRMWARE", "Reply recognized: openRS_ $version after $last " +
                        "($kind, +${fromAttempt()} ms" +
                        "${if (verdictDone.get()) ", late reply after the verdict" else ""})")
                    if (FirmwareStartupRestore.mayRestoreModes("openRS_ $version")) {
                        DiagnosticLogger.event("FIRMWARE", "Older than USB v1.62 / PRO v1.3: may change the drive mode " +
                            "and ESC by itself at start-up (#628)")
                    }
                }
                publish(FirmwareStatus(openRs = false, probing = true, label = transport.stockFirmwareLabel))
                if (firstLine != null && isFirmwareReply(firstLine)) detected(firstLine)
                // The retry / give-up schedule runs on its own clock (#220): inside the read loop it only advanced when
                // a line arrived, so an adapter that went quiet after the handshake never got a retry or a verdict
                val probeJob = launch {
                    for (at in PROBE_TIMES_MS) {
                        delay((at - (clock() - probeStartMs)).coerceAtLeast(0L))
                        if (firmwareDetected.get()) return@launch
                        if (stockShown.compareAndSet(false, true)) {
                            addDebugLine("Firmware: no openRS_ reply in ${PROBE_TIMES_MS.first() / 1000} s — probing again")
                        }
                        val n = probesSent.incrementAndGet()
                        try {
                            transport.writeLine("OPENRS?\r")
                            probesWritten.incrementAndGet()
                            DiagnosticLogger.event("FIRMWARE", "Probe $n of $probeTotal written ($kind, +${fromAttempt()} ms)")
                        } catch (e: Exception) {
                            if (e is kotlinx.coroutines.CancellationException) throw e
                            DiagnosticLogger.event("FIRMWARE", "Probe $n of $probeTotal write FAILED ($kind, +${fromAttempt()} ms): " +
                                LogText.sanitizeReason(e))
                        }
                    }
                    delay((PROBE_GIVE_UP_MS - (clock() - probeStartMs)).coerceAtLeast(0L))
                    synchronized(firmwareDetected) {    // never after a detection that landed meanwhile
                        if (firmwareDetected.get()) return@launch
                        verdictDone.set(true)
                        publish(FirmwareStatus(openRs = false, probing = false, label = transport.stockFirmwareLabel))
                    }
                    val ignored = noise.get().let { if (it > 0) "; $it non-frame lines ignored" else "" }
                    DiagnosticLogger.event("FIRMWARE", "Not detected — no reply recognized to ${probesWritten.get()} written probes " +
                        "(${probesSent.get()} attempted) in ${PROBE_GIVE_UP_MS / 1000} s ($kind)$ignored — capability unknown " +
                        "(no reply is not proof of stock firmware); drive mode / ESC stay view-only; " +
                        "a later reply still enables them")

                    // #220: keep the gate closed and the UI steady after the initial verdict. Delay between
                    // slots so a stalled write or a wall-clock jump cannot trigger a burst of catch-up writes.
                    var previous = PROBE_GIVE_UP_MS
                    for ((index, at) in RECOVERY_TIMES_MS.withIndex()) {
                        delay(at - previous)
                        previous = at
                        if (aborted || firmwareDetected.get()) return@launch
                        val slot = index + 1
                        val name = "Recovery probe $slot of ${RECOVERY_TIMES_MS.size}"
                        if (_dtcScanActive || _probe != null || capture.on.value) {
                            DiagnosticLogger.event("FIRMWARE", "$name skipped during diagnostics ($kind, +${fromAttempt()} ms)")
                            continue
                        }
                        recoveryProbe.set(slot)
                        try {
                            transport.writeLine("OPENRS?\r")
                            DiagnosticLogger.event("FIRMWARE", "$name written ($kind, +${fromAttempt()} ms)")
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            DiagnosticLogger.event("FIRMWARE", "$name write FAILED ($kind, +${fromAttempt()} ms): " +
                                LogText.sanitizeReason(e))
                        }
                    }
                }

                // ── Main frame loop ───────────────────────────────────────
                var lastLineAt = monotonicClock()           // #374: the silence before a read ends is measured from here
                var readFailure: Exception? = null
                var readEnded = false
                // The frame that ended the handshake is the connection's first frame: it is applied and logged like any
                // other, with the time it was read (#767). Before: it was dropped, so no export held a connection's first frame
                var handedOver = firstReceipt?.takeIf { firstLine?.startsWith("OPENRS:") == false }
                try {
                    while (currentCoroutineContext().isActive) {
                        val first = handedOver
                        handedOver = null
                        val raw = first ?: try { transport.readReceivedLine() } catch (e: Exception) {
                            android.util.Log.d("SLCAN", "readLine failed", e); readFailure = e; null
                        }
                        if (raw == null) { physical.end(); readEnded = true; break }
                        // When this line was read, on the session clock: the frame's time in the raw log (#767). What
                        // follows (the buffer to the collector, the readings' update) makes "now" at the log call later
                        val receivedMs = raw.wallMs
                        val atRelMs = (receivedMs - DiagnosticLogger.sessionStartMs).coerceAtLeast(0L)
                        lastLineAt = monotonicClock()
                        val line = raw.text.removePrefix("\n")     // the firmware ends OPENRS: with CR LF: the LF leads the next line

                        if (isFirmwareReply(line)) {
                            detected(line)
                            continue
                        }
                        // Route firmware command responses to dedicated channel
                        if (line.startsWith("+FRS:")) {
                            // Nobody waiting and full: the newest is dropped; a command drains stale replies before it writes
                            val reply = FirmwareReply(line, raw.nanos, transport, frameAttempt, raw.elapsedNanos)
                            if (commandResponseChannel.trySend(reply).isFailure) DiagnosticLogger.countCommandReplyDropped()
                            continue
                        }

                        framing.observe(line)?.let { DiagnosticLogger.event("FRAMING", it) }
                        if (!framingNoted && framing.locked) { framingNoted = true; DiagnosticLogger.framingDecided(framing.timestamped) }
                        val frame = SlcanParser.parse(line, framing.timestamped)
                        if (frame == null) {
                            if (line.startsWith("t") || line.startsWith("T")) DiagnosticLogger.countRefusedFrameLine(framing.isOtherShape(line))
                            framing.refused(line)?.let { DiagnosticLogger.event("FRAMING", it) }
                            // Counted for the probe verdict only — adapter text is never logged (#220)
                            if (line.isNotEmpty() && !firmwareDetected.get() && !verdictDone.get()) noise.incrementAndGet()
                            continue
                        }

                        framing.accepted()
                        // Well-formed but shorter than its ID's decoder reads: a spliced line whose leftover length
                        // matched its DLC digit (#551). Refused and counted with the refused frame lines
                        if (CanDecoder.shorterThanDecoderNeeds(frame.first, frame.second.size)) {
                            DiagnosticLogger.countRefusedShortFrame()
                            DiagnosticLogger.logRefusedShortFrame(frame.first, frame.second, atRelMs)   // its bytes, as a comment line (#767)
                            continue
                        }
                        if (frame.first == CanDecoder.ID_ENGINE_RPM) {
                            engine.accept(frame.second, receivedMs, raw, getCurrentState())
                        }
                        gaps.onFrame(monotonicClock()).let { if (it.isNotEmpty()) logGaps(it) }

                        // The prober's own positive reply: response ID + 62 + DID (#250); anything else takes the normal path
                        val probing = _probe?.takeIf { raw.nanos - it.submittedNanos > 0L }
                        if (probing != null && frame.first == probing.responseId &&
                            Mode22.positiveDid(frame.second) == probing.did) {
                            probing.ledger.positive(probing.did, raw.nanos)
                            DiagnosticLogger.logObdFrame(frame.first, frame.second, atRelMs)
                            probing.reply.complete(frame.second)
                            continue
                        }

                        if (_dtcScanActive && frame.first in _dtcWatchIds && divertToDtc(frame.first, frame.second)) {
                            DiagnosticLogger.logObdFrame(frame.first, frame.second, atRelMs)   // the reply itself, once (#215)
                            // Full: a lost frame leaves the reply incomplete, so the module ends unread — counted, never OK
                            val received = ReceivedFrame(frame.first, frame.second, atRelMs, receivedMs, frameAttempt, raw.nanos, raw.elapsedNanos)
                            if (_dtcChannel.trySend(received).isFailure) DiagnosticLogger.countDtcFrameDropped()
                            continue
                        }

                        if (frame.first != ObdConstants.PCM_RESPONSE_ID) {
                            val ledger = moduleLedgers[frame.first]
                            if (ledger != null && moduleReply(ledger, frame.first, frame.second, atRelMs, raw.nanos)) continue
                        }

                        if (frame.first in SCAN_ONLY_IDS) {
                            DiagnosticLogger.logObdFrame(frame.first, frame.second, atRelMs)
                            continue
                        }
                        if (frame.first in ObdConstants.OBD_RESPONSE_IDS) {
                            DiagnosticLogger.logObdFrame(frame.first, frame.second, atRelMs)
                            // Inventory (#253): a positive answer (single or first frame) to a poll — the prober's own answers aren't counted
                            Mode22.positiveDid(frame.second)?.let { did ->
                                if (probing == null || probing.responseId != frame.first || probing.did != did)
                                    DiagnosticLogger.countDidPositive(frame.first, did)
                            }
                        }

                        // A queued line may predate Reset. Parse against the exact snapshot checked
                        // here so another reset before the posted merge also invalidates this reply.
                        fun snapshot() = getCurrentState().takeIf { it.acceptsReceipt(raw.nanos) }?.let {
                            it.copy(controlReceipts = it.controlReceipts.copy(obdNanos = raw.nanos, obdElapsedNanos = raw.elapsedNanos))
                        }
                        if (frame.first == ObdConstants.BCM_RESPONSE_ID) {
                            val current = snapshot() ?: continue
                            val readings = current.decodeSeq[VehicleState.READINGS_ID]
                            if (readings != bcmReadings) {
                                bcmIsoTp.abandon()
                                bcmReadings = readings
                            }
                            tpmsIdReads.bcmAnswered()               // the BCM is answering: re-reads may be spent (#518)
                            val (reassembled, isFF, isSF) = bcmIsoTp.feed(frame.second)
                            if (isFF) {
                                try { writeLogged(transport, ObdConstants.BCM_FLOW_CONTROL) } catch (_: Exception) {}
                            }
                            // A single frame goes to its parser even when the buffer refused it: the parser counts a truncated reply
                            if (isSF) ObdResponseParser.parseBcmResponseAt(frame.second, current, receivedMs, onObdUpdate)
                            else if (reassembled != null) ObdResponseParser.parseBcmReassembledAt(reassembled, current, receivedMs, onObdUpdate)
                            continue
                        }
                        if (frame.first == ObdConstants.AWD_RESPONSE_ID) {
                            ObdResponseParser.parseAwdResponseAt(frame.second, snapshot() ?: continue, receivedMs, onObdUpdate)
                            continue
                        }
                        if (frame.first == ObdConstants.PCM_RESPONSE_ID) {
                            val d = frame.second
                            // PCI first: a first / consecutive frame's bytes can read 7F 22 xx or 62 DH DL by chance (#253)
                            if (Mode22.wholeSingleFrame(d) && (d[1].toInt() and 0xFF) == 0x7F) {
                                val nrcCode = d[3].toInt() and 0xFF
                                // 0x78 = response pending: the real reply follows (no time bound assumed), still outstanding
                                if ((d[2].toInt() and 0xFF) == 0x22 && nrcCode == NrcTracker.NRC_RESPONSE_PENDING) {
                                    pcmRequests.pending(clock(), raw.nanos)
                                    captureWait?.takeIf { raw.nanos - it.submittedNanos > 0L }?.pending = true
                                    probing?.takeIf { it.responseId == ObdConstants.PCM_RESPONSE_ID }?.pending = true
                                } else if ((d[2].toInt() and 0xFF) == 0x22) {
                                    // A final rejection ends a capture's wait even when the ledger can't charge it (#209 Step B);
                                    // inside the late-answer pause, with nothing waiting, it is the timed-out request's (C1)
                                    val waitingNow = captureWait?.takeIf { raw.nanos - it.submittedNanos > 0L }
                                    if (waitingNow == null && clock() < captureLateUntil) {
                                        captureLateDid?.let { captureTimedOut.remove(it) }
                                        DiagnosticLogger.countCaptureLate(inWindow = true)
                                    }
                                    waitingNow?.answered?.complete(Unit)
                                    val waiting = pcmRequests.waiting(clock(), raw.nanos)
                                    val unresolved = pcmRequests.unresolved(clock(), raw.nanos)
                                    val did = pcmRequests.negative(clock(), raw.nanos)
                                    val pcmProbe = probing?.takeIf { it.responseId == ObdConstants.PCM_RESPONSE_ID }
                                    if (pcmProbe != null && did == null) pcmProbe.ambiguousNrc = nrcCode
                                    if (pcmProbe != null && did == pcmProbe.did) pcmProbe.reply.complete(d)
                                    if (did == null) {
                                        // Same policy; the LINE is rate-limited per (NRC, reason) and totals kept (#216)
                                        DiagnosticLogger.countUnattributedNrc()
                                        val (reason, why) = when {
                                            unresolved -> "unresolved" to ("an earlier request is still unanswered (owner unknown), may own it: " +
                                                UnattributedNrcLog.compact(waiting).ifEmpty { "evicted request" })
                                            waiting.isEmpty() -> "none outstanding" to "no PCM request outstanding"
                                            else -> "ambiguous" to ("ambiguous, waiting: " + UnattributedNrcLog.compact(waiting))
                                        }
                                        nrcLog.record(nrcCode, reason,
                                            "NRC 0x%02X (%s) — %s; not counted".format(nrcCode, nrcLabel(nrcCode), why), clock())
                                            ?.let { DiagnosticLogger.event("NRC_UNATTRIBUTED", it) }
                                    } else {
                                        DiagnosticLogger.countAttributedNrc()
                                        if (pcmProbe == null || did != pcmProbe.did) DiagnosticLogger.countDidNrc(ObdConstants.PCM_RESPONSE_ID, did)
                                        // No rejection counts toward suppression while request capture is on (#209: the
                                        // owner's "suppression off in the mode"); it resumes from where it was afterwards
                                        if (!capture.on.value && (pcmProbe == null || did != pcmProbe.did || did in PCM_POLLED_DIDS) &&
                                            nrcTracker.recordNrc(did, nrcCode, clock())) {
                                            DiagnosticLogger.event("NRC_SUPPRESS",
                                                "DID 0x%04X suppressed: NRC 0x%02X (%s), the only request waiting; re-probed after %d s".format(
                                                    did, nrcCode, nrcLabel(nrcCode), NrcTracker.REPROBE_MS / 1000))
                                            DiagnosticLogger.snapshotNrc(nrcTracker)
                                        }
                                    }
                                }
                                continue
                            }
                            // A single frame or the first frame of a multi-frame reply: either way the DID answered (no flow control is sent)
                            Mode22.positiveDid(d)?.let { did ->
                                val waitingNow = captureWait?.takeIf { raw.nanos - it.submittedNanos > 0L }
                                if (waitingNow != null && waitingNow.did == did) { waitingNow.answered.complete(Unit); captureTimedOut.remove(did) }
                                // A timed-out request's answer, late: inside the pause or after it (C1); never another DID's wait
                                else if (captureTimedOut.remove(did)) DiagnosticLogger.countCaptureLate(inWindow = clock() < captureLateUntil)
                                pcmRequests.positive(did, raw.nanos)
                                if (nrcTracker.recordPositive(did)) {
                                    DiagnosticLogger.event("NRC_RECOVER", "DID 0x%04X answered — no longer suppressed".format(did))
                                    DiagnosticLogger.snapshotNrc(nrcTracker)
                                }
                            }
                            val current = snapshot() ?: continue
                            // 0x0304 qualifies the charging target. 0x033E pairs TIP with RPM and baro.
                            val did = Mode22.positiveDid(d)
                            val context = if (did == 0x0304 || did == 0x033E) engine.snapshot(current) else current
                            val running = if (did == 0x0304) {
                                context.rpmAgeMs(receivedMs, raw.elapsedNanos)?.let {
                                    it in 0L..com.openrs.dash.data.BoostRule.LINK_FRESH_MS
                                } == true && context.rpm > ObdConstants.FAST_POLL_MIN_RPM
                            } else null
                            ObdResponseParser.parsePcmResponseAt(d, context, receivedMs, running, onObdUpdate)
                            continue
                        }
                        if (frame.first == ObdConstants.PSCM_RESPONSE_ID) {
                            ObdResponseParser.parsePscmResponse(frame.second, snapshot() ?: continue, onObdUpdate)
                            continue
                        }
                        if (frame.first == ObdConstants.HVAC_RESPONSE_ID) {
                            ObdResponseParser.parseHvacResponse(frame.second, snapshot() ?: continue, onObdUpdate)
                            continue
                        }
                        if (frame.first == ObdConstants.IPC_RESPONSE_ID) {
                            ObdResponseParser.parseIpcResponse(frame.second, snapshot() ?: continue, onObdUpdate)
                            continue
                        }
                        if (frame.first == ObdConstants.FENG_RESPONSE_ID) {
                            fengMisses.set(0)
                            ObdResponseParser.parseFengResponse(frame.second, snapshot() ?: continue, onObdUpdate)
                            continue
                        }
                        if (frame.first == ObdConstants.RSPROT_RESPONSE_ID) {
                            rsprotMisses.set(0)
                            ObdResponseParser.parseRsprotResponse(frame.second, snapshot() ?: continue, onObdUpdate) { addDebugLine(it) }
                            continue
                        }

                        if (seenIds.size < 200 && frame.first !in seenIds) {
                            seenIds += frame.first
                            addDebugLine("new ID: 0x%03X".format(frame.first))
                        }

                        send(ReceivedFrame(frame.first, frame.second, atRelMs, receivedMs, frameAttempt, raw.nanos, raw.elapsedNanos))
                        trackFps()
                        debugCount++

                        val now = System.currentTimeMillis()
                        if (now - debugTimer >= 3_000) {
                            addDebugLine("CAN: $debugCount frames / 3 s  (${_fps.toInt()} fps)")
                            DiagnosticLogger.fps(_fps)
                            debugCount = 0
                            debugTimer = now
                        }
                    }
                    // #374: the read ended by itself — one line with why and the silence before it. Not for a stop (abort
                    // closes the transport first, then the job is cancelled) and not for a cancellation
                    if (readEnded && !aborted && currentCoroutineContext().isActive) {
                        DiagnosticLogger.event(LinkEnd.TYPE,
                            LinkEnd.line(readFailure, transport.readEnd, monotonicClock() - lastLineAt, transport.kind))
                    }
                } finally {
                    logGaps(gaps.onEnd(monotonicClock()))
                    obdJob.cancel()
                    probeJob.cancel()
                    pcmJob.cancel()
                    extJob.cancel()
                }
            } catch (e: CancellationException) {
                _state.value = AdapterState.Disconnected
                throw e
            } catch (e: Exception) {
                if (!connectionSucceeded) failedAttempts++
                val why = LogText.sanitize(e.message ?: "Connection failed")   // exported as a STATE line (#263)
                _state.value = AdapterState.Error(why)
                addDebugLine("Error: $why")
            } finally {
                physical.end()
                verifiedTransport = null
                _transport = null
                _probe?.reply?.completeExceptionally(WriteFailure.uncertain("Adapter disconnected during probe"))
                // A link drop ends a capture, never silently; only this attempt's link: a late end of an old one is ignored (#209)
                if (captureToken != null) capture.linkDown(captureToken, RequestCapture.REASON_LINK_ENDED)
                _ledgerFor = null
                attemptTransport = null
                _dtcScanActive = false
                transport.close()
            }

            if (!currentCoroutineContext().isActive) break

            // #316: an established connection ended (the read ended, or the connected attempt failed): hold the moment the
            // app found it dropped. It is reported once the normal attempts have failed, or handed to a closure first.
            if (connectionSucceeded) synchronized(dropLock) { unreportedDropAtMs = clock() }
            if (failedAttempts >= maxRetries) takeUnreportedDrop()?.let(onLinkLost)

            val retryingRecording = failedAttempts >= maxRetries && keepRetrying()
            if (failedAttempts >= maxRetries && !retryingRecording) {
                _state.value = AdapterState.Idle
                break
            }

            // Backoff: still "connecting" until this job has been connected once, then "reconnecting"
            _state.value = if (everConnected) AdapterState.Reconnecting else AdapterState.Connecting
            val delayMs = if (retryingRecording) {
                30_000L
            } else if (connectionSucceeded) {
                val uptime = System.currentTimeMillis() - connectedAtMs
                if (uptime < 30_000) {
                    consecutiveDrops++
                    minOf(consecutiveDrops * reconnectDelayMs, 60_000L)
                } else {
                    consecutiveDrops = 0
                    reconnectDelayMs
                }
            } else {
                ObdConstants.BACKOFF_MS.getOrElse(failedAttempts - 1) { 30_000L }
            }
            if (retryingRecording) {
                var waited = 0L
                while (waited < delayMs && keepRetrying()) { delay(1_000L); waited += 1_000L }
                if (!keepRetrying()) {                              // recording ended mid-backoff: budget spent
                    _state.value = AdapterState.Idle
                    break
                }
            } else {
                delay(delayMs)
            }
        }
    }.flowOn(ioDispatcher)

    // ── DTC scan ──────────────────────────────────────────────────────────────

    /**
     * Sends UDS 0x19 02 (all status bits) to [modules] and collects each module's final reply. Progress reports a module
     * as OK only for a valid positive reply ([DtcReply.classify]); a negative / malformed reply reports its own status.
     * "Response pending" (7F 19 78) is not final: that module's buffer restarts and the deadline extends (P2*, capped)
     * while its real answer is awaited — if it never comes the module ends PENDING, never OK (#215).
     */
    suspend fun performDtcScan(
        modules: List<DtcModuleSpec>,
        onModuleProgress: ((String, ModuleScanStatus?) -> Unit)? = null
    ): DtcRawScan =
        dtcOperation {
            val transport = _transport ?: return DtcRawScan()
            val attempt = frameAttempt
            val requestedAt = mutableMapOf<Int, Long>()
            val results = mutableMapOf<String, ByteArray>()
            val pending = mutableSetOf<String>()
            val failures = LinkedHashMap<String, DtcSendFailure>()   // first failed write per module (#215)
            // A scan write, logged as TX in the private SLCAN log; a failure is kept with its stage, never swallowed
            suspend fun send(module: DtcModuleSpec, stage: DtcStage, frame: String): Boolean {
                var at = DiagnosticLogger.txStamp()
                return try {
                    val outcome = transport.writeDiagnostic(frame) {
                        at = DiagnosticLogger.txStamp()
                        if (_transport !== transport || frameAttempt != attempt) throw WriteFailure.notSent("Adapter changed")
                        if (stage == DtcStage.REQUEST) requestedAt[module.responseId] = System.nanoTime()
                    }
                    DiagnosticLogger.logTxLine(frame, at, outcomeKind(outcome))
                    true
                } catch (e: Exception) {
                    DiagnosticLogger.logTxLine(frame, at, failureKind(e))         // #209: a failed write is a line too, never "sent"
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    if (stage == DtcStage.REQUEST && WriteFailure.isNotSent(e)) requestedAt.remove(module.responseId)
                    val f = DtcSendFailure(stage, LogText.sanitizeReason(e))
                    // Request > flow control > extended session (DtcRawScan.keeps) — the failure that explains the module
                    if (DtcRawScan.keeps(failures[module.name], f)) failures[module.name] = f
                    false
                }
            }

            beginDtcOperation(modules.map { it.responseId }.toSet(), sid = DtcReply.SID)
            while (_dtcChannel.tryReceive().isSuccess) { /* drain stale */ }

            try {
                // Phase 1: establish extended diagnostic session for modules that need it
                val extModules = modules.filter { it.needsExtSession && it.extSessionFrame != null }
                for (m in extModules) {
                    send(m, DtcStage.EXTENDED_SESSION, m.extSessionFrame!!)
                    delay(ObdConstants.EXT_SESSION_GAP_MS)
                }
                if (extModules.isNotEmpty()) delay(200L)

                // Phase 2: burst-send all DTC scan requests (parallel approach)
                val buffers = mutableMapOf<Int, IsoTpBuffer>()
                val flowFor = mutableMapOf<Int, Byte>()
                val unmatched = mutableMapOf<String, ByteArray>()
                val moduleByResp = modules.associateBy { it.responseId }

                // Mark all as querying
                modules.forEach { m ->
                    onModuleProgress?.invoke(m.name, null)
                    buffers[m.responseId] = IsoTpBuffer { DiagnosticLogger.countIsoTpRefused() }
                }

                // One reply frame: flow control at once after a first frame, a final reply recorded, "pending" extends
                val scanStart = System.currentTimeMillis()
                var deadline = scanStart + 3_500L
                suspend fun handle(frame: ReceivedFrame) {
                    // All IDs are watched during the burst. An earlier reply can still be buffered when
                    // its module is queried, so compare arrival at the transport with actual submission.
                    val submitted = requestedAt[frame.id] ?: return
                    if (frame.attempt != attempt || frame.receivedNanos - submitted <= 0L) return
                    val mod = moduleByResp[frame.id] ?: return
                    if (mod.name in results) return
                    val buf = buffers[frame.id] ?: return
                    val (payload, isFF, isSF) = buf.feed(frame.data)

                    // A delayed snapshot may start a transfer before the primary reply.
                    // A different subfunction needs its own flow control even if the old FF never completed.
                    if (isFF && flowFor[frame.id] != frame.data[3]) {
                        val fcFrame = "t%03X83000000000000000\r".format(mod.requestId)
                        // Marked sent only when it was: a failed flow control means the rest never comes (#215)
                        if (send(mod, DtcStage.FLOW_CONTROL, fcFrame)) flowFor[frame.id] = frame.data[3]
                        else if (mod.name !in results) onModuleProgress?.invoke(mod.name, ModuleScanStatus.ERROR)
                    }

                    // Check for completed payload
                    if (payload != null || isSF) {
                        val completedPayload = payload ?: return
                        flowFor.remove(frame.id)
                        if (completedPayload.firstOrNull()?.toInt() == DtcReply.SID + 0x40 &&
                            completedPayload.getOrNull(1)?.toInt() != DtcReply.SUB_FUNCTION) {
                            // Save only the header for a possible malformed status. This is not
                            // the requested 19 02 reply and does not extend its receive window.
                            unmatched[mod.name] = completedPayload.copyOf(minOf(2, completedPayload.size))
                            return
                        }
                        val reply = DtcReply.classify(completedPayload)
                        if (reply == DtcReply.Pending) {
                            // Real answer follows: fresh buffer, wait P2* more (never past the cap)
                            pending += mod.name
                            buffers[frame.id] = IsoTpBuffer { DiagnosticLogger.countIsoTpRefused() }
                            deadline = minOf(maxOf(deadline, System.currentTimeMillis() + DTC_P2_STAR_MS), scanStart + DTC_SCAN_CAP_MS)
                            return
                        }
                        pending -= mod.name
                        results[mod.name] = completedPayload
                        onModuleProgress?.invoke(mod.name, reply.status)
                    }
                }

                // Send all requests 50 ms apart, taking replies in between (#693): a first frame gets its flow control
                // then, not after the last module's request (the PCM's waited ~0.45 s over Bluetooth)
                for (module in modules) {
                    val reqFrame = "t%03X8031902FF00000000\r".format(module.requestId)
                    if (!send(module, DtcStage.REQUEST, reqFrame)) onModuleProgress?.invoke(module.name, ModuleScanStatus.ERROR)
                    var gap = DTC_REQUEST_GAP_MS
                    while (gap > 0) {
                        val before = System.currentTimeMillis()
                        val frame = withTimeoutOrNull(gap) { _dtcChannel.receive() } ?: break
                        handle(frame)
                        gap -= (System.currentTimeMillis() - before).coerceAtLeast(1L)
                    }
                }

                // Phase 3: single receiver loop with shared deadline (extended while a module reports "pending");
                // the base wait still runs from the last request
                deadline = maxOf(deadline, System.currentTimeMillis() + 3_500L)
                while (results.size < modules.size && System.currentTimeMillis() < deadline) {
                    val remaining = deadline - System.currentTimeMillis()
                    if (remaining <= 0) break
                    val frame = withTimeoutOrNull(remaining) { _dtcChannel.receive() } ?: break
                    handle(frame)
                }

                buffers.values.forEach { it.abandon() }               // a reply still open at the deadline: counted (#253 L1)
                // A wrong subfunction alone still reports malformed. Never replace an actual
                // reply, a pending response, or a write failure with this fallback.
                for ((name, header) in unmatched) {
                    if (name !in results && name !in pending && name !in failures) {
                        results[name] = header
                        onModuleProgress?.invoke(name, ModuleScanStatus.MALFORMED)
                    }
                }
                // Modules without a final reply: the same rule as the final result (#215) — progress, screen and export agree
                val raw = DtcRawScan(results, pending - results.keys, failures.filterKeys { it !in results })
                for (module in modules) {
                    if (module.name !in results) onModuleProgress?.invoke(module.name, raw.statusWithoutReply(module.name))
                }
            } finally {
                endDtcOperation()
            }
            DtcRawScan(results, pending - results.keys, failures)
        }

    suspend fun performDtcClear(modules: List<DtcModuleSpec>): Map<String, Boolean> =
        dtcOperation {
            val transport = _transport ?: return emptyMap()
            val results = mutableMapOf<String, Boolean>()

            beginDtcOperation(modules.map { it.responseId }.toSet(), sid = 0x14)
            while (_dtcChannel.tryReceive().isSuccess) { /* drain stale */ }

            try {
                for (module in modules) {
                    val reqFrame = "t%03X80414FFFFFF000000\r".format(module.requestId)
                    try { writeLogged(transport, reqFrame) } catch (_: Exception) { continue }
                    val payload = assembleIsotpResponse(transport, module.responseId, module.requestId, 2_000L)
                    results[module.name] = payload != null &&
                        payload.isNotEmpty() &&
                        (payload[0].toInt() and 0xFF) == 0x54
                    delay(300L)
                }
            } finally {
                endDtcOperation()
            }
            results
        }

    private suspend fun assembleIsotpResponse(
        transport: SlcanTransport,
        responseId: Int,
        requestId: Int,
        timeoutMs: Long
    ): ByteArray? {
        val deadline = System.currentTimeMillis() + timeoutMs
        var totalLen = 0; var received = 0
        val buf = ByteArrayOutputStream(); var seqNext = 1
        // Same rule as IsoTpBuffer: a reply is whole or nothing (#253). Kept separate because it writes flow control itself

        while (System.currentTimeMillis() < deadline) {
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) break
            val frame = withTimeoutOrNull(remaining) { _dtcChannel.receive() } ?: break
            if (frame.id != responseId) continue
            val data = frame.data; if (data.isEmpty()) continue
            when ((data[0].toInt() and 0xF0) shr 4) {
                0 -> {
                    if (totalLen > 0) DiagnosticLogger.countIsoTpRefused()   // a partial reply superseded by a single frame (#253 L1)
                    val len = data[0].toInt() and 0x0F
                    if (len <= 0 || data.size < len + 1) { DiagnosticLogger.countIsoTpRefused(); return null }
                    return data.copyOfRange(1, 1 + len)
                }
                1 -> {
                    if (totalLen > 0) DiagnosticLogger.countIsoTpRefused()   // a partial reply superseded by a first frame (#253 L1)
                    buf.reset(); received = 0; totalLen = 0; seqNext = 1     // a new reply started: nothing of the old one stays
                    if (data.size < IsoTpBuffer.CAN_FRAME_BYTES) { DiagnosticLogger.countIsoTpRefused(); continue }
                    val length = ((data[0].toInt() and 0x0F) shl 8) or (data[1].toInt() and 0xFF)
                    if (length < IsoTpBuffer.MIN_FF_LENGTH) { DiagnosticLogger.countIsoTpRefused(); continue }
                    totalLen = length
                    buf.write(data, 2, IsoTpBuffer.FF_DATA_BYTES); received = IsoTpBuffer.FF_DATA_BYTES
                    val fcFrame = "t%03X83000000000000000\r".format(requestId)
                    try { writeLogged(transport, fcFrame) } catch (_: Exception) { }
                }
                2 -> {
                    val seq = data[0].toInt() and 0x0F; if (seq != seqNext) { DiagnosticLogger.countIsoTpRefused(); return null }
                    seqNext = (seqNext + 1) and 0x0F
                    val take = minOf(IsoTpBuffer.CF_DATA_BYTES, totalLen - received)
                    if (take <= 0 || data.size - 1 < take) { DiagnosticLogger.countIsoTpRefused(); return null }
                    buf.write(data, 1, take); received += take
                    if (received >= totalLen) return buf.toByteArray()
                }
            }
        }
        if (totalLen > 0) DiagnosticLogger.countIsoTpRefused()       // a reply still open at the deadline: abandoned (#253 L1)
        return null                                                  // the deadline passed: partial bytes aren't a reply
    }

    // ── Freeze frame reads ─────────────────────────────────────────────────

    internal fun isCurrentAttempt(attempt: Int) = frameAttempt == attempt && _transport != null && !aborted && lifetime?.ended != true

    /** ISO 14229 reportDTCSnapshotIdentification. */
    suspend fun performFreezeFrameIdentification(module: DtcModuleSpec, attempt: Int = frameAttempt): ByteArray? =
        snapshotRequest(module, attempt, "t%03X80219030000000000\r".format(module.requestId)) {
            FreezeFrameParser.hasHeader(it, 0x03)
        }

    /** Request one snapshot of the full fault, including its failure type. Never request all records. */
    suspend fun performFreezeFrameRead(
        module: DtcModuleSpec,
        dtcBytes: ByteArray,
        recordNumber: Int,
        attempt: Int = frameAttempt
    ): ByteArray? {
        if (dtcBytes.size != 3 || recordNumber !in 0..0xFE) return null
        val fault = dtcBytes.copyOf()
        val request = "t%03X8061904%02X%02X%02X%02X00\r".format(
            module.requestId, fault[0].toInt() and 0xFF, fault[1].toInt() and 0xFF,
            fault[2].toInt() and 0xFF, recordNumber
        )
        return snapshotRequest(module, attempt, request) { FreezeFrameParser.matchesRecord(fault, recordNumber, it) }
    }

    private suspend fun snapshotRequest(
        module: DtcModuleSpec, attempt: Int, request: String, matchesPositive: (ByteArray) -> Boolean,
    ): ByteArray? = dtcOperation {
        val transport = _transport ?: return null
        fun current() = _transport === transport && isCurrentAttempt(attempt)
        if (!current()) return null
        var submitted: Long? = null
        suspend fun send(frame: String, start: Boolean): Boolean {
            var at = DiagnosticLogger.txStamp()
            return try {
                val outcome = transport.writeDiagnostic(frame) {
                    at = DiagnosticLogger.txStamp()
                    if (!current()) throw WriteFailure.notSent("Adapter changed")
                    if (start) submitted = System.nanoTime()
                }
                DiagnosticLogger.logTxLine(frame, at, outcomeKind(outcome))
                true
            } catch (e: Exception) {
                DiagnosticLogger.logTxLine(frame, at, failureKind(e))
                if (e is CancellationException) throw e
                false
            }
        }

        val buffer = IsoTpBuffer { DiagnosticLogger.countIsoTpRefused() }
        beginDtcOperation(setOf(module.responseId), sid = DtcReply.SID)
        try {
            while (_dtcChannel.tryReceive().isSuccess) { /* drain stale */ }
            if (!send(request, true)) return null
            val started = submitted ?: return null
            suspend fun receive(): ByteArray? {
                while (current()) {
                    val frame = _dtcChannel.receive()
                    if (!current()) return null
                    if (frame.id != module.responseId || frame.attempt != attempt || frame.receivedNanos - started <= 0) continue
                    val (reply, first, _) = buffer.feed(frame.data)
                    if (first && !send("t%03X83000000000000000\r".format(module.requestId), false)) return null
                    if (reply == null) continue
                    // Negative 7F 19 replies do not echo a subfunction. Pending retains
                    // its bounded P2* wait. A different positive never restarts the timeout.
                    if (matchesPositive(reply)) return reply
                    when (DtcReply.classify(reply)) {
                        is DtcReply.Negative, DtcReply.Pending -> return reply
                        else -> continue
                    }
                }
                return null
            }
            withTimeoutOrNull(DTC_SCAN_CAP_MS) {
                var payload = withTimeoutOrNull(3_000L) { receive() }
                while (payload != null && DtcReply.classify(payload) == DtcReply.Pending) {
                    payload = withTimeoutOrNull(DTC_P2_STAR_MS) { receive() }
                }
                payload
            }
        } finally {
            buffer.abandon()
            endDtcOperation()
        }
    }

    private companion object {
        // A timed-out snapshot can keep arriving after the DTC channel closes. Its privacy
        // mask must advance on the same reader as the next scan, never in the CAN collector.
        val SCAN_ONLY_IDS = com.openrs.dash.diagnostics.DtcScanner.MODULES.map { it.responseId }.toSet() -
            ObdConstants.OBD_RESPONSE_IDS

        // #220: accept legacy version replies and the target/release/stamp from firmware/patches/fw_version.py.
        // A bare prefix or arbitrary adapter text must never open the command gate.
        val FIRMWARE_VERSION = Regex("""(?:(?:USB|PRO) )?v?\d+\.\d+(?:\.\d+)?(?:-rc\.\d+)?(?:\+\d{1,5}\.g[0-9a-f]{7,10}(?:\.dirty)?)?""")
        fun isFirmwareReply(line: String): Boolean {
            if (!line.startsWith("OPENRS:")) return false
            val version = line.substringAfter(':').trim()
            return version.length <= 40 && FIRMWARE_VERSION.matches(version)
        }

        // The degraded Bluetooth connection in #220 lasted 435 s. Three extra chances, then listen only.
        val RECOVERY_TIMES_MS = listOf(30_000L, 120_000L, 480_000L)

        /** UDS P2*: how long a module may take after "response pending" (7F xx 78). */
        const val DTC_P2_STAR_MS = 5_000L
        /** A scan never waits longer than this in total, however often modules report pending. */
        const val DTC_SCAN_CAP_MS = 12_000L
        /** Spacing between the scan's 0x19 02 requests; replies are taken during it (#693). */
        const val DTC_REQUEST_GAP_MS = 50L
        /** How often a poller waiting out a DTC operation looks again (#693). */
        const val DTC_QUIET_STEP_MS = 50L
        /** DIDs the PCM poller asks for: a probe NRC charged to any other DID never reaches the NRC tracker (#250). */
        val PCM_POLLED_DIDS: Set<Int> = ObdConstants.PCM_QUERIES.mapNotNull { ObdConstants.extractDid(it) }.toSet()
    }

    // ── NRC helpers ─────────────────────────────────────────────────────────

    // Firmware probe timing (#220): re-send OPENRS? at these offsets after the first, report the initial verdict at PROBE_GIVE_UP_MS
    private val PROBE_TIMES_MS = listOf(3_000L, 8_000L)
    private val PROBE_GIVE_UP_MS = 13_000L

    private fun nrcLabel(code: Int): String = when (code) {
        0x31 -> "requestOutOfRange"
        0x22 -> "conditionsNotCorrect"
        0x33 -> "securityAccessDenied"
        else -> "0x%02X".format(code)
    }

    // ── FPS tracking ──────────────────────────────────────────────────────────

    private fun trackFps() {
        frameCount++
        val now = System.currentTimeMillis()
        if (now - lastFpsTime >= 1_000) {
            _fps = frameCount * 1_000.0 / (now - lastFpsTime)
            frameCount  = 0
            lastFpsTime = now
        }
    }
}

/** Stands in for a transport the factory couldn't build (#234): its open() fails the attempt with the sanitized reason. */
private class UnbuiltTransport(private val reason: String) : SlcanTransport {
    override suspend fun open(): Unit = throw java.io.IOException("transport not created — $reason")
    override suspend fun readLine(): String? = null
    override suspend fun writeLine(frame: String) = Unit
    override fun close() = Unit
    override val label = "transport not created"
    override val stockFirmwareLabel = ""
}
