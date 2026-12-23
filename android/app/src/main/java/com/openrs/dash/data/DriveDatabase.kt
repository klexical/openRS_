package com.openrs.dash.data

import android.content.Context
import com.openrs.dash.can.CanDecoder
import androidx.room.*
import androidx.room.migration.Migration

// ═══════════════════════════════════════════════════════════════════════════
// DRIVE HISTORY — Room entities, DAO, and database (replaces SessionDatabase)
// ═══════════════════════════════════════════════════════════════════════════

@Entity(tableName = "drives")
data class DriveEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val startTime: Long,                        // epoch millis
    val endTime: Long = 0,                      // 0 = still active
    val name: String? = null,                   // user-assigned drive name
    val hasGps: Boolean = true,                 // false for legacy migrated sessions
    val sessionId: Long = 0,                    // links to diagnostic session (for unified export)
    val distanceKm: Double = 0.0,
    val avgSpeedKph: Double = 0.0,
    val maxSpeedKph: Double = 0.0,
    val peakRpm: Int = 0,
    val peakBoostPsi: Double = 0.0,
    val peakOilTempC: Double = -99.0,
    val peakCoolantTempC: Double = -99.0,
    val peakLateralG: Double = 0.0,
    val fuelUsedL: Double = 0.0,
    val startFuelPct: Double = 0.0,
    val totalFrames: Long = 0,
    val driveModeBreakdown: String = "{}",      // JSON map: {"Normal":0.6,"Sport":0.3}
    val weatherSummary: String? = null,
    val startOilTempC: Double = -99.0,
    val endOilTempC: Double = -99.0,
    val startCoolantTempC: Double = -99.0,
    val endCoolantTempC: Double = -99.0,
    val tags: String = "",                        // comma-separated: "TRACK,SPIRITED"
    // The removed aggression score (#790): no longer written or read. The column stays, since dropping it needs a migration
    val aggressionScore: Int = 0,
    // ── Fuel economy (v8) ───────────────────────────────────
    val avgFuelL100km: Double = 0.0,
    val avgFuelMpg: Double = 0.0,
    // ── Thermal peaks (v8) ──────────────────────────────────
    val thermalPeaksJson: String? = null,          // JSON: per-sensor peak temps + climb rates
    // ── Fuel trim drift (v11) — warm-engine averages of fresh STFT/LTFT polls ──
    val avgStftPct: Double? = null,                // null = no qualifying samples
    val avgLtftPct: Double? = null,
    val trimSamples: Int = 0,
    // ── Knock pulls (v12) — WOT pulls and pulls with KR > 0 (#174); null = pre-v12 drive ──
    val pullCount: Int? = null,
    val knockPullCount: Int? = null,
    // ── Boost provenance (v13) — null = recorded before the rc.7 boost source rule; never backfilled ──
    val peakBoostSource: String? = null,           // BoostSource name of the reading that set peakBoostPsi
    val boostPolicy: String? = null,               // BoostRule.POLICY the drive was recorded under
    // ── Oil / PTU mapping (v14) — OilPtuMapping.CURRENT for new drives; null = recorded before the #229 correction
    //    (unknown), never backfilled ──
    val oilPtuMapping: String? = null,
    /** GPS distance covered by the stored average. Null on older rows with session-wide economy. */
    val fuelSpanKm: Double? = null
)

@Entity(
    tableName = "drive_points",
    foreignKeys = [ForeignKey(
        entity = DriveEntity::class,
        parentColumns = ["id"],
        childColumns = ["driveId"],
        onDelete = ForeignKey.CASCADE
    )],
    indices = [Index("driveId")]
)
data class DrivePointEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val driveId: Long,
    val timestamp: Long,                        // epoch millis
    val lat: Double,
    val lng: Double,
    // ── Drivetrain ────────────────────────────────────────────
    val speedKph: Double = 0.0,
    val rpm: Int = 0,
    val gear: String = "",
    val boostPsi: Double = 0.0,
    // ── Temperatures ─────────────────────────────────────────
    val coolantTempC: Double = -99.0,
    val oilTempC: Double = -99.0,
    val ambientTempC: Double = -99.0,
    val rduTempC: Double = -99.0,
    val ptuTempC: Double = -99.0,
    // ── Fuel ─────────────────────────────────────────────────
    val fuelLevelPct: Double = -1.0,
    // ── Dynamics ─────────────────────────────────────────────
    val lateralG: Double = 0.0,
    val throttlePct: Double = 0.0,
    // ── Context ──────────────────────────────────────────────
    val driveMode: String = "Normal",
    // ── Wheel speeds (km/h) ──────────────────────────────────
    val wheelSpeedFL: Double = 0.0,
    val wheelSpeedFR: Double = 0.0,
    val wheelSpeedRL: Double = 0.0,
    val wheelSpeedRR: Double = 0.0,
    // ── TPMS (BCM Mode 22, polled ~30 s) ─────────────────────
    val tirePressLF: Double = -1.0,
    val tirePressRF: Double = -1.0,
    val tirePressLR: Double = -1.0,
    val tirePressRR: Double = -1.0,
    val tireTempLF: Double = -99.0,
    val tireTempRF: Double = -99.0,
    val tireTempLR: Double = -99.0,
    val tireTempRR: Double = -99.0,
    // ── Extended dynamics (v5) ───────────────────────────────
    val longitudinalG: Double = 0.0,
    val brakePressure: Double = 0.0,
    val steeringAngle: Double = 0.0,
    // ── Boost sweep (v10) — TIP actual, target, WGDC ─────────
    val tipActualKpa: Double = 0.0,          // PCM DID 0x033E
    val boostTargetKpa: Double = 0.0,        // PCM DID 0x0466 (TIP desired)
    val wgdcPct: Double = 0.0,               // PCM DID 0x0462 (wastegate duty cycle)
    // ── Race readiness ───────────────────────────────────────
    val isRaceReady: Boolean = false,
    // ── Boost provenance (v13) — null = recorded before the rc.7 rule (source unknown, no baro) ──
    val boostSource: String? = null,         // BoostSource name; NONE = no fresh source (boostPsi not a reading)
    val baroKpa: Double? = null,             // measured baro (0x090) at the sample, when available
    // ── MAP (v15, #271) — PCM 0xF40B, kPa absolute, only from a fresh decode; null = none at this point or recorded before v15
    //    (never backfilled). 255 is the byte's ceiling: a saturated value, not a measurement (MapF40b.isSaturated) ──
    val mapKpa: Double? = null,
    // ── Car values with no current reading at this point (v16, #722): [PointGap] bits; null = recorded before v16, when a
    //    held value was stored as if current (never backfilled). A value whose bit is set is not a reading ──
    val noReading: Int? = null
) {
    companion object {
        /**
         * [speedKph] when the point has no current speed (#515): no 0x130 frame within the link limit
         * ([DriveState.freshSpeedKph]). Points recorded before #515 always hold a value. Read through [speedReadingKph].
         */
        const val NO_SPEED = -1.0
    }
}

