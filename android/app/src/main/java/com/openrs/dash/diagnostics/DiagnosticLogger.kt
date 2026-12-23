package com.openrs.dash.diagnostics

import com.openrs.dash.can.CanDecoder
import com.openrs.dash.can.DeviceStatus
import com.openrs.dash.can.NrcTracker
import com.openrs.dash.data.VehicleState
import com.openrs.dash.ui.UserPrefs
import java.io.File

/**
 * Session-scoped diagnostic data collector.
 *
 * Collects:
 *  - Frame inventory (Option B): every unique CAN ID seen, with total count,
 *    first + last raw hex, hasChanged flag, and periodic samples every 30 s.
 *  - SLCAN raw log (Option C): every CAN frame as a candump-format line, compressed on disk as it is
 *    recorded ([RawLogStore]: the newest part of a session up to its size cap, the newest sessions kept).
 *  - Decode trace: rolling last MAX_TRACE decode events (id, raw, decoded, issue).
 *  - Session events: connection events, errors, firmware probe result.
 *  - FPS timeline: sampled frame-rate across the session, with heap use beside each sample (#510).
 *  - Snapshot of VehicleState and UserPrefs.
 *
 * All methods are thread-safe. DiagnosticExporter reads from this object to build the ZIP.
 *
 * SLCAN log format (candump-style lines; the app's requests are `# TX` comment lines, #209):
 *   (0.000) can0 0F8#0102030405060708
 *   (30.512) can0 190#AABBCCDDEE001122
 *   # TX (30.600) can0 7E0#0322033E00000000 sent
 */
object DiagnosticLogger {

    // ── Capacity limits ──────────────────────────────────────────────────────

    /** Rolling recent-activity decode trace.  At ~100 decoded fps this covers ~100 s. */
    private const val MAX_TRACE          = 10_000

    /** Session lifecycle / error events.  Enough for even the busiest sessions. */
    private const val MAX_EVENTS         = 1_000

    /** FPS timeline at one sample every 3 s (SlcanConnection's frame-loop tick) → 6 h of data. */
    private const val MAX_FPS_POINTS     = 7_200

    /** Periodic sample interval per CAN ID (Option B). */
    private const val SAMPLE_INTERVAL_MS = 30_000L

    /** How many periodic samples to keep per CAN ID. */
    private const val MAX_SAMPLES_PER_ID = 10

    const val EVENT_LINK_STOP = "LINK_STOP"
    /** A stop with no job running: the second teardown after `stopSelf` → `onDestroy`, which must not mask the real reason. */
    const val EVENT_LINK_STOP_IDLE = "LINK_STOP_IDLE"
    const val EVENT_LINK_START_REFUSED = "LINK_START_REFUSED"
    /** The foreground service's location type was added, dropped, deferred (app not visible) or refused (#261). */
    const val EVENT_FGS_LOCATION = "FGS_LOCATION"
    const val EVENT_LINK_TASK_REMOVED = "LINK_TASK_REMOVED"
    const val EVENT_LINK_PREV = "LINK_PREV"
    const val EVENT_LINK_PREV_EXIT = "LINK_PREV_EXIT"
    /** Request capture went on or off, with the reason (#209 Step B). */
    const val EVENT_REQUEST_CAPTURE = "REQUEST_CAPTURE"
    private val CARRIED_EVENT_TYPES = listOf(EVENT_LINK_STOP, EVENT_LINK_START_REFUSED, EVENT_LINK_TASK_REMOVED)

    /** Maximum DID probe sessions stored per diagnostic session. */
    private const val MAX_PROBE_SESSIONS = 50

    /**
     * Unique CAN IDs in the frame inventory. Above every standard ID (2,048), so only extended IDs can reach it; their
     * key space is 2^29 and comes straight off the wire. They fill it in arrival order, so a flood of extended IDs can leave a
     * standard ID first seen after it without a row (counted as not listed). Frames of an ID past it still reach the SLCAN log.
     */
    private const val MAX_INVENTORY_IDS  = 4_096

    // ── Pre-allocated hex lookup (eliminates per-byte format() calls) ────────

    /** 256-entry table: index 0→"00", 1→"01", …, 255→"FF". */
    private val HEX = Array(256) { "%02X".format(it) }

    /** Convert bytes to space-separated hex (e.g. "0F 8A 01") using lookup table. */
    private fun ByteArray.toSpacedHex(): String {
        if (isEmpty()) return ""
        val sb = StringBuilder(size * 3 - 1)
        for (i in indices) {
            if (i > 0) sb.append(' ')
            sb.append(HEX[this[i].toInt() and 0xFF])
        }
        return sb.toString()
    }

    /** Convert bytes to compact hex (e.g. "0F8A01") using lookup table. */
    private fun ByteArray.toCompactHex(): String {
        val sb = StringBuilder(size * 2)
        for (b in this) sb.append(HEX[b.toInt() and 0xFF])
        return sb.toString()
    }

    // ── Data models ─────────────────────────────────────────────────────────

    /**
     * A single raw-hex snapshot taken at a point in time (Option B periodic sampling).
     * Allows comparing how a frame's bytes evolve during a drive session.
     */
    data class PeriodicSample(val relMs: Long, val rawHex: String)

    /**
     * Per-CAN-ID statistics accumulated for the whole session.
     *
     * Option B enrichment:
     *  - [firstRawHex]       : bytes seen on first observation (never changes after set)
     *  - [hasChanged]        : true if any subsequent frame differed from the first
     *  - [periodicSamples]   : up to MAX_SAMPLES_PER_ID snapshots, taken every 30 s
     */
    data class FrameInfo(
        var totalReceived: Long = 0,
        var firstRawHex: String = "",
        var lastRawHex: String = "",
        var lastDecoded: String = "",
        var hasChanged: Boolean = false,
        var lastSeenMs: Long = 0,
        val validationIssues: LinkedHashSet<String> = linkedSetOf(),
        val periodicSamples: ArrayDeque<PeriodicSample> = ArrayDeque()
    )

    data class TraceEvent(
        val relMs: Long,
        val idHex: String,
        val rawHex: String,
        val decoded: String,
        val issue: String?
    )

    data class SessionEvent(
        val relMs: Long,
        val type: String,
        val message: String
    )

    /**
     * One frame-rate sample; [heap] is the app's memory at the same moment (#510), null when it could not be read.
     * The reading adds about 56 bytes per sample, about 0.4 MiB at the [MAX_FPS_POINTS] cap.
     */
    data class FpsPoint(val relMs: Long, val fps: Double, val heap: HeapSample? = null,
                        /** UI timing since the previous sample (#630); null outside a session. */
                        val ui: UiSample? = null)

    /** A single DID probe result from the DID Prober. */
    data class ProbeResult(val did: Int, val status: String, val responseHex: String)

    /**
     * One DID probe session (one module scan). [outcome] says how it ended and [planned] how many DIDs it set out to
     * probe, so a stopped or failed scan's partial results are kept and never read as a whole scan.
     */
    data class ProbeSession(
        val relMs: Long,
        val module: String,
        val requestId: Int,
        val responseId: Int,
        val results: List<ProbeResult>,
        val outcome: String = PROBE_COMPLETE,
        val planned: Int = results.size,
    )

    // ── Internal state ───────────────────────────────────────────────────────

    private val lock = Any()

    private val frameInventory = LinkedHashMap<Int, FrameInfo>()
    private val decodeTraceDeque   = ArrayDeque<TraceEvent>()
    private val sessionEventsDeque = ArrayDeque<SessionEvent>()
    private val fpsTimelineDeque   = ArrayDeque<FpsPoint>()
    private val probeSessionsList  = mutableListOf<ProbeSession>()

    /** Tracks when we last took a periodic sample for each CAN ID (Option B). */
    private val lastSampleTimeMs = HashMap<Int, Long>()

    // ── SLCAN log file (Option C) ────────────────────────────────────────────
    /** This session's raw log on disk; null when no folder was given at session start. Kept after [sessionEnd] for its counts. */
    private var rawLog: RawLogStore? = null
    /** Test seams: the raw log's limits, the phone's free space and the file a segment is written to. */
    @Volatile internal var rawLogLimits = RawLogStore.Limits()
    @Volatile internal var rawLogFreeBytes: (File) -> Long = { it.usableSpace }
    @Volatile internal var rawLogOpenFile: (File) -> java.io.OutputStream = { java.io.FileOutputStream(it) }

    @Volatile var sessionStartMs: Long = 0L; private set
    @Volatile var lastVehicleState: VehicleState? = null
    /** A handshake may reconnect before any CAN frame. The old snapshot stays disconnected
     * until a new frame replaces it, even when the most recent wheel reply is under a minute old. */
    internal var linkDown = false
        set(down) = synchronized(lock) {
            field = down
            if (down) invalidateLastConnection()
        }

