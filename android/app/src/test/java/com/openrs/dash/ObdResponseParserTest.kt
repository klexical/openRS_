package com.openrs.dash

import com.openrs.dash.can.ObdResponseParser
import com.openrs.dash.data.ObdMerge
import com.openrs.dash.data.PointGap
import com.openrs.dash.data.VehicleState
import org.junit.Assert.*
import org.junit.Test

/**
 * Tests for OBD-II Mode 22 response parsing.
 *
 * Response frame layout (Ford +8 offset):
 *   data[0] = PCI (SF length)
 *   data[1] = 0x62 (positive response)
 *   data[2] = DID high byte
 *   data[3] = DID low byte
 *   data[4..] = payload bytes (B4, B5, ...)
 */
class ObdResponseParserTest {

    private val blank = VehicleState()

    private fun makeResponse(didHi: Int, didLo: Int, vararg payload: Int): ByteArray {
        val pci = 3 + payload.size
        return byteArrayOf(
            pci.toByte(), 0x62,
            didHi.toByte(), didLo.toByte(),
            *payload.map { it.toByte() }.toByteArray()
        )
    }

    // ── PCM Responses (0x7E8) ───────────────────────────────────────────────

    @Test
    fun `every polled PCM DID has a hardcoded decoder that stamps freshness`() {
        // Regression guard for #198: deleting ObdPids.kt left load/timing/AFR fields with no
        // writer and nothing failed. Any DID in the poll list must decode AND stamp a tag.
        val missing = com.openrs.dash.can.ObdConstants.PCM_QUERIES.mapNotNull { q ->
            val did = com.openrs.dash.can.ObdConstants.extractDid(q) ?: return@mapNotNull q
            var result: VehicleState? = null
            ObdResponseParser.parsePcmResponse(
                if (did == 0xF40B || did == 0x03CA) makeResponse(did shr 8, did and 0xFF, 0x40)
                else makeResponse(did shr 8, did and 0xFF, 0x40, 0x00), blank
            ) { result = it }
            if (result?.fieldLastUpdateMs.isNullOrEmpty()) "0x%04X".format(did) else null
        }
        assertTrue("PCM DIDs polled without a stamping decoder: $missing", missing.isEmpty())
    }

    @Test
    fun `every polled BCM and AWD DID has a decoder that stamps freshness`() {
        fun undecoded(queries: List<String>, parse: (ByteArray, VehicleState, (VehicleState) -> Unit) -> Unit) =
            queries.mapNotNull { q ->
                val did = com.openrs.dash.can.ObdConstants.extractDid(q) ?: return@mapNotNull q
                var result: VehicleState? = null
                // 0x0100 payload stays inside every plausibility guard (e.g. TPMS 5–70 psi)
                val reply = if (did in 0x2813..0x2816) makeResponse(0x28, did and 0xFF, 0x01, 0x00)
                    else makeResponse(did shr 8, did and 0xFF, 0x01, 0x00, 0x00, 0x00)
                parse(reply, blank) { result = it }
                if (result?.fieldLastUpdateMs.isNullOrEmpty()) "0x%04X".format(did) else null
            }
        // 0x280B is multi-frame ISO-TP — decoded by the reassembled-payload parser, not here
        val bcm = undecoded(com.openrs.dash.can.ObdConstants.BCM_QUERIES
            .filter { com.openrs.dash.can.ObdConstants.extractDid(it) != 0x280B } +
            com.openrs.dash.can.ObdConstants.BCM_TPMS_ID_QUERIES, ObdResponseParser::parseBcmResponse)
        val awd = undecoded(com.openrs.dash.can.ObdConstants.AWD_QUERIES, ObdResponseParser::parseAwdResponse)
        assertTrue("BCM DIDs without a stamping decoder: $bcm", bcm.isEmpty())
        assertTrue("AWD DIDs without a stamping decoder: $awd", awd.isEmpty())
    }

    /**
     * #206 — ETC throttle angle 0x093C (actual) / 0x091A (desired): unsigned 16-bit / 512 = degrees. Raw payloads from
     * the 2026-10-28 drives (rc.6, WiCAN Pro); the old ×100/8192 gave 86.2° at ~25 % pedal and an impossible 111.5°
     * desired. /512 matches DigiCluster's on-car-verified definition ("1.71° matched AP").
     */
    @Test
    fun `PCM - ETC actual angle from real payloads`() {
        fun etc(hi: Int, lo: Int): Double {
            var r: VehicleState? = null
            ObdResponseParser.parsePcmResponse(makeResponse(0x09, 0x3C, hi, lo), blank) { r = it }
            return r!!.etcAngleActual
        }
        assertEquals(13.80, etc(0x1B, 0x99), 0.01)   // ~25 % pedal, 3,104 rpm (AM drive)
        assertEquals(1.59, etc(0x03, 0x2E), 0.01)    // idle
        assertEquals(15.11, etc(0x1E, 0x39), 0.01)   // PM drive maximum
    }

    @Test
    fun `PCM - ETC desired angle from real payloads`() {
        fun etc(hi: Int, lo: Int): Double {
            var r: VehicleState? = null
            ObdResponseParser.parsePcmResponse(makeResponse(0x09, 0x1A, hi, lo), blank) { r = it }
            assertTrue(r!!.fieldLastUpdateMs.containsKey("etcAngleDesired"))
            return r!!.etcAngleDesired
        }
        assertEquals(17.83, etc(0x23, 0xAA), 0.01)   // was 111.45 — beyond any throttle plate
        assertEquals(9.04, etc(0x12, 0x14), 0.01)    // the value frozen ~451 s on the PM drive (#216)
    }

    @Test
    fun `PCM - wastegate duty cycle`() {
        // DID 0x0462, full scale at 0x8000.
        var result: VehicleState? = null
        ObdResponseParser.parsePcmResponse(
            makeResponse(0x04, 0x62, 128, 0),
            blank
        ) { result = it }
        assertNotNull(result)
        assertEquals(100.0, result!!.wgdcDesired, 0.1)
    }

