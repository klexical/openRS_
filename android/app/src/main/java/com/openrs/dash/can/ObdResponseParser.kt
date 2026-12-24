package com.openrs.dash.can

import android.util.Log
import com.openrs.dash.data.ChargeTarget
import com.openrs.dash.data.VehicleState

/**
 * Stateless OBD-II Mode 22 response parsers shared by all adapter implementations.
 *
 * Each function decodes an ISO-TP single-frame response from a specific ECU
 * and calls [onObdUpdate] with the relevant field updated in [currentState].
 *
 * Response frame layout (standard Ford +8 offset):
 *   data[0] = PCI (SF: high nibble 0x0, low nibble = payload length)
 *   data[1] = 0x62 (positive response to Mode 0x22)
 *   data[2] = DID high byte
 *   data[3] = DID low byte
 *   data[4..] = B4, B5, B6… (data bytes)
 */
object ObdResponseParser {

    private const val TAG = "OBD"

    private fun logMalformed(module: String, reason: String) {
        com.openrs.dash.diagnostics.DiagnosticLogger.countRefusedReply()            // counted for the export (#253)
        Log.w(TAG, "$module: $reason")     // never the bytes: logcat ships in release (#263)
    }

    /** Too short to decode: a refused reply only if it is one, not an NRC, a flow control or a consecutive frame (#253). */
    private fun logShort(module: String, data: ByteArray) {
        if (data.size >= 2 && (data[1].toInt() and 0xFF) == 0x62) logMalformed(module, "too short (${data.size} < 5)")
    }

    /**
     * Data bytes a single-frame positive reply carries per its own PCI (#251): `0N 62 DH DL d1 … d(N−3)` → N − 3. Null when
     * the PCI isn't a single frame, claims no data byte, or claims more bytes than the frame holds (a truncated line) —
     * bytes past the PCI length are padding and never read as data.
     */
    internal fun singleFrameDataBytes(data: ByteArray): Int? {
        val pci = data[0].toInt() and 0xFF
        if (pci shr 4 != 0) return null
        val n = pci and 0x0F
        if (n < 4 || n > data.size - 1) return null
        return n - 3
    }

    /** The stoichiometric ratio both AFR readings are scaled on (0xF434 measured, 0xF444 commanded). */
    const val STOICH_AFR = 14.7

    /** The pressure plausibility check for both types of TPMS report (5 to 70 psi). */
    internal fun plausibleTyrePsi(psi: Double): Boolean = psi in 5.0..70.0

    /** A decoder read a data byte its reply doesn't carry — nothing is updated (no value, no freshness stamp). */
    private class ShortReply : RuntimeException("reply shorter than its value", null, false, false)

    fun parseBcmResponse(
        data: ByteArray,
        currentState: VehicleState,
        onObdUpdate: (VehicleState) -> Unit
    ) = parseBcmResponseAt(data, currentState, System.currentTimeMillis(), onObdUpdate)

