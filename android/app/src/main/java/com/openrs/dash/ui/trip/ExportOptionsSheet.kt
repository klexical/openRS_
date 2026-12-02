package com.openrs.dash.ui.trip

import com.openrs.dash.ui.units.distance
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openrs.dash.data.DriveEntity
import com.openrs.dash.diagnostics.ExportComponent
import com.openrs.dash.diagnostics.ExportSet
import com.openrs.dash.ui.*

// ═══════════════════════════════════════════════════════════════════════════
// EXPORT OPTIONS SHEET — "Choose what's included": one of three sets before sharing (#708)
// ═══════════════════════════════════════════════════════════════════════════

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ExportOptionsSheet(
    drive: DriveEntity,
    onExport: (Set<ExportComponent>) -> Unit,
    onDismiss: () -> Unit,
    prefs: UserPrefs = UserPrefsStore.prefs.value,
    /** Debug TRIP preview: a sample drive — label the sheet (its EXPORT no-ops). */
    previewNotice: Boolean = false
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = Surf,
        shape = RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp),
        dragHandle = {
            Box(
                Modifier.padding(vertical = 10.dp)
                    .height(4.dp)
                    .fillMaxWidth(0.12f)
                    .clip(RoundedCornerShape(2.dp))
                    .background(Brd)
            )
        }
    ) {
        ExportOptionsContent(drive, onExport, onDismiss, prefs, previewNotice)
    }
}

/** The sheet's content without its window, so a test can compose and press it (the sheet only wraps it). */
@Composable
internal fun ExportOptionsContent(
    drive: DriveEntity,
    onExport: (Set<ExportComponent>) -> Unit,
    onDismiss: () -> Unit,
    prefs: UserPrefs = UserPrefsStore.prefs.value,
    previewNotice: Boolean = false
) {
    val accent = LocalThemeAccent.current

    // "A drive" is the set a drive's export opens on (the owner's choice, #708)
    var set by remember { mutableStateOf(ExportSet.DRIVE) }
    var lapTimer by remember { mutableStateOf(false) }

    Column(
        Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp)
            .padding(bottom = 32.dp)
    ) {
        if (previewNotice) PreviewSheetNotice()
        InstrumentLabel("EXPORT LOGS", color = Mid)
        UIText(ExportSet.SHEET_TITLE, 16.sp, Frost, FontWeight.SemiBold)

        // Drive info — distance in the user's unit (was always km)
        val durationMs = if (drive.endTime > 0) drive.endTime - drive.startTime else 0L
        val dist = prefs.distance(drive.distanceKm).text
        InstrumentMeta("${drive.name ?: "Drive"} · $dist · ${formatDurationForExport(durationMs)}")
        Spacer(Modifier.height(12.dp))

        Column(Modifier.selectableGroup()) {
            ExportSet.entries.forEach { option ->
                ChoiceRow(
                    title = option.title, detail = option.detail, on = set == option, accent = accent,
                    modifier = Modifier.selectable(selected = set == option, role = Role.RadioButton) { set = option }
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        val lapOn = lapTimer && set.holdsDrive
        ChoiceRow(
            title = ExportSet.LAP_TIMER_TITLE, detail = ExportSet.LAP_TIMER_DETAIL, on = lapOn, accent = accent,
            square = true, enabled = set.holdsDrive,
            modifier = Modifier.toggleable(value = lapOn, enabled = set.holdsDrive, role = Role.Checkbox) { lapTimer = it }
        )

        Spacer(Modifier.height(14.dp))

        // Action buttons
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(
                Modifier.weight(1f)
                    .clip(RoundedCornerShape(8.dp))
                    .background(accent)
                    .clickable {
                        onExport(set.components(lapTimer))
                    }
                    .heightIn(min = 48.dp),
                contentAlignment = Alignment.Center
            ) {
                MonoText(ExportSet.EXPORT_BUTTON, 13.sp, Bg, FontWeight.Bold)
            }
            Box(
                Modifier.weight(0.5f)
                    .clip(RoundedCornerShape(8.dp))
                    .background(Surf2)
                    .border(Tokens.CardBorder, Brd, RoundedCornerShape(8.dp))
                    .clickable { onDismiss() }
                    .heightIn(min = 48.dp),
                contentAlignment = Alignment.Center
            ) {
                MonoText("CANCEL", 13.sp, Mid, FontWeight.Bold)
            }
        }
    }
}

/** One choice of the sheet: a radio row for a set, a square check for the lap-timer formats. */
@Composable
private fun ChoiceRow(
    title: String, detail: String, on: Boolean, accent: Color, modifier: Modifier,
    square: Boolean = false, enabled: Boolean = true
) {
    val markShape = if (square) RoundedCornerShape(4.dp) else CircleShape
    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp)
            .clip(Tokens.CardShape)
            .background(if (on) Surf2 else Surf)
            .border(Tokens.CardBorder, if (on) accent else Brd, Tokens.CardShape)
            .then(modifier)
            .heightIn(min = 56.dp)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Box(
            Modifier
                .size(22.dp)
                .clip(markShape)
                .background(if (on) accent else Surf2)
                .border(Tokens.CardBorder, if (on) accent else Brd, markShape),
            contentAlignment = Alignment.Center
        ) {
            if (on) MonoText("\u2713", 14.sp, Bg, FontWeight.Bold)
        }
        Column(Modifier.weight(1f)) {
            UIText(title, 15.sp, if (!enabled) Dim else if (on) Frost else Mid, FontWeight.SemiBold)
            InstrumentMeta(detail)
        }
    }
}

private fun formatDurationForExport(ms: Long): String {
    if (ms <= 0) return "0:00"
    val secs = ms / 1000
    val h = secs / 3600
    val m = (secs % 3600) / 60
    val s = secs % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}
