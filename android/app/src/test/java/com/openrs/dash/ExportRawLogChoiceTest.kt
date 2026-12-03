package com.openrs.dash

import android.app.Application
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import com.openrs.dash.diagnostics.DiagnosticExporter
import com.openrs.dash.diagnostics.DiagnosticLogger
import com.openrs.dash.diagnostics.LogStorage
import com.openrs.dash.diagnostics.RawLogChoice
import com.openrs.dash.diagnostics.RawLogStore
import com.openrs.dash.diagnostics.RawLogWindow
import com.openrs.dash.diagnostics.SavedLogs
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.util.zip.ZipFile

/**
 * #767, the production exporter with the user's choice of raw logs: a part of this session's log, earlier sessions
 * only when ticked, the manifest's `rawLog`, which sessions count as exported afterwards, and the free-space check.
 * Before: every export held this session's whole log and no earlier one, and started whatever room the phone had.
 * Made-up frames on a made-up clock; segments close every minute here.
 */
@RunWith(RobolectricTestRunner::class)
class ExportRawLogChoiceTest {
    private lateinit var root: File
    private lateinit var h: EventLogHarness
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val ctx by lazy { object : ContextWrapper(app) { override fun getFilesDir(): File = root } }
    private val dir get() = h.dir
    private val min = 60_000L

    @Before fun setUp() {
        root = File(app.cacheDir, "choice-${System.nanoTime()}").also { it.mkdirs() }
        DiagnosticLogger.rawLogFreeBytes = { Long.MAX_VALUE }
        DiagnosticLogger.rawLogLimits = RawLogStore.Limits(segmentMs = min)
        h = EventLogHarness(File(root, "diagnostics"))
        h.start()
        DiagnosticExporter.clearExportError()
    }
    @After fun tearDown() {
        SavedLogs.resetForTest()
        DiagnosticExporter.freeBytes = { it.usableSpace }
        h.close(); DiagnosticLogger.resetRawLogSeams(); root.deleteRecursively()
    }

    /** One frame every ten seconds for [minutes]. */
    private fun record(minutes: Int) {
        repeat(minutes * 6) { h.nowMs += 10_000; DiagnosticLogger.logUnknownFrame(0x123, byteArrayOf((it % 250).toByte())) }
        DiagnosticLogger.flushSlcan()
    }

    /** The newest ZIP's entries by name. The export's Uri is null here (no FileProvider path for the test folder); the ZIP is written. */
    private fun zip(): Map<String, String> {
        val f = dir.listFiles { f -> f.name.startsWith("openrs_diag_") }!!.maxByOrNull { it.lastModified() }!!
        val out = ZipFile(f).use { z -> z.entries().asSequence().associate { it.name to z.getInputStream(it).readBytes().toString(Charsets.UTF_8) } }
        f.delete()                                             // a second export in the same second would reuse the name
        return out
    }
    private fun Map<String, String>.entry(match: (String) -> Boolean) = entries.single { match(it.key) }.value
    private fun Map<String, String>.manifest() = JSONObject(getValue("manifest.json"))
    private fun frameTimes(log: String) = log.lines().filter { it.startsWith("(") }.map { it.substringAfter("(").substringBefore(")").trim().toDouble() }
    private fun rawItems() = LogStorage.items(dir).filter { it.kind == LogStorage.Kind.RAW_LOG }.sortedBy { it.path.name }

    @Test fun `the last 15 minutes of a 40-minute session - the log starts there and says so, and the session is not exported yet`() {
        record(40)
        val offer = DiagnosticExporter.rawLogOffer(ctx)
        assertEquals(listOf(RawLogWindow.WHOLE, RawLogWindow.LAST_15_MIN), offer.windows.map { it.window })

        DiagnosticExporter.export(ctx, null, null, RawLogChoice(RawLogWindow.LAST_15_MIN))
        val z = zip()
        val log = z.entry { it.startsWith("slcan_log_") }
        val times = frameTimes(log)
        val from = offer.windows[1].fromMs
        assertTrue("a part begins at a segment's start, within a minute before 25 min: $from", from in (24 * min + 1)..(25 * min))
        assertEquals("the first frame is that segment's first", from / 1000.0, times.first(), 0.0005)
        assertEquals(40 * 60.0, times.last(), 0.0005)
        assertEquals(1, log.lines().count { it.startsWith("# RAW LOG STARTS AT") && "on the phone and not in this export" in it })
        val rawLog = z.manifest().getJSONObject("rawLog")
        assertEquals("last15min", rawLog.getString("window")); assertEquals(from, rawLog.getLong("fromMs"))
        assertEquals(0, rawLog.getInt("earlierSessions")); assertEquals(0, rawLog.getInt("earlierSessionsOnPhone"))
        assertFalse("a session exported in part is not an exported session", rawItems().single().exported)

        // The whole log, as every export held it before: the session is exported
        DiagnosticExporter.export(ctx, null, null, RawLogChoice())
        val whole = zip()
        assertEquals(240, frameTimes(whole.entry { it.startsWith("slcan_log_") }).size)
        assertEquals("whole", whole.manifest().getJSONObject("rawLog").getString("window"))
        assertFalse(whole.manifest().getJSONObject("rawLog").has("fromMs"))
        assertTrue(rawItems().single().exported)
    }