    internal fun parseBcmResponseAt(
        data: ByteArray, currentState: VehicleState, nowMs: Long, onObdUpdate: (VehicleState) -> Unit,
    ) {
        if (data.size < 5) { logShort("BCM", data); return }
        if ((data[1].toInt() and 0xFF) != 0x62) return
        val avail = singleFrameDataBytes(data) ?: run { logMalformed("BCM", "PCI and frame length disagree"); return }
        val did = ((data[2].toInt() and 0xFF) shl 8) or (data[3].toInt() and 0xFF)
        val b4  = data[4].toInt() and 0xFF
        when (did) {
            0xDD01 -> {
                if (avail < 3) return
                val km = ((b4 shl 16) or
                         ((data[5].toInt() and 0xFF) shl 8) or
                          (data[6].toInt() and 0xFF)).toLong()
                onObdUpdate(currentState.copy(odometerKm = km).markFresh("odometerKm", now = nowMs))
            }
            0x4028 -> onObdUpdate(currentState.copy(batterySoc = b4.toDouble()).markFresh("batterySoc", now = nowMs))
            0x4029 -> onObdUpdate(currentState.copy(batteryTempC = (b4 - 40).toDouble()).markFresh("batteryTempC", now = nowMs))
            // Cabin temp: A − 40 °C. Evidence: documentation, not yet checked on the car (#830)
            0xDD04 -> onObdUpdate(currentState.copy(cabinTempC = (b4 - 40).toDouble()).markFresh("cabinTempC", now = nowMs))
            0x411D -> onObdUpdate(currentState.copy(batteryChargingVoltageDesired = b4 * 0.1).markFresh("batteryChargingVoltageDesired", now = nowMs))
            // Battery current: ((A*256+B)/16) − 512 amps; signed (+ charging, − discharging). Evidence: documentation, not yet
            // checked on the car (#830)
            0x4090 -> {
                if (avail < 2) return
                val b5 = data[5].toInt() and 0xFF
                onObdUpdate(currentState.copy(
                    batteryCurrentA = ((b4 * 256 + b5) / 16.0) - 512.0
                ).markFresh("batteryCurrentA", now = nowMs))
            }
            // Only the four wheel DIDs set pressure and its receipt time. The 0x280B raw word can
            // disagree at the same scale (#525). See android/docs/pid-reference.md for the /20 psi scale.
            0x2813, 0x2814, 0x2816, 0x2815 -> {
                if (avail != 2) {
                    logMalformed("BCM", "unexpected wheel pressure length ($avail)")
                    return
                }
                val b5 = data[5].toInt() and 0xFF
                val psi = (b4 * 256 + b5) / 20.0
                if (!plausibleTyrePsi(psi)) return
                onObdUpdate(when (did) {
                    0x2813 -> currentState.copy(tirePressLF = psi, tpmsLastUpdate = nowMs).markFresh("tirePressLF", "tpmsLastUpdate", now = nowMs)
                    0x2814 -> currentState.copy(tirePressRF = psi, tpmsLastUpdate = nowMs).markFresh("tirePressRF", "tpmsLastUpdate", now = nowMs)
                    0x2816 -> currentState.copy(tirePressLR = psi, tpmsLastUpdate = nowMs).markFresh("tirePressLR", "tpmsLastUpdate", now = nowMs)
                    else   -> currentState.copy(tirePressRR = psi, tpmsLastUpdate = nowMs).markFresh("tirePressRR", "tpmsLastUpdate", now = nowMs)
                })
            }
            // TPMS sensor IDs — 4-byte ID per tire position; re-read while a position is unmapped (#518, TpmsIdReads)
            0x280F, 0x2810, 0x2811, 0x2812 -> {
                if (avail != 4) return
                val sensorId = ((b4.toLong() shl 24) or
                    ((data[5].toInt() and 0xFF).toLong() shl 16) or
                    ((data[6].toInt() and 0xFF).toLong() shl 8) or
                    (data[7].toInt() and 0xFF).toLong())
                onObdUpdate(when (did) {
                    0x280F -> currentState.copy(tpmsSensorIdLF = sensorId).markFresh("tpmsSensorIdLF", now = nowMs)
                    0x2810 -> currentState.copy(tpmsSensorIdRF = sensorId).markFresh("tpmsSensorIdRF", now = nowMs)
                    0x2811 -> currentState.copy(tpmsSensorIdRR = sensorId).markFresh("tpmsSensorIdRR", now = nowMs)
                    else   -> currentState.copy(tpmsSensorIdLR = sensorId).markFresh("tpmsSensorIdLR", now = nowMs)
                })
            }
        }
    }

    /**
     * Parse a reassembled multi-frame BCM response (ISO-TP payload without PCI byte).
     *
     * Used for DID 0x280B "last received TPMS sensor" which returns 12 bytes:
     *   {0x62} {DID hi} {DID lo} {ID0..ID3} {press_hi} {press_lo} {temp} {status} {checksum}
     *
     * The 4-byte sensor ID is matched against the stored per-tire IDs from
     * 0x280F-0x2812 to determine which tire position the data belongs to.
     * The pressure word still qualifies the report and remains in masked diagnostic captures.
     * Only the matched temperature is published. A sensor report cannot refresh pressure (#525).
     * Temperature formula: raw - 40  °C
     *
     * Keep the status filter from #119. A passing status does not date the radio sample.
     * The RS captures declare 12 bytes. TPM_L_SR_CS names a checksum with no verified algorithm.
     * See the TPMS section of android/docs/pid-reference.md.
     */
    fun parseBcmReassembled(
        payload: ByteArray,
        currentState: VehicleState,
        onObdUpdate: (VehicleState) -> Unit
    ) = parseBcmReassembledAt(payload, currentState, System.currentTimeMillis(), onObdUpdate)

