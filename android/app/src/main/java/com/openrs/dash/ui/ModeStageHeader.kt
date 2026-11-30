package com.openrs.dash.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.EaseInOut
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.shape.GenericShape
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openrs.dash.data.DriveMode
import com.openrs.dash.data.EscStatus
import com.openrs.dash.data.VehicleState
import com.openrs.dash.ui.anim.pressClick

/** The tab's leading edge is cut at the mode word's slant; its trailing edge stays square against the control's end. */
private val TabShape = GenericShape { size, _ ->
    moveTo(size.height * 9f / 34f, 0f); lineTo(size.width, 0f); lineTo(size.width, size.height); lineTo(0f, size.height); close()
}

/** The slanted cut shared by the mode mark and the tab: the design's skew, as a parallelogram. */
private fun slant(lead: Float) = GenericShape { size, _ ->
    moveTo(lead, 0f); lineTo(size.width, 0f); lineTo(size.width - lead, size.height); lineTo(0f, size.height); close()
}

/**
 * The one header control for drive mode and ESC: a slanted mark in the mode's colour, the mode word, then the app's
 * traction symbol in the ESC colour (alone for Normal, with SPORT / OFF otherwise), ending in a paint-colour tab whose
 * double arrow points down to open the Mode stage and up to close it. A line fills along its bottom while the car
 * confirms a request ([progress]). Offline it shows dashes and nothing claims a mode or ESC state.
 *
 * #283: [worst] = null is the real control; true / false = the longest labels possible while connected / not, measured
 * only — never placed, and silent to TalkBack.
 * [hint]: while the stage is closed the edge breathes and the arrows ripple, until the driver has used it ([ModeStageHints]).
 */