    internal fun invalidateLastConnection() = synchronized(lock) {
        val last = lastVehicleState
        if (last?.isConnected == true) lastVehicleState = last.copy(isConnected = false)
    }

    @Volatile var isOpenRsFirmware: Boolean = false
    @Volatile var firmwareVersion: String = "WiCAN stock"
    @Volatile var sessionHost: String = ""
    @Volatile var sessionPort: Int = 0
    @Volatile var sessionTransport: String = ""
    @Volatile var sessionPrefs: UserPrefs? = null
    @Volatile private var nrcSnapshot: Map<Int, NrcTracker.NrcRecord> = emptyMap()
    /**
     * The adapter's own status page (`/check_status`) for THIS session only — reset by [sessionStart], so a Bluetooth
     * session or another adapter never exports an earlier Wi-Fi session's fields (#233). Separate from [firmwareVersion]
     * (the live OPENRS? handshake): neither is derived from the other.
     */
    @Volatile var adapterStatus: AdapterStatusRecord = AdapterStatusRecord.NotRequested(AdapterStatusRecord.NO_REQUEST)
        private set
    /** Fetched device status of this session, or null (not requested, waiting, or failed). */
    val deviceStatus: DeviceStatus? get() = (adapterStatus as? AdapterStatusRecord.Fetched)?.status

    /** Every PCM NRC of this session that couldn't be attributed — exact, though repeated log lines are folded (#216). */
    @Volatile var nrcUnattributedTotal: Int = 0; private set
    fun countUnattributedNrc() = synchronized(lock) { nrcUnattributedTotal++ }

    /**
     * Link-integrity counters of this session (rc.8 #253), exported as LINK INTEGRITY / `linkIntegrity`. Bounded: counts
     * only, never a raw line. [LinkIntegrity.writes] covers the tracked request writes (Mode 22 polls and DID probes):
     * what each write established (#248), not what a module did with it.
     */
    class LinkIntegrity {
        val writes = linkedMapOf(WRITE_SENT to 0, WRITE_POSSIBLY_DELIVERED to 0, WRITE_NOT_SENT to 0, WRITE_UNCERTAIN to 0,
            WRITE_OTHER_FAILURE to 0)
        /** null = no connection reached a framing decision yet; else whether frames carried the Z1 timestamp (#251). */
        var framingTimestamped: Boolean? = null
        var refusedFrameLines = 0          // frame-shaped lines refused by strict framing (#251)
        var refusedOtherShape = 0          // … of them, lines of the other framing shape on a locked connection
        var refusedShortFrames = 0         // … of them, frames shorter than their ID's decoder reads (#551)
        var refusedReplies = 0             // Mode 22 replies refused for their length / PCI (#251)
        var nrcAttributed = 0              // PCM NRCs charged to exactly one request (#216)
        var overlongLines = 0              // adapter lines past the transport's bound, refused whole (#253)
        var linesDropped = 0               // BLE lines lost to a full receive queue (#253)
        var commandRepliesDropped = 0      // +FRS: lines lost to a full reply channel, nobody waiting (#253)
        var dtcFramesDropped = 0           // DTC reply frames lost to a full channel (#253)
        var isoTpRefused = 0               // ISO-TP frames refused or replies abandoned: truncated SF / FF / CF, FF < 8, sequence break, superseded, deadline (#253)
        fun copy() = LinkIntegrity().also {
            it.writes.putAll(writes); it.framingTimestamped = framingTimestamped; it.refusedFrameLines = refusedFrameLines
            it.refusedOtherShape = refusedOtherShape; it.refusedShortFrames = refusedShortFrames
            it.refusedReplies = refusedReplies; it.nrcAttributed = nrcAttributed
            it.overlongLines = overlongLines; it.linesDropped = linesDropped
            it.commandRepliesDropped = commandRepliesDropped; it.dtcFramesDropped = dtcFramesDropped
            it.isoTpRefused = isoTpRefused
        }
    }

    /**
     * Per-module, per-DID Mode 22 inventory of this session (#253): requests the pollers wrote (not certainly lost),
     * positive answers (single or first frame; DID-prober answers are not counted), and rejections charged to that DID.
     * Counts only. At most [MAX_INVENTORY_DIDS] rows; further DIDs are counted in [DidInventory.overflow].
     */
    class DidStat(val responseId: Int, val did: Int) {
        var sent = 0; var positive = 0; var nrcAttributed = 0
        /** Session-relative time of the last positive answer, or -1. */
        var lastPositiveRelMs = -1L
        fun copy() = DidStat(responseId, did).also { it.sent = sent; it.positive = positive; it.nrcAttributed = nrcAttributed; it.lastPositiveRelMs = lastPositiveRelMs }
    }
    class DidInventory(val rows: List<DidStat>, val overflow: Int)
    const val MAX_INVENTORY_DIDS = 256
    private val didInventoryLive = LinkedHashMap<Long, DidStat>()
    private var didInventoryOverflow = 0
    private fun didStatLocked(responseId: Int, did: Int): DidStat? {
        val key = (responseId.toLong() shl 16) or (did.toLong() and 0xFFFF)
        didInventoryLive[key]?.let { return it }
        if (didInventoryLive.size >= MAX_INVENTORY_DIDS) { didInventoryOverflow++; return null }
        return DidStat(responseId, did).also { didInventoryLive[key] = it }
    }
    fun countDidSent(responseId: Int, did: Int) = synchronized(lock) { didStatLocked(responseId, did)?.let { it.sent++ } }
    fun countDidPositive(responseId: Int, did: Int) = synchronized(lock) {
        didStatLocked(responseId, did)?.let { it.positive++; it.lastPositiveRelMs = System.currentTimeMillis() - sessionStartMs }
    }
    fun countDidNrc(responseId: Int, did: Int) = synchronized(lock) { didStatLocked(responseId, did)?.let { it.nrcAttributed++ } }
    val didInventory: DidInventory get() = synchronized(lock) { DidInventory(didInventoryLive.values.map { it.copy() }, didInventoryOverflow) }
    /** Mode 22 replies per module (#514): fed by [logTxLine] and [logObdFrame], cleared by [sessionStart]. */
    private val replyCount = ReplyCount()
    private var linkIntegrityLive = LinkIntegrity()
    // ── UI timing (#421) ──────────────────────────────────────────────────────
    /** Main-thread lateness, fed by CanDataService's Main ticker while a connection runs. */
    val mainThreadLag = MainThreadLag(System::nanoTime)
    /** Screen frames by tab, fed by MainActivity's frame-metrics listener while [uiTimingCounting]. */
    val frameTimes = FrameTimes()
    /** The OBD merges' wait for the link lock, fed at CanDataService's merge call site. */
    val linkLockWait = LinkLockWait()
    /** True from [sessionStart] to [sessionEnd]: frames are counted only while a connection's session runs. */
    @Volatile var uiTimingCounting = false
        private set
    /** The pager's settled page (MainActivity, #630): the tab an FPS-timeline sample names. */
    @Volatile var settledPage = 0
    /** The TRIP map exists (TripPage, #630): once made it is retained, and a retained map's cost is what #629 found. */
    @Volatile var tripMapCreated = false
    /** Per-sample differences of the UI timing counts (#630), reset with them at [sessionStart]. */
    private val uiSampler = UiSampler()
    /** Bluetooth delivery of this session's earlier attempts, and the current attempt's live counts (read at export). */
    private var bleDeliveryEarlier: com.openrs.dash.can.BleDelivery? = null
    private var attemptBleDelivery: com.openrs.dash.can.BleDeliveryCounts? = null
    /** The session's Bluetooth delivery: null while no attempt of it was Bluetooth. Under [lock]. */
    private fun bleDeliveryLocked(): com.openrs.dash.can.BleDelivery? {
        val now = attemptBleDelivery?.read()
        val earlier = bleDeliveryEarlier
        return if (earlier == null) now else if (now == null) earlier else earlier + now
    }

    /** A consistent copy of this session's counters. */
    val linkIntegrity: LinkIntegrity get() = synchronized(lock) { linkIntegrityLive.copy() }