    @Test
    fun `PCM - ignition correction cylinder 1`() {
        // DID 0x03EC: ((B4 signed << 8) | B5) / -512.0
        // raw = 0xFF00 (signed B4=-1, B5=0) -> (-1 << 8 | 0) = -256 -> -256 / -512 = 0.5
        var result: VehicleState? = null
        ObdResponseParser.parsePcmResponse(
            makeResponse(0x03, 0xEC, 0xFF, 0x00),
            blank
        ) { result = it }
        assertNotNull(result)
        assertEquals(0.5, result!!.ignCorrCyl1, 0.01)
    }

    @Test
    fun `PCM - octane adjust ratio`() {
        // DID 0x03E8: ((B4 signed << 8) | B5) / 16384.0
        // raw = (0, 0) -> 0/16384 = 0.0
        var result: VehicleState? = null
        ObdResponseParser.parsePcmResponse(
            makeResponse(0x03, 0xE8, 0x00, 0x00),
            blank
        ) { result = it }
        assertNotNull(result)
        assertEquals(0.0, result!!.octaneAdjustRatio, 0.001)
    }

    @Test
    fun `PCM - charge air temp`() {
        // DID 0x0461: ((B4 signed << 8) | B5) / 64.0
        // raw = (0x10, 0x00) -> 4096 / 64 = 64°C
        var result: VehicleState? = null
        ObdResponseParser.parsePcmResponse(
            makeResponse(0x04, 0x61, 0x10, 0x00),
            blank
        ) { result = it }
        assertNotNull(result)
        assertEquals(64.0, result!!.chargeAirTempC, 0.1)
    }

    @Test
    fun `PCM - charge air raw 0x0000 is no data, not 0 C`() {
        // Two RS PCMs answered 0x0461 with 0x0000 for a whole warming drive (2026-10-22 log, #182)
        var result: VehicleState? = null
        ObdResponseParser.parsePcmResponse(makeResponse(0x04, 0x61, 0x00, 0x00), blank) { result = it }
        assertNull(result)
        // A genuine small reading still decodes (0x0001 = 1/64 °C)
        ObdResponseParser.parsePcmResponse(makeResponse(0x04, 0x61, 0x00, 0x01), blank) { result = it }
        assertEquals(1 / 64.0, result!!.chargeAirTempC, 1e-9)
        assertNotNull(result!!.fieldLastUpdateMs["chargeAirTempC"])
    }

    @Test
    fun `PCM - catalytic temp`() {
        // DID 0xF43C: ((B4 << 8) | B5) / 10.0 - 40.0
        // raw = (0x01, 0xF4) = 500 -> 500/10 - 40 = 10°C
        var result: VehicleState? = null
        ObdResponseParser.parsePcmResponse(
            makeResponse(0xF4, 0x3C, 0x01, 0xF4),
            blank
        ) { result = it }
        assertNotNull(result)
        assertEquals(10.0, result!!.catalyticTempC, 0.1)
    }

    @Test
    fun `PCM - AFR actual and lambda`() {
        // DID 0xF434: ((B4 << 8) | B5) * 0.0004486
        // Lambda = AFR / 14.7
        // raw = (0x80, 0x00) = 32768 -> 32768 * 0.0004486 = 14.7 (stoich)
        var result: VehicleState? = null
        ObdResponseParser.parsePcmResponse(
            makeResponse(0xF4, 0x34, 0x80, 0x00),
            blank
        ) { result = it }
        assertNotNull(result)
        assertEquals(14.7, result!!.afrActual, 0.1)
        assertEquals(1.0, result!!.lambdaActual, 0.01)
    }

    @Test
    fun `PCM - AFR desired`() {
        // DID 0xF444: λ = raw / 32768 from both bytes, on the measured AFR's stoichiometric ratio (#721)
        var result: VehicleState? = null
        ObdResponseParser.parsePcmResponse(makeResponse(0xF4, 0x44, 128, 0), blank) { result = it }
        assertEquals(14.7, result!!.afrDesired, 1e-9)                    // was 14.64 from the high byte alone
        // The low byte counts: λ 0x7333 / 32768 = 0.9
        ObdResponseParser.parsePcmResponse(makeResponse(0xF4, 0x44, 0x73, 0x33), blank) { result = it }
        assertEquals(0.9 * 14.7, result!!.afrDesired, 0.001)            // was 0x73 × 0.1144 = 13.16
        // Commanded and measured agree for the same raw value
        var measured: VehicleState? = null
        ObdResponseParser.parsePcmResponse(makeResponse(0xF4, 0x34, 0x73, 0x33), blank) { measured = it }
        assertEquals(measured!!.afrActual, result!!.afrDesired, 0.01)
    }

    @Test
    fun `PCM - TIP actual is absolute kPa raw over 128`() {
        // DID 0x033E: ((B4 << 8) | B5) / 128 (DigiCluster, #198). Discussion #182 idle capture:
        // raw 0x33E6 = 13286 -> 103.8 kPa (the old /903.81 decode showed "14.7 kPa" ≈ psi)
        var result: VehicleState? = null
        ObdResponseParser.parsePcmResponse(
            makeResponse(0x03, 0x3E, 0x33, 0xE6),
            blank
        ) { result = it }
        assertNotNull(result)
        assertEquals(103.8, result!!.tipActualKpa, 0.05)
        assertNotNull(result!!.fieldLastUpdateMs["tipActualKpa"])
    }

    @Test
    fun `PCM - TIP desired at 20 psi boost`() {
        // DID 0x0466: same formula. 239.2 kPa abs (~20 psi gauge) = raw 30618 = 0x779A
        var result: VehicleState? = null
        ObdResponseParser.parsePcmResponse(
            makeResponse(0x04, 0x66, 0x77, 0x9A),
            blank
        ) { result = it }
        assertNotNull(result)
        assertEquals(239.2, result!!.tipDesiredKpa, 0.05)
    }

