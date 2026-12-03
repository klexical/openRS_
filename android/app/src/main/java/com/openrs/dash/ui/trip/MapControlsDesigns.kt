package com.openrs.dash.ui.trip

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.indication
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.maps.android.compose.MapType
import com.openrs.dash.ui.*

/**
 * PROTOTYPE (UI review item 22): three candidate layouts of TRIP's map controls, drawn from real code for the owner to
 * pick from. 0 = today's controls. Not a shipped setting: the chosen design replaces today's and this switch goes.
 */
internal var tripMapDesign = 0
/** PROTOTYPE: the design's picker (sheet / menu) starts open, for its picture. */
internal var tripMapPickerOpen = false
/** PROTOTYPE: the trip stats on the map. 0 = today's card, 1 = in the REC chip, 2 = a short card, 3 = a strip. */
internal var tripStatsDesign = 0
/** PROTOTYPE: design 1 keeps SET S/F on the map (beside NOTE and MARK) instead of in the VIEW sheet. */
internal var tripSfOnMap = false

internal val TRIP_STRIP_HEIGHT = 40.dp

/** Stats design 3: the trip's figures as one captioned strip along the map's bottom edge. */
@Composable
internal fun TripStrip(cells: List<Pair<String, String>>, gpsColor: Color?, modifier: Modifier = Modifier) {
    CompositionLocalProvider(androidx.compose.material3.LocalTextStyle provides
        androidx.compose.material3.LocalTextStyle.current.copy(lineHeight = MAP_OVERLAY_LINE_HEIGHT)) {
    Column(modifier.fillMaxWidth().background(Surf.copy(alpha = 0.92f))) {
        HorizontalDivider(color = Brd, thickness = Tokens.CardBorder)
        Row(Modifier.fillMaxWidth().height(TRIP_STRIP_HEIGHT).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            cells.forEach { (caption, value) ->
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    MonoLabel(caption, 8.sp, Dim, letterSpacing = 0.5.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (caption == "GPS" && gpsColor != null) Box(Modifier.size(5.dp).clip(CircleShape).background(gpsColor))
                        MonoText(value, 12.sp, Frost, FontWeight.Bold)
                    }
                }
            }
        }
    }
}
    }

/** Everything a design's controls read and do; built once in TripPage from the same state today's controls use. */
internal class MapUi(
    val colorMode: ColorMode,
    val onColor: (ColorMode) -> Unit,
    val mapType: MapType,
    val onMapType: (MapType) -> Unit,
    val onZoomIn: () -> Unit,
    val onZoomOut: () -> Unit,
    val onLocate: (() -> Unit)?,
    val recording: Boolean,
    val sfSet: Boolean,
    val onSf: () -> Unit,
    val onMark: () -> Unit,
    val onNote: () -> Unit,
    val hasRoute: Boolean,
    /** The selected mode's legend title as today's legend builds it ("SPD mph", "TIP psi", "TEMP · MAP N/R"). */
    val legendTitle: String,
    val prefs: UserPrefs,
)

/** PROTOTYPE wording, every string here needs the owner's OK before it ships. */
internal fun ColorMode.fullName(): String = when (this) {
    ColorMode.SPEED -> "SPEED"
    ColorMode.DRIVE_MODE -> "DRIVE MODE"
    ColorMode.BOOST -> "BOOST"
    ColorMode.THROTTLE -> "THROTTLE"
    ColorMode.LATERAL_G -> "LATERAL G"
    ColorMode.OIL_TEMP -> "OIL TEMP"
    ColorMode.AXLE_DELTA -> "F/R Δ"
    ColorMode.DYNAMICS -> "BRAKE"
}

private fun MapType.fullName(): String = when (this) {
    MapType.SATELLITE -> "SATELLITE"
    MapType.TERRAIN -> "TERRAIN"
    else -> "MAP"
}
private fun MapType.shortName(): String = when (this) {
    MapType.SATELLITE -> "SAT"
    MapType.TERRAIN -> "TER"
    else -> "MAP"
}
private val MAP_TYPES = listOf(MapType.NORMAL, MapType.SATELLITE, MapType.TERRAIN)

private fun titleOf(mode: ColorMode, prefs: UserPrefs): String =
    legendUnit(mode, prefs).let { u -> if (u.isEmpty()) mode.fullName() else "${mode.fullName()} $u" }