/**
 * Which of a drive point's car values had no current reading when it was recorded (#722, the owner's decision: a stored
 * value is a current reading or empty). VehicleState holds each value's last decode for as long as no new frame
 * arrives; a point records a value only while its frame's receipt stamp is at most [BoostRule.LINK_FRESH_MS] old, and
 * otherwise sets the value's bit here and stores the column's neutral value. Tyre pressures and temperatures have their
 * own "not received" values (−1, −99) and use those instead of a bit ([TYRE_FRESH_MS], the TYRES panel's limit).
 * Every reader of these columns goes through the `…Reading()` functions below.
 */
object PointGap {
    const val RPM = 1
    const val THROTTLE = 1 shl 1
    const val LAT_G = 1 shl 2
    const val LONG_G = 1 shl 3
    const val WHEELS = 1 shl 4
    const val BRAKE = 1 shl 5
    const val STEERING = 1 shl 6
    const val GEAR = 1 shl 7

    /** A polled tyre reading is current for this long (the rule of `tyreView`, TPMS poll about every 30 s). */
    const val TYRE_FRESH_MS = 60_000L

    private fun current(vs: VehicleState, tag: String, nowMs: Long, elapsedNow: Long? = null): Boolean =
        currentAge(vs.fieldAgeMs(tag, nowMs, elapsedNow))

    // Live gauges also require a connected link. Recording keeps its existing per-frame rule.
    private fun throttleTag(vs: VehicleState) =
        if (vs.throttleHasSource) CanDecoder.THROTTLE_TAG else CanDecoder.PEDAL_TAG

    // Exact receipts decide age even when equal reports share the throttled display stamp.
    // A live digit or shift warning does not wait for the history rise check.
    private fun currentAge(age: Long?) = age != null && age in 0L..BoostRule.LINK_FRESH_MS

    internal fun liveSpeed(vs: VehicleState, now: Long, elapsedNow: Long? = null): Double? =
        vs.speedKph.takeIf { vs.isConnected && currentAge(vs.speedAgeMs(now, elapsedNow)) }

    internal fun liveFuel(vs: VehicleState, now: Long, elapsedNow: Long? = null): Double? =
        vs.fuelLevelPct.takeIf { vs.isConnected && it > 0 && currentAge(vs.fieldAgeMs("fuelLevelPct", now, elapsedNow)) }

    internal fun liveRpm(vs: VehicleState, now: Long, elapsedNow: Long? = null): Double? =
        vs.rpm.takeIf { vs.isConnected && currentAge(vs.rpmAgeMs(now, elapsedNow)) }

    /** A resumed stream can skip the unavailable UI frame. Check each receipt against its own predecessor. */
    internal data class GearReading(
        val display: String, val source: String, val at: Long, val speedAt: Long? = null,
        val rpmElapsed: Long? = null, val speedElapsed: Long? = null,
        val receiptNanos: Long? = null,
    ) {
        private fun continuous(old: Long?, next: Long?) =
            if (old == null || next == null) old == next else next - old in 0L..BoostRule.LINK_FRESH_MS * 1_000_000L

        fun follows(previous: GearReading): Boolean =
            source == previous.source && at - previous.at in 0L..BoostRule.LINK_FRESH_MS &&
                continuous(previous.rpmElapsed, rpmElapsed) && continuous(previous.speedElapsed, speedElapsed) &&
                (speedAt == null || (previous.speedAt != null && speedAt - previous.speedAt in 0L..BoostRule.LINK_FRESH_MS))
    }

    /** Prefer a current direct report. Reverse comes from 0x080, otherwise the estimate needs RPM and speed. */
    internal fun gearReading(vs: VehicleState, now: Long, elapsedNow: Long? = null): GearReading? {
        if (!vs.isConnected) return null
        val source = when {
            vs.gear > 7 -> return null
            vs.gear > 0 -> CanDecoder.GEAR_TAG
            vs.reverseStatus -> CanDecoder.PEDAL_TAG
            else -> CanDecoder.RPM_TAG
        }
        if (source != CanDecoder.RPM_TAG) {
            val receipt = if (source == CanDecoder.GEAR_TAG) vs.controlReceipts.gearReceipt else vs.controlReceipts.reverseReceipt
            val at = receipt?.wallMs ?: vs.fieldLastUpdateMs[source] ?: return null
            if (!currentAge(vs.receiptAgeMs(now, at, elapsedNow, receipt?.elapsedNanos))) return null
            return GearReading(vs.gearDisplay, source, at, receiptNanos = receipt?.nanos)
        }
        // Live gear retains the extreme-speed rule, independently of rise confirmation.
        if (!vs.speedSupported || liveRpm(vs, now, elapsedNow) == null || liveSpeed(vs, now, elapsedNow) == null) return null
        return GearReading(vs.gearDisplay, source, vs.baroReceiptMs ?: return null, vs.speedReceiptMs ?: return null,
            vs.controlReceipts.rpmElapsedNanos, vs.controlReceipts.speedElapsedNanos)
    }

    internal fun liveGear(vs: VehicleState, now: Long): String? = gearReading(vs, now)?.display

    internal fun liveBrake(vs: VehicleState, now: Long): Double? =
        vs.brakePressure.takeIf { vs.isConnected && current(vs, CanDecoder.BRAKE_TAG, now) }

    internal fun liveThrottle(vs: VehicleState, now: Long): Double? =
        vs.throttleOrPedalPct.takeIf { vs.isConnected && current(vs, throttleTag(vs), now) }

    /** The point and research row share one decision. Zero is neutral, null is unavailable. */
    internal class Motion(val rpm: Double?, val speedKph: Double?, val gear: Int? = null)

    internal fun motion(
        vs: VehicleState, nowMs: Long, elapsedNow: Long?,
        rpm: Double? = vs.rpmForHistory(nowMs, elapsedNow),
        speedKph: Double? = DriveState.freshSpeedKph(vs, nowMs, elapsedNow),
        acceptsReport: (GearReading) -> Boolean = { true },
    ): Motion {
        // A held independent indication still selects its source. If it expired we cannot
        // infer that reverse was released or substitute an RPM/speed estimate.
        val gear = when {
            vs.gear > 0 || vs.reverseStatus -> gearReading(vs, nowMs, elapsedNow)?.takeIf(acceptsReport)
                ?.let { if (vs.gear > 0) vs.gear else vs.derivedGear }
            rpm != null && speedKph != null -> vs.derivedGear
            else -> null
        }
        return Motion(rpm, speedKph, gear)
    }

