#!/usr/bin/env bash
# On-device checks for ReelRein (phone over USB, debug build, debug log on).
# Usage: scripts/phone-test.sh [open|shade|session|all]
# Each scenario prints PASS/FAIL from ReelRein's own debug log.
set -u
PKG=com.naman.reelrein
IG=com.instagram.android
log() { adb shell run-as $PKG cat files/debug.old.log files/debug.log 2>/dev/null; }
RUN=$(date +%s)
mark() { adb shell "run-as $PKG sh -c 'echo \"--- test: $1 $RUN\" >> files/debug.log'"; }
since() { log | sed -n "/--- test: $1 $RUN/,\$p"; }
focus() { adb shell dumpsys window | grep -o "mCurrentFocus=[^ ]* [^ ]* [^ }]*" | head -1; }
check() { if since "$1" | grep -q "$2"; then echo "PASS $1: found '$2'"; else echo "FAIL $1: no '$2'"; fi; }
check_not() { if since "$1" | grep -q "$2"; then echo "FAIL $1: unexpected '$2'"; else echo "PASS $1: no '$2'"; fi; }
home() { adb shell input keyevent KEYCODE_HOME; sleep 1.5; }
open_ig() { adb shell monkey -p $IG -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1; }
gate_up() { focus | grep -q "GateActivity"; }

# Pixel colour "r g b" at x y (1080x2400 phone; raw screencap has a 16-byte header).
px() { adb exec-out screencap | dd bs=1 skip=$((16 + ($2*1080 + $1)*4)) count=3 2>/dev/null | od -An -tu1 | xargs; }
dialcap() { set -- $(px "$1" "$2"); [ "${3:-0}" -gt 190 ] && [ "${1:-0}" -gt 100 ]; } # arc start: lavender, or the white knob at low minutes
lavender() { set -- $(px "$1" "$2"); [ "${1:-0}" -gt 170 ] && [ "${3:-0}" -gt 200 ] && [ "${2:-0}" -lt 215 ]; }
in_front() { focus | grep -q "$1"; }
# Tap only while the expected app is in front, never on whatever else is showing.
safe_tap() { in_front "$1" && adb shell input tap "$2" "$3"; }

# Get past the pause screen by looking at it: stats stage (lavender "I don't want" button,
# no dial) -> Continue; dial stage (lavender dial cap at 330,1125) -> Open.
through_gate() {
  for _ in $(seq 1 20); do gate_up && break; sleep 0.5; done
  for _ in $(seq 1 30); do lavender 540 1915 && ! dialcap 330 1125 && break; sleep 0.5; done
  safe_tap GateActivity 540 2074 || return 1
  for _ in $(seq 1 10); do dialcap 330 1125 && break; sleep 0.3; done
  dialcap 330 1125 || { echo "FAIL gate: dial stage not shown"; [ -n "${SHOTS:-}" ] && adb exec-out screencap -p > "$SHOTS/fail-$RUN.png"; return 1; }
  sleep 0.4
  # MIN1=1: drag the dial's knob all the way to the start (1 min) before opening.
  [ -n "${MIN1:-}" ] && in_front GateActivity && { adb shell input swipe 342 690 290 1135 700; sleep 0.6; }
  safe_tap GateActivity 540 1893; sleep 1.5
  in_front "com.instagram" || { echo "FAIL gate: Instagram not in front after Open"; adb shell run-as $PKG cat files/debug.log | tail -5; return 1; }
}

# Reels tab, only when Instagram is in front.
to_reels() { safe_tap "com.instagram" 346 2270; sleep 3; }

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

# Swipe through a few reels (only while Instagram is in front) and check each one gets 2x.
t_scroll() {
  mark scroll
  for _ in 1 2 3 4; do
    in_front com.instagram || { echo "FAIL scroll: Instagram not in front"; return; }
    adb shell input swipe 540 1700 540 500 180; sleep 4
  done
  sleep 2
  n=$(since scroll | grep -c -e "lock on: LOCKED" -e "ad on screen"); e=$(since scroll | grep -c "engage LOCK")
  nh=$(since scroll | grep -c "lock on: NO_HINT")
  [ "$n" -ge 3 ] && echo "PASS scroll: $n/4 reels locked at 2x or skipped as ads ($e presses, $nh no-2x)" || echo "FAIL scroll: only $n/4 locked or ad-skipped ($e presses, $nh no-2x)"
  since scroll | grep -o "LOCKED after [0-9]* ms" | awk '{s+=$3; c++} END {if (c) printf "INFO scroll: average lock %d ms\n", s/c}'
}

