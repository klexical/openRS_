package com.openrs.dash.ui

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Matrix
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.PathMeasure
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.res.imageResource
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.sp
import com.openrs.dash.R
import com.openrs.dash.data.DriveMode
import com.openrs.dash.data.EscStatus
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/**
 * What the Mode stage's picture shows. Times are on the frame clock ([android.os.SystemClock.uptimeMillis] scale,
 * the same clock `withFrameMillis` reports); 0 = never.
 */
internal data class StageScene(
    /** No link: the picture goes grey, the name reads NO LINK, the ESC ring is hidden. */
    val offline: Boolean,
    /** The mode the car reports (meaningful only while [offline] is false). */
    val mode: DriveMode,
    /** The ESC setting the car reports; unknown hides the ring. */
    val esc: EscStatus,
    /** A requested mode the car has not reported yet; its colour climbs the car's outline. */
    val pendingMode: DriveMode? = null,
    /** 0..1, how far the outline has climbed ([ModeStageRules.countdown]). */
    val pendingFraction: Float = 0f,
    /** 0..1 of the ESC Off hold: the outline fills in ESC orange. */
    val hold: Float = 0f,
    val landedAt: Long = 0L,
    val missAt: Long = 0L,
    val escChangedAt: Long = 0L,
    val bootAt: Long = 0L,
    /** The paint accent (legible): lines, sky, the Normal ESC ring. */
    val accent: Color,
)

// The scene is drawn in a 360 × 404 design space, scaled to fit and centred.
private const val SW = 360f
private const val SH = 404f
private const val VX = 180f
private const val VY = 236f
private const val HOR = 268f
private const val GY = 378f
private const val RX = 158f
private const val RY = 21f
private const val RCY = GY - 4f
private const val KS = 232f / 300f

/** The stage's car art: light only outside [SIL], so no box shows around the car (ModeStageCarArtTest). */
internal val STAGE_CAR_ART = R.drawable.rs_stage_car

/**
 * Right half of the front-view car art's silhouette, in the art's own 300 × 360 px (mirrored for the left). The stage's
 * car art (rs_stage_car, made by android/scripts/gen_stage_car.py from the same list) is opaque only inside it.
 */
internal val SIL = listOf(150 to 12, 206 to 12, 214 to 34, 224 to 62, 240 to 104, 251 to 134, 285 to 138, 286 to 160,
    262 to 166, 272 to 214, 275 to 272, 268 to 332, 238 to 344, 150 to 346)
private val MTN = listOf(0 to 0, 26 to -10, 52 to -4, 84 to -26, 108 to -12, 130 to -20, 150 to -6, 196 to -16, 228 to -36,
    254 to -18, 286 to -28, 318 to -8, 360 to -14)
private val TEL = listOf(214 to -56, 236 to -66, 252 to -50, 276 to -74, 298 to -70, 318 to -92, 344 to -84)

private val NITROUS = Color(0xFF0091EA)
private val INK = Color(0xFFE8F4FF)
private val NIGHT_WARN = Color(0xFFFFCC00)
private val NIGHT_ORANGE = Color(0xFFFF4D00)
private val NIGHT_OK = Color(0xFF00FF88)
private val GREY = Color(0xFF7A9AB8)

/** Mode-dependent speed of the rushing air and the floor, and the lamps' base strength. */
private fun speedOf(m: DriveMode) = when (m) { DriveMode.SPORT -> .6f; DriveMode.TRACK -> 1.05f; DriveMode.DRIFT -> .7f; else -> .05f }
private fun lampOf(m: DriveMode) = when (m) { DriveMode.SPORT -> .6f; DriveMode.TRACK -> .85f; DriveMode.DRIFT -> .7f; else -> .35f }

/** The ring's colour for an ESC state: Normal = the paint, Sport = amber, Off = orange. The stage is always dark. */
private fun escRingColor(e: EscStatus, accent: Color) = when (e) {
    EscStatus.PARTIAL -> NIGHT_WARN; EscStatus.OFF -> NIGHT_ORANGE; else -> accent
}

private fun lighten(c: Color, t: Float) = lerp(c, Color.White, t)

