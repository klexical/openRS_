package com.openrs.dash.data

import androidx.compose.runtime.Immutable
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Complete Focus RS MK3 telemetry — all CAN sniffed + OBD Mode 1/22 parameters.
 */
@Immutable
data class VehicleState(
    // ── Engine (CAN Sniffed) ────────────────────────────────
    val rpm: Double = 0.0,
    val coolantTempC: Double = -99.0,  // -99 = not yet received (CAN 0x2F0 / 0x0F8)
    val oilTempC: Double = -99.0,      // 0x0F8 byte7 − 60 °C (#229); -99 = not yet received
    val intakeTempC: Double = -99.0,  // -99 = not yet received (CAN 0x2F0)
    val boostKpa: Double = 101.325,   // CAN 0x0F8 byte 5 + 101.325 (gauge, std-atm form); a reading only once stamped
    val throttlePct: Double = 0.0,
    val throttleHasSource: Boolean = false,
    val accelPedalPct: Double = 0.0,
    val torqueAtTrans: Double = 0.0,

    // ── Engine (OBD Mode 1) ─────────────────────────────────
    val calcLoad: Double = 0.0,            // 0xF404 (PID 04): 0-100%
    val shortFuelTrim: Double = 0.0,       // PCM 0xF406 (Ford fast-path 22F4xx): A*100/128 - 100 (%)
    val longFuelTrim: Double = 0.0,        // PCM 0xF407 (Ford fast-path 22F4xx): A*100/128 - 100 (%)
    val timingAdvance: Double = 0.0,       // 0xF40E (PID 0E): -64 to +63.5 degrees
    val fuelRailPressure: Double = 0.0,    // 0x0548: low-side fuel pressure (kPa)
    val barometricPressure: Double = 0.0,  // PID 33: 0-255 kPa
    val commandedAfr: Double = 0.0,        // 0xF444 (PID 44): 0-2 lambda
    val o2Voltage: Double = 0.0,           // 0xF415 (PID 15): 0-1.275 V
    val afrSensor1: Double = 0.0,          // 0xF434: wideband AFR (same source as afrActual)

    // ── Engine (OBD Mode 22 — Ford Enhanced) ────────────────
    val chargeAirTempC: Double = -99.0,     // Charge air cooler outlet temp; -99 = not yet polled
    val manifoldChargeTempC: Double = -99.0, // Manifold charge temperature; -99 = not yet polled
    val octaneAdjustRatio: Double = 0.0,   // Octane adjust ratio (knock learning)
    val catalyticTempC: Double = -99.0,    // Catalytic converter temperature; -99 = not yet polled

    // ── AFR / Fueling (Mode 22 via PCM 0x7E0) ─────────────
    val afrActual: Double = 0.0,           // 0xF434: Wideband AFR actual
    val afrDesired: Double = 0.0,          // 0xF444: ECU target AFR
    val lambdaActual: Double = 0.0,        // 0xF434: Lambda equivalence ratio

    // ── Throttle / Boost Control (Mode 22 via PCM 0x7E0) ──
    val etcAngleActual: Double = 0.0,      // 0x093C: Electronic throttle actual (deg)
    val etcAngleDesired: Double = 0.0,     // 0x091A: Electronic throttle desired (deg)
    val tipActualKpa: Double = 0.0,        // 0x033E: Throttle inlet pressure actual (abs kPa, raw/128)
    val tipDesiredKpa: Double = 0.0,       // 0x0466: Throttle inlet pressure desired (abs kPa, raw/128)
    val wgdcDesired: Double = 0.0,         // 0x0462: Wastegate duty cycle desired (%)

    // ── Variable Cam Timing (Mode 22 via PCM 0x7E0) ───────
    val vctIntakeAngle: Double = 0.0,      // 0x0318: VCT-I actual angle (deg)
    val vctExhaustAngle: Double = 0.0,     // 0x0319: VCT-E actual angle (deg)

    // ── Oil (Mode 22 via PCM 0x7E0) ───────────────────────
    val oilLifePct: Double = -1.0,         // 0x054B: Oil life remaining (%)
    val hpFuelRailPsi: Double = -1.0,      // 0xF423: HP fuel rail pressure (PSI, direct injection)

    // ── Spark / Ignition (Mode 22 via PCM 0x7E0) ──────────
    val sparkAdvance: Double = -99.0,      // 0x116B: spark advance, signed16 / 4 deg (negative valid); -99 = not yet received

    // ── Ignition Correction (Mode 22 via PCM 0x7E0) ───────
    val ignCorrCyl1: Double = 0.0,         // 0x03EC: Knock correction cyl 1 (deg)
    val ignCorrCyl2: Double = 0.0,         // 0x03ED: Knock correction cyl 2 (deg)
    val ignCorrCyl3: Double = 0.0,         // 0x03EE: Knock correction cyl 3 (deg)
    val ignCorrCyl4: Double = 0.0,         // 0x03EF: Knock correction cyl 4 (deg)

    // ── TPMS (Mode 22 via BCM 0x726) ──────────────────────
    val tirePressLF: Double = -1.0,        // 0x2813: LF pressure (PSI)
    val tirePressRF: Double = -1.0,        // 0x2814: RF pressure (PSI)
    val tirePressLR: Double = -1.0,        // 0x2816: LR pressure (PSI)
    val tirePressRR: Double = -1.0,        // 0x2815: RR pressure (PSI)
    val tireTempLF: Double = -99.0,        // TPMS sensor temp (°C); -99 = not yet received
    val tireTempRF: Double = -99.0,        // TPMS sensor temp (°C); -99 = not yet received
    val tireTempLR: Double = -99.0,        // TPMS sensor temp (°C); -99 = not yet received
    val tireTempRR: Double = -99.0,        // TPMS sensor temp (°C); -99 = not yet received
    val tpmsSensorIdLF: Long = -1L,        // 0x280F: 4-byte TPMS sensor ID for LF
    val tpmsSensorIdRF: Long = -1L,        // 0x2810: 4-byte TPMS sensor ID for RF
    val tpmsSensorIdRR: Long = -1L,        // 0x2811: 4-byte TPMS sensor ID for RR
    val tpmsSensorIdLR: Long = -1L,        // 0x2812: 4-byte TPMS sensor ID for LR

    val tpmsLastUpdate: Long = 0L,           // System.currentTimeMillis() of last TPMS pressure update

    // ── Driver Inputs (CAN Sniffed) ─────────────────────────
    val clutchPedalPct: Double = 0.0,  // CAN 0x138: clutch pedal position 0-100%

    // ── Dynamics (CAN Sniffed) ──────────────────────────────
    val speedKph: Double = 0.0,
    val steeringAngle: Double = 0.0,
    val brakePressure: Double = 0.0,
    val yawRate: Double = 0.0,
    val lateralG: Double = 0.0,
    val longitudinalG: Double = 0.0,
    val verticalG: Double = 0.0,

    // ── Wheel Speeds (CAN Sniffed) ──────────────────────────
    val wheelSpeedFL: Double = 0.0,
    val wheelSpeedFR: Double = 0.0,
    val wheelSpeedRL: Double = 0.0,
    val wheelSpeedRR: Double = 0.0,

    // ── Wheel Rotation Counts (CAN 0x1E0 ABSmsg06) ────────
    val wheelRotFL: Int = 0,           // 8-bit rolling counter 0-255
    val wheelRotFR: Int = 0,
    val wheelRotRL: Int = 0,
    val wheelRotRR: Int = 0,
    val avgFrontWheelSpeedKph: Double = 0.0,

    // ── AWD (CAN Sniffed / Mode 22 polled) ──────────────────────────────────
    val awdLeftTorque: Double = 0.0,
    val awdRightTorque: Double = 0.0,
    val rduTempC: Double = -99.0,   // AWD module Mode 22 PID 0x1E8A; −99 = not yet polled
    val awdMaxTorque: Double = 0.0,
    val ptuTempC: Double = -99.0,   // 0x0F8 byte1 − 50 °C (#229); −99 = not yet received (M-8)
    val awdClutchTempL: Double = -99.0,  // AWD 0x703: left clutch temp inferred (°C)
    val awdClutchTempR: Double = -99.0,  // AWD 0x703: right clutch temp inferred (°C)
    val awdReqTorqueL: Double = 0.0,     // AWD 0x703: left side requested torque (Nm)
    val awdReqTorqueR: Double = 0.0,     // AWD 0x703: right side requested torque (Nm)
    val awdDmdPressure: Double = 0.0,    // AWD 0x703: demanded hydraulic pressure
    val awdPumpCurrent: Double = 0.0,    // AWD 0x703: pump motor current (A)
    val transOilTempC: Double = -99.0,   // AWD 0x703: sump oil temperature (°C)
    val awdClutchCurL: Double = -999.0,  // AWD 0x1E9E: left clutch actuator current (A, signed); -999 = not yet polled
    val awdClutchCurR: Double = -999.0,  // AWD 0x1E9F: right clutch actuator current (A, signed); -999 = not yet polled
    val awdClutchPressureL: Double = -1.0, // AWD 0x1ED1: left clutch hydraulic pressure (mBar); -1 = not yet polled
    val awdClutchPressureR: Double = -1.0, // AWD 0x1ED2: right clutch hydraulic pressure (mBar); -1 = not yet polled

    // ── Warning lamps (#199: one nested value) ─────────────
    val lamps: Lamps = Lamps(),

    // ── Vehicle Identification (CAN 0x40A multiplexed) ──────
    val vin: String = "",                  // 17-char VIN assembled from mux pages C1 00/01/02

    // ── Vehicle Status (CAN Sniffed) ────────────────────────
    val driveMode: DriveMode = DriveMode.UNKNOWN,   // "--" until a resolved 0x1B0 report (#516)
    val escStatus: EscStatus = EscStatus.UNKNOWN,   // unknown until a 0x1C0 frame arrives (REQ-rc8-esc-owner-wording)
    val gear: Int = 0,
    val batteryVoltage: Double = 0.0,
    val fuelLevelPct: Double = 0.0,
    val ambientTempC: Double = -99.0,  // -99 = not yet received (CAN 0x1A4)
    val gaugeIllumination: Int = 0,        // 0x0C8: gauge brightness level
    val eBrake: Boolean = false,           // Emergency brake status
    val reverseStatus: Boolean = false,    // Reverse gear engaged
    val launchControlActive: Boolean = false, // 0x420 byte 6 bit 2 (DBC LaunchControlStatus): the "LC" — shown only via LaunchControl
    val launchControlEngaged: Boolean = false, // 0x225 byte5 bit3 (MS-CAN per DigiCluster): diagnostics only (#289)
    val suspensionButtonPressed: Boolean = false, // 0x070 byte7 bit7: RS suspension button
    val driveModeButtonPressed: Boolean = false, // 0x305 byte4 bit2: drive mode toggle (held)
    val startStop: StartStop = StartStop(), // 0x260 button (held) + 0x2D8 latch, one nested value (#199 slot ceiling)
    // unknown: neither 0x260 byte 5 candidate (0x10, 0x08) is it on the one car checked; bit not identified (#304)
    val escOffButtonPressed: Boolean? = null,
    val engineState360: Int = -1,          // 0x360 byte 7, raw: 0x02 = engine off, top bit set = running (#328); -1 = not received
    val ignitionStatus: Int = -1,          // 0x0C8 byte2 bits 3-6: power mode, 0=Key Out..7=Running, 9=Crank (names: ignitionStatusLabel, #327)

    // ── BCM OBD (Mode 22 via BCM 0x726) ────────────────────
    val odometerKm: Long = -1L,            // 0x360 bytes[3:5] 24-bit, or 0x22DD01 24-bit (once on connect)
    val batterySoc: Double = -1.0,         // 0x224028: B4 % (start/stop SoC)
    val batteryTempC: Double = -99.0,      // 0x224029: B4-40 °C (12V battery)
    val cabinTempC: Double = -99.0,        // 0x22DD04: (B4×10/9)-45 °C (interior)
    val batteryChargingVoltageDesired: Double = -1.0, // 0x411D: charging system target voltage (V)
    val batteryCurrentA: Double = -999.0,  // 0x4090: ((A*256+B)/16)-511.7 amps (signed: + = charging, - = discharging); -999 = not yet polled

    // ── Extended Session OBD (Mode 22 + extended session 0x03) ─
    // Sources: Daft Racing rset.py (confirmed DIDs), RSProt (probed)
    val rduEnabled: Boolean? = null,       // AWD 0x703 DID 0xEE0B: rear drive unit active
    val pdcEnabled: Boolean? = null,       // PSCM 0x730 DID 0xFD07: pull drift compensation
    val fengEnabled: Boolean? = null,      // 0x727  DID 0xEE03: fake engine noise generator
    val fengTimedOut: Boolean = false,     // true after 3 probe cycles with no FENG response
    val lcArmed: Boolean? = null,          // 0x731 probe DID DE00 (undocumented, keyless-module address): diagnostics only (#289)
    val lcRpmTarget: Int = -1,             // 0x731 probe DID DE01 (undocumented; not engine rpm): diagnostics only (-1 = unknown)
    val assEnabled: Boolean? = null,       // 0x731 probe DID DE02 (undocumented): diagnostics only
    val rsprotTimedOut: Boolean = false,   // true after 3 probe cycles with no RSProt response

    // ── Generic PID values (data-driven, no dedicated fields) ──
    val genericValues: Map<String, Double> = emptyMap(),

    // ── Session peaks and tyre start pressures (#199: one nested value, so copy() stays under the JVM slot limit) ──
    val session: SessionMarks = SessionMarks(),

    // ── Connection ──────────────────────────────────────────
    val isConnected: Boolean = false,
    /** True while an established link that dropped is being retried (real: [com.openrs.dash.can.LinkPhase.RECONNECTING];
     *  demo: the simulated connection-loss phase). Initial attempts and exhausted attempts are never "reconnecting". */
    val isReconnecting: Boolean = false,
    val framesPerSecond: Double = 0.0,
    val lastUpdate: Long = 0L,

    // ── Per-field freshness (v3.0) ───────────────────────────
    // Key = stable field tag. Value = epoch ms of last successful decode.
    // Read by UI to classify FieldState (Warming/Available/Stale/Unavailable).
    // Written by ObdResponseParser + PidRegistry on every successful decode.
    val fieldLastUpdateMs: Map<String, Long> = emptyMap(),
    /**
     * Key = field tag, value = the number of the decode that last wrote it, from one counter for the whole process
     * ([nextDecode]). [ObdMerge] reads it to tell whether a reply decoded a field: the wall-clock stamp above cannot say
     * that when the clock is corrected backwards (#716). Not a time, and read by nothing else.
     */
    val decodeSeq: Map<String, Long> = emptyMap(),
) {
    /** Stamp one or more field tags as fresh (used by Mode 22 + catalog decoders). */
    fun markFresh(vararg tags: String, now: Long = System.currentTimeMillis()): VehicleState {
        if (tags.isEmpty()) return this
        val updated = HashMap<String, Long>(fieldLastUpdateMs.size + tags.size)
        updated.putAll(fieldLastUpdateMs)
        val seq = HashMap<String, Long>(decodeSeq.size + tags.size)
        seq.putAll(decodeSeq)
        val n = nextDecode()
        for (tag in tags) { updated[tag] = now; seq[tag] = n }
        return copy(fieldLastUpdateMs = updated, decodeSeq = seq)
    }

    /**
     * Write [value] into [genericValues] under [field] and stamp the field as fresh,
     * all in a single `.copy()`. Used by catalog-fallback decoders so each generic-PID
     * update costs one VehicleState copy instead of `copy(...).markFresh(...)` chained.
     */
    fun putGeneric(field: String, value: Double, now: Long = System.currentTimeMillis()): VehicleState {
        val newGenerics = HashMap<String, Double>(genericValues.size + 1).apply {
            putAll(genericValues); put(field, value)
        }
        val newFreshness = HashMap<String, Long>(fieldLastUpdateMs.size + 1).apply {
            putAll(fieldLastUpdateMs); put(field, now)
        }
        return copy(genericValues = newGenerics, fieldLastUpdateMs = newFreshness, decodeSeq = decodeSeq + (field to nextDecode()))
    }

    companion object {
        private val decodeCounter = java.util.concurrent.atomic.AtomicLong()
        /** The next decode's number: larger than every number given before in this process, whatever the clock reads. */
        private fun nextDecode(): Long = decodeCounter.incrementAndGet()

        /**
         * Merge two freshness maps keeping the newer stamp per tag. OBD updates are
         * built from a snapshot of the live state, so a plain `+` could roll back a
         * stamp written by a concurrent merge.
         */
        fun mergeStamps(current: Map<String, Long>, incoming: Map<String, Long>): Map<String, Long> {
            if (incoming.isEmpty()) return current
            if (current.isEmpty()) return incoming
            val merged = HashMap<String, Long>(current.size + incoming.size)
            merged.putAll(current)
            for ((tag, ts) in incoming) {
                val prev = merged[tag]
                if (prev == null || ts > prev) merged[tag] = ts
            }
            return merged
        }
    }

    // ── Computed ─────────────────────────────────────────────
    // BOOST: no computed boost here — it needs a wall clock and the session's source decision. Every consumer reads
    // BoostSession.read(vs, nowMs) / BoostRule (#207). boostKpa = CAN 0x0F8 byte 5 + 101.325 (gauge, std-atm form);
    // it is a reading only once stamped ("boostKpa").
    /** Throttle % from CAN 0x076 when the car broadcasts it, else accel pedal (0x080). 0x076 is absent on
     *  some RS PCMs (user's car, 2026-10-22 log) — anything keyed on throttle (pulls, knock snapshot,
     *  recorded throttle) must use this, or it reads 0 forever there. */
    val throttleOrPedalPct: Double get() = if (throttleHasSource) throttlePct else accelPedalPct
    val speedMph: Double get() = speedKph * 0.621371
    val combinedG: Double get() = sqrt(lateralG * lateralG + longitudinalG * longitudinalG)
    val totalRearTorque: Double get() = awdLeftTorque + awdRightTorque

    // No front/rear split (#226): the rear-unit torque fields (0x2C0) and 0x070 engine torque sit at different, partly
    // unknown points of the drivetrain — their ratio is not a physical split. Withdrawn until a reference is established.

    // No left / right share either: "REAR L/R" read as a torque split nobody has confirmed, so the owner had it removed
    // (UI review item 33). The left and right torques are shown as they are, in Nm.

    /**
     * Gear estimated from RPM ÷ vehicle speed.
     * The Focus RS does not broadcast gear position on passive HS-CAN (0x230 is absent
     * from every observed log).
     *
     * Formula:  ratio = rpm × GEAR_FACTOR / speedKph
     *   where GEAR_FACTOR = tireCircumferenceM(235/35R19=2.033) × 3.6 / (60 × finalDrive(3.82))
     *                      = 0.03194
     *
     * Official MMT6 ratios (2016 Ford Focus RS Owner's Manual, p242):
     *   1st=3.23  2nd=1.95  3rd=1.32  4th=1.03  5th=1.13  6th=0.94
     *   Dual final drive: 4.063 (gears 1-4), 2.955 (gears 5-6)
     *   Overall: 1st=13.12  2nd=7.92  3rd=5.36  4th=4.18  5th=3.34  6th=2.78
     *   Code-equivalent ratios (÷3.82): 1st=3.43  2nd=2.07  3rd=1.40  4th=1.09  5th=0.87  6th=0.73
     * Thresholds sit at midpoints between adjacent code-equivalent values.
     * Returns 0 (N) when speed < 3 kph or RPM < 400. Returns 7 for reverse.
     */
    val derivedGear: Int get() {
        if (reverseStatus) return 7
        if (speedKph < 3.0 || rpm < 400) return 0
        val ratio = rpm * 0.03194 / speedKph
        return when {
            ratio >= 2.75 -> 1
            ratio >= 1.74 -> 2
            ratio >= 1.25 -> 3
            ratio >= 0.98 -> 4
            ratio >= 0.80 -> 5
            else          -> 6
        }
    }

    /** Prefer CAN-decoded gear (0x230) when available; fall back to RPM/speed estimate. */
    val gearDisplay: String get() {
        val g = if (gear > 0) gear else derivedGear
        return when (g) {
            0 -> "N"; 1 -> "1"; 2 -> "2"; 3 -> "3"
            4 -> "4"; 5 -> "5"; 6 -> "6"; 7 -> "R"; else -> "?"
        }
    }

    /**
     * The first fixed warm-up check. Nothing on screen reads it: readiness is the thermal profile's verdict
     * (ThermalReadinessEngine), whose built-in minimums changed in #803 — these numbers did not follow.
     *
     * Returns a description of what's still cold while warming up, or null when all thresholds are met.
     * Thresholds:
     *   Engine Oil  ≥ 80 °C  (viscosity stable for hard use)
     *   Coolant     ≥ 85 °C  (thermostat fully open, stable operating temp)
     *   RDU         ≥ 30 °C  (AWD module warm, fluid circulating)
     *   PTU         ≥ 40 °C  (transfer case warm)
     */
    val rtrStatus: String? get() {
        val cold = rtrColdItems
        return if (cold.isEmpty()) null
               else cold.joinToString(" · ") { "${it.label} ${it.valueC.toInt()}°C < ${it.minC.toInt()}°C" }
    }

    /** One sensor still below its warm-up minimum (canonical °C — format at the UI edge). */
    data class RtrCold(val label: String, val valueC: Double, val minC: Double)

    /** Structured form of [rtrStatus]: the same sensors and minimums, unformatted. */
    val rtrColdItems: List<RtrCold> get() = buildList {
        if (oilTempC > -90 && oilTempC < 80)             add(RtrCold("Oil", oilTempC, 80.0))
        if (coolantTempC > -90 && coolantTempC < 85)     add(RtrCold("Coolant", coolantTempC, 85.0))
        if (rduTempC > -90 && rduTempC < 30)             add(RtrCold("RDU", rduTempC, 30.0))
        if (ptuTempC > -90 && ptuTempC < 40)             add(RtrCold("PTU", ptuTempC, 40.0))
        if (awdClutchTempL > -90 && awdClutchTempL < 25) add(RtrCold("CLT-L", awdClutchTempL, 25.0))
        if (awdClutchTempR > -90 && awdClutchTempR < 25) add(RtrCold("CLT-R", awdClutchTempR, 25.0))
    }

    val isReadyToRace: Boolean get() = rtrStatus == null

    /** Fuel rail pressure in PSI */
    val fuelRailPsi: Double get() = fuelRailPressure * 0.14503773

    /** TIP in PSI (relative to atmosphere) */
    val tipActualPsi: Double get() = (tipActualKpa - 101.325) * 0.14503773
    val tipDesiredPsi: Double get() = (tipDesiredKpa - 101.325) * 0.14503773

    /**
     * Density altitude in feet — computed from barometric pressure and ambient temp.
     * Returns null if either input hasn't been received yet.
     *
     * Uses the Koch chart approximation (standard in automotive tuning):
     *   PA = 145442.16 × (1 − (P / 1013.25)^0.190284)
     *   ISA = 15 − 0.001981 × PA
     *   DA = PA + 120 × (OAT − ISA)
     */
    val densityAltitudeFt: Int? get() {
        if (barometricPressure <= 0 || ambientTempC <= -90) return null
        val pressureHpa = barometricPressure * 10.0  // kPa → hPa
        val pa = 145442.16 * (1 - Math.pow(pressureHpa / 1013.25, 0.190284))
        val isa = 15.0 - 0.001981 * pa
        return (pa + 120.0 * (ambientTempC - isa)).toInt()
    }

    /** TPMS valid checks */
    val hasTpmsData: Boolean get() = tirePressLF >= 0
    val hasTireTempData: Boolean get() =
        tireTempLF > -90 || tireTempRF > -90 || tireTempLR > -90 || tireTempRR > -90
    /**
     * M-3 fix: warn only on tires that have valid data (≥ 0).
     * Tires still carrying their −1.0 sentinel (no sensor, dead battery, or not yet polled)
     * are excluded so we don't fire false warnings before all four have been read.
     * This also handles edge cases like missing/aftermarket sensors on one or more corners.
     */
    fun anyTireLow(thresholdPsi: Double = 30.0): Boolean =
        listOf(tirePressLF, tirePressRF, tirePressLR, tirePressRR)
            .any { it in 0.0..<thresholdPsi }
    val maxTirePressSpread: Double get() {
        val valid = listOf(tirePressLF, tirePressRF, tirePressLR, tirePressRR).filter { it >= 0 }
        if (valid.size < 2) return 0.0
        return valid.max() - valid.min()
    }

    /** Session marks from this frame (#199). The same instance when nothing changed, as on most CAN frames. */
    fun withPeaksUpdated(): VehicleState {
        val marks = session.updatedFrom(this)
        return if (marks === session) this else copy(session = marks)
    }

    fun withPeaksReset(): VehicleState = copy(session = SessionMarks())
}

