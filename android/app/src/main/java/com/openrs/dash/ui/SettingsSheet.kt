package com.openrs.dash.ui

import com.openrs.dash.ui.units.tempDeltaText
import com.openrs.dash.ui.units.UnitIds
import com.openrs.dash.ui.units.Region
import com.openrs.dash.ui.units.UnitSet
import com.openrs.dash.ui.units.UnitSearch
import com.openrs.dash.ui.units.UnitText
import com.openrs.dash.ui.units.tyreUnitText
import com.openrs.dash.ui.units.withUnits
import androidx.core.net.toUri
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.res.imageResource
import com.openrs.dash.R
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import android.content.Intent
import android.provider.Settings
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.ui.graphics.Brush
import com.openrs.dash.can.WicanDiscovery
import com.openrs.dash.service.HudOverlayService
import com.openrs.dash.update.UpdateManager
import com.openrs.dash.update.UpdateState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.openrs.dash.ui.Tokens.CardBorder
import com.openrs.dash.ui.anim.pageEntrance
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

// ═══════════════════════════════════════════════════════════════════════════
// SETTINGS — v2.2.7 overhaul
//
// Categorized navigation (root grid → sub-page) with live search across all
// settings. Replaces the flat 14-section scroll. The cog in AppHeader and
// GARAGE's SETTINGS entry both open this same dialog.
// ═══════════════════════════════════════════════════════════════════════════

private enum class SettingsCategory(val label: String, val blurb: String) {
    DISPLAY("DISPLAY", "Theme · shift light"),
    DASHBOARDS("DASHBOARDS", "Custom dashboard · floating HUD"),   // second in the list (#789)
    UNITS("UNITS", "Speed · temp · pressure"),
    THERMAL("THERMAL", "Profiles · warm-up · limits"),
    CONNECTION("CONNECTION", "Adapter · WiFi · Bluetooth"),
    DRIVES("DRIVES", "Auto-record · storage"),
    DIAGNOSTICS("DIAGNOSTICS", "Exports · logging"),
    ABOUT("ABOUT", "Version · credits"),
    DEVELOPER("DEVELOPER", "Demo mode · simulated data"),   // debug builds only
}

private class NavSection(
    val category: SettingsCategory,
    val title: String,
    val keywords: List<String>,
    val body: @Composable () -> Unit,
)

/** Case-insensitive substring; falls back to subsequence fuzzy match. */
private fun fuzzyMatch(query: String, text: String): Boolean {
    val q = query.lowercase().trim()
    if (q.isEmpty()) return true
    val t = text.lowercase()
    if (t.contains(q)) return true
    var idx = 0
    for (c in t) {
        if (idx < q.length && c == q[idx]) idx++
        if (idx == q.length) return true
    }
    return false
}

/**
 * Rank a single text field against a query:
 *   0 = exact match, 1 = prefix, 2 = substring, 3 = subsequence, 4 = no match.
 * Lower is better. Used to order search results so substring beats subsequence.
 */
private fun matchRank(query: String, text: String): Int {
    val q = query.lowercase().trim()
    if (q.isEmpty()) return 0
    val t = text.lowercase()
    if (t == q) return 0
    if (t.startsWith(q)) return 1
    if (t.contains(q)) return 2
    var idx = 0
    for (c in t) {
        if (idx < q.length && c == q[idx]) idx++
        if (idx == q.length) return 3
    }
    return 4
}

