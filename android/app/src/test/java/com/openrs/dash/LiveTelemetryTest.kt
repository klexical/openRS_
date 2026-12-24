package com.openrs.dash

import com.openrs.dash.can.CanDecoder
import com.openrs.dash.can.ObdResponseParser
import com.openrs.dash.service.sessionSnapshot
import com.openrs.dash.data.BoostSessionLog
import com.openrs.dash.data.BoostRule
import com.openrs.dash.data.BoostSource
import com.openrs.dash.data.BoostSession
import com.openrs.dash.data.EscStatus
import com.openrs.dash.data.FuelEconomy
import com.openrs.dash.data.KnockSessionLog
import com.openrs.dash.data.Lamps
import com.openrs.dash.data.LaunchControl
import com.openrs.dash.data.LiveTelemetry
import com.openrs.dash.data.ObdMerge
import com.openrs.dash.data.PointGap
import com.openrs.dash.data.PerformanceTimer
import com.openrs.dash.data.VehicleState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Live telemetry through its own interface (android/docs/adr/0001-live-telemetry-single-writer.md): the reset events
 * (new connection, user reset, peaks, demo replay / exit) and the feeds (a decoded CAN frame, an
 * OBD reply, the knock count, a finished performance run). Plain JVM, wall clock passed in.
 */
class LiveTelemetryTest {

    private var now = 1_000_000L
    private val thermalCalls = mutableListOf<String>()
    private val thermal = object : LiveTelemetry.Thermal {
        override fun newConnection() { thermalCalls += "newConnection" }
        override fun userReset() { thermalCalls += "userReset" }
    }
    private val lt = LiveTelemetry(wallClock = { now }, thermal = thermal)

    private fun wheel(did: Int, raw: Int, at: Long = now): VehicleState {
        var reply: VehicleState? = null
        ObdResponseParser.parseBcmResponseAt(
            byteArrayOf(5, 0x62, 0x28, did.toByte(), (raw shr 8).toByte(), raw.toByte()),
            lt.readings.value, at,
        ) { reply = it }
        return requireNotNull(reply)
    }

    @Test fun `last sensor alone cannot start pressure history or replace a newer wheel reply`() {
        lt.setLink(true, false)
        ObdResponseParser.parseBcmResponseAt(
            byteArrayOf(7, 0x62, 0x28, 0x0F, 0, 0, 0, 1), lt.readings.value, now,
        ) { lt.onObdReply(it) }
        val report = byteArrayOf(0x62, 0x28, 0x0B, 0, 0, 0, 1, 2, 87, 65, 6, 0)
        ObdResponseParser.parseBcmReassembledAt(report, lt.readings.value, now) { lt.onObdReply(it) }
        val first = lt.readings.value
        assertEquals(25.0, first.tireTempLF, 0.0)
        assertEquals(-1.0, first.tirePressLF, 0.0)
        assertEquals(0L, first.tpmsLastUpdate)
        assertFalse("tirePressLF" in first.fieldLastUpdateMs)
        assertEquals(-1.0, first.session.tireStartLF, 0.0)

        // Two decodes from one snapshot, both queued before the first merge.
        now += 1_000L
        val pressure = wheel(0x13, 700)
        now += 1_000L
        report[9] = 66
        ObdResponseParser.parseBcmReassembledAt(report, first, now) {
            lt.onObdReply(pressure)
            lt.onObdReply(it)
        }
        val updated = lt.readings.value
        assertEquals(35.0, updated.tirePressLF, 0.0)
        assertEquals(35.0, updated.session.tireStartLF, 0.0)
        assertEquals(now - 1_000L, updated.tpmsLastUpdate)
        assertEquals(26.0, updated.tireTempLF, 0.0)
    }

    @Test fun `the first pressure per wheel starts its delta without waiting for a CAN frame`() {
        lt.setLink(true, false)
        for ((index, did) in listOf(0x13, 0x14, 0x15, 0x16).withIndex()) {
            lt.onObdReply(wheel(did, 701 + index))
            lt.onObdReply(wheel(did, 750))
        }
        val marks = lt.readings.value.session
        assertEquals(listOf(35.05, 35.1, 35.15, 35.2),
            listOf(marks.tireStartLF, marks.tireStartRF, marks.tireStartRR, marks.tireStartLR))
        lt.newConnection(LiveTelemetry.Start.AUTOMATIC)
        assertEquals(marks.tireStartLF, lt.readings.value.session.tireStartLF, 0.0)
        assertEquals(-1.0, lt.readings.value.tirePressLF, 0.0)
    }

    @Test fun `held and queued tyre pressures cannot restart a cleared delta on unrelated traffic`() {
        lt.setLink(true, false)
        lt.onObdReply(wheel(0x13, 700))
        val pending = wheel(0x13, 720)
        lt.resetPeaks()
        lt.onObdReply(pending)
        lt.onCanFrame(0x090, 100.0) { it.copy(rpm = 2000.0) }
        assertEquals(-1.0, lt.readings.value.session.tireStartLF, 0.0)
        lt.onObdReply(wheel(0x13, 740, now - 60_001L))
        assertEquals(-1.0, lt.readings.value.session.tireStartLF, 0.0)
        lt.onObdReply(wheel(0x13, 760))
        assertEquals(38.0, lt.readings.value.session.tireStartLF, 0.0)
    }