/**
 * The auto start-stop button (#642). [buttonPressed]: 0x260 byte0 bit0, set while the button is held. [latched]: 0x2D8
 * byte0 bit7 (mask 0x80), which flipped once after every press in the owner's stationary check (10 of 10 presses, no
 * other flips); `null` until this connection's first 0x2D8 frame. Set = start-stop switched off: the button lit in the
 * owner's car check, and Ford's general Focus manual says a lit switch means off (not the RS supplement). Not checked on a
 * car where start-stop runs.
 */
@Immutable
data class StartStop(
    val buttonPressed: Boolean = false,
    val latched: Boolean? = null,
) {
    companion object {
        /** Receipt of the latest 0x2D8 frame, stamped at most once a second (CanDecoder.stampFresh). */
        const val TAG = "startStop2D8"
        /**
         * [latched] is the car's report only while 0x2D8 keeps arriving (#748): a stamp older than this is a held value.
         * A chosen value: the app's 1 s stamp throttle plus room for two late frames. On one car, parked, over
         * Bluetooth, 0x2D8 came about every 0.1 s with gaps up to 1.1 s while the link was up, so a stamp can be 2.1 s old
         * while the car is heard (#748). The adapter applies its own limit (a frame under 1 s old) before it presses.
         */
        const val FRESH_MS = 3_000L

        /**
         * What the car reports now: [latched] while its frame is at most [FRESH_MS] old, else null (unknown). The Mode
         * stage and [com.openrs.dash.can.StartStopCommand] read this, never the held value; DIAG shows the held value raw.
         */
        fun reported(vs: VehicleState, nowMs: Long): Boolean? {
            val at = vs.fieldLastUpdateMs[TAG] ?: return null
            return if (nowMs - at in 0L..FRESH_MS) vs.startStop.latched else null
        }
    }
}

