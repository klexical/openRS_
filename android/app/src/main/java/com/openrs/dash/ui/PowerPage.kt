package com.openrs.dash.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import com.openrs.dash.can.ObdConstants
import com.openrs.dash.ui.Tokens.PagePad
import com.openrs.dash.ui.Tokens.CardGap
import com.openrs.dash.data.dutyLabel
import com.openrs.dash.data.PolledFreshness
import com.openrs.dash.data.VehicleState
import com.openrs.dash.ui.units.Shown
import com.openrs.dash.ui.anim.SparklineData
import com.openrs.dash.ui.anim.StaggeredColumn
import com.openrs.dash.ui.anim.pageEntrance
import com.openrs.dash.ui.units.airAbs
import com.openrs.dash.ui.units.airAbsLabelled
import com.openrs.dash.ui.units.altitudeFt
import com.openrs.dash.ui.units.boostGauge
import com.openrs.dash.ui.units.enginePressureKpa
import com.openrs.dash.ui.units.enginePressurePsi
import com.openrs.dash.ui.units.mixtureFromAfr
import com.openrs.dash.ui.units.mixtureFromLambda
import com.openrs.dash.ui.units.mixtureOtherFromAfr
import com.openrs.dash.ui.units.mixtureOtherWord
import com.openrs.dash.ui.units.mixtureWord
import kotlin.math.roundToInt

// ═══════════════════════════════════════════════════════════════════════════
// POWER PAGE
// ═══════════════════════════════════════════════════════════════════════════
@Composable fun PowerPage(vs: VehicleState, p: UserPrefs) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState())
            .padding(start = PagePad, end = PagePad, top = PagePad, bottom = pageBottomPadding()),
        verticalArrangement = Arrangement.spacedBy(CardGap)
    ) {
        PowerPageContent(vs, p)
    }
}

/**
 * Inner content for POWER — usable inside any scrolling parent (e.g. [PerfPage]).
 */
