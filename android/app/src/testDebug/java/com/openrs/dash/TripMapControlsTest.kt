package com.openrs.dash

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.google.maps.android.compose.MapType
import com.openrs.dash.data.DriveMode
import com.openrs.dash.data.DriveState
import com.openrs.dash.data.EscStatus
import com.openrs.dash.data.VehicleState
import com.openrs.dash.demo.DemoScenario
import com.openrs.dash.demo.DemoSimulator
import com.openrs.dash.demo.TripPreview
import com.openrs.dash.ui.Bg
import com.openrs.dash.ui.LocalThemeAccent
import com.openrs.dash.ui.Surf
import com.openrs.dash.ui.UserPrefs
import com.openrs.dash.ui.UserPrefsStore
import com.openrs.dash.ui.legibleAccent
import com.openrs.dash.ui.trip.ColorMode
import com.openrs.dash.ui.trip.MAP_LOCATE_LABEL
import com.openrs.dash.ui.trip.MAP_MARK_LABEL
import com.openrs.dash.ui.trip.MAP_NOTE_LABEL
import com.openrs.dash.ui.trip.MAP_OVERLAY_EDGE
import com.openrs.dash.ui.trip.MAP_SF_CLEAR_LABEL
import com.openrs.dash.ui.trip.MAP_SF_SET_LABEL
import com.openrs.dash.ui.trip.MAP_TYPES
import com.openrs.dash.ui.trip.MAP_VIEW_LABEL
import com.openrs.dash.ui.trip.MapDriveActions
import com.openrs.dash.ui.trip.MapOverlayLayout
import com.openrs.dash.ui.trip.MapViewContent
import com.openrs.dash.ui.trip.SF_NO_FIX_CUE
import com.openrs.dash.ui.trip.TRIP_DRIVE_CHIP_TAG
import com.openrs.dash.ui.trip.TRIP_MAP_TAG
import com.openrs.dash.ui.trip.TripPage
import com.openrs.dash.ui.trip.colorLegend
import com.openrs.dash.ui.trip.fixReadout
import com.openrs.dash.ui.trip.fullName
import com.openrs.dash.ui.trip.openDriveFigures
import com.openrs.dash.ui.trip.savedDriveFigures
import com.openrs.dash.ui.trip.scaleTitle
import com.openrs.dash.ui.units.altitudeM
import com.openrs.dash.ui.units.boostUnitText
import com.openrs.dash.ui.units.distance
import com.openrs.dash.ui.units.speed
import com.openrs.dash.ui.units.speedUnitText
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowChoreographer
import java.time.Duration
import kotlin.math.abs

