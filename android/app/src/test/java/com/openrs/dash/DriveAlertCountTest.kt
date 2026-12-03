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
 * #770 (UI review item 14): DRIVE's status line and its VEHICLE panel show one count of what is wrong, from one list
 * (`vehicleStatus()`): the "+N" beside each headline is the alerts that headline does not name. Before, the status line
 * counted only the non-temperature alerts while the panel counted all of them, so one screen read "+1" and "+3".
 * Read from the production page by what it says on screen; the pressures arrive through the real BCM reply path and the
 * temperatures are synthetic, stamped now.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w411dp-h914dp-xxhdpi", application = OpenRSDashApp::class)
class DriveAlertCountTest {

    private val now get() = System.currentTimeMillis()

    /** BCM 0x2813 (LF) / 0x2814 (RF) / 0x2816 (LR) / 0x2815 (RR) reply for [psi]: psi = ((raw / 3) + 22 / 3) × 0.145. */
    private fun tpms(did: Int, psi: Double): ByteArray {
        val raw = Math.round((psi / 0.145 - 22.0 / 3.0) * 3.0).toInt()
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

    /** Oil and coolant over critical, stamped now, on top of [base]. */
    private fun hot(base: VehicleState): VehicleState {
        val t = now
        return base.copy(oilTempC = 170.0, coolantTempC = 130.0,
            fieldLastUpdateMs = base.fieldLastUpdateMs + mapOf("oilTempC" to t, "coolantTempC" to t), lastUpdate = t)
    }

    /** Every "+N" DRIVE shows, as numbers: the status line's chip ("+3") and the VEHICLE summary's ("OIL CRITICAL  +3"). */
    private fun counts(said: List<String>) = said.mapNotNull { Regex("\\+(\\d+)$").find(it.trim())?.groupValues?.get(1)?.toInt() }

    @Test fun `control - a low tyre and low fuel read the same count in both places`() {
        val s = said { car(lf = 25.0).copy(fuelLevelPct = 5.0) }
        assertEquals("one '+1' on the status line, one on the panel: $s", listOf(1, 1), counts(s))
    }

    @Test fun `a low tyre, low fuel and two hot temperatures - the status line and the panel show one count`() {
        val s = said { hot(car(lf = 25.0).copy(fuelLevelPct = 5.0)) }
        val c = counts(s)
        assertEquals("a count on the status line and on the panel: $s", 2, c.size)
        assertEquals("four alerts, one named by each headline, three more: $s", listOf(3, 3), c)
    }

    @Test fun `one hot temperature and one low tyre - the tyre leads the status line, the oil the panel, both say +1`() {
        val s = said { hot(car(lf = 25.0)).copy(coolantTempC = 90.0) }
        assertEquals("$s", listOf(1, 1), counts(s))
    }

    /**
     * Fable's review of #770: once temperature alerts joined the status line's list, a hot oil kept that list non-empty,
     * so a tyre alert that cleared went at once instead of after the 3 s hold that stops a reading at its limit
     * flickering. The hold covers the alerts the line leads with, whatever temperature alerts are listed beside them.
     */
    @Test fun `a tyre alert that clears beside a hot oil is still held for 3 s`() {
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        val vs = androidx.compose.runtime.mutableStateOf(hot(car(lf = 25.0)).copy(coolantTempC = 90.0))
        activity.setContent { Box(Modifier.fillMaxSize()) { DrivePage(vs = vs.value, p = UserPrefs(), link = LinkUi.LIVE) } }
        idleFrames(8)
        fun shown(): List<String> {
            val compose = activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as ViewGroup
            val out = mutableListOf<String>()
            fun walk(n: SemanticsNode) {
                n.config.getOrNull(SemanticsProperties.Text)?.forEach { out += it.text }
                n.children.forEach { walk(it) }
            }
            walk((compose.getChildAt(0) as ViewRootForTest).semanticsOwner.unmergedRootSemanticsNode)
            return out
        }
        try {
            val before = shown()
            assertTrue("control - the low tyre leads the status line: $before", before.any { it.endsWith("TYRE LOW") })
            vs.value = hot(car(lf = 38.0)).copy(coolantTempC = 90.0)
            idleFrames(60)                                           // inside the hold
            val held = shown()
            assertTrue("the cleared tyre alert is still held: $held", held.any { it.endsWith("TYRE LOW") })
            // The hold's delay runs on kotlinx's default delay (real time: the UI dispatcher has no Delay of its own)
            Thread.sleep(3_300)
            idleFrames(20)
            val after = shown()
            assertTrue("control - and gone after the hold: $after", after.none { it.endsWith("TYRE LOW") })
        } finally {
            controller.pause().stop().destroy()
            idleFrames(8)
        }
    }
}
