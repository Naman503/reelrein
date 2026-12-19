# ReelRein — notes for Claude

Android app (Kotlin, AccessibilityService) that puts a pause screen before Instagram, shows a
stats pill over Reels, keeps Instagram's 2x on, switches on Auto scroll and skips ads.

## Checks
- `scripts/check.sh` — debug build + unit tests. Run after every code change.
- `scripts/phone-test.sh [open|shade|session|scroll|ads|timesup|panel|all]` — on the owner's
  phone over USB (debug build installed with `adb install -r`). Reads PASS/FAIL from ReelRein's
  debug log (Settings → debug log must be on). `SHOTS=<dir>` saves screenshots.

## Phone testing rules
- Never lock or sleep the phone in a test (the owner would have to unlock it). Every run ends on
  Home (the script's EXIT trap) so the screen can time out.
- Taps only after checking the screen (focused app + pixel colours). Never tap blind.
- Don't use `uiautomator dump`: it suspends accessibility services, ReelRein included.
- Tests count as real use. `phone-test.sh stats-save` before, `stats-restore` after (restarts
  ReelRein's process).
- After each `adb install`, vivo shows an "App risks" dialog: Back dismisses it. Never tap
  Uninstall, and leave "Ignore risks" to the owner.
- Run the script with bash (zsh's word splitting and grep wrapper break its helpers).

## Safety rules for gestures on Instagram
- Never press on ads (`isAdOnScreen` walks visible nodes; text search misses the "Ad" label),
  never while a sheet/menu is open, never unless Instagram is the top app.
- Ad skipping uses the pager's ACTION_SCROLL_FORWARD, never a touch on the ad.