    /** The bits of the values [vs] holds no current reading of at [nowMs]. */
    fun of(vs: VehicleState, nowMs: Long, elapsedNow: Long? = null): Int =
        of(vs, nowMs, motion(vs, nowMs, elapsedNow), elapsedNow)

    internal fun of(vs: VehicleState, nowMs: Long, motion: Motion, elapsedNow: Long? = null): Int {
        var bits = 0
        if (motion.rpm == null) bits = bits or RPM
        // throttleOrPedalPct: 0x076 where the car sends it, else the pedal (0x080)
        if (!current(vs, throttleTag(vs), nowMs, elapsedNow)) bits = bits or THROTTLE
        if (!current(vs, CanDecoder.LAT_G_TAG, nowMs, elapsedNow)) bits = bits or LAT_G
        if (!current(vs, CanDecoder.LONG_G_TAG, nowMs, elapsedNow)) bits = bits or LONG_G
        if (!current(vs, CanDecoder.WHEELS_TAG, nowMs, elapsedNow)) bits = bits or WHEELS
        if (!current(vs, CanDecoder.BRAKE_TAG, nowMs, elapsedNow)) bits = bits or BRAKE
        if (!current(vs, CanDecoder.STEERING_TAG, nowMs, elapsedNow)) bits = bits or STEERING
        if (motion.gear == null) bits = bits or GEAR
        return bits
    }

    /** True when the tyre reading stamped [tag] is current at [nowMs]. */
    fun tyreCurrent(vs: VehicleState, tag: String, nowMs: Long, elapsedNow: Long? = null): Boolean =
        vs.isConnected && (vs.fieldLastUpdateMs[tag] ?: 0L) > 0L &&
            vs.fieldAgeMs(tag, nowMs, elapsedNow)?.let { it in 0L..TYRE_FRESH_MS } == true
}

private fun DrivePointEntity.has(bit: Int): Boolean = noReading?.let { it and bit == 0 } ?: true

/** The point's car values as readings (#722): null when the point was recorded with no current reading of the value. */
fun DrivePointEntity.rpmReading(): Int? = rpm.takeIf { has(PointGap.RPM) }

/** A valid PCM command, including zero. Older recordings can contain an out-of-range byte or the −1 sentinel. */
fun DrivePointEntity.wgdcReading(): Double? = wgdcPct.takeIf { it in 0.0..100.0 }

/**
 * Migration 9→10 filled all three sweep columns with zeros. With no other evidence we
 * cannot tell that pattern from measured zero duty. A non-default sweep value (even the
 * missing-duty sentinel) or later provenance dates the drive. Each reading still needs
 * its own range check.
 */
fun List<DrivePointEntity>.hasWgdcSeries(): Boolean =
    any { it.wgdcReading() != null } && any {
        it.wgdcPct != 0.0 || it.tipActualKpa > 0.0 || it.boostTargetKpa > 0.0 ||
            it.boostSource != null || it.baroKpa != null || it.mapKpa != null || it.noReading != null
    }
fun DrivePointEntity.throttleReading(): Double? = throttlePct.takeIf { has(PointGap.THROTTLE) }
fun DrivePointEntity.lateralGReading(): Double? = lateralG.takeIf { has(PointGap.LAT_G) }
fun DrivePointEntity.longitudinalGReading(): Double? = longitudinalG.takeIf { has(PointGap.LONG_G) }
fun DrivePointEntity.brakeReading(): Double? = brakePressure.takeIf { has(PointGap.BRAKE) }
fun DrivePointEntity.steeringReading(): Double? = steeringAngle.takeIf { has(PointGap.STEERING) }
/** The gear text; null when it was not known at the point (older points hold "" for that). */
fun DrivePointEntity.gearReading(): String? = gear.takeIf { has(PointGap.GEAR) && it.isNotEmpty() }
/** True when the point holds its four wheel speeds as readings. */
fun DrivePointEntity.hasWheelSpeeds(): Boolean = has(PointGap.WHEELS)

/** The point's speed as a reading (#515): null when it was recorded with no current 0x130 speed ([DrivePointEntity.NO_SPEED]). */
fun DrivePointEntity.speedReadingKph(): Double? = speedKph.takeIf { it >= 0.0 }

/**
 * Which of a drive's stored points the car stood still at (#442), for drawing: a stored speed of exactly 0, read as a
 * current 0x130 reading. A point from v16 on (`noReading` set, #722) stores a speed only from a current frame (else
 * [DrivePointEntity.NO_SPEED], never parked). An older point always holds a value, so there a 0 counts only when the
 * points show the car's speed (some point above 0): a car that never sent 0x130 stored 0 everywhere, and its route is
 * drawn as recorded. The stored points themselves are never changed.
 */
fun parkedPoints(points: List<DrivePointEntity>): BooleanArray {
    val speedSeen = points.any { it.speedKph > 0.0 }
    return BooleanArray(points.size) { i -> points[i].let { it.speedKph == 0.0 && (it.noReading != null || speedSeen) } }
}

// ═══════════════════════════════════════════════════════════════════════════
// DTC HISTORY — persisted scan results for trending and comparison
// ═══════════════════════════════════════════════════════════════════════════

@Entity(tableName = "dtc_scans")
data class DtcScanEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val timestamp: Long,           // epoch millis
    val moduleCount: Int,          // number of modules queried
    val totalCodes: Int,           // total DTCs found
    val scanDurationMs: Long = 0,  // how long the scan took
    val moduleStatuses: String = "{}" // JSON: {"PCM":"OK","AWD":"TIMEOUT",...}
)

@Entity(
    tableName = "dtc_codes",
    foreignKeys = [ForeignKey(
        entity = DtcScanEntity::class,
        parentColumns = ["id"],
        childColumns = ["scanId"],
        onDelete = ForeignKey.CASCADE
    )],
    indices = [Index("scanId"), Index("code")]
)
data class DtcCodeEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val scanId: Long,
    val module: String,
    val code: String,
    val description: String,
    val status: String,            // "ACTIVE", "PENDING", "PERMANENT", "UNKNOWN"
    val freezeFrameJson: String? = null,  // reserved for freeze frame data
    val failureType: Int? = null,  // v13: ISO 14229 DTC low byte (FORScan "-1C"); null = pre-v13 row (unknown)
    val warningLamp: Boolean? = null   // v17: status bit 7, the module asks for a warning lamp; null = pre-v17 row (not known)
)

// ═══════════════════════════════════════════════════════════════════════════
// LAP TIMER — persisted lap results linked to drives
// ═══════════════════════════════════════════════════════════════════════════

@Entity(tableName = "lap_sessions")
data class LapSessionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val driveId: Long,                      // FK to drives (not enforced — drive may be deleted)
    val startFinishLat: Double,
    val startFinishLng: Double,
    val startFinishBearing: Float,
    val createdAt: Long                     // epoch millis
)

