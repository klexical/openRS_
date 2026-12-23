package com.openrs.dash.diagnostics

import com.openrs.dash.BuildConfig
import com.openrs.dash.data.dutyLabel
import com.openrs.dash.data.DriveBookmarkEntity
import com.openrs.dash.data.DriveEntity
import com.openrs.dash.data.DrivePointEntity
import com.openrs.dash.data.speedReadingKph
import com.openrs.dash.data.rpmReading
import com.openrs.dash.data.hasWgdcSeries
import com.openrs.dash.data.wgdcReading
import com.openrs.dash.data.gearReading
import com.openrs.dash.data.throttleReading
import com.openrs.dash.data.lateralGReading
import com.openrs.dash.data.longitudinalGReading
import com.openrs.dash.data.brakeReading
import com.openrs.dash.data.steeringReading
import com.openrs.dash.data.hasWheelSpeeds
import com.openrs.dash.data.DriveThermalReview
import com.openrs.dash.data.DriveThermalSensor
import com.openrs.dash.data.THERMAL_FLAG_FRACTION
import com.openrs.dash.data.thermalFlagThresholdC
import com.openrs.dash.data.DtcResult
import com.openrs.dash.data.PeakType
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Pure-function builders for drive export formats: GPX track, CSV telemetry,
 * text summary, and DTC scan report.
 *
 * Extracted from DiagnosticExporter to separate format generation from
 * ZIP packaging and Android share intents.
 */
internal object DriveExportBuilder {

    // BuildConfig fields are platform types (null in JVM unit tests)
    private val appVersion: String get() = BuildConfig.VERSION_NAME ?: ""
    private val appBuild: Int get() = BuildConfig.VERSION_CODE

    /** The export's value for a drive's oil / PTU mapping (#229): as saved, or `not_recorded` — never inferred. */
    private fun oilPtuMappingValue(mapping: String?): String = mapping ?: "not_recorded"
    private fun oilPtuMappingValue(drive: DriveEntity): String = oilPtuMappingValue(drive.oilPtuMapping)

    /** The unit of the profile's `avgFuelMpg`: imperial gallons, as the figure has always been computed. */
    const val AVG_FUEL_MPG_UNIT = "mpg (UK)"

    /**
     * The namespace of the GPX's `openrs:` extension elements: this repository's URL (#390; builds before it declared a URL
     * under another account). An identifier, not a link: nothing in the app or Sapphire reads it as of this change.
     */
    const val GPX_EXTENSION_NAMESPACE = "https://github.com/klexical/openRS_"

    /**
     * The text summary's line for a fault code whose module asks for a warning lamp (#745). The export's own wording:
     * a change to what the screen says does not change an export (`DtcWarningLampStorageTest` holds the line).
     */
    const val DTC_WARNING_LAMP_LINE = "Warning lamp on"

    // ── Readings not yet received (#523): an empty field (CSV) or no element (GPX) in every format, never the sentinel.
    //    The recorder stores VehicleState as it stands, so a point taken before a frame or poll arrived holds the
    //    sentinel (CLAUDE.md, VehicleState Rules). Each rule matches the app's own reading of that field. ──

    /** A temperature: −99 until received; anything at or below −90 °C is no reading (as DRIVE, the peaks, the thermal record). */
    private fun receivedTempC(c: Double): Double? = c.takeIf { it > -90.0 }

    /** The fuel level: 0.0 until 0x380 arrives (VehicleState's default), −1 as the point's default; DRIVE, TRIP and
     *  [com.openrs.dash.data.FuelUsed] read only a level above 0 as a reading. */
    private fun receivedFuelPct(pct: Double): Double? = pct.takeIf { it > 0.0 }

    /** A polled scalar with the −1 sentinel (TPMS pressure); 0 is a reading. */
    private fun receivedPolled(v: Double): Double? = v.takeIf { it >= 0.0 }

    /** TIP actual / desired, kPa absolute: the recorder writes 0.0 when no fresh decode is at the point. */
    private fun receivedAbsKpa(kpa: Double): Double? = kpa.takeIf { it > 0.0 }

    /** [v] in [pattern] (Locale.ROOT), or an empty field when there is no reading. */
    private fun field(v: Double?, pattern: String): String = v?.let { pattern.format(Locale.ROOT, it) } ?: ""

    /** One `openrs:` extension element of a GPX track point, to one decimal; none when there is no reading. */
    private fun StringBuilder.gpxReading(name: String, v: Double?) {
        if (v != null) appendLine("          <openrs:$name>${"%.1f".format(Locale.ROOT, v)}</openrs:$name>")
    }