/**
 * Cluster warning lamps (#199). `null` = unknown. The six IPC lamps (Mode 22 via the IPC ECU, DIDs not yet known) have no
 * decoder yet; [srs] is stored from HS-CAN 0x040 (byte 2 bits 7:6 == 0xC0 → on, DigiCluster v1.0.73). The 0x300
 * charging fault stays undecoded (bit mapping pending). No lamp is shown on screen yet.
 */
@Immutable
data class Lamps(
    val mil: Boolean? = null,          // MIL (check engine)
    val abs: Boolean? = null,
    val brake: Boolean? = null,
    val charge: Boolean? = null,       // battery / charge
    val oilPressure: Boolean? = null,
    val tempHigh: Boolean? = null,     // high coolant temperature
    val srs: Boolean? = null,          // airbag, from CAN 0x040 only
) {
    companion object {
        /**
         * An OBD reply's lamps over the live ones: each IPC lamp the reply holds, else the live one. [srs] is CAN-only and
         * always the live value: a reply carries the snapshot it was parsed against, which can still hold an SRS state
         * that CAN has changed since.
         */
        fun merged(current: Lamps, reply: Lamps): Lamps {
            val next = Lamps(
                mil = reply.mil ?: current.mil,
                abs = reply.abs ?: current.abs,
                brake = reply.brake ?: current.brake,
                charge = reply.charge ?: current.charge,
                oilPressure = reply.oilPressure ?: current.oilPressure,
                tempHigh = reply.tempHigh ?: current.tempHigh,
                srs = current.srs,
            )
            return if (next == current) current else next
        }
    }
}

