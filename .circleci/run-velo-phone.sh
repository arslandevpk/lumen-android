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
endpoint=${LUMEN_PHONE_ADB_ENDPOINT:-}
adb_phone=(adb)
if [[ -n "$endpoint" ]]; then
  adb_phone+=(-s "$endpoint")
fi

{
  printf 'Build commit: %s\n' "$commit"
  printf 'Runner user: %s; ADB: %s\n' "$(id -un)" "$(command -v adb)"
  adb version
  ready=false
  for attempt in {1..12}; do
    if [[ -n "$endpoint" ]]; then
      timeout 5 adb connect "$endpoint" || true
    fi
    if timeout 5 "${adb_phone[@]}" get-state | grep -qx device &&
        model=$(timeout 5 "${adb_phone[@]}" shell getprop ro.product.model) &&
        [[ -n "$model" ]]; then
      ready=true
      break
    fi
    sleep 2
  done
  adb devices -l
  if [[ "$ready" != true ]]; then
    echo 'ADB never provided an authorized device with working shell access.'
    exit 1
  fi
  printf 'Phone: %s\n' "$model"
  "${adb_phone[@]}" shell wm size
  "${adb_phone[@]}" install -r "$app_apk"
  "${adb_phone[@]}" install -r "$test_apk"
} > >(tee "$output/phone-run.log") 2>&1
start=$("${adb_phone[@]}" shell "date '+%m-%d %H:%M:%S.000'" | tr -d '\r')
set +e
"${adb_phone[@]}" shell am instrument -w -r \
  -e class com.lumen.viz.ui.velo.VeloAudioRoutingTest \
  com.lumen.viz.test/androidx.test.runner.AndroidJUnitRunner \
  > "$output/instrumentation.log" 2>&1
status=$?
set -e
"${adb_phone[@]}" logcat -d -T "$start" -v raw -s VeloLiveChecks:I > "$output/velo-live-checks.jsonl"
if [[ $status == 0 ]] && grep -Eq '^OK \((8 tests?)\)' "$output/instrumentation.log"; then
  echo 'Instrumentation: Passed' >> "$output/phone-run.log"
else
  echo 'Instrumentation: Failed or incomplete. See instrumentation.log.' >> "$output/phone-run.log"
  exit 1
fi
