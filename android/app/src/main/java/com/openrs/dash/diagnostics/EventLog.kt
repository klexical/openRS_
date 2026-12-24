package com.openrs.dash.diagnostics

import com.openrs.dash.data.CarPosition
import com.openrs.dash.demo.DemoMode
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.io.RandomAccessFile
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * The event log (#252): one JSON line per thing that happened in a connection's session — a control of the car changed,
 * the app sent a command, the adapter answered — in a file of its own per session, so an export can be checked by a
 * script instead of by decoding the raw CAN log.
 *
 * File: `<diagnostics>/events/session_<n>.jsonl`. The first line is the session's header (schema [SCHEMA], the session's
 * running number, its start as a clock time, the build, the adapter kind, the link kind, the phone); every later line
 * starts `{"t":<seconds since the session started>,"seq":<n>,"k":"<kind>"` and ends, while a drive is being recorded,
 * with the recorder's position (`"pos":[lat,lon]`, always the last field, so an export without the drive can cut it).
 * `t` is on [DiagnosticLogger]'s session clock, the raw log's own, so a line can be set beside the frames around it.
 *
 * Rules a new line follows:
 *  - never a VIN, a MAC, a device or network name or a TPMS sensor ID; a frame's bytes only as the raw log holds them
 *    (what [DiagnosticLogger.logFrame] returns, after its masking); text from outside the app goes through
 *    [LogText.sanitize] first;
 *  - nothing is written in demo mode ([DemoMode.isActive]): a simulated session is never stored;
 *  - [emit] never blocks and never throws. Lines go through a fixed queue to one writer thread; a full queue drops the
 *    line and counts it ([Counts.queueDropped]), so a stalled disk costs events and never a CAN frame;
 *  - every limit is counted and exported ([Counts], LOG LIMITS): [MAX_SESSION_BYTES] per session (the last
 *    [RESERVED_BYTES] are kept for [RESERVED_KINDS]), and on the phone the newest [MAX_SESSIONS] sessions,
 *    [MAX_TOTAL_BYTES] in all, pruned oldest first when a session starts. How long a session is kept is the user's
 *    "Keep logs for" setting, applied with the other saved logs by [LogStorage].
 */
object EventLog {
    const val SCHEMA = "openrs.events/1"
    /** Sub-folder of the diagnostics folder: nothing else lists or deletes it. */
    const val DIR = "events"
    const val MAX_SESSION_BYTES = 20L * 1024 * 1024
    const val RESERVED_BYTES = 2L * 1024 * 1024
    const val MAX_SESSIONS = 20
    const val MAX_TOTAL_BYTES = 50L * 1024 * 1024
    const val QUEUE_LINES = 256
    /** Kinds that keep writing into the reserved end of a session's allowance. */
    val RESERVED_KINDS = setOf("change", "cmd.sent", "cmd.reply", "cmd.result", "session.end", "limit")

    private const val PREFIX = "session_"
    private const val SUFFIX = ".jsonl"
    private const val COUNTER_FILE = "next"
    private const val CONTROL_WAIT_MS = 2_000L
    /**
     * How long a session's start or end waits for room in the queue. They run on the connection's own path, so a
     * writer stalled behind a full queue costs the session its event log ([Counts.writeFailed]) and never the connection
     * two seconds.
     */
    private const val SESSION_WAIT_MS = 250L

    /** What a session's log no longer holds; reset when a session starts. */
    data class Counts(val queueDropped: Long = 0, val capDropped: Long = 0, val writeFailed: Boolean = false)

    /** One kept session, as the export copies it: [bytes] is the file's length when it was listed (whole lines only). */
    data class SessionFile(val number: Int, val file: File, val bytes: Long, val current: Boolean)

    /**
     * What the session's first line says beside its number and start: the phone's offset from UTC in minutes, the build,
     * the adapter kind and the link kind (never a name or an address), the Android API level and the phone's make and
     * model.
     */
    data class Header(val utcOffsetMin: Int, val app: String, val adapter: String, val link: String, val android: Int, val phone: String)

