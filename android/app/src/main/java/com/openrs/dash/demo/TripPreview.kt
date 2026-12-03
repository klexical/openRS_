package com.openrs.dash.demo

import com.openrs.dash.data.DrivePhase
import android.location.Location
import com.openrs.dash.BuildConfig
import com.openrs.dash.data.DriveEntity
import com.openrs.dash.data.DrivePointEntity
import com.openrs.dash.data.DriveState
import com.openrs.dash.data.DriveThermalRecord
import com.openrs.dash.data.DriveThermalSensor
import com.openrs.dash.data.ThermalSegment
import com.openrs.dash.ui.ThermalProfile
import com.openrs.dash.ui.driveLimits
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * DEBUG BUILDS ONLY — sample TRIP states for design review: populated history, a selected drive, the
 * recording / paused controls and the post-drive summary. Every value lives in memory: TripPage reads
 * these instead of Room while a [Mode] is set, and its write paths (delete, rename, tags, export,
 * bookmark, recorder start / pause / stop) do nothing in preview. Sample ids are negative, so they can
 * never match a Room row. Nothing here touches DriveRecorder, so demo's no-recording rule still holds.
 *
 * `adb shell am start --activity-single-top -n com.openrs.dash.debug/com.openrs.dash.ui.MainActivity
 *   --es trippreview history|selected|recording|paused|summary|compare|replay|export|off`
 * `summary:N` opens sample drive N's summary (1 Custom · 2 STREET → RACE · 3 TRACK · 4 legacy record · 5 none ·
 * 6 early record: missing START, END read at stop above the saved peak · 7 a 60 s gap at 1 Hz · 8 a 40 min drive at 1 Hz
 * with a 90 s gap — #285's chart time axis and line breaks). `replay:N` opens sample drive N in REPLAY (plain `replay` =
 * drive 1). `recording:N` (N in 2..7200) records N recent points at 1 Hz — `recording:3600` is #520's hour-long drive, the
 * TRIP frame check of the emulator smoke (scripts/demo-smoke.sh). Send `off` between two values: the page reacts to a
 * change of mode only.
 */
object TripPreview {
    val AVAILABLE: Boolean = BuildConfig.DEBUG

    enum class Mode { HISTORY, SELECTED, RECORDING, PAUSED, SUMMARY, COMPARE, REPLAY, EXPORT }

    private val _mode = MutableStateFlow<Mode?>(null)
    val mode: StateFlow<Mode?> = _mode.asStateFlow()

    fun set(mode: Mode?) { if (AVAILABLE) _mode.value = mode }

    /** Sample drive the SUMMARY mode opens (negative id). */
    @Volatile var summaryDriveId: Long = -1L
        private set

    /** Sample drive the REPLAY mode opens (negative id). */
    @Volatile var replayDriveId: Long = -1L
        private set

    /** `recording:long` — a 2 h 14 min, 187.3 km recording, for the header's longest REC label (#224). */
    @Volatile var longRecording = false
        private set

    /** `recording:N` — the recording's recent points (1 Hz when set, #520); null = the usual 160 points 5 s apart. */
    @Volatile var recordingPoints: Int? = null
        private set

    /** Parses the intent extra; returns false for an unknown value. */
    fun apply(arg: String): Boolean {
        longRecording = arg == "recording:long"
        recordingPoints = null
        if (longRecording) { set(Mode.RECORDING); return true }
        if (arg.startsWith("recording:")) {
            recordingPoints = arg.substringAfter(':').toIntOrNull()?.takeIf { it in 2..MAX_RECORDING_POINTS } ?: return false
            set(Mode.RECORDING); return true
        }
        if (arg.startsWith("summary:")) {
            val n = arg.substringAfter(':').toLongOrNull()?.takeIf { it in 1..SAMPLE_DRIVES } ?: return false
            summaryDriveId = -n; set(Mode.SUMMARY); return true
        }
        if (arg.startsWith("replay:")) {
            val n = arg.substringAfter(':').toLongOrNull()?.takeIf { it in 1..SAMPLE_DRIVES } ?: return false
            replayDriveId = -n; set(Mode.REPLAY); return true
        }
        if (arg == "summary") summaryDriveId = -1L
        if (arg == "replay") replayDriveId = -1L
        val m = when (arg) {
            "off", "exit" -> null
            else -> Mode.entries.firstOrNull { it.name.equals(arg, ignoreCase = true) } ?: return false
        }
        set(m); return true
    }

