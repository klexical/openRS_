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
import com.openrs.dash.can.ObdResponseParser
import com.openrs.dash.data.ObdMerge
import com.openrs.dash.data.VehicleState
import com.openrs.dash.ui.DrivePage
import com.openrs.dash.ui.LinkUi
import com.openrs.dash.ui.UserPrefs
import com.openrs.dash.ui.TyreThreshold
import com.openrs.dash.ui.ThermalReadinessSession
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
 * #307 item 2: DRIVE's tyre alerts (the status line, the VEHICLE summary and its chips) judge a wheel only by a current
 * reading — the rule THERMAL's TYRES panel uses (`tyreView`, 60 s per wheel). A held pressure, its own stamp older than
 * 60 s while the link is up, raises no live LOW / PRESSURE / HIGH alert; a current wheel beside it still does. Read from
 * the production page (`DrivePage`) by what it says on screen. Pressures arrive through the real BCM reply path
 * (parser → ObdMerge), then the stamp is aged; the values are synthetic.
 */
@RunWith(RobolectricTestRunner::class)
// DrivePage reads OpenRSDashApp.instance: start the app here, or the class passes only after another one has
@Config(qualifiers = "w411dp-h914dp-xxhdpi", application = OpenRSDashApp::class)
class DriveTyreAlertFreshnessTest {

    private val now get() = System.currentTimeMillis()

    // DRIVE reads a process-wide thermal verdict as well as the supplied tyre fixture.
    // Evaluate this test application's idle link now, before the asynchronous 1 Hz tick.
    @org.junit.Before fun isolateThermalState() {
        check(!OpenRSDashApp.instance.vehicleState.value.isConnected)
        ThermalReadinessSession.reset()
    }

    @Test fun anIndependentThermalAdvisoryPrecedesTheTyreSummaryUntilCleared() {
        val stream = OpenRSDashApp.instance.liveTelemetry
        fun samePressures() = said { withOil(car(lf = 42.0, lfAgeMs = 61_000L)) }
        try {
            stream.showForTest(VehicleState(isConnected = true))
            ThermalReadinessSession.reset()
            val checking = samePressures()
            assertTrue("$checking", "CHECKING" in checking && "Oil not reporting" in checking)
        } finally {
            stream.showForTest(VehicleState())
            isolateThermalState()
        }
        val held = samePressures()
        assertTrue("$held", "STALE DATA" in held && "CHECKING" !in held)
    }

    @Test fun elapsedExpiredWheelCannotCreateAScreenImbalance() {
        val old = android.os.SystemClock.elapsedRealtimeNanos()
        // Robolectric's next Compose frame sets elapsed time from uptime. Advance
        // both shadow clocks and check the two independent ages after rendering.
        org.robolectric.shadows.ShadowSystemClock.advanceBy(Duration.ofSeconds(62))
        var rendered = VehicleState()
        val values = said {
            val vs = withOil(car(42.0, 36.0, 36.0, 36.0, lfAgeMs = 59_000))
            vs.copy(controlReceipts = vs.controlReceipts.copy(eventElapsedNanos = mapOf("tirePressLF" to old)))
                .also { rendered = it }
        }
        assertTrue(android.os.SystemClock.elapsedRealtimeNanos() - old >= 62_000_000_000L)
        assertTrue(now - rendered.fieldLastUpdateMs.getValue("tirePressLF") in 59_000L..60_000L)
        assertTrue("$values", "STALE DATA" in values && "TYRE IMBALANCE" !in values)
    }

    /** BCM 0x2813 (LF) / 0x2814 (RF) / 0x2816 (LR) / 0x2815 (RR) reply for [psi]: psi = raw / 20. */
    private fun tpms(did: Int, psi: Double): ByteArray {
        val raw = Math.round(psi * 20.0).toInt()
        return byteArrayOf(0x05, 0x62, (did shr 8).toByte(), did.toByte(), (raw shr 8).toByte(), raw.toByte(), 0, 0)
    }

