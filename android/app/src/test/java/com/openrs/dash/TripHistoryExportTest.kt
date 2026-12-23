package com.openrs.dash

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
import com.openrs.dash.data.DriveDatabase
import com.openrs.dash.data.DriveEntity
import com.openrs.dash.data.DrivePointEntity
import com.openrs.dash.data.VehicleState
import com.openrs.dash.diagnostics.DiagnosticExporter
import com.openrs.dash.diagnostics.ExportProgress
import com.openrs.dash.diagnostics.ExportSet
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
    private val rec = h.recorder(hold)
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
}