@Composable
fun SettingsDialog(
    onDismiss: () -> Unit,
    onCustomDash: () -> Unit = {},
    onStartDemo: (com.openrs.dash.demo.DemoScenario) -> Unit = {},
    onExitDemo: () -> Unit = {},
    /** Open on CONNECTION — from the dashboard's "select a Bluetooth device" prompt (#234). */
    openConnection: Boolean = false,
    /** The ABOUT strip's version; a parameter so the screenshot test draws a fixed one (#594). */
    versionLabel: String = com.openrs.dash.update.BuildInfo.settingsLabel,
) {
    val ctx = LocalContext.current
    val accent = LocalThemeAccent.current
    val current by UserPrefsStore.prefs.collectAsState()

    // Local mutable state — only committed on SAVE
    var host            by remember { mutableStateOf(AppSettings.getHost(ctx)) }
    var port            by remember { mutableStateOf(AppSettings.getPort(ctx).toString()) }
    var speedUnit       by remember { mutableStateOf(current.speedUnit) }
    var tempUnit        by remember { mutableStateOf(current.tempUnit) }
    var boostUnit       by remember { mutableStateOf(current.boostUnit) }
    var tireUnit        by remember { mutableStateOf(current.tireUnit) }
    // The seven units added with Region (#464)
    var engineUnit      by remember { mutableStateOf(current.engineUnit) }
    var airUnit         by remember { mutableStateOf(current.airUnit) }
    var altitudeUnit    by remember { mutableStateOf(current.altitudeUnit) }
    var fuelUnit        by remember { mutableStateOf(current.fuelUnit) }
    var economyUnit     by remember { mutableStateOf(current.economyUnit) }
    var torqueUnit      by remember { mutableStateOf(current.torqueUnit) }
    var mixtureUnit     by remember { mutableStateOf(current.mixtureUnit) }
    // TPMS thresholds: edited in the staged tyre unit, stored as exact PSI (#219)
    var tireLow         by remember { mutableStateOf(TyreThreshold.of(current.tireLowPsi, current.tireUnit)) }
    var tireWarn        by remember { mutableStateOf(TyreThreshold.of(current.tireWarnPsi, current.tireUnit)) }
    var tireHigh        by remember { mutableStateOf(TyreThreshold.of(current.tireHighPsi, current.tireUnit)) }
    // Region is not stored: it is whatever preset the eleven staged units equal, else Custom (#464)
    val stagedUnits = UnitSet(speedUnit, tempUnit, boostUnit, tireUnit, engineUnit, airUnit, altitudeUnit, fuelUnit,
        economyUnit, torqueUnit, mixtureUnit)
    fun stageUnits(u: UnitSet) {
        if (u.tyre != tireUnit) {
            // Same physical thresholds, shown in the new unit — nothing re-rounded into the saved PSI (#219)
            tireLow = tireLow.convert(tireUnit, u.tyre)
            tireWarn = tireWarn.convert(tireUnit, u.tyre)
            tireHigh = tireHigh.convert(tireUnit, u.tyre)
        }
        speedUnit = u.speed; tempUnit = u.temp; boostUnit = u.boost; tireUnit = u.tyre
        engineUnit = u.engine; airUnit = u.air; altitudeUnit = u.altitude; fuelUnit = u.fuel
        economyUnit = u.economy; torqueUnit = u.torque; mixtureUnit = u.mixture
    }
    var screenOn        by remember { mutableStateOf(current.screenOn) }
    var autoReconnect   by remember { mutableStateOf(current.autoReconnect) }
    var reconnectSec    by remember { mutableStateOf(current.reconnectIntervalSec.toString()) }
    var maxDiagZips     by remember { mutableStateOf(current.maxDiagZips.toString()) }
    var logKeepDays     by remember { mutableStateOf(current.logKeepDays) }
    var logLimitMb      by remember { mutableStateOf(current.logStorageLimitMb) }
    // #767: SAVE with a shorter "Keep logs for" or a smaller "Storage limit" that deletes logs now asks first.
    // The size to be deleted and the save itself, held while the question is open
    var saveDeletes     by remember { mutableStateOf<Pair<Long, () -> Unit>?>(null) }
    var saveChecking    by remember { mutableStateOf(false) }
    val saveScope = rememberCoroutineScope()
    var autoRecordDrives by remember { mutableStateOf(current.autoRecordDrives) }
    var autoScanDtcs    by remember { mutableStateOf(current.autoScanDtcs) }
    var maxSavedDrives  by remember { mutableStateOf(current.maxSavedDrives.toString()) }
    var adapterType     by remember { mutableStateOf(current.adapterType) }
    var connectionMethod by remember { mutableStateOf(current.connectionMethod) }
    var meatPiMicroSd   by remember { mutableStateOf(current.meatPiMicroSdLog) }
    var edgeShiftLight  by remember { mutableStateOf(current.edgeShiftLight) }
    var edgeShiftColor  by remember { mutableStateOf(current.edgeShiftColor) }
    var edgeShiftIntensity by remember { mutableStateOf(current.edgeShiftIntensity) }
    var edgeShiftRpm    by remember { mutableStateOf(current.edgeShiftRpm.toString()) }
    var updateChannel   by remember { mutableStateOf(current.updateChannel) }
    // Thermal profile — active profile + Custom values as editor cells (exact °C kept until a cell is edited)
    var thermalPreset   by remember { mutableStateOf(if (current.tempPreset == "custom" && current.customThermal == null) "street" else current.tempPreset) }
    var customBase      by remember { mutableStateOf(current.customThermalBase) }
    var customCells     by remember { mutableStateOf(current.customThermal?.let { thermalCells(it, current.tempUnit) }) }
    // Optional limits for the readings no built-in judges (#781): empty = no limit; present exactly while Custom is
    var extraCells      by remember { mutableStateOf(current.customThermal?.let { extraLimitCells(it, current.tempUnit) }) }
    // Optional warm-up minimums (RDU, AWD clutches, #803): empty = none; present exactly while Custom is
    var minCells        by remember { mutableStateOf(current.customThermal?.let { optionalMinCells(it, current.tempUnit) }) }
    LaunchedEffect(tempUnit) {
        customCells = customCells?.mapValues { it.value.withUnit(tempUnit) }
        extraCells = extraCells?.mapValues { it.value.withUnit(tempUnit) }
        minCells = minCells?.mapValues { it.value.withUnit(tempUnit) }
    }
    val thermalErrors = customCells?.let { cells ->
        val values = cells.mapValues { it.value.resolvedC }
        validateThermalProfile(values, tempUnit) + minCells?.let { validateOptionalMins(it, values, tempUnit) }.orEmpty()
    }.orEmpty() + extraCells?.let { validateExtraLimits(it, tempUnit) }.orEmpty()
    // Live-preview prefs (theme mode, classic fonts, paint
    // colour) apply visual side effects on toggle for instant preview, but
    // do NOT commit to UserPrefsStore until SAVE. Cancel reverts the side
    // effects to the committed state. RESET stages defaults in local vars.
    var navTabIdentity  by remember { mutableStateOf(current.navTabIdentity) }
    var livePillQuiet   by remember { mutableStateOf(current.livePillQuiet) }
    var gearModeTint    by remember { mutableStateOf(current.gearModeTint) }
    var themeModeLocal     by remember { mutableStateOf(current.themeMode) }
    var classicFontsLocal  by remember { mutableStateOf(current.classicFonts) }
    var themeIdLocal       by remember { mutableStateOf(current.themeId) }
    var error           by remember { mutableStateOf<String?>(null) }
    var resetConfirm    by remember { mutableStateOf(false) }

    // Navigation / search state — session-local
    var searchQuery      by remember { mutableStateOf("") }
    var selectedCategory by remember { mutableStateOf(if (openConnection) SettingsCategory.CONNECTION else null) }
    var aboutExpanded    by remember { mutableStateOf(false) }
    var showBlePicker    by remember { mutableStateOf(false) }
    // Bluetooth adapter: staged like every other setting — shown at once, saved on SAVE (#218)
    var bleDraft by remember {
        mutableStateOf(BleDeviceDraft.of(AppSettings.getBleDeviceAddress(ctx), AppSettings.getBleDeviceName(ctx)))
    }

    // Every exit except SAVE discards: revert the live-preview side effects (theme mode, fonts, paint) to the
    // committed prefs. Back, tapping outside and ✕ used to dismiss without this, leaving an unsaved preview on.
    val cancel: () -> Unit = {
        setThemeMode(runCatching { ThemeMode.valueOf(current.themeMode) }.getOrDefault(ThemeMode.NIGHT))
        setClassicFonts(current.classicFonts)
        setThemeAccentPreview(null)
        onDismiss()
    }

    // ═══ Build NavSection list (bodies capture state vars by closure) ══════
    val demoStatus by com.openrs.dash.demo.DemoMode.status.collectAsState()
    val sections: List<NavSection> = listOf(
        NavSection(
            SettingsCategory.DISPLAY,
            "APPEARANCE",
            listOf("theme", "night", "day", "auto", "font", "orbitron", "classic",
                "drive", "zoom", "screen", "keep", "wake", "display"),
        ) {
            SettingsSection("APPEARANCE") {
                SettingsSwitchRow(
                    label = "Keep screen on while connected",
                    help = "Prevents the phone from sleeping while CAN is live. Drains battery.",
                    checked = screenOn, onCheckedChange = { screenOn = it },
                )
                Spacer(Modifier.height(4.dp))
                SettingsRow(
                    label = "Theme mode",
                    stacked = true,
                    help = "AUTO follows the device clock (06:00–19:00 → DAY). ULTRA = pure-black AMOLED variant for night driving on OLED displays.",
                ) {
                    // Live-preview: toggling applies immediately so the user
                    // can see the palette swap. Local state is the source of
                    // truth so RESET can stage a change without committing.
                    SettingsPicker(
                        options = listOf("NIGHT", "DAY", "AUTO", "ULTRA"),
                        fill = true,
                        selected = themeModeLocal,
                        onSelect = { sel ->
                            themeModeLocal = sel
                            setThemeMode(runCatching { ThemeMode.valueOf(sel) }
                                .getOrDefault(ThemeMode.NIGHT))
                        },
                    )
                }
                Spacer(Modifier.height(4.dp))
                SettingsRow(
                    label = "Classic fonts",
                    stacked = true,
                    help = "CLASSIC revives Orbitron for hero numerics.",
                ) {
                    SettingsPicker(
                        options = listOf("MODERN", "CLASSIC"),
                        fill = true,
                        selected = if (classicFontsLocal) "CLASSIC" else "MODERN",
                        onSelect = { sel ->
                            val on = sel == "CLASSIC"
                            classicFontsLocal = on
                            setClassicFonts(on)
                        },
                    )
                }
            }
        },
        NavSection(
            SettingsCategory.DISPLAY,
            "THEME — RS PAINT COLOUR",
            listOf("paint", "color", "accent", "nitrous", "blue", "red", "grey", "black"),
        ) {
            SettingsSection("THEME — RS PAINT COLOUR") {
                ThemePicker(
                    activeId = themeIdLocal,
                    onSelect = { id ->
                        themeIdLocal = id
                        setThemeAccentPreview(rsPaintAccent(id))
                    },
                )
            }
        },
        NavSection(
            SettingsCategory.DISPLAY,
            "SHIFT LIGHT",
            listOf("shift", "rpm", "redline", "glow", "edge", "peripheral"),
        ) {
            SettingsSection("SHIFT LIGHT") {
                SettingsSwitchRow(
                    label = "Peripheral edge glow",
                    help = "Screen edges glow as RPM approaches shift point.",
                    checked = edgeShiftLight, onCheckedChange = { edgeShiftLight = it },
                )
                if (edgeShiftLight) {
                    Spacer(Modifier.height(4.dp))
                    SettingsRow(
                        label = "Color",
                        stacked = true,
                        help = "PROGRESSIVE fades green→yellow→red as you approach the shift point.",
                    ) {
                        SettingsPicker(
                            options = listOf("Accent", "White", "Progressive"),
                            fill = true,
                            selected = when (edgeShiftColor) {
                                "white" -> "White"; "progressive" -> "Progressive"; else -> "Accent"
                            },
                            onSelect = {
                                edgeShiftColor = when (it) {
                                    "White" -> "white"; "Progressive" -> "progressive"; else -> "accent"
                                }
                            },
                        )
                    }
                    Spacer(Modifier.height(4.dp))
                    SettingsRow(
                        label = "Intensity",
                        stacked = true,
                        help = "Glow opacity at peak. HIGH is most visible in daylight.",
                    ) {
                        SettingsPicker(
                            options = listOf("Low", "Med", "High"),
                            fill = true,
                            selected = when (edgeShiftIntensity) {
                                "low" -> "Low"; "med" -> "Med"; else -> "High"
                            },
                            onSelect = {
                                edgeShiftIntensity = when (it) {
                                    "Low" -> "low"; "Med" -> "med"; else -> "high"
                                }
                            },
                        )
                    }
                    Spacer(Modifier.height(4.dp))
                    SettingsRow(
                        label = "Shift RPM",
                        help = "RPM where the flash peaks. Breathing starts at 70% of this value.",
                    ) {
                        OutlinedTextField(
                            value = edgeShiftRpm,
                            onValueChange = { edgeShiftRpm = it; error = null },
                            label = { Text("RPM", fontFamily = ShareTechMono, fontSize = 10.sp) },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            singleLine = true,
                            modifier = Modifier.width(90.dp),
                            colors = outlinedFieldColors(),
                            textStyle = androidx.compose.ui.text.TextStyle(
                                fontFamily = ShareTechMono, fontSize = 13.sp, color = Frost,
                            ),
                        )
                    }
                }
            }
        },
        NavSection(
            SettingsCategory.DISPLAY,
            "VISUAL POLISH",
            listOf("polish", "quiet", "pill", "tab", "identity", "gear", "tint", "nav"),
        ) {
            SettingsSection("VISUAL POLISH") {
                SettingsSwitchRow(
                    label = "Quiet connected pill",
                    help = "Dims the LIVE pill after 2 s of stable connection so it doesn't compete with telemetry.",
                    checked = livePillQuiet, onCheckedChange = { livePillQuiet = it },
                )
                Spacer(Modifier.height(4.dp))
                SettingsSwitchRow(
                    label = "Gear mode tint",
                    help = "Tints the GEAR label to match drive mode colour in Sport / Track / Drift.",
                    checked = gearModeTint, onCheckedChange = { gearModeTint = it },
                )
                Spacer(Modifier.height(4.dp))
                SettingsSwitchRow(
                    label = "Nav tab identity colours",
                    help = "Each bottom-nav tab uses a unique accent colour instead of the global paint accent.",
                    checked = navTabIdentity, onCheckedChange = { navTabIdentity = it },
                )
            }
        },
        NavSection(
            SettingsCategory.DASHBOARDS,
            "FLOATING HUD",
            listOf("hud", "overlay", "floating", "window", "boost", "rpm", "picture"),
        ) {
            SettingsSection("FLOATING HUD") {
                val hasOverlayPerm = Settings.canDrawOverlays(ctx)
                if (!hasOverlayPerm) {
                    SettingsNote("Overlay permission required to display the floating HUD over other apps.")
                    Spacer(Modifier.height(8.dp))
                    SettingsAction("GRANT OVERLAY PERMISSION", Modifier.fillMaxWidth()) {
                        ctx.startActivity(
                            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                "package:${ctx.packageName}".toUri())
                        )
                    }
                } else {
                    SettingsNote("Compact boost / RPM / oil overlay on top of other apps. " +
                        "Useful on track days with a nav app.")
                    Spacer(Modifier.height(8.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SettingsAction("START HUD", Modifier.weight(1f)) {
                            ctx.startService(Intent(ctx, HudOverlayService::class.java))
                        }
                        SettingsAction("STOP HUD", Modifier.weight(1f), tone = ActionTone.DESTRUCTIVE) {
                            ctx.stopService(Intent(ctx, HudOverlayService::class.java))
                        }
                    }
                }
            }
        },
        NavSection(
            SettingsCategory.UNITS,
            "UNITS",
            UnitSearch.UNITS,
        ) {
            UnitsSection(stagedUnits, ::stageUnits)
        },
        NavSection(
            SettingsCategory.UNITS,
            "TPMS THRESHOLDS",
            UnitSearch.TPMS,
        ) {
            SettingsSection("TPMS THRESHOLDS") {
                // At large font sizes the 90 dp field cut its own value ("30.C") and left its label a column too narrow
                // for "(over-inflated)": the field goes under its label, as wide as its value needs
                val stackTpms = LocalDensity.current.fontScale > 1.5f
                val tpmsFieldWidth = if (stackTpms) 140.dp else 90.dp
                SettingsRow("Low (critical)", stacked = stackTpms) {
                    OutlinedTextField(
                        value = tireLow.text, onValueChange = { tireLow = tireLow.edit(it); error = null },
                        label = { Text(tyreUnitText(tireUnit), fontFamily = ShareTechMono, fontSize = 10.sp) },
                        singleLine = true, modifier = Modifier.width(tpmsFieldWidth),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        colors = outlinedFieldColors(),
                        textStyle = androidx.compose.ui.text.TextStyle(
                            fontFamily = ShareTechMono, fontSize = 14.sp, color = Frost),
                    )
                }
                SettingsRow("Warn (getting low)", stacked = stackTpms) {
                    OutlinedTextField(
                        value = tireWarn.text, onValueChange = { tireWarn = tireWarn.edit(it); error = null },
                        label = { Text(tyreUnitText(tireUnit), fontFamily = ShareTechMono, fontSize = 10.sp) },
                        singleLine = true, modifier = Modifier.width(tpmsFieldWidth),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        colors = outlinedFieldColors(),
                        textStyle = androidx.compose.ui.text.TextStyle(
                            fontFamily = ShareTechMono, fontSize = 14.sp, color = Frost),
                    )
                }
                SettingsRow("High (over-inflated)", stacked = stackTpms) {
                    OutlinedTextField(
                        value = tireHigh.text, onValueChange = { tireHigh = tireHigh.edit(it); error = null },
                        label = { Text(tyreUnitText(tireUnit), fontFamily = ShareTechMono, fontSize = 10.sp) },
                        singleLine = true, modifier = Modifier.width(tpmsFieldWidth),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        colors = outlinedFieldColors(),
                        textStyle = androidx.compose.ui.text.TextStyle(
                            fontFamily = ShareTechMono, fontSize = 14.sp, color = Frost),
                    )
                }
                Spacer(Modifier.height(6.dp))
                SettingsNote(
                    "Below Low = critical · below Warn = caution · above High = over-inflated. In ${tyreUnitText(tireUnit)} " +
                        "(Tyres unit). Defaults ${TyreThreshold.display(AppSettings.DEFAULT_TIRE_LOW_PSI, tireUnit)} / " +
                        "${TyreThreshold.display(AppSettings.DEFAULT_TIRE_WARN_PSI, tireUnit)} / " +
                        "${TyreThreshold.display(AppSettings.DEFAULT_TIRE_HIGH_PSI, tireUnit)} ${tyreUnitText(tireUnit)}."
                )
            }
        },
        NavSection(
            SettingsCategory.THERMAL,
            "THERMAL PROFILE",
            listOf("thermal", "profile", "street", "track", "race", "custom", "warm-up", "warning", "critical",
                "oil", "coolant", "ptu", "rdu", "clutch", "intake", "tyre", "tire", "cabin", "ambient", "battery",
                "charge air", "catalytic", "trans oil", "limit", "threshold", "readiness"),
        ) {
            val unitLabel = if (tempUnit == UnitIds.C) UnitText.DEG_C else UnitText.DEG_F
            val options = listOf("STREET", "TRACK", "RACE") + (if (customCells != null) listOf("CUSTOM") else emptyList())
            // Sections are laid out in a Box — keep this page's blocks in one Column
            Column {
            SettingsSection("THERMAL PROFILE") {
                SettingsRow("Active profile", stacked = true) {
                    SettingsPicker(options = options, selected = thermalPreset.uppercase(),
                        onSelect = { thermalPreset = it.lowercase() }, fill = true)
                }
                Spacer(Modifier.height(6.dp))
                SettingsNote(
                    "These values control openRS_ advisories — warnings, readiness and gauge colours. " +
                        "They don't change the car's own protections. STREET, TRACK and RACE are existing " +
                        "openRS_ defaults, not manufacturer limits."
                )
            }
            Spacer(Modifier.height(8.dp))
            val editing = thermalPreset == "custom" && customCells != null
            val title = if (editing) "CUSTOM · copied from ${customBase.uppercase()}" else "${thermalPreset.uppercase()} · built-in, read only"
            SettingsSection("VALUES · $unitLabel") {
                InstrumentMeta(title)
                Spacer(Modifier.height(6.dp))
                val cells = if (editing) customCells!! else thermalCells(ThermalProfile.builtIn(thermalPreset), tempUnit)
                val mins = if (editing) minCells ?: optionalMinCells(ThermalProfile.builtIn(customBase), tempUnit)
                           else optionalMinCells(ThermalProfile.builtIn(thermalPreset), tempUnit)
                ThermalProfileTable(cells, mins, editable = editing, errors = if (editing) thermalErrors else emptyMap(),
                    onEdit = { key, text ->
                        if (key in mins) minCells = mins + (key to mins.getValue(key).copy(text = text))
                        else customCells = customCells?.let { it + (key to it.getValue(key).copy(text = text)) }
                        error = null
                    })
                Spacer(Modifier.height(14.dp))
                InstrumentMeta("OTHER READINGS · EMPTY = NO LIMIT")
                Spacer(Modifier.height(6.dp))
                val extra = if (editing) extraCells ?: extraLimitCells(ThermalProfile.builtIn(customBase), tempUnit)
                            else extraLimitCells(ThermalProfile.builtIn(thermalPreset), tempUnit)
                ExtraLimitsTable(extra, editable = editing, errors = if (editing) thermalErrors else emptyMap(),
                    onEdit = { key, text ->
                        val cur = extraCells ?: extraLimitCells(ThermalProfile.builtIn(customBase), tempUnit)
                        extraCells = cur + (key to cur.getValue(key).copy(text = text)); error = null
                    })
                Spacer(Modifier.height(10.dp))
                if (editing) {
                    SettingsAction("RESET CUSTOM TO ${customBase.uppercase()} DEFAULTS", Modifier.fillMaxWidth(), tone = ActionTone.NEUTRAL) {
                        customCells = thermalCells(ThermalProfile.builtIn(customBase), tempUnit)
                        minCells = optionalMinCells(ThermalProfile.builtIn(customBase), tempUnit)
                        extraCells = extraLimitCells(ThermalProfile.builtIn(customBase), tempUnit); error = null
                    }
                } else {
                    SettingsAction(
                        (if (customCells != null) "REPLACE CUSTOM WITH " else "COPY TO CUSTOM: ") + thermalPreset.uppercase(),
                        Modifier.fillMaxWidth(),
                    ) {
                        customBase = thermalPreset
                        customCells = thermalCells(ThermalProfile.builtIn(thermalPreset), tempUnit)
                        minCells = optionalMinCells(ThermalProfile.builtIn(thermalPreset), tempUnit)
                        extraCells = extraLimitCells(ThermalProfile.builtIn(thermalPreset), tempUnit)
                        thermalPreset = "custom"; error = null
                    }
                }
                Spacer(Modifier.height(6.dp))
                SettingsNote(
                    "Order: warm-up < warning < critical. Critical must be more than " +
                        "${tempDeltaText(tempUnit, HEAT_MARGIN_C)} above warning and warning more than " +
                        "${tempDeltaText(tempUnit, HEAT_MARGIN_C + WARM_MARGIN_C)} above warm-up, so the existing recovery " +
                        "margins still work. RDU and AWD clutch warm-up can be left empty: that reading then never " +
                        "holds TEMPS READY back (built-ins set none). Freshness, hold times and forecasts don't change. " +
                        "Other readings have no " +
                        "limit unless you set both values here (built-ins set none); with none they read in plain ink. " +
                        "SAVE applies, CANCEL discards."
                )
            }
            }
        },
        NavSection(
            SettingsCategory.CONNECTION,
            "ADAPTER",
            listOf("meatpi", "wican", "usb", "pro", "c3", "s3", "hardware", "sd", "log"),
        ) {
            SettingsSection("ADAPTER") {
                SettingsRow(
                    label = "Hardware",
                    stacked = true,
                    help = "MeatPi USB (C3) speaks WebSocket SLCAN; MeatPi Pro (S3) speaks raw TCP.",
                ) {
                    SettingsPicker(
                        options = listOf("MeatPi USB (C3)", "MeatPi Pro (S3)"),
                        fill = true,
                        selected = if (adapterType == "MEATPI_PRO") "MeatPi Pro (S3)" else "MeatPi USB (C3)",
                        onSelect = { selected ->
                            val newType = if (selected == "MeatPi Pro (S3)") "MEATPI_PRO" else "MEATPI_USB"
                            if (newType != adapterType) {
                                if (newType == "MEATPI_PRO" &&
                                    host == AppSettings.DEFAULT_HOST &&
                                    port == AppSettings.DEFAULT_PORT.toString()) {
                                    host = AppSettings.DEFAULT_HOST_MEATPI
                                    port = AppSettings.DEFAULT_PORT_MEATPI.toString()
                                } else if (newType == "MEATPI_USB" &&
                                    host == AppSettings.DEFAULT_HOST_MEATPI &&
                                    port == AppSettings.DEFAULT_PORT_MEATPI.toString()) {
                                    host = AppSettings.DEFAULT_HOST
                                    port = AppSettings.DEFAULT_PORT.toString()
                                }
                                adapterType = newType
                            }
                        },
                    )
                }
                if (adapterType == "MEATPI_PRO") {
                    Spacer(Modifier.height(4.dp))
                    SettingsSwitchRow(
                        label = "MicroSD logging reminder",
                        help = "SD logging is configured in the WiCAN Pro web UI at http://192.168.0.10/. " +
                            "This toggle is a local reminder only.",
                        checked = meatPiMicroSd, onCheckedChange = { meatPiMicroSd = it },
                    )
                }
            }
        },
        NavSection(
            SettingsCategory.CONNECTION,
            "METHOD",
            listOf("wifi", "bluetooth", "ble", "method", "transport"),
        ) {
            SettingsSection("METHOD") {
                SettingsRow(
                    label = "Connection method",
                    stacked = true,
                    help = CONNECTION_METHOD_HELP,
                ) {
                    SettingsPicker(
                        options = listOf("WiFi", "Bluetooth"),
                        fill = true,
                        selected = if (connectionMethod == "BLUETOOTH") "Bluetooth" else "WiFi",
                        onSelect = { selected ->
                            connectionMethod = if (selected == "Bluetooth") "BLUETOOTH" else "WIFI"
                            error = null
                        },
                    )
                }
            }
        },
        NavSection(
            SettingsCategory.CONNECTION,
            if (connectionMethod == "BLUETOOTH") "BLUETOOTH DEVICE" else "WIFI",
            listOf("ble", "bluetooth", "pair", "scan", "wifi", "host", "ip", "port", "address"),
        ) {
            if (connectionMethod == "BLUETOOTH") {
                val staged = bleDraft.staged
                SettingsSection("BLUETOOTH DEVICE") {
                    if (staged != null) {
                        // Selected is not the same as paired: read the phone's real bond state for this address
                        val bonded = remember(staged.first) {
                            // Bond state needs BLUETOOTH_CONNECT on Android 12+; without it the state is unknown, not "unpaired"
                            val canRead = android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.S ||
                                androidx.core.content.ContextCompat.checkSelfPermission(ctx,
                                    android.Manifest.permission.BLUETOOTH_CONNECT) == android.content.pm.PackageManager.PERMISSION_GRANTED
                            if (!canRead) null else try {
                                val bm = ctx.getSystemService(android.bluetooth.BluetoothManager::class.java)
                                bm?.adapter?.getRemoteDevice(staged.first)?.bondState == android.bluetooth.BluetoothDevice.BOND_BONDED
                            } catch (_: Exception) { null }       // permission revoked meanwhile / bad address
                        }
                        Row(
                            Modifier.fillMaxWidth()
                                .background(Surf2, RoundedCornerShape(10.dp))
                                .border(CardBorder, Brd, RoundedCornerShape(10.dp))
                                .padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                InstrumentLabel(if (bleDraft.changed) "SELECTED DEVICE \u00B7 NOT SAVED" else "SELECTED DEVICE")
                                Spacer(Modifier.height(4.dp))
                                Text(staged.second, fontSize = 13.sp, color = Frost,
                                    fontFamily = ShareTechMono, fontWeight = FontWeight.SemiBold)
                                Spacer(Modifier.height(2.dp))
                                Text(staged.first, fontSize = 10.sp, color = Dim,
                                    fontFamily = ShareTechMono, letterSpacing = 0.05.sp)
                                Spacer(Modifier.height(2.dp))
                                Text(when (bonded) {
                                        true  -> "Paired with this phone"
                                        false -> "Not paired yet — the adapter asks to pair on first connect"
                                        null  -> "Pairing status unavailable"
                                    }, fontSize = 10.sp, color = Mid, fontFamily = ShareTechMono)
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                    } else {
                        Row(
                            Modifier.fillMaxWidth()
                                .background(Surf2, RoundedCornerShape(10.dp))
                                .border(CardBorder, Brd, RoundedCornerShape(10.dp))
                                .padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column {
                                Text(if (bleDraft.changed) "No device selected \u00B7 not saved" else "No device selected",
                                    fontSize = 12.sp, color = Mid, fontFamily = ShareTechMono)
                                // Bluetooth can't connect without one (#234) — say how to get out of it
                                Spacer(Modifier.height(4.dp))
                                Text("Tap SCAN FOR DEVICES to choose your adapter, or switch the connection method to WiFi.",
                                    fontSize = 10.sp, color = Dim, fontFamily = ShareTechMono)
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SettingsAction("SCAN FOR DEVICES", Modifier.weight(1f)) { showBlePicker = true }
                        if (staged != null) {
                            SettingsAction("FORGET", Modifier.weight(1f), tone = ActionTone.DESTRUCTIVE) {
                                bleDraft = bleDraft.forget()
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    SettingsNote(
                        "For best results, forget the adapter's WiFi network in your phone's WiFi settings " +
                            "to keep internet available while connected via Bluetooth."
                    )
                }
            } else {
                val isPro = adapterType == "MEATPI_PRO"
                val defaultHost = if (isPro) AppSettings.DEFAULT_HOST_MEATPI else AppSettings.DEFAULT_HOST
                val defaultPort = if (isPro) AppSettings.DEFAULT_PORT_MEATPI else AppSettings.DEFAULT_PORT
                val adapterLabel = if (isPro) "MEATPI PRO" else "MEATPI USB"
                SettingsSection("$adapterLabel — WIFI") {
                    OutlinedTextField(
                        value = host, onValueChange = { host = it; error = null },
                        label = { Text("Host / IP Address", fontFamily = ShareTechMono, fontSize = 11.sp) },
                        placeholder = { Text(defaultHost, fontFamily = ShareTechMono, fontSize = 12.sp, color = Dim) },
                        singleLine = true, modifier = Modifier.fillMaxWidth(),
                        colors = outlinedFieldColors(),
                        textStyle = androidx.compose.ui.text.TextStyle(
                            fontFamily = ShareTechMono, fontSize = 14.sp, color = Frost),
                    )
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = port, onValueChange = { port = it; error = null },
                        label = { Text("Port", fontFamily = ShareTechMono, fontSize = 11.sp) },
                        placeholder = { Text(defaultPort.toString(), fontFamily = ShareTechMono, fontSize = 12.sp, color = Dim) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth(),
                        colors = outlinedFieldColors(),
                        textStyle = androidx.compose.ui.text.TextStyle(
                            fontFamily = ShareTechMono, fontSize = 14.sp, color = Frost),
                    )
                    Spacer(Modifier.height(4.dp))
                    SettingsNote(
                        if (isPro)
                            "Default: $defaultHost:$defaultPort  (TCP SLCAN — configure port in WiCAN Pro web UI)"
                        else
                            "Default: $defaultHost:$defaultPort  (WebSocket SLCAN)"
                    )

                    // ── mDNS network scan ────────────────────────────────
                    Spacer(Modifier.height(12.dp))
                    var scanning by remember { mutableStateOf(false) }
                    var discovered by remember { mutableStateOf<List<WicanDiscovery.DiscoveredDevice>>(emptyList()) }
                    var scanDone by remember { mutableStateOf(false) }
                    val scanScope = rememberCoroutineScope()

                    SettingsAction(
                        if (scanning) "SCANNING…" else "SCAN NETWORK",
                        Modifier.fillMaxWidth(),
                        enabled = !scanning,
                    ) {
                        scanning = true; scanDone = false; discovered = emptyList()
                        scanScope.launch {
                            discovered = WicanDiscovery.scan(ctx)
                            scanning = false; scanDone = true
                        }
                    }

                    if (scanDone && discovered.isEmpty()) {
                        Spacer(Modifier.height(6.dp))
                        SettingsNote("No WiCAN adapters found on the network.")
                    }

                    discovered.forEach { dev ->
                        Spacer(Modifier.height(6.dp))
                        Row(
                            Modifier.fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .background(Surf2, RoundedCornerShape(8.dp))
                                .border(CardBorder, Brd, RoundedCornerShape(8.dp))
                                .clip(RoundedCornerShape(8.dp))
                                .clickable {
                                    host = dev.host
                                    port = defaultPort.toString()
                                    error = null
                                }
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(dev.name, fontSize = 11.sp, color = Frost,
                                    fontFamily = ShareTechMono, fontWeight = FontWeight.SemiBold)
                                Text(dev.host, fontSize = 10.sp, color = Dim,
                                    fontFamily = ShareTechMono)
                            }
                            Text("USE", fontSize = 11.sp, color = actionInk(accent),
                                fontFamily = ShareTechMono, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        },
        NavSection(
            SettingsCategory.CONNECTION,
            "AUTO-RECONNECT",
            listOf("auto", "reconnect", "retry", "interval"),
        ) {
            SettingsSection("AUTO-RECONNECT") {
                SettingsSwitchRow(
                    label = "Auto-reconnect on disconnect",
                    help = "Automatically retry the CAN adapter after a drop. Required for seamless BLE reconnection when the car comes back in range.",
                    checked = autoReconnect, onCheckedChange = { autoReconnect = it },
                )
                if (autoReconnect) {
                    Spacer(Modifier.height(4.dp))
                    SettingsRow(
                        label = "Retry interval",
                        help = "How long to wait between connection attempts. " +
                            "Default: ${AppSettings.DEFAULT_RECONNECT_INTERVAL}s",
                    ) {
                        OutlinedTextField(
                            value = reconnectSec, onValueChange = { reconnectSec = it; error = null },
                            label = { Text("seconds", fontFamily = ShareTechMono, fontSize = 10.sp) },
                            singleLine = true, modifier = Modifier.width(100.dp),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            colors = outlinedFieldColors(),
                            textStyle = androidx.compose.ui.text.TextStyle(
                                fontFamily = ShareTechMono, fontSize = 14.sp, color = Frost),
                        )
                    }
                }
            }
        },
        NavSection(
            SettingsCategory.DRIVES,
            "DRIVES",
            listOf("drive", "record", "auto", "save", "history", "storage", "max"),
        ) {
            SettingsSection("DRIVES") {
                SettingsSwitchRow(
                    label = "Auto-record drives",
                    help = "Automatically start recording when connected to your car.",
                    checked = autoRecordDrives,
                    onCheckedChange = { autoRecordDrives = it; error = null },
                )
                Spacer(Modifier.height(4.dp))
                SettingsRow(
                    label = "Max saved drives",
                    help = "Oldest drives are removed when this limit is exceeded. " +
                        "Default: ${AppSettings.DEFAULT_MAX_SAVED_DRIVES}",
                ) {
                    OutlinedTextField(
                        value = maxSavedDrives, onValueChange = { maxSavedDrives = it; error = null },
                        label = { Text("count", fontFamily = ShareTechMono, fontSize = 10.sp) },
                        singleLine = true, modifier = Modifier.width(90.dp),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        colors = outlinedFieldColors(),
                        textStyle = androidx.compose.ui.text.TextStyle(
                            fontFamily = ShareTechMono, fontSize = 14.sp, color = Frost),
                    )
                }
            }
        },
        NavSection(
            SettingsCategory.DIAGNOSTICS,
            "DTC SCANNER",
            listOf("dtc", "scan", "auto", "fault", "code"),
        ) {
            SettingsSection("DTC SCANNER") {
                SettingsSwitchRow(
                    label = "Auto-scan on connect",
                    help = "Automatically scan for fault codes when the adapter connects. " +
                        "Results appear as a badge on the GARAGE tab.",
                    checked = autoScanDtcs,
                    onCheckedChange = { autoScanDtcs = it; error = null },
                )
            }
        },
        NavSection(
            SettingsCategory.DIAGNOSTICS,
            "EXPORTS",
            listOf("zip", "diagnostic", "export", "log", "max"),
        ) {
            SettingsSection("EXPORTS") {
                SettingsRow(
                    label = "Max saved ZIP exports",
                    help = "Oldest ZIPs are removed when this limit is exceeded. " +
                        "Default: ${AppSettings.DEFAULT_MAX_DIAG_ZIPS}",
                ) {
                    OutlinedTextField(
                        value = maxDiagZips, onValueChange = { maxDiagZips = it; error = null },
                        label = { Text("count", fontFamily = ShareTechMono, fontSize = 10.sp) },
                        singleLine = true, modifier = Modifier.width(90.dp),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        colors = outlinedFieldColors(),
                        textStyle = androidx.compose.ui.text.TextStyle(
                            fontFamily = ShareTechMono, fontSize = 14.sp, color = Frost),
                    )
                }
            }
        },
        NavSection(
            SettingsCategory.DIAGNOSTICS,
            LogSettingsText.SECTION,
            listOf("data", "log", "logs", "storage", "limit", "keep", "clear", "delete", "space"),
        ) {
            DataAndLogsSection(
                keepDays = logKeepDays, onKeepDays = { logKeepDays = it; error = null },
                limitMb = logLimitMb, onLimitMb = { logLimitMb = it; error = null },
            )
        },
        NavSection(
            SettingsCategory.ABOUT,
            "ABOUT OPENRS_",
            listOf("about", "openrs", "brand", "version"),
        ) {
            AboutArtCard()
        },
        NavSection(
            SettingsCategory.ABOUT,
            "WHAT'S NEW",
            listOf("changelog", "whats", "new", "version", "release"),
        ) {
            var showWhatsNewLocal by remember { mutableStateOf(false) }
            SettingsAction("WHAT'S NEW IN v${com.openrs.dash.update.BuildInfo.releaseName}", Modifier.fillMaxWidth()) {
                showWhatsNewLocal = true
            }
            if (showWhatsNewLocal) {
                WhatsNewDialog(onDismiss = { showWhatsNewLocal = false })
            }

        },
        NavSection(
            SettingsCategory.DASHBOARDS,
            "CUSTOM DASHBOARD",
            listOf("custom", "dashboard", "gauge", "layout"),
        ) {
            val savedLayout = remember { AppSettings.loadCustomDash(ctx) }
            val gaugeCount = savedLayout?.cells?.size ?: 0
            SettingsLinkRow(
                title = "Custom Dashboard",
                detail = if (gaugeCount > 0) "$gaugeCount gauges configured" else "Build a custom gauge layout",
                action = "OPEN ›",
            ) { onCustomDash(); cancel() }
        },
        NavSection(
            SettingsCategory.ABOUT,
            "SAPPHIRE WEB DASHBOARD",
            listOf("sapphire", "web", "browser", "analyse", "analyze"),
        ) {
            SettingsLinkRow(
                title = "Sapphire",
                detail = "Analyze trip & diagnostic data in your browser.",
                action = "\u2197 OPEN",
            ) {
                ctx.startActivity(Intent(Intent.ACTION_VIEW, "https://klexical.github.io/openRS_/".toUri()))
            }
        },
    ) + if (!com.openrs.dash.demo.DemoMode.AVAILABLE) emptyList() else listOf(
        NavSection(
            SettingsCategory.DEVELOPER,
            "DEMO MODE",
            listOf("demo", "simulate", "fake", "test", "emulator", "developer"),
        ) {
            SettingsSection("DEMO MODE") {
                Text(
                    "Feeds simulated telemetry through the real dashboard. Adapter traffic stops " +
                        "first; drive-mode, ESC and DTC commands only change simulated state; " +
                        "nothing is recorded to trip history. Exiting leaves the app disconnected " +
                        "until you tap connect. Applies immediately — not a saved setting.",
                    fontSize = 11.sp, color = Mid, fontFamily = ShareTechMono, lineHeight = 15.sp,
                )
                Spacer(Modifier.height(12.dp))
                com.openrs.dash.demo.DemoScenario.entries.forEach { sc ->
                    val current = demoStatus.active && demoStatus.scenario == sc
                    Box(
                        Modifier.fillMaxWidth().padding(bottom = 6.dp).heightIn(min = 56.dp)
                            .background(if (current) Warn.copy(alpha = pillBgAlpha(0.14f)) else Surf2, RoundedCornerShape(8.dp))
                            .border(CardBorder, Warn.copy(alpha = borderAlpha(if (current) 0.6f else 0.25f)), RoundedCornerShape(8.dp))
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { onStartDemo(sc); cancel() }
                            .padding(horizontal = 12.dp, vertical = 10.dp)
                    ) {
                        Column(Modifier.padding(end = 56.dp)) {
                            Text(sc.label.uppercase(), fontSize = 11.sp, color = if (current) demoInk() else Frost,
                                fontFamily = ShareTechMono, fontWeight = FontWeight.Bold, letterSpacing = 0.1.sp)
                            Text(sc.blurb, fontSize = 10.sp, color = Mid, fontFamily = ShareTechMono,
                                lineHeight = 13.sp)
                        }
                        Text(if (current) "RUNNING" else "\u25B6 START", fontSize = 10.sp, color = demoInk(),
                            fontFamily = ShareTechMono, letterSpacing = 0.1.sp,
                            modifier = Modifier.align(Alignment.CenterEnd))
                    }
                }
                if (demoStatus.active) {
                    Spacer(Modifier.height(4.dp))
                    SettingsAction("EXIT DEMO MODE", Modifier.fillMaxWidth(), tone = ActionTone.DESTRUCTIVE) {
                        onExitDemo(); cancel()
                    }
                }
            }
        },
    )

    Dialog(
        onDismissRequest = cancel,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Column(
            Modifier
                .fillMaxWidth(0.95f)
                .fillMaxHeight(0.92f)
                .background(Bg, RoundedCornerShape(12.dp))
                .border(CardBorder, Brd, RoundedCornerShape(12.dp)),
        ) {
            // ── Title bar ────────────────────────────────────────────────────
            Row(
                Modifier.fillMaxWidth().background(Surf, RoundedCornerShape(topStart = 12.dp, topEnd = 12.dp))
                    .padding(start = 18.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Wordmark(18.dp, base = Frost, accent = accent)
                    Spacer(Modifier.width(8.dp))
                    Text("Settings", fontSize = 16.sp, fontWeight = FontWeight.Bold, fontFamily = ShareTechMono, color = Frost)
                }
                Box(
                    Modifier.size(48.dp).clip(CircleShape).clickable(onClickLabel = "Close without saving") { cancel() },
                    contentAlignment = Alignment.Center,
                ) {
                    Text("✕", fontSize = 18.sp, color = Mid)
                }
            }
            HorizontalDivider(color = Brd)

            // ── Scrollable body ──────────────────────────────────────────────
            Column(
                Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 14.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                val isSearching = searchQuery.isNotBlank()
                // The version strip and the search field are the first page's (and search results'): a category page
                // starts at its breadcrumb, so its first setting is on the first screen at large fonts too (#789)
                if (isSearching || selectedCategory == null) {
                    AboutStrip(
                        expanded = aboutExpanded,
                        onToggle = { aboutExpanded = !aboutExpanded },
                        updateChannel = updateChannel,
                        onChannelChange = { updateChannel = it },
                        versionLabel = versionLabel,
                    )
                    SearchField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                    )
                }

                when {
                    isSearching -> {
                        // Rank each section: best rank across title / category / keywords.
                        // Substring beats subsequence; title beats keywords at equal rank.
                        val scored = sections.mapNotNull { section ->
                            val tr = matchRank(searchQuery, section.title)
                            val cr = matchRank(searchQuery, section.category.label)
                            val kr = section.keywords.minOfOrNull { matchRank(searchQuery, it) } ?: 4
                            val best = minOf(tr, cr, kr)
                            if (best >= 4) null else Triple(section, best, tr)
                        }.sortedWith(compareBy({ it.second }, { it.third }))
                        val matched = scored.map { it.first }
                        if (matched.isEmpty()) {
                            Text(
                                "No settings match \"$searchQuery\".",
                                fontSize = 12.sp, color = Dim, fontFamily = ShareTechMono,
                                modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp),
                                textAlign = TextAlign.Center,
                            )
                        } else {
                            InstrumentMeta(
                                "${matched.size} match${if (matched.size == 1) "" else "es"}",
                                Modifier.padding(bottom = 2.dp),
                            )
                            matched.forEach { section ->
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    InstrumentLabel(section.category.label)
                                    section.body()
                                }
                            }
                        }
                    }
                    selectedCategory == null -> {
                        // Category grid
                        CategoryGrid(onSelect = { selectedCategory = it })
                    }
                    else -> {
                        Breadcrumb(
                            category = selectedCategory!!,
                            onBack = { selectedCategory = null },
                        )
                        var catEntered by remember(selectedCategory) { mutableStateOf(false) }
                        LaunchedEffect(selectedCategory) { catEntered = true }
                        val activeCategory = selectedCategory!!
                        sections.filter { it.category == activeCategory }.forEachIndexed { idx, section ->
                            Box(pageEntrance(idx, catEntered, staggerDelayMs = 30)) {
                                section.body()
                            }
                        }
                    }
                }

            }

            if (showBlePicker) {
                BleDevicePickerDialog(
                    onDeviceSelected = { address, name ->
                        bleDraft = bleDraft.select(address, name)       // shown at once; saved on SAVE
                        error = null
                        showBlePicker = false
                    },
                    onDismiss = { showBlePicker = false },
                )
            }

            saveDeletes?.let { (bytes, commit) ->
                SaveDeletesLogsDialog(bytes, onConfirm = { saveDeletes = null; commit() }, onDismiss = { saveDeletes = null })
            }

            // ── Action buttons ───────────────────────────────────────────────
            // The version lives in the strip at the top of the body — the footer is only the actions,
            // which leaves the settings more room on short screens.
            HorizontalDivider(color = Brd)
            // A blocked SAVE says why right above the buttons (it used to sit at the end of the scrolled page,
            // out of sight when the problem was further up)
            if (error != null) {
                Text(error!!, fontSize = 12.sp, color = textColor(Orange), fontFamily = ShareTechMono,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(top = 8.dp),
                    textAlign = TextAlign.Center)
            }
            if (resetConfirm) {
                Text(
                    "Defaults staged — tap SAVE to apply, CANCEL to keep your settings",
                    fontSize = 10.sp, color = Mid, fontFamily = ShareTechMono,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(top = 8.dp),
                    textAlign = TextAlign.Center,
                )
            }
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedButton(
                    onClick = cancel,
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                    contentPadding = ActionPadding,
                    border = androidx.compose.foundation.BorderStroke(1.dp, Brd),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = Mid),
                ) {
                    Text("CANCEL", Modifier.shrinkToFit(), fontFamily = ShareTechMono, fontSize = 12.sp, fontWeight = FontWeight.Bold,
                        maxLines = 1, softWrap = false)   // one line at any font size, drawn smaller to fit
                }
                TextButton(
                    onClick = {
                        // RESET stages defaults in local state only. Nothing
                        // is written to UserPrefsStore here — the "hit SAVE to
                        // apply" hint below the button is literal. This means
                        // Cancel after RESET is a true no-op: the user's
                        // previous settings remain intact.
                        host          = AppSettings.DEFAULT_HOST
                        port          = AppSettings.DEFAULT_PORT.toString()
                        // Units: the phone's own region, as on a new install (#464); thresholds back to defaults
                        val phoneUnits = Region.unitsForCountry(java.util.Locale.getDefault().country)
                        stageUnits(phoneUnits)
                        tireLow       = TyreThreshold.of(AppSettings.DEFAULT_TIRE_LOW_PSI, phoneUnits.tyre)
                        tireWarn      = TyreThreshold.of(AppSettings.DEFAULT_TIRE_WARN_PSI, phoneUnits.tyre)
                        tireHigh      = TyreThreshold.of(AppSettings.DEFAULT_TIRE_HIGH_PSI, phoneUnits.tyre)
                        screenOn      = AppSettings.DEFAULT_SCREEN_ON
                        autoReconnect = AppSettings.DEFAULT_AUTO_RECONNECT
                        reconnectSec  = AppSettings.DEFAULT_RECONNECT_INTERVAL.toString()
                        maxDiagZips   = AppSettings.DEFAULT_MAX_DIAG_ZIPS.toString()
                        logKeepDays   = AppSettings.DEFAULT_LOG_KEEP_DAYS
                        logLimitMb    = AppSettings.DEFAULT_LOG_STORAGE_LIMIT_MB
                        autoRecordDrives = AppSettings.DEFAULT_AUTO_RECORD_DRIVES
                        autoScanDtcs = AppSettings.DEFAULT_AUTO_SCAN_DTCS
                        maxSavedDrives = AppSettings.DEFAULT_MAX_SAVED_DRIVES.toString()
                        adapterType   = AppSettings.DEFAULT_ADAPTER_TYPE
                        connectionMethod = AppSettings.DEFAULT_CONNECTION_METHOD
                        meatPiMicroSd = AppSettings.DEFAULT_MEATPI_MICROSD
                        edgeShiftLight    = AppSettings.DEFAULT_EDGE_SHIFT_LIGHT
                        edgeShiftColor    = AppSettings.DEFAULT_EDGE_SHIFT_COLOR
                        edgeShiftIntensity = AppSettings.DEFAULT_EDGE_SHIFT_INTENSITY
                        edgeShiftRpm      = AppSettings.DEFAULT_EDGE_SHIFT_RPM.toString()
                        updateChannel = AppSettings.DEFAULT_UPDATE_CHANNEL
                        navTabIdentity = AppSettings.DEFAULT_NAV_TAB_IDENTITY
                        livePillQuiet  = AppSettings.DEFAULT_LIVE_PILL_QUIET
                        gearModeTint   = AppSettings.DEFAULT_GEAR_MODE_TINT
                        // Live-preview prefs also stage-only on RESET. Their
                        // pickers read themeModeLocal / classicFontsLocal /
                        // themeIdLocal, so the UI will
                        // reflect the staged defaults immediately while the
                        // actual applied theme stays at its current value
                        // until SAVE.
                        themeModeLocal     = AppSettings.DEFAULT_THEME_MODE
                        classicFontsLocal  = AppSettings.DEFAULT_CLASSIC_FONTS
                        themeIdLocal       = AppSettings.DEFAULT_THEME_ID

                        error         = null
                        resetConfirm  = true
                    },
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                    contentPadding = ActionPadding,
                    colors = ButtonDefaults.textButtonColors(contentColor = Mid),
                ) {
                    Text("RESET", Modifier.shrinkToFit(), fontFamily = ShareTechMono, fontSize = 12.sp, fontWeight = FontWeight.Bold,
                        maxLines = 1, softWrap = false)   // one line at any font size, drawn smaller to fit
                }
                Button(
                    onClick = {
                        val p = port.toIntOrNull()
                        val threshold = tireLow.resolvePsi(tireUnit)
                        val warnThr   = tireWarn.resolvePsi(tireUnit)
                        val highThr   = tireHigh.resolvePsi(tireUnit)
                        val retryInt = if (autoReconnect) reconnectSec.toIntOrNull()
                                       else reconnectSec.toIntOrNull() ?: AppSettings.DEFAULT_RECONNECT_INTERVAL
                        val maxZips = maxDiagZips.toIntOrNull()
                        val maxDrives = maxSavedDrives.toIntOrNull()
                        val shiftRpm = edgeShiftRpm.toIntOrNull()
                        // Bluetooth needs a device in the DRAFT — FORGET then SAVE is refused too (#234)
                        val setupProblem = bleDraft.saveProblem(connectionMethod)
                        when {
                            setupProblem != null -> error = setupProblem
                            host.isBlank() -> error = "Host cannot be empty"
                            p == null || p !in 1..65535 -> error = "Port must be 1–65535"
                            threshold == null || threshold <= 0 -> error = "Low threshold must be > 0"
                            warnThr == null || warnThr <= threshold -> error = "Warn must be > Low"
                            highThr == null || highThr <= warnThr -> error = "High must be > Warn"
                            autoReconnect && (retryInt == null || retryInt < 1) -> error = "Retry interval must be ≥ 1 s"
                            maxZips == null || maxZips < 1 -> error = "Max ZIPs must be ≥ 1"
                            maxDrives == null || maxDrives < 1 -> error = "Max drives must be ≥ 1"
                            edgeShiftLight && (shiftRpm == null || shiftRpm !in 1000..9000) -> error = "Shift RPM must be 1000–9000"
                            thermalErrors.isNotEmpty() -> error = "THERMAL: fix the highlighted custom values"
                            saveChecking -> Unit      // the logs are being read for the question below
                            else -> {
                              val commit = {
                                AppSettings.save(ctx, host, p)
                                bleDraft.commit(save = { a, n -> AppSettings.saveBleDevice(ctx, a, n) },
                                    clear = { AppSettings.clearBleDevice(ctx) })
                                // withUnits sets all eleven units (and the odometer unit with speed, #464)
                                UserPrefsStore.update(ctx) { it.withUnits(stagedUnits).copy(
                                    tireLowPsi           = threshold,
                                    tireWarnPsi          = warnThr,
                                    tireHighPsi          = highThr,
                                    screenOn             = screenOn,
                                    autoReconnect        = autoReconnect,
                                    reconnectIntervalSec = retryInt ?: AppSettings.DEFAULT_RECONNECT_INTERVAL,
                                    maxDiagZips          = maxZips,
                                    logKeepDays          = logKeepDays,
                                    logStorageLimitMb    = logLimitMb,
                                    adapterType          = adapterType,
                                    connectionMethod     = connectionMethod,
                                    meatPiMicroSdLog     = meatPiMicroSd,
                                    edgeShiftLight       = edgeShiftLight,
                                    edgeShiftColor       = edgeShiftColor,
                                    edgeShiftIntensity   = edgeShiftIntensity,
                                    edgeShiftRpm         = shiftRpm ?: AppSettings.DEFAULT_EDGE_SHIFT_RPM,
                                    autoRecordDrives     = autoRecordDrives,
                                    autoScanDtcs         = autoScanDtcs,
                                    maxSavedDrives       = maxDrives ?: AppSettings.DEFAULT_MAX_SAVED_DRIVES,
                                    updateChannel        = updateChannel,
                                    navTabIdentity       = navTabIdentity,
                                    livePillQuiet        = livePillQuiet,
                                    gearModeTint         = gearModeTint,
                                    // Live-preview prefs — toggling only updated local
                                    // state + visual side effects; committing here persists.
                                    themeMode            = themeModeLocal,
                                    classicFonts         = classicFontsLocal,
                                    themeId              = themeIdLocal,
                                    tempPreset           = thermalPreset,
                                    customThermal        = customCells?.let { cells -> thermalProfileFrom(cells)
                                        .withOptionalMins(minCells.orEmpty())
                                        .copy(extra = extraCells?.let { x -> extraLimitsFrom(x) }.orEmpty()) } ?: it.customThermal,
                                    customThermalBase    = if (customCells != null) customBase else it.customThermalBase,
                                )}
                                // Ensure the runtime theme reflects whatever
                                // the local state ended up at (covers the
                                // RESET→SAVE path where the toggle handler
                                // never ran).
                                setThemeMode(runCatching { ThemeMode.valueOf(themeModeLocal) }
                                    .getOrDefault(ThemeMode.NIGHT))
                                setClassicFonts(classicFontsLocal)
                                setThemeAccentPreview(null)
                                // #767: a shorter "Keep logs for" or a smaller "Storage limit" applies now
                                com.openrs.dash.diagnostics.SavedLogs.request()
                                onDismiss()
                              }
                              val staged = com.openrs.dash.diagnostics.LogStorage.Policy.of(logKeepDays, logLimitMb)
                              val saved = com.openrs.dash.diagnostics.LogStorage.Policy.of(current.logKeepDays, current.logStorageLimitMb)
                              if (!staged.tighterThan(saved)) commit()
                              else {
                                  // Only a tighter setting can delete more: how much is read off the main thread, and a
                                  // read that fails saves without a question, as before
                                  saveChecking = true
                                  val appCtx = ctx.applicationContext
                                  val keep = logKeepDays; val limit = logLimitMb
                                  saveScope.launch {
                                      val bytes = withContext(Dispatchers.IO) {
                                          runCatching { com.openrs.dash.diagnostics.SavedLogs.deletedBySaving(appCtx, keep, limit) }.getOrDefault(0L)
                                      }
                                      saveChecking = false
                                      if (bytes > 0) saveDeletes = bytes to commit else commit()
                                  }
                              }
                            }
                        }
                    },
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                    contentPadding = ActionPadding,
                    colors = ButtonDefaults.buttonColors(containerColor = accent, contentColor = OnAccent),
                ) {
                    Text("SAVE", Modifier.shrinkToFit(), fontFamily = ShareTechMono, fontWeight = FontWeight.Bold, fontSize = 12.sp,
                        maxLines = 1, softWrap = false)
                }
            }
        }
    }
}

/**
 * CANCEL / RESET / SAVE padding: three buttons share the dialog's width, and Material's 24 dp a side left CANCEL too
 * little room at 360 dp, font 1.3 (#508). 8 dp a side, as the picker chips.
 */
private val ActionPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp)

// ── Navigation affordances ───────────────────────────────────────────────────

@Composable
internal fun AboutStrip(
    expanded: Boolean,
    onToggle: () -> Unit,
    updateChannel: String,
    onChannelChange: (String) -> Unit,
    /** This build's "2.2.7-rc.7 · Build 36 …"; a parameter so tests can draw a fixed or a release build's label (#594). */
    versionLabel: String = com.openrs.dash.update.BuildInfo.settingsLabel,
) {
    val accent = LocalThemeAccent.current
    val label = buildString {
        append("openRS_ v").append(versionLabel)
        append(" · ").append(updateChannel)
    }
    Column(Modifier.fillMaxWidth().instrumentSurface(radius = 10.dp)) {
        Row(
            Modifier.fillMaxWidth()
                .heightIn(min = 48.dp)
                .clickable(onClickLabel = if (expanded) "Hide updates" else "Show updates") { onToggle() }
                .padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            // UPDATES is measured first and keeps its word; the version label wraps in the rest of the row. Unweighted,
            // a debug build's long label took the row and UPDATES stacked one letter per line (#594).
            Text(label, fontSize = 11.sp, color = Frost, fontFamily = ShareTechMono,
                letterSpacing = 0.06.sp, modifier = Modifier.weight(1f).padding(end = 8.dp))
            Text(
                if (expanded) "HIDE" else "UPDATES",
                fontSize = 11.sp, color = actionInk(accent),
                fontFamily = ShareTechMono, fontWeight = FontWeight.Bold,
                letterSpacing = 0.1.sp, maxLines = 1, softWrap = false,
            )
        }
        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically(spring(stiffness = Spring.StiffnessLow)) + fadeIn(),
            exit = shrinkVertically(spring(stiffness = Spring.StiffnessMediumLow)) + fadeOut(),
        ) {
            Column(Modifier.padding(horizontal = 14.dp).padding(bottom = 14.dp)) {
                AppUpdatesSection(
                    updateChannel = updateChannel,
                    onChannelChange = onChannelChange,
                )
            }
        }
    }
}

@Composable
private fun SearchField(value: String, onValueChange: (String) -> Unit) {
    val accent = LocalThemeAccent.current
    Row(
        Modifier.fillMaxWidth()
            .heightIn(min = 48.dp)
            .background(Surf2, RoundedCornerShape(10.dp))
            .border(CardBorder, Brd, RoundedCornerShape(10.dp))
            .padding(start = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("⌕", fontSize = 14.sp, color = Mid, fontFamily = ShareTechMono,
            modifier = Modifier.padding(end = 10.dp))
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = true,
            cursorBrush = SolidColor(accent),
            textStyle = androidx.compose.ui.text.TextStyle(
                color = Frost, fontFamily = ShareTechMono, fontSize = 13.sp,
            ),
            modifier = Modifier.weight(1f).padding(vertical = 12.dp),
            decorationBox = { inner ->
                if (value.isEmpty()) {
                    Text("Search settings…", fontSize = 13.sp, color = Dim,
                        fontFamily = ShareTechMono)
                }
                inner()
            },
        )
        if (value.isNotEmpty()) {
            Box(
                Modifier.size(48.dp).clip(CircleShape).clickable(onClickLabel = "Clear search") { onValueChange("") },
                contentAlignment = Alignment.Center,
            ) {
                Text("✕", fontSize = 14.sp, color = Mid, fontFamily = ShareTechMono)
            }
        } else Spacer(Modifier.width(14.dp))
    }
}

@Composable
private fun CategoryGrid(onSelect: (SettingsCategory) -> Unit) {
    // rc.2: single-column list (owner's-manual feel) replaces the 6-tile grid that
    // the Daylight critique flagged as "Material Design DNA, generic" hierarchy.
    val entries = SettingsCategory.entries.filter {
        it != SettingsCategory.DEVELOPER || com.openrs.dash.demo.DemoMode.AVAILABLE
    }
    var entered by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { entered = true }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        entries.forEachIndexed { idx, cat ->
            Box(pageEntrance(idx, entered, staggerDelayMs = 30)) {
                CategoryRow(cat, onClick = { onSelect(cat) })
            }
        }
    }
}

/** One category: a flat instrument panel — name in ink, contents in Dim, a chevron. */
@Composable
private fun CategoryRow(category: SettingsCategory, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth()
            .instrumentSurface(radius = 10.dp)
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .heightIn(min = 60.dp)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            MonoLabel(category.label, 12.sp, Frost, FontWeight.Bold, letterSpacing = 0.8.sp)
            Text(category.blurb, fontSize = 11.sp, color = Dim, fontFamily = ShareTechMono)
        }
        Text("›", fontSize = 22.sp, color = Mid, fontFamily = ShareTechMono,
            modifier = Modifier.padding(start = 8.dp))
    }
}

