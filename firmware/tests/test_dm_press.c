// Host test (#694): the drive mode press sequence against a model of the car's mode menu.
// Runs the real focusrs.c (CAN parser → frs_set_drive_mode → drive mode task) against host stubs for FreeRTOS / TWAI /
// ESP log; NVS, UDS and CAN TX are stubbed here. Time is a fake 1 ms clock advanced by vTaskDelay. Nothing is built
// for or flashed to an adapter. Run: firmware/tests/run.sh
//
// The model is what one captured session supports (one car), no more:
//   - the car's own module sends 0x305 "not pressed" about every 87 ms, with mask 0x10 of byte 4 set while in Track;
//   - the first counted press opens the mode list, each further one moves the highlight (N → S → T → D → N);
//   - the car applies the highlight about 2.5 s after the last press and only then reports it on 0x420 / 0x1B0.
// How the car counts a press is NOT known. Two receivers are modelled, each of which reproduces the captured fault
// (a free-running 300 ms press sometimes counts twice) with the old press:
//   SAMPLER — reads the latest 0x305 value every 50 ms and counts a rising edge;
//   EDGE    — counts a rising edge frame by frame, but not within 290 ms of the last counted one.
// A car check decides whether either is the real one (#694).
#include <stdio.h>
#include <string.h>
#include "focusrs.h"
#include "freertos/task.h"
#include "driver/twai.h"

static int failures = 0;
#define CHECK(cond, msg) do { if (!(cond)) { printf("FAIL: %s\n", msg); failures++; } } while (0)
static bool links_changed(void) { return false; }   // link passwords changed (#640): car commands accepted

twai_state_t host_twai_state = TWAI_STATE_RUNNING;
int host_twai_recoveries;

// ── NVS / UDS stubs ─────────────────────────────────────────────────────────
void frs_nvs_load(frs_state_t *s) { (void)s; }
void frs_nvs_erase_restore_keys(void) {}
void frs_nvs_save_lc(bool e) { (void)e; }
void frs_nvs_save_ass_kill(bool e) { (void)e; }
void frs_nvs_save_ss_choice(uint8_t c) { (void)c; }
void frs_nvs_save_sleep_threshold(uint16_t mv) { (void)mv; }
void frs_uds_init(void) {}
void frs_uds_handle_response(uint32_t id, const uint8_t *d, uint8_t n) { (void)id; (void)d; (void)n; }

// ── The car ─────────────────────────────────────────────────────────────────
enum { SAMPLER, EDGE };
static const uint8_t POS_OF[] = { 0, 1, 3, 2 };            // FRS_MODE_* → place in the list (N S T D)
static const uint8_t MODE_AT[] = { FRS_MODE_NORMAL, FRS_MODE_SPORT, FRS_MODE_TRACK, FRS_MODE_DRIFT };

static uint32_t now_ms;
static int receiver, period_ms, phase_ms, live_305;
static uint8_t car_mode;
static bool menu_open; static int highlight; static uint32_t last_count_ms; static bool counted_any;
static bool wire_pressed, seen_pressed;                    // latest 0x305 value on the bus; receiver's last-seen value
static int presses_counted, pressed_frames, modes_reported; static uint8_t reported[8];
static int double_count_press;                             // fault injection: this counted press (1-based) counts twice
static int bus_off_at_frame;                               // the controller goes bus-off when this pressed frame is sent
// Press shape, measured on the wire
static uint32_t press_start_ms, last_pressed_ms; static bool in_press;
static int unanswered_real, shortest_gap_ms, longest_press_ms, shortest_press_ms, real_in_press, most_real_in_press;

