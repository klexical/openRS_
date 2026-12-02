package com.openrs.dash

import android.app.Application
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import com.openrs.dash.data.DriveEntity
import com.openrs.dash.data.DrivePointEntity
import com.openrs.dash.diagnostics.DiagnosticExporter
import com.openrs.dash.diagnostics.DiagnosticLogger
import com.openrs.dash.diagnostics.EventLog
import com.openrs.dash.diagnostics.ExportSet
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.util.zip.ZipFile

/**
 * #252: what an export holds of the event log, through the production exporter on Robolectric files, read back as a
 * reader would. Made-up times, positions and phone only.
 */
@RunWith(RobolectricTestRunner::class)
class EventLogExportTest {
    private lateinit var root: File
    private lateinit var h: EventLogHarness
    private val ctx by lazy {
        val app = ApplicationProvider.getApplicationContext<Application>()
        object : ContextWrapper(app) { override fun getFilesDir(): File = root }
    }

    @Before fun setUp() {
        root = File(ApplicationProvider.getApplicationContext<Application>().cacheDir, "events-${System.nanoTime()}").also { it.mkdirs() }
        h = EventLogHarness(File(root, "diagnostics"))
        h.start()
    }
    @After fun tearDown() { h.close(); root.deleteRecursively() }

    private fun written(prefix: String): Map<String, String> {
        val zips = h.dir.listFiles { f -> f.name.startsWith(prefix) }.orEmpty()
        assertEquals("one $prefix ZIP (events: ${DiagnosticLogger.sessionEvents.filter { it.type.endsWith("EXPORT_ERROR") }})", 1, zips.size)
        return ZipFile(zips.single()).use { z ->
            z.entries().toList().associate { it.name to z.getInputStream(it).readBytes().toString(Charsets.UTF_8) }
        }.also { zips.single().delete() }
    }
    private fun Map<String, String>.events() = filterKeys { it.startsWith("events_") && it.endsWith(".jsonl") }.toSortedMap()
    private fun Map<String, String>.types(): Map<String, String> =
        JSONObject(getValue("manifest.json")).getJSONArray("files").let { a -> (0 until a.length()).associate { a.getJSONObject(it).let { f -> f.getString("name") to f.getString("type") } } }

    private val drive = DriveEntity(id = 7, startTime = 1_000_000_000L, endTime = 1_000_060_000L, distanceKm = 1.0)
    private val points = listOf(
        DrivePointEntity(driveId = 7, timestamp = 1_000_001_000L, lat = 12.5, lng = -45.25, speedKph = 30.0, rpm = 1800),
        DrivePointEntity(driveId = 7, timestamp = 1_000_002_000L, lat = 12.6, lng = -45.26, speedKph = 40.0, rpm = 2200),
    )

    /** Two sessions: the earlier one kept on the phone, and the running one, each with a line that carries a position. */
    private fun twoSessions() {
        EventLog.position = { 12.5 to -45.25 }
        h.nowMs += 2_000
        EventLog.emit("change") { put("what", "esc").put("to", "Off") }
        h.nowMs += 8_000
        h.start()
        h.nowMs += 1_500
        EventLog.emit("change") { put("what", "driveMode").put("to", "Sport") }
    }

    @Test fun `a Garage export holds every kept session, oldest first, their index, and names them in the manifest`() {
        twoSessions()
        DiagnosticExporter.export(ctx)
        val zip = written("openrs_diag_")
        val events = zip.events()
        assertEquals(2, events.size)
        assertTrue(events.keys.toString(), events.keys.first().endsWith("_s1.jsonl") && events.keys.last().endsWith("_s2.jsonl"))
        assertEquals(EventLogHarness.HEADER_LINE + "\n" + """{"t":2.000,"seq":1,"k":"change","what":"esc","to":"Off"}""" + "\n", events.values.first())
        assertTrue(events.values.last(), events.values.last().endsWith("""{"t":1.500,"seq":1,"k":"change","what":"driveMode","to":"Sport"}""" + "\n"))

        val index = JSONObject(zip.entries.single { it.key.startsWith("events_index_") }.value).getJSONArray("sessions")
        assertEquals(2, index.length())
        assertEquals(events.keys.toList(), listOf(index.getJSONObject(0).getString("file"), index.getJSONObject(1).getString("file")))
        assertEquals(8.0, index.getJSONObject(1).getDouble("gapBeforeS"), 0.0)   // 10 s between the starts, the first ran 2 s
        assertTrue(index.getJSONObject(1).getBoolean("current"))

        val types = zip.types()
        assertEquals(setOf("events"), events.keys.map { types.getValue(it) }.toSet())
        assertEquals("events_index", types.entries.single { it.key.startsWith("events_index_") }.value)
        assertEquals("the schema is unchanged: the files are additive", 1, JSONObject(zip.getValue("manifest.json")).getInt("exportSchemaVersion"))
    }

