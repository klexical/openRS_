package com.openrs.dash

import com.openrs.dash.data.DriveMode
import com.openrs.dash.data.EscStatus
import com.openrs.dash.data.SessionMarks
import com.openrs.dash.data.VehicleState
import com.openrs.dash.ui.densityAltitudeFt
import org.junit.Assert.*
import org.junit.Test

class VehicleStateTest {
    @Test fun `density altitude uses the shared temperature window and current connected barometer`() {
        val now = 70_000L
        val vs = VehicleState(isConnected = true, barometricPressure = 97.0, ambientTempC = 21.0)
            .markFresh("rpm", now = now)
        fun sample(age: Long) = vs.markFresh("ambientTempC", now = now - age)
        assertNotNull(sample(4_000).densityAltitudeFt(now))
        assertNull(sample(60_001).densityAltitudeFt(now))
        assertNull(sample(-1).densityAltitudeFt(now))
        assertNull(sample(0).copy(isConnected = false).densityAltitudeFt(now))
        assertNull(sample(0).densityAltitudeFt(now + 2_001))
    }


    @Test
    fun `stamped CAN boost reads as gauge kPa and converts to PSI`() {
        val state = VehicleState(isConnected = true, boostKpa = 200.0).markFresh("boostKpa", now = 1_000L)
        val r = com.openrs.dash.data.BoostRule.read(state, 1_000L)
        assertEquals(98.675, r.gaugeKpa!!, 1e-6)
        assertEquals(14.3, r.psi!!, 0.1)
    }

    @Test
    fun `unstamped default boost is not a reading`() {
        assertEquals(com.openrs.dash.data.BoostReading.NONE, com.openrs.dash.data.BoostRule.read(VehicleState(boostKpa = 80.0), 0L))
    }

    @Test
    fun `speed MPH conversion`() {
        val state = VehicleState(speedKph = 100.0)
        assertEquals(62.1, state.speedMph, 0.1)
    }

    @Test
    fun `combined G calculation`() {
        val state = VehicleState(lateralG = 0.6, longitudinalG = 0.8)
        assertNull(state.combinedG)
        assertEquals(1.0, checkNotNull(state.withPeaksUpdated().combinedG), 0.01)
        val first = state.withPeaksUpdated(0x180, 10L, 10L)
        assertNull(first.withPeaksUpdated(0x160, 11L, 2_000_000_011L).combinedG)
        assertEquals(1.0, checkNotNull(first.withPeaksUpdated(0x160, 11L, 2_000_000_010L).combinedG), 0.01)
    }

    @Test
    fun `gear display maps correctly`() {
        assertEquals("N", VehicleState(gear = 0).gearDisplay)
        assertEquals("1", VehicleState(gear = 1).gearDisplay)
        assertEquals("6", VehicleState(gear = 6).gearDisplay)
        assertEquals("R", VehicleState(gear = 7).gearDisplay)
    }

    @Test
    fun `derived gear returns N when stationary`() {
        val state = VehicleState(speedKph = 0.0, rpm = 800.0)
        assertEquals(0, state.derivedGear)
    }

    @Test
    fun `derived gear returns R when reverse engaged`() {
        val state = VehicleState(speedKph = 10.0, rpm = 1500.0, reverseStatus = true)
        assertEquals(7, state.derivedGear)
    }

    @Test
    fun `ready to race requires all temps`() {
        val cold = VehicleState(oilTempC = 40.0, rduTempC = 10.0, ptuTempC = 30.0)
        assertFalse(cold.isReadyToRace)

        val warm = VehicleState(oilTempC = 80.0, rduTempC = 30.0, ptuTempC = 60.0)
        assertTrue(warm.isReadyToRace)
    }

    @Test
    fun `rtrStatus returns null when ready (all temps above thresholds)`() {
        val warm = VehicleState(oilTempC = 85.0, coolantTempC = 90.0, rduTempC = 35.0, ptuTempC = 45.0)
        assertNull(warm.rtrStatus)
        assertTrue(warm.isReadyToRace)
    }

