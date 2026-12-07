package com.openrs.dash.diagnostics

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * The raw CAN log on the phone: the lines [DiagnosticLogger] writes (received frames and the app's `# TX` requests),
 * compressed while they are recorded and kept for the newest sessions.
 *
 * Why not one text file with a line cap: a car sends about 1,500 frames a second over Bluetooth and 2,000 over Wi-Fi,
 * so a cap of 2,000,000 lines was reached after about 20 minutes and the rest of the drive was not recorded, while a
 * three-hour drive as plain text is 600 to 800 MB. The same lines gzipped are about a seventh of that.
 *
 * On disk, under `<diagnostics>/rawlog/`:
 *
 *     s<n>/head.txt                    the session's header lines, as text
 *     s<n>/<seq>_<startMs>.gz          one segment: a whole gzip stream of whole lines; <startMs> is the session-clock
 *                                      time of its first line
 *     next                             the next session number
 *
 * Rules:
 *  - a session's folder is made by its first received frame, so a connection that never heard the car keeps nothing
 *    and pushes no earlier session out (the app starts a connection by itself whenever it is opened); the app's own
 *    request lines from before that frame are held in memory, the newest [HELD_LINES] of them, and written with it
 *    (an export made before any frame holds them too: [pendingText]);
 *  - the open segment is flushed about every [Limits.flushMs] (a sync flush: everything written so far can be read
 *    back even if the process dies), and closed after [Limits.segmentBytes] or [Limits.segmentMs];
 *  - a session holds at most [Limits.sessionBytes] compressed; past that its oldest segments are deleted, so the end of
 *    a drive is always kept;
 *  - below [Limits.freeFloorBytes] of free space nothing is written until there is room again, and the gap is marked in
 *    the log;
 *  - how many sessions stay, and for how long, is not decided here: [LogStorage] applies the user's "Keep logs for"
 *    and "Storage limit" to every saved log, and [onGrew] tells it when this one has taken more room.
 *
 * Every instance method runs under [DiagnosticLogger]'s lock. The companion's reading functions take no lock: they
 * list the folder and read files, which a writer only appends to or deletes whole.
 */
internal class RawLogStore(
    private val root: File,
    private val headerLines: List<String>,
    private val limits: Limits = Limits(),
    private val freeBytes: (File) -> Long = { it.usableSpace },
    /** Opens a segment's file for writing. Tests pass a stream that fails. */
    private val openFile: (File) -> OutputStream = { FileOutputStream(it) },
    /** A session event worth a line in the session log ([DiagnosticLogger]'s `SLCAN` events). */
    private val onEvent: (relMs: Long, text: String) -> Unit = { _, _ -> },
    /** The session's folder was made, or a segment was closed: the logs take more room than at the last call. Must not block. */
    private val onGrew: () -> Unit = {},
) {
    data class Limits(
        val sessionBytes: Long = 300L * 1024 * 1024,
        val segmentBytes: Long = 4L * 1024 * 1024,
        val segmentMs: Long = 5 * 60_000L,
        val flushMs: Long = 1_000L,
        val freeFloorBytes: Long = 1024L * 1024 * 1024,
        val floorCheckMs: Long = 10_000L,
    )

    /** What this session's raw log does not hold, for LOG LIMITS. */
    data class Counts(
        val linesWritten: Long = 0,
        /** Bytes of text written (before compression), dropped lines included. */
        val textBytes: Long = 0,
        /** Lines in segments deleted at the session's size cap: the oldest ones. */
        val capDroppedLines: Long = 0,
        /** The session-clock time the kept log starts at once the cap has dropped segments; -1 = nothing dropped. */
        val startsAtMs: Long = -1,
        /** Lines not written while the phone was under the free-space floor. */
        val lowSpaceLines: Long = 0,
        val writeFailed: Boolean = false,
        /** Request lines from before the first received frame that are held in memory now (0 once a frame has come). */
        val linesHeld: Int = 0,
        /** Older request lines from before the first received frame that were not kept: only the newest [HELD_LINES] are. */
        val heldDropped: Long = 0,
    )

    private class Segment(val file: File, val startMs: Long) { var lines = 0L; var bytes = 0L }

    /** Counts the compressed bytes that have left the gzip stream. */
    private class Counting(private val out: OutputStream) : OutputStream() {
        var count = 0L
        override fun write(b: Int) { out.write(b); count++ }
        override fun write(b: ByteArray, off: Int, len: Int) { out.write(b, off, len); count += len }
        override fun flush() = out.flush()
        override fun close() = out.close()
    }

    private var sessionDir: File? = null
    private val segments = ArrayDeque<Segment>()          // this session's, oldest first; the last one is open
    private var sessionBytes = 0L                         // closed segments
    private var gzip: GZIPOutputStream? = null
    private var counting: Counting? = null
    private var nextSeq = 1
    private var lastFlushMs = 0L
    private var lastFloorCheckMs = Long.MIN_VALUE
    private var paused = false
    private var pausedAtMs = 0L
    private var pausedLines = 0L
    private var closed = false
    private val held = ArrayDeque<String>()               // request lines from before the first received frame, newest last
    private var heldDropped = 0L

    private var linesWritten = 0L
    private var lastLineMs = 0L
    private var textBytes = 0L
    private var capDroppedLines = 0L
    private var startsAtMs = -1L
    private var lowSpaceLines = 0L
    private var writeFailed = false

    /** Nothing is being written now because the phone is under the free-space floor. */
    val isPaused: Boolean get() = paused && !closed

    /** This session's folder once it has one: what [LogStorage] must never delete while the session runs. */
    val dir: File? get() = sessionDir

    /** The session has ended: nothing more is written. */
    val isClosed: Boolean get() = closed

    val counts: Counts get() = Counts(linesWritten, textBytes, capDroppedLines, startsAtMs, lowSpaceLines, writeFailed, held.size, heldDropped)

    /** The session-clock time of the latest line written: where "the last 15 minutes" of an export count back from. */
    val endMs: Long get() = lastLineMs

    /** This session's folder once a frame has been received; null before, and for a session that recorded nothing. */
    val session: Session? get() = sessionDir?.let { read(it, current = true) }

    /** Before the first received frame: the header and the request lines held so far, as the log would begin. */
    val pendingText: String get() = if (sessionDir != null) "" else (headerLines.joinToString("") { "$it\n" } + heldNote() + held.joinToString(""))

    /** The line that says older request lines were not kept, or nothing. */
    private fun heldNote(): String =
        if (heldDropped == 0L) "" else "# RAW LOG: $heldDropped earlier request line(s) from before the first received frame were not kept\n"

    /**
     * Appends one line (it ends with its own line end). [relMs] is the session clock's time of the line; [received]
     * says it is a frame from the car, not a line of the app's own.
     */
    fun write(relMs: Long, line: String, received: Boolean) {
        if (closed || writeFailed) return
        try {
            if (sessionDir == null && !received) {
                if (held.size >= HELD_LINES) { held.removeFirst(); heldDropped++ }
                held.addLast(line)
                return
            }
            // The session clock follows the phone's, which can be set back: a time well before the last check or flush
            // must not put the next one off. "Well before": a request line carries a time taken before its write, and a
            // frame line the time its line was read (#767), so either is often a little earlier than the lines around
            // it, and that is no clock change. A frame is behind by what the connection's buffer holds, far under
            // CLOCK_BACK_MS unless the app itself stood still that long, and then the cost is a few early flushes
            if (lastFloorCheckMs == Long.MIN_VALUE || relMs - lastFloorCheckMs >= limits.floorCheckMs || relMs < lastFloorCheckMs - CLOCK_BACK_MS) checkFloor(relMs)
            if (paused) { pausedLines++; lowSpaceLines++; return }
            val out = gzip ?: openSegment(relMs)
            if (held.isNotEmpty()) {
                if (heldDropped > 0) out.write(heldNote().toByteArray(Charsets.UTF_8))   // a marker: in no line count
                for (h in held) put(out, h)
                held.clear()
            }
            put(out, line)
            if (relMs > lastLineMs) lastLineMs = relMs
            if (relMs - lastFlushMs >= limits.flushMs || relMs < lastFlushMs - CLOCK_BACK_MS) {
                out.flush()
                lastFlushMs = relMs
                val seg = segments.last()
                seg.bytes = counting?.count ?: 0L
                if (seg.bytes >= limits.segmentBytes || relMs - seg.startMs >= limits.segmentMs) { closeSegment(); enforceCap(relMs) }
            }
        } catch (e: Exception) {
            failed(relMs, e)
        }
    }

    private fun put(out: OutputStream, line: String) {
        val bytes = line.toByteArray(Charsets.UTF_8)
        out.write(bytes)
        segments.last().lines++
        linesWritten++
        textBytes += bytes.size
    }

    /** Everything written so far can be read back from the files after this. */
    fun flush(relMs: Long) {
        if (closed || writeFailed) return
        try { gzip?.flush(); segments.lastOrNull()?.takeIf { gzip != null }?.let { it.bytes = counting?.count ?: 0L } }
        catch (e: Exception) { failed(relMs, e) }
    }

    fun close(relMs: Long) {
        if (closed) return
        closed = true
        try { closeSegment() } catch (e: Exception) { failed(relMs, e) }
    }

    // ── Writing ──────────────────────────────────────────────────────────────

    private fun checkFloor(relMs: Long) {
        lastFloorCheckMs = relMs
        val low = freeBytes(root.existingParent()) < limits.freeFloorBytes
        if (low && !paused) {
            paused = true; pausedAtMs = relMs; pausedLines = 0L
            gzip?.flush()
            onEvent(relMs, "SLCAN log paused: phone storage under ${limits.freeFloorBytes / MIB} MB free")
        } else if (!low && paused) {
            paused = false
            onEvent(relMs, "SLCAN log resumed: $pausedLines line(s) not written while storage was low")
            val out = gzip ?: openSegment(relMs)
            out.write("# RAW LOG PAUSED from ${seconds(pausedAtMs)} to ${seconds(relMs)} s: phone storage low, $pausedLines line(s) not written\n"
                .toByteArray(Charsets.UTF_8))
        }
    }

    private fun openSegment(relMs: Long): GZIPOutputStream {
        val dir = sessionDir ?: newSession().also { sessionDir = it }
        // Never negative: the session clock follows the phone's, and a clock set back past the session's start gives a
        // negative time; the name and the "starts at" time of a kept log are read as a time from the session's start
        val start = relMs.coerceAtLeast(0L)
        val seg = Segment(File(dir, "%06d_%d$SEGMENT_SUFFIX".format(java.util.Locale.ROOT, nextSeq++, start)), start)
        val count = Counting(openFile(seg.file))
        val out = GZIPOutputStream(count, GZIP_BUFFER, true)
        segments.addLast(seg); counting = count; gzip = out
        lastFlushMs = relMs
        return out
    }

    private fun closeSegment() {
        val out = gzip ?: return
        gzip = null; counting = null
        val seg = segments.last()
        try { out.finish() } finally { out.close() }
        seg.bytes = seg.file.length()
        sessionBytes += seg.bytes
        onGrew()
    }

    /** Past the session's allowance the oldest segments go, never the newest: the end of a drive is what is kept. */
    private fun enforceCap(relMs: Long) {
        var dropped = false
        while (sessionBytes > limits.sessionBytes && segments.size > 1) {
            val old = segments.removeFirst()
            old.file.delete()
            sessionBytes -= old.bytes
            capDroppedLines += old.lines
            startsAtMs = segments.first().startMs
            dropped = true
        }
        if (dropped) onEvent(relMs, "SLCAN log size cap reached (${limits.sessionBytes / MIB} MB): the oldest lines were dropped, the log now starts at ${seconds(startsAtMs)} s")
    }

    private fun newSession(): File {
        root.mkdirs()
        val dir = File(root, "$SESSION_PREFIX${nextNumber(root)}")
        dir.mkdirs()
        File(dir, HEAD_FILE).writeText(headerLines.joinToString("") { "$it\n" }, Charsets.UTF_8)
        onGrew()
        return dir
    }

    private fun failed(relMs: Long, e: Exception) {
        if (writeFailed) return
        writeFailed = true
        try { gzip?.close() } catch (_: Exception) { }
        gzip = null; counting = null
        onEvent(relMs, "SLCAN write failed: ${LogText.sanitizeReason(e)}")
    }

    // ── Reading (no lock) ────────────────────────────────────────────────────

    /** One segment on disk. */
    class SegmentFile(val file: File, val seq: Int, val startMs: Long, val bytes: Long)

    /** One kept session: its folder, number and segments, oldest first. [bytes] is what it takes on the phone. */
    class Session(val number: Int, val dir: File, val segments: List<SegmentFile>, val current: Boolean) {
        val bytes: Long get() = segments.sumOf { it.bytes }
        /** Segments were deleted at the size cap: the kept log starts at this session-clock time; null = it is whole. */
        val startsAtMs: Long? get() = segments.firstOrNull()?.takeIf { it.seq > 1 }?.startMs
        /** The segments that hold lines from [fromMs] on: the one [fromMs] falls in, and every later one. */
        fun since(fromMs: Long): List<SegmentFile> {
            val first = segments.indexOfLast { it.startMs <= fromMs }.coerceAtLeast(0)
            return segments.drop(first)
        }
        /**
         * When the session began on the phone's clock, as its header says (`# Session started: <ms> ms epoch`); null
         * when the header is missing or reads otherwise. For telling the user which session this is, nothing else.
         */
        val startedAtMs: Long? by lazy {
            try {
                File(dir, HEAD_FILE).useLines { lines ->
                    lines.take(HEAD_LINES_READ).firstNotNullOfOrNull { STARTED_LINE.find(it)?.groupValues?.get(1)?.toLongOrNull() }
                }
            } catch (_: IOException) { null }
        }
        /** The phone-clock time of its last write: its newest segment's. 0 with no segment. */
        val lastWriteMs: Long get() = segments.maxOfOrNull { it.file.lastModified() } ?: 0L
    }

    /** What [copy] wrote. [cutLines]: lines left out because a segment ended inside them (the process died mid-write). */
    data class Copied(val lines: Long, val cutLines: Int, val segmentsUnreadable: Int)

    companion object {
        const val DIR = "rawlog"
        private const val SESSION_PREFIX = "s"
        private const val HEAD_FILE = "head.txt"
        private const val SEGMENT_SUFFIX = ".gz"
        private const val HEAD_LINES_READ = 8
        private val STARTED_LINE = Regex("""^# Session started: (\d+) ms epoch""")
        private const val COUNTER_FILE = "next"
        private const val GZIP_BUFFER = 16 * 1024
        private const val COPY_BUFFER = 64 * 1024
        private const val MIB = 1024L * 1024
        private const val NEWLINE = '\n'.code.toByte()
        /** Request lines kept in memory before the first received frame: the newest ones (a silent car is polled for as long as the link is up). */
        const val HELD_LINES = 512
        /** A line this much earlier than the last flush or free-space check means the phone's clock was set back. */
        private const val CLOCK_BACK_MS = 5_000L

        private fun seconds(ms: Long): String = "%.3f".format(java.util.Locale.ROOT, ms / 1000.0)

        /** A folder that exists to ask the free space of: [this], or its nearest parent that has been made. */
        private fun File.existingParent(): File {
            var f: File? = this
            while (f != null && !f.exists()) f = f.parentFile
            return f ?: this
        }

        private fun sessionDirs(root: File): List<Pair<Int, File>> =
            (root.listFiles { f -> f.isDirectory && f.name.startsWith(SESSION_PREFIX) } ?: emptyArray())
                .mapNotNull { d -> d.name.removePrefix(SESSION_PREFIX).toIntOrNull()?.let { it to d } }
                .sortedBy { it.first }

        private fun read(dir: File, current: Boolean): Session? {
            val n = dir.name.removePrefix(SESSION_PREFIX).toIntOrNull() ?: return null
            val segs = (dir.listFiles { f -> f.name.endsWith(SEGMENT_SUFFIX) } ?: emptyArray()).mapNotNull { f ->
                val parts = f.name.removeSuffix(SEGMENT_SUFFIX).split('_')
                val seq = parts.getOrNull(0)?.toIntOrNull() ?: return@mapNotNull null
                val start = parts.getOrNull(1)?.toLongOrNull() ?: return@mapNotNull null
                SegmentFile(f, seq, start, f.length())
            }.sortedBy { it.seq }
            return Session(n, dir, segs, current)
        }

        /** The kept sessions under [root], oldest first. [currentDir]: the running session's folder, if it has one. */
        fun sessions(root: File, currentDir: File? = null): List<Session> =
            sessionDirs(root).mapNotNull { (_, d) -> read(d, current = d == currentDir) }

        /** One past the last number given, kept in a small file so that deleting every session doesn't restart it. */
        private fun nextNumber(root: File): Int {
            val counter = File(root, COUNTER_FILE)
            val stored = try { counter.readText().trim().toIntOrNull() } catch (_: Exception) { null }
            val n = maxOf(stored ?: 1, (sessionDirs(root).lastOrNull()?.first ?: 0) + 1)
            try { counter.writeText((n + 1).toString()) } catch (_: Exception) { }
            return n
        }

        /**
         * Writes [session]'s log to [out] as text: its header, a line saying where the kept log starts when the size
         * cap dropped its beginning or [fromMs] cuts it, then the lines of every segment from [fromMs] on (whole
         * segments: the first one may start earlier). Whole lines only: a segment that ends inside a line, or whose
         * gzip stream stops early (the process died), gives every line before that point. A segment deleted since the
         * listing is skipped. When lines were left out that way (other than the line a running session is writing at
         * this moment), the log ends with a `# RAW LOG:` line that says how many.
         */
        fun copy(session: Session, out: OutputStream, fromMs: Long = Long.MIN_VALUE): Copied {
            try { File(session.dir, HEAD_FILE).inputStream().use { it.copyTo(out) } } catch (_: IOException) { }
            val chosen = session.since(fromMs)
            val first = chosen.firstOrNull()
            if (first != null && (first.seq > 1 || first !== session.segments.first())) {
                val why = if (session.startsAtMs != null && first === session.segments.first()) "earlier lines were dropped at the size cap"
                          else "earlier lines are on the phone and not in this export"
                out.write("# RAW LOG STARTS AT ${seconds(first.startMs)} s: $why\n".toByteArray(Charsets.UTF_8))
            }
            var lines = 0L; var cut = 0; var unreadable = 0
            var cutNoted = 0                               // cut lines other than the one a running session is writing now
            val buf = ByteArray(COPY_BUFFER)
            for ((index, seg) in chosen.withIndex()) {
                val input: InputStream = try { seg.file.inputStream() } catch (_: IOException) { unreadable++; continue }
                var tail = 0                               // bytes of an unfinished line at the start of buf
                var skipping = false                       // inside a run longer than the buffer: dropped up to its line end
                val cutBefore = cut
                input.use { raw ->
                    try {
                        val gz = GZIPInputStream(raw, COPY_BUFFER)
                        while (true) {
                            val n = gz.read(buf, tail, buf.size - tail)
                            if (n < 0) break
                            val end = tail + n
                            var from = 0                   // where the bytes to write begin
                            if (skipping) {
                                val nl = (0 until end).firstOrNull { buf[it] == NEWLINE }
                                if (nl == null) { tail = 0; continue }
                                skipping = false; from = nl + 1
                            }
                            var lastNl = -1
                            for (i in maxOf(tail, from) until end) if (buf[i] == NEWLINE) { lastNl = i; lines++ }
                            if (lastNl >= 0) {
                                out.write(buf, from, lastNl + 1 - from)
                                System.arraycopy(buf, lastNl + 1, buf, 0, end - lastNl - 1)
                                tail = end - lastNl - 1
                            } else if (from > 0) {
                                System.arraycopy(buf, from, buf, 0, end - from)
                                tail = end - from
                            } else {
                                tail = end
                                // No line of the log is this long: not its own text. The whole run is left out, to its line end
                                if (tail == buf.size) { tail = 0; cut++; skipping = true }
                            }
                        }
                    } catch (_: IOException) {
                        // The stream stops early (no gzip trailer: the process died, or the segment is still being
                        // written): everything flushed before that has been read
                    }
                }
                if (tail > 0) cut++
                val beingWritten = session.current && index == chosen.lastIndex
                if (!beingWritten) cutNoted += cut - cutBefore
            }
            // In the log itself, where its reader is: lines that are missing from the middle or the end of what was kept
            if (cutNoted > 0 || unreadable > 0)
                out.write("# RAW LOG: $cutNoted line(s) cut short were left out, $unreadable segment(s) could not be read\n".toByteArray(Charsets.UTF_8))
            return Copied(lines, cut, unreadable)
        }
    }
}