    internal fun parseBcmReassembledAt(
        payload: ByteArray, currentState: VehicleState, nowMs: Long, onObdUpdate: (VehicleState) -> Unit,
    ) {
        if (payload.size < 4) return
        if ((payload[0].toInt() and 0xFF) != 0x62) return
        val did = ((payload[1].toInt() and 0xFF) shl 8) or (payload[2].toInt() and 0xFF)
        when (did) {
            0x280B -> {
                if (payload.size != 12) {
                    logMalformed("BCM-MF", "unexpected 0x280B length (${payload.size})")
                    return
                }
                val status = payload[10].toInt() and 0xFF
                if (status < 6) {
                    Log.d(TAG, "0x280B status=$status below cutoff, discarding")
                    return
                }
                val sensorId = ((payload[3].toInt() and 0xFF).toLong() shl 24) or
                    ((payload[4].toInt() and 0xFF).toLong() shl 16) or
                    ((payload[5].toInt() and 0xFF).toLong() shl 8) or
                    (payload[6].toInt() and 0xFF).toLong()
                val pressA = payload[7].toInt() and 0xFF
                val pressB = payload[8].toInt() and 0xFF
                val psi = (pressA * 256 + pressB) / 20.0
                if (!plausibleTyrePsi(psi)) return        // the single-frame pressures' bounds (#721)
                val tempRaw = payload[9].toInt() and 0xFF
                if (tempRaw == 0) return   // sensor initializing — no valid temp yet (#130)
                val tempC = (tempRaw - 40).toDouble()
                if (tempC > 120) return

                val s = currentState
                if (!s.hasUniqueTpmsSensor(sensorId)) {
                    // Never print the ID, even in a rejected reply (#518).
                    Log.d(TAG, "0x280B report without a unique wheel, dropped")
                    return
                }
                val updated = when (sensorId) {
                    s.tpmsSensorIdLF -> s.copy(tireTempLF = tempC).markFresh("tireTempLF", now = nowMs)
                    s.tpmsSensorIdRF -> s.copy(tireTempRF = tempC).markFresh("tireTempRF", now = nowMs)
                    s.tpmsSensorIdRR -> s.copy(tireTempRR = tempC).markFresh("tireTempRR", now = nowMs)
                    s.tpmsSensorIdLR -> s.copy(tireTempLR = tempC).markFresh("tireTempLR", now = nowMs)
                    else -> return
                }
                onObdUpdate(updated)
            }
        }
    }

    /**
     * AWD module (CAN ID 0x70B).
     * 0x1E8A → RDU oil temp (B4 − 40 °C)
     * 0xEE0B → RDU on/off (extended session)
     */
    fun parseAwdResponse(
        data: ByteArray,
        currentState: VehicleState,
        onObdUpdate: (VehicleState) -> Unit
    ) = parseAwdResponseAt(data, currentState, System.currentTimeMillis(), onObdUpdate)

