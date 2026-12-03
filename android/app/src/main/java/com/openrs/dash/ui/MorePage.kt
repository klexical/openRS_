package com.openrs.dash.ui

import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import com.openrs.dash.OpenRSDashApp
import com.openrs.dash.can.FirmwareStartupRestore
import com.openrs.dash.can.WicanApi
import com.openrs.dash.data.EscStatus
import com.openrs.dash.data.VehicleState
import com.openrs.dash.ui.Tokens.CardBorder
import com.openrs.dash.ui.Tokens.CardGap
import com.openrs.dash.ui.Tokens.SectionGap
import kotlinx.coroutines.launch

// ═══════════════════════════════════════════════════════════════════════════
// GARAGE's car modules + adapter sections (formerly the CONTROL panel, MorePage). Drive mode and ESC are changed only on
// the Mode stage. ThemePicker (Settings) and escChipEnabled (Mode stage) also live here.
// ═══════════════════════════════════════════════════════════════════════════
/**
 * GARAGE's RS FEATURES and ADAPTER cards, drawn by DiagPage under the CAR card. GARAGE has no drive mode or ESC control:
 * the Mode stage, opened from the header control, is the one place that changes either (owner's choice, after #668), so
 * nothing here sends a command to the car. The ADAPTER card opens the Adapter sheet: the device's details and reboot, then
 * [adapterExtras] (this session's counters, the session reset and the crash history, which DiagPage owns).
 */