    /** One reading of the counters an export reports, taken under one lock: its summary and detail state the same numbers (L12). */
    class ExportCounters(val integrity: LinkIntegrity, val nrcUnattributed: Int, val limits: LogLimits,
                         val dids: DidInventory = DidInventory(emptyList(), 0),
                         val bleMtu: BleMtuAttempt? = null,
                         val capture: RequestCaptureRecord = RequestCaptureRecord(emptyList(), 0, 0, 0, 0),
                         /** UI timing (#421): null before the first connection of this app run. */
                         val uiTiming: UiTimingRecord? = null,
                         /** Mode 22 replies per module (#514), in the order modules were first asked. */
                         val replies: List<ReplyCount.Module> = emptyList())
    val exportCounters: ExportCounters get() = synchronized(lock) {
        ExportCounters(linkIntegrityLive.copy(), nrcUnattributedTotal, logLimits,
            DidInventory(didInventoryLive.values.map { it.copy() }, didInventoryOverflow),
            attemptMtuTrace?.let { BleMtuAttempt(connectionAttempts, it.read()) },
            RequestCaptureRecord(captureSpans.toList(), captureSpansDropped, captureTimeouts, captureLateInWindow, captureLateAfterWindow),
            if (sessionStartMs > 0) UiTimingRecord(mainThreadLag.read(), frameTimes.read(), linkLockWait.read(), bleDeliveryLocked()) else null,
            replyCount.read(relativeMs()))
    }

    /** The current connection attempt's MTU context: [attempt] counts this session's attempts from 1 (#253). */
    class BleMtuAttempt(val attempt: Int, val context: com.openrs.dash.can.BleMtuContext)
    private var connectionAttempts = 0
    private var attemptMtuTrace: com.openrs.dash.can.BleMtuTrace? = null

    /**
     * A connection attempt starts. [bleMtu] is that attempt's trace, null for a transport that is not Bluetooth: the
     * previous attempt's context is replaced either way, so an export never shows an older link's MTU. The trace is read
     * at export time, so a callback that arrives after the setup stopped waiting is still reported.
     */
    fun connectionAttempt(bleMtu: com.openrs.dash.can.BleMtuTrace?,
                          bleDelivery: com.openrs.dash.can.BleDeliveryCounts? = null) = synchronized(lock) {
        connectionAttempts++
        attemptMtuTrace = bleMtu
        // UI timing (#421): unlike the MTU, delivery is the session's: the finished attempt's counts are kept
        bleDeliveryEarlier = bleDeliveryLocked()
        attemptBleDelivery = bleDelivery
    }
    fun countWrite(kind: String) = synchronized(lock) { linkIntegrityLive.writes[kind] = (linkIntegrityLive.writes[kind] ?: 0) + 1 }
    fun framingDecided(timestamped: Boolean) = synchronized(lock) { linkIntegrityLive.framingTimestamped = timestamped }
    fun countRefusedFrameLine(otherShape: Boolean) = synchronized(lock) {
        linkIntegrityLive.refusedFrameLines++; if (otherShape) linkIntegrityLive.refusedOtherShape++
    }
    /** A well-formed frame shorter than its ID's decoder reads (#551): a refused frame line, with its own count. */
    fun countRefusedShortFrame() = synchronized(lock) {
        linkIntegrityLive.refusedFrameLines++; linkIntegrityLive.refusedShortFrames++
    }
    fun countRefusedReply() = synchronized(lock) { linkIntegrityLive.refusedReplies++ }
    fun countAttributedNrc() = synchronized(lock) { linkIntegrityLive.nrcAttributed++ }
    fun countOverlongLine() = synchronized(lock) { linkIntegrityLive.overlongLines++ }
    fun countLineDropped() = synchronized(lock) { linkIntegrityLive.linesDropped++ }
    fun countCommandReplyDropped() = synchronized(lock) { linkIntegrityLive.commandRepliesDropped++ }
    fun countDtcFrameDropped() = synchronized(lock) { linkIntegrityLive.dtcFramesDropped++ }
    fun countIsoTpRefused() = synchronized(lock) { linkIntegrityLive.isoTpRefused++ }

    /**
     * What this session's logs no longer hold (#253), so a rolling or capped list is never read as the whole session.
     * Oldest entries roll off the trace, events, FPS timeline and probe sessions; the SLCAN log drops its oldest lines
     * at its size cap ([slcanOldestLinesDropped], [slcanStartsAtMs]), writes none while the phone's storage is low
     * ([slcanLowSpaceLines]) and holds only the newest request lines until the first frame ([slcanHeldLinesDropped]).
     * Builds that capped the raw log at a line count had `slcanCapReached` / `slcanLinesDropped` here (later lines
     * missing); that cap is gone and the export writes those two keys as false and 0, so a reader of them is not misled.
     */
    data class LogLimits(
        val decodeTraceDropped: Long = 0, val eventsDropped: Long = 0, val fpsPointsDropped: Long = 0,
        val probeSessionsDropped: Long = 0, val inventoryFramesNotListed: Long = 0, val slcanWriteFailed: Boolean = false,
        val vinFramesMaskedPage: Long = 0, val vinFramesMaskedContent: Long = 0,
        val tpmsFramesMaskedPage: Long = 0, val tpmsFramesMaskedContent: Long = 0, val frames398Masked: Long = 0,
        /** The event log's own counts (#252): lines its queue refused, lines past the session's size limit, a failed write. */
        val eventLog: EventLog.Counts = EventLog.Counts(),
        /** Lines dropped from the beginning of the raw log at the session's size cap: the oldest ones (#767). */
        val slcanOldestLinesDropped: Long = 0,
        /** The session-clock time the kept raw log starts at once the size cap dropped its beginning; -1 = it is whole. */
        val slcanStartsAtMs: Long = -1,
        /** Lines not written while the phone was under the free-space floor. */
        val slcanLowSpaceLines: Long = 0,
        /** Request lines from before the first received frame that were not kept (only the newest are held). */
        val slcanHeldLinesDropped: Long = 0,
    )
    /** Second ID holding the VIN (#260). No decoder. */
    private const val ID_VIN_MUX_2 = 0x405
    /** Consecutive VIN bytes that make a frame count as holding it, once the VIN is known. Cheap to tune. */
    internal const val VIN_RUN_MIN = 4
    @Volatile private var knownVin: ByteArray? = null
    // An opaque snapshot may itself contain identifiers, including before the VIN is known.
    private val snapshotResponses = mutableSetOf<Int>()
    private val f190CfBytesLeft = HashMap<Int, Int>()
    private var vinFramesMaskedPage = 0L
    private var vinFramesMaskedContent = 0L

    /** The BCM's TPMS replies that carry a sensor ID (#562): the four per-position reads and the "last received sensor" report. */
    private val TPMS_ID_DIDS = setOf(0x280F, 0x2810, 0x2811, 0x2812, 0x280B)
    /** In each of those replies the ID is the 4 bytes after `62 DH DL`: payload indices 3..6, counting the 0x62 as 0. */
    private const val TPMS_ID_FIRST = 3
    private const val TPMS_ID_LAST = 6
    /** Placeholders, not IDs: matching them would mask every run of 00 or FF bytes. */
    private val TPMS_ID_PLACEHOLDERS = setOf(0x00000000, -1)
    /** Sensor IDs the content layer matches; the BCM can report sensors past the four mapped ones, so the list is bounded. */
    internal const val MAX_KNOWN_SENSOR_IDS = 16
    /** Copy-on-write: read on every frame without the lock, replaced under it. Cleared at session start. */
    @Volatile private var knownSensorIds: IntArray = IntArray(0)
    /** BCM response ID → the payload index the next consecutive frame starts at, while a TPMS reply's ID is not yet past. */
    private val tpmsCfNext = HashMap<Int, Int>()
    /** BCM response ID → the ID bytes a first frame carried, completed by its consecutive frame (learned for the content layer). */
    private val tpmsIdPartial = HashMap<Int, ByteArray>()
    private var tpmsFramesMaskedPage = 0L
    private var tpmsFramesMaskedContent = 0L

    /** CAN 0x398 (#527): no decoder; its last [TEXT_398_BYTES] data bytes carry a constant printable text that may identify the car. */
    internal const val ID_TEXT_398 = 0x398
    internal const val TEXT_398_BYTES = 6
    private var frames398Masked = 0L
    private var traceDropped = 0L
    private var eventsDropped = 0L
    private var fpsDropped = 0L
    private var probeSessionsDropped = 0L
    private var inventoryNotListed = 0L
    /** A consistent copy of this session's counts. */
    val logLimits: LogLimits get() = synchronized(lock) {
        val raw = rawLog?.counts ?: RawLogStore.Counts()
        LogLimits(traceDropped, eventsDropped, fpsDropped, probeSessionsDropped, inventoryNotListed, raw.writeFailed,
            vinFramesMaskedPage, vinFramesMaskedContent,
            tpmsFramesMaskedPage, tpmsFramesMaskedContent, frames398Masked, EventLog.counts,
            raw.capDroppedLines, raw.startsAtMs, raw.lowSpaceLines, raw.heldDropped)
    }

    /** Identity of the current session — [sessionStart] returns it; adapter-status writes carry it (#233). */
    @Volatile private var sessionToken: Long = 0L