/**
 * What a connection session has seen so far (#199): the live peaks and the first valid tyre pressure per wheel. Written
 * only by [VehicleState.withPeaksUpdated] and reset by [VehicleState.withPeaksReset]; never taken from an OBD reply.
 * Boost peaks are kept per source by [BoostSession] (#207), not here.
 */
@Immutable
data class SessionMarks(
    val peakRpm: Double = 0.0,
    val peakSpeedKph: Double = 0.0,
    val peakLateralG: Double = 0.0,
    val peakLongitudinalG: Double = 0.0,
    val peakOilTempC: Double = -99.0,          // -99 = no reading yet (a temperature at -90 or below is not a reading)
    val peakCoolantTempC: Double = -99.0,
    val peakRduTempC: Double = -99.0,
    val peakPtuTempC: Double = -99.0,
    val peakChargeAirTempC: Double = -99.0,
    val tireStartLF: Double = -1.0,            // session-start pressure (PSI); -1 = not yet captured
    val tireStartRF: Double = -1.0,
    val tireStartLR: Double = -1.0,
    val tireStartRR: Double = -1.0,
    /** How far the G-force chart has been pushed in each direction (PERF). */
    val gReach: GReach = GReach(),
) {
    /** These marks after [vs]'s readings; this same instance when none moves. */
    fun updatedFrom(vs: VehicleState): SessionMarks {
        fun temp(peak: Double, v: Double) = if (v > -90) max(peak, v) else peak
        fun start(start: Double, v: Double) = if (start < 0 && v > 0) v else start
        val next = SessionMarks(
            peakRpm = max(peakRpm, vs.rpm),
            peakSpeedKph = max(peakSpeedKph, vs.speedKph),
            peakLateralG = max(peakLateralG, abs(vs.lateralG)),
            peakLongitudinalG = max(peakLongitudinalG, abs(vs.longitudinalG)),
            peakOilTempC = temp(peakOilTempC, vs.oilTempC),
            peakCoolantTempC = temp(peakCoolantTempC, vs.coolantTempC),
            peakRduTempC = temp(peakRduTempC, vs.rduTempC),
            peakPtuTempC = temp(peakPtuTempC, vs.ptuTempC),
            peakChargeAirTempC = temp(peakChargeAirTempC, vs.chargeAirTempC),
            tireStartLF = start(tireStartLF, vs.tirePressLF),
            tireStartRF = start(tireStartRF, vs.tirePressRF),
            tireStartLR = start(tireStartLR, vs.tirePressLR),
            tireStartRR = start(tireStartRR, vs.tirePressRR),
            gReach = gReach.updatedFrom(vs.lateralG, vs.longitudinalG, vs.yawRate, vs.steeringAngle),
        )
        return if (next == this) this else next
    }
}

