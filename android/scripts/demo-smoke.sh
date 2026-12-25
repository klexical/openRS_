#!/usr/bin/env bash
# demo-smoke.sh <debug APK, or the folder holding exactly one> — the emulator smoke of a debug build in demo mode, on a
# booted emulator (start-emulator.sh), for .github/workflows/emulator-smoke.yml. Drives the app as a user does, through
# adb only: no screen file is touched and no adapter is needed (demo mode, .claude/rules/demo-mode.md).
#   1. The Play Store is disabled (fresh Play-services images kill the app, .claude/rules/build-release.md), the screen is
#      set to 864x1920 at 336 dpi (411 x 914 dp; the runner's emulator panel is 1080x1920, and a
#      size larger than the panel is not applied, so every size here fits inside it), the APK is installed with its runtime permissions granted (-g: no
#      permission dialog covers the app), and the installed file's SHA-256 must equal the APK's.
#   2. The log is cleared BEFORE the cold start (`am start -S … --es demo driving`), so every log check covers the run.
#   3. Demo is paused (`--es demo at:2.5`) for the UI reads: `uiautomator dump` needs an idle screen, and live demo values
#      change many times a second. A What's New dialog is closed by its GOT IT button.
#   4. Each bottom-nav tab (DRIVE, PERF, THERMAL, TRIP, GARAGE) is tapped at the centre the UI dump gives for its node
#      ("<NAME> tab"), and the next dump must show that tab selected (its selected flag, else the only tab not
#      clickable, as Compose's source exposes a selected tab; the runs so far read the flag) and the header's DEMO label.
#   5. On DRIVE, each demo scenario runs live for a while (idle, driving, warning, loss, cooldown, launch); on TRIP, each
#      sample state (`--es trippreview` history … export), clearing the previous sample between previews.
#   6. After every step: the app's process is the one started (not gone, not restarted), and the log since the cold start
#      has no verifier rejection, fatal exception, ANR or native fatal signal of the app. The app's activity must be the
#      resumed one after the start and at the end.
#   7. Frame timing (#520), a report that fails nothing: on DRIVE in demo driving, then on TRIP with a 3,600-point
#      recording (`--es trippreview recording:3600`), the window's frames are reset (`dumpsys gfxinfo <pkg> reset`), left
#      to run for SMOKE_FRAMES_S (20 s) and read back: frames, janky, 50th / 90th / 99th percentile and the frames over
#      32 ms (the histogram's buckets above 32 ms, #520's edge). The emulator draws in software (swangle), so the figures
#      compare tabs within one run; they are not a phone's. The run states a verdict: when DRIVE's own median frame is
#      over 32 ms the emulator is too slow to judge #520 at all, and the table says so instead of a comparison.
#   8. Large fonts (#293, #508, #559): for each pass of SMOKE_FONT_PASSES ("<dp>:<font scale>", by default 360 dp at
#      1.3 and 2.0, and 411 dp at 2.0), the screen is set to that size (360 dp: 960x1920 at 427 dpi, 360 x 720 dp; 411 dp:
#      864x1920 at 336 dpi, 411 x 914 dp; each read back from `wm size`) and the system font to that scale (`settings put system font_scale`, which recreates the activity in
#      the same process), DRIVE is paused mid-pull (`--es demo at:9.5` in demo driving), each tab is read and
#      photographed, and on TRIP the recording, paused and replay samples (the chips over the route card, #293; the
#      replay's controls, #559). Each of those UI reads is checked for texts drawn over each other or run together
#      (demo-smoke-ui.py's textfaults, TextFitAudit's rule); every fault is named by its pass, screen and bounds, the run
#      goes on to the end and then fails. The screen and the font are put back (411 dp, font 1.0) before the end.
#      Recording and paused previews must also show their enabled controls above the tabs at full touch height.
#      A letter cut at a box's edge or a word broken across lines is not readable from a UI dump: the Robolectric
#      screenshot tests' TextFitAudit checks those; here the screenshots show them to a person.
#   9. The opening per app task (#213), after the end's reads: the debug build's startup trace (StartupTrace, the log
#      tag openRS_Startup) writes "opening: visible" once for each opening screen shown. Counted within uniquely marked
#      intervals in the main log buffer (missing markers fail the check): Home and a launch of the same task must show
#      none (a resume); a launch into a NEW task
#      (`am start -f 0x18000000`: new task, even when one exists) while the process stays the one from the cold start
#      must show one. That is the case the per-process gate missed: a new task after a Recents dismissal with the
#      process kept alive. The demo process is not kept alive by a foreground service, so a real Recents dismissal
#      here would end it and prove only a cold start; the second task keeps the process and asks the same question.
# Screenshots (owner decision 2026-11-30: demo mode only, a run artifact kept 7 days): with SMOKE_SHOTS_DIR set, one PNG
# per tab (paused), demo scenario, trip preview and the frame check's TRIP, written there as NN-<what>.png; the workflow
# uploads that folder. Without it no screenshot is taken. A screenshot is never printed or read back here.
# What it prints: step names, tab and scenario names, counts, coordinates, package names, frame figures. Never a dump, a
# screenshot or the whole device log: a failure prints only the log's crash lines and the app's own process lines (the last 40), with
# any line naming a key
# left out and key-shaped values redacted, as launch-check.sh does. Nothing is written outside a temporary folder, which
# is removed. Every adb call runs under `timeout` with a step name. One line goes to $GITHUB_STEP_SUMMARY when set.
# It reads the UI text tree, not pixels: a node shown in a dump can still be covered (.claude/rules/ui-compose.md).
# SMOKE_ADB_LIMIT_S (60), SMOKE_SETTLE_S (10, after the cold start), SMOKE_STEP_S (3, after a tap or an intent) and
# SMOKE_FRAME_S (6, after a pause request) and SMOKE_RETRY_S (10, the first wait between UI read tries) are for the tests
# (scripts/test-demo-smoke.sh).
# Separate investigation: --log-read-diagnostic <APK> prepares the same cold-start and 3,600-point sample,
# takes bounded read-only log comparisons before/after the sample, then exits 3 (complete diagnostic, NOT smoke
# clearance), 4 (inconclusive reads), or 1 (positive failure/setup fault). The ordinary workflow never uses this mode.
set -euo pipefail
DIAGNOSTIC=0
if [ "${1-}" = --log-read-diagnostic ]; then DIAGNOSTIC=1; shift; fi
PKG=com.openrs.dash.debug; ACTIVITY=com.openrs.dash.ui.MainActivity; COMPONENT="$PKG/$ACTIVITY"
ADB_LIMIT_S="${SMOKE_ADB_LIMIT_S:-60}"; SETTLE_S="${SMOKE_SETTLE_S:-10}"; STEP_S="${SMOKE_STEP_S:-3}"
FRAME_S="${SMOKE_FRAME_S:-6}"   # after `at:2.5`: the replay runs from 0 in real time before it pauses
RETRY_S="${SMOKE_RETRY_S:-10}"
FRAMES_S="${SMOKE_FRAMES_S:-20}"   # each frame-timing window (#520)
SHOTS_DIR="${SMOKE_SHOTS_DIR-}"; SHOTS=0
FRAME_POINTS=3600                  # #520's hour-long recording at 1 Hz
FONT_PASSES="${SMOKE_FONT_PASSES-360:1.3 360:2.0 411:2.0}"   # the large-font passes (header item 8); empty: none
FONT_PREVIEWS="recording paused replay"
UI_DPI=""                          # set during a large-font pass: the UI reads then check the texts too
FAULTS=0; FAULT_WHERE=""; FONT_READS=0; FONT_DONE=0
CONTROL_FAULTS=0
# Ten tries, the wait growing from RETRY_S to 3 × RETRY_S (10, 15, 20, 25, then 30 s; 220 s in all): on the runner's
# API 36 image a read can find no tree for the app's window for a while after the cold start, although the app is
# resumed and focused. A read that works took up to about 40 s there; with 6 tries 10 s apart, passing runs needed 5
# and runs with no crash failed on the 6th
DUMP_TRIES=10
TABS="DRIVE PERF THERMAL TRIP GARAGE"
SCENARIOS="idle driving warning loss cooldown launch"
PREVIEWS="history selected recording paused summary compare replay export"
DUMP_PATH=/data/local/tmp/demo-smoke.xml
DIR="$(cd "$(dirname "$0")" && pwd)"
STEP="the argument checks"; PID1=""; CHECKS=0

