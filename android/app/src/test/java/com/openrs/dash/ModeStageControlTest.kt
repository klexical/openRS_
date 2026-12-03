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
import com.openrs.dash.data.DriveMode
import com.openrs.dash.data.EscStatus
import com.openrs.dash.data.StartStop
import com.openrs.dash.ui.ModeStageRules
import com.openrs.dash.can.FirmwareStartStop
import com.openrs.dash.data.VehicleState
import com.openrs.dash.ui.ModeStage
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowChoreographer
import java.time.Duration

/**
 * The Mode stage's controls on the production composable ([ModeStage]) with a recording command sender (no adapter):
 * - one tap on a mode sends exactly one drive-mode command; the other modes stay inert while it waits (#252);
 * - ESC Off is a 1 s hold (owner rule): a tap or a shorter press sends nothing, a 1 s press sends Off; TalkBack's
 *   double-tap-and-hold sends Off, its double-tap only explains;
 * - back to safer is one tap: ESC Normal from Off;
 * - not connected: nothing is tappable, nothing is sent, and the badge says mode and ESC are unknown.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w360dp-h720dp-xxhdpi", application = OpenRSDashApp::class)
class ModeStageControlTest {

    private class Recorder : FirmwareCommandSender {
        val drive = mutableListOf<Int>()
        val esc = mutableListOf<Int>()
        val startStop = mutableListOf<Boolean>()
        override suspend fun setDriveMode(mode: Int): Result<Unit> { drive += mode; return Result.success(Unit) }
        override suspend fun setEscMode(mode: Int): Result<Unit> { esc += mode; return Result.success(Unit) }
        override suspend fun setStartStop(on: Boolean): Result<Unit> { startStop += on; return Result.success(Unit) }
    }

    private val activities = mutableListOf<org.robolectric.android.controller.ActivityController<ComponentActivity>>()

    @After fun tearDown() {
        activities.forEach { it.pause().stop().destroy() }
        activities.clear()
        OpenRSDashApp.instance.liveTelemetry.showForTest(VehicleState())
        repeat(8) { idle(16) }
    }

    private fun idle(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    private fun idleFrames(totalMs: Long) = repeat((totalMs / 16).toInt()) { idle(16) }

    /** What the stage is shown; a test changes it mid-gesture (the link dropping). */
    private var live by mutableStateOf(VehicleState())
    /** How often the stage asked to be closed. */
    private var closes = 0

    /** A real finger dragged from ([x], [fromY]) to [toY] in 10 steps, then lifted. */
    private fun drag(a: ComponentActivity, x: Float, fromY: Float, toY: Float) {
        val root = a.window.decorView
        val t = SystemClock.uptimeMillis()
        root.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, fromY, 0))
        for (i in 1..10) {
            idleFrames(16)
            root.dispatchTouchEvent(MotionEvent.obtain(t, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, x, fromY + (toY - fromY) * i / 10f, 0))
        }
        idleFrames(16)
        root.dispatchTouchEvent(MotionEvent.obtain(t, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x, toY, 0))
        idleFrames(300)
    }

    @Test fun `a swipe up closes the stage, a swipe down does not, and neither sends a command`() {
        val r = Recorder()
        val a = open(car(DriveMode.SPORT, EscStatus.ON), r)
        val b = node(a, "modeStage").boundsInWindow
        drag(a, b.center.x, b.top + b.height * 0.3f, b.top + b.height * 0.8f)
        assertEquals("a swipe down leaves it open", 0, closes)
        // From the end of the stage's own scrolling: the first swipe up may scroll it there, the next has nothing to scroll
        repeat(3) { if (closes == 0) drag(a, b.center.x, b.top + b.height * 0.8f, b.top + b.height * 0.2f) }
        assertEquals("a swipe up with nothing left to scroll closes it", 1, closes)
        assertEquals(emptyList<Int>(), r.drive); assertEquals(emptyList<Int>(), r.esc)
    }

    private fun open(vs: VehicleState, sender: FirmwareCommandSender, startStopFirmware: Boolean = true): ComponentActivity {
        live = vs
        OpenRSDashApp.instance.liveTelemetry.showForTest(vs)
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        val c = Robolectric.buildActivity(ComponentActivity::class.java).setup().also { activities += it }
        c.get().setContent {
            val snack = remember { SnackbarHostState() }
            Box(Modifier.fillMaxSize()) {
                ModeStage(vs = live, canControl = live.isConnected, firmwareApi = sender, snackbarHostState = snack,
                    startStopSupported = startStopFirmware, onClose = { closes++ }, wallClock = { wallMs })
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

    @Test fun `one tap on a mode sends one command, and the other modes wait`() {
        val r = Recorder()
        val a = open(car(DriveMode.SPORT, EscStatus.ON), r)
        assertTrue("the current mode is not a button to press", disabled(a, "modeButton_SPORT"))
        press(a, "modeButton_TRACK", 60)
        assertEquals(listOf(DriveMode.TRACK.toFirmwareInt()), r.drive)
        assertTrue("while the car confirms, another mode can't be sent", disabled(a, "modeButton_DRIFT"))
        press(a, "modeButton_DRIFT", 60)
        assertEquals(1, r.drive.size)
    }

    @Test fun `ESC Off - a tap or a short press sends nothing, a 1 s hold sends Off`() {
        val r = Recorder()
        val a = open(car(DriveMode.TRACK, EscStatus.PARTIAL), r)
        press(a, "escButton_OFF", 60)
        press(a, "escButton_OFF", 600)
        assertEquals("nothing before 1 s", emptyList<Int>(), r.esc)
        press(a, "escButton_OFF", 1_200)
        assertEquals(listOf(EscStatus.OFF.firmwareMode), r.esc)
    }

    @Test fun `ESC Off with TalkBack - double-tap explains, double-tap and hold sends Off`() {
        val r = Recorder()
        val a = open(car(DriveMode.SPORT, EscStatus.ON), r)
        node(a, "escButton_OFF").config[SemanticsActions.OnClick].action!!.invoke()
        idleFrames(100)
        assertEquals(emptyList<Int>(), r.esc)
        node(a, "escButton_OFF").config[SemanticsActions.OnLongClick].action!!.invoke()
        idleFrames(100)
        assertEquals(listOf(EscStatus.OFF.firmwareMode), r.esc)
    }

    @Test fun `back to safer is one tap - ESC Normal from Off`() {
        val r = Recorder()
        val a = open(car(DriveMode.TRACK, EscStatus.OFF), r)
        press(a, "escButton_ON", 60)
        assertEquals(listOf(EscStatus.ON.firmwareMode), r.esc)
    }

    @Test fun `ESC unknown - no ESC button sends`() {
        val r = Recorder()
        val a = open(car(DriveMode.NORMAL, EscStatus.UNKNOWN), r)
        for (tag in listOf("escButton_ON", "escButton_PARTIAL", "escButton_OFF")) assertTrue(tag, disabled(a, tag))
        press(a, "escButton_OFF", 1_200)
        press(a, "escButton_PARTIAL", 60)
        assertEquals(emptyList<Int>(), r.esc)
    }

    @Test fun `not connected - nothing sends and the badge claims nothing`() {
        val r = Recorder()
        val a = open(VehicleState(isConnected = false, driveMode = DriveMode.TRACK, escStatus = EscStatus.OFF), r)
        for (m in listOf("NORMAL", "SPORT", "TRACK", "DRIFT")) assertTrue(m, disabled(a, "modeButton_$m"))
        press(a, "modeButton_NORMAL", 60)
        press(a, "escButton_ON", 60)
        assertEquals(emptyList<Int>(), r.drive)
        assertEquals(emptyList<Int>(), r.esc)
        assertEquals(listOf("Not connected. Mode and ESC unknown"),
            node(a, "modeStageBadge").config.getOrNull(SemanticsProperties.ContentDescription))
    }

    /** #787 (UI review item 15, the owner): no line under the badge while connected; Ford's use line sat over the title. */
    @Test fun `connected - no use line under the badge, in any mode`() {
        for (m in listOf(DriveMode.NORMAL, DriveMode.SPORT, DriveMode.TRACK, DriveMode.DRIFT)) {
            val a = open(car(m, EscStatus.ON), Recorder())
            fun texts(n: SemanticsNode): List<String> =
                (n.config.getOrNull(SemanticsProperties.Text)?.map { it.text } ?: emptyList()) + n.children.flatMap { texts(it) }
            val shown = texts(root(a))
            for (use in listOf("ON-ROAD DRIVING", "SPIRITED ON-ROAD DRIVING", "TRACK USE ONLY", "CONTROLLED OVERSTEER"))
                assertTrue("$m: '$use' in $shown", shown.none { it.contains(use) })
        }
    }

    @Test fun `connection drops mid hold - ESC Off is not sent`() {
        val r = Recorder()
        val a = open(car(DriveMode.TRACK, EscStatus.PARTIAL), r)
        val b = node(a, "escButton_OFF").boundsInWindow
        val root = a.window.decorView
        val t = SystemClock.uptimeMillis()
        root.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, b.center.x, b.center.y, 0))
        idleFrames(400)
        live = live.copy(isConnected = false)
        idleFrames(1_200)
        root.dispatchTouchEvent(MotionEvent.obtain(t, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, b.center.x, b.center.y, 0))
        idleFrames(200)
        assertEquals("the hold must not outlive the connection", emptyList<Int>(), r.esc)
    }

    // ── Start-stop (#642): one tap each way, only to change what 0x2D8 reports ─────────────────────────────────────
    private fun tap(a: ComponentActivity, tag: String) {
        node(a, tag).config[SemanticsActions.OnClick].action!!.invoke()
        idleFrames(200)
    }
    /** The stage's wall clock: fixed, so a 0x2D8 frame stamped at it stays fresh however long the render takes. */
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
        assertTrue("the car's report is shown while it arrives", hasText(root(a), "Car reports start-stop off"))
        wallMs += StartStop.FRESH_MS + 100L          // no 0x2D8 frame since
        live = live.copy(rpm = 900.0)                // any other frame recomposes the stage
        idleFrames(40)
        assertTrue(disabled(a, "startStopButton_ON"))
        assertTrue(disabled(a, "startStopButton_OFF"))
        assertFalse("a held report is not shown as the car's", hasText(root(a), "Car reports start-stop off"))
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
        assertFalse("no claim that a choice is kept", hasText(root(a), ModeStageRules.START_STOP_KEEP_NOTE))
    }

    private fun hasText(n: SemanticsNode, text: String): Boolean =
        n.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true || n.children.any { hasText(it, text) }

    @Test fun `not connected - start-stop buttons off whatever the last report`() {
        val r = Recorder()
        val a = open(withStartStop(latched = false).copy(isConnected = false), r)
        assertTrue(disabled(a, "startStopButton_OFF"))
        assertTrue(disabled(a, "startStopButton_ON"))
    }

    // ── #252: the event log holds what the driver asked and what came of it ───────────────────────────────────────────

    private fun withEventLog(block: (EventLogHarness) -> Unit) {
        val h = EventLogHarness()
        h.start()
        try { block(h) } finally { h.close() }
    }

    @Test fun `a mode tap is in the event log with its command, and closing the stage mid-wait reads abandoned`() = withEventLog { h ->
        val a = open(car(DriveMode.SPORT, EscStatus.ON), com.openrs.dash.can.LoggedCommandSender(Recorder()))
        press(a, "modeButton_TRACK", 60)
        val sent = h.events()
        assertEquals(listOf("ui", "cmd.sent", "cmd.reply"), sent.map { it.getString("k") })
        assertEquals(listOf("driveMode", "driveMode", "driveMode"), sent.map { it.getString("what") })
        assertEquals("Track", sent[0].getString("target")); assertEquals("Track", sent[1].getString("target"))
        assertEquals("the command names the tap it answers", sent[0].getLong("tap"), sent[1].getLong("tap"))
        assertTrue(sent[2].getBoolean("ok"))
        // The stage goes away during the wait for the car: no verdict is given (owner's rule), and the log says so
        activities.forEach { it.pause().stop().destroy() }
        activities.clear()
        repeat(8) { idle(16) }
        val result = h.events().last()
        assertEquals("cmd.result", result.getString("k")); assertEquals("abandoned", result.getString("outcome"))
        assertEquals(sent[0].getLong("tap"), result.getLong("tap")); assertEquals(sent[1].getLong("id"), result.getLong("id"))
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

    @Test fun `an ESC request the app refuses is in the event log with no command`() = withEventLog { h ->
        val a = open(car(DriveMode.NORMAL, EscStatus.OFF), com.openrs.dash.can.LoggedCommandSender(Recorder()))
        OpenRSDashApp.instance.liveTelemetry.showForTest(car(DriveMode.NORMAL, EscStatus.UNKNOWN))   // the car's report is gone by the send
        tap(a, "escButton_ON")
        val events = h.events()
        assertEquals("nothing was sent", listOf("ui", "cmd.result"), events.map { it.getString("k") })
        assertEquals("refused", events[1].getString("outcome")); assertFalse(events[1].has("id"))
    }
}
