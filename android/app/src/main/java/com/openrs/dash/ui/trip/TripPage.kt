package com.openrs.dash.ui.trip

import com.openrs.dash.ui.units.distance
import com.openrs.dash.ui.units.speed
import com.openrs.dash.ui.units.range
import com.openrs.dash.ui.units.fuelVolume
import com.openrs.dash.ui.units.fuelUnitText
import com.openrs.dash.ui.units.economy
import com.openrs.dash.ui.units.economyUnitText
import com.openrs.dash.ui.units.boostPsi
import com.openrs.dash.ui.units.altitudeM
import com.openrs.dash.ui.units.speedDelta
import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.*
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.indication
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.TextButton
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.*
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.runtime.toMutableStateList
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LocalPinnableContainer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.Density
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.google.android.gms.maps.CameraUpdateFactory
import com.google.android.gms.maps.model.LatLng
import com.google.maps.android.compose.MapType
import com.google.maps.android.compose.rememberCameraPositionState
import com.openrs.dash.OpenRSDashApp
import com.openrs.dash.data.DriveBookmarkEntity
import com.openrs.dash.data.DriveDatabase
import com.openrs.dash.data.DriveEntity
import com.openrs.dash.data.DriveThermalReview
import com.openrs.dash.data.DrivePointEntity
import com.openrs.dash.data.DriveState
import com.openrs.dash.data.VehicleState
import com.openrs.dash.diagnostics.DiagnosticExporter
import com.openrs.dash.diagnostics.ExportProgress
import com.openrs.dash.ui.*
import com.openrs.dash.demo.TripPreview
import com.openrs.dash.ui.anim.pageEntrance
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.*

// ═══════════════════════════════════════════════════════════════════════════
// TRIP PAGE — MAP tab: live recording + drive history
// ═══════════════════════════════════════════════════════════════════════════

/**
 * TRIP tab host — owns the Google map's lifetime.
 *
 * - Lazy: the pager composes TRIP as a neighbour (THERMAL / GARAGE) and prefetches it while scrolling
 *   towards it (from PERF). The map is created only once TRIP has been the settled page ([settled]);
 *   before that the map area is a plain placeholder.
 * - Retained: from then on the page pins itself in the pager, so leaving for DRIVE / PERF keeps this
 *   composition — and its MapView, camera, tiles and view state — instead of destroying the map and
 *   rebuilding it on return. The pin is released when the composition is disposed (activity destroy),
 *   which is also when AndroidView destroys the MapView; there is only ever one map instance.
 * - Idle while hidden: the subtree gets a lifecycle capped at CREATED while TRIP isn't on screen
 *   ([visible]), so the MapView is stopped (no rendering, no map location layer), and the live inputs
 *   are held at their last on-screen values so the page doesn't recompose. Recording and location
 *   tracking live in DriveRecorder and are unaffected.
 */
@Composable
fun TripPage(
    driveState: DriveState,
    vehicleState: VehicleState,
    prefs: UserPrefs,
    onMapTouched: (Boolean) -> Unit = {},
    settled: Boolean = true,
    visible: Boolean = true
) {
    var mapCreated by remember { mutableStateOf(false) }
    LaunchedEffect(settled) { if (settled) mapCreated = true }

    val pinnable = LocalPinnableContainer.current
    DisposableEffect(mapCreated, pinnable) {
        val handle = if (mapCreated) pinnable?.pin() else null
        com.openrs.dash.diagnostics.DiagnosticLogger.tripMapCreated = mapCreated   // #630: named on each FPS sample
        onDispose {
            handle?.release()
            com.openrs.dash.diagnostics.DiagnosticLogger.tripMapCreated = false
        }
    }

    val parentOwner = LocalLifecycleOwner.current
    val owner = remember(parentOwner) { VisibilityCappedLifecycleOwner(parentOwner) }
    DisposableEffect(owner) {
        owner.attach()
        onDispose { owner.detach() }
    }
    SideEffect { owner.setVisible(visible) }

    // Debug-only sample states (TripPreview): a recording / paused DriveState that exists only in memory.
    val preview by TripPreview.mode.collectAsState()
    val previewState = remember(preview) {
        when (preview) {
            TripPreview.Mode.RECORDING -> TripPreview.driveState(paused = false)
            TripPreview.Mode.PAUSED -> TripPreview.driveState(paused = true)
            else -> null
        }
    }

    // The preview's fix re-stamped on a 1 s clock while TRIP is seen (#318: only a current fix is drawn); debug preview only
    val previewNowMs = if (previewState != null && visible) com.openrs.dash.ui.wallClockMs() else 0L

    CompositionLocalProvider(LocalLifecycleOwner provides owner) {
        TripPageContent(
            driveState = previewState?.let { TripPreview.withCurrentFix(it, previewNowMs) } ?: heldWhileHidden(driveState, visible),
            vehicleState = heldWhileHidden(vehicleState, visible),
            prefs = prefs,
            onMapTouched = onMapTouched,
            mapCreated = mapCreated,
            visible = visible,
            preview = preview
        )
    }
}

/** [value] while [visible]; otherwise the last value seen while visible (plain holder — no recomposition). */
@Composable
private fun <T> heldWhileHidden(value: T, visible: Boolean): T {
    val held = remember { arrayOfNulls<Any?>(1).also { it[0] = value } }
    if (visible) held[0] = value
    @Suppress("UNCHECKED_CAST")
    return held[0] as T
}

/**
 * Follows [parent]'s lifecycle but stays at CREATED while the TRIP page is off screen. Views under it
 * (the MapView via AndroidView's ViewTree owner) see ON_PAUSE / ON_STOP when the user leaves TRIP and
 * ON_START / ON_RESUME when TRIP is back — and still follow the activity into the background.
 */
internal class VisibilityCappedLifecycleOwner(private val parent: LifecycleOwner) : LifecycleOwner {
    private val registry = LifecycleRegistry(this)
    override val lifecycle: Lifecycle get() = registry
    private var visible = true
    private val observer = LifecycleEventObserver { _, _ -> sync() }

    fun attach() = parent.lifecycle.addObserver(observer)

    fun detach() {
        parent.lifecycle.removeObserver(observer)
        if (registry.currentState != Lifecycle.State.INITIALIZED) registry.currentState = Lifecycle.State.DESTROYED
    }

    fun setVisible(v: Boolean) {
        if (v == visible) return
        visible = v
        sync()
    }

    private fun sync() {
        if (registry.currentState == Lifecycle.State.DESTROYED) return
        val p = parent.lifecycle.currentState
        val cap = if (visible) Lifecycle.State.RESUMED else Lifecycle.State.CREATED
        registry.currentState = if (p == Lifecycle.State.DESTROYED) Lifecycle.State.DESTROYED else minOf(p, cap)
    }
}