/**
 * "‹ Settings › DISPLAY". The category name is its own item of a flow row: where the line has no room for it, the whole
 * name moves to the next line, never split inside the word ("DISPL" / "AY" at font 2.0, #789).
 */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun Breadcrumb(category: SettingsCategory, onBack: () -> Unit) {
    androidx.compose.foundation.layout.FlowRow(
        Modifier.fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClickLabel = "All settings", onClick = onBack)
            .padding(horizontal = 4.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Row(Modifier.align(Alignment.CenterVertically), verticalAlignment = Alignment.CenterVertically) {
            Text("‹", fontSize = 22.sp, color = Mid, fontFamily = ShareTechMono,
                modifier = Modifier.padding(end = 10.dp))
            Text("Settings", fontSize = 12.sp, color = Mid, fontFamily = ShareTechMono,
                letterSpacing = 0.08.sp, softWrap = false)
            Text("  ›  ", fontSize = 12.sp, color = Dim, fontFamily = ShareTechMono, softWrap = false)
        }
        Text(category.label, fontSize = 12.sp, color = Frost, fontFamily = ShareTechMono,
            fontWeight = FontWeight.Bold, letterSpacing = 0.08.sp, softWrap = false,
            modifier = Modifier.align(Alignment.CenterVertically))
    }
}

