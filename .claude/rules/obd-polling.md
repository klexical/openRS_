---
paths:
  - "**/com/openrs/dash/can/Obd*.kt"
  - "**/com/openrs/dash/can/PcmPollSchedule.kt"
  - "**/com/openrs/dash/can/PidRegistry.kt"
  - "**/com/openrs/dash/can/*Ledger*"
  - "**/com/openrs/dash/can/*Nrc*"
  - "**/com/openrs/dash/can/CanDecoder.kt"
  - "**/com/openrs/dash/can/SlcanConnection.kt"
  - "**/com/openrs/dash/service/CanDataService.kt"
  - "**/com/openrs/dash/data/ObdMerge.kt"
  - "**/com/openrs/dash/data/FreshnessGate.kt"
  - "**/com/openrs/dash/**/PolledFreshness*"
  - "**/com/openrs/dash/ui/PowerPage.kt"
  - "**/com/openrs/dash/ui/CustomDashPage.kt"
  - "**/android/app/src/test/java/com/openrs/dash/*Obd*"
  - "**/android/app/src/test/java/com/openrs/dash/*Pid*"
  - "**/android/app/src/test/java/com/openrs/dash/*Poll*"
  - "**/android/app/src/test/java/com/openrs/dash/*Nrc*"
  - "**/android/app/src/main/assets/pids/**"
  - "**/android/scripts/gen_forscan_catalog.py"
  - "**/com/openrs/dash/data/VehicleState.kt"
  - "**/com/openrs/dash/*ModeProvenance*"
---
# openRS_ Known Gotchas — OBD Mode 22 polling, decoders and freshness