/** The colour scale of one mode: today's legend dots and labels. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ScaleDots(mode: ColorMode, prefs: UserPrefs, modifier: Modifier = Modifier, labels: Boolean = true) {
    FlowRow(modifier, horizontalArrangement = Arrangement.spacedBy(if (labels) 8.dp else 3.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp), itemVerticalAlignment = Alignment.CenterVertically) {
        colorLegend(mode, prefs).forEach { (label, color) ->
            Row(horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(6.dp).clip(CircleShape).background(color))
                if (labels) MonoLabel(label, 9.sp, Dim)
            }
        }
    }
}

/** A map chip in today's look (40 dp visible in a 48 dp touch area), with an optional second, smaller line. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Chip(
    description: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    primary: Boolean = false,
    minWidth: Dp = 40.dp,
    onLongClick: (() -> Unit)? = null,
    longDescription: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val accent = LocalThemeAccent.current
    val interaction = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    val shape = RoundedCornerShape(6.dp)
    Box(
        modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
            .combinedClickable(interactionSource = interaction, indication = null, onClickLabel = description,
                onLongClickLabel = longDescription, onLongClick = onLongClick, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Column(
            Modifier.sizeIn(minWidth = minWidth, minHeight = 40.dp)
                .clip(shape)
                .background(if (primary) Surf.copy(alpha = 0.92f) else Surf.copy(alpha = 0.85f))
                .border(Tokens.CardBorder, if (primary) accent.copy(alpha = borderAlpha(0.6f)) else Brd, shape)
                .indication(interaction, androidx.compose.material3.ripple())
                .padding(horizontal = 10.dp, vertical = 4.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
            content = content
        )
    }
}

/** The MARK label with what holding it does, on a second, smaller line (the PAUSED chip's pattern). */
@Composable
private fun MarkWithHint() {
    MonoText("⚑ MARK", 11.sp, Frost, FontWeight.Bold)
    MonoText("HOLD: NOTE", 8.sp, Mid, FontWeight.Bold)
}

/** The route colour menu (designs 2 and 3): every mode by its full name with its scale under it; the map type below. */
@Composable
private fun ColourMenu(ui: MapUi, open: Boolean, withMapType: Boolean, onDismiss: () -> Unit) {
    val accent = LocalThemeAccent.current
    DropdownMenu(expanded = open, onDismissRequest = onDismiss, containerColor = Surf2) {
        ColorMode.entries.forEach { mode ->
            val on = mode == ui.colorMode
            DropdownMenuItem(
                text = {
                    Column(Modifier.padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        MonoText(titleOf(mode, ui.prefs), 13.sp, if (on) actionInk(accent) else Frost, FontWeight.Bold)
                        ScaleDots(mode, ui.prefs)
                    }
                },
                leadingIcon = { MonoText(if (on) "✓" else " ", 13.sp, actionInk(accent), FontWeight.Bold,
                    modifier = Modifier.width(14.dp).clearAndSetSemantics {}) },
                onClick = { ui.onColor(mode); onDismiss() },
                modifier = Modifier.heightIn(min = 48.dp)
            )
        }
        if (withMapType) {
            HorizontalDivider(color = Brd)
            MAP_TYPES.forEach { t ->
                val on = t == ui.mapType
                DropdownMenuItem(
                    text = { MonoText(t.fullName(), 13.sp, if (on) actionInk(accent) else Frost, FontWeight.Bold) },
                    leadingIcon = { MonoText(if (on) "✓" else " ", 13.sp, actionInk(accent), FontWeight.Bold,
                        modifier = Modifier.width(14.dp).clearAndSetSemantics {}) },
                    onClick = { ui.onMapType(t); onDismiss() },
                    modifier = Modifier.heightIn(min = 48.dp)
                )
            }
        }
    }
}

// ═══ Design 1: a quiet map. One VIEW button opens a sheet; MARK and NOTE are two plain buttons ═══════════════

/** Design 1, the top-end controls: VIEW (opens the sheet) and locate. */
@Composable
internal fun Design1Controls(ui: MapUi) {
    val accent = LocalThemeAccent.current
    var open by remember { mutableStateOf(tripMapPickerOpen) }
    Column(Modifier.padding(8.dp), horizontalAlignment = Alignment.End) {
        Chip("Map view: route colour and map type", { open = true }, minWidth = 56.dp) {
            MonoText("VIEW", 11.sp, actionInk(accent), FontWeight.Bold)
        }
        ui.onLocate?.let { Chip("Recentre on my location", it) { MonoText("◎", 16.sp, actionInk(accent), FontWeight.Bold) } }
    }
    if (open) Design1Sheet(ui) { open = false }
}

