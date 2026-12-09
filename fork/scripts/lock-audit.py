"""Scan every published runtime and the fork's tooling locks for advisories.

Dependabot and CodeQL do not replace a complete resolved dependency audit.
Include both main architectures, detector extras, ROCm, the audio companion,
the backend test image, the auditor itself, the web and root npm locks, and
the Android Gradle verification metadata lockfile.

Advisories that do not apply to how the fork runs a package are listed with a
reason in fork/audit-exceptions.json. An exception that no longer matches a
reported advisory fails too, so the list cannot outlive its subject.

    python3 fork/scripts/lock-audit.py                # every lock
    python3 fork/scripts/lock-audit.py --android-only # Android lockfile only
    python3 fork/scripts/lock-audit.py --json X       # pip-audit JSON, for tests
"""

import argparse
import json
import subprocess
import sys
from datetime import date
from pathlib import Path
from typing import Any

_ROOT = Path(__file__).resolve().parents[1]
_REPO_ROOT = _ROOT.parent
EXCEPTIONS = _ROOT / "audit-exceptions.json"
OSV_EMPTY_CONFIG = (
    Path(__file__).resolve().parent
    / "fixtures"
    / "lock-audit"
    / "osv-scanner-empty.toml"
)


def _resolve_lock(lock: str) -> Path:
    """Resolve a repository-relative lock path against the repo root."""
    path = Path(lock)
    return path if path.is_absolute() else _REPO_ROOT / path


# The audio companion installs torch from PyTorch's CPU index; pip-audit needs
# the same index to resolve it, and reports it as skipped either way.
TARGETS: dict[str, list[str]] = {
    "fork/audio_trial/requirements.lock": [
        "--extra-index-url",
        "https://download.pytorch.org/whl/cpu",
    ],
    "fork/requirements-dev.lock": [],
    "fork/requirements-sonar.txt": [],
    "fork/requirements-audit.txt": [],
    "fork/requirements-runtime-amd64.lock": [],
    "fork/requirements-runtime-arm64.lock": [],
    "docker/main/requirements.lock": [],
    "docker/main/requirements-ov.lock": [],
    "docker/main/requirements-axengine.lock": [],
    "docker/rocm/requirements-wheels-rocm.lock": [],
}
NPM_LOCKS = ("web/package-lock.json", "package-lock.json")
ANDROID_LOCKS = ("fork/android/gradle/verification-metadata.xml",)


def audit(requirements: str, extra: list[str]) -> dict[str, Any]:
    """Run pip-audit over one requirements file and return its JSON report."""
    resolved = str(_resolve_lock(requirements))
    result = subprocess.run(
        [
            sys.executable,
            "-m",
            "pip_audit",
            "-r",
            resolved,
            "--no-deps",
            "--disable-pip",
            "--format",
            "json",
            *extra,
        ],
        capture_output=True,
        text=True,
        check=False,
    )
    if not result.stdout:
        raise RuntimeError(
            f"pip-audit produced no report for {requirements}:\n{result.stderr}"
        )
    report: dict[str, Any] = json.loads(result.stdout)
    return report


def findings(report: dict[str, Any]) -> list[tuple[str, str, str]]:
    """Flatten a report into (package, version, advisory id) rows."""
    rows = []
    for dependency in report.get("dependencies", []):
        for vulnerability in dependency.get("vulns", []):
            rows.append(
                (dependency["name"], dependency.get("version", ""), vulnerability["id"])
            )
    return sorted(set(rows))