summary() { [ -z "${GITHUB_STEP_SUMMARY-}" ] || echo "$*" >> "$GITHUB_STEP_SUMMARY"; }
# redact: the two key shapes an APK of this app can hold (launch-check.sh's rule): the Maps key, any appid= value, and a
# standalone run of exactly 32 hex characters. This job builds without keys; the filter stays for any build.
redact() {
  sed -E -e 's/AIza[0-9A-Za-z_-]{35,}/AIza<redacted>/g; s/appid=[^&[:space:]]+/appid=<redacted>/g' \
    -e ':a' -e 's/(^|[^0-9A-Fa-f])[0-9A-Fa-f]{32}([^0-9A-Fa-f]|$)/\1<redacted>\2/' -e 'ta'
}
crash_lines() {
  local out st=0
  echo "--- the device log's crash lines and the app's own process lines (the last 40)"
  out=$(timeout 10 adb logcat -d -b main,system,crash 2>/dev/null) || st=$?
  if [ "$st" -ne 0 ] && [ -z "$out" ]; then echo "(could not read: adb logcat, exit $st)"; return; fi
  # Crash lines of any process, and process lines (starts, deaths, kills) only when they name the app: other apps'
  # starts and the low-memory killer's kills filled the 40 lines of a red run. The shell's own runtime lines (each
  # uiautomator call starts one) are left out.
  out=$(grep -E "AndroidRuntime|Fatal signal|Verifier rejected|ANR in|$PKG" <<<"$out" \
    | grep -v -E 'AndroidRuntime: (>>>>>> START|Using default boot image|Leaving lock profiling|Calling main entry|Shutting down VM)' \
    | grep -v -i 'key' | redact | tail -n 40 || true)
  if [ -z "$out" ]; then echo "(no matching lines)"; else printf '%s\n' "$out"; fi
  echo "--- end of the crash lines"
}
REPORTED=0
fail() {
  echo "::error::$*"; REPORTED=1
  if [ "$DIAGNOSTIC" = 1 ]; then
    summary "Log-read diagnostic stopped: $*; no smoke clearance"
  else
    crash_lines
    summary "Emulator smoke failed: $*"
  fi
  exit 1
}

