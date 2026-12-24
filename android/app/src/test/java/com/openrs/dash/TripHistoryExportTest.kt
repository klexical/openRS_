package com.openrs.dash

import android.os.SystemClock
import com.openrs.dash.demo.DemoMode
import com.openrs.dash.ui.ThermalLimits
import com.openrs.dash.ui.ThermalReadinessEngine
import com.openrs.dash.ui.ThermalReadinessSession
import com.openrs.dash.ui.ThermalVerdict
import com.openrs.dash.ui.UserPrefsStore
import kotlinx.coroutines.flow.MutableStateFlow
import android.location.Location
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.platform.WindowRecomposerFactory
import androidx.compose.ui.platform.WindowRecomposerPolicy
import androidx.compose.ui.platform.createLifecycleAwareWindowRecomposer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ThreadContextElement
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import androidx.compose.ui.semantics.SemanticsActions
import com.openrs.dash.can.CanDecoder
import com.openrs.dash.data.ControlReceipts
import com.openrs.dash.data.KnockSessionLog
import com.openrs.dash.data.DriveDatabase
import com.openrs.dash.data.DriveEntity
import com.openrs.dash.data.DrivePointEntity
import com.openrs.dash.data.VehicleState
import com.openrs.dash.diagnostics.DiagnosticExporter
import com.openrs.dash.diagnostics.ExportProgress
import com.openrs.dash.diagnostics.ExportSet
import com.openrs.dash.diagnostics.EventLog
import kotlinx.coroutines.runBlocking
import com.openrs.dash.ui.UserPrefs
import com.openrs.dash.ui.trip.TripPage
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.zip.ZipFile