    internal fun parseAwdResponseAt(
        data: ByteArray, currentState: VehicleState, nowMs: Long, onObdUpdate: (VehicleState) -> Unit,
    ) {
        if (data.size < 5) { logShort("AWD", data); return }
        if ((data[1].toInt() and 0xFF) != 0x62) return
        val avail = singleFrameDataBytes(data) ?: run { logMalformed("AWD", "PCI and frame length disagree"); return }
        val did = ((data[2].toInt() and 0xFF) shl 8) or (data[3].toInt() and 0xFF)
        val b4  = data[4].toInt() and 0xFF
        val b4s = data[4].toInt()
        val b5OrNull = if (avail >= 2) data[5].toInt() and 0xFF else null
        val b5 by lazy(LazyThreadSafetyMode.NONE) { b5OrNull ?: throw ShortReply() }
        try {
            when (did) {
                0x1E8A -> onObdUpdate(currentState.copy(rduTempC = (b4 - 40).toDouble()).markFresh("rduTempC", now = nowMs))
                0x1E8B -> onObdUpdate(currentState.copy(awdClutchTempL = (b4 - 40).toDouble()).markFresh("awdClutchTempL", now = nowMs))
                0x1E8C -> onObdUpdate(currentState.copy(awdClutchTempR = (b4 - 40).toDouble()).markFresh("awdClutchTempR", now = nowMs))
                0x1E90 -> onObdUpdate(currentState.copy(awdReqTorqueL = ((b4 shl 8) or b5).toDouble()).markFresh("awdReqTorqueL", now = nowMs))
                0x1E91 -> onObdUpdate(currentState.copy(awdReqTorqueR = ((b4 shl 8) or b5).toDouble()).markFresh("awdReqTorqueR", now = nowMs))
                0x1E92 -> onObdUpdate(currentState.copy(awdDmdPressure = ((b4 shl 8) or b5).toDouble()).markFresh("awdDmdPressure", now = nowMs))
                0x1E93 -> onObdUpdate(currentState.copy(awdPumpCurrent = b4 * 0.1).markFresh("awdPumpCurrent", now = nowMs))
                0x1E80 -> onObdUpdate(currentState.copy(transOilTempC = (b4 - 40).toDouble()).markFresh("transOilTempC", now = nowMs))
                // Per-clutch hydraulic actuator currents/pressures (focusrs.org RDU thread)
                0x1E9E -> onObdUpdate(currentState.copy(
                    awdClutchCurL = ((b4s.toByte().toInt() shl 8) or b5) / 128.0
                ).markFresh("awdClutchCurL", now = nowMs))
                0x1E9F -> onObdUpdate(currentState.copy(
                    awdClutchCurR = ((b4s.toByte().toInt() shl 8) or b5) / 128.0
                ).markFresh("awdClutchCurR", now = nowMs))
                0x1ED1 -> onObdUpdate(currentState.copy(
                    awdClutchPressureL = (((b4s.toByte().toInt() shl 8) or b5) * 2).toDouble()
                ).markFresh("awdClutchPressureL", now = nowMs))
                0x1ED2 -> onObdUpdate(currentState.copy(
                    awdClutchPressureR = (((b4s.toByte().toInt() shl 8) or b5) * 2).toDouble()
                ).markFresh("awdClutchPressureR", now = nowMs))
                0xEE0B -> onObdUpdate(currentState.copy(rduEnabled = b4 == 0x01).markFresh("rduEnabled", now = nowMs))
                else -> {
                    val decoded = PidRegistry.decode(ObdConstants.AWD_RESPONSE_ID, did, b4, b5OrNull)
                    if (decoded != null) {
                        val (field, value) = decoded
                        onObdUpdate(currentState.putGeneric(field, value, now = nowMs))
                    }
                }
            }
        } catch (_: ShortReply) {
            logMalformed("AWD", "DID 0x%04X: $avail data byte(s), its value needs more".format(did))
        }
    }

    /**
     * PCM (CAN ID 0x7E8).
     * Sources: research/exportedPIDs.txt, Ford DID.csv
     */
    fun parsePcmResponse(
        data: ByteArray,
        currentState: VehicleState,
        onObdUpdate: (VehicleState) -> Unit
    ) = parsePcmResponseAt(data, currentState, System.currentTimeMillis(), onObdUpdate = onObdUpdate)