@Composable fun PowerPageContent(vs: VehicleState, p: UserPrefs) {
    val ph = "— —"
    // Per-field gating (#198): a cell shows once its DID has actually been decoded this
    // session; engine-dependent cells also need the engine running. NRC-suppressed DIDs
    // (e.g. KR cyl 2/3 on some PCMs) never stamp, so they stay "— —" instead of 0.00.
    val running = vs.rpm > ObdConstants.FAST_POLL_MIN_RPM
    // #217: a polled cell is current, STALE (dimmed, with its age) or "— —" under the shared PolledFreshness rule —
    // never a held value presented as live. Engine-dependent cells also need the engine running.
    val now = wallClockMs()
    fun cell(label: String, tag: String, value: Double, engineOnly: Boolean = true,
             valid: (Double) -> Boolean = { true }, color: (Double) -> Color = { Color.Unspecified },
             fmt: (Double) -> String): Readout {
        if ((engineOnly && !running) || !valid(value)) return Readout(label, ph)
        return when (val st = PolledFreshness.state(vs, tag, value, now)) {
            is com.openrs.dash.data.FieldState.Available -> Readout(label, fmt(st.value), color(st.value))
            is com.openrs.dash.data.FieldState.Stale -> Readout(label, fmt(st.value), Dim, sub = "STALE ${st.ageSeconds}s")
            else -> Readout(label, ph)
        }
    }

    var throttleExpanded by rememberSectionExpanded("POWER_THROTTLE")
    var engineExpanded   by rememberSectionExpanded("POWER_ENGINE")
    var fuelExpanded     by rememberSectionExpanded("POWER_FUEL")

    var pageEntered by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { pageEntered = true }

    // V1: sparkline ring buffers for fuel trims + AFR (sampled at ~4 Hz)
    val session   = telemetrySessionKey()   // demo start/reset/exit drops simulated history
    val stftSpark = remember(session) { SparklineData(60) }
    val ltftSpark = remember(session) { SparklineData(60) }
    val sensorLive = vs.afrSensor1 >= 0 && PolledFreshness.isLive(vs, "afrSensor1", now)
    val afrSpark = remember(session, sensorLive) { SparklineData(60) }
    val lastSparkSample = remember(session) { mutableLongStateOf(0L) }
    SideEffect {
        val now = vs.lastUpdate
        if (now - lastSparkSample.longValue >= 250L) {
            lastSparkSample.longValue = now
            stftSpark.push(vs.shortFuelTrim.toFloat())
            ltftSpark.push(vs.longFuelTrim.toFloat())
            if (sensorLive) afrSpark.push(vs.afrSensor1.toFloat())
        }
    }
    val sparkKey = lastSparkSample.longValue
    val stftSnap = remember(sparkKey) { stftSpark.snapshot() }
    val ltftSnap = remember(sparkKey) { ltftSpark.snapshot() }
    val afrSnap  = remember(afrSpark, sparkKey) { afrSpark.snapshot() }

    // When offline, every DataCell in these sections resolves to "— —" which
    // turns the PERF tab into a wall of fog. Force sections closed (without
    // overwriting the user's remembered preference) and show a compact
    // offline hint so the page has a clear anchor.
    val offline = !vs.isConnected
    val throttleEff = throttleExpanded && !offline
    val engineEff   = engineExpanded && !offline
    val fuelEff     = fuelExpanded && !offline

    Column(verticalArrangement = Arrangement.spacedBy(CardGap)) {
        if (offline) {
            Box(
                Modifier.fillMaxWidth()
                    .then(pageEntrance(0, pageEntered))
                    .instrumentSurface()
                    .padding(horizontal = 14.dp, vertical = 12.dp)
            ) {
                InstrumentLabel("— CONNECT ADAPTER TO POPULATE —")
            }
        }
        // AFR / λ — one panel, readings in ink (was accent / green at rest)
        Row(
            Modifier.fillMaxWidth().then(pageEntrance(1, pageEntered))
                .instrumentSurface().padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            mixturePanel(p, vs, now, ph).forEachIndexed { i, (label, value, unit) ->
                val hasAfr = unit.isNotEmpty()
                if (i > 0) PanelDivider(Modifier.padding(horizontal = 8.dp))
                Column(Modifier.weight(1f)) {
                    InstrumentLabel(label)
                    Row(verticalAlignment = Alignment.Bottom) {
                        // Value and unit on one line, drawn smaller where the column is too narrow (font 2.0 cut "λ")
                        DataNum(value, 24.sp, if (hasAfr) Frost else Dim, Modifier.weight(1f, fill = false).shrinkToFit())
                        if (hasAfr) { Spacer(Modifier.width(3.dp)); InstrumentMeta(unit, Modifier.padding(bottom = 3.dp)) }
                    }
                }
            }
        }

        SectionLabel("THROTTLE & BOOST", modifier = pageEntrance(2, pageEntered), collapsible = true, expanded = throttleEff, onToggle = { if (!offline) throttleExpanded = !throttleExpanded })
        AnimatedVisibility(visible = throttleEff, enter = expandVertically(spring(stiffness = Spring.StiffnessLow)), exit = shrinkVertically(spring(stiffness = Spring.StiffnessMediumLow))) {
            Column(verticalArrangement = Arrangement.spacedBy(CardGap)) {
                // TIP is absolute kPa (~baro at rest); < 50 kPa can only be a bad decode. Shown against measured baro —
                // shown as absolute pressure when the 0x090 reference is missing or stale.
                fun tipText(abs: Double) = tipText(vs, p, abs, now)
                val da = vs.densityAltitudeFt(now)
                ReadoutGrid(listOf(
                    listOf(
                        cell("ETC ACT", "etcAngleActual", vs.etcAngleActual, engineOnly = false) { "${"%.1f".format(it)}°" },
                        cell("ETC DES", "etcAngleDesired", vs.etcAngleDesired, engineOnly = false) { "${"%.1f".format(it)}°" },
                        cell("WGDC", "wgdcDesired", vs.wgdcDesired, engineOnly = false, valid = { it >= 0 }) { dutyLabel(it) },
                    ),
                    listOf(
                        cell("TIP ACT", "tipActualKpa", vs.tipActualKpa, engineOnly = false, valid = { it > 50 }) { tipText(it) },
                        cell("TIP DES", "tipDesiredKpa", vs.tipDesiredKpa, engineOnly = false, valid = { it > 50 }) { tipText(it) },
                        null,
                    ),
                    listOf(
                        cell("HP FUEL", "hpFuelRailPsi", vs.hpFuelRailPsi, engineOnly = false, valid = { it >= 0 }) { hpFuelText(p, it) },
                        Readout("DENS ALT", densityAltitudeText(p, da) ?: ph),
                        null,
                    ),
                ))
                // Live boost sweep (#175) — target vs actual + WGDC across RPM, last 90 s
                if (running && vs.isConnected) {
                    val sweep by com.openrs.dash.data.BoostSessionLog.samples.collectAsState()
                    BoostSweepChart(sweep, p, DataMark, now)
                }
            }
        }

        SectionLabel(
            "ENGINE MANAGEMENT",
            modifier = pageEntrance(3, pageEntered),
            collapsible = true,
            expanded = engineEff,
            onToggle = { if (!offline) engineExpanded = !engineExpanded },
        )
        AnimatedVisibility(visible = engineEff, enter = expandVertically(spring(stiffness = Spring.StiffnessLow)), exit = shrinkVertically(spring(stiffness = Spring.StiffnessMediumLow))) {
            ReadoutGrid(listOf(
                listOf(
                    cell("TIMING", "timingAdvance", vs.timingAdvance) { "${"%.1f".format(it)}°" },
                    cell("LOAD", "calcLoad", vs.calcLoad) { "${"%.0f".format(it)}%" },
                    cell("OAR", "octaneAdjustRatio", vs.octaneAdjustRatio) { "${"%.0f".format(it * 100)}%" },
                    cell("SPARK", "sparkAdvance", vs.sparkAdvance) { "${"%.1f".format(it)}°" },
                ),
                listOf(
                    cell("VCT INTAKE", "vctIntakeAngle", vs.vctIntakeAngle) { "${"%.1f".format(it)}°" },
                    cell("VCT EXHAUST", "vctExhaustAngle", vs.vctExhaustAngle) { "${"%.1f".format(it)}°" },
                    null, null,
                ),
                // #222: PCM 0x03EF is not identified — its raw value, never a knock cylinder
                listOf(cell("PCM 03EF", "pcm03EfRaw", vs.pcm03EfRaw, valid = { it >= 0 }) { "0x%04X".format(it.toInt()) },
                       null, null, null),
            ), captions = mapOf(2 to "UNIDENTIFIED"))
        }

        SectionLabel("FUEL TRIMS & AFR", modifier = pageEntrance(4, pageEntered), collapsible = true, expanded = fuelEff, onToggle = { if (!offline) fuelExpanded = !fuelExpanded })
        AnimatedVisibility(visible = fuelEff, enter = expandVertically(spring(stiffness = Spring.StiffnessLow)), exit = shrinkVertically(spring(stiffness = Spring.StiffnessMediumLow))) {
            val stftState = com.openrs.dash.data.fieldState(
                value = vs.shortFuelTrim,
                lastUpdateMs = vs.fieldLastUpdateMs["shortFuelTrim"],
                pollIntervalMs = com.openrs.dash.can.ObdConstants.PCM_SLOW_REFRESH_MS
            )
            val ltftState = com.openrs.dash.data.fieldState(
                value = vs.longFuelTrim,
                lastUpdateMs = vs.fieldLastUpdateMs["longFuelTrim"],
                pollIntervalMs = com.openrs.dash.can.ObdConstants.PCM_SLOW_REFRESH_MS
            )
            // Same availability semantics as AvailCell: value, value + "STALE Ns", or "— —".
            fun trim(label: String, st: com.openrs.dash.data.FieldState<Double>, color: Color, spark: List<Float>) = when (st) {
                is com.openrs.dash.data.FieldState.Available ->
                    Readout(label, "%.1f%%".format(st.value), color, spark = spark.takeIf { it.size >= 2 })
                is com.openrs.dash.data.FieldState.Stale ->
                    Readout(label, "%.1f%%".format(st.value), Dim, sub = "STALE ${st.ageSeconds}s", spark = spark.takeIf { it.size >= 2 })
                else -> Readout(label, ph)
            }
            val trimLevel = worstLevel(listOf(trimLevel(vs.shortFuelTrim, 10.0), trimLevel(vs.longFuelTrim, com.openrs.dash.data.FuelTrimDrift.ALERT_LTFT_PCT))
                .takeIf { stftState is com.openrs.dash.data.FieldState.Available || ltftState is com.openrs.dash.data.FieldState.Available } ?: emptyList())
            ReadoutGrid(listOf(
                listOf(
                    trim("SHORT FT", stftState, fuelTrimColor(vs.shortFuelTrim), stftSnap),
                    trim("LONG FT", ltftState, ltftColor(vs.longFuelTrim), ltftSnap),
                    Readout(BARO_LABEL, com.openrs.dash.data.BoostRule.baroKpa(vs, now)?.let { baroText(p, it) } ?: ph),
                ),
                listOf(
                    cell("CMD ${p.mixtureWord}", "commandedAfr", vs.commandedAfr, engineOnly = false, valid = { it >= 0 }) { p.mixtureFromLambda(it).text },
                    cell("${p.mixtureWord} SEN1", "afrSensor1", vs.afrSensor1, engineOnly = false, valid = { it >= 0 }) { p.mixtureFromAfr(it).text }
                        .copy(spark = afrSnap.takeIf { it.size >= 2 }),
                    cell("O2 VOLT", "o2Voltage", vs.o2Voltage) { "${"%.3f".format(it)}V" },
                ),
                listOf(
                    cell("LP FUEL", "fuelRailPressure", vs.fuelRailPressure, engineOnly = false, valid = { it > 0 }) { lpFuelText(p, it) },
                    cell("OIL LIFE", "oilLifePct", vs.oilLifePct, engineOnly = false, valid = { it >= 0 }) { "${it.roundToInt()}%" },
                    null,
                ),
            ), level = trimLevel)
        }
    }
}

