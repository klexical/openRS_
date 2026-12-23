package com.openrs.dash.diagnostics

import com.openrs.dash.ui.TempAvail
import com.openrs.dash.ui.tempAvail
import com.openrs.dash.ui.units.region
import com.openrs.dash.BuildConfig
import com.openrs.dash.can.CanDecoder
import com.openrs.dash.can.NrcTracker
import com.openrs.dash.data.VehicleState
import com.openrs.dash.data.BoostRule
import com.openrs.dash.data.dutyValue
import com.openrs.dash.data.MapF40b
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Builds the human-readable summary text and machine-readable JSON detail
 * for diagnostic export bundles.
 *
 * Extracted from DiagnosticExporter to separate report generation from
 * ZIP packaging and sharing. JSON output uses [JSONObject] for correct
 * escaping and structural safety (replaces hand-rolled string concatenation).
 */
internal object DiagnosticReportBuilder {

    /** Epoch [eventMs] as an offset into the session (NrcTracker stamps epoch ms); never negative. */
    internal fun sessionOffsetMs(eventMs: Long, sessionStartMs: Long): Long =
        if (sessionStartMs <= 0L) 0L else (eventMs - sessionStartMs).coerceAtLeast(0L)

    /** One summary line for the session's DTC scan (#215). */
    internal fun dtcScanLine(scan: com.openrs.dash.data.DtcScanRecord?): String {
        if (scan == null) return "No scan this session"
        val coverage = "${scan.modulesAnswered}/${scan.modules.size} modules scanned"
        val outcome = when (scan.status) {
            com.openrs.dash.data.DtcScanStatus.COMPLETE  -> if (scan.codes.isEmpty()) "COMPLETE — no codes" else "COMPLETE — ${scan.codes.size} code(s)"
            com.openrs.dash.data.DtcScanStatus.PARTIAL   -> "PARTIAL — ${scan.codes.size} code(s) from the modules scanned; not a clean scan"
            com.openrs.dash.data.DtcScanStatus.FAILED    -> "FAILED${scan.message?.let { " ($it)" } ?: ""}"
            com.openrs.dash.data.DtcScanStatus.CANCELLED -> "CANCELLED before it finished"
            com.openrs.dash.data.DtcScanStatus.INTERRUPTED -> "INTERRUPTED before it finished${scan.message?.let { " ($it)" } ?: ""}; not a clean scan"
            com.openrs.dash.data.DtcScanStatus.RUNNING   -> "RUNNING — not finished when exported"
        }
        return "$outcome · $coverage · ${scan.source}"
    }

    /** `dtcScan` block of the detail JSON — `{"status":"NONE"}` when no scan ran (#215). */
    internal fun dtcScanJson(scan: com.openrs.dash.data.DtcScanRecord?): JSONObject = JSONObject().apply {
        if (scan == null) { put("status", "NONE"); return@apply }
        put("status", scan.status.name)
        put("source", scan.source)
        put("finishedAtMs", scan.finishedAtMs)
        put("codeCount", scan.codes.size)
        put("modulesAnswered", scan.modulesAnswered)
        put("modulesTotal", scan.modules.size)
        put("modules", JSONObject().apply { scan.modules.forEach { (m, st) -> put(m, st?.name ?: "NO_ANSWER") } })
        // Why a module has no valid reply, where the app knows it (a write that failed — #215)
        if (scan.notes.isNotEmpty()) put("moduleNotes", JSONObject().apply { scan.notes.forEach { (m, n) -> put(m, n) } })
        scan.message?.let { put("message", it) }
    }

    /** How this session's adapter status was obtained — or why there is none (#233). */
    internal fun adapterStatusLine(record: AdapterStatusRecord, sessionStartMs: Long): String = when (record) {
        is AdapterStatusRecord.Fetched -> {
            val s = sessionOffsetMs(record.atMs, sessionStartMs) / 1000
            "from /check_status over Wi-Fi at +%02d:%02d this session".format(s / 60, s % 60)
        }
        is AdapterStatusRecord.NotRequested -> "not available — ${record.reason}"
        AdapterStatusRecord.Requested -> "not available — /check_status requested, no answer when exported"
        AdapterStatusRecord.Failed -> "not available — /check_status request failed this session"
    }

    /** `adapterStatusSource` block of the detail JSON: state + detail, always present (#233). */
    internal fun adapterStatusSourceJson(record: AdapterStatusRecord, sessionStartMs: Long): JSONObject = JSONObject().apply {
        when (record) {
            is AdapterStatusRecord.Fetched -> {
                put("state", "FETCHED"); put("via", "check_status_wifi")
                put("sessionOffsetMs", sessionOffsetMs(record.atMs, sessionStartMs))
            }
            is AdapterStatusRecord.NotRequested -> { put("state", "NOT_REQUESTED"); put("detail", record.reason) }
            AdapterStatusRecord.Requested -> put("state", "NO_ANSWER")
            AdapterStatusRecord.Failed -> put("state", "FAILED")
        }
    }

    const val SETTINGS_SOURCE_SESSION = "session"
    const val SETTINGS_SOURCE_CURRENT = "current"
    const val SETTINGS_CURRENT_TEXT = "current settings (no adapter session)"

    /**
     * The settings an export writes (#506), and whether they are the session's: the ones taken when the adapter session
     * started, or, with no session's (no connection yet, demo mode included, which never starts one), the current ones.
     */
    internal fun exportSettings(): Pair<com.openrs.dash.ui.UserPrefs, Boolean> =
        DiagnosticLogger.sessionPrefs?.let { it to true } ?: (com.openrs.dash.ui.UserPrefsStore.prefs.value to false)

    /**
     * Text + JSON of one export from ONE adapter-status snapshot (#233): a reply landing while the export is written
     * can't make the two files (or two lines of one file) disagree. The exporter uses this at every call site.
     */
    fun buildSummaryAndDetail(
        ts: String,
        snap: AdapterStatusSnapshot = DiagnosticLogger.snapshotAdapterStatus(),
        // Likewise one DTC scan record (immutable) for both files and the export's dtc_scan_* files (#238 review)
        dtcScan: com.openrs.dash.data.DtcScanRecord? = DiagnosticLogger.lastDtcScan,
        // And one reading of the counters, or a live export's two files disagree (L12)
        counters: DiagnosticLogger.ExportCounters = DiagnosticLogger.exportCounters,
    ): Pair<String, String> =
        buildSummaryText(ts, snap, dtcScan, counters) to buildDetailJson(ts, snap, dtcScan, counters)

    /**
     * The current attempt's MTU in four separate parts (#253): what was asked, what the request call returned, what the
     * callback said, and the size the writes use. "fallback" marks a size nobody negotiated.
     */
    internal fun bleMtuText(m: DiagnosticLogger.BleMtuAttempt): String {
        val c = m.context
        val asked = when {
            c.requestedMtu == null -> "not requested (setup ended before the MTU step)"
            c.requestStarted == false -> "requested ${c.requestedMtu}, refused by the phone"
            else -> "requested ${c.requestedMtu}"
        }
        val answer = when {
            c.callbackStatus == null && c.requestedMtu == null -> null
            c.callbackStatus == null && c.requestStarted == false -> "no callback"
            c.callbackStatus == null -> if (c.waitTimedOut) "no callback within 5 s" else "waiting for the callback"
            c.callbackStatus == 0 -> "callback GATT 0, MTU ${c.callbackMtu}" + if (c.waitTimedOut) " (after the 5 s wait)" else ""
            else -> "callback GATT ${c.callbackStatus}, MTU ${c.callbackMtu} (not applied)"
        }
        val used = "in use ${c.usedMtu}${if (c.usedIsFallback) " (fallback)" else ""}, writes up to ${c.usedMtu - 3} bytes"
        return listOfNotNull("attempt ${m.attempt}", asked, answer, used).joinToString(" · ")
    }

    internal fun bleMtuJson(m: DiagnosticLogger.BleMtuAttempt): JSONObject = JSONObject().apply {
        val c = m.context
        put("attempt", m.attempt)
        put("requestedMtu", c.requestedMtu ?: JSONObject.NULL)
        put("requestStarted", c.requestStarted ?: JSONObject.NULL)
        put("callbackStatus", c.callbackStatus ?: JSONObject.NULL)
        put("callbackMtu", c.callbackMtu ?: JSONObject.NULL)
        put("waitTimedOut", c.waitTimedOut)
        put("usedMtu", c.usedMtu)
        put("usedPayloadBytes", c.usedMtu - 3)
        put("usedIsFallback", c.usedIsFallback)
        put("outcome", c.outcome)
    }

    /**
     * The FPS TIMELINE section's heap line (#510): the last sample's Java heap used of its limit, the most used in any
     * sample, and the last native heap, in MiB (1024 × 1024 bytes); null when no sample carries a heap reading.
     */
    internal fun heapLine(fps: List<DiagnosticLogger.FpsPoint>): String? {
        val heaps = fps.mapNotNull { it.heap }
        if (heaps.isEmpty()) return null
        val last = heaps.last()
        fun mb(kb: Long) = "%.1f".format(java.util.Locale.ROOT, kb / 1024.0)
        return "  Heap: now ${mb(last.usedKb)} of ${mb(last.maxKb)} MiB · peak ${mb(heaps.maxOf { it.usedKb })} MiB" +
            " · native now ${mb(last.nativeKb)} MiB · ${heaps.size} of ${fps.size} samples"
    }

    /** Most rows the UI roll-up prints; a longer session widens each row past one minute (#630). */
    internal const val UI_ROLLUP_MAX_ROWS = 60

