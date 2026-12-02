"""The local CI runner picks CI's jobs, trusts only this repository and reports once."""

import importlib.util
import json
import os
import subprocess
import sys
import tempfile
import time
import unittest
from pathlib import Path
from unittest.mock import patch

import ci_lock

SCRIPTS = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location("local_ci", SCRIPTS / "local_ci.py")
assert spec and spec.loader
local_ci = importlib.util.module_from_spec(spec)
sys.modules["local_ci"] = local_ci
spec.loader.exec_module(local_ci)

NOW = 1_800_000_000.0  # 2027-01-15T08:00:00Z


def stamp(seconds_ago: float) -> str:
    import datetime

    moment = datetime.datetime.fromtimestamp(NOW - seconds_ago, datetime.UTC)
    return moment.strftime("%Y-%m-%dT%H:%M:%SZ")


class TestGates(unittest.TestCase):
    def test_every_change_gets_the_secrets_scan(self):
        self.assertEqual(local_ci.gates_for({}, everything=False), ["gitleaks"])

    def test_areas_map_to_ci_jobs(self):
        web = local_ci.gates_for({"web": True}, everything=False)
        self.assertEqual(
            web, ["gitleaks", "lint", "typecheck", "ratchet", "i18n", "build", "e2e"]
        )
        coverage = local_ci.gates_for({"coverage": True}, everything=False)
        self.assertEqual(coverage, ["gitleaks", "vitest", "python"])
        python = local_ci.gates_for({"python": True}, everything=False)
        self.assertEqual(python, ["gitleaks", "ruff", "mypy_fork", "scripts", "locks"])
        backend = local_ci.gates_for({"backend": True}, everything=False)
        self.assertEqual(backend, ["gitleaks", "runtime", "audio"])

    def test_a_push_runs_every_gate(self):
        self.assertEqual(
            local_ci.gates_for({"web": False}, everything=True),
            list(local_ci.ALL_GATES),
        )

    def test_every_gate_is_one_check_sh_knows(self):
        script = (SCRIPTS / "check.sh").read_text()
        for gate in local_ci.ALL_GATES:
            self.assertIn(f"gate_{gate}()", script, gate)

    def test_ci_changes_output_is_parsed(self):
        out = "web=true\npython=false\nbackend=true\ncoverage=true\nnoise\n"
        self.assertEqual(
            local_ci.parse_areas(out),
            {"web": True, "python": False, "backend": True, "coverage": True},
        )

    def test_android_job_follows_the_workflow_paths(self):
        self.assertTrue(local_ci.touches_android(["fork/android/app/build.gradle.kts"]))
        self.assertTrue(
            local_ci.touches_android([".github/workflows/fork-android.yml"])
        )
        self.assertFalse(
            local_ci.touches_android([".github/workflows/fork-android-device.yml"])
        )
        self.assertFalse(
            local_ci.touches_android(["web/src/App.tsx", "fork/ledger/X1.md"])
        )


