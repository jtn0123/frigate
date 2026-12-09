"""Retired grade reports stay archived and tracked files never link to .claude/ (H17)."""

import re
import subprocess
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
ARCHIVE_DIR = ROOT / "fork" / "archive"
SELF_REL = Path(__file__).resolve().relative_to(ROOT).as_posix()

OLD_REPORT_PATHS = (
    "fork/GRADE-REPORT.md",
    ".Codex/grade-report.md",
)

HISTORICAL_RECORDS = (
    "FORK.md",
    "fork/PLAN.md",
    "fork/PLAN2.md",
)

GUARDED_FILES = frozenset({"AGENTS.md", "README.md", "FORK.md"})


def is_guarded_path(rel_path: str) -> bool:
    """Return True when rel_path is inside the guarded docs/scripts surface.

    Matches the paths wired into py_re (fork/scripts/ci-changes.sh) and
    scripts_gates (fork/scripts/check.sh) so every guarded file triggers the
    scripts gate on change.
    """
    if rel_path in GUARDED_FILES:
        return True
    if rel_path.startswith("fork/scripts/"):
        return True
    if rel_path.startswith(("fork/", "docs/")) and rel_path.endswith(".md"):
        return True
    return False


# Markdown links: [label](target)
_MD_LINK_RE = re.compile(r"\]\(([^)\s]+)\)")
# Plain-text paths pointing into .claude/ as a report reference (such as
# .claude/grade-report* or .claude/*.md), ignoring ~/ home paths and plain
# mentions like .claude/settings.local.json or bare .claude/ prose.
_CLAUDE_REPORT_REF_RE = re.compile(
    r"(?:^|[\s`\"'(<]|(?<!~)/)\.claude/"
    r"(?:[^\s`\"')>]*grade-report[^\s`\"')>]*|[^\s`\"')>]+\.md\b)",
    re.IGNORECASE,
)
_ARCHIVE_BANNER_DATE_RE = re.compile(r"Archived on \d{4}-\d{2}-\d{2}")
_OLD_REPORT_MENTION_RE = re.compile(
    r"(?:fork/GRADE-REPORT\.md|\.Codex/grade-report\.md)"
)


def _is_exempt_config(rel_path: str) -> bool:
    """Return True for ignore and config files that may legitimately list .claude/."""
    name = Path(rel_path).name
    if name.startswith(".") and name.endswith("ignore"):
        return True
    return name.endswith((".toml", ".properties"))


def _is_old_report_target(target: str) -> bool:
    """Return True when a markdown link target points at a retired grade report."""
    clean = target.split("#", 1)[0].split("?", 1)[0]
    if "archive/" in clean:
        return False
    return (
        clean.endswith("GRADE-REPORT.md")
        or clean.endswith("/grade-report.md")
        or clean == "grade-report.md"
    )


def find_disallowed_links(rel_path: str, text: str) -> list[str]:
    """Return violations for links to .claude/ or retired grade report paths.

    Args:
        rel_path: Repository-relative POSIX path of the file being checked.
        text: Decoded UTF-8 contents of the file.

    Returns:
        A list of human-readable violation strings, empty when clean.
    """
    if rel_path.startswith("fork/archive/") or rel_path == SELF_REL:
        return []

    is_exempt = _is_exempt_config(rel_path)
    is_historical = rel_path in HISTORICAL_RECORDS or rel_path.startswith(
        "fork/ledger/"
    )
    violations: list[str] = []

    for lineno, line in enumerate(text.splitlines(), start=1):
        for target in _MD_LINK_RE.findall(line):
            if ".claude/" in target:
                violations.append(
                    f"{rel_path}:{lineno}: markdown link to untracked .claude/ ({target})"
                )
            elif _is_old_report_target(target):
                violations.append(
                    f"{rel_path}:{lineno}: markdown link to retired grade report ({target})"
                )

        if not is_exempt and _CLAUDE_REPORT_REF_RE.search(line):
            violations.append(
                f"{rel_path}:{lineno}: reference to untracked .claude/ report"
            )

        if not is_exempt and not is_historical:
            match = _OLD_REPORT_MENTION_RE.search(line)
            if match is not None:
                violations.append(
                    f"{rel_path}:{lineno}: reference to retired report path {match.group(0)}"
                )

    return violations


