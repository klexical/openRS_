---
paths:
  - "**/com/openrs/dash/**/*Boost*"
  - "**/com/openrs/dash/service/HudOverlayService.kt"
  - "**/com/openrs/dash/service/DriveRecorder.kt"
  - "**/com/openrs/dash/ui/DrivePage.kt"
  - "**/com/openrs/dash/ui/CustomDashPage.kt"
  - "**/com/openrs/dash/ui/KnockScatter.kt"
  - "**/com/openrs/dash/data/KnockCapture.kt"
  - "**/com/openrs/dash/ui/trip/**"
  - "**/web/src/lib/boost.ts"
---
# openRS_ Known Gotchas — Boost / TIP rule (#207)

- **Live pressure = `BoostSession.gauge(vs, nowMs)` = manifold boost (#846, policy `boost-v4-manifold`)**
  - **The rule (owner's decision "Boost and vacuum"):** boost reads like an analog boost / vacuum gauge — manifold pressure
    against outside air, source `MANIFOLD`, labelled **BOOST**. CAN 0x0F8 byte 5 while fresh (`boostKpa` stamp ≤
    `BoostRule.CAN_FRESH_MS`); above 0 that value; at 0 (the byte has no vacuum) MAP 0xF40B − measured baro when MAP is
    ≤ `BoostRule.MAP_FRESH_MS` old, the link is connected, baro is 60–115 kPa from a 0x090 received ≤ 2 s ago
    (exact frame time, independent of the throttled RPM stamp) and the result is more than one MAP step (1 kPa,
    `VACUUM_DEADBAND_KPA`, the rounding of MAP's whole kPa against baro's half kPa) below 0; otherwise 0. No fresh 0x0F8 → no reading
    ("—", recorded as NONE). TIP is never shown as boost: it reads the pressure before the throttle, far above the
    manifold at part throttle (#846 has the export evidence). For recording and peaks only, `read()` requires a second
    0x0F8 byte 5 in 248–255 kPa within one second of the previous one in that range (#251). The first is a gap.
    Keep live gauges and raw evidence unchanged. Freshness uses a wall
    clock (`wallClockMs()` in composables, a 1 s tick in the HUD) — never `lastUpdate`. Peaks are per source (BoostSession).
  - **MAP is always polled** (`MapF40b.pollActive()`, fast group + engine-off sweep): it is the vacuum side. Its byte stops
    at 255 kPa absolute, which a hard pull reaches, so it never supplies the positive side.
  - **TIP stays recorded** (`tipActualKpa`, target, WGDC) for the boost sweep / by-gear stats, which compare TIP actual
    with TIP desired. Live TIP cells use absolute pressure when baro expires. Sweep and TIP target
    charts use the baro of each sample and label any fallback to standard atmosphere.
  - **Stored:** drives store per-point source + baro and the peak's source; never infer them for old rows. Drives under
    `rc7-boost-v3` hold TIP or CAN_0F8 points and keep showing them as recorded (TIP / BOOST). Every reader of recorded
    boost goes through `StoredBoost` (reading + source / legacy "source not recorded" / none): trend and compare only within
    one kind, chart lines per source, map / RaceChrono / TrackAddict use the drive peak's source only; bookmark / lap /
    perf-run boost has no source column → not shown or exported. VehicleState has no boost getters; `withPeaksUpdated`
    doesn't touch `peakBoostPsi`.
  - **Views:** TRIP chart pressure channels break at every unavailable / other-source sample, also after downsampling
    (`TimeSeriesMath.pressureSamples` keeps one observation per nonempty bucket at its original time).
    Knock scatter draws only events of the axis's source. RaceChrono / TrackAddict carry
    NO pressure column (their only one is "Boost"); Sapphire mirrors the rule and converts plotted values / axes /
    tooltips / peaks to the unit (`web/src/lib/boost.ts`; it must learn the `MANIFOLD` source name).
  - **Zero point:** byte 5 read about 4 kPa (0.6 psi) below MAP − baro under boost in the exports (#846), so the gauge
    can hold 0 for the first few kPa above outside air before byte 5 rises. That is the byte's own zero, not a fault (#207).
  - Unverified on the car: whether byte 5 is referenced to measured baro or to standard atmosphere (#207; every export so
    far is at one altitude), and MAP with the engine off (no export has it).
  - MAP 0xF40B follows only the cycle's first TIP; TIP's second request (#736) has none beside it, so a recorded point's
    TIP can be up to 0.75 s newer than its MAP. A TIP / MAP comparison (#271) uses steady readings, not one point.
- **Live gauge name vs recorded source labels (#207, #846)** — the live gauge (DRIVE hero, HUD, TRIP live readouts,
  Custom Dashboard `boostKpa`, incl. saved layouts that say "TIP") is labelled plain **BOOST** — no qualifier, subtitle or
  help text (owner's direction) — via `liveGaugeLabel()` / `dashCellLabel()` in `ui/BoostLabels.kt`. Recorded views name
  each point's source: **BOOST** for `MANIFOLD` and for CAN_0F8, **TIP** for 0x033E (older drives), and exports keep the
  source IDs. Don't relabel history or exports to today's rule
- **TIP is `raw / 128` kPa absolute** — 0x033E/0x0466 (existing scale retained, independent calibration unresolved). `/903.81` is the Ford-DID **psi** formula; using it hid TIP and starved BOOST SWEEP ([#198](https://github.com/klexical/openRS_/issues/198)). Do not reintroduce 903.81
