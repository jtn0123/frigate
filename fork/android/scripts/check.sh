#!/usr/bin/env bash
# Runs everything CI runs: formatting, static analysis, unit tests with their
# coverage and its floor, lint, the debug and minified release builds, the
# freshness of the device tests' keep rules, and the tests of the scripts here.
#   --fix    formats before checking
#   --quick  only detekt and the unit tests, for a fast loop while working
set -euo pipefail
cd "$(dirname "$0")/.."

fix=false
quick=false
for arg in "$@"; do
    case "$arg" in
        --fix) fix=true ;;
        --quick) quick=true ;;
        *)
            echo "usage: $0 [--fix] [--quick]" >&2
            exit 2
            ;;
    esac
done

# Gradle needs JDK 21; on macOS pick it when JAVA_HOME is unset.
if [[ -z "${JAVA_HOME:-}" && -x /usr/libexec/java_home ]]; then
    JAVA_HOME="$(/usr/libexec/java_home -v 21)"
    export JAVA_HOME
fi

# The scripts' tests take seconds: release.sh and install.sh against a fake build.
python3 -m unittest discover -s scripts -p 'test_*.py'

if $quick; then
    tasks=(:app:detekt :app:testDebugUnitTest)
else
    tasks=(spotlessCheck :app:detekt :app:testDebugUnitTest :app:koverXmlReportDebug :app:koverVerifyDebug
        :app:lintDebug :app:assembleDebug :app:assembleRelease :app:assembleDebugAndroidTest)
fi
if $fix; then
    tasks=(spotlessApply "${tasks[@]}")
fi
./gradlew "${tasks[@]}"
$quick && exit 0

# AGP builds instrumentation for one target build type per invocation.
./gradlew -Pfrigate.testBuildType=minified :app:assembleMinifiedAndroidTest

# The minified device tests need keep rules for the app code they call. Local CI
# runs those tests only when device files change, so an app change that alters
# such code would otherwise go unnoticed until the next device run.
scripts/device-test-keep-rules.sh --check

# The report's last LINE counter is the whole app's; the HTML report has the detail
# (./gradlew :app:koverHtmlReportDebug). koverVerifyDebug above holds it to the floor
# set in app/build.gradle.kts.
awk -F'"' '/<counter type="LINE"/ { missed = $4; covered = $6 }
    END { if (missed + covered) printf "Line coverage: %.1f%% of %d lines\n", 100 * covered / (missed + covered), missed + covered }' \
    app/build/reports/kover/reportDebug.xml