    /**
     * The FPS timeline's UI timing rolled up per minute of the session (#630): late main-thread wakes over wakes, frames
     * over 32 / 100 ms over frames, the tabs settled at the minute's samples (pager order) and whether the TRIP map
     * existed at its last sample. Offsets only. Empty when no sample carries UI timing.
     */
    internal fun uiRollUpLines(fps: List<DiagnosticLogger.FpsPoint>): List<String> {
        val samples = fps.filter { it.ui != null }
        if (samples.isEmpty()) return emptyList()
        val minutes = samples.last().relMs / 60_000 + 1
        val width = ((minutes + UI_ROLLUP_MAX_ROWS - 1) / UI_ROLLUP_MAX_ROWS).coerceAtLeast(1)
        val head = if (width == 1L) "per minute" else "per $width minutes"
        val out = mutableListOf("  UI $head (late wakes > 50 ms / wakes · frames > 32 / > 100 ms / frames · tabs · TRIP map):")
        samples.groupBy { it.relMs / (width * 60_000) }.toSortedMap().forEach { (row, pts) ->
            val u = pts.map { it.ui!! }
            val tabs = FrameTimes.TABS.filter { t -> u.any { it.tab == t } }.ifEmpty { listOf("—") }.joinToString(", ")
            val start = row * width
            out += "    +%d:%02d  %d/%d · %d/%d/%d · %s · %s".format(java.util.Locale.ROOT, start / 60, start % 60,
                u.sumOf { it.mainLateOver50 }, u.sumOf { it.mainWakes },
                u.sumOf { it.framesOver32 }, u.sumOf { it.framesOver100 }, u.sumOf { it.frames },
                tabs, if (u.last().tripMapCreated) "yes" else "no")
        }
        return out
    }

