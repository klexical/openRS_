package com.openrs.dash.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openrs.dash.diagnostics.PressWatch
import com.openrs.dash.diagnostics.ResearchDepth
import com.openrs.dash.diagnostics.ResearchPlan
import com.openrs.dash.diagnostics.ResearchRun
import com.openrs.dash.diagnostics.ResearchRun.End
import com.openrs.dash.diagnostics.ResearchRun.Phase
import com.openrs.dash.diagnostics.ResearchRun.Status

// The research run's sheet (#708): what the run will ask before it starts, each module's progress while it runs, and
// what came back. The words are the owner's rules said plainly: read-only, parked only, a stop, a scan before and after.

/** The sheet's words, apart from the composables so a test reads them without a window. */
internal object ResearchRunText {
    const val TITLE = "Research run"
    const val SUB = "Finds which modules and readings answer on this car."
    const val WHAT = "Read-only questions, one at a time. Nothing is written, cleared or switched. " +
        "A fault-code scan runs before and after, and a code that appears in between is named."
    const val PARKED = "Only while the car is parked. It stops by itself if the car moves or its speed is no longer known. Live gauges slow down until it finishes."
    const val QUICK = "QUICK PASS"
    const val QUICK_DETAIL = "Asks every module address who it is, then the readings with a known address. About a minute, an estimate."
    const val DEEP = "DEEP SWEEP"
    const val DEEP_DETAIL = "Asks one module every address in its ranges, to find readings nobody has an address for. " +
        "A few minutes for most modules and longer for the PCM, with the ignition on, so watch the battery. " +
        "An estimate, not a measurement."
    const val STOP = "STOP"

    const val PRESS = "PRESS WHAT YOU WANT FOUND"
    const val PRESS_DETAIL = "Watches which signals change while you press one thing a few times: a button, a pedal, " +
        "a switch. Nothing is sent to the car. What changed goes into the export as positions and counts."
    const val PRESS_START = "START WATCHING"
    const val PRESS_DONE = "DONE"
    const val PRESS_GO = "Press one thing a few times, wait a moment, then the next."
    const val PRESS_NONE = "Nothing has changed yet"

    fun baseline(leftMs: Long): String = "Hands off for ${(leftMs + 999) / 1000} s: learning what changes by itself"

    /** "3 times · 8 s ago", and whether the app already decodes that ID (the others are the ones worth a look). */
    fun change(c: PressWatch.Change, nowMs: Long, decoded: Boolean): String {
        val ago = ((nowMs - c.lastAtMs).coerceAtLeast(0L) / 1000).let { if (it == 0L) "now" else "$it s ago" }
        return (if (c.count == 1) "1 time" else "${c.count} times") + " · $ago · " + if (decoded) "ID the app decodes" else "ID not decoded"
    }

    fun heading(s: ResearchRun.State): String = when (s.phase) {
        Phase.IDLE -> "Not run yet"
        Phase.SCAN_BEFORE -> "Scanning for fault codes first"
        Phase.MODULES -> if (s.depth == ResearchDepth.DEEP) "Sweeping ${s.targets.firstOrNull()?.target?.module ?: "module"}" else "Asking every module"
        Phase.SCAN_AFTER -> "Scanning for fault codes again"
        Phase.DONE -> when (s.end) {
            End.COMPLETE -> "Finished"
            End.STOPPED -> "Stopped"
            End.MOVED -> "Stopped: the car moved"
            End.SPEED_UNKNOWN -> "Stopped: the car's speed is not known"
            End.FAILED, null -> "Ended early"
        }
    }

    /** "312 of 1,040 reads · about 3 min left"; the time only once there is a rate to go by. */
    fun progress(s: ResearchRun.State, nowMs: Long): String {
        val total = s.asked + s.remaining
        val base = "${s.asked} of $total reads"
        if (s.phase != Phase.MODULES || s.asked < 5) return base
        val leftS = (nowMs - s.startedAtMs).coerceAtLeast(0L) / s.asked * s.remaining / 1000
        return base + " · about " + (if (leftS >= 90) "${(leftS + 30) / 60} min" else "$leftS s") + " left"
    }