@Entity(
    tableName = "laps",
    foreignKeys = [ForeignKey(
        entity = LapSessionEntity::class,
        parentColumns = ["id"],
        childColumns = ["sessionId"],
        onDelete = ForeignKey.CASCADE
    )],
    indices = [Index("sessionId")]
)
data class LapEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val sessionId: Long,
    val lapNumber: Int,
    val lapTimeMs: Long,
    val peakRpm: Int = 0,
    val peakBoostPsi: Double = 0.0,
    val peakLateralG: Double = 0.0,
    val peakSpeedKph: Double = 0.0
)

// ═══════════════════════════════════════════════════════════════════════════
// PERFORMANCE RUNS — persisted 0-60 / 0-100 timer results
// ═══════════════════════════════════════════════════════════════════════════

@Entity(tableName = "perf_runs")
data class PerfRunEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val driveId: Long? = null,              // FK to drives (nullable — may run without recording)
    val timestamp: Long,                    // epoch millis
    val zeroTo60Ms: Long,
    val zeroTo100Ms: Long? = null,
    val peakRpm: Double = 0.0,
    val peakBoostPsi: Double = 0.0,
    val launchRpm: Double = 0.0,
    val densityAltFt: Double? = null,
    val ambientTempC: Double = -99.0,
    /** Null for legacy runs, whose default zero is indistinguishable from an observed zero. */
    val rpmGaps: Int? = null,
) {
    private fun reading(value: Double, bit: Int): Double? =
        value.takeIf { if (rpmGaps == null) it > 0.0 else rpmGaps and bit == 0 }

    fun launchRpmReading(): Double? = reading(launchRpm, LAUNCH_MISSING)
    fun peakRpmReading(): Double? = reading(peakRpm, PEAK_MISSING)

    companion object {
        internal const val LAUNCH_MISSING = 1
        internal const val PEAK_MISSING = 2
    }
}

/** Manual and automatic finishes preserve exactly the same gaps. */
internal fun PerformanceTimer.TimerResult.toPerfRun(driveId: Long?, timestamp: Long, ambientTempC: Double) =
    PerfRunEntity(
        driveId = driveId,
        timestamp = timestamp,
        zeroTo60Ms = zeroTo60Ms,
        zeroTo100Ms = zeroTo100Ms,
        peakRpm = peakRpm ?: 0.0,
        peakBoostPsi = 0.0,  // perf_runs has no boost source column (#207). Exports omit this field.
        launchRpm = launchRpm ?: 0.0,
        ambientTempC = ambientTempC,
        rpmGaps = (if (launchRpm == null) PerfRunEntity.LAUNCH_MISSING else 0) or
            (if (peakRpm == null) PerfRunEntity.PEAK_MISSING else 0),
    )

// ═══════════════════════════════════════════════════════════════════════════
// DRIVE BOOKMARKS — user-placed markers during recording
// ═══════════════════════════════════════════════════════════════════════════

@Entity(
    tableName = "drive_bookmarks",
    foreignKeys = [ForeignKey(
        entity = DriveEntity::class,
        parentColumns = ["id"],
        childColumns = ["driveId"],
        onDelete = ForeignKey.CASCADE
    )],
    indices = [Index("driveId")]
)
data class DriveBookmarkEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val driveId: Long,
    val timestamp: Long,                     // epoch millis
    val lat: Double,
    val lng: Double,
    val label: String = "",                  // optional user label
    val speedKph: Double = 0.0,
    val rpm: Int = 0,
    val boostPsi: Double = 0.0
)

// ═══════════════════════════════════════════════════════════════════════════
// KNOCK EVENTS — PCM DID 0x03EC retard captures during a drive (v10)
// ═══════════════════════════════════════════════════════════════════════════

@Entity(
    tableName = "knock_events",
    foreignKeys = [ForeignKey(
        entity = DriveEntity::class,
        parentColumns = ["id"],
        childColumns = ["driveId"],
        onDelete = ForeignKey.CASCADE
    )],
    indices = [Index("driveId")]
)
data class KnockEventEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val driveId: Long,
    val timestamp: Long,                     // epoch millis
    val krDeg: Double,                       // ignition retard (positive = pulled timing)
    val rpm: Int,                          // −1 if a sudden RPM rise was unconfirmed (#251)
    val boostPsi: Double,
    val iatC: Double = -99.0,                // intake air temp at the event
    val throttlePct: Double = 0.0,
    val gearEst: Int = 0,                    // derived gear estimate (0 = unknown)
    val lat: Double? = null,                 // optional GPS fix at the event
    val lng: Double? = null,
    val cylinder: Int = 0,                   // 1-4 (v11); 0 = legacy v10 row (cyl 1 only)
    val boostSource: String? = null          // v13: BoostSource of boostPsi; null = pre-v13 row
) {
    companion object {
        /** Minimum retard (deg, positive = pulled timing) recorded as a knock event. */
        const val KNOCK_MIN_DEG = 0.1
    }
}

/** Row shape for pull-count queries (#174). */
data class PullTotals(val total: Int?, val knocked: Int?)

@Dao
interface DriveDao {
    // ── Drive lifecycle ──────────────────────────────────────
    @Insert
    fun insertDrive(drive: DriveEntity): Long

    @Update
    fun updateDrive(drive: DriveEntity)

    @Query("SELECT * FROM drives WHERE id = :id")
    fun getDrive(id: Long): DriveEntity?

    @Query("SELECT * FROM drives ORDER BY startTime DESC LIMIT :limit")
    fun getRecentDrives(limit: Int = 50): List<DriveEntity>

    /** TRIP's history (#228): re-emits on every write to `drives` — a drive started, its end written, renamed, deleted. */
    @Query("SELECT * FROM drives ORDER BY startTime DESC LIMIT :limit")
    fun observeRecentDrives(limit: Int = 50): kotlinx.coroutines.flow.Flow<List<DriveEntity>>

    /** The newest drive that has ended: what GARAGE's Export logs adds when no drive is being recorded (#708). */
    @Query("SELECT * FROM drives WHERE endTime > 0 ORDER BY startTime DESC LIMIT 1")
    fun latestFinishedDrive(): DriveEntity?

    @Query("SELECT * FROM drives WHERE endTime > 0 ORDER BY startTime DESC LIMIT 1")
    fun observeLatestFinishedDrive(): kotlinx.coroutines.flow.Flow<DriveEntity?>

    @Query("SELECT COUNT(*) FROM drives")
    fun getDriveCount(): Int

    @Query("DELETE FROM drives WHERE id IN (SELECT id FROM drives ORDER BY startTime ASC LIMIT :count)")
    fun deleteOldestDrives(count: Int)

    @Query("DELETE FROM drives WHERE id = :id")
    fun deleteDrive(id: Long)

