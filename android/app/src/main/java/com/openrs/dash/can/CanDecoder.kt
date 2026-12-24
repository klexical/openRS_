package com.openrs.dash.can

import com.openrs.dash.data.DriveMode
import com.openrs.dash.data.EscStatus
import com.openrs.dash.data.ExtremeReceipt
import com.openrs.dash.data.FrameReceipt
import com.openrs.dash.data.PendingRise
import com.openrs.dash.data.TemperatureHistory
import com.openrs.dash.data.VehicleState
import java.util.Locale

/**
 * Focus RS MK3 HS-CAN passive frame decoder.
 *
 * Sources:
 *  - RS_HS.dbc  — authoritative HS-CAN signal database (DBC format)
 *  - can0_hs.json  — HS-CAN @ 500 kbps confirmed signals
 *  - can1_ms.json  — MS-CAN @ 125 kbps signals
 *  - research/exportedPIDs.txt — Torque app Mode 22 PID export
 *  - research/Daft Racing/log_awd_temp.py — AWD temp decoding reference
 *
 * Notes on 0x340: the DBC identifies this as PCMmsg17 (HS-CAN) with AmbientAirTemp
 * in byte 7. The GWM does NOT bridge MS-CAN TPMS data to HS-CAN 0x340 — those bytes
 * are PCM signals unrelated to tire pressure. TPMS comes from BCM Mode 22 polling only.
 * RDU temp is not in any passive broadcast — it arrives via AWD module Mode 22 polling.
 *
 * Drive mode: TWO signals required (HS-CAN).
 *   0x1B0 AWDmsg01 byte6 nibble (DBC VAL_ 432): 0=Normal, 1=Sport+Track, 2=Drift.
 *   0x420 byte6+byte7 (empirical, ~600ms):
 *     byte6=0x10 → Normal;  byte6=0x11, byte7 bit0=0 → Sport (0xCC);
 *     byte6=0x11, byte7 bit0=1 → Track (0xCD);  byte6=0x12 → Drift.
 *   Combined: nibble=0→Normal; nibble=1+bit0=0→Sport; nibble=1+bit0=1→Track; nibble=2→Drift.
 *   Verified via SLCAN log analysis (2026-03-25, user-confirmed Sport = 0x11CC):
 *     Normal 0x10/0xC4 → Sport 0x11/0xCC → Track 0x11/0xCD → Drift 0x12/0xC4.
 *   Definitive rsDriveMode is at MS-CAN 0x345 (not captured via OBD-II HS-CAN).
 * Steady-state 0x1B0 frames have byte4=0x00; button-event frames have byte4 != 0.
 */
object CanDecoder {

    /**
     * Latest 0x420 byte6<<8|byte7, used to disambiguate Sport from Track.
     * Corrected mapping (SLCAN capture 2026-03-25, user-confirmed Sport):
     *   0x10C4 = Normal          (byte6=0x10)
     *   0x11CC = Sport           (byte6=0x11, byte7 bit0=0)
     *   0x11CD = Track           (byte6=0x11, byte7 bit0=1)
     *   0x12C4 = Drift           (byte6=0x12)
     * Drift is detected directly via 0x1B0 nibble=2 (DBC VAL_ 432 confirmed).
     * Defaults to 0x10CC so cold-start shows Sport correctly if 0x420 hasn't arrived yet.
     */
    @Volatile private var modeDetail420: Int = 0x10CC

    /**
     * True once at least one 0x420 frame has arrived in this session.
     * Until then, 0x1B0 nibble=1 is reported as UNKNOWN to prevent
     * misreading Sport/Track from stale modeDetail420 defaults.
     * See: cold-start race condition where firmware overshoot caused
     * Drift instead of Sport (SLCAN evidence 2026-03-26).
     */
    @Volatile private var has420Arrived: Boolean = false

    // VIN assembly state: 0x40A multiplexed pages C1 00/01/02
    private var vinSegments = arrayOfNulls<String>(3)

    /** Current modeDetail420 as hex string — for diagnostic logging. */
    val modeDetail420Hex: String get() = "%04X".format(modeDetail420)

    /** Whether at least one 0x420 frame has been received — for diagnostic logging. */
    val has420Received: Boolean get() = has420Arrived

    /** Reset per-session state — call at the start of each new connection. */
    fun resetSessionState() {
        modeDetail420 = 0x10CC
        has420Arrived = false
        vinSegments = arrayOfNulls(3)
    }

    // ── HS-CAN engine / powertrain ──────────────────────────────────────────
    const val ID_TORQUE       = 0x070   // Torque at trans (Motorola bits 37-47) + RS suspension button (byte7 bit7)
    const val ID_LAUNCH_CTRL  = 0x225   // launch control, byte5 bit3 — MS-CAN per DigiCluster, diagnostics only (#289)
    const val ID_THROTTLE     = 0x076   // Throttle % (byte 0 × 0.392) — may not broadcast on all tunes
    const val ID_PEDALS       = 0x080   // Accel pedal (bits 0-9 LE ×0.1 %), brake (bit 2), reverse (bit 5)
    /** Focus RS 0x090, byte 2 in half kPa. Caller checked DLC. */
    internal fun engineBaroKpa(data: ByteArray): Double = ubyte(data, 2) * 0.5

    /** Focus RS 0x090, bytes 4 (low nibble) and 5, two rpm per count. Caller checked DLC. */
    internal fun engineRpm(data: ByteArray): Double =
        ((data[4].toInt() and 0x0F) shl 8 or (data[5].toInt() and 0xFF)) * 2.0

    const val ID_ENGINE_RPM   = 0x090   // RPM (byte4 low-nib|byte5 × 2), baro (byte2 × 0.5 kPa)
    const val ID_GAUGE_ILLUM  = 0x0C8   // Gauge brightness (bits 0-4), e-brake (byte3 bit 6)
    // 0x0F8 (RS_HS.dbc PCMmsg07): engine oil byte7 −60 °C, Boost byte5 ×0.01 bar gauge, PTU byte1 −50 °C — oil / PTU
    // bytes are the reverse of the DBC names, from a capture with oil and PTU replies on one clock (#229)
    const val ID_ENGINE_TEMPS = 0x0F8
    const val ID_SPEED        = 0x130   // Speed bytes 6-7 BE × 0.01 kph
    const val ID_LONG_ACCEL   = 0x160   // Longitudinal G bits 48-57 LE × 0.00390625 − 2.0
    const val ID_LAT_ACCEL    = 0x180   // Lateral G bits 16-25 LE × 0.00390625 − 2.0
    // 0x1B0 (AWDmsg01): DriveMode bit 55|4 Motorola = byte6 upper nibble.
    // DBC VAL_ 432: 0=Normal, 1=Sport(+Track), 2=Drift. Track is indistinct here.
    // Use 0x420 b6=0x11 + byte7 bit0 to disambiguate Sport (bit0=0) from Track (bit0=1).
    // Steady-state: byte4=0x00; button-event transitions: byte4 != 0.
    const val ID_DRIVE_MODE   = 0x1B0
    const val ID_ESC_ABS      = 0x1C0   // ESCMode MSB-first bit 10|2 — corrected from DBC 13|2
    // RS_HS.dbc ABSmsg03 (0x190): FL/FR/RL/RR wheel speeds — 15-bit Motorola × 0.011343006 km/h
    const val ID_WHEEL_SPEEDS = 0x190
    const val ID_GEAR         = 0x230   // Gear bits 0-3
    const val ID_AWD_TORQUE   = 0x2C0   // AWD actual left/right Nm (RS_HS.dbc AWDmsg02, MSB-first 20|12, 52|12)
    // RS_HS.dbc PCMmsg16 (0x2F0): CoolantTemp 10-bit Motorola −60°C, IntakeAirTemp 10-bit ×0.25−127°C
    const val ID_COOLANT      = 0x2F0

    // ── RS_HS.dbc PCMmsg17 (0x340): AmbientAirTemp byte7 signed ×0.25°C ──────
    // NOTE: This ID is PCMmsg17, NOT a TPMS broadcast. TPMS data comes from BCM Mode 22
    // polling only. The name ID_PCM_AMBIENT reflects the actual decoded signal.
    const val ID_PCM_AMBIENT  = 0x340
    const val ID_AMBIENT_TEMP = 0x1A4   // Ambient temp byte4 UNSIGNED × 0.25 °C (MS-CAN bridged, DigiCluster v1.0.46)

    // ── 0x040: Airbag indicator lamp + passenger occupancy (DigiCluster v1.0.73) ──
    // byte2 bits 7:6 encode SRS lamp state AND passenger-seat occupancy on the same nibble:
    //   0x80 (10__) = seat empty            →  airbag lamp OFF
    //   0x40 (01__) = seat occupied          →  airbag lamp OFF (empty state 'occupied by weight')
    //   0xC0 (11__) = bulb check / fault    →  airbag lamp ON
    //   0xD0 pattern during startup sweep   →  airbag lamp ON (transient)
    // Only (byte2 & 0xC0) == 0xC0 triggers the lamp; occupancy by itself does not.
    const val ID_SRS_STATUS = 0x040

    // ── 0x300: Charging/battery system fault (DigiCluster v1.0.73) ────────────
    // DigiCluster: "lights the battery lamp for a real charging/battery fault";
    // also bulb-checks for power modes 4–6 (Accessory → Ignition On) then clears
    // once engine is Running. Exact byte/bit mapping not published; capture pending.
    // Reserved as a known-ID so unknown-frame logger doesn't spam this during drives.
    const val ID_CHARGING_STATUS = 0x300

