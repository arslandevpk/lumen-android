#!/usr/bin/env bash
set -euo pipefail

if [[ $# != 4 ]]; then
  echo "Usage: $0 APP_APK TEST_APK COMMIT_SHA OUTPUT_DIR" >&2
  exit 2
fi
app_apk=$1
test_apk=$2
commit=$3
output=$4
mkdir -p "$output"
adb get-state | grep -qx device
adb install -r "$app_apk"
adb install -r "$test_apk"
start=$(adb shell date '+%m-%d %H:%M:%S.000' | tr -d '\r')
{
  printf 'Build commit: %s\n' "$commit"
  printf 'Phone: '
  adb shell getprop ro.product.model
  adb shell wm size
} > "$output/phone-run.log"
set +e
adb shell am instrument -w -r \
  -e class com.lumen.viz.ui.velo.VeloAudioRoutingTest \
  com.lumen.viz.test/androidx.test.runner.AndroidJUnitRunner \
  > "$output/instrumentation.log" 2>&1
status=$?
set -e
adb logcat -d -T "$start" -v raw -s VeloLiveChecks:I > "$output/velo-live-checks.jsonl"
if [[ $status == 0 ]] && grep -Eq '^OK \((8 tests?)\)' "$output/instrumentation.log"; then
  echo 'Instrumentation: Passed' >> "$output/phone-run.log"
else
  echo 'Instrumentation: Failed or incomplete. See instrumentation.log.' >> "$output/phone-run.log"
  exit 1
fi