[ $# -eq 1 ] || { echo "::error::usage: demo-smoke.sh [--log-read-diagnostic] <debug APK, or the folder holding exactly one>"; exit 1; }
if [ "$DIAGNOSTIC" = 1 ]; then
  [ -z "$SHOTS_DIR" ] || { echo "::error::log-read diagnostic must not write screenshots"; exit 1; }
  echo "Log-read DIAGNOSTIC ONLY: not the emulator smoke or a performance verdict"
  summary "Log-read DIAGNOSTIC ONLY: not smoke clearance"
fi
APK="$1"
if [ -d "$APK" ]; then
  n=$(find "$APK" -maxdepth 1 -name '*.apk' | wc -l | tr -d ' ')
  [ "$n" = 1 ] || { echo "::error::$APK holds $n APK files, expected exactly one"; exit 1; }
  APK=$(find "$APK" -maxdepth 1 -name '*.apk')
fi
[ -f "$APK" ] || { echo "::error::no APK at $APK"; exit 1; }
if [ -n "$SHOTS_DIR" ]; then
  mkdir -p "$SHOTS_DIR" && [ -z "$(ls -A "$SHOTS_DIR")" ] || { echo "::error::SMOKE_SHOTS_DIR $SHOTS_DIR is not an empty folder"; exit 1; }
fi
command -v adb >/dev/null 2>&1 || { echo "::error::adb is not on PATH"; exit 1; }
command -v python3 >/dev/null 2>&1 || { echo "::error::python3 is not on PATH (the UI dump reader)"; exit 1; }
WORK=$(mktemp -d "${TMPDIR:-/tmp}/demo-smoke.XXXXXX")
on_exit() {
  local status=$?
  if [ "$status" -ne 0 ] && [ "$REPORTED" -eq 0 ]; then
    echo "::error::the smoke stopped during $STEP (exit $status) without a message of its own"
    if [ "$DIAGNOSTIC" = 1 ]; then
      summary "Log-read diagnostic stopped during $STEP (exit $status); no smoke clearance"
    else
      crash_lines
      summary "Emulator smoke failed during $STEP (exit $status)"
    fi
  fi
  rm -rf "$WORK"
}
trap on_exit EXIT

# call [--private] <step> <adb args...>: adb under the time limit; its stdout (CR removed) is in OUT. A failed call or one
# that does not answer ends the smoke, named by its step; --private never prints what the call printed (the device log).
call() {
  local private=0 status=0 err args; if [ "$1" = --private ]; then private=1; shift; fi
  STEP="$1"; shift; args="$*"
  timeout "$ADB_LIMIT_S" adb "$@" > "$WORK/out" 2> "$WORK/err" || status=$?
  OUT=$(tr -d '\r' < "$WORK/out")
  [ "$status" -ne 0 ] || return 0
  if [ "$DIAGNOSTIC" = 1 ]; then
    err="$(wc -c < "$WORK/out" | tr -d ' ') stdout bytes, $(wc -c < "$WORK/err" | tr -d ' ') stderr bytes (private)"
  else
    [ -z "$OUT" ] || [ "$private" -eq 1 ] || echo "$OUT" | tail -n 20
    err=$(tr -d '\r' < "$WORK/err" | tr '\n' ' ')
  fi
  if [ "$status" -eq 124 ]; then fail "$STEP: adb ${args:0:160} did not answer within $ADB_LIMIT_S s"
  else fail "$STEP: adb ${args:0:160} failed (exit $status: ${err:0:300})"; fi
}
# fact <key>: a value from the last UI read (demo-smoke-ui.py's facts)
fact() { sed -n "s/^$1=//p" "$WORK/facts" | head -n 1 || true; }
# intent <extra> <value>: hand a debug extra to the running app (onNewIntent needs --activity-single-top, CLAUDE.md)
intent() {
  call "sending --es $1 $2" shell am start --activity-single-top -n "$COMPONENT" --es "$1" "$2"
}
# TripPage drops sample selections and modal sheets on off. Let Compose observe
# that state before the next intent, or Compare can cover Replay in the capture.
clear_preview() {
  intent trippreview off
  pause "after clearing trippreview $1" "$STEP_S"
}
pause() { STEP="the wait $1"; sleep "$2"; }
# alive <where>: the app's process is the one the cold start made. `|| true` on the device: pidof exits 1 when nothing
# matches, so adb's status is about the connection only (.claude/rules/build-release.md)
alive() {
  call "the process check $1" shell "pidof $PKG || true"
  [ -n "$OUT" ] || fail "$PKG is gone $1 (process $PID1 at the start)"
  [ "$OUT" = "$PID1" ] || fail "$PKG restarted $1: process $PID1 at the start, $OUT now"
}
# app_fatals: the Java crashes of the app in the log on stdin. A FATAL EXCEPTION counts unless the AndroidRuntime
# "Process:" line within the next 3 lines names another package: Google Play services crashed on the runner's image with
# the app running (two in one run). The app's own processes ($PKG or $PKG:<name>) and a crash with no process line count.
app_fatals() {
  awk -v pkg="$PKG" '
    function settle(own) { if (pending) { n += own; pending = 0 } }
    /FATAL EXCEPTION/ { settle(1); pending = 1; left = 3; next }
    pending && /AndroidRuntime: Process: / {
      name = $0; sub(/.*AndroidRuntime: Process: /, "", name); sub(/,.*/, "", name)
      settle(name == pkg || index(name, pkg ":") == 1); next
    }
    pending { if (--left == 0) settle(1) }
    END { settle(1); print n + 0 }'
}
# log_check <where>: the log since the cold start has no verifier rejection, fatal exception of the app, ANR or native
# fatal signal
log_check() {
  local v f a s
  call --private "reading the log $1" logcat -d
  v=$(grep -c 'Verifier rejected' <<<"$OUT" || true)
  f=$(app_fatals <<<"$OUT")
  a=$(grep -c "ANR in $PKG" <<<"$OUT" || true)
  s=$(grep 'Fatal signal' <<<"$OUT" | grep -c "$PKG" || true)
  [ "$v$f$a$s" = 0000 ] || fail "$1: Verifier rejected $v, FATAL EXCEPTION $f, ANR in $PKG $a, Fatal signal ($PKG) $s"
  CHECKS=$((CHECKS + 1))
}
# resumed <where>: the app's activity is the resumed one (a dialog of another app, a permission request or the launcher
# on top fails); names the component found, and nothing else of the dump
resumed() {
  local found
  call "reading the resumed activity $1" shell "dumpsys activity activities | grep -E 'ResumedActivity' || true"
  if grep -q -F -e "$COMPONENT" -e "$PKG/.ui.MainActivity" <<<"$OUT"; then return 0; fi
  found=$(grep -o -E '[A-Za-z0-9_.]+/[A-Za-z0-9_.$]+' <<<"$OUT" | sort -u | tr '\n' ' ' || true)
  fail "$1: the resumed activity is not $COMPONENT (found: ${found:-none})"
}
# ui <where>: one UI read into $WORK/facts, of every window (`--windows`): the plain dump reads only the active window,
# and on the runner's API 36 image it found none for over a minute after the cold start ("null root node"). The dump file is removed first, so a dump that found no idle state ("could
# not get idle state", no file) reads as empty and is tried again, up to DUMP_TRIES times
ui() {
  local i st msg bytes wait
  for i in $(seq 1 "$DUMP_TRIES"); do
    # The first line is uiautomator's own message, cut to letters, spaces and path characters ("UI hierchary dumped to:
    # …", "ERROR: could not get idle state."); the dump follows it
    call --private "the UI read $1 (try $i of $DUMP_TRIES)" exec-out \
      "rm -f $DUMP_PATH; echo \"UIA:\$(uiautomator dump --windows $DUMP_PATH 2>&1 | tr -cd 'A-Za-z :./_-' | cut -c1-120)\"; cat $DUMP_PATH 2>/dev/null; true"
    msg=$(sed -n '1s/^UIA://p' <<<"$OUT" | tr -cd 'A-Za-z :./_-')
    sed '1{/^UIA:/d;}' <<<"$OUT" > "$WORK/dump.xml"
    bytes=$(wc -c < "$WORK/dump.xml" | tr -d ' ')
    st=0; python3 -I "$DIR/demo-smoke-ui.py" "$WORK/dump.xml" "$PKG" $UI_DPI > "$WORK/facts" 2> "$WORK/ui-err" || st=$?
    if [ "$st" -eq 0 ] && [ "$(fact ours)" != 0 ]; then return 0; fi
    wait=$(( RETRY_S * (i + 1) / 2 )); [ "$wait" -le $(( 3 * RETRY_S )) ] || wait=$(( 3 * RETRY_S ))
    echo "UI read $1, try $i of $DUMP_TRIES: uiautomator said '${msg:-nothing}'; $bytes bytes; $(tr -d '\n' < "$WORK/ui-err" | cut -c1-200); $(screen)$([ "$i" -eq "$DUMP_TRIES" ] || echo "; next try in $wait s")"
    [ "$i" -eq "$DUMP_TRIES" ] || pause "before UI read $((i + 1))" "$wait"
  done
  if [ "$st" -ne 0 ]; then fail "$1: no readable UI dump in $DUMP_TRIES tries (uiautomator said '${msg:-nothing}'; $(tr -d '\n' < "$WORK/ui-err" | cut -c1-200))"; fi
  fail "$1: the UI dump holds no node of $PKG in $DUMP_TRIES tries (other packages: $(fact others))"
}
# screen: the screen's state and the focused window's name, letters and dots only ("Awake", "NotificationShade" for the
# keyguard), for a UI read that fails
screen() {
  local w f
  call "reading the screen state" shell "dumpsys power | grep -m 1 -o 'mWakefulness=[A-Za-z]*' || true"
  w=$(sed -n 's/^mWakefulness=//p' <<<"$OUT" | tr -cd 'A-Za-z' | cut -c1-20)
  call "reading the focused window" shell "dumpsys window | grep -m 1 'mCurrentFocus=' || true"
  f=$(sed -n 's/.*mCurrentFocus=Window{[^ ]* [^ ]* \([^}]*\)}.*/\1/p' <<<"$OUT" | tr -cd 'A-Za-z0-9_./' | cut -c1-120)
  echo "screen ${w:-unknown}, focus ${f:-none}"
}
tap() {   # tap <where> "<x> <y>"
  local x=${2% *} y=${2#* }
  [[ "$x" =~ ^[0-9]+$ && "$y" =~ ^[0-9]+$ ]] || fail "$1: no position to tap ('$2')"
  call "the tap $1 ($x, $y)" shell input tap "$x" "$y"
}
# shot <what>: with SHOTS_DIR set, the screen as SHOTS_DIR/NN-<what>.png (a PNG, or the run fails); nothing is printed of it
shot() {
  [ -n "$SHOTS_DIR" ] || return 0
  local name f st=0
  name=$(tr -c 'A-Za-z0-9_.-' '-' <<<"$1" | tr -s '-' | sed 's/-*$//' | cut -c1-60)
  SHOTS=$((SHOTS + 1)); f="$SHOTS_DIR/$(printf '%02d' "$SHOTS")-$name.png"; STEP="the screenshot $1"
  timeout "$ADB_LIMIT_S" adb exec-out screencap -p > "$f" 2> "$WORK/err" || st=$?
  [ "$st" -eq 0 ] || fail "the screenshot $1: adb exec-out screencap failed (exit $st)"
  [ "$(head -c 8 "$f" | od -An -tx1 | tr -d ' \n')" = 89504e470d0a1a0a ] || fail "the screenshot $1 is not a PNG"
}
# gfx_figure <label>: the first number after "<label>:" in the last gfxinfo read (sed -n 1p reads to the end: no SIGPIPE)
gfx_figure() { sed -n "s/^ *$1: *\([0-9]*\).*/\1/p" <<<"$OUT" | sed -n 1p; }
# frames <where>: the app's frames over the next FRAMES_S, from `dumpsys gfxinfo` (reset first); one line of figures
frames() {
  local total janky p50 p90 p99 over
  call "resetting the frame counters $1" shell dumpsys gfxinfo "$PKG" reset
  pause "measuring frames $1" "$FRAMES_S"
  call --private "reading the frame counters $1" shell dumpsys gfxinfo "$PKG"
  total=$(gfx_figure "Total frames rendered")
  LAST_TOTAL="$total"   # the diagnostic must demonstrate rendered frames, not merely a successful command
  janky=$(gfx_figure "Janky frames")
  p50=$(gfx_figure "50th percentile")
  p90=$(gfx_figure "90th percentile")
  p99=$(gfx_figure "99th percentile")
  # the first HISTOGRAM line is the app's (later ones, per window or GPU, are left alone): buckets "<ms>ms=<count>"
  over=$(grep -m 1 '^ *HISTOGRAM:' <<<"$OUT" | grep -o -E '[0-9]+ms=[0-9]+' \
    | awk -F'ms=' '$1 > 32 { n += $2 } END { print n + 0 }' || true)
  if [ -z "$total" ]; then
    echo "::warning::frame timing $1: no 'Total frames rendered' in dumpsys gfxinfo (the format changed?)"
    summary "| $1 | — | — | — | — | — |"; LAST_P50=""; return 0
  fi
  local pct="—"; [ "$total" -gt 0 ] && pct="$(( over * 100 / total ))%"
  LAST_P50="${p50-}"
  echo "Frames $1: $total in ${FRAMES_S} s; janky ${janky:-?}; over 32 ms ${over:-?} ($pct); 50th ${p50:-?} ms, 90th ${p90:-?} ms, 99th ${p99:-?} ms"
  summary "| $1 | $total | ${janky:-?} | ${over:-?} ($pct) | ${p50:-?} / ${p90:-?} / ${p99:-?} ms |"
}
# screen_is <WxH> <where>: the size `wm size` reports in force (its override, else the panel) is WxH; a size the device
# did not apply (larger than its panel: the runner's 1080x1920 kept every screenshot 1920 px tall) fails here
screen_is() {
  local got
  call "reading the screen size $2" shell wm size
  # sed stops at the first match itself: no pipeline into head (SIGPIPE under pipefail)
  got=$(sed -n '/^Override size:/{s/^Override size: *\([0-9]*x[0-9]*\).*/\1/p;q;}' <<<"$OUT")
  [ -n "$got" ] || got=$(sed -n '/^Physical size:/{s/^Physical size: *\([0-9]*x[0-9]*\).*/\1/p;q;}' <<<"$OUT")
  [ "$got" = "$1" ] || fail "the screen size $2 is ${got:-unknown}, not $1 (wm size did not apply)"
}
# close_whatsnew <where>: What's New's GOT IT, when the last UI read shows the dialog, then a read without it
close_whatsnew() {
  [ "$(fact whatsnew)" != none ] || return 0
  tap "on What's New's GOT IT $1" "$(fact whatsnew)"
  pause "after closing What's New $1" "$STEP_S"
  ui "after closing What's New $1"
  [ "$(fact whatsnew)" = none ] || fail "What's New is still shown after its GOT IT was tapped"
  echo "What's New closed"
}
# text_check <where>: the last UI read's text faults (header item 8), counted and named; the run fails at its end
text_check() {
  local n; n=$(fact textfaults)
  [[ "$n" =~ ^[0-9]+$ ]] || fail "$1: the UI read gave no text check"
  FONT_READS=$((FONT_READS + 1))
  [ "$n" = 0 ] && return 0
  FAULTS=$((FAULTS + n)); FAULT_WHERE+="${FAULT_WHERE:+; }$1: $n"
  echo "::warning::text faults $1: $n ($(fact textfaultat))"
}
# Check the buttons even when the UI dump still reports a clipped label. Keep the rest of the pass for diagnosis.
preview_controls() {
  local want got
  case "$1" in recording) want=PAUSE,STOP ;; paused) want=RESUME,STOP ;; *) return 0 ;; esac
  got=$(fact tripcontrols)
  if [ "$(fact selected)" != TRIP ] || [ "$got" != "$want" ]; then
    CONTROL_FAULTS=$((CONTROL_FAULTS + 1))
    echo "::warning::TRIP $1 $2 needs $want with visible labels and 48 dp targets above the tabs (found: $got)"
  fi
}
# font_pass <dp> <scale>: one large-font pass (header item 8)
font_pass() {
  local dp="$1" scale="$2" size dens where t xy p
  case "$dp" in 360) size=960x1920; dens=427 ;; 411) size=864x1920; dens=336 ;;
    *) fail "SMOKE_FONT_PASSES: no screen for $dp dp (360 or 411)" ;; esac
  [[ "$scale" =~ ^[0-9]+(\.[0-9]+)?$ ]] || fail "SMOKE_FONT_PASSES: '$scale' is not a font scale"
  where="at font $scale, $dp dp"
  call "setting the screen size $where" shell wm size "$size"
  call "setting the screen density $where" shell wm density "$dens"
  screen_is "$size" "$where"
  call "setting the font scale $where" shell settings put system font_scale "$scale"
  UI_DPI="$dens"
  pause "after the font change $where" "$SETTLE_S"
  intent demo driving; intent demo at:9.5
  pause "for the mid-pull frame $where" "$((FRAME_S * 7 / 3))"   # the replay runs to 9.5 s in real time first
  ui "$where"; close_whatsnew "$where"; need_demo "$where"
  for t in $TABS; do
    xy=$(fact "tab.$t"); [ -n "$xy" ] || fail "no $t tab in the UI dump $where"
    tap "on the $t tab $where" "$xy"
    pause "on $t $where" "$STEP_S"
    ui "on $t $where"
    [ "$(fact selected)" = "$t" ] || fail "the $t tab is not selected after its tap $where (selected: $(fact selected))"
    need_demo "on $t $where"; text_check "on $t $where"
    alive "on $t $where"; log_check "on $t $where"
    shot "font$scale-${dp}dp-tab-$t"
    echo "Large font $where, $t: read, $(fact textfaults) text faults"
  done
  tap "on the TRIP tab $where" "$(fact tab.TRIP)"   # the samples show on TRIP only; the last tab read is GARAGE
  for p in $FONT_PREVIEWS; do
    intent trippreview "$p"; pause "in trippreview $p $where" "$((STEP_S * 2))"
    ui "in trippreview $p $where"; text_check "in trippreview $p $where"
    alive "in trippreview $p $where"; log_check "in trippreview $p $where"
    shot "font$scale-${dp}dp-trip-$p"
    preview_controls "$p" "$where"
    echo "Large font $where, TRIP $p: read, $(fact textfaults) text faults"
    clear_preview "$p"
  done
  FONT_DONE=$((FONT_DONE + 1))
}
# Bracket each action with uniquely named shell-written markers in the same (main) buffer as StartupTrace. Use one
# snapshot per interval: comparing two cumulative counts can both invent a replay and hide a real one when old lines
# roll out of the log. If either marker is missing, duplicated or out of order, no conclusion is possible.
opening_marker() {
  call --private "writing the startup trace marker $2" shell log -t openRS_Smoke -p i "$1:$2"
}
openings() {
  local token="$1" where="$2"
  opening_marker "$token" end
  call --private "reading the startup trace $where" logcat -d -b main -v tag -s openRS_Startup:I openRS_Smoke:I
  OPENINGS=$(awk -v token="$token" '
    /^I\/openRS_Smoke[[:space:]]*:/ {
      msg = $0; sub(/^I\/openRS_Smoke[[:space:]]*:[[:space:]]*/, "", msg)
      if (msg == token ":begin") { begins++; if (ends) wrong_order = 1 }
      if (msg == token ":end") { ends++; if (!begins) wrong_order = 1 }
      next
    }
    begins == 1 && !ends && /^I\/openRS_Startup[[:space:]]*:/ && /opening: visible/ { n++ }
    END {
      if (begins != 1 || ends != 1 || wrong_order) exit 1
      print n + 0
    }' <<<"$OUT") || fail "$where: startup trace evidence incomplete (expected one ordered begin/end marker pair; log may have rolled over)"
}
# opening_check: header item 9
opening_check() {
  local token="${WORK##*/}-$$"
  opening_marker "$token-home" begin
  call "pressing Home" shell input keyevent KEYCODE_HOME
  pause "on the home screen" "$STEP_S"
  # the cold start's own intent (component only: extras are not part of an intent's identity), so the system brings the
  # task to the front and starts nothing new
  call "the launch of the same task" shell am start -W -n "$COMPONENT"
  pause "after the launch of the same task" "$SETTLE_S"
  resumed "after Home and a launch of the same task"; alive "after Home and a launch of the same task"
  openings "$token-home" "after Home and a launch"
  [ "$OPENINGS" = 0 ] || fail "the opening screen replayed on a resume from Home: $OPENINGS within the startup trace interval, expected 0 (#213)"
  echo "Opening: none on a resume from Home (process $PID1)"
  opening_marker "$token-new" begin
  call "the launch into a new task" shell am start -W -f 0x18000000 -n "$COMPONENT" --es demo driving
  pause "after the launch into a new task" "$SETTLE_S"
  resumed "after the launch into a new task"; alive "after the launch into a new task"
  openings "$token-new" "after the launch into a new task"
  [ "$OPENINGS" = 1 ] || fail "a new app task in the same process showed $OPENINGS opening screens, expected 1 (#213: the opening is once per task, not once per process)"
  log_check "after the launch into a new task"
  echo "Opening: shown once for a new app task in the same process (process $PID1)"
  summary "Opening per app task (#213): none on a resume from Home, one for a new task in the same process"
}
need_demo() { [ "$(fact demo)" = 1 ] || fail "$1: no DEMO label in the UI dump (the header must say DEMO in demo mode)"; }

# 1. Set up, install, prove the installed file
STEP="setting up"
timeout "$ADB_LIMIT_S" adb shell pm disable-user --user 0 com.android.vending >/dev/null 2>&1 \
  || echo "Play Store not disabled (not on this image, or adb failed)"
call "setting the screen size" shell wm size 864x1920
call "setting the screen density" shell wm density 336
screen_is 864x1920 "at the start"
# A UI read finds no window ("null root node") while the screen sleeps or the keyguard is up: wake it, keep it on, unlock
call "waking the screen" shell input keyevent KEYCODE_WAKEUP
call "keeping the screen on" shell svc power stayon true
call "dismissing the keyguard" shell wm dismiss-keyguard
call "installing the APK" install -r -g "$APK"; echo "$OUT" | tail -n 1
call "finding the installed APK" shell pm path "$PKG"
DEVICE_APK=$(sed -n 's/^package://p' <<<"$OUT" | head -n 1 || true)
[ -n "$DEVICE_APK" ] || fail "pm path names no installed APK for $PKG"
call "hashing the installed APK" shell sha256sum "$DEVICE_APK"
want=$(sha256sum "$APK" | cut -d' ' -f1); got=$(cut -d' ' -f1 <<<"$OUT")
[ "$got" = "$want" ] || fail "the installed APK's SHA-256 is ${got:-unknown}, the APK's is $want"
echo "Installed $(basename "$APK"), SHA-256 $want (the device's copy matches)"

# 2. Cold start into demo
call "clearing the log" logcat -c
call "the cold start" shell am start -S -W -n "$COMPONENT" --es demo driving
pause "after the cold start" "$SETTLE_S"
call "the process check after the start" shell "pidof $PKG || true"; PID1="$OUT"
[ -n "$PID1" ] || fail "$PKG is not running ${SETTLE_S} s after the cold start"
resumed "after the cold start"
if [ "$DIAGNOSTIC" = 1 ]; then
  cold_probe=0
  python3 -I "$DIR/demo-smoke-log-probe.py" cold-start "$ADB_LIMIT_S" || cold_probe=$?
  case "$cold_probe" in
    0) ;;
    2) fail "diagnostic cold-start read unusable; sample not started" ;;
    *) fail "diagnostic cold-start positive crash evidence or collector failure (exit $cold_probe)" ;;
  esac