/** Moving parts that carry over between frames: plain fields, never snapshot state (they change every frame). */
private class SceneMotion {
    class Streak(var a: Float, var r: Float, val s: Float)
    class Puff(var x: Float, var y: Float, var r: Float, var a: Float, val vx: Float, val vy: Float)
    class Fog(var x: Float, val y: Float, val r: Float, val v: Float)

    val rnd = java.util.Random(7)
    fun r(a: Float, b: Float) = a + rnd.nextFloat() * (b - a)
    val streaks = List(80) { Streak(r(0f, 360f), rnd.nextFloat(), r(.6f, 1.4f)) }
    val fog = List(4) { i -> Fog(r(0f, SW), r(350f, 392f), r(70f, 120f), r(6f, 14f) * (if (i % 2 == 1) 1 else -1)) }
    val smoke = ArrayList<Puff>()
    var word = ""
    var wordX = 0f
    var drop = 0f
    var dropV = 0f
    var surge = 0f
    var nextSurge = 1f
    var last = 0L
    var lastLit = 0
    var litAt = 0L
}

/** The car art recoloured to the paint (luminance × paint). Nitrous Blue keeps the original art. */
private fun paintFilter(accent: Color): ColorFilter? {
    if (accent == NITROUS) return null
    val k = 1.6f
    val (r, g, b) = Triple(accent.red * k, accent.green * k, accent.blue * k)
    return ColorFilter.colorMatrix(ColorMatrix(floatArrayOf(
        .3f * r, .59f * r, .11f * r, 0f, 0f,
        .3f * g, .59f * g, .11f * g, 0f, 0f,
        .3f * b, .59f * b, .11f * b, 0f, 0f,
        0f, 0f, 0f, 1f, 0f,
    )))
}

private val GREY_FILTER = ColorFilter.colorMatrix(ColorMatrix().apply { setToSaturation(0f) })

/**
 * The picture: the mode name behind the front-view car, the horizon from the launch art, rushing air and a floor whose
 * pace follows the mode, the ESC ring on the floor (paint colour Normal, amber dashes Sport, orange sparks Off), and
 * the outline that climbs in the asked mode's colour while the car confirms. Draws only while composed (the sheet is
 * open); [still] (the system's animations off) freezes the motion.
 */
@Composable
internal fun ModeStageScene(scene: StageScene, still: Boolean, modifier: Modifier = Modifier) {
    // Not the splash art: that one carries its own near-black backdrop, which showed as a dark box on the stage
    val car = ImageBitmap.imageResource(STAGE_CAR_ART)
    val measurer = rememberTextMeasurer()
    val motion = remember { SceneMotion() }
    var frame by remember { mutableLongStateOf(0L) }
    LaunchedEffect(still) {
        if (still) { frame = withFrameMillis { it }; return@LaunchedEffect }
        while (true) frame = withFrameMillis { it }
    }
    val filter = remember(scene.accent) { paintFilter(scene.accent) }
    Canvas(modifier) {
        val now = frame
        drawStage(scene, motion, car, if (scene.offline) GREY_FILTER else filter, measurer, now, still)
    }
}

