package com.openrs.dash.ui

import com.openrs.dash.ui.units.distance
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.Bundle
import android.os.IBinder

import android.Manifest
import android.annotation.SuppressLint
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.ui.draw.drawBehind
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.runtime.*
import androidx.lifecycle.lifecycleScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.sp
import com.openrs.dash.OpenRSDashApp
import com.openrs.dash.R
import com.openrs.dash.data.DriveMode
import com.openrs.dash.data.EscStatus
import com.openrs.dash.data.VehicleState
import com.openrs.dash.demo.DemoMode
import com.openrs.dash.demo.DemoScenario
import com.openrs.dash.service.CanDataService
import com.openrs.dash.ui.anim.EdgeShiftLight
import com.openrs.dash.ui.Tokens.CardBorder
import com.openrs.dash.ui.anim.bloomGlow
import com.openrs.dash.ui.anim.connectionPulse

import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource
import com.openrs.dash.ui.anim.pressClick
import com.openrs.dash.ui.trip.TripPage
import com.openrs.dash.update.UpdateManager
import kotlinx.coroutines.launch
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics

// ═══════════════════════════════════════════════════════════════════════════
// ACTIVITY
// ═══════════════════════════════════════════════════════════════════════════
class MainActivity : ComponentActivity() {
    // UI timing (#421): each drawn frame's duration goes to the export, counted to the settled tab, on a thread of its own
    // so nothing is added to the main thread. Counted only while a connection's session runs.
    @Volatile private var frameTab = 0
    private var frameThread: android.os.HandlerThread? = null
    private val frameListener = android.view.Window.OnFrameMetricsAvailableListener { _, metrics, _ ->
        if (com.openrs.dash.diagnostics.DiagnosticLogger.uiTimingCounting) {
            com.openrs.dash.diagnostics.DiagnosticLogger.frameTimes.frame(frameTab,
                metrics.getMetric(android.view.FrameMetrics.TOTAL_DURATION))
        }
    }

    private var service: CanDataService? = null
    private val conn = object : ServiceConnection {
        override fun onServiceConnected(n: ComponentName, b: IBinder) {
            service = (b as CanDataService.LocalBinder).getService()
            service?.onActivityBound()
            pendingDemo?.let { applyDemoExtra(it) }
            pendingDemo = null
        }
        override fun onServiceDisconnected(n: ComponentName) { service = null }
    }

    /**
     * Debug builds: `--es demo idle|driving|warning|loss|off` on the launch intent enters,
     * switches or leaves demo mode (root CLAUDE.md → Build). Held until the service binds.
     * `at:<seconds>` replays the current scenario and pauses at that time (screenshot frames);
     * `collapse` / `expand` fold the control strip into the header DEMO pill.
     */
    private var pendingDemo: String? = null

    private fun handleDemoIntent(intent: Intent?) {
        if (!DemoMode.AVAILABLE) return
        val arg = intent?.getStringExtra("demo")?.lowercase() ?: return
        intent.removeExtra("demo")
        if (service == null) {
            pendingDemo = arg
            // Service not bound yet — keep its startup auto-connect off the adapter.
            if (arg !in setOf("off", "exit", "pause", "reset", "collapse", "expand") && !arg.startsWith("at:"))
                DemoMode.launchRequested = true
        } else applyDemoExtra(arg)
    }

    private fun applyDemoExtra(arg: String) {
        val svc = service ?: return
        if (arg.startsWith("at:")) {
            arg.removePrefix("at:").toDoubleOrNull()?.let { DemoMode.playTo((it * 1000).toLong()) }
            return
        }
        val scenario = when (arg) {
            "idle"                -> DemoScenario.IDLE
            "driving", "drive"    -> DemoScenario.DRIVING
            "warning", "warn"     -> DemoScenario.WARNING
            "loss", "connection"  -> DemoScenario.CONNECTION_LOSS
            "cooldown", "cool"    -> DemoScenario.COOLDOWN
            "launch", "lc"        -> DemoScenario.LAUNCH
            "pause"               -> { DemoMode.togglePause(); return }
            "reset"               -> { DemoMode.reset(); return }
            "off", "exit"         -> { svc.exitDemoMode(); return }
            "collapse"            -> { DemoMode.setControlsCollapsed(true); return }
            "expand"              -> { DemoMode.setControlsCollapsed(false); return }
            else                  -> {
                DemoMode.launchRequested = false
                android.util.Log.w("DEMO", "Unknown demo extra '$arg'"); return
            }
        }
        svc.enterDemoMode(scenario)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleDemoIntent(intent)
        handleTripPreviewIntent(intent)
    }

    /** Debug builds: `--es trippreview history|selected|recording|paused|summary|off` — TRIP sample states (TripPreview). */
    private fun handleTripPreviewIntent(intent: Intent?) {
        if (!com.openrs.dash.demo.TripPreview.AVAILABLE) return
        val arg = intent?.getStringExtra("trippreview")?.lowercase() ?: return
        intent.removeExtra("trippreview")
        if (!com.openrs.dash.demo.TripPreview.apply(arg)) android.util.Log.w("DEMO", "Unknown trippreview extra '$arg'")
    }
    // Lint's fragment-version check targets FragmentActivity (request-code collisions with
    // fragment < 1.3.0). MainActivity is a ComponentActivity, so it doesn't apply.
    @SuppressLint("InvalidFragmentVersionForActivityResult")
    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { startSvc() }

    /** Re-applies edge-to-edge with status/nav bar icon tint matching the current ThemeMode. */
    private fun applySystemBarStyle() {
        val transparent = android.graphics.Color.TRANSPARENT
        val style = if (isDayModeNow()) {
            androidx.activity.SystemBarStyle.light(transparent, transparent)
        } else {
            androidx.activity.SystemBarStyle.dark(transparent)
        }
        enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        StartupTrace.mark("MainActivity.onCreate start")
        super.onCreate(savedInstanceState)

        UserPrefsStore.load(this)
        setThemeMode(runCatching { ThemeMode.valueOf(AppSettings.getThemeMode(this)) }
            .getOrDefault(ThemeMode.NIGHT))
        applySystemBarStyle()
        setClassicFonts(AppSettings.getClassicFonts(this))

        // First run (#773): saved before What's New can write a last-seen version on a fresh install
        AppSettings.isSetupDone(this)
        // Nothing is asked at launch but Bluetooth's, for a saved Bluetooth connection that lacks it (auto-connect needs
        // it). Notifications are asked at the first connect and location at the first TRIP START, each with one line
        // of why (#773).
        val perms = mutableListOf<String>()
        if (AppSettings.getConnectionMethod(this) == "BLUETOOTH" && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
                .filter { checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED }
                .let(perms::addAll)
        }
        if (perms.isEmpty()) startSvc() else permLauncher.launch(perms.toTypedArray())
        handleDemoIntent(intent)
        handleTripPreviewIntent(intent)
        // Opening presentation: once per app task (#213) — a cold launch or a new task after Recents dismissal, even with
        // the process kept alive; never after rotation (saved state) or when an existing task is resumed / recreated.
        // Back is the system's: moved to the back → same task, no replay; task removed → the next launch is a new task.
        val showOpening = OpeningState.shouldShow(savedInstanceState != null, taskId)
        OpeningState.shownForTask = taskId
        if (showOpening) OpeningState.splashGone = kotlinx.coroutines.CompletableDeferred()
        // API 31+: the system splash is just the composition's background colour — take it away with no exit
        // animation once the first frame (the composition) is drawn. The splash covers the app until this runs, so
        // the opening waits for it before composing the dashboard (that long frame would otherwise hold the splash
        // — and hide the composition — for ~1.5 s on a cold start).
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) splashScreen.setOnExitAnimationListener {
            it.remove(); StartupTrace.mark("system splash removed"); OpeningState.splashGone.complete(Unit)
        } else OpeningState.splashGone.complete(Unit)
        if (!showOpening) OpeningState.splashGone.complete(Unit)   // nothing to wait for (resume / recreation)

