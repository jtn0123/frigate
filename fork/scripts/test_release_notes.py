"""Tests for release_notes.py against a throwaway git repository.

python3 -m unittest discover -s fork/scripts -p "test_*.py"
"""

import os
import subprocess
import tempfile
import unittest
from pathlib import Path

import release_notes

GIT_ENV = {
    "GIT_AUTHOR_NAME": "Test",
    "GIT_AUTHOR_EMAIL": "test@example.com",
    "GIT_COMMITTER_NAME": "Test",
    "GIT_COMMITTER_EMAIL": "test@example.com",
    "GIT_CONFIG_GLOBAL": os.devnull,
    "GIT_CONFIG_NOSYSTEM": "1",
}


class ReleaseNotesTest(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.repo = self._tmp.name
        # Each commit gets its own author date, a second after the last, so
        # commits made within one real second never share an identity.
        self._date = 1_700_000_000
        self.git("init", "-q", "-b", "dev")
        self.commit("upstream: initial", "frigate/app.py")
        self.git("tag", "v1.0.0")
        self.git("checkout", "-q", "-b", "main")

    def tearDown(self) -> None:
        self._tmp.cleanup()

    def git(self, *args: str) -> str:
        return subprocess.run(
            ["git", *args],
            cwd=self.repo,
            env={**os.environ, **GIT_ENV, "GIT_AUTHOR_DATE": f"{self._date} +0000"},
            check=True,
            capture_output=True,
            text=True,
        ).stdout

    def commit(self, message: str, *files: str) -> None:
        for name in files:
            path = os.path.join(self.repo, name)
            os.makedirs(os.path.dirname(path), exist_ok=True)
            with open(path, "a") as f:
                f.write(f"{message}\n")
        self._date += 1
        self.git("add", *files)
        self.git("commit", "-q", "-m", message)

    def build(self, previous: str | None = None) -> release_notes.Notes:
        return release_notes.build("main", previous, "dev", cwd=self.repo)

    def write_compat(self, row_id: str, body: str) -> None:
        path = Path(self.repo, "fork", "compat", f"{row_id}.md")
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(body, encoding="utf-8")

    def test_compatibility_uses_new_commit_ids_and_release_tree_contents(self) -> None:
        self.commit("B1: previous fix", "frigate/old.py")
        self.git("tag", "fork/1")
        self.commit("UI1 + B10: update settings", "web/src/settings.tsx")
        self.commit("B2 to B4: update config", "frigate/config.py")
        self.commit("B10: follow up", "frigate/config.py")
        for row_id in ("B1", "UI1", "B10", "B3", "B2", "B5"):
            self.write_compat(row_id, f"- Change for {row_id}.\n")
        self.write_compat("B2", "- First step.\n- Second step.\n")
        self.git("add", "fork/compat")
        self.git("commit", "-qm", "I1: write compatibility notes")
        self.git("tag", "fork/2")
        self.write_compat("B2", "- Later edit.\n")
        self.write_compat("B4", "- Added later.\n")
        self.git("add", "fork/compat")
        self.git("commit", "-qm", "I1: revise compatibility notes")
        self.write_compat("B2", "- Uncommitted edit.\n")

        notes = release_notes.build("fork/2", "fork/1", "dev", cwd=self.repo)
        markdown = release_notes.to_markdown(notes)

        self.assertEqual(
            markdown.split("### Compatibility\n\n")[1].split("\n\n### New")[0],
            "**B2**\n\n- First step.\n- Second step.\n\n"
            "**B3**\n\n- Change for B3.\n\n**B10**\n\n- Change for B10.\n\n"
            "**UI1**\n\n- Change for UI1.",
        )

    def test_compatibility_can_be_the_only_section(self) -> None:
        self.write_compat("H1", "- Update your settings.\n")
        self.git("add", "fork/compat")
        self.commit("H1: document an upgrade", "fork/guide.md")

        markdown = release_notes.to_markdown(self.build())

        self.assertIn(
            "### Compatibility\n\n**H1**\n\n- Update your settings.", markdown
        )
        self.assertNotIn("No user-facing changes.", markdown)

    def test_groups_by_ledger_id_and_hides_internal_work(self) -> None:
        self.commit("UI1: add a camera wall", "web/src/wall.tsx")
        self.commit("D2: fix a crash on reconnect", "frigate/video.py")
        self.commit("D3: cover the reconnect path", "frigate/test/test_video.py")
        self.commit("I4: faster CI checks", "frigate/util/ci.py")
        self.commit("I5: show camera health", "web/src/health.tsx")
        self.commit("I6: lint the fork scripts", "fork/scripts/lint.sh")
        self.commit("E5: patch an advisory", "web/package-lock.json")
        self.commit("F6 + S0: newer web packages", "web/package.json")
        self.commit("fork: scaffold", "web/src/fork/flags.ts")
        self.commit("S0: tick the plan", "fork/PLAN.md")

        notes = self.build()

        self.assertEqual(notes.sections["New"], ["Add a camera wall"])
        # I commits are listed like any other (I67): an I feature is a line,
        # I tooling folds under the hood, and tooling-only files stay hidden
        self.assertEqual(
            notes.sections["Fixes and improvements"],
            ["Fix a crash on reconnect", "Show camera health"],
        )
        self.assertEqual(notes.sections["Under the hood"], ["Faster CI checks"])
        self.assertEqual(notes.sections["Security"], ["Patch an advisory"])
        self.assertEqual(notes.sections["Dependencies"], ["Newer web packages"])
        self.assertEqual(notes.internal, 4)
        self.assertEqual(notes.upstream, "v1.0.0")
        self.assertTrue(notes.first)

    def test_release_note_trailer_overrides_or_hides(self) -> None:
        self.commit(
            "C7: reword the error panel\n\nRelease-note: clearer error messages",
            "web/src/error.tsx",
        )
        self.commit(
            "C8: rename a helper\n\nRelease-note: none",
            "web/src/helper.ts",
        )
        self.commit(
            "I9: CI only, but worth a line\n\nRelease-note: Faster startup",
            "frigate/app.py",
        )

        notes = self.build()

        self.assertEqual(
            notes.sections["Fixes and improvements"],
            ["Clearer error messages", "Faster startup"],
        )
        self.assertEqual(notes.internal, 1)

    def test_since_previous_release_survives_a_rebase(self) -> None:
        self.commit("UI1: add a camera wall", "web/src/wall.tsx")
        self.git("tag", "fork/1")
        self.git("checkout", "-q", "dev")
        self.commit("upstream: newer release", "frigate/other.py")
        self.git("tag", "v1.1.0")
        self.git("checkout", "-q", "main")
        self.git("rebase", "-q", "dev")
        self.commit("UI2: add kiosk mode", "web/src/kiosk.tsx")

        notes = self.build(previous="fork/1")
        markdown = release_notes.to_markdown(notes, "ghcr.io/example/frigate:2")

        self.assertEqual(notes.sections, {"New": ["Add kiosk mode"]})
        self.assertIn("Rebased onto upstream `v1.1.0` (was `v1.0.0`).", markdown)
        self.assertIn("Image: `ghcr.io/example/frigate:2`", markdown)

    def test_a_new_commit_reusing_a_released_subject_is_listed(self) -> None:
        self.commit("C1: fix lint", "web/src/wall.tsx")
        self.git("tag", "fork/1")
        self.commit("C1: fix lint", "web/src/kiosk.tsx")

        notes = self.build(previous="fork/1")

        self.assertEqual(notes.sections, {"Under the hood": ["Fix lint"]})
        self.assertEqual(notes.released, 1)

    def test_a_conflict_edited_rebase_is_not_listed_again(self) -> None:
        self.commit("UI1: add a camera wall", "web/src/wall.tsx")
        self.git("tag", "fork/1")
        # A conflict resolution changes the patch but keeps the author, the
        # author date and the subject, as `commit --amend` does here.
        with open(os.path.join(self.repo, "web/src/wall.tsx"), "a") as f:
            f.write("resolved\n")
        self.git("commit", "-q", "-a", "--amend", "--no-edit")
        self.commit("UI2: add kiosk mode", "web/src/kiosk.tsx")

        notes = self.build(previous="fork/1")

        self.assertEqual(notes.sections, {"New": ["Add kiosk mode"]})
        self.assertEqual(notes.released, 1)

    def test_markdown_ends_with_the_build_marker(self) -> None:
        self.commit("S0: plan only", "fork/PLAN.md")
        head = self.git("rev-parse", "HEAD").strip()

        markdown = release_notes.to_markdown(self.build(previous="v1.0.0"))

        self.assertIn("No user-facing changes.", markdown)
        self.assertNotIn("### Compatibility", markdown)
        self.assertIn(
            "_1 internal change (tests, CI, docs, tooling) not listed._", markdown
        )
        self.assertTrue(markdown.endswith(f"<!-- fork-build: {head} -->"))

    def test_a_range_that_git_would_read_as_an_option_is_refused(self) -> None:
        for bad in ("", "-p", "--output=/tmp/notes"):
            with self.subTest(bad=bad), self.assertRaises(ValueError):
                release_notes.patch_ids(bad, cwd=self.repo)

    def test_tooling_lines_fold_under_the_hood(self) -> None:
        self.commit("C1: faster camera wall.", "web/src/wall.tsx")
        self.commit("C2: ratchet TypeScript hatches", "web/src/types.ts")
        self.commit("F3: Playwright 1.63 and Prettier 3.9", "web/package.json")
        self.commit(
            "C4: treat floating promises as errors\n\n"
            "Release-note: Fewer silent failures",
            "web/src/api.ts",
        )

        notes = self.build()
        markdown = release_notes.to_markdown(notes)

        self.assertEqual(
            notes.sections["Fixes and improvements"],
            ["Faster camera wall", "Fewer silent failures"],
        )
        self.assertEqual(
            notes.sections["Under the hood"],
            ["Ratchet TypeScript hatches", "Playwright 1.63 and Prettier 3.9"],
        )
        self.assertNotIn("Dependencies", notes.sections)
        self.assertIn(
            "<summary>Under the hood (2)</summary>\n\n- Ratchet TypeScript hatches",
            markdown,
        )
        self.assertLess(
            markdown.index("### Fixes and improvements"), markdown.index("<details>")
        )

    def test_ledger_prefix_splits_and_trims_the_subject(self) -> None:
        cases = {
            "UI6 + C2:  Live view": ("UI", "Live view"),
            # a range of IDs (I67)
            "I48 to I54: guard auto-filing": ("I", "guard auto-filing"),
            "I48 to I54 + C2: both": ("I", "both"),
            "I48 to: no end": ("", "I48 to: no end"),
            "I48 tow I54: not a range": ("", "I48 tow I54: not a range"),
            "C1 :\n faster wall\n": ("C", "faster wall"),
            # A whitespace-only text kept its last character before the
            # regex was made linear, and still does.
            "C1:  \t": ("C", "\t"),
            "C1: \n": ("C", " "),
            "C1:": ("", "C1:"),
            "C1:\n\n": ("", "C1:\n\n"),
            "C1: two\nlines": ("", "C1: two\nlines"),
            "fork: no ID": ("", "fork: no ID"),
        }
        for subject, expected in cases.items():
            with self.subTest(subject=subject):
                self.assertEqual(expected, release_notes.ledger_prefix(subject))


if __name__ == "__main__":
    unittest.main()
