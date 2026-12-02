#!/usr/bin/env python3
"""
apply_patches.py — applies openrs-fw modifications to a cloned wican-fw tree.

Usage:
  python3 apply_patches.py <path-to-wican-fw> [--target usb|pro]

Supports two build targets via device profiles:
  usb  — WiCAN USB-C3 (ESP32-C3), wican-fw v4.20u  [default]
  pro  — WiCAN Pro (ESP32-S3), wican-fw v4.48p      [PENDING HW TEST]

Common patches (both targets):
  1. wifi_network.c   — AP SSID prefix: WiCAN_ → openRS_
  2. config_server.c  — AP password default: @meatpi# → openrs_2026
  3. config_server.c  — #include "focusrs.h"
  4. config_server.c  — Add /api/frs GET+POST endpoint (token-authenticated)
  5. config_server.c  — Register /api/frs URI handlers
  6. slcan.c          — OPENRS? probe in slcan_parse_str (all transports)
  7. slcan.c          — #include "focusrs.h"
  8. slcan.c          — AT+FRS command handler in slcan_parse_str (BLE command channel)
  9. main.c           — #include "focusrs.h"
 10. main.c           — frs_init() call after nvs_flash_init() in app_main
 11. main.c           — frs_parse_can_frame() call in can_rx_task
 12. main/CMakeLists  — add focusrs to REQUIRES

USB-only patches:
 13. config_server.c  — OPENRS? WebSocket probe (xQueueSend intercept)
 14. main.c           — openrs_can_tx shim + frs_set_can_tx_fn() registration

Pro-only patches:
  (same CAN TX shim as USB — wc_mdns_init anchor confirmed in v4.48p)
"""

OPENRS_FW_VERSIONS = {
    "usb": "USB v1.63-rc.1",
    "pro": "PRO v1.4-rc.1",
}
OPENRS_FW_VERSION = None  # set per-target in main()

import sys
import os
import re
import argparse
import importlib

# ── Utilities ────────────────────────────────────────────────────────────────

def read(path):
    with open(path, "r", encoding="utf-8") as f:
        return f.read()

def write(path, content):
    with open(path, "w", encoding="utf-8") as f:
        f.write(content)
    print(f"  patched: {os.path.basename(path)}")

def replace_once(content, old, new, label):
    if old not in content:
        print(f"  WARNING: could not find patch target '{label}' — skipping")
        return content
    return content.replace(old, new, 1)

def load_profile(target):
    """Import and return the device profile dict for the given target."""
    script_dir = os.path.dirname(os.path.abspath(__file__))
    profiles_dir = os.path.join(script_dir, "profiles")
    sys.path.insert(0, profiles_dir)
    try:
        mod = importlib.import_module(target)
        return mod.PROFILE
    except ModuleNotFoundError:
        print(f"ERROR: no profile found for target '{target}'")
        print(f"  Available profiles: {', '.join(f[:-3] for f in os.listdir(profiles_dir) if f.endswith('.py') and f != '__init__.py')}")
        sys.exit(1)

# ── Common patches (all targets) ────────────────────────────────────────────

def patch_wifi_network(base):
    """Change AP SSID prefix from WiCAN_ to openRS_.

    USB: the sprintf lives in wifi_network.c.
    Pro: the sprintf moved to main.c in newer firmware.
    """
    SSID_OLD = '"WiCAN_%02x%02x%02x%02x%02x%02x"'
    SSID_NEW = '"openRS_%02x%02x%02x%02x%02x%02x"'

    for fname in ["wifi_network.c", "main.c"]:
        path = os.path.join(base, "main", fname)
        c = read(path)
        if SSID_OLD in c:
            c = c.replace(SSID_OLD, SSID_NEW, 1)
            write(path, c)
            print(f"  patched: {fname} (AP SSID prefix)")
            return
    print("  WARNING: could not find AP SSID format string in wifi_network.c or main.c")

