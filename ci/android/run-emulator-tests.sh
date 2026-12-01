#!/usr/bin/env bash
set -euo pipefail

mkdir -p artifacts
pulse_pid=
emulator_pid=
export ANDROID_SERIAL=emulator-5554
cleanup() {
    if [[ -n "$pulse_pid" ]]; then
        kill "$pulse_pid" 2>/dev/null || true
    fi
    if [[ -n "$emulator_pid" ]]; then
        timeout 10 adb logcat -d > artifacts/logcat.txt 2>&1 || true
        timeout 5 adb emu kill >/dev/null 2>&1 || kill "$emulator_pid" 2>/dev/null || true
    fi
}
trap cleanup EXIT

pulseaudio --start --exit-idle-time=-1
pactl load-module module-null-sink sink_name=virtmic
pactl load-module module-null-sink sink_name=guest_audio
for sink in virtmic guest_audio; do
    pactl set-sink-volume "$sink" 100%
    pactl set-sink-mute "$sink" 0
done
pactl set-source-volume virtmic.monitor 100%
pactl set-source-mute virtmic.monitor 0
pactl set-default-sink guest_audio
pactl set-default-source virtmic.monitor
export PULSE_SOURCE=virtmic.monitor PULSE_SINK=guest_audio

name="lumen_arm64_${REFRESH_HZ}hz"
image="system-images;android-${API_LEVEL};google_apis;arm64-v8a"
export ANDROID_AVD_HOME="${RUNNER_TEMP:?}/lumen-avds"
mkdir -p "$ANDROID_AVD_HOME"
avd_path="$ANDROID_AVD_HOME/$name.avd"
avdmanager create avd --force -n "$name" -p "$avd_path" -k "$image" -d "$EMULATOR_PROFILE" <<< no
config="$avd_path/config.ini"
sed -i -E '/^hw\.lcd\.(width|height|density|vsync)=/d' "$config"
printf '%s\n' "hw.lcd.width=$SCREEN_WIDTH" "hw.lcd.height=$SCREEN_HEIGHT" \
    "hw.lcd.density=$SCREEN_DPI" "hw.lcd.vsync=$REFRESH_HZ" >> "$config"
cp "$config" artifacts/avd-config.ini
"$ANDROID_HOME/emulator/emulator" -list-avds | tee artifacts/avd-list.txt
grep -Fx "$name" artifacts/avd-list.txt

[[ "$(uname -m)" == aarch64 ]]
acceleration=off
qemu_args=(-qemu -machine gic-version=3 -cpu max)
if [[ -r /dev/kvm && -w /dev/kvm ]]; then
    acceleration=on
    qemu_args=()
fi
printf 'Host: %s, acceleration: %s\n' "$(uname -m)" "$acceleration" | tee artifacts/host.txt
"$ANDROID_HOME/emulator/emulator" -avd "$name" -port 5554 -accel "$acceleration" -memory "$RAM_MB" \
    -no-snapshot -no-window -gpu swiftshader_indirect -feature -Vulkan -show-kernel -no-boot-anim -allow-host-audio "${qemu_args[@]}" \
    > artifacts/emulator.log 2>&1 &
emulator_pid=$!
boot_timeout=720
if [[ "$acceleration" == off ]]; then
    boot_timeout=1800
fi
deadline=$((SECONDS + boot_timeout))
next_status=$((SECONDS + 60))
watchdog_adjusted=false
while [[ "$(timeout 10 adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r' || true)" != 1 ]]; do
    if ! kill -0 "$emulator_pid" 2>/dev/null || (( SECONDS >= deadline )); then
        echo "::error::API $API_LEVEL ARM64 emulator did not boot (acceleration=$acceleration)."
        tail -80 artifacts/emulator.log
        exit 1
    fi
    if [[ "$acceleration" == off && "$watchdog_adjusted" == false ]]; then
        if timeout 10 adb shell settings put global watchdog_timeout_millis 300000 2>/dev/null &&
            [[ "$(timeout 8 adb shell settings get global watchdog_timeout_millis 2>/dev/null | tr -d '\r' || true)" == 300000 ]]; then
            watchdog_adjusted=true
            echo "Applied five-minute Android watchdog grace period for software emulation."
        fi
    fi
    if (( SECONDS >= next_status )); then
        printf 'Waiting for ARM64 Android boot (%ss remaining)\n' "$((deadline - SECONDS))"
        timeout 5 adb devices -l || true
        next_status=$((SECONDS + 60))
    fi
    sleep 5
done
abi="$(adb shell getprop ro.product.cpu.abi | tr -d '\r')"
printf 'Guest ABI: %s\n' "$abi" | tee artifacts/guest-abi.txt
[[ "$abi" == arm64-v8a ]]

