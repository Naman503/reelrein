#!/usr/bin/env bash
# On-device checks for ReelRein (phone over USB, debug build, debug log on).
# Usage: scripts/phone-test.sh [open|shade|session|all]
# Each scenario prints PASS/FAIL from ReelRein's own debug log.
set -u
PKG=com.naman.reelrein
IG=com.instagram.android
log() { adb shell run-as $PKG cat files/debug.old.log files/debug.log 2>/dev/null; }
mark() { adb shell "run-as $PKG sh -c 'echo \"--- test: $1\" >> files/debug.log'"; }
since() { log | sed -n "/--- test: $1/,\$p"; }
focus() { adb shell dumpsys window | grep -o "mCurrentFocus=[^ ]* [^ ]* [^ }]*" | head -1; }
check() { if since "$1" | grep -q "$2"; then echo "PASS $1: found '$2'"; else echo "FAIL $1: no '$2'"; fi; }
check_not() { if since "$1" | grep -q "$2"; then echo "FAIL $1: unexpected '$2'"; else echo "PASS $1: no '$2'"; fi; }
home() { adb shell input keyevent KEYCODE_HOME; sleep 1.5; }
open_ig() { adb shell monkey -p $IG -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1; }
gate_up() { focus | grep -q "GateActivity"; }

# Get past the pause screen: wait out the hourglass, Continue, then Open (taps from the 1080x2400 layout).
through_gate() {
  for _ in $(seq 1 20); do gate_up && break; sleep 0.5; done
  sleep "${PAUSE_WAIT:-5}"
  adb shell input tap 540 2060; sleep 1.2   # Continue on Instagram
  adb shell input tap 540 1893; sleep 2     # Open Instagram for N min
}

t_open() {
  home; adb shell am force-stop $IG; sleep 7   # long enough for bank-safe to sleep
  mark open; open_ig; sleep 6
  check open "enter Instagram: new open"
  n=$(since open | grep -c "enter Instagram: new open"); [ "$n" = 1 ] && echo "PASS open: one pause screen" || echo "FAIL open: $n pause screens"
  gate_up && echo "PASS open: pause screen in front" || echo "FAIL open: in front is $(focus)"
}

t_shade() {
  mark shade
  adb shell cmd statusbar expand-notifications; sleep 3
  adb shell cmd statusbar collapse; sleep 2
  adb shell cmd statusbar expand-settings; sleep 2
  adb shell cmd statusbar collapse; sleep 2
  check_not shade "left Instagram"
  check_not shade "new open"
}

t_session() {
  t_open; through_gate
  # Straight to Reels (a fresh Instagram opens on the home feed).
  adb shell am start -a android.intent.action.VIEW -d https://www.instagram.com/reels/ $IG >/dev/null 2>&1; sleep 2
  mark session; sleep 8
  check session "onReels=true"
  t_shade
}

case "${1:-all}" in
  open) t_open ;;
  shade) t_shade ;;
  session) t_session ;;
  all) t_session ;;
esac
