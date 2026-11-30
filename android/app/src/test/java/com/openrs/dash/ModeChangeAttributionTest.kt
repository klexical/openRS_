package com.openrs.dash

import com.openrs.dash.can.CanDecoder
import com.openrs.dash.can.DriveModeRequests
import com.openrs.dash.data.DriveMode
import com.openrs.dash.data.FuelEconomy
import com.openrs.dash.data.PerformanceTimer
import com.openrs.dash.data.VehicleState
import com.openrs.dash.diagnostics.DiagnosticLogger
import com.openrs.dash.service.LinkOwnership
import com.openrs.dash.service.LinkSession
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * #628: a drive-mode change the app did not ask for is logged as "not requested by the app" (older adapter firmware
 * changed the mode by itself at start-up, and the export showed nothing). Through the real LinkSession.onCanFrame →
 * CanDecoder path with synthetic 0x1B0 frames.
 */
class ModeChangeAttributionTest {
    private class Rec : LinkSession.Recorder { override val activeDriveId: Long? = null }
    private val state = MutableStateFlow(VehicleState(isConnected = true))
    private val own = LinkOwnership()
    private val gen = own.transition { own.begin() }
    private val s = LinkSession(own, gen, com.openrs.dash.data.LiveTelemetry(state), Rec(), onFrameCounted = {}, perfRunSink = {})
    /** 0x1B0 steady state (byte 4 = 0) with drive-mode nibble [n] in byte 6. */
    private fun mode(n: Int) = s.onCanFrame(0x1B0, byteArrayOf(0, 0, 0, 0, 0, 0, (n shl 4).toByte(), 0), 0.0)
    private fun changes() = DiagnosticLogger.sessionEvents.filter { it.type == "DM_CHANGE" }.map { it.message }

    @Before fun fresh() {
        DiagnosticLogger.sessionStart("test", 0, prefs = null); FuelEconomy.reset(); PerformanceTimer.resetSession()
        CanDecoder.resetSessionState(); DriveModeRequests.lastSentAtMs = 0L
    }

    @Test fun `Normal to Drift with no app request is logged as not requested`() {
        mode(0); assertEquals(DriveMode.NORMAL, state.value.driveMode)
        mode(2); assertEquals(DriveMode.DRIFT, state.value.driveMode)
        assertEquals(listOf("Normal → Drift: not requested by the app"), changes())
    }

    @Test fun `the first mode of a connection is not a change`() {
        mode(0)
        assertEquals(emptyList<String>(), changes())
    }

    @Test fun `a change shortly after the app's own request is not logged`() {
        mode(0)
        DriveModeRequests.lastSentAtMs = System.currentTimeMillis()
        mode(2)
        assertEquals(emptyList<String>(), changes())
    }

    @Test fun `a change long after the app's last request is logged`() {
        mode(0)
        DriveModeRequests.lastSentAtMs = System.currentTimeMillis() - DriveModeRequests.REQUEST_WINDOW_MS - 1_000
        mode(2)
        assertEquals(listOf("Normal → Drift: not requested by the app"), changes())
    }

    @Test fun `a repeated frame of the same mode is not a change`() {
        mode(2); mode(2); mode(2)
        assertEquals(emptyList<String>(), changes())
    }
}
