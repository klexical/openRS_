package com.openrs.dash.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.traversalIndex
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openrs.dash.ui.anim.Sparkline
import kotlin.math.roundToInt
import com.openrs.dash.ui.anim.cardGlow

// ═══════════════════════════════════════════════════════════════════════════
// INSTRUMENT PANEL — design-pass building blocks (DRIVE + THERMAL)
// ═══════════════════════════════════════════════════════════════════════════
// Colour rule: readings render in ink; data marks (sparklines, bar fills, pedal fill) take the neutral DataMark; the
// paint accent marks brand / control elements only (selected chips, buttons); Warn and Orange appear only when a reading
// crosses an existing threshold. A dashboard that is amber at rest can't make a real warning stand out.

/** Threshold state of one reading. COLD / STALE / NONE are informational, never alarms. */
enum class Level { NORMAL, COLD, WARN, CRIT, STALE, NONE }

val Level.isAlert: Boolean get() = this == Level.WARN || this == Level.CRIT

/** Value colour for a [Level]: ink when normal, semantic colours only for WARN / CRIT. */
fun levelColor(level: Level): Color = when (level) {
    Level.NORMAL -> Frost
    Level.COLD   -> Mid
    Level.WARN   -> Warn
    Level.CRIT   -> Orange
    Level.STALE, Level.NONE -> Dim
}

/**
 * A ThresholdBar's fill: amber / orange past a limit, the neutral [DataMarkMid] inside the limits (never the paint, so a
 * Race Red or Deep Orange paint can't look like an alert), faint [Mid] while cold, nothing without a reading.
 */
fun thresholdFillColor(level: Level): Color = when (level) {
    Level.WARN, Level.CRIT -> levelColor(level)
    Level.NORMAL -> DataMarkMid
    Level.COLD -> Mid.copy(alpha = 0.55f)
    else -> Color.Transparent
}

/** Worst alert across readings (CRIT > WARN > anything else → NORMAL). */
fun worstLevel(levels: Iterable<Level>): Level = when {
    levels.any { it == Level.CRIT } -> Level.CRIT
    levels.any { it == Level.WARN } -> Level.WARN
    else -> Level.NORMAL
}

/**
 * Temperature level from the preset's warn / crit limits (UserPrefs) and its availability.
 * COLD reuses the existing "below 60 % of warn" band from [tempColorShade].
 */
fun tempLevel(tempC: Double, warnC: Double, critC: Double, avail: TempAvail): Level = when {
    avail == TempAvail.STALE     -> Level.STALE
    avail != TempAvail.AVAILABLE -> Level.NONE
    tempC >= critC               -> Level.CRIT
    tempC >= warnC               -> Level.WARN
    tempC < warnC * 0.6          -> Level.COLD
    else                         -> Level.NORMAL
}

/**
 * Tyre pressure state (psi, whatever the display unit) from the user's Low / Warn / High thresholds — the one
 * classification THERMAL's tyre cards and DRIVE's alerts share: < Low critical, < Warn caution, > High critical.
 */
internal fun tireLevel(psi: Double, lowThreshold: Double, warnThreshold: Double, highThreshold: Double) = when {
    psi < 0              -> Level.NONE
    psi < lowThreshold   -> Level.CRIT
    psi < warnThreshold  -> Level.WARN
    psi > highThreshold  -> Level.CRIT
    else                 -> Level.NORMAL
}

/** A tyre DRIVE should mention. LOW / CAUTION = under-inflated, HIGH = over-inflated. */
internal enum class TyreIssue { LOW, CAUTION, HIGH }

/**
 * DRIVE's tyre alerts from [tireLevel]: the lowest tyre if it is under Warn / Low (as before), plus the highest
 * tyre if it is over High. Under-inflation is listed first; missing readings (< 0) are ignored.
 */
