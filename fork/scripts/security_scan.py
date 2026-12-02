"""Summarize local scanner output and flag high findings awaiting review."""

import argparse
import json
from collections import Counter
from pathlib import Path
from typing import Any


def semgrep_high(report: dict[str, Any]) -> set[str]:
    """Report high and critical findings using only rule and location."""
    levels: Counter[str] = Counter()
    high = set()
    for result in report["results"]:
        severity = result["extra"]["severity"]
        levels[severity] += 1
        if severity in {"ERROR", "HIGH", "CRITICAL"}:
            high.add(
                f"semgrep {result['path']}:{result['start']['line']} {result['check_id']}"
            )
    print(
        f"Semgrep: {len(report['results'])} findings {dict(levels)}, {len(report['errors'])} scanner diagnostics"
    )
    if any(error["level"] == "error" for error in report["errors"]):
        raise ValueError("Semgrep reported a scan error. See semgrep.json")
    return high


def osv_high(report: dict[str, Any]) -> set[str]:
    """Report advisory groups with high or critical severity per locked version."""
    high = set()
    count = 0
    unscored = 0
    for source in report["results"] or []:
        path = Path(source["source"]["path"])
        if path.is_absolute():
            path = path.relative_to(Path.cwd())
        for entry in source["packages"]:
            package = entry["package"]
            for group in entry["groups"]:
                count += 1
                labels = {
                    str(v.get("database_specific", {}).get("severity", "")).upper()
                    for v in entry["vulnerabilities"]
                    if v["id"] in group["ids"]
                }
                score = group["max_severity"]
                if not score and not labels - {""}:
                    unscored += 1
                if (score and float(score) >= 7) or labels.intersection(
                    {"HIGH", "CRITICAL"}
                ):
                    high.add(
                        f"osv {path} {package['name']}@{package['version']} {','.join(group['ids'])}"
                    )
    print(
        f"OSV: {count} advisory groups across locked packages, {len(high)} high or critical, {unscored} unscored"
    )
    return high


def main() -> int:
    """Write the review summary and distinguish findings from scanner failures."""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path)
    parser.add_argument("semgrep_status", type=int)
    parser.add_argument("osv_status")
    parser.add_argument(
        "--reviewed", type=Path, help="file of reviewed high finding IDs, one per line"
    )
    args = parser.parse_args()
    high: set[str] = set()
    failed = False
    try:
        if args.semgrep_status:
            print(f"Semgrep failed (exit {args.semgrep_status})")
            failed = True
        else:
            high |= semgrep_high(
                json.loads((args.directory / "semgrep.json").read_text())
            )
        if args.osv_status == "skipped":
            print(
                "OSV skipped. Install OSV-Scanner v2 from https://google.github.io/osv-scanner/installation/"
            )
        elif args.osv_status in {"0", "1"}:
            high |= osv_high(json.loads((args.directory / "osv.json").read_text()))
        else:
            print(f"OSV failed (exit {args.osv_status})")
            failed = True
        reviewed = (
            set(args.reviewed.read_text().splitlines()) if args.reviewed else set()
        )
    except (OSError, ValueError, KeyError, TypeError) as err:
        print(f"Incomplete security scan: {err}")
        return 2
    new = high - reviewed
    print(f"High or critical: {len(high)} total, {len(new)} awaiting review")
    for finding in sorted(high):
        print("NEW" if finding in new else "REVIEWED", finding)
    return 2 if failed else int(bool(new))


if __name__ == "__main__":
    raise SystemExit(main())