    /** Applies [record] only while [token] is still the current session — a late write from an older connection is dropped. */
    private fun setAdapterStatus(token: Long, record: AdapterStatusRecord) = synchronized(lock) {
        if (token == sessionToken) adapterStatus = record
    }
    fun adapterStatusRequested(token: Long) = setAdapterStatus(token, AdapterStatusRecord.Requested)
    fun adapterStatusFetched(token: Long, status: DeviceStatus, atMs: Long = System.currentTimeMillis()) =
        setAdapterStatus(token, AdapterStatusRecord.Fetched(status, atMs))
    fun adapterStatusFailed(token: Long) = setAdapterStatus(token, AdapterStatusRecord.Failed)

    /** One read of the adapter status + session start — an export builds its text and JSON from the same snapshot (#233). */
    fun snapshotAdapterStatus(): AdapterStatusSnapshot = synchronized(lock) { AdapterStatusSnapshot(adapterStatus, sessionStartMs) }
    /** This session's DTC scan record — the single publication path for scans and retries (#215). */
    val dtcScans = DtcScanLedger()
    /** Last DTC scan of this session (any outcome) — null = no scan; exported with status and module coverage (#215). */
    val lastDtcScan: com.openrs.dash.data.DtcScanRecord? get() = dtcScans.current

    /** Capture NRC suppression state from the active NrcTracker for diagnostic export. */
    fun snapshotNrc(tracker: NrcTracker) {
        nrcSnapshot = tracker.getSuppressed()
    }

    /** Read-only snapshot of NRC suppressions for report builders. */
    val nrcSuppressed: Map<Int, NrcTracker.NrcRecord> get() = nrcSnapshot

    // Read-only snapshots for DiagnosticExporter
    val decodeTrace: List<TraceEvent>
        get() = synchronized(lock) { decodeTraceDeque.toList() }
    val sessionEvents: List<SessionEvent>
        get() = synchronized(lock) { sessionEventsDeque.toList() }
    val fpsTimeline: List<FpsPoint>
        get() = synchronized(lock) { fpsTimelineDeque.toList() }
    val probeSessions: List<ProbeSession>
        get() = synchronized(lock) {
            // At read, not at record: a reply stored before the VIN was decoded is covered once the VIN is decoded before the export. An export
            // written before that (knownVin is cleared at session start) keeps the reply's bytes in every member: cold start only. The exports are the only readers (#260)
            // The same holds for a sensor ID matched by content (#562); a reply to a sensor-ID DID is masked when it is recorded
            if (knownVin == null && knownSensorIds.isEmpty()) probeSessionsList.toList()
            else probeSessionsList.map { s -> s.copy(results = s.results.map { it.vinRunMasked() }) }
        }
    val frameInventorySnapshot: Map<Int, FrameInfo>
        get() = synchronized(lock) {
            frameInventory.mapValues { (_, info) ->
                info.copy(
                    validationIssues = LinkedHashSet(info.validationIssues),
                    periodicSamples  = ArrayDeque(info.periodicSamples)
                )
            }
        }

    /**
     * This session's raw log on the phone, flushed; null when no folder was given at session start or no frame has
     * arrived yet (a session's log begins with its first received frame).
     */
    internal val rawLogSession: RawLogStore.Session? get() = synchronized(lock) { rawLog?.let { it.flush(relativeMs()); it.session } }

    /**
     * This session's raw log as text, as an export writes it; before the first received frame, the header and the
     * request lines held so far. For tests and small logs: it is held in memory whole.
     */
    internal fun rawLogText(): String {
        val session = rawLogSession ?: return synchronized(lock) { rawLog?.pendingText.orEmpty() }
        return java.io.ByteArrayOutputStream().also { RawLogStore.copy(session, it) }.toString(Charsets.UTF_8.name())
    }

    /**
     * Before any frame has been received: the header and the app's request lines held so far, for an export of a
     * session in which the car stayed silent (its requests and their write results are what there is to read).
     * null once the session has a log on the phone, or when it holds no line.
     */
    internal val rawLogHeldText: String? get() = synchronized(lock) {
        rawLog?.takeIf { it.session == null && it.counts.linesHeld > 0 }?.pendingText
    }

    /** [rawLogText] by line. */
    internal fun rawLogLines(): List<String> = rawLogText().split('\n').dropLastWhile { it.isEmpty() }

    /** The running session's raw log folder, for [LogStorage]; null before its first received frame and after [sessionEnd]. */
    internal val rawLogRunningDir: File? get() = synchronized(lock) { rawLog?.takeIf { !it.isClosed }?.dir }

    /** The raw log is writing nothing now because the phone's storage is low (the free-space floor). */
    val rawLogPaused: Boolean get() = synchronized(lock) { rawLog?.isPaused == true }

    /**
     * Called when the raw log has taken more room on the phone (a session's folder made, a segment closed), under this
     * logger's lock in the frame path: the receiver only notes that the storage limit wants checking ([SavedLogs]).
     */
    @Volatile internal var onRawLogGrew: () -> Unit = {}

    /** Puts the raw log's test seams back. */
    internal fun resetRawLogSeams() {
        rawLogLimits = RawLogStore.Limits(); rawLogFreeBytes = { it.usableSpace }; rawLogOpenFile = { java.io.FileOutputStream(it) }
    }

    /** Bytes of raw-log text written so far this session, before compression. */
    val slcanTextBytes: Long   get() = synchronized(lock) { rawLog?.counts?.textBytes ?: 0L }

    /**
     * Number of SLCAN lines recorded so far this session: lines since dropped at the size cap included, and the request
     * lines held in memory until the first frame.
     */
    val slcanLineCount: Long   get() = synchronized(lock) { rawLog?.counts?.let { it.linesWritten + it.linesHeld } ?: 0L }

    val sessionDurationMs: Long
        get() = if (sessionStartMs > 0) System.currentTimeMillis() - sessionStartMs else 0L

    // ── Session lifecycle ────────────────────────────────────────────────────

    /**
     * Reset and begin a new diagnostic session.
     *
     * @param logDir  If provided, the session's raw log is kept under it ([RawLogStore], in "rawlog/").
     *                Pass [android.content.Context.filesDir] resolved to a "diagnostics" sub-folder
     *                from the calling service.
     */
    /**
     * Starts a diagnostic session and returns its token. [adapterStatusReason] is the session's initial adapter-status
     * state (Bluetooth: [AdapterStatusRecord.BLUETOOTH]) — set together with the session, so no window exists in which an
     * older connection's status could show (#233).
     */
    fun sessionStart(
        host: String, port: Int, prefs: UserPrefs?, logDir: File? = null, transport: String = "",
        adapterStatusReason: String = AdapterStatusRecord.NO_REQUEST,
        /** The event log's session header (#252); null starts no event log (tests that don't read one). */
        eventHeader: EventLog.Header? = null,
    ): Long {
        val token: Long
        val carried: List<String>
        val safeHost = LogText.sanitize(host)            // goes into the summary, JSON, SLCAN header and share text (#263)
        val safeTransport = LogText.sanitize(transport)
        synchronized(lock) {
            // Why the last link stopped survives this wipe, one hop (#212); a first session's events have no session to be relative to
            val hadSession = sessionStartMs > 0
            carried = CARRIED_EVENT_TYPES.mapNotNull { type ->
                sessionEventsDeque.lastOrNull { it.type == type }?.let { ev ->
                    "$type +${if (hadSession) "${ev.relMs}ms" else "?"} ${ev.message}"
                }
            }

            // Close any previous raw log
            rawLog?.close(relativeMs())
            rawLog = null
            knownVin = null
            snapshotResponses.clear()
            f190CfBytesLeft.clear()
            vinFramesMaskedPage = 0L
            vinFramesMaskedContent = 0L
            knownSensorIds = IntArray(0)
            tpmsCfNext.clear()
            tpmsIdPartial.clear()
            tpmsFramesMaskedPage = 0L
            tpmsFramesMaskedContent = 0L
            frames398Masked = 0L
            captureSpans.clear(); captureSpansDropped = 0; captureTimeouts = 0; captureLateInWindow = 0; captureLateAfterWindow = 0

            sessionStartMs = sessionClock()
            sessionHost = safeHost
            sessionPort = port
            sessionTransport = safeTransport
            sessionPrefs = prefs
            isOpenRsFirmware = false
            firmwareVersion = "WiCAN stock"
            token = ++sessionToken
            adapterStatus = AdapterStatusRecord.NotRequested(adapterStatusReason)
            lastVehicleState = null
            linkDown = false
            frameInventory.clear()
            decodeTraceDeque.clear()
            sessionEventsDeque.clear()
            fpsTimelineDeque.clear()
            probeSessionsList.clear()
            lastSampleTimeMs.clear()
            dtcScans.newSession()      // a new session starts with no scan; older scans can't publish into it
            nrcSnapshot = emptyMap()   // NRC suppression is per connection (#216)
            nrcUnattributedTotal = 0
            linkIntegrityLive = LinkIntegrity()
            connectionAttempts = 0; attemptMtuTrace = null
            // UI timing (#421): every counter starts at this connection's start
            mainThreadLag.reset(); frameTimes.reset(); linkLockWait.reset(); uiSampler.reset()
            bleDeliveryEarlier = null; attemptBleDelivery = null
            uiTimingCounting = true
            didInventoryLive.clear(); didInventoryOverflow = 0
            replyCount.reset()
            traceDropped = 0L; eventsDropped = 0L; fpsDropped = 0L; probeSessionsDropped = 0L; inventoryNotListed = 0L

            // Option C: the raw log. Its folder is made by the first received frame (RawLogStore)
            if (logDir != null) {
                File(logDir, "session_slcan.log").delete()   // the one-file log of earlier builds
                val transportLabel = if (safeTransport.isNotEmpty()) " ($safeTransport)" else ""
                rawLog = RawLogStore(
                    root = File(logDir, RawLogStore.DIR),
                    headerLines = listOf(
                        "# openRS_ SLCAN log — $safeHost:$port$transportLabel",
                        "# Session started: ${System.currentTimeMillis()} ms epoch",
                        // The request form sits inside the Format line: a header line starting "# TX " would read as a request (#209)
                        "# Format: (relative_seconds) can0 ID#DATA; the app's requests: # TX (relative_seconds) can0 ID#DATA <result>",
                        "# A frame's time is when its line was read from the link; a request's is taken before its write",
                        "# Lines are in the order they were logged, not in time order: order by the time",
                        "# A frame refused as shorter than its ID's decoder reads: # RX (relative_seconds) can0 ID#DATA $RX_REFUSED_SHORT",
                        "# Read by can-utils' canplayer and log2asc, which skip the # lines",
                        "# Snapshot (59 04) consecutive frame data bytes read 00",
                        "# VIN-bearing frames keep ID, length, time and mux; their data bytes read 00",
                        "# TPMS sensor IDs (BCM DIDs 0x280B, 0x280F-0x2812, and a known ID in any frame) and 0x398's last six bytes read 00 too",
                    ),
                    limits = rawLogLimits,
                    freeBytes = rawLogFreeBytes,
                    openFile = rawLogOpenFile,
                    onEvent = { relMs, text -> addEventLocked(SessionEvent(relMs, "SLCAN", text)) },   // called under the lock
                    onGrew = { onRawLogGrew() },                                                         // under the lock too: it only asks
                )
            }
        }
        // Outside the lock: starting the event log's file can wait a moment for its writer. Its lines' `t` is this session's clock
        CommandLog.newSession()
        EventLog.sessionStart(logDir, sessionStartMs, eventHeader)
        event("SESSION", "Started — $safeHost:$port")
        carried.forEach { event(EVENT_LINK_PREV, it) }
        return token
    }