    private fun reply(current: VehicleState, did: Int, psi: Double): VehicleState {
        var merged = current
        ObdResponseParser.parseBcmResponse(tpms(did, psi), current) { merged = ObdMerge.merge(current, it) }
        return merged
    }

    /** Four replies through the parser; then FL's stamp is moved [lfAgeMs] into the past and the others' [othersAgeMs]. */
    private fun car(lf: Double, rf: Double = 38.0, lr: Double = 38.0, rr: Double = 38.0,
                    lfAgeMs: Long = 0L, othersAgeMs: Long = 0L, connected: Boolean = true): VehicleState {
        var vs = VehicleState(isConnected = true)
        vs = reply(vs, 0x2813, lf); vs = reply(vs, 0x2814, rf); vs = reply(vs, 0x2816, lr); vs = reply(vs, 0x2815, rr)
        assertTrue("the four pressures decoded: $vs", listOf(vs.tirePressLF, vs.tirePressRF, vs.tirePressLR, vs.tirePressRR).all { it > 0 })
        val t = now
        val stamps = vs.fieldLastUpdateMs + mapOf(
            "tirePressLF" to t - lfAgeMs, "tirePressRF" to t - othersAgeMs,
            "tirePressLR" to t - othersAgeMs, "tirePressRR" to t - othersAgeMs)
        return vs.copy(fieldLastUpdateMs = stamps, tpmsLastUpdate = t - minOf(lfAgeMs, othersAgeMs), isConnected = connected,
            lastUpdate = t)
    }

