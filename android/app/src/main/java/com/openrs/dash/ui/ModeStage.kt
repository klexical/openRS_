package com.openrs.dash.ui

import androidx.core.content.edit
import android.content.Context
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openrs.dash.can.DriveCommandResult
import com.openrs.dash.can.DriveModeOffer
import com.openrs.dash.can.EscCommand
import com.openrs.dash.can.FirmwareStartStop
import com.openrs.dash.can.StartStopCommand
import com.openrs.dash.can.FirmwareCommandSender
import com.openrs.dash.can.askDriver
import com.openrs.dash.can.driveModePending
import com.openrs.dash.can.executeDriveModeChange
import com.openrs.dash.can.modeChangeBreath
import com.openrs.dash.can.successHapticFor
import com.openrs.dash.data.DriveMode
import com.openrs.dash.data.EscStatus
import com.openrs.dash.data.VehicleState
import com.openrs.dash.diagnostics.CarControl
import com.openrs.dash.diagnostics.CommandLog
import com.openrs.dash.diagnostics.DiagnosticLogger
import com.openrs.dash.ui.anim.pressClick
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Shared with the header control: the confirm line's fill while a mode or ESC request waits (0 = none). */
internal object ModeStageShared {
    val progress = mutableFloatStateOf(0f)
}

/**
 * How many times the driver has opened the Mode stage. Until [LEARNED] the closed header control breathes and, after a
 * close, a label points at it (#668: a first-use hint, gone once the stage is learned).
 */
internal object ModeStageHints {
    private const val PREFS = "openrs_settings"
    private const val KEY = "mode_stage_opens"
    const val LEARNED = 2

    fun opens(ctx: Context): Int = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY, 0)
    fun noteOpened(ctx: Context) {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        p.edit { putInt(KEY, (p.getInt(KEY, 0) + 1).coerceAtMost(99)) }
    }
}

// The stage is always dark (a lit car on a dark floor, like the launch art): its own fixed colours, whatever the theme
private val StageBg = Color(0xFF05070A)
private val StageInk = Color(0xFFE8F4FF)
private val StageMid = Color(0xFF7A9AB8)
private val StageDim = Color(0xFF547A96)
private val StageEdge = Color(0xFF243246)