    @Test
    fun `PCM - VCT intake angle`() {
        // DID 0x0318: ((B4 signed << 8) | B5) / 16.0
        // raw = (0x01, 0x00) = 256 -> 256 / 16 = 16.0 degrees
        var result: VehicleState? = null
        ObdResponseParser.parsePcmResponse(
            makeResponse(0x03, 0x18, 0x01, 0x00),
            blank
        ) { result = it }
        assertNotNull(result)
        assertEquals(16.0, result!!.vctIntakeAngle, 0.1)
    }

    @Test
    fun `PCM - VCT exhaust angle`() {
        // DID 0x0319: same formula as intake
        var result: VehicleState? = null
        ObdResponseParser.parsePcmResponse(
            makeResponse(0x03, 0x19, 0x01, 0x00),
            blank
        ) { result = it }
        assertNotNull(result)
        assertEquals(16.0, result!!.vctExhaustAngle, 0.1)
    }

    @Test
    fun `PCM - oil life percent`() {
        // DID 0x054B: B4 clamped 0-100
        var result: VehicleState? = null
        ObdResponseParser.parsePcmResponse(
            makeResponse(0x05, 0x4B, 75),
            blank
        ) { result = it }
        assertNotNull(result)
        assertEquals(75.0, result!!.oilLifePct, 0.1)
    }

    @Test
    fun `PCM - oil life clamped at 100`() {
        var result: VehicleState? = null
        ObdResponseParser.parsePcmResponse(
            makeResponse(0x05, 0x4B, 150),
            blank
        ) { result = it }
        assertNotNull(result)
        assertEquals(100.0, result!!.oilLifePct, 0.1)
    }

    @Test
    fun `PCM - HP fuel rail pressure from 0xF423`() {
        // DID 0xF423 (PID 0x23, DI gauge): ((B4 << 8) | B5) × 10 kPa → × 1.45038 PSI
        // raw = (0x00, 0x64) = 100 -> 1000 kPa = 145.038 PSI
        var result: VehicleState? = null
        ObdResponseParser.parsePcmResponse(
            makeResponse(0xF4, 0x23, 0x00, 0x64),
            blank
        ) { result = it }
        assertNotNull(result)
        assertEquals(145.038, result!!.hpFuelRailPsi, 0.1)
    }

    @Test
    fun `PCM - 0xF422 no longer decoded as HP fuel`() {
        // PID 0x22 is port-injection relative pressure; NRC 0x31 on DI PCMs (#198)
        var result: VehicleState? = null
        ObdResponseParser.parsePcmResponse(
            makeResponse(0xF4, 0x22, 0x00, 0x64),
            blank
        ) { result = it }
        assertEquals(-1.0, (result ?: blank).hpFuelRailPsi, 0.0)
    }

    @Test
    fun `PCM - low-side fuel pressure 0x0548`() {
        // raw × 0.5 kPa (DigiCluster dc_frs_0548): raw 1300 = 0x0514 -> 650 kPa (~94 psi)
        var result: VehicleState? = null
        ObdResponseParser.parsePcmResponse(
            makeResponse(0x05, 0x48, 0x05, 0x14),
            blank
        ) { result = it }
        assertNotNull(result)
        assertEquals(650.0, result!!.fuelRailPressure, 0.01)
        assertEquals(94.3, result!!.fuelRailPsi, 0.1)
        assertNotNull(result!!.fieldLastUpdateMs["fuelRailPressure"])
    }

    @Test
    fun `PCM - calculated load 0xF404`() {
        // A × 100/255: 51 -> 20 %
        var result: VehicleState? = null
        ObdResponseParser.parsePcmResponse(makeResponse(0xF4, 0x04, 51), blank) { result = it }
        assertNotNull(result)
        assertEquals(20.0, result!!.calcLoad, 0.01)
        assertNotNull(result!!.fieldLastUpdateMs["calcLoad"])
    }

    @Test
    fun `PCM - timing advance 0xF40E positive and negative`() {
        // A/2 − 64: 148 -> +10.0°, 120 -> −4.0° (retarded at idle is legal)
        var adv: VehicleState? = null
        ObdResponseParser.parsePcmResponse(makeResponse(0xF4, 0x0E, 148), blank) { adv = it }
        assertEquals(10.0, adv!!.timingAdvance, 0.001)
        var ret: VehicleState? = null
        ObdResponseParser.parsePcmResponse(makeResponse(0xF4, 0x0E, 120), blank) { ret = it }
        assertEquals(-4.0, ret!!.timingAdvance, 0.001)
    }

    @Test
    fun `PCM - O2 sensor voltage 0xF415`() {
        // A/200: 90 -> 0.450 V (second data byte is STFT and is ignored)
        var result: VehicleState? = null
        ObdResponseParser.parsePcmResponse(makeResponse(0xF4, 0x15, 90, 0x80), blank) { result = it }
        assertNotNull(result)
        assertEquals(0.45, result!!.o2Voltage, 0.0001)
    }

    @Test
    fun `PCM - 0xF444 sets commanded lambda from both bytes`() {
        // raw 0x8000 = 32768 -> λ 1.000; 0x7333 = 29491 -> λ 0.900
        var stoich: VehicleState? = null
        ObdResponseParser.parsePcmResponse(makeResponse(0xF4, 0x44, 0x80, 0x00), blank) { stoich = it }
        assertEquals(1.0, stoich!!.commandedAfr, 0.0001)
        var rich: VehicleState? = null
        ObdResponseParser.parsePcmResponse(makeResponse(0xF4, 0x44, 0x73, 0x33), blank) { rich = it }
        assertEquals(0.9, rich!!.commandedAfr, 0.0001)
        assertNotNull(rich!!.fieldLastUpdateMs["commandedAfr"])
    }