/** Trim level for the panel edge: past ±[limit] warns (same bands as the value colour). */
private fun trimLevel(trim: Double, limit: Double) = if (kotlin.math.abs(trim) > limit) Level.WARN else Level.NORMAL

/** ±10 % trim colour bands (unchanged); in range reads in ink instead of green. */
private fun fuelTrimColor(trim: Double) = when {
    trim > 10.0  -> Warn
    trim < -10.0 -> Orange
    else         -> Frost
}

/** LTFT uses the drift alert threshold (±[FuelTrimDrift.ALERT_LTFT_PCT]) — same direction colours. */
private fun ltftColor(trim: Double) = when {
    trim > com.openrs.dash.data.FuelTrimDrift.ALERT_LTFT_PCT  -> Warn
    trim < -com.openrs.dash.data.FuelTrimDrift.ALERT_LTFT_PCT -> Orange
    else                                                      -> Frost
}

// ── Unit text (#464) — every value through the units formatter (ui/units/Units.kt) ─────────────────────────────────

/** HP fuel rail (0xF423, stored psi) in the engine-pressure unit. */
internal fun hpFuelText(p: UserPrefs, psi: Double): String = p.enginePressurePsi(psi).text

/** LP fuel rail (0x0548, stored kPa) in the engine-pressure unit. */
internal fun lpFuelText(p: UserPrefs, kpa: Double): String = p.enginePressureKpa(kpa).text