@Composable
private fun TripPageContent(
    driveState: DriveState,
    vehicleState: VehicleState,
    prefs: UserPrefs,
    onMapTouched: (Boolean) -> Unit,
    mapCreated: Boolean,
    visible: Boolean,
    preview: TripPreview.Mode? = null
) {
    // Room ids are positive; TripPreview's sample drives are negative. Reads for a negative id come from
    // TripPreview and every write path returns early for one, so preview data never reaches the database.
    fun samplePoints(id: Long) = TripPreview.points(id)
    val context = LocalContext.current
    val accent = LocalThemeAccent.current
    val scope = rememberCoroutineScope()
    val recorder = remember { OpenRSDashApp.instance.driveRecorder }

    var hasLocationPerm by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION)
                    == PackageManager.PERMISSION_GRANTED
        )
    }
    // Android 12+ requires COARSE alongside FINE in one request; drive recording needs FINE.
    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result -> hasLocationPerm = result[Manifest.permission.ACCESS_FINE_LOCATION] == true }

    // Map view state is saveable as well: before the first visit and after process death the page is
    // rebuilt, and colour mode, map type, the selected drive and (rememberCameraPositionState) the camera
    // come back.
    // Color mode cycling through all 6
    var colorModeIndex by rememberSaveable { mutableIntStateOf(0) }
    val colorMode = ColorMode.entries[colorModeIndex]

    // Map type cycling: Satellite → Terrain → Normal
    var mapType by rememberSaveable { mutableStateOf(MapType.SATELLITE) }

    // Drive history
    var drives by remember { mutableStateOf<List<DriveEntity>>(emptyList()) }
    var selectedDrivePoints by remember { mutableStateOf<List<DrivePointEntity>>(emptyList()) }
    var selectedDriveId by rememberSaveable { mutableStateOf<Long?>(null) }
    var selectedDrive by remember { mutableStateOf<DriveEntity?>(null) }

    // Bookmarks for the displayed drive
    var mapBookmarks by remember { mutableStateOf<List<DriveBookmarkEntity>>(emptyList()) }

    // Restored selection (page rebuilt from saved state): reload the drive and its track.
    LaunchedEffect(Unit) {
        val id = selectedDriveId ?: return@LaunchedEffect
        if (selectedDrive != null) return@LaunchedEffect
        if (id < 0) { selectedDriveId = null; return@LaunchedEffect }   // a preview selection isn't restored
        withContext(Dispatchers.IO) {
            val dao = DriveDatabase.getInstance(context).driveDao()
            val d = dao.getDrive(id)
            if (d == null) { selectedDriveId = null; return@withContext }
            selectedDrive = d
            selectedDrivePoints = dao.getPoints(id)
            mapBookmarks = dao.getBookmarks(id)
        }
    }

    // Rename dialog state
    var renameDriveId by remember { mutableStateOf<Long?>(null) }
    var renameText by remember { mutableStateOf("") }

    // Post-drive summary sheet
    var summaryDrive by remember { mutableStateOf<DriveEntity?>(null) }
    var summaryPoints by remember { mutableStateOf<List<DrivePointEntity>>(emptyList()) }

    // Drive comparison
    var compareA by remember { mutableStateOf<DriveEntity?>(null) }
    var compareB by remember { mutableStateOf<DriveEntity?>(null) }

    // Session replay
    var replayDrive by remember { mutableStateOf<DriveEntity?>(null) }
    var replayPoints by remember { mutableStateOf<List<DrivePointEntity>>(emptyList()) }

    // Export options sheet
    var exportDrive by remember { mutableStateOf<DriveEntity?>(null) }

    // Lap timer — the recorder's own (STOP saves its laps); a recreated TRIP gets the same one back (#238 review)
    val lapTimer = remember(recorder) { recorder.lapTimerForUi() }

    // Post-drive summary: queued app-wide by DriveRecorder until closed here. A summary opened from a
    // history row (summaryDrive) takes precedence; the queued one follows when that closes.
    val pendingSummary by recorder.pendingSummary.drive.collectAsState()
    val shownSummary = summaryDrive ?: pendingSummary
    LaunchedEffect(shownSummary?.id) {
        val id = shownSummary?.id ?: return@LaunchedEffect
        // Points for the time-series chart in the summary
        summaryPoints = if (id < 0) samplePoints(id)
            else withContext(Dispatchers.IO) { DriveDatabase.getInstance(context).driveDao().getPoints(id) }
    }
    fun closeSummary(drive: DriveEntity) {
        if (summaryDrive?.id == drive.id) summaryDrive = null else recorder.pendingSummary.consume(drive.id)
        summaryPoints = emptyList()
        if (drive.id < 0 && preview == TripPreview.Mode.SUMMARY) TripPreview.set(TripPreview.Mode.HISTORY)
    }

    // Idle location (one-shot centering when not recording)
    var idleLocation by remember { mutableStateOf<android.location.Location?>(null) }
    var idleFetchedAtMs by remember { mutableLongStateOf(0L) }      // app wall clock when idleLocation was fetched

    // One location fetch each time TRIP comes into view idle (#311): TRIP stays composed for the activity's life, so a
    // fetch keyed on the permission alone ran once, and after a STOP the dot never came back. Not on STOP itself
    // (owner's option a): the dot returns when TRIP is opened idle again.
    LaunchedEffect(hasLocationPerm, visible) {
        if (hasLocationPerm && visible && !driveState.isRecording) {
            try {
                idleFetch(recorder)?.let { (loc, askedAt) -> idleLocation = loc; idleFetchedAtMs = askedAt }
            } catch (_: Exception) {}
        }
    }

    // Drive history (preview: the sample list), observed from Room so it follows every write to `drives`. STOP only
    // flips isRecording at once; the drive's end is written later on IO (after the recording loop's last flush and the
    // reverse geocode), so a list read at STOP still held endTime = 0 and the row stayed ACTIVE until a reload (#228).
    // Also covers an auto-record stop on a link drop and orphan drives finalized at startup. The observation is the
    // list's only source for real drives — delete / tag / rename only write (DriveHistory). The selected drive's row
    // follows it too (the stats overlay read a copy taken at selection: duration 0 for a drive selected while ACTIVE).
    val previewRecording = preview != null && driveState.isRecording
    LaunchedEffect(preview, previewRecording, prefs.maxSavedDrives) {
        if (preview != null) { drives = TripPreview.drives(); return@LaunchedEffect }
        DriveHistory.observe(DriveDatabase.getInstance(context).driveDao(), prefs.maxSavedDrives)
            .collect { list ->
                drives = list
                val id = selectedDriveId
                if (id != null && id > 0) list.firstOrNull { it.id == id }?.let { selectedDrive = it }
            }
    }

    // Preview states that need a selection or the summary open; leaving preview drops sample state.
    LaunchedEffect(preview) {
        when (preview) {
            TripPreview.Mode.SELECTED -> TripPreview.drives().first().let { d ->
                selectedDriveId = d.id; selectedDrive = d; selectedDrivePoints = samplePoints(d.id); mapBookmarks = emptyList()
            }
            TripPreview.Mode.SUMMARY -> summaryDrive = TripPreview.drives().let { ds -> ds.firstOrNull { it.id == TripPreview.summaryDriveId } ?: ds.first() }
            TripPreview.Mode.COMPARE -> TripPreview.drives().let { compareA = it[0]; compareB = it[2] }
            TripPreview.Mode.REPLAY -> TripPreview.drives()
                .let { ds -> ds.firstOrNull { it.id == TripPreview.replayDriveId } ?: ds.first() }
                .let { replayDrive = it; replayPoints = samplePoints(it.id) }
            TripPreview.Mode.EXPORT -> exportDrive = TripPreview.drives().first()
            null -> {
                if ((selectedDriveId ?: 0L) < 0) { selectedDriveId = null; selectedDrive = null; selectedDrivePoints = emptyList() }
                if ((summaryDrive?.id ?: 0L) < 0) summaryDrive = null
                if ((compareA?.id ?: 0L) < 0 || (compareB?.id ?: 0L) < 0) { compareA = null; compareB = null }
                if ((replayDrive?.id ?: 0L) < 0) { replayDrive = null; replayPoints = emptyList() }
                if ((exportDrive?.id ?: 0L) < 0) exportDrive = null
            }
            else -> {}
        }
    }

    // Recording indicator pulse — only runs while the REC badge is on screen (an infinite transition
    // asks for a frame every vsync for as long as it is composed, and this page now stays composed).
    val recAlpha = if (visible && driveState.isRecording) {
        val a by rememberInfiniteTransition(label = "rec").animateFloat(
            initialValue = 1f, targetValue = 0.2f,
            animationSpec = infiniteRepeatable(tween(700), RepeatMode.Reverse),
            label = "recAlpha"
        )
        a
    } else 1f

    // Export progress
    val exportProgress by DiagnosticExporter.exportProgress.collectAsState()
    // A failed export stays on EXPORT FAILED until it has been on screen for a while (the exporter never clears it)
    LaunchedEffect(exportProgress) {
        if (exportProgress is ExportProgress.Error) {
            delay(DiagnosticExporter.EXPORT_FAILED_SHOWN_MS)
            DiagnosticExporter.clearExportError()
        }
    }

    val historyPreview = preview != null && preview != TripPreview.Mode.RECORDING && preview != TripPreview.Mode.PAUSED
    // #772: while connected or recording the lower panel has two views, LIVE (readings, START / STOP) and HISTORY (the
    // saved drives), behind a switch at its top. It opens on LIVE at every connection and every drive start or end
    // (the preview's history modes open on HISTORY); disconnected and idle there is nothing live, so the history alone.
    val liveAvailable = vehicleState.isConnected || driveState.isRecording
    var historyChosen by remember(liveAvailable, driveState.isRecording, historyPreview) { mutableStateOf(historyPreview) }
    val isLive = liveAvailable && !historyChosen
    val panelSwitch: @Composable () -> Unit = {
        if (liveAvailable) TripPanelSwitch(history = historyChosen) { history -> historyChosen = history }
    }
    // A drive picked in HISTORY belongs to HISTORY: whenever the panel shows LIVE (a tap on LIVE, or the switch's own
    // return at a connection or a drive's start / end) the pick is dropped, so the map follows the live drive
    LaunchedEffect(isLive) {
        if (isLive) {
            selectedDriveId = null
            selectedDrive = null
            selectedDrivePoints = emptyList()
            mapBookmarks = emptyList()
        }
    }
    val cameraPositionState = rememberCameraPositionState()
    val protoUi = remember { arrayOfNulls<MapUi>(1) }   // PROTOTYPE: design 2's bar sits under the map

    // #293: at large fonts the live map's 55 % share left its overlays no room; it keeps LIVE_MAP_MIN while the readings
    // below keep LIVE_HUD_MIN (their panel scrolls). At the default font the share is enough and the weights stand.
    val navClearance = com.openrs.dash.ui.navBarClearance()
    // While the replay covers the page, TalkBack must not reach the page under it (its texts read as if on screen)
    val replayShown = replayDrive != null && replayPoints.isNotEmpty()
    BoxWithConstraints(Modifier.fillMaxSize().then(if (replayShown) Modifier.clearAndSetSemantics {} else Modifier)) {
    val liveMapH0 = if (isLive) liveMapHeight(maxHeight - navClearance - TRIP_PANEL_SWITCH_HEIGHT) else null
    // PROTOTYPE design 2: the bar under the map takes its height from the panel, not from the map
    val liveMapH = liveMapH0 ?: if (tripMapDesign == 2 && isLive) (maxHeight - navClearance - TRIP_PANEL_SWITCH_HEIGHT) * 0.55f else null
    Column(Modifier.fillMaxSize().background(Bg).padding(bottom = navClearance)) {
        // ── Map section ──────────────────────────────────────────────
        // pointerInput tracks touch state so the parent HorizontalPager
        // can disable swiping while the user is interacting with the map.
        // Events are NOT consumed — map and floating controls work normally.
        Box(
            (if (liveMapH != null) Modifier.height(liveMapH) else Modifier.weight(if (isLive) 0.55f else 0.45f)).fillMaxWidth()
                .testTag(TRIP_MAP_TAG)
                .pointerInput(Unit) {
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false)
                        onMapTouched(true)
                        try {
                            do { val event = awaitPointerEvent() }
                            while (event.changes.any { it.pressed })
                        } finally { onMapTouched(false) }
                    }
                }
        ) {
            val mapPoints = if (driveState.isRecording && (isLive || selectedDriveId == null)) {
                driveState.recentPoints
            } else if (selectedDriveId != null) {
                selectedDrivePoints
            } else {
                emptyList()
            }

            // The 1 s tick (a fix ages out of the dot, #318) runs only while TRIP is seen and a drive records: off screen
            // and idle the dot needs no clock (recorder-trip rule: TRIP's endless work gates on visible)
            val fixClockMs = if (visible && driveState.isRecording) com.openrs.dash.ui.wallClockMs() else System.currentTimeMillis()
            val dot = tripDot(driveState, idleLocation, idleFetchedAtMs, fixClockMs)
            val currentLat = dot?.latitude
            val currentLng = dot?.longitude

            if (mapCreated) DriveMap(
                points = mapPoints,
                colorMode = colorMode,
                peakEvents = driveState.peakEvents,
                bookmarks = mapBookmarks,
                rtrPoint = driveState.rtrAchievedPoint,
                currentLat = currentLat,
                currentLng = currentLng,
                isRecording = driveState.isRecording,
                isPaused = driveState.isPaused,
                hasLocationPermission = hasLocationPerm,
                mapType = mapType,
                cameraPositionState = cameraPositionState,
                prefs = prefs
            ) else Box(Modifier.fillMaxSize().background(Surf2))

            // ── Floating controls (top-right stack) ─────────────────
            // rc.2: absorb all pointer events so taps that start on a control
            // and drag slightly don't reach the underlying Google Maps
            // AndroidView and pan the map.
            var controlsVisible by remember { mutableStateOf(false) }
            LaunchedEffect(Unit) { controlsVisible = true }
            // Design pass: each map control is a 48 × 48 dp touch area around a compact visible chip
            // (MapControl); touch areas sit edge to edge, so they never overlap and the chips show an 8 dp gap.
            // Short map areas (offline on a 360 × 720 dp phone, ~245 dp) pair zoom +/− in one row so the stack
            // — up to the locate button — still fits.
            // #293: the map's overlays are map chrome — their text stops growing at font 1.3 (shrunk by design, as the
            // map's own labels), and MapOverlayLayout keeps them apart: the controls down the end, the lap timer and the
            // REC / PAUSED chip at the top of the rest, the route stats and the colour legend at its bottom.
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides mapOverlayDensity(baseDensity),
                // Above the default font, the overlay text's line height follows its size (the theme's body style
                // keeps 24 sp lines for 10 sp text, which left the stats card no room): the default font is unchanged
                androidx.compose.material3.LocalTextStyle provides androidx.compose.material3.LocalTextStyle.current.let {
                    if (baseDensity.fontScale > 1f) it.copy(lineHeight = MAP_OVERLAY_LINE_HEIGHT) else it
                },
            ) {
            BoxWithConstraints(Modifier.matchParentSize()) {
            // Zoom − / + (and route colour / map type) share a row when the stack would not fit the map's height: a short
            // map (offline on a 360 × 720 dp phone), or every control of a recording drive (#293: SET S/F and MARK fell
            // off the map's bottom)
            val stackedRows = 4 + (if (dot != null) 1 else 0) + (if (driveState.isRecording) 2 else 0)
            val compactMap = maxHeight < 300.dp || maxHeight < 48.dp * stackedRows + 16.dp +
                (if (driveState.currentWeather != null) 48.dp else 0.dp)
            val chipSize = if (compactMap) 36.dp else 40.dp
            val ink = actionInk(accent)   // DAY: darker paint for text on the light chips; NIGHT: the paint
            // PROTOTYPE: the trip figures (distance, time, average) for the stats designs
            val tripFigures: Triple<String, String, String>? = if (driveState.isRecording)
                Triple(prefs.distance(driveState.cumulativeDistanceKm).text,
                    driveState.elapsedMs.let { if (it > 0) formatDuration(it) else ACTIVE_LABEL }, prefs.speed(driveState.avgSpeedKph).text)
            else if (selectedDriveId != null) Triple(prefs.distance(selectedDrive?.distanceKm ?: 0.0).text,
                selectedDrive?.let { driveDurationLabel(it) } ?: "—", prefs.speed(selectedDrive?.avgSpeedKph ?: 0.0).text)
            else null
            val gpsFix = fixReadout(driveState, vehicleState.speedKph, prefs, fixClockMs)
            val gpsColor = gpsFix?.accuracyM?.let { acc -> when { acc < 5f -> Ok; acc < 15f -> Warn; else -> Orange } }
            // PROTOTYPE (UI review item 22): the candidate designs read the same state through MapUi
            val protoNote = remember(recorder) { NoteFormState(recorder::markNow, recorder::addBookmark) }
            var protoNoteShown by remember { mutableStateOf(false) }
            if (protoNoteShown) ObserverNoteDialog(
                onSave = { protoNote.save(it); protoNoteShown = false },
                onDismiss = { protoNote.close(); protoNoteShown = false })
            val legendTitle = legendUnit(colorMode, prefs).let { unit ->
                val l = legendLabel(colorMode, mapPoints,
                    if (driveState.isRecording) com.openrs.dash.data.OilPtuMapping.CURRENT else selectedDrive?.oilPtuMapping)
                    .let { if (it == colorMode.label) colorMode.fullName() else it }
                if (unit.isEmpty()) l else "$l $unit"
            }
            val ui = MapUi(
                colorMode = colorMode, onColor = { colorModeIndex = it.ordinal },
                mapType = mapType, onMapType = { mapType = it },
                onZoomIn = { scope.launch { cameraPositionState.animate(CameraUpdateFactory.zoomIn()) } },
                onZoomOut = { scope.launch { cameraPositionState.animate(CameraUpdateFactory.zoomOut()) } },
                onLocate = if (currentLat != null && currentLng != null) ({
                    scope.launch { cameraPositionState.animate(CameraUpdateFactory.newLatLngZoom(LatLng(currentLat, currentLng), 15f), 500) }
                }) else null,
                recording = driveState.isRecording, sfSet = lapTimer.startFinish != null,
                onSf = {
                    if (preview == null) { if (lapTimer.startFinish != null) lapTimer.clearStartFinish()
                        else onSetStartFinish(recorder, SfCue(), System.currentTimeMillis()) }
                },
                onMark = { if (preview == null) recorder.addBookmark() },
                onNote = { if (preview == null) { protoNote.open(); protoNoteShown = true } },
                hasRoute = mapPoints.isNotEmpty(), legendTitle = legendTitle, prefs = prefs,
            )
            protoUi[0] = ui
            val stripPad = if (tripStatsDesign == 3 && tripFigures != null) TRIP_STRIP_HEIGHT else 0.dp
            MapOverlayLayout(Modifier.matchParentSize().padding(bottom = stripPad), controls = {
            if (tripMapDesign == 1) Design1Controls(ui)
            else if (tripMapDesign == 3) Design3Rail(ui)
            else if (tripMapDesign == 0)
            Column(
                Modifier.padding(if (compactMap) 4.dp else 8.dp)
                    .pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) {
                                val event = awaitPointerEvent()
                                event.changes.forEach { it.consume() }
                            }
                        }
                    },
                horizontalAlignment = Alignment.End
            ) {
                // Route colour and map type: stacked, or side by side on a short map (#293)
                val colourAndType: @Composable () -> Unit = {
                // Color mode toggle
                MapControl(chipSize, pageEntrance(0, controlsVisible, 50), "Route colour: ${colorMode.spoken}", onClick = {
                    colorModeIndex = (colorModeIndex + 1) % ColorMode.entries.size
                }) { MonoText(colorMode.label, 11.sp, ink, FontWeight.Bold) }

                // Map type toggle
                val typeLabel = when (mapType) {
                    MapType.SATELLITE -> "SAT"
                    MapType.TERRAIN -> "TER"
                    else -> "MAP"
                }
                MapControl(chipSize, pageEntrance(1, controlsVisible, 50), "Map type: $typeLabel", onClick = {
                    mapType = when (mapType) {
                        MapType.NORMAL -> MapType.SATELLITE
                        MapType.SATELLITE -> MapType.TERRAIN
                        else -> MapType.NORMAL
                    }
                }) { MonoText(typeLabel, 11.sp, Frost, FontWeight.Bold) }
                }
                if (compactMap) Row { colourAndType() } else colourAndType()

                // Weather card (not interactive)
                driveState.currentWeather?.let { weather ->
                    Box(
                        pageEntrance(2, controlsVisible, 50)
                            .padding(vertical = 4.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .background(Surf.copy(alpha = 0.85f))
                            .border(Tokens.CardBorder, Brd, RoundedCornerShape(6.dp))
                            .padding(horizontal = 8.dp, vertical = 4.dp)
                    ) {
                        Column {
                            MonoText(
                                "${prefs.displayTemp(weather.tempC)}${prefs.tempLabel}",
                                10.sp, Frost, FontWeight.Bold
                            )
                            MonoText(weather.description, 10.sp, Dim)
                        }
                    }
                }

                // Zoom in / out: stacked, or side by side on a short map
                val zoomIn: @Composable () -> Unit = {
                    MapControl(chipSize, pageEntrance(3, controlsVisible, 50), "Zoom in", onClick = {
                        scope.launch { cameraPositionState.animate(CameraUpdateFactory.zoomIn()) }
                    }) { MonoText("+", 16.sp, Frost, FontWeight.Bold) }
                }
                val zoomOut: @Composable () -> Unit = {
                    MapControl(chipSize, pageEntrance(4, controlsVisible, 50), "Zoom out", onClick = {
                        scope.launch { cameraPositionState.animate(CameraUpdateFactory.zoomOut()) }
                    }) { MonoText("\u2212", 16.sp, Frost, FontWeight.Bold) }
                }
                if (compactMap) Row { zoomOut(); zoomIn() } else { zoomIn(); zoomOut() }

                // Locate / recenter
                if (currentLat != null && currentLng != null) {
                    MapControl(chipSize, pageEntrance(5, controlsVisible, 50), "Recentre on my location", onClick = {
                        scope.launch {
                            cameraPositionState.animate(
                                CameraUpdateFactory.newLatLngZoom(LatLng(currentLat, currentLng), 15f), 500
                            )
                        }
                    }) { MonoText("\u25CE", 16.sp, ink, FontWeight.Bold) }
                }

                // SET S/F button (lap timer)
                if (driveState.isRecording) {
                    val sfSet = lapTimer.startFinish != null
                    // Refused without a fresh fix (#311): the chip itself reads NO GPS for SF_CUE_MS, then SET S/F again.
                    // One cue on the chip, nothing over PAUSE / STOP; a refusal while it shows does not restart it.
                    val sfCue = remember { SfCue() }
                    var sfCueOn by remember { mutableStateOf(false) }
                    LaunchedEffect(sfCueOn) {
                        if (sfCueOn) { delay(sfCue.remainingMs(System.currentTimeMillis())); sfCueOn = false }
                    }
                    MapControl(chipSize, pageEntrance(6, controlsVisible, 50),
                        if (sfSet) "Clear start/finish line" else "Set start/finish line", onClick = {
                        if (preview != null) return@MapControl
                        if (sfSet) lapTimer.clearStartFinish()
                        else {
                            val now = System.currentTimeMillis()
                            onSetStartFinish(recorder, sfCue, now)
                            if (sfCue.isShowing(now)) sfCueOn = true
                        }
                    }) {
                        // Both labels laid out, one shown: the chip keeps SET S/F's width while it reads NO GPS
                        Box(contentAlignment = Alignment.Center) {
                            val cue = sfCueOn && !sfSet
                            MonoText(if (sfSet) "CLEAR S/F" else "SET S/F", 11.sp, if (sfSet) Orange else ink, FontWeight.Bold,
                                modifier = Modifier.alpha(if (cue) 0f else 1f))
                            if (cue) MonoText(SF_NO_FIX_CUE, 11.sp, Mid, FontWeight.Bold)
                        }
                    }

                    // Bookmark button — an action, not a warning: ink, not amber.
                    // Tap = a bare marker at once; long-press = a marker with words (the observer's note form).
                    // The note is stamped at the long-press, not at SAVE: the form says "marked at this moment".
                    val noteForm = remember(recorder) { NoteFormState(recorder::markNow, recorder::addBookmark) }
                    var noteShown by remember { mutableStateOf(false) }
                    MapControl(chipSize, pageEntrance(7, controlsVisible, 50), "Bookmark this spot", onClick = {
                        if (preview == null) recorder.addBookmark()
                    }, onLongClick = { if (preview == null) { noteForm.open(); noteShown = true } }, longDescription = "Add a note") {
                        MonoText("\u2691 MARK", 11.sp, Frost, FontWeight.Bold)
                    }
                    if (noteShown) ObserverNoteDialog(
                        onSave = { noteForm.save(it); noteShown = false },
                        onDismiss = { noteForm.close(); noteShown = false })
                }
            }
            }, top = {
            Column(Modifier.fillMaxWidth()) {
            // ── Lap timer overlay (top-start, during recording) ────
            if (visible && driveState.isRecording && lapTimer.startFinish != null) {
                LapTimerOverlay(
                    lapTimer = lapTimer,
                    prefs = prefs,
                    modifier = Modifier.padding(12.dp)
                )
            }

            // Recording indicator (top-center of the space beside the controls)
            if (driveState.isRecording && !driveState.isPaused) {
                Row(
                    Modifier.align(Alignment.CenterHorizontally).padding(top = 12.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(Surf.copy(alpha = 0.85f))
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Box(
                        Modifier.size(8.dp)
                            .clip(CircleShape)
                            .background(Orange.copy(alpha = recAlpha))
                    )
                    MonoText("REC", 10.sp, Orange, FontWeight.Bold)
                    if (tripStatsDesign == 1 && tripFigures != null) {
                        MonoText("${tripFigures.second}  \u00B7  ${tripFigures.first}", 11.sp, Frost, FontWeight.Bold)
                    }
                }
            }

            // Paused indicator
            if (driveState.isPaused) {
                Column(
                    Modifier.align(Alignment.CenterHorizontally).padding(top = 12.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(Surf.copy(alpha = 0.85f))
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    // Paused is a state, not a warning — ink (was amber). #316: the label says which pause (DriveLabel); a
                    // reason goes on a second, smaller line in the same chip, so the chip stays as wide as plain PAUSED (D-B)
                    val (first, reason) = com.openrs.dash.data.DriveLabel.of(driveState, vehicleState.isConnected)
                        ?.let(::chipLines) ?: ("PAUSED" to null)
                    MonoText("\u2759\u2759 $first", 10.sp, Frost, FontWeight.Bold)
                    if (reason != null) MonoText(reason, 8.sp, Frost, FontWeight.Bold)
                    if (tripStatsDesign == 1 && tripFigures != null)
                        MonoText("${tripFigures.second}  \u00B7  ${tripFigures.first}", 11.sp, Frost, FontWeight.Bold)
                }
            }

            if (tripStatsDesign == 1 && !driveState.isRecording && tripFigures != null) {
                Box(Modifier.align(Alignment.CenterHorizontally).padding(top = 12.dp).clip(RoundedCornerShape(6.dp))
                    .background(Surf.copy(alpha = 0.85f)).padding(horizontal = 10.dp, vertical = 4.dp)) {
                    MonoText("${tripFigures.first}  \u00B7  ${tripFigures.second}  \u00B7  AVG ${tripFigures.third}", 11.sp, Frost, FontWeight.Bold)
                }
            }
            }
            }, bottom = {
            val statsAndLegend: @Composable (@Composable () -> Unit) -> Unit = { c ->
                if (tripMapDesign == 3) Row(Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Bottom) { c() }
                else Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { c() }
            }
            statsAndLegend {
            // ── Route stats overlay (bottom-start) ──────────────────
            val showStats = driveState.isRecording || selectedDriveId != null
            if (showStats && tripStatsDesign != 1 && tripStatsDesign != 3) {
                val statDist: Double
                val statDuration: String
                val statAvgSpd: Double
                if (driveState.isRecording) {
                    statDist = driveState.cumulativeDistanceKm
                    // The drive being recorded is open: its clock, or "Active" before its start time is set (unchanged).
                    val elapsed = driveState.elapsedMs
                    statDuration = if (elapsed > 0) formatDuration(elapsed) else ACTIVE_LABEL
                    statAvgSpd = driveState.avgSpeedKph
                } else {
                    val d = selectedDrive
                    statDist = d?.distanceKm ?: 0.0
                    // A closed drive reads its duration, never "Active" (#325); "—" while the row is not loaded yet.
                    statDuration = d?.let { driveDurationLabel(it) } ?: "—"
                    statAvgSpd = d?.avgSpeedKph ?: 0.0
                }

                Box(
                    // Above the colour legend, in the same column, so the legend never runs over it at any font
                    Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(Surf.copy(alpha = 0.85f))
                        .border(Tokens.CardBorder, Brd, RoundedCornerShape(6.dp))
                        .padding(horizontal = 8.dp, vertical = 6.dp)
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        val dist = prefs.distance(statDist).text
                        MonoText(dist, 12.sp, Frost, FontWeight.Bold)
                        MonoText(statDuration, 10.sp, Mid)
                        val avgSpd = prefs.speed(statAvgSpd).text
                        MonoText("AVG $avgSpd", 10.sp, Dim)

                        // 1.1 — DTE + boost (live recording only)
                        if (driveState.isRecording && tripStatsDesign == 0) {
                            // Boost bands (8 / 16 psi) weren't limits — read it in ink like the live panel. TIP gauge (#207).
                            // The 1 s freshness tick runs only while TRIP is seen (#629): off screen its inputs are held, so it
                            // would only re-run this page's composition every second behind whatever tab is shown
                            val boostClockMs = if (visible) com.openrs.dash.ui.wallClockMs() else System.currentTimeMillis()
                            val boost = com.openrs.dash.data.BoostSession.gauge(vehicleState, boostClockMs)
                            MonoText("${com.openrs.dash.ui.liveGaugeLabel(boost)} ${boost.gaugeKpa?.let { g -> prefs.displayGauge(g).let { (v, u) -> "$v $u" } } ?: "—"}", 10.sp, Dim)
                            val dte = driveState.distanceToEmptyKm
                            MonoText(dteText(dte, prefs), 10.sp, if (dte > 0 && dte < 30) Warn else Dim)
                        }

                        // 1.4 — Altitude + heading (live only)
                        if (driveState.isRecording) {
                            fixReadout(driveState, vehicleState.speedKph, prefs, fixClockMs)?.let { r ->
                                if (tripStatsDesign == 0) r.alt?.let { MonoText(it, 10.sp, Dim) }
                                if (tripStatsDesign == 0) r.hdg?.let { MonoText(it, 10.sp, Dim) }
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    // GPS accuracy dot
                                    r.accuracyM?.let { acc ->
                                        val accColor = when {
                                            acc < 5f  -> Ok
                                            acc < 15f -> Warn
                                            else      -> Orange
                                        }
                                        Box(Modifier.size(5.dp).clip(CircleShape).background(accColor))
                                    }
                                    MonoLabel(r.accuracy, 9.sp, Dim)
                                }
                            }
                        }
                    }
                }
            }

            // ── Color legend strip (bottom-center of the space beside the controls; wraps when it is narrower) ──
            if (tripMapDesign == 3) Design3Legend(ui)
            if (tripMapDesign == 0 && mapPoints.isNotEmpty()) {
                @OptIn(ExperimentalLayoutApi::class)
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                FlowRow(
                    Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(Surf.copy(alpha = 0.85f))
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                    itemVerticalAlignment = Alignment.CenterVertically
                ) {
                    val unit = legendUnit(colorMode, prefs)
                    // #229: the live drive is recorded with this build's mapping; a history drive with its own
                    val modeLabel = legendLabel(colorMode, mapPoints,
                        if (driveState.isRecording) com.openrs.dash.data.OilPtuMapping.CURRENT else selectedDrive?.oilPtuMapping)
                    MonoText(if (unit.isEmpty()) modeLabel else "$modeLabel $unit", 10.sp, actionInk(accent), FontWeight.Bold)
                    colorLegend(colorMode, prefs).forEach { (label, color) ->
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(3.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (label == NO_READING_LEGEND) Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                                // The map draws a stretch with no reading thin and dashed (plain scales), so the key does too
                                repeat(2) { Box(Modifier.size(width = 4.dp, height = 2.dp).background(color)) }
                            } else Box(
                                Modifier.size(6.dp).clip(CircleShape).background(color)
                            )
                            MonoLabel(label, 9.sp, Dim)
                        }
                    }
                }
                }
            }
            }
            })
            if (tripMapDesign == 1) Design1Actions(ui, Modifier.align(Alignment.BottomEnd).padding(bottom = stripPad))
            if (tripStatsDesign == 3 && tripFigures != null) TripStrip(
                listOf("DISTANCE" to tripFigures.first, "TIME" to tripFigures.second, "AVG" to tripFigures.third) +
                    (gpsFix?.let { listOf("GPS" to it.accuracy) } ?: emptyList()),
                gpsColor, Modifier.align(Alignment.BottomCenter))
            }
            }
        }

        if (tripMapDesign == 2) protoUi[0]?.let {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides mapOverlayDensity(base),
                androidx.compose.material3.LocalTextStyle provides androidx.compose.material3.LocalTextStyle.current.let { st ->
                    if (base.fontScale > 1f) st.copy(lineHeight = MAP_OVERLAY_LINE_HEIGHT) else st }) { Design2Bar(it) }
        }
        // Debug preview: say plainly that this is sample data and nothing is saved.
        if (preview != null) {
            Box(
                Modifier.fillMaxWidth().background(Warn.copy(alpha = pillBgAlpha(0.12f)))
                    .padding(horizontal = Tokens.PagePad, vertical = 4.dp)
            ) { InstrumentLabel("PREVIEW · SAMPLE DATA — NOT SAVED · ${preview.name}", color = demoInk()) }
        }

        // ── Bottom section: HUD (live) or History (idle) ─────────────
        if (isLive) {
            panelSwitch()
            LiveHud(
                vehicleState = vehicleState,
                driveState = driveState,
                prefs = prefs,
                hasLocationPerm = hasLocationPerm,
                onRequestPermission = {
                    permLauncher.launch(arrayOf(
                        Manifest.permission.ACCESS_COARSE_LOCATION,
                        Manifest.permission.ACCESS_FINE_LOCATION
                    ))
                },
                // Preview: the buttons only step through the sample states — the recorder is never called.
                onStart = {
                    if (preview != null) { TripPreview.set(TripPreview.Mode.RECORDING); com.openrs.dash.data.CommandResult.Done }
                    else recorder.startDrive(sessionId = 0)
                },
                onPause = { if (preview != null) TripPreview.set(TripPreview.Mode.PAUSED) else recorder.pauseDrive() },
                onResume = { if (preview != null) TripPreview.set(TripPreview.Mode.RECORDING) else recorder.resumeDrive() },
                onStop = {
                    if (preview != null) { TripPreview.set(TripPreview.Mode.SUMMARY); return@LiveHud }
                    recorder.stopDrive()   // the history updates when the drive's end is written (observed list)
                },
                visible = visible,
                modifier = (if (liveMapH != null) Modifier.weight(1f) else Modifier.weight(0.45f)).fillMaxWidth()
            )
        } else {
            panelSwitch()
            DriveHistoryList(
                drives = drives,
                prefs = prefs,
                selectedId = selectedDriveId,
                onSelect = { drive ->
                    if (selectedDriveId == drive.id) {
                        selectedDriveId = null
                        selectedDrive = null
                        selectedDrivePoints = emptyList()
                        mapBookmarks = emptyList()
                    } else {
                        selectedDriveId = drive.id
                        selectedDrive = drive
                        if (drive.id < 0) { selectedDrivePoints = samplePoints(drive.id); mapBookmarks = emptyList() }
                        else scope.launch(Dispatchers.IO) {
                            val dao = DriveDatabase.getInstance(context).driveDao()
                            selectedDrivePoints = dao.getPoints(drive.id)
                            mapBookmarks = dao.getBookmarks(drive.id)
                        }
                    }
                },
                onSummary = { drive -> summaryDrive = drive },   // points load with the sheet (shownSummary)
                onExport = { drive -> exportDrive = drive },   // the sheet's EXPORT no-ops for a sample drive
                onDelete = { drive ->
                    if (drive.id < 0) return@DriveHistoryList
                    scope.launch(Dispatchers.IO) { DriveHistory.delete(DriveDatabase.getInstance(context).driveDao(), drive.id) }
                    if (selectedDriveId == drive.id) {
                        selectedDriveId = null
                        selectedDrive = null
                        selectedDrivePoints = emptyList()
                    }
                },
                onRename = { drive ->
                    if (drive.id < 0) return@DriveHistoryList
                    renameDriveId = drive.id
                    renameText = drive.name ?: ""
                },
                onTagsChanged = { drive, tags ->
                    if (drive.id < 0) return@DriveHistoryList
                    scope.launch(Dispatchers.IO) { DriveHistory.setTags(DriveDatabase.getInstance(context).driveDao(), drive.id, tags) }
                },
                onReplay = { drive ->
                    replayDrive = drive
                    if (drive.id < 0) { replayPoints = samplePoints(drive.id); return@DriveHistoryList }
                    scope.launch(Dispatchers.IO) {
                        replayPoints = DriveDatabase.getInstance(context).driveDao().getPoints(drive.id)
                    }
                },
                onCompare = { drive ->
                    if (compareA == null) {
                        compareA = drive
                    } else if (compareA!!.id != drive.id) {
                        compareB = drive
                    }
                },
                onBatchExport = { selectedDrives ->
                    if (selectedDrives.any { it.id < 0 }) return@DriveHistoryList
                    scope.launch(Dispatchers.IO) {
                        val dao = DriveDatabase.getInstance(context).driveDao()
                        val drivesWithPoints = selectedDrives.map { d ->
                            d to dao.getPoints(d.id)
                        }
                        DiagnosticExporter.shareDrives(context, drivesWithPoints)
                    }
                },
                modifier = Modifier.weight(0.55f).fillMaxWidth()
            )
        }
    }
    }

    // ── Drive summary sheet ─────────────────────────────────────────
    // Modal sheet = its own window: only present it on TRIP, or a drive ending while DRIVE is open would
    // pop TRIP's summary over it. A summary that arrives off screen waits for the next TRIP visit, and
    // closing it consumes it — it is shown once, not on every return to TRIP.
    shownSummary?.takeIf { visible }?.let { drive ->
        DriveSummarySheet(
            drive = drive,
            points = summaryPoints,
            prefs = prefs,
            onShare = {
                if (drive.id < 0) { closeSummary(drive); return@DriveSummarySheet }   // preview: nothing exported
                scope.launch(Dispatchers.IO) {
                    val pts = summaryPoints.ifEmpty {
                        DriveDatabase.getInstance(context).driveDao().getPoints(drive.id)
                    }
                    DiagnosticExporter.shareDrive(context, drive, pts)
                }
                closeSummary(drive)
            },
            onDismiss = { closeSummary(drive) },
            trendDrives = if (drive.id < 0) TripPreview.drives() else null,
            previewNotice = drive.id < 0
        )
    }

    // ── Drive comparison sheet ───────────────────────────────────────
    // When compareA is set, the next tap on COMPARE picks compareB and shows the sheet
    val compA = compareA
    val compB = compareB
    if (compA != null && compB != null) {
        DriveComparisonSheet(
            driveA = compA,
            driveB = compB,
            prefs = prefs,
            onDismiss = {
                compareA = null
                compareB = null
            },
            previewNotice = compA.id < 0 || compB.id < 0
        )
    }

    // ── Export options sheet ───────────────────────────────────────────
    exportDrive?.let { drive ->
        ExportOptionsSheet(
            drive = drive,
            onExport = { components ->
                exportDrive = null
                if (drive.id < 0) return@ExportOptionsSheet   // preview: nothing is exported
                scope.launch(Dispatchers.IO) {
                    val dao = DriveDatabase.getInstance(context).driveDao()
                    val pts = dao.getPoints(drive.id)
                    DiagnosticExporter.shareDrive(
                        context, drive, pts, components = components
                    )
                }
            },
            onDismiss = { exportDrive = null },
            prefs = prefs,
            previewNotice = drive.id < 0
        )
    }

    // ── Session replay view ──────────────────────────────────────────
    replayDrive?.let { drive ->
        if (replayPoints.isNotEmpty()) {
            DriveReplayView(
                drive = drive,
                points = replayPoints,
                prefs = prefs,
                onDismiss = {
                    replayDrive = null
                    replayPoints = emptyList()
                },
                previewNotice = drive.id < 0
            )
        }
    }

    // ── Rename dialog ────────────────────────────────────────────────
    if (renameDriveId != null) {
        AlertDialog(
            onDismissRequest = { renameDriveId = null },
            title = { MonoText("Rename Drive", 14.sp, Frost, FontWeight.Bold) },
            text = {
                OutlinedTextField(
                    value = renameText,
                    onValueChange = { renameText = it },
                    singleLine = true,
                    placeholder = { MonoText("e.g. Tail of the Dragon", 12.sp, Dim) },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = Frost,
                        unfocusedTextColor = Mid,
                        focusedBorderColor = accent,
                        unfocusedBorderColor = Brd,
                        cursorColor = accent,
                        focusedPlaceholderColor = Dim,
                        unfocusedPlaceholderColor = Dim
                    )
                )
            },
            confirmButton = {
                Box(
                    Modifier.clip(RoundedCornerShape(6.dp))
                        .background(accent)
                        .clickable {
                            val id = renameDriveId ?: return@clickable
                            val name = renameText.ifBlank { null }
                            scope.launch(Dispatchers.IO) { DriveHistory.rename(DriveDatabase.getInstance(context).driveDao(), id, name) }
                            renameDriveId = null
                        }
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                ) {
                    MonoText("SAVE", 11.sp, Bg, FontWeight.Bold)
                }
            },
            dismissButton = {
                Box(
                    Modifier.clip(RoundedCornerShape(6.dp))
                        .clickable { renameDriveId = null }
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                ) {
                    MonoText("CANCEL", 11.sp, Mid, FontWeight.Bold)
                }
            },
            containerColor = Surf2,
            shape = RoundedCornerShape(12.dp)
        )
    }

    // ── Export progress indicator ────────────────────────────────────
    AnimatedVisibility(
        visible = exportProgress !is ExportProgress.Idle,
        enter = fadeIn() + expandVertically(),
        exit = fadeOut() + shrinkVertically()
    ) {
        val label = when (exportProgress) {
            is ExportProgress.Packaging -> "PACKAGING..."
            is ExportProgress.Sharing -> "SHARING..."
            is ExportProgress.Done -> "DONE"
            is ExportProgress.Error -> "EXPORT FAILED"
            else -> ""
        }
        Box(
            Modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 8.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(Surf2)
                .border(Tokens.CardBorder, Brd, RoundedCornerShape(8.dp))
                .padding(horizontal = 16.dp, vertical = 10.dp),
            contentAlignment = Alignment.Center
        ) {
            MonoText(label, 11.sp, if (exportProgress is ExportProgress.Error) Orange else accent, FontWeight.Bold)
        }
    }
}