static void feed_mode(void) {
    uint8_t f420[8] = {0}, f1b0[8] = {0};
    f420[6] = car_mode == FRS_MODE_NORMAL ? 0x10 : car_mode == FRS_MODE_DRIFT ? 0x12 : 0x11;
    f420[7] = car_mode == FRS_MODE_SPORT ? 0xCC : car_mode == FRS_MODE_TRACK ? 0xCD : 0xC4;
    f1b0[6] = car_mode == FRS_MODE_NORMAL ? 0x00 : car_mode == FRS_MODE_DRIFT ? 0x20 : 0x10;
    frs_parse_can_frame(0x420, f420, 8);
    frs_parse_can_frame(FRS_CAN_ID_AWD_MSG, f1b0, 8);
}

static void count_press(void) {
    for (int n = (++presses_counted == double_count_press) ? 2 : 1; n > 0; n--) {
        if (!menu_open) { menu_open = true; highlight = POS_OF[car_mode]; }
        else highlight = (highlight + 1) % 4;
    }
    last_count_ms = now_ms; counted_any = true;
}

static void on_wire(bool pressed) {                        // every 0x305 frame, the car's and the adapter's
    wire_pressed = pressed;
    if (receiver == EDGE) {
        if (pressed && !seen_pressed && (!counted_any || now_ms - last_count_ms >= 290)) count_press();
        seen_pressed = pressed;
    }
}

static int tx(uint32_t id, const uint8_t *d, uint8_t n, uint32_t t) {
    (void)n; (void)t;
    if (id != FRS_CAN_ID_DRIVE_MODE_BTN) return 0;
    if (host_twai_state != TWAI_STATE_RUNNING) return -1;
    bool pressed = d[FRS_DM_BTN_BYTE] & FRS_DM_BTN_BIT;
    CHECK(pressed, "every 0x305 frame the adapter sends has the button bit set");
    if (!in_press) { in_press = true; press_start_ms = now_ms; real_in_press = 0; }
    last_pressed_ms = now_ms;
    if (++pressed_frames == bus_off_at_frame) host_twai_state = TWAI_STATE_BUS_OFF;
    on_wire(true);
    return 0;
}

static void car_ms(void) {
    if (live_305 && now_ms % (uint32_t)period_ms == (uint32_t)phase_ms) {
        uint8_t f[8] = {0, 0, 0, 0, 0x09, 0, 0, 0};
        if (car_mode == FRS_MODE_TRACK) f[4] |= 0x10;      // captured: set while in Track, not while the list is open
        if (in_press) {
            int gap = (int)(now_ms - last_pressed_ms);
            if (gap >= FRS_BUTTON_TX_INTERVAL_MS * 2) {    // the adapter had stopped: this frame is the release
                int len = (int)(now_ms - press_start_ms);
                if (len > longest_press_ms) longest_press_ms = len;
                if (len < shortest_press_ms) shortest_press_ms = len;
                if (gap < shortest_gap_ms) shortest_gap_ms = gap;
                if (real_in_press > most_real_in_press) most_real_in_press = real_in_press;
                in_press = false;
            } else real_in_press++;
        }
        bool was_in_press = in_press; int before = pressed_frames;
        on_wire(false);
        frs_parse_can_frame(FRS_CAN_ID_DRIVE_MODE_BTN, f, 8);   // an answer goes out through tx() in this same ms
        if (was_in_press && pressed_frames == before) unanswered_real++;
    }
    if (receiver == SAMPLER && now_ms % 50 == 0) {
        if (wire_pressed && !seen_pressed) count_press();
        seen_pressed = wire_pressed;
    }
    if (menu_open && now_ms - last_count_ms >= 2500) {
        menu_open = false;
        if (MODE_AT[highlight] != car_mode) {
            car_mode = MODE_AT[highlight];
            if (modes_reported < 8) reported[modes_reported++] = car_mode;
            feed_mode();
        }
    }
}