// ── Reusable settings components ─────────────────────────────────────────────

/** A group of settings: the shared instrument panel with a caption (was a gradient card with an accent bar). */
@Composable
private fun SettingsSection(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxWidth()
            .instrumentSurface(radius = 10.dp)
            .padding(horizontal = 14.dp, vertical = 14.dp),
    ) {
        InstrumentLabel(title, color = Mid)
        Spacer(Modifier.height(10.dp))
        content()
    }
}

/** "?" toggle for a row's help text — 48 dp touch area around a 20 dp mark. */
@Composable
private fun HelpToggle(open: Boolean, onToggle: () -> Unit) {
    val accent = LocalThemeAccent.current
    Box(
        Modifier.size(48.dp).clip(CircleShape)
            .clickable(onClickLabel = if (open) "Hide help" else "Show help", onClick = onToggle),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(20.dp)
                .background(if (open) accent.copy(alpha = pillBgAlpha(0.14f)) else Color.Transparent, CircleShape)
                .border(CardBorder, if (open) accent.copy(alpha = borderAlpha(0.6f)) else Mid, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            // A mark in a fixed 20 dp ring: sized in dp, so it stays inside the ring at any font size (cut at 1.3)
            val d = LocalDensity.current
            Text("?", fontSize = with(d) { 11.dp.toSp() }, lineHeight = with(d) { 24.dp.toSp() },
                color = if (open) actionInk(accent) else Mid,
                fontFamily = ShareTechMono, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun HelpText(help: String, open: Boolean) {
    AnimatedVisibility(
        visible = open,
        enter = expandVertically() + fadeIn(),
        exit = shrinkVertically() + fadeOut(),
    ) {
        Text(
            help, fontSize = 11.sp, color = Mid, fontFamily = ShareTechMono, lineHeight = 15.sp,
            modifier = Modifier.padding(bottom = 6.dp),
        )
    }
}

/**
 * Label (+ help) with its control. [stacked] puts the control on its own full-width line — used for
 * pickers whose options don't fit beside the label on a 360 dp phone.
 */
@Composable
private fun SettingsRow(
    label: String,
    help: String? = null,
    stacked: Boolean = false,
    content: @Composable () -> Unit,
) {
    var helpOpen by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                Text(label, fontSize = 13.sp, color = Frost, fontFamily = ShareTechMono,
                    modifier = Modifier.weight(1f, fill = false))
                if (help != null) HelpToggle(helpOpen) { helpOpen = !helpOpen }
            }
            if (!stacked) content()
        }
        if (help != null) HelpText(help, helpOpen)
        if (stacked) content()
    }
}

@Composable
private fun SettingsSwitchRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    help: String? = null,
) {
    var helpOpen by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                Text(label, fontSize = 13.sp, color = Frost, fontFamily = ShareTechMono,
                    modifier = Modifier.weight(1f, fill = false))
                if (help != null) HelpToggle(helpOpen) { helpOpen = !helpOpen }
            }
            Switch(
                checked = checked,
                onCheckedChange = onCheckedChange,
                colors = SwitchDefaults.colors(
                    checkedThumbColor    = OnAccent,
                    checkedTrackColor    = LocalThemeAccent.current,
                    checkedBorderColor   = LocalThemeAccent.current,
                    uncheckedThumbColor  = Mid,
                    uncheckedTrackColor  = Surf3,
                    uncheckedBorderColor = Mid.copy(alpha = 0.6f),
                ),
            )
        }
        if (help != null) HelpText(help, helpOpen)
    }
}

