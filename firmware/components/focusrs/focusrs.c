#include "focusrs.h"
#include "focusrs_esc_plan.h"
#include "focusrs_nvs.h"
#include "focusrs_uds.h"

#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "freertos/semphr.h"
#include "driver/twai.h"
#include "esp_log.h"
#include <string.h>
#include <stdio.h>
#include <stdlib.h>

static const char *TAG = "focusrs";
static SemaphoreHandle_t s_state_mutex = NULL;

// CAN TX callback — set by main via frs_set_can_tx_fn() after CAN is initialised.
static frs_can_tx_fn_t s_can_tx = NULL;

void frs_set_can_tx_fn(frs_can_tx_fn_t fn) {
    s_can_tx = fn;
}

frs_can_tx_fn_t frs_get_can_tx(void) {
    return s_can_tx;
}

// ── Link lock (#640) ─────────────────────────────────────────
// Every adapter ships with the same published Wi-Fi password and Bluetooth PIN, and anyone on either link could command
// the car. Car commands are refused until both are changed (owner decision); the config server, which holds them,
// registers the check. No check registered = locked.
static volatile frs_link_defaults_fn_t s_link_defaults = NULL;

void frs_set_link_defaults_fn(frs_link_defaults_fn_t fn) {
    s_link_defaults = fn;
}

bool frs_car_commands_locked(void) {
    frs_link_defaults_fn_t fn = s_link_defaults;
    return fn == NULL || fn();
}

static frs_state_t s_state = {
    .drive_mode           = FRS_MODE_NORMAL,
    .mode_420_detail      = 0xC4,
    .esc_mode             = FRS_ESC_ON,
    .lc_enabled           = false,
    .ass_kill             = false,
    .battery_mv           = 12000,
    .sleep_threshold_mv   = 12200,
    .frame_305_valid      = false,
    .frame_260_valid      = false,
    .can_tx_errors        = 0,
    .can_bus_off          = false,
    .ss_off               = false,
    .ss_frames            = 0,
    .ss_result            = FRS_SS_RESULT_NONE,
};

void frs_init(void) {
    s_state_mutex = xSemaphoreCreateMutex();
    if (!s_state_mutex) {
        ESP_LOGE(TAG, "FATAL: failed to create state mutex");
        abort();
    }
    frs_nvs_load(&s_state);
    if (s_state.ss_choice == FRS_SS_CHOICE_NONE && s_state.ass_kill) s_state.ss_choice = FRS_SS_CHOICE_OFF;
    s_state.ass_kill = (s_state.ss_choice == FRS_SS_CHOICE_OFF);
    frs_nvs_erase_restore_keys();
    frs_uds_init();
    ESP_LOGI(TAG, "openrs-fw %s — Focus RS module init", OPENRS_FW_VERSION);
    ESP_LOGI(TAG, "LC: %d, ASS kill: %d", s_state.lc_enabled, s_state.ass_kill);
}

void frs_parse_can_frame(uint32_t can_id, const uint8_t *data, uint8_t dlc) {
    if (!data) return;
    bool dm_answer = false;      // a real 0x305 frame arrived during a drive mode press: answer it with a pressed copy
    uint8_t dm_frame[8] = {0};
    xSemaphoreTake(s_state_mutex, portMAX_DELAY);

    switch (can_id) {

    case FRS_CAN_ID_AWD_MSG:
        if (dlc >= 7 && data[4] == 0x00) {
            uint8_t raw_mode = (data[6] >> 4) & 0x0F;
            if (raw_mode == 0) s_state.drive_mode = FRS_MODE_NORMAL;
            else if (raw_mode == 1) {
                // 0x1B0 nibble=1 is ambiguous (Sport OR Track).
                // Disambiguate via 0x420 detail: bit0=0→Sport, bit0=1→Track.
                s_state.drive_mode = (s_state.mode_420_detail & 0x01)
                    ? FRS_MODE_TRACK : FRS_MODE_SPORT;
            }
            else if (raw_mode == 2) s_state.drive_mode = FRS_MODE_DRIFT;
        }
        break;

    case 0x420:
        if (dlc >= 8) {
            s_state.mode_420_detail = data[7];
            uint8_t b6 = data[6];
            if (b6 == 0x11) {
                s_state.drive_mode = (data[7] & 0x01)
                    ? FRS_MODE_TRACK : FRS_MODE_SPORT;
            }
        }
        break;

    case FRS_CAN_ID_ESC_ABS:
        if (dlc >= 2) {
            uint8_t raw_esc = (data[1] >> 4) & 0x03;
            // Only a frame that reports an ESC mode counts as an observation: raw 3 (Launch in RS_HS.dbc, not one of
            // the modes this firmware sets) keeps the last mode and must not count as a fresh frame — otherwise a mode
            // reported before the presses would pass the post-press confirmation (#125).
            bool known = true;
            if (raw_esc == 0) s_state.esc_mode = FRS_ESC_ON;
            else if (raw_esc == 1) s_state.esc_mode = FRS_ESC_OFF;
            else if (raw_esc == 2) s_state.esc_mode = FRS_ESC_SPORT;
            else known = false;
            if (known) s_state.esc_frames++;   // the ESC task requires such a frame received after its presses
        }
        break;

    case FRS_CAN_ID_DRIVE_MODE_BTN:
        if (dlc >= 8 && !(data[FRS_DM_BTN_BYTE] & FRS_DM_BTN_BIT)) {
            memcpy(s_state.frame_305_template, data, 8);
            s_state.frame_305_valid = true;
            // #694: a press starts on a real frame and is held through FRS_DM_PRESS_REAL_FRAMES of them; the one
            // after that is the release.
            if (s_state.dm_press == FRS_DM_PRESS_ARMED) {
                s_state.dm_press = FRS_DM_PRESS_HELD;
                s_state.dm_press_frames = 1;
                s_state.dm_press_since_ms = 0;
                dm_answer = true;
            } else if (s_state.dm_press == FRS_DM_PRESS_HELD) {
                if (s_state.dm_press_frames < FRS_DM_PRESS_REAL_FRAMES) {
                    s_state.dm_press_frames++;
                    s_state.dm_press_since_ms = 0;
                    dm_answer = true;
                } else {
                    s_state.dm_press = FRS_DM_PRESS_RELEASED;
                }
            }
            if (dm_answer) {
                memcpy(dm_frame, data, 8);
                dm_frame[FRS_DM_BTN_BYTE] |= FRS_DM_BTN_BIT;
            }
        }
        break;

    case FRS_CAN_ID_BODY_CTRL:
        if (dlc >= 8 &&
            !(data[FRS_ESC_BTN_BYTE] & FRS_ESC_BTN_BIT) &&
            !(data[FRS_ASS_BTN_BYTE] & FRS_ASS_BTN_BIT)) {
            memcpy(s_state.frame_260_template, data, 8);
            s_state.frame_260_valid = true;
        }
        break;

    case FRS_CAN_ID_ENGINE_RPM:   // drive watch (#642): ((byte 4 & 0x0F) << 8 | byte 5) × 2 rpm
        if (dlc >= 6) {
            s_state.rpm = (uint16_t)((((data[4] & 0x0F) << 8) | data[5]) * 2);
            s_state.rpm_frames++;
        }
        break;

    case FRS_CAN_ID_SS_STATE:   // start-stop state (#642): byte 0 bit 7 set = switched off (button lit)
        if (dlc >= 1) {
            s_state.ss_off = (data[FRS_SS_OFF_BYTE] & FRS_SS_OFF_BIT) != 0;
            s_state.ss_frames++;
        }
        break;

    case FRS_UDS_ABS_RX:
        xSemaphoreGive(s_state_mutex);
        frs_uds_handle_response(can_id, data, dlc);
        return;

    default:
        break;
    }

    xSemaphoreGive(s_state_mutex);

    // Sent from the receive path so the car's "not pressed" frame stands for well under a millisecond. No wait and no
    // error handling here: the drive mode task's own frames carry both.
    if (dm_answer && s_can_tx) s_can_tx(FRS_CAN_ID_DRIVE_MODE_BTN, dm_frame, 8, 0);
}

