---
paths:
  - "**/com/openrs/dash/diagnostics/**"
  - "**/com/openrs/dash/ui/DiagPage.kt"
  - "**/com/openrs/dash/can/SlcanConnection.kt"
  - "**/com/openrs/dash/can/*Ledger*"
  - "**/com/openrs/dash/service/CanDataService.kt"
  - "**/com/openrs/dash/ui/DidProberSection.kt"
  - "**/com/openrs/dash/ui/PidBrowserSection.kt"
  - "**/com/openrs/dash/data/Dtc*.kt"
  - "**/android/app/src/test/java/com/openrs/dash/*Dtc*"
  - "**/android/app/src/test/java/com/openrs/dash/*Probe*"
  - "**/android/app/src/test/java/com/openrs/dash/*Diagnostic*"
  - "**/android/app/src/test/java/com/openrs/dash/*Export*"
---
# openRS_ Known Gotchas — DTC scans, DID prober, diagnostic export

- **One DTC record per export** — `DiagnosticExporter.export` reads `DiagnosticLogger.lastDtcScan` once and passes it to
  the summary and the `dtc_scan_*` files; never read the ledger again inside one export
  (`DiagnosticExportDtcSnapshotTest`)
- **DTC scan truth (#215)** — a module is OK only for a valid positive `59 02 …` reply (`DtcReply.classify`). The export
  record is published only through `DiagnosticLogger.dtcScans` (`DtcScanLedger`): never write a DtcScanRecord directly,
  and GARAGE's screen, export and header count publish only when the ledger accepts the ticket (`DtcScanView`). Emulated
  only: no real-module capture (#215). Freeze-frame sub-function numbering (app 04 / 05 vs ISO 03 / 04) is unverified,
  best-effort
- **Share intents set ClipData** (`DiagnosticExporter.shareClip`) beside `EXTRA_STREAM` — `createChooser` only passes the
  read grant to the share sheet through ClipData; without it the sheet's preview logs `Permission Denial … intentresolver`
- **Diagnostic-export adapter status (#233)** — `/check_status` belongs to the session (stale tokens are dropped) and an
  export builds text and JSON from one `AdapterStatusSnapshot`. The `Firmware :` line is the OPENRS? handshake — never
  derived from `/check_status` (`fw_version` there doesn't identify an openRS_ build)
- **Text from outside the app → `LogText.sanitize[Reason]`** (probe write failures #220, DTC write failures #215): printable,
  bounded, MAC / `WiC_…` / long hex masked. Probe events use `SlcanTransport.kind`, never `transport.label` (BLE label has
  name + MAC); non-frame adapter lines are counted, never logged
- **DTC scan writes and retries (#215)** — every scan write goes through `send(module, DtcStage, frame)` and a failed one
  reads its failure word, never `sent`; `DtcRawScan.statusWithoutReply` is the one rule for progress and result. A retry
  carries its own note (`DtcScanLedger.withNote`), and GARAGE's NOT SCANNED row reads the displayed result
  (`DtcScanView.notScannedText`), never `DiagnosticLogger.lastDtcScan` (a newer scan would label an older row)
- **DID prober (#249)** — the scan runs in `diagnostics/DidProbeScan.kt`; `DidProberSection` only starts it and shows the end.
  - A failed query never reaches the UI scope: it ends the scan as `DidProbeEnd.Failed` with one sanitized `PROBE` event.
    The failed DID is never retransmitted; only a new scan started by the user sends again.
  - "Nothing was sent" rests on one shared message, `QUERY_NOT_CONNECTED`, not an exception subclass: R8 renames classes
    and `LogText.sanitizeReason` prints the simple name. A transport closed but not yet torn down, and a BLE refusal before
    the write, still read "may still have received it" (known limit, #248).
  - A probe reply must match the module's response ID + 0x62 + the probed DID; every other frame goes back to the poll path,
    and a `7F 22` is charged to the probe only when its ledger can attribute it (#250). A multi-frame positive shows only
    its first-frame bytes (no flow control sent). Over BLE, GATT 13 is "possibly delivered", so a scan does not stop at the
    first DID.
- **Export schema version (#253)** — `EXPORT_SCHEMA_VERSION` (`DiagnosticReportBuilder.kt`) is written at the root of every
  `manifest.json` (diagnostic, drive, batch) and of the diagnostic detail JSON, plus one summary header line. Absent = rc.7 or
  earlier. Bump it only for a change a reader could misread (a field or file removed or renamed; a type, unit, scale or meaning
  changed); additive changes keep the number, and readers detect an added section by its presence. `manifest.json`'s own
  `version` is a different number: always 1 on every export; don't bump or reuse it. Sapphire (`web/src/lib/exportSchema.ts`)
  never blocks on it and notes a higher number on the dashboard; a bump needs Sapphire's `KNOWN_EXPORT_SCHEMA_VERSION`
  raised when it learns the new contract.
- **Adapter lines and diagnostic logs are bounded, and the export says when a limit was reached (#253)** — every received
  line, WebSocket upgrade, session event list, inventory, trace, SLCAN log and probe list has a cap, and reaching one is
  counted in LOG LIMITS / `logLimits` (`BufferBoundsTest`). The SLCAN log's cap is a size, and it drops the oldest lines
  (see "The raw log is compressed while it is recorded"). A new log or collection in `DiagnosticLogger` gets a cap and a
  count the same way.
- **Public export fixtures carry synthetic times only (#253)** — the Sapphire fixtures under
  `web/src/lib/__fixtures__/android-export-rc8/` use the stamp `…_20260101_000000` and `exportedAt` 1767225600000
  (2026-01-01T00:00:00Z, offset zero), written by the sample writer in `ExportSchemaVersionTest`, which fixes every
  `yyyyMMdd_HHmmss` stamp and `exportedAt` at write time (the exporter has no injectable clock); rc.6's fixtures use
  `…_20261026_120000`.
- **VIN masking is export-only and has three layers (#260)** — on a real car the VIN is on 0x40A (C1 pages) AND on 0x405
  (pages 10 / 11 / 12 by byte 0; one car), and a DID 0xF190 reply carries it too.
  - **Layers.** One choke point in `DiagnosticLogger` masks those pages and 0xF190; a content layer masks any frame with 4+
    consecutive bytes of the assembled VIN (`VIN_RUN_MIN = 4`), request lines included; stored DID-prober replies get the
    same run mask at export read time, but only once the VIN is known, so an export written before the VIN is decoded keeps
    a probe reply's bytes (cold start only; pinned by a limit test). Raw log bytes → `00` with ID / DLC / timing kept;
    inventory, trace and probe CSV → `**`.
  - **Limits.** GARAGE still shows the VIN and the DID prober's on-screen list still shows the reply bytes — never claim the
    app hides it. Older ZIPs on the device are untouched: exports made before this masking can hold the VIN (#260). A
    test that scans an export for the VIN proves nothing unless the fake adapter sends 0x405.
- **The raw log holds the app's own requests (#209)** — every CAN frame the app writes is one `# TX` comment line in the
  SLCAN log (`# TX (relative_seconds) can0 ID#DATA <result>`), timed before the write and written when the result is known.
  - Order by the time field, never by line order: a reply can stand before its request's line (a Bluetooth write still
    returning).
  - The result is the link-integrity word from `SlcanTransport.write`, never `writeLine` (on Bluetooth `writeLine` drops a
    possibly delivered outcome); a failed write is a line too, never `sent`.
  - A new frame write site logs through `noteWrite` / `noteWriteFailure` (tracked requests), `writeLogged`, or the DTC
    scan's `send`; no header line starts with `# TX `.
  - Readers match frame lines anchored at the line's start (`check_export.py`, `tools/replay/candump_to_slcan.py`): keep
    that anchor. No build has been loaded in SavvyCAN, and Kayak was not read, so no text in the app names either as
    compatible until that load is done once (`RequestLogTest`, `RequestLogExportTest`, `SlcanLogTimeFieldTest`)
- **A received frame's time in the raw log is when its line was read (#767)** — the frame loop takes the session time
  as each line comes off the link and the frame carries it (`ReceivedFrame.atRelMs`) through the connection's buffer
  and the readings' update to `logFrame` / `logUnknownFrame` / `logObdFrame`; the trace and the inventory's samples use
  it too. A new path that logs a received frame passes that time, never "now" at the log call: the gap between the two
  grows with load, which is when the times matter. So lines are not in time order across kinds either (a module reply
  is logged by the frame loop, a broadcast frame by the collector): order by the time field.
  - A frame refused as shorter than its ID's decoder reads (#551) is a `# RX (time) can0 ID#DATA refusedShort` comment
    line, masked like a frame; it is in no inventory, trace or count but the refused ones. A line that does not parse
    as a frame is still never written anywhere (#253). No header line starts with `# RX `.
  - The session clock is still the phone's wall clock: a clock correction during a session moves every time after it.
    The adapter's own frame timestamp is not kept: the app never asks for it (`Z1`), and a connection another client
    left timestamped has its suffix checked and dropped (`FrameArrivalTimeTest`)
- **UI timing in the export is counts only, per session (#421)** — `uiTiming` / UI TIMING counts main-thread lateness,
  frame durations by settled tab, link-lock waits and Bluetooth delivery; never a clock time, reset at `sessionStart`,
  additive (no schema bump; Sapphire ignores it). The listener sees the activity's window only: a dialog window's frames
  (Settings, the BLE picker) are not counted (`UiTimingTest`, `UiTimingExportTest`)
- **Heap use in the export and the crash record (#510)** — FPS timeline points and the crash record carry heap numbers
  (`HeapSample.read`, KiB). Numbers only: no clock time, nothing from the car. Every build, not debug only (owner
  decision, #510). Additive: no schema bump; Sapphire's import ignores them (`HeapExportTest`)
- **Mode 22 replies per module in the export (#514)** — `ReplyCount` (`DiagnosticLogger`'s, cleared by `sessionStart`)
  counts every single-frame Mode 22 read from its `# TX` line (`logTxLine`, time before the write; certainly-not-sent
  writes skipped; prober reads included) and every module reply from `logObdFrame`, the one place each reply passes once.
  A new reply path that skips `logObdFrame`, or a request write that skips `logTxLine`, falls out of the count. It is a
  count, never attribution: the ledgers still decide which DID an NRC is charged to. A positive answers the newest waiting
  request of its DID that began within `ANSWER_MS` (300 ms) before it, else it is held, and when it settles it answers the newest
  waiting request of its DID that began within `NO_REPLY_MS` before it, with no other event needed (TIP is asked twice per
  round, so a lost TIP request is still waiting when the next is answered, #736); a reply that answers none, and every rejection and `7F 22 78`, is held up to `EARLY_KEEP_MS` because
  over Bluetooth a reply is often logged before its request's line (#209 T1), and the same exchange must count alike in
  both orders; a held rejection or `78` belongs to the newest request that began before it. No reply = nothing within
  `NO_REPLY_MS` (1 s, the issue's measure); a `78` makes its request wait for the final reply (pending only, never no
  reply). Per module the totals are exact; the miss run per DID and the answer times are a best match around rejections.
  Known gap: a probe of a module outside `ObdConstants.OBD_RESPONSE_IDS` (ABS 0x768, GFM 0x7DA) whose rejection its ledger
  cannot charge to the probe never reaches `logObdFrame`, so that probe counts as no reply. Counts only, additive (MODE 22 REPLIES / `mode22Replies`, no schema bump); Sapphire ignores it.
  Not checked against a real Bluetooth session yet: that is #514's acceptance drive (`ReplyCountTest`,
  `Mode22RepliesExportTest`)
- **TPMS sensor IDs and 0x398's text are masked like the VIN (#562, #527)** — at the same choke point in `DiagnosticLogger`
  (raw log data → `00`, inventory and trace → `**`, ID / DLC / time / PCI / DID kept), each with its own LOG LIMITS count.
  - **Page rule:** only on the BCM's response ID (0x72E), for DIDs 0x280F–0x2812 (single frame) and 0x280B (first frame and
    the consecutive frame that completes the ID). Another car's TPMS module at another address is not covered by the page
    rule, only by content; a DID prober reply to one of those DIDs on the BCM reads `00` at record time.
  - **Content:** a known ID (learned from those replies and from the app's state; at most `MAX_KNOWN_SENSOR_IDS`, 0 and
    FFFFFFFF never) in any frame, TX lines and stored probe replies included; the same cold-start limit as the VIN's
    content layer: a frame on another ID is masked when it is recorded, so one logged before any ID is learned keeps its
    bytes in the raw log, the inventory and the trace, and a probe reply exported before any ID is known keeps its bytes.
  - **0x398:** its last `TEXT_398_BYTES` (6) data bytes are masked in every frame, text or not; whether the text identifies
    the car is the owner's open question on #527.
  - **Limits:** the app keeps and maps the real IDs; GARAGE's DID prober list on screen still shows the reply bytes. Exports
    made before this masking hold the IDs (`ExportTpmsIdMaskTest`)
- **The crash record is written minimal first (#511)** — `CrashTelemetryBuffer.flushToFile` writes the exception,
  message, stack, thread, build and heap, ending `"snapshotsWritten": false`, before it formats any snapshot; the full
  record is then built whole, written as `<name>.part` and renamed over it. So a crash on a full heap leaves at least
  that record, and readers tell the two apart by `snapshotsWritten` (absent on the full record, whose form is
  unchanged). Any new field or step that allocates much goes after the minimal write, and a temporary file must not
  end in `.json` (the crash list and the export take every `crash_telemetry_*.json`; "clear crash history" also removes
  a leftover `crash_telemetry_*.json.part`). Each crash claims its own file by creating it (`CrashReporter.crashFile`:
  `crash_telemetry_<ts>.json`, then `_2`, `_3` … in the same second), so threads failing together on a full heap never
  share one. A crash file that is empty or not valid JSON can mean the handler ran out of memory or was killed during
  the minimal write, not that the format changed. The out-of-memory case is simulated at the snapshot seam, never on a
  real full heap (`CrashRecordFullHeapTest`, `CrashFileNameTest`, `CrashHistoryClearTest`). The handler's own first step
  drops `CrashReporter`'s heap reserve (#552), so nothing in the handler may allocate before that line; a full heap is
  filled for real only in a child JVM (`CrashHandlerHeapReserveTest`), after the handler's classes are loaded
- **UI timing per FPS-timeline sample (#630)** — each `fpsTimeline` point carries `uiMainWakes`, `uiMainLateOver50`,
  `uiFrames`, `uiFramesOver32`, `uiFramesOver100` (counts since the previous sample, `UiSampler`), `uiTab` (the settled
  tab, `DiagnosticLogger.settledPage` from MainActivity) and `uiTripMapCreated` (TripPage); the summary rolls them up per
  minute, at most 60 rows (`uiRollUpLines`). Counts and offsets only, reset with the #421 counters at `sessionStart`;
  additive (no schema bump; Sapphire's import reads only `relMs` / `fps`). A new key here is a change to what is exported:
  the owner's call (`UiSampleExportTest`)
- **The event log (#252, owner decisions)** — `EventLog` writes one JSON line per event to `filesDir/diagnostics/events/
  session_<n>.jsonl`, schema `openrs.events/1`, and an export copies every kept session plus `events_index_*.json`. Any
  new line follows these, which no test can hold for a line not yet written:
  - It goes through `EventLog.emit` (never blocks, never throws; drops are counted in LOG LIMITS) and its kind's fields
    are added to `CommandLogTest`'s allowed-fields list on purpose.
  - No VIN, MAC, device or network name or TPMS sensor ID. A frame's bytes only as `DiagnosticLogger.logFrame` returns
    them (after the raw log's masking). Text from outside the app goes through `LogText.sanitize`; a failed command reads
    its fixed `FirmwareFailure` text.
  - By the owner's decision the log does carry clock time (the header's `startedAtMs` plus a line's `t`), the recorder's
    position while a drive is being recorded, and the phone's make and model in the header: the one exception to "nothing
    else about the phone" (#373). A line keeps its position only in an export that holds the route of the drive it was
    written during (its clock time inside that drive's start to end, `EventLog.copy`); every other line, in every kept
    session, loses it.
    None of these goes into a test, a fixture, an issue or a pull request: made-up values only.
  - Nothing is written in demo mode, and a demo export holds no event log.
  - A `change` line says what the car reported, not who caused it: `req` names the app's command inside the 20 s window,
    `likely` is a guess by name. A new command adds a `CarControl` entry and one line in `LoggedCommandSender`; every
    sender the app builds is wrapped in it (`CanDataService.buildConnection`).
  - Its saved sessions are part of the saved logs: see "The saved logs are one budget". The event log's own rule
    (20 sessions, 50 MB) still applies at each session start.
- **A GARAGE export says which drive it holds (#708)** — the manifest's `drive` key is `recording` or `saved`
  (`DiagnosticExporter.DRIVE_*`), written only when the ZIP holds a drive; a TRIP export, whose drive is its subject, has
  none. A saved drive can be from another connection or day than the session log and fault-code scan beside it, so a
  reader (Sapphire) must not tie that session's findings to it. Additive: no schema bump (`ExportLatestDriveTest`)
- **The raw log is compressed while it is recorded (#767)** — `RawLogStore` writes it under `diagnostics/rawlog/s<n>/` as
  gzip segments, and an export inflates them back into the same `slcan_log_<ts>.log` text (no schema bump; readers
  unchanged).
  - **What is kept.** A session's folder is made by its first received frame, so a connection that never heard the car
    keeps nothing and pushes no earlier session out; until then the newest 512 request lines are held in memory, and an
    export made before any frame holds them (a silent car's requests are what there is to read). A session holds 300 MiB compressed at most and drops its oldest
    segments past that (the end of a drive is what is kept; LOG LIMITS gives the time the kept log starts at). Nothing is
    written under 1 GiB of free storage, and the gap is a `# RAW LOG PAUSED` line. The recorder deletes no earlier
    session: the user's two limits do (see "The saved logs are one budget"). These numbers are the owner's decision:
    change one only on the owner's word.
  - **Export keys.** `logLimits.slcanCapReached` / `slcanLinesDropped` belonged to the old line cap and meant "later
    lines are missing": they are written as false and 0 and never reused. What this log does not hold has its own keys
    (`slcanOldestLinesDropped`, `slcanStartsAtMs`, `slcanLowStorageLines`, `slcanRequestLinesNotKept`), and a new way of
    losing lines gets a new key and a LOG LIMITS line the same way.
    `EXPORT_SCHEMA_VERSION` was not raised for this (decided with the change, #767, not by the owner): the old keys
    keep their meaning and are true as written, the new losses are added keys, and Sapphire reads none of them. A
    reader that took `slcanCapReached = false` for "the whole session is here" must read the new keys instead.
  - **A dead process.** The open segment is sync-flushed about once a second and is a gzip stream with no trailer until
    it closes; `RawLogStore.copy` gives every whole line before the cut and never joins a cut line to the next
    (`RawLogStoreTest`, "a log cut at any byte"), and the exported log's last line says when lines were left out. A new
    reader of the segments must tolerate the missing trailer the same way.
  - **Limits.** Earlier sessions' raw logs go into an export only when the user ticks them (see "An export holds
    the raw logs the user chose").
    Not run on a phone: the compression ratio comes from a desktop run over one export's frame mix, and the flush each
    second has not been timed on a phone (#767).
- **The saved logs are one budget (#767, owner decisions)** — Settings → "Data & logs" has "Keep logs for" (default 30
  days) and "Storage limit" (default 1 GB); `LogStorage` holds the rules and `SavedLogs` applies them on one background
  thread at app start, when the raw log grows, after each export and on SAVE.
  - **What counts.** Raw log sessions, event log sessions, saved ZIPs (diagnostic, drive and batch) and crash files,
    all under `filesDir/diagnostics/`. A new kind of saved log goes there and into `LogStorage.items`, or neither limit
    sees it. Saved drives are never logs: nothing here deletes one.
  - **Keep logs for** deletes an old ZIP and an old session that has been exported; a session never exported is not
    deleted for its age, nor is the newest session of its kind (a phone clock set ahead must not delete the last drive).
  - **Storage limit** deletes the oldest until the logs fit, exported sessions and ZIPs before sessions never exported.
    Recording never stops for it: the running session is never deleted, so a small limit is exceeded while it runs.
    A ZIP younger than an hour is never deleted automatically (it may still be uploading); crash files are deleted by
    neither rule, only kept to the newest 20.
  - **Exported** is a mark beside the session carrying the session's last write as read just before the copy, so it
    is compared with the session's own file times and never with the clock; a ZIP cut short marks nothing and is
    deleted, and a session whose raw log went in only in part (the last hour, the last 15 minutes) is not marked. A
    ZIP written whole marks its sessions whether or not it was then shared: the app cannot tell whether a share
    finished (the owner's rule; the help text says "put into an export"). A new export path that copies a session's
    log marks it the same way (`DiagnosticExporter.zipWritten`).
  - **Clear saved logs** asks first, then deletes every saved log but the running session's, plus the connection
    history (but the open connection's row) and the fault-scan history.
  - **SAVE asks before it deletes (owner decision).** A shorter "Keep logs for" or a smaller "Storage limit" that
    would delete logs the saved settings keep shows "Delete saved logs?" with the size first
    (`SavedLogs.deletedBySaving`, a dry run of the same rules, `LogStorage.wouldRemove`); CANCEL saves nothing. A
    setting that deletes nothing more, or a looser one, saves at once. Any new setting that deletes saved logs when
    stored asks the same way.
  - The section's words, its help texts, both questions and the usage row (its label, its form and the bar's amber and critical levels) are the owner's
    (`LogSettingsText`): change one only on the owner's word. Not run on a phone or an emulator (`LogStorageTest`,
    `SavedLogsExportTest`, `DataAndLogsSettingsTest`)
- **An export holds the raw logs the user chose (#767, owner decision)** — GARAGE's EXPORT LOGS asks first whenever
  there is a choice (`RawLogOffer.needsChoice`): which part of this session's raw log (whole, the last hour, the last
  15 minutes; whole unless the user picks a shorter one) and which earlier sessions' logs (none unless ticked). Each
  option says what it adds, and with nothing to choose the button exports at once.
  - **Parts.** A part counts back from the log's last line and is whole segments, so it begins up to one segment
    (five minutes) earlier than its name says, never later; the log then carries `# RAW LOG STARTS AT`. A part that
    would be the whole log is not offered, and choosing it exports the whole log.
  - **Earlier sessions** are `slcan_log_<ts>_s<n>.log`, manifest type `slcan_log_earlier`; `slcan_log_<ts>.log` stays
    this session's alone, so a reader that takes that name or the type `slcan_log` never reads another session as this
    one. A demo export is offered none and holds none.
  - **Manifest.** `rawLog` says `window` (`whole` / `lastHour` / `last15min`, absent with no log this session), `fromMs`
    for a part, `earlierSessions` (in the ZIP) and `earlierSessionsOnPhone` (kept, not chosen). Additive: no schema
    bump; Sapphire reads no raw log.
  - **Room.** The export is refused before its first write when free storage is under the chosen raw logs plus a
    tenth, the event logs and 8 MB (`RawLogOffer.needBytes`), with its own message (`EXPORT_NO_SPACE`). TRIP's drive
    export is refused the same way when its set holds the raw log, and names the reason in fixed words
    (`ExportProgress.NoStorage`, "EXPORT FAILED · NOT ENOUGH STORAGE", the owner's ask; the size is in
    `DRIVE_EXPORT_ERROR`). A refused export deletes nothing, so the room an old ZIP's pruning would free
    is not counted. Any new export that holds a raw log checks room first.
  - TRIP's drive export still holds this session's whole log and offers no choice; the batch export holds no raw log
    (#767). The dialog's words and layout (`ExportChoiceText`) are the owner's: change one only on the owner's word.
    The share text's raw log lines were written with the change and are the owner's to approve. Not run on a phone
    or an emulator (`RawLogOfferTest`, `ExportRawLogChoiceTest`, `ExportChoiceFormTest`, `ExportChoiceGarageTest`)
