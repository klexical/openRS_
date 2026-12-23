package com.openrs.dash.data

import androidx.compose.runtime.Immutable
import com.openrs.dash.can.CanDecoder
import com.openrs.dash.ui.TempAvail
import com.openrs.dash.ui.tempAvail
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round

/**
 * A 0.05 psi BCM step can straddle a rounding or comparison boundary in binary. Work in sensor
 * steps only for exact readings, so 35.8 − 31.8 reaches 4 and 43.5 − 44.55 rounds once from −1.05.
 */
internal fun tyreDifferencePsi(value: Double, reference: Double): Double {
    val steps = round(value * 20.0)
    val referenceSteps = round(reference * 20.0)
    return if (steps / 20.0 == value && referenceSteps / 20.0 == reference) (steps - referenceSteps) / 20.0
    else value - reference
}

/** #251. An extreme remains visible immediately. Only a second similar source frame may enter history.
 * These tolerances are recording policy, not sensor calibration. Never mix receipt clock domains. */
@Immutable
data class ExtremeReceipt(
    val value: Double, val ms: Long, val nanos: Long?, val confirmed: Boolean,
    val elapsedNanos: Long? = null,
) {
    companion object {
        const val SPEED_KPH = 320.0
        const val OIL_C = 160.0
        // #251: the observed isolated 0x0F8 readings were 248–255 kPa gauge.
        const val BOOST_KPA = 248.0
        const val BOOST_STORED = BOOST_KPA + BoostReading.STD_ATM_KPA

        fun next(
            old: ExtremeReceipt?, value: Double, ms: Long, nanos: Long?, tolerance: Double,
            elapsedNanos: Long? = null,
        ): ExtremeReceipt {
            // 0x130 is encoded in hundredths of a km/h and 0x0F8 in whole degrees.
            // Compare fixed-point values so a difference of exactly 5.00 cannot round over the limit.
            fun hundredths(v: Double) = kotlin.math.round(v * 100).toLong()
            val repeats = old != null && abs(hundredths(value) - hundredths(old.value)) <= hundredths(tolerance) && when {
                nanos != null && old.nanos != null -> ms - old.ms in 0L..1_000L && nanos - old.nanos in 1L..1_000_000_000L
                nanos == null && old.nanos == null -> ms - old.ms in 1L..1_000L
                else -> false
            }
            // Confirmation needs separate receipts, within a second even if the phone slept
            // and the wall clock moved back. A change of clock source starts a new pair.
            val previous = old?.elapsedNanos
            val distinct = when {
                previous == null && elapsedNanos == null -> true
                previous != null && elapsedNanos != null -> elapsedNanos - previous in 1L..1_000_000_000L
                else -> false
            }
            return ExtremeReceipt(value, ms, nanos, repeats && distinct, elapsedNanos)
        }
    }
}

/**
 * #251. The last temperature accepted for history, plus any jump waiting for a second frame.
 * A brief excursion must not make the return to the baseline look like another jump.
 * Keep exact receipts here since the shared freshness map can trail a frame by a second.
 */
@Immutable
data class TemperatureHistory(
    val acceptedC: Double, val ms: Long, val nanos: Long?, val pending: ExtremeReceipt? = null,
    // Ambient has two possible CAN sources. Interleaved reports share a baseline but never confirm each other.
    val alternatePending: ExtremeReceipt? = null,
    val elapsedNanos: Long? = null,
) {
    companion object {
        fun next(
            old: TemperatureHistory?, c: Double, ms: Long, nanos: Long?,
            jumpC: Double = 5.0, alternateSource: Boolean = false, elapsedNanos: Long? = null,
        ): TemperatureHistory {
            if (old != null && abs(c - old.acceptedC) >= jumpC) {
                // After a gap, start from the new value. Never treat a clock reversal as a long gap.
                val gap = when {
                    old.elapsedNanos != null && elapsedNanos != null -> elapsedNanos - old.elapsedNanos > 500_000_000L
                    old.nanos != null && nanos != null -> nanos - old.nanos > 500_000_000L
                    old.nanos == null && nanos == null -> ms - old.ms > 500L
                    else -> false
                }
                if (!gap || old.pending != null || old.alternatePending != null) {
                    val prior = if (alternateSource) old.alternatePending else old.pending
                    val candidate = ExtremeReceipt.next(prior, c, ms, nanos, tolerance = 2.0, elapsedNanos = elapsedNanos)
                    if (!candidate.confirmed) {
                        return if (alternateSource) old.copy(alternatePending = candidate)
                        else old.copy(pending = candidate)
                    }
                }
            }
            return TemperatureHistory(c, ms, nanos, elapsedNanos = elapsedNanos)
        }
    }
}