        startFrameTiming()
        StartupTrace.mark("setContent")
        setContent {
            val vs          by OpenRSDashApp.instance.vehicleState.collectAsState()
            val prefs       by UserPrefsStore.prefs.collectAsState()
            val debugLines  by OpenRSDashApp.instance.debugLines.collectAsState()
            val requestCaptureOn by com.openrs.dash.can.RequestCapture.shared.on.collectAsState()   // #209 Step B
            val driveState  by OpenRSDashApp.instance.driveState.collectAsState()
            val fwLabel     by OpenRSDashApp.instance.firmwareVersionLabel.collectAsState()   // #642 start-stop command
            // Debug TRIP preview: the header's REC / PAUSED indicator shows the sample recording too (nothing records)
            val tripPreview by com.openrs.dash.demo.TripPreview.mode.collectAsState()
            val headerDriveState = remember(tripPreview) {
                when (tripPreview) {
                    com.openrs.dash.demo.TripPreview.Mode.RECORDING -> com.openrs.dash.demo.TripPreview.driveState(paused = false)
                    com.openrs.dash.demo.TripPreview.Mode.PAUSED -> com.openrs.dash.demo.TripPreview.driveState(paused = true)
                    else -> null
                }
            } ?: driveState
            val pagerState  = rememberPagerState(pageCount = { 5 })
            LaunchedEffect(pagerState) { snapshotFlow { pagerState.settledPage }.collect {
                frameTab = it
                com.openrs.dash.diagnostics.DiagnosticLogger.settledPage = it   // #630: the tab each FPS sample names
            } }   // #421
            val selectedTab by remember { derivedStateOf { pagerState.currentPage } }
            var mapTouched  by remember { mutableStateOf(false) }
            val hazeState   = remember { HazeState() }
            var settingsOpen    by remember { mutableStateOf(false) }
            var settingsAtConnection by remember { mutableStateOf(false) }
            var showCustomDash  by remember { mutableStateOf(false) }
            var stageOpen       by remember { mutableStateOf(false) }
            // The Mode stage's first-use hint: the closed header control breathes until the stage has been opened twice
            val appCtx = androidx.compose.ui.platform.LocalContext.current
            var stageOpens      by remember { mutableIntStateOf(ModeStageHints.opens(appCtx)) }
            var stageTip        by remember { mutableStateOf(false) }
            // The tip follows a close only: the first composition (closed) is not one, so a cold start shows no tip
            var stageWasOpen    by remember { mutableStateOf(false) }
            LaunchedEffect(stageOpen) {
                if (stageOpen) { ModeStageHints.noteOpened(appCtx); stageOpens++; stageWasOpen = true }
                else if (stageWasOpen && stageOpens in 1..ModeStageHints.LEARNED) { stageTip = true; kotlinx.coroutines.delay(3_000); stageTip = false }
            }
            val isFw            by OpenRSDashApp.instance.isOpenRsFirmware.collectAsState()
            val demo            by DemoMode.status.collectAsState()
            val demoCollapsed   by DemoMode.controlsCollapsed.collectAsState()
            val linkPhase       by OpenRSDashApp.instance.linkPhase.collectAsState()
            val link            = linkUi(vs, linkPhase, demo.active)
            // Same policy the service enforces (#212): no Cancel once connected or while a drive is recording
            val cancelable      = com.openrs.dash.service.LinkPresentation.offersCancel(linkPhase, driveState.isRecording)
            val pageScope       = rememberCoroutineScope()
            val snackbarHostState = remember { SnackbarHostState() }
            // Saved settings that can't connect (#234): Bluetooth with no device. Re-read when Settings closes (the device
            // isn't in UserPrefs); Connect then opens Settings on CONNECTION instead of starting nothing silently.
            val setupCtx = LocalContext.current
            val setupProblem = remember(prefs.connectionMethod, settingsOpen) {
                com.openrs.dash.service.ConnectionSetup.problem(prefs.connectionMethod, AppSettings.getBleDeviceAddress(setupCtx))
            }
            val startConnect: () -> Unit = {
                // A Connect with no Wi-Fi network says so on screen, not only in the log (#324)
                service?.startConnection()?.let { why -> pageScope.launch { snackbarHostState.showSnackbar(why) } }
            }
            // Notifications are asked at the first connect (#773): one line of why, then Android's prompt; the connect
            // goes ahead whatever the answer
            var notifReason by remember { mutableStateOf(false) }
            // A tapped Connect waits for the answer and then starts; an automatic connection is already under way
            var connectAfterNotif by remember { mutableStateOf(false) }
            val notifLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
                ActivityResultContracts.RequestPermission()
            ) { if (connectAfterNotif) { connectAfterNotif = false; startConnect() } }
            val notifGranted = {
                Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                    setupCtx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
                    android.content.pm.PackageManager.PERMISSION_GRANTED
            }
            val connect: () -> Unit = {
                val needsNotif = PermissionReasons.shouldExplain(notifGranted(), AppSettings.wasNotificationsExplained(setupCtx))
                if (setupProblem != null) { settingsAtConnection = true; settingsOpen = true }
                else if (needsNotif) { connectAfterNotif = true; notifReason = true }
                else startConnect()
            }
            // A connection nobody tapped for (auto-connect) gets the same line once it is being made (#773)
            LaunchedEffect(link, demo.active) {
                if (!notifReason && PermissionReasons.notificationsAtAutoConnect(
                        link, demo.active, notifGranted(), AppSettings.wasNotificationsExplained(setupCtx))) notifReason = true
            }
            if (notifReason) PermissionReasonDialog(
                PermissionReasons.NOTIFICATIONS,
                onContinue = {
                    notifReason = false; AppSettings.setNotificationsExplained(setupCtx)
                    notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                },
                onNotNow = {
                    notifReason = false; AppSettings.setNotificationsExplained(setupCtx)
                    if (connectAfterNotif) { connectAfterNotif = false; startConnect() }
                },
            )
            // First run (#773): the setup card shows on DRIVE until the first live (non-demo) connection
            var setupDone by remember { mutableStateOf(AppSettings.isSetupDone(setupCtx)) }
            LaunchedEffect(vs.isConnected, demo.active) {
                if (vs.isConnected && !demo.active && !setupDone) { AppSettings.setSetupDone(setupCtx); setupDone = true }
            }
            val linkControl = LinkControl(
                link, prefs.connectionMethod, cancelable, setupProblem,
                onConnect = connect, onCancel = { service?.cancelConnection() },
            )


            // What's New — show once after version update
            val whatsNewCtx = LocalContext.current
            var showWhatsNew by remember {
                val lastSeen = AppSettings.getLastSeenVersion(whatsNewCtx)
                val info = com.openrs.dash.update.BuildInfo
                mutableStateOf(shouldShowWhatsNew(lastSeen, info.releaseName, info.base))
            }

