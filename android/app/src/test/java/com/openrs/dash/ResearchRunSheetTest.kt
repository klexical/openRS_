package com.openrs.dash

import android.os.Looper
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.openrs.dash.diagnostics.ResearchDepth
import com.openrs.dash.diagnostics.ResearchRun
import com.openrs.dash.diagnostics.ResearchRun.End
import com.openrs.dash.diagnostics.ResearchRun.Phase
import com.openrs.dash.diagnostics.ResearchRun.Status
import com.openrs.dash.diagnostics.ResearchTarget
import com.openrs.dash.ui.ResearchRunContent
import com.openrs.dash.ui.ResearchRunText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/**
 * The research run's sheet (#708): before a run it says what will be asked and offers the two depths, and offers
 * neither while a run may not start; while it runs it offers only STOP; after it, it names a fault code that appeared.
 * The production content, read by what it says and pressed through its semantics actions.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w411dp-h914dp-xxhdpi")
class ResearchRunSheetTest {

    private val started = mutableListOf<Pair<ResearchDepth, String?>>()
    private var stops = 0

    private fun <T> shown(state: ResearchRun.State, refusal: ResearchRun.Refusal?, body: (said: List<String>, press: (String) -> Boolean) -> T): T {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        activity.setContent {
            ResearchRunContent(state, refusal, batteryText = "Battery state of charge (BCM): 80%", nowMs = 60_000L,
                onStart = { d, m -> started += d to m }, onStop = { stops++ }, deepModules = listOf("PCM", "BCM"))
        }
        idle(6)
        val compose = activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as ViewGroup
        fun all(n: SemanticsNode): List<SemanticsNode> = listOf(n) + n.children.flatMap { all(it) }
        fun nodes() = all((compose.getChildAt(0) as ViewRootForTest).semanticsOwner.rootSemanticsNode)
        fun SemanticsNode.texts() = config.getOrNull(SemanticsProperties.Text)?.map { it.text }.orEmpty()
        try {
            return body(nodes().flatMap { it.texts() }) { text ->
                val node = nodes().firstOrNull { n -> n.config.contains(SemanticsActions.OnClick) && n.texts().any { it == text } &&
                    n.config.getOrNull(SemanticsProperties.Disabled) == null }
                node?.config?.get(SemanticsActions.OnClick)?.action?.invoke().also { idle(4) } != null
            }
        } finally { controller.pause().stop().destroy(); idle(8) }
    }

    private fun idle(n: Int) = repeat(n) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16)) }

    private fun target(module: String, confirmed: Boolean = true) =
        ResearchTarget(module, "$module module", 0x700, firstContact = !confirmed, confirmed = confirmed, dids = (1..10).toList())

    @Test fun `before a run it says what is asked and starts either depth`() = shown(ResearchRun.State(), null) { said, press ->
        assertTrue(said.toString(), ResearchRunText.WHAT in said && ResearchRunText.PARKED in said)
        assertTrue(said.toString(), "Battery state of charge (BCM): 80%" in said)
        assertTrue(press(ResearchRunText.QUICK)); assertTrue(press("BCM"))
        assertEquals(listOf(ResearchDepth.QUICK to null, ResearchDepth.DEEP to "BCM"), started)
        assertFalse("no STOP with nothing running", ResearchRunText.STOP in said)
    }

    @Test fun `a run that may not start says why and offers no start`() =
        shown(ResearchRun.State(), ResearchRun.Refusal.MOVING) { said, press ->
            assertTrue(said.toString(), ResearchRun.Refusal.MOVING.text in said)
            assertFalse(press(ResearchRunText.QUICK)); assertFalse(press("PCM"))
            assertEquals(emptyList<Pair<ResearchDepth, String?>>(), started)
        }

    @Test fun `while it runs it shows each module and offers only STOP`() {
        val state = ResearchRun.State(phase = Phase.MODULES, startedAtMs = 0L, targets = listOf(
            ResearchRun.TargetState(target("PCM"), Status.READING, asked = 6, found = 4, refused = 2),
            ResearchRun.TargetState(target("PAM", confirmed = false)),
        ))
        shown(state, ResearchRun.Refusal.RUNNING) { said, press ->
            assertTrue(said.toString(), "Asking every module" in said)
            assertTrue(said.toString(), "6 of 20 reads · about 140 s left".replace("140 s", "2 min") in said)
            assertTrue(said.toString(), "reading… 6 of 10" in said && "waiting" in said && "PAM ?" in said)
            assertTrue("an address from another platform says so: $said", said.any { it.endsWith("unconfirmed here") })
            assertFalse(said.toString(), ResearchRunText.QUICK in said)
            assertTrue(press(ResearchRunText.STOP)); assertEquals(1, stops)
        }
    }

    @Test fun `a finished run names the fault codes that appeared`() {
        val done = ResearchRun.State(phase = Phase.DONE, end = End.COMPLETE, newCodes = listOf("PCM U0100"),
            targets = listOf(ResearchRun.TargetState(target("PCM"), Status.DONE, asked = 10, found = 7, refused = 2, silent = 1)))
        shown(done, null) { said, _ ->
            assertTrue(said.toString(), "Finished" in said && "New after the run: PCM U0100" in said)
            assertTrue(said.toString(), "7 answered · 2 refused · 1 silent" in said)
        }
        assertEquals("No new fault codes after the run" to false, ResearchRunText.faultCodes(done.copy(newCodes = emptyList())))
        assertEquals("No closing fault-code scan: the car moved" to false, ResearchRunText.faultCodes(done.copy(end = End.MOVED, newCodes = null)))
        assertEquals("Stopped: the car moved", ResearchRunText.heading(done.copy(end = End.MOVED)))
        assertEquals("No closing fault-code scan: the car's speed is not known" to false,
            ResearchRunText.faultCodes(done.copy(end = End.SPEED_UNKNOWN, newCodes = null)))
        assertEquals("Stopped: the car's speed is not known", ResearchRunText.heading(done.copy(end = End.SPEED_UNKNOWN)))
    }

    @Test fun `the press watch's words say the hands-off time, then each change with its count and age`() {
        assertEquals("Hands off for 3 s: learning what changes by itself", ResearchRunText.baseline(2_100L))
        val c = com.openrs.dash.diagnostics.PressWatch.Change(0x2D8, 0, 0x80, 3, lastAtMs = 52_000L)
        assertEquals("3 times · 8 s ago · ID not decoded", ResearchRunText.change(c, 60_000L, decoded = false))
        assertEquals("1 time · now · ID the app decodes", ResearchRunText.change(c.copy(count = 1, lastAtMs = 60_000L), 60_000L, decoded = true))
    }
}