    private sealed interface Msg
    private class Line(val text: String, val reserved: Boolean) : Msg
    private class Start(val dir: File, val startedAtMs: Long, val header: Header, val session: Int, val number: CompletableFuture<Int>) : Msg
    private object End : Msg
    private class Barrier(val done: CountDownLatch) : Msg
    private class Clear(val dir: File, val done: CountDownLatch) : Msg

    private val queue = ArrayBlockingQueue<Msg>(QUEUE_LINES)
    private val lock = Any()
    @Volatile private var open = false
    /** Counts the sessions started: the writer gives up only the session a failed write belongs to. */
    @Volatile private var session = 0
    private var seq = 0L                                   // guarded by lock
    // A drive can START before its first logged connection. Reserve that file's number so the lower
    // edge survives reconnects too. Only the writer assigns a number, and never under this lock.
    private var nextFile = CompletableFuture<Int>()
    private var fileNumber = nextFile

    /** Queue order is (file number, sequence). The writer assigns file numbers asynchronously. */
    internal class PositionMark(val file: CompletableFuture<Int>, val seq: Long)
    @Volatile private var owner: PositionMark? = null

    class PositionCutoff internal constructor(private val start: PositionMark, private val end: PositionMark) {
        internal fun includes(number: Int, line: String): Boolean {
            val last = end.file.getNow(0)
            val first = start.file.getNow(0)
            if (first == 0 || number !in first..last) return false
            val seq = sequence(line)
            return seq > 0 && (number > first || seq > start.seq) && (number < last || seq <= end.seq)
        }

        private fun sequence(line: String) =
            line.substringAfter(",\"seq\":", "").substringBefore(',').toLongOrNull() ?: 0L
    }

    internal fun positionStart() = synchronized(lock) { PositionMark(fileNumber, seq).also { owner = it } }

    internal fun positionCutoff(start: PositionMark) = synchronized(lock) {
        PositionCutoff(start, PositionMark(fileNumber, seq))
    }
    private val queueDropped = AtomicLong()
    private val capDropped = AtomicLong()
    @Volatile private var writeFailed = false
    @Volatile private var thread: Thread? = null
    /** The file the writer has open, for [LogStorage]: the running session's log is never deleted. */
    @Volatile internal var runningFile: File? = null; private set

    /** The recorder's current position while a drive is being recorded, else null. Set once by the app. */
    @Volatile internal var position: () -> CarPosition.LoggedFix? = { null }

    // Private log only. The marker immediately precedes pos and is never copied into a ZIP.
    private const val OWNER = ",\"_drive\":\""
    private const val POS = ",\"pos\":["
    private fun ownerField(key: CarPosition.Owner) = OWNER + key.driveId + ":" + key.startTime + "\""

    internal class PositionScope(
        val owner: CarPosition.Owner, val span: LongRange, val cutoff: PositionCutoff? = null,
        points: List<com.openrs.dash.data.DrivePointEntity>? = null,
    ) {
        val marker = ownerField(owner)
        // Old logs can contain a dot whose point write failed or was skipped. Match the
        // precision actually written by emit(), without copying private owner markers.
        private val locations by lazy {
            points?.mapTo(HashSet()) { coordinate(it.lat) + "," + coordinate(it.lng) }
        }
        fun includes(lat: Double?, lng: Double?) = lat != null && lng != null &&
            contains(coordinate(lat) + "," + coordinate(lng))
        fun contains(location: String) = locations?.contains(location) != false
    }
    /** Seconds-since-session clock: the raw log's. */
    @Volatile internal var relMs: () -> Long = { DiagnosticLogger.sessionRelMs() }
    @Volatile internal var wallClock: () -> Long = System::currentTimeMillis
    /** Runs on the writer thread before each file write. Tests stall the writer here; production leaves it empty. */
    @Volatile internal var beforeWrite: () -> Unit = {}

    val counts: Counts get() = Counts(queueDropped.get(), capDropped.get(), writeFailed)
    val isOpen: Boolean get() = open

    // ── Session lifecycle (called by DiagnosticLogger) ───────────────────────