    private fun idleFrames(n: Int) = repeat(n) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16)) }

    /** Every text DRIVE shows for [state] (unmerged tree). The state is rebuilt just before the last frames. */
    private fun said(prefs: UserPrefs = UserPrefs(), link: LinkUi = LinkUi.LIVE, state: () -> VehicleState): List<String> {
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        val vs = androidx.compose.runtime.mutableStateOf(state())
        activity.setContent { Box(Modifier.fillMaxSize()) { DrivePage(vs = vs.value, p = prefs, link = link) } }
        idleFrames(4)
        vs.value = state()
        idleFrames(4)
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

    /** Tyre alert wording: the title ("FL TYRE LOW", also the VEHICLE summary, maybe with "+N") and the chip ("FL 25.0 psi LOW"). */
    private fun tyreAlerts(said: List<String>) = said.filter { it.contains("TYRE") || Regex("^(FL|FR|RL|RR) ").containsMatchIn(it) }

    @Test fun `control - a current low pressure leads DRIVE as a tyre alert`() {
        val s = tyreAlerts(said { car(lf = 25.0) })
        assertTrue("$s", s.any { it.startsWith("FL TYRE LOW") })
    }

    @Test fun `a stale low wheel beside three current ones raises no tyre alert`() {
        val s = said { car(lf = 25.0, lfAgeMs = 3 * 60_000L + 5_000L) }
        assertEquals("a held pressure is not a live alarm on DRIVE: $s", emptyList<String>(), tyreAlerts(s))
    }

    @Test fun `a stale low wheel does not hide a current low one`() {
        val s = tyreAlerts(said { car(lf = 25.0, rr = 27.0, lfAgeMs = 3 * 60_000L) })
        assertTrue("the current low wheel is the alert: $s", s.any { it.startsWith("RR TYRE LOW") })
        assertTrue("the held one is not: $s", s.none { it.startsWith("FL") })
    }

    @Test fun `a stale wheel under Warn raises no caution`() {
        val s = said { car(lf = 32.0, lfAgeMs = 61_000L) }
        assertEquals("$s", emptyList<String>(), tyreAlerts(s))
    }

    @Test fun `a stale wheel over High raises no TYRE HIGH`() {
        val s = said { car(lf = 52.0, lfAgeMs = 2 * 60_000L) }
        assertEquals("$s", emptyList<String>(), tyreAlerts(s))
    }

    @Test fun `a new reply makes the wheel current again`() {
        val held = car(lf = 25.0, lfAgeMs = 5 * 60_000L)
        val s = tyreAlerts(said { reply(held, 0x2813, 24.0) })
        assertTrue("$s", s.any { it.startsWith("FL TYRE LOW") })
    }

    @Test fun `BAR - the same rule in the other unit`() {
        val bar = UserPrefs(tireUnit = "BAR")
        assertTrue(tyreAlerts(said(bar) { car(lf = 25.0) }).any { it.startsWith("FL TYRE LOW") })
        assertEquals(emptyList<String>(), tyreAlerts(said(bar) { car(lf = 25.0, lfAgeMs = 3 * 60_000L) }))
    }

    @Test fun `one wheel alone can raise a pressure alert even before front left answers`() {
        for ((did, pos) in listOf(0x2813 to "FL", 0x2814 to "FR", 0x2815 to "RR", 0x2816 to "RL")) {
            val s = said { reply(VehicleState(isConnected = true, lastUpdate = now), did, 29.5) }
            assertTrue("$pos missing from $s", s.any { it.startsWith("$pos TYRE LOW") })
            assertTrue("$s", "ALL NORMAL" !in s)
        }
    }

    @Test fun `rear only caution and high use the same limits as a complete set`() {
        for ((psi, word) in listOf(32.0 to "PRESSURE", 52.0 to "HIGH")) {
            val s = said { reply(VehicleState(isConnected = true, lastUpdate = now), 0x2815, psi) }
            assertTrue("$s", s.any { it.startsWith("RR TYRE $word") })
        }
    }

    @Test fun `tyre alert near Low does not round up to the threshold`() {
        val s = tyreAlerts(said { car(lf = 29.95) })
        assertTrue("$s", s.any { it.startsWith("FL 29.95 psi LOW") })
    }

    @Test fun `DRIVE uses strict boundaries for decimal limits from Settings`() {
        val p = UserPrefs(tireLowPsi = 33.95f, tireWarnPsi = 35.05f, tireHighPsi = 50.05f)
        val boundary = tyreAlerts(said(p) { car(lf = 33.95, rf = 35.05, rr = 50.05) })
        assertTrue("$boundary", boundary.any { it.startsWith("FL TYRE PRESSURE") })
        assertTrue("$boundary", boundary.none { "LOW" in it || "HIGH" in it })
        val beyond = tyreAlerts(said(p) { car(lf = 33.9, rr = 50.1) })
        assertTrue("$beyond", beyond.any { "LOW" in it } && beyond.any { "HIGH" in it })
    }

    @Test fun `a metric low limit entered between BCM steps is visibly above a low reading`() {
        for ((unit, entry, expected) in listOf(Triple("KPA", "211", "210.98"), Triple("BAR", "2.11", "2.1098"))) {
            val low = TyreThreshold.of(30f, unit).edit(entry).resolvePsi(unit)!!
            val prefs = UserPrefs(tireUnit = unit, tireLowPsi = low)
            val texts = tyreAlerts(said(prefs) { car(lf = 30.60) })
            assertTrue("$texts", texts.any { it.startsWith("FL $expected ${prefs.tireLabel} LOW") })
        }
    }

    /** Give VEHICLE a current, normal oil reading so it can otherwise report ALL NORMAL. */
    private fun withOil(vs: VehicleState, oilC: Double = 90.0): VehicleState =
        vs.copy(oilTempC = oilC, fieldLastUpdateMs = vs.fieldLastUpdateMs + ("oilTempC" to now))

    @Test fun `held pressure leaves no all clear even if the other wheels are current`() {
        for (psi in listOf(29.95, 38.0, 50.05)) {
            val s = said { withOil(car(lf = psi, lfAgeMs = 61_000L)) }
            assertTrue("$s", "STALE DATA" in s && "ALL NORMAL" !in s)
            assertEquals("$s", emptyList<String>(), tyreAlerts(s))
        }
    }

    @Test fun `all held after a low reading says stale data until pressures recover`() {
        val held = said { withOil(car(lf = 29.95, lfAgeMs = 65_000L, othersAgeMs = 65_000L)) }
        assertTrue("$held", "STALE DATA" in held && "ALL NORMAL" !in held)
        assertEquals("$held", emptyList<String>(), tyreAlerts(held))
        val recovered = said { withOil(car(lf = 36.0)) }
        assertTrue("$recovered", "ALL NORMAL" in recovered && "STALE DATA" !in recovered)
    }

    @Test fun `held pressure does not replace a live warning or the offline label`() {
        val live = said { withOil(car(lf = 29.95, lfAgeMs = 61_000L, rr = 50.05)) }
        assertTrue("$live", "RR TYRE HIGH" in live && "STALE DATA" !in live)
        val hot = said { withOil(car(lf = 25.0, lfAgeMs = 61_000L), oilC = 160.0) }
        assertTrue("$hot", "OIL CRITICAL" in hot && "STALE DATA" !in hot)
        val off = said { withOil(car(lf = 29.95, connected = false)) }
        assertTrue("$off", "OFFLINE · LAST KNOWN" in off && "ALL NORMAL" !in off)
    }

    @Test fun `only held pressures affect the all-clear after the last current warning`() {
        for (age in listOf<Long?>(null, -10_000L, 61_000L)) {
            val s = said {
                val vs = withOil(car(lf = 36.0))
                val stamps = vs.fieldLastUpdateMs - "tirePressRR"
                vs.copy(fieldLastUpdateMs = if (age == null) stamps else stamps + ("tirePressRR" to now - age))
            }
            assertTrue("$age $s", "STALE DATA" in s && "ALL NORMAL" !in s)
        }
        val tempOnly = said {
            val vs = withOil(car(lf = 36.0))
            vs.copy(tireTempLF = 19.0, fieldLastUpdateMs = vs.fieldLastUpdateMs + ("tireTempLF" to now - 61_000L))
        }
        assertTrue("$tempOnly", "ALL NORMAL" in tempOnly && "STALE DATA" !in tempOnly)
    }

    @Test fun `a current imbalance replaces an otherwise normal summary without a new banner`() {
        val prefs = UserPrefs(tireLowPsi = 28f, tireWarnPsi = 30f)
        for (high in listOf(35.75, 35.8, 35.85)) {
            val s = said(prefs) { withOil(car(lf = 31.8, rf = high, lr = 34.5, rr = 35.0)) }
            assertEquals("$high $s", high < 35.8, "ALL NORMAL" in s)
            assertEquals("$high $s", if (high < 35.8) 0 else 1, s.count { it == "TYRE IMBALANCE" })
            assertTrue("$s", tyreAlerts(s).all { it == "TYRE IMBALANCE" })
        }
        val metric = said(UserPrefs(tireUnit = "KPA")) { withOil(car(lf = 36.05, rf = 35.1, lr = 39.2, rr = 37.95)) }
        assertTrue("$metric", "TYRE IMBALANCE" in metric && "ALL NORMAL" !in metric)
    }

    @Test fun `imbalance excludes a held corner and never displaces a current individual alert`() {
        val stale = said { withOil(car(lf = 42.0, lfAgeMs = 61_000L)) }
        assertTrue("$stale", "STALE DATA" in stale && "TYRE IMBALANCE" !in stale)
        val live = said { withOil(car(lf = 38.0, rr = 29.95)) }
        assertTrue("$live", "RR TYRE LOW" in live && "TYRE IMBALANCE" !in live)
    }

    @Test fun `a caution retains the same sensor step as the card near the imbalance limit`() {
        for (high in listOf(35.7, 35.75, 35.8)) {
            val s = tyreAlerts(said { car(lf = 31.75, rf = high, lr = 34.5, rr = 35.0) })
            assertTrue("$high $s", "FL 31.75 psi" in s)
            assertTrue("$high $s", s.any { it.startsWith("FL TYRE PRESSURE") } && "TYRE IMBALANCE" !in s)
        }
    }
}
