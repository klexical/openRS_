package com.openrs.dash

import android.os.Looper
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.SnackbarHostState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.openrs.dash.data.EscStatus
import com.openrs.dash.data.VehicleState
import com.openrs.dash.ui.GaragePage
import com.openrs.dash.ui.UserPrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/**
 * GARAGE is one page with no drive mode or ESC control (owner's choice of layout B, after #668): the Mode stage, opened from
 * the header control, is the one place that changes either, so GARAGE's one-tap ESC Off is gone (the stage holds 1 s).
 * The production GaragePage, read by what it says on screen and to TalkBack, with the link up.
 */
@RunWith(RobolectricTestRunner::class)
// GaragePage reads OpenRSDashApp.instance (android-general.md, "Robolectric runs a plain Application")
@Config(qualifiers = "w411dp-h914dp-xxhdpi", application = OpenRSDashApp::class)
class GarageOnePageTest {

    private val live = VehicleState(isConnected = true, escStatus = EscStatus.fromInt(0))

    /** Every text, content description and state description of GaragePage's composition (unmerged tree). */
    private fun garageSays(vs: VehicleState): List<String> {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        activity.setContent {
            Box(Modifier.fillMaxSize()) {
                GaragePage(debugLines = emptyList(), vs = vs, p = UserPrefs(), snackbarHostState = SnackbarHostState())
            }
        }
        idleFrames(6)
        val compose = activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as ViewGroup
        val out = mutableListOf<String>()
        fun walk(n: SemanticsNode) {
            n.config.getOrNull(SemanticsProperties.Text)?.forEach { out += it.text }
            n.config.getOrNull(SemanticsProperties.ContentDescription)?.let { out += it }
            n.config.getOrNull(SemanticsProperties.StateDescription)?.let { out += it }
            n.children.forEach { walk(it) }
        }
        walk((compose.getChildAt(0) as ViewRootForTest).semanticsOwner.unmergedRootSemanticsNode)
        controller.pause().stop().destroy()
        idleFrames(8)
        return out
    }

    private fun idleFrames(n: Int) = repeat(n) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16)) }

    @Test fun `GARAGE has no drive mode or ESC control - link up, every ESC state`() {
        for (esc in listOf(0, 1, 2)) {
            val said = garageSays(live.copy(escStatus = EscStatus.fromInt(esc)))
            val control = said.filter {
                it.contains("CHANGE MODE") || it == "DRIVE MODE" || it.startsWith("Stability control") ||
                    it == "ESC" || it.startsWith("Tap to change")
            }
            assertEquals("no mode or ESC control on GARAGE (ESC raw $esc): $said", emptyList<String>(), control)
        }
    }

    @Test fun `GARAGE is one page - car health, fault codes, car modules and adapter without a picker`() {
        val said = garageSays(live.copy(rduEnabled = true))
        for (heading in listOf("CAR HEALTH", "DTC SCANNER", "CAR MODULES", "ADAPTER", "DIAGNOSTICS", "DEVELOPER")) {
            assertTrue("$heading on GARAGE: $said", heading in said)
        }
        assertTrue("the car modules' rows are on the same page: $said", "Launch Control" in said && "Rear Drive Unit" in said)
        assertTrue("no CONTROL / DIAG picker: $said", "CONTROL" !in said && "DIAG" !in said)
        val order = listOf("CAR HEALTH", "DTC SCANNER", "CAR MODULES", "ADAPTER", "DIAGNOSTICS", "DEVELOPER").map { said.indexOf(it) }
        assertEquals("health and codes first, tools last: $said", order.sorted(), order)
    }
}
