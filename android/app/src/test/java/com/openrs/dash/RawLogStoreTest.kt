package com.openrs.dash

import com.openrs.dash.diagnostics.RawLogStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.SequenceInputStream
import java.nio.file.Files
import java.util.Collections
import java.util.zip.GZIPInputStream

/**
 * The raw CAN log on disk: compressed segments, the newest part of a session at its size cap, nothing below the
 * free-space floor, the newest sessions that heard the car, and a reader that gives every whole line of a log cut by a
 * dead process. Made-up frames on a made-up clock; the files are real.
 */
class RawLogStoreTest {
    private val root: File = Files.createTempDirectory("rawlog").toFile().resolve(RawLogStore.DIR)
    private val events = ArrayList<String>()
    private var free = Long.MAX_VALUE
    private var wall = 1_000_000_000L
    private val header = listOf("# made-up header", "# second line")

    @After fun clean() { root.parentFile.deleteRecursively() }

    private fun store(limits: RawLogStore.Limits = RawLogStore.Limits()) =
        RawLogStore(root, header, limits, freeBytes = { free }, wallClock = { wall }, onEvent = { ms, text -> events += "$ms $text" })

    private fun frame(i: Int) = "(%.3f) can0 0F8#%016X\n".format(java.util.Locale.ROOT, i / 1000.0, i.toLong())
    private fun text(s: RawLogStore.Session, fromMs: Long = Long.MIN_VALUE) =
        ByteArrayOutputStream().also { RawLogStore.copy(s, it, fromMs) }.toString(Charsets.UTF_8.name())
    private fun frames(s: RawLogStore.Session, fromMs: Long = Long.MIN_VALUE) = text(s, fromMs).lines().filter { it.startsWith("(") }
    private val head = header.joinToString("") { "$it\n" }

    /** One line per millisecond from [from]; a flush, and so a size check, once a second of that clock. */
    private fun RawLogStore.frames(from: Int, count: Int) { for (i in from until from + count) write(i.toLong(), frame(i), received = true) }

    @Test fun `what is written is what is read back, header first, and it is smaller on the phone`() {
        val s = store()
        s.frames(0, 5_000)
        s.close(5_000)
        val session = s.session!!
        assertEquals(head + (0 until 5_000).joinToString("") { frame(it) }, text(session))
        assertTrue("${session.bytes} bytes for ${s.counts.textBytes} of text", session.bytes * 3 < s.counts.textBytes)
        assertEquals(5_000L, s.counts.linesWritten)
        assertEquals(RawLogStore.Copied(lines = 5_000, cutLines = 0, segmentsUnreadable = 0), RawLogStore.copy(session, ByteArrayOutputStream()))
    }

    @Test fun `a session that never heard the car keeps nothing, and its request lines go in with the first frame`() {
        val s = store()
        s.write(10, "# TX (0.010) can0 7E0#0322F40500000000 sent\n", received = false)
        s.write(20, "# TX (0.020) can0 7E0#0322F40600000000 sent\n", received = false)
        assertNull(s.session)
        assertFalse("nothing on the phone before a frame", root.exists())
        assertEquals(head + "# TX (0.010) can0 7E0#0322F40500000000 sent\n# TX (0.020) can0 7E0#0322F40600000000 sent\n", s.pendingText)
        s.write(30, frame(30), received = true)
        s.close(40)
        assertEquals(listOf("# TX (0.010) can0 7E0#0322F40500000000 sent", "# TX (0.020) can0 7E0#0322F40600000000 sent", frame(30).trim()),
            text(s.session!!).lines().drop(2).filter { it.isNotEmpty() })
        assertEquals(3L, s.counts.linesWritten)
    }

    @Test fun `the newest three sessions that heard the car are kept - an attempt with no frame pushes none out`() {
        fun session(first: Int, heard: Boolean = true) = store().also {
            it.write(1, "# TX (0.001) can0 7E0#00 sent\n", received = false)
            if (heard) it.frames(first, 3)
            it.close(10)
        }
        session(100); session(200); session(300)
        assertEquals(listOf(1, 2, 3), RawLogStore.sessions(root).map { it.number })
        repeat(5) { session(0, heard = false) }                        // the app opened away from the car
        assertEquals(listOf(1, 2, 3), RawLogStore.sessions(root).map { it.number })
        session(400)
        val kept = RawLogStore.sessions(root)
        assertEquals("the oldest went, numbers are never reused", listOf(2, 3, 4), kept.map { it.number })
        assertEquals(frame(400).trim(), frames(kept.last()).first())
    }

