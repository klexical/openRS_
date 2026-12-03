---
paths:
  - "**/com/openrs/dash/ui/**"
  - "**/com/openrs/dash/service/HudOverlayService.kt"
  - "**/android/app/src/main/res/**"
---
# openRS_ Known Gotchas — Compose UI (layout, theme, navigation)

- **Theme colours are mode-aware getters** — `Bg`, `Surf`, `Surf2`, `Surf3`, `Brd`, `Dim`, `Mid`, `Frost` in Theme.kt
  are getters over the current `ThemeMode` (snapshot state), NOT static vals: read them in composition and never cache
  them in non-composable contexts. Change the mode with `setThemeMode(ThemeMode)`; `setBrightness()` is a deprecated
  no-op. The palettes, paint themes and AUTO's hours are in `Theme.kt`; the settings defaults in `AppSettings.kt`
- **Haze frosted glass placement** — `hazeSource` MUST be on the content composable (inside Scaffold), NOT on a parent Box that also contains the `hazeEffect` composable (BottomNavBar). If hazeEffect is inside the hazeSource tree, blur fails silently with no error. Also: Haze tint with `Bg.copy(alpha > 0.5f)` on a dark theme makes blur invisible — start at 0.0 and increase
- **Bottom nav bar insets and page padding** — `Scaffold(contentWindowInsets = WindowInsets.statusBars)` lets content
  run behind the nav bar overlay, which is NavBarHeight + the system gesture inset tall. Scrolling pages pad with
  `pageBottomPadding()` (or `navBarClearance()` without the page margin): padding only `Tokens.NavBarHeight` hid the last
  ~24 dp
- **Live-only readouts go blank when `!vs.isConnected`** — the last frame stays in VehicleState after a drop, so gear,
  shift LEDs (bar + edge glow), e-brake and "LC" on the header and DRIVE, GARAGE's "LC", DRIVE throttle/brake/AWD/G/torque,
  the HUD overlay and Custom Dashboard cells all gate on connection. Fuel / battery / temps keep last value (THERMAL marks
  them STALE). Any new live readout needs the same gate
- **Don't animate fast values with `AnimatedContent`** — a crossfade keyed on the value restarts on every CAN frame and
  never becomes visible; keyed on placeholder-ness it freezes the container width and clips digits. `DataCell` fades only
  on a placeholder ↔ value switch (`Animatable` alpha)
- **Provide `legibleAccent()` as `LocalThemeAccent`** — raw Frozen White vanishes on DAY and Shadow Black on NIGHT/ULTRA;
  the structural `AccentTriad.full` replaces them. Only paint swatches (`rsPaintAccent`) show the raw paint
- **Amber text uses `WarnInk`** — the text primitives in `Theme.kt` route DAY `Warn` through `textColor()`; raw Material
  `Text`/`TextStyle` must use `WarnInk` or `textColor(...)` explicitly. Fills/bars keep `Warn`
- **Colour = state on DRIVE / THERMAL (design pass)** — readings render in ink, data marks (bars, sparklines, gauge
  fills, the tyre tint, the AWD diagram, the G chart, a warming state) take the neutral `DataMark` / `DataMarkMid`, the
  paint accent marks brand and control elements only (wordmark, tab indicator, buttons, selected chips; owner, #781), and
  Warn / Orange appear only when a reading crosses
  an existing limit (`tempLevel()` with the preset warn/crit, `isTireLow` / `tireWarnPsi`, fuel < 10 %, knock counter,
  `isShiftPoint`). There is no battery-voltage limit — don't colour it. ThresholdBar's caution / redline zones are
  scale markings (like a tach redline), kept faint and always visible (owner wants them as reference points); the fill
  and value carry the state. Warnings lead DRIVE via StatusLine — temperatures through the readiness verdict, then tyre → fuel → knock
  (CRIT before WARN; the VEHICLE panel keeps the instant oil → coolant → PTU → RDU order)
- **Nothing moves the page** — e-brake and launch control show as header chips in the wordmark's fixed slot and inside
  DRIVE's fixed-height gear module; RECONNECTING and the shared not-connected row (`ConnectRow`, #773) render inside DRIVE's fixed 48 dp
  StatusLine, and on PERF / THERMAL / GARAGE in each tab's own not-connected spot (owner's choice: no new row at the top); `AnomalyStrip` carries only update progress (connection states there moved every
  page). DRIVE's gear module height comes only from the viewport, with no auto-zoom or gear pop; only data availability
  (ECONOMY, the recording strip, VEHICLE alert chips) may add rows below the instruments, and a line under one hero value
  moves the whole page (the rejected "THROTTLE INLET" line). Verify by comparing card edges across demo `at:` frames