enum class DriveMode(val label: String) {
    NORMAL("Normal"), SPORT("Sport"), TRACK("Track"),
    DRIFT("Drift"), UNKNOWN("--"), CUSTOM("Custom");

    /** Maps to firmware REST API `driveMode` field (0=N, 1=S, 2=D, 3=T). */
    fun toFirmwareInt(): Int = when (this) {
        NORMAL -> 0; SPORT -> 1; DRIFT -> 2; TRACK -> 3; else -> 0
    }

    companion object {
        // DBC VAL_ 432 DriveMode: 0=Normal, 1=Sport, 2=Drift.
        // Track is not distinct on 0x1B0 (AWD treats Sport+Track identically).
        // Track is resolved in CanDecoder via 0x420 b6=0x11.
        fun fromInt(v: Int): DriveMode = when (v) {
            0 -> NORMAL; 1 -> SPORT; 2 -> DRIFT; else -> UNKNOWN
        }
    }
}

/**
 * ESC setting. [label] is what the driver reads: Ford's names Normal / Sport / Off (2018 Focus RS supplement); the raw
 * value → name mapping is CAN-mapped only (RS_HS.dbc VAL_ 448, #125). [UNRECOGNIZED] (raw 3) and [UNKNOWN] (no 0x1C0 frame
 * on this connection) both read "Unknown" and can't be commanded or commanded from; [diagnostic] tells them apart.
 */