/** Press TRIP's real HISTORY controls and read back the resulting ZIP. Synthetic readings, GPS and clock. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w411dp-h914dp-xxhdpi", application = OpenRSDashApp::class)
class TripHistoryExportTest {
    private val h = RecorderHarness()
    private val hold = RecorderHarness.Hold("getPoints", armed = false)
    private val research = RecorderHarness.Hold("insertKnockEvents", armed = false, after = true)
    private val pointWrite = RecorderHarness.Hold("insertPoints", armed = false)
    private val rec = h.recorder(holds = listOf(hold, research, pointWrite))
    private val database = DriveDatabase::class.java.getDeclaredField("INSTANCE").apply { isAccessible = true }
    private val holder = OpenRSDashApp::class.java.getDeclaredField("recorderHolder").apply { isAccessible = true }
    private val oldDatabase = database.get(null)
    private val oldHolder = holder.get(h.app)

    @Before fun install() {
        // TripPage and the exporter look up these two app singletons. Give both the harness's real Room recorder.
        database.set(null, h.db)
        holder.set(h.app, lazyOf(rec))
        assertSame(rec, OpenRSDashApp.instance.driveRecorder)
        assertSame(h.db, DriveDatabase.getInstance(h.app))
        rec.onConnectionBack()
    }

    @After fun close() {
        pointWrite.release.countDown()
        research.release.countDown()
        hold.release.countDown()
        try {
            h.join(rec.stopDrive())
            rec.durabilityBarrier()?.let(h::join)
        } finally {
            holder.set(h.app, oldHolder)
            database.set(null, oldDatabase)
            h.close()
            DiagnosticExporter.clearExportError()
        }
    }

    private fun start(): Long {
        val opened = h.gps.opened.get()
        with(h) { rec.recording() }
        check(h.waitUntil { h.gps.opened.get() > opened })
        return rec.driveState.value.driveId
    }

    private fun rpm(value: Int) {
        val vs = h.vs.value
        val frame = vs.copy(rpm = value.toDouble(), controlReceipts = vs.controlReceipts.copy(
            rpmReceiptNanos = System.nanoTime(), baroReceiptMs = h.now, tripRpm = null))
        h.vs.value = checkNotNull(rec.motionAdmission()).stamp(CanDecoder.ID_ENGINE_RPM, frame)
        rec.onRpmFrame(h.vs.value)
    }

    private fun fix(speed: Double, lat: Double) {
        val before = rec.driveState.value
        h.vs.value = h.vs.value.copy(speedKph = speed).carValuesCurrent(h.now)
        check(h.gps.current!!.trySend(Location("test").apply { latitude = lat; longitude = -0.1; time = h.now }).isSuccess)
        check(h.waitUntil { h.dao.getPointCount(before.driveId) == before.totalPointCount + 1 })
    }

    private fun history(block: TripUiProbe.(Long) -> Unit) {
        val id = start()
        rpm(2000)
        fix(30.0, 51.5)
        check(h.waitUntil { h.dao.getDrive(id)?.peakRpm == 2000 })
        h.now += 300
        rpm(4000)
        h.now += 700
        rpm(2000)
        fix(90.0, 51.501)
        val checkpoint = h.dao.getDrive(id)!!
        assertEquals(2000, checkpoint.peakRpm)
        assertEquals(30.0, checkpoint.avgSpeedKph, 0.0)
        assertEquals(4000.0, rec.driveState.value.peakRpm, 0.0)
        TripUiProbe.with({
            TripPage(rec.driveState.collectAsState().value, VehicleState(isConnected = true), UserPrefs(), settled = false)
        }) {
            tap("HISTORY")
            block(id)
        }
    }

    private fun TripUiProbe.confirm() {
        // The sheet heading and the button both read EXPORT LOGS.
        val sheet = checkNotNull(windowWith(ExportSet.SHEET_TITLE))
        tapNode(nodes(sheet).last { textOf(it) == ExportSet.EXPORT_BUTTON })
    }

    private fun zips(kind: String) = File(h.app.filesDir, "diagnostics")
        .listFiles { f -> f.name.startsWith("openrs_${kind}_") && f.extension == "zip" }.orEmpty()

    private fun readZip(kind: String): Map<String, String> {
        check(h.waitUntil { zips(kind).isNotEmpty() && DiagnosticExporter.exportProgress.value !is ExportProgress.Packaging }) {
            "No completed $kind ZIP, progress ${DiagnosticExporter.exportProgress.value}"
        }
        return ZipFile(zips(kind).single()).use { zip ->
            zip.entries().toList().associate { it.name to zip.getInputStream(it).readBytes().toString(Charsets.UTF_8) }
        }
    }

    private fun checkDrive(files: Map<String, String>, end: Long, prefix: String = "drive_") {
        val entries = files.filterKeys { it.startsWith(prefix) }.entries
        val csv = entries.single { it.key.endsWith(".csv") }.value
        val rows = csv.trimEnd().lines().drop(2).map { it.split(',') }
        assertEquals(listOf(30.0 to 2000, 90.0 to 2000), rows.map { it[3].toDouble() to it[4].toInt() })
        val summary = entries.single { "summary" in it.key }.value
        assertEquals(summary, end == 0L, "IN PROGRESS" in summary)
        assertTrue(summary, "Distance    : 0.11 km" in summary)
        assertTrue(summary, "Avg Speed   : 60.0 km/h" in summary)
        assertTrue(summary, "Peak RPM    : 4000" in summary)
        val profile = JSONObject(entries.single { "profile" in it.key }.value).getJSONObject("drive")
        assertEquals(end, profile.getLong("endTime"))
        assertEquals(0.111, profile.getDouble("distanceKm"), 0.001)
        assertEquals(60.0, profile.getDouble("avgSpeedKph"), 0.0)
        assertEquals(4000, profile.getInt("peakRpm"))
    }

    @Test fun activeCardExportIncludesBothFixesAndBetweenFixPeak() = history { id ->
        tap("ACTIVE")
        tap("EXPORT")
        confirm()
        checkDrive(readZip("export"), 0L)
        assertEquals(2000, h.dao.getDrive(id)!!.peakRpm)
        assertTrue(rec.driveState.value.isRecording)
    }

    private fun startNextDrive() {
        h.now++
        start()
        rpm(6100)
        fix(55.0, 52.0)
    }

    @Test fun heldMenuExportUsesOriginalFinalRowAfterStopAndRestart() = history { id ->
        tapNode(byDescription("Drive actions").single())
        tap("EXPORT")
        h.now += 2500
        val end = h.now
        h.join(rec.stopDrive())
        assertEquals(end, h.dao.getDrive(id)!!.endTime)
        startNextDrive()
        settle()
        confirm()
        checkDrive(readZip("export"), end)
    }

    @Test fun heldExportWaitsForOriginalStopWhileNextDriveRecords() = history { id ->
        tap("ACTIVE")
        tap("EXPORT")
        hold.armed = true
        h.now += 2500
        val end = h.now
        val saving = rec.stopDrive()
        try {
            hold.awaitEntered()
            startNextDrive()
            assertEquals(0L, h.dao.getDrive(id)!!.endTime)
            confirm()
        } finally {
            hold.release.countDown()
            h.join(saving)
        }
        checkDrive(readZip("export"), end)
    }

    @Test fun stopAndRestartDuringSnapshotKeepOriginalFinalRow() = history { id ->
        tap("ACTIVE")
        tap("EXPORT")
        hold.armed = true
        h.now += 2500
        val end = h.now
        try {
            confirm()
            // Hold the recorder's point read. A path bypassing the recorder goes straight to writing its ZIP.
            check(h.waitUntil { hold.entered.count == 0L || zips("export").isNotEmpty() })
            h.join(rec.stopDrive())
            assertEquals(end, h.dao.getDrive(id)!!.endTime)
            startNextDrive()
        } finally {
            hold.release.countDown()
        }
        checkDrive(readZip("export"), end)
    }

    @Test fun batchKeepsSavedDriveAndSnapshotsActiveMember() {
        val saved = h.dao.insertDrive(DriveEntity(startTime = h.now - 5000, endTime = h.now - 1000,
            name = "Saved drive", peakRpm = 1200))
        h.dao.insertPoints(listOf(DrivePointEntity(driveId = saved, timestamp = h.now - 2000,
            lat = 52.0, lng = -0.1, speedKph = 15.0, rpm = 1200)))
        history { id ->
            val card = checkNotNull(clickable(checkNotNull(nodeWithText("ACTIVE"))))
            card.config[SemanticsActions.OnLongClick].action!!.invoke()
            settle()
            tap("Saved drive")
            assertTrue(allTexts().toString(), "2 SELECTED" in allTexts())
            tap("EXPORT")
            val files = readZip("batch")
            val savedSummary = files.entries.single { it.key.startsWith("drive_${saved}_") && "summary" in it.key }.value
            assertTrue(savedSummary, "Peak RPM    : 1200" in savedSummary && "IN PROGRESS" !in savedSummary)
            checkDrive(files, 0L, "drive_${id}_")
        }
    }

    private fun savedDrive(name: String, secondsAgo: Int, latitude: Double, rpm: Int): Long {
        val at = h.now - secondsAgo * 1000L
        val id = h.dao.insertDrive(DriveEntity(startTime = at, endTime = at + 3000, name = name, peakRpm = rpm))
        h.dao.insertPoints((1..2).map { n ->
            DrivePointEntity(driveId = id, timestamp = at + n * 1000, lat = latitude,
                lng = -0.1 + n / 1000.0, speedKph = 20.0, rpm = rpm)
        })
        return id
    }

    // Pause exactly the next IO launch from this composition. Subsequent Room reads stay free to finish.
    private class ShareGate : ThreadContextElement<Unit>, AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<ShareGate>
        val armed = AtomicBoolean()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        override fun updateThreadContext(context: CoroutineContext) {
            if (context[ContinuationInterceptor] === Dispatchers.IO && armed.compareAndSet(true, false)) {
                started.countDown()
                release.await(15, TimeUnit.SECONDS)
            }
        }
        override fun restoreThreadContext(context: CoroutineContext, oldState: Unit) = Unit
    }

    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, androidx.compose.ui.InternalComposeUiApi::class)
    @Test fun delayedHistorySummaryShareCannotPickUpTheNextSummaryRoute() {
        val gate = ShareGate()
        savedDrive("First route", 10, 51.125, 2100)
        savedDrive("Other route", 20, 67.625, 4100)
        WindowRecomposerPolicy.withFactory(WindowRecomposerFactory { it.createLifecycleAwareWindowRecomposer(gate) }) {
            TripUiProbe.with({
                TripPage(rec.driveState.collectAsState().value, VehicleState(isConnected = true), UserPrefs(), settled = false)
            }) {
                tap("HISTORY")
                tapNode(byDescription("Drive actions").first())
                tap("SUMMARY")
                check(windowWith("TELEMETRY") != null) { allTexts().toString() }
                try {
                    gate.armed.set(true)
                    tap("SHARE")
                    check(gate.started.await(3, TimeUnit.SECONDS)) { "SHARE did not enter IO" }
                    tapNode(byDescription("Drive actions").last())
                    tap("SUMMARY")
                    check(windowWith("TELEMETRY") != null && "4100" in allTexts()) { allTexts().toString() }
                } finally { gate.release.countDown() }
                val zip = readZip("export")
                val summary = zip.entries.single { "drive_summary_" in it.key }.value
                assertTrue(summary, "Peak RPM    : 2100" in summary)
                val route = zip.entries.single { it.key.endsWith(".gpx") }.value
                assertTrue("Wrong route in the first summary: $route", "51.125" in route && "67.625" !in route)
                assertTrue(zip.values.none { "67.625" in it })
            }
        }
    }

    @Test fun deletingOneSelectedDriveCannotSilentlyExportTheRest() {
        savedDrive("First route", 10, 51.125, 2100)
        val other = savedDrive("Other route", 20, 67.625, 4100)
        TripUiProbe.with({
            TripPage(rec.driveState.collectAsState().value, VehicleState(isConnected = true), UserPrefs(), settled = false)
        }) {
            tap("HISTORY")
            val card = generateSequence(checkNotNull(nodeWithText("First route"))) { it.parent }
                .first { it.config.contains(SemanticsActions.OnLongClick) }
            card.config[SemanticsActions.OnLongClick].action!!.invoke()
            settle()
            tap("Other route")
            check("2 SELECTED" in allTexts())
            h.dao.deleteDrive(other)
            settle()
            check("Other route" !in allTexts() && "2 SELECTED" in allTexts()) { allTexts().toString() }
            tap("EXPORT")
            check(h.waitUntil { zips("batch").isNotEmpty() || DiagnosticExporter.exportProgress.value is ExportProgress.Error })
            assertEquals("A partial batch must not be shared", 0, zips("batch").size)
            assertTrue(DiagnosticExporter.exportProgress.value is ExportProgress.Error)
        }
    }

    @Test fun savedOverlapLatestByStartIsSecondDrive() = savedOverlap(30_000, 45_000, 90_000)
    @Test fun savedOverlapLatestByStartIsFirstDrive() = savedOverlap(5_000, 45_000, 60_000)
    @Test fun savedOverlapAtDifferentInteriorTimes() = savedOverlap(68_000, 69_500, 72_000, 69_999)
    @Test fun savedNonOverlappingRoutesKeepTheirOwnPositions() = savedOverlap(75_000, 80_000, 90_000)

    private fun savedOverlap(secondStart: Long, secondFix: Long, secondEnd: Long, firstFix: Long = 45_000) {
        // Robolectric gives each test new files under the same authority. Reattach the
        // manifest provider so the chooser resolves the current sandbox's ZIP root.
        val info = checkNotNull(h.app.packageManager.resolveContentProvider(h.app.packageName + ".provider", android.content.pm.PackageManager.GET_META_DATA))
        androidx.core.content.FileProvider().attachInfo(h.app, info)
        val log = EventLogHarness(File(h.app.filesDir, "diagnostics"))
        val zero = h.now
        fun at(offset: Long) { h.now = zero + offset; log.nowMs = h.now }
        at(0)
        log.start()
        EventLog.position = { rec.logPosition() }
        KnockSessionLog.reset(zero, 0L)
        val lat = listOf(12.125, 67.625)
        val lng = listOf(-45.375, -89.875)
        fun record(n: Int, begin: Long, capture: Long, end: Long): DriveEntity {
            at(begin)
            val id = start()
            at(capture)
            check(h.gps.current!!.trySend(Location("test").apply {
                latitude = lat[n]; longitude = lng[n]; time = h.now
            }).isSuccess)
            check(h.waitUntil { rec.driveState.value.totalPointCount == 1 })
            EventLog.emit("change") { put("what", "driveMode").put("to", "route$n") }
            val elapsed = (n + 1) * 100_000_000L
            val reading = VehicleState(isConnected = true, ignCorrCyl1 = 2.5,
                controlReceipts = ControlReceipts(eventElapsedNanos = mapOf("ignCorrCyl1" to elapsed)))
                .markFresh("ignCorrCyl1", now = h.now)
            val position = KnockSessionLog.position { checkNotNull(rec.logPosition()) }
            KnockSessionLog.onState(reading, h.now, position, elapsed)
            at(end)
            h.join(rec.stopDrive())
            return checkNotNull(h.dao.getDrive(id)).also {
                assertEquals(zero + begin, it.startTime)
                assertEquals(zero + end, it.endTime)
            }
        }
        try {
            val saved = listOf(record(0, 10_000, firstFix, 70_000), record(1, secondStart, secondFix, secondEnd))
            assertEquals(lat, KnockSessionLog.events.value.map { it.lat })
            assertEquals(lat, log.events().filter { it.optString("what") == "driveMode" }
                .map { it.getJSONArray("pos").getDouble(0) })
            // Reopen the event log before exporting saved rows. No active recorder
            // or in-memory log boundary may be needed to prove position ownership.
            log.start()
            val leaks = mutableListOf<String>()
            fun inspect(n: Int, kind: String) {
                val zip = readZip(kind)
                assertTrue(zip.values.none { "\"_drive\"" in it })
                val route = zip.entries.single { it.key.endsWith(".gpx") }.value
                assertTrue(route, "lat=\"" + lat[n] + "\" lon=\"" + lng[n] + "\"" in route)
                val events = zip.filterKeys { it.startsWith("events_") && it.endsWith(".jsonl") }
                    .values.flatMap { it.lines() }.filter { it.contains("\"what\":\"driveMode\"") }.map { JSONObject(it) }
                assertEquals(listOf("route0", "route1"), events.map { it.getString("to") })
                assertEquals(lat[n], events[n].getJSONArray("pos").getDouble(0), 0.0)
                if (kind == "diag") {
                    val rows = zip.entries.single { it.key.startsWith("drive_knock_session_") }.value
                        .trimEnd().lines().drop(2).map { it.split(',') }
                    assertEquals(2, rows.size)
                    assertEquals(lat[n], rows[n][7].toDouble(), 0.0)
                }
                for ((name, contents) in zip) {
                    if (lat[1 - n].toString() in contents || lng[1 - n].toString() in contents)
                        leaks += "$kind route$n $name"
                }
                check(zips(kind).single().delete()) // only this fixture's generated archive
            }
            for (n in saved.indices) {
                runBlocking(Dispatchers.IO) {
                    DiagnosticExporter.shareHistoryDrive(h.app, saved[n], ExportSet.EVERYTHING.components(false))
                }
                inspect(n, "export")
            }
            val latestIndex = if (secondStart > 10_000) 1 else 0
            assertEquals(saved[latestIndex].id, h.dao.latestFinishedDrive()!!.id)
            assertTrue(runBlocking(Dispatchers.IO) { DiagnosticExporter.share(h.app) })
            inspect(latestIndex, "diag")
            assertEquals("foreign position in saved ZIP", emptyList<String>(), leaks)
        } finally {
            log.close()
            KnockSessionLog.reset()
        }
    }

    private fun researchFix(lat: Double, degrees: Double) {
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(100))
        val elapsed = android.os.SystemClock.elapsedRealtimeNanos()
        val old = h.vs.value
        h.vs.value = old.copy(ignCorrCyl1 = degrees, controlReceipts = old.controlReceipts.copy(
            eventElapsedNanos = mapOf("ignCorrCyl1" to elapsed))).markFresh("ignCorrCyl1", now = h.now)
        check(h.gps.current!!.trySend(Location("test").apply { latitude = lat; longitude = -0.1; time = h.now }).isSuccess)
    }

    private fun routeZip(id: Long, batch: Boolean): Map<String, String> {
        val kind = if (batch) "batch" else "export"
        runBlocking(Dispatchers.IO) {
            if (batch) DiagnosticExporter.shareHistoryDrives(h.app, listOf(id))
            else DiagnosticExporter.shareHistoryDrive(h.app, checkNotNull(h.dao.getDrive(id)), ExportSet.DRIVE.components(false))
        }
        val files = readZip(kind)
        check(zips(kind).single().delete()) // only this fixture's ZIP
        return files
    }

    private fun researchRows(files: Map<String, String>) = files.filterKeys { "knock" in it && it.endsWith(".csv") }
        .values.flatMap { csv -> csv.trimEnd().lines().drop(2).map { it.split(',') } }

    // At this barrier the real Room INSERT has committed, but the recorder has not published its route point.
    private fun heldResearch(first: Boolean, batch: Boolean, back: Long = 0, repeatPosition: Boolean = false) {
        val id = start()
        h.now += 2000
        if (!first) {
            researchFix(51.125, 2.5)
            check(h.waitUntil { rec.driveState.value.totalPointCount == 1 })
            rec.addBookmark("published")
            check(h.waitUntil { h.dao.getBookmarks(id).size == 1 })
        }
        val previous = if (first) 0 else 1
        research.armed = true
        h.now -= back
        researchFix(if (repeatPosition) 51.125 else 62.875, 3.5)
        research.awaitEntered()
        try {
            assertEquals(previous + 1, h.dao.getKnockEvents(id).size)
            assertEquals(previous, rec.driveState.value.totalPointCount)
            val files = routeZip(id, batch)
            val rows = researchRows(files)
            assertEquals(if (first) emptyList() else listOf("2.50"), rows.map { it[1] })
            if (!first) assertEquals("51.125000", rows.single()[7])
            assertTrue(files.keys.toString(), files.values.none { "62.875" in it })
            if (first) assertTrue(files.keys.none { it.endsWith(".gpx") })
        } finally {
            research.release.countDown()
        }
        check(h.waitUntil { rec.driveState.value.totalPointCount == previous + 1 })
        h.now += 1000
        h.join(rec.stopDrive())
        val saved = researchRows(routeZip(id, batch))
        assertEquals(previous + 1, saved.size)
        assertEquals(if (repeatPosition) "51.125000" else "62.875000", saved.single { it[1] == "3.50" }[7])
    }

    @Test fun firstCommittedResearchCannotPrecedeRoute() = heldResearch(first = true, batch = false)
    @Test fun firstCommittedResearchCannotPrecedeBatchRoute() = heldResearch(first = true, batch = true)
    @Test fun publishedRouteExcludesLaterResearchWithEarlierTime() = heldResearch(false, false, back = 500)
    @Test fun batchUsesResearchIdentityEvenAtIdenticalTimeAndPlace() = heldResearch(false, true, repeatPosition = true)

    @Test fun frozenRouteCannotGainLaterResearchOrMarks() {
        val id = start()
        h.now += 2000
        researchFix(51.125, 2.5)
        check(h.waitUntil { rec.driveState.value.totalPointCount == 1 })
        rec.addBookmark("earlier mark")
        check(h.waitUntil { h.dao.getBookmarks(id).size == 1 })
        val snapshot = checkNotNull(runBlocking { rec.snapshotActiveDrive() })
        // Same location and same wall millisecond. Route membership alone cannot isolate these observations.
        researchFix(51.125, 3.5)
        check(h.waitUntil { rec.driveState.value.totalPointCount == 2 })
        rec.addBookmark("later mark")
        check(h.waitUntil { h.dao.getBookmarks(id).size == 2 })
        runBlocking(Dispatchers.IO) { DiagnosticExporter.shareDrive(h.app, snapshot, components = ExportSet.DRIVE.components(false)) }
        val files = readZip("export")
        assertTrue(files.values.any { "earlier mark" in it })
        assertTrue(files.values.none { "later mark" in it })
        assertEquals(listOf("2.50"), researchRows(files).map { it[1] })
    }

    @Test fun pendingPositionIsVisibleOnlyOnLiveMap() {
        start()
        h.now += 2000
        research.armed = true
        researchFix(62.875, 2.5)
        research.awaitEntered()
        try {
            val state = rec.driveState.value
            val car = com.openrs.dash.data.CarPosition
            assertEquals(62.875, car.shown(state, null, h.now)!!.latitude, 0.0)
            assertEquals(null, car.forLog(state, h.now))
            assertEquals(null, rec.markNow()!!.location)
        } finally { research.release.countDown() }
        check(h.waitUntil { rec.driveState.value.totalPointCount == 1 })
        assertEquals(62.875, rec.markNow()!!.location!!.latitude, 0.0)
    }

    @Test fun savedResearchWithoutMatchingDurableFixRetainsValuesOnly() {
        val id = savedDrive("old", 15, 51.125, 1700)
        val point = h.dao.getPoints(id).first()
        val row = com.openrs.dash.data.KnockEventEntity(driveId = id, timestamp = point.timestamp, krDeg = 2.5,
            rpm = 1700, boostPsi = 1.0, lat = point.lat, lng = point.lng)
        h.dao.insertKnockEvents(listOf(row, row.copy(krDeg = 3.5, lat = 62.875)))
        for (batch in listOf(false, true)) {
            val files = routeZip(id, batch)
            val rows = researchRows(files)
            assertEquals(2, rows.size)
            assertEquals(point.lat, rows.single { it[1] == "2.50" }[7].toDouble(), 0.0)
            assertEquals(listOf("", ""), rows.single { it[1] == "3.50" }.slice(7..8))
            assertTrue(files.values.none { "62.875" in it })
        }
        assertEquals(62.875, h.dao.getKnockEvents(id).single { it.krDeg == 3.5 }.lat!!, 0.0)
    }

    @Test fun noGpsDriveExportsNoCoordinatesEvenWithPopulatedLegacyColumns() {
        val drive = DriveEntity(id = 8, startTime = 1000, endTime = 5000, hasGps = false)
        val point = DrivePointEntity(driveId = 8, timestamp = 2000, speedKph = 60.0, rpm = 1500,
            boostPsi = 1.0, lat = 62.875, lng = -50.125)
        val mark = com.openrs.dash.data.DriveBookmarkEntity(driveId = 8, timestamp = 2001,
            lat = point.lat, lng = point.lng, label = "observed")
        val profile = com.openrs.dash.diagnostics.DriveExportBuilder.buildProfileJson(drive, listOf(point), listOf(mark))
        assertTrue(profile.contains("observed"))
        assertTrue(JSONObject(profile).getJSONArray("peaks").length() > 0)
        assertTrue(!profile.contains("62.875") && !profile.contains("-50.125"))
    }

    @Test fun pausedAndDisconnectedDotsCannotPlaceMarksOrResearchOnTheSavedRoute() {
        val id = start()
        h.now += 1000
        researchFix(51.125, 2.5)
        check(h.waitUntil { rec.driveState.value.totalPointCount == 1 })
        val car = com.openrs.dash.data.CarPosition
        fun skipped(lat: Double) {
            h.now += 300
            researchFix(lat, 3.5)
            check(h.waitUntil { car.shown(rec.driveState.value, null, h.now)?.latitude == lat })
            assertEquals(null, rec.logPosition())
            assertEquals(null, rec.markNow()!!.location)
            rec.addBookmark("observer")
        }
        rec.pauseDrive()
        skipped(62.875)
        rec.resumeDrive()
        // CanDataService.stopConnection notifies the recorder first. The old StateFlow
        // value is deliberately still connected when the intervening fix is delivered.
        rec.onConnectionLost(h.now)
        assertTrue(h.vs.value.isConnected)
        skipped(63.875)
        h.vs.value = h.vs.value.copy(isConnected = false)
        skipped(64.875)
        h.vs.value = h.vs.value.copy(isConnected = true)
        rec.onConnectionBack()
        h.now += 1000
        h.join(rec.stopDrive())
        assertEquals(1, h.dao.getPoints(id).size)
        assertTrue(h.dao.getBookmarks(id).isEmpty())
        val files = routeZip(id, batch = false)
        assertEquals("51.125000", researchRows(files).single()[7])
        assertTrue(files.values.none { "62.875" in it || "63.875" in it || "64.875" in it })
    }

    private fun tick(ms: Long = 100L): Long {
        h.now += ms
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(ms))
        return android.os.SystemClock.elapsedRealtimeNanos()
    }

    private fun gpsSample(lat: Double, at: Long, degrees: Double, wall: Long = h.now) {
        val elapsed = android.os.SystemClock.elapsedRealtimeNanos()
        val old = h.vs.value
        h.vs.value = old.copy(ignCorrCyl1 = degrees, controlReceipts = old.controlReceipts.copy(
            eventElapsedNanos = mapOf("ignCorrCyl1" to elapsed))).markFresh("ignCorrCyl1", now = h.now)
        check(h.gps.current!!.trySend(Location("test").apply {
            latitude = lat
            longitude = -0.1
            time = wall
            elapsedRealtimeNanos = at
        }).isSuccess)
    }

    // Execute every ZIP path even on the old recorder. A coordinate in the GPX, CSV,
    // research, summary or diagnostic files is a leak even if another path omits it.
    private fun checkRoute(id: Long, vararg excluded: Double) {
        check(h.waitUntil { h.dao.getPoints(id).any { it.lat == 51.25 } })
        val leaks = mutableListOf<String>()
        for (saved in listOf(false, true)) {
            if (saved) { tick(); h.join(rec.stopDrive()) }
            for (batch in listOf(false, true)) {
                val files = routeZip(id, batch)
                val route = files.entries.single { it.key.endsWith(".gpx") }.value
                assertTrue(route, "51.125" in route && "51.25" in route)
                for ((name, data) in files) if (excluded.any { it.toString() in data })
                    leaks += (if (saved) "saved" else "active") + (if (batch) " batch " else " single ") + name.substringBeforeLast('_')
                val rows = researchRows(files)
                if (rows.map { it[7] }.toSet() != setOf("51.125000", "51.250000"))
                    leaks += "research=" + rows.map { it[7] }
            }
        }
        assertEquals(emptyList<String>(), leaks)
        assertEquals(listOf(51.125, 51.25), h.dao.getPoints(id).map { it.lat })
        assertEquals(listOf(2.5, 4.5), h.dao.getKnockEvents(id).map { it.krDeg })
    }

    private fun heldGpsGap(pause: Boolean, queuedBefore: Boolean = false) {
        val id = start()
        pointWrite.armed = true
        gpsSample(51.125, tick(), 2.5)
        pointWrite.awaitEntered()
        try {
            if (queuedBefore) gpsSample(62.875, tick(), 3.5)
            tick()
            if (pause) rec.pauseDrive() else rec.onConnectionLost(h.now)
            if (!queuedBefore) gpsSample(62.875, tick(), 3.5)
            tick()
            if (pause) rec.resumeDrive() else rec.onConnectionBack()
            // This reading is already fresh when the old fix drains. It belongs to this fix only.
            gpsSample(51.25, tick(), 4.5)
        } finally { pointWrite.release.countDown() }
        checkRoute(id, 62.875)
    }

    @Test fun queuedFixCannotCrossHandPause() = heldGpsGap(pause = true)
    @Test fun queuedFixCannotCrossManualLinkLoss() = heldGpsGap(pause = false)
    @Test fun queuedActiveFixCannotChangeItsRecordingInterval() = heldGpsGap(pause = true, queuedBefore = true)
    @Test fun queuedActiveFixCannotChangeItsConnection() = heldGpsGap(pause = false, queuedBefore = true)

    @Test fun delayedOsFixCannotBeReassignedByItsDeliveryTimeOrWallClock() {
        val before = tick()
        tick()
        val id = start()
        // The delivery wall clock is current, including for old fixes.
        gpsSample(61.875, before, 1.5)
        gpsSample(51.125, tick(), 2.5)
        check(h.waitUntil { h.dao.getPoints(id).any { it.lat == 51.125 } })
        rec.pauseDrive()
        val paused = tick()
        tick()
        rec.resumeDrive()
        gpsSample(62.875, paused, 3.5)
        rec.onConnectionLost(h.now)
        val offline = tick()
        val back = tick()
        rec.onConnectionBack()
        gpsSample(63.875, offline, 3.5)
        gpsSample(64.875, back, 3.5)
        gpsSample(65.875, back + 10_000_000_000L, 3.5)
        gpsSample(51.25, tick(), 4.5)
        checkRoute(id, 61.875, 62.875, 63.875, 64.875, 65.875)
    }

    @Test fun aQueuedFixKeepsItsOriginalTimeAndObservation() {
        val id = start()
        pointWrite.armed = true
        gpsSample(51.125, tick(), 2.5)
        pointWrite.awaitEntered()
        val acquired = tick()
        val acquiredWall = h.now
        val observedWall = acquiredWall + 200L
        try {
            tick(200)
            gpsSample(51.25, acquired, 4.5, acquiredWall)
            tick(500)
            h.vs.value = h.vs.value.copy(ignCorrCyl1 = 7.5).markFresh("ignCorrCyl1", now = h.now)
        } finally { pointWrite.release.countDown() }
        check(h.waitUntil { h.dao.getPointCount(id) == 2 })
        assertEquals(observedWall, h.dao.getPoints(id).last().timestamp)
        assertEquals(observedWall, h.dao.getKnockEvents(id).last().timestamp)
        checkRoute(id)
    }

    @Test fun currentAcquisitionsRetainBothRouteAndResearch() {
        val id = start()
        gpsSample(51.125, tick(), 2.5)
        check(h.waitUntil { h.dao.getPointCount(id) == 1 })
        gpsSample(51.25, tick(), 4.5)
        checkRoute(id)
    }

    @Test fun nextDriveRejectsBothLateCallbackAndOldAcquisition() {
        val previous = start()
        val old = checkNotNull(h.gps.current)
        val acquired = tick()
        gpsSample(62.875, acquired, 3.5)
        check(h.waitUntil { h.dao.getPointCount(previous) == 1 })
        h.join(rec.stopDrive())
        tick()
        val id = start()
        old.trySend(Location("test").apply {
            latitude = 63.875; time = h.now; elapsedRealtimeNanos = tick()
        })
        gpsSample(62.875, acquired, 3.5)
        gpsSample(51.125, tick(), 2.5)
        check(h.waitUntil { h.dao.getPoints(id).any { it.lat == 51.125 } })
        gpsSample(51.25, tick(), 4.5)
        checkRoute(id, 62.875, 63.875)
        assertEquals(1, h.dao.getPointCount(previous))
    }

    @Test fun reconnectBreaksTheDistanceEvenWithNoFixDuringLoss() {
        val id = start()
        gpsSample(51.125, tick(), 2.5)
        check(h.waitUntil { h.dao.getPointCount(id) == 1 })
        tick()
        rec.onConnectionLost(h.now)
        tick()
        rec.onConnectionBack()
        gpsSample(51.25, tick(), 4.5)
        checkRoute(id)
        assertEquals(0.0, checkNotNull(h.dao.getDrive(id)).distanceKm, 0.0)
    }

    @Test fun stopWhileAnInsertIsHeldNeverDrainsUnconsumedLocations() {
        val id = start()
        pointWrite.armed = true
        gpsSample(51.125, tick(), 2.5)
        pointWrite.awaitEntered()
        val stop = try {
            gpsSample(62.875, tick(), 3.5)
            tick()
            rec.stopDrive()
        } finally { pointWrite.release.countDown() }
        h.join(stop)
        assertEquals(listOf(51.125), h.dao.getPoints(id).map { it.lat })
        for (batch in listOf(false, true)) {
            val files = routeZip(id, batch)
            assertTrue(files.values.none { "62.875" in it })
            assertEquals("51.125000", researchRows(files).single()[7])
        }
    }

    @Test fun aQueuedCheckpointIncludesOnlyRpmAdmittedThroughItsCallback() {
        val id = start()
        pointWrite.armed = true
        rpm(2100)
        gpsSample(51.125, tick(), 2.5)
        pointWrite.awaitEntered()
        try {
            tick(com.openrs.dash.service.DriveRecorder.CHECKPOINT_MS)
            rpm(3500)
            gpsSample(51.25, tick(), 4.5)
            tick()
            rpm(5400)
        } finally { pointWrite.release.countDown() }
        check(h.waitUntil { h.dao.getPointCount(id) == 2 && h.dao.getDrive(id)!!.peakRpm != 2100 })
        assertEquals(listOf(2100, 3500), h.dao.getPoints(id).map { it.rpm })
        assertEquals(3500, h.dao.getDrive(id)!!.peakRpm)
        h.join(rec.stopDrive())
        assertEquals(5400, h.dao.getDrive(id)!!.peakRpm)
    }

    // Hold the async readiness ticker while driving its real engine and publication explicitly.
    @Suppress("UNCHECKED_CAST")
    private fun thermalClock(block: (MutableStateFlow<ThermalVerdict>) -> Unit) {
        synchronized(ThermalReadinessSession) {
            val shared = ThermalReadinessSession::class.java.getDeclaredField("_verdict")
                .apply { isAccessible = true }.get(ThermalReadinessSession) as MutableStateFlow<ThermalVerdict>
            val old = shared.value
            val epoch = DemoMode::class.java.getDeclaredField("_sessionEpoch")
                .apply { isAccessible = true }.get(DemoMode) as MutableStateFlow<Int>
            val oldEpoch = epoch.value
            val prefs = UserPrefsStore.prefs.value
            try {
                // Model a completed demo session even when this class runs alone or in release.
                // Its monotonic session identity is intentionally neither assumed nor reset to zero.
                epoch.value = oldEpoch + 1
                UserPrefsStore.update(h.app) { UserPrefs(tempPreset = "street") }
                block(shared)
            } finally {
                pointWrite.release.countDown()
                research.release.countDown()
                UserPrefsStore.update(h.app) { prefs }
                epoch.value = oldEpoch
                shared.value = old
            }
        }
    }

    private fun temperatures(oil: Double) {
        val base = VehicleState(isConnected = true)
        val elapsed = SystemClock.elapsedRealtimeNanos()
        val first = CanDecoder.stampFresh(CanDecoder.ID_ENGINE_TEMPS, base,
            base.copy(oilTempC = oil, ptuTempC = 60.0), h.now, System.nanoTime(), elapsed)
        val confirmed = CanDecoder.stampFresh(CanDecoder.ID_ENGINE_TEMPS, first,
            first.copy(oilTempC = oil), h.now, System.nanoTime(), elapsed)
        h.vs.value = CanDecoder.stampFresh(CanDecoder.ID_COOLANT, confirmed,
            confirmed.copy(coolantTempC = 90.0), h.now, System.nanoTime(), elapsed)
        check(h.vs.value.recordOil)
    }

    private fun verifyReadiness(id: Long, expected: List<Boolean>) {
        check(h.waitUntil { h.dao.getPointCount(id) == expected.size })
        val firstReady = rec.driveState.value.rtrAchievedPoint?.lat
        tick()
        h.join(rec.stopDrive())
        val points = h.dao.getPoints(id)
        val files = routeZip(id, false)
        val csv = files.values.single { "race_ready" in it && it.lines().getOrNull(1)?.contains("race_ready") == true }
            .trimEnd().lines()
        val column = csv[1].split(',').indexOf("race_ready")
        val exported = csv.drop(2).map { it.split(',')[column].toBooleanStrict() }
        assertEquals(listOf(expected, expected), listOf(points.map { it.isRaceReady }, exported))
        assertEquals(points.getOrNull(expected.indexOf(true))?.lat, firstReady)
    }

    private fun queuedReadiness(delayUntilReady: Boolean) = thermalClock { shared ->
        val engine = ThermalReadinessEngine()
        fun sample(oil: Double) {
            tick(1000)
            temperatures(oil)
            shared.value = engine.evaluate(h.vs.value, ThermalLimits.from(UserPrefsStore.prefs.value),
                h.now, SystemClock.elapsedRealtime(), epoch = DemoMode.sessionEpoch.value,
                elapsedNow = SystemClock.elapsedRealtimeNanos())
        }
        val id = start()
        pointWrite.armed = true
        sample(70.0)
        gpsSample(51.125, SystemClock.elapsedRealtimeNanos(), 2.5)
        pointWrite.awaitEntered()
        try {
            repeat(10) { sample(95.0) } // second 0 through second 9 of the warm-up hold
            check(!shared.value.isReady)
            val early = SystemClock.elapsedRealtimeNanos()
            if (!delayUntilReady) gpsSample(51.25, early, 3.5)
            sample(95.0)
            check(shared.value.isReady)
            val ready = SystemClock.elapsedRealtimeNanos()
            if (delayUntilReady) gpsSample(51.25, early, 3.5)
            sample(95.0) // a further tick must not discard the start of continuous READY
            gpsSample(51.375, ready, 4.5)
        } finally { pointWrite.release.countDown() }
        verifyReadiness(id, listOf(false, false, true))
    }

    @Test fun queuedNineSecondFixCannotInheritTheTenSecondVerdict() = queuedReadiness(false)
    @Test fun providerDelayCannotBackdateReadinessBeforeTheHoldCompleted() = queuedReadiness(true)

    @Test fun queuedReadyPointSurvivesLaterLossOfReadiness() = thermalClock { shared ->
        val id = start()
        val engine = ThermalReadinessEngine()
        val limits = ThermalLimits.from(UserPrefsStore.prefs.value)
        pointWrite.armed = true
        gpsSample(51.125, tick(), 2.5)
        pointWrite.awaitEntered()
        try {
            tick()
            temperatures(95.0)
            shared.value = engine.evaluate(h.vs.value, limits, h.now, SystemClock.elapsedRealtime(),
                epoch = DemoMode.sessionEpoch.value)
            check(shared.value.isReady)
            gpsSample(51.25, tick(), 3.5)
            shared.value = ThermalVerdict.noLiveData(DemoMode.sessionEpoch.value)
        } finally { pointWrite.release.countDown() }
        verifyReadiness(id, listOf(false, true))
    }

    @Test fun staleVerdictCannotGrantReadinessAfterAProfileOrSessionChange() = thermalClock { shared ->
        val id = start()
        tick()
        temperatures(95.0)
        val prefs = UserPrefsStore.prefs.value
        shared.value = ThermalReadinessEngine().evaluate(h.vs.value, ThermalLimits.from(prefs), h.now,
            SystemClock.elapsedRealtime(), epoch = DemoMode.sessionEpoch.value)
        // The subsequent profile/session mismatch must reject a genuinely current verdict.
        check(ThermalReadinessSession.currentVerdict()?.isReady == true)
        UserPrefsStore.update(h.app) { it.copy(tempPreset = "race") }
        gpsSample(51.125, tick(), 2.5)
        check(h.waitUntil { h.dao.getPointCount(id) == 1 })
        UserPrefsStore.update(h.app) { prefs }
        h.vs.value = h.vs.value.copy(decodeSeq = VehicleState.newReadings())
        gpsSample(51.25, tick(), 3.5)
        verifyReadiness(id, listOf(false, false))
    }

    private fun changeProfile(holdResearch: Boolean, change: Boolean) = thermalClock { shared ->
        shared.value = ThermalVerdict.noLiveData(DemoMode.sessionEpoch.value)
        val id = start()
        val start = h.now
        if (!holdResearch) {
            pointWrite.armed = true
            gpsSample(51.125, tick(), 2.5)
            pointWrite.awaitEntered()
        } else research.armed = true
        val acquired = tick()
        val offset = h.now + 100L - start
        try {
            UserPrefsStore.update(h.app) { it.copy(tempPreset = "race") }
            tick()
            temperatures(115.0)
            gpsSample(51.25, acquired, 3.5)
            if (holdResearch) research.awaitEntered()
            if (change) UserPrefsStore.update(h.app) { it.copy(tempPreset = "street") }
        } finally {
            pointWrite.release.countDown()
            research.release.countDown()
        }
        check(h.waitUntil { h.dao.getPoints(id).any { it.lat == 51.25 } })
        tick()
        h.join(rec.stopDrive())
        val drive = checkNotNull(h.dao.getDrive(id))
        val saved = com.openrs.dash.data.DriveThermalReview.from(drive.thermalPeaksJson)
        val oil = checkNotNull(saved.sensor(com.openrs.dash.data.DriveThermalSensor.OIL))
        val records = listOf(false, true).map { batch ->
            val zip = routeZip(id, batch)
            JSONObject(zip.entries.single { "profile" in it.key && it.key.endsWith(".json") }.value)
                .getJSONObject("thermalRecord")
        }
        val expected = listOf("race", "CRIT", true, 115.0)
        val actual = records.map { record ->
            val entry = record.getJSONObject("sensors").getJSONObject("oil")
            listOf(entry.getString("peakProfile"), entry.getString("peakLevel"), entry.getBoolean("flagged"), entry.getDouble("peakC"))
        }
        assertEquals(listOf(expected, expected, expected), listOf(listOf(oil.peakProfile, oil.peakLevel?.name, oil.flagged, oil.peakC)) + actual)
        for (record in records) {
            val segments = record.getJSONArray("segments")
            val race = segments.getJSONObject(segments.length() - 1)
            assertEquals(offset, race.getLong("startOffsetMs"))
            assertEquals(110.0, race.getJSONObject("limits").getJSONObject("oil").getDouble("critC"), 0.0)
        }
    }

    @Test fun queuedRaceHeatCannotBeRejudgedAsStreet() = changeProfile(false, true)
    @Test fun profileCannotChangeDuringResearchInsert() = changeProfile(true, true)
    @Test fun aDelayedGpsPointAndItsThermalSegmentHaveOneTime() = changeProfile(false, false)
}