internal fun tyreIssues(
    pressures: List<Pair<String, Double>>, low: Double, warn: Double, high: Double,
): List<Triple<String, Double, TyreIssue>> {
    val known = pressures.filter { it.second >= 0 }
    return buildList {
        known.minByOrNull { it.second }?.let { (pos, psi) ->
            when (tireLevel(psi, low, warn, high)) {
                Level.CRIT -> if (psi < low) add(Triple(pos, psi, TyreIssue.LOW))
                Level.WARN -> add(Triple(pos, psi, TyreIssue.CAUTION))
                else -> {}
            }
        }
        known.maxByOrNull { it.second }?.let { (pos, psi) ->
            if (tireLevel(psi, low, warn, high) == Level.CRIT && psi > high) add(Triple(pos, psi, TyreIssue.HIGH))
        }
    }
}

/** THERMAL's tyre imbalance trigger: ≥ 4 psi between the highest and lowest known tyre (unchanged, unit-independent). */
internal const val TYRE_IMBALANCE_PSI = 4.0

/**
 * The imbalance chip text, or null below the trigger (#232). The spread is a pressure DIFFERENCE in psi, shown in the
 * selected unit — 4 psi reads "4.0 PSI" or "0.28 BAR" (it used to print the psi number with the BAR label: "4.0 BAR").
 */
internal fun tyreImbalanceText(spreadPsi: Double, p: UserPrefs): String? =
    if (spreadPsi < TYRE_IMBALANCE_PSI) null else "PRESSURE IMBALANCE ${p.displayTire(spreadPsi)} ${p.tireLabel}"

/** Instrument card fill: flat white on DAY (separated by a hairline, not a shadow), Surf2 at night. */
val InstrumentFill: Color get() = if (isDayModeNow()) Surf else Surf2

/** Shared card surface. The edge tints (and thickens) only for WARN / CRIT. */
fun Modifier.instrumentSurface(level: Level = Level.NORMAL, radius: Dp = Tokens.CardRadius): Modifier {
    val shape = RoundedCornerShape(radius)
    val alert = level.isAlert
    val day = isDayModeNow()
    val edge = when (level) {
        Level.CRIT -> Orange.copy(alpha = borderAlpha(0.6f))
        Level.WARN -> Warn.copy(alpha = borderAlpha(0.45f))
        else       -> if (day) Brd.copy(alpha = 0.75f) else Brd.copy(alpha = 0.15f)
    }
    return this
        .then(if (day) Modifier else Modifier.cardGlow(cornerRadius = radius))
        .background(InstrumentFill, shape)
        // A light wash only — the edge, telltales and values carry the state (DAY used to hit 15 %).
        .then(if (alert) Modifier.background(levelColor(level).copy(alpha = if (day) 0.07f else 0.04f), shape) else Modifier)
        .border(if (alert) 1.dp else Tokens.CardBorder, edge, shape)
}

/** Card / section caption — one size and tracking everywhere on the instrument screens. */
@Composable fun InstrumentLabel(text: String, modifier: Modifier = Modifier, color: Color = Dim, fit: Boolean = false) =
    MonoLabel(text, 10.sp, color, letterSpacing = 0.5.sp, modifier = modifier, fit = fit)

/**
 * Supporting text (PEAK, LIMIT, units, torque detail). Same family as the captions, tighter
 * tracking and full-strength Dim — the old 8–9 sp, alpha-muted lines were unreadable at arm's length.
 */
@Composable fun InstrumentMeta(text: String, modifier: Modifier = Modifier, color: Color = Dim, fit: Boolean = false) =
    MonoLabel(text, 10.sp, color, letterSpacing = 0.2.sp, modifier = modifier, fit = fit)

/** Telltale glyph (res/drawable/ic_tt_*) tinted to its state. */
@Composable fun Telltale(@DrawableRes icon: Int, tint: Color, size: Dp = 14.dp, contentDescription: String? = null) =
    Icon(painterResource(icon), contentDescription, Modifier.size(size), tint = tint)

