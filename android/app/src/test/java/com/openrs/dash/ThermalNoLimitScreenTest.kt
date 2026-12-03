package com.openrs.dash

import android.os.Looper
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.openrs.dash.data.TempLimits
import com.openrs.dash.data.VehicleState
import com.openrs.dash.ui.ExtraTemp
import com.openrs.dash.ui.NO_LIMIT_SET
import com.openrs.dash.ui.TempsPage
import com.openrs.dash.ui.ThermalProfile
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
 * #781 (UI review item 2): THERMAL says "NO LIMIT SET" for each reading it does not judge, so plain ink never reads as
 * "checked and fine", and a Custom profile's limit replaces it. Read from the production page by what it says.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w411dp-h914dp-xxhdpi", application = OpenRSDashApp::class)
class ThermalNoLimitScreenTest {

    private fun idleFrames(n: Int) = repeat(n) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16)) }

    private fun car(): VehicleState {
        val t = System.currentTimeMillis()
        val fresh = listOf("transOilTempC", "ambientTempC", "tireTempLF", "tireTempRF", "tireTempLR", "tireTempRR")
        return VehicleState(isConnected = true, transOilTempC = 70.0, ambientTempC = 12.0,
            tireTempLF = 45.0, tireTempRF = 45.0, tireTempLR = 45.0, tireTempRR = 45.0, lastUpdate = t,
            fieldLastUpdateMs = fresh.associateWith { t })
    }

    private fun said(prefs: UserPrefs): List<String> {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        activity.setContent { TempsPage(car(), prefs) }
        idleFrames(6)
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

    @Test fun `a built-in profile - trans oil, ambient and tyre temperatures say no limit is set`() {
        val s = said(UserPrefs(tempPreset = "street"))
        assertEquals("trans oil (drivetrain) and ambient (air): $s", 2, s.count { it == NO_LIMIT_SET })
        assertTrue("the tyre footer: $s", "TYRE TEMP · $NO_LIMIT_SET" in s)
    }

    @Test fun `a Custom profile's limits replace the caption`() {
        val custom = ThermalProfile.STREET.copy(extra = mapOf(ExtraTemp.TRANS_OIL to TempLimits(100.0, 130.0),
            ExtraTemp.TYRE to TempLimits(40.0, 50.0)))
        val s = said(UserPrefs(tempPreset = "custom", customThermal = custom, tempUnit = "C"))
        assertEquals("only ambient is left without a limit: $s", 1, s.count { it == NO_LIMIT_SET })
        assertTrue("$s", "TYRE TEMP · WARN 40 · CRIT 50°C" in s)
    }
}