    // ── RS_HS.dbc SASMmsg01 (0x010): Steering wheel angle ──────────────────
    // SteeringWheelAngle : 54|15@0+ (0.04395,0) → (byte6&0x7F)<<8|byte7 × 0.04395 °
    // SteeringAngleSign  : 39|1@0+ (1,0)        → (byte4>>7)&1 → 1=CW(right) 0=CCW/left
    const val ID_STEERING     = 0x010

    // ── RS_HS.dbc PCMmsg10 (0x138): Clutch pedal position ────────────────────
    // ClutchPedalPosition : 17|10@0+ (0.1,0) [0|102.3] "%"
    // Extract: ((data[2] & 0x03) << 8 | data[3]) × 0.1 %
    const val ID_CLUTCH       = 0x138

    // ── RS_HS.dbc ABSmsg06 (0x1E0): Wheel rotation counts ─────────────────
    // 4 × 8-bit rolling counters (FL/FR/RL/RR) + 16-bit avg front speed × 0.01 km/h
    const val ID_WHEEL_ROT    = 0x1E0

    // ── RS_HS.dbc ABSmsg10 (0x252): Brake pressure ──────────────────────────
    // BrakePressureMeasured : 11|12@0+ (1,0) → (byte1&0x0F)<<8|byte2 raw 0-4095
    // Displayed as 0-100% (raw / 40.95) until bar calibration is confirmed.
    const val ID_BRAKE_PRESS  = 0x252

    // 0x420: empirically confirmed drive-mode detail (~600 ms broadcast).
    // DBC only documents LaunchControlStatus (bit 50, 1-bit) for this ID.
    // byte6: 0x10=Normal, 0x11=Sport/Track, 0x12=Drift.
    // byte7 bit 0 disambiguates: 0=Sport (0xCC), 1=Track (0xCD).
    // Corrected via SLCAN capture (2026-03-25, user-confirmed Sport = 0xCC).
    const val ID_DRIVE_MODE_EXT = 0x420

    // ── Steering wheel button events (community-discovered) ────────────────
    // 0x260: Auto Start Stop button (byte0 bit0, mask 0x01), as in the firmware definitions and the community map's
    // MSB-first bit numbering (#304); one parked press check saw it set for one press, on one car, engine off (#304).
    // Neither 0x260 byte 5 bit thought to be ESC Off (0x10, 0x08) is it on that car; its bit is not identified (#304).
    const val ID_BUTTONS_260   = 0x260

    // 0x2D8: byte0 bit7 (mask 0x80) flips once after each 0x260 start-stop press (one car, stationary, 10 of 10 presses;
    // #642). Set = start-stop switched off: the button lit in the owner's car check, and Ford's general Focus manual says a
    // lit switch means off. Not checked on a car where start-stop runs. DIAG shows it raw.
    const val ID_START_STOP_2D8 = 0x2D8

    // 0x305: Drive Mode button (byte4 bit2). Bit = 1 while button is held.
    // Lets us see button-press events ahead of the resolved mode change on 0x1B0+0x420.
    const val ID_DRIVE_MODE_BTN = 0x305

    // RS_HS.dbc PCMmsg30 (0x380): FuelLevelFiltered : 17|10@0+ (0.4,0) [0|102] "%"
    // Motorola big-endian, 10-bit, start bit 17 (MSB). Extract: (data[2]&0x03)<<8|data[3], ×0.4 %
    // Confirmed from live log: raw=254 → 101.6 % (full tank). Range-filtered 0–110 %.
    // No 12 V voltage broadcasts on HS-CAN. The PCM's polled 0x0304 (ObdResponseParser, #92) is the charging system's
    // target, not the battery's voltage (#365).
    const val ID_FUEL_LEVEL   = 0x380

    // ── 0x40A: Multiplexed VIN + odometer (community-discovered by @adamsouthern) ──
    // Mux bytes B0-B1: C1 00 / C1 01 / C1 02 = VIN segments; C0 01 = odometer (redundant)
    const val ID_VIN_MUX      = 0x40A

    // BCMmsg_x360 (0x360): Odometer — bytes [3:5] big-endian, 24-bit unsigned, 1 km/bit.
    // ~5 Hz broadcast. Full 24-bit value matches DID 0xDD01 exactly (no rollover needed).
    // Community-verified: Discussion #102 (@adamsouthern, 14-point linear test on 40K km car).
    // Corrected byte offset: was [5:6] (16-bit), now [3:5] (24-bit). Verified against
    // real car at 67,500 km: bytes 01 07 AC = 67500 km (diagnostic session 2026-03-21).
    const val ID_ODOMETER     = 0x360

    /** IDs actively decoded by [decode]. Used by frame coverage heatmap. */
    val KNOWN_IDS = setOf(
        ID_TORQUE, ID_LAUNCH_CTRL, ID_THROTTLE, ID_PEDALS, ID_ENGINE_RPM,
        ID_CLUTCH, ID_GAUGE_ILLUM, ID_ENGINE_TEMPS, ID_SPEED,
        ID_LONG_ACCEL, ID_LAT_ACCEL, ID_WHEEL_ROT,
        ID_DRIVE_MODE, ID_DRIVE_MODE_EXT, ID_ESC_ABS,
        ID_WHEEL_SPEEDS, ID_GEAR, ID_AWD_TORQUE, ID_COOLANT,
        ID_PCM_AMBIENT, ID_AMBIENT_TEMP,
        ID_FUEL_LEVEL, ID_ODOMETER, ID_VIN_MUX,
        ID_STEERING, ID_BRAKE_PRESS,
        ID_BUTTONS_260, ID_DRIVE_MODE_BTN, ID_START_STOP_2D8,
        ID_SRS_STATUS, ID_CHARGING_STATUS
    )

    /**
     * The fewest data bytes each ID's decoder reads (#551): a frame shorter than this is one the decoder ignores. The
     * frame loop refuses and counts such a frame ([minBytes]), so a spliced adapter line whose leftover length happens
     * to match its DLC digit (a one-byte 0x0F8) is counted instead of reaching the inventory as an unknown frame. Each
     * value is the length check in [decode] (`SlcanShortFrameTest` holds them together). No entry = any length passes:
     * 0x300 reads no byte, and IDs the app doesn't decode (module replies included) keep whatever length they have.
     */
    private val MIN_BYTES: Map<Int, Int> = mapOf(
        ID_ENGINE_RPM to 6, ID_ENGINE_TEMPS to 8, ID_SPEED to 8, ID_COOLANT to 8, ID_THROTTLE to 1, ID_PEDALS to 2,
        ID_LONG_ACCEL to 8, ID_LAT_ACCEL to 8, ID_STEERING to 8, ID_BRAKE_PRESS to 3, ID_GAUGE_ILLUM to 4,
        ID_PCM_AMBIENT to 8, ID_AMBIENT_TEMP to 5, ID_SRS_STATUS to 3, ID_WHEEL_SPEEDS to 8, ID_AWD_TORQUE to 8,
        ID_DRIVE_MODE to 7, ID_DRIVE_MODE_EXT to 8, ID_ESC_ABS to 2, ID_LAUNCH_CTRL to 6, ID_BUTTONS_260 to 6,
        ID_START_STOP_2D8 to 1,
        ID_DRIVE_MODE_BTN to 5, ID_GEAR to 1, ID_TORQUE to 6, ID_ODOMETER to 6, ID_CLUTCH to 4, ID_WHEEL_ROT to 6,
        ID_FUEL_LEVEL to 4, ID_VIN_MUX to 7,
    )

    /** The fewest data bytes [id]'s decoder reads, or null when any length passes (#551, [MIN_BYTES]). */
    fun minBytes(id: Int): Int? = MIN_BYTES[id]

    /** A frame on [id] with [size] data bytes is shorter than its decoder reads (#551). */
    fun shorterThanDecoderNeeds(id: Int, size: Int): Boolean = size < (MIN_BYTES[id] ?: 0)

    /**
     * Freshness tags written by each passive CAN decoder (#194). Only fields the UI
     * classifies via `fieldLastUpdateMs` (THERMAL availability) need an entry.
     * Stamped through [stampFresh]: throttled per ID ([CAN_STAMP_THROTTLE_MS]), except a drive-mode or ESC change, at once.
     */
    /**
     * CAN freshness tags checked by DemoSimulatorTest. The simulator derives gear without 0x230. Exclude the 0x2D8
     * receipt: demo simulates no start-stop state, so it has no frame to stamp and the row stays unknown there (#748).
     */
    val canStampTags: Set<String> get() = (FRESH_TAGS.values.flatMap { it.toList() }.toSet() +
        setOf(MODE_RESOLVED_DETAIL_TAG, MODE_DETAIL_PAIR_TAG, MODE_RESOLVED_PAIR_TAG, MODE_RUN_PREV_TAG) +
        com.openrs.dash.data.LaunchControl.CAN_TAGS) - com.openrs.dash.data.StartStop.TAG