/**
 * Primary live readout (DRIVE hero row): caption + unit on one line, a value box of fixed
 * height so baselines line up across a row, trend line, peak. Long-press shows the session
 * peak for 3 s (same gesture as the old HeroCard).
 */
@Composable fun InstrumentHero(
    label: String,
    unit: String,
    value: String,
    modifier: Modifier = Modifier,
    valueColor: Color = Frost,
    valueSize: TextUnit = 32.sp,
    valueBox: Dp = 46.dp,
    peak: String? = null,
    peakHoldValue: String? = null,
    spark: List<Float>? = null,
    sparkColor: Color = DataMarkMid,
    level: Level = Level.NORMAL,
    /** Optional symbol before the caption (sheet family) and its treatment. */
    icon: RsIcon? = null,
    iconTone: IconTone = level.iconTone(),
) {
    var hold by remember { mutableStateOf(false) }
    LaunchedEffect(hold) { if (hold) { kotlinx.coroutines.delay(3000); hold = false } }
    val haptic = LocalHapticFeedback.current
    val holdModifier = if (peakHoldValue != null) Modifier.pointerInput(Unit) {
        detectTapGestures(onLongPress = {
            haptic.performHapticFeedback(HapticFeedbackType.LongPress); hold = true
        })
    } else Modifier
    Column(
        modifier.then(holdModifier)
            .instrumentSurface(level, Tokens.HeroRadius)
            .padding(horizontal = 12.dp, vertical = 12.dp)
    ) {
        HeroCaption(if (hold) "PEAK" else label, if (hold) Frost else Dim, unit, icon, iconTone)
        Box(Modifier.fillMaxWidth().height(valueBox), contentAlignment = Alignment.BottomCenter) {
            // Never taller than its box: at font 2.0 the phone's size made the digits taller than the 46 dp box, which cut
            // them ("24.5", "4339" at 360 dp). Below that the size is the phone's, as before.
            val shownSize = with(LocalDensity.current) {
                if (valueSize.toPx() <= valueBox.toPx()) valueSize else (valueBox.toPx() * 0.9f).toSp()
            }
            DriveNum(if (hold && peakHoldValue != null) peakHoldValue else value, shownSize, valueColor, Modifier.fillMaxWidth())
        }
        Spacer(Modifier.height(8.dp))
        if (spark != null && spark.size >= 2) {
            Sparkline(spark, sparkColor, Modifier.fillMaxWidth().height(18.dp), strokeWidth = 1.5.dp, fillAlpha = 0.12f)
        } else Spacer(Modifier.height(18.dp))
        Spacer(Modifier.height(6.dp))
        FitLabel(peak ?: "", 10.sp, letterSpacing = 0.2.sp, modifier = Modifier.fillMaxWidth())
    }
}

/** Least space between a hero's caption and its unit (#508: "ENGINERPM" at 360 dp, font 1.3). */
internal val HERO_CAPTION_GAP = 4.dp

/**
 * How far a one-line label must shrink to fit: 1 when [needPx] fits in [roomPx], else just under the ratio (3 % spare
 * for rounding, as [DriveNum]). Never above 1: the user's font size is the ceiling, never a target to grow to (#293).
 */
internal fun shrinkToFit(needPx: Float, roomPx: Float): Float =
    if (roomPx.isInfinite() || needPx <= roomPx || needPx <= 0f) 1f else (roomPx / needPx * 0.97f).coerceIn(0f, 1f)

/**
 * A hero's caption row: caption (and its symbol) left, unit right, on one line with at least [HERO_CAPTION_GAP] between
 * them. Where both don't fit at the user's font size (360 dp at font 1.3, any phone at 2.0), caption and unit are drawn
 * smaller together, just enough, never wrapped or cut (#293, #508). The row keeps their full line height, so the three
 * heroes' value boxes stay level. A plain layout, not BoxWithConstraints: the hero row sizes by intrinsics.
 */
