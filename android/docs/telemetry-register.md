# Focus RS telemetry register

Local audit against staging 1cc5ac39, 2026-12-16. Scope includes 58 named diagnostic requests, five RSProt probes and 31 CAN identifiers. Dynamic user queries and computed dashboard tiles are outside this inventory.

**Evidence.** Code means the implemented conversion. The [temperature comparisons](#temperature-sources) document recorded agreement separately. Candidate and disputed rows need independent reference readings. Unknown rows have no established physical interpretation. Keep private identifiers out of examples, exports and review captures.

The fixture used fresh VehicleState defaults, diagnostic data 01 02 03 04 through [ObdResponseParser](../app/src/main/java/com/openrs/dash/can/ObdResponseParser.kt) and [ObdMerge](../app/src/main/java/com/openrs/dash/data/ObdMerge.kt), or CAN data 01 through 08 through [CanDecoder](../app/src/main/java/com/openrs/dash/can/CanDecoder.kt). BCM 280B used a reassembled record with a synthetic LF match. The second column excludes bookkeeping. A dash means the fixture produced no visible change, including rejected frames and unchanged defaults. The third column also covers branches the fixture missed.

A is the first unsigned diagnostic byte. U and S are big-endian unsigned and signed 16-bit values. CAN bytes start at B0, Wn starts a big-endian word at Bn, .0 is the least significant bit, lowN takes N low bits and bits(start,length) follows the decoder's Motorola extraction.

## Validation priorities

1. **Ignition.** Keep 03EC–03EE out of driver guidance and 03EF raw. Verify identity, sign and scale independently with synchronized reference traces before assigning a cylinder or knock label. See [PID evidence](pid-reference.md).
2. **Tyres.** Only BCM 2813–2816 update pressure. A uniquely matched 280B can update temperature. The raw pressures [disagree](https://github.com/klexical/openRS_/issues/525#issuecomment-7396401368). Check both against a gauge at the same confirmed wheel following a sensor update. See [TPMS evidence](pid-reference.md#tpms--bcm-mode-22-current-method-v116) and ObdResponseParserTest.
3. **Pressure and temperature.** Keep manifold, throttle inlet and broadcast boost distinct. CAN 0F8 oil and PTU labels differ from the DBC. Retain the decoder's assignments pending independent warm-up traces. Check CanDecoderTest and BoostTipFreshnessTest.
4. **Freshness.** Verify a missing input while other traffic continues. PointGap uses 2 s for live RPM, brake and throttle. Shift lights require fresh RPM. An estimated gear needs current RPM and speed. Independent gear and reverse reports need their own current frames. Polled values use 4 s fast or 80 s slow where PolledFreshness applies. Check LiveInputFreshnessTest and RecorderFreshnessTest. MixtureFreshnessTest checks Custom dashboard AFR, oil life and charge temperature plus independent POWER F434 and F444 expiry. Charge air follows the shared 60 s temperature limit. A stamped F434 or F444 zero is a decoded value. Missing and future timestamps cannot establish a live reading.

When changing a source, update its row, add a known-input test with an independently derived expected value, and cite the capture or reference and any remaining disagreement.

## Performance inputs and commands

The audit uses deduplicated Focus RS recordings. Comparisons use relative times within one continuous segment. A clock reversal or a gap over two seconds across the selected streams starts a new segment. Incomplete frames are excluded. Detailed recording statistics remain private.

**Road speed.** Reviewed 0x130 reports support the last two bytes in hundredths of km/h. The [RS DBC](https://github.com/RCP1990/mk3-focus-can/blob/95c4d5a6c21e1b2b3f00ab92976f6aab7d4a985e/RS_HS.dbc#L181-L182) agrees. Comparisons against the nearest four-wheel median and the experimental second word of 0x160 ([#528](https://github.com/klexical/openRS_/issues/528)) showed close agreement. Neither comparison establishes ground speed. Wheel slip, different measurement points and transport timing limit agreement. Keep 0x130 as the only timer source.

**Engine speed.** The [RS definition](https://github.com/RCP1990/mk3-focus-can/blob/95c4d5a6c21e1b2b3f00ab92976f6aab7d4a985e/RS_HS.dbc#L249-L252) agrees with low12(W4) × 2 in replay. A speed receipt can precede available RPM. A missing launch reading stays unknown even if a later reading establishes a peak. Require a current 0x090 at speed receipt and at processing. Speed and RPM must be current on both wall and elapsed clocks when available. A GPS fix uses one pair of callback observation timestamps for its speed, RPM, gear, research rows and thermal segment. Provider acquisition elapsed time qualifies drive membership, and the original Location still supplies position age and lap timing. CSV and GPX timestamps date the recorder observation of the delivered coordinate and current telemetry, not a claim that those readings were measured at GPS acquisition. Coordinates retain provider delivery order. A delayed callback never backdates later telemetry or a recovery checkpoint. The accepted speed determines standstill for distance and fuel even if a database write takes time. A bookmark uses both clocks from the moment the note opens. Missing or expired RPM stays blank in new research rows, and a reported zero stays zero. A queued research row cannot carry speed, gear or RPM from a disconnected link. DRIVE uses the same motion age rule for its traces. The exact frame receipt also serves the barometer. Its pressure conversion is unchanged.

**Sudden rises ([#251](https://github.com/klexical/openRS_/issues/251)).** Stationary observations included isolated speed and RPM rises that promptly returned to baseline. The existing extreme-speed guard did not cover every jump. These observations motivate confirmation of sudden rises before they enter history.

For new history, peaks and PERF, a rise of at least 20 km/h within 200 ms from below 3 km/h, or at least 1,000 RPM within 100 ms from 500–1,200 RPM, waits for a distinct report from the same source. Use the existing one-second window with tolerances of 5 km/h or 200 RPM. The confirming value enters history. A return below the rise threshold counts immediately. These are recording rules. Live values, warnings, raw captures and old records stay unchanged. A genuine rapid change can therefore appear one report later in history. GARAGE waits through a pending speed jump before counting a departure. An unconfirmed RPM rise cannot delay confirmed movement. A restart while speed is uncertain discards that engine-off interval. Losing speed drops the open stand. A switch change still ends it. Confirm under load against a synchronized reference.

**Timing.** Speed receipts can pause independently of other traffic. PERF starts at 3 km/h and records the first qualifying adapter receipt at each threshold. The first CAN receipt more than two seconds after the last eligible speed ends the unfinished interval. This can be an unrelated report while 0x130 is silent. A completed 60 mph split survives. Queueing time alone cannot end an interval. A zero-duration burst cannot set a best time. If the first eligible speed after arming is already at or above 60 mph, disarm. There is no measured start-to-split interval. Elapsed time uses the adapter receipt on Android’s [elapsed real-time clock](https://developer.android.com/reference/android/os/SystemClock#elapsedRealtimeNanos()), including deep sleep. Wall-clock adjustments do not change split durations. For a boost sweep or TIP peak, check the latest valid 0x090 in wire order, then check the age of the queued reply. A CAN frame waiting for the collector can already qualify a pressure sample, including an engine-off reading that prevents a TIP peak. The same 0x090 supplies barometer and RPM. The POWER marker and history window use the TIP receipt’s elapsed clock when available. The sweep pairs duty and target at that same receipt. When callbacks queue, use the latest already merged command decoded before this TIP. Decode order distinguishes reports from one buffer. A later command cannot be borrowed. Compare against synchronized reference timing on a closed course before claiming absolute accuracy. Tests use synthetic inputs for stalled RPM and delayed collectors.

**Sweep inputs.** Chronological replay supports requiring an eligible RPM reading before accepting a TIP reply, and pairing only recent target and duty readings. A paired zero-duty reading is different from missing duty. Input pairing does not establish TIP scaling or how often a loaded sweep occurred.

**Electronic throttle.** PCM 093C and 091A replies carried two bytes. The supported PID catalogue lists ETC_ACT and ETC_DSD as unsigned words divided by 512, in degrees from 0 to 100. Paired actual and desired angles showed close agreement. The commanded angle may differ from the plate. Neither is pedal percent. [#206](https://github.com/klexical/openRS_/issues/206) still needs a synchronized independent angle reading.

**Wastegate duty.** Reviewed PCM 0462 replies had two data bytes. The supported PID catalogue gives TURBO_WGATE as U × 25 / 8192 percent. The Ford DID table gives U / 327.68 percent. Both describe the range 0–100%. Zero and nonzero readings were observed; dropping the low byte loses precision. Validate the exact width and range before refreshing a value. Keep the full precision in CSV. A maximum of at least 95% is the existing high-command threshold. The [Focus RS monitoring guide](https://ecutek.atlassian.net/wiki/spaces/SUPPORT/pages/85229606/Focus%2BRS%2BExample%2BROM) distinguishes solenoid duty and actuator pressure. The command alone cannot establish a mechanical limit. Tests near 95% and full scale are synthetic. Verify against a simultaneous independent command channel under load.

**Storage.** Room 19 adds an optional missing-RPM mask to PERF runs. Existing PERF rows keep their values and previous export behavior. The drive profile omits launch RPM when unknown and keeps a measured zero. Export schema 5 keeps both `boostSweep.maxWgdcPct` and `wgdcSaturated` as JSON null when no loaded point carries duty. Android excludes out-of-range duty in older drives without rewriting them. The Android chart and CSV preserve zero duty when the drive has a non-default sweep value, including a missing-duty marker, or later provenance. Otherwise all-zero sweep columns are indistinguishable from Room 9→10 migration defaults. The chart hides that series and the CSV leaves duty blank. For a long drive the Android chart selects a real reading from each nonempty time bucket and breaks at missing duty. Sapphire needs a compatible reader for export schema 5 and per-gear duty. Its support is verified separately. Diagnostic snapshot values are the last observed data. Consult `fieldAgesMs` for speed, RPM, throttle angles and commanded duty. An absent age means there is no receipt. Where elapsed receipts are available, a wall-clock correction cannot shorten the age of RPM, speed, barometer, CAN boost, MAP, TIP, duty or throttle angles. A polled timestamp in the future does not enter a drive or research event until the clock reaches it. The recorder compares polled arrival times to the drive start, each resume and skipped fixes on the elapsed clock. Decode order identifies distinct reports even when the wall clock moves backward. Simulated feeds without transport times retain wall stamps. The research CSV leaves an unknown gear estimate (Room 0) empty.

## How BOOST is calculated

[BoostRule](../app/src/main/java/com/openrs/dash/data/BoostRule.kt) uses the same MANIFOLD calculation for the live gauge and new drive points. For history and peaks only, a 0F8 byte 5 in the 248–255 kPa guard range needs a preceding frame from that same source in the same range within one second (#251). Live gauges and raw captures retain the first value. The link must be connected and the CAN 0F8 stamp at most 3 s old. A positive byte 5 supplies gauge kPa directly. At zero the app uses MAP minus measured barometric pressure only if MAP is at most 3.3 s old, CAN 090 was received within 2 s, barometric pressure is 60–115 kPa and the difference is below −1 kPa. Otherwise the result with a fresh zero byte is zero. A missing or stale CAN frame makes the reading unavailable.

[MapF40b.pollActive](../app/src/main/java/com/openrs/dash/data/MapF40b.kt) enables MAP whenever the service polls the PCM, including the engine-off sweep. The earlier recording-only policy is obsolete. The PCM response must declare one data byte for MAP and two for TIP actual or desired. CAN padding after the declared payload is ignored. TIP remains a separate diagnostic and sweep value. Its existing raw / 128 kPa absolute scale still needs independent calibration. Older drives can carry CAN_0F8 or TIP_033E sources. The calculation documents software behavior only. See BoostManifoldRuleTest and BoostProvenanceTest.

## Temperature sources

Replay included CAN 0F8, CAN 2F0 and AWD 1E8A. The diagnostic comparisons are limited to a single synchronized source. For each reply, require a broadcast on each side within 250 ms in the same continuous segment. Compare the preceding broadcast. Stable pairs also require the following value to agree with the preceding one. These checks establish agreement between reported values. Modules can share inputs, so agreement cannot establish accuracy against a physical thermometer.

| Channel | Source in °C, zero-based bytes | Evidence and limits |
|---|---|---|
| Engine oil | 0F8 B7 − 60 | ICM 78C DID 6017, two-byte big-endian value divided by 100. Stable paired readings agreed; this is a reported gauge value. |
| PTU | 0F8 B1 − 50 | Paired comparisons agreed with PCM 7E8 DID 070D after dividing the signed big-endian word by 16 and truncating toward zero, and with AWD 70B DID 1E3F divided by four. These references cover positive temperatures only. Ford's Focus RS workshop manual describes a PTU fluid thermistor monitored by the PCM. |
| Coolant | 2F0 low ten bits of the big-endian word at B4, minus 60 | PCM 7E8 DID F405, first data byte minus 40. Qualifying paired comparisons agreed closely. The upper signal bits were not observed to vary. Their placement follows the DBC. |
| RDU | AWD 703 request, 70B reply, DID 1E8A, unsigned first data byte minus 40 | The diagnostic catalog's signed flag conflicts with its stated range. Observations do not resolve signedness. Treat this as an AWD report that may be modelled. No independent fluid temperature reference was available. |

[RS_HS.dbc](https://github.com/RCP1990/mk3-focus-can/blob/main/RS_HS.dbc#L155-L185) swaps the oil and PTU names relative to these recordings. The swapped assignments do not agree with the paired ICM and AWD readings. [Kaiser Engineering](https://wiki.kaiserengineering.io/en/FordFocusSTRS) also places oil at bit 56. [Mishimoto's Focus RS track investigation](https://www.mishimoto.com/engineering/2017/12/diffs-hot-take-easy-rear-differential-cooler-rd-part-4-tale-two-track-days-part-1) describes inferred rear temperature. It does not establish the DID encoding.

A decoded value can still be an outlier. Keep raw observations distinct from accepted history and forecasts. On THERMAL, missing readings remain unknown. The freshness windows are 60 seconds for these broadcasts and 90 seconds for RDU. On disconnect, held readings become stale immediately.

For the next vehicle check, capture a synchronized cold start through normal warm-up with labelled diagnostics. Include subzero PTU if available. Compare RDU with a trusted AWD diagnostic display and, separately, a calibrated independent reference if available. A naturally observed raw byte of 128 or higher with a simultaneous reference would distinguish the RDU interpretations. Do not induce overheating.

## Air temperatures

[The Focus RS PID reference](pid-reference.md#air-temperature-sources) lists the four distinct temperature inputs. Paired reference observations were limited to a synchronized source under warm conditions. For each comparison, require reports before and after the diagnostic reply in the same segment, each within 250 ms. Compare the preceding report. These comparisons measure agreement between ECU outputs. Sensor calibration needs an independent reference.

| Input | What the recordings establish | Remaining uncertainty |
|---|---|---|
| Intake | The displayed formula generally reads slightly higher than paired PCM F40F. A zero raw word yields −127 °C and remains unavailable. | Subtracting 128 instead of 127 reduces the observed difference. Different filtering or quantisation could explain part of the difference. Keep the [RS DBC](https://github.com/RCP1990/mk3-focus-can/blob/main/RS_HS.dbc#L154-L157) offset pending another paired trace. |
| IAT2 ([#270](https://github.com/klexical/openRS_/issues/270)) | 03CA replied with one data byte. A−40 gives a plausible temperature, with paired readings close to intake at rest. | [Kaiser](https://github.com/KaiserEngineering/lib_pid/blob/516448e5a91e6fe4c0112366d99387cc2dd0d499/data/digital-dash-firmware.json) labels 03CA for the RS. [COBB](https://cobbtuning.atlassian.net/wiki/spaces/PRS/pages/608632980/Focus%2BRS%2BTuning%2BGuide) describes a post-throttle manifold reading but does not establish that DID. No sustained boost or independent reference establishes its location or calibration. |
| Legacy charge air | Observed positive PCM 0461 replies carried two-byte zero values. The decoder ignores that pattern without updating the value or receipt time. | No nonzero sample here validates signed decoding or the scale. A measured 0 °C on IAT2 (byte 40 decimal) is valid and separate. |
| Ambient ([#332](https://github.com/klexical/openRS_/issues/332)) | CAN 340 agreed closely with paired F446 readings within the observed temperature range. No 1A4 observations establish its equivalence. | The upper limit of the signed byte is 31.75 °C. A low-ten-bit interpretation of B6–7 divided by four minus 128 largely agrees in replay. The observations cannot distinguish the encodings in hot weather. CAN 270 also varies with ambient but is not a validated substitute. |

**Availability.** THERMAL marks held readings stale on disconnect or after 60 seconds without a fresh stamp. The custom dashboard blanks them. An age in the diagnostic JSON belongs only to that field. The raw legacy fields retain their original representations. IAT2 is additive and never feeds cooler peaks, readiness, forecasts or warnings.

**New history.** Isolated ambient drops in replay promptly reversed; confirmation prevents them entering new history. A jump of at least 3 °C in that window needs a second report from the same CAN ID within 2 °C and one second before it can enter a drive point or PERF result. Returning within 3 °C of the accepted value needs no confirmation. A pending report leaves a gap. Existing drives, raw logs and live values are unchanged.

**Vehicle check.** Log a cold start and ordinary warm-up with labelled IAT, IAT2, MAPT and ambient references. Compare IAT2 as engine load changes, including any naturally occurring boost. Check raw 340 bytes 6–7 and an independent ambient reference through 32 °C when conditions allow. Record any 1A4 separately. [Ford SSM 47004](https://static.nhtsa.gov/odi/tsbs/2018/MC-10140318-9999.pdf) describes a temporary outside-temperature display error after a rapid ignition cycle, so the cluster alone cannot certify the ambient scale.

## Thermal forecasts

[Readiness](../app/src/main/java/com/openrs/dash/ui/ThermalReadiness.kt) uses oil and PTU from CAN 0F8, coolant from CAN 2F0 and RDU from AWD 1E8A. The projected time to critical is an estimate from those readings. The readings advance in whole °C. Neither the projection nor a replay of these signals verifies the physical temperature.

The [predictor](../app/src/main/java/com/openrs/dash/data/ThermalPredictor.kt) fits up to 120 seconds in the current direction. It tolerates a one-degree wobble. A countdown requires at least two separate advances totalling more than one degree on the warm side of the operating floor (oil 80 °C, coolant 85 °C, PTU 50 °C, RDU 40 °C). The slower of the current and above-floor fits limits the rate.

Use the receipt times of new highs to avoid diluting a sustained climb with an earlier flat period. A plateau or the two-minute window can leave a measured increase at the start of the fit. Keep its arrival time when both reports were on the operating side of the floor. Use the preceding level only to identify the crossing. Its temperature and time are excluded from the fit. When a disproved high is the first report in the window, look past it to classify the first corrected level. Keep that same predecessor as the high expires. A return to the preceding level adds no crossing. A disproved first warm report cannot start the warm fit. Four highs one or two degrees apart give three complete intervals for a straight-line fit. When two successive two-degree changes take similar times, use their mean duration. An intermediate report can occur in either interval, both or neither. Keep up to five highs for this comparison and use the latest four for the regression. Similar means the durations differ by at most twice the mean sampling interval within the fit. Keep fractional milliseconds in the mean for this comparison, the midpoint check and the plateau timeout.

Four consecutive degrees also give two overlapping two-degree intervals. Compare the first interval with the second, and with twice the time taken for the last degree. If the last degree arrived closer to the expected midpoint and within the same tolerance, keep the first interval’s pace. Prefer the complete two-degree intervals in a tie.

A new high can set the pace while the climb continues. If the temperature stays at that high, preserve the supported crossing rate while the evidence remains current, even when the earliest crossing leaves the window. A plateau still ends the climb. After at least two disproved highs in this climb, limit the midpoint estimate and the fallback fit to the regression over the preceding three or four highs. Two matching two-degree changes can establish their own pace, including when they overlap.

A jump of more than two degrees between consecutive accepted readings cannot by itself accelerate an established CAN forecast. Measure the jump from the last observation even if it dipped a degree below the previous high. The preceding pace limits the estimate and a slower interval can reduce it. Time fresh intervals from the end of the jump. If a one-degree dip precedes another two-degree gain between highs, keep timing from the first limited jump. Repeated dips cannot renew that old pace beyond the 120-second window on a new advance. Three complete intervals or two matching two-degree rises after it can establish a new pace. A slower, uneven climb may never fit four highs in 120 seconds. Once the jump itself leaves the window, the next ordinary new high uses the remaining observations. Waiting at a level or returning to it cannot lift the limit.

The RDU is polled infrequently and can regularly gain several degrees between polls. The first jump above two degrees cannot accelerate an established pace on its own. A second faster interval can support an increase even when the second rise is only two degrees. Use the slower of the two rates to limit the increase.

When two large gains alternate with a smaller positive gain, compare the two overlapping spans of two poll intervals. Both large gains must arrive in the current two minutes. The older span may start earlier and serves only to limit the increase. Use the slower of those spans to limit acceleration. With at least four current polls, if the gains alternate between ordinary and large and every two-interval rise is equal, use the slowest of these two-interval rates, still subject to that limit. This timing rule also applies at startup, before any prior rate limit exists. It keeps the pace consistent when the smaller gain comes last. Otherwise the regression over current polls can further reduce the estimate. Three ordinary intervals end the limit. A jump whose starting report has expired cannot by itself keep the limit in effect.

A reversal or a sustained flat period ends the climb. Other sequences use the readings and their receipt times. A one-degree dip and return add no new high. Two subsequent readings one degree lower can disprove an isolated early high for this timing calculation. That high cannot establish a plateau or become the starting level as the earlier readings expire. Reapply the limit appropriate to the corrected step, retaining any limit still supported by an earlier jump. If the correction returns to the previous high, keep its limit. A return to an established high retains its previous rate ceiling. A one-degree dip cannot replace a supported crossing pace with a slower regression from the lower report when an older crossing leaves the window. A plateau or a loss of evidence can still end the fit. If a reading immediately returns from one extra degree to a level with a supported crossing pace, keep that earlier pace while the rise still has evidence. For CAN this includes a one-degree dip just before the extra degree. Repeating the higher reading ends this exception. If the previous CAN pace came from regression alone, wait for both lower reports before restoring its rate ceiling. One lower report can be a dip within a continuing rise. Each separately disproved high must respect the same ceiling. The regression supplies no crossing time.

If the two lower reports establish a new high above the previous level, time the corrected CAN rise at the first lower report. The second lower report confirms it. An interval still in the window at the first report can qualify even if it expires before confirmation. Keep the pace supported by the corrected crossings for the next jump. A subsequent isolated extra degree or a one-degree dip below the corrected level cannot replace this pace. Keep the current countdown capped while the temperature stays at the same level. A reversal of more than one degree from the corrected level or a plateau still ends the rise.

A repeated reading cannot gain apparent rise as the oldest observation leaves the window. Whole-degree readings that differ by only one degree cannot establish a direction. The measurements and stored history stay intact.

Repeated reports at the same temperature cannot shorten the countdown or revive a heating or cooling trend by dropping older readings. This applies to both summaries during a measured heat hold. With no further progress the rate levels off after twice the recent interval, with a minimum of ten seconds. Repeating a CAN high, dipping one degree or returning to the same high cannot postpone that deadline as older intervals leave the fit. When two lower reports disprove a single extra degree, restore the deadline of the previous level if the readings returned to it. If the interval ends between two milliseconds, use the first millisecond after it. For a two-degree advance between highs with intervening observations the whole interval counts. A dip of one degree immediately before the new high does not shorten that interval. The increase from the last reading still determines the acceleration limit. Allow at least that interval before ending the rise, including when the next advance is one degree. For a larger advance between highs or consecutive reports with no observation between them, use time per degree. Use the median of the last three intervals when available. For two consecutive one-degree advances, allow at least their combined duration before declaring a plateau. If an intermediate degree arrives early in the next pair, allow the duration of the preceding two-degree change as well. For consecutive CAN rises eligible for the two-degree comparison, allow the same two observation intervals of timing tolerance before ending the climb. Decide whether the first degree has levelled off while it is still current so later window changes cannot invent a pause. When there are only two intervals, the starting level needs to have stayed steady for that rule to apply. Ignore isolated highs already disproved by the next two readings when checking that starting level. A sustained flat period ends a climb. Its start remains the baseline for the next climb even after the earlier intervals leave the window. If two earlier peaks reached the current reading with a dip back to the same baseline or lower in between, the repeated range cannot sustain a countdown. A higher reading can supply new evidence. These are software safeguards. Real lead time on a sustained approach to a limit still needs vehicle evidence.

- CAN readings need ten observations. A new value after a ten-second gap starts a fresh series. Each fit ends at the latest observation. Reusing a held AWD reply cannot add an observation or recalculate the slope. The RDU needs three polls spanning at least nine seconds because polls are spaced by the slow polling schedule. When fewer than three polls remain within the last 120 seconds, the estimate expires. A stopped clock, stale source, lost connection or reset cannot provide new evidence. After a clock jump or a gap in evaluations, a held receipt seen before the break cannot seed the new fit, even if it was seen between forecast ticks. Compare wall time with elapsed time on every evaluation. A change in their difference of more than 50 ms since the previous check or the start of the series restarts the fit, even if both clocks advanced. Smaller differences can come from scheduling between the two clock reads. Exclude reports received by the evaluation that detects a correction, including replies still queued for delivery. Compare transport arrival and the correction using the same monotonic nanosecond clock. If either time is missing, wait for a stamp later than both the corrected wall time and the old wall time projected to the correction. After the correction, require ten new CAN observations or three new RDU polls. A fresh measured warning still applies.
- The five-minute cutoff uses the unrounded estimate. At numerical equality, compare the projected temperature with the critical limit. Allow two representable floating-point steps at that limit for conversion and arithmetic, including for custom Fahrenheit settings. This allowance only applies to forecast timing. Live regression keeps times in milliseconds and converts to degrees per minute before dividing, to avoid rounding a rate per second at the cutoff. Measured warnings and critical limits apply immediately, including during warm-up and #251 confirmation. The usual recovery holds and measurement freshness limits still apply. The alert describes the report that the session evaluated, about once a second. Live cards can receive newer values between evaluations. Cooling needs two separate declines. A rebound above the recent low pauses that label. A conflicting slope leaves the current direction unknown. A recovery hold alone does not establish a downward trend. A forecast on hold cannot tell us whether the temperature is easing. During a measured warning the checklist still shows any supported time to critical. While an active countdown is supported, label that sensor as rising even if its rate is within the usual ±0.5°C/min steady range. The stored end-of-drive slope continues to describe the full historical window.

## Diagnostic requests

The five RSProt probes below address 0x731, the keyless module. The DE00–DE02 names are legacy field names. They establish no vehicle function or unit. Keep them in diagnostics and separate from the CAN launch-control and ESC reports ([#289](https://github.com/klexical/openRS_/issues/289)).

| Source (hex) | Changed fields in fixture | Conversion and units | Evidence |
|---|---|---|---|
| BCM 4028 | `batterySoc` | A % | Code |
| BCM 4029 | `batteryTempC` | A−40 °C | Code |
| BCM 4090 | `batteryCurrentA` | U/16−512 A | Code |
| BCM DD04 | `cabinTempC` | A−40 °C | Code |
| BCM 411D | `batteryChargingVoltageDesired` | A/10 V target | Code |
| BCM 2813 | `tirePressLF` | U/20 psi LF, 5–70 | Wheel source, gauge pending #525 |
| BCM 2814 | `tirePressRF` | U/20 psi RF, 5–70 | Wheel source, gauge pending #525 |
| BCM 2816 | `tirePressLR` | U/20 psi LR, 5–70 | Wheel source, gauge pending #525 |
| BCM 2815 | `tirePressRR` | U/20 psi RR, 5–70 | Wheel source, gauge pending #525 |
| BCM 280B | `tireTempLF` | 12 bytes, unique known ID, bytes 7–8 /20 psi for validation only and byte 9−40 °C, status ≥6. LF fixture only | Temperature only #525 |
| BCM 280F | `tpmsSensorIdLF` | Opaque 32-bit LF | Private |
| BCM 2810 | `tpmsSensorIdRF` | Opaque 32-bit RF | Private |
| BCM 2811 | `tpmsSensorIdRR` | Opaque 32-bit RR | Private |
| BCM 2812 | `tpmsSensorIdLR` | Opaque 32-bit LR | Private |
| BCM DD01 | `odometerKm` | Unsigned 24-bit km, extended session | Code |
| AWD 1E8A | `rduTempC` | A−40 °C | Code · [temperature evidence](#temperature-sources) |
| AWD 1E8B | `awdClutchTempL` | A−40 °C | Candidate |
| AWD 1E8C | `awdClutchTempR` | A−40 °C | Candidate |
| AWD 1E90 | `awdReqTorqueL` | U counts, scale unknown | Candidate |
| AWD 1E91 | `awdReqTorqueR` | U counts, scale unknown | Candidate |
| AWD 1E92 | `awdDmdPressure` | U counts, scale unknown | Candidate |
| AWD 1E93 | `awdPumpCurrent` | A/10 A | Candidate |
| AWD 1E80 | `transOilTempC` | A−40 °C | Candidate |
| AWD 1E9E | `awdClutchCurL` | S/128 A | Code |
| AWD 1E9F | `awdClutchCurR` | S/128 A | Code |
| AWD 1ED1 | `awdClutchPressureL` | S×2 mbar | Code |
| AWD 1ED2 | `awdClutchPressureR` | S×2 mbar | Code |
| PCM 093C | `etcAngleActual` | U/512 °, 0–100 | Catalogue and recordings |
| PCM 091A | `etcAngleDesired` | U/512 °, 0–100 | Catalogue and recordings |
| PCM 0462 | `wgdcDesired` | U×100/32768 %, 0–100 | Catalogue and recordings |
| PCM 03EC | `ignCorrCyl1` | −S/512, proposed ° | Disputed #824 |
| PCM 03ED | `ignCorrCyl2` | −S/512, proposed ° | Disputed #824 |
| PCM 03EE | `ignCorrCyl3` | −S/512, proposed ° | Disputed #824 |
| PCM 03EF | `pcm03EfRaw` | U counts only, schema 3 | Unknown #222 |
| PCM 03E8 | `octaneAdjustRatio` | S/16384 ratio | Code |
| PCM 03CA | `manifoldChargeTempC` (IAT2) | A−40 °C | [Trial](#air-temperatures) |
| PCM F43C | `catalyticTempC` | U/10−40 °C | Code |
| PCM F434 | `afrActual`, `afrSensor1`, `lambdaActual` | AFR = U×0.0004486, λ = AFR/14.7 | Code |
| PCM F444 | `afrDesired`, `commandedAfr` | λ = U/32768 in commandedAfr, afrDesired = λ×14.7 | Code |
| PCM 033E | `tipActualKpa` | U/128 kPa absolute, throttle inlet | Code |
| PCM 0466 | `tipDesiredKpa` | U/128 kPa absolute, requested inlet | Code |
| PCM F40B | `mapKpa` | A kPa absolute, manifold, 255 saturated. Polled even outside recording | Code |
| PCM 0318 | `vctIntakeAngle` | S/16 °, catalog says desired | Candidate |
| PCM 0319 | `vctExhaustAngle` | S/16 °, catalog says desired | Candidate |
| PCM 054B | `oilLifePct` | A clamped to 0–100 % | Code |
| PCM F423 | `hpFuelRailPsi` | U×1.45038 psi | Code |
| PCM 0548 | `fuelRailPressure` | U/2 kPa | Code |
| PCM F42F | `FuelLevel_OBD` | A×100/255 %, separate from CAN 380 | Code |
| PCM 0304 | `batteryVoltage` | U/2048 V target, never terminal voltage | Target #365 |
| PCM 116B | `sparkAdvance` | S/4 ° | Candidate |
| PCM F404 | `calcLoad` | A×100/255 % | Code |
| PCM F40E | `timingAdvance` | A/2−64 ° | Code |
| PCM F415 | `o2Voltage` | A/200 V | Code |
| PCM F406 | `shortFuelTrim` | A×100/128−100 % | Code |
| PCM F407 | `longFuelTrim` | A×100/128−100 % | Code |
| AWD EE0B | `rduEnabled` | A equals 1, extended session | Code |
| PSCM FD07 | `pdcEnabled` | A equals 1, extended session | Code |
| FENG EE03 | `fengEnabled` | A equals 1, extended session | Code |
| RSPROT DE00 | `lcArmed` | A equals 1 | Probe |
| RSPROT DE01 | `lcRpmTarget` | Raw U, meaning and units unknown | Probe |
| RSPROT DE02 | `assEnabled` | A equals 1 | Probe |
| RSPROT EE01 | — | Debug log only | Unknown |
| RSPROT FD01 | — | Debug log only | Unknown |

## Broadcast CAN

| Source (hex) | Changed fields in fixture | Conversion and units | Evidence |
|---|---|---|---|
| CAN 070 | `torqueAtTrans` | bits(37,11)−500 Nm and B7.7 suspension button | Code |
| CAN 225 | — | B5.3 launch engagement, diagnostic only | Code |
| CAN 076 | `throttleHasSource`, `throttlePct` | B0×0.392 % | Code |
| CAN 080 | `accelPedalPct` | low10(W0)/10 %, B0.5 reverse | Code |
| CAN 090 | `barometricPressure`, `rpm` | low12(W4)×2 rpm and B2/2 kPa barometric | RPM from DBC and recordings, barometer comparison above |
| CAN 0C8 | `gaugeIllumination`, `ignitionStatus` | low5(B0) illumination, B3.6 parking brake, bits 3–6 of B2 ignition | Code |
| CAN 0F8 | `boostKpa`, `oilTempC`, `ptuTempC` | B7−60 °C oil, B1−50 °C PTU, B5+101.325 kPa stored boost, no vacuum | Code · [temperature evidence](#temperature-sources) |
| CAN 130 | `speedKph` | W6/100 km/h | DBC and recordings |
| CAN 160 | `longitudinalG` | low10(W6)/256−2 g, reject 1022–1023 | Code |
| CAN 180 | `lateralG`, `verticalG`, `yawRate` | low10(W2 or W0)/256−2 g lateral or vertical respectively, low12(W4)×0.03663−75 °/s yaw | Code |
| CAN 1B0 | — | B6 high nibble when B4=0, Sport/Track requires 420 | Code |
| CAN 1C0 | `escStatus` | bits(10,2) ESC enumeration | Code |
| CAN 190 | `wheelSpeedFL`, `wheelSpeedFR`, `wheelSpeedRL`, `wheelSpeedRR` | low15(W0,W2,W4,W6)×0.011343006 km/h per wheel | Code |
| CAN 230 | — | bits(0,4) gear code, no broadcast observed on this RS | Code |
| CAN 2C0 | `awdLeftTorque`, `awdRightTorque` | bits(20,12) and bits(52,12) Nm, ≥0xFFE becomes zero | Lossy |
| CAN 2F0 | `coolantTempC`, `intakeTempC` | low10(W4)−60 °C coolant, low10(W6)/4−127 °C intake | [Coolant](#temperature-sources) · [intake](#air-temperatures) |
| CAN 340 | `ambientTempC` | Signed B7/4 °C | [Cold range only](#air-temperatures) |
| CAN 1A4 | `ambientTempC` | Unsigned B4/4 °C, ceiling filter #185 | Limited |
| CAN 040 | `lamps` | B2 top two bits both set means SRS indicator on | Code |
| CAN 300 | — | Recognized only, no charging decode | Unknown |
| CAN 010 | `steeringAngle` | low15(W6)×0.04395 °, positive if B4.7 else negative | Code |
| CAN 138 | `clutchPedalPct` | low10(W2)/10 % clamped | Code |
| CAN 1E0 | `avgFrontWheelSpeedKph`, `wheelRotFL`, `wheelRotFR`, `wheelRotRL`, `wheelRotRR` | B0–B3 rotation counters, W4/100 km/h | Code |
| CAN 252 | `brakePressure` | low12(W1)/40.95 % normalized brake input, no bar conversion | Code |
| CAN 420 | — | Validated B6 mode code, B7.0 Sport/Track, B6.2 launch control | Code |
| CAN 260 | `startStop` | B0.0 start-stop button | Code |
| CAN 2D8 | `startStop` | B0.7 start-stop off latch | Code |
| CAN 305 | `driveModeButtonPressed` | B4.2 drive-mode button | Code |
| CAN 380 | `fuelLevelPct` | low10(W2)×0.4 % clamped | Code |
| CAN 40A | — | Segmented VIN | Private |
| CAN 360 | `engineState360`, `odometerKm` | B3–B5 unsigned km, B7 engine state | Code |
