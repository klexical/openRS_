// Host test (#644): a drive-mode press sequence stops at the first press that could not be sent (TX aborted after
// FRS_TX_MAX_CONSECUTIVE_ERR consecutive errors), as the ESC task does: no further presses and no 6 s confirm wait.
// Runs the real focusrs.c (CAN parser → frs_set_drive_mode → drive mode task) against host stubs for FreeRTOS / TWAI /
// ESP log; NVS, UDS and CAN TX are stubbed here. Time is a fake clock advanced by vTaskDelay. Nothing is built for or
// flashed to an adapter. Run: firmware/tests/run.sh
#include <stdio.h>
#include <string.h>
#include "focusrs.h"
#include "freertos/task.h"

static int failures = 0;
#define CHECK(cond, msg) do { if (!(cond)) { printf("FAIL: %s\n", msg); failures++; } else printf("ok   %s\n", msg); } while (0)
/** The adapter's link passwords were changed from the factory defaults (#640): car commands are accepted. */
static bool links_changed(void) { return false; }

// ── Fake clock, scheduled CAN frames, task queue ────────────────────────────
static uint32_t now_ms;
typedef struct { uint32_t at; uint32_t id; uint8_t d[8]; } sched_t;
static sched_t sched[16]; static int n_sched, next_sched;
static void schedule(uint32_t at, uint32_t id, const uint8_t d[8]) {
    sched[n_sched].at = at; sched[n_sched].id = id; memcpy(sched[n_sched].d, d, 8); n_sched++;
}
void host_task_delay(TickType_t ticks) {
    now_ms += ticks;
    while (next_sched < n_sched && sched[next_sched].at <= now_ms) {
        frs_parse_can_frame(sched[next_sched].id, sched[next_sched].d, 8); next_sched++;
    }
}
static TaskFunction_t pending_fn; static void *pending_arg;
BaseType_t host_task_create(TaskFunction_t fn, const char *name, uint32_t stack, void *arg, int prio, TaskHandle_t *h) {
    (void)name; (void)stack; (void)prio; (void)h; pending_fn = fn; pending_arg = arg; return pdPASS;
}

// ── NVS / UDS / CAN TX stubs ────────────────────────────────────────────────
void frs_nvs_load(frs_state_t *s) { (void)s; }
void frs_nvs_erase_restore_keys(void) {}
void frs_nvs_save_lc(bool e) { (void)e; }
void frs_nvs_save_ass_kill(bool e) { (void)e; }
void frs_nvs_save_sleep_threshold(uint16_t mv) { (void)mv; }
void frs_uds_init(void) {}
void frs_uds_handle_response(uint32_t id, const uint8_t *d, uint8_t n) { (void)id; (void)d; (void)n; }
static int tx_attempts;    // every 0x305 frame handed to the CAN driver
static int tx_ok_budget;   // frames that succeed before every later one fails (-1 = all succeed)
static int tx(uint32_t id, const uint8_t *d, uint8_t n, uint32_t t) {
    (void)d; (void)n; (void)t;
    if (id == FRS_CAN_ID_DRIVE_MODE_BTN) tx_attempts++;
    if (tx_ok_budget < 0) return 0;
    if (tx_ok_budget > 0) { tx_ok_budget--; return 0; }
    return -1;   // TX error
}

static const uint8_t F305[8]   = {0, 0, 0, 0, 0x08, 0, 0, 0};   // button template, no press bit, GUI closed
static const uint8_t NORMAL[8] = {0};                           // 0x1B0 steady state, nibble 0
static const uint8_t DRIFT[8]  = {0, 0, 0, 0, 0, 0, 0x20, 0};   // 0x1B0 nibble 2

// One full 300 ms press at 10 ms intervals.
#define FRAMES_PER_PRESS (FRS_BUTTON_TX_DURATION_MS / FRS_BUTTON_TX_INTERVAL_MS)

/** Fresh session in Normal with a 0x305 template; runs one drive-mode request to [target]. Returns acceptance. */
static bool run_request(uint8_t target, int ok_budget) {
    static int inited = 0;
    if (!inited) { frs_init(); frs_set_can_tx_fn(tx); frs_set_link_defaults_fn(links_changed); inited = 1; }
    now_ms = 0; n_sched = next_sched = 0; tx_attempts = 0; pending_fn = NULL;
    frs_parse_can_frame(FRS_CAN_ID_DRIVE_MODE_BTN, F305, 8);
    frs_parse_can_frame(FRS_CAN_ID_AWD_MSG, NORMAL, 8);
    tx_ok_budget = ok_budget;   // a case that starts with a good send clears an earlier case's consecutive errors
    if (!frs_set_drive_mode(target) || !pending_fn) return false;
    pending_fn(pending_arg);                 // the drive mode task, start to finish
    return true;
}

int main(void) {
    {   // 1. Every send fails: the activation press aborts after FRS_TX_MAX_CONSECUTIVE_ERR frames; nothing follows.
        CHECK(run_request(FRS_MODE_DRIFT, 0), "request accepted");
        CHECK(tx_attempts == FRS_TX_MAX_CONSECUTIVE_ERR,
              "failed activation press: no scroll press is sent after the abort");
        CHECK(now_ms < FRS_DM_CONFIRM_WAIT_MS, "failed activation press: no confirm wait");
    }
    {   // 2. Activation press sent, the first scroll press fails: nothing after the abort.
        CHECK(run_request(FRS_MODE_DRIFT, FRAMES_PER_PRESS), "request accepted");
        CHECK(tx_attempts == FRAMES_PER_PRESS + FRS_TX_MAX_CONSECUTIVE_ERR,
              "failed scroll press: no later scroll press is sent");
        CHECK(now_ms < FRS_DM_CONFIRM_WAIT_MS, "failed scroll press: no confirm wait");
    }
    {   // 3. After an aborted sequence the adapter is not left busy: a new request is accepted.
        CHECK(run_request(FRS_MODE_SPORT, -1) && tx_attempts > 0, "next request accepted after an abort");
    }
    {   // 4. Control: every send succeeds; Normal → Drift = activation + 3 scrolls, then the car confirms Drift.
        schedule(0, FRS_CAN_ID_AWD_MSG, NORMAL);
        run_request(FRS_MODE_DRIFT, -1);
        CHECK(tx_attempts == 4 * FRAMES_PER_PRESS, "all sends succeed: activation + 3 scroll presses");
    }
    {   // 5. Control with a confirmation: the car reports Drift during the wait.
        now_ms = 0; n_sched = next_sched = 0;
        schedule(3000, FRS_CAN_ID_AWD_MSG, DRIFT);
        tx_attempts = 0; pending_fn = NULL; tx_ok_budget = -1;
        frs_parse_can_frame(FRS_CAN_ID_AWD_MSG, NORMAL, 8);
        CHECK(frs_set_drive_mode(FRS_MODE_DRIFT) && pending_fn, "request accepted");
        if (pending_fn) pending_fn(pending_arg);
        CHECK(frs_get_state_copy().drive_mode == FRS_MODE_DRIFT, "car confirms Drift -> state Drift");
    }
    printf("%s (%d failure(s))\n", failures ? "FAILED" : "PASSED", failures);
    return failures ? 1 : 0;
}