            // "Auto-record drives" starts drives with no START tap, so it asks for location itself (#773)
            val autoLocationLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
                ActivityResultContracts.RequestMultiplePermissions()
            ) { }
            AutoRecordLocationGate(
                // One question at a time: it waits for Settings, What's New and the notifications line
                autoRecordOn = prefs.autoRecordDrives, hold = settingsOpen || showWhatsNew || notifReason,
                granted = {
                    whatsNewCtx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
                        android.content.pm.PackageManager.PERMISSION_GRANTED
                },
                explainedBefore = { AppSettings.wasLocationExplained(whatsNewCtx) },
                markExplained = { AppSettings.setLocationExplained(whatsNewCtx) },
                // Android 12+ requires COARSE alongside FINE in one request; drive recording needs FINE
                requestLocation = {
                    autoLocationLauncher.launch(arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION))
                },
            )

            // Background update check — silent, non-intrusive
            LaunchedEffect(Unit) {
                UpdateManager.cleanupOldDownloads(whatsNewCtx)
                UpdateManager.checkForUpdate(
                    whatsNewCtx,
                    channel = prefs.updateChannel,
                    silent = true
                )
            }

            val view = LocalView.current
            LaunchedEffect(prefs.screenOn) {
                view.keepScreenOn = prefs.screenOn
            }

            // Apply theme mode + classic fonts toggle to theme system
            LaunchedEffect(prefs.themeMode) {
                setThemeMode(runCatching { ThemeMode.valueOf(prefs.themeMode) }
                    .getOrDefault(ThemeMode.NIGHT))
                applySystemBarStyle()
            }
            LaunchedEffect(prefs.classicFonts) {
                setClassicFonts(prefs.classicFonts)
            }

            // Frozen White on DAY / Shadow Black on NIGHT swap to their legible structural tone.
            val activeAccent = legibleAccent(themeAccentPreview() ?: prefs.themeAccent, isDayModeNow())
            CompositionLocalProvider(LocalThemeAccent provides activeAccent) {
                // Opening: the composition draws alone first (a light first frame — no blank wait behind the
                // system splash), then the dashboard composes underneath during its hold.
                var composeDashboard by remember { mutableStateOf(!showOpening) }
                if (composeDashboard) {
                MaterialTheme(
                    colorScheme = darkColorScheme(
                        background = Bg,
                        surface    = Surf,
                        primary    = activeAccent
                    )
                ) {
                    // Left / right system bars and cutouts that Android reports (#231) — a side navigation bar in
                    // landscape, a head unit's side dock if it is a system bar. Content, header, Custom Dashboard and
                    // the tab bar stay clear of them; the strip shows the page background. 0 on an ordinary portrait
                    // phone — never a fixed margin.
                    val sideInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)
                    Box(Modifier.fillMaxSize().background(Bg).windowInsetsPadding(sideInsets)) {
                        Scaffold(
                            containerColor = Bg,
                            contentWindowInsets = WindowInsets.statusBars
                        ) { innerPadding ->
                            Box(
                                Modifier.fillMaxSize()
                                    .padding(innerPadding)
                                    .background(Bg)
                                    .hazeSource(hazeState)
                            ) {
                                Column(Modifier.fillMaxSize()) {
                                    AppHeader(
                                        vs           = vs,
                                        prefs        = prefs,
                                        onSettings   = { settingsOpen = true },
                                        onConnect    = connect,
                                        onDisconnect = { service?.stopConnection(com.openrs.dash.service.LinkStopReason.USER_DISCONNECT) },
                                        onReconnect  = { service?.reconnect() },
                                        onCancel     = { service?.cancelConnection() },
                                        link         = link,
                                        cancelable   = cancelable,
                                        driveState   = headerDriveState,
                                        onModeClick  = { stageOpen = !stageOpen },
                                        onPullDown   = { stageOpen = true },
                                        demoActive   = demo.active,
                                        stageOpen    = stageOpen,
                                        stageHint    = stageOpens < ModeStageHints.LEARNED,
                                    )

                                    if (demo.active && demoCollapsed) {
                                        // Collapsed: a hairline keeps "simulated" visible under the header;
                                        // the header DEMO pill expands the strip again.
                                        Box(Modifier.fillMaxWidth().height(2.dp).background(Warn.copy(alpha = 0.7f)))
                                    } else if (demo.active) {
                                        DemoControlStrip(
                                            onCollapse    = { DemoMode.setControlsCollapsed(true) },
                                            status        = demo,
                                            onScenario    = { service?.enterDemoMode(it) },
                                            onTogglePause = { DemoMode.togglePause() },
                                            onReset       = { DemoMode.reset() },
                                            onExit        = { service?.exitDemoMode() }
                                        )
                                    }

                                    // rc.2: anomaly surface sits below the header so it can't steal the
                                    // mode + ESC control. Priority: e-brake > LC > update.
                                    AnomalyStrip(vs)

                                    // Back closes the Mode stage and stays on this screen; the mode is untouched.
                                    // Disabled while closed, so Back works as usual again.
                                    BackHandler(enabled = stageOpen) { stageOpen = false }

                                    // The Mode stage drops over the page (nothing under it moves); the header control closes it
                                    Box(Modifier.weight(1f)) {
                                    Column(Modifier.fillMaxSize()) {
                                    WifiCoexistenceBanner()
                                    // Auto-dismiss dock on tab change
                                    LaunchedEffect(selectedTab) { stageOpen = false }

                                    // TRIP on screen at all (settled or mid-swipe) — pinned off-screen pages don't count
                                    val tripVisible by remember {
                                        derivedStateOf { pagerState.layoutInfo.visiblePagesInfo.any { it.index == 3 } }
                                    }
                                    val pagerScrollEnabled by remember {
                                        derivedStateOf { !(selectedTab == 3 && mapTouched) }
                                    }
                                    HorizontalPager(
                                        state = pagerState,
                                        modifier = Modifier.weight(1f),
                                        beyondViewportPageCount = 1,
                                        userScrollEnabled = pagerScrollEnabled, // disable pager swipe while touching map
                                        key = { it }
                                    ) { page ->
                                        // C4: crossfade content as pages settle.
                                        // currentPageOffsetFraction ∈ [-0.5, 0.5]; peak centre fades to full alpha.
                                        val pageAlpha = 1f - (kotlin.math.abs(
                                            (pagerState.currentPage - page) + pagerState.currentPageOffsetFraction
                                        ).coerceIn(0f, 1f) * 0.6f)
                                        Box(
                                            Modifier.fillMaxSize()
                                                .graphicsLayer { alpha = pageAlpha }
                                                .then(connectionPulse(vs.isConnected))
                                        ) {
                                            when (page) {
                                                0 -> DrivePage(vs, prefs, onOpenThermal = {
                                                    pageScope.launch { pagerState.animateScrollToPage(2) }
                                                }, onConnect = connect,
                                                   onCancel = { service?.cancelConnection() }, link = link, cancelable = cancelable,
                                                   setupProblem = setupProblem,
                                                   showSetup = FirstRun.showSetupCard(setupDone, link, demo.active),
                                                   onOpenConnectionSettings = { settingsAtConnection = true; settingsOpen = true },
                                                   onChooseAdapter = { AppSettings.chooseAdapter(setupCtx, it) })
                                                1 -> PerfPage(vs, prefs, onReset = { service?.resetPeaks() }, control = linkControl)
                                                2 -> TempsPage(vs, prefs, control = linkControl)
                                                // settled: TRIP creates its map on the first visit; visible: off screen
                                                // the retained map is stopped and TRIP's inputs are held (TripPage)
                                                3 -> TripPage(driveState, vs, prefs, onMapTouched = { mapTouched = it },
                                                    settled = pagerState.settledPage == 3, visible = tripVisible)
                                                4 -> GaragePage(
                                                    debugLines = debugLines,
                                                    vs = vs,
                                                    p = prefs,
                                                    snackbarHostState = snackbarHostState,
                                                    onScanDtcs = service?.let { svc ->
                                                        val fn: suspend (com.openrs.dash.data.DtcProgressCallback?) -> com.openrs.dash.data.DtcScanResult =
                                                            { progress -> svc.scanDtcs(progress) }
                                                        fn
                                                    },
                                                    onClearDtcs = service?.let { svc ->
                                                        val fn: suspend () -> Map<String, Boolean> = { svc.clearDtcs() }
                                                        fn
                                                    },
                                                    onRetryScanModule = service?.let { svc ->
                                                        val fn: suspend (String) -> com.openrs.dash.data.DtcModuleRetry =
                                                            { moduleName -> svc.retryScanModule(moduleName) }
                                                        fn
                                                    },
                                                    onFetchFreezeFrames = service?.let { svc ->
                                                        val fn: suspend (List<com.openrs.dash.data.DtcResult>) -> List<com.openrs.dash.data.DtcResult> =
                                                            { codes -> svc.fetchFreezeFrames(codes) }
                                                        fn
                                                    },
                                                    onSendRawQuery = service?.let { svc ->
                                                        val q: suspend (Int, String, Long) -> com.openrs.dash.can.RawReply? =
                                                            { r, f, t -> svc.sendRawQuery(r, f, t) }
                                                        q
                                                    },
                                                    requestCaptureOn = requestCaptureOn,
                                                    onRequestCapture = service?.let { svc -> { on: Boolean -> svc.setRequestCapture(on) } },
                                                    onResetSession = { service?.resetSession() },
                                                    control = linkControl,
                                                )
                                            }
                                        }
                                    }
                                    }
                                    androidx.compose.animation.AnimatedVisibility(
                                        visible = stageOpen,
                                        enter = slideInVertically(spring(dampingRatio = 0.85f, stiffness = Spring.StiffnessMediumLow)) { -it } + fadeIn(tween(180)),
                                        exit = slideOutVertically(tween(220)) { -it } + fadeOut(tween(200)),
                                    ) {
                                        ModeStage(
                                            vs = vs,
                                            canControl = isFw && vs.isConnected,
                                            firmwareApi = service?.firmwareApi,
                                            snackbarHostState = snackbarHostState,
                                            startStopSupported = com.openrs.dash.can.FirmwareStartStop.supported(fwLabel),
                                            onClose = { stageOpen = false },
                                        )
                                    }
                                    ModeStageTip(visible = stageTip && !stageOpen)
                                    }
                                }

                                if (settingsOpen) {
                                    SettingsDialog(
                                        onDismiss = { settingsOpen = false; settingsAtConnection = false },
                                        onCustomDash = { settingsOpen = false; settingsAtConnection = false; showCustomDash = true },
                                        onStartDemo = { service?.enterDemoMode(it) },
                                        onExitDemo = { service?.exitDemoMode() },
                                        openConnection = settingsAtConnection,
                                    )
                                }

                                if (showWhatsNew) {
                                    WhatsNewDialog(onDismiss = {
                                        showWhatsNew = false
                                        AppSettings.setLastSeenVersion(whatsNewCtx, com.openrs.dash.update.BuildInfo.releaseName)
                                    })
                                }
                            }
                        }

                        AnimatedVisibility(
                            visible = showCustomDash,
                            enter   = slideInVertically(initialOffsetY = { it }),
                            exit    = slideOutVertically(targetOffsetY = { it })
                        ) {
                            CustomDashPage(
                                vehicleState = vs,
                                prefs        = prefs,
                                onDismiss    = { showCustomDash = false },
                                link         = link
                            )
                        }

                        EdgeShiftLight(
                            // Last RPM freezes on an adapter drop — don't keep flashing on it.
                            rpm       = if (vs.isConnected) vs.rpm.toFloat() else 0f,
                            shiftRpm  = prefs.edgeShiftRpm.toFloat(),
                            enabled   = prefs.edgeShiftLight,
                            colorMode = prefs.edgeShiftColor,
                            intensity = when (prefs.edgeShiftIntensity) {
                                "low" -> 0.3f; "med" -> 0.65f; else -> 1.0f
                            }
                        )

                        // ── Bottom Nav Bar (overlay — content extends behind) ──
                        val navScope = rememberCoroutineScope()
                        val onSelectNav = remember<(Int) -> Unit> {
                            { page -> navScope.launch { pagerState.animateScrollToPage(page) } }
                        }
                        val activeDtcs by OpenRSDashApp.instance.activeDtcCount.collectAsState()
                        // Hidden under the full-screen Custom Dashboard: its tabs would switch pages out of sight.
                        if (!showCustomDash) BottomNavBar(
                            selected = selectedTab,
                            onSelect = onSelectNav,
                            hazeState = hazeState,
                            modifier = Modifier.align(Alignment.BottomCenter),
                            badges = listOf(false, false, false, false, activeDtcs > 0),
                            navTabIdentity = prefs.navTabIdentity,
                        )

                        // Last in this Box, over the pages, the bottom nav and the Custom Dashboard. Inside the Scaffold it sat under the last two, unseen and untappable
                        AppSnackbarHost(snackbarHostState, Modifier.align(Alignment.BottomCenter).padding(bottom =
                            if (showCustomDash) WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() else navBarClearance()))
                    }
                }
                }
                // Wordmark, tagline and front-view RS over the first frame, then a fade into the dashboard
                var opening by rememberSaveable { mutableStateOf(showOpening) }
                if (opening) OpeningPresentation(onFirstFrame = { composeDashboard = true }) { opening = false }
            }
        }
    }

    /**
     * Bind only. The service promotes itself to a started foreground service while a connection runs
     * (CanDataService → ForegroundController) and drops back when it ends, so it survives this activity
     * only when there is something to keep alive. Calling startForegroundService() here on every onCreate
     * broke Android's contract whenever no connection started (offline / demo) → ANR.
     */
    private fun startSvc() {
        // Cold start with the opening: bind once the system splash is gone (≤ 1 s). The service's onCreate runs on the
        // main thread (callbacks, auto-connect: 60–330 ms on the emulator) and would otherwise sit between the
        // composition's first draw and the splash removal, holding the artwork behind a plain background.
        if (OpeningState.splashGone.isCompleted) bindSvc()
        else lifecycleScope.launch { kotlinx.coroutines.withTimeoutOrNull(1_000) { OpeningState.splashGone.await() }; bindSvc() }
    }

    private fun bindSvc() {
        bindService(Intent(this, CanDataService::class.java), conn, Context.BIND_AUTO_CREATE)
    }

    // #261: the service may add the location foreground type only while the app is visible (Android 14+ while-in-use rule)
    override fun onStart() {
        super.onStart()
        com.openrs.dash.service.AppVisibility.visible.value = true
    }

    override fun onStop() {
        com.openrs.dash.service.AppVisibility.visible.value = false
        super.onStop()
    }

    override fun onDestroy() {
        try { unbindService(conn) } catch (_: Exception) {}
        try { window.removeOnFrameMetricsAvailableListener(frameListener) } catch (_: Exception) {}
        frameThread?.quitSafely(); frameThread = null
        super.onDestroy()
    }

    /** #421: frame durations need a hardware-accelerated window; without one the platform logs and reports nothing. */
    private fun startFrameTiming() {
        val t = android.os.HandlerThread("openrs-frame-timing").also { it.start() }
        frameThread = t
        try { window.addOnFrameMetricsAvailableListener(frameListener, android.os.Handler(t.looper)) }
        catch (_: Exception) { t.quitSafely(); frameThread = null }
    }
}

