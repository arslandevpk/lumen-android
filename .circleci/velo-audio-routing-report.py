import argparse
import json
import os
import re
from pathlib import Path
from xml.etree import ElementTree as ET

from reportlab.lib.styles import getSampleStyleSheet
from reportlab.platypus import Paragraph, SimpleDocTemplate, Spacer
from xml.sax.saxutils import escape

CLASS = "com.lumen.viz.ui.velo.VeloAudioRoutingTest"
PRESETS = {
    "starfieldRoutingAndDisplay": "Starfield",
    "slipstreamRoutingAndDisplay": "Slipstream",
    "odysseyRoutingAndDisplay": "Odyssey",
    "electricIrisRoutingAndDisplay": "Electric Iris",
    "audioWebRoutingAndDisplay": "Audio Web",
    "chromaticDotsRoutingAndDisplay": "Chromatic Dots",
    "strangeAttractorRoutingAndDisplay": "Strange Attractor",
    "pocketLedRoutingAndDisplay": "Pocket LED",
}


def outcomes(results):
    cases = {}
    for path in sorted(results.rglob("*.xml")):
        for case in ET.parse(path).iter("testcase"):
            if case.get("classname") != CLASS:
                continue
            for tag, state in (("failure", "Failed"), ("error", "Failed"), ("skipped", "Skipped")):
                detail = case.find(tag)
                if detail is not None:
                    cases[case.attrib["name"]] = (state, detail.get("message") or detail.text or "")
                    break
            else:
                cases[case.attrib["name"]] = ("Passed", "")
    return cases


COMPONENTS = (
    "Real playback", "FFT 512", "FFT 1024", "FFT 2048", "Sensitivity", "Silence",
    "Beat and transient routing", "Audio attack and release", "Audio-to-render sync",
    "Resolution", "Refresh rate", "Rendered FPS", "Native-size fullscreen surface",
    "Sensitivity visual response",
    "FFT 512 image samples", "FFT 1024 image samples", "FFT 2048 image samples", "FFT visual response",
)


def read_live_checks(log):
    rows = {}
    path = log.with_name("velo-live-checks.jsonl")
    if path.is_file():
        for line in path.read_text(errors="replace").splitlines():
            try:
                row = json.loads(line)
                rows[row["preset"], row["check"]] = row
            except (ValueError, TypeError, KeyError):
                continue
    return rows


