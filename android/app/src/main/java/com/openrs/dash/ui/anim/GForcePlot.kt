package com.openrs.dash.ui.anim

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openrs.dash.data.GReach
import com.openrs.dash.ui.Dim
import com.openrs.dash.ui.Frost
import com.openrs.dash.ui.JetBrainsMonoFamily
import com.openrs.dash.ui.LocalThemeAccent
import com.openrs.dash.ui.textMutedAlpha
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/** One lit cell of a direction wedge spans this much combined g. */
internal const val G_CELL = 0.125f

/** Degrees one direction sector covers on the chart. */
internal const val G_SECTOR_DEG = 360f / GReach.SECTORS

/** The outer ring starts at 0.50 g and steps out in quarters of a g. */
internal fun gForceScale(peakG: Float): Float =
    max(0.5f, ceil(peakG * 4f - 1e-4f) / 4f)

/** An axis can set a peak without a simultaneous reading on the other axis.
 * Fit every marker without combining measurements from different moments. */
internal fun gForceScale(reach: GReach): Float = gForceScale(
    maxOf(reach.peakCombined, maxOf(reach.peakLeft, reach.peakRight), maxOf(reach.peakAccel, reach.peakBrake))
)

/** The chart's circle inside its canvas, px. */
internal data class GForceCircle(val cx: Float, val cy: Float, val radius: Float)

/**
 * The chart's top and bottom labels, as the app has always shown them (the owner's choice, #689). That 0x160's positive
 * longitudinal g is acceleration has no named source and is not confirmed on the car; a car check settles it.
 */
internal const val G_LABEL_LON_POSITIVE = "ACCEL ↑"
internal const val G_LABEL_LON_NEGATIVE = "BRAKE ↓"

/** The circle is centred in the canvas; [labelBand] is kept clear above and below it for the ACCEL / BRAKE labels. */
internal fun gForceCircle(width: Float, height: Float, labelBand: Float): GForceCircle =
    GForceCircle(width / 2f, height / 2f, max(0f, min(width, height) / 2f - labelBand))

/**
 * Canvas angle (degrees clockwise from 3 o'clock, y down) where [sector]'s wedge starts; it sweeps [G_SECTOR_DEG] from
 * there. The wedge is centred on the direction [GReach.sectorOf] gives that sector: 0 left, 6 brake (down), 12 right,
 * 18 accel (up).
 */
internal fun gSectorStartAngle(sector: Int): Float = 180f - sector * G_SECTOR_DEG - G_SECTOR_DEG / 2f

/**
 * The round G-force chart: rings every 0.25 g out to [gForceScale], one wedge per direction lit cell by cell as far as the
 * session has reached ([reach]), the live dot with its short trail, and ACCEL / BRAKE at the top and bottom (the wording the
 * app has always shown, kept by the owner's choice; the direction is unconfirmed on the car, see [G_LABEL_LON_POSITIVE]).
 *
 * X = lateral g (positive right), Y = longitudinal g (positive up). [review] brightens the wedges and marks the
 * peak along each half-axis and the largest combined reading; the trail then shows as dots. Disconnected, only the dimmed
 * rings and an "awaiting data" line draw, so a parked chart never reads as a live trace.
 */
