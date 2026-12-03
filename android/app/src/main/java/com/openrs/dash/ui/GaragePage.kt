package com.openrs.dash.ui

import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import com.openrs.dash.data.DtcProgressCallback
import com.openrs.dash.data.DtcResult
import com.openrs.dash.data.DtcScanResult
import com.openrs.dash.data.VehicleState

// ═══════════════════════════════════════════════════════════════════════════
// GARAGE PAGE — one page, health first (owner's choice of layout B, after #668)
// ═══════════════════════════════════════════════════════════════════════════
//
// Car health and the snapshot, the DTC scanner, the car modules and the adapter, then the tools (diagnostics detail,
// developer). No drive mode or ESC control: the Mode stage, opened from the header control, is the one place for both.
// Start-stop's switch is a tile in RS FEATURES (StartStopTile), the one command this page sends to the car.
// The page is DiagPage with GARAGE's modules and adapter sections in its slot.

@Composable
fun GaragePage(
    debugLines: List<String>,
    vs: VehicleState,
    p: UserPrefs,
    snackbarHostState: SnackbarHostState,
    onScanDtcs: (suspend (DtcProgressCallback?) -> DtcScanResult)? = null,
    onClearDtcs: (suspend () -> Map<String, Boolean>)? = null,
    onRetryScanModule: (suspend (String) -> com.openrs.dash.data.DtcModuleRetry)? = null,
    onFetchFreezeFrames: (suspend (List<DtcResult>) -> List<DtcResult>)? = null,
    onSendRawQuery: (suspend (Int, String, Long) -> com.openrs.dash.can.RawReply?)? = null,
    requestCaptureOn: Boolean = false,
    onRequestCapture: ((Boolean) -> Boolean)? = null,
    onResetSession: () -> Unit = {},
    onResearchStart: ((com.openrs.dash.diagnostics.ResearchDepth, String?) -> com.openrs.dash.diagnostics.ResearchRun.Refusal?)? = null,
    /** The connection's command sender, for the start-stop tile; null = no command path. */
    firmwareApi: com.openrs.dash.can.FirmwareCommandSender? = null,
) {
    DiagPage(
        lines = debugLines,
        vs = vs,
        onScanDtcs = onScanDtcs,
        onClearDtcs = onClearDtcs,
        onRetryScanModule = onRetryScanModule,
        onFetchFreezeFrames = onFetchFreezeFrames,
        onSendRawQuery = onSendRawQuery,
        requestCaptureOn = requestCaptureOn,
        onRequestCapture = onRequestCapture,
        onResetSession = onResetSession,
        onResearchStart = onResearchStart,
        snackbarHostState = snackbarHostState,
        afterDtcScanner = { extras -> GarageModulesAndAdapter(vs = vs, snackbarHostState = snackbarHostState, adapterExtras = extras, firmwareApi = firmwareApi) },
    )
}
