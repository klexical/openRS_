#!/usr/bin/env bash
# test-demo-smoke.sh — checks demo-smoke.sh, the label-started emulator smoke (.github/workflows/emulator-smoke.yml): the
# Play Store is disabled first, the APK installs with its permissions granted and the device's copy must hash like the
# APK, the log is cleared BEFORE the cold start into demo, demo is paused before each UI read, What's New is closed by
# its GOT IT, each tab is tapped at the centre its dump node gives and must then read selected with the DEMO label, every
# demo scenario and trip preview is sent, and the run fails on a restarted or missing process, a fatal exception in the
# log, another app's resumed activity, a missing DEMO label, a tab that does not select, a dump that never reads, a hash
# mismatch or an adb call that does not answer, each with a message naming the step. A failure's crash lines drop any
# line naming a key and redact key-shaped values. A fake adb answers from generated dumps (system bar nodes included, as
# `uiautomator dump` gives every window) and records the order of calls; each of the four log checks fails alone, a
# failed log or UI read prints none of what it read, and the end's resumed-activity check and a What's New that stays
# are caught. The frame timing (#520) resets and reads gfxinfo on DRIVE and on TRIP's 3,600-point recording and never
# fails the run; the opening per app task (#213) shows none on a resume from Home and one for a new task in the same
# process, read from the startup trace, with exact interval counts and incomplete evidence rejected; SMOKE_SHOTS_DIR takes one PNG per tab, scenario and preview and refuses a non-PNG. Also checks
# demo-smoke-ui.py on its own, and the workflow's shape (label-only start, read-only token, no secret, only the
# screenshots uploaded for 7 days, no credentials kept, its steps in order).
# The separate log-read diagnostic exercises the failure/fallback split without weakening the ordinary smoke:
# exit 3 is diagnostic complete, exit 4 is inconclusive, positive crash evidence fails even on partial reads.
# Run from anywhere: bash android/scripts/test-demo-smoke.sh
set -uo pipefail
DIR="$(cd "$(dirname "$0")" && pwd)"
SCRIPT="$DIR/demo-smoke.sh"; UI="$DIR/demo-smoke-ui.py"
WORK=$(mktemp -d "${TMPDIR:-/tmp}/demo-smoke-test.XXXXXX")
trap 'rm -rf "$WORK"' EXIT
failures=0; ran=0
mkdir -p "$WORK/bin" "$WORK/apk" "$WORK/two"
APK="$WORK/apk/openRS_v2.2.7-dev+0000000-staging-debug.apk"; printf 'not really an apk\n' > "$APK"
# Key-shaped values are built here, so no key-shaped literal is in this file (as test-launch-check.sh does)
MAPS_VALUE="AIza$(printf 'Q%.0s' $(seq 1 35))"; HEX_VALUE="$(printf '0f%.0s' $(seq 1 16))"
printf 'a\n' > "$WORK/two/a.apk"; printf 'b\n' > "$WORK/two/b.apk"

