package com.openrs.dash

import android.os.Looper
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.openrs.dash.data.VehicleState
import com.openrs.dash.ui.ConnectAction
import com.openrs.dash.ui.ConnectWords
import com.openrs.dash.ui.DrivePage
import com.openrs.dash.ui.FirstRun
import com.openrs.dash.ui.GaragePage
import com.openrs.dash.ui.LinkControl
import com.openrs.dash.ui.LinkUi
import com.openrs.dash.ui.PerfPage
import com.openrs.dash.ui.PermissionReasons
import com.openrs.dash.ui.TempsPage
import com.openrs.dash.ui.UserPrefs
import com.openrs.dash.ui.connectRowSpec
import com.openrs.dash.ui.failedConnectHint
import com.openrs.dash.ui.peakCaption
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
 * #773: first run and the not-connected states, read from the production pages by what they say on screen.
 * - One tappable "Not connected · TAP TO CONNECT" row in each tab's own not-connected spot (DRIVE's status row, PERF's
 *   timer button, THERMAL's readiness summary, GARAGE's RS FEATURES card); tapping it connects.
 * - A failed connect carries one hint by connection method.
 * - A peak with nothing recorded reads "PEAK —", never "PEAK 0".
 * - DRIVE's setup card until the first connection.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w411dp-h914dp-xxhdpi", application = OpenRSDashApp::class)
class ConnectStatesTest {

    private val offline = VehicleState(isConnected = false)

