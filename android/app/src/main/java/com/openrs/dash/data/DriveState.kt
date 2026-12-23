package com.openrs.dash.data

import android.location.Location
import kotlin.math.*

/**
 * Live observable state of the active (or most recently completed) drive.
 *
 * [DriveRecorder] updates the trip RPM peak on accepted engine frames. Averages, points
 * and map markers follow GPS fixes, so a peak between fixes has no recorded location.
 * Fuel economy uses the Focus RS MK3 tank capacity, [TANK_L] ([FuelUsed.TANK_CAPACITY_L], which names its source).
 *
 * Unlike [TripState] (which this replaces), the full point list is persisted to
 * Room — [recentPoints] holds only the last N for live polyline rendering.
 */
data class DriveState(
    /** Where the current drive is in its lifecycle (#316). The only source of "recording" and "paused". */
    val phase: DrivePhase = DrivePhase.IDLE,
    /** Why the drive is paused, while [phase] is PAUSED (#316): a hand pause or a link pause. Null otherwise. */
    val pauseReason: PauseReason? = null,
    val driveId: Long = 0,
    val recentPoints: List<DrivePointEntity> = emptyList(),
    val totalPointCount: Int = 0,
    /** A GPS fix carries the interval in which the loop accepted it, even across a suspended database write. */
    val recordingInterval: Long = 0,
    val resumedAtMs: Long? = null,
    val resumedNanos: Long? = null,
    val resumedElapsedNanos: Long? = null,
    val fuelSeqAtResume: Long = 0,
    val startFuelPct: Double = 0.0,
    /** The span fuel used and the average are measured over (#336, #517; [fuelAfter]): null = from [startFuelPct] at
     *  distance 0; moved by the recording loop to the first reading below the 100 % clamp, with the distance at it, when
     *  the start sat on the clamp (or was not received). */
    val fuel: FuelSpan? = null,
    val startTime: Long = 0L,
    val currentWeather: WeatherData? = null,
    val currentLocation: Location? = null,
    /** A pending, paused or disconnected fix moves the dot but cannot position exported evidence. */
    val currentLocationRecorded: Boolean = false,
    // ── Running accumulators (updated incrementally) ─────────
    val cumulativeDistanceKm: Double = 0.0,
    val rpmSum: Double = 0.0,
    val rpmSamples: Long = 0L,
    val speedSum: Double = 0.0,
    val speedSamples: Long = 0L,
    val modeCounts: Map<DriveMode, Int> = emptyMap(),
    // ── Session peaks ────────────────────────────────────────
    val maxSpeedKph: Double = 0.0,
    val peakRpm: Double = 0.0,
    val peakBoostPsi: Double = 0.0,
    /** Source of the reading that set [peakBoostPsi] (#207); null = no boost reading yet. */
    val peakBoostSource: BoostSource? = null,
    val peakLateralG: Double = 0.0,
    val peakOilTempC: Double = -99.0,
    val peakCoolantTempC: Double = -99.0,
    val peakEvents: List<PeakEvent> = emptyList(),
    val rtrAchievedPoint: DrivePointEntity? = null,
    // ── Knock pulls (rc.6, #174) ─────────────────────────────
    val pullCount: Int = 0,
    val knockPullCount: Int = 0,
    /** Identifies STARTING across a STOP and another START in the same millisecond. Never persisted. */
    internal val startAttempt: Long = 0L
) {
    /**
     * True while a drive is open: recording or paused (#316). False while idle and during a start, as before the phase
     * existed; the reconnect attempts never give up while it is true, a paused drive included.
     */
    val isRecording: Boolean get() = phase == DrivePhase.RECORDING || phase == DrivePhase.PAUSED
    val isPaused: Boolean get() = phase == DrivePhase.PAUSED
    /** A START is under way: the drive's row is being written and nothing is recorded yet. */
    val isStarting: Boolean get() = phase == DrivePhase.STARTING

    // ── Computed properties ───────────────────────────────────────────────

    val latestFuelPct: Double
        get() = recentPoints.lastOrNull()?.fuelLevelPct ?: startFuelPct

    /** The span fuel used is measured over (#336, #517). */
    val fuelSpan: FuelSpan
        get() = fuel ?: FuelSpan.start(startFuelPct)

    /**
     * [fuelSpan] after a recorded reading of [readingPct] with [distanceKm] driven (this point's
     * [cumulativeDistanceKm]) at [nowMs], the car [parked] or not ([carParked]): the recording loop's one fuel step.
     */
    fun fuelAfter(readingPct: Double, distanceKm: Double, nowMs: Long, parked: Boolean, restart: Boolean = false): FuelSpan =
        if (readingPct <= 0) FuelSpan()
        else (if (restart) FuelSpan() else fuelSpan).next(readingPct, distanceKm, nowMs, standing = parked, tankL = TANK_L)

    /** Fuel used by the drive (#336, [FuelUsed]): 0.0 until the level has dropped by enough gauge steps to be fuel. */
    val fuelUsedL: Double
        get() = fuelSpan.litres(latestFuelPct, TANK_L) ?: 0.0

    /** The drive's average: its fuel used over the distance driven since the fuel start (#517), 0.0 under 0.1 km. */
    val avgFuelL100km: Double
        get() {
            val km = fuelSpan.distanceKm(cumulativeDistanceKm)
            return if (km < 0.1) 0.0 else fuelUsedL / km * 100.0
        }

    val avgFuelMpg: Double
        get() {
            val l100 = avgFuelL100km
            return if (l100 < 0.01) 0.0 else 282.48 / l100
        }

    val avgRpm: Double
        get() = if (rpmSamples > 0L) rpmSum / rpmSamples else 0.0

    val avgSpeedKph: Double
        get() = if (speedSamples > 0L) speedSum / speedSamples else 0.0

    val elapsedMs: Long
        get() = if (startTime > 0L) System.currentTimeMillis() - startTime else 0L

    /**
     * Distance to empty from the drive's own average and the remaining fuel; 0.0 = no figure yet (no average: shown as
     * "—" and "learning"). Never from an assumed consumption (owner decision).
     */
    val distanceToEmptyKm: Double
        get() {
            val l100 = avgFuelL100km
            if (l100 <= 0.5) return 0.0
            return latestFuelPct / 100.0 * TANK_L / l100 * 100.0
        }

    val driveModeBreakdown: Map<DriveMode, Float>
        get() {
            val total = modeCounts.values.sum()
            if (total == 0) return emptyMap()
            return modeCounts.mapValues { (_, count) -> count.toFloat() / total }
        }

    companion object {
        const val TANK_L = FuelUsed.TANK_CAPACITY_L

        /**
         * The driven distance of one step between two consecutive stored fixes (#335): none when the car was [parked] at
         * the later fix, else the GPS distance. Parked, GPS noise wanders a few metres between fixes and was counted as
         * distance; no step threshold is tuned, the car's own speed decides ([carParked]).
         */
        fun drivenStepKm(lat1: Double, lon1: Double, lat2: Double, lon2: Double, parked: Boolean): Double =
            if (parked) 0.0 else haversineKm(lat1, lon1, lat2, lon2)

        /**
         * Use the speed accepted by [freshSpeedKph] at the fix (#335). A missing speed cannot
         * establish standstill, so GPS distance still counts for a car without 0x130.
         */
        fun carParked(speedKph: Double?): Boolean = speedKph == 0.0

        /**
         * Speed eligible for recording and PERF at [nowMs] (#251, #515): CAN 0x130 was received on this connection and its stamp is
         * at most [BoostRule.LINK_FRESH_MS] old; null otherwise. VehicleState holds the last decoded speed for as long as no
         * new 0x130 frame arrives, so a held value is not a reading: a drive point records it as absent
         * ([DrivePointEntity.NO_SPEED]), and the drive's average and top speed leave it out.
         */
        fun freshSpeedKph(vs: VehicleState, nowMs: Long, elapsedNow: Long? = null): Double? {
            if (!vs.isConnected) return null
            val age = vs.speedAgeMs(nowMs, elapsedNow) ?: return null
            return vs.speedKph.takeIf { vs.recordSpeed && age in 0L..BoostRule.LINK_FRESH_MS }
        }

        fun haversineKm(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
            val r = 6371.0
            val dLat = Math.toRadians(lat2 - lat1)
            val dLon = Math.toRadians(lon2 - lon1)
            val a = sin(dLat / 2).pow(2) +
                    cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLon / 2).pow(2)
            return r * 2.0 * atan2(sqrt(a), sqrt(1.0 - a))
        }
    }
}

/** The current drive's lifecycle (#316, GLOSSARY.md). A drive is open while RECORDING or PAUSED. */
enum class DrivePhase {
    IDLE, STARTING, RECORDING, PAUSED;

    companion object {
        /** The phase two flags described before the phase existed (previews and tests that build a state). */
        fun of(recording: Boolean, paused: Boolean): DrivePhase = when {
            recording && paused -> PAUSED
            recording -> RECORDING
            else -> IDLE
        }
    }
}

/** A pause the user asked for, or one the app applied when the connection was lost (GLOSSARY.md). */
enum class PauseReason { HAND, LINK }

/** What a recorder command did (#316): applied, or refused with a reason. Nothing is queued: a refused command is dropped. */
sealed interface CommandResult {
    data object Done : CommandResult
    data class Refused(val reason: Refusal) : CommandResult
}

enum class Refusal {
    /** START: demo mode is active. */
    DEMO,
    /** START: a drive is open (recording or paused). */
    DRIVE_OPEN,
    /** START: a start is under way. */
    STARTING,
    /** PAUSE: no drive is recording. */
    NOT_RECORDING,
    /** RESUME: no drive is paused. */
    NOT_PAUSED,
}

