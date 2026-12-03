package com.openrs.dash

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.openrs.dash.data.VehicleState
import com.openrs.dash.ui.AppSettings
import com.openrs.dash.ui.FirstRun
import com.openrs.dash.ui.OpeningState
import com.openrs.dash.ui.MainActivity
import com.openrs.dash.ui.UserPrefsStore
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowChoreographer
import java.time.Duration

/**
 * #773, on the real MainActivity: DRIVE's setup card is held by a saved flag, not by the screen. It is there after other
 * tabs and after the app is closed and opened again, and the first live connection ends it for good.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w411dp-h914dp-xxhdpi", application = OpenRSDashApp::class)
class SetupCardSurvivesTest {
    private fun idle(n: Int) = repeat(n) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16)) }

    private fun windows(): List<View> {
        val wmg = Class.forName("android.view.WindowManagerGlobal").getMethod("getInstance").invoke(null)
        @Suppress("UNCHECKED_CAST")
        return (wmg.javaClass.getDeclaredField("mViews").apply { isAccessible = true }.get(wmg) as List<View>).filter { it.isAttachedToWindow }
    }
    private fun root(v: View): ViewRootForTest? = v as? ViewRootForTest
        ?: (v as? ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { root(g.getChildAt(it)) } }
    private fun nodes(): List<SemanticsNode> {
        val all = mutableListOf<SemanticsNode>()
        fun walk(n: SemanticsNode) { all += n; n.children.forEach { walk(it) } }
        windows().mapNotNull { root(it) }.forEach { walk(it.semanticsOwner.unmergedRootSemanticsNode) }
        return all
    }
    private fun texts() = nodes().flatMap { n -> n.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } }

    @After fun tearDown() {
        OpenRSDashApp.instance.liveTelemetry.showForTest(VehicleState())
        RuntimeEnvironment.getApplication().getSharedPreferences("openrs_settings", 0).edit().clear().commit()
        UserPrefsStore.resetForTest()
        idle(8)
    }

    private fun tap(text: String): Boolean {
        var n: SemanticsNode? = nodes().lastOrNull { node -> node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == text } }
        while (n != null && !n.config.contains(SemanticsActions.OnClick)) n = n.parent
        val action = n?.config?.getOrNull(SemanticsActions.OnClick)?.action ?: return false
        action.invoke(); idle(60)
        return true
    }

    /** Opens the app as a launch does; the system splash never reports gone here, so the test says it is. */
    private fun launch(): org.robolectric.android.controller.ActivityController<MainActivity> {
        val c = Robolectric.buildActivity(MainActivity::class.java).setup()
        OpeningState.splashGone.complete(Unit)
        idle(240)   // the opening presentation holds 2 s, then fades
        return c
    }

    private fun close(c: org.robolectric.android.controller.ActivityController<MainActivity>) { c.pause().stop().destroy(); idle(8) }

    @Test fun `the setup card survives tab changes and reopening the app, and only the first live connection ends it`() {
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("openrs_settings", 0).edit().clear().commit()
        UserPrefsStore.resetForTest()
        // The connection service is not part of this test: the activity stays unbound
        shadowOf(app).declareComponentUnbindable(android.content.ComponentName(app, com.openrs.dash.service.CanDataService::class.java))
        shadowOf(app).setUnbindServiceCallsOnServiceDisconnected(false)
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))

        var c = launch()
        try {
            assertTrue("a new install opens with the card: ${texts()}", FirstRun.TITLE in texts())
            // Leaving DRIVE and coming back
            assertTrue(tap("THERMAL")); assertTrue(tap("GARAGE")); assertTrue(tap("DRIVE"))
            assertTrue("after other tabs", FirstRun.TITLE in texts())
            // Closing and reopening the app (What's New, closed on the first run, has saved its version by then)
            close(c)
            AppSettings.setLastSeenVersion(app, com.openrs.dash.update.BuildInfo.releaseName)
            c = launch()
            assertTrue("after reopening", FirstRun.TITLE in texts())
            assertFalse(AppSettings.isSetupDone(app))

            // The first live connection ends it
            OpenRSDashApp.instance.liveTelemetry.showForTest(VehicleState(isConnected = true))
            idle(60)
            assertFalse("connected", FirstRun.TITLE in texts())
            assertTrue(AppSettings.isSetupDone(app))
            // ... for good: after the link drops, and after the next launch
            OpenRSDashApp.instance.liveTelemetry.showForTest(VehicleState())
            idle(60)
            assertFalse("link dropped", FirstRun.TITLE in texts())
            close(c)
            c = launch()
            assertFalse("the next launch", FirstRun.TITLE in texts())
        } finally { close(c) }
    }
}
