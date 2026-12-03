package com.openrs.dash.ui.anim

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openrs.dash.ui.Dim
import com.openrs.dash.ui.Frost
import com.openrs.dash.ui.InstrumentLabel
import com.openrs.dash.ui.InstrumentMeta
import com.openrs.dash.ui.LocalThemeAccent
import com.openrs.dash.ui.MonoLabel
import kotlin.math.abs
import kotlin.math.roundToInt

/** Segments each side of the steering bar's centre. */
internal const val STEER_SEGMENTS = 14

/**
 * The angle at each end of the steering bar: the first step that holds the largest angle seen this session, so small
 * street inputs still move the bar and nothing is clipped. The steps are round wheel angles (a quarter turn, a half
 * turn, …); the bar takes no full-lock figure for the car, which has no sourced value.
 */
internal fun steeringBarScale(largestSeenDeg: Float): Float =
    STEER_STEPS.firstOrNull { it >= largestSeenDeg } ?: STEER_STEPS.last()

private val STEER_STEPS = listOf(90f, 180f, 360f, 540f, 720f, 900f)

/** How many segments one side lights for [angleDeg] on a bar whose ends read [scaleDeg]: a segment lights past its middle. */
internal fun steeringSegmentsLit(angleDeg: Float, scaleDeg: Float): Int =
    (abs(angleDeg) / scaleDeg * STEER_SEGMENTS).roundToInt().coerceIn(0, STEER_SEGMENTS)

/** "34° R" / "12° L" / "0°": the wheel angle as the bar's caption reads it (positive = right, as 0x010 decodes). */
internal fun steeringAngleText(angleDeg: Float): String {
    val whole = abs(angleDeg).roundToInt()
    return when {
        whole == 0 -> "0°"
        angleDeg < 0 -> "$whole° L"
        else -> "$whole° R"
    }
}

/**
 * Steering angle as a labelled left / right bar under the G-force chart, sharing the chart's left and right. It fills
 * from the centre toward the side the wheel is turned; ticks mark the largest angle reached each way this session.
 *
 * Disconnected, the bar is unlit and the angle reads "— —": its label, L / R and height stay, so nothing moves when the
 * car connects.
 *
 * @param angleDeg steering wheel angle, negative = left, positive = right
 * @param review   show the session marks in ink instead of the muted live tone
 */
@Composable
fun SteeringBar(
    angleDeg: Float,
    largestLeftDeg: Float,
    largestRightDeg: Float,
    modifier: Modifier = Modifier,
    isConnected: Boolean = true,
    review: Boolean = false,
) {
    val accent = com.openrs.dash.ui.DataMark   // a data mark: neutral, never the paint (UI review item 10)
    val dim = Dim
    val ink = Frost
    val scale = steeringBarScale(maxOf(largestLeftDeg, largestRightDeg, abs(angleDeg)))
    val angleText = if (isConnected) steeringAngleText(angleDeg) else "— —"
    Column(
        modifier.clearAndSetSemantics {
            contentDescription = if (isConnected) "Steering $angleText" else "Steering, no data"
        },
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            MonoLabel("L", 10.sp, dim)
            Spacer(Modifier.weight(1f))
            InstrumentLabel("STEERING")
            Spacer(Modifier.width(6.dp))
            MonoLabel(angleText, 12.sp, if (isConnected) ink else dim)
            Spacer(Modifier.weight(1f))
            MonoLabel("R", 10.sp, dim)
        }
        Spacer(Modifier.height(4.dp))
        Canvas(Modifier.fillMaxWidth().height(16.dp)) {
            val mid = size.width / 2f
            val centreGap = 3.dp.toPx()
            val segW = (mid - centreGap) / STEER_SEGMENTS
            val top = 2.dp.toPx()
            val segH = 12.dp.toPx()
            val lit = if (isConnected) steeringSegmentsLit(angleDeg, scale) else 0
            val side = if (angleDeg < 0) -1 else 1
            for (i in 0 until STEER_SEGMENTS) {
                for (s in intArrayOf(-1, 1)) {
                    val on = s == side && i < lit
                    val x = if (s > 0) mid + centreGap + i * segW else mid - centreGap - (i + 1) * segW
                    drawRect(
                        color = if (on) accent.copy(alpha = 0.55f + 0.45f * i / STEER_SEGMENTS) else dim.copy(alpha = 0.16f),
                        topLeft = Offset(x + 1.dp.toPx(), top), size = Size(segW - 2.dp.toPx(), segH),
                    )
                }
            }
            drawRect(dim.copy(alpha = 0.6f), Offset(mid - 0.5.dp.toPx(), 0f), Size(1.dp.toPx(), size.height))
            if (isConnected) {
                val markColor = if (review) ink else dim.copy(alpha = 0.8f)
                for ((seen, s) in listOf(largestLeftDeg to -1, largestRightDeg to 1)) {
                    if (seen < 1f) continue
                    val x = mid + s * (centreGap + (seen / scale).coerceAtMost(1f) * (mid - centreGap))
                    drawRect(markColor, Offset(x - 1.dp.toPx(), 0f), Size(2.dp.toPx(), size.height))
                }
            }
        }
        Spacer(Modifier.height(2.dp))
        // The end values keep their line while disconnected (alpha 0), so the card's height never changes
        Box(Modifier.fillMaxWidth().alpha(if (isConnected) 1f else 0f)) {
            val end = "${scale.roundToInt()}°"
            InstrumentMeta(end, Modifier.align(Alignment.CenterStart))
            InstrumentMeta("0", Modifier.align(Alignment.Center))
            InstrumentMeta(end, Modifier.align(Alignment.CenterEnd))
        }
    }
}