@Composable
fun GForcePlot(
    dot: Pair<Float, Float>?,
    trail: List<Pair<Float, Float>?>,
    reach: GReach,
    review: Boolean,
    modifier: Modifier = Modifier,
    isConnected: Boolean = true,
) {
    // Data marks are the neutral DataMark, never the paint (UI review item 10)
    val accent = com.openrs.dash.ui.DataMark
    val textMeasurer = rememberTextMeasurer()
    val ink = Frost
    val dim = Dim
    val mutedDim = dim.copy(alpha = textMutedAlpha(0.8f))
    val axisStyle = remember(dim) { TextStyle(fontFamily = JetBrainsMonoFamily, fontSize = 10.sp, color = dim) }
    val ringStyle = remember(mutedDim) { TextStyle(fontFamily = JetBrainsMonoFamily, fontSize = 9.sp, color = mutedDim) }
    val markStyle = remember(ink) {
        TextStyle(fontFamily = JetBrainsMonoFamily, fontSize = 10.sp, color = ink, fontWeight = FontWeight.Bold)
    }

    val target = if (isConnected) gForceScale(reach) else gForceScale(0f)
    val scale by animateFloatAsState(target, tween(300), label = "gScale")
    // The outer ring flashes when the scale steps out, so a ring that moved is noticed
    val flash = remember { Animatable(0f) }
    val lastTarget = remember { mutableFloatStateOf(target) }
    LaunchedEffect(target) {
        val grew = target > lastTarget.floatValue
        lastTarget.floatValue = target
        if (grew) { flash.snapTo(1f); flash.animateTo(0f, tween(1200)) }
    }

    Canvas(modifier) {
        val c = gForceCircle(size.width, size.height, labelBand = 18.dp.toPx())
        val r = c.radius
        if (r <= 0f) return@Canvas
        val centre = Offset(c.cx, c.cy)
        val skeleton = if (isConnected) 1f else 0.45f
        fun px(g: Float) = g / scale * r
        fun at(lat: Float, lon: Float): Offset {
            // A reading past the ring (the scale is still stepping out) is drawn on the ring, in its own direction
            val over = hypot(lat, lon) / scale
            val k = if (over > 1f) 1f / over else 1f
            return Offset(c.cx + px(lat) * k, c.cy - px(lon) * k)
        }

        // ── Rings, cross, rim ticks ────────────────────────────────
        var ring = 0.25f
        while (ring <= target + 0.001f) {
            val rr = px(ring)
            if (rr <= r + 1f) {
                val outer = rr > r - 1f
                drawCircle(dim.copy(alpha = (if (outer) 0.45f else 0.18f) * skeleton), rr, centre, style = Stroke(1.dp.toPx()))
                if (rr > 26.dp.toPx()) {
                    val m = textMeasurer.measure("%.2f".format(ring), ringStyle)
                    drawText(m, topLeft = Offset(c.cx - m.size.width - 4.dp.toPx(), c.cy + rr - m.size.height - 2.dp.toPx()),
                        alpha = skeleton)
                }
            }
            ring += 0.25f
        }
        drawCircle(dim.copy(alpha = 0.45f * skeleton), r, centre, style = Stroke(1.2.dp.toPx()))
        val cross = dim.copy(alpha = 0.28f * skeleton)
        drawLine(cross, Offset(c.cx - r, c.cy), Offset(c.cx + r, c.cy), 1.dp.toPx())
        drawLine(cross, Offset(c.cx, c.cy - r), Offset(c.cx, c.cy + r), 1.dp.toPx())
        for (i in 0 until 36) {
            if (i % 9 == 0) continue
            val a = Math.toRadians(i * 10.0)
            val len = (if (i % 3 == 0) 6 else 3).dp.toPx()
            val dir = Offset(kotlin.math.cos(a).toFloat(), kotlin.math.sin(a).toFloat())
            drawLine(dim.copy(alpha = 0.4f * skeleton), centre + dir * r, centre + dir * (r - len), 1.dp.toPx())
        }
        if (flash.value > 0f) {
            drawCircle(accent.copy(alpha = flash.value), r, centre, style = Stroke((1.5f + flash.value * 4f).dp.toPx()))
        }

        // ── ACCEL / BRAKE ──────────────────────────────────────────
        val accelM = textMeasurer.measure(G_LABEL_LON_POSITIVE, axisStyle)
        drawText(accelM, topLeft = Offset(c.cx - accelM.size.width / 2f, c.cy - r - accelM.size.height - 3.dp.toPx()))
        val brakeM = textMeasurer.measure(G_LABEL_LON_NEGATIVE, axisStyle)
        drawText(brakeM, topLeft = Offset(c.cx - brakeM.size.width / 2f, c.cy + r + 3.dp.toPx()))

        if (!isConnected) {
            val hint = textMeasurer.measure(
                com.openrs.dash.ui.ConnectWords.NOT_CONNECTED_SHORT,
                TextStyle(fontFamily = JetBrainsMonoFamily, fontSize = 10.sp, color = dim.copy(alpha = textMutedAlpha(0.7f)),
                    fontWeight = FontWeight.Medium),
            )
            drawText(hint, topLeft = Offset(c.cx - hint.size.width / 2f, c.cy - hint.size.height - 6.dp.toPx()))
            return@Canvas
        }

        // ── Direction wedges: lit cells out to the session's reach ──
        val liveR = dot?.let { hypot(it.first, it.second) } ?: 0f
        val liveSector = if (!review && dot != null && liveR >= GReach.REST_G) GReach.sectorOf(dot.first, dot.second) else -1
        for (s in 0 until GReach.SECTORS) {
            val reached = min(reach.sectors[s], scale)
            if (reached >= GReach.REST_G) {
                drawWedgeCells(c, s, reached, scale, accent, lo = 0.08f, hi = if (review) 0.6f else 0.42f)
                drawWedgeEdge(c, s, px(reached), accent.copy(alpha = if (review) 1f else 0.7f))
            }
            if (s == liveSector) drawWedgeCells(c, s, min(liveR, scale), scale, accent, lo = 0.35f, hi = 0.55f)
        }

        // ── Trail ──────────────────────────────────────────────────
        if (review) {
            for (point in trail) if (point != null) drawCircle(ink.copy(alpha = 0.3f), 1.2.dp.toPx(), at(point.first, point.second))
        } else if (dot != null) {
            val recent = trail.takeLast(TRAIL_LIVE)
            for (i in 1 until recent.size) {
                val from = recent[i - 1] ?: continue
                val to = recent[i] ?: continue
                val age = i.toFloat() / recent.size
                drawLine(
                    ink.copy(alpha = age * age * 0.7f), at(from.first, from.second),
                    at(to.first, to.second), (1f + age * 2f).dp.toPx(), cap = StrokeCap.Round,
                )
            }
        }

        // ── Live dot ───────────────────────────────────────────────
        if (dot != null) {
            val position = at(dot.first, dot.second)
            val glow = (if (review) 10 else 18).dp.toPx()
            drawCircle(
                Brush.radialGradient(listOf(accent.copy(alpha = if (review) 0.3f else 0.55f), Color.Transparent), position, glow),
                glow, position,
            )
            drawCircle(if (review) accent.copy(alpha = 0.8f) else ink, (if (review) 3 else 6).dp.toPx(), position)
        }

        // ── Review: the peak along each half-axis and the largest combined reading ──
        if (review) {
            val gap = 6.dp.toPx()
            fun mark(lat: Float, lon: Float, label: String, place: (Offset, Size) -> Offset) {
                val p = at(lat, lon)
                drawCircle(ink, 3.dp.toPx(), p)
                val m = textMeasurer.measure(label, markStyle)
                drawText(m, topLeft = place(p, Size(m.size.width.toFloat(), m.size.height.toFloat())))
            }
            if (reach.peakAccel >= GReach.REST_G) mark(0f, reach.peakAccel, "%.2f".format(reach.peakAccel)) { p, t ->
                Offset(p.x + gap, p.y - t.height / 2f)
            }
            if (reach.peakBrake >= GReach.REST_G) mark(0f, -reach.peakBrake, "%.2f".format(reach.peakBrake)) { p, t ->
                Offset(p.x + gap, p.y - t.height / 2f)
            }
            if (reach.peakLeft >= GReach.REST_G) mark(-reach.peakLeft, 0f, "%.2f".format(reach.peakLeft)) { p, _ ->
                Offset(p.x + 2.dp.toPx(), p.y + gap)
            }
            if (reach.peakRight >= GReach.REST_G) mark(reach.peakRight, 0f, "%.2f".format(reach.peakRight)) { p, t ->
                Offset(p.x - t.width - 2.dp.toPx(), p.y + gap)
            }
            if (reach.peakCombined >= GReach.REST_G) {
                val p = at(reach.bestLat, reach.bestLon)
                drawCircle(ink, 6.dp.toPx(), p, style = Stroke(1.5.dp.toPx()))
                val m = textMeasurer.measure("BEST %.2f G".format(reach.peakCombined), markStyle)
                val x = if (p.x < c.cx) p.x + 10.dp.toPx() else p.x - 10.dp.toPx() - m.size.width
                drawText(m, topLeft = Offset(x, p.y - m.size.height - 5.dp.toPx()))
            }
        }

        if (flash.value > 0f) drawScaleNote(textMeasurer, c, target, accent.copy(alpha = min(1f, flash.value * 1.6f)))
    }
}

