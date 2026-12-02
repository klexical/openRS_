package com.openrs.dash

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.test.core.app.ApplicationProvider
import com.openrs.dash.ui.BleDevicePickerDialog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
 * #218, the picker with the phone's Bluetooth off. `BlePickerScanTest` drives the scanner with a fake platform; here
 * the production [BleDevicePickerDialog] is composed over the scanner's own Android backend, with the platform's
 * Bluetooth adapter switched off (Robolectric's stand-in for the radio, not a phone's). The picker must say that the
 * phone's Bluetooth is off and offer to turn it on, never "No adapter found" (no scan ran); its button starts Android's
 * enable prompt; and when the radio comes on elsewhere the picker scans by itself, in place.
 * Teardown as the Compose rule in `.claude/rules/android-general.md` says.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w411dp-h914dp-xxhdpi", application = OpenRSDashApp::class)
class BlePickerPhoneBluetoothOffTest {

    private val app: Context get() = ApplicationProvider.getApplicationContext()
    private fun radio(): BluetoothAdapter = (app.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter

    private fun idle(frames: Int) = repeat(frames) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16)) }

    private fun nodes(n: SemanticsNode): List<SemanticsNode> = listOf(n) + n.children.flatMap { nodes(it) }
    private fun texts(n: SemanticsNode) = nodes(n).flatMap { m -> m.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } }

    private fun windows(): List<View> {
        val wmg = Class.forName("android.view.WindowManagerGlobal").getMethod("getInstance").invoke(null)
        @Suppress("UNCHECKED_CAST")
        return (wmg.javaClass.getDeclaredField("mViews").apply { isAccessible = true }.get(wmg) as List<View>).toList()
    }

    /** The picker's own Compose root (a dialog is a window of its own), or null when none is showing. */
    private fun pickerRoot(): SemanticsNode? {
        fun find(v: View): ViewRootForTest? = v as? ViewRootForTest
            ?: (v as? ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { find(g.getChildAt(it)) } }
        return windows().asReversed().filter { it.isAttachedToWindow }.mapNotNull { find(it) }
            .map { it.semanticsOwner.unmergedRootSemanticsNode }
            .firstOrNull { "SCAN FOR DEVICES" in texts(it) }
    }

    /** Taps the nearest clickable node at or above the one showing [text]. */
    private fun SemanticsNode.tap(text: String) {
        var n: SemanticsNode? = nodes(this).first { m -> m.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == text } }
        while (n != null && !n.config.contains(SemanticsActions.OnClick)) n = n.parent
        n!!.config[SemanticsActions.OnClick].action!!.invoke()
        idle(10)
    }

    /** Opens the picker with the Bluetooth permissions granted and the phone's radio [on], and hands [after] what it says. */
    private fun picker(on: Boolean, after: (activity: ComponentActivity, says: () -> List<String>) -> Unit) {
        shadowOf(app as android.app.Application).grantPermissions(
            Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        shadowOf(radio()).setEnabled(on)
        // Frames only when this test idles the looper, 16 ms each: left to itself the scanning indicator's endless
        // animation runs the clock past the scan's 18 s limit inside one idle
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        activity.setContent { BleDevicePickerDialog(onDeviceSelected = { _, _ -> }, onDismiss = {}) }
        idle(10)
        try {
            after(activity) { idle(10); texts(assertNotNull("the picker is showing", pickerRoot()).let { pickerRoot()!! }) }
        } finally {
            controller.pause().stop().destroy()
            idle(8)
        }
    }

    private companion object {
        const val OFF = "Phone Bluetooth is off"
        const val TURN_ON = "TURN ON BLUETOOTH"
        const val NO_ADAPTER = "No adapter found"
        const val SCANNING = "Scanning..."
    }

    @Test fun `with the phone's Bluetooth off the picker says so and offers to turn it on - never 'No adapter found'`() =
        picker(on = false) { _, says ->
            val shown = says()
            assertTrue("the picker names the phone's Bluetooth: $shown", OFF in shown)
            assertTrue("the picker offers to turn it on: $shown", TURN_ON in shown)
            assertFalse("no scan ran, so nothing says no adapter was found: $shown", NO_ADAPTER in shown)
            assertFalse("no scan ran, so no Scan Again either: $shown", "SCAN AGAIN" in shown)
            assertFalse("and nothing says a scan is running: $shown", SCANNING in shown)
            idle(1300)   // past the scan's own time limit (18 s): with no scan there is nothing to end as 'not found'
            assertFalse("still no 'No adapter found' later: ${says()}", NO_ADAPTER in says())
        }

    @Test fun `TURN ON BLUETOOTH starts Android's own enable prompt`() = picker(on = false) { activity, says ->
        assertTrue(TURN_ON in says())
        pickerRoot()!!.tap(TURN_ON)
        val started = shadowOf(activity).nextStartedActivityForResult
        assertNotNull("the button starts an activity for its result", started)
        assertEquals(BluetoothAdapter.ACTION_REQUEST_ENABLE, started!!.intent.action)
    }

    @Test fun `Bluetooth turned on elsewhere - the open picker leaves the message and scans by itself`() =
        picker(on = false) { activity, says ->
            assertTrue(OFF in says())
            shadowOf(radio()).setEnabled(true)
            activity.sendBroadcast(Intent(BluetoothAdapter.ACTION_STATE_CHANGED)
                .setPackage(activity.packageName)
                .putExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.STATE_ON))
            val shown = says()
            assertFalse("the message goes when the radio is on: $shown", OFF in shown)
            assertFalse("the offer goes with it: $shown", TURN_ON in shown)
            assertTrue("a scan is running: $shown", SCANNING in shown)
        }

    @Test fun `control - with the phone's Bluetooth on the picker scans at once and shows no such message`() =
        picker(on = true) { _, says ->
            val shown = says()
            assertFalse("no Bluetooth-off message with the radio on: $shown", OFF in shown)
            assertTrue("a scan is running: $shown", SCANNING in shown)
        }
}
