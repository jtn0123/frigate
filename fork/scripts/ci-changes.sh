#!/usr/bin/env bash
# Decides which "Fork - Checks" jobs a push or pull request needs, so unguarded
# docs-only commits (CONTRIBUTING.md, SECURITY.md) skip the web and Python suites. Writes to
# $GITHUB_OUTPUT (stdout when run by hand):
#
#   web=       the web lint and E2E jobs
#   python=    the light Python job: ruff, fork mypy and the fork/scripts tests
#   backend=   the jobs that build backend images beside the coverage suite:
#              the non-root NVR runtime check and the audio companion
#   coverage=  the two coverage suites (web unit tests; the test image's mypy,
#              API spec and unittest job) and the Sonar scan they feed. True
#              whenever web or backend is, since Sonar needs both reports.
#
#   android=        the Android gate (fork/android/scripts/check.sh, I168).
#                   True whenever android_device is.
#   android_device= the instrumented tests on a device, which local CI runs
#                   for the app's keep rules, build files and androidTest
#
# --files reads the changed paths on stdin instead (check.sh --fast passes its
# uncommitted and untracked files too). Anything it cannot diff runs every gate.
#
#   fork/scripts/ci-changes.sh [base-sha]    # default base: origin/next
set -euo pipefail

out="${GITHUB_OUTPUT:-/dev/stdout}"
base="${1:-${BASE_SHA:-origin/next}}"

emit() {
  {
    echo "web=$1"
    echo "python=$2"
    echo "backend=$3"
    echo "coverage=$4"
    echo "android=$5"
    echo "android_device=$6"
  } >>"$out"
}

if [[ "${1:-}" == "--files" ]]; then
  files="$(cat)"
elif [[ "${GITHUB_EVENT_NAME:-}" == "workflow_dispatch" ]]; then
  emit true true true true true true
  exit 0
elif [[ -z "$base" || "$base" =~ ^0+$ ]] || ! git cat-file -e "${base}^{commit}" 2>/dev/null; then
  echo "no usable base (${base:-empty}): running everything" >&2
  emit true true true true true true
  exit 0
else
  files="$(git diff --name-only --no-renames "$base" HEAD)"
  echo "changed since ${base}:" >&2
  echo "  ${files//$'\n'/$'\n'  }" >&2
fi

