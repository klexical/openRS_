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
# #628: start-up sends no drive mode, ESC or button command to the car (the read-only ABS UDS probe remains); the real focusrs_nvs.c runs against an in-memory NVS (stubs/nvs.h).
cc -std=c99 -Wall -Wextra -Werror -Wno-unused-parameter -I"$here/stubs" -I"$src" \
   "$here/test_boot_apply.c" "$src/focusrs.c" "$src/focusrs_esc_plan.c" "$src/focusrs_nvs.c" -o "$out/test_boot_apply"
"$out/test_boot_apply"
# build.sh names its image from the reported version (patches/fw_version.py)
python3 -m unittest -q "$here/test_fw_version.py"
rm -rf "$out"