    @Test
    fun `rtrStatus returns description when warming up`() {
        val cold = VehicleState(oilTempC = 40.0, coolantTempC = 50.0, rduTempC = 10.0, ptuTempC = 20.0)
        assertNotNull(cold.rtrStatus)
        assertTrue(cold.rtrStatus!!.contains("Oil"))
        assertTrue(cold.rtrStatus!!.contains("Coolant"))
        assertFalse(cold.isReadyToRace)
    }

    @Test
    fun `rtrStatus ignores sentinel values (not yet received)`() {
        val fresh = VehicleState(oilTempC = -99.0, coolantTempC = -99.0, rduTempC = -99.0, ptuTempC = -99.0)
        assertNull(fresh.rtrStatus)
        assertTrue(fresh.isReadyToRace)
    }

    @Test
    fun `peak tracking updates higher values`() {
        val state = VehicleState(rpm = 6000.0, speedKph = 180.0, session = SessionMarks(peakRpm = 5000.0, peakSpeedKph = 150.0))
        val updated = state.withPeaksUpdated()
        assertEquals(6000.0, updated.session.peakRpm, 0.1)
        assertEquals(180.0, updated.session.peakSpeedKph, 0.1)
    }

    @Test
    fun `peak tracking does not lower peaks`() {
        val state = VehicleState(rpm = 3000.0, speedKph = 80.0, session = SessionMarks(peakRpm = 7000.0, peakSpeedKph = 200.0))
        val updated = state.withPeaksUpdated()
        assertEquals(7000.0, updated.session.peakRpm, 0.01)
        assertEquals(200.0, updated.session.peakSpeedKph, 0.01)
    }

    @Test
    fun `peak reset clears all peaks`() {
        val state = VehicleState(session = SessionMarks(peakRpm = 7000.0, peakSpeedKph = 250.0, peakLateralG = 1.2, peakLongitudinalG = 0.9))
        val reset = state.withPeaksReset()
        assertEquals(0.0, reset.session.peakRpm, 0.01)
        assertEquals(0.0, reset.session.peakSpeedKph, 0.01)
        assertEquals(0.0, reset.session.peakLateralG, 0.01)
        assertEquals(0.0, reset.session.peakLongitudinalG, 0.01)
    }

    @Test
    fun `TPMS data detection`() {
        val noData = VehicleState(tirePressLF = -1.0)
        assertFalse(noData.hasTpmsData)

        val hasData = VehicleState(tirePressLF = 35.0, tirePressRF = 35.0, tirePressLR = 35.0, tirePressRR = 35.0)
        assertTrue(hasData.hasTpmsData)
        assertFalse(hasData.anyTireLow())
    }

    @Test
    fun `low tire pressure detection`() {
        val lowTire = VehicleState(tirePressLF = 25.0, tirePressRF = 35.0, tirePressLR = 35.0, tirePressRR = 35.0)
        assertTrue(lowTire.anyTireLow())
    }

    @Test
    fun `flat tire (0 PSI) is flagged as low`() {
        // 0.0 PSI = flat tire → should trigger low-pressure warning
        val flatTire = VehicleState(tirePressLF = 0.0, tirePressRF = 35.0, tirePressLR = 35.0, tirePressRR = 35.0)
        assertTrue(flatTire.anyTireLow())
    }

    @Test
    fun `sentinel tire pressure not flagged as low`() {
        val sentinel = VehicleState(tirePressLF = -1.0, tirePressRF = -1.0, tirePressLR = -1.0, tirePressRR = -1.0)
        assertFalse(sentinel.anyTireLow())
    }

    @Test
    fun `tire pressure spread calculation`() {
        val state = VehicleState(tirePressLF = 32.0, tirePressRF = 35.0, tirePressLR = 33.0, tirePressRR = 34.0)
        assertEquals(3.0, state.maxTirePressSpread, 0.01)
    }

    @Test
    fun `tire pressure spread with sentinel values`() {
        val state = VehicleState(tirePressLF = 32.0, tirePressRF = -1.0, tirePressLR = 33.0, tirePressRR = -1.0)
        assertEquals(1.0, state.maxTirePressSpread, 0.01)
    }

    @Test
    fun `tire pressure spread with single valid returns zero`() {
        val state = VehicleState(tirePressLF = 32.0, tirePressRF = -1.0, tirePressLR = -1.0, tirePressRR = -1.0)
        assertEquals(0.0, state.maxTirePressSpread, 0.01)
    }