# The workflow and the shell scripts behind the gates affect every job: a pull
# request that breaks check.sh or the Sonar expiry file must not go green by
# skipping the suites (I37). The Python scripts only need the Python jobs.
shared='^(\.coveragerc$|sonar-project\.properties$|fork/requirements-(sonar|audit)\.txt$|fork/audit-exceptions\.json$|fork/coverage-floor\.json$|fork/sonar-token\.env$|\.github/workflows/fork-checks\.yml|\.github/actions/fork-web-setup/|fork/scripts/[^/]+\.sh$)'
# The web jobs read the ratchet and bundle budget baselines under fork/.
web_re="${shared}|^web/|^docs/static/frigate-api\.yaml$|^fork/(type-ratchet|bundle-budget)\.json$"
# Everything fork/Dockerfile.test and fork/Dockerfile.rootless-test build from,
# and every source .coveragerc measures. The fork/scripts tests run in the
# image under coverage too, so a script change needs this suite for Sonar.
backend_re="${shared}|^fork/(audio_trial|monitoring|benchmarks)/|^(frigate|migrations|docker|testing-scripts)/|^[^/]+\.py$|^(pyproject\.toml|Makefile|\.dockerignore)$|^fork/(Dockerfile\.(test|rootless-test)|runtime-base\.env|requirements-dev\.lock|requirements-runtime-[a-z0-9]+\.lock)$|^fork/scripts/[^/]+\.py$|^docs/static/frigate-(api\.yaml|analytics-schema\.json)$|^\.github/workflows/fork-(build|concurrency)-benchmark\.yml$|^fork/android/app/src/test/(resources/(contract/|health\.json$)|java/com/jtn/frigateviewer/ui/HealthFormattingTest\.kt$)"
# The light job also runs fork/scripts/test_*.py: test_ledger.py validates the
# ledger rows, FORK.md and fork/compat/, test_grade_report_links.py validates
# archived grade reports and guarded docs (AGENTS.md, README.md, fork/**/*.md,
# docs/**/*.md, fork/scripts/**), test_build_scripts.py checks the release VM
# and LOCAL-CI.md, test_fork_workflows.py checks fork workflows and actions,
# test_download_security.py checks .devcontainer/post_create.sh,
# test_android_scripts.py checks the Android catalog/settings/outdated.sh, and
# the locks gate audits the web/root npm locks and Android verification
# metadata (I69, F29, D99, F33, H17).
py_re="${backend_re}|^fork/(ledger|compat|release-vm|archive|scripts)/|^fork/.*\.md$|^docs/.*\.md$|^(FORK|AGENTS|README)\.md$|^fork/mypy\.ini$|^(web/)?package-lock\.json$|^fork/android/(gradle/(verification-metadata\.xml|libs\.versions\.toml)|settings\.gradle\.kts|scripts/outdated\.sh)$|^\.github/workflows/fork-.*\.yml$|^\.github/actions/fork-|^\.devcontainer/post_create\.sh$"
# Sonar reads every file except its exclusions (fork/android/**, images) and
# has no Markdown analyzer, so a change made only of those gives the scan, and
# the coverage it needs, nothing to judge (I69).
sonar_blind='^fork/android/|\.md$|\.(png|jpg|webp|gif|ico|woff2)$'

has() {
  local pattern="$1"
  grep -Eq "$pattern" <<<"$files"
  return $?
}
# The app, the API spec it is generated from and its workflow; check.sh holds
# the gate itself, so a change there runs it too (I37).
android_re='^(fork/android/|docs/static/frigate-api\.yaml$|\.github/workflows/fork-android\.yml$|fork/scripts/check\.sh$)'
android_device_re='^(fork/android/(app/(proguard-[^/]*\.pro$|build\.gradle\.kts$|src/androidTest/)|gradle/libs\.versions\.toml$)|\.github/workflows/fork-android-device\.yml$)'
android_device="$(has "$android_device_re" && echo true || echo false)"
android="$(has "$android_re" || [[ "$android_device" == true ]] && echo true || echo false)"
web="$(has "$web_re" && echo true || echo false)"
backend="$(has "$backend_re" && echo true || echo false)"
python="$(has "$py_re" && echo true || echo false)"
sonar_sees="$(grep -Evq "$sonar_blind" <<<"$files" && echo true || echo false)"
coverage=false
if [[ "$web" == true || "$backend" == true || "$sonar_sees" == true ]]; then
  coverage=true
fi
if [[ "${GITHUB_EVENT_NAME:-}" == "push" ]]; then
  # A push keeps the coverage suites and the backend jobs it always had: every
  # commit on next, main and sync/** gets a full backend run, and on next the
  # Sonar scan judges the whole branch, which needs the Python coverage of
  # every file, not only the changed ones.
  backend=true
  coverage=true
  python=true
fi
# Sonar judges next on the whole branch (every line inside its new-code
# period), and most web coverage is measured by the E2E suite. The scan runs on
# every push to next, so a push that skipped E2E, whether Python-only or
# docs-only, would report the web code as untested and fail the coverage
# condition (58.5% instead of 83.5% on 2026-09-17). There the web jobs always
# run. A pull request is judged on its own lines, so it keeps the filter.
if [[ "${GITHUB_EVENT_NAME:-}" == "push" && "${GITHUB_REF:-}" == "refs/heads/next" ]]; then
  web=true
  android=true
fi
emit "$web" "$python" "$backend" "$coverage" "$android" "$android_device"