// ── TWAI bus-off recovery ────────────────────────────────────

static void frs_attempt_recovery(void) {
    twai_status_info_t info;
    if (twai_get_status_info(&info) != ESP_OK) return;

    if (info.state == TWAI_STATE_BUS_OFF) {
        ESP_LOGW(TAG, "TWAI bus-off detected (tx_err=%lu rx_err=%lu) — recovering",
                 (unsigned long)info.tx_error_counter,
                 (unsigned long)info.rx_error_counter);

        xSemaphoreTake(s_state_mutex, portMAX_DELAY);
        s_state.can_bus_off = true;
        xSemaphoreGive(s_state_mutex);

        twai_initiate_recovery();
        for (int i = 0; i < 50; i++) {
            vTaskDelay(pdMS_TO_TICKS(10));
            if (twai_get_status_info(&info) == ESP_OK &&
                info.state == TWAI_STATE_STOPPED) {
                twai_start();
                ESP_LOGI(TAG, "TWAI recovered and restarted");
                xSemaphoreTake(s_state_mutex, portMAX_DELAY);
                s_state.can_bus_off = false;
                s_state.can_tx_errors = 0;
                xSemaphoreGive(s_state_mutex);
                return;
            }
        }
        ESP_LOGE(TAG, "TWAI recovery timed out — bus may be offline");
    } else if (info.state == TWAI_STATE_RECOVERING) {
        ESP_LOGW(TAG, "TWAI already recovering — waiting");
        for (int i = 0; i < 50; i++) {
            vTaskDelay(pdMS_TO_TICKS(10));
            if (twai_get_status_info(&info) == ESP_OK &&
                info.state == TWAI_STATE_STOPPED) {
                twai_start();
                ESP_LOGI(TAG, "TWAI recovery complete");
                xSemaphoreTake(s_state_mutex, portMAX_DELAY);
                s_state.can_bus_off = false;
                s_state.can_tx_errors = 0;
                xSemaphoreGive(s_state_mutex);
                return;
            }
        }
        ESP_LOGE(TAG, "TWAI RECOVERING wait timed out — bus may be offline");
    }
}

// ── CAN TX with error tracking ──────────────────────────────

static bool frs_tx_frame(uint32_t can_id, const uint8_t *frame, uint8_t dlc) {
    int ret = s_can_tx(can_id, frame, dlc, 100);
    if (ret == 0) {
        xSemaphoreTake(s_state_mutex, portMAX_DELAY);
        s_state.can_tx_errors = 0;
        xSemaphoreGive(s_state_mutex);
        return true;
    }

    xSemaphoreTake(s_state_mutex, portMAX_DELAY);
    s_state.can_tx_errors++;
    uint8_t errs = s_state.can_tx_errors;
    xSemaphoreGive(s_state_mutex);

    ESP_LOGW(TAG, "CAN TX failed (id=0x%03lX err=%d consecutive=%d)",
             (unsigned long)can_id, ret, errs);

    if (errs >= FRS_TX_MAX_CONSECUTIVE_ERR) {
        frs_attempt_recovery();
    }
    return false;
}

// ── Generic button press helpers ─────────────────────────────

// Both return false when the sequence couldn't be sent in full (no TX callback, aborted on TX errors).
static bool frs_send_button(uint32_t can_id,
                            const uint8_t *tmpl,
                            uint8_t byte_idx,
                            uint8_t bit_mask,
                            uint32_t interval_ms,
                            int count) {
    if (!s_can_tx) {
        ESP_LOGE(TAG, "CAN TX callback not set");
        return false;
    }

    uint8_t frame[8];
    memcpy(frame, tmpl, 8);
    frame[byte_idx] |= bit_mask;

    for (int i = 0; i < count; i++) {
        if (!frs_tx_frame(can_id, frame, 8)) {
            xSemaphoreTake(s_state_mutex, portMAX_DELAY);
            bool fatal = s_state.can_tx_errors >= FRS_TX_MAX_CONSECUTIVE_ERR;
            xSemaphoreGive(s_state_mutex);
            if (fatal) {
                ESP_LOGE(TAG, "Aborting button sequence — too many TX errors");
                return false;
            }
        }
        if (i < count - 1) {
            vTaskDelay(pdMS_TO_TICKS(interval_ms));
        }
    }
    vTaskDelay(pdMS_TO_TICKS(interval_ms));
    frs_attempt_recovery();   // #694: a press can end with the controller bus-off; don't wait for a later send to fail
    return true;
}

