package com.openrs.dash

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.RoborazziTaskType
import com.github.takahirom.roborazzi.captureScreenRoboImage
import com.openrs.dash.data.DriveMode
import com.openrs.dash.data.DriveState
import com.openrs.dash.data.EscStatus
import com.openrs.dash.data.VehicleState
import com.openrs.dash.demo.DemoScenario
import com.openrs.dash.demo.DemoSimulator
import com.openrs.dash.demo.TripPreview
import com.openrs.dash.ui.AppHeader
import com.openrs.dash.ui.Bg
import com.openrs.dash.ui.BottomNavBar
import com.openrs.dash.ui.LinkUi
import com.openrs.dash.ui.LocalThemeAccent
import com.openrs.dash.ui.Surf
import com.openrs.dash.ui.UserPrefs
import com.openrs.dash.ui.UserPrefsStore
import com.openrs.dash.ui.legibleAccent
import com.openrs.dash.ui.trip.TripPage
import com.openrs.dash.ui.trip.tripMapDesign
import com.openrs.dash.ui.trip.tripMapPickerOpen
import com.openrs.dash.ui.trip.tripStatsDesign
import com.openrs.dash.ui.trip.tripSfOnMap
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowChoreographer
import java.io.File
import java.time.Duration
import java.util.Locale
import java.util.TimeZone

/** PROTOTYPE pictures for UI review item 22 (not a test of anything; never merged). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w360dp-h720dp-xxhdpi", application = OpenRSDashApp::class)
class Item22DesignShots {
    @After fun tearDown() {
        TripPreview.set(null); tripMapDesign = 0; tripMapPickerOpen = false; tripStatsDesign = 0; tripSfOnMap = false
        OpenRSDashApp.instance.liveTelemetry.showForTest(VehicleState())
        RuntimeEnvironment.setFontScale(1f); UserPrefsStore.resetForTest(); idle(8)
    }
    private fun idle(frames: Int) = repeat(frames) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16)) }

    private fun shot(design: Int, font: Float, mode: TripPreview.Mode?, open: Boolean, name: String, q: String = "w360dp-h720dp-xxhdpi") {
        RuntimeEnvironment.setQualifiers(q)
        TimeZone.setDefault(TimeZone.getTimeZone("UTC")); Locale.setDefault(Locale.US)
        RuntimeEnvironment.setFontScale(font); UserPrefsStore.resetForTest()
        val vs = DemoSimulator.apply(VehicleState(), DemoScenario.DRIVING, 9_500, DriveMode.SPORT, EscStatus.fromInt(0),
            System.currentTimeMillis(), stamp = true).copy(vin = "")
        OpenRSDashApp.instance.liveTelemetry.showForTest(vs)
        TripPreview.set(mode); tripMapDesign = design; tripMapPickerOpen = open
        ShadowChoreographer.setPaused(true); ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            controller.get().setContent {
                val prefs = UserPrefs()
                val accent = legibleAccent(prefs.themeAccent, false)
                CompositionLocalProvider(LocalThemeAccent provides accent) {
                    MaterialTheme(colorScheme = darkColorScheme(background = Bg, surface = Surf, primary = accent)) {
                        val haze = remember { HazeState() }
                        Box(Modifier.fillMaxSize().background(Bg)) {
                            Box(Modifier.fillMaxSize().background(Bg).hazeSource(haze)) {
                                Column(Modifier.fillMaxSize()) {
                                    AppHeader(vs = vs, prefs = prefs, onSettings = {}, onConnect = {}, onDisconnect = {},
                                        onReconnect = {}, link = LinkUi.LIVE)
                                    Box(Modifier.weight(1f)) { TripPage(DriveState(), vs, prefs, settled = false) }
                                }
                            }
                            BottomNavBar(selected = 3, onSelect = {}, hazeState = haze, modifier = Modifier.align(Alignment.BottomCenter))
                        }
                    }
                }
            }
            idle(120)
            repeat(6) { Thread.sleep(50); shadowOf(Looper.getMainLooper()).idle() }
            idle(40)
            val f = File("build/tmp/item22/${name}_d${design}_font${font.toString().replace('.', '_')}.png").apply { parentFile?.mkdirs() }
            captureScreenRoboImage(f, RoborazziOptions(taskType = RoborazziTaskType.Record))
        } finally {
            controller.pause().stop().destroy(); idle(8); TripPreview.set(null)
        }
    }

    @Test fun picked() {
        shot(0, 1.0f, TripPreview.Mode.RECORDING, false, "warmup")
        tripStatsDesign = 1
        for (sf in listOf(false, true)) {
            tripSfOnMap = sf
            for (font in listOf(1.0f, 2.0f)) {
                shot(1, font, TripPreview.Mode.RECORDING, false, "picked_sf${sf}_rec")
                shot(1, font, TripPreview.Mode.RECORDING, true, "picked_sf${sf}_open")
            }
        }
    }

    @Test fun stats() {
        shot(0, 1.0f, TripPreview.Mode.RECORDING, false, "warmup")
        for (st in 0..3) {
            tripStatsDesign = st
            for (font in listOf(1.0f, 2.0f)) {
                shot(1, font, TripPreview.Mode.RECORDING, false, "stats${st}_rec")
                shot(1, font, TripPreview.Mode.PAUSED, false, "stats${st}_paused")
            }
            shot(1, 1.0f, TripPreview.Mode.SELECTED, false, "stats${st}_sel")
            if (st == 0 || st == 1) shot(1, 1.0f, TripPreview.Mode.RECORDING, false, "stats${st}_tall", "w411dp-h914dp-xxhdpi")
        }
    }
}
