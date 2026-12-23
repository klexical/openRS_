package com.openrs.dash

import com.openrs.dash.can.CanDecoder
import com.openrs.dash.data.BoostSessionLog
import com.openrs.dash.data.DriveState
import com.openrs.dash.data.FreshnessGate
import com.openrs.dash.data.KnockCapture
import com.openrs.dash.data.LiveTelemetry
import com.openrs.dash.data.PerformanceTimer
import com.openrs.dash.data.PointGap
import com.openrs.dash.data.VehicleState
import com.openrs.dash.diagnostics.DriveExportBuilder
import com.openrs.dash.service.sessionSnapshot
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** #251. Synthetic 0x130 speeds in hundredths of km/h and 0x090 engine reports in RPM. */
class MotionHistoryTest {
    private var now = 50_000L
    private var nanos = System.nanoTime() + 60_000_000_000L
    private val live = LiveTelemetry(wallClock = { now }, elapsedClock = { nanos })
    private val state get() = live.readings.value
    private val timer = PerformanceTimer
    private val clock = timer.nanoTime

    @Before fun setup() {
        live.setLink(true, false)
        timer.resetSession()
        timer.nanoTime = { nanos }
    }

    @After fun cleanup() {
        timer.resetSession()
        timer.nanoTime = clock
        BoostSessionLog.reset()
    }

    private fun frame(id: Int, raw: Int, ms: Long, ns: Long = ms * 1_000_000L, sleep: Long? = null): LiveTelemetry.FinishedRun? {
        now += ms
        nanos += ns
        val bytes = ByteArray(8)
        val i = if (id == 0x130) 6 else 4
        bytes[i] = (raw shr 8).toByte()
        bytes[i + 1] = raw.toByte()
        return live.onCanFrame(id, 30.0, nanos, sleep) {
            CanDecoder.stampFresh(id, it, requireNotNull(CanDecoder.decode(id, bytes, it)), now, nanos, sleep)
        }.finishedRun
    }

    private fun speed(hundredths: Int, ms: Long = 10) = frame(0x130, hundredths, ms)?.result
    private fun rpm(value: Int, ms: Long = 5) = frame(0x090, value / 2, ms)
    private fun recordedSpeed() = DriveState.freshSpeedKph(state, now)
    private fun recordedRpm() = state.rpmForHistory(now)

    @Test fun repeatedMotionInsideTheStampThrottleRenewsTheLiveDigitsAndGear() {
        rpm(3000, 0)
        speed(6000, 0)
        val first = now
        rpm(3000, 900)
        speed(6000, 0)
        assertEquals(first, state.fieldLastUpdateMs[CanDecoder.RPM_TAG])
        assertEquals(first, state.fieldLastUpdateMs[CanDecoder.SPEED_TAG])
        // The display map is still throttled. The second pair is only 1,101 ms old.
        val at = first + 2001
        assertEquals(3000.0, PointGap.liveRpm(state, at))
        assertEquals(60.0, PointGap.liveSpeed(state, at))
        assertEquals("3", PointGap.liveGear(state, at))
        assertEquals(now, PointGap.gearReading(state, at)?.at)
        assertNull(PointGap.liveGear(state, now + 2001))
        assertNull(PointGap.liveRpm(state, now - 1))
        assertNull(PointGap.liveSpeed(state, now - 1))
        frame(0x090, 1500, -500, ns = 1_000_000L) // Only wall time went backwards.
        speed(6000, 0)
        assertEquals("3", PointGap.liveGear(state, now))
    }

    @Test fun reverseExpiresOnItsOwnExactReceiptDespiteNewerMotion() {
        fun reverse(previous: VehicleState, at: Long, elapsed: Long) = CanDecoder.stampFresh(
            0x080, previous, checkNotNull(CanDecoder.decode(0x080, byteArrayOf(0x20, 0), previous)), at, elapsed, elapsed)
        val first = reverse(state, now, nanos)
        val repeated = reverse(first, now + 500, nanos + 500_000_000)
        val motion = repeated.copy(rpm = 3000.0, speedKph = 60.0, ignCorrCyl1 = 2.5)
            .markFresh("rpm", "speedKph", "ignCorrCyl1", now = now + 2000)
        fun checkAt(wall: Long, elapsed: Long, current: Boolean) {
            val at = now + wall
            val tick = nanos + elapsed
            val event = KnockCapture.eventsFrom(motion, FreshnessGate(1L), 0, at, null, null, tick).single()
            assertEquals(3000, event.rpm)
            assertEquals(if (current) 7 else 0, event.gearEst)
            assertEquals(!current, PointGap.of(motion, at, tick) and PointGap.GEAR != 0)
            assertEquals(if (current) "R" else null, PointGap.gearReading(motion, at, tick)?.display)
        }
        checkAt(2500, 2_500_000_000L, true)
        checkAt(2501, 2_500_000_000L, false)
        checkAt(2500, 2_500_000_001L, false)
    }

