#!/usr/bin/env bash
# The project's one check: debug build + unit tests. On-device checks: scripts/phone-test.sh.
set -euo pipefail
cd "$(dirname "$0")/.."
./gradlew -q assembleDebug testDebugUnitTest
echo "check: build + unit tests passed"