private fun DrawScope.drawStage(
    sc: StageScene, mo: SceneMotion, car: ImageBitmap, filter: ColorFilter?, tm: TextMeasurer, now: Long, still: Boolean,
) {
    val dt = if (mo.last == 0L || still) 0.016f else ((now - mo.last) / 1000f).coerceIn(0f, .05f)
    mo.last = now
    val t = if (still) 1.3f else now / 1000f
    // Holding still: no transient (flash, flare, slam) — every event reads as long past
    fun age(at: Long) = if (at == 0L || still) 9f else (now - at) / 1000f
    val off = sc.offline
    val m = sc.mode
    val pm = sc.pendingMode
    val pa = age(sc.landedAt)
    val ea = age(sc.escChangedAt)
    val a = if (off) GREY else sc.accent
    val a2 = lighten(a, .55f)

    // Fit the design space, centred; the sky and floor run edge to edge
    val s = min(size.width / SW, size.height / SH)
    val ox = (size.width - SW * s) / 2f
    val oy = (size.height - SH * s) / 2f

    val show = if (off) "NO LINK" else (pm ?: m).label.uppercase()
    if (show != mo.word) { mo.word = show; mo.wordX = if (still) 0f else 80f }
    mo.wordX += (0f - mo.wordX) * min(1f, dt * 7f)

    // Sport surges, Drift sway, Track sits down on its springs
    mo.nextSurge -= dt
    if (!off && m == DriveMode.SPORT && mo.nextSurge < 0f) { mo.surge = 1f; mo.nextSurge = mo.r(.9f, 1.8f) }
    mo.surge = max(0f, mo.surge - dt * 2.2f)
    val sp = if (off) 0f else speedOf(m) * (1f + mo.surge * 1.6f)
    val sway = if (!off && m == DriveMode.DRIFT) sin(t * 1.5f) + .25f * sin(t * 3.7f) else 0f
    val dx = sway * 17f
    val rot = sway * 3.4f + if (!off && m == DriveMode.TRACK) sin(t * 9f) * .15f else 0f
    val st = min(dt, .03f)
    val dropTo = if (!off && m == DriveMode.TRACK) 5f else 0f
    if (still) mo.drop = dropTo
    else { mo.dropV += (160f * (dropTo - mo.drop) - 12f * mo.dropV) * st; mo.drop += mo.dropV * st }

    // Each fifth of the climb flicks the lamps
    val lit = if (pm != null) min(5, floor(sc.pendingFraction / ModeStageRules.COUNTDOWN_HOLD * 5f).toInt() + 1) else 0
    if (lit > mo.lastLit) mo.litAt = now
    mo.lastLit = lit
    val la = age(mo.litAt)
    val shake = if (pa < .3f && !still) (1f - pa / .3f) * 5f * s else 0f
    val shx = if (shake > 0f) mo.r(-shake, shake) else 0f
    val shy = if (shake > 0f) mo.r(-shake, shake) else 0f

    // Sky glow
    drawRect(Brush.radialGradient(listOf(a.copy(alpha = .18f + mo.surge * .08f), Color.Transparent),
        center = Offset(ox + VX * s, oy + VY * s), radius = 270f * s))

    translate(ox + shx, oy + shy) { scale(s, s, pivot = Offset.Zero) {
        // Horizon: mountains and the telemetry trace from the launch artwork
        val par = -dx * .35f
        val mtn = Path().apply {
            moveTo(-400f, HOR + 2f); lineTo(-20f, HOR + 2f)
            MTN.forEach { (x, y) -> lineTo(x + par, HOR + y) }
            lineTo(SW + 400f, HOR + 2f); lineTo(SW + 400f, HOR + 2f)
        }
        drawPath(mtn, Color(0xF2060E1A))
        drawPath(mtn, a.copy(alpha = .35f), style = Stroke(1f))
        val tel = Path().apply { TEL.forEachIndexed { i, (x, y) -> if (i == 0) moveTo(x + par * 1.6f, HOR + y) else lineTo(x + par * 1.6f, HOR + y) } }
        drawPath(tel, a2.copy(alpha = .35f), style = Stroke(1.2f))
        TEL.forEachIndexed { i, (x, y) ->
            val on = !off && (floor(t * 1.5f).toInt() % TEL.size) == i
            drawCircle(a2.copy(alpha = if (on) .95f else .45f), if (on) 2.6f else 1.6f, Offset(x + par * 1.6f, HOR + y))
        }

        // Rushing air
        mo.streaks.forEach { k ->
            k.r += dt * sp * k.s * (.3f + k.r * 1.6f)
            if (k.r > 1f) { k.r = mo.r(0f, .15f); k.a = mo.r(0f, 360f) }
            val ca = cos(Math.toRadians(k.a.toDouble())).toFloat() + sway * .25f
            val sa = sin(Math.toRadians(k.a.toDouble())).toFloat()
            val r1 = 44f + k.r * 250f
            val r2 = r1 + 4f + sp * 40f * k.r
            drawLine(a2.copy(alpha = min(.9f, (.08f + sp * .5f) * k.r)), Offset(VX + r1 * ca, VY + r1 * sa * .8f),
                Offset(VX + r2 * ca, VY + r2 * sa * .8f), strokeWidth = 1f + k.r, cap = StrokeCap.Round)
        }

        // Floor: rungs rolling towards the viewer; Track adds kerbs
        drawRect(Brush.verticalGradient(listOf(Color(0x33050710), Color(0xD9050710)), startY = HOR, endY = SH),
            Offset(-400f, HOR), Size(SW + 800f, SH - HOR + 40f))
        val fp = (t * (.2f + sp * 1.1f)) % 1f
        fun fy(u: Float) = HOR + 12f + u * u * (SH - HOR - 12f)
        fun fx(y: Float) = 96f - (y - HOR) * 1.25f
        for (k in 0 until 8) {
            val u = (k + fp) / 8f; val y = fy(u); val xl = fx(y)
            drawLine(GREY.copy(alpha = .04f + u * .2f), Offset(xl, y), Offset(SW - xl, y), 1f)
            if (!off && m == DriveMode.TRACK) {
                val u2 = (k + 1 + fp) / 8f; val y2 = fy(u2); val xl2 = fx(y2); val w1 = 8f + u * 16f; val w2 = 8f + u2 * 16f
                val kc = if (k % 2 == 1) INK.copy(alpha = .15f + u * .7f) else a.copy(alpha = .2f + u * .75f)
                drawPath(Path().apply { moveTo(xl, y); lineTo(xl - w1, y); lineTo(xl2 - w2, y2); lineTo(xl2, y2); close() }, kc)
                drawPath(Path().apply { moveTo(SW - xl, y); lineTo(SW - xl + w1, y); lineTo(SW - xl2 + w2, y2); lineTo(SW - xl2, y2); close() }, kc)
            }
        }
        listOf(-3f, -1.6f, -.6f, .6f, 1.6f, 3f).forEach { k ->
            drawLine(GREY.copy(alpha = .12f), Offset(VX + k * 30f, HOR + 12f), Offset(VX + k * 150f, SH), 1f)
        }

        // The mode name, slanted, behind the car
        drawModeWord(tm, mo.word, sc, pa, dx, sway, t, mo.wordX, off)

        // ESC: glow on the floor, then the back half of the ring
        val escKnown = !off && sc.esc.isKnown
        val gc = if (sc.hold > 0f) NIGHT_ORANGE else escRingColor(sc.esc, a)
        if (escKnown) {
            withTransform({ scale(1f, .2f, pivot = Offset(180f, RCY)) }) {
                drawCircle(Brush.radialGradient(listOf(gc.copy(alpha = .34f + if (ea < .5f) .3f * (1f - ea / .5f) else 0f), Color.Transparent),
                    center = Offset(180f, RCY), radius = 176f), 176f, Offset(180f, RCY))
            }
            ring(false, sc, a, t, ea)
        }
        if (!off && m == DriveMode.NORMAL && pm == null) {
            val hb = (t % 3.4f) / 1.5f
            if (hb < 1f) withTransform({ scale(1f, .16f, pivot = Offset(180f, RCY)) }) {
                drawCircle(a2.copy(alpha = .35f * (1f - hb)), RX + hb * 150f, Offset(180f, RCY), style = Stroke(3f))
            }
        }
        if (pa < .7f) withTransform({ scale(1f, .18f, pivot = Offset(180f, GY)) }) {
            drawCircle(a2.copy(alpha = 1f - pa / .7f), 60f + pa * 330f, Offset(180f, GY), style = Stroke(5f))
        }

        // The car: a dark body first so it hides the name, then its lines, lamps, reflection, sweep and outline
        withTransform({ translate(180f + dx, GY - 2f + mo.drop); rotate(rot, Offset.Zero) }) {
            val sil = silhouette()
            drawPath(sil, Color(0xFF04060A))
            clipPath(sil) {
                drawRect(Brush.verticalGradient(listOf(gc.copy(alpha = 0f),
                    gc.copy(alpha = if (!escKnown) 0f else if (sc.esc == EscStatus.ON && sc.hold == 0f) .1f else .17f)),
                    startY = -46f, endY = 0f), Offset(-140f, -46f), Size(280f, 46f))
            }
            val dst = IntOffset(-116, -278); val ds = IntSize(232, 278)
            drawImage(car, dstOffset = dst, dstSize = ds, colorFilter = filter, filterQuality = FilterQuality.High,
                alpha = if (off) .55f else 1f)
            if (!off) drawImage(car, dstOffset = dst, dstSize = ds, colorFilter = filter, alpha = .4f, blendMode = BlendMode.Plus)
            // Lamps: brighter per mode, flare when a mode lands, a light ticks or the stage opens / the link returns
            val bo = age(sc.bootAt)
            val flare = (if (pa < .9f) 1.6f * (1f - pa / .9f) else 0f) + (if (la < .25f) .5f * (1f - la / .25f) else 0f) +
                (if (bo < .9f) 1.3f * (1f - bo / .9f) else 0f)
            val kk = if (off) .12f else lampOf(m) + .08f * sin(t * (if (m == DriveMode.TRACK) 17f else 2f)) + mo.surge * .4f + flare
            listOf(-71f to -95f, 71f to -95f).forEach { (lx, ly) ->
                drawCircle(Brush.radialGradient(
                    listOf(Color(0xFFD7F0FF).copy(alpha = min(1f, .5f * kk)), a2.copy(alpha = min(1f, .4f * kk)), a.copy(alpha = 0f)),
                    center = Offset(lx, ly), radius = 24f + kk * 28f), 70f, Offset(lx, ly))
            }
            withTransform({ scale(1f, -.3f, pivot = Offset.Zero) }) {
                drawImage(car, dstOffset = dst, dstSize = ds, colorFilter = filter, alpha = .15f)
            }
            // A light sweeps across the bodywork when a mode lands, and now and then in Normal
            val sw = if (pa < .7f) pa / .7f else if (!off && m == DriveMode.NORMAL && pm == null) (t % 5.2f) / 1.4f else 2f
            if (sw < 1f) clipPath(sil) {
                withTransform({ transform(Matrix().apply { values[Matrix.SkewX] = -.55f }) }) {
                    val bx = -330f + sw * 520f
                    drawRect(Brush.horizontalGradient(listOf(a2.copy(alpha = 0f), a2.copy(alpha = .14f), a2.copy(alpha = 0f)),
                        startX = bx - 44f, endX = bx + 44f), Offset(bx - 44f, -320f), Size(88f, 330f))
                }
            }
            // The outline climbs from the ground to the roof in the asked mode's colour (ESC orange while holding OFF)
            val tracing = sc.hold > 0f || pm != null || (!off && pa < .75f)
            if (tracing) {
                val f = when { sc.hold > 0f -> sc.hold; pm != null -> sc.pendingFraction; else -> 1f }
                val waiting = pm != null && sc.pendingFraction >= ModeStageRules.COUNTDOWN_HOLD - 1e-3f
                val cc = if (sc.hold > 0f) NIGHT_ORANGE else ModeStageRules.modeColor(pm ?: m) ?: a
                val alpha = when {
                    sc.hold > 0f -> 1f
                    pm != null -> if (waiting) .55f + .45f * sin(t * 6f) else 1f
                    else -> 1f - max(0f, (pa - .3f) / .45f)
                }
                outline(f, cc, alpha.coerceIn(0f, 1f))
            }
        }
        if (escKnown) ring(true, sc, a, t, ea)

        // Fog in Normal, tyre smoke in Drift
        if (!off && m == DriveMode.NORMAL) mo.fog.forEach { f ->
            f.x += f.v * dt
            if (f.x < -140f) f.x = SW + 140f
            if (f.x > SW + 140f) f.x = -140f
            withTransform({ scale(1f, .35f, pivot = Offset(f.x, f.y)) }) {
                drawCircle(Brush.radialGradient(listOf(Color(0x1796BEE6), Color.Transparent), Offset(f.x, f.y), f.r), f.r, Offset(f.x, f.y))
            }
        }
        if (!off && m == DriveMode.DRIFT && !still && mo.rnd.nextFloat() < .75f) {
            val sd = if (mo.rnd.nextBoolean()) -1f else 1f
            mo.smoke += SceneMotion.Puff(180f + dx + sd * mo.r(86f, 116f), mo.r(366f, GY), 16f, .4f,
                sd * mo.r(10f, 34f) - sway * 24f, mo.r(-28f, -8f))
        }
        val it = mo.smoke.iterator()
        while (it.hasNext()) {
            val p = it.next()
            p.x += p.vx * dt; p.y += p.vy * dt; p.r += 32f * dt; p.a -= dt * .4f
            if (p.a <= 0f || off) { it.remove(); continue }
            drawCircle(Brush.radialGradient(listOf(Color(0xFFBED7F0).copy(alpha = p.a * .5f), Color.Transparent), Offset(p.x, p.y), p.r),
                p.r, Offset(p.x, p.y))
        }
        if (off) mo.smoke.clear()

        // ESC tag under the ring
        if (escKnown) {
            val tag = if (sc.hold > 0f) "HOLD · ESC OFF" else "ESC " + escWord(sc.esc)
            val lay = tm.measure(tag, TextStyle(fontFamily = JetBrainsMonoFamily, fontWeight = FontWeight.Bold, fontSize = 10.sp,
                color = gc, shadow = Shadow(gc, blurRadius = 8f)), density = UNIT_DENSITY)
            drawText(lay, topLeft = Offset(180f - lay.size.width / 2f, SH - 3f - lay.size.height * .8f))
        }
    } }

    // Flash when a mode lands
    if (pa < .22f && !off) drawRect(Color(0xFFC8EBFF).copy(alpha = .3f * (1f - pa / .22f)))
}

