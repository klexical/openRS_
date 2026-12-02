package com.openrs.dash

import android.os.Looper
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.openrs.dash.data.VehicleState
import com.openrs.dash.ui.TempsPage
import com.openrs.dash.ui.UserPrefs
import org.junit.Assert.assertEquals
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
 * #770 (UI review item 3): THERMAL's DETAIL panel had a MANIFOLD cell for `manifoldChargeTempC`, which no decoder writes
 * (DemoSimulatorTest holds it at its sentinel), so it read "— —" for ever. The cell is gone; the panel's other readings
 * stay. Read from the production page by what it says on screen, the DETAIL section open.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w411dp-h914dp-xxhdpi", application = OpenRSDashApp::class)
class ThermalDetailCellsTest {

    private fun idleFrames(n: Int) = repeat(n) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16)) }

    private fun said(vs: VehicleState): List<String> {
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        activity.setContent { Box(Modifier.fillMaxSize()) { TempsPage(vs, UserPrefs()) } }
        idleFrames(8)
        val compose = activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as ViewGroup
        val out = mutableListOf<String>()
        fun walk(n: SemanticsNode) {
            n.config.getOrNull(SemanticsProperties.Text)?.forEach { out += it.text }
            n.children.forEach { walk(it) }
        }
        walk((compose.getChildAt(0) as ViewRootForTest).semanticsOwner.unmergedRootSemanticsNode)
        controller.pause().stop().destroy()
        idleFrames(8)
        return out
    }

    @Test fun `DETAIL has no MANIFOLD cell - its reading has no decoder`() {
        val s = said(VehicleState(isConnected = true, lastUpdate = System.currentTimeMillis()))
        assertTrue("the DETAIL panel is open: $s", "CHARGE AIR" in s && "CATALYTIC" in s)
        assertEquals("no MANIFOLD cell: $s", emptyList<String>(), s.filter { it.contains("MANIFOLD") })
    }
}