# Swipe through many reels: ads must be skipped (never pressed), real reels locked at 2x.
t_ads() {
  gate_up || in_front com.instagram || open_ig
  for _ in $(seq 1 16); do gate_up || in_front com.instagram && break; sleep 0.5; done
  sleep 1
  gate_up && { through_gate || return; }
  in_front com.instagram || { echo "FAIL ads: Instagram never came to the front"; return; }
  to_reels; mark ads
  for _ in $(seq 1 "${N:-12}"); do in_front com.instagram || break; adb shell input swipe 540 1700 540 500 180; sleep 4; done
  since ads | grep -oE "ad on screen|lock on: [A-Z_]+" | sort | uniq -c
  nh=$(since ads | grep -c "lock on: NO_HINT")
  [ "$nh" -eq 0 ] && echo "PASS ads: no presses on reels without 2x" || { echo "FAIL ads: $nh presses on reels without 2x"; since ads | grep "no-2x reel" | cut -c1-300; }
}

# Open the pill's panel and save a screenshot (needs SHOTS=dir).
t_panel() {
  gate_up || in_front com.instagram || open_ig
  for _ in $(seq 1 16); do gate_up || in_front com.instagram && break; sleep 0.5; done
  sleep 1; gate_up && { through_gate || return; }
  to_reels; sleep 2
  safe_tap com.instagram 540 173; sleep 1.2
  [ -n "${SHOTS:-}" ] && mkdir -p "$SHOTS" && adb exec-out screencap -p > "$SHOTS/panel-$RUN.png" && echo "INFO panel: $SHOTS/panel-$RUN.png"
  safe_tap com.instagram 540 173
}

# 1-minute limit, stay on Reels, expect the time's-up screen and Instagram's sound to stop.
t_timesup() {
  home; sleep 12   # past the re-lock time, so it's a new open
  open_ig
  for _ in $(seq 1 16); do gate_up && break; sleep 0.5; done
  MIN1=1 through_gate || return
  to_reels; mark timesup; sleep 3
  uid=$(adb shell pm list packages -U $IG | grep -o "uid:[0-9]*" | cut -d: -f2)
  adb shell dumpsys audio | grep "AudioPlaybackConfiguration" | grep "u/pid:$uid/" | grep -q "state:started" && echo "INFO timesup: Instagram playing before time's up" || echo "INFO timesup: no Instagram sound before time's up (check is weak)"
  for _ in $(seq 1 32); do gate_up && break; sleep 5; done
  check timesup "time's up after"
  gate_up && echo "PASS timesup: time's up screen in front" || echo "FAIL timesup: in front is $(focus)"
  sleep 2
  uid=$(adb shell pm list packages -U $IG | grep -o "uid:[0-9]*" | cut -d: -f2)
  if adb shell dumpsys audio | grep "AudioPlaybackConfiguration" | grep "u/pid:$uid/" | grep -q "state:started"; then echo "FAIL timesup: Instagram still playing sound"; else echo "PASS timesup: no Instagram sound"; fi
}

# Hands off for a while: Instagram's Auto scroll moves on by itself; every reel needs 2x again.
t_passive() {
  gate_up || in_front com.instagram || open_ig
  for _ in $(seq 1 16); do gate_up || in_front com.instagram && break; sleep 0.5; done
  sleep 1; gate_up && { through_gate || return; }
  in_front com.instagram || { echo "FAIL passive: Instagram never came to the front"; return; }
  to_reels; mark passive
  sleep "${WAIT:-75}"
  in_front com.instagram || { echo "FAIL passive: Instagram left the front"; return; }
  moves=$(since passive | grep -o "clips_viewer_view_pager.*from=[0-9]*" | grep -o "from=[0-9]*" | uniq | wc -l | tr -d ' ')
  since passive | grep -oE "ad on screen|skip ad: [a-z ]+|lock on: [A-Z_]+" | sort | uniq -c
  echo "INFO passive: ~$((moves - 1)) reel changes in ${WAIT:-75} s"
}

# Recents and straight back (Back on the recents screen returns to Instagram): same session.
t_recents() {
  in_front com.instagram || { echo "SKIP recents: Instagram not in front"; return; }
  mark recents
  adb shell input keyevent KEYCODE_APP_SWITCH; sleep 1.5
  in_front com.instagram && { echo "SKIP recents: recents didn't open"; return; }
  adb shell input keyevent KEYCODE_BACK; sleep 3
  in_front com.instagram || { echo "FAIL recents: not back in Instagram ($(focus))"; return; }
  check_not recents "new open"
  gate_up && echo "FAIL recents: pause screen came back" || echo "PASS recents: no pause screen"
}

# Cold opens (Instagram fully stopped): after Open, Instagram must be right there, no home-screen flash.
t_cold() {
  mark cold
  for i in $(seq 1 "${R:-5}"); do
    home; adb shell am force-stop $IG; sleep 12
    open_ig
    for _ in $(seq 1 16); do gate_up && break; sleep 0.5; done
    through_gate || { echo "FAIL cold: run $i"; continue; }
  done
  n=$(since cold | grep -c "wasn't under the pause screen")
  [ "$n" -eq 0 ] && echo "PASS cold: ${R:-5} cold opens, Instagram always under the pause screen" || echo "FAIL cold: home screen came back $n times"
}

