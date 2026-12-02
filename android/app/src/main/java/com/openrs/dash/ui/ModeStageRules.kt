package com.openrs.dash.ui

import androidx.compose.ui.graphics.Color
import com.openrs.dash.can.EscCommand
import com.openrs.dash.can.StartStopCommand
import com.openrs.dash.data.DriveMode
import com.openrs.dash.data.EscStatus

/**
 * The rules behind the Mode stage (the drive mode and ESC screen that drops from the header control). Pure: no Compose
 * state, so plain JVM tests drive it (`ModeStageRulesTest`).
 *
 * Owner rule: no guessed car facts on screen. Every car fact here names its Ford source; anything not from Ford is
 * either read from the car (mode from 0x1B0 / 0x420, ESC from 0x1C0) or not shown.
 */
object ModeStageRules {

    /** The four selectable modes, in the car's button order (owner's manual supplement: N → S → T → D, then N again). */
    val MODES = listOf(DriveMode.NORMAL, DriveMode.SPORT, DriveMode.TRACK, DriveMode.DRIFT)

    /**
     * The owner's mode colours (Normal RS blue, Sport RS green, Track RS red, Drift RS orange): fixed across the six paint
     * themes, so a mode reads the same whatever the paint. Amber and the ESC Off orange stay reserved for ESC.
     */
    fun modeColor(mode: DriveMode): Color? = when (mode) {
        DriveMode.NORMAL -> Color(0xFF0091EA)
        DriveMode.SPORT  -> Color(0xFF7CDB2A)
        DriveMode.TRACK  -> Color(0xFFFF2F2F)
        DriveMode.DRIFT  -> Color(0xFFFF7A00)
        else             -> null
    }

    /** One system a drive mode sets, with the settings Ford's chart lists for it (in the chart's order). */
    enum class FordSystem(val label: String, val settings: List<String>) {
        AWD("AWD", listOf("NORMAL", "SPORT", "DRIFT")),
        DAMPERS("Dampers", listOf("NORMAL", "SPORT")),
        STEERING("Steering", listOf("NORMAL", "SPORT")),
        ENGINE("Engine", listOf("NORMAL", "SPORT")),
        EXHAUST("Exhaust", listOf("NORMAL", "SPORT")),
        ESC("ESC", listOf("NORMAL", "SPORT", "OFF")),
    }

    /**
     * What each mode sets, per Ford. Source: Ford's press chart "Focus RS – Performance Technologies" (03/2015), with the
     * two cells where Ford's 2016 launch material differs taken from 2016 by the owner's choice: Sport sets AWD Sport,
     * and Drift leaves steering Normal. These are Ford's defaults, NOT read from the car: the screen labels them "per Ford,
     * not live". The ESC row is the mode's default only; the screen's ESC cell shows the car's live 0x1C0 instead.
     * The dampers also have their own button in the car, whose state the app can't read.
     */
    private val FORD_SETS: Map<DriveMode, Map<FordSystem, String>> = mapOf(
        DriveMode.NORMAL to row("NORMAL", "NORMAL", "NORMAL", "NORMAL", "NORMAL", "NORMAL"),
        DriveMode.SPORT  to row("SPORT",  "NORMAL", "SPORT",  "SPORT",  "SPORT",  "NORMAL"),
        DriveMode.TRACK  to row("SPORT",  "SPORT",  "SPORT",  "SPORT",  "SPORT",  "SPORT"),
        DriveMode.DRIFT  to row("DRIFT",  "NORMAL", "NORMAL", "SPORT",  "SPORT",  "SPORT"),
    )

    private fun row(awd: String, dampers: String, steering: String, engine: String, exhaust: String, esc: String) =
        mapOf(FordSystem.AWD to awd, FordSystem.DAMPERS to dampers, FordSystem.STEERING to steering,
            FordSystem.ENGINE to engine, FordSystem.EXHAUST to exhaust, FordSystem.ESC to esc)

    /** Ford's default for [system] in [mode]; null for a mode Ford's chart does not list. */
    fun fordSetting(mode: DriveMode, system: FordSystem): String? = FORD_SETS[mode]?.get(system)

    /** Ford's "use" line for the mode, from the same 2015 chart. */
    fun fordUse(mode: DriveMode): String? = when (mode) {
        DriveMode.NORMAL -> "ON-ROAD DRIVING"
        DriveMode.SPORT  -> "SPIRITED ON-ROAD DRIVING"
        DriveMode.TRACK  -> "TRACK USE ONLY · HIGH-PERFORMANCE DRIVING"
        DriveMode.DRIFT  -> "TRACK USE ONLY · CONTROLLED OVERSTEER DRIFTS"
        else             -> null
    }

