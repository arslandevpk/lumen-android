#!/usr/bin/env bash
set -euo pipefail

report_dir=$1
shift
mkdir -p "$report_dir"

if [ "$#" -eq 0 ]; then
    echo "No test classes were selected" >&2
    exit 1
fi

filters=()
for test_class in "$@"; do
    filters+=(--tests "$test_class")
done

status=0
"${GRADLE_BIN:-gradle}" --no-daemon :app:testDebugUnitTest "${filters[@]}" || status=$?
reports=(app/build/test-results/testDebugUnitTest/TEST-*.xml)
if [ -f "${reports[0]}" ]; then
    cp "${reports[@]}" "$report_dir/"
elif [ "$status" -eq 0 ]; then
    echo "Gradle produced no JUnit XML reports" >&2
    exit 1
fi
exit "$status"