    fun sessionEnd() {
        linkDown = true
        event("SESSION", "Ended after ${formatDuration(sessionDurationMs)}")
        CommandLog.closeSession()
        synchronized(lock) {
            rawLog?.close(relativeMs())
            uiTimingCounting = false   // #421: no frames counted between sessions; the counts stay for the export
        }
    }

    /**
     * Flush the raw log to disk without closing it.
     * Safe to call mid-session (e.g. when user exports diagnostics mid-drive).
     */
    fun flushSlcan() {
        synchronized(lock) { rawLog?.flush(relativeMs()) }
    }

    // ── Logging methods ──────────────────────────────────────────────────────

    fun event(type: String, msg: String) {
        synchronized(lock) {
            addEventLocked(SessionEvent(relativeMs(), type, msg))
        }
    }

    /**
     * An event that happened at [wallMs] (System.currentTimeMillis) and is written now: an observer's note is stamped
     * when the driver asked for it, not when the text was saved. It takes its place in time order among the events
     * already logged. A moment before this session started reads as the session's start (0).
     */
    fun eventAt(type: String, msg: String, wallMs: Long) {
        synchronized(lock) {
            val relMs = (wallMs - sessionStartMs).coerceAtLeast(0L).coerceAtMost(relativeMs())
            var i = sessionEventsDeque.size
            while (i > 0 && sessionEventsDeque[i - 1].relMs > relMs) i--
            addEventLocked(SessionEvent(relMs, type, msg), at = i)
        }
    }

    /** Must be called within [synchronized](lock). */
    private fun addEventLocked(ev: SessionEvent, at: Int = sessionEventsDeque.size) {
        sessionEventsDeque.add(at, ev)
        while (sessionEventsDeque.size > MAX_EVENTS) {
            sessionEventsDeque.removeFirst()
            eventsDropped++
        }
    }

    /** The ID's inventory row, or null once [MAX_INVENTORY_IDS] are listed (counted). Within [synchronized](lock). */
    private fun inventoryRowLocked(canId: Int): FrameInfo? {
        frameInventory[canId]?.let { return it }
        if (frameInventory.size >= MAX_INVENTORY_IDS) {
            inventoryNotListed++
            return null
        }
        return FrameInfo().also { frameInventory[canId] = it }
    }

    /** Records a frame-rate sample with the app's memory beside it (#510); [heap] is read outside the lock. */
    fun fps(value: Double, heap: HeapSample? = HeapSample.read()) {
        synchronized(lock) {
            val ui = if (sessionStartMs > 0) uiSampler.take(mainThreadLag.read(), frameTimes.read(), settledPage, tripMapCreated) else null
            fpsTimelineDeque.addLast(FpsPoint(relativeMs(), value, heap, ui))
            while (fpsTimelineDeque.size > MAX_FPS_POINTS) {
                fpsTimelineDeque.removeFirst()
                fpsDropped++
            }
        }
    }

    /**
     * Called after a successful decode.
     * Logs to: frame inventory (with Option B enrichment) + decode trace + SLCAN file (Option C).
     */
    /**
     * Which of a frame's data bytes can hold the VIN (#260), as a bit per byte; 0 for an ordinary frame, which is nearly all of them.
     * One choke point for the raw log, the inventory and the trace:
     *  - pages, known before the VIN is: 0x40A mux C1 from byte 2; 0x405 (no decoder, real captures, one car) page 10 from byte 5, pages 11 and 12
     *    from byte 1. Other 0x405 pages held no VIN bytes in those captures; what they do hold is unknown, and they stay;
     *  - a DID 0xF190 reply on a module ID, with any consecutive frames that follow it;
     *  - once the VIN is decoded, [VIN_RUN_MIN] or more consecutive bytes of it in any other frame, for another car's layout. That can mask an
     *    unrelated frame, so it has its own count. Three bytes collide too easily; a test measures that.
     * The same point masks the TPMS sensor IDs (#562): the ID bytes of a BCM sensor-ID reply ([TPMS_ID_DIDS], single frame, or first
     * frame and the consecutive frame that completes the ID), and any 4 bytes equal to a known ID in any other frame; and 0x398's last
     * [TEXT_398_BYTES] bytes (#527). Each has its own count.
     */
    private fun vinBytes(canId: Int, d: ByteArray): Int {
        if (d.isEmpty()) return 0
        val b0 = d[0].toInt() and 0xFF
        // A 59 04 first frame holds only service, DTC and status. Keep PCI and timing on every
        // continuation until a new first frame, even after a timeout or a broken sequence.
        if (canId in 0x700..0x7FF) synchronized(lock) {
            when (b0 and 0xF0) {
                0x10 -> if (d.size >= 4 && d[2].toInt() == 0x59 && d[3].toInt() == 4) {
                    snapshotResponses.add(canId)
                } else snapshotResponses.remove(canId)
                0x20 -> if (canId in snapshotResponses) return fromByte(1, d.size)
                else -> Unit
            }
        }
        val page = when {
            canId == CanDecoder.ID_VIN_MUX && b0 == 0xC1 -> fromByte(2, d.size)
            canId == ID_VIN_MUX_2 && b0 == 0x10 -> fromByte(5, d.size)
            canId == ID_VIN_MUX_2 && (b0 == 0x11 || b0 == 0x12) -> fromByte(1, d.size)
            canId in 0x700..0x7FF -> f190Bytes(canId, d, b0)
            else -> 0
        }
        val tpms = if (canId == com.openrs.dash.can.ObdConstants.BCM_RESPONSE_ID) tpmsIdBytes(canId, d, b0) else 0
        val text = if (canId == ID_TEXT_398) fromByte((d.size - TEXT_398_BYTES).coerceAtLeast(0), d.size) else 0
        if (page != 0 || tpms != 0 || text != 0) {
            synchronized(lock) {
                if (page != 0) vinFramesMaskedPage++
                if (tpms != 0) tpmsFramesMaskedPage++
                if (text != 0) frames398Masked++
            }
            return page or tpms or text
        }
        val run = vinRunBytes(d)
        val ids = sensorIdBytes(d)
        if (run != 0 || ids != 0) synchronized(lock) { if (run != 0) vinFramesMaskedContent++; if (ids != 0) tpmsFramesMaskedContent++ }
        return run or ids
    }