// ═══════════════════════════════════════════════════════════════════════════
// HEADER — v2.2.7-rc.2
//
// Geometry:
//   [logo] · · · [mode + ESC control] · · · [REC | connPill | cog]
//
// The one mode + ESC control (ModeStageHeader.kt) shows dashes while disconnected. The header itself never changes
// shape.
//
// Tapping the control, or pulling down ≥40dp on the header, opens the Mode stage (ModeStage.kt) from any tab.
// ═══════════════════════════════════════════════════════════════════════════

/** The colours of the app's message bar (#368): the theme's own, never Material's default inverse surface. */
internal data class SnackbarColors(val container: Color, val content: Color, val action: Color, val dismiss: Color)

/**
 * Read inside a composition: the getters follow the theme mode (NIGHT / DAY / ULTRA). The bar is the raised surface
 * ([Surf3]) with the primary ink ([Frost]); an action takes the paint's [actionInk], lifted towards the ink only as far
 * as 4.5:1 on the bar needs (#566, SnackbarContrastTest).
 */
internal fun snackbarColors(accent: Color): SnackbarColors =
    SnackbarColors(
        container = Surf3, content = Frost, action = legibleOn(actionInk(accent), Surf3, Frost), dismiss = Mid,
    )

/**
 * The one message bar (#368): every message the app shows (copy, drive mode, ESC, connection) goes through it. Placement
 * stays the caller's (#268: last child of the root Box, above the bottom nav and the Custom Dashboard).
 */
@Composable
internal fun AppSnackbarHost(state: SnackbarHostState, modifier: Modifier = Modifier) {
    val colors = snackbarColors(LocalThemeAccent.current)
    SnackbarHost(state, modifier) { data ->
        Snackbar(
            data,
            containerColor = colors.container,
            contentColor = colors.content,
            actionColor = colors.action,
            actionContentColor = colors.action,
            dismissActionContentColor = colors.dismiss,
        )
    }
}