    @Test fun `a delayed TIP reply cannot borrow RPM or barometer from later CAN traffic`() {
        lt.setLink(true, false)
        BoostSessionLog.reset(now - 1)
        try {
            fun frame(rpm: Double, baro: Double, at: Long) = lt.onCanFrame(0x090, 1.0) { old ->
                CanDecoder.stampFresh(0x090, old, old.copy(rpm = rpm, barometricPressure = baro, lastUpdate = at + 20), at)
            }
            fun reply() = lt.readings.value.copy(tipActualKpa = 150.0).markFresh(BoostRule.TIP_TAG, now = now)
            val withoutRpm = reply()
            now += 3000
            frame(2100.0, 97.0, now - 10)
            lt.onObdReply(withoutRpm)
            assertTrue(BoostSessionLog.samples.value.isEmpty())
            assertNull(BoostSession.peakKpa(BoostSource.TIP_033E))
            val at = now
            val withRpm = reply()
            now += 3000
            frame(4300.0, 92.0, now - 10)
            lt.onObdReply(withRpm)
            val sample = BoostSessionLog.samples.value.single()
            assertEquals(at, sample.tMs)
            assertEquals(2100.0, sample.rpm, 0.0)
            assertEquals(97.0, sample.baroKpa!!, 0.0)
            assertEquals(53.0, BoostSession.peakKpa(BoostSource.TIP_033E)!!, 0.0)
        } finally {
            BoostSessionLog.reset()
        }
    }

    private fun pressure(raw: Int, nanos: Long? = null, oilRaw: Int = 140): VehicleState {
        lt.onCanFrame(0x0F8, 1.0) { old ->
            val bytes = byteArrayOf(0, 66, 0, 0, 0, raw.toByte(), 16, oilRaw.toByte())
            CanDecoder.stampFresh(0x0F8, old, CanDecoder.decode(0x0F8, bytes, old)!!, now, nanos)
        }
        return lt.readings.value
    }

    @Test fun `isolated high boost stays live but cannot set session drive or snapshot peaks`() {
        lt.setLink(true, false)
        pressure(0)
        for ((before, raw, after) in listOf(Triple(23, 255, 3), Triple(15, 248, 3), Triple(6, 248, 15))) {
            now += before
            val vs = pressure(raw)
            assertEquals(raw.toDouble(), BoostSession.gauge(vs, now).gaugeKpa!!, 1e-6)
            assertEquals(raw + 101.325, vs.boostKpa, 1e-6)
            assertEquals(BoostSource.NONE, BoostSession.read(vs, now).source)
            assertNull("no DRIVE sparkline sample", BoostSession.read(vs, now).displayKpa)
            assertNull(BoostRule.nextDrivePeak(0.0, null, BoostSession.read(vs, now)))
            assertEquals(-1.0, vs.sessionSnapshot(1L, now)!!.boostKpa, 0.0)
            // The value held for performance timing and a polled reply cannot confirm a frame.
            assertNull(BoostSession.onState(vs, now + 1, canPeak = false).psi)
            assertEquals(0.0, BoostSession.peakKpa(BoostSource.CAN_0F8)!!, 1e-6)
            assertEquals(0.0, BoostSession.peakKpa(BoostSource.MANIFOLD)!!, 1e-6)
            now += after
            pressure(0)
        }
    }

    @Test fun `a second extreme source frame qualifies independently of oil and ordinary boost is immediate`() {
        lt.setLink(true, false)
        assertEquals(247.0, BoostSession.read(pressure(247), now).gaugeKpa!!, 1e-6)
        assertNull(BoostSession.read(pressure(248, 20), now).psi)
        assertNull(BoostSession.read(pressure(248, 20), now).psi)
        val next = pressure(255, 21, oilRaw = 254)
        assertEquals(255.0, BoostSession.read(next, now).gaugeKpa!!, 1e-6)
        assertEquals(255.0, BoostSession.peakKpa(BoostSource.MANIFOLD)!!, 1e-6)
        assertEquals(255.0, BoostSession.peakKpa(BoostSource.CAN_0F8)!!, 1e-6)
        assertEquals(-99.0, next.sessionSnapshot(1L, now)!!.oilTempC, 0.0)
        assertEquals(356.325, next.sessionSnapshot(1L, now)!!.boostKpa, 1e-6)
        assertEquals(0.0, BoostSession.read(pressure(0), now).gaugeKpa!!, 1e-6)
    }

    @Test fun `boost confirmation cannot cross resets link loss clock domains or gaps`() {
        lt.setLink(true, false)
        fun pending(nanos: Long? = null) = assertNull(BoostSession.read(pressure(250, nanos), now).psi)
        pending()
        now += 1_001
        pending()
        pending(2)
        pending(1)
        pending(1_000_000_002)
        lt.resetPeaks()
        pending(1_000_000_003)
        lt.setLink(false, true)
        lt.setLink(true, false)
        pending(1_000_000_004)
        lt.newConnection(LiveTelemetry.Start.AUTOMATIC)
        pending(1_000_000_005)
        assertNull(BoostSession.peakKpa(BoostSource.MANIFOLD))
    }