def patch_config_server(base):
    """Add focusrs include, AP password change, and /api/frs REST endpoints."""
    path = os.path.join(base, "main", "config_server.c")
    c = read(path)

    if '\\"@meatpi#\\"' in c:
        c = c.replace('\\"@meatpi#\\"', '\\"openrs_2026\\"', 1)
        print("  patched: AP password default (escaped C string)")
    elif '"@meatpi#"' in c:
        c = c.replace('"@meatpi#"', '"openrs_2026"', 1)
        print("  patched: AP password default (literal)")
    else:
        print("  WARNING: could not find @meatpi# default password")

    FRS_INCLUDE = '#include "focusrs.h"'
    if FRS_INCLUDE not in c:
        c = replace_once(c,
            '#include "autopid.h"',
            '#include "autopid.h"\n#include "focusrs.h"',
            "focusrs include in config_server")

    FRS_HANDLER = r"""
/* Factory link defaults (#640): openRS_'s AP password (patched in above), upstream's AP password and BLE PIN. */
#define OPENRS_AP_PASS_DEFAULT   "openrs_2026"
#define UPSTREAM_AP_PASS_DEFAULT "@meatpi#"
#define UPSTREAM_BLE_PIN_DEFAULT 123456

/* ── openrs-fw: Focus RS state endpoint ──────────────────────────────────
 * GET  /api/frs  → JSON with drive mode, ESC, battery, sleep threshold
 * POST /api/frs  → body: {"driveMode":0-3} {"escMode":0-2} {"enableLC":true} {"killASS":true} {"sleepVoltage":11500}
 *                  {"startStop":false|true}  (#642: read 0x2D8, press once only if it reads the other state)
 */
static esp_err_t frs_get_handler(httpd_req_t *req)
{
    frs_state_t snap = frs_get_state_copy();
    frs_state_t *s = &snap;
    char json[512];
    snprintf(json, sizeof(json),
        "{\"driveMode\":%d,\"escMode\":%d,"
        "\"lcEnabled\":%s,\"assKill\":%s,\"battMv\":%lu,\"sleepMv\":%u,"
        "\"canTxErrors\":%d,\"canBusOff\":%s,\"ssState\":\"%s\",\"ssResult\":%u,\"ssKeep\":\"%s\"}",
        s->drive_mode, s->esc_mode,
        s->lc_enabled ? "true" : "false",
        s->ass_kill   ? "true" : "false",
        (unsigned long)s->battery_mv,
        (unsigned)s->sleep_threshold_mv,
        s->can_tx_errors,
        s->can_bus_off    ? "true" : "false",
        s->ss_frames == 0 ? "unknown" : (s->ss_off ? "off" : "on"),
        (unsigned)s->ss_result,
        s->ss_choice == FRS_SS_CHOICE_ON ? "on" : s->ss_choice == FRS_SS_CHOICE_OFF ? "off" : "none");
    httpd_resp_set_type(req, "application/json");
    return httpd_resp_send(req, json, strlen(json));
}

/* #640 (owner decision "lock the links"): every adapter ships with the same published Wi-Fi password and Bluetooth PIN,
 * and anyone on either link could command the car. focusrs refuses car commands while this returns true: the AP
 * password is still openRS_'s or upstream's default, or the BLE PIN is upstream's default or outside 1–999999. */
static bool openrs_link_defaults(void)
{
    if (strcmp(device_config.ap_pass, OPENRS_AP_PASS_DEFAULT) == 0) return true;
    if (strcmp(device_config.ap_pass, UPSTREAM_AP_PASS_DEFAULT) == 0) return true;
    /* Read the stored PIN here rather than through upstream's helper, so an out-of-range value counts as locked
     * whatever that helper returns for it. */
    long pin = atol(device_config.ble_pass);
    return pin <= 0 || pin > 999999 || pin == UPSTREAM_BLE_PIN_DEFAULT;
}

static esp_err_t frs_post_handler(httpd_req_t *req)
{
    char buf[512] = {0};
    int  received = httpd_req_recv(req, buf, sizeof(buf) - 1);
    if (received <= 0) {
        httpd_resp_send_500(req);
        return ESP_FAIL;
    }
    buf[received] = '\0';
    cJSON *root = cJSON_Parse(buf);
    if (!root) {
        httpd_resp_send_err(req, HTTPD_400_BAD_REQUEST, "Invalid JSON");
        return ESP_FAIL;
    }
    /* Require {"token":"openrs"} in every POST for basic access control. */
    cJSON *tok = cJSON_GetObjectItem(root, "token");
    if (!tok || !cJSON_IsString(tok) || strcmp(tok->valuestring, "openrs") != 0) {
        cJSON_Delete(root);
        httpd_resp_send_err(req, HTTPD_403_FORBIDDEN, "Missing or invalid token");
        return ESP_FAIL;
    }
    cJSON *item;
    bool busy = false;
    /* #640: drive mode, ESC, the start-stop kill and start-stop are refused while a link default is in place. */
    if ((cJSON_GetObjectItem(root, "driveMode") || cJSON_GetObjectItem(root, "escMode") ||
         cJSON_GetObjectItem(root, "killASS") || cJSON_GetObjectItem(root, "startStop")) && frs_car_commands_locked()) {
        cJSON_Delete(root);
        return httpd_resp_send(req, "{\"ok\":false,\"locked\":true}", 26);
    }
    if ((item = cJSON_GetObjectItem(root, "driveMode")) && cJSON_IsNumber(item)) {
        if (!frs_set_drive_mode((uint8_t)item->valueint))
            busy = true;
    }
    if ((item = cJSON_GetObjectItem(root, "escMode")) && cJSON_IsNumber(item)) {
        if (!frs_set_esc((uint8_t)item->valueint))   /* another ESC change running (#125) */
            busy = true;
    }
    if ((item = cJSON_GetObjectItem(root, "enableLC")) && cJSON_IsBool(item))
        frs_set_lc(cJSON_IsTrue(item));
    if ((item = cJSON_GetObjectItem(root, "killASS")) && cJSON_IsBool(item))
        frs_set_ass_kill(cJSON_IsTrue(item));
    if ((item = cJSON_GetObjectItem(root, "startStop")) && cJSON_IsBool(item)) {
        if (!frs_set_start_stop(cJSON_IsTrue(item)))   /* another 0x260 press running (#642) */
            busy = true;
    }
    if ((item = cJSON_GetObjectItem(root, "sleepVoltage")) && cJSON_IsNumber(item))
        frs_set_sleep_threshold((float)(item->valuedouble / 1000.0));
    cJSON_Delete(root);
    if (busy)
        return httpd_resp_send(req, "{\"ok\":false,\"busy\":true}", 24);
    return httpd_resp_send(req, "{\"ok\":true}", 11);
}

static const httpd_uri_t frs_get_uri = {
    .uri      = "/api/frs",
    .method   = HTTP_GET,
    .handler  = frs_get_handler,
    .user_ctx = NULL
};
static const httpd_uri_t frs_post_uri = {
    .uri      = "/api/frs",
    .method   = HTTP_POST,
    .handler  = frs_post_handler,
    .user_ctx = NULL
};
/* ─────────────────────────────────────────────────────────────────────── */

"""
    # Insert handler code before the first function that references it.
    # USB: handlers are registered inside config_server_init().
    # Pro: handlers are registered in a separate register_server_uris() that
    #      appears earlier in the file, so we must insert before that instead.
    TARGET_FN_PRO = "static void register_server_uris(void)"
    TARGET_FN_USB = "static httpd_handle_t config_server_init("
    if FRS_HANDLER.strip()[:30] not in c:
        if TARGET_FN_PRO in c:
            c = c.replace(TARGET_FN_PRO, FRS_HANDLER + TARGET_FN_PRO, 1)
            print("  patched: /api/frs handler inserted (before register_server_uris)")
        elif TARGET_FN_USB in c:
            c = c.replace(TARGET_FN_USB, FRS_HANDLER + TARGET_FN_USB, 1)
            print("  patched: /api/frs handler inserted (before config_server_init)")
        else:
            print("  WARNING: could not find insertion point — /api/frs handler NOT inserted")
    elif FRS_HANDLER.strip()[:30] in c:
        print("  skipped: /api/frs handler already present")

    REGISTER_TARGET = "httpd_register_uri_handler(server, &scan_available_pids_uri);"
    FRS_REGISTER = (
        "httpd_register_uri_handler(server, &scan_available_pids_uri);\n"
        "    httpd_register_uri_handler(server, &frs_get_uri);\n"
        "    httpd_register_uri_handler(server, &frs_post_uri);\n"
        "    frs_set_link_defaults_fn(openrs_link_defaults);"
    )
    FRS_REGISTERED_MARKER = "httpd_register_uri_handler(server, &frs_get_uri)"
    if REGISTER_TARGET in c and FRS_REGISTERED_MARKER not in c:
        c = c.replace(REGISTER_TARGET, FRS_REGISTER, 1)
        print("  patched: /api/frs handlers registered")
    elif FRS_REGISTERED_MARKER in c:
        print("  skipped: /api/frs handlers already registered")
    else:
        print("  WARNING: registration anchor not found — handlers NOT registered")

    write(path, c)