def npm_findings(lock: str) -> list[tuple[str, str, str]]:
    """Audit the lock alone and return each underlying advisory and affected range."""
    command = [
        "npm",
        "audit",
        "--prefix",
        str(_resolve_lock(lock).parent.resolve()),
        "--package-lock-only",
        "--json",
        "--audit-level=info",
        "--include=prod",
        "--include=dev",
        "--include=optional",
        "--include=peer",
    ]
    try:
        result = subprocess.run(command, capture_output=True, text=True, check=False)
    except FileNotFoundError as err:
        raise RuntimeError(f"npm is required to audit {lock}") from err

    try:
        report = json.loads(result.stdout)
    except ValueError as err:
        raise RuntimeError(
            f"npm audit produced no valid JSON for {lock}: {result.stderr.strip()}"
        ) from err
    if "error" in report or report.get("auditReportVersion") != 2:
        raise RuntimeError(
            f"npm audit failed for {lock}: {report.get('error', 'expected a v2 audit report')}"
        )
    vulnerabilities = report["vulnerabilities"]
    if (
        result.returncode != int(bool(vulnerabilities))
        or len(vulnerabilities) != report["metadata"]["vulnerabilities"]["total"]
    ):
        raise RuntimeError(
            f"Incomplete npm audit report for {lock} (exit {result.returncode})"
        )
    rows = set()
    for package in vulnerabilities.values():
        for via in package["via"]:
            # npm also lists dependents. Their string entries refer back to
            # packages already in this report, not to additional advisories.
            if isinstance(via, str):
                if via not in vulnerabilities:
                    raise RuntimeError(f"Missing npm audit dependency {via} in {lock}")
                continue
            identifier = via["url"].removeprefix("https://github.com/advisories/")
            if not identifier.startswith("GHSA-"):
                identifier = f"npm-{via['source']}"
            rows.add((f"npm:{via['dependency']}", via["range"], identifier))
    if vulnerabilities and not rows:
        raise RuntimeError(f"No advisory details in npm audit report for {lock}")
    return sorted(rows)


def osv_findings(lock: str) -> list[tuple[str, str, str]]:
    """Audit a Gradle verification-metadata lockfile with OSV-Scanner v2."""
    if not OSV_EMPTY_CONFIG.is_file():
        raise RuntimeError(f"Missing empty osv-scanner config at {OSV_EMPTY_CONFIG}")
    command = [
        "osv-scanner",
        "scan",
        "source",
        "--config",
        str(OSV_EMPTY_CONFIG),
        "--format",
        "json",
        "-L",
        str(_resolve_lock(lock)),
    ]
    try:
        result = subprocess.run(command, capture_output=True, text=True, check=False)
    except FileNotFoundError as err:
        raise RuntimeError(
            f"osv-scanner is required to audit {lock} "
            "(install OSV-Scanner v2, for example: brew install osv-scanner)"
        ) from err

    if result.returncode not in (0, 1):
        detail = result.stderr.strip() or result.stdout.strip()
        raise RuntimeError(
            f"osv-scanner failed for {lock} (exit {result.returncode}): {detail}"
        )

    try:
        report = json.loads(result.stdout)
    except ValueError as err:
        raise RuntimeError(
            f"osv-scanner produced no valid JSON for {lock}: {result.stderr.strip()}"
        ) from err

    if not isinstance(report, dict) or not isinstance(report.get("results"), list):
        raise RuntimeError(f"osv-scanner returned unexpected JSON structure for {lock}")

    rows: set[tuple[str, str, str]] = set()
    for result_entry in report["results"]:
        if not isinstance(result_entry, dict):
            raise RuntimeError(f"Malformed osv-scanner result entry for {lock}")
        for pkg_entry in result_entry.get("packages", []):
            if not isinstance(pkg_entry, dict):
                raise RuntimeError(f"Malformed osv-scanner package entry for {lock}")
            package = pkg_entry.get("package")
            if not isinstance(package, dict):
                raise RuntimeError(
                    f"Missing package metadata in osv-scanner output for {lock}"
                )
            name = package.get("name")
            version = package.get("version", "")
            ecosystem = package.get("ecosystem") or "maven"
            if not isinstance(name, str) or not name or not isinstance(version, str):
                raise RuntimeError(
                    f"Invalid package metadata in osv-scanner output for {lock}"
                )
            if not isinstance(ecosystem, str) or not ecosystem.strip():
                raise RuntimeError(
                    f"Invalid ecosystem in osv-scanner output for {lock}"
                )
            prefix = ecosystem.strip().lower()
            for vulnerability in pkg_entry.get("vulnerabilities", []):
                if not isinstance(vulnerability, dict):
                    raise RuntimeError(f"Malformed vulnerability entry for {lock}")
                identifier = vulnerability.get("id")
                if not isinstance(identifier, str) or not identifier:
                    raise RuntimeError(
                        f"Missing vulnerability ID in osv-scanner output for {lock}"
                    )
                rows.add((f"{prefix}:{name}", version, identifier))

    if result.returncode != int(bool(rows)):
        raise RuntimeError(
            f"Incomplete osv-scanner report for {lock} (exit {result.returncode})"
        )
    return sorted(rows)