    @Test fun `an old session is deleted when a new one starts, but never the newest one, whatever the clock says`() {
        fun session(first: Int) = store().also { it.frames(first, 2); it.close(10) }
        session(100); session(200)
        wall = System.currentTimeMillis() + 400L * 24 * 60 * 60 * 1000     // the phone's clock set a year ahead
        session(300)
        assertEquals("the newest earlier session stays", listOf(2, 3), RawLogStore.sessions(root).map { it.number })
    }

    @Test fun `past the session's size cap the oldest lines go and the newest stay`() {
        // A second of these lines is one flush and about 4.6 kB compressed, so each segment holds one second and the
        // cap holds about eight of them.
        val s = store(RawLogStore.Limits(sessionBytes = 40_000, segmentBytes = 1_000))
        s.frames(0, 60_000)
        s.close(60_000)
        val session = s.session!!
        val kept = frames(session)
        assertEquals("the end of the drive is kept", frame(59_999).trim(), kept.last())
        assertTrue("the beginning is gone", kept.first() != frame(0).trim())
        assertTrue("${session.bytes} bytes kept: the cap plus the segment being written", session.bytes <= 40_000 + 6_000)
        assertTrue("${session.bytes} bytes kept: the cap is used, not undershot by more than a segment", session.bytes > 40_000 - 6_000)
        val startMs = session.startsAtMs!!
        assertEquals("the kept log begins at a segment's first line", frame(startMs.toInt()).trim(), kept.first())
        assertEquals("# RAW LOG STARTS AT %.3f s: earlier lines were dropped at the size cap".format(java.util.Locale.ROOT, startMs / 1000.0),
            text(session).lines()[2])
        val c = s.counts
        assertEquals(startMs, c.startsAtMs)
        assertEquals("every line is either kept or counted as dropped", 60_000L, kept.size + c.capDroppedLines)
        assertTrue(events.toString(), events.any { it.contains("size cap reached") })
    }

    @Test fun `below the free-space floor nothing is written, and the gap is marked when there is room again`() {
        val s = store(RawLogStore.Limits(freeFloorBytes = 1_000, floorCheckMs = 100))
        s.frames(0, 50)
        free = 999
        s.frames(100, 250)                                             // the check at 100 ms finds the phone low
        free = 5_000
        s.frames(400, 50)                                              // the check at 400 ms finds room
        s.close(500)
        val lines = text(s.session!!).lines().drop(2).filter { it.isNotEmpty() }
        assertEquals(50 + 1 + 50, lines.size)
        assertEquals("# RAW LOG PAUSED from 0.100 to 0.400 s: phone storage low, 250 line(s) not written", lines[50])
        assertEquals(250L, s.counts.lowSpaceLines)
        assertEquals(100L, s.counts.linesWritten)
        assertEquals(listOf("100 SLCAN log paused: phone storage under 0 MB free", "400 SLCAN log resumed: 250 line(s) not written while storage was low"), events)
    }

    @Test fun `a session clock set back does not put off the free-space check`() {
        val s = store(RawLogStore.Limits(freeFloorBytes = 1_000, floorCheckMs = 10_000))
        s.frames(3_600_000, 10)                                        // an hour in: the first check finds room
        free = 999
        s.frames(60_000, 10)                                           // the phone's clock went back; the next line checks again
        assertEquals("nothing is written once the phone is low, whatever the clock says", 10L, s.counts.lowSpaceLines)
        assertEquals(10L, s.counts.linesWritten)
    }

    @Test fun `a phone already low on space when the car is first heard records nothing and makes no folder`() {
        free = 10
        val s = store()
        s.frames(0, 100)
        assertFalse(root.exists())
        assertEquals(100L, s.counts.lowSpaceLines)
    }

