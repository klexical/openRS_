package com.openrs.dash.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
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
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openrs.dash.OpenRSDashApp
import com.openrs.dash.can.FirmwareCommandSender
import com.openrs.dash.can.FirmwareStartStop
import com.openrs.dash.can.StartStopCommand
import com.openrs.dash.data.AutoStopRecord
import com.openrs.dash.data.StartStop
import com.openrs.dash.data.VehicleState
import com.openrs.dash.diagnostics.CarControl
import com.openrs.dash.diagnostics.CommandLog
import com.openrs.dash.diagnostics.DiagnosticLogger
import com.openrs.dash.ui.Tokens.CardBorder
import kotlinx.coroutines.launch

/**
 * The start-stop tile's rules and wording (#642, owner decisions; the tile is the owner's choice of place and design).
 *
 * What the car reports is the switch: CAN 0x2D8 byte 0 bit 7 ([StartStop.latched]), set = switched off. Sources: the
 * owner's car check (the button's light off at the start, on after one press, off after the next, with the bit clear →
 * set → clear) and Ford's Focus owner's manual (2012 Focus, Start-Stop: "If you have switched the system off, the switch
 * will be illuminated"; the general Focus manual, not the RS supplement). On that car a tune removes start-stop and the
 * switch still flips, so the tile says "switch", and whether the engine has been seen to stop by itself is a separate
 * line from [AutoStopRecord].
 */
object StartStopRules {
    /** The switch as the car reports it: on / off, null = no fresh 0x2D8 (unknown). */
    fun switchOn(latched: Boolean?): Boolean? = latched?.not()

    /**
     * Both options can be tapped once the car has reported the switch, with a command path: the one that differs from
     * the car asks for one press, and either saves the choice the adapter applies at each drive start (owner: the choice
     * persists; the adapter presses only when the car reads the other state).
     */
    fun optionEnabled(latched: Boolean?, canControl: Boolean, hasCommandPath: Boolean): Boolean =
        canControl && hasCommandPath && latched != null

    /** The tile's state line: the request waiting, else the switch as reported, else waiting for the report. */
    fun switchLine(latched: Boolean?, pendingOn: Boolean?): String = when {
        pendingOn != null -> "${word(pendingOn).uppercase()} SENT, WAITING FOR CAR"
        latched != null -> "SWITCH ${word(!latched).uppercase()}"
        else -> "WAITING FOR CAR"
    }

    /**
     * What has been read with the switch on, as counts and never a verdict (#799): an engine that stopped and ran again
     * at a standstill is what an auto-stop is read as, and a stall restarted in place reads the same, so the line says
     * what was read and that. The totals are this phone's.
     */
    fun seenLine(t: AutoStopRecord.Totals): String = when {
        t.autoStops > 0 -> "Engine stopped and restarted ${times(t.autoStops)}" +
            (if (t.stops > 0) " in ${stops(t.stops)}" else "") + " with the switch on. $STALL_NOTE"
        t.stops > 0 -> "No engine auto-stop in ${stops(t.stops)} with the switch on. $TUNE_NOTE"
        else -> NOT_SEEN_YET
    }
    private fun times(n: Int) = if (n == 1) "1 time" else "$n times"
    private fun stops(n: Int) = if (n == 1) "1 stop" else "$n stops"

    const val NOT_SEEN_YET = "Engine auto-stop not seen yet on this car"
    /** No signal is known that tells a stall from an auto-stop. */
    const val STALL_NOTE = "A stall reads the same."
    /** From one tuned car (the owner's, not from Ford): start-stop removed, the switch and its light still flip. */
    const val TUNE_NOTE = "A tune can remove start-stop and leave the switch working."

    /** The owner's ask: the adapter keeps the last choice and sets it at each drive start (firmware drive watch). */
    const val KEEP_NOTE = "The adapter sets your choice at the start of every drive"

    /** The snackbar after a request; null when the car confirmed it (the tile's state line says so). */
    fun outcomeMessage(on: Boolean, o: StartStopCommand.Outcome): String? = when (o) {
        is StartStopCommand.Outcome.Confirmed -> null
        StartStopCommand.Outcome.Already -> "Start-stop is already ${word(on)} — kept for every drive"
        is StartStopCommand.Outcome.NotConfirmed -> "Car still reports start-stop ${word(!on)}"
        StartStopCommand.Outcome.Refused -> "Start-stop state unknown — nothing sent"
        StartStopCommand.Outcome.Busy -> "The adapter is busy with another button press — try again"
        StartStopCommand.Outcome.ConnectionLost -> "Connection lost — start-stop not confirmed"
        is StartStopCommand.Outcome.Failed -> o.message
        StartStopCommand.Outcome.Unsupported -> FirmwareStartStop.NEEDS_FIRMWARE
    }

    private fun word(on: Boolean) = if (on) "on" else "off"
}

