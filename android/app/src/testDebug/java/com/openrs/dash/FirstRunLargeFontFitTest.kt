package com.openrs.dash

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.openrs.dash.data.DriveState
import com.openrs.dash.data.VehicleState
import com.openrs.dash.ui.AppHeader
import com.openrs.dash.ui.Bg
import com.openrs.dash.ui.BottomNavBar
import com.openrs.dash.ui.DrivePage
import com.openrs.dash.ui.GaragePage
import com.openrs.dash.ui.LinkControl
import com.openrs.dash.ui.LinkUi
import com.openrs.dash.ui.LocalThemeAccent
import com.openrs.dash.ui.PerfPage
import com.openrs.dash.ui.PermissionReasonDialog
import com.openrs.dash.ui.PermissionReasons
import com.openrs.dash.ui.Surf
import com.openrs.dash.ui.TempsPage
import com.openrs.dash.ui.ThermalReadinessSession
import com.openrs.dash.ui.UserPrefs
import com.openrs.dash.ui.UserPrefsStore
import com.openrs.dash.ui.legibleAccent
import com.openrs.dash.ui.trip.TripPage
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowChoreographer
import java.time.Duration

/**
 * #773 at the phone's font size 1.0, 1.3 and 2.0, 360 × 720 dp, under the app's header and tab bar: DRIVE's setup card
 * (Wi-Fi and Bluetooth), the not-connected row with and without its hint on every tab that shows it, and the two
 * permission lines. [TextFitAudit] reads the whole page, below the screenful too: no letter cut, no word broken, nothing
 * off the screen or run together. At font 2.0 the setup card's step numbers were cut by their fixed 24 dp circles.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w360dp-h720dp-xxhdpi", application = OpenRSDashApp::class)
class FirstRunLargeFontFitTest {

    private val offline = VehicleState(isConnected = false)

    @After fun tearDown() {
        OpenRSDashApp.instance.liveTelemetry.showForTest(VehicleState())
        RuntimeEnvironment.setFontScale(1f)
        UserPrefsStore.resetForTest()
        idle(8)
    }

    private fun idle(frames: Int) = repeat(frames) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16)) }

    private fun control(link: LinkUi, method: String) =
        LinkControl(link, method, cancelable = true, setupProblem = null, onConnect = {}, onCancel = {})

    /** MainActivity's frame: header, the page, the bottom tab bar over it. */
    @Composable private fun Frame(tab: Int, link: LinkUi, prefs: UserPrefs, page: @Composable () -> Unit) {
        val accent = legibleAccent(prefs.themeAccent, false)
        CompositionLocalProvider(LocalThemeAccent provides accent) {
            MaterialTheme(colorScheme = darkColorScheme(background = Bg, surface = Surf, primary = accent)) {
                val haze = remember { HazeState() }
                Box(Modifier.fillMaxSize().background(Bg)) {
                    Box(Modifier.fillMaxSize().background(Bg).hazeSource(haze)) {
                        Column(Modifier.fillMaxSize()) {
                            AppHeader(vs = offline, prefs = prefs, onSettings = {}, onConnect = {}, onDisconnect = {},
                                onReconnect = {}, link = link)
                            Box(Modifier.weight(1f)) { page() }
                        }
                    }
                    BottomNavBar(selected = tab, onSelect = {}, hazeState = haze, modifier = Modifier.align(Alignment.BottomCenter))
                }
            }
        }
    }

    private fun faults(case: String, fontScale: Float, content: @Composable () -> Unit): List<String> {
        RuntimeEnvironment.setFontScale(fontScale)
        UserPrefsStore.resetForTest()
        OpenRSDashApp.instance.liveTelemetry.showForTest(offline)
        ThermalReadinessSession.reset()
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            controller.get().setContent { content() }
            idle(80)
            return TextFitAudit.audit(TextFitAudit.windows()).map { "[$case, font $fontScale] $it" }
        } finally {
            controller.pause().stop().destroy()
            idle(8)
        }
    }

    private val fonts = listOf(1.0f, 1.3f, 2.0f)

    @Test fun `DRIVE's setup card fits at every font, Wi-Fi and Bluetooth`() {
        val found = fonts.flatMap { font ->
            listOf("WIFI", "BLUETOOTH").flatMap { method ->
                val p = UserPrefs(connectionMethod = method)
                faults("setup card $method", font) {
                    Frame(0, LinkUi.OFFLINE, p) { DrivePage(vs = offline, p = p, link = LinkUi.OFFLINE, showSetup = true) }
                }
            }
        }
        assertTrue(found.joinToString("\n"), found.isEmpty())
    }

    @Test fun `the not-connected row fits on every tab at every font, with its hint after a failed connect`() {
        val found = fonts.flatMap { font ->
            listOf(LinkUi.OFFLINE to "WIFI", LinkUi.FAILED to "WIFI", LinkUi.FAILED to "BLUETOOTH", LinkUi.CONNECTING to "WIFI")
                .flatMap { (link, method) ->
                    val p = UserPrefs(connectionMethod = method)
                    val c = control(link, method)
                    faults("DRIVE $link $method", font) { Frame(0, link, p) { DrivePage(vs = offline, p = p, link = link) } } +
                        faults("PERF $link $method", font) { Frame(1, link, p) { PerfPage(offline, p, onReset = {}, control = c) } } +
                        faults("THERMAL $link $method", font) { Frame(2, link, p) { TempsPage(offline, p, control = c) } } +
                        faults("GARAGE $link $method", font) {
                            Frame(4, link, p) {
                                GaragePage(debugLines = emptyList(), vs = offline, p = p,
                                    snackbarHostState = remember { SnackbarHostState() }, control = c)
                            }
                        }
                }
        }
        assertTrue(found.joinToString("\n"), found.isEmpty())
    }

    @Test fun `the two permission lines fit at every font`() {
        val found = fonts.flatMap { font ->
            val p = UserPrefs()
            faults("notifications line", font) {
                Frame(0, LinkUi.OFFLINE, p) {
                    DrivePage(vs = offline, p = p, link = LinkUi.OFFLINE)
                    PermissionReasonDialog(PermissionReasons.NOTIFICATIONS, onContinue = {}, onNotNow = {})
                }
            } + faults("location line", font) {
                Frame(3, LinkUi.OFFLINE, p) {
                    TripPage(DriveState(), offline, p, settled = false)
                    PermissionReasonDialog(PermissionReasons.LOCATION, onContinue = {}, onNotNow = {})
                }
            }
        }
        assertTrue(found.joinToString("\n"), found.isEmpty())
    }
}