# ── Fake adb. State in $WORK/state: the selected tab, whether What's New shows, counters per call kind. Knobs:
#    FAKE_WHATSNEW=1 shows the dialog until GOT IT is tapped; FAKE_NO_SELECT=<TAB> ignores taps on that tab;
#    FAKE_RESTART_AT=<n> makes pidof answer another process from its n-th call; FAKE_GONE_AT=<n> answers nothing from then;
#    FAKE_FATAL_AT=<n> puts a fatal exception in the log from the n-th `logcat -d`; FAKE_FOREIGN=1 puts another app's
#    activity on top; FAKE_IDLE_FAILS=<n> makes the first n dumps find no idle state; FAKE_NO_DEMO=1 drops the DEMO
#    label; FAKE_DEMO_LABEL=<text> replaces it; FAKE_BAD_HASH=1 answers another SHA-256; FAKE_HANG=<kind> never answers
#    that call kind (install, start, logcat-d, dump); FAKE_FAIL=<kind> makes that call print raw text and fail (logcat-d,
#    dump); FAKE_BAD_LINE=<line> is the line FAKE_FATAL_AT adds instead of the fatal exception; FAKE_FOREIGN_AT=<n> puts
#    another app on top from the n-th resumed-activity read; FAKE_WHATSNEW_STICKY=1 keeps the dialog after GOT IT;
#    FAKE_SELECT_BY=clickable marks no tab selected, only the selected one not clickable; FAKE_OVERLAP=1 puts two of
#    the app's texts over each other, and a hero caption run into its unit, in every dump; FAKE_OPENING_ON_RESUME=1
#    adds an opening to the startup trace when the same task is launched again; FAKE_NO_NEW_TASK_OPENING=1 adds none
#    for a new task; FAKE_NEW_TASK_RESTARTS=1 answers another process once a new task was started; FAKE_TRACE_EMPTY=1
#    drops the cold start's opening from the trace (a log that rolled over before the check); FAKE_TRACE_ROLLOVER=1
#    evicts the cold opening during Home, not the interval marker; FAKE_TRACE_FAULT selects missing, duplicate, reversed
#    or unreadable interval evidence; FAKE_TRIP_FAULT changes the preview buttons. ──
cat > "$WORK/bin/adb" <<'STUB'
#!/usr/bin/env bash
S="$FAKE_DIR/state"
echo "$*" >> "$FAKE_DIR/calls"
count() { local n; n=$(cat "$S/$1" 2>/dev/null || echo 0); n=$((n + 1)); echo "$n" > "$S/$1"; echo "$n"; }
hang() { [ "${FAKE_HANG-}" = "$1" ] && exec sleep 30; return 0; }
TABS=(DRIVE PERF THERMAL TRIP GARAGE)
dump() {
  local tab demo i l r sel preview action top label_top
  tab=$(cat "$S/tab"); demo=${FAKE_DEMO_LABEL-DEMO}
  # the shape of `uiautomator dump --windows`: displays, windows (one per app or system window), each with its hierarchy
  echo "<?xml version='1.0' encoding='UTF-8' standalone='yes' ?><displays><display id=\"0\">"
  echo "<window index=\"0\" title=\"Status bar\" type=\"TYPE_SYSTEM\"><hierarchy rotation=\"0\">"
  echo "<node index=\"0\" text=\"\" package=\"com.android.systemui\" content-desc=\"\" selected=\"false\" bounds=\"[0,0][1080,63]\"><node index=\"0\" text=\"12:00\" package=\"com.android.systemui\" content-desc=\"\" selected=\"false\" bounds=\"[40,0][160,63]\" /></node>"
  echo "</hierarchy></window><window index=\"1\" title=\"openRS_\" type=\"TYPE_APPLICATION\"><hierarchy rotation=\"0\">"
  echo "<node index=\"0\" text=\"\" package=\"com.openrs.dash.debug\" content-desc=\"\" selected=\"false\" bounds=\"[0,0][1080,2400]\">"
  [ -z "${FAKE_OVERLAP-}" ] || echo "<node index=\"0\" text=\"ENGINE\" package=\"com.openrs.dash.debug\" content-desc=\"\" bounds=\"[40,300][300,360]\" /><node index=\"0\" text=\"RPM\" package=\"com.openrs.dash.debug\" content-desc=\"\" bounds=\"[250,320][400,380]\" /><node index=\"0\" text=\"SPEED\" package=\"com.openrs.dash.debug\" content-desc=\"\" bounds=\"[600,300][760,360]\" /><node index=\"0\" text=\"km/h\" package=\"com.openrs.dash.debug\" content-desc=\"\" bounds=\"[762,300][900,360]\" />"
  [ -n "${FAKE_NO_DEMO-}" ] || echo "<node index=\"0\" text=\"$demo\" package=\"com.openrs.dash.debug\" content-desc=\"\" selected=\"false\" bounds=\"[800,70][960,170]\" />"
  preview=$(tail -1 "$S/extras" 2>/dev/null)
  if [[ "$preview" == recording:* ]] && [ "${FAKE_PROBE_CASE-}" != no-recording ]; then preview=recording; fi
  if [ "$tab" = TRIP ] && { [ "$preview" = recording ] || [ "$preview" = paused ]; }; then
    action=PAUSE; top=1580; label_top=1582
    [ "$preview" != paused ] || action=RESUME
    case "${FAKE_TRIP_FAULT-}" in
      label) label_top=1685 ;;                    # 21 px left, even though the whole string is present
      target) top=1607; label_top=1620 ;;        # 101 px target at 427 dpi
      state) action=PAUSE ;;
    esac
    echo "<node package='com.openrs.dash.debug' clickable='true' enabled='true' bounds='[32,$top][615,1708]'><node package='com.openrs.dash.debug' enabled='true' text='$action' bounds='[218,$label_top][430,1706]'/></node>"
    echo "<node package='com.openrs.dash.debug' clickable='true' enabled='true' text='STOP' bounds='[636,1580][928,1708]'/>"
  fi
  for i in 0 1 2 3 4; do
    l=$((i * 216)); r=$((l + 216)); sel=false; clk=true; [ "${TABS[$i]}" = "$tab" ] && { sel=true; clk=false; }
    # FAKE_SELECT_BY=clickable: no tab node says selected (as on the API 36 image); the selected one is not clickable
    [ "${FAKE_SELECT_BY-}" = clickable ] && sel=false
    # Compose's shape: the tab's node holds its state; its description is on a fake first child with the same bounds
    echo "<node index=\"$((i + 1))\" text=\"\" package=\"com.openrs.dash.debug\" content-desc=\"\" selected=\"$sel\" clickable=\"$clk\" bounds=\"[$l,2252][$r,2348]\">"
    echo "<node index=\"0\" text=\"\" package=\"com.openrs.dash.debug\" content-desc=\"${TABS[$i]} tab\" selected=\"false\" clickable=\"false\" bounds=\"[$l,2252][$r,2348]\" /></node>"
  done
  echo "</node></hierarchy></window>"
  if [ -f "$S/whatsnew" ]; then
    echo "<window index=\"2\" title=\"openRS_\" type=\"TYPE_APPLICATION\"><hierarchy rotation=\"0\"><node index=\"0\" text=\"\" package=\"com.openrs.dash.debug\" content-desc=\"\" selected=\"false\" bounds=\"[86,600][994,1800]\"><node index=\"0\" text=\"GOT IT\" package=\"com.openrs.dash.debug\" content-desc=\"\" selected=\"false\" bounds=\"[400,1500][680,1600]\" /></node></hierarchy></window>"
  fi
  echo "</display></displays>"
}
case "$*" in
  "shell pm disable-user"*)   : ;;
  "shell wm size")            echo "Physical size: 1080x1920"
                              if [ -f "$S/size" ]; then echo "Override size: $(cat "$S/size")"; fi ;;
  "shell wm size "*)          a="$*"; echo "${a#shell }" >> "$S/screen"
                              [ "${FAKE_SIZE_STUCK-}" = 1 ] || echo "${a##* }" > "$S/size" ;;
  "shell wm "*)               a="$*"; echo "${a#shell }" >> "$S/screen" ;;
  "shell settings put system font_scale "*) a="$*"; echo "font ${a##* }" >> "$S/screen" ;;
  "shell input keyevent KEYCODE_HOME")
                              if [ -n "${FAKE_TRACE_ROLLOVER-}" ]; then
                                # Remove the old cold opening during the check; the begin marker survives.
                                sed '/opening: visible/d' "$S/trace" > "$S/rotated"; mv "$S/rotated" "$S/trace"
                              fi ;;
  "shell input keyevent "*)   : ;;
  "shell svc power "*)        : ;;
  "shell dumpsys power | grep"*) echo "mWakefulness=Awake" ;;
  "shell dumpsys window | grep"*) printf '  mCurrentFocus=Window{4f2a1b u0 com.openrs.dash.debug/com.openrs.dash.ui.MainActivity}\r\n' ;;
  "install -r -g "*)          hang install
                              if [ "${FAKE_PROBE_CASE-}" = install-private ]; then
                                echo "RAW-INSTALL-STDOUT"; echo "RAW-INSTALL-STDERR" >&2; exit 255
                              fi
                              echo "Performing Streamed Install"; echo "Success" ;;
  "shell pm path com.openrs.dash.debug") echo "package:/data/app/~~fake/com.openrs.dash.debug-1/base.apk" ;;
  "shell sha256sum "*)        if [ -n "${FAKE_BAD_HASH-}" ]; then h=0000000000000000000000000000000000000000000000000000000000000000
                              else h=$(sha256sum "$FAKE_APK" | cut -d' ' -f1); fi
                              printf '%s  %s\r\n' "$h" "${*#shell sha256sum }" ;;
  "logcat -c")                : > "$S/cleared"; : > "$S/trace" ;;
  "logcat -d")                hang logcat-d; n=$(count logcat)
                              if [ "$n" = 1 ] && [ "${FAKE_PROBE_CASE-}" = cold-partial-positive ]; then
                                echo "E AndroidRuntime: FATAL EXCEPTION: RAW-COLD-POSITIVE"; exit 255
                              fi
                              if [ "$n" = 1 ] && [ "${FAKE_PROBE_CASE-}" = cold-unusable ]; then
                                echo "RAW-COLD-UNUSABLE"; exit 255
                              fi
                              if [ "$n" -ge 2 ]; then
                                case "${FAKE_PROBE_CASE-}" in
                                  post-split) [ "$n" != 3 ] || { echo "RAW-BARE-PARTIAL"; exit 255; } ;;
                                  persistent|recovered-crash|remote-missing|remote-positive) echo "RAW-BARE-PARTIAL"; exit 255 ;;
                                  empty) exit 0 ;;
                                  malformed) echo "RAW-MALFORMED-TEXT"; exit 0 ;;
                                  partial-crash)
                                    echo "E AndroidRuntime: FATAL EXCEPTION: RAW-PARTIAL-POSITIVE"; exit 255 ;;
                                  stderr-crash)
                                    echo "W Dex: Verifier rejected RAW-STDERR-POSITIVE" >&2; exit 255 ;;
                                esac
                              fi
                              [ "${FAKE_FAIL-}" = logcat-d ] && { echo "I RAW-LOG-TEXT the whole device log"; exit 1; }
                              [ -f "$S/cleared" ] || echo "E AndroidRuntime: FATAL EXCEPTION: before the clear"
                              echo "I ActivityManager: Start proc 4242:com.openrs.dash.debug/u0a190 for top-activity"
                              if [ -n "${FAKE_FATAL_AT-}" ] && [ "$n" -ge "$FAKE_FATAL_AT" ]; then
                                if [ -n "${FAKE_BAD_LINE-}" ]; then echo "$FAKE_BAD_LINE"
                                else echo "E AndroidRuntime: FATAL EXCEPTION: main"; echo "E AndroidRuntime: Process: com.openrs.dash.debug, PID: 4242"; fi
                              fi ;;
  "shell log -t openRS_Smoke -p i "*)
                              marker="${*: -1}"
                              [ "${FAKE_TRACE_FAULT-}" != write ] || exit 1
                              printf 'I/openRS_Smoke: %s\n' "$marker" >> "$S/trace"
                              ;;
  "logcat -d -b main -v tag -s openRS_Startup:I openRS_Smoke:I")
                              echo "--------- beginning of main"
                              case "${FAKE_TRACE_FAULT-}" in
                                transport) echo "RAW-STARTUP-TRACE"; exit 1 ;;
                                empty) : ;;
                                missing-begin) sed '/I\/openRS_Smoke: .*:begin$/d' "$S/trace" ;;
                                missing-end) sed '/I\/openRS_Smoke: .*:end$/d' "$S/trace" ;;
                                duplicate) cat "$S/trace" "$S/trace" ;;
                                reversed) awk '{lines[NR]=$0} END {for(i=NR;i>0;i--) print lines[i]}' "$S/trace" ;;
                                new-missing-begin)
                                  if [ -f "$S/newtask" ]; then sed '/I\/openRS_Smoke: .*:begin$/d' "$S/trace"; else cat "$S/trace"; fi ;;
                                *) cat "$S/trace" ;;
                              esac
                              ;;
  "logcat -d -b main,system,crash")
                              if [ -n "${FAKE_PROBE_CASE-}" ]; then
                                case "$FAKE_PROBE_CASE" in
                                  persistent) echo "RAW-EXPLICIT-PARTIAL"; exit 255 ;;
                                  empty) exit 0 ;;
                                  malformed) echo "RAW-EXPLICIT-MALFORMED"; exit 0 ;;
                                  recovered-crash)
                                    echo "12-24 02:00:00.000  4242  4242 E AndroidRuntime: FATAL EXCEPTION: RAW-RECOVERED-FATAL"
                                    echo "12-24 02:00:00.000  4242  4242 E AndroidRuntime: Process: com.openrs.dash.debug, PID: 4242"; exit 0 ;;
                                esac
                                echo "12-24 02:00:00.000  4242  4242 I Smoke: RAW-EXPLICIT-TEXT"; exit 0
                              fi
                              echo "I ActivityManager: Start proc 4242:com.openrs.dash.debug/u0a190 for top-activity"
                              echo "E AndroidRuntime: FATAL EXCEPTION: main"
                              echo "E AndroidRuntime: java.lang.IllegalStateException: maps key $FAKE_MAPS_VALUE"
                              echo "E AndroidRuntime: Caused by: denied for $FAKE_MAPS_VALUE"
                              echo "I ActivityManager: Process com.openrs.dash.debug (pid 4242) has died: id $FAKE_HEX_VALUE"
                              echo "I Zygote: unrelated"
                              echo "I ActivityManager: Start proc 3300:com.example.other/u0a99 for broadcast"
                              echo "I lowmemorykiller: Kill 'com.example.other' (3300), uid 10099"
                              echo "I lowmemorykiller: Kill 'com.openrs.dash.debug' (4242), uid 10190"
                              echo "D AndroidRuntime: >>>>>> START com.android.internal.os.RuntimeInit uid 2000 <<<<<<"
                              echo "D AndroidRuntime: Shutting down VM" ;;
  "logcat -g -b "*)          [ "${*: -1}" != kernel ] || exit 1
                              echo "RAW-BUFFER-METADATA"; exit 0 ;;
  "logcat -d -b kernel")      if [ "${FAKE_PROBE_CASE-}" = kernel-positive ]; then
                                echo "F libc: Fatal signal 11 (com.openrs.dash.debug) RAW-KERNEL-FATAL"; exit 0
                              fi
                              exit 1 ;;
  "shell -T logcat -d -b main -v threadtime -s CAN:I;"*)
                              token=$(grep -oE 'OPENRS_DEMO_READY_[a-f0-9]{32}' <<<"$*" | head -n 1)
                              [ -n "$token" ] || exit 99
                              n=$(count readiness-marker)
                              echo "--------- beginning of main"
                              marker="12-24 02:00:00.000  4242  4242 I CAN     : Demo mode on (DRIVING) — adapter traffic stopped"
                              case "${FAKE_READY_CASE-}" in
                                absent) : ;;
                                delayed) [ "$n" -lt 3 ] || echo "$marker" ;;
                                wrong-pid) echo "${marker/4242/5151}" ;;
                                wrong-tag) echo "${marker/CAN/OTHER}" ;;
                                duplicate) echo "$marker"; echo "$marker" ;;
                                malformed) echo "RAW-UNRECOGNIZED-MARKER" ;;
                                read-failure) echo "$marker"; echo "RAW-READ-FAILURE" >&2; exit 255 ;;
                                no-footer) echo "$marker"; exit 0 ;;
                                partial-positive)
                                  echo "$marker"; echo "E AndroidRuntime: FATAL EXCEPTION: RAW-READINESS-POSITIVE" >&2; exit 255 ;;
                                *) echo "$marker" ;;
                              esac
                              printf '%s:0\n' "$token"; exit 0 ;;
  "shell -T logcat -d -b main,system,crash -v threadtime;"*)
                              token=$(grep -oE 'OPENRS_DEMO_READY_[a-f0-9]{32}' <<<"$*" | head -n 1)
                              [ -n "$token" ] || exit 99
                              count readiness-crash >/dev/null
                              case "${FAKE_READY_CASE-}" in
                                scan-positive)
                                  echo "12-24 02:00:00.000  4242  4242 E AndroidRuntime: FATAL EXCEPTION: RAW-READY-FATAL"
                                  echo "12-24 02:00:00.000  4242  4242 E AndroidRuntime: Process: com.openrs.dash.debug, PID: 4242" ;;
                                scan-partial-positive)
                                  echo "E AndroidRuntime: FATAL EXCEPTION: RAW-READY-PARTIAL"; exit 255 ;;
                                scan-failure) echo "RAW-READY-SCAN-FAILED"; exit 255 ;;
                                *)
                                  echo "12-24 02:00:00.000  4242  4242 I Smoke: RAW-READINESS-SCAN" ;;
                              esac
                              printf '%s:0\n' "$token"; exit 0 ;;
  "shell -T logcat -d"*)     token=$(grep -oE 'OPENRS_LOG_PROBE_[a-f0-9]{32}' <<<"$*" | head -n 1)
                              [ -n "$token" ] || exit 99
                              case "${FAKE_PROBE_CASE-}" in
                                remote-missing) echo "RAW-REMOTE-NO-FOOTER"; exit 0 ;;
                                remote-positive) echo "F libc: Fatal signal 11 (com.openrs.dash.debug) RAW-REMOTE-FATAL" ;;
                                *) echo "RAW-REMOTE-PARTIAL" ;;
                              esac
                              printf '%s:255\n' "$token"; exit 255 ;;
  "shell am start -S -W "*)   hang start; [ -f "$S/cleared" ] || : > "$S/started-before-clear"
                              [ -z "${FAKE_WHATSNEW-}" ] || : > "$S/whatsnew"
                              [ -n "${FAKE_TRACE_EMPTY-}" ] || echo "I/openRS_Startup: +1420 ms  opening: visible (hold starts)" >> "$S/trace"
                              printf 'Status: ok\r\nActivity: com.openrs.dash.debug/com.openrs.dash.ui.MainActivity\r\nComplete\r\n' ;;
  "shell am start -W -n com.openrs.dash.debug/com.openrs.dash.ui.MainActivity")
                              : > "$S/sametask"
                              [ -z "${FAKE_OPENING_ON_RESUME-}" ] || echo "I/openRS_Startup: +90211 ms  opening: visible (hold starts)" >> "$S/trace"
                              printf 'Warning: Activity not started, its current task has been brought to the front\r\nStatus: ok\r\nComplete\r\n' ;;
  "shell am start -W -f 0x18000000 -n com.openrs.dash.debug/com.openrs.dash.ui.MainActivity --es demo driving")
                              : > "$S/newtask"
                              [ -n "${FAKE_NO_NEW_TASK_OPENING-}" ] || echo "I/openRS_Startup: +95400 ms  opening: visible (hold starts)" >> "$S/trace"
                              [ -z "${FAKE_DOUBLE_NEW_TASK_OPENING-}" ] || echo "I/openRS_Startup: +95600 ms  opening: visible (hold starts)" >> "$S/trace"
                              printf 'Status: ok\r\nActivity: com.openrs.dash.debug/com.openrs.dash.ui.MainActivity\r\nComplete\r\n' ;;
  "shell am start --activity-single-top "*) echo "${@: -1}" >> "$S/extras"
                              echo "Warning: Activity not started, intent has been delivered to currently running top-most instance." ;;
  "shell pidof com.openrs.dash.debug || true")
                              n=$(count pidof)
                              if [ -n "${FAKE_GONE_AT-}" ] && [ "$n" -ge "$FAKE_GONE_AT" ]; then :
                              elif [ -n "${FAKE_NEW_TASK_RESTARTS-}" ] && [ -f "$S/newtask" ]; then printf '5151\r\n'
                              elif [ -n "${FAKE_RESTART_AT-}" ] && [ "$n" -ge "$FAKE_RESTART_AT" ]; then printf '5151\r\n'
                              else printf '4242\r\n'; fi ;;
  "shell dumpsys activity activities | grep -E 'ResumedActivity' || true")
                              n=$(count resumed)
                              if [ -n "${FAKE_FOREIGN-}" ] || { [ -n "${FAKE_FOREIGN_AT-}" ] && [ "$n" -ge "$FAKE_FOREIGN_AT" ]; }; then
                                printf '  topResumedActivity=ActivityRecord{1a2b u0 com.google.android.permissioncontroller/com.android.permissioncontroller.permission.ui.GrantPermissionsActivity t9}\r\n'
                              else printf '  topResumedActivity=ActivityRecord{1a2b u0 com.openrs.dash.debug/com.openrs.dash.ui.MainActivity t9}\r\n'; fi ;;
  "exec-out rm -f /data/local/tmp/demo-smoke.xml; echo"*)
                              hang dump; n=$(count dump)
                              [ "${FAKE_FAIL-}" = dump ] && { echo '<node text="RAW-DUMP-TEXT" />'; exit 1; }
                              # no idle state: uiautomator says so, writes no file, nothing to cat
                              [ "$n" -gt "${FAKE_IDLE_FAILS:-0}" ] || { echo "UIA:ERROR: could not get idle state."; exit 0; }
                              echo "UIA:UI hierchary dumped to: /data/local/tmp/demo-smoke.xml"
                              # FAKE_CTRL_CHAR=1: a node's text carries a control character, as a Compose text can
                              if [ -n "${FAKE_CTRL_CHAR-}" ]; then dump | sed "s/text=\"12:00\"/text=\"12$(printf '\001')00\"/"; else dump; fi ;;
  "shell dumpsys gfxinfo com.openrs.dash.debug reset") echo "reset" >> "$S/gfx" ;;
  "shell dumpsys gfxinfo com.openrs.dash.debug")
                              echo "read" >> "$S/gfx"
                              if [ "${FAKE_PROBE_CASE-}" = gfx-private-stderr ]; then
                                echo "RAW-GFX-STDERR" >&2; exit 255
                              fi
                              if [ -n "${FAKE_GFX_OLD-}" ]; then echo "Graphics info for pid 4242 [com.openrs.dash.debug]"; exit 0; fi
                              printf 'Applications Graphics Acceleration Info:\r\nUptime: 1 Realtime: 1\r\n\r\n** Graphics info for pid 4242 [com.openrs.dash.debug] **\r\n\r\n'
                              printf 'Stats since: 1ns\r\nTotal frames rendered: 200\r\nJanky frames: 60 (30.00%%)\r\n'
                              printf '50th percentile: %sms\r\n90th percentile: 40ms\r\n95th percentile: 48ms\r\n99th percentile: 81ms\r\n' "${FAKE_P50:-14}"
                              printf 'HISTOGRAM: 5ms=10 14ms=100 32ms=40 34ms=20 40ms=20 81ms=10\r\n'
                              printf 'HISTOGRAM: 1ms=999 50ms=999\r\n' ;;
  "exec-out screencap -p")    n=$(count shot)
                              if [ "${FAKE_BAD_SHOT-}" = "$n" ]; then printf 'not a png'
                              else printf '\211PNG\r\n\032\nfake image %s' "$n"; fi ;;
  "shell input tap "*)        set -- $*; x=$4; y=$5; echo "$x $y" >> "$S/taps"
                              if [ "$y" -ge 2252 ] && [ "$y" -le 2348 ]; then
                                t=${TABS[$((x / 216))]}; [ "${FAKE_NO_SELECT-}" = "$t" ] || echo "$t" > "$S/tab"
                              elif [ -f "$S/whatsnew" ] && [ "$x" -ge 400 ] && [ "$x" -le 680 ] && [ "$y" -ge 1500 ] && [ "$y" -le 1600 ]; then
                                [ -n "${FAKE_WHATSNEW_STICKY-}" ] || rm -f "$S/whatsnew"
                              fi ;;
  *)                          echo "fake adb: unexpected call: $*" >&2; exit 99 ;;