    /**
     * Lap sessions whose drive is gone — lap_sessions has no foreign key to drives, so deleting a drive left its
     * lap sessions behind (their laps cascade from here). Call after any drive deletion.
     */
    @Query("DELETE FROM lap_sessions WHERE driveId NOT IN (SELECT id FROM drives)")
    fun deleteOrphanLapSessions()

    @Query("UPDATE drives SET name = :name WHERE id = :id")
    fun updateDriveName(id: Long, name: String?)

    @Query("UPDATE drives SET tags = :tags WHERE id = :id")
    fun updateDriveTags(id: Long, tags: String)

    /**
     * Drives whose endTime is still 0 — i.e. they were active (recording or
     * paused) when the app was killed or crashed. The in-memory recorder
     * state is lost at app restart, so these need to be finalized on the
     * next launch to keep "endTime == 0" meaning "truly in progress."
     */
    @Query("SELECT * FROM drives WHERE endTime = 0 ORDER BY startTime DESC")
    fun getUnfinishedDrives(): List<DriveEntity>

    /** Max point timestamp for a drive — used to close out an orphan cleanly. */
    @Query("SELECT MAX(timestamp) FROM drive_points WHERE driveId = :driveId")
    fun getLastPointTimestamp(driveId: Long): Long?

    // ── Drive points (telemetry at ~1 Hz) ────────────────────
    @Insert
    fun insertPoints(points: List<DrivePointEntity>)

    @Query("SELECT * FROM drive_points WHERE driveId = :driveId ORDER BY timestamp")
    fun getPoints(driveId: Long): List<DrivePointEntity>

    @Query("SELECT COUNT(*) FROM drive_points WHERE driveId = :driveId")
    fun getPointCount(driveId: Long): Int

    @Query("SELECT * FROM drive_points WHERE driveId = :driveId ORDER BY timestamp DESC LIMIT :limit")
    fun getRecentPoints(driveId: Long, limit: Int): List<DrivePointEntity>

    // ── Legacy session pruning (kept during migration period) ──
    @Query("DELETE FROM snapshots WHERE sessionId IN (SELECT id FROM sessions WHERE startTime < :cutoff)")
    fun deleteOldSnapshots(cutoff: Long)

    @Query("DELETE FROM sessions WHERE startTime < :cutoff")
    fun deleteOldSessions(cutoff: Long)

    // ── "Clear saved logs" (#767): the connection history, but the newest connection's row while it is still open ──
    @Query("DELETE FROM snapshots WHERE sessionId NOT IN (SELECT id FROM sessions WHERE endTime = 0 ORDER BY id DESC LIMIT 1)")
    fun deleteEndedSessionSnapshots()

    @Query("DELETE FROM sessions WHERE id NOT IN (SELECT id FROM sessions WHERE endTime = 0 ORDER BY id DESC LIMIT 1)")
    fun deleteEndedSessions()

    // ── DTC history ────────────────────────────────────────────
    @Insert
    fun insertDtcScan(scan: DtcScanEntity): Long

    @Insert
    fun insertDtcCodes(codes: List<DtcCodeEntity>)

    @Query("SELECT * FROM dtc_scans ORDER BY timestamp DESC LIMIT :limit")
    fun getRecentDtcScans(limit: Int = 20): List<DtcScanEntity>

    @Query("SELECT * FROM dtc_codes WHERE scanId = :scanId")
    fun getDtcCodes(scanId: Long): List<DtcCodeEntity>

    @Query("SELECT * FROM dtc_codes WHERE code = :code ORDER BY scanId DESC")
    fun getCodeHistory(code: String): List<DtcCodeEntity>

    @Query("SELECT DISTINCT code FROM dtc_codes ORDER BY code")
    fun getAllKnownCodes(): List<String>

    @Query("SELECT COUNT(*) FROM dtc_scans")
    fun getDtcScanCount(): Int

    @Query("DELETE FROM dtc_scans WHERE id IN (SELECT id FROM dtc_scans ORDER BY timestamp ASC LIMIT :count)")
    fun deleteOldestDtcScans(count: Int)

    /** "Clear saved logs" (#767): the fault-code scan history; each scan's codes go with it (ON DELETE CASCADE). */
    @Query("DELETE FROM dtc_scans")
    fun deleteAllDtcScans()

    /** Get codes from the most recent scan (for diff comparison). */
    @Query("SELECT dc.* FROM dtc_codes dc INNER JOIN dtc_scans ds ON dc.scanId = ds.id ORDER BY ds.timestamp DESC LIMIT 500")
    fun getLastScanCodes(): List<DtcCodeEntity>

    // ── Lap timer history ─────────────────────────────────────
    @Insert
    fun insertLapSession(session: LapSessionEntity): Long

    @Insert
    fun insertLaps(laps: List<LapEntity>)

    /** A drive's other lap sessions: the one just written ([keepId]) replaces them (#512, lap checkpoint and STOP). */
    @Query("DELETE FROM lap_sessions WHERE driveId = :driveId AND id != :keepId")
    fun deleteLapSessionsForDriveExcept(driveId: Long, keepId: Long)

    @Query("DELETE FROM lap_sessions WHERE id = :id")
    fun deleteLapSessionById(id: Long)

    @Query("SELECT * FROM lap_sessions WHERE driveId = :driveId ORDER BY createdAt DESC")
    fun getLapSessionsForDrive(driveId: Long): List<LapSessionEntity>

    @Query("SELECT * FROM laps WHERE sessionId = :sessionId ORDER BY lapNumber")
    fun getLaps(sessionId: Long): List<LapEntity>

    @Query("SELECT MIN(lapTimeMs) FROM laps")
    fun getPersonalBestLapMs(): Long?

    @Query("SELECT * FROM laps ORDER BY lapTimeMs ASC LIMIT 1")
    fun getFastestLap(): LapEntity?

    @Query("SELECT COUNT(*) FROM laps")
    fun getTotalLapCount(): Int

    // ── Knock events (v10) ─────────────────────────────────────
    @Insert
    fun insertKnockEvent(event: KnockEventEntity): Long

    @Insert
    fun insertKnockEvents(events: List<KnockEventEntity>): List<Long>

    @Query("SELECT * FROM knock_events WHERE driveId = :driveId ORDER BY timestamp")
    fun observeKnockEvents(driveId: Long): kotlinx.coroutines.flow.Flow<List<KnockEventEntity>>

    @Query("SELECT * FROM knock_events ORDER BY timestamp DESC LIMIT :limit")
    fun observeRecentKnockEvents(limit: Int = 500): kotlinx.coroutines.flow.Flow<List<KnockEventEntity>>

    @Query("SELECT id FROM drives ORDER BY startTime DESC LIMIT 1")
    fun observeLatestDriveId(): kotlinx.coroutines.flow.Flow<Long?>