def patch_slcan_probe(base):
    """Insert OPENRS? probe into slcan_parse_str() — works for all transports.

    The actual function signature in wican-fw is:
      char* slcan_parse_str(uint8_t *buf, uint8_t len, twai_message_t *frame, QueueHandle_t *q)

    The slcan_response function pointer (set during slcan_init) is used to send
    the reply back to whichever transport originated the message (TCP or WS).
    """
    path = os.path.join(base, "main", "slcan.c")
    if not os.path.exists(path):
        print("  WARNING: slcan.c not found — SLCAN probe NOT inserted")
        return
    c = read(path)

    MARKER = "OPENRS_SLCAN_PROBE"
    if MARKER in c:
        print("  skipped: SLCAN OPENRS? probe already present")
        return

    # The probe intercepts at the top of slcan_parse_str, before the existing
    # buffer copy and command parsing. Uses the slcan_response callback to reply
    # back to the originating transport (TCP socket or WebSocket frame).
    # USB signature: slcan_response(char*, uint32_t, QueueHandle_t*)  — 3 args
    # Pro signature: slcan_response(char*, uint32_t, QueueHandle_t*, char*)  — 4 args
    has_4arg = "char* cmd_str" in c or ("slcan_response" in c and "q, NULL)" in c)
    response_call = (
        '            slcan_response((char *)reply, strlen(reply), q, NULL);\n'
        if has_4arg else
        '            slcan_response((char *)reply, strlen(reply), q);\n'
    )
    PROBE_CODE = (
        '\n    /* ' + MARKER + ': firmware identity probe ──────────────────────────\n'
        '     * Android app sends "OPENRS?\\r" after connecting. Intercept here\n'
        '     * before the SLCAN parser so it works over any transport (TCP/WS). */\n'
        '    if (len >= 7 && strncmp((char *)buf, "OPENRS?", 7) == 0) {\n'
        '        const char *reply = "OPENRS:' + OPENRS_FW_VERSION + '\\r\\n";\n'
        '        if (slcan_response != NULL) {\n'
        + response_call +
        '        }\n'
        '        return NULL;\n'
        '    }\n'
    )

    # Match the function body opening. The signature is stable across v4.20u and v4.48p.
    ANCHOR = "char* slcan_parse_str(uint8_t *buf, uint8_t len, twai_message_t *frame, QueueHandle_t *q)\n{"
    ALT_ANCHOR = "char* slcan_parse_str(uint8_t *buf, uint8_t len, twai_message_t *frame, QueueHandle_t *q) {"

    for anchor in [ANCHOR, ALT_ANCHOR]:
        if anchor in c:
            replacement = anchor + PROBE_CODE
            c = c.replace(anchor, replacement, 1)
            write(path, c)
            return

    print("  WARNING: slcan_parse_str() anchor not found in slcan.c "
          "— OPENRS? probe NOT inserted. Check wican-fw source version.")