def report(results, output, log, phone_log=None):
    live_checks = read_live_checks(log)
    error = ""
    try:
        cases = outcomes(results)
    except ET.ParseError as exc:
        cases = {}
        error = f"Invalid JUnit XML: {exc}"
    missing_reason = error or "No matching JUnit testcase was produced."
    if log.is_file():
        tail = "\n".join(log.read_text(errors="replace").splitlines()[-15:])
        if tail:
            missing_reason += "\nGradle output (tail):\n" + tail

    styles = getSampleStyleSheet()
    story = []

    def paragraph(label, value, style="BodyText"):
        content = escape(value).replace("\n", "<br/>")
        story.append(Paragraph(f"<b>{escape(label)}</b> {content}", styles[style]))
        story.append(Spacer(1, 7))

    paragraph("Velo audio routing test report", "", "Title")
    paragraph("Commit", os.getenv("CIRCLE_SHA1", "unknown"))
    paragraph("Branch", os.getenv("CIRCLE_BRANCH", "unknown"))
    paragraph("FPS interpretation", "The FPS result uses actual renderer frame timestamps. A measured result outside the asserted range fails the test. SwiftShader results describe this emulator.")
    paragraph("Emulator", "lumen-ci, Android API 35 Google APIs, x86_64, SwiftShader.")
    paragraph("Build", "The emulator APK exercises the same commit as the ARM64 APK through an x86_64 build.")
    for name in sorted(PRESETS.keys() | cases.keys()):
        paragraph(name, "", "Heading2")
        state, detail = cases.get(name, ("Not run", missing_reason))
        paragraph("Result", state)
        if name in PRESETS:
            paragraph("Purpose and target", f"Verify audio routing and live display behavior for {PRESETS[name]}.")
            preset = PRESETS[name]
            paragraph("Direct PCM injection", "", "Heading3")
            paragraph("Source", "Generated 44.1 kHz PCM goes directly through the production FFT, analyzer, and preset routing.")
            paragraph("Assertions", "Silence, beat detection, transient attack and decay, tone and sweep routing, FFT sizes 512/1024/2048, and sensitivity response.")
            direct = live_checks.get((preset, "Direct PCM assertions"))
            if direct:
                paragraph(direct["result"], direct["detail"])
                prefix = "Direct PCM measurement "
                measurements = [
                    (int(check.removeprefix(prefix)), row["detail"])
                    for (label, check), row in live_checks.items()
                    if label == preset and check.startswith(prefix) and check.removeprefix(prefix).isdigit()
                ]
                for _, measurement in sorted(measurements):
                    paragraph("Measured", measurement)
            else:
                paragraph("Not run", "No direct PCM result was reported.")
            paragraph("WAV playback through MediaPlayer", "", "Heading3")
            paragraph("Source and flow", "Play a WAV fixture through the app, capture its actual waveform, and use UI Automator to exercise the controls. Screenshot and timing checks use emulator output.")
            paragraph("Reading the two blocks", "Direct PCM records analyzer and routing values. WAV playback adds platform capture, UI, and rendering. The signals and sensitivity settings differ, so absolute levels are not directly comparable.")
            for component in COMPONENTS:
                observed = live_checks.get((PRESETS[name], component))
                if observed:
                    paragraph(f'{component}: {observed["result"]}', f'{observed["purpose"]} {observed["detail"]}')
                else:
                    paragraph(f"{component}: Not run", "No measurement was reported.")
        else:
            paragraph("Coverage", "Test method has no coverage description in this report generator.")
        if detail:
            paragraph("Details", detail)
    paragraph("Across presets", "", "Heading2")
    timings = {}
    for preset in PRESETS.values():
        observation = live_checks.get((preset, "Audio-to-render sync"), {})
        match = re.search(r"visible onset=(\d+) ms", observation.get("detail", ""))
        if observation.get("result") == "Passed" and match:
            timings[preset] = int(match.group(1))
    sensitivity = [live_checks.get((preset, "Sensitivity"), {}).get("result") for preset in PRESETS.values()]
    if all(status == "Passed" for status in sensitivity):
        paragraph("Sensitivity consistency: Passed", "Every preset increased its routed response with gain. Response amplitudes depend on the preset's routing.")
    elif any(status == "Failed" for status in sensitivity):
        paragraph("Sensitivity consistency: Failed", "At least one preset failed its live gain check.")
    else:
        paragraph("Sensitivity consistency: Not run", "One or more presets did not report a gain measurement.")
    sync_failed = any(
        live_checks.get((preset, "Audio-to-render sync"), {}).get("result") == "Failed"
        for preset in PRESETS.values()
    )
    if len(timings) == len(PRESETS):
        spread = max(timings.values()) - min(timings.values())
        sync_failed = spread > 200
        paragraph("Onset consistency: " + ("Failed" if sync_failed else "Passed"),
                  f"Measured spread: {spread} ms across all presets. Limit: 200 ms on this emulator.")
    else:
        paragraph("Onset consistency: " + ("Failed" if sync_failed else "Not run"),
                  f"Comparable onset measurements available for {len(timings)} of {len(PRESETS)} presets.")
    if phone_log is not None:
        phone_checks = read_live_checks(phone_log)
        paragraph("Physical Android phone", "", "Heading2")
        paragraph("Device and test run", phone_log.read_text(errors="replace")[:1200])
        paragraph("Source", "ARM64 instrumentation. The emulator results above are preserved.")
        for preset in PRESETS.values():
            paragraph(preset, "", "Heading3")
            for check in ("Resolution", "Refresh rate", "Rendered FPS", "Native-size fullscreen surface", "Audio-to-render sync"):
                row = phone_checks.get((preset, check))
                if row:
                    paragraph(f'{check}: {row["result"]}', row["detail"])
                else:
                    paragraph(f"{check}: Not run", "No phone measurement was reported.")
    output.parent.mkdir(parents=True, exist_ok=True)
    SimpleDocTemplate(str(output)).build(story)
    return not sync_failed


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("results", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("log", type=Path)
    parser.add_argument("--phone-log", type=Path)
    args = parser.parse_args()
    if not report(args.results, args.output, args.log, args.phone_log):
        raise SystemExit("One or more onset consistency checks failed. See the PDF artifact.")


if __name__ == "__main__":
    main()
