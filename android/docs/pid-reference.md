# OBD PID Reference — Ford Focus RS MK3

Historical OBD-II reference from v2.2.4. For disputed PCM signals, use the evidence table below.

See the [telemetry register](telemetry-register.md) for current decoder behavior and open validation questions.

## ECU Address Map

| ECU | Name | Request Header | Response Header | Bus |
|-----|------|----------------|-----------------|-----|
| PCM | Powertrain Control Module | 0x7E0 | 0x7E8 | HS-CAN 500k |
| BCM | Body Control Module | 0x726 | 0x72E | HS-CAN 500k |
| AWD | AWD / RDU Module | 0x703 | 0x70B | HS-CAN 500k |

## Focus RS knock signal evidence

These identifiers belong to the PCM Mode 22 research path (request 0x7E0, response 0x7E8).
The [display decision](https://github.com/klexical/openRS_/issues/824) holds back all knock alerts, gauges and counts pending independent validation.
Polling and research exports continue. A reply establishes that the ECU answered. Its meaning, units and cylinder attribution require separate evidence.

| DID | Reported evidence | App handling |
| --- | --- | --- |
| 0x03EC | [#337](https://github.com/klexical/openRS_/issues/337) reports 2,696 zero replies across 32 captures on one car. Sign and attribution remain unknown. | Research only. The parser computes a signed 16-bit value divided by −512. |
| 0x03ED and 0x03EE | [#222](https://github.com/klexical/openRS_/issues/222) reports negative responses (0x31) on two RS PCMs. | No reading follows from a rejection. Normal negative-response suppression remains active. |
| 0x03EF | [#222](https://github.com/klexical/openRS_/issues/222) reports 1,981 zero replies in 19 captures. Identity unknown. | Raw big-endian word only. PERF shows the hexadecimal value under UNIDENTIFIED. No knock event, count or cylinder attribution. |
| 0x05AC–0x05AF | [#824](https://github.com/klexical/openRS_/issues/824) lists candidate counters. Observed replies used one data byte. Scaling, identity and applicability remain unknown. | No polling or mapping added. |

Separate replay supported the reported 03EC and 03EF zero replies and did not establish positive 03ED or 03EE replies. Synchronized observations of candidate counters did not establish counting, resets or cylinder identity. Avoid adding overlapping log sets or inferring the absence of knock from zero replies.

[COBB's Focus RS guide](https://cobbtuning.atlassian.net/wiki/spaces/PRS/pages/608632980/Focus%2BRS%2BTuning%2BGuide) describes dynamic spark adjustment. The [Ford logging guide](https://cobbtuning.atlassian.net/wiki/pages/viewpage.action?pageId=780861459) distinguishes net ignition correction from event counts. Neither validates these Ford DID assignments. A future mapping needs strategy-matched reference traces with naturally occurring transitions, including resets and quiet intervals.

ZIP manifests mark legacy `knock_csv` entries with `researchOnly: true`. Older tables without the marker have the same uncertainty. Preserve rows for analysis. Neither a positive row nor a missing table establishes a knock diagnosis.
The existing research names `ignCorrCyl1` through `ignCorrCyl3` encode hypotheses. Use `vehicleState.fieldAgesMs` for these fields and `pcm03EfRaw`. A missing age means the reading has no reception stamp. Numeric defaults alone cannot establish reception.
`KnockCaptureTest` exercises 0x03EC bytes 00 34 and FF CC. Only FF CC crosses the current software event threshold of +0.1. This documents the calculation without validating the sign on a car.
The session counter uses a different threshold (>1) and cannot substitute for an ECU counter.

Schema 3 replaces `vehicleState.ignCorrCyl4` with `pcm03EfRaw` (0–65535), omitted until received. Zero is a received raw value.
On a running engine, the fast display freshness budget is 4 s. An exported snapshot may include the last received word.
Old cylinder-4 rows stay in storage. New exports exclude those rows and omit an empty event table. Stored pull counts remain unchanged. The exported summary marks them as historical because they can include withdrawn events.

Before restoring a display, document the exact Focus RS PCM strategy, source, bytes, units, scaling, sign, reset behavior and synchronization against an independent reference.
For a cylinder count, match changes and resets against a reference tool on the same vehicle. Keep unavailable, stale and disconnected states distinct from a measured zero.

## Mode 22 — PCM (Header: 0x7E0)

The PCM uses ISO-TP over SLCAN (request `0x7E0` → response `0x7E8`). The running schedule rotates one slow request per fast batch. With the engine off a full sweep precedes a 30-second idle. The [poll schedule](../app/src/main/java/com/openrs/dash/can/PcmPollSchedule.kt) governs the actual interval.

> **Reference PIDs:** Some PIDs below are documented for reference but are **not actively polled** — their diagnostic readings can differ from the broadcast signals.

| PID | Name | Request | Formula | Unit | Polled? | Passive CAN alternative |
|-----|------|---------|---------|------|---------|------------------------|
| 0xF405 | Coolant Temp (PCM) | `22F405` | `B4 − 40` | °C | No (reference) | CAN 0x2F0 |
| 0xF40F | Intake Air Temp (PCM) | `22F40F` | `B4 − 40` | °C | No (reference) | CAN 0x2F0 |
| 0x03CA | IAT2 (trial) | `2203CA` | `B4 − 40` | °C | Yes, slow | Separate from intake and legacy charge air |
| 0xF446 | Ambient air | `22F446` | `B4 − 40` | °C | No (reference) | CAN 0x340 |
| 0xF42F | Fuel Level (PCM) | `22F42F` | `(B4 / 255) × 100` | % | ✅ 30 s | CAN 0x380 (also decoded) |
| 0x0304 | Charging target (not the battery's voltage, [#365](https://github.com/klexical/openRS_/issues/365)) | `220304` | `(B4×256 + B5) / 2048` | V | ✅ 30 s | — |

## Mode 1 — Standard OBD-II (Reference Only)

> **Not polled by the app.** These Mode 1 PIDs are documented for reference. openRS_ uses Ford-enhanced Mode 22 PIDs via PCM header 0x7E0 instead.

| PID | Name | Request | Bytes | Formula | Unit | Priority |
|-----|------|---------|-------|---------|------|----------|
| 0x04 | Calculated Load | `0104` | 1 | A × 100 / 255 | % | 1 |
| 0x06 | Short Fuel Trim | `0106` | 1 | A / 1.28 − 100 | % | 1 |
| 0x07 | Long Fuel Trim | `0107` | 1 | A / 1.28 − 100 | % | 2 |
| 0x0E | Timing Advance | `010E` | 1 | A / 2 − 64 | ° | 2 |
| 0x15 | O2 Voltage B1S2 | `0115` | 1 | A / 200 | V | 3 |
| 0x22 | Fuel Rail Pressure | `0122` | 2 | (A×256+B) × 0.079 | kPa | 2 |
| 0x24 | AFR Sensor 1 | `0124` | 2 | (A×256+B) / 32768 | λ | 3 |
| 0x33 | Barometric Pressure | `0133` | 1 | A | kPa | 3 |
| 0x44 | Commanded AFR | `0144` | 2 | (A×256+B) / 32768 | λ | 2 |

## Mode 22 — Ford Enhanced via PCM (Header: 0x7E0)

| PID | Name | Request | Bytes | Formula | Unit | Priority | Source |
|-----|------|---------|-------|---------|------|----------|--------|
| 0xF434 | AFR Actual | `22F434` | 2 | (A×256+B) × 0.0004486 | :1 | 1 | DigiCluster |
| 0xF444 | AFR Desired | `22F444` | 2 | (A×256+B) × 0.0004486 | :1 | 2 | DigiCluster (DID); both bytes, #721 |
| 0x093C | ETC Angle Actual | `22093C` | 2 | (A×256+B) / 512 | ° | 1 | ETC_ACT, [#206](https://github.com/klexical/openRS_/issues/206) |
| 0x091A | ETC Angle Desired | `22091A` | 2 | (A×256+B) / 512 | ° | 2 | ETC_DSD, [#206](https://github.com/klexical/openRS_/issues/206) |
| 0x033E | TIP Actual | `22033E` | 2 | (A×256+B) / 128 | kPa absolute | 1 | DigiCluster; FORScan catalog `TCBP` — see *Boost / TIP pressure* below |
| 0x0466 | TIP Desired | `220466` | 2 | (A×256+B) / 128 | kPa absolute | 2 | DigiCluster; FORScan catalog `TCBP_DSD` — see below |
| 0xF40B | MAP (standard OBD PID 0x0B) | `22F40B` | 1 | A | kPa absolute, 0–255; 255 = saturated (≥ 255 kPa, not a measurement) | 1 | SAE J1979 PID 0x0B through the 22F4xx fast path (as F404 / F40E / F415, which answer on this PCM); polled for manifold vacuum and the #271 TIP-scale check ([#271](https://github.com/klexical/openRS_/issues/271)) |
| 0x0462 | Wastegate duty command | `220462` | 2 | (A×256+B) × 100 / 32768 | % | 2 | TURBO_WGATE, [validation](telemetry-register.md#performance-inputs-and-commands) |
| 0x0318 | VCT Intake Angle | `220318` | 2 | (signed(A)×256+B) / 16 | ° | 3 | DigiCluster |
| 0x0319 | VCT Exhaust Angle | `220319` | 2 | (signed(A)×256+B) / 16 | ° | 3 | DigiCluster |
| 0x03EC | Research only, attribution unverified | `2203EC` | 2 | (signed(A)×256+B) / −512 | unverified | 2 | DigiCluster |
| 0x054B | Oil Life | `22054B` | 1 | A | % | 3 | DigiCluster |
| 0x03E8 | Octane Adjust Ratio | `2203E8` | 2 | (signed(A)×256+B) / 16384 | ratio | 3 | DigiCluster |
| 0x03CA | IAT2 (trial) | `2203CA` | 1 | A − 40 | °C | 2 | [#270](https://github.com/klexical/openRS_/issues/270) |
| 0xF423 | HP Fuel Rail Pressure | `22F423` | 2 | (A×256+B) × 1.45038 (10 kPa per bit) | PSI | 2 | SAE J1979 PID 0x23 (direct-injection rail); F422 (PID 0x22, port injection) answers NRC 0x31 on this PCM ([#198](https://github.com/klexical/openRS_/issues/198)) |
| 0xF43C | Catalytic Temp | `22F43C` | 2 | (A×256+B) / 10 − 40 | °C | 3 | DigiCluster |

### Air temperature sources

- **INTAKE** uses CAN 0x2F0. The passive and polled references disagree slightly. The current offset follows the RS DBC.
- **IAT2** uses the fourth slow slot, formerly PCM 0x0461. Only a positive 0x03CA reply with exactly one declared data byte updates `manifoldChargeTempC`. Treat the name of this existing internal field as provisional. THERMAL labels the reading IAT2 on a trial basis, without a thermal limit.
- **CHARGE AIR** retains the separate 0x0461 decoder for two declared bytes, signed big-endian divided by 64 °C. Raw 0000 supplies no reading. The normal poll no longer sends this request. Existing charge cells and peaks never take IAT2.
- **AMBIENT** uses the latest accepted CAN 0x340 or 0x1A4. The [paired checks and vehicle limitations](telemetry-register.md#air-temperatures) include the unresolved hot-weather range.

### Boost / TIP pressure — what each claim rests on ([#207](https://github.com/klexical/openRS_/issues/207))

Earlier versions of this table gave TIP as `(A×256+B) / 903.81` kPa. That is a Ford DID-sheet **psi** formula (catalog entry
`ford_did_1_35D32…`, the TIP-desired entry, `/903.8107848` psi, unverified); the app decodes `/128` kPa absolute since rc.6 ([#198](https://github.com/klexical/openRS_/issues/198)).
The two are not the same scale either: `/128` kPa equals `/882.5` psi, about 2.4 % apart. The table keeps four kinds of
evidence apart:

| Signal | Upstream catalogs (assertions) | Implemented decoder | Observed replies | Independent validation |
|--------|-------------------------------|---------------------|------------------|------------------------|
| PCM 0x033E TIP actual | FORScan `forscan_modules.json` `TCBP` "Measured Boost at Throttle Inlet Pressure Sensor", `/128` kPa; DigiCluster `combined_catalog.json` `dc_frs_033E…` `raw / 128` kPa absolute (≈ 98.9 kPa captured at rest). Ford OBD system manual OBDSM1704 calls TIP "Turbocharger Boost Sensor A", upstream of the throttle (MAP is after it) — terminology, not proof of the RS DID or its scale | `ObdResponseParser`: `raw / 128` kPa absolute → `tipActualKpa`. POWER and sweep data keep TIP separate. New **BOOST** readings use [MANIFOLD](telemetry-register.md#how-boost-is-calculated). Older drives may carry `TIP_033E` | Owner's car: ≈ baro at rest; 158.20 kPa (raw `4F1A`) at baro 96.5 kPa under load (2026-10-28 drives) | None: no comparison with an independent gauge or MAP sensor. Manifold boost and factory-gauge equivalence are not established |
| PCM 0x0466 TIP desired | FORScan `TCBP_DSD` "Desired Boost Pressure"; DigiCluster `dc_frs_0466…`; both `/128` kPa | `raw / 128` kPa absolute → `tipDesiredKpa` (POWER TIP DES, sweep chart target) | Decoded in the owner's drives | None |
| HS-CAN 0x0F8 byte 5 | RS_HS.dbc PCMmsg07 `Boost` `47\|8@0+ (0.01,0)` bar; DigiCluster's note, quoted in `combined_catalog.json` `can_0xF8_boost_pressure` notes, says "Turbo inlet pressure (absolute kPa)… Does NOT work in my car" (the two sources conflict; the entry follows the DBC) | Byte 5 read as gauge kPa, stored `B5 + 101.325` (`boostKpa`); the positive side of live and recorded MANIFOLD boost | 0 throughout the 2026-10-28 morning drive, including at TIP 158 kPa; rare non-zero values (≤ 21) in that afternoon's drive and more in later logs | None: what it physically measures, its reference and its scale are unverified. Low correlation with TIP doesn't prove it broken, and agreement wouldn't prove its identity |
| PCM 0xF40B MAP | SAE J1979 PID 0x0B (1 byte, kPa absolute, 255 ceiling); not in either catalog | `ObdResponseParser`: `A` kPa → `genericValues["mapKpa"]` (fast group, its own stamp); drive CSV `map_f40b_kpa_abs` + `map_f40b_saturated` beside `tip_actual_kpa`. Supplies the vacuum side of BOOST | MapF40b documents positive replies on a Focus RS | The #271 check: engine off / key on (TIP = MAP = baro → offset) and wide-open-throttle samples below 255 kPa (a TIP − MAP difference growing with pressure, ratio ≈ 1.024, points to scale) |
| HS-CAN 0x090 byte 2 baro | DigiCluster HS-CAN | `B2 × 0.5` kPa, a reference only within 60–115 kPa on a connected link with a 0x090 stamp at most 2 s old | Observed RS barometric readings | Paired PCM F433 readings differed. Independent station pressure needed. |

The combined catalog also lists strategy-specific DMR "Boost Pressure (Gauge)" and MAP entries marked `verified`. That
flag is the upstream's; none were checked on this PCM, so the app doesn't poll them.

## TPMS — BCM Mode 22 (current method, v1.1.6+)

The Focus RS BCM answers Mode 22 requests to `0x726` on `0x72E`. The polling loop waits 30 s **between** cycles. A reply time
dates the BCM read, not a new transmission from the wheel. Sensor positions are the BCM's learned assignments. A rotation
without retraining can leave the wrong corner on the screen.

Only the four wheel DIDs set pressure, the pressure receipt time and the TPMS footer. Alerts, new drive points and
session changes use those readings. A matched last-sensor report can supply temperature even if the wheel pressure
is missing or stale. Its pressure word only checks plausibility and remains available in masked diagnostic traffic.

A [parked RS capture](https://github.com/klexical/openRS_/issues/525#issuecomment-7396401368) shows why. Both replies can
carry different raw pressure words for the same wheel at the same scale. Using one source avoids alternating between
them. Absolute accuracy still requires a gauge comparison ([#525](https://github.com/klexical/openRS_/issues/525)).

### Tire pressure (per-tire, single-frame)

| PID | Name | Request | Formula | Unit |
|-----|------|---------|---------|------|
| 0x2813 | Tire Pressure LF | `222813` | `((256*A)+B) / 20` | PSI |
| 0x2814 | Tire Pressure RF | `222814` | `((256*A)+B) / 20` | PSI |
| 0x2815 | Tire Pressure RR | `222815` | `((256*A)+B) / 20` | PSI |
| 0x2816 | Tire Pressure LR | `222816` | `((256*A)+B) / 20` | PSI |

### Sensor IDs (per-tire, single-frame)

| PID | Position | Request | Bytes | Notes |
|-----|----------|---------|-------|-------|
| 0x280F | LF | `22280F` | 4 | 4-byte unique sensor ID |
| 0x2810 | RF | `222810` | 4 | 4-byte unique sensor ID |
| 0x2811 | RR | `222811` | 4 | 4-byte unique sensor ID |
| 0x2812 | LR | `222812` | 4 | 4-byte unique sensor ID |

All four ID reads start on connect. An unanswered read has bounded retries ([#518](https://github.com/klexical/openRS_/issues/518)).
An ID of zero or all ones, a duplicate ID, or a sensor without a known position cannot identify a corner. Exports mask the
ID bytes ([#562](https://github.com/klexical/openRS_/issues/562)). Never infer the wheel from a masked reply.
Recheck the ID at the same unique wheel when a queued sensor report reaches the live readings.

### Last received sensor (once per cycle, multi-frame ISO-TP)

| PID | Name | Request | Response layout | Notes |
|-----|------|---------|-----------------|-------|
| 0x280B | Last received TPMS sensor | `22280B` | `62 280B [ID0..ID3] [press_hi press_lo] [temp] [status] [checksum]` | 12-byte payload, requires FC frame after FF |

The nine data bytes follow `62 28 0B`. Offsets below start at the service byte and exclude ISO-TP framing.

| Offset | [FORScan field](forscan-available-pids.csv) | Interpretation |
|---|---|---|
| 3–6 | `TPM_L_SR_ID` | Unsigned 32-bit ID for the sensor lookup |
| 7–8 | `TPM_L_PRESS` | Unsigned big-endian raw / 20 psi. Reject the report outside 5–70 psi. Never set or refresh wheel pressure here. |
| 9 | `TPM_L_TEMP` | Raw − 40 °C. Reject zero raw ([#130](https://github.com/klexical/openRS_/issues/130)) and values above 120 °C. Raw 40 is a real 0 °C. |
| 10 | `TPM_L_STAT` | Keep the existing ≥6 filter from [#119](https://github.com/klexical/openRS_/issues/119). A passing status cannot establish the age of a radio sample. |
| 11 | `TPM_L_SR_CS` | Sensor checksum. The payload must include this byte. Its algorithm is unverified. |

The supported Ford PID catalogue assigns `X × 1379 / 4000` kPa to both forms of pressure. At the pressures observed on the
RS, the difference from `X / 20` psi is less than 0.002 psi. The catalogue's 0–413.7 kPa range and the existing 5–70 psi
app guard serve different purposes. No calibrated readings near either boundary are available.

Each pressure and temperature expires independently after 60 s. Disconnects, unknown timestamps and timestamps ahead of
the current clock prevent live use. A held value is marked on THERMAL. DRIVE judges each current pressure even if another
wheel has never answered. The first fresh reading per wheel sets the change since reset. CSV uses two decimals for psi so a
0.05 psi step survives export. The live warning and the diagram compare in psi. An exact Low reading is caution,
Warn and High themselves are in range. A saved limit between steps stays between steps. Previous drive records
retain their stored values and source ambiguity.

For physical verification, use a digital gauge at the trained corners alongside the four `TPM_PRES_*` readings (Focus RS
workshop manual, 204-04B, pinpoint test E4). Compare after confirmed sensor updates. The
[2018 Ford Focus RS supplement, p. 35](https://www.fordservicecontent.com/Ford_Content/Catalog/owner_information/2018-Ford-Focus-RS-Owner-Manual-Supplement-version-1_om_EN-US_06_2017.pdf.pdf#page=39)
directs owners to the vehicle tyre label for cold pressures. Its 50 psi limit applies to cold track use. The app's alert
settings are configurable and do not prescribe inflation pressures.

## Mode 22 — BCM (Header: 0x726)

> These PIDs are polled every 30 seconds via ISO-TP over SLCAN (request `0x726` → response `0x72E`).

| PID | Name | Request | Bytes | Formula | Unit | Notes |
|-----|------|---------|-------|---------|------|-------|
| 0xDD01 | **Odometer** | `22DD01` | 3 | `(B4×65536 + B5×256 + B6)` | km | 3-byte direct |
| 0x4028 | **Battery SOC** | `224028` | 1 | `B4` | % | Start/stop system SoC |
| 0x4029 | **Battery Temp** | `224029` | 1 | `B4 − 40` | °C | 12V battery temperature |
| 0xDD04 | **Cabin Temp** | `22DD04` | 1 | `B4 − 40` | °C | Interior cabin sensor |

### TPMS PIDs -- alternative/legacy formula reference

> **Formula note:** The app uses `((256*A)+B) / 20` (Ford service-tool documentation), the same formula as the 0x280B last-sensor reply (#525). The table below lists an older formula from another source for reference only.

> **Unsupported (0x2823–0x2826):** On this BCM, those per-tire temp PIDs are rejected (`7F 22 31`). Tire temperatures in the app use **0x280B** (see the **TPMS — BCM Mode 22** section above), not these rows.

| PID | Name | Request | Bytes | Older formula | Unit | Status |
|-----|------|---------|-------|-----------------|------|--------|
| 0x2813 | Tire Pressure LF | `222813` | 2 | `([B4:B5] / 10) / 2.036` | PSI | Legacy |
| 0x2814 | Tire Pressure RF | `222814` | 2 | `([B4:B5] / 10) / 2.036` | PSI | Legacy |
| 0x2815 | Tire Pressure RR | `222815` | 2 | `([B4:B5] / 10) / 2.036` | PSI | Legacy |
| 0x2816 | Tire Pressure LR | `222816` | 2 | `([B4:B5] / 10) / 2.036` | PSI | Legacy |
| 0x2823 | Tire Temp LF | `222823` | 1 | `A - 40` | C | **Unsupported** (`7F 22 31`) |
| 0x2824 | Tire Temp RF | `222824` | 1 | `A - 40` | C | **Unsupported** (`7F 22 31`) |
| 0x2825 | Tire Temp RR | `222825` | 1 | `A - 40` | C | **Unsupported** (`7F 22 31`) |
| 0x2826 | Tire Temp LR | `222826` | 1 | `A - 40` | C | **Unsupported** (`7F 22 31`) |

## CAN Frame IDs (HS-CAN 500 kbps) — DigiCluster verified

All formulas re-validated against DigiCluster `can0_hs.json` and `can1_ms.json`.

| ID | Description | Decode Formula | Source |
|----|-------------|----------------|--------|
| 0x010 | Steering wheel angle | `((B6&0x7F)<<8\|B7)×0.04395`; sign: `B4 bit 7` (1=right, 0=left) | RS_HS.dbc |
| 0x070 | Torque at transmission | Motorola `bits(37,11) − 500` Nm | RS_HS.dbc |
| 0x076 | Throttle % (ECU) | `B0 × 0.392` — may not broadcast on all tunes | RS_HS.dbc |
| 0x080 | Throttle %, accel pedal % | bytes 2-3 / 2.55 | DigiCluster HS-CAN |
| 0x090 | RPM, baro pressure | RPM: `((B4&0x0F)<<8\|B5)×2`; baro: `B2×0.5 kPa` | DigiCluster HS-CAN |
| 0x0C8 | Gauge brightness, e-brake, ignition status | brightness: `B0&0x1F`; e-brake: `B3&0x40`; ignition: `(B2>>3)&0x0F` (bits 3–6; 0 Key Out, 1 Key Recently Out, 2 Key Approved, 3 Post Accessory, 4 Accessory, 5 Post Ignition, 6 Ignition On, 7 Running, 9 Crank — [#327](https://github.com/klexical/openRS_/issues/327)) | DigiCluster HS-CAN + RS_HS.dbc |
| 0x0F8 | Engine oil temp, byte-5 pressure, PTU temp | oil: `B7−60 °C`; PTU: `B1−50 °C`; byte 5: the software reads it as gauge kPa and stores `B5 + 101.325` (`boostKpa`); live and recorded MANIFOLD boost uses its positive values | Oil / PTU: one car's capture against ICM 0x6017 (engine oil) and PCM 0x070D (transfer case fluid) on one clock — the reverse of RS_HS.dbc's names ([#229](https://github.com/klexical/openRS_/issues/229)). Byte 5: "gauge kPa" and the +101.325 storage are openRS_'s software convention (RS_HS.dbc PCMmsg07); which pressure the byte physically measures, its reference and its scale are **unverified** ([#207](https://github.com/klexical/openRS_/issues/207)) |
| 0x130 | Speed kph | `word(B6-B7)×0.01` | DigiCluster HS-CAN |
| 0x160 | Longitudinal G | `((B6&0x03)<<8\|B7)×0.00390625−2.0` | DigiCluster HS-CAN |
| 0x180 | Lateral G, yaw rate, vertical G | latG: `((B2&0x03)<<8\|B3)×0.00390625−2.0`; yaw: `((B4&0x0F)<<8\|B5)×0.03663−75 °/s`; vertG: `((B0&0x03)<<8\|B1)×0.00390625−2.0` | RS_HS.dbc ABSmsg02 |
| 0x1A4 | Ambient temp if present | `B4 unsigned × 0.25 °C` up to 55 °C | Higher values do not update the reading or age ([#185](https://github.com/klexical/openRS_/issues/185)) |
| 0x1B0 | Drive mode (coarse) | `(B6>>4)&0x0F` — 0=Normal, 1=Sport/Track, 2=Drift | RS_HS.dbc AWDmsg01 |
| 0x420 | Drive mode (detail), launch control | B6: 0x10=Normal, 0x11=Sport/Track, 0x12=Drift; B7 bit0: 0=Sport, 1=Track; LC: `(B6>>2)&1` (DBC LaunchControlStatus; shown as "LC" only while fresh, ≤ 1.5 s, on this connection; not verified against the cluster, #289) | RS_HS.dbc + empirical (2026-03-11) |
| 0x1C0 | ESC setting | `bits(10,2)` (byte1 bits 5–4): 0 = Normal, 1 = Off, 2 = Sport — Ford's names (2018 RS supplement pp. 9, 19), mapping CAN-mapped from the DBC ([#125](https://github.com/klexical/openRS_/issues/125)); 3 = unrecognized (its name "Launch" rests only on the community DBC; never observed) | RS_HS.dbc VAL_ 448 + the owner's captures: 0, 1 and 2 seen in captures, 3 never |
| 0x190 | 4× wheel speeds | FL/FR/RL/RR: 15-bit Motorola × 0.011343006 kph | RS_HS.dbc ABSmsg03 |
| 0x230 | Gear position | `bits(0,4)` — 0=Park/Neutral, 1–6=gears, 7=Reverse | RS_HS.dbc |
| 0x252 | Brake pressure | `((B1&0x0F)<<8\|B2) / 40.95` — 12-bit ADC, normalised 0–100% | RS_HS.dbc ABSmsg10 |
| 0x2C0 | AWD L/R torque | 12-bit words scaled | DigiCluster HS-CAN |
| 0x2F0 | Coolant temp, IAT | coolant: `((B4&0x03)<<8\|B5) − 60 °C`; IAT: `((B6&0x03)<<8\|B7) × 0.25 − 127 °C` | RS_HS.dbc PCMmsg16 |
| 0x340 | Ambient temp (PCMmsg17) | `byte7 signed × 0.25 °C` — **not** TPMS | RS_HS.dbc PCMmsg17 |
| 0x360 | Odometer (km), engine state | odo: `(data[3]<<16\|data[4]<<8\|data[5])` — 24-bit BE, 1 km/bit; engine: `data[7]` (0x02 = off, top bit set = running; other values unidentified — one car's captures, [#328](https://github.com/klexical/openRS_/issues/328)); `data[0]` is not an engine status | RS_HS.dbc + community [#102](https://github.com/klexical/openRS_/discussions/102) |
| 0x380 | Fuel level % (FuelLevelFiltered) | Motorola 10-bit: `((data[2]&0x03)<<8\|data[3]) × 0.4` | RS_HS.dbc PCMmsg30 |
