package com.openrs.dash.ui.trip

import com.openrs.dash.ui.units.speed
import com.openrs.dash.ui.units.speedDelta
import com.openrs.dash.ui.units.speedUnitText
import com.openrs.dash.ui.units.boostUnitText
import com.openrs.dash.ui.units.boostPsi
import androidx.core.graphics.createBitmap
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import com.google.android.gms.maps.CameraUpdateFactory
import com.google.android.gms.maps.model.*
import com.google.maps.android.compose.*
import com.openrs.dash.R
import com.openrs.dash.data.DriveMode
import com.openrs.dash.data.DriveBookmarkEntity
import com.openrs.dash.data.DrivePointEntity
import com.openrs.dash.data.TempLimits
import com.openrs.dash.data.PeakEvent
import com.openrs.dash.data.PeakType
import com.openrs.dash.data.speedReadingKph
import com.openrs.dash.data.throttleReading
import com.openrs.dash.data.lateralGReading
import com.openrs.dash.data.longitudinalGReading
import com.openrs.dash.data.brakeReading
import com.openrs.dash.data.hasWheelSpeeds
import com.openrs.dash.ui.Accent
import com.openrs.dash.ui.Frost
import com.openrs.dash.ui.Ok
import com.openrs.dash.ui.Orange
import com.openrs.dash.ui.Warn
import com.openrs.dash.ui.effectiveThemeIsDay
import com.openrs.dash.ui.UserPrefs
import com.openrs.dash.ui.UserPrefsStore
import androidx.compose.ui.geometry.Offset

// ═══════════════════════════════════════════════════════════════════════════
// DriveMap — Google Maps Compose wrapper with telemetry polyline overlay
// ═══════════════════════════════════════════════════════════════════════════

/**
 * What the route is coloured by. [label] is the control's short text; [spoken] is its name for a screen reader.
 * [AXLE_DELTA] is the difference between the rear and the front wheel speeds, named for what it measures: a wheel-speed
 * difference is not a torque figure and says nothing by itself about the rear drive unit (#749).
 */
enum class ColorMode(val label: String, val spoken: String = label) {
    SPEED("SPD"),
    DRIVE_MODE("MODE"),
    BOOST("BOOST"),
    THROTTLE("THRTL"),
    LATERAL_G("G-LAT"),
    OIL_TEMP("TEMP"),
    AXLE_DELTA("F/R Δ", "rear vs front wheel speed"),
    DYNAMICS("BRAKE")
}

/**
 * Google Maps composable for the MAP tab.
 *
 * @param points     Drive points to render as a polyline (live or historic)
 * @param colorMode  Polyline coloring strategy
 * @param peakEvents Peak markers to place on the map
 * @param rtrPoint   Race-ready achievement point (optional marker)
 * @param currentLat Current live latitude (for position dot, null if no location)
 * @param currentLng Current live longitude
 * @param isRecording Whether a drive is actively recording
 * @param isPaused   Whether recording is paused
 * @param hasLocationPermission Whether fine location permission is granted
 * @param mapType    Google Maps map type (Normal, Satellite, Terrain)
 */