@Composable private fun HeroCaption(caption: String, captionColor: Color, unit: String, icon: RsIcon?, iconTone: IconTone) =
    Layout(
        content = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                // 12 dp: inside the caption's line height, so the value box doesn't move
                if (icon != null) { TelemetryIcon(icon, iconTone, 14.dp); Spacer(Modifier.width(4.dp)) }
                InstrumentLabel(caption, color = captionColor)
            }
            InstrumentMeta(unit)
        },
        modifier = Modifier.fillMaxWidth(),
    ) { measurables, constraints ->
        val loose = Constraints(maxHeight = constraints.maxHeight)
        val cap = measurables[0].measure(loose)
        val unitP = measurables[1].measure(loose)
        val gap = HERO_CAPTION_GAP.roundToPx()
        val room = constraints.maxWidth
        val scale = if (room == Constraints.Infinity) 1f
            else shrinkToFit((cap.width + unitP.width).toFloat(), (room - gap).toFloat())
        val width = if (room == Constraints.Infinity) cap.width + gap + unitP.width else room
        val height = maxOf(cap.height, unitP.height).coerceIn(constraints.minHeight, constraints.maxHeight)
        layout(width, height) {
            fun Placeable.at(x: Int) {
                val y = (height - this.height) / 2
                if (scale == 1f) place(x, y)
                else placeWithLayer(x, y) { scaleX = scale; scaleY = scale; transformOrigin = TransformOrigin(0f, 0.5f) }
            }
            cap.at(0)
            unitP.at(width - (unitP.width * scale).roundToInt())
        }
    }

/**
 * A one-line label (JetBrains Mono, as [MonoLabel]) that never wraps or cuts: at the user's font size where it fits,
 * else drawn smaller, just enough to fit the width it is given (#293: "THROTTLE", "PEAK 4339" and the tab names at
 * font 2.0). With [fitHeight] it also fits the height it is given, on the font's own line height rather than the
 * theme's body line height (the tab bar's fixed 48 dp).
 */
@Composable fun FitLabel(
    text: String,
    fontSize: TextUnit,
    color: Color = Dim,
    fontWeight: FontWeight = FontWeight.Normal,
    letterSpacing: TextUnit = 0.2.sp,
    modifier: Modifier = Modifier,
    fitHeight: Boolean = false,
) = Text(
    text, color = textColor(color), fontSize = fontSize, fontFamily = JetBrainsMonoFamily, fontWeight = fontWeight,
    letterSpacing = letterSpacing, maxLines = 1, softWrap = false,
    style = if (fitHeight) LocalTextStyle.current.copy(lineHeight = TextUnit.Unspecified) else LocalTextStyle.current,
    modifier = modifier.shrinkToFit(fitHeight),
)

/**
 * Measures the element at its own size and, where that is wider (or, with [fitHeight], taller) than the room, draws it
 * scaled down just enough ([shrinkToFit]) from its start edge. Reports the drawn size, so its bounds are what shows.
 */
internal fun Modifier.shrinkToFit(fitHeight: Boolean = false): Modifier = layout { measurable, constraints ->
    val p = measurable.measure(Constraints(maxHeight = if (fitHeight) Constraints.Infinity else constraints.maxHeight))
    val sw = if (constraints.hasBoundedWidth) shrinkToFit(p.width.toFloat(), constraints.maxWidth.toFloat()) else 1f
    val sh = if (fitHeight && constraints.hasBoundedHeight) shrinkToFit(p.height.toFloat(), constraints.maxHeight.toFloat()) else 1f
    val scale = minOf(sw, sh)
    val w = (p.width * scale).roundToInt().coerceIn(constraints.minWidth, constraints.maxWidth)
    val h = (if (fitHeight) (p.height * scale).roundToInt() else p.height).coerceIn(constraints.minHeight, constraints.maxHeight)
    layout(w, h) {
        if (scale == 1f) p.place(0, (h - p.height) / 2)
        else p.placeWithLayer(0, ((h - p.height * scale) / 2).roundToInt()) {
            scaleX = scale; scaleY = scale; transformOrigin = TransformOrigin(0f, 0f)
        }
    }
}

