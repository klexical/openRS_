package com.openrs.dash

import com.openrs.dash.diagnostics.RawLogChoice
import com.openrs.dash.diagnostics.RawLogOffer
import com.openrs.dash.diagnostics.RawLogStore
import com.openrs.dash.diagnostics.RawLogWindow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * #767, what an export can hold of the raw logs and what each part takes: the parts of this session's log that are
 * offered, the earlier sessions, and the free-space sum. Real files written by [RawLogStore] on a made-up clock; the
 * session start in a header is a made-up time.
 */
class RawLogOfferTest {
    private val root: File = Files.createTempDirectory("offer").toFile().resolve(RawLogStore.DIR)
    private val min = 60_000L

    @After fun clean() { root.parentFile.deleteRecursively() }

    /** A session of [minutes], one line a second (segments close every five minutes), whose header says it began at [startedAt]. */
    private fun session(minutes: Int, startedAt: Long? = 1_700_000_000_000L): RawLogStore.Session {
        val header = listOfNotNull("# made-up header", startedAt?.let { "# Session started: $it ms epoch" })
        val s = RawLogStore(root, header)
        for (sec in 0..minutes * 60) s.write(sec * 1000L, "(%d.000) can0 123#%04X\n".format(sec, sec), received = true)
        s.close(minutes * min)
        return s.session!!
    }

    private fun offer(current: RawLogStore.Session?, endMs: Long, earlier: List<RawLogStore.Session> = emptyList(), events: Long = 0, free: Long = Long.MAX_VALUE) =
        RawLogOffer.of(current, endMs, earlier, events, free)

    @Test fun `a session shorter than 15 minutes has one option, the whole log, and nothing to choose`() {
        val s = session(10)
        val o = offer(s, 10 * min)
        assertEquals(listOf(RawLogWindow.WHOLE), o.windows.map { it.window })
        assertEquals(s.bytes, o.windows.single().bytes)
        assertFalse(o.needsChoice)
    }

    @Test fun `a 40-minute session offers the whole log and its last 15 minutes - an hour would be the whole log again`() {
        val s = session(40)
        val o = offer(s, 40 * min)
        assertEquals(listOf(RawLogWindow.WHOLE, RawLogWindow.LAST_15_MIN), o.windows.map { it.window })
        val part = o.windows[1]
        assertTrue("whole segments: it begins at or before 25 min, by less than one segment", part.fromMs in (20 * min + 1)..(25 * min))
        assertEquals(40 * min - part.fromMs, part.spanMs)
        assertEquals(s.since(25 * min).sumOf { it.bytes }, part.bytes)
        assertTrue(part.bytes < o.windows[0].bytes)
        assertTrue(o.needsChoice)
    }

    @Test fun `a three-hour session offers all three, each smaller than the one before`() {
        val o = offer(session(180), 180 * min)
        assertEquals(listOf(RawLogWindow.WHOLE, RawLogWindow.LAST_HOUR, RawLogWindow.LAST_15_MIN), o.windows.map { it.window })
        assertTrue(o.windows[0].bytes > o.windows[1].bytes && o.windows[1].bytes > o.windows[2].bytes)
        assertEquals(180 * min, o.windows[0].spanMs)
    }

    @Test fun `the earlier sessions are listed newest first with their start, length and size, and this session is not one of them`() {
        val first = session(3, startedAt = 1_700_000_000_000L)
        val second = session(2, startedAt = null)                       // a header that gives no start
        val current = session(1)
        first.segments.forEach { it.file.setLastModified(1_700_000_000_000L + 3 * min) }
        val o = offer(current, 1 * min, earlier = listOf(first, second, current))
        assertEquals(listOf(second.number, first.number), o.earlier.map { it.number })
        assertNull(o.earlier[0].startedAtMs); assertEquals(0L, o.earlier[0].lengthMs)
        assertEquals(1_700_000_000_000L, o.earlier[1].startedAtMs); assertEquals(3 * min, o.earlier[1].lengthMs)
        assertEquals(first.bytes, o.earlier[1].bytes)
        assertTrue("an earlier session is something to choose", o.needsChoice)
    }

    @Test fun `no log this session and none kept - nothing to choose and nothing counted`() {
        val o = offer(null, 0)
        assertTrue(o.windows.isEmpty() && o.earlier.isEmpty()); assertFalse(o.needsChoice)
        assertEquals(0L, o.rawBytes(RawLogChoice()))
    }

    @Test fun `what a choice takes is its part plus the sessions ticked, and it fits only with a tenth on top and the rest of the export`() {
        val old = session(3)
        val current = session(40)
        val events = 1_000_000L
        val whole = RawLogChoice(RawLogWindow.WHOLE, setOf(old.number))
        val raw = current.bytes + old.bytes
        val need = raw + raw / 10 + events + RawLogOffer.FIXED_BYTES
        val o = offer(current, 40 * min, listOf(old), events, free = need)
        assertEquals(raw, o.rawBytes(whole))
        assertEquals(need, o.needBytes(whole))
        assertTrue(o.fits(whole))
        assertFalse(offer(current, 40 * min, listOf(old), events, free = need - 1).fits(whole))
        assertEquals("the smaller part alone", o.windows[1].bytes, o.rawBytes(RawLogChoice(RawLogWindow.LAST_15_MIN)))
        assertEquals("a part that is not offered counts as the whole log, as the export writes it",
            current.bytes, o.rawBytes(RawLogChoice(RawLogWindow.LAST_HOUR)))
    }

    @Test fun `a part never begins before the log does`() {
        assertEquals(0L, RawLogOffer.fromMs(RawLogWindow.LAST_HOUR, 10 * min))
        assertNull(RawLogOffer.fromMs(RawLogWindow.WHOLE, 10 * min))
    }
}