    fun buildSummaryText(
        ts: String,
        snap: AdapterStatusSnapshot = DiagnosticLogger.snapshotAdapterStatus(),
        dtcScan: com.openrs.dash.data.DtcScanRecord? = DiagnosticLogger.lastDtcScan,
        counters: DiagnosticLogger.ExportCounters = DiagnosticLogger.exportCounters,
    ): String = buildString {
        val log = DiagnosticLogger
        val vs  = log.lastVehicleState
        val (p, fromSession) = exportSettings()

        appendLine("═══════════════════════════════════════════════════════════")
        appendLine("  openRS_ Diagnostic Report")
        appendLine("  App       : v${BuildConfig.RELEASE_NAME} (build ${BuildConfig.VERSION_CODE}, ${BuildConfig.BUILD_TYPE})")
        appendLine("  Source    : ${BuildConfig.SOURCE_COMMIT}${if (BuildConfig.SOURCE_DIRTY) " (uncommitted changes)" else ""}")
        appendLine("  Platform  : ${DiagnosticExporter.platformText()}")
        appendLine("  Generated : $ts")
        appendLine("  Session   : ${log.formatDuration(log.sessionDurationMs)}")
        appendLine("  Schema    : export schema $EXPORT_SCHEMA_VERSION")
        appendLine("═══════════════════════════════════════════════════════════")
        appendLine()

        // ── Connection
        appendLine("─── CONNECTION ────────────────────────────────────────────")
        appendLine("  Host     : ${log.sessionHost}:${log.sessionPort}")
        if (log.sessionTransport.isNotEmpty())
            appendLine("  Transport: ${log.sessionTransport}")
        appendLine("  Firmware : ${log.firmwareVersion}")
        counters.bleMtu?.let { appendLine("  BLE MTU  : ${bleMtuText(it)}") }   // Bluetooth only (#253)
        val connEvent = log.sessionEvents.lastOrNull { it.type == "SESSION" }
        if (connEvent != null) appendLine("  Last evt : ${connEvent.message}")
        appendLine()

        // ── DTC scan (#215): no scan, a clean scan and a partial / failed / cancelled one stay distinct
        appendLine("─── DTC SCAN ──────────────────────────────────────────────")
        appendLine("  ${dtcScanLine(dtcScan)}")
        dtcScan?.notes?.forEach { (m, n) -> appendLine("  $m: $n") }
        appendLine()

        // ── Adapter device status (/check_status) — this session's only; "Firmware :" above is the live handshake (#233)
        appendLine("─── ADAPTER ──────────────────────────────────────────────")
        appendLine("  Status   : ${adapterStatusLine(snap.record, snap.sessionStartMs)}")
        snap.deviceStatus?.let { ds ->
            if (ds.hardwareVersion.isNotBlank()) appendLine("  Hardware : ${LogText.sanitize(ds.hardwareVersion)}")
            if (ds.firmwareVersion.isNotBlank()) appendLine("  Device FW: v${LogText.sanitize(ds.firmwareVersion)}")
            if (ds.deviceId.isNotBlank())        appendLine("  Device ID: $DEVICE_ID_MASKED")
            if (ds.canDatarate.isNotBlank())     appendLine("  CAN Bus  : ${LogText.sanitize("${ds.canDatarate} ${ds.canMode}")}")
            if (ds.obdPortVoltage > 0)           appendLine("  OBD Port : ${"%.1f".format(ds.obdPortVoltage)}V")
            if (ds.bleStatus.isNotBlank())        appendLine("  BLE      : ${LogText.sanitize(ds.bleStatus)}")
            if (ds.protocol.isNotBlank())         appendLine("  Protocol : ${LogText.sanitize(ds.protocol)}")
            if (ds.sleepStatus.isNotBlank())      appendLine("  Sleep    : ${LogText.sanitize("${ds.sleepStatus} (${ds.sleepVolt}V)")}")
        }
        appendLine()

        // ── Settings (#506: always written; with no adapter session, the current ones, and the block says so)
        appendLine("─── SETTINGS ───────────────────────────────────────────────")
        appendLine("  Speed     : ${p.speedUnit}")
        appendLine("  Temp      : ${p.tempUnit}")
        appendLine("  Boost     : ${p.boostUnit}")
        appendLine("  Tires     : ${p.tireUnit}")
        // #464, additive: Region (derived from the eleven units) and the seven units added with it
        appendLine("  Region    : ${p.region.name}")
        appendLine("  Engine    : ${p.engineUnit}")
        appendLine("  Air       : ${p.airUnit}")
        appendLine("  Altitude  : ${p.altitudeUnit}")
        appendLine("  Fuel      : ${p.fuelUnit}")
        appendLine("  Economy   : ${p.economyUnit}")
        appendLine("  Torque    : ${p.torqueUnit}")
        appendLine("  Mixture   : ${p.mixtureUnit}")
        appendLine("  TireLow   : ${p.tireLowPsi} PSI")
        appendLine("  AutoRecon : ${p.autoReconnect} / ${p.reconnectIntervalSec}s")
        if (!fromSession) appendLine("  Source    : $SETTINGS_CURRENT_TEXT")
        appendLine()

        // ── Vehicle state snapshot
        if (vs != null) {
            appendLine("─── VEHICLE STATE SNAPSHOT ─────────────────────────────────")
            val nowMs = System.currentTimeMillis()
            fun lastReading(value: String, at: Long?, current: Boolean, ageMs: Long? = null): String {
                if (at == null || at <= 0) return "unavailable"
                val age = ageMs ?: (nowMs - at)
                val stale = if (current && age >= 0L) "" else "stale, "
                val timing = if (age < 0L) "clock changed" else "${age / 1000} s ago"
                return "last $value ($stale$timing)"
            }
            fun lastCan(value: String, at: Long?, age: Long?) =
                lastReading(value, at, vs.isConnected && age != null && age in 0L..BoostRule.LINK_FRESH_MS, age)
            fun lastPolled(tag: String, value: Double, unit: String) = lastReading(
                (if (tag == "wgdcDesired") dutyValue(value, 1) else "%.1f".format(Locale.ROOT, value)) + unit,
                vs.fieldLastUpdateMs[tag],
                com.openrs.dash.data.PolledFreshness.isLive(vs, tag, nowMs), vs.fieldAgeMs(tag, nowMs))
            val speed = "%.1f km/h / %.1f mph".format(Locale.ROOT, vs.speedKph, vs.speedKph * 0.621371)
            appendLine("  RPM        : ${lastCan(vs.rpm.toInt().toString(), vs.baroReceiptMs, vs.rpmAgeMs(nowMs))}")
            appendLine("  Speed      : ${lastCan(speed, vs.speedReceiptMs, vs.speedAgeMs(nowMs))}")
            // Boost source rule (#207), judged at export time: what the gauge shows now and why
            val boost = com.openrs.dash.data.BoostSession.gauge(vs, nowMs)
            fun age(tag: String): String {
                val ms = vs.fieldAgeMs(tag, nowMs)
                return when {
                    ms == null -> "never"
                    ms < 0 -> "clock changed"
                    else -> "${ms / 1000} s ago"
                }
            }
            appendLine("  Boost      : " + (boost.gaugeKpa?.let { "%.1f kPa gauge (%.1f PSI), source %s".format(it, it * 0.14503773, boost.source.name) }
                ?: "no fresh source") + " · policy ${com.openrs.dash.data.BoostRule.POLICY}")
            val baro = BoostRule.baroKpa(vs, nowMs)?.let { "%.1f kPa abs".format(it) } ?: "unavailable"
            val can = BoostRule.canGaugeKpa(vs, nowMs)?.let { "%.0f kPa gauge".format(it) } ?: "unavailable"
            val map = MapF40b.kpa(vs)?.let { if (MapF40b.isSaturated(it)) "≥255 (saturated)" else "%.0f".format(it) } ?: "—"
            appendLine("  Boost src  : CAN 0x0F8 $can (stamp ${age(BoostRule.CAN_TAG)}) · " +
                "MAP $map kPa abs (decoded ${age(MapF40b.TAG)}) · baro $baro")
            // This is the last logged snapshot. Its connection flag may precede a later link drop.
            fun lastTemp(c: Double, tag: String, digits: Int = 0): String {
                if (c <= -90 || !c.isFinite() || (vs.fieldLastUpdateMs[tag] ?: 0L) <= 0L) return "unavailable"
                val stale = if (vs.tempAvail(c, tag, nowMs) == TempAvail.AVAILABLE) "" else "stale, "
                val timing = if (vs.fieldLastUpdateMs.getValue(tag) > nowMs) "clock changed" else age(tag)
                return "last ${"%.${digits}f".format(Locale.ROOT, c)} °C ($stale$timing)"
            }
            appendLine("  Coolant    : ${lastTemp(vs.coolantTempC, "coolantTempC")}  (0x2F0)")
            appendLine("  Oil Temp   : ${lastTemp(vs.oilTempC, "oilTempC")}  (0x0F8 byte 7 − 60, #229)")
            appendLine("  Intake     : ${lastTemp(vs.intakeTempC, "intakeTempC", 2)}")
            appendLine("  Ambient    : ${lastTemp(vs.ambientTempC, "ambientTempC", 2)}")
            appendLine("  Baro       : $baro (CAN 0x090 received ${age(CanDecoder.RPM_TAG)})")
            appendLine("  Lat G      : ${"%.3f".format(vs.lateralG)} g")
            appendLine("  Lon G      : ${"%.3f".format(vs.longitudinalG)} g")
            appendLine("  Drive Mode : ${vs.driveMode.label}${modeProvenance(vs, nowMs)}")
            appendLine("  ESC        : ${vs.escStatus.diagnostic}")
            appendLine("  Gear       : ${vs.gearDisplay}")
            appendLine("  ${com.openrs.dash.data.ChargeTarget.DIAG_LABEL}  : ${"%.2f".format(vs.batteryVoltage)} V  (PCM 0x0304 as reported; last reply ${age("batteryVoltage")})")
            appendLine("  Fuel       : ${"%.0f".format(vs.fuelLevelPct)} %")
            appendLine("  Throttle   : ${"%.1f".format(vs.throttlePct)} %  (0x076 ${if (vs.throttleHasSource) "seen" else "absent — pedal ${"%.1f".format(vs.accelPedalPct)} % used"})")
            appendLine("  Torque     : ${"%.0f".format(vs.torqueAtTrans)} Nm")
            fun lastTyre(wheel: String, psi: Double): String {
                val tag = "tirePress$wheel"
                val at = vs.fieldLastUpdateMs[tag] ?: 0L
                if (psi < 0 || !psi.isFinite() || at <= 0L) return "$wheel unavailable"
                val stale = if (com.openrs.dash.data.PointGap.tyreCurrent(vs, tag, nowMs)) "" else "stale, "
                val timing = if (at > nowMs) "clock changed" else age(tag)
                return "$wheel last ${"%.2f".format(Locale.ROOT, psi)} PSI ($stale$timing)"
            }
            appendLine("  TPMS (BCM reply age)")
            appendLine("    ${lastTyre("LF", vs.tirePressLF)} / ${lastTyre("RF", vs.tirePressRF)}")
            appendLine("    ${lastTyre("LR", vs.tirePressLR)} / ${lastTyre("RR", vs.tirePressRR)}")
            appendLine("  AWD L/R    : ${"%.0f".format(vs.awdLeftTorque)} / ${"%.0f".format(vs.awdRightTorque)} Nm")
            appendLine("  RDU Temp   : ${"%.0f".format(vs.rduTempC)} °C")
            appendLine("  PTU Temp   : ${lastTemp(vs.ptuTempC, "ptuTempC")}  (0x0F8 byte 1 − 50, #229)")
            appendLine("  ETC Act/Des: ${lastPolled("etcAngleActual", vs.etcAngleActual, "°")} / " +
                lastPolled("etcAngleDesired", vs.etcAngleDesired, "°"))
            appendLine("  WGDC       : ${lastPolled("wgdcDesired", vs.wgdcDesired, " %")}")
            // #824: research values only. A default zero has no stamp and says nothing about a cylinder.
            fun research(tag: String, value: Double) =
                if (tag in vs.fieldLastUpdateMs) "$value (${age(tag)})" else "—"
            val candidates = listOf(
                research("ignCorrCyl1", vs.ignCorrCyl1),
                research("ignCorrCyl2", vs.ignCorrCyl2),
                research("ignCorrCyl3", vs.ignCorrCyl3),
            )
            appendLine("  PCM 03EC/ED/EE (unverified, signed / -512) : ${candidates.joinToString(" / ")}")
            // #222: 0x03EF is not identified — raw, never as cylinder-4 knock
            appendLine("  PCM 0x03EF : ${if (vs.pcm03EfRaw >= 0) "0x%04X raw, unidentified (%s)".format(vs.pcm03EfRaw.toInt(), age("pcm03EfRaw")) else "— (not received)"}")
            appendLine("  Load/Timing: ${"%.1f".format(vs.calcLoad)} % / ${"%.1f".format(vs.timingAdvance)}°")
            appendLine("  Spark Adv  : ${if (vs.sparkAdvance > -90) "%.1f°".format(vs.sparkAdvance) else "— (not received)"}")
            appendLine("  Cmd λ / O2 : ${"%.3f".format(vs.commandedAfr)} / ${"%.3f".format(vs.o2Voltage)} V")
            appendLine("  OAR        : ${"%.4f".format(vs.octaneAdjustRatio)}")
            fun lastTip(tag: String, kpa: Double) = if (tag !in vs.fieldLastUpdateMs) "—"
                else "${"%.1f".format(kpa)} kPa abs (decoded ${age(tag)})"
            appendLine("  TIP Act/Des: ${lastTip(BoostRule.TIP_TAG, vs.tipActualKpa)} / ${lastTip("tipDesiredKpa", vs.tipDesiredKpa)}")
            appendLine("  VCT I/E    : ${"%.1f".format(vs.vctIntakeAngle)}° / ${"%.1f".format(vs.vctExhaustAngle)}°")
            appendLine("  Oil Life   : ${"%.0f".format(vs.oilLifePct)} %")
            appendLine("  HP Fuel Rl : ${"%.0f".format(vs.hpFuelRailPsi)} PSI")
            appendLine("  LP Fuel    : ${"%.0f".format(vs.fuelRailPressure)} kPa")
            appendLine("  IAT2       : ${lastTemp(vs.manifoldChargeTempC, "manifoldChargeTempC")} (PCM 0x03CA)")
            appendLine("  Charge Air : ${lastTemp(vs.chargeAirTempC, "chargeAirTempC", 1)} (PCM 0x0461)")
            appendLine("  Catalyst   : ${"%.0f".format(vs.catalyticTempC)} °C")
            appendLine("  Odometer   : ${vs.odometerKm} km")
            appendLine("  Batt SOC   : ${"%.0f".format(vs.batterySoc)} %")
            appendLine("  Batt Temp  : ${"%.1f".format(vs.batteryTempC)} °C")
            appendLine("  Cabin Temp : ${"%.1f".format(vs.cabinTempC)} °C")
            appendLine("  RDU Active : ${vs.rduEnabled ?: "—"}")
            appendLine("  PDC Active : ${vs.pdcEnabled ?: "—"}")
            appendLine("  FENG Active: ${vs.fengEnabled ?: "—"}")
            // #289: launch control per source, with its age. Only 0x420 bit 2 reaches the screen ("LC", while fresh); the rest
            // is diagnostics only. "not received" / "stale" are not "off".
            val lc = com.openrs.dash.data.LaunchControl
            appendLine("  LC 0x420 bit 2 : ${lc.status420(vs, nowMs).text}, ${age(lc.TAG_420)} — ${lc.LABEL_420}")
            appendLine("  LC 0x225 bit   : ${lc.status225(vs, nowMs).text}, ${age(lc.TAG_225)} — ${lc.LABEL_225}")
            appendLine("  0x731 DE00 : ${vs.lcArmed ?: "—"}, ${age("lcArmed")} — undocumented, keyless-module address (was \"LC Armed\")")
            appendLine("  0x731 DE01 : ${if (vs.lcRpmTarget >= 0) vs.lcRpmTarget.toString() else "—"}, ${age("lcRpmTarget")} — undocumented, keyless-module address; raw value, not engine speed")
            appendLine("  0x731 DE02 : ${vs.assEnabled ?: "—"}, ${age("assEnabled")} — undocumented, keyless-module address (was \"ASS Active\")")
            appendLine("  FPS        : ${"%.0f".format(vs.framesPerSecond)}")
            appendLine("  Data Mode  : CAN")
            appendLine()
        }

        // ── SLCAN log info
        val slcanLines = log.slcanLineCount
        val rawSession = log.rawLogSession
        appendLine("─── SLCAN RAW LOG (Option C) ───────────────────────────────")
        if (slcanLines > 0) {
            appendLine("  Lines recorded: $slcanLines")
            if (rawSession != null) {
                appendLine("  Text size     : ${"%.2f".format(Locale.ROOT, log.slcanTextBytes / 1_048_576.0)} MB (uncompressed)")
                appendLine("  On the phone  : ${"%.2f".format(Locale.ROOT, rawSession.bytes / 1_048_576.0)} MB (compressed as recorded)")
            } else {
                appendLine("  On the phone  : nothing yet (no frame received: the app's request lines are held in memory)")
            }
            appendLine("  File included : slcan_log_$ts.log in this ZIP")
            appendLine("  Read by       : can-utils' canplayer and log2asc (the app's requests are # TX lines, which they skip)")
        } else {
            appendLine("  No SLCAN log recorded (nothing received or sent, or no log directory this session)")
        }
        appendLine()

        // ── CAN frame inventory (Option B)
        val inventory = log.frameInventorySnapshot
        val changedCount = inventory.values.count { it.hasChanged }
        appendLine("─── CAN FRAME INVENTORY  (${inventory.size} unique IDs, $changedCount dynamic) ──")
        appendLine("  Legend: ✓=decoded  ?=unknown  Δ=bytes changed during session")
        appendLine("  Format: TAG ID | count | Δ | last raw hex | decoded | issues")
        appendLine()

        val knownIds = CanDecoder.KNOWN_IDS   // single source — the old hand-copied set went stale

        inventory.entries.sortedBy { it.key }.forEach { (id, info) ->
            val tag      = if (id in knownIds) "✓" else "?"
            val changed  = if (info.hasChanged) "Δ" else " "
            val issueStr = if (info.validationIssues.isEmpty()) ""
                           else "  ⚠ ${info.validationIssues.joinToString("; ")}"
            val decoded  = if (info.lastDecoded.isEmpty()) "(no decoder)" else info.lastDecoded
            appendLine("  $tag 0x%03X | %6d | $changed | %-23s | %-40s$issueStr"
                .format(id, info.totalReceived, info.lastRawHex.take(23), decoded.take(40)))
        }
        appendLine()

        // ── Periodic samples for dynamic (changed) frames (Option B)
        val dynamicIds = inventory.entries.filter { it.value.hasChanged && it.value.periodicSamples.isNotEmpty() }
            .sortedBy { it.key }
        if (dynamicIds.isNotEmpty()) {
            appendLine("─── PERIODIC SAMPLES — dynamic IDs (Option B, 30 s intervals) ─")
            appendLine("  These show how each frame's bytes evolved during the drive.")
            appendLine()
            dynamicIds.forEach { (id, info) ->
                val tag     = if (id in knownIds) "✓" else "?"
                val sCount  = info.periodicSamples.size
                appendLine("  $tag 0x%03X  [first: ${info.firstRawHex}]  ($sCount samples)".format(id))
                info.periodicSamples.forEach { s ->
                    appendLine("    +${log.formatDuration(s.relMs)} → ${s.rawHex}")
                }
                appendLine("          last: ${info.lastRawHex}")
                appendLine()
            }
        }

        // ── Validation issues summary
        val issues = inventory.entries.flatMap { (id, info) ->
            info.validationIssues.map { "0x%03X: $it".format(id) }
        }
        appendLine("─── VALIDATION ISSUES (${issues.size}) ────────────────────────────────")
        if (issues.isEmpty()) {
            appendLine("  None — all decoded values within expected physical ranges")
        } else {
            issues.forEach { appendLine("  ⚠ $it") }
        }
        appendLine()

        // ── NRC suppression
        val nrc = log.nrcSuppressed
        if (nrc.isNotEmpty()) {
            appendLine("─── NRC SUPPRESSION (${nrc.size} DID${if (nrc.size > 1) "s" else ""} suppressed) ──────────────────")
            nrc.entries.sortedBy { it.value.firstSeenMs }.forEach { (did, rec) ->
                val nrcName = when (rec.nrcCode) {
                    NrcTracker.NRC_REQUEST_OUT_OF_RANGE -> "requestOutOfRange"
                    NrcTracker.NRC_CONDITIONS_NOT_CORRECT -> "conditionsNotCorrect"
                    NrcTracker.NRC_SECURITY_ACCESS_DENIED -> "securityAccessDenied"
                    else -> "0x%02X".format(rec.nrcCode)
                }
                appendLine("  DID 0x%04X: NRC 0x%02X (%s) — suppressed at +%s (after %d)".format(
                    did, rec.nrcCode, nrcName,
                    log.formatDuration(sessionOffsetMs(rec.firstSeenMs, log.sessionStartMs)),
                    rec.suppressedAfterCount
                ))
            }
            appendLine()
        }
        // Link integrity (rc.8 #253): counts only — what writes established, what framing / length checks refused
        linkIntegrityText(counters.integrity, counters.nrcUnattributed).forEach { appendLine(it) }
        appendLine()
        requestCaptureText(counters.capture).forEach { appendLine(it) }   // #209 Step B
        appendLine()
        didInventoryText(counters.dids).forEach { appendLine(it) }   // rc.8 #253, additive
        appendLine()
        repliesText(counters.replies).forEach { appendLine(it) }   // #514, additive
        appendLine()
        logLimitsText(counters.limits, knockSessionDropped(), counters.integrity).forEach { appendLine(it) }
        appendLine()
        uiTimingText(counters.uiTiming).forEach { appendLine(it) }   // #421, additive
        appendLine()

        // Unattributed NRCs: exact count; their event lines are folded to ≤ 1 per minute per kind (#216)
        if (counters.nrcUnattributed > 0) {
            appendLine("─── NRC UNATTRIBUTED ──────────────────────────────────────")
            appendLine("  ${counters.nrcUnattributed} this session (not counted toward suppression; event lines show the " +
                "first of each kind, then one summary per minute)")
            appendLine()
        }

        // ── FPS timeline
        val fps = log.fpsTimeline
        appendLine("─── FPS TIMELINE (${fps.size} samples) ────────────────────────────")
        if (fps.isEmpty()) {
            appendLine("  No FPS data recorded")
        } else {
            val minFps = fps.minOf { it.fps }
            val maxFps = fps.maxOf { it.fps }
            val avgFps = fps.map { it.fps }.average()
            appendLine("  Min: ${"%.0f".format(minFps)}  Max: ${"%.0f".format(maxFps)}  Avg: ${"%.0f".format(avgFps)}")
            heapLine(fps)?.let { appendLine(it) }
            uiRollUpLines(fps).forEach { appendLine(it) }
            appendLine("  Last 10 samples:")
            fps.takeLast(10).forEach { pt ->
                appendLine("    +${log.formatDuration(pt.relMs)} → ${"%.0f".format(pt.fps)} fps")
            }
        }
        appendLine()

        // ── Session events
        appendLine("─── SESSION EVENTS ─────────────────────────────────────────")
        if (log.sessionEvents.isEmpty()) {
            appendLine("  (none)")
        } else {
            log.sessionEvents.forEach { ev ->
                appendLine("  +${log.formatDuration(ev.relMs)} [${ev.type}] ${ev.message}")
            }
        }
        appendLine()

        // ── Last 30 decode trace entries
        val trace = log.decodeTrace.takeLast(30)
        appendLine("─── RECENT DECODE TRACE (last ${trace.size} of up to 10,000) ──────────")
        appendLine("  Format: +time | ID | raw hex | decoded | ⚠issue")
        trace.forEach { t ->
            val issStr = if (t.issue != null) "  ⚠ ${t.issue}" else ""
            appendLine("  +${log.formatDuration(t.relMs)} | ${t.idHex} | ${t.rawHex.take(23).padEnd(23)} | ${t.decoded.take(35)}$issStr")
        }
        appendLine()

        // ── DID probe results
        val probes = log.probeSessions
        if (probes.isNotEmpty()) {
            appendLine("─── DID PROBE RESULTS (${probes.size} session${if (probes.size > 1) "s" else ""}) ──────────────────")
            probes.forEach { ps ->
                val found   = ps.results.count { it.status == "FOUND" }
                val nrc     = ps.results.count { it.status == "NRC" }
                val timeout = ps.results.count { it.status == "TIMEOUT" }
                val ambiguous = ps.results.count { it.status == PROBE_NRC_AMBIGUOUS }
                appendLine("  ${ps.module} (0x${"%03X".format(ps.requestId)}→0x${"%03X".format(ps.responseId)}) @ +${log.formatDuration(ps.relMs)}")
                val probed = if (ps.outcome == DiagnosticLogger.PROBE_COMPLETE) "${ps.results.size} probed"
                    else "${ps.outcome} — ${ps.results.size} of ${ps.planned} probed"
                appendLine("    $probed — $found found, $nrc rejected, $timeout timeout" +
                    if (ambiguous > 0) ", $ambiguous NRC owner ambiguous" else "")
                ps.results.filter { it.status == "FOUND" }.forEach { r ->
                    appendLine("    ✓ 0x${"%04X".format(r.did)}  ${r.responseHex}")
                }
            }
            appendLine()
        }

        appendLine("═══════════════════════════════════════════════════════════")
        appendLine("  END OF REPORT — full data in diagnostic_detail_$ts.json")
        if (slcanLines > 0) appendLine("  SLCAN log    — slcan_log_$ts.log  ($slcanLines lines)")
        appendLine("═══════════════════════════════════════════════════════════")
    }

