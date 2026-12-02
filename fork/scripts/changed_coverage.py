"""Check changed executable lines in the normalized unit coverage reports."""

import re
import subprocess
import sys
from pathlib import Path

from defusedxml.ElementTree import parse


def python_hits(path: Path) -> dict[str, dict[int, bool]]:
    """Read executable lines from the normalized Cobertura report."""
    return {
        entry.attrib["filename"]: {
            int(line.attrib["number"]): int(line.attrib["hits"]) > 0
            for line in entry.findall("lines/line")
        }
        for entry in parse(path).findall(".//class")
    }


def web_hits(path: Path) -> dict[str, dict[int, bool]]:
    """Read executable lines from the normalized LCOV report."""
    result: dict[str, dict[int, bool]] = {}
    for line in path.read_text().splitlines():
        if line.startswith("SF:"):
            current = result.setdefault(line[3:], {})
        elif line.startswith("DA:"):
            number, hits, *_ = line[3:].split(",")
            current[int(number)] = int(hits) > 0
    return result


def check(
    side: str,
    files: dict[str, dict[int, bool]],
    changed: dict[str, list[str]],
    base: str,
) -> bool:
    """Report the uncovered lines in added or modified hunks on this side."""
    total = missing = 0
    for name in sorted(changed.keys() & files.keys()):
        diff = subprocess.check_output(
            [
                "git",
                "--literal-pathspecs",
                "diff",
                "--no-ext-diff",
                "--no-color",
                "--find-renames",
                "--unified=0",
                base,
                "HEAD",
                "--",
                *changed[name],
            ],
        )
        lines = files[name]
        uncovered = []
        for start, length in re.findall(
            rb"^@@ -[0-9,]+ \+(\d+)(?:,(\d+))? @@", diff, re.M
        ):
            for number in range(int(start), int(start) + int(length or 1)):
                if number in lines:
                    total += 1
                    if not lines[number]:
                        uncovered.append(number)
        if uncovered:
            missing += len(uncovered)
            print(f"{name}: uncovered lines {', '.join(map(str, uncovered))}")
    if total:
        print(
            f"{side}: {total - missing}/{total} changed lines covered ({100 * (total - missing) / total:.2f}%, minimum 80%)"
        )
    else:
        print(f"{side}: no changed coverable lines")
    return 100 * (total - missing) >= 80 * total


def main(base: str) -> int:
    """Evaluate Python and web independently against the supplied merge base."""
    raw = subprocess.check_output(
        [
            "git",
            "diff",
            "--find-renames",
            "--name-status",
            "--diff-filter=AMRT",
            "-z",
            base,
            "HEAD",
        ]
    ).decode(errors="surrogateescape")
    fields = iter(raw.split("\0")[:-1])
    changed = {}
    for status in fields:
        paths = [next(fields)]
        if status.startswith("R"):
            paths.append(next(fields))
        changed[paths[-1]] = paths
    python = check(
        "Python", python_hits(Path("coverage-py/coverage.xml")), changed, base
    )
    web = check("Web", web_hits(Path("web/coverage/lcov.info")), changed, base)
    return 0 if python and web else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv[1]))
