package com.openrs.dash

import android.os.Looper
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.openrs.dash.can.ObdResponseParser
import com.openrs.dash.data.ObdMerge
import com.openrs.dash.data.VehicleState
import com.openrs.dash.ui.UnifiedChassisSection
import com.openrs.dash.ui.UserPrefs
import com.openrs.dash.ui.TyreThreshold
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
 * REQ-rc8-app-capture-improvements, "THERMAL tyre illustration": the TYRES panel judges a wheel only by a current reading.
 * A held pressure (its own stamp older than 60 s, or the link down) is last-known: it raises no live LOW chip and takes no
 * part in the imbalance check; a held low pressure stays on screen as "WAS LOW" with its age. Read from the production
 * panel (`UnifiedChassisSection`) by what it says on screen. Pressures arrive through the real BCM reply path
 * (parser → ObdMerge), then the stamp is aged; the values are synthetic.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w411dp-h914dp-xxhdpi", application = OpenRSDashApp::class)
class TyrePanelFreshnessTest {

    private val now get() = System.currentTimeMillis()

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

    /** Four replies through the parser; then each wheel's stamp is moved [ageMs] into the past (0 = just now). */
    private fun car(lf: Double, rf: Double = 38.0, lr: Double = 38.0, rr: Double = 38.0,
                    lfAgeMs: Long = 0L, othersAgeMs: Long = 0L, connected: Boolean = true): VehicleState {
        var vs = VehicleState(isConnected = true)
        vs = reply(vs, 0x2813, lf); vs = reply(vs, 0x2814, rf); vs = reply(vs, 0x2816, lr); vs = reply(vs, 0x2815, rr)
        assertTrue("the four pressures decoded: $vs", listOf(vs.tirePressLF, vs.tirePressRF, vs.tirePressLR, vs.tirePressRR).all { it > 0 })
        val t = now
        val stamps = vs.fieldLastUpdateMs + mapOf(
            "tirePressLF" to t - lfAgeMs, "tirePressRF" to t - othersAgeMs,
            "tirePressLR" to t - othersAgeMs, "tirePressRR" to t - othersAgeMs)
        return vs.copy(fieldLastUpdateMs = stamps, tpmsLastUpdate = t - minOf(lfAgeMs, othersAgeMs), isConnected = connected)
    }