    @Test fun `a position stays only in an export that holds the drive's route`() {
        twoSessions()
        DiagnosticExporter.export(ctx)                                             // Garage, no drive being recorded
        assertFalse(written("openrs_diag_").events().values.any { it.contains("\"pos\"") })

        DiagnosticExporter.shareDrive(ctx, drive, points, components = ExportSet.CAR_CHECK.components(lapTimerFormats = false))
        val carCheck = written("openrs_export_")
        assertEquals(2, carCheck.events().size)
        assertFalse("a Car check carries no route", carCheck.events().values.any { it.contains("\"pos\"") })

        DiagnosticExporter.shareDrive(ctx, drive, points, components = ExportSet.EVERYTHING.components(lapTimerFormats = false))
        val everything = written("openrs_export_")
        assertTrue(everything.events().values.all { it.contains(""","pos":[12.500000,-45.250000]}""") })

        DiagnosticExporter.export(ctx, driveSnapshot = drive to points)            // Garage while a drive is being recorded
        assertTrue(written("openrs_diag_").events().values.all { it.contains("\"pos\"") })
    }

    @Test fun `a drive-only export holds no event log`() {
        twoSessions()
        DiagnosticExporter.shareDrive(ctx, drive, points, components = ExportSet.DRIVE.components(lapTimerFormats = false))
        val zip = written("openrs_export_")
        assertTrue(zip.keys.toString(), zip.keys.none { it.startsWith("events_") })
    }

    @Test fun `the phone's maker and model are in the event log and its index, and in no other member (#373)`() {
        twoSessions()
        DiagnosticExporter.shareDrive(ctx, drive, points, components = ExportSet.EVERYTHING.components(lapTimerFormats = false))
        val zip = written("openrs_export_")
        val (eventLog, rest) = zip.entries.partition { it.key.startsWith("events_") }
        assertTrue(eventLog.all { it.value.contains("Maker Model") })
        assertEquals(emptyList<String>(), rest.filter { it.value.contains("Maker Model") }.map { it.key })
    }

    @Test fun `a demo export holds no event log - the kept sessions are a real car's`() {
        twoSessions()
        EventLogHarness.inDemoMode { DiagnosticExporter.export(ctx) }
        val zip = written("openrs_diag_")
        assertTrue(zip.keys.toString(), zip.keys.none { it.startsWith("events_") })
    }

    @Test fun `no event log on the phone - the export is as before`() {
        h.start(header = null)
        EventLog.clearSaved(h.dir)
        DiagnosticExporter.export(ctx)
        val zip = written("openrs_diag_")
        assertTrue(zip.keys.none { it.startsWith("events_") })
        assertTrue(zip.keys.any { it.startsWith("diagnostic_summary_") })
    }

    @Test fun `the summary and the detail count what the event log lost`() {
        val release = java.util.concurrent.CountDownLatch(1)
        h.lines()
        EventLog.beforeWrite = { release.await() }
        try {
            repeat(EventLog.QUEUE_LINES + 4) { EventLog.emit("ui") { put("n", it.toLong()) } }   // the first is in the writer's hands
        } finally {
            EventLog.beforeWrite = {}
            release.countDown()
        }
        DiagnosticExporter.export(ctx)
        val zip = written("openrs_diag_")
        val limits = JSONObject(zip.entries.single { it.key.startsWith("diagnostic_detail_") }.value).getJSONObject("logLimits")
        val dropped = limits.getLong("eventLogQueueDropped")
        assertTrue("$dropped", dropped in 3..4)
        assertEquals(0L, limits.getLong("eventLogCapDropped")); assertFalse(limits.getBoolean("eventLogWriteFailed"))
        val summary = zip.entries.single { it.key.startsWith("diagnostic_summary_") }.value
        assertTrue(summary, summary.contains("  $dropped event log line(s) dropped while its writer was behind: gaps in seq mark them"))
    }
}
