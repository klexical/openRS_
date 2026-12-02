// Host test (#640, owner decision "lock the links"): while the adapter's Wi-Fi password or Bluetooth PIN is still a
// factory default (or the check is not registered), every car command is refused — drive mode, ESC and the start-stop
// kill — and AT+FRS answers +FRS:LOCKED. Settings that send nothing to the car (launch control flag, sleep voltage) and
// the state query still work. Runs the real focusrs.c against host stubs for FreeRTOS / TWAI / ESP log; NVS, UDS and
// CAN TX are stubbed here. Nothing is built for or flashed to an adapter. Run: firmware/tests/run.sh
#include <stdio.h>
#include <string.h>
#include "focusrs.h"
#include "freertos/task.h"

static int failures = 0;
#define CHECK(cond, msg) do { if (!(cond)) { printf("FAIL: %s\n", msg); failures++; } else printf("ok   %s\n", msg); } while (0)

void host_task_delay(TickType_t ticks) { (void)ticks; }
static int tasks_created;
BaseType_t host_task_create(TaskFunction_t fn, const char *name, uint32_t stack, void *arg, int prio, TaskHandle_t *h) {
    (void)fn; (void)name; (void)stack; (void)arg; (void)prio; (void)h; tasks_created++; return pdPASS;
}

static int saved_ass = -1, saved_lc = -1;
void frs_nvs_load(frs_state_t *s) { (void)s; }
void frs_nvs_erase_restore_keys(void) {}
void frs_nvs_save_lc(bool e) { saved_lc = e; }
void frs_nvs_save_ass_kill(bool e) { saved_ass = e; }
void frs_nvs_save_ss_choice(uint8_t c) { saved_ass = (c == 1); }
void frs_nvs_save_sleep_threshold(uint16_t mv) { (void)mv; }
void frs_uds_init(void) {}
void frs_uds_handle_response(uint32_t id, const uint8_t *d, uint8_t n) { (void)id; (void)d; (void)n; }
static int tx_total;
static int tx(uint32_t id, const uint8_t *d, uint8_t n, uint32_t t) { (void)id; (void)d; (void)n; (void)t; tx_total++; return 0; }

static bool defaults_in_place;
static bool link_defaults(void) { return defaults_in_place; }

static char resp[96];
static const char *at(const char *cmd) { resp[0] = 0; frs_handle_at_command(cmd, resp, sizeof resp); return resp; }

static void expect_locked(const char *when) {
    char msg[160];
    int tasks = tasks_created;
    snprintf(msg, sizeof msg, "%s: AT driveMode -> +FRS:LOCKED", when);
    CHECK(strncmp(at("=driveMode,1"), "+FRS:LOCKED", 11) == 0, msg);
    snprintf(msg, sizeof msg, "%s: AT escMode -> +FRS:LOCKED", when);
    CHECK(strncmp(at("=escMode,2"), "+FRS:LOCKED", 11) == 0, msg);
    saved_ass = -1;
    snprintf(msg, sizeof msg, "%s: AT killASS -> +FRS:LOCKED, setting not saved", when);
    CHECK(strncmp(at("=killASS,1"), "+FRS:LOCKED", 11) == 0 && saved_ass == -1, msg);
    snprintf(msg, sizeof msg, "%s: direct drive-mode / ESC calls refused", when);
    CHECK(!frs_set_drive_mode(FRS_MODE_SPORT) && !frs_set_esc(FRS_ESC_OFF), msg);
    snprintf(msg, sizeof msg, "%s: no command task started, no frame sent", when);
    CHECK(tasks_created == tasks && tx_total == 0, msg);
    snprintf(msg, sizeof msg, "%s: launch-control flag still saved (sends nothing to the car)", when);
    saved_lc = -1;
    CHECK(strncmp(at("=enableLC,1"), "+FRS:OK", 7) == 0 && saved_lc == 1, msg);
    snprintf(msg, sizeof msg, "%s: state query still answers", when);
    CHECK(strncmp(at("?"), "+FRS:driveMode=", 15) == 0, msg);
}

int main(void) {
    frs_init();
    frs_set_can_tx_fn(tx);
    uint8_t body[8] = {0};
    frs_parse_can_frame(FRS_CAN_ID_BODY_CTRL, body, 8);

    CHECK(frs_car_commands_locked(), "no link check registered -> locked (fails closed)");
    expect_locked("no link check registered");

    frs_set_link_defaults_fn(link_defaults);
    defaults_in_place = true;
    CHECK(frs_car_commands_locked(), "a factory default in place -> locked");
    expect_locked("factory default in place");

    defaults_in_place = false;
    CHECK(!frs_car_commands_locked(), "both changed from the defaults -> unlocked");
    CHECK(strncmp(at("=driveMode,1"), "+FRS:OK", 7) == 0, "unlocked: AT driveMode -> +FRS:OK");
    CHECK(strncmp(at("=escMode,2"), "+FRS:OK", 7) == 0, "unlocked: AT escMode -> +FRS:OK");
    CHECK(tasks_created == 2, "unlocked: drive-mode and ESC tasks started");
    CHECK(strncmp(at("=killASS,1"), "+FRS:OK", 7) == 0 && saved_ass == 1, "unlocked: killASS saved");

    defaults_in_place = true;   // e.g. a factory reset: locked again
    CHECK(strncmp(at("=driveMode,0"), "+FRS:LOCKED", 11) == 0, "back to a default -> locked again");

    printf("%s (%d failure(s))\n", failures ? "FAILED" : "PASSED", failures);
    return failures ? 1 : 0;
}
