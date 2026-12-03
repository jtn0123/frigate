#!/usr/bin/env bash
# Builds the release APK and keeps a copy with R8's mapping.txt outside the
# repository, so a stack trace from an installed build can still be decoded
# after the next build replaces app/build.
#
#   scripts/release.sh
#
# The copy goes to $FRIGATE_ANDROID_RELEASE_DIR (default
# ~/.cache/frigate-android/releases), in <versionCode>-<commit>/, or in
# <versionCode>-<commit>-dirty-<UTC time>/ for uncommitted changes. The script
# prints that directory last. install.sh builds releases through it.
set -euo pipefail
cd "$(dirname "$0")/.."

if [[ $# -gt 0 ]]; then
    sed -n '2,11p' "$0" | sed 's/^# \{0,1\}//' >&2
    exit 2
fi

releases="${FRIGATE_ANDROID_RELEASE_DIR:-$HOME/.cache/frigate-android/releases}"
mkdir -p "$releases"
releases="$(cd "$releases" && pwd -P)"
repo="$(cd "$(git rev-parse --show-toplevel)" && pwd -P)"
if [[ "$releases/" == "$repo/"* ]]; then
    echo "FRIGATE_ANDROID_RELEASE_DIR must be outside the repository: $releases" >&2
    exit 2
fi

# A build of uncommitted changes is kept too, since that is what the owner
# installs while trying a change. Its commit alone does not name the source,
# so it is marked dirty and never replaces another build.
commit="$(git rev-parse HEAD)"
dirty=false
if [[ -n "$(git status --porcelain)" ]]; then
    dirty=true
    echo "The working tree has uncommitted changes; the kept build is marked dirty." >&2
fi

if [[ -z "${JAVA_HOME:-}" && -x /usr/libexec/java_home ]]; then
    JAVA_HOME="$(/usr/libexec/java_home -v 21)"
    export JAVA_HOME
fi
# Gradle signs it: with the release key when FRIGATE_RELEASE_* are set (and
# stops naming any that are missing), otherwise with the debug key. Its
# output goes to stderr, so stdout carries only the directory.
./gradlew -q :app:assembleRelease >&2
built="$(date -u +%Y-%m-%dT%H:%M:%SZ)"

outputs=app/build/outputs
apk="$outputs/apk/release/app-release.apk"
mapping="$outputs/mapping/release/mapping.txt"
for file in "$apk" "$mapping"; do
    if [[ ! -s "$file" ]]; then
        echo "assembleRelease left no $file to keep." >&2
        exit 1
    fi
done
# AGP's output-metadata.json is JSON, and stock macOS has no jq.
version="$(python3 -c '
import json, sys
(element,) = json.load(open(sys.argv[1]))["elements"]
print(element["versionCode"], element["versionName"], sep="\t")
' "$outputs/apk/release/output-metadata.json")"
IFS=$'\t' read -r code name <<< "$version"

key="$code-${commit:0:12}"
if [[ $dirty == true ]]; then
    key="$key-dirty-${built//[-:]/}"
fi
target="$releases/$key"
# Assembled beside the target and moved into place, so a failed copy never
# leaves a directory without its mapping.
staging="$(mktemp -d "$releases/.staging.XXXXXX")"
trap 'rm -rf "$staging"' EXIT
cp "$apk" "$mapping" "$staging/"
printf '%s\n' "versionName=$name" "versionCode=$code" "commit=$commit" "dirty=$dirty" "buildTime=$built" \
    > "$staging/metadata.properties"
rm -rf "$target"
mv "$staging" "$target"
echo "$target"
