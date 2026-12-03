package com.openrs.dash.ui.trip

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.maps.android.compose.MapType
import com.openrs.dash.data.WeatherData
import com.openrs.dash.ui.Brd
import com.openrs.dash.ui.Dim
import com.openrs.dash.ui.Frost
import com.openrs.dash.ui.InstrumentLabel
import com.openrs.dash.ui.LocalThemeAccent
import com.openrs.dash.ui.Mid
import com.openrs.dash.ui.MonoLabel
import com.openrs.dash.ui.MonoText
import com.openrs.dash.ui.Orange
import com.openrs.dash.ui.SegmentedPicker
import com.openrs.dash.ui.Surf
import com.openrs.dash.ui.Tokens
import com.openrs.dash.ui.UserPrefs
import com.openrs.dash.ui.actionInk
import com.openrs.dash.ui.borderAlpha

// ═══════════════════════════════════════════════════════════════════════════
// TRIP MAP CONTROLS (#802) — VIEW and locate at the map's top end, SET S/F, NOTE and MARK along its bottom while a
// drive records, and the VIEW sheet: route colour, the chosen colour's scale, map type
// ═══════════════════════════════════════════════════════════════════════════

/** The VIEW button's click label; the fit test finds the control by it. */
internal const val MAP_VIEW_LABEL = "Map view: route colour and map type"
internal const val MAP_LOCATE_LABEL = "Recentre on my location"
internal const val MAP_NOTE_LABEL = "Add a note"
internal const val MAP_MARK_LABEL = "Bookmark this spot"
internal const val MAP_SF_SET_LABEL = "Set start/finish line"
internal const val MAP_SF_CLEAR_LABEL = "Clear start/finish line"

/** The route colour's name in the VIEW sheet: whole words, where [ColorMode.label] abbreviates. */
internal fun ColorMode.fullName(): String = when (this) {
    ColorMode.SPEED -> "SPEED"
    ColorMode.DRIVE_MODE -> "DRIVE MODE"
    ColorMode.BOOST -> "BOOST"
    ColorMode.THROTTLE -> "THROTTLE"
    ColorMode.LATERAL_G -> "LATERAL G"
    ColorMode.OIL_TEMP -> "OIL TEMP"
    ColorMode.AXLE_DELTA -> ColorMode.AXLE_DELTA.label
    ColorMode.DYNAMICS -> ColorMode.DYNAMICS.label
}

/** The map types the VIEW sheet offers, in its order. */
internal val MAP_TYPES = listOf(MapType.NORMAL, MapType.SATELLITE, MapType.TERRAIN)

internal fun MapType.fullName(): String = when (this) {
    MapType.SATELLITE -> "SATELLITE"
    MapType.TERRAIN -> "TERRAIN"
    else -> "MAP"
}

/**
 * The title of the chosen colour's scale in the VIEW sheet: the mode's full name and unit ("SPEED mph"), or, where the
 * drive's own data names it differently, that name as [legendLabel] gives it ("TIP psi", "TEMP · MAP N/R").
 */
internal fun scaleTitle(mode: ColorMode, legendLabel: String, prefs: UserPrefs): String {
    val name = if (legendLabel == mode.label) mode.fullName() else legendLabel
    val unit = legendUnit(mode, prefs)
    return if (unit.isEmpty()) name else "$name $unit"
}

/**
 * Takes every pointer event that reaches a map control, so a tap that starts on one and drifts does not pan the Google
 * map under it (the map is an AndroidView: it sees whatever Compose leaves unconsumed).
 */
internal fun Modifier.keptFromMap(): Modifier = pointerInput(Unit) {
    awaitPointerEventScope { while (true) awaitPointerEvent().changes.forEach { it.consume() } }
}