- TPMS PID `0x280B` is multi-frame ISO-TP — send `BCM_FLOW_CONTROL` after receiving First Frame
- Extended session (`0x10 0x03`) required before: RDU_STATUS (AWD 0x703), PDC (PSCM 0x730), FENG (0x727), RSProt (0x731)
- `fengTimedOut` / `rsprotTimedOut` = true after 3 failed probe cycles — do not suggest retrying indefinitely
- **Freshness stamps (`fieldLastUpdateMs`)** — Mode 22 decoders stamp via `markFresh()`; `ObdMerge.merge()` MUST merge
  each receipt time with its decoded value. Use `VehicleState.mergeStamps` (per-key max) only for decode numbers.
  After a clock correction a newer reply can have an earlier receipt time (#716). CAN-sourced THERMAL
  fields are stamped by `CanDecoder.stampFresh()`, throttled to 1 s per ID — never `markFresh()` per CAN frame (a map
  copy at hundreds of fps). A decoder returning the **same** `state` instance means "recognized, nothing changed".
  `ObdMerge` takes a stamped field only from the reply that stamped it (`ObdMerge.carried`), never by value: a reply is
  a copy of an older snapshot, so its other fields can be older than the live ones (#226, #223, `ObdSnapshotMergeTest`).
  It tells that by the decode number `markFresh` / `putGeneric` write beside the stamp (`VehicleState.decodeSeq`), never
  by comparing stamps: a stamp is wall-clock time and can go back (#716). A reply built without them is never taken.
  A new polled field needs its own `markFresh` tag, named like the field, or the merge never takes it.
  - PCM 0x0304 is the charging system's target, not the battery's voltage (#365; with the engine off, on one car, it
    equalled BCM 0x411D and sat below a meter on the battery, #223). DRIVE and the Custom Dashboard label it CHG and show
    it only by `ChargeTarget.showable` (engine running, from a reply decoded while it ran), "— —" for a reported 0; GARAGE
    (the CAR card and its sheet) keeps the raw value (owner decision: unavailable on DRIVE, raw on the diagnostics screen, now GARAGE); never a warning level
    (`BatteryChargingTargetTest`)
- **Research only (#337, #824)** — 0x03EC–0x03EE use signed raw / −512. The logger records ≥ 0.1 and the internal counter uses > 1. Sign, units and cylinder identities are unverified. Withhold knock displays and alerts. Keep polling, negative-response suppression and research logs. See the evidence table in `android/docs/pid-reference.md`.
- **PCM 0x03EF is not identified (#222, owner decision)** — it answers but read 0 in every capture, and with 0x03ED/0x03EE rejected a per-cylinder series is unverified; one FORScan PID list names it a misfire-learning count (unconfirmed on this car). It is `pcm03EfRaw` (raw unsigned 16-bit, no scale, −1 = not polled), shown raw as UNIDENTIFIED and never as knock, until independent evidence establishes its identity. Still polled in the fast group (`Pcm03EfUnidentifiedTest`)
- **Mode 01 equivalents live in Mode 22 `22F4xx`** — load (F404), timing (F40E), O2 V (F415), STFT/LTFT (F406/07), λ
  (F434/F444). If a VehicleState field has no writer in ObdResponseParser / CanDecoder, it is dead (deleting the Mode 01
  path once took load, timing and AFR with it). HP fuel is **0xF423** (DI gauge, ×10 kPa); 0xF422 is the port-injection
  PID and is rejected. LP fuel = **0x0548** (`raw × 0.5` kPa)
- **IAT2 (#270)** — PCM 0x03CA takes the former 0x0461 slow slot. Only a single declared byte, A−40 °C,
  stamps `manifoldChargeTempC`. The separate legacy 0x0461 decoder requires two bytes. Neither refreshes the other.
- **PCM "no data" replies** — 0x0461 charge air answers `0x0000` on two RS PCMs; the decoder treats that as no data (stays −99). BCM 0x4028 battery SOC read raw 5 (= 5 %) at 14.7 V all session on the user's car — unverified, compare with FORScan BAT_ST_CHRG before trusting it
- **Adding a polled DID** — put the query in `ObdConstants` AND a `markFresh` decoder in `ObdResponseParser`; the coverage-guard tests in `ObdResponseParserTest` fail otherwise. Removing a decoder fails them too (that's the point — #198). Multi-frame ISO-TP DIDs (BCM 0x280B) are excluded explicitly
- **Polled values go stale (#217), NRC ownership (#216)** — POWER and the Custom Dashboard read `PolledFreshness`, never a
  held value. An NRC is charged to a DID only when unambiguous: a timeout or the queue limit is a resource limit, never
  proof of ownership, so after one lost reply NRCs stay unattributed for that connection (`NrcTracker`, the PCM request
  ledger). While Request capture is on, suppression skips no DID and no rejection counts toward it (#209).
- **POWER cells are gated per field** — engine cells show only when `rpm > FAST_POLL_MIN_RPM` AND `fieldLastUpdateMs[tag] != null`; never gate on another field's value (the old `calcLoad > 0` gate hid everything once load lost its decoder)
- **A queued reply must belong to the current readings (#600, #252).** A connection start or user reset changes
  `VehicleState.READINGS_ID` inside `decodeSeq`. LiveTelemetry checks that marker before merging or counting a reply.
  A peak reset keeps it. Never import CAN receipts or their sequence numbers from a poller's snapshot.
  Keep `ObdMerge.polledKey` aligned with CAN provenance keys, including keys removed to signal absence
  (`ModeProvenanceMergeTest`, `LiveTelemetryTest`).
- **ISO-TP replies are whole or nothing (#253)** — `IsoTpBuffer` and `assembleIsotpResponse` refuse a truncated or
  short reply and never return partial bytes (`IsoTpBufferTest`, `IsoTpCoverageTest`). Unverified: the "fewer bytes fit a
  single frame" rule cites ISO 15765-2 from memory (the standard is not in the repo), and a polled DID that answers with
  an FF releases the poller at the FF, unchecked on hardware (#216). Not handled (#253): no N_Cr timer (two lost lines
  can join reply B to reply A's head), a restarted reply waiting for FC ends as TIMEOUT, no counter for dropped ISO-TP
  replies.
- **Request capture (#209 Step B, the owner's decisions)** — `can/RequestCapture.kt`, the GARAGE switch beside the
  DID prober (the owner's text as `REQUEST_CAPTURE_TEXT`). While on, PCM only:
  - the poller sends its next request only after the previous one's own answer (positive reply or final `7F 22`, not
    `78`) or `WAIT_MS` (2,000 ms), after a possibly delivered write too; one gate (`captureGate`) is shared with PCM DID
    probes, so neither writes while the other's request waits;
  - **C1:** after a request gets no answer in time, nothing goes to the PCM until `LATE_WINDOW_MS` (5,000 ms, a chosen
    value: no standard was read) after its write, so a late answer is that request's; late answers are counted;
  - **C2:** the DTC scan, clear and freeze-frame reads hold the gate for their whole operation, so polling pauses;
  - NRC suppression is off and resumes where it was afterwards;
  - it is off at every link up and down and refused with no link or in demo; it never ends silently: a
    `REQUEST_CAPTURE` session event says why, and the export's REQUEST CAPTURE section says when (`RequestCaptureTest`,
    `RequestCaptureServiceTest`, `RequestCaptureRowTest`)