def find_broken_archive_links(
    archive_file: Path, text: str, root: Path = ROOT
) -> list[str]:
    """Return violations for relative markdown links in an archived file that do not resolve.

    Args:
        archive_file: Path to the markdown file inside fork/archive/.
        text: Decoded UTF-8 contents of archive_file.
        root: Repository root directory.

    Returns:
        A list of human-readable violation strings, empty when every relative
        link resolves inside the repository.
    """
    violations: list[str] = []
    resolved_root = root.resolve()
    rel_file = (
        archive_file.resolve().relative_to(resolved_root).as_posix()
        if archive_file.resolve().is_relative_to(resolved_root)
        else archive_file.as_posix()
    )

    for lineno, line in enumerate(text.splitlines(), start=1):
        for target in _MD_LINK_RE.findall(line):
            if target.startswith(("http://", "https://", "mailto:", "#")):
                continue
            clean = target.split("#", 1)[0].split("?", 1)[0]
            if not clean:
                continue
            resolved = (archive_file.parent / clean).resolve()
            if not resolved.is_relative_to(resolved_root) or not resolved.exists():
                violations.append(
                    f"{rel_file}:{lineno}: broken relative link ({target})"
                )

    return violations


def tracked_files(root: Path = ROOT) -> list[str]:
    """Return all git-tracked relative POSIX paths under root."""
    out = subprocess.check_output(["git", "ls-files", "-z"], cwd=root)
    return [entry for entry in out.decode("utf-8").split("\0") if entry]


class TestGradeReportLinksUnit(unittest.TestCase):
    def test_rejects_markdown_links_to_claude_and_old_reports(self):
        cases = [
            ("fork/README.md", "See [latest](.claude/grade-report-2026-12-08.md)."),
            ("fork/PLAN.md", "Check [the audit](GRADE-REPORT.md) for status."),
            ("fork/README.md", "See [grade](../.Codex/grade-report.md)."),
            ("README.md", "Open [report](fork/GRADE-REPORT.md#summary)."),
        ]
        for rel_path, content in cases:
            with self.subTest(rel_path=rel_path, content=content):
                self.assertTrue(find_disallowed_links(rel_path, content))

    def test_rejects_plain_references_in_active_files(self):
        self.assertTrue(
            find_disallowed_links("AGENTS.md", "Check fork/GRADE-REPORT.md first.")
        )
        self.assertTrue(
            find_disallowed_links("fork/README.md", "See `.Codex/grade-report.md`.")
        )
        self.assertTrue(
            find_disallowed_links("fork/README.md", "Read `.claude/grade-report.md`.")
        )
        self.assertTrue(
            find_disallowed_links(
                "AGENTS.md", "See ../.claude/grade-report-2026-12-08.md for items."
            )
        )

    def test_allows_archive_links_config_files_and_non_report_claude_mentions(self):
        self.assertEqual(
            find_disallowed_links(
                "fork/README.md",
                "- [Archived](archive/GRADE-REPORT-2026-09-18.md)\n"
                "- [Archived 2](archive/grade-report-2026-09-23.md)\n",
            ),
            [],
        )
        for cfg in (
            ".gitignore",
            "fork/android/.gitignore",
            ".dockerignore",
            ".gitleaksignore",
            ".gitleaks.toml",
            "sonar-project.properties",
        ):
            with self.subTest(config=cfg):
                self.assertEqual(
                    find_disallowed_links(cfg, ".claude/*\n.claude/grade-report.md\n"),
                    [],
                )
        # Non-report mentions and home-directory paths are not broken repo links.
        for prose in (
            "Ignore local `.claude/settings.local.json` overrides.\n",
            "Personal notes live in `~/.claude/grade-report.md`.\n",
            "Untracked `.claude/` folders are excluded from git.\n",
        ):
            with self.subTest(prose=prose):
                self.assertEqual(find_disallowed_links("fork/README.md", prose), [])
        self.assertEqual(
            find_disallowed_links(
                "fork/archive/GRADE-REPORT-2026-09-18.md",
                "See [old](../.Codex/grade-report.md).\n",
            ),
            [],
        )
        self.assertEqual(
            find_disallowed_links(
                "fork/ledger/H9.md",
                "| H9 | audit docs | `fork/GRADE-REPORT.md`, `.Codex/grade-report.md` | history | fork-only |\n",
            ),
            [],
        )
        # Historical records still cannot link to untracked .claude/.
        self.assertTrue(
            find_disallowed_links(
                "fork/ledger/H9.md",
                "See [latest](.claude/grade-report-2026-12-08.md).\n",
            )
        )

    def test_detects_broken_archive_relative_links(self):
        sample = ARCHIVE_DIR / "GRADE-REPORT-2026-09-18.md"
        self.assertEqual(
            find_broken_archive_links(
                sample,
                "See [follow-ups](../FOLLOWUPS-20260921.md) and [web](https://example.com) and [sec](#top).\n",
            ),
            [],
        )
        broken = find_broken_archive_links(
            sample,
            "See [missing](FOLLOWUPS-20260921.md) and [outside](../../../etc/passwd).\n",
        )
        self.assertEqual(len(broken), 2)

    def test_archive_banner_date_pattern_accepts_any_iso_date(self):
        self.assertRegex(
            "> **Archived on 2027-01-10.** Historical only.",
            _ARCHIVE_BANNER_DATE_RE,
        )
        self.assertNotRegex(
            "> **Archived.** Missing date.",
            _ARCHIVE_BANNER_DATE_RE,
        )