// ═══════════════════════════════════════════════════════════════════════════
// LIVE HUD — telemetry strip + recording controls
// ═══════════════════════════════════════════════════════════════════════════

@Composable
private fun LiveHud(
    vehicleState: VehicleState,
    driveState: DriveState,
    prefs: UserPrefs,
    hasLocationPerm: Boolean,
    onRequestPermission: () -> Unit,
    /** The recorder's START; a refusal shows its reason on the button for [START_CUE_MS] (#316). */
    onStart: () -> com.openrs.dash.data.CommandResult,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onStop: () -> Unit,
    /** TRIP is on screen; off screen the boost freshness tick stops (#629, recorder-trip rule). */
    visible: Boolean,
    modifier: Modifier = Modifier
) {
    val accent = LocalThemeAccent.current
    val boostClockMs = if (visible) com.openrs.dash.ui.wallClockMs() else System.currentTimeMillis()

    // #772: STOP asks first. The question belongs to the drive it was asked for: it closes, and its STOP & SAVE does
    // nothing, once that drive has ended (auto-record's stop) or another started, and when TRIP is left (recorder-trip
    // rule: anything modal inside TRIP gates on visible).
    var stopAskedFor by remember { mutableStateOf<Long?>(null) }
    val askedOpen = stopAskedFor != null && stopAskedFor == driveState.driveId && driveState.isRecording && visible
    LaunchedEffect(askedOpen) { if (!askedOpen) stopAskedFor = null }
    if (askedOpen) StopTripDialog(
        paused = driveState.isPaused,
        onConfirm = {
            val still = stopAskedFor == driveState.driveId && driveState.isRecording
            stopAskedFor = null
            if (still) onStop()
        },
        onDismiss = { stopAskedFor = null },
    )

    Column(
        modifier
            .background(Bg)
            .padding(horizontal = Tokens.PagePad)
            .padding(top = 8.dp, bottom = 8.dp)
    ) {
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Design pass: readings in ink, BOOST in the paint accent (as on DRIVE), amber / orange only past
            // an existing limit — THERMAL preset temps, fuel < 10 %. The old boost colours (green > 0, amber
            // > 8, orange > 16 psi) weren't limits. Recording can continue through an adapter drop; the last
            // frame is held in VehicleState: per-frame values go to placeholders, slow values stay, STALE.
            val live = vehicleState.isConnected
            val ph = "— —"
            fun temp(label: String, valueC: Double, tag: String, warnC: Double? = null, critC: Double? = null): Pair<Readout, Level> {
                if (valueC <= -90) return Readout(label, ph) to Level.NONE
                val avail = tempAvailFor(valueC, vehicleState.fieldLastUpdateMs[tag], tempStaleAfterMs(tag)).whenDisconnected(live)
                val lvl = when {
                    avail == TempAvail.STALE -> Level.STALE
                    warnC != null && critC != null -> tempLevel(valueC, warnC, critC, avail)
                    else -> Level.NORMAL
                }
                return Readout(label, "${prefs.displayTemp(valueC)}${prefs.tempLabel}",
                    color = if (lvl.isAlert) levelColor(lvl) else Color.Unspecified,
                    sub = if (lvl == Level.STALE) "STALE" else null) to lvl
            }
            val (clt, cltL) = temp("COOLANT", vehicleState.coolantTempC, "coolantTempC", prefs.coolWarnC, prefs.coolCritC)
            val (oil, oilL) = temp("OIL", vehicleState.oilTempC, "oilTempC", prefs.oilWarnC, prefs.oilCritC)
            val (amb, _) = temp("AMBIENT", vehicleState.ambientTempC, "ambientTempC")
            val (rdu, rduL) = temp("RDU", vehicleState.rduTempC, "rduTempC", prefs.rduWarnC, prefs.rduCritC)
            val (ptu, ptuL) = temp("PTU", vehicleState.ptuTempC, "ptuTempC", prefs.ptuWarnC, prefs.ptuCritC)
            val hasFuel = vehicleState.fuelLevelPct > 0
            val fuelLow = hasFuel && vehicleState.fuelLevelPct < 10.0          // DRIVE "LOW FUEL" rule
            val fuel = Readout("FUEL", if (hasFuel) "%.0f%%".format(vehicleState.fuelLevelPct) else ph,
                color = if (fuelLow && live) Warn else Color.Unspecified,
                sub = if (hasFuel && !live) "STALE" else null)
            // Unavailable → "—" with its unit (same rule as DRIVE ECONOMY), not a computed 0.
            val used = Readout("FUEL USED", if (driveState.fuelUsedL > 0) prefs.fuelVolume(driveState.fuelUsedL).text else "— ${prefs.fuelUnitText}")
            val econ = Readout("ECONOMY", prefs.economy(driveState.avgFuelL100km)?.text ?: "— ${prefs.economyUnitText}")
            val panelLevel = worstLevel(listOf(cltL, oilL, rduL, ptuL) + if (fuelLow && live) listOf(Level.WARN) else emptyList())

            // Wheel speeds / slip Δ — same tap-to-toggle as before, now with a visible switch; one panel with
            // the readings above so everything fits under the map without scrolling.
            var showSlipDelta by remember { mutableStateOf(false) }
            ReadoutGrid(
                rows = listOf(
                    listOf(
                        Readout("SPEED", if (live) "${prefs.displaySpeed(vehicleState.speedKph)} ${prefs.speedLabel}" else ph),
                        Readout("RPM", if (live) "%.0f".format(vehicleState.rpm) else ph),
                        Readout("GEAR", if (live) vehicleState.gearDisplay else ph),
                        // Value + the user's pressure unit; DAY reads the darker paint (actionInk) like the map labels.
                        com.openrs.dash.data.BoostSession.gauge(vehicleState, boostClockMs).let { b ->
                            Readout(com.openrs.dash.ui.liveGaugeLabel(b), if (live) b.gaugeKpa?.let { g -> prefs.displayGauge(g).let { (v, u) -> "$v $u" } } ?: ph else ph,
                                color = actionInk(accent))
                        },
                    ),
                    listOf(clt, oil, amb, fuel),
                    listOf(rdu, ptu, used, econ),
                ) + (if (tripStatsDesign != 0 && driveState.isRecording) {
                    val fx = fixReadout(driveState, vehicleState.speedKph, prefs, boostClockMs)
                    listOf(listOf(
                        Readout("AVG SPEED", prefs.speed(driveState.avgSpeedKph).text),
                        Readout("RANGE", dteText(driveState.distanceToEmptyKm, prefs).removePrefix("DTE "),
                            color = if (driveState.distanceToEmptyKm > 0 && driveState.distanceToEmptyKm < 30) Warn else Color.Unspecified),
                        Readout("ALTITUDE", fx?.alt?.removePrefix("ALT ") ?: ph),
                        Readout("HEADING", fx?.hdg?.removePrefix("HDG ") ?: ph),
                    ))
                } else emptyList()),
                level = panelLevel,
                dense = true,
                footer = {
                    Column(
                        Modifier.fillMaxWidth()
                            .clickable(onClickLabel = if (showSlipDelta) "Show wheel speeds" else "Show slip deltas") {
                                showSlipDelta = !showSlipDelta
                            },
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Box(Modifier.fillMaxWidth().height(1.dp).background(Brd.copy(alpha = borderAlpha(0.4f))))
                        SplitRow(
                            Modifier.padding(top = 4.dp),
                            start = { InstrumentLabel(if (showSlipDelta) "SLIP Δ (${prefs.speedLabel})" else "WHEEL SPEEDS (${prefs.speedLabel})", color = Mid) },
                            end = { InstrumentMeta(if (showSlipDelta) "SHOW SPEEDS ›" else "SHOW SLIP Δ ›") },
                        )
                        Row(Modifier.fillMaxWidth()) {
                            val vs = vehicleState
                            val cells = wheelSpeedCells(vs, prefs, live, showSlipDelta, ph)
                            cells.forEach { (label, value, slipKph) ->
                                // Slip keeps its existing bands (> 2 amber, > 5 orange, km/h); in range reads in ink, not green.
                                val d = if (showSlipDelta && live) slipKph else 0.0
                                val c = when { d > 5 -> Orange; d > 2 -> Warn; else -> Frost }
                                Column(Modifier.weight(1f)) {
                                    InstrumentLabel(label)
                                    Spacer(Modifier.height(2.dp))
                                    DataNum(value, 16.sp, if (value.startsWith("—")) Dim else c)
                                }
                            }
                        }
                    }
                }
            )
        }

        Spacer(Modifier.height(8.dp))

        // ── Recording controls — same actions; START / RESUME are the accent action, PAUSE neutral,
        // STOP an orange outline (ends the drive) rather than a second solid colour block.
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            val demo by com.openrs.dash.demo.DemoMode.status.collectAsState()
            if (!driveState.isRecording && demo.active) {
                // Simulated telemetry is never written to trip history.
                Box(
                    Modifier.weight(1f).height(48.dp).instrumentSurface(),
                    contentAlignment = Alignment.Center
                ) { InstrumentLabel("DEMO — NOT RECORDED", color = Dim) }
            } else if (driveState.isStarting) {
                // #316: a start under way — the button reads STARTING and ignores taps; STOP appears once the drive records
                RecButton("STARTING", Mid, filled = false, Modifier.weight(1f)) { }
            } else if (!driveState.isRecording) {
                // A refused START reads its reason on the button for START_CUE_MS (#316; the S/F chip's cue, #311)
                val startCue = remember { StartCue() }
                var cueText by remember { mutableStateOf<String?>(null) }
                LaunchedEffect(cueText) {
                    if (cueText != null) { delay(startCue.remainingMs(System.currentTimeMillis())); cueText = null }
                }
                RecButton(cueText ?: "START", if (cueText != null) Mid else accent, filled = cueText == null, Modifier.weight(1f)) {
                    if (!hasLocationPerm) onRequestPermission()
                    else {
                        val now = System.currentTimeMillis()
                        onStartTapped(onStart, startCue, now)
                        startCue.text(now)?.let { cueText = it }
                    }
                }
            } else {
                // #316: an open drive's buttons are the ones its label offers (DriveLabel: PAUSE + STOP while recording,
                // RESUME + STOP in every pause)
                val actions = com.openrs.dash.data.DriveLabel.of(driveState, vehicleState.isConnected)?.actions.orEmpty()
                for (action in actions) when (action) {
                    com.openrs.dash.data.DriveAction.RESUME ->
                        RecButton("RESUME", accent, filled = true, Modifier.weight(1f), onResume)
                    com.openrs.dash.data.DriveAction.PAUSE ->
                        RecButton("PAUSE", Mid, filled = false, Modifier.weight(1f), onPause)
                    com.openrs.dash.data.DriveAction.STOP ->
                        RecButton("STOP", Orange, filled = false, Modifier.weight(0.5f)) { stopAskedFor = driveState.driveId }
                }
            }
        }
    }
}