/**
 * Compact reading inside a status panel: telltale + caption, value, optional sub-tag.
 * The telltale and value only take colour when the reading is in a WARN / CRIT state.
 */
@Composable fun StatusCell(
    icon: RsIcon,
    label: String,
    value: String,
    level: Level,
    modifier: Modifier = Modifier,
    /** Tag under the value (STALE / LOW / …); null = no tag line at all. */
    sub: String? = null,
) {
    Column(modifier) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            // The sheet's two-tone symbol while normal; the whole glyph takes an alert / unavailable colour
            TelemetryIcon(icon, level.iconTone(), 16.dp, contentDescription = label)
            Spacer(Modifier.width(5.dp))
            InstrumentLabel(label)
        }
        Spacer(Modifier.height(4.dp))
        DataNum(value, 20.sp, levelColor(level))
        if (sub != null) MonoLabel(sub, 9.sp, if (level.isAlert) levelColor(level) else Dim,
            if (level.isAlert) FontWeight.Bold else FontWeight.Normal, letterSpacing = 0.3.sp)
    }
}

/** One alert in the DRIVE status panel — only rendered when something is actually wrong. */
@Composable fun AlertChip(text: String, level: Level, @DrawableRes icon: Int? = null) {
    val c = levelColor(level)
    Row(
        Modifier
            .background(c.copy(alpha = pillBgAlpha(0.12f)), RoundedCornerShape(6.dp))
            .border(Tokens.CardBorder, c.copy(alpha = borderAlpha(0.5f)), RoundedCornerShape(6.dp))
            .padding(horizontal = 8.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (icon != null) { Telltale(icon, c, 13.dp); Spacer(Modifier.width(5.dp)) }
        MonoLabel(text, 10.sp, alertChipInk(level, isDayModeNow()), FontWeight.Bold, letterSpacing = 0.3.sp)
    }
}

/**
 * Text colour of an [AlertChip]. A muted (STALE / NONE) chip on DAY takes [Mid]: [Dim] on the chip's own [Dim] fill is
 * about 4.0 : 1 there, under the 4.5 : 1 that text needs (#307). Every other chip keeps its level colour, as before.
 */
internal fun alertChipInk(level: Level, day: Boolean): Color =
    if (day && (level == Level.STALE || level == Level.NONE)) Mid else levelColor(level)

/**
 * Temperature scale, read like a tachometer: the track shows a faint caution zone (warn → crit) and
 * a redline zone (≥ crit) so the limits are recognisable before they're reached; the fill is the
 * reading. Warn mark = thin amber line, crit mark = taller orange line that rises above the bar.
 * Scale tops out at 115 % of crit; [peakC] adds a session-peak dot. [ThresholdLegend] explains it.
 */
@Composable fun ThresholdBar(
    tempC: Double,
    warnC: Double,
    critC: Double,
    level: Level,
    modifier: Modifier = Modifier,
    peakC: Double? = null,
) {
    val max = critC * 1.15
    val fill = thresholdFillColor(level)
    val track = Surf3
    val day = isDayModeNow()
    val cautionZone = Warn.copy(alpha = if (day) 0.20f else 0.12f)
    val redZone = Orange.copy(alpha = if (day) 0.22f else 0.20f)
    val warnMark = Warn.copy(alpha = 0.85f)
    val critMark = if (level == Level.CRIT) Orange else Orange.copy(alpha = 0.8f)
    val peakDot = Frost.copy(alpha = 0.8f)
    Canvas(modifier.fillMaxWidth().height(14.dp)) {
        val barH = 6.dp.toPx()
        val y = (size.height - barH) / 2f
        val r = CornerRadius(barH / 2f)
        fun x(c: Double) = (c / max).toFloat().coerceIn(0f, 1f) * size.width
        drawRoundRect(track, Offset(0f, y), Size(size.width, barH), r)
        drawRect(cautionZone, Offset(x(warnC), y), Size(x(critC) - x(warnC), barH))
        drawRoundRect(redZone, Offset(x(critC), y), Size(size.width - x(critC), barH), r)
        if (tempC > 0 && fill != Color.Transparent) drawRoundRect(fill, Offset(0f, y), Size(x(tempC), barH), r)
        val thin = 1.5.dp.toPx()
        drawRect(warnMark, Offset(x(warnC) - thin / 2f, y - 2.dp.toPx()), Size(thin, barH + 4.dp.toPx()))
        val thick = 2.5.dp.toPx()
        drawRect(critMark, Offset(x(critC) - thick / 2f, 0f), Size(thick, size.height))
        if (peakC != null && peakC > 0) drawCircle(peakDot, 2.dp.toPx(), Offset(x(peakC), size.height / 2f))
    }
}

/**
 * Key for [ThresholdBar] marks — with the active preset's values in the user's unit, or (null)
 * as a generic key under a group of bars that each have their own limits.
 */
@Composable fun ThresholdLegend(warn: String?, crit: String?, modifier: Modifier = Modifier) {
    // Each key whole; a key that doesn't fit beside the others goes to the next line (at 360 dp, font 2.0 "CRIT 239°F"
    // was squeezed to one letter per line)
    androidx.compose.foundation.layout.FlowRow(
        modifier, horizontalArrangement = Arrangement.spacedBy(12.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        if (warn == null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(5.dp).background(Frost.copy(alpha = 0.8f), androidx.compose.foundation.shape.CircleShape))
                Spacer(Modifier.width(5.dp))
                InstrumentMeta("PEAK")
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(width = 2.dp, height = 10.dp).background(Warn.copy(alpha = 0.85f)))
            Spacer(Modifier.width(5.dp))
            InstrumentMeta(if (warn != null) "WARN $warn" else "WARN", fit = true)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(width = 3.dp, height = 12.dp).background(Orange))
            Spacer(Modifier.width(5.dp))
            InstrumentMeta(if (crit != null) "CRIT $crit" else "CRIT", fit = true)
        }
    }
}