def patch_slcan_frs_command(base):
    """Insert AT+FRS command handler in slcan_parse_str() — BLE command channel.

    Intercepts AT+FRS=key,value and AT+FRS? commands before the SLCAN parser.
    Routes to frs_handle_at_command() in the focusrs component. Works over all
    transports (BLE, TCP, WebSocket) since it's in the shared SLCAN path.
    """
    path = os.path.join(base, "main", "slcan.c")
    if not os.path.exists(path):
        print("  WARNING: slcan.c not found — AT+FRS command NOT inserted")
        return
    c = read(path)

    MARKER = "OPENRS_FRS_COMMAND"
    if MARKER in c:
        print("  skipped: AT+FRS command handler already present")
        return

    # 1. Add focusrs.h include if not present
    FRS_INC = '#include "focusrs.h"'
    if FRS_INC not in c:
        for inc_anchor in ['#include "can.h"', '#include "slcan.h"']:
            if inc_anchor in c:
                c = c.replace(inc_anchor, inc_anchor + '\n' + FRS_INC, 1)
                print("  patched: slcan.c (focusrs.h include)")
                break
        else:
            print("  WARNING: could not find include anchor in slcan.c for focusrs.h")
    else:
        print("  skipped: focusrs.h already included in slcan.c")

    # 2. Insert AT+FRS interception in slcan_parse_str
    # Detect callback signature (3-arg USB vs 4-arg Pro)
    has_4arg = "char* cmd_str" in c or ("slcan_response" in c and "q, NULL)" in c)
    response_call = (
        '            slcan_response(resp, (uint32_t)resp_len, q, NULL);\n'
        if has_4arg else
        '            slcan_response(resp, (uint32_t)resp_len, q);\n'
    )

    FRS_CODE = (
        '\n    /* ' + MARKER + ': BLE command channel ─────────────────────────────\n'
        '     * App sends "AT+FRS=key,value\\r" or "AT+FRS?\\r" over any transport.\n'
        '     * Routes to focusrs component — same handlers as REST /api/frs. */\n'
        '    if (len >= 7 && strncmp((char *)buf, "AT+FRS", 6) == 0) {\n'
        '        char at_cmd[64];\n'
        '        int at_len = (int)len - 6;\n'
        "        for (int j = 6; j < len; j++) {\n"
        "            if (buf[j] == '\\r') { at_len = j - 6; break; }\n"
        "        }\n"
        '        if (at_len >= (int)sizeof(at_cmd)) at_len = (int)sizeof(at_cmd) - 1;\n'
        '        memcpy(at_cmd, &buf[6], at_len);\n'
        "        at_cmd[at_len] = '\\0';\n"
        '        char resp[256];\n'
        '        int resp_len = frs_handle_at_command(at_cmd, resp, sizeof(resp));\n'
        '        if (resp_len > 0 && slcan_response != NULL) {\n'
        + response_call +
        '        }\n'
        '        return NULL;\n'
        '    }\n'
    )

    # Insert after the OPENRS_SLCAN_PROBE block if present, otherwise at function start
    if "OPENRS_SLCAN_PROBE" in c:
        # Find the end of the OPENRS probe's if-block: "return NULL;\n    }\n"
        probe_idx = c.index("OPENRS_SLCAN_PROBE")
        block_end_str = "return NULL;\n    }\n"
        block_end = c.index(block_end_str, probe_idx)
        insert_pos = block_end + len(block_end_str)
        c = c[:insert_pos] + FRS_CODE + c[insert_pos:]
        write(path, c)
    else:
        # No OPENRS probe — insert at function body start
        ANCHOR = "char* slcan_parse_str(uint8_t *buf, uint8_t len, twai_message_t *frame, QueueHandle_t *q)\n{"
        ALT_ANCHOR = "char* slcan_parse_str(uint8_t *buf, uint8_t len, twai_message_t *frame, QueueHandle_t *q) {"
        for anchor in [ANCHOR, ALT_ANCHOR]:
            if anchor in c:
                c = c.replace(anchor, anchor + FRS_CODE, 1)
                write(path, c)
                return
        print("  WARNING: slcan_parse_str() anchor not found — AT+FRS command NOT inserted")