static bool frs_send_button_long(uint32_t can_id,
                                 const uint8_t *tmpl,
                                 uint8_t byte_idx,
                                 uint8_t bit_mask,
                                 uint32_t interval_ms,
                                 uint32_t duration_ms) {
    if (!s_can_tx) {
        ESP_LOGE(TAG, "CAN TX callback not set");
        return false;
    }

    uint8_t frame[8];
    memcpy(frame, tmpl, 8);
    frame[byte_idx] |= bit_mask;

    uint32_t elapsed = 0;
    while (elapsed < duration_ms) {
        if (!frs_tx_frame(can_id, frame, 8)) {
            xSemaphoreTake(s_state_mutex, portMAX_DELAY);
            bool fatal = s_state.can_tx_errors >= FRS_TX_MAX_CONSECUTIVE_ERR;
            xSemaphoreGive(s_state_mutex);
            if (fatal) {
                ESP_LOGE(TAG, "Aborting long press — too many TX errors");
                return false;
            }
        }
        vTaskDelay(pdMS_TO_TICKS(interval_ms));
        elapsed += interval_ms;
    }
    vTaskDelay(pdMS_TO_TICKS(interval_ms));
    frs_attempt_recovery();   // #694: a press can end with the controller bus-off; don't wait for a later send to fail
    return true;
}

// ── Drive mode write ─────────────────────────────────────────
// One press, locked to the car's own 0x305 frames (#694; FRS_DM_PRESS_* in focusrs.h). The receive path
// (frs_parse_can_frame) starts the press on a real frame and answers each held real frame with a pressed copy; this
// task sends a pressed frame every 10 ms in between and stops FRS_DM_PRESS_TAIL_MS after the last held real frame.
// Returns false when the press was not sent in full (no 0x305 template, no live 0x305 frame to start on, no TX
// callback, aborted on TX errors): the drive mode task then ends the sequence, as the ESC task does (#644).
static void frs_dm_press_set(uint8_t st) {
    xSemaphoreTake(s_state_mutex, portMAX_DELAY);
    s_state.dm_press = st;
    xSemaphoreGive(s_state_mutex);
}

static bool frs_send_dm_button(void) {
    if (!s_can_tx) {
        ESP_LOGE(TAG, "CAN TX callback not set");
        return false;
    }
    xSemaphoreTake(s_state_mutex, portMAX_DELAY);
    if (!s_state.frame_305_valid) {
        xSemaphoreGive(s_state_mutex);
        ESP_LOGW(TAG, "No 0x305 template yet — cannot simulate drive mode button");
        return false;
    }
    s_state.dm_press = FRS_DM_PRESS_ARMED;
    xSemaphoreGive(s_state_mutex);

    // Start on a real frame.
    uint8_t st = FRS_DM_PRESS_ARMED;
    for (int waited = 0; st == FRS_DM_PRESS_ARMED && waited < FRS_DM_PRESS_SYNC_WAIT_MS;
         waited += FRS_BUTTON_TX_INTERVAL_MS) {
        vTaskDelay(pdMS_TO_TICKS(FRS_BUTTON_TX_INTERVAL_MS));
        xSemaphoreTake(s_state_mutex, portMAX_DELAY);
        st = s_state.dm_press;
        if (st != FRS_DM_PRESS_ARMED) s_state.dm_press_since_ms += FRS_BUTTON_TX_INTERVAL_MS;
        xSemaphoreGive(s_state_mutex);
    }
    if (st == FRS_DM_PRESS_ARMED) {
        // Give up in the same hold that reads the state: a real frame arriving between two holds has already been
        // answered with a pressed frame, and that press must be held, not reported as "not sent" (#694).
        xSemaphoreTake(s_state_mutex, portMAX_DELAY);
        st = s_state.dm_press;
        if (st == FRS_DM_PRESS_ARMED) s_state.dm_press = FRS_DM_PRESS_IDLE;
        xSemaphoreGive(s_state_mutex);
        if (st == FRS_DM_PRESS_ARMED) {
            ESP_LOGW(TAG, "No live 0x305 frame in %d ms — drive mode press not sent", FRS_DM_PRESS_SYNC_WAIT_MS);
            return false;
        }
    }

    // Hold: a pressed frame every 10 ms until the tail after the last held real frame has passed.
    uint8_t frame[8];
    for (int held = FRS_BUTTON_TX_INTERVAL_MS; held < FRS_DM_PRESS_MAX_MS; held += FRS_BUTTON_TX_INTERVAL_MS) {
        xSemaphoreTake(s_state_mutex, portMAX_DELAY);
        st = s_state.dm_press;
        bool tail_done = s_state.dm_press_frames >= FRS_DM_PRESS_REAL_FRAMES &&
                         s_state.dm_press_since_ms >= FRS_DM_PRESS_TAIL_MS;
        memcpy(frame, s_state.frame_305_template, 8);
        xSemaphoreGive(s_state_mutex);
        if (st != FRS_DM_PRESS_HELD || tail_done) break;

        frame[FRS_DM_BTN_BYTE] |= FRS_DM_BTN_BIT;
        if (!frs_tx_frame(FRS_CAN_ID_DRIVE_MODE_BTN, frame, 8)) {
            xSemaphoreTake(s_state_mutex, portMAX_DELAY);
            bool fatal = s_state.can_tx_errors >= FRS_TX_MAX_CONSECUTIVE_ERR;
            xSemaphoreGive(s_state_mutex);
            if (fatal) {
                frs_dm_press_set(FRS_DM_PRESS_IDLE);
                ESP_LOGE(TAG, "Aborting drive mode press — too many TX errors");
                return false;
            }
        }
        vTaskDelay(pdMS_TO_TICKS(FRS_BUTTON_TX_INTERVAL_MS));
        xSemaphoreTake(s_state_mutex, portMAX_DELAY);
        s_state.dm_press_since_ms += FRS_BUTTON_TX_INTERVAL_MS;
        xSemaphoreGive(s_state_mutex);
    }
    frs_dm_press_set(FRS_DM_PRESS_IDLE);
    frs_attempt_recovery();   // a press can end with the controller bus-off; don't wait for a later send to fail
    return true;
}

static uint8_t s_pending_mode = 0xFF;

// ── Hybrid scroll-then-wait drive mode controller ────────────
// Focus RS mode selector behaviour (owner's manual):
//   1. First press → mode list appears, current mode highlighted
//   2. Each press → highlight scrolls forward (N→S→T→D→N)
//   3. Wait (or press OK) → highlighted mode is SET, CAN updates
//
// CAN (0x1B0/0x420) does NOT update during scrolling — only after the car applies the mode, and nothing on HS-CAN
// shows the open list or the highlight (#694). So: pre-calculate the scroll count, send the opening press and every
// scroll press, wait for the car, verify, and retry once from wherever the car is. A wait with no change is retried
// too: a full circle (one press counted twice on a three-step change) reads as no change.

static uint8_t frs_dm_read_mode(void) {
    xSemaphoreTake(s_state_mutex, portMAX_DELAY);
    uint8_t mode = s_state.drive_mode;
    xSemaphoreGive(s_state_mutex);
    return mode;
}

