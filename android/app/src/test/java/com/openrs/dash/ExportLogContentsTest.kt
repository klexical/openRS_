package com.openrs.dash

import com.openrs.dash.data.DtcResult
import com.openrs.dash.data.DtcScanRecord
import com.openrs.dash.data.DtcScanResult
import com.openrs.dash.data.DtcStatus
import com.openrs.dash.data.ModuleScanStatus
import com.openrs.dash.diagnostics.ExportLogContents
import com.openrs.dash.diagnostics.ExportLogContents.State
import com.openrs.dash.ui.Level
import com.openrs.dash.ui.carHeadline
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * GARAGE's Export logs card and CAR headline say only what the export and the scan hold. The rule that matters most is
 * #215's: a module whose codes are unknown is never counted as clean.
 */
class ExportLogContentsTest {

    private val modules = listOf("PCM", "BCM", "ABS", "AWD", "PSCM", "GFM")
    private fun record(ok: Set<String>, codes: Int = 0): DtcScanRecord {
        val statuses = modules.associateWith { if (it in ok) ModuleScanStatus.OK else ModuleScanStatus.TIMEOUT }
        return DtcScanRecord.from(DtcScanResult(codes(codes), statuses), finishedAtMs = 1L, source = "manual", expectedModules = modules)
    }
    private fun codes(n: Int) = List(n) { DtcResult(module = "PCM", code = "P01%02d".format(it), description = "", status = DtcStatus.ACTIVE) }
    private fun contents(connected: Boolean = true, sessionMs: Long = 720_000L, scan: DtcScanRecord? = null, scanning: Boolean = false,
                         recording: Boolean = false, crashes: Int = 0, issues: Int = 0, latestDrive: String? = null) =
        ExportLogContents.of(connected, sessionMs, logLines = if (sessionMs > 0) 10L else 0L, scan, scanning, recording,
            latestDrive, crashes, issues)
    private fun row(c: ExportLogContents.Contents, title: String) = c.rows.single { it.title == title }

    @Test fun `no scan yet - the scan row is missing and offers SCAN only while connected`() {
        val on = row(contents(), ExportLogContents.SCAN_TITLE)
        assertEquals(State.MISSING, on.state); assertEquals("SCAN", on.actionLabel)
        val off = row(contents(connected = false), ExportLogContents.SCAN_TITLE)
        assertEquals(State.MISSING, off.state); assertNull(off.action)
        assertTrue(off.detail.contains("connect to the car"))
    }

    @Test fun `a full clean scan reads No codes with its coverage`() {
        val r = row(contents(scan = record(modules.toSet())), ExportLogContents.SCAN_TITLE)
        assertEquals(State.READY, r.state); assertEquals("No codes · 6 of 6 modules", r.detail); assertEquals("RESCAN", r.actionLabel)
    }

    @Test fun `a partial scan shows how many modules are known`() {
        assertEquals("2 codes · 4 of 6 modules", row(contents(scan = record(setOf("PCM", "ABS", "AWD", "PSCM"), codes = 2)), ExportLogContents.SCAN_TITLE).detail)
    }

    @Test fun `a scan no module answered never reads No codes`() {
        val d = row(contents(scan = record(emptySet())), ExportLogContents.SCAN_TITLE).detail
        assertTrue(d, !d.contains("No codes")); assertTrue(d, d.contains("0 of 6"))
    }

    @Test fun `the headline counts only rows that could be in the export`() {
        assertEquals("1 OF 2 READY", contents().headline)                                   // log ready, scan missing; no drive, no crash
        assertEquals("ALL READY", contents(scan = record(modules.toSet())).headline)
        assertEquals("ALL READY", contents(scan = record(modules.toSet()), recording = true, crashes = 2).headline)
        assertEquals("0 OF 2 READY", contents(connected = false, sessionMs = 0L).headline)
    }

    @Test fun `drive and crash rows say what is included`() {
        val none = row(contents(), ExportLogContents.LATEST_DRIVE_TITLE)
        assertEquals(State.NONE, none.state); assertEquals("No drive saved yet", none.detail)
        val saved = row(contents(latestDrive = "Evening loop · 12.4 mi"), ExportLogContents.LATEST_DRIVE_TITLE)
        assertEquals(State.READY, saved.state); assertEquals("Evening loop · 12.4 mi", saved.detail)
        // A drive being recorded is the one the export carries, whatever was saved before it
        val recording = contents(recording = true, latestDrive = "Evening loop · 12.4 mi")
        assertEquals(State.READY, row(recording, ExportLogContents.DRIVE_TITLE).state)
        assertTrue(recording.rows.none { it.title == ExportLogContents.LATEST_DRIVE_TITLE })
        assertEquals("1 included", row(contents(crashes = 1), ExportLogContents.CRASH_TITLE).detail)
        assertEquals("3 included", row(contents(crashes = 3), ExportLogContents.CRASH_TITLE).detail)
        assertEquals(4, contents(issues = 4).validationIssues)
    }

    // ── CAR headline ─────────────────────────────────────────────────────────


    @Test fun `No fault codes only when every module answered`() {
        assertEquals("No fault codes", carHeadline(record(modules.toSet()), false, 0, true).text)
        val partial = carHeadline(record(modules.toSet() - "PCM" - "BCM"), false, 0, true)
        assertEquals("No fault codes found", partial.text); assertEquals("Not scanned: PCM, BCM", partial.sub); assertEquals(Level.WARN, partial.level)
        val none = carHeadline(record(emptySet()), false, 0, true)
        assertEquals("Fault codes unknown", none.text); assertEquals(Level.WARN, none.level)
    }

    @Test fun `codes lead the headline, and no scan says so`() {
        val two = carHeadline(record(modules.toSet(), 2), false, 0, true)
        assertEquals("2 fault codes", two.text); assertEquals(Level.CRIT, two.level)
        assertEquals("1 fault code", carHeadline(record(modules.toSet(), 1), false, 0, true).text)
        assertEquals("Fault codes not checked", carHeadline(null, false, 0, true).text)
        assertEquals("Connect to the car to scan", carHeadline(null, false, 0, false).sub)
        assertEquals("Scanning for fault codes", carHeadline(null, true, 3, true).text)
    }
}