    /**
     * Drive-mode provenance (#252) — times only, in fieldLastUpdateMs (no VehicleState field: the 255-slot ceiling), all
     * derived from the state passed in (decode and stamping run inside a CAS `update {}`, so no decoder-global run state):
     *  - [MODE_DETAIL_TAG]: receipt of the latest DOCUMENTED 0x420 detail (every frame, ~600 ms);
     *  - [MODE_DETAIL_PAIR_TAG]: receipt of the detail before it when the two agree (same byte 6 class and bit 0) —
     *    corroboration of the latest detail; absent while the last two disagree;
     *  - [modeRunTag] (one at a time): the mode of the current run of resolved 0x1B0 reports, valued at the run's start;
     *  - "driveMode": the latest stamped resolve of that run (on a change, on the run's second report, then ≤ 1 / s);
     *  - [MODE_RUN_PREV_TAG]: the stamped resolve before it in the same run — two agreeing 0x1B0 reports; absent after a
     *    change until the next one;
     *  - [MODE_RESOLVED_DETAIL_TAG] / [MODE_RESOLVED_PAIR_TAG]: the detail / detail pair the latest stamped resolve used.
     */
    const val MODE_DETAIL_TAG = "driveModeDetail"
    const val MODE_RESOLVED_DETAIL_TAG = "driveModeResolvedDetail"
    const val MODE_DETAIL_PAIR_TAG = "driveModeDetailPair"
    const val MODE_RESOLVED_PAIR_TAG = "driveModeResolvedPair"
    const val MODE_RUN_PREV_TAG = "driveModeRunPrev"
    internal const val MODE_RUN_PREFIX = "driveModeRun."
    private const val DETAIL_KEY_PREFIX = "driveModeDetailKey."
    fun modeRunTag(mode: DriveMode) = MODE_RUN_PREFIX + mode.name

    private val FRESH_TAGS: Map<Int, Array<String>> = mapOf(
        ID_ENGINE_TEMPS to arrayOf("oilTempC", "ptuTempC", "boostKpa"),   // boostKpa = 0x0F8 receipt (#207)
        ID_ESC_ABS      to arrayOf("escStatus"),                         // ESC confirmation needs a post-request frame (#125)
        ID_DRIVE_MODE   to arrayOf("driveMode"),                         // drive-mode confirmation: a resolved 0x1B0 after the request
        ID_DRIVE_MODE_EXT to arrayOf(MODE_DETAIL_TAG),                   // the 0x420 detail a Sport / Track resolve rests on (#252)
        ID_COOLANT      to arrayOf("coolantTempC", "intakeTempC"),
        ID_AMBIENT_TEMP to arrayOf("ambientTempC"),
        ID_PCM_AMBIENT  to arrayOf("ambientTempC"),
        ID_SPEED        to arrayOf(SPEED_TAG),                           // the car's speed is known on this connection (#335)
        // #722: receipt of the frames a drive point's other car values come from, so a stored value is a current one
        ID_FUEL_LEVEL   to arrayOf("fuelLevelPct"),
        ID_ENGINE_RPM   to arrayOf(RPM_TAG),
        ID_GEAR         to arrayOf(GEAR_TAG),
        ID_THROTTLE     to arrayOf(THROTTLE_TAG),
        ID_PEDALS       to arrayOf(PEDAL_TAG),
        ID_LAT_ACCEL    to arrayOf(LAT_G_TAG),
        ID_LONG_ACCEL   to arrayOf(LONG_G_TAG),
        ID_WHEEL_SPEEDS to arrayOf(WHEELS_TAG),
        ID_BRAKE_PRESS  to arrayOf(BRAKE_TAG),
        ID_STEERING     to arrayOf(STEERING_TAG),
        // #748: receipt of 0x2D8, so a start-stop state held after its frames stopped reads as unknown
        ID_START_STOP_2D8 to arrayOf(com.openrs.dash.data.StartStop.TAG),
    )

    /** Receipt tags of the frames behind a drive point's car values (#722), stamped at most once a second per ID. */
    const val RPM_TAG = "rpm"
    const val GEAR_TAG = "gear"
    const val THROTTLE_TAG = "throttlePct"
    const val PEDAL_TAG = "accelPedalPct"
    const val LAT_G_TAG = "lateralG"
    const val LONG_G_TAG = "longitudinalG"
    const val WHEELS_TAG = "wheelSpeeds"
    const val BRAKE_TAG = "brakePressure"
    const val STEERING_TAG = "steeringAngle"

    /** Freshness tag of the car's speed (0x130), cleared at every new connection (#335). */
    const val SPEED_TAG = "speedKph"

    /**
     * 0x1A4 plausibility ceiling (#185). The unsigned ×0.25 decode can't express sub-zero
     * ambient, so a cold-day raw byte would read +55–64 °C; above this it's rejected.
     */
    const val AMBIENT_1A4_MAX_C = 55.0

    /**
     * Diagnostic description + issue for a recognized frame whose decode left state
     * unchanged (reserved IDs, rejected readings). Raw bytes go to the frame log, so a
     * future capture can recover the true encoding.
     */
    fun describeUnchanged(id: Int, data: ByteArray): Pair<String, String?> = when (id) {
        ID_AMBIENT_TEMP -> {
            val raw = if (data.size >= 5) data[4].toInt() and 0xFF else -1
            "ambient 0x1A4 raw=0x%02X (%.2f°C unsigned) rejected".format(Locale.ROOT, raw, raw * 0.25) to
                "0x1A4 > ${AMBIENT_1A4_MAX_C}°C — likely sub-zero, encoding pending (#185)"
        }
        ID_SRS_STATUS      -> (if (data.size < 3) "srs=0x040 too short (no byte 2), lamp unchanged"
                               else "srs=0x040 lamp unchanged (byte2=0x%02X)".format(Locale.ROOT, data[2].toInt() and 0xFF)) to null
        ID_CHARGING_STATUS -> "chargingStatus=0x300 (byte mapping pending)" to null
        else               -> "0x%03X recognized, no state change".format(Locale.ROOT, id) to null
    }

    /** Re-stamp an unchanged report's tags at most this often — avoids a map copy on every frame. */
    const val CAN_STAMP_THROTTLE_MS = 1_000L

    fun freshTagsFor(id: Int): Array<String>? = FRESH_TAGS[id]

