package com.openrs.dash.ui.trip

import com.openrs.dash.ui.units.distance
import com.openrs.dash.ui.units.economy
import com.openrs.dash.ui.units.economyUnitText
import com.openrs.dash.ui.units.economyIn
import com.openrs.dash.ui.units.boostPsi
import com.openrs.dash.ui.units.boostPsiIn
import com.openrs.dash.ui.units.boostUnitText
import com.openrs.dash.ui.units.boostDecimals
import com.openrs.dash.ui.units.fuelVolume
import com.openrs.dash.ui.units.fuelUnitText
import com.openrs.dash.ui.units.speed
import com.openrs.dash.ui.units.tempIn
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openrs.dash.OpenRSDashApp
import com.openrs.dash.data.dutyLabel
import com.openrs.dash.data.DriveEntity
import com.openrs.dash.data.BoostSweepStats
import com.openrs.dash.data.DrivePointEntity
import com.openrs.dash.data.DriveThermalReview
import com.openrs.dash.data.DriveThermalSensor
import com.openrs.dash.ui.*
import com.openrs.dash.ui.anim.Sparkline
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

// ═══════════════════════════════════════════════════════════════════════════
// DRIVE SUMMARY SHEET — post-drive stats bottom sheet (#177)
// ═══════════════════════════════════════════════════════════════════════════

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DriveSummarySheet(
    drive: DriveEntity,
    points: List<DrivePointEntity> = emptyList(),
    prefs: UserPrefs,
    onShare: () -> Unit,
    onDismiss: () -> Unit,
    /** Debug preview: sample history for the TRENDS section instead of Room. */
    trendDrives: List<DriveEntity>? = null,
    /** Debug preview: label the sheet as sample data (the page's notice is hidden behind it). */
    previewNotice: Boolean = false
) {
    val accent = LocalThemeAccent.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = Surf,
        shape = RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp),
        dragHandle = {
            Box(
                Modifier.padding(vertical = 10.dp)
                    .height(4.dp)
                    .fillMaxWidth(0.12f)
                    .clip(RoundedCornerShape(2.dp))
                    .background(Brd)
            )
        }
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = 32.dp)
        ) {
            if (previewNotice) PreviewSheetNotice()
            // ── Title + Duration badge ──
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    InstrumentLabel("DRIVE SUMMARY", color = Mid)
                    val whenStr = remember(drive.startTime) {
                        java.text.SimpleDateFormat("EEE d MMM · h:mm a", java.util.Locale.getDefault())
                            .format(java.util.Date(drive.startTime))
                    }
                    UIText(drive.name ?: whenStr, 16.sp, Frost, FontWeight.SemiBold)
                    if (drive.name != null) InstrumentMeta(whenStr)
                }
                val durationMs = if (drive.endTime > 0) drive.endTime - drive.startTime else 0L
                Box(
                    Modifier.clip(RoundedCornerShape(6.dp))
                        .background(accent.copy(alpha = pillBgAlpha(0.14f)))
                        .padding(horizontal = 8.dp, vertical = 4.dp)
                ) {
                    MonoLabel(formatDurationCompact(durationMs), 12.sp, actionInk(accent), FontWeight.Bold)
                }
            }

            Spacer(Modifier.height(4.dp))
            SheetDivider()
            Spacer(Modifier.height(8.dp))

            // ── Totals + peaks: one readings panel (was eight DataCell cards) ──
            run {
                val durationMs = if (drive.endTime > 0) drive.endTime - drive.startTime else 0L
                val dist = prefs.distance(drive.distanceKm).text
                // The measured fuel span may begin after a clamp, pause or signal gap.
                val econ = drive.recordedEconomy()?.let { prefs.economy(it)?.value } ?: "—"
                // #207: the peak's own source; no reading → "—"; drives from before sources were stored → as recorded
                val peak = com.openrs.dash.data.StoredBoost.drivePeak(drive)
                val boostText = peak.psiOrNull?.let { psi -> prefs.boostPsi(psi).text } ?: "— ${prefs.boostUnitText}"
                ReadoutGrid(
                    rows = listOf(
                        listOf(Readout("DURATION", formatDurationCompact(durationMs)), Readout("DISTANCE", dist),
                            // The unit on its own line under the value, as DRIVE's ECONOMY (#787)
                            Readout("FUEL", if (drive.fuelUsedL > 0) prefs.fuelVolume(drive.fuelUsedL).value else "—",
                                unit = prefs.fuelUnitText),
                            Readout("ECONOMY", econ, unit = prefs.economyUnitText)),
                        listOf(Readout("TOP SPEED", prefs.speed(drive.maxSpeedKph).text),
                            Readout("PEAK RPM", "${drive.peakRpm}"),
                            Readout("PEAK ${peak.label}", boostText,
                                sub = if (peak is com.openrs.dash.data.StoredBoost.Legacy) "source not recorded" else null),
                            Readout("PEAK G", "%.2f g".format(drive.peakLateralG))),
                    ),
                    dense = true
                )
            }

            // ── Thermal progression — levels and TEMP FLAG lines come from the limits saved with the drive
            //    (DriveThermalReview, shared with the history card's TEMP badge), never the current profile ──
            val review = remember(drive.thermalPeaksJson) { DriveThermalReview.from(drive.thermalPeaksJson) }
            val profileBasis = review.basis == DriveThermalReview.Basis.PROFILE
            // The peak's level under its own segment's limits; the flag lines explain any later, stricter event
            fun levelOf(s: DriveThermalSensor): Level? = when (review.sensor(s)?.peakLevel) {
                DriveThermalReview.PeakLevel.CRIT -> Level.CRIT
                DriveThermalReview.PeakLevel.WARN -> Level.WARN
                DriveThermalReview.PeakLevel.NORMAL -> Level.NORMAL
                null -> null
            }
            // START → PEAK → END through the same rule as the export's curves (DriveThermalReview.progression): the peak
            // the levels and flag use, endpoints = first / last valid recorded readings, "—" when missing or above the peak
            val awdEnds = remember(points) {
                fun ends(f: (DrivePointEntity) -> Double) =
                    (points.firstOrNull { f(it) > -90 }?.let(f) ?: -99.0) to (points.lastOrNull { f(it) > -90 }?.let(f) ?: -99.0)
                mapOf(DriveThermalSensor.PTU to ends { it.ptuTempC }, DriveThermalSensor.RDU to ends { it.rduTempC })
            }
            val rows = buildList {
                add(DriveThermalSensor.OIL to review.progression(DriveThermalSensor.OIL,
                    drive.startOilTempC, drive.peakOilTempC, drive.endOilTempC))
                add(DriveThermalSensor.COOLANT to review.progression(DriveThermalSensor.COOLANT,
                    drive.startCoolantTempC, drive.peakCoolantTempC, drive.endCoolantTempC))
                // PTU / RDU peaks exist only in current records (a legacy drive-end value is not a peak)
                if (profileBasis) for (s in listOf(DriveThermalSensor.PTU, DriveThermalSensor.RDU)) {
                    val (start, end) = awdEnds.getValue(s)
                    add(s to review.progression(s, start, -99.0, end))
                }
            }.filter { it.second.peakC != null }      // a row per sensor with a valid peak, whatever its endpoints
            if (rows.isNotEmpty() || review.flagged) {
                Spacer(Modifier.height(6.dp))
                SheetDivider()
                Spacer(Modifier.height(6.dp))

                InstrumentLabel("THERMAL PROGRESSION", Modifier.padding(bottom = 6.dp), color = Mid)

                for ((s, p) in rows) {
                    ThermalRow(s.key.uppercase(), p.startC ?: -99.0, p.peakC!!, p.endC ?: -99.0, prefs, levelOf(s))
                }
                MonoText("START / END = first / last valid recorded readings — after a pause or link loss they can " +
                    "differ from the moment recording started or stopped", 10.sp, Dim)
                Spacer(Modifier.height(2.dp))
                ThermalLimitsNote(review, prefs)
                // #229: a drive saved without this build's 0x0F8 mapping — values and flags as recorded, said so
                if (!com.openrs.dash.data.OilPtuMapping.isCurrent(drive.oilPtuMapping)) {
                    Spacer(Modifier.height(2.dp))
                    MonoText(com.openrs.dash.data.OilPtuMapping.UNKNOWN_NOTE, 10.sp, Dim)
                }
            }

            // ── Drive mode breakdown ──
            val modeBreakdown = parseModeBreakdown(drive.driveModeBreakdown)
            if (modeBreakdown.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                SheetDivider()
                Spacer(Modifier.height(6.dp))

                InstrumentLabel("DRIVE MODE BREAKDOWN", Modifier.padding(bottom = 6.dp), color = Mid)

                // Segmented bar
                Row(
                    Modifier.fillMaxWidth().height(16.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .border(Tokens.CardBorder, Brd, RoundedCornerShape(4.dp))
                ) {
                    modeBreakdown.forEach { (mode, fraction) ->
                        Box(
                            Modifier.weight(fraction.coerceAtLeast(0.01f))
                                .height(16.dp)
                                .background(modeColor(mode))
                        )
                    }
                }

                // Legend
                Spacer(Modifier.height(4.dp))
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    modeBreakdown.forEach { (mode, fraction) ->
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            // The swatch was fillMaxWidth(0f) — zero wide, so the legend had no colours.
                            Box(
                                Modifier.size(10.dp)
                                    .clip(RoundedCornerShape(2.dp))
                                    .background(modeColor(mode))
                            )
                            MonoLabel(
                                "${mode.uppercase()} ${(fraction * 100).toInt()}%",
                                10.sp, Mid
                            )
                        }
                    }
                }
            }

            // ── Trends across recent drives ──
            DriveTrendsSection(trendDrives, prefs)

            // ── Boost sweep summary (rc.4) ──
            val boostStats = remember(points) { BoostSweepStats.from(points) }
            if (boostStats != null) {
                Spacer(Modifier.height(6.dp))
                SheetDivider()
                Spacer(Modifier.height(6.dp))

                InstrumentLabel("BOOST SWEEP", Modifier.padding(bottom = 6.dp), color = Mid)
                // Pressures in the user's unit (stats are psi) — they were always printed as PSI
                fun gaugeIn(psi: Double): String = prefs.boostPsi(psi).value
                val pUnit = prefs.boostUnitText
                run {
                    val avgSign = if (boostStats.avgDeltaPsi >= 0) "+" else ""
                    ReadoutGrid(
                        rows = listOf(listOf(
                            Readout("AVG Δ", "$avgSign${gaugeIn(boostStats.avgDeltaPsi)} $pUnit"),
                            Readout("WORST Δ", "${gaugeIn(boostStats.worstDeltaPsi)} $pUnit"),
                            Readout("@ RPM", boostStats.worstRpm?.toString() ?: "—"),   // none when that point had no current RPM (#722)
                            // WGDC ≥ 95 % = saturation (existing rule) — the only amber here
                            Readout("WGDC MAX", boostStats.maxWgdc?.let { dutyLabel(it) } ?: "—",
                                color = if (boostStats.wgdcSaturated == true) Warn else androidx.compose.ui.graphics.Color.Unspecified),
                        )),
                        level = if (boostStats.wgdcSaturated == true) Level.WARN else Level.NORMAL,
                        dense = true
                    )
                }
                if (boostStats.wgdcSaturated == true) {
                    Spacer(Modifier.height(2.dp))
                    MonoText("High wastegate command (WGDC ≥ 95%)",
                        10.sp, Warn)
                }
                boostStats.avgWgdcAtPeak?.let { w ->
                    Spacer(Modifier.height(4.dp))
                    // Two columns — at 360 dp "WGDC @ PEAK" ran into "LOADED" in a four-column row
                    ReadoutGrid(rows = listOf(listOf(
                        Readout("WGDC @ PEAK", dutyLabel(w)), Readout("LOADED SAMPLES", "${boostStats.sampleCount}"),
                    )), dense = true)
                }
                // Boost by gear (#175) — peak TIP as gauge pressure against the recorded baro (#207), or standard
                // atmosphere for drives that stored none (said in the label); Δ = actual − target
                if (boostStats.byGear.isNotEmpty()) {
                    Spacer(Modifier.height(4.dp))
                    val ref = if (boostStats.byGear.all { it.baroMeasured }) "" else " · * STD ATM"
                    InstrumentLabel("BY GEAR · TIP PEAK / AVG Δ (${pUnit})$ref", Modifier.padding(bottom = 4.dp), color = Mid)
                    // Three per row so "12.3 / +0.4" fits at phone width
                    ReadoutGrid(rows = boostStats.byGear.chunked(3).map { row ->
                        row.map { g ->
                            val d = gaugeIn(g.avgDeltaPsi).let { if (g.avgDeltaPsi >= 0) "+$it" else it }
                            Readout("G${g.gear}${if (g.baroMeasured) "" else "*"}", "${gaugeIn(g.peakBoostPsi)} / $d")
                        } +
                            List(3 - row.size) { null }
                    }, dense = true)
                }
            }

            // ── Time-series chart ──
            if (points.size >= 2) {
                Spacer(Modifier.height(6.dp))
                SheetDivider()
                Spacer(Modifier.height(6.dp))

                InstrumentLabel("TELEMETRY", Modifier.padding(bottom = 6.dp), color = Mid)
                DriveTimeSeries(points = points, oilPtuMapping = drive.oilPtuMapping)
            }

            Spacer(Modifier.height(12.dp))
            SheetDivider()
            Spacer(Modifier.height(12.dp))

            // ── Action buttons ──
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(
                    Modifier.weight(1f)
                        .clip(RoundedCornerShape(8.dp))
                        .background(accent)
                        .clickable { onShare() }
                        .heightIn(min = 48.dp),
                    contentAlignment = Alignment.Center
                ) {
                    MonoText("SHARE", 13.sp, Bg, FontWeight.Bold)
                }
                Box(
                    Modifier.weight(1f)
                        .clip(RoundedCornerShape(8.dp))
                        .background(Surf2)
                        .border(Tokens.CardBorder, Brd, RoundedCornerShape(8.dp))
                        .clickable { onDismiss() }
                        .heightIn(min = 48.dp),
                    contentAlignment = Alignment.Center
                ) {
                    MonoText("DISMISS", 13.sp, Mid, FontWeight.Bold)
                }
            }
        }
    }
}