/** The font scale TRIP's map overlays stop growing at (#293): map chrome, shrunk by design past it. */
internal const val MAP_OVERLAY_MAX_FONT_SCALE = 1.3f

/** The overlays' line height above the default font (#293): a quarter of the type size between lines. */
internal val MAP_OVERLAY_LINE_HEIGHT = 1.25.em

/** [base] with its font scale held at [MAP_OVERLAY_MAX_FONT_SCALE] (unchanged below it). */
internal fun mapOverlayDensity(base: Density): Density =
    if (base.fontScale <= MAP_OVERLAY_MAX_FONT_SCALE) base else Density(base.density, MAP_OVERLAY_MAX_FONT_SCALE)

/**
 * TRIP's map overlays kept apart at any font (#293): [controls] at the top end, then [top] (lap timer, REC / PAUSED
 * chip) at the top and [bottom] (route stats, colour legend) at the bottom of the width the controls leave. [bottom]
 * gets the height [top] leaves, so the stats card never runs up under the chip.
 */
@Composable
internal fun MapOverlayLayout(
    modifier: Modifier,
    controls: @Composable () -> Unit,
    top: @Composable () -> Unit,
    bottom: @Composable () -> Unit,
) = Layout(listOf(controls, top, bottom), modifier) { (c, t, b), cons ->
    val w = cons.maxWidth; val h = cons.maxHeight
    val loose = cons.copy(minWidth = 0, minHeight = 0)
    val cp = c.map { it.measure(loose) }
    val side = (w - (cp.maxOfOrNull { it.width } ?: 0)).coerceAtLeast(0)
    val tp = t.map { it.measure(loose.copy(maxWidth = side)) }
    val topH = tp.sumOf { it.height }
    val bp = b.map { it.measure(loose.copy(maxWidth = side, maxHeight = (h - topH).coerceAtLeast(0))) }
    layout(w, h) {
        cp.forEach { it.place(w - it.width, 0) }
        var y = 0
        tp.forEach { it.place(0, y); y += it.height }
        var yb = h
        bp.reversed().forEach { yb -= it.height; it.place(0, yb) }
    }
}

