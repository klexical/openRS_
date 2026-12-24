---
paths:
  - "**/com/openrs/dash/service/DriveRecorder.kt"
  - "**/com/openrs/dash/data/Drive*.kt"
  - "**/com/openrs/dash/**/*Lap*"
  - "**/com/openrs/dash/data/PendingSummary.kt"
  - "**/com/openrs/dash/data/TripState.kt"
  - "**/com/openrs/dash/data/SessionDatabase.kt"
  - "**/com/openrs/dash/demo/TripPreview.kt"
  - "**/com/openrs/dash/ui/trip/**"
  - "**/com/openrs/dash/ui/MainActivity.kt"
  - "**/com/openrs/dash/diagnostics/DriveExportBuilder.kt"
  - "**/android/app/src/test/java/com/openrs/dash/*Drive*"
  - "**/android/app/src/test/java/com/openrs/dash/*Thumbnail*"
  - "**/android/app/src/test/java/com/openrs/dash/*PointBuffer*"
  - "**/android/app/src/test/java/com/openrs/dash/*StopFlush*"
  - "**/android/app/src/test/java/com/openrs/dash/*Recorder*"
---
# openRS_ Known Gotchas — Drive recorder, laps and the TRIP tab

- **TRIP map: created on TRIP, then retained** — the pager composes neighbouring pages, so `TripPage` creates `DriveMap`
  only once TRIP is the settled page and then pins itself: one MapView for the activity's life. Off screen its lifecycle
  is capped at CREATED and its inputs are held, so anything infinite-animated or modal inside TRIP must gate on `visible`
  (rec pulse, lap timer, post-drive summary sheet, every 1 s `wallClockMs()` clock: `TripHiddenRecompositionTest`, #629)
- **Navigation swipe + TRIP map isolation** — pager swipe is disabled while a finger is on the map (`onMapTouched` →
  `mapTouched` in MainActivity). `nestedScroll` does NOT work for this: Google Maps is an `AndroidView` that dispatches no
  Compose nested-scroll events, so the map Box's `pointerInput` monitors (does NOT consume) touches. The Google logo cannot
  be removed (Maps Platform ToS)
- **Recorder only stores fresh polled values** — `DriveRecorder` gates TIP, target, WGDC and fuel trims with
  `FreshnessGate.takeIfCurrent()`. It checks age and uses `takeReceipt()` to consume each eligible decode once.
  Only feeds without elapsed receipt times fall back to `takeIfFresh()`. Record missing TIP and target as 0.0,
  missing duty as −1.0. Reusing a held value would repeat one report across multiple points.
- **A drive's state belongs to its `DriveRun` (#236)** — never move per-drive state back into recorder fields:
  auto-record's finalize + start and START right after STOP overlap the old drive's finalization. STOP writes only
  recorder-owned columns (the user's name / tags win; a deleted row gets no laps, thumbnail or summary)
  (`DriveFinalizeTest`)
- **Laps (#237)** — one `LapTimer` per recorder: TRIP takes `recorder.lapTimerForUi()` and never installs its own (a
  recreated activity would put an unarmed timer on the recorder mid-drive and STOP would lose the laps,
  `LapRecreationTest`). The 2 s fix age a lap needs is unmeasured on phones (late / batched fixes → no laps; read
  `STALE=` at STOP). The `LapTimer` logcat line ships in release builds and carries no coordinates. Lap `peakBoostPsi`
  is a mixed-source `read()` value — never display or export it
- **STOP waits for the drive's out-of-loop point writes (#241)** — writers outside the loop hold the run's
  `outsideLoopWrites` lock around take + insert; never wait on another drive's lock (`ThumbnailInputRegressionTest`).
  - Only a real failure counts in `failedPointWrites`: a `catch (Exception)` around `withContext(NonCancellable + IO)` in
    a cancelled `finally` counts the rethrown cancellation as a failure (`StopFlushOutcomeTest`).
  - The point buffer has one monitor (`DriveRun.addPoint` / `bufferedCount` / `takePoints`); never suspend inside it, and
    keep `pointsBuffer` an `ArrayList` (`PointBufferRaceTest` swaps it by reflection).
  - Known gap: `DiagnosticExporter.share` ships a ZIP without drive files on a null snapshot, silently.
- **`lap_sessions` has no FK to `drives`** — after any drive deletion call `deleteOrphanLapSessions()` (laps cascade from
  lap_sessions). Sessions older than 30 days are pruned at each connection start (by design)
- **A position belongs to one drive (#311)** — anything that records or places a position reads
  `DriveRecorder.freshFix()` (`CarPosition.placeable`: the recording drive's own fix, at most `CarPosition.MAX_FIX_AGE_MS`
  old): before the drive's first fix and in a GPS gap a note / MARK has no position and SET S/F is refused. Never carry a
  fix from one drive into the next, and never record the platform's last-known fix as a drive position. Anything that
  shows the car's position (TRIP's dot and readout) reads `CarPosition.shown`; a fix's age is `CarPosition.ageMs`
  (#320, `CarPositionTest` fails on any other reader)
- **One TRIP observation clock** — provider acquisition elapsed time qualifies drive/interval membership and the
  original Location remains the source of coordinate age and lap timing. Point, matching telemetry/research rows,
  peaks and thermal profile segments use the wall/elapsed observation frozen at callback delivery, before the
  database queue. An acquired coordinate may have been measured earlier: CSV/GPX time is the recorder observation,
  not a claim of synchronized GPS acquisition and vehicle telemetry. Coordinates retain the existing provider
  delivery order; do not infer synchronization or sort them by acquisition to reinterpret the current telemetry.
  A delayed provider callback cannot backdate later received RPM/motion or a recovery checkpoint to its older
  acquisition time. Do not replace the saved clock on dequeue, and do not rewrite existing rows.
- **A drive's job exists before it runs (#314)** — `startDrive` assigns `recorderJob` on the caller's thread before
  starting it. Never assign the job from inside its own coroutine or after a launch: a STOP that reads it first neither
  cancels nor joins the loop (`DriveStartStopRaceTest`)
- **Two kinds of pause, one owner (#316)** — the recorder owns the drive's phase and takes commands and events; nothing
  else sets it. A hand pause ends only by RESUME or STOP; a link pause follows `AutoRecordPolicy` and `STALE_LINK_PAUSE_MS` (15 min). Every surface
  shows the drive through `DriveLabel.of`. Terms: `GLOSSARY.md`
- **Every running save is tracked (#329)** — `isFinalizing` and `durabilityBarrier()` read the set of save jobs still
  running. Never back them with one "latest job" slot: a later drive's quicker save, or a start cancelled by STOP, would
  hide an earlier save that is still writing, and the foreground service could be released under it
- **A parked drive adds no distance (#335)** — the loop drops a GPS step only while `DriveState.carParked` (fresh 0x130
  speed of 0); a car with no known speed keeps its steps (`ParkedDistanceTest`, `NewConnectionServiceTest`)
- **A parked stretch is drawn still, and stored as reported (#442)** — TRIP's map draws a point the car stood still at
  (`parkedPoints`: a stored speed of exactly 0, on a v16+ point or in a drive whose points show the car's speed) where
  the route already is (`DriveMap.drawnPositions`, used by the route, pause marks and the finish flag). Never drop or move
  the stored point itself: exports and the drive record keep every fix (`ParkedRouteTest`). Not applied to route
  thumbnails or the replay's moving dot
- **A drive's summary is built one way (#321)** — STOP, the export of a drive still recording and a drive closed at the
  next launch all go through `DriveRecorder.summarize`. Never read the run's accumulators from outside the loop while it runs: an export reads the loop's
  published `SummaryParts` (`DriveSummaryOneRuleTest`)
- **A stored speed is a current 0x130 reading or none (#515)** — the loop stores `DriveState.freshSpeedKph` (stamp at most
  `BoostRule.LINK_FRESH_MS` old), else `DrivePointEntity.NO_SPEED` (−1). Any new reader of a stored point's speed goes
  through `speedReadingKph()`: exports write an empty field, the drive's average / top speed leave it out, and a point
  with no speed is never parked. Points from before #515 always hold a value (`RecorderStaleSpeedTest`)
- **A process death loses at most the point being written (#512)** — the loop writes every point as it is recorded
  (`POINTS_PER_FLUSH` = 1; batch tests pass `pointsPerFlush`) and every `CHECKPOINT_MS` writes `summarize`'s live summary
  to the open row (endTime stays 0), so a drive closed at the next launch keeps it. A new
  per-drive in-memory figure goes into `summarize`'s live branch, or a crash loses it. Each completed lap rewrites the
  drive's one lap session (`LapTimer.lapsSoFar`), and STOP replaces it (written first, older removed after; no laps removes
  it). The drive started after the restart is a separate drive (#512) (`RecorderProcessDeathTest`)
- **A stored car value is a current reading or none (#722, the owner's decision)** — beside speed (#515), a point stores
  RPM, throttle, lateral / longitudinal G, wheel speeds, brake pressure, steering and the gear only while their frame's
  receipt stamp is at most `BoostRule.LINK_FRESH_MS` old (`PointGap.of` uses the exact 0x090 receipt for RPM), and tyre readings only within `PointGap.TYRE_FRESH_MS`. Otherwise it stores the column's neutral value
  and the value's bit in `drive_points.noReading` (v16; null = recorded before, as recorded, never backfilled). Any new
  reader of these columns goes through `rpmReading()` and its siblings: exports write an empty field or no element, TRIP
  shows a gap / "— —" / Dim, and the drive's peaks and pulls leave the point out (`RecorderHeldValuesTest`). A
  recorder test whose points should hold these values builds its state with `carValuesCurrent()`. Stamp each temperature
  and fuel separately. Use `tempAvail` for temperatures, the 2 s CAN window for 0x380 fuel, speed and bookmark RPM,
  and current speed for lap crossings. Sapphire must accept an empty `rpm` before such an export reaches it
- **Recorded PERF inputs (#718, #722)** — use current 0x130 and the adapter's monotonic receipt times. A gap above
  two seconds during a run can keep only a completed split. Use 0x090 for RPM at a speed receipt. Save both finish
  paths with `toPerfRun`. Read RPM via `launchRpmReading()` and `peakRpmReading()`. A null `rpmGaps` predates Room 19.
- **Extreme readings (#251)** — keep live values and raw logs. For history, speed above 320 km/h or oil above 160 °C
  needs two consecutive extreme reports from that source within one second, within 5 km/h or 2 °C respectively.
  From rest (below 3 km/h), a rise of ≥20 km/h in 200 ms needs a second speed report. From idle (500–1,200 RPM),
  a rise of ≥1,000 RPM in 100 ms needs a second RPM report. Require separate receipts within one second and
  within 5 km/h or 200 RPM. Only the confirming report can enter peaks, PERF, new recordings and traces.
  A change of at least 5 °C from the accepted oil or coolant reading within 500 ms also needs a
  second report from the same source within 1 s and 2 °C. A return within 5 °C (exclusive) of the accepted
  temperature is immediate. Use the exact receipt time before stamp throttling. Leave live alerts unchanged.
  Ambient changes of at least 3 °C in 500 ms need confirmation from the same CAN ID (0x340 or 0x1A4) for
  drive points and both PERF finish paths. A stale or unconfirmed reading stays missing, including when a timer ends by hand.
  Boost in 248–255 kPa gauge also needs two consecutive 0x0F8 frames in that range within one second.
  Only the second qualifies. These recording thresholds do not establish vehicle maxima.
  Reset and reconnect clear corroboration. Keep ordinary readings and other signals independent.
- **Location is asked where a drive can start (#773)** — nothing asks for location at launch. TRIP's START asks, and
  "Auto-record drives" asks through `AutoRecordLocationGate` (MainActivity), because such a drive starts with no START
  tap. Any new way to start a drive without START needs its own ask: without the permission the drive is saved with no
  route and nothing says so (`ConnectStatesTest`). Android's own prompts were not run on a phone or an emulator