    // ── Sample data ─────────────────────────────────────────────────────────

    private const val DAY_MS = 86_400_000L

    /** Two hours at 1 Hz: the recorder's recent points never hold more than an hour (#520), so twice that is plenty. */
    const val MAX_RECORDING_POINTS = 7200
    private const val SAMPLE_DRIVES = 8L
    private const val HOME_LAT = 37.4220
    private const val HOME_LNG = -122.0841

    /**
     * Thermal record (DriveThermalRecord) for a sample drive: one segment per (profile, limits, peaks), plus the first /
     * last fresh readings the recorder saves (empty = an early record written before endpoints were saved).
     */
    private fun thermal(start: Long, segs: List<Triple<String, ThermalProfile, Map<DriveThermalSensor, Double>>>,
                        first: Map<DriveThermalSensor, Double> = emptyMap(), last: Map<DriveThermalSensor, Double> = emptyMap()): String =
        DriveThermalRecord.encode(segs.mapIndexed { i, (id, p, peaks) ->
            ThermalSegment(id, start + i * 10 * 60_000L, p.driveLimits(), peaks)
        }, firstC = first, lastC = last)
    private val OIL = DriveThermalSensor.OIL; private val COOLANT = DriveThermalSensor.COOLANT
    private val PTU = DriveThermalSensor.PTU; private val RDU = DriveThermalSensor.RDU

    /**
     * The clock the sample history is dated from: the wall clock, or a fixed instant the screenshot goldens set so the
     * sample cards' dates and times are the same on every run (#772). Debug preview only.
     */
    @Volatile var fixedNowMs: Long? = null
    fun now(): Long = fixedNowMs ?: System.currentTimeMillis()

