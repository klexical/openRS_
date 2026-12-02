package com.openrs.dash

import android.app.Application
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import com.openrs.dash.data.DriveEntity
import com.openrs.dash.data.DrivePointEntity
import com.openrs.dash.data.DtcResult
import com.openrs.dash.data.DtcScanResult
import com.openrs.dash.data.DtcStatus
import com.openrs.dash.data.ModuleScanStatus
import com.openrs.dash.diagnostics.DiagnosticExporter
import com.openrs.dash.diagnostics.DiagnosticLogger
import com.openrs.dash.diagnostics.DiagnosticReportBuilder
import com.openrs.dash.diagnostics.ExportSet
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.util.zip.ZipFile

/**
 * TRIP's "Car check" set says it holds the fault codes (#708), so a drive export with that set carries the session's
 * fault-code scan as its own report files, the same record its diagnostic summary reads; "A drive" carries neither.
 * The production exporter on Robolectric files, read back as a reader would. Synthetic data only.
 */
@RunWith(RobolectricTestRunner::class)
class DriveExportCarCheckTest {
    private lateinit var root: File
    private val ctx by lazy {
        val app = ApplicationProvider.getApplicationContext<Application>()
        object : ContextWrapper(app) { override fun getFilesDir(): File = root }
    }
    private val drive = DriveEntity(id = 7, startTime = 1_700_000_000_000L, endTime = 1_700_000_060_000L, distanceKm = 1.0)
    private val points = listOf(
        DrivePointEntity(driveId = 7, timestamp = 1_700_000_001_000L, lat = 51.5, lng = -0.12, speedKph = 30.0, rpm = 1800),
    )

    @Before fun setUp() {
        root = File(ApplicationProvider.getApplicationContext<Application>().cacheDir, "carcheck-${System.nanoTime()}").also { it.mkdirs() }
        DiagnosticLogger.dtcScans.newSession()
        val modules = listOf("PCM", "BCM")
        val ticket = DiagnosticLogger.dtcScans.begin("manual", modules, 1L)
        val code = DtcResult(module = "PCM", code = "P0101", description = "", status = DtcStatus.ACTIVE)
        DiagnosticLogger.dtcScans.complete(ticket, DtcScanResult(listOf(code), modules.associateWith { ModuleScanStatus.OK }), 2L)
    }

    @After fun tearDown() { DiagnosticLogger.dtcScans.newSession(); root.deleteRecursively() }

    private fun exported(set: ExportSet): Map<String, String> {
        File(root, "diagnostics").listFiles()?.forEach { it.delete() }
        DiagnosticExporter.shareDrive(ctx, drive, points, components = set.components(lapTimerFormats = false))
        val zips = File(root, "diagnostics").listFiles { f -> f.name.startsWith("openrs_export_") }.orEmpty()
        assertEquals("one drive export ZIP", 1, zips.size)
        return ZipFile(zips.single()).use { z ->
            z.entries().toList().associate { it.name to z.getInputStream(it).readBytes().toString(Charsets.UTF_8) }
        }
    }

    @Test fun `Car check carries the session's fault-code scan as its report files`() {
        val zip = exported(ExportSet.CAR_CHECK)
        val report = zip.entries.singleOrNull { it.key.startsWith("dtc_scan_") && it.key.endsWith(".txt") }
        assertTrue("a fault-code report in ${zip.keys}", report != null)
        assertTrue(report!!.value, report.value.contains("P0101"))
        assertTrue("and its JSON twin in ${zip.keys}", zip.keys.any { it.startsWith("dtc_scan_") && it.endsWith(".json") })
        val line = DiagnosticReportBuilder.dtcScanLine(DiagnosticLogger.lastDtcScan)
        val summary = zip.entries.single { it.key.startsWith("diagnostic_summary_") }.value
        assertTrue("the summary's scan line is the same record's ($line): $summary", summary.contains(line))
    }

    @Test fun `A drive carries no fault-code report and no diagnostics`() {
        val zip = exported(ExportSet.DRIVE)
        assertTrue(zip.keys.toString(), zip.keys.none { it.startsWith("dtc_scan_") || it.startsWith("diagnostic_") || it.startsWith("slcan_") })
    }
}