    /**
     * The process can die at any byte. Whatever length a segment is cut to, the reader gives whole lines only, in order,
     * from the first one on: never a joined or half line, and every line flushed before the cut.
     */
    @Test fun `a segment cut at any byte still gives every whole line before the cut`() {
        val s = store()
        s.frames(0, 300)
        s.flush(300)
        val flushed = s.session!!.segments.single().file.length()
        s.frames(300, 200)                                             // still in the compressor when the process dies
        val seg = s.session!!.segments.single()
        val whole = seg.file.readBytes()
        val all = (0 until 500).map { frame(it).trim() }
        var most = 0
        for (cut in 0..whole.size) {
            seg.file.writeBytes(whole.copyOf(cut))
            val got = frames(RawLogStore.sessions(root).single())
            assertEquals("cut at $cut", all.take(got.size), got)
            if (cut >= flushed) assertTrue("cut at $cut gives ${got.size} lines, 300 were flushed", got.size >= 300)
            most = maxOf(most, got.size)
        }
        assertTrue(most >= 300)
    }

    @Test fun `a log cut by a dead process says in its last line that a line was left out, and a running one does not`() {
        val s = store()
        s.frames(0, 300)
        s.flush(300)
        val running = text(s.session!!)
        assertFalse("the line a running session is writing now is no loss: $running", running.contains("# RAW LOG:"))
        val seg = s.session!!.segments.single()
        seg.file.writeBytes(seg.file.readBytes().let { it.copyOf(it.size - 40) })      // the process died inside a write
        val dead = text(RawLogStore.sessions(root).single()).lines().filter { it.isNotEmpty() }
        assertEquals("# RAW LOG: 1 line(s) cut short were left out, 0 segment(s) could not be read", dead.last())
        assertTrue(dead.dropLast(1).last().startsWith("("))
    }

    @Test fun `a run with no line end longer than the reader's buffer is left out whole, with no piece of it as a line`() {
        val s = store()
        s.frames(0, 10)
        s.write(10, "X".repeat(150_000) + "\n", received = true)            // not the log's own text: no line is this long
        s.frames(11, 10)
        s.close(30)
        val got = text(RawLogStore.sessions(root).single()).lines().filter { it.isNotEmpty() }.drop(2)
        assertEquals((0 until 10).map { frame(it).trim() } + (11 until 21).map { frame(it).trim() } +
            "# RAW LOG: 1 line(s) cut short were left out, 0 segment(s) could not be read", got)
    }

    @Test fun `before the first frame only the newest request lines are held, and the log and the counts say how many went`() {
        val s = store()
        val total = RawLogStore.HELD_LINES + 88
        for (i in 0 until total) s.write(i.toLong(), "# TX (%.3f) can0 7E0#0322F40D sent\n".format(java.util.Locale.ROOT, i / 1000.0), received = false)
        assertFalse("no frame, no folder", root.exists())
        assertEquals(RawLogStore.HELD_LINES, s.counts.linesHeld)
        assertEquals(88L, s.counts.heldDropped)
        val pending = s.pendingText.lines().filter { it.isNotEmpty() }
        assertEquals("# RAW LOG: 88 earlier request line(s) from before the first received frame were not kept", pending[2])
        assertEquals("the newest are the ones held", "# TX (0.088) can0 7E0#0322F40D sent", pending[3])
        assertEquals(2 + 1 + RawLogStore.HELD_LINES, pending.size)
        s.write(total.toLong(), frame(total), received = true)
        s.close(total + 1L)
        val lines = text(s.session!!).lines().filter { it.isNotEmpty() }
        assertEquals(pending + frame(total).trim(), lines)
        assertEquals(0, s.counts.linesHeld)
        assertEquals("the count stays for the export", 88L, s.counts.heldDropped)
        assertEquals(RawLogStore.HELD_LINES + 1L, s.counts.linesWritten)
    }

    @Test fun `a request line stamped a little before the frames around it is no clock change - it costs no extra flush`() {
        var flushes = 0
        val s = RawLogStore(root, header, RawLogStore.Limits(), freeBytes = { free }, wallClock = { wall },
            openFile = { f -> object : java.io.FilterOutputStream(java.io.FileOutputStream(f)) {
                override fun write(b: ByteArray, off: Int, len: Int) { out.write(b, off, len) }
                override fun flush() { flushes++; super.flush() }
            } })
        for (i in 0 until 3_000) {
            s.write(i.toLong(), frame(i), received = true)
            if (i % 10 == 5) s.write(i - 40L, "# TX (%.3f) can0 7E0#0322F40D sent\n".format(java.util.Locale.ROOT, (i - 40) / 1000.0), received = false)
        }
        assertTrue("$flushes flushes in three seconds of lines", flushes in 2..4)
    }