def patch_main_common(base):
    """Apply common main.c patches: focusrs include, init, CAN RX hook."""
    path = os.path.join(base, "main", "main.c")
    c = read(path)

    # 1. focusrs include — anchor differs between firmware versions
    FRS_INC = '#include "focusrs.h"'
    if FRS_INC not in c:
        for inc_anchor in ['#include "debug_logs_config.h"', '#include "debug_logs.h"',
                           '#include "config_server.h"']:
            if inc_anchor in c:
                c = c.replace(inc_anchor, inc_anchor + '\n' + FRS_INC, 1)
                print(f"  patched: focusrs.h include (after {inc_anchor})")
                break
        else:
            print("  WARNING: could not find include anchor for focusrs.h")

    # 2. frs_init() after nvs_flash_init block in app_main
    # USB: ESP_ERROR_CHECK(nvs_flash_init());
    # Pro: uses ret = nvs_flash_init() + ESP_ERROR_CHECK(ret);
    if "frs_init();" not in c:
        for init_anchor in ["ESP_ERROR_CHECK(nvs_flash_init());", "ESP_ERROR_CHECK(ret);"]:
            pattern = r'(void\s+app_main\s*\(void\)\s*\{.*?)(' + re.escape(init_anchor) + r')'
            c_new, n = re.subn(pattern, r'\1' + init_anchor + r'\n    frs_init();',
                               c, count=1, flags=re.DOTALL)
            if n > 0:
                c = c_new
                print(f"  patched: frs_init() after {init_anchor}")
                break
        else:
            print("  WARNING: could not find nvs init anchor in app_main — frs_init() NOT inserted")

    # 3. frs_parse_can_frame in can_rx_task
    RX_ANCHOR = "process_led(1);"
    FRS_PARSE = (
        "process_led(1);\n\n"
        "                 // openrs-fw: decode Focus RS CAN frames\n"
        "                 frs_parse_can_frame(rx_msg.identifier, rx_msg.data, rx_msg.data_length_code);"
    )
    if "frs_parse_can_frame" not in c:
        c = replace_once(c, RX_ANCHOR, FRS_PARSE, "frs_parse_can_frame() in can_rx_task")

    write(path, c)
    return c

