package com.openrs.dash.ui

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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.openrs.dash.diagnostics.RawLogChoice
import com.openrs.dash.diagnostics.RawLogOffer

/** GARAGE's export choice in its own dialog window (#767). Back and a tap outside close it and export nothing. */
@Composable
internal fun ExportChoiceDialog(offer: RawLogOffer, onExport: (RawLogChoice) -> Unit, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        ExportChoiceForm(
            offer, onExport, onDismiss, Modifier.fillMaxWidth(0.92f),
            whenText = { ms ->
                android.text.format.DateUtils.formatDateTime(ctx, ms,
                    android.text.format.DateUtils.FORMAT_SHOW_DATE or android.text.format.DateUtils.FORMAT_SHOW_TIME or
                        android.text.format.DateUtils.FORMAT_ABBREV_MONTH)
            },
        )
    }
}

/**
 * How much raw log goes into this export (#767, the owner's choice): one part of this session's log (the whole of it
 * unless the user picks a shorter one), and any earlier session ticked. Each option says what it adds, and the form
 * says what the choice adds in all; EXPORT is off while the phone has too little free storage for it. Nothing is
 * exported before EXPORT. [whenText] prints an earlier session's start on the phone's own clock and locale.
 */
@Composable
internal fun ExportChoiceForm(
    offer: RawLogOffer,
    onExport: (RawLogChoice) -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
    whenText: (Long) -> String,
) {
    var choice by remember { mutableStateOf(RawLogChoice()) }
    val accent = LocalThemeAccent.current
    val shape = RoundedCornerShape(12.dp)
    val fits = offer.fits(choice)
    Column(modifier.background(Bg, shape).border(Tokens.CardBorder, Brd, shape).padding(16.dp)) {
        UIText(ExportChoiceText.TITLE, 17.sp, Frost, FontWeight.SemiBold, modifier = Modifier.semantics { heading() })
        Spacer(Modifier.height(6.dp))
        // The intro scrolls with the options: at a large font it would otherwise leave room for two of them.
        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
            UIText(ExportChoiceText.INTRO, 13.sp, Mid)
            if (offer.windows.isNotEmpty()) {
                GroupLabel(ExportChoiceText.THIS_SESSION)
                Column(Modifier.selectableGroup()) {
                    offer.windows.forEach { w ->
                        ChoiceRow(
                            title = ExportChoiceText.window(w.window), detail = ExportChoiceText.detail(w.spanMs, w.bytes),
                            on = choice.window == w.window, round = true,
                            modifier = Modifier.selectable(selected = choice.window == w.window, role = Role.RadioButton) {
                                choice = choice.copy(window = w.window)
                            },
                        )
                    }
                }
            }
            if (offer.earlier.isNotEmpty()) {
                GroupLabel(ExportChoiceText.EARLIER)
                offer.earlier.forEach { s ->
                    val on = s.number in choice.earlier
                    ChoiceRow(
                        title = s.startedAtMs?.let(whenText) ?: ExportChoiceText.session(s.number),
                        detail = ExportChoiceText.detail(s.lengthMs, s.bytes), on = on, round = false,
                        modifier = Modifier.toggleable(value = on, role = Role.Checkbox) { ticked ->
                            choice = choice.copy(earlier = if (ticked) choice.earlier + s.number else choice.earlier - s.number)
                        },
                    )
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        UIText(ExportChoiceText.total(offer.rawBytes(choice)), 13.sp, Frost)
        if (!fits) { Spacer(Modifier.height(4.dp)); UIText(ExportChoiceText.NO_SPACE, 13.sp, Warn) }
        Spacer(Modifier.height(12.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FormButton(ExportChoiceText.CANCEL, Mid, Modifier.weight(1f), enabled = true, onCancel)
            FormButton(ExportChoiceText.EXPORT, if (fits) actionInk(accent) else Dim, Modifier.weight(1f), enabled = fits) { onExport(choice) }
        }
    }
}

@Composable
private fun GroupLabel(text: String) {
    Spacer(Modifier.height(12.dp))
    MonoLabel(text, 11.sp, Mid, FontWeight.Bold, 0.6.sp, modifier = Modifier.semantics { heading() })
    Spacer(Modifier.height(2.dp))
}

/** One option: its mark (round = one of a group, square = a tick), its name and what it adds. The whole row is the target. */
@Composable
private fun ChoiceRow(title: String, detail: String, on: Boolean, round: Boolean, modifier: Modifier) {
    val accent = LocalThemeAccent.current
    val markShape = if (round) CircleShape else RoundedCornerShape(4.dp)
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(8.dp)).then(modifier).padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(20.dp).border(1.5.dp, if (on) accent else Mid, markShape), contentAlignment = Alignment.Center) {
            if (on) Box(Modifier.size(10.dp).background(accent, markShape))
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            UIText(title, 14.sp, Frost)
            UIText(detail, 12.sp, Mid)
        }
    }
}

@Composable
private fun FormButton(label: String, ink: androidx.compose.ui.graphics.Color, modifier: Modifier, enabled: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(10.dp)
    Box(
        modifier.heightIn(min = 48.dp).clip(shape).background(InstrumentFill, shape).border(Tokens.CardBorder, Brd, shape)
            .clickable(enabled = enabled, role = Role.Button, onClickLabel = label) { onClick() }.padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center,
    ) { MonoLabel(label, 12.sp, ink, FontWeight.Bold, 0.5.sp) }
}