// A real 0x305 frame that arrives in the instant the mutex is released at [late_frame_ms] (0 = none): the receive
// path running between two holds of the state mutex.
static uint32_t late_frame_ms;
void host_sem_give(void) {
    if (!late_frame_ms || now_ms != late_frame_ms) return;
    late_frame_ms = 0;
    uint8_t f[8] = {0, 0, 0, 0, 0x09, 0, 0, 0};
    on_wire(false);
    frs_parse_can_frame(FRS_CAN_ID_DRIVE_MODE_BTN, f, 8);
}

void host_task_delay(TickType_t ticks) { for (TickType_t i = 0; i < ticks; i++) { now_ms++; car_ms(); } }
static TaskFunction_t pending_fn; static void *pending_arg;
BaseType_t host_task_create(TaskFunction_t fn, const char *name, uint32_t stack, void *arg, int prio, TaskHandle_t *h) {
    (void)name; (void)stack; (void)prio; (void)h; pending_fn = fn; pending_arg = arg; return pdPASS;
}

/** A parked car in [from] with the list closed; one request for [to], run to its end. Returns acceptance. */
static bool request(uint8_t from, uint8_t to, int rx, int period, int phase) {
    static int inited = 0;
    if (!inited) { frs_init(); frs_set_can_tx_fn(tx); frs_set_link_defaults_fn(links_changed); inited = 1; }
    receiver = rx; period_ms = period; phase_ms = phase;
    now_ms = 0; car_mode = from; menu_open = false; counted_any = false; wire_pressed = seen_pressed = false;
    presses_counted = pressed_frames = modes_reported = 0; in_press = false;
    unanswered_real = 0; shortest_gap_ms = 1000; longest_press_ms = 0; shortest_press_ms = 1000; most_real_in_press = 0;
    host_twai_state = TWAI_STATE_RUNNING; host_twai_recoveries = 0; pending_fn = NULL;
    feed_mode();
    host_task_delay(200);                                  // the bus has been up a while: a 0x305 template exists
    if (!frs_set_drive_mode(to) || !pending_fn) return false;
    pending_fn(pending_arg);
    host_task_delay(3000);                                 // anything still pending in the car's list gets applied
    return true;
}