/**
 * A caption at the start and a note at the end of one line, as a Row with a weighted spacer between them; where both
 * don't fit side by side (large font sizes) the note goes to the next line, whole, instead of the two running together
 * ("WHEEL SPEEDS (mph)SHOW SLIP Δ", "LOW ALERT < 30.0 psiTPMS just now" at 360 dp, font 2.0).
 */
@Composable fun SplitRow(modifier: Modifier = Modifier, start: @Composable () -> Unit, end: @Composable () -> Unit) =
    androidx.compose.foundation.layout.FlowRow(
        modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
        itemVerticalAlignment = Alignment.CenterVertically,
    ) { start(); end() }

/** Centred caption + value used in the DRIVE chassis panel readout row. */
@Composable fun MiniReadout(label: String, value: String, modifier: Modifier = Modifier, valueColor: Color = Frost) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        InstrumentLabel(label)
        Spacer(Modifier.height(3.dp))
        DataNum(value, 16.sp, if (value.startsWith("—")) Dim else valueColor)
    }
}

/** Thin vertical divider between cells of an instrument panel. */
@Composable fun PanelDivider(modifier: Modifier = Modifier) =
    Box(modifier.width(1.dp).height(44.dp).background(Brd.copy(alpha = borderAlpha(0.5f))))