    @Test
    fun `TIP PSI conversion`() {
        val state = VehicleState(tipActualKpa = 200.0)
        assertTrue(state.tipActualPsi > 0)
    }

    @Test
    fun `fuel rail PSI conversion`() {
        val state = VehicleState(fuelRailPressure = 5000.0)
        assertTrue(state.fuelRailPsi > 0)
        assertEquals(5000.0 * 0.14503773, state.fuelRailPsi, 0.1)
    }

    @Test
    fun `drive mode enum mapping`() {
        assertEquals(DriveMode.NORMAL, DriveMode.fromInt(0))
        assertEquals(DriveMode.SPORT, DriveMode.fromInt(1))
        assertEquals(DriveMode.DRIFT, DriveMode.fromInt(2))
        assertEquals(DriveMode.UNKNOWN, DriveMode.fromInt(99))
    }

    @Test
    fun `drive mode fromInt(3) returns UNKNOWN (Track resolved via CanDecoder)`() {
        // Track (3) is NOT in the DBC DriveMode VAL_ 432; it's resolved by CanDecoder
        // combining 0x1B0 nibble=1 with 0x420 byte7 bit0=1. fromInt only maps DBC values.
        assertEquals(DriveMode.UNKNOWN, DriveMode.fromInt(3))
    }

    @Test
    fun `ESC status enum mapping`() {
        // CAN 0x1C0 byte1 bits[5:4]: 0=On, 1=Off (long press), 2=Sport (short press)
        assertEquals(EscStatus.ON, EscStatus.fromInt(0))
        assertEquals(EscStatus.OFF, EscStatus.fromInt(1))
        assertEquals(EscStatus.PARTIAL, EscStatus.fromInt(2))
        assertEquals(EscStatus.UNKNOWN, EscStatus.fromInt(99))
    }

    // ── rc.5: freshness-stamp merge (OBD → live state) ──────────────────────

    @Test
    fun `mergeStamps keeps the newer stamp per tag`() {
        val current  = mapOf("tipActualKpa" to 2_000L, "oilLifePct" to 5_000L)
        val incoming = mapOf("tipActualKpa" to 3_000L, "oilLifePct" to 1_000L)
        val merged = VehicleState.mergeStamps(current, incoming)
        assertEquals(3_000L, merged["tipActualKpa"])
        assertEquals(5_000L, merged["oilLifePct"])   // older snapshot copy must not roll back
    }

    @Test
    fun `mergeStamps keeps tags present on only one side`() {
        val merged = VehicleState.mergeStamps(mapOf("a" to 1L), mapOf("b" to 2L))
        assertEquals(mapOf("a" to 1L, "b" to 2L), merged)
    }

    @Test
    fun `mergeStamps with empty sides returns the other map`() {
        val m = mapOf("a" to 1L)
        assertEquals(m, VehicleState.mergeStamps(m, emptyMap()))
        assertEquals(m, VehicleState.mergeStamps(emptyMap(), m))
    }

    // ── rc.6: throttle fallback (0x076 absent on some RS PCMs) ───────────────

    @Test
    fun `throttleOrPedalPct uses pedal when 0x076 has never arrived`() {
        val noThrottleFrame = VehicleState(throttlePct = 0.0, throttleHasSource = false, accelPedalPct = 92.0)
        assertEquals(92.0, noThrottleFrame.throttleOrPedalPct, 0.0)
        val withThrottleFrame = VehicleState(throttlePct = 40.0, throttleHasSource = true, accelPedalPct = 92.0)
        assertEquals(40.0, withThrottleFrame.throttleOrPedalPct, 0.0)
    }

    // ── Session marks: what withPeaksUpdated / withPeaksReset do today (#199 keeps it exactly) ───────────────────