// Button cycle order: Normal(0) → Sport(1) → Track(2) → Drift(3) → Normal
// CAN mode values:    Normal=0,   Sport=1,    Drift=2,    Track=3
// Map CAN mode value to cycle position:
static const uint8_t can_to_pos[] = { 0, 1, 3, 2 };  // N=0, S=1, D=3, T=2
#define DM_CYCLE_LEN 4

static void frs_drive_mode_task(void *arg) {
    uint8_t target = (uint8_t)(uintptr_t)arg;
    uint8_t current = frs_dm_read_mode();

    if (current == target) {
        ESP_LOGI(TAG, "Drive mode: already in %d — no change", current);
        goto done;
    }

    ESP_LOGI(TAG, "Drive mode: %d → %d (scroll-then-wait)", current, target);

    for (int attempt = 0; attempt < FRS_DM_MAX_ATTEMPTS; attempt++) {
        current = frs_dm_read_mode();
        if (current == target) {
            ESP_LOGI(TAG, "Drive mode: target %d reached before attempt %d",
                     target, attempt);
            break;
        }

        // Calculate scroll distance in cycle order.
        uint8_t cur_pos = can_to_pos[current];
        uint8_t tgt_pos = can_to_pos[target];
        uint8_t cycle_dist = (tgt_pos - cur_pos + DM_CYCLE_LEN) % DM_CYCLE_LEN;

        ESP_LOGI(TAG, "Drive mode: attempt %d/%d — cur=%d(pos%d) tgt=%d(pos%d) "
                 "scrolls=%d",
                 attempt + 1, FRS_DM_MAX_ATTEMPTS,
                 current, cur_pos, target, tgt_pos, cycle_dist);

        if (cycle_dist == 0) {
            ESP_LOGW(TAG, "Drive mode: cycle_dist=0 but current!=target — abort");
            goto done;
        }

        // Step 1: Activation press, always: it only opens the list, in Track too (#694).
        ESP_LOGI(TAG, "Drive mode: activation press");
        if (!frs_send_dm_button()) {
            ESP_LOGE(TAG, "Drive mode: activation press not sent — sequence aborted");
            goto done;
        }
        vTaskDelay(pdMS_TO_TICKS(FRS_DM_ACTIVATION_DELAY_MS));

        // Step 2: Send scroll presses (open-loop).
        for (uint8_t i = 0; i < cycle_dist; i++) {
            ESP_LOGI(TAG, "Drive mode: scroll press %d/%d", i + 1, cycle_dist);
            if (!frs_send_dm_button()) {
                ESP_LOGE(TAG, "Drive mode: scroll press %d/%d not sent — sequence aborted", i + 1, cycle_dist);
                goto done;
            }
            if (i < cycle_dist - 1) {
                vTaskDelay(pdMS_TO_TICKS(FRS_DM_SCROLL_DELAY_MS));
            }
        }

        // Step 3: Wait for auto-confirm — poll CAN for mode change.
        ESP_LOGI(TAG, "Drive mode: waiting up to %dms for auto-confirm",
                 FRS_DM_CONFIRM_WAIT_MS);

        bool mode_changed = false;
        int waited = 0;
        while (waited < FRS_DM_CONFIRM_WAIT_MS) {
            vTaskDelay(pdMS_TO_TICKS(FRS_DM_CONFIRM_POLL_MS));
            waited += FRS_DM_CONFIRM_POLL_MS;
            uint8_t now = frs_dm_read_mode();
            if (now != current) {
                mode_changed = true;
                current = now;
                ESP_LOGI(TAG, "Drive mode: CAN confirmed mode=%d after %dms",
                         current, waited);
                break;
            }
        }

        if (!mode_changed) {
            // A full circle reads as no change, so this is retried like a wrong landing (#694).
            ESP_LOGW(TAG, "Drive mode: no change after %dms — still %d, wanted %d (%d/%d)",
                     FRS_DM_CONFIRM_WAIT_MS, current, target, attempt + 1, FRS_DM_MAX_ATTEMPTS);
            continue;
        }

        // Step 4: Check if we landed on the right mode.
        if (current == target) {
            // Not saved: the car keeps its own start-up mode (#628).
            ESP_LOGI(TAG, "Drive mode: SUCCESS — reached %d on attempt %d",
                     target, attempt + 1);
            goto done;
        }

        // Wrong mode confirmed — will retry from current position.
        ESP_LOGW(TAG, "Drive mode: landed on %d instead of %d — "
                 "retrying (%d/%d)",
                 current, target, attempt + 1, FRS_DM_MAX_ATTEMPTS);
    }

    ESP_LOGE(TAG, "Drive mode: exhausted %d attempts — current=%d, wanted %d",
             FRS_DM_MAX_ATTEMPTS, frs_dm_read_mode(), target);

done:
    xSemaphoreTake(s_state_mutex, portMAX_DELAY);
    s_pending_mode = 0xFF;
    xSemaphoreGive(s_state_mutex);
    vTaskDelete(NULL);
}

bool frs_set_drive_mode(uint8_t target_mode) {
    if (target_mode > FRS_MODE_TRACK) return false;
    if (frs_car_commands_locked()) {
        ESP_LOGW(TAG, "Drive mode refused: a link password is a factory default (#640)");
        return false;
    }

    xSemaphoreTake(s_state_mutex, portMAX_DELAY);
    if (s_pending_mode != 0xFF) {
        xSemaphoreGive(s_state_mutex);
        ESP_LOGW(TAG, "Drive mode change already in progress");
        return false;
    }
    s_pending_mode = target_mode;
    xSemaphoreGive(s_state_mutex);

    xTaskCreate(frs_drive_mode_task, "frs_dm", 2048,
                (void *)(uintptr_t)target_mode, 5, NULL);
    return true;
}

// ── ESC mode write ───────────────────────────────────────────
// Focus RS ESC button behavior (confirmed via car test):
//   Short press: toggles On ↔ Sport
//   Long press (~5s): activates ESC Off from On or Sport
//   Short press from Off: returns to On
// Injection at 100 Hz (10 ms) to outpace BCM's 40 Hz on 0x260.
static bool frs_send_esc_short(void) {
    uint8_t tmpl[8];
    xSemaphoreTake(s_state_mutex, portMAX_DELAY);
    if (!s_state.frame_260_valid) {
        xSemaphoreGive(s_state_mutex);
        ESP_LOGW(TAG, "No 0x260 template yet — cannot simulate ESC button");
        return false;
    }
    memcpy(tmpl, s_state.frame_260_template, 8);
    xSemaphoreGive(s_state_mutex);

    int count = FRS_ESC_SHORT_PRESS_MS / FRS_ESC_BTN_TX_INTERVAL_MS;
    return frs_send_button(FRS_CAN_ID_BODY_CTRL, tmpl,
                           FRS_ESC_BTN_BYTE, FRS_ESC_BTN_BIT,
                           FRS_ESC_BTN_TX_INTERVAL_MS, count);
}