esac
STUB
chmod +x "$WORK/bin/adb"

# run_case <name> <expected exit> <apk-or-folder|-> [VAR=value ...]: runs demo-smoke.sh against the fake; output in
# $WORK/out, calls in $WORK/calls, the step summary in $WORK/summary
run_case() {
  local name="$1" want="$2" arg="$3"; shift 3
  rm -rf "$WORK/state" "$WORK/calls" "$WORK/summary" "$WORK/tmp"; mkdir -p "$WORK/state" "$WORK/tmp"
  echo DRIVE > "$WORK/state/tab"; : > "$WORK/calls"
  # macOS Bash 3.2 treats an empty array as unbound under nounset.
  local args=()
  case "$arg" in
    -) ;;
    diag:*) args=(--log-read-diagnostic "${arg#diag:}") ;;
    *) args=("$arg") ;;
  esac
  env -i PATH="$WORK/bin:$PATH" HOME="$HOME" FAKE_DIR="$WORK" TMPDIR="$WORK/tmp" FAKE_APK="$APK" GITHUB_STEP_SUMMARY="$WORK/summary" \
    FAKE_MAPS_VALUE="$MAPS_VALUE" FAKE_HEX_VALUE="$HEX_VALUE" \
    SMOKE_FONT_PASSES= SMOKE_SETTLE_S=0 SMOKE_STEP_S=0 SMOKE_FRAME_S=0 SMOKE_FRAMES_S=0 SMOKE_RETRY_S=0 SMOKE_ADB_LIMIT_S=5 "$@" bash "$SCRIPT" ${args[@]+"${args[@]}"} > "$WORK/out" 2>&1
  GOT=$?
  ran=$((ran + 1)); CASE="$name"
  if [ "$GOT" -ne "$want" ]; then
    echo "FAIL $name — exit $GOT, expected $want"; sed 's/^/    /' "$WORK/out" | tail -n 15; failures=$((failures + 1)); return 1
  fi
  return 0
}
pass() { echo "PASS $CASE"; }
bad() { echo "FAIL $CASE — $*"; sed 's/^/    /' "$WORK/out" | tail -n 15; failures=$((failures + 1)); }
has() { grep -q -F -- "$1" "$WORK/out"; }
# expect <substring>...: every substring is in the output
expect() { local s; for s in "$@"; do has "$s" || { bad "no '$s' in the output"; return 1; }; done; pass; }
line_of() { grep -n -F -x -- "$1" "$WORK/calls" | head -n 1 | cut -d: -f1 || true; }
first_of() { grep -n -F -- "$1" "$WORK/calls" | head -n 1 | cut -d: -f1 || true; }

# ── The whole run ──
if run_case "a clean run passes: every tab, scenario and trip preview, one process, clean logs" 0 "$WORK/apk"; then
  why=""
  has "Emulator smoke OK: 5 tabs, 6 demo scenarios, 8 trip previews; process 4242 throughout" || why+="no OK line; "
  for t in DRIVE PERF THERMAL TRIP GARAGE; do has "Tab $t: selected (its selected flag), DEMO shown, process 4242, log clean" || why+="no $t line; "; done
  [ "$(first_of 'shell pm disable-user')" = 1 ] || why+="the Play Store is not disabled first; "
  grep -q -F "uiautomator dump --windows" "$WORK/calls" || why+="the UI read is not of every window; "
  for w in "shell input keyevent KEYCODE_WAKEUP" "shell svc power stayon true" "shell wm dismiss-keyguard"; do
    n=$(first_of "$w"); s0=$(first_of "shell am start -S -W")
    [ -n "$n" ] && [ "$n" -lt "$s0" ] || why+="'$w' not sent before the cold start; "
  done
  c=$(line_of "logcat -c"); s=$(first_of "shell am start -S -W"); i=$(first_of "install -r -g")
  [ -n "$c" ] && [ -n "$s" ] && [ -n "$i" ] && [ "$i" -lt "$c" ] && [ "$c" -lt "$s" ] || why+="install ($i), log clear ($c), cold start ($s) out of order; "
  grep -q -F -- "--es demo driving" "$WORK/calls" || why+="the cold start does not enter demo; "
  [ ! -f "$WORK/state/started-before-clear" ] || why+="started before the log clear; "
  want="at:2.5 idle driving warning loss cooldown launch history off selected off recording off paused off summary off compare off replay off export off driving recording:3600 off at:2.5"
  [ "$(tr '\n' ' ' < "$WORK/state/extras" | sed 's/ $//')" = "$want" ] || why+="extras sent: $(tr '\n' ' ' < "$WORK/state/extras"); "
  # the five tab centres, then DRIVE and TRIP again from the same dump, then DRIVE and TRIP for the frame timing
  [ "$(tr '\n' ' ' < "$WORK/state/taps" | sed 's/ $//')" = "108 2300 324 2300 540 2300 756 2300 972 2300 108 2300 756 2300 108 2300 756 2300" ] \
    || why+="taps: $(tr '\n' ' ' < "$WORK/state/taps"); "
  # every UI read is taken while demo is paused: no dump between a live scenario or trip preview and the next at:2.5
  live=$(awk '/--es demo at:/ { live = 0; next } /--es (demo|trippreview) / { live = 1; next } live && /uiautomator dump/ { n++ } END { print n + 0 }' "$WORK/calls")
  [ "$live" = 0 ] || why+="$live UI reads while demo runs live; "
  grep -q "Emulator smoke passed: 5 tabs, 6 demo scenarios, 8 trip previews" "$WORK/summary" || why+="no summary line; "
  [ -z "$(ls -A "$WORK/tmp")" ] || why+="the temporary folder is left behind; "
  # frame timing (#520): reset, then read, once on DRIVE and once on TRIP; the app's histogram only (34 + 40 + 81 ms)
  [ "$(tr '\n' ' ' < "$WORK/state/gfx" | sed 's/ $//')" = "reset read reset read" ] || why+="gfxinfo calls: $(tr '\n' ' ' < "$WORK/state/gfx"); "
  has "Frames on DRIVE (demo driving): 200 in 0 s; janky 60; over 32 ms 50 (25%); 50th 14 ms, 90th 40 ms, 99th 81 ms" || why+="no DRIVE frames line; "
  has "Frames on TRIP (a 3600-point recording): 200 in 0 s" || why+="no TRIP frames line; "
  grep -q -F "| on TRIP (a 3600-point recording) | 200 | 60 | 50 (25%) | 14 / 40 / 81 ms |" "$WORK/summary" || why+="no TRIP summary row; "
  has "::notice::Frame timing: comparable: DRIVE's median frame is 14 ms" || why+="no comparable verdict; "
  r=$(first_of "gfxinfo com.openrs.dash.debug reset"); t=$(grep -n -F -- "recording:3600" "$WORK/calls" | head -n 1 | cut -d: -f1)
  [ -n "$t" ] && [ "$(grep -n -F "gfxinfo com.openrs.dash.debug reset" "$WORK/calls" | sed -n 2p | cut -d: -f1)" -gt "$t" ] || why+="TRIP's frames are not reset after the 3600-point recording is sent; "
  [ ! -f "$WORK/state/shot" ] || why+="screenshots taken without SMOKE_SHOTS_DIR; "
  ! has "Screenshots:" || why+="a screenshot line without SMOKE_SHOTS_DIR; "
  ! has "<node" || why+="the output carries dump text; "
  # the opening per app task (#213): after the end's UI read; Home, the same task again, then a new task
  has "Opening: none on a resume from Home (process 4242)" || why+="no resume line; "
  has "Opening: shown once for a new app task in the same process (process 4242)" || why+="no new-task line; "
  grep -q -F "Opening per app task (#213): none on a resume from Home, one for a new task in the same process" "$WORK/summary" || why+="no opening summary line; "
  d=$(grep -n -F "uiautomator dump" "$WORK/calls" | tail -n 1 | cut -d: -f1); h=$(line_of "shell input keyevent KEYCODE_HOME")
  r=$(line_of "shell am start -W -n com.openrs.dash.debug/com.openrs.dash.ui.MainActivity"); t=$(first_of "shell am start -W -f 0x18000000")
  [ -n "$h" ] && [ -n "$r" ] && [ -n "$t" ] && [ "$d" -lt "$h" ] && [ "$h" -lt "$r" ] && [ "$r" -lt "$t" ] \
    || why+="last UI read ($d), Home ($h), the same task ($r), a new task ($t) out of order; "
  [ "$(grep -c -F -x "logcat -d -b main -v tag -s openRS_Startup:I openRS_Smoke:I" "$WORK/calls")" = 2 ] || why+="the startup trace is not read once per interval; "
  # Exact unique marker pairs bracket the action and precede its snapshot.
  marks=$(grep -n -F "shell log -t openRS_Smoke -p i " "$WORK/calls")
  reads=$(grep -n -F "logcat -d -b main -v tag -s openRS_Startup:I openRS_Smoke:I" "$WORK/calls")
  if [ "$(wc -l <<<"$marks" | tr -d ' ')" = 4 ]; then
    hb=$(sed -n '1s/:.*//p' <<<"$marks"); he=$(sed -n '2s/:.*//p' <<<"$marks")
    nb=$(sed -n '3s/:.*//p' <<<"$marks"); ne=$(sed -n '4s/:.*//p' <<<"$marks")
    hr=$(sed -n '1s/:.*//p' <<<"$reads"); nr=$(sed -n '2s/:.*//p' <<<"$reads")
    [ "$hb" -lt "$h" ] && [ "$r" -lt "$he" ] && [ "$he" -lt "$hr" ] && [ "$hr" -lt "$nb" ] && \
      [ "$nb" -lt "$t" ] && [ "$t" -lt "$ne" ] && [ "$ne" -lt "$nr" ] || why+="markers/actions/snapshots out of order; "
    home_begin=$(sed -n '1s/.*-p i //p' <<<"$marks"); home_end=$(sed -n '2s/.*-p i //p' <<<"$marks")
    new_begin=$(sed -n '3s/.*-p i //p' <<<"$marks"); new_end=$(sed -n '4s/.*-p i //p' <<<"$marks")
    [ "${home_begin%:begin}:end" = "$home_end" ] && [ "${new_begin%:begin}:end" = "$new_end" ] && \
      [ "${home_begin%:begin}" != "${new_begin%:begin}" ] || why+="marker pairs not distinct or unmatched; "
  else why+="expected four interval markers; "; fi
  ! has "opening: visible" || why+="the output carries the trace's lines; "
  ! grep -q OPENRS_DEMO_READY "$WORK/calls" || why+="ordinary smoke ran readiness observations; "
  [ -z "$why" ] && pass || bad "$why"