    /**
     * Returns [decoded] with [id]'s freshness tags stamped at [now] when the previous stamp
     * in [previous] is older than [CAN_STAMP_THROTTLE_MS]; otherwise [decoded] unchanged.
     * Pure (reads only its inputs), so it is safe inside a StateFlow.update{} CAS lambda.
     * Drive mode (#252): a documented 0x420 detail is stamped on every frame (~600 ms, never throttled — its receipt time
     * is provenance); a 0x1B0 that changes the resolved mode is stamped at once (a change inside the throttle used to keep
     * the previous report's stamp), and every 0x1B0 stamp records the detail receipt it resolved with.
     * ESC (#125): a 0x1C0 frame whose [VehicleState.escStatus] differs from [previous]'s is stamped at once, the same way.
     * That extra stamp leaves the 1 s reports on their own rhythm ([ESC_REPORT_TICK_TAG]), so a change just before a request
     * can't delay the first report after it.
     */
    fun stampFresh(
        id: Int, previous: VehicleState, decoded: VehicleState, now: Long, nanos: Long? = null, elapsedNanos: Long? = null,
    ): VehicleState {
        if (id == ID_DRIVE_MODE_EXT) return stampDetail(previous, decoded, now, nanos)
        // #289: every 0x225 frame, not throttled — diagnostics give its age (it never reaches the screen)
        if (id == ID_LAUNCH_CTRL) return decoded.markFresh(com.openrs.dash.data.LaunchControl.TAG_225, now = now)
        if (id == ID_DRIVE_MODE) return stampResolve(previous, decoded, now, nanos)
        val tags = FRESH_TAGS[id] ?: return decoded
        if (id == ID_ESC_ABS) return stampEsc(previous, decoded, now, nanos)
        if (id == ID_START_STOP_2D8 && (nanos != null || elapsedNanos != null ||
                previous.controlReceipts.startStop != null || previous.controlReceipts.startStopElapsedNanos != null)) {
            // Awake time orders the reply against submission. Elapsed time includes time in suspend.
            return decoded.copy(controlReceipts = previous.controlReceipts.copy(
                startStop = nanos, startStopElapsedNanos = elapsedNanos))
                .markFresh(*tags, now = now)
        }
        // A loss and recovery may fall entirely between two GPS fixes.
        if (id == ID_FUEL_LEVEL) {
            val last = previous.fieldLastUpdateMs["fuelLevelPct"]
            // Every receipt matters. A throttled stamp can turn a continuous stream into a false gap.
            val stamped = decoded.markFresh(*tags, now = now)
            val lastNanos = previous.controlReceipts.fuelReceiptNanos
            val lastElapsed = previous.controlReceipts.fuelElapsedNanos
            val limit = com.openrs.dash.data.BoostRule.LINK_FRESH_MS * 1_000_000L
            // An awake clock alone misses suspend. Never subtract timestamps from different clocks.
            val elapsedGap = (nanos != null && lastNanos != null && nanos - lastNanos !in 0L..limit) ||
                (if (lastElapsed != null && elapsedNanos != null) elapsedNanos - lastElapsed !in 0L..limit
                 else elapsedNanos != lastElapsed)
            val epoch = when {
                decoded.fuelLevelPct <= 0 -> null
                elapsedGap || last == null || now - last !in 0L..com.openrs.dash.data.BoostRule.LINK_FRESH_MS ||
                    previous.controlReceipts.fuelEpoch == null -> stamped.decodeSeq["fuelLevelPct"]
                else -> previous.controlReceipts.fuelEpoch
            }
            return stamped.copy(controlReceipts = stamped.controlReceipts.copy(
                fuelEpoch = epoch, fuelReceiptNanos = nanos, fuelElapsedNanos = elapsedNanos))
        }
        // Do this before stamp throttling. Reading the held state or decoding another ID cannot confirm a spike.
        val prior = previous.controlReceipts
        if (id == ID_SPEED) {
            val high = decoded.speedKph.takeIf { it > ExtremeReceipt.SPEED_KPH }?.let {
                ExtremeReceipt.next(prior.highSpeed, it, now, nanos, tolerance = 5.0, elapsedNanos = elapsedNanos)
            }
            val exact = decoded.copy(controlReceipts = prior.copy(highSpeed = high, speedReceiptMs = now,
                speedReceiptNanos = nanos, speedElapsedNanos = elapsedNanos, tripSpeed = null,
                speedRise = PendingRise.speed(previous, decoded.speedKph, now, nanos, elapsedNanos, high)))
            val last = previous.fieldLastUpdateMs[SPEED_TAG]
            return if (last != null && high == null && prior.highSpeed == null && now - last in 0 until CAN_STAMP_THROTTLE_MS)
                exact else exact.markFresh(*tags, now = now)
        }
        val exact = when (id) {
            ID_PEDALS -> decoded.copy(controlReceipts = prior.copy(reverseReceipt = FrameReceipt(now, nanos, elapsedNanos)))
            ID_GEAR -> decoded.copy(controlReceipts = prior.copy(gearReceipt = FrameReceipt(now, nanos, elapsedNanos)))
            ID_THROTTLE -> decoded.copy(controlReceipts = prior.copy(throttleReceipt = FrameReceipt(now, nanos, elapsedNanos)))
            ID_BRAKE_PRESS -> decoded.copy(controlReceipts = prior.copy(brakeReceipt = FrameReceipt(now, nanos, elapsedNanos)))
            ID_WHEEL_SPEEDS -> decoded.copy(controlReceipts = prior.copy(wheelsReceipt = FrameReceipt(now, nanos, elapsedNanos)))
            ID_STEERING -> decoded.copy(controlReceipts = prior.copy(steeringReceipt = FrameReceipt(now, nanos, elapsedNanos)))
            ID_LAT_ACCEL -> decoded.copy(controlReceipts = prior.copy(lateralReceipt = FrameReceipt(now, nanos, elapsedNanos)))
            ID_LONG_ACCEL -> decoded.copy(controlReceipts = prior.copy(longitudinalReceipt = FrameReceipt(now, nanos, elapsedNanos)))
            ID_ENGINE_TEMPS -> {
                val oil = decoded.oilTempC.takeIf { it > ExtremeReceipt.OIL_C }?.let {
                    ExtremeReceipt.next(prior.highOil, it, now, nanos, tolerance = 2.0, elapsedNanos = elapsedNanos)
                }
                // Byte 5 and byte 7 share the frame. Each needs its own corroboration.
                val boost = decoded.boostKpa.takeIf { it >= ExtremeReceipt.BOOST_STORED }?.let {
                    ExtremeReceipt.next(prior.highBoost, it, now, nanos,
                        tolerance = 255.0 - ExtremeReceipt.BOOST_KPA, elapsedNanos = elapsedNanos)
                }
                // The existing high-oil check already demands a second frame. Never count one twice.
                val history = when {
                    oil == null -> TemperatureHistory.next(prior.oilHistory, decoded.oilTempC, now, nanos, elapsedNanos = elapsedNanos)
                    oil.confirmed -> TemperatureHistory(decoded.oilTempC, now, nanos, elapsedNanos = elapsedNanos)
                    else -> prior.oilHistory?.copy(pending = null)
                }
                val stamped = decoded.copy(controlReceipts = prior.copy(
                    highOil = oil, highBoost = boost, oilHistory = history, boostElapsedNanos = elapsedNanos))
                if (oil != null || prior.highOil != null || boost != null || prior.highBoost != null) {
                    return stamped.markFresh(*tags, now = now)
                }
                stamped
            }
            ID_COOLANT -> decoded.copy(controlReceipts = prior.copy(
                intakeElapsedNanos = elapsedNanos,
                coolantHistory = TemperatureHistory.next(prior.coolantHistory, decoded.coolantTempC, now, nanos, elapsedNanos = elapsedNanos)))
            // #251: isolated ambient drops from 7.25 to 4 and 0 °C. Only history waits for confirmation.
            ID_PCM_AMBIENT, ID_AMBIENT_TEMP -> decoded.copy(controlReceipts = prior.copy(
                ambientElapsedNanos = elapsedNanos,
                ambientHistory = TemperatureHistory.next(
                    prior.ambientHistory, decoded.ambientTempC, now, nanos,
                    jumpC = 3.0, alternateSource = id == ID_AMBIENT_TEMP, elapsedNanos = elapsedNanos,
                )))
            // Barometer age must follow the last 0x090 even inside the RPM stamp throttle.
            ID_ENGINE_RPM -> decoded.copy(controlReceipts = prior.withRpm(previous.rpm, decoded.rpm, now, nanos, elapsedNanos))
            else -> decoded
        }
        val last = previous.fieldLastUpdateMs[tags[0]] ?: 0L
        // A stamp later than now (the phone's clock stepped back) is due at once, or no frame would renew it until the
        // clock passed it and every value would read as stopped meanwhile (#722)
        return if (now - last in 0 until CAN_STAMP_THROTTLE_MS) exact else exact.markFresh(*tags, now = now)
    }

    /** Last 1 s report of 0x1C0: the throttle's own clock, separate from the `escStatus` stamp that a change also moves. */
    internal const val ESC_REPORT_TICK_TAG = "escStatusReportTick"

    /** Prefix of the per-frame ESC keys. CAN-only and partly signalled by absence, so ObdMerge never takes them from a reply (#125). */
    const val ESC_FRAME_PREFIX = "escFrame"
    /** Receipt of the latest 0x1C0 frame, whatever it reported. Not throttled: rule C reads frames, not 1 s reports (#125). */
    const val ESC_FRAME_TAG = "escFrameLast"
    /** Receipt of the frame before it, only when both report the same ESC mode. */
    const val ESC_FRAME_PREV_TAG = "escFramePrev"

    private fun stampEsc(previous: VehicleState, decoded: VehicleState, now: Long, nanos: Long?): VehicleState {
        val lastReport = previous.fieldLastUpdateMs[ESC_REPORT_TICK_TAG] ?: 0L
        val stamped = when {
            now < lastReport || now - lastReport >= CAN_STAMP_THROTTLE_MS -> decoded.markFresh("escStatus", ESC_REPORT_TICK_TAG, now = now)
            decoded.escStatus != previous.escStatus -> decoded.markFresh("escStatus", now = now)
            else -> decoded
        }
        val m = HashMap(stamped.fieldLastUpdateMs)
        val prev = previous.fieldLastUpdateMs[ESC_FRAME_TAG]?.takeIf { decoded.escStatus == previous.escStatus }
        if (prev != null) m[ESC_FRAME_PREV_TAG] = prev else m.remove(ESC_FRAME_PREV_TAG)
        m[ESC_FRAME_TAG] = now
        val old = previous.controlReceipts
        val receipts = nanos?.let {
            old.copy(esc = it, previousEsc = old.esc.takeIf { prev != null })
        }
        return stamped.copy(fieldLastUpdateMs = m, controlReceipts = receipts ?: old)
    }

    /** A documented 0x420 (the decoder just stored it in [modeDetail420]); undocumented ones never get here. */
    private fun stampDetail(previous: VehicleState, decoded: VehicleState, now: Long, nanos: Long?): VehicleState {
        val key = DETAIL_KEY_PREFIX + "%02X.%d".format(Locale.ROOT, (modeDetail420 ushr 8) and 0xFB, modeDetail420 and 0x01)
        val before = previous.fieldLastUpdateMs
        val m = decoded.fieldLastUpdateMs.toMutableMap()
        m.keys.removeAll { it.startsWith(DETAIL_KEY_PREFIX) && it != key }
        val agreesWithPrevious = before.containsKey(key)
        val prevAt = before[MODE_DETAIL_TAG]
        if (agreesWithPrevious && prevAt != null) m[MODE_DETAIL_PAIR_TAG] = prevAt else m.remove(MODE_DETAIL_PAIR_TAG)
        m[key] = now
        m[MODE_DETAIL_TAG] = now
        m[com.openrs.dash.data.LaunchControl.TAG_420] = now   // #289: the "LC" bit's own receipt, on every documented frame
        val old = previous.controlReceipts
        val receipts = nanos?.let {
            old.copy(detail = it, detailPair = old.detail.takeIf { agreesWithPrevious })
        }
        return decoded.copy(fieldLastUpdateMs = m, controlReceipts = receipts ?: old)
    }