/** Design 1, the bottom-end actions while a drive records: NOTE and MARK, side by side. */
@Composable
internal fun Design1Actions(ui: MapUi, modifier: Modifier = Modifier) {
    if (!ui.recording) return
    val accent = LocalThemeAccent.current
    Row(modifier.padding(8.dp)) {
        if (tripSfOnMap) Chip(if (ui.sfSet) "Clear start/finish line" else "Set start/finish line", ui.onSf, minWidth = 64.dp) {
            MonoText(if (ui.sfSet) "CLEAR S/F" else "SET S/F", 11.sp, if (ui.sfSet) Orange else actionInk(accent), FontWeight.Bold)
        }
        Chip("Add a note", ui.onNote, minWidth = 64.dp) { MonoText("✎ NOTE", 11.sp, Frost, FontWeight.Bold) }
        Chip("Bookmark this spot", ui.onMark, primary = true, minWidth = 88.dp) { MonoText("⚑ MARK", 12.sp, Frost, FontWeight.Bold) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Design1Sheet(ui: MapUi, onDismiss: () -> Unit) {
    val accent = LocalThemeAccent.current
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = Surf,
        shape = RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp),
        dragHandle = {
            Box(Modifier.padding(vertical = 10.dp).height(4.dp).fillMaxWidth(0.12f).clip(RoundedCornerShape(2.dp)).background(Brd))
        }
    ) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = Tokens.PagePad).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            InstrumentLabel("ROUTE COLOUR")
            val big = androidx.compose.ui.platform.LocalDensity.current.fontScale > 1.3f
            ColorMode.entries.chunked(if (big) 2 else 4).forEach { row ->
                SegmentedPicker(
                    options = row.map { it.fullName() },
                    selected = ui.colorMode.fullName(),
                    onSelect = { name -> ui.onColor(ColorMode.entries.first { it.fullName() == name }) },
                    fill = true, minTarget = 48.dp, group = false,
                )
            }
            Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically) {
                MonoText(ui.legendTitle, 11.sp, actionInk(accent), FontWeight.Bold)
                ScaleDots(ui.colorMode, ui.prefs)
            }
            Spacer(Modifier.height(10.dp))
            InstrumentLabel("MAP TYPE")
            MAP_TYPES.chunked(if (big) 2 else 3).forEach { row ->
                SegmentedPicker(
                    options = row.map { it.fullName() },
                    selected = ui.mapType.fullName(),
                    onSelect = { name -> ui.onMapType(MAP_TYPES.first { it.fullName() == name }) },
                    fill = true, minTarget = 48.dp, group = false,
                )
            }
            if (ui.recording && !tripSfOnMap) {
                Spacer(Modifier.height(10.dp))
                InstrumentLabel("LAP TIMER")
                val shape = RoundedCornerShape(8.dp)
                Box(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(shape)
                        .background(Surf3.copy(alpha = 0.6f), shape)
                        .border(Tokens.CardBorder, Brd.copy(alpha = borderAlpha(0.6f)), shape)
                        .clickable { ui.onSf(); onDismiss() }.padding(horizontal = 8.dp, vertical = 6.dp),
                    contentAlignment = Alignment.Center
                ) {
                    MonoText(if (ui.sfSet) "CLEAR START / FINISH LINE" else "SET START / FINISH LINE HERE", 12.sp,
                        if (ui.sfSet) Orange else Mid, FontWeight.Bold, androidx.compose.ui.text.style.TextAlign.Center)
                }
            }
        }
    }
}

// ═══ Design 2: a labelled bar along the map's bottom edge; nothing floats on the map ═════════════════════════

internal val DESIGN2_BAR_HEIGHT = 48.dp