fi

# ── Explicit diagnostic mode: never a smoke pass ──
if run_case "log diagnostic compares reads around the sample, never claims smoke clearance" 3 "diag:$APK" FAKE_PROBE_CASE=clean; then
  why=""
  has "Log-read DIAGNOSTIC ONLY" || why+="no mode warning; "
  has "Demo readiness confirmed for the cold-start process; replay may proceed" || why+="no readiness receipt; "
  clear=$(line_of 'logcat -c'); start=$(first_of 'shell am start -S -W'); marker=$(first_of 'shell -T logcat -d -b main -v threadtime -s CAN:I;')
  scan=$(first_of 'shell -T logcat -d -b main,system,crash -v threadtime;'); replay=$(first_of '--es demo at:2.5')
  [ -n "$clear" ] && [ -n "$start" ] && [ -n "$marker" ] && [ -n "$scan" ] && [ -n "$replay" ] &&
    [ "$clear" -lt "$start" ] && [ "$start" -lt "$marker" ] && [ "$marker" -lt "$scan" ] && [ "$scan" -lt "$replay" ] \
    || why+="clear/start/readiness/crash/replay out of order; "
  [ "$(cat "$WORK/state/readiness-marker")" = 1 ] && [ "$(cat "$WORK/state/readiness-crash")" = 1 ] || why+="unexpected readiness observation count; "
  has "Log probe pre-trip-frames: comparison=both-usable" || why+="no pre comparison; "
  has "Log probe post-trip-frames: comparison=both-usable" || why+="no post comparison; "
  has "recording controls confirmed after recording:3600 request" || why+="sample activation not checked; "
  has "size-kernel: exit=1" || why+="no kernel accessibility observation; "
  [ "$(grep -c '^logcat -d -b main,system,crash$' "$WORK/calls")" = 2 ] || why+="explicit reads not paired; "
  [ "$(grep -c '^logcat -d$' "$WORK/calls")" = 3 ] || why+="bare reads not paired (including cold-start); "
  [ "$(grep -c '^logcat -g -b kernel$' "$WORK/calls")" = 2 ] || why+="kernel size not compared; "
  [ "$(grep -c '^logcat -d -b kernel$' "$WORK/calls")" = 2 ] || why+="kernel not sampled; "
  pre=$(grep -n '^logcat -d -b main,system,crash$' "$WORK/calls" | head -n 1 | cut -d: -f1)
  sample=$(first_of 'recording:3600'); post=$(grep -n '^logcat -d -b main,system,crash$' "$WORK/calls" | tail -n 1 | cut -d: -f1)
  [ "$pre" -lt "$sample" ] && [ "$sample" -lt "$post" ] || why+="probes do not bracket sample; "
  [ "$(tr '\n' ' ' < "$WORK/state/gfx" | sed 's/ $//')" = "reset read reset read" ] || why+="different frame sample; "
  ! has "Emulator smoke OK" && ! has "Emulator smoke passed" && ! has "Opening:" || why+="diagnostic claimed smoke/marker clearance; "
  ! has "RAW-" || why+="raw probe output escaped; "
  [ ! -f "$WORK/state/shot" ] && [ ! -f "$WORK/state/sametask" ] || why+="diagnostic ran unrelated checks; "
  [ -z "$(ls -A "$WORK/tmp")" ] || why+="temporary folder leaked; "
  [ -z "$why" ] && pass || bad "$why"
fi
no_readiness_replay() {
  ! grep -q -F -- '--es demo at:2.5' "$WORK/calls" &&
  ! grep -q -F -- 'recording:3600' "$WORK/calls" &&
  ! has "Demo readiness confirmed for the cold-start process" &&
  ! has "Emulator smoke OK" && ! has "RAW-" &&
  ! has "device log's crash lines"
}
if run_case "log diagnostic waits for delayed service marker before replay" 3 "diag:$APK" FAKE_PROBE_CASE=clean FAKE_READY_CASE=delayed FAKE_WHATSNEW=1; then
  marker=$(grep -n -F 'shell -T logcat -d -b main -v threadtime -s CAN:I;' "$WORK/calls" | tail -1 | cut -d: -f1)
  scan=$(grep -n -F 'shell -T logcat -d -b main,system,crash -v threadtime;' "$WORK/calls" | tail -1 | cut -d: -f1)
  replay=$(first_of '--es demo at:2.5')
  [ "$(cat "$WORK/state/readiness-marker")" = 3 ] && [ "$(cat "$WORK/state/readiness-crash")" = 3 ] &&
    [ "$marker" -lt "$scan" ] && [ "$scan" -lt "$replay" ] &&
    has "marker=absent" && has "marker=matched" && has "What's New closed" &&
    has "Demo readiness confirmed" && ! has "RAW-" && pass || bad "delayed marker/readiness/replay ordering lost"
fi
if run_case "log diagnostic refuses absent marker after bounded observations" 1 "diag:$APK" FAKE_READY_CASE=absent; then
  has "marker absent after eight observations" && [ "$(cat "$WORK/state/readiness-marker")" = 8 ] &&
  [ "$(cat "$WORK/state/readiness-crash")" = 8 ] && no_readiness_replay && pass || bad "absence not bounded or replay/privacy failed"
fi
for mode in wrong-pid wrong-tag duplicate malformed read-failure no-footer; do
  if run_case "log diagnostic refuses unusable or ambiguous marker ($mode)" 1 "diag:$APK" FAKE_READY_CASE="$mode"; then
    has "readiness evidence unusable, ambiguous" && [ "$(cat "$WORK/state/readiness-marker")" = 1 ] &&
    [ "$(cat "$WORK/state/readiness-crash")" = 1 ] && no_readiness_replay && pass || bad "bad marker retried, overlooked or leaked"
  fi
done
if run_case "log diagnostic preserves positive crash evidence from marker partial read" 1 "diag:$APK" FAKE_READY_CASE=partial-positive; then
  has "demo-ready/marker: exit=255" && has "java_fatal=1" && no_readiness_replay && pass || bad "marker crash evidence lost"
fi
for mode in scan-positive scan-partial-positive scan-failure; do
  if run_case "log diagnostic requires clean usable startup crash evidence ($mode)" 1 "diag:$APK" FAKE_READY_CASE="$mode"; then
    has "demo-ready/crash:" && has "readiness evidence unusable, ambiguous" && no_readiness_replay &&
      { [ "$mode" = scan-failure ] || has "java_fatal=1"; } && pass || bad "startup crash evidence failed open or leaked"
  fi
done
if run_case "log diagnostic rejects a restart during readiness before replay" 1 "diag:$APK" FAKE_RESTART_AT=3; then
  has "restarted after DEMO readiness observation" && no_readiness_replay && pass || bad "process identity changed before replay"
fi
if run_case "log diagnostic still rejects a missing header after closing What's New" 1 "diag:$APK" FAKE_WHATSNEW=1 FAKE_NO_DEMO=1; then
  has "Demo readiness confirmed" && has "What's New closed" && has "no DEMO label in the UI dump" &&
    ! grep -q -F -- 'recording:3600' "$WORK/calls" && ! has "pre-trip-frames/bare:" && ! has "RAW-" &&
    pass || bad "service marker replaced UI evidence"
fi
if run_case "log diagnostic reproduces the post-frame 255 and explicit read succeeds" 3 "diag:$APK" FAKE_PROBE_CASE=post-split; then
  has "Log probe post-trip-frames/bare: exit=255" && has "post-trip-frames: comparison=explicit-only-usable" &&
  has "post-trip-frames/bare-remote: exit=255 remote_exit=255" && ! has "Emulator smoke OK" && ! has "RAW-" && pass || bad "split, footer, privacy or distinct outcome lost"
fi
for mode in persistent empty malformed; do
  if run_case "log diagnostic refuses unusable direct snapshots ($mode)" 4 "diag:$APK" FAKE_PROBE_CASE="$mode"; then
    has "comparison=neither-usable" && has "Log-read diagnostic inconclusive" && ! has "Emulator smoke OK" && ! has "RAW-" && pass || bad "inconclusive outcome or privacy lost"
  fi
done
if run_case "log diagnostic fails immediately on positive crash in partial nonzero read" 1 "diag:$APK" FAKE_PROBE_CASE=partial-crash; then
  has "pre-trip-frames/bare: exit=255" && has "java_fatal=1" && has "diagnostic stopped on positive crash evidence" &&
  ! grep -q '^logcat -d -b main,system,crash$' "$WORK/calls" && ! has "RAW-" && pass || bad "partial positive evidence lost or another read followed"
fi
if run_case "log diagnostic fails on positive crash in subsequent explicit read" 1 "diag:$APK" FAKE_PROBE_CASE=recovered-crash; then
  has "pre-trip-frames/bare: exit=255" && has "pre-trip-frames/explicit: exit=0" && has "java_fatal=1" &&
  ! has "Emulator smoke OK" && ! has "RAW-" && pass || bad "recovered positive evidence or privacy lost"
fi
if run_case "log diagnostic scans partial stderr and never exposes it" 1 "diag:$APK" FAKE_PROBE_CASE=stderr-crash; then
  has "pre-trip-frames/bare: exit=255" && has "verifier=1" && ! has "RAW-" && pass || bad "positive stderr lost or leaked"
fi
run_case "log diagnostic distinguishes host success without remote completion footer" 3 "diag:$APK" FAKE_PROBE_CASE=remote-missing \
  && expect "pre-trip-frames/bare-remote: exit=0 remote_exit=missing" "comparison=explicit-only-usable" "no smoke clearance"
if run_case "log diagnostic never discards positive evidence from remote counterpart" 1 "diag:$APK" FAKE_PROBE_CASE=remote-positive; then
  has "pre-trip-frames/bare-remote: exit=255 remote_exit=255" && has "native_fatal=1" && ! has "RAW-" && pass || bad "remote positive evidence missing or raw log leaked"
fi
if run_case "log diagnostic still scans the kernel buffer where available" 1 "diag:$APK" FAKE_PROBE_CASE=kernel-positive; then
  has "pre-trip-frames/kernel: exit=0" && has "native_fatal=1" && ! has "RAW-" && pass || bad "kernel positive evidence missing or raw log leaked"
fi
if run_case "log diagnostic preserves positive partial cold-start evidence without raw fallback" 1 "diag:$APK" FAKE_PROBE_CASE=cold-partial-positive; then
  has "cold-start/bare: exit=255" && has "java_fatal=1" && ! has "RAW-" &&
  ! grep -q '^logcat -d -b main,system,crash$' "$WORK/calls" && ! grep -q 'recording:3600' "$WORK/calls" &&
  pass || bad "cold-start positive evidence or privacy lost"
fi
if run_case "log diagnostic does not start the sample after an unusable cold read" 1 "diag:$APK" FAKE_PROBE_CASE=cold-unusable; then
  has "cold-start/bare: exit=255" && has "sample not started" && ! has "RAW-" && ! grep -q 'recording:3600' "$WORK/calls" &&
  pass || bad "unusable cold-start read did not fail closed"
fi
if run_case "log diagnostic rejects a TRIP tap that does not select it" 1 "diag:$APK" FAKE_PROBE_CASE=clean FAKE_NO_SELECT=TRIP; then
  has "diagnostic workload inconclusive: TRIP not selected" && ! grep -q 'recording:3600' "$WORK/calls" &&
  ! has "Emulator smoke OK" && pass || bad "TRIP selection not verified"
fi
if run_case "log diagnostic rejects a sample intent without visible recording controls" 1 "diag:$APK" FAKE_PROBE_CASE=no-recording; then
  has "recording controls not confirmed" && ! has "post-trip-frames/bare:" && ! has "Emulator smoke OK" &&
  pass || bad "recording activation not verified"
fi
run_case "log diagnostic refuses an unreadable frame profile" 1 "diag:$APK" FAKE_PROBE_CASE=clean FAKE_GFX_OLD=1 \
  && expect "diagnostic workload inconclusive: no DRIVE frames read"
if run_case "log diagnostic private setup errors do not print stderr or fallback logs" 1 "diag:$APK" FAKE_PROBE_CASE=gfx-private-stderr; then
  has "reading the frame counters on DRIVE (diagnostic): adb shell dumpsys gfxinfo" && has "stderr bytes (private)" &&
  ! has "RAW-" && ! has "device log's crash lines" && pass || bad "private setup stderr or fallback leaked"