    @Test fun `a part that a short session does not offer exports the whole log and says whole`() {
        record(5)
        DiagnosticExporter.export(ctx, null, null, RawLogChoice(RawLogWindow.LAST_15_MIN))
        val z = zip()
        assertEquals(30, frameTimes(z.entry { it.startsWith("slcan_log_") }).size)
        assertEquals("whole", z.manifest().getJSONObject("rawLog").getString("window"))
        assertTrue(rawItems().single().exported)
    }

    @Test fun `an earlier session's log goes in only when ticked, under its own name and type, and only it is marked exported`() {
        record(3); h.start()                                   // session 1
        record(2); h.start()                                   // session 2
        record(1)                                              // session 3, this one
        val offer = DiagnosticExporter.rawLogOffer(ctx)
        assertEquals("newest first", listOf(2, 1), offer.earlier.map { it.number })
        assertTrue(offer.needsChoice)

        DiagnosticExporter.export(ctx)                         // the export as it was: this session's log alone
        val plain = zip()
        assertEquals(1, plain.keys.count { it.startsWith("slcan_log_") })
        assertEquals(6, frameTimes(plain.entry { it.startsWith("slcan_log_") }).size)
        assertEquals(2, plain.manifest().getJSONObject("rawLog").getInt("earlierSessionsOnPhone"))
        assertEquals(listOf(false, false, true), rawItems().map { it.exported })

        DiagnosticExporter.export(ctx, null, null, RawLogChoice(earlier = setOf(1)))
        val z = zip()
        assertEquals(2, z.keys.count { it.startsWith("slcan_log_") })
        assertEquals("session 1's 3 minutes", 18, frameTimes(z.entry { it.endsWith("_s1.log") }).size)
        val files = z.manifest().getJSONArray("files")
        val types = (0 until files.length()).map { files.getJSONObject(it) }.filter { it.getString("name").startsWith("slcan_log_") }
            .associate { it.getString("name").substringAfterLast('_') to it.getString("type") }
        assertEquals("slcan_log_earlier", types["s1.log"])
        assertEquals(1, types.values.count { it == "slcan_log" })
        val rawLog = z.manifest().getJSONObject("rawLog")
        assertEquals(1, rawLog.getInt("earlierSessions")); assertEquals(1, rawLog.getInt("earlierSessionsOnPhone"))
        assertEquals("session 1 and this one; session 2 was not ticked", listOf(true, false, true), rawItems().map { it.exported })
    }

    @Test fun `too little free storage - nothing is written, nothing is marked, and the reason is the storage`() {
        record(3)
        assertEquals(DiagnosticExporter.SNAPSHOT_EXPORT_FAILED, DiagnosticExporter.lastFailureText)
        DiagnosticExporter.freeBytes = { 1024L * 1024 }
        assertFalse(DiagnosticExporter.rawLogOffer(ctx).fits(RawLogChoice()))

        assertNull(DiagnosticExporter.export(ctx))
        assertEquals(DiagnosticExporter.EXPORT_NO_SPACE, DiagnosticExporter.lastFailureText)
        assertEquals(emptyList<String>(), dir.listFiles { f -> f.name.endsWith(".zip") }.orEmpty().map { it.name })
        assertFalse(rawItems().single().exported)
        assertTrue(DiagnosticLogger.sessionEvents.any { it.type == "EXPORT_ERROR" && "not enough free storage" in it.message })

        // Room again: the next export's failure, if any, is not blamed on storage
        DiagnosticExporter.freeBytes = { Long.MAX_VALUE }
        DiagnosticExporter.export(ctx)
        assertEquals(DiagnosticExporter.SNAPSHOT_EXPORT_FAILED, DiagnosticExporter.lastFailureText)
        assertEquals(1, dir.listFiles { f -> f.name.endsWith(".zip") }!!.size)
    }

    @Test fun `the share text says which part of the session's lines the log holds, and names earlier sessions' logs`() {
        val whole = DiagnosticExporter.rawLogShareNote(1200, DiagnosticExporter.RawLogInExport(RawLogWindow.WHOLE))
        assertEquals("\n• slcan_log_*.log   — raw CAN frames and the app's requests (1200 lines, read by can-utils' canplayer)", whole)
        val part = DiagnosticExporter.rawLogShareNote(1200, DiagnosticExporter.RawLogInExport(RawLogWindow.LAST_15_MIN, 5_000, earlier = 2))
        assertTrue(part, "(the last 15 minutes of 1200 lines, read by" in part && "the raw logs of 2 earlier sessions" in part)
        assertTrue("(the last hour of 9 lines" in DiagnosticExporter.rawLogShareNote(9, DiagnosticExporter.RawLogInExport(RawLogWindow.LAST_HOUR, 1)))
        assertEquals("", DiagnosticExporter.rawLogShareNote(0, DiagnosticExporter.RawLogInExport()))
        assertEquals("\n• slcan_log_*_s<n>.log — the raw logs of 1 earlier session",
            DiagnosticExporter.rawLogShareNote(0, DiagnosticExporter.RawLogInExport(earlier = 1)))
    }
}
