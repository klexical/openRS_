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
}