/** True when the system's animations are off (Settings → Accessibility → Remove animations): the picture holds still. */
private fun animationsOff(ctx: Context): Boolean = try {
    android.provider.Settings.Global.getFloat(ctx.contentResolver, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
} catch (_: Exception) { false }

/**
 * The Mode stage: drops from the header control over the current tab. A live badge says what the car reports (and
 * becomes the countdown while the car confirms), the picture shows the mode and the ESC ring, then four mode buttons
 * (one tap each), the ESC row (Normal / Sport one tap, Off a 1 s hold) and what each mode sets per Ford.
 *
 * Commands: one tap sends one request (#252). A landing elsewhere asks the driver here ("Car is in X. You asked for
 * Y.") and only the driver's tap sends again. Closing the stage during a wait ends it with no question and no verdict.
 * A swipe up with nothing left to scroll calls [onClose] ([StageSwipeUp]), as Back and the header control do.
 * ESC is always read from the car (0x1C0): nothing here assumes what a mode does to ESC.
 */
@Composable
internal fun ModeStage(
    vs: VehicleState,
    canControl: Boolean,
    firmwareApi: FirmwareCommandSender?,
    snackbarHostState: SnackbarHostState,
    modifier: Modifier = Modifier,
    startStopSupported: Boolean = false,
    onClose: () -> Unit = {},
    wallClock: () -> Long = System::currentTimeMillis,   // the clock 0x2D8's receipt is stamped by; tests replace it
) {
    val ctx = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val accent = LocalThemeAccent.current
    val scope = rememberCoroutineScope()
    val still = remember { animationsOff(ctx) }

    // One clock for everything on the stage: the frame clock, which the picture also draws by
    val clock = remember { object { var now = 0L } }
    var tick by remember { mutableLongStateOf(0L) }

    var pendingMode by remember { mutableStateOf<DriveMode?>(null) }
    var pendingFrom by remember { mutableStateOf(DriveMode.UNKNOWN) }
    var pendingAt by remember { mutableLongStateOf(0L) }
    var pendingEsc by remember { mutableStateOf<EscStatus?>(null) }
    var escFrom by remember { mutableStateOf(EscStatus.UNKNOWN) }
    var escAt by remember { mutableLongStateOf(0L) }
    var pendingSs by remember { mutableStateOf<Boolean?>(null) }   // start-stop asked on (true) / off (false), waiting (#642)
    var hold by remember { mutableFloatStateOf(0f) }
    var landedAt by remember { mutableLongStateOf(0L) }
    var missAt by remember { mutableLongStateOf(0L) }
    var escChangedAt by remember { mutableLongStateOf(0L) }
    var bootAt by remember { mutableLongStateOf(0L) }
    var offer by remember { mutableStateOf<DriveModeOffer?>(null) }
    val offerAnswer = remember { mutableStateOf<CompletableDeferred<Boolean>?>(null) }
    val offerJob = remember { mutableStateOf<Job?>(null) }

    // The badge's edge flashes green when the car confirms, amber when it landed elsewhere
    var flash by remember { mutableStateOf<Color?>(null) }
    LaunchedEffect(landedAt, missAt) {
        flash = when { missAt > landedAt -> StageWarn; landedAt > 0L -> StageOk; else -> null }
        delay(1_800); flash = null
    }

    LaunchedEffect(Unit) {
        while (true) {
            clock.now = withFrameMillis { it }
            if (bootAt == 0L) bootAt = clock.now
            // Recompose per frame only while something counts (a request waiting, or the Off hold)
            if (pendingMode != null || pendingEsc != null || hold > 0f) tick = clock.now
        }
    }
    // The lamps flare when the link comes back; the ESC ring redraws itself when the car reports a new ESC setting
    LaunchedEffect(vs.isConnected) { if (vs.isConnected && clock.now > 0L) bootAt = clock.now }
    LaunchedEffect(vs.escStatus) { if (clock.now > 0L) escChangedAt = clock.now }

    val connected = vs.isConnected
    val current = if (connected) vs.driveMode else null
    val canTap = canControl && firmwareApi != null && connected
    val busy = pendingMode != null || pendingEsc != null || pendingSs != null

    // Countdown and header line
    val modeCountdown = pendingMode?.let { ModeStageRules.countdown(tick - pendingAt, ModeStageRules.confirmEstimateMs(pendingFrom, it)) }
    val escCountdown = pendingEsc?.let { ModeStageRules.countdown(tick - escAt, ModeStageRules.escEstimateMs(escFrom, it)) }
    val headerProgress = modeCountdown?.fraction ?: escCountdown?.fraction ?: 0f
    LaunchedEffect(headerProgress) { ModeStageShared.progress.floatValue = headerProgress }
    DisposableEffect(Unit) { onDispose { ModeStageShared.progress.floatValue = 0f } }

    fun requestMode(target: DriveMode, from: DriveMode) {
        offerJob.value?.cancel()
        haptic.performHapticFeedback(HapticFeedbackType.Confirm)
        pendingMode = target; pendingFrom = from; pendingAt = clock.now; tick = clock.now
        driveModePending.value = target
        val tap = CommandLog.tap(CarControl.DRIVE_MODE, target.label)   // #252: the tap, then the verdict, in the event log
        scope.launch {
            var landedOffer: DriveModeOffer? = null
            var message: String? = null
            var verdict = false
            try {
                val r = executeDriveModeChange(firmwareApi!!, target, from)
                CommandLog.result(tap, r); verdict = true
                when (r) {
                    is DriveCommandResult.Success -> {
                        haptic.performHapticFeedback(successHapticFor(target))
                        landedAt = clock.now
                        modeChangeBreath.value = target
                        delay(1_200)
                        if (modeChangeBreath.value == target) modeChangeBreath.value = null
                    }
                    is DriveCommandResult.Busy -> { haptic.performHapticFeedback(HapticFeedbackType.Reject); message = "Mode change in progress — please wait" }
                    is DriveCommandResult.Failed -> { haptic.performHapticFeedback(HapticFeedbackType.Reject); message = r.message }
                    is DriveCommandResult.LandedElsewhere -> {
                        haptic.performHapticFeedback(HapticFeedbackType.Reject)
                        missAt = clock.now
                        landedOffer = r.offer
                    }
                    is DriveCommandResult.NoConfirmation -> { haptic.performHapticFeedback(HapticFeedbackType.Reject); message = "Mode change didn’t take effect — try again" }
                    is DriveCommandResult.ConnectionLost -> { haptic.performHapticFeedback(HapticFeedbackType.Reject); message = "Connection changed — mode change not confirmed" }
                }
            } finally {
                if (!verdict) CommandLog.result(CarControl.DRIVE_MODE, tap, CommandLog.ABANDONED)
                // Release the in-flight state even if the stage closes (and this scope is cancelled) mid-command
                pendingMode = null
                driveModePending.value = null
                if (modeChangeBreath.value == target) modeChangeBreath.value = null
            }
            message?.let { snackbarHostState.showSnackbar(it) }
            // The question sits on the stage, outside the in-flight state; closing the stage takes it away with this scope
            landedOffer?.let { o ->
                offerJob.value = scope.launch {
                    val tapped = askDriver(o, ask = {
                        val answer = CompletableDeferred<Boolean>()
                        offerAnswer.value = answer; offer = o
                        try { answer.await() } finally { offer = null; offerAnswer.value = null }
                    })
                    if (tapped) requestMode(o.requested, o.observed)
                }
            }
        }
    }

    fun requestEsc(target: EscStatus) {
        haptic.performHapticFeedback(HapticFeedbackType.Confirm)
        val from = com.openrs.dash.OpenRSDashApp.instance.vehicleState.value.escStatus
        pendingEsc = target; escFrom = from; escAt = clock.now; tick = clock.now
        val tap = CommandLog.tap(CarControl.ESC, target.label)
        scope.launch {
            var verdict = false
            try {
                DiagnosticLogger.event("ESC_CMD", "Sending escMode=${target.firmwareMode} (${target.diagnostic})")
                // Acceptance by the adapter isn't success: wait for CAN 0x1C0 (#125)
                val outcome = EscCommand.execute(firmwareApi, target, { com.openrs.dash.OpenRSDashApp.instance.vehicleState.value })
                DiagnosticLogger.event("ESC_CMD", EscCommand.describe(target, outcome))
                CommandLog.result(tap, outcome); verdict = true
                pendingEsc = null                     // before the message, which suspends until it ends
                ModeStageRules.escOutcomeMessage(target, outcome)?.let { snackbarHostState.showSnackbar(it) }
            } finally {
                if (!verdict) CommandLog.result(CarControl.ESC, tap, CommandLog.ABANDONED)
                pendingEsc = null
            }
        }
    }

    fun requestStartStop(on: Boolean) {
        haptic.performHapticFeedback(HapticFeedbackType.Confirm)
        pendingSs = on
        val tap = CommandLog.tap(CarControl.START_STOP, CarControl.startStopTarget(on))
        scope.launch {
            var verdict = false
            try {
                DiagnosticLogger.event("SS_CMD", "Sending startStop=${if (on) "on" else "off"}")
                // The adapter's OK is acceptance only: the car confirms on CAN 0x2D8 (#642)
                val outcome = StartStopCommand.execute(firmwareApi, on, { com.openrs.dash.OpenRSDashApp.instance.vehicleState.value },
                    clock = wallClock, supported = { startStopSupported })
                DiagnosticLogger.event("SS_CMD", StartStopCommand.describe(on, outcome))
                CommandLog.result(tap, outcome); verdict = true
                pendingSs = null                      // before the message, which suspends until it ends
                ModeStageRules.startStopOutcomeMessage(on, outcome)?.let { snackbarHostState.showSnackbar(it) }
            } finally {
                if (!verdict) CommandLog.result(CarControl.START_STOP, tap, CommandLog.ABANDONED)
                pendingSs = null
            }
        }
    }

    val scene = StageScene(
        offline = !connected,
        mode = vs.driveMode,
        esc = if (connected) vs.escStatus else EscStatus.UNKNOWN,
        pendingMode = pendingMode,
        pendingFraction = modeCountdown?.fraction ?: 0f,
        hold = hold,
        landedAt = landedAt, missAt = missAt, escChangedAt = escChangedAt, bootAt = bootAt,
        accent = legibleAccent(accent, false),
    )

    // Swipe up to close: the upward drag the stage's scrolling leaves over, from a gesture that scrolled nothing
    val close = rememberUpdatedState(onClose)
    val swipeUpPx = with(LocalDensity.current) { ModeStageRules.SWIPE_UP_CLOSE_DP.dp.toPx() }
    val swipeUp = remember(swipeUpPx) {
        val rule = StageSwipeUp(swipeUpPx)
        object : NestedScrollConnection {
            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput && rule.drag(consumed.y, available.y)) close.value()
                return Offset.Zero
            }
            override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity { rule.end(); return Velocity.Zero }
        }
    }

    // Taps that land on no control stop here: the page under the stage never sees them
    Box(modifier.fillMaxSize().background(Bg).pointerInput(Unit) { detectTapGestures { } }.nestedScroll(swipeUp)
        .testTag("modeStage")) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val viewport = maxHeight
            val bottomPad = navBarClearance() + 10.dp
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                StageColumn(
                    viewport = viewport,
                    stage = {
                        Box(Modifier.fillMaxSize().background(StageBg)) {
                            ModeStageScene(scene, still, Modifier.fillMaxSize())
                            Column(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                LiveBadge(vs, accent, pendingMode, modeCountdown, pendingEsc, escCountdown,
                                    flash = flash)
                                Spacer(Modifier.height(6.dp))
                                val caption = when {
                                    !connected -> "CONNECT TO THE CAR TO CHANGE MODE OR ESC"
                                    else -> ModeStageRules.fordUse(pendingMode ?: vs.driveMode) ?: ""
                                }
                                // Side margins: at large font sizes the caption wraps inside the screen, not edge to edge
                                if (caption.isNotEmpty()) Text(caption, Modifier.padding(horizontal = 12.dp), fontSize = 9.sp,
                                    fontFamily = JetBrainsMonoFamily, color = textColor(StageMid), fontWeight = FontWeight.Bold,
                                    letterSpacing = 0.6.sp, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                            }
                        }
                    },
                    controls = {
                        Column(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 10.dp, bottom = bottomPad)) {
                            ModeButtons(current, pendingMode, modeCountdown?.fraction ?: 0f, enabled = canTap && !busy) { m ->
                                requestMode(m, vs.driveMode)
                            }
                            if (!canTap) {
                                Spacer(Modifier.height(6.dp))
                                ViewOnlyLine(connected, canControl)
                            }
                            Spacer(Modifier.height(10.dp))
                            SectionRule(icon = true, title = "ESC")
                            Spacer(Modifier.height(6.dp))
                            val offAllowed = rememberUpdatedState(
                                !busy && escChipEnabled(vs.escStatus, EscStatus.OFF, canTap, firmwareApi != null))
                            EscButtons(
                                vs = vs, accent = accent, pending = pendingEsc, pendingFraction = escCountdown?.fraction ?: 0f,
                                hold = hold,
                                enabledFor = { chip -> !busy && escChipEnabled(vs.escStatus, chip, canTap, firmwareApi != null) },
                                onTap = { requestEsc(it) },
                                onHold = { h -> hold = h; if (h > 0f) tick = clock.now },
                                onHoldFired = {
                                    hold = 0f
                                    // Re-checked when the hold completes, on the latest state: never Off after a drop
                                    if (offAllowed.value) requestEsc(EscStatus.OFF)
                                },
                                onEarlyRelease = {
                                    scope.launch { snackbarHostState.showSnackbar("Keep holding for 1 s to turn ESC off") }
                                },
                            )
                            if (connected && !vs.escStatus.isKnown) {
                                Spacer(Modifier.height(6.dp))
                                InstrumentMeta("Waiting for the car’s ESC report (CAN 0x1C0) — buttons off until it arrives", color = Mid)
                            }
                            Spacer(Modifier.height(10.dp))
                            if (startStopDesign != 4) {
                            // The car's report while 0x2D8 keeps arriving; a held value reads as unknown (#748)
                            val latched = if (connected) com.openrs.dash.data.StartStop.reported(vs, wallClockMs(500L, wallClock)) else null
                            val ssEnabled = { !busy && ModeStageRules.startStopChipEnabled(latched, canTap, firmwareApi != null && startStopSupported) }
                            val ssOn = ModeStageRules.startStopOn(latched)
                            val waiting = connected && startStopSupported && latched == null && pendingSs == null
                            when (startStopDesign) {
                                1 -> {   // A: a report pill on the title line, "EVERY DRIVE" under the chips
                                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                        MonoLabel("START-STOP", 10.sp, Dim, letterSpacing = 1.4.sp)
                                        Spacer(Modifier.width(8.dp))
                                        Box(Modifier.weight(1f).height(1.dp).background(Brd))
                                        if (connected && startStopSupported) {
                                            Spacer(Modifier.width(8.dp))
                                            val shape = RoundedCornerShape(16.dp)
                                            Row(Modifier.heightIn(min = 22.dp).background(Surf2, shape).border(1.dp, Brd, shape).padding(horizontal = 9.dp),
                                                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                                when {
                                                    pendingSs != null -> { Dot(accent); MonoLabel("${if (pendingSs == true) "ON" else "OFF"} SENT · WAITING FOR CAR", 8.sp, Mid, letterSpacing = 0.8.sp, fit = true) }
                                                    ssOn == null -> { Dot(Dim); MonoLabel("WAITING FOR CAR", 8.sp, Mid, letterSpacing = 0.8.sp, fit = true) }
                                                    else -> { Dot(Ok); MonoLabel("CAR REPORTS", 8.sp, Mid, letterSpacing = 0.8.sp, fit = true)
                                                        MonoLabel(if (ssOn) "ON" else "OFF", 9.sp, Frost, FontWeight.Bold, 0.8.sp, fit = true) }
                                                }
                                            }
                                        }
                                    }
                                    Spacer(Modifier.height(6.dp))
                                    StartStopButtons(latched, accent, pendingSs, ssEnabled, { requestStartStop(it) },
                                        sub = { if (startStopSupported) "EVERY DRIVE" else null })
                                    Spacer(Modifier.height(6.dp))
                                    if (connected && !startStopSupported) InstrumentMeta(FirmwareStartStop.NEEDS_FIRMWARE, color = Mid)
                                    else InstrumentMeta("With a tune, this may only change the button light")
                                }
                                2 -> {   // B: one cell in the look of the Mode sets cells: the live report left, the buttons right
                                    SectionRule(icon = false, title = "START-STOP")
                                    Spacer(Modifier.height(6.dp))
                                    val shape = RoundedCornerShape(10.dp)
                                    Column(Modifier.fillMaxWidth().clip(shape).background(Surf2, shape).border(1.dp, Brd, shape).padding(8.dp)) {
                                        if (androidx.compose.ui.platform.LocalDensity.current.fontScale > 1.3f) {
                                            Column(Modifier.fillMaxWidth()) {
                                                Row(verticalAlignment = Alignment.CenterVertically) {
                                                    MonoLabel("CAR REPORTS", 8.sp, Dim, letterSpacing = 0.6.sp, fit = true)
                                                    Spacer(Modifier.width(4.dp))
                                                    Box(Modifier.size(4.dp).clip(CircleShape).background(if (ssOn != null) Ok else Dim))
                                                    Spacer(Modifier.width(2.dp))
                                                    MonoLabel("LIVE", 7.sp, if (ssOn != null) textColor(Ok) else Dim, letterSpacing = 0.4.sp, fit = true)
                                                }
                                                Spacer(Modifier.height(3.dp))
                                                when {
                                                    !connected -> MonoLabel("—", 13.sp, Dim)
                                                    !startStopSupported -> MonoLabel("—", 13.sp, Dim)
                                                    pendingSs != null -> MonoLabel("${if (pendingSs == true) "ON" else "OFF"} SENT…", 13.sp, Mid, FontWeight.Bold, 0.6.sp, fit = true)
                                                    ssOn == null -> MonoLabel("WAITING…", 13.sp, Mid, FontWeight.Bold, 0.6.sp, fit = true)
                                                    else -> MonoLabel(if (ssOn) "ON" else "OFF", 13.sp, Frost, FontWeight.Bold, 0.6.sp, fit = true)
                                                }
                                            }
                                            Spacer(Modifier.height(6.dp))
                                            StartStopButtons(latched, accent, pendingSs, ssEnabled, { requestStartStop(it) }, fill = Bg)
                                        } else
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Column(Modifier.weight(1f)) {
                                                Row(verticalAlignment = Alignment.CenterVertically) {
                                                    MonoLabel("CAR REPORTS", 8.sp, Dim, letterSpacing = 0.6.sp, fit = true)
                                                    Spacer(Modifier.width(4.dp))
                                                    Box(Modifier.size(4.dp).clip(CircleShape).background(if (ssOn != null) Ok else Dim))
                                                    Spacer(Modifier.width(2.dp))
                                                    MonoLabel("LIVE", 7.sp, if (ssOn != null) textColor(Ok) else Dim, letterSpacing = 0.4.sp, fit = true)
                                                }
                                                Spacer(Modifier.height(3.dp))
                                                when {
                                                    !connected -> MonoLabel("—", 13.sp, Dim)
                                                    !startStopSupported -> MonoLabel("—", 13.sp, Dim)
                                                    pendingSs != null -> MonoLabel("${if (pendingSs == true) "ON" else "OFF"} SENT…", 13.sp, Mid, FontWeight.Bold, 0.6.sp, fit = true)
                                                    ssOn == null -> MonoLabel("WAITING…", 13.sp, Mid, FontWeight.Bold, 0.6.sp, fit = true)
                                                    else -> MonoLabel(if (ssOn) "ON" else "OFF", 13.sp, Frost, FontWeight.Bold, 0.6.sp, fit = true)
                                                }
                                            }
                                            Spacer(Modifier.width(8.dp))
                                            StartStopButtons(latched, accent, pendingSs, ssEnabled, { requestStartStop(it) },
                                                modifier = Modifier.weight(1.5f), fill = Bg)
                                        }
                                        Spacer(Modifier.height(7.dp))
                                        Box(Modifier.fillMaxWidth().height(1.dp).background(Brd))
                                        Spacer(Modifier.height(6.dp))
                                        if (connected && !startStopSupported) InstrumentMeta(FirmwareStartStop.NEEDS_FIRMWARE, color = Mid)
                                        else InstrumentMeta("Kept for every drive. With a tune, this may only change the button light")
                                    }
                                }
                                3 -> {   // C: no sentences: the chips carry the state, the title line carries the keep note
                                    androidx.compose.foundation.layout.FlowRow(Modifier.fillMaxWidth(), itemVerticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        MonoLabel("START-STOP", 10.sp, Dim, letterSpacing = 1.4.sp)
                                        if (startStopSupported) MonoLabel("KEPT FOR EVERY DRIVE", 8.sp, Dim, letterSpacing = 0.6.sp)
                                        Box(Modifier.weight(1f).height(1.dp).background(Brd))
                                    }
                                    Spacer(Modifier.height(6.dp))
                                    StartStopButtons(latched, accent, pendingSs, ssEnabled, { requestStartStop(it) },
                                        sub = { chipOn -> when {
                                            !connected || !startStopSupported -> null
                                            pendingSs == chipOn -> "SENT · WAITING FOR CAR"
                                            pendingSs != null -> null
                                            ssOn == null -> "WAITING FOR CAR"
                                            ssOn == chipOn -> "CAR REPORTS"
                                            else -> null
                                        } })
                                    if (connected && !startStopSupported) { Spacer(Modifier.height(6.dp)); InstrumentMeta(FirmwareStartStop.NEEDS_FIRMWARE, color = Mid) }
                                }
                                else -> {
                            SectionRule(icon = false, title = "START-STOP")
                            Spacer(Modifier.height(6.dp))
                            StartStopButtons(
                                latched = latched, accent = accent, pending = pendingSs,
                                enabledFor = ssEnabled,
                                onTap = { requestStartStop(it) },
                            )
                            Spacer(Modifier.height(6.dp))
                            when {
                                !connected -> {}
                                !startStopSupported -> InstrumentMeta(FirmwareStartStop.NEEDS_FIRMWARE, color = Mid)
                                latched == null && pendingSs == null ->
                                    InstrumentMeta("Waiting for the car’s start-stop report (CAN 0x2D8) — buttons off until it arrives", color = Mid)
                                else -> ModeStageRules.startStopLine(latched, pendingSs)?.let { InstrumentMeta(it, color = Mid) }
                            }
                            if (startStopSupported) {
                                Spacer(Modifier.height(2.dp))
                                InstrumentMeta(ModeStageRules.START_STOP_KEEP_NOTE)
                            }
                            Spacer(Modifier.height(2.dp))
                            InstrumentMeta(ModeStageRules.START_STOP_TUNE_NOTE)
                                }
                            }
                            }
                            Spacer(Modifier.height(12.dp))
                            SectionRule(icon = false, title = "MODE SETS",
                                note = "PER FORD, NOT LIVE" + (current?.let { ModeStageRules.fordTractionNote(it, vs.escStatus, connected) }?.let { " · $it" } ?: ""))
                            Spacer(Modifier.height(6.dp))
                            ModeSets(vs, current)
                        }
                    },
                )
            }
        }
        // The wrong-landing question, over the bottom of the stage
        offer?.let { o ->
            OfferCard(o,
                onSwitch = { offerAnswer.value?.complete(true) },
                onNotNow = { offerAnswer.value?.complete(false) },
                modifier = Modifier.align(Alignment.BottomCenter).padding(start = 12.dp, end = 12.dp, bottom = navBarClearance() + 8.dp))
        }
    }
}