class TestRepositoryGradeReportLinks(unittest.TestCase):
    def test_old_report_paths_are_retired(self):
        for rel_path in OLD_REPORT_PATHS:
            with self.subTest(path=rel_path):
                self.assertFalse((ROOT / rel_path).exists())

    def test_archived_reports_carry_archive_banner(self):
        archived = sorted(ARCHIVE_DIR.glob("*grade-report*.md")) + sorted(
            ARCHIVE_DIR.glob("*GRADE-REPORT*.md")
        )
        self.assertGreaterEqual(len(archived), 2)
        for path in archived:
            with self.subTest(path=path.name):
                head = "\n".join(path.read_text(encoding="utf-8").splitlines()[:10])
                self.assertRegex(head, _ARCHIVE_BANNER_DATE_RE)
                self.assertIn("fork/ledger/reserved/", head)
                self.assertIn("FORK.md", head)

    def test_archive_relative_links_resolve(self):
        archived = sorted(ARCHIVE_DIR.glob("*.md"))
        self.assertTrue(archived)
        violations: list[str] = []
        for path in archived:
            violations.extend(
                find_broken_archive_links(path, path.read_text(encoding="utf-8"))
            )
        self.assertEqual(violations, [])

    def test_no_tracked_file_outside_archive_links_to_claude_or_old_reports(self):
        violations: list[str] = []
        for rel_path in tracked_files():
            if not is_guarded_path(rel_path):
                continue
            if rel_path.startswith("fork/archive/") or rel_path == SELF_REL:
                continue
            path = ROOT / rel_path
            if not path.is_file():
                continue
            raw = path.read_bytes()
            if b"\x00" in raw:
                continue
            try:
                text = raw.decode("utf-8")
            except UnicodeDecodeError:
                continue
            violations.extend(find_disallowed_links(rel_path, text))
        self.assertEqual(violations, [])


if __name__ == "__main__":
    unittest.main()