/**
 * #802, the owner's redesign of TRIP's map: one VIEW button opens a sheet with the route colour (by its full name), the
 * chosen colour's scale and the map type; locate stays; SET S/F, NOTE and MARK are one row along the map's bottom while
 * a drive records. The zoom buttons, the always-on colour legend and the stats card are gone from the map: a drive's
 * time and distance ride in its REC / PAUSED chip, centred on the map, and average speed, range, altitude and heading
 * are a row of the live readings. The GPS accuracy figure is shown nowhere (the owner: it means nothing to a driver).
 * The Google map itself is not drawn (`settled = false`: it needs Play services); its overlays are.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = OpenRSDashApp::class)
class TripMapControlsTest {

    private var controller: ActivityController<ComponentActivity>? = null

    @After fun tearDown() {
        controller?.pause()?.stop()?.destroy()
        controller = null
        TripPreview.set(null)
        OpenRSDashApp.instance.liveTelemetry.showForTest(VehicleState())
        RuntimeEnvironment.setFontScale(1f)
        UserPrefsStore.resetForTest()
        idle(8)
    }

    private fun idle(frames: Int) = repeat(frames) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16)) }

    private val driving get() = DemoSimulator.apply(
        VehicleState(), DemoScenario.DRIVING, 9_500, DriveMode.SPORT, EscStatus.fromInt(0), System.currentTimeMillis(), stamp = true,
    ).copy(vin = "")

    private fun windows(): List<View> {
        val wmg = Class.forName("android.view.WindowManagerGlobal").getMethod("getInstance").invoke(null)
        @Suppress("UNCHECKED_CAST")
        return (wmg.javaClass.getDeclaredField("mViews").apply { isAccessible = true }.get(wmg) as List<View>)
            .filter { it.isAttachedToWindow }
    }

    private fun composeRoot(v: View): ViewRootForTest? = v as? ViewRootForTest
        ?: (v as? ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { composeRoot(g.getChildAt(it)) } }

    private fun all(n: SemanticsNode): List<SemanticsNode> =
        if (!n.layoutInfo.isPlaced) emptyList() else listOf(n) + n.children.flatMap { all(it) }

    /** Every placed node of every window (the page, and a sheet's own window over it). */
    private fun nodes(): List<SemanticsNode> = windows().mapNotNull { composeRoot(it) }.flatMap { root ->
        root.measureAndLayoutForTest()
        all(root.semanticsOwner.unmergedRootSemanticsNode)
    }

    private fun SemanticsNode.text(): String? = config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }
    private fun SemanticsNode.clickLabel(): String? = config.getOrNull(SemanticsActions.OnClick)?.label
    private fun SemanticsNode.tag(): String? = config.getOrNull(SemanticsProperties.TestTag)
    private fun SemanticsNode.rect() =
        Rect(positionInWindow, androidx.compose.ui.geometry.Size(size.width.toFloat(), size.height.toFloat()))
    private fun texts() = nodes().mapNotNull { it.text() }

    private fun tap(label: String) {
        nodes().first { it.clickLabel() == label }.config[SemanticsActions.OnClick].action!!.invoke()
        idle(40)
    }

    /** Selects the radio option whose text is [name] (a SegmentedPicker option). */
    private fun pick(name: String) {
        val option = nodes().first { n -> n.config.getOrNull(SemanticsProperties.Role) == Role.RadioButton && all(n).any { it.text() == name } }
        option.config[SemanticsActions.OnClick].action!!.invoke()
        idle(40)
    }

    private fun show(qualifiers: String = "w360dp-h720dp-xxhdpi", fontScale: Float = 1f, content: @Composable () -> Unit) {
        controller?.pause()?.stop()?.destroy()
        idle(8)
        RuntimeEnvironment.setQualifiers(qualifiers)
        RuntimeEnvironment.setFontScale(fontScale)
        UserPrefsStore.resetForTest()
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().also {
            it.get().setContent {
                val accent = legibleAccent(UserPrefs().themeAccent, false)
                CompositionLocalProvider(LocalThemeAccent provides accent) {
                    MaterialTheme(colorScheme = darkColorScheme(background = Bg, surface = Surf, primary = accent)) {
                        Box(Modifier.fillMaxSize().background(Bg)) { content() }
                    }
                }
            }
        }
        idle(80)
    }

    private fun showTrip(mode: TripPreview.Mode, qualifiers: String = "w360dp-h720dp-xxhdpi", fontScale: Float = 1f, visible: () -> Boolean = { true }) {
        val vs = driving
        OpenRSDashApp.instance.liveTelemetry.showForTest(vs)
        TripPreview.set(mode)
        show(qualifiers, fontScale) { TripPage(DriveState(), vs, UserPrefs(), settled = false, visible = visible()) }
    }

    private fun mapRect() = nodes().first { it.tag() == TRIP_MAP_TAG }.boundsInWindow

    // ── What is on the map ──────────────────────────────────────────────────────────────────────────────────────

    @Test fun `while a drive records the map carries VIEW, locate, SET S-F, NOTE and MARK, and nothing of the old stack`() {
        showTrip(TripPreview.Mode.RECORDING)
        val labels = nodes().mapNotNull { it.clickLabel() }
        for (l in listOf(MAP_VIEW_LABEL, MAP_LOCATE_LABEL, MAP_SF_SET_LABEL, MAP_NOTE_LABEL, MAP_MARK_LABEL))
            assertEquals("one '$l' control", 1, labels.count { it == l })
        assertTrue("no zoom, route colour or map type chip on the map: $labels",
            labels.none { it == "Zoom in" || it == "Zoom out" || it.startsWith("Route colour") || it.startsWith("Map type") })

        val map = mapRect()
        val onMap = nodes().filter { it.text() != null && it.rect().overlaps(map) }.map { it.text()!! }
        val prefs = UserPrefs()
        val legend = colorLegend(ColorMode.SPEED, prefs).map { it.first }
        assertTrue("the colour legend is not on the map: $onMap", onMap.none { it in legend })
        assertTrue("no stats card lines and no GPS accuracy figure on the map: $onMap",
            onMap.none { it.startsWith("±") || it.startsWith("AVG") || it.startsWith("DTE") || it.startsWith("ALT") || it.startsWith("HDG") || it.startsWith("BOOST") })
        assertTrue("the GPS accuracy figure is nowhere on the page", texts().none { it.contains("±") })
    }

    @Test fun `the REC chip reads the drive's time and distance, and the fourth row of readings its other figures`() {
        showTrip(TripPreview.Mode.RECORDING)
        val prefs = UserPrefs()
        val map = mapRect()
        val chip = nodes().single { it.tag() == TRIP_DRIVE_CHIP_TAG }
        assertTrue("the chip is on the map", chip.rect().overlaps(map))
        val inChip = all(chip).mapNotNull { it.text() }
        assertEquals("REC", inChip.first())
        val figures = inChip.last()
        assertTrue("time, then distance: \"$figures\"",
            Regex("""\d+:\d\d(:\d\d)?  ·  """ + Regex.escape(prefs.distance(21.6).text)).matches(figures))

        val all = texts()
        for (caption in listOf("AVG SPEED", "RANGE", "ALTITUDE", "HEADING")) assertTrue("the readings name $caption", caption in all)
        assertTrue("altitude in the readings, in the altitude unit: $all", prefs.altitudeM(21.0).text in all)
        assertTrue("heading in the readings", "72°" in all)
    }

    @Test fun `a paused drive keeps its time and distance in the PAUSED chip`() {
        showTrip(TripPreview.Mode.PAUSED)
        val inChip = all(nodes().single { it.tag() == TRIP_DRIVE_CHIP_TAG }).mapNotNull { it.text() }
        assertTrue("PAUSED first: $inChip", inChip.first().endsWith("PAUSED"))
        assertTrue("then the figures: $inChip", inChip.last().endsWith(UserPrefs().distance(21.6).text))
    }

    @Test fun `a saved drive on the map reads distance, time and average on one line`() {
        showTrip(TripPreview.Mode.SELECTED)
        val prefs = UserPrefs()
        val drive = TripPreview.drives().first()
        val inChip = all(nodes().single { it.tag() == TRIP_DRIVE_CHIP_TAG }).mapNotNull { it.text() }
        assertEquals(listOf(savedDriveFigures(drive, prefs)), inChip)
        assertTrue("no drive records: no SET S/F, NOTE or MARK",
            nodes().mapNotNull { it.clickLabel() }.none { it in setOf(MAP_SF_SET_LABEL, MAP_NOTE_LABEL, MAP_MARK_LABEL) })
    }

    @Test fun `the drive's chip is centred on the map at every size and font`() {
        val failures = mutableListOf<String>()
        for (q in listOf("w360dp-h720dp-xxhdpi", "w411dp-h914dp-xxhdpi"))
            for (fs in listOf(1.0f, 1.3f, 2.0f))
                for (m in listOf(TripPreview.Mode.RECORDING, TripPreview.Mode.PAUSED)) {
                    showTrip(m, q, fs)
                    val map = mapRect()
                    val chip = nodes().single { it.tag() == TRIP_DRIVE_CHIP_TAG }.rect()
                    val density = controller!!.get().resources.displayMetrics.density
                    val off = abs(chip.center.x - map.center.x) / density
                    if (off > 1f) failures += "[$q font $fs $m] the chip is $off dp off the map's centre"
                }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    // ── The overlay layout ──────────────────────────────────────────────────────────────────────────────────────

    private fun overlay(mapHeight: Dp, chipWidth: Dp, topHeight: Dp = 0.dp, controls: Int = 1, actions: Boolean = false) =
        show("w360dp-h720dp-xxhdpi") {
            MapOverlayLayout(Modifier.size(360.dp, mapHeight).testTag("map"),
                controls = { repeat(controls) { Box(Modifier.size(56.dp, 48.dp).testTag("control$it")) } },
                top = { if (topHeight > 0.dp) Box(Modifier.size(100.dp, topHeight).testTag("top")) },
                chip = { Box(Modifier.size(chipWidth, 24.dp).testTag("chip")) },
                actions = { if (actions) Box(Modifier.size(220.dp, 48.dp).testTag("actions")) },
            )
        }

    private fun tagged(tag: String) = nodes().first { it.tag() == tag }.rect()
    private val px get() = controller!!.get().resources.displayMetrics.density

    @Test fun `a chip that fits is centred on the map, not on the width beside the controls`() {
        overlay(300.dp, chipWidth = 180.dp)
        assertEquals(tagged("map").center.x, tagged("chip").center.x, 1f)
    }

    @Test fun `a chip too wide to be centred beside a control moves towards the start only as far as the control requires`() {
        overlay(300.dp, chipWidth = 270.dp)
        val chip = tagged("chip"); val control = tagged("control0")
        assertEquals("the gap to the control", MAP_OVERLAY_EDGE.value * px, control.left - chip.right, 1f)
        assertTrue("still on the map", chip.left >= tagged("map").left)
    }

    @Test fun `a wide chip under the controls' rows stays centred`() {
        overlay(300.dp, chipWidth = 270.dp, topHeight = 60.dp)
        val chip = tagged("chip")
        assertTrue("the chip lies below the control", chip.top >= tagged("control0").bottom)
        assertEquals(tagged("map").center.x, chip.center.x, 1f)
    }

    @Test fun `the controls stack down the end, and run along the top where the map is too short for the stack above the actions`() {
        overlay(300.dp, chipWidth = 100.dp, controls = 2, actions = true)
        assertEquals("stacked: one under the other", tagged("control0").bottom, tagged("control1").top, 1f)
        assertEquals(tagged("control0").left, tagged("control1").left, 1f)
        assertTrue("the actions sit at the bottom end, clear of the stack", tagged("actions").top >= tagged("control1").bottom)

        overlay(140.dp, chipWidth = 100.dp, controls = 2, actions = true)
        assertEquals("a short map: side by side", tagged("control0").top, tagged("control1").top, 1f)
        assertTrue(tagged("control1").right <= tagged("control0").left + 1f)
        assertTrue("and still clear of the actions", tagged("actions").top >= tagged("control0").bottom)
    }

    // ── The drive's actions ─────────────────────────────────────────────────────────────────────────────────────

    @Test fun `SET S-F, NOTE and MARK each do their own thing, and holding MARK opens a note too`() {
        val calls = mutableListOf<String>()
        show { MapDriveActions(sfSet = false, sfRefused = false, onStartFinish = { calls += "sf" }, onNote = { calls += "note" }, onMark = { calls += "mark" }) }
        tap(MAP_SF_SET_LABEL); tap(MAP_NOTE_LABEL); tap(MAP_MARK_LABEL)
        val mark = nodes().first { it.clickLabel() == MAP_MARK_LABEL }
        assertEquals(MAP_NOTE_LABEL, mark.config[SemanticsActions.OnLongClick].label)
        mark.config[SemanticsActions.OnLongClick].action!!.invoke()
        assertEquals(listOf("sf", "note", "mark", "note"), calls)
        assertFalse(SF_NO_FIX_CUE in texts())
    }

    @Test fun `a refused SET S-F reads NO GPS in its own chip, and a set line offers CLEAR S-F`() {
        show { MapDriveActions(sfSet = false, sfRefused = true, onStartFinish = {}, onNote = {}, onMark = {}) }
        val chip = nodes().first { it.clickLabel() == MAP_SF_SET_LABEL }
        assertTrue("the cue is inside the SET S/F chip", all(chip).any { it.text() == SF_NO_FIX_CUE })

        show { MapDriveActions(sfSet = true, sfRefused = true, onStartFinish = {}, onNote = {}, onMark = {}) }
        val clear = nodes().first { it.clickLabel() == MAP_SF_CLEAR_LABEL }
        assertEquals(listOf("CLEAR S/F"), all(clear).mapNotNull { it.text() })
    }

    // ── The VIEW sheet ──────────────────────────────────────────────────────────────────────────────────────────

    @Composable private fun SheetContent(state: Pair<ColorMode, MapType>, onChange: (Pair<ColorMode, MapType>) -> Unit) {
        val prefs = UserPrefs()
        MapViewContent(state.first, { onChange(it to state.second) }, state.second, { onChange(state.first to it) },
            scaleTitle(state.first, state.first.label, prefs), prefs)
    }

    @Test fun `the sheet offers every route colour by its full name and every map type, and a choice applies at once`() {
        var state by mutableStateOf(ColorMode.SPEED to MapType.SATELLITE)
        show { SheetContent(state) { state = it } }
        val prefs = UserPrefs()
        fun radios() = nodes().filter { it.config.getOrNull(SemanticsProperties.Role) == Role.RadioButton }
        fun selected() = radios().filter { it.config.getOrNull(SemanticsProperties.Selected) == true }.map { r -> all(r).firstNotNullOf { it.text() } }
        assertEquals(ColorMode.entries.map { it.fullName() } + MAP_TYPES.map { it.fullName() }, radios().map { r -> all(r).firstNotNullOf { it.text() } })
        assertEquals(ColorMode.entries.size, ColorMode.entries.map { it.fullName() }.toSet().size)
        assertEquals(listOf("SPEED", "SATELLITE"), selected())
        assertTrue("the chosen colour's scale: ${texts()}", texts().containsAll(colorLegend(ColorMode.SPEED, prefs).map { it.first } + "SPEED ${prefs.speedUnitText}"))

        pick("DRIVE MODE")
        assertEquals(ColorMode.DRIVE_MODE, state.first)
        assertEquals(listOf("DRIVE MODE", "SATELLITE"), selected())
        assertTrue("the scale follows the choice: ${texts()}", texts().containsAll(colorLegend(ColorMode.DRIVE_MODE, prefs).map { it.first }))
        assertTrue("and the last one's is gone", texts().none { it == colorLegend(ColorMode.SPEED, prefs).first().first })

        pick("TERRAIN")
        assertEquals(MapType.TERRAIN, state.second)
        assertEquals(listOf("DRIVE MODE", "TERRAIN"), selected())

        val delta = radios().first { r -> all(r).any { it.text() == ColorMode.AXLE_DELTA.fullName() } }
        assertEquals("a screen reader hears what F/R Δ measures", listOf(ColorMode.AXLE_DELTA.spoken),
            delta.config.getOrNull(SemanticsProperties.ContentDescription))
    }

    @Test fun `the sheet's text fits at every size and font, for every route colour`() {
        val failures = mutableListOf<String>()
        for (q in listOf("w360dp-h720dp-xxhdpi", "w411dp-h914dp-xxhdpi"))
            for (fs in listOf(1.0f, 1.15f, 1.3f, 1.5f, 2.0f))
                for (mode in ColorMode.entries) {
                    show(q, fs) { SheetContent(mode to MapType.SATELLITE) {} }
                    failures += TextFitAudit.audit(windows()).map { "[$q font $fs $mode] $it" }
                }
        assertTrue(failures.distinct().joinToString("\n"), failures.isEmpty())
    }

    @Test fun `VIEW opens the sheet over TRIP, and leaving TRIP closes it for good`() {
        var visible by mutableStateOf(true)
        showTrip(TripPreview.Mode.RECORDING, visible = { visible })
        assertFalse("closed until asked for", "ROUTE COLOUR" in texts())
        tap(MAP_VIEW_LABEL)
        assertTrue("VIEW opens it: ${texts()}", texts().containsAll(listOf("ROUTE COLOUR", "MAP TYPE", "LATERAL G")))

        visible = false   // another tab: TRIP stays composed, and nothing modal of its may stay up (recorder-trip rule)
        idle(60)
        assertFalse("gone with TRIP", "ROUTE COLOUR" in texts())
        visible = true
        idle(60)
        assertFalse("and not back by itself", "ROUTE COLOUR" in texts())
    }

    // ── The texts ───────────────────────────────────────────────────────────────────────────────────────────────

    @Test fun `the chip's figures - an open drive's clock and distance, a saved drive's distance, duration and average`() {
        val prefs = UserPrefs()
        // 18 minutes in (and 200 ms, so the clock's next second is not a tick away)
        val open = DriveState(startTime = System.currentTimeMillis() - 18 * 60_000L - 200L, cumulativeDistanceKm = 21.6)
        assertEquals("18:00  ·  ${prefs.distance(21.6).text}", openDriveFigures(open, prefs))
        assertEquals("before its start time is set", "Active  ·  ${prefs.distance(0.0).text}", openDriveFigures(DriveState(), prefs))

        val saved = TripPreview.drives().first()
        val text = savedDriveFigures(saved, prefs)
        assertTrue(text, text.startsWith(prefs.distance(saved.distanceKm).text + "  ·  ") && text.endsWith("  ·  AVG " + prefs.speed(saved.avgSpeedKph).text))
        assertFalse("a closed drive never reads Active (#325)", "Active" in text)
        assertTrue("a row not loaded yet reads a dash for its duration", "  ·  —  ·  " in savedDriveFigures(null, prefs))
    }

    @Test fun `the scale's title - the colour's full name and unit, or the name the drive's own data gives it`() {
        val prefs = UserPrefs()
        assertEquals("SPEED ${prefs.speedUnitText}", scaleTitle(ColorMode.SPEED, ColorMode.SPEED.label, prefs))
        assertEquals("THROTTLE", scaleTitle(ColorMode.THROTTLE, ColorMode.THROTTLE.label, prefs))
        assertEquals("TIP ${prefs.boostUnitText}", scaleTitle(ColorMode.BOOST, "TIP", prefs))
        assertEquals("TEMP · MAP N/R ${prefs.tempLabel}", scaleTitle(ColorMode.OIL_TEMP, "TEMP · MAP N/R", prefs))
    }

    @Test fun `the fix readout holds altitude and heading only`() {
        val now = System.currentTimeMillis()
        val r = fixReadout(TripPreview.driveState(paused = false, now = now), 60.0, UserPrefs(altitudeUnit = "M"), now)
        assertNotNull(r)
        assertEquals("21 m" to "72°", r!!.alt to r.hdg)
        assertEquals("standing still: no heading", null, fixReadout(TripPreview.driveState(paused = false, now = now), 0.0, UserPrefs(), now)!!.hdg)
    }
}