/**
 * The live map's height (#293): its 55 % share, but at least [LIVE_MAP_MIN] (the control stack while a drive records:
 * five 48 dp rows with the chips paired, its 4 dp margins and room for the stats card) while [LIVE_HUD_MIN] stays for
 * the readings and the recording buttons below. Null = the share is enough, and the page keeps its weights.
 */
internal fun liveMapHeight(available: androidx.compose.ui.unit.Dp): androidx.compose.ui.unit.Dp? {
    val share = available * 0.55f
    if (share >= LIVE_MAP_MIN) return null
    return maxOf(share, minOf(LIVE_MAP_MIN, available - LIVE_HUD_MIN))
}
internal val LIVE_MAP_MIN = 296.dp
/** The map area's test tag: the fit test checks every overlay stays inside it (#293). */
internal const val TRIP_MAP_TAG = "trip_map"
internal val LIVE_HUD_MIN = 136.dp

/**
 * Map overlay control: a compact visible chip ([chipSize]) centred in a 48 × 48 dp touch area. The press
 * ripple is drawn on the chip only; wide labels (SET S/F, MARK) widen both.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MapControl(
    chipSize: androidx.compose.ui.unit.Dp,
    modifier: Modifier = Modifier,
    description: String,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
    longDescription: String? = null,
    content: @Composable () -> Unit,
) {
    val interaction = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    val shape = RoundedCornerShape(6.dp)
    Box(
        modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
            .then(if (onLongClick == null)
                Modifier.clickable(interactionSource = interaction, indication = null, onClickLabel = description) { onClick() }
            else Modifier.combinedClickable(interactionSource = interaction, indication = null, onClickLabel = description,
                onLongClickLabel = longDescription, onLongClick = onLongClick, onClick = onClick)),
        contentAlignment = Alignment.Center
    ) {
        Box(
            Modifier.sizeIn(minWidth = chipSize, minHeight = chipSize)
                .clip(shape)
                .background(Surf.copy(alpha = 0.85f))
                .border(Tokens.CardBorder, Brd, shape)
                .indication(interaction, androidx.compose.material3.ripple())
                .padding(horizontal = 8.dp, vertical = 4.dp),
            contentAlignment = Alignment.Center
        ) { content() }
    }
}

/** The LIVE | HISTORY switch's height with its margins (#772): the live map gives it this much at large fonts. */
internal val TRIP_PANEL_SWITCH_HEIGHT = 56.dp

/**
 * The switch at the top of TRIP's lower panel while connected or recording (#772): LIVE (readings, START / STOP) or
 * HISTORY (the saved drives). Two radio buttons in one selectable group ([SegmentedPicker]), 48 dp tall.
 */
