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
import com.openrs.dash.data.ChargeTarget
import com.openrs.dash.data.DtcResult
import com.openrs.dash.data.DtcScanResult
import com.openrs.dash.data.DtcStatus
import com.openrs.dash.data.EscStatus
import com.openrs.dash.data.ModuleScanStatus
import com.openrs.dash.data.VehicleState
import com.openrs.dash.diagnostics.DiagnosticLogger
import com.openrs.dash.ui.GaragePage
import com.openrs.dash.ui.TempAvail
import com.openrs.dash.ui.UserPrefs
import com.openrs.dash.ui.chargeTargetAvail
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

    /** The cards read the session's scan record, which is process-wide: a class run before this one may have left a scan. */
    @org.junit.Before fun noScanYet() = DiagnosticLogger.dtcScans.newSession()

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
        com.openrs.dash.testing.awaitIoAnswers()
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

    @Test fun `GARAGE is one page - export logs, car, features, adapter, then the tools`() {
        val said = garageSays(live.copy(rduEnabled = true))
        val headings = listOf("Export logs", "CAR", "RS FEATURES", "ADAPTER", "DEVELOPER")
        for (heading in headings) assertTrue("$heading on GARAGE: $said", heading in said)
        assertTrue("the RS features are on the same page: $said", "Launch Control" in said && "Rear Drive Unit" in said)
        assertTrue("no CONTROL / DIAG picker: $said", "CONTROL" !in said && "DIAG" !in said)
        val order = headings.map { said.indexOf(it) }
        assertEquals("the export first, tools last: $said", order.sorted(), order)
    }

    /** Start-stop's control is GARAGE's tile in RS FEATURES (the owner's choice of place, #799), under the feature states. */
    @Test fun `RS FEATURES holds the start-stop tile with the link up, and nothing of it with the link down`() {
        val said = garageSays(live.copy(rduEnabled = true))
        assertEquals("the tile, once: $said", 1, said.count { it == "Auto Start-Stop" })
        assertTrue("its options, spoken in full: $said", "Start-stop: on" in said && "Start-stop: off" in said)
        assertTrue("no 0x2D8 on this connection: $said", "WAITING FOR CAR" in said)
        val at = said.indexOf("Auto Start-Stop")
        assertTrue("inside RS FEATURES: $said", at > said.indexOf("Rear Drive Unit") && at < said.indexOf("ADAPTER"))
        val down = garageSays(live.copy(isConnected = false))
        assertEquals("link down: $down", emptyList<String>(), down.filter { it == "Auto Start-Stop" || it.startsWith("Start-stop:") })
    }

    @Test fun `no charging figure before a reading - never 0_00 V STALE`() {
        for (vs in listOf(VehicleState(), live)) {
            val said = garageSays(vs)
            val label = said.indexOf(ChargeTarget.DIAG_LABEL)
            assertTrue("the CHG cell is there: $said", label >= 0)
            assertEquals("no CHG reading: $said", "— —", said[label + 1])
            assertTrue("no STALE without a reading: $said", said.getOrNull(label + 2) != "STALE")
        }
        val read = live.copy(batteryVoltage = 14.2, fieldLastUpdateMs = mapOf(ChargeTarget.TAG to System.currentTimeMillis()))
        val said = garageSays(read)
        assertTrue("a stamped reply shows: $said", "14.20 V" in said)
    }

    @Test fun `GARAGE keeps a reported zero and marks held charging targets stale`() {
        val stamp = 100_000L
        val zero = live.copy(batteryVoltage = 0.0, fieldLastUpdateMs = mapOf(ChargeTarget.TAG to stamp))
        assertEquals(TempAvail.WARMING, chargeTargetAvail(live.copy(fieldLastUpdateMs = mapOf(ChargeTarget.TAG to 0L)), stamp))
        assertEquals(TempAvail.AVAILABLE, chargeTargetAvail(zero, stamp + 60_000))
        assertEquals(TempAvail.STALE, chargeTargetAvail(zero, stamp + 60_001))
        assertEquals(TempAvail.STALE, chargeTargetAvail(zero.copy(isConnected = false), stamp))
    }

    /** Each fact once: the link state is the header pill's, and the fault-code result is the CAR card's headline. */
    @Test fun `GARAGE says nothing twice - no LIVE status, one fault-code line, one charging figure`() {
        val said = garageSays(live.copy(rduEnabled = true, batteryVoltage = 14.2))
        assertEquals("no STATUS readout on GARAGE: $said", emptyList<String>(), said.filter { it == "STATUS" || it == "LIVE" })
        assertEquals("no DTCs count beside the headline: $said", emptyList<String>(), said.filter { it == "DTCs" })
        assertEquals("the fault-code headline, once: $said", 1, said.count { it == "Fault codes not checked" })
        assertEquals("the charging figure, once: $said", 1, said.count { it == ChargeTarget.DIAG_LABEL })
        assertTrue("the old section names are gone: $said",
            listOf("CAR HEALTH", "DTC SCANNER", "CAR MODULES", "DIAGNOSTICS", "CRASH HISTORY").none { it in said })
    }

    /**
     * The CAR headline and the Export logs row read one record, the session's scan record (#708): GARAGE composed anew
     * (after a visit to another tab, or with a scan made on connect) holds no scan state of its own, and must still
     * say what the export carries.
     */
    @Test fun `a scan already in the session's record leads the CAR card on a freshly composed GARAGE`() {
        val modules = listOf("PCM", "BCM")
        val codes = List(2) { DtcResult(module = "PCM", code = "P010$it", description = "", status = DtcStatus.ACTIVE) }
        DiagnosticLogger.dtcScans.newSession()
        try {
            val ticket = DiagnosticLogger.dtcScans.begin("auto", modules, 1L)
            DiagnosticLogger.dtcScans.complete(ticket, DtcScanResult(codes, modules.associateWith { ModuleScanStatus.OK }), 2L)
            val said = garageSays(live)
            assertTrue("the export row carries the scan: $said", "2 codes · 2 of 2 modules" in said)
            assertTrue("the CAR headline says the same: $said", "2 fault codes" in said)
            assertTrue("never 'not checked' beside a scan: $said", "Fault codes not checked" !in said)
        } finally {
            DiagnosticLogger.dtcScans.newSession()
        }
    }

    /** The cards follow the session's record by themselves: a scan finishing elsewhere needs no other reason to redraw. */
    @Test fun `the session's scan record is a flow the page can follow`() {
        DiagnosticLogger.dtcScans.newSession()
        try {
            assertEquals(null, DiagnosticLogger.dtcScans.record.value)
            val ticket = DiagnosticLogger.dtcScans.begin("auto", listOf("PCM"), 1L)
            assertEquals(com.openrs.dash.data.DtcScanStatus.RUNNING, DiagnosticLogger.dtcScans.record.value?.status)
            DiagnosticLogger.dtcScans.interrupt(ticket, 2L, "connection ended")
            assertEquals(com.openrs.dash.data.DtcScanStatus.INTERRUPTED, DiagnosticLogger.dtcScans.record.value?.status)
            assertTrue(DiagnosticLogger.dtcScans.record.value === DiagnosticLogger.lastDtcScan)
        } finally {
            DiagnosticLogger.dtcScans.newSession()
        }
    }

    @Test fun `the export card names its button and what the file will hold`() {
        val said = garageSays(live)
        assertTrue("the export button: $said", "EXPORT LOGS" in said)
        assertTrue("no snapshot wording left: $said", said.none { it.contains("SNAPSHOT") })
        for (row in listOf("App and adapter log", "Fault-code scan", "Latest drive", "Crash records")) {
            assertTrue("$row row: $said", row in said)
        }
        assertTrue("a scan can start from the card while connected: $said", "SCAN" in said)
        assertTrue("with no link the card offers no scan: ${garageSays(VehicleState())}", "SCAN" !in garageSays(VehicleState()))
    }

    /**
     * The emulator's large-font check reads two text boxes under 3 dp apart on one line as run together. The title takes
     * the row's spare width, so its box must end short of the count's.
     */
    @Test fun `the export card's title box ends short of its ready count`() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        activity.setContent {
            Box(Modifier.fillMaxSize()) {
                GaragePage(debugLines = emptyList(), vs = live, p = UserPrefs(), snackbarHostState = SnackbarHostState())
            }
        }
        idleFrames(6)
        val compose = activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as ViewGroup
        val boxes = mutableMapOf<String, androidx.compose.ui.geometry.Rect>()
        fun walk(n: SemanticsNode) {
            n.config.getOrNull(SemanticsProperties.Text)?.forEach { boxes.putIfAbsent(it.text, n.boundsInRoot) }
            n.children.forEach { walk(it) }
        }
        walk((compose.getChildAt(0) as ViewRootForTest).semanticsOwner.unmergedRootSemanticsNode)
        val density = activity.resources.displayMetrics.density
        com.openrs.dash.testing.awaitIoAnswers()
        controller.pause().stop().destroy()
        idleFrames(8)
        val title = boxes.getValue("Export logs")
        val count = boxes.entries.first { it.key.endsWith(" READY") }.value
        assertTrue("the count is on the title's line: $title $count", count.top < title.bottom && title.top < count.bottom)
        assertTrue("3 dp or more between the boxes: $title $count", (count.left - title.right) / density >= 3f)
    }

    /** The adapter card and the crash history behind it are reachable without the car (the section used to vanish). */
    @Test fun `the adapter card shows with no link`() {
        val said = garageSays(VehicleState())
        assertTrue("ADAPTER with no link: $said", "ADAPTER" in said)
    }
}