    @Test fun `only nearby repeated extreme source frames qualify for history and peaks`() {
        fun frame(id: Int, speed: Double, oil: Double) {
            lt.onCanFrame(id, 1.0) { old ->
                CanDecoder.stampFresh(id, old, old.copy(speedKph = speed, oilTempC = oil), now)
            }
        }
        frame(0x0F8, 0.0, 80.0)
        frame(0x130, 470.94, 80.0)
        frame(0x0F8, 470.94, 194.0)
        val first = lt.readings.value
        assertEquals(194.0, first.oilTempC, 0.0)
        assertEquals(470.94, first.speedKph, 0.0)
        assertEquals(0.0, first.session.peakSpeedKph, 0.0)
        assertEquals(80.0, first.session.peakOilTempC, 0.0)
        assertNull(com.openrs.dash.data.DriveState.freshSpeedKph(first, now))
        now += 3_000
        frame(0x130, 470.94, 194.0)
        frame(0x0F8, 470.94, 194.0)
        assertEquals(0.0, lt.readings.value.session.peakSpeedKph, 0.0)
        assertEquals(80.0, lt.readings.value.session.peakOilTempC, 0.0)
        now += 20
        frame(0x130, 470.94, 194.0)
        frame(0x0F8, 470.94, 194.0)
        assertEquals(470.94, lt.readings.value.session.peakSpeedKph, 0.0)
        assertEquals(194.0, lt.readings.value.session.peakOilTempC, 0.0)
    }

    @Test fun `a reset or ordinary reading breaks the high pair and unrelated frames do not restore peaks`() {
        fun read(value: Double, nanos: Long) {
            lt.onCanFrame(0x130, 1.0) { old ->
                CanDecoder.stampFresh(0x130, old, old.copy(speedKph = value), now, nanos)
            }
        }
        read(320.0, 1)
        assertEquals(320.0, lt.readings.value.session.peakSpeedKph, 0.0)
        lt.resetPeaks()
        lt.onCanFrame(0x090, 1.0) { it.copy(rpm = 3000.0) }
        assertEquals(0.0, lt.readings.value.session.peakSpeedKph, 0.0)
        read(330.0, 2)
        lt.resetPeaks()
        read(330.0, 3)
        read(330.0, 3)
        read(470.0, 4)
        read(0.0, 5)
        read(470.0, 6)
        assertEquals(0.0, lt.readings.value.session.peakSpeedKph, 0.0)
        lt.newConnection(LiveTelemetry.Start.AUTOMATIC)
        read(470.0, 7)
        assertEquals(0.0, lt.readings.value.session.peakSpeedKph, 0.0)
        read(471.0, 8)
        assertEquals(471.0, lt.readings.value.session.peakSpeedKph, 0.0)
    }

    @Test fun `queued frames and replies cannot restore cleared peaks`() {
        val before = System.nanoTime()
        val reply = lt.readings.value.copy(rduTempC = 98.0).markFresh("rduTempC", now = now)
        lt.resetPeaks()
        fun speed(ns: Long) = lt.onCanFrame(0x130, 1.0, ns) {
            CanDecoder.stampFresh(0x130, it, it.copy(speedKph = 340.0), now, ns)
        }
        speed(before - 1)
        speed(before)
        lt.onObdReply(reply)
        speed(System.nanoTime())
        assertEquals(0.0, lt.readings.value.session.peakSpeedKph, 0.0)
        assertEquals(-99.0, lt.readings.value.session.peakRduTempC, 0.0)
        lt.onObdReply(reply.markFresh("rduTempC", now = now))
        assertEquals(98.0, lt.readings.value.session.peakRduTempC, 0.0)
        lt.resetPeaks()
        speed(System.nanoTime())
        assertEquals(-99.0, lt.readings.value.session.peakRduTempC, 0.0)
    }

    @Test fun `session snapshots retain independent fresh channels and exclude single spikes`() {
        val live = VehicleState(isConnected = true, speedKph = 470.94, rpm = 2000.0, oilTempC = 194.0, coolantTempC = 90.0)
            .markFresh("speedKph", "rpm", "oilTempC", "coolantTempC", now = now)
        val row = live.sessionSnapshot(1, now)!!
        assertEquals(-1.0, row.speedKph, 0.0)
        assertEquals(-99.0, row.oilTempC, 0.0)
        assertEquals(2000.0, row.rpm, 0.0)
        assertEquals(90.0, row.coolantTempC, 0.0)
        assertEquals(-99.0, live.sessionSnapshot(1, now + 65000)!!.coolantTempC, 0.0)
        assertNull(live.copy(isConnected = false).sessionSnapshot(1, now))
    }

    @Test fun `fuel integration starts a new span after loss of either input or a silent gap`() {
        val v = VehicleState(isConnected = true, speedKph = 90.0, fuelLevelPct = 70.0)
        for (tag in listOf("speedKph", "fuelLevelPct", "neither")) {
            FuelEconomy.reset()
            val both = v.markFresh("speedKph", "fuelLevelPct", now = now)
            FuelEconomy.onLiveUpdate(both, now)
            FuelEconomy.onLiveUpdate(both, now + 1000)
            assertEquals(0.025, FuelEconomy.state.value.sessionDistanceKm, 0.0001)
            if (tag != "neither") FuelEconomy.onLiveUpdate(both.markFresh(tag, now = now + 3000), now + 3000)
            FuelEconomy.onLiveUpdate(v.markFresh("speedKph", "fuelLevelPct", now = now + 4000), now + 4000)
            assertEquals(0.0, FuelEconomy.state.value.sessionDistanceKm, 0.0)
        }
    }

