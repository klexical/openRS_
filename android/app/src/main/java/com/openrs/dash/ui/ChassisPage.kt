package com.openrs.dash.ui

import com.openrs.dash.ui.units.speedUnitText
import com.openrs.dash.ui.units.tyre
import com.openrs.dash.ui.units.torque
import com.openrs.dash.ui.units.tyreReading
import com.openrs.dash.ui.units.torqueUnitText
import com.openrs.dash.ui.units.torqueValue
import com.openrs.dash.ui.units.speedDelta
import com.openrs.dash.ui.units.enginePressureMbar
import com.openrs.dash.ui.units.engineUnitText
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import com.openrs.dash.data.VehicleState
import com.openrs.dash.data.tyreDifferencePsi
import com.openrs.dash.ui.anim.CarDiagram
import com.openrs.dash.ui.anim.GForcePlot
import com.openrs.dash.ui.anim.RingBuffer
import com.openrs.dash.ui.anim.SteeringBar
import com.openrs.dash.ui.anim.TOPDOWN_ASPECT
import com.openrs.dash.ui.anim.WHEEL_ANCHORS
import com.openrs.dash.data.thermalBandForTire
import com.openrs.dash.data.ThermalBand
import com.openrs.dash.R
import com.openrs.dash.ui.anim.tyreStateColor
import com.openrs.dash.ui.Tokens.CardBorder
import com.openrs.dash.ui.Tokens.PagePad
import kotlin.math.abs
import kotlin.math.roundToInt

// ═══════════════════════════════════════════════════════════════════════════
// Chassis composables (v3.0: CHASSIS tab dropped — UnifiedChassisSection now
// rendered by TempsPage (THERMAL tab); GForceSection rendered by PerfPage).
// ═══════════════════════════════════════════════════════════════════════════