    /**
     * Eight past drives across today, yesterday, this week and earlier. Thermal records cover each basis: Custom (oil
     * flag under its own 124 °C limit), STREET → RACE mid-drive (peak under STREET, flag from RACE), TRACK (oil critical,
     * RDU flag, coolant just under the 95 % line), a legacy fixed-limit array, none (temps, no record), and an early
     * record without saved endpoints whose stop reading lies above its peak (START / END fall back, then "—").
     * Drives 1–3 carry this build's oil / PTU mapping; 4–8 none — the "recorded before the correction" disclosure (#229).
     * Drives 7 and 8 are recorded at 1 Hz with one stretch of no samples ([GAPS]) for #285's time axis: 8 is longer than
     * 36 min, so its 360 drawn samples are more than 5 s apart.
     */
    fun drives(now: Long = now()): List<DriveEntity> {
        val today = now - (now % DAY_MS) + 7 * 3_600_000L      // ~07:00 UTC-ish anchor; only relative dates matter
        fun d(id: Long, start: Long, mins: Int, km: Double, block: (DriveEntity) -> DriveEntity) =
            block(DriveEntity(id = id, startTime = start, endTime = start + mins * 60_000L, distanceKm = km,
                avgSpeedKph = km / (mins / 60.0),
                oilPtuMapping = if (id >= -3) com.openrs.dash.data.OilPtuMapping.CURRENT else null))
        return listOf(
            d(-1, minOf(today + 2 * 3_600_000L, now - 3_600_000L), 27, 31.4) {
                it.copy(name = "Morning loop", maxSpeedKph = 148.0, peakRpm = 6400, peakBoostPsi = 21.8,
                    peakOilTempC = 118.0, peakCoolantTempC = 98.0, peakLateralG = 0.92, fuelUsedL = 3.1,
                    startFuelPct = 72.0, tags = "SPIRITED", aggressionScore = 72, avgFuelL100km = 9.9,
                    avgFuelMpg = 23.8, driveModeBreakdown = """{"Normal":0.4,"Sport":0.6}""",
                    weatherSummary = "18°C clear", pullCount = 6, knockPullCount = 1,
                    startOilTempC = 24.0, endOilTempC = 104.0, startCoolantTempC = 26.0, endCoolantTempC = 92.0,
                    thermalPeaksJson = thermal(it.startTime, listOf(Triple("custom",
                        ThermalProfile.STREET.copy(oilWarnC = 112.0, oilCritC = 124.0), mapOf(OIL to 118.0, COOLANT to 98.0))),
                        first = mapOf(OIL to 24.0, COOLANT to 26.0), last = mapOf(OIL to 104.0, COOLANT to 92.0)))
            },
            d(-2, now - 5 * 3_600_000L, 14, 9.8) {
                it.copy(maxSpeedKph = 88.0, peakRpm = 3900, peakBoostPsi = 9.4, peakOilTempC = 122.0,
                    peakCoolantTempC = 99.0, peakLateralG = 0.31, fuelUsedL = 0.9, startFuelPct = 74.0,
                    aggressionScore = 18, avgFuelL100km = 9.2, avgFuelMpg = 25.6,
                    driveModeBreakdown = """{"Normal":1.0}""", pullCount = 0, knockPullCount = 0,
                    startOilTempC = 40.0, endOilTempC = 101.0, startCoolantTempC = 45.0, endCoolantTempC = 90.0,
                    // Peak 122 °C under STREET (warn, no flag); after the switch to RACE, 106 °C raises the flag
                    // (≥ 104.5 °C = 95 % of RACE's 110 °C) — the summary keeps the peak and names the RACE reading
                    thermalPeaksJson = thermal(it.startTime, listOf(
                        Triple("street", ThermalProfile.STREET, mapOf(OIL to 122.0, COOLANT to 99.0)),
                        Triple("race", ThermalProfile.RACE, mapOf(OIL to 106.0, COOLANT to 95.0))),
                        first = mapOf(OIL to 40.0, COOLANT to 45.0), last = mapOf(OIL to 101.0, COOLANT to 90.0)))
            },
            d(-3, now - DAY_MS - 2 * 3_600_000L, 42, 58.6) {
                it.copy(name = "Track day — session 2", maxSpeedKph = 196.0, peakRpm = 6800, peakBoostPsi = 23.1,
                    peakOilTempC = 131.0, peakCoolantTempC = 104.0, peakLateralG = 1.18, fuelUsedL = 8.7,
                    startFuelPct = 90.0, tags = "TRACK", aggressionScore = 94, avgFuelL100km = 14.8,
                    avgFuelMpg = 15.9, driveModeBreakdown = """{"Track":0.85,"Sport":0.15}""",
                    weatherSummary = "24°C sunny", pullCount = 31, knockPullCount = 4,
                    thermalPeaksJson = thermal(it.startTime, listOf(Triple("track", ThermalProfile.TRACK,
                        mapOf(OIL to 131.0, COOLANT to 104.0, PTU to 88.0, RDU to 92.0))),
                        first = mapOf(OIL to 31.0, COOLANT to 33.0, PTU to 42.0, RDU to 36.0),
                        last = mapOf(OIL to 112.0, COOLANT to 99.0, PTU to 80.0, RDU to 85.0)),
                    startOilTempC = 31.0, endOilTempC = 112.0, startCoolantTempC = 33.0, endCoolantTempC = 99.0)
            },
            d(-4, now - 3 * DAY_MS, 21, 17.2) {
                it.copy(maxSpeedKph = 112.0, peakRpm = 5200, peakBoostPsi = 15.6, peakOilTempC = 136.0,
                    peakCoolantTempC = 95.0, peakLateralG = 0.58, fuelUsedL = 1.8, startFuelPct = 61.0,
                    aggressionScore = 41, avgFuelL100km = 10.5, avgFuelMpg = 22.4,
                    driveModeBreakdown = """{"Normal":0.7,"Sport":0.3}""",
                    startOilTempC = 35.0, endOilTempC = 134.0, startCoolantTempC = 38.0, endCoolantTempC = 94.0,
                    // Legacy record (pre-profile recorder): drive-end readings against the old fixed limits
                    thermalPeaksJson = """[{"sensor":"Oil","peakC":134.0,"climbRateCPerMin":0.4,"critThresholdC":140.0},""" +
                        """{"sensor":"Coolant","peakC":94.0,"climbRateCPerMin":0.1,"critThresholdC":115.0}]""")
            },
            d(-5, now - 9 * DAY_MS, 33, 24.0) {
                it.copy(name = "Imported session", hasGps = false, maxSpeedKph = 104.0, peakRpm = 4800,
                    peakBoostPsi = 12.2, aggressionScore = 30,
                    // Temperatures but no thermal record: no badge, no limit colours
                    startOilTempC = 52.0, peakOilTempC = 112.0, endOilTempC = 104.0,
                    startCoolantTempC = 60.0, peakCoolantTempC = 96.0, endCoolantTempC = 92.0)
            },
            d(-6, now - 12 * DAY_MS, 38, 29.5) {
                it.copy(name = "Paused, then stopped", maxSpeedKph = 121.0, peakRpm = 5600, peakBoostPsi = 17.4,
                    aggressionScore = 36, driveModeBreakdown = """{"Normal":0.8,"Sport":0.2}""",
                    // Early record (no saved endpoints): no oil reading when recording started; the oil read at stop,
                    // after a long pause, is 110 °C — above every recorded sample (peak 100 °C). Coolant is coherent.
                    startOilTempC = -99.0, peakOilTempC = 100.0, endOilTempC = 110.0,
                    startCoolantTempC = 45.0, peakCoolantTempC = 90.0, endCoolantTempC = 88.0,
                    thermalPeaksJson = thermal(it.startTime, listOf(Triple("street", ThermalProfile.STREET,
                        mapOf(OIL to 100.0, COOLANT to 90.0)))))
            },
            d(-7, now - 9 * 3_600_000L, 6, 4.1) {
                it.copy(name = "Gap sample (60 s)", maxSpeedKph = 98.0, peakRpm = 5100, peakBoostPsi = 14.0)
            },
            d(-8, now - 26 * 3_600_000L, 42, 38.0) {
                it.copy(name = "Long drive (40 min, 1 Hz)", maxSpeedKph = 112.0, peakRpm = 5600, peakBoostPsi = 16.0)
            },
        )
    }

