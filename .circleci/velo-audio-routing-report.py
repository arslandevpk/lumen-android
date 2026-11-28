import argparse
import os
from pathlib import Path
from xml.etree import ElementTree as ET

from reportlab.lib.styles import getSampleStyleSheet
from reportlab.platypus import Paragraph, SimpleDocTemplate, Spacer
from xml.sax.saxutils import escape

CLASS = "com.lumen.viz.ui.velo.VeloAudioRoutingTest"
METHOD = "allPresetsRouteAudioAndVerifyLiveDisplayPerformance"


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


def report(results, output, log):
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
    paragraph("Emulator", "lumen-ci, Android API 35 Google APIs, x86_64, SwiftShader.")
    paragraph("Build", "The emulator APK exercises the same commit as the ARM64 APK through an x86_64 build.")
    for name in sorted({METHOD, *cases}):
        paragraph(name, "", "Heading2")
        state, detail = cases.get(name, ("Not run", missing_reason))
        paragraph("Result", state)
        if name == METHOD:
            paragraph("Purpose and target", "Verify audio routing and live display behavior for Starfield, Slipstream, Odyssey, Electric Iris, Audio Web, Chromatic Dots, Strange Attractor, and Pocket LED.")
            paragraph("Setup", "Launch MainActivity with AndroidJUnit4 and a Compose test rule. Generate silence, bass onsets, amplitude transients, and tones at 44.1 kHz.")
            paragraph("Execution", "Feed generated PCM through the production FFT, analyzer, and preset routing. Compare 512, 1024, and 2048 sample windows, sweep frequencies, and vary analyzer gain. Select each preset in the UI and sample display state and renderer frame metrics.")
            paragraph("Assertions", "Verify zero response for silence, beat and transient detection and decay, expected frequency groups and per-preset inputs, consistent band levels across FFT sizes, and monotonic sensitivity. Check the selected and active display mode, expected display dimensions and refresh rate, positive surface dimensions, and measured FPS within 60–120% of the selected rate.")
            paragraph("Scope", "Sensitivity and FFT are exercised with synthetic analyzer inputs. The display check measures emulator rendering. The test does not assert slider interaction, audio-to-pixel latency, or physical-phone performance.")
        else:
            paragraph("Coverage", "Test method has no coverage description in this report generator.")
        if detail:
            paragraph("Details", detail)
    output.parent.mkdir(parents=True, exist_ok=True)
    SimpleDocTemplate(str(output)).build(story)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("results", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("log", type=Path)
    args = parser.parse_args()
    report(args.results, args.output, args.log)


if __name__ == "__main__":
    main()