/** Debug TRIP preview: a sheet covers the page's notice, so sample sheets carry their own. */
@Composable
internal fun PreviewSheetNotice() {
    Box(
        Modifier.fillMaxWidth().padding(bottom = 10.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(Warn.copy(alpha = pillBgAlpha(0.12f)))
            .padding(horizontal = 10.dp, vertical = 6.dp)
    ) { InstrumentLabel("PREVIEW · SAMPLE DATA — NOT SAVED", color = demoInk()) }
}

/** Hairline between summary sections (was NeonDivider — no decorative glow). */
@Composable
private fun SheetDivider() =
    Box(Modifier.fillMaxWidth().height(1.dp).background(Brd.copy(alpha = borderAlpha(0.4f))))

/**
 * Start → peak → end for one sensor. The peak takes the THERMAL preset's warn / crit colour only when it
 * crossed one (it used to be amber whatever the value).
 */
@Composable
private fun ThermalRow(
    label: String,
    startC: Double,
    peakC: Double,
    endC: Double,
    prefs: UserPrefs,
    /** From the drive's saved limits; null = limits unknown (legacy / not recorded) → no colour. */
    level: Level?,
) {
    val peakLevel = if (peakC > -90) level ?: Level.NONE else Level.NONE
    Row(
        Modifier.fillMaxWidth()
            .instrumentSurface(if (peakLevel.isAlert) peakLevel else Level.NORMAL)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        InstrumentLabel(label, color = Mid)
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            TempStage("START", startC, prefs, Frost)
            MonoLabel("\u2192", 12.sp, Dim)
            TempStage("PEAK", peakC, prefs, if (peakLevel.isAlert) levelColor(peakLevel) else Frost)
            MonoLabel("\u2192", 12.sp, Dim)
            TempStage("END", endC, prefs, Frost)
        }
    }
    Spacer(Modifier.height(6.dp))
}

