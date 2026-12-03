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
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import android.view.ViewGroup
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureScreenRoboImage
import com.openrs.dash.can.FirmwareCommandSender
import com.openrs.dash.data.DriveMode
import com.openrs.dash.data.EscStatus
import com.openrs.dash.data.VehicleState
import com.openrs.dash.demo.DemoScenario
import com.openrs.dash.demo.DemoSimulator
import com.openrs.dash.ui.AppHeader
import com.openrs.dash.ui.Bg
import com.openrs.dash.ui.BottomNavBar
import com.openrs.dash.ui.LinkUi
import com.openrs.dash.ui.LocalThemeAccent
import com.openrs.dash.ui.ModeStage
import com.openrs.dash.ui.Surf
import com.openrs.dash.ui.UserPrefs
import com.openrs.dash.ui.UserPrefsStore
import com.openrs.dash.ui.legibleAccent
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowChoreographer
import java.time.Duration
import java.util.Locale
import java.util.TimeZone

/**
 * Screenshot tests of the Mode stage (the drive mode and ESC screen under the header control) at 360 dp, font 1.0, 1.3
 * and 2.0: the car in Sport with ESC Normal, a Track request the car has not confirmed yet (the countdown), Track with ESC
 * Off, and not connected. Demo data only (no VIN, drive or device name). The picture is drawn with the system's
 * animations off (it holds still), so each image is the same on every run.
 *
 * Goldens: `src/testDebug/screenshots/mode_stage_*.png`; re-record on Linux with
 * `./gradlew recordRoborazziDebug --tests '*ModeStageScreenshotTest*'`.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w360dp-h720dp-xxhdpi", application = OpenRSDashApp::class)
class Item16V2Shots(private val fontScale: Float) {

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "font {0}")
        fun scales(): List<Array<Any>> = listOf(arrayOf(1.0f), arrayOf(2.0f))
    }

    private val options get() = RoborazziOptions(recordOptions = RoborazziOptions.RecordOptions(resizeScale = 2.0 / 3))

    private var savedTz: TimeZone? = null
    private var savedLocale: Locale? = null

    /** Accepts every request and never moves the car: a request stays unconfirmed (the countdown). */
    private object AcceptingSender : FirmwareCommandSender {
        override suspend fun setDriveMode(mode: Int): Result<Unit> = Result.success(Unit)
        override suspend fun setEscMode(mode: Int): Result<Unit> = Result.success(Unit)
    }

    @Before fun setUp() {
        savedTz = TimeZone.getDefault(); savedLocale = Locale.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("UTC")); Locale.setDefault(Locale.US)
        RuntimeEnvironment.setFontScale(fontScale)
        UserPrefsStore.resetForTest()
        // The picture holds still with the system's animations off: the same pixels on every run
        android.provider.Settings.Global.putFloat(RuntimeEnvironment.getApplication().contentResolver,
            android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
    }

    @After fun tearDown() {
        OpenRSDashApp.instance.liveTelemetry.showForTest(VehicleState())
        RuntimeEnvironment.setFontScale(1f)
        UserPrefsStore.resetForTest()
        android.provider.Settings.Global.putFloat(RuntimeEnvironment.getApplication().contentResolver,
            android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        savedTz?.let { TimeZone.setDefault(it) }; savedLocale?.let { Locale.setDefault(it) }
        idle(8)
    }

    private fun idle(frames: Int) = repeat(frames) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16)) }

    private val font get() = "font" + fontScale.toString().replace('.', '_')

    private fun demo(mode: DriveMode, esc: EscStatus): VehicleState = DemoSimulator.apply(
        VehicleState(), DemoScenario.DRIVING, 9_500L, mode, esc, System.currentTimeMillis(), stamp = true,
    ).copy(vin = "")

    private fun shoot(name: String, vs: VehicleState, tap: String? = null, afterTapMs: Long = 0L) {
        OpenRSDashApp.instance.liveTelemetry.showForTest(vs)
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val activity = controller.get()
            activity.setContent {
                val prefs = UserPrefs()
                val accent = legibleAccent(prefs.themeAccent, false)
                CompositionLocalProvider(LocalThemeAccent provides accent) {
                    MaterialTheme(colorScheme = darkColorScheme(background = Bg, surface = Surf, primary = accent)) {
                        val haze = remember { HazeState() }
                        val snack = remember { SnackbarHostState() }
                        Box(Modifier.fillMaxSize().background(Bg)) {
                            Box(Modifier.fillMaxSize().background(Bg).hazeSource(haze)) {
                                Column(Modifier.fillMaxSize()) {
                                    AppHeader(vs = vs, prefs = prefs, onSettings = {}, onConnect = {}, onDisconnect = {},
                                        onReconnect = {}, link = if (vs.isConnected) LinkUi.LIVE else LinkUi.OFFLINE,
                                        stageOpen = true)
                                    Box(Modifier.weight(1f)) {
                                        ModeStage(vs = vs, canControl = vs.isConnected, firmwareApi = AcceptingSender,
                                            snackbarHostState = snack, startStopSupported = true)
                                    }
                                }
                            }
                            BottomNavBar(selected = 0, onSelect = {}, hazeState = haze, modifier = Modifier.align(Alignment.BottomCenter))
                        }
                    }
                }
            }
            idle(80)
            tap?.let { tag ->
                clickTag(activity, tag)
                // Long enough to show the countdown under way, short of the estimate
                repeat((afterTapMs / 16).toInt()) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16)) }
            }
            if (fontScale > 1f) {
                val compose = activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as ViewGroup
                fun find(n: SemanticsNode): SemanticsNode? =
                    if (n.config.getOrNull(SemanticsActions.ScrollBy) != null) n else n.children.firstNotNullOfOrNull { find(it) }
                find((compose.getChildAt(0) as ViewRootForTest).semanticsOwner.unmergedRootSemanticsNode)!!
                    .config[SemanticsActions.ScrollBy].action!!.invoke(0f, 1150f)
                idle(8)
            }
            idle(4)
            captureScreenRoboImage("build/item16/${name}_$font.png", options)
        } finally {
            controller.pause().stop().destroy()
            idle(8)
        }
    }

    private fun clickTag(activity: ComponentActivity, tag: String) {
        val compose = activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as ViewGroup
        fun find(n: SemanticsNode): SemanticsNode? =
            if (n.config.getOrNull(SemanticsProperties.TestTag) == tag) n else n.children.firstNotNullOfOrNull { find(it) }
        val node = find((compose.getChildAt(0) as ViewRootForTest).semanticsOwner.unmergedRootSemanticsNode)
            ?: error("no node tagged $tag")
        node.config[SemanticsActions.OnClick].action!!.invoke()
    }

    private fun reported(off: Boolean): VehicleState = demo(DriveMode.SPORT, EscStatus.ON).let {
        it.copy(startStop = com.openrs.dash.data.StartStop(latched = off),
            fieldLastUpdateMs = it.fieldLastUpdateMs + (com.openrs.dash.data.StartStop.TAG to System.currentTimeMillis()))
    }

    @Test fun all() {
        for (d in listOf(0, 4)) {
            com.openrs.dash.ui.startStopDesign = d
            shoot("d${d}_waiting", demo(DriveMode.SPORT, EscStatus.ON))
            shoot("d${d}_off", reported(true))
        }
        com.openrs.dash.ui.startStopDesign = 0
    }
}
