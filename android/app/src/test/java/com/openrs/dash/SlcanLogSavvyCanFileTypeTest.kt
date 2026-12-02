package com.openrs.dash

import com.openrs.dash.data.VehicleState
import com.openrs.dash.diagnostics.DiagnosticLogger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * #739: SavvyCAN's open dialog starts on "Autodetect File Type", and its detection of a candump log reads the first 100
 * lines and gives up at the first one that is not a frame. The raw log's `#` header and its `# TX` request lines (#209)
 * are such lines, so the detection fails and SavvyCAN names no file type; with "Candump/Kayak" chosen by hand its loader
 * skips what it cannot parse and keeps every frame. The `#` lines stay (can-utils skips them, and the requests are
 * comments so a replay never sends them), so the log's own header names the file type to choose.
 *
 * The two rules below are SavvyCAN's `isCanDumpFile` and `loadCanDumpFile` (framefileio.cpp), rewritten here for the
 * concise `ID#DATA` form the app writes: its source read and its two functions run on a log from this writer, not its
 * window. The test writes frames and a request through the logger's own paths and reads the file it wrote.
 */
class SlcanLogSavvyCanFileTypeTest {
    private val dir = File(System.getProperty("java.io.tmpdir"), "slcan-savvy-${System.nanoTime()}")
    private val base = 1_000_000L
    private var now = base

    @Before fun session() {
        DiagnosticLogger.sessionClock = { now }
        DiagnosticLogger.sessionStart("test", 0, prefs = null, logDir = dir)
    }
    @After fun realClock() {
        DiagnosticLogger.sessionClock = System::currentTimeMillis
        dir.deleteRecursively()
    }

    private val time = Regex("""^\((\S+)\)$""")
    private val idAndData = Regex("""^([0-9A-F]+)(##?)(\S*)$""")

    /** One line as both SavvyCAN functions read it: upper-cased, white space collapsed, split on spaces. */
    private fun isFrame(line: String): Boolean {
        val tokens = line.uppercase().trim().split(Regex("\\s+"))
        if (tokens.size < 3) return false
        val t = time.matchEntire(tokens[0]) ?: return false
        if (t.groupValues[1].toDoubleOrNull() == null) return false
        val m = idAndData.matchEntire(tokens[2]) ?: return false
        val bytes = m.groupValues[3].chunked(2).filter { it.length == 2 }
        return bytes.size <= 8 && bytes.all { it.toIntOrNull(16) != null }
    }
    /** `isCanDumpFile`: the first 100 lines, every one longer than its line end a frame. */
    private fun savvyDetects(lines: List<String>) = lines.take(100).filter { it.isNotEmpty() }.all { isFrame(it) }
    /** `loadCanDumpFile`: every line of the file that is a frame; the rest is skipped. */
    private fun savvyLoads(lines: List<String>) = lines.filter { it.isNotEmpty() && isFrame(it) }

    private fun log(): List<String> {
        for (i in 0 until 6) {
            now = base + 100L * i
            DiagnosticLogger.logFrame(0x090, byteArrayOf(0, 0, 0xC1.toByte(), 0xFF.toByte(), 0x61, 0x7D, 0, 0), VehicleState(), "d", null)
        }
        now = base + 650L
        DiagnosticLogger.logTxLine("t7E080322033E00000000", DiagnosticLogger.txStamp(), "sent")
        DiagnosticLogger.flushSlcan()
        return DiagnosticLogger.slcanLogFile!!.readLines()
    }

    @Test fun `SavvyCAN's file-type detection refuses the log for its # lines, and its Candump loader keeps every frame`() {
        val lines = log()
        val frames = lines.filter { !it.startsWith("#") && it.isNotBlank() }
        assertEquals(lines.toString(), 6, frames.size)
        assertFalse("the detection would accept the log, so the header's line is no longer needed", savvyDetects(lines))
        assertTrue("the frames alone are detected: only the # lines stand in the way", savvyDetects(frames))
        assertEquals("the loader keeps the frames and nothing else", frames, savvyLoads(lines))
        assertTrue("every refused line is a comment", lines.filter { it.isNotEmpty() && !isFrame(it) }.all { it.startsWith("#") })
    }

    @Test fun `the log's header names the file type to choose in SavvyCAN`() {
        val header = log().takeWhile { it.startsWith("#") }
        val line = "# SavvyCAN: choose the file type \"Candump/Kayak\" in its open dialog (its autodetect does not accept the # lines)"
        assertTrue("the header lacks the SavvyCAN line: $header", line in header)
        assertFalse("a header line starting \"# TX \" would read as a request (#209)", header.any { it.startsWith("# TX ") })
    }
}