/**
 * Option picker (Settings, PERF knock scope): the selected option is an accent tint with its label in [actionInk] (dark on
 * DAY) — the chip style used across the app — instead of a solid fill. Every option is at least a [minTarget] chip
 * (44 dp tall on PERF; 48 × 48 dp in Settings) in a control 4 dp taller. [fill] spreads the options across the row
 * (stacked rows; see [FillRow]).
 *
 * A screen reader hears each option as a radio button with its selected state (#504). The picker is its own selectable
 * group unless [group] is false, for a set split over several pickers whose caller marks the group (Region, Economy).
 * [descriptions] gives an option a spoken name in place of its short label (the region names).
 */
@Composable
fun SegmentedPicker(
    options: List<String>,
    selected: String,
    onSelect: (String) -> Unit,
    fill: Boolean = false,
    minTarget: androidx.compose.ui.unit.Dp = 44.dp,
    descriptions: Map<String, String> = emptyMap(),
    group: Boolean = true,
    /** false: no option can be chosen, and a screen reader hears each as disabled (GARAGE's start-stop tile). */
    enabled: Boolean = true,
    /** Test tags by option. */
    tags: Map<String, String> = emptyMap(),
) {
    val accent = LocalThemeAccent.current
    val haptic = LocalHapticFeedback.current
    val frame = Modifier
        .then(if (fill) Modifier.fillMaxWidth() else Modifier)
        .then(if (group) Modifier.selectableGroup() else Modifier)
        .background(Surf2, RoundedCornerShape(8.dp))
        .border(CardBorder, Brd, RoundedCornerShape(8.dp))
        .padding(2.dp)
    val chips: @Composable () -> Unit = {
        options.forEach { option ->
            val isSelected = option == selected
            val bgColor by animateColorAsState(
                targetValue = if (isSelected) accent.copy(alpha = pillBgAlpha(0.16f)) else Color.Transparent,
                animationSpec = tween(250), label = "segBg",
            )
            val borderColor by animateColorAsState(
                targetValue = if (isSelected) accent.copy(alpha = borderAlpha(0.6f)) else Color.Transparent,
                animationSpec = tween(250), label = "segBrd",
            )
            val spoken = descriptions[option]
            Box(
                Modifier
                    .defaultMinSize(minWidth = if (minTarget >= 48.dp) minTarget else Dp.Unspecified, minHeight = minTarget)
                    .clip(RoundedCornerShape(6.dp))
                    .background(bgColor, RoundedCornerShape(6.dp))
                    .border(CardBorder, borderColor, RoundedCornerShape(6.dp))
                    .selectable(selected = isSelected, enabled = enabled, role = Role.RadioButton) {
                        haptic.performHapticFeedback(HapticFeedbackType.Confirm); onSelect(option)
                    }
                    .then(if (spoken != null) Modifier.semantics { contentDescription = spoken } else Modifier)
                    .then(tags[option]?.let { Modifier.testTag(it) } ?: Modifier)
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                // Wraps (centred) rather than clipping — "MeatPi USB (C3)" must keep its model code.
                Text(
                    option,
                    fontSize = 12.sp,
                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                    fontFamily = ShareTechMono,
                    color = when { isSelected -> actionInk(accent); enabled -> Mid; else -> Dim.copy(alpha = .7f) },
                    textAlign = TextAlign.Center,
                    lineHeight = 15.sp,
                )
            }
        }
    }
    if (fill) FillRow(frame, gap = 2.dp, content = chips)
    else Row(frame, horizontalArrangement = Arrangement.spacedBy(2.dp)) { chips() }
}