/** Ford's words for the ESC settings, as the ring's tag. */
internal fun escWord(e: EscStatus) = when (e) {
    EscStatus.ON -> "NORMAL"; EscStatus.PARTIAL -> "SPORT"; EscStatus.OFF -> "OFF"; else -> "—"
}

private fun silhouette(): Path = Path().apply {
    SIL.forEachIndexed { i, (sx, sy) ->
        val px = (sx - 150) * KS; val py = (sy - 360) * KS
        if (i == 0) moveTo(px, py) else lineTo(px, py)
    }
    for (i in SIL.indices.reversed()) lineTo((150 - SIL[i].first) * KS, (SIL[i].second - 360) * KS)
    close()
}

/** One side of the outline, from the ground up to the roof centre, smoothed with a quadratic curve. */
private fun sidePath(sd: Float): Path {
    val p = SIL.reversed().map { (sx, sy) -> (sx - 150) * KS * sd to (sy - 360) * KS }
    return Path().apply {
        moveTo(p[0].first, p[0].second)
        for (i in 1 until p.size - 1) {
            quadraticTo(p[i].first, p[i].second, (p[i].first + p[i + 1].first) / 2f, (p[i].second + p[i + 1].second) / 2f)
        }
        lineTo(p.last().first, p.last().second)
    }
}

