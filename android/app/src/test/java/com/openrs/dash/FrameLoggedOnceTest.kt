package com.openrs.dash

import com.openrs.dash.can.CanDecoder
import com.openrs.dash.data.FuelEconomy
import com.openrs.dash.data.LiveTelemetry
import com.openrs.dash.data.PerformanceTimer
import com.openrs.dash.data.VehicleState
import com.openrs.dash.diagnostics.DiagnosticLogger
import com.openrs.dash.service.LinkOwnership
import com.openrs.dash.service.LinkSession
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * #764: a frame is logged once, whatever else writes the live readings while it is applied. The readings are updated
 * in a compare-and-set loop that runs its decode again when another writer (Reset peaks, Reset session, a connection's
 * end) got in first; the frame's raw-log line, inventory count and trace entry belong to the frame, not to each run.
 * Through the production [LinkSession.onCanFrame] and a real [LiveTelemetry]; the other writer is a store whose first
 * compare-and-set finds the readings changed. Synthetic frames.
 */
class FrameLoggedOnceTest {
    private class Rec : LinkSession.Recorder { override val activeDriveId: Long? = null }

    /** The readings' store with another writer in it: the first [refusals] compare-and-sets find the value changed. */
    private class Contended(private val inner: MutableStateFlow<VehicleState>, var refusals: Int = 0) : MutableStateFlow<VehicleState> by inner {
        var runs = 0
        override fun compareAndSet(expect: VehicleState, update: VehicleState): Boolean {
            runs++
            if (refusals > 0) {
                refusals--
                inner.value = inner.value.copy(isReconnecting = !inner.value.isReconnecting)   // the other writer (setLink)
                return false
            }
            return inner.compareAndSet(expect, update)
        }
    }

    private val dir: File = Files.createTempDirectory("frame-once").toFile()
    private val state = Contended(MutableStateFlow(VehicleState(isConnected = true)))
    private val own = LinkOwnership()
    private val gen = own.transition { own.begin() }
    private val session = LinkSession(own, gen, LiveTelemetry(state), Rec(), onFrameCounted = {}, perfRunSink = {})

    @Before fun fresh() {
        DiagnosticLogger.sessionStart("test", 0, prefs = null, logDir = dir)
        FuelEconomy.reset(); PerformanceTimer.resetSession(); CanDecoder.resetSessionState()
    }
    @After fun clean() { DiagnosticLogger.sessionEnd(); dir.deleteRecursively() }

    private fun frameLines(id: String): List<String> {
        DiagnosticLogger.flushSlcan()
        return DiagnosticLogger.slcanLogFile!!.readLines().filter { it.startsWith("(") && it.contains(" $id#") }
    }

    /** One frame, applied while another writer changes the readings twice: what the logs hold of it. */
    private fun logged(canId: Int, data: ByteArray): Triple<Int, Long, Int> {
        state.refusals = 2
        session.onCanFrame(canId, data, 0.0)
        assertEquals("the update ran three times", 3, state.runs)
        val id = "%03X".format(canId)
        return Triple(frameLines(id).size, DiagnosticLogger.frameInventorySnapshot[canId]?.totalReceived ?: 0L,
            DiagnosticLogger.decodeTrace.count { it.idHex == "0x$id" })
    }

    @Test fun `a decoded frame applied on the third run is one raw-log line, one inventory count, one trace entry`() {
        assertEquals(Triple(1, 1L, 1), logged(0x1C0, byteArrayOf(0, 0x20, 0, 0, 0, 0, 0, 0)))
        assertEquals("and it was applied", com.openrs.dash.data.EscStatus.PARTIAL, state.value.escStatus)
    }

    @Test fun `a recognized frame that changes nothing is logged once`() {
        assertEquals(Triple(1, 1L, 1), logged(0x300, ByteArray(8)))
    }

    @Test fun `a frame the app does not decode is logged once`() {
        val (lines, count, _) = logged(0x123, byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8))
        assertEquals(1 to 1L, lines to count)
    }

    @Test fun `with no other writer every frame is still logged, in order`() {
        session.onCanFrame(0x1C0, byteArrayOf(0, 0x20, 0, 0, 0, 0, 0, 0), 0.0)
        session.onCanFrame(0x1C0, byteArrayOf(0, 0x10, 0, 0, 0, 0, 0, 0), 0.0)
        assertEquals(listOf("0020000000000000", "0010000000000000"), frameLines("1C0").map { it.substringAfter('#') })
        assertEquals(2L, DiagnosticLogger.frameInventorySnapshot.getValue(0x1C0).totalReceived)
    }
}
