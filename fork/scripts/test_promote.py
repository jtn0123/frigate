"""Tests for promote.sh against throwaway git repositories.

python3 -m unittest discover -s fork/scripts -p "test_*.py"
"""

import os
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

from local_ci import ALL_GATES, RunRecord, description

SCRIPTS = Path(__file__).resolve().parent
GIT_ENV = {
    "GIT_AUTHOR_NAME": "Test",
    "GIT_AUTHOR_EMAIL": "test@example.com",
    "GIT_COMMITTER_NAME": "Test",
    "GIT_COMMITTER_EMAIL": "test@example.com",
    "GIT_CONFIG_GLOBAL": os.devnull,
    "GIT_CONFIG_NOSYSTEM": "1",
}
# Answers the gh queries promote.sh makes, and logs each: the "Checks passed"
# commit status on next (STATUS, success by default, with STATUS_DESCRIPTION),
# the GitHub Actions check run (CHECK_RUN, none by default) and no previous
# release.
GH_STUB = """#!/bin/sh
echo "$*" >> "$GH_LOG"
case "$1 $2" in
  api*/status) printf '{"state":"%s","description":"%s"}' "${STATUS:-success}" "$STATUS_DESCRIPTION" ;;
  api*/check-runs*) echo "${CHECK_RUN:-none/}" ;;
esac
"""
FEATURE_DATE = "1700000000 +0000"