@Composable fun AppHeader(
    vs: VehicleState,
    prefs: UserPrefs,
    onSettings: () -> Unit,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onReconnect: () -> Unit,
    /** Cancel an initial connection attempt (#212). */
    onCancel: () -> Unit = {},
    link: LinkUi = LinkUi.OFFLINE,
    /** CONN tap cancels only when the service would accept it (not while a drive is recording). */
    cancelable: Boolean = true,
    driveState: com.openrs.dash.data.DriveState = com.openrs.dash.data.DriveState(),
    onModeClick: () -> Unit = {},
    onPullDown: () -> Unit = {},
    demoActive: Boolean = false,
    /** The Mode stage is open: the header control's arrows point up. */
    stageOpen: Boolean = false,
    /** The closed control breathes until the driver has learned it (MainActivity; off in tests and screenshots). */
    stageHint: Boolean = false,
) {
    val accent = LocalThemeAccent.current

    val dotAlpha = if (vs.isConnected) {
        val infiniteTransition = rememberInfiniteTransition(label = "conn")
        val anim by infiniteTransition.animateFloat(
            initialValue = 1f, targetValue = 0.3f, label = "dot",
            animationSpec = infiniteRepeatable(tween(1000, easing = EaseInOut), RepeatMode.Reverse)
        )
        anim
    } else 1f
    val updateStateNow by UpdateManager.state.collectAsState()
    val isUpdating = updateStateNow is com.openrs.dash.update.UpdateState.Downloading
    val connColor = when {
        demoActive && vs.isConnected -> demoInk()   // simulated link up; LOSS phase shows real RCN
        link == LinkUi.LIVE          -> Ok
        link == LinkUi.RECONNECTING  -> Warn
        else           -> Mid      // OFF / CONN: not an alarm — TAP TO CONNECT (accent) is the call to action
    }
    // Pill text: ink when live, the state colour only for degraded / simulated links
    val connInk = when {
        demoActive     -> demoInk()
        vs.isConnected -> Frost
        else           -> connColor
    }
    // The connection type ("BT" / "WiFi") joins the label only where the header keeps its line count (#787, HeaderRow)
    val transport = linkTransport(prefs.connectionMethod)
    val connLabel: (Boolean) -> String = { withType ->
        headerLinkLabel(link, isUpdating, demoActive, vs.isConnected, if (withType) transport else null)
    }

    // Bloom intensity fades 0.3→0 over 400ms on disconnect (instead of popping off).
    val bloomIntensity by animateFloatAsState(
        if (vs.isConnected) 0.3f else 0f, tween(400), label = "bloomI")

    // Connected-quiet: pill fades to 0.6α after 2s stable, restores on state change.
    var connStable by remember { mutableStateOf(false) }
    LaunchedEffect(vs.isConnected) {
        connStable = false
        if (vs.isConnected) { kotlinx.coroutines.delay(2000); connStable = true }
    }
    val quietAlpha by animateFloatAsState(
        if (vs.isConnected && connStable && prefs.livePillQuiet && !demoActive) 0.6f else 1f,
        tween(600), label = "pillQuiet")

    val haptic = LocalHapticFeedback.current

    // Disconnect confirmation: Cancel, Back and tapping outside all just close it.
    var confirmDisconnect by remember { mutableStateOf(false) }
    // A drop or demo start while the dialog is open makes it moot.
    LaunchedEffect(vs.isConnected, demoActive) { if (!vs.isConnected || demoActive) confirmDisconnect = false }
    if (confirmDisconnect && vs.isConnected && !demoActive) {
        AlertDialog(
            onDismissRequest = { confirmDisconnect = false },
            containerColor = Surf,
            title = { UIText("Disconnect from vehicle?", 16.sp, Frost, FontWeight.Bold) },
            text = { MonoLabel("Live data stops until you connect again.", 11.sp, Mid) },
            dismissButton = {
                TextButton(onClick = { confirmDisconnect = false }, modifier = Modifier.heightIn(min = 48.dp)) {
                    MonoLabel("CANCEL", 12.sp, Mid, FontWeight.Bold, 0.5.sp)
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmDisconnect = false
                        haptic.performHapticFeedback(HapticFeedbackType.Reject)
                        onDisconnect()
                    },
                    modifier = Modifier.heightIn(min = 48.dp)
                ) {
                    MonoLabel("DISCONNECT", 12.sp, Orange, FontWeight.Bold, 0.5.sp)
                }
            }
        )
    }

    // rc.2: header underline stays a constant hairline — dock drops right
    // below it, so flashing it mode-color on mode-change reads as a stray
    // line. Mode-color breath is carried by the bottom nav indicator only.
    val underlineColor = Brd.copy(alpha = borderAlpha(0.3f))
    val underlineStroke = 1.dp

    // Pull-down gesture: accumulate drag distance; open dock on ≥40dp.
    val density = androidx.compose.ui.platform.LocalDensity.current
    var dragAccum by remember { mutableStateOf(0f) }
    val dragState = rememberDraggableState { delta -> dragAccum += delta }

    // Narrow phones (< 400 dp) drop the trip distance from the REC label so the row never wraps.
    BoxWithConstraints(Modifier.fillMaxWidth()) {
    val compact = maxWidth < 400.dp
    // #224: a priority layout, not a Row — the Settings cog and the link pill always get their space; the REC
    // label takes what is left (clipped), so a long elapsed time / distance can never push Settings off screen
    // #283: the link pill as one composable, so HeaderRow can also measure it with its longest label
    val linkPill: @Composable (String, Boolean) -> Unit = { lbl, tagged ->
            // rc.2: fixed-width connection pill. pressClick + haptic feedback.
            // Label crossfades on state change. Bloom fades 0→0.3 on connect,
            // 0.3→0 on disconnect. Quiet mode dims pill after 2s stable.
            // Neutral chip like MODE / ESC: the dot carries the link colour. Full-height tap area; a tap
            // while live only asks — the dialog's Disconnect is the sole path to stopConnection().
            Box(
                Modifier
                    .then(if (tagged) Modifier.testTag("headerLink") else Modifier.clearAndSetSemantics { })   // measured-only copy: silent
                    .fillMaxHeight()
                    .alpha(quietAlpha)
                    .pressClick(pressedScale = 0.97f) {
                        // Demo: the pill never touches the adapter — it folds / unfolds the demo controls.
                        if (demoActive) { com.openrs.dash.demo.DemoMode.toggleControls(); return@pressClick }
                        when (link) {
                            LinkUi.LIVE         -> confirmDisconnect = true
                            LinkUi.RECONNECTING -> { haptic.performHapticFeedback(HapticFeedbackType.Confirm); onReconnect() }
                            LinkUi.CONNECTING   -> if (cancelable) { haptic.performHapticFeedback(HapticFeedbackType.Confirm); onCancel() }
                                                   else haptic.performHapticFeedback(HapticFeedbackType.Reject)
                            LinkUi.OFFLINE, LinkUi.FAILED -> { haptic.performHapticFeedback(HapticFeedbackType.Confirm); onConnect() }
                        }
                    }
                    .padding(horizontal = 4.dp),
                contentAlignment = Alignment.Center
            ) {
                Row(
                    Modifier.widthIn(min = 52.dp)
                        .background(Surf2, RoundedCornerShape(6.dp))
                        .border(CardBorder, Brd.copy(alpha = borderAlpha(0.6f)), RoundedCornerShape(6.dp))
                        .padding(horizontal = 7.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Box(Modifier.size(10.dp).clip(CircleShape)
                            .background(connColor.copy(alpha = 0.25f * dotAlpha))
                            .then(if (bloomIntensity > 0.01f) Modifier.bloomGlow(connColor, 8.dp, bloomIntensity * dotAlpha) else Modifier))
                        // The sheet's CONNECTED symbol in the link colour (live / reconnecting / off)
                        Icon(painterResource(R.drawable.ic_tt_connected), contentDescription = null,
                            tint = connColor.copy(alpha = dotAlpha * (if (vs.isConnected || vs.isReconnecting) 1f else 0.6f)),
                            modifier = Modifier.size(12.dp))
                    }
                    AnimatedContent(
                        targetState = lbl,
                        transitionSpec = { fadeIn(tween(200)) togetherWith fadeOut(tween(180)) },
                        label = "connLbl"
                    ) { lbl ->
                        MonoLabel(lbl, LINK_PILL_TEXT, connInk, FontWeight.Bold, 0.3.sp)
                    }
                }
            }
    }
    // The longest labels that can be on screen together (connected / not connected): they decide one or two lines, so the
    // header's height never changes with ESC, REC or the link state — only with width, font size and demo
    // With the type, the longer of the two ("WiFi"), so the line count never depends on the connection method either
    fun longest(labels: List<String>) = labels.maxBy { it.length }
    fun worstLink(connected: Boolean, withType: Boolean): String {
        val type = if (withType) LINK_TYPE_LONGEST else null
        return when {
            demoActive && connected -> "DEMO"
            demoActive -> "DEMO \u00B7 " + longest(LinkUi.entries.map { it.pill } + "UPD")
            connected -> longest(listOf(headerLinkLabel(LinkUi.LIVE, false, false, true, type), "UPD"))
            else -> longest(LinkUi.entries.filter { it != LinkUi.LIVE }.map { headerLinkLabel(it, false, false, false, type) } + "UPD")
        }
    }
    HeaderRow(
        reserveRecDot = driveState.isRecording,
        // MODE + ESC pills (placeholder when offline); HeaderRow asks for the compact form only when the REC dot needs it
        pills = { compact -> HeaderModeControl(vs, accent, onModeClick, open = stageOpen, hint = stageHint,
            progress = ModeStageShared.progress.floatValue, compact = compact) },
        worstCase = { connected, withType ->
            HeaderModeControl(vs, accent, {}, compact = true, worst = connected)
            linkPill(worstLink(connected, withType), false)
        },
        worstLink = { withType -> linkPill(longest(listOf(worstLink(true, withType), worstLink(false, withType))), false) },
        // Height: one or two Tokens.StatusBarHeight rows, decided by HeaderRow
        modifier = Modifier.fillMaxWidth()
            .background(Surf)
            .draggable(
                state = dragState,
                orientation = Orientation.Vertical,
                onDragStarted = { dragAccum = 0f },
                onDragStopped = {
                    val thresholdPx = with(density) { 40.dp.toPx() }
                    if (dragAccum > thresholdPx) onPullDown()
                    dragAccum = 0f
                }
            )
            .drawBehind {
                drawLine(
                    color = underlineColor,
                    start = androidx.compose.ui.geometry.Offset(0f, size.height),
                    end = androidx.compose.ui.geometry.Offset(size.width, size.height),
                    strokeWidth = underlineStroke.toPx()
                )
            }
            // rc.2: asymmetric horizontal padding — keep the logo's breathing
            // room on the left but pull the REC/conn/cog cluster hard against
            // the right edge so it reads as a tight trio (was 4dp; dropped
            // to 0dp per user feedback that the cluster still looked floated).
            .padding(start = 10.dp, end = 0.dp),
    ) { withType ->
        // ── Left: Logo ──────────────────────────────────────────
        // Brand colors: "open" + "_" = Frost, "RS" = Nitrous Blue (accent)
        val rsBlue = accent
        val connected = vs.isConnected

        // (3) Startup typewriter — letters reveal one by one on first composition
        var typewriterDone by remember { mutableStateOf(false) }
        val typewriterPhase by animateFloatAsState(
            targetValue = if (typewriterDone) 1f else 0f,
            animationSpec = tween(1800, easing = EaseOut),
            label = "typewriter"
        )
        LaunchedEffect(Unit) { typewriterDone = true }
        // 7 glyphs of the approved wordmark: o-p-e-n-R-S-_
        val glyphCount = WORDMARK_GLYPHS.size

        // (1) Underscore cursor blink — slow terminal pulse
        val cursorAlpha by rememberInfiniteTransition(label = "cursor").animateFloat(
            initialValue = 1f, targetValue = 0.15f,
            animationSpec = infiniteRepeatable(tween(900, easing = EaseInOut), RepeatMode.Reverse),
            label = "cursorA"
        )

        // (2) Connection-aware glow on "RS" — breathes when live, dormant when offline
        val glowAlpha by rememberInfiniteTransition(label = "rsGlow").animateFloat(
            initialValue = 0.08f, targetValue = 0.25f,
            animationSpec = infiniteRepeatable(tween(2200, easing = EaseInOut), RepeatMode.Reverse),
            label = "rsGlowA"
        )
        val rsGlowActive by animateFloatAsState(
            targetValue = if (connected) 1f else 0f,
            animationSpec = tween(600),
            label = "rsGlowOn"
        )

        // E-brake / launch control take the wordmark's fixed slot while active (every tab, nothing below moves):
        // only live flags — held values from a dropped link are not shown. Launch control is the cluster's "LC", from a
        // fresh 0x420 on this connection only (#289, LaunchControl); the clock ages it out when 0x420 stops.
        val ebrakeOn = connected && vs.eBrake
        val lcOn = connected && com.openrs.dash.data.LaunchControl.shown(vs, wallClockMs(500L))
        Box(Modifier.width(HEADER_LOGO_WIDTH).height(40.dp), contentAlignment = Alignment.CenterStart) {
        Crossfade(targetState = ebrakeOn || lcOn, animationSpec = tween(220), label = "brandStatus") { showStatus ->
        if (showStatus) HeaderVehicleStatus(ebrakeOn, lcOn)
        else Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.drawBehind {
                // (2) Radial glow behind "RS" when connected. Drawn as a circle that fades out
                // inside its radius — a drawRect with a radius wider than the logo showed as a box.
                // DAY: a blue halo on the white header reads as a smudge — glow is a dark-theme cue.
                if (rsGlowActive > 0.01f && !isDayModeNow()) {
                    val c = Offset(size.width * 0.76f, size.height / 2f)   // centre of "RS" in the wordmark
                    val r = size.height * 0.9f   // stays inside the header bar
                    drawCircle(
                        Brush.radialGradient(
                            listOf(rsBlue.copy(alpha = glowAlpha * rsGlowActive), Color.Transparent),
                            center = c, radius = r
                        ),
                        radius = r, center = c
                    )
                }
            }
        ) {
            // The traced wordmark (sharp at any density) keeps the same three animations per glyph
            Wordmark(height = 17.dp, base = Frost, accent = rsBlue, glyphAlpha = { i ->
                // (3) Typewriter: each glyph fades in with stagger
                val charAlpha = ((typewriterPhase - i.toFloat() / glyphCount) * glyphCount).coerceIn(0f, 1f)
                // (1) Underscore blinks after the typewriter completes
                if (i == glyphCount - 1 && typewriterDone) charAlpha * cursorAlpha else charAlpha
            })
        }
        }
        }

        // ── Center: MODE + ESC pills — HeaderRow's `pills` slot. ───

        // ── Right: REC dot + connection pill + settings gear (content slots 2–4) ────
        Box(contentAlignment = Alignment.CenterEnd) {
            val ctx = LocalContext.current
            val autoRecOn = remember(ctx) { AppSettings.getAutoRecordDrives(ctx) }
            val autoRecArmed = autoRecOn && vs.isConnected &&
                !driveState.isRecording && vs.rpm <= 400.0
            if (driveState.isRecording) {
                val paused = driveState.isPaused
                val recAlpha by rememberInfiniteTransition(label = "headerRec").animateFloat(
                    initialValue = if (paused) 0.5f else 1f,
                    targetValue  = if (paused) 0.15f else 0.2f,
                    animationSpec = infiniteRepeatable(
                        tween(if (paused) 1400 else 700),
                        RepeatMode.Reverse
                    ),
                    label = "headerRecAlpha"
                )
                // Paused is a state, not a warning — neutral (was amber); recording keeps the red-orange dot.
                val dotColor = if (paused) Mid else Orange
                // V4: show elapsed time + distance alongside REC indicator
                val elapsed = driveState.elapsedMs
                val mm = (elapsed / 60_000).toInt()
                val ss = ((elapsed % 60_000) / 1_000).toInt()
                val distKm = driveState.cumulativeDistanceKm
                val distStr = prefs.distance(distKm).text
                // Hours as h:mm:ss (minutes no longer grow to three digits on a long drive)
                val hh = (elapsed / 3_600_000).toInt()
                val time = if (hh > 0) "%d:%02d:%02d".format(hh, mm % 60, ss) else "%02d:%02d".format(mm, ss)
                // The longest label that fits the width HeaderRow leaves (#224): whole parts are dropped (distance,
                // then time) — a value is never cut mid-way ("REC 2:1…" read as another time)
                // #316 (owner, 2026-11-11: "Yes, plain PAUSED"): the header names no pause reason — hand, link or engine off
                // all read PAUSED (or the dot alone where it doesn't fit); TRIP, DRIVE's strip and the notification name it
                val candidates = when {
                    paused  -> listOf("PAUSED")
                    compact -> listOf("REC $time", "REC")
                    else    -> listOf("REC $time · $distStr", "REC $time", "REC")
                }
                val recStyle = androidx.compose.ui.text.TextStyle(fontSize = 9.sp, fontFamily = JetBrainsMonoFamily,
                    fontWeight = FontWeight.Bold, letterSpacing = 0.2.sp)
                val measurer = androidx.compose.ui.text.rememberTextMeasurer()
                BoxWithConstraints {
                    val room = constraints.maxWidth - with(density) { 11.dp.roundToPx() }   // dot + gap
                    val label = candidates.firstOrNull { measurer.measure(it, recStyle).size.width <= room }
                    if (label != null) Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Box(Modifier.testTag("headerRecDot").size(7.dp).clip(CircleShape).background(dotColor.copy(alpha = recAlpha)))
                        Text(label, style = recStyle, color = textColor(dotColor), maxLines = 1, softWrap = false,
                            modifier = Modifier.testTag("headerRecLabel"))
                    } else if (constraints.maxWidth >= with(density) { 7.dp.roundToPx() }) {
                        Box(Modifier.testTag("headerRecDot").size(7.dp).clip(CircleShape).background(dotColor.copy(alpha = recAlpha)))
                    }
                }
            } else if (autoRecArmed) {
                val armedAlpha by rememberInfiniteTransition(label = "headerArmed").animateFloat(
                    initialValue = 0.7f, targetValue = 0.25f,
                    animationSpec = infiniteRepeatable(tween(1600), RepeatMode.Reverse),
                    label = "headerArmedAlpha"
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    Box(
                        Modifier.size(7.dp).clip(CircleShape)
                            .border(CardBorder, Mid.copy(alpha = armedAlpha), CircleShape)
                    )
                    MonoLabel("ARMED", 9.sp, Mid.copy(alpha = armedAlpha), FontWeight.Bold, 0.2.sp)
                }
            }

        }

            linkPill(connLabel(withType), true)

            // Settings: bare glyph (the filled box read as a button bezel), 44 dp target, glyph held
            // 12 dp off the edge so the right-hand cluster still sits tight to the screen edge.
            Box(
                Modifier
                    .fillMaxHeight()
                    .width(HEADER_COG_WIDTH)
                    .clickable(onClickLabel = "Settings") { onSettings() }
                    .padding(end = 12.dp),
                contentAlignment = Alignment.CenterEnd
            ) {
                Box {
                    TelemetryIcon(RsIcon.SETTINGS, IconTone.NORMAL, 20.dp)
                    if (UpdateManager.hasUpdate) {
                        Box(
                            Modifier.align(Alignment.TopEnd)
                                .offset(x = 3.dp, y = 1.dp)
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(Ok)
                        )
                    }
                }
            }
    }
    }
}