@Composable
fun DriveMap(
    points: List<DrivePointEntity>,
    modifier: Modifier = Modifier,
    colorMode: ColorMode = ColorMode.SPEED,
    peakEvents: List<PeakEvent> = emptyList(),
    bookmarks: List<DriveBookmarkEntity> = emptyList(),
    rtrPoint: DrivePointEntity? = null,
    currentLat: Double? = null,
    currentLng: Double? = null,
    isRecording: Boolean = false,
    isPaused: Boolean = false,
    hasLocationPermission: Boolean = false,
    mapType: MapType = MapType.NORMAL,
    cameraPositionState: CameraPositionState = rememberCameraPositionState(),
    prefs: UserPrefs = UserPrefsStore.prefs.value,
    /** The oil limits TEMP colours against ([MapOilLimits.forDrive]); none = plain ink. */
    oilLimits: MapOilLimits = MapOilLimits.NONE,
) {
    val context = LocalContext.current
    val isDay = effectiveThemeIsDay()
    val mapStyleOptions = remember {
        MapStyleOptions.loadRawResourceStyle(context, R.raw.google_map_style_dark)
    }

    // Auto-center on first point or current location (idle)
    LaunchedEffect(currentLat, currentLng, points.firstOrNull()) {
        val lat = currentLat ?: points.firstOrNull()?.lat ?: return@LaunchedEffect
        val lng = currentLng ?: points.firstOrNull()?.lng ?: return@LaunchedEffect
        if (cameraPositionState.position.target.latitude == 0.0) {
            cameraPositionState.move(
                CameraUpdateFactory.newLatLngZoom(LatLng(lat, lng), 15f)
            )
        }
    }

    // Follow current position when recording
    LaunchedEffect(currentLat, currentLng, isRecording) {
        if (isRecording && currentLat != null && currentLng != null) {
            cameraPositionState.animate(
                CameraUpdateFactory.newLatLng(LatLng(currentLat, currentLng)),
                300
            )
        }
    }

    // Zoom to fit entire route when loading a historic drive (not recording)
    LaunchedEffect(points.size, isRecording) {
        if (!isRecording && points.size >= 2) {
            val bounds = LatLngBounds.builder().apply {
                points.forEach { include(LatLng(it.lat, it.lng)) }
            }.build()
            cameraPositionState.animate(
                CameraUpdateFactory.newLatLngBounds(bounds, 80),
                500
            )
        }
    }

    // Apply dark style only on Normal map type in NIGHT mode.
    // DAY mode uses Google's default light basemap; satellite/terrain have their own look.
    val effectiveStyle = if (mapType == MapType.NORMAL && !isDay) mapStyleOptions else null

    val mapProperties = remember(effectiveStyle, mapType, hasLocationPermission) {
        MapProperties(
            mapStyleOptions = effectiveStyle,
            mapType = mapType,
            isMyLocationEnabled = hasLocationPermission
        )
    }

    val uiSettings = remember {
        MapUiSettings(
            zoomControlsEnabled = false,
            mapToolbarEnabled = false,
            myLocationButtonEnabled = false,
            compassEnabled = true
        )
    }

    // The route's segments and pause marks: built once per point update, never per composition (#520). The map
    // recomposes on every fix and dot tick; rebuilding allocated a LatLng per point and walked every point each time.
    val overlay = rememberRouteOverlay(points, colorMode, oilLimits)
    val roundCap = remember { RoundCap() }
    val noReadingPattern = remember { listOf(Dash(18f), Gap(14f)) }

    GoogleMap(
        modifier = modifier.fillMaxSize(),
        cameraPositionState = cameraPositionState,
        properties = mapProperties,
        uiSettings = uiSettings
    ) {
        // ── Route polyline (color-segmented) ─────────────────────────
        // Keyed by the segment's first point (#520): a point added, or one dropped from the front of the live window,
        // leaves every other segment's polyline as it was (maps-compose sets a polyline's points only when they differ)
        overlay.segments.forEach { seg ->
            key(seg.key) {
                Polyline(
                    points = seg.latLngs,
                    color = seg.color,
                    width = if (seg.noReading) 5f else 10f,
                    pattern = if (seg.noReading) noReadingPattern else null,
                    jointType = JointType.ROUND,
                    startCap = roundCap,
                    endCap = roundCap
                )
            }
        }

        // ── Start / Finish flags ─────────────────────────────────────
        // Icons are remembered: maps-compose calls setIcon whenever the descriptor differs, and a new one never equals
        // the last (#520)
        if (points.isNotEmpty()) {
            val first = points.first()
            Marker(
                state = remember(first.lat, first.lng) { MarkerState(position = LatLng(first.lat, first.lng)) },
                title = "Start",
                icon = remember { BitmapDescriptorFactory.defaultMarker(BitmapDescriptorFactory.HUE_GREEN) },
                zIndex = 6f
            )

            if (points.size >= 2) {
                val last = points.last()
                Marker(
                    state = remember(last.lat, last.lng) { MarkerState(position = LatLng(last.lat, last.lng)) },
                    title = if (isRecording) "Current" else "Finish",
                    icon = remember { BitmapDescriptorFactory.defaultMarker(BitmapDescriptorFactory.HUE_RED) },
                    zIndex = 6f
                )
            }
        }

        // ── Pause point markers ──────────────────────────────────────
        if (overlay.pauses.isNotEmpty()) {
            val pauseIcon = remember { createPauseMarker() }
            overlay.pauses.forEach { pause ->
                key(pause.key) {
                    Marker(
                        state = remember(pause.position) { MarkerState(position = pause.position) },
                        title = "Paused",
                        snippet = pause.snippet,
                        icon = pauseIcon,
                        anchor = Offset(0.5f, 0.5f),
                        zIndex = 4f
                    )
                }
            }
        }

        // ── Current position marker (only when no blue dot / during recording) ──
        if (currentLat != null && currentLng != null && isRecording) {
            val posIcon = remember { createPositionDot() }
            Marker(
                state = remember(currentLat, currentLng) { MarkerState(position = LatLng(currentLat, currentLng)) },
                icon = posIcon,
                anchor = Offset(0.5f, 0.5f),
                flat = true,
                zIndex = 10f
            )
        }

        // ── Peak markers ─────────────────────────────────────────────
        peakEvents.forEach { peak ->
            val (color, label) = when (peak.type) {
                PeakType.RPM -> Warn to "RPM: ${peak.value.toInt()}"
                PeakType.BOOST -> Accent to "${if (peak.boostSource == com.openrs.dash.data.BoostSource.TIP_033E) "TIP" else "Boost"}: ${boostText(peak.value, prefs)}"
                PeakType.LATERAL_G -> Orange to "Lat-G: ${"%.2f".format(peak.value)}"
                PeakType.SPEED -> Frost to "Speed: ${prefs.speed(peak.value).text}"
            }
            val hue = colorToHue(color)
            Marker(
                state = remember(peak.lat, peak.lng) { MarkerState(position = LatLng(peak.lat, peak.lng)) },
                title = peak.type.label,
                snippet = label,
                icon = remember(hue) { BitmapDescriptorFactory.defaultMarker(hue) },
                zIndex = 5f
            )
        }

        // ── RTR marker ───────────────────────────────────────────────
        rtrPoint?.let {
            val hue = colorToHue(Ok)
            Marker(
                state = remember(it.lat, it.lng) { MarkerState(position = LatLng(it.lat, it.lng)) },
                // Where the thermal verdict first read TEMPS READY: temps inside the openRS_ advisory limits, not a
                // statement that the car is ready for the track
                title = "Temps ready",
                snippet = "Thermal verdict: TEMPS READY",
                icon = remember(hue) { BitmapDescriptorFactory.defaultMarker(hue) },
                zIndex = 5f
            )
        }

        // ── Bookmark markers ────────────────────────────────────────
        bookmarks.forEach { bm ->
            val snippet = buildString {
                if (bm.label.isNotEmpty()) append(bm.label).append(" — ")
                append(prefs.speed(bm.speedKph).text)
                if (bm.rpm > 0) append(" · ${bm.rpm} RPM")
                // no boost: a bookmark stores no source (#207), so its value couldn't be named
            }
            val hue = colorToHue(Warn)
            Marker(
                state = remember(bm.lat, bm.lng) { MarkerState(position = LatLng(bm.lat, bm.lng)) },
                title = if (bm.label.isNotEmpty()) "Observer note: ${bm.label}" else "Observer note (no text)",
                snippet = snippet,
                icon = remember(hue) { BitmapDescriptorFactory.defaultMarker(hue) },
                zIndex = 7f
            )
        }
    }
}