    @Test
    fun `PCM - 0xF434 sets afrSensor1 equal to afrActual`() {
        var result: VehicleState? = null
        ObdResponseParser.parsePcmResponse(makeResponse(0xF4, 0x34, 0x80, 0x00), blank) { result = it }
        assertNotNull(result)
        assertEquals(result!!.afrActual, result!!.afrSensor1, 0.0)
        assertEquals(14.7, result!!.afrSensor1, 0.01)
    }

    @Test
    fun `PCM - fuel level (0xF42F) stored in genericValues`() {
        // DID 0xF42F: (B4 * 100/255) clamped 0-100
        // 128 -> 128 * 100/255 = 50.2%
        // Stored in genericValues (not fuelLevelPct) to avoid race with CAN 0x380
        var result: VehicleState? = null
        ObdResponseParser.parsePcmResponse(
            makeResponse(0xF4, 0x2F, 128),
            blank
        ) { result = it }
        assertNotNull(result)
        assertEquals(50.2, result!!.genericValues["FuelLevel_OBD"]!!, 0.5)
    }

    @Test
    fun `PCM - short response ignored`() {
        var result: VehicleState? = null
        ObdResponseParser.parsePcmResponse(
            byteArrayOf(0x02, 0x62, 0x03, 0xEC.toByte()),
            blank
        ) { result = it }
        assertNull(result)
    }

    @Test
    fun `PCM - non-0x62 response ignored`() {
        var result: VehicleState? = null
        ObdResponseParser.parsePcmResponse(
            byteArrayOf(0x05, 0x7F, 0x03, 0xEC.toByte(), 0x00, 0x00),
            blank
        ) { result = it }
        assertNull(result)
    }

    // ── BCM Responses (0x72E) ───────────────────────────────────────────────

    @Test
    fun `BCM - odometer sub-65K`() {
        // DID 0xDD01: 3-byte = (B4 << 16) | (B5 << 8) | B6
        // 50,000 km = 0x00C350
        var result: VehicleState? = null
        ObdResponseParser.parseBcmResponse(
            makeResponse(0xDD, 0x01, 0x00, 0xC3, 0x50),
            blank
        ) { result = it }
        assertNotNull(result)
        assertEquals(50000L, result!!.odometerKm)
    }

    @Test
    fun `BCM - odometer above 65K`() {
        // Real car: 67,500 km = 0x0107AC → B4=0x01, B5=0x07, B6=0xAC
        var result: VehicleState? = null
        ObdResponseParser.parseBcmResponse(
            makeResponse(0xDD, 0x01, 0x01, 0x07, 0xAC.toByte().toInt()),
            blank
        ) { result = it }
        assertNotNull(result)
        assertEquals(67500L, result!!.odometerKm)
    }

    @Test
    fun `BCM - battery SOC`() {
        // DID 0x4028: B4 as percent
        var result: VehicleState? = null
        ObdResponseParser.parseBcmResponse(
            makeResponse(0x40, 0x28, 85),
            blank
        ) { result = it }
        assertNotNull(result)
        assertEquals(85.0, result!!.batterySoc, 0.1)
    }

    @Test
    fun `BCM - battery temp`() {
        // DID 0x4029: B4 - 40 °C
        // 65 - 40 = 25°C
        var result: VehicleState? = null
        ObdResponseParser.parseBcmResponse(
            makeResponse(0x40, 0x29, 65),
            blank
        ) { result = it }
        assertNotNull(result)
        assertEquals(25.0, result!!.batteryTempC, 0.1)
    }

    @Test
    fun `BCM - cabin temp`() {
        // DID 0xDD04: B4 − 40 °C (Ford service-tool documentation; #830). The old A × 10/9 − 45 read 55 °C here.
        var result: VehicleState? = null
        ObdResponseParser.parseBcmResponse(
            makeResponse(0xDD, 0x04, 90),
            blank
        ) { result = it }
        assertNotNull(result)
        assertEquals(50.0, result!!.cabinTempC, 1e-9)
    }

    @Test
    fun `BCM - cabin temp byte 0 is minus 40`() {
        var result: VehicleState? = null
        ObdResponseParser.parseBcmResponse(makeResponse(0xDD, 0x04, 0), blank) { result = it }
        assertEquals(-40.0, result!!.cabinTempC, 1e-9)
    }

    @Test
    fun `BCM - TPMS LF pressure`() {
        // DID 0x2813: PSI = (B4*256 + B5) / 20 (Ford service-tool documentation; #525)
        // B4=0x02, B5=0xBB (699) -> 699 / 20 = 34.95 PSI. The old ((raw / 3) + 22 / 3) × 0.145 read 34.85.
        var result: VehicleState? = null
        ObdResponseParser.parseBcmResponse(
            makeResponse(0x28, 0x13, 0x02, 0xBB),
            blank
        ) { result = it }
        assertNotNull(result)
        assertEquals(34.95, result!!.tirePressLF, 1e-9)
    }