// ═══════════════════════════════════════════════════════════════════════════
// UNIFIED CHASSIS SECTION — Tires & AWD merged ("Neon Connect" layout)
//
// Layout:  [FL card]          [RS wireframe]          [FR card]
//          [RL card]          (diamond markers)       [RR card]
//                    ⚠ LOW TIRE PRESSURE
//          ────────── AWD ──────────
//          [torque bar] [metrics] [temps] [clutch]
// ═══════════════════════════════════════════════════════════════════════════
@Composable fun UnifiedChassisSection(vs: VehicleState, p: UserPrefs) {
    // The user's TPMS thresholds (Settings → UNITS) — Low / Warn / High, all of them (Warn and High were 34 / 50 psi here).
    val lowThreshold = p.tireLowPsi.asTyreLimit()
    val warnThreshold = p.tireWarnPsi.asTyreLimit()
    val highThreshold = p.tireHighPsi.asTyreLimit()

    // One view per wheel (FL, FR, RL, RR): the pressure state counts only while that wheel's own reading is current.
    // Cards, wheel tints, lead lines, the panel edge and the chips all read these; the 1 s clock ages a held reading
    // (and lets a reading go stale) without waiting for another frame.
    val nowMs = wallClockMs()
    fun view(position: String, psi: Double, tag: String) =
        vs.tyreView(position, psi, tag, lowThreshold, warnThreshold, highThreshold, nowMs)
    val tyreFL = view("Front Left", vs.tirePressLF, "tirePressLF")
    val tyreFR = view("Front Right", vs.tirePressRF, "tirePressRF")
    val tyreRL = view("Rear Left", vs.tirePressLR, "tirePressLR")
    val tyreRR = view("Rear Right", vs.tirePressRR, "tirePressRR")
    val tyres = listOf(tyreFL, tyreFR, tyreRL, tyreRR)
    val panel = tyrePanel(tyres)

    // Animated lead-line colours: the pressure state of a current reading, muted for a held or missing one
    val flColor by animateColorAsState(
        tyreStateColor(tyreFL, lowThreshold, warnThreshold, highThreshold), tween(400), label = "flC"
    )
    val frColor by animateColorAsState(
        tyreStateColor(tyreFR, lowThreshold, warnThreshold, highThreshold), tween(400), label = "frC"
    )
    val rlColor by animateColorAsState(
        tyreStateColor(tyreRL, lowThreshold, warnThreshold, highThreshold), tween(400), label = "rlC"
    )
    val rrColor by animateColorAsState(
        tyreStateColor(tyreRR, lowThreshold, warnThreshold, highThreshold), tween(400), label = "rrC"
    )

    // Deltas
    val deltaLF = tpmsDeltaText(vs.tirePressLF, vs.session.tireStartLF, p)
    val deltaRF = tpmsDeltaText(vs.tirePressRF, vs.session.tireStartRF, p)
    val deltaLR = tpmsDeltaText(vs.tirePressLR, vs.session.tireStartLR, p)
    val deltaRR = tpmsDeltaText(vs.tirePressRR, vs.session.tireStartRR, p)

    val panelLevel = panel.level

    SectionLabel("TYRES")
    Column(
        Modifier.fillMaxWidth()
            .instrumentSurface(panelLevel)
            .padding(horizontal = 12.dp, vertical = 12.dp)
    ) {
        // ── Cards flanking the top-down RS artwork; each tyre is tinted by its own state ──
        // Position tracking for connector lead lines
        var rowRoot by remember { mutableStateOf(Offset.Zero) }
        var diagRoot by remember { mutableStateOf(Offset.Zero) }
        var diagSz by remember { mutableStateOf(IntSize.Zero) }
        var flEdge by remember { mutableStateOf(Offset.Zero) }
        var frEdge by remember { mutableStateOf(Offset.Zero) }
        var rlEdge by remember { mutableStateOf(Offset.Zero) }
        var rrEdge by remember { mutableStateOf(Offset.Zero) }
        var colH by remember { mutableStateOf(0) }

        // The car takes the width the tyre cards don't need (each keeps ≥ 86 dp — "25.8 psi" on one line inside an
        // alert border), up to the cards' column height, so it grows without stretching or making the panel taller.
        BoxWithConstraints {
                val density = LocalDensity.current
                val byWidth = maxWidth - 86.dp * 2 - 4.dp * 2
                val byHeight = with(density) { colH.toDp() } * TOPDOWN_ASPECT
                val diagW = (if (colH > 0) minOf(byWidth, byHeight) else byWidth).coerceIn(120.dp, 200.dp)
                Row(
                    Modifier.fillMaxWidth()
                        .onGloballyPositioned { rowRoot = it.positionInRoot() },
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    // Left column: FL + RL
                    Column(
                        Modifier.weight(1f).onSizeChanged { colH = it.height },
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Box(Modifier.onGloballyPositioned {
                            val r = it.positionInRoot()
                            flEdge = Offset(r.x - rowRoot.x + it.size.width, r.y - rowRoot.y + it.size.height / 2f)
                        }) {
                            TyreCell("FL", tyreFL, p, panel.currentSpreadPsi, vs.wheelSpeedFL, vs.tireTempLF,
                                vs.tempAvail(vs.tireTempLF, "tireTempLF", nowMs), deltaLF, live = vs.isConnected)
                        }
                        Box(Modifier.onGloballyPositioned {
                            val r = it.positionInRoot()
                            rlEdge = Offset(r.x - rowRoot.x + it.size.width, r.y - rowRoot.y + it.size.height / 2f)
                        }) {
                            TyreCell("RL", tyreRL, p, panel.currentSpreadPsi, vs.wheelSpeedRL, vs.tireTempLR,
                                vs.tempAvail(vs.tireTempLR, "tireTempLR", nowMs), deltaLR, live = vs.isConnected)
                        }
                    }

                    // Center: RS wireframe with diamond markers + F/R bar
                    CarDiagram(
                        tyres = tyres,
                        prefs = p,
                        modifier = Modifier.width(diagW).aspectRatio(TOPDOWN_ASPECT)
                            .onGloballyPositioned {
                                diagRoot = it.positionInRoot()
                                diagSz = it.size
                            }
                    )

                    // Right column: FR + RR
                    Column(
                        Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Box(Modifier.onGloballyPositioned {
                            val r = it.positionInRoot()
                            frEdge = Offset(r.x - rowRoot.x, r.y - rowRoot.y + it.size.height / 2f)
                        }) {
                            TyreCell("FR", tyreFR, p, panel.currentSpreadPsi, vs.wheelSpeedFR, vs.tireTempRF,
                                vs.tempAvail(vs.tireTempRF, "tireTempRF", nowMs), deltaRF, live = vs.isConnected)
                        }
                        Box(Modifier.onGloballyPositioned {
                            val r = it.positionInRoot()
                            rrEdge = Offset(r.x - rowRoot.x, r.y - rowRoot.y + it.size.height / 2f)
                        }) {
                            TyreCell("RR", tyreRR, p, panel.currentSpreadPsi, vs.wheelSpeedRR, vs.tireTempRR,
                                vs.tempAvail(vs.tireTempRR, "tireTempRR", nowMs), deltaRR, live = vs.isConnected)
                        }
                    }
                }

                // Connector lead lines: tire cards → diamond markers
                if (diagSz.width > 0) {
                    Canvas(Modifier.matchParentSize()) {
                        val diagOff = Offset(diagRoot.x - rowRoot.x, diagRoot.y - rowRoot.y)
                        val dW = diagSz.width.toFloat()
                        val dH = diagSz.height.toFloat()
                        val stroke = 1.dp.toPx()

                        // A held reading's lead line is dashed, like its banded wheel
                        val dash = PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 3.dp.toPx()))
                        fun connectLine(edge: Offset, anchorIdx: Int, color: Color) {
                            if (edge == Offset.Zero) return
                            val a = WHEEL_ANCHORS[anchorIdx]
                            val diamond = Offset(diagOff.x + dW * a.xFraction,
                                                  diagOff.y + dH * a.yFraction)
                            val held = tyres[anchorIdx].stale
                            drawLine(color.copy(alpha = if (held) 0.6f else 0.3f), edge, diamond, strokeWidth = stroke,
                                pathEffect = if (held) dash else null)
                        }

                        connectLine(flEdge, 0, flColor)
                        connectLine(frEdge, 1, frColor)
                        connectLine(rlEdge, 2, rlColor)
                        connectLine(rrEdge, 3, rrColor)
                    }
                }
        }

        // ── Low pressure / imbalance warnings: current readings only; a held low reading is a muted fact with its age ──
        val imbalance = tyreImbalanceText(panel.currentSpreadPsi, p)
        val wasLow = panel.staleLowText
        if (panel.liveLow.isNotEmpty() || imbalance != null || wasLow != null) {
            Spacer(Modifier.height(10.dp))
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (panel.liveLow.isNotEmpty())
                    AlertChip("${panel.liveLow.joinToString(", ").uppercase()} LOW", Level.CRIT, R.drawable.ic_tt_tyre)
                else if (imbalance != null)
                    AlertChip(imbalance, Level.WARN, R.drawable.ic_tt_tyre)
                if (wasLow != null) AlertChip(wasLow, Level.STALE, R.drawable.ic_tt_tyre)
            }
        }

        // ── TPMS footer: low-pressure alert threshold + last updated ──
        Spacer(Modifier.height(10.dp))
        SplitRow(
            // This is the low-pressure alert (UserPrefs.tireLowPsi), not a recommended pressure.
            start = { InstrumentMeta("LOW ALERT < ${p.tyreReading(lowThreshold)} ${p.tireLabel}") },
            end = { InstrumentMeta(tpmsFooterText(vs.tpmsLastUpdate, nowMs, vs.fieldAgeMs("tpmsLastUpdate", nowMs))) },
        )

        // ── Wheel Rotation Counts (CAN 0x1E0) ──
        val hasRotation = vs.wheelRotFL > 0 || vs.wheelRotFR > 0 || vs.wheelRotRL > 0 || vs.wheelRotRR > 0
        if (hasRotation) {
            Spacer(Modifier.height(10.dp))
            Box(Modifier.fillMaxWidth().height(1.dp).background(Brd.copy(alpha = borderAlpha(0.4f))))
            Spacer(Modifier.height(8.dp))
            InstrumentLabel("WHEEL ROTATION")
            Spacer(Modifier.height(4.dp))
            Row(Modifier.fillMaxWidth()) {
                MiniReadout("FL", "${vs.wheelRotFL}", Modifier.weight(1f))
                MiniReadout("FR", "${vs.wheelRotFR}", Modifier.weight(1f))
                MiniReadout("RL", "${vs.wheelRotRL}", Modifier.weight(1f))
                MiniReadout("RR", "${vs.wheelRotRR}", Modifier.weight(1f))
            }
        }
    }

    // ── AWD Drivetrain Section (always visible) ──
    AwdMetrics(vs, p)
}