@Composable
private fun TempStage(label: String, tempC: Double, prefs: UserPrefs, color: androidx.compose.ui.graphics.Color) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        InstrumentLabel(label)
        val text = if (tempC > -90) "${prefs.displayTemp(tempC)}${prefs.tempLabel}" else "—"
        DataNum(text, 15.sp, if (tempC > -90) color else Dim)
    }
}

/**
 * Which limits the rows were judged against, and the reading behind each TEMP flag (the history card's badge):
 * "OIL 221°F · flag threshold 220.1°F · RACE". The threshold is 95 % of the saved critical in °C, then converted —
 * the same value the check uses ([DriveThermalReview.SensorReview.flagThresholdC]). The flagging reading can be
 * lower than the drive's peak when a stricter profile applied later.
 */
@Composable
private fun ThermalLimitsNote(review: DriveThermalReview, prefs: UserPrefs) {
    val names = review.profiles.mapIndexed { i, id ->
        val n = thermalProfileName(id)
        if (i > 0 && review.profiles[i - 1] == id) "$n (edited)" else n
    }
    val context = when (review.basis) {
        DriveThermalReview.Basis.PROFILE ->
            if (review.profileChanged) "Limits: ${names.joinToString(" → ")} — each part judged by the profile in effect then"
            else "Limits: ${names.first()} profile, saved with the drive"
        DriveThermalReview.Basis.LEGACY -> "Recorded before limits were saved with drives — no limit colours"
        DriveThermalReview.Basis.NONE -> "No thermal limits recorded with this drive — no limit colours"
    }
    MonoText(context, 10.sp, Dim)
    for (r in review.sensors.filter { it.flagged }) {
        val reading = r.flagReadingC ?: continue
        val threshold = r.flagThresholdC ?: continue
        val label = r.sensor.key.uppercase()
        val line = when (review.basis) {
            DriveThermalReview.Basis.LEGACY ->
                "TEMP FLAG  $label ${prefs.tVs(reading, threshold)} at drive end · flag threshold ${prefs.lim(threshold)} · old fixed limit"
            else ->
                "TEMP FLAG  $label ${prefs.tVs(reading, threshold)} · flag threshold ${prefs.lim(threshold)} · ${thermalProfileName(r.flagProfile ?: "")}"
        }
        Spacer(Modifier.height(2.dp))
        MonoText(line, 10.sp, WarnInk)
    }
}