    @Test fun `a last-sensor report updates only temperature at its matched wheel`() {
        // #525. Deliberately different pressures. The reported 29.95 psi must never replace 35.0 psi.
        val mapped = blank.copy(isConnected = true, tpmsSensorIdLF = 1, tpmsSensorIdRF = 2,
            tpmsSensorIdRR = 3, tpmsSensorIdLR = 4)
        for ((index, corner) in listOf("LF", "RF", "RR", "LR").withIndex()) {
            val pressure = "tirePress$corner"
            val temp = "tireTemp$corner"
            var live = mapped
            ObdResponseParser.parseBcmResponseAt(makeResponse(0x28, 0x13 + index, 0x02, 0xBC), live, 1_000L) {
                live = ObdMerge.merge(live, it)
            }
            val before = live
            val report = make280BPayload(index + 1L, 40, pressHi = 0x02, pressLo = 0x57)
            ObdResponseParser.parseBcmReassembledAt(report, live, 61_001L) { live = ObdMerge.merge(live, it) }
            assertEquals(35.0, listOf(live.tirePressLF, live.tirePressRF, live.tirePressRR, live.tirePressLR)[index], 0.0)
            assertEquals(0.0, listOf(live.tireTempLF, live.tireTempRF, live.tireTempRR, live.tireTempLR)[index], 0.0)
            assertEquals(before.fieldLastUpdateMs + (temp to 61_001L), live.fieldLastUpdateMs)
            assertEquals(before.decodeSeq, live.decodeSeq - temp)
            assertEquals(1_000L, live.tpmsLastUpdate)
            assertTrue(PointGap.tyreCurrent(before, pressure, 61_000L))
            assertFalse(PointGap.tyreCurrent(live, pressure, 61_001L))
            assertTrue(PointGap.tyreCurrent(live, temp, 61_001L))
        }
    }

    @Test fun `identical last-sensor pressure never extends a wheel receipt or the footer`() {
        var live = stateWithSensorIds
        ObdResponseParser.parseBcmResponseAt(makeResponse(0x28, 0x13, 2, 0xBB), live, 100L) {
            live = ObdMerge.merge(live, it)
        }
        val before = live
        ObdResponseParser.parseBcmReassembledAt(make280BPayload(sensorLF, 65), live, 200L) {
            live = ObdMerge.merge(live, it)
        }
        assertEquals(34.95, live.tirePressLF, 0.0)
        assertEquals(25.0, live.tireTempLF, 0.0)
        assertEquals(before.decodeSeq, live.decodeSeq - "tireTempLF")
        assertEquals(100L, live.tpmsLastUpdate)
        assertEquals(100L, live.fieldLastUpdateMs["tirePressLF"])
    }

    @Test
    fun `BCM - TPMS RF pressure`() {
        var result: VehicleState? = null
        ObdResponseParser.parseBcmResponse(
            makeResponse(0x28, 0x14, 0x02, 0xBB),
            blank
        ) { result = it }
        assertNotNull(result)
        assertTrue(result!!.tirePressRF > 30.0)
    }

    @Test
    fun `BCM - TPMS LR pressure`() {
        var result: VehicleState? = null
        ObdResponseParser.parseBcmResponse(
            makeResponse(0x28, 0x16, 0x02, 0xBB),
            blank
        ) { result = it }
        assertNotNull(result)
        assertTrue(result!!.tirePressLR > 30.0)
    }

    @Test
    fun `BCM - TPMS RR pressure`() {
        var result: VehicleState? = null
        ObdResponseParser.parseBcmResponse(
            makeResponse(0x28, 0x15, 0x02, 0xBB),
            blank
        ) { result = it }
        assertNotNull(result)
        assertTrue(result!!.tirePressRR > 30.0)
    }

    @Test
    fun `BCM - TPMS out of range ignored`() {
        // PSI < 5 or > 70 should be ignored
        // B4=0x00, B5=0x01 -> 1 / 20 = 0.05 PSI -> rejected
        var result: VehicleState? = null
        ObdResponseParser.parseBcmResponse(
            makeResponse(0x28, 0x13, 0x00, 0x01),
            blank
        ) { result = it }
        assertNull(result)
    }

    @Test
    fun `BCM - short response ignored`() {
        var result: VehicleState? = null
        ObdResponseParser.parseBcmResponse(
            byteArrayOf(0x02, 0x62, 0xDD.toByte(), 0x01),
            blank
        ) { result = it }
        assertNull(result)
    }

    // ── AWD Responses (0x70B) ───────────────────────────────────────────────

    @Test
    fun `AWD - RDU temp`() {
        // DID 0x1E8A: B4 - 40 °C
        // 80 - 40 = 40°C
        var result: VehicleState? = null
        ObdResponseParser.parseAwdResponse(
            makeResponse(0x1E, 0x8A, 80),
            blank
        ) { result = it }
        assertNotNull(result)
        assertEquals(40.0, result!!.rduTempC, 0.1)
    }

    @Test
    fun `AWD - RDU enabled`() {
        // DID 0xEE0B: B4 == 0x01 -> enabled
        var result: VehicleState? = null
        ObdResponseParser.parseAwdResponse(
            makeResponse(0xEE, 0x0B, 0x01),
            blank
        ) { result = it }
        assertNotNull(result)
        assertTrue(result!!.rduEnabled!!)
    }

    @Test
    fun `AWD - RDU disabled`() {
        var result: VehicleState? = null
        ObdResponseParser.parseAwdResponse(
            makeResponse(0xEE, 0x0B, 0x00),
            blank
        ) { result = it }
        assertNotNull(result)
        assertFalse(result!!.rduEnabled!!)
    }

    @Test
    fun `AWD - short response ignored`() {
        var result: VehicleState? = null
        ObdResponseParser.parseAwdResponse(
            byteArrayOf(0x02, 0x62, 0x1E, 0x8A.toByte()),
            blank
        ) { result = it }
        assertNull(result)
    }

    // ── PSCM Responses (0x738) ──────────────────────────────────────────────

    @Test
    fun `PSCM - pull drift compensation enabled`() {
        // DID 0xFD07: B4 == 0x01 -> enabled
        var result: VehicleState? = null
        ObdResponseParser.parsePscmResponse(
            makeResponse(0xFD, 0x07, 0x01),
            blank
        ) { result = it }
        assertNotNull(result)
        assertTrue(result!!.pdcEnabled!!)
    }

    @Test
    fun `PSCM - pull drift compensation disabled`() {
        var result: VehicleState? = null
        ObdResponseParser.parsePscmResponse(
            makeResponse(0xFD, 0x07, 0x00),
            blank
        ) { result = it }
        assertNotNull(result)
        assertFalse(result!!.pdcEnabled!!)
    }

