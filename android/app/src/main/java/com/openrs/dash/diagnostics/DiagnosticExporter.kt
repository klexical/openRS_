package com.openrs.dash.diagnostics

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.FileProvider
import com.openrs.dash.BuildConfig
import com.openrs.dash.data.DriveBookmarkEntity
import com.openrs.dash.data.DriveDatabase
import com.openrs.dash.data.DriveEntity
import com.openrs.dash.data.DrivePointEntity
import com.openrs.dash.data.DtcResult
import com.openrs.dash.ui.units.distance
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Orchestrates diagnostic and drive data export: ZIP packaging, Android share
 * intents, and crash history management.
 *
 * Format generation is delegated to [DiagnosticReportBuilder] (summary text +
 * JSON detail) and [DriveExportBuilder] (GPX, CSV, drive summary, DTC report).
 */
/** Export progress state for UI feedback. */
sealed class ExportProgress {
    data object Idle : ExportProgress()
    data class Packaging(val label: String = "Packaging...") : ExportProgress()
    data object Sharing : ExportProgress()
    data object Done : ExportProgress()
    /** A failed drive or batch export. No text: the screen shows fixed wording, never an exception's message. */
    data object Error : ExportProgress()
    /** A drive export refused before its first write: too little free storage for the raw log it holds (#767). */
    data object NoStorage : ExportProgress()

    /** A failure of either kind: it stays on screen until TRIP clears it. */
    val failed: Boolean get() = this is Error || this is NoStorage

    /** TRIP's fixed words for this state; a failure names storage when that is the reason (the owner's ask, #767). */
    val text: String get() = when (this) {
        Idle -> ""
        is Packaging -> "PACKAGING..."
        Sharing -> "SHARING..."
        Done -> "DONE"
        Error -> DRIVE_EXPORT_FAILED
        NoStorage -> DRIVE_EXPORT_NO_SPACE
    }

    companion object {
        const val DRIVE_EXPORT_FAILED = "EXPORT FAILED"
        const val DRIVE_EXPORT_NO_SPACE = "EXPORT FAILED · NOT ENOUGH STORAGE"
    }
}

/** Components that can be toggled in the selective export sheet. */
enum class ExportComponent(val label: String) {
    DRIVE_CSV("Drive CSV"),
    DRIVE_GPX("Drive GPX"),
    SUMMARY("Drive Summary"),
    PROFILE_JSON("Profile JSON"),
    DIAGNOSTICS("Diagnostics"),
    SLCAN_LOG("SLCAN Log"),
    DTC_REPORT("DTC Report"),
    RACECHRONO_CSV("RaceChrono CSV"),
    TRACKADDICT_CSV("TrackAddict CSV")
}

object DiagnosticExporter {

    /** Matches the manifest's `${applicationId}.provider` (release: com.openrs.dash.provider). */
    private fun authority(ctx: Context) = "${ctx.packageName}.provider"

    private val appVersion: String get() = BuildConfig.VERSION_NAME ?: ""
    private val appBuild: Int get() = BuildConfig.VERSION_CODE

    private val _exportProgress = MutableStateFlow<ExportProgress>(ExportProgress.Idle)
    val exportProgress: StateFlow<ExportProgress> = _exportProgress.asStateFlow()

    private const val SAPPHIRE_LINE = "View in Sapphire → https://klexical.github.io/openRS_/"

    /** A set of export files that holds a drive: any file but the car check's (#752). */
    private fun holdsDrive(components: Set<ExportComponent>) = components.any { it !in ExportSet.CAR_CHECK_FILES }

    /** The subject line shared with one drive's export ZIP; a car check holds no drive and does not say "drive". */
    internal fun driveShareSubject(components: Set<ExportComponent>): String =
        if (holdsDrive(components)) "openRS_ Drive Export" else "openRS_ Car Check Export"

    /**
     * The text shared with one drive's export ZIP: the distance in the user's unit, and no drive figures for a set
     * that holds no drive (#752).
     */
    internal fun driveShareText(
        version: String, pointCount: Int, distanceKm: Double, components: Set<ExportComponent>, prefs: com.openrs.dash.ui.UserPrefs,
    ): String =
        if (holdsDrive(components)) "openRS_ v$version drive export.\n" +
            "$pointCount waypoints, ${prefs.distance(distanceKm).text}.\n\n" +
            "$SAPPHIRE_LINE\n\n$SHARE_NOTICE"
        else "openRS_ v$version car check export.\n\n$SAPPHIRE_LINE\n\n$SHARE_NOTICE"

    /** The text shared with a batch export ZIP, the distance in the user's unit (#752). */
    internal fun batchShareText(version: String, driveCount: Int, pointCount: Int, distanceKm: Double, prefs: com.openrs.dash.ui.UserPrefs): String =
        "openRS_ v$version batch export.\n" +
        "$driveCount drives, $pointCount waypoints, ${prefs.distance(distanceKm).text} total.\n\n" +
        "$SAPPHIRE_LINE\n\n$SHARE_NOTICE"

    /** GARAGE's message bar text when its export (Export logs) fails (owner's wording). */
    const val SNAPSHOT_EXPORT_FAILED = "Snapshot export failed. Nothing was shared."

    /** GARAGE's message bar text when the phone has too little free storage for the export that was asked for (#767). */
    const val EXPORT_NO_SPACE = "Not enough free storage for this export. Nothing was shared."

    /** Why the last [export] wrote no ZIP, as GARAGE's message bar says it: [SNAPSHOT_EXPORT_FAILED] or [EXPORT_NO_SPACE]. */
    @Volatile var lastFailureText: String = SNAPSHOT_EXPORT_FAILED
        private set

    /** Free storage where the ZIP is written. Tests pass a full phone. */
    @Volatile internal var freeBytes: (File) -> Long = { it.usableSpace }

    /** How long TRIP keeps EXPORT FAILED on screen before clearing it. */
    const val EXPORT_FAILED_SHOWN_MS = 3_000L

