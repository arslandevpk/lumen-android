"""Drive the installed Lumen APK through its UI and read compositor timestamps."""

import json
from pathlib import Path
import re
import shlex
import statistics
import subprocess
import sys
import time
import xml.etree.ElementTree as ET


MODE, REFRESH_HZ, FIXTURE_SECONDS = sys.argv[1:]
OUTPUT = Path("artifacts") / MODE
PACKAGE = "com.lumen.viz"
SOURCE = "Use microphone" if MODE == "mic" else "Internal audio"
PRESETS = (
    "Bars", "Orbit", "Pulse", "Wave", "Mirror", "Dots", "Stereo Ribbon", "Prism",
    "Starfield", "Reflections", "Slipstream", "Odyssey", "Electric Iris",
    "Audio Web", "Chromatic Dots", "Strange Attractor", "Pocket LED",
)
# These presets use a native SurfaceView in the Copilot preset implementation.
NATIVE_SURFACE = set(PRESETS[8:])


def adb(*args, timeout=90):
    return subprocess.check_output(("adb", *args), timeout=timeout)


def shell(*args, timeout=90):
    return adb("shell", shlex.join(args), timeout=timeout).decode(errors="replace")


def tap(x, y):
    shell("input", "tap", str(x), str(y))


def hierarchy():
    shell("uiautomator", "dump", "/data/local/tmp/lumen-ci-ui.xml")
    return ET.fromstring(adb("exec-out", "cat", "/data/local/tmp/lumen-ci-ui.xml"))


def find(label, *, description=False):
    key = "content-desc" if description else "text"
    return next((node for node in hierarchy().iter("node") if node.get(key) == label), None)