else
  log_check "after the cold start"
fi

# 3. Pause for the UI reads; close What's New
if [ "$DIAGNOSTIC" = 1 ]; then
  # Service binding can lag behind the first intent. Do not send at:2.5
  # until the original driving intent actually entered DEMO. No replay or
  # restart is attempted on absent, ambiguous or unusable evidence.
  readiness_limit="$ADB_LIMIT_S"; [ "$readiness_limit" -le 10 ] || readiness_limit=10
  ready=0
  for attempt in $(seq 1 8); do
    alive "before DEMO readiness observation"
    readiness=0
    python3 -I "$DIR/demo-smoke-log-probe.py" demo-ready "$readiness_limit" "$PID1" || readiness=$?
    alive "after DEMO readiness observation"
    case "$readiness" in
      0) ready=1; break ;;
      2) [ "$attempt" -eq 8 ] || pause "before DEMO readiness observation" "$STEP_S" ;;
      *) fail "DEMO readiness evidence unusable, ambiguous or positive crash evidence; replay not sent" ;;
    esac
  done
  [ "$ready" = 1 ] || fail "DEMO readiness marker absent after eight observations; replay not sent"
  echo "Demo readiness confirmed for the cold-start process; replay may proceed"
fi
intent demo at:2.5
pause "for the paused frame" "$FRAME_S"
ui "after the cold start"
close_whatsnew ""
need_demo "after the cold start"

