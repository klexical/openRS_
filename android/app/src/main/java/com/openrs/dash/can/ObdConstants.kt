package com.openrs.dash.can

/**
 * Shared OBD polling constants for all CAN adapter implementations.
 *
 * Contains ISO-TP query frames (SLCAN-formatted), ECU response CAN IDs,
 * polling intervals, and UDS extended-session open frames.
 *
 * All frames target the Ford Focus RS MK3 HS-CAN bus (500 kbps).
 */
object ObdConstants {

    val BACKOFF_MS = listOf(5_000L, 15_000L, 30_000L)

    const val SLCAN_INIT = "C\rS6\rO\r"

    // ── BCM OBD Mode 22 (0x726 → 0x72E) ─────────────────────────────────────
    const val BCM_RESPONSE_ID = 0x72E

    const val BCM_QUERY_SOC        = "t72680322402800000000\r"
    const val BCM_QUERY_BATT_TEMP  = "t72680322402900000000\r"
    const val BCM_QUERY_BATT_CURRENT = "t72680322409000000000\r"  // 0x4090: ((A*256+B)/16)-511.7 amps
    const val BCM_QUERY_CABIN_TEMP = "t72680322DD0400000000\r"
    const val BCM_QUERY_CHARGE_V_DESIRED = "t72680322411D00000000\r"
    const val BCM_QUERY_TPMS_LF   = "t72680322281300000000\r"
    const val BCM_QUERY_TPMS_RF   = "t72680322281400000000\r"
    const val BCM_QUERY_TPMS_LR   = "t72680322281600000000\r"
    const val BCM_QUERY_TPMS_RR   = "t72680322281500000000\r"

    // TPMS "last received sensor" — returns sensor ID + pressure + temp in one
    // multi-frame response (12 bytes). Polled every BCM cycle; each response
    // contains whichever tire the BCM heard from most recently.
    const val BCM_QUERY_TPMS_LAST = "t72680322280B00000000\r"

    val BCM_QUERIES = listOf(
        BCM_QUERY_SOC, BCM_QUERY_BATT_TEMP, BCM_QUERY_BATT_CURRENT, BCM_QUERY_CABIN_TEMP,
        BCM_QUERY_CHARGE_V_DESIRED,
        BCM_QUERY_TPMS_LF, BCM_QUERY_TPMS_RF, BCM_QUERY_TPMS_LR, BCM_QUERY_TPMS_RR,
        BCM_QUERY_TPMS_LAST
    )

    // TPMS sensor ID queries — build the ID→position map that 0x280B reports are matched against.
    // Each returns a 4-byte sensor ID in a single-frame response. All four go out on the first BCM
    // cycle of a connection; a position still unmapped is read again on later cycles, at most
    // TPMS_ID_MAX_SENDS times per connection (#518, TpmsIdReads).
    const val BCM_QUERY_TPMS_ID_LF = "t72680322280F00000000\r"
    const val BCM_QUERY_TPMS_ID_RF = "t72680322281000000000\r"
    const val BCM_QUERY_TPMS_ID_RR = "t72680322281100000000\r"
    const val BCM_QUERY_TPMS_ID_LR = "t72680322281200000000\r"
    val BCM_TPMS_ID_QUERIES = listOf(
        BCM_QUERY_TPMS_ID_LF, BCM_QUERY_TPMS_ID_RF,
        BCM_QUERY_TPMS_ID_RR, BCM_QUERY_TPMS_ID_LR
    )
    /**
     * Sensor-ID reads per position per connection, the first cycle's included (#518): about 5½ minutes of BCM cycles,
     * at most 4 × this many read-only single frames to 0x726 per connection. A chosen bound, not a measured one.
     */
    const val TPMS_ID_MAX_SENDS = 10

    // ISO-TP Flow Control frame sent to BCM (0x726) after receiving a First Frame
    const val BCM_FLOW_CONTROL = "t72683000000000000000\r"

    const val BCM_QUERY_ODOMETER   = "t72680322DD0100000000\r"
    const val BCM_POLL_INTERVAL_MS = 30_000L
    const val BCM_QUERY_GAP_MS     =    300L
    const val BCM_INITIAL_DELAY_MS =  5_000L

