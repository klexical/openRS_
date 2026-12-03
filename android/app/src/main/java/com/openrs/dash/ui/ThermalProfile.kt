package com.openrs.dash.ui

import com.openrs.dash.ui.units.UnitText
import com.openrs.dash.data.DriveThermalSensor
import com.openrs.dash.data.DriveThermalTracker
import com.openrs.dash.data.VehicleState
import com.openrs.dash.data.TempLimits
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * One thermal profile: the warm-up minimums and warning / critical limits THERMAL, DRIVE, readiness
 * and the recorder's readiness marker use (canonical °C). STREET / TRACK / RACE are the built-in
 * openRS_ defaults, not manufacturer limits: the warning / critical values are unchanged since rc.6 and
 * wait for warm-weather and hard-driving recordings (#804); the warm-up minimums come from recorded
 * drives (#803). CUSTOM is a user copy of one of them, edited in Settings → THERMAL.
 *
 * Intake has limits only (no warm-up); the AWD clutch limits are the same in every built-in.
 */
data class ThermalProfile(
    val oilMinC: Double, val oilWarnC: Double, val oilCritC: Double,
    val coolMinC: Double, val coolWarnC: Double, val coolCritC: Double,
    val ptuMinC: Double, val ptuWarnC: Double, val ptuCritC: Double,
    /**
     * RDU and AWD clutch warm-up minimums are optional (#803): null = none, and that reading never holds the
     * verdict on DRIVETRAIN WARMING (its limits and its freshness rule still apply). No built-in sets one:
     * the RDU settles 31 to 39 °C above the outside air on the recorded drives, so a fixed minimum is never
     * reached in a cold town drive.
     */
    val rduMinC: Double?, val rduWarnC: Double, val rduCritC: Double,
    val clutchMinC: Double?, val clutchWarnC: Double, val clutchCritC: Double,
    val intakeWarnC: Double, val intakeCritC: Double,
    /**
     * Optional warning / critical limits for the readings no built-in judges ([ExtraTemp]). A reading without an entry
     * has no limit: it reads in plain ink and says "NO LIMIT SET" (owner, #781). No built-in sets any: openRS_ has no
     * sourced value for them yet; data-based defaults come once exports cover warm weather and hard driving.
     */
    val extra: Map<ExtraTemp, TempLimits> = emptyMap(),
) {
    fun toJson(base: String): String = JSONObject().apply {
        put("base", base)
        FIELDS.forEach { f -> put(f.key, f.get(this@ThermalProfile)) }
        // Written even when unset, so a profile with no minimum reads back as that and never as an incomplete one
        OPTIONAL_MINS.forEach { f -> put(f.key, f.get(this@ThermalProfile) ?: JSONObject.NULL) }
        if (extra.isNotEmpty()) put(EXTRA_KEY, JSONObject().apply {
            extra.forEach { (t, l) -> put(t.key, JSONObject().put("warnC", l.warnC).put("critC", l.critC)) }
        })
    }.toString()

    /** The limits for [t], or null when none is set. */
    fun limitsFor(t: ExtraTemp): TempLimits? = extra[t]

    companion object {
        // Warm-up minimums, the same in every built-in (owner decision from recorded drives, #803; they were
        // 80 / 85 / 40 / 30 / 25 °C). Coolant regulates between 80 and 89 °C once warm, so 85 kept dropping a
        // warm car out of TEMPS READY; warm oil settles at 80 to 83 °C in a winter town drive, on the old 80.
        private const val OIL_MIN = 70.0; private const val COOL_MIN = 70.0; private const val PTU_MIN = 40.0
        private val RDU_MIN: Double? = null; private val CLUTCH_MIN: Double? = null

        val STREET = ThermalProfile(
            OIL_MIN, 120.0, 130.0, COOL_MIN, 105.0, 115.0, PTU_MIN, 95.0, 110.0, RDU_MIN, 90.0, 100.0,
            CLUTCH_MIN, CLUTCH_WARN_C, CLUTCH_CRIT_C, 65.0, 80.0)
        val TRACK = ThermalProfile(
            OIL_MIN, 110.0, 120.0, COOL_MIN, 100.0, 110.0, PTU_MIN, 85.0, 100.0, RDU_MIN, 80.0, 95.0,
            CLUTCH_MIN, CLUTCH_WARN_C, CLUTCH_CRIT_C, 55.0, 65.0)
        val RACE = ThermalProfile(
            OIL_MIN, 100.0, 110.0, COOL_MIN, 95.0, 105.0, PTU_MIN, 75.0, 90.0, RDU_MIN, 70.0, 85.0,
            CLUTCH_MIN, CLUTCH_WARN_C, CLUTCH_CRIT_C, 45.0, 55.0)

        private const val EXTRA_KEY = "extra"

        fun builtIn(id: String): ThermalProfile = when (id) { "race" -> RACE; "track" -> TRACK; else -> STREET }

        /** Saved custom profile + the built-in it was copied from; null when absent or unreadable. */
        fun fromJson(json: String?): Pair<ThermalProfile, String>? {
            if (json.isNullOrBlank()) return null
            return try {
                val o = JSONObject(json)
                val base = o.optString("base", "street")
                var p = builtIn(base)
                for (f in FIELDS) {
                    if (!o.has(f.key)) return null
                    p = f.set(p, o.getDouble(f.key))
                }
                // A profile saved before #803 holds a number here and keeps it: a saved value is never changed on load
                for (f in OPTIONAL_MINS) {
                    if (!o.has(f.key)) return null
                    p = f.set(p, if (o.isNull(f.key)) null else o.getDouble(f.key))
                }
                // Optional (profiles saved before #781 have none); an unreadable entry is dropped, never guessed
                val ex = o.optJSONObject(EXTRA_KEY)
                val extra = ExtraTemp.entries.mapNotNull { t ->
                    val l = ex?.optJSONObject(t.key) ?: return@mapNotNull null
                    val w = l.optDouble("warnC"); val c = l.optDouble("critC")
                    if (w.isFinite() && c.isFinite() && c > w) t to TempLimits(w, c) else null
                }.toMap()
                p.copy(extra = extra) to base
            } catch (_: Exception) { null }
        }

        /** Every editable value that is always set, in editor order; the optional ones are [OPTIONAL_MINS]. */
        val FIELDS: List<ThermalField> = listOf(
            ThermalField("oilMinC", ThermalRow.OIL, ThermalKind.MIN, { it.oilMinC }) { p, v -> p.copy(oilMinC = v) },
            ThermalField("oilWarnC", ThermalRow.OIL, ThermalKind.WARN, { it.oilWarnC }) { p, v -> p.copy(oilWarnC = v) },
            ThermalField("oilCritC", ThermalRow.OIL, ThermalKind.CRIT, { it.oilCritC }) { p, v -> p.copy(oilCritC = v) },
            ThermalField("coolMinC", ThermalRow.COOLANT, ThermalKind.MIN, { it.coolMinC }) { p, v -> p.copy(coolMinC = v) },
            ThermalField("coolWarnC", ThermalRow.COOLANT, ThermalKind.WARN, { it.coolWarnC }) { p, v -> p.copy(coolWarnC = v) },
            ThermalField("coolCritC", ThermalRow.COOLANT, ThermalKind.CRIT, { it.coolCritC }) { p, v -> p.copy(coolCritC = v) },
            ThermalField("ptuMinC", ThermalRow.PTU, ThermalKind.MIN, { it.ptuMinC }) { p, v -> p.copy(ptuMinC = v) },
            ThermalField("ptuWarnC", ThermalRow.PTU, ThermalKind.WARN, { it.ptuWarnC }) { p, v -> p.copy(ptuWarnC = v) },
            ThermalField("ptuCritC", ThermalRow.PTU, ThermalKind.CRIT, { it.ptuCritC }) { p, v -> p.copy(ptuCritC = v) },
            ThermalField("rduWarnC", ThermalRow.RDU, ThermalKind.WARN, { it.rduWarnC }) { p, v -> p.copy(rduWarnC = v) },
            ThermalField("rduCritC", ThermalRow.RDU, ThermalKind.CRIT, { it.rduCritC }) { p, v -> p.copy(rduCritC = v) },
            ThermalField("clutchWarnC", ThermalRow.CLUTCH, ThermalKind.WARN, { it.clutchWarnC }) { p, v -> p.copy(clutchWarnC = v) },
            ThermalField("clutchCritC", ThermalRow.CLUTCH, ThermalKind.CRIT, { it.clutchCritC }) { p, v -> p.copy(clutchCritC = v) },
            ThermalField("intakeWarnC", ThermalRow.INTAKE, ThermalKind.WARN, { it.intakeWarnC }) { p, v -> p.copy(intakeWarnC = v) },
            ThermalField("intakeCritC", ThermalRow.INTAKE, ThermalKind.CRIT, { it.intakeCritC }) { p, v -> p.copy(intakeCritC = v) },
        )

        /** The warm-up minimums a profile may leave unset (#803); they sit in the editor's Warm-up column of their row. */
        val OPTIONAL_MINS: List<OptionalMinField> = listOf(
            OptionalMinField("rduMinC", ThermalRow.RDU, { it.rduMinC }) { p, v -> p.copy(rduMinC = v) },
            OptionalMinField("clutchMinC", ThermalRow.CLUTCH, { it.clutchMinC }) { p, v -> p.copy(clutchMinC = v) },
        )
    }
}

/**
 * One recorder sample into the drive's thermal record: the effective profile (Custom when saved, as readiness uses it)
 * and only readings that are current under the shared freshness rule ([tempAvail]) — a stale value is not carried into
 * a new, stricter profile segment, while one still fresh counts at once (no extra poll needed).
 */
fun DriveThermalTracker.sample(vs: VehicleState, prefs: UserPrefs, now: Long) {
    val limits = ThermalLimits.from(prefs)
    fun fresh(v: Double, tag: String) = if (vs.tempAvail(v, tag, now) == TempAvail.AVAILABLE) v else -99.0
    sample(now, limits.preset, limits.profile.driveLimits(), mapOf(
        DriveThermalSensor.OIL to fresh(vs.oilTempC, "oilTempC"),
        DriveThermalSensor.COOLANT to fresh(vs.coolantTempC, "coolantTempC"),
        DriveThermalSensor.PTU to fresh(vs.ptuTempC, "ptuTempC"),
        DriveThermalSensor.RDU to fresh(vs.rduTempC, "rduTempC")))
}

/** The limits a recorded drive is judged against (saved with it — see DriveThermalRecord). */
fun ThermalProfile.driveLimits(): Map<DriveThermalSensor, TempLimits> = mapOf(
    DriveThermalSensor.OIL to TempLimits(oilWarnC, oilCritC),
    DriveThermalSensor.COOLANT to TempLimits(coolWarnC, coolCritC),
    DriveThermalSensor.PTU to TempLimits(ptuWarnC, ptuCritC),
    DriveThermalSensor.RDU to TempLimits(rduWarnC, rduCritC),
)

/**
 * Editor rows. [minC]..[maxC] is what the signal's decoder can report (byte − offset, so a limit
 * outside it could never be reached) — a reporting range, not a judgement of a safe value.
 */
enum class ThermalRow(val label: String, val minC: Double, val maxC: Double) {
    OIL("Oil", -60.0, 195.0),          // 0x0F8 byte7 − 60 (#229; was byte1's −50..205 — saved limits are never changed)
    COOLANT("Coolant", -60.0, 963.0),  // 0x2F0 10-bit − 60
    PTU("PTU", -50.0, 205.0),          // 0x0F8 byte1 − 50 (#229)
    RDU("RDU", -40.0, 215.0),          // 0x1E8A byte − 40
    CLUTCH("AWD clutches", -40.0, 215.0), // 0x1E8B / 0x1E8C byte − 40
    INTAKE("Intake air", -127.0, 128.75), // 0x2F0 10-bit × 0.25 − 127
}

/**
 * Readings whose limits are optional and set only in a Custom profile (#781). [minC]..[maxC] is the decoder's
 * reporting range, as for [ThermalRow]: a reporting range, not a judgement of a safe value.
 */
enum class ExtraTemp(val key: String, val label: String, val minC: Double, val maxC: Double) {
    TYRE("tyre", "Tyre air", -39.0, 120.0),           // BCM 0x280B TPMS: byte − 40, raw 0 and above 120 °C refused
    CABIN("cabin", "Cabin", -45.0, 238.3),            // BCM DD04: byte × 10 / 9 − 45
    AMBIENT("ambient", "Ambient", -40.0, 55.0),       // 0x1A4 byte4 × 0.25; above 55 °C is rejected (#185)
    BATTERY("battery", "Battery", -40.0, 215.0),      // BCM 4029: byte − 40
    CHARGE_AIR("chargeAir", "Charge air", -512.0, 511.98), // PCM 0461: signed 16-bit / 64
    CATALYTIC("catalytic", "Catalytic", -40.0, 6513.5),   // PCM F43C: 16-bit / 10 − 40
    TRANS_OIL("transOil", "Trans oil", -40.0, 215.0), // AWD 1E80: byte − 40
}

enum class ThermalKind(val label: String) { MIN("Warm-up"), WARN("Warning"), CRIT("Critical") }

class ThermalField(
    val key: String, val row: ThermalRow, val kind: ThermalKind,
    val get: (ThermalProfile) -> Double, val set: (ThermalProfile, Double) -> ThermalProfile,
)

/** A warm-up minimum that may be unset (null = none). */
class OptionalMinField(
    val key: String, val row: ThermalRow,
    val get: (ThermalProfile) -> Double?, val set: (ThermalProfile, Double?) -> ThermalProfile,
)

// ── Units without drift ─────────────────────────────────────────────────────

fun cToUnit(c: Double, unit: String): Double = if (unit == "C") c else c * 9.0 / 5.0 + 32.0
fun unitToC(x: Double, unit: String): Double = if (unit == "C") x else (x - 32.0) * 5.0 / 9.0

/** Editor text for a °C value: whole numbers stay whole, otherwise one decimal (121.11 °C → "250" °F). */
fun thermalEditText(c: Double, unit: String): String {
    val x = cToUnit(c, unit)
    val r1 = (x * 10).roundToLong() / 10.0
    return if (abs(r1 - Math.round(r1)) < 1e-9) Math.round(r1).toString() else "%.1f".format(java.util.Locale.US, r1)
}

/** Parses editor text in [unit] ("," accepted as decimal mark); null when it isn't a number. */
fun parseThermalInput(text: String, unit: String): Double? =
    text.trim().replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() }?.let { unitToC(it, unit) }

/**
 * An editor cell: keeps the exact stored °C until the text is actually changed, so opening,
 * switching units and saving never rounds a value (no conversion drift).
 */
data class ThermalCell(val valueC: Double, val text: String, val unit: String) {
    val edited: Boolean get() = text != thermalEditText(valueC, unit)
    /** The °C this cell would save: the untouched stored value, or the parsed edit (null = not a number). */
    val resolvedC: Double? get() = if (!edited) valueC else parseThermalInput(text, unit)
    fun withUnit(newUnit: String): ThermalCell {
        val c = resolvedC ?: return copy(unit = newUnit)   // keep unparseable text for the user to fix
        return ThermalCell(c, thermalEditText(c, newUnit), newUnit)
    }
    companion object {
        fun of(c: Double, unit: String) = ThermalCell(c, thermalEditText(c, unit), unit)
    }
}

/**
 * Validation for a custom profile (°C). Ordering: warm-up < warning < critical. Separation keeps
 * the existing recovery margins meaningful: critical − warning > [HEAT_MARGIN_C] (2 °C) so a reading
 * can step down from critical while still above warning, and warning − warm-up > [HEAT_MARGIN_C] +
 * [WARM_MARGIN_C] (3 °C) so recovering below warning − 2 °C can coexist with "warm" (≥ minimum + 1 °C).
 * Values must be inside what the sensor can report. Returns field key → message ("" key = general).
 * The optional warm-up minimums are checked by [validateOptionalMins].
 */
fun validateThermalProfile(cells: Map<String, Double?>, unit: String): Map<String, String> {
    val errors = linkedMapOf<String, String>()
    val deg = if (unit == "C") UnitText.DEG_C else UnitText.DEG_F
    fun d(dc: Double) = if (unit == "C") "%.0f".format(dc) + deg else "%.1f".format(dc * 9.0 / 5.0) + deg
    fun t(c: Double) = thermalEditText(c, unit) + deg
    for (f in ThermalProfile.FIELDS) {
        val v = cells[f.key]
        if (v == null) { errors[f.key] = "enter a number"; continue }
        if (v < f.row.minC || v > f.row.maxC) errors[f.key] = "outside what the sensor can report (${t(f.row.minC)} to ${t(f.row.maxC)})"
    }
    for (row in ThermalRow.entries) {
        val fs = ThermalProfile.FIELDS.filter { it.row == row }.associateBy { it.kind }
        val min = fs[ThermalKind.MIN]?.let { cells[it.key] }
        val warn = fs[ThermalKind.WARN]?.let { cells[it.key] }
        val crit = fs[ThermalKind.CRIT]?.let { cells[it.key] }
        val warnKey = fs.getValue(ThermalKind.WARN).key
        val critKey = fs.getValue(ThermalKind.CRIT).key
        if (warn != null && crit != null && critKey !in errors && crit - warn <= HEAT_MARGIN_C)
            errors[critKey] = "must be more than ${d(HEAT_MARGIN_C)} above warning"
        if (min != null && warn != null && warnKey !in errors && warn - min <= HEAT_MARGIN_C + WARM_MARGIN_C)
            errors[warnKey] = "must be more than ${d(HEAT_MARGIN_C + WARM_MARGIN_C)} above warm-up"
    }
    return errors
}

// ── Optional limits (#781) and optional warm-up minimums (#803) ─────────────

val ExtraTemp.warnKey: String get() = "${key}WarnC"
val ExtraTemp.critKey: String get() = "${key}CritC"

/** An editor cell for an optional limit: empty text = no limit. Keeps the exact stored °C until edited, as [ThermalCell]. */
data class OptionalLimitCell(val valueC: Double?, val text: String, val unit: String) {
    val blank: Boolean get() = text.isBlank()
    val edited: Boolean get() = text != (valueC?.let { thermalEditText(it, unit) } ?: "")
    /** The °C this cell would save; null when empty or not a number ([blank] tells them apart). */
    val resolvedC: Double? get() = if (!edited) valueC else parseThermalInput(text, unit)
    fun withUnit(newUnit: String): OptionalLimitCell {
        if (blank) return OptionalLimitCell(null, "", newUnit)
        val c = resolvedC ?: return copy(unit = newUnit)   // keep unparseable text for the user to fix
        return of(c, newUnit)
    }
    companion object {
        fun of(c: Double?, unit: String) = OptionalLimitCell(c, c?.let { thermalEditText(it, unit) } ?: "", unit)
    }
}

/** Editor cells for [p]'s optional limits, two per [ExtraTemp] (empty where none is set). */
fun extraLimitCells(p: ThermalProfile, unit: String): Map<String, OptionalLimitCell> =
    ExtraTemp.entries.flatMap { t ->
        val l = p.limitsFor(t)
        listOf(t.warnKey to OptionalLimitCell.of(l?.warnC, unit), t.critKey to OptionalLimitCell.of(l?.critC, unit))
    }.toMap()

/**
 * Validation for the optional limits (°C): both empty (no limit) or both set, inside what the sensor can report,
 * critical above warning. Returns field key → message.
 */
fun validateExtraLimits(cells: Map<String, OptionalLimitCell>, unit: String): Map<String, String> {
    val errors = linkedMapOf<String, String>()
    val deg = if (unit == "C") UnitText.DEG_C else UnitText.DEG_F
    fun t(c: Double) = thermalEditText(c, unit) + deg
    for (x in ExtraTemp.entries) {
        val w = cells[x.warnKey] ?: OptionalLimitCell(null, "", unit)
        val c = cells[x.critKey] ?: OptionalLimitCell(null, "", unit)
        if (w.blank && c.blank) continue
        for ((key, cell) in listOf(x.warnKey to w, x.critKey to c)) {
            val v = cell.resolvedC
            when {
                cell.blank -> errors[key] = "enter both limits, or leave both empty for no limit"
                v == null -> errors[key] = "enter a number"
                v < x.minC || v > x.maxC -> errors[key] = "outside what the sensor can report (${t(x.minC)} to ${t(x.maxC)})"
            }
        }
        val wv = w.resolvedC; val cv = c.resolvedC
        if (wv != null && cv != null && x.warnKey !in errors && x.critKey !in errors && cv <= wv)
            errors[x.critKey] = "must be above warning"
    }
    return errors
}

/** The optional limits from validated cells (callers check [validateExtraLimits] first); empty pairs are no limit. */
fun extraLimitsFrom(cells: Map<String, OptionalLimitCell>): Map<ExtraTemp, TempLimits> =
    ExtraTemp.entries.mapNotNull { x ->
        val w = cells[x.warnKey]?.resolvedC ?: return@mapNotNull null
        val c = cells[x.critKey]?.resolvedC ?: return@mapNotNull null
        x to TempLimits(w, c)
    }.toMap()

/** Editor cells for [p]'s optional warm-up minimums (empty where none is set). */
fun optionalMinCells(p: ThermalProfile, unit: String): Map<String, OptionalLimitCell> =
    ThermalProfile.OPTIONAL_MINS.associate { it.key to OptionalLimitCell.of(it.get(p), unit) }

/**
 * Validation for the optional warm-up minimums (°C): empty = none. A set one is inside what the sensor can report and
 * more than [HEAT_MARGIN_C] + [WARM_MARGIN_C] (3 °C) under its row's warning, as [validateThermalProfile] asks of the
 * other minimums. [values] holds the profile's other cells (for the warning). Returns field key → message.
 */
fun validateOptionalMins(mins: Map<String, OptionalLimitCell>, values: Map<String, Double?>, unit: String): Map<String, String> {
    val errors = linkedMapOf<String, String>()
    val deg = if (unit == "C") UnitText.DEG_C else UnitText.DEG_F
    fun d(dc: Double) = if (unit == "C") "%.0f".format(dc) + deg else "%.1f".format(dc * 9.0 / 5.0) + deg
    fun t(c: Double) = thermalEditText(c, unit) + deg
    for (f in ThermalProfile.OPTIONAL_MINS) {
        val cell = mins[f.key] ?: continue
        if (cell.blank) continue
        val v = cell.resolvedC
        val warn = ThermalProfile.FIELDS.first { it.row == f.row && it.kind == ThermalKind.WARN }.let { values[it.key] }
        when {
            v == null -> errors[f.key] = "enter a number, or leave empty for none"
            v < f.row.minC || v > f.row.maxC -> errors[f.key] = "outside what the sensor can report (${t(f.row.minC)} to ${t(f.row.maxC)})"
            warn != null && warn - v <= HEAT_MARGIN_C + WARM_MARGIN_C ->
                errors[f.key] = "must be more than ${d(HEAT_MARGIN_C + WARM_MARGIN_C)} below warning"
        }
    }
    return errors
}

/** [p] with the optional warm-up minimums from validated cells (callers check [validateOptionalMins] first). */
fun ThermalProfile.withOptionalMins(mins: Map<String, OptionalLimitCell>): ThermalProfile =
    ThermalProfile.OPTIONAL_MINS.fold(this) { p, f -> f.set(p, mins[f.key]?.let { if (it.blank) null else it.resolvedC }) }