# Explicit diagnostic-only path. The normal full smoke (including both opening markers and every log check)
# stays unchanged below. Use the same DRIVE/TRIP frame setup, but skip the unrelated UI/demo/font matrix.
# A complete diagnostic exits nonzero by design so it cannot falsely satisfy the smoke job.
if [ "$DIAGNOSTIC" = 1 ]; then
  PROBE_INCOMPLETE=0
  probe() {
    local st=0
    python3 -I "$DIR/demo-smoke-log-probe.py" "$1" "$ADB_LIMIT_S" || st=$?
    case "$st" in
      0) ;;
      2) PROBE_INCOMPLETE=1 ;;
      *) REPORTED=1; echo "::error::log diagnostic stopped on positive crash evidence or collector failure ($1, exit $st)"
         summary "Log-read diagnostic stopped ($1, exit $st); no smoke clearance"; exit 1 ;;
    esac
  }
  drive_xy=$(fact tab.DRIVE); trip_xy=$(fact tab.TRIP)
  [ -n "$drive_xy" ] && [ -n "$trip_xy" ] || fail "the diagnostic requires DRIVE and TRIP tabs"
  tap "on the DRIVE tab (diagnostic)" "$drive_xy"
  pause "on the DRIVE tab (diagnostic)" "$STEP_S"; ui "on the DRIVE tab (diagnostic)"
  [ "$(fact selected)" = DRIVE ] || fail "diagnostic workload inconclusive: DRIVE not selected"
  need_demo "on DRIVE (diagnostic)"
  intent demo driving; pause "on DRIVE before the diagnostic frames" "$STEP_S"
  frames "on DRIVE (diagnostic)"
  [ "${LAST_TOTAL:-0}" -gt 0 ] || fail "diagnostic workload inconclusive: no DRIVE frames read"
  # Pause only to inspect tab/recording semantics (uiautomator needs an idle tree), then resume demo driving
  # for the frame load. This is deliberately a shorter, instrumented run, not a repeat of the full smoke.
  intent demo at:2.5; pause "for the diagnostic TRIP UI read" "$FRAME_S"
  tap "on the TRIP tab (diagnostic)" "$trip_xy"; pause "on the TRIP tab (diagnostic)" "$STEP_S"
  ui "on the TRIP tab (diagnostic)"
  [ "$(fact selected)" = TRIP ] || fail "diagnostic workload inconclusive: TRIP not selected"
  need_demo "on TRIP (diagnostic)"
  alive "before the TRIP diagnostic"; probe pre-trip-frames
  intent trippreview "recording:$FRAME_POINTS"; pause "on TRIP before the diagnostic frames" "$((STEP_S * 2))"
  UI_DPI=336; ui "on the TRIP diagnostic recording"; UI_DPI=""
  [ "$(fact selected)" = TRIP ] && [ "$(fact tripcontrols)" = PAUSE,STOP ] \
    || fail "diagnostic workload inconclusive: recording controls not confirmed after the $FRAME_POINTS-point request"
  need_demo "on the TRIP diagnostic recording"
  echo "Diagnostic workload: DRIVE and TRIP selected; recording controls confirmed after recording:$FRAME_POINTS request"
  intent demo driving; pause "on TRIP before the diagnostic frame load" "$STEP_S"
  frames "on TRIP (a $FRAME_POINTS-point diagnostic recording)"
  [ "${LAST_TOTAL:-0}" -gt 0 ] || fail "diagnostic workload inconclusive: no TRIP frames read"
  alive "after the TRIP diagnostic frames"; probe post-trip-frames
  intent trippreview off
  resumed "after the diagnostic"; alive "after the diagnostic"
  REPORTED=1
  if [ "$PROBE_INCOMPLETE" = 1 ]; then
    echo "Log-read diagnostic inconclusive: no usable direct read at one or more phases; no smoke clearance"
    summary "Log-read diagnostic inconclusive; no smoke clearance"
    exit 4
  fi
  echo "Log-read diagnostic complete: two comparison phases; no smoke clearance"
  summary "Log-read diagnostic complete; no smoke clearance"
  exit 3