/**
 * The large-text layout (#810, owner's rule): the phone's font size is [LARGE_TEXT_FONT_SCALE] or more and the screen is
 * narrow for it, under [LARGE_TEXT_TEXT_WIDTH_DP] once its width in dp is divided by the font size (a 360 dp phone at
 * 1.5 is 240). Grids then take fewer columns instead of drawing single captions smaller, which put different sizes side by
 * side. A wide landscape screen (an 800 dp head unit is 400 at 2.0) keeps its layout.
 */
internal fun isLargeTextLayout(fontScale: Float, screenWidthDp: Int): Boolean =
    fontScale >= LARGE_TEXT_FONT_SCALE && screenWidthDp / fontScale < LARGE_TEXT_TEXT_WIDTH_DP

internal const val LARGE_TEXT_FONT_SCALE = 1.5f
internal const val LARGE_TEXT_TEXT_WIDTH_DP = 400f

/** [isLargeTextLayout] for this screen and the phone's font size. */
@Composable fun isLargeTextLayout(): Boolean =
    isLargeTextLayout(LocalDensity.current.fontScale, androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp)

/** One reading in a [ReadoutGrid]: caption, value (with its unit), optional tag and trend line. */
internal data class Readout(
    val label: String,
    val value: String,
    val color: Color = Color.Unspecified,
    val sub: String? = null,
    val spark: List<Float>? = null,
    /** A unit on its own small line under the value (#787: "0.52 US gal" wrapped onto two centred lines). */
    val unit: String? = null,
)

/**
 * A [ReadoutGrid] caption, at least 4 dp clear of the next column (#593: "FUEL USED" met "ECONOMY" on TRIP at 360 dp,
 * font 1.3). A caption that fits its column, on one line or wrapped between words, is [InstrumentLabel] as before. Only a
 * word wider than the column steps down in size, never smaller than it draws at the phone's default font size (nor
 * below half its size), and then to leave at least 12 dp to the next column: a shrunk caption filling its column read as one phrase with its neighbour
 * ("VCT INTAKE VCT EXHAUST" on PERF at font 1.3). Never clipped: a capped single line would cut it silently.
 */
@Composable private fun ReadoutLabel(text: String) {
    androidx.compose.foundation.layout.BoxWithConstraints(Modifier.padding(end = 4.dp)) {
        val measurer = androidx.compose.ui.text.rememberTextMeasurer()
        // Material's Text style underneath, as InstrumentLabel draws it: the same line height and font padding
        val base = androidx.compose.material3.LocalTextStyle.current.merge(
            fontFamily = JetBrainsMonoFamily, fontSize = 10.sp, letterSpacing = 0.5.sp,
        )
        fun width(s: String, scale: Float) = measurer.measure(
            s, base.copy(fontSize = base.fontSize * scale, letterSpacing = base.letterSpacing * scale),
            maxLines = 1, softWrap = false,
        ).size.width
        val words = text.split(' ').filter { it.isNotEmpty() }
        // A blank caption has no word: it fits as it is
        fun widest(scale: Float) = words.maxOfOrNull { width(it, scale) } ?: 0
        if (widest(1f) <= constraints.maxWidth) {
            InstrumentLabel(text)
        } else {
            // The widest word fits with 8 dp more room (12 dp to the next column). Width is close to linear in size:
            // start from the ratio, then step down until it fits or reaches the floor.
            val d = LocalDensity.current
            val room = constraints.maxWidth - with(d) { 8.dp.roundToPx() }
            val floor = (1f / d.fontScale).coerceIn(0.5f, 1f)
            var scale = (room.toFloat() / widest(1f)).coerceIn(floor, 1f)
            while (scale > floor && widest(scale) > room) scale = (scale - 0.02f).coerceAtLeast(floor)
            androidx.compose.material3.Text(
                text, color = textColor(Dim), fontFamily = JetBrainsMonoFamily,
                fontSize = base.fontSize * scale, letterSpacing = base.letterSpacing * scale,
            )
        }
    }
}

