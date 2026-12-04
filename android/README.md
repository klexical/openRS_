<p align="center">
  <img src="../assets/images/openrs-wordmark.svg" width="320" alt="openRS_"><br/>
  <sub>Android app: build, test and find your way around</sub>
</p>

What the app does, which release to install and how to set up an adapter are in the
**[root README](../README.md)**. This page is for building the app and working on its code.

## Build

You need JDK 17 and the Android SDK (compile SDK 35). Android Studio brings both. The app runs on Android 9 or newer.

```bash
git clone https://github.com/klexical/openRS_.git
cd openRS_/android
./gradlew assembleDebug     # app/build/outputs/apk/debug/openRS_v<version>-staging-debug.apk
./gradlew test              # unit tests
./gradlew lint              # Android lint, as CI runs it
bash scripts/install-debug.sh   # build, install over ADB and start the app
```

Copy `local.properties.example` to `local.properties` and set your SDK path; the Google Maps and weather keys in it are
optional. Release builds are signed only in CI;
[docs/signing-setup.md](docs/signing-setup.md) describes the keystore. The version name and the APK file name come from
`app/build.gradle.kts`; nightly builds get theirs from the build date (see
[ADR 0001](https://github.com/klexical/openRS_/blob/main/docs/adr/0001-nightlies-replace-release-candidates.md)).

## Where things are

| Looking for | Go to |
|---|---|
| A map of the source files, one line each | [`.claude/rules/source-layout.md`](../.claude/rules/source-layout.md) and [`source-layout-ui.md`](../.claude/rules/source-layout-ui.md) |
| Rules and pitfalls for one area (CAN decoding, polling, BLE, UI, exports …) | the matching file in [`.claude/rules/`](../.claude/rules/) |
| Words the project uses, defined once | [`GLOSSARY.md`](../GLOSSARY.md) |
| Code standards that review checks | [`CODING_STANDARDS.md`](../CODING_STANDARDS.md) |
| CAN IDs, Mode 22 DIDs and their formulas | [docs/pid-reference.md](docs/pid-reference.md) |
| Adapter setup, Wi-Fi and Bluetooth LE | [docs/hardware-setup.md](docs/hardware-setup.md) |
| Flashing the openRS_ adapter firmware | [docs/firmware-update.md](docs/firmware-update.md) |
| Design decisions | [docs/adr/](docs/adr/) |
| What changed | [CHANGELOG.md](CHANGELOG.md) and the pending entries in [changelog.d/](changelog.d/) |
| How to contribute | [CONTRIBUTING.md](CONTRIBUTING.md) |

## How the app talks to the car

The app reads the car through a MeatPi adapter that speaks SLCAN. `can/SlcanConnection.kt` owns one connection: it opens
a transport, sets the adapter up, checks that real CAN frames arrive, then passes broadcast frames to `CanDecoder.kt`
and runs the Mode 22 pollers. The transport depends on the adapter and the connection method:

- `WebSocketSlcanTransport.kt` for the MeatPi USB over Wi-Fi
- `TcpSlcanTransport.kt` for the MeatPi Pro over Wi-Fi
- `BleSlcanTransport.kt` for either adapter over Bluetooth LE

Everything decoded lands in one immutable `VehicleState`, which the screens read.

## Browser demo and Sapphire

`browser-emulator/` is the browser demo of the v2.2.6 app, published at
[klexical.github.io/openRS_/emulator](https://klexical.github.io/openRS_/emulator/). Sapphire, the drive viewer that
opens the app's exports, lives in [`web/`](https://github.com/klexical/openRS_/tree/main/web) on `main` and is
published at [klexical.github.io/openRS_](https://klexical.github.io/openRS_/).

## License

MIT, see [LICENSE](../LICENSE).