private val SIDES by lazy { listOf(sidePath(1f), sidePath(-1f)) }

private fun DrawScope.outline(f: Float, c: Color, alpha: Float) {
    SIDES.forEach { side ->
        val pm = PathMeasure().apply { setPath(side, false) }
        val seg = Path()
        pm.getSegment(0f, pm.length * f.coerceIn(0f, 1f), seg, true)
        drawPath(seg, c.copy(alpha = .25f * alpha), style = Stroke(6f, cap = StrokeCap.Round, join = StrokeJoin.Round), blendMode = BlendMode.Plus)
        drawPath(seg, c.copy(alpha = alpha), style = Stroke(2f, cap = StrokeCap.Round, join = StrokeJoin.Round), blendMode = BlendMode.Plus)
    }
}

/** The ESC ring on the floor: [front] = the half in front of the car. Normal solid, Sport dashed and moving, Off sparks. */
private fun DrawScope.ring(front: Boolean, sc: StageScene, accent: Color, t: Float, ea: Float) {
    val e = sc.esc; val h = sc.hold
    val col = if (h > 0f) NIGHT_ORANGE else escRingColor(e, accent)
    if (e == EscStatus.OFF && h == 0f) {
        for (i in 0 until 20) {
            val an = i / 20f * 2f * PI.toFloat() + t * .4f
            if ((sin(an) > 0f) != front) continue
            val f = .5f + .5f * sin(t * 5f + i * 1.9f); val up = (t * .6f + i * .37f) % 1f
            drawCircle(col.copy(alpha = ((if (front) 1f else .55f) * (1f - up) * (.35f + .65f * f)).coerceIn(0f, 1f)),
                1.4f + f * 1.9f, Offset(180f + RX * cos(an), RCY + RY * sin(an) - up * 26f))
        }
        return
    }
    withTransform({ translate(180f, RCY); scale(1f, RY / RX, pivot = Offset.Zero) }) {
        val f = if (h > 0f) 1f - h else min(1f, ea / .45f)
        if (f <= 0f) return@withTransform
        val sweep = f * 180f      // degrees each way from the front centre (90°)
        val style = Stroke(if (front) 5f else 3f, cap = StrokeCap.Round,
            pathEffect = if (e == EscStatus.PARTIAL && h == 0f) PathEffect.dashPathEffect(floatArrayOf(26f, 18f), -t * 46f) else null)
        val alpha = if (front) 1f else .5f
        val rect = Rect(-RX, -RX, RX, RX)
        // Glow under the line, then the line
        val glow = Stroke(style.width * 3f, cap = StrokeCap.Round, pathEffect = style.pathEffect)
        fun arc(start: Float, sweepDeg: Float) {
            if (sweepDeg <= 0f) return
            drawArc(col.copy(alpha = .18f * alpha), start, sweepDeg, false, rect.topLeft, rect.size, style = glow)
            drawArc(col.copy(alpha = alpha), start, sweepDeg, false, rect.topLeft, rect.size, style = style)
        }
        val lo = 90f - sweep; val hi = 90f + sweep
        if (front) arc(max(0f, lo), min(180f, hi) - max(0f, lo))
        else { if (hi > 180f) arc(180f, hi - 180f); if (lo < 0f) arc(360f + lo, -lo) }
    }
}

