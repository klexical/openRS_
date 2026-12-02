package com.openrs.dash.diagnostics

import com.openrs.dash.data.DtcScanRecord
import com.openrs.dash.data.DtcScanStatus
import com.openrs.dash.data.ModuleScanStatus

/**
 * What GARAGE's "Export logs" card says the export will hold, before it is made. Each row is one part of the ZIP that
 * [DiagnosticExporter.export] writes, read from the same sources the export reads (the session, the DTC scan ledger's
 * current record, the drive being recorded, the crash files), so the card and the file agree. Pure: no Android, no clock.
 */
object ExportLogContents {

    /** READY = in the export; MISSING = could be in it and is not yet (the row offers how to get it); NONE = nothing to add. */
    enum class State { READY, MISSING, NONE }

    /** What a row's button does: the card passes it back, and GARAGE starts the scan. */
    enum class Action { SCAN, RESEARCH }

    data class Row(val state: State, val title: String, val detail: String, val action: Action? = null, val actionLabel: String? = null)

    data class Contents(val rows: List<Row>, val validationIssues: Int) {
        val ready: Int get() = rows.count { it.state == State.READY }
        val wanted: Int get() = rows.count { it.state != State.NONE }
        /** "ALL READY" or "3 OF 4 READY"; rows with nothing to add are not counted. */
        val headline: String get() = if (ready == wanted) "ALL READY" else "$ready OF $wanted READY"
    }

    const val LOG_TITLE = "App and adapter log"
    const val SCAN_TITLE = "Fault-code scan"
    const val DRIVE_TITLE = "Drive being recorded"
    const val LATEST_DRIVE_TITLE = "Latest drive"
    const val RESEARCH_TITLE = "Research run"
    const val CRASH_TITLE = "Crash records"

    fun of(
        connected: Boolean,
        sessionMs: Long,
        logLines: Long,
        scan: DtcScanRecord?,
        scanning: Boolean,
        driveRecording: Boolean,
        /** The most recent saved drive as the row names it; null when there is none (or in demo mode). */
        latestDrive: String? = null,
        crashCount: Int,
        validationIssues: Int,
        /** The process's research run and the current session's start: a run of an earlier session is not in this export. */
        research: ResearchRun.State = ResearchRun.State(),
        sessionStartMs: Long = 0L,
    ): Contents {
        val log = if (sessionMs > 0L || logLines > 0L)
            Row(State.READY, LOG_TITLE, "This session · ${DiagnosticLogger.formatDuration(sessionMs)}")
        else Row(State.MISSING, LOG_TITLE, "No session yet · connect to the car")

        val scanRow = when {
            // A scan this screen did not start (the scan on connect) is running: the record is not a result yet
            scanning || scan?.status == DtcScanStatus.RUNNING -> Row(State.MISSING, SCAN_TITLE, "Scanning now")
            // Cut short: the export carries the record, but it is not a scan of the car. Missing, with what it covered
            scan != null && cutShort(scan.status) != null -> Row(State.MISSING, SCAN_TITLE,
                "${cutShort(scan.status)} · ${scan.modulesAnswered} of ${scan.modules.size} modules",
                Action.SCAN.takeIf { connected }, "RESCAN".takeIf { connected })
            scan != null -> {
                val known = scan.modulesAnswered
                val total = scan.modules.size
                val codes = if (scan.codes.isEmpty()) "No codes" else if (scan.codes.size == 1) "1 code" else "${scan.codes.size} codes"
                // A scan no module answered says nothing about codes: never "No codes" for it (#215)
                val detail = if (known == 0) "No module answered · 0 of $total modules" else "$codes · $known of $total modules"
                // No module answered: the record goes into the export, but there is no scan of the car in it
                Row(if (known == 0) State.MISSING else State.READY, SCAN_TITLE, detail,
                    Action.SCAN.takeIf { connected }, "RESCAN".takeIf { connected })
            }
            connected -> Row(State.MISSING, SCAN_TITLE, "Not run this session", Action.SCAN, "SCAN")
            else -> Row(State.MISSING, SCAN_TITLE, "Not run · connect to the car to scan")
        }

        val drive = if (driveRecording) Row(State.READY, DRIVE_TITLE, "Included up to now")
        else if (latestDrive != null) Row(State.READY, LATEST_DRIVE_TITLE, latestDrive)
        else Row(State.NONE, LATEST_DRIVE_TITLE, "No drive saved yet")

        val crash = when (crashCount) {
            0 -> Row(State.NONE, CRASH_TITLE, "None to include")
            1 -> Row(State.READY, CRASH_TITLE, "1 included")
            else -> Row(State.READY, CRASH_TITLE, "$crashCount included")
        }
        return Contents(listOf(log, scanRow, drive, researchRow(research, sessionStartMs), crash), validationIssues)
    }

    /**
     * The research run's row: optional (never counted as missing), and READY only for a run of this session, whose
     * probe records the export holds. The button opens the run's sheet in every state.
     */
    fun researchRow(research: ResearchRun.State, sessionStartMs: Long): Row {
        val mine = research.sessionStartMs == sessionStartMs && sessionStartMs > 0L
        return when {
            research.running -> Row(State.NONE, RESEARCH_TITLE, "Running · ${research.asked} reads so far", Action.RESEARCH, "OPEN")
            research.phase == ResearchRun.Phase.DONE && mine && research.asked > 0 -> {
                val answered = research.targets.count { it.found + it.refused > 0 }
                val how = if (research.end == ResearchRun.End.COMPLETE) "" else " · not finished"
                Row(State.READY, RESEARCH_TITLE, "$answered of ${research.targets.size} module addresses answered · ${research.asked} reads$how",
                    Action.RESEARCH, "OPEN")
            }
            else -> Row(State.NONE, RESEARCH_TITLE, "Not run · finds which modules and readings answer", Action.RESEARCH, "OPEN")
        }
    }

    /** The word for a scan that ended before it had asked every module; null for one that ran to its end. */
    fun cutShort(status: DtcScanStatus): String? = when (status) {
        DtcScanStatus.CANCELLED -> "Cancelled"
        DtcScanStatus.INTERRUPTED -> "Interrupted"
        else -> null
    }

    /** Modules of [scan] whose codes are unknown, for the CAR card's line under the headline. */
    fun unknownModules(scan: DtcScanRecord): List<String> = scan.modules.filterValues { it != ModuleScanStatus.OK }.keys.toList()
}