    // ── AWD module OBD Mode 22 (0x703 → 0x70B) ──────────────────────────────
    const val AWD_RESPONSE_ID      = 0x70B
    const val AWD_QUERY_RDU_TEMP       = "t703803221E8A00000000\r"
    const val AWD_QUERY_CLUTCH_TEMP_L  = "t703803221E8B00000000\r"  // candidate: left clutch temp
    const val AWD_QUERY_CLUTCH_TEMP_R  = "t703803221E8C00000000\r"  // candidate: right clutch temp
    const val AWD_QUERY_REQ_TORQUE_L   = "t703803221E9000000000\r"  // candidate: left requested torque
    const val AWD_QUERY_REQ_TORQUE_R   = "t703803221E9100000000\r"  // candidate: right requested torque
    const val AWD_QUERY_DMD_PRESSURE   = "t703803221E9200000000\r"  // candidate: demanded pressure
    const val AWD_QUERY_PUMP_CURRENT   = "t703803221E9300000000\r"  // candidate: pump motor current
    const val AWD_QUERY_TRANS_OIL_TEMP = "t703803221E8000000000\r"  // candidate: sump oil temp
    // Per-clutch hydraulic actuator telemetry (focusrs.org RDU tuning thread)
    const val AWD_QUERY_CLUTCH_CUR_L   = "t703803221E9E00000000\r"  // 0x1E9E: ((sgn(A)*256)+B)/128 amps
    const val AWD_QUERY_CLUTCH_CUR_R   = "t703803221E9F00000000\r"  // 0x1E9F: ((sgn(A)*256)+B)/128 amps
    const val AWD_QUERY_CLUTCH_PRESS_L = "t703803221ED100000000\r"  // 0x1ED1: ((sgn(A)*256)+B)*2 mBar
    const val AWD_QUERY_CLUTCH_PRESS_R = "t703803221ED200000000\r"  // 0x1ED2: ((sgn(A)*256)+B)*2 mBar
    val AWD_QUERIES = listOf(
        AWD_QUERY_RDU_TEMP,
        AWD_QUERY_CLUTCH_TEMP_L, AWD_QUERY_CLUTCH_TEMP_R,
        AWD_QUERY_REQ_TORQUE_L, AWD_QUERY_REQ_TORQUE_R,
        AWD_QUERY_DMD_PRESSURE, AWD_QUERY_PUMP_CURRENT,
        AWD_QUERY_TRANS_OIL_TEMP,
        AWD_QUERY_CLUTCH_CUR_L, AWD_QUERY_CLUTCH_CUR_R,
        AWD_QUERY_CLUTCH_PRESS_L, AWD_QUERY_CLUTCH_PRESS_R
    )

    // ── PCM OBD Mode 22 (0x7E0 → 0x7E8) ─────────────────────────────────────
    const val PCM_RESPONSE_ID = 0x7E8