def review(rows: list[tuple[str, str, str]], exceptions: dict[str, Any]) -> list[str]:
    """Report advisories with no exception, and exceptions nothing reported."""
    allowed = {
        (entry["package"], entry["id"]): entry for entry in exceptions["exceptions"]
    }
    problems = []
    for (package, identifier), entry in allowed.items():
        try:
            date.fromisoformat(entry.get("reviewed", ""))
        except (TypeError, ValueError):
            problems.append(
                f"{package}: exception for {identifier} needs a review date"
            )
        if not isinstance(entry.get("reason"), str) or not entry["reason"].strip():
            problems.append(f"{package}: exception for {identifier} needs a reason")
    seen = set()
    for package, version, identifier in rows:
        entry = allowed.get((package, identifier))
        if entry is None:
            problems.append(
                f"{package} {version}: {identifier} has no reviewed exception"
            )
            continue
        seen.add((package, identifier))
        print(f"  reviewed {package} {identifier}: {entry.get('reason', '')}")
    for key in sorted(allowed.keys() - seen):
        problems.append(
            f"{key[0]}: exception for {key[1]} is no longer reported; remove it "
            "from fork/audit-exceptions.json"
        )
    return problems


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--json", type=Path, help="read a saved pip-audit report instead")
    mode.add_argument(
        "--android-only",
        action="store_true",
        help="audit only the Android verification-metadata lockfile with osv-scanner",
    )
    args = parser.parse_args()
    exceptions = json.loads(EXCEPTIONS.read_text())
    problems: list[str] = []
    rows: list[tuple[str, str, str]] = []
    if args.android_only:
        for lock in ANDROID_LOCKS:
            try:
                found = osv_findings(lock)
            except RuntimeError as err:
                print(f"::error::{err}")
                return 1
            print(f"{lock}: {len(found)} advisories")
            rows += found
        exceptions = {
            "exceptions": [
                entry
                for entry in exceptions["exceptions"]
                if str(entry.get("package", "")).startswith("maven:")
            ]
        }
    else:
        if args.json:
            reports = {str(args.json): json.loads(args.json.read_text())}
            exceptions = {
                "exceptions": [
                    entry
                    for entry in exceptions["exceptions"]
                    if not str(entry.get("package", "")).startswith(("npm:", "maven:"))
                ]
            }
        else:
            reports = {name: audit(name, extra) for name, extra in TARGETS.items()}
        for name, report in reports.items():
            found = findings(report)
            print(f"{name}: {len(found)} advisories")
            rows += found
        if not args.json:
            for lock in NPM_LOCKS:
                try:
                    found = npm_findings(lock)
                except RuntimeError as err:
                    print(f"::error::{err}")
                    return 1
                print(f"{lock}: {len(found)} advisories")
                rows += found
            for lock in ANDROID_LOCKS:
                try:
                    found = osv_findings(lock)
                except RuntimeError as err:
                    print(f"::error::{err}")
                    return 1
                print(f"{lock}: {len(found)} advisories")
                rows += found
    # Reviewed once over every lock, so an exception that applies to one file is
    # not reported as stale by the others.
    problems += review(sorted(set(rows)), exceptions)
    if problems:
        for line in problems:
            print(f"::error::{line}")
        return 1
    print("No unreviewed advisories in the fork's locks")
    return 0


if __name__ == "__main__":
    sys.exit(main())
