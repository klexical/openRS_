package com.openrs.dash

import com.openrs.dash.data.CarPosition
import com.openrs.dash.diagnostics.EXPORT_SCHEMA_VERSION
import android.app.Application
import android.content.ContextWrapper
import android.location.Location
import androidx.test.core.app.ApplicationProvider
import com.openrs.dash.data.DriveEntity
import com.openrs.dash.data.DrivePointEntity
import com.openrs.dash.data.ControlReceipts
import com.openrs.dash.data.KnockSessionLog
import com.openrs.dash.data.VehicleState
import com.openrs.dash.diagnostics.DiagnosticExporter
import com.openrs.dash.diagnostics.DiagnosticLogger
import com.openrs.dash.diagnostics.DriveSnapshot
import com.openrs.dash.diagnostics.EventLog
import com.openrs.dash.diagnostics.ExportSet
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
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
    private fun DriveEntity.fix(lat: Double, lng: Double) =
        CarPosition.LoggedFix(CarPosition.Owner(id, startTime), lat, lng)

    private val points = listOf(
        DrivePointEntity(driveId = 7, timestamp = 1_000_001_000L, lat = 12.5, lng = -45.25, speedKph = 30.0, rpm = 1800),
        DrivePointEntity(driveId = 7, timestamp = 1_000_002_000L, lat = 12.6, lng = -45.26, speedKph = 40.0, rpm = 2200),
    )

    @Test fun activeZipKeepsOnlyItsOwnPositionsWhenAnotherDriveStartsDuringTheRowRead() =
        exportAcrossStop(sameMillisecond = false)

    @Test fun activeZipSeparatesEventsEvenWhenStopAndTheNextFixShareAMillisecond() =
        exportAcrossStop(sameMillisecond = true)

    @Test fun sameMillisecondNextDriveOwnsOnlyItsOwnActivePositions() =
        exportAcrossStop(sameMillisecond = true, exportNext = true)

    private fun exportAcrossStop(sameMillisecond: Boolean, exportNext: Boolean = false) = runBlocking {
        val recorder = RecorderHarness()
        val hold = RecorderHarness.Hold("getDrive")
        val rec = recorder.recorder(hold, clock = { h.nowMs })
        h.start()
        EventLog.position = { rec.logPosition() }
        KnockSessionLog.reset(h.nowMs, elapsedNanos = 0L)
        var elapsed = 0L
        fun advance() { if (!sameMillisecond) h.nowMs += 100 }
        fun start(n: Int) {
            advance()
            with(recorder) { rec.recording() }
            check(recorder.waitUntil { recorder.gps.opened.get() == n })
        }
        fun fixAndEvent(lat: Double, lng: Double, mode: String) {
            advance()
            check(recorder.gps.current!!.trySend(Location("test").apply {
                time = h.nowMs
                latitude = lat
                longitude = lng
            }).isSuccess)
            check(recorder.waitUntil { rec.driveState.value.totalPointCount == 1 })
            // A position after the last point but before STOP still belongs to this drive.
            advance()
            val fix = checkNotNull(rec.logPosition())
            EventLog.emit("change") { put("what", "driveMode").put("to", mode) }
            elapsed += 100_000_000L
            val reading = VehicleState(isConnected = true, ignCorrCyl1 = 2.5,
                controlReceipts = ControlReceipts(eventElapsedNanos = mapOf("ignCorrCyl1" to elapsed)))
                .markFresh("ignCorrCyl1", now = h.nowMs)
            KnockSessionLog.onState(reading, h.nowMs, KnockSessionLog.position { fix }, elapsed)
        }
        try {
            start(1)
            val id = rec.driveState.value.driveId
            val export = async(Dispatchers.IO) {
                DiagnosticExporter.driveForExport(recording = true, demo = false,
                    active = { rec.snapshotActiveDrive() }, latestSaved = { error("unexpected fallback") })
            }
            try {
                hold.awaitEntered()
                fixAndEvent(12.125, -45.375, "Sport")
                val delayed = KnockSessionLog.position { checkNotNull(rec.logPosition()) }
                advance()
                recorder.join(rec.stopDrive())
                start(2)
                if (exportNext) {
                    // A fix obtained before STOP may reach the session logger only after the new START.
                    elapsed += 100_000_000L
                    val late = VehicleState(isConnected = true, ignCorrCyl1 = 3.5,
                        controlReceipts = ControlReceipts(eventElapsedNanos = mapOf("ignCorrCyl1" to elapsed)))
                        .markFresh("ignCorrCyl1", now = h.nowMs)
                    KnockSessionLog.onState(late, h.nowMs, checkNotNull(delayed), elapsed)
                    val row = KnockSessionLog.events.value.last()
                    assertEquals(3.5, row.krDeg, 0.0)
                    assertEquals(null, row.lat)
                    assertEquals(null, row.lng)
                }
                fixAndEvent(67.625, -89.875, "Normal")
                check(h.events(2).any { it.optJSONArray("pos")?.optDouble(0) == 67.625 })
                check(KnockSessionLog.events.value.last().lat == 67.625)
            } finally { hold.release.countDown() }
            val snapshot = checkNotNull(export.await())
            assertEquals(id, snapshot.drive.id)
            assertEquals(0L, snapshot.drive.endTime)
            assertEquals(null, snapshot.drive.name)
            assertEquals(recorder.dao.getDrive(id)!!.endTime, snapshot.positionEndMs)
            DiagnosticExporter.export(ctx, snapshot, DiagnosticExporter.DRIVE_RECORDING)
            val zip = written("openrs_diag_")
            assertEquals("recording", JSONObject(zip.getValue("manifest.json")).getString("drive"))
            assertTrue(zip.entries.single { it.key.startsWith("drive_summary_") }.value.contains("IN PROGRESS"))
            assertTrue(zip.entries.single { it.key.endsWith(".gpx") }.value.contains("lat=\"12.125\" lon=\"-45.375\""))
            val changes = zip.events().values.flatMap { it.lines() }.filter { it.contains("\"k\":\"change\"") }.map { JSONObject(it) }
            assertEquals(listOf("Sport", "Normal"), changes.map { it.getString("to") })
            assertEquals("[12.125,-45.375]", changes.first().getJSONArray("pos").toString())
            assertTrue(zip.entries.single { it.key.startsWith("drive_knock_session_") }.value.contains("12.125000,-45.375000"))
            assertEquals("drive B coordinates in drive A ZIP", emptyList<String>(),
                zip.filterValues { "67.625" in it || "-89.875" in it }.keys.toList())
            assertFalse(changes.last().has("pos"))

            // HISTORY also shares an open summary. Its route must use the same time and queue boundary.
            DiagnosticExporter.shareDrive(ctx, snapshot, components = ExportSet.EVERYTHING.components(lapTimerFormats = false))
            val shared = written("openrs_export_")
            val sharedChanges = shared.events().values.flatMap { it.lines() }
                .filter { it.contains("\"k\":\"change\"") }.map { JSONObject(it) }
            assertEquals(listOf("Sport", "Normal"), sharedChanges.map { it.getString("to") })
            assertEquals("[12.125,-45.375]", sharedChanges.first().getJSONArray("pos").toString())
            assertFalse(sharedChanges.last().has("pos"))

            if (exportNext) {
                // Same wall time on both sides of START. Neither endpoint can be guessed from the clock.
                val next = checkNotNull(rec.snapshotActiveDrive())
                assertTrue(next.drive.id != id)
                DiagnosticExporter.export(ctx, next, DiagnosticExporter.DRIVE_RECORDING)
                val garage = written("openrs_diag_")
                DiagnosticExporter.shareDrive(ctx, next, components = ExportSet.EVERYTHING.components(lapTimerFormats = false))
                val trip = written("openrs_export_")
                val research = garage.entries.single { it.key.startsWith("drive_knock_session_") }.value
                assertTrue(research.contains("67.625000,-89.875000"))
                for (file in listOf(garage, trip)) {
                    assertTrue(file.entries.single { it.key.endsWith(".gpx") }.value.contains("lat=\"67.625\" lon=\"-89.875\""))
                    val rows = file.events().values.flatMap { it.lines() }
                        .filter { it.contains("\"k\":\"change\"") }.map { JSONObject(it) }
                    assertEquals(listOf("Sport", "Normal"), rows.map { it.getString("to") })
                    assertEquals("[67.625,-89.875]", rows.last().getJSONArray("pos").toString())
                }
                assertEquals("drive A coordinates in drive B ZIP", emptyList<String>(),
                    listOf(garage, trip).flatMap { it.filterValues { body -> "12.125" in body || "-45.375" in body }.keys })
            }
        } finally {
            recorder.join(rec.stopDrive())
            recorder.close()
            KnockSessionLog.reset()
        }
    }

    @Test fun startBeforeFirstLoggedConnectionKeepsBothNewSessionsButNoEarlierPositions() {
        EventLog.position = { drive.fix(12.125, -45.375) }
        EventLog.emit("change") { put("what", "before") }
        h.start(header = null)
        val start = DriveSnapshot.LogStart()
        EventLog.position = { drive.copy(startTime = h.nowMs).fix(67.625, -89.875) }
        repeat(2) {
            h.start()
            EventLog.emit("change") { put("what", "during") }
        }
        val cutoff = DriveSnapshot.LogCutoff(start)
        val route = points + points.last().copy(lat = 67.625, lng = -89.875, timestamp = h.nowMs)
        DiagnosticExporter.export(ctx, DriveSnapshot(drive.copy(startTime = h.nowMs, endTime = 0),
            route, positionEndMs = h.nowMs, cutoff = cutoff))
        val lines = written("openrs_diag_").events().values.flatMap { it.lines() }
            .filter { it.contains("\"k\":\"change\"") }.map { JSONObject(it) }
        assertEquals(listOf("before", "during", "during"), lines.map { it.getString("what") })
        assertEquals(listOf(null, 67.625, 67.625), lines.map { it.optJSONArray("pos")?.optDouble(0) })
    }

    @Test fun aPositionLookupCrossingStartCannotPutTheOldFixInTheNewQueue() {
        EventLog.position = { DriveSnapshot.LogStart(); drive.fix(12.125, -45.375) }
        EventLog.emit("change") { put("what", "delayed") }
        EventLog.position = { drive.fix(67.625, -89.875) }
        EventLog.emit("change") { put("what", "current") }
        val rows = h.events().filter { it.getString("k") == "change" }
        assertEquals(listOf(null, 67.625), rows.map { it.optJSONArray("pos")?.optDouble(0) })
    }

    @Test fun savedZipsStripBothSidesOfASharedStopStartMillisecond() {
        val boundary = drive.endTime
        val next = drive.copy(id = 8, startTime = boundary, endTime = boundary + 2_000)
        val a = points.first().copy(timestamp = boundary - 1, lat = 12.125, lng = -45.375)
        val b = a.copy(driveId = next.id, timestamp = boundary + 1, lat = 67.625, lng = -89.875)
        val samples = listOf(a, a.copy(timestamp = boundary, lat = 13.25, lng = -46.5),
            b.copy(timestamp = boundary, lat = 68.25, lng = -88.5), b)
        KnockSessionLog.reset(h.nowMs, elapsedNanos = 0L)
        try {
            samples.forEachIndexed { i, point ->
                h.nowMs = point.timestamp
                val fix = (if (point.driveId == drive.id) drive else next).fix(point.lat, point.lng)
                EventLog.position = { fix }
                EventLog.emit("change") { put("what", "driveMode").put("to", "sample$i") }
                val elapsed = (i + 1) * 100_000_000L
                val reading = VehicleState(isConnected = true, ignCorrCyl1 = 2.5,
                    controlReceipts = ControlReceipts(eventElapsedNanos = mapOf("ignCorrCyl1" to elapsed)))
                    .markFresh("ignCorrCyl1", now = h.nowMs)
                KnockSessionLog.onState(reading, h.nowMs, KnockSessionLog.position { fix }, elapsed)
            }
            assertEquals(samples.map { it.lat }, h.events().map { it.getJSONArray("pos").getDouble(0) })
            assertEquals(samples.map { it.lat }, KnockSessionLog.events.value.map { it.lat })

            fun checkSaved(saved: DriveEntity, point: DrivePointEntity) {
                val route = listOf(point)
                val expected = samples.map { if (it == point) point.lat to point.lng else null }
                fun checkRouteAndEvents(zip: Map<String, String>) {
                    val gpx = zip.entries.single { it.key.endsWith(".gpx") }.value
                    assertTrue(gpx, "lat=\"${point.lat}\" lon=\"${point.lng}\"" in gpx)
                    val changes = zip.events().values.single().trimEnd().lines().drop(1).map { JSONObject(it) }
                    assertEquals(samples.indices.map { "sample$it" }, changes.map { it.getString("to") })
                    assertEquals(expected, changes.map { row ->
                        if (row.has("pos")) row.getJSONArray("pos").let { it.getDouble(0) to it.getDouble(1) } else null
                    })
                }
                DiagnosticExporter.export(ctx, DriveSnapshot(saved, route), DiagnosticExporter.DRIVE_SAVED)
                val garage = written("openrs_diag_")
                checkRouteAndEvents(garage)
                val csv = garage.entries.single { it.key.startsWith("drive_knock_session_") }.value
                val rows = csv.trimEnd().lines().drop(2).map { it.split(',') }
                assertEquals(samples.map { it.timestamp }, rows.map { it[0].toLong() })
                assertEquals(expected, rows.map {
                    if (it[7].isEmpty() && it[8].isEmpty()) null else it[7].toDouble() to it[8].toDouble()
                })
                DiagnosticExporter.shareDrive(ctx, saved, route, components = ExportSet.EVERYTHING.components(lapTimerFormats = false))
                checkRouteAndEvents(written("openrs_export_"))
            }
            checkSaved(drive, a)
            checkSaved(next, b)
        } finally {
            KnockSessionLog.reset()
        }
    }

    /** Two sessions: the earlier one kept on the phone, and the running one, each with a line that carries a position. */
    private fun twoSessions(selected: DriveEntity = drive) {
        EventLog.position = { selected.fix(12.5, -45.25) }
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
        assertEquals("the schema is unchanged: the files are additive", EXPORT_SCHEMA_VERSION, JSONObject(zip.getValue("manifest.json")).getInt("exportSchemaVersion"))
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

        DiagnosticExporter.export(ctx, driveSnapshot = DriveSnapshot(drive, points))
        assertTrue(written("openrs_diag_").events().values.all { it.contains("\"pos\"") })
    }

    /**
     * The kept sessions can be other drives' (20 sessions, 30 days). A position is a point of the route of the drive
     * that was being recorded when its line was written, so it stays only on lines inside the exported drive's span:
     * here the drive begins after session 1's line and ends before session 2's last one.
     */
    @Test fun `an export with one drive's route keeps no position from outside that drive`() {
        val start = DriveSnapshot.LogStart()
        val later = DriveEntity(id = 8, startTime = 1_000_010_000L, endTime = 1_000_060_000L, distanceKm = 1.0)
        twoSessions(later)                                             // lines at +2 s (session 1) and +11.5 s (session 2)
        h.nowMs += 60_000
        EventLog.emit("change") { put("what", "driveMode").put("to", "Normal") }   // +71.5 s, after the drive's end
        val pos = ""","pos":[12.500000,-45.250000]}"""
        fun positions(zip: Map<String, String>) = zip.events().values.map { text -> text.lines().drop(1).filter { it.isNotEmpty() }.map { it.endsWith(pos) } }

        DiagnosticExporter.shareDrive(ctx, later, points, components = ExportSet.EVERYTHING.components(lapTimerFormats = false))
        assertEquals(listOf(listOf(false), listOf(true, false)), positions(written("openrs_export_")))

        DiagnosticExporter.export(ctx, driveSnapshot = DriveSnapshot(later, points))
        assertEquals(listOf(listOf(false), listOf(true, false)), positions(written("openrs_diag_")))

        val recording = later.copy(endTime = 0)
        DiagnosticExporter.export(ctx, driveSnapshot = DriveSnapshot(recording, points, positionEndMs = h.nowMs,
            cutoff = DriveSnapshot.LogCutoff(start)))
        assertEquals(listOf(listOf(false), listOf(true, true)), positions(written("openrs_diag_")))

        for (snapshot in listOf(DriveSnapshot(recording, points), DriveSnapshot(later, emptyList()),
            DriveSnapshot(later.copy(hasGps = false), points))) {
            DiagnosticExporter.export(ctx, driveSnapshot = snapshot)
            assertEquals(listOf(listOf(false), listOf(false, false)), positions(written("openrs_diag_")))
        }
    }

    /**
     * A session that starts while an export runs prunes the oldest files. One that has gone since the listing is left
     * out, with the index, and the export still succeeds (a folder in the file's place stands for "can't be opened").
     */
    @Test fun `a session file that can't be opened is left out and the export still succeeds`() {
        twoSessions()
        EventLog.flush()
        h.file(1).delete(); h.file(1).mkdir()
        DiagnosticExporter.export(ctx)
        val zip = written("openrs_diag_")
        assertEquals(listOf("_s2.jsonl"), zip.events().keys.map { it.takeLast(9) })
        assertEquals(1, JSONObject(zip.entries.single { it.key.startsWith("events_index_") }.value).getJSONArray("sessions").length())
        h.file(1).delete()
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

    @Test fun legacyLogWithoutAnOwnerKeepsTheObservationButNoSavedPosition() {
        h.nowMs += 2000
        h.start()
        check(EventLog.flush())
        val legacy = """{"t":1.000,"seq":1,"k":"ui","what":"legacy","pos":[17.125000,-73.125000]}"""
        h.file(1).appendText(legacy + "\n")
        DiagnosticExporter.export(ctx, DriveSnapshot(drive, points))
        val zip = written("openrs_diag_")
        val line = zip.events().values.flatMap { it.lines() }.single { "legacy" in it }
        assertEquals("""{"t":1.000,"seq":1,"k":"ui","what":"legacy"}""", line)
        assertTrue(legacy in h.file(1).readText())
        assertTrue(zip.keys.any { it.endsWith(".gpx") })
    }

    @Test fun matchedOwnerAloneCannotRecoverALocationOutsideTheSavedRoute() {
        h.nowMs = drive.startTime + 2000
        EventLog.position = { drive.fix(67.625, -89.875) }
        EventLog.emit("change") { put("what", "orphan") }
        EventLog.position = { drive.fix(12.5, -45.25) }
        EventLog.emit("change") { put("what", "saved") }
        DiagnosticExporter.export(ctx, DriveSnapshot(drive, points))
        val zip = written("openrs_diag_")
        val rows = zip.events().values.flatMap { it.lines() }.filter { it.contains("\"k\":\"change\"") }.map { JSONObject(it) }
        assertEquals(listOf(null, 12.5), rows.map { it.optJSONArray("pos")?.optDouble(0) })
        assertTrue(zip.values.none { "67.625" in it || "-89.875" in it })
    }
}