    // ── JSON detail (built with JSONObject for safe escaping + structure) ─────

    fun buildDetailJson(
        ts: String,
        snap: AdapterStatusSnapshot = DiagnosticLogger.snapshotAdapterStatus(),
        dtcScan: com.openrs.dash.data.DtcScanRecord? = DiagnosticLogger.lastDtcScan,
        counters: DiagnosticLogger.ExportCounters = DiagnosticLogger.exportCounters,
    ): String {
        val log = DiagnosticLogger
        val vs  = log.lastVehicleState
        val (p, fromSession) = exportSettings()

        val root = JSONObject()

        // meta
        root.put("meta", JSONObject().apply {
            put("app", "openRS_")
            put("appVersion", BuildConfig.VERSION_NAME)
            put("appBuild", BuildConfig.VERSION_CODE)
            DiagnosticExporter.putBuildIdentity(this)
            put("generatedAt", ts)
            put("sessionDurationMs", log.sessionDurationMs)
            put("sessionDurationHuman", log.formatDuration(log.sessionDurationMs))
            put("firmware", log.firmwareVersion)
            put("isOpenRsFirmware", log.isOpenRsFirmware)
            put("host", log.sessionHost)
            put("port", log.sessionPort)
            if (log.sessionTransport.isNotEmpty()) put("transport", log.sessionTransport)
            put("slcanLinesLogged", log.slcanLineCount)
            put("slcanFileIncluded", log.slcanLineCount > 0)
        })

        root.put("dtcScan", dtcScanJson(dtcScan))

        // settings (#506: always written; settingsSource says whose, additive beside the object so its keys stay as they were)
        root.put("settingsSource", if (fromSession) SETTINGS_SOURCE_SESSION else SETTINGS_SOURCE_CURRENT)
        root.put("settings", JSONObject().apply {
            put("speedUnit", "${p.speedUnit}")
            put("tempUnit", "${p.tempUnit}")
            put("boostUnit", "${p.boostUnit}")
            put("tireUnit", "${p.tireUnit}")
            // #464, additive (no schema bump): Region and the seven units added with it
            put("unitRegion", p.region.name)
            put("engineUnit", p.engineUnit)
            put("airUnit", p.airUnit)
            put("altitudeUnit", p.altitudeUnit)
            put("fuelUnit", p.fuelUnit)
            put("economyUnit", p.economyUnit)
            put("torqueUnit", p.torqueUnit)
            put("mixtureUnit", p.mixtureUnit)
            put("tireLowPsi", p.tireLowPsi)
            put("screenOn", p.screenOn)
            put("autoReconnect", p.autoReconnect)
            put("reconnectIntervalSec", p.reconnectIntervalSec)
        })

        // adapter device status — this session's /check_status only; how it was obtained (or why not) always (#233)
        root.put("adapterStatusSource", adapterStatusSourceJson(snap.record, snap.sessionStartMs))
        snap.deviceStatus?.let { ds ->
            root.put("adapterStatus", JSONObject().apply {
                put("hardwareVersion", LogText.sanitize(ds.hardwareVersion))
                put("firmwareVersion", LogText.sanitize(ds.firmwareVersion))
                put("deviceId", if (ds.deviceId.isBlank()) "" else DEVICE_ID_MASKED)   // key kept: readers see no removed field
                put("canDatarate", LogText.sanitize(ds.canDatarate))
                put("canMode", LogText.sanitize(ds.canMode))
                put("protocol", LogText.sanitize(ds.protocol))
                put("bleStatus", LogText.sanitize(ds.bleStatus))
                put("obdPortVoltage", ds.obdPortVoltage)
                put("sleepStatus", LogText.sanitize(ds.sleepStatus))
                put("sleepVolt", LogText.sanitize(ds.sleepVolt))
                put("wifiMode", LogText.sanitize(ds.wifiMode))
            })
        }

        // vehicleState
        root.put("vehicleState", if (vs != null) vs.toJsonObject() else JSONObject())

        // canFrameInventory
        val inventory = log.frameInventorySnapshot
        root.put("canFrameInventory", JSONObject().apply {
            inventory.entries.sortedBy { it.key }.forEach { (id, info) ->
                put("0x%03X".format(id), JSONObject().apply {
                    put("totalReceived", info.totalReceived)
                    put("firstRawHex", info.firstRawHex)
                    put("lastRawHex", info.lastRawHex)
                    put("hasChanged", info.hasChanged)
                    put("lastDecoded", info.lastDecoded)
                    put("validationIssues", JSONArray(info.validationIssues.toList()))
                    put("periodicSamples", JSONArray().apply {
                        info.periodicSamples.forEach { s ->
                            put(JSONObject().apply {
                                put("relMs", s.relMs)
                                put("rawHex", s.rawHex)
                            })
                        }
                    })
                })
            }
        })

        // fpsTimeline
        root.put("fpsTimeline", JSONArray().apply {
            log.fpsTimeline.forEach { pt ->
                put(JSONObject().apply {
                    put("relMs", pt.relMs)
                    put("fps", pt.fps)
                    pt.heap?.let { h ->
                        put("heapUsedKb", h.usedKb)
                        put("heapTotalKb", h.totalKb)
                        put("heapMaxKb", h.maxKb)
                        put("nativeHeapKb", h.nativeKb)
                    }
                    pt.ui?.let { u ->   // #630: counts since the previous sample, the settled tab, the TRIP map
                        put("uiMainWakes", u.mainWakes)
                        put("uiMainLateOver50", u.mainLateOver50)
                        put("uiFrames", u.frames)
                        put("uiFramesOver32", u.framesOver32)
                        put("uiFramesOver100", u.framesOver100)
                        put("uiTab", u.tab ?: JSONObject.NULL)
                        put("uiTripMapCreated", u.tripMapCreated)
                    }
                })
            }
        })

        // decodeTrace
        root.put("decodeTrace", JSONArray().apply {
            log.decodeTrace.forEach { t ->
                put(JSONObject().apply {
                    put("relMs", t.relMs)
                    put("id", t.idHex)
                    put("raw", t.rawHex)
                    put("decoded", t.decoded)
                    put("issue", t.issue ?: JSONObject.NULL)
                })
            }
        })

        // sessionEvents
        root.put("sessionEvents", JSONArray().apply {
            log.sessionEvents.forEach { ev ->
                put(JSONObject().apply {
                    put("relMs", ev.relMs)
                    put("type", ev.type)
                    put("message", ev.message)
                })
            }
        })

        root.put("nrcUnattributedTotal", counters.nrcUnattributed)   // exact, even though lines are folded (#216)
        root.put("linkIntegrity", linkIntegrityJson(counters.integrity, counters.nrcUnattributed))   // rc.8 #253, additive
        root.put("requestCapture", requestCaptureJson(counters.capture))   // #209 Step B, additive
        counters.bleMtu?.let { root.put("bleMtu", bleMtuJson(it)) }   // #253, additive; absent unless the attempt is Bluetooth
        root.put("didInventory", didInventoryJson(counters.dids))   // rc.8 #253, additive
        root.put("mode22Replies", repliesJson(counters.replies))   // #514, additive
        root.put("logLimits", logLimitsJson(counters.limits, knockSessionDropped()))  // additive
        counters.uiTiming?.let { root.put("uiTiming", uiTimingJson(it)) }   // #421, additive; absent before the first connection
        root.put("exportSchemaVersion", EXPORT_SCHEMA_VERSION)   // rc.8 #253, additive; when it changes: see the constant

        // nrcSuppression
        val nrcMap = log.nrcSuppressed
        if (nrcMap.isNotEmpty()) {
            root.put("nrcSuppression", JSONArray().apply {
                nrcMap.entries.sortedBy { it.value.firstSeenMs }.forEach { (did, rec) ->
                    put(JSONObject().apply {
                        put("did", "0x%04X".format(did))
                        put("nrcCode", rec.nrcCode)
                        put("nrcName", when (rec.nrcCode) {
                            NrcTracker.NRC_REQUEST_OUT_OF_RANGE -> "requestOutOfRange"
                            NrcTracker.NRC_CONDITIONS_NOT_CORRECT -> "conditionsNotCorrect"
                            NrcTracker.NRC_SECURITY_ACCESS_DENIED -> "securityAccessDenied"
                            else -> "unknown"
                        })
                        put("firstSeenMs", rec.firstSeenMs)
                        put("suppressedAfterCount", rec.suppressedAfterCount)
                    })
                }
            })
        }

        // probeResults
        root.put("probeResults", JSONArray().apply {
            log.probeSessions.forEach { ps ->
                put(JSONObject().apply {
                    put("relMs", ps.relMs)
                    put("module", ps.module)
                    put("requestId", "0x%03X".format(ps.requestId))
                    put("responseId", "0x%03X".format(ps.responseId))
                    put("totalProbed", ps.results.size)
                    put("outcome", ps.outcome)
                    put("planned", ps.planned)
                    put("found", ps.results.count { it.status == "FOUND" })
                    put("results", JSONArray().apply {
                        ps.results.forEach { r ->
                            put(JSONObject().apply {
                                put("did", "0x%04X".format(r.did))
                                put("status", r.status)
                                put("response", r.responseHex)
                            })
                        }
                    })
                })
            }
        })

        return root.toString(2)
    }
}