/**
 * A map control: a visible chip at least 40 dp tall and [minWidth] wide, centred in a touch area of at least 48 × 48 dp.
 * The press ripple is drawn on the chip only. [primary] gives the chip the accent's border (MARK, the drive's main
 * action on the map).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun MapChip(
    description: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    primary: Boolean = false,
    minWidth: Dp = 40.dp,
    onLongClick: (() -> Unit)? = null,
    longDescription: String? = null,
    content: @Composable () -> Unit,
) {
    val accent = LocalThemeAccent.current
    val interaction = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(6.dp)
    Box(
        modifier.keptFromMap().sizeIn(minWidth = 48.dp, minHeight = 48.dp)
            .combinedClickable(interactionSource = interaction, indication = null, onClickLabel = description,
                onLongClickLabel = longDescription, onLongClick = onLongClick, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Box(
            Modifier.sizeIn(minWidth = minWidth, minHeight = 40.dp)
                .clip(shape)
                .background(Surf.copy(alpha = if (primary) 0.92f else 0.85f))
                .border(Tokens.CardBorder, if (primary) accent.copy(alpha = borderAlpha(0.6f)) else Brd, shape)
                .indication(interaction, ripple())
                .padding(horizontal = 10.dp, vertical = 4.dp),
            contentAlignment = Alignment.Center
        ) { content() }
    }
}

/** VIEW: opens the sheet with the route colour and the map type. */
@Composable
internal fun MapViewButton(onOpen: () -> Unit, modifier: Modifier = Modifier) =
    MapChip(MAP_VIEW_LABEL, onOpen, modifier, minWidth = 56.dp) {
        MonoText("VIEW", 11.sp, actionInk(LocalThemeAccent.current), FontWeight.Bold)
    }

/** Locate: moves the camera back to the position dot. */
@Composable
internal fun MapLocateButton(onLocate: () -> Unit, modifier: Modifier = Modifier) =
    MapChip(MAP_LOCATE_LABEL, onLocate, modifier) {
        MonoText("◎", 16.sp, actionInk(LocalThemeAccent.current), FontWeight.Bold)
    }

/** The drive's weather, under the controls (not interactive). */
@Composable
internal fun MapWeatherCard(weather: WeatherData, prefs: UserPrefs, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(6.dp)
    Column(
        modifier.keptFromMap().padding(horizontal = 4.dp, vertical = 4.dp)
            .clip(shape)
            .background(Surf.copy(alpha = 0.85f))
            .border(Tokens.CardBorder, Brd, shape)
            .padding(horizontal = 8.dp, vertical = 4.dp)
    ) {
        MonoText("${prefs.displayTemp(weather.tempC)}${prefs.tempLabel}", 10.sp, Frost, FontWeight.Bold)
        MonoText(weather.description, 10.sp, Dim)
    }
}

/**
 * The drive's actions on the map while it records: SET S/F (CLEAR S/F once a line is set), NOTE and MARK in one row.
 * [sfRefused]: SET S/F was refused for lack of a fresh fix and the chip reads [SF_NO_FIX_CUE] (#311). Holding MARK opens
 * the note form too, as before NOTE had its own button.
 */
@Composable
internal fun MapDriveActions(
    sfSet: Boolean,
    sfRefused: Boolean,
    onStartFinish: () -> Unit,
    onNote: () -> Unit,
    onMark: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val ink = actionInk(LocalThemeAccent.current)
    Row(modifier) {
        MapChip(if (sfSet) MAP_SF_CLEAR_LABEL else MAP_SF_SET_LABEL, onStartFinish, minWidth = 64.dp) {
            // Both labels laid out, one shown: the chip keeps SET S/F's width while it reads NO GPS
            val cue = sfRefused && !sfSet
            MonoText(if (sfSet) "CLEAR S/F" else "SET S/F", 11.sp, if (sfSet) Orange else ink, FontWeight.Bold,
                modifier = Modifier.alpha(if (cue) 0f else 1f))
            if (cue) MonoText(SF_NO_FIX_CUE, 11.sp, Mid, FontWeight.Bold)
        }
        MapChip(MAP_NOTE_LABEL, onNote, minWidth = 64.dp) { MonoText("✎ NOTE", 11.sp, Frost, FontWeight.Bold) }
        // An action, not a warning: ink, not amber. Tap = a bare marker at once
        MapChip(MAP_MARK_LABEL, onMark, primary = true, minWidth = 88.dp, onLongClick = onNote, longDescription = MAP_NOTE_LABEL) {
            MonoText("⚑ MARK", 12.sp, Frost, FontWeight.Bold)
        }
    }
}

