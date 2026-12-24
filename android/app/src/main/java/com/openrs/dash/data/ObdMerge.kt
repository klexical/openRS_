package com.openrs.dash.data

import com.openrs.dash.can.CanDecoder
/**
 * Merge of a polled (Mode 22) decode into the live VehicleState — the update [com.openrs.dash.service.CanDataService]
 * applies for every OBD reply (moved here so the production merge is unit-tested, #205). A reply is a copy of the
 * live-state snapshot it was parsed against with the decoded fields stamped, and its merge runs later on the main thread,
 * so the copy's other fields can be older than the live ones: a second reply parsed before the first one's merge still
 * holds the first one's old value. Every stamped field is therefore taken only when this reply stamped it — see
 * [carried] — and its value and its stamp always come from the same reply (#226, #223, #271, and every other polled field:
 * `ObdSnapshotMergeTest`). A field no decoder writes is never taken from a reply. Sensor mappings follow the same rule.
 * Freshness stamps merge per key.
 */
object ObdMerge {
    /** Prefix of every drive-mode stamp key — all written by CanDecoder.stampFresh only (#252); OBD never stamps one. */
    private const val DRIVE_MODE_KEYS = "driveMode"
    private val sensorTags = setOf("tpmsSensorIdLF", "tpmsSensorIdRF", "tpmsSensorIdLR", "tpmsSensorIdRR")
    private val canOnly = CanDecoder.canStampTags + StartStop.TAG + CanDecoder.ESC_REPORT_TICK_TAG
    private fun polledKey(tag: String) = tag !in canOnly && tag != VehicleState.READINGS_ID &&
        !tag.startsWith(DRIVE_MODE_KEYS) && !tag.startsWith(CanDecoder.ESC_FRAME_PREFIX)

    /**
     * Whether the reply decoded [tag]. The reply is a copy of the live-state snapshot, and a decode gives its tag a number
     * larger than every earlier decode's ([VehicleState.decodeSeq]); so the reply decoded [tag] when its number is larger
     * than the live one. An unrelated reply holds the snapshot's number (the live one, or a smaller one when another reply
     * for [tag] was merged after the snapshot) and leaves the field alone, so a value written without a decode since the
     * snapshot (the odometer from CAN 0x360) is not put back either. The numbers are not times: a wall clock that is
     * corrected backwards changes nothing here.
     */
    private fun carried(tag: String, current: VehicleState, obd: VehicleState): Boolean {
        val incoming = obd.decodeSeq[tag] ?: return false
        return incoming > (current.decodeSeq[tag] ?: 0L)
    }

