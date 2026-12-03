#!/usr/bin/env bash
# Builds the release APK and keeps a copy with R8's mapping.txt outside the
# repository, so a stack trace from an installed build can still be decoded
# after the next build replaces app/build.
#
#   scripts/release.sh [--require-release-key]
#
# The copy goes to $FRIGATE_ANDROID_RELEASE_DIR (default
# ${XDG_DATA_HOME:-$HOME/.local/share}/frigate-android/releases), in
# <versionCode>-<commit>/, or in <versionCode>-<commit>-dirty-<UTC time>/ for
# uncommitted changes. With --require-release-key, Gradle stops before
# building unless the four FRIGATE_RELEASE_* values are set, and an APK signed
# with the debug key is not kept. The script prints the kept directory last.
# install.sh builds releases through it.
set -euo pipefail
cd "$(dirname "$0")/.."

require_release_key=false
for arg in "$@"; do
    case "$arg" in
        --require-release-key) require_release_key=true ;;
        *)
            sed -n '2,14p' "$0" | sed 's/^# \{0,1\}//' >&2
            exit 2
            ;;
    esac
done

default_releases="${XDG_DATA_HOME:-$HOME/.local/share}/frigate-android/releases"
releases="${FRIGATE_ANDROID_RELEASE_DIR:-$default_releases}"
mkdir -p "$releases"
releases="$(cd "$releases" && pwd -P)"
repo="$(cd "$(git rev-parse --show-toplevel)" && pwd -P)"
if [[ "$releases/" == "$repo/"* ]]; then
    echo "FRIGATE_ANDROID_RELEASE_DIR must be outside the repository: $releases" >&2
    exit 2
fi

find_apksigner() {
    local sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
    if [[ -z "$sdk" && -d "$HOME/Library/Android/sdk" ]]; then
        sdk="$HOME/Library/Android/sdk"
    fi
    if [[ -n "$sdk" && -d "$sdk/build-tools" ]]; then
        local tool
        tool="$(python3 -c '
import os, re, sys
from pathlib import Path

def version_key(path: Path) -> tuple[int, ...]:
    return tuple(int(part) for part in re.findall(r"\d+", path.name))

candidates = [
    p for p in Path(sys.argv[1]).glob("*/apksigner")
    if p.is_file() and os.access(p, os.X_OK)
]
if candidates:
    print(max(candidates, key=lambda p: (version_key(p.parent), p.parent.name)))
' "$sdk/build-tools")"
        if [[ -n "$tool" ]]; then
            echo "$tool"
            return 0
        fi
    fi
    if command -v apksigner >/dev/null 2>&1; then
        command -v apksigner
        return 0
    fi
    return 1
}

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
# Gradle signs it: with the release key when the four FRIGATE_RELEASE_* values
# are set, as Gradle properties or environment variables (and stops naming any
# that are missing), otherwise with the debug key. Only Gradle reads those
# values; with --require-release-key it stops when they are not set. Its
# output goes to stderr, so stdout carries only the directory.
gradle_args=(-q :app:assembleRelease)
if [[ $require_release_key == true ]]; then
    gradle_args+=(-Pfrigate.requireReleaseKey=true)
fi
./gradlew "${gradle_args[@]}" >&2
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

apksigner="$(find_apksigner)" || {
    echo "Could not find apksigner under ANDROID_HOME/build-tools or PATH." >&2
    exit 1
}
if ! cert_output="$("$apksigner" verify --print-certs "$apk")"; then
    echo "apksigner failed to verify $apk." >&2
    exit 1
fi
# The certificate says which key signed the APK, whichever way Gradle got it.
# Android's debug keystore always holds the certificate CN=Android Debug.
signer="$(python3 -c '
import re, sys
prefix = r"^(?:Signer #1|V\d+ Signer:?) certificate "
digest = dn = None
for line in sys.stdin:
    line = line.rstrip("\n")
    if digest is None and (match := re.match(prefix + r"SHA-256 digest:\s*([0-9a-fA-F]{64})\s*$", line)):
        digest = match.group(1).lower()
    elif dn is None and (match := re.match(prefix + r"DN:\s*(.*)$", line)):
        dn = match.group(1)
if digest is None or dn is None:
    sys.exit(1)
debug = re.search(r"(?:^|,)\s*CN=Android Debug\s*(?:,|$)", dn)
print(digest, "debug" if debug else "release")
' <<< "$cert_output")" || {
    echo "Could not read the signing certificate's SHA-256 digest and name from apksigner." >&2
    exit 1
}
cert_sha256="${signer% *}"
signing="${signer#* }"
if [[ $require_release_key == true && $signing == debug ]]; then
    echo "The APK is signed with the debug key, so it is not kept; set up the release key (README, \"Release signing\")." >&2
    exit 2
fi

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
printf '%s\n' \
    "versionName=$name" \
    "versionCode=$code" \
    "commit=$commit" \
    "dirty=$dirty" \
    "buildTime=$built" \
    "signing=$signing" \
    "signingCertSha256=$cert_sha256" \
    > "$staging/metadata.properties"
rm -rf "$target"
mv "$staging" "$target"

old_releases="$HOME/.cache/frigate-android/releases"
if [[ -d "$old_releases" ]]; then
    old_releases_real="$(cd "$old_releases" && pwd -P)"
    old_has_builds=false
    for entry in "$old_releases"/*; do
        if [[ -e "$entry" ]]; then
            old_has_builds=true
            break
        fi
    done
    if [[ "$old_releases_real" != "$releases" && $old_has_builds == true ]]; then
        echo "Note: older kept builds remain in $old_releases; new builds are kept in $releases." >&2
    fi
fi

echo "$target"
