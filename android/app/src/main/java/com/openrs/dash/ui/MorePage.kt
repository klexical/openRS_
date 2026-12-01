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
 * GARAGE's CAR MODULES and ADAPTER sections, drawn by DiagPage below the DTC scanner. GARAGE has no drive mode or ESC control:
 * the Mode stage, opened from the header control, is the one place that changes either (owner's choice, after #668), so
 * nothing here sends a command to the car.
 */
@Composable fun GarageModulesAndAdapter(
    vs: VehicleState,
    snackbarHostState: SnackbarHostState,
) {
    val isFw   by OpenRSDashApp.instance.isOpenRsFirmware.collectAsState()
    val fwLabel by OpenRSDashApp.instance.firmwareVersionLabel.collectAsState()
    val devStatus by OpenRSDashApp.instance.deviceStatus.collectAsState()
    val scope  = rememberCoroutineScope()
    val accent = LocalThemeAccent.current

    Column(verticalArrangement = Arrangement.spacedBy(SectionGap)) {
        // ══════════════════════════════════════════════════════════════════
        // Car modules
        // ══════════════════════════════════════════════════════════════════
        SectionLabel("CAR MODULES")

        data class ModuleInfo(val label: String, val state: Boolean?, val timedOut: Boolean, val subtitle: String)
        val modules = listOf(
            ModuleInfo("RDU",  vs.rduEnabled,  false, "Rear Drive Unit"),
            ModuleInfo("PDC",  vs.pdcEnabled,  false, "Pull Drift Comp"),
            ModuleInfo("FENG", vs.fengEnabled, vs.fengTimedOut, "Engine Sound")
        )
        val allModulesEmpty = modules.all { it.state == null && !it.timedOut }

        if (!vs.isConnected) {
            Box(
                Modifier.fillMaxWidth()
                    .background(Surf2, RoundedCornerShape(8.dp))
                    .border(CardBorder, Brd, RoundedCornerShape(8.dp))
                    .padding(vertical = 10.dp),
                contentAlignment = Alignment.Center
            ) {
                MonoLabel("— CONNECT TO POPULATE —", 11.sp, Mid, letterSpacing = 0.2.sp)
            }
            return@Column
        }

        Column(verticalArrangement = Arrangement.spacedBy(CardGap)) {
            // Design pass: one FEATURES panel (was five cards). States read neutral — OFF / PROBING were amber, which
            // signals a problem; ON takes an accent dot.
            // #289: Launch Control shows only the cluster's "LC" (fresh 0x420 bit 2, LaunchControl) or "—". The 0x731 probe
            // DIDs (DE00 armed, DE01 setpoint, DE02 Auto Start-Stop) are undocumented, at the keyless module's address:
            // diagnostics only, and the probe still runs. No Auto Start-Stop row (owner: "Drop the row"; it had no other
            // source). The firmware banner under ADAPTER names the firmware feature, not this row.
            data class Feature(val name: String, val code: String?, val glyph: String, val state: String, val color: Color)
            val lcShown = com.openrs.dash.data.LaunchControl.shown(vs, com.openrs.dash.ui.wallClockMs(500L))
            val lcState = if (lcShown) Triple("●", "LC", actionInk(accent))
                          else Triple("", "—", Dim)
            val features = buildList {
                add(Feature("Launch Control", null, lcState.first, lcState.second, lcState.third))
                if (!allModulesEmpty) modules.forEach { (label, state, timedOut, subtitle) ->
                    val (g, txt, col) = when {
                        state == true  -> Triple("●", "ON", Frost)
                        state == false -> Triple("○", "OFF", Mid)
                        timedOut       -> Triple("○", "N/A", Dim)
                        else           -> Triple("…", "PROBING", Dim)
                    }
                    add(Feature(subtitle, label, g, txt, col))
                }
            }
            Column(Modifier.fillMaxWidth().instrumentSurface().padding(horizontal = 14.dp, vertical = 4.dp)) {
                features.forEachIndexed { i, f ->
                    if (i > 0) Box(Modifier.fillMaxWidth().height(1.dp).background(Brd.copy(alpha = borderAlpha(0.35f))))
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            UIText(f.name, 14.sp, Frost, FontWeight.SemiBold)
                            f.code?.let { InstrumentMeta(it) }
                        }
                        // The dot carries the accent when on; the word stays readable ink / neutral
                        MonoLabel(f.glyph, 12.sp, if (f.color == Frost) accent else f.color, FontWeight.Bold)
                        Spacer(Modifier.width(6.dp))
                        MonoLabel(f.state, 11.sp, textColor(f.color), FontWeight.Bold, 0.3.sp)
                    }
                }
                if (allModulesEmpty) {
                    Box(Modifier.fillMaxWidth().height(1.dp).background(Brd.copy(alpha = borderAlpha(0.35f))))
                    Box(Modifier.fillMaxWidth().padding(vertical = 12.dp), contentAlignment = Alignment.Center) {
                        InstrumentMeta("···  probing modules  ···")
                    }
                }
            }
            InstrumentMeta("Polled via extended diagnostic session (60 s cycle).")
        }

        // ══════════════════════════════════════════════════════════════════
        // Adapter
        // ══════════════════════════════════════════════════════════════════
        SectionLabel("ADAPTER")

        Column(verticalArrangement = Arrangement.spacedBy(CardGap)) {
            // Firmware banner
            // Information, not success / alarm: neutral surface; only the check mark keeps Ok.
            Row(
                Modifier.fillMaxWidth()
                    .instrumentSurface()
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (isFw) {
                    MonoLabel("✓", 13.sp, Ok, FontWeight.Bold)
                    Spacer(Modifier.width(8.dp))
                    MonoLabel("$fwLabel detected", 11.sp, Frost, letterSpacing = 0.2.sp)
                } else {
                    MonoLabel("Flash openrs-fw to unlock CAN write, LC, Auto Start-Stop & more.",
                        11.sp, Mid, letterSpacing = 0.2.sp)
                }
            }
            // #628: firmware older than USB v1.62 / PRO v1.3 restores the last drive mode and ESC at start-up
            if (isFw && !com.openrs.dash.demo.DemoMode.isActive && FirmwareStartupRestore.mayRestoreModes(fwLabel)) {
                MonoLabel(FirmwareStartupRestore.WARNING, 11.sp, Warn, letterSpacing = 0.2.sp,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp))
            }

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
                                            WicanApi.reboot(ctx, adapterHost)
                                            snackbarHostState.showSnackbar("Adapter rebooting…")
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
            }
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