/** Barometric pressure (stored kPa absolute) in the air-pressure unit, marked absolute. */
internal fun baroText(p: UserPrefs, kpaAbs: Double): String = p.airAbsLabelled(kpaAbs).text

/** BARO's label says it is absolute, so its value keeps one line at 360 dp ("29.92 inHg", `UnitsFitTest`). */
internal const val BARO_LABEL = "BARO ABS"

/**
 * Density altitude in feet — computed from barometric pressure and ambient temp.
 * Returns null unless both inputs are current.
 *
 * Uses the Koch chart approximation (standard in automotive tuning):
 *   PA = 145442.16 × (1 − (P / 1013.25)^0.190284)
 *   ISA = 15 − 0.001981 × PA
 *   DA = PA + 120 × (OAT − ISA)
 */
internal fun VehicleState.densityAltitudeFt(nowMs: Long): Int? {
    val baro = com.openrs.dash.data.BoostRule.baroKpa(this, nowMs) ?: return null
    val ambientAt = fieldLastUpdateMs["ambientTempC"] ?: return null
    if (ambientAt > nowMs || tempAvail(ambientTempC, "ambientTempC", nowMs) != TempAvail.AVAILABLE) return null
    val pressureHpa = baro * 10.0  // kPa → hPa
    val pa = 145442.16 * (1 - Math.pow(pressureHpa / 1013.25, 0.190284))
    val isa = 15.0 - 0.001981 * pa
    return (pa + 120.0 * (ambientTempC - isa)).toInt()
}

/** Density altitude (computed in feet) in the altitude unit; null until baro and ambient are known. */
internal fun densityAltitudeText(p: UserPrefs, ft: Int?): String? = ft?.let { p.altitudeFt(it.toDouble()).text }

/**
 * TIP (absolute kPa) against measured baro in the boost unit (#207); absolute in the air-pressure unit when baro isn't
 * known. Shared by POWER and the Custom Dashboard.
 */
internal fun tipText(vs: VehicleState, p: UserPrefs, absKpa: Double, nowMs: Long): String =
    com.openrs.dash.data.BoostRule.gaugeVsBaro(vs, absKpa, nowMs)?.let { g -> p.boostGauge(g).text } ?: p.airAbs(absKpa).text

/**
 * POWER's mixture panel: the chosen mixture unit leads (actual, desired), the other form is the third cell (#464).
 * Values are (label, value, unit); the unit prints only with a value.
 */
internal fun mixturePanel(p: UserPrefs, vs: VehicleState, nowMs: Long, ph: String): List<Triple<String, String, String>> {
    // F434 supplies the measured mixture in both units. F444 has its own reply and expiry.
    val actual = vs.afrActual.takeIf { it >= 0 && PolledFreshness.isLive(vs, "afrActual", nowMs) }
    val desired = vs.afrDesired.takeIf { it >= 0 && PolledFreshness.isLive(vs, "afrDesired", nowMs) }
    fun row(label: String, shown: Shown?) = Triple(label, shown?.value ?: ph, shown?.unit.orEmpty())
    return listOf(
        row("${p.mixtureWord} ACTUAL", actual?.let { p.mixtureFromAfr(it) }),
        row("${p.mixtureWord} DESIRED", desired?.let { p.mixtureFromAfr(it) }),
        row(p.mixtureOtherWord, actual?.let { p.mixtureOtherFromAfr(it) }),
    )
}