/** How many of the newest trail samples the live view joins into its tail (10 per second). */
private const val TRAIL_LIVE = 45

/** One wedge's lit cells from the centre out to [reachedG]; a cell is [G_CELL] deep, brighter further out. */
private fun DrawScope.drawWedgeCells(
    c: GForceCircle, sector: Int, reachedG: Float, scale: Float, color: Color, lo: Float, hi: Float,
) {
    val gapPx = 1.5.dp.toPx()
    val gapDeg = 0.9f
    var inner = 0f
    while (inner < reachedG - 0.005f) {
        val outer = min(inner + G_CELL, reachedG)
        val r0 = inner / scale * c.radius
        val r1 = outer / scale * c.radius
        val thick = r1 - r0 - gapPx
        if (thick > 0.5f) {
            val mid = (r0 + r1) / 2f
            drawArc(
                color = color.copy(alpha = lo + (hi - lo) * (mid / c.radius).coerceIn(0f, 1f)),
                startAngle = gSectorStartAngle(sector) + gapDeg, sweepAngle = G_SECTOR_DEG - 2 * gapDeg, useCenter = false,
                topLeft = Offset(c.cx - mid, c.cy - mid), size = Size(mid * 2f, mid * 2f), style = Stroke(thick),
            )
        }
        inner += G_CELL
    }
}

/** The bright outer edge of a wedge, at the furthest reach. */
private fun DrawScope.drawWedgeEdge(c: GForceCircle, sector: Int, radius: Float, color: Color) {
    drawArc(
        color = color, startAngle = gSectorStartAngle(sector) + 0.9f, sweepAngle = G_SECTOR_DEG - 1.8f, useCenter = false,
        topLeft = Offset(c.cx - radius, c.cy - radius), size = Size(radius * 2f, radius * 2f), style = Stroke(2.dp.toPx()),
    )
}

private fun DrawScope.drawScaleNote(textMeasurer: TextMeasurer, c: GForceCircle, scale: Float, color: Color) {
    val m = textMeasurer.measure(
        "SCALE %.2f G".format(scale),
        TextStyle(fontFamily = JetBrainsMonoFamily, fontSize = 9.sp, color = color, fontWeight = FontWeight.Bold),
    )
    drawText(m, topLeft = Offset(c.cx - m.size.width / 2f, c.cy - c.radius + 8.dp.toPx()))
}
