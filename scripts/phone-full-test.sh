#!/usr/bin/env bash
# Full test run on a phone plugged in by USB (USB debugging on): every on-screen test,
# image-quality test and speed test, with a plain-language summary at the end.
# Usage: scripts/phone-full-test.sh [app.apk test.apk]
# With no arguments it builds both APKs first (needs the Android SDK). With two APKs, for example
# from the "phone-speed-tests" download of a GitHub Actions run, it only needs adb.
set -uo pipefail
cd "$(dirname "$0")/.."
if [ $# -eq 2 ]; then APP="$1"; TEST="$2"; else
  ./gradlew :app:assembleRelease :app:assembleReleaseAndroidTest || exit 1
  APP=$(ls app/build/outputs/apk/release/*.apk | head -1)
  TEST=$(ls app/build/outputs/apk/androidTest/release/*.apk | head -1)
fi
adb get-state >/dev/null 2>&1 || { echo "No phone found: plug it in and allow USB debugging."; exit 1; }
echo "Phone: $(adb shell getprop ro.product.model)"
adb install -r -g "$APP" && adb install -r -g "$TEST" || exit 1
adb shell rm -rf /sdcard/Android/data/app.tono.camera/files/qa
echo "Put the phone on a table pointing at an ordinary, lit scene. Don't touch it for about 10 minutes."
adb logcat -c
adb shell am instrument -w -r -e package qa.ui,qa.iq,qa.perf app.tono.camera.test/androidx.test.runner.AndroidJUnitRunner > phone-test-raw.txt
mkdir -p phone-test-report
adb pull /sdcard/Android/data/app.tono.camera/files/qa phone-test-report/ >/dev/null 2>&1
adb logcat -d -s TonoPerf:I | sed -n 's/.*TonoPerf: /- /p' > phone-test-report/speed.md
{
  echo "# Tono phone test, $(date)"; echo
  cat phone-test-report/qa/*.md 2>/dev/null
  echo; echo "# speed"; cat phone-test-report/speed.md
} > phone-test-report.md
PASS=$(grep -c "PASS" phone-test-report.md); FAIL=$(grep -c "FAIL" phone-test-report.md)
echo; echo "=== $PASS checks passed, $FAIL failed. Full report: phone-test-report.md ==="
grep "FAIL" phone-test-report.md
[ "$FAIL" -eq 0 ]