    private fun idleFrames(n: Int) = repeat(n) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16)) }

    /** Every text the TYRES + AWD section shows for [state] (unmerged tree). */
    private fun said(prefs: UserPrefs = UserPrefs(), state: () -> VehicleState): List<String> {
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        val vs = androidx.compose.runtime.mutableStateOf(state())
        activity.setContent { Column(Modifier.fillMaxSize()) { UnifiedChassisSection(vs.value, prefs) } }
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

    private fun liveLow(said: List<String>) = said.filter { it.endsWith(" LOW") && !it.contains("WAS LOW") }
    private fun imbalance(said: List<String>) = said.filter { it.startsWith("PRESSURE IMBALANCE") }

    @Test fun `control - a current low pressure raises the live LOW chip`() {
        val s = said { car(lf = 25.0) }
        assertEquals(listOf("FRONT LEFT LOW"), liveLow(s))
        assertTrue("no stale wording for a current reading: $s", s.none { it.startsWith("STALE") || it.contains("WAS LOW") })
    }

    @Test fun `one stale low wheel beside three current ones - no live LOW chip, no imbalance, WAS LOW with its age`() {
        val s = said { car(lf = 25.0, lfAgeMs = 3 * 60_000L + 5_000L) }
        assertEquals("a held pressure is not a live alarm: $s", emptyList<String>(), liveLow(s))
        assertEquals("a held pressure is not compared with current ones: $s", emptyList<String>(), imbalance(s))
        assertTrue("the card keeps the fact with its age: $s", "WAS LOW 3m" in s)
        assertTrue("the panel keeps the fact with its age: $s", "FRONT LEFT WAS LOW · 3m AGO" in s)
        assertTrue("the last-known value stays on the card: $s", "25.0" in s)
    }

    @Test fun `one stale in-range wheel reads STALE with its age and raises nothing`() {
        val s = said { car(lf = 38.0, lfAgeMs = 2 * 60_000L + 1_000L) }
        assertTrue("$s", "STALE 2m" in s)
        assertEquals(emptyList<String>(), liveLow(s) + imbalance(s) + s.filter { it.contains("WAS LOW") })
    }

    @Test fun `whole-link loss - every wheel is last-known at once, a low one is WAS LOW, nothing is a live alarm`() {
        val s = said { car(lf = 25.0, lfAgeMs = 20_000L, othersAgeMs = 20_000L, connected = false) }
        assertEquals("$s", emptyList<String>(), liveLow(s) + imbalance(s))
        assertTrue("$s", "WAS LOW 20s" in s)
        assertEquals("the three in-range wheels read STALE with their age: $s", 3, s.count { it == "STALE 20s" })
        assertTrue("$s", "FRONT LEFT WAS LOW · 20s AGO" in s)
    }

    @Test fun `reconnect - a new reply makes the wheel current again`() {
        val held = car(lf = 25.0, lfAgeMs = 5 * 60_000L, othersAgeMs = 5 * 60_000L, connected = false)
        val back = reply(held.copy(isConnected = true), 0x2813, 24.0)        // the low wheel answers again, still low
        val s = said { back }
        assertEquals("$s", listOf("FRONT LEFT LOW"), liveLow(s))
        assertTrue("its card is live again: $s", s.none { it.startsWith("WAS LOW") })
        assertEquals("the three not yet re-read stay last-known: $s", 3, s.count { it == "STALE 5m" })
        val healed = reply(held.copy(isConnected = true), 0x2813, 38.0)      // or it answers in range: the old fact is gone
        val s2 = said { healed }
        assertEquals("$s2", emptyList<String>(), liveLow(s2) + s2.filter { it.contains("WAS LOW") })
    }

    @Test fun `BAR - the last-known value and the wording are the same rule in the other unit`() {
        val s = said(UserPrefs(tireUnit = "BAR")) { car(lf = 25.0, lfAgeMs = 3 * 60_000L + 5_000L) }
        assertTrue("25.0 psi shown as 1.72 bar: $s", "1.72" in s)
        assertTrue("$s", "WAS LOW 3m" in s && "FRONT LEFT WAS LOW · 3m AGO" in s)
        assertEquals("$s", emptyList<String>(), liveLow(s) + imbalance(s))
    }

    @Test fun `pressure cannot make an old temperature current and a fresh temperature can stand alone`() {
        val c = UserPrefs(tempUnit = "C")
        val stale = said(c) {
            car(lf = 38.0).copy(tireTempLF = 19.0, tireTempRF = 0.0)
                .markFresh("tireTempLF", now = now - 61_000L).markFresh("tireTempRF", now = now)
        }
        assertEquals("$stale", 1, stale.count { it == "TEMP STALE" })
        assertTrue("$stale", "0°C" in stale)
        val alone = said(c) {
            VehicleState(isConnected = true, tireTempRR = 19.0).markFresh("tireTempRR", now = now)
        }
        assertTrue("$alone", "19°C" in alone && "TEMP STALE" !in alone)
    }

    @Test fun `tyre temperatures without a valid age or connection are visibly stale`() {
        val s = said {
            car(lf = 38.0, connected = false).copy(tireTempLF = 19.0).markFresh("tireTempLF", now = now)
        }
        assertTrue("$s", "TEMP STALE" in s)
        val clock = said {
            car(lf = 38.0).copy(tireTempLR = 21.0, tireTempRR = 22.0).markFresh("tireTempLR", now = now + 60_000L)
        }
        assertEquals("$clock", 2, clock.count { it == "TEMP STALE" })
    }

    @Test fun `the current pressure word and session change are both on the card`() {
        val s = said(UserPrefs(tireUnit = "PSI")) {
            val vs = car(lf = 32.0)
            vs.copy(session = vs.session.copy(tireStartLF = 33.0))
        }
        assertTrue("$s", "CAUTION" in s && "▼ -1.0 psi" in s)
    }

    @Test fun `an alert does not round an adjacent pressure to the very limit it crossed`() {
        val psi = said(UserPrefs(tireUnit = "PSI")) { car(lf = 29.95, rf = 33.95) }
        assertTrue("$psi", "29.95" in psi && "33.95" in psi && "LOW" in psi && "CAUTION" in psi)
        val bar = said(UserPrefs(tireUnit = "BAR")) { car(lf = 50.05) }
        assertTrue("$bar", "3.451" in bar && "HIGH" in bar)
        val kpa = said(UserPrefs(tireUnit = "KPA")) { car(lf = 33.95) }
        assertTrue("$kpa", "234.1" in kpa)
    }

    @Test fun `kPa and bar show the same side of the custom low limit as the alert`() {
        val prefs = UserPrefs(tireLowPsi = 34f, tireWarnPsi = 36f)
        val kpa = said(prefs.copy(tireUnit = "KPA")) { car(lf = 33.95, rf = 34.0) }
        assertTrue("$kpa", "234.1" in kpa && "LOW ALERT < 234.4 kPa" in kpa && "234.4" in kpa)
        assertEquals(listOf("FRONT LEFT LOW"), liveLow(kpa))
        val bar = said(prefs.copy(tireUnit = "BAR")) { car(lf = 33.95, rf = 34.0) }
        assertTrue("$bar", "2.341" in bar && "LOW ALERT < 2.344 bar" in bar && "2.344" in bar)
        assertEquals(listOf("FRONT LEFT LOW"), liveLow(bar))
    }

    @Test fun `a reading exactly at a saved hundredth psi limit is on the boundary`() {
        val prefs = UserPrefs(tireLowPsi = 33.95f, tireWarnPsi = 35.05f, tireHighPsi = 50.05f)
        val s = said(prefs.copy(tireUnit = "PSI")) { car(lf = 33.95, rf = 35.05, lr = 50.05, rr = 36.0) }
        assertTrue("$s", "LOW ALERT < 33.95 psi" in s && "33.95" in s && "50.05" in s)
        assertTrue("$s", liveLow(s).isEmpty() && "HIGH" !in s)
        assertEquals("$s", 1, s.count { it == "CAUTION" })
    }

    @Test fun `a metric low limit entered between BCM steps is visibly above a low reading`() {
        for ((unit, entry, expected) in listOf(Triple("KPA", "211", "210.98"), Triple("BAR", "2.11", "2.1098"))) {
            val low = TyreThreshold.of(30f, unit).edit(entry).resolvePsi(unit)!!
            val prefs = UserPrefs(tireUnit = unit, tireLowPsi = low)
            val limit = "${TyreThreshold.of(low, unit).text} ${prefs.tireLabel}"
            val texts = said(prefs) { car(lf = 30.60) }
            assertTrue("$texts", expected in texts && "LOW ALERT < $limit" in texts)
            assertEquals(listOf("FRONT LEFT LOW"), liveLow(texts))
        }
    }

    @Test fun `mixed-unit limits use the same precision for a reading at Low and the footer`() {
        for ((unit, input, shown) in listOf(Triple("KPA", "194", "193.05"), Triple("BAR", "1.94", "1.9305"))) {
            val warn = TyreThreshold.of(34f, unit).edit(input).resolvePsi(unit)!!
            val p = UserPrefs(tireLowPsi = 28f, tireWarnPsi = warn, tireUnit = unit)
            val s = said(p) { car(lf = 28.0, rf = 27.95, lr = 28.05) }
            assertTrue("$s", shown in s && "LOW ALERT < $shown ${p.tireLabel}" in s)
            assertEquals(listOf("FRONT RIGHT LOW"), liveLow(s))
            assertEquals("$s", 2, s.count { it == "CAUTION" })
        }
    }
}
