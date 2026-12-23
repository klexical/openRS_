package com.openrs.dash

import android.app.Application
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import com.openrs.dash.data.DriveDatabase
import com.openrs.dash.data.DriveEntity
import com.openrs.dash.data.DrivePointEntity
import com.openrs.dash.data.DtcScanEntity
import com.openrs.dash.data.SessionEntity
import com.openrs.dash.data.SnapshotEntity
import com.openrs.dash.diagnostics.DiagnosticExporter
import com.openrs.dash.diagnostics.DiagnosticLogger
import com.openrs.dash.diagnostics.EventLog
import com.openrs.dash.diagnostics.LogStorage
import com.openrs.dash.diagnostics.RawLogStore
import com.openrs.dash.diagnostics.SavedLogs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/**
 * #767, the saved logs and the production exporter on Robolectric files: an export marks the sessions it holds, a ZIP
 * cut short is not left behind, and "Clear saved logs" takes the logs and the two histories but no saved drive.
 * Made-up frames, times and positions only.
 */
@RunWith(RobolectricTestRunner::class)
class SavedLogsExportTest {
    private lateinit var root: File
    private lateinit var h: EventLogHarness
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val ctx by lazy { object : ContextWrapper(app) { override fun getFilesDir(): File = root } }
    private val dir get() = h.dir

    @Before fun setUp() {
        root = File(app.cacheDir, "savedlogs-${System.nanoTime()}").also { it.mkdirs() }
        DiagnosticLogger.rawLogFreeBytes = { Long.MAX_VALUE }
        // Several tests write a saved ZIP before any frames arrive. The event writer starts asynchronously.
        h = EventLogHarness(File(root, "diagnostics").also { check(it.mkdirs() || it.isDirectory) })
        h.start()
        DiagnosticExporter.clearExportError()
    }
    @After fun tearDown() {
        SavedLogs.resetForTest()
        h.close(); DiagnosticLogger.resetRawLogSeams(); root.deleteRecursively()
        com.openrs.dash.ui.UserPrefsStore.resetForTest()
        app.getSharedPreferences("openrs_settings", 0).edit().clear().commit()
    }

    private fun frames(n: Int) { repeat(n) { DiagnosticLogger.logUnknownFrame(0x123, byteArrayOf(it.toByte())) }; DiagnosticLogger.flushSlcan() }
    private fun zips() = dir.listFiles { f -> f.name.endsWith(".zip") }.orEmpty().map { it.name }
    private fun item(kind: LogStorage.Kind) = LogStorage.items(dir).single { it.kind == kind }

    /** Room refuses the main thread, and the app clears from a background thread too. */
    private fun <T> offMain(block: () -> T): T {
        var out: Result<T>? = null
        Thread { out = runCatching(block) }.apply { start(); join() }
        return out!!.getOrThrow()
    }

    private val drive = DriveEntity(id = 7, startTime = 1_000_000_000L, endTime = 1_000_060_000L, distanceKm = 1.0)
    private val points = listOf(DrivePointEntity(driveId = 7, timestamp = 1_000_001_000L, lat = 12.5, lng = -45.25, speedKph = 30.0, rpm = 1800))

    @Test fun `an export marks the raw log and the event log it holds, and a session written to afterwards is unexported again`() {
        frames(5)
        EventLog.emit("ui") { put("what", "x") }
        // emit queues the write. Wait for the writer before inspecting the directory.
        assertTrue("event log writer did not flush", EventLog.flush())
        assertFalse(item(LogStorage.Kind.RAW_LOG).exported)
        assertFalse(item(LogStorage.Kind.EVENT_LOG).exported)

        DiagnosticExporter.export(ctx)        // its Uri is null here (no FileProvider path for the test folder); the ZIP is written
        assertEquals(1, zips().count { it.startsWith("openrs_diag_") })
        assertTrue("the raw log went into the ZIP", item(LogStorage.Kind.RAW_LOG).exported)
        assertTrue("the event log went into the ZIP", item(LogStorage.Kind.EVENT_LOG).exported)

        // The session goes on: what is written now is in no ZIP
        val rawDir = item(LogStorage.Kind.RAW_LOG).path
        frames(5)
        rawDir.listFiles { f -> f.name.endsWith(".gz") }!!.forEach { it.setLastModified(it.lastModified() + 5_000) }
        h.file(1).setLastModified(h.file(1).lastModified() + 5_000)
        assertFalse(item(LogStorage.Kind.RAW_LOG).exported)
        assertFalse(item(LogStorage.Kind.EVENT_LOG).exported)
    }

    @Test fun `a drive export marks the sessions it holds too`() {
        frames(5)
        DiagnosticExporter.shareDrive(ctx, drive, points)
        assertEquals(1, zips().count { it.startsWith("openrs_export_") })
        assertTrue(item(LogStorage.Kind.RAW_LOG).exported)
        assertTrue(item(LogStorage.Kind.EVENT_LOG).exported)
    }