fi

# 4. Every tab
for t in $TABS; do
  xy=$(fact "tab.$t"); [ -n "$xy" ] || fail "no $t tab in the UI dump (tabs found: $(sed -n 's/^tab\.\([A-Z]*\)=.*/\1/p' "$WORK/facts" | tr '\n' ' '))"
  tap "on the $t tab" "$xy"
  pause "on $t" "$STEP_S"
  ui "on $t"
  [ "$(fact selected)" = "$t" ] || fail "the $t tab is not selected after its tap (selected: $(fact selected); tab flags: $(fact tabflags); tab tree: $(fact tabtree))"
  need_demo "on $t"
  alive "on $t"; log_check "on $t"
  case "$(fact selectedby)" in clickable) by="the only tab not clickable" ;; *) by="its selected flag" ;; esac
  echo "Tab $t: selected ($by), DEMO shown, process $PID1, log clean"
  shot "tab-$t"
done
cp "$WORK/facts" "$WORK/tab-facts"

# 5. Scenarios on DRIVE, sample drives on TRIP (live: no UI reads here)
cp "$WORK/tab-facts" "$WORK/facts"; tap "on the DRIVE tab" "$(fact tab.DRIVE)"
for s in $SCENARIOS; do
  intent demo "$s"; pause "in demo $s" "$((STEP_S * 2))"
  alive "in demo $s"; log_check "in demo $s"; shot "demo-$s"
  echo "Demo $s: process $PID1, log clean"
