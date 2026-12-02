// Host test (#642): turning the start-stop kill on saves the choice "keep off" and sends no button press. The press,
// if any, is the drive watch's at the next drive start, after it reads start-stop from 0x2D8 (test_start_stop.c).
// Runs the real focusrs.c against host stubs for FreeRTOS /
// TWAI / ESP log; NVS, UDS and CAN TX are stubbed here. Nothing is built for or flashed to an adapter.
// Run: firmware/tests/run.sh
#include <stdio.h>
#include <string.h>
#include "focusrs.h"
#include "freertos/task.h"

static int failures = 0;
#define CHECK(cond, msg) do { if (!(cond)) { printf("FAIL: %s\n", msg); failures++; } else printf("ok   %s\n", msg); } while (0)
/** The adapter's link passwords were changed from the factory defaults (#640): car commands are accepted. */
static bool links_changed(void) { return false; }

void host_task_delay(TickType_t ticks) { (void)ticks; }
BaseType_t host_task_create(TaskFunction_t fn, const char *name, uint32_t stack, void *arg, int prio, TaskHandle_t *h) {
    (void)fn; (void)name; (void)stack; (void)arg; (void)prio; (void)h; return pdPASS;
}

static int saved_ass = -1;
void frs_nvs_load(frs_state_t *s) { (void)s; }
void frs_nvs_erase_restore_keys(void) {}
void frs_nvs_save_lc(bool e) { (void)e; }
void frs_nvs_save_ass_kill(bool e) { saved_ass = e; }
void frs_nvs_save_ss_choice(uint8_t c) { saved_ass = (c == 1); }
void frs_nvs_save_sleep_threshold(uint16_t mv) { (void)mv; }
void frs_uds_init(void) {}
void frs_uds_handle_response(uint32_t id, const uint8_t *d, uint8_t n) { (void)id; (void)d; (void)n; }
static int tx_total;
static int tx(uint32_t id, const uint8_t *d, uint8_t n, uint32_t t) { (void)id; (void)d; (void)n; (void)t; tx_total++; return 0; }

int main(void) {
    frs_init();
    frs_set_can_tx_fn(tx); frs_set_link_defaults_fn(links_changed);
    uint8_t body[8] = {0};
    frs_parse_can_frame(FRS_CAN_ID_BODY_CTRL, body, 8);   // 0x260 template captured: a press could be sent

    frs_set_ass_kill(true);
    CHECK(tx_total == 0, "killASS on (REST / AT+FRS): no frame sent to the car");
    CHECK(saved_ass == 1 && frs_get_state_copy().ass_kill, "killASS on: setting saved");

    char resp[64];
    frs_handle_at_command("=killASS,1", resp, sizeof resp);
    CHECK(tx_total == 0 && strncmp(resp, "+FRS:OK", 7) == 0, "AT+FRS=killASS,1: OK, no frame sent");

    frs_set_ass_kill(false);
    CHECK(tx_total == 0 && saved_ass == 0 && !frs_get_state_copy().ass_kill, "killASS off: setting cleared, no frame");

    printf("%s (%d failure(s))\n", failures ? "FAILED" : "PASSED", failures);
    return failures ? 1 : 0;
}
