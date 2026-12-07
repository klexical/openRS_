---
paths:
  - "**/android/**"
---
# openRS_ — Source Layout, `ui/`

The `ui/` folder under `android/app/src/main/java/com/openrs/dash/`. Every other folder is in `source-layout.md`; the two
files were one until it reached the 40,000-character limit for a rule file, and they load together.

```
ui/
  MainActivity.kt         — 5-tab Compose host (DRIVE/PERF/THERMAL/TRIP/GARAGE) — v2.2.7 "Daylight" overhaul
                            Binds CanDataService via LocalBinder; passes callbacks to child composables
                            Location + BLE permissions; REC indicator + BT indicator in AppHeader
                            Mode stage: header control drops ModeStage over the page; Back / tab change / swipe up closes it
                            WiFi coexistence banner: warns when BLE active but phone connected to adapter WiFi
                            Header pill is the single always-on disconnected indicator (ConnectionBanner removed);
                            tapping it while live opens a "Disconnect from vehicle?" confirmation (only DISCONNECT
                            calls stopConnection); in demo it folds / unfolds the demo controls instead
                            Navigation: HorizontalPager (swipe) + BottomNavBar overlay outside Scaffold
                            TRIP tab (page 3): pager swipe disabled while touching map (onMapTouched callback)
                            Scaffold uses contentWindowInsets=statusBars (content extends behind nav bar)
                            hazeSource on content Box inside Scaffold (NOT outer Box — see Haze gotcha)
                            enableEdgeToEdge with transparent navigation bar style
                            AppSnackbarHost: the one message bar, in the theme's Surf3 / Frost (#368; placement #268)
  DrivePage.kt             — DRIVE tab: StatusLine (permanent 48 dp row: OVERHEATING › critical tyre alert › TEMPERATURE
                            HIGH / HEAT RISING › other alerts (3 s hold) › rest of the ThermalVerdict; temps come only from
                            the verdict — "OVERHEATING  oil 268°F ↑  +4"),
                            InstrumentHero row (RPM/BOOST/MPH), gear module (shift lights, brake | gear | throttle;
                            fixed height per screen — never resizes with speed/gear), VEHICLE panel (oil/coolant/fuel/CHG, 2×2 under 340 dp,
                            alert chips, tap → THERMAL), chassis panel (AWD REAR TORQUE L / R Nm + G + torque). vehicleStatus() is
                            the single alert list for banner + panel. Disconnected → "—"
  PerfPage.kt              — PERF tab: G-force plot + dynamics numeric readout + PowerPageContent
                            (AFR, throttle/boost, engine mgmt, fuel trims, knock sensors). When offline,
                            sections force-collapse + a "CONNECT ADAPTER TO POPULATE" hint renders at top
  PowerPage.kt             — PowerPageContent composable shared by PERF + CustomDash
  ChassisPage.kt           — UnifiedChassisSection (THERMAL): TYRES panel (TyreCells around the original CarDiagram
                            top-down RS art, tyres tinted per state) and AWD panel (L/R torque diagram + `awdDetailRows`; REQ L/R
                            by their own stamps, 90 s; PTU/RDU/clutch/trans temps live in DRIVETRAIN, not here). GForceSection for PERF
  TempsPage.kt             — THERMAL tab: ReadinessCard (verdict headline + reason, STREET/TRACK/RACE chips, collapsed
                            CHECKLIST), one predictive-alert banner (soonest forecast, names the rest), ENGINE (full-width oil + coolant EngineTempCard, scale + WARN/CRIT legend),
                            DRIVETRAIN panel (PTU/RDU/clutch L-R/trans oil rows), AIR (compact intake/ambient), tires
                            & AWD, collapsible DETAIL (compact). Offline → "AWAITING CAN"
  ConnectStates.kt        — First run and not-connected states (#773): ConnectWords (every word), connectRowSpec + ConnectRow
                            (the one tappable 48 dp row each tab shows in its own spot), failedConnectHint, peakCaption
                            ("PEAK —"), LinkControl, FirstRun (DRIVE's setup card until the first live connection, with
                            Settings' adapter picker), PermissionReasons + PermissionReasonDialog (notifications at the first
                            connection, location at the first START), AutoRecordLocationGate (location for auto-record)
  Instrument.kt           — Design-pass building blocks: Level (NORMAL/COLD/WARN/CRIT/STALE/NONE), tempLevel(),
                            instrumentSurface() (white + hairline on DAY, no shadow), InstrumentLabel/InstrumentMeta
                            (10 sp), InstrumentHero (caption, unit: one line, ≥ 4 dp, #508), FitLabel (one line, shrinks to
                            fit, #293), StatusCell, AlertChip, SplitRow, ThresholdBar (caution + redline zones) +
                            ThresholdLegend, MiniReadout, Telltale, ReadoutGrid/Readout (grouped readings panel, dense +
                            footer; POWER + TRIP). Symbols / car art / wordmark / launcher come from the owner-approved
                            concept sheet (BrandArt.kt, res/drawable*/) — never redraw or substitute them unasked
  TripPage.kt (trip/)      — TRIP tab: live Google Map + lower panel: LIVE | HISTORY switch while connected or recording
                            (#772), live readings + START / STOP (STOP asks, StopTripDialog), drive history cards ("⋯" menu
                            with every action; tap / swipe / long press stay as shortcuts); see trip/DriveMap.kt.
                            Map overlays (#802, `MapOverlayLayout`): controls from trip/TripMapControls.kt, the drive's
                            REC / PAUSED chip with its time and distance centred on the map, a saved drive's figures on
                            one line; average speed, range, altitude and heading are the live readings' fourth row. The
                            fix's accuracy is not shown (owner)
  GaragePage.kt            — GARAGE: DiagPage + GarageModulesAndAdapter; no mode / ESC control (Mode stage only, #668);
                            start-stop's tile is its one car command (#799)
  DiagPage.kt              — GARAGE body (#708): Export logs + CAR cards (GarageCards.kt), slot, DEVELOPER tools
  MorePage.kt              — GarageModulesAndAdapter (RS FEATURES, ADAPTER card + sheet); ThemePicker; escChipEnabled
  StartStopTile.kt         — GARAGE's start-stop tile in RS FEATURES (#799): the switch as 0x2D8 reports it, ON / OFF, what
                            AutoStopRecord has counted; StartStopRules (pure rules + wording). GARAGE's one car command
  CustomDashPage.kt        — Custom dashboard overlay: user-configurable gauge rows from DashLayout (instrument cells,
                            limit-only colours, temps on ThresholdBar); hides the bottom nav, takes every touch, Back
                            closes it; title carries the header pill's link state (DEMO · RCN / RCN / OFF)
  KnockScatter.kt         — RPM × boost scatter + aggregate card for PerfPage knock events section
                            rc.6: tap-to-select dot → KnockEventDetail; PULLS cell; KnockScatterMath = shared projection/hit-test
  BoostSweepChart.kt      — POWER THROTTLE & BOOST chart: RPM x-axis, target (dashed) / actual / WGDC; BoostSweepMath =
                            pure 250-rpm binning (1,500–7,000), null bins = gaps, min 40 kPa Y span
  FuelTrimDriftCard.kt    — PERF card: per-drive STFT/LTFT trend (last 20 drives), ±5/±10 % bands, drift alert
  trip/TimeSeriesMath.kt  — Pure gap segmentation + shared-axis ranges for DriveTimeSeries
  BottomNavBar.kt         — Custom bottom nav: 5 Precision-family icons (nav_<tab>_whole|base|accent alpha layers — inactive
                            whole glyph in Dim, selected two-tone; DAY selected ink = actionInk), frosted glass via Haze (hazeEffect),
                            spring-animated indicator bar, one top hairline, pressClick + haptics
                            Height: Tokens.NavBarHeight (48 dp tabs) + sysNavPad (gesture area)
  BrandArt.kt             — Concept-sheet artwork in code: Wordmark (traced glyphs, per-glyph alpha for the header
                            typewriter), RsIcon + TelemetryIcon (NORMAL two-tone / MUTED / SELECTED / WARNING / CRITICAL /
                            UNAVAILABLE), OpeningPresentation (cold start; fades once the dashboard has drawn — no timer).
                            Raster art: drawable-nodpi/rs_topdown_body|tyres, rs_splash_car, rs_launch_art (ABOUT)
  ThermalProfile.kt       — Thermal profiles (°C): built-in STREET / TRACK / RACE (existing openRS_ defaults, no manufacturer
                            source) + optional Custom (JSON in prefs `thermal_custom`). UserPrefs warn/crit getters read
                            `p.thermalProfile`; ThermalCell keeps exact °C until edited (no unit drift); validateThermalProfile
  ThermalReadiness.kt     — ThermalReadinessSession (app-level, 1 Hz, owns the ThermalPredictor) → ThermalVerdict for DRIVE's
                            StatusLine, THERMAL ReadinessCard + checklist and the DriveRecorder RTR marker. States: NO LIVE DATA ›
                            TEMP CRITICAL › TEMP HIGH › HEAT RISING › CHECKING › ENGINE / DRIVETRAIN WARMING › TEMPS READY.
                            ThermalReadinessEngine = pure, clock-injected (tests). Also the shared freshness rule
                            VehicleState.tempAvail / tempStaleAfterMs (RDU, clutch + trans-oil temps 90 s, everything else 60 s).
                            Clutch heat uses the fixed CLUTCH_WARN_C / CLUTCH_CRIT_C (90 / 120 °C, the card limits)
  DemoControls.kt         — Debug demo UI: DemoControlStrip (under header), DemoBadge, demoInk() (DAY-legible amber),
                            telemetrySessionKey() — key for UI-held sparkline/G-trail buffers
  ModeStage.kt            — Mode stage (mode, ESC): N/S/T/D one tap, ESC Off 1 s hold, Ford's table, the #252 S5
                            wrong-landing offer. ModeStageRules (pure rules), ModeStageScene (the picture),
                            ModeStageHeader (HeaderModeControl + worst-case copies for HeaderRow, #283)
  AppSettings.kt          — SharedPreferences wrapper; prefs file: "openrs_settings"
                            adapterType ("MEATPI_USB"/"MEATPI_PRO") + connectionMethod ("WIFI"/"BLUETOOTH")
                            Legacy migration: "WICAN"→"MEATPI_USB", "MEATPI"→"MEATPI_PRO", "BLUETOOTH"(adapter)→USB+BLE
                            BLE device prefs: saveBleDevice/getBleDeviceAddress/clearBleDevice
                            rememberSectionExpanded() composable for persistent collapsible sections
  LogSettingsText.kt      — Settings → "Data & logs" (#767): the owner's option labels, the usage row ("Saved logs",
                            X of Y, the per cent, the bar's levels), the help and confirmation texts, how a size reads
  ExportChoiceText.kt     — GARAGE's export choice (#767): the dialog's words, how a length of time reads
  ExportChoiceDialog.kt   — ExportChoiceForm (which part of this session's raw log, which earlier sessions, what the
                            choice adds; EXPORT off without room) + the dialog window around it
  units/Units.kt          — The one units formatter (#464): unit ids, Region presets + migration rule, spellings
                            (UnitText), factors, and the UserPrefs.format functions every screen, the HUD and the Custom
                            Dashboard print through (UnitLiteralGuardTest fails on a unit spelled elsewhere)
  UserPrefs.kt            — Observable prefs data class + unit-conversion helpers
                            UserPrefsStore object: MutableStateFlow<UserPrefs>
                            Fields: adapterType, connectionMethod, host, port, + all unit/UI prefs
  Components.kt           — Shared composables: HeroCard (valueFraction glow), DataCell, BarCard,
                            TireCard, GfCard, WheelCell, AfrCard, SectionLabel (animated chevron),
                            NeonDivider, FocusRsOutline, tireTempColor()
                            All cards use cardGlow() for ambient depth + CardBorder (0.5dp) borders.
                            HeroCard glow scales with valueFraction (0=dormant, no accent glow).
                            DataCell/BarCard/HeroCard numeric values use Rajdhani (tnum — tabular figures
                            for stable width). MonoLabel uses JetBrains Mono for micro-labels only.
  DesignTokens.kt         — Tokens object: PagePad, CardGap, SectionGap, InnerH/V, NavBarHeight(48dp), StatusBarHeight(44dp header),
                            CardShape(12dp), HeroShape(14dp), CardRadius, HeroRadius, CardBorder(0.5dp)
  Theme.kt                — v2.2.7 "Daylight": discrete NIGHT / DAY / ULTRA theme modes (no brightness slider).
                            themeMode: ThemeMode enum; AUTO resolves from the local clock (DAY when HOUR_OF_DAY in 6..18).
                            Each mode defines its own Bg/Surf/Surf2/Surf3/Brd/Dim/Mid/Ink palette as fixed
                            vals — NOT lerp-computed. setThemeMode(ThemeMode) snapshots the active palette.
                            DAY: #EFF3F8 bg / #080D16 ink (18.5:1). NIGHT: near-black. ULTRA: saturated high-contrast.
                            Typography: Rajdhani (primary, incl. HeroNum/AggressiveNum), JetBrains Mono (labels).
                            Old Orbitron/ShareTech/Barlow TTFs removed. pictureTextDensity (#559).
  BleDevicePickerDialog.kt — BLE device picker: scan filtered to FFF0 / FEE0 / FFE0 (BleAdapterProfile.SCAN_SERVICES), RSSI bars
                            Runtime BLE permission request (BLUETOOTH_SCAN + BLUETOOTH_CONNECT on API 31+)
                            Unknown device hint: orange "not a known adapter" for non-WiCAN/MeatPi names
                            Permission-denied UI state with retry button
  SettingsSheet.kt        — Settings drawer (sole entry via cog icon in status bar): units, TPMS threshold,
                            shift light, adapter, connection, reconnect, drives (auto-record, max saved),
                            diag, theme picker (RS paint colours)
                            Visibility: discrete NIGHT / DAY / AUTO + ULTRA theme mode selector (no slider)
                            2-way adapter picker (MeatPi USB / Pro) + connection method toggle (WiFi / Bluetooth)
                            Design pass: instrument-panel sections, SettingsPicker (accent tint + actionInk; stacked full
                            width where options don't fit at 360 dp), 48 dp rows / actions; every exit except SAVE reverts
                            the live theme / font / paint preview (`cancel()`). Public SegmentedPicker (PERF's knock scope too):
                            options are radio buttons in a selectable group, short Region names spoken in full (#504); a
                            full-width row widens an option that an equal share would wrap (`FillRow`, #507)
  anim/
    EdgeShiftLight.kt     — Peripheral shift light: multi-zone edge glow overlay (breathing → fill → flash)
                            Three phases keyed to shiftRpm: 70% breathing, 81% progressive, 95.5% flash
    GlowModifiers.kt      — bloomGlow (double-layer radial) for connection dot,
                            cardGlow (outer shadow + top specular) for ambient card depth
    GForcePlot.kt         — PERF's round G-force chart: session reach wedges (data/GReach.kt); review on tap
    SteeringBar.kt        — Labelled L / R steering bar under the chart
    Sparkline.kt          — Inline trend chart with glow line + live endpoint dot + gradient fill
    StaggeredEntrance.kt  — StaggeredColumn: fade+slide-up with 40ms stagger delay per child
    InteractionModifiers.kt — pressClick() modifier: clickable + scale-down press feedback combined
    RingBuffer.kt           — Fixed-capacity generic ring buffer: push/toList/clear; used by GForcePlot
    ShiftLightBar.kt        — Horizontal LED-style shift indicator: green→yellow→red fill, redline flash
    CarDiagram.kt           — TopDownCar: approved top-down RS art (body in ink, tyres tinted per state, TOPDOWN_ASPECT,
                            WHEEL_ANCHORS measured from the tyre layer)
  PidBrowserSection.kt    — GARAGE: expandable FORScan catalog per module with coverage bar
                            Long press copies the DID; the app's own "Copied" message only below API 33 (copyPidDid, #368)
  RequestCaptureRow.kt    — GARAGE's Request capture switch beside the DID prober (#209): the owner's label and text as constants
  DidProberSection.kt     — GARAGE: interactive Mode 22 scanner for any ECU+DID (UI only; the scan runs in
                            diagnostics/DidProbeScan.kt)
  WhatsNewDialog.kt       — Version changelog dialog; shown on first launch after update
                            Title row: the title (FlowRow, version drops to a second line) takes only the width the
                            48 dp ✕ leaves; ✕ top-aligned (#508, WhatsNewTitleFitTest: 360 dp, font 1.0 / 1.3 / 2.0, stable / RC / nightly)
  trip/
    DriveReplayView.kt    — Drive replay: header, map + readings, fixed slider + transport row. The readings take their
                            height and the map the rest, never under MIN_MAP_HEIGHT (160 dp); past that, map + readings
                            scroll (large system fonts, #301, DriveReplayFitTest)
    DriveHistory.kt       — rc.7 (#228) — TRIP history: observe (Room Flow, the list's only source) + delete / tags / rename
                            (writes only — never re-read the list by hand)
    DriveMap.kt           — Google Maps Compose wrapper: the route in one of 8 colour modes (`ColorMode`; `colorLegend` /
                            `legendLabel` / `legendUnit` = a mode's scale and its name), start/finish flags, pause
                            markers, peak markers (RPM/boost/lat-G/speed), zoom-to-fit, blue dot location
    TripMapControls.kt    — TRIP's map controls (#802): VIEW (opens the sheet: route colour by full name, the chosen
                            colour's scale, map type) and locate at the top end; SET S/F, NOTE and MARK in one row while a
                            drive records; `MapChip` (40 dp chip in a 48 dp touch area, takes its pointer events from the
                            map). No zoom buttons, no legend on the map
```