    @Test fun `late parsing retains wire order and unrelated frames cannot replay boost`() {
        lt.setLink(true, false)
        fun boost() = lt.onCanFrame(0x0F8, 1.0, System.nanoTime()) {
            it.copy(boostKpa = 121.325).markFresh("boostKpa", now = now)
        }
        boost()
        assertTrue(BoostSession.peaks.value.isNotEmpty())
        val queued = System.nanoTime()
        lt.resetPeaks()
        val current = lt.readings.value
        val parsed = current.copy(chargeAirTempC = 60.0,
            controlReceipts = current.controlReceipts.copy(obdNanos = queued)).markFresh("chargeAirTempC", now = now)
        lt.onObdReply(parsed)
        lt.onCanFrame(0x090, 1.0) { it.copy(rpm = 2000.0) }
        assertEquals(60.0, lt.readings.value.chargeAirTempC, 0.0)
        assertEquals(-99.0, lt.readings.value.session.peakChargeAirTempC, 0.0)
        assertTrue(BoostSession.peaks.value.isEmpty())
        boost()
        assertTrue(BoostSession.peaks.value.isNotEmpty())
    }

    @Test fun `a new receipt cannot hide a gap in one source and STOP checks silent expiry`() {
        val v = VehicleState(isConnected = true, speedKph = 90.0, fuelLevelPct = 60.0)
            .markFresh("speedKph", "fuelLevelPct", now = now)
        val estimate = FuelEconomy.EconomyState(isValid = true, avgL100km = 10.0)
        assertTrue(estimate.current(v, now + 2000).isValid)
        assertFalse(estimate.current(v, now + 2001).isValid)
        for ((first, second) in listOf("speedKph" to "fuelLevelPct", "fuelLevelPct" to "speedKph")) {
            FuelEconomy.reset()
            FuelEconomy.onLiveUpdate(v, now)
            val one = v.markFresh(first, now = now + 1900)
            FuelEconomy.onLiveUpdate(one, now + 1900)
            assertTrue(FuelEconomy.state.value.sessionDistanceKm > 0)
            FuelEconomy.onLiveUpdate(one.markFresh(second, now = now + 2100), now + 2100)
            assertEquals(0.0, FuelEconomy.state.value.sessionDistanceKm, 0.0)
        }
    }

    @Test fun fuelReceiptsKeepShortIntervalsAndBreakOnAnUnavailableReport() {
        fun frame(old: VehicleState, ms: Long, pct: Double) =
            CanDecoder.stampFresh(0x380, old, old.copy(fuelLevelPct = pct), now + ms)
        val one = frame(VehicleState(), 0, 60.0)
        val continuous = frame(frame(one, 900, 60.0), 2100, 60.0)
        assertNotNull(one.controlReceipts.fuelEpoch)
        assertEquals(one.controlReceipts.fuelEpoch, continuous.controlReceipts.fuelEpoch)
        val resumed = frame(frame(continuous, 2400, 0.0), 2800, 58.0)
        assertTrue(resumed.controlReceipts.fuelEpoch != continuous.controlReceipts.fuelEpoch)
    }

    @Test fun exactSpeedConfirmationToleranceUsesRawHundredths() {
        fun frame(word: Int) = lt.onCanFrame(0x130, 1.0) {
            CanDecoder.stampFresh(0x130, it, it.copy(speedKph = word * 0.01), now++)
        }
        frame(37746)
        frame(38246)
        assertEquals(382.46, lt.readings.value.session.peakSpeedKph, 0.0001)
        frame(38747)
        assertEquals(382.46, lt.readings.value.session.peakSpeedKph, 0.0001)
    }

    @Test fun freshMapUpdatesVacuumOnlyAfterPostResetCanEvidence() {
        lt.setLink(true, false)
        lt.onCanFrame(0x090, 1.0) { it.copy(barometricPressure = 100.0).markFresh("rpm", now = now) }
        fun can() = lt.onCanFrame(0x0F8, 1.0, System.nanoTime()) {
            it.copy(boostKpa = 101.325).markFresh("boostKpa", now = now)
        }
        fun map(kpa: Double) = lt.onObdReply(lt.readings.value.putGeneric("mapKpa", kpa, now))
        val source = com.openrs.dash.data.BoostSource.MANIFOLD
        can()
        lt.resetPeaks()
        map(40.0)
        assertNull(BoostSession.peakKpa(source))
        can()
        assertEquals(-60.0, BoostSession.peakKpa(source)!!, 0.001)
        now += 100
        map(80.0)
        assertEquals(-20.0, BoostSession.peakKpa(source)!!, 0.001)
    }

    @Test fun suspendCannotTurnAnExpiredSpikeIntoConfirmation() {
        val id = 0x130
        val v = VehicleState()
        val first = CanDecoder.stampFresh(id, v, v.copy(speedKph = 330.0), now, 1_000_000_000L)
        val late = CanDecoder.stampFresh(id, first, first.copy(speedKph = 331.0), now + 3100, 1_100_000_000L)
        assertFalse(late.speedSupported)

        // Sleep and a backward wall correction together. The awake clock advanced only 100 ms.
        val moving = v.copy(isConnected = true, speedKph = 40.0).withPeaksUpdated(id)
        val high = CanDecoder.stampFresh(id, moving, moving.copy(speedKph = 330.0), now, 0L, 0L)
        val expired = CanDecoder.stampFresh(id, high, high.copy(speedKph = 331.0), now + 100,
            100_000_000L, 3_100_000_000L).withPeaksUpdated(id)
        assertFalse(expired.recordSpeed)
        assertEquals(40.0, expired.session.peakSpeedKph, 0.0)
        val repeated = CanDecoder.stampFresh(id, expired, expired.copy(speedKph = 332.0), now + 150,
            150_000_000L, 3_150_000_000L).withPeaksUpdated(id)
        assertTrue(repeated.recordSpeed)
        assertEquals(332.0, repeated.session.peakSpeedKph, 0.0)
    }