    @Test fun fixSessionAndResearchRowsUseTheSameInclusiveElapsedBoundary() {
        val arrival = nanos
        frame(0x090, 1500, 0, sleep = arrival)
        frame(0x130, 6000, 0, sleep = arrival)
        val vs = state.copy(ignCorrCyl1 = 2.5).markFresh("ignCorrCyl1", now = now)
        // Wall time is frozen here. The first nanosecond past the limit is already stale.
        for (late in listOf(false, true)) {
            val at = arrival + 2_000_000_000L + if (late) 1L else 0L
            val missing = PointGap.of(vs, now, at)
            assertEquals(late, missing and PointGap.RPM != 0)
            assertEquals(late, missing and PointGap.GEAR != 0)
            val snapshot = requireNotNull(vs.sessionSnapshot(1, now, at))
            assertEquals(if (late) -1.0 else 60.0, snapshot.speedKph, 0.0)
            assertEquals(if (late) -1.0 else 3000.0, snapshot.rpm, 0.0)
            val event = KnockCapture.eventsFrom(vs, FreshnessGate(1L), 5, now, null, null, at).single()
            assertEquals(if (late) -1 else 3000, event.rpm)
            assertEquals(if (late) 0 else 3, event.gearEst)
            assertEquals(if (late) "" else "3000", DriveExportBuilder.buildKnockCsv(listOf(event)).lines()[2].split(',')[2])
        }
    }

    @Test fun singleRisesAreLiveButAbsentFromHistoryAndPeaks() {
        speed(0)
        rpm(814)
        speed(29173)
        rpm(7950)
        assertEquals(291.73, requireNotNull(PointGap.liveSpeed(state, now)), 0.00001)
        assertEquals(7950.0, requireNotNull(PointGap.liveRpm(state, now)), 0.0)
        assertNull(recordedSpeed())
        assertNull(recordedRpm())
        val missing = PointGap.of(state, now)
        assertTrue(missing and PointGap.RPM != 0)
        assertTrue(missing and PointGap.GEAR != 0)
        assertEquals(0.0, state.session.peakSpeedKph, 0.0)
        assertEquals(814.0, state.session.peakRpm, 0.0)
        val snapshot = requireNotNull(state.sessionSnapshot(1, now))
        assertEquals(-1.0, snapshot.rpm, 0.0)
        assertEquals(-1.0, snapshot.speedKph, 0.0)
        speed(0)
        assertNull(recordedRpm())
        rpm(818)
        assertEquals(0.0, requireNotNull(recordedSpeed()), 0.0)
        assertEquals(818.0, requireNotNull(recordedRpm()), 0.0)
        assertEquals(818.0, state.session.peakRpm, 0.0)
    }

    @Test fun exactFixedPointEdgesAndOnlyTheCorroboratingSamplesEnterPeaks() {
        speed(299)
        speed(2299, 200)
        assertNull(recordedSpeed())
        speed(2799)
        assertEquals(27.99, requireNotNull(recordedSpeed()), 0.00001)
        rpm(1200)
        rpm(3200, 100)
        assertNull(recordedRpm())
        rpm(3000)
        assertEquals(3000.0, requireNotNull(recordedRpm()), 0.0)
        assertEquals(3000.0, state.session.peakRpm, 0.0)
    }

    @Test fun risesBelowTheLimitOrOutsideTheWindowDoNotWait() {
        speed(0)
        speed(1999, 200)
        assertEquals(19.99, requireNotNull(recordedSpeed()), 0.00001)
        speed(0)
        frame(0x130, 2000, 200, 200_000_001L)
        assertEquals(20.0, requireNotNull(recordedSpeed()), 0.0)
        speed(300)
        speed(3000)
        assertEquals(30.0, requireNotNull(recordedSpeed()), 0.0)
        rpm(500)
        rpm(1498, 100)
        assertEquals(1498.0, requireNotNull(recordedRpm()), 0.0)
        rpm(500)
        frame(0x090, 750, 100, 100_000_001L)
        assertEquals(1500.0, requireNotNull(recordedRpm()), 0.0)
        rpm(1202)
        rpm(2400)
        assertEquals(2400.0, requireNotNull(recordedRpm()), 0.0)
        rpm(0)
        rpm(1500)
        assertEquals(1500.0, requireNotNull(recordedRpm()), 0.0)
    }