    fun merge(current: VehicleState, obd: VehicleState): VehicleState {
        // Only 0x280B stamps a tyre temperature. The mapping may have changed while its
        // callback waited on Main. Reject that complete report, including its stamps.
        fun lostWheel(tag: String, parsedId: Long, currentId: Long) =
            carried(tag, current, obd) && (parsedId != currentId || !current.hasUniqueTpmsSensor(parsedId))
        if (lostWheel("tireTempLF", obd.tpmsSensorIdLF, current.tpmsSensorIdLF) ||
            lostWheel("tireTempRF", obd.tpmsSensorIdRF, current.tpmsSensorIdRF) ||
            lostWheel("tireTempRR", obd.tpmsSensorIdRR, current.tpmsSensorIdRR) ||
            lostWheel("tireTempLR", obd.tpmsSensorIdLR, current.tpmsSensorIdLR)) return current
        val rdu = carried("rduTempC", current, obd)
        val tip = carried("tipActualKpa", current, obd)
        val map = carried(MapF40b.TAG, current, obd)
        val target = carried("tipDesiredKpa", current, obd)
        val duty = carried("wgdcDesired", current, obd)
        val actualAngle = carried("etcAngleActual", current, obd)
        val desiredAngle = carried("etcAngleDesired", current, obd)
        val prior = current.controlReceipts
        val reply = obd.controlReceipts
        // One set of winning fields for both clocks, including the independent wheel
        // readings and pressure footer. A copied snapshot cannot renew a sibling.
        val accepted = obd.fieldLastUpdateMs.filterKeys { polledKey(it) && carried(it, current, obd) }
        val events = if (accepted.isEmpty()) prior.eventElapsedNanos else prior.eventElapsedNanos.toMutableMap().apply {
            val at = reply.obdElapsedNanos
            for (tag in accepted.keys) if (at != null) put(tag, at) else remove(tag)
        }
        val merged = current.copy(
            controlReceipts = if (rdu || tip || map || target || duty || actualAngle || desiredAngle ||
                    events !== prior.eventElapsedNanos) prior.copy(
                eventElapsedNanos = events,
                rduReceiptNanos = if (rdu) reply.obdNanos else prior.rduReceiptNanos,
                tipElapsedNanos = if (tip) reply.obdElapsedNanos else prior.tipElapsedNanos,
                mapElapsedNanos = if (map) reply.obdElapsedNanos else prior.mapElapsedNanos,
                targetElapsedNanos = if (target) reply.obdElapsedNanos else prior.targetElapsedNanos,
                dutyElapsedNanos = if (duty) reply.obdElapsedNanos else prior.dutyElapsedNanos,
                actualAngleElapsedNanos = if (actualAngle) reply.obdElapsedNanos else prior.actualAngleElapsedNanos,
                desiredAngleElapsedNanos = if (desiredAngle) reply.obdElapsedNanos else prior.desiredAngleElapsedNanos,
            ) else prior,
            calcLoad = if (carried("calcLoad", current, obd)) obd.calcLoad else current.calcLoad,
            shortFuelTrim = if (carried("shortFuelTrim", current, obd)) obd.shortFuelTrim else current.shortFuelTrim,
            longFuelTrim = if (carried("longFuelTrim", current, obd)) obd.longFuelTrim else current.longFuelTrim,
            timingAdvance = if (carried("timingAdvance", current, obd)) obd.timingAdvance else current.timingAdvance,
            fuelRailPressure = if (carried("fuelRailPressure", current, obd)) obd.fuelRailPressure else current.fuelRailPressure,
            commandedAfr = if (carried("commandedAfr", current, obd)) obd.commandedAfr else current.commandedAfr,
            o2Voltage = if (carried("o2Voltage", current, obd)) obd.o2Voltage else current.o2Voltage,
            afrSensor1 = if (carried("afrSensor1", current, obd)) obd.afrSensor1 else current.afrSensor1,
            manifoldChargeTempC = if (carried("manifoldChargeTempC", current, obd)) obd.manifoldChargeTempC else current.manifoldChargeTempC,
            chargeAirTempC = if (carried("chargeAirTempC", current, obd)) obd.chargeAirTempC else current.chargeAirTempC,
            octaneAdjustRatio = if (carried("octaneAdjustRatio", current, obd)) obd.octaneAdjustRatio else current.octaneAdjustRatio,
            catalyticTempC = if (carried("catalyticTempC", current, obd)) obd.catalyticTempC else current.catalyticTempC,
            afrActual = if (carried("afrActual", current, obd)) obd.afrActual else current.afrActual,
            afrDesired = if (carried("afrDesired", current, obd)) obd.afrDesired else current.afrDesired,
            lambdaActual = if (carried("lambdaActual", current, obd)) obd.lambdaActual else current.lambdaActual,
            etcAngleActual = if (actualAngle) obd.etcAngleActual else current.etcAngleActual,
            etcAngleDesired = if (desiredAngle) obd.etcAngleDesired else current.etcAngleDesired,
            tipActualKpa = if (tip) obd.tipActualKpa else current.tipActualKpa,
            tipDesiredKpa = if (target) obd.tipDesiredKpa else current.tipDesiredKpa,
            wgdcDesired = if (duty) obd.wgdcDesired else current.wgdcDesired,
            vctIntakeAngle = if (carried("vctIntakeAngle", current, obd)) obd.vctIntakeAngle else current.vctIntakeAngle,
            vctExhaustAngle = if (carried("vctExhaustAngle", current, obd)) obd.vctExhaustAngle else current.vctExhaustAngle,
            oilLifePct = if (carried("oilLifePct", current, obd)) obd.oilLifePct else current.oilLifePct,
            ignCorrCyl1 = if (carried("ignCorrCyl1", current, obd)) obd.ignCorrCyl1 else current.ignCorrCyl1,
            ignCorrCyl2 = if (carried("ignCorrCyl2", current, obd)) obd.ignCorrCyl2 else current.ignCorrCyl2,
            ignCorrCyl3 = if (carried("ignCorrCyl3", current, obd)) obd.ignCorrCyl3 else current.ignCorrCyl3,
            pcm03EfRaw = if (carried("pcm03EfRaw", current, obd)) obd.pcm03EfRaw else current.pcm03EfRaw,
            tirePressLF = if (carried("tirePressLF", current, obd)) obd.tirePressLF else current.tirePressLF,
            tirePressRF = if (carried("tirePressRF", current, obd)) obd.tirePressRF else current.tirePressRF,
            tirePressLR = if (carried("tirePressLR", current, obd)) obd.tirePressLR else current.tirePressLR,
            tirePressRR = if (carried("tirePressRR", current, obd)) obd.tirePressRR else current.tirePressRR,
            // The latest pressure reply by decode order (#232), including after a wall-clock correction.
            tpmsLastUpdate = if (carried("tpmsLastUpdate", current, obd)) obd.tpmsLastUpdate else current.tpmsLastUpdate,
            tireTempLF = if (carried("tireTempLF", current, obd)) obd.tireTempLF else current.tireTempLF,
            tireTempRF = if (carried("tireTempRF", current, obd)) obd.tireTempRF else current.tireTempRF,
            tireTempLR = if (carried("tireTempLR", current, obd)) obd.tireTempLR else current.tireTempLR,
            tireTempRR = if (carried("tireTempRR", current, obd)) obd.tireTempRR else current.tireTempRR,
            tpmsSensorIdLF = if (carried("tpmsSensorIdLF", current, obd)) obd.tpmsSensorIdLF else current.tpmsSensorIdLF,
            tpmsSensorIdRF = if (carried("tpmsSensorIdRF", current, obd)) obd.tpmsSensorIdRF else current.tpmsSensorIdRF,
            tpmsSensorIdRR = if (carried("tpmsSensorIdRR", current, obd)) obd.tpmsSensorIdRR else current.tpmsSensorIdRR,
            tpmsSensorIdLR = if (carried("tpmsSensorIdLR", current, obd)) obd.tpmsSensorIdLR else current.tpmsSensorIdLR,
            odometerKm   = if (carried("odometerKm", current, obd)) obd.odometerKm else current.odometerKm,
            batterySoc   = if (carried("batterySoc", current, obd)) obd.batterySoc else current.batterySoc,
            batteryTempC = if (carried("batteryTempC", current, obd)) obd.batteryTempC else current.batteryTempC,
            cabinTempC   = if (carried("cabinTempC", current, obd)) obd.cabinTempC else current.cabinTempC,
            batteryChargingVoltageDesired = if (carried("batteryChargingVoltageDesired", current, obd)) obd.batteryChargingVoltageDesired else current.batteryChargingVoltageDesired,
            batteryCurrentA = if (carried("batteryCurrentA", current, obd)) obd.batteryCurrentA else current.batteryCurrentA,
            // Negative advance is valid (#205): only the −99 "not received" sentinel keeps the current value
            sparkAdvance = if (carried("sparkAdvance", current, obd)) obd.sparkAdvance else current.sparkAdvance,
            rduTempC     = if (rdu) obd.rduTempC else current.rduTempC,
            awdClutchTempL = if (carried("awdClutchTempL", current, obd)) obd.awdClutchTempL else current.awdClutchTempL,
            awdClutchTempR = if (carried("awdClutchTempR", current, obd)) obd.awdClutchTempR else current.awdClutchTempR,
            // A decoded 0 is a reading (#226: 0 Nm, a zero demand, a pump at 0 A) — taken by stamp, never by value
            awdReqTorqueL  = if (carried("awdReqTorqueL", current, obd)) obd.awdReqTorqueL else current.awdReqTorqueL,
            awdReqTorqueR  = if (carried("awdReqTorqueR", current, obd)) obd.awdReqTorqueR else current.awdReqTorqueR,
            awdDmdPressure = if (carried("awdDmdPressure", current, obd)) obd.awdDmdPressure else current.awdDmdPressure,
            awdPumpCurrent = if (carried("awdPumpCurrent", current, obd)) obd.awdPumpCurrent else current.awdPumpCurrent,
            awdClutchCurL  = if (carried("awdClutchCurL", current, obd)) obd.awdClutchCurL else current.awdClutchCurL,
            awdClutchCurR  = if (carried("awdClutchCurR", current, obd)) obd.awdClutchCurR else current.awdClutchCurR,
            awdClutchPressureL = if (carried("awdClutchPressureL", current, obd)) obd.awdClutchPressureL else current.awdClutchPressureL,
            awdClutchPressureR = if (carried("awdClutchPressureR", current, obd)) obd.awdClutchPressureR else current.awdClutchPressureR,
            transOilTempC  = if (carried("transOilTempC", current, obd)) obd.transOilTempC else current.transOilTempC,
            hpFuelRailPsi = if (carried("hpFuelRailPsi", current, obd)) obd.hpFuelRailPsi else current.hpFuelRailPsi,
            batteryVoltage = if (carried("batteryVoltage", current, obd)) obd.batteryVoltage else current.batteryVoltage,
            rduEnabled   = if (carried("rduEnabled", current, obd)) obd.rduEnabled else current.rduEnabled,
            pdcEnabled   = if (carried("pdcEnabled", current, obd)) obd.pdcEnabled else current.pdcEnabled,
            fengEnabled  = if (carried("fengEnabled", current, obd)) obd.fengEnabled else current.fengEnabled,
            fengTimedOut = obd.fengTimedOut || current.fengTimedOut,
            lcArmed      = if (carried("lcArmed", current, obd)) obd.lcArmed else current.lcArmed,
            lcRpmTarget  = if (carried("lcRpmTarget", current, obd)) obd.lcRpmTarget else current.lcRpmTarget,
            assEnabled   = if (carried("assEnabled", current, obd)) obd.assEnabled else current.assEnabled,
            rsprotTimedOut = obd.rsprotTimedOut || current.rsprotTimedOut,
            // Only the keys this reply stamped (putGeneric stamps its own key): the rest of the reply's map is its snapshot's
            // copy, which can be older than the live one (#271)
            genericValues = if (obd.genericValues.isNotEmpty())
                current.genericValues + obd.genericValues.filterKeys { carried(it, current, obd) }
            else current.genericValues,
            lamps = Lamps.merged(current.lamps, obd.lamps),     // IPC lamps: reply, else live; SRS: live only (CAN)
            // Receipt time belongs to the winning decode, even if the phone clock moved back.
            // Ignore every other stamp in this reply's snapshot, including CAN-only provenance
            // keys where absence matters (#252, #125, #289).
            fieldLastUpdateMs = current.fieldLastUpdateMs + accepted,
            decodeSeq = VehicleState.mergeStamps(current.decodeSeq, obd.decodeSeq.filterKeys(::polledKey)),
        )
        if (accepted.keys.none { it in sensorTags }) return merged

        // A late ID can disprove the earlier 0x280B assignment. Retire only the
        // temperature, keeping decode order so a delayed older callback cannot restore it.
        val retire = mutableSetOf<String>()
        fun checkWheel(tag: String, before: Long, after: Long) {
            if (tag in merged.fieldLastUpdateMs && (before != after || !merged.hasUniqueTpmsSensor(after))) retire += tag
        }
        checkWheel("tireTempLF", current.tpmsSensorIdLF, merged.tpmsSensorIdLF)
        checkWheel("tireTempRF", current.tpmsSensorIdRF, merged.tpmsSensorIdRF)
        checkWheel("tireTempLR", current.tpmsSensorIdLR, merged.tpmsSensorIdLR)
        checkWheel("tireTempRR", current.tpmsSensorIdRR, merged.tpmsSensorIdRR)
        if (retire.isEmpty()) return merged
        val sequence = accepted.keys.filter { it in sensorTags }.maxOf { merged.decodeSeq.getValue(it) }
        return merged.copy(
            tireTempLF = if ("tireTempLF" in retire) -99.0 else merged.tireTempLF,
            tireTempRF = if ("tireTempRF" in retire) -99.0 else merged.tireTempRF,
            tireTempLR = if ("tireTempLR" in retire) -99.0 else merged.tireTempLR,
            tireTempRR = if ("tireTempRR" in retire) -99.0 else merged.tireTempRR,
            fieldLastUpdateMs = merged.fieldLastUpdateMs - retire,
            decodeSeq = merged.decodeSeq + retire.associateWith { maxOf(sequence, merged.decodeSeq[it] ?: 0L) },
            controlReceipts = merged.controlReceipts.copy(eventElapsedNanos = events - retire),
        )
    }
}