    /** Back to Idle after a failure has been shown; a newer export's state is left alone. */
    fun clearExportError() {
        _exportProgress.update { if (it.failed) ExportProgress.Idle else it }
    }

    /**
     * Export the current diagnostic session to a ZIP file in the app's
     * internal files directory, then return a shareable URI via FileProvider.
     *
     * If [driveSnapshot] is non-null, `drive_*.csv` / `drive_*.gpx` /
     * `drive_summary_*.txt` are folded into the same ZIP so Sapphire can parse
     * the trip out of a diagnostic-tab export. [driveKind] says which drive that is ([DRIVE_RECORDING] / [DRIVE_SAVED]):
     * a saved drive may be from another connection or day than the session log and fault-code scan beside it, and the
     * manifest's `drive` key tells a reader so (#708).
     */
    fun export(
        ctx: Context,
        driveSnapshot: Pair<DriveEntity, List<DrivePointEntity>>? = null,
        driveKind: String? = null,
    ): android.net.Uri? = write(ctx, driveSnapshot, driveKind, RawLogChoice())?.uri

    /** [export] with the user's choice of raw logs (#767); null when no ZIP was written ([lastFailureText] says why). */
    internal fun export(
        ctx: Context,
        driveSnapshot: Pair<DriveEntity, List<DrivePointEntity>>?,
        driveKind: String?,
        rawLog: RawLogChoice,
    ): android.net.Uri? = write(ctx, driveSnapshot, driveKind, rawLog)?.uri

    /** A ZIP that was written, and what it holds of the raw logs. */
    internal class Written(val uri: android.net.Uri, val rawLog: RawLogInExport)

    /**
     * What a ZIP holds of the raw logs, for its manifest and the share text. [window]: this session's part, null when
     * the session has no raw log; [fromMs]: the session-clock time that part begins at when it is not the whole log;
     * [earlier] / [earlierLeftOut]: earlier sessions' logs in the ZIP, and kept on the phone but not in it.
     */
    internal data class RawLogInExport(val window: RawLogWindow? = null, val fromMs: Long? = null, val earlier: Int = 0, val earlierLeftOut: Int = 0)

    /**
     * What an export can hold of the raw logs on the phone, for the choice GARAGE shows before it exports and for the
     * free-space check. A demo session is offered no earlier session: those are a real car's, and a demo export holds
     * simulated data only. Reads folders: call it off the main thread.
     */
    internal fun rawLogOffer(ctx: Context): RawLogOffer {
        val dir = File(ctx.filesDir, "diagnostics").also { it.mkdirs() }
        val demo = com.openrs.dash.demo.DemoMode.isActive
        val current = DiagnosticLogger.rawLogSession?.takeIf { it.segments.isNotEmpty() }
        val earlier = if (demo) emptyList() else RawLogStore.sessions(File(dir, RawLogStore.DIR), current?.dir)
        val eventBytes = if (demo) 0L else EventLog.sessionsForExport(dir).sumOf { it.bytes }
        // A folder that could not be made has no free space to ask for: the export then fails at its first write, as it did
        val free = if (dir.isDirectory) freeBytes(dir) else Long.MAX_VALUE
        return RawLogOffer.of(current, DiagnosticLogger.rawLogEndMs, earlier, eventBytes, free)
    }