    internal fun parsePcmResponseAt(
        data: ByteArray, currentState: VehicleState, nowMs: Long,
        runningAtReceipt: Boolean? = null, onObdUpdate: (VehicleState) -> Unit,
    ) {
        if (data.size < 5) { logShort("PCM", data); return }
        if ((data[1].toInt() and 0xFF) != 0x62) return
        val avail = singleFrameDataBytes(data) ?: run { logMalformed("PCM", "PCI and frame length disagree"); return }
        val did = ((data[2].toInt() and 0xFF) shl 8) or (data[3].toInt() and 0xFF)
        // #270: IAT2 and the separate legacy cooler reply have different widths.
        if ((did == 0x03CA && avail != 1) || (did == 0x0461 && avail != 2)) {
            logMalformed("PCM", "DID 0x%04X: unexpected air temperature width ($avail)".format(did))
            return
        }
        // The Focus RS PCM returns one MAP byte and two TIP bytes. Padding is outside the PCI.
        if ((did == 0xF40B && avail != 1) || ((did == 0x033E || did == 0x0466) && avail != 2)) {
            logMalformed("PCM", "DID 0x%04X: unexpected pressure width ($avail)".format(did))
            return
        }
        val b4  = data[4].toInt() and 0xFF
        val b4s = data[4].toInt()
        val b5OrNull = if (avail >= 2) data[5].toInt() and 0xFF else null
        val b5 by lazy(LazyThreadSafetyMode.NONE) { b5OrNull ?: throw ShortReply() }
        try {
            when (did) {
                // ETC_ACT / ETC_DSD (#206). Both are unsigned two-byte angles in degrees, 0–100.
                0x093C, 0x091A -> {
                    if (avail != 2 || ((b4 shl 8) or b5) > 100 * 512) {
                        logMalformed("PCM", "DID 0x%04X: invalid throttle angle width or range".format(did))
                        return
                    }
                    val degrees = ((b4 shl 8) or b5) / 512.0
                    onObdUpdate(if (did == 0x093C)
                        currentState.copy(etcAngleActual = degrees).markFresh("etcAngleActual", now = nowMs)
                    else currentState.copy(etcAngleDesired = degrees).markFresh("etcAngleDesired", now = nowMs))
                }
                // #528, telemetry-register.md. Full unsigned command, 0x8000 = 100%. Never use padding.
                0x0462 -> {
                    if (avail != 2) {
                        logMalformed("PCM", "DID 0x0462: expected two duty bytes ($avail)")
                        return
                    }
                    val command = (b4 shl 8) or b5
                    if (command > 0x8000) {
                        logMalformed("PCM", "DID 0x0462: duty above 100%")
                        return
                    }
                    onObdUpdate(currentState.copy(
                        wgdcDesired = command * 100.0 / 32768.0
                    ).markFresh("wgdcDesired", now = nowMs))
                }
                0x03EC -> onObdUpdate(currentState.copy(
                    ignCorrCyl1 = ((b4s.toByte().toInt() shl 8) or b5) / -512.0
                ).markFresh("ignCorrCyl1", now = nowMs))
                0x03ED -> onObdUpdate(currentState.copy(
                    ignCorrCyl2 = ((b4s.toByte().toInt() shl 8) or b5) / -512.0
                ).markFresh("ignCorrCyl2", now = nowMs))
                0x03EE -> onObdUpdate(currentState.copy(
                    ignCorrCyl3 = ((b4s.toByte().toInt() shl 8) or b5) / -512.0
                ).markFresh("ignCorrCyl3", now = nowMs))
                // Not identified (#222): kept raw, never decoded as knock retard (Pcm03EfUnidentifiedTest)
                0x03EF -> onObdUpdate(currentState.copy(
                    pcm03EfRaw = ((b4 shl 8) or b5).toDouble()
                ).markFresh("pcm03EfRaw", now = nowMs))
                0x03E8 -> onObdUpdate(currentState.copy(
                    octaneAdjustRatio = ((b4s.toByte().toInt() shl 8) or b5) / 16384.0
                ).markFresh("octaneAdjustRatio", now = nowMs))
                // #270: IAT2. A−40 matches the warm recording. Sensor location under load is unverified.
                0x03CA -> onObdUpdate(currentState.copy(
                    manifoldChargeTempC = b4 - 40.0
                ).markFresh("manifoldChargeTempC", now = nowMs))
                // Charge air temp: signed /64 °C. Raw 0x0000 = no data — two RS PCMs answered 0x0000 for a whole
                // warming drive (ambient 3.5 °C, Discussion #182 + 2026-10-22 log); leave −99 rather than show 0.0 °C.
                0x0461 -> if (b4 != 0 || b5 != 0) onObdUpdate(currentState.copy(
                    chargeAirTempC = ((b4s.toByte().toInt() shl 8) or b5) / 64.0
                ).markFresh("chargeAirTempC", now = nowMs))
                0xF43C -> onObdUpdate(currentState.copy(
                    catalyticTempC = ((b4 shl 8) or b5) / 10.0 - 40.0
                ).markFresh("catalyticTempC", now = nowMs))
                0xF434 -> {
                    val afr = ((b4 shl 8) or b5) * 0.0004486      // λ = raw / 32768, × STOICH_AFR
                    onObdUpdate(currentState.copy(afrActual = afr, lambdaActual = afr / STOICH_AFR, afrSensor1 = afr)
                        .markFresh("afrActual", "lambdaActual", "afrSensor1", now = nowMs))
                }
                // Commanded equivalence ratio (Mode 01 PID 0x44): 2 bytes, λ = raw / 32768
                // The commanded AFR is that λ on the stoichiometric ratio the measured AFR (0xF434) uses, from both
                // bytes (#721): the high byte alone moved in steps of 0.11 and read 14.64 at λ 1 beside a measured 14.70
                0xF444 -> (((b4 shl 8) or b5) / 32768.0).let { lambda ->
                    onObdUpdate(currentState.copy(afrDesired = lambda * STOICH_AFR, commandedAfr = lambda)
                        .markFresh("afrDesired", "commandedAfr", now = nowMs))
                }
                // Calculated load (PID 0x04): A × 100/255 %
                0xF404 -> onObdUpdate(currentState.copy(calcLoad = b4 * 100.0 / 255.0).markFresh("calcLoad", now = nowMs))
                // Timing advance (PID 0x0E): A/2 − 64 °BTDC
                0xF40E -> onObdUpdate(currentState.copy(timingAdvance = b4 / 2.0 - 64.0).markFresh("timingAdvance", now = nowMs))
                // O2 bank 1 sensor 2 voltage (PID 0x15): A/200 V
                0xF415 -> onObdUpdate(currentState.copy(o2Voltage = b4 / 200.0).markFresh("o2Voltage", now = nowMs))
                // TIP absolute: retain raw / 128 kPa pending calibration evidence. Earlier reports read near baro at
                // rest, not checked against an independent gauge (#198 / #207; rc.4–rc.5 used /903.81, a Ford DID-sheet psi formula)
                0x033E -> onObdUpdate(currentState.copy(tipActualKpa  = ((b4 shl 8) or b5) / 128.0).markFresh("tipActualKpa", now = nowMs))
                0x0466 -> onObdUpdate(currentState.copy(tipDesiredKpa = ((b4 shl 8) or b5) / 128.0).markFresh("tipDesiredKpa", now = nowMs))
                // Standard MAP (OBD PID 0x0B): A = kPa absolute, 0–255 (#271). Every byte is a reading, 0 included — no
                // "no data" value is established; 255 is the byte's ceiling (MapF40b.isSaturated). Stored off-state
                // (VehicleState has no free slot, #199). Unverified on a car.
                0xF40B -> onObdUpdate(currentState.putGeneric(com.openrs.dash.data.MapF40b.TAG, b4.toDouble(), now = nowMs))
                // Low-side fuel pressure: raw × 0.5 kPa (DigiCluster dc_frs_0548, verified)
                0x0548 -> onObdUpdate(currentState.copy(
                    fuelRailPressure = ((b4 shl 8) or b5) * 0.5
                ).markFresh("fuelRailPressure", now = nowMs))
                0x0318 -> onObdUpdate(currentState.copy(
                    vctIntakeAngle = ((b4s.toByte().toInt() shl 8) or b5) / 16.0
                ).markFresh("vctIntakeAngle", now = nowMs))
                0x0319 -> onObdUpdate(currentState.copy(
                    vctExhaustAngle = ((b4s.toByte().toInt() shl 8) or b5) / 16.0
                ).markFresh("vctExhaustAngle", now = nowMs))
                0x054B -> onObdUpdate(currentState.copy(oilLifePct = b4.toDouble().coerceIn(0.0, 100.0)).markFresh("oilLifePct", now = nowMs))
                // HP fuel rail gauge pressure (PID 0x23, direct injection): raw × 10 kPa → psi.
                // 0xF422 (PID 0x22) is the port-injection relative pressure — NRC 0x31 on DI PCMs (#198).
                0xF423 -> onObdUpdate(currentState.copy(
                    hpFuelRailPsi = ((b4 shl 8) or b5) * 1.45038
                ).markFresh("hpFuelRailPsi", now = nowMs))
                0xF42F -> onObdUpdate(currentState.putGeneric(
                    "FuelLevel_OBD", (b4 * 100.0 / 255.0).coerceIn(0.0, 100.0), now = nowMs
                ))
                // The charging target (#365): a reply decoded while the engine runs also stamps ChargeTarget.RUNNING_TAG
                0x0304 -> onObdUpdate(currentState.copy(
                    batteryVoltage = ((b4 shl 8) or b5) / 2048.0
                ).markFresh(*ChargeTarget.replyTags(currentState, nowMs, runningAtReceipt), now = nowMs))
                // Spark advance: B4 × 0.25 deg
                // TODO: verify single-byte vs two-byte on real car
                // Spark advance, signed 16-bit / 4 = degrees (#205): the high byte alone read 0.00 for every positive
                // reply and 63.75 for −5.5°. Negative advance is valid.
                0x116B -> onObdUpdate(currentState.copy(
                    sparkAdvance = ((b4 shl 8) or b5).toShort() / 4.0
                ).markFresh("sparkAdvance", now = nowMs))
                // Fuel trims via Ford fast-path 22F4xx: A * 100/128 - 100 (%)
                0xF406 -> onObdUpdate(currentState.copy(shortFuelTrim = b4 * 100.0 / 128.0 - 100.0).markFresh("shortFuelTrim", now = nowMs))
                0xF407 -> onObdUpdate(currentState.copy(longFuelTrim  = b4 * 100.0 / 128.0 - 100.0).markFresh("longFuelTrim", now = nowMs))
                else -> {
                    val decoded = PidRegistry.decode(ObdConstants.PCM_RESPONSE_ID, did, b4, b5OrNull)
                    if (decoded != null) {
                        val (field, value) = decoded
                        onObdUpdate(currentState.putGeneric(field, value, now = nowMs))
                    }
                }
            }
        } catch (_: ShortReply) {
            logMalformed("PCM", "DID 0x%04X: $avail data byte(s), its value needs more".format(did))
        }
    }

