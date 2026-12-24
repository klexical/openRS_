package com.openrs.dash

import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.openrs.dash.can.CanDecoder
import com.openrs.dash.can.FirmwareCommandSender
import com.openrs.dash.can.FirmwareStartStop
import com.openrs.dash.data.AutoStopRecord
import com.openrs.dash.data.AutoStopWatch
import com.openrs.dash.data.DriveMode
import com.openrs.dash.data.EscStatus
import com.openrs.dash.data.StartStop
import com.openrs.dash.can.StartStopCommand
import com.openrs.dash.diagnostics.CarControl
import com.openrs.dash.diagnostics.CommandLog
import com.openrs.dash.data.VehicleState
import com.openrs.dash.ui.StartStopRules
import com.openrs.dash.ui.StartStopTile
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowChoreographer
import java.time.Duration

/**
 * GARAGE's start-stop tile on the production composable ([StartStopTile]) with a recording command sender (no adapter),
 * #642's rules in their new place (#799): one tap each way, only on what 0x2D8 reports while it keeps arriving; the
 * selected option is the car's switch report; the line under the divider is what [AutoStopRecord] has counted.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w360dp-h720dp-xxhdpi", application = OpenRSDashApp::class)
class StartStopTileTest {

    private class Recorder : FirmwareCommandSender {
        val startStop = mutableListOf<Boolean>()
        override suspend fun setDriveMode(mode: Int): Result<Unit> = Result.success(Unit)
        override suspend fun setEscMode(mode: Int): Result<Unit> = Result.success(Unit)
        override suspend fun setStartStop(on: Boolean): Result<Unit> { startStop += on; return Result.success(Unit) }
    }

    private val activities = mutableListOf<org.robolectric.android.controller.ActivityController<ComponentActivity>>()

    @Before fun noRecord() = AutoStopRecord.resetForTest()

    @After fun tearDown() {
        activities.forEach { it.pause().stop().destroy() }
        activities.clear()
        OpenRSDashApp.instance.liveTelemetry.showForTest(VehicleState())
        repeat(8) { idle(16) }
        AutoStopRecord.resetForTest()
    }

    private fun idle(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    private fun idleFrames(totalMs: Long) = repeat((totalMs / 16).toInt()) { idle(16) }

    /** What the tile is shown; a test changes it (another frame arriving). */
    private var live by mutableStateOf(VehicleState())

    private fun open(vs: VehicleState, sender: FirmwareCommandSender, startStopFirmware: Boolean = true): ComponentActivity {
        live = vs
        OpenRSDashApp.instance.liveTelemetry.showForTest(vs)
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        val c = Robolectric.buildActivity(ComponentActivity::class.java).setup().also { activities += it }
        c.get().setContent {
            val snack = remember { SnackbarHostState() }
            Box(Modifier.fillMaxSize()) {
                StartStopTile(vs = live, canControl = live.isConnected, firmwareApi = sender, startStopSupported = startStopFirmware,
                    snackbarHostState = snack, wallClock = { wallMs })
            }
        }
        idleFrames(400)
        return c.get()
    }

    private fun root(a: ComponentActivity): SemanticsNode {
        val compose = a.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as ViewGroup
        return (compose.getChildAt(0) as ViewRootForTest).semanticsOwner.unmergedRootSemanticsNode
    }

    private fun node(a: ComponentActivity, tag: String): SemanticsNode {
        fun find(n: SemanticsNode): SemanticsNode? =
            if (n.config.getOrNull(SemanticsProperties.TestTag) == tag) n else n.children.firstNotNullOfOrNull { find(it) }
        return assertNotNull("no node $tag", find(root(a))).let { find(root(a))!! }
    }

    private fun disabled(a: ComponentActivity, tag: String) = node(a, tag).config.contains(SemanticsProperties.Disabled)
    private fun selected(a: ComponentActivity, tag: String) = node(a, tag).config.getOrNull(SemanticsProperties.Selected) == true

    /** A real finger: down at the node's centre, held [holdMs], then up. */
    private fun press(a: ComponentActivity, tag: String, holdMs: Long) {
        val b = node(a, tag).boundsInWindow
        val x = b.center.x; val y = b.center.y
        val root = a.window.decorView
        val t = SystemClock.uptimeMillis()
        root.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y, 0))
        idleFrames(holdMs)
        val t2 = SystemClock.uptimeMillis()
        root.dispatchTouchEvent(MotionEvent.obtain(t, t2, MotionEvent.ACTION_UP, x, y, 0))
        idleFrames(200)
    }

    private fun car(mode: DriveMode, esc: EscStatus) = VehicleState(isConnected = true, driveMode = mode, escStatus = esc)

        private fun tap(a: ComponentActivity, tag: String) {
        node(a, tag).config[SemanticsActions.OnClick].action!!.invoke()
        idleFrames(200)
    }
    /** The tile's wall clock: fixed, so a 0x2D8 frame stamped at it stays fresh however long the render takes. */
    private var wallMs = 1_700_000_000_000L
    /** The car after one 0x2D8 frame through the production decode and stamping; null = no 0x2D8 on this connection. */
    private fun withStartStop(latched: Boolean?): VehicleState {
        val base = car(DriveMode.NORMAL, EscStatus.ON)
        if (latched == null) return base
        val decoded = CanDecoder.decode(0x2D8, byteArrayOf(if (latched) 0x80.toByte() else 0x00, 0), base)!!
        return CanDecoder.stampFresh(0x2D8, base, decoded, wallMs)
    }

    @Test fun `0x2D8 stopped with the link up - the held state is unknown, buttons off, nothing sends (#748)`() {
        val r = Recorder()
        val a = open(withStartStop(latched = true), r)
        assertFalse(disabled(a, "startStopButton_ON"))
        assertTrue("the car's report is shown while it arrives", hasText(root(a), "SWITCH OFF"))
        wallMs += StartStop.FRESH_MS + 100L          // no 0x2D8 frame since
        live = live.copy(rpm = 900.0)                // any other frame recomposes the tile
        idleFrames(40)
        assertTrue(disabled(a, "startStopButton_ON"))
        assertTrue(disabled(a, "startStopButton_OFF"))
        assertFalse("a held report is not shown as the car's", hasText(root(a), "SWITCH OFF"))
        press(a, "startStopButton_ON", 60)
        assertEquals(emptyList<Boolean>(), r.startStop)
    }

    @Test fun `start-stop on - one tap on OFF sends off`() {
        val r = Recorder()
        val a = open(withStartStop(latched = false), r)
        tap(a, "startStopButton_OFF")
        assertEquals(listOf(false), r.startStop)
    }

    @Test fun `start-stop off - one tap on ON sends on`() {
        val r = Recorder()
        val a = open(withStartStop(latched = true), r)
        tap(a, "startStopButton_ON")
        assertEquals(listOf(true), r.startStop)
    }

    @Test fun `start-stop off - a tap on OFF sends off to save the choice (the adapter presses nothing)`() {
        val r = Recorder()
        val a = open(withStartStop(latched = true), r)
        assertFalse("the reported state saves the choice", disabled(a, "startStopButton_OFF"))
        tap(a, "startStopButton_OFF")
        assertEquals(listOf(false), r.startStop)
    }

    @Test fun `start-stop unknown (no 0x2D8) - both buttons off, nothing sends`() {
        val r = Recorder()
        val a = open(withStartStop(latched = null), r)
        assertTrue(disabled(a, "startStopButton_ON"))
        assertTrue(disabled(a, "startStopButton_OFF"))
        press(a, "startStopButton_OFF", 60)
        assertEquals(emptyList<Boolean>(), r.startStop)
    }

    @Test fun `firmware without the start-stop command - buttons off, says which firmware it needs`() {
        val r = Recorder()
        val a = open(withStartStop(latched = false), r, startStopFirmware = false)
        assertTrue(disabled(a, "startStopButton_OFF"))
        assertTrue(disabled(a, "startStopButton_ON"))
        press(a, "startStopButton_OFF", 60)
        assertEquals(emptyList<Boolean>(), r.startStop)
        assertTrue("the firmware line is shown", hasText(root(a), FirmwareStartStop.NEEDS_FIRMWARE))
        assertFalse("no claim that a choice is kept", hasText(root(a), StartStopRules.KEEP_NOTE))
    }

    private fun hasText(n: SemanticsNode, text: String): Boolean =
        n.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true || n.children.any { hasText(it, text) }

    @Test fun `not connected - start-stop buttons off whatever the last report`() {
        val r = Recorder()
        val a = open(withStartStop(latched = false).copy(isConnected = false), r)
        assertTrue(disabled(a, "startStopButton_OFF"))
        assertTrue(disabled(a, "startStopButton_ON"))
    }

    @Test fun `the selected option is the car's switch report, and the line names the switch`() {
        val a = open(withStartStop(latched = true), Recorder())
        assertTrue(selected(a, "startStopButton_OFF")); assertFalse(selected(a, "startStopButton_ON"))
        assertTrue(hasText(root(a), "SWITCH OFF"))
        live = withStartStop(latched = false)
        idleFrames(40)
        assertTrue(selected(a, "startStopButton_ON")); assertFalse(selected(a, "startStopButton_OFF"))
        assertTrue(hasText(root(a), "SWITCH ON"))
    }

    @Test fun `what was seen - not yet, then stops counted with the tune note, then an engine stop and restart as a count`() {
        val a = open(withStartStop(latched = false), Recorder())
        assertTrue(hasText(root(a), "Engine auto-stop not seen yet on this car"))
        assertTrue(hasText(root(a), StartStopRules.KEEP_NOTE))
        AutoStopRecord.onEvent(AutoStopWatch.Event.Stop(standMs = 20_000, autoStops = 0))
        AutoStopRecord.onEvent(AutoStopWatch.Event.Stop(standMs = 9_000, autoStops = 0))
        idleFrames(40)
        assertTrue(hasText(root(a), "No engine auto-stop in 2 stops with the switch on. A tune can remove start-stop and leave the switch working."))
        AutoStopRecord.onEvent(AutoStopWatch.Event.AutoStop(offMs = 8_000, intoStandMs = 3_000, ignition = emptySet()))
        idleFrames(40)
        assertTrue(hasText(root(a), "Engine stopped and restarted 1 time in 2 stops with the switch on. A stall reads the same."))
        assertFalse("no tick, no verdict", hasText(root(a), "✓") || hasText(root(a), "Engine auto-stop seen on this car"))
    }

    private fun withEventLog(block: (EventLogHarness) -> Unit) {
        val h = EventLogHarness()
        h.start()
        try { block(h) } finally { h.close() }
    }

    @Test fun `a start-stop tap that changes nothing in the car is in the event log as already`() = withEventLog { h ->
        val a = open(withStartStop(latched = true), com.openrs.dash.can.LoggedCommandSender(Recorder()))
        tap(a, "startStopButton_OFF")
        val events = h.events()
        assertEquals(listOf("ui", "cmd.sent", "cmd.reply", "cmd.result"), events.map { it.getString("k") })
        assertEquals(listOf("startStop", "startStop", "startStop", "startStop"), events.map { it.getString("what") })
        assertEquals("off", events[0].getString("target")); assertEquals("already", events[3].getString("outcome"))
        assertEquals(events[1].getLong("id"), events[3].getLong("id"))
    }

    @Test fun `two same-frame start-stop taps share one pending attempt`() = withEventLog { h ->
        val r = Recorder()
        val a = open(withStartStop(latched = false), com.openrs.dash.can.LoggedCommandSender(r))
        val click = node(a, "startStopButton_OFF").config[SemanticsActions.OnClick].action!!
        click.invoke(); click.invoke()
        idleFrames(200)
        assertEquals(listOf(false), r.startStop)
        assertEquals(1, h.events().count { it.getString("k") == "ui" })
        assertEquals(0, h.events().count { it.getString("k") == "cmd.result" })
    }

    private fun switchReport(
        old: VehicleState, off: Boolean = false, elapsed: Long = SystemClock.elapsedRealtimeNanos(),
    ): VehicleState {
        val decoded = checkNotNull(CanDecoder.decode(0x2D8, byteArrayOf(if (off) 0x80.toByte() else 0, 0), old))
        return CanDecoder.stampFresh(0x2D8, old, decoded, wallMs, System.nanoTime(), elapsed)
    }

    private fun repeatedSwitch(): VehicleState {
        val first = switchReport(VehicleState(isConnected = true))
        org.robolectric.shadows.ShadowSystemClock.advanceBy(Duration.ofMillis(900))
        wallMs += 900
        return switchReport(first)
    }

    @Test fun repeatedReportExpiresOnElapsedTimeEvenAfterWallCorrection() {
        val car = repeatedSwitch()
        // Robolectric's advanceBy(Duration) rounds down to ms. Vary the transport
        // receipt by 1 ns and check both sides of the cutoff at the same observation.
        val at = SystemClock.elapsedRealtimeNanos()
        val earlier = switchReport(VehicleState(isConnected = true), elapsed = at - 1)
        org.robolectric.shadows.ShadowSystemClock.advanceBy(Duration.ofMillis(3000))
        wallMs += 2500
        assertEquals(3_000_000_000L, SystemClock.elapsedRealtimeNanos() - at)
        assertEquals(false, StartStop.reported(car, wallMs))
        assertEquals(null, StartStop.reported(earlier, wallMs))
        org.robolectric.shadows.ShadowSystemClock.advanceBy(Duration.ofMillis(1))
        assertEquals(null, StartStop.reported(car, wallMs))
    }

    @Test fun expiredSwitchCannotEnableTheTileOrSendAfterRollback() {
        val sender = Recorder()
        val car = repeatedSwitch()
        org.robolectric.shadows.ShadowSystemClock.advanceBy(Duration.ofMillis(3600))
        wallMs += 2600
        val a = open(car.copy(rpm = 950.0), sender)
        press(a, "startStopButton_OFF", 60L)
        assertEquals(emptyList<Boolean>(), sender.startStop)
        assertTrue(disabled(a, "startStopButton_OFF") && disabled(a, "startStopButton_ON"))
        live = switchReport(car)
        idleFrames(100)
        assertFalse(disabled(a, "startStopButton_OFF"))
    }

    @Test fun expiryWhileWaitingForGattRefusesTheQueuedSwitch() {
        val car = repeatedSwitch()
        BleCommandSendFailureTest().expireQueuedSwitch(car, { wallMs }) {
            org.robolectric.shadows.ShadowSystemClock.advanceBy(Duration.ofMillis(3600))
            wallMs += 2600
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun anExpiredPostSubmissionSwitchCannotConfirm() = kotlinx.coroutines.test.runTest {
        var car = repeatedSwitch()
        var writes = 0
        val sender = object : FirmwareCommandSender {
            override suspend fun setDriveMode(mode: Int) = error("wrong command")
            override suspend fun setEscMode(mode: Int) = error("wrong command")
            override suspend fun setStartStop(on: Boolean): Result<Unit> {
                writes++
                car = switchReport(car, off = true)
                org.robolectric.shadows.ShadowSystemClock.advanceBy(Duration.ofMillis(3600))
                return Result.success(Unit)
            }
        }
        val answer = com.openrs.dash.can.StartStopCommand.execute(sender, false, { car }, connectionId = { 1 },
            clock = { wallMs + testScheduler.currentTime }, supported = { true })
        assertEquals(1, writes)
        assertTrue("$answer", answer is com.openrs.dash.can.StartStopCommand.Outcome.NotConfirmed)
    }

    @Test fun expiredDuringCharacteristicPreparationPreventsActualStackSubmission() {
        val car = repeatedSwitch()
        BleCommandSendFailureTest().expireQueuedSwitch(car, { wallMs }, atStack = true) {
            org.robolectric.shadows.ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(3600))
            wallMs += 2600
        }
    }

    @Test fun aHeldReportAfterDisconnectCannotAuthorizeTheSwitch() {
        val car = repeatedSwitch().copy(isConnected = false)
        assertEquals(null, StartStop.reported(car, wallMs))
    }

    @Test fun elapsedOnlySwitchStampRejectsFutureReceiptAndRenewsOnFreshInput() {
        val base = VehicleState(isConnected = true)
        val at = SystemClock.elapsedRealtimeNanos()
        val decoded = checkNotNull(CanDecoder.decode(0x2D8, byteArrayOf(0, 0), base))
        val future = CanDecoder.stampFresh(0x2D8, base, decoded, wallMs, elapsedNanos = at + 1)
        assertEquals(null, StartStop.reported(future, wallMs))
        val current = CanDecoder.stampFresh(0x2D8, future, decoded, wallMs, elapsedNanos = at)
        assertEquals(false, StartStop.reported(current, wallMs))
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun watchAcrossSleep(asleepMs: Long) = kotlinx.coroutines.test.runTest {
        var car = repeatedSwitch()
        var writes = 0
        var woke = false
        val sender = object : FirmwareCommandSender {
            override suspend fun setDriveMode(mode: Int) = error("wrong command")
            override suspend fun setEscMode(mode: Int) = error("wrong command")
            override suspend fun setStartStop(on: Boolean): Result<Unit> {
                writes++
                assertFalse(on)
                return Result.success(Unit)
            }
        }
        // The adapter has already answered. An independently controlled awake clock advances
        // by only one poll. Every switch report following the simulated suspend is genuinely new.
        val answer = StartStopCommand.execute(sender, false, {
            if (writes > 0 && testScheduler.currentTime >= 100) {
                if (!woke) org.robolectric.shadows.ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(asleepMs))
                woke = true
                car = switchReport(car, off = true)
            }
            car
        }, connectionId = { 1 }, clock = { wallMs + testScheduler.currentTime }, supported = { true })
        assertTrue(woke)
        assertEquals(1, writes)
        if (asleepMs > StartStopCommand.WINDOW_MS) assertTrue("$answer", answer is StartStopCommand.Outcome.NotConfirmed)
        else assertTrue("$answer", answer is StartStopCommand.Outcome.Confirmed)
    }

    @Test fun freshSwitchAfterLongSuspendCannotConfirmExpiredRequest() = watchAcrossSleep(5000)
    @Test fun freshSwitchInsideWindowStillConfirmsAfterShortSuspend() = watchAcrossSleep(500)

    @Test fun sleepExpiresBothCommandAttributionsWithoutClockOrLinkChange() = withEventLog { h ->
        val sent = CommandLog.sent(CarControl.DRIVE_MODE, "Sport")
        val change = CommandLog.Change(CarControl.DRIVE_MODE, "Normal", "Sport")
        fun report(delay: Long) = CommandLog.changed(change, 0x123, "01", sent.tMs + delay, sent.nanos + delay * 1_000_000L)
        report(10)
        assertTrue(CommandLog.modeRequested(sent.nanos + 10_000_000L))
        org.robolectric.shadows.ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(20_001))
        report(20)
        val events = h.events().filter { it.getString("k") == "change" }
        assertEquals(listOf(true, false), events.map { it.has("req") })
        assertFalse(CommandLog.modeRequested(sent.nanos + 20_000_000L))
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun lateEscReportCannotConfirmAfterSleep() = kotlinx.coroutines.test.runTest {
        val api = object : FirmwareCommandSender {
            var writes = 0
            override suspend fun setDriveMode(mode: Int) = error("wrong command")
            override suspend fun setEscMode(mode: Int): Result<Unit> { writes++; return Result.success(Unit) }
        }
        val before = VehicleState(isConnected = true, escStatus = EscStatus.ON)
        var after = before
        val result = com.openrs.dash.can.EscCommand.execute(api, EscStatus.OFF, {
            if (testScheduler.currentTime >= 100 && after === before) {
                org.robolectric.shadows.ShadowSystemClock.simulateDeepSleep(Duration.ofSeconds(9))
                after = before.copy(escStatus = EscStatus.OFF)
                    .markFresh(CanDecoder.ESC_FRAME_TAG, CanDecoder.ESC_FRAME_PREV_TAG, now = wallMs + 99)
            }
            after
        }, connectionId = { 1 }, clock = { wallMs + testScheduler.currentTime })
        assertEquals(1, api.writes)
        assertTrue("$result", result is com.openrs.dash.can.EscCommand.Outcome.NotConfirmed)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun driveModeConfirmationCannotOutliveItsSettleAndWatchDeadline() = kotlinx.coroutines.test.runTest {
        val api = object : FirmwareCommandSender {
            var writes = 0
            override suspend fun setEscMode(mode: Int) = error("wrong command")
            override suspend fun setDriveMode(mode: Int): Result<Unit> { writes++; return Result.success(Unit) }
        }
        val target = DriveMode.NORMAL
        var car = VehicleState(isConnected = true, driveMode = DriveMode.SPORT)
        val answer = com.openrs.dash.can.executeDriveModeChange(api, target, car.driveMode, state = {
            if (testScheduler.currentTime >= 2000 && car.driveMode != target) {
                org.robolectric.shadows.ShadowSystemClock.simulateDeepSleep(Duration.ofSeconds(18))
                car = car.copy(driveMode = target).markFresh("driveMode", CanDecoder.modeRunTag(target),
                    CanDecoder.MODE_RUN_PREV_TAG, now = wallMs + 2000)
            }
            car
        }, connectionId = { 1 }, clock = { wallMs + testScheduler.currentTime }, firmwareLabel = { "synthetic" })
        assertEquals(1, api.writes)
        assertEquals(com.openrs.dash.can.DriveCommandResult.NoConfirmation, answer)
    }

    @Test fun attributionUsesReceiptInsteadOfTheTimeAQueuedFrameDrains() = withEventLog { h ->
        val t = SystemClock.elapsedRealtimeNanos()
        val sent = CommandLog.sent(CarControl.DRIVE_MODE, "Sport", elapsedNanos = t)
        val change = CommandLog.Change(CarControl.DRIVE_MODE, "Normal", "Sport")
        org.robolectric.shadows.ShadowSystemClock.simulateDeepSleep(Duration.ofSeconds(22))
        val deltas = listOf(-1L, 20_000_000_000L, 20_000_000_001L)
        val stamp = sent.nanos + 100_000_000L
        for (delta in deltas) CommandLog.changed(change, 0x123, "01", sent.tMs - 1, stamp, t + delta)
        val allowed = listOf(false, true, false)
        assertEquals(allowed, h.events().filter { it.getString("k") == "change" }.map { it.has("req") })
        assertEquals(allowed, deltas.map { CommandLog.modeRequested(stamp, t + it) })
        assertFalse(CommandLog.modeRequested(sent.nanos, t + 1))
    }

    @Test fun switchWindowStartsAtBleOkEvenBeforeTheWriteCallback() =
        BleCommandSendFailureTest().watchDelayedAnswer(false, false, 5_000, false)

    @Test fun modeWindowStartsAtBleOkEvenBeforeTheWriteCallback() =
        BleCommandSendFailureTest().watchDelayedAnswer(true, false, 18_000, false)

    @Test fun splitOkCannotReopenTheWindowOnLineCompletion() =
        BleCommandSendFailureTest().watchDelayedAnswer(false, false, 5_000, false, fragmented = true)

    @Test fun delayedContinuationConsumesPartOfTheSwitchWindow() =
        BleCommandSendFailureTest().watchDelayedAnswer(false, false, 3_000, false, matchAfterMs = 400, logged = false)

    @Test fun delayedContinuationAllowsTheOriginalHoldToFinish() =
        BleCommandSendFailureTest().watchDelayedAnswer(false, false, 3_000, true, matchAfterMs = 300)

    @Test fun aSlowSwitchAnswerStillAllowsConfirmation() =
        BleCommandSendFailureTest().watchDelayedAnswer(false, true, 5_000, true)

    @Test fun aSlowModeAnswerStillAllowsConfirmation() =
        BleCommandSendFailureTest().watchDelayedAnswer(true, true, 18_000, true)

    @Test fun modeSettleAlreadyElapsedAtContinuationIsNotRepeated() =
        BleCommandSendFailureTest().watchDelayedAnswer(true, false, 16_500, true, logged = false)

    @Test fun acceptedHttpAnswerCannotGainTimeDuringSocketClose() = closingSocket()
    @Test fun throwingCloseAfterOkCannotResurrectACommand() = closingSocket(failClose = true)
    @Test fun closeFailureCannotEraseAnInWindowOk() = closingSocket(failClose = true, sleep = false)
    @Test fun closeFailureWithoutAnyReplyStillWatchesOnce() = closingSocket(failClose = true, noAnswer = true)

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun closingSocket(failClose: Boolean = false, sleep: Boolean = true, noAnswer: Boolean = false) = kotlinx.coroutines.test.runTest {
        var car = repeatedSwitch()
        var writes = 0
        val socket = object : java.net.Socket() {
            override fun connect(endpoint: java.net.SocketAddress, timeout: Int) {}
            override fun getOutputStream() = java.io.ByteArrayOutputStream().also { writes++ }
            override fun getInputStream() = if (noAnswer) throw java.io.IOException("no answer") else
                "HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n".byteInputStream()
            override fun close() {
                super.close()
                if (sleep) org.robolectric.shadows.ShadowSystemClock.simulateDeepSleep(Duration.ofSeconds(5))
                if (failClose) throw java.io.IOException("close")
            }
        }
        val sender = object : FirmwareCommandSender {
            override suspend fun setDriveMode(mode: Int) = error("wrong command")
            override suspend fun setEscMode(mode: Int) = error("wrong command")
            override suspend fun setStartStop(on: Boolean) = com.openrs.dash.can.FirmwareApi.post(
                OpenRSDashApp.instance, "127.0.0.1", "{}", checkBusy = true) { socket }
        }
        val outcome = StartStopCommand.execute(sender, false, {
            if (socket.isClosed) car = switchReport(car, off = true)
            car
        }, connectionId = { 1 }, clock = { wallMs + testScheduler.currentTime }, supported = { true })
        assertEquals(1, writes)
        assertTrue(socket.isClosed)
        if (sleep && !noAnswer) assertTrue("$outcome", outcome is StartStopCommand.Outcome.NotConfirmed)
        else {
            assertTrue("$outcome", outcome is StartStopCommand.Outcome.Confirmed)
            assertEquals(if (noAnswer) com.openrs.dash.can.FirmwareFailure.NO_REPLY else null,
                (outcome as StartStopCommand.Outcome.Confirmed).unanswered)
        }
    }

    @Test fun closeCannotChangeARefusalBusyOrLockedIntoAnUnansweredCommand() = kotlinx.coroutines.test.runTest {
        val observed = mutableListOf<String>()
        for ((status, body) in listOf(403 to "", 200 to """{"busy":true}""", 200 to """{"locked":true}""")) {
            var writes = 0
            val socket = object : java.net.Socket() {
                override fun connect(endpoint: java.net.SocketAddress, timeout: Int) {}
                override fun getOutputStream() = java.io.ByteArrayOutputStream().also { writes++ }
                override fun getInputStream() =
                    "HTTP/1.1 $status test\r\nContent-Length: ${body.length}\r\n\r\n$body".byteInputStream()
                override fun close() {
                    super.close()
                    throw java.io.IOException("close")
                }
            }
            val result = com.openrs.dash.can.FirmwareApi.post(OpenRSDashApp.instance, "127.0.0.1", "{}", true) { socket }
            assertEquals(1, writes)
            assertTrue(socket.isClosed)
            val error = checkNotNull(result.exceptionOrNull())
            observed += if (error is com.openrs.dash.can.BusyException) "busy" else com.openrs.dash.can.FirmwareFailure.textOf(error)
        }
        assertEquals(listOf(com.openrs.dash.can.FirmwareFailure.http(403), "busy",
            com.openrs.dash.can.FirmwareFailure.LINK_DEFAULTS), observed)
    }
}