    @Test fun wallClockCorrectionCannotRestoreAnExpiredBoostFrameOrMapReply() {
        val old = android.os.SystemClock.elapsedRealtimeNanos() - 5_000_000_000L
        val v = VehicleState(isConnected = true, rpm = 2000.0, barometricPressure = 99.0, boostKpa = 121.325)
            .markFresh("rpm", now = now)
        val can = CanDecoder.stampFresh(0x0F8, v, v, now, elapsedNanos = old)
        assertNull(BoostRule.canGaugeKpa(can, now))
        assertEquals(-1.0, requireNotNull(can.sessionSnapshot(1, now)).boostKpa, 0.0)
        val reply = v.copy(controlReceipts = v.controlReceipts.copy(obdElapsedNanos = old))
            .putGeneric("mapKpa", 38.0, now)
        val map = com.openrs.dash.data.ObdMerge.merge(v, reply)
        assertNull(BoostRule.mapGaugeKpa(map, now))
        val tip = com.openrs.dash.data.ObdMerge.merge(map, reply.copy(tipActualKpa = 145.0)
            .markFresh(BoostRule.TIP_TAG, now = now))
        assertNull(BoostRule.tipGaugeKpa(tip, now))
    }

    @Test fun queuedResearchReplyKeepsTheEventButNoMotionAfterDisconnect() {
        lt.setLink(true, false)
        lt.onCanFrame(0x090, 1.0) { it.copy(rpm = 3000.0, speedKph = 60.0).markFresh("rpm", "speedKph", now = now) }
        val queued = krReply(2.0, now)
        lt.setLink(false, true)
        lt.onObdReply(queued)
        val event = KnockSessionLog.events.value.single()
        assertEquals(2.0, event.krDeg, 0.0)
        assertEquals(-1, event.rpm)
        assertEquals(0, event.gearEst)
        assertNull(lt.readings.value.rpmForHistory(now))
        assertNull(com.openrs.dash.data.DriveState.freshSpeedKph(lt.readings.value, now))
    }

    @Test fun unthrottledReceiptsPreserveContinuousEconomyAndCatchClockMaskedLoss() {
        var v = VehicleState(isConnected = true, speedKph = 60.0, fuelLevelPct = 70.0)
        fun send(id: Int, offset: Long, elapsed: Long = offset) {
            v = CanDecoder.stampFresh(id, v, v.copy(), now + offset, elapsed * 1_000_000)
            FuelEconomy.onLiveUpdate(v, now + offset)
        }
        send(0x380, 0)
        send(0x130, 0)
        send(0x130, 900)
        send(0x380, 1500)
        send(0x380, 2050)
        send(0x130, 2100)
        assertEquals(0.035, FuelEconomy.state.value.sessionDistanceKm, 0.00001)
        val epoch = v.controlReceipts.fuelEpoch
        send(0x380, 3100, 7100)
        assertTrue(epoch != v.controlReceipts.fuelEpoch)
        assertEquals(0.0, FuelEconomy.state.value.sessionDistanceKm, 0.0)
        send(0x130, 7100)
        assertNull(PointGap.liveSpeed(v, now + 9101))
    }

    @Before fun freshFigures() {
        FuelEconomy.reset(); PerformanceTimer.resetSession(); BoostSession.reset(); KnockSessionLog.reset(nowMs = 0L)
    }

    /** A state "held from the previous link": readings of every kind, a peak, link up. */
    private fun held() = VehicleState(
        isConnected = true,
        rpm = 3000.0, speedKph = 50.0, coolantTempC = 90.0, oilTempC = 100.0,
        escStatus = EscStatus.PARTIAL, lamps = Lamps(mil = false, srs = true), engineState360 = 0xB2,
        launchControlActive = true, launchControlEngaged = true,
        tirePressLF = 2.4, tirePressRF = 2.4, tirePressLR = 2.3, tirePressRR = 2.3,
        rduTempC = 40.0, ptuTempC = 45.0, odometerKm = 12_345L, batterySoc = 80.0, batteryTempC = 20.0, cabinTempC = 21.0,
        fieldLastUpdateMs = mapOf(CanDecoder.SPEED_TAG to now, LaunchControl.TAG_420 to now, LaunchControl.TAG_225 to now),
    ).withPeaksUpdated()

    /** One KR reply showing [retard]° on cylinder 1, stamped at [at]. */
    private fun krReply(retard: Double, at: Long) = lt.readings.value.copy(ignCorrCyl1 = retard).markFresh("ignCorrCyl1", now = at)

    private fun assertReset(expected: VehicleState, userReset: Boolean = false) {
        val actual = lt.readings.value
        assertEquals(setOf(VehicleState.READINGS_ID), actual.decodeSeq.keys)
        assertEquals(userReset, actual.controlReceipts.userResetNanos != null)
        assertEquals(expected.controlReceipts, actual.controlReceipts.copy(userResetNanos = null))
        assertEquals(expected, actual.copy(decodeSeq = emptyMap(), controlReceipts = expected.controlReceipts))
    }