@Composable fun GarageModulesAndAdapter(
    vs: VehicleState,
    snackbarHostState: SnackbarHostState,
    adapterExtras: @Composable () -> Unit = {},
) {
    val isFw   by OpenRSDashApp.instance.isOpenRsFirmware.collectAsState()
    val fwLabel by OpenRSDashApp.instance.firmwareVersionLabel.collectAsState()
    val devStatus by OpenRSDashApp.instance.deviceStatus.collectAsState()
    val prefs by UserPrefsStore.prefs.collectAsState()
    val scope  = rememberCoroutineScope()
    val accent = LocalThemeAccent.current
    var adapterSheetOpen by remember { mutableStateOf(false) }

    Column(verticalArrangement = Arrangement.spacedBy(CardGap)) {
        // ══════════════════════════════════════════════════════════════════
        // RS features
        // ══════════════════════════════════════════════════════════════════
        Column(
            Modifier.fillMaxWidth()
                .background(Surf2, Tokens.CardShape)
                .border(CardBorder, Brd, Tokens.CardShape)
                .padding(horizontal = 14.dp, vertical = 12.dp)
        ) {
            GarageCardHead("RS FEATURES", opens = false)
            Spacer(Modifier.height(8.dp))
            data class ModuleInfo(val label: String, val state: Boolean?, val timedOut: Boolean, val subtitle: String)
            val modules = listOf(
                ModuleInfo("RDU",  vs.rduEnabled,  false, "Rear Drive Unit"),
                ModuleInfo("PDC",  vs.pdcEnabled,  false, "Pull Drift Comp"),
                ModuleInfo("FENG", vs.fengEnabled, vs.fengTimedOut, "Engine Sound")
            )
            if (!vs.isConnected) {
                Box(Modifier.fillMaxWidth().padding(vertical = 10.dp), contentAlignment = Alignment.Center) {
                    MonoLabel("— CONNECT TO POPULATE —", 11.sp, Mid, letterSpacing = 0.2.sp)
                }
            } else {
                // States read neutral: OFF / PROBING are not problems; ON takes an accent dot.
                // #289: Launch Control shows only the cluster's "LC" (fresh 0x420 bit 2, LaunchControl) or "—". The 0x731 probe
                // DIDs (DE00 armed, DE01 setpoint, DE02 Auto Start-Stop) are undocumented, at the keyless module's address:
                // diagnostics only, and the probe still runs. No Auto Start-Stop row (owner: "Drop the row"; it had no other
                // source). The firmware line on the ADAPTER card names the firmware feature, not this row.
                data class Feature(val name: String, val code: String?, val glyph: String, val state: String, val color: Color)
                val lcShown = com.openrs.dash.data.LaunchControl.shown(vs, com.openrs.dash.ui.wallClockMs(500L))
                val lcState = if (lcShown) Triple("●", "LC", actionInk(accent)) else Triple("", "—", Dim)
                val features = buildList {
                    modules.forEach { (label, state, timedOut, subtitle) ->
                        val (g, txt, col) = when {
                            state == true  -> Triple("●", "ON", Frost)
                            state == false -> Triple("○", "OFF", Mid)
                            timedOut       -> Triple("○", "N/A", Dim)
                            else           -> Triple("…", "PROBING", Dim)
                        }
                        add(Feature(subtitle, label, g, txt, col))
                    }
                    add(Feature("Launch Control", null, lcState.first, lcState.second, lcState.third))
                }
                // Two tiles a row; a tile grows with its text at large fonts and its row-mate keeps the same height
                features.chunked(2).forEachIndexed { r, pair ->
                    if (r > 0) Spacer(Modifier.height(8.dp))
                    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        pair.forEach { f ->
                            Column(
                                Modifier.weight(1f).fillMaxHeight()
                                    .background(Surf3, RoundedCornerShape(10.dp))
                                    .border(CardBorder, Brd, RoundedCornerShape(10.dp))
                                    .padding(horizontal = 12.dp, vertical = 10.dp)
                            ) {
                                UIText(f.name, 13.sp, Mid)
                                Spacer(Modifier.height(4.dp))
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    // The dot carries the accent when on; the word stays readable ink / neutral
                                    if (f.glyph.isNotEmpty()) {
                                        MonoLabel(f.glyph, 12.sp, if (f.color == Frost) accent else f.color, FontWeight.Bold)
                                        Spacer(Modifier.width(6.dp))
                                    }
                                    MonoLabel(f.state, 12.sp, textColor(f.color), FontWeight.Bold, 0.3.sp)
                                }
                            }
                        }
                        if (pair.size == 1) Spacer(Modifier.weight(1f))
                    }
                }
                if (startStopHome == 4 || startStopHome == 5) {
                    val ssOn = ModeStageRules.startStopOn(vs.startStop.latched)
                    val ev = ssEvidence
                    val big = androidx.compose.ui.platform.LocalDensity.current.fontScale > 1.3f
                    val sel = when (ssOn) { true -> "ON"; false -> "OFF"; else -> "" }
                    @Composable fun SwitchLine() = Row(verticalAlignment = Alignment.CenterVertically) {
                        val (g, txt, col) = when (ssOn) {
                            true -> Triple("●", "SWITCH ON", Frost); false -> Triple("○", "SWITCH OFF", Mid); else -> Triple("…", "WAITING FOR CAR", Dim)
                        }
                        MonoLabel(g, 12.sp, if (col == Frost) accent else col, FontWeight.Bold)
                        Spacer(Modifier.width(6.dp))
                        MonoLabel(txt, 12.sp, textColor(col), FontWeight.Bold, 0.3.sp)
                    }
                    @Composable fun Evidence() = Row(verticalAlignment = Alignment.Top) {
                        when {
                            ev != null && ev.first > 0 -> {
                                MonoLabel("✓", 12.sp, Ok, FontWeight.Bold); Spacer(Modifier.width(6.dp))
                                UIText("Engine auto-stop seen on this car", 12.sp, Frost)
                            }
                            ev != null && ev.second > 0 ->
                                UIText("No engine auto-stop in ${ev.second} stops with the switch on. A tune can remove start-stop and leave the switch working.", 12.sp, Mid)
                            else -> UIText("Engine auto-stop not seen yet on this car", 12.sp, Dim)
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    if (startStopHome == 4) {
                        Column(
                            Modifier.fillMaxWidth()
                                .background(Surf3, RoundedCornerShape(10.dp))
                                .border(CardBorder, Brd, RoundedCornerShape(10.dp))
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                        ) {
                            if (big) {
                                UIText("Auto Start-Stop", 13.sp, Mid); Spacer(Modifier.height(4.dp)); SwitchLine()
                                Spacer(Modifier.height(8.dp)); SegmentedPicker(listOf("ON", "OFF"), sel, {}, fill = true)
                            } else Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) { UIText("Auto Start-Stop", 13.sp, Mid); Spacer(Modifier.height(4.dp)); SwitchLine() }
                                Spacer(Modifier.width(10.dp))
                                SegmentedPicker(listOf("ON", "OFF"), sel, {})
                            }
                            Spacer(Modifier.height(9.dp))
                            Box(Modifier.fillMaxWidth().height(1.dp).background(Brd))
                            Spacer(Modifier.height(8.dp))
                            Evidence()
                            Spacer(Modifier.height(4.dp))
                            UIText("The adapter sets your choice at the start of every drive", 11.sp, Dim)
                        }
                    } else {
                        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Column(
                                Modifier.weight(1f).fillMaxHeight()
                                    .background(Surf3, RoundedCornerShape(10.dp))
                                    .border(CardBorder, Brd, RoundedCornerShape(10.dp))
                                    .padding(horizontal = 12.dp, vertical = 10.dp)
                            ) {
                                Row { UIText("Auto Start-Stop", 13.sp, Mid, modifier = Modifier.weight(1f)); UIText("›", 13.sp, Dim) }
                                Spacer(Modifier.height(4.dp))
                                SwitchLine()
                            }
                            Spacer(Modifier.weight(1f))
                        }
                        if (ssSheetOpen) GarageSheet("Auto start-stop", "The switch, and whether start-stop has been seen working on this car.", onDismiss = {}) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) { UIText("Switch", 14.sp, Frost, FontWeight.SemiBold); Spacer(Modifier.height(2.dp)); SwitchLine() }
                                SegmentedPicker(listOf("ON", "OFF"), sel, {})
                            }
                            Spacer(Modifier.height(6.dp))
                            UIText("The adapter sets your choice at the start of every drive", 11.sp, Dim)
                            Spacer(Modifier.height(12.dp))
                            Column(
                                Modifier.fillMaxWidth().background(Surf2, RoundedCornerShape(8.dp)).border(CardBorder, Brd, RoundedCornerShape(8.dp))
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                UIText("Seen on this car", 14.sp, Frost, FontWeight.SemiBold)
                                @Composable fun InfoRow(label: String, value: String) = Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    MonoLabel(label, 10.sp, Dim); MonoLabel(value, 10.sp, Frost)
                                }
                                InfoRow("Stops with the switch on", "${ev?.second ?: 0}")
                                InfoRow("Engine auto-stops", "${ev?.first ?: 0}")
                                Spacer(Modifier.height(2.dp))
                                Evidence()
                            }
                        }
                    }
                }
                if (startStopHome == 1) {
                    val ssOn = ModeStageRules.startStopOn(vs.startStop.latched)
                    Spacer(Modifier.height(8.dp))
                    Row(
                        Modifier.fillMaxWidth()
                            .background(Surf3, RoundedCornerShape(10.dp))
                            .border(CardBorder, Brd, RoundedCornerShape(10.dp))
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            UIText("Auto Start-Stop", 13.sp, Mid)
                            Spacer(Modifier.height(4.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                val (g, txt, col) = when (ssOn) {
                                    true -> Triple("●", "ON", Frost); false -> Triple("○", "OFF", Mid); else -> Triple("…", "WAITING", Dim)
                                }
                                MonoLabel(g, 12.sp, if (col == Frost) accent else col, FontWeight.Bold)
                                Spacer(Modifier.width(6.dp))
                                MonoLabel(txt, 12.sp, textColor(col), FontWeight.Bold, 0.3.sp)
                            }
                            Spacer(Modifier.height(4.dp))
                            UIText("Your choice is kept for every drive", 11.sp, Dim)
                        }
                        Spacer(Modifier.width(10.dp))
                        SegmentedPicker(listOf("ON", "OFF"), when (ssOn) { true -> "ON"; false -> "OFF"; else -> "" }, {})
                    }
                }
            }
        }

        // ══════════════════════════════════════════════════════════════════
        // Adapter
        // ══════════════════════════════════════════════════════════════════
        Column(
            Modifier.fillMaxWidth()
                .background(Surf2, Tokens.CardShape)
                .border(CardBorder, Brd, Tokens.CardShape)
                .clip(Tokens.CardShape)
                .clickable(role = Role.Button, onClickLabel = "Open adapter details") { adapterSheetOpen = true }
                .padding(horizontal = 14.dp, vertical = 12.dp)
        ) {
            GarageCardHead("ADAPTER", opens = true)
            Spacer(Modifier.height(8.dp))
            // Information, not success / alarm: only the check mark keeps Ok.
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (isFw || startStopHome == 2) {
                    MonoLabel("✓", 13.sp, Ok, FontWeight.Bold)
                    Spacer(Modifier.width(8.dp))
                    MonoLabel("${if (startStopHome == 2) "USB v1.63" else fwLabel} detected", 11.sp, Frost, letterSpacing = 0.2.sp)
                } else {
                    MonoLabel("Flash openrs-fw to unlock CAN write, LC, Auto Start-Stop & more.",
                        11.sp, Mid, letterSpacing = 0.2.sp)
                }
            }
            // #628: firmware older than USB v1.62 / PRO v1.3 restores the last drive mode and ESC at start-up
            if (isFw && !com.openrs.dash.demo.DemoMode.isActive && FirmwareStartupRestore.mayRestoreModes(fwLabel)) {
                Spacer(Modifier.height(6.dp))
                MonoLabel(FirmwareStartupRestore.WARNING, 11.sp, Warn, letterSpacing = 0.2.sp)
            }
            Spacer(Modifier.height(4.dp))
            val via = if (prefs.connectionMethod == "BLUETOOTH") "Bluetooth" else "Wi-Fi"
            val port = devStatus?.takeIf { it.obdPortVoltage > 0 }?.let { " · OBD port %.1f V".format(it.obdPortVoltage) } ?: ""
            UIText("Set to $via$port", 12.sp, Dim)
            if (startStopHome == 2) {
                val ssOn = ModeStageRules.startStopOn(if (vs.isConnected) vs.startStop.latched else null)
                Spacer(Modifier.height(10.dp))
                Box(Modifier.fillMaxWidth().height(1.dp).background(Brd))
                Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        UIText("Auto start-stop", 14.sp, Frost, FontWeight.SemiBold)
                        Spacer(Modifier.height(2.dp))
                        UIText(when (ssOn) { true -> "Car reports on"; false -> "Car reports off"; else -> "Waiting for the car" } +
                            " · the adapter sets your choice at every drive start", 11.sp, Dim)
                    }
                    Spacer(Modifier.width(10.dp))
                    SegmentedPicker(listOf("ON", "OFF"), when (ssOn) { true -> "ON"; false -> "OFF"; else -> "" }, {})
                }
            }
        }
    }

    if (adapterSheetOpen) {
        GarageSheet("Adapter", "The device, this session and the app's crash history. Connection settings are in Settings.",
            onDismiss = { adapterSheetOpen = false }) {
            // Device info from WiCAN /check_status (WiFi only)
            devStatus?.let { ds ->
                Column(
                    Modifier.fillMaxWidth()
                        .background(Surf2, RoundedCornerShape(8.dp))
                        .border(CardBorder, Brd, RoundedCornerShape(8.dp))
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    UIText("Adapter", 14.sp, Frost, FontWeight.SemiBold)
                    @Composable fun InfoRow(label: String, value: String) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            MonoLabel(label, 10.sp, Dim)
                            MonoLabel(value, 10.sp, Frost)
                        }
                    }
                    if (ds.hardwareVersion.isNotBlank()) InfoRow("Hardware", ds.hardwareVersion)
                    if (ds.firmwareVersion.isNotBlank()) InfoRow("Firmware", "v${ds.firmwareVersion}")
                    if (ds.deviceId.isNotBlank()) InfoRow("Device ID", ds.deviceId)
                    if (ds.canDatarate.isNotBlank()) InfoRow("CAN Bus", "${ds.canDatarate} ${ds.canMode}")
                    if (ds.obdPortVoltage > 0) InfoRow("OBD Port", "%.1fV".format(ds.obdPortVoltage))
                    if (ds.bleStatus.isNotBlank()) InfoRow("Bluetooth", ds.bleStatus)

                    // Reboot adapter button
                    Spacer(Modifier.height(4.dp))
                    var showRebootConfirm by remember { mutableStateOf(false) }
                    val ctx = LocalContext.current
                    val adapterHost = AppSettings.getHost(ctx)

                    Box(
                        Modifier.fillMaxWidth()
                            .background(Orange.copy(alpha = 0.08f), RoundedCornerShape(6.dp))
                            .border(CardBorder, Orange.copy(0.2f), RoundedCornerShape(6.dp))
                            .clickable { showRebootConfirm = true }
                            .heightIn(min = 48.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        MonoLabel("REBOOT ADAPTER", 11.sp, Orange, fontWeight = FontWeight.Bold, letterSpacing = 0.3.sp)
                    }

                    if (showRebootConfirm) {
                        androidx.compose.material3.AlertDialog(
                            onDismissRequest = { showRebootConfirm = false },
                            title = { UIText("Reboot Adapter?", 14.sp, Frost, FontWeight.Bold) },
                            text = {
                                MonoLabel(
                                    "This will reboot the WiCAN adapter. " +
                                        "The connection will drop and auto-reconnect after the device restarts (~5 s).",
                                    10.sp, Mid
                                )
                            },
                            confirmButton = {
                                MonoLabel("REBOOT", 11.sp, Orange, FontWeight.Bold,
                                    modifier = Modifier.clickable {
                                        showRebootConfirm = false
                                        scope.launch {
                                            rebootAndSay(
                                                reboot = { WicanApi.reboot(ctx, adapterHost) },
                                                closeSheet = { adapterSheetOpen = false },
                                                say = { snackbarHostState.showSnackbar(it) },
                                            )
                                        }
                                    }.padding(12.dp))
                            },
                            dismissButton = {
                                MonoLabel("CANCEL", 11.sp, Dim, FontWeight.Bold,
                                    modifier = Modifier.clickable {
                                        showRebootConfirm = false
                                    }.padding(12.dp))
                            },
                            containerColor = Surf2,
                            shape = RoundedCornerShape(12.dp),
                        )
                    }
                }
                Spacer(Modifier.height(SectionGap))
            }
            adapterExtras()
        }
    }
}