@Composable
private fun TripPanelSwitch(history: Boolean, onSelect: (history: Boolean) -> Unit) {
    Box(Modifier.fillMaxWidth().height(TRIP_PANEL_SWITCH_HEIGHT).background(Bg)
        .padding(horizontal = Tokens.PagePad, vertical = 4.dp), contentAlignment = Alignment.Center) {
        SegmentedPicker(
            options = listOf(TRIP_PANEL_LIVE, TRIP_PANEL_HISTORY),
            selected = if (history) TRIP_PANEL_HISTORY else TRIP_PANEL_LIVE,
            onSelect = { onSelect(it == TRIP_PANEL_HISTORY) },
            fill = true,
            minTarget = 44.dp,
        )
    }
}

internal const val TRIP_PANEL_LIVE = "LIVE"
internal const val TRIP_PANEL_HISTORY = "HISTORY"

/** The STOP confirmation's wording (#772; user-visible, the owner's sign-off on the PR). */
internal const val STOP_TRIP_TITLE = "Stop recording?"
internal const val STOP_TRIP_TEXT = "The drive ends and is saved to your history."
internal const val STOP_TRIP_KEEP = "KEEP RECORDING"
internal const val STOP_TRIP_KEEP_PAUSED = "KEEP PAUSED"
internal const val STOP_TRIP_CONFIRM = "STOP & SAVE"

/**
 * Asks before STOP ends the drive (#772, the owner's choice of a confirmation over a hold): STOP sits beside PAUSE and a
 * mis-tap in a moving car ended and saved the drive. The same dialog as the saved-drive delete confirmation
 * ([DeleteTripDialog], the owner's ask): the keep choice first (TalkBack reads it first) and holding the focus; Back and a
 * tap outside keep the drive too. Only [STOP_TRIP_CONFIRM] calls [onConfirm].
 */
@Composable
internal fun StopTripDialog(paused: Boolean, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    val keepFocus = remember { androidx.compose.ui.focus.FocusRequester() }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Surf,
        title = { UIText(STOP_TRIP_TITLE, 16.sp, Frost, FontWeight.Bold) },
        text = { MonoLabel(STOP_TRIP_TEXT, 11.sp, Mid) },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp).focusRequester(keepFocus)) {
                MonoLabel(if (paused) STOP_TRIP_KEEP_PAUSED else STOP_TRIP_KEEP, 12.sp, Mid, FontWeight.Bold, 0.5.sp)
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm, modifier = Modifier.heightIn(min = 48.dp)) {
                MonoLabel(STOP_TRIP_CONFIRM, 12.sp, Orange, FontWeight.Bold, 0.5.sp)
            }
        }
    )
    LaunchedEffect(Unit) { runCatching { keepFocus.requestFocus() } }
}

/** 48 dp recording action: filled (primary) or outlined in [color]. */
@Composable
private fun RecButton(label: String, color: Color, filled: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val shape = RoundedCornerShape(10.dp)
    Box(
        modifier.height(48.dp)
            .clip(shape)
            .then(if (filled) Modifier.background(color, shape)
                  else Modifier.background(InstrumentFill, shape).border(1.dp, color.copy(alpha = borderAlpha(0.7f)), shape))
            .clickable(onClickLabel = label.lowercase()) { onClick() },
        contentAlignment = Alignment.Center
    ) {
        MonoText(label, 13.sp, if (filled) Bg else textColor(color), FontWeight.Bold)
    }
}

// ═══════════════════════════════════════════════════════════════════════════
// DRIVE HISTORY LIST — grouped by date, swipe to delete
// ═══════════════════════════════════════════════════════════════════════════