/**
 * The header row (#224) — slots: wordmark, the mode + ESC control ([pills]), REC, link pill, Settings cog. Measured by priority, not
 * left to right: the wordmark, cog, link pill and pills take their own widths; REC gets what is left (it clips, so
 * a long time or distance can't push anything out). The cog sits at the right edge, the link pill and REC to its left.
 *
 * #283: line 1 always keeps room for the REC dot. While it fits there, everything is one line: the gaps shrink (to 0) and
 * then the pills go compact (less padding, every word kept) before the dot would be squeezed out, and the pills sit
 * centred when there is room, else between the wordmark and REC. When even the longest labels that can be on screen
 * together ([worstCase], connected and not connected, compact) would not leave the dot room — a large system font, a
 * narrow screen — the pills move to a second line of their own. That choice depends only on the width, font size and
 * demo, never on the current mode, ESC, REC or link state, so the header (and the page under it) doesn't jump.
 * [content] emits the wordmark, REC, link pill and cog, in that order; [worstCase] emits compact pills and a link pill.
 */
@Composable
private fun HeaderRow(
    reserveRecDot: Boolean,
    pills: @Composable (compact: Boolean) -> Unit,
    worstCase: @Composable (connected: Boolean, withType: Boolean) -> Unit,
    worstLink: @Composable (withType: Boolean) -> Unit,
    modifier: Modifier,
    content: @Composable (withType: Boolean) -> Unit,
) {
    androidx.compose.ui.layout.SubcomposeLayout(modifier) { c ->
        val rowH = Tokens.StatusBarHeight.roundToPx()
        val loose = androidx.compose.ui.unit.Constraints(maxWidth = c.maxWidth, maxHeight = rowH)
        val dot = 7.dp.roundToPx()
        // The wordmark slot and the cog have fixed widths, so the line count and the connection type are decided before
        // the visible slots are composed
        val sides = (HEADER_LOGO_WIDTH + HEADER_COG_WIDTH).roundToPx()
        // Widest pills + link pill that can be on screen together, measured, never placed
        fun worst(withType: Boolean) = listOf(true, false).maxOf { connected ->
            subcompose("worst$connected$withType") { worstCase(connected, withType) }.sumOf { it.measure(loose).width }
        }
        val twoLines = sides + worst(false) + dot > c.maxWidth
        // #787: the connection type joins the link pill only where the header keeps its line count — one line: the
        // worst case with the type still fits; two lines: the longest link pill with the type fits beside the wordmark
        // and the cog
        val withType = if (!twoLines) sides + worst(true) + dot <= c.maxWidth
            else sides + subcompose("worstLink") { worstLink(true) }.sumOf { it.measure(loose).width } + dot +
                2 * 6.dp.roundToPx() <= c.maxWidth   // the REC dot and its two gaps on line 1
        val ms = subcompose("slots") { content(withType) }
        val logo = ms[0].measure(loose)
        val conn = ms[2].measure(loose); val cog = ms[3].measure(loose)

        if (twoLines) {
            var pillsP = subcompose("pills") { pills(false) }.first().measure(loose)
            if (pillsP.width > c.maxWidth) pillsP = subcompose("pillsCompact") { pills(true) }.first().measure(loose)
            val gap = 6.dp.roundToPx()
            val rec = ms[1].measure(loose.copy(maxWidth = (c.maxWidth - logo.width - conn.width - cog.width - 2 * gap).coerceAtLeast(0)))
            return@SubcomposeLayout layout(c.maxWidth, 2 * rowH) {
                fun y(p: androidx.compose.ui.layout.Placeable) = (rowH - p.height) / 2
                logo.placeRelative(0, y(logo))
                val cogX = c.maxWidth - cog.width; cog.placeRelative(cogX, y(cog))
                val connX = cogX - conn.width; conn.placeRelative(connX, y(conn))
                rec.placeRelative(connX - (if (rec.width > 0) gap + rec.width else 0), y(rec))
                pillsP.placeRelative((c.maxWidth - pillsP.width) / 2, rowH + y(pillsP))
            }
        }

        fun rest(p: androidx.compose.ui.layout.Placeable) = c.maxWidth - logo.width - p.width - conn.width - cog.width
        var pillsP = subcompose("pills") { pills(false) }.first().measure(loose)
        // #283 follow-up: the compact pills are composed only when the dot (while recording) or the pills themselves (an
        // overlap with the link pill otherwise) don't fit even at 0 dp gaps
        if (rest(pillsP) < (if (reserveRecDot) dot else 0)) {
            pillsP = subcompose("pillsCompact") { pills(true) }.first().measure(loose)
        }
        val fixed = rest(pillsP)
        // Tight (360 dp, every chip populated): narrower gaps before the REC dot is squeezed out. #283: at 360 dp with
        // ESC SPORT, 2 dp gaps still left REC under the 7 dp dot and the recording marker vanished — while recording,
        // the gaps now give way (down to 0) until the dot fits; the cog, link pill and pills keep their measured widths.
        val gap = when {
            fixed - 4 * 6.dp.roundToPx() >= 9.dp.roundToPx() -> 6.dp.roundToPx()
            // Without a recording the pills sit between two gaps: shrink them too so the pills never touch the link pill
            // (font 1.15, TRACK: 5 px spare — 2 dp gaps overlapped it by 1 px; QA T1)
            !reserveRecDot -> (fixed / 2).coerceIn(0, 2.dp.roundToPx())
            else -> ((fixed - dot) / 4).coerceIn(0, 2.dp.roundToPx())
        }
        val recMax = (fixed - 4 * gap).coerceAtLeast(0)
        val rec = ms[1].measure(loose.copy(maxWidth = recMax))
        layout(c.maxWidth, rowH) {
            fun y(p: androidx.compose.ui.layout.Placeable) = (rowH - p.height) / 2
            logo.placeRelative(0, y(logo))
            val cogX = c.maxWidth - cog.width; cog.placeRelative(cogX, y(cog))
            val connX = cogX - conn.width; conn.placeRelative(connX, y(conn))
            val recX = connX - (if (rec.width > 0) gap + rec.width else 0); rec.placeRelative(recX, y(rec))
            val lo = logo.width + gap; val hi = recX - gap - pillsP.width
            pillsP.placeRelative(((c.maxWidth - pillsP.width) / 2).coerceIn(lo, maxOf(lo, hi)), y(pillsP))
        }
    }
}