/** Time of the most recent pressure reply from the BCM, not the sensor's radio transmission (#232). */
internal fun tpmsFooterText(lastUpdateMs: Long, nowMs: Long, ageMs: Long? = null): String {
    if (lastUpdateMs <= 0L) return "TPMS awaiting data"
    if (lastUpdateMs > nowMs || (ageMs != null && ageMs < 0)) return "TPMS age unknown"
    val ago = (ageMs ?: (nowMs - lastUpdateMs)) / 1000
    return when {
        ago < 5    -> "TPMS just now"
        ago < 60   -> "TPMS ${ago}s ago"
        ago < 3600 -> "TPMS ${ago / 60}m ago"
        else       -> "TPMS ${ago / 3600}h ago"
    }
}

private fun tyreTempColor(tempC: Double): Color = when (thermalBandForTire(tempC)) {
    ThermalBand.COLD     -> Mid
    ThermalBand.NOMINAL  -> Frost
    ThermalBand.HOT      -> Warn
    ThermalBand.CRITICAL -> Orange
}

// ═══════════════════════════════════════════════════════════════════════════
// TYRE CELL — pressure (hero), temperature, wheel speed, pressure change
// ═══════════════════════════════════════════════════════════════════════════
@Composable
private fun TyreCell(
    label: String,
    tyre: TyreView,
    p: UserPrefs,
    currentSpreadPsi: Double,
    wheelSpeedKph: Double,
    tempC: Double,
    tempAvail: TempAvail,
    deltaText: String,
    /** Adapter connected — wheel speed is a per-frame reading, so offline it shows "—" (pressure / temp go STALE). */
    live: Boolean = true,
) {
    // The card's edge, fill, caption and value colour follow the CURRENT state only; a held value is muted
    val psi = tyre.psi
    val level = tyre.level
    val speedStr = if (live) com.openrs.dash.ui.anim.formatWheelSpeed(wheelSpeedKph, p)
                   else "— " + p.speedUnitText
    val animTireTemp by animateColorAsState(tyreTempColor(tempC), tween(400), label = "tireTC")
    val stale = tyre.stale

    BoxWithConstraints(Modifier.fillMaxWidth()) {
    // Narrow columns (360 dp phones) use the short form so every card keeps a one-line caption.
    val short = maxWidth < 116.dp
    val positionName = when (label) {
        "FL" -> if (short) "FRONT L" else "FRONT LEFT"; "FR" -> if (short) "FRONT R" else "FRONT RIGHT"
        "RL" -> if (short) "REAR L" else "REAR LEFT";   "RR" -> if (short) "REAR R" else "REAR RIGHT"
        else -> label
    }
    Column(
        Modifier.fillMaxWidth()
            .background(if (level.isAlert) levelColor(level).copy(alpha = 0.08f) else Surf3.copy(alpha = if (isDayModeNow()) 0.45f else 0.6f),
                RoundedCornerShape(10.dp))
            .border(if (level.isAlert) 1.dp else CardBorder,
                if (level.isAlert) levelColor(level).copy(alpha = borderAlpha(0.5f)) else Brd.copy(alpha = borderAlpha(0.2f)),
                RoundedCornerShape(10.dp))
            .padding(horizontal = 8.dp, vertical = 8.dp)
    ) {
        InstrumentLabel(positionName, color = if (level.isAlert) levelColor(level) else Dim, fit = true)
        // The unit beside the pressure, or under it where both don't fit the card (at font 2.0 "psi" stacked one letter
        // per line)
        androidx.compose.foundation.layout.FlowRow(itemVerticalAlignment = Alignment.Bottom) {
            // At large font scales sp is non-linear. Fit the measured glyphs so a precise value keeps its last digits.
            val pressure = if (psi < 0) "—" else p.tyreReading(psi, currentSpreadPsi = if (tyre.current) currentSpreadPsi else 0.0)
            DriveNum(pressure, 26.sp, if (stale) Dim else levelColor(level),
                Modifier.shrinkToFit(fitHeight = true), textAlign = TextAlign.Start)
            InstrumentMeta(p.tireLabel, Modifier.padding(start = 3.dp, bottom = 4.dp))
        }
        val statusInk = when {
            stale -> WarnInk
            level.isAlert -> levelColor(level)
            else -> Dim
        }
        // Keep CAUTION intact at 360 dp and double font size. Give a non-empty delta its own line.
        InstrumentMeta(tyreStatusText(tyre, deltaText), color = statusInk, fit = !stale)
        if (level.isAlert && deltaText.isNotBlank()) InstrumentMeta(deltaText, fit = true)
        // The last-sensor report and the wheel pressure can arrive minutes apart.
        if (tempAvail == TempAvail.AVAILABLE || tempAvail == TempAvail.STALE) {
            DataNum(p.displayTemp(tempC) + p.tempLabel, 16.sp, if (tempAvail == TempAvail.STALE) Dim else animTireTemp)
            if (tempAvail == TempAvail.STALE) InstrumentMeta("TEMP STALE", color = WarnInk, fit = true)
        }
        InstrumentMeta(speedStr)
    }
    }
}