    private fun idleFrames(n: Int) = repeat(n) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16)) }

    /** Composes [content], hands every semantics node to [inspect], then tears the activity down fully. */
    private fun <T> composed(content: @Composable () -> Unit, inspect: (List<SemanticsNode>) -> T): T {
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        activity.setContent { Box(Modifier.fillMaxSize()) { content() } }
        idleFrames(8)
        val compose = activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as ViewGroup
        val all = mutableListOf<SemanticsNode>()
        fun walk(n: SemanticsNode) { all += n; n.children.forEach { walk(it) } }
        walk((compose.getChildAt(0) as ViewRootForTest).semanticsOwner.unmergedRootSemanticsNode)
        try { return inspect(all) } finally {
            controller.pause().stop().destroy()
            idleFrames(8)
        }
    }

    private fun texts(all: List<SemanticsNode>) = all.flatMap { n -> n.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } }

    /** Taps the node that says [text] (or its nearest clickable parent); false when nothing there is clickable. */
    private fun tap(all: List<SemanticsNode>, text: String): Boolean {
        var n: SemanticsNode? = all.firstOrNull { node -> node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == text } }
        while (n != null && !n.config.contains(SemanticsActions.OnClick)) n = n.parent
        val action = n?.config?.getOrNull(SemanticsActions.OnClick)?.action ?: return false
        action.invoke()
        return true
    }

    private class Taps { var connects = 0; var settings = 0 }

    private fun control(taps: Taps, link: LinkUi = LinkUi.OFFLINE, method: String = "WIFI") =
        LinkControl(link, method, cancelable = true, setupProblem = null, onConnect = { taps.connects++ }, onCancel = {})

    // ── DRIVE ──

    @Test fun `DRIVE offline says Not connected and the row connects`() {
        val taps = Taps()
        composed({ DrivePage(vs = offline, p = UserPrefs(), link = LinkUi.OFFLINE, onConnect = { taps.connects++ }) }) { all ->
            assertTrue(texts(all).toString(), ConnectWords.NOT_CONNECTED in texts(all))
            assertTrue(tap(all, ConnectWords.NOT_CONNECTED))
        }
        assertEquals(1, taps.connects)
    }

    @Test fun `DRIVE after a failed Wi-Fi connect names what to check`() {
        val said = composed({ DrivePage(vs = offline, p = UserPrefs(connectionMethod = "WIFI"), link = LinkUi.FAILED) }) { texts(it) }
        assertTrue("$said", ConnectWords.NO_RESPONSE in said)
        assertTrue("$said", "Is the phone on the adapter's Wi-Fi?" in said)
    }

    @Test fun `DRIVE after a failed Bluetooth connect names what to check`() {
        val said = composed({ DrivePage(vs = offline, p = UserPrefs(connectionMethod = "BLUETOOTH"), link = LinkUi.FAILED) }) { texts(it) }
        assertTrue("$said", "Is Bluetooth on and the adapter powered?" in said)
        assertFalse("$said", ConnectWords.HINT_WIFI in said)
    }

    @Test fun `DRIVE shows no hint before a failure`() {
        val said = composed({ DrivePage(vs = offline, p = UserPrefs(), link = LinkUi.OFFLINE) }) { texts(it) }
        assertTrue("$said", said.none { it == ConnectWords.HINT_WIFI || it == ConnectWords.HINT_BLUETOOTH })
    }

    @Test fun `DRIVE peaks with nothing recorded read a dash, never 0`() {
        val said = composed({ DrivePage(vs = offline, p = UserPrefs(), link = LinkUi.OFFLINE) }) { texts(it) }
        assertTrue("$said", said.none { it.startsWith("PEAK 0") })
        assertEquals("RPM, boost and speed: $said", 3, said.count { it == "PEAK —" })
    }

    @Test fun `DRIVE shows the setup card only when asked and its button opens settings`() {
        val taps = Taps()
        composed({
            DrivePage(vs = offline, p = UserPrefs(), link = LinkUi.OFFLINE, showSetup = true, onOpenConnectionSettings = { taps.settings++ })
        }) { all ->
            val said = texts(all)
            assertTrue("$said", FirstRun.TITLE in said)
            assertTrue("$said", "Join the adapter's Wi-Fi network in Android's Wi-Fi settings." in said)
            assertTrue(tap(all, FirstRun.SETTINGS_ACTION))
        }
        assertEquals(1, taps.settings)
        val without = composed({ DrivePage(vs = offline, p = UserPrefs(), link = LinkUi.OFFLINE) }) { texts(it) }
        assertFalse("$without", FirstRun.TITLE in without)
    }

    // ── The other tabs: the same row in their own spot ──

    @Test fun `PERF offline - the timer button's place is the shared row and it connects`() {
        val taps = Taps()
        composed({ PerfPage(offline, UserPrefs(), onReset = {}, control = control(taps)) }) { all ->
            assertTrue(texts(all).toString(), tap(all, ConnectWords.NOT_CONNECTED))
            assertFalse(texts(all).any { it.contains("CONNECT TO USE") || it.contains("CONNECT TO SEE") })
        }
        assertEquals(1, taps.connects)
    }

    @Test fun `THERMAL offline - the readiness summary is the shared row and it connects`() {
        val taps = Taps()
        composed({ TempsPage(offline, UserPrefs(), control = control(taps)) }) { all ->
            assertTrue(texts(all).toString(), tap(all, ConnectWords.NOT_CONNECTED))
        }
        assertEquals(1, taps.connects)
    }

    @Test fun `GARAGE offline - RS FEATURES holds the shared row and it connects`() {
        val taps = Taps()
        composed({
            GaragePage(debugLines = emptyList(), vs = offline, p = UserPrefs(), snackbarHostState = SnackbarHostState(), control = control(taps))
        }) { all ->
            assertTrue(texts(all).toString(), tap(all, ConnectWords.NOT_CONNECTED))
            assertFalse(texts(all).any { it.contains("CONNECT TO POPULATE") })
        }
        assertEquals(1, taps.connects)
    }

    // ── Rules ──

    @Test fun `row wording per link state`() {
        assertNull(connectRowSpec(LinkUi.LIVE, "WIFI", true, null))
        assertEquals(ConnectWords.NOT_CONNECTED, connectRowSpec(LinkUi.OFFLINE, "WIFI", true, null)!!.text)
        assertEquals(ConnectAction.CONNECT, connectRowSpec(LinkUi.OFFLINE, "WIFI", true, null)!!.action)
        assertNull(connectRowSpec(LinkUi.OFFLINE, "WIFI", true, null)!!.hint)
        assertEquals(ConnectWords.HINT_WIFI, connectRowSpec(LinkUi.FAILED, "WIFI", true, null)!!.hint)
        assertEquals(ConnectWords.HINT_BLUETOOTH, connectRowSpec(LinkUi.FAILED, "BLUETOOTH", true, null)!!.hint)
        assertEquals(ConnectAction.CANCEL, connectRowSpec(LinkUi.CONNECTING, "WIFI", true, null)!!.action)
        assertEquals(ConnectAction.NONE, connectRowSpec(LinkUi.CONNECTING, "WIFI", false, null)!!.action)
        // Bluetooth with no saved device (#234): the row asks for one, with no hint
        val pick = connectRowSpec(LinkUi.FAILED, "BLUETOOTH", true, "no device")!!
        assertEquals(ConnectWords.SELECT_DEVICE, pick.text); assertNull(pick.hint)
        assertEquals(ConnectWords.HINT_WIFI, failedConnectHint("anything else"))
    }

    @Test fun `peak captions`() {
        assertEquals("PEAK —", peakCaption(0.0) { "x" })
        assertEquals("PEAK 6420", peakCaption(6420.0) { "${it.toInt()}" })
    }

    @Test fun `first run - an update counts as set up, a fresh install does not, the saved flag wins`() {
        assertFalse(FirstRun.setupDone(stored = null, lastSeenVersion = ""))
        assertTrue(FirstRun.setupDone(stored = null, lastSeenVersion = "2.2.6"))
        assertFalse(FirstRun.setupDone(stored = false, lastSeenVersion = "2.2.6"))
        assertTrue(FirstRun.setupDone(stored = true, lastSeenVersion = ""))
        assertTrue(FirstRun.showSetupCard(setupDone = false, link = LinkUi.OFFLINE, demoActive = false))
        assertFalse(FirstRun.showSetupCard(setupDone = false, link = LinkUi.LIVE, demoActive = false))
        assertFalse(FirstRun.showSetupCard(setupDone = false, link = LinkUi.OFFLINE, demoActive = true))
        assertFalse(FirstRun.showSetupCard(setupDone = true, link = LinkUi.OFFLINE, demoActive = false))
    }

    @Test fun `setup steps follow the saved method and adapter`() {
        val bt = FirstRun.steps("BLUETOOTH", "MEATPI_PRO")
        assertEquals(listOf("ADAPTER", "BLUETOOTH", "CONNECT"), bt.map { it.first })
        assertTrue(bt[0].second.contains("MeatPi Pro (S3)"))
        assertEquals(listOf("ADAPTER", "WI-FI", "CONNECT"), FirstRun.steps("WIFI", "MEATPI_USB").map { it.first })
    }

    @Test fun `a permission is explained once and only when not granted`() {
        assertTrue(PermissionReasons.shouldExplain(granted = false, explainedBefore = false))
        assertFalse(PermissionReasons.shouldExplain(granted = false, explainedBefore = true))
        assertFalse(PermissionReasons.shouldExplain(granted = true, explainedBefore = false))
    }
}