    /** A resolved 0x1B0 report of [VehicleState.driveMode] (the decoder only returns a new state for those). */
    private fun stampResolve(previous: VehicleState, decoded: VehicleState, now: Long, nanos: Long?): VehicleState {
        val runTag = modeRunTag(decoded.driveMode)
        val before = previous.fieldLastUpdateMs
        val sameRun = before.containsKey(runTag)
        val last = before["driveMode"] ?: 0L
        // A pair corroborates a mode only if its details are of that mode: Normal's 10C4 and Drift's 12C4 read bit 0 = 0 like Sport's (#252)
        val pair = before[MODE_DETAIL_PAIR_TAG]?.takeIf { detailsMatch(decoded.driveMode, before) }
        val due = !sameRun || now < last || !before.containsKey(MODE_RUN_PREV_TAG) || now - last >= CAN_STAMP_THROTTLE_MS ||
            (pair != null && !before.containsKey(MODE_RESOLVED_PAIR_TAG))   // the first matching pair shouldn't wait a second for a report
        if (!due) return decoded
        val m = decoded.fieldLastUpdateMs.toMutableMap()
        m.keys.removeAll { it.startsWith(MODE_RUN_PREFIX) && it != runTag }
        if (!sameRun) { m[runTag] = now; m.remove(MODE_RUN_PREV_TAG) } else m[MODE_RUN_PREV_TAG] = last
        m["driveMode"] = now
        before[MODE_DETAIL_TAG]?.let { m[MODE_RESOLVED_DETAIL_TAG] = it }
        pair?.let { m[MODE_RESOLVED_PAIR_TAG] = it } ?: m.remove(MODE_RESOLVED_PAIR_TAG)
        val old = previous.controlReceipts
        val receipts = nanos?.let {
            old.copy(mode = it, previousMode = old.mode.takeIf { sameRun },
                runStart = if (sameRun) old.runStart ?: it else it,
                resolvedPair = old.detailPair.takeIf { pair != null })
        }
        return decoded.copy(fieldLastUpdateMs = m, controlReceipts = receipts ?: old)
    }

    /** The current detail is byte 6 = 0x11 (launch-control bit aside) with the bit 0 of [mode]. Read from the stamps: pure, for the CAS. */
    private fun detailsMatch(mode: DriveMode, stamps: Map<String, Long>) = when (mode) {
        DriveMode.SPORT -> stamps.containsKey(DETAIL_KEY_PREFIX + "11.0")
        DriveMode.TRACK -> stamps.containsKey(DETAIL_KEY_PREFIX + "11.1")
        else -> false
    }

