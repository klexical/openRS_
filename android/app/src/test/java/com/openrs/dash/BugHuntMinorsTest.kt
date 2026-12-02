package com.openrs.dash

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.view.WindowManager
import androidx.test.core.app.ApplicationProvider
import com.openrs.dash.data.DriveEntity
import com.openrs.dash.data.DrivePointEntity
import com.openrs.dash.data.VehicleState
import com.openrs.dash.diagnostics.DriveExportBuilder
import com.openrs.dash.service.HudOverlayService
import com.openrs.dash.ui.UserPrefs
import com.openrs.dash.update.UpdateManager
import com.openrs.dash.update.UpdateState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.util.Locale

/**
 * #723 — four small defects found by reading: the HUD added its window with no permission check when the system
 * restarted the service; the HUD showed a held oil temperature with no age rule; the drive summary wrote its numbers in
 * the phone's locale while the CSV beside it does not; the INSTALL tap threw when no installer could be opened.
 */
@RunWith(RobolectricTestRunner::class)
class BugHuntMinorsTest {
    private val locale = Locale.getDefault()
    @After fun restore() {
        Locale.setDefault(locale)
        // The installer test leaves the shared updater state in Error: put it back for the classes that run after
        UpdateManager.reset()
    }

    @Test fun `HUD - no overlay permission means no window and no start`() {
        var added = false
        assertFalse(HudOverlayService.mayStart(permitted = false) { added = true })
        assertFalse("the window is not asked for", added)
    }

    @Test fun `HUD - a window the system refuses is no start, not a crash`() {
        assertFalse(HudOverlayService.mayStart(permitted = true) { throw WindowManager.BadTokenException("permission denied for window type") })
        assertFalse(HudOverlayService.mayStart(permitted = true) { throw SecurityException() })
        assertTrue(HudOverlayService.mayStart(permitted = true) {})
    }

    @Test fun `HUD - oil shows only a current reading`() {
        val now = 1_000_000L
        val p = UserPrefs(tempUnit = "C")
        fun vs(ageMs: Long?, connected: Boolean = true, oil: Double = 96.0) = VehicleState(isConnected = connected, oilTempC = oil,
            fieldLastUpdateMs = ageMs?.let { mapOf("oilTempC" to now - it) } ?: emptyMap())
        assertEquals("96", HudOverlayService.oilText(vs(1_000), p, now))
        assertEquals("held for 5 minutes with the link up", "---", HudOverlayService.oilText(vs(300_000), p, now))
        assertEquals("---", HudOverlayService.oilText(vs(1_000, connected = false), p, now))
        assertEquals("never received", "---", HudOverlayService.oilText(vs(null, oil = -99.0), p, now))
    }

    @Test fun `drive summary - numbers read the same on a decimal-comma phone`() {
        val drive = DriveEntity(id = 1, startTime = 0, endTime = 60_000, distanceKm = 12.345, avgSpeedKph = 48.25,
            maxSpeedKph = 101.5, fuelUsedL = 1.25, peakLateralG = 0.87)
        val points = listOf(DrivePointEntity(driveId = 1, timestamp = 0, lat = 50.0, lng = 19.0))
        Locale.setDefault(Locale.US)
        val us = DriveExportBuilder.buildSummary(drive, points)
        Locale.setDefault(Locale.GERMANY)
        val de = DriveExportBuilder.buildSummary(drive, points)
        assertTrue(us, us.contains("12.35 km") && us.contains("101.5 km/h") && us.contains("1.25 L"))
        assertEquals(us, de)
    }

    @Test fun `updater - INSTALL with no installer to open is an error state, not an exception`() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val apk = File(File(app.cacheDir, "updates").also { it.mkdirs() }, "openRS_update.apk").also { it.writeBytes(ByteArray(4)) }
        val noInstaller = object : ContextWrapper(app) {
            override fun startActivity(intent: Intent?) { throw android.content.ActivityNotFoundException() }
        }
        UpdateManager.installApk(noInstaller, apk)
        assertEquals(UpdateState.Error(UpdateManager.INSTALLER_NOT_OPENED), UpdateManager.state.value)
    }
}
