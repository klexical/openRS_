# Contributing to openRS_

Thanks for your interest in contributing to openRS_! This project aims to give Focus RS owners the telemetry dashboard Ford never made.

## Getting Started

1. **Fork** the repository and clone your fork
2. Create a **feature branch** from `staging`: `git checkout -b feature/your-feature`
3. Make your changes
4. **Test** on a real device if you can (above all for CAN or OBD changes)
5. Submit a **pull request** against `staging`

## Development Environment

- **JDK 17** (Android Studio brings one)
- **Android SDK 35**
- Kotlin and every other dependency come through Gradle. [README.md](README.md#build) has the build commands.

## Code standards

[CODING_STANDARDS.md](../CODING_STANDARDS.md) is what review checks. Before you edit an area, read its file in
[`.claude/rules/`](../.claude/rules/): each one lists that area's pitfalls (for example `obd-polling.md` before a new
DID, `can-decoding.md` before a new CAN frame). Document CAN IDs and DID formulas with their source.

## Architecture Guidelines

### Adding a New OBD PID

1. Add the field to `VehicleState.kt` with a sensible default — `VehicleState.copy()` is at the JVM 255-slot limit, so a new field needs an unused one removed first, or store the value off-state (`genericValues`) ([#199](https://github.com/klexical/openRS_/issues/199))
2. Add the query string to `ObdConstants.kt` in the appropriate ECU query array (e.g. `PCM_FAST_QUERIES` / `PCM_SLOW_QUERIES`, `BCM_QUERIES`)
3. Add the response parser in `ObdResponseParser.kt` (e.g. inside `parsePcmResponse()` or `parseBcmResponse()`) and stamp it with `markFresh()` — the coverage-guard tests in `ObdResponseParserTest` fail for a polled DID without a stamping decoder
4. Merge it in `data/ObdMerge.kt` → `ObdMerge.merge()` — the production merge, called by `LiveTelemetry.onObdReply` for every reply (`CanDataService.mergeObdState()` hands each one in). A field keeps its value through its "not received" sentinel; a field whose valid range includes its default (a decoded 0 is a reading) must be taken by the reply's own stamp (`carried`), never by value ([#226](https://github.com/klexical/openRS_/issues/226))
5. Add UI display in the appropriate tab composable
6. Document the PID in [`android/docs/pid-reference.md`](docs/pid-reference.md)

How often each group is polled is set in `ObdConstants.kt`; `.claude/rules/obd-polling.md` explains the groups.

### Adding a New CAN Frame

1. Add the constant `ID_xxx` to `CanDecoder.kt`
2. Add it to the `KNOWN_IDS` set
3. Add the decode case in the `when` block
4. Add the field(s) to `VehicleState.kt` (same slot limit as above — [#199](https://github.com/klexical/openRS_/issues/199))

### Connection Architecture

`can/SlcanConnection.kt` owns the connection to the adapter and runs over one of three transports:
`WebSocketSlcanTransport.kt` (MeatPi USB over Wi-Fi), `TcpSlcanTransport.kt` (MeatPi Pro over Wi-Fi) and
`BleSlcanTransport.kt` (either adapter over Bluetooth LE). [README.md](README.md#how-the-app-talks-to-the-car) has the
overview; `.claude/rules/connection-link.md` and `ble.md` have the details.

## Pull requests

- Open the pull request against `staging`, from a branch named `feature/<topic>` or `fix/<issue>-<topic>`.
- Fill in [the pull request template](../.github/PULL_REQUEST_TEMPLATE.md): it asks for the issue, the evidence, and how
  the change was tested.
- A fix comes with a test that fails without it.
- A change a user would notice adds a changelog fragment under [`changelog.d/`](changelog.d/README.md), not an edit to
  `CHANGELOG.md`.
- Run `./gradlew test` and `./gradlew lint` before you push.

## Bug Reports

Use the [bug report form](https://github.com/klexical/openRS_/issues/new/choose). It asks for the app version, the
adapter and its firmware, and how you connect. A diagnostic export helps most; read "Before you share an export" in the
[root README](../README.md) first.

## Help verifying on a car

If you have a Focus RS and FORScan or an OBDLink, help is welcome with:
- Brake pressure calibration (raw 0–4095 from `0x252`; needs a known-pressure reference)
- HVAC and IPC module addresses and DIDs (the app's DID prober can read them)
- MS-CAN parameters (needs a second adapter)
- Further BCM and IPC DIDs that are not mapped yet

Tyre temperatures are read through BCM DID `0x280B`; the single DIDs `0x2823`–`0x2826` do not answer on this BCM
(see [`android/docs/pid-reference.md`](docs/pid-reference.md)).

## License

By contributing, you agree that your contributions will be licensed under the MIT License.