int main(void) {
    static const uint8_t MODES[] = { FRS_MODE_NORMAL, FRS_MODE_SPORT, FRS_MODE_TRACK, FRS_MODE_DRIFT };
    live_305 = 1; double_count_press = 0; bus_off_at_frame = 0;

    // 1. Every from/to pair, both receivers, every phase of the car's 0x305 against the request, three periods:
    //    the car goes straight to the requested mode, with exactly one opening press and one press per step.
    int runs = 0, wrong = 0, detours = 0, miscounts = 0, track_detours = 0, bad_shape = 0;
    static const int PERIODS[] = { 80, 87, 100 };
    for (int rx = SAMPLER; rx <= EDGE; rx++) for (int pi = 0; pi < 3; pi++) for (int ph = 0; ph < PERIODS[pi]; ph++)
        for (int a = 0; a < 4; a++) for (int b = 0; b < 4; b++) {
            if (a == b) continue;
            uint8_t from = MODES[a], to = MODES[b];
            if (!request(from, to, rx, PERIODS[pi], ph)) { wrong++; continue; }
            runs++;
            int steps = (POS_OF[to] - POS_OF[from] + 4) % 4;
            if (car_mode != to) wrong++;
            if (modes_reported != 1) { detours++; if (from == FRS_MODE_TRACK) track_detours++; }
            if (presses_counted != steps + 1) miscounts++;
            // Shape: every real frame inside a press answered at once; a press spans FRS_DM_PRESS_REAL_FRAMES real
            // frames (the one it starts on and one more); the adapter is quiet well before the releasing frame.
            if (unanswered_real || most_real_in_press != FRS_DM_PRESS_REAL_FRAMES - 1 || shortest_gap_ms < 20 ||
                shortest_press_ms < 150 || longest_press_ms > 210) bad_shape++;
        }
    printf("%d requests: %d wrong, %d through another mode (%d from Track), %d miscounted, %d off-shape\n",
           runs, wrong, detours, track_detours, miscounts, bad_shape);
    CHECK(runs == 2 * (80 + 87 + 100) * 12, "every request is accepted");
    CHECK(wrong == 0, "every request ends in the requested mode");
    CHECK(detours == 0, "no request passes through another mode");
    CHECK(track_detours == 0, "a request from Track sends the opening press too (0x10 of 0x305 byte 4 is the Track bit)");
    CHECK(miscounts == 0, "the car counts one opening press and one press per step");
    CHECK(bad_shape == 0, "a press is held through two real frames, each answered at once, and ends before the third");

    // 2. A press counted twice on a three-step change is a full circle: the car reports no change. Retried once.
    double_count_press = 2;
    CHECK(request(FRS_MODE_NORMAL, FRS_MODE_DRIFT, SAMPLER, 87, 10), "request accepted");
    CHECK(car_mode == FRS_MODE_DRIFT, "no change after a full circle: retried, the car ends in Drift");
    CHECK(presses_counted == 8, "full circle: one retry of the whole sequence");

    // 3. A press counted twice on a shorter change lands one mode too far: retried once from there.
    CHECK(request(FRS_MODE_NORMAL, FRS_MODE_SPORT, SAMPLER, 87, 10), "request accepted");
    CHECK(car_mode == FRS_MODE_SPORT && modes_reported == 2 && reported[0] == FRS_MODE_TRACK,
          "one step too far (Track): retried, the car ends in Sport");
    double_count_press = 0;

    // 4. The car's 0x305 stops (template held, nothing live to start a press on): nothing is sent, the adapter is free.
    request(FRS_MODE_NORMAL, FRS_MODE_NORMAL, SAMPLER, 87, 0);   // settle; "already there" sends nothing
    live_305 = 0;
    CHECK(request(FRS_MODE_NORMAL, FRS_MODE_DRIFT, SAMPLER, 87, 0), "request accepted");
    CHECK(pressed_frames == 0 && car_mode == FRS_MODE_NORMAL, "no live 0x305: no press frame is sent");
    CHECK(now_ms < 200 + FRS_DM_PRESS_SYNC_WAIT_MS + 100 + 3000, "no live 0x305: no confirm wait");
    // 4b. The same wait, but one real frame arrives in the instant the wait gives up. The receive path has already
    //     answered it with a pressed frame, so the press has started: it is held like any press, never cut after that
    //     one frame and reported as "not sent".
    uint32_t gave_up_ms = now_ms - 3000;
    late_frame_ms = gave_up_ms;
    CHECK(request(FRS_MODE_NORMAL, FRS_MODE_DRIFT, SAMPLER, 87, 0), "request accepted");
    CHECK(late_frame_ms == 0, "the late frame was delivered");
    CHECK(pressed_frames >= 10, "a real frame as the wait gives up: the press it started is held, not cut after one frame");
    late_frame_ms = 0;
    request(FRS_MODE_NORMAL, FRS_MODE_NORMAL, SAMPLER, 87, 0);   // settle
    live_305 = 1;
    CHECK(request(FRS_MODE_NORMAL, FRS_MODE_SPORT, SAMPLER, 87, 0) && car_mode == FRS_MODE_SPORT,
          "the next request is accepted and carried out");

    // 5. The controller goes bus-off during a press: recovery starts when that press ends, not at the next command.
    bus_off_at_frame = 5;
    CHECK(request(FRS_MODE_NORMAL, FRS_MODE_SPORT, SAMPLER, 87, 0), "request accepted");
    CHECK(host_twai_recoveries >= 1 && host_twai_state == TWAI_STATE_RUNNING,
          "bus-off during a press: recovered before the sequence ends");
    bus_off_at_frame = 0;

    printf("%s (%d failure(s))\n", failures ? "FAILED" : "PASSED", failures);
    return failures ? 1 : 0;
}
