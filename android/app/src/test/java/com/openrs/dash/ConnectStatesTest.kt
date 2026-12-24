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
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.openrs.dash.data.VehicleState
import androidx.compose.runtime.mutableStateOf
import com.openrs.dash.ui.AppSettings
import com.openrs.dash.ui.AutoRecordLocationGate
import com.openrs.dash.ui.ConnectAction
import com.openrs.dash.ui.ConnectWords
import com.openrs.dash.ui.DrivePage
import com.openrs.dash.ui.FirstRun
import com.openrs.dash.ui.GaragePage
import com.openrs.dash.ui.LinkControl
import com.openrs.dash.ui.LinkUi
import com.openrs.dash.ui.LocalWallClock
import com.openrs.dash.ui.PerfPage
import com.openrs.dash.ui.PermissionAsk
import com.openrs.dash.ui.PermissionReasons
import com.openrs.dash.ui.TempsPage
import com.openrs.dash.ui.UserPrefs
import com.openrs.dash.ui.UserPrefsStore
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

    @Test fun iat2ExpiresOnAnOtherwiseQuietConnection() {
        val stamp = System.currentTimeMillis()
        // Plain clock. Neither the vehicle nor observable Compose state changes after the first frame.
        var now = stamp
        val lone = VehicleState(isConnected = true, manifoldChargeTempC = 24.0)
            .markFresh("manifoldChargeTempC", now = stamp)
        composed({
            CompositionLocalProvider(LocalWallClock provides { now }) { TempsPage(lone, UserPrefs()) }
        }) { nodes ->
            val root = nodes.first()
            fun tree(n: SemanticsNode): List<SemanticsNode> = listOf(n) + n.children.flatMap { tree(it) }
            fun labels() = texts(tree(root))
            assertTrue("IAT2 starts fresh", "TRIAL" in labels() && "IAT2" in labels())
            now = stamp + 60_001L
            // The wall-clock ticker can use real time under Robolectric. Pump frames until it runs.
            val deadline = System.nanoTime() + Duration.ofSeconds(3).toNanos()
            while ("TRIAL" in labels() && System.nanoTime() < deadline) {
                Thread.sleep(40)
                idleFrames(4)
            }
            val after = labels()
            assertTrue("IAT2 must expire while state is fixed: $after",
                "IAT2" in after && "STALE" in after && "TRIAL" !in after)
        }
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
            assertTrue("$said", "Choose the adapter you have." in said)
            assertTrue("both adapters are offered: $said", FirstRun.ADAPTER_USB in said && FirstRun.ADAPTER_PRO in said)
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

    @Test fun `setup steps name no adapter - the picker is the choice - and say which method is set`() {
        val wifi = FirstRun.steps("WIFI")
        assertEquals(listOf("PLUG IN", "ADAPTER", "CONNECT"), wifi.map { it.first })
        assertEquals("Plug the adapter into the car's OBD port.", wifi[0].second)
        assertEquals("Choose the adapter you have.", wifi[1].second)
        assertEquals("The app is set to Wi-Fi. Join the adapter's Wi-Fi network in Android's Wi-Fi settings, then tap the row at " +
            "the top of this page. For Bluetooth, change it in the settings below.", wifi[2].second)
        assertEquals("The app is set to Bluetooth. Choose your adapter under BLUETOOTH DEVICE in the settings below, then tap the " +
            "row at the top of this page. For Wi-Fi, change it in the settings below.", FirstRun.steps("BLUETOOTH")[2].second)
        // No step text states an adapter model: on a new install the saved one is only the app's default
        for (m in listOf("WIFI", "BLUETOOTH")) for ((_, text) in FirstRun.steps(m))
            assertFalse(text, "MeatPi" in text || "C3" in text || "S3" in text)
        assertEquals("every supported adapter", listOf("MEATPI_USB" to "MeatPi USB (C3)", "MEATPI_PRO" to "MeatPi Pro (S3)"), FirstRun.ADAPTERS)
    }

    @Test fun `the setup card's picker hands on the adapter tapped, and shows the saved one selected`() {
        val chosen = mutableListOf<String>()
        composed({
            DrivePage(vs = offline, p = UserPrefs(adapterType = "MEATPI_USB"), link = LinkUi.OFFLINE, showSetup = true,
                onChooseAdapter = { chosen += it })
        }) { all ->
            fun selected(name: String) = generateSequence(all.first { n -> n.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == name } }) { it.parent }
                .firstNotNullOfOrNull { it.config.getOrNull(SemanticsProperties.Selected) }
            assertEquals(true, selected(FirstRun.ADAPTER_USB)); assertEquals(false, selected(FirstRun.ADAPTER_PRO))
            assertTrue(tap(all, FirstRun.ADAPTER_PRO))
        }
        assertEquals(listOf("MEATPI_PRO"), chosen)
    }

    @Test fun `choosing an adapter on the card saves it at once and moves only an untouched default address`() {
        val ctx = org.robolectric.RuntimeEnvironment.getApplication()
        ctx.getSharedPreferences("openrs_settings", 0).edit().clear().commit()
        UserPrefsStore.resetForTest(); UserPrefsStore.load(ctx)
        try {
            assertEquals("MEATPI_USB", AppSettings.getAdapterType(ctx))
            AppSettings.chooseAdapter(ctx, "MEATPI_PRO")
            assertEquals("MEATPI_PRO", AppSettings.getAdapterType(ctx))
            assertEquals("MEATPI_PRO", UserPrefsStore.prefs.value.adapterType)
            assertEquals(AppSettings.DEFAULT_HOST_MEATPI to AppSettings.DEFAULT_PORT_MEATPI, AppSettings.getHost(ctx) to AppSettings.getPort(ctx))
            AppSettings.chooseAdapter(ctx, "MEATPI_USB")
            assertEquals(AppSettings.DEFAULT_HOST to AppSettings.DEFAULT_PORT, AppSettings.getHost(ctx) to AppSettings.getPort(ctx))
            // An address the user typed stays
            AppSettings.save(ctx, "10.0.0.7", 1234)
            AppSettings.chooseAdapter(ctx, "MEATPI_PRO")
            assertEquals("10.0.0.7" to 1234, AppSettings.getHost(ctx) to AppSettings.getPort(ctx))
            assertNull(FirstRun.movedAddress("MEATPI_PRO", "10.0.0.7", 1234))
            assertNull("a port that is not a number moves nothing", FirstRun.movedAddress("MEATPI_PRO", AppSettings.DEFAULT_HOST, null))
        } finally {
            ctx.getSharedPreferences("openrs_settings", 0).edit().clear().commit()
            UserPrefsStore.resetForTest()
        }
    }

    @Test fun `the setup card stays until the first live connection - reopening the app or What's New does not dismiss it`() {
        val ctx = org.robolectric.RuntimeEnvironment.getApplication()
        ctx.getSharedPreferences("openrs_settings", 0).edit().clear().commit()
        try {
            assertFalse("new install", AppSettings.isSetupDone(ctx))
            // What's New is closed on the first run and writes a last-seen version: the saved answer still stands
            AppSettings.setLastSeenVersion(ctx, "2.2.7")
            assertFalse("the next launch", AppSettings.isSetupDone(ctx))
            // Whatever the link does short of live, on any tab (the page only ever gets this one answer)
            for (link in LinkUi.entries.filter { it != LinkUi.LIVE })
                assertTrue("$link", FirstRun.showSetupCard(AppSettings.isSetupDone(ctx), link, demoActive = false))
            assertFalse("live", FirstRun.showSetupCard(AppSettings.isSetupDone(ctx), LinkUi.LIVE, demoActive = false))
            // The first live connection marks it done, for good
            AppSettings.setSetupDone(ctx)
            assertTrue(AppSettings.isSetupDone(ctx))
            for (link in LinkUi.entries) assertFalse("$link", FirstRun.showSetupCard(AppSettings.isSetupDone(ctx), link, demoActive = false))
        } finally {
            ctx.getSharedPreferences("openrs_settings", 0).edit().clear().commit()
        }
    }

    @Test fun `a permission is explained once and only when not granted`() {
        assertTrue(PermissionReasons.shouldExplain(granted = false, explainedBefore = false))
        assertFalse(PermissionReasons.shouldExplain(granted = false, explainedBefore = true))
        assertFalse(PermissionReasons.shouldExplain(granted = true, explainedBefore = false))
    }

    // ── Auto-record asks for location itself (a drive that starts by itself never meets START) ──

    @Test fun `auto-record location rule`() {
        val ask = PermissionReasons::autoRecordLocation
        assertEquals(PermissionAsk.NONE, ask(false, false, false, false))
        assertEquals(PermissionAsk.NONE, ask(true, true, false, true))
        assertEquals("the first time: the line of why", PermissionAsk.EXPLAIN, ask(true, false, false, false))
        assertEquals(PermissionAsk.EXPLAIN, ask(true, false, false, true))
        assertEquals("switched on again later: Android's prompt directly", PermissionAsk.PROMPT, ask(true, false, true, true))
        assertEquals("never by itself at a later launch", PermissionAsk.NONE, ask(true, false, true, false))
    }

    /** What the gate did: the texts every window shows (a dialog is its own window), and its callbacks. */
    private class GateRun { var explained = false; var granted = false; var requests = 0; var marks = 0 }

    private fun windowRoots(): List<ViewRootForTest> {
        val wmg = Class.forName("android.view.WindowManagerGlobal").getMethod("getInstance").invoke(null)
        @Suppress("UNCHECKED_CAST")
        val views = (wmg.javaClass.getDeclaredField("mViews").apply { isAccessible = true }.get(wmg) as List<android.view.View>)
            .filter { it.isAttachedToWindow }
        fun root(v: android.view.View): ViewRootForTest? = v as? ViewRootForTest
            ?: (v as? ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { root(g.getChildAt(it)) } }
        return views.mapNotNull { root(it) }
    }

    private fun allWindowNodes(): List<SemanticsNode> {
        val all = mutableListOf<SemanticsNode>()
        fun walk(n: SemanticsNode) { all += n; n.children.forEach { walk(it) } }
        windowRoots().forEach { walk(it.semanticsOwner.unmergedRootSemanticsNode) }
        return all
    }

    /** Composes the gate with the switch [on] and [hold], lets [steps] change them and look, then tears down fully. */
    private fun gate(run: GateRun, on: Boolean, hold: Boolean = false,
                     steps: (setOn: (Boolean) -> Unit, setHold: (Boolean) -> Unit) -> Unit) {
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val onState = mutableStateOf(on); val holdState = mutableStateOf(hold)
        try {
            controller.get().setContent {
                AutoRecordLocationGate(
                    autoRecordOn = onState.value, hold = holdState.value, granted = { run.granted },
                    explainedBefore = { run.explained }, markExplained = { run.marks++; run.explained = true },
                    requestLocation = { run.requests++ },
                )
            }
            idleFrames(8)
            steps({ onState.value = it; idleFrames(8) }, { holdState.value = it; idleFrames(8) })
        } finally {
            controller.pause().stop().destroy()
            idleFrames(8)
        }
    }

    @Test fun `auto-record on without location - the line of why is shown, CONTINUE asks Android`() {
        val run = GateRun()
        gate(run, on = true) { _, _ ->
            val all = allWindowNodes()
            assertTrue(texts(all).toString(), PermissionReasons.LOCATION_AUTO_RECORD in texts(all))
            assertEquals("nothing asked before the line is answered", 0, run.requests)
            assertTrue(tap(all, "CONTINUE"))
            idleFrames(8)
            assertFalse(PermissionReasons.LOCATION_AUTO_RECORD in texts(allWindowNodes()))
        }
        assertEquals(1, run.requests); assertEquals(1, run.marks)
    }

    @Test fun `auto-record on without location - NOT NOW asks nothing and the line does not come back`() {
        val run = GateRun()
        gate(run, on = true) { _, _ -> assertTrue(tap(allWindowNodes(), "NOT NOW")) }
        assertEquals(0, run.requests); assertEquals(1, run.marks)
        gate(run, on = true) { _, _ -> assertFalse(PermissionReasons.LOCATION_AUTO_RECORD in texts(allWindowNodes())) }
        assertEquals("a later launch asks nothing by itself", 0, run.requests)
    }

    @Test fun `switching auto-record on asks - while Settings is open it waits for it to close`() {
        val run = GateRun().apply { explained = true }
        gate(run, on = false, hold = true) { setOn, setHold ->
            setOn(true)
            assertEquals("Settings still open", 0, run.requests)
            setHold(false)
            assertEquals("explained before: Android's prompt directly", 1, run.requests)
            assertFalse(PermissionReasons.LOCATION_AUTO_RECORD in texts(allWindowNodes()))
            // Settings opened and closed again with nothing changed asks nothing more
            setHold(true); setHold(false)
            assertEquals(1, run.requests)
        }
    }

    @Test fun `auto-record with location granted, or off, asks nothing`() {
        val granted = GateRun().apply { granted = true }
        gate(granted, on = true) { _, _ -> assertFalse(PermissionReasons.LOCATION_AUTO_RECORD in texts(allWindowNodes())) }
        assertEquals(0, granted.requests)
        val off = GateRun()
        gate(off, on = false) { _, _ -> assertFalse(PermissionReasons.LOCATION_AUTO_RECORD in texts(allWindowNodes())) }
        assertEquals(0, off.requests)
    }

    @Test fun `an automatic connection explains notifications once, a demo never`() {
        val at = PermissionReasons::notificationsAtAutoConnect
        assertTrue(at(LinkUi.CONNECTING, false, false, false))
        assertTrue(at(LinkUi.LIVE, false, false, false))
        assertFalse("nothing is connecting", at(LinkUi.OFFLINE, false, false, false))
        assertFalse(at(LinkUi.FAILED, false, false, false))
        assertFalse("demo", at(LinkUi.LIVE, true, false, false))
        assertFalse("granted", at(LinkUi.LIVE, false, true, false))
        assertFalse("explained before: one NOT NOW stands", at(LinkUi.LIVE, false, false, true))
    }
}