fi
if run_case "log diagnostic failed non-private setup call hides both streams" 1 "diag:$APK" FAKE_PROBE_CASE=install-private; then
  has "installing the APK: adb install" && has "stdout bytes," && has "stderr bytes (private)" &&
  ! has "RAW-" && ! has "device log's crash lines" && pass || bad "setup stdout/stderr or fallback leaked"
fi
if run_case "log diagnostic process disappearance fails without raw fallback logs" 1 "diag:$APK" FAKE_PROBE_CASE=clean FAKE_GONE_AT=4; then
  has "is gone before the TRIP diagnostic" && ! has "device log's crash lines" && ! has "RAW-" &&
  ! has "Emulator smoke OK" && pass || bad "process failure or privacy lost"
fi

# ── The opening per app task (#213) ──
run_case "an opening replayed on a resume from Home fails" 1 "$APK" FAKE_OPENING_ON_RESUME=1 \
  && expect "::error::the opening screen replayed on a resume from Home: 1 within the startup trace interval, expected 0 (#213)"
run_case "a new task in the same process with no opening fails (the per-process gate)" 1 "$APK" FAKE_NO_NEW_TASK_OPENING=1 \
  && expect "::error::a new app task in the same process showed 0 opening screens, expected 1 (#213"
run_case "a new task that restarted the process fails: the check is of one process" 1 "$APK" FAKE_NEW_TASK_RESTARTS=1 \
  && expect "restarted after the launch into a new task: process 4242 at the start, 5151 now"
run_case "a startup trace with no cold-start opening still counts the marked intervals" 0 "$APK" FAKE_TRACE_EMPTY=1 \
  && expect "Opening: shown once for a new app task in the same process"
run_case "rollover removes cold opening but no replay passes (old count decreases)" 0 "$APK" FAKE_TRACE_ROLLOVER=1 \
  && expect "Opening: none on a resume from Home" "Opening: shown once for a new app task in the same process"
run_case "rollover removes cold opening but real replay fails (old count stays flat)" 1 "$APK" FAKE_TRACE_ROLLOVER=1 FAKE_OPENING_ON_RESUME=1 \
  && expect "::error::the opening screen replayed on a resume from Home: 1 within the startup trace interval"
run_case "a new task with two openings fails" 1 "$APK" FAKE_DOUBLE_NEW_TASK_OPENING=1 \
  && expect "::error::a new app task in the same process showed 2 opening screens, expected 1"
for fault in missing-begin missing-end duplicate reversed empty; do
  if run_case "startup trace evidence fails closed: $fault" 1 "$APK" FAKE_TRACE_FAULT="$fault"; then
    has "::error::after Home and a launch: startup trace evidence incomplete" && ! has "Opening: none" && \
      ! has "opening: visible" && pass || bad "not a distinct private evidence failure"
  fi
done
run_case "new-task evidence fails closed even after a clean resume" 1 "$APK" FAKE_TRACE_FAULT=new-missing-begin \
  && expect "Opening: none on a resume from Home" "::error::after the launch into a new task: startup trace evidence incomplete"
if run_case "startup trace transport failure stays private" 1 "$APK" FAKE_TRACE_FAULT=transport; then
  has "::error::reading the startup trace after Home and a launch: adb" && ! has "RAW-STARTUP-TRACE" && pass || bad "raw trace disclosed or diagnostic missing"
fi
run_case "startup marker write failure stops the check" 1 "$APK" FAKE_TRACE_FAULT=write \
  && expect "::error::writing the startup trace marker begin: adb"

# ── Screenshots (owner decision 2026-11-30: demo only, a 7-day run artifact) ──
mkdir -p "$WORK/shots"
if run_case "with SMOKE_SHOTS_DIR: one PNG per tab, scenario, trip preview and the frame check's TRIP" 0 "$APK" SMOKE_SHOTS_DIR="$WORK/shots"; then
  why=""; n=$(find "$WORK/shots" -name '*.png' | wc -l | tr -d ' ')
  [ "$n" = 20 ] || why+="$n PNG files, expected 20 (5 tabs, 6 scenarios, 8 previews, 1 frame check); "
  for f in 01-tab-DRIVE.png 05-tab-GARAGE.png 06-demo-idle.png 12-trip-history.png 19-trip-export.png 20-trip-recording-3600.png; do
    [ -f "$WORK/shots/$f" ] || why+="no $f; "
  done
  has "Screenshots: 20 PNG files for the run's artifact" || why+="no screenshot count; "
  ! has "fake image" || why+="the output carries screenshot bytes; "
  [ -z "$why" ] && pass || bad "$why"
fi
rm -rf "$WORK/shots"; mkdir -p "$WORK/shots"
run_case "a screenshot that is not a PNG fails, naming it" 1 "$APK" SMOKE_SHOTS_DIR="$WORK/shots" FAKE_BAD_SHOT=3 \
  && expect "::error::the screenshot tab-THERMAL is not a PNG"
mkdir -p "$WORK/full"; : > "$WORK/full/old.png"
run_case "SMOKE_SHOTS_DIR must be an empty folder" 1 "$APK" SMOKE_SHOTS_DIR="$WORK/full" \
  && expect "is not an empty folder"
run_case "frame timing never fails the smoke: an unreadable gfxinfo is a warning" 0 "$APK" FAKE_GFX_OLD=1 \
  && expect "::warning::frame timing on DRIVE (demo driving): no 'Total frames rendered'" "Emulator smoke OK" \
     "::notice::Frame timing: no verdict: DRIVE's frame figures could not be read"
# PR #683's first run: every frame on both tabs took 400 ms and more on GitHub's runner
if run_case "a runner too slow to draw DRIVE in 32 ms gives no #520 verdict, and passes" 0 "$APK" FAKE_P50=420; then
  why=""
  has "::notice::Frame timing: no verdict on #520: this emulator is too slow to judge (DRIVE's own median frame is 420 ms, over 32 ms)" || why+="no too-slow verdict; "
  grep -q -F "**Frame timing:** no verdict on #520: this emulator is too slow to judge" "$WORK/summary" || why+="no too-slow line in the summary; "
  ! has "comparable" || why+="says comparable; "
  [ -z "$why" ] && pass || bad "$why"
fi