    // ── FENG Responses (0x72F) ──────────────────────────────────────────────

    @Test
    fun `FENG - fake engine noise enabled`() {
        // DID 0xEE03: B4 == 0x01 -> enabled
        var result: VehicleState? = null
        ObdResponseParser.parseFengResponse(
            makeResponse(0xEE, 0x03, 0x01),
            blank
        ) { result = it }
        assertNotNull(result)
        assertTrue(result!!.fengEnabled!!)
    }

    @Test
    fun `FENG - fake engine noise disabled`() {
        var result: VehicleState? = null
        ObdResponseParser.parseFengResponse(
            makeResponse(0xEE, 0x03, 0x00),
            blank
        ) { result = it }
        assertNotNull(result)
        assertFalse(result!!.fengEnabled!!)
    }

    // ── RSProt Responses (0x739) ────────────────────────────────────────────

    @Test
    fun `RSProt - launch control armed`() {
        var result: VehicleState? = null
        ObdResponseParser.parseRsprotResponse(
            makeResponse(0xDE, 0x00, 0x01),
            blank,
            onObdUpdate = { result = it }
        )
        assertNotNull(result)
        assertTrue(result!!.lcArmed!!)
    }

    @Test
    fun `RSProt - launch control RPM target`() {
        // DID 0xDE01: (B4 << 8) | B5
        // 4500 RPM = 0x1194 -> B4=0x11, B5=0x94
        var result: VehicleState? = null
        ObdResponseParser.parseRsprotResponse(
            makeResponse(0xDE, 0x01, 0x11, 0x94),
            blank,
            onObdUpdate = { result = it }
        )
        assertNotNull(result)
        assertEquals(4500, result!!.lcRpmTarget)
    }

    @Test
    fun `RSProt - auto start-stop enabled`() {
        var result: VehicleState? = null
        ObdResponseParser.parseRsprotResponse(
            makeResponse(0xDE, 0x02, 0x01),
            blank,
            onObdUpdate = { result = it }
        )
        assertNotNull(result)
        assertTrue(result!!.assEnabled!!)
    }

    // ── BCM Reassembled (0x280B multi-frame TPMS) ─────────────────────────────

    /**
     * Build a reassembled ISO-TP payload for DID 0x280B.
     * Layout: {0x62} {DID hi} {DID lo} {ID0..ID3} {press_hi} {press_lo} {temp} {status} {checksum}
     * Total 12 bytes. The checksum byte is present, its algorithm is unverified.
     */
    private fun make280BPayload(
        sensorId: Long,
        tempRaw: Int,
        status: Int = 0x06,
        pressHi: Int = 0x02,
        pressLo: Int = 0xBB
    ): ByteArray = byteArrayOf(
        0x62, 0x28, 0x0B,
        (sensorId shr 24 and 0xFF).toByte(),
        (sensorId shr 16 and 0xFF).toByte(),
        (sensorId shr 8  and 0xFF).toByte(),
        (sensorId         and 0xFF).toByte(),
        pressHi.toByte(), pressLo.toByte(),
        tempRaw.toByte(),
        status.toByte(), 0x5A // synthetic checksum byte
    )

    private val sensorLF = 0x11223344L
    private val stateWithSensorIds = blank.copy(tpmsSensorIdLF = sensorLF)

    @Test
    fun `BCM reassembled - 0x280B valid temp updates tireTempLF`() {
        // tempRaw=0x3B (59) → 59−40 = 19°C (matches Adam's log in #130)
        var result: VehicleState? = null
        ObdResponseParser.parseBcmReassembled(
            make280BPayload(sensorId = sensorLF, tempRaw = 0x3B),
            stateWithSensorIds
        ) { result = it }
        assertNotNull(result)
        assertEquals(19.0, result!!.tireTempLF, 0.01)
    }

    @Test
    fun `BCM reassembled - 0x280B tempRaw 0x00 discarded as uninitialized`() {
        // Raw 0x00 = sensor still initializing; must NOT store −40°C (#130)
        var result: VehicleState? = null
        ObdResponseParser.parseBcmReassembled(
            make280BPayload(sensorId = sensorLF, tempRaw = 0x00),
            stateWithSensorIds
        ) { result = it }
        assertNull(result)
    }

    @Test
    fun `BCM reassembled - 0x280B stale status discarded`() {
        // status < 6 fails the compatibility filter
        var result: VehicleState? = null
        ObdResponseParser.parseBcmReassembled(
            make280BPayload(sensorId = sensorLF, tempRaw = 0x3B, status = 0x03),
            stateWithSensorIds
        ) { result = it }
        assertNull(result)
    }

    @Test
    fun `BCM reassembled - 0x280B unknown sensor ID ignored`() {
        var result: VehicleState? = null
        ObdResponseParser.parseBcmReassembled(
            make280BPayload(sensorId = 0xDEADBEEF, tempRaw = 0x3B),
            stateWithSensorIds
        ) { result = it }
        assertNull(result)
    }

    @Test
    fun `BCM reassembled - 0x280B short payload ignored`() {
        var result: VehicleState? = null
        ObdResponseParser.parseBcmReassembled(
            byteArrayOf(0x62, 0x28, 0x0B, 0x00, 0x00),
            stateWithSensorIds
        ) { result = it }
        assertNull(result)
    }

    // ── PCM: Spark Advance (DID 0x116B) ─────────────────────────────────────

