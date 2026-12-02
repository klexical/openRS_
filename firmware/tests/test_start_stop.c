// Host test (#642, owner decisions): start-stop is read from CAN 0x2D8 (byte 0 bit 7 set = switched off, button lit)
// before any press. A request presses the 0x260 start-stop button once, only when a 0x2D8 frame received after the
// request reads the other state; it needs two 0x2D8 frames in a row after the press showing the flip, and never
// presses twice. No fresh reading = nothing pressed. The start-up kill does the same, once, when the setting is on. Runs the real
// focusrs.c against host stubs (tests/stubs); time is a fake clock advanced by vTaskDelay, and a simulated car sends
// 0x2D8 every 150 ms and flips it 100 ms after a press begins. Nothing is built for or flashed to an adapter.
// Run: firmware/tests/run.sh
#include <stdio.h>
#include <string.h>
#include "focusrs.h"
#include "freertos/task.h"

static int failures = 0;
#define CHECK(cond, msg) do { if (!(cond)) { printf("FAIL: %s\n", msg); failures++; } else printf("ok   %s\n", msg); } while (0)
static bool locked;
static bool link_defaults(void) { return locked; }

// ── Simulated car ───────────────────────────────────────────────────────────
static uint32_t now_ms, next_2d8, flip_at, flip_back_at;
static bool car_off;          // the car's start-stop: true = switched off
static bool feed_on;          // the car is sending 0x2D8
static bool car_responds;     // a press flips the state
static bool car_doubles;      // the car counts the press twice: the bit flips, then flips back 300 ms later
static uint32_t last_ass_tx;  // time of the last 0x260 frame carrying the start-stop bit
static int presses, ass_frames, tx_total;

static void deliver_2d8(void) { uint8_t d[8] = {0x04, 0, 0, 0, 0, 0, 0, 0}; if (car_off) d[0] |= 0x80; frs_parse_can_frame(FRS_CAN_ID_SS_STATE, d, 8); }
void host_task_delay(TickType_t ticks) {
    uint32_t end = now_ms + ticks;
    while (now_ms < end) {
        now_ms++;
        if (flip_at && now_ms >= flip_at) { car_off = !car_off; flip_at = 0; if (car_doubles) flip_back_at = now_ms + 300; }
        if (flip_back_at && now_ms >= flip_back_at) { car_off = !car_off; flip_back_at = 0; }
        if (feed_on && now_ms >= next_2d8) { deliver_2d8(); next_2d8 = now_ms + 150; }
    }
}
static int tx(uint32_t id, const uint8_t *d, uint8_t n, uint32_t t) {
    (void)n; (void)t; tx_total++;
    if (id == FRS_CAN_ID_BODY_CTRL && (d[FRS_ASS_BTN_BYTE] & FRS_ASS_BTN_BIT)) {
        if (ass_frames == 0 || now_ms - last_ass_tx > 100) { presses++; if (car_responds) flip_at = now_ms + 100; }
        ass_frames++; last_ass_tx = now_ms;
    }
    return 0;
}
static TaskFunction_t pending_fn; static void *pending_arg;
BaseType_t host_task_create(TaskFunction_t fn, const char *name, uint32_t stack, void *arg, int prio, TaskHandle_t *h) {
    (void)name; (void)stack; (void)prio; (void)h; pending_fn = fn; pending_arg = arg; return pdPASS;
}
static void run_pending(void) { TaskFunction_t fn = pending_fn; pending_fn = NULL; if (fn) fn(pending_arg); }

// ── NVS / UDS stubs ─────────────────────────────────────────────────────────
static bool kill_setting;
void frs_nvs_load(frs_state_t *s) { s->ass_kill = kill_setting; }
void frs_nvs_erase_restore_keys(void) {}
void frs_nvs_save_lc(bool e) { (void)e; }
void frs_nvs_save_ass_kill(bool e) { kill_setting = e; }
void frs_nvs_save_sleep_threshold(uint16_t mv) { (void)mv; }
void frs_uds_init(void) {}
void frs_uds_handle_response(uint32_t id, const uint8_t *d, uint8_t n) { (void)id; (void)d; (void)n; }

/** A fresh scene: templates captured, the car in [off], sending 0x2D8 when [feed], answering a press when [responds]. */
static void scene(bool off, bool feed, bool responds) {
    static int inited = 0;
    if (!inited) { frs_init(); frs_set_can_tx_fn(tx); frs_set_link_defaults_fn(link_defaults); inited = 1; }
    locked = false; car_off = off; feed_on = feed; car_responds = responds; flip_at = 0; flip_back_at = 0; car_doubles = false;
    presses = ass_frames = tx_total = 0; last_ass_tx = 0; pending_fn = NULL;
    uint8_t body[8] = {0}; frs_parse_can_frame(FRS_CAN_ID_BODY_CTRL, body, 8);   // 0x260 template
    uint8_t dm[8] = {0};   frs_parse_can_frame(FRS_CAN_ID_DRIVE_MODE_BTN, dm, 8); // 0x305 template
    next_2d8 = now_ms + 1;
    host_task_delay(500);   // a few 0x2D8 frames before the request, when the car is sending
}

static uint8_t request(bool on) {
    if (!frs_set_start_stop(on)) return 0xFF;
    run_pending();
    return frs_get_state_copy().ss_result;
}