/**
 * GARAGE's start-stop tile, in RS FEATURES: the switch as the car reports it, ON / OFF (the selected one is the car's
 * report, never the last tap or the saved choice, which the app does not read back), and what [AutoStopRecord] has seen.
 * The options are off until 0x2D8 has arrived on this connection and while its latest frame is older than
 * [StartStop.FRESH_MS] (#748), and on firmware without the command ([startStopSupported]). A tap sends one request;
 * only the car's 0x2D8 confirms it ([StartStopCommand]).
 */
@Composable
internal fun StartStopTile(
    vs: VehicleState,
    canControl: Boolean,
    firmwareApi: FirmwareCommandSender?,
    startStopSupported: Boolean,
    snackbarHostState: SnackbarHostState,
    modifier: Modifier = Modifier,
    wallClock: (() -> Long)? = null,   // the clock 0x2D8's receipt is stamped by; tests replace it
) {
    val accent = LocalThemeAccent.current
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val totals by AutoStopRecord.totals.collectAsState()
    var pending by remember { mutableStateOf<Boolean?>(null) }   // asked on (true) / off (false), waiting for the car

    // The car's report while 0x2D8 keeps arriving; a held value reads as unknown (#748)
    val latched = if (vs.isConnected) StartStop.reported(vs, wallClockMs(500L, wallClock ?: System::currentTimeMillis)) else null
    val on = StartStopRules.switchOn(latched)
    val enabled = pending == null && StartStopRules.optionEnabled(latched, canControl, firmwareApi != null && startStopSupported)

    fun request(target: Boolean) {
        if (pending != null) return
        val tap = CommandLog.tryTap(CarControl.START_STOP, CarControl.startStopTarget(target)) ?: return
        haptic.performHapticFeedback(HapticFeedbackType.Confirm)
        pending = target
        scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            var verdict = false
            val message: String?
            try {
                kotlinx.coroutines.yield()
                DiagnosticLogger.event("SS_CMD", "Sending startStop=${if (target) "on" else "off"}")
                // The adapter's OK is acceptance only: the car confirms on CAN 0x2D8 (#642)
                val outcome = StartStopCommand.execute(firmwareApi, target, { OpenRSDashApp.instance.vehicleState.value },
                    clock = wallClock, supported = { startStopSupported })
                DiagnosticLogger.event("SS_CMD", StartStopCommand.describe(target, outcome))
                CommandLog.result(tap, outcome); verdict = true
                message = StartStopRules.outcomeMessage(target, outcome)
            } finally {
                if (!verdict) CommandLog.result(CarControl.START_STOP, tap, CommandLog.ABANDONED)
                pending = null
            }
            message?.let { snackbarHostState.showSnackbar(it) }
        }
    }

    @Composable fun Name() {
        UIText("Auto Start-Stop", 13.sp, Mid)
        Spacer(Modifier.height(4.dp))
        Row(Modifier.semantics { liveRegion = LiveRegionMode.Polite }, verticalAlignment = Alignment.CenterVertically) {
            // As the other tiles: the dot carries the accent when on; the word stays readable ink / neutral
            val (glyph, ink) = when { pending != null || on == null -> "…" to Dim; on -> "●" to Frost; else -> "○" to Mid }
            MonoLabel(glyph, 12.sp, if (ink == Frost) accent else ink, FontWeight.Bold)
            Spacer(Modifier.width(6.dp))
            MonoLabel(StartStopRules.switchLine(latched, pending), 12.sp, textColor(ink), FontWeight.Bold, 0.3.sp)
        }
    }
    @Composable fun Picker(fill: Boolean) = SegmentedPicker(
        options = listOf("ON", "OFF"), selected = when (on) { true -> "ON"; false -> "OFF"; else -> "" },
        onSelect = { request(it == "ON") }, fill = fill, minTarget = 48.dp, enabled = enabled,
        descriptions = mapOf("ON" to "Start-stop: on", "OFF" to "Start-stop: off"),
        tags = mapOf("ON" to "startStopButton_ON", "OFF" to "startStopButton_OFF"),
    )

    Column(
        modifier.fillMaxWidth()
            .background(Surf3, RoundedCornerShape(10.dp))
            .border(CardBorder, Brd, RoundedCornerShape(10.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp)
            .testTag("startStopTile"),
    ) {
        // Beside the name where both fit; under it at large font sizes, where the picker would squeeze the name
        if (LocalDensity.current.fontScale > 1.3f) {
            Name(); Spacer(Modifier.height(8.dp)); Picker(fill = true)
        } else Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) { Name() }
            Spacer(Modifier.width(10.dp))
            Picker(fill = false)
        }
        Spacer(Modifier.height(9.dp))
        Box(Modifier.fillMaxWidth().height(1.dp).background(Brd))
        Spacer(Modifier.height(8.dp))
        if (!startStopSupported) {
            // Older Wi-Fi firmware answers OK to the unknown command: nothing here may claim a kept choice (#642)
            UIText(FirmwareStartStop.NEEDS_FIRMWARE, 12.sp, Mid)
        } else {
            UIText(StartStopRules.seenLine(totals), 12.sp, if (totals.stops > 0 || totals.autoStops > 0) Mid else Dim)
            Spacer(Modifier.height(4.dp))
            UIText(StartStopRules.KEEP_NOTE, 11.sp, Dim)
        }
    }
}