    @Test fun crossingTheHighSpeedLimitCannotEraseTheRestReference() {
        assertTrue(timer.arm())
        speed(0)
        for (raw in listOf(32000, 32001, 2048)) {
            speed(raw)
            assertEquals(raw / 100.0, state.speedKph, 0.00001)
            assertNull(recordedSpeed())
            assertEquals(0.0, state.session.peakSpeedKph, 0.0)
            assertEquals(PerformanceTimer.State.ARMED, timer.state.value)
        }
        speed(2148)
        assertEquals(21.48, requireNotNull(recordedSpeed()), 0.00001)
        assertEquals(21.48, state.session.peakSpeedKph, 0.00001)
        assertEquals(PerformanceTimer.State.RUNNING, timer.state.value)
    }

    @Test fun bothSpeedChecksCanAcceptTheSameReceipt() {
        speed(0)
        speed(32000)
        speed(32001)
        assertNull(recordedSpeed())
        speed(32501)
        assertEquals(325.01, requireNotNull(recordedSpeed()), 0.00001)
        speed(0)
        speed(32001)
        assertNull(recordedSpeed())
        speed(32000)
        assertEquals(320.0, requireNotNull(recordedSpeed()), 0.0)
    }

    @Test fun differentJumpSameReceiptAndLongDelayNeverCorroborate() {
        speed(0)
        speed(2000)
        speed(2501)
        assertNull(recordedSpeed())
        speed(2501, 0)
        assertNull(recordedSpeed())
        speed(2501, 1001)
        assertNull(recordedSpeed())
        speed(2501, 1000)
        assertEquals(25.01, requireNotNull(recordedSpeed()), 0.00001)
        rpm(500)
        rpm(1500, 0)
        rpm(1702, 1)
        assertNull(recordedRpm())
        rpm(1702, 0)
        assertNull(recordedRpm())
        rpm(1702, 1001)
        assertNull(recordedRpm())
        rpm(1702)
        assertEquals(1702.0, requireNotNull(recordedRpm()), 0.0)
    }

    @Test fun sleepAndMixedClocksCannotMakeASecondReportCurrent() {
        val start = nanos
        frame(0x090, 400, 0, sleep = start)
        frame(0x090, 1750, 10, sleep = start + 10_000_000L)
        assertNull(state.rpmForHistory(now, start + 10_000_000L))
        frame(0x090, 1750, 5, sleep = start + 1_010_000_001L)
        assertNull(state.rpmForHistory(now, start + 1_010_000_001L))
        rpm(3500)
        assertNull(recordedRpm())
        rpm(3500)
        assertEquals(3500.0, requireNotNull(recordedRpm()), 0.0)
        frame(0x130, 0, 0, sleep = start)
        frame(0x130, 2000, 50, sleep = start + 200_000_001L)
        assertEquals(20.0, requireNotNull(DriveState.freshSpeedKph(state, now, start + 200_000_001L)), 0.0)
    }

    @Test fun oldReportsInTheQueueCannotCorroborateAfterReset() {
        nanos = System.nanoTime() - 1_000_000_000L
        speed(0)
        rpm(820)
        live.resetPeaks()
        speed(2200)
        rpm(6500)
        nanos = System.nanoTime() + 1_000_000L
        speed(2200)
        rpm(6500)
        assertNull(recordedSpeed())
        assertNull(recordedRpm())
        speed(2200)
        rpm(6500)
        assertEquals(22.0, state.session.peakSpeedKph, 0.0)
        assertEquals(6500.0, state.session.peakRpm, 0.0)
    }

    @Test fun confirmingAnAlreadyCrossedSplitCannotStartATimedRun() {
        // 96.57 km/h is the first 0x130 value at or above 60 mph.
        for (raw in listOf(9657, 16200)) {
            timer.resetSession()
            assertTrue(timer.arm())
            speed(0)
            speed(raw, 100)
            assertEquals(PerformanceTimer.State.ARMED, timer.state.value)
            speed(raw)
            assertEquals(PerformanceTimer.State.IDLE, timer.state.value)
            assertNull(speed(raw))
            assertEquals(raw / 100.0, requireNotNull(recordedSpeed()), 0.0001)
            assertEquals(raw / 100.0, state.session.peakSpeedKph, 0.0001)
            assertNull(timer.best60Ms.value)
            assertNull(timer.best100Ms.value)
            assertNull(timer.result.value)
        }
    }