int main(void) {
    // 1. Asked off while on: one press, the flip confirms it
    scene(false, true, true);
    CHECK(request(false) == FRS_SS_RESULT_DONE, "on -> asked off: DONE");
    CHECK(presses == 1 && ass_frames == FRS_ESC_SHORT_PRESS_MS / FRS_ESC_BTN_TX_INTERVAL_MS, "on -> asked off: exactly one press");
    CHECK(car_off && frs_get_state_copy().ss_off, "on -> asked off: the car and the reading are off");

    // 2. Asked on while off: one press back
    CHECK(request(true) == FRS_SS_RESULT_DONE && presses == 2 && !car_off, "off -> asked on: DONE with one more press");

    // 3. Already in the asked state: nothing pressed
    scene(true, true, true);
    CHECK(request(false) == FRS_SS_RESULT_ALREADY && presses == 0 && tx_total == 0, "already off: ALREADY, no frame sent");

    // 4. No 0x2D8 frame at all: nothing pressed
    scene(false, false, true);
    CHECK(request(false) == FRS_SS_RESULT_UNKNOWN && tx_total == 0, "no 0x2D8: UNKNOWN, no frame sent");

    // 5. A stale reading: 0x2D8 stopped before the request; frames from before it don't count
    scene(false, true, true);
    feed_on = false;
    CHECK(request(false) == FRS_SS_RESULT_UNKNOWN && tx_total == 0, "0x2D8 stopped before the request: UNKNOWN, no frame sent");

    // 6. The press goes out but the car doesn't flip: FAILED after one press, never a second
    scene(false, true, false);
    CHECK(request(false) == FRS_SS_RESULT_FAILED, "no flip after the press: FAILED");
    CHECK(presses == 1, "no flip after the press: one press only, no retry");

    // 6b. The car counts the press twice: the bit flips and flips back. One matching frame is not enough: FAILED
    scene(false, true, true);
    car_doubles = true;
    CHECK(request(false) == FRS_SS_RESULT_FAILED, "flip that does not hold: FAILED");
    CHECK(presses == 1 && !car_off, "flip that does not hold: one press only, car back where it was");

    // 7. Locked links (#640): refused, nothing sent, over the API and AT+FRS
    scene(false, true, true);
    locked = true;
    char resp[160];
    CHECK(!frs_set_start_stop(false) && pending_fn == NULL && tx_total == 0, "locked: refused, nothing sent");
    frs_handle_at_command("=startStop,off", resp, sizeof resp);
    CHECK(strncmp(resp, "+FRS:LOCKED", 11) == 0 && tx_total == 0, "AT+FRS=startStop,off while locked: LOCKED");
    locked = false;

    // 8. One 0x260 sequence at a time: start-stop while ESC is queued and ESC while start-stop is queued are BUSY
    scene(false, true, true);
    CHECK(frs_set_esc(FRS_ESC_SPORT), "ESC request queued");
    TaskFunction_t esc_fn = pending_fn; void *esc_arg = pending_arg; pending_fn = NULL;
    CHECK(!frs_set_start_stop(false) && pending_fn == NULL, "start-stop while ESC runs: BUSY");
    esc_fn(esc_arg);
    CHECK(frs_set_start_stop(false), "start-stop queued after ESC finished");
    TaskFunction_t ss_fn = pending_fn; void *ss_arg = pending_arg; pending_fn = NULL;
    CHECK(!frs_set_esc(FRS_ESC_SPORT) && pending_fn == NULL, "ESC while start-stop runs: BUSY");
    ss_fn(ss_arg);

    // 9. AT+FRS: accepted, invalid value, and the state query
    scene(false, true, true);
    frs_handle_at_command("=startStop,off", resp, sizeof resp);
    CHECK(strncmp(resp, "+FRS:OK", 7) == 0 && pending_fn != NULL, "AT+FRS=startStop,off: OK, queued");
    run_pending();
    frs_handle_at_command("?", resp, sizeof resp);
    CHECK(strstr(resp, "ssState=off,ssResult=1") != NULL, "AT+FRS?: ssState=off, ssResult=1 (DONE)");
    frs_handle_at_command("=startStop,maybe", resp, sizeof resp);
    CHECK(strncmp(resp, "+FRS:ERROR", 10) == 0 && pending_fn == NULL, "AT+FRS=startStop,maybe: ERROR, nothing queued");

    // 10. Start-up kill (setting on): presses once when 0x2D8 reads on, nothing when it reads off or never arrives
    kill_setting = true;
    scene(false, true, true);
    frs_get_state()->ass_kill = true;
    frs_boot_apply(); run_pending();
    CHECK(presses == 1 && car_off, "start-up kill, start-stop on: one press, now off");
    scene(true, true, true);
    frs_boot_apply(); run_pending();
    CHECK(presses == 0 && tx_total == 0, "start-up kill, start-stop already off: nothing sent");
    scene(false, false, true);
    frs_boot_apply(); run_pending();
    CHECK(tx_total == 0 && frs_get_state_copy().ss_result == FRS_SS_RESULT_UNKNOWN, "start-up kill, no 0x2D8: nothing sent, UNKNOWN");
    scene(false, true, true);
    locked = true;
    frs_boot_apply(); run_pending();
    CHECK(tx_total == 0, "start-up kill while locked (#640): nothing sent");
    locked = false;

    // 11. Setting off: start-up presses nothing even with start-stop on
    frs_set_ass_kill(false);
    scene(false, true, true);
    frs_boot_apply(); run_pending();
    CHECK(tx_total == 0, "start-up with the kill setting off: nothing sent");

    printf("%s (%d failure(s))\n", failures ? "FAILED" : "PASSED", failures);
    return failures ? 1 : 0;
}