    /**
     * HVAC module (CAN ID 0x73B).
     * DIDs are candidate values — will be confirmed via DID prober.
     * Uses [PidRegistry] fallback for any formula-equipped PIDs in the catalog.
     */
    fun parseHvacResponse(
        data: ByteArray,
        currentState: VehicleState,
        onObdUpdate: (VehicleState) -> Unit
    ) {
        if (data.size < 5) { logShort("HVAC", data); return }
        if ((data[1].toInt() and 0xFF) != 0x62) return
        val avail = singleFrameDataBytes(data) ?: run { logMalformed("HVAC", "PCI and frame length disagree"); return }
        val did = ((data[2].toInt() and 0xFF) shl 8) or (data[3].toInt() and 0xFF)
        val b4  = data[4].toInt() and 0xFF
        val b5OrNull = if (avail >= 2) data[5].toInt() and 0xFF else null
        val decoded = PidRegistry.decode(ObdConstants.HVAC_RESPONSE_ID, did, b4, b5OrNull)
        if (decoded != null) {
            val (field, value) = decoded
            onObdUpdate(currentState.putGeneric(field, value))
        }
    }

    /**
     * IPC / Instrument Panel Cluster (CAN ID 0x728).
     * DIDs are candidate values — will be confirmed via DID prober.
     * Uses [PidRegistry] fallback for any formula-equipped PIDs in the catalog.
     */
    fun parseIpcResponse(
        data: ByteArray,
        currentState: VehicleState,
        onObdUpdate: (VehicleState) -> Unit
    ) {
        if (data.size < 5) { logShort("IPC", data); return }
        if ((data[1].toInt() and 0xFF) != 0x62) return
        val avail = singleFrameDataBytes(data) ?: run { logMalformed("IPC", "PCI and frame length disagree"); return }
        val did = ((data[2].toInt() and 0xFF) shl 8) or (data[3].toInt() and 0xFF)
        val b4  = data[4].toInt() and 0xFF
        val b5OrNull = if (avail >= 2) data[5].toInt() and 0xFF else null
        val decoded = PidRegistry.decode(ObdConstants.IPC_RESPONSE_ID, did, b4, b5OrNull)
        if (decoded != null) {
            val (field, value) = decoded
            onObdUpdate(currentState.putGeneric(field, value))
        }
    }