# ReelRein's process dies mid-session (low memory): it must come back to the same session,
# not a fresh pause screen with a fresh limit.
t_killed() {
  gate_up || in_front $IG || open_ig
  for _ in $(seq 1 16); do gate_up || in_front $IG && break; sleep 0.5; done
  sleep 1; gate_up && { through_gate || return; }
  in_front $IG || { echo "FAIL killed: Instagram not in front"; return; }
  to_reels; sleep 6
  mark killed
  pid=$(adb shell pidof $PKG | tr -d '\r')
  adb shell run-as $PKG kill -9 "$pid"
  for _ in $(seq 1 30); do sleep 1; p2=$(adb shell pidof $PKG | tr -d '\r'); [ -n "$p2" ] && [ "$p2" != "$pid" ] && break; done
  sleep 6
  echo "INFO killed: pid $pid -> ${p2:-none}"
  since killed | grep -E "enter Instagram|restored|session" | head -5
  gate_up && echo "FAIL killed: pause screen came back" || echo "PASS killed: no pause screen"
  in_front $IG && echo "PASS killed: still in Instagram" || echo "FAIL killed: front is $(focus)"
}

# The watcher is killed (low memory) just as Instagram opens: Instagram must still get the pause
# screen, late if need be. Also times how long the watcher stays dead when nothing else happens.
t_missed() {
  home; sleep 7
  mark missed
  adb shell "run-as $PKG kill -9 \$(pidof $PKG)"; t0=$(date +%s); open_ig
  for _ in $(seq 1 30); do gate_up && break; sleep 0.7; done
  gate_up && echo "PASS missed: pause screen after $(( $(date +%s) - t0 )) s" || echo "FAIL missed: Instagram stayed unguarded"
  home; sleep 7
  for i in 1 2; do
    adb shell "run-as $PKG kill -9 \$(pidof $PKG)"; t0=$(date +%s)
    for _ in $(seq 1 25); do sleep 1; [ -n "$(adb shell pidof $PKG | tr -d '\r')" ] && break; done
    [ -n "$(adb shell pidof $PKG | tr -d '\r')" ] && echo "PASS missed: watcher back $(( $(date +%s) - t0 )) s after kill $i" || echo "FAIL missed: watcher still dead"
    sleep 1
  done
  since missed | grep -E "watcher|bank-safe" | cut -c1-110
}

t_session() {
  t_open; through_gate || return
  mark session; to_reels; sleep 5
  check open "onReels=true"
  check session "lock on:"
  t_scroll
  t_recents
  t_killed
  [ -n "${SHOTS:-}" ] && mkdir -p "$SHOTS" && adb exec-out screencap -p > "$SHOTS/pill-$RUN.png"
  t_shade
}

# Never lock or sleep the phone here (the owner would have to unlock it); always end on Home
# so the screen can time out.
trap 'adb shell input keyevent KEYCODE_HOME >/dev/null 2>&1' EXIT

# Test runs count as real use (reels, opens, time). Save the stats before testing and put them
# back after, so the owner's numbers stay theirs. Restoring restarts ReelRein's process (it
# comes straight back: sticky service; accessibility rebinds when Instagram opens).
SNAP=${STATS_SNAP:-$HOME/.cache/reelrein-stats-before-tests.xml}
stats_save() { mkdir -p "$(dirname "$SNAP")"; adb shell run-as $PKG cat shared_prefs/stats.xml > "$SNAP" && echo "INFO stats saved to $SNAP"; }
stats_restore() {
  [ -s "$SNAP" ] || { echo "FAIL stats: no snapshot at $SNAP"; return 1; }
  adb exec-in run-as $PKG sh -c 'cat > shared_prefs/stats.xml' < "$SNAP"
  pid=$(adb shell pidof $PKG | tr -d '\r'); [ -n "$pid" ] && adb shell run-as $PKG kill -9 "$pid"
  sleep 3
  adb shell run-as $PKG cat shared_prefs/stats.xml | cmp -s - "$SNAP" && echo "PASS stats restored" || echo "FAIL stats: file differs after restore"
}

case "${1:-all}" in
  open) t_open ;;
  shade) t_shade ;;
  session) t_session ;;
  scroll) t_scroll ;;
  ads) t_ads ;;
  panel) t_panel ;;
  timesup) t_timesup ;;
  passive) t_passive ;;
  recents) t_recents ;;
  cold) t_cold ;;
  killed) t_killed ;;
  missed) t_missed ;;
  stats-save) stats_save ;;
  stats-restore) stats_restore ;;
  all) t_session ;;
esac