    /**
     * GPX times, to the millisecond (#524): points are about 1 s apart and not on whole seconds, so whole-second times
     * gave consecutive points the same time. xsd:dateTime takes the fraction.
     */
    private fun gpxTimeFormat() = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }

    fun buildGpx(drive: DriveEntity, points: List<DrivePointEntity>, ts: String): String {
        val isoFmt = gpxTimeFormat()
        return buildString {
            appendLine("""<?xml version="1.0" encoding="UTF-8"?>""")
            appendLine("""<gpx version="1.1" creator="openRS_ v${appVersion}" """)
            appendLine("""    xmlns="http://www.topografix.com/GPX/1/1" """)
            appendLine("""    xmlns:openrs="$GPX_EXTENSION_NAMESPACE">""")
            appendLine("  <metadata>")
            appendLine("    <name>openRS_ Drive $ts</name>")
            appendLine("    <time>${isoFmt.format(Date(drive.startTime))}</time>")
            // #229: which 0x0F8 bytes oilC / ptuC came from — the drive's own record, "not_recorded" for older drives
            appendLine("    <extensions><openrs:oilPtuMapping>${oilPtuMappingValue(drive)}</openrs:oilPtuMapping></extensions>")
            appendLine("  </metadata>")
            appendLine("  <trk>")
            appendLine("    <name>Focus RS MK3 Drive</name>")

            // Split into segments at pause gaps (>5s between consecutive points)
            appendLine("    <trkseg>")
            var prevTimestamp = 0L
            points.forEach { pt ->
                if (prevTimestamp > 0 && pt.timestamp - prevTimestamp > 5000) {
                    // Pause gap — close segment and start new one
                    appendLine("    </trkseg>")
                    appendLine("    <trkseg>")
                }
                appendLine("""      <trkpt lat="${pt.lat}" lon="${pt.lng}">""")
                // No <ele> (#524): a point records no altitude, and GPX's ele is optional — 0 was made up
                appendLine("        <time>${isoFmt.format(Date(pt.timestamp))}</time>")
                appendLine("        <extensions>")
                gpxReading("speed", pt.speedReadingKph())          // none when no current speed (#515)
                // A car value with no current reading at the point has no element (#722); the gear element stays, empty
                pt.rpmReading()?.let { appendLine("          <openrs:rpm>$it</openrs:rpm>") }
                appendLine("          <openrs:gear>${pt.gearReading() ?: ""}</openrs:gear>")
                pt.boostReadingPsi()?.let { appendLine("          <openrs:boostPsi>${"%.2f".format(Locale.ROOT, it)}</openrs:boostPsi>") }
                pt.boostSource?.takeIf { it != "NONE" }?.let { appendLine("          <openrs:boostSource>$it</openrs:boostSource>") }
                // A reading not yet received has no element (#523)
                gpxReading("coolantC", receivedTempC(pt.coolantTempC))
                gpxReading("oilC", receivedTempC(pt.oilTempC))
                gpxReading("ambientC", receivedTempC(pt.ambientTempC))
                gpxReading("rduC", receivedTempC(pt.rduTempC))
                gpxReading("ptuC", receivedTempC(pt.ptuTempC))
                gpxReading("fuelPct", receivedFuelPct(pt.fuelLevelPct))
                pt.lateralGReading()?.let { appendLine("          <openrs:lateralG>${"%.3f".format(Locale.ROOT, it)}</openrs:lateralG>") }
                pt.longitudinalGReading()?.let { appendLine("          <openrs:longitudinalG>${"%.3f".format(Locale.ROOT, it)}</openrs:longitudinalG>") }
                gpxReading("brakePressure", pt.brakeReading())
                gpxReading("steeringAngle", pt.steeringReading())
                appendLine("          <openrs:driveMode>${pt.driveMode}</openrs:driveMode>")
                appendLine("        </extensions>")
                appendLine("      </trkpt>")
                prevTimestamp = pt.timestamp
            }
            appendLine("    </trkseg>")
            appendLine("  </trk>")
            append("</gpx>")
        }
    }

    /**
     * True when the drive has a measured route — GPS was available and points were recorded.
     * GPX, RaceChrono and TrackAddict are routes, so only these drives get them.
     */
    fun hasRoute(drive: DriveEntity, points: List<DrivePointEntity>): Boolean =
        drive.hasGps && points.isNotEmpty()

    /**
     * Track files for one drive, in ZIP order: GPX (route only) then the drive CSV. Recorded
     * telemetry gets a CSV whether or not GPS was available (as on main, e5080c8); a no-GPS
     * drive leaves lat / lng empty. A drive with no points gets neither — nothing is made up.
     * A null name leaves that file out (export component off).
     */
    fun driveTrackFiles(
        drive: DriveEntity,
        points: List<DrivePointEntity>,
        gpxTs: String,
        gpxName: String?,
        csvName: String?,
    ): List<Pair<String, String>> = buildList {
        if (points.isEmpty()) return@buildList
        if (gpxName != null && hasRoute(drive, points)) add(gpxName to buildGpx(drive, points, gpxTs))
        if (csvName != null) add(csvName to buildCsv(points, hasGps = drive.hasGps, oilPtuMapping = drive.oilPtuMapping))
    }

    /**
     * Drive telemetry CSV. [hasGps] false writes empty lat / lng (the knock CSV's convention). The format line names the
     * drive's [oilPtuMapping] (#229) — `not_recorded` unless the drive was saved with one; the row count is unchanged.
     * A reading not yet received at the point is an empty field (#523): the temperatures, fuel, tyre pressures and
     * temperatures, TIP actual / desired and WGDC.
     */
    fun buildCsv(points: List<DrivePointEntity>, hasGps: Boolean = true, oilPtuMapping: String? = null): String = buildString {
        val hasDuty = points.hasWgdcSeries()
        appendLine("# openrs_csv_v2 oil_ptu_mapping=${oilPtuMappingValue(oilPtuMapping)}")
        appendLine(
            "timestamp_ms,lat,lng,speed_kph,rpm,gear,boost_psi," +
            "coolant_c,oil_c,ambient_c,rdu_c,ptu_c,fuel_pct," +
            "tire_press_lf_psi,tire_press_rf_psi,tire_press_lr_psi,tire_press_rr_psi," +
            "tire_temp_lf_c,tire_temp_rf_c,tire_temp_lr_c,tire_temp_rr_c," +
            "wheel_fl_kph,wheel_fr_kph,wheel_rl_kph,wheel_rr_kph," +
            "lateral_g,longitudinal_g,brake_pressure,steering_angle,throttle_pct,drive_mode,race_ready," +
            "tip_actual_kpa,boost_target_kpa,wgdc_pct," +
            // #207 provenance: empty for points recorded before the rule (never inferred); boost_psi empty when no source
            "boost_source,baro_kpa," +
            // #271: PCM 0xF40B MAP, kPa absolute, beside TIP; empty when no fresh decode at the point (or before v15);
            // saturated = 1 at the byte's 255 ceiling (at least 255 kPa, not a measurement)
            "map_f40b_kpa_abs,map_f40b_saturated"
        )
        points.forEach { pt ->
            appendLine(
                "${pt.timestamp}," +
                (if (hasGps) "${"%.6f".format(Locale.ROOT, pt.lat)},${"%.6f".format(Locale.ROOT, pt.lng)}," else ",,") +
                "${field(pt.speedReadingKph(), "%.2f")}," +    // empty when no current speed (#515)
                "${pt.rpmReading() ?: ""}," +                  // empty when no current reading (#722), like every car value below
                "${csvEscape(pt.gearReading() ?: "")}," +
                "${pt.boostReadingPsi()?.let { "%.3f".format(Locale.ROOT, it) } ?: ""}," +
                "${field(receivedTempC(pt.coolantTempC), "%.1f")}," +
                "${field(receivedTempC(pt.oilTempC), "%.1f")}," +
                "${field(receivedTempC(pt.ambientTempC), "%.1f")}," +
                "${field(receivedTempC(pt.rduTempC), "%.1f")}," +
                "${field(receivedTempC(pt.ptuTempC), "%.1f")}," +
                "${field(receivedFuelPct(pt.fuelLevelPct), "%.1f")}," +
                "${field(receivedPolled(pt.tirePressLF), "%.2f")}," +
                "${field(receivedPolled(pt.tirePressRF), "%.2f")}," +
                "${field(receivedPolled(pt.tirePressLR), "%.2f")}," +
                "${field(receivedPolled(pt.tirePressRR), "%.2f")}," +
                "${field(receivedTempC(pt.tireTempLF), "%.1f")}," +
                "${field(receivedTempC(pt.tireTempRF), "%.1f")}," +
                "${field(receivedTempC(pt.tireTempLR), "%.1f")}," +
                "${field(receivedTempC(pt.tireTempRR), "%.1f")}," +
                "${field(pt.wheelSpeedFL.takeIf { pt.hasWheelSpeeds() }, "%.2f")}," +
                "${field(pt.wheelSpeedFR.takeIf { pt.hasWheelSpeeds() }, "%.2f")}," +
                "${field(pt.wheelSpeedRL.takeIf { pt.hasWheelSpeeds() }, "%.2f")}," +
                "${field(pt.wheelSpeedRR.takeIf { pt.hasWheelSpeeds() }, "%.2f")}," +
                "${field(pt.lateralGReading(), "%.4f")}," +
                "${field(pt.longitudinalGReading(), "%.4f")}," +
                "${field(pt.brakeReading(), "%.1f")}," +
                "${field(pt.steeringReading(), "%.1f")}," +
                "${field(pt.throttleReading(), "%.1f")}," +
                "${csvEscape(pt.driveMode)}," +
                "${pt.isRaceReady}," +
                "${field(receivedAbsKpa(pt.tipActualKpa), "%.2f")}," +
                "${field(receivedAbsKpa(pt.boostTargetKpa), "%.2f")}," +
                // Preserve both bytes across import. Rounding to 1 decimal could turn a value below 95% into a warning.
                "${if (hasDuty) pt.wgdcReading()?.toString().orEmpty() else ""}," +
                "${pt.boostSource ?: ""}," +
                "${pt.baroKpa?.let { "%.1f".format(Locale.ROOT, it) } ?: ""}," +
                "${pt.mapKpa?.let { "%.0f".format(Locale.ROOT, it) } ?: ""}," +
                (pt.mapKpa?.let { if (com.openrs.dash.data.MapF40b.isSaturated(it)) "1" else "0" } ?: "")
            )
        }
    }

    /**
     * Legacy research table. Neither the cylinder nor the scale of a candidate row is verified (#824).
     * v2 (rc.5): `cylinder` column (1–3, 0 = legacy cylinder 1). Old 0x03EF rows remain in storage only (#222).
     * An empty string means there is no table to include in the archive.
     */
    fun buildKnockCsv(events: List<com.openrs.dash.data.KnockEventEntity>): String = buildString {
        if (events.none { it.cylinder != 4 }) return@buildString
        appendLine("# openrs_knock_csv_v2")
        appendLine("timestamp_ms,kr_deg,rpm,boost_psi,iat_c,throttle_pct,gear_est,lat,lng,cylinder,boost_source")
        events.forEach { ev ->
            if (ev.cylinder == 4) return@forEach  // #222: withdrawn attribution, including previously saved drives
            appendLine(
                "${ev.timestamp}," +
                "${"%.2f".format(Locale.ROOT, ev.krDeg)}," +
                "${ev.rpm.takeIf { it >= 0 }?.toString().orEmpty()}," +
                "${if (ev.boostSource == "NONE") "" else "%.2f".format(Locale.ROOT, ev.boostPsi)}," +
                "${field(receivedTempC(ev.iatC), "%.1f")}," +             // empty when no intake temperature was received (#750)
                "${"%.1f".format(Locale.ROOT, ev.throttlePct)}," +
                "${ev.gearEst.takeIf { it > 0 }?.toString().orEmpty()}," +
                "${ev.lat?.let { "%.6f".format(Locale.ROOT, it) } ?: ""}," +
                "${ev.lng?.let { "%.6f".format(Locale.ROOT, it) } ?: ""}," +
                "${ev.cylinder}," +
                (ev.boostSource ?: "")
            )
        }
    }

    fun buildSummary(drive: DriveEntity, points: List<DrivePointEntity>): String = buildString {
        // endTime = 0 while the drive is still recording (diag export mid-drive): measure to the last point instead of
        // printing 0 s. The rest of the summary is STOP's at this moment (#321); only these three come at drive end.
        val inProgress = drive.endTime <= 0
        val endMs = if (!inProgress) drive.endTime else points.lastOrNull()?.timestamp ?: drive.startTime
        val durationMs = (endMs - drive.startTime).coerceAtLeast(0L)
        val elapsedSec = durationMs / 1000L
        appendLine("═══════════════════════════════════════════════════════════")
        appendLine("  openRS_ Drive Summary")
        appendLine("  App         : v${appVersion} (build ${appBuild})")
        appendLine("  Points      : ${points.size}")
        if (inProgress) appendLine("  Status      : IN PROGRESS — end time, name and laps are written at drive end")
        appendLine("═══════════════════════════════════════════════════════════")
        appendLine()
        appendLine("  Distance    : ${"%.2f".format(java.util.Locale.ROOT, drive.distanceKm)} km  (${"%.2f".format(java.util.Locale.ROOT, drive.distanceKm * 0.621371)} mi)")
        appendLine("  Duration    : ${elapsedSec / 3600}h ${(elapsedSec % 3600) / 60}m ${elapsedSec % 60}s")
        appendLine("  Avg Speed   : ${"%.1f".format(java.util.Locale.ROOT, drive.avgSpeedKph)} km/h")
        appendLine("  Max Speed   : ${"%.1f".format(java.util.Locale.ROOT, drive.maxSpeedKph)} km/h")
        appendLine()
        // #336: 0.0 stored = no figure (the level never dropped by enough gauge steps to be fuel), never "0.00 L"
        appendLine("  Fuel Used   : " + if (drive.fuelUsedL > 0) "${"%.2f".format(java.util.Locale.ROOT, drive.fuelUsedL)} L" else "—")
        appendLine("  Peak RPM    : ${drive.peakRpm}")
        // #207: only a drive recorded under a rule says which source — an older drive's peak is as recorded, source
        // unknown; a drive with no reading says so (never "0.0")
        appendLine("  Peak Boost  : " + when (val peak = com.openrs.dash.data.StoredBoost.drivePeak(drive)) {
            is com.openrs.dash.data.StoredBoost.Reading -> "${"%.1f".format(java.util.Locale.ROOT, peak.psi)} PSI (" +
                when (peak.source) {
                    com.openrs.dash.data.BoostSource.TIP_033E -> "TIP 0x033E − baro"
                    com.openrs.dash.data.BoostSource.MANIFOLD -> "manifold: CAN 0x0F8 boost, vacuum MAP 0xF40B − baro"
                    else -> "CAN 0x0F8"
                } + ")"
            else -> if (drive.boostPolicy == null) "${"%.1f".format(java.util.Locale.ROOT, drive.peakBoostPsi)} PSI (source not recorded)"
                    else "— (no boost reading recorded)"
        })
        appendLine("  Track files : RaceChrono / TrackAddict CSVs carry no pressure column — their only one is named \"Boost\", " +
            "which can't say TIP or a missing source; the drive CSV has every reading with its source")
        appendLine("  Boost source: " + when (drive.boostPolicy) {
            null -> "not recorded — this drive predates per-reading boost provenance (values as recorded)"
            "rc7-boost-v2" -> "per reading (rc7-boost-v2, development builds only): CAN 0x0F8 while fresh unless judged " +
                "not tracking at full throttle, else TIP − measured baro; none → no reading"
            com.openrs.dash.data.BoostRule.POLICY -> "per reading (${drive.boostPolicy}): manifold boost as a boost / vacuum " +
                "gauge reads it: CAN 0x0F8 byte 5 while fresh, below zero MAP 0xF40B − measured baro; no fresh 0x0F8 → no reading"
            else -> "per reading (${drive.boostPolicy}): TIP 0x033E − measured baro while fresh, else CAN 0x0F8 while " +
                "fresh; none → no reading"
        })
        appendLine("  Oil / PTU   : " + com.openrs.dash.data.OilPtuMapping.describe(drive.oilPtuMapping))
        appendLine("  Peak Lat G  : ${"%.2f".format(java.util.Locale.ROOT, drive.peakLateralG)} g")
        if (drive.avgStftPct != null || drive.avgLtftPct != null) {
            fun pct(v: Double?) = v?.let { "%+.1f%%".format(java.util.Locale.ROOT, it) } ?: "—"
            appendLine("  Fuel Trims  : STFT ${pct(drive.avgStftPct)}  LTFT ${pct(drive.avgLtftPct)}  (${drive.trimSamples} warm samples)")
        }
        drive.pullCount?.let { total ->
            // #824: the legacy threshold counts samples during pulls, not confirmed ECU events.
            val sampled = drive.knockPullCount?.takeIf { it in 0..total }
            val pulls = sampled?.let { "$it of $total WOT pulls with research samples" }
                ?: "$total WOT pulls, research count unavailable"
            appendLine("  Ignition    : $pulls. Knock not checked.")
            appendLine("  Research only. Signal identity, units and cylinder assignments are unverified.")
            appendLine("  Stored historical counts may include withdrawn 0x03EF samples. The CSV excludes them.")
        }
        com.openrs.dash.data.BoostSweepStats.from(points)?.let { bs ->
            appendLine("  Boost Sweep : avg Δ ${"%+.1f".format(java.util.Locale.ROOT, bs.avgDeltaPsi)} PSI, worst ${"%.1f".format(java.util.Locale.ROOT, bs.worstDeltaPsi)} PSI${bs.worstRpm?.let { " @ $it rpm" } ?: ""}, " +
                "WGDC max ${bs.maxWgdc?.let { dutyLabel(it) } ?: "unavailable"}" +
                (bs.avgWgdcAtPeak?.let { ", ${dutyLabel(it)} at peak" } ?: ""))
            for (g in bs.byGear) {
                appendLine("    Gear ${g.gear}    : peak TIP ≈${"%.1f".format(java.util.Locale.ROOT, g.peakBoostPsi)} PSI ${if (g.baroMeasured) "vs measured baro" else "vs std atmosphere"}, avg Δ ${"%+.1f".format(java.util.Locale.ROOT, g.avgDeltaPsi)} PSI (${g.samples} samples)")
            }
        }
        appendLine()
        if (drive.driveModeBreakdown != "{}") {
            appendLine("  Drive mode breakdown:")
            try {
                val json = org.json.JSONObject(drive.driveModeBreakdown)
                json.keys().forEach { key ->
                    val pct = json.getDouble(key) * 100
                    appendLine("    ${key.padEnd(10)} : ${"%.0f".format(java.util.Locale.ROOT, pct)}%")
                }
            } catch (_: Exception) {}
        }
        appendLine()
        appendLine("═══════════════════════════════════════════════════════════")
    }

    fun buildDtcText(dtcResults: List<DtcResult>, scan: com.openrs.dash.data.DtcScanRecord? = null): String = buildString {
        appendLine("═══════════════════════════════════════════════════════════")
        appendLine("  openRS_ DTC Scan Report")
        appendLine("  App : v${appVersion} (build ${appBuild})")
        if (scan != null) {
            appendLine("  Scan: ${DiagnosticReportBuilder.dtcScanLine(scan)}")
            appendLine("  Modules: " + scan.modules.entries.joinToString(", ") { (m, st) -> "$m ${st?.name ?: "NO_ANSWER"}" })
            scan.notes.forEach { (m, n) -> appendLine("  $m: $n") }    // a write that failed (#215)
        }
        appendLine("═══════════════════════════════════════════════════════════")
        appendLine()
        val grouped = dtcResults.groupBy { it.module }
        val order   = listOf("PCM", "BCM", "ABS", "AWD", "PSCM", "GFM")
        for (mod in order) {
            val codes = grouped[mod] ?: continue
            appendLine("─── $mod ────────────────────────────────────────────────────")
            codes.forEach { dtc ->
                val desc = if (dtc.description.isNotEmpty()) dtc.description else "(no description)"
                appendLine("  ${dtc.displayCode}  [${dtc.status.label}]  $desc")
                // On a line of its own (#745): the code's line keeps the shape Sapphire's text import reads
                if (dtc.warningLamp == true) appendLine("      $DTC_WARNING_LAMP_LINE")
            }
            appendLine()
        }
        appendLine("Total: ${dtcResults.size} fault code(s) across ${dtcResults.map { it.module }.distinct().size} module(s)")
        appendLine("═══════════════════════════════════════════════════════════")
    }

    /**
     * Build a machine-readable JSON DTC scan report for Sapphire import.
     */
    fun buildDtcJson(dtcResults: List<DtcResult>, scan: com.openrs.dash.data.DtcScanRecord? = null): String {
        val root = JSONObject()
        root.put("version", 1)
        // Additive (#215): scan status + module coverage — Sapphire reads `codes` and ignores unknown keys
        if (scan != null) root.put("scan", DiagnosticReportBuilder.dtcScanJson(scan))
        root.put("timestamp", System.currentTimeMillis())
        root.put("app", "openRS_ v${appVersion}")
        root.put("totalCodes", dtcResults.size)

        val codesArray = org.json.JSONArray()
        for (dtc in dtcResults) {
            val obj = JSONObject().apply {
                put("module", dtc.module)
                put("code", dtc.code)
                // Full fault identity (#215): failure type byte when known; `code` stays the base code for lookups
                dtc.failureType?.let { put("failureType", String.format(java.util.Locale.ROOT, "%02X", it)); put("fullCode", dtc.displayCode) }
                put("description", dtc.description)
                put("status", dtc.status.name)
                // Additive (#745): status bit 7, the module asks for a warning lamp. Left out when not known
                dtc.warningLamp?.let { put("warningLamp", it) }
                put("severity", com.openrs.dash.data.DtcSeverity.fromCode(dtc.code).name)
            }
            // Include freeze frame if available
            val ff = dtc.freezeFrame
            if (ff != null) {
                val ffObj = JSONObject().apply {
                    put("recordNumber", ff.recordNumber)
                    put("identifierCount", ff.identifierCount)
                    put("dataLength", ff.dataLength)
                    put("entries", JSONArray()) // No verified snapshot layout. Keep opaque bytes local.
                }
                obj.put("freezeFrame", ffObj)
            }
            codesArray.put(obj)
        }
        root.put("codes", codesArray)
        return root.toString(2)
    }

    /**
     * Build a structured JSON profile for Sapphire web dashboard import.
     * Includes drive summary, peak events with GPS, thermal progression,
     * and a mode timeline derived from point-level drive mode transitions.
     */
    fun buildProfileJson(
        drive: DriveEntity,
        points: List<DrivePointEntity>,
        bookmarks: List<DriveBookmarkEntity> = emptyList(),
        laps: List<com.openrs.dash.data.LapEntity> = emptyList(),
        perfRuns: List<com.openrs.dash.data.PerfRunEntity> = emptyList()
    ): String {
        val root = JSONObject()
        root.put("version", 2)

        // ── Drive summary ────────────────────────────────────────
        val driveObj = JSONObject().apply {
            put("startTime", drive.startTime)
            put("endTime", drive.endTime)
            put("distanceKm", drive.distanceKm)
            put("avgSpeedKph", drive.avgSpeedKph)
            put("maxSpeedKph", drive.maxSpeedKph)
            put("peakRpm", drive.peakRpm)
            // #207 provenance — present only for drives recorded under a rule; absent = unknown, never assumed. A drive
            // recorded under a rule with no boost reading has no peak (never 0); older drives: as recorded
            if (drive.boostPolicy == null || com.openrs.dash.data.StoredBoost.drivePeak(drive) != com.openrs.dash.data.StoredBoost.Unavailable)
                put("peakBoostPsi", drive.peakBoostPsi)
            drive.peakBoostSource?.let { put("peakBoostSource", it) }
            drive.boostPolicy?.let { put("boostPolicy", it) }
            put("peakLateralG", drive.peakLateralG)
            put("peakOilTempC", drive.peakOilTempC)
            put("peakCoolantTempC", drive.peakCoolantTempC)
            // #229: which 0x0F8 bytes oil / PTU came from — present only when saved with the drive; absent = unknown
            drive.oilPtuMapping?.let { put("oilPtuMapping", it) }
            put("fuelUsedL", drive.fuelUsedL)
            drive.fuelSpanKm?.let { put("fuelSpanKm", it) }
            put("tags", drive.tags)
            // T5A: fuel economy averages
            if (drive.avgFuelL100km > 0) put("avgFuelL100km", drive.avgFuelL100km)
            // The stored figure is imperial mpg (282.48 / L/100 km) and its name says no unit: the unit goes beside it.
            // Additive: a reader that ignores it reads what it read before
            if (drive.avgFuelMpg > 0) { put("avgFuelMpg", drive.avgFuelMpg); put("avgFuelMpgUnit", AVG_FUEL_MPG_UNIT) }
        }
        root.put("drive", driveObj)

        // ── Fuel trim drift (rc.5) — warm-engine averages of fresh STFT/LTFT polls ──
        if (drive.avgStftPct != null || drive.avgLtftPct != null) {
            root.put("fuelTrim", JSONObject().apply {
                drive.avgStftPct?.let { put("avgStftPct", it) }
                drive.avgLtftPct?.let { put("avgLtftPct", it) }
                put("samples", drive.trimSamples)
            })
        }

        // ── Peak events (best per type from recorded points) ─────
        val peaksArray = JSONArray()
        data class PeakCandidate(val type: PeakType, val value: Double, val lat: Double, val lng: Double, val ts: Long,
                                 val source: String? = null)
        val bestPeaks = mutableMapOf<PeakType, PeakCandidate>()

        for (pt in points) {
            val candidates = listOfNotNull(
                // A point with no current reading of a value is no candidate for its peak (#515, #722)
                pt.rpmReading()?.let { PeakCandidate(PeakType.RPM, it.toDouble(), pt.lat, pt.lng, pt.timestamp) },
                pt.lateralGReading()?.let { PeakCandidate(PeakType.LATERAL_G, Math.abs(it), pt.lat, pt.lng, pt.timestamp) },
                pt.speedReadingKph()?.let { PeakCandidate(PeakType.SPEED, it, pt.lat, pt.lng, pt.timestamp) }
            )
            for (c in candidates) {
                val existing = bestPeaks[c.type]
                if (existing == null || c.value > existing.value) {
                    bestPeaks[c.type] = c
                }
            }
        }
        for (peak in bestPeaks.values) {
            if (peak.value <= 0.0) continue
            peaksArray.put(JSONObject().apply {
                put("type", peak.type.name)
                put("value", peak.value)
                if (drive.hasGps) {
                    put("lat", peak.lat)
                    put("lng", peak.lng)
                }
                put("timestampMs", peak.ts)
                peak.source?.let { put("source", it) }
            })
        }
        // #207: one BOOST peak per measurement (TIP, CAN 0x0F8, or legacy without a source) — never one max across
        // them; a genuine 0 is a peak, a point without a reading is none
        points.mapNotNull { pt -> (com.openrs.dash.data.StoredBoost.point(pt) as? com.openrs.dash.data.StoredBoost.Reading)?.let { pt to it.source.name }
                ?: (pt.boostSource == null).takeIf { it }?.let { pt to null } }
            .groupBy({ it.second }, { it.first })
            .forEach { (source, pts) ->
                val best = pts.maxBy { it.boostPsi }
                if (source == null && best.boostPsi <= 0.0) return@forEach        // legacy: as before, a positive peak only
                peaksArray.put(JSONObject().apply {
                    put("type", PeakType.BOOST.name)
                    put("value", best.boostPsi)
                    if (drive.hasGps) {
                        put("lat", best.lat)
                        put("lng", best.lng)
                    }
                    put("timestampMs", best.timestamp)
                    source?.let { put("source", it) }
                })
            }
        root.put("peaks", peaksArray)
        // #207: how many recorded points came from each boost source (only points that carry one)
        points.mapNotNull { it.boostSource }.groupingBy { it }.eachCount().takeIf { it.isNotEmpty() }?.let { counts ->
            root.put("boostSources", JSONObject().apply { counts.forEach { (k, v) -> put(k, v) } })
        }

        // ── Boost sweep (rc.4) ──────────────────────────────────
        com.openrs.dash.data.BoostSweepStats.from(points)?.let { bs ->
            root.put("boostSweep", JSONObject().apply {
                put("avgDeltaPsi", bs.avgDeltaPsi)
                put("worstDeltaPsi", bs.worstDeltaPsi)
                bs.worstRpm?.let { put("worstRpm", it) }   // left out when that point had no current RPM (#722)
                put("maxWgdcPct", bs.maxWgdc ?: JSONObject.NULL)
                put("wgdcSaturated", bs.wgdcSaturated ?: JSONObject.NULL)
                put("loadedSamples", bs.sampleCount)
                bs.avgWgdcAtPeak?.let { put("avgWgdcAtPeakPct", it) }
                put("byGear", JSONArray().apply {
                    for (g in bs.byGear) put(JSONObject().apply {
                        put("gear", g.gear)
                        put("peakBoostPsi", g.peakBoostPsi)
                        put("avgDeltaPsi", g.avgDeltaPsi)
                        put("samples", g.samples)
                        put("reference", if (g.baroMeasured) "measuredBaro" else "standardAtmosphere")
                    })
                })
            })
        }

        // ── Thermal progression ──────────────────────────────────
        // Read through the same parser as TRIP's TEMP badge and the drive summary (DriveThermalReview): the limits
        // saved with the drive, never the current profile. °C throughout, like the rest of this file.
        val review = DriveThermalReview.from(drive.thermalPeaksJson)
        val thermalObj = JSONObject()
        // Each curve only when its start / peak / end are coherent valid readings (DriveThermalReview.progression):
        // endpoints from the record's first / last fresh readings, else the stored start / stop readings (oil, coolant)
        // or first / last point (PTU, RDU, current records only — a legacy drive-end value is not a peak). Otherwise the
        // curve is left out — consumers treat a missing curve as no data — and the peak stays in `drive` / `thermalRecord`.
        fun firstLast(f: (DrivePointEntity) -> Double) =
            (points.firstOrNull { f(it) > -90 }?.let(f) ?: -99.0) to (points.lastOrNull { f(it) > -90 }?.let(f) ?: -99.0)
        val ptuEnds = firstLast { it.ptuTempC }
        val rduEnds = firstLast { it.rduTempC }
        for ((s, stored) in listOf(
            DriveThermalSensor.OIL to Triple(drive.startOilTempC, drive.peakOilTempC, drive.endOilTempC),
            DriveThermalSensor.COOLANT to Triple(drive.startCoolantTempC, drive.peakCoolantTempC, drive.endCoolantTempC),
            DriveThermalSensor.PTU to Triple(ptuEnds.first, -99.0, ptuEnds.second),
            DriveThermalSensor.RDU to Triple(rduEnds.first, -99.0, rduEnds.second),
        )) {
            val p = review.progression(s, stored.first, stored.second, stored.third).takeIf { it.complete } ?: continue
            thermalObj.put(s.exportKey, JSONObject().apply {
                put("startC", p.startC!!)
                put("peakC", p.peakC!!)
                put("endC", p.endC!!)
            })
        }
        root.put("thermalProgression", thermalObj)
        root.put("thermalRecord", buildThermalRecordJson(review, drive.startTime, drive.oilPtuMapping))

        // ── Mode timeline (detect transitions in point sequence) ─
        val modeTimeline = JSONArray()
        if (points.isNotEmpty()) {
            val driveStart = drive.startTime
            var currentMode = points.first().driveMode
            var segmentStartMs = points.first().timestamp - driveStart

            for (i in 1 until points.size) {
                val pt = points[i]
                if (pt.driveMode != currentMode) {
                    val segmentEndMs = pt.timestamp - driveStart
                    modeTimeline.put(JSONObject().apply {
                        put("mode", currentMode)
                        put("startMs", segmentStartMs)
                        put("endMs", segmentEndMs)
                    })
                    currentMode = pt.driveMode
                    segmentStartMs = segmentEndMs
                }
            }
            // Close final segment
            val finalEndMs = if (drive.endTime > 0) drive.endTime - driveStart
                             else points.last().timestamp - driveStart
            modeTimeline.put(JSONObject().apply {
                put("mode", currentMode)
                put("startMs", segmentStartMs)
                put("endMs", finalEndMs)
            })
        }
        root.put("modeTimeline", modeTimeline)

        // ── Bookmarks ───────────────────────────────────────────
        if (bookmarks.isNotEmpty()) {
            val bmArray = JSONArray()
            // MARK can refer to a fix from before the tap. Its time is the note time, not the fix time.
            val route = if (hasRoute(drive, points)) points.asSequence().filter { it.driveId == drive.id }
                .map { it.lat to it.lng }.toHashSet() else emptySet()
            bookmarks.forEach { bm ->
                bmArray.put(JSONObject().apply {
                    put("timestamp", bm.timestamp)
                    // An observer's note, not a decoded signal; relMs = time from the drive's start
                    put("kind", com.openrs.dash.data.ObserverNote.KIND)
                    put("relMs", bm.timestamp - drive.startTime)
                    if (bm.driveId == drive.id && (bm.lat to bm.lng) in route) {
                        put("lat", bm.lat)
                        put("lng", bm.lng)
                    }
                    put("label", bm.label)
                    put("speedKph", bm.speedKph.takeIf { it >= 0 } ?: JSONObject.NULL)
                    put("rpm", bm.rpm.takeIf { it >= 0 } ?: JSONObject.NULL)
                    // no boost: bookmarks store no source (#207), so a value couldn't be named
                })
            }
            root.put("bookmarks", bmArray)
        }

        // ── Laps (T5B) ─────────────────────────────────────────
        if (laps.isNotEmpty()) {
            val lapsArray = JSONArray()
            laps.forEach { lap ->
                lapsArray.put(JSONObject().apply {
                    put("lapNumber", lap.lapNumber)
                    put("lapTimeMs", lap.lapTimeMs)
                    if (lap.peakRpm > 0) put("peakRpm", lap.peakRpm)
                    // no boost: a lap's peak mixes sources and has no source column (#207)
                    if (lap.peakLateralG > 0) put("peakLateralG", lap.peakLateralG)
                    if (lap.peakSpeedKph > 0) put("peakSpeedKph", lap.peakSpeedKph)
                })
            }
            root.put("laps", lapsArray)
        }

        // ── Performance runs (T5C) ─────────────────────────────
        if (perfRuns.isNotEmpty()) {
            val runsArray = JSONArray()
            perfRuns.forEach { run ->
                runsArray.put(JSONObject().apply {
                    put("type", if (run.zeroTo100Ms != null) "0-100" else "0-60")
                    put("timeMs", run.zeroTo60Ms)
                    if (run.zeroTo100Ms != null) put("timeTo100Ms", run.zeroTo100Ms)
                    run.launchRpmReading()?.let { put("launchRpm", it) }
                    // no boost: perf_runs store no source (#207) — shown on PERF with its source, not exported
                    if (run.densityAltFt != null) put("densityAltFt", run.densityAltFt)
                    if (run.ambientTempC > -90) put("ambientTempC", run.ambientTempC)
                })
            }
            root.put("perfRuns", runsArray)
        }

        return root.toString(2)
    }

    /**
     * The drive's thermal record for the profile export: which basis it has, the saved limits per profile segment,
     * the true peaks and — separately — the reading behind each TEMP flag (a higher STREET peak and a lower RACE flag
     * stay distinct). All temperatures °C ("…C" keys). Legacy drives export their drive-end readings as `driveEndC`
     * against the old fixed limit, never as peaks or under a profile; drives without a record say so.
     */
    internal fun buildThermalRecordJson(review: DriveThermalReview, driveStartMs: Long, oilPtuMapping: String? = null): JSONObject = JSONObject().apply {
        put("basis", review.basis.name.lowercase())
        // #229: the drive's own mapping (DriveEntity.oilPtuMapping), never inferred from the basis / record format
        put("oilPtuMapping", oilPtuMappingValue(oilPtuMapping))
        put("oilPtuMappingNote", com.openrs.dash.data.OilPtuMapping.describe(oilPtuMapping))
        put("unit", "°C")
        put("flagged", review.flagged)
        when (review.basis) {
            DriveThermalReview.Basis.PROFILE -> {
                put("flagRule", "reading >= flagThresholdC = $THERMAL_FLAG_FRACTION x critC of the profile in effect when it was recorded")
                put("segments", JSONArray().apply {
                    for (seg in review.segments) put(JSONObject().apply {
                        put("profile", seg.profile)
                        put("startOffsetMs", (seg.startMs - driveStartMs).coerceAtLeast(0L))
                        put("limits", JSONObject().apply {
                            for ((s, l) in seg.limits.toSortedMap()) put(s.exportKey, JSONObject().apply {
                                put("warnC", l.warnC)
                                put("critC", l.critC)
                                put("flagThresholdC", thermalFlagThresholdC(l.critC))
                            })
                        })
                        put("peaksC", JSONObject().apply { for ((s, t) in seg.peaks.toSortedMap()) put(s.exportKey, t) })
                    })
                })
                put("sensors", JSONObject().apply {
                    for (r in review.sensors) put(r.sensor.exportKey, JSONObject().apply {
                        put("peakC", r.peakC)
                        put("peakProfile", r.peakProfile)
                        put("peakLevel", r.peakLevel?.name)
                        put("flagged", r.flagged)
                        if (r.flagged) put("flag", JSONObject().apply {
                            put("readingC", r.flagReadingC)
                            put("profile", r.flagProfile)
                            put("critC", r.flagCritC)
                            put("flagThresholdC", r.flagThresholdC)
                        })
                    })
                })
            }
            DriveThermalReview.Basis.LEGACY -> {
                put("note", "Recorded before thermal limits were saved with drives: drive-end readings against the old " +
                    "fixed limits. No profile applies and they are not peaks (see thermalProgression for peaks).")
                put("flagRule", "driveEndC >= flagThresholdC = $THERMAL_FLAG_FRACTION x fixedLimitC")
                put("sensors", JSONObject().apply {
                    for (r in review.sensors) put(r.sensor.exportKey, JSONObject().apply {
                        put("driveEndC", r.peakC)
                        r.legacyLimitC?.let {
                            put("fixedLimitC", it)
                            put("flagThresholdC", thermalFlagThresholdC(it))
                        }
                        put("flagged", r.flagged)
                    })
                })
            }
            DriveThermalReview.Basis.NONE -> if (review.unreadable) {
                put("reason", "unreadable")
                put("note", "A thermal record is saved with this drive but could not be read (damaged, or a format " +
                    "this version doesn't know): the limits it was judged against are unknown.")
            } else {
                put("reason", "absent")
                put("note", "No thermal record saved with this drive: the limits it was judged against are unknown.")
            }
        }
    }

    private val DriveThermalSensor.exportKey: String get() = key.lowercase()

    /**
     * Build a RaceChrono-compatible CSV.
     * Columns follow RaceChrono CSV v3: timestamp in seconds, speed in m/s,
     * G-forces in g, temps in °C. Custom OBD channels use the rc_ prefix.
     */
    fun buildRaceChronoCsv(points: List<DrivePointEntity>): String = buildString {
        // No pressure column (#207): the format's only one is "Boost Pressure", which can't name TIP or a missing
        // source — the drive CSV carries every reading with its source (see the drive summary note)
        appendLine(
            "Timestamp (s),Latitude (deg),Longitude (deg),Speed (m/s),Speed (kph)," +
            "Lateral Acceleration (G),Longitudinal Acceleration (G)," +
            "RPM (rpm),Throttle Position (%),Gear," +
            "Coolant Temp (C),Oil Temp (C),Brake Pressure"
        )
        if (points.isEmpty()) return@buildString
        val t0 = points.first().timestamp
        points.forEach { pt ->
            val timeSec = (pt.timestamp - t0) / 1000.0
            val speedKph = pt.speedReadingKph()                  // empty when no current speed (#515)
            appendLine(
                "${"%.3f".format(Locale.ROOT, timeSec)}," +
                "${"%.6f".format(Locale.ROOT, pt.lat)}," +
                "${"%.6f".format(Locale.ROOT, pt.lng)}," +
                "${field(speedKph?.let { it / 3.6 }, "%.2f")}," +
                "${field(speedKph, "%.2f")}," +
                "${field(pt.lateralGReading(), "%.4f")}," +      // empty when no current reading (#722)
                "${field(pt.longitudinalGReading(), "%.4f")}," +
                "${pt.rpmReading() ?: ""}," +
                "${field(pt.throttleReading(), "%.1f")}," +
                "${csvEscape(pt.gearReading() ?: "")}," +
                "${field(receivedTempC(pt.coolantTempC), "%.1f")}," +    // empty until received (#523)
                "${field(receivedTempC(pt.oilTempC), "%.1f")}," +
                "${field(pt.brakeReading(), "%.1f")}"
            )
        }
    }

    /**
     * Build a TrackAddict-compatible CSV.
     * Uses TrackAddict's "Time,Latitude,Longitude,Speed (MPH),..." header format.
     * Speed in MPH, G-forces in g, temps in °F (TrackAddict convention).
     */
    fun buildTrackAddictCsv(points: List<DrivePointEntity>): String = buildString {
        // No pressure column (#207) — as RaceChrono
        appendLine(
            "Time,Latitude,Longitude,Speed (MPH),Lateral Gs,Lineal Gs," +
            "RPM,Throttle (%),Gear," +
            "Coolant Temp (F),Oil Temp (F),Brake"
        )
        if (points.isEmpty()) return@buildString
        val t0 = points.first().timestamp
        points.forEach { pt ->
            val timeSec = (pt.timestamp - t0) / 1000.0
            val speedMph = pt.speedReadingKph()?.let { it * 0.621371 }   // empty when no current speed (#515)
            // Empty until received (#523) — the −99 written here before was a °C sentinel in a °F column
            val coolantF = receivedTempC(pt.coolantTempC)?.let { it * 9.0 / 5.0 + 32.0 }
            val oilF = receivedTempC(pt.oilTempC)?.let { it * 9.0 / 5.0 + 32.0 }
            appendLine(
                "${"%.3f".format(Locale.ROOT, timeSec)}," +
                "${"%.6f".format(Locale.ROOT, pt.lat)}," +
                "${"%.6f".format(Locale.ROOT, pt.lng)}," +
                "${field(speedMph, "%.1f")}," +
                "${field(pt.lateralGReading(), "%.4f")}," +      // empty when no current reading (#722)
                "${field(pt.longitudinalGReading(), "%.4f")}," +
                "${pt.rpmReading() ?: ""}," +
                "${field(pt.throttleReading(), "%.1f")}," +
                "${csvEscape(pt.gearReading() ?: "")}," +
                "${field(coolantF, "%.1f")}," +
                "${field(oilF, "%.1f")}," +
                "${field(pt.brakeReading(), "%.1f")}"
            )
        }
    }

    internal fun csvEscape(value: String): String =
        if (value.contains(',') || value.contains('"') || value.contains('\n'))
            "\"${value.replace("\"", "\"\"")}\"" else value
}

/** A point's boost as a reading (#207): null when it was recorded with no fresh source; older points are as recorded. */
internal fun DrivePointEntity.boostReadingPsi(): Double? = if (boostSource == "NONE") null else boostPsi
