package com.openrs.dash

import android.os.Looper
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.openrs.dash.can.CanDecoder
import com.openrs.dash.data.EscStatus
import com.openrs.dash.data.LaunchControl
import com.openrs.dash.data.VehicleState
import com.openrs.dash.ui.AppHeader
import com.openrs.dash.ui.DrivePage
import com.openrs.dash.ui.LinkUi
import com.openrs.dash.ui.GaragePage
import com.openrs.dash.ui.LocalWallClock
import com.openrs.dash.ui.UserPrefs
import org.junit.Assert.assertEquals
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
 * #289, REQ-rc8-launch-control-reference (AUDIT.md r2 §3; owner: "Show "LC" this is what the car natively shows."): the
 * production header, DRIVE and GARAGE, read by what they say on screen and to TalkBack.
 * - One small "LC", from 0x420 byte 6 bit 2 in a documented frame, only while that frame is fresh on this connection.
 * - Never "ON" or "ENGAGED", and nothing from 0x225 (MS-CAN per DigiCluster).
 * - GARAGE shows no 0x731 probe state (ARMED / STANDBY / RPM), and has no Auto Start-Stop row (owner: "Drop the row").
 * Frames are synthetic; they go through the real decoder and stamping (CanDecoder.decode + stampFresh, as LinkSession does).
 */
@RunWith(RobolectricTestRunner::class)
// DrivePage and GaragePage read OpenRSDashApp.instance: start the app here, or the class passes only after another one has
@Config(qualifiers = "w411dp-h914dp-xxhdpi", application = OpenRSDashApp::class)
class LaunchControlDisplayTest {
    @Before fun reset() { CanDecoder.resetSessionState() }

    private val now get() = System.currentTimeMillis()

    /** A documented 0x420 detail: byte 6 = 0x11 (Sport / Track) with or without the LC bit, byte 7 0xCC (Sport). */
    private fun f420(lc: Boolean) = ByteArray(8).also { it[6] = (0x11 or if (lc) 0x04 else 0).toByte(); it[7] = 0xCC.toByte() }
    private fun f225(on: Boolean) = ByteArray(8).also { it[5] = (if (on) 0x08 else 0).toByte() }

    private fun feed(vs: VehicleState, id: Int, data: ByteArray, at: Long): VehicleState {
        val decoded = CanDecoder.decode(id, data, vs) ?: error("0x%03X not decoded".format(id))
        return CanDecoder.stampFresh(id, vs, decoded, at)
    }

    private val live = VehicleState(isConnected = true, escStatus = EscStatus.fromInt(2))

    /**
     * Every text, content description and state description the composition exposes (unmerged tree). [state] is built again
     * just before the last frames, so a frame stamped "now" is a few frames old when read, however long the activity took to
     * set up (the LC window is 1.5 s of wall clock; a cold Robolectric render can take longer).
     */
    private fun said(state: () -> VehicleState, content: @Composable (VehicleState) -> Unit): List<String> {
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        val vs = androidx.compose.runtime.mutableStateOf(state())
        activity.setContent { Box(Modifier.fillMaxSize()) { content(vs.value) } }
        idleFrames(4)
        vs.value = state()
        idleFrames(4)
        val out = texts(activity)
        close(controller)
        return out
    }