/** The VIEW sheet: [MapViewContent] in the app's bottom sheet (the export options sheet's look). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MapViewSheet(
    colorMode: ColorMode,
    onColor: (ColorMode) -> Unit,
    mapType: MapType,
    onMapType: (MapType) -> Unit,
    scaleTitle: String,
    prefs: UserPrefs,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = Surf,
        shape = RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp),
        dragHandle = {
            Box(Modifier.padding(vertical = 10.dp).height(4.dp).fillMaxWidth(0.12f).clip(RoundedCornerShape(2.dp)).background(Brd))
        }
    ) { MapViewContent(colorMode, onColor, mapType, onMapType, scaleTitle, prefs) }
}

/**
 * The sheet's content without its window, so a test can compose and press it. Route colour: every mode by its full
 * name, one radio group over as many picker rows as the font needs, then the chosen colour's scale (what the map's
 * always-on legend showed). Map type below. A choice applies at once and the sheet stays open, so the scale and the
 * map behind it can be compared.
 */
@Composable
internal fun MapViewContent(
    colorMode: ColorMode,
    onColor: (ColorMode) -> Unit,
    mapType: MapType,
    onMapType: (MapType) -> Unit,
    scaleTitle: String,
    prefs: UserPrefs,
) {
    // At 360 dp four colour names fit one row whole up to font 1.15 and the three map types up to 1.3; past that, two to
    // a row, so no name breaks inside a word (TripMapControlsTest walks the system's font steps)
    val fontScale = LocalDensity.current.fontScale
    val coloursPerRow = if (fontScale < 1.3f) 4 else 2
    val typesPerRow = if (fontScale > 1.3f) 2 else 3
    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = Tokens.PagePad).padding(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        InstrumentLabel("ROUTE COLOUR")
        Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            ColorMode.entries.chunked(coloursPerRow).forEach { row ->
                SegmentedPicker(
                    options = row.map { it.fullName() },
                    selected = colorMode.fullName(),
                    onSelect = { name -> onColor(ColorMode.entries.first { it.fullName() == name }) },
                    fill = true, minTarget = 48.dp, group = false,
                    descriptions = row.filter { it.spoken != it.label }.associate { it.fullName() to it.spoken },
                )
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically) {
            MonoText(scaleTitle, 11.sp, actionInk(LocalThemeAccent.current), FontWeight.Bold)
            ColourScale(colorMode, prefs, Modifier.weight(1f))
        }
        Spacer(Modifier.height(10.dp))
        InstrumentLabel("MAP TYPE")
        Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            MAP_TYPES.chunked(typesPerRow).forEach { row ->
                SegmentedPicker(
                    options = row.map { it.fullName() },
                    selected = mapType.fullName(),
                    onSelect = { name -> onMapType(MAP_TYPES.first { it.fullName() == name }) },
                    fill = true, minTarget = 48.dp, group = false,
                )
            }
        }
    }
}

/** One mode's colour scale: a dot and its band per step, as the map's legend drew them. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ColourScale(mode: ColorMode, prefs: UserPrefs, modifier: Modifier = Modifier) {
    FlowRow(modifier, horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(2.dp),
        itemVerticalAlignment = Alignment.CenterVertically) {
        colorLegend(mode, prefs).forEach { (label, color) ->
            Row(horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.CenterVertically) {
                if (label == NO_READING_LEGEND) Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    // The map draws a stretch with no reading thin and dashed (plain scales), so the key does too
                    repeat(2) { Box(Modifier.size(width = 4.dp, height = 2.dp).background(color)) }
                } else Box(Modifier.size(6.dp).clip(CircleShape).background(color))
                MonoLabel(label, 9.sp, Dim)
            }
        }
    }
}