    private fun fromByte(first: Int, size: Int): Int = if (first >= size) 0 else ((1 shl size) - 1) and ((1 shl first) - 1).inv()

    /** SF `0N 62 F1 90 …`, FF `1L LL 62 F1 90 …`, then the CFs that FF announced. Any other FF on that ID ends the count. */
    private fun f190Bytes(canId: Int, d: ByteArray, b0: Int): Int = synchronized(lock) {
        fun u(i: Int) = d[i].toInt() and 0xFF
        when (b0 and 0xF0) {
            0x00 -> if (d.size > 4 && u(1) == 0x62 && u(2) == 0xF1 && u(3) == 0x90) fromByte(4, d.size) else 0
            0x10 -> if (d.size >= 5 && u(2) == 0x62 && u(3) == 0xF1 && u(4) == 0x90) {
                f190CfBytesLeft[canId] = (((b0 and 0x0F) shl 8) or u(1)) - (d.size - 2)
                fromByte(5, d.size)
            } else { f190CfBytesLeft.remove(canId); 0 }
            0x20 -> {
                val left = f190CfBytesLeft[canId] ?: 0
                if (left > 0) { f190CfBytesLeft[canId] = left - (d.size - 1); fromByte(1, d.size) } else 0
            }
            else -> 0
        }
    }

    private fun vinRunBytes(d: ByteArray): Int {
        val vin = knownVin ?: return 0
        var bits = 0
        var o = 0
        while (o <= d.size - VIN_RUN_MIN) {
            var best = 0
            for (v in vin.indices) {
                var k = 0
                while (o + k < d.size && v + k < vin.size && d[o + k] == vin[v + k]) k++
                if (k > best) best = k
            }
            if (best >= VIN_RUN_MIN) { for (i in o until o + best) bits = bits or (1 shl i); o += best } else o++
        }
        return bits
    }

    /**
     * The sensor-ID bytes of a BCM TPMS reply (#562). SF `0N 62 28 0F ID ID ID ID`: frame bytes 4..7. FF `1L LL 62 28 0B ID ID ID`:
     * bytes 5..7, and the consecutive frame after it carries the ID's last byte (its byte 1). Any other FF on that ID ends the wait.
     * The ID is masked whatever it is, a sensor the BCM has not mapped included; the bytes are also learned for the content layer.
     */
    private fun tpmsIdBytes(canId: Int, d: ByteArray, b0: Int): Int = synchronized(lock) {
        fun u(i: Int) = d[i].toInt() and 0xFF
        /** The frame bytes from [from] to the end that hold payload indices [TPMS_ID_FIRST]..[TPMS_ID_LAST], for payload index [p0] at byte [from]. */
        fun idBits(from: Int, p0: Int): Int {
            var bits = 0
            for (f in from until d.size) if (p0 + f - from in TPMS_ID_FIRST..TPMS_ID_LAST) bits = bits or (1 shl f)
            return bits
        }
        when (b0 and 0xF0) {
            0x00 -> if (d.size > 4 && u(1) == 0x62 && ((u(2) shl 8) or u(3)) in TPMS_ID_DIDS) {
                if (d.size >= 8) learnSensorIdLocked(d.copyOfRange(4, 8))
                idBits(1, 0)
            } else 0
            0x10 -> if (d.size >= 5 && u(2) == 0x62 && ((u(3) shl 8) or u(4)) in TPMS_ID_DIDS) {
                tpmsCfNext[canId] = d.size - 2                       // payload bytes the FF carried = the next CF's first index
                tpmsIdPartial[canId] = d.copyOfRange(5, d.size)
                idBits(2, 0)
            } else { tpmsCfNext.remove(canId); tpmsIdPartial.remove(canId); 0 }
            0x20 -> {
                val start = tpmsCfNext[canId] ?: return@synchronized 0
                val bits = idBits(1, start)
                val next = start + d.size - 1
                if (next > TPMS_ID_LAST) {
                    tpmsCfNext.remove(canId)
                    val head = tpmsIdPartial.remove(canId)
                    if (head != null) {
                        val id = head + d.copyOfRange(1, d.size)
                        if (id.size >= 4) learnSensorIdLocked(id.copyOfRange(0, 4))
                    }
                } else {
                    tpmsCfNext[canId] = next
                    tpmsIdPartial[canId] = (tpmsIdPartial[canId] ?: ByteArray(0)) + d.copyOfRange(1, d.size)
                }
                bits
            }
            else -> 0
        }
    }

    /** Adds a 4-byte sensor ID to the content layer's list (#562). Within [synchronized](lock). */
    private fun learnSensorIdLocked(b: ByteArray) = learnSensorIdLocked(
        ((b[0].toInt() and 0xFF) shl 24) or ((b[1].toInt() and 0xFF) shl 16) or ((b[2].toInt() and 0xFF) shl 8) or (b[3].toInt() and 0xFF))

    private fun learnSensorIdLocked(id: Int) {
        val ids = knownSensorIds
        if (id in TPMS_ID_PLACEHOLDERS || ids.contains(id) || ids.size >= MAX_KNOWN_SENSOR_IDS) return
        knownSensorIds = ids + id
    }

    /** The sensor IDs the app holds (VehicleState keeps -1 until a position is read): learned like a logged reply's. */
    private fun learnSensorIds(s: VehicleState) {
        val held = longArrayOf(s.tpmsSensorIdLF, s.tpmsSensorIdRF, s.tpmsSensorIdRR, s.tpmsSensorIdLR)
        fun isNew(id: Long, ids: IntArray) = id in 0L..0xFFFFFFFFL && id.toInt() !in TPMS_ID_PLACEHOLDERS && id.toInt() !in ids &&
            ids.size < MAX_KNOWN_SENSOR_IDS
        if (held.none { isNew(it, knownSensorIds) }) return                         // the usual case: nothing new, no lock
        synchronized(lock) { held.forEach { if (isNew(it, knownSensorIds)) learnSensorIdLocked(it.toInt()) } }
    }

    /** Content layer for sensor IDs (#562): any 4 consecutive bytes equal to a known ID, in any frame. */
    private fun sensorIdBytes(d: ByteArray): Int {
        val ids = knownSensorIds
        if (ids.isEmpty() || d.size < 4) return 0
        var bits = 0
        var o = 0
        while (o <= d.size - 4) {
            val w = ((d[o].toInt() and 0xFF) shl 24) or ((d[o + 1].toInt() and 0xFF) shl 16) or ((d[o + 2].toInt() and 0xFF) shl 8) or (d[o + 3].toInt() and 0xFF)
            if (w in ids) { bits = bits or (0xF shl o); o += 4 } else o++
        }
        return bits
    }

    /** "C1 02 ** ** ** ** ** **": the rest still says which page arrived and how long it was. */
    private fun ByteArray.maskedSpacedHex(bits: Int) = indices.joinToString(" ") { i -> if (bits and (1 shl i) != 0) "**" else "%02X".format(this[i]) }

    /** The raw log keeps candump's fields, so a masked byte reads 00. */
    private fun ByteArray.maskedCompactHex(bits: Int) = copyOf().also { c -> for (i in c.indices) if (bits and (1 shl i) != 0) c[i] = 0 }.toCompactHex()