// ═══════════════════════════════════════════════════════════════════════════
// AWD METRICS — rear axle diagram + data cells
// ═══════════════════════════════════════════════════════════════════════════
@Composable
private fun AwdMetrics(held: VehicleState, p: UserPrefs) {
    // Disconnected: torque / pump / clutch / wheel-speed dynamics render at rest; temps stay, marked STALE.
    val vs = held.liveOrRest()
    // Left = the neutral data mark, right = its mid tier: never the paint (green reads as "OK" everywhere else in the app,
    // and a Race Red / Deep Orange paint read as an alert).
    val mark = DataMark
    val rightColor = DataMarkMid
    val density = LocalDensity.current
    // The diagram's figures at most at font 1.3: larger, "4 lb·ft" ran past the screen's edge (pictureTextDensity)
    val pictureDensity = pictureTextDensity()
    val fontResolver = androidx.compose.ui.platform.LocalFontFamilyResolver.current
    val layoutDirection = androidx.compose.ui.platform.LocalLayoutDirection.current
    val textMeasurer = if (pictureDensity === density) rememberTextMeasurer()
        else androidx.compose.runtime.remember(pictureDensity, fontResolver, layoutDirection) {
            androidx.compose.ui.text.TextMeasurer(fontResolver, pictureDensity, layoutDirection)
        }
    val total = vs.totalRearTorque
    val avgF = (vs.wheelSpeedFL + vs.wheelSpeedFR) / 2
    val avgR = (vs.wheelSpeedRL + vs.wheelSpeedRR) / 2
    val frDelta = avgR - avgF
    val lrDelta = vs.wheelSpeedRR - vs.wheelSpeedRL

    // Precompute labels for the diagram
    // Offline: no live torque — dashes, not an at-rest "F 100 / R 0 · 0 Nm".
    val live = vs.isConnected
    val leftNm = if (live) p.torque(vs.awdLeftTorque).text else "— ${p.torqueUnitText}"
    val rightNm = if (live) p.torque(vs.awdRightTorque).text else "— ${p.torqueUnitText}"
    // PTU / RDU / clutch temperatures live in THERMAL's DRIVETRAIN panel — the diagram shows torque only.

    // Clutch engagement: the drawing's scale, full at 1000 Nm per side (a display choice, not a rating of the unit).
    val clutchRefNm = 1000.0
    val leftEngageTarget = (vs.awdLeftTorque / clutchRefNm).toFloat().coerceIn(0f, 1f)
    val rightEngageTarget = (vs.awdRightTorque / clutchRefNm).toFloat().coerceIn(0f, 1f)
    val leftEngage by animateFloatAsState(
        targetValue = leftEngageTarget,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMediumLow
        ),
        label = "leftEngage"
    )
    val rightEngage by animateFloatAsState(
        targetValue = rightEngageTarget,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMediumLow
        ),
        label = "rightEngage"
    )

    val labelStyle = remember(density) {
        TextStyle(
            fontFamily = ShareTechMono, fontSize = with(density) { 10.sp },
            color = Dim, fontWeight = FontWeight.Normal, textAlign = TextAlign.Center
        )
    }
    val valueStyle = remember(density) {
        TextStyle(
            fontFamily = ShareTechMono, fontSize = with(density) { 13.sp },
            color = Frost, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center
        )
    }
    val tempStyle = remember(density) {
        TextStyle(
            fontFamily = ShareTechMono, fontSize = with(density) { 11.sp },
            color = Frost.copy(alpha = 0.8f), fontWeight = FontWeight.Normal, textAlign = TextAlign.Center
        )
    }

    SectionLabel("AWD")
    Column(Modifier.fillMaxWidth().instrumentSurface().padding(horizontal = 12.dp, vertical = 12.dp)) {

    // ── Rear axle diagram ──
    Canvas(
        Modifier.fillMaxWidth().height(150.dp)
    ) {
        val w = size.width
        val h = size.height
        val midY = h * 0.54f
        val shaftStroke = 3.dp.toPx()
        val propStroke = 2.dp.toPx()

        // ── Component positions ──
        val wheelR = 14.dp.toPx()
        val rduW = 54.dp.toPx()
        val rduH = 34.dp.toPx()
        val cltW = 16.dp.toPx()
        val cltH = 22.dp.toPx()
        val ptuW = 42.dp.toPx()
        val ptuH = 22.dp.toPx()

        val leftWheelX = wheelR + 6.dp.toPx()
        val rightWheelX = w - wheelR - 6.dp.toPx()
        val rduX = w / 2f
        val rduLeft = rduX - rduW / 2f
        val rduRight = rduX + rduW / 2f
        val cltLX = rduLeft - 30.dp.toPx()
        val cltRX = rduRight + 30.dp.toPx()
        val ptuCenterX = rduX
        val ptuY = midY - rduH / 2f - 36.dp.toPx()

        // ── Torque arrows (behind components) ──
        val leftPct = if (total > 0) (vs.awdLeftTorque / total).toFloat() else 0.5f
        val maxArrowW = 8.dp.toPx()
        val leftArrowW = (maxArrowW * leftPct.coerceIn(0.1f, 1f))
        val rightArrowW = (maxArrowW * (1f - leftPct).coerceIn(0.1f, 1f))

        // Left torque arrow: RDU → left wheel
        drawRect(
            color = mark.copy(alpha = 0.25f),
            topLeft = Offset(leftWheelX + wheelR + 4.dp.toPx(), midY - leftArrowW / 2f),
            size = androidx.compose.ui.geometry.Size(
                cltLX - cltW / 2f - leftWheelX - wheelR - 4.dp.toPx(), leftArrowW
            )
        )
        drawRect(
            color = mark.copy(alpha = 0.25f),
            topLeft = Offset(cltLX + cltW / 2f, midY - leftArrowW / 2f),
            size = androidx.compose.ui.geometry.Size(
                rduLeft - cltLX - cltW / 2f, leftArrowW
            )
        )

        // Right torque arrow: RDU → right wheel
        drawRect(
            color = rightColor.copy(alpha = 0.25f),
            topLeft = Offset(rduRight, midY - rightArrowW / 2f),
            size = androidx.compose.ui.geometry.Size(
                cltRX - cltW / 2f - rduRight, rightArrowW
            )
        )
        drawRect(
            color = rightColor.copy(alpha = 0.25f),
            topLeft = Offset(cltRX + cltW / 2f, midY - rightArrowW / 2f),
            size = androidx.compose.ui.geometry.Size(
                rightWheelX - wheelR - 4.dp.toPx() - cltRX - cltW / 2f, rightArrowW
            )
        )

        // ── Half-shafts (axle lines) ──
        // Left shaft: wheel → clutch
        drawLine(Dim, Offset(leftWheelX + wheelR, midY),
            Offset(cltLX - cltW / 2f, midY), strokeWidth = shaftStroke)
        // Left shaft: clutch → RDU
        drawLine(Dim, Offset(cltLX + cltW / 2f, midY),
            Offset(rduLeft, midY), strokeWidth = shaftStroke)
        // Right shaft: RDU → clutch
        drawLine(Dim, Offset(rduRight, midY),
            Offset(cltRX - cltW / 2f, midY), strokeWidth = shaftStroke)
        // Right shaft: clutch → wheel
        drawLine(Dim, Offset(cltRX + cltW / 2f, midY),
            Offset(rightWheelX - wheelR, midY), strokeWidth = shaftStroke)

        // ── Propshaft (vertical: PTU bottom-center → RDU top-center) ──
        drawLine(Dim,
            Offset(ptuCenterX, ptuY + ptuH / 2f),
            Offset(rduX, midY - rduH / 2f),
            strokeWidth = propStroke)

        // ── PTU box ──
        drawRoundRect(
            color = Surf3,
            topLeft = Offset(ptuCenterX - ptuW / 2f, ptuY - ptuH / 2f),
            size = androidx.compose.ui.geometry.Size(ptuW, ptuH),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(4.dp.toPx())
        )
        drawRoundRect(
            color = Brd,
            topLeft = Offset(ptuCenterX - ptuW / 2f, ptuY - ptuH / 2f),
            size = androidx.compose.ui.geometry.Size(ptuW, ptuH),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(4.dp.toPx()),
            style = Stroke(width = 1.dp.toPx())
        )
        val ptuLabel = textMeasurer.measure("PTU", labelStyle)
        drawText(ptuLabel, topLeft = Offset(ptuCenterX - ptuLabel.size.width / 2f,
            ptuY - ptuLabel.size.height / 2f))

        // No front/rear % above the PTU: rear-unit Nm ÷ engine torque is not a physical split (#226, withdrawn)

        // ── RDU box ──
        drawRoundRect(
            color = Surf3,
            topLeft = Offset(rduLeft, midY - rduH / 2f),
            size = androidx.compose.ui.geometry.Size(rduW, rduH),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(6.dp.toPx())
        )
        drawRoundRect(
            color = mark.copy(alpha = 0.5f),
            topLeft = Offset(rduLeft, midY - rduH / 2f),
            size = androidx.compose.ui.geometry.Size(rduW, rduH),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(6.dp.toPx()),
            style = Stroke(width = 1.dp.toPx())
        )
        val rduLabel = textMeasurer.measure("RDU", labelStyle)
        drawText(rduLabel, topLeft = Offset(rduX - rduLabel.size.width / 2f,
            midY - rduLabel.size.height / 2f))

        // ── Clutch packs ──
        // Engagement-driven: fill alpha + stroke intensity scale with delivered torque.
        // At rest: dim Surf2 fill with faint stroke; under load: bright colored fill
        // showing active torque vectoring on that side.
        val cltCornerR = androidx.compose.ui.geometry.CornerRadius(3.dp.toPx())

        // Left clutch — base (neutral) layer + engagement overlay
        drawRoundRect(
            color = Surf2,
            topLeft = Offset(cltLX - cltW / 2f, midY - cltH / 2f),
            size = androidx.compose.ui.geometry.Size(cltW, cltH),
            cornerRadius = cltCornerR
        )
        if (leftEngage > 0.01f) {
            drawRoundRect(
                color = mark.copy(alpha = 0.15f + 0.70f * leftEngage),
                topLeft = Offset(cltLX - cltW / 2f, midY - cltH / 2f),
                size = androidx.compose.ui.geometry.Size(cltW, cltH),
                cornerRadius = cltCornerR
            )
        }
        drawRoundRect(
            color = mark.copy(alpha = 0.35f + 0.50f * leftEngage),
            topLeft = Offset(cltLX - cltW / 2f, midY - cltH / 2f),
            size = androidx.compose.ui.geometry.Size(cltW, cltH),
            cornerRadius = cltCornerR,
            style = Stroke(width = (1f + leftEngage).dp.toPx())
        )

        // Right clutch — base (neutral) layer + engagement overlay
        drawRoundRect(
            color = Surf2,
            topLeft = Offset(cltRX - cltW / 2f, midY - cltH / 2f),
            size = androidx.compose.ui.geometry.Size(cltW, cltH),
            cornerRadius = cltCornerR
        )
        if (rightEngage > 0.01f) {
            drawRoundRect(
                color = rightColor.copy(alpha = 0.15f + 0.70f * rightEngage),
                topLeft = Offset(cltRX - cltW / 2f, midY - cltH / 2f),
                size = androidx.compose.ui.geometry.Size(cltW, cltH),
                cornerRadius = cltCornerR
            )
        }
        drawRoundRect(
            color = rightColor.copy(alpha = 0.35f + 0.50f * rightEngage),
            topLeft = Offset(cltRX - cltW / 2f, midY - cltH / 2f),
            size = androidx.compose.ui.geometry.Size(cltW, cltH),
            cornerRadius = cltCornerR,
            style = Stroke(width = (1f + rightEngage).dp.toPx())
        )

        // ── Wheels ──
        // Left wheel
        drawCircle(color = Surf3, radius = wheelR, center = Offset(leftWheelX, midY))
        drawCircle(color = mark.copy(alpha = 0.5f), radius = wheelR,
            center = Offset(leftWheelX, midY), style = Stroke(width = 2.dp.toPx()))
        drawCircle(color = mark.copy(alpha = 0.3f), radius = wheelR * 0.4f,
            center = Offset(leftWheelX, midY))

        // Right wheel
        drawCircle(color = Surf3, radius = wheelR, center = Offset(rightWheelX, midY))
        drawCircle(color = rightColor.copy(alpha = 0.5f), radius = wheelR,
            center = Offset(rightWheelX, midY), style = Stroke(width = 2.dp.toPx()))
        drawCircle(color = rightColor.copy(alpha = 0.3f), radius = wheelR * 0.4f,
            center = Offset(rightWheelX, midY))

        // ── Torque value labels below wheels ──
        val leftNmM = textMeasurer.measure(leftNm, valueStyle.copy(color = mark))
        // Kept inside the diagram: centred under a wheel, a long figure at a large font ran past the card's edge
        fun inside(x: Float, w: Int) = x.coerceIn(0f, maxOf(0f, size.width - w))
        drawText(leftNmM, topLeft = Offset(inside(leftWheelX - leftNmM.size.width / 2f, leftNmM.size.width),
            midY + wheelR + 6.dp.toPx()))

        val rightNmM = textMeasurer.measure(rightNm, valueStyle.copy(color = rightColor))
        drawText(rightNmM, topLeft = Offset(inside(rightWheelX - rightNmM.size.width / 2f, rightNmM.size.width),
            midY + wheelR + 6.dp.toPx()))
    }

    // ── Readouts below the diagram (temps are in DRIVETRAIN) ──
    val (rows, hydraulicsFrom) = awdDetailRows(vs, p, live, wallClockMs())
    Spacer(Modifier.height(4.dp))
    Box(Modifier.fillMaxWidth().height(1.dp).background(Brd.copy(alpha = borderAlpha(0.4f))))
    Spacer(Modifier.height(10.dp))
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        rows.forEachIndexed { i, row ->
            if (i == hydraulicsFrom) InstrumentLabel("CLUTCH HYDRAULICS", color = Mid)
            Row(Modifier.fillMaxWidth()) {
                row.forEach { (label, value, unit) ->
                    Column(Modifier.weight(1f)) {
                        if (label.isNotEmpty()) {
                            InstrumentLabel(label, Modifier.padding(end = 4.dp), fit = true)
                            Row(verticalAlignment = Alignment.Bottom) {
                                DataNum(value, 18.sp, if (value.startsWith("—")) Dim else Frost)
                                if (unit.isNotEmpty() && !value.startsWith("—")) {
                                    Spacer(Modifier.width(3.dp))
                                    InstrumentMeta(unit, Modifier.padding(bottom = 2.dp), fit = true)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    }
}

/** Sample at most once per 100 ms of vector receipts. Other traffic cannot extend a trace. */
internal class GForceTrail {
    private val history = RingBuffer<Pair<Float, Float>?>(120)
    private var observed: com.openrs.dash.data.GVector? = null
    private var plottedAt: Long? = null
    private var segment = Any()

    /** The trail and both animation targets break at the same boundary, before throttling. */
    fun observe(vector: com.openrs.dash.data.GVector?): Any {
        val previous = observed
        observed = vector
        if (previous != null && (vector == null || !vector.follows(previous))) {
            history.push(null)
            plottedAt = null
            segment = Any()
        }
        val last = plottedAt
        if (vector != null && (last == null || vector.sampleMs - last >= 100L)) {
            history.push(vector.lateral.toFloat() to vector.longitudinal.toFloat())
            plottedAt = vector.sampleMs
        }
        return segment
    }

    fun points() = history.toList()
}

@Composable fun GForceSection(held: VehicleState, onReset: () -> Unit) {
    val vs = held.liveOrRest()   // held last-frame G / yaw / steer must not read as live
    val live = vs.isConnected
    val reach = vs.session.gReach
    val vector = if (live) vs.controlReceipts.gVector else null
    val trail = remember(telemetrySessionKey(), live, vs.controlReceipts.peaksResetNanos) { GForceTrail() }
    val segment = trail.observe(vector)
    val dot = key(segment) {
        vector?.let {
            val lat by animateFloatAsState(it.lateral.toFloat(), spring(stiffness = Spring.StiffnessHigh), label = "latG")
            val lon by animateFloatAsState(it.longitudinal.toFloat(), spring(stiffness = Spring.StiffnessHigh), label = "lonG")
            lat to lon
        }
    }
    // Live or review: changes only on a tap of the chart, never by itself (a view that flips at every stop is not
    // predictable on a mount)
    var review by rememberSaveable { mutableStateOf(false) }

    SectionLabel("G-FORCE & DYNAMICS")
    Column(Modifier.fillMaxWidth().instrumentSurface().padding(horizontal = 12.dp, vertical = 12.dp)) {
        // The chart is always square (equal g per dp on both axes) and its side comes from the screen alone: the card's
        // width on a phone, 320 dp on wide layouts. It never resizes with readings. The four readings sit in the
        // corners the circle leaves free.
        val maxSide = if (isWideLayout()) 320.dp else 360.dp
        val plotModifier = Modifier.widthIn(max = maxSide).fillMaxWidth().aspectRatio(1f)
            .align(Alignment.CenterHorizontally)
        // The chart's words at most at font 1.3: larger, they ran over each other in the fixed square (pictureTextDensity)
        androidx.compose.runtime.CompositionLocalProvider(LocalDensity provides pictureTextDensity()) {
            Box(
                plotModifier.clickable(
                    enabled = live, role = Role.Button,
                    onClickLabel = if (review) "Show the live view" else "Show the session review",
                ) { review = !review },
            ) {
                GForcePlot(
                    dot = dot,
                    trail = trail.points(),
                    reach = reach,
                    review = review && live,
                    modifier = Modifier.fillMaxSize(),
                    isConnected = live,
                )
                val corners = gForceCorners(vs, review && live)
                GForceCorner(corners[0], Alignment.TopStart)
                GForceCorner(corners[1], Alignment.TopEnd)
                GForceCorner(corners[2], Alignment.BottomStart)
                GForceCorner(corners[3], Alignment.BottomEnd)
            }
            Spacer(Modifier.height(6.dp))
            SteeringBar(
                angleDeg = vs.steeringAngle.toFloat(),
                largestLeftDeg = reach.steerLeft,
                largestRightDeg = reach.steerRight,
                modifier = Modifier.widthIn(max = maxSide).fillMaxWidth().padding(horizontal = 18.dp)   // the circle's width
                    .align(Alignment.CenterHorizontally),
                isConnected = live,
                review = review,
            )
        }
        Spacer(Modifier.height(6.dp))
        InstrumentMeta(
            "VERT G " + if (live) "%.2f".format(vs.verticalG) else "— —",
            Modifier.align(Alignment.CenterHorizontally),
        )
        Spacer(Modifier.height(8.dp))
        // One line at every font size: at 2.0 it wrapped to two and moved RESET PEAKS (FitLabel shrinks it instead)
        InstrumentLabel(gForceHint(live, review), Modifier.align(Alignment.CenterHorizontally), fit = true)
        Spacer(Modifier.height(10.dp))
        Box(
            Modifier.fillMaxWidth().heightIn(min = 44.dp)
                .background(Surf3.copy(alpha = 0.6f), RoundedCornerShape(8.dp))
                .clickable(onClickLabel = "Reset session peaks") { onReset() },
            contentAlignment = Alignment.Center
        ) {
            InstrumentLabel("↺  RESET PEAKS", color = Mid)
        }
    }
}

/** One corner of the G-force chart: a caption, the large value, and a small second line. */
internal data class GForceCornerText(val label: String, val value: String, val sub: String)

/** The line under the chart that says which view is showing and how to change it. */
internal fun gForceHint(live: Boolean, review: Boolean): String = when {
    !live -> ConnectWords.NOT_CONNECTED_SHORT
    review -> "REVIEW · TAP CHART FOR LIVE"
    else -> "LIVE · TAP CHART FOR REVIEW"
}

/**
 * The chart's four corners, in the order top-left, top-right, bottom-left, bottom-right: lateral, longitudinal, combined
 * g and yaw rate. Live shows the reading large with the session peak under it; [review] swaps them. Disconnected, every
 * value is a dash and no peak shows (a held last frame must not read as live).
 *
 * Readings are magnitudes with no L / R or ACC / BRK letter: which sign of 0x180's lateral g is a right-hand turn, and of
 * 0x160's longitudinal g is acceleration, has no named source and is not confirmed on the car. Steering's sign has one
 * (the DBC's SteeringAngleSign), so SteeringBar keeps L / R.
 */
internal fun gForceCorners(vs: VehicleState, review: Boolean): List<GForceCornerText> {
    if (!vs.isConnected) return listOf("LAT G", "LON G", "COMBINED", "YAW °/s").map { GForceCornerText(it, "— —", "") }
    val reach = vs.session.gReach
    fun g(v: Double) = "%.2f".format(abs(v))
    fun corner(label: String, liveText: String, peakText: String) =
        if (review) GForceCornerText("PEAK $label", peakText, "LIVE $liveText")
        else GForceCornerText(label, liveText, "PEAK $peakText")
    return listOf(
        corner("LAT G", g(vs.lateralG), g(vs.session.peakLateralG)),
        corner("LON G", g(vs.longitudinalG), g(vs.session.peakLongitudinalG)),
        corner("COMBINED", vs.combinedG?.let(::g) ?: "— —", g(reach.peakCombined.toDouble())),
        corner("YAW °/s", "%.1f".format(abs(vs.yawRate)), "%.1f".format(reach.peakYaw)),
    )
}

@Composable private fun BoxScope.GForceCorner(text: GForceCornerText, corner: Alignment) {
    val end = corner == Alignment.TopEnd || corner == Alignment.BottomEnd
    val bottom = corner == Alignment.BottomStart || corner == Alignment.BottomEnd
    Column(
        Modifier.align(corner).semantics(mergeDescendants = true) {},
        horizontalAlignment = if (end) Alignment.End else Alignment.Start,
    ) {
        val label = @Composable { InstrumentLabel(text.label) }
        val sub = @Composable { InstrumentMeta(text.sub, color = Mid) }
        if (bottom) sub() else label()
        DataNum(text.value, 26.sp, if (text.value.startsWith("—")) Dim else Frost)
        if (bottom) label() else sub()
    }
}

/**
 * The change since the session's first reading under a tyre (#509): in the tyre unit with its unit text, through the
 * units formatter ("▲ +0.07 bar", "▼ -10 kPa"). Shown only when the change is over 0.5 psi, compared in psi whatever the
 * unit; blank without a start or a current reading.
 */
internal fun tpmsDeltaText(currentPsi: Double, startPsi: Double, p: UserPrefs): String {
    if (startPsi < 0 || currentPsi <= 0) return ""
    val delta = tyreDifferencePsi(currentPsi, startPsi)
    if (abs(delta) <= 0.5) return ""
    val shown = p.tyre(delta).text
    return if (delta > 0) "\u25B2 +$shown" else "\u25BC $shown"
}

/**
 * THERMAL AWD readouts below the diagram (pure, so availability rules are JVM-testable): rows of (label, value, unit)
 * and the index of the first CLUTCH HYDRAULICS row. REQ L / REQ R (AWD DIDs 0x1E90 / 0x1E91, candidates) each show
 * from their own freshness stamp — reported once, then "—" when stale (90 s, the AWD poll rule) or offline; never
 * gated on another field. The retired 0x2C0 "AWD MAX" (no DBC signal, #226) is not shown.
 */
internal fun awdDetailRows(vs: VehicleState, p: UserPrefs, live: Boolean, nowMs: Long):
        Pair<List<List<Triple<String, String, String>>>, Int> {
    val avgF = (vs.wheelSpeedFL + vs.wheelSpeedFR) / 2
    val avgR = (vs.wheelSpeedRL + vs.wheelSpeedRR) / 2
    val spdLabel = p.speedUnitText
    val lrDisp = p.speedDelta(vs.wheelSpeedRR - vs.wheelSpeedRL).value
    val frDisp = p.speedDelta(avgR - avgF).value
    fun dyn(v: String) = if (live) v else "—"   // per-frame dynamics: no rest values offline
    fun req(value: Double, tag: String): String {
        val age = vs.fieldAgeMs(tag, nowMs) ?: return "—"
        return if (live && age in 0L..AWD_POLL_STALE_MS) p.torqueValue(value) else "—"
    }
    val reqReported = vs.fieldLastUpdateMs.containsKey("awdReqTorqueL") || vs.fieldLastUpdateMs.containsKey("awdReqTorqueR")
    val rows = buildList {
        // No "REAR L/R" share: it read as a torque split nobody has confirmed (owner, UI review item 33); the diagram
        // above shows the left and right torques in Nm
        add(listOf(
            Triple("L/R Δ", dyn(lrDisp), spdLabel),
            Triple("F/R Δ", dyn(frDisp), spdLabel),
            Triple("", "", ""),
        ))
        if (reqReported) add(listOf(
            Triple("REQ L", req(vs.awdReqTorqueL, "awdReqTorqueL"), p.torqueUnitText),
            Triple("REQ R", req(vs.awdReqTorqueR, "awdReqTorqueR"), p.torqueUnitText),
            Triple("", "", ""),
        ))
        // Per-clutch hydraulic actuators (0x1E9E/9F current, 0x1ED1/D2 pressure) + pump
        val hasClutchCur  = vs.awdClutchCurL > -900 || vs.awdClutchCurR > -900
        val hasClutchPres = vs.awdClutchPressureL >= 0 || vs.awdClutchPressureR >= 0
        if (hasClutchCur || vs.awdPumpCurrent > 0) add(listOf(
            Triple("CURRENT L", if (vs.awdClutchCurL > -900) "%.1f".format(vs.awdClutchCurL) else "—", "A"),
            Triple("CURRENT R", if (vs.awdClutchCurR > -900) "%.1f".format(vs.awdClutchCurR) else "—", "A"),
            Triple("PUMP", if (live && vs.awdPumpCurrent > 0) "%.1f".format(vs.awdPumpCurrent) else "—", "A"),
        ))
        if (hasClutchPres) add(listOf(
            Triple("PRESSURE L", if (vs.awdClutchPressureL >= 0) p.enginePressureMbar(vs.awdClutchPressureL).value else "—", p.engineUnitText),
            Triple("PRESSURE R", if (vs.awdClutchPressureR >= 0) p.enginePressureMbar(vs.awdClutchPressureR).value else "—", p.engineUnitText),
            Triple("", "", ""),
        ))
    }
    return rows to (if (reqReported) 2 else 1)
}

/** AWD module DIDs are polled about every 37 s — the same 90 s staleness as the AWD temperatures. */
internal const val AWD_POLL_STALE_MS = 90_000L