static bool frs_send_esc_long(void) {
    uint8_t tmpl[8];
    xSemaphoreTake(s_state_mutex, portMAX_DELAY);
    if (!s_state.frame_260_valid) {
        xSemaphoreGive(s_state_mutex);
        ESP_LOGW(TAG, "No 0x260 template yet — cannot simulate ESC long press");
        return false;
    }
    memcpy(tmpl, s_state.frame_260_template, 8);
    xSemaphoreGive(s_state_mutex);

    return frs_send_button_long(FRS_CAN_ID_BODY_CTRL, tmpl,
                                FRS_ESC_BTN_BYTE, FRS_ESC_BTN_BIT,
                                FRS_ESC_BTN_TX_INTERVAL_MS,
                                FRS_ESC_LONG_PRESS_MS);
}

static uint8_t s_pending_esc = 0xFF;
static uint8_t s_pending_ss = 0xFF;   // start-stop request running (0/1 = asked off / on); shares 0x260 with ESC

// The task stays busy until a 0x1C0 frame received *after* the presses reports the target, or the wait ends
// (frs_esc_confirmed, #125). Nothing is saved: ESC starts at the car's own default every ignition (#628).
static void frs_esc_mode_task(void *arg) {
    uint8_t target_esc = (uint8_t)(uintptr_t)arg;

    xSemaphoreTake(s_state_mutex, portMAX_DELAY);
    uint8_t current = s_state.esc_mode;
    xSemaphoreGive(s_state_mutex);

    frs_esc_press_t presses[2];
    int n = frs_esc_plan(current, target_esc, presses);
    ESP_LOGI(TAG, "ESC mode: %d → %d via 0x260 (%d press(es))", current, target_esc, n);

    bool sent = n >= 0;
    for (int i = 0; sent && i < n; i++) {
        if (i > 0) vTaskDelay(pdMS_TO_TICKS(FRS_ESC_PRESS_GAP_MS));
        sent = presses[i] == FRS_ESC_PRESS_LONG ? frs_send_esc_long() : frs_send_esc_short();
    }

    // Observe the car: a 0x1C0 frame after the presses must report the target
    xSemaphoreTake(s_state_mutex, portMAX_DELAY);
    uint32_t frames_before = s_state.esc_frames;
    xSemaphoreGive(s_state_mutex);
    bool frame_after = false;
    uint8_t observed = current;
    for (int waited = 0; sent && waited < FRS_ESC_CONFIRM_WAIT_MS; waited += FRS_DM_CONFIRM_POLL_MS) {
        vTaskDelay(pdMS_TO_TICKS(FRS_DM_CONFIRM_POLL_MS));
        xSemaphoreTake(s_state_mutex, portMAX_DELAY);
        frame_after = s_state.esc_frames != frames_before;
        observed = s_state.esc_mode;
        xSemaphoreGive(s_state_mutex);
        if (frame_after && observed == target_esc) break;
    }

    bool confirmed = frs_esc_confirmed(sent, frame_after, observed, target_esc);
    xSemaphoreTake(s_state_mutex, portMAX_DELAY);
    s_pending_esc = 0xFF;
    xSemaphoreGive(s_state_mutex);

    if (confirmed) {
        ESP_LOGI(TAG, "ESC: CAN confirmed %d", target_esc);
    } else {
        ESP_LOGW(TAG, "ESC: %d not confirmed (sent=%d, frame=%d, observed=%d)",
                 target_esc, sent, frame_after, observed);
    }
    vTaskDelete(NULL);
}

// Returns false when the request is invalid or another ESC change is still running (reported as BUSY).
bool frs_set_esc(uint8_t esc_mode) {
    ESP_LOGI(TAG, "frs_set_esc(%d) called — pending=%d, f260=%d, current_esc=%d",
             esc_mode, s_pending_esc, s_state.frame_260_valid, s_state.esc_mode);
    if (esc_mode > FRS_ESC_OFF) {
        ESP_LOGW(TAG, "ESC: invalid mode %d (max=%d)", esc_mode, FRS_ESC_OFF);
        return false;
    }
    if (frs_car_commands_locked()) {
        ESP_LOGW(TAG, "ESC refused: a link password is a factory default (#640)");
        return false;
    }

    xSemaphoreTake(s_state_mutex, portMAX_DELAY);
    if (s_pending_esc != 0xFF || s_pending_ss != 0xFF) {   // one 0x260 press sequence at a time (#642)
        ESP_LOGW(TAG, "ESC mode change refused: a 0x260 press is in progress (esc=%d, ss=%d)", s_pending_esc, s_pending_ss);
        xSemaphoreGive(s_state_mutex);
        return false;
    }
    s_pending_esc = esc_mode;
    xSemaphoreGive(s_state_mutex);

    ESP_LOGI(TAG, "ESC: creating task for mode %d", esc_mode);
    xTaskCreate(frs_esc_mode_task, "frs_esc", 2048,
                (void *)(uintptr_t)esc_mode, 5, NULL);
    return true;
}

// ── Auto start-stop (#642) ───────────────────────────────────
// The 0x260 start-stop button toggles, so a blind press could switch start-stop the wrong way. Every press here first
// reads the state from a 0x2D8 frame received AFTER the request (owner decision: no reading → nothing pressed), presses
// once only when that state differs from the one asked for, then needs a 0x2D8 frame after the press showing the bit
// flipped. Never a second press: a slow first press would be undone by it.

// Saves the start-stop choice (state + NVS), only when it changes.
static void frs_ss_save_choice(uint8_t choice) {
    xSemaphoreTake(s_state_mutex, portMAX_DELAY);
    bool changed = s_state.ss_choice != choice;
    s_state.ss_choice = choice;
    s_state.ass_kill = (choice == FRS_SS_CHOICE_OFF);
    xSemaphoreGive(s_state_mutex);
    if (changed) frs_nvs_save_ss_choice(choice);
}

static uint32_t frs_ss_frames(void) {
    xSemaphoreTake(s_state_mutex, portMAX_DELAY);
    uint32_t n = s_state.ss_frames;
    xSemaphoreGive(s_state_mutex);
    return n;
}

