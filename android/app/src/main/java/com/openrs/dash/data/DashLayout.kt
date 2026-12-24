package com.openrs.dash.data

import com.openrs.dash.ui.TempAvail
import com.openrs.dash.ui.UserPrefs
import com.openrs.dash.ui.tempAvail
import com.openrs.dash.ui.units.mixtureFromAfr
import com.openrs.dash.ui.units.temp
import com.openrs.dash.ui.units.torque

/**
 * Custom dashboard layout — user-configurable gauge grid.
 * Persisted as JSON in SharedPreferences via AppSettings.
 */
data class DashCell(
    val fieldKey: String,       // VehicleState field name, e.g., "rpm", "boostKpa", "oilTempC"
    val displayType: String,    // "number", "bar", "hero"
    val label: String           // User-facing label, e.g., "RPM", "BOOST", "OIL TEMP"
)

data class DashLayout(
    val name: String = "Custom",
    val cells: List<DashCell> = emptyList()
)

/** All VehicleState fields available for the custom dashboard builder. */
val AVAILABLE_FIELDS = listOf(
    DashCell("rpm", "hero", "RPM"),
    DashCell("boostKpa", "hero", "BOOST"),   // the live gauge, shown as BOOST (ui.dashCellLabel)
    DashCell("speedKph", "hero", "SPEED"),
    DashCell("oilTempC", "number", "OIL TEMP"),
    DashCell("coolantTempC", "number", "COOLANT"),
    DashCell("throttlePct", "bar", "THROTTLE"),
    DashCell("brakePressure", "bar", "BRAKE"),
    DashCell("fuelLevelPct", "bar", "FUEL"),
    DashCell("batteryVoltage", "number", "CHG"),   // PCM 0x0304, the charging target (#365); ui.dashCellLabel names saved cells too
    DashCell("rduTempC", "number", "RDU TEMP"),
    DashCell("ptuTempC", "number", "PTU TEMP"),
    DashCell("intakeTempC", "number", "INTAKE"),
    DashCell("ambientTempC", "number", "AMBIENT"),
    DashCell("lateralG", "number", "LAT G"),
    DashCell("longitudinalG", "number", "LON G"),
    DashCell("afrActual", "number", "AFR"),
    DashCell("shortFuelTrim", "number", "SHORT FT"),
    DashCell("longFuelTrim", "number", "LONG FT"),
    DashCell("oilLifePct", "number", "OIL LIFE"),
    DashCell("torqueAtTrans", "number", "TORQUE"),
    DashCell("manifoldChargeTempC", "number", "IAT2 TRIAL"),
    DashCell("chargeAirTempC", "number", "CHARGE AIR"),
    DashCell("steeringAngle", "number", "STEER"),
    DashCell("yawRate", "number", "YAW RATE"),
    DashCell("wgdcDesired", "bar", "WGDC"),
    DashCell("tipActualKpa", "number", "TIP ACTUAL"),
    DashCell("tipDesiredKpa", "number", "TIP DESIRED")
)

private val fieldIndex = AVAILABLE_FIELDS.associateBy { it.fieldKey }

/**
 * Readings withdrawn from the picker but still in saved layouts: the cell stays (a user's configuration is never
 * deleted) and reads "— —" with this explanation.
 */
val WITHDRAWN_FIELDS: Map<String, String> = mapOf(
    "rearTorquePct" to "WITHDRAWN · rear ÷ engine torque isn't a physical split (#226)",
    "ignCorrCyl1" to "WITHDRAWN · knock signal unverified (#824)",
    "ignCorrCyl2" to "WITHDRAWN · knock signal unverified (#824)",
    "ignCorrCyl3" to "WITHDRAWN · knock signal unverified (#824)",
    "ignCorrCyl4" to "WITHDRAWN · PCM 0x03EF is not identified as cylinder-4 knock (#222)",
)

/** Look up the default DashCell definition for a field key. */
fun defaultCellFor(key: String): DashCell? = fieldIndex[key]

/**
 * Extract a display-formatted value and raw numeric value from VehicleState for a given cell.
 * Temperature fields respect the user's unit preference; boost/speed respect their units too.
 */