    /** PSCM (CAN ID 0x738) — Pull Drift Compensation (DID 0xFD07). */
    fun parsePscmResponse(
        data: ByteArray,
        currentState: VehicleState,
        onObdUpdate: (VehicleState) -> Unit
    ) {
        if (data.size < 5) { logShort("PSCM", data); return }
        if ((data[1].toInt() and 0xFF) != 0x62) return
        singleFrameDataBytes(data) ?: run { logMalformed("PSCM", "PCI and frame length disagree"); return }
        val did = ((data[2].toInt() and 0xFF) shl 8) or (data[3].toInt() and 0xFF)
        val b4  = data[4].toInt() and 0xFF
        when (did) {
            0xFD07 -> onObdUpdate(currentState.copy(pdcEnabled = b4 == 0x01).markFresh("pdcEnabled"))
        }
    }

    /** FENG module (CAN ID 0x72F) — Fake Engine Noise Generator (DID 0xEE03). */
    fun parseFengResponse(
        data: ByteArray,
        currentState: VehicleState,
        onObdUpdate: (VehicleState) -> Unit
    ) {
        if (data.size < 5) { logShort("FENG", data); return }
        if ((data[1].toInt() and 0xFF) != 0x62) return
        singleFrameDataBytes(data) ?: run { logMalformed("FENG", "PCI and frame length disagree"); return }
        val did = ((data[2].toInt() and 0xFF) shl 8) or (data[3].toInt() and 0xFF)
        val b4  = data[4].toInt() and 0xFF
        when (did) {
            0xEE03 -> onObdUpdate(currentState.copy(fengEnabled = b4 == 0x01).markFresh("fengEnabled"))
        }
    }

