package com.openrs.dash.ui

import androidx.compose.animation.AnimatedVisibility
import com.openrs.dash.ui.units.distance
import com.openrs.dash.ui.units.temp
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.openrs.dash.data.ChargeTarget
import com.openrs.dash.data.DtcProgressCallback
import com.openrs.dash.data.DtcResult
import com.openrs.dash.data.DtcScanRecord
import com.openrs.dash.data.DtcScanResult
import com.openrs.dash.data.DtcScanStatus
import com.openrs.dash.data.DtcStatus
import com.openrs.dash.data.ModuleScanStatus
import com.openrs.dash.data.VehicleState
import com.openrs.dash.diagnostics.DiagnosticExporter
import com.openrs.dash.can.CanDecoder
import com.openrs.dash.diagnostics.DiagnosticLogger
import com.openrs.dash.diagnostics.ExportLogContents
import com.openrs.dash.ui.Tokens.CardBorder
import com.openrs.dash.ui.anim.pageEntrance
import com.openrs.dash.ui.anim.pressClick
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

// ═══════════════════════════════════════════════════════════════════════════
// DIAG PAGE
// ═══════════════════════════════════════════════════════════════════════════
@Composable fun DiagPage(
    lines: List<String>,
    vs: VehicleState,
    onScanDtcs: (suspend (DtcProgressCallback?) -> DtcScanResult)?,
    onClearDtcs: (suspend () -> Map<String, Boolean>)? = null,
    onRetryScanModule: (suspend (String) -> com.openrs.dash.data.DtcModuleRetry)? = null,
    onFetchFreezeFrames: (suspend (List<DtcResult>) -> List<DtcResult>)? = null,
    onSendRawQuery: (suspend (responseId: Int, frame: String, timeoutMs: Long) -> com.openrs.dash.can.RawReply?)? = null,
    requestCaptureOn: Boolean = false,
    /** Request capture (#209 Step B): null hides the switch (no service); returns false when the change was refused. */
    onRequestCapture: ((Boolean) -> Boolean)? = null,
    onResetSession: () -> Unit = {},
    /** Starts the research run (#708) and returns why it did not start; null hides the run's buttons (no service). */
    onResearchStart: ((com.openrs.dash.diagnostics.ResearchDepth, String?) -> com.openrs.dash.diagnostics.ResearchRun.Refusal?)? = null,
    snackbarHostState: androidx.compose.material3.SnackbarHostState? = null,
    /** GARAGE's RS features and adapter cards, drawn under the CAR card; they place the Adapter sheet's extras. */
    afterDtcScanner: @Composable (adapterExtras: @Composable () -> Unit) -> Unit = {},
) {
    val ctx    = LocalContext.current
    val scope  = rememberCoroutineScope()
    val accent = LocalThemeAccent.current
    var exporting by remember { mutableStateOf(false) }

    // DTC scan state
    var dtcScanning  by remember { mutableStateOf(false) }
    var dtcClearing  by remember { mutableStateOf(false) }
    var dtcScanResult by remember { mutableStateOf<DtcScanResult?>(null) }
    val dtcResults: List<DtcResult>? = dtcScanResult?.codes
    var dtcError     by remember { mutableStateOf<String?>(null) }
    var dtcClearStatus by remember { mutableStateOf<String?>(null) }
    var showClearConfirm by remember { mutableStateOf(false) }
    var dtcScanJob   by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    // The export record of the scan on screen (#215): retries publish into it, an abort / dispose closes it
    var dtcScanTicket by remember { mutableStateOf<com.openrs.dash.diagnostics.DtcScanLedger.Ticket?>(null) }
    // Scan completion and module retries go through the view + ledger together, so screen and export agree (#215)
    // The header count is published only with an accepted result (#215)
    val dtcView = remember {
        com.openrs.dash.diagnostics.DtcScanView(DiagnosticLogger.dtcScans) {
            com.openrs.dash.OpenRSDashApp.instance.activeDtcCount.value = it
        }
    }
    var dtcScanStartMs by remember { mutableStateOf(0L) }
    var dtcScanElapsed by remember { mutableStateOf(0) }
    // Per-module progress: null value = querying, non-null = done
    var moduleProgress by remember { mutableStateOf<Map<String, ModuleScanStatus?>>(emptyMap()) }
    // Status filter
    var statusFilter by remember { mutableStateOf<DtcStatus?>(null) }
    // Detail sheet
    var selectedDtc by remember { mutableStateOf<DtcResult?>(null) }
    var selectedDtcHistory by remember { mutableStateOf<List<com.openrs.dash.data.DtcCodeEntity>?>(null) }
    // Diff baseline: the latest saved scan's faults and module coverage (#215)
    var previousScan by remember { mutableStateOf<com.openrs.dash.data.PreviousDtcScan?>(null) }
    LaunchedEffect(dtcScanning) {
        if (dtcScanning) {
            dtcScanStartMs = System.currentTimeMillis()
            dtcScanElapsed = 0
            while (dtcScanning) {
                dtcScanElapsed = ((System.currentTimeMillis() - dtcScanStartMs) / 1000L).toInt()
                kotlinx.coroutines.delay(250)
            }
        } else {
            dtcScanElapsed = 0
        }
    }

    // P-4: snapshot once so the size/values are consistent within one composition
    val inv = remember(vs.framesPerSecond) { DiagnosticLogger.frameInventorySnapshot }

    // Collapsible section states (persisted in SharedPreferences)
    var developerExpanded   by rememberSectionExpanded("DIAG_DEVELOPER", default = false)
    var carSheetOpen by remember { mutableStateOf(false) }
    var researchSheetOpen by remember { mutableStateOf(false) }
    val research by com.openrs.dash.diagnostics.ResearchRun.shared.state.collectAsState()
    var didProberExpanded   by rememberSectionExpanded("DIAG_DID_PROBER", default = false)
    var canOutputExpanded   by rememberSectionExpanded("DIAG_CAN_OUTPUT", default = false)
    var frameInvExpanded    by rememberSectionExpanded("DIAG_FRAME_INV", default = false)
    var pidBrowserExpanded  by rememberSectionExpanded("DIAG_PID_BROWSER", default = false)

    var pageEntered by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { pageEntered = true }

    var scanComplete by remember { mutableStateOf(false) }
    // Keyed on the scan finishing as well: a rescan returning the same codes leaves dtcResults equal, so a key on the
    // list alone never re-ran and the rows stayed at alpha 0 (found in the rc.7 release smoke check)
    LaunchedEffect(dtcResults, dtcScanning) { if (!dtcScanning && !dtcResults.isNullOrEmpty()) scanComplete = true }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())
        .padding(start = Tokens.PagePad, end = Tokens.PagePad, top = Tokens.PagePad, bottom = pageBottomPadding())) {

        // ── VIN (passive CAN 0x40A) ──────────────────────────────────
        if (vs.vin.isNotEmpty()) {
            Row(
                pageEntrance(0, pageEntered).fillMaxWidth()
                    .background(Surf2, RoundedCornerShape(8.dp))
                    .border(Tokens.CardBorder, Brd, RoundedCornerShape(8.dp))
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                MonoLabel("VIN", 9.sp, Dim, letterSpacing = 0.1.sp)
                Spacer(Modifier.weight(1f))
                MonoText(vs.vin, 12.sp, Frost)
            }
            Spacer(Modifier.height(Tokens.SectionGap))
        }

        val frameCount = inv.values.sumOf { it.totalReceived }
        val dtcCount = dtcResults?.size ?: 0
        // A research run scans and reads by itself: no scan, clear or retry from the screen while it runs
        val dtcBusy = dtcScanning || dtcClearing || research.running
        val sessionMs  = remember(vs.framesPerSecond) { DiagnosticLogger.sessionDurationMs }
        val issueCount = inv.values.sumOf { it.validationIssues.size }

        // ── What the scanner's button and the Export logs card's SCAN / RESCAN both do: start a scan, or stop the running one ──
        val toggleScan: () -> Unit = {
                                if (dtcScanning) {
                                    dtcScanTicket?.let { DiagnosticLogger.dtcScans.cancel(it, System.currentTimeMillis()) }
                                    dtcScanJob?.cancel()
                                    dtcScanJob = null
                                    dtcScanning = false
                                    dtcError = "Scan aborted"
                                } else {
                                    dtcScanning = true
                                    dtcError = null
                                    dtcClearStatus = null
                                    scanComplete = false
                                    statusFilter = null
                                    moduleProgress = com.openrs.dash.diagnostics.DtcScanner.MODULES
                                        .associate { it.name to null as ModuleScanStatus? }
                                    val ticket = DiagnosticLogger.dtcScans.begin("manual",
                                        com.openrs.dash.diagnostics.DtcScanner.MODULES.map { it.name }, System.currentTimeMillis())
                                    dtcScanTicket = ticket
                                    dtcView.begin(ticket)
                                    dtcScanJob = scope.launch(Dispatchers.IO) {
                                      try {
                                        // Baseline for NEW / RESOLVED: the latest saved scan, before this one is saved
                                        val prev = com.openrs.dash.diagnostics.DtcScanner(ctx).getPreviousScan()
                                        withContext(Dispatchers.Main) { previousScan = prev }

                                        var result = try {
                                            onScanDtcs?.invoke { name, status ->
                                                DiagnosticLogger.dtcScans.progress(ticket, name, status)
                                                // Update progress on Main thread
                                                launch(Dispatchers.Main) {
                                                    moduleProgress = moduleProgress + (name to status)
                                                }
                                            }
                                        } catch (e: kotlinx.coroutines.CancellationException) {
                                            throw e
                                        } catch (_: Exception) { null }
                                        // Fetch freeze frames if codes were found
                                        if (result != null && result.codes.isNotEmpty() && onFetchFreezeFrames != null) {
                                            try {
                                                val updatedCodes = onFetchFreezeFrames.invoke(result.codes)
                                                result = result.copy(codes = updatedCodes)
                                            } catch (_: Exception) { /* freeze frame fetch is best-effort */ }
                                        }
                                        withContext(Dispatchers.Main) {
                                            if (dtcScanning) {
                                                dtcScanning = false
                                                if (result != null) {
                                                    // Screen, export and count only if this scan still owns the record
                                                    if (dtcView.finish(ticket, result, System.currentTimeMillis())) dtcScanResult = dtcView.result
                                                    else dtcError = "Scan result not shown — a newer scan or connection session replaced it"
                                                } else {
                                                    dtcError = "Scan failed — check adapter connection"
                                                    DiagnosticLogger.dtcScans.fail(ticket, System.currentTimeMillis(), "Scan failed")
                                                }
                                            }
                                            dtcScanJob = null
                                        }
                                      } catch (e: kotlinx.coroutines.CancellationException) {
                                        // Screen disposed (or aborted — then already CANCELLED and this is a no-op).
                                        // A plain ledger write: no withContext under cancellation.
                                        DiagnosticLogger.dtcScans.interrupt(ticket, System.currentTimeMillis(), "DIAG screen closed")
                                        throw e
                                      }
                                    }
                                }
        }

        // ── Export logs: what the export will hold, then the one export button (GARAGE opens here) ──
        val driveState by com.openrs.dash.OpenRSDashApp.instance.driveState.collectAsState()
        var crashesCleared by remember { mutableStateOf(0) }
        val crashCount = remember(crashesCleared) { DiagnosticExporter.crashFiles(ctx).size }
        // One read of the session's scan record for both cards: the export row and the CAR headline say the same thing,
        // also on a page composed after the scan (another tab visited, or the scan made on connect)
        val scanRecord by DiagnosticLogger.dtcScans.record.collectAsState()
        val unitPrefs by UserPrefsStore.prefs.collectAsState()
        val latestDrive by remember { com.openrs.dash.OpenRSDashApp.instance.driveDb.driveDao().observeLatestFinishedDrive() }
            .collectAsState(initial = null)
        val latestDriveLabel = latestDrive?.takeIf { !com.openrs.dash.demo.DemoMode.isActive }
            ?.let { "${it.name ?: "Drive"} · ${unitPrefs.distance(it.distanceKm).text}" }
        val contents = ExportLogContents.of(
            connected = vs.isConnected, sessionMs = sessionMs, logLines = DiagnosticLogger.slcanLineCount,
            scan = scanRecord, scanning = dtcScanning, driveRecording = driveState.isRecording,
            latestDrive = latestDriveLabel,
            crashCount = crashCount, validationIssues = issueCount,
            research = research, sessionStartMs = DiagnosticLogger.sessionStartMs,
        )
        ExportLogsCard(
            contents = contents, exporting = exporting,
            actionsEnabled = !dtcBusy && vs.isConnected && onScanDtcs != null,
            onAction = { if (it == ExportLogContents.Action.RESEARCH) researchSheetOpen = true else toggleScan() },
            onExport = {
                exporting = true
                scope.launch(Dispatchers.IO) {
                    val shared = DiagnosticExporter.share(ctx)
                    withContext(Dispatchers.Main) {
                        exporting = false
                        if (!shared) snackbarHostState?.showSnackbar(DiagnosticExporter.SNAPSHOT_EXPORT_FAILED)
                    }
                }
            },
            modifier = pageEntrance(1, pageEntered),
        )
        Spacer(Modifier.height(Tokens.CardGap))

        // ── CAR: the fault-code result is the headline; the card opens the Car sheet ──
        run {
            val chgAvail = scalarAvailFor(vs.batteryVoltage >= 0, vs.fieldLastUpdateMs["batteryVoltage"]).whenDisconnected(vs.isConnected)
            val chgShown = chgAvail == TempAvail.AVAILABLE || chgAvail == TempAvail.STALE
            val socAvail = scalarAvailFor(vs.batterySoc >= 0, vs.fieldLastUpdateMs["batterySoc"]).whenDisconnected(vs.isConnected)
            val socShown = socAvail == TempAvail.AVAILABLE || socAvail == TempAvail.STALE
            GarageCarCard(
                headline = carHeadline(scanRecord, dtcScanning, dtcScanElapsed, vs.isConnected),
                readouts = listOf(
                    // PCM 0x0304 as reported, the charging target (#365): the same label as the Car sheet's BATTERY panel
                    Readout(ChargeTarget.DIAG_LABEL, if (chgShown) "${"%.2f".format(vs.batteryVoltage)} V" else "— —",
                        sub = if (chgAvail == TempAvail.STALE) "STALE" else null),
                    Readout("SoC", if (socShown) "${vs.batterySoc.roundToInt()}%" else "— —",
                        sub = if (socAvail == TempAvail.STALE) "STALE" else null),
                    // Live-only: the last frame stays in VehicleState after a drop
                    Readout("ENGINE", if (vs.isConnected) engineStatusLabel(vs.engineState360) else "— —"),
                ),
                onOpen = { carSheetOpen = true },
                modifier = pageEntrance(2, pageEntered),
            )
        }

        // ── Fault-code scanner: drawn in the Car sheet ──
        val scannerContent: @Composable () -> Unit = {
            Column {
                Spacer(Modifier.height(4.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    // Scan button
                    Box(
                        Modifier.weight(1f)
                            .background(
                                if (!dtcBusy && vs.isConnected && onScanDtcs != null)
                                    Brush.horizontalGradient(listOf(accent.copy(0.12f), accent.copy(0.06f)))
                                else Brush.horizontalGradient(listOf(Dim.copy(0.1f), Dim.copy(0.05f))),
                                RoundedCornerShape(10.dp)
                            )
                            .border(
                                1.dp,
                                if (!dtcBusy && vs.isConnected && onScanDtcs != null) accent.copy(0.35f) else Dim.copy(0.2f),
                                RoundedCornerShape(10.dp)
                            )
                            .pressClick(
                                enabled = (dtcScanning)
                                    || (!dtcBusy && vs.isConnected && onScanDtcs != null)
                            ) {
                                toggleScan()
                            }
                            .padding(vertical = 13.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        MonoLabel(
                            when {
                                dtcScanning     -> "\u25A0  ABORT  (${dtcScanElapsed}s)"
                                !vs.isConnected -> "CONNECT TO SCAN"
                                else            -> "\u27F3  SCAN ALL MODULES"
                            },
                            11.sp,
                            when {
                                dtcScanning -> Warn
                                !dtcBusy && vs.isConnected && onScanDtcs != null -> actionInk(accent)
                                else -> Dim
                            },
                            letterSpacing = 0.08.sp
                        )
                    }

                    // Dismiss button — clears results from the display
                    if (dtcScanResult != null) {
                        Box(
                            Modifier.width(72.dp)
                                .background(Surf3, RoundedCornerShape(10.dp))
                                .border(CardBorder, Dim.copy(0.3f), RoundedCornerShape(10.dp))
                                .clickable(enabled = !dtcBusy) { dtcView.clear(); dtcScanResult = null; dtcError = null; dtcClearStatus = null; statusFilter = null }
                                .padding(vertical = 13.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            MonoLabel("DISMISS", 9.sp, Dim)
                        }
                    }
                }

                // Clear Fault Codes button — shown when there are stored faults and adapter is connected
                val hasFaults = dtcScanResult?.codes?.isNotEmpty() == true
                if (hasFaults || dtcClearing) {
                    Spacer(Modifier.height(6.dp))
                    Box(
                        Modifier.fillMaxWidth()
                            .background(
                                if (!dtcBusy && vs.isConnected && onClearDtcs != null)
                                    Orange.copy(alpha = 0.10f)
                                else Orange.copy(alpha = 0.04f),
                                RoundedCornerShape(10.dp)
                            )
                            .border(
                                1.dp,
                                if (!dtcBusy && vs.isConnected && onClearDtcs != null) Orange.copy(0.45f) else Orange.copy(0.15f),
                                RoundedCornerShape(10.dp)
                            )
                            .clickable(enabled = !dtcBusy && vs.isConnected && onClearDtcs != null) {
                                showClearConfirm = true
                            }
                            .padding(vertical = 13.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        MonoLabel(
                            if (dtcClearing) "CLEARING..." else "⚠  CLEAR FAULT CODES (0x14)",
                            11.sp,
                            if (!dtcBusy && vs.isConnected && onClearDtcs != null) Orange.copy(0.9f) else Orange.copy(0.35f),
                            letterSpacing = 0.06.sp
                        )
                    }
                }

                Spacer(Modifier.height(4.dp))
                if (dtcClearStatus == null) {
                    if (dtcScanning && moduleProgress.isNotEmpty()) {
                        // Per-module progress badges
                        Row(
                            Modifier.fillMaxWidth().padding(bottom = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            for ((name, status) in moduleProgress) {
                                val (bg, fg) = when (status) {
                                    null -> accent.copy(0.15f) to accent  // querying
                                    ModuleScanStatus.OK -> Ok.copy(0.12f) to Ok
                                    ModuleScanStatus.TIMEOUT -> Warn.copy(0.12f) to Warn
                                    else -> Orange.copy(0.12f) to Orange
                                }
                                Box(
                                    Modifier
                                        .background(bg, RoundedCornerShape(4.dp))
                                        .border(CardBorder, fg.copy(0.3f), RoundedCornerShape(4.dp))
                                        .padding(horizontal = 6.dp, vertical = 3.dp)
                                ) {
                                    MonoLabel(
                                        when (status) {
                                            null -> "$name..."
                                            ModuleScanStatus.OK -> {
                                                val count = dtcResults?.count { it.module == name } ?: 0
                                                "✓ $name ($count)"
                                            }
                                            ModuleScanStatus.TIMEOUT -> "⚠ $name"
                                            else -> "✗ $name"
                                        },
                                        8.sp, fg
                                    )
                                }
                            }
                        }
                    } else {
                        MonoLabel(
                            when {
                                dtcScanning -> "Querying PCM, BCM, ABS, AWD, PSCM, GFM..."
                                dtcClearing && com.openrs.dash.demo.DemoMode.isActive ->
                                    "Demo: clearing simulated fault codes — nothing is sent to the car..."
                                dtcClearing -> "Sending UDS 0x14 to all modules — do not disconnect..."
                                else        -> DTC_SCAN_HINT
                            },
                            9.sp, Dim, modifier = Modifier.padding(bottom = 6.dp)
                        )
                    }
                }

                // Clear status confirmation
                if (dtcClearStatus != null) {
                    Box(
                        Modifier.fillMaxWidth()
                            .background(Ok.copy(alpha = 0.08f), RoundedCornerShape(8.dp))
                            .border(CardBorder, Ok.copy(0.3f), RoundedCornerShape(8.dp))
                            .padding(10.dp)
                    ) {
                        MonoLabel("✓  ${dtcClearStatus}", 10.sp, Ok)
                    }
                    Spacer(Modifier.height(6.dp))
                }

                // Error
                if (dtcError != null) {
                    MonoLabel("⚠ ${dtcError}", 10.sp, Warn, modifier = Modifier.padding(bottom = 6.dp))
                }

                // Results
                val results = dtcResults
                val scanRes = dtcScanResult
                var lastResults by remember { mutableStateOf<List<DtcResult>?>(null) }
                if (results != null) lastResults = results
                AnimatedVisibility(visible = results != null) {
                    lastResults?.let { r ->
                        // NEW / RESOLVED only over modules read OK in both scans (#215)
                        val diff = com.openrs.dash.diagnostics.DtcScanner.computeDiff(r, previousScan,
                            scanRes?.moduleStatuses ?: emptyMap())
                        Column(Modifier.fillMaxWidth()) {
                            // Status filter chips (only when there are results)
                            if (r.isNotEmpty()) {
                                Row(
                                    Modifier.fillMaxWidth().padding(bottom = 6.dp),
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    val filters = listOf<DtcStatus?>(null) + DtcStatus.entries.filter { s ->
                                        r.any { it.status == s }
                                    }
                                    for (filter in filters) {
                                        val active = statusFilter == filter
                                        val count = if (filter == null) r.size else r.count { it.status == filter }
                                        val label = if (filter == null) "ALL" else filter.label.uppercase()
                                        Box(
                                            Modifier
                                                .background(
                                                    if (active) accent.copy(pillBgAlpha(0.15f)) else Surf3,
                                                    RoundedCornerShape(6.dp)
                                                )
                                                .border(
                                                    CardBorder,
                                                    if (active) accent.copy(borderAlpha(0.5f)) else Brd,
                                                    RoundedCornerShape(6.dp)
                                                )
                                                .clickable { statusFilter = if (filter == statusFilter) null else filter }
                                                .padding(horizontal = 8.dp, vertical = 4.dp)
                                        ) {
                                            MonoLabel("$label ($count)", 8.sp,
                                                if (active) actionInk(accent) else Dim)
                                        }
                                    }
                                }
                            }

                            val filtered = if (statusFilter != null) r.filter { it.status == statusFilter } else r
                            if (filtered.isEmpty() && r.isEmpty()) {
                                // Zero codes is only clean when every module gave a valid reply (#215)
                                val notScanned = scanRes?.moduleStatuses?.filter { it.value != ModuleScanStatus.OK }
                                if (notScanned.isNullOrEmpty()) {
                                    Box(
                                        Modifier.fillMaxWidth()
                                            .background(Ok.copy(alpha = 0.08f), RoundedCornerShape(10.dp))
                                            .border(CardBorder, Ok.copy(0.25f), RoundedCornerShape(10.dp))
                                            .padding(14.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        MonoLabel("✓  NO FAULT CODES — all modules clean", 11.sp, Ok)
                                    }
                                } else {
                                    val total = scanRes.moduleStatuses.size
                                    Box(
                                        Modifier.fillMaxWidth()
                                            .background(Warn.copy(alpha = 0.06f), RoundedCornerShape(10.dp))
                                            .border(CardBorder, Warn.copy(0.25f), RoundedCornerShape(10.dp))
                                            .padding(14.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        MonoLabel("NO CODES IN ${total - notScanned.size} OF $total MODULES — NOT A CLEAN SCAN", 11.sp, Warn)
                                    }
                                }
                            } else if (filtered.isNotEmpty()) {
                                val grouped = filtered.groupBy { it.module }
                                val moduleOrder = listOf("PCM", "BCM", "ABS", "AWD", "PSCM", "GFM")
                                Column(
                                    Modifier.fillMaxWidth()
                                        .background(Surf2, RoundedCornerShape(10.dp))
                                        .border(CardBorder, Brd, RoundedCornerShape(10.dp))
                                        .padding(10.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    var dtcIdx = 0
                                    for (moduleName in moduleOrder) {
                                        val moduleDtcs = grouped[moduleName] ?: continue
                                        MonoLabel(moduleName, 9.sp, actionInk(accent), letterSpacing = 1.sp)
                                        moduleDtcs.forEach { dtc ->
                                            Box(pageEntrance(dtcIdx, scanComplete, staggerDelayMs = 60)) {
                                                DtcRow(
                                                    dtc = dtc,
                                                    isNew = diff.isNew(dtc),
                                                    onClick = {
                                                        selectedDtc = dtc
                                                        // Load history in background
                                                        scope.launch(Dispatchers.IO) {
                                                            val hist = try {
                                                                com.openrs.dash.diagnostics.DtcScanner(ctx).getCodeHistory(dtc.code)
                                                            } catch (_: Exception) { null }
                                                            withContext(Dispatchers.Main) { selectedDtcHistory = hist }
                                                        }
                                                    }
                                                )
                                            }
                                            dtcIdx++
                                        }
                                    }
                                }
                            }

                            // Modules without a valid reply, with retry buttons (#215). A refusal (NRC) won't change on retry.
                            val notScanned = scanRes?.moduleStatuses?.filter { it.value != ModuleScanStatus.OK }
                            if (!notScanned.isNullOrEmpty()) {
                                Spacer(Modifier.height(6.dp))
                                Column(
                                    Modifier.fillMaxWidth()
                                        .background(Warn.copy(0.06f), RoundedCornerShape(10.dp))
                                        .border(CardBorder, Warn.copy(0.25f), RoundedCornerShape(10.dp))
                                        .padding(10.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    MonoLabel("⚠  NOT SCANNED", 9.sp, Warn, letterSpacing = 1.sp)
                                    for ((name, moduleStatus) in notScanned) {
                                        Row(
                                            Modifier.fillMaxWidth(),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.SpaceBetween
                                        ) {
                                            // The write that failed, when the app knows it — from the scan on screen (#215)
                                            MonoLabel(com.openrs.dash.diagnostics.DtcScanView.notScannedText(scanRes, name,
                                                ::notScannedReason), 9.sp, Dim)
                                            if (onRetryScanModule != null && vs.isConnected && moduleStatus != ModuleScanStatus.REJECTED) {
                                                var retrying by remember(name) { mutableStateOf(false) }
                                                Box(
                                                    Modifier
                                                        .background(accent.copy(0.10f), RoundedCornerShape(6.dp))
                                                        .border(CardBorder, accent.copy(0.3f), RoundedCornerShape(6.dp))
                                                        .clickable(enabled = !retrying) {
                                                            retrying = true
                                                            // The scan this retry belongs to — captured now, not after the await (#215)
                                                            val retryTicket = dtcView.ticket
                                                            scope.launch(Dispatchers.IO) {
                                                                val retry = try {
                                                                    onRetryScanModule.invoke(name)
                                                                } catch (e: Exception) {
                                                                    if (e is kotlinx.coroutines.CancellationException) throw e
                                                                    com.openrs.dash.data.DtcModuleRetry(name, emptyList(), ModuleScanStatus.ERROR,
                                                                        "retry failed — ${com.openrs.dash.diagnostics.LogText.sanitizeReason(e)}")
                                                                }
                                                                withContext(Dispatchers.Main) {
                                                                    retrying = false
                                                                    // Merged into the latest result and the export together; dropped if a newer
                                                                    // scan or session took over meanwhile
                                                                    if (retryTicket != null &&
                                                                        dtcView.retryFinished(retryTicket, retry, System.currentTimeMillis())) {
                                                                        dtcScanResult = dtcView.result
                                                                    }
                                                                }
                                                            }
                                                        }
                                                        .padding(horizontal = 8.dp, vertical = 3.dp)
                                                ) {
                                                    MonoLabel(
                                                        if (retrying) "..." else "RETRY",
                                                        8.sp, actionInk(accent)
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }

                            // Resolved codes (from diff)
                            if (diff.goneCodes.isNotEmpty()) {
                                Spacer(Modifier.height(6.dp))
                                Column(
                                    Modifier.fillMaxWidth()
                                        .background(Ok.copy(0.06f), RoundedCornerShape(10.dp))
                                        .border(CardBorder, Ok.copy(0.2f), RoundedCornerShape(10.dp))
                                        .padding(10.dp),
                                    verticalArrangement = Arrangement.spacedBy(2.dp)
                                ) {
                                    MonoLabel("NOT FOUND THIS SCAN — WAS IN THE LAST SCAN", 9.sp, Ok, letterSpacing = 1.sp)
                                    for (gone in diff.goneCodes) {
                                        MonoLabel("${gone.module} ${gone.displayCode}", 9.sp, Ok.copy(0.7f))
                                    }
                                }
                            }
                            // What NEW / NOT FOUND compared — modules read OK in both scans only
                            previousScan?.let { prev ->
                                val all = scanRes?.moduleStatuses?.keys ?: emptySet()
                                val skipped = all - diff.comparedModules
                                Spacer(Modifier.height(6.dp))
                                MonoLabel(
                                    "Compared with the last saved scan (" +
                                        java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT)
                                            .format(java.util.Date(prev.timestampMs)) + ") over " +
                                        (if (diff.comparedModules.isEmpty()) "no module" else diff.comparedModules.sorted().joinToString(", ")) +
                                        (if (skipped.isNotEmpty()) " · not compared (not read in both): ${skipped.sorted().joinToString(", ")}" else "") +
                                        (if (diff.baseCodeOnly) " · older saved codes have no failure type — matched by base code" else "") + ".",
                                    8.sp, Dim
                                )
                            }

                            Spacer(Modifier.height(8.dp))
                            val duration = scanRes?.scanDurationMs?.let { " in ${it / 1000}s" } ?: ""
                            MonoLabel(
                                "${r.size} fault code(s) in ${r.map { it.module }.distinct().size} module(s) · " +
                                    "${scanRes?.moduleStatuses?.count { it.value == ModuleScanStatus.OK } ?: 0} of " +
                                    "${scanRes?.moduleStatuses?.size ?: 0} module(s) scanned$duration.",
                                9.sp, Dim, modifier = Modifier.padding(bottom = 10.dp)
                            )
                        }
                    }
                }
            }
        }

        // ── DTC Detail Sheet ──
        selectedDtc?.let { dtc ->
            DtcDetailSheet(
                dtc = dtc,
                history = selectedDtcHistory,
                knownIssueNote = com.openrs.dash.diagnostics.DtcDatabase.knownIssue(dtc.code),
                onDismiss = { selectedDtc = null; selectedDtcHistory = null }
            )
        }

        // ── Clear DTC confirmation dialog (outside collapsible so it always works) ──
        if (showClearConfirm) {
            AlertDialog(
                onDismissRequest = { showClearConfirm = false },
                containerColor = SurfUp,
                titleContentColor = Frost,
                textContentColor = Dim,
                title = { Text("Clear All Fault Codes?", fontFamily = ShareTechMono, fontSize = 14.sp) },
                text = {
                    val modules = com.openrs.dash.diagnostics.DtcScanner.MODULES.joinToString(", ") { it.name }
                    Text(
                        if (com.openrs.dash.demo.DemoMode.isActive)
                            "Demo mode: clears the simulated fault list only. Nothing is sent to the car.\n\n" +
                            "Each simulated module ($modules) acknowledges, as the real ECUs would."
                        else
                            dtcClearBody(com.openrs.dash.diagnostics.DtcScanner.MODULES.size, modules),
                        fontFamily = ShareTechMono, fontSize = 11.sp
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        showClearConfirm = false
                        dtcClearing = true
                        dtcError = null
                        dtcClearStatus = null
                        scope.launch(Dispatchers.IO) {
                            val ack = try {
                                onClearDtcs?.invoke()
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                throw e
                            } catch (_: Exception) { null }
                            withContext(Dispatchers.Main) {
                                dtcClearing = false
                                when {
                                    ack == null || ack.isEmpty() -> {
                                        dtcError = "Clear failed — no response from ECUs"
                                    }
                                    else -> {
                                        val ok  = ack.count { it.value }
                                        val all = ack.size
                                        // Counts MODULES that acknowledged 0x14, not codes — a module with
                                        // no codes still acks. Rescan to see what (if anything) remains.
                                        dtcClearStatus = if (ok == all)
                                            "Clear acknowledged by $ok/$all modules (${ack.keys.joinToString(", ")}) — rescan to confirm"
                                        else
                                            "Clear acknowledged by $ok/$all modules — no ack: " +
                                                ack.filterValues { !it }.keys.joinToString(", ") + " — rescan to confirm"
                                        dtcScanResult = null
                                        statusFilter = null
                                        com.openrs.dash.OpenRSDashApp.instance.activeDtcCount.value = 0
                                    }
                                }
                            }
                        }
                    }) {
                        Text("CLEAR", fontFamily = ShareTechMono, color = Orange, fontSize = 12.sp)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showClearConfirm = false }) {
                        Text("CANCEL", fontFamily = ShareTechMono, color = Dim, fontSize = 12.sp)
                    }
                }
            )
        }

        // ── Car detail (vehicle, battery, buttons): drawn in the Car sheet ──
        val carDetailContent: @Composable () -> Unit = {
            Column {
                if (!vs.isConnected) {
                    // When disconnected the VEHICLE / BATTERY / BUTTONS rows would be all dashes — one line instead.
                    Box(
                        Modifier.fillMaxWidth()
                            .instrumentSurface()
                            .padding(vertical = 20.dp, horizontal = 16.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            InstrumentLabel("VEHICLE \u00B7 BATTERY \u00B7 BUTTONS")
                            Spacer(Modifier.height(6.dp))
                            MonoLabel("Connect to view live data", 12.sp, Mid, letterSpacing = 0.1.sp)
                        }
                    }
                } else {
                // Availability-aware placeholders so startup/stale states read cleanly
                // rather than leaking the raw -1 sentinel as "-1.00V".
                fun availSub(a: TempAvail) = when (a) {
                    TempAvail.WARMING     -> "WARMING"
                    TempAvail.STALE       -> "STALE"
                    TempAvail.UNAVAILABLE -> "N/A"
                    TempAvail.AVAILABLE   -> null
                }
                fun shown(a: TempAvail) = a == TempAvail.AVAILABLE || a == TempAvail.STALE
                val battVAvail    = scalarAvailFor(vs.batteryVoltage >= 0, vs.fieldLastUpdateMs["batteryVoltage"]).whenDisconnected(vs.isConnected)
                val battAAvail    = scalarAvailFor(vs.batteryCurrentA > -900, vs.fieldLastUpdateMs["batteryCurrentA"]).whenDisconnected(vs.isConnected)
                val battSocAvail  = scalarAvailFor(vs.batterySoc >= 0, vs.fieldLastUpdateMs["batterySoc"]).whenDisconnected(vs.isConnected)
                val prefs by UserPrefsStore.prefs.collectAsState()
                val battTempAvail = scalarAvailFor(vs.batteryTempC > -90, vs.fieldLastUpdateMs["batteryTempC"]).whenDisconnected(vs.isConnected)
                val chgTgtAvail   = scalarAvailFor(vs.batteryChargingVoltageDesired >= 0, vs.fieldLastUpdateMs["batteryChargingVoltageDesired"]).whenDisconnected(vs.isConnected)
                val socColor = when {
                    battSocAvail != TempAvail.AVAILABLE -> Color.Unspecified
                    vs.batterySoc < 50 -> Orange
                    vs.batterySoc < 70 -> Warn
                    else -> Color.Unspecified
                }
                DiagVehiclePanel(vs)
                Spacer(Modifier.height(Tokens.CardGap))
                ReadoutGrid(
                    rows = listOf(
                        listOf(
                            // PCM 0x0304 as reported, the charging target (#365)
                            Readout(ChargeTarget.DIAG_LABEL, if (shown(battVAvail)) "${"%.2f".format(vs.batteryVoltage)} V" else "— —", sub = availSub(battVAvail)),
                            // Sign = direction (+ charging, − discharging); no colour
                            Readout("CURRENT", if (shown(battAAvail)) "${"%+.1f".format(vs.batteryCurrentA)} A" else "— —", sub = availSub(battAAvail)),
                            Readout("SoC", if (shown(battSocAvail)) "${vs.batterySoc.roundToInt()}%" else "— —", color = socColor, sub = availSub(battSocAvail)),
                        ),
                        listOf(
                            Readout("TEMP", if (shown(battTempAvail)) prefs.temp(vs.batteryTempC) else "— —", sub = availSub(battTempAvail)),
                            Readout("CHARGE TARGET", if (shown(chgTgtAvail)) "${"%.1f".format(vs.batteryChargingVoltageDesired)} V" else "— —", sub = availSub(chgTgtAvail)),
                            null,
                        ),
                    ),
                    level = if (socColor == Orange) Level.CRIT else if (socColor == Warn) Level.WARN else Level.NORMAL,
                    captions = mapOf(0 to "BATTERY")
                )
                Spacer(Modifier.height(Tokens.CardGap))
                // ── Live button inputs (0x070, 0x260, 0x305, 0x2D8) ─────────────────
                fun held(b: Boolean?) = when (b) {
                    true -> "HELD"
                    false -> "— —"
                    null -> "UNKNOWN"
                }
                ReadoutGrid(
                    rows = listOf(listOf(
                        Readout("MODE", held(vs.driveModeButtonPressed), color = if (vs.driveModeButtonPressed) accent else Color.Unspecified),
                        Readout("SUSP", held(vs.suspensionButtonPressed), color = if (vs.suspensionButtonPressed) accent else Color.Unspecified),
                        Readout("ASS", held(vs.startStop.buttonPressed), color = if (vs.startStop.buttonPressed) accent else Color.Unspecified),
                        Readout("ESC OFF", held(vs.escOffButtonPressed), color = if (vs.escOffButtonPressed == true) Orange else Color.Unspecified),
                    ), listOf(
                        // 0x2D8 byte0 bit7, raw (#642): flips with each start-stop press; set = start-stop off (button
                        // lit in one stationary car check). DIAG shows the raw bit as SET / CLEAR, never ON / OFF
                        Readout("S/S LATCH", startStopLatchText(vs.startStop.latched)),
                        null, null, null,
                    )),
                    captions = mapOf(0 to "BUTTONS")
                )
                }  // end else (connected)

            }
        }

        // ── The Adapter sheet's lower half: this session's counters, the session reset and the crash history ──
        val adapterExtras: @Composable () -> Unit = {
            Column {
                ReadoutGrid(
                    rows = listOf(
                        listOf(
                            Readout("SESSION", DiagnosticLogger.formatDuration(sessionMs)),
                            Readout("FPS", if (vs.isConnected) "${vs.framesPerSecond.roundToInt()}" else "— —"),  // held rate isn't a live one
                        ),
                        listOf(
                            Readout("FRAMES", "$frameCount"),
                            Readout("IDs", "${inv.size}"),
                        ),
                    ),
                    captions = mapOf(0 to "THIS SESSION")
                )
                // ── Reset Session ────────────────────────────────────────────────
                if (vs.isConnected) {
                    var confirmReset by remember { mutableStateOf(false) }
                    Row(
                        Modifier.fillMaxWidth().padding(bottom = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        InstrumentLabel("SESSION")
                        Spacer(Modifier.weight(1f))
                        if (confirmReset) {
                            MonoLabel("Reset all data?", 10.sp, Orange)
                            Spacer(Modifier.width(8.dp))
                            Box(
                                Modifier
                                    .background(Orange.copy(0.15f), RoundedCornerShape(6.dp))
                                    .border(CardBorder, Orange.copy(0.4f), RoundedCornerShape(6.dp))
                                    .clickable {
                                        onResetSession()
                                        confirmReset = false
                                    }
                                    .heightIn(min = 48.dp)
                                    .padding(horizontal = 14.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                MonoLabel("CONFIRM", 11.sp, Orange, FontWeight.Bold, 0.3.sp)
                            }
                            Box(
                                Modifier
                                    .background(Surf2, RoundedCornerShape(6.dp))
                                    .border(CardBorder, Brd, RoundedCornerShape(6.dp))
                                    .clickable { confirmReset = false }
                                    .heightIn(min = 48.dp)
                                    .padding(horizontal = 14.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                MonoLabel("CANCEL", 11.sp, Mid, FontWeight.Bold, 0.3.sp)
                            }
                        } else {
                            Box(
                                Modifier
                                    .background(Surf2, RoundedCornerShape(6.dp))
                                    .border(CardBorder, Brd, RoundedCornerShape(6.dp))
                                    .clickable { confirmReset = true }
                                    .heightIn(min = 48.dp)
                                    .padding(horizontal = 14.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                MonoLabel("RESET SESSION", 11.sp, Mid, FontWeight.Bold, 0.3.sp)
                            }
                        }
                    }
                }
                Spacer(Modifier.height(Tokens.SectionGap))
                InstrumentLabel("CRASH HISTORY")
                Spacer(Modifier.height(6.dp))
                CrashHistorySection(onCleared = { crashesCleared++ })
            }
        }

        Spacer(Modifier.height(Tokens.CardGap))

        afterDtcScanner(adapterExtras)


        Spacer(Modifier.height(Tokens.SectionGap))

        // ── Developer (collapsed by default; wraps expert-tier tools) ─────────
        SectionLabel("DEVELOPER", collapsible = true, expanded = developerExpanded,
            onToggle = { developerExpanded = !developerExpanded },
            modifier = pageEntrance(3, pageEntered))
        AnimatedVisibility(
            visible = developerExpanded,
            enter = expandVertically(spring(stiffness = Spring.StiffnessLow)) + fadeIn(),
            exit = shrinkVertically(spring(stiffness = Spring.StiffnessMediumLow)) + fadeOut()
        ) {
            // Nested tools sit on an indented rule — they read as DEVELOPER's children, not top-level sections.
            Column(
                Modifier.drawBehind {
                    drawLine(Brd.copy(alpha = 0.6f), Offset(1.dp.toPx(), 0f), Offset(1.dp.toPx(), size.height), 2.dp.toPx())
                }.padding(start = 12.dp)
            ) {


        // ── DID Prober (collapsed by default) ────────────────────────────────
        SectionLabel("DID PROBER", collapsible = true, expanded = didProberExpanded,
            onToggle = { didProberExpanded = !didProberExpanded })
        AnimatedVisibility(
            visible = didProberExpanded,
            enter = expandVertically(spring(stiffness = Spring.StiffnessLow)) + fadeIn(),
            exit = shrinkVertically(spring(stiffness = Spring.StiffnessMediumLow)) + fadeOut()
        ) {
            Column { DidProberSection(vs, onSendRawQuery) }
        }

        // ── Request capture (#209 Step B): beside the DID prober, this connection only ──
        onRequestCapture?.let { set ->
            RequestCaptureRow(on = requestCaptureOn, enabled = vs.isConnected && !com.openrs.dash.demo.DemoMode.isActive,
                onChange = { want ->
                    // A refusal has a reason on screen (the spec review's N5): no live link at the moment of the tap
                    if (!set(want)) scope.launch { snackbarHostState?.showSnackbar(REQUEST_CAPTURE_REFUSED) }
                })
        }

        Spacer(Modifier.height(Tokens.SectionGap))

        // ── Live CAN Output (collapsed by default) ───────────────────────────
        SectionLabel("LIVE CAN OUTPUT", collapsible = true, expanded = canOutputExpanded,
            onToggle = { canOutputExpanded = !canOutputExpanded })
        AnimatedVisibility(
            visible = canOutputExpanded,
            enter = expandVertically(spring(stiffness = Spring.StiffnessLow)) + fadeIn(),
            exit = shrinkVertically(spring(stiffness = Spring.StiffnessMediumLow)) + fadeOut()
        ) {
            Column {
                Spacer(Modifier.height(4.dp))
                Column(
                    Modifier.fillMaxWidth()
                        .background(Surf3, Tokens.CardShape)
                        .border(Tokens.CardBorder, Brd, Tokens.CardShape)
                        .padding(Tokens.InnerV)
                ) {
                    val displayLines = lines.takeLast(20)
                    if (displayLines.isEmpty() && vs.isConnected) {
                        MonoLabel("Connected — waiting for first CAN frame...", 10.sp, Warn)
                    } else if (displayLines.isEmpty()) {
                        MonoLabel("Connect to WiCAN to see raw output.", 10.sp, Dim)
                    } else {
                        displayLines.forEach { line ->
                            val parts = line.trim().split(" ", limit = 2)
                            Row(Modifier.padding(vertical = 1.dp)) {
                                if (parts.size >= 2) {
                                    MonoLabel(parts[0], 10.sp, accentMid(), letterSpacing = 0.05.sp)   // CAN id — not a warning
                                    Spacer(Modifier.width(12.dp))
                                    MonoText(parts[1], 10.sp, Mid)
                                } else {
                                    MonoText(line, 10.sp, Mid)
                                }
                            }
                        }
                    }
                }
            }
        }

        if (inv.isNotEmpty()) {
            Spacer(Modifier.height(Tokens.SectionGap))

            // ── Frame Inventory (collapsed by default) ───────────────────────
            SectionLabel("FRAME INVENTORY (${inv.size} IDs)", collapsible = true,
                expanded = frameInvExpanded, onToggle = { frameInvExpanded = !frameInvExpanded })
            AnimatedVisibility(
                visible = frameInvExpanded,
                enter = expandVertically(spring(stiffness = Spring.StiffnessLow)) + fadeIn(),
                exit = shrinkVertically(spring(stiffness = Spring.StiffnessMediumLow)) + fadeOut()
            ) {
                Column {
                    Spacer(Modifier.height(4.dp))
                    FrameCoverageGrid(
                        inventory = inv,
                        knownIds = CanDecoder.KNOWN_IDS,
                        sessionStartMs = DiagnosticLogger.sessionStartMs
                    )
                }
            }
        }

        Spacer(Modifier.height(Tokens.SectionGap))

        // ── PID Browser (collapsed by default) ───────────────────────────────
        SectionLabel("PID BROWSER", collapsible = true, expanded = pidBrowserExpanded,
            onToggle = { pidBrowserExpanded = !pidBrowserExpanded })
        AnimatedVisibility(
            visible = pidBrowserExpanded,
            enter = expandVertically(spring(stiffness = Spring.StiffnessLow)) + fadeIn(),
            exit = shrinkVertically(spring(stiffness = Spring.StiffnessMediumLow)) + fadeOut()
        ) {
            Column { PidBrowserSection(
                onCopyNotify = { msg ->
                    if (snackbarHostState != null) {
                        scope.launch { snackbarHostState.showSnackbar(msg) }
                    }
                }
            ) }
        }

            } // DEVELOPER column
        } // DEVELOPER AnimatedVisibility

        if (researchSheetOpen) {
            GarageSheet(ResearchRunText.TITLE, ResearchRunText.SUB, onDismiss = {
                researchSheetOpen = false
                // The watch's list is only on this sheet: closing it ends the watch and writes what it saw
                com.openrs.dash.diagnostics.PressWatch.shared.stop(System.currentTimeMillis())
            }) {
                val now = wallClockMs()
                val stationary = com.openrs.dash.data.DriveState.freshSpeedKph(vs, now)?.let { it <= 0.0 }
                val refusal = if (onResearchStart == null) com.openrs.dash.diagnostics.ResearchRun.Refusal.NO_LINK
                    else com.openrs.dash.diagnostics.ResearchRun.refusal(research.running, vs.isConnected,
                        com.openrs.dash.demo.DemoMode.isActive, dtcBusy, stationary)
                var lastRefusal by remember { mutableStateOf<com.openrs.dash.diagnostics.ResearchRun.Refusal?>(null) }
                ResearchRunContent(
                    state = research, refusal = refusal ?: lastRefusal,
                    batteryText = if (vs.batterySoc >= 0) "Battery state of charge (BCM): ${"%.0f".format(vs.batterySoc)}%"
                        else "Battery state of charge not known",
                    nowMs = now,
                    onStart = { depth, module -> lastRefusal = onResearchStart?.invoke(depth, module) },
                    onStop = { com.openrs.dash.diagnostics.ResearchRun.shared.requestStop() },
                    press = com.openrs.dash.diagnostics.PressWatch.shared.snapshot(now),
                    // Passive, but only a live link has frames to watch; a simulation's frames never reach it
                    onPressWatch = if (vs.isConnected && !com.openrs.dash.demo.DemoMode.isActive) { start ->
                        val watch = com.openrs.dash.diagnostics.PressWatch.shared
                        if (start) watch.start(System.currentTimeMillis()) else watch.stop(System.currentTimeMillis())
                    } else null,
                    decodedIds = com.openrs.dash.can.CanDecoder.KNOWN_IDS,
                )
            }
        }
        if (carSheetOpen) {
            GarageSheet("Car", "Fault codes, vehicle, battery and buttons.", onDismiss = { carSheetOpen = false }) {
                InstrumentLabel("FAULT CODES")
                scannerContent()
                Spacer(Modifier.height(Tokens.SectionGap))
                carDetailContent()
            }
        }
    }
}

/**
 * DIAG's line under the scan button and the clear dialog's text. They name the statuses the scan shows
 * ([com.openrs.dash.data.DtcStatus]), never "permanent": a permanent code is one a clear cannot remove, and this scan
 * does not read that class (#745).
 */
internal const val DTC_SCAN_HINT = "Reads active, pending, and history fault codes from all modules."

/** The status line of a fault code's row: its status, and the lamp tag when the module asks for a warning lamp. */
internal fun dtcStatusLine(dtc: DtcResult): String =
    if (dtc.warningLamp == true) "${dtc.status.label} · $DTC_WARNING_LAMP_TAG" else dtc.status.label

/**
 * The status line of one saved occurrence of a fault code (the detail sheet's history): the status under its current
 * name, and the lamp tag when that scan saved it. A code saved before the flag was stored shows the status alone.
 */
internal fun dtcSavedStatusLine(entry: com.openrs.dash.data.DtcCodeEntity): String {
    val label = runCatching { com.openrs.dash.data.DtcStatus.valueOf(entry.status).label }.getOrDefault(entry.status)
    return if (entry.warningLamp == true) "$label · $DTC_WARNING_LAMP_TAG" else label
}

/** Status bit 7 (warningIndicatorRequested) as shown: the owner's wording (#745). */
internal const val DTC_WARNING_LAMP_TAG = "Warning lamp on"

/** The detail sheet's sentence for [DTC_WARNING_LAMP_TAG]. */
internal const val DTC_WARNING_LAMP_TEXT = "The module asks for a warning lamp for this code."

/** A fault code's explanation in its detail sheet: its status, then the lamp sentence when the module asks for one. */
internal fun dtcExplanation(dtc: DtcResult): String =
    if (dtc.warningLamp == true) "${dtc.status.explanation}\n$DTC_WARNING_LAMP_TEXT" else dtc.status.explanation

internal fun dtcClearBody(moduleCount: Int, modules: String): String =
    "This sends UDS Service 0x14 to all $moduleCount " +
    "ECU modules ($modules) to clear active, pending, and history DTCs.\n\n" +
    "Cleared codes may return if the underlying condition persists."

/**
 * DIAG's ENGINE readout (#328): 0x360 byte 7, which follows the engine on the captured car: 0x02 with the engine off, top
 * bit set while it runs. Any other value is shown raw and marked unidentified. Byte 0, which the old labels read, is not an
 * engine status (0xC0 with the engine off, 0xC0 / 0xC4 while running).
 */
internal fun engineStatusLabel(v: Int): String = when {
    v < 0          -> "—"
    v == 0x02      -> "Off"
    (v and 0x80) != 0 -> "Running"
    else           -> "0x%02X · unidentified".format(v)
}

/**
 * DIAG's VEHICLE panel: engine state, e-brake and the ignition (power mode) state. ENGINE and IGNITION each have their own
 * full-width row, so every engine state ("0xNN · unidentified" included, #328) and every power-mode name (#327) is one line
 * at 360 dp (font 1.0 and 1.3), and the panel keeps its height as the car's state changes.
 */
@Composable internal fun DiagVehiclePanel(vs: VehicleState) {
    ReadoutGrid(
        rows = listOf(
            listOf(Readout("ENGINE", engineStatusLabel(vs.engineState360))),
            listOf(Readout("E-BRAKE", if (vs.eBrake) "ON" else "OFF", color = if (vs.eBrake) Warn else Color.Unspecified)),
            listOf(Readout("IGNITION", ignitionStatusLabel(vs.ignitionStatus))),
        ),
        level = if (vs.eBrake) Level.WARN else Level.NORMAL,
        captions = mapOf(0 to "VEHICLE")
    )
}

/**
 * 0x0C8 byte 2 bits 3–6, the power mode (#327). The names are one list that three sources agree on: the community DBC's
 * value table for this frame, Ford's BCM power-mode list and FORScan's DID 0xDD06 list. On the car every start reads
 * 6 → 9 → 7 and every stop 7 → 3 → 2; 0, 4, 5 and 8 were never seen. A code the list does not name shows its number.
 */
internal fun ignitionStatusLabel(v: Int): String = when (v) {
    -1  -> "—"
    0   -> "Key Out"
    1   -> "Key Recently Out"
    2   -> "Key Approved"
    3   -> "Post Accessory"
    4   -> "Accessory"
    5   -> "Post Ignition"
    6   -> "Ignition On"
    7   -> "Running"
    9   -> "Crank"
    else -> "$v"
}

/**
 * The CAR card's headline. "No fault codes" only when every module gave a valid reply: a module whose codes are unknown is
 * named, and a scan no module answered says nothing about codes (#215).
 */
internal fun carHeadline(record: DtcScanRecord?, scanning: Boolean, elapsedS: Int, connected: Boolean): CarHeadline {
    if (scanning) return CarHeadline("Scanning for fault codes", "${elapsedS}s", Level.NORMAL)
    // A scan this screen did not start (the scan on connect) is running: say so, with no time of our own
    if (record?.status == DtcScanStatus.RUNNING) return CarHeadline("Scanning for fault codes", "", Level.NORMAL)
    if (record == null) return CarHeadline("Fault codes not checked",
        if (connected) "Scan from Export logs, or open details" else "Connect to the car to scan", Level.NORMAL)
    val total = record.modules.size
    val unknown = ExportLogContents.unknownModules(record)
    val coverage = if (unknown.isEmpty()) "$total of $total modules scanned" else "Not scanned: ${unknown.joinToString(", ")}"
    val n = record.codes.size
    // A scan that was cut short says so: its missing modules were not asked, which is not "no module answered"
    val cutShort = ExportLogContents.cutShort(record.status)
    return when {
        n > 0 -> CarHeadline(if (n == 1) "1 fault code" else "$n fault codes", coverage, Level.CRIT)
        cutShort != null -> CarHeadline("Fault-code scan not finished", "$cutShort · ${record.modulesAnswered} of $total modules scanned", Level.WARN)
        unknown.size == total -> CarHeadline("Fault codes unknown", "No module answered the scan", Level.WARN)
        unknown.isNotEmpty() -> CarHeadline("No fault codes found", coverage, Level.WARN)
        else -> CarHeadline("No fault codes", coverage, Level.NORMAL)
    }
}

/** Why a module's codes are unknown after a scan (#215). */
private fun notScannedReason(s: ModuleScanStatus): String = when (s) {
    ModuleScanStatus.TIMEOUT     -> "no reply"
    ModuleScanStatus.PENDING     -> "busy (response pending), no final reply"
    ModuleScanStatus.REJECTED    -> "refused the request"
    ModuleScanStatus.MALFORMED   -> "unreadable reply"
    ModuleScanStatus.ERROR       -> "request not sent"
    ModuleScanStatus.NO_RESPONSE -> "no reply"
    ModuleScanStatus.OK          -> "scanned"
}

// ── DTC result row composable ─────────────────────────────────────────────

@Composable
private fun DtcRow(
    dtc: DtcResult,
    isNew: Boolean = false,
    onClick: (() -> Unit)? = null
) {
    val statusColor = when (dtc.status) {
        DtcStatus.ACTIVE    -> Orange
        DtcStatus.PENDING   -> Warn
        DtcStatus.PERMANENT -> Orange
        DtcStatus.UNKNOWN   -> Dim
    }
    val severity = com.openrs.dash.data.DtcSeverity.fromCode(dtc.code)
    Row(
        Modifier.fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable { onClick() } else Modifier)
            .padding(vertical = 3.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Column(Modifier.width(72.dp)) {
            // Full fault identity: base code + failure type ("P0123-1C") when known
            MonoLabel(dtc.displayCode, 10.sp, statusColor)
            // Severity dot
            val sevColor = when (severity) {
                com.openrs.dash.data.DtcSeverity.HIGH -> Orange
                com.openrs.dash.data.DtcSeverity.MEDIUM -> Warn
                com.openrs.dash.data.DtcSeverity.LOW -> Dim
            }
            MonoLabel(severity.label, 7.sp, sevColor.copy(0.6f))
        }
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (dtc.description.isNotEmpty()) {
                    MonoText(dtc.description, 9.sp, Mid, modifier = Modifier.weight(1f, fill = false))
                }
                if (isNew) {
                    Box(Modifier.background(Ok.copy(0.15f), RoundedCornerShape(3.dp))
                        .padding(horizontal = 4.dp, vertical = 1.dp)) {
                        MonoLabel("NEW", 7.sp, Ok)
                    }
                }
                if (dtc.freezeFrame != null) {
                    Box(Modifier.background(LocalThemeAccent.current.copy(0.12f), RoundedCornerShape(3.dp))
                        .padding(horizontal = 4.dp, vertical = 1.dp)) {
                        MonoLabel("FF", 7.sp, LocalThemeAccent.current)
                    }
                }
            }
            MonoLabel(dtcStatusLine(dtc), 8.sp, statusColor.copy(0.7f))
        }
    }
}

// ── Crash History Section ──────────────────────────────────────────────────

@Composable
private fun CrashHistorySection(onCleared: () -> Unit = {}) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val dateFmt = remember { java.text.SimpleDateFormat("MMM dd, HH:mm:ss", java.util.Locale.getDefault()) }

    var crashFiles by remember { mutableStateOf(DiagnosticExporter.crashFiles(ctx)) }

    if (crashFiles.isEmpty()) {
        Box(
            Modifier.fillMaxWidth()
                .background(Surf2, RoundedCornerShape(10.dp))
                .border(CardBorder, Brd, RoundedCornerShape(10.dp))
                .padding(14.dp),
            contentAlignment = Alignment.Center
        ) {
            MonoLabel("No crash reports", 10.sp, Dim)
        }
    } else {
        Column(
            Modifier.fillMaxWidth()
                .background(Surf2, RoundedCornerShape(10.dp))
                .border(CardBorder, Brd, RoundedCornerShape(10.dp))
                .padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            MonoLabel("${crashFiles.size} crash report(s)", 10.sp, Orange, letterSpacing = 0.1.sp)
            Spacer(Modifier.height(2.dp))
            crashFiles.take(20).forEach { file ->
                val ts = dateFmt.format(java.util.Date(file.lastModified()))
                Row(
                    Modifier.fillMaxWidth()
                        .background(Surf, RoundedCornerShape(6.dp))
                        .border(CardBorder, Brd, RoundedCornerShape(6.dp))
                        .padding(8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    MonoLabel(ts, 9.sp, Frost)
                    MonoLabel(file.name.removePrefix("crash_telemetry_").removeSuffix(".json"), 8.sp, Dim)
                }
            }
            Spacer(Modifier.height(4.dp))
            Box(
                Modifier.fillMaxWidth()
                    .background(Orange.copy(alpha = 0.08f), RoundedCornerShape(8.dp))
                    .border(CardBorder, Orange.copy(0.3f), RoundedCornerShape(8.dp))
                    .clickable {
                        scope.launch(Dispatchers.IO) {
                            DiagnosticExporter.clearCrashHistory(ctx)
                            withContext(Dispatchers.Main) {
                                crashFiles = emptyList()
                                onCleared()
                            }
                        }
                    }
                    .padding(10.dp),
                contentAlignment = Alignment.Center
            ) {
                MonoLabel("CLEAR CRASH HISTORY", 10.sp, Orange, letterSpacing = 0.1.sp)
            }
        }
    }
    Spacer(Modifier.height(4.dp))
    MonoLabel("Crash reports are auto-included in diagnostic ZIP exports.", 9.sp, Dim)
}

/**
 * The DIAG text for the 0x2D8 start-stop latch (#642): SET / CLEAR as read, UNKNOWN before this connection's first
 * 0x2D8 frame. Never on / off: DIAG shows the raw bit (set = start-stop off, CLAUDE.md's 0x2D8 line).
 */
internal fun startStopLatchText(latched: Boolean?): String = when (latched) {
    true -> "SET"
    false -> "CLEAR"
    null -> "UNKNOWN"
}
