package com.openrs.dash.ui

import com.openrs.dash.ui.units.UnitIds
import com.openrs.dash.ui.units.UnitText
import com.openrs.dash.ui.units.UnitFactors
import com.openrs.dash.ui.units.boostUnitText
import com.openrs.dash.ui.units.boostPsi
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import kotlinx.coroutines.flow.flowOf
import com.openrs.dash.data.KnockEventEntity
import com.openrs.dash.data.KnockStats
import com.openrs.dash.data.KnockSessionLog
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openrs.dash.OpenRSDashApp
import com.openrs.dash.data.PerformanceTimer
import com.openrs.dash.data.VehicleState
import androidx.compose.ui.graphics.Color
import com.openrs.dash.ui.Tokens.CardGap
import com.openrs.dash.ui.Tokens.CardShape
import com.openrs.dash.ui.Tokens.PagePad
import com.openrs.dash.ui.anim.cardGlow
import com.openrs.dash.ui.anim.pressClick
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * PERF tab — performance timer + tuning + dynamics surface.
 */
@Composable
fun PerfPage(vs: VehicleState, p: UserPrefs, onReset: () -> Unit, control: LinkControl? = null) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState())
            .padding(start = PagePad, end = PagePad, top = PagePad, bottom = pageBottomPadding()),
        verticalArrangement = Arrangement.spacedBy(CardGap)
    ) {
        PerformanceTimerCard(vs, p, control)
        PersonalBestsCard()
        GForceSection(vs, onReset)
        KnockEventsCard(p)
        FuelTrimDriftCard()
        PowerPageContent(vs, p)
    }
}

// ═══════════════════════════════════════════════════════════════════════════
// KNOCK EVENTS — rc.4 — scatter plot of persisted knock retard captures
// rc.5 (#190): live Room Flow + THIS DRIVE / ALL scope
// ═══════════════════════════════════════════════════════════════════════════

private const val KNOCK_SCOPE_SESSION = "SESSION"
private const val KNOCK_SCOPE_DRIVE   = "THIS DRIVE"
private const val KNOCK_SCOPE_ALL     = "ALL"

@Composable
private fun KnockEventsCard(p: UserPrefs) {
    val dao = OpenRSDashApp.instance.driveDb.driveDao()
    val driveState by OpenRSDashApp.instance.driveState.collectAsState()
    val latestDriveId by remember { dao.observeLatestDriveId() }.collectAsState(initial = null)
    var knockScope by rememberSaveable { mutableStateOf(KNOCK_SCOPE_SESSION) }
    // SESSION = in-memory log since connect (no recording needed, #174);
    // THIS DRIVE = the recording drive, else the most recent drive
    val recording = driveState.isRecording && driveState.driveId > 0
    val scopedDriveId = if (recording) driveState.driveId else latestDriveId
    val eventsFlow = remember(knockScope, scopedDriveId) {
        when {
            knockScope == KNOCK_SCOPE_SESSION -> KnockSessionLog.events
            knockScope == KNOCK_SCOPE_ALL     -> dao.observeRecentKnockEvents(500)
            scopedDriveId != null             -> dao.observeKnockEvents(scopedDriveId)
            else                              -> flowOf(emptyList())
        }
    }
    val events by eventsFlow.collectAsState(initial = emptyList())
    val sessionPulls by KnockSessionLog.pulls.collectAsState()
    val drivePullsFlow = remember(knockScope, scopedDriveId, recording) {
        when {
            knockScope == KNOCK_SCOPE_ALL -> dao.observePullTotals()
            knockScope == KNOCK_SCOPE_DRIVE && !recording && scopedDriveId != null -> dao.observeDrivePulls(scopedDriveId)
            else -> flowOf(null)
        }
    }
    val storedPulls by drivePullsFlow.collectAsState(initial = null)
    val pulls: KnockSessionLog.Pulls? = when {
        knockScope == KNOCK_SCOPE_SESSION -> sessionPulls
        knockScope == KNOCK_SCOPE_DRIVE && recording -> KnockSessionLog.Pulls(driveState.pullCount, driveState.knockPullCount)
        else -> storedPulls?.total?.let { KnockSessionLog.Pulls(it, storedPulls?.knocked ?: 0) }
    }
    // Keep the tapped event itself, not its index — ALL prepends new events, shifting indices
    var selectedEvent by remember(knockScope, scopedDriveId) { mutableStateOf<KnockEventEntity?>(null) }
    val selected = selectedEvent?.let { ev -> events.indexOf(ev).takeIf { it >= 0 } }
    val expanded = rememberSectionExpanded("perf_knock", default = false)
    val count = events.size
    val worst = events.maxOfOrNull { it.krDeg } ?: 0.0
    val badge = if (count > 0 && worst >= KnockStats.MED_DEG) "WORST ${"%.1f".format(worst)}°" else null
    val badgeCol: Color? = if (worst >= KnockStats.MED_DEG) severityColor(worst) else null
    val scopeLabel = when {
        knockScope == KNOCK_SCOPE_SESSION -> "SESSION"
        knockScope == KNOCK_SCOPE_ALL     -> "ALL"
        driveState.isRecording            -> "LIVE"
        else                              -> "LAST DRIVE"
    }
    Column(
        Modifier.fillMaxWidth()
            .instrumentSurface()
            .padding(horizontal = 12.dp, vertical = 6.dp)
    ) {
        SectionLabel(
            text = if (count > 0) "KNOCK EVENTS · $scopeLabel · $count" else "KNOCK EVENTS · $scopeLabel",
            collapsible = true,
            expanded = expanded.value,
            onToggle = { expanded.value = !expanded.value },
            badge = badge,
            badgeColor = badgeCol
        )
        if (expanded.value) {
            Spacer(Modifier.height(6.dp))
            SegmentedPicker(
                options = listOf(KNOCK_SCOPE_SESSION, KNOCK_SCOPE_DRIVE, KNOCK_SCOPE_ALL),
                selected = knockScope,
                onSelect = { knockScope = it }
            )
            Spacer(Modifier.height(6.dp))
            KnockScatter(events = events, selected = selected, onSelect = { i -> selectedEvent = i?.let { events.getOrNull(it) } }, p = p)
            selected?.let { events.getOrNull(it) }?.let { ev ->
                Spacer(Modifier.height(4.dp))
                KnockEventDetail(ev, p)
            }
            Spacer(Modifier.height(4.dp))
            KnockAggregate(events = events, pulls = pulls, p = p)
        }
    }
}