/**
 * A full-width picker row: equal widths when every option fits in an equal share, as before. When one does not (the edge
 * glow's "Progressive" at 360 dp, #507), each option gets its own one-line width plus an equal share of what is left, so
 * a long option keeps one line beside short ones. Options that cannot all fit on one line even so share equally and wrap.
 */
@Composable
private fun FillRow(modifier: Modifier, gap: Dp, content: @Composable () -> Unit) =
    Layout(content, modifier) { measurables, constraints ->
        val gapPx = gap.roundToPx()
        val n = measurables.size
        val avail = (constraints.maxWidth - gapPx * (n - 1)).coerceAtLeast(0)
        // JetBrains Mono's bold and regular share one advance width, so selecting an option never moves the others
        val natural = measurables.map { it.maxIntrinsicWidth(Constraints.Infinity) }
        val even = avail / n
        val widths = if (natural.all { it <= even } || natural.sum() > avail) {
            List(n) { even + if (it < avail % n) 1 else 0 }
        } else {
            val spare = avail - natural.sum()
            natural.mapIndexed { i, w -> w + spare / n + if (i < spare % n) 1 else 0 }
        }
        val placeables = measurables.mapIndexed { i, m ->
            m.measure(Constraints(minWidth = widths[i], maxWidth = widths[i], maxHeight = constraints.maxHeight))
        }
        val h = (placeables.maxOfOrNull { it.height } ?: 0).coerceIn(constraints.minHeight, constraints.maxHeight)
        layout(constraints.maxWidth, h) {
            var x = 0
            placeables.forEach { it.place(x, 0); x += it.width + gapPx }
        }
    }

/** Settings' picker — the shared [SegmentedPicker], every option a 48 dp touch target (PERF keeps its 44 dp chips). */
@Composable
private fun SettingsPicker(
    options: List<String>,
    selected: String,
    onSelect: (String) -> Unit,
    fill: Boolean = false,
    descriptions: Map<String, String> = emptyMap(),
    group: Boolean = true,
) = SegmentedPicker(options, selected, onSelect, fill, minTarget = 48.dp, descriptions = descriptions, group = group)


/**
 * Settings → UNITS (#464): the Region picker (two rows of three short names) and the eleven unit pickers. [units] is
 * the staged set; [onStage] stages a new one (a region stages all eleven; Custom changes nothing by itself). Rows whose
 * options don't fit beside the label at 360 dp are stacked (`UnitsFitTest` holds every label and option to one line).
 */