    /**
     * Returns the frame's data as the raw log holds it: compact hex, a masked byte reading 00.
     * [atRelMs] is the frame's time in the raw log, the trace and the inventory's samples: the session time its line was
     * read from the link ([sessionRelMs] there, #767). The frame reaches this call later, through the connection's
     * buffer and the readings' update, and "now" would be the time it was logged. Defaults to now for a caller that
     * logs as it reads.
     */
    fun logFrame(
        canId: Int,
        rawData: ByteArray,
        newState: VehicleState,
        decoded: String,
        issue: String?,
        atRelMs: Long = relativeMs(),
    ): String {
        // Pre-compute hex + SLCAN line outside lock — no allocations under contention
        if (newState.vin.isNotEmpty()) knownVin = newState.vin.toByteArray(Charsets.US_ASCII)
        learnSensorIds(newState)
        val vin        = vinBytes(canId, rawData)
        val rawHex     = if (vin != 0) rawData.maskedSpacedHex(vin) else rawData.toSpacedHex()
        val compactHex = if (vin != 0) rawData.maskedCompactHex(vin) else rawData.toCompactHex()
        val idHex      = "0x%03X".format(canId)
        val relMs      = atRelMs.coerceAtLeast(0L)
        val slcanLine  = buildSlcanLine(relMs, canId, compactHex)

        synchronized(lock) {
            // ── Option B: enriched frame inventory ───────────────────────────
            inventoryRowLocked(canId)?.let { info ->
                info.totalReceived++
                info.lastSeenMs = System.currentTimeMillis()
                if (info.firstRawHex.isEmpty()) info.firstRawHex = rawHex
                if (!info.hasChanged && rawHex != info.firstRawHex) info.hasChanged = true
                info.lastRawHex  = rawHex
                info.lastDecoded = decoded
                if (issue != null) info.validationIssues += issue

                // Periodic sample: one snapshot per ID every SAMPLE_INTERVAL_MS
                val lastSample = lastSampleTimeMs[canId] ?: 0L
                if (relMs - lastSample >= SAMPLE_INTERVAL_MS) {
                    info.periodicSamples.addLast(PeriodicSample(relMs, rawHex))
                    while (info.periodicSamples.size > MAX_SAMPLES_PER_ID) info.periodicSamples.removeFirst()
                    lastSampleTimeMs[canId] = relMs
                }
            }

            // ── Rolling decode trace ─────────────────────────────────────────
            decodeTraceDeque.addLast(TraceEvent(relMs, idHex, rawHex, decoded, issue))
            while (decodeTraceDeque.size > MAX_TRACE) {
                decodeTraceDeque.removeFirst()
                traceDropped++
            }

            lastVehicleState = if (linkDown && newState.isConnected) newState.copy(isConnected = false) else newState

            // ── Option C: SLCAN raw log ──────────────────────────────────────
            writePreformattedSlcanLine(relMs, slcanLine, received = true)
        }
        return compactHex
    }

    /**
     * Called for CAN IDs with no decoder (unknown/unimplemented).
     * Updates inventory count and writes SLCAN line; no decode trace entry.
     */
    fun logUnknownFrame(canId: Int, rawData: ByteArray, atRelMs: Long = relativeMs()) {   // [atRelMs]: see [logFrame]
        // Pre-compute hex + SLCAN line outside lock
        val vin        = vinBytes(canId, rawData)
        val rawHex     = if (vin != 0) rawData.maskedSpacedHex(vin) else rawData.toSpacedHex()
        val compactHex = if (vin != 0) rawData.maskedCompactHex(vin) else rawData.toCompactHex()
        val relMs      = atRelMs.coerceAtLeast(0L)
        val slcanLine  = buildSlcanLine(relMs, canId, compactHex)

        synchronized(lock) {
            inventoryRowLocked(canId)?.let { info ->
                info.totalReceived++
                info.lastSeenMs = System.currentTimeMillis()
                if (info.firstRawHex.isEmpty()) info.firstRawHex = rawHex
                if (!info.hasChanged && rawHex != info.firstRawHex) info.hasChanged = true
                info.lastRawHex = rawHex

                // Periodic sample for unknown frames too
                val lastSample = lastSampleTimeMs[canId] ?: 0L
                if (relMs - lastSample >= SAMPLE_INTERVAL_MS) {
                    info.periodicSamples.addLast(PeriodicSample(relMs, rawHex))
                    while (info.periodicSamples.size > MAX_SAMPLES_PER_ID) info.periodicSamples.removeFirst()
                    lastSampleTimeMs[canId] = relMs
                }
            }

            writePreformattedSlcanLine(relMs, slcanLine, received = true)
        }
    }

    /**
     * Log an OBD response frame to the SLCAN raw log, and count it as a Mode 22 reply (#514).
     * OBD responses (0x7E8, 0x72E, 0x70B, etc.) are consumed before reaching
     * processCanFrame, so this ensures they still appear in the SLCAN export.
     */
    fun logObdFrame(canId: Int, rawData: ByteArray, atRelMs: Long = relativeMs()) {       // [atRelMs]: see [logFrame]
        val vin        = vinBytes(canId, rawData)
        val compactHex = if (vin != 0) rawData.maskedCompactHex(vin) else rawData.toCompactHex()
        val relMs      = atRelMs.coerceAtLeast(0L)
        val slcanLine  = buildSlcanLine(relMs, canId, compactHex)
        synchronized(lock) {
            replyCount.reply(canId, rawData, relMs)   // #514: every module reply passes here once
            writePreformattedSlcanLine(relMs, slcanLine, received = true)
        }
    }

    /** What a refused short frame's line ends with ([logRefusedShortFrame]). */
    const val RX_REFUSED_SHORT = "refusedShort"

    /**
     * A well-formed frame the frame loop refused as shorter than its ID's decoder reads (#551): one `# RX` comment line in
     * the raw log with its bytes, so a reader can tell a spliced line from a frame the car sent short (#767). It was
     * counted with the refused frame lines and is in no inventory, trace or decode. A comment, so candump's readers
     * skip it; the bytes go through the same masks as a frame's. [atRelMs]: when its line was read.
     */
    fun logRefusedShortFrame(canId: Int, rawData: ByteArray, atRelMs: Long) {
        val vin = vinBytes(canId, rawData)
        val relMs = atRelMs.coerceAtLeast(0L)
        val body = buildSlcanLine(relMs, canId, if (vin != 0) rawData.maskedCompactHex(vin) else rawData.toCompactHex()).trimEnd('\n')
        synchronized(lock) { writePreformattedSlcanLine(relMs, "# RX $body $RX_REFUSED_SHORT\n", received = false) }
    }

    /** The session clock now, for a request's line: taken BEFORE its write (#209, QA's T1), as the ledger stamps it. */
    fun txStamp(): Long = relativeMs()

    /**
     * A frame the app wrote (#209; the DTC scan's since #215): a `# TX` comment line in the SLCAN log, on the replies'
     * clock, with [stampMs] taken before the write ([txStamp]) and the write's [result] in the link-integrity counters' own
     * words ([WRITE_SENT] …; a failed write is logged too). Being a comment, candump's readers skip it (can-utils'
     * canplayer and log2asc skip any line not starting with "("). Written when the result is known, so the file can hold a
     * reply before the request line that is earlier than it: a reader orders by the time field.
     * Only a CAN frame (`t<id><dlc><data>\r`) is a TX line: the SLCAN init, `OPENRS?` and `AT+FRS` lines never are. The
     * data goes through the VIN mask's content layer (#260) like any frame; no request carries the VIN.
     */
    fun logTxLine(slcanFrame: String, stampMs: Long, result: String) {   // no defaults: the time before the write and the result are always the caller's
        val body = requestBody(slcanFrame, stampMs) ?: return
        synchronized(lock) {
            replyCount.request(slcanFrame, stampMs, result, relativeMs())   // #514: Mode 22 reads only, before the cap or a write failure
            writePreformattedSlcanLine(stampMs, "# TX $body $result\n", received = false)
        }
    }

    /**
     * Request capture (#209 Step B): [slcanFrame]'s request got no answer within [waitedMs]; [stampMs] is when the wait
     * ended. A comment line that does not start with `# TX`, so no reader picks it as a request; the frame goes through the
     * same parse and VIN mask as a TX line.
     */
    fun logCaptureTimeout(slcanFrame: String, stampMs: Long, waitedMs: Long, pending: Boolean) {
        val body = requestBody(slcanFrame, stampMs) ?: return
        val what = if (pending) "response pending, no final answer" else "no answer"   // a 7F 22 78 came (N3)
        synchronized(lock) {
            captureTimeouts++
            writePreformattedSlcanLine(stampMs, "# CAPTURE-TIMEOUT $body $what within $waitedMs ms\n", received = false)
        }
    }

    /** A request frame's candump part (`(time) can0 ID#DATA`), VIN-masked; null for anything but a `t` frame. */
    private fun requestBody(slcanFrame: String, stampMs: Long): String? {
        val f = slcanFrame.trimEnd('\r')
        if (f.length < 5 || f[0] != 't') return null
        val id = f.substring(1, 4).toIntOrNull(16) ?: return null
        val hex = f.substring(5)
        if (hex.length % 2 != 0 || hex.any { Character.digit(it, 16) < 0 }) return null
        val data = ByteArray(hex.length / 2) { ((Character.digit(hex[2 * it], 16) shl 4) or Character.digit(hex[2 * it + 1], 16)).toByte() }
        val vin = vinRunBytes(data)
        val ids = sensorIdBytes(data)
        if (vin != 0 || ids != 0) synchronized(lock) { if (vin != 0) vinFramesMaskedContent++; if (ids != 0) tpmsFramesMaskedContent++ }
        val run = vin or ids
        return buildSlcanLine(stampMs, id, if (run != 0) data.maskedCompactHex(run) else data.toCompactHex()).trimEnd('\n')
    }

