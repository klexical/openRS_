package com.openrs.dash.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openrs.dash.diagnostics.ExportLogContents
import com.openrs.dash.ui.Tokens.CardBorder

// GARAGE's cards: Export logs (what the export will hold, then the one export button), CAR (the fault-code result as the
// headline) and the sheets that hold each card's detail. Every fact is on the page once: the link state is the header
// pill's, the fault-code count is the CAR card's.

const val EXPORT_LOGS_TITLE = "Export logs"
const val EXPORT_LOGS_BUTTON = "EXPORT LOGS"
const val EXPORT_LOGS_FOOT = "One file. You choose where it goes."

/** Round state mark of an export row: a filled dot = in the export, a ring = not yet, a faint ring = nothing to add. */
@Composable private fun ExportMark(state: ExportLogContents.State) {
    val shape = CircleShape
    when (state) {
        ExportLogContents.State.READY ->
            Box(Modifier.size(18.dp).background(Ok.copy(alpha = 0.16f), shape).border(1.dp, Ok.copy(alpha = 0.6f), shape),
                contentAlignment = Alignment.Center) { Box(Modifier.size(6.dp).background(Ok, shape)) }
        ExportLogContents.State.MISSING -> Box(Modifier.size(18.dp).border(1.5.dp, Warn, shape))
        ExportLogContents.State.NONE -> Box(Modifier.size(18.dp).border(1.dp, Brd, shape))
    }
}

/**
 * GARAGE's Export logs card. [contents] lists what the export will hold; [onAction] runs a row's button (start a scan);
 * [onExport] builds and shares the ZIP. While [exporting] the button is off and reads BUILDING.
 */
@Composable internal fun ExportLogsCard(
    contents: ExportLogContents.Contents,
    exporting: Boolean,
    actionsEnabled: Boolean,
    onAction: (ExportLogContents.Action) -> Unit,
    onExport: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val accent = LocalThemeAccent.current
    Column(
        modifier.fillMaxWidth()
            .background(Surf2, Tokens.CardShape)
            .border(CardBorder, accent.copy(alpha = 0.45f), Tokens.CardShape)
            .padding(horizontal = 14.dp, vertical = 12.dp)
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            UIText(EXPORT_LOGS_TITLE, 17.sp, Frost, FontWeight.SemiBold, modifier = Modifier.weight(1f).semantics { heading() })
            // The title's box takes the row's spare width, so without this it touches the count's box: a screen reader's
            // tree (and the emulator's large-font check) reads the two as run together
            Spacer(Modifier.width(8.dp))
            MonoLabel(contents.headline, 10.sp, if (contents.ready == contents.wanted) Ok else Warn, FontWeight.Bold, 0.6.sp)
        }
        Spacer(Modifier.height(6.dp))
        contents.rows.forEach { row ->
            Box(Modifier.fillMaxWidth().height(1.dp).background(Brd.copy(alpha = borderAlpha(0.35f))))
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                ExportMark(row.state)
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    UIText(row.title, 14.sp, if (row.state == ExportLogContents.State.NONE) Mid else Frost)
                    UIText(row.detail, 12.sp, if (row.state == ExportLogContents.State.MISSING) Warn else Dim)
                }
                val action = row.action
                val label = row.actionLabel
                if (action != null && label != null) {
                    // Opening the research run's sheet asks the car nothing, so it is never off
                    @Suppress("NAME_SHADOWING") val actionsEnabled = actionsEnabled || action == ExportLogContents.Action.RESEARCH
                    Spacer(Modifier.width(8.dp))
                    Box(
                        Modifier.heightIn(min = 48.dp).padding(vertical = 6.dp)
                            .border(1.dp, (if (actionsEnabled) accent else Dim).copy(alpha = 0.6f), RoundedCornerShape(8.dp))
                            .clip(RoundedCornerShape(8.dp))
                            .clickable(enabled = actionsEnabled, role = Role.Button) { onAction(action) }
                            .padding(horizontal = 12.dp),
                        contentAlignment = Alignment.Center
                    ) { MonoLabel(label, 10.sp, if (actionsEnabled) actionInk(accent) else Dim, FontWeight.Bold, 0.6.sp) }
                }
            }
        }
        if (contents.validationIssues > 0) {
            MonoLabel("${contents.validationIssues} validation issue(s) are listed in the export", 11.sp, Warn,
                modifier = Modifier.padding(top = 2.dp, bottom = 6.dp))
        }
        Spacer(Modifier.height(4.dp))
        Box(
            Modifier.fillMaxWidth().heightIn(min = 50.dp)
                .background(if (exporting) Dim.copy(alpha = 0.15f) else accent, RoundedCornerShape(12.dp))
                .clip(RoundedCornerShape(12.dp))
                .clickable(enabled = !exporting, role = Role.Button, onClick = onExport),
            contentAlignment = Alignment.Center
        ) {
            // Wrapped between words and centred at any font size, like the snapshot button it replaces
            Text(
                if (exporting) "BUILDING..." else EXPORT_LOGS_BUTTON,
                Modifier.padding(horizontal = 12.dp, vertical = 8.dp), fontSize = 13.sp, fontFamily = JetBrainsMonoFamily,
                color = if (exporting) textColor(Dim) else onAccent(accent), fontWeight = FontWeight.Bold,
                letterSpacing = 1.sp, textAlign = TextAlign.Center,
            )
        }
        Spacer(Modifier.height(6.dp))
        UIText(EXPORT_LOGS_FOOT, 12.sp, Dim)
    }
}