    /** Finished drives with a stored LTFT average, newest first (fuel trim drift, rc.5). */
    @Query("SELECT * FROM drives WHERE avgLtftPct IS NOT NULL AND endTime > 0 ORDER BY startTime DESC LIMIT :limit")
    fun observeTrimDrives(limit: Int = 20): kotlinx.coroutines.flow.Flow<List<DriveEntity>>

    /** Pull counts for one drive (rc.6, #174); null columns = pre-v12 drive. */
    @Query("SELECT pullCount AS total, knockPullCount AS knocked FROM drives WHERE id = :driveId")
    fun observeDrivePulls(driveId: Long): kotlinx.coroutines.flow.Flow<PullTotals?>

    /** Pull counts summed over every drive that recorded them (v12+). */
    @Query("SELECT COALESCE(SUM(pullCount), 0) AS total, COALESCE(SUM(knockPullCount), 0) AS knocked FROM drives WHERE pullCount IS NOT NULL")
    fun observePullTotals(): kotlinx.coroutines.flow.Flow<PullTotals>

    @Query("SELECT * FROM knock_events WHERE driveId = :driveId AND id <= :through ORDER BY timestamp, id")
    fun getKnockEvents(driveId: Long, through: Long = Long.MAX_VALUE): List<KnockEventEntity>

    @Query("SELECT * FROM knock_events ORDER BY timestamp DESC LIMIT :limit")
    fun getRecentKnockEvents(limit: Int = 500): List<KnockEventEntity>

    @Query("SELECT COUNT(*) FROM knock_events WHERE driveId = :driveId")
    fun getKnockEventCount(driveId: Long): Int

    @Query("SELECT MAX(krDeg) FROM knock_events WHERE driveId = :driveId")
    fun getWorstKnockForDrive(driveId: Long): Double?

    // ── Drive bookmarks ─────────────────────────────────────────
    @Insert
    fun insertBookmark(bookmark: DriveBookmarkEntity): Long

    @Query("SELECT * FROM drive_bookmarks WHERE driveId = :driveId AND id <= :through ORDER BY timestamp, id")
    fun getBookmarks(driveId: Long, through: Long = Long.MAX_VALUE): List<DriveBookmarkEntity>

    @Query("SELECT COUNT(*) FROM drive_bookmarks WHERE driveId = :driveId")
    fun getBookmarkCount(driveId: Long): Int

    // ── Performance runs ────────────────────────────────────────
    @Insert
    fun insertPerfRun(run: PerfRunEntity): Long

    @Query("SELECT * FROM perf_runs ORDER BY timestamp DESC LIMIT :limit")
    fun getRecentPerfRuns(limit: Int = 20): List<PerfRunEntity>

    @Query("SELECT MIN(zeroTo60Ms) FROM perf_runs WHERE zeroTo60Ms > 0")
    fun getPersonalBest60Ms(): Long?

    @Query("SELECT MIN(zeroTo100Ms) FROM perf_runs WHERE zeroTo100Ms > 0")
    fun getPersonalBest100Ms(): Long?

    @Query("SELECT * FROM perf_runs WHERE zeroTo60Ms = (SELECT MIN(zeroTo60Ms) FROM perf_runs WHERE zeroTo60Ms > 0) LIMIT 1")
    fun getBestPerfRun60(): PerfRunEntity?

    @Query("SELECT * FROM perf_runs WHERE zeroTo100Ms = (SELECT MIN(zeroTo100Ms) FROM perf_runs WHERE zeroTo100Ms > 0) LIMIT 1")
    fun getBestPerfRun100(): PerfRunEntity?

    @Query("SELECT COUNT(*) FROM perf_runs")
    fun getPerfRunCount(): Int

    // ── Legacy session DAO (kept during migration period) ────
    @Insert
    fun insertSession(session: SessionEntity): Long

    @Update
    fun updateSession(session: SessionEntity)

    @Query("SELECT * FROM sessions ORDER BY startTime DESC LIMIT :limit")
    fun getRecentSessions(limit: Int = 30): List<SessionEntity>

    @Query("SELECT * FROM sessions WHERE id = :id")
    fun getSession(id: Long): SessionEntity?

    @Insert
    fun insertSnapshot(snapshot: SnapshotEntity)

    @Query("SELECT * FROM snapshots WHERE sessionId = :sessionId ORDER BY timestamp")
    fun getSnapshots(sessionId: Long): List<SnapshotEntity>
}

@Database(
    entities = [
        SessionEntity::class,
        SnapshotEntity::class,
        DriveEntity::class,
        DrivePointEntity::class,
        DtcScanEntity::class,
        DtcCodeEntity::class,
        LapSessionEntity::class,
        LapEntity::class,
        PerfRunEntity::class,
        DriveBookmarkEntity::class,
        KnockEventEntity::class
    ],
    version = 19,
    exportSchema = false
)
abstract class DriveDatabase : RoomDatabase() {
    abstract fun driveDao(): DriveDao

    companion object {
        @Volatile private var INSTANCE: DriveDatabase? = null

        /** Migration from v1 (sessions+snapshots only) → v2 (adds drives+drive_points). */
        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                // Create the new drives table
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS drives (
                        id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        startTime INTEGER NOT NULL,
                        endTime INTEGER NOT NULL DEFAULT 0,
                        hasGps INTEGER NOT NULL DEFAULT 1,
                        sessionId INTEGER NOT NULL DEFAULT 0,
                        distanceKm REAL NOT NULL DEFAULT 0.0,
                        avgSpeedKph REAL NOT NULL DEFAULT 0.0,
                        maxSpeedKph REAL NOT NULL DEFAULT 0.0,
                        peakRpm INTEGER NOT NULL DEFAULT 0,
                        peakBoostPsi REAL NOT NULL DEFAULT 0.0,
                        peakOilTempC REAL NOT NULL DEFAULT -99.0,
                        peakCoolantTempC REAL NOT NULL DEFAULT -99.0,
                        peakLateralG REAL NOT NULL DEFAULT 0.0,
                        fuelUsedL REAL NOT NULL DEFAULT 0.0,
                        startFuelPct REAL NOT NULL DEFAULT 0.0,
                        totalFrames INTEGER NOT NULL DEFAULT 0,
                        driveModeBreakdown TEXT NOT NULL DEFAULT '{}',
                        weatherSummary TEXT
                    )
                """.trimIndent())

                // Create the new drive_points table
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS drive_points (
                        id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        driveId INTEGER NOT NULL,
                        timestamp INTEGER NOT NULL,
                        lat REAL NOT NULL,
                        lng REAL NOT NULL,
                        speedKph REAL NOT NULL DEFAULT 0.0,
                        rpm INTEGER NOT NULL DEFAULT 0,
                        gear TEXT NOT NULL DEFAULT '',
                        boostPsi REAL NOT NULL DEFAULT 0.0,
                        coolantTempC REAL NOT NULL DEFAULT -99.0,
                        oilTempC REAL NOT NULL DEFAULT -99.0,
                        ambientTempC REAL NOT NULL DEFAULT -99.0,
                        rduTempC REAL NOT NULL DEFAULT -99.0,
                        ptuTempC REAL NOT NULL DEFAULT -99.0,
                        fuelLevelPct REAL NOT NULL DEFAULT -1.0,
                        lateralG REAL NOT NULL DEFAULT 0.0,
                        throttlePct REAL NOT NULL DEFAULT 0.0,
                        driveMode TEXT NOT NULL DEFAULT 'Normal',
                        wheelSpeedFL REAL NOT NULL DEFAULT 0.0,
                        wheelSpeedFR REAL NOT NULL DEFAULT 0.0,
                        wheelSpeedRL REAL NOT NULL DEFAULT 0.0,
                        wheelSpeedRR REAL NOT NULL DEFAULT 0.0,
                        tirePressLF REAL NOT NULL DEFAULT -1.0,
                        tirePressRF REAL NOT NULL DEFAULT -1.0,
                        tirePressLR REAL NOT NULL DEFAULT -1.0,
                        tirePressRR REAL NOT NULL DEFAULT -1.0,
                        tireTempLF REAL NOT NULL DEFAULT -99.0,
                        tireTempRF REAL NOT NULL DEFAULT -99.0,
                        tireTempLR REAL NOT NULL DEFAULT -99.0,
                        tireTempRR REAL NOT NULL DEFAULT -99.0,
                        isRaceReady INTEGER NOT NULL DEFAULT 0,
                        FOREIGN KEY (driveId) REFERENCES drives(id) ON DELETE CASCADE
                    )
                """.trimIndent())

