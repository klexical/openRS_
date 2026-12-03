---
paths:
  - "**/android/**"
---
# openRS_ — Source Layout

All source under `android/app/src/main/java/com/openrs/dash/` (`ui/` is in `source-layout-ui.md`, which loads with this file):

```
OpenRSDashApp.kt          — App singleton: liveTelemetry (the only writer) + its read-only views vehicleState / knockEventCount,
                            debugLines, isOpenRsFirmware, firmwareVersionLabel, driveDb, driveRecorder, driveState
can/
  CanDecoder.kt           — 22 passive HS-CAN decoders. decode(id,data,state)→VehicleState?
                            Call resetSessionState() on EVERY new connection (resets modeDetail420 + has420Arrived)
                            has420Arrived gate: Sport/Track resolution blocked until first 0x420 frame received
                            modeDetail420Hex: public accessor for diagnostics logging
  ObdConstants.kt         — All SLCAN query strings, ECU request/response IDs, poll intervals
                            PCM_FAST_QUERIES (TIP act/des, WGDC, KR1–4) + PCM_SLOW_QUERIES (rc.5; 20 DIDs rc.6 —
                            incl. F404 load, F40E timing, F415 O2 V, F423 HP fuel, 0548 LP fuel)
  PcmPollSchedule.kt      — Pure PCM poll schedule: engine running (>400 RPM) = fast group + 1 slow DID
                            per cycle at 150 ms (~0.74 Hz fast), TIP asked twice per cycle (#736); engine off = full sweep + 30 s idle
  ObdResponseParser.kt    — Mode 22 DID dispatch by module (PCM/BCM/AWD/PSCM/FENG/RSProt/HVAC/IPC)
  PidRegistry.kt          — Data-driven catalog decoder; builds index from ForscanCatalog on first load
                            Fallback for ObdResponseParser when DID not hardcoded; stores in genericValues
  SlcanTransport.kt       — Transport interface: open/readLine/writeLine/close; AlreadyOpenTransport (the adapter network's
                            probe transport, handed to the first attempt, #324)
  AdapterProbe.kt         — one probe of the adapter over one Wi-Fi network (#324): the adapter's own protocol reply
                            (WebSocket 101; the Pro's CR / BEL / OPENRS: / frame after the SLCAN init), 2 s; reasons
                            never name the host
  TcpSlcanTransport.kt    — MeatPi Pro: raw TCP 192.168.0.10:35000 (socket source + lookup: the adapter network's, #324)
  WebSocketSlcanTransport.kt — MeatPi USB: WebSocket ws://192.168.80.1:80/ws (socket source + lookup as TCP)
  BleSlcanTransport.kt    — BLE GATT transport: connects and forwards BluetoothGatt callbacks to BleGattCore; GattLink over
                            BluetoothGatt. autoConnect=true after a first success with that MAC (per process). MTU: requests 247;
                            the callback may report a larger MTU (517 seen), and the app uses what it reports (23 on failure)
  BleGattCore.kt          — Android-free setup sequence / writes / framing (#218): layout from BleAdapterProfile (Pro
                            FFF0/FFF2/FFF1, USB FEE0/FEE1, legacy FFE0) chosen from discovered services + characteristic
                            properties (write type, notify vs indicate); bonds once; every wait bounded (write callback 2 s).
                            A write timeout closes the link (the callback names no write — a late one would ack the next)
                            BleTransportTest drives it with a fake GATT (JVM only)
  BleDelivery.kt          — Bluetooth delivery counts for the export's UI timing (#421): per attempt, written by
                            BleGattCore.onNotify (notifications, SLCAN lines completed, most in one), summed per session
                            by DiagnosticLogger.connectionAttempt
  BleDeviceScanner.kt     — BLE device discovery filtered to FFF0 / FEE0 / FFE0 (BleAdapterProfile.SCAN_SERVICES)
                            WARNING: 0xFFE0 is shared by many cheap BLE devices (LED controllers, HM-10 clones)
  SlcanConnection.kt      — Shared connection: retry, SLCAN init, firmware probe, OBD pollers,
                            frame dispatch, DTC scan/clear, ISO-TP reassembly, FPS tracking.
                            SLCAN handshake: waits 3s for valid frame after init before declaring Connected
                            Constructor takes transportFactory: () -> SlcanTransport (+ rpmProvider for fast poll)
                            Single PCM sender — an NRC is attributed only when every outstanding request is one DID and no
                            earlier request is still unanswered (no time releases one — only its own positive reply); queue
                            eviction marks the connection unresolved; 300 ms = poll pacing only, after a write reported sent
                            (none after a possibly delivered one, #333; Request capture: one PCM request at a time, up to
                            2,000 ms, after a possibly delivered write too, gated with a PCM probe, #209); certainly-not-sent
                            writes withdrawn;
                            7F 22 78 keeps the request outstanding (PcmRequestLedger, #216). Pollers take turns per module (#633).
                            OPENRS? probe schedule
                            on its own coroutine (×3, give-up 13 s, late replies accepted, #220); DTC frames diverted by
                            service ID (#215)
                            Command response channel routes +FRS: lines separately from SLCAN frames
                            Every frame write is a `# TX` line in the SLCAN log with what `write()` established
                            (noteWrite / noteWriteFailure for tracked requests; the rest through writeLogged or the DTC scan's send; #209)
  RequestCapture.kt       — Request capture (#209 Step B): the one switch (`shared`), off at every link up / down with a
                            session event (a token per link: an old link's late end is ignored), refused with no link;
                            `WAIT_MS` = 2,000 ms per PCM answer; `LATE_WINDOW_MS` = 5,000 ms pause after a timeout (a chosen
                            value); DTC operations hold the gate while it is on
  AdapterState.kt         — Disconnected / Connecting / Connected / Reconnecting / Idle / Error (sealed, `label` = fixed
                            names for logs — R8 renames the classes) + LinkPhase (OFF/CONNECTING/CONNECTED/RECONNECTING/FAILED)
  ReceivedFrame.kt        — one frame the connection passes on: ID, data and the session time its line was read (#767)
  SlcanParser.kt          — SLCAN frame tokenizer ('t'=standard, 'T'=extended); exact DLC × 2 data (+4 only when timestamped)
  SlcanFraming.kt         — per-connection framing mode (plain / timestamped, locked from the first 8 frames) + counters
  Mode22Frames.kt         — `Mode22`: request DID / positive DID / NRC helpers + `RawReply` (Frame / AmbiguousNrc) for probe matching
  WriteOutcome.kt         — transport write outcome: SENT / POSSIBLY_DELIVERED (GATT 13) / WriteFailure (not sent / uncertain)
  IsoTpBuffer.kt          — ISO-TP SF/FF/CF reassembly; caller sends BCM_FLOW_CONTROL after FF
  TpmsIdReads.kt          — TPMS sensor-ID reads per BCM cycle (#518): all four on a connection's first cycle, then only a
                            position still unmapped in the state and only after a BCM frame since its last read, at most
                            ObdConstants.TPMS_ID_MAX_SENDS each per connection
  ReceptionStall.kt       — gaps on an open connection (#356): frames per quarter second of elapsedRealtime against the
                            connection's own rate (frames over time outside gaps); a gap whose next half second holds a burst
                            of queued frames = RECEPTION_STALL, any other = QUIET_SPAN (claims no cause); a gap with no frame
                            after its first quarter, then the connection's end = nothing; stamped at its start. A gap past
                            the bound or a low start (#513) = one QUIET_SPAN with its full length. Pure, one per
                            connection, fed by SlcanConnection's frame loop. Names gaps; prevents nothing
  LinkEnd.kt              — the session log's LINK_END line when the frame loop ends by itself (#374): the reason (read
                            timeout / adapter closed / `SlcanTransport.readEnd`, e.g. Bluetooth GATT status / read error by
                            class name) + the silence before it; never for a stop (`abort`) or a cancel
  EscCommand.kt           — ESC request + confirmation (#125): window = firmware press plan + 3 s; only a 0x1C0 frame
                            stamped after the request on the same link generation confirms; one request at a time (Busy)
  FirmwareApi.kt          — FirmwareCommandSender interface + WiFiFirmwareApi (REST /api/frs) +
                            BleFirmwareApi (AT+FRS= over SLCAN transport). Both throw BusyException
  LoggedCommandSender.kt  — Wraps the connection's FirmwareCommandSender: every command and its answer go to the event
                            log (`cmd.sent`, `cmd.reply`, #252), a failure as its fixed text
  DriveCommand.kt         — Shared drive mode command flow: executeDriveModeChange() suspend function
                            Accepts FirmwareCommandSender → 2s settle → 15s CAN poll → offer (no further
                            command without the driver's tap, #252 S5)
                            Returns DriveCommandResult sealed class; used by ModeStage
  DriveModeRequests.kt    — When the app last sent a drive-mode request; a reported change outside its 20 s window is
                            logged "not requested by the app" (DM_CHANGE, from LinkSession; #628)
  FirmwareStartupRestore.kt — Firmware older than USB v1.62 / PRO v1.3 restores drive mode + ESC at start-up (#628):
                            mayRestoreModes(label) + the owner's warning text shown on GARAGE (ADAPTER)
demo/                     — DEBUG BUILDS ONLY (DemoMode.AVAILABLE = BuildConfig.DEBUG)
  DemoSimulator.kt        — Pure, deterministic VehicleState generator per DemoScenario (IDLE / DRIVING / WARNING /
                            CONNECTION_LOSS) — same (scenario, t) → same frame; stamps CAN + OBD freshness tags
  TripPreview.kt          — TRIP sample states (`--es trippreview …`): drives / route points / recording DriveState in memory;
                            ids < 0 — TripPage reads them instead of Room and skips every write for them
  DemoMode.kt             — Controller: 25 Hz tick into OpenRSDashApp.vehicleState, pause/reset/scenario, sessionEpoch,
                            DemoFirmwareApi (drive mode / ESC → simulated state), simulated DTC scan/clear
data/
  VehicleState.kt         — Immutable data class; sentinel rules: CLAUDE.md, VehicleState Rules.
  DashLayout.kt           — Custom dashboard layout: DashCell grid, AVAILABLE_FIELDS catalog; JSON via AppSettings
  BoostRule.kt            — BoostSource / BoostReading / BoostRule (policy rc7-boost-v3) / BoostSession / StoredBoost
                            (#207): the one boost rule for every consumer + what a recorded value is; see the boostKpa gotcha
  ChargeTarget.kt         — PCM 0x0304, the charging target (#365): the reply's stamps (+ RUNNING_TAG when decoded with the
                            engine running) and `showable` — the one rule for DRIVE's CHG cell and the Custom Dashboard
  DriveDatabase.kt        — Room DB v17: DriveEntity (+ avgStftPct/avgLtftPct/trimSamples v11, pullCount/knockPullCount v12,
                            peakBoostSource/boostPolicy v13), DrivePointEntity (+ boostSource/baroKpa v13), KnockEventEntity
                            (+ cylinder v11, boostSource v13), DtcCodeEntity (+ failureType v13, warningLamp v17),
                            DriveDao, migrations
                            v1→…→v17 (v12 rescales stored TIP ×903.81/128; v13 columns nullable, never backfilled — null =
                            recorded before the rule; checked on the emulator from a real v12 DB; v17's warningLamp
                            nullable, never backfilled — null = saved before v17, not "no lamp")
  DriveState.kt           — Live drive state flow: `phase` (IDLE / STARTING / RECORDING / PAUSED) + `pauseReason` (HAND / LINK),
                            peaks, recentPoints, fuel; `isRecording` = open (recording or paused), `isPaused` (#316)
  DriveLabel.kt           — the one label for a drive (STARTING / REC / PAUSED / PAUSED · NO LINK / PAUSED · ENGINE OFF) and the
                            commands offered beside it; the notification, DRIVE's strip and TRIP's chip and buttons read it; the header
                            shows REC or plain PAUSED (#316)
  PendingSummary.kt       — Post-drive summary queued (DriveRecorder.pendingSummary) until closed on TRIP — shown once
  DtcResult.kt            — module, code, description, status (ACTIVE/PENDING/PERMANENT/UNKNOWN)
  DtcModuleSpec.kt        — name, requestId, responseId for DTC scan targets
  ForscanCatalog.kt       — Lazy loader for assets/pids/forscan_modules.json
  LiveTelemetry.kt        — Live telemetry (GLOSSARY.md; android/docs/adr/0001): the only writer of the live readings and the
                            only feeder / resetter of the running figures (LiveTelemetryWriterGuardTest). Feeds: a decoded CAN
                            frame (returns a finished perf run; the service saves it), an OBD reply (+ the drive's GPS fix),
                            demo ticks. Resets: newConnection (every reading, #600) / userReset / resetPeaks / demoReplay / demoExit.
                            No Room, GPS or recorder; wall clock passed in; tells ThermalReadinessSession through Thermal
  AutoStopWatch.kt        — Engine auto-stop watch (#799): pure, one per connection, fed by LinkSession from 0x090 / 0x130 /
                            0x2D8; a stop = a standstill ≥ 5 s with the switch reported on, an auto-stop = the engine read
                            stopped ≥ 1 s then running inside one. Not checked on a car where start-stop runs
  AutoStopRecord.kt       — The watch's totals across sessions (two numbers in prefs, read on first use) for GARAGE's tile +
                            its `ss.stop` / `ss.autostop` event-log lines and SS_STOP / SS_AUTOSTOP session events; nothing in demo
  FuelEconomy.kt          — Real-time fuel economy: 60s rolling window, instant/avg, distance-to-empty
  FuelUsed.kt             — Fuel used from the gauge (#336): a figure only after a drop of 4 steps (0.4 % each); a start on
                            the 100 % clamp moves to the first reading below it; the drive's figure and DRIVE's cell share it.
                            FuelSpan (#517): fuel used and the average over one span from the fuel start; the standstill
                            rule is its KDoc and `FuelSpanTest`
  PerformanceTimer.kt     — 0-60 / 0-100 timer using CAN speed: IDLE → ARMED → RUNNING → FINISHED
  SessionDatabase.kt      — Room DB for session snapshots: SessionEntity, SnapshotEntity, SessionDao
  BoostSweepStats.kt      — Target-vs-actual boost delta analytics; rc.5 uses fresh-only samples;
                            rc.6 adds avgWgdcAtPeak (≥ 90 % of peak TIP) + byGear (gauge PSI vs std atm)
  BoostSessionLog.kt      — Live 90 s window of fresh TIP decodes (+ target/WGDC if ≤ 2.5 s old) for the POWER
                            BOOST SWEEP chart; fed and reset only by LiveTelemetry
  FreshnessGate.kt        — Per-drive gate: polled values recorded once per decode, never pre-drive
  KnockCapture.kt         — Per-cylinder knock events from fresh KR (retard POSITIVE, ≥ 0.1°)
  KnockStats.kt           — Shared knock aggregation: half-open buckets, per-cylinder split
  KnockSessionLog.kt      — In-memory session knock capture (no recording needed), cap 2,000, own FreshnessGate +
                            PullTracker; fed and reset only by LiveTelemetry
  PullTracker.kt          — Streaming WOT pull detector (≥80 % throttle, ≥2,500 RPM, ≥2 s; ≤2 s gaps) + knock attribution
  FuelTrim.kt             — FuelTrimAccumulator (fresh + warm STFT/LTFT avg) + FuelTrimDrift alert (±8 %)
  DriveThermalRecord.kt   — Drive thermal record (thermalPeaksJson v2): DriveThermalTracker (recorder, profile segments),
                            DriveThermalReview (TRIP TEMP badge + summary; PROFILE / LEGACY array / NONE), 95 % of crit in °C
  TripState.kt            — PeakType enum (RPM/BOOST/LATERAL_G/SPEED) + PeakEvent data class
  WeatherData.kt          — OpenWeatherMap snapshot: temp, wind, humidity, icon-to-emoji mapping
diagnostics/
  DtcScanner.kt           — UDS 0x19/02 scan across PCM(7E0)/BCM(726)/ABS(760)/AWD(703)/PSCM(730)/GFM(7D2); runScan/interpret =
                            the one path (full scan, auto-scan, retry); only DtcReply.Positive → OK (#215)
  DtcScanLedger.kt        — the session's DTC export record (DiagnosticLogger.dtcScans): begin (RUNNING) / progress /
                            complete / fail / cancel / interrupt / retry; cleared by sessionStart, stale tickets can't publish
  DidProbeScan.kt         — DID prober scan loop (`runDidProbeScan` → `DidProbeEnd` Complete / Stopped /
                            Failed(did, reason, sent)); records the labelled ProbeSession (see the DID prober gotcha, #249)
  DiagnosticLogger.kt     — Thread-safe singleton: frame inventory (opt B), decode trace, SLCAN log (opt C)
                            SLCAN log also holds the app's requests: `# TX` lines with a time taken before the write and
                            the write's result (`logTxLine`, `txStamp`, #209); lines dropped at the cap are counted
                            The log's lines go to RawLogStore; `rawLogSession` / `rawLogText` read them back
                            Pre-allocated hex lookup table; hex conversion outside lock for reduced contention
                            VIN masking at one write-time choke point (#260): 0x40A C1 pages, 0x405 pages 10/11/12,
                            0xF190 replies incl. consecutive frames (page rule), plus any frame holding 4+ consecutive bytes of
                            the assembled VIN (content layer, `VIN_RUN_MIN = 4`); raw log data → 00 (ID/DLC/timing kept),
                            inventory/trace → **, and every stored probe reply at export read once the VIN is known (`probeSessions`); counted
                            separately in LOG LIMITS; `ExportCounters` = one locked reading for both files
                            TPMS sensor IDs (BCM 0x280B / 0x280F–0x2812 replies + any known ID, #562) and 0x398's last six bytes
                            (#527) masked at the same choke point, each counted in LOG LIMITS
                            sessionTransport field: transport label for diagnostic reports and share intents
  EventLog.kt             — The event log (#252): one JSON line per event in `diagnostics/events/session_<n>.jsonl`, written by
                            one thread behind a fixed queue (`emit` never blocks); 20 MB per session, 20 sessions /
                            50 MB kept, pruned at session start; `copy` / `indexJson` for the export; nothing in demo mode
  CommandLog.kt           — `CarControl` (drive mode, ESC, start-stop: how the car's report reads) + the event log's `ui`,
                            `cmd.sent`, `cmd.reply`, `change` and `cmd.result` lines; `req` by the 20 s request window
  RawLogStore.kt          — The raw log on disk (#767): gzip segments per session under diagnostics/rawlog/, size cap
                            keeping the newest part, free-space floor; `copy` writes it back as text; `onGrew` tells
                            SavedLogs when it has taken more room
  LogStorage.kt           — The saved logs as one budget (#767): what "Keep logs for" and "Storage limit" delete, the
                            exported mark, usage, clear. Pure file rules, the clock passed in
  SavedLogs.kt            — LogStorage's app side: one background thread applies the two settings (app start, raw log
                            grew, export written, SAVE); `clear` = the files + connection and fault-scan history
  DiagnosticExporter.kt   — ZIP orchestrator + share intents + crash history; delegates format generation
                            to DiagnosticReportBuilder and DriveExportBuilder; rc.6 adds drive_knock_session_*.csv (KnockSessionLog)
                            putBuildIdentity: the build + the Android release and API level, nothing else about the
                            phone (#373), in every manifest.json and the detail JSON's meta
  DiagnosticReportBuilder.kt — Diagnostic summary text + JSON detail (JSONObject/JSONArray, no hand-rolled strings);
                            `buildSummaryAndDetail` takes one `ExportCounters` snapshot (linkIntegrity / logLimits /
                            nrcUnattributedTotal agree between summary and detail on a live export); UI TIMING / `uiTiming` (#421)
  UiTiming.kt             — UI timing for the export (#421): MainThreadLag (lateness of CanDataService's 100 ms Main ticker),
                            FrameTimes (frame durations by MainActivity's settled tab), LinkLockWait (an OBD merge's wait for
                            the link lock); count, strictly-over edges, longest; pure, each locks itself; DiagnosticLogger
                            holds one of each, reset at sessionStart (UiTimingTest, UiTimingExportTest)
  DriveExportBuilder.kt   — Pure-function builders: GPX track, CSV telemetry, drive summary, DTC report
                            A reading not yet received (its sentinel) = empty CSV field / no GPX element (#523);
                            GPX times to the ms, no <ele> (#524)
  DtcDatabase.kt          — 873-code bundled Ford DTC lookup (from res/raw/dtc_database.json)
  CrashReporter.kt        — Installs UncaughtExceptionHandler; persists CrashTelemetryBuffer to disk; one file per crash
                            (crashFile: `_2`, `_3` … for crashes in the same second, #511); holds a 128 KiB heap reserve
                            the handler drops first (#552)
  CrashTelemetryBuffer.kt — 300-snapshot ring buffer of VehicleState (`CAPACITY`), one per 100 ms slot = the last 30 s
                            (#521); flushed on crash to JSON (+ heap, #510), a minimal record first, then the full one
                            renamed over it (#511)
  HeapSample.kt           — one reading of Java heap used / size / limit + native heap, KiB (#510): FPS timeline points and
                            the crash record; never throws
  ReplyCount.kt           — Mode 22 replies per module for the export (#514): requests from `# TX` lines, replies from
                            logObdFrame; answered / rejected / no reply within 1 s / late / pending only, answer-time
                            buckets, longest miss run per DID. A count, not attribution (the ledgers keep that); pure
  ResearchPlan.kt         — the research run's targets (#708): module addresses (the app's own, plus first-contact ones;
                            those from another Ford platform are `confirmed = false` and labelled so), `quick` (identification
                            + catalog DIDs), `deep` (one module's `sweepRanges`, shared with the DID prober)
  ResearchRun.kt          — the guided research run (`shared`): fault-code scan, read-only Mode 22 per module through
                            `runDidProbeScan`, fault-code scan; stops when the car moves (no closing scan), on STOP or a
                            failed query; `refusal` = why it cannot start. Pure over `Io` (ResearchRunTest)
  PressWatch.kt           — passive bit-change watch (`shared`): 5 s baseline, then which bytes / bits of which IDs change;
                            fed by LinkSession's frame path, sends nothing; stop writes PRESS session events (positions
                            and counts only)
service/
  CanDataService.kt       — Bound service, foreground only while a connection runs (ForegroundController);
                            Wi-Fi: connects on the adapter network (#324; sockets bound to it, onLost only for it);
                            BLE-gated auto-reconnect; owns connection lifecycle
  AdapterNetworkFinder.kt — finds the adapter network among the joined Wi-Fi networks: probes each, re-probes every 5 s
                            for up to 60 s, hands the open transport over; generic over the network type (JVM tests)
                            + HandOver: the probe's open transport, closed unless a connection takes it
                            Transport selected by connectionMethod (WiFi vs BLE) + adapterType (TCP vs WebSocket)
                            Reports link events to the recorder (connection lost / back, engine running, auto-record switched, demo
                            entered) and applies no recording rule itself (#316)
                            onTaskRemoved (#212 option 2): ends only an initial attempt where Cancel is offered; saves nothing
  SessionSnapshots.kt     — the connection session's row and its 5 s snapshots: one job, set before it runs, closed by
                            the job that opened it (#719)
  LinkOwnership.kt        — process-wide connection ownership (#212): generation, phase, manual-connect block, cancel
                            policy; autoStart / publish / deliver run under one lock (LinkOwnershipTest); memory-only
                            task-removal hold released at the next bind (`onActivityBound`); `connectionEpoch` per connection
  LinkPresentation.kt     — AdapterState → LinkPhase, notification text (+ the drive's label, `DriveLabel`), offersCancel (the one rule)
  AutoRecordPolicy.kt     — what the recorder does when a connection sees the engine running (#316): recording or starting →
                            keep; a link pause → resume within 15 min of the loss, else save it and start a new drive; a hand
                            pause → keep (only RESUME / STOP end it); no drive open → start if auto-record allows
  DriveRecorder.kt        — Room-backed drive recorder: start/stop/pause/resume, 1 Hz GPS + telemetry
                            FusedLocationProviderClient @ 1 Hz; every point written as recorded (POINTS_PER_FLUSH = 1) + the summary
                            on the open row every CHECKPOINT_MS (10 s), kept by a drive closed at launch (#512); peak tracking
                            Per-drive state = `DriveRun` (#236); STOP = one-transaction re-read + recorder columns; feeds
                            `LapTimer` every recorded fix (#237). Seams (geocode, LocationSource, onSummary) for tests only
                            `isFinalizing` while any drive is still being saved, or a cancelled start's cleanup runs (#329; a STOP's
                            save is tracked before the state says not recording)
  WeatherRepository.kt    — OpenWeatherMap /data/2.5/weather (BuildConfig.OPENWEATHER_API_KEY)
  HudOverlayService.kt    — Floating HUD overlay (boost/RPM/oil temp); piggybacks CanDataService notification
update/
  UpdateManager.kt        — In-app update orchestrator: check → download → install via GitHub Releases API
  UpdateChecker.kt        — GitHub Releases API client (#364): Stable asks for the release marked Latest first and pages
                            (100 at a time while GitHub names a next page, ≤ 10 pages) only when that is not an Android
                            stable (assumes Latest is kept on the newest Android stable); Beta reads one page of 100; the APK is
                            the asset named exactly openRS_v<name>.apk; the choice is by version, never list position
  AppVersion.kt           — version parsing and ordering for updates: stable, `-rc.N`, `-nightly.YYYYMMDD` (#322); within one
                            base RC < nightly < stable; a nightly is offered on Beta only
  UpdateState.kt          — Sealed class: Idle / Checking / Available / Downloading / ReadyToInstall / Error
```