// ═══════════════════════════════════════════════════════════════════════════
// Polyline color segmentation
// ═══════════════════════════════════════════════════════════════════════════

/**
 * The five colours a route is drawn in, read once per build (#520): each theme getter re-reads the theme mode, and in
 * AUTO the clock, so reading them per point cost one clock read per point.
 */
internal data class RoutePalette(
    val accent: Color, val ok: Color, val warn: Color, val orange: Color, val dim: Color,
    /** The theme's ink: the one hue of the plain scales (lateral G, F/R Δ), in [PLAIN_SCALE_ALPHAS] steps. */
    val ink: Color = com.openrs.dash.ui.Frost,
) {
    /** Step [i] (0 = least) of a plain scale: one neutral hue, more opaque for more — no healthy / warning colours. */
    fun plain(i: Int): Color = ink.copy(alpha = PLAIN_SCALE_ALPHAS[i.coerceIn(0, PLAIN_SCALE_ALPHAS.lastIndex)])

    companion object {
        fun current() = RoutePalette(Accent, Ok, Warn, Orange, com.openrs.dash.ui.Dim, com.openrs.dash.ui.Frost)
    }
}

/**
 * Opacity steps of the plain scales. Lateral G and the front / rear wheel-speed difference have no published band that
 * makes a value healthy or a warning (owner decision, UI review item 33), so they are drawn as "more" or "less" only.
 */