    /**
     * Ford's owner's manual supplement: in Track and Drift, traction control is disabled except its electronic
     * differential function. Shown beside the "Mode sets" heading for those two modes, and only while the car's live ESC
     * reading (0x1C0) is Sport or Off: beside a live Normal, an unknown reading or no connection it would claim what the
     * car may not be doing (#668).
     */
    fun fordTractionNote(mode: DriveMode, esc: EscStatus, connected: Boolean): String? = when {
        mode != DriveMode.TRACK && mode != DriveMode.DRIFT -> null
        !connected || !esc.isKnown || esc == EscStatus.ON -> null
        else -> "TRACTION OFF, E-DIFF ON"
    }

    // ── Confirmation timing ────────────────────────────────────────────────────────────────────────────────────────

    /**
     * Ford's owner's manual supplement: the highlighted mode is set after about 4 s with no further press. Not measured
     * on the car: the screen counts it as an estimate and never decides anything from it — only a CAN report confirms.
     */
    const val FORD_SET_DELAY_MS = 4_000L

    /** The firmware's press plan (firmware/components/focusrs/focusrs.h): each press lasts 300 ms, 400 ms between. */
    const val FW_PRESS_MS = 300L
    const val FW_PRESS_GAP_MS = 400L

    /** Presses forward from [from] to [to] in the button's N → S → T → D order; null when either is not one of the four. */
    fun scrollPresses(from: DriveMode, to: DriveMode): Int? {
        val a = MODES.indexOf(from); val b = MODES.indexOf(to)
        if (a < 0 || b < 0) return null
        return (b - a + MODES.size) % MODES.size
    }

    /**
     * When the car should report [to] after the request, by the firmware's plan (an opening press, then one press per
     * step) plus Ford's set delay. An estimate for the countdown only. Unknown start: one step's worth.
     */
    fun confirmEstimateMs(from: DriveMode, to: DriveMode): Long {
        val n = (scrollPresses(from, to) ?: 1).coerceAtLeast(1)
        val presses = 1 + n
        return presses * FW_PRESS_MS + (presses - 1) * FW_PRESS_GAP_MS + FORD_SET_DELAY_MS
    }

    /** How far the countdown climbs before the car reports: it holds just short of the top and waits. */
    const val COUNTDOWN_HOLD = 0.94f

    /**
     * The countdown at [elapsedMs] of an [estimateMs] wait: [fraction] climbs to [COUNTDOWN_HOLD] and holds there;
     * [secondsLeft] is null once the estimate has passed (the screen then says it is waiting for the car).
     */
    data class Countdown(val fraction: Float, val secondsLeft: Float?)

    fun countdown(elapsedMs: Long, estimateMs: Long): Countdown {
        val e = elapsedMs.coerceAtLeast(0L)
        val est = estimateMs.coerceAtLeast(1L)
        val f = (e.toFloat() / est).coerceAtMost(1f) * COUNTDOWN_HOLD
        return Countdown(f, if (e < est) (est - e) / 1000f else null)
    }

    /** The ESC wait shown on the badge: the same window [EscCommand] waits for the car. */
    fun escEstimateMs(from: EscStatus, to: EscStatus): Long = EscCommand.windowMs(from, to)

    // ── ESC ────────────────────────────────────────────────────────────────────────────────────────────────────────

    /** Owner rule: turning ESC off takes a 1 s hold on OFF; every step back to safer is one tap. */
    const val ESC_OFF_HOLD_MS = 1_000L

    fun holdFraction(heldMs: Long): Float = (heldMs.toFloat() / ESC_OFF_HOLD_MS).coerceIn(0f, 1f)

    fun holdFires(heldMs: Long): Boolean = heldMs >= ESC_OFF_HOLD_MS

    /** The ESC word in the header control: none for Normal (the symbol alone), Ford's word for Sport / Off, a dash unknown. */
    fun headerEscWord(esc: EscStatus, connected: Boolean): String = when {
        !connected || !esc.isKnown -> "—"
        esc == EscStatus.ON        -> ""
        else                       -> esc.label.uppercase()
    }

    /** What the driver reads after an ESC request (the snackbar); null when there is nothing to say (confirmed). */
    fun escOutcomeMessage(target: EscStatus, o: EscCommand.Outcome): String? = when (o) {
        is EscCommand.Outcome.Confirmed -> null
        is EscCommand.Outcome.NotConfirmed ->
            if (o.observed == target) "Adapter accepted ESC ${target.label}. The car reports it, but not on two frames since the request"
            else "Adapter accepted ESC ${target.label}, but the car reports ESC ${o.observed.label}"
        EscCommand.Outcome.Refused -> "ESC state unknown — nothing sent"
        EscCommand.Outcome.Busy -> "An ESC change is already in progress — try again"
        EscCommand.Outcome.ConnectionLost -> "Connection lost — ESC not confirmed"
        else -> "ESC command failed"
    }

