package com.openrs.dash

import com.openrs.dash.data.CarPosition
import com.openrs.dash.diagnostics.EventLog
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.CountDownLatch

/**
 * #252: the event log's file, limits and upkeep, through the production [EventLog] on real files. Made-up times and
 * positions only.
 */
class EventLogTest {
    private val h = EventLogHarness()
    private val owner = CarPosition.Owner(7, EventLogHarness.START)
    @Before fun start() = h.start()
    @After fun end() = h.close()

    private fun copied(s: EventLog.SessionFile, keepPosition: Boolean) = copied(s, if (keepPosition) Long.MIN_VALUE..Long.MAX_VALUE else null)
    private fun copied(s: EventLog.SessionFile, keepPositionMs: LongRange?) =
        ByteArrayOutputStream().also { out ->
            EventLog.copy(s, out, keepPositionMs?.let { EventLog.PositionScope(owner, it) })
        }.toString(Charsets.UTF_8.name()).also { assertFalse("\"_drive\"" in it) }

    @Test fun `a session writes its header, then one line per event in order, on the session clock`() {
        h.nowMs += 1_250
        EventLog.emit("ui") { put("what", "driveMode").put("target", "Sport").put("tap", 1L) }
        h.nowMs += 61_005
        EventLog.emit("change") { put("what", "esc").put("from", null as String?).put("to", "Normal").put("ok", true) }
        assertEquals(listOf(
            EventLogHarness.HEADER_LINE,
            """{"t":1.250,"seq":1,"k":"ui","what":"driveMode","target":"Sport","tap":1}""",
            """{"t":62.255,"seq":2,"k":"change","what":"esc","from":null,"to":"Normal","ok":true}""",
        ), h.lines())
    }

    @Test fun `the end of a session is its last line, and the next session gets the next number`() {
        h.nowMs += 5_000
        h.start()                                   // a new connection: DiagnosticLogger ends nothing itself, the log's file is replaced
        h.nowMs += 1_000
        EventLog.emit("ui") { put("what", "esc") }
        com.openrs.dash.diagnostics.DiagnosticLogger.sessionEnd()
        EventLog.emit("ui") { put("what", "late") }  // no session open: not written
        assertEquals(listOf(EventLogHarness.HEADER_LINE), h.lines(1))
        assertEquals(listOf(
            """{"t":1.000,"seq":1,"k":"ui","what":"esc"}""",
            """{"t":1.000,"seq":2,"k":"session.end"}""",
        ), h.lines(2).drop(1))
        assertEquals(2, JSONObject(h.lines(2).first()).getInt("n"))
    }

    @Test fun `a line carries the position only while there is one, as its last field`() {
        EventLog.position = { CarPosition.LoggedFix(owner, 12.3456789, -98.7654321) }
        EventLog.emit("ui") { put("what", "a") }
        EventLog.position = { null }
        EventLog.emit("ui") { put("what", "b") }
        assertEquals(listOf(
            """{"t":0.000,"seq":1,"k":"ui","what":"a","_drive":"7:1000000000","pos":[12.345679,-98.765432]}""",
            """{"t":0.000,"seq":2,"k":"ui","what":"b"}""",
        ), h.lines().drop(1))
    }

    @Test fun `text is quoted so that no value can end a line or pass for a position`() {
        EventLog.emit("ui") { put("what", "a\"b\nc,\"pos\":[1,2]") }
        val line = h.lines()[1]
        assertEquals("a\"b\nc,\"pos\":[1,2]", JSONObject(line).getString("what"))
        assertEquals("a value is never cut as a position", line, EventLog.withoutPosition(line))
    }

    @Test fun `no session header - no file and no line`() {
        h.start(header = null)
        EventLog.emit("ui") { put("what", "x") }
        assertFalse(EventLog.isOpen)
        assertFalse(h.file(2).exists())
    }