    fun decode(id: Int, data: ByteArray, state: VehicleState): VehicleState? {
        if (id !in KNOWN_IDS) return null
        val n   = data.size
        val now = System.currentTimeMillis()

        return when (id) {

            // ── 0x090: RPM + barometric pressure ──────────────────────────────
            // RPM:  (byte4 & 0x0F) << 8 | byte5  × 2   [Motorola bits 36-47]
            // Baro: byte2 × 0.5 kPa                      [Motorola bits 16-23]
            ID_ENGINE_RPM -> if (n >= 6) state.copy(
                rpm                = engineRpm(data),
                barometricPressure = engineBaroKpa(data),
                lastUpdate         = now
            ) else null

            // ── 0x0F8: Engine oil temp + boost + PTU temp ─────────────────────
            // PCMmsg07 (20 ms broadcast). Offsets travel with their bytes:
            //   byte7, raw−60 °C → ENGINE OIL. The DBC names it PTUTemp (63|8@0+ (1,−60)); in one car's capture the
            //                    oil reply (ICM 0x78C DID 0x6017, same clock) tracked it (#229).
            //   Boost         : 47|8@0+ (0.01,0)   → byte5, raw×0.01 bar (1 kPa) gauge, unsigned — the DBC's definition;
            //                    physical identity / reference / scale unverified (#207)
            //                    stored as gauge + 101.325 (the displayBoost form) — independent of baro, so a baro
            //                    arriving or changing later can't shift it (#207). Receipt is stamped ("boostKpa").
            //   byte1, raw−50 °C → PTU. The DBC names it EngineOilTemp (15|8@0+ (1,−50)); in the same capture the
            //                    PTU reply (PCM 0x7E8 DID 0x070D) tracked it, ~20 °C away from byte 7 throughout (#229).
            //   Drives recorded before this carry no DriveEntity.oilPtuMapping (OilPtuMapping) — never relabelled.
            ID_ENGINE_TEMPS -> if (n >= 8) {
                state.copy(
                    oilTempC   = (ubyte(data, 7) - 60).toDouble(),
                    boostKpa   = ubyte(data, 5).toDouble() + 101.325,
                    ptuTempC   = (ubyte(data, 1) - 50).toDouble(),
                    lastUpdate = now
                )
            } else null

            // ── 0x130: Vehicle speed ───────────────────────────────────────────
            // bytes 6-7 big-endian × 0.01 km/h  [verified]
            ID_SPEED -> if (n >= 8) state.copy(
                speedKph   = word(data, 6) * 0.01,
                lastUpdate = now
            ) else null

            // ── 0x2F0: Coolant + intake air temperature ───────────────────────
            // RS_HS.dbc PCMmsg16 (90 ms broadcast):
            //   EngineCoolantTemp : 33|10@0+ (1,−60)     → ((data[4]&0x03)<<8|data[5]) − 60 °C
            //   IntakeAirTemp     : 49|10@0+ (0.25,−127) → ((data[6]&0x03)<<8|data[7]) × 0.25 − 127 °C
            // The top 2 bits of each 10-bit Motorola signal live in the low 2 bits of
            // bytes 4 and 6 respectively; the lower 8 bits are bytes 5 and 7.
            ID_COOLANT -> if (n >= 8) state.copy(
                coolantTempC = (((data[4].toInt() and 0x03) shl 8) or ubyte(data, 5)).toDouble() - 60.0,
                intakeTempC  = (((data[6].toInt() and 0x03) shl 8) or ubyte(data, 7)).toDouble() * 0.25 - 127.0,
                lastUpdate   = now
            ) else null

            // ── 0x076: Throttle position ───────────────────────────────────────
            ID_THROTTLE -> if (n >= 1) state.copy(
                throttlePct = ubyte(data, 0) * 0.392,
                throttleHasSource = true,
                lastUpdate  = now
            ) else null

            // ── 0x080: Accelerator pedal + reverse ────────────────────────────
            // Accel pedal: bits 0-9 little-endian × 0.1 %  [verified]
            // Reverse:     bit 5 of byte0                   [verified]
            // NOTE: brake is boolean (bit 2) but brakePressure field not set here —
            //       No brake pressure on HS-CAN 0x080.
            ID_PEDALS -> if (n >= 2) state.copy(
                accelPedalPct = ((data[0].toInt() and 0x03) shl 8 or (data[1].toInt() and 0xFF)) * 0.1,
                reverseStatus = (data[0].toInt() and 0x20) != 0,
                lastUpdate    = now
            ) else null

            // ── 0x160: Longitudinal acceleration ──────────────────────────────
            // bits 48-57 little-endian: (byte6 & 0x03) << 8 | byte7, × 0.00390625 − 2.0 g
            // Range: −2.0 to +1.996 g. Invalid pattern: byte6 & 0x03 == 0x03 && byte7 == 0xFF
            ID_LONG_ACCEL -> if (n >= 8) {
                val b6 = data[6].toInt() and 0xFF
                val b7 = data[7].toInt() and 0xFF
                if ((b6 and 0x03) == 0x03 && b7 >= 0xFE) null
                else state.copy(
                    longitudinalG = ((b6 and 0x03) shl 8 or b7) * 0.00390625 - 2.0,
                    lastUpdate    = now
                )
            } else null

            // ── 0x180: Lateral acceleration + Yaw rate ─────────────────────────
            // RS_HS.dbc ABSmsg02 (10 ms broadcast):
            //   LatAccelMeasured  : 17|10@0+ (0.00390625,-2)
            //     = (byte2 & 0x03) << 8 | byte3, × 0.00390625 − 2.0 g
            //   YawRateMeasured   : 35|12@0+ (0.03663,-75)
            //     = (byte4 & 0x0F) << 8 | byte5, × 0.03663 − 75.0 °/s
            //     Range: ±75 °/s (raw 0=−75, raw 2048≈0, raw 4095=+75).
            //     NOTE: manual extraction required — the yaw signal uses standard DBC
            //     LSB-first Motorola bit numbering (bit 35 = byte4 pos3), while the
            //     bits() helper uses MSB-first network addressing, which gives ~37.5°/s
            //     for a stationary vehicle.  Validated against 0x213 cross-reference and
            //     physical lat-G / yaw / speed triangle from live log data.
            // Invalid pattern for lat G: byte2 & 0x03 == 0x03 && byte3 == 0xFF
            ID_LAT_ACCEL -> if (n >= 8) {
                val b0 = data[0].toInt() and 0xFF
                val b1 = data[1].toInt() and 0xFF
                val b2 = data[2].toInt() and 0xFF
                val b3 = data[3].toInt() and 0xFF
                if ((b2 and 0x03) == 0x03 && b3 >= 0xFE) null
                else state.copy(
                    lateralG   = ((b2 and 0x03) shl 8 or b3) * 0.00390625 - 2.0,
                    yawRate    = ((ubyte(data, 4) and 0x0F) shl 8 or ubyte(data, 5)) * 0.03663 - 75.0,
                    verticalG  = ((b0 and 0x03) shl 8 or b1) * 0.00390625 - 2.0,
                    lastUpdate = now
                )
            } else null

            // ── 0x010: Steering wheel angle ────────────────────────────────────
            // RS_HS.dbc SASMmsg01 (10 ms broadcast):
            //   SteeringWheelAngle : 54|15@0+ (0.04395,0)
            //     = (byte6 & 0x7F) << 8 | byte7, × 0.04395 °
            //     Range: 0–1440 °.
            //   SteeringAngleSign  : 39|1@0+  (1,0)
            //     = (byte4 >> 7) & 1 → 1=CW/right 0=CCW/left
            //     NOTE: same DBC convention correction as yaw rate — LSB-first Motorola.
            //     Manual extraction confirmed correct: shows ≈−360° at full steering lock
            //     during a U-turn and plausible small angles (≤10°) while parked.
            ID_STEERING -> if (n >= 8) {
                val angleMag = ((ubyte(data, 6) and 0x7F) shl 8 or ubyte(data, 7)) * 0.04395
                val signBit  = (ubyte(data, 4) shr 7) and 1
                state.copy(
                    steeringAngle = if (signBit == 1) angleMag else -angleMag,
                    lastUpdate    = now
                )
            } else null

            // ── 0x252: Brake pressure ──────────────────────────────────────────
            // RS_HS.dbc ABSmsg10 (20 ms broadcast):
            //   BrakePressureMeasured : 11|12@0+ (1,0)
            //     = (byte1 & 0x0F) << 8 | byte2, raw 0–4095
            //     NOTE: same DBC convention correction — LSB-first Motorola.
            //     bit 11 = byte1 pos3; 4 bits from byte1 low-nibble + byte2 = 12 bits.
            // Units unconfirmed — displayed as 0–100 scale (raw / 40.95) until bar
            // calibration is verified from a live log with known brake pressure.
            // Live log confirmed: raw=912 at initial brake application → 22.3%.
            ID_BRAKE_PRESS -> if (n >= 3) {
                val brakeRaw = (ubyte(data, 1) and 0x0F) shl 8 or ubyte(data, 2)
                state.copy(brakePressure = brakeRaw / 40.95, lastUpdate = now)
            } else null

            // ── 0x0C8: Gauge illumination + e-brake + ignition ─────────────────
            // Brightness: bits 0-4 of byte0  [verified]
            // E-brake:    bit 6 of byte3      [verified]
            // Ignition:   bits 3-6 of byte2   [Confirmed via SLCAN: 0x3E→7=Run, 0x3A→7=Run]
            ID_GAUGE_ILLUM -> if (n >= 4) state.copy(
                gaugeIllumination = data[0].toInt() and 0x1F,
                eBrake            = (data[3].toInt() and 0x40) != 0,
                ignitionStatus    = (ubyte(data, 2) shr 3) and 0x0F,
                lastUpdate        = now
            ) else null

            // ── 0x340: PCMmsg17 (HS-CAN) — AmbientAirTemp only ─────────────────
            // RS_HS.dbc PCMmsg17: AmbientAirTemp : 63|8@0− → byte7 signed × 0.25 °C
            // Bytes 2-5 are PCM engine signals (NOT TPMS — TPMS is BCM Mode 22 only).
            // Signed byte range [-128,127] × 0.25 = [-32.0, 31.75] — always in valid range.
            ID_PCM_AMBIENT -> if (n >= 8) {
                state.copy(ambientTempC = data[7].toInt().toDouble() * 0.25, lastUpdate = now)
            } else null

            // ── 0x1A4: Ambient temperature — MS-CAN bridged via GWM ──────────
            // Byte 4 is UNSIGNED × 0.25 °C (DigiCluster v1.0.46 correction).
            // Early can1_ms.json spec said signed int8 — that caused values above 127 raw
            // (~32°C / 90°F) to wrap negative. Confirmed on-car: raw 0x82 (130) × 0.25 = 32.5°C.
            // Range: 0..63.75°C — this CANNOT represent sub-zero ambient, so the true encoding
            // likely has an offset/scale we haven't captured (#185). Until a sub-zero capture
            // pins it down, readings above AMBIENT_1A4_MAX_C are ignored (state returned
            // unchanged → 0x340 PCM ambient keeps the value) and the raw byte is logged.
            ID_AMBIENT_TEMP -> if (n >= 5) {
                val c = (data[4].toInt() and 0xFF) * 0.25
                if (c > AMBIENT_1A4_MAX_C) state
                else state.copy(ambientTempC = c, lastUpdate = now)
            } else null

            // ── 0x040: SRS (airbag) lamp — DigiCluster v1.0.73 ─────────────────
            // byte2 bits 7:6 share the SRS state and passenger occupancy encoding:
            //   0x80 = seat empty           →  lamp OFF
            //   0x40 = seat occupied        →  lamp OFF
            //   0xC0 = bulb check / fault   →  lamp ON   (both bits set)
            //   0xD0 = bulb-check sweep     →  lamp ON   (transient during startup)
            // Only (byte2 & 0xC0) == 0xC0 lights the lamp. Occupancy alone must not.
            // 0x435 per-zone airbag status is intentionally NOT decoded here — DigiCluster
            // confirmed it crosstalks with occupancy and false-triggers the lamp.
            // Stored as VehicleState.lamps.srs (#199). A frame that repeats the current value returns the same
            // instance (no StateFlow emit, #192); a frame too short to hold byte 2 updates nothing.
            ID_SRS_STATUS -> if (n < 3) state else {
                val on = (data[2].toInt() and 0xC0) == 0xC0
                if (state.lamps.srs == on) state else state.copy(lamps = state.lamps.copy(srs = on))
            }

            // ── 0x300: Charging/battery system fault ──────────────────────────
            // DigiCluster v1.0.73 confirms this ID lights the battery lamp for real faults
            // (plus bulb-check in power modes 4–6, clearing once engine runs). The exact
            // byte/bit layout isn't published; without a car-side capture of a known-fault
            // vs clean state we cannot select the bit. Returned unchanged so the frame is logged
            // as recognized (not unknown) with no state update until mapping is confirmed (#189).
            ID_CHARGING_STATUS -> state

            // ── 0x190: Wheel speeds — RS_HS.dbc ABSmsg03 (10 ms broadcast) ────
            // FrontLeftWheelSpeed  : 6|15@0+ (0.011343006,0)  → ((data[0]&0x7F)<<8)|data[1]
            // FrontRightWheelSpeed : 22|15@0+ (0.011343006,0) → ((data[2]&0x7F)<<8)|data[3]
            // RearLeftWheelSpeed   : 38|15@0+ (0.011343006,0) → ((data[4]&0x7F)<<8)|data[5]
            // RearRightWheelSpeed  : 54|15@0+ (0.011343006,0) → ((data[6]&0x7F)<<8)|data[7]
            // Each is a 15-bit Motorola MSB-first value; top 7 bits in byte N, lower 8 in N+1.
            // Scale: × 0.011343006 km/h. Stationary reads 0x0000 → 0.0 km/h.
            ID_WHEEL_SPEEDS -> if (n >= 8) state.copy(
                wheelSpeedFL = (((data[0].toInt() and 0x7F) shl 8) or ubyte(data, 1)) * 0.011343006,
                wheelSpeedFR = (((data[2].toInt() and 0x7F) shl 8) or ubyte(data, 3)) * 0.011343006,
                wheelSpeedRL = (((data[4].toInt() and 0x7F) shl 8) or ubyte(data, 5)) * 0.011343006,
                wheelSpeedRR = (((data[6].toInt() and 0x7F) shl 8) or ubyte(data, 7)) * 0.011343006,
                lastUpdate   = now
            ) else null

            // ── 0x2C0: AWD rear-unit torque (#226) ───────────────────────────────
            // RS_HS.dbc AWDmsg02: four 12-bit Motorola signals, one per big-endian 16-bit word —
            //   TorqueVectoringRequestedLeftTorq 3|12, ActualLeftTorque 19|12,
            //   RequestedRightTor 35|12, ActualRightTorque 51|12 ("Nm", factor 1)
            // = MSB-first bits 4–15 / 20–31 / 36–47 / 52–63. On the 2026-10-28 drives (4,374 non-zero frames) no bit
            // was ever set outside those fields and requested ≈ actual (r 0.97). Until rc.7 this read bits 0|12 and
            // 12|12, which straddle the requested-left and actual-left words ("right" was always a multiple of 256),
            // plus an undocumented 43|13 "max" spanning both right-hand fields — retired. Which point of the
            // drivetrain the Nm refers to is not documented. RDU temp is NOT in this frame (AWD DID 0x1E8A).
            ID_AWD_TORQUE -> if (n >= 8) {
                var left  = bits(data, 20, 12).toDouble()
                var right = bits(data, 52, 12).toDouble()
                if (left  >= 0xFFE) left  = 0.0
                if (right >= 0xFFE) right = 0.0
                state.copy(
                    awdLeftTorque  = left,
                    awdRightTorque = right,
                    lastUpdate     = now
                )
            } else null

            // ── 0x1B0: Drive mode steady-state ────────────────────────────────
            // Byte 6 upper nibble: 0=Normal, 1=Sport-or-Track, 2=Drift.
            // 0x1B0 alone cannot differentiate Sport from Track.
            // Combine with 0x420 (modeDetail420 = byte6<<8|byte7):
            //   nibble=0                          → NORMAL
            //   nibble=1, no 0x420 yet            → UNKNOWN ("--", #516)
            //   nibble=1, 0x420 byte7 bit0 = 0    → SPORT  (0x11CC confirmed)
            //   nibble=1, 0x420 byte7 bit0 = 1    → TRACK  (0x11CD confirmed)
            //   nibble=2                          → DRIFT  (DBC VAL_ 432 confirmed)
            ID_DRIVE_MODE -> if (n >= 7) {
                val b4 = data[4].toInt() and 0xFF
                val b6 = data[6].toInt() and 0xFF
                val nibble = b6 ushr 4
                val resolvedMode = when {
                    nibble == 0 -> DriveMode.NORMAL
                    // Sport or Track: not told apart until this connection's first 0x420, so the mode is not known
                    // yet — UNKNOWN, never the default or a mode held from an earlier report (#516)
                    nibble == 1 -> if (!has420Arrived) DriveMode.UNKNOWN
                                  else if ((modeDetail420 and 0x01) != 0) DriveMode.TRACK
                                  else DriveMode.SPORT
                    nibble == 2 -> DriveMode.DRIFT
                    else        -> DriveMode.UNKNOWN
                }
                if (b4 != 0) null
                else state.copy(driveMode = resolvedMode, lastUpdate = now)
            } else null

            // ── 0x420: Drive mode detail (~600 ms) ──────────────────────────
            // byte6=0x10 Normal, 0x11 Sport/Track, 0x12 Drift.
            // byte7 bit 0 disambiguates: 0=Sport (0xCC), 1=Track (0xCD).
            // When the value changes, immediately re-resolve VehicleState.driveMode.
            ID_DRIVE_MODE_EXT -> if (n >= 8) {
                // Only the documented byte-6 values (0x10 / 0x11 / 0x12, with the launch-control bit 2 either way) are
                // used (#252): an undocumented one (capture A: 3 of 106 frames) changes nothing — recognized, unchanged
                if ((ubyte(data, 6) and 0x04.inv()) !in 0x10..0x12) return state
                val newDetail = (ubyte(data, 6) shl 8) or ubyte(data, 7)
                modeDetail420 = newDetail
                has420Arrived = true
                val lcActive = (ubyte(data, 6) shr 2) and 1 == 1
                if (state.driveMode == DriveMode.SPORT || state.driveMode == DriveMode.TRACK) {
                    val resolved = if ((newDetail and 0x01) != 0) DriveMode.TRACK
                                   else DriveMode.SPORT
                    state.copy(driveMode = resolved, launchControlActive = lcActive, lastUpdate = now)
                } else state.copy(launchControlActive = lcActive, lastUpdate = now)
            } else null

            // ── 0x1C0: ESC mode ────────────────────────────────────────────────
            ID_ESC_ABS -> if (n >= 2) state.copy(
                escStatus = EscStatus.fromInt(bits(data, 10, 2)), lastUpdate = now
            ) else null

            // ── 0x225: launch control (DigiCluster's MS-CAN signal, named "active") ──
            // byte5 bit3. Never seen on HS on this car (0 of 37 captures); diagnostics only, never on screen (#289)
            ID_LAUNCH_CTRL -> if (n >= 6) state.copy(
                launchControlEngaged = (ubyte(data, 5) shr 3) and 1 == 1,
                lastUpdate = now
            ) else null

            // ── 0x260: Auto Start Stop button ─────────────────────────────────
            // ASS button: byte0 bit0. ESC Off is not decoded (#304).
            ID_BUTTONS_260 -> if (n >= 6) state.copy(
                startStop = state.startStop.copy(buttonPressed = ubyte(data, 0) and 0x01 != 0),
                lastUpdate = now
            ) else null

            // ── 0x2D8: start-stop latch ───────────────────────────────────────
            // byte0 bit7 flips once per start-stop press; set = switched off (#642).
            ID_START_STOP_2D8 -> if (n >= 1) state.copy(
                startStop = state.startStop.copy(latched = ubyte(data, 0) and 0x80 != 0),
                lastUpdate = now
            ) else null

            // ── 0x305: Drive mode button ──────────────────────────────────────
            // byte4 bit2, 1 while held.
            ID_DRIVE_MODE_BTN -> if (n >= 5) state.copy(
                driveModeButtonPressed = ubyte(data, 4) and 0x04 != 0,
                lastUpdate = now
            ) else null

            // ── 0x230: Current gear ────────────────────────────────────────────
            ID_GEAR -> if (n >= 1) state.copy(
                gear = bits(data, 0, 4), lastUpdate = now
            ) else null

            // ── 0x070: Torque at transmission + RS suspension button ──────────
            ID_TORQUE -> if (n >= 6) {
                val torque = (bits(data, 37, 11) - 500).toDouble()
                val suspBtn = if (n >= 8) (ubyte(data, 7) shr 7) and 1 == 1 else state.suspensionButtonPressed
                state.copy(torqueAtTrans = torque, suspensionButtonPressed = suspBtn, lastUpdate = now)
            } else null

            // ── 0x360: Odometer (passive broadcast) ─────────────────────────
            // BCMmsg_x360: bytes [3:5] big-endian, 24-bit unsigned, 1 km/bit.
            // Full odometer — no rollover offset needed.
            ID_ODOMETER -> if (n >= 6) {
                val km24 = ((ubyte(data, 3).toLong() shl 16) or
                            (ubyte(data, 4).toLong() shl 8) or
                             ubyte(data, 5).toLong())
                state.copy(
                    odometerKm = km24,
                    // byte 7 follows the engine (#328, one car's captures): 0x02 off, top bit set running
                    engineState360 = if (n >= 8) ubyte(data, 7) else state.engineState360,
                    lastUpdate = now
                )
            } else null

            // ── 0x138: Clutch pedal position ──────────────────────────────────
            // RS_HS.dbc PCMmsg10 (20 ms broadcast):
            //   ClutchPedalPosition : 17|10@0+ (0.1,0) [0|102.3] "%"
            //   = ((data[2] & 0x03) << 8 | data[3]) × 0.1
            ID_CLUTCH -> if (n >= 4) {
                val raw = ((data[2].toInt() and 0x03) shl 8) or (data[3].toInt() and 0xFF)
                state.copy(clutchPedalPct = (raw * 0.1).coerceIn(0.0, 100.0), lastUpdate = now)
            } else null

            // ── 0x1E0: Wheel rotation counts ────────────────────────────────
            // RS_HS.dbc ABSmsg06 (20 ms broadcast):
            //   4 × 8-bit rolling counters (FL/FR/RL/RR bytes 0-3)
            //   AverageFrontWheelSpeed : 39|16@0+ (0.01,0) km/h = word(data,4) × 0.01
            ID_WHEEL_ROT -> if (n >= 6) state.copy(
                wheelRotFL = ubyte(data, 0),
                wheelRotFR = ubyte(data, 1),
                wheelRotRL = ubyte(data, 2),
                wheelRotRR = ubyte(data, 3),
                avgFrontWheelSpeedKph = word(data, 4) * 0.01,
                lastUpdate = now
            ) else null

            // ── 0x380: Fuel level filtered ────────────────────────────────────
            // RS_HS.dbc PCMmsg30: FuelLevelFiltered : 17|10@0+ (0.4,0) [0|102] "%"
            // Motorola 10-bit: MSB at DBC bit 17 → (data[2]&0x03)<<8 | data[3], × 0.4 %
            // L-2 fix: removed dead `if (pct < 0.0) null` — unreachable after coerceIn(0..100)
            ID_FUEL_LEVEL -> if (n >= 4) {
                val raw = ((data[2].toInt() and 0x03) shl 8) or (data[3].toInt() and 0xFF)
                val pct = (raw * 0.4).coerceIn(0.0, 100.0)  // clamp: DBC range [0|102], cap at 100
                state.copy(fuelLevelPct = pct, lastUpdate = now)
            } else null

            // ── 0x40A: Multiplexed VIN decode ───────────────────────────────
            // Mux B0-B1: C1 00 = VIN[0..5], C1 01 = VIN[6..11], C1 02 = VIN[12..16]
            // 8-byte CAN frame: 2 mux bytes + 6 data bytes per page → 6+6+5 = 17 chars
            ID_VIN_MUX -> if (n >= 7) {
                val mux0 = ubyte(data, 0)
                val mux1 = ubyte(data, 1)
                if (mux0 == 0xC1) {
                    val len = minOf(n - 2, 6)  // up to 6 ASCII chars after mux bytes
                    when (mux1) {
                        0x00 -> vinSegments[0] = String(data, 2, len, Charsets.US_ASCII)
                        0x01 -> vinSegments[1] = String(data, 2, len, Charsets.US_ASCII)
                        0x02 -> vinSegments[2] = String(data, 2, minOf(n - 2, 5), Charsets.US_ASCII)
                    }
                    val s0 = vinSegments[0]
                    val s1 = vinSegments[1]
                    val s2 = vinSegments[2]
                    if (s0 != null && s1 != null && s2 != null) {
                        val vin = (s0 + s1 + s2).take(17)
                        state.copy(vin = vin, lastUpdate = now)
                    } else null
                } else null
            } else null

            else -> null
        }
    }