/** Serialize VehicleState to a JSONObject with full-precision numeric values. */
/**
 * Contract version of an export ZIP (rc.8 #253), at the root of `manifest.json` and of the diagnostic detail JSON. Absent =
 * exported before this field existed (rc.7 and earlier). It is not `manifest.json`'s own `version`, which has always been 1
 * and so can't tell those exports apart.
 *
 * Bump it only when a reader of the current number could misread an export: a field or file removed or renamed, or a value
 * whose type, unit, scale or meaning changes. Additive changes keep the number (a new section such as `linkIntegrity`, a new
 * key, a new file): readers ignore what they don't know and detect an added section by its presence. Sapphire imports every
 * number and says so when one is higher than it knows (`web/src/lib/exportSchema.ts`).
 *
 * 5 (#528): boostSweep.maxWgdcPct and wgdcSaturated are JSON null without a loaded duty sample.
 * 4 (#722): unknown bookmark speed and RPM are JSON null, distinct from a measured zero.
 * 3 (#222): replace vehicleState.ignCorrCyl4 with optional unsigned pcm03EfRaw (unidentified).
 * 2 (#790): the drive profile JSON no longer carries `aggressionScore`.
 */
internal const val EXPORT_SCHEMA_VERSION = 5

/** LINK INTEGRITY summary lines (rc.8 #253) — counts only, never a raw line. */
internal fun linkIntegrityText(li: DiagnosticLogger.LinkIntegrity, nrcUnattributed: Int): List<String> = listOf(
    "─── LINK INTEGRITY ────────────────────────────────────────",
    "  Writes   : %d sent · %d possibly delivered (GATT 13) · %d not sent · %d delivery unknown · %d other failures".format(
        li.writes[DiagnosticLogger.WRITE_SENT], li.writes[DiagnosticLogger.WRITE_POSSIBLY_DELIVERED],
        li.writes[DiagnosticLogger.WRITE_NOT_SENT], li.writes[DiagnosticLogger.WRITE_UNCERTAIN],
        li.writes[DiagnosticLogger.WRITE_OTHER_FAILURE]) + "  (Mode 22 polls + DID probes)",
    "  Framing  : ${when (li.framingTimestamped) { null -> "not decided"; true -> "timestamped (Z1 set on the adapter)"; false -> "plain" }}" +
        " · ${li.refusedFrameLines} frame line(s) refused (${li.refusedOtherShape} of the other shape, " +
        "${li.refusedShortFrames} shorter than its ID's decoder needs)",
    "  Replies  : ${li.refusedReplies} Mode 22 reply(ies) refused for their length / PCI",
    "  NRC      : ${li.nrcAttributed} attributed · $nrcUnattributed unattributed (PCM)",
    "  Buffers  : ${li.overlongLines} overlong line(s) refused · ${li.linesDropped} line(s) dropped (BLE queue full) · " +
        "${li.commandRepliesDropped} command reply(ies) dropped · ${li.dtcFramesDropped} DTC frame(s) dropped",
    "  ISO-TP   : ${li.isoTpRefused} frame(s) refused or reply(ies) abandoned (truncated, too short, sequence break, superseded by a new reply, open at a DTC / freeze-frame deadline)",
)