    @Test fun `a queued reply cannot restore stamps values or counts across a reset or reconnect`() {
        lt.showForTest(held().markFresh("rpm", "speedKph", "brakePressure", now = now))
        val pending = krReply(2.0, now)
        val isolated = ObdMerge.merge(VehicleState(isConnected = true), pending)
        for (tag in listOf("rpm", "speedKph", "brakePressure")) {
            assertNull(isolated.fieldLastUpdateMs[tag])
            assertNull(isolated.decodeSeq[tag])
        }
        lt.userReset()
        fun reject(old: VehicleState) {
            val before = lt.readings.value
            lt.onObdReply(old)
            assertEquals(before, lt.readings.value)
            assertNull(PointGap.liveRpm(lt.readings.value, now))
            assertNull(PointGap.liveGear(lt.readings.value, now))
            assertNull(PointGap.liveBrake(lt.readings.value, now))
            assertEquals(0, lt.knockCount.value)
            assertTrue(KnockSessionLog.events.value.isEmpty())
        }
        reject(pending)
        val next = krReply(2.0, now + 1)
        lt.newConnection(LiveTelemetry.Start.AUTOMATIC)
        reject(next)
        val fresh = krReply(2.0, now + 2)
        lt.resetPeaks()
        lt.onObdReply(fresh)
        assertEquals(1, lt.knockCount.value)
        assertEquals(now + 2, lt.readings.value.fieldLastUpdateMs["ignCorrCyl1"])
    }

    // ── Reset events: one table ─────────────────────────────────────────────

    @Test fun `a new connection forgets every reading, keeps peaks, the link and the knock log, and restarts the other figures`() {
        lt.showForTest(held())
        lt.onObdReply(krReply(2.0, now))
        assertEquals(1, lt.knockCount.value)
        val knockEvents = KnockSessionLog.events.value
        assertTrue("the KR reply was captured", knockEvents.isNotEmpty())

        lt.newConnection(LiveTelemetry.Start.AUTOMATIC)
        // ADR 0002: every reading is "not received" until this connection reads it — polled ones included
        assertReset(VehicleState(isConnected = true, session = held().session))
        // The owner's decision (ADR 0002): the session knock log and the header's knock count survive an automatic reconnect
        assertEquals("knock count kept", 1, lt.knockCount.value)
        assertEquals("session knock log kept", knockEvents, KnockSessionLog.events.value)
        assertEquals(listOf("newConnection"), thermalCalls)

        // This connection's own KR reply adds to them
        now += 1_000L
        lt.onObdReply(krReply(2.0, now))
        assertEquals(2, lt.knockCount.value)
        assertTrue(KnockSessionLog.events.value.size > knockEvents.size)
    }

    @Test fun `a connection the user starts (Connect, RETRY) begins the knock log and count fresh`() {
        lt.showForTest(held())
        lt.onObdReply(krReply(2.0, now))
        assertTrue(KnockSessionLog.events.value.isNotEmpty())
        lt.newConnection(LiveTelemetry.Start.USER)
        assertReset(VehicleState(isConnected = true, session = held().session))
        assertEquals(0, lt.knockCount.value)
        assertTrue(KnockSessionLog.events.value.isEmpty())
    }

    @Test fun `the user's reset forgets every reading, the figures, peaks and readiness, and keeps the link`() {
        lt.showForTest(held())
        lt.onObdReply(krReply(2.0, now))
        assertTrue(KnockSessionLog.events.value.isNotEmpty())
        lt.userReset()
        assertReset(VehicleState(isConnected = true), userReset = true)
        assertEquals(0, lt.knockCount.value)
        assertTrue("the user's reset clears the knock log", KnockSessionLog.events.value.isEmpty())
        assertEquals(listOf("userReset"), thermalCalls)
    }

    @Test fun `resetting peaks keeps the readings`() {
        lt.showForTest(held())
        lt.resetPeaks()
        val reset = requireNotNull(lt.readings.value.controlReceipts.peaksResetNanos)
        assertEquals(held().withPeaksReset(reset), lt.readings.value)
    }

    @Test fun `demo replay starts from an empty connected state, demo exit from an empty disconnected one`() {
        lt.showForTest(held())
        lt.onObdReply(krReply(2.0, now))
        lt.demoReplay()
        assertEquals(VehicleState(isConnected = true), lt.readings.value)
        assertEquals(0, lt.knockCount.value)
        lt.showForTest(held())
        lt.demoExit()
        assertEquals(VehicleState(), lt.readings.value)
        assertEquals(0, lt.knockCount.value)
        assertTrue("thermal readiness hears nothing from demo (it follows the demo epoch)", thermalCalls.isEmpty())
    }

    // ── Feeds ───────────────────────────────────────────────────────────────

    @Test fun `a decoded frame lands with peaks and fps, an unchanged or unknown one changes nothing`() {
        val out = lt.onCanFrame(0x090, 42.0) { it.copy(rpm = 6500.0) }
        assertTrue(out.decoded)
        assertEquals(6500.0, lt.readings.value.rpm, 0.0)
        assertEquals(42.0, lt.readings.value.framesPerSecond, 0.0)
        assertEquals(6500.0, lt.readings.value.session.peakRpm, 0.0)
        val before = lt.readings.value
        assertTrue(lt.onCanFrame(0x040, 1.0) { it }.decoded)
        assertFalse(lt.onCanFrame(0x7FF, 1.0) { null }.decoded)
        assertTrue("same instance: nothing emitted", before === lt.readings.value)
    }

    @Test fun `a KR reply is counted once per fresh stamp, and only above 1 degree`() {
        lt.onObdReply(krReply(2.0, now))
        lt.onObdReply(krReply(2.0, now))          // same stamp: the same reading
        assertEquals(1, lt.knockCount.value)
        lt.onObdReply(krReply(0.5, now + 100))
        assertEquals(1, lt.knockCount.value)
        lt.onObdReply(krReply(1.5, now + 200))
        assertEquals(2, lt.knockCount.value)
    }