/** Text colour on a filled accent button: dark on a light accent, light on a dark one. */
internal fun onAccent(accent: Color): Color {
    val luminance = 0.2126f * accent.red + 0.7152f * accent.green + 0.0722f * accent.blue
    return if (luminance > 0.45f) Color(0xFF021018) else Color.White
}

/** A card's label row: the section name and, when the card opens a sheet, "details ›". */
@Composable internal fun GarageCardHead(title: String, opens: Boolean) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        MonoLabel(title, 10.sp, Dim, letterSpacing = 1.4.sp, modifier = Modifier.weight(1f).semantics { heading() })
        if (opens) UIText("details  ›", 12.sp, Dim)
    }
}

/** What the CAR card's headline says about fault codes. */
internal data class CarHeadline(val text: String, val sub: String?, val level: Level)

/**
 * GARAGE's CAR card: the fault-code result as the headline, three readings under it, and the whole card opens the Car
 * sheet (fault codes, vehicle, battery, buttons).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun GarageCarCard(headline: CarHeadline, readouts: List<Readout>, onOpen: () -> Unit, modifier: Modifier = Modifier) {
    val ink = when (headline.level) { Level.CRIT -> Orange; Level.WARN -> Warn; else -> Frost }
    Column(
        modifier.fillMaxWidth()
            .background(Surf2, Tokens.CardShape)
            .border(CardBorder, if (headline.level == Level.CRIT) Orange.copy(alpha = 0.5f) else Brd, Tokens.CardShape)
            .clip(Tokens.CardShape)
            .clickable(role = Role.Button, onClickLabel = "Open car details", onClick = onOpen)
            .padding(horizontal = 14.dp, vertical = 12.dp)
    ) {
        GarageCardHead("CAR", opens = true)
        Spacer(Modifier.height(8.dp))
        UIText(headline.text, 22.sp, ink, FontWeight.Bold)
        headline.sub?.let { UIText(it, 12.sp, Dim) }
        Spacer(Modifier.height(10.dp))
        Box(Modifier.fillMaxWidth().height(1.dp).background(Brd.copy(alpha = borderAlpha(0.35f))))
        Spacer(Modifier.height(10.dp))
        // Each reading keeps its value on one line; at large fonts the readings wrap to a second row instead of breaking a word
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            readouts.forEach { r ->
                Column(Modifier.width(IntrinsicSize.Max)) {
                    MonoLabel(r.label, 9.sp, Dim, letterSpacing = 1.sp)
                    UIText(r.value, 19.sp, if (r.color == Color.Unspecified) Frost else r.color, FontWeight.Bold)
                    r.sub?.let { MonoLabel(it, 9.sp, Dim) }
                }
            }
        }
    }
}

/** A GARAGE detail sheet: a title, one line of what it holds, then [content] in a scrolling column. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun GarageSheet(title: String, sub: String, onDismiss: () -> Unit, content: @Composable () -> Unit) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = Surf,
        shape = RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp),
        dragHandle = {
            Box(Modifier.padding(vertical = 10.dp).height(4.dp).fillMaxWidth(0.12f).clip(RoundedCornerShape(2.dp)).background(Brd))
        }
    ) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, bottom = 24.dp)) {
            UIText(title, 24.sp, Frost, FontWeight.Bold, modifier = Modifier.semantics { heading() })
            UIText(sub, 12.sp, Dim)
            Spacer(Modifier.height(12.dp))
            content()
        }
    }
}