/**
 * REQUEST CAPTURE summary lines (#209 Step B): whether the capture was on in this session, and each stretch with when it
 * went off and why, so a capture a link drop ended reads as ended, never as a whole one. Session-relative seconds.
 */
internal fun requestCaptureText(c: DiagnosticLogger.RequestCaptureRecord): List<String> = buildList {
    add("─── REQUEST CAPTURE ───────────────────────────────────────")
    if (c.spans.isEmpty() && c.spansDropped == 0) { add("  Off for the whole session"); return@buildList }
    add("  PCM requests one at a time, up to ${com.openrs.dash.can.RequestCapture.WAIT_MS} ms per answer; " +
        "${c.timeouts} answer(s) not received in time")
    add("  Late answers: ${c.lateInWindow} within the ${com.openrs.dash.can.RequestCapture.LATE_WINDOW_MS} ms pause after a " +
        "timeout · ${c.lateAfterWindow} after it")
    c.spans.forEach { sp ->
        add("  On %.1f s → ".format(java.util.Locale.ROOT, sp.onMs / 1000.0) +
            (sp.offMs?.let { "off %.1f s (%s)".format(java.util.Locale.ROOT, it / 1000.0, sp.offReason) } ?: "still on at export"))
    }
    if (c.spansDropped > 0) add("  ${c.spansDropped} later stretch(es) not listed")
}

internal fun requestCaptureJson(c: DiagnosticLogger.RequestCaptureRecord): JSONObject = JSONObject().apply {
    put("used", c.spans.isNotEmpty() || c.spansDropped > 0)
    put("waitMs", com.openrs.dash.can.RequestCapture.WAIT_MS)
    put("timeouts", c.timeouts)
    put("lateWindowMs", com.openrs.dash.can.RequestCapture.LATE_WINDOW_MS)
    put("lateInWindow", c.lateInWindow)
    put("lateAfterWindow", c.lateAfterWindow)
    put("spans", JSONArray().apply {
        c.spans.forEach { sp -> put(JSONObject().apply {
            put("onMs", sp.onMs)
            put("offMs", sp.offMs ?: JSONObject.NULL)
            put("offReason", sp.offReason ?: JSONObject.NULL)
        }) }
    })
    put("spansDropped", c.spansDropped)
}

/** A module's name for its Mode 22 response ID (the ECU table), else the hex ID. */
internal fun moduleName(responseId: Int): String = when (responseId) {
    0x7E8 -> "PCM"; 0x72E -> "BCM"; 0x70B -> "AWD"; 0x768 -> "ABS"; 0x738 -> "PSCM"; 0x72F -> "FENG"; 0x739 -> "RSProt"
    0x7DA -> "GFM"; 0x728 -> "IPC"; 0x73B -> "HVAC"
    else -> "0x%03X".format(responseId)
}

/**
 * DID INVENTORY summary lines (rc.8 #253): per module and DID, what this session's pollers asked and what came back.
 * "sent" counts writes not certainly lost; "answered" positive single / first frames (DID-prober answers excluded);
 * "rejected" NRCs charged to that DID (unattributed ones are in LINK INTEGRITY). Times are relative to the session start.
 */
internal fun didInventoryText(inv: DiagnosticLogger.DidInventory): List<String> = buildList {
    add("─── DID INVENTORY (Mode 22, this session) ─────────────────")
    if (inv.rows.isEmpty()) add("  none")
    for (r in inv.rows.sortedWith(compareBy({ it.responseId }, { it.did }))) {
        val silent = r.sent > 0 && r.positive == 0 && r.nrcAttributed == 0
        add("  %-6s 0x%04X : %d sent · %d answered · %d rejected%s".format(moduleName(r.responseId), r.did, r.sent, r.positive,
            r.nrcAttributed, when {
                r.lastPositiveRelMs >= 0 -> " · last answer at +%.1f s".format(r.lastPositiveRelMs / 1000.0)
                silent -> " · never answered"
                else -> ""
            }))
    }
    if (inv.overflow > 0) add("  ${inv.overflow} further count(s) of DIDs past the ${DiagnosticLogger.MAX_INVENTORY_DIDS}-row limit: not listed")
}

internal fun didInventoryJson(inv: DiagnosticLogger.DidInventory): JSONObject = JSONObject().apply {
    put("rows", org.json.JSONArray().apply {
        inv.rows.sortedWith(compareBy({ it.responseId }, { it.did })).forEach { r ->
            put(JSONObject().apply {
                put("module", moduleName(r.responseId)); put("responseId", "%03X".format(r.responseId)); put("did", "%04X".format(r.did))
                put("sent", r.sent); put("positive", r.positive); put("nrcAttributed", r.nrcAttributed)
                if (r.lastPositiveRelMs >= 0) put("lastPositiveRelMs", r.lastPositiveRelMs)
            })
        }
    })
    put("overflow", inv.overflow)
}

/**
 * MODE 22 REPLIES summary lines (#514): per module, of the Mode 22 requests the app wrote this session, how many got a reply
 * of any kind within [ReplyCount.NO_REPLY_MS] and how quickly. A rejection names no DID, so it counts as the reply to the
 * module's newest request that began before it (the [ReplyCount] rules); attribution of NRCs to DIDs is DID INVENTORY's and
 * LINK INTEGRITY's, unchanged.
 */
internal fun repliesText(modules: List<ReplyCount.Module>): List<String> = buildList {
    add("─── MODE 22 REPLIES (per module, this session) ────────────")
    add("  no reply = nothing from the module within ${ReplyCount.NO_REPLY_MS} ms of the request's write; a rejection is a reply")
    if (modules.isEmpty()) { add("  no Mode 22 request written"); return@buildList }
    for (m in modules) {
        val share = if (m.resolved > 0) " (%.1f %%)".format(java.util.Locale.ROOT, 100.0 * m.noReply / m.resolved) else ""
        add("  %-6s : %d requests · %d answered · %d rejected · %d no reply%s · %d late · %d pending only · %d waiting".format(
            moduleName(m.responseId), m.requests, m.positive, m.negative, m.noReply, share, m.late, m.pendingOnly, m.waiting))
        val edges = ReplyCount.LATENCY_EDGES_MS.mapIndexed { i, e -> "≤ $e ms ${m.latency[i]}" } +
            "> ${ReplyCount.LATENCY_EDGES_MS.last()} ms ${m.latency.last()}"
        val tail = buildList {
            if (m.longestMs >= 0) add("slowest ${m.longestMs} ms")
            if (m.longestMissRun > 0) add("longest miss run ${m.longestMissRun} (DID 0x%04X)".format(m.longestMissRunDid))
            if (m.unmatched > 0) add("${m.unmatched} unmatched replies")
            if (m.dropped > 0) add("${m.dropped} requests past the queue limit: not counted")
        }
        add("           replies ${edges.joinToString(" · ")}${tail.joinToString("") { " · $it" }}")
    }
}

internal fun repliesJson(modules: List<ReplyCount.Module>): JSONObject = JSONObject().apply {
    put("noReplyMs", ReplyCount.NO_REPLY_MS)
    put("lateKeepMs", ReplyCount.LATE_KEEP_MS)
    put("latencyEdgesMs", JSONArray().apply { ReplyCount.LATENCY_EDGES_MS.forEach { put(it) } })
    put("modules", JSONArray().apply {
        modules.forEach { m ->
            put(JSONObject().apply {
                put("module", moduleName(m.responseId)); put("responseId", "%03X".format(m.responseId))
                put("requests", m.requests); put("positive", m.positive); put("negative", m.negative)
                put("noReply", m.noReply); put("late", m.late); put("pendingOnly", m.pendingOnly); put("waiting", m.waiting)
                put("dropped", m.dropped); put("unmatched", m.unmatched)
                put("latency", JSONArray().apply { m.latency.forEach { put(it) } })
                if (m.longestMs >= 0) put("longestMs", m.longestMs)
                put("longestMissRun", m.longestMissRun)
                if (m.longestMissRun > 0) put("longestMissRunDid", "%04X".format(m.longestMissRunDid))
            })
        }
    })
}

