"""Compare pinned Android catalog versions with published Maven metadata."""

import re
import sys
import tomllib
from collections import Counter
from collections.abc import Iterable, Iterator
from pathlib import Path
from typing import Any
from urllib.error import HTTPError, URLError
from urllib.request import urlopen
from xml.etree.ElementTree import ParseError

from defusedxml.ElementTree import parse

CATALOG = Path(__file__).resolve().parents[1] / "android/gradle/libs.versions.toml"
SETTINGS = Path(__file__).resolve().parents[1] / "android/settings.gradle.kts"
REPOSITORIES = (
    "https://dl.google.com/dl/android/maven2",
    "https://repo.maven.apache.org/maven2",
)
# Maven release qualifiers sort after prereleases with the same numeric base.
QUALIFIERS = {
    "dev": 0,
    "snapshot": 0,
    "alpha": 1,
    "a": 1,
    "beta": 2,
    "b": 2,
    "milestone": 3,
    "m": 3,
    "rc": 4,
    "cr": 4,
    "": 5,
    "final": 5,
    "ga": 5,
    "release": 5,
}
FLAVORS = frozenset({"android", "jre"})
VERSION = re.compile(r"(\d+(?:\.\d+)*)(?:[-.]?([a-z]+)(?:[.-]?(\d+))?)?", re.I)
SETTINGS_CONSTRAINT = re.compile(r'add\(\s*"([^":\s]+:[^":\s]+):([^":\s]+)"\s*\)')
Key = tuple[tuple[int, ...], int, int]


def split_flavor(version: str) -> tuple[str, str]:
    """Split a known Maven flavor suffix (such as -android or -jre) from a version."""
    lowered = version.lower()
    for flavor in FLAVORS:
        suffix = f"-{flavor}"
        if lowered.endswith(suffix):
            return lowered[: -len(suffix)], flavor
    return lowered, ""


def version_key(version: str) -> Key | None:
    """Order numeric releases and known qualifiers, including alpha.10 and RC2."""
    core, _flavor = split_flavor(version)
    match = VERSION.fullmatch(core)
    if match is None:
        return None
    base, qualifier, sequence = match.groups()
    rank = QUALIFIERS.get(qualifier or "")
    if rank is None:
        return None
    parts = [int(part) for part in base.split(".")]
    while len(parts) > 1 and parts[-1] == 0:
        parts.pop()
    return tuple(parts), rank, int(sequence or 0)


def newest(versions: Iterable[str], current: str) -> tuple[str, str]:
    """Return the newest eligible publication and its relation to the pin."""
    _, pin_flavor = split_flavor(current)
    pin = version_key(current)
    if pin is None:
        raise ValueError(f"unsupported pinned version {current}")
    choices = [
        (key, version)
        for version in versions
        if split_flavor(version)[1] == pin_flavor
        and (key := version_key(version))
        and (pin[1] < QUALIFIERS[""] or key[1] == QUALIFIERS[""])
    ]
    if not choices:
        raise ValueError("no eligible versions in Maven metadata")
    key, version = max(choices)
    if key < pin:
        return version, "pin ahead"
    return version, "update" if key > pin else "current"


def pins(
    catalog: dict[str, Any], settings_text: str = ""
) -> Iterator[tuple[str, str, str]]:
    """Yield pinned library, plugin marker and separately configured tool coordinates."""
    versions = catalog["versions"]
    for alias, library in catalog["libraries"].items():
        version = library.get("version")
        if version is None:  # Selected by the Compose BOM.
            continue
        module = library.get("module") or f"{library['group']}:{library['name']}"
        yield (
            alias,
            module,
            versions[version["ref"]] if isinstance(version, dict) else version,
        )
    for alias, plugin in catalog["plugins"].items():
        plugin_id = plugin["id"]
        version = plugin["version"]
        yield (
            f"plugin {alias}",
            f"{plugin_id}:{plugin_id}.gradle.plugin",
            (versions[version["ref"]] if isinstance(version, dict) else version),
        )
    # Spotless takes the ktlint pin directly in the root build.gradle.kts.
    yield "ktlint", "com.pinterest.ktlint:ktlint-cli", versions["ktlint"]
    for module, version in SETTINGS_CONSTRAINT.findall(settings_text):
        artifact = module.split(":", 1)[1]
        yield f"settings {artifact}", module, version


def publications(module: str) -> set[str]:
    """Collect metadata from both repositories, allowing for absent artifacts."""
    group, artifact = module.split(":")
    suffix = f"{group.replace('.', '/')}/{artifact}/maven-metadata.xml"
    versions: set[str] = set()
    for repo in REPOSITORIES:
        try:
            with urlopen(f"{repo}/{suffix}", timeout=15) as response:
                metadata = parse(response, forbid_dtd=True)
                versions.update(
                    node.text
                    for node in metadata.findall("versioning/versions/version")
                    if node.text
                )
        except HTTPError as error:
            if error.code != 404:
                raise
    return versions


def main() -> int:
    """Print one result per catalog pin and flag incomplete metadata checks."""
    with CATALOG.open("rb") as source:
        catalog = tomllib.load(source)
    settings_text = SETTINGS.read_text(encoding="utf-8") if SETTINGS.is_file() else ""
    counts: Counter[str] = Counter()
    metadata_cache: dict[str, set[str]] = {}
    for alias, module, pin in pins(catalog, settings_text):
        try:
            versions = metadata_cache.get(module)
            if versions is None:
                versions = publications(module)
                metadata_cache[module] = versions
            latest, status = newest(versions, pin)
        except (URLError, TimeoutError, ParseError, ValueError) as error:
            print(f"{alias} ({module}) {pin}: {error}", file=sys.stderr)
            counts["unknown"] += 1
            continue
        counts[status] += 1
        print(f"{alias} ({module}): {pin} -> {latest} [{status}]")
    print(
        f"Catalog: {sum(counts.values())} pins, {counts['update']} updates, "
        f"{counts['current']} current, {counts['pin ahead']} ahead, {counts['unknown']} unknown"
    )
    return 2 if counts["unknown"] else 0


if __name__ == "__main__":
    raise SystemExit(main())