/**
 * The picture takes what the controls leave of the viewport (at least [minStage]); past that the whole column scrolls
 * (a short screen or a large font), so the controls are never cut.
 */
@Composable
private fun StageColumn(viewport: Dp, stage: @Composable () -> Unit, controls: @Composable () -> Unit, minStage: Dp = 230.dp) {
    Layout(contents = listOf(stage, controls)) { (s, c), cons ->
        val w = cons.maxWidth
        val cp = c.first().measure(androidx.compose.ui.unit.Constraints(minWidth = w, maxWidth = w))
        val stageH = maxOf(minStage.roundToPx(), viewport.roundToPx() - cp.height).coerceAtMost(520.dp.roundToPx())
        val sp = s.first().measure(androidx.compose.ui.unit.Constraints.fixed(w, stageH))
        layout(w, stageH + cp.height) {
            sp.place(0, 0)
            cp.place(0, stageH)
        }
    }
}

/** The badge at the top of the picture: what the car reports, or the countdown while it confirms. */
@Composable
private fun LiveBadge(
    vs: VehicleState, accent: Color, pendingMode: DriveMode?, modeCountdown: ModeStageRules.Countdown?,
    pendingEsc: EscStatus?, escCountdown: ModeStageRules.Countdown?, flash: Color?,
) {
    val connected = vs.isConnected
    val waitColor = pendingMode?.let { ModeStageRules.modeColor(it) } ?: accent
    val edgeTarget = when {
        flash != null -> flash
        pendingMode != null -> lerp(StageEdge, waitColor, .55f)
        !connected -> StageWarn.copy(alpha = .8f)
        else -> StageEdge
    }
    val edge by animateColorAsState(edgeTarget, tween(400), label = "badgeEdge")
    val shape = RoundedCornerShape(16.dp)
    val spoken = when {
        !connected -> "Not connected. Mode and ESC unknown"
        pendingMode != null -> "Asked for ${pendingMode.label}. " +
            (modeCountdown?.secondsLeft?.let { "The car confirms in about ${"%.0f".format(it)} seconds" } ?: "Waiting for the car")
        pendingEsc != null -> "ESC ${pendingEsc.label} sent. Waiting for the car"
        else -> "Car reports ${modeName(vs.driveMode)}, ESC ${if (vs.escStatus.isKnown) vs.escStatus.label else "unknown"}"
    }
    Row(
        Modifier.heightIn(min = if (pendingMode != null) 32.dp else 28.dp)
            .background(Color(0xD1080C12), shape)
            .border(1.dp, edge, shape)
            .padding(horizontal = 11.dp)
            .clearAndSetSemantics { contentDescription = spoken; liveRegion = LiveRegionMode.Polite; testTag = "modeStageBadge" },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        when {
            !connected -> {
                Dot(StageWarn)
                MonoLabel("NOT CONNECTED", 9.sp, StageInk, FontWeight.Bold, 0.9.sp, Modifier.weight(1f, fill = false), fit = true)
                Sep()
                MonoLabel("MODE AND ESC UNKNOWN", 9.sp, StageMid, letterSpacing = 0.9.sp, modifier = Modifier.weight(1f, fill = false), fit = true)
            }
            pendingMode != null -> {
                Ring(modeCountdown?.fraction ?: 0f, waitColor)
                ItalicWord(pendingMode.label.uppercase(), waitColor, 16.sp, fit = true)
                Sep()
                val left = modeCountdown?.secondsLeft
                if (left != null) {
                    MonoLabel("CAR CONFIRMS IN", 9.sp, StageMid, letterSpacing = 0.9.sp, modifier = Modifier.weight(1f, fill = false), fit = true)
                    Row(verticalAlignment = Alignment.Bottom) {
                        Text("%.1f".format(left), maxLines = 1, softWrap = false, style = TextStyle(fontFamily = RajdhaniFamily, fontWeight = FontWeight.Bold,
                            fontSize = 19.sp, color = StageInk,
                            fontFeatureSettings = "tnum"))
                        MonoLabel("s", 9.sp, StageMid)
                    }
                } else MonoLabel("WAITING FOR CAR", 9.sp, StageMid, letterSpacing = 0.9.sp, modifier = Modifier.weight(1f, fill = false), fit = true)
            }
            pendingEsc != null -> {
                Ring(escCountdown?.fraction ?: 0f, escInk(pendingEsc, accent))
                TelemetryIcon(RsIcon.TRACTION, IconTone.MUTED, 16.dp)
                MonoLabel("ESC " + escWord(pendingEsc), 10.sp, StageMid, FontWeight.Bold, 0.6.sp, Modifier.weight(1f, fill = false), fit = true)
                Sep()
                MonoLabel("WAITING FOR CAR", 9.sp, StageMid, letterSpacing = 0.9.sp, modifier = Modifier.weight(1f, fill = false), fit = true)
            }
            else -> {
                Dot(StageOk)
                MonoLabel("CAR REPORTS", 9.sp, StageMid, letterSpacing = 0.9.sp, modifier = Modifier.weight(1f, fill = false), fit = true)
                ItalicWord(modeName(vs.driveMode).uppercase(), ModeStageRules.modeColor(vs.driveMode) ?: StageInk, 16.sp, fit = true)
                Sep()
                val e = vs.escStatus
                TelemetryIcon(RsIcon.TRACTION, when (e) {
                    EscStatus.OFF -> IconTone.CRITICAL; EscStatus.PARTIAL -> IconTone.WARNING
                    EscStatus.ON -> IconTone.NORMAL; else -> IconTone.UNAVAILABLE
                }, 16.dp)
                MonoLabel("ESC " + escWord(e), 10.sp, escInk(e, accent), FontWeight.Bold, 0.6.sp, Modifier.weight(1f, fill = false), fit = true)
            }
        }
    }
}