/** Design 2: one bar, one row of labelled cells. The colour cell names the mode, shows its colours, and opens the menu. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun Design2Bar(ui: MapUi, modifier: Modifier = Modifier) {
    val accent = LocalThemeAccent.current
    var open by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { if (tripMapPickerOpen) { kotlinx.coroutines.delay(300); open = true } }
    @Composable fun RowScope.cell(weight: Float, description: String, onClick: () -> Unit, onLongClick: (() -> Unit)? = null,
                                   content: @Composable ColumnScope.() -> Unit) =
        Column(
            Modifier.weight(weight).fillMaxHeight()
                .combinedClickable(onClickLabel = description, onLongClickLabel = if (onLongClick != null) "Add a note" else null,
                    onLongClick = onLongClick, onClick = onClick),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center, content = content,
        )
    @Composable fun divider() = Box(Modifier.width(Tokens.CardBorder).fillMaxHeight().padding(vertical = 10.dp).background(Brd))
    Column(modifier.fillMaxWidth().background(Surf.copy(alpha = 0.92f))) {
        HorizontalDivider(color = Brd, thickness = Tokens.CardBorder)
        Row(Modifier.fillMaxWidth().height(DESIGN2_BAR_HEIGHT), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1.5f).fillMaxHeight()) {
                Row(Modifier.fillMaxSize()) {
                    cell(1f, "Route colour: ${ui.colorMode.spoken}", { open = true }) {
                        MonoText("${ui.colorMode.fullName()} ▾", 11.sp, actionInk(accent), FontWeight.Bold)
                        Spacer(Modifier.height(3.dp))
                        ScaleDots(ui.colorMode, ui.prefs, labels = false)
                    }
                }
                ColourMenu(ui, open, withMapType = false) { open = false }
            }
            divider()
            cell(1f, "Map type: ${ui.mapType.shortName()}", {
                ui.onMapType(MAP_TYPES[(MAP_TYPES.indexOf(ui.mapType) + 1) % MAP_TYPES.size])
            }) { MonoText(ui.mapType.shortName(), 11.sp, Frost, FontWeight.Bold) }
            ui.onLocate?.let {
                divider()
                cell(0.8f, "Recentre on my location", it) { MonoText("◎", 16.sp, actionInk(accent), FontWeight.Bold) }
            }
            if (ui.recording) {
                divider()
                cell(1.2f, if (ui.sfSet) "Clear start/finish line" else "Set start/finish line", ui.onSf) {
                    MonoText(if (ui.sfSet) "CLEAR S/F" else "SET S/F", 11.sp, if (ui.sfSet) Orange else actionInk(accent), FontWeight.Bold)
                }
                divider()
                cell(1.3f, "Bookmark this spot", ui.onMark, onLongClick = ui.onNote) { MarkWithHint() }
            }
        }
    }
}

// ═══ Design 3: the legend is the colour control; one joined rail for zoom and locate ════════════════════════

/** Design 3, the end rail: zoom in, zoom out and locate joined in one card; SET S/F and MARK joined below it. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun Design3Rail(ui: MapUi) {
    val accent = LocalThemeAccent.current
    val shape = RoundedCornerShape(8.dp)
    @Composable fun card(content: @Composable ColumnScope.() -> Unit) = Column(
        Modifier.width(IntrinsicSize.Max).clip(shape).background(Surf.copy(alpha = 0.85f)).border(Tokens.CardBorder, Brd, shape),
        horizontalAlignment = Alignment.CenterHorizontally, content = content)
    @Composable fun cell(description: String, onClick: () -> Unit, onLongClick: (() -> Unit)? = null,
                         content: @Composable ColumnScope.() -> Unit) = Column(
        Modifier.fillMaxWidth().sizeIn(minWidth = 48.dp, minHeight = 48.dp)
            .combinedClickable(onClickLabel = description, onLongClickLabel = if (onLongClick != null) "Add a note" else null,
                onLongClick = onLongClick, onClick = onClick)
            .padding(horizontal = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center, content = content)
    Column(Modifier.padding(8.dp), horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        card {
            cell("Zoom in", ui.onZoomIn) { MonoText("+", 16.sp, Frost, FontWeight.Bold) }
            HorizontalDivider(color = Brd, thickness = Tokens.CardBorder)
            cell("Zoom out", ui.onZoomOut) { MonoText("−", 16.sp, Frost, FontWeight.Bold) }
            ui.onLocate?.let {
                HorizontalDivider(color = Brd, thickness = Tokens.CardBorder)
                cell("Recentre on my location", it) { MonoText("◎", 16.sp, actionInk(accent), FontWeight.Bold) }
            }
        }
        if (ui.recording) card {
            cell(if (ui.sfSet) "Clear start/finish line" else "Set start/finish line", ui.onSf) {
                MonoText(if (ui.sfSet) "CLEAR S/F" else "SET S/F", 11.sp, if (ui.sfSet) Orange else actionInk(accent), FontWeight.Bold)
            }
            HorizontalDivider(color = Brd, thickness = Tokens.CardBorder)
            cell("Bookmark this spot", ui.onMark, onLongClick = ui.onNote) { MarkWithHint() }
        }
    }
}

/** Design 3: the legend card is the control. It names the mode and map type, shows the scale, and opens the menu. */
@Composable
internal fun Design3Legend(ui: MapUi, modifier: Modifier = Modifier) {
    val accent = LocalThemeAccent.current
    var open by remember { mutableStateOf(tripMapPickerOpen) }
    val shape = RoundedCornerShape(6.dp)
    Box(modifier) {
        Column(
            Modifier.heightIn(min = 48.dp).clip(shape).background(Surf.copy(alpha = 0.85f)).border(Tokens.CardBorder, Brd, shape)
                .clickable(onClickLabel = "Route colour: ${ui.colorMode.spoken}") { open = true }
                .padding(horizontal = 10.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically)
        ) {
            MonoText("${titleOf(ui.colorMode, ui.prefs)} \u25BE", 11.sp, actionInk(accent), FontWeight.Bold)
            ScaleDots(ui.colorMode, ui.prefs)
        }
        ColourMenu(ui, open, withMapType = true) { open = false }
    }
}
