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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.openrs.dash.can.CanDecoder
import com.openrs.dash.can.EscCommand
import com.openrs.dash.can.FirmwareCommandSender
import com.openrs.dash.data.DriveMode
import com.openrs.dash.data.EscStatus
import com.openrs.dash.data.VehicleState
import com.openrs.dash.ui.ModeStage
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.shadows.ShadowSystemClock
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

    private val snack = SnackbarHostState()

    private fun open(vs: VehicleState, sender: FirmwareCommandSender, dispatcher: kotlinx.coroutines.CoroutineDispatcher? = null): ComponentActivity {
        live = vs
        OpenRSDashApp.instance.liveTelemetry.showForTest(vs)
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        val c = Robolectric.buildActivity(ComponentActivity::class.java).setup().also { activities += it }
        c.get().setContent {
            Box(Modifier.fillMaxSize()) {
                val parent = rememberCoroutineScope { dispatcher ?: kotlin.coroutines.EmptyCoroutineContext }
                val session = androidx.compose.runtime.remember(parent) { com.openrs.dash.ui.ModeStageSession(parent).apply { show() } }
                androidx.activity.compose.BackHandler(enabled = session.open) { session.close() }
                ModeStage(vs = live, canControl = live.isConnected, firmwareApi = sender, snackbarHostState = snack,
                    scope = session.scope, onClose = { session.close(); closes++ })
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

    private fun tap(a: ComponentActivity, tag: String) {
        node(a, tag).config[SemanticsActions.OnClick].action!!.invoke()
        idleFrames(200)
    }

    private fun find(n: SemanticsNode, tag: String): SemanticsNode? =
        if (n.config.getOrNull(SemanticsProperties.TestTag) == tag) n else n.children.firstNotNullOfOrNull { find(it, tag) }

    /** Start-stop left the Mode stage for GARAGE's tile (the owner's decision, #799): nothing here shows or sends it. */
    @Test fun `the stage has no start-stop control, with the car's start-stop report in hand`() {
        val base = car(DriveMode.NORMAL, EscStatus.ON)
        val now = System.currentTimeMillis()
        val vs = CanDecoder.stampFresh(0x2D8, base, CanDecoder.decode(0x2D8, byteArrayOf(0x00, 0), base)!!, now)
        val a = open(vs, Recorder())
        assertNull(find(root(a), "startStopButton_ON"))
        assertNull(find(root(a), "startStopButton_OFF"))
        assertFalse(hasTextContaining(root(a), "start-stop"))
    }

    private fun hasTextContaining(n: SemanticsNode, part: String): Boolean =
        n.config.getOrNull(SemanticsProperties.Text)?.any { it.text.contains(part, ignoreCase = true) } == true ||
            n.config.getOrNull(SemanticsProperties.ContentDescription)?.any { it.contains(part, ignoreCase = true) } == true ||
            n.children.any { hasTextContaining(it, part) }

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

    @Test fun `an ESC request the app refuses is in the event log with no command`() = withEventLog { h ->
        val a = open(car(DriveMode.NORMAL, EscStatus.OFF), com.openrs.dash.can.LoggedCommandSender(Recorder()))
        OpenRSDashApp.instance.liveTelemetry.showForTest(car(DriveMode.NORMAL, EscStatus.UNKNOWN))   // the car's report is gone by the send
        tap(a, "escButton_ON")
        val events = h.events()
        assertEquals("nothing was sent", listOf("ui", "cmd.result"), events.map { it.getString("k") })
        assertEquals("refused", events[1].getString("outcome")); assertFalse(events[1].has("id"))
    }

    @Test fun `two same-frame mode taps cannot start concurrent attempts`() = withEventLog { h ->
        val r = Recorder()
        val a = open(car(DriveMode.NORMAL, EscStatus.ON), com.openrs.dash.can.LoggedCommandSender(r))
        val first = node(a, "modeButton_TRACK").config[SemanticsActions.OnClick].action!!
        val second = node(a, "modeButton_DRIFT").config[SemanticsActions.OnClick].action!!
        first.invoke()
        second.invoke()
        idleFrames(300)
        assertEquals(listOf(DriveMode.TRACK.toFirmwareInt()), r.drive)
        assertEquals(1, h.events().count { it.getString("k") == "ui" })
    }

    @Test fun `a timeout leaves the cause open and never invites another send`() = withEventLog { h ->
        val r = Recorder()
        val dispatcher = kotlinx.coroutines.test.StandardTestDispatcher()
        val a = open(car(DriveMode.NORMAL, EscStatus.ON), com.openrs.dash.can.LoggedCommandSender(r), dispatcher)
        tap(a, "modeButton_TRACK")
        dispatcher.scheduler.advanceUntilIdle()
        val result = h.events().single { it.getString("k") == "cmd.result" }
        assertEquals("not-confirmed", result.getString("outcome"))
        assertEquals("Track not confirmed. Check the car’s display.", snack.currentSnackbarData?.visuals?.message)
        assertEquals(1, r.drive.size)
    }

    @Test fun `a matching report during a request cannot establish who changed the mode`() = withEventLog { h ->
        val r = Recorder()
        val dispatcher = kotlinx.coroutines.test.StandardTestDispatcher()
        val a = open(car(DriveMode.SPORT, EscStatus.ON), com.openrs.dash.can.LoggedCommandSender(r), dispatcher)
        tap(a, "modeButton_NORMAL")
        dispatcher.scheduler.runCurrent()
        val report = car(DriveMode.NORMAL, EscStatus.ON).markFresh("driveMode", CanDecoder.MODE_RUN_PREV_TAG,
            CanDecoder.modeRunTag(DriveMode.NORMAL), now = System.currentTimeMillis() + 1)
        OpenRSDashApp.instance.liveTelemetry.showForTest(report)
        live = report
        dispatcher.scheduler.advanceUntilIdle()
        val events = h.events()
        val result = events.single { it.getString("k") == "cmd.result" }
        assertEquals(events.first { it.getString("k") == "ui" }.getLong("tap"), result.getLong("tap"))
        assertEquals("confirmed", result.getString("outcome"))
        assertEquals("Vehicle state observed, origin unknown", result.optString("detail"))
        assertEquals("Car reported Normal. Origin unknown.", snack.currentSnackbarData?.visuals?.message)
        assertEquals(1, r.drive.size)
    }

    @Test fun `closing before dispatch records a single abandoned tap and sends nothing`() = withEventLog { h ->
        val r = Recorder()
        val dispatcher = kotlinx.coroutines.test.StandardTestDispatcher()
        val a = open(car(DriveMode.NORMAL, EscStatus.ON), com.openrs.dash.can.LoggedCommandSender(r), dispatcher)
        tap(a, "modeButton_TRACK")
        activities.forEach { it.pause().stop().destroy() }
        activities.clear()
        dispatcher.scheduler.advanceUntilIdle()
        val events = h.events()
        assertEquals(listOf("ui", "cmd.result"), events.map { it.getString("k") })
        assertEquals(events.first().getLong("tap"), events.last().getLong("tap"))
        assertEquals("abandoned", events.last().getString("outcome"))
        assertTrue(r.drive.isEmpty())
    }

    @Test fun `an earlier ESC message cannot release a newer request`() {
        val r = Recorder()
        val dispatcher = kotlinx.coroutines.test.StandardTestDispatcher()
        val known = car(DriveMode.NORMAL, EscStatus.ON)
        val a = open(known, r, dispatcher)
        val live = OpenRSDashApp.instance.liveTelemetry
        live.showForTest(known.copy(escStatus = EscStatus.UNKNOWN))
        tap(a, "escButton_PARTIAL")
        dispatcher.scheduler.runCurrent()
        val refusal = requireNotNull(snack.currentSnackbarData)
        assertTrue(r.esc.isEmpty())
        assertEquals("ESC state unknown — nothing sent", refusal.visuals.message)
        live.showForTest(known)
        tap(a, "escButton_PARTIAL")
        dispatcher.scheduler.runCurrent()
        assertEquals(1, r.esc.size)
        refusal.dismiss()
        dispatcher.scheduler.runCurrent()
        idleFrames(200)
        assertTrue(disabled(a, "modeButton_TRACK"))
        // The command deadline reads Android elapsed time, not the coroutine scheduler. Draining only
        // the latter spins forever in Robolectric. Advance both clocks together with a finite budget.
        val window = EscCommand.windowMs(EscStatus.ON, EscStatus.PARTIAL)
        var remaining = window
        while (remaining > 0) {
            val step = remaining.coerceAtMost(100L)
            ShadowSystemClock.advanceBy(Duration.ofMillis(step))
            dispatcher.scheduler.advanceTimeBy(step)
            dispatcher.scheduler.runCurrent()
            remaining -= step
        }
        idleFrames(200)
        assertFalse("the newer request releases at its deadline", disabled(a, "modeButton_TRACK"))
        assertEquals("Adapter accepted ESC Sport, but the car reports ESC Normal", snack.currentSnackbarData?.visuals?.message)
        assertEquals(listOf(EscStatus.PARTIAL.firmwareMode), r.esc)
    }

    @Test fun `closing before ESC dispatch records a single abandoned tap and sends nothing`() = withEventLog { h ->
        val r = Recorder()
        val dispatcher = kotlinx.coroutines.test.StandardTestDispatcher()
        val a = open(car(DriveMode.NORMAL, EscStatus.ON), com.openrs.dash.can.LoggedCommandSender(r), dispatcher)
        tap(a, "escButton_PARTIAL")
        activities.forEach { it.pause().stop().destroy() }
        activities.clear()
        dispatcher.scheduler.advanceUntilIdle()
        val events = h.events()
        assertEquals(listOf("ui", "cmd.result"), events.map { it.getString("k") })
        assertEquals(events.first().getLong("tap"), events.last().getLong("tap"))
        assertEquals("abandoned", events.last().getString("outcome"))
        assertTrue(r.esc.isEmpty())
    }

    @Test fun `Back cancels before the exit animation disposes the stage`() = withEventLog { h ->
        val r = Recorder()
        val dispatcher = kotlinx.coroutines.test.StandardTestDispatcher()
        val a = open(car(DriveMode.NORMAL, EscStatus.ON), com.openrs.dash.can.LoggedCommandSender(r), dispatcher)
        node(a, "modeButton_TRACK").config[SemanticsActions.OnClick].action!!.invoke()
        a.onBackPressedDispatcher.onBackPressed()
        dispatcher.scheduler.advanceUntilIdle()
        assertTrue(r.drive.isEmpty())
        assertEquals(listOf("ui", "cmd.result"), h.events().map { it.getString("k") })
        assertEquals("abandoned", h.events().last().getString("outcome"))
    }
}