private fun modeName(m: DriveMode) = if (m in ModeStageRules.MODES) m.label else "—"

/** ESC colours on the dark stage: Normal = the paint, Sport = amber, Off = orange, unknown = dim. */
private fun escInk(e: EscStatus, accent: Color) = when (e) {
    EscStatus.ON -> legibleAccent(accent, false); EscStatus.PARTIAL -> StageWarn; EscStatus.OFF -> StageOrange; else -> StageDim
}

@Composable private fun Dot(c: Color) = Box(Modifier.size(7.dp).clip(CircleShape).background(c))
@Composable private fun Sep() = Box(Modifier.size(1.dp, 14.dp).background(StageEdge))

@Composable private fun Ring(f: Float, c: Color) = Canvas(Modifier.size(20.dp)) {
    val sw = 2.4.dp.toPx(); val r = 7.5.dp.toPx()
    val tl = Offset(center.x - r, center.y - r); val sz = Size(r * 2, r * 2)
    drawArc(StageEdge, 0f, 360f, false, tl, sz, style = Stroke(sw))
    drawArc(c, -90f, 360f * f.coerceIn(0f, 1f), false, tl, sz, style = Stroke(sw, cap = StrokeCap.Round))
}

/** [fit]: drawn smaller, just enough, where the phone's font size makes it wider than its room ([shrinkToFit]). */
@Composable private fun ItalicWord(text: String, c: Color, size: androidx.compose.ui.unit.TextUnit, fit: Boolean = false) =
    Text(text, if (fit) Modifier.shrinkToFit() else Modifier, maxLines = 1, softWrap = false,
        style = TextStyle(fontFamily = RajdhaniFamily, fontWeight = FontWeight.Bold,
        fontStyle = FontStyle.Italic, fontSize = size, letterSpacing = 0.8.sp, color = c,
        platformStyle = androidx.compose.ui.text.PlatformTextStyle(includeFontPadding = false)))