/** Demo knock events are simulated: like the session-knock CSV, they never reach an export. */
private fun knockSessionDropped() =
    if (com.openrs.dash.demo.DemoMode.isActive) 0 else com.openrs.dash.data.KnockSessionLog.droppedEvents

/** The adapter's device ID never leaves the app in an export (#263); GARAGE still shows it. */
private const val DEVICE_ID_MASKED = "<masked>"

/**
 * UI TIMING summary lines (#421): main-thread lateness, screen frames by the settled tab, the OBD merges' wait for the link
 * lock and, over Bluetooth, notification delivery. Counts only; "> N ms" is strictly over N.
 */
internal fun uiTimingText(r: UiTimingRecord?): List<String> = buildList {
    add("─── UI TIMING ─────────────────────────────────────────────")
    if (r == null) { add("  no connection yet in this app run: nothing counted"); return@buildList }
    fun edges(c: TimingCounts, lead: String) = c.overMs.entries.mapIndexed { i, (edge, n) ->
        if (i == 0) "$lead> $edge ms $n" else "> $edge ms $n"
    }.joinToString(" · ")
    fun line(label: String, head: String, c: TimingCounts, lead: String) =
        "  ${label.padEnd(14)}: $head · ${edges(c, lead)} · longest ${c.longestMs} ms"
    add(line("Main thread", "${r.mainThread.count} wakes of ${MainThreadLag.PERIOD_MS} ms", r.mainThread, "late "))
    r.frames.forEach { (tab, c) -> add(line("Frames $tab", "${c.count}", c, "")) }
    add(line("OBD merges", "${r.mergeLockWait.count}", r.mergeLockWait, "lock wait "))
    r.bluetooth?.let {
        add("  ${"Bluetooth".padEnd(14)}: ${it.notifications} notifications · ${it.lines} SLCAN lines · " +
            "most in one notification ${it.mostLinesInOne}")
    }
    add("  Counts since this connection started (frames by the settled tab); no clock times")
}

internal fun uiTimingJson(r: UiTimingRecord): JSONObject = JSONObject().apply {
    fun timing(c: TimingCounts, countKey: String) = JSONObject().apply {
        put(countKey, c.count)
        put("overMs", JSONObject().apply { c.overMs.forEach { (edge, n) -> put(edge.toString(), n) } })
        put("longestMs", c.longestMs)
    }
    put("mainThread", timing(r.mainThread, "samples").apply { put("periodMs", MainThreadLag.PERIOD_MS) })
    put("frames", JSONObject().apply { r.frames.forEach { (tab, c) -> put(tab, timing(c, "frames")) } })
    put("mergeLockWait", timing(r.mergeLockWait, "merges"))
    r.bluetooth?.let {
        put("bluetooth", JSONObject().apply {
            put("notifications", it.notifications)
            put("slcanLines", it.lines)
            put("mostLinesInOneNotification", it.mostLinesInOne)
        })
    }
}

/** LOG LIMITS summary lines (#253): what this session's rolling / capped logs no longer hold. */
internal fun logLimitsText(l: DiagnosticLogger.LogLimits, knockDropped: Int, li: DiagnosticLogger.LinkIntegrity): List<String> = buildList {
    add("─── LOG LIMITS ────────────────────────────────────────────")
    if (l.decodeTraceDropped > 0) add("  ${l.decodeTraceDropped} older decode trace entries rolled off (per-ID totals stay exact)")
    if (l.eventsDropped > 0) add("  ${l.eventsDropped} older session event(s) rolled off: SESSION EVENTS below is not the whole session")
    if (l.fpsPointsDropped > 0) add("  ${l.fpsPointsDropped} older FPS sample(s) rolled off")
    if (l.probeSessionsDropped > 0) add("  ${l.probeSessionsDropped} older DID probe session(s) rolled off")
    if (l.inventoryFramesNotListed > 0) add("  ${l.inventoryFramesNotListed} frame(s) of IDs past the inventory limit: FRAME INVENTORY is not every ID")
    if (l.slcanOldestLinesDropped > 0) add("  SLCAN log size cap reached: the oldest ${l.slcanOldestLinesDropped} line(s) are not in the raw log, which starts at " +
        "${"%.3f".format(Locale.ROOT, l.slcanStartsAtMs.coerceAtLeast(0L) / 1000.0)} s")
    if (l.slcanLowSpaceLines > 0) add("  Phone storage was low: ${l.slcanLowSpaceLines} line(s) are not in the raw log")
    if (l.slcanHeldLinesDropped > 0) add("  ${l.slcanHeldLinesDropped} older request line(s) from before the first received frame are not in the raw log")
    if (l.slcanWriteFailed) add("  SLCAN log write failed: lines may be missing from the raw log")
    if (knockDropped > 0) add("  $knockDropped older unverified ignition sample(s) rolled off: drive_knock_session holds the newest only")
    if (l.eventLog.queueDropped > 0) add("  ${l.eventLog.queueDropped} event log line(s) dropped while its writer was behind: gaps in seq mark them")
    if (l.eventLog.capDropped > 0) add("  ${l.eventLog.capDropped} event log line(s) past the session's size limit are not in the event log")
    if (l.eventLog.writeFailed) add("  event log write failed: this session's event log stops early")
    if (size == 1) {
        val buffersHit = li.overlongLines + li.linesDropped + li.commandRepliesDropped + li.dtcFramesDropped > 0
        add(if (buffersHit) "  no log limit reached; lines were refused or dropped, see Buffers above" else "  no counted limit reached")
    }
    if (l.vinFramesMaskedPage > 0) add("  ${l.vinFramesMaskedPage} VIN-bearing frame(s) masked: data bytes read 00 in the raw log, ** in the inventory and trace")
    if (l.vinFramesMaskedContent > 0) add("  ${l.vinFramesMaskedContent} further frame(s) masked for holding ${DiagnosticLogger.VIN_RUN_MIN} or more consecutive VIN bytes: can be an unrelated frame")
    if (l.tpmsFramesMaskedPage > 0) add("  ${l.tpmsFramesMaskedPage} TPMS sensor-ID frame(s) masked: the ID bytes read 00 in the raw log, ** in the inventory and trace")
    if (l.tpmsFramesMaskedContent > 0) add("  ${l.tpmsFramesMaskedContent} further frame(s) masked for holding a known TPMS sensor ID: can be an unrelated frame")
    if (l.frames398Masked > 0) add("  ${l.frames398Masked} frame(s) of 0x398 masked: its last ${DiagnosticLogger.TEXT_398_BYTES} data bytes read 00 in the raw log, ** in the inventory (#527)")
}

internal fun logLimitsJson(l: DiagnosticLogger.LogLimits, knockDropped: Int): JSONObject = JSONObject().apply {
    put("decodeTraceDropped", l.decodeTraceDropped)
    put("eventsDropped", l.eventsDropped)
    put("fpsPointsDropped", l.fpsPointsDropped)
    put("probeSessionsDropped", l.probeSessionsDropped)
    put("inventoryFramesNotListed", l.inventoryFramesNotListed)
    // The line cap of earlier builds (later lines missing) is gone: its two keys stay, at that meaning, as false and 0
    put("slcanCapReached", false)
    put("slcanLinesDropped", 0)
    put("slcanWriteFailed", l.slcanWriteFailed)
    // #767, additive: what the compressed raw log does not hold
    put("slcanOldestLinesDropped", l.slcanOldestLinesDropped)                // dropped from its beginning at the size cap
    if (l.slcanOldestLinesDropped > 0) put("slcanStartsAtMs", l.slcanStartsAtMs.coerceAtLeast(0L))
    put("slcanLowStorageLines", l.slcanLowSpaceLines)                        // not written while phone storage was low
    put("slcanRequestLinesNotKept", l.slcanHeldLinesDropped)                 // older request lines from before the first frame
    put("vinFramesMaskedPage", l.vinFramesMaskedPage)
    put("vinFramesMaskedContent", l.vinFramesMaskedContent)
    put("tpmsFramesMaskedPage", l.tpmsFramesMaskedPage)        // #562, additive
    put("tpmsFramesMaskedContent", l.tpmsFramesMaskedContent)
    put("frames398Masked", l.frames398Masked)                  // #527, additive
    put("knockSessionDropped", knockDropped)
    put("eventLogQueueDropped", l.eventLog.queueDropped)       // #252, additive
    put("eventLogCapDropped", l.eventLog.capDropped)
    put("eventLogWriteFailed", l.eventLog.writeFailed)
}

internal fun linkIntegrityJson(li: DiagnosticLogger.LinkIntegrity, nrcUnattributed: Int): JSONObject = JSONObject().apply {
    put("writes", JSONObject().apply { li.writes.forEach { (k, v) -> put(k, v) } })
    put("framing", when (li.framingTimestamped) { null -> "undecided"; true -> "timestamped"; false -> "plain" })
    put("refusedFrameLines", li.refusedFrameLines)
    put("refusedOtherShape", li.refusedOtherShape)
    put("refusedShortFrames", li.refusedShortFrames)               // #551, additive
    put("refusedReplies", li.refusedReplies)
    put("nrcAttributed", li.nrcAttributed)
    put("nrcUnattributed", nrcUnattributed)
    put("overlongLines", li.overlongLines)
    put("linesDropped", li.linesDropped)
    put("commandRepliesDropped", li.commandRepliesDropped)
    put("dtcFramesDropped", li.dtcFramesDropped)
    put("isoTpRefused", li.isoTpRefused)
}