done
cp "$WORK/tab-facts" "$WORK/facts"; tap "on the TRIP tab" "$(fact tab.TRIP)"
for p in $PREVIEWS; do
  intent trippreview "$p"; pause "in trippreview $p" "$((STEP_S * 2))"
  alive "in trippreview $p"; log_check "in trippreview $p"; shot "trip-$p"
  echo "Trip preview $p: process $PID1, log clean"
  clear_preview "$p"
done

# 5b. Frame timing (#520, header item 7): a report, never a failure. DRIVE live, then TRIP with an hour-long recording
summary "| Frames ($FRAMES_S s each, emulator, software rendering) | frames | janky | over 32 ms | 50th / 90th / 99th |"
summary "|---|---|---|---|---|"
cp "$WORK/tab-facts" "$WORK/facts"; tap "on the DRIVE tab" "$(fact tab.DRIVE)"
intent demo driving; pause "on DRIVE before the frames" "$STEP_S"
frames "on DRIVE (demo driving)"; DRIVE_P50="$LAST_P50"
alive "after the DRIVE frames"; log_check "after the DRIVE frames"
tap "on the TRIP tab" "$(fact tab.TRIP)"
intent trippreview "recording:$FRAME_POINTS"; pause "on TRIP before the frames" "$((STEP_S * 2))"
frames "on TRIP (a $FRAME_POINTS-point recording)"
alive "after the TRIP frames"; log_check "after the TRIP frames"; shot "trip-recording-$FRAME_POINTS"
# The verdict: #520 can be judged only where DRIVE itself draws in time. On GitHub's runner the software renderer took
# 400 ms and more per frame on every tab (PR #683's first run), so both tabs read "all over 32 ms" and say nothing.
if [ -z "$DRIVE_P50" ]; then frame_verdict="no verdict: DRIVE's frame figures could not be read"
elif [ "$DRIVE_P50" -gt 32 ]; then
  frame_verdict="no verdict on #520: this emulator is too slow to judge (DRIVE's own median frame is $DRIVE_P50 ms, over 32 ms), so TRIP against DRIVE here is the renderer, not the app"