    /**
     * #205 — spark advance 0x116B: signed 16-bit / 4 = degrees. Raw payloads from the 2026-10-28 drives; the old
     * high-byte-only decode gave 0.00 for every positive reply and 63.75 for −5.5. Nearby (non-simultaneous) F40E
     * timing samples read 14.5 / 33.5° next to the 14.75 / 33.25 here — corroboration, not calibration.
     */
    @Test
    fun `PCM - spark advance from real payloads, negative kept`() {
        fun spark(hi: Int, lo: Int): Double {
            var r: VehicleState? = null
            ObdResponseParser.parsePcmResponse(makeResponse(0x11, 0x6B, hi, lo), blank) { r = it }
            assertTrue(r!!.fieldLastUpdateMs.containsKey("sparkAdvance"))
            return r!!.sparkAdvance
        }
        assertEquals(14.75, spark(0x00, 0x3B), 0.001)
        assertEquals(33.25, spark(0x00, 0x85), 0.001)
        assertEquals(-5.5, spark(0xFF, 0xEA), 0.001)
        assertEquals(-1.0, spark(0xFF, 0xFC), 0.001)    // a valid −1°, not "unavailable"
    }

    // ── BCM: Battery Charging Voltage Desired (DID 0x411D) ──────────────────

    @Test
    fun `BCM - battery charging voltage desired`() {
        // DID 0x411D: B4 * 0.1 V
        // B4 = 143 -> 143 * 0.1 = 14.3 V
        var result: VehicleState? = null
        ObdResponseParser.parseBcmResponse(
            makeResponse(0x41, 0x1D, 143),
            blank
        ) { result = it }
        assertNotNull(result)
        assertEquals(14.3, result!!.batteryChargingVoltageDesired, 0.01)
    }

    // ── BCM: Battery Current (DID 0x4090) ───────────────────────────────────

    @Test
    fun `BCM - battery current idle`() {
        // DID 0x4090: ((A*256+B)/16) - 512 amps (Ford service-tool documentation; #830; the old offset was −511.7)
        // A=0x20, B=0x00 -> (8192/16) - 512 = 0 A
        var result: VehicleState? = null
        ObdResponseParser.parseBcmResponse(
            makeResponse(0x40, 0x90, 0x20, 0x00),
            blank
        ) { result = it }
        assertNotNull(result)
        assertEquals(0.0, result!!.batteryCurrentA, 1e-9)
    }

    @Test
    fun `BCM - battery current charging`() {
        // A=0x21, B=0x00 -> (8448/16) - 512 = 16 A
        var result: VehicleState? = null
        ObdResponseParser.parseBcmResponse(
            makeResponse(0x40, 0x90, 0x21, 0x00),
            blank
        ) { result = it }
        assertNotNull(result)
        assertEquals(16.0, result!!.batteryCurrentA, 1e-9)
    }

    @Test
    fun `BCM - battery current discharging`() {
        // A=0x1F, B=0x00 -> (7936/16) - 512 = -16 A
        var result: VehicleState? = null
        ObdResponseParser.parseBcmResponse(
            makeResponse(0x40, 0x90, 0x1F, 0x00),
            blank
        ) { result = it }
        assertNotNull(result)
        assertEquals(-16.0, result!!.batteryCurrentA, 1e-9)
    }

    // ── PCM: Fuel Trims via Ford fast-path 22F4xx (DIDs 0xF406 / 0xF407) ───

    @Test
    fun `PCM - short fuel trim zero`() {
        // DID 0xF406: A * 100/128 - 100
        // A=128 -> 128 * 100/128 - 100 = 0% (perfect trim)
        var result: VehicleState? = null
        ObdResponseParser.parsePcmResponse(
            makeResponse(0xF4, 0x06, 128),
            blank
        ) { result = it }
        assertNotNull(result)
        assertEquals(0.0, result!!.shortFuelTrim, 0.01)
    }

    @Test
    fun `PCM - short fuel trim lean correction`() {
        // A=192 -> 192 * 100/128 - 100 = 50% (adding fuel)
        var result: VehicleState? = null
        ObdResponseParser.parsePcmResponse(
            makeResponse(0xF4, 0x06, 192),
            blank
        ) { result = it }
        assertNotNull(result)
        assertEquals(50.0, result!!.shortFuelTrim, 0.01)
    }

    @Test
    fun `PCM - long fuel trim rich correction`() {
        // DID 0xF407: same formula
        // A=64 -> 64 * 100/128 - 100 = -50% (pulling fuel)
        var result: VehicleState? = null
        ObdResponseParser.parsePcmResponse(
            makeResponse(0xF4, 0x07, 64),
            blank
        ) { result = it }
        assertNotNull(result)
        assertEquals(-50.0, result!!.longFuelTrim, 0.01)
    }

    // ── AWD: Per-clutch hydraulic actuators (0x1E9E/9F current, 0x1ED1/D2 pressure) ─

    @Test
    fun `AWD - left clutch actuator current positive`() {
        // DID 0x1E9E: ((signed(A)*256)+B)/128 amps
        // A=0x00, B=0x80 -> (0 + 128)/128 = 1.0 A
        var result: VehicleState? = null
        ObdResponseParser.parseAwdResponse(
            makeResponse(0x1E, 0x9E, 0x00, 0x80),
            blank
        ) { result = it }
        assertNotNull(result)
        assertEquals(1.0, result!!.awdClutchCurL, 0.01)
    }

    @Test
    fun `AWD - left clutch actuator current negative`() {
        // A=0xFF (signed -1), B=0x80 -> ((-1*256)+128)/128 = -128/128 = -1.0 A
        var result: VehicleState? = null
        ObdResponseParser.parseAwdResponse(
            makeResponse(0x1E, 0x9E, 0xFF, 0x80),
            blank
        ) { result = it }
        assertNotNull(result)
        assertEquals(-1.0, result!!.awdClutchCurL, 0.01)
    }

    @Test
    fun `AWD - right clutch actuator current`() {
        // DID 0x1E9F: same formula
        // A=0x01, B=0x00 -> (256 + 0)/128 = 2.0 A
        var result: VehicleState? = null
        ObdResponseParser.parseAwdResponse(
            makeResponse(0x1E, 0x9F, 0x01, 0x00),
            blank
        ) { result = it }
        assertNotNull(result)
        assertEquals(2.0, result!!.awdClutchCurR, 0.01)
    }