// Waits up to [wait_ms] for a 0x2D8 frame after [since]; true with its reading in [off].
static bool frs_ss_wait_frame(uint32_t since, int wait_ms, bool *off) {
    for (int waited = 0; waited < wait_ms; waited += FRS_DM_CONFIRM_POLL_MS) {
        vTaskDelay(pdMS_TO_TICKS(FRS_DM_CONFIRM_POLL_MS));
        xSemaphoreTake(s_state_mutex, portMAX_DELAY);
        bool fresh = s_state.ss_frames != since;
        *off = s_state.ss_off;
        xSemaphoreGive(s_state_mutex);
        if (fresh) return true;
    }
    return false;
}

// Read, press once if needed, confirm. Returns FRS_SS_RESULT_*; [fresh_wait_ms] bounds the wait for the reading.
static uint8_t frs_ss_apply(bool want_on, int fresh_wait_ms) {
    bool off;
    if (!frs_ss_wait_frame(frs_ss_frames(), fresh_wait_ms, &off)) {
        ESP_LOGW(TAG, "Start-stop: no 0x2D8 frame in %dms — state unknown, nothing pressed", fresh_wait_ms);
        return FRS_SS_RESULT_UNKNOWN;
    }
    if (off == !want_on) {
        ESP_LOGI(TAG, "Start-stop: already %s — nothing pressed", want_on ? "on" : "off");
        return FRS_SS_RESULT_ALREADY;
    }

    uint8_t tmpl[8];
    xSemaphoreTake(s_state_mutex, portMAX_DELAY);
    bool have_tmpl = s_state.frame_260_valid;
    if (have_tmpl) memcpy(tmpl, s_state.frame_260_template, 8);
    uint32_t before = s_state.ss_frames;
    xSemaphoreGive(s_state_mutex);
    if (!have_tmpl) {
        ESP_LOGW(TAG, "Start-stop: no 0x260 template yet — nothing pressed");
        return FRS_SS_RESULT_FAILED;
    }

    ESP_LOGI(TAG, "Start-stop: %s → %s, one press on 0x260", off ? "off" : "on", want_on ? "on" : "off");
    int count = FRS_ESC_SHORT_PRESS_MS / FRS_ESC_BTN_TX_INTERVAL_MS;
    if (!frs_send_button(FRS_CAN_ID_BODY_CTRL, tmpl, FRS_ASS_BTN_BYTE, FRS_ASS_BTN_BIT,
                         FRS_ESC_BTN_TX_INTERVAL_MS, count)) {
        ESP_LOGE(TAG, "Start-stop: press not sent in full");
        return FRS_SS_RESULT_FAILED;
    }

    // The flip must hold: FRS_SS_CONFIRM_FRAMES readings in a row since the press began must show the asked state. A
    // press the car counted twice (#694 saw that with a free-running burst on 0x305) flips the bit and flips it back,
    // and one matching frame alone would report it done. A reading during the press counts as the first.
    bool now_off;
    xSemaphoreTake(s_state_mutex, portMAX_DELAY);
    uint32_t since = s_state.ss_frames;
    int held = (since != before && s_state.ss_off == !want_on) ? 1 : 0;
    xSemaphoreGive(s_state_mutex);
    for (int waited = 0; held < FRS_SS_CONFIRM_FRAMES && waited < FRS_SS_CONFIRM_WAIT_MS;
         waited += FRS_DM_CONFIRM_POLL_MS) {
        if (frs_ss_wait_frame(since, FRS_DM_CONFIRM_POLL_MS, &now_off)) {
            since = frs_ss_frames();
            held = now_off == !want_on ? held + 1 : 0;
        }
    }
    bool confirmed = held >= FRS_SS_CONFIRM_FRAMES;
    if (confirmed) {
        ESP_LOGI(TAG, "Start-stop: 0x2D8 confirmed %s", want_on ? "on" : "off");
        return FRS_SS_RESULT_DONE;
    }
    ESP_LOGW(TAG, "Start-stop: 0x2D8 didn't hold the flip within %dms — no second press", FRS_SS_CONFIRM_WAIT_MS);
    return FRS_SS_RESULT_FAILED;
}

static void frs_ss_finish(uint8_t result) {
    xSemaphoreTake(s_state_mutex, portMAX_DELAY);
    s_state.ss_result = result;
    s_pending_ss = 0xFF;
    xSemaphoreGive(s_state_mutex);
}

static void frs_start_stop_task(void *arg) {
    bool want_on = (uintptr_t)arg != 0;
    frs_ss_finish(frs_ss_apply(want_on, FRS_SS_FRESH_WAIT_MS));
    vTaskDelete(NULL);
}

// Returns false while locked (#640) or while another 0x260 sequence (ESC or start-stop) is running (BUSY).
bool frs_set_start_stop(bool on) {
    if (frs_car_commands_locked()) {
        ESP_LOGW(TAG, "Start-stop refused: a link password is a factory default (#640)");
        return false;
    }
    xSemaphoreTake(s_state_mutex, portMAX_DELAY);
    if (s_pending_ss != 0xFF || s_pending_esc != 0xFF) {
        xSemaphoreGive(s_state_mutex);
        ESP_LOGW(TAG, "Start-stop refused: a 0x260 press is in progress");
        return false;
    }
    s_pending_ss = on ? 1 : 0;
    xSemaphoreGive(s_state_mutex);

    frs_ss_save_choice(on ? FRS_SS_CHOICE_ON : FRS_SS_CHOICE_OFF);   // the app's choice persists (owner, #642)
    xTaskCreate(frs_start_stop_task, "frs_ss", 2048, (void *)(uintptr_t)(on ? 1 : 0), 5, NULL);
    return true;
}

// The older start-up kill setting (killASS): true saves "keep off", false clears the saved choice. Presses nothing now;
// the drive watch applies the choice at the next drive start.
void frs_set_ass_kill(bool enabled) {
    frs_ss_save_choice(enabled ? FRS_SS_CHOICE_OFF : FRS_SS_CHOICE_NONE);
    ESP_LOGI(TAG, "Start-stop choice (killASS): %s (saved only, nothing pressed now)", enabled ? "keep off" : "none");
}