    @Test fun `temperature peaks ignore the -99 sentinel and keep the highest real reading`() {
        var s = VehicleState()
        s = s.copy(oilTempC = -99.0, coolantTempC = -99.0, rduTempC = -99.0, ptuTempC = -99.0, chargeAirTempC = -99.0).withPeaksUpdated()
        assertEquals(listOf(-99.0, -99.0, -99.0, -99.0, -99.0),
            listOf(s.session.peakOilTempC, s.session.peakCoolantTempC, s.session.peakRduTempC, s.session.peakPtuTempC, s.session.peakChargeAirTempC))
        s = s.copy(oilTempC = 90.0, coolantTempC = 85.0, rduTempC = 40.0, ptuTempC = 50.0, chargeAirTempC = 30.0).withPeaksUpdated()
        s = s.copy(oilTempC = 80.0, coolantTempC = -99.0, rduTempC = 45.0, ptuTempC = -99.0, chargeAirTempC = 25.0).withPeaksUpdated()
        assertEquals(listOf(90.0, 85.0, 45.0, 50.0, 30.0),
            listOf(s.session.peakOilTempC, s.session.peakCoolantTempC, s.session.peakRduTempC, s.session.peakPtuTempC, s.session.peakChargeAirTempC))
    }

    @Test fun `a temperature at -90 or below is not a reading - above it is`() {
        val s = VehicleState(oilTempC = -90.0, coolantTempC = -89.0).withPeaksUpdated()
        assertEquals(-99.0, s.session.peakOilTempC, 0.0)
        assertEquals(-89.0, s.session.peakCoolantTempC, 0.0)
    }

    @Test fun `G peaks track the magnitude in either direction`() {
        val s = VehicleState(lateralG = -1.1, longitudinalG = -0.8).withPeaksUpdated()
            .copy(lateralG = 0.5, longitudinalG = 0.3).withPeaksUpdated()
        assertEquals(1.1, s.session.peakLateralG, 1e-9)
        assertEquals(0.8, s.session.peakLongitudinalG, 1e-9)
    }

    @Test fun `tyre start pressures take the first valid reading per wheel and keep it`() {
        var s = VehicleState(tirePressLF = -1.0, tirePressRF = 0.0, tirePressLR = 33.0, tirePressRR = 34.0).withPeaksUpdated()
        assertEquals(listOf(-1.0, -1.0, 33.0, 34.0), listOf(s.session.tireStartLF, s.session.tireStartRF, s.session.tireStartLR, s.session.tireStartRR))
        s = s.copy(tirePressLF = 31.0, tirePressRF = 32.0, tirePressLR = 36.0, tirePressRR = 37.0).withPeaksUpdated()
        assertEquals(listOf(31.0, 32.0, 33.0, 34.0), listOf(s.session.tireStartLF, s.session.tireStartRF, s.session.tireStartLR, s.session.tireStartRR))
    }

    @Test fun `peak reset returns every mark to its not-yet value`() {
        val s = VehicleState(rpm = 6000.0, speedKph = 150.0, lateralG = 1.0, longitudinalG = 0.7, oilTempC = 110.0,
            coolantTempC = 95.0, rduTempC = 60.0, ptuTempC = 70.0, chargeAirTempC = 40.0, tirePressLF = 33.0, tirePressRF = 33.0,
            tirePressLR = 33.0, tirePressRR = 33.0).withPeaksUpdated().withPeaksReset()
        assertEquals(listOf(0.0, 0.0, 0.0, 0.0), listOf(s.session.peakRpm, s.session.peakSpeedKph, s.session.peakLateralG, s.session.peakLongitudinalG))
        assertEquals(listOf(-99.0, -99.0, -99.0, -99.0, -99.0),
            listOf(s.session.peakOilTempC, s.session.peakCoolantTempC, s.session.peakRduTempC, s.session.peakPtuTempC, s.session.peakChargeAirTempC))
        assertEquals(listOf(-1.0, -1.0, -1.0, -1.0), listOf(s.session.tireStartLF, s.session.tireStartRF, s.session.tireStartLR, s.session.tireStartRR))
        assertEquals("live readings untouched", 6000.0, s.rpm, 0.0)
    }

    @Test fun `a frame that moves no mark returns the same state - no copy on every CAN frame`() {
        val s = VehicleState(rpm = 3000.0, oilTempC = 90.0).withPeaksUpdated()
        assertSame(s, s.withPeaksUpdated())
        assertSame(s.session, s.session.updatedFrom(s))
        assertNotSame(s, s.copy(rpm = 3100.0).withPeaksUpdated())
    }
}