                // Index on driveId for efficient point lookups
                db.execSQL("CREATE INDEX IF NOT EXISTS index_drive_points_driveId ON drive_points(driveId)")

                // Migrate existing sessions → drives (without GPS)
                db.execSQL("""
                    INSERT INTO drives (startTime, endTime, hasGps, peakRpm, peakBoostPsi,
                                        peakOilTempC, peakCoolantTempC, maxSpeedKph, totalFrames)
                    SELECT startTime, endTime, 0,
                           CAST(peakRpm AS INTEGER), peakBoostPsi,
                           peakOilTempC, peakCoolantTempC, peakSpeedKph, totalFrames
                    FROM sessions
                """.trimIndent())
            }
        }

        /** Migration v2 → v3: add user-editable drive name column. */
        private val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE drives ADD COLUMN name TEXT DEFAULT NULL")
            }
        }

        /** Migration v3 → v4: add start/end temp columns for drive summary. */
        private val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE drives ADD COLUMN startOilTempC REAL NOT NULL DEFAULT -99.0")
                db.execSQL("ALTER TABLE drives ADD COLUMN endOilTempC REAL NOT NULL DEFAULT -99.0")
                db.execSQL("ALTER TABLE drives ADD COLUMN startCoolantTempC REAL NOT NULL DEFAULT -99.0")
                db.execSQL("ALTER TABLE drives ADD COLUMN endCoolantTempC REAL NOT NULL DEFAULT -99.0")
            }
        }

        /** Migration v4 → v5: dynamics fields on points + tags/score on drives. */
        private val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                // Extended dynamics per point
                db.execSQL("ALTER TABLE drive_points ADD COLUMN longitudinalG REAL NOT NULL DEFAULT 0.0")
                db.execSQL("ALTER TABLE drive_points ADD COLUMN brakePressure REAL NOT NULL DEFAULT 0.0")
                db.execSQL("ALTER TABLE drive_points ADD COLUMN steeringAngle REAL NOT NULL DEFAULT 0.0")
                // Drive-level metadata
                db.execSQL("ALTER TABLE drives ADD COLUMN tags TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE drives ADD COLUMN aggressionScore INTEGER NOT NULL DEFAULT 0")
            }
        }

        /** Migration v5 → v6: DTC scan history tables. */
        private val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("""CREATE TABLE IF NOT EXISTS dtc_scans (
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    timestamp INTEGER NOT NULL,
                    moduleCount INTEGER NOT NULL,
                    totalCodes INTEGER NOT NULL,
                    scanDurationMs INTEGER NOT NULL DEFAULT 0,
                    moduleStatuses TEXT NOT NULL DEFAULT '{}'
                )""")
                db.execSQL("""CREATE TABLE IF NOT EXISTS dtc_codes (
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    scanId INTEGER NOT NULL,
                    module TEXT NOT NULL,
                    code TEXT NOT NULL,
                    description TEXT NOT NULL,
                    status TEXT NOT NULL,
                    freezeFrameJson TEXT,
                    FOREIGN KEY (scanId) REFERENCES dtc_scans(id) ON DELETE CASCADE
                )""")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_dtc_codes_scanId ON dtc_codes(scanId)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_dtc_codes_code ON dtc_codes(code)")
            }
        }

        /** Migration v6 → v7: lap timer + performance run tables. */
        private val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                // Lap sessions
                db.execSQL("""CREATE TABLE IF NOT EXISTS lap_sessions (
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    driveId INTEGER NOT NULL,
                    startFinishLat REAL NOT NULL,
                    startFinishLng REAL NOT NULL,
                    startFinishBearing REAL NOT NULL,
                    createdAt INTEGER NOT NULL
                )""")
                // Individual laps
                db.execSQL("""CREATE TABLE IF NOT EXISTS laps (
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    sessionId INTEGER NOT NULL,
                    lapNumber INTEGER NOT NULL,
                    lapTimeMs INTEGER NOT NULL,
                    peakRpm INTEGER NOT NULL DEFAULT 0,
                    peakBoostPsi REAL NOT NULL DEFAULT 0.0,
                    peakLateralG REAL NOT NULL DEFAULT 0.0,
                    peakSpeedKph REAL NOT NULL DEFAULT 0.0,
                    FOREIGN KEY (sessionId) REFERENCES lap_sessions(id) ON DELETE CASCADE
                )""")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_laps_sessionId ON laps(sessionId)")
                // Performance runs (0-60 / 0-100)
                db.execSQL("""CREATE TABLE IF NOT EXISTS perf_runs (
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    driveId INTEGER,
                    timestamp INTEGER NOT NULL,
                    zeroTo60Ms INTEGER NOT NULL,
                    zeroTo100Ms INTEGER,
                    peakRpm REAL NOT NULL DEFAULT 0.0,
                    peakBoostPsi REAL NOT NULL DEFAULT 0.0,
                    launchRpm REAL NOT NULL DEFAULT 0.0,
                    densityAltFt REAL,
                    ambientTempC REAL NOT NULL DEFAULT -99.0
                )""")
            }
        }

        /** Migration v7 → v8: fuel economy + thermal peaks on drives. */
        private val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE drives ADD COLUMN avgFuelL100km REAL NOT NULL DEFAULT 0.0")
                db.execSQL("ALTER TABLE drives ADD COLUMN avgFuelMpg REAL NOT NULL DEFAULT 0.0")
                db.execSQL("ALTER TABLE drives ADD COLUMN thermalPeaksJson TEXT DEFAULT NULL")
            }
        }

        /** Migration v8 → v9: drive bookmarks table. */
        private val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("""CREATE TABLE IF NOT EXISTS drive_bookmarks (
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    driveId INTEGER NOT NULL,
                    timestamp INTEGER NOT NULL,
                    lat REAL NOT NULL,
                    lng REAL NOT NULL,
                    label TEXT NOT NULL DEFAULT '',
                    speedKph REAL NOT NULL DEFAULT 0.0,
                    rpm INTEGER NOT NULL DEFAULT 0,
                    boostPsi REAL NOT NULL DEFAULT 0.0,
                    FOREIGN KEY (driveId) REFERENCES drives(id) ON DELETE CASCADE
                )""")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_drive_bookmarks_driveId ON drive_bookmarks(driveId)")
            }
        }

        /** Migration v9 → v10: knock events table + boost sweep columns on drive_points. */
        private val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                // Boost sweep columns on existing drive_points table
                db.execSQL("ALTER TABLE drive_points ADD COLUMN tipActualKpa REAL NOT NULL DEFAULT 0.0")
                db.execSQL("ALTER TABLE drive_points ADD COLUMN boostTargetKpa REAL NOT NULL DEFAULT 0.0")
                db.execSQL("ALTER TABLE drive_points ADD COLUMN wgdcPct REAL NOT NULL DEFAULT 0.0")
                // Knock events table
                db.execSQL("""CREATE TABLE IF NOT EXISTS knock_events (
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    driveId INTEGER NOT NULL,
                    timestamp INTEGER NOT NULL,
                    krDeg REAL NOT NULL,
                    rpm INTEGER NOT NULL,
                    boostPsi REAL NOT NULL,
                    iatC REAL NOT NULL DEFAULT -99.0,
                    throttlePct REAL NOT NULL DEFAULT 0.0,
                    gearEst INTEGER NOT NULL DEFAULT 0,
                    lat REAL,
                    lng REAL,
                    FOREIGN KEY (driveId) REFERENCES drives(id) ON DELETE CASCADE
                )""")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_knock_events_driveId ON knock_events(driveId)")
            }
        }

        /** Migration v10 → v11: per-cylinder knock events + per-drive fuel trim averages (rc.5). */
        private val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE knock_events ADD COLUMN cylinder INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE drives ADD COLUMN avgStftPct REAL")
                db.execSQL("ALTER TABLE drives ADD COLUMN avgLtftPct REAL")
                db.execSQL("ALTER TABLE drives ADD COLUMN trimSamples INTEGER NOT NULL DEFAULT 0")
            }
        }

        /**
         * Migration v11 → v12 (rc.6): per-drive pull counts (#174), and rescale stored TIP.
         * rc.4/rc.5 decoded TIP 0x033E/0x0466 as raw / 903.81 (≈ psi) instead of raw / 128 kPa
         * (#198), so recorded values are 903.81/128 ≈ 7.06× too low. 0.0 = "not fresh" sentinel.
         */
        internal val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE drives ADD COLUMN pullCount INTEGER")
                db.execSQL("ALTER TABLE drives ADD COLUMN knockPullCount INTEGER")
                db.execSQL("UPDATE drive_points SET tipActualKpa = tipActualKpa * $TIP_RESCALE WHERE tipActualKpa > 0")
                db.execSQL("UPDATE drive_points SET boostTargetKpa = boostTargetKpa * $TIP_RESCALE WHERE boostTargetKpa > 0")
            }
        }

        /**
         * Migration v12 → v13 (rc.7): boost provenance (#207) and DTC failure type (#215). Nullable, no defaults —
         * existing rows stay null = "unknown / recorded before this rule"; nothing is backfilled or inferred.
         */
        internal val MIGRATION_12_13 = object : Migration(12, 13) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE drives ADD COLUMN peakBoostSource TEXT")
                db.execSQL("ALTER TABLE drives ADD COLUMN boostPolicy TEXT")
                db.execSQL("ALTER TABLE drive_points ADD COLUMN boostSource TEXT")
                db.execSQL("ALTER TABLE drive_points ADD COLUMN baroKpa REAL")
                db.execSQL("ALTER TABLE knock_events ADD COLUMN boostSource TEXT")
                db.execSQL("ALTER TABLE dtc_codes ADD COLUMN failureType INTEGER")
            }
        }

        /**
         * Migration v13 → v14 (rc.7): which 0x0F8 bytes a drive's oil / PTU came from (#229). Nullable, no default —
         * existing drives stay null = "recorded before the correction, mapping unknown"; nothing is backfilled,
         * relabelled or recomputed.
         */
        internal val MIGRATION_13_14 = object : Migration(13, 14) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE drives ADD COLUMN oilPtuMapping TEXT")
            }
        }

        /** v15 (#271): MAP 0xF40B per drive point, nullable — older rows read null ("not recorded"), never backfilled. */
        internal val MIGRATION_14_15 = object : Migration(14, 15) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE drive_points ADD COLUMN mapKpa REAL")
            }
        }

        /** v16 (#722): which car values had no current reading at a point, nullable — older rows read null (as recorded). */
        internal val MIGRATION_15_16 = object : Migration(15, 16) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE drive_points ADD COLUMN noReading INTEGER")
            }
        }

        /**
         * v17 (#745): whether the module asked for a warning lamp for a saved fault code (status bit 7), nullable — a
         * code saved before reads null (not known), never false.
         */
        internal val MIGRATION_16_17 = object : Migration(16, 17) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE dtc_codes ADD COLUMN warningLamp INTEGER")
            }
        }

        internal val MIGRATION_17_18 = object : Migration(17, 18) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE drives ADD COLUMN fuelSpanKm REAL")
            }
        }

        internal val MIGRATION_18_19 = object : Migration(18, 19) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE perf_runs ADD COLUMN rpmGaps INTEGER")
            }
        }

        /** Old TIP scale (raw / 903.81) → correct (raw / 128). */
        internal const val TIP_RESCALE = 903.81 / 128.0

        fun getInstance(context: Context): DriveDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    DriveDatabase::class.java,
                    "openrs_sessions.db"      // same DB file — migration adds new tables
                )
                    .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10, MIGRATION_10_11, MIGRATION_11_12, MIGRATION_12_13, MIGRATION_13_14, MIGRATION_14_15, MIGRATION_15_16, MIGRATION_16_17, MIGRATION_17_18, MIGRATION_18_19)
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}