    @Test fun `a knock reading is counted once, whichever cylinder answers next (#744)`() {
        lt.onObdReply(krReply(2.0, now))                                    // cylinder 1 reads 2.0°
        assertEquals(1, lt.knockCount.value)
        lt.onObdReply(lt.readings.value.copy(pcm03EfRaw = 64512.0).markFresh("pcm03EfRaw", now = now + 25))
        assertEquals("raw 0x03EF cannot add a knock", 1, lt.knockCount.value)
        // Cylinder 3 answers 0° next. The reply is the poller's whole state: it still holds cylinder 1's 2.0°
        lt.onObdReply(lt.readings.value.copy(ignCorrCyl3 = 0.0).markFresh("ignCorrCyl3", now = now + 50))
        assertEquals("cylinder 1's reading is not counted a second time", 1, lt.knockCount.value)
        // A cylinder's own reading above 1° counts, also while another cylinder holds a larger one
        lt.onObdReply(lt.readings.value.copy(ignCorrCyl3 = 1.5).markFresh("ignCorrCyl3", now = now + 100))
        assertEquals(2, lt.knockCount.value)
        lt.onObdReply(lt.readings.value.copy(ignCorrCyl3 = 0.0).markFresh("ignCorrCyl3", now = now + 150))
        assertEquals(2, lt.knockCount.value)
    }

    @Test fun `a simulated tick counts each cylinder's reading above 1 degree once (#744)`() {
        val tick = VehicleState(isConnected = true, ignCorrCyl1 = 2.0, ignCorrCyl2 = 0.5, ignCorrCyl3 = 1.5)
            .markFresh("ignCorrCyl1", "ignCorrCyl2", "ignCorrCyl3", "pcm03EfRaw", now = now)
        lt.onSimulated { tick }
        lt.feedSimulated(now, feedLogs = true)
        assertEquals(2, lt.knockCount.value)
        lt.feedSimulated(now + 100, feedLogs = true)                        // the same stamps: the same readings
        assertEquals(2, lt.knockCount.value)
    }

    private fun timerSpeed(kph: Double) = lt.onCanFrame(0x130, 50.0) {
        it.copy(speedKph = kph).markFresh(CanDecoder.SPEED_TAG, now = now)
    }.finishedRun

    @Test fun automaticFinishCannotUseAnAmbientConfirmationFromAfterTheFinish() {
        val start = now
        var snapshot = VehicleState(isConnected = true)
        for ((offset, raw) in listOf(0L to 40, 100L to 0, 200L to 0)) {
            val frame = ByteArray(8).apply { this[7] = raw.toByte() }
            val decoded = requireNotNull(CanDecoder.decode(0x340, frame, snapshot))
            snapshot = CanDecoder.stampFresh(0x340, snapshot, decoded, start + offset)
        }
        for (offset in listOf(199L, 200L)) {
            PerformanceTimer.resetSession()
            lt.showForTest(snapshot)
            now = start + offset
            assertTrue(PerformanceTimer.arm())
            timerSpeed(0.0)
            timerSpeed(4.0)
            val run = requireNotNull(timerSpeed(165.0))
            assertEquals(if (offset == 200L) 0.0 else -99.0, run.ambientTempC, 0.0)
        }
    }

    @Test fun finishedRunsOmitStaleUnstampedAndFutureAmbientButKeepZero() {
        for (age in listOf(null, 60_001L, -1L, 60_000L)) {
            PerformanceTimer.resetSession()
            val value = if (age == 60_000L) 0.0 else 7.25
            val v = VehicleState(isConnected = true, ambientTempC = value)
            lt.showForTest(if (age == null) v else v.markFresh("ambientTempC", now = now - age))
            assertTrue(PerformanceTimer.arm())
            timerSpeed(0.0)
            timerSpeed(4.0)
            val run = requireNotNull(timerSpeed(165.0))
            assertEquals(if (age == 60_000L) 0.0 else -99.0, run.ambientTempC, 0.0)
        }
    }

    @Test fun `a 0-60 run that ends by itself is returned to the caller, once (#746)`() {
        lt.showForTest(VehicleState(isConnected = true, ambientTempC = 18.0).markFresh("ambientTempC", now = now))
        assertTrue(PerformanceTimer.arm())
        assertNull(timerSpeed(0.0))
        assertNull(timerSpeed(4.0))
        assertNull(timerSpeed(100.0))  // the 60 mph split: still open for 100
        val run = timerSpeed(80.0)    // lifted: saved without a tap
        assertNotNull(run)
        assertNull(run!!.result.zeroTo100Ms)
        assertEquals(18.0, run.ambientTempC, 0.0)
        assertNull(timerSpeed(70.0))
    }

    @Test fun `a finished 0-100 run is returned to the caller with the wall clock's time and the ambient reading`() {
        lt.showForTest(VehicleState(isConnected = true, ambientTempC = 18.0).markFresh("ambientTempC", now = now))
        assertTrue(PerformanceTimer.arm())
        assertNull(timerSpeed(0.0))
        assertNull(timerSpeed(4.0))   // starts the run (3–5 km/h)
        repeat(4) {
            now += 1_000
            assertNull(timerSpeed(50.0))
        }
        now += 1_000
        val run = timerSpeed(165.0)
        assertNotNull(run)
        assertEquals(now, run!!.atMs)
        assertEquals(18.0, run.ambientTempC, 0.0)
        assertNotNull(run.result.zeroTo100Ms)
    }