    private fun idleFrames(n: Int) = repeat(n) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16)) }

    /** Every text, content description and state description of [activity]'s composition (unmerged tree). */
    private fun texts(activity: ComponentActivity): List<String> {
        val compose = activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as ViewGroup
        val out = mutableListOf<String>()
        fun walk(n: SemanticsNode) {
            n.config.getOrNull(SemanticsProperties.Text)?.forEach { out += it.text }
            n.config.getOrNull(SemanticsProperties.ContentDescription)?.let { out += it }
            n.config.getOrNull(SemanticsProperties.StateDescription)?.let { out += it }
            n.children.forEach { walk(it) }
        }
        walk((compose.getChildAt(0) as ViewRootForTest).semanticsOwner.unmergedRootSemanticsNode)
        return out
    }

    /**
     * Destroy, then let the main looper run what the composition left queued. Without the drain, later Compose tests in the
     * same JVM, in this class or another, did not recompose after a state write (QA's harness note on F3).
     */
    private fun close(controller: org.robolectric.android.controller.ActivityController<ComponentActivity>) {
        com.openrs.dash.testing.awaitIoAnswers()
        controller.pause().stop().destroy()
        idleFrames(8)
    }

    private fun header(state: () -> VehicleState) = said(state) { vs ->
        AppHeader(vs = vs, prefs = UserPrefs(), onSettings = {}, onConnect = {}, onDisconnect = {}, onReconnect = {}, link = LinkUi.LIVE)
    }
    private fun drive(state: () -> VehicleState) = said(state) { vs -> DrivePage(vs = vs, p = UserPrefs(), link = LinkUi.LIVE) }
    private fun garage(state: () -> VehicleState) = said(state) { vs -> GaragePage(debugLines = emptyList(), vs = vs, p = UserPrefs(), snackbarHostState = SnackbarHostState()) }

    /** Any launch-control wording on screen or for TalkBack. */
    private fun lcWords(said: List<String>) = said.filter {
        it == "LC" || it.startsWith("LC ") || it.contains("LAUNCH CONTROL", ignoreCase = true) || it.contains("ENGAGED", ignoreCase = true)
    }
    /** What must never appear: a state word beside LC, ENGAGED, or the app's own caption. */
    private fun forbidden(said: List<String>) = said.filter {
        it.startsWith("LC ") || it.contains("ENGAGED", ignoreCase = true) || it.contains("LAUNCH CONTROL ·") ||
            it.contains("Launch control on", ignoreCase = true) || it.contains("Launch control engaged", ignoreCase = true)
    }

    @Test fun `positive - a fresh documented 0x420 with bit 2 shows LC, in the header and on DRIVE, and no state word`() {
        val vs = { feed(live, CanDecoder.ID_DRIVE_MODE_EXT, f420(lc = true), now) }
        val h = header(vs); val d = drive(vs)
        assertTrue("header shows LC: $h", "LC" in h)
        assertTrue("DRIVE shows LC: ${lcWords(d)}", "LC" in d)
        assertEquals(emptyList<String>(), forbidden(h) + forbidden(d))
    }

    @Test fun `negative - bit 2 clear shows no LC`() {
        val vs = { feed(live, CanDecoder.ID_DRIVE_MODE_EXT, f420(lc = false), now) }
        assertEquals(emptyList<String>(), lcWords(header(vs)) + lcWords(drive(vs)))
    }

    @Test fun `stale - the last 0x420 is older than 1_5 s with the link up - no LC`() {
        val vs = { feed(live, CanDecoder.ID_DRIVE_MODE_EXT, f420(lc = true), now - 2_000L) }
        assertEquals(emptyList<String>(), lcWords(header(vs)) + lcWords(drive(vs)))
        assertGarageRowWithoutLc(garage(vs))
    }

    @Test fun `missing - a held flag with no 0x420 received shows no LC`() {
        val vs = { live.copy(launchControlActive = true) }
        assertEquals(emptyList<String>(), lcWords(header(vs)) + lcWords(drive(vs)))
        assertGarageRowWithoutLc(garage(vs))
    }

    /** GARAGE (QA F2): the FEATURES panel is on screen (link up) and its Launch Control row doesn't read "LC". */
    private fun assertGarageRowWithoutLc(g: List<String>) {
        assertTrue("GARAGE's Launch Control row is on screen: $g", "Launch Control" in g)
        assertTrue("GARAGE shows no LC: $g", "LC" !in g)
    }

    @Test fun `0x225 bit 3 set never shows LC or ENGAGED`() {
        val vs = { feed(live, CanDecoder.ID_LAUNCH_CTRL, f225(on = true), now) }
        assertEquals(emptyList<String>(), lcWords(header(vs)) + lcWords(drive(vs)))
    }

    @Test fun `ESC raw 3 alone shows no LC`() {
        val vs = { live.copy(escStatus = EscStatus.fromInt(3)) }
        assertEquals(emptyList<String>(), lcWords(header(vs)) + lcWords(drive(vs)))
    }

    @Test fun `GARAGE shows no 0x731 probe state - no ARMED, STANDBY, RPM setpoint or Auto Start-Stop ACTIVE`() {
        val vs = { live.copy(lcArmed = true, lcRpmTarget = 4500, assEnabled = true, rduEnabled = true) }
        val g = garage(vs)
        assertTrue("the FEATURES rows are on screen: $g", "Launch Control" in g && "Rear Drive Unit" in g)
        val probe = g.filter { it == "ARMED" || it == "STANDBY" || it.endsWith(" RPM") || it == "ACTIVE" }
        assertEquals(emptyList<String>(), probe)
        assertEquals(emptyList<String>(), lcWords(g).filter { it != "LAUNCH CONTROL" && it.contains("ENGAGED") })
    }

    /**
     * GARAGE must drop LC on its own 500 ms clock tick, with no new frame or state write.
     * A slow first render can take longer than the 1.5 s freshness window. Give that render
     * a fixed time and advance an ordinary variable, which cannot trigger recomposition.
     */
    @Test fun `GARAGE's LC goes away by itself after the window - no new frame, no state write`() {
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val activity = controller.get()
            val stampedAt = now
            var clock = stampedAt
            fun advanceTo(ageMs: Long) {
                clock = stampedAt + ageMs
                // Compose delay can use real time under Robolectric. Allow two 500 ms ticks
                // and a frame to recompose. Other tiles on the page have their own clocks.
                val until = System.nanoTime() + Duration.ofMillis(1_100).toNanos()
                while (System.nanoTime() < until) {
                    Thread.sleep(50)
                    idleFrames(3)
                }
            }
            val vs = feed(live, CanDecoder.ID_DRIVE_MODE_EXT, f420(lc = true), stampedAt)
            activity.setContent {
                CompositionLocalProvider(LocalWallClock provides { clock }) {
                    Box(Modifier.fillMaxSize()) {
                        GaragePage(debugLines = emptyList(), vs = vs, p = UserPrefs(), snackbarHostState = SnackbarHostState())
                    }
                }
            }
            idleFrames(4)
            assertTrue("LC at receipt", "LC" in texts(activity))
            advanceTo(LaunchControl.FRESH_MS)
            assertTrue("LC at the inclusive freshness boundary", "LC" in texts(activity))
            advanceTo(LaunchControl.FRESH_MS + 1L)
            val later = texts(activity)
            assertTrue("GARAGE's Launch Control row is on screen: $later", "Launch Control" in later)
            assertTrue("no LC just after the last 0x420 expires: $later", "LC" !in later)
        } finally {
            close(controller)
        }
    }

    /**
     * Owner's decision: nothing on GARAGE reads start-stop from DE02 (it is still probed and exported). The one Auto
     * Start-Stop tile there reads the switch from 0x2D8 (#799), so with no 0x2D8 it waits for the car whatever DE02 says.
     * Matched by whole text node: the firmware banner names the firmware feature in a sentence and keeps its wording.
     */
    @Test fun `GARAGE's Auto Start-Stop tile never reads DE02 - true, false or unknown, link up`() {
        for (ass in listOf(true, false, null)) {
            val g = garage { live.copy(assEnabled = ass, rduEnabled = true) }
            assertTrue("FEATURES on screen (assEnabled = $ass): $g", "Launch Control" in g && "Rear Drive Unit" in g)
            assertEquals("one Auto Start-Stop tile (assEnabled = $ass): $g", 1, g.count { it == "Auto Start-Stop" })
            assertTrue("no 0x2D8: the tile waits for the car (assEnabled = $ass): $g", "WAITING FOR CAR" in g)
            assertEquals("no switch state from DE02 (assEnabled = $ass): $g", 0, g.count { it == "SWITCH ON" || it == "SWITCH OFF" })
            assertTrue("the firmware banner keeps the owner's wording: $g",
                "Adapter firmware adds drive mode, ESC, launch control and start-stop control from the app." in g)
        }
    }

    /**
     * Owner's decision (UI review item 33): no "Engine Sound" (0x727) or "Pull Drift Comp" (PSCM 0xFD07) tile, whatever
     * the probes report, because what either reads on the RS is unconfirmed; and no "CAN write … & more" promise on the
     * ADAPTER card.
     */
    @Test fun `GARAGE shows no unconfirmed module tiles and no firmware promise`() {
        for (on in listOf(true, false, null)) {
            val g = garage { live.copy(fengEnabled = on, pdcEnabled = on, rduEnabled = true) }
            assertTrue("FEATURES on screen ($on): $g", "Rear Drive Unit" in g && "Launch Control" in g)
            assertTrue("no Engine Sound tile ($on): $g", g.none { it.contains("Engine Sound") })
            assertTrue("no Pull Drift Comp tile ($on): $g", g.none { it.contains("Pull Drift") })
            assertTrue("no firmware promise ($on): $g", g.none { it.contains("CAN write") || it.contains("& more") })
        }
    }

    @Test fun `GARAGE's Launch Control row reads LC only from a fresh 0x420, never from the probe`() {
        val armedOnly = garage { live.copy(lcArmed = true) }
        assertTrue("no LC from the probe alone: $armedOnly", "LC" !in armedOnly)
        val fresh = garage { feed(live, CanDecoder.ID_DRIVE_MODE_EXT, f420(lc = true), now) }
        assertTrue("LC from a fresh 0x420: $fresh", "LC" in fresh)
        assertEquals(emptyList<String>(), forbidden(fresh))
    }
}