private fun DrawScope.drawModeWord(tm: TextMeasurer, word: String, sc: StageScene, pa: Float, dx: Float, sway: Float, t: Float,
                                   wx: Float, off: Boolean) {
    val c = if (off) GREY else ModeStageRules.modeColor(DriveMode.entries.firstOrNull { it.label.uppercase() == word } ?: DriveMode.UNKNOWN) ?: sc.accent
    val c2 = lighten(c, .5f)
    val pending = sc.pendingMode != null
    val slam = if (pa < .4f && !off) 1f + .38f * (1f - pa / .4f).pow(2) else 1f
    val wa = 1f - min(1f, abs(wx) / 80f)
    var fs = 104f
    var style = TextStyle(fontFamily = RajdhaniFamily, fontWeight = FontWeight.Bold, fontSize = fs.sp, letterSpacing = 0.sp)
    var lay = tm.measure(word, style, density = UNIT_DENSITY)
    if (lay.size.width > 322) { fs *= 322f / lay.size.width; style = style.copy(fontSize = fs.sp); lay = tm.measure(word, style, density = UNIT_DENSITY) }
    val fillA = ((if (pending) .05f else .22f + (if (pa < .6f) .5f * (1f - pa / .6f) else 0f)) * wa).coerceIn(0f, 1f)
    val lineA = ((if (pending) .4f + .3f * sin(t * 9f) else .9f) * wa).coerceIn(0f, 1f)
    withTransform({
        translate(180f + wx - dx * .6f, 136f)
        rotate(if (!off && sc.mode == DriveMode.DRIFT) -sway * 2.2f else 0f, Offset.Zero)
        scale(slam, slam, Offset.Zero)
        transform(Matrix().apply { values[Matrix.SkewX] = -.22f })
    }) {
        // The word is placed by its baseline: y = 0 here is the baseline, centred on x
        val top = Offset(-lay.size.width / 2f, -lay.firstBaseline)
        drawLabel(tm, word, top, style.copy(color = c.copy(alpha = fillA)))
        drawLabel(tm, word, top, style.copy(color = c2.copy(alpha = lineA), drawStyle = Stroke(1.5f),
            shadow = if (pending) null else Shadow(c.copy(alpha = lineA), blurRadius = 12f)))
    }
}

/** Text in design units: measured at density 1, so 104 sp is 104 units of the 360-wide design space. */
private val UNIT_DENSITY = androidx.compose.ui.unit.Density(1f, 1f)

private fun DrawScope.drawLabel(tm: TextMeasurer, text: String, topLeft: Offset, style: TextStyle) {
    val lay = tm.measure(text, style, density = UNIT_DENSITY)
    drawText(lay, topLeft = topLeft)
}

/** ESC fill the badge and buttons share: [NIGHT_OK] flash on confirm lives in the badge; kept here for one palette. */
internal val StageOk = NIGHT_OK
internal val StageWarn = NIGHT_WARN
internal val StageOrange = NIGHT_ORANGE