def click(node):
    bounds = [int(value) for value in re.findall(r"\d+", node.get("bounds", ""))]
    if len(bounds) != 4:
        raise RuntimeError(f"Invalid UI bounds: {node.attrib}")
    x1, y1, x2, y2 = bounds
    tap((x1 + x2) // 2, (y1 + y2) // 2)


def show_toolbar():
    for _ in range(3):
        if find(SOURCE, description=True) is not None:
            return
        tap(632, 1390)
    raise RuntimeError(f"Could not find source button {SOURCE}")


def select_preset(label):
    for direction in (1, -1):
        for _ in range(12):
            root = hierarchy()
            nodes = list(root.iter("node"))
            item = next((node for node in nodes if node.get("text") == label), None)
            if item is not None:
                click(item)
                return
            row = next(
                (node for node in nodes if node.get("scrollable") == "true"
                 and any(desc.get("text") in PRESETS for desc in node.iter("node"))),
                None,
            )
            if row is None:
                raise RuntimeError("Could not locate the horizontally scrollable preset row")
            x1, y1, x2, y2 = map(int, re.findall(r"\d+", row.get("bounds", "")))
            y = str((y1 + y2) // 2)
            x_start, x_end = (x2 - 40, x1 + 40) if direction > 0 else (x1 + 40, x2 - 40)
            shell("input", "swipe", str(x_start), y, str(x_end), y, "300")
    raise RuntimeError(f"Preset missing from APK UI: {label}")


def screenshot(name):
    (OUTPUT / f"{name}.png").write_bytes(adb("exec-out", "screencap", "-p"))


def check_display_and_volume():
    display = shell("dumpsys", "-t", "25", "display")
    record = next((line for line in display.splitlines() if "mActiveMode=" in line), "")
    if not record:
        record = next((line for line in display.splitlines() if "mActiveSfDisplayMode=" in line), "")
    match = re.search(r"(?:fps|refreshRate)=([\d.]+)", record)
    if not match:
        record = next((line for line in display.splitlines()
                       if 'DisplayDeviceInfo{"Built-in Screen"' in line and "supportedModes" in line), "")
        active_id = re.search(r"\bmodeId (\d+)", record)
        if active_id:
            match = re.search(r"\{id=" + active_id[1] + r",[^}]*fps=([\d.]+)", record)
    if not match or abs(float(match[1]) - float(REFRESH_HZ)) >= 1:
        raise RuntimeError(f"Requested {REFRESH_HZ} Hz. Active Android display mode: {record}")
    size = shell("wm", "size")
    density = shell("wm", "density")
    if "1264x2780" not in size or "476" not in density:
        raise RuntimeError(f"Display geometry mismatch: {size.strip()} / {density.strip()}")
    volume = shell("cmd", "media_session", "volume", "--stream", "3", "--get")
    level = re.search(r"volume is (\d+) in range \[\d+\.\.(\d+)\]", volume)
    if not level or level[1] != level[2]:
        raise RuntimeError(f"Media volume below 100% or unavailable: {volume.strip()}")
    return float(match[1]), int(level[1])


def measure(preset):
    layers = [
        layer for layer in shell("dumpsys", "SurfaceFlinger", "--list").splitlines()
        if PACKAGE in layer and "MainActivity" in layer and "BLAST" in layer
        and ("SurfaceView" in layer) == (preset in NATIVE_SURFACE)
    ]
    if not layers:
        raise RuntimeError(f"No presented-frame layer for {preset}")
    seen = {layer: set() for layer in layers}
    # The first read supplies a device-clock boundary and excludes earlier frames.
    boundary = {}
    end = time.monotonic() + int(FIXTURE_SECONDS) + 3
    while time.monotonic() < end:
        for layer in layers:
            rows = shell("dumpsys", "SurfaceFlinger", "--latency", layer, timeout=35).splitlines()[1:]
            timestamps = {
                int(columns[1]) for row in rows if len(columns := row.split()) == 3
                and columns[1].isdigit() and 0 < int(columns[1]) < 2**63 - 1
            }
            if layer not in boundary:
                boundary[layer] = max(timestamps, default=0)
            else:
                seen[layer].update(value for value in timestamps if value > boundary[layer])
        time.sleep(0.25)
    layer, times = max(seen.items(), key=lambda item: len(item[1]))
    times = sorted(times)
    if len(times) < 2:
        raise RuntimeError("Insufficient valid compositor presentation timestamps")
    frame_ms = sorted((next_frame - prev) / 1e6 for prev, next_frame in zip(times, times[1:]))
    return {
        "layer": layer,
        "presented_frames": len(times),
        "presented_fps": (len(times) - 1) * 1e9 / (times[-1] - times[0]),
        "frame_ms_p50": statistics.median(frame_ms),
        "frame_ms_p95": frame_ms[(95 * len(frame_ms) + 99) // 100 - 1],
        "frame_ms_max": frame_ms[-1],
    }


def main():
    OUTPUT.mkdir(parents=True, exist_ok=True)
    shell("am", "start", "-W", "-n", PACKAGE + "/.MainActivity", timeout=240)
    time.sleep(6)
    show_toolbar()
    click(find(SOURCE, description=True))
    if MODE == "capture":
        for _ in range(8):
            button = find("Start now")
            if button is not None:
                click(button)
                break
            time.sleep(1)
        else:
            raise RuntimeError("The real MediaProjection approval prompt did not appear")
    failures = []
    for preset in PRESETS:
        name = preset.lower().replace(" ", "-")
        result = {"source": MODE, "preset": preset, "requested_hz": int(REFRESH_HZ)}
        try:
            show_toolbar()
            select_preset(preset)
            fullscreen = find("Enter fullscreen", description=True)
            if fullscreen is not None:
                click(fullscreen)
            if find(SOURCE, description=True) is not None:
                tap(632, 1390)
            active_hz, volume = check_display_and_volume()
            screenshot(f"{name}-start")
            result.update(active_hz=active_hz, media_volume=volume, media_volume_percent=100)
            result.update(measure(preset))
            screenshot(f"{name}-end")
            result["status"] = "measured"
        except (RuntimeError, OSError, subprocess.SubprocessError, ET.ParseError) as error:
            failures.append(f"{preset}: {error}")
            result.update(status="failed", error=str(error))
        finally:
            (OUTPUT / f"{name}.json").write_text(json.dumps(result, indent=2) + "\n")
    if failures:
        raise SystemExit("\n".join(failures))


if __name__ == "__main__":
    main()