    @Test fun `demo mode - a session starts no file, and a line during demo is not written`() {
        EventLogHarness.inDemoMode {
            h.start()
            EventLog.emit("ui") { put("what", "simulated") }
            assertFalse("a demo session has no event log", h.file(2).exists())
        }
        h.start()                                   // a real session
        EventLogHarness.inDemoMode { EventLog.emit("ui") { put("what", "simulated") } }
        EventLog.emit("ui") { put("what", "real") }
        assertEquals(listOf("""{"t":0.000,"seq":1,"k":"ui","what":"real"}"""), h.lines(2).drop(1))
    }

    @Test fun `a stalled writer costs lines, never time - the drops are counted and marked in the file`() {
        val stalled = CountDownLatch(1)
        val release = CountDownLatch(1)
        h.lines()                                   // session 1's header is on disk: the next write is session 2's
        EventLog.beforeWrite = { stalled.countDown(); release.await() }
        try {
            h.start()                               // session 2: the writer stalls on its header, with the queue empty
            assertTrue(stalled.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val t0 = System.nanoTime()
            repeat(EventLog.QUEUE_LINES + 50) { i -> EventLog.emit("ui") { put("n", (i + 1).toLong()) } }
            val tookMs = (System.nanoTime() - t0) / 1_000_000
            assertTrue("emit waited for the writer: $tookMs ms", tookMs < 500)
            assertEquals(50L, EventLog.counts.queueDropped)
        } finally {
            EventLog.beforeWrite = {}
            release.countDown()
        }
        val lines = h.lines(2).drop(1)
        assertEquals("the lines that fitted the queue, and one note", EventLog.QUEUE_LINES + 1, lines.size)
        val note = JSONObject(lines.single { it.contains("\"k\":\"limit\"") })
        assertEquals("queue", note.getString("what"))
        assertEquals(50, note.getInt("dropped"))
        // seq is given before the queue, so the dropped lines are the gap after the last one written
        assertEquals(EventLog.QUEUE_LINES.toLong(), lines.filter { it.contains("\"k\":\"ui\"") }.maxOf { JSONObject(it).getLong("seq") })
        EventLog.emit("ui") { put("n", 999L) }
        assertEquals("the next line's seq shows the gap", (EventLog.QUEUE_LINES + 51).toLong(), JSONObject(h.lines(2).last()).getLong("seq"))
    }

    /**
     * A session starts on the connection's own path. With the writer stalled and the queue full it gives up after a
     * moment: the connection is not held up, that session has no event log, and LOG LIMITS says so.
     */
    @Test fun `a session start behind a full queue gives up at once and is reported, never a two-second wait`() {
        val stalled = CountDownLatch(1)
        val release = CountDownLatch(1)
        h.lines()
        EventLog.beforeWrite = { stalled.countDown(); release.await() }
        try {
            EventLog.emit("ui") { put("n", 0L) }                       // the writer takes this one and stalls
            assertTrue(stalled.await(5, java.util.concurrent.TimeUnit.SECONDS))
            repeat(EventLog.QUEUE_LINES) { i -> EventLog.emit("ui") { put("n", (i + 1).toLong()) } }   // the queue is full
            val t0 = System.nanoTime()
            h.start()
            val tookMs = (System.nanoTime() - t0) / 1_000_000
            assertTrue("the session's start waited for the writer: $tookMs ms", tookMs < 1_000)
            assertFalse(EventLog.isOpen)
            assertTrue(EventLog.counts.writeFailed)
        } finally {
            EventLog.beforeWrite = {}
            release.countDown()
        }
    }

    /**
     * The last session's lines can still be in the queue when the next session starts. A write of one of them that fails
     * then is the last session's failure: the new session stays open and is not marked failed.
     */
    @Test fun `a failed write of the last session's line leaves the session that started since open`() {
        val stalled = CountDownLatch(1)
        val release = CountDownLatch(1)
        h.lines()
        val fail = java.util.concurrent.atomic.AtomicBoolean(true)
        EventLog.beforeWrite = { if (fail.getAndSet(false)) { stalled.countDown(); release.await(); throw java.io.IOException("made up") } }
        try {
            EventLog.emit("ui") { put("n", 1L) }                       // session 1's line: its write will fail
            assertTrue(stalled.await(5, java.util.concurrent.TimeUnit.SECONDS))
            h.start()                                                  // session 2 starts while that write is pending
        } finally {
            release.countDown()
        }
        EventLog.emit("ui") { put("n", 2L) }
        assertEquals(listOf(2L), h.events(2).map { it.getLong("n") })
        assertTrue(EventLog.isOpen)
        assertFalse(EventLog.counts.writeFailed)
        EventLog.beforeWrite = {}
    }

    @Test fun `past the session's size limit only changes and commands are written, into the reserved end, and every drop is counted`() {
        val filler = "x".repeat(4_000)
        fun fill(kind: String, bytes: Long) {
            var left = bytes
            var n = 0
            while (left > 0) {
                EventLog.emit(kind) { put("x", filler) }
                left -= filler.length
                if (++n % 100 == 0) h.lines().size.let { }   // lets the writer catch up: nothing may be lost to the queue here
            }
            EventLog.flush()
        }
        fill("signal", EventLog.MAX_SESSION_BYTES - EventLog.RESERVED_BYTES + 50_000)
        assertEquals(0L, EventLog.counts.queueDropped)
        val afterOrdinary = h.file(1).length()
        assertTrue("ordinary lines stop before the reserved end: $afterOrdinary",
            afterOrdinary <= EventLog.MAX_SESSION_BYTES - EventLog.RESERVED_BYTES + 100)
        val droppedOrdinary = EventLog.counts.capDropped
        assertTrue("the lines past the limit are counted", droppedOrdinary > 0)

        EventLog.emit("change") { put("what", "driveMode") }
        EventLog.flush()
        assertTrue("a change is still written", h.file(1).length() > afterOrdinary)
        assertEquals(droppedOrdinary, EventLog.counts.capDropped)

        fill("cmd.sent", EventLog.RESERVED_BYTES + 50_000)
        assertTrue("nothing is written past the limit: ${h.file(1).length()}", h.file(1).length() <= EventLog.MAX_SESSION_BYTES + 100)
        assertTrue(EventLog.counts.capDropped > droppedOrdinary)
        val notes = h.file(1).useLines { ls -> ls.filter { it.contains("\"k\":\"limit\"") }.toList() }
        assertEquals("the file says once that it stops being whole", 1, notes.size)
        assertEquals("sessionBytes", JSONObject(notes.single()).getString("what"))
    }

    // ── Upkeep on the phone ──────────────────────────────────────────────────

    private fun kept(dir: File) = dir.listFiles { f -> f.name.endsWith(".jsonl") }.orEmpty().map { it.name }.sorted()
    private fun session(dir: File, n: Int, bytes: Long = 10, ageDays: Long = 0, nowMs: Long): File =
        File(dir, "session_$n.jsonl").also { f ->
            RandomAccessFile(f, "rw").use { it.setLength(bytes) }
            f.setLastModified(nowMs - ageDays * 24 * 60 * 60 * 1000)
        }

    @Test fun `pruning keeps room for the new session - at most 20 sessions with it`() {
        val dir = File(h.dir, "prune-count").also { it.mkdirs() }
        val now = 2_000_000_000_000L
        (1..25).forEach { session(dir, it, nowMs = now) }
        EventLog.prune(dir)
        assertEquals((7..25).map { "session_$it.jsonl" }.sorted(), kept(dir))
    }

    @Test fun `pruning drops the oldest until a full new session fits in the total`() {
        val dir = File(h.dir, "prune-size").also { it.mkdirs() }
        val now = 2_000_000_000_000L
        val mb = 1024L * 1024
        session(dir, 1, 12 * mb, nowMs = now); session(dir, 2, 12 * mb, nowMs = now); session(dir, 3, 12 * mb, nowMs = now)
        EventLog.prune(dir)
        assertEquals("36 MB kept + a 20 MB session would pass 50 MB", listOf("session_2.jsonl", "session_3.jsonl"), kept(dir))
        assertTrue(EventLog.MAX_TOTAL_BYTES >= 24 * mb + EventLog.MAX_SESSION_BYTES)
    }

    @Test fun `clearing deletes every kept session, the running one included, and numbers are never reused`() {
        h.start(); h.start()                        // sessions 2 and 3
        EventLog.emit("ui") { put("what", "x") }
        assertTrue(EventLog.clearSaved(h.dir))
        assertEquals(emptyList<String>(), kept(File(h.dir, EventLog.DIR)))
        assertFalse("the running session's log is closed", EventLog.isOpen)
        h.start()
        assertEquals(4, JSONObject(h.lines(4).single()).getInt("n"))
        assertEquals(listOf("session_4.jsonl"), kept(File(h.dir, EventLog.DIR)))
    }

    // ── What an export copies ────────────────────────────────────────────────

    @Test fun `an export without the drive gets every line without its position`() {
        EventLog.position = { CarPosition.LoggedFix(owner, 1.5, 2.5) }
        EventLog.emit("change") { put("what", "esc").put("to", "Off") }
        val s = EventLog.sessionsForExport(h.dir).single()
        assertTrue(s.current)
        assertEquals(EventLogHarness.HEADER_LINE + "\n" + """{"t":0.000,"seq":1,"k":"change","what":"esc","to":"Off"}""" + "\n", copied(s, keepPosition = false))
        assertTrue(copied(s, keepPosition = true).contains(""","pos":[1.500000,2.500000]}"""))
    }

    @Test fun `a position stays only on a line written inside the drive's span on the clock`() {
        EventLog.position = { CarPosition.LoggedFix(owner, 1.5, 2.5) }
        for (at in listOf(1_000L, 5_000L, 9_000L)) { h.nowMs = EventLogHarness.START + at; EventLog.emit("ui") { put("what", "a") } }
        val s = EventLog.sessionsForExport(h.dir).single()
        val pos = ""","pos":[1.500000,2.500000]}"""
        fun kept(span: LongRange) = copied(s, span).lines().drop(1).filter { it.isNotEmpty() }.map { it.endsWith(pos) }
        assertEquals(listOf(false, true, false), kept(EventLogHarness.START + 2_000..EventLogHarness.START + 8_000))
        assertEquals("both ends belong to the drive", listOf(true, true, false), kept(EventLogHarness.START + 1_000..EventLogHarness.START + 5_000))
        assertEquals("another drive's span keeps none", listOf(false, false, false), kept(EventLogHarness.START + 60_000..EventLogHarness.START + 90_000))
        assertEquals("a drive still being recorded", listOf(false, true, true), kept(EventLogHarness.START + 5_000..Long.MAX_VALUE))
    }

    @Test fun `a session whose start can't be read keeps no position`() {
        val f = File(h.dir, "nohead.jsonl")
        f.writeText("{\"k\":\"session\"}\n{\"t\":1.000,\"seq\":1,\"k\":\"ui\",\"pos\":[1.500000,2.500000]}\n")
        assertEquals("{\"k\":\"session\"}\n{\"t\":1.000,\"seq\":1,\"k\":\"ui\"}\n",
            copied(EventLog.SessionFile(1, f, f.length(), current = false), Long.MIN_VALUE..Long.MAX_VALUE))
    }

    @Test fun `a line's time reads to the millisecond, and a line without one has none`() {
        assertEquals(12_340L, EventLog.lineMs("""{"t":12.340,"seq":4,"k":"ui"}"""))
        assertEquals(7_200_001L, EventLog.lineMs("""{"t":7200.001,"seq":4,"k":"ui"}"""))
        assertEquals(null, EventLog.lineMs("""{"k":"session","n":1}"""))
        assertEquals(null, EventLog.lineMs("""{"t":x,"seq":4}"""))
    }

    @Test fun `a copy longer than its read buffer is the file, line for line`() {
        val f = File(h.dir, "long.jsonl")
        val text = buildString {
            append("{\"k\":\"session\",\"startedAtMs\":1000000000}\n")
            for (i in 1..6_000) append("{\"t\":").append(i).append(".000,\"seq\":").append(i).append(",\"k\":\"ui\",\"what\":\"").append("x".repeat(i % 37)).append("\"}\n")
        }
        f.writeText(text)
        assertTrue(f.length() > 3 * 64 * 1024)
        assertEquals(text, copied(EventLog.SessionFile(1, f, f.length(), current = false), keepPosition = false))
    }

    @Test fun `a copy stops at the listed length and leaves out a line cut by a dead process`() {
        val f = File(h.dir, "cut.jsonl")
        f.writeText("{\"k\":\"session\"}\n{\"t\":1.000,\"seq\":1,\"k\":\"ui\"}\n{\"t\":2.000,\"seq\":2,\"k\":\"u")
        assertEquals("{\"k\":\"session\"}\n{\"t\":1.000,\"seq\":1,\"k\":\"ui\"}\n",
            copied(EventLog.SessionFile(1, f, f.length(), current = false), keepPosition = true))
        assertEquals("lines written after the listing are not in this export", "{\"k\":\"session\"}\n",
            copied(EventLog.SessionFile(1, f, 16, current = false), keepPosition = false))
    }

    @Test fun `the index says for each session when it began, how long it ran and the gap since the one before`() {
        h.nowMs += 12_500
        EventLog.emit("ui") { put("what", "x") }
        h.nowMs += 47_500                           // 60 s after the first session began
        h.start()
        h.nowMs += 3_000
        EventLog.emit("ui") { put("what", "y") }
        val sessions = EventLog.sessionsForExport(h.dir)
        val index = JSONObject(EventLog.indexJson(sessions) { "events_s${it.number}.jsonl" })
        assertEquals("openrs.events/1", index.getString("schema"))
        val (a, b) = index.getJSONArray("sessions").let { it.getJSONObject(0) to it.getJSONObject(1) }
        assertEquals(1, a.getInt("n")); assertEquals("events_s1.jsonl", a.getString("file"))
        assertEquals(EventLogHarness.START, a.getLong("startedAtMs"))
        assertEquals(12.5, a.getDouble("lengthS"), 0.0)
        assertFalse(a.has("gapBeforeS")); assertFalse(a.getBoolean("current"))
        assertEquals(EventLogHarness.START + 60_000, b.getLong("startedAtMs"))
        assertEquals(3.0, b.getDouble("lengthS"), 0.0)
        assertEquals(47.5, b.getDouble("gapBeforeS"), 0.0)
        assertTrue(b.getBoolean("current"))
        assertEquals("Maker Model", b.getString("phone")); assertEquals("MeatPi USB", b.getString("adapter"))
    }

    @Test fun equalWallStartOrReusedIdAloneCannotProvePositionOwnership() {
        EventLog.position = { CarPosition.LoggedFix(owner, 1.5, 2.5) }
        EventLog.emit("change") { put("what", "esc") }
        val session = EventLog.sessionsForExport(h.dir).single()
        for (other in listOf(owner.copy(driveId = 8), owner.copy(startTime = owner.startTime + 1))) {
            val bytes = ByteArrayOutputStream()
            EventLog.copy(session, bytes, EventLog.PositionScope(other, Long.MIN_VALUE..Long.MAX_VALUE))
            assertEquals(EventLogHarness.HEADER_LINE + "\n" +
                """{"t":0.000,"seq":1,"k":"change","what":"esc"}""" + "\n", bytes.toString("UTF-8"))
        }
    }
}