internal val PLAIN_SCALE_ALPHAS = listOf(0.3f, 0.55f, 0.8f, 1f)

/** One polyline: [key] is its first point's time (made unique), so a polyline keeps its node while its points stay. */
internal data class ColorSegment(
    val key: Long, val latLngs: List<LatLng>, val color: Color,
    /** No reading on a plain scale: drawn thin and dashed, off the scale, so it never reads as a low value. */
    val noReading: Boolean = false,
)

/**
 * The plain scales are steps of one neutral ink, so a point with no reading cannot take a colour of its own there
 * (Dim sits between the steps): it is drawn as a thin dashed line instead, and the legend says so ([NO_READING_LEGEND]).
 */
internal val PLAIN_SCALE_MODES = setOf(ColorMode.LATERAL_G, ColorMode.AXLE_DELTA)

/** The plain scales' legend entry for a stretch with no reading; TRIP draws it as a dash, not a dot. */
internal const val NO_READING_LEGEND = "No reading"

/** A pause marker at the last point before a gap of more than 5 s; [key] is that point's time (made unique). */
internal data class PauseMark(val key: Long, val position: LatLng, val snippet: String)

/** What the map draws from the points, built in one pass by [buildRouteOverlay]. */
internal class RouteOverlay(val segments: List<ColorSegment>, val pauses: List<PauseMark>)

/** The longest step between two points that is not a pause: the recorder stores one point a second. */
private const val PAUSE_GAP_MS = 5000L

/**
 * The route overlay for [points] in [mode], rebuilt only when the points, the mode or the theme's colours change
 * (#520). DriveMap recomposes on every fix and every dot tick; the live points list is republished once per recorded
 * point, so the overlay is built once per point update. [build] is the test seam that counts builds.
 */
@Composable
internal fun rememberRouteOverlay(
    points: List<DrivePointEntity>,
    mode: ColorMode,
    oilLimits: MapOilLimits = MapOilLimits.NONE,
    build: (List<DrivePointEntity>, ColorMode, RoutePalette) -> RouteOverlay =
        { p, m, c -> buildRouteOverlay(p, m, c, oilLimits) },
): RouteOverlay {
    val palette = RoutePalette.current()
    return remember(points, mode, palette, oilLimits) { build(points, mode, palette) }
}

/**
 * The oil warning / critical limits TEMP colours a route against, by time (#781): a recorded drive's own thermal record
 * (each part against the profile in effect then, as its summary judges it), or the active profile for the drive being
 * recorded. A drive with no current-format record has none, and its oil reads in plain ink: no fixed band is a limit.
 */
data class MapOilLimits(private val segments: List<Pair<Long, TempLimits>>) {
    /** The limits in effect at [timestampMs]; a point before the first segment takes the first. */
    fun at(timestampMs: Long): TempLimits? =
        segments.lastOrNull { it.first <= timestampMs }?.second ?: segments.firstOrNull()?.second
    /** One set of limits for the whole route, or null when there are none or they changed during it. */
    val single: TempLimits? get() = segments.map { it.second }.distinct().singleOrNull()
    val isEmpty: Boolean get() = segments.isEmpty()

