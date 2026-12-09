#!/usr/bin/env bash
# Check catalog versions and advisories without changing the Gradle graph.
set -euo pipefail
cd "$(dirname "$0")/../../.."
status=0
uv run --no-project --python 3.11 --with-requirements fork/requirements-sonar.txt \
    python fork/scripts/android_outdated.py || status=$?
if ! command -v osv-scanner >/dev/null; then
    echo "osv-scanner is required to audit fork/android/gradle/verification-metadata.xml." >&2
    echo "Install OSV-Scanner v2 (for example: brew install osv-scanner, or https://google.github.io/osv-scanner/installation/)." >&2
    exit 1
fi
osv_status=0
python3 fork/scripts/lock-audit.py --android-only || osv_status=$?
if ((osv_status > status)); then status=$osv_status; fi
exit "$status"