def patch_cmake(base):
    """Add focusrs to the REQUIRES list in main/CMakeLists.txt."""
    path = os.path.join(base, "main", "CMakeLists.txt")
    c = read(path)
    if "focusrs" not in c:
        # Match the closing paren of set(requires ...) — handles both single-line
        # (USB: "filesystem)") and multi-line (Pro: "ws_server\n)") formats.
        c_new, n = re.subn(
            r'(set\(requires\b.*?)\)',
            r'\1    focusrs\n)',
            c, count=1, flags=re.DOTALL
        )
        if n > 0:
            c = c_new
            print("  patched: CMakeLists.txt (focusrs added to requires)")
        else:
            print("  WARNING: could not patch CMakeLists.txt set(requires ...) — focusrs NOT added")
    else:
        print("  skipped: focusrs already in CMakeLists.txt")
    write(path, c)

# ── USB-only patches ─────────────────────────────────────────────────────────

def patch_ws_probe(base, profile):
    """Insert OPENRS? probe into the WebSocket handler (USB only).

    The WiCAN USB uses WebSocket SLCAN. This intercepts the probe in the
    ws_handler before xQueueSend so it never reaches the SLCAN task.
    The Pro does NOT have this anchor — it uses the universal slcan.c probe.
    """
    if not profile["has_ws_probe"]:
        print("  skipped: WebSocket probe not applicable for target '%s'" % profile["name"])
        return

    anchor = profile["anchors"]["ws_probe_queue"]
    if anchor is None:
        print("  skipped: no WS probe anchor for target '%s'" % profile["name"])
        return

    path = os.path.join(base, "main", "config_server.c")
    c = read(path)

    PROBE_CODE = (
        '\n    /* openrs-fw: firmware identity probe ─────────────────────────────────\n'
        '     * Android app sends "OPENRS?\\r" on connect; reply before queuing.\n'
        '     */\n'
        '    if (ws_pkt.payload != NULL && ws_pkt.len >= 7 &&\n'
        '        strncmp((char *)ws_pkt.payload, "OPENRS?", 7) == 0) {\n'
        '        const char *reply = "OPENRS:' + OPENRS_FW_VERSION + '\\r\\n";\n'
        '        httpd_ws_frame_t rpl;\n'
        '        memset(&rpl, 0, sizeof(rpl));\n'
        '        rpl.final      = true;\n'
        '        rpl.type       = HTTPD_WS_TYPE_TEXT;\n'
        '        rpl.payload    = (uint8_t *)reply;\n'
        '        rpl.len        = strlen(reply);\n'
        '        httpd_ws_send_frame(req, &rpl);\n'
        '        free(buf);\n'
        '        return ESP_OK;\n'
        '    }\n'
    )

    MARKER = "OPENRS?"
    if MARKER in c:
        print("  skipped: OPENRS? probe handler already present")
    elif anchor in c:
        c = c.replace(anchor, PROBE_CODE + "    " + anchor, 1)
        write(path, c)
    else:
        print("  WARNING: xQueueSend anchor not found in config_server.c "
              "— OPENRS? probe NOT inserted. Check wican-fw source version.")

