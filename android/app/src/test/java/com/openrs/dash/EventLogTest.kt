package com.openrs.dash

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
    @Before fun start() = h.start()
    @After fun end() = h.close()

    private fun copied(s: EventLog.SessionFile, keepPosition: Boolean) =
        ByteArrayOutputStream().also { EventLog.copy(s, it, keepPosition) }.toString(Charsets.UTF_8.name())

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
        EventLog.position = { 12.3456789 to -98.7654321 }
        EventLog.emit("ui") { put("what", "a") }
        EventLog.position = { null }
        EventLog.emit("ui") { put("what", "b") }
        assertEquals(listOf(
            """{"t":0.000,"seq":1,"k":"ui","what":"a","pos":[12.345679,-98.765432]}""",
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
        EventLog.prune(dir, now)
        assertEquals((7..25).map { "session_$it.jsonl" }.sorted(), kept(dir))
    }

    @Test fun `pruning drops a session older than 30 days whatever the count`() {
        val dir = File(h.dir, "prune-age").also { it.mkdirs() }
        val now = 2_000_000_000_000L
        session(dir, 1, ageDays = 31, nowMs = now); session(dir, 2, ageDays = 29, nowMs = now); session(dir, 3, nowMs = now)
        EventLog.prune(dir, now)
        assertEquals(listOf("session_2.jsonl", "session_3.jsonl"), kept(dir))
    }

    @Test fun `pruning drops the oldest until a full new session fits in the total`() {
        val dir = File(h.dir, "prune-size").also { it.mkdirs() }
        val now = 2_000_000_000_000L
        val mb = 1024L * 1024
        session(dir, 1, 12 * mb, nowMs = now); session(dir, 2, 12 * mb, nowMs = now); session(dir, 3, 12 * mb, nowMs = now)
        EventLog.prune(dir, now)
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
        EventLog.position = { 1.5 to 2.5 }
        EventLog.emit("change") { put("what", "esc").put("to", "Off") }
        val s = EventLog.sessionsForExport(h.dir).single()
        assertTrue(s.current)
        assertEquals(EventLogHarness.HEADER_LINE + "\n" + """{"t":0.000,"seq":1,"k":"change","what":"esc","to":"Off"}""" + "\n", copied(s, keepPosition = false))
        assertTrue(copied(s, keepPosition = true).contains(""","pos":[1.500000,2.500000]}"""))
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
}