// rc.2: unified anomaly surface — sits below the header so it never rewrites
// header geometry. One strip at a time, priority order:
//   eBrake > launch control > updating (both have since moved: see below).
// Connection state is not a strip: inserting / removing one moved every page. RECONNECTING and the shared
// not-connected row live in DRIVE's fixed-height StatusLine, and the row in PERF / THERMAL / GARAGE's own
// not-connected spot (#773); the header pill (RCN / OFF) covers all tabs.
@Composable
private fun AnomalyStrip(vs: VehicleState) {
    val accent = LocalThemeAccent.current
    val updateState by UpdateManager.state.collectAsState()
    val dl = updateState as? com.openrs.dash.update.UpdateState.Downloading

    // E-brake and launch control moved to the header's fixed wordmark slot + DRIVE's gear module: this strip
    // expands under the header and pushed every page down. It keeps only the (rare) update progress.
    val kind: AnomalyKind? = if (dl != null) AnomalyKind.Updating(dl.progress) else null

    AnimatedVisibility(
        visible = kind != null,
        enter = expandVertically(tween(220)) + fadeIn(tween(220)),
        exit  = shrinkVertically(tween(180)) + fadeOut(tween(180))
    ) {
        val current = kind ?: return@AnimatedVisibility
        val (text, color) = when (current) {
            is AnomalyKind.Updating   -> "\u21BB  UPDATE  ${((current.progress.coerceIn(0f, 1f)) * 100).toInt()}%" to accent
        }
        val effectiveAlpha = 1f
        Box(
            Modifier.fillMaxWidth()
                .height(Tokens.AnomalyStripHeight)
                .background(color.copy(alpha = pillBgAlpha(0.12f * effectiveAlpha)))
                .drawBehind {
                    // Bottom border (all states)
                    drawLine(
                        color = color.copy(alpha = borderAlpha(0.6f * effectiveAlpha)),
                        start = androidx.compose.ui.geometry.Offset(0f, size.height),
                        end = androidx.compose.ui.geometry.Offset(size.width, size.height),
                        strokeWidth = 1.dp.toPx()
                    )
                },
            contentAlignment = Alignment.Center
        ) {
            val stripTextStyle = remember {
                androidx.compose.ui.text.TextStyle(
                    fontSize = 10.sp, fontFamily = JetBrainsMonoFamily, fontWeight = FontWeight.Bold,
                    letterSpacing = 0.3.sp, lineHeight = 10.sp,
                    platformStyle = androidx.compose.ui.text.PlatformTextStyle(includeFontPadding = false)
                )
            }
            Text(text, style = stripTextStyle, color = textColor(color))
        }
    }
}