def patch_can_tx(base, profile):
    """Insert the CAN TX shim and register it in app_main.

    The anchor for registration differs between USB (wc_mdns_init) and Pro
    (TBD — pending hardware). If the profile has no anchor, the patch is skipped
    and CAN write features won't be available until the anchor is identified.
    """
    if not profile["has_can_tx"]:
        print("  skipped: CAN TX registration not available for target '%s' (anchor TBD)" % profile["name"])
        return

    anchor = profile["anchors"]["can_tx_register"]
    replacement = profile["anchors"]["can_tx_register_replacement"]
    if anchor is None or replacement is None:
        print("  skipped: CAN TX anchor not defined for target '%s'" % profile["name"])
        return

    path = os.path.join(base, "main", "main.c")
    c = read(path)

    CAN_TX_FN = (
        "\n/* openrs-fw: CAN TX shim for focusrs component */\n"
        "static int openrs_can_tx(uint32_t id, const uint8_t *data, uint8_t dlc, uint32_t tms)\n"
        "{\n"
        "    twai_message_t msg;\n"
        "    memset(&msg, 0, sizeof(msg));\n"
        "    msg.identifier      = id;\n"
        "    msg.data_length_code = (dlc > 8) ? 8 : dlc;\n"
        "    memcpy(msg.data, data, msg.data_length_code);\n"
        "    return (int)can_send(&msg, pdMS_TO_TICKS(tms));\n"
        "}\n"
    )

    if "openrs_can_tx" not in c:
        c = replace_once(c, "void app_main(void)", CAN_TX_FN + "void app_main(void)", "openrs_can_tx function")
        c = replace_once(c, anchor, replacement, "frs_set_can_tx_fn() registration")
        write(path, c)
    else:
        print("  skipped: openrs_can_tx already present in main.c")

def patch_upstream_bugfixes(base):
    """Fix upstream wican-fw bugs that cause build failures."""

    # 1. dev_status.c: missing #include <string.h> (needed for memset)
    path = os.path.join(base, "main", "dev_status.c")
    if os.path.exists(path):
        c = read(path)
        if '#include <string.h>' not in c and '#include <stdio.h>' in c:
            c = c.replace('#include <stdio.h>', '#include <stdio.h>\n#include <string.h>', 1)
            write(path, c)
            print("  patched: dev_status.c (missing string.h)")
        else:
            print("  skipped: dev_status.c already has string.h or not applicable")

    # 2. autopid.h: missing FreeRTOS includes for SemaphoreHandle_t / QueueHandle_t
    autopid_h = os.path.join(base, "components", "autopid", "autopid.h")
    if os.path.exists(autopid_h):
        c = read(autopid_h)
        if 'freertos/FreeRTOS.h' not in c and '#include <esp_err.h>' in c:
            c = c.replace(
                '#include <esp_err.h>',
                '#include <esp_err.h>\n'
                '#include "freertos/FreeRTOS.h"\n'
                '#include "freertos/semphr.h"\n'
                '#include "freertos/queue.h"',
                1
            )
            write(autopid_h, c)
            print("  patched: autopid.h (missing FreeRTOS includes)")
        else:
            print("  skipped: autopid.h already has FreeRTOS includes")

    # 3. cert_manager_http.c: chmod() not available on ESP-IDF (no POSIX perms)
    cert_http = os.path.join(base, "components", "cert_manager", "cert_manager_http.c")
    if os.path.exists(cert_http):
        c = read(cert_http)
        if 'chmod(path,0600)' in c:
            c = c.replace('chmod(path,0600);',
                          '// chmod not available on ESP-IDF (no POSIX permissions)', 1)
            write(cert_http, c)
            print("  patched: cert_manager_http.c (removed chmod call)")
        else:
            print("  skipped: cert_manager_http.c already patched or no chmod call")

    # 4. Disable MBEDTLS_FATAL_WARNINGS — mbedtls sets -Werror on CMAKE_C_FLAGS
    #    which poisons *all* components globally, turning upstream warnings into
    #    fatal errors. Must be set before project() in the top-level CMakeLists.
    top_cmake = os.path.join(base, "CMakeLists.txt")
    if os.path.exists(top_cmake):
        c = read(top_cmake)
        if 'MBEDTLS_FATAL_WARNINGS' not in c:
            c = c.replace(
                'project(',
                '# openrs-fw: disable mbedtls -Werror (pollutes CMAKE_C_FLAGS globally)\n'
                'set(MBEDTLS_FATAL_WARNINGS OFF CACHE BOOL "" FORCE)\n\n'
                'project(',
                1
            )
            write(top_cmake, c)
            print("  patched: CMakeLists.txt (disabled MBEDTLS_FATAL_WARNINGS)")
        else:
            print("  skipped: CMakeLists.txt already has MBEDTLS_FATAL_WARNINGS override")

    # 5. Upstream prints uint32_t with %u (long unsigned int on ESP-IDF 5.x), and IDF's -Werror=all turns each into a
    #    build error: autopid.c and main/sync_sys_time.c on the Pro tag (#651). Keep the warnings, drop the error,
    #    build-wide. Compile flags only: no code is changed. focusrs sets -Werror=format again for its own code.
    if os.path.exists(top_cmake):
        c = read(top_cmake)
        if '-Wno-error=format' not in c:
            c = c.replace(
                'project(',
                '# openrs-fw: upstream %u for uint32_t; warn, do not fail the build (#651)\n'
                'idf_build_set_property(COMPILE_OPTIONS "-Wno-error=format" APPEND)\n\n'
                'project(',
                1
            )
            write(top_cmake, c)
            print("  patched: CMakeLists.txt (-Wno-error=format for upstream code)")
        else:
            print("  skipped: CMakeLists.txt already has -Wno-error=format")