    @Test
    fun `AWD - left clutch pressure`() {
        // DID 0x1ED1: ((signed(A)*256)+B)*2 mBar
        // A=0x01, B=0xF4 -> ((1*256) + 244) * 2 = 1000 mBar
        var result: VehicleState? = null
        ObdResponseParser.parseAwdResponse(
            makeResponse(0x1E, 0xD1, 0x01, 0xF4),
            blank
        ) { result = it }
        assertNotNull(result)
        assertEquals(1000.0, result!!.awdClutchPressureL, 0.1)
    }

    @Test
    fun `AWD - right clutch pressure`() {
        // DID 0x1ED2: same formula
        // A=0x02, B=0x00 -> (512 + 0) * 2 = 1024 mBar
        var result: VehicleState? = null
        ObdResponseParser.parseAwdResponse(
            makeResponse(0x1E, 0xD2, 0x02, 0x00),
            blank
        ) { result = it }
        assertNotNull(result)
        assertEquals(1024.0, result!!.awdClutchPressureR, 0.1)
    }

    @Test
    fun `BCM multi-frame 0x280B - a pressure outside the single-frame bounds is no reading`() {
        // 62 280B, sensor ID 00 00 00 01, pressure, temperature raw 60 (20 °C), status 6
        fun report(raw: Int) = byteArrayOf(0x62, 0x28, 0x0B, 0, 0, 0, 1, (raw shr 8).toByte(), raw.toByte(), 60, 6, 0x5A)
        val mapped = blank.copy(tpmsSensorIdLF = 1)
        var result: VehicleState? = null
        ObdResponseParser.parseBcmReassembled(report(700), mapped) { result = it }       // 35.0 psi
        assertEquals(20.0, result!!.tireTempLF, 0.0)
        assertEquals(-1.0, result!!.tirePressLF, 0.0)
        result = null
        ObdResponseParser.parseBcmReassembled(report(4000), mapped) { result = it }      // 200 psi: was stored
        assertNull(result)
        ObdResponseParser.parseBcmReassembled(report(20), mapped) { result = it }        // 1 psi
        assertNull(result)
    }

    @Test fun `only a uniquely mapped sensor can supply a tyre temperature`() {
        for (id in listOf(0L, 0xFFFFFFFFL, 0x12345678L)) {
            val vs = blank.copy(tpmsSensorIdLF = id, tpmsSensorIdLR = if (id == 0x12345678L) id else -1L)
            ObdResponseParser.parseBcmReassembled(make280BPayload(id, 40), vs) {
                fail("masked, unprogrammed or ambiguous sensor supplied a reading")
            }
        }
    }

    @Test fun `tyre values require the observed BCM widths with padding outside the declared data`() {
        // The four pressure DIDs carry a two-byte value. The last-sensor DID carries nine bytes after the DID.
        for (n in listOf(4, 6, 7)) {
            ObdResponseParser.parseBcmResponse(byteArrayOf(n.toByte(), 0x62, 0x28, 0x13, 2, 0x44, 0, 0), blank) {
                fail("unexpected pressure data length")
            }
        }
        val payload = make280BPayload(sensorLF, 40)
        for (n in listOf(10, 11, 13)) {
            ObdResponseParser.parseBcmReassembled(payload.copyOf(n), stateWithSensorIds) {
                fail("unexpected 0x280B length")
            }
        }
    }

    @Test fun `an unrelated queued reply cannot undo a newer sensor mapping`() {
        val old = stateWithSensorIds
        var changed = old
        ObdResponseParser.parseBcmResponseAt(byteArrayOf(7, 0x62, 0x28, 0x0F, 0, 0, 0, 2), old, 100L) {
            changed = ObdMerge.merge(old, it)
        }
        assertEquals(2L, changed.tpmsSensorIdLF)
        ObdResponseParser.parseBcmResponseAt(byteArrayOf(4, 0x62, 0x40, 0x28, 45), old, 101L) {
            changed = ObdMerge.merge(changed, it)
        }
        assertEquals(2L, changed.tpmsSensorIdLF)
    }

    @Test fun `tyre recorder accepts only connected positive receipt times in the last minute`() {
        val tag = "tirePressLR"
        fun current(t: Long, connected: Boolean = true, now: Long = 100_000L) =
            PointGap.tyreCurrent(VehicleState(isConnected = connected).markFresh(tag, now = t), tag, now)
        assertTrue(current(40_000L))
        assertFalse(current(39_999L))
        assertFalse(current(100_001L))
        assertFalse(current(99_000L, connected = false))
        assertFalse(current(0L, now = 10_000L))
    }

    @Test fun throttleAnglesRequireOneUnsignedWordInTheCatalogueRange() {
        for (did in listOf(0x093C, 0x091A)) {
            for (payload in listOf(listOf(0), listOf(0, 0, 1), listOf(0xC8, 1), listOf(0xFF, 0xFF))) {
                val bytes = listOf(3 + payload.size, 0x62, did shr 8, did and 255) + payload
                var count = 0
                ObdResponseParser.parsePcmResponse(ByteArray(bytes.size) { bytes[it].toByte() }, blank) { count++ }
                assertEquals(0, count)
            }
            for (raw in listOf(0, 51200)) {
                val data = byteArrayOf(5, 0x62, (did shr 8).toByte(), did.toByte(), (raw shr 8).toByte(), raw.toByte(), 9, 9)
                var value: Double? = null
                ObdResponseParser.parsePcmResponse(data, blank) { value = if (did == 0x093C) it.etcAngleActual else it.etcAngleDesired }
                assertEquals(raw / 512.0, requireNotNull(value), 0.0)
            }
        }
    }
}