// ── Start-stop drive watch (#642, owner: the app's choice persists) ──────────────
// Once per drive, the saved choice goes through frs_ss_apply (read 0x2D8, press once only if it differs, confirm). A
// drive starts when 0x090 shows the engine running for FRS_SS_RUN_MS, after the adapter started or after 0x090 was
// silent for FRS_SS_OFF_GAP_MS. The first 0x090 frame heard after that decides: below FRS_SS_RUN_RPM (key on, before
// or while cranking) the run that follows is a new drive; at running speed the adapter restarted or went deaf
// mid-drive, so this drive is left alone, auto-stops included. An auto-stop keeps 0x090 coming, so a restart is not a
// new drive, and a console press mid-drive stands until the next one. A deaf spell that ends inside an auto-stop reads
// as key on (0x090 alone cannot tell them apart). Locked links (#640): nothing pressed that drive. Busy: tried at the
// next poll.
static bool     s_drv_armed = true;
static bool     s_drv_first = true;   // armed, and no 0x090 frame heard since: the next one decides
static uint32_t s_drv_frames, s_drv_gap_ms, s_drv_run_ms;

void frs_ss_drive_tick(void) {
    xSemaphoreTake(s_state_mutex, portMAX_DELAY);
    uint32_t frames = s_state.rpm_frames;
    uint16_t rpm = s_state.rpm;
    uint8_t choice = s_state.ss_choice;
    xSemaphoreGive(s_state_mutex);

    if (frames == s_drv_frames) {
        s_drv_run_ms = 0;
        if (s_drv_gap_ms < FRS_SS_OFF_GAP_MS) s_drv_gap_ms += FRS_SS_DRIVE_POLL_MS;
        if (s_drv_gap_ms >= FRS_SS_OFF_GAP_MS && (!s_drv_armed || !s_drv_first)) {
            s_drv_armed = true;
            s_drv_first = true;
            ESP_LOGI(TAG, "Start-stop drive watch: 0x090 silent %dms — the next engine run is a new drive", FRS_SS_OFF_GAP_MS);
        }
        return;
    }
    s_drv_frames = frames;
    s_drv_gap_ms = 0;
    if (s_drv_armed && s_drv_first) {
        s_drv_first = false;
        if (rpm >= FRS_SS_RUN_RPM) {   // the engine was already running: not a drive start
            s_drv_armed = false;
            ESP_LOGI(TAG, "Start-stop drive watch: first 0x090 reads the engine running — this drive is left alone");
            return;
        }
    }
    s_drv_run_ms = rpm >= FRS_SS_RUN_RPM ? s_drv_run_ms + FRS_SS_DRIVE_POLL_MS : 0;
    if (!s_drv_armed || s_drv_run_ms < FRS_SS_RUN_MS) return;

    if (choice == FRS_SS_CHOICE_NONE) { s_drv_armed = false; return; }
    if (frs_car_commands_locked()) {
        ESP_LOGW(TAG, "Start-stop drive watch: a link password is a factory default — nothing pressed (#640)");
        s_drv_armed = false;
        return;
    }
    xSemaphoreTake(s_state_mutex, portMAX_DELAY);
    bool busy = s_pending_ss != 0xFF || s_pending_esc != 0xFF;
    choice = s_state.ss_choice;   // read again under the claim: a request may have just saved another choice
    if (!busy && choice != FRS_SS_CHOICE_NONE) s_pending_ss = choice == FRS_SS_CHOICE_ON ? 1 : 0;
    xSemaphoreGive(s_state_mutex);
    if (busy) return;   // another 0x260 press is running: try at the next poll
    if (choice == FRS_SS_CHOICE_NONE) { s_drv_armed = false; return; }
    s_drv_armed = false;
    uint8_t r = frs_ss_apply(choice == FRS_SS_CHOICE_ON, FRS_SS_FRESH_WAIT_MS);
    frs_ss_finish(r);
    ESP_LOGI(TAG, "Start-stop drive watch: keep %s, result %d", choice == FRS_SS_CHOICE_ON ? "on" : "off", r);
}

static void frs_ss_drive_task(void *arg) {
    (void)arg;
    for (;;) {
        frs_ss_drive_tick();
        vTaskDelay(pdMS_TO_TICKS(FRS_SS_DRIVE_POLL_MS));
    }
}

// ── Launch control (NVS-only, no CAN write) ──────────────────
void frs_set_lc(bool enabled) {
    xSemaphoreTake(s_state_mutex, portMAX_DELAY);
    s_state.lc_enabled = enabled;
    xSemaphoreGive(s_state_mutex);

    frs_nvs_save_lc(enabled);
    ESP_LOGI(TAG, "Launch control: %s", enabled ? "ON" : "OFF");
}

// ── Sleep threshold ──────────────────────────────────────────
void frs_set_sleep_threshold(float volts) {
    if (volts < 10.0f || volts > 15.0f) return;
    uint16_t mv = (uint16_t)(volts * 1000.0f);

    xSemaphoreTake(s_state_mutex, portMAX_DELAY);
    s_state.sleep_threshold_mv = mv;
    xSemaphoreGive(s_state_mutex);

    frs_nvs_save_sleep_threshold(mv);
    ESP_LOGI(TAG, "Sleep threshold: %.1fV (%umV)", volts, mv);
}

// ── Boot apply task ──────────────────────────────────────────
// Waits for the CAN templates (the bus is up) and logs it. It sends no drive mode or ESC press (#628) and no ABS UDS
// probe (#643). Start-stop is the drive watch's (frs_ss_drive_tick, started by frs_boot_apply): once per drive, by
// state (#642, owner decisions). Older firmware restored the last app-set drive mode and
// ESC here — Drift and ESC Off included — pressed start-stop blind (a press toggles; the firmware reads no start-stop
// state), and sent TesterPresent + ReadDID to 0x760 while reporting the ABS module reachable whatever the answer.
// A frame reaches the car only on a request from the app.
static void frs_boot_apply_task(void *arg) {
    const int max_wait_ms = 10000;
    const int poll_ms = 200;
    int waited = 0;

    while (waited < max_wait_ms) {
        xSemaphoreTake(s_state_mutex, portMAX_DELAY);
        bool ready = s_state.frame_305_valid && s_state.frame_260_valid
                     && s_can_tx != NULL;
        xSemaphoreGive(s_state_mutex);
        if (ready) break;
        vTaskDelay(pdMS_TO_TICKS(poll_ms));
        waited += poll_ms;
    }

    xSemaphoreTake(s_state_mutex, portMAX_DELAY);
    bool f305 = s_state.frame_305_valid;
    bool f260 = s_state.frame_260_valid;
    xSemaphoreGive(s_state_mutex);

    if (!f305 || !f260) {
        ESP_LOGW(TAG, "Boot apply: templates not captured after %dms "
                 "(305=%d, 260=%d) — skipping",
                 max_wait_ms, f305, f260);
        vTaskDelete(NULL);
        return;
    }

    ESP_LOGI(TAG, "Boot apply: templates ready after %dms", waited);

    ESP_LOGI(TAG, "Boot apply: complete");
    vTaskDelete(NULL);
}