    /** A crash "file" that cannot be read stops the ZIP after its first entries. Before: the half-written ZIP stayed, and was shared space no rule counted as cut short. */
    @Test fun `an export that fails part-way leaves no ZIP behind and marks nothing as exported`() {
        frames(5)
        File(dir, "crash_telemetry_unreadable.json").mkdirs()
        assertEquals(null, DiagnosticExporter.export(ctx))
        DiagnosticExporter.shareDrive(ctx, drive, points)
        assertEquals(emptyList<String>(), zips())
        assertFalse(item(LogStorage.Kind.RAW_LOG).exported)
        assertFalse(item(LogStorage.Kind.EVENT_LOG).exported)
    }

    /**
     * The application starts the storage check before anything has loaded the saved settings. Before: the first check
     * ran on the defaults (30 days, 1 GB) and deleted what the user's own choice keeps.
     */
    @Test fun `the first check at app start uses the saved settings, not the defaults`() {
        com.openrs.dash.ui.UserPrefsStore.update(ctx) { it.copy(logKeepDays = 0, logStorageLimitMb = 5120) }
        com.openrs.dash.ui.UserPrefsStore.resetForTest()                    // a new process: nothing loaded yet
        val old = File(dir, "openrs_diag_20260101_000000.zip").also { it.writeText("x"); it.setLastModified(System.currentTimeMillis() - 40 * LogStorage.DAY_MS) }
        SavedLogs.init(ctx)
        SavedLogs.awaitIdle()
        assertTrue("kept: the user chose Until storage is full", old.exists())

        com.openrs.dash.ui.UserPrefsStore.update(ctx) { it.copy(logKeepDays = 30) }
        SavedLogs.request(); SavedLogs.awaitIdle()
        assertFalse("and a 30-day choice deletes it", old.exists())
    }

    /**
     * Before: the check loaded the saved settings into the settings store from its own thread whenever the store was
     * not loaded, and so replaced what the app held (in a full test run a choice just stored by SAVE read as the old one).
     */
    @Test fun `a storage check reads the saved settings itself and leaves the settings the app holds alone`() {
        app.getSharedPreferences("openrs_settings", 0).edit().putInt(com.openrs.dash.ui.AppSettings.KEY_LOG_KEEP_DAYS, 90).commit()
        val old = File(dir, "openrs_diag_20260101_000000.zip").also { it.writeText("x"); it.setLastModified(System.currentTimeMillis() - 40 * LogStorage.DAY_MS) }
        SavedLogs.init(ctx)
        SavedLogs.awaitIdle()
        assertTrue("the saved 90 days decided, not the store's 30", old.exists())
        assertEquals("the store is as it was", com.openrs.dash.ui.UserPrefs(), com.openrs.dash.ui.UserPrefsStore.prefs.value)
        assertTrue("and loading it is still the app's to do", com.openrs.dash.ui.UserPrefsStore.ensureLoaded { com.openrs.dash.ui.UserPrefs() })
    }

    @Test fun `clearing takes the log files, the connection history and the fault-scan history, and no saved drive`() {
        frames(5)
        DiagnosticExporter.export(ctx)
        h.start()                                           // a second session: the first one's logs are now saved ones
        frames(3)
        File(dir, "crash_telemetry_1.json").writeText("{}")
        val dao = DriveDatabase.getInstance(app).driveDao()
        val open = offMain {
            dao.insertDrive(drive.copy(id = 0))
            val ended = dao.insertSession(SessionEntity(startTime = 1_000, endTime = 2_000))
            dao.insertSnapshot(SnapshotEntity(sessionId = ended, timestamp = 1_500))
            dao.insertDtcScan(DtcScanEntity(timestamp = 1_000, moduleCount = 6, totalCodes = 0))
            dao.insertSession(SessionEntity(startTime = 3_000)).also { dao.insertSnapshot(SnapshotEntity(sessionId = it, timestamp = 3_500)) }
        }
        val drivesBefore = offMain { dao.getDriveCount() }
        assertTrue(drivesBefore >= 1)

        offMain { SavedLogs.clear(ctx) }

        assertEquals(emptyList<String>(), zips())
        assertEquals("only the running session's raw log", listOf(2), RawLogStore.sessions(File(dir, RawLogStore.DIR)).map { it.number })
        assertEquals("only the running session's event log", listOf("session_2.jsonl"),
            File(dir, EventLog.DIR).listFiles { f -> f.name.endsWith(".jsonl") }!!.map { it.name })
        assertFalse(File(dir, "crash_telemetry_1.json").exists())
        assertEquals("the connection still open keeps its row and snapshots", listOf(open), offMain { dao.getRecentSessions(10).map { it.id } })
        assertEquals(1, offMain { dao.getSnapshots(open).size })
        assertEquals(0, offMain { dao.getDtcScanCount() })
        assertEquals("saved drives stay", drivesBefore, offMain { dao.getDriveCount() })
        // The running session still records
        frames(2)
        assertEquals(5, RawLogStore.sessions(File(dir, RawLogStore.DIR)).single().let { s ->
            java.io.ByteArrayOutputStream().also { RawLogStore.copy(s, it) }.toString("UTF-8").lines().count { it.startsWith("(") }
        })
    }
}