    // ── Diagnostic helpers ────────────────────────────────────────────────────

    /**
     * Returns a short human-readable summary of the fields decoded from [id] in [state], for DiagnosticLogger's decode trace
     * and frame inventory. [data] is the frame, for raw bytes no field keeps (0x360 byte 0, #328).
     */
    fun describeDecoded(id: Int, state: VehicleState, data: ByteArray = ByteArray(0)): String = when (id) {
        ID_ENGINE_RPM   -> "rpm=${state.rpm.toInt()}, baro=${"%.1f".format(Locale.ROOT, state.barometricPressure)}kPa"
        ID_ENGINE_TEMPS -> "oilTempC=${"%.0f".format(Locale.ROOT, state.oilTempC)}, boost=${"%.0f".format(Locale.ROOT, state.boostKpa - 101.325)}kPa gauge, ptuTempC=${"%.0f".format(Locale.ROOT, state.ptuTempC)}"
        ID_SPEED        -> "speedKph=${"%.2f".format(Locale.ROOT, state.speedKph)}"
        ID_COOLANT      -> "coolantTempC=${"%.1f".format(Locale.ROOT, state.coolantTempC)}, iatTempC=${"%.1f".format(Locale.ROOT, state.intakeTempC)}"
        ID_THROTTLE     -> "throttlePct=${"%.1f".format(Locale.ROOT, state.throttlePct)}"
        ID_PEDALS       -> "accelPct=${"%.1f".format(Locale.ROOT, state.accelPedalPct)}, rev=${state.reverseStatus}"
        ID_LONG_ACCEL   -> "lonG=${"%.4f".format(Locale.ROOT, state.longitudinalG)}g"
        ID_LAT_ACCEL    -> "latG=${"%.4f".format(Locale.ROOT, state.lateralG)}g yaw=${"%.2f".format(Locale.ROOT, state.yawRate)}°/s vertG=${"%.4f".format(Locale.ROOT, state.verticalG)}g"
        ID_STEERING     -> "steer=${"%.1f".format(Locale.ROOT, state.steeringAngle)}°"
        ID_BRAKE_PRESS  -> "brake=${"%.1f".format(Locale.ROOT, state.brakePressure)}"
        ID_GAUGE_ILLUM  -> "illum=${state.gaugeIllumination}, eBrake=${state.eBrake}, ign=${state.ignitionStatus}"
        ID_PCM_AMBIENT  -> "ambient=${"%.2f".format(Locale.ROOT, state.ambientTempC)}°C (PCMmsg17)"
        ID_DRIVE_MODE_EXT -> "driveMode=${state.driveMode.label} lc=${state.launchControlActive} (resolved via 0x420+0x1B0)"
        ID_AMBIENT_TEMP -> "ambientTempC=${"%.2f".format(Locale.ROOT, state.ambientTempC)}"
        ID_SRS_STATUS   -> "srsLamp=${state.lamps.srs}"
        ID_CHARGING_STATUS -> "chargingStatus=0x300 (byte mapping pending)"
        ID_WHEEL_SPEEDS -> "FL=${"%.1f".format(Locale.ROOT, state.wheelSpeedFL)} FR=${"%.1f".format(Locale.ROOT, state.wheelSpeedFR)} RL=${"%.1f".format(Locale.ROOT, state.wheelSpeedRL)} RR=${"%.1f".format(Locale.ROOT, state.wheelSpeedRR)} km/h"
        ID_AWD_TORQUE   -> "L=${"%.0f".format(Locale.ROOT, state.awdLeftTorque)}Nm R=${"%.0f".format(Locale.ROOT, state.awdRightTorque)}Nm"
        ID_DRIVE_MODE   -> "driveMode=${state.driveMode.label} (0x1B0 byte6)"
        ID_ESC_ABS      -> "escStatus=${state.escStatus.diagnostic}"
        ID_GEAR         -> "gear=${state.gearDisplay}"
        ID_TORQUE       -> "torqueNm=${"%.0f".format(Locale.ROOT, state.torqueAtTrans)} suspBtn=${state.suspensionButtonPressed}"
        ID_LAUNCH_CTRL  -> "lc225=${state.launchControlEngaged} (MS-CAN per DigiCluster; diagnostics only)"
        ID_CLUTCH       -> "clutchPct=${"%.1f".format(Locale.ROOT, state.clutchPedalPct)}"
        ID_WHEEL_ROT    -> "rotFL=${state.wheelRotFL} FR=${state.wheelRotFR} RL=${state.wheelRotRL} RR=${state.wheelRotRR} avgFront=${"%.2f".format(Locale.ROOT, state.avgFrontWheelSpeedKph)}kph"
        ID_FUEL_LEVEL   -> "fuelPct=${"%.1f".format(Locale.ROOT, state.fuelLevelPct)} (0x380 Motorola)"
        ID_ODOMETER     -> "odometerKm=${state.odometerKm} byte0=${data.getOrNull(0)?.let { it.toInt() and 0xFF } ?: "?"} engine=${state.engineState360} (0x360 passive)"
        ID_VIN_MUX      -> if (state.vin.isEmpty()) "vin=(assembling)" else "vin=<masked>"   // goes into exports (#260); DIAG reads the value
        ID_BUTTONS_260  -> "assBtn=${state.startStop.buttonPressed}"
        ID_START_STOP_2D8 -> "ssLatch=${state.startStop.latched} (0x2D8 byte0 bit7; set = start-stop off)"
        ID_DRIVE_MODE_BTN -> "modeBtn=${state.driveModeButtonPressed}"
        else            -> "(unknown id 0x%03X)".format(Locale.ROOT, id)
    }