    private fun write(
        ctx: Context,
        driveSnapshot: Pair<DriveEntity, List<DrivePointEntity>>?,
        driveKind: String?,
        rawLog: RawLogChoice,
    ): Written? {
        var partial: File? = null
        lastFailureText = SNAPSHOT_EXPORT_FAILED
        return try {
            val dir = File(ctx.filesDir, "diagnostics").also { it.mkdirs() }
            val ts  = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

            // Flush SLCAN log before bundling so we capture up-to-the-moment data
            DiagnosticLogger.flushSlcan()

            // Room first (#767): a ZIP that runs out of storage half-way leaves nothing to share and a phone that is full
            val offer = rawLogOffer(ctx)
            if (!offer.fits(rawLog)) {
                lastFailureText = EXPORT_NO_SPACE
                DiagnosticLogger.event("EXPORT_ERROR", "not enough free storage: about ${offer.needBytes(rawLog) / LogStorage.MIB} MB needed")
                return null
            }

            val zipFile = File(dir, "openrs_diag_$ts.zip").also { partial = it }
            val exported = HashMap<File, Long>()
            var rawLogHeld = RawLogInExport()

            // Delete oldest ZIPs when over the user-configured limit
            val maxKeep = com.openrs.dash.ui.UserPrefsStore.prefs.value.maxDiagZips
            val existing = dir.listFiles { f -> f.name.startsWith("openrs_diag_") && f.name.endsWith(".zip") }
            if (existing != null && existing.size >= maxKeep) {
                existing.sortedBy { it.lastModified() }
                    .take((existing.size - maxKeep + 1).coerceAtLeast(0))
                    .forEach { it.delete() }
            }

            ZipOutputStream(zipFile.outputStream().buffered()).use { zip ->
                val entries = mutableListOf<Pair<String, String>>()

                fun addEntry(name: String, content: ByteArray) {
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(content)
                    zip.closeEntry()
                    entries += name to inferType(name)
                }

                // One adapter-status snapshot for both files (#233), one DTC scan record for every file of this ZIP —
                // a scan completing / retried / a new session meanwhile can't make them disagree (#238 review)
                val dtcScan = DiagnosticLogger.lastDtcScan
                val (summaryText, detailJson) = DiagnosticReportBuilder.buildSummaryAndDetail(ts, dtcScan = dtcScan)
                addEntry("diagnostic_summary_$ts.txt", summaryText.toByteArray(Charsets.UTF_8))
                addEntry("diagnostic_detail_$ts.json", detailJson.toByteArray(Charsets.UTF_8))

                // The raw logs (#767): this session's, whole or the part the user chose, and the earlier sessions ticked
                rawLogHeld = addRawLogs(dir, zip, ts, rawLog, exported, entries)

                // Event log (#252): this session's and the kept earlier ones. A position stays only on a line written
                // during the drive whose route this ZIP holds
                entries += addEventLog(dir, zip, ts, keepPositionMs = driveSnapshot?.first?.let(::driveSpanMs), exported)

                // Active drive (when a drive is being recorded at export time).
                // Sapphire's import expects drive_*.csv / drive_*.gpx filenames.
                if (driveSnapshot != null) {
                    val (drive, points) = driveSnapshot
                    DriveExportBuilder.driveTrackFiles(drive, points, ts, "drive_$ts.gpx", "drive_$ts.csv")
                        .forEach { (name, text) -> addEntry(name, text.toByteArray(Charsets.UTF_8)) }
                    addEntry("drive_summary_$ts.txt",
                        DriveExportBuilder.buildSummary(drive, points).toByteArray(Charsets.UTF_8))
                }

                // Session knock log (#174) — captured while connected, recording or not.
                // "drive_knock_*" name → knock_csv; Sapphire skips it as a drive.
                val sessionKnocks = com.openrs.dash.data.KnockSessionLog.events.value
                // Demo knock events are simulated — never exported as vehicle data.
                if (sessionKnocks.isNotEmpty() && !com.openrs.dash.demo.DemoMode.isActive) {
                    addEntry("drive_knock_session_$ts.csv",
                        DriveExportBuilder.buildKnockCsv(sessionKnocks).toByteArray(Charsets.UTF_8))
                }

                // Crash telemetry files
                addCrashFiles(ctx, zip)

                // DTC scan (#215): written whenever a scan ran — also with zero codes, with its status and module
                // coverage — so a clean scan, a partial one and "no scan" (no files; dtcScan NONE in the detail) differ
                if (dtcScan != null) {
                    addEntry("dtc_scan_$ts.txt",
                        DriveExportBuilder.buildDtcText(dtcScan.codes, dtcScan).toByteArray(Charsets.UTF_8))
                    addEntry("dtc_scan_$ts.json",
                        DriveExportBuilder.buildDtcJson(dtcScan.codes, dtcScan).toByteArray(Charsets.UTF_8))
                }

                // DID probe sessions: one CSV per scanned module
                addProbeFiles(zip)

                // Manifest (last entry — lists all files above)
                addEntry("manifest.json", buildManifest(entries, driveKind.takeIf { driveSnapshot != null }, rawLogHeld).toByteArray(Charsets.UTF_8))
            }
            partial = null
            zipWritten(exported)

            Written(FileProvider.getUriForFile(ctx, authority(ctx), zipFile), rawLogHeld)
        } catch (e: Exception) {
            partial?.delete()
            DiagnosticLogger.event("EXPORT_ERROR", LogText.sanitizeReason(e))
            null
        }
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // Unified Drive Export (Room-backed DriveEntity + DrivePointEntity)
    // ═══════════════════════════════════════════════════════════════════════════

    /**
     * Exports a drive from Room as a unified ZIP containing drive data + diagnostics.
     * Called from MAP tab history or DIAG tab.
     */
    fun shareDrive(
        ctx: Context,
        drive: DriveEntity,
        points: List<DrivePointEntity>,
        dtcResults: List<DtcResult>? = null,
        includeDiagnostics: Boolean = true,
        bookmarks: List<DriveBookmarkEntity>? = null,
        components: Set<ExportComponent> = ExportComponent.entries.toSet()
    ) {
        _exportProgress.value = ExportProgress.Packaging()
        var partial: File? = null
        try {
            val dir = File(ctx.filesDir, "diagnostics").also { it.mkdirs() }
            val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

            // Room first, as GARAGE's export (#767): a drive's ZIP is large only by the raw log it holds. TRIP names
            // the reason in its own fixed words; the event carries the size
            if (includeDiagnostics && ExportComponent.SLCAN_LOG in components) {
                val offer = rawLogOffer(ctx)
                if (!offer.fits(RawLogChoice())) {
                    DiagnosticLogger.event("DRIVE_EXPORT_ERROR", "not enough free storage: about ${offer.needBytes(RawLogChoice()) / LogStorage.MIB} MB needed")
                    _exportProgress.value = ExportProgress.NoStorage
                    return
                }
            }

            // Prune old export ZIPs
            val maxKeep = com.openrs.dash.ui.UserPrefsStore.prefs.value.maxDiagZips
            val oldExports = dir.listFiles { f -> f.name.startsWith("openrs_export_") && f.name.endsWith(".zip") }
            if (oldExports != null && oldExports.size >= maxKeep) {
                oldExports.sortedBy { it.lastModified() }
                    .take((oldExports.size - maxKeep + 1).coerceAtLeast(0))
                    .forEach { it.delete() }
            }

            val zipFile = File(dir, "openrs_export_$ts.zip").also { partial = it }
            val exported = HashMap<File, Long>()

            ZipOutputStream(zipFile.outputStream().buffered()).use { zip ->
                val entries = mutableListOf<Pair<String, String>>()

                fun addEntry(name: String, content: ByteArray) {
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(content)
                    zip.closeEntry()
                    entries += name to inferType(name)
                }

                // Drive GPX (GPS drives) + drive CSV (any recorded telemetry)
                DriveExportBuilder.driveTrackFiles(drive, points, ts,
                    gpxName = "drive_$ts.gpx".takeIf { ExportComponent.DRIVE_GPX in components },
                    csvName = "drive_$ts.csv".takeIf { ExportComponent.DRIVE_CSV in components },
                ).forEach { (name, text) -> addEntry(name, text.toByteArray(Charsets.UTF_8)) }

                // Drive summary
                if (ExportComponent.SUMMARY in components) {
                    addEntry("drive_summary_$ts.txt",
                        DriveExportBuilder.buildSummary(drive, points).toByteArray(Charsets.UTF_8))
                }

                // Sapphire profile JSON (structured import for web dashboard)
                if (ExportComponent.PROFILE_JSON in components && points.isNotEmpty()) {
                    val dao = DriveDatabase.getInstance(ctx).driveDao()
                    val bm = bookmarks ?: try { dao.getBookmarks(drive.id) } catch (_: Exception) { emptyList() }
                    val lapSessions = try { dao.getLapSessionsForDrive(drive.id) } catch (_: Exception) { emptyList() }
                    val laps = lapSessions.flatMap { try { dao.getLaps(it.id) } catch (_: Exception) { emptyList() } }
                    val runs = try { dao.getRecentPerfRuns(50).filter { it.driveId == drive.id } } catch (_: Exception) { emptyList() }
                    addEntry("drive_profile_$ts.json",
                        DriveExportBuilder.buildProfileJson(drive, points, bm, laps, runs).toByteArray(Charsets.UTF_8))
                }

                // Knock events CSV (rc.4)
                if (ExportComponent.DRIVE_CSV in components) {
                    val dao = DriveDatabase.getInstance(ctx).driveDao()
                    val knockEvents = try { dao.getKnockEvents(drive.id) } catch (_: Exception) { emptyList() }
                    if (knockEvents.isNotEmpty()) {
                        addEntry("drive_knock_$ts.csv",
                            DriveExportBuilder.buildKnockCsv(knockEvents).toByteArray(Charsets.UTF_8))
                    }
                }

                // RaceChrono / TrackAddict are lap-timer routes — GPS drives only
                if (ExportComponent.RACECHRONO_CSV in components && DriveExportBuilder.hasRoute(drive, points)) {
                    addEntry("drive_racechrono_$ts.csv",
                        DriveExportBuilder.buildRaceChronoCsv(points).toByteArray(Charsets.UTF_8))
                }

                // TrackAddict CSV
                if (ExportComponent.TRACKADDICT_CSV in components && DriveExportBuilder.hasRoute(drive, points)) {
                    addEntry("drive_trackaddict_$ts.csv",
                        DriveExportBuilder.buildTrackAddictCsv(points).toByteArray(Charsets.UTF_8))
                }

                // One DTC scan record for every file of this ZIP (the summary, the detail and the report files below)
                val dtcScan = DiagnosticLogger.lastDtcScan

                // Diagnostic data (if requested and available)
                if (includeDiagnostics && ExportComponent.DIAGNOSTICS in components) {
                    DiagnosticLogger.flushSlcan()

                    // One adapter-status snapshot for both files (#233)
                    val (summary, detail) = DiagnosticReportBuilder.buildSummaryAndDetail(ts, dtcScan = dtcScan)
                    if (summary.isNotEmpty()) {
                        addEntry("diagnostic_summary_$ts.txt", summary.toByteArray(Charsets.UTF_8))
                    }

                    if (detail.isNotEmpty()) {
                        addEntry("diagnostic_detail_$ts.json", detail.toByteArray(Charsets.UTF_8))
                    }

                    addCrashFiles(ctx, zip)
                    addProbeFiles(zip)
                    // Event log (#252): positions only in a ZIP that holds this drive's route too, and only this drive's
                    val route = ExportComponent.DRIVE_GPX in components || ExportComponent.DRIVE_CSV in components
                    entries += addEventLog(dir, zip, ts, keepPositionMs = if (route) driveSpanMs(drive) else null, exported)
                }

                // SLCAN log (separate toggle from diagnostics — can be large)
                if (includeDiagnostics && ExportComponent.SLCAN_LOG in components) {
                    addRawLogs(dir, zip, ts, RawLogChoice(), exported, entries)
                }

                // Fault-code report: the caller's results when it passes any, else the session's scan as the GARAGE
                // export writes it (#215: also with zero codes, with its status and module coverage). TRIP's "Car
                // check" set names the fault codes, so the report must be in its ZIP (#708)
                if (ExportComponent.DTC_REPORT in components) {
                    if (!dtcResults.isNullOrEmpty()) {
                        addEntry("dtc_scan_$ts.txt",
                            DriveExportBuilder.buildDtcText(dtcResults).toByteArray(Charsets.UTF_8))
                    } else if (includeDiagnostics && dtcScan != null) {
                        addEntry("dtc_scan_$ts.txt",
                            DriveExportBuilder.buildDtcText(dtcScan.codes, dtcScan).toByteArray(Charsets.UTF_8))
                        addEntry("dtc_scan_$ts.json",
                            DriveExportBuilder.buildDtcJson(dtcScan.codes, dtcScan).toByteArray(Charsets.UTF_8))
                    }
                }

                // Manifest (last entry — lists all files above)
                addEntry("manifest.json", buildManifest(entries).toByteArray(Charsets.UTF_8))
            }
            partial = null
            zipWritten(exported)

            _exportProgress.value = ExportProgress.Sharing
            val uri = FileProvider.getUriForFile(ctx, authority(ctx), zipFile)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "application/zip"
                putExtra(Intent.EXTRA_STREAM, uri)
                clipData = shareClip(uri)
                val prefs = com.openrs.dash.ui.UserPrefsStore.prefs.value
                putExtra(Intent.EXTRA_SUBJECT, driveShareSubject(components))
                putExtra(Intent.EXTRA_TEXT, driveShareText(appVersion, points.size, drive.distanceKm, components, prefs))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startChooser(ctx, intent, "Share Drive Data")
            _exportProgress.value = ExportProgress.Done
            _exportProgress.value = ExportProgress.Idle
        } catch (e: Exception) {
            partial?.delete()
            DiagnosticLogger.event("DRIVE_EXPORT_ERROR", LogText.sanitizeReason(e))
            _exportProgress.value = ExportProgress.Error   // stays until TRIP clears it, so EXPORT FAILED is seen
        }
    }

    /**
     * Batch export multiple drives into a single ZIP.
     * Each drive gets per-drive-prefixed filenames: drive_{id}_{ts}.csv etc.
     */
    fun shareDrives(
        ctx: Context,
        drives: List<Pair<DriveEntity, List<DrivePointEntity>>>,
        components: Set<ExportComponent> = ExportComponent.entries.toSet()
    ) {
        _exportProgress.value = ExportProgress.Packaging("Packaging ${drives.size} drives...")
        var partial: File? = null
        try {
            val dir = File(ctx.filesDir, "diagnostics").also { it.mkdirs() }
            val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val zipFile = File(dir, "openrs_batch_$ts.zip").also { partial = it }

            ZipOutputStream(zipFile.outputStream().buffered()).use { zip ->
                val entries = mutableListOf<Pair<String, String>>()

                fun addEntry(name: String, content: ByteArray) {
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(content)
                    zip.closeEntry()
                    entries += name to inferType(name)
                }

                drives.forEach { (drive, points) ->
                    val driveTs = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
                        .format(Date(drive.startTime))
                    val prefix = "drive_${drive.id}_$driveTs"

                    DriveExportBuilder.driveTrackFiles(drive, points, driveTs,
                        gpxName = "$prefix.gpx".takeIf { ExportComponent.DRIVE_GPX in components },
                        csvName = "$prefix.csv".takeIf { ExportComponent.DRIVE_CSV in components },
                    ).forEach { (name, text) -> addEntry(name, text.toByteArray(Charsets.UTF_8)) }
                    if (ExportComponent.SUMMARY in components) {
                        addEntry("${prefix}_summary.txt",
                            DriveExportBuilder.buildSummary(drive, points).toByteArray(Charsets.UTF_8))
                    }
                    if (ExportComponent.PROFILE_JSON in components && points.isNotEmpty()) {
                        val dao = DriveDatabase.getInstance(ctx).driveDao()
                        val bm = try { dao.getBookmarks(drive.id) } catch (_: Exception) { emptyList() }
                        val lapSessions = try { dao.getLapSessionsForDrive(drive.id) } catch (_: Exception) { emptyList() }
                        val laps = lapSessions.flatMap { try { dao.getLaps(it.id) } catch (_: Exception) { emptyList() } }
                        val runs = try { dao.getRecentPerfRuns(50).filter { it.driveId == drive.id } } catch (_: Exception) { emptyList() }
                        addEntry("${prefix}_profile.json",
                            DriveExportBuilder.buildProfileJson(drive, points, bm, laps, runs).toByteArray(Charsets.UTF_8))
                    }
                    // Knock events (rc.4)
                    if (ExportComponent.DRIVE_CSV in components) {
                        val dao = DriveDatabase.getInstance(ctx).driveDao()
                        val knockEvents = try { dao.getKnockEvents(drive.id) } catch (_: Exception) { emptyList() }
                        if (knockEvents.isNotEmpty()) {
                            addEntry("${prefix}_knock.csv",
                                DriveExportBuilder.buildKnockCsv(knockEvents).toByteArray(Charsets.UTF_8))
                        }
                    }
                }

                addEntry("manifest.json", buildManifest(entries).toByteArray(Charsets.UTF_8))
            }
            partial = null
            zipWritten(emptyMap())

            _exportProgress.value = ExportProgress.Sharing
            val uri = FileProvider.getUriForFile(ctx, authority(ctx), zipFile)
            val totalDist = drives.sumOf { it.first.distanceKm }
            val totalPts = drives.sumOf { it.second.size }
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "application/zip"
                putExtra(Intent.EXTRA_STREAM, uri)
                clipData = shareClip(uri)
                putExtra(Intent.EXTRA_SUBJECT, "openRS_ Batch Export (${drives.size} drives)")
                putExtra(Intent.EXTRA_TEXT, batchShareText(appVersion, drives.size, totalPts, totalDist,
                    com.openrs.dash.ui.UserPrefsStore.prefs.value))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startChooser(ctx, intent, "Share Batch Drive Data")
            _exportProgress.value = ExportProgress.Done
            _exportProgress.value = ExportProgress.Idle
        } catch (e: Exception) {
            partial?.delete()
            DiagnosticLogger.event("BATCH_EXPORT_ERROR", LogText.sanitizeReason(e))
            _exportProgress.value = ExportProgress.Error   // stays until TRIP clears it, so EXPORT FAILED is seen
        }
    }

    /** Returns crash telemetry files sorted by newest first. */
    fun crashFiles(ctx: Context): List<File> {
        val dir = File(ctx.filesDir, "diagnostics")
        if (!dir.isDirectory) return emptyList()
        return dir.listFiles { f -> f.name.startsWith("crash_telemetry_") && f.name.endsWith(".json") }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()
    }

    /**
     * Delete all crash telemetry files, and any `crash_telemetry_*.json.part` the crash handler left when the process
     * was killed while it wrote a full record (#511); those are never listed or exported.
     */
    fun clearCrashHistory(ctx: Context) {
        crashFiles(ctx).forEach { it.delete() }
        File(ctx.filesDir, "diagnostics")
            .listFiles { f -> f.name.startsWith("crash_telemetry_") && f.name.endsWith(".json.part") }
            ?.forEach { it.delete() }
    }

    /**
     * Create and fire an Android share intent for the diagnostic ZIP.
     *
     * Suspending because it may fetch an active drive snapshot from Room so
     * Sapphire-compatible trip files can be folded into the same ZIP when a
     * drive is recording at export time.
     *
     * Returns false when no ZIP could be written, so GARAGE can show [SNAPSHOT_EXPORT_FAILED].
     */
    suspend fun share(ctx: Context): Boolean = share(ctx, RawLogChoice())

    /** [share] with the user's choice of raw logs (#767). When it returns false, [lastFailureText] is the message to show. */
    internal suspend fun share(ctx: Context, rawLog: RawLogChoice): Boolean {
        var recording = false
        val driveSnapshot = try {
            val app = com.openrs.dash.OpenRSDashApp.instance
            recording = app.driveState.value.isRecording
            driveForExport(
                recording = recording,
                demo = com.openrs.dash.demo.DemoMode.isActive,
                active = { app.driveRecorder.snapshotActiveDrive() },
                latestSaved = {
                    val dao = app.driveDb.driveDao()
                    dao.latestFinishedDrive()?.let { it to dao.getPoints(it.id) }
                },
            )
        } catch (_: Exception) { null }

        val written = write(ctx, driveSnapshot, if (recording) DRIVE_RECORDING else DRIVE_SAVED, rawLog) ?: run {
            DiagnosticLogger.event("SHARE", "Export failed — nothing to share")
            return false
        }
        val uri = written.uri
        val slcanNote = rawLogShareNote(DiagnosticLogger.slcanLineCount, written.rawLog)
        val driveNote  = if (driveSnapshot != null)
            "\n• drive_*.csv / .gpx / _summary  — the drive being recorded, or the most recent saved drive (Sapphire-compatible)" else ""
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "application/zip"
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = shareClip(uri)
            putExtra(Intent.EXTRA_SUBJECT, "openRS_ Diagnostic Report")
            putExtra(Intent.EXTRA_TEXT, diagnosticShareText(slcanNote, driveNote))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startChooser(ctx, intent, "Share openRS_ Diagnostics")
        return true
    }

    /**
     * The share text's lines about the raw logs: this session's (its line count is the whole session's, so a part says
     * which part it is) and the earlier sessions' in the ZIP. Empty when the ZIP holds none.
     */
    internal fun rawLogShareNote(sessionLines: Long, held: RawLogInExport): String {
        val part = when (held.window) {
            RawLogWindow.LAST_HOUR -> "the last hour of $sessionLines lines"
            RawLogWindow.LAST_15_MIN -> "the last 15 minutes of $sessionLines lines"
            else -> "$sessionLines lines"
        }
        val current = if (sessionLines > 0 && held.window != null)
            "\n• slcan_log_*.log   — raw CAN frames and the app's requests ($part, read by can-utils' canplayer)" else ""
        val earlier = if (held.earlier > 0)
            "\n• slcan_log_*_s<n>.log — the raw logs of ${held.earlier} earlier session${if (held.earlier == 1) "" else "s"}" else ""
        return current + earlier
    }

    /**
     * The drive a GARAGE export carries (#708, the owner's choice): the drive being recorded, else the most recent saved
     * one. A recording whose snapshot fails is never replaced by an older drive (the card says "being recorded"), and a
     * demo session adds no saved drive: real drive data stays out of an export of simulated readings.
     */
    internal suspend fun driveForExport(
        recording: Boolean,
        demo: Boolean,
        active: suspend () -> Pair<DriveEntity, List<DrivePointEntity>>?,
        latestSaved: suspend () -> Pair<DriveEntity, List<DrivePointEntity>>?,
    ): Pair<DriveEntity, List<DrivePointEntity>>? = when {
        recording -> active()
        demo -> null
        else -> latestSaved()
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    /**
     * ClipData for a shared ZIP. Android migrates EXTRA_STREAM into ClipData only inside the chooser's target intent
     * and never grants the share sheet itself, so its preview was denied (`Permission Denial … intentresolver`).
     * With ClipData on the target, Intent.createChooser carries it and FLAG_GRANT_READ_URI_PERMISSION to the chooser.
     */
    /** The chooser, with the notice over it for the user who is about to pick a recipient (#260). */
    internal fun startChooser(ctx: Context, intent: Intent, title: String) {
        Handler(Looper.getMainLooper()).post {
            android.widget.Toast.makeText(ctx, SHARE_TOAST, android.widget.Toast.LENGTH_LONG).show()
            ctx.startActivity(Intent.createChooser(intent, title))
        }
    }

    /** What fits a Toast: Android cuts one at two lines. The share text carries [SHARE_NOTICE]. */
    internal const val SHARE_TOAST = "Can hold your VIN and GPS route. Check before sharing."

    /** What a share hands over (#260), carried in the share text. */
    internal const val SHARE_NOTICE =
        "This file can hold your GPS route and raw CAN frames, and raw CAN frames can include your car's VIN. Check before sharing."

    /** The share sheet's text, outside the ZIP and so outside any file the user can read first. */
    internal fun diagnosticShareText(slcanNote: String = "", driveNote: String = ""): String =
        "openRS_ v${appVersion} diagnostic bundle.\n" +
        "• diagnostic_summary_*.txt  — human-readable report\n" +
        "• diagnostic_detail_*.json  — full machine-readable data$slcanNote$driveNote\n\n" +
        "App      : v${appVersion} (build ${appBuild})\n" +
        "Session  : ${DiagnosticLogger.formatDuration(DiagnosticLogger.sessionDurationMs)}\n" +
        "Firmware : ${DiagnosticLogger.firmwareVersion}\n" +
        "Host     : ${DiagnosticLogger.sessionHost}:${DiagnosticLogger.sessionPort}" +
        (if (DiagnosticLogger.sessionTransport.isNotEmpty())
            "\nTransport: ${DiagnosticLogger.sessionTransport}" else "") +
        "\n\n$SHARE_NOTICE"

    private fun shareClip(uri: android.net.Uri) = android.content.ClipData.newRawUri("openRS_ export", uri)

    /** Add crash telemetry JSON files to the ZIP. */
    private fun addCrashFiles(ctx: Context, zip: ZipOutputStream) {
        val diagDir = File(ctx.filesDir, "diagnostics")
        if (!diagDir.isDirectory) return
        diagDir.listFiles { f -> f.name.startsWith("crash_telemetry_") && f.name.endsWith(".json") }
            ?.forEach { crashFile ->
                zip.putNextEntry(ZipEntry(crashFile.name))
                crashFile.inputStream().buffered().use { it.copyTo(zip) }
                zip.closeEntry()
            }
    }

    /**
     * Full release identity for export metadata (#214), next to the older `appVersion` / `appBuild` keys (kept so earlier
     * readers still work): published release name, versionCode, source commit (+ dirty flag) and build type.
     */
    internal fun putBuildIdentity(o: JSONObject) {
        o.put("releaseVersion", BuildConfig.RELEASE_NAME)
        o.put("versionCode", BuildConfig.VERSION_CODE)
        o.put("sourceCommit", BuildConfig.SOURCE_COMMIT)
        o.put("sourceDirty", BuildConfig.SOURCE_DIRTY)
        o.put("buildType", BuildConfig.BUILD_TYPE)
        // #373: the platform the export was written on, and nothing else about the phone. Android's background, Wi-Fi and
        // Bluetooth rules change per release, so a report reads against these two values. Never add here the manufacturer,
        // model, device, product, brand or fingerprint, nor any other build identifier (the build ID, the incremental
        // build number, the security patch level, hardware, board, serial, radio or chip names): with the version they
        // start to narrow down one phone. The one other mention of the phone in an export is the event log's session
        // header, which names its maker and model by the owner's decision (#252).
        o.put("androidRelease", Build.VERSION.RELEASE)
        o.put("androidApiLevel", Build.VERSION.SDK_INT)
    }

    /** The summary header's platform line (#373), from the same two values as [putBuildIdentity]. */
    internal fun platformText(): String = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"

    /**
     * The raw logs of one export (#767).
     *
     * This session's as `slcan_log_<ts>.log`: the text the recorder compressed, written back as whole lines
     * ([RawLogStore.copy]: a line cut by a dead process is left out, never joined to the next, and the log's last line
     * says so), whole or from where [choice]'s window begins (the log then says where it starts and why). Before any
     * frame has been received the log is the header and the app's request lines held in memory, so a session in which
     * the car stayed silent still exports what the app asked.
     *
     * Each earlier session in [choice] as `slcan_log_<ts>_s<n>.log`, whole. None in demo mode: they are a real car's.
     *
     * A session is noted in [exported] (to be marked once the ZIP is whole) only when all of its kept log went in: a
     * session exported in part is still a session never exported. Adds the manifest's entries to [entries] and
     * returns what the manifest says about the raw logs.
     */
    private fun addRawLogs(
        diagnosticsDir: File, zip: ZipOutputStream, ts: String, choice: RawLogChoice,
        exported: MutableMap<File, Long>, entries: MutableList<Pair<String, String>>,
    ): RawLogInExport {
        val session = DiagnosticLogger.rawLogSession?.takeIf { it.segments.isNotEmpty() }
        val held = if (session == null) DiagnosticLogger.rawLogHeldText else null
        var window: RawLogWindow? = null
        var cutFromMs: Long? = null
        if (session != null || held != null) {
            val name = "slcan_log_$ts.log"
            zip.putNextEntry(ZipEntry(name))
            if (session != null) {
                val fromMs = RawLogOffer.fromMs(choice.window, DiagnosticLogger.rawLogEndMs)
                val part = if (fromMs == null) session.segments else session.since(fromMs)
                val whole = part.size == session.segments.size
                window = if (whole) RawLogWindow.WHOLE else choice.window
                if (whole) exported[session.dir] = LogStorage.lastWriteMs(session.dir) else cutFromMs = part.first().startMs
                RawLogStore.copy(session, zip, if (whole) Long.MIN_VALUE else fromMs!!)
            } else {
                window = RawLogWindow.WHOLE
                zip.write(held!!.toByteArray(Charsets.UTF_8))
            }
            zip.closeEntry()
            entries += name to inferType(name)
        }
        var earlierIn = 0
        var earlierOut = 0
        if (!com.openrs.dash.demo.DemoMode.isActive) {
            for (s in RawLogStore.sessions(File(diagnosticsDir, RawLogStore.DIR), session?.dir)) {
                if (s.dir == session?.dir || s.segments.isEmpty()) continue
                if (s.number !in choice.earlier) { earlierOut++; continue }
                val name = "slcan_log_${ts}_s${s.number}.log"
                exported[s.dir] = LogStorage.lastWriteMs(s.dir)
                zip.putNextEntry(ZipEntry(name))
                RawLogStore.copy(s, zip)
                zip.closeEntry()
                entries += name to inferType(name)
                earlierIn++
            }
        }
        return RawLogInExport(window, cutFromMs, earlierIn, earlierOut)
    }

    /**
     * A ZIP is whole on disk: each session whose log it holds ([exported]: the session and its last write as read just
     * before it was copied) is marked as exported up to that write, so a session written to since then counts as not
     * exported again, and the storage limits are applied ([SavedLogs], #767).
     */
    private fun zipWritten(exported: Map<File, Long>) {
        for ((session, lastWriteMs) in exported) LogStorage.markExported(session, lastWriteMs)
        SavedLogs.request()
    }

    /**
     * The event log's kept sessions (#252), oldest first, as `events_<ts>_s<n>.jsonl`, and `events_index_<ts>.json`, which
     * says for each its start, length and the gap since the one before. Each file is streamed ([EventLog.copy]). Nothing is
     * added in demo mode: the kept sessions are a real car's, and a demo export holds simulated data only. Returns the
     * manifest's entries. [keepPositionMs]: the clock span of the drive whose route the ZIP holds; a line outside it,
     * in any session, loses its position (null = every line does).
     */
    private fun addEventLog(
        diagnosticsDir: File, zip: ZipOutputStream, ts: String, keepPositionMs: LongRange?, exported: MutableMap<File, Long>,
    ): List<Pair<String, String>> {
        if (com.openrs.dash.demo.DemoMode.isActive) return emptyList()
        val listed = EventLog.sessionsForExport(diagnosticsDir)
        if (listed.isEmpty()) return emptyList()
        val nameOf = { s: EventLog.SessionFile -> "events_${ts}_s${s.number}.jsonl" }
        val added = ArrayList<Pair<String, String>>(listed.size + 1)
        val sessions = ArrayList<EventLog.SessionFile>(listed.size)
        for (s in listed) {
            // Opened before its entry: a file pruned since the listing (a session started meanwhile) is left out
            val input = EventLog.open(s) ?: continue
            exported[s.file] = LogStorage.lastWriteMs(s.file)
            input.use {
                zip.putNextEntry(ZipEntry(nameOf(s)))
                EventLog.copy(s, it, zip, keepPositionMs)
                zip.closeEntry()
            }
            sessions += s
            added += nameOf(s) to inferType(nameOf(s))
        }
        if (sessions.isEmpty()) return emptyList()
        val index = "events_index_$ts.json"
        zip.putNextEntry(ZipEntry(index))
        zip.write(EventLog.indexJson(sessions, nameOf).toByteArray(Charsets.UTF_8))
        zip.closeEntry()
        added += index to inferType(index)
        return added
    }

    /** A drive's span on the clock, start to end; a drive still being recorded has no end yet. */
    internal fun driveSpanMs(drive: DriveEntity): LongRange =
        drive.startTime..(drive.endTime.takeIf { it > 0L } ?: Long.MAX_VALUE)

    /** The manifest's `drive` values: the drive in a GARAGE export is the one being recorded, or the latest saved one. */
    const val DRIVE_RECORDING = "recording"
    const val DRIVE_SAVED = "saved"

    /**
     * Build manifest.json listing all files in the ZIP with typed metadata. [driveKind] (a GARAGE export that holds a
     * drive) is written as `drive`; absent = an export from before the key, or one whose drive is its subject (TRIP).
     */
    private fun buildManifest(files: List<Pair<String, String>>): String = buildManifest(files, null, null)

    private fun buildManifest(files: List<Pair<String, String>>, driveKind: String?, rawLog: RawLogInExport?): String {
        val root = JSONObject()
        root.put("version", 1)
        root.put("exportSchemaVersion", EXPORT_SCHEMA_VERSION)   // not `version` above, which is 1 on every export ever written
        root.put("app", "openRS_")
        root.put("appVersion", appVersion)
        root.put("appBuild", appBuild)
        putBuildIdentity(root)
        root.put("exportedAt", System.currentTimeMillis())
        driveKind?.let { root.put("drive", it) }
        rawLog?.let { root.put("rawLog", rawLogJson(it)) }
        val arr = JSONArray()
        for ((name, type) in files) {
            arr.put(JSONObject().apply {
                put("name", name)
                put("type", type)
            })
        }
        root.put("files", arr)
        return root.toString(2)
    }

    /**
     * The manifest's `rawLog` (#767): `window` is `whole`, `lastHour` or `last15min` for this session's log (absent when
     * the session has none), `fromMs` the session-clock time a part begins at (absent for the whole log),
     * `earlierSessions` how many earlier sessions' logs the ZIP holds and `earlierSessionsOnPhone` how many more are
     * kept on the phone and were not chosen.
     */
    private fun rawLogJson(r: RawLogInExport) = JSONObject().apply {
        r.window?.let { put("window", it.key) }
        r.fromMs?.let { put("fromMs", it) }
        put("earlierSessions", r.earlier)
        put("earlierSessionsOnPhone", r.earlierLeftOut)
    }

    private val EARLIER_RAW_LOG = Regex("""_s\d+\.log$""")

    /** Infer the manifest type string from a ZIP entry filename. */
    private fun inferType(name: String): String = when {
        name == "manifest.json" -> "manifest"
        name.startsWith("diagnostic_summary_") -> "diagnostic_summary"
        name.startsWith("diagnostic_detail_") -> "diagnostic_detail"
        // An earlier session's raw log (slcan_log_<ts>_s<n>.log): never read as this session's
        name.startsWith("slcan_log_") && EARLIER_RAW_LOG.containsMatchIn(name) -> "slcan_log_earlier"
        name.startsWith("slcan_log_") -> "slcan_log"
        name.startsWith("events_index_") -> "events_index"
        name.startsWith("events_") -> "events"
        name.startsWith("drive_profile_") -> "drive_profile"
        name.startsWith("drive_summary_") -> "drive_summary"
        // Batch export names (drive_<id>_<ts>_profile.json / _summary.txt) — were "unknown" through rc.6
        name.startsWith("drive_") && name.endsWith("_profile.json") -> "drive_profile"
        name.startsWith("drive_") && name.endsWith("_summary.txt") -> "drive_summary"
        name.startsWith("drive_") && name.endsWith(".gpx") -> "drive_gpx"
        // Knock table must be matched before the generic drive CSV rule — tagging it
        // drive_csv made Sapphire import it as a phantom session (#183)
        name.startsWith("drive_") && name.contains("knock") && name.endsWith(".csv") -> "knock_csv"
        name.startsWith("drive_") && name.endsWith(".csv") -> "drive_csv"
        name.startsWith("dtc_scan_") && name.endsWith(".json") -> "dtc_json"
        name.startsWith("dtc_scan_") && name.endsWith(".txt") -> "dtc_text"
        name.startsWith("did_probe_") -> "did_probe"
        name.startsWith("crash_telemetry_") -> "crash_telemetry"
        else -> "unknown"
    }

    /** Add DID probe session CSVs to the ZIP. */
    private fun addProbeFiles(zip: ZipOutputStream) {
        val probes = DiagnosticLogger.probeSessions
        if (probes.isEmpty()) return
        probes.forEachIndexed { idx, session ->
            val name = "did_probe_${session.module.lowercase()}_${idx + 1}.csv"
            zip.putNextEntry(ZipEntry(name))
            zip.write(probeCsv(session).toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
    }
}

/**
 * One probe session as CSV. A complete scan is unchanged; a stopped / failed one starts with a `#` line (like the drive
 * CSVs' `# openrs_csv_v2`) so its rows can't be read as a whole scan.
 */
internal fun probeCsv(session: DiagnosticLogger.ProbeSession): String = buildString {
    if (session.outcome != DiagnosticLogger.PROBE_COMPLETE) {
        appendLine("# outcome=${session.outcome} probed=${session.results.size} planned=${session.planned}")
    }
    appendLine("DID,Status,ResponseHex")
    session.results.forEach { r ->
        appendLine("0x${"%04X".format(r.did)},${r.status},${r.responseHex}")
    }
}