@Composable
private fun DriveHistoryList(
    drives: List<DriveEntity>,
    prefs: UserPrefs,
    selectedId: Long?,
    onSelect: (DriveEntity) -> Unit,
    onSummary: (DriveEntity) -> Unit,
    onExport: (DriveEntity) -> Unit,
    onDelete: (DriveEntity) -> Unit,
    onRename: (DriveEntity) -> Unit,
    modifier: Modifier = Modifier,
    onTagsChanged: (DriveEntity, String) -> Unit = { _, _ -> },
    onReplay: (DriveEntity) -> Unit = {},
    onCompare: (DriveEntity) -> Unit = {},
    onBatchExport: (List<DriveEntity>) -> Unit = {}
) {
    val accent = LocalThemeAccent.current

    // Multi-select mode
    var multiSelectMode by remember { mutableStateOf(false) }
    val multiSelected = remember { mutableStateListOf<Long>() }

    Column(modifier.background(Bg).padding(horizontal = Tokens.PagePad, vertical = 8.dp)) {
        // Header with optional batch export controls
        if (multiSelectMode) {
            Row(
                Modifier.fillMaxWidth().padding(bottom = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                MonoText("${multiSelected.size} SELECTED", 11.sp, accent, FontWeight.Bold)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(
                        Modifier.clip(RoundedCornerShape(6.dp))
                            .background(accent)
                            .clickable {
                                val selected = drives.filter { it.id in multiSelected }
                                if (selected.isNotEmpty()) onBatchExport(selected)
                                multiSelectMode = false
                                multiSelected.clear()
                            }
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        MonoText("EXPORT", 10.sp, Bg, FontWeight.Bold)
                    }
                    Box(
                        Modifier.clip(RoundedCornerShape(6.dp))
                            .background(Surf2)
                            .border(Tokens.CardBorder, Brd, RoundedCornerShape(6.dp))
                            .clickable {
                                multiSelectMode = false
                                multiSelected.clear()
                            }
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        MonoText("CANCEL", 10.sp, Mid, FontWeight.Bold)
                    }
                }
            }
        } else {
            SectionLabel(
                "DRIVE HISTORY",
                modifier = Modifier.padding(bottom = 8.dp)
            )
        }

        if (drives.isEmpty()) {
            val ctx = androidx.compose.ui.platform.LocalContext.current
            val autoRecOn = remember { com.openrs.dash.ui.AppSettings.getAutoRecordDrives(ctx) }
            Box(
                Modifier.fillMaxWidth()
                    .instrumentSurface()
                    .padding(horizontal = 20.dp, vertical = 24.dp),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    UIText("No drives recorded yet", 15.sp, Frost, FontWeight.SemiBold)
                    Spacer(Modifier.height(8.dp))
                    InstrumentMeta(
                        if (autoRecOn)
                            "Connect to your car and tap START — or just drive, auto-record is on"
                        else
                            "Connect and tap START, or enable Auto-record in Settings"
                    )
                }
            }
        } else {
            // Group by date
            val grouped = remember(drives) { groupDrivesByDate(drives) }

            var historyVisible by remember { mutableStateOf(false) }
            LaunchedEffect(Unit) { historyVisible = true }

            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                var globalIndex = 0
                grouped.forEach { (dateLabel, groupDrives) ->
                    // Date section header
                    item(key = "header_$dateLabel") {
                        MonoText(
                            dateLabel.uppercase(),
                            9.sp, Dim, FontWeight.Bold,
                            modifier = Modifier.padding(top = 4.dp, bottom = 2.dp)
                        )
                    }

                    groupDrives.forEach { drive ->
                        val index = globalIndex++
                        item(key = drive.id) {
                            val delay = (index * 50).coerceAtMost(400)
                            val itemAlpha by animateFloatAsState(
                                targetValue = if (historyVisible) 1f else 0f,
                                animationSpec = tween(300, delayMillis = delay, easing = EaseOut),
                                label = "driveA$index"
                            )
                            val itemOffsetY by animateDpAsState(
                                targetValue = if (historyVisible) 0.dp else 16.dp,
                                animationSpec = tween(300, delayMillis = delay, easing = EaseOut),
                                label = "driveY$index"
                            )
                            Box(Modifier.graphicsLayer { alpha = itemAlpha; translationY = itemOffsetY.toPx() }) {
                                if (multiSelectMode) {
                                    // Multi-select: checkbox overlay on card
                                    val isChecked = drive.id in multiSelected
                                    Row(
                                        Modifier.fillMaxWidth()
                                            .clip(RoundedCornerShape(10.dp))
                                            .background(if (isChecked) accent.copy(alpha = 0.08f) else Surf)
                                            .border(Tokens.CardBorder, if (isChecked) accent else Brd, RoundedCornerShape(10.dp))
                                            .clickable {
                                                if (isChecked) multiSelected.remove(drive.id)
                                                else multiSelected.add(drive.id)
                                            }
                                            .padding(12.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                                    ) {
                                        Box(
                                            Modifier.size(18.dp)
                                                .clip(RoundedCornerShape(4.dp))
                                                .background(if (isChecked) accent else Surf2)
                                                .border(Tokens.CardBorder, if (isChecked) accent else Brd, RoundedCornerShape(4.dp)),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            if (isChecked) MonoText("\u2713", 11.sp, Bg, FontWeight.Bold)
                                        }
                                        Column(Modifier.weight(1f)) {
                                            val timeFormat = remember { SimpleDateFormat("h:mm a", Locale.getDefault()) }
                                            val displayName = drive.name ?: timeFormat.format(Date(drive.startTime))
                                            MonoText(displayName, 11.sp, Frost, FontWeight.Bold)
                                            val dist = prefs.distance(drive.distanceKm).text
                                            MonoLabel(dist, 9.sp, Dim)
                                        }
                                    }
                                } else {
                                    SwipeDriveCard(
                                        drive = drive,
                                        prefs = prefs,
                                        isSelected = selectedId == drive.id,
                                        onClick = { onSelect(drive) },
                                        onLongClick = {
                                            multiSelectMode = true
                                            multiSelected.clear()
                                            multiSelected.add(drive.id)
                                        },
                                        onSummary = { onSummary(drive) },
                                        onExport = { onExport(drive) },
                                        onDelete = { onDelete(drive) },
                                        onRename = { onRename(drive) },
                                        onTagsChanged = { tags -> onTagsChanged(drive, tags) },
                                        onReplay = { onReplay(drive) },
                                        onCompare = { onCompare(drive) }
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * The delete confirmation's title names the drive (#631, the owner's choice): the history list's date label for its
 * start (today / yesterday / "Nov 27") and its distance in the chosen unit, e.g. "Delete the drive from Nov 27, 12.4 mi?".
 */
internal fun deleteTripTitle(drive: DriveEntity, prefs: UserPrefs, nowMs: Long = System.currentTimeMillis()): String {
    val day = driveDateLabel(drive.startTime, nowMs).let { if (it == "Today" || it == "Yesterday") it.lowercase() else it }
    // No-break spaces keep "Nov 27" and "12.4 mi" whole when the title wraps (font 2.0 split "Nov / 27")
    return "Delete the drive from ${day.replace(' ', NBSP)}, ${prefs.distance(drive.distanceKm).text.replace(' ', NBSP)}?"
}

private const val NBSP = '\u00A0'

/** The delete confirmation's other wording (#631; user-visible, the owner's sign-off on the PR). */
internal const val DELETE_TRIP_TEXT = "Its laps are deleted too. This can't be undone."
internal const val DELETE_TRIP_CONFIRM = "DELETE"
internal const val DELETE_TRIP_CANCEL = "CANCEL"

/**
 * Asks before a swiped drive is deleted (#631): [title] names it ([deleteTripTitle]); only DELETE calls [onConfirm];
 * CANCEL, Back and a tap outside call [onDismiss]. Deleting removes the drive, its points and its laps, with no undo.
 */
@Composable
internal fun DeleteTripDialog(title: String, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Surf,
        title = { UIText(title, 16.sp, Frost, FontWeight.Bold) },
        text = { MonoLabel(DELETE_TRIP_TEXT, 11.sp, Mid) },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) {
                MonoLabel(DELETE_TRIP_CANCEL, 12.sp, Mid, FontWeight.Bold, 0.5.sp)
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm, modifier = Modifier.heightIn(min = 48.dp)) {
                MonoLabel(DELETE_TRIP_CONFIRM, 12.sp, Orange, FontWeight.Bold, 0.5.sp)
            }
        }
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SwipeDriveCard(
    drive: DriveEntity,
    prefs: UserPrefs,
    isSelected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit = {},
    onSummary: () -> Unit,
    onExport: () -> Unit,
    onDelete: () -> Unit,
    onRename: () -> Unit,
    onTagsChanged: (String) -> Unit = {},
    onReplay: () -> Unit = {},
    onCompare: () -> Unit = {}
) {
    // #631: a swipe only asks. The card springs back (the swipe is never accepted) and the drive is deleted only by
    // the dialog's DELETE.
    var confirmDelete by remember { mutableStateOf(false) }
    val dismissState = rememberSwipeToDismissBoxState(
        confirmValueChange = { value ->
            if (value == SwipeToDismissBoxValue.EndToStart) confirmDelete = true
            false
        }
    )
    if (confirmDelete) {
        DeleteTripDialog(
            title = deleteTripTitle(drive, prefs),
            onConfirm = { confirmDelete = false; onDelete() },
            onDismiss = { confirmDelete = false }
        )
    }

    SwipeToDismissBox(
        state = dismissState,
        enableDismissFromStartToEnd = false,
        // #772: HISTORY is reachable while a drive records; the drive being recorded is never deleted from its card
        enableDismissFromEndToStart = drive.endTime != 0L,
        backgroundContent = {
            // Only while the card is moving: at rest the label sat under the card, where TalkBack and the fit audit
            // still found it (#772)
            if (dismissState.dismissDirection == SwipeToDismissBoxValue.EndToStart) Box(
                Modifier.fillMaxSize()
                    .clip(RoundedCornerShape(10.dp))
                    .background(Orange.copy(alpha = 0.15f))
                    .padding(end = 16.dp),
                contentAlignment = Alignment.CenterEnd
            ) {
                MonoText("DELETE", 11.sp, Orange, FontWeight.Bold)
            }
        }
    ) {
        DriveCard(
            drive = drive,
            prefs = prefs,
            isSelected = isSelected,
            onClick = onClick,
            onLongClick = onLongClick,
            onSummary = onSummary,
            onExport = onExport,
            onRename = onRename,
            onTagsChanged = onTagsChanged,
            onReplay = onReplay,
            onCompare = onCompare,
            onDeleteRequest = { confirmDelete = true }
        )
    }
}

@Composable
private fun DriveCard(
    drive: DriveEntity,
    prefs: UserPrefs,
    isSelected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit = {},
    onSummary: () -> Unit,
    onExport: () -> Unit,
    onRename: () -> Unit,
    onTagsChanged: (String) -> Unit = {},
    onReplay: () -> Unit = {},
    onCompare: () -> Unit = {},
    onDeleteRequest: () -> Unit = {}
) {
    val context = LocalContext.current
    val accent = LocalThemeAccent.current
    val timeFormat = remember { SimpleDateFormat("h:mm a", Locale.getDefault()) }
    val durationStr = driveDurationLabel(drive)
    val isActive = drive.endTime == 0L

    // Animate selection transitions so the card visually "lifts" into focus
    // instead of snapping — matches the premium feel of the rest of the app.
    // Design pass: the instrument surface like every other panel; selection = an accent edge.
    val borderColor by animateColorAsState(
        if (isSelected) accent else Color.Transparent,
        tween(250), label = "driveCardBrd"
    )

    @OptIn(ExperimentalFoundationApi::class)
    Column(
        Modifier
            .fillMaxWidth()
            .instrumentSurface()
            .border(1.5.dp, borderColor, RoundedCornerShape(Tokens.CardRadius))
            .clip(RoundedCornerShape(Tokens.CardRadius))
            .combinedClickable(onClick = { onClick() }, onLongClick = { onLongClick() })
            .animateContentSize(tween(250, easing = EaseOut))
            .padding(start = 14.dp, end = 14.dp, top = 2.dp, bottom = 12.dp)
    ) {
        // Header: name/time + status badges, then the duration in its own slot and the "⋯" actions menu (#772). The name
        // and badges flow onto more lines at large fonts; the duration and ⋯ never move into them.
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            @OptIn(ExperimentalLayoutApi::class)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically),
                itemVerticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.weight(1f).padding(vertical = 10.dp)
            ) {
                // Drive name or time
                val displayName = drive.name ?: timeFormat.format(Date(drive.startTime))
                UIText(
                    displayName, 14.sp, Frost, FontWeight.SemiBold,
                    modifier = Modifier.clickable { onRename() }
                )

                // Badges only for states worth noticing — every finished drive used to say COMPLETE
                // (green) and the intensity score was coloured on bands that aren't limits.
                if (isActive) CardBadge("ACTIVE", Orange)
                if (!drive.hasGps) CardBadge("NO GPS", Dim)
                // ≥ 95 % of the critical limit saved with the drive — the summary's TEMP FLAG lines (DriveThermalReview)
                val thermalFlag = remember(drive.thermalPeaksJson) { DriveThermalReview.from(drive.thermalPeaksJson).flagged }
                if (thermalFlag) CardBadge("TEMP", Warn)
                if (drive.aggressionScore > 0) CardBadge("SCORE ${drive.aggressionScore}", Mid)
            }

            Spacer(Modifier.width(8.dp))
            androidx.compose.material3.Text(
                durationStr, fontSize = 12.sp, fontFamily = ShareTechMono, color = textColor(Mid),
                fontWeight = FontWeight.Medium, maxLines = 1, softWrap = false
            )
            DriveCardMenu(
                drive = drive,
                onSummary = onSummary, onExport = onExport, onRename = onRename, onReplay = onReplay,
                onCompare = onCompare, onTagsChanged = onTagsChanged, onDelete = onDeleteRequest,
                modifier = Modifier.offset(x = 10.dp)
            )
        }

        Spacer(Modifier.height(2.dp))

        // Peaks — one readout row with units (was 7 sp captions over unlabelled 9 sp numbers)
        val cells = buildList {
            if (drive.hasGps && drive.distanceKm > 0) add("DIST" to prefs.distance(drive.distanceKm).text)
            if (drive.maxSpeedKph > 0) add("TOP" to prefs.speed(drive.maxSpeedKph).text)
            if (drive.peakRpm > 0) add("RPM" to "${drive.peakRpm}")
            // Named by the peak's own source (#207) — a genuine 0 shows; no reading doesn't; older drives: as recorded
            val peak = com.openrs.dash.data.StoredBoost.drivePeak(drive)
            peak.psiOrNull?.let { psi -> add(peak.label to prefs.boostPsi(psi).text) }
            if (drive.peakLateralG > 0) add("LAT G" to "%.2f g".format(drive.peakLateralG))
        }
        // #772: the readings wrap onto a second line rather than run together at large fonts; each value stays whole
        @OptIn(ExperimentalLayoutApi::class)
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            cells.forEach { (label, value) ->
                Column(Modifier.widthIn(min = 44.dp)) {
                    InstrumentLabel(label)
                    Spacer(Modifier.height(2.dp))
                    DataNum(value, 14.sp, Frost, oneLine = true)
                }
            }
        }

        // Route thumbnail (or GPS dot fallback)
        if (drive.hasGps && drive.distanceKm > 0) {
            Spacer(Modifier.height(4.dp))
            val thumbFile = remember(drive.id) {
                RouteThumbnail.getCached(context, drive.id)
            }
            if (thumbFile != null) {
                val bitmap = remember(thumbFile) {
                    android.graphics.BitmapFactory.decodeFile(thumbFile.absolutePath)
                }
                if (bitmap != null) {
                    androidx.compose.foundation.Image(
                        bitmap = bitmap.asImageBitmap(),
                        contentDescription = "Route preview",
                        modifier = Modifier.height(40.dp)
                            .clip(RoundedCornerShape(4.dp))
                            .border(Tokens.CardBorder, Brd, RoundedCornerShape(4.dp))
                    )
                }
            }
        }

        // Export + Rename buttons when selected — animate in/out with the card
        // expand so the transition reads as a smooth reveal, not a hard pop.
        AnimatedVisibility(
            visible = isSelected,
            enter = fadeIn(tween(200)) + expandVertically(tween(250, easing = EaseOut)),
            exit = fadeOut(tween(120)) + shrinkVertically(tween(200, easing = EaseIn))
        ) {
            Column {
                // Tag chips
                Spacer(Modifier.height(10.dp))
                val activeTags = remember(drive.tags) {
                    drive.tags.split(",").filter { it.isNotBlank() }.toMutableStateList()
                }
                val allTags = listOf("TRACK", "COMMUTE", "CRUISE", "SPIRITED", "RAIN")
                @OptIn(ExperimentalLayoutApi::class)
                FlowRow(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    allTags.forEach { tag ->
                        val active = tag in activeTags
                        Box(
                            Modifier.clip(RoundedCornerShape(4.dp))
                                .background(
                                    if (active) accent.copy(alpha = 0.2f)
                                    else Surf3.copy(alpha = 0.5f)
                                )
                                .border(
                                    Tokens.CardBorder,
                                    if (active) accent.copy(alpha = 0.5f) else Brd,
                                    RoundedCornerShape(4.dp)
                                )
                                .clickable {
                                    if (active) activeTags.remove(tag) else activeTags.add(tag)
                                    onTagsChanged(activeTags.joinToString(","))
                                }
                                .heightIn(min = 32.dp)
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            MonoLabel(
                                tag, 10.sp,
                                if (active) actionInk(accent) else Dim
                            )
                        }
                    }
                }

                Spacer(Modifier.height(10.dp))
                // Actions: SUMMARY / REPLAY (look at the drive) take the accent; SHARE / RENAME / COMPARE are
                // neutral. REPLAY used to be amber, which reads as a warning. 44 dp tall (were 36).
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (drive.endTime > 0) CardAction("SUMMARY", primary = true, Modifier.weight(1f), onSummary)
                    CardAction("EXPORT", primary = false, Modifier.weight(1f), onExport)
                    CardAction("RENAME", primary = false, Modifier.weight(1f), onRename)
                }
                if (drive.endTime > 0 && drive.hasGps) {
                    Spacer(Modifier.height(4.dp))   // 48 dp touch rows 4 dp apart = 8 dp between the 44 dp buttons
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CardAction("REPLAY", primary = true, Modifier.weight(1f), onReplay)
                        CardAction("COMPARE", primary = false, Modifier.weight(1f), onCompare)
                    }
                }
            }
        }
    }
}

/** The drive card's actions menu's spoken name (#772; user-visible to TalkBack, the owner's sign-off on the PR). */
internal const val DRIVE_ACTIONS_LABEL = "Drive actions"
private val DRIVE_TAGS = listOf("TRACK", "COMMUTE", "CRUISE", "SPIRITED", "RAIN")

/**
 * The visible "⋯" on every drive card (#772): one menu with every action the card's gestures reach (a tap shows
 * SUMMARY / EXPORT / RENAME / REPLAY / COMPARE and the tags, a swipe deletes), in the owner's order. Items that the
 * selected card would not offer are left out the same way (SUMMARY / REPLAY need an ended drive, REPLAY / COMPARE GPS);
 * the drive still recording has no DELETE. Tags toggle in place and keep the menu open; DELETE asks ([DeleteTripDialog]).
 */
@Composable
private fun DriveCardMenu(
    drive: DriveEntity,
    onSummary: () -> Unit,
    onExport: () -> Unit,
    onRename: () -> Unit,
    onReplay: () -> Unit,
    onCompare: () -> Unit,
    onTagsChanged: (String) -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val accent = LocalThemeAccent.current
    var open by remember { mutableStateOf(false) }
    // The menu is a popup window: like every modal inside TRIP it shows only while TRIP is seen (recorder-trip rule;
    // TripPage caps its lifecycle below STARTED when hidden), and leaving TRIP closes it
    val seen = LocalLifecycleOwner.current.lifecycle.currentStateAsState().value.isAtLeast(Lifecycle.State.STARTED)
    LaunchedEffect(seen) { if (!seen) open = false }
    val ended = drive.endTime > 0
    Box(modifier) {
        Box(
            Modifier.size(48.dp)
                .clip(CircleShape)
                .clickable(role = androidx.compose.ui.semantics.Role.Button, onClickLabel = "open") { open = true }
                .semantics { contentDescription = DRIVE_ACTIONS_LABEL },
            contentAlignment = Alignment.Center
        ) {
            MonoText("\u22EF", 20.sp, Mid, FontWeight.Bold, modifier = Modifier.clearAndSetSemantics {})
        }
        androidx.compose.material3.DropdownMenu(
            expanded = open && seen,
            onDismissRequest = { open = false },
            containerColor = Surf2,
        ) {
            @Composable fun item(label: String, color: Color = Frost, action: () -> Unit) =
                androidx.compose.material3.DropdownMenuItem(
                    text = { MonoText(label, 13.sp, color, FontWeight.Bold) },
                    onClick = { open = false; action() },
                    modifier = Modifier.heightIn(min = 48.dp)
                )
            if (ended) item("SUMMARY", action = onSummary)
            item("EXPORT", action = onExport)
            item("RENAME", action = onRename)
            if (ended && drive.hasGps) item("REPLAY", action = onReplay)
            if (ended && drive.hasGps) item("COMPARE", action = onCompare)
            androidx.compose.material3.HorizontalDivider(color = Brd)
            val activeTags = remember(drive.tags) { drive.tags.split(",").filter { it.isNotBlank() }.toMutableStateList() }
            DRIVE_TAGS.forEach { tag ->
                val on = tag in activeTags
                androidx.compose.material3.DropdownMenuItem(
                    text = { MonoText(tag, 13.sp, if (on) actionInk(accent) else Mid, FontWeight.Bold) },
                    leadingIcon = { MonoText(if (on) "\u2713" else " ", 13.sp, actionInk(accent), FontWeight.Bold,
                        modifier = Modifier.width(14.dp).clearAndSetSemantics {}) },
                    onClick = {
                        if (on) activeTags.remove(tag) else activeTags.add(tag)
                        onTagsChanged(activeTags.joinToString(","))
                    },
                    modifier = Modifier.heightIn(min = 48.dp).semantics {
                        role = androidx.compose.ui.semantics.Role.Checkbox
                        toggleableState = androidx.compose.ui.state.ToggleableState(on)
                    }
                )
            }
            if (ended) {
                androidx.compose.material3.HorizontalDivider(color = Brd)
                item("DELETE", Orange, onDelete)
            }
        }
    }
}

/** Small status chip on a drive card (tinted surface, 10 sp). */
@Composable
private fun CardBadge(text: String, color: Color) {
    Box(
        Modifier.clip(RoundedCornerShape(5.dp))
            .background(color.copy(alpha = pillBgAlpha(0.12f)))
            .padding(horizontal = 6.dp, vertical = 2.dp)
    ) { MonoLabel(text, 10.sp, color, FontWeight.Bold) }
}

/**
 * Drive card action: a 44 dp visible button (accent-tinted primary or neutral) centred in a 48 dp-tall touch
 * area that spans the button's full width. Rows sit 4 dp apart, so touch areas never overlap and the visible
 * buttons keep an 8 dp gap.
 */
@Composable
private fun CardAction(label: String, primary: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val accent = LocalThemeAccent.current
    val shape = RoundedCornerShape(8.dp)
    val interaction = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    Box(
        modifier.heightIn(min = 48.dp)
            .clickable(interactionSource = interaction, indication = null, onClickLabel = label.lowercase()) { onClick() },
        contentAlignment = Alignment.Center
    ) {
        Box(
            Modifier.fillMaxWidth().height(44.dp)
                .clip(shape)
                .background(if (primary) accent.copy(alpha = pillBgAlpha(0.14f)) else Surf3.copy(alpha = 0.6f), shape)
                .border(Tokens.CardBorder, if (primary) accent.copy(alpha = borderAlpha(0.5f)) else Brd.copy(alpha = borderAlpha(0.6f)), shape)
                .indication(interaction, androidx.compose.material3.ripple()),
            contentAlignment = Alignment.Center
        ) { MonoText(label, 12.sp, if (primary) actionInk(accent) else Mid, FontWeight.Bold) }
    }
}

// ═══════════════════════════════════════════════════════════════════════════
// Helpers
// ═══════════════════════════════════════════════════════════════════════════

/**
 * The duration a drive's row and the selected-drive overlay show: "Active" only for an open drive, whose marker is
 * `endTime == 0`. A closed drive reads its duration, "0:00" when it has none (a drive closed at launch with no stored
 * points ends at its start, #262 / #325).
 */
internal fun driveDurationLabel(drive: DriveEntity): String =
    if (drive.endTime == 0L) ACTIVE_LABEL else formatDuration(drive.endTime - drive.startTime)

private const val ACTIVE_LABEL = "Active"

/** A duration as m:ss or h:mm:ss; zero or less reads "0:00" (#325: no duration is never "Active"). */
private fun formatDuration(ms: Long): String {
    if (ms <= 0) return "0:00"
    val secs = ms / 1000
    val h = secs / 3600
    val m = (secs % 3600) / 60
    val s = secs % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}

private fun groupDrivesByDate(drives: List<DriveEntity>): List<Pair<String, List<DriveEntity>>> {
    // The preview's sample drives are dated from the preview's clock (fixed in the screenshot goldens, #772)
    val now = if (drives.any { it.id < 0 }) TripPreview.now() else System.currentTimeMillis()
    return drives.groupBy { drive -> driveDateLabel(drive.startTime, now) }.toList()
}

/** The history list's date label for a drive's start: "Today", "Yesterday", else "MMM d" ("Nov 27"). */
internal fun driveDateLabel(startMs: Long, nowMs: Long): String {
    val today = Calendar.getInstance().apply { timeInMillis = nowMs }
    val yesterday = Calendar.getInstance().apply { timeInMillis = nowMs; add(Calendar.DAY_OF_YEAR, -1) }
    val cal = Calendar.getInstance().apply { timeInMillis = startMs }
    return when {
        isSameDay(cal, today) -> "Today"
        isSameDay(cal, yesterday) -> "Yesterday"
        else -> SimpleDateFormat("MMM d", Locale.getDefault()).format(Date(startMs))
    }
}

private fun isSameDay(a: Calendar, b: Calendar): Boolean =
    a.get(Calendar.YEAR) == b.get(Calendar.YEAR) &&
    a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR)