    companion object {
        val NONE = MapOilLimits(emptyList())
        fun of(limits: TempLimits) = MapOilLimits(listOf(Long.MIN_VALUE to limits))
        /** A recorded drive's limits from its `thermalPeaksJson`; NONE for a legacy, missing or unreadable record. */
        fun forDrive(thermalPeaksJson: String?): MapOilLimits =
            MapOilLimits(com.openrs.dash.data.DriveThermalRecord.decode(thermalPeaksJson).orEmpty().mapNotNull { seg ->
                seg.limits[com.openrs.dash.data.DriveThermalSensor.OIL]?.let { seg.startMs to it }
            })
    }
}

/** Segments (a new one at each colour change or pause gap) and pause marks, from the points in order. */
internal fun buildRouteOverlay(
    points: List<DrivePointEntity>, mode: ColorMode, palette: RoutePalette, oilLimits: MapOilLimits = MapOilLimits.NONE,
): RouteOverlay {
    if (points.size < 2) return RouteOverlay(emptyList(), emptyList())
    val segments = mutableListOf<ColorSegment>()
    val pauses = mutableListOf<PauseMark>()
    // BOOST colours one measurement only — the drive peak's source (#207); other sources' points are drawn Dim
    val boostSource = if (mode == ColorMode.BOOST) com.openrs.dash.data.StoredBoost.primarySource(points) else null
    val plain = mode in PLAIN_SCALE_MODES
    fun seg(key: Long, latLngs: List<LatLng>, color: Color) =
        ColorSegment(key, latLngs, color, noReading = plain && color == palette.dim)
    var lastSegKey = Long.MIN_VALUE
    var lastPauseKey = Long.MIN_VALUE
    fun segKey(ts: Long): Long = (if (ts > lastSegKey) ts else lastSegKey + 1).also { lastSegKey = it }

    var currentColor = pointColor(points[0], mode, boostSource, palette, oilLimits)
    var currentKey = segKey(points[0].timestamp)
    var currentLatLngs = mutableListOf(LatLng(points[0].lat, points[0].lng))

    for (i in 1 until points.size) {
        val p = points[i]
        val prev = points[i - 1]

        // Detect pause gaps (> 5s between consecutive points)
        val gapMs = p.timestamp - prev.timestamp
        val gap = gapMs > PAUSE_GAP_MS
        if (gap) {
            val key = (if (prev.timestamp > lastPauseKey) prev.timestamp else lastPauseKey + 1).also { lastPauseKey = it }
            pauses += PauseMark(key, LatLng(prev.lat, prev.lng), "%.0fs pause".format(gapMs / 1000.0))
        }

        val color = pointColor(p, mode, boostSource, palette, oilLimits)
        if (color != currentColor && !gap && currentLatLngs.size == 1) {
            // A colour change one point into a segment: that point is the next segment's start anyway, so the segment
            // takes the new colour instead of leaving a one-point polyline (which draws nothing) whose key the next
            // segment would collide with — that re-sent every later polyline when the live window slid by a point
            currentColor = color
        } else if (color != currentColor || gap) {
            segments += seg(currentKey, currentLatLngs, currentColor)
            currentColor = color
            val start = if (gap) p else prev   // overlap for seamless join
            currentKey = segKey(start.timestamp)
            currentLatLngs = mutableListOf(LatLng(start.lat, start.lng))
        }
        currentLatLngs += LatLng(p.lat, p.lng)
    }
    if (currentLatLngs.size >= 2) {
        segments += seg(currentKey, currentLatLngs, currentColor)
    }
    return RouteOverlay(segments, pauses)
}

internal fun pointColor(
    point: DrivePointEntity, mode: ColorMode, boostSource: com.openrs.dash.data.BoostSource? = null,
    oilLimits: MapOilLimits = MapOilLimits.NONE,
): Color = pointColor(point, mode, boostSource, RoutePalette.current(), oilLimits)

