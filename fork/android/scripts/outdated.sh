#!/usr/bin/env bash
# Check catalog versions and advisories without changing the Gradle graph.
set -euo pipefail
cd "$(dirname "$0")/../../.."
status=0
uv run --no-project --python 3.11 --with-requirements fork/requirements-sonar.txt \
    python fork/scripts/android_outdated.py || status=$?
if command -v osv-scanner >/dev/null; then
    osv_status=0
    osv-scanner scan source -L fork/android/gradle/verification-metadata.xml || osv_status=$?
    if ((osv_status > status)); then status=$osv_status; fi
else
    echo "OSV skipped. Install OSV-Scanner v2 from https://google.github.io/osv-scanner/installation/"
fi
exit "$status"