    @Test fun `a phone clock set back past the session's start gives no negative time in the kept log`() {
        val s = store(RawLogStore.Limits(sessionBytes = 40_000, segmentBytes = 1_000))
        s.frames(0, 3_000)
        for (i in 0 until 60_000) s.write(-600_000L + i, frame(i), received = true)     // ten minutes before the session began
        s.close(-540_000)
        val c = s.counts
        assertTrue("the cap dropped lines: $c", c.capDroppedLines > 0)
        assertTrue("the kept log's start is a time from the session's start: ${c.startsAtMs}", c.startsAtMs >= 0)
        assertTrue(s.session!!.segments.all { it.startMs >= 0 })
    }

    @Test fun `an export made while the log is being written holds every line flushed so far`() {
        val s = store()
        s.frames(0, 2_500)                                             // flushes at 1 s and 2 s
        assertTrue(frames(s.session!!).size >= 2_001)
        s.flush(2_500)
        assertEquals(2_500, frames(s.session!!).size)
        s.frames(2_500, 10)
        s.close(2_600)
        assertEquals(2_510, frames(s.session!!).size)
    }

    @Test fun `closed segments are ordinary gzip files that any reader opens one after another`() {
        val s = store(RawLogStore.Limits(segmentBytes = 2_000))
        s.frames(0, 20_000)
        s.close(20_000)
        val segs = s.session!!.segments
        assertTrue("${segs.size} segments", segs.size > 3)
        val joined = SequenceInputStream(Collections.enumeration(segs.map { it.file.inputStream() }))
        assertEquals((0 until 20_000).joinToString("") { frame(it) }, GZIPInputStream(joined).readBytes().toString(Charsets.UTF_8))
    }

    @Test fun `a time window is the segment it starts in and every later one, and says the log starts late`() {
        val s = store(RawLogStore.Limits(segmentBytes = 2_000))
        s.frames(0, 20_000)
        s.close(20_000)
        val session = s.session!!
        val window = frames(session, fromMs = 15_500)
        assertEquals(frame(19_999).trim(), window.last())
        val firstMs = Math.round(window.first().substring(1, window.first().indexOf(')')).toDouble() * 1000)
        assertTrue("the window starts at or before the time asked: $firstMs", firstMs <= 15_500)
        assertTrue("and not a whole segment early", session.segments.none { it.startMs in (firstMs + 1)..15_500 })
        assertEquals("# RAW LOG STARTS AT %.3f s: earlier lines are on the phone and not in this export".format(java.util.Locale.ROOT, firstMs / 1000.0),
            text(session, fromMs = 15_500).lines()[2])
        assertEquals("a window before the log is the whole log", 20_000, frames(session, fromMs = -5).size)
    }

    @Test fun `a segment deleted since the listing is skipped, and the rest is still copied`() {
        val s = store(RawLogStore.Limits(segmentBytes = 2_000))
        s.frames(0, 20_000)
        s.close(20_000)
        val session = s.session!!
        session.segments[1].file.delete()
        val out = ByteArrayOutputStream()
        val copied = RawLogStore.copy(session, out)
        assertEquals(1, copied.segmentsUnreadable)
        val lines = out.toString(Charsets.UTF_8.name()).trim().lines()
        assertEquals("the log says a part of it is missing", "# RAW LOG: 0 line(s) cut short were left out, 1 segment(s) could not be read", lines.last())
        assertEquals(frame(19_999).trim(), lines[lines.size - 2])
    }

    @Test fun `a failed write stops the log for the session and is reported once`() {
        root.parentFile.mkdirs(); root.writeText("in the way")            // the folder can't be made
        val s = store()
        s.frames(0, 10)
        assertTrue(s.counts.writeFailed)
        assertEquals(1, events.count { it.contains("SLCAN write failed") })
    }

    @Test fun `clearing deletes the kept sessions and leaves the running one`() {
        store().also { it.frames(0, 3); it.close(10) }
        val running = store().also { it.frames(100, 3) }
        RawLogStore.clear(root, keep = running.session!!.dir)
        assertEquals(listOf(2), RawLogStore.sessions(root).map { it.number })
        running.frames(200, 3); running.close(300)
        assertEquals(6, frames(running.session!!).size)
    }
}