fun resolveValue(vs: VehicleState, prefs: UserPrefs, cell: DashCell, nowMs: Long = System.currentTimeMillis()): Pair<String, Double> {
    // PCM-polled fields show only while current (#217): a held reading is "— —", never a value that looks live
    fun polled(tag: String, value: Double, fmt: (Double) -> String): Pair<String, Double> =
        if (PolledFreshness.isFresh(vs, tag, nowMs)) fmt(value) to value else "\u2014 \u2014" to 0.0
    fun temperature(value: Double) =
        if (vs.tempAvail(value, cell.fieldKey, nowMs) == TempAvail.AVAILABLE) tempOrPlaceholder(value, prefs)
        else "— —" to 0.0
    return when (cell.fieldKey) {
        "rpm" -> PointGap.liveRpm(vs, nowMs)?.let { "%.0f".format(it) to it } ?: ("— —" to 0.0)
        // Live manifold boost (#207). TIP has its own cells below.
        "boostKpa" -> BoostSession.gauge(vs, nowMs).gaugeKpa
            ?.let { g -> prefs.displayGauge(g).first to g + BoostReading.STD_ATM_KPA } ?: ("\u2014 \u2014" to 0.0)
        "speedKph" -> PointGap.liveSpeed(vs, nowMs)?.let { prefs.displaySpeed(it) to it } ?: ("— —" to 0.0)
        "oilTempC" -> temperature(vs.oilTempC)
        "coolantTempC" -> temperature(vs.coolantTempC)
        "intakeTempC" -> temperature(vs.intakeTempC)
        "ambientTempC" -> temperature(vs.ambientTempC)
        "rduTempC" -> temperature(vs.rduTempC)
        "ptuTempC" -> temperature(vs.ptuTempC)
        "manifoldChargeTempC" -> temperature(vs.manifoldChargeTempC)
        "chargeAirTempC" -> temperature(vs.chargeAirTempC)
        "throttlePct" -> PointGap.liveThrottle(vs, nowMs)?.let { "%.0f%%".format(it) to it } ?: ("— —" to 0.0)
        "brakePressure" -> PointGap.liveBrake(vs, nowMs)?.let {
            "%.0f".format(it.coerceIn(0.0, 100.0)) to it
        } ?: ("— —" to 0.0)
        "fuelLevelPct" -> PointGap.liveFuel(vs, nowMs)?.let { "%.0f%%".format(it) to it } ?: ("— —" to 0.0)
        "batteryVoltage" -> {
            // 2 decimals so variation is visible — a voltage that sits at
            // 14.9X vs 15.00 tells you the alternator is still modulating.
            // Polled (PCM 0x0304): shown only while current, like the other polled cells (#217, #223), and only a reply
            // received with the engine running, while it runs: with it off 0x0304 is the charging target's fixed floor (#365)
            if (ChargeTarget.showable(vs) && PointGap.liveRpm(vs, nowMs) != null)
                polled(ChargeTarget.TAG, vs.batteryVoltage) { "%.2fV".format(it) }
            else "\u2014 \u2014" to 0.0
        }
        "lateralG" -> "%.2f".format(vs.lateralG) to vs.lateralG
        "longitudinalG" -> "%.2f".format(vs.longitudinalG) to vs.longitudinalG
        "ignCorrCyl1", "ignCorrCyl2", "ignCorrCyl3", "ignCorrCyl4" -> "\u2014 \u2014" to 0.0            // withdrawn (#222) — see WITHDRAWN_FIELDS
        "afrActual" -> {
            if (vs.afrActual >= 0 && PolledFreshness.isLive(vs, cell.fieldKey, nowMs)) prefs.mixtureFromAfr(vs.afrActual).text to vs.afrActual
            else "\u2014 \u2014" to 0.0
        }
        "shortFuelTrim" -> polled("shortFuelTrim", vs.shortFuelTrim) { "%.1f%%".format(it) }
        "longFuelTrim" -> polled("longFuelTrim", vs.longFuelTrim) { "%.1f%%".format(it) }
        "oilLifePct" -> {
            if (vs.oilLifePct >= 0 && PolledFreshness.isLive(vs, cell.fieldKey, nowMs)) "%.0f%%".format(vs.oilLifePct) to vs.oilLifePct
            else "\u2014 \u2014" to 0.0
        }
        "rearTorquePct" -> "\u2014 \u2014" to 0.0          // withdrawn (#226) — see WITHDRAWN_FIELDS
        "torqueAtTrans" -> prefs.torque(vs.torqueAtTrans).text to vs.torqueAtTrans
        "steeringAngle" -> "%.1f\u00B0".format(vs.steeringAngle) to vs.steeringAngle
        "yawRate" -> "%.1f".format(vs.yawRate) to vs.yawRate
        "wgdcDesired" -> polled("wgdcDesired", vs.wgdcDesired) { dutyLabel(it) }
        // Same reference as POWER (#207): against current baro in the boost unit, absolute pressure
        // (labelled) only when baro isn't known — never a bare absolute number next to gauge readings
        "tipActualKpa" -> polled("tipActualKpa", vs.tipActualKpa) { com.openrs.dash.ui.tipText(vs, prefs, it, nowMs) }
        "tipDesiredKpa" -> polled("tipDesiredKpa", vs.tipDesiredKpa) { com.openrs.dash.ui.tipText(vs, prefs, it, nowMs) }
        else -> "\u2014" to 0.0
    }
}

/** Helper: format a temperature field, showing placeholder if sentinel (-99). */
private fun tempOrPlaceholder(tempC: Double, prefs: UserPrefs): Pair<String, Double> {
    return if (tempC > -90) {
        prefs.temp(tempC) to tempC
    } else {
        "\u2014 \u2014" to 0.0
    }
}

/**
 * Returns a normalized 0..1 fraction for bar-type display.
 * Each field has a sensible max scale for visual representation.
 */
fun barFraction(cell: DashCell, rawValue: Double): Float {
    val max = when (cell.fieldKey) {
        "throttlePct" -> 100.0
        "brakePressure" -> 100.0
        "fuelLevelPct" -> 100.0
        "wgdcDesired" -> 100.0
        "rpm" -> 7000.0
        "boostKpa" -> 280.0   // ~26 PSI gauge
        "speedKph" -> 260.0
        else -> 100.0
    }
    return (rawValue / max).coerceIn(0.0, 1.0).toFloat()
}