    /**
     * Starts a session's file under [diagnosticsDir]. [startedAtMs] is the clock time of the session clock's zero, so a
     * line's clock time is that plus its `t`. No folder or no header (tests, a caller with nothing to say), or demo
     * mode, starts none.
     */
    fun sessionStart(diagnosticsDir: File?, startedAtMs: Long, header: Header?) {
        open = false
        val enabled = diagnosticsDir != null && header != null && !DemoMode.isActive
        val number: CompletableFuture<Int>
        val mine = synchronized(lock) {
            number = nextFile
            fileNumber = number
            if (enabled) nextFile = CompletableFuture()
            seq = 0L
            ++session
        }
        queueDropped.set(0); capDropped.set(0); writeFailed = false
        if (!enabled) return
        ensureThread()
        if (control(Start(File(diagnosticsDir, DIR), startedAtMs, header, mine, number), SESSION_WAIT_MS)) open = true
        else writeFailed = true   // the writer is stalled behind a full queue: this session has no event log, and the export says so
    }

    fun sessionEnd() {
        if (!open) return
        emit("session.end") {}
        open = false
        control(End, SESSION_WAIT_MS)   // not taken: the next session's start closes the file
    }

    /** Writes everything queued so far to disk; false when the writer didn't get there in time. */
    fun flush(timeoutMs: Long = CONTROL_WAIT_MS): Boolean {
        if (thread == null) return true
        val done = CountDownLatch(1)
        if (!control(Barrier(done))) return false
        return done.await(timeoutMs, TimeUnit.MILLISECONDS)
    }

    /** Deletes every kept session under [diagnosticsDir], the running one included; the session counter is kept. */
    fun clearSaved(diagnosticsDir: File): Boolean {
        open = false
        ensureThread()
        val done = CountDownLatch(1)
        if (!control(Clear(File(diagnosticsDir, DIR), done))) return false
        return done.await(CONTROL_WAIT_MS, TimeUnit.MILLISECONDS)
    }

    // ── Writing a line ───────────────────────────────────────────────────────

    /** Builds one line's fields in order. Values are numbers, booleans or quoted text, never nested objects. */
    class Fields internal constructor(private val sb: StringBuilder) {
        fun put(key: String, value: String?) = apply { sb.append(",\"").append(key).append("\":").append(if (value == null) "null" else JSONObject.quote(value)) }
        fun put(key: String, value: Long) = apply { sb.append(",\"").append(key).append("\":").append(value) }
        fun put(key: String, value: Boolean) = apply { sb.append(",\"").append(key).append("\":").append(value) }
    }

    /**
     * Queues one line of [kind]. Never blocks, never throws; a line with no session open, or in demo mode, is not
     * written. Returns the line's `t` in ms, for a caller that times a later line from this one.
     */
    fun emit(kind: String, fields: Fields.() -> Unit): Long {
        val t = relMs()
        if (!open || DemoMode.isActive) return t
        try {
            val sb = StringBuilder(96)
            val atLookup = owner
            val pos = position()
            synchronized(lock) {
                // seq is given in queue order, so a gap in the file is a dropped line and nothing else
                sb.append("{\"t\":").append(seconds(t)).append(",\"seq\":").append(++seq).append(",\"k\":\"").append(kind).append('"')
                Fields(sb).fields()
                // The fix lookup must stay outside this lock. Another START may have won in between.
                if (pos != null && atLookup === owner) {
                    sb.append(ownerField(pos.owner)).append(POS)
                        .append(coordinate(pos.lat)).append(',').append(coordinate(pos.lng)).append(']')
                }
                sb.append("}\n")
                if (!queue.offer(Line(sb.toString(), kind in RESERVED_KINDS))) queueDropped.incrementAndGet()
            }
        } catch (_: Exception) {
            queueDropped.incrementAndGet()   // a logging failure never reaches the caller
        }
        return t
    }

    internal fun seconds(ms: Long): String = String.format(Locale.ROOT, "%d.%03d", ms / 1000, ms % 1000)
    private fun coordinate(v: Double): String = String.format(Locale.ROOT, "%.6f", v)

