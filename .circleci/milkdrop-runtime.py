import re
import subprocess
import time
import xml.etree.ElementTree as ET
from pathlib import Path

out = Path("/tmp/lumen-runtime")
out.mkdir(exist_ok=True)


def adb(*args, timeout=25):
    return subprocess.check_output(["adb", *args], timeout=timeout)


def bounds(node):
    return tuple(map(int, re.findall(r"\d+", node.attrib["bounds"])))


def click(node):
    x1, y1, x2, y2 = bounds(node)
    adb("shell", "input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2))


def layout():
    adb("shell", "uiautomator", "dump", "/sdcard/lumen-ci.xml")
    data = adb("exec-out", "cat", "/sdcard/lumen-ci.xml")
    (out / "window.xml").write_bytes(data)
    return {node.get("text"): node for node in ET.fromstring(data).iter("node") if node.get("text")}


adb("wait-for-device", timeout=200)
for attempt in range(90):
    if adb("shell", "getprop", "sys.boot_completed").strip() == b"1":
        break
    time.sleep(2)
else:
    raise RuntimeError("Android emulator did not finish booting")

adb("shell", "wm", "size", "1080x1920")
adb("shell", "input", "keyevent", "82")
adb("install", "-r", "app/build/outputs/apk/debug/app-debug.apk", timeout=90)
adb("logcat", "-c")
try:
    adb("shell", "am", "start", "-W", "-n", "com.lumen.viz/.MainActivity")
    time.sleep(6)
    nodes = layout()
    if "Bars" not in nodes:
        adb("shell", "input", "tap", "540", "600")
        nodes = layout()
    mode_names = ("Bars", "Orbit", "Pulse", "Wave", "Mirror", "Dots", "Stereo Ribbon",
                  "Prism", "Constellation", "Starfield", "Reflections")
    for target in ("Constellation", "Starfield", "Reflections"):
        for _ in range(8):
            if target in nodes:
                click(nodes[target])
                break
            visible_modes = [nodes[name] for name in mode_names if name in nodes]
            if not visible_modes:
                raise RuntimeError("Could not locate the visualizer mode row")
            _, y1, _, y2 = bounds(visible_modes[0])
            y = str((y1 + y2) // 2)
            adb("shell", "input", "swipe", "925", y, "190", y, "350")
            nodes = layout()
        else:
            raise RuntimeError(f"Could not find {target} after scrolling")
        time.sleep(3 if target != "Reflections" else 8)
        (out / f"{target.lower()}.png").write_bytes(adb("exec-out", "screencap", "-p"))
        nodes = layout()

finally:
    (out / "logcat.txt").write_bytes(adb("logcat", "-d", "-v", "threadtime"))
    filtered = adb("logcat", "-d", "-v", "threadtime", "-s", "LumenMilkdrop", "LumenParticles", "AndroidRuntime", "libc", "linker")
    (out / "milkdrop.log").write_bytes(filtered)
    print(filtered.decode(errors="replace"), flush=True)
    (out / "screen.png").write_bytes(adb("exec-out", "screencap", "-p"))

for target in ("Constellation", "Starfield", "Reflections"):
    if f"{target} rendered its first frame".encode() not in filtered:
        raise RuntimeError(f"{target} did not render a frame; see milkdrop.log and screenshots")