    @Test fun resetWaitsForDecoderSideEffects() {
        val entered = java.util.concurrent.CountDownLatch(1)
        val finish = java.util.concurrent.CountDownLatch(1)
        val started = java.util.concurrent.CountDownLatch(1)
        val done = java.util.concurrent.CountDownLatch(1)
        val frame = kotlin.concurrent.thread {
            lt.onCanFrame(0x420, 0.0) {
                entered.countDown()
                finish.await(5, java.util.concurrent.TimeUnit.SECONDS)
                it
            }
        }
        assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
        val reset = kotlin.concurrent.thread {
            started.countDown()
            lt.userReset()
            done.countDown()
        }
        try {
            assertTrue(started.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertFalse(done.await(150, java.util.concurrent.TimeUnit.MILLISECONDS))
        } finally {
            finish.countDown()
            frame.join()
            reset.join()
        }
        assertEquals(0L, done.count)
    }

    private fun queuedSensorMapping(did: Int, id: Int) {
        lt.setLink(true, false)
        fun mapped(pos: Int, sensor: Int): VehicleState {
            var reply: VehicleState? = null
            ObdResponseParser.parseBcmResponseAt(
                byteArrayOf(7, 0x62, 0x28, pos.toByte(), 0, 0, 0, sensor.toByte()), lt.readings.value, now,
            ) { reply = it }
            return requireNotNull(reply)
        }
        lt.onObdReply(mapped(0x0F, 1))
        // Parse these three replies before Main receives any of them.
        val newId = mapped(did, id)
        var last: VehicleState? = null
        ObdResponseParser.parseBcmReassembledAt(
            byteArrayOf(0x62, 0x28, 0x0B, 0, 0, 0, 1, 2, 50, 60, 6, 0), lt.readings.value, now,
        ) { last = it }
        val pressure = wheel(0x13, 701)
        lt.onObdReply(newId)
        val before = lt.readings.value
        lt.onObdReply(requireNotNull(last))
        // This includes the footer, ages, decode sequences and starting pressure.
        assertEquals(before, lt.readings.value)
        lt.onObdReply(pressure)
        val live = lt.readings.value
        assertEquals(35.05, live.tirePressLF, 0.0)
        assertEquals(35.05, live.session.tireStartLF, 0.0)
        assertEquals(now, live.tpmsLastUpdate)
        assertFalse("tireTempLF" in live.fieldLastUpdateMs)
    }

    @Test fun `a queued sensor report cannot update a wheel after a duplicate mapping`() {
        queuedSensorMapping(0x11, 1)
    }

    @Test fun `a queued sensor report cannot update a wheel after replacement`() {
        queuedSensorMapping(0x0F, 2)
    }

    @Test fun delayedWheelReplyCannotSeedBaselineAfterSleep() {
        val elapsed = 70_000_000_000L
        val stream = LiveTelemetry(wallClock = { now }, elapsedClock = { elapsed })
        stream.setLink(true, false)
        fun pressure(age: Long) {
            val car = stream.readings.value
            ObdResponseParser.parseBcmResponseAt(byteArrayOf(5, 0x62, 0x28, 0x13, 3, 72), car, now - 59_000L) {
                stream.onObdReply(it.copy(controlReceipts = it.controlReceipts.copy(obdElapsedNanos = elapsed - age)))
            }
        }
        pressure(62_000_000_000L)
        assertEquals(42.0, stream.readings.value.tirePressLF, 0.0)
        assertEquals(-1.0, stream.readings.value.session.tireStartLF, 0.0)
        pressure(60_000_000_000L)
        assertEquals(42.0, stream.readings.value.session.tireStartLF, 0.0)
    }

    @Test fun wheelReassignmentInvalidatesOnlyTheNoLongerOwnedTemperature() {
        for ((position, id) in listOf(0x0F to 3, 0x11 to 1)) {
            val stream = LiveTelemetry(wallClock = { now }, elapsedClock = { 500L })
            stream.setLink(true, false)
            fun read(reply: VehicleState) = stream.onObdReply(reply.copy(controlReceipts = reply.controlReceipts.copy(obdElapsedNanos = 400L)))
            fun map(did: Int, number: Int) = ObdResponseParser.parseBcmResponseAt(
                byteArrayOf(7, 0x62, 0x28, did.toByte(), 0, 0, 0, number.toByte()), stream.readings.value, now, ::read)
            fun report(number: Int) = ObdResponseParser.parseBcmReassembledAt(
                byteArrayOf(0x62, 0x28, 0x0B, 0, 0, 0, number.toByte(), 2, 50, 60, 6, 0), stream.readings.value, now, ::read)
            map(0x0F, 1)
            map(0x10, 2)
            report(1)
            report(2)
            ObdResponseParser.parseBcmResponseAt(byteArrayOf(5, 0x62, 0x28, 0x13, 3, 72), stream.readings.value, now, ::read)
            val before = stream.readings.value
            assertEquals(20.0, before.tireTempLF, 0.0)
            map(position, id)
            val updated = stream.readings.value
            assertEquals(-99.0, updated.tireTempLF, 0.0)
            assertFalse("tireTempLF" in updated.fieldLastUpdateMs)
            assertNull(updated.polledElapsedNanos("tireTempLF"))
            assertEquals(20.0, updated.tireTempRF, 0.0)
            assertEquals(42.0, updated.tirePressLF, 0.0)
            assertEquals(before.tpmsLastUpdate, updated.tpmsLastUpdate)
        }
    }
}