// ═══════════════════════════════════════════════════════════════════════════
// PERSONAL BESTS — lifetime records from persisted perf runs + laps
// ═══════════════════════════════════════════════════════════════════════════

private data class PersonalBests(
    val best60Ms: Long? = null,
    val best100Ms: Long? = null,
    val bestLapMs: Long? = null,
    val totalRuns: Int = 0,
    val totalLaps: Int = 0
)

@Composable
private fun PersonalBestsCard() {
    val dao = OpenRSDashApp.instance.driveDb.driveDao()
    val bests by produceState(PersonalBests()) {
        value = withContext(Dispatchers.IO) {
            PersonalBests(
                best60Ms = dao.getPersonalBest60Ms(),
                best100Ms = dao.getPersonalBest100Ms(),
                bestLapMs = dao.getPersonalBestLapMs(),
                totalRuns = dao.getPerfRunCount(),
                totalLaps = dao.getTotalLapCount()
            )
        }
    }

    // Only show when there's at least one record
    if (bests.totalRuns == 0 && bests.totalLaps == 0) return

    val accent = LocalThemeAccent.current

    Column(
        Modifier.fillMaxWidth()
            .instrumentSurface()
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            InstrumentLabel("PERSONAL BESTS")
            Spacer(Modifier.weight(1f))
            val count = bests.totalRuns + bests.totalLaps
            InstrumentMeta("$count RECORDS")
        }

        Row(Modifier.fillMaxWidth()) {
            bests.best60Ms?.let { ms -> MiniReadout("0-60 MPH", formatTimerMs(ms), Modifier.weight(1f), valueColor = accent) }
            bests.best100Ms?.let { ms -> MiniReadout("0-100 MPH", formatTimerMs(ms), Modifier.weight(1f), valueColor = accent) }
            bests.bestLapMs?.let { ms -> MiniReadout("BEST LAP", formatTimerMs(ms), Modifier.weight(1f), valueColor = accent) }
        }
    }
}