private fun pointColor(
    point: DrivePointEntity, mode: ColorMode, boostSource: com.openrs.dash.data.BoostSource?, c: RoutePalette,
    oilLimits: MapOilLimits,
): Color = when (mode) {
    ColorMode.SPEED -> point.speedReadingKph().let { kph ->
        when {
            kph == null -> c.dim      // no current speed at the point (#515)
            kph < 60    -> c.ok       // green — slow
            kph < 100   -> c.accent   // cyan — moderate
            kph < 140   -> c.warn     // yellow — fast
            else        -> c.orange   // orange — very fast
        }
    }
    ColorMode.DRIVE_MODE -> when (point.driveMode) {
        DriveMode.SPORT.label  -> c.warn     // yellow
        DriveMode.TRACK.label  -> c.ok       // green
        DriveMode.DRIFT.label  -> c.orange   // orange
        DriveMode.NORMAL.label -> c.accent   // cyan
        else                   -> c.dim      // not known at the point ("--", #516): never drawn as Normal (#749)
    }
    // #207: no reading, or a reading from another source than the one coloured → Dim; legacy points as recorded
    ColorMode.BOOST -> when (val b = com.openrs.dash.data.StoredBoost.point(point)) {
        com.openrs.dash.data.StoredBoost.Unavailable -> c.dim
        is com.openrs.dash.data.StoredBoost.Reading -> if (b.source != boostSource) c.dim else boostBand(b.psi, c)
        is com.openrs.dash.data.StoredBoost.Legacy -> boostBand(b.psi, c)
    }
    // #722: a point with no current reading of the coloured value is Dim, as for speed and boost
    ColorMode.THROTTLE -> when {
        point.throttleReading() == null -> c.dim
        point.throttlePct < 25  -> c.accent   // cyan — coasting
        point.throttlePct < 50  -> c.ok       // green — light
        point.throttlePct < 75  -> c.warn     // yellow — moderate
        else                    -> c.orange   // orange — full send
    }
    // A plain scale: no band of lateral G is healthy or a warning (no source), so one hue, more opaque for more
    ColorMode.LATERAL_G -> when {
        point.lateralGReading() == null -> c.dim
        kotlin.math.abs(point.lateralG) < 0.3 -> c.plain(0)
        kotlin.math.abs(point.lateralG) < 0.6 -> c.plain(1)
        kotlin.math.abs(point.lateralG) < 0.9 -> c.plain(2)
        else                                  -> c.plain(3)
    }
    // Ink below warning; amber / orange only at the profile's warning / critical in effect at the point (#781)
    ColorMode.OIL_TEMP -> {
        val lim = oilLimits.at(point.timestamp)
        when {
            point.oilTempC <= -90 -> c.dim     // no oil temperature at the point (−99): Dim, as every other mode (#749)
            lim == null || point.oilTempC < lim.warnC -> c.ink   // a reading below zero is a reading
            point.oilTempC < lim.critC -> c.warn
            else -> c.orange
        }
    }
    ColorMode.AXLE_DELTA -> if (!point.hasWheelSpeeds()) c.dim else {
        // The rear axle's mean wheel speed against the front's, in km/h as stored. Nothing here is a torque figure
        val frontAvg = (point.wheelSpeedFL + point.wheelSpeedFR) / 2.0
        val rearAvg = (point.wheelSpeedRL + point.wheelSpeedRR) / 2.0
        val delta = kotlin.math.abs(rearAvg - frontAvg)
        when {
            // A plain scale: what a given difference means has no source, so no band is healthy or a warning
            delta < 0.5 -> c.plain(0)
            delta < 2.0 -> c.plain(1)
            delta < 4.0 -> c.plain(2)
            else        -> c.plain(3)
        }
    }
    ColorMode.DYNAMICS -> if (point.lateralGReading() == null || (point.brakeReading() == null && point.longitudinalGReading() == null)) c.dim else {
        // Composite: brake zones (red/orange) vs cornering (yellow) vs cruise (green).
        // Negative longitudinal g is read as slowing. On one car's recorded drive it was negative while the car slowed
        // with the throttle lifted; it is not checked under braking and the sign has no named source (#689)
        val braking = (point.brakeReading() ?: 0.0) > 50 || (point.longitudinalGReading() ?: 0.0) < -0.2
        val cornering = kotlin.math.abs(point.lateralG) > 0.3
        when {
            braking && cornering -> c.orange   // trail braking
            braking              -> Color(0xFFCC2200)  // hard braking — red-orange
            cornering && kotlin.math.abs(point.lateralG) > 0.6 -> c.warn  // hard corner
            cornering            -> c.ok       // moderate corner
            else                 -> c.accent   // cruise / acceleration
        }
    }
}