    /** 1 Hz sample drives with one gap: id → (points, index the gap follows, gap length ms). */
    private val GAPS = mapOf(-7L to Triple(300, 179, 60_000L), -8L to Triple(2400, 1199, 90_000L))

    /** A loop around the emulator's default location; speed / rpm / boost follow the lap. */
    fun points(driveId: Long, count: Int = 240, startTime: Long = System.currentTimeMillis() - 30 * 60_000L,
               startFuelPct: Double = 72.0, fuelUsedPct: Double = 6.0, oneHz: Boolean = false): List<DrivePointEntity> {
        if (driveId == -5L) return emptyList()                       // the "no GPS" sample
        val scale = 1.0 + (-driveId % 3) * 0.25
        val gap = GAPS[driveId]
        val n = gap?.first ?: count
        val stepMs = if (gap != null || oneHz) 1_000L else 5_000L
        return List(n) { i ->
            val t = i.toDouble() / n
            val a = 2 * PI * t
            val speed = 55 + 45 * sin(4 * a) + 15 * sin(11 * a)
            val rpm = (2400 + speed * 28 + 600 * sin(9 * a)).toInt()
            val boost = (speed - 60) / 3.0 + 4 * sin(13 * a)
            // Boost-sweep inputs (TIP actual / desired kPa absolute, WGDC %) under load. The track-day sample (-3)
            // runs the wastegate to saturation near peak so the summary's WGDC ≥ 95 % state can be reviewed.
            val loaded = boost > 2.0
            val targetPsi = boost + 0.8 + 0.6 * sin(5 * a)
            val wgdc = (18 + boost * 3.6 + if (driveId == -3L) 14 else 0).coerceIn(0.0, 98.0)
            DrivePointEntity(
                driveId = driveId,
                timestamp = startTime + i * stepMs + (if (gap != null && i > gap.second) gap.third else 0L),
                lat = HOME_LAT + 0.011 * scale * sin(a), lng = HOME_LNG + 0.016 * scale * cos(a) * (1 + 0.2 * sin(3 * a)),
                speedKph = speed.coerceAtLeast(0.0), rpm = rpm, gear = "${(speed / 25).toInt().coerceIn(1, 6)}",
                boostPsi = boost, coolantTempC = 88.0 + 6 * t, oilTempC = 92.0 + 18 * t, ambientTempC = 18.0,
                fuelLevelPct = startFuelPct - fuelUsedPct * t, lateralG = 0.6 * sin(7 * a), throttlePct = (speed / 1.4).coerceIn(0.0, 100.0),
                driveMode = if (t < 0.4) "Normal" else "Sport",
                wheelSpeedFL = speed, wheelSpeedFR = speed + 0.4, wheelSpeedRL = speed - 0.2, wheelSpeedRR = speed + 0.1,
                tipActualKpa = if (loaded) 101.325 + boost / 0.14503773 else 0.0,
                boostTargetKpa = if (loaded) 101.325 + targetPsi / 0.14503773 else 0.0,
                wgdcPct = if (loaded) wgdc else 0.0,
            )
        }
    }