    /**
     * RSProt (CAN ID 0x739) — LC/ASS probe responses (unconfirmed DIDs).
     *
     * @param onDebug optional callback for DID discovery logging.
     */
    fun parseRsprotResponse(
        data: ByteArray,
        currentState: VehicleState,
        onObdUpdate: (VehicleState) -> Unit,
        onDebug: ((String) -> Unit)? = null
    ) {
        if (data.size < 5) { logShort("RSProt", data); return }
        if ((data[1].toInt() and 0xFF) != 0x62) return
        val avail = singleFrameDataBytes(data) ?: run { logMalformed("RSProt", "PCI and frame length disagree"); return }
        val did = ((data[2].toInt() and 0xFF) shl 8) or (data[3].toInt() and 0xFF)
        val b4  = data[4].toInt() and 0xFF
        val b5OrNull = if (avail >= 2) data[5].toInt() and 0xFF else null
        val b5 by lazy(LazyThreadSafetyMode.NONE) { b5OrNull ?: throw ShortReply() }

        // The debug line reads B5 only if the reply carries it: reading the lazy [b5] here, outside the ShortReply guard,
        // threw for every one-byte reply (a valid DE00 / DE02, a truncated DE01) and ended the connection (#292)
        onDebug?.invoke("RSProt 0x%04X → B4=0x%02X B5=%s".format(did, b4, b5OrNull?.let { "0x%02X".format(it) } ?: "--"))

        try {
            when (did) {
                0xDE00 -> onObdUpdate(currentState.copy(lcArmed = b4 == 0x01).markFresh("lcArmed"))
                0xDE01 -> onObdUpdate(currentState.copy(lcRpmTarget = (b4 shl 8) or b5).markFresh("lcRpmTarget"))
                0xDE02 -> onObdUpdate(currentState.copy(assEnabled = b4 == 0x01).markFresh("assEnabled"))
                0xEE01 -> onDebug?.invoke("RSProt 0xEE01 → $b4 (candidate)")
                0xFD01 -> onDebug?.invoke("RSProt 0xFD01 → $b4 (candidate)")
            }
        } catch (_: ShortReply) {
            logMalformed("RSProt", "DID 0x%04X: $avail data byte(s), its value needs more".format(did))
        }
    }
}