private fun thermalProfileName(id: String) = when (id) {
    "track" -> "TRACK"; "race" -> "RACE"; "custom" -> "CUSTOM"; else -> "STREET"
}

private fun parseModeBreakdown(json: String): List<Pair<String, Float>> {
    if (json.isBlank() || json == "{}") return emptyList()
    return try {
        val obj = JSONObject(json)
        obj.keys().asSequence().map { key ->
            key to obj.getDouble(key).toFloat()
        }.sortedByDescending { it.second }.toList()
    } catch (_: Exception) { emptyList() }
}

/**
 * Drive-mode shares on one neutral scale, never the paint (UI review item 10). Green / amber / orange read as OK /
 * caution / limit everywhere else in the app, and the header shows the mode in ink.
 */
private fun modeColor(mode: String) = when (mode.uppercase()) {
    "NORMAL"  -> Dim
    "SPORT"   -> DataMarkMid
    "TRACK"   -> DataMark.copy(alpha = 0.7f)
    "DRIFT"   -> DataMark
    else      -> Mid
}

// ═══════════════════════════════════════════════════════════════════════════
// DRIVE TRENDS — sparklines across recent drives
// ═══════════════════════════════════════════════════════════════════════════

internal fun DriveEntity.oilTrendValue(prefs: UserPrefs): Float? =
    peakOilTempC.takeIf { it > -90 }?.let { prefs.tempIn(it).toFloat() }