else frame_verdict="comparable: DRIVE's median frame is $DRIVE_P50 ms (32 ms or under), so TRIP's figures against DRIVE's mean something"; fi
echo "::notice::Frame timing: $frame_verdict"
summary ""; summary "**Frame timing:** $frame_verdict"
intent trippreview off

# 5c. Large fonts (header item 8), then the screen and the font put back
if [ -n "$FONT_PASSES" ]; then
  for fp in $FONT_PASSES; do font_pass "${fp%%:*}" "${fp#*:}"; done
  UI_DPI=""
  call "putting the screen size back" shell wm size 864x1920
  call "putting the screen density back" shell wm density 336
  call "putting the font scale back" shell settings put system font_scale 1.0
  pause "after putting the font back" "$SETTLE_S"
  echo "Large fonts: $FONT_DONE passes, $FONT_READS screens read, $FAULTS text faults"
  echo "TRIP preview controls: $CONTROL_FAULTS faults"
  summary "TRIP preview controls: $CONTROL_FAULTS faults"
  summary "Large fonts: $FONT_DONE passes ($FONT_PASSES), $FONT_READS screens read for texts over each other or run together, $FAULTS faults"
fi

# 6. The end: paused again, read once more
intent demo at:2.5
pause "for the last paused frame" "$FRAME_S"
ui "at the end"
need_demo "at the end"
resumed "at the end"
alive "at the end"; log_check "at the end"

# 7. The opening per app task (header item 9)
opening_check
[ "$FAULTS" -eq 0 ] || fail "large fonts: $FAULTS text faults (texts over each other or run together): $FAULT_WHERE"
[ "$CONTROL_FAULTS" -eq 0 ] || fail "large fonts: $CONTROL_FAULTS TRIP previews with missing or clipped controls"
n_tabs=$(wc -w <<<"$TABS" | tr -d ' '); n_s=$(wc -w <<<"$SCENARIOS" | tr -d ' '); n_p=$(wc -w <<<"$PREVIEWS" | tr -d ' ')
echo "Emulator smoke OK: $n_tabs tabs, $n_s demo scenarios, $n_p trip previews; process $PID1 throughout; $CHECKS log checks clean"
[ -z "$SHOTS_DIR" ] || echo "Screenshots: $SHOTS PNG files for the run's artifact"
summary "Emulator smoke passed: $n_tabs tabs, $n_s demo scenarios, $n_p trip previews, one process throughout, $CHECKS log checks with no verifier rejection, fatal exception, ANR or fatal signal (demo mode, emulator, no adapter)"
