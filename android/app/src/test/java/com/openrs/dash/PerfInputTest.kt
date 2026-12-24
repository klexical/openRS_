package com.openrs.dash

import com.openrs.dash.can.CanDecoder
import com.openrs.dash.data.LiveTelemetry
import com.openrs.dash.data.PerformanceTimer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Feed the real decoders with synthetic frame receipts. The consumer can run behind the adapter. */
class PerfInputTest {
    private var now = 100_000L
    private var elapsedNow = now * 1_000_000L
    private val live = LiveTelemetry(wallClock = { now }, elapsedClock = { elapsedNow })
    private val timer = PerformanceTimer

    private val clock = timer.nanoTime

    @Before fun start() {
        timer.resetSession()
        timer.nanoTime = { (now - 3_000) * 1_000_000L }
        live.setLink(true, false)
        assertTrue(timer.arm())
    }

    @After fun stop() {
        timer.resetSession()
        timer.nanoTime = clock
    }

    private fun frame(
        id: Int, word: Int, offset: Int, at: Long, nanos: Long = at * 1_000_000L, elapsedNanos: Long = nanos,
        consumed: Long = elapsedNanos + (now - at).coerceAtLeast(0L) * 1_000_000L,
    ): LiveTelemetry.FrameOutcome {
        elapsedNow = consumed
        val bytes = ByteArray(8)
        bytes[offset] = (word shr 8).toByte()
        bytes[offset + 1] = word.toByte()
        return live.onCanFrame(id, 50.0, nanos, elapsedNanos) { current ->
            CanDecoder.stampFresh(id, current, requireNotNull(CanDecoder.decode(id, bytes, current)), at, nanos, elapsedNanos)
        }
    }

    private fun rpm(value: Int, at: Long = now) = frame(0x090, value / 2, 4, at)
    private fun speed(kph: Int, at: Long = now) = frame(0x130, kph * 100, 6, at).finishedRun?.result

    private fun launch() {
        speed(0)
        now += 10
        speed(4)
        assertEquals(PerformanceTimer.State.RUNNING, timer.state.value)
    }

    @Test fun noRpmReportLeavesBothReadingsUnknown() {
        launch()
        now += 500
        val result = requireNotNull(speed(162))
        assertNull(result.launchRpm)
        assertNull(result.peakRpm)
    }

    @Test fun staleRpmCannotBecomeLaunchOrPeakAndLaterFreshRpmCounts() {
        rpm(6400, now - 1991)
        launch()
        assertEquals(6400.0, live.readings.value.rpm, 0.0)
        now += 50
        rpm(3000)
        val result = requireNotNull(speed(162))
        assertNull(result.launchRpm)
        assertEquals(3000.0, requireNotNull(result.peakRpm), 0.0)
    }

    @Test fun rpmMustBeCurrentAtTheSpeedReceiptAndAtConsumption() {
        speed(0)
        rpm(5600, now + 10)
        now += 35
        speed(4, now - 30)
        now += 50
        rpm(2400)
        val result = requireNotNull(speed(162))
        assertNull(result.launchRpm)
        assertEquals(2400.0, requireNotNull(result.peakRpm), 0.0)
    }

    @Test fun newestExactReceiptAtAgeLimitAndRealZeroCount() {
        rpm(0, now - 2400)
        rpm(0, now - 1990)
        launch()
        now += 50
        val result = requireNotNull(speed(162))
        assertEquals(0.0, requireNotNull(result.launchRpm), 0.0)
        assertEquals(0.0, requireNotNull(result.peakRpm), 0.0)
    }

    @Test fun speedWhichIsAlreadyStaleOrFromTheFutureCannotLaunch() {
        speed(4, now - 2001)
        speed(4, now + 1)
        assertEquals(PerformanceTimer.State.ARMED, timer.state.value)
    }

    @Test fun missingSpeedCannotBridgeLaunchToSixty() {
        launch()
        now += 2001
        rpm(5100)
        assertNull(speed(162))
        assertNull(timer.best60Ms.value)
        assertEquals(PerformanceTimer.State.IDLE, timer.state.value)
    }