    fun target(t: ResearchRun.TargetState): String = when (t.status) {
        Status.WAITING -> "waiting"
        Status.READING -> "reading… ${t.asked} of ${t.target.dids.size}"
        Status.NO_ANSWER -> "no answer"
        Status.DONE -> "${t.found} answered · ${t.refused} refused · ${t.silent} silent"
    }

    /** The fault-code line of a finished run; orange when it names new codes. */
    fun faultCodes(s: ResearchRun.State): Pair<String, Boolean> {
        val new = s.newCodes
        return when {
            new == null && s.end == End.MOVED -> "No closing fault-code scan: the car moved" to false
            new == null && s.end == End.SPEED_UNKNOWN -> "No closing fault-code scan: the car's speed is not known" to false
            new == null -> "Fault codes could not be compared: a scan gave no result" to false
            new.isEmpty() -> "No new fault codes after the run" to false
            else -> ("New after the run: " + new.joinToString(", ")) to true
        }
    }
}

/**
 * The sheet's content. [refusal] is why a run cannot start now (null = it can); [onStart] returns a refusal the service
 * found at the last moment. [deepModules] are the modules a deep sweep is offered for.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun ResearchRunContent(
    state: ResearchRun.State,
    refusal: ResearchRun.Refusal?,
    batteryText: String,
    nowMs: Long,
    onStart: (ResearchDepth, String?) -> Unit,
    onStop: () -> Unit,
    deepModules: List<String> = ResearchPlan.modules,
    press: PressWatch.Snapshot = PressWatch.Snapshot(),
    /** Null hides the press watch (no link to watch). */
    onPressWatch: ((start: Boolean) -> Unit)? = null,
    decodedIds: Set<Int> = emptySet(),
) {
    val accent = LocalThemeAccent.current
    Column(Modifier.fillMaxWidth()) {
        UIText(ResearchRunText.heading(state), 18.sp, Frost, FontWeight.SemiBold, modifier = Modifier.semantics { heading() })
        if (state.running) {
            UIText(ResearchRunText.progress(state, nowMs), 13.sp, Mid)
        } else if (state.phase == Phase.DONE) {
            val (line, alarm) = ResearchRunText.faultCodes(state)
            UIText(line, 13.sp, if (alarm) Orange else Mid, if (alarm) FontWeight.SemiBold else FontWeight.Normal)
            state.detail?.let { UIText(it, 12.sp, Dim) }
        }
        Spacer(Modifier.height(10.dp))

        if (state.targets.isNotEmpty()) {
            Column(Modifier.fillMaxWidth().background(Surf2, Tokens.CardShape).border(Tokens.CardBorder, Brd, Tokens.CardShape)
                .padding(horizontal = 12.dp, vertical = 4.dp)) {
                state.targets.forEachIndexed { i, t ->
                    if (i > 0) Box(Modifier.fillMaxWidth().height(1.dp).background(Brd.copy(alpha = borderAlpha(0.35f))))
                    // Stacked, not side by side: beside the names the counts took the row's width at large fonts and
                    // the module's name broke letter by letter (MainScreensScreenshotTest, researchRunning at font 2.0)
                    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                        UIText(t.target.module + if (t.target.confirmed) "" else " ?", 14.sp,
                            if (t.status == Status.WAITING || t.status == Status.NO_ANSWER) Mid else Frost, FontWeight.SemiBold)
                        UIText(if (t.target.confirmed) t.target.name else "${t.target.name} · ${ResearchPlan.UNCONFIRMED}", 12.sp, Dim)
                        UIText(ResearchRunText.target(t), 12.sp, if (t.status == Status.READING) actionInk(accent) else Dim)
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
        }

        if (state.running) {
            UIText(ResearchRunText.PARKED, 12.sp, Dim)
            Spacer(Modifier.height(10.dp))
            SheetButton(ResearchRunText.STOP, Orange, filled = false, enabled = true, onClick = onStop)
        } else {
            UIText(ResearchRunText.WHAT, 13.sp, Mid)
            Spacer(Modifier.height(6.dp))
            UIText(ResearchRunText.PARKED, 12.sp, Dim)
            Spacer(Modifier.height(6.dp))
            UIText(batteryText, 12.sp, Dim)
            if (refusal != null) {
                Spacer(Modifier.height(6.dp))
                UIText(refusal.text, 13.sp, WarnInk, FontWeight.SemiBold)
            }
            Spacer(Modifier.height(12.dp))
            SheetButton(ResearchRunText.QUICK, accent, filled = true, enabled = refusal == null) { onStart(ResearchDepth.QUICK, null) }
            UIText(ResearchRunText.QUICK_DETAIL, 12.sp, Dim, modifier = Modifier.padding(top = 4.dp))
            Spacer(Modifier.height(14.dp))
            InstrumentLabel(ResearchRunText.DEEP)
            UIText(ResearchRunText.DEEP_DETAIL, 12.sp, Dim, modifier = Modifier.padding(top = 2.dp, bottom = 6.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                deepModules.forEach { module ->
                    Box(
                        Modifier.heightIn(min = 48.dp)
                            .border(1.dp, (if (refusal == null) accent else Dim).copy(alpha = 0.6f), RoundedCornerShape(8.dp))
                            .clip(RoundedCornerShape(8.dp))
                            .clickable(enabled = refusal == null, role = Role.Button, onClickLabel = "Deep sweep of $module") {
                                onStart(ResearchDepth.DEEP, module)
                            }
                            .padding(horizontal = 14.dp),
                        contentAlignment = Alignment.Center
                    ) { MonoLabel(module, 11.sp, if (refusal == null) actionInk(accent) else Dim, FontWeight.Bold, 0.6.sp) }
                }
            }
            if (onPressWatch != null) {
                Spacer(Modifier.height(16.dp))
                InstrumentLabel(ResearchRunText.PRESS)
                when (press.phase) {
                    PressWatch.Phase.OFF -> {
                        UIText(ResearchRunText.PRESS_DETAIL, 12.sp, Dim, modifier = Modifier.padding(top = 2.dp, bottom = 8.dp))
                        SheetButton(ResearchRunText.PRESS_START, accent, filled = false, enabled = true) { onPressWatch(true) }
                    }
                    PressWatch.Phase.BASELINE ->
                        UIText(ResearchRunText.baseline(press.baselineLeftMs), 14.sp, Frost, modifier = Modifier.padding(vertical = 8.dp))
                    PressWatch.Phase.WATCHING -> {
                        UIText(ResearchRunText.PRESS_GO, 13.sp, Mid, modifier = Modifier.padding(top = 2.dp, bottom = 6.dp))
                        if (press.changes.isEmpty()) UIText(ResearchRunText.PRESS_NONE, 13.sp, Dim)
                        press.changes.forEach { c ->
                            Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                                MonoLabel(c.label, 13.sp, Frost, FontWeight.Bold)
                                UIText(ResearchRunText.change(c, nowMs, c.canId in decodedIds), 12.sp, Dim)
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                        SheetButton(ResearchRunText.PRESS_DONE, accent, filled = false, enabled = true) { onPressWatch(false) }
                    }
                }
            }
        }
    }
}

@Composable private fun SheetButton(label: String, color: Color, filled: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(12.dp)
    Box(
        Modifier.fillMaxWidth().heightIn(min = 50.dp)
            .background(if (!filled) Color.Transparent else if (enabled) color else Dim.copy(alpha = 0.15f), shape)
            .border(1.dp, if (filled) Color.Transparent else color.copy(alpha = 0.6f), shape)
            .clip(shape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        MonoLabel(label, 13.sp, if (!filled) color else if (enabled) onAccent(color) else Dim, FontWeight.Bold, 1.sp)
    }
}