internal fun DriveEntity.recordedEconomy(): Double? = when {
    fuelUsedL <= 0 -> null
    fuelSpanKm != null -> avgFuelL100km.takeIf { it > 0 }
    distanceKm > 0.1 -> fuelUsedL / distanceKm * 100.0
    else -> null
}

internal fun DriveEntity.fuelTrendValue(prefs: UserPrefs): Float? =
    recordedEconomy()?.let { prefs.economyIn(it).toFloat() }

@Composable
private fun DriveTrendsSection(sample: List<DriveEntity>? = null, prefs: UserPrefs) {
    val recentDrives by produceState<List<DriveEntity>>(emptyList(), sample) {
        value = sample?.filter { it.endTime > 0 }?.reversed() ?: withContext(Dispatchers.IO) {
            OpenRSDashApp.instance.driveDb.driveDao().getRecentDrives(20)
                .filter { it.endTime > 0 }
                .reversed() // oldest first for sparkline
        }
    }
    if (recentDrives.size < 3) return

    Spacer(Modifier.height(6.dp))
    SheetDivider()
    Spacer(Modifier.height(6.dp))

    InstrumentLabel("TRENDS (LAST ${recentDrives.size} DRIVES)", Modifier.padding(bottom = 6.dp), color = Mid)

    val accent = LocalThemeAccent.current

    // Trend data in the user's units (stored: °C, gauge psi, L/100 km) — the values were shown raw and
    // unlabelled next to a °F / MPG summary. Sparklines plot the converted values.
    // #229: one mapping per line — the newest drive's (corrected, or recorded before the correction)
    val oilDrives = com.openrs.dash.data.OilPtuMapping.sameKindAsNewest(recentDrives)
    val oilMapped = com.openrs.dash.data.OilPtuMapping.isCurrent(oilDrives.lastOrNull()?.oilPtuMapping)
    val oilPeaks = oilDrives.map { it.oilTrendValue(prefs) }
    val boostUnit = prefs.boostUnitText
    fun boostIn(psi: Double): Double = prefs.boostPsiIn(psi)
    // #207: one series per kind of reading (StoredBoost.peakTrend) — never TIP and CAN peaks on one line, never 0 for
    // a drive without a reading
    val trend = com.openrs.dash.data.StoredBoost.peakTrend(recentDrives)
    val thisPeak = trend?.first
    val boostPeaks = trend?.second.orEmpty().map { boostIn(it).toFloat() }
    val fuelEcon = recentDrives.map { it.fuelTrendValue(prefs) }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (oilPeaks.size >= 2 && oilPeaks.any { it != null }) {
            TrendRow(if (oilMapped) "PEAK OIL" else "PEAK OIL (MAP N/R)", oilPeaks, DataMarkMid,
                oilPeaks.last()?.let { "%.0f".format(it) + prefs.tempLabel } ?: "—")
        }
        if (boostPeaks.size >= 2 && thisPeak != null) {
            val fmt = "%.${prefs.boostDecimals}f"
            val label = if (thisPeak is com.openrs.dash.data.StoredBoost.Legacy) "PEAK BOOST (SRC N/R)" else "PEAK ${thisPeak.label}"
            TrendRow(label, boostPeaks, DataMarkMid, "${fmt.format(boostPeaks.last())} $boostUnit")
        }
        if (fuelEcon.any { it != null }) {
            TrendRow("ECONOMY", fuelEcon, DataMarkMid,
                fuelEcon.last()?.let { "%.1f ${prefs.economyUnitText}".format(it) } ?: "— ${prefs.economyUnitText}")
        }
    }
}

@Composable
private fun TrendRow(
    label: String,
    data: List<Float?>,
    color: androidx.compose.ui.graphics.Color,
    latest: String,
) {
    Row(
        Modifier.fillMaxWidth()
            .instrumentSurface()
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        InstrumentLabel(label, Modifier.weight(0.35f))
        Sparkline(
            data = data,
            lineColor = color,
            modifier = Modifier.weight(0.4f).height(24.dp),
            strokeWidth = 1.dp,
            fillAlpha = 0.15f
        )
        // Latest value, with its unit
        DataNum(latest, 14.sp, Frost, modifier = Modifier.weight(0.25f))
    }
}

private fun formatDurationCompact(ms: Long): String {
    if (ms <= 0) return "0:00"
    val secs = ms / 1000
    val h = secs / 3600
    val m = (secs % 3600) / 60
    val s = secs % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}