/**
 * Paint-colour theme picker. Decoupled from UserPrefsStore so SettingsSheet
 * can stage the selection in local state and only commit on SAVE — matches
 * the "hit SAVE to apply" RESET contract.
 */
@Composable fun ThemePicker(activeId: String, onSelect: (String) -> Unit) {
    val themes = RsPaints.map { it.id to it.name }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            themes.take(3).forEach { (id, name) ->
                ThemeChip(id, name, rsPaintAccent(id), activeId == id, onSelect, Modifier.weight(1f))
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            themes.drop(3).forEach { (id, name) ->
                ThemeChip(id, name, rsPaintAccent(id), activeId == id, onSelect, Modifier.weight(1f))
            }
        }
    }
}

@Composable private fun ThemeChip(
    id: String, name: String, color: androidx.compose.ui.graphics.Color,
    isActive: Boolean, onSelect: (String) -> Unit, modifier: Modifier
) {
    // Dot shows the real paint; selection border/label use the mode-legible tone so
    // Frozen White (DAY) / Shadow Black (NIGHT) don't vanish when selected.
    val ink = legibleAccent(color, isDayModeNow())
    Column(
        modifier
            .background(if (isActive) ink.copy(alpha = 0.12f) else Surf2, RoundedCornerShape(10.dp))
            .border(1.dp, if (isActive) ink else Brd, RoundedCornerShape(10.dp))
            .clip(RoundedCornerShape(10.dp))
            .clickable { onSelect(id) }
            .heightIn(min = 56.dp)
            .padding(vertical = 10.dp, horizontal = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            Modifier.size(14.dp).clip(CircleShape)
                .background(color)
                .border(if (isActive) 2.dp else 0.dp, Frost.copy(0.6f), CircleShape)
        )
        Spacer(Modifier.height(5.dp))
        MonoLabel(name, 10.sp, if (isActive) actionInk(ink) else Mid, letterSpacing = 0.1.sp,
            modifier = Modifier.fillMaxWidth(), fontWeight = if (isActive) FontWeight.Bold else FontWeight.Normal)
    }
}

/**
 * An ESC chip can be tapped only to change a state the car reported: never while the current state is unknown (no 0x1C0
 * frame yet, or raw 3 — owner decision, REQ-rc8-esc-owner-wording), never for the active state, and only with a command path.
 */
internal fun escChipEnabled(current: EscStatus, chip: EscStatus, canControl: Boolean, hasCommandPath: Boolean): Boolean =
    canControl && hasCommandPath && current.isKnown && chip.isKnown && current != chip

/** The message bar's words once the adapter has been told to reboot. */
internal const val ADAPTER_REBOOTING = "Adapter rebooting…"

/**
 * REBOOT ADAPTER lives in the Adapter sheet, a window of its own drawn over the activity, and the message bar belongs
 * to the activity (ui-compose.md, "Snackbars go above the bottom nav", #268): the sheet closes before the message is
 * shown, or the only confirmation of the reboot would sit under it.
 */
internal suspend fun rebootAndSay(reboot: suspend () -> Unit, closeSheet: () -> Unit, say: suspend (String) -> Unit) {
    reboot()
    closeSheet()
    say(ADAPTER_REBOOTING)
}
