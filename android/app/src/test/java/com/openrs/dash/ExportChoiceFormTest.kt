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
import androidx.compose.ui.state.ToggleableState
import com.openrs.dash.diagnostics.RawLogChoice
import com.openrs.dash.diagnostics.RawLogOffer
import com.openrs.dash.diagnostics.RawLogWindow
import com.openrs.dash.ui.ExportChoiceForm
import com.openrs.dash.ui.ExportChoiceText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
 * GARAGE's export choice (#767): the production form at 360 dp, driven through its semantics actions (no dialog
 * window; `ExportChoiceDialog` only wraps it). The whole log is chosen until the user picks a shorter part, an earlier
 * session goes in only when ticked, each option says what it adds, and nothing is exported before EXPORT. Made-up sizes
 * and times.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w360dp-h720dp-xxhdpi")
class ExportChoiceFormTest {
    private val mib = 1024L * 1024
    private val min = 60_000L

    private fun offer(free: Long = Long.MAX_VALUE) = RawLogOffer(
        windows = listOf(
            RawLogOffer.WindowOption(RawLogWindow.WHOLE, 94 * mib, 0, 102 * min),
            RawLogOffer.WindowOption(RawLogWindow.LAST_HOUR, 31 * mib, 40 * min, 62 * min),
            RawLogOffer.WindowOption(RawLogWindow.LAST_15_MIN, 8 * mib, 86 * min, 16 * min),
        ),
        earlier = listOf(
            RawLogOffer.EarlierSession(12, startedAtMs = 2_000L, lengthMs = 38 * min, bytes = 21 * mib),
            RawLogOffer.EarlierSession(11, startedAtMs = null, lengthMs = 0, bytes = 300_000),
        ),
        otherBytes = RawLogOffer.FIXED_BYTES, freeBytes = free,
    )

    private fun idle(n: Int = 4) = repeat(n) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16)) }

    private class Form(val exported: MutableList<RawLogChoice>, val cancelled: IntArray, val root: () -> SemanticsNode)

    private fun form(offer: RawLogOffer = offer(), block: Form.() -> Unit) {
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        val exported = mutableListOf<RawLogChoice>(); val cancelled = IntArray(1)
        activity.setContent {
            ExportChoiceForm(offer, onExport = { exported += it }, onCancel = { cancelled[0]++ }, whenText = { "made-up day, $it" })
        }
        idle()
        val compose = activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as ViewGroup
        try {
            Form(exported, cancelled) { (compose.getChildAt(0) as ViewRootForTest).semanticsOwner.unmergedRootSemanticsNode }.block()
        } finally {
            controller.pause().stop().destroy()
            idle(8)
        }
    }

    private fun all(n: SemanticsNode): List<SemanticsNode> = listOf(n) + n.children.flatMap { all(it) }
    private fun textsOf(n: SemanticsNode) = all(n).flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { t -> t.text } }
    private fun Form.texts() = textsOf(root())
    /** The option row (the node with the click action) that holds [title]. */
    private fun Form.row(title: String) = all(root()).single { it.config.getOrNull(SemanticsActions.OnClick) != null && title in textsOf(it) }
    private fun Form.tap(title: String) { row(title).config[SemanticsActions.OnClick].action!!.invoke(); idle() }
    private fun Form.selected(title: String) = row(title).config.getOrNull(SemanticsProperties.Selected) == true
    private fun Form.ticked(title: String) = row(title).config.getOrNull(SemanticsProperties.ToggleableState) == ToggleableState.On
    private fun Form.enabled(title: String) = row(title).config.getOrNull(SemanticsProperties.Disabled) == null

    @Test fun `each option says how long it is and what it adds, the whole log is chosen and no earlier session is ticked`() = form {
        val t = texts()
        assertTrue("$t", t.containsAll(listOf(ExportChoiceText.TITLE, ExportChoiceText.INTRO, ExportChoiceText.THIS_SESSION, ExportChoiceText.EARLIER)))
        assertTrue("$t", t.containsAll(listOf("Whole session", "1 h 42 min · 94 MB", "Last hour", "1 h 2 min · 31 MB", "Last 15 minutes", "16 min · 8 MB")))
        assertTrue("an earlier session reads its start, or its number when the header gives none: $t",
            t.containsAll(listOf("made-up day, 2000", "38 min · 21 MB", "Session 11", "under 1 min · under 1 MB")))
        assertTrue(selected("Whole session")); assertFalse(selected("Last hour")); assertFalse(selected("Last 15 minutes"))
        assertFalse(ticked("made-up day, 2000")); assertFalse(ticked("Session 11"))
        assertTrue("Raw logs in this export: 94 MB" in t)
        assertTrue("nothing is exported by opening the form", exported.isEmpty())
    }

    @Test fun `a shorter part and a ticked session change the sum, and EXPORT gives that choice`() = form {
        tap("Last 15 minutes"); tap("made-up day, 2000")
        assertTrue(selected("Last 15 minutes")); assertFalse(selected("Whole session")); assertTrue(ticked("made-up day, 2000"))
        assertTrue("${texts()}", "Raw logs in this export: 29 MB" in texts())
        tap("made-up day, 2000"); tap("Session 11")
        assertFalse(ticked("made-up day, 2000"))
        tap(ExportChoiceText.EXPORT)
        assertEquals(listOf(RawLogChoice(RawLogWindow.LAST_15_MIN, setOf(11))), exported)
        assertEquals(0, cancelled[0])
    }

    @Test fun `EXPORT untouched gives the whole log and no earlier session - CANCEL exports nothing`() = form {
        tap(ExportChoiceText.CANCEL)
        assertEquals(1, cancelled[0]); assertTrue(exported.isEmpty())
        tap(ExportChoiceText.EXPORT)
        assertEquals(listOf(RawLogChoice()), exported)
    }

    @Test fun `a choice the phone has no room for says so and cannot be exported - a smaller one can`() =
        form(offer(free = 60 * mib)) {
            assertTrue(ExportChoiceText.NO_SPACE in texts())
            assertFalse(enabled(ExportChoiceText.EXPORT))
            tap("Last hour")
            assertFalse("${texts()}", ExportChoiceText.NO_SPACE in texts())
            assertTrue(enabled(ExportChoiceText.EXPORT))
            tap("made-up day, 2000")
            assertTrue("31 + 21 MB and a tenth on top no longer fit", ExportChoiceText.NO_SPACE in texts())
        }

    @Test fun `every option and both buttons are at least 48 dp tall`() = form {
        val rows = listOf("Whole session", "Last hour", "Last 15 minutes", "made-up day, 2000", "Session 11", ExportChoiceText.CANCEL, ExportChoiceText.EXPORT)
        rows.forEach { assertTrue("$it: ${row(it).size.height} px", row(it).size.height >= 48 * 3) }
    }

    @Test fun `only earlier sessions to choose from - this session's log is not offered, and the sum starts at nothing`() =
        form(RawLogOffer(emptyList(), offer().earlier, RawLogOffer.FIXED_BYTES, Long.MAX_VALUE)) {
            assertFalse(ExportChoiceText.THIS_SESSION in texts())
            assertTrue("Raw logs in this export: 0 MB" in texts())
        }

    @Test fun `lengths read to the minute`() {
        assertEquals("under 1 min", ExportChoiceText.length(59_999))
        assertEquals("42 min", ExportChoiceText.length(42 * min + 30_000))
        assertEquals("1 h", ExportChoiceText.length(60 * min))
        assertEquals("3 h 5 min", ExportChoiceText.length(185 * min))
    }
}