/** " (0x1B0 Ns ago, its 0x420 detail Ms ago)" — what a Sport / Track reading rests on (#252); "" before any report. */
internal fun modeProvenance(vs: VehicleState, nowMs: Long): String {
    val resolved = vs.fieldLastUpdateMs["driveMode"] ?: return ""
    val detail = vs.fieldLastUpdateMs[com.openrs.dash.can.CanDecoder.MODE_RESOLVED_DETAIL_TAG]
    return "  (0x1B0 ${(nowMs - resolved) / 1000} s ago" + (detail?.let { ", its 0x420 detail ${(nowMs - it) / 1000} s ago" } ?: "") + ")"
}

/** Tags whose age the detail JSON reports (rc.8 #253): the polled voltage and the drive-mode provenance (#223, #252). */
private val AGE_TAGS = listOf(
    "tirePressLF", "tirePressRF", "tirePressLR", "tirePressRR",
    "tireTempLF", "tireTempRF", "tireTempLR", "tireTempRR",
    "oilTempC", "ptuTempC", "coolantTempC",
    "intakeTempC", "ambientTempC", "chargeAirTempC", "manifoldChargeTempC",
    "ignCorrCyl1", "ignCorrCyl2", "ignCorrCyl3", "pcm03EfRaw",
    BoostRule.CAN_TAG, BoostRule.TIP_TAG, "tipDesiredKpa", MapF40b.TAG,
    "etcAngleActual", "etcAngleDesired", "wgdcDesired",
    "batteryVoltage", "driveMode", com.openrs.dash.can.CanDecoder.MODE_DETAIL_TAG,
    com.openrs.dash.can.CanDecoder.MODE_RESOLVED_DETAIL_TAG, com.openrs.dash.can.CanDecoder.MODE_RUN_PREV_TAG,
    com.openrs.dash.can.CanDecoder.MODE_RESOLVED_PAIR_TAG, com.openrs.dash.can.CanDecoder.ESC_FRAME_TAG, com.openrs.dash.can.CanDecoder.ESC_FRAME_PREV_TAG,
    com.openrs.dash.data.LaunchControl.TAG_420, com.openrs.dash.data.LaunchControl.TAG_225, "lcArmed", "lcRpmTarget", "assEnabled")   // #289

internal fun VehicleState.toJsonObject(nowMs: Long = System.currentTimeMillis()): JSONObject = JSONObject().apply {
    // Additive (rc.8 #253): ages at export time, never absolute times
    put("fieldAgesMs", JSONObject().apply {
        rpmAgeMs(nowMs)?.let {
            put("barometricPressure", it)
            put(CanDecoder.RPM_TAG, it)
        }
        speedAgeMs(nowMs)?.let { put(CanDecoder.SPEED_TAG, it) }
        AGE_TAGS.forEach { t -> fieldAgeMs(t, nowMs)?.let { put(t, it) } }
        // The current run's tag (#252): with the run's previous report and the resolved pair, what a confirmation rested on
        fieldLastUpdateMs.forEach { (t, at) -> if (t.startsWith(com.openrs.dash.can.CanDecoder.MODE_RUN_PREFIX)) put(t, nowMs - at) }
    })
    put("rpm", rpm)
    put("speedKph", speedKph)
    put("speedMph", speedKph * 0.621371)
    put("boostKpa", boostKpa)   // CAN 0x0F8 byte 5 + 101.325 (gauge, std-atm form) — a reading only if stamped "boostKpa"
    // Only once 0x0F8 was received: the 101.325 default would read as a measured 0
    if (fieldLastUpdateMs[com.openrs.dash.data.BoostRule.CAN_TAG] != null) put("boostCanGaugeKpa", boostKpa - 101.325)
    put("coolantTempC", coolantTempC)
    put("oilTempC", oilTempC)
    put("oilPtuMapping", com.openrs.dash.data.OilPtuMapping.CURRENT)   // this build's 0x0F8 decoder (#229)
    put("intakeTempC", intakeTempC)
    put("ambientTempC", ambientTempC)
    put("barometricPressure", barometricPressure) // retain the original last decode
    if (baroReceiptMs != null) put("baroCurrent", BoostRule.baroKpa(this@toJsonObject, nowMs) != null)
    put("throttlePct", throttlePct)
    put("accelPedalPct", accelPedalPct)
    put("torqueAtTrans", torqueAtTrans)
    put("lateralG", lateralG)
    put("longitudinalG", longitudinalG)
    put("steeringAngle", steeringAngle)
    put("yawRate", yawRate)
    put("brakePressure", brakePressure)
    put("wheelSpeedFL", wheelSpeedFL)
    put("wheelSpeedFR", wheelSpeedFR)
    put("wheelSpeedRL", wheelSpeedRL)
    put("wheelSpeedRR", wheelSpeedRR)
    put("driveMode", driveMode.label)
    put("escStatus", escStatus.label)
    put("escStatusDetail", escStatus.diagnostic)          // Ford name + raw value, or "not received" / "unrecognized (raw 3)"
    put("gear", gear)
    put("gearDisplay", gearDisplay)
    put("batteryVoltage", batteryVoltage)
    put("fuelLevelPct", fuelLevelPct)
    put("tirePressLF", tirePressLF)
    put("tirePressRF", tirePressRF)
    put("tirePressLR", tirePressLR)
    put("tirePressRR", tirePressRR)
    put("awdLeftTorque", awdLeftTorque)
    put("awdRightTorque", awdRightTorque)
    // awdMaxTorque: retired (no DBC signal in 0x2C0, #226) — omitted, never exported as a measured 0
    put("rduTempC", rduTempC)
    put("ptuTempC", ptuTempC)
    put("calcLoad", calcLoad)
    put("timingAdvance", timingAdvance)
    put("shortFuelTrim", shortFuelTrim)
    put("longFuelTrim", longFuelTrim)
    put("afrActual", afrActual)
    put("afrDesired", afrDesired)
    put("lambdaActual", lambdaActual)
    put("etcAngleActual", etcAngleActual)
    put("etcAngleDesired", etcAngleDesired)
    put("wgdcDesired", wgdcDesired)
    // #824: legacy research values. Check fieldAgesMs for reception, including a measured zero.
    put("ignCorrCyl1", ignCorrCyl1)
    put("ignCorrCyl2", ignCorrCyl2)
    put("ignCorrCyl3", ignCorrCyl3)
    if (pcm03EfRaw >= 0) put("pcm03EfRaw", pcm03EfRaw.toInt())   // #222: absent until received
    put("sparkAdvance", sparkAdvance)
    put("commandedAfr", commandedAfr)
    put("o2Voltage", o2Voltage)
    put("afrSensor1", afrSensor1)
    put("fuelRailPressureKpa", fuelRailPressure)
    put("octaneAdjustRatio", octaneAdjustRatio)
    put("chargeAirTempC", chargeAirTempC)
    if ("manifoldChargeTempC" in fieldLastUpdateMs && manifoldChargeTempC > -90)
        put("manifoldChargeTempC", manifoldChargeTempC) // #270 IAT2, separate from the legacy cooler field
    put("catalyticTempC", catalyticTempC)
    put("tipActualKpa", tipActualKpa)
    put("tipDesiredKpa", tipDesiredKpa)
    put("vctIntakeAngle", vctIntakeAngle)
    put("vctExhaustAngle", vctExhaustAngle)
    put("oilLifePct", oilLifePct)
    put("hpFuelRailPsi", hpFuelRailPsi)
    put("odometerKm", odometerKm)
    put("batterySoc", batterySoc)
    put("batteryTempC", batteryTempC)
    put("cabinTempC", cabinTempC)
    put("rduEnabled", rduEnabled ?: JSONObject.NULL)
    put("pdcEnabled", pdcEnabled ?: JSONObject.NULL)
    put("fengEnabled", fengEnabled ?: JSONObject.NULL)
    put("lcArmed", lcArmed ?: JSONObject.NULL)
    put("lcRpmTarget", lcRpmTarget)
    put("assEnabled", assEnabled ?: JSONObject.NULL)
    // #289, additive: the launch-control sources and their status ("on" / "off" / "stale" / "not received"); lcArmed /
    // lcRpmTarget / assEnabled above are the 0x731 probe's raw values (undocumented DIDs), kept for older readers
    put("launchControl", JSONObject().apply {
        val lc = com.openrs.dash.data.LaunchControl
        put("status420", lc.status420(this@toJsonObject, nowMs).text)
        put("label420", lc.LABEL_420)
        put("status225", lc.status225(this@toJsonObject, nowMs).text)
        put("label225", lc.LABEL_225)
        put("lcProbeSource", lc.PROBE_SOURCE)
    })
    // #207: session boost peaks per measurement (gauge kPa); VehicleState has no boost peak (#199 removed the unused field)
    com.openrs.dash.data.BoostSession.peakKpa(com.openrs.dash.data.BoostSource.MANIFOLD)?.let { put("boostPeakGaugeKpa", it) }
    com.openrs.dash.data.BoostSession.peakKpa(com.openrs.dash.data.BoostSource.CAN_0F8)?.let { put("boostPeakCanGaugeKpa", it) }
    com.openrs.dash.data.BoostSession.peakKpa(com.openrs.dash.data.BoostSource.TIP_033E)?.let { put("boostPeakTipGaugeKpa", it) }
    put("peakRpm", session.peakRpm)
    put("peakLateralG", session.peakLateralG)
    put("peakLongitudinalG", session.peakLongitudinalG)
    put("eBrake", eBrake)
    put("reverseStatus", reverseStatus)
    put("framesPerSecond", framesPerSecond)
    put("isConnected", isConnected)
    put("dataMode", "CAN")
}