    // ── Start-stop (#642, owner decisions) ────────────────────────────────────────────────────────────────────────
    /**
     * Start-stop is read from the car: CAN 0x2D8 byte 0 bit 7 ([com.openrs.dash.data.StartStop.latched]). Set = start-stop
     * switched off. Sources: the owner's car check (the button's light off at the start, on after one press, off after the
     * next, with the bit clear → set → clear) and Ford's Focus owner's manual (2012 Focus, Start-Stop: "If you have
     * switched the system off, the switch will be illuminated"; the general Focus manual, not the RS supplement).
     * `null` = no 0x2D8 on this connection: unknown.
     */
    fun startStopOn(latched: Boolean?): Boolean? = latched?.not()

    /**
     * Both start-stop chips can be tapped once the car has reported its state, with a command path: the chip that differs
     * from the car asks for one press, and either saves the choice the adapter keeps for each drive (owner: the choice
     * persists; the adapter presses only when the car reads the other state).
     */
    fun startStopChipEnabled(latched: Boolean?, canControl: Boolean, hasCommandPath: Boolean): Boolean =
        canControl && hasCommandPath && latched != null

    /** The line under the start-stop row: the request waiting, else what the car reports, else nothing (unknown). */
    fun startStopLine(latched: Boolean?, pendingOn: Boolean?): String? = when {
        pendingOn != null -> "Start-stop ${word(pendingOn)} sent. Waiting for the car"
        latched != null -> "Car reports start-stop ${word(!latched)}"
        else -> null
    }

    /** From one tuned car (the owner's, not from Ford): with start-stop tuned out, the button still lights; hence "may". */
    const val START_STOP_TUNE_NOTE = "With start-stop tuned out, this may only change the button light"

    /** The owner's ask: the adapter keeps the last choice and sets it at each drive start (firmware drive watch). */
    const val START_STOP_KEEP_NOTE = "The adapter keeps your choice and sets it at the start of every drive"

    /** The snackbar after a start-stop request; null when the car confirmed it (the line under the row says so). */
    fun startStopOutcomeMessage(on: Boolean, o: StartStopCommand.Outcome): String? = when (o) {
        is StartStopCommand.Outcome.Confirmed -> null
        StartStopCommand.Outcome.Already -> "Start-stop is already ${word(on)} — kept for every drive"
        is StartStopCommand.Outcome.NotConfirmed -> "Car still reports start-stop ${word(!on)}"
        StartStopCommand.Outcome.Refused -> "Start-stop state unknown — nothing sent"
        StartStopCommand.Outcome.Busy -> "The adapter is busy with another button press — try again"
        StartStopCommand.Outcome.ConnectionLost -> "Connection lost — start-stop not confirmed"
        is StartStopCommand.Outcome.Failed -> o.message
        StartStopCommand.Outcome.Unsupported -> com.openrs.dash.can.FirmwareStartStop.NEEDS_FIRMWARE
    }

    private fun word(on: Boolean) = if (on) "on" else "off"

    // ── Closing ────────────────────────────────────────────────────────────────────────────────────────────────────

    /** An upward drag this long, with nothing left to scroll, closes the stage (owner request). */
    const val SWIPE_UP_CLOSE_DP = 56f
}

/**
 * Swipe up to close the Mode stage: one finger gesture's upward drag that the stage's own scrolling did not use.
 * A gesture that scrolled the content at all never closes it, so reading down to the end of the stage and dragging on
 * does not throw it away; the next swipe up, from the end, does. Pure: the stage feeds it from its nested-scroll
 * connection ([drag] per drag step, [end] when the finger lifts).
 */
internal class StageSwipeUp(private val thresholdPx: Float) {
    private var unused = 0f
    private var scrolled = false
    private var fired = false

    /** One drag step: [consumedY] went into scrolling the stage, [availableY] was left over (negative = upward). True once, when the stage should close. */
    fun drag(consumedY: Float, availableY: Float): Boolean {
        if (consumedY != 0f) scrolled = true
        if (scrolled || fired) return false
        unused = (unused - availableY).coerceAtLeast(0f)   // a move back down takes the distance back
        if (unused < thresholdPx) return false
        fired = true
        return true
    }

    fun end() { unused = 0f; scrolled = false; fired = false }
}