/** Why the buttons do nothing (#220): offline, still probing, or no openRS_ firmware reply — never a bare guess. */
@Composable
private fun ViewOnlyLine(connected: Boolean, canControl: Boolean) {
    val probing by com.openrs.dash.OpenRSDashApp.instance.firmwareProbing.collectAsState()
    val openRsFw by com.openrs.dash.OpenRSDashApp.instance.isOpenRsFirmware.collectAsState()
    InstrumentMeta(when {
        !connected -> "Connect to the car to change modes."
        probing    -> "Checking firmware…"
        !openRsFw  -> "View only · openRS_ firmware not detected"   // no reply ≠ unsupported (#220)
        else       -> "View only — openRS_ firmware unlocks tap control."
    }, color = Mid)
}

@Composable
private fun SectionRule(icon: Boolean, title: String, note: String? = null) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        if (icon) { TelemetryIcon(RsIcon.TRACTION, IconTone.MUTED, 14.dp); Spacer(Modifier.width(5.dp)) }
        MonoLabel(title, 10.sp, Dim, letterSpacing = 1.4.sp)
        note?.let { Spacer(Modifier.width(8.dp)); MonoLabel(it, 8.sp, Dim, letterSpacing = 0.6.sp) }
        Spacer(Modifier.width(8.dp))
        Box(Modifier.weight(1f).height(1.dp).background(Brd))
    }
}