    const val PCM_QUERY_ETC_ACTUAL   = "t7E080322093C00000000\r"
    const val PCM_QUERY_ETC_DESIRED  = "t7E080322091A00000000\r"
    const val PCM_QUERY_WGDC         = "t7E080322046200000000\r"
    const val PCM_QUERY_KR_CYL1      = "t7E08032203EC00000000\r"
    const val PCM_QUERY_KR_CYL2      = "t7E08032203ED00000000\r"
    const val PCM_QUERY_KR_CYL3      = "t7E08032203EE00000000\r"
    const val PCM_QUERY_KR_CYL4      = "t7E08032203EF00000000\r"
    const val PCM_QUERY_OAR          = "t7E08032203E800000000\r"
    const val PCM_QUERY_CHARGE_AIR   = "t7E080322046100000000\r"
    const val PCM_QUERY_CAT_TEMP     = "t7E080322F43C00000000\r"
    const val PCM_QUERY_AFR_ACTUAL   = "t7E080322F43400000000\r"
    const val PCM_QUERY_AFR_DESIRED  = "t7E080322F44400000000\r"
    const val PCM_QUERY_TIP_ACTUAL   = "t7E080322033E00000000\r"
    const val PCM_QUERY_TIP_DESIRED  = "t7E080322046600000000\r"
    /** Standard MAP (OBD PID 0x0B via 22F4xx): 1 byte, kPa absolute, saturates at 255 (#271 — TIP 0x033E scale check). */
    const val PCM_QUERY_MAP          = "t7E080322F40B00000000\r"
    const val PCM_QUERY_VCT_INTAKE   = "t7E080322031800000000\r"
    const val PCM_QUERY_VCT_EXHAUST  = "t7E080322031900000000\r"
    const val PCM_QUERY_OIL_LIFE     = "t7E080322054B00000000\r"
    const val PCM_QUERY_HP_FUEL_RAIL = "t7E080322F42300000000\r"  // PID 0x23 DI gauge rail (was F422, #198)
    const val PCM_QUERY_LP_FUEL      = "t7E080322054800000000\r"  // 0x0548 low-side fuel pressure, raw×0.5 kPa
    const val PCM_QUERY_FUEL_LEVEL   = "t7E080322F42F00000000\r"
    const val PCM_QUERY_BATTERY      = "t7E080322030400000000\r"
    const val PCM_QUERY_SPARK_ADV   = "t7E080322116B00000000\r"
    // Restored Mode 01 equivalents via 22F4xx (lost with ObdPids.kt in a7b01d0 — #198)
    const val PCM_QUERY_LOAD         = "t7E080322F40400000000\r"  // 0xF404: A*100/255 (%)
    const val PCM_QUERY_TIMING       = "t7E080322F40E00000000\r"  // 0xF40E: A/2 - 64 (deg)
    const val PCM_QUERY_O2_VOLT      = "t7E080322F41500000000\r"  // 0xF415: A/200 (V)
    // Fuel trims via Ford fast-path 22F4xx (maps to OBD Mode 01 PIDs at Mode 22 rates)
    const val PCM_QUERY_STFT         = "t7E080322F40600000000\r"  // 0xF406: A*100/128 - 100 (%)
    const val PCM_QUERY_LTFT         = "t7E080322F40700000000\r"  // 0xF407: A*100/128 - 100 (%)
    /** rc.5 — boost-sweep + knock DIDs, polled every cycle while the engine runs (~0.8 Hz). */
    val PCM_FAST_QUERIES = listOf(
        PCM_QUERY_TIP_ACTUAL, PCM_QUERY_TIP_DESIRED,
        PCM_QUERY_WGDC,
        PCM_QUERY_KR_CYL1, PCM_QUERY_KR_CYL2, PCM_QUERY_KR_CYL3, PCM_QUERY_KR_CYL4
    )
    /** Everything else — one per fast cycle while running, full sweep + idle when off. */
    val PCM_SLOW_QUERIES = listOf(
        PCM_QUERY_ETC_ACTUAL, PCM_QUERY_ETC_DESIRED,
        PCM_QUERY_OAR,
        PCM_QUERY_CHARGE_AIR, PCM_QUERY_CAT_TEMP,
        PCM_QUERY_AFR_ACTUAL, PCM_QUERY_AFR_DESIRED,
        PCM_QUERY_VCT_INTAKE, PCM_QUERY_VCT_EXHAUST,
        PCM_QUERY_OIL_LIFE, PCM_QUERY_HP_FUEL_RAIL, PCM_QUERY_FUEL_LEVEL,
        PCM_QUERY_BATTERY, PCM_QUERY_SPARK_ADV,
        PCM_QUERY_STFT, PCM_QUERY_LTFT,
        PCM_QUERY_LOAD, PCM_QUERY_TIMING, PCM_QUERY_O2_VOLT, PCM_QUERY_LP_FUEL
    )
    /** Every PCM DID the app may poll: both groups, plus MAP 0xF40B, which is polled only while a drive records (#271). */
    val PCM_QUERIES = PCM_FAST_QUERIES + PCM_SLOW_QUERIES + PCM_QUERY_MAP