class PromoteTest(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        root = Path(self._tmp.name)
        self.origin = root / "origin.git"
        self.repo = root / "work"
        bin_dir = root / "bin"
        bin_dir.mkdir()
        (bin_dir / "gh").write_text(GH_STUB)
        (bin_dir / "gh").chmod(0o755)
        self.env = {
            **os.environ,
            **GIT_ENV,
            "FORK_CI_HOME": str(root / "ci"),
            "GH_LOG": str(root / "gh.log"),
            "PATH": f"{bin_dir}{os.pathsep}{os.environ['PATH']}",
        }
        subprocess.run(
            ["git", "init", "-q", "--bare", str(self.origin)], check=True, env=self.env
        )
        self.repo.mkdir()
        self.git("init", "-q", "-b", "dev")
        self.git("remote", "add", "origin", str(self.origin))
        self.commit("upstream: initial", "frigate/app.py", "upstream\n")
        self.git("tag", "v1.0.0")
        self.git("checkout", "-q", "-b", "next")
        self.commit("UI1: add a camera wall", "web/src/wall.tsx", "wall\n")
        # main was promoted from this next.
        self.git("push", "-q", "--tags", "origin", "dev", "next", "next:main")
        # promote.sh previews the notes with the promoted repository's copy.
        (self.repo / "fork" / "scripts").mkdir(parents=True)
        for script in ("release_notes.py", "upstream_base.py"):
            shutil.copy(SCRIPTS / script, self.repo / "fork" / "scripts")

    def tearDown(self) -> None:
        self._tmp.cleanup()

    def git(self, *args: str) -> str:
        return subprocess.run(
            ["git", *args],
            cwd=self.repo,
            env=self.env,
            check=True,
            capture_output=True,
            text=True,
        ).stdout

    def commit(
        self, message: str, name: str, content: str, date: str = FEATURE_DATE
    ) -> None:
        path = self.repo / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(content)
        self.git("add", name)
        subprocess.run(
            ["git", "commit", "-q", "-m", message],
            cwd=self.repo,
            env={**self.env, "GIT_AUTHOR_DATE": date, "GIT_COMMITTER_DATE": date},
            check=True,
        )

    def remote(self, branch: str) -> str:
        return self.git("ls-remote", "origin", f"refs/heads/{branch}").split()[0]

    def promote(
        self, *args: str, answer: str = "", **checks: str
    ) -> subprocess.CompletedProcess:
        # A full local CI run of next's tip, recorded here (D89).
        sha = self.remote("next")
        logs = Path(self.env["FORK_CI_HOME"]) / "logs"
        logs.mkdir(parents=True, exist_ok=True)
        log = logs / f"20270115-080000-x1-{sha[:9]}.log"
        log.write_text("gate log")
        record = RunRecord(sha, "next", tested_sha=sha, state="success")
        record.gates = dict.fromkeys(ALL_GATES, "passed")
        checks.setdefault(
            "STATUS_DESCRIPTION",
            description("success", list(record.gates), record=record.save(log)),
        )
        return subprocess.run(
            ["bash", str(SCRIPTS / "promote.sh"), *args],
            cwd=self.repo,
            env={**self.env, **checks},
            input=answer,
            capture_output=True,
            text=True,
        )

    def push_main_only_commit(self) -> str:
        """A fix pushed straight to main, then next moves on without it."""
        self.git("checkout", "-q", "-b", "hotfix", "origin/main")
        self.commit("D2: fix a crash on main", "frigate/video.py", "fix\n")
        self.git("push", "-q", "origin", "hotfix:main")
        self.git("checkout", "-q", "next")
        self.commit("UI3: a new feature", "web/src/feature.tsx", "feature\n")
        self.git("push", "-q", "origin", "next")
        return self.remote("main")

    def new_next_commit(self) -> str:
        self.commit("UI3: a new feature", "web/src/feature.tsx", "feature\n")
        self.git("push", "-q", "origin", "next")
        return self.remote("main")

    def test_refuses_when_checks_have_not_passed(self) -> None:
        main = self.new_next_commit()

        for status in ("pending", "failure", "none"):
            result = self.promote("--yes", STATUS=status)

            self.assertEqual(result.returncode, 1, result.stderr)
            self.assertIn(f"is {status}", result.stderr)
            self.assertIn("local_ci.py ref next", result.stderr)
            self.assertEqual(self.remote("main"), main)

    def test_a_green_status_posted_by_hand_is_refused(self) -> None:
        main = self.new_next_commit()

        # Anything holding the owner's token can post this; no run backs it.
        result = self.promote(
            "--yes", STATUS_DESCRIPTION="Local CI: 17 gates passed (Sonar not run)"
        )

        self.assertEqual(result.returncode, 1, result.stderr)
        self.assertIn("names no run record", result.stderr)
        self.assertIn("local_ci.py ref next", result.stderr)
        self.assertEqual(self.remote("main"), main)

    def test_a_passed_check_run_from_github_actions_is_enough(self) -> None:
        self.new_next_commit()

        result = self.promote("--yes", STATUS="none", CHECK_RUN="completed/success")

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.remote("main"), self.remote("next"))
        # Only the Actions app can create that check run, and every query is
        # a read.
        calls = Path(self.env["GH_LOG"]).read_text()
        self.assertIn('select(.app.slug == "github-actions")', calls)
        self.assertNotIn("POST", calls)

    def test_a_verified_local_run_is_enough(self) -> None:
        self.new_next_commit()

        result = self.promote("--yes")

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("matches run record", result.stdout)
        self.assertEqual(self.remote("main"), self.remote("next"))

    def test_refuses_a_checkout_whose_scripts_are_behind_next(self) -> None:
        self.commit("I9: check something new", "fork/scripts/check.py", "new\n")
        self.git("push", "-q", "origin", "next")
        main = self.remote("main")
        # This checkout stays at the commit before, without the new script.
        self.git("reset", "-q", "--hard", "HEAD~1")

        result = self.promote("--yes")

        self.assertEqual(result.returncode, 1, result.stderr)
        self.assertIn("differs from origin/next", result.stderr)
        self.assertIn("  fork/scripts/check.py", result.stderr)
        self.assertIn("git switch --detach origin/next", result.stderr)
        self.assertEqual(self.remote("main"), main)
        # It stops before asking GitHub anything.
        self.assertFalse(Path(self.env["GH_LOG"]).exists())

    def test_refuses_local_edits_to_the_scripts(self) -> None:
        self.commit("I9: check something new", "fork/scripts/check.py", "new\n")
        self.git("push", "-q", "origin", "next")
        main = self.remote("main")
        (self.repo / "fork" / "scripts" / "check.py").write_text("edited\n")

        result = self.promote("--yes")

        self.assertEqual(result.returncode, 1, result.stderr)
        self.assertIn("  fork/scripts/check.py", result.stderr)
        self.assertEqual(self.remote("main"), main)

    def test_a_checkout_at_next_with_scripts_promotes(self) -> None:
        self.commit("I9: check something new", "fork/scripts/check.py", "new\n")
        self.git("push", "-q", "origin", "next")

        result = self.promote("--yes")

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.remote("main"), self.remote("next"))

    def test_refuses_a_commit_pushed_to_main_only(self) -> None:
        main = self.push_main_only_commit()

        result = self.promote("--yes")

        self.assertEqual(result.returncode, 1, result.stderr)
        self.assertIn("D2: fix a crash on main", result.stderr)
        self.assertIn("--drop-main-commits", result.stderr)
        self.assertEqual(self.remote("main"), main)

    def test_a_commit_rebased_with_conflict_edits_is_on_next(self) -> None:
        promoted = self.git("rev-parse", "next").strip()
        # Upstream moves, and next is rebased onto it with the feature edited
        # to resolve a conflict: same author, date and subject, new patch.
        self.git("checkout", "-q", "dev")
        self.commit("upstream: moves", "web/src/wall.tsx", "upstream wall\n")
        self.git("checkout", "-q", "-B", "next", "dev")
        self.commit("UI1: add a camera wall", "web/src/wall.tsx", "merged wall\n")
        self.git("push", "-q", "origin", "dev", "+next")
        cherry = self.git("cherry", "next", promoted)
        self.assertTrue(cherry.startswith("+ "), cherry)

        result = self.promote("--yes")

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.remote("main"), self.remote("next"))

    def test_drop_flag_lists_the_commits_and_needs_confirmation(self) -> None:
        main = self.push_main_only_commit()

        declined = self.promote("--yes", "--drop-main-commits", answer="y\n")

        self.assertEqual(declined.returncode, 1, declined.stderr)
        self.assertIn("D2: fix a crash on main", declined.stderr)
        self.assertIn("Not promoted.", declined.stderr)
        self.assertEqual(self.remote("main"), main)

        dropped = self.promote("--yes", "--drop-main-commits", answer="drop\n")

        self.assertEqual(dropped.returncode, 0, dropped.stderr)
        self.assertEqual(self.remote("main"), self.remote("next"))


if __name__ == "__main__":
    unittest.main()