# ── Large fonts (#293, #508, #559) ──
rm -rf "$WORK/shots"; mkdir -p "$WORK/shots"
if run_case "large fonts: each pass sets the screen and the font, reads and photographs every tab and three TRIP samples, then puts them back" \
    0 "$APK" SMOKE_SHOTS_DIR="$WORK/shots" "SMOKE_FONT_PASSES=360:2.0 411:1.3"; then
  why=""
  want="wm size 864x1920|wm density 336|wm dismiss-keyguard|wm size 960x1920|wm density 427|font 2.0|wm size 864x1920|wm density 336|font 1.3|wm size 864x1920|wm density 336|font 1.0"
  [ "$(tr '\n' '|' < "$WORK/state/screen" | sed 's/|$//')" = "$want" ] || why+="screen and font calls: $(tr '\n' '|' < "$WORK/state/screen"); "
  # after the frame timing: per pass driving, the mid-pull pause, three samples each followed by off; then the end's pause
  want="off driving at:9.5 recording off paused off replay off driving at:9.5 recording off paused off replay off at:2.5"
  got=$(tr '\n' ' ' < "$WORK/state/extras" | sed 's/ $//'); got=${got#*recording:3600 }
  [ "$got" = "$want" ] || why+="extras after the frame timing: $got; "
  n=$(find "$WORK/shots" -name '*.png' | wc -l | tr -d ' ')
  [ "$n" = 36 ] || why+="$n PNG files, expected 36 (20, and 8 per pass); "
  for f in 21-font2.0-360dp-tab-DRIVE.png 25-font2.0-360dp-tab-GARAGE.png 28-font2.0-360dp-trip-replay.png 29-font1.3-411dp-tab-DRIVE.png 36-font1.3-411dp-trip-replay.png; do
    [ -f "$WORK/shots/$f" ] || why+="no $f; "
  done
  # per pass: the five tabs, then TRIP again for the samples
  [ "$(tr '\n' ' ' < "$WORK/state/taps" | sed 's/ $//')" = "108 2300 324 2300 540 2300 756 2300 972 2300 108 2300 756 2300 108 2300 756 2300 108 2300 324 2300 540 2300 756 2300 972 2300 756 2300 108 2300 324 2300 540 2300 756 2300 972 2300 756 2300" ] \
    || why+="taps: $(tr '\n' ' ' < "$WORK/state/taps"); "
  has "Large font at font 2.0, 360 dp, THERMAL: read, 0 text faults" || why+="no per-tab line; "
  has "Large font at font 1.3, 411 dp, TRIP paused: read, 0 text faults" || why+="no per-sample line; "
  has "TRIP preview controls: 0 faults" || why+="no TRIP control check; "
  has "Large fonts: 2 passes, 16 screens read, 0 text faults" || why+="no large-font count; "
  grep -q -F "Large fonts: 2 passes (360:2.0 411:1.3), 16 screens read" "$WORK/summary" || why+="no large-font summary; "
  has "Emulator smoke OK" || why+="no OK line; "
  # the font goes back before the end's UI read
  f=$(grep -n -F "font_scale 1.0" "$WORK/calls" | cut -d: -f1); e=$(grep -n -F -- "--es demo at:2.5" "$WORK/calls" | tail -n 1 | cut -d: -f1)
  [ -n "$f" ] && [ -n "$e" ] && [ "$f" -lt "$e" ] || why+="the font is not put back before the end; "
  [ -z "$why" ] && pass || bad "$why"
fi
rm -rf "$WORK/shots"; mkdir -p "$WORK/shots"
if run_case "large fonts: texts over each other or run together fail the run at its end, each named by pass, screen and bounds" \
    1 "$APK" SMOKE_SHOTS_DIR="$WORK/shots" "SMOKE_FONT_PASSES=360:2.0" FAKE_OVERLAP=1; then
  why=""
  has "::warning::text faults on DRIVE at font 2.0, 360 dp: 2 (overlap@40,300,300,360+250,320,400,380 together@600,300,760,360+762,300,900,360)" || why+="no named DRIVE faults; "
  has "::error::large fonts: 16 text faults (texts over each other or run together): on DRIVE at font 2.0, 360 dp: 2; on PERF" || why+="no failure naming each screen; "
  n=$(find "$WORK/shots" -name '*.png' | wc -l | tr -d ' ')
  [ "$n" = 28 ] || why+="$n PNG files: the run did not go on to the end of the pass; "
  ! has "ENGINE" || why+="a text from the screen reached the output; "
  [ -z "$why" ] && pass || bad "$why"
fi
run_case "large fonts: a clipped label in a full button fails even when the text is present" 1 "$APK" "SMOKE_FONT_PASSES=360:2.0" FAKE_TRIP_FAULT=label \
  && expect "::error::large fonts: 2 TRIP previews with missing or clipped controls"
run_case "large fonts: an undersized TRIP target fails even with a visible label" 1 "$APK" "SMOKE_FONT_PASSES=360:2.0" FAKE_TRIP_FAULT=target \
  && expect "::warning::TRIP recording at font 2.0, 360 dp needs PAUSE,STOP"
run_case "large fonts: the paused preview needs its own action" 1 "$APK" "SMOKE_FONT_PASSES=360:2.0" FAKE_TRIP_FAULT=state \
  && expect "::warning::TRIP paused at font 2.0, 360 dp needs RESUME,STOP"
run_case "large fonts: without passes, the default run checks no text" 0 "$APK" FAKE_OVERLAP=1 \
  && { ! grep -q -F "font_scale" "$WORK/calls" && ! has "text faults" && pass || bad "a font pass ran"; }
run_case "a screen size the device does not apply fails, naming it" 1 "$APK" FAKE_SIZE_STUCK=1 \
  && expect "::error::the screen size at the start is 1080x1920, not 864x1920 (wm size did not apply)"
run_case "large fonts: a pass at a width with no screen is refused" 1 "$APK" "SMOKE_FONT_PASSES=500:2.0" \
  && expect "::error::SMOKE_FONT_PASSES: no screen for 500 dp (360 or 411)"
run_case "large fonts: a pass with no font scale is refused" 1 "$APK" "SMOKE_FONT_PASSES=360:big" \
  && expect "::error::SMOKE_FONT_PASSES: 'big' is not a font scale"

if run_case "the first UI read is taken after the pause request" 0 "$APK"; then
  p=$(first_of "--es demo at:2.5"); d=$(first_of "uiautomator dump")
  [ -n "$p" ] && [ -n "$d" ] && [ "$p" -lt "$d" ] && pass || bad "pause at line $p, first dump at line $d"
fi

if run_case "What's New is closed by its GOT IT" 0 "$APK" FAKE_WHATSNEW=1; then
  if head -n 1 "$WORK/state/taps" | grep -q -x "540 1550" && has "What's New closed"; then pass; else bad "taps: $(tr '\n' ' ' < "$WORK/state/taps")"; fi
fi

run_case "the DEMO label with a link state (DEMO · RCN) counts" 0 "$APK" "FAKE_DEMO_LABEL=DEMO · RCN" && pass
run_case "two dumps with no idle state, then a readable one" 0 "$APK" FAKE_IDLE_FAILS=2 \
  && expect "Emulator smoke OK" "UI read after the cold start, try 1 of 10: uiautomator said 'ERROR: could not get idle state.'; 0 bytes; unreadable dump (no XML in 0 characters); screen Awake, focus com.openrs.dash.debug/com.openrs.dash.ui.MainActivity"
run_case "a control character in a node's text does not stop the reader" 0 "$APK" FAKE_CTRL_CHAR=1 && expect "Emulator smoke OK"
run_case "with no tab node marked selected, the only tab not clickable is the selected one" 0 "$APK" FAKE_SELECT_BY=clickable \
  && expect "Emulator smoke OK" "Tab GARAGE: selected (the only tab not clickable), DEMO shown, process 4242, log clean"

# ── Failures, each named ──
run_case "a tab that does not select after its tap fails" 1 "$APK" FAKE_NO_SELECT=THERMAL \
  && expect "::error::the THERMAL tab is not selected after its tap (selected: PERF; tab flags: DRIVE:0---1:p:1 PERF:1---0:p:1 THERMAL:0---1:p:1 TRIP:0---1:p:1 GARAGE:0---1:p:1; tab tree: DRIVE:0---0/0/0/1/same>0---1/1/1/0/same>0----/0/6/0/in PERF:0---0/0/0/1/same>1---0/2/1/0/same>"
run_case "a tab that does not select fails when only the clickable flags tell" 1 "$APK" FAKE_SELECT_BY=clickable FAKE_NO_SELECT=TRIP \
  && expect "::error::the TRIP tab is not selected after its tap (selected: THERMAL; tab flags: DRIVE:0---1:p:1 PERF:0---1:p:1 THERMAL:0---0:p:1 TRIP:0---1:p:1 GARAGE:0---1:p:1; tab tree: "
run_case "a restarted process fails" 1 "$APK" FAKE_RESTART_AT=3 \
  && expect "::error::com.openrs.dash.debug restarted on PERF: process 4242 at the start, 5151 now"
run_case "a process gone after the start fails" 1 "$APK" FAKE_GONE_AT=1 \
  && expect "::error::com.openrs.dash.debug is not running 0 s after the cold start"
run_case "a process gone during the scenarios fails" 1 "$APK" FAKE_GONE_AT=8 \
  && expect "::error::com.openrs.dash.debug is gone in demo driving (process 4242 at the start)"
if run_case "a fatal exception in the log fails, with crash lines filtered and redacted" 1 "$APK" FAKE_FATAL_AT=7; then
  why=""
  has "::error::in demo idle: Verifier rejected 0, FATAL EXCEPTION 1, ANR in com.openrs.dash.debug 0" || why+="no counts; "
  has "--- the device log's crash lines and the app's own process lines (the last 40)" || why+="no crash lines; "
  ! has "com.example.other" || why+="another app's process line was shown; "
  has "lowmemorykiller: Kill 'com.openrs.dash.debug'" || why+="the app's own kill line is missing; "
  { ! has "Shutting down VM" && ! has ">>>>>> START"; } || why+="the shell's runtime lines were shown; "
  has "E AndroidRuntime: FATAL EXCEPTION: main" || why+="the crash line is missing; "
  ! has "maps key" || why+="a line naming a key reached the output; "
  ! has "$MAPS_VALUE" || why+="a Maps-key-shaped value reached the output; "
  has "denied for AIza<redacted>" || why+="the Maps-shaped value was not redacted; "
  ! has "$HEX_VALUE" || why+="a 32-hex value was not redacted; "
  has "has died: id <redacted>" || why+="no redaction mark; "
  ! has "I Zygote" || why+="an unrelated line was shown; "
  grep -q "Emulator smoke failed: in demo idle" "$WORK/summary" || why+="no failure summary; "
  [ -z "$why" ] && pass || bad "$why"
fi
# Each of the other three log checks, alone
run_case "a verifier rejection in the log fails" 1 "$APK" FAKE_FATAL_AT=2 \
    "FAKE_BAD_LINE=W ziparchive: Verifier rejected class com.openrs.dash.ui.DrivePageKt" \
  && expect "::error::on DRIVE: Verifier rejected 1, FATAL EXCEPTION 0, ANR in com.openrs.dash.debug 0, Fatal signal (com.openrs.dash.debug) 0"
run_case "an ANR of the app in the log fails" 1 "$APK" FAKE_FATAL_AT=2 "FAKE_BAD_LINE=E ActivityManager: ANR in com.openrs.dash.debug" \
  && expect "::error::on DRIVE: Verifier rejected 0, FATAL EXCEPTION 0, ANR in com.openrs.dash.debug 1, Fatal signal (com.openrs.dash.debug) 0"
run_case "a native fatal signal of the app in the log fails" 1 "$APK" FAKE_FATAL_AT=2 \
    "FAKE_BAD_LINE=F libc: Fatal signal 11 (SIGSEGV), code 1 in tid 4300 (RenderThread), pid 4242 (com.openrs.dash.debug)" \
  && expect "::error::on DRIVE: Verifier rejected 0, FATAL EXCEPTION 0, ANR in com.openrs.dash.debug 0, Fatal signal (com.openrs.dash.debug) 1"
run_case "another app's fatal signal does not count" 0 "$APK" FAKE_FATAL_AT=2 \
    "FAKE_BAD_LINE=F libc: Fatal signal 6 (SIGABRT), code -1 in tid 900 (binder), pid 900 (com.android.phone)" && pass
run_case "another app's fatal exception does not count (Play services)" 0 "$APK" FAKE_FATAL_AT=2 \
    "FAKE_BAD_LINE=$(printf '%s\n' '12-01 17:40:01.000  1335  1400 E AndroidRuntime: FATAL EXCEPTION: lowpool[3]' \
      '12-01 17:40:01.000  1335  1400 E AndroidRuntime: Process: com.google.android.gms, PID: 1335')" \
  && expect "Emulator smoke OK"
run_case "a fatal exception in one of the app's own processes counts" 1 "$APK" FAKE_FATAL_AT=2 \
    "FAKE_BAD_LINE=$(printf '%s\n' '12-01 17:40:01.000  4300  4300 E AndroidRuntime: FATAL EXCEPTION: main' \
      '12-01 17:40:01.000  4300  4300 E AndroidRuntime: Process: com.openrs.dash.debug:hud, PID: 4300')" \
  && expect "::error::on DRIVE: Verifier rejected 0, FATAL EXCEPTION 1, ANR in com.openrs.dash.debug 0"
run_case "a fatal exception with no process line counts" 1 "$APK" FAKE_FATAL_AT=2 \
    "FAKE_BAD_LINE=E AndroidRuntime: FATAL EXCEPTION: main" \
  && expect "::error::on DRIVE: Verifier rejected 0, FATAL EXCEPTION 1, ANR in com.openrs.dash.debug 0"
# A failed call that printed raw output: the device log and the UI dump are never printed
if run_case "a failed log read prints none of the log" 1 "$APK" FAKE_FAIL=logcat-d; then
  has "::error::reading the log after the cold start: adb logcat -d failed (exit 1" && ! has "RAW-LOG-TEXT" && pass || bad "the log's text was printed, or no error"
fi
if run_case "a failed UI read prints none of the dump" 1 "$APK" FAKE_FAIL=dump; then
  has "::error::the UI read after the cold start (try 1 of 10): adb exec-out" && ! has "RAW-DUMP-TEXT" && pass || bad "the dump's text was printed, or no error"
fi
run_case "another app on top at the end fails" 1 "$APK" FAKE_FOREIGN_AT=2 \
  && expect "::error::at the end: the resumed activity is not com.openrs.dash.debug/com.openrs.dash.ui.MainActivity"
run_case "What's New still shown after GOT IT fails" 1 "$APK" FAKE_WHATSNEW=1 FAKE_WHATSNEW_STICKY=1 \
  && expect "::error::What's New is still shown after its GOT IT was tapped"
run_case "another app's activity on top fails, naming it" 1 "$APK" FAKE_FOREIGN=1 \
  && expect "::error::after the cold start: the resumed activity is not com.openrs.dash.debug/com.openrs.dash.ui.MainActivity (found: com.google.android.permissioncontroller/com.android.permissioncontroller.permission.ui.GrantPermissionsActivity )"
run_case "no DEMO label fails" 1 "$APK" FAKE_NO_DEMO=1 \
  && expect "::error::after the cold start: no DEMO label in the UI dump"
run_case "seven dumps with no idle state, then a readable one: the cold start has ten tries" 0 "$APK" FAKE_IDLE_FAILS=7 \
  && expect "Emulator smoke OK" "UI read after the cold start, try 7 of 10: uiautomator said 'ERROR: could not get idle state.'"
run_case "the waits between UI reads grow: the retry wait × (try + 1) / 2, at most 3 × the retry wait" 0 "$APK" FAKE_IDLE_FAILS=6 SMOKE_RETRY_S=1 \
  && expect "Emulator smoke OK" "UI read after the cold start, try 1 of 10: uiautomator said 'ERROR: could not get idle state.'" \
  && { [ "$(grep -o 'next try in [0-9]* s' "$WORK/out" | head -n 6 | tr '\n' ',')" = "next try in 1 s,next try in 1 s,next try in 2 s,next try in 2 s,next try in 3 s,next try in 3 s," ] && pass \
       || bad "waits: $(grep -o 'next try in [0-9]* s' "$WORK/out" | head -n 6 | tr '\n' ',')"; }
run_case "a dump that never reads fails after ten tries" 1 "$APK" FAKE_IDLE_FAILS=99 \
  && expect "::error::after the cold start: no readable UI dump in 10 tries (uiautomator said 'ERROR: could not get idle state.'; unreadable dump (no XML in 0 characters))"
run_case "an installed APK that hashes differently fails" 1 "$APK" FAKE_BAD_HASH=1 \
  && expect "::error::the installed APK's SHA-256 is 0000000000000000000000000000000000000000000000000000000000000000"
run_case "an install that does not answer fails, naming the step" 1 "$APK" FAKE_HANG=install SMOKE_ADB_LIMIT_S=1 \
  && expect "::error::installing the APK: adb install -r -g $APK did not answer within 1 s"
run_case "a dump that does not answer fails, naming the step" 1 "$APK" FAKE_HANG=dump SMOKE_ADB_LIMIT_S=1 \
  && expect "::error::the UI read after the cold start (try 1 of 10): adb exec-out"

# ── Arguments ──
run_case "no argument is refused" 1 - && expect "::error::usage: demo-smoke.sh"
run_case "a folder with two APKs is refused" 1 "$WORK/two" && expect "holds 2 APK files, expected exactly one"
run_case "a missing APK is refused" 1 "$WORK/none.apk" && expect "::error::no APK at $WORK/none.apk"

# ── demo-smoke-ui.py on its own ──
ui_case() {   # ui_case <name> <xml> <expected facts, one per line> [<density>]
  ran=$((ran + 1)); printf '%s' "$2" > "$WORK/ui.xml"
  local got; got=$(python3 -I "$UI" "$WORK/ui.xml" com.openrs.dash.debug ${4-} 2>&1)
  if [ "$got" = "$3" ]; then echo "PASS $1"; else echo "FAIL $1 — got:"; sed 's/^/    /' <<<"$got"; failures=$((failures + 1)); fi
}
ui_case "ui: a tab with an alert badge is found; another app's text never reaches the facts, nor counts as the DEMO label" \
'<hierarchy><node package="com.android.systemui" text="DEMO" bounds="[0,0][10,10]"/><node package="com.openrs.dash.debug" content-desc="PERF tab, alert" selected="true" text="" bounds="[216,2252][432,2348]"/></hierarchy>' \
'windows=2
ours=1
others=com.android.systemui
demo=0
whatsnew=none
tab.PERF=324 2300
selected=PERF
selectedby=flag
tabflags=PERF:1----:s:1
tabtree=PERF:1----/-/0/1/same'
ui_case "ui: a label that only starts with DEMO, and a tab with empty bounds, do not count" \
'<hierarchy><node package="com.openrs.dash.debug" text="DEMO MODE ON" bounds="[0,0][10,10]"/><node package="com.openrs.dash.debug" content-desc="DRIVE tab" selected="false" bounds="[0,0][0,0]"/></hierarchy>' \
'windows=2
ours=2
others=none
demo=0
whatsnew=none
selected=none
selectedby=none
tabflags=DRIVE:0----:s:1
tabtree=DRIVE:0----/-/0/1/same'
ui_case "ui: two tabs not clickable select none" \
'<hierarchy><node index="0" package="com.openrs.dash.debug" content-desc="DRIVE tab" selected="false" clickable="false" bounds="[0,2252][216,2348]"/><node package="com.openrs.dash.debug" content-desc="PERF tab" selected="false" clickable="false" bounds="[216,2252][432,2348]"/><node package="com.openrs.dash.debug" content-desc="THERMAL tab" selected="false" clickable="true" bounds="[432,2252][648,2348]"/><node package="com.openrs.dash.debug" content-desc="TRIP tab" selected="false" clickable="true" bounds="[648,2252][864,2348]"/><node package="com.openrs.dash.debug" content-desc="GARAGE tab" selected="false" clickable="true" bounds="[864,2252][1080,2348]"/></hierarchy>' \
'windows=5
ours=5
others=none
demo=0
whatsnew=none
tab.DRIVE=108 2300
tab.PERF=324 2300
tab.THERMAL=540 2300
tab.TRIP=756 2300
tab.GARAGE=972 2300
selected=none
selectedby=none
tabflags=DRIVE:0---0:s:1 PERF:0---0:s:1 THERMAL:0---1:s:1 TRIP:0---1:s:1 GARAGE:0---1:s:1
tabtree=DRIVE:0---0/0/0/1/same PERF:0---0/-/0/1/same THERMAL:0---1/-/0/1/same TRIP:0---1/-/0/1/same GARAGE:0---1/-/0/1/same'
ui_case "ui: with a tab missing, the one not clickable is not taken as selected" \
'<hierarchy><node index="0" package="com.openrs.dash.debug" content-desc="DRIVE tab" selected="false" clickable="false" bounds="[0,2252][216,2348]"/><node package="com.openrs.dash.debug" content-desc="PERF tab" selected="false" clickable="true" bounds="[216,2252][432,2348]"/><node package="com.openrs.dash.debug" content-desc="THERMAL tab" selected="false" clickable="true" bounds="[432,2252][648,2348]"/><node package="com.openrs.dash.debug" content-desc="TRIP tab" selected="false" clickable="true" bounds="[648,2252][864,2348]"/></hierarchy>' \
'windows=4
ours=4
others=none
demo=0
whatsnew=none
tab.DRIVE=108 2300
tab.PERF=324 2300
tab.THERMAL=540 2300
tab.TRIP=756 2300
selected=none
selectedby=none
tabflags=DRIVE:0---0:s:1 PERF:0---1:s:1 THERMAL:0---1:s:1 TRIP:0---1:s:1
tabtree=DRIVE:0---0/0/0/1/same PERF:0---1/-/0/1/same THERMAL:0---1/-/0/1/same TRIP:0---1/-/0/1/same'
ui_case "ui: a dump of every window: windows counted, another app's GOT IT and tab ignored, a window with no tree read as none" \
'<?xml version="1.0" ?><displays><display id="0"><window index="0" title="w" type="TYPE_SYSTEM"><hierarchy rotation="0"><node package="com.android.systemui" text="GOT IT" content-desc="PERF tab" selected="true" bounds="[0,0][10,10]"/></hierarchy></window><window index="1" title="w" type="TYPE_APPLICATION"></window></display></displays>' \
'windows=2
ours=0
others=com.android.systemui
demo=0
whatsnew=none
selected=none
selectedby=none
tabflags=none
tabtree=none'
ui_case "ui: a tab's state is read from its node when the description is on Compose's fake child, never from a larger parent" \
'<hierarchy><node package="com.openrs.dash.debug" content-desc="" selected="true" clickable="false" bounds="[0,2252][216,2348]"><node index="0" package="com.openrs.dash.debug" content-desc="DRIVE tab" selected="false" clickable="false" bounds="[0,2252][216,2348]"/></node><node package="com.openrs.dash.debug" content-desc="" selected="true" bounds="[0,0][1080,2400]"><node package="com.openrs.dash.debug" content-desc="PERF tab" selected="false" clickable="true" bounds="[216,2252][432,2348]"/></node></hierarchy>' \
'windows=2
ours=4
others=none
demo=0
whatsnew=none
tab.DRIVE=108 2300
tab.PERF=324 2300
selected=DRIVE
selectedby=flag
tabflags=DRIVE:1---0:p:1 PERF:0---1:s:1
tabtree=DRIVE:0---0/0/0/1/same>1---0/-/1/0/same PERF:0---1/-/0/1/same>1----/-/1/0/in'
ui_case "ui: a tab node that holds its own state is read itself, even as the first child of the bar" \
'<hierarchy><node package="com.openrs.dash.debug" content-desc="" selected="false" clickable="false" bounds="[0,2252][1080,2348]"><node index="0" package="com.openrs.dash.debug" content-desc="DRIVE tab" selected="true" clickable="false" bounds="[0,2252][216,2348]"/></node></hierarchy>' \
'windows=1
ours=2
others=none
demo=0
whatsnew=none
tab.DRIVE=108 2300
selected=DRIVE
selectedby=flag
tabflags=DRIVE:1---0:s:1
tabtree=DRIVE:1---0/0/0/1/same>0---0/-/1/0/in'
ui_case "ui: a description node that is not the first child does not take its parent's state" \
'<hierarchy><node package="com.openrs.dash.debug" content-desc="" selected="true" clickable="false" bounds="[0,2252][216,2348]"><node index="1" package="com.openrs.dash.debug" content-desc="DRIVE tab" selected="false" clickable="false" bounds="[0,2252][216,2348]"/></node></hierarchy>' \
'windows=1
ours=2
others=none
demo=0
whatsnew=none
tab.DRIVE=108 2300
selected=none
selectedby=none
tabflags=DRIVE:0---0:s:1
tabtree=DRIVE:0---0/1/0/1/same>1---0/-/1/0/same'
ui_case "ui: an odd package name is withheld" \
'<hierarchy><node package="not a package" text="x" bounds="[0,0][10,10]"/></hierarchy>' \
'windows=1
ours=0
others=<other>
demo=0
whatsnew=none
selected=none
selectedby=none
tabflags=none
tabtree=none'
ui_case "ui: a dump that is not XML says so, with no text of it" 'ERROR: could not get idle state.' 'unreadable dump (no XML in 32 characters)'
ui_case "ui: a broken dump gives the parser's position only" '<hierarchy><node text="SECRET-TEXT" </hierarchy>' 'unreadable dump (ParseError at line 1 column 36 of 48 characters)'
ui_case "ui: text before the XML and a control character are dropped" \
"junk before<?xml version='1.0' ?><hierarchy><node package=\"com.openrs.dash.debug\" text=\"a$(printf '\002')b\" content-desc=\"TRIP tab\" selected=\"true\" bounds=\"[648,2252][864,2348]\"/></hierarchy>" \
'windows=1
ours=1
others=none
demo=0
whatsnew=none
tab.TRIP=756 2300
selected=TRIP
selectedby=flag
tabflags=TRIP:1----:s:1
tabtree=TRIP:1----/-/0/1/same'

# Text faults at 420 dpi (2 dp = 5.25 px slack, 3 dp = 7.875 px gap): an overlap; a caption run into its unit; a reading
# and its short unit; a gap of 3 dp; a page's text under the tab bar (another scroller); a text inside another; another
# app's text; one in another window
F_HEAD='windows=3
ours=11
others=com.android.systemui
demo=0
whatsnew=none
selected=none
selectedby=none
tabflags=none
tabtree=none'
ui_case "ui: with a density, texts over each other or run together are counted by bounds; units, gaps, other scrollers and parents are not" \
'<hierarchy><node package="com.openrs.dash.debug" text="" scrollable="true" bounds="[0,0][1080,2400]"><node package="com.openrs.dash.debug" text="ENGINE" bounds="[0,100][300,160]"/><node package="com.openrs.dash.debug" text="RPM" bounds="[290,110][400,170]"/><node package="com.openrs.dash.debug" text="SPEED" bounds="[500,100][600,160]"/><node package="com.openrs.dash.debug" text="km/h" bounds="[603,100][700,160]"/><node package="com.openrs.dash.debug" text="234" bounds="[0,300][100,360]"/><node package="com.openrs.dash.debug" text="°F" bounds="[100,300][150,360]"/><node package="com.openrs.dash.debug" text="OIL" bounds="[300,300][400,360]"/><node package="com.openrs.dash.debug" text="TEMP" bounds="[408,300][500,360]"/><node package="com.openrs.dash.debug" text="PAGE" bounds="[0,2252][300,2348]"/></node><node package="com.openrs.dash.debug" text="DRIVE" bounds="[0,2252][216,2348]"/><node package="com.android.systemui" text="12:00" bounds="[0,100][300,160]"/></hierarchy>' \
"$F_HEAD
tripcontrols=none
textfaults=2
textfaultat=overlap@0,100,300,160+290,110,400,170 together@500,100,600,160+603,100,700,160" 420
ui_case "ui: with a density, a text inside another and texts in two windows are not faults; without one, no text facts" \
'<?xml version="1.0" ?><displays><display id="0"><window index="0"><hierarchy><node package="com.openrs.dash.debug" text="GOT IT" bounds="[0,0][500,200]"><node package="com.openrs.dash.debug" text="GOT" bounds="[0,0][250,200]"/></node></hierarchy></window><window index="1"><hierarchy><node package="com.openrs.dash.debug" text="UNDER" bounds="[0,0][500,200]"/></hierarchy></window></display></displays>' \
'windows=2
ours=3
others=none
demo=0
whatsnew=250 100
selected=none
selectedby=none
tabflags=none
tabtree=none
tripcontrols=none
textfaults=0
textfaultat=none' 420
ui_case "ui: with a density, a text cut with an ellipsis or a lone symbol touching a label is not run together" \
'<hierarchy><node package="com.openrs.dash.debug" text="within ST…" bounds="[0,100][300,160]"/><node package="com.openrs.dash.debug" text="›" bounds="[300,100][330,160]"/><node package="com.openrs.dash.debug" text="ENGINE OIL" bounds="[0,300][600,360]"/><node package="com.openrs.dash.debug" text="↑" bounds="[600,300][640,360]"/><node package="com.openrs.dash.debug" text="SPEED" bounds="[0,500][100,560]"/><node package="com.openrs.dash.debug" text="mph" bounds="[100,500][160,560]"/></hierarchy>' \
'windows=6
ours=6
others=none
demo=0
whatsnew=none
selected=none
selectedby=none
tabflags=none
tabtree=none
tripcontrols=none
textfaults=1
textfaultat=together@0,500,100,560+100,500,160,560' 420
ui_case "ui: a density that is not a number is refused" '<hierarchy/>' 'usage: the density is a whole number of dpi' x

# ── The workflow's own claims (.github/workflows/emulator-smoke.yml): only the label starts it, read-only token, no
#    secret, only the screenshots uploaded (7 days), no credentials left in the checkout, the nightly's emulator start,
#    then this smoke ──
WF="$DIR/../../.github/workflows/emulator-smoke.yml"
ran=$((ran + 1))
if ! command -v ruby >/dev/null 2>&1; then echo "FAIL the workflow's shape — ruby not found"; failures=$((failures + 1))
else
  why=$(ruby -ryaml -e '
    wf = YAML.safe_load(File.read(ARGV[0])); text = File.read(ARGV[0]); w = []
    on = wf["on"] || wf[true]
    w << "triggers #{on.keys.inspect}" unless on.keys == ["pull_request"]
    w << "types #{on["pull_request"]["types"].inspect}" unless on["pull_request"]["types"] == %w[labeled synchronize reopened]
    w << "workflow permissions #{wf["permissions"].inspect}" unless wf["permissions"] == { "contents" => "read" }
    w << "#{wf["jobs"].size} jobs" unless wf["jobs"].keys == ["smoke"]
    j = wf["jobs"]["smoke"] || {}
    w << "job permissions #{j["permissions"].inspect}" unless j["permissions"] == { "contents" => "read" }
    want_if = "(github.event.action == '\''labeled'\'' && github.event.label.name == '\''emulator-smoke'\'') || " \
              "(github.event.action != '\''labeled'\'' && contains(github.event.pull_request.labels.*.name, '\''emulator-smoke'\''))"
    w << "condition #{j["if"].inspect}" unless j["if"] == want_if
    w << "names a secret" if text.include?("secrets.")
    w << "declares an environment" if j.key?("environment")
    st = j["steps"] || []
    # The one upload: demo screenshots only, 7 days (owner decision 2026-11-30), from the folder the smoke writes them to
    ups = st.select { |x| x["uses"].to_s.start_with?("actions/upload-artifact") }
    shots = "${{ runner.temp }}/emulator-screens"
    smoke = st.find { |x| x["run"].to_s.include?("demo-smoke.sh android/") } || {}
    w << "the smoke step env #{smoke["env"].inspect}" unless smoke["env"] == { "SMOKE_SHOTS_DIR" => shots }
    if ups.size != 1 then w << "#{ups.size} upload steps"
    else
      u = ups[0]; uw = u["with"] || {}
      w << "upload #{uw.inspect}" unless uw == { "name" => "emulator-screens", "path" => "#{shots}/*.png",
                                               "retention-days" => 7, "if-no-files-found" => "ignore" }
      w << "upload condition #{u["if"].inspect}" unless u["if"] == "${{ !cancelled() }}"
      w << "the upload is not the last step" unless st.last.equal?(u)
    end
    co = st.find { |x| x["uses"].to_s.start_with?("actions/checkout@") }
    w << "checkout keeps credentials" unless co && co.dig("with", "persist-credentials") == false
    runs = st.map { |x| x["run"].to_s.strip }
    order = ["bash android/scripts/test-demo-smoke.sh", "./gradlew assembleDebug --no-daemon",
             "bash android/scripts/start-emulator.sh \"system-images;android-36;google_apis;x86_64\" 420",
             "bash android/scripts/demo-smoke.sh android/app/build/outputs/apk/debug"]
    idx = order.map { |c| runs.index { |r| r.lines.map(&:strip).include?(c) } }
    w << "steps out of order or missing: #{order.zip(idx).inspect}" unless idx.none?(&:nil?) && idx == idx.sort
    w << "the smoke is not the last run step" unless runs.reject(&:empty?).last == order.last
    puts w.join("; ")' "$WF" 2>&1)
  if [ -z "$why" ]; then echo "PASS the workflow's shape: label-only start, read-only, no secret, only the screenshots uploaded, its steps in order"
  else echo "FAIL the workflow's shape — $why"; failures=$((failures + 1)); fi
fi

# ── The temporary diagnostic workflow is not a smoke check and cannot dispatch elsewhere ──
WF_DIAG="$DIR/../../.github/workflows/emulator-log-read-diagnostic.yml"
ran=$((ran + 1))
if ! command -v ruby >/dev/null 2>&1; then
  echo "FAIL diagnostic workflow's shape — ruby not found"; failures=$((failures + 1))
else
  cat > "$WORK/diag-shape.rb" <<'RUBY'
require "yaml"

def shape_errors(wf, source)
    w = []
    on = wf["on"] || wf[true]
    w << "nonisolated trigger" unless on == {"push"=>{"branches"=>["diagnostic/emulator-log-read-d049311"]}}
    w << "wrong workflow name" unless wf["name"] == "Emulator log-read diagnostic"
    w << "unexpected workflow permissions" unless wf["permissions"] == {"contents"=>"read"}
    w << "unexpected job list" unless wf["jobs"].keys == ["probe"]
    job = wf["jobs"]["probe"]
    w << "smoke check reused" unless job["name"] == "Log-read diagnostic only (API 36, not smoke)"
    w << "unexpected job permissions" unless job["permissions"] == {"contents"=>"read"}
    w << "external repository trigger" unless job["if"] == "github.repository == " + 39.chr + "klexical/openRS_" + 39.chr
    w << "secret or artifact" if source.include?("secrets.") || source.include?("upload-artifact")
    co = job["steps"].find { |x| x["uses"].to_s.start_with?("actions/checkout@") }
    w << "credentials or missing parent history" unless co.dig("with", "persist-credentials") == false && co.dig("with", "fetch-depth") == 4
    runs = job["steps"].map { |x| x["run"].to_s }
    scope = <<~'SCOPE'
      test "$(git rev-parse HEAD^)" = 4c6d92fe406a926f77e20a50aaf234f9042a8edf
      test "$(git rev-parse HEAD^^)" = 31eaeeb0f6132608391a376fcf9f87837dbac939
      test "$(git rev-parse HEAD^^^)" = d0493119e75c526c08a8254e3ff039c76711c3e3
      test "$(git rev-parse 'HEAD^^{tree}')" = cc6beacd51f887994db0ec9fb55e1da8f7c182ae
      test "$(git rev-list --parents -n 1 HEAD | wc -w)" = 2
      test "$(git rev-list --parents -n 1 HEAD^ | wc -w)" = 2
      test "$(git rev-list --parents -n 1 HEAD^^ | wc -w)" = 2
      expected=$(printf '%s\n' .github/workflows/emulator-log-read-diagnostic.yml android/scripts/demo-smoke-log-probe.py android/scripts/demo-smoke.sh android/scripts/test-demo-smoke.sh | sort)
      actual=$(git diff --name-only HEAD^^^ HEAD | sort)
      test "$actual" = "$expected"
      corrected=$(printf '%s\n' .github/workflows/emulator-log-read-diagnostic.yml android/scripts/demo-smoke-log-probe.py android/scripts/demo-smoke.sh android/scripts/test-demo-smoke.sh | sort)
      test "$(git diff --name-only HEAD^ HEAD | sort)" = "$corrected"
    SCOPE
    w << "missing exact parent/scope guard" unless runs.count(scope) == 1
    invocation = 'bash android/scripts/demo-smoke.sh --log-read-diagnostic android/app/build/outputs/apk/debug | tee "$receipt"'
    # Only the exact, pinned scope allow-list is exempt. Any other textual script reference
    # (even after shell operators or as a quoted/relative path) must be the sole final command.
    # The test-demo-smoke.sh filename is not a demo-smoke.sh reference.
    refs = runs.reject { |r| r == scope }.flat_map { |r| r.lines.map(&:strip) }.grep(/(?<![\w-])demo-smoke\.sh(?![\w.-])/)
    final_refs = runs.last.to_s.lines.map(&:strip).grep(/(?<![\w-])demo-smoke\.sh(?![\w.-])/)
    w << "diagnostic not exclusive final action" unless refs == [invocation] && final_refs == [invocation]
    w
end

source = File.read(ARGV[0])
wf = YAML.safe_load(source)
steps = wf["jobs"]["probe"]["steps"]
last = steps.last
mode = ARGV[1]
case mode
when "plain-smoke"
  last["run"] = last["run"].sub(" --log-read-diagnostic", "")
when "wrong-mode"
  last["run"] = last["run"].sub("--log-read-diagnostic", "--other-diagnostic")
when "extra-final"
  last["run"] += "bash android/scripts/demo-smoke.sh android/app/build/outputs/apk/debug\n"
when "extra-earlier"
  steps.insert(-2, {"run" => "true && bash ./android/scripts/demo-smoke.sh android/app/build/outputs/apk/debug\n"})
when "extra-quoted"
  last["run"] += './"android/scripts/demo-smoke.sh" android/app/build/outputs/apk/debug' + "\n"
when "extra-diagnostic"
  steps.insert(-2, {"run" => "bash android/scripts/demo-smoke.sh --log-read-diagnostic android/app/build/outputs/apk/debug | tee \"$receipt\"\n"})
when "after-final"
  steps << {"run" => "echo not-the-final-action\n"}
when "wrong-parent"
  step = steps.find { |x| x["name"] == "Verify exact diagnostic parent and scope" }
  step["run"] = step["run"].sub("4c6d92fe406a926f77e20a50aaf234f9042a8edf", "d0493119e75c526c08a8254e3ff039c76711c3e3")
when "wrong-depth"
  step = steps.find { |x| x["uses"].to_s.start_with?("actions/checkout@") }
  step["with"]["fetch-depth"] = 3
when "extra-path"
  step = steps.find { |x| x["name"] == "Verify exact diagnostic parent and scope" }
  step["run"] = step["run"].sub("corrected=$(printf", "extra=app-code\ncorrected=$(printf")
when "actual"
else
  abort "unknown shape fixture"
end
puts shape_errors(wf, source).join("; ")
RUBY
  # Use the same real Ruby guard for actual workflow and negative mutations.
  why=$(ruby "$WORK/diag-shape.rb" "$WF_DIAG" actual 2>&1); shape_rc=$?
  if [ "$shape_rc" = 0 ] && [ -z "$why" ]; then echo "PASS diagnostic workflow's isolated trigger, scope, read-only job and distinct gate"
  else echo "FAIL diagnostic workflow's shape — $why"; failures=$((failures + 1)); fi
  for shape in plain-smoke wrong-mode extra-final extra-earlier extra-quoted extra-diagnostic after-final wrong-parent wrong-depth extra-path; do
    ran=$((ran + 1))
    want="diagnostic not exclusive final action"
    case "$shape" in
      wrong-parent|extra-path) want="missing exact parent/scope guard" ;;
      wrong-depth) want="credentials or missing parent history" ;;
    esac
    why=$(ruby "$WORK/diag-shape.rb" "$WF_DIAG" "$shape" 2>&1); shape_rc=$?
    if [ "$shape_rc" = 0 ] && [[ "$why" == *"$want"* ]]; then echo "PASS diagnostic workflow shape rejects: $shape"
    else echo "FAIL diagnostic workflow shape accepted or failed unexpectedly: $shape — $why"; failures=$((failures + 1)); fi
  done

  # Extract the actual final workflow run step, rather than reproduce it in the mock. Fake outcomes exercise the
  # adapter that recognizes the intentional non-smoke exit code and exact comparison/finish markers.
  ruby -ryaml -e 'puts YAML.safe_load(File.read(ARGV[0]))["jobs"]["probe"]["steps"].last["run"]' "$WF_DIAG" > "$WORK/diag-wrapper.sh"
  mkdir -p "$WORK/wrapper-bin"
  cat > "$WORK/wrapper-bin/bash" <<'WRAP_STUB'