private val ButtonShape = RoundedCornerShape(10.dp)

/** Throwaway: which START-STOP design the stage draws (0 = today). */
internal var startStopDesign = 0
/** Throwaway: start-stop's new home (0 none, 1 RS FEATURES tile, 2 ADAPTER card, 3 Settings). */
internal var startStopHome = 0
/** Throwaway: auto-stops seen and standstills counted with the switch on, on this car (null = nothing counted yet). */
internal var ssEvidence: Pair<Int, Int>? = null
internal var ssSheetOpen = false

/** Four mode buttons: one tap each. The selected one carries its mode colour; a thin line under each names its colour. */
@Composable
private fun ModeButtons(current: DriveMode?, pending: DriveMode?, pendingFraction: Float, enabled: Boolean, onTap: (DriveMode) -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        ModeStageRules.MODES.forEach { m ->
            val mc = ModeStageRules.modeColor(m)!!
            val on = current == m
            val isPending = pending == m
            val tappable = enabled && !on
            val edge by animateColorAsState(if (on || isPending) mc else Brd, tween(250), label = "mEdge")
            Box(
                Modifier.weight(1f).heightIn(min = 48.dp)
                    .clip(ButtonShape)
                    .background(if (on) Brush.verticalGradient(listOf(mc.copy(alpha = pillBgAlpha(.22f)), mc.copy(alpha = pillBgAlpha(.08f))))
                        else Brush.verticalGradient(listOf(Surf2, Surf2)))
                    .drawBehind {
                        if (isPending) drawRect(mc.copy(alpha = .28f), size = Size(size.width * (pendingFraction / ModeStageRules.COUNTDOWN_HOLD).coerceIn(0f, 1f), size.height))
                        // Each mode's colour, as a short line under its name
                        val lw = size.width * .5f
                        drawRect(mc.copy(alpha = if (enabled || on) 1f else .35f), Offset((size.width - lw) / 2f, size.height - 7.dp.toPx()), Size(lw, 2.dp.toPx()))
                    }
                    .border(if (isPending) 1.5.dp else 1.dp, edge, ButtonShape)
                    .pressClick(enabled = tappable) { onTap(m) }
                    .semantics {
                        role = Role.Button; selected = on
                        contentDescription = "Drive mode ${m.label}"
                        if (!tappable) disabled()
                    }
                    .testTag("modeButton_${m.name}"),
                contentAlignment = Alignment.Center,
            ) {
                ItalicWord(m.label.uppercase(), when {
                    on || isPending -> Frost
                    enabled -> Mid
                    else -> Dim.copy(alpha = .55f)
                }, 16.sp, fit = true)
            }
        }
    }
}

