# openrs-fw

Custom firmware for MeatPi WiCAN adapters, purpose-built for the Ford Focus RS Mk3. Part of the [openRS_ project](../README.md).

Forked from [`meatpiHQ/wican-fw`](https://github.com/meatpiHQ/wican-fw) — the proven WiFi/CAN/OTA stack is retained and a Focus RS module (`focusrs`) is layered on top.

**Current versions:** USB v1.61, PRO v1.2 (GitHub releases `fw-usb-v1.61` and `fw-pro-v1.2`) — release binaries in `firmware/release/`. These builds report themselves as `USB v1.61-rc.1` and `PRO v1.2-rc.1` (version string in `patches/apply_patches.py`, `firmware_version` in `release/BUILD_MANIFEST_*.json`).

**Supported devices:** WiCAN USB-C3 (verified), WiCAN Pro (verified).

---

## Features

### Core (inherited from wican-fw)
- ELM327 TCP passthrough on port 3333
- ATMA (CAN Monitor All) mode
- OTA firmware updates via web browser
- WiFi AP mode with configurable SSID/password
- REST API (`/settings`, `/status`)

### Focus RS additions (openrs-fw)
- **Drive mode write** — send N/S/T/D directly from the app
  - Simulates the physical drive mode button on CAN ID 0x305 (byte 4, bit 2)
  - Uses 0x420 to disambiguate Sport from Track (0x1B0 alone is ambiguous)
  - Up to USB v1.61 / PRO v1.2: persists the selected mode to NVS, and the car boots in that mode next ignition on. From USB v1.62 / PRO v1.3 the mode is not saved ([#628](https://github.com/klexical/openRS_/issues/628))
- **ESC control** — On / Sport / Off via CAN button simulation (0x260 byte 5, bit 4)
- **Launch Control enable/disable**
- **Auto Start/Stop kill** — up to USB v1.61 / PRO v1.2, each request presses the ASS button on CAN 0x260 (byte 1, bit 0) once. The button toggles, so with start-stop already off the press turns it back on ([#642](https://github.com/klexical/openRS_/issues/642)). From USB v1.62 / PRO v1.3 (not yet released; source on staging, see the [firmware changelog](CHANGELOG.md)), the request only saves the setting and presses nothing until a start-stop state signal is found.
- **Boot apply** — up to USB v1.61 / PRO v1.2, start-up applies the saved drive mode, ESC mode and ASS kill. From USB v1.62 / PRO v1.3, start-up sends nothing to the car ([#628](https://github.com/klexical/openRS_/issues/628), [#643](https://github.com/klexical/openRS_/issues/643)).
- **Link lock** — From USB v1.62 / PRO v1.3 (not yet released; source on staging, see the [firmware changelog](CHANGELOG.md)), drive-mode, ESC and start-stop kill commands are refused until the adapter's Wi-Fi password and Bluetooth PIN are both changed from the factory defaults ([#640](https://github.com/klexical/openRS_/issues/640)). See [Before you use car commands](#before-you-use-car-commands).
- **Bluetooth LE** uses the MeatPi firmware's transport. Enable it in the adapter's web interface before pairing. See [connection support by app release](../android/docs/hardware-setup.md#which-connection-to-use).
- **Battery protection** — configurable voltage threshold (default 12.2V) for sleep mode
- **Battery voltage REST API** (`GET /api/frs` → includes `battery_mv`)
- Wi-Fi network names start with `openRS_` on openrs-fw. Bluetooth names start with `WiC_`. Both prefixes are followed by 12 hexadecimal characters.

---

## Hardware Compatibility

### Primary Target — WiCAN-USB-C3

| Field | Value |
|-------|-------|
| Board | MeatPi WiCAN-USB-C3 |
| SoC | ESP32-C3 |
| Toolchain | ESP-IDF v5.x |
| CAN Driver | TWAI (ESP32 built-in) |
| CAN Speed | 500 kbps (HS-CAN) |
| WiFi | 2.4GHz 802.11 b/g/n |
| BLE | Bluetooth 5.0 LE |

### WiCAN Pro — Verified

The **MeatPi WiCAN Pro** is a higher-end adapter with MicroSD logging and a raw TCP SLCAN interface (port 35000). According to the vendor's documentation it has no GPS receiver of its own: a position reaches it only through an accessory on its USB host port, which the openRS_ firmware does not read ([#71](https://github.com/klexical/openRS_/issues/71)). openRS_ firmware PRO v1.0 is the first stable release for this hardware.

| Feature | Status |
|---------|--------|
| Raw TCP SLCAN connection (app) | ✅ Working |
| Passive CAN frame reception (app) | ✅ Working |
| OBD polling PCM/BCM/AWD/PSCM (app) | ✅ Working |
| DTC scan and clear (app) | ✅ Working |
| openrs-fw build (`build.sh --target pro`) | ✅ Working |
| openrs-fw `OPENRS?` probe (slcan.c) | ✅ Working |
| openrs-fw `AT+FRS` command channel (slcan.c) | ✅ Implemented — pending flash test |
| CAN write (drive mode) | ✅ Working |
| CAN write (ESC) | ⚠️ Under investigation ([#125](https://github.com/klexical/openRS_/issues/125)) |
| CAN write (LC, ASS) | ✅ Working |
| GPS from a USB accessory | ❌ Not implemented (the Pro has no GPS receiver of its own) |
| MicroSD remote control | ❌ Not yet implemented |

| Field | Value |
|-------|-------|
| Board | MeatPi WiCAN Pro |
| SoC | ESP32-S3 (Xtensa) |
| Flash | 16MB |
| PSRAM | 8MB (octal, 80MHz) |
| Upstream tag | `v4.48p` |
| CAN Driver | TWAI |
| CAN Speed | 500 kbps (HS-CAN) |

> **Note:** The Pro build target patches onto wican-fw v4.48p (the latest Pro release), giving it all of MeatPi's latest fixes including improved AutoPID, WireGuard, and CAN filter support. All openrs-fw features (CAN read, CAN write, REST API, OPENRS? probe) are verified working. Drive mode control and boot apply confirmed on real hardware. ESC write is under investigation ([#125](https://github.com/klexical/openRS_/issues/125)).

---

## Build Instructions

A single script handles everything — ESP-IDF installation, cloning wican-fw, applying openrs-fw patches, and packaging the release binaries.

### One-command build

```bash
# Build for WiCAN USB-C3 (default):
cd "openRS_/firmware"
./build.sh

# Build for WiCAN Pro:
./build.sh --target pro
```

The `--target` flag selects the device profile:

| Target | Device | SoC | Upstream tag | Output binary |
|--------|--------|-----|-------------|---------------|
| `usb` (default) | WiCAN USB-C3 | ESP32-C3 | `v4.20u_beta-01` | `openrs-fw-usb_v1.61.bin` |
| `pro` | WiCAN Pro | ESP32-S3 | `v4.48p` | `openrs-fw-pro_v1.2.bin` |

The script will:
1. Install ESP-IDF v5.2.3 to `firmware/.build/esp-idf` if not already present (~5–15 min, one-time)
2. Clone `meatpiHQ/wican-fw` at the target's pinned tag into `firmware/.build/<target>/wican-fw/`
3. Copy the shared `focusrs` component into the wican-fw components directory
4. Apply target-specific source patches (SSID branding, CAN RX hook, REST endpoint, OPENRS? probe, AT+FRS command channel)
5. Build for the target SoC
6. Copy all flash-ready `.bin` files to `firmware/release/`

### Output

```
firmware/release/
  bootloader_usb.bin          ← flash at 0x0      (USB build)
  partition-table_usb.bin     ← flash at 0x8000
  ota_data_initial_usb.bin    ← flash at 0xd000
  openrs-fw-usb_v1.61.bin     ← flash at 0x10000

  bootloader_pro.bin          ← flash at 0x0      (Pro build)
  partition-table_pro.bin     ← flash at 0x8000
  ota_data_initial_pro.bin    ← flash at 0xd000
  openrs-fw-pro_v1.2.bin      ← flash at 0x10000
```

### Partition layout

`build.sh` keeps the sdkconfig that comes with wican-fw (it skips `set-target`), so the image uses wican-fw's own partition table, not `patches/partitions_openrs_*.csv`. Both targets have two OTA slots, so the web page's Firmware Update works on both. Read from the released `partition-table_*.bin` (USB v1.61, PRO v1.2) and the USB v1.62-rc.1 / PRO v1.3-rc.1 CI build logs:

| Partition | USB-C3 (4MB) | Pro (16MB) |
|-----------|--------------|------------|
| `nvs` | 0x9000, 16K | 0x9000, 16K |
| `otadata` | 0xd000, 8K | 0xd000, 8K |
| `phy_init` | 0xf000, 4K | 0xf000, 4K |
| `ota_0` | 0x10000, 1740K | 0x10000, 5048K |
| `ota_1` | 0x1d0000, 1740K | 0x500000, 5048K |
| `storage` | 0x383000, 300K (SPIFFS) | 0x9ee000, 6M (FAT) |

On an adapter that already has this layout (openrs-fw USB v1.61 / PRO v1.2 or later), a cable flash at the four offsets above writes nothing over `nvs` or `storage`, where the settings are kept. That the settings, Wi-Fi password and Bluetooth PIN survive such a flash is unconfirmed on hardware. An "erase flash" wipes them.

### Building both targets

```bash
./build.sh --target usb
./build.sh --target pro
```

Each target has its own build directory (`firmware/.build/usb/`, `firmware/.build/pro/`) so they don't interfere. ESP-IDF is shared.

### Re-running the build

The script is safe to re-run. It skips steps that are already complete (ESP-IDF install, wican-fw clone). To force a clean rebuild for a specific target:

```bash
rm -rf firmware/.build/usb   # or firmware/.build/pro
./build.sh --target usb
```

### If ESP-IDF is already installed

Set `IDF_PATH` to skip the install step:

```bash
IDF_PATH=~/your/esp-idf/path ./firmware/build.sh
```

---

## Before you use car commands

Every adapter ships with the same published Wi-Fi password and Bluetooth PIN, so anyone in range could join its link and send commands to the car. From USB v1.62 / PRO v1.3 (not yet released; source on staging, see the [firmware changelog](CHANGELOG.md)), the adapter refuses drive-mode, ESC and start-stop kill commands until both are changed:

1. Open the adapter's settings page.
2. Change the Wi-Fi (access point) password from the default.
3. Change the Bluetooth PIN from the default to a number of 4 to 6 digits (6 recommended).
4. Save.

Keep the PIN to at least 4 digits and the Wi-Fi password to at least 8 characters: a shorter one makes the adapter reset its whole configuration at the next start, which restores the defaults and locks the commands again. A factory reset restores the defaults and locks the commands again. Reading data, the launch-control flag, the sleep voltage and the state query work either way. While locked, REST replies `{"ok":false,"locked":true}` and AT+FRS replies `+FRS:LOCKED`; the app shows a message asking for the change in builds that include [#640](https://github.com/klexical/openRS_/issues/640) (not in stable v2.2.6).

---

## REST API

All endpoints inherit from wican-fw and extend it. Example responses below are illustrative — actual values will reflect your device's live state:

### `GET /status`
```json
{
  "version": "openrs-fw USB v1.61",
  "connected": true,
  "can_bitrate": 500000,
  "battery_mv": 13420,
  "drive_mode": 1,
  "ble_connected": false,
  "uptime_s": 3600
}
```

### `GET /api/frs`
```json
{
  "driveMode": 0,
  "bootMode": 0,
  "escMode": 0,
  "bootEsc": 0,
  "lcEnabled": false,
  "assKill": false,
  "battMv": 12000,
  "sleepMv": 12200
}
```

### `POST /api/frs`

All POST requests require `"token": "openrs"` for basic access control.

```json
{ "token": "openrs", "driveMode": 1 }      // 0=Normal, 1=Sport, 2=Drift, 3=Track
{ "token": "openrs", "escMode": 0 }         // 0=On, 1=Sport, 2=Off
{ "token": "openrs", "enableLC": true }     // Launch Control
{ "token": "openrs", "killASS": true }      // Auto Start/Stop kill (from v1.62 / v1.3: saves the setting, no press)
{ "token": "openrs", "sleepVoltage": 12200 } // Battery sleep threshold (mV)
```

From USB v1.62 / PRO v1.3, a `driveMode`, `escMode` or `killASS` request is answered `{"ok":false,"locked":true}` while the Wi-Fi password or Bluetooth PIN is still the default (see [Before you use car commands](#before-you-use-car-commands)). From the same version `GET /api/frs` no longer reports `bootMode` or `bootEsc`.

### `GET /pids`
Returns current vehicle PID values (same format as Nutron RSdash).

---

## BLE GATT Service

The MeatPi USB adapter uses service `FEE0`. The Pro uses `FFF0`. Stable Android v2.2.6 expects a different service and should use Wi-Fi. See the [hardware setup guide](../android/docs/hardware-setup.md#which-connection-to-use) for pairing and the configurations verified on a car.

### AT+FRS Command Channel (BLE + TCP + WebSocket)

The `AT+FRS` command protocol provides a second entry point for firmware commands (drive mode, ESC, LC, ASS, sleep voltage) alongside the REST `/api/frs` endpoint. Commands are intercepted in `slcan_parse_str()` before the SLCAN parser, so they work over **any** transport — BLE GATT, TCP, or WebSocket.

**Set command:** `AT+FRS=key,value\r`

| Key | Value | Equivalent REST | Handler |
|-----|-------|-----------------|---------|
| `driveMode` | `0`-`3` (Normal/Sport/Drift/Track) | `POST /api/frs {"driveMode":N}` | `frs_set_drive_mode()` |
| `escMode` | `0`-`2` (On/Sport/Off) | `POST /api/frs {"escMode":N}` | `frs_set_esc()` |
| `enableLC` | `true`/`false`/`1`/`0` | `POST /api/frs {"enableLC":bool}` | `frs_set_lc()` |
| `killASS` | `true`/`false`/`1`/`0` | `POST /api/frs {"killASS":bool}` | `frs_set_ass_kill()` |
| `sleepVoltage` | `10000`-`15000` (millivolts) | `POST /api/frs {"sleepVoltage":N}` | `frs_set_sleep_threshold()` |

**Query command:** `AT+FRS?\r`

**Responses (firmware → app):**

| Response | Meaning |
|----------|---------|
| `+FRS:OK\r` | Command accepted |
| `+FRS:BUSY\r` | Drive mode change already in progress |
| `+FRS:LOCKED\r` | From USB v1.62 / PRO v1.3: `driveMode`, `escMode` or `killASS` refused because the Wi-Fi password or Bluetooth PIN is still the default |
| `+FRS:ERROR,message\r` | Invalid syntax, value, or unknown key |
| `+FRS:driveMode=N,escMode=N,lcEnabled=bool,assKill=bool,battMv=N,sleepMv=N\r` | State query response |

**Examples:**
```
→  AT+FRS=driveMode,1\r          ←  +FRS:OK\r
→  AT+FRS=escMode,2\r            ←  +FRS:OK\r
→  AT+FRS=driveMode,1\r          ←  +FRS:BUSY\r         (change in progress)
→  AT+FRS?\r                     ←  +FRS:driveMode=1,escMode=0,lcEnabled=false,assKill=false,battMv=12600,sleepMv=12200\r
→  AT+FRS=driveMode,9\r          ←  +FRS:ERROR,invalid mode\r
```

> **Note:** No authentication token is required for AT+FRS commands (unlike the REST endpoint which requires `{"token":"openrs"}`). BLE pairing provides the access control layer, but the default PIN is the same on every adapter. From USB v1.62 / PRO v1.3, car commands stay locked until the PIN and the Wi-Fi password are changed (see [Before you use car commands](#before-you-use-car-commands)).

---

## Drive Mode CAN Frames

### Reading current mode (HS-CAN, passive)
| CAN ID | Byte | Bits | Value mapping |
|--------|------|------|---------------|
| `0x1B0` | B6 | upper nibble | 0=Normal, 1=Sport/Track (ambiguous), 2=Drift |
| `0x420` | B6+B7 | B6: mode group, B7 bit 0: detail | B6=0x10 Normal, 0x11 Sport/Track, 0x12 Drift; B7 bit0: 0=Sport, 1=Track |

### Writing mode (button simulation on 0x305)
| Action | CAN ID | Byte | Bit | Notes |
|--------|--------|------|-----|-------|
| Button press | `0x305` | B4 (data[4]) | bit 2 | Set `\|= 0x04`, inject at 100 Hz for 300ms |
| Button release | `0x305` | B4 (data[4]) | bit 2 | Car's own next frame clears the bit |
| GUI detection | `0x305` | B4 (data[4]) | bit 4 | `0x10` = mode selector GUI visible on cluster |

Confirmed via SLCAN diagnostic 2026-03-21: bit 2 (`0x04`) is the button input, bit 4 (`0x10`) is the BCM GUI indicator. Template captured from live CAN bus at runtime. Each press cycles N→S→T→D→N. Firmware detects GUI-open state and skips activation press when already visible.

### ESC button simulation (0x260)
| Action | CAN ID | Byte | Bit | Notes |
|--------|--------|------|-----|-------|
| ESC Off button | `0x260` | B6 (data[5]) | bit 4 | Set `\|= 0x10`, same 3-frame pattern |
| ASS button | `0x260` | B1 (data[0]) | bit 0 | Set `\|= 0x01`, same 3-frame pattern |

ESC cycles On→Sport→Off→On (3 states). ASS is a toggle: the same press turns start-stop off or on. From USB v1.62 / PRO v1.3 the firmware does not press it ([#642](https://github.com/klexical/openRS_/issues/642)).

---

## NVS (Non-Volatile Storage) Keys

| Key | Type | Description |
|-----|------|-------------|
| `rs_bootmode` | uint8 | Up to USB v1.61 / PRO v1.2: persisted drive mode, set on next boot (0=Normal, 1=Sport, 2=Drift, 3=Track). From USB v1.62 / PRO v1.3: not written, and erased at start-up ([#628](https://github.com/klexical/openRS_/issues/628)) |
| `rs_esc` | uint8 | Up to USB v1.61 / PRO v1.2: ESC state. From USB v1.62 / PRO v1.3: not written, and erased at start-up ([#628](https://github.com/klexical/openRS_/issues/628)) |
| `rs_lc` | bool | Launch control enabled |
| `rs_ass_kill` | bool | Auto S/S kill enabled |
| `sleep_thresh_mv` | uint16 | Battery sleep threshold in millivolts |

---

## Directory Structure

```
firmware/
├── README.md                          ← this file
├── CHANGELOG.md                       ← firmware changelog
├── build.sh                           ← build script (--target usb|pro)
├── components/
│   ├── focusrs/                       ← Focus RS CAN module (shared, device-agnostic)
│   │   ├── CMakeLists.txt
│   │   ├── focusrs.h
│   │   ├── focusrs.c                  ← drive mode read/write, ESC, LC, ASS
│   │   ├── focusrs_nvs.c             ← NVS persistence
│   │   ├── focusrs_nvs.h
│   │   ├── focusrs_uds.c             ← UDS ABS probe
│   │   └── focusrs_uds.h
│   └── ble_transport/                 ← header-only placeholder for a future BLE GATT transport (not built in v1.x)
│       ├── CMakeLists.txt
│       └── ble_transport.h
├── patches/
│   ├── apply_patches.py               ← patch script (--target usb|pro)
│   ├── profiles/
│   │   ├── __init__.py
│   │   ├── usb.py                     ← USB-C3 profile (anchors, config)
│   │   └── pro.py                     ← Pro profile (anchors, config)
│   ├── sdkconfig.defaults.usb         ← ESP32-C3 build config
│   ├── sdkconfig.defaults.pro         ← ESP32-S3 build config
│   ├── partitions_openrs_usb.csv      ← not used by the build today (see Partition layout)
│   └── partitions_openrs_pro.csv      ← not used by the build today (see Partition layout)
├── release/                           ← flash-ready binaries
│   ├── openrs-fw-usb_v1.61.bin      ← current (USB v1.61)
│   ├── openrs-fw-pro_v1.2.bin       ← current (PRO v1.2)
│   ├── openrs-fw-pro_v1.1.bin       ← not a release build: reports "PRO v1.2" and differs from the fw-pro-v1.1 release asset; do not flash
│   ├── openrs-fw-pro_v140.bin       ← not a release build: reports "v1.4", matches no release; do not flash
│   ├── bootloader_usb.bin / bootloader_pro.bin
│   ├── partition-table_usb.bin / partition-table_pro.bin
│   ├── ota_data_initial_usb.bin / ota_data_initial_pro.bin
│   └── BUILD_MANIFEST_usb.json / BUILD_MANIFEST_pro.json
└── stock/                             ← stock wican-fw binaries (reference)
```

---

## Roadmap

For the full project roadmap (app + firmware), see the [root README](../README.md#development-and-direction).

### Next — ESC Fix and Polish

- **ESC write fix** ([#125](https://github.com/klexical/openRS_/issues/125)) — app commands reach the firmware but the ABS module does not respond. Requires investigation of 0x260 injection timing and byte offsets.
- **BLE stability improvements** — test coexistence under sustained high-throughput CAN + BLE + WiFi load
- **Drive mode boot-apply edge cases** — test cold start, warm restart, and rapid mode switching scenarios

### fw-v2.x — Expanded Capability

- **Dual-CAN (MS-CAN)** — add MS-CAN at 125 kbps alongside HS-CAN at 500 kbps (if WiCAN Pro hardware supports dual TWAI)
- **On-device data logging** — log CAN frames to onboard flash/SD for post-session retrieval without a connected phone
- **GPS passthrough** — for MeatPi Pro, relay the position of a USB GPS accessory to the Android app over the existing WebSocket/TCP channel

---

## Contributing

openrs-fw is part of the openRS_ project. Issues and PRs welcome at:
`https://github.com/klexical/openRS_`

CAN frame data was validated on a 2018 Focus RS Mk3. If you have captured frames from a different model year, please open an issue with your data.

---

## License

Based on `meatpiHQ/wican-fw` (MIT License). openrs-fw additions are also MIT.
