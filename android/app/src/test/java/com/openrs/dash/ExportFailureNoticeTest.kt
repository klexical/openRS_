package com.openrs.dash

import android.app.Application
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import com.openrs.dash.data.DriveEntity
import com.openrs.dash.data.DrivePointEntity
import com.openrs.dash.diagnostics.DiagnosticExporter
import com.openrs.dash.diagnostics.DiagnosticLogger
import com.openrs.dash.diagnostics.ExportProgress
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/**
 * A failed export says so, in fixed words, and never with the exception's own text. Production exporter on Robolectric
 * files; the export fails because the app's files directory is a plain file, so no ZIP can be written. Synthetic data only.
 */
@RunWith(RobolectricTestRunner::class)
class ExportFailureNoticeTest {
    private lateinit var blocked: File
    private val ctx by lazy {
        val app = ApplicationProvider.getApplicationContext<Application>()
        object : ContextWrapper(app) { override fun getFilesDir(): File = blocked }
    }

    private val drive = DriveEntity(id = 7, startTime = 1_700_000_000_000L, endTime = 1_700_000_060_000L, distanceKm = 1.0)
    private val points = listOf(
        DrivePointEntity(driveId = 7, timestamp = 1_700_000_001_000L, lat = 51.5, lng = -0.12, speedKph = 30.0, rpm = 1800),
    )

    @Before fun setUp() {
        val cache = ApplicationProvider.getApplicationContext<Application>().cacheDir
        blocked = File(cache, "not-a-dir-${System.nanoTime()}").also { it.writeText("x") }   // mkdirs under it fails
        DiagnosticLogger.sessionStart("test", 0, prefs = null)
        DiagnosticExporter.clearExportError()
    }

    @Test fun `a failed drive export stays on EXPORT FAILED until the screen clears it`() {
        DiagnosticExporter.shareDrive(ctx, drive, points)
        assertEquals(ExportProgress.Error, DiagnosticExporter.exportProgress.value)
        DiagnosticExporter.clearExportError()
        assertEquals(ExportProgress.Idle, DiagnosticExporter.exportProgress.value)
    }

    @Test fun `a failed batch export stays on EXPORT FAILED`() {
        DiagnosticExporter.shareDrives(ctx, listOf(drive to points))
        assertEquals(ExportProgress.Error, DiagnosticExporter.exportProgress.value)
    }

    @Test fun `a failed snapshot share reports the failure so GARAGE can say so`() {
        val shared = runBlocking { DiagnosticExporter.share(ctx) }
        assertFalse(shared)
        assertTrue(DiagnosticLogger.sessionEvents.any { it.type == "EXPORT_ERROR" })
    }

    @Test fun `the GARAGE failure message is fixed wording`() =
        assertEquals("Snapshot export failed. Nothing was shared.", DiagnosticExporter.SNAPSHOT_EXPORT_FAILED)
}