    // ── Request capture record (#209 Step B) ─────────────────────────────────
    /** One stretch of request capture, session-relative ms: on at [onMs], off at [offMs] (null: still on) for [offReason]. */
    data class CaptureSpan(val onMs: Long, val offMs: Long?, val offReason: String?)
    /** The session's request capture record for the export: spans (capped), spans not kept, answers that timed out. */
    class RequestCaptureRecord(val spans: List<CaptureSpan>, val spansDropped: Int, val timeouts: Int,
                               val lateInWindow: Int, val lateAfterWindow: Int)
    private val captureSpans = mutableListOf<CaptureSpan>()     // guarded by lock; cleared by sessionStart
    private var captureSpansDropped = 0
    private var captureTimeouts = 0
    private var captureLateInWindow = 0
    private var captureLateAfterWindow = 0

    /**
     * A late PCM answer under request capture (#209, the spec review's C1): [inWindow] = an answer inside the late-answer
     * window after a timed-out request (that request's); false = a positive reply after the window for a DID that timed
     * out and is not the one being waited for.
     */
    fun countCaptureLate(inWindow: Boolean) = synchronized(lock) { if (inWindow) captureLateInWindow++ else captureLateAfterWindow++ }
    private const val MAX_CAPTURE_SPANS = 100

    /** Request capture went [on] or off for [reason]: a session event, and the span the export reports. */
    fun requestCaptureChanged(on: Boolean, reason: String) = synchronized(lock) {
        val relMs = relativeMs()
        if (on) {
            if (captureSpans.size < MAX_CAPTURE_SPANS) captureSpans += CaptureSpan(relMs, null, null) else captureSpansDropped++
        } else {
            val i = captureSpans.indexOfLast { it.offMs == null }
            if (i >= 0) captureSpans[i] = captureSpans[i].copy(offMs = relMs, offReason = reason)
        }
        addEventLocked(SessionEvent(relMs, EVENT_REQUEST_CAPTURE,
            if (on) "Request capture on: PCM requests one at a time, up to ${com.openrs.dash.can.RequestCapture.WAIT_MS} ms per answer"
            else "Request capture off: $reason"))
    }

    /**
     * Build a candump-format line outside the lock to keep hot-path holds short. Always `.` decimals (candump). The time
     * has no width (#403): a reader that splits on spaces (SavvyCAN's loader) needs `(12.345)` as one token. An ID above
     * 0x7FF is an extended one and is written with candump's eight digits; three digits would read as a standard ID's
     * form with too many digits.
     */
    internal fun buildSlcanLine(relMs: Long, canId: Int, compactHex: String): String {
        val seconds = relMs / 1000.0
        return (if (canId > 0x7FF) "(%.3f) can0 %08X#%s\n" else "(%.3f) can0 %03X#%s\n").format(java.util.Locale.ROOT, seconds, canId, compactHex)
    }

    /**
     * Write a pre-formatted candump line to the raw log. Must be called within [synchronized](lock).
     * [received]: a frame from the car, which is what starts a session's log on disk; the app's own lines do not.
     */
    private fun writePreformattedSlcanLine(relMs: Long, line: String, received: Boolean) {
        rawLog?.write(relMs, line, received)
    }

    // ── DID Probe results ────────────────────────────────────────────────────

    const val WRITE_SENT = "sent"
    const val WRITE_POSSIBLY_DELIVERED = "possiblyDelivered"
    const val WRITE_NOT_SENT = "notSent"
    const val WRITE_UNCERTAIN = "deliveryUnknown"
    const val WRITE_OTHER_FAILURE = "otherFailure"

    const val PROBE_COMPLETE = "COMPLETE"
    const val PROBE_STOPPED = "STOPPED"
    const val PROBE_FAILED = "FAILED"

    /** A 0xF190 reply's bytes are the VIN (#260): the export says the DID answered and how long, not what. The screen keeps its own list. */
    private fun ProbeResult.vinMasked() =
        if (did == 0xF190 && status != "NRC" && status != PROBE_NRC_AMBIGUOUS) copy(responseHex = responseHex.replace(Regex("[0-9A-Fa-f]{2}"), "00")) else this

    /** A BCM sensor-ID reply's bytes are the ID, or 3 of its 4 bytes for 0x280B's first frame (#562): masked like 0xF190's. */
    private fun ProbeResult.sensorIdMasked(responseId: Int) =
        if (responseId == com.openrs.dash.can.ObdConstants.BCM_RESPONSE_ID && did in TPMS_ID_DIDS && status != "NRC" && status != PROBE_NRC_AMBIGUOUS)
            copy(responseHex = responseHex.replace(Regex("[0-9A-Fa-f]{2}"), "00")) else this

    /**
     * The content layer for a stored reply on any DID: the same run rules as a frame, VIN and known sensor IDs (#562). The frame itself is
     * already counted, so this adds no count.
     */
    private fun ProbeResult.vinRunMasked(): ProbeResult {
        if (!PROBE_HEX.matches(responseHex)) return this
        val tokens = responseHex.split(' ')
        val bytes = ByteArray(tokens.size) { tokens[it].toInt(16).toByte() }
        val bits = vinRunBytes(bytes) or sensorIdBytes(bytes)
        if (bits == 0) return this
        return copy(responseHex = tokens.indices.joinToString(" ") { i -> if (bits and (1 shl i) != 0) "00" else tokens[i] })
    }
    private val PROBE_HEX = Regex("[0-9A-Fa-f]{2}( [0-9A-Fa-f]{2}){0,30}")

    /** A FAILED session logs no event here — the scan's own failure event names the DID and the reason. */
    fun recordProbeSession(
        module: String,
        requestId: Int,
        responseId: Int,
        results: List<ProbeResult>,
        outcome: String = PROBE_COMPLETE,
        planned: Int = results.size,
    ) {
        synchronized(lock) {
            probeSessionsList.add(
                ProbeSession(relativeMs(), module, requestId, responseId, results.map { it.vinMasked().sensorIdMasked(responseId) }, outcome, planned)
            )
            // removeAt(0), not removeFirst(): on a MutableList that compiles to java.util.List.removeFirst
            // (API 35+) and throws NoSuchMethodError on Android 9–14 (#196 lint NewApi)
            while (probeSessionsList.size > MAX_PROBE_SESSIONS) {
                probeSessionsList.removeAt(0)
                probeSessionsDropped++
            }
        }
        val found = results.count { it.status == "FOUND" }
        when (outcome) {
            PROBE_COMPLETE -> event("PROBE", "$module scan complete: ${results.size} probed, $found found")
            PROBE_STOPPED -> event("PROBE", "$module scan stopped: ${results.size} of $planned probed, $found found")
        }
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    /**
     * The wall clock behind the session clock ([relativeMs], so every raw-log time). Production never sets it; tests that
     * must tell a time taken before a write from one taken after it (#209, QA's T1) set a virtual clock, and restore it.
     */
    @androidx.annotation.VisibleForTesting(otherwise = androidx.annotation.VisibleForTesting.PRIVATE)
    @Volatile internal var sessionClock: () -> Long = System::currentTimeMillis

    private fun relativeMs() = (sessionClock() - sessionStartMs).coerceAtLeast(0L)
    /** Now on the session clock, in ms: the time base the raw log and the event log share. */
    fun sessionRelMs(): Long = relativeMs()

    fun formatDuration(ms: Long): String {
        val s = ms / 1000
        return "%02d:%02d:%02d".format(s / 3600, (s % 3600) / 60, s % 60)
    }
}

/**
 * Where this session's adapter status came from (#233). Only [Fetched] carries fields; the others say why there are none,
 * so an export never shows a status from another session, transport or adapter — and never a substitute version.
 */
/** This session's adapter-status record and session start, read once per export (#233). */
data class AdapterStatusSnapshot(val record: AdapterStatusRecord, val sessionStartMs: Long) {
    val deviceStatus: DeviceStatus? get() = (record as? AdapterStatusRecord.Fetched)?.status
}

sealed interface AdapterStatusRecord {
    /** Not requested in this session — [reason] says why (Bluetooth: the status page is read over Wi-Fi only). */
    data class NotRequested(val reason: String) : AdapterStatusRecord
    /** Requested over Wi-Fi, no answer yet. */
    data object Requested : AdapterStatusRecord
    /** Read from `/check_status` over Wi-Fi in this session at [atMs]. */
    data class Fetched(val status: DeviceStatus, val atMs: Long) : AdapterStatusRecord
    /** The Wi-Fi request failed or the reply couldn't be read. */
    data object Failed : AdapterStatusRecord

    companion object {
        const val NO_REQUEST = "no status request in this session"
        const val BLUETOOTH = "Bluetooth session — the adapter status page (/check_status) is read over Wi-Fi only"
    }
}