    @Test fun alreadyQueuedReceiptsCannotStartANewlyArmedRun() {
        timer.cancel()
        timer.nanoTime = { now * 1_000_000L }
        assertTrue(timer.arm())
        speed(0, now - 100)
        speed(4, now - 10)
        assertEquals(PerformanceTimer.State.ARMED, timer.state.value)
        now += 50
        launch()
    }

    @Test fun aBurstWithNoMeasurableTimeCannotBecomeABest() {
        launch()
        assertNull(speed(162))
        assertNull(timer.best60Ms.value)
        assertNull(timer.best100Ms.value)
        assertEquals(PerformanceTimer.State.IDLE, timer.state.value)
    }

    @Test fun aBackwardClockChangeDuringSleepCannotReviveRpm() {
        rpm(6400)
        // Three seconds of sleep, then a wall correction. The phone's awake clock advances only 100 ms.
        val start = now * 1_000_000L
        now += 1000
        frame(0x130, 0, 6, now, start + 100_000_000L, start + 3_100_000_000L)
        now += 10
        frame(0x130, 400, 6, now, start + 110_000_000L, start + 3_110_000_000L)
        assertNull(live.readings.value.rpmForHistory(now, elapsedNow))
        assertEquals(6400.0, live.readings.value.rpm, 0.0)
        now += 500
        val run = frame(0x130, 16200, 6, now, start + 610_000_000L, start + 3_610_000_000L).finishedRun
        val result = requireNotNull(run).result
        assertNull(result.launchRpm)
        assertNull(result.peakRpm)
        assertEquals(500L, result.zeroTo60Ms)
    }

    @Test fun queuedSpeedIsTooOldEvenWhenTheWallClockShowsNoDelay() {
        val at = now * 1_000_000L
        frame(0x130, 400, 6, now, consumed = at + 2_000_000_001L)
        assertEquals(PerformanceTimer.State.ARMED, timer.state.value)
        val speed = live.readings.value
        assertEquals(2000L, speed.speedAgeMs(now, at + 2_000_000_000L))
        assertNull(com.openrs.dash.data.DriveState.freshSpeedKph(speed, now, elapsedNow))
        assertNull(com.openrs.dash.data.DriveState.freshSpeedKph(speed, now, at - 1L))
    }

    @Test fun rpmFreshAtBothReceiptsCanExpireByTheTimeTheSpeedIsProcessed() {
        rpm(6400)
        val base = now * 1_000_000L
        now += 100
        frame(0x130, 400, 6, now, consumed = base + 2_000_000_001L)
        assertEquals(PerformanceTimer.State.RUNNING, timer.state.value)
        now += 500
        val run = frame(0x130, 16200, 6, now, consumed = base + 2_000_000_002L).finishedRun
        val result = requireNotNull(run).result
        assertNull(result.launchRpm)
        assertNull(result.peakRpm)
    }

    @Test fun sleepCannotCompressAGapIntoAWinningRun() {
        launch()
        val awake = (now + 500) * 1_000_000L
        now += 3500
        assertNull(frame(0x130, 16200, 6, now, awake, now * 1_000_000L).finishedRun)
        assertNull(timer.best60Ms.value)
        assertNull(timer.best100Ms.value)
        assertEquals(PerformanceTimer.State.IDLE, timer.state.value)
    }

    @Test fun splitsIncludeShortSleepAndIgnoreWallClockAdjustments() {
        launch()
        val time = now * 1_000_000L
        now += 600_000
        val run = frame(0x130, 16200, 6, now, time + 500_000_000, time + 1_350_000_000).finishedRun
        assertEquals(1350L, requireNotNull(run).result.zeroTo100Ms)
    }

    @Test fun sleepBetweenRestAndAJumpAtLaunchCancelsTheRun() {
        speed(0)
        val awake = (now + 20) * 1_000_000L
        now += 501
        frame(0x130, 950, 6, now, awake, now * 1_000_000L)
        assertEquals(PerformanceTimer.State.IDLE, timer.state.value)
    }