    /**
     * [state] with its fix taken at [now] (#318): TRIP shows a drive's fix only while it is current (at most 2 s old), and
     * TRIP remembers the preview state once per mode, so it re-stamps the preview's fix on its clock to keep the dot and
     * the readout on screen.
     */
    fun withCurrentFix(state: DriveState, now: Long): DriveState =
        state.copy(currentLocation = state.currentLocation?.let { Location(it).apply { time = now } })

    /** Recording in progress (or paused) — 18 minutes in, partway round the loop. */
    fun driveState(paused: Boolean, now: Long = System.currentTimeMillis()): DriveState {
        val many = recordingPoints
        val start = now - (if (longRecording) 134 * 60_000L else maxOf(18 * 60_000L, (many ?: 0) * 1_000L))
        val pts = points(-100, count = many ?: 160, startTime = start, startFuelPct = 66.0, fuelUsedPct = 4.0, oneHz = many != null)
        val last = pts.last()
        return DriveState(
            phase = DrivePhase.of(true, paused), driveId = -100,
            recentPoints = pts, totalPointCount = pts.size, startFuelPct = 66.0, startTime = start,
            currentLocation = Location("trip-preview").apply {
                latitude = last.lat; longitude = last.lng; bearing = 72f; accuracy = 4f; altitude = 21.0; time = now
            },
            cumulativeDistanceKm = if (longRecording) 187.3 else 21.6,
            rpmSum = pts.sumOf { it.rpm.toDouble() }, rpmSamples = pts.size.toLong(),
            speedSum = pts.sumOf { it.speedKph }, speedSamples = pts.size.toLong(),
            maxSpeedKph = pts.maxOf { it.speedKph }, peakRpm = pts.maxOf { it.rpm }.toDouble(),
            peakBoostPsi = pts.maxOf { it.boostPsi }, peakLateralG = 0.61,
            pullCount = 3, knockPullCount = 0,
        )
    }
}
