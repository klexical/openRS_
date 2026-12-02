#pragma once

#include <stdint.h>
#include <stdbool.h>

#ifdef __cplusplus
extern "C" {
#endif

// ── Firmware version (returned to Android app via OPENRS? probe) ───────────
// Actual value is patched per-target by apply_patches.py.
// USB → "USB v1.63-rc.1"   PRO → "PRO v1.4-rc.1"
#define OPENRS_FW_VERSION   "USB v1.63-rc.1"

// ── Drive mode values ──────────────────────────────────────────
// Confirmed from live CAN log (0x1B0 byte6 upper nibble, DBC VAL_ 432):
//   0=Normal  1=Sport  2=Drift  3=Track  (Focus RS specific — Track=3 not in base DBC)
#define FRS_MODE_NORMAL  0
#define FRS_MODE_SPORT   1
#define FRS_MODE_DRIFT   2
#define FRS_MODE_TRACK   3

// ── ESC values ─────────────────────────────────────────────────
#define FRS_ESC_ON       0
#define FRS_ESC_SPORT    1
#define FRS_ESC_OFF      2

// ── CAN IDs ────────────────────────────────────────────────────
// HS-CAN (OBD pins 6/14 @ 500kbps)
//
// 0x1B0: drive mode STATUS frame (read-only).
//   Byte 6 upper nibble = mode (0=Normal 1=Sport 2=Drift 3=Track).
//   Byte 4 == 0x00 → steady-state status.
#define FRS_CAN_ID_AWD_MSG          0x1B0
// 0x1C0: ESC mode status (MSB-first bits 10–11, byte1 bits 5–4).
#define FRS_CAN_ID_ESC_ABS          0x1C0
// 0x305: drive mode BUTTON input frame.
//   Byte 4 bit 2 = button pressed. Re-confirmed via SLCAN diagnostic 2026-03-21:
//   physical press sets byte4 from 0x08 to 0x0C/0x0F (bit 2 = 0x04).
//   Bit 4 (0x10) is a BCM status indicator for the mode selector GUI, not the button.
#define FRS_CAN_ID_DRIVE_MODE_BTN   0x305
// 0x260: body control frame — ESC button + Auto Start/Stop button.
//   ESC Off button: byte 6 bit 4 (data[5] |= 0x10).
//   ASS button:     byte 1 bit 0 (data[0] |= 0x01).
#define FRS_CAN_ID_BODY_CTRL        0x260
// 0x2D8: start-stop state (read-only, #642). Byte 0 bit 7 flips once per start-stop button press (one car, stationary, 10 of
//   10 presses). Set = the button's light is on (the owner's car check), and Ford's Focus owner's manual: "If you have
//   switched the system off, the switch will be illuminated" (the general Focus manual, not the RS supplement).
//   So set = start-stop switched OFF. Not checked on a car where start-stop actually runs (the owner's tune removes it).
#define FRS_CAN_ID_SS_STATE         0x2D8
#define FRS_SS_OFF_BYTE             0
#define FRS_SS_OFF_BIT              0x80
// 0x090: PCM RPM (read-only): ((byte 4 & 0x0F) << 8 | byte 5) × 2 rpm (the app's decoder, CLAUDE.md's CAN table). The
//   start-stop drive watch reads it: a drive starts when the engine runs after 0x090 was silent (ignition off).
#define FRS_CAN_ID_ENGINE_RPM       0x090

// ── Button simulation parameters ───────────────────────────────
// Drive mode button (0x305): byte index 4, bit 2
#define FRS_DM_BTN_BYTE     4
#define FRS_DM_BTN_BIT      0x04

// ESC Off button (0x260): byte index 5, bit 4
#define FRS_ESC_BTN_BYTE    5
#define FRS_ESC_BTN_BIT     0x10

// Auto Start/Stop button (0x260): byte index 0, bit 0
#define FRS_ASS_BTN_BYTE    0
#define FRS_ASS_BTN_BIT     0x01

// Button press frames go out every 10 ms (drive mode, ESC).
#define FRS_BUTTON_TX_INTERVAL_MS   10

// Drive mode press (#694): locked to the car's own 0x305 frames. The car's module keeps sending "not pressed" about
// every 87 ms (one car, captured); a press sent as a free-running 300 ms burst had 3 or 4 of those frames land inside
// it, and about 1 press in 9 moved the mode menu two steps. A press now starts on a real frame, which is answered at
// once with a pressed copy, is held with a pressed frame every 10 ms through FRS_DM_PRESS_REAL_FRAMES real frames
// (each answered the same way), and ends FRS_DM_PRESS_TAIL_MS after the last of them, so the next real frame is the
// release. Two frames is about 175 ms, a human tap. Not checked in a car yet (#694).
#define FRS_DM_PRESS_REAL_FRAMES    2     // real 0x305 frames a press is held through
#define FRS_DM_PRESS_TAIL_MS        50    // pressed frames go on this long after the last held real frame
#define FRS_DM_PRESS_SYNC_WAIT_MS   500   // no real 0x305 frame in this time: the press is not sent
#define FRS_DM_PRESS_MAX_MS         400   // real frames stopped mid-press: the press ends here

// Hybrid scroll-then-wait drive mode controller.
// Sends the calculated number of scroll presses (open-loop), then waits for the car to apply the highlighted mode
// before checking CAN: no HS-CAN signal shows the open menu or the highlighted mode (#694), and the car applies it
// about 2.5 s after the last press (one car, captured). The older closed loop pressed again during that wait and
// overshot.
//
// Focus RS mode selector behaviour (owner's manual):
//   1. First press → mode list appears, current mode highlighted
//   2. Each press → highlight scrolls forward (N→S→T→D→N)
//   3. Wait (or press OK) → highlighted mode is SET, CAN updates
// The first press only opens the list in every mode, Track included (#694): there is no "menu already open" signal.
// 0x305 byte 4 mask 0x10, once read as one, is set while the car is in Track.
#define FRS_DM_SCROLL_DELAY_MS      500   // delay between scroll presses
#define FRS_DM_ACTIVATION_DELAY_MS  500   // delay after activation press
#define FRS_DM_CONFIRM_WAIT_MS      6000  // wait for auto-confirm after scrolling
#define FRS_DM_CONFIRM_POLL_MS      50    // poll interval during confirm wait
#define FRS_DM_MAX_ATTEMPTS         2     // one retry, after a wrong mode or no change (a full circle reads as none)

// ESC / ASS injection rate — must outpace BCM's 40 Hz broadcast on 0x260.
// 10 ms intervals = 100 Hz → ABS module sees the pressed bit in >50% of frames.
#define FRS_ESC_BTN_TX_INTERVAL_MS  10
#define FRS_ESC_SHORT_PRESS_MS      300
#define FRS_ESC_LONG_PRESS_MS       5000
#define FRS_ESC_PRESS_GAP_MS        1000   // between the two presses of Off → Sport
#define FRS_ESC_CONFIRM_WAIT_MS     3000   // after the presses: a 0x1C0 frame must report the target (#125)

// Drive mode press states (frs_state_t.dm_press)
#define FRS_DM_PRESS_IDLE      0
#define FRS_DM_PRESS_ARMED     1   // waiting for a real 0x305 frame to start on
#define FRS_DM_PRESS_HELD      2   // pressed frames going out
#define FRS_DM_PRESS_RELEASED  3   // a real frame past the held count arrived: the car has seen the release

// Start-stop (#642, owner decisions): a press goes out only when a 0x2D8 frame received after the request reads the
// other state; the press is the ESC short press's length on 0x260. No second press, ever.
#define FRS_SS_FRESH_WAIT_MS        1000   // a request needs a 0x2D8 frame within this, or nothing is pressed
#define FRS_SS_CONFIRM_WAIT_MS      1000   // after the press, 0x2D8 must show the bit flipped and held
#define FRS_SS_CONFIRM_FRAMES       2      // readings in a row that must show the asked state (a double count flips back)
// Saved start-stop choice (#642, owner: the app's choice persists). NVS key rs_ass_kill keeps its old meaning for 1.
#define FRS_SS_CHOICE_NONE          0      // nothing saved: the adapter never presses by itself
#define FRS_SS_CHOICE_OFF           1      // keep start-stop off (older firmware's killASS = 1)
#define FRS_SS_CHOICE_ON            2      // keep start-stop on
// Drive watch: once per drive, the saved choice is applied by the read-then-press rule. A drive starts when 0x090 shows
// the engine running for FRS_SS_RUN_MS after the adapter started or after 0x090 was silent for FRS_SS_OFF_GAP_MS (the
// PCM keeps sending 0x090 during an auto-stop, so a restart at a light is not a new drive). A console press mid-drive
// is left alone until the next drive (owner).
#define FRS_SS_DRIVE_POLL_MS        200
#define FRS_SS_RUN_RPM              400    // engine running: above cranking speed
#define FRS_SS_RUN_MS               2000   // running this long before the press (not during the start)
#define FRS_SS_OFF_GAP_MS           10000  // 0x090 silent this long = ignition off: the next run is a new drive
// Last start-stop outcome (frs_state_t.ss_result, AT+FRS? / GET /api/frs "ssResult")
#define FRS_SS_RESULT_NONE          0      // nothing asked since start-up
#define FRS_SS_RESULT_DONE          1      // pressed once, and 0x2D8 flipped to the asked state
#define FRS_SS_RESULT_ALREADY       2      // 0x2D8 already read the asked state: nothing pressed
#define FRS_SS_RESULT_UNKNOWN       3      // no fresh 0x2D8 frame: nothing pressed
#define FRS_SS_RESULT_FAILED        4      // no 0x260 template, the press couldn't be sent, or 0x2D8 didn't flip

// CAN TX — abort a button sequence after this many consecutive failures.
#define FRS_TX_MAX_CONSECUTIVE_ERR  5

// ── UDS diagnostic addresses ──────────────────────────────────
#define FRS_UDS_ABS_TX   0x760    // ABS/AdvanceTrac module request
#define FRS_UDS_ABS_RX   0x768    // ABS/AdvanceTrac module response

// ── State struct ───────────────────────────────────────────────
typedef struct {
    uint8_t  drive_mode;          // Current drive mode from CAN (FRS_MODE_*)
    uint8_t  mode_420_detail;     // 0x420 byte7 — bit0 disambiguates Sport(0)/Track(1)
    uint8_t  esc_mode;            // Current ESC mode from CAN (FRS_ESC_*)
    uint32_t esc_frames;          // 0x1C0 frames reporting a mode (0/1/2) — confirmation needs one after the presses
    bool     lc_enabled;          // Launch control
    bool     ass_kill;            // Auto Start/Stop kill
    uint32_t battery_mv;          // 12V battery in millivolts
    uint32_t sleep_threshold_mv;  // Sleep below this voltage (default 12200)
    // Template frames captured from live CAN bus at runtime
    uint8_t  frame_305_template[8];   // 0x305 drive mode button
    bool     frame_305_valid;
    // Drive mode press in progress (#694): FRS_DM_PRESS_* state, real 0x305 frames held through, ms since the last one
    uint8_t  dm_press;
    uint8_t  dm_press_frames;
    uint16_t dm_press_since_ms;
    uint8_t  frame_260_template[8];   // 0x260 body control (ESC + ASS)
    bool     frame_260_valid;
    // CAN bus health
    uint8_t  can_tx_errors;       // Consecutive TX failures (reset on success)
    bool     can_bus_off;         // TWAI controller in bus-off state
    // Start-stop (#642): 0x2D8 byte 0 bit 7; unknown until the first 0x2D8 frame (ss_frames == 0)
    bool     ss_off;              // last 0x2D8 read: start-stop switched off (button lit)
    uint32_t ss_frames;           // 0x2D8 frames received — a request needs one after it, the confirmation one after the press
    uint8_t  ss_result;           // FRS_SS_RESULT_* of the last request or drive-start apply
    uint8_t  ss_choice;           // FRS_SS_CHOICE_*: saved in NVS, applied once per drive
    uint16_t rpm;                 // last 0x090 RPM
    uint32_t rpm_frames;          // 0x090 frames received (the drive watch counts silence by it)
} frs_state_t;

// ── CAN TX callback (set once from main after CAN is initialised) ─────────
// Signature: (can_id, data, dlc, timeout_ms) → 0 on success
typedef int (*frs_can_tx_fn_t)(uint32_t can_id, const uint8_t *data, uint8_t dlc, uint32_t timeout_ms);
void              frs_set_can_tx_fn(frs_can_tx_fn_t fn);

// Link lock (#640, owner decision): returns true while the adapter's Wi-Fi password or Bluetooth PIN is still a
// factory default. Registered by the patched config server. Until one is registered, commands count as locked.
typedef bool (*frs_link_defaults_fn_t)(void);
void              frs_set_link_defaults_fn(frs_link_defaults_fn_t fn);
// True when car commands (drive mode, ESC, start-stop kill) are refused: a link default is in place or unknown.
bool              frs_car_commands_locked(void);
frs_can_tx_fn_t   frs_get_can_tx(void);

// ── Public API ────────────────────────────────────────────────
void     frs_init(void);
void     frs_parse_can_frame(uint32_t can_id, const uint8_t *data, uint8_t dlc);
bool     frs_set_drive_mode(uint8_t mode);   // on request only, never saved (#628); false = busy / locked (#640)
bool     frs_set_esc(uint8_t esc_mode);      // queues the presses, never saved (#628); false = busy / invalid / locked
void     frs_set_lc(bool enabled);
void     frs_set_ass_kill(bool enabled);     // older API: true saves "keep off", false clears the saved choice;
                                             // presses nothing itself (#642); refused while locked (#640)
bool     frs_set_start_stop(bool on);        // saves the choice and queues a read-then-press (#642); false = busy /
                                             // locked (nothing saved then)
void     frs_ss_drive_tick(void);            // one poll of the drive watch (its task calls it every FRS_SS_DRIVE_POLL_MS)
void     frs_set_sleep_threshold(float volts);
void     frs_boot_apply(void);         // Start-up: no drive mode / ESC (#628, #643); starts the start-stop drive watch (#642)
frs_state_t  frs_get_state_copy(void);  // Thread-safe snapshot
frs_state_t *frs_get_state(void);      // DEPRECATED: not thread-safe on dual-core

// ── BLE command channel (AT+FRS) ────────────────────────────
// Parses commands received via SLCAN transport (BLE, TCP, or WebSocket).
// Same handlers as REST /api/frs — second entry point for the same logic.
// cmd: null-terminated string after "AT+FRS" prefix (e.g., "?" or "=driveMode,1")
// Returns length of response written to resp_buf.
int frs_handle_at_command(const char *cmd, char *resp_buf, int resp_buf_size);

// ── UDS diagnostic API ──────────────────────────────────────
void frs_uds_init(void);
void frs_uds_handle_response(uint32_t can_id, const uint8_t *data, uint8_t dlc);


#ifdef __cplusplus
}
#endif