/**
 * One admitted 0x090 or 0x130, published with the reading itself. Each interval and report has its own
 * identity, even when two lines from a Bluetooth notification have identical clocks and RPM.
 * Neither holds a recorder, a mutable reading or a reference to the previous report.
 */
@Immutable
class TripReading internal constructor(internal val interval: Interval, internal val value: Double) {
    @Immutable
    internal class Interval(val driveId: Long, val afterNanos: Long, val afterElapsedNanos: Long)
}

/** Exact CAN arrival independent of throttled display stamps and session-peak resets. */
@Immutable
data class FrameReceipt(val wallMs: Long, val nanos: Long?, val elapsedNanos: Long?)

/** Monotonic receipt times in nanoseconds, never exported as calendar timestamps. */
@Immutable
data class ControlReceipts(
    /** Only the DIAG reset fences receipts. A reconnect already owns its handshake frame (#767). */
    val userResetNanos: Long? = null,
    val mode: Long? = null, val previousMode: Long? = null, val runStart: Long? = null,
    val detail: Long? = null, val detailPair: Long? = null, val resolvedPair: Long? = null,
    val esc: Long? = null, val previousEsc: Long? = null,
    val startStop: Long? = null,
    val startStopElapsedNanos: Long? = null,
    /** The parser passes the original transport receipt to the OBD merge, even after queueing. */
    val obdNanos: Long? = null,
    /** Elapsed realtime at the first buffer for this OBD reply. Only present on the reply snapshot. */
    val obdElapsedNanos: Long? = null,
    /** Elapsed receipts of accepted pressure, duty and angle readings, retained across unrelated replies. */
    val tipElapsedNanos: Long? = null,
    val targetElapsedNanos: Long? = null,
    val dutyElapsedNanos: Long? = null,
    val mapElapsedNanos: Long? = null,
    val boostElapsedNanos: Long? = null,
    val actualAngleElapsedNanos: Long? = null,
    val desiredAngleElapsedNanos: Long? = null,
    /** The 0x2F0 intake reading remains independent of a pending coolant jump on the same frame. */
    val intakeElapsedNanos: Long? = null,
    val ambientElapsedNanos: Long? = null,
    /** Independent elapsed receipt for each accepted Mode 22 field. */
    val eventElapsedNanos: Map<String, Long> = emptyMap(),
    /** Transport arrival of the winning 0x1E8A reply, retained across other OBD merges. */
    val rduReceiptNanos: Long? = null,
    /** Exact axis times since reset. UI freshness stamps may lag a frame by up to a second. */
    val lateralPeakReceipt: FrameReceipt? = null,
    val longitudinalPeakReceipt: FrameReceipt? = null,
    val gVector: GVector? = null,
    /** First decode of this uninterrupted run of 0x380 frames. */
    val fuelEpoch: Long? = null,
    val fuelReceiptNanos: Long? = null,
    val fuelElapsedNanos: Long? = null,
    val reverseReceipt: FrameReceipt? = null,
    val gearReceipt: FrameReceipt? = null,
    val throttleReceipt: FrameReceipt? = null,
    val brakeReceipt: FrameReceipt? = null,
    val wheelsReceipt: FrameReceipt? = null,
    val steeringReceipt: FrameReceipt? = null,
    val lateralReceipt: FrameReceipt? = null,
    val longitudinalReceipt: FrameReceipt? = null,
    /** Exact 0x130 receipt without copying both field maps at 100 Hz. */
    val speedReceiptMs: Long? = null,
    val speedReceiptNanos: Long? = null,
    val speedElapsedNanos: Long? = null,
    /** Exact 0x090 receipt. The shared RPM freshness stamp is throttled to 1 Hz. */
    val baroReceiptMs: Long? = null,
    val rpmReceiptNanos: Long? = null,
    val rpmElapsedNanos: Long? = null,
    /** Each real motion report replaces its own decision. A null decision cannot qualify later. */
    internal val tripRpm: TripReading? = null,
    internal val tripSpeed: TripReading? = null,
    /** The inline parser and buffered collector use the same boundary for #251 pairs. */
    val peaksResetNanos: Long? = null,
    val highSpeed: ExtremeReceipt? = null,
    val speedRise: PendingRise? = null,
    val rpmRise: PendingRise? = null,
    val highOil: ExtremeReceipt? = null,
    val highBoost: ExtremeReceipt? = null,
    val oilHistory: TemperatureHistory? = null,
    val coolantHistory: TemperatureHistory? = null,
    val ambientHistory: TemperatureHistory? = null,
) {
    internal fun withRpm(previous: Double, rpm: Double, ms: Long, nanos: Long?, elapsed: Long?) = copy(
        baroReceiptMs = ms, rpmReceiptNanos = nanos, rpmElapsedNanos = elapsed, tripRpm = null,
        rpmRise = PendingRise.rpm(previous, this, rpm, ms, nanos, elapsed),
    )

    /** Invalidate both pairing clocks together. Live input freshness is independent of peak resets. */
    internal fun withoutAxisPair() = copy(
        lateralPeakReceipt = null, longitudinalPeakReceipt = null, gVector = null,
    )

    /** Keep the baseline so a held jump stays out of history, but require fresh evidence after a reset. */
    fun withoutConfirmation() = copy(
        highSpeed = null, highOil = null, highBoost = null,
        speedRise = speedRise?.reset(), rpmRise = rpmRise?.reset(),
        oilHistory = oilHistory?.copy(pending = null),
        coolantHistory = coolantHistory?.copy(pending = null),
        ambientHistory = ambientHistory?.copy(pending = null, alternatePending = null),
    )
}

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
    val barometricPressure: Double = 0.0,  // 0x090 byte 2 × 0.5 kPa absolute, same receipt as RPM
    val commandedAfr: Double = 0.0,        // 0xF444 (PID 44): 0-2 lambda
    val o2Voltage: Double = 0.0,           // 0xF415 (PID 15): 0-1.275 V
    val afrSensor1: Double = 0.0,          // 0xF434: wideband AFR (same source as afrActual)

    // ── Engine (OBD Mode 22 — Ford Enhanced) ────────────────
    val chargeAirTempC: Double = -99.0,     // Legacy PCM 0x0461 only. Never filled by IAT2.
    val manifoldChargeTempC: Double = -99.0, // IAT2, PCM 0x03CA (#270). Exact location unconfirmed.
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

    // #222: PCM 0x03EF has no verified identity. Raw unsigned 16-bit, no scale, -1 until received.
    val pcm03EfRaw: Double = -1.0,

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
    val ambientTempC: Double = -99.0,  // CAN 0x340 or accepted 0x1A4, -99 before reception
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
    val cabinTempC: Double = -99.0,        // 0x22DD04: B4-40 °C (interior)
    val batteryChargingVoltageDesired: Double = -1.0, // 0x411D: charging system target voltage (V)
    val batteryCurrentA: Double = -999.0,  // 0x4090: ((A*256+B)/16)-512 amps (signed: + = charging, - = discharging); -999 = not yet polled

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
     * that when the clock is corrected backwards (#716). [READINGS_ID] identifies the reset that began these readings.
     * A parser copies it with the snapshot. It has no wall-clock stamp and is never shown or exported.
     */
    val decodeSeq: Map<String, Long> = emptyMap(),
    /** Live link ordering only. Simulations without transport receipts use their own clock. */
    val controlReceipts: ControlReceipts = ControlReceipts(),
) {
    /** A masked, unprogrammed or repeated sensor ID cannot identify a wheel (#518, #562). */
    internal fun hasUniqueTpmsSensor(id: Long): Boolean = id in 1L..0xFFFFFFFEL &&
        listOf(tpmsSensorIdLF, tpmsSensorIdRF, tpmsSensorIdRR, tpmsSensorIdLR).count { it == id } == 1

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

    internal fun acceptsReceipt(nanos: Long): Boolean =
        controlReceipts.userResetNanos?.let { nanos - it > 0L } ?: true

    companion object {
        internal const val READINGS_ID = "#readingsId"
        internal fun newReadings(): Map<String, Long> = mapOf(READINGS_ID to nextDecode())

        private val decodeCounter = java.util.concurrent.atomic.AtomicLong()
        /** The next decode's number: larger than every number given before in this process, whatever the clock reads. */
        internal fun currentDecodeSeq(): Long = decodeCounter.get()
        private fun nextDecode(): Long = decodeCounter.incrementAndGet()

        /**
         * Keep the maximum per tag for monotonic decode numbers. Wall-clock receipt
         * times can go backwards and must follow the selected value in [ObdMerge].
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
    val combinedG: Double? get() = controlReceipts.gVector?.magnitude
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
     * Returns null when warming up (with a description of what's still cold),
     * or an empty string when all thresholds are met (race ready).
     * Thresholds are conservative safe-margin values:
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

    /** TPMS valid checks */
    val hasTpmsData: Boolean get() =
        tirePressLF >= 0 || tirePressRF >= 0 || tirePressLR >= 0 || tirePressRR >= 0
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
        return tyreDifferencePsi(valid.max(), valid.min())
    }

    /** Session marks from this frame (#199). The same instance when nothing changed, as on most CAN frames. */
    fun withPeaksUpdated(canId: Int? = null, receivedNanos: Long? = null, elapsedNanos: Long? = null): VehicleState {
        val receipts = when (canId) {
            CanDecoder.ID_LAT_ACCEL, CanDecoder.ID_LONG_ACCEL -> {
                val lateral = canId == CanDecoder.ID_LAT_ACCEL
                val next = FrameReceipt(lastUpdate, receivedNanos, elapsedNanos)
                val other = if (lateral) controlReceipts.longitudinalPeakReceipt else controlReceipts.lateralPeakReceipt
                val vector = if (next.pairsWith(other)) {
                    // A fresh identity survives conflation even when the UI misses the unpaired
                    // frame or disconnect. Reuse it only across consecutive valid pairs.
                    val previous = controlReceipts.gVector
                    val continuity = previous?.takeIf { next.pairsWith(it.receipt) }?.continuity ?: Any()
                    GVector(lateralG, longitudinalG, next, continuity)
                } else null
                if (lateral) controlReceipts.copy(lateralPeakReceipt = next, gVector = vector)
                else controlReceipts.copy(longitudinalPeakReceipt = next, gVector = vector)
            }
            null -> { // Demo ticks supply both axes together.
                val vector = GVector(lateralG, longitudinalG, FrameReceipt(lastUpdate, null, null))
                if (vector == controlReceipts.gVector) controlReceipts else controlReceipts.copy(gVector = vector)
            }
            else -> controlReceipts
        }
        val current = if (receipts === controlReceipts) this else copy(controlReceipts = receipts)
        val marks = session.updatedFrom(current, canId)
        return if (marks === session) current else current.copy(session = marks)
    }

    // Simulated states stamp the frame's tags directly.
    internal val baroReceiptMs: Long? get() = controlReceipts.baroReceiptMs ?: fieldLastUpdateMs[CanDecoder.RPM_TAG]
    internal val speedReceiptMs: Long? get() = controlReceipts.speedReceiptMs ?: fieldLastUpdateMs[CanDecoder.SPEED_TAG]

    /** A wall-clock correction cannot make a queued or sleeping phone's old reading recent again.
     * Keep negative wall ages for diagnostics. Round elapsed age up so 2 s + 1 ns is already stale. */
    internal fun receiptAgeMs(now: Long, at: Long?, elapsedNow: Long?, elapsedAt: Long?): Long? {
        val wallAge = now - (at ?: return null)
        if (wallAge < 0 || elapsedAt == null) return wallAge
        val ns = (elapsedNow ?: android.os.SystemClock.elapsedRealtimeNanos()) - elapsedAt
        if (ns < 0) return -1L
        return max(wallAge, (ns + 999_999L) / 1_000_000L)
    }

    /** Include time in suspend where the field has its own elapsed receipt. */
    internal fun fieldAgeMs(tag: String, now: Long, elapsedNow: Long? = null): Long? {
        val frame = when (tag) {
            CanDecoder.THROTTLE_TAG -> controlReceipts.throttleReceipt
            CanDecoder.PEDAL_TAG -> controlReceipts.reverseReceipt
            CanDecoder.GEAR_TAG -> controlReceipts.gearReceipt
            CanDecoder.BRAKE_TAG -> controlReceipts.brakeReceipt
            CanDecoder.WHEELS_TAG -> controlReceipts.wheelsReceipt
            CanDecoder.STEERING_TAG -> controlReceipts.steeringReceipt
            CanDecoder.LAT_G_TAG -> controlReceipts.lateralReceipt
            CanDecoder.LONG_G_TAG -> controlReceipts.longitudinalReceipt
            else -> null
        }
        if (frame != null) return receiptAgeMs(now, frame.wallMs, elapsedNow, frame.elapsedNanos)
        val elapsedAt = when (tag) {
            CanDecoder.RPM_TAG -> return rpmAgeMs(now, elapsedNow)
            CanDecoder.SPEED_TAG -> return speedAgeMs(now, elapsedNow)
            "fuelLevelPct" -> controlReceipts.fuelElapsedNanos
            StartStop.TAG -> controlReceipts.startStopElapsedNanos
            // Live heat uses the last frame even while #251 waits for corroboration for history.
            "ptuTempC", BoostRule.CAN_TAG -> controlReceipts.boostElapsedNanos // 0x0F8
            "intakeTempC" -> controlReceipts.intakeElapsedNanos // 0x2F0
            "oilTempC" -> controlReceipts.boostElapsedNanos
                ?: controlReceipts.oilHistory?.takeIf { it.acceptedC == oilTempC }?.elapsedNanos
            "coolantTempC" -> controlReceipts.intakeElapsedNanos
                ?: controlReceipts.coolantHistory?.takeIf { it.acceptedC == coolantTempC }?.elapsedNanos
            "ambientTempC" -> controlReceipts.ambientElapsedNanos
                ?: controlReceipts.ambientHistory?.takeIf { it.acceptedC == ambientTempC }?.elapsedNanos
            else -> polledElapsedNanos(tag)
        }
        return receiptAgeMs(now, fieldLastUpdateMs[tag], elapsedNow, elapsedAt)
    }

    internal fun polledElapsedNanos(tag: String): Long? = when (tag) {
        MapF40b.TAG -> controlReceipts.mapElapsedNanos
        BoostRule.TIP_TAG -> controlReceipts.tipElapsedNanos
        "tipDesiredKpa" -> controlReceipts.targetElapsedNanos
        "wgdcDesired" -> controlReceipts.dutyElapsedNanos
        "etcAngleActual" -> controlReceipts.actualAngleElapsedNanos
        "etcAngleDesired" -> controlReceipts.desiredAngleElapsedNanos
        else -> controlReceipts.eventElapsedNanos[tag]
    }

    internal fun speedAgeMs(now: Long, elapsedNow: Long? = null) =
        receiptAgeMs(now, speedReceiptMs, elapsedNow, controlReceipts.speedElapsedNanos)

    /** RPM and barometer share the exact 0x090 receipt. The general field map can lag by a second. */
    internal fun rpmAgeMs(now: Long, elapsedNow: Long? = null) =
        receiptAgeMs(now, baroReceiptMs, elapsedNow, controlReceipts.rpmElapsedNanos)

    internal fun rpmForHistory(now: Long, elapsedNow: Long? = null): Double? =
        if (!isConnected || !recordRpm) null
        else rpmAgeMs(now, elapsedNow)?.takeIf { it in 0L..BoostRule.LINK_FRESH_MS }?.let { rpm }

    /** A queued speed receipt cannot borrow a later RPM, even within the same wall-clock millisecond. */
    internal fun rpmAtSpeed(now: Long, elapsedNow: Long? = null): Double? {
        val at = speedReceiptMs ?: return null
        val age = rpmAgeMs(at, controlReceipts.speedElapsedNanos) ?: return null
        if (age !in 0L..BoostRule.LINK_FRESH_MS) return null
        val speedNs = controlReceipts.speedReceiptNanos
        val rpmNs = controlReceipts.rpmReceiptNanos
        if (speedNs != null && rpmNs != null && speedNs - rpmNs !in 0L..BoostRule.LINK_FRESH_MS * 1_000_000L) return null
        return rpmForHistory(now, elapsedNow)
    }

    internal val speedSupported: Boolean get() = speedKph <= ExtremeReceipt.SPEED_KPH ||
        controlReceipts.highSpeed?.let { it.confirmed && it.value == speedKph } == true
    internal val recordSpeed: Boolean get() = speedSupported && controlReceipts.speedRise == null
    internal val recordRpm: Boolean get() = controlReceipts.rpmRise == null
    internal val boostSupported: Boolean get() = boostKpa < ExtremeReceipt.BOOST_STORED ||
        controlReceipts.highBoost?.let { it.confirmed && it.value == boostKpa } == true
    internal val oilSupported: Boolean get() = oilTempC <= ExtremeReceipt.OIL_C ||
        controlReceipts.highOil?.let { it.confirmed && it.value == oilTempC } == true

    // Recording only. The live gauge and heat warnings keep reading the unmodified temperature.
    internal val recordOil: Boolean get() = oilSupported && controlReceipts.oilHistory?.let { it.acceptedC == oilTempC } != false
    internal val recordCoolant: Boolean get() = controlReceipts.coolantHistory?.let { it.acceptedC == coolantTempC } != false

    /** The same ambient snapshot rule for drive points and both PERF finish paths (#251). */
    internal fun ambientForHistory(nowMs: Long, elapsedNow: Long? = null): Double {
        // The throttled display stamp can predate the receipt that confirmed this value.
        val history = controlReceipts.ambientHistory
        if (history != null && (ambientTempC != history.acceptedC || history.ms > nowMs)) return -99.0
        return if (tempAvail(ambientTempC, "ambientTempC", nowMs, elapsedNow) == TempAvail.AVAILABLE) ambientTempC else -99.0
    }

    fun withPeaksReset(atNanos: Long? = controlReceipts.peaksResetNanos): VehicleState = copy(
        session = SessionMarks(),
        controlReceipts = controlReceipts.withoutConfirmation().withoutAxisPair().copy(peaksResetNanos = atNanos),
    )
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
        /** Receipt of 0x2D8. Every transport receipt renews the report, including identical frames. */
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
            if (!vs.isConnected) return null
            val age = vs.fieldAgeMs(TAG, nowMs) ?: return null
            return if (age in 0L..FRESH_MS) vs.startStop.latched else null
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
 * by [VehicleState.withPeaksUpdated] and [LiveTelemetry.onObdReply], reset by [VehicleState.withPeaksReset].
 * Never copy the session marks from an OBD snapshot.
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
    fun updatedFrom(vs: VehicleState, canId: Int? = null): SessionMarks {
        // A queued or unrelated frame must not restore a held peak after the user clears peaks.
        // Demo ticks provide a whole snapshot, live CAN frames have an individual source.
        fun from(id: Int) = canId == null || id == canId
        fun temp(peak: Double, v: Double) = if (v > -90) max(peak, v) else peak
        // Only simulated ticks include tyre pressures. Live pressures arrive via onObdReply.
        fun start(start: Double, v: Double) = if (canId == null && start < 0 && v > 0) v else start
        val next = SessionMarks(
            peakRpm = if (from(CanDecoder.ID_ENGINE_RPM) && vs.recordRpm) max(peakRpm, vs.rpm) else peakRpm,
            peakSpeedKph = if (from(CanDecoder.ID_SPEED) && vs.recordSpeed) max(peakSpeedKph, vs.speedKph) else peakSpeedKph,
            peakLateralG = if (from(CanDecoder.ID_LAT_ACCEL)) max(peakLateralG, abs(vs.lateralG)) else peakLateralG,
            peakLongitudinalG = if (from(CanDecoder.ID_LONG_ACCEL)) max(peakLongitudinalG, abs(vs.longitudinalG)) else peakLongitudinalG,
            peakOilTempC = if (from(CanDecoder.ID_ENGINE_TEMPS) && vs.recordOil) temp(peakOilTempC, vs.oilTempC) else peakOilTempC,
            peakCoolantTempC = if (from(CanDecoder.ID_COOLANT) && vs.recordCoolant) temp(peakCoolantTempC, vs.coolantTempC) else peakCoolantTempC,
            peakRduTempC = if (canId == null) temp(peakRduTempC, vs.rduTempC) else peakRduTempC,
            peakPtuTempC = if (from(CanDecoder.ID_ENGINE_TEMPS)) temp(peakPtuTempC, vs.ptuTempC) else peakPtuTempC,
            peakChargeAirTempC = if (canId == null) temp(peakChargeAirTempC, vs.chargeAirTempC) else peakChargeAirTempC,
            tireStartLF = start(tireStartLF, vs.tirePressLF),
            tireStartRF = start(tireStartRF, vs.tirePressRF),
            tireStartLR = start(tireStartLR, vs.tirePressLR),
            tireStartRR = start(tireStartRR, vs.tirePressRR),
            gReach = gReach.afterFrame(vs, canId),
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
