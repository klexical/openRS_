#include "focusrs_uds.h"
#include "focusrs.h"

#include "freertos/FreeRTOS.h"
#include "freertos/queue.h"
#include "esp_log.h"
#include <string.h>

static const char *TAG = "frs_uds";

// ── Response queue ───────────────────────────────────────────
typedef struct {
    uint8_t data[8];
    uint8_t len;
} uds_frame_t;

static QueueHandle_t s_uds_rx_queue = NULL;

void frs_uds_init(void) {
    if (!s_uds_rx_queue) {
        s_uds_rx_queue = xQueueCreate(4, sizeof(uds_frame_t));
    }
}

// ── Called from frs_parse_can_frame for 0x768 responses ──────
void frs_uds_handle_response(uint32_t can_id, const uint8_t *data, uint8_t dlc) {
    if (!s_uds_rx_queue || !data || dlc < 2) return;

    uds_frame_t frame;
    frame.len = (dlc > 8) ? 8 : dlc;
    memcpy(frame.data, data, frame.len);
    if (xQueueSend(s_uds_rx_queue, &frame, pdMS_TO_TICKS(50)) != pdTRUE) {
        ESP_LOGW(TAG, "UDS RX queue full — response dropped (id=0x%03lX)", (unsigned long)can_id);
    }
}

// ── ISO-TP single-frame send (max 7 payload bytes) ──────────
int frs_uds_send(uint32_t target_id, const uint8_t *payload, uint8_t len) {
    frs_can_tx_fn_t tx = frs_get_can_tx();
    if (!tx || !payload || len > 7 || len == 0) return -1;

    uint8_t frame[8];
    memset(frame, 0xAA, 8);  // padding
    frame[0] = len & ISOTP_SF_PCI_MASK;
    memcpy(&frame[1], payload, len);
    return tx(target_id, frame, 8, 100);
}

// ── Block for a response ─────────────────────────────────────
int frs_uds_recv(uint8_t *buf, uint32_t timeout_ms) {
    if (!s_uds_rx_queue || !buf) return 0;

    uds_frame_t frame;
    if (xQueueReceive(s_uds_rx_queue, &frame, pdMS_TO_TICKS(timeout_ms)) == pdTRUE) {
        uint8_t pci_len = frame.data[0] & ISOTP_SF_PCI_MASK;
        if (pci_len == 0 || pci_len > 7) {
            memcpy(buf, frame.data, frame.len);
            return frame.len;
        }
        memcpy(buf, &frame.data[1], pci_len);
        return pci_len;
    }
    return 0;
}