// ═══════════════════════════════════════════════════════════════════════════
// PERFORMANCE TIMER — 0-60 / 0-100 mph
// ═══════════════════════════════════════════════════════════════════════════
@Composable
private fun PerformanceTimerCard(vs: VehicleState, p: UserPrefs, control: LinkControl?) {
    val timerState by PerformanceTimer.state.collectAsState()
    val elapsed by PerformanceTimer.elapsedMs.collectAsState()
    val result by PerformanceTimer.result.collectAsState()
    val best60 by PerformanceTimer.best60Ms.collectAsState()
    val best100 by PerformanceTimer.best100Ms.collectAsState()
    val speedMph by PerformanceTimer.currentSpeedMph.collectAsState()
    val accent = LocalThemeAccent.current
    val haptic = LocalHapticFeedback.current

    val borderColor by animateColorAsState(
        when (timerState) {
            PerformanceTimer.State.ARMED -> accent.copy(alpha = 0.5f)
            PerformanceTimer.State.RUNNING -> Ok.copy(alpha = 0.6f)
            PerformanceTimer.State.FINISHED -> accent.copy(alpha = 0.4f)
            else -> Brd
        },
        tween(300), label = "timerBorder"
    )

    Column(
        Modifier.fillMaxWidth()
            .instrumentSurface()
            // Armed / running / finished keep their state edge over the shared surface.
            .then(if (timerState != PerformanceTimer.State.IDLE) Modifier.border(1.dp, borderColor, CardShape) else Modifier)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // Header row
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            // Both targets are mph (PerformanceTimer: 96.56 / 160.93 km/h) whatever the speed unit
            InstrumentLabel("0-60 MPH · 0-100 MPH TIMER")
            Spacer(Modifier.weight(1f))
            // Session best badge
            best60?.let { ms -> InstrumentMeta("SESSION BEST ${formatTimerMs(ms)}", color = accent) }
        }
        if (p.speedUnit == UnitIds.KPH) InstrumentMeta("TARGETS IN MPH · 0-97 / 0-161 KM/H")

        when (timerState) {
            PerformanceTimer.State.IDLE -> TimerIdleRow(vs.isConnected, control) {
                if (PerformanceTimer.arm()) haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            }
            PerformanceTimer.State.ARMED -> TimerArmedRow {
                PerformanceTimer.cancel()
            }
            PerformanceTimer.State.RUNNING -> TimerRunningRow(elapsed, speedMph, p.speedUnit == UnitIds.KPH) {
                // Persist the 60-only result to Room — only when this tap finished the run: one that closed by itself
                // a moment earlier is already saved through the frame path (#746)
                val finishResult = if (PerformanceTimer.finishAt60()) PerformanceTimer.result.value else null
                // Demo runs stay in memory — never persisted with real perf history.
                if (finishResult != null && !com.openrs.dash.demo.DemoMode.isActive) {
                    val app = com.openrs.dash.OpenRSDashApp.instance
                    val driveId = app.driveRecorder.driveState.value.let { if (it.isRecording) it.driveId else null }
                    Thread {
                        try {
                            app.driveDb.driveDao().insertPerfRun(
                                com.openrs.dash.data.PerfRunEntity(
                                    driveId = driveId,
                                    timestamp = System.currentTimeMillis(),
                                    zeroTo60Ms = finishResult.zeroTo60Ms,
                                    zeroTo100Ms = finishResult.zeroTo100Ms,
                                    peakRpm = finishResult.peakRpm,
                                    peakBoostPsi = 0.0,   // not stored: no source column (#207); exports omit it
                                    launchRpm = finishResult.launchRpm,
                                    ambientTempC = vs.ambientTempC
                                )
                            )
                        } catch (_: Exception) {}
                    }.start()
                }
                haptic.performHapticFeedback(HapticFeedbackType.Confirm)
            }
            PerformanceTimer.State.FINISHED -> TimerResultRow(result, best60, best100, p) {
                if (PerformanceTimer.arm()) haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            }
        }
    }
}

@Composable
private fun TimerIdleRow(connected: Boolean, control: LinkControl?, onArm: () -> Unit) {
    // PERF's not-connected spot (#773): the timer button's place holds the shared row, same 48 dp
    val spec = if (connected) null else control?.spec
    if (spec != null && control != null) { ConnectRow(spec, control.onConnect, control.onCancel); return }
    val accent = LocalThemeAccent.current
    Box(
        Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .pressClick(enabled = connected) { onArm() }
            .background(if (connected) accent.copy(alpha = pillBgAlpha(0.12f)) else Surf3.copy(alpha = 0.5f), RoundedCornerShape(8.dp))
            .border(Tokens.CardBorder, if (connected) accent.copy(alpha = borderAlpha(0.6f)) else Brd.copy(alpha = borderAlpha(0.3f)), RoundedCornerShape(8.dp)),
        contentAlignment = Alignment.Center
    ) {
        Text(
            if (connected) "ARM TIMER" else ConnectWords.NOT_CONNECTED_SHORT,
            fontFamily = RajdhaniFamily,
            fontWeight = FontWeight.SemiBold,
            fontSize = 16.sp,
            letterSpacing = 1.sp,
            color = if (connected) Frost else Dim
        )
    }
}