void frs_boot_apply(void) {
    xTaskCreate(frs_boot_apply_task, "frs_boot", 3072, NULL, 4, NULL);
    xTaskCreate(frs_ss_drive_task, "frs_ssdrv", 3072, NULL, 4, NULL);
}

// ── BLE command channel (AT+FRS) ─────────────────────────────
// Parses commands received via SLCAN transport (BLE, TCP, or WebSocket).
// Same handlers as REST /api/frs — second entry point for the same logic.
// cmd: null-terminated string after "AT+FRS" prefix (e.g., "?" or "=driveMode,1")
// Returns length of response written to resp_buf.
int frs_handle_at_command(const char *cmd, char *resp_buf, int resp_buf_size) {
    if (!cmd || !resp_buf || resp_buf_size < 16) {
        return 0;
    }

    // AT+FRS? → state query (same data as GET /api/frs)
    if (cmd[0] == '?') {
        frs_state_t snap = frs_get_state_copy();
        return snprintf(resp_buf, resp_buf_size,
            "+FRS:driveMode=%d,escMode=%d,lcEnabled=%s,assKill=%s,"
            "battMv=%lu,sleepMv=%u,ssState=%s,ssResult=%u,ssKeep=%s\r",
            snap.drive_mode, snap.esc_mode,
            snap.lc_enabled ? "true" : "false",
            snap.ass_kill   ? "true" : "false",
            (unsigned long)snap.battery_mv,
            (unsigned)snap.sleep_threshold_mv,
            snap.ss_frames == 0 ? "unknown" : (snap.ss_off ? "off" : "on"),
            (unsigned)snap.ss_result,
            snap.ss_choice == FRS_SS_CHOICE_ON ? "on" : snap.ss_choice == FRS_SS_CHOICE_OFF ? "off" : "none");
    }

    // AT+FRS=key,value → set command (same logic as POST /api/frs)
    if (cmd[0] != '=') {
        return snprintf(resp_buf, resp_buf_size, "+FRS:ERROR,bad syntax\r");
    }

    const char *kv = cmd + 1;  // skip '='
    const char *comma = strchr(kv, ',');
    if (!comma) {
        return snprintf(resp_buf, resp_buf_size, "+FRS:ERROR,missing value\r");
    }

    int key_len = (int)(comma - kv);
    const char *val = comma + 1;

    bool car_cmd = (key_len == 9 && strncmp(kv, "driveMode", 9) == 0) ||
                   (key_len == 7 && strncmp(kv, "escMode", 7) == 0) ||
                   (key_len == 7 && strncmp(kv, "killASS", 7) == 0) ||
                   (key_len == 9 && strncmp(kv, "startStop", 9) == 0);
    if (car_cmd && frs_car_commands_locked()) {
        return snprintf(resp_buf, resp_buf_size, "+FRS:LOCKED\r");   // #640: change the link defaults first
    }

    if (key_len == 9 && strncmp(kv, "driveMode", 9) == 0) {
        int mode = atoi(val);
        if (mode < 0 || mode > FRS_MODE_TRACK) {
            return snprintf(resp_buf, resp_buf_size, "+FRS:ERROR,invalid mode\r");
        }
        if (!frs_set_drive_mode((uint8_t)mode)) {
            return snprintf(resp_buf, resp_buf_size, "+FRS:BUSY\r");
        }
        return snprintf(resp_buf, resp_buf_size, "+FRS:OK\r");
    }

    if (key_len == 7 && strncmp(kv, "escMode", 7) == 0) {
        int mode = atoi(val);
        if (mode < 0 || mode > FRS_ESC_OFF) {
            return snprintf(resp_buf, resp_buf_size, "+FRS:ERROR,invalid escMode\r");
        }
        if (!frs_set_esc((uint8_t)mode)) {
            return snprintf(resp_buf, resp_buf_size, "+FRS:BUSY\r");   // another ESC change still running
        }
        return snprintf(resp_buf, resp_buf_size, "+FRS:OK\r");         // accepted — confirmation is CAN 0x1C0
    }

    if (key_len == 8 && strncmp(kv, "enableLC", 8) == 0) {
        bool en = (strncmp(val, "true", 4) == 0 || val[0] == '1');
        frs_set_lc(en);
        return snprintf(resp_buf, resp_buf_size, "+FRS:OK\r");
    }

    if (key_len == 7 && strncmp(kv, "killASS", 7) == 0) {
        bool en = (strncmp(val, "true", 4) == 0 || val[0] == '1');
        frs_set_ass_kill(en);
        return snprintf(resp_buf, resp_buf_size, "+FRS:OK\r");
    }

    // AT+FRS=startStop,on|off (#642): accepted = queued; the press goes out only when 0x2D8 reads the other state.
    if (key_len == 9 && strncmp(kv, "startStop", 9) == 0) {
        bool on;
        if (strncmp(val, "on", 2) == 0 || val[0] == '1') on = true;
        else if (strncmp(val, "off", 3) == 0 || val[0] == '0') on = false;
        else return snprintf(resp_buf, resp_buf_size, "+FRS:ERROR,invalid startStop\r");
        if (!frs_set_start_stop(on)) {
            return snprintf(resp_buf, resp_buf_size, "+FRS:BUSY\r");
        }
        return snprintf(resp_buf, resp_buf_size, "+FRS:OK\r");
    }

    if (key_len == 12 && strncmp(kv, "sleepVoltage", 12) == 0) {
        int mv = atoi(val);
        if (mv < 10000 || mv > 15000) {
            return snprintf(resp_buf, resp_buf_size, "+FRS:ERROR,out of range\r");
        }
        frs_set_sleep_threshold((float)mv / 1000.0f);
        return snprintf(resp_buf, resp_buf_size, "+FRS:OK\r");
    }

    return snprintf(resp_buf, resp_buf_size, "+FRS:ERROR,unknown key\r");
}

// ── Thread-safe state access ─────────────────────────────────
frs_state_t frs_get_state_copy(void) {
    frs_state_t copy;
    xSemaphoreTake(s_state_mutex, portMAX_DELAY);
    memcpy(&copy, &s_state, sizeof(frs_state_t));
    xSemaphoreGive(s_state_mutex);
    return copy;
}

// DEPRECATED: raw pointer, not thread-safe on dual-core (Pro).
// Use frs_get_state_copy() instead.
frs_state_t *frs_get_state(void) {
    return &s_state;
}