# ── Entry point ──────────────────────────────────────────────────────────────

def reported_version(target, build_stamp=""):
    """The version the firmware reports in its OPENRS: reply: the release name, then the build stamp if there is one.
    The stamp goes into a C string literal, so only fw_version.STAMP's form is accepted (fw_version.reported)."""
    import fw_version
    return fw_version.reported(OPENRS_FW_VERSIONS[target], build_stamp)


def main():
    parser = argparse.ArgumentParser(
        description="Apply openrs-fw patches to a cloned wican-fw tree."
    )
    parser.add_argument("base", help="Path to the cloned wican-fw directory")
    parser.add_argument(
        "--target", default="usb", choices=["usb", "pro"],
        help="Build target: usb (WiCAN USB-C3, default) or pro (WiCAN Pro)"
    )
    parser.add_argument(
        "--build-stamp", default="",
        help="Appended to the release name in the version the firmware reports, e.g. +42.g1a2b3c4 "
             "(fw_version.py --stamp; build.sh passes it). Empty: the release name alone."
    )
    args = parser.parse_args()

    base = args.base
    if not os.path.isdir(base):
        print(f"ERROR: directory not found: {base}")
        sys.exit(1)

    profile = load_profile(args.target)

    global OPENRS_FW_VERSION
    OPENRS_FW_VERSION = reported_version(args.target, args.build_stamp)

    if not profile["verified"]:
        print(f"\n  *** WARNING: target '{args.target}' is UNVERIFIED ***")
        print(f"  *** Patches may fail — verify with actual hardware ***\n")

    print(f"\nApplying openrs-fw patches to: {base}")
    print(f"Target: {profile['description']} (wican-fw {profile['wican_tag']})")
    print(f"Firmware version: {OPENRS_FW_VERSION}\n")

    # Patch focusrs.h with the target-specific version string
    focusrs_h = os.path.join(base, "components", "focusrs", "focusrs.h")
    if os.path.isfile(focusrs_h):
        h = read(focusrs_h)
        h = re.sub(
            r'#define\s+OPENRS_FW_VERSION\s+"[^"]+"',
            f'#define OPENRS_FW_VERSION   "{OPENRS_FW_VERSION}"',
            h,
        )
        write(focusrs_h, h)
        print(f"  focusrs.h: OPENRS_FW_VERSION = \"{OPENRS_FW_VERSION}\"")

    # Common patches (all targets)
    print("[1/9] WiFi network...")
    patch_wifi_network(base)

    print("[2/9] Config server (REST API, password, includes)...")
    patch_config_server(base)

    print("[3/9] SLCAN probe (universal, all transports)...")
    patch_slcan_probe(base)

    print("[4/9] SLCAN FRS command (BLE command channel)...")
    patch_slcan_frs_command(base)

    print("[5/9] WebSocket probe (transport-specific)...")
    patch_ws_probe(base, profile)

    print("[6/9] Main (focusrs init, CAN RX hook)...")
    patch_main_common(base)

    print("[7/9] CAN TX shim (write support)...")
    patch_can_tx(base, profile)

    print("[8/9] CMakeLists (focusrs dependency)...")
    patch_cmake(base)

    print("[9/9] Upstream bugfixes...")
    patch_upstream_bugfixes(base)

    print(f"\nAll patches applied for target '{profile['name']}'.")
    if not profile["verified"]:
        print("  NOTE: This target is unverified. Build may succeed but flash testing required.")
    print()

if __name__ == "__main__":
    main()
