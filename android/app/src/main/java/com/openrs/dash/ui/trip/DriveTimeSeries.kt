package com.openrs.dash.ui.trip

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openrs.dash.data.BoostReading
import com.openrs.dash.data.BoostSource
import com.openrs.dash.data.DrivePointEntity
import com.openrs.dash.data.speedReadingKph
import com.openrs.dash.data.rpmReading
import com.openrs.dash.data.hasWgdcSeries
import com.openrs.dash.data.wgdcReading
import com.openrs.dash.data.lateralGReading
import com.openrs.dash.data.throttleReading
import com.openrs.dash.ui.Accent
import com.openrs.dash.ui.Brd
import com.openrs.dash.ui.Dim
import com.openrs.dash.ui.Frost
import com.openrs.dash.ui.JetBrainsMonoFamily
import com.openrs.dash.ui.Mid
import com.openrs.dash.ui.MonoLabel
import com.openrs.dash.ui.Ok
import com.openrs.dash.ui.Orange
import com.openrs.dash.ui.Surf2
import com.openrs.dash.ui.Tokens
import com.openrs.dash.ui.Warn
import com.openrs.dash.ui.textMutedAlpha

// ═══════════════════════════════════════════════════════════════════════════
// DRIVE TIME SERIES — horizontally scrollable multi-channel chart
// ═══════════════════════════════════════════════════════════════════════════

/**
 * Channel descriptor.
 * @param axis   channels with the same key share one min/max so their lines are comparable
 *               (null = own scale)
 * @param dashed draw as a dashed line (used for a target overlaid on its actual)
 * @param valid  false for absent / sentinel samples — skipped, not plotted as values
 * @param sparse polled channel: no area fill, chip hidden when the drive has no valid data
 * @param breakOnInvalid pressure and duty channels (#207, #528): never bridge an unavailable / other-source sample, through downsampling
 */
private data class Channel(
    val label: String,
    val color: @Composable () -> Color,
    val axis: String? = null,
    val dashed: Boolean = false,
    val sparse: Boolean = false,
    val breakOnInvalid: Boolean = false,
    val valid: (DrivePointEntity) -> Boolean = { true },
    val extract: (DrivePointEntity) -> Double
)

// Keep current and historical policies separate even in a mixed recording.
internal fun pressureSeries(source: String?): String? = when (source) {
    null -> "BOOST LEGACY"
    BoostSource.MANIFOLD.name -> "BOOST"
    BoostSource.CAN_0F8.name -> "BOOST CAN"
    BoostSource.TIP_033E.name -> "TIP"
    else -> null
}

private fun pressureChannel(label: String, color: @Composable () -> Color) =
    Channel(label, color, axis = "boost", breakOnInvalid = true,
        valid = { pressureSeries(it.boostSource) == label }) { it.boostPsi }

private val DUTY_CHANNEL = Channel("WGDC", { Mid }, sparse = true, breakOnInvalid = true,
    valid = { it.wgdcReading() != null }) { it.wgdcPct }

private val CHANNELS = listOf(
    Channel("SPD",    { Accent }, valid = { it.speedReadingKph() != null }) { it.speedKph },  // none = no current speed (#515)
    Channel("RPM",    { Warn }, valid = { it.rpmReading() != null }) { it.rpm.toDouble() },   // none = no current reading (#722)
    pressureChannel("BOOST") { Ok },
    pressureChannel("BOOST CAN") { Warn },
    pressureChannel("BOOST LEGACY") { Mid },
    pressureChannel("TIP") { Accent },
    Channel("OIL",    { Orange }, valid = { it.oilTempC > -90.0 }) { it.oilTempC },  // -99 = not yet received
    Channel("G-LAT",  { Frost }, valid = { it.lateralGReading() != null }) { it.lateralG },
    Channel("THRTL",  { Dim }, valid = { it.throttleReading() != null }) { it.throttlePct },
    // Desired inlet pressure, never a manifold target. 0 kPa absolute means unpolled.
    Channel("TIP TARGET", { Accent }, axis = "boost", dashed = true, sparse = true, breakOnInvalid = true,
        valid = { it.boostTargetKpa > 0.0 }) {
        (it.boostTargetKpa - (it.baroKpa ?: BoostReading.STD_ATM_KPA)) * BoostReading.KPA_TO_PSI
    },
    DUTY_CHANNEL,
)

private val DEFAULT_ACTIVE = CHANNELS.indices.filter { it == 0 || (CHANNELS[it].axis == "boost" && !CHANNELS[it].dashed) }