#!/bin/sh
[ "$1" = android/scripts/demo-smoke.sh ] && [ "$2" = --log-read-diagnostic ] || exit 99
case "$WRAP_CASE" in
  missing-ready) : ;;
  duplicate-ready)
    echo 'Demo readiness confirmed for the cold-start process; replay may proceed'
    echo 'Demo readiness confirmed for the cold-start process; replay may proceed' ;;
  *) echo 'Demo readiness confirmed for the cold-start process; replay may proceed' ;;
esac
case "$WRAP_CASE" in
  complete|exit-zero|incomplete|positive|smoke|duplicate|missing-ready|duplicate-ready)
    echo 'Log probe pre-trip-frames: comparison=both-usable; diagnostic only, no smoke clearance'
    echo 'Log probe post-trip-frames: comparison=explicit-only-usable; diagnostic only, no smoke clearance'
    echo 'Log-read diagnostic complete: two comparison phases; no smoke clearance' ;;
  missing-phase)
    echo 'Log probe pre-trip-frames: comparison=both-usable; diagnostic only, no smoke clearance'
    echo 'Log-read diagnostic complete: two comparison phases; no smoke clearance' ;;
esac
case "$WRAP_CASE" in
  exit-zero) exit 0 ;;
  incomplete) exit 4 ;;
  positive) exit 1 ;;
  smoke) echo 'Emulator smoke OK'; exit 3 ;;
  duplicate) echo 'Log-read diagnostic complete: two comparison phases; no smoke clearance'; exit 3 ;;
  *) exit 3 ;;
esac
WRAP_STUB
  chmod +x "$WORK/wrapper-bin/bash"
  actual_bash=$(command -v bash)
  for wrap in complete exit-zero incomplete positive missing-phase missing-marker smoke duplicate missing-ready duplicate-ready; do
    ran=$((ran + 1)); want=1; [ "$wrap" != complete ] || want=0
    PATH="$WORK/wrapper-bin:$PATH" WRAP_CASE="$wrap" "$actual_bash" -e "$WORK/diag-wrapper.sh" > "$WORK/wrap-out" 2>&1
    got=$?
    if [ "$got" = "$want" ]; then echo "PASS diagnostic workflow adapter: $wrap"
    else echo "FAIL diagnostic workflow adapter: $wrap — exit $got expected $want"; failures=$((failures + 1)); fi
  done
fi

[ "$ran" -gt 0 ] || { echo "demo smoke checks: no case ran"; exit 1; }
if [ "$failures" -eq 0 ]; then echo "demo smoke checks: all $ran passed"; else echo "demo smoke checks: $failures of $ran failed"; exit 1; fi