private sealed class AnomalyKind {
    data class Updating(val progress: Float) : AnomalyKind()
}

/**
 * Header chips in the wordmark's slot (98 × 40 dp): E-BRAKE (orange — the existing e-brake colour) and launch control,
 * an outlined "LC" in the paint accent: the cluster's own word, from a fresh 0x420 bit 2 only (#289, `LaunchControl`).
 * There is no state word and no "engaged" variant (0x225 is diagnostics only). Together they stack (18 dp each).
 */
@Composable private fun HeaderVehicleStatus(ebrake: Boolean, lc: Boolean) {
    val accent = LocalThemeAccent.current
    val both = ebrake && lc
    val chipH = if (both) 18.dp else 22.dp
    Column(verticalArrangement = Arrangement.spacedBy(2.dp),
        modifier = Modifier.semantics(mergeDescendants = true) {
            contentDescription = listOfNotNull(if (ebrake) "E-brake on" else null,
                if (lc) "LC, launch control" else null).joinToString(", ")
        }) {
        if (ebrake) HeaderChip("E-BRAKE", textColor(Orange), Orange.copy(alpha = pillBgAlpha(0.14f)), Orange.copy(alpha = borderAlpha(0.7f)), chipH)
        // The cluster's own word, nothing else (#289): no state word, no filled "engaged" variant
        if (lc) HeaderChip("LC", actionInk(accent), accent.copy(alpha = pillBgAlpha(0.14f)), accent.copy(alpha = borderAlpha(0.8f)), chipH)
    }
}

@Composable private fun HeaderChip(text: String, ink: Color, fill: Color, edge: Color, height: Dp = 22.dp) {
    val shape = RoundedCornerShape(5.dp)
    Box(Modifier.height(height).background(fill, shape).border(1.dp, edge, shape).padding(horizontal = 6.dp),
        contentAlignment = Alignment.Center) {
        // No font padding: the label is optically centred even in the 18 dp stacked chips
        Text(text, color = ink, style = androidx.compose.ui.text.TextStyle(
            fontSize = 9.sp, lineHeight = 9.sp, fontFamily = JetBrainsMonoFamily, fontWeight = FontWeight.Bold, letterSpacing = 0.3.sp,
            platformStyle = androidx.compose.ui.text.PlatformTextStyle(includeFontPadding = false),
            lineHeightStyle = androidx.compose.ui.text.style.LineHeightStyle(
                androidx.compose.ui.text.style.LineHeightStyle.Alignment.Center, androidx.compose.ui.text.style.LineHeightStyle.Trim.Both)))
    }
}


// ═══════════════════════════════════════════════════════════════════════════
// WIFI COEXISTENCE BANNER — warns when BLE is active but phone is on WiFi
// ═══════════════════════════════════════════════════════════════════════════
@Composable
private fun WifiCoexistenceBanner() {
    val ctx = LocalContext.current
    if (AppSettings.getConnectionMethod(ctx) != "BLUETOOTH") return

    val cm = remember { ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager }
    val wifiConnected = remember {
        val network = cm.activeNetwork
        val caps = if (network != null) cm.getNetworkCapabilities(network) else null
        caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true
    }
    var dismissed by remember { mutableStateOf(false) }

    AnimatedVisibility(
        visible = wifiConnected && !dismissed,
        enter = expandVertically(spring(stiffness = Spring.StiffnessLow)) + fadeIn(),
        exit  = shrinkVertically(spring(stiffness = Spring.StiffnessMediumLow)) + fadeOut()
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 4.dp)
                .background(Warn.copy(alpha = 0.08f), RoundedCornerShape(8.dp))
                .border(CardBorder, Warn.copy(alpha = 0.25f), RoundedCornerShape(8.dp))
                .padding(horizontal = 10.dp, vertical = 6.dp)
        ) {
            MonoLabel(
                "WiFi connected — internet may be blocked. Forget adapter WiFi for best BLE experience.",
                8.sp, Warn, letterSpacing = 0.05.sp,
                modifier = Modifier.align(Alignment.CenterStart).padding(end = 24.dp)
            )
            MonoLabel(
                "\u2715", 12.sp, Dim,
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .clickable { dismissed = true }
            )
        }
    }
}

/** The header's fixed slots (#787: HeaderRow decides the line count and the link pill's connection type from them). */
private val HEADER_LOGO_WIDTH = 98.dp
private val HEADER_COG_WIDTH = 44.dp
/** The link pill's text (UI review item 13, #787: 9 sp was the smallest text on the driving screens). */
internal val LINK_PILL_TEXT = 11.sp
/** The longer connection type: the header decides with it whatever the method, so switching never changes the lines. */
internal const val LINK_TYPE_LONGEST = "WiFi"

/** The connection type on the link pill (#787): the app connects over Wi-Fi or Bluetooth LE, whichever adapter. */
internal fun linkTransport(connectionMethod: String): String = if (connectionMethod == "BLUETOOTH") "BT" else "WiFi"

/**
 * The header link pill's text (#787). [type] joins LIVE, CONN and RCN only: OFF has no link, UPD (an app update
 * downloading) says nothing about the link, and demo labels are simulated. Demo is always labelled: DEMO while the
 * simulated link is up, "DEMO · RCN" during the connection-loss scenario — never RCN alone.
 */
internal fun headerLinkLabel(link: LinkUi, updating: Boolean, demo: Boolean, connected: Boolean, type: String?): String {
    val base = if (updating) "UPD" else link.pill
    return when {
        demo && connected -> "DEMO"
        demo -> "DEMO \u00B7 $base"
        type != null && !updating && link in setOf(LinkUi.LIVE, LinkUi.CONNECTING, LinkUi.RECONNECTING) -> "$base \u00B7 $type"
        else -> base
    }
}
