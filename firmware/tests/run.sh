#!/bin/sh
# Host-side unit tests for focusrs logic. Compiles with the system C compiler; never builds or flashes firmware.
set -e
here=$(cd "$(dirname "$0")" && pwd)
src="$here/../components/focusrs"
out=$(mktemp -d)
cc -std=c99 -Wall -Wextra -Werror -I"$src" \
   "$here/test_esc_plan.c" "$src/focusrs_esc_plan.c" -o "$out/test_esc_plan"
"$out/test_esc_plan"
# The real focusrs.c (CAN parser → ESC task → boot ESC persistence) against host stubs for FreeRTOS / TWAI / ESP log
# (stubs/); NVS, UDS and CAN TX are stubbed in the test itself.
cc -std=c99 -Wall -Wextra -Werror -Wno-unused-parameter -I"$here/stubs" -I"$src" \
   "$here/test_esc_confirm.c" "$src/focusrs.c" "$src/focusrs_esc_plan.c" -o "$out/test_esc_confirm"
"$out/test_esc_confirm"
# #628 / #643: start-up sends no frame to the car; the real focusrs_nvs.c runs against an in-memory NVS (stubs/nvs.h).
cc -std=c99 -Wall -Wextra -Werror -Wno-unused-parameter -I"$here/stubs" -I"$src" \
   "$here/test_boot_apply.c" "$src/focusrs.c" "$src/focusrs_esc_plan.c" "$src/focusrs_nvs.c" -o "$out/test_boot_apply"
"$out/test_boot_apply"
# #644: a drive-mode press that could not be sent ends the sequence (no further presses, no confirm wait).
cc -std=c99 -Wall -Wextra -Werror -Wno-unused-parameter -I"$here/stubs" -I"$src" \
   "$here/test_dm_abort.c" "$src/focusrs.c" "$src/focusrs_esc_plan.c" -o "$out/test_dm_abort"
"$out/test_dm_abort"
# #694: the drive-mode press sequence against a model of the car's mode list (every from/to pair, Track included).
cc -std=c99 -Wall -Wextra -Werror -Wno-unused-parameter -DHOST_TWAI_CONTROL -DHOST_SEM_GIVE_HOOK -I"$here/stubs" -I"$src" \
   "$here/test_dm_press.c" "$src/focusrs.c" "$src/focusrs_esc_plan.c" -o "$out/test_dm_press"
"$out/test_dm_press"
# #642: turning the start-stop kill on saves the setting and presses nothing (a blind press toggles).
cc -std=c99 -Wall -Wextra -Werror -Wno-unused-parameter -I"$here/stubs" -I"$src" \
   "$here/test_ass_kill.c" "$src/focusrs.c" "$src/focusrs_esc_plan.c" -o "$out/test_ass_kill"
"$out/test_ass_kill"
# #642: start-stop is read from 0x2D8 before any press; one press only when it reads the other state, confirmed by the
# flip, never a second; nothing pressed without a fresh reading; the saved choice is applied once per drive by the same rule.
cc -std=c99 -Wall -Wextra -Werror -Wno-unused-parameter -I"$here/stubs" -I"$src" \
   "$here/test_start_stop.c" "$src/focusrs.c" "$src/focusrs_esc_plan.c" -o "$out/test_start_stop"
"$out/test_start_stop"
# #640: car commands are refused while a link password is a factory default (or the check isn't registered).
cc -std=c99 -Wall -Wextra -Werror -Wno-unused-parameter -I"$here/stubs" -I"$src" \
   "$here/test_links_locked.c" "$src/focusrs.c" "$src/focusrs_esc_plan.c" -o "$out/test_links_locked"
"$out/test_links_locked"
# build.sh names its image from the reported version (patches/fw_version.py)
python3 -m unittest -q "$here/test_fw_version.py"
# #640: the patched config server registers the link check and refuses car commands over REST while it is locked
python3 -m unittest -q "$here/test_link_lock_patch.py"
rm -rf "$out"