/** ESC: Normal and Sport one tap (going back to safer is always one tap); Off only by a 1 s hold. */
@Composable
private fun EscButtons(
    vs: VehicleState, accent: Color, pending: EscStatus?, pendingFraction: Float, hold: Float,
    enabledFor: (EscStatus) -> Boolean,
    onTap: (EscStatus) -> Unit,
    onHold: (Float) -> Unit,
    onHoldFired: () -> Unit,
    onEarlyRelease: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    val connected = vs.isConnected
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        listOf(EscStatus.ON, EscStatus.PARTIAL, EscStatus.OFF).forEach { chip ->
            val on = connected && vs.escStatus == chip
            val isPending = pending == chip
            val enabled = enabledFor(chip)
            val c = when (chip) { EscStatus.ON -> accent; EscStatus.PARTIAL -> Warn; else -> Orange }
            val edge by animateColorAsState(if (on || isPending || (chip == EscStatus.OFF && hold > 0f)) c else Brd, tween(250), label = "eEdge")
            val isOff = chip == EscStatus.OFF
            Box(
                Modifier.weight(1f).heightIn(min = 48.dp)
                    .clip(ButtonShape)
                    .background(if (on) Brush.verticalGradient(listOf(c.copy(alpha = pillBgAlpha(.22f)), c.copy(alpha = pillBgAlpha(.08f))))
                        else Brush.verticalGradient(listOf(Surf2, Surf2)))
                    .drawBehind {
                        val f = when { isOff && hold > 0f -> hold; isPending -> pendingFraction / ModeStageRules.COUNTDOWN_HOLD; else -> 0f }
                        if (f > 0f) drawRect(c.copy(alpha = .3f), size = Size(size.width * f.coerceIn(0f, 1f), size.height))
                    }
                    .border(if (isPending) 1.5.dp else 1.dp, edge, ButtonShape)
                    .then(
                        if (!isOff) Modifier.pressClick(enabled = enabled) { onTap(chip) }
                        else Modifier.pointerInput(enabled) {
                            if (!enabled) return@pointerInput
                            detectTapGestures(onPress = {
                                var fired = false
                                val job = scope.launch {
                                    val t0 = withFrameMillis { it }
                                    while (isActive) {
                                        val held = withFrameMillis { it } - t0
                                        onHold(ModeStageRules.holdFraction(held))
                                        if (ModeStageRules.holdFires(held)) { fired = true; onHoldFired(); break }
                                    }
                                }
                                haptic.performHapticFeedback(HapticFeedbackType.SegmentTick)
                                // The timer dies with the press, however it ends: a release, or the chip turning
                                // disabled mid-hold (the link drops), which restarts this block and throws here
                                var released = false
                                try { released = tryAwaitRelease() } finally {
                                    job.cancel()
                                    if (!fired) { onHold(0f); if (released) onEarlyRelease() }
                                }
                            })
                        }
                    )
                    .semantics {
                        role = Role.Button; selected = on
                        contentDescription = "Stability control: ${chip.label}"
                        if (!enabled) disabled()
                        else if (isOff) {
                            // TalkBack: double-tap explains, double-tap and hold turns ESC off (the same deliberate hold)
                            onClick("How to turn ESC off") { onEarlyRelease(); true }
                            onLongClick("Turn ESC off") { onHoldFired(); true }
                        }
                    }
                    .testTag("escButton_${chip.name}"),
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.clearAndSetSemantics { }) {
                    MonoLabel(escWord(chip), 11.sp, when {
                        on -> textColor(if (chip == EscStatus.ON) actionInk(accent) else c)
                        enabled -> Mid
                        else -> Dim.copy(alpha = .7f)
                    }, if (on) FontWeight.Bold else FontWeight.Normal, 1.2.sp, fit = true)
                    if (isOff) MonoLabel("HOLD", 8.sp, if (on) textColor(Orange) else Dim, letterSpacing = 1.4.sp, fit = true)
                }
            }
        }
    }
}

/** Start-stop: On and Off, one tap each; the lit one is what the car reports on 0x2D8, never the last tap (#642). */
@Composable
private fun StartStopButtons(
    latched: Boolean?, accent: Color, pending: Boolean?,
    enabledFor: () -> Boolean,
    onTap: (Boolean) -> Unit,
    modifier: Modifier = Modifier.fillMaxWidth(),
    fill: Color? = null,
    sub: (Boolean) -> String? = { null },
) {
    val reportedOn = ModeStageRules.startStopOn(latched)
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        listOf(true, false).forEach { chipOn ->
            val on = reportedOn == chipOn
            val isPending = pending == chipOn
            val enabled = enabledFor()
            val edge by animateColorAsState(if (on || isPending) accent else Brd, tween(250), label = "ssEdge")
            Box(
                Modifier.weight(1f).heightIn(min = 48.dp)
                    .clip(ButtonShape)
                    .background(if (on) Brush.verticalGradient(listOf(accent.copy(alpha = pillBgAlpha(.22f)), accent.copy(alpha = pillBgAlpha(.08f))))
                        else Brush.verticalGradient(listOf(fill ?: Surf2, fill ?: Surf2)))
                    .border(if (isPending) 1.5.dp else 1.dp, edge, ButtonShape)
                    .pressClick(enabled = enabled) { onTap(chipOn) }
                    .semantics {
                        role = Role.Button; selected = on
                        contentDescription = "Start-stop: ${if (chipOn) "on" else "off"}"
                        if (!enabled) disabled()
                    }
                    .testTag("startStopButton_${if (chipOn) "ON" else "OFF"}"),
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.clearAndSetSemantics { }) {
                    MonoLabel(if (chipOn) "ON" else "OFF", 11.sp, when {
                        on -> textColor(actionInk(accent))
                        enabled -> Mid
                        else -> Dim.copy(alpha = .7f)
                    }, if (on) FontWeight.Bold else FontWeight.Normal, 1.2.sp, fit = true)
                    sub(chipOn)?.let { MonoLabel(it, 8.sp, if (on) textColor(actionInk(accent)) else Dim, letterSpacing = 1.2.sp, fit = true) }
                }
            }
        }
    }
}