/** What the SET S/F chip reads when SET S/F is refused for lack of a fresh fix (#311), and for how long. */
internal const val SF_NO_FIX_CUE = "NO GPS"
internal const val SF_CUE_MS = 2_000L

/**
 * The SET S/F chip's refusal cue (#311). A plain class, no Compose state (see android-general.md): TRIP mirrors it in
 * its own state. A refusal starts a [SF_CUE_MS] window; a refusal inside the window neither restarts nor extends it.
 */
internal class SfCue(private val windowMs: Long = SF_CUE_MS) {
    private var shownAtMs = Long.MIN_VALUE
    fun isShowing(nowMs: Long): Boolean = shownAtMs != Long.MIN_VALUE && nowMs - shownAtMs in 0 until windowMs
    fun remainingMs(nowMs: Long): Long = if (isShowing(nowMs)) windowMs - (nowMs - shownAtMs) else 0L
    /** A refused tap at [nowMs]: true if it started the cue, false if one is already showing. */
    fun onRefused(nowMs: Long): Boolean {
        if (isShowing(nowMs)) return false
        shownAtMs = nowMs
        return true
    }
}

/**
 * TRIP's map chip text for [label] (#316 D-B): the first line and, for a pause with a reason, the reason on a second line
 * in the same chip, so the chip is no wider than plain PAUSED. REC, STARTING and a hand pause are one line.
 */
internal fun chipLines(label: com.openrs.dash.data.DriveLabel): Pair<String, String?> {
    val parts = label.text.split(" · ", limit = 2)
    return parts[0] to parts.getOrNull(1)
}

/** How long a refused START shows its reason on the START button (#316, SPEC story 9), as the S/F chip's cue. */
internal const val START_CUE_MS = SF_CUE_MS

/** What the START button reads for [r] while the refusal cue shows (#316). */
internal fun startRefusalText(r: com.openrs.dash.data.Refusal): String = when (r) {
    com.openrs.dash.data.Refusal.DEMO       -> "DEMO — NOT RECORDED"
    com.openrs.dash.data.Refusal.DRIVE_OPEN -> "DRIVE ALREADY OPEN"
    com.openrs.dash.data.Refusal.STARTING   -> "ALREADY STARTING"
    else                                    -> "NOT STARTED"
}

/**
 * The START button's refusal cue (#316): the reason of a refused START for [START_CUE_MS]. A plain class, no Compose
 * state (see android-general.md): TRIP mirrors it in its own state. A refusal inside the window neither restarts nor
 * extends it, and the first reason stays.
 */
internal class StartCue(windowMs: Long = START_CUE_MS) {
    private val timing = SfCue(windowMs)
    private var reason: com.openrs.dash.data.Refusal? = null
    fun remainingMs(nowMs: Long): Long = timing.remainingMs(nowMs)
    /** The button's text while the cue shows, else null (the button reads START). */
    fun text(nowMs: Long): String? = reason?.takeIf { timing.isShowing(nowMs) }?.let(::startRefusalText)
    fun onRefused(r: com.openrs.dash.data.Refusal, nowMs: Long) { if (timing.onRefused(nowMs)) reason = r }
}

/** TRIP's START tap at [nowMs]: runs [start] (the recorder's START), and a refusal shows its reason on the button. */
internal fun onStartTapped(
    start: () -> com.openrs.dash.data.CommandResult, cue: StartCue, nowMs: Long,
): com.openrs.dash.data.CommandResult = start().also { if (it is com.openrs.dash.data.CommandResult.Refused) cue.onRefused(it.reason, nowMs) }

/**
 * TRIP's SET S/F tap at [nowMs]: the line at the drive's fresh fix ([DriveRecorder.setStartFinishHere]), or, when there
 * is none, the chip's [cue]. Returns whether the line was set.
 */
internal fun onSetStartFinish(recorder: com.openrs.dash.service.DriveRecorder, cue: SfCue, nowMs: Long): Boolean =
    recorder.setStartFinishHere().also { placed -> if (!placed) cue.onRefused(nowMs) }

/**
 * One idle fetch for TRIP's dot: the platform's last-known fix and the moment it was ASKED for (#311). The stamp is
 * taken before the call, so a drive that starts while the call is in flight makes this fix older than that drive, and
 * [tripDot] does not draw it after the drive's STOP.
 */
internal suspend fun idleFetch(
    recorder: com.openrs.dash.service.DriveRecorder, nowMs: () -> Long = System::currentTimeMillis,
): Pair<android.location.Location, Long>? {
    val askedAt = nowMs()
    val loc = recorder.getLastKnownLocation() ?: return null
    return loc to askedAt
}

/** TRIP's live ALT / HDG / GPS-accuracy texts, and the accuracy in metres for the dot's colour. */
internal data class FixReadout(val alt: String?, val hdg: String?, val accuracy: String, val accuracyM: Float?)

/**
 * The readout while [state] records ([speedKph]: the car's, heading only above 5 km/h). Only a current fix is shown
 * (DriveRecorder.currentFix, at most 2 s old): in a GPS gap, and before the drive's first fix, it reads "—" with no
 * accuracy dot, until a fresh fix arrives (#318, the owner's "hide").
 */
internal fun fixReadout(state: DriveState, speedKph: Double, p: UserPrefs, nowMs: Long): FixReadout? {
    if (!state.isRecording) return null
    val fix = com.openrs.dash.service.DriveRecorder.currentFix(state, nowMs) ?: return FixReadout("ALT —", "HDG —", "±—", null)
    // Altitude and accuracy in the altitude unit (#464); the fix gives metres
    val alt = if (fix.hasAltitude()) "ALT " + p.altitudeM(fix.altitude).text else null
    val hdg = if (fix.hasBearing() && speedKph > 5) "HDG ${fix.bearing.toInt()}°" else null
    val acc = p.altitudeM(fix.accuracy.toDouble())
    return FixReadout(alt, hdg, "±${acc.value}${acc.unit}", fix.accuracy)
}

/**
 * The position TRIP's live map draws its dot at (#311, owner's option a). While recording: only the drive's own fix while
 * it is current (at most 2 s old, #318), so no dot until its first one or in a GPS gap. Otherwise: the one-shot idle fetch, but only if TRIP fetched it ([idleFetchedAtMs],
 * app wall clock) after the last drive started; a fetch from before that drive is not where the car is. STOP clears
 * the drive's position, so with TRIP left open there is no dot after STOP until TRIP is opened idle again.
 */
internal fun tripDot(
    state: DriveState, idle: android.location.Location?, idleFetchedAtMs: Long, nowMs: Long = System.currentTimeMillis(),
): android.location.Location? =
    if (state.isRecording) com.openrs.dash.service.DriveRecorder.currentFix(state, nowMs)
    // Strictly after: a fetch asked for in the drive's start millisecond cannot be shown to be after it, and the safe
    // answer is no dot (a pre-drive position drawn as current is what #311 removes)
    else idle?.takeIf { idleFetchedAtMs > state.startTime }

/**
 * TRIP's wheel-speed panel: (label, shown value, slip in km/h) per cell. Slip shows in the speed unit (#464); its
 * colour bands compare the stored km/h (the third value), so they fire at the same physical slip in either unit.
 * Wheel speeds carry 0.0 there: they take no band. Offline cells all read [placeholder].
 */
internal fun wheelSpeedCells(
    vs: VehicleState,
    prefs: UserPrefs,
    live: Boolean,
    showSlipDelta: Boolean,
    placeholder: String,
): List<Triple<String, String, Double>> = when {
    !live -> listOf("FL", "FR", "RL", "RR").map { Triple(it, placeholder, 0.0) }
    showSlipDelta -> {
        val frontAvg = (vs.wheelSpeedFL + vs.wheelSpeedFR) / 2.0
        val rearAvg = (vs.wheelSpeedRL + vs.wheelSpeedRR) / 2.0
        val leftAvg = (vs.wheelSpeedFL + vs.wheelSpeedRL) / 2.0
        val rightAvg = (vs.wheelSpeedFR + vs.wheelSpeedRR) / 2.0
        listOf(
            "F-R" to kotlin.math.abs(frontAvg - rearAvg),
            "L-R" to kotlin.math.abs(leftAvg - rightAvg),
            "FL-RL" to kotlin.math.abs(vs.wheelSpeedFL - vs.wheelSpeedRL),
            "FR-RR" to kotlin.math.abs(vs.wheelSpeedFR - vs.wheelSpeedRR),
        ).map { (l, kph) -> Triple(l, prefs.speedDelta(kph).value, kph) }
    }
    else -> listOf(
        Triple("FL", prefs.displaySpeed(vs.wheelSpeedFL), 0.0), Triple("FR", prefs.displaySpeed(vs.wheelSpeedFR), 0.0),
        Triple("RL", prefs.displaySpeed(vs.wheelSpeedRL), 0.0), Triple("RR", prefs.displaySpeed(vs.wheelSpeedRR), 0.0),
    )
}

/** TRIP's live DTE line: the range from the drive's own average, or "—" and "learning" until there is one. */
internal fun dteText(dteKm: Double, prefs: com.openrs.dash.ui.UserPrefs): String =
    if (dteKm > 0) "DTE ${prefs.range(dteKm).text}" else "DTE — ${com.openrs.dash.ui.RANGE_LEARNING}"