    @Test fun aRepeatedRiseCanLaunchOnTheConfirmingReceipt() {
        assertTrue(timer.arm())
        rpm(800)
        speed(0)
        speed(2000, 150)
        assertEquals(PerformanceTimer.State.ARMED, timer.state.value)
        rpm(3200)
        rpm(3300)
        speed(2100, 80)
        assertEquals(PerformanceTimer.State.RUNNING, timer.state.value)
        val run = requireNotNull(speed(16200, 1200))
        assertEquals(1200L, run.zeroTo60Ms)
        assertEquals(3300.0, requireNotNull(run.launchRpm), 0.0)
    }

    @Test fun unrelatedRepliesDoNotRecordAJumpInAResearchRowOrBoostSweep() {
        rpm(800)
        rpm(7200)
        val withReply = state.copy(tipActualKpa = 200.0, ignCorrCyl1 = 1.0)
            .markFresh("tipActualKpa", "ignCorrCyl1", now = now)
        val events = KnockCapture.eventsFrom(withReply, FreshnessGate(1L), 5, now, null, null)
        assertEquals(1, events.size)
        assertEquals(-1, events.single().rpm)
        assertEquals("", DriveExportBuilder.buildKnockCsv(events).lines()[2].split(',')[2])
        BoostSessionLog.reset(now - 500)
        BoostSessionLog.onState(withReply, now)
        assertTrue(BoostSessionLog.samples.value.isEmpty())
    }

    @Test fun unrelatedTrafficCannotReviveSleepingMotionOrBridgeTheEconomyGap() {
        val start = nanos
        val fuel = com.openrs.dash.data.FuelEconomy
        fuel.reset()
        try {
            frame(0x090, 2250, 0, sleep = start)
            frame(0x130, 6000, 0, sleep = start)
            fun reading() = state.copy(fuelLevelPct = 60.0).markFresh("fuelLevelPct", now = now)
            fuel.onLiveUpdate(reading(), now, start)
            fuel.onLiveUpdate(reading(), now + 500, start + 500_000_000L)
            assertTrue(fuel.state.value.sessionDistanceKm > 0.0)
            val at = start + 3_500_000_000L
            val held = reading().copy(lastUpdate = now + 1000)
            assertNull(PointGap.liveSpeed(held, now + 1000, at))
            assertNull(PointGap.liveRpm(held, now + 1000, at))
            assertNull(PointGap.gearReading(held, now + 1000, at))
            assertNull(DriveState.freshSpeedKph(held, now + 1000, at))
            assertNull(held.rpmForHistory(now + 1000, at))
            fuel.onLiveUpdate(held, now + 1000, at)
            assertEquals(0.0, fuel.state.value.sessionDistanceKm, 0.0)
        } finally {
            fuel.reset()
        }
    }

    @Test fun resetsAndReconnectsKeepReceiptsSeparate() {
        speed(0)
        rpm(810)
        speed(2100)
        rpm(6200)
        live.resetPeaks()
        assertNull(recordedSpeed())
        assertNull(recordedRpm())
        speed(2100)
        rpm(6200)
        assertNull(recordedSpeed())
        assertNull(recordedRpm())
        speed(2110)
        rpm(6202)
        assertEquals(6202.0, state.session.peakRpm, 0.0)
        assertEquals(21.1, state.session.peakSpeedKph, 0.00001)
        speed(0)
        rpm(800)
        speed(2400)
        rpm(5600)
        live.setLink(false, false)
        assertNull(PointGap.liveRpm(state, now))
        live.newConnection(LiveTelemetry.Start.AUTOMATIC)
        live.setLink(true, false)
        assertNull(recordedSpeed())
        assertNull(recordedRpm())
        speed(5200)
        rpm(3700)
        // First real reports on a new link have no observed rest or idle baseline.
        assertEquals(52.0, requireNotNull(recordedSpeed()), 0.0)
        assertEquals(3700.0, requireNotNull(recordedRpm()), 0.0)
    }

    @Test fun aBurstCannotLaunchOrContaminateALaterRun() {
        assertTrue(timer.arm())
        speed(0)
        rpm(820)
        speed(16300)
        rpm(7950)
        assertEquals(PerformanceTimer.State.ARMED, timer.state.value)
        assertNull(timer.best60Ms.value)
        speed(0)
        speed(400)
        assertEquals(PerformanceTimer.State.RUNNING, timer.state.value)
        rpm(3500)
        rpm(3650)
        speed(9800, 500)
        rpm(4700)
        val run = requireNotNull(speed(16200, 900))
        assertNull(run.launchRpm)
        assertEquals(4700.0, requireNotNull(run.peakRpm), 0.0)
        assertTrue(run.zeroTo60Ms > 0L)
        assertNotNull(run.zeroTo100Ms)
    }
}