/** Pre-computed per-channel draw inputs. [range] is shared across an axis group. */
private data class ChannelData(
    val idx: Int,
    val values: List<Float>,
    val xFrac: List<Float>,
    val runs: List<List<Int>>,
    val range: Pair<Float, Float>
)


@Composable
fun DriveTimeSeries(
    points: List<DrivePointEntity>,
    /** The drive's DriveEntity.oilPtuMapping — the OIL chip reads "OIL·N/R" unless it is this build's (#229). */
    oilPtuMapping: String?,
    modifier: Modifier = Modifier
) {
    val oilMapped = com.openrs.dash.data.OilPtuMapping.isCurrent(oilPtuMapping)
    if (points.size < 2) return

    val activeIndices = remember { mutableStateListOf<Int>().apply { addAll(DEFAULT_ACTIVE) } }

    // Resolve channel colors in composable context
    val channelColors = CHANNELS.map { it.color() }

    val targetUsesStandard = remember(points) { points.any { it.boostTargetKpa > 0 && it.baroKpa == null } }
    val available = remember(points) {
        CHANNELS.map { ch ->
            if (ch === DUTY_CHANNEL) points.hasWgdcSeries() else points.any(ch.valid)
        }
    }

    Column(modifier.fillMaxWidth()) {
        // ── Channel selector pills ──────────────────────────────────────
        // Wrap onto further rows — on 360 dp the last chip (WGDC) was squeezed into a vertical sliver.
        // Each chip is a 48 dp-tall touch area around a compact visible pill.
        @OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
        androidx.compose.foundation.layout.FlowRow(
            Modifier.fillMaxWidth().padding(bottom = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            CHANNELS.forEachIndexed { idx, channel ->
                if (!available[idx]) return@forEachIndexed
                val active = idx in activeIndices
                val color = channelColors[idx]
                val bg = if (active) color.copy(alpha = 0.18f) else Color.Transparent
                val border = if (active) color.copy(alpha = 0.5f) else Brd.copy(alpha = 0.4f)
                val textColor = if (active) color else Dim

                Box(
                    Modifier
                        .heightIn(min = 48.dp)
                        .clickable(onClickLabel = "${channel.label} ${if (active) "off" else "on"}") {
                            if (active) activeIndices.remove(idx)
                            else activeIndices.add(idx)
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(bg)
                            .border(Tokens.CardBorder, border, RoundedCornerShape(6.dp))
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        MonoLabel(when {
                            channel.label == "OIL" && !oilMapped -> "OIL·N/R"
                            channel.label == "TIP TARGET" && targetUsesStandard -> "TIP TARGET · INCL STD ATM"
                            else -> channel.label
                        }, 10.sp, textColor, FontWeight.Medium)
                    }
                }
            }
        }

        // ── Chart area ──────────────────────────────────────────────────
        // Buckets of at most 360 drawn samples; pressure and duty judge validity over the whole bucket.
        // Each drawn sample sits at its elapsed time, so a tick is under the sample recorded then (#285).
        val axis = remember(points) { TimeSeriesMath.timeAxis(points.map { it.timestamp }, 360) }
        val sampled = remember(points) { axis.buckets.map { points[it.first] } }
        val dataWidthDp = (sampled.size * 2).dp

        val textMeasurer = rememberTextMeasurer()
        // Time labels in the readable secondary colour (full Dim); the grid stays faint.
        val axisStyle = TextStyle(
            fontFamily = JetBrainsMonoFamily,
            fontSize = 9.sp,
            fontWeight = FontWeight.Normal,
            color = Dim
        )
        val brdColor = Brd
        val surfColor = Surf2

        // Pre-extract active channel data: values, validity, runs, and an axis range shared
        // by channels in the same axis group (BOOST + TARGET).
        val activeChannelData = remember(points, activeIndices.toList(), available) {
            val visible = activeIndices.filter { available[it] }
            val elapsed = TimeSeriesMath.elapsedMs(points.map { it.timestamp })
            val validity = visible.associateWith { idx -> points.map(CHANNELS[idx].valid) }
            val fullResolution = visible.filter { CHANNELS[it].breakOnInvalid }.associateWith { idx ->
                TimeSeriesMath.pressureSamples(axis, elapsed, validity.getValue(idx))
            }
            val extracted = visible.associateWith { idx ->
                val ch = CHANNELS[idx]
                val series = fullResolution[idx]
                if (series != null) {
                    series.indices.map { ch.extract(points[it]).toFloat() } to List(series.indices.size) { true }
                } else {
                    sampled.map { ch.extract(it).toFloat() } to
                        TimeSeriesMath.bucketValidity(axis.buckets, validity.getValue(idx), false)
                }
            }
            visible.mapNotNull { idx ->
                val ch = CHANNELS[idx]
                val group = if (ch.axis == null) listOf(idx)
                            else visible.filter { CHANNELS[it].axis == ch.axis }
                val range = TimeSeriesMath.sharedRange(group.map { extracted.getValue(it) })
                    ?: return@mapNotNull null
                val series = fullResolution[idx]
                ChannelData(idx, extracted.getValue(idx).first, series?.xFrac ?: axis.xFrac,
                    series?.runs ?: axis.runs(validity.getValue(idx), false), range)
            }
        }

        val totalDurationMs = axis.totalMs

        // The chart is at least the viewport wide (was a fixed 360 dp — wider than a 360 dp phone's viewport, so
        // it scrolled and the last label sat cut at the edge). Time labels draw in a non-scrolling overlay and
        // only where a whole label fits inside the viewport, so none is ever shown partly clipped.
        BoxWithConstraints(Modifier.fillMaxWidth()) {
        val chartWidth = maxOf(maxWidth, dataWidthDp)
        // Leave room for an isolated reading at either end, including zero on the baseline.
        // The scrolling plot and fixed labels must use the same horizontal inset.
        val markerRadius = 1.dp
        val plotInset = Tokens.CardBorder + markerRadius * 2
        val scroll = rememberScrollState()
        Box(
            Modifier
                .fillMaxWidth()
                .height(200.dp)
                .clip(RoundedCornerShape(Tokens.CardRadius))
                .border(Tokens.CardBorder, brdColor, RoundedCornerShape(Tokens.CardRadius))
        ) {
            Box(Modifier.matchParentSize().horizontalScroll(scroll)) {
            Box(
                Modifier
                    .width(chartWidth)
                    .height(200.dp)
                    .background(surfColor)
                    .padding(horizontal = plotInset)
                    .drawWithCache {
                        val w = size.width
                        val h = size.height
                        // Bottom strip sized to the measured label (was a fixed 18 px — labels were clipped)
                        val sampleLabel = textMeasurer.measure("00:00", axisStyle)
                        val padBottom = sampleLabel.size.height + 8.dp.toPx()
                        val padTop = Tokens.CardRadius.toPx()  // keep the peak clear of the rounded corners
                        val drawH = h - padBottom - padTop

                        // Build paths for each active channel
                        data class ChannelDraw(
                            val linePath: Path,
                            val fillPath: Path?,
                            val dots: List<Offset>,
                            val color: Color,
                            val dashed: Boolean
                        )

                        val draws = activeChannelData.map { cd ->
                            val ch = CHANNELS[cd.idx]
                            val (minV, maxV) = cd.range
                            val span = (maxV - minV).coerceAtLeast(0.01f)
                            fun xAt(i: Int) = cd.xFrac[i] * w
                            fun yAt(i: Int) = padTop + drawH * (1f - (cd.values[i] - minV) / span)

                            val linePath = Path()
                            val dots = ArrayList<Offset>()
                            // Area fill only for continuous CAN channels — a gapped polled
                            // series would fill misleading wedges across its holes.
                            val fillPath = if (ch.sparse) null else Path()
                            for (run in cd.runs) {
                                if (run.size == 1) { dots += Offset(xAt(run[0]), yAt(run[0])); continue }
                                run.forEachIndexed { k, i ->
                                    if (k == 0) linePath.moveTo(xAt(i), yAt(i)) else linePath.lineTo(xAt(i), yAt(i))
                                }
                                fillPath?.apply {
                                    moveTo(xAt(run.first()), padTop + drawH)
                                    run.forEach { i -> lineTo(xAt(i), yAt(i)) }
                                    lineTo(xAt(run.last()), padTop + drawH)
                                    close()
                                }
                            }
                            ChannelDraw(linePath, fillPath, dots, channelColors[cd.idx], ch.dashed)
                        }
                        val dash = PathEffect.dashPathEffect(floatArrayOf(8f, 6f))

                        // Pre-measure time labels. The interval comes from the width available: the smallest
                        // step that keeps labels a label-width + 12 dp apart (was every 60 s — they overlapped).
                        val tickFracs = TimeSeriesMath.timeTicks(totalDurationMs, w, sampleLabel.size.width + 12.dp.toPx())

                        // Recording gaps (#285): a neutral band where no sample was stored — a stored drive does not
                        // say whether it was a pause, a link loss or no position fix, so the band names no cause.
                        val gapLabel = textMeasurer.measure("NO DATA", axisStyle)
                        val gapBands = if (axis.hasTimeBase) axis.gaps.map { g ->
                            val x0 = g.fromMs.toFloat() / totalDurationMs * w
                            val x1 = maxOf(g.toMs.toFloat() / totalDurationMs * w, x0 + 1f)
                            x0 to x1
                        } else emptyList()

                        onDrawBehind {
                            gapBands.forEach { (x0, x1) ->
                                drawRect(
                                    color = brdColor.copy(alpha = 0.35f),
                                    topLeft = Offset(x0, padTop),
                                    size = androidx.compose.ui.geometry.Size(x1 - x0, drawH)
                                )
                                for (x in listOf(x0, x1)) {
                                    drawLine(brdColor, Offset(x, padTop), Offset(x, padTop + drawH), strokeWidth = 1f)
                                }
                                if (x1 - x0 >= gapLabel.size.width + 8.dp.toPx()) {
                                    drawText(
                                        gapLabel,
                                        topLeft = Offset(
                                            (x0 + x1) / 2f - gapLabel.size.width / 2f,
                                            padTop + 4.dp.toPx()
                                        )
                                    )
                                }
                            }

                            // Grid lines (25%, 50%, 75%)
                            for (frac in listOf(0.25f, 0.5f, 0.75f)) {
                                val y = padTop + drawH * (1f - frac)
                                drawLine(
                                    color = brdColor.copy(alpha = 0.3f),
                                    start = Offset(0f, y),
                                    end = Offset(w, y),
                                    strokeWidth = 1f
                                )
                            }

                            // Time ticks (labels: overlay below)
                            tickFracs.forEach { (_, frac) ->
                                val x = frac * w
                                // Vertical tick
                                drawLine(
                                    color = brdColor.copy(alpha = 0.2f),
                                    start = Offset(x, padTop),
                                    end = Offset(x, padTop + drawH),
                                    strokeWidth = 1f
                                )
                            }

                            // Draw channels (fill first, then lines on top)
                            draws.forEach { d ->
                                val fill = d.fillPath ?: return@forEach
                                drawPath(
                                    fill,
                                    brush = Brush.verticalGradient(
                                        listOf(
                                            d.color.copy(alpha = 0.3f),
                                            Color.Transparent
                                        ),
                                        startY = padTop,
                                        endY = padTop + drawH
                                    )
                                )
                            }
                            draws.forEach { d ->
                                drawPath(
                                    d.linePath,
                                    d.color.copy(alpha = 0.85f),
                                    style = Stroke(
                                        width = 2f, cap = StrokeCap.Round,
                                        pathEffect = if (d.dashed) dash else null
                                    )
                                )
                                d.dots.forEach { drawCircle(d.color.copy(alpha = 0.85f), radius = markerRadius.toPx(), center = it) }
                            }
                        }
                    }
            )
            }
            // Time labels — fixed to the viewport, positioned from the scroll offset.
            androidx.compose.foundation.Canvas(Modifier.matchParentSize().padding(horizontal = plotInset)) {
                val chartW = (chartWidth.roundToPx() - 2 * plotInset.roundToPx()).coerceAtLeast(1).toFloat()
                val sample = textMeasurer.measure("00:00", axisStyle)
                val y = size.height - sample.size.height - 4.dp.toPx()
                // Centred under its tick; a tick on screen whose label would cross the edge (0:00 at the start,
                // the last one at the end) is edge-aligned instead — if that keeps 4 dp clear of its neighbours.
                // Otherwise it is left out; a partly clipped label is never drawn.
                val edge = 2f; val clear = 4.dp.toPx()
                val placed = TimeSeriesMath.timeTicks(totalDurationMs, chartW, sample.size.width + 12.dp.toPx()).map { (label, frac) ->
                    val m = textMeasurer.measure(label, axisStyle)
                    val x = frac * chartW - scroll.value
                    Triple(m, x, x - m.size.width / 2f)
                }
                placed.forEachIndexed { i, (m, x, centred) ->
                    val lw = m.size.width.toFloat()
                    val left = when {
                        centred >= edge && centred + lw <= size.width - edge -> centred
                        x in 0f..size.width -> centred.coerceIn(edge, size.width - lw - edge)
                        else -> return@forEachIndexed
                    }
                    val prevRight = placed.getOrNull(i - 1)?.let { (pm, _, pc) -> pc + pm.size.width } ?: Float.NEGATIVE_INFINITY
                    val nextLeft = placed.getOrNull(i + 1)?.third ?: Float.POSITIVE_INFINITY
                    if (left - prevRight >= clear && nextLeft - (left + lw) >= clear) drawText(m, topLeft = Offset(left, y))
                }
            }
        }
        }
    }
}