enum class EscStatus(val label: String, val raw: Int?) {
    ON("Normal", 0), PARTIAL("Sport", 2), OFF("Off", 1), UNRECOGNIZED("Unknown", 3), UNKNOWN("Unknown", null);

    /**
     * Firmware REST / AT+FRS `escMode` (0 Normal, 1 Sport, 2 Off); null = not a state a command may target. There is no
     * fallback: an unknown state used to become 0, a Normal request.
     */
    val firmwareMode: Int? get() = when (this) {
        ON -> 0; PARTIAL -> 1; OFF -> 2; UNRECOGNIZED, UNKNOWN -> null
    }

    /** A state the car reported and the app can name (and so command from / to). */
    val isKnown: Boolean get() = firmwareMode != null

    /** Diagnostics: Ford's name with its raw value, or why it is unknown. */
    val diagnostic: String get() = when (this) {
        UNRECOGNIZED -> "unrecognized (raw 3)"
        UNKNOWN      -> "not received"
        else         -> "$label (raw $raw)"
    }

    companion object {
        // CAN 0x1C0 ESCMode (2 bits): 0 = Normal, 1 = Off, 2 = Sport — RS_HS.dbc VAL_ 448, seen in captures (#125).
        // 3 = unrecognized: the community DBC (not in this repo) calls it "Launch"; never seen on the car, no Ford basis.
        fun fromInt(v: Int): EscStatus = when (v) {
            0 -> ON; 1 -> OFF; 2 -> PARTIAL; 3 -> UNRECOGNIZED; else -> UNKNOWN
        }
    }
}