class TestLocks(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.lock = Path(temp.name) / "run.lock"

    def test_dead_owner_recovered_and_released(self):
        ci_lock.take(self.lock, "old")
        with patch.object(ci_lock.os, "kill", side_effect=ProcessLookupError):
            ci_lock.take(self.lock, "new")
        owner = json.loads((self.lock / "owner").read_text())
        self.assertEqual((owner["pid"], owner["purpose"]), (os.getpid(), "new"))
        ci_lock.release(self.lock)
        self.assertFalse(self.lock.exists())

    def test_live_and_recent_anonymous_locks_wait_and_report(self):
        for owned in [True, False]:
            if owned:
                ci_lock.take(self.lock, "holder")
            else:
                self.lock.mkdir()
            with (
                patch.object(ci_lock.time, "sleep", side_effect=InterruptedError),
                patch("builtins.print") as notice,
                self.assertRaises(InterruptedError),
            ):
                ci_lock.take(self.lock, "waiter")
            self.assertIn("holder" if owned else "unrecorded", notice.call_args.args[0])
            if owned:
                ci_lock.release(self.lock)
            else:
                self.lock.rmdir()

    def test_bare_directory_only_reclaimed_after_six_hours(self):
        self.lock.mkdir()
        old = time.time() - 21601
        os.utime(self.lock, (old, old))
        ci_lock.take(self.lock, "new")
        ci_lock.release(self.lock)

    def test_shell_holder_records_parent_and_releases_after_failure(self):
        helper = str(SCRIPTS / "ci_lock.py")
        result = subprocess.run(
            [
                "bash",
                "-c",
                """python3 "$1" take "$2" gate && trap 'python3 "$1" release "$2"' EXIT; cat "$2/owner"; exit 3""",
                "test",
                helper,
                self.lock,
            ],
            capture_output=True,
        )
        self.assertEqual(result.returncode, 3)
        self.assertEqual(json.loads(result.stdout)["purpose"], "gate")
        self.assertFalse(self.lock.exists())


class TestTrust(unittest.TestCase):
    def pr(self, **fields):
        base = {
            "number": 7,
            "isCrossRepository": False,
            "headRepositoryOwner": {"login": "owner"},
            "baseRefName": "next",
        }
        base.update(fields)
        return base

    def test_this_repositorys_branches_run(self):
        local_ci.check_trusted(self.pr(), "owner")
        local_ci.check_trusted(self.pr(baseRefName="main"), "owner")

    def test_pull_requests_from_other_forks_are_refused(self):
        with self.assertRaises(local_ci.Refused):
            local_ci.check_trusted(self.pr(isCrossRepository=True), "owner")
        with self.assertRaises(local_ci.Refused):
            local_ci.check_trusted(
                self.pr(headRepositoryOwner={"login": "someone"}), "owner"
            )

    def test_only_next_and_main_are_tested(self):
        with self.assertRaises(local_ci.Refused):
            local_ci.check_trusted(self.pr(baseRefName="dev"), "owner")


class TestNeedsRun(unittest.TestCase):
    def test_a_commit_without_the_status_runs(self):
        self.assertTrue(local_ci.needs_run([], NOW))
        other = [{"context": "SonarCloud", "state": "success", "updated_at": stamp(5)}]
        self.assertTrue(local_ci.needs_run(other, NOW))

    def test_a_settled_result_is_not_run_again(self):
        for state in ("success", "failure", "error"):
            statuses = [
                {"context": "Checks passed", "state": state, "updated_at": stamp(9)}
            ]
            self.assertFalse(local_ci.needs_run(statuses, NOW), state)

    def test_only_the_newest_status_counts(self):
        statuses = [
            {"context": "Checks passed", "state": "pending", "updated_at": stamp(60)},
            {"context": "Checks passed", "state": "failure", "updated_at": stamp(600)},
        ]
        self.assertFalse(local_ci.needs_run(statuses, NOW))

    def test_a_pending_run_that_died_is_run_again(self):
        stale = local_ci.STALE_PENDING_S + 60
        statuses = [
            {"context": "Checks passed", "state": "pending", "updated_at": stamp(stale)}
        ]
        self.assertTrue(local_ci.needs_run(statuses, NOW))


class TestDescription(unittest.TestCase):
    def test_counts_the_android_job_and_names_no_machine(self):
        text = local_ci.description("success", ["gitleaks", "scripts"], android=True)
        self.assertEqual(text, "Local CI: 3 jobs passed (Sonar not run)")
        self.assertLessEqual(len(text), local_ci.DESCRIPTION_MAX)


class TestCheckGates(unittest.TestCase):
    def check(self, *args: str) -> subprocess.CompletedProcess[str]:
        return subprocess.run(
            ["bash", str(SCRIPTS / "check.sh"), *args],
            capture_output=True,
            text=True,
            cwd=SCRIPTS,
        )

    def test_an_unknown_gate_stops_before_anything_runs(self):
        result = self.check("--gates", "lint,bogus")
        self.assertEqual(result.returncode, 2)
        self.assertIn("unknown gate: bogus", result.stderr)

    def test_an_empty_gate_list_is_a_usage_error(self):
        result = self.check("--gates", "")
        self.assertEqual(result.returncode, 2)
        self.assertIn("usage", result.stderr)


if __name__ == "__main__":
    unittest.main()
