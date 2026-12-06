#!/usr/bin/env bash
# Runs the speed tests on a phone plugged in by USB (USB debugging on).
# Usage: scripts/phone-speed-test.sh [app.apk test.apk]
# With no arguments it builds both APKs first (needs the Android SDK); with two APKs
# (for example from the "phone-speed-tests" CI download) it only needs adb.
set -euo pipefail
cd "$(dirname "$0")/.."
if [ $# -eq 2 ]; then APP="$1"; TEST="$2"; else
  ./gradlew :app:assembleRelease :app:assembleReleaseAndroidTest
  APP=$(ls app/build/outputs/apk/release/*.apk | head -1)
  TEST=$(ls app/build/outputs/apk/androidTest/release/*.apk | head -1)
fi
adb get-state >/dev/null || { echo "No phone found: plug it in and allow USB debugging."; exit 1; }
adb install -r -g "$APP"
adb install -r -g "$TEST"
echo "Point the phone at an ordinary scene and keep it still. Running..."
adb logcat -c
adb shell am instrument -w -r -e package qa.perf app.tono.camera.test/androidx.test.runner.AndroidJUnitRunner | tee phone-speed-raw.txt
echo; echo "=== Results ==="
adb logcat -d -s TonoPerf:I | sed -n 's/.*TonoPerf: //p' | tee phone-speed-results.txt
grep -q "FAIL" phone-speed-results.txt && { echo "Some speed checks failed."; exit 1; } || echo "All speed checks passed."