/** TEMP's key for a saved drive with no oil limits in its record (recorded before the thermal record, #784; owner's wording). */
const val NO_LIMIT_SAVED = "NO LIMIT SAVED"

/** Legend entries for each color mode — label + color pairs. */
/**
 * Legend bands in the user's units. [pointColor]'s thresholds are stored units — speed km/h (60 / 100 / 140),
 * boost psi (0 / 8 / 16) — and stay as they are (oil follows the profile's limits, [MapOilLimits]); only the printed boundaries convert, so
 * MPH reads <37 / 37–62 / 62–87 / 87+. [legendUnit] is shown once after the mode label.
 */
internal fun colorLegend(
    mode: ColorMode, prefs: UserPrefs,
    /** Required (no default): every key must say whose oil limits it shows; NONE only for a saved drive without them. */
    oilLimits: MapOilLimits,
): List<Pair<String, Color>> = when (mode) {
    ColorMode.SPEED -> {
        val (a, b, c) = listOf(60.0, 100.0, 140.0).map { prefs.displaySpeed(it) }
        listOf("<$a" to Ok, "$a–$b" to Accent, "$b–$c" to Warn, "$c+" to Orange)
    }
    ColorMode.DRIVE_MODE -> listOf("Normal" to Accent, "Sport" to Warn, "Track" to Ok, "Drift" to Orange)
    ColorMode.BOOST -> {
        val (a, b) = listOf(8.0, 16.0).map { boostValue(it, prefs) }
        listOf("Vac" to Accent, "<$a" to Ok, "$a–$b" to Warn, "$b+" to Orange)
    }
    ColorMode.THROTTLE -> listOf("<25%" to Accent, "25-50" to Ok, "50-75" to Warn, "75+" to Orange)
    ColorMode.LATERAL_G -> RoutePalette.current().let { c ->
        listOf("<0.3g" to c.plain(0), "0.3-0.6" to c.plain(1), "0.6-0.9" to c.plain(2), "0.9+" to c.plain(3),
            NO_READING_LEGEND to c.dim)
    }
    ColorMode.OIL_TEMP -> {
        val ink = com.openrs.dash.ui.Frost
        val one = oilLimits.single
        when {
            // Only a saved drive can have none (a live one uses the active profile): none was recorded with it (owner)
            oilLimits.isEmpty -> listOf(NO_LIMIT_SAVED to ink)
            one != null -> {
                val (a, b) = listOf(one.warnC, one.critC).map { prefs.displayLimit(it) }
                listOf("<$a" to ink, "$a–$b" to Warn, "$b+" to Orange)
            }
            // The profile changed during the drive: each part has its own numbers, so the legend names the levels
            else -> listOf("Below warning" to ink, "Warning" to Warn, "Critical" to Orange)
        }
    }
    ColorMode.AXLE_DELTA -> {
        val (a, b, c) = listOf(0.5, 2.0, 4.0).map { prefs.speedDelta(it).value }
        val p = RoutePalette.current()
        listOf("<$a" to p.plain(0), "$a–$b" to p.plain(1), "$b–$c" to p.plain(2), "$c+" to p.plain(3),
            NO_READING_LEGEND to p.dim)
    }

    ColorMode.DYNAMICS -> listOf("Cruise" to Accent, "Corner" to Ok, "Hard" to Warn, "Brake" to Orange)
}