if [[ ! -s "$WAV_PATH" && -f ci/android/lumentest-audio.wav.gz ]]; then
    gzip -dc ci/android/lumentest-audio.wav.gz > "$WAV_PATH"
fi
if [[ ! -s "$WAV_PATH" ]]; then
    echo "::error file=$WAV_PATH::The input WAV is required for both audio sweeps."
    exit 1
fi

apk_path="${LUMEN_APK_PATH:-app/lumen.apk}"
if [[ -n "${LUMEN_APK_URL:-}" ]]; then
    apk_path="$RUNNER_TEMP/lumen-artifact.apk"
    curl --fail --silent --show-error --location --proto '=https' --proto-redir '=https' \
        --retry 2 --output "$apk_path" "$LUMEN_APK_URL"
fi
if [[ ! -s "$apk_path" ]]; then
    echo "::error::Provide the latest lumen-circle-copilot APK as app/lumen.apk or set LUMEN_APK_URL."
    exit 1
fi
if [[ -n "${LUMEN_APK_SHA256:-}" ]]; then
    printf '%s  %s\n' "$LUMEN_APK_SHA256" "$apk_path" | sha256sum --check
fi
sha256sum "$apk_path" | tee artifacts/apk-sha256.txt
python3 - "$apk_path" <<'CHECK_APK'
import sys
import zipfile
with zipfile.ZipFile(sys.argv[1]) as apk:
    names = apk.namelist()
    if "AndroidManifest.xml" not in names or not any(name.startswith("lib/arm64-v8a/") for name in names):
        raise SystemExit("Expected a standalone APK with ARM64 native libraries.")
CHECK_APK
echo "Installing the SHA-256 verified Lumen APK."
for attempt in {1..3}; do
    if timeout 900 adb install --no-streaming -r "$apk_path"; then
        break
    fi
    if (( attempt == 3 )); then
        echo "::error::Could not install the verified Lumen APK after three attempts."
        exit 1
    fi
    sleep 20
done
adb shell pm path com.lumen.viz | grep -F 'package:'
adb shell pm grant com.lumen.viz android.permission.RECORD_AUDIO

echo "Collecting Android display diagnostics."
adb shell dumpsys -t 90 display > artifacts/display.txt 2>&1 || echo "::warning::Display dump was incomplete."

# STREAM_MUSIC is 3. Read the maximum from the current Android image.
echo "Reading maximum Android media volume."
media_info=
for attempt in {1..5}; do
    if media_info="$(timeout 90 adb shell cmd media_session volume --stream 3 --get 2>&1 | tr -d '\r')"; then
        break
    fi
    printf '%s\n' "$media_info"
    sleep 5
done
media_max="$(sed -nE 's/.*range \[0\.\.([0-9]+)\].*/\1/p' <<< "$media_info")"
if [[ ! "$media_max" =~ ^[1-9][0-9]*$ ]]; then
    printf 'Could not determine Android media volume maximum: %s\n' "$media_info" >&2
    exit 1
fi
timeout 90 adb shell cmd media_session volume --stream 3 --set "$media_max" --get 2>&1 | tee artifacts/volume.txt
grep -F "volume is $media_max " artifacts/volume.txt
adb shell settings put global window_animation_scale 0
adb shell settings put global transition_animation_scale 0
adb shell settings put global animator_duration_scale 0


# The independent player build runs in parallel with the ARM64 boot attempt.
player_dir="$RUNNER_TEMP/lumen-player"
for attempt in {1..24}; do
    if gh run download "$GITHUB_RUN_ID" --repo "$GITHUB_REPOSITORY" --name testplayer --dir "$player_dir"; then
        break
    fi
    sleep 10
done
test -s "$player_dir/testplayer-debug.apk"

run_phase() {
    python3 ci/android/sweep-apk.py "$1" "$REFRESH_HZ" "$fixture_seconds"
}

mic_status=0
capture_status=0
# Keep a single sink-input process running until the microphone phase exits.
read -r sample_rate channels fixture_seconds < <(python3 ci/android/loop-wav.py "$WAV_PATH" --format)
pacat --playback --device=virtmic --volume=65536 --raw --format=s16le --rate="$sample_rate" --channels="$channels" \
    < <(python3 ci/android/loop-wav.py "$WAV_PATH") &
pulse_pid=$!
run_phase mic || mic_status=$?
kill "$pulse_pid" 2>/dev/null || mic_status=1
wait "$pulse_pid" 2>/dev/null || true
pulse_pid=

adb shell am force-stop com.lumen.viz
timeout 600 adb install --no-streaming -r "$player_dir/testplayer-debug.apk"
adb shell am start -W -n com.lumen.testplayer/.MainActivity
run_phase capture || capture_status=$?

printf 'Microphone exit: %s\nPlayback capture exit: %s\n' "$mic_status" "$capture_status" \
    | tee artifacts/phase-status.txt
(( mic_status == 0 && capture_status == 0 ))