    /** A control message waits for room for a moment (never on the frame path); events never wait. */
    private fun control(msg: Msg, waitMs: Long = CONTROL_WAIT_MS): Boolean =
        try { queue.offer(msg, waitMs, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { false }

    // ── The writer thread ────────────────────────────────────────────────────

    private fun ensureThread() {
        if (thread != null) return
        synchronized(lock) {
            if (thread != null) return
            thread = Thread({ Writer().run() }, "event-log").apply { isDaemon = true; start() }
        }
    }

    private class Writer {
        // Each write call is one whole line, and a BufferedOutputStream empties its buffer before a write that doesn't
        // fit: the file only ever grows by whole lines (a process killed inside the OS write can still leave a cut one)
        private var out: BufferedOutputStream? = null
        private var written = 0L
        private var capNoted = false
        private var queueDropNoted = 0L
        /** The session whose file is open, or was last. */
        private var writing = 0

        fun run() {
            while (true) {
                val msg = try { queue.take() } catch (_: InterruptedException) { return }
                try {
                    if (msg is Start) { close(); writing = msg.session }
                    when (msg) {
                        is Line -> line(msg)
                        is Start -> start(msg)
                        End -> close()
                        is Barrier -> { out?.flush(); msg.done.countDown() }
                        is Clear -> { close(); sessionFiles(msg.dir).forEach { it.second.delete() }; msg.done.countDown() }
                    }
                    if (queue.isEmpty()) out?.flush()
                } catch (_: Exception) {
                    failed()
                }
            }
        }

        private fun start(m: Start) {
            m.dir.mkdirs()
            prune(m.dir)
            val n = nextNumber(m.dir)
            m.number.complete(n)
            val h = m.header
            val sb = StringBuilder(256)
            sb.append("{\"k\":\"session\",\"schema\":\"").append(SCHEMA).append("\",\"n\":").append(n)
            Fields(sb).put("startedAtMs", m.startedAtMs).put("utcOffsetMin", h.utcOffsetMin.toLong()).put("app", h.app)
                .put("adapter", h.adapter).put("link", h.link).put("android", h.android.toLong()).put("phone", h.phone)
            sb.append("}\n")
            written = 0L; capNoted = false; queueDropNoted = 0L
            val file = File(m.dir, "$PREFIX$n$SUFFIX")
            out = file.outputStream().buffered()
            runningFile = file
            write(sb.toString().toByteArray(Charsets.UTF_8))
        }

        private fun line(m: Line) {
            out ?: return
            // Lines the queue refused since the last note: said with their count as soon as the writer is back (the gap
            // in seq says which lines they were)
            val dropped = queueDropped.get()
            if (dropped > queueDropNoted) { note("queue", dropped - queueDropNoted); queueDropNoted = dropped }
            val bytes = m.text.toByteArray(Charsets.UTF_8)
            val limit = if (m.reserved) MAX_SESSION_BYTES else MAX_SESSION_BYTES - RESERVED_BYTES
            if (written + bytes.size > limit) {
                capDropped.incrementAndGet()
                if (!capNoted) { capNoted = true; note("sessionBytes", 0) }
                return
            }
            write(bytes)
        }

        /** A `limit` line: the writer's own, so it has no `seq` (the gap in `seq` is the lines it speaks of). Never past the cap. */
        private fun note(what: String, dropped: Long) {
            val sb = StringBuilder(64).append("{\"t\":").append(seconds(relMs())).append(",\"k\":\"limit\",\"what\":\"").append(what).append('"')
            if (dropped > 0) sb.append(",\"dropped\":").append(dropped)
            val bytes = sb.append("}\n").toString().toByteArray(Charsets.UTF_8)
            if (written + bytes.size <= MAX_SESSION_BYTES) write(bytes)
        }

        private fun write(line: ByteArray) {
            val w = out ?: return
            beforeWrite()
            w.write(line)
            written += line.size
        }

        private fun close() {
            try { out?.flush(); out?.close() } catch (_: Exception) { writeFailed = true }
            out = null; runningFile = null
        }

        /**
         * A write failed: that session's file is given up, the export says so, and nothing reaches the caller. Only the
         * session the write belonged to: a failure on the last session's queued lines, met after the next session
         * started, leaves the new one open.
         */
        private fun failed() {
            synchronized(lock) { if (writing == session) { writeFailed = true; open = false } }
            try { out?.close() } catch (_: Exception) { }
            out = null; runningFile = null
        }
    }

    // ── Kept sessions ────────────────────────────────────────────────────────

    /** The session files in [dir], oldest first, as (number, file). */
    private fun sessionFiles(dir: File): List<Pair<Int, File>> =
        (dir.listFiles { f -> f.name.startsWith(PREFIX) && f.name.endsWith(SUFFIX) } ?: emptyArray())
            .mapNotNull { f -> f.name.removePrefix(PREFIX).removeSuffix(SUFFIX).toIntOrNull()?.let { it to f } }
            .sortedBy { it.first }

    /** The kept sessions' files under [diagnosticsDir], oldest first. */
    internal fun savedFiles(diagnosticsDir: File): List<File> = sessionFiles(File(diagnosticsDir, DIR)).map { it.second }

    /** Oldest first, until the new session fits: at most [MAX_SESSIONS] with it, [MAX_TOTAL_BYTES] in all. */
    internal fun prune(dir: File) {
        val kept = sessionFiles(dir).toMutableList()
        fun drop(i: Int) { kept.removeAt(i).second.delete() }
        while (kept.size > MAX_SESSIONS - 1) drop(0)
        while (kept.isNotEmpty() && kept.sumOf { it.second.length() } > MAX_TOTAL_BYTES - MAX_SESSION_BYTES) drop(0)
    }

    /** The next session number: one past the last given, kept in a small file so pruning every session doesn't restart it. */
    private fun nextNumber(dir: File): Int {
        val counter = File(dir, COUNTER_FILE)
        val stored = try { counter.readText().trim().toIntOrNull() } catch (_: Exception) { null }
        val n = maxOf(stored ?: 1, (sessionFiles(dir).lastOrNull()?.first ?: 0) + 1)
        try { counter.writeText((n + 1).toString()) } catch (_: Exception) { }
        return n
    }

    /**
     * The kept sessions under [diagnosticsDir] for an export, oldest first, after a [flush]. A file's [SessionFile.bytes]
     * is its length now; [copy] reads no further, so lines the running session adds during the export stay out of it.
     */
    fun sessionsForExport(diagnosticsDir: File): List<SessionFile> {
        flush()
        val files = sessionFiles(File(diagnosticsDir, DIR))
        val newest = files.lastOrNull()?.first
        return files.map { (n, f) -> SessionFile(n, f, f.length(), current = open && n == newest) }
    }

    /**
     * Copies the whole lines within the first [SessionFile.bytes] of a session to [out], one line in memory at a time
     * (#510: an export never holds a log whole). A last line without its line end (the process died inside a write) is
     * left out.
     *
     * A clock span alone cannot prove ownership after a clock correction. Require
     * the selected drive's private marker as well. Older lines keep the observation.
     */
    internal fun copy(session: SessionFile, out: OutputStream, scope: PositionScope?) =
        (open(session) ?: throw java.io.FileNotFoundException("the session's file is gone")).use { copy(session, it, out, scope) }

    /**
     * The session's file, opened for [copy]; null when it has gone since it was listed (a session that started
     * during the export pruned it). An export opens it before it writes the ZIP entry and leaves a missing one out.
     */
    fun open(session: SessionFile): java.io.InputStream? = try { session.file.inputStream() } catch (_: java.io.IOException) { null }

    internal fun copy(
        session: SessionFile, input: java.io.InputStream, out: OutputStream, scope: PositionScope?,
    ) {
        var startedAtMs: Long? = null
        var first = true
        fun write(line: ByteArrayOutputStream) {
            val text = line.toString(Charsets.UTF_8.name())
            val at = startedAtMs?.let { start -> lineMs(text)?.let { start + it } }
            if (first) {
                first = false
                startedAtMs = runCatching { JSONObject(text).getLong("startedAtMs") }.getOrNull()
            }
            val key = text.lastIndexOf(OWNER)
            val pos = text.lastIndexOf(POS)
            val keep = scope != null && key >= 0 && pos == key + scope.marker.length &&
                text.startsWith(scope.marker, key) && at != null && at in scope.span &&
                scope.cutoff?.includes(session.number, text) != false && text.endsWith("]}") &&
                scope.contains(text.substring(pos + POS.length, text.length - 2))
            val exported = if (keep) text.removeRange(key, pos) else withoutPosition(text)
            if (exported === text) line.writeTo(out) else out.write(exported.toByteArray(Charsets.UTF_8))
            out.write('\n'.code)
        }
        run {
            val buf = ByteArray(COPY_BUFFER)
            val line = ByteArrayOutputStream(512)
            var left = session.bytes
            while (left > 0) {
                val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                if (n <= 0) break
                left -= n
                var from = 0
                for (i in 0 until n) {
                    if (buf[i] != NEWLINE) continue
                    line.write(buf, from, i - from)
                    write(line)
                    line.reset()
                    from = i + 1
                }
                line.write(buf, from, n - from)
            }
        }
    }

    private const val COPY_BUFFER = 64 * 1024
    private const val NEWLINE = '\n'.code.toByte()

    /** A line's `t` in milliseconds: every line after the header begins `{"t":<seconds>.<ms>,`. */
    internal fun lineMs(line: String): Long? {
        if (!line.startsWith("{\"t\":")) return null
        val end = line.indexOf(',', 5)
        if (end < 0) return null
        return line.substring(5, end).toBigDecimalOrNull()?.movePointRight(3)?.toLong()
    }

    /** [line] without its trailing `"pos"` field. The field is only ever the last one, and no quoted value can hold `,"pos":[` unescaped. */
    internal fun withoutPosition(line: String): String {
        val at = line.lastIndexOf(OWNER).takeIf { it >= 0 } ?: line.lastIndexOf(POS)
        return if (at < 0) line else line.substring(0, at) + "}"
    }

    /**
     * The index an export carries beside the session files: per session its number, the exported file's name, its start
     * as a clock time, how long it ran, the gap since the session before it ended, the build, the adapter and the link.
     */
    fun indexJson(sessions: List<SessionFile>, nameOf: (SessionFile) -> String): String {
        val root = JSONObject()
        root.put("schema", SCHEMA)
        val arr = org.json.JSONArray()
        var prevEndMs: Long? = null
        for (s in sessions) {
            val head = firstLine(s)?.let { runCatching { JSONObject(it) }.getOrNull() }
            val lengthMs = lastT(s)
            val o = JSONObject()
            o.put("n", s.number)
            o.put("file", nameOf(s))
            o.put("current", s.current)
            o.put("bytes", s.bytes)
            if (lengthMs != null) o.put("lengthS", lengthMs / 1000.0)
            if (head != null) {
                for (k in listOf("startedAtMs", "utcOffsetMin", "app", "adapter", "link", "android", "phone")) if (head.has(k)) o.put(k, head.get(k))
                val started = head.optLong("startedAtMs", 0L)
                if (started > 0L) {
                    prevEndMs?.let { o.put("gapBeforeS", ((started - it).coerceAtLeast(0L)) / 1000.0) }
                    prevEndMs = started + (lengthMs ?: 0L)
                } else prevEndMs = null
            } else prevEndMs = null
            arr.put(o)
        }
        root.put("sessions", arr)
        return root.toString(2)
    }

    private fun firstLine(s: SessionFile): String? = try {
        s.file.bufferedReader(Charsets.UTF_8).use { it.readLine() }
    } catch (_: Exception) { null }

    /** The `t` of the session's last whole line within its exported bytes, in ms; null for a header-only or unreadable file. */
    private fun lastT(s: SessionFile): Long? = try {
        RandomAccessFile(s.file, "r").use { raf ->
            val end = s.bytes.coerceAtMost(raf.length())
            val from = (end - 4096).coerceAtLeast(0L)
            val tail = ByteArray((end - from).toInt())
            raf.seek(from); raf.readFully(tail)
            String(tail, Charsets.UTF_8).trimEnd('\n').substringAfterLast('\n').let { last ->
                Regex("^\\{\"t\":(\\d+)\\.(\\d{3}),").find(last)?.let { it.groupValues[1].toLong() * 1000 + it.groupValues[2].toLong() }
            }
        }
    } catch (_: Exception) { null }
}
