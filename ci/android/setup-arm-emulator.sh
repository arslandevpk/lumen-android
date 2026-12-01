#!/usr/bin/env bash
set -euo pipefail
[[ "$(uname -m)" == aarch64 ]]
mkdir -p artifacts

sudo apt-get update -qq
sudo apt-get install -y adb pulseaudio pulseaudio-utils libpulse0 libgl1 libx11-6 libxcb1 libnss3

sdk="$RUNNER_TEMP/lumen-android-sdk"
mkdir -p "$sdk/platform-tools"
ln -s /usr/bin/adb "$sdk/platform-tools/adb"
echo "ANDROID_HOME=$sdk" >> "$GITHUB_ENV"
echo "ANDROID_SDK_ROOT=$sdk" >> "$GITHUB_ENV"

tools_version=12266719
curl -fsSL --retry 2 "https://dl.google.com/android/repository/commandlinetools-linux-${tools_version}_latest.zip" -o "$RUNNER_TEMP/tools.zip"
unzip -q "$RUNNER_TEMP/tools.zip" -d "$RUNNER_TEMP/lumen-tools"
mkdir -p "$sdk/cmdline-tools"
mv "$RUNNER_TEMP/lumen-tools/cmdline-tools" "$sdk/cmdline-tools/latest"
echo "$sdk/cmdline-tools/latest/bin" >> "$GITHUB_PATH"

archive="$RUNNER_TEMP/lumen-emu.zip"
curl -fsSL --retry 2 'https://github.com/Changqing-JING/android-emulator-aarch64-linux/releases/download/v2.12.0-19097-g85fa07f04ef/sdk-repo-linux_aarch64-emulator-standalone-0.zip' -o "$archive"
printf '67ce4f576687b067d9b36668405b86b9749745d67d31037616aac12c49c63a65  %s\n' "$archive" | sha256sum --check
unzip -q "$archive" -d "$sdk"
test -x "$sdk/emulator/emulator"
cat > "$sdk/emulator/package.xml" <<'XML'
<?xml version="1.0" encoding="UTF-8"?>
<repo:repository xmlns:repo="http://schemas.android.com/repository/android/generic/02" xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance">
  <localPackage path="emulator" obsolete="false">
    <type-details xsi:type="repo:genericDetailsType"/>
    <revision><major>36</major></revision>
    <display-name>Android Emulator</display-name>
  </localPackage>
</repo:repository>
XML
"$sdk/emulator/emulator" -version > artifacts/emulator-version.txt 2>&1

# Install the unmodified Google ARM64 guest archive directly. SDK Manager's emulator
# dependency only offers Google's Linux x64 executable.
python3 - "$sdk" "$API_LEVEL" <<'PY'
import hashlib
from pathlib import Path
import subprocess
import sys
import urllib.request
import xml.etree.ElementTree as ET
import zipfile

sdk, api = Path(sys.argv[1]), sys.argv[2]
base = "https://dl.google.com/android/repository/sys-img/google_apis/"
with urllib.request.urlopen(base + "sys-img2-3.xml", timeout=30) as response:
    index = ET.parse(response).getroot()
package_id = f"system-images;android-{api};google_apis;arm64-v8a"
package = next(p for p in index.findall("remotePackage") if p.get("path") == package_id)
archive = package.find("archives/archive/complete")
filename = sdk / "guest.zip"
subprocess.run(["curl", "-fsSL", "--retry", "2", base + archive.findtext("url"), "-o", str(filename)], check=True)
checksum = archive.find("checksum")
algorithm = checksum.get("type", "sha1").replace("-", "")
with filename.open("rb") as stream:
    assert hashlib.file_digest(stream, algorithm).hexdigest() == checksum.text
target = sdk / f"system-images/android-{api}/google_apis"
with zipfile.ZipFile(filename) as guest:
    guest.extractall(target)
filename.unlink()
assert (target / "arm64-v8a/system.img").is_file()
PY