/** Six cells: what the mode sets, per Ford. Five are Ford's defaults; the ESC cell is the car's live 0x1C0 report. */
@Composable
private fun ModeSets(vs: VehicleState, current: DriveMode?) {
    val systems = ModeStageRules.FordSystem.entries
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        systems.chunked(3).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                row.forEach { sys -> SetCell(sys, vs, current, Modifier.weight(1f)) }
            }
        }
    }
}

@Composable
private fun SetCell(sys: ModeStageRules.FordSystem, vs: VehicleState, current: DriveMode?, modifier: Modifier) {
    val accent = LocalThemeAccent.current
    val live = sys == ModeStageRules.FordSystem.ESC
    val value: String? = when {
        current == null -> null
        live -> vs.escStatus.takeIf { it.isKnown }?.let { escWord(it) }
        else -> ModeStageRules.fordSetting(current, sys)
    }
    val mc = current?.let { ModeStageRules.modeColor(it) }
    val color = when {
        value == null -> Dim
        live && vs.escStatus == EscStatus.PARTIAL -> Warn
        live && vs.escStatus == EscStatus.OFF -> Orange
        live -> Dim
        value == "NORMAL" -> Dim
        else -> mc ?: Frost
    }
    val changed = value != null && !live && value != "NORMAL"
    val shape = RoundedCornerShape(7.dp)
    Column(
        modifier.clip(shape).background(Surf2, shape)
            .border(1.dp, if (changed && mc != null) lerp(Brd, mc, .38f) else Brd, shape)
            .padding(horizontal = 8.dp, vertical = 6.dp)
            .semantics(mergeDescendants = true) {
                contentDescription = "${sys.label}: " + (value?.lowercase() ?: "unknown") +
                    if (live) ", live from the car" else ", Ford's default for the mode"
            },
    ) {
        // Name and setting on one line; where they don't fit side by side (large font sizes) the setting goes under the
        // name, whole, instead of breaking ("NORMA / L" at 360 dp, font 1.3)
        androidx.compose.foundation.layout.FlowRow(
            Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                MonoLabel(sys.label.uppercase(), 8.sp, Dim, letterSpacing = 0.6.sp, modifier = Modifier.clearAndSetSemantics { }, fit = true)
                if (live) {
                    Spacer(Modifier.width(4.dp))
                    Box(Modifier.size(4.dp).clip(CircleShape).background(if (value != null) Ok else Dim))
                    Spacer(Modifier.width(2.dp))
                    MonoLabel("LIVE", 7.sp, if (value != null) textColor(Ok) else Dim, letterSpacing = 0.4.sp, modifier = Modifier.clearAndSetSemantics { }, fit = true)
                }
            }
            MonoLabel(value ?: "—", 10.sp, color, if (value != null && color != Dim) FontWeight.Bold else FontWeight.Normal, 0.4.sp,
                modifier = Modifier.clearAndSetSemantics { }, fit = true)
        }
        Spacer(Modifier.height(5.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
            sys.settings.forEach { s ->
                val lit = s == value
                val segColor = when {
                    !lit -> Brd
                    live && s == "SPORT" -> Warn
                    live && s == "OFF" -> Orange
                    live -> accent
                    s == "NORMAL" -> Dim
                    else -> mc ?: accent
                }
                Box(Modifier.weight(1f).height(3.dp).clip(RoundedCornerShape(2.dp)).background(segColor))
            }
        }
    }
}

/** "Car is in Drift. You asked for Sport." — only the driver's tap sends again (#252). */
@Composable
private fun OfferCard(o: DriveModeOffer, onSwitch: () -> Unit, onNotNow: () -> Unit, modifier: Modifier) {
    val shape = RoundedCornerShape(12.dp)
    Column(
        modifier.fillMaxWidth().background(Surf3, shape).border(1.dp, Warn, shape).padding(12.dp)
            .semantics { liveRegion = LiveRegionMode.Polite }
            .testTag("modeStageOffer"),
        verticalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        Text("Car is in ${o.observed.label}. You asked for ${o.requested.label}.", color = Frost, fontSize = 13.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val r = RoundedCornerShape(8.dp)
            Box(Modifier.heightIn(min = 44.dp).clip(r).background(Warn, r).pressClick { onSwitch() }.padding(horizontal = 12.dp),
                contentAlignment = Alignment.Center) {
                MonoLabel("SWITCH TO ${o.requested.label.uppercase()}", 11.sp, Color(0xFF0A0A0A), FontWeight.Bold, 1.sp)
            }
            Box(Modifier.heightIn(min = 44.dp).clip(r).border(1.dp, Brd, r).pressClick { onNotNow() }.padding(horizontal = 12.dp),
                contentAlignment = Alignment.Center) {
                MonoLabel("NOT NOW", 11.sp, Mid, FontWeight.Bold, 1.sp)
            }
        }
    }
}

/** The first-use label under the header control, shown for a moment after the stage closes (until it is learned). */
@Composable
internal fun androidx.compose.foundation.layout.BoxScope.ModeStageTip(visible: Boolean) {
    val accent = LocalThemeAccent.current
    androidx.compose.animation.AnimatedVisibility(
        visible = visible,
        enter = androidx.compose.animation.fadeIn(tween(300, delayMillis = 400)),
        exit = androidx.compose.animation.fadeOut(tween(300)),
        modifier = Modifier.align(Alignment.TopCenter).padding(top = 4.dp),
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.size(9.dp).drawBehind {
                val p = androidx.compose.ui.graphics.Path().apply { moveTo(size.width / 2f, 0f); lineTo(size.width, size.height); lineTo(0f, size.height); close() }
                drawPath(p, accent)
            })
            Box(Modifier.background(accent, RoundedCornerShape(7.dp)).padding(horizontal = 9.dp, vertical = 6.dp)) {
                MonoLabel("TAP TO CHANGE MODE OR ESC", 9.5.sp, Color(0xFF04121C), FontWeight.Bold, 0.8.sp)
            }
        }
    }
}