@Composable
internal fun HeaderModeControl(
    vs: VehicleState,
    accent: Color,
    onClick: () -> Unit,
    open: Boolean = false,
    hint: Boolean = false,
    progress: Float = 0f,
    compact: Boolean = false,
    worst: Boolean? = null,
) {
    val connected = worst ?: vs.isConnected
    val esc = vs.escStatus
    val escKnown = connected && (worst != null || esc.isKnown)
    val mode = when {
        !connected   -> null
        worst == true -> DriveMode.NORMAL
        else         -> vs.driveMode.takeIf { it in ModeStageRules.MODES }
    }
    val modeWord = when {
        !connected     -> "— —"
        worst == true  -> ModeStageRules.MODES.map { it.label.uppercase() }.maxBy { it.length }
        else           -> vs.driveMode.label.uppercase()
    }
    val escWordShown = if (worst == true) {
        EscStatus.entries.filter { it.isKnown && it != EscStatus.ON }.map { it.label.uppercase() }.maxBy { it.length }
    } else ModeStageRules.headerEscWord(esc, connected).let { if (it == "—") "" else it }
    val escColor = when {
        !escKnown || worst != null -> Dim
        esc == EscStatus.OFF     -> Orange
        esc == EscStatus.PARTIAL -> Warn
        else                     -> accent
    }
    val escSpoken = "Stability control: " + if (connected && esc.isKnown) esc.label else "unknown"
    val markColor = mode?.let { ModeStageRules.modeColor(it) } ?: Dim

    val edgeBase = when {
        !connected               -> Brd
        esc == EscStatus.OFF && escKnown     -> Orange.copy(alpha = .6f)
        esc == EscStatus.PARTIAL && escKnown -> Warn.copy(alpha = .45f)
        else                     -> lerp(Brd, accent, .55f)
    }
    val breathing = hint && !open && connected && worst == null
    val breath = if (breathing) {
        val tr = rememberInfiniteTransition(label = "modeCtlBreath")
        val v by tr.animateFloat(0f, 1f, infiniteRepeatable(tween(1200, easing = EaseInOut), RepeatMode.Reverse), label = "b")
        v
    } else 0f
    val edge by animateColorAsState(lerp(edgeBase, accent, breath * .6f), tween(300), label = "modeCtlEdge")
    val chevronTurn by animateFloatAsState(if (open) 180f else 0f, spring(dampingRatio = .55f, stiffness = 500f), label = "chev")
    val ripple = if (breathing) {
        val tr = rememberInfiniteTransition(label = "chevRipple")
        val v by tr.animateFloat(0f, 1f, infiniteRepeatable(tween(1600, easing = EaseInOut)), label = "r")
        v
    } else -1f

    val shape = RoundedCornerShape(7.dp)
    val h = if (compact) 30.dp else 34.dp
    val tabW = if (compact) 14.dp else 24.dp
    val wordSize = if (compact) 12.sp else 16.sp
    val iconSize = if (compact) 14.dp else 19.dp

    Box(
        Modifier
            .fillMaxHeight()
            .then(if (worst == null) Modifier.testTag("headerPills") else Modifier.clearAndSetSemantics { })
            .then(if (worst == null && connected) Modifier.pressClick { onClick() } else Modifier)
            .then(if (worst == null) Modifier.semantics {
                role = Role.Button
                stateDescription = if (open) "Open" else "Closed"
            } else Modifier)
            .padding(horizontal = if (compact) 0.dp else 1.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            Modifier
                .height(h)
                .clip(shape)
                .background(Brush.verticalGradient(listOf(Surf3, Surf2)), shape)
                .border(1.dp, edge, shape)
                // The confirm line, under everything but the tab
                .drawBehind {
                    if (progress > 0f) {
                        val w = (size.width - tabW.toPx()) * progress.coerceIn(0f, 1f)
                        drawRect(accent, Offset(0f, size.height - 2.dp.toPx()), androidx.compose.ui.geometry.Size(w, 2.dp.toPx()))
                    }
                },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // The mode's slanted mark: its colour is the one thing that tells the modes apart at a glance. Compact (a narrow
            // header, #283) keeps it as a stripe along the control's leading edge
            if (compact) Box(Modifier.fillMaxHeight().width(3.dp).background(markColor))
            else { Spacer(Modifier.width(10.dp)); Box(Modifier.size(4.dp, 13.dp).background(markColor, slant(1.6f))) }
            Spacer(Modifier.width(if (compact) 4.dp else 5.dp))
            androidx.compose.material3.Text(
                modeWord,
                style = TextStyle(fontFamily = RajdhaniFamily, fontWeight = FontWeight.Bold, fontStyle = FontStyle.Italic,
                    fontSize = wordSize, letterSpacing = 0.8.sp, lineHeight = wordSize,
                    platformStyle = androidx.compose.ui.text.PlatformTextStyle(includeFontPadding = false)),
                color = if (connected) Frost else Dim,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier.semantics { contentDescription = "Drive mode: " + (if (connected && mode != null) mode.label else "unknown") },
            )
            Spacer(Modifier.width(if (compact) 3.dp else 6.dp))
            Box(Modifier.size(1.dp, 16.dp).background(Brd))
            Spacer(Modifier.width(if (compact) 3.dp else 5.dp))
            TelemetryIcon(
                RsIcon.TRACTION,
                when {
                    !escKnown || worst != null -> IconTone.UNAVAILABLE
                    esc == EscStatus.OFF       -> IconTone.CRITICAL
                    esc == EscStatus.PARTIAL   -> IconTone.WARNING
                    else                       -> IconTone.NORMAL
                },
                iconSize,
                contentDescription = escSpoken,
            )
            if (escWordShown.isNotEmpty()) {
                Spacer(Modifier.width(if (compact) 2.dp else 4.dp))
                // A spoken description already names it ("Stability control: Sport"): the visible word stays silent
                MonoLabel(escWordShown, 10.sp, escColor, FontWeight.Bold, 0.3.sp, modifier = Modifier.clearAndSetSemantics { })
            }
            Spacer(Modifier.width(if (compact) 2.dp else 5.dp))
            // The tab: the paint colour, cut at the mode word's slant, with the double arrow
            val tabFill = if (connected) accent else Surf3
            Box(
                Modifier.fillMaxHeight().width(tabW)
                    .background(
                        if (connected) Brush.verticalGradient(listOf(lerp(tabFill, Color.White, .2f), tabFill, lerp(tabFill, Color.Black, .22f)))
                        else Brush.verticalGradient(listOf(tabFill, tabFill)),
                        TabShape,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                val ink = if (connected) Color(0xFF04121C) else Dim
                Canvas(Modifier.padding(start = if (compact) 2.dp else 4.dp).size(if (compact) 9.dp else 13.dp).rotate(chevronTurn)) {
                    val w = size.width; val s = w / 12f
                    fun chev(y: Float, a: Float) {
                        val p = Path().apply { moveTo(2.6f * s, y * s); lineTo(6f * s, (y + 3.2f) * s); lineTo(9.4f * s, y * s) }
                        drawPath(p, ink.copy(alpha = a), style = Stroke(2.2f * s, cap = StrokeCap.Round, join = StrokeJoin.Round))
                    }
                    // While closed and still being learned, the arrows ripple downwards
                    val r1 = if (ripple >= 0f) .35f + .65f * kotlin.math.abs(kotlin.math.sin(ripple * Math.PI.toFloat())) else .55f
                    val r2 = if (ripple >= 0f) .35f + .65f * kotlin.math.abs(kotlin.math.sin((ripple - .12f) * Math.PI.toFloat())) else 1f
                    chev(2.6f, r1); chev(6.4f, r2)
                }
            }
        }
    }
}