@Composable
private fun TimerArmedRow(onCancel: () -> Unit) {
    val inf = rememberInfiniteTransition(label = "armed")
    val pulse by inf.animateFloat(
        0.6f, 1.0f,
        infiniteRepeatable(tween(800), RepeatMode.Reverse),
        label = "armedPulse"
    )
    val accent = LocalThemeAccent.current

    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            "READY \u2014 FLOOR IT",
            fontFamily = RajdhaniFamily,
            fontWeight = FontWeight.Bold,
            fontSize = 16.sp,
            letterSpacing = 1.sp,
            color = accent,
            modifier = Modifier.alpha(pulse)
        )
        Box(
            Modifier.pressClick(pressedScale = 0.95f) { onCancel() }
                .background(Surf2, RoundedCornerShape(6.dp))
                .padding(horizontal = 12.dp, vertical = 6.dp)
        ) {
            MonoLabel("CANCEL", 10.sp, Mid, letterSpacing = 0.4.sp)
        }
    }
}

@Composable
private fun TimerRunningRow(elapsedMs: Long, speedMph: Double, showKph: Boolean, onFinish60: () -> Unit) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column {
            // No per-update fade: the running timer changes every frame, which kept a
            // crossfade permanently mid-transition (same issue as DataCell).
            Text(
                formatTimerMs(elapsedMs),
                fontFamily = RajdhaniFamily,
                fontWeight = FontWeight.Bold,
                fontSize = 28.sp,
                color = Frost,
                style = androidx.compose.ui.text.TextStyle(fontFeatureSettings = "tnum")
            )
            // MPH first — the targets are mph; km/h users also get their unit
            InstrumentMeta("%.0f".format(speedMph) + " " + UnitText.MPH +
                if (showKph) " · " + "%.0f".format(speedMph / UnitFactors.KM_TO_MI) + " " + UnitText.KMH else "")
        }
        Box(
            Modifier.pressClick(pressedScale = 0.95f) { onFinish60() }
                .background(Surf2, RoundedCornerShape(6.dp))
                .padding(horizontal = 12.dp, vertical = 6.dp)
        ) {
            MonoLabel("STOP AT 60 MPH", 10.sp, Frost, letterSpacing = 0.4.sp)
        }
    }
}

@Composable
private fun TimerResultRow(
    result: PerformanceTimer.TimerResult?,
    best60: Long?,
    best100: Long?,
    p: UserPrefs,
    onRearm: () -> Unit
) {
    if (result == null) return
    val accent = LocalThemeAccent.current
    val isBest60 = best60 != null && result.zeroTo60Ms == best60

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        // Primary: 0-60 result
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.Bottom
        ) {
            Column {
                InstrumentLabel("0-60 MPH")
                Text(
                    formatTimerMs(result.zeroTo60Ms),
                    fontFamily = RajdhaniFamily,
                    fontWeight = FontWeight.Bold,
                    fontSize = 32.sp,
                    color = if (isBest60) accent else Frost,
                    style = androidx.compose.ui.text.TextStyle(fontFeatureSettings = "tnum")
                )
            }
            result.zeroTo100Ms?.let { ms ->
                val isBest100 = best100 != null && ms == best100
                Column(horizontalAlignment = Alignment.End) {
                    InstrumentLabel("0-100 MPH")
                    Text(
                        formatTimerMs(ms),
                        fontFamily = RajdhaniFamily,
                        fontWeight = FontWeight.Bold,
                        fontSize = 22.sp,
                        color = if (isBest100) accent else Frost,
                        style = androidx.compose.ui.text.TextStyle(fontFeatureSettings = "tnum")
                    )
                }
            }
        }

        // Stats row
        Row(Modifier.fillMaxWidth()) {
            MiniReadout("LAUNCH", "${"%.0f".format(result.launchRpm)} RPM", Modifier.weight(1f))
            MiniReadout("PEAK RPM", "%.0f".format(result.peakRpm), Modifier.weight(1f))
            // #207: named by its source (TIP first, as on the gauge); no reading during the run → "—"
            val peak = result.shownBoostPeak
            MiniReadout(if (peak?.first == com.openrs.dash.data.BoostSource.TIP_033E) "PEAK TIP" else "PEAK BOOST",
                perfPeakBoostText(p, peak?.second), Modifier.weight(1f))
        }

        // Re-arm button
        Box(
            Modifier.fillMaxWidth().heightIn(min = 44.dp)
                .pressClick { onRearm() }
                .background(Surf3.copy(alpha = 0.6f), RoundedCornerShape(8.dp)),
            contentAlignment = Alignment.Center
        ) {
            MonoLabel("ARM AGAIN", 10.sp, Frost, letterSpacing = 0.5.sp)
        }
    }
}

private fun formatTimerMs(ms: Long): String {
    val seconds = ms / 1000
    val frac = ms % 1000
    return "%d.%03d".format(seconds, frac)
}

/** A perf run's peak boost (stored gauge psi) in the boost unit (#464); "—" with the unit when the run had none. */
internal fun perfPeakBoostText(p: UserPrefs, gaugePsi: Double?): String =
    gaugePsi?.let { p.boostPsi(it).text } ?: "\u2014 ${p.boostUnitText}"