/**
 * A section's readings as one instrument panel (was one card per value). Rows of equal-width
 * columns; null = empty slot. [captions] inserts a sub-heading before the given row index.
 * [dense] (TRIP's live panel under the map) tightens spacing and the value size, not the captions;
 * [footer] adds content inside the same panel after the rows.
 */
@Composable internal fun ReadoutGrid(
    rows: List<List<Readout?>>, level: Level = Level.NORMAL, captions: Map<Int, String> = emptyMap(),
    dense: Boolean = false, footer: (@Composable () -> Unit)? = null,
) {
    // Large text (#810): two readings per row, each sub-heading moved with its row
    val (rows, captions) = if (isLargeTextLayout() && rows.any { it.size > 2 }) {
        val out = mutableListOf<List<Readout?>>(); val caps = mutableMapOf<Int, String>()
        rows.forEachIndexed { i, row ->
            captions[i]?.let { caps[out.size] = it }
            row.filterNotNull().chunked(2).forEach { out += if (it.size == 2) it else it + null }
        }
        out to caps
    } else rows to captions
    Column(
        Modifier.fillMaxWidth().instrumentSurface(level)
            .padding(horizontal = 14.dp, vertical = if (dense) 10.dp else 12.dp),
        verticalArrangement = Arrangement.spacedBy(if (dense) 8.dp else 12.dp)
    ) {
        rows.forEachIndexed { i, row ->
            captions[i]?.let { InstrumentLabel(it, color = Mid) }
            // Captions in a row of their own, so the values start level when one caption wraps (#593: FUEL USED at 1.3).
            // TalkBack still reads each caption with its value: the traversal indexes put them back in pairs.
            Column(Modifier.semantics { isTraversalGroup = true }) {
                Row(Modifier.fillMaxWidth()) {
                    row.forEachIndexed { c, r ->
                        Box(Modifier.weight(1f).semantics { isTraversalGroup = true; traversalIndex = 2f * c }) {
                            if (r != null) ReadoutLabel(r.label)
                        }
                    }
                }
                Spacer(Modifier.height(2.dp))
                Row(Modifier.fillMaxWidth()) {
                    row.forEachIndexed { c, r ->
                        Column(Modifier.weight(1f).semantics { isTraversalGroup = true; traversalIndex = 2f * c + 1 }) {
                            if (r != null) {
                                val placeholder = r.value.startsWith("—")
                                // 4 dp clear of the next column: a value as wide as its column met the next one
                                // ("2140 psi728 ft" on PERF at 360 dp, font 2.0); a wider one wraps between words.
                                // The last column has the panel's own margin. A one-word value never breaks: it is
                                // drawn smaller just enough to fit ("NORM|AL" in the replay at font 2.0, #293).
                                val oneWord = r.value.none { it.isWhitespace() }
                                DataNum(r.value, if (dense) 16.sp else 18.sp,
                                    if (placeholder) Dim else if (r.color == Color.Unspecified) Frost else r.color,
                                    (if (c < row.lastIndex) Modifier.padding(end = 4.dp) else Modifier)
                                        .then(if (oneWord) Modifier.shrinkToFit() else Modifier),
                                    textAlign = if (oneWord) TextAlign.Start else TextAlign.Center)
                                r.unit?.let { InstrumentMeta(it) }
                                r.sub?.let { MonoLabel(it, 9.sp, WarnInk, letterSpacing = 0.2.sp) }
                                if (r.spark != null && !placeholder) {
                                    Spacer(Modifier.height(3.dp))
                                    com.openrs.dash.ui.anim.Sparkline(
                                        data = r.spark,
                                        lineColor = if (r.color == Color.Unspecified || r.color == Frost) DataMarkMid else r.color,
                                        modifier = Modifier.fillMaxWidth().padding(end = 10.dp).height(16.dp),
                                        strokeWidth = 1.dp, fillAlpha = 0.12f
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    footer?.invoke()
    }
}
