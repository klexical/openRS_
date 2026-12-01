package com.openrs.dash.testing

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.time.Duration

/**
 * #618 production path for the test runtime: three tests in one sandbox, in name order. The first composes (Compose's
 * global snapshot loop starts on the main dispatcher). The second never composes and writes snapshot state from a
 * background thread, then ends without idling the main looper: the dispatcher's message is still queued when Robolectric
 * clears the looper. The third composes and needs a recomposition after a state write.
 *
 * Red without [ComposeMainDispatcherRepair] registered: the third test sees 0 (the content never recomposed), the stall
 * that failed a random tail of the Compose and screenshot classes on CI. Green with it.
 */
@RunWith(RobolectricTestRunner::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class ComposeMainDispatcherRepairTest {
    private fun idle() = repeat(8) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16)) }

    /** Composes a counter, writes 1 to it outside the composition, and returns the value the content last read. */
    private fun recomposedValue(): Int {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val counter = mutableIntStateOf(0)
        var seen = -1
        try {
            controller.get().setContent { seen = counter.intValue; Text("count ${counter.intValue}") }
            idle()
            counter.intValue = 1
            idle()
        } finally {
            controller.pause().stop().destroy(); idle()
        }
        return seen
    }

    @Test fun `1 - a composing test recomposes after a state write`() =
        assertEquals("control: recomposed", 1, recomposedValue())

    @Test fun `2 - a test that never composes writes snapshot state from a background thread and ends`() {
        val state = mutableStateOf(0)
        Thread { state.value = 1 }.apply { start(); join() }
    }

    @Test fun `3 - the next composing test still recomposes after a state write`() {
        assertEquals("recomposed after the dropped dispatch", 1, recomposedValue())
        assertTrue("the earlier test left dropped dispatcher work (the case this class sets up)", ComposeMainDispatcherRepair.repairs > 0)
    }
}