    /**
     * Returns a validation warning string if the decoded value appears physically impossible,
     * or null if everything looks reasonable. Flags are shown in the diagnostic report.
     *
     * M-9: issue keys are normalised (no dynamic values embedded) so LinkedHashSet
     * deduplication works correctly and the set doesn't grow unbounded over a session.
     */
    fun validateDecoded(id: Int, state: VehicleState): String? = when (id) {
        ID_ENGINE_RPM   -> when {
            state.rpm < 0          -> "rpm<0 — formula may extract wrong bytes"
            state.rpm > 9000       -> "rpm>9000 — formula may extract wrong bytes"
            state.barometricPressure < 60 || state.barometricPressure > 115
                                   -> "baro outside 60-115 kPa range"
            else -> null
        }
        ID_ENGINE_TEMPS -> when {
            state.oilTempC > -90 && state.oilTempC < -50 -> "oilTempC<-50 — check byte7 formula (raw-60)"
            state.oilTempC > ExtremeReceipt.OIL_C -> "oilTempC>160 — suspiciously hot"
            state.ptuTempC > 200   -> "ptuTempC>200 — suspiciously hot (byte1 formula raw-50)"
            state.boostKpa > 400.0 -> "boostKpa>400 — >43 PSI, check formula"
            else -> null
        }
        ID_SPEED        -> when {
            state.speedKph < 0     -> "speedKph<0 — formula wrong"
            state.speedKph > ExtremeReceipt.SPEED_KPH -> "speedKph>320 — formula wrong"
            else -> null
        }
        ID_COOLANT      -> when {
            state.coolantTempC < -50  -> "coolantTempC<-50 — check 10-bit formula (raw-60)"
            state.coolantTempC > 135  -> "coolantTempC>135 — critically hot"
            state.intakeTempC < -50   -> "iatTempC<-50 — check 10-bit formula (raw×0.25-127)"
            state.intakeTempC > 80    -> "iatTempC>80 — suspiciously hot"
            else -> null
        }
        ID_LONG_ACCEL   -> when {
            state.longitudinalG < -4 || state.longitudinalG > 4 -> "lonG outside ±4g"
            else -> null
        }
        ID_LAT_ACCEL    -> when {
            state.lateralG < -4 || state.lateralG > 4 -> "latG outside ±4g"
            state.yawRate < -75 || state.yawRate > 75  -> "yawRate outside ±75 °/s"
            state.verticalG < -4 || state.verticalG > 4 -> "vertG outside ±4g"
            else -> null
        }
        ID_STEERING     -> when {
            state.steeringAngle < -1440 || state.steeringAngle > 1440 -> "steer outside ±1440°"
            else -> null
        }
        ID_BRAKE_PRESS  -> when {
            state.brakePressure < 0 || state.brakePressure > 110 -> "brakePct outside 0-110 range"
            else -> null
        }
        ID_AMBIENT_TEMP -> when {
            state.ambientTempC < -50 -> "ambientTempC<-50 — check signed×0.25 formula"
            state.ambientTempC > 60  -> "ambientTempC>60 — suspiciously hot"
            else -> null
        }
        ID_PEDALS       -> when {
            state.accelPedalPct < 0   -> "accelPct<0 — formula wrong"
            state.accelPedalPct > 105 -> "accelPct>105 — formula wrong"
            else -> null
        }
        ID_ODOMETER     -> when {
            state.odometerKm < 0      -> "odometerKm<0 — rollover offset may be wrong"
            state.odometerKm > 500000 -> "odometerKm>500K — unlikely for Focus RS"
            else -> null
        }
        else -> null
    }

    // ── Bit / byte helpers ───────────────────────────────────────────────────

    private fun ubyte(data: ByteArray, offset: Int): Int =
        data[offset].toInt() and 0xFF

    private fun word(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)

    /**
     * MSB-first network bit extraction (bit 0 = MSB of byte 0).
     * RS_HS.dbc Motorola start bit S (LSB numbering) = MSB-first index (S / 8) * 8 + 7 − S % 8 (torque, ESC, AWD torque).
     * NOT correct for signals using standard DBC LSB-first Motorola numbering (yaw, steer,
     * brake, coolant, latG) — those use manual byte extraction with the &-mask/shift pattern.
     */
    private fun bits(data: ByteArray, startBit: Int, length: Int): Int {
        var value = 0
        for (i in 0 until length) {
            val byteIdx = (startBit + i) shr 3
            val bitIdx  = 7 - ((startBit + i) and 7)
            if (byteIdx < data.size && ((data[byteIdx].toInt() shr bitIdx) and 1) == 1)
                value = value or (1 shl (length - 1 - i))
        }
        return value
    }
}