    /**
     * The fast group for this batch (#271, owner's final decision F1 "Only while recording"): while a drive is recording (not
     * paused), MAP 0xF40B joins it, so a wide-open-throttle drive gives a TIP / MAP pair every cycle — at the cost of one more
     * 150 ms slot (1.5 s instead of 1.35 s per cycle). Otherwise MAP isn't polled at all. MAP goes directly after the
     * cycle's first TIP actual, so that pair is one request apart (it was the last fast DID, ≥ 7 slots after TIP); the poller
     * re-checks the recording state just before the MAP request (SlcanConnection). TIP's second request of the cycle
     * (#736, 5 slots later) has no MAP beside it: a recorded point taken after it holds a TIP up to 0.75 s newer than its
     * MAP, so a TIP / MAP comparison uses steady readings, not a single point in a transient.
     */
    fun pcmFastQueries(mapPoll: Boolean): List<String> =
        if (mapPoll) listOf(PCM_QUERY_TIP_ACTUAL, PCM_QUERY_MAP) + (PCM_FAST_QUERIES - PCM_QUERY_TIP_ACTUAL)
        else PCM_FAST_QUERIES
    const val PCM_POLL_INTERVAL_MS  = 30_000L   // engine-off idle between full sweeps
    const val PCM_QUERY_GAP_MS      =    200L   // engine-off gap
    const val PCM_FAST_GAP_MS       =    150L   // engine-running gap
    /**
     * The PCM poller's latest first batch on a new connection: with the engine off it waits this long, as before #358 (the
     * value has no recorded reason; it staggered the pollers' start). With the engine running it starts at
     * [PCM_RUNNING_START_MS] — see [PcmPollSchedule.awaitFirstBatch].
     */
    const val PCM_INITIAL_DELAY_MS  = 20_000L
    /**
     * Engine running at connect (#358): the fast group's first batch no sooner than this, and only once the firmware probe
     * has settled (see [PcmPollSchedule.awaitFirstBatch]). A chosen value: the end of the first probe window
     * (`SlcanConnection.PROBE_TIMES_MS`).
     */
    const val PCM_RUNNING_START_MS  =  3_000L
    /** Fast group only runs above this RPM (engine running). */
    const val FAST_POLL_MIN_RPM     =    400.0
    /** Worst-case refresh period for a slow PCM DID (engine-off sweep + idle). Use for staleness. */
    const val PCM_SLOW_REFRESH_MS   = 40_000L

    // ── IPC module (candidate 0x720 → 0x728, DIDs TBD) ───────────────────────
    // Address unconfirmed — common Ford IPC addresses: 0x720, 0x760.
    // Use the DID prober to discover the correct address and valid DIDs.
    const val IPC_REQUEST_ID  = 0x720
    const val IPC_RESPONSE_ID = 0x728

    // ── HVAC module (candidate 0x733 → 0x73B, DIDs TBD) ──────────────────────
    // Address unconfirmed — common Ford HVAC addresses: 0x733, 0x764.
    // Use the DID prober to discover the correct address and valid DIDs.
    const val HVAC_REQUEST_ID  = 0x733
    const val HVAC_RESPONSE_ID = 0x73B

    // ── Extended diagnostic session (UDS 10 03 + Mode 22) ────────────────────
    const val PSCM_RESPONSE_ID   = 0x738
    const val FENG_RESPONSE_ID   = 0x72F
    const val RSPROT_RESPONSE_ID = 0x739

    const val EXT_SESSION_BCM    = "t72680210030000000000\r"
    const val EXT_SESSION_AWD    = "t70380210030000000000\r"
    const val EXT_SESSION_PSCM   = "t73080210030000000000\r"
    const val EXT_SESSION_FENG   = "t72780210030000000000\r"
    const val EXT_SESSION_RSPROT = "t73180210030000000000\r"

    const val AWD_QUERY_RDU_STATUS = "t70380322ee0b00000000\r"
    const val PSCM_QUERY_PDC       = "t73080322fd0700000000\r"
    const val FENG_QUERY_STATUS    = "t72780322ee0300000000\r"

    val RSPROT_PROBE_QUERIES = listOf(
        "t73180322de0000000000\r",
        "t73180322de0100000000\r",
        "t73180322de0200000000\r",
        "t73180322ee0100000000\r",
        "t73180322fd0100000000\r"
    )
    const val EXT_POLL_INTERVAL_MS = 60_000L
    const val EXT_INITIAL_DELAY_MS = 15_000L
    const val EXT_SESSION_GAP_MS   =    150L
    const val EXT_QUERY_GAP_MS     =    300L

    val OBD_RESPONSE_IDS = setOf(
        BCM_RESPONSE_ID, AWD_RESPONSE_ID, PCM_RESPONSE_ID,
        PSCM_RESPONSE_ID, FENG_RESPONSE_ID, RSPROT_RESPONSE_ID,
        HVAC_RESPONSE_ID, IPC_RESPONSE_ID
    )

    /** Build a Mode 22 SLCAN query frame for any ECU request ID + DID. */
    fun buildSlcanQuery(requestId: Int, did: Int): String =
        "t%03X80322%04X00000000\r".format(requestId, did)

    /**
     * Extract the DID from an SLCAN Mode 22 query string.
     * e.g. "t7E08032203ED00000000\r" → 0x03ED
     */
    fun extractDid(query: String): Int? {
        if (query.length < 13) return null
        return query.substring(9, 13).toIntOrNull(16)
    }
}