private fun boostBand(psi: Double, c: RoutePalette): Color = when {
    psi < 0  -> c.accent   // cyan — vacuum
    psi < 8  -> c.ok       // green — low boost
    psi < 16 -> c.warn     // yellow — mid boost
    else     -> c.orange   // orange — full boost
}

/**
 * The legend's mode label: BOOST names the measurement coloured (#207) — TIP, BOOST (CAN 0x0F8) or legacy. TEMP (oil)
 * says "MAP N/R" unless the points' drive was saved with this build's 0x0F8 mapping ([oilPtuMapping], #229).
 */
internal fun legendLabel(mode: ColorMode, points: List<DrivePointEntity>, oilPtuMapping: String? = null): String {
    if (mode == ColorMode.OIL_TEMP && !com.openrs.dash.data.OilPtuMapping.isCurrent(oilPtuMapping))
        return "${mode.label} · MAP N/R"
    if (mode == ColorMode.AXLE_DELTA) return mode.spoken.uppercase()   // the legend says what is measured (#749)
    if (mode != ColorMode.BOOST) return mode.label
    com.openrs.dash.data.StoredBoost.primarySource(points)?.let { return it.label }
    return if (points.any { it.boostSource == null }) "BOOST · SRC N/R" else mode.label
}

/** Unit shown once after the legend's mode label ("SPD mph"); empty for unitless bands. */
internal fun legendUnit(mode: ColorMode, prefs: UserPrefs): String = when (mode) {
    ColorMode.SPEED -> prefs.speedUnitText
    ColorMode.BOOST -> prefs.boostUnitText
    ColorMode.OIL_TEMP -> prefs.tempLabel
    ColorMode.AXLE_DELTA -> prefs.speedUnitText
    else -> ""
}

/** Gauge psi (as stored) → the user's boost unit, value only ("8.0", "0.55", "55"). */
private fun boostValue(psi: Double, prefs: UserPrefs): String = prefs.boostPsi(psi).value

private fun boostText(psi: Double, prefs: UserPrefs): String = prefs.boostPsi(psi).text

// ═══════════════════════════════════════════════════════════════════════════
// Marker helpers
// ═══════════════════════════════════════════════════════════════════════════

private fun createPositionDot(): BitmapDescriptor {
    val size = 36
    val bitmap = createBitmap(size, size)
    val canvas = Canvas(bitmap)
    val cx = size / 2f
    val cy = size / 2f
    // White outer ring
    canvas.drawCircle(cx, cy, 14f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        style = Paint.Style.FILL
    })
    // Cyan inner circle (Nitrous Blue accent)
    canvas.drawCircle(cx, cy, 10f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF0091EA.toInt()
        style = Paint.Style.FILL
    })
    return BitmapDescriptorFactory.fromBitmap(bitmap)
}

/** Small orange pause marker. */
private fun createPauseMarker(): BitmapDescriptor {
    val size = 24
    val bitmap = createBitmap(size, size)
    val canvas = Canvas(bitmap)
    val cx = size / 2f
    val cy = size / 2f
    canvas.drawCircle(cx, cy, 10f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFCC00.toInt()
        style = Paint.Style.FILL
    })
    // Pause bars
    canvas.drawRect(cx - 4f, cy - 4f, cx - 1.5f, cy + 4f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF05070A.toInt()
        style = Paint.Style.FILL
    })
    canvas.drawRect(cx + 1.5f, cy - 4f, cx + 4f, cy + 4f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF05070A.toInt()
        style = Paint.Style.FILL
    })
    return BitmapDescriptorFactory.fromBitmap(bitmap)
}

/** Map a Compose Color to a Google Maps marker hue (0-360). */
private fun colorToHue(color: Color): Float {
    val hsv = FloatArray(3)
    android.graphics.Color.colorToHSV(color.toArgb(), hsv)
    return hsv[0]
}
