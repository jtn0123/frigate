#!/usr/bin/env bash
# Run the owner's quarterly source and dependency review from any directory.
set -euo pipefail
cd "$(dirname "$0")/../.."
umask 077
mkdir -p .codex-output/security-scan
report=$(mktemp -d ".codex-output/security-scan/$(date +%F).XXXXXX")
echo "Security scan reports: $report"
semgrep_status=0
uvx --python 3.11 --from 'semgrep==1.187.0' semgrep scan \
    --config p/python --config p/typescript --config p/kotlin --metrics off --jobs 2 \
    --exclude node_modules --exclude vendor --exclude third_party --exclude .gradle \
    --exclude build --exclude dist --exclude web/src/components/ui --exclude '*.gen.ts' \
    --exclude '*.min.js' --exclude .codex-output \
    --json --output "$report/semgrep.json" || semgrep_status=$?

osv_status=skipped
if command -v osv-scanner >/dev/null; then
    locks=()
    for lock in docker/{main,rocm}/requirements*.lock fork/requirements*.lock \
        fork/requirements-{audit,sonar}.txt fork/audio_trial/requirements.lock; do
        locks+=(-L "requirements.txt:$lock")
    done
    osv_status=0
    osv-scanner scan source --no-resolve --format json --output-file "$report/osv.json" \
        "${locks[@]}" -L package-lock.json -L web/package-lock.json -L docs/package-lock.json \
        -L fork/android/gradle/verification-metadata.xml || osv_status=$?
fi

python3 fork/scripts/security_scan.py "$report" "$semgrep_status" "$osv_status" "$@" \
    | tee "$report/summary.txt"