@Composable
internal fun UnitsSection(units: UnitSet, onStage: (UnitSet) -> Unit) {
    SettingsSection("UNITS") {
        val stagedRegion = Region.of(units)
        SettingsRow(
            "Region",
            stacked = true,
            help = "A region sets every unit below. Changing any unit by hand makes it Custom. " +
                "Display only: drives and exports keep their units.",
        ) {
            // One selectable group over both lines, so a screen reader counts the six regions as one choice (#504)
            Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Region.entries.chunked(3).forEach { row ->
                    SettingsPicker(
                        options = row.map { it.label },
                        selected = stagedRegion.label,
                        onSelect = { label -> Region.entries.first { it.label == label }.units?.let(onStage) },
                        fill = true,
                        descriptions = row.mapNotNull { r -> r.spokenName?.let { r.label to it } }.toMap(),
                        group = false,
                    )
                }
            }
        }
        Spacer(Modifier.height(4.dp))
        for (row in UNIT_ROWS) {
            UnitRow(row.label, row.options, row.get(units), stacked = row.stacked) { onStage(row.set(units, it)) }
        }
    }
}

/**
 * What a screen reader says for a region's short name on the Region picker (#504): TalkBack spells "EU" or "CA" letter
 * by letter. Null where the label reads as it is (Custom).
 */
internal val Region.spokenName: String?
    get() = when (this) {
        Region.EUROPE -> "Europe and international"
        Region.UK -> "United Kingdom"
        Region.US -> "United States"
        Region.CANADA -> "Canada"
        Region.AUS_NZ -> "Australia and New Zealand"
        Region.CUSTOM -> null
    }

/** One row of Settings → UNITS: its label, options, whether it stacks at 360 dp, and its unit in a [UnitSet]. */
internal class UnitRowSpec(
    val label: String,
    val options: List<Pair<String, String>>,
    val stacked: Boolean,
    val get: (UnitSet) -> String,
    val set: (UnitSet, String) -> UnitSet,
)

internal val UNIT_ROWS = listOf(
    UnitRowSpec("Speed & distance", UnitText.SPEED, false, { it.speed }) { u, v -> u.copy(speed = v) },
    UnitRowSpec("Temperature", UnitText.TEMP, false, { it.temp }) { u, v -> u.copy(temp = v) },
    UnitRowSpec("Boost", UnitText.BOOST, false, { it.boost }) { u, v -> u.copy(boost = v) },
    UnitRowSpec("Tyres", UnitText.TYRE, false, { it.tyre }) { u, v -> u.copy(tyre = v) },
    UnitRowSpec("Engine pressures", UnitText.ENGINE, true, { it.engine }) { u, v -> u.copy(engine = v) },
    UnitRowSpec("Air pressure", UnitText.AIR, true, { it.air }) { u, v -> u.copy(air = v) },
    UnitRowSpec("Altitude", UnitText.ALTITUDE, false, { it.altitude }) { u, v -> u.copy(altitude = v) },
    UnitRowSpec("Fuel volume", UnitText.FUEL, true, { it.fuel }) { u, v -> u.copy(fuel = v) },
    UnitRowSpec("Economy", UnitText.ECONOMY, true, { it.economy }) { u, v -> u.copy(economy = v) },
    UnitRowSpec("Torque", UnitText.TORQUE, false, { it.torque }) { u, v -> u.copy(torque = v) },
    UnitRowSpec("Mixture", UnitText.MIXTURE, false, { it.mixture }) { u, v -> u.copy(mixture = v) },
)

/** One unit setting (#464): [options] are (stored id, label) pairs from [UnitText]; [onSelect] gets the id. */
@Composable
private fun UnitRow(
    label: String,
    options: List<Pair<String, String>>,
    selectedId: String,
    stacked: Boolean = false,
    onSelect: (String) -> Unit,
) {
    val selected = options.firstOrNull { it.first == selectedId }?.second ?: ""
    val pick: (String) -> Unit = { shown -> options.firstOrNull { it.second == shown }?.first?.let(onSelect) }
    SettingsRow(label, stacked = stacked) {
        if (stacked && options.size > 3) {
            // Four options (Economy) go two to a row, so "L/100 km" and "MPG (UK)" keep one line at 360 dp
            Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                options.chunked(2).forEach { row ->
                    SettingsPicker(options = row.map { it.second }, selected = selected, onSelect = pick, fill = true,
                        group = false)
                }
            }
        } else {
            SettingsPicker(options = options.map { it.second }, selected = selected, onSelect = pick, fill = stacked)
        }
    }
}

/**
 * Settings → DIAGNOSTICS → "Data & logs" (#767): the two limits (staged like every other setting; SAVE applies them),
 * what the saved logs take now, and "Clear saved logs", which asks first and then acts at once (it is not a setting).
 * The words are [LogSettingsText]'s. The usage is read off the main thread, again after a clear.
 */
@Composable
private fun DataAndLogsSection(keepDays: Int, onKeepDays: (Int) -> Unit, limitMb: Int, onLimitMb: (Int) -> Unit) {
    val ctx = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var usedBytes by remember { mutableStateOf<Long?>(null) }
    var asking by remember { mutableStateOf(false) }
    var clearing by remember { mutableStateOf(false) }
    var cleared by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        usedBytes = withContext(Dispatchers.IO) { runCatching { com.openrs.dash.diagnostics.SavedLogs.usage(ctx).total }.getOrNull() }
    }
    SettingsSection(LogSettingsText.SECTION) {
        SettingsRow(label = LogSettingsText.KEEP, stacked = true, help = LogSettingsText.KEEP_HELP) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.selectableGroup()) {
                // Two to a row: four "N days" options in one row wrap at a large system font on a 360 dp phone
                val days = AppSettings.LOG_KEEP_DAYS_OPTIONS
                (days.filter { it > 0 }.chunked(2) + listOf(days.filter { it <= 0 })).forEach { row ->
                    SettingsPicker(
                        options = row.map(LogSettingsText::keepLabel),
                        selected = LogSettingsText.keepLabel(keepDays),
                        onSelect = { onKeepDays(LogSettingsText.keepDays(it)) },
                        fill = true, group = false,
                    )
                }
            }
        }
        SettingsRow(label = LogSettingsText.LIMIT, stacked = true, help = LogSettingsText.LIMIT_HELP) {
            SettingsPicker(
                options = AppSettings.LOG_STORAGE_LIMIT_MB_OPTIONS.map(LogSettingsText::limitLabel),
                selected = LogSettingsText.limitLabel(limitMb),
                onSelect = { onLimitMb(LogSettingsText.limitMb(it)) },
                fill = true,
            )
        }
        // Each text stands apart: line on line, the question read as the note's last sentence
        Spacer(Modifier.height(8.dp))
        usedBytes?.let { used -> LogUsage(used, limitMb); Spacer(Modifier.height(10.dp)) }
        SettingsNote(LogSettingsText.COVERS)
        Spacer(Modifier.height(12.dp))
        if (!asking) {
            SettingsAction(LogSettingsText.CLEAR, Modifier.fillMaxWidth(), tone = ActionTone.DESTRUCTIVE, enabled = !clearing) {
                asking = true; cleared = false
            }
            if (cleared) { Spacer(Modifier.height(6.dp)); SettingsNote(LogSettingsText.CLEARED) }
        } else {
            // The question in the ink of a setting's label, not a note's: it is what the two buttons answer
            Text(LogSettingsText.CLEAR_CONFIRM, fontSize = 12.sp, color = Frost, fontFamily = ShareTechMono, lineHeight = 16.sp)
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SettingsAction(LogSettingsText.CLEAR_NO, Modifier.weight(1f), tone = ActionTone.NEUTRAL) { asking = false }
                SettingsAction(LogSettingsText.CLEAR_YES, Modifier.weight(1f), tone = ActionTone.DESTRUCTIVE) {
                    asking = false; clearing = true
                    scope.launch {
                        usedBytes = withContext(Dispatchers.IO) {
                            runCatching {
                                com.openrs.dash.diagnostics.SavedLogs.clear(ctx)
                                com.openrs.dash.diagnostics.SavedLogs.usage(ctx).total
                            }.getOrNull()
                        }
                        clearing = false; cleared = usedBytes != null
                    }
                }
            }
        }
    }
}

/**
 * How full the storage limit is (#767, the owner's ask and form): a label, then what the saved logs take, the limit
 * and the per cent on the same line, and a slim bar under them on a dark track, with no frame. The bar and the per
 * cent take the paint accent, amber from [LogSettingsText.WARN_FROM_PCT] and the critical colour from
 * [LogSettingsText.CRIT_FROM_PCT], which a staged limit shows before SAVE. A large font puts the figures under the
 * label. The bar says the same as the words: it is the progress the screen reader announces.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LogUsage(usedBytes: Long, limitMb: Int) {
    val ink = when (LogSettingsText.level(usedBytes, limitMb)) {
        Level.CRIT -> Orange
        Level.WARN -> Warn
        else -> LocalThemeAccent.current
    }
    val alert = LogSettingsText.level(usedBytes, limitMb).isAlert
    val fraction = LogSettingsText.fraction(usedBytes, limitMb)
    Column(Modifier.fillMaxWidth()) {
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(LogSettingsText.USAGE, fontSize = 13.sp, color = Frost, fontFamily = ShareTechMono, lineHeight = 17.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(LogSettingsText.usedOf(usedBytes, limitMb), fontSize = 12.sp, color = Mid, fontFamily = ShareTechMono, lineHeight = 17.sp)
                Text(LogSettingsText.percent(usedBytes, limitMb), fontSize = 12.sp, color = if (alert) textColor(ink) else Frost,
                    fontFamily = ShareTechMono, fontWeight = if (alert) FontWeight.Bold else FontWeight.Medium, lineHeight = 17.sp, maxLines = 1, softWrap = false)
            }
        }
        Spacer(Modifier.height(8.dp))
        Box(
            Modifier.fillMaxWidth().height(5.dp).background(Brd, RoundedCornerShape(3.dp))
                .semantics { progressBarRangeInfo = ProgressBarRangeInfo(fraction, 0f..1f) }
        ) {
            // A little use still shows: the fill is never narrower than it is tall
            if (usedBytes > 0) Box(Modifier.widthIn(min = 5.dp).fillMaxWidth(fraction).height(5.dp).background(ink, RoundedCornerShape(3.dp)))
        }
    }
}

/**
 * Asks before SAVE stores a "Keep logs for" or "Storage limit" that deletes saved logs now (#767, the owner's decision),
 * in the form of TRIP's delete question: only DELETE calls [onConfirm]; CANCEL, Back and a tap outside call [onDismiss]
 * and nothing is saved.
 */
@Composable
private fun SaveDeletesLogsDialog(bytes: Long, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Surf,
        title = { UIText(LogSettingsText.SAVE_DELETES_TITLE, 16.sp, Frost, FontWeight.Bold) },
        text = { MonoLabel(LogSettingsText.saveDeletes(bytes), 11.sp, Mid) },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) {
                MonoLabel(LogSettingsText.SAVE_DELETES_NO, 12.sp, Mid, FontWeight.Bold, 0.5.sp)
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm, modifier = Modifier.heightIn(min = 48.dp)) {
                MonoLabel(LogSettingsText.SAVE_DELETES_YES, 12.sp, Orange, FontWeight.Bold, 0.5.sp)
            }
        },
    )
}

/** Explanatory text under a setting — one size and colour for every note (were 9–10 sp). */
@Composable
private fun SettingsNote(text: String) =
    Text(text, fontSize = 11.sp, color = Dim, fontFamily = ShareTechMono, lineHeight = 15.sp)

private enum class ActionTone { ACCENT, NEUTRAL, DESTRUCTIVE }

/**
 * Full-width settings action: 48 dp, label in [actionInk] on the accent tint. DESTRUCTIVE (forget, stop,
 * exit demo) keeps the orange outline TRIP uses for STOP; NEUTRAL is for unavailable / in-progress states.
 * Status colours (green / orange) no longer stand in for "go" — start / install / grant read as actions.
 */
@Composable
private fun SettingsAction(
    text: String,
    modifier: Modifier = Modifier,
    tone: ActionTone = ActionTone.ACCENT,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val accent = LocalThemeAccent.current
    val shape = RoundedCornerShape(10.dp)
    val (bg, edge, ink) = when {
        !enabled -> Triple(Surf2, Brd, Dim)
        tone == ActionTone.DESTRUCTIVE -> Triple(Orange.copy(alpha = pillBgAlpha(0.08f)), Orange.copy(alpha = borderAlpha(0.45f)), Orange)
        tone == ActionTone.NEUTRAL -> Triple(Surf2, Brd, Mid)
        else -> Triple(accent.copy(alpha = pillBgAlpha(0.12f)), accent.copy(alpha = borderAlpha(0.45f)), actionInk(accent))
    }
    Box(
        modifier
            .heightIn(min = 48.dp)
            .background(bg, shape)
            .border(CardBorder, edge, shape)
            .clip(shape)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, fontSize = 11.sp, color = ink, fontFamily = ShareTechMono,
            fontWeight = FontWeight.Bold, letterSpacing = 0.1.sp, textAlign = TextAlign.Center)
    }
}