    @Test fun monotonicGapWinsEvenIfTheWallClockStepsBackward() {
        launch()
        val stop = (now + 2_000) * 1_000_000L + 1L
        now -= 10
        assertNull(frame(0x130, 16200, 6, now, stop).finishedRun)
        assertEquals(PerformanceTimer.State.IDLE, timer.state.value)
    }

    @Test fun rpmFreshAtReceiptButExpiredInQueueIsMissing() {
        rpm(6200, now - 2001)
        speed(0, now - 30)
        speed(4, now - 10)
        now += 40
        val result = requireNotNull(speed(162))
        assertNull(result.launchRpm)
        assertNull(result.peakRpm)
    }

    @Test fun laterRpmInTheSameMillisecondCannotBeUsedForLaunch() {
        speed(0)
        now += 10
        frame(0x090, 2800, 4, now, now * 1_000_000L + 1)
        speed(4)
        now += 100
        val result = requireNotNull(speed(162))
        assertNull(result.launchRpm)
        assertEquals(5600.0, requireNotNull(result.peakRpm), 0.0)
    }

    @Test fun continuingCanSavesTheSplitOnceWithoutWaitingForSpeedToReturn() {
        rpm(3200)
        launch()
        now += 1000
        speed(50)
        now += 1000
        speed(98)
        val results = (1..30).mapNotNull {
            now += 100
            val finished = rpm(6400).finishedRun
            if (it == 20) assertEquals(PerformanceTimer.State.RUNNING, timer.state.value)
            finished
        }
        live.newConnection(LiveTelemetry.Start.AUTOMATIC)
        assertEquals(1, results.size)
        val saved = results.single()
        assertEquals(now - 900, saved.atMs)
        assertEquals(2000L, saved.result.zeroTo60Ms)
        assertNull(saved.result.zeroTo100Ms)
        assertEquals(3200.0, requireNotNull(saved.result.peakRpm), 0.0)
        assertNull(timer.result.value)
    }

    @Test fun continuingCanCancelsAnUnfinishedIntervalAtTheFirstLateReceipt() {
        launch()
        val at = now * 1_000_000L
        now += 2000
        assertNull(rpm(3500).finishedRun)
        assertEquals(PerformanceTimer.State.RUNNING, timer.state.value)
        assertNull(frame(0x090, 1750, 4, now, at + 2_000_000_001L).finishedRun)
        assertEquals(PerformanceTimer.State.IDLE, timer.state.value)
        assertNull(timer.best60Ms.value)
        assertNull(speed(162))
    }

    @Test fun backlogDoesNotCreateASpeedOutage() {
        launch()
        val launched = now
        now += 2100
        rpm(4000, launched + 500)
        assertEquals(PerformanceTimer.State.RUNNING, timer.state.value)
        val result = requireNotNull(speed(162, launched + 1900))
        assertEquals(1900L, result.zeroTo60Ms)
        assertEquals(1900L, result.zeroTo100Ms)
    }

    @Test fun gapAfterSixtyKeepsJustTheCompletedSplit() {
        rpm(3200)
        launch()
        now += 2000
        speed(98)
        // Entire bus silent. The next speed receipt closes the gap.
        now += 2001
        val result = requireNotNull(speed(162))
        assertEquals(2000L, result.zeroTo60Ms)
        assertNull(result.zeroTo100Ms)
        assertNull(timer.best100Ms.value)
        assertEquals(3200.0, requireNotNull(result.peakRpm), 0.0)
    }

    @Test fun timeComesFromSpeedReceiptsEvenWhenTheCollectorCatchesUpInOneBatch() {
        speed(0, now - 1900)
        speed(4, now - 1750)
        speed(98, now - 500)
        val result = requireNotNull(speed(162))
        assertEquals(1250L, result.zeroTo60Ms)
        assertEquals(1750L, result.zeroTo100Ms)
    }
}
