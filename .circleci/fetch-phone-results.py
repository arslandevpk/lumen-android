"""Fetch only the phone job's report inputs from this project's artifacts."""
import json
import os
import sys
from pathlib import Path
from urllib.parse import urlsplit
from urllib.request import Request, urlopen


def fetch(url, token):
    if urlsplit(url).scheme != "https":
        raise ValueError("Artifact URL must use HTTPS.")
    request = Request(url)
    if urlsplit(url).hostname == "circleci.com" or urlsplit(url).hostname.endswith(".circleci.com"):
        request.add_unredirected_header("Circle-Token", token)
    with urlopen(request, timeout=30) as response:
        return response.read()


output = Path(sys.argv[1])
token = os.environ["LUMEN_CIRCLECI_ARTIFACT_TOKEN"]
project = os.environ["LUMEN_PROJECT_SLUG"]
job = int(os.environ["PHONE_TEST_JOB"])
page = json.loads(fetch(f"https://circleci.com/api/v2/project/{project}/{job}/artifacts", token))
allowed = {"phone-run.log", "velo-live-checks.jsonl", "exit-status", "instrumentation.log"}
for artifact in page["items"]:
    path = artifact["path"]
    if path.startswith("phone/") and path.removeprefix("phone/") in allowed:
        (output / Path(path).name).write_bytes(fetch(artifact["url"], token))
if not (output / "exit-status").is_file():
    raise RuntimeError("Phone job did not publish its exit status.")