/** A row that opens something (custom dashboard, Sapphire): title, one line of detail, the action on the right. */
@Composable
private fun SettingsLinkRow(title: String, detail: String, action: String, onClick: () -> Unit) {
    val accent = LocalThemeAccent.current
    Row(
        Modifier.fillMaxWidth()
            .instrumentSurface(radius = 10.dp)
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .heightIn(min = 60.dp)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(title, fontSize = 13.sp, color = Frost, fontFamily = ShareTechMono, fontWeight = FontWeight.Bold)
            Text(detail, fontSize = 11.sp, color = Dim, fontFamily = ShareTechMono)
        }
        Text(action, fontSize = 11.sp, color = actionInk(accent), fontFamily = ShareTechMono,
            fontWeight = FontWeight.Bold, letterSpacing = 0.1.sp, modifier = Modifier.padding(start = 8.dp))
    }
}

// ── App Updates section ──────────────────────────────────────────────────────

@Composable
private fun AppUpdatesSection(
    updateChannel: String,
    onChannelChange: (String) -> Unit,
) {
    val ctx = LocalContext.current
    val accent = LocalThemeAccent.current
    val scope = rememberCoroutineScope()
    val updateState by UpdateManager.state.collectAsState()

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        // ── Channel picker ──────────────────────────────────────────────
        SettingsRow(
            label = "Update channel",
            stacked = true,
            help = if (updateChannel == "beta") "Includes nightly and pre-release builds from GitHub"
                   else "Only stable releases from GitHub",
        ) {
            SettingsPicker(
                options = listOf("stable", "beta"),
                selected = updateChannel,
                onSelect = onChannelChange,
                fill = true,
            )
        }

        // ── Check for updates button ────────────────────────────────────
        SettingsAction("CHECK FOR UPDATES", Modifier.fillMaxWidth(), enabled = updateState !is UpdateState.Checking) {
            scope.launch { UpdateManager.checkForUpdate(ctx, updateChannel) }
        }

        // ── Status display ──────────────────────────────────────────────
        when (val state = updateState) {
            is UpdateState.Idle -> {}
            is UpdateState.Checking -> {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        color = accent, strokeWidth = 2.dp,
                    )
                    Text("Checking for updates…", fontSize = 11.sp, color = Mid, fontFamily = ShareTechMono)
                }
            }
            is UpdateState.Available -> {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "v${state.version.displayName} available" +
                            if (state.isPrerelease) "  (pre-release)" else "",
                        fontSize = 13.sp, color = Frost, fontFamily = ShareTechMono,
                        fontWeight = FontWeight.Bold,
                    )
                    if (state.fileSizeBytes > 0) {
                        SettingsNote("%.1f MB".format(state.fileSizeBytes / 1_048_576.0))
                    }
                    if (state.releaseNotes.isNotEmpty()) {
                        Text(
                            state.releaseNotes.take(300) +
                                if (state.releaseNotes.length > 300) "..." else "",
                            fontSize = 11.sp, color = Mid, fontFamily = ShareTechMono,
                            lineHeight = 15.sp,
                        )
                    }

                    val canInstall = ctx.packageManager.canRequestPackageInstalls()
                    if (!canInstall) {
                        // A step to take, not a fault — the note is neutral and the button is the action.
                        SettingsNote("Allow app installs from openRS_ in system settings to continue")
                        SettingsAction("OPEN INSTALL SETTINGS", Modifier.fillMaxWidth()) {
                            ctx.startActivity(
                                Intent(
                                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                    "package:${ctx.packageName}".toUri(),
                                ),
                            )
                        }
                    } else {
                        SettingsAction("DOWNLOAD", Modifier.fillMaxWidth()) {
                            scope.launch { UpdateManager.downloadUpdate(ctx, state.downloadUrl) }
                        }
                    }
                }
            }
            is UpdateState.Downloading -> {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (state.progress >= 0) {
                        LinearProgressIndicator(
                            progress = { state.progress },
                            modifier = Modifier.fillMaxWidth().height(4.dp),
                            color = accent, trackColor = Brd,
                        )
                        Text(
                            "Downloading... ${(state.progress * 100).toInt()}%  " +
                                "(%.1f / %.1f MB)".format(
                                    state.bytesDownloaded / 1_048_576.0,
                                    state.totalBytes / 1_048_576.0,
                                ),
                            fontSize = 11.sp, color = Mid, fontFamily = ShareTechMono,
                        )
                    } else {
                        LinearProgressIndicator(
                            modifier = Modifier.fillMaxWidth().height(4.dp),
                            color = accent, trackColor = Brd,
                        )
                        Text(
                            "Downloading... %.1f MB".format(state.bytesDownloaded / 1_048_576.0),
                            fontSize = 11.sp, color = Mid, fontFamily = ShareTechMono,
                        )
                    }
                }
            }
            is UpdateState.ReadyToInstall -> {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Download complete", fontSize = 12.sp, color = Frost, fontFamily = ShareTechMono,
                        fontWeight = FontWeight.Bold)
                    SettingsAction("INSTALL", Modifier.fillMaxWidth()) { UpdateManager.installApk(ctx, state.apkFile) }
                }
            }
            is UpdateState.Error -> {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(state.message, fontSize = 11.sp, color = Orange, fontFamily = ShareTechMono)
                    SettingsNote("Tap CHECK FOR UPDATES to retry")
                }
            }
        }
    }
}

@Composable
private fun outlinedFieldColors(): TextFieldColors {
    val a = LocalThemeAccent.current
    return OutlinedTextFieldDefaults.colors(
        focusedBorderColor    = a,
        unfocusedBorderColor  = Brd,
        focusedLabelColor     = a,
        unfocusedLabelColor   = Dim,
        cursorColor           = a,
        focusedTextColor      = Frost,
        unfocusedTextColor    = Frost,
    )
}


// ── Thermal profile editor ──────────────────────────────────────────────────

/** What an unset RDU / AWD clutch warm-up minimum reads as in the editor (#803). */
private const val NO_MINIMUM = "none"

private fun thermalCells(p: ThermalProfile, unit: String): Map<String, ThermalCell> =
    ThermalProfile.FIELDS.associate { it.key to ThermalCell.of(it.get(p), unit) }

/** Builds the profile from validated cells (callers check [validateThermalProfile] first). */
private fun thermalProfileFrom(cells: Map<String, ThermalCell>): ThermalProfile =
    ThermalProfile.FIELDS.fold(ThermalProfile.STREET) { p, f -> f.set(p, cells.getValue(f.key).resolvedC ?: f.get(p)) }

/**
 * One block per sensor: name, then warm-up / warning / critical side by side (read-only for built-ins). The RDU and
 * AWD clutch warm-up cells come from [mins]: empty = no minimum (#803).
 */
@Composable
private fun ThermalProfileTable(
    cells: Map<String, ThermalCell>, mins: Map<String, OptionalLimitCell>, editable: Boolean,
    errors: Map<String, String>, onEdit: (String, String) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        ThermalRow.entries.forEach { row ->
            val fields = ThermalProfile.FIELDS.filter { it.row == row }
            val optionalMin = ThermalProfile.OPTIONAL_MINS.firstOrNull { it.row == row }
            Column {
                Text(row.label, fontSize = 13.sp, color = Frost, fontFamily = ShareTechMono, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(4.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ThermalKind.entries.forEach { kind ->
                        val f = fields.firstOrNull { it.kind == kind }
                        val optional = optionalMin?.takeIf { kind == ThermalKind.MIN }?.let { mins[it.key] }
                        Column(Modifier.weight(1f)) {
                            val key = f?.key ?: optionalMin?.key?.takeIf { optional != null } ?: return@Column
                            val text = if (f != null) cells.getValue(key).text else optional!!.text
                            InstrumentMeta(kind.label)
                            if (editable) {
                                OutlinedTextField(
                                    value = text, onValueChange = { onEdit(key, it) },
                                    singleLine = true, isError = key in errors,
                                    placeholder = if (optional == null) null else {
                                        { Text(NO_MINIMUM, fontSize = 13.sp, color = Dim, fontFamily = ShareTechMono) }
                                    },
                                    modifier = Modifier.fillMaxWidth().semantics { contentDescription = "${row.label} ${kind.label}" },
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                                    colors = outlinedFieldColors(),
                                    textStyle = androidx.compose.ui.text.TextStyle(fontFamily = ShareTechMono, fontSize = 14.sp, color = Frost),
                                )
                            } else {
                                Text(text.ifBlank { NO_MINIMUM }, fontSize = 15.sp, color = if (text.isBlank()) Dim else Frost,
                                    fontFamily = ShareTechMono, modifier = Modifier.heightIn(min = 32.dp).padding(top = 6.dp))
                            }
                        }
                    }
                }
                val shownErrors = fields.mapNotNull { errors[it.key]?.let { e -> "${it.kind.label}: $e" } } +
                    listOfNotNull(optionalMin?.let { errors[it.key] }?.let { e -> "${ThermalKind.MIN.label}: $e" })
                shownErrors.forEach {
                    Text(it, fontSize = 11.sp, color = textColor(Orange), fontFamily = ShareTechMono, lineHeight = 15.sp,
                        modifier = Modifier.padding(top = 3.dp))
                }
            }
        }
    }
}


/** The optional limits: one block per [ExtraTemp], warning and critical side by side; empty = no limit (#781). */
@Composable
private fun ExtraLimitsTable(
    cells: Map<String, OptionalLimitCell>, editable: Boolean, errors: Map<String, String>, onEdit: (String, String) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        ExtraTemp.entries.forEach { t ->
            val keys = listOf(ThermalKind.WARN to t.warnKey, ThermalKind.CRIT to t.critKey)
            Column {
                Text(t.label, fontSize = 13.sp, color = Frost, fontFamily = ShareTechMono, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(4.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    keys.forEach { (kind, key) ->
                        val cell = cells.getValue(key)
                        Column(Modifier.weight(1f)) {
                            InstrumentMeta(kind.label)
                            if (editable) {
                                OutlinedTextField(
                                    value = cell.text, onValueChange = { onEdit(key, it) },
                                    singleLine = true, isError = key in errors,
                                    placeholder = { Text("no limit", fontSize = 13.sp, color = Dim, fontFamily = ShareTechMono) },
                                    modifier = Modifier.fillMaxWidth().semantics { contentDescription = "${t.label} ${kind.label}" },
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                                    colors = outlinedFieldColors(),
                                    textStyle = androidx.compose.ui.text.TextStyle(fontFamily = ShareTechMono, fontSize = 14.sp, color = Frost),
                                )
                            } else {
                                Text(cell.text.ifBlank { "no limit" }, fontSize = 15.sp,
                                    color = if (cell.blank) Dim else Frost, fontFamily = ShareTechMono,
                                    modifier = Modifier.heightIn(min = 32.dp).padding(top = 6.dp))
                            }
                        }
                    }
                    Spacer(Modifier.weight(1f))   // lines the two columns up with the warm-up / warning / critical table
                }
                keys.mapNotNull { (kind, key) -> errors[key]?.let { e -> "${kind.label}: $e" } }.forEach {
                    Text(it, fontSize = 11.sp, color = textColor(Orange), fontFamily = ShareTechMono, lineHeight = 15.sp,
                        modifier = Modifier.padding(top = 3.dp))
                }
            }
        }
    }
}

/** ABOUT: the concept sheet's launch artwork (wide car + telemetry trace, its own wordmark) with the tagline. */
@Composable
private fun AboutArtCard() {
    val shape = RoundedCornerShape(10.dp)
    Column(Modifier.fillMaxWidth().instrumentSurface(radius = 10.dp).clip(shape)) {
        androidx.compose.foundation.Image(
            androidx.compose.ui.graphics.ImageBitmap.imageResource(R.drawable.rs_launch_art),
            contentDescription = "openRS_ — Focus RS on a track with a telemetry trace",
            modifier = Modifier.fillMaxWidth().aspectRatio(492f / 226f),
            contentScale = androidx.compose.ui.layout.ContentScale.Crop,
            filterQuality = androidx.compose.ui.graphics.FilterQuality.High,
        )
        Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
            Text("Built for the car Ford should have given us an app for.", fontSize = 12.sp, color = Frost,
                fontFamily = androidx.compose.ui.text.font.FontFamily.SansSerif, lineHeight = 16.sp)
            Spacer(Modifier.height(4.dp))
            Text("Open-source telemetry for the Focus RS MK3.", fontSize = 11.sp, color = Dim, fontFamily = ShareTechMono)
        }
    }
}

/**
 * Settings, Connection method: the help under the picker. It does not say Wi-Fi keeps mobile data off: that depends on
 * the phone and its settings, and the app does not decide it (#752; `.claude/rules/connection-link.md`, "The adapter
 * network (#324)": with mobile data on, Android keeps a validated mobile network as the default).
 */
internal const val CONNECTION_METHOD_HELP = "Both adapters support both transports. Bluetooth lets the phone " +
    "stay on normal WiFi for internet."