- **Opening presentation (#213)** — the dashboard composes and `CanDataService` binds only after the system splash has
  gone (`OpeningState.splashGone`): composing or binding earlier blocked the splash hand-off by up to 1.5 s. It plays
  once per app task (`OpeningState.shouldShow`): cold launch, Force stop, or a new task after Recents dismissal — never
  Home / resume, rotation, tab changes or service rebinds. Keep heavy work out of `onCreate` paths. Debug timing:
  `adb logcat -s openRS_Startup`
- **Header is a priority layout (#224)** — `HeaderRow` measures wordmark, the mode + ESC control, link pill and cog first; REC gets
  the rest and shows the longest form that fits (never cut mid-value). Don't put header chips back in a plain Row
- **Header line count is fixed per layout (#283)** — `HeaderRow` decides one or two lines from the width, density, font scale
  and demo mode only: the worst-case mode + ESC control and link pill that can co-occur (compact, measured, never placed) plus
  the wordmark, the 44 dp cog and the 7 dp REC dot. Never feed live mode, ESC, REC or link state into that decision: a header
  that changes height moves every page. The measured-only copies must stay out of the merged semantics tree, so TalkBack reads
  the control once (`EscHeaderPillTest` walks the merged tree; `HeaderFitMatrixTest` sweeps link and mode at the switch points).
- **Side system bars (#231)** — the root Box pads `WindowInsets.safeDrawing.only(Horizontal)`; never a fixed margin.
  Settings and the BLE picker are dialog windows that Android insets (emulator only). Rotating closes Settings (state not
  saved). Whether a head unit's sidebar is a reported system bar is unknown
- **Snackbars go above the bottom nav and the Custom Dashboard (#268)** — the `SnackbarHost` is the LAST child of
  MainActivity's root Box, not the Scaffold's `snackbarHost`: `BottomNavBar` and the Custom Dashboard overlay are drawn
  after the Scaffold, so a host inside it sits under them — invisible, its action untappable. A UI text dump reports a
  covered snackbar with bounds, so "shown" in a dump is not "visible" — a visibility claim needs a screenshot
- **Screenshot goldens** — `MainScreensScreenshotTest` (`android/app/src/testDebug/`) fails on any changed pixel of the
  main screens against `src/testDebug/screenshots/*.png` (diffs in `app/build/outputs/roborazzi/`). A change that moves
  one of those screens (a merge from staging included) re-records on Linux only — `./gradlew recordRoborazziDebug --tests
  '*MainScreensScreenshotTest*'`; macOS renders other pixels — looks at every changed PNG and commits them with the
  change. Goldens hold demo or synthetic data only: never a real drive, VIN, location or device name. Because of that,
  the privacy scan passes a golden without the reviewer OK (`privacy-ok-compressed`) when it sits directly in
  `src/testDebug/screenshots/`, is named `<words>_font<D>_<D>.png` and is a plain 360 × 720 RGBA PNG (owner's decision,
  Q240; the rule and its limits are in `.github/scripts/privacy-scan.sh`'s header, held by `test-privacy-scan.sh`): a
  new screenshot test at another size or name needs the scan changed first. It is still read against the identifier
  list and by gitleaks. A full `testDebugUnitTest` run fails on a file in that folder no screenshot test drew
  (`GoldenLedger`; a new screenshot test calls `GoldenLedger.written` after each capture). Nothing looks at what a
  golden shows: the rule trusts the folder, the name, the size and the PNG's structure, so the two reviewers still look
  at every changed golden. A pull request that changes goldens is never "Light, no owner words" (Q215): it merges on a
  merge card (Q240). Any other PNG or image in a pull request, a golden in a subfolder included, still needs the OK
- **Mode stage: the one mode + ESC control (owner's design)** — the header control (`HeaderModeControl`) opens `ModeStage`
  over the page. Owner rules: a mode change is one tap, ESC Off is a 1 s hold (TalkBack: double-tap and hold), every step
  back to safer is one tap, no speed limit (`ModeStageControlTest`). The four mode colours are fixed across paint themes
  and amber / orange stay reserved for ESC (`ModeStageRules.modeColor`). "Mode sets" is Ford's table, labelled "per Ford,
  not live"; only its ESC cell is live (0x1C0). Never derive ESC or any other system from the mode: whether a mode change
  resets ESC, whether ESC can be Normal in Track / Drift and the ~4 s confirm wait are unconfirmed on the car, so the
  countdown is an estimate that holds short of the top and only CAN confirms. Any new car fact on the stage names its Ford
  source in `ModeStageRules` (owner: no guessed car facts). The stage closes on Back, a tab change, the header control
  or a swipe up (the owner's ask, #668): only a drag the stage's own scroll did not use counts (`StageSwipeUp`), and a
  close during a wait ends it with no verdict
- **Start-stop is a GARAGE tile that follows the car's report (#642, #799, owner decisions)** — start-stop's one control
  is `StartStopTile` in GARAGE's RS FEATURES card (owner: it is set once and seldom looked at); the Mode stage has none.
  The tile is shown on every car with the link up and its options are off until 0x2D8 has arrived on this connection and
  while its latest frame is older than `StartStop.FRESH_MS` (a held value is not the car's report, #748), and on adapter
  firmware older than USB v1.63 / PRO v1.4 (`FirmwareStartStop`: older Wi-Fi firmware answers OK to the unknown key, so
  nothing may claim a saved choice there). Either option then
  sends one request: the adapter saves it as the choice it applies at every drive start (owner: the choice persists)
  and presses only when the car reads the other state; only a 0x2D8 change held 400 ms confirms a change, also for
  a request whose answer was lost (`StartStopCommand`, `StartStopRules`). The selected option is the car's report, never
  the saved choice (the app does not read it back). The meaning of the bit (set = off) comes from the owner's light
  check and Ford's Focus manual, cited in `StartStopRules`.
  - 0x2D8 is the switch, not the feature: on the one car checked a tune removes start-stop and the switch still flips,
    so the tile's state line says "SWITCH ON / OFF" and no text may say start-stop works or is removed. #642's
    request messages and the options' spoken names ("Car still reports start-stop off", "Start-stop: on") keep
    their wording: they name the car's report and the request, which are the switch's.
  - What the tile says about the engine comes from `AutoStopRecord` as counts, never a verdict (the car has its own
    conditions for stopping the engine, and a stall restarted in place reads as an auto-stop: no tick, no "seen").
    `AutoStopWatch`'s reading of an auto-stop (0x090 keeps arriving, reads the
    engine stopped, then running) is not checked on a car where start-stop runs, and its 5 s / 1 s thresholds are chosen
    values (#799). A standstill ends when 0x2D8 goes stale, so a car that pauses 0x2D8 during an auto-stop would show
    none (not checked, #799). The tile's wording is the owner's
- **Header motion stays out of tests** — the closed control's breathing edge and arrow ripple run only while
  `AppHeader(stageHint = true)`, which MainActivity passes until the stage has been opened twice (`ModeStageHints`). The
  default is off so header goldens and fit tests never capture a moving frame (the LIVE pill's pulse already needs a mask)
