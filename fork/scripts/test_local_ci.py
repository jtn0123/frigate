"""The local CI runner picks CI's jobs, trusts only this repository and reports once."""

import hashlib
import importlib.util
import json
import os
import socket
import subprocess
import sys
import tempfile
import time
import unittest
from pathlib import Path
from unittest.mock import MagicMock, patch

import ci_lock

SCRIPTS = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location("local_ci", SCRIPTS / "local_ci.py")
assert spec and spec.loader
local_ci = importlib.util.module_from_spec(spec)
sys.modules["local_ci"] = local_ci
spec.loader.exec_module(local_ci)

DEVICE_FIXTURES = SCRIPTS / "fixtures/android-device"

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
        self.assertEqual(coverage, ["gitleaks", "vitest", "python", "coverage"])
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

    def test_android_areas_select_the_full_gate(self):
        for area in ("android", "android_device"):
            self.assertEqual(
                local_ci.gates_for({area: True}, False), ["gitleaks", "android"]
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


class TestDevice(unittest.TestCase):
    def attempt(
        self, listing, explicit=False, results=(0, 0), reports=("pass", "pass")
    ):
        runner = object.__new__(local_ci.Runner)
        runner.device = explicit
        with tempfile.TemporaryDirectory() as temp:
            runner.worktree = Path(temp)
            lock = Path(temp) / "lock"
            log = Path(temp) / "log"
            outputs = (
                runner.worktree
                / "fork/android/app/build/outputs/androidTest-results/connected"
            )
            calls = iter(zip(("debug", "minified"), results, reports))

            def gradle(*args, **kwargs):
                variant, code, report = next(calls)
                if report:
                    folder = outputs / variant
                    folder.mkdir(parents=True, exist_ok=True)
                    (folder / "TEST-device.xml").write_bytes(
                        (DEVICE_FIXTURES / f"{report}.xml").read_bytes()
                    )
                return code

            for variant in ("debug", "minified"):
                folder = outputs / variant
                folder.mkdir(parents=True)
                (folder / "TEST-old.xml").write_bytes(
                    (DEVICE_FIXTURES / "pass.xml").read_bytes()
                )
            runner.logged = MagicMock(side_effect=gradle)
            with (
                patch.object(local_ci, "ANDROID_LOCK", lock),
                patch.object(local_ci, "run", return_value=listing) as run,
            ):
                result = runner.device_tests(log)
            self.log = log.read_text() if log.exists() else ""
            self.assertFalse(lock.exists())
            self.assertEqual(run.call_args.args[0][-1], "devices")
        return result, runner.logged

    def test_reports_reject_false_success_for_either_variant(self):
        for reports, reason in (
            ((None, "pass"), "missing"),
            (("pass", "crash"), "Process crashed"),
            (("failure", "pass"), "Expected the camera list"),
            (("pass", "empty"), "zero tests"),
        ):
            with self.subTest(reports=reports):
                ok, _ = self.attempt("emulator-2 device", reports=reports)
                self.assertFalse(ok)
                self.assertIn(reason, self.log)

    def test_start_time_comes_from_the_report_folder_clock(self):
        # Linux stamps files from a coarse clock that can trail time.time_ns(),
        # so a system clock ahead of the file stamps must not make fresh
        # reports look stale.
        with patch.object(local_ci.time, "time_ns", return_value=2**62):
            ok, _ = self.attempt("emulator-2 device")
        self.assertTrue(ok)

    def test_file_clock_leaves_no_marker_and_precedes_new_reports(self):
        with tempfile.TemporaryDirectory() as temp:
            folder = Path(temp) / "reports"
            stamp = local_ci.file_clock_ns(folder)
            report = folder / "TEST-a.xml"
            report.write_text("<testsuite/>")
            self.assertGreaterEqual(report.stat().st_mtime_ns, stamp)
            self.assertEqual([p.name for p in folder.iterdir()], ["TEST-a.xml"])

    def test_reports_reject_stale_or_invalid_xml_among_fresh_results(self):
        with tempfile.TemporaryDirectory() as temp:
            folder = Path(temp)
            started = 2_000_000_000  # Between the stale and fresh file timestamps.
            passed = (DEVICE_FIXTURES / "pass.xml").read_bytes()
            (folder / "TEST-a.xml").write_bytes(passed)
            other = folder / "TEST-b.xml"
            other.write_bytes(passed)
            os.utime(other, (1, 1))
            self.assertIn("stale", local_ci.device_result_error(folder, started))
            for xml, reason in (
                ("<testsuites", "invalid"),
                ("<!DOCTYPE testsuite><testsuite/>", "DOCTYPE"),
                ('<testsuite tests="0"><testcase/></testsuite>', "zero tests"),
                (
                    '<testsuite tests="1"><testcase><skipped/></testcase></testsuite>',
                    "zero tests",
                ),
                ('<testsuite errors="1"><testcase/></testsuite>', "errors"),
                (
                    '<testsuite><testcase><error message="bad setup"/></testcase></testsuite>',
                    "bad setup",
                ),
                (
                    '<testsuite><testcase name="testRunFailed"/></testsuite>',
                    "testRunFailed",
                ),
            ):
                with self.subTest(xml=xml):
                    other.write_text(xml)
                    self.assertIn(reason, local_ci.device_result_error(folder, started))

    def test_automatic_runs_debug_then_minified_on_same_emulator(self):
        ok, logged = self.attempt("phone device\nemulator-1 offline\nemulator-2 device")
        self.assertTrue(ok)
        self.assertEqual(
            [c.args[0][1:] for c in logged.call_args_list],
            [
                [":app:connectedDebugAndroidTest"],
                [
                    "-Pfrigate.testBuildType=minified",
                    ":app:connectedMinifiedAndroidTest",
                ],
            ],
        )
        for call in logged.call_args_list:
            self.assertEqual(call.kwargs["env"]["ANDROID_SERIAL"], "emulator-2")

    def test_phone_requires_explicit_request_and_failure_counts(self):
        ok, logged = self.attempt("phone device")
        self.assertIsNone(ok)
        logged.assert_not_called()
        ok, logged = self.attempt("phone device", explicit=True, results=(0, 1))
        self.assertFalse(ok)
        self.assertEqual(logged.call_args.kwargs["env"]["ANDROID_SERIAL"], "phone")

    def test_missing_emulator_is_reported_in_final_status(self):
        with tempfile.TemporaryDirectory() as directory:
            runner = object.__new__(local_ci.Runner)
            runner.home = Path(directory)
            runner.device = False
            runner.worktree = Path(directory)
            runner.prepare = MagicMock(return_value=True)
            runner.changes = MagicMock(return_value={"android_device": True})
            runner.run_jobs = MagicMock(return_value=True)
            runner.device_tests = MagicMock(return_value=None)
            runner.post = MagicMock()
            with patch.object(local_ci, "run", return_value="abc"):
                self.assertTrue(
                    runner.test_locked(local_ci.Target("pr", "abc", "next", False))
                )
            self.assertIn("device tests not run", runner.post.call_args.args[2])
            self.assertEqual(runner.post.call_args.args[1], "success")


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
    def test_success_names_the_gate_count_and_the_record(self):
        text = local_ci.description(
            "success", ["gitleaks", "scripts", "android"], record="3f9a1c0b7e42"
        )
        self.assertEqual(
            text, "Local CI: 3 gates passed (Sonar not run), record 3f9a1c0b7e42"
        )

    def test_the_longest_status_fits_and_names_no_machine_or_path(self):
        record = "f" * local_ci.DIGEST_LEN
        for state in ("pending", "success", "failure"):
            text = local_ci.description(
                state,
                list(local_ci.ALL_GATES),
                True,
                "" if state == "pending" else record,
            )
            with self.subTest(state=state):
                self.assertLessEqual(len(text), local_ci.DESCRIPTION_MAX)
                self.assertTrue(text.endswith("device tests not run"), text)
                # A container's home can be "/", which has no name.
                private = ("/", socket.gethostname(), Path.home().name)
                for name in filter(None, private):
                    self.assertNotIn(name, text)
        self.assertIn(f"record {record}", text)


SHA = "a" * 40


class RecordCase(unittest.TestCase):
    """A finished ref run's log and record, and gh returning its status."""

    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.logs = Path(temp.name) / "logs"
        self.logs.mkdir()
        self.log = self.logs / f"20270115-080000-x1-{SHA[:9]}.log"
        self.log.write_bytes(b"$ bash check.sh --gates gitleaks\n\xff\n")
        self.record = local_ci.RunRecord(
            SHA, "next", tested_sha=SHA, state="success", device_tests="no_device"
        )
        self.record.gates = dict.fromkeys(local_ci.ALL_GATES, "passed")
        self.gh = self.enterContext(patch.object(local_ci, "run"))

    def publish(self, **status):
        """Saves the record and has gh report the status local CI posts for it."""
        digest = self.record.save(self.log)
        no_device = self.record.device_tests == "no_device"
        self.status = local_ci.description(
            "success", list(self.record.gates), no_device, digest
        )
        self.gh.return_value = json.dumps(
            {"state": "success", "description": self.status, **status}
        )
        return digest

    def verify(self, full=False):
        return local_ci.verify("owner/repo", SHA, full, self.logs)

    def refused(self, reason, full=False):
        with self.assertRaisesRegex(local_ci.Refused, reason):
            self.verify(full)


class TestRunRecord(RecordCase):
    def test_the_record_holds_the_run_beside_its_log(self):
        digest = self.publish()
        payload = self.log.with_suffix(".json").read_bytes()
        record = json.loads(payload)
        self.assertEqual(hashlib.sha256(payload).hexdigest()[:12], digest)
        self.assertEqual(
            record["log_sha256"], hashlib.sha256(self.log.read_bytes()).hexdigest()
        )
        self.assertEqual(
            (record["sha"], record["tested_sha"], record["base_sha"]), (SHA, SHA, None)
        )
        self.assertEqual(record["gates"], dict.fromkeys(local_ci.ALL_GATES, "passed"))
        self.assertTrue(record["android_ran"])
        self.assertEqual(record["device_tests"], "no_device")
        self.assertLessEqual(record["started"], record["ended"])
        self.assertNotIn(str(self.logs), payload.decode())

    def test_verify_accepts_a_status_its_record_backs(self):
        digest = self.publish()
        summary = self.verify(full=True)
        self.assertIn(f"matches run record {digest}", summary)
        self.assertIn(f"{len(local_ci.ALL_GATES)} gates passed", summary)
        # Read only: one GET of the combined status, never a POST.
        cmd = self.gh.call_args.args[0]
        self.assertEqual(
            cmd[:3], ["gh", "api", f"repos/owner/repo/commits/{SHA}/status"]
        )
        self.assertNotIn("POST", cmd)

    def test_a_status_that_is_not_green_or_names_no_record_is_refused(self):
        self.publish(state="pending")
        self.refused("is pending, not success")
        self.gh.return_value = "{}"
        self.refused("is missing, not success")
        self.publish(description="Local CI: 17 gates passed (Sonar not run)")
        self.refused("names no run record")

    def test_a_missing_or_edited_record_is_refused(self):
        digest = self.publish()
        record = self.log.with_suffix(".json")
        record.write_bytes(record.read_bytes().replace(b'"failed"', b'"passed"') + b" ")
        self.refused(f"no run record {digest}")
        record.unlink()
        self.refused(f"no run record {digest}")

    def test_a_changed_or_missing_log_is_refused(self):
        self.publish()
        with self.log.open("ab") as log:
            log.write(b"one more line\n")
        self.refused("changed after the run")
        self.log.unlink()
        self.refused("is missing")

    def test_a_record_for_another_commit_is_refused(self):
        self.record.sha = "b" * 40
        self.publish()
        self.refused("it is for commit bbbb")

    def test_a_failed_gate_or_device_test_is_refused(self):
        for change, reason in (
            ({"gates": {"gitleaks": "passed", "android": "failed"}}, "pass: android"),
            ({"gates": {"gitleaks": "not_run"}}, "pass: gitleaks"),
            ({"gates": {}}, "lists no gates"),
            ({"device_tests": "failed"}, "device tests failed"),
            ({"state": "failure"}, "ended in failure"),
            ({"state": "error"}, "ended in error"),
        ):
            with self.subTest(change=change):
                for name, value in change.items():
                    setattr(self.record, name, value)
                self.publish()
                self.refused(reason)
                self.setUp()

    def test_a_hand_edited_gate_count_is_refused(self):
        self.publish()
        forged = self.status.replace(f"{len(local_ci.ALL_GATES)} gates", "99 gates")
        self.gh.return_value = json.dumps({"state": "success", "description": forged})
        self.refused("the status says")

    def test_promotion_needs_a_ref_run_of_every_gate(self):
        for change, reason in (
            ({"base_sha": "c" * 40}, "tested a merge"),
            ({"tested_sha": "d" * 40}, "tested a merge"),
            (
                {"gates": {"gitleaks": "passed", "android": "passed"}},
                "did not run: lint",
            ),
        ):
            with self.subTest(change=change):
                for name, value in change.items():
                    setattr(self.record, name, value)
                self.publish()
                self.verify(full=False)
                self.refused(reason, full=True)
                self.setUp()

    def test_the_command_reports_without_raising(self):
        self.publish()
        with (
            patch.dict(os.environ, {"FORK_CI_HOME": str(self.logs.parent)}),
            patch("sys.stdout") as out,
        ):
            self.assertEqual(
                local_ci.main(["verify", "--full", "--repo", "owner/repo", SHA]), 0
            )
        self.assertIn("matches run record", str(out.write.call_args_list))
        self.log.unlink()
        with (
            patch.dict(os.environ, {"FORK_CI_HOME": str(self.logs.parent)}),
            patch("sys.stderr") as err,
        ):
            self.assertEqual(local_ci.main(["verify", "--repo", "owner/repo", SHA]), 1)
        self.assertIn("not verified", str(err.write.call_args_list))
        with patch("sys.stderr"):
            self.assertEqual(local_ci.main(["verify", "--repo", "o/r", "abc123"]), 1)


class TestRunExecution(unittest.TestCase):
    """test_locked with the worktree, check.sh and GitHub replaced."""

    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.home = Path(temp.name)
        runner = object.__new__(local_ci.Runner)
        runner.home = runner.worktree = runner.repo_root = self.home
        runner.device = False
        runner.fetch = MagicMock()
        runner.post = MagicMock()
        runner.python_env = MagicMock(return_value={})
        runner.install_web = MagicMock(return_value=0)
        runner.changes = MagicMock(return_value={})
        runner.device_tests = MagicMock(return_value=True)
        runner.locked = MagicMock(return_value=0)
        self.runner = runner
        self.checks = []

    def check_sh(self, results, failed_logs=()):
        """Stands in for check.sh: writes the gate report it is pointed at."""

        def logged(cmd, log, env):
            self.checks.append((cmd, env))
            report = Path(env["FORK_GATE_REPORT"])
            (report / "results").write_text(
                "".join(f"{gate}={rc}\n" for gate, rc in results.items())
            )
            for gate in failed_logs:
                (report / f"{gate}.log").write_text(f"full {gate} output\n")
            with log.open("a") as out:
                out.write("gate summary\n")
            return 1 if failed_logs else 0

        self.runner.logged = logged

    def run_target(self, target, git=lambda cmd, **kwargs: "c" * 40):
        merge = subprocess.CompletedProcess([], 0)
        with (
            patch.object(local_ci, "run", side_effect=git),
            patch.object(subprocess, "run", return_value=merge) as merged,
        ):
            ok = self.runner.test_locked(target)
        self.merged = merged
        records = list((self.home / "logs").glob("*.json"))
        self.assertEqual(len(records), 1)
        self.payload = records[0].read_bytes()
        self.log = records[0].with_suffix(".log")
        return ok, json.loads(self.payload)

    def test_a_failed_pull_request_keeps_its_gate_logs_and_records_the_merge(self):
        self.runner.changes.return_value = {"android_device": True}
        self.check_sh({"gitleaks": "0", "android": "1"}, failed_logs=["android"])
        target = local_ci.Target("#7", "a" * 40, "next", False)

        def git(cmd, **kwargs):
            if "merge-base" in cmd:
                return "b" * 40
            return "c" * 40 if cmd[-1] == "HEAD" else "d" * 40

        ok, record = self.run_target(target, git)
        self.assertFalse(ok)
        # The merge, the change areas and check.sh all use the pinned base.
        self.assertEqual(self.merged.call_args.args[0][-1], "d" * 40)
        self.runner.changes.assert_called_once_with("d" * 40)
        cmd, env = self.checks[0]
        self.assertEqual(cmd[-1], "gitleaks,android")
        self.assertEqual(env["FORK_BASE"], "d" * 40)
        self.assertEqual(record["sha"], "a" * 40)
        self.assertEqual(record["target"], "#7")
        self.assertEqual(
            (record["tested_sha"], record["base_sha"], record["merge_base"]),
            ("c" * 40, "d" * 40, "b" * 40),
        )
        self.assertEqual(record["gates"], {"gitleaks": "passed", "android": "failed"})
        self.assertEqual(record["device_tests"], "passed")
        self.assertEqual(record["state"], "failure")
        kept = record["failed_gate_logs"]["android"]
        self.assertEqual(kept, f"{self.log.stem}.gates/android.log")
        self.assertEqual((self.log.parent / kept).read_text(), "full android output\n")
        self.assertFalse((self.log.parent / kept).with_name("results").exists())
        posted = self.runner.post.call_args.args
        digest = hashlib.sha256(self.payload).hexdigest()[:12]
        self.assertEqual(posted[1], "failure")
        self.assertEqual(posted[2], f"Local CI: failed (2 gates run), record {digest}")

    def test_a_passing_run_posts_a_status_that_verifies(self):
        self.check_sh(dict.fromkeys(local_ci.ALL_GATES, "0"))
        target = local_ci.Target("next", "a" * 40, None, everything=True)
        ok, record = self.run_target(target, lambda cmd, **kwargs: "a" * 40)
        self.assertTrue(ok)
        self.assertNotIn("FORK_BASE", self.checks[0][1])
        self.assertEqual(record["failed_gate_logs"], {})
        self.assertEqual(record["device_tests"], "not_selected")
        self.assertFalse(self.log.with_suffix(".gates").exists())
        states = [call.args[1] for call in self.runner.post.call_args_list]
        self.assertEqual(states, ["pending", "success"])
        status = self.runner.post.call_args.args[2]
        self.assertNotIn("/", status)
        reply = json.dumps({"state": "success", "description": status})
        with patch.object(local_ci, "run", return_value=reply):
            local_ci.verify("o/r", "a" * 40, True, self.home / "logs")

    def test_a_gate_check_sh_never_reported_fails_the_run(self):
        self.check_sh({"gitleaks": "0"})
        self.runner.changes.return_value = {"python": True}
        ok, record = self.run_target(local_ci.Target("#8", "a" * 40, "next", False))
        self.assertFalse(ok)
        self.assertEqual(record["gates"]["gitleaks"], "passed")
        self.assertEqual(record["gates"]["ruff"], "not_run")
        self.assertEqual(self.runner.post.call_args.args[1], "failure")

    def test_a_merge_conflict_records_a_failure(self):
        self.runner.prepare = MagicMock(return_value=False)
        ok, record = self.run_target(local_ci.Target("#9", "a" * 40, "next", False))
        self.assertFalse(ok)
        self.assertEqual((record["state"], record["gates"]), ("failure", {}))
        self.assertIn("conflicts with next", self.log.read_text())
        self.assertEqual(
            self.runner.post.call_args.args[1:],
            ("failure", "Local CI: conflicts with next; merge it into the branch"),
        )

    def test_a_runner_error_still_records_the_run(self):
        self.runner.prepare = MagicMock(return_value=True)
        self.runner.run_gates = MagicMock(
            side_effect=subprocess.CalledProcessError(1, ["git"])
        )
        with self.assertRaises(subprocess.CalledProcessError):
            self.runner.test_locked(local_ci.Target("#10", "a" * 40, "next", False))
        (record,) = (self.home / "logs").glob("*.json")
        self.assertEqual(json.loads(record.read_bytes())["state"], "error")
        self.runner.post.assert_not_called()


class TestCheckGates(unittest.TestCase):
    def check(self, *args: str) -> subprocess.CompletedProcess[str]:
        with tempfile.TemporaryDirectory() as directory:
            subprocess.run(["git", "init", "-q", directory], check=True)
            return subprocess.run(
                ["bash", str(SCRIPTS / "check.sh"), *args],
                capture_output=True,
                text=True,
                cwd=directory,
            )

    def test_coverage_collects_both_suites_once_and_releases_the_docker_lock(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            subprocess.run(["git", "init", "-q", directory], check=True)
            subprocess.run(
                [
                    "git",
                    "-c",
                    "user.name=test",
                    "-c",
                    "user.email=test@example.com",
                    "commit",
                    "--allow-empty",
                    "-qm",
                    "base",
                ],
                check=True,
                cwd=root,
            )

            def fixture(name, content):
                path = root / name
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text(content)
                path.chmod(0o755)

            fixture("fork/scripts/e2e-port.py", "print(4190)")
            fixture("fork/scripts/targets.sh", "#!/bin/sh\necho frigate")
            fixture("docker/main/requirements-dev.txt", "ruff==1")
            fixture("bin/docker", '#!/bin/sh\ncat "$FORK_DOCKER_LOCK/owner" > holder')
            fixture("bin/make", "#!/bin/sh\nexit 0")
            fixture(
                "web/node_modules/.bin/vitest", '#!/bin/sh\necho "$*" >> ../web-runs'
            )
            fixture(
                "fork/scripts/py-checks.sh",
                """#!/bin/sh
echo "python ${FORK_GATE_REPORT:-unset}" >> python-runs
echo "py-checks exits ${TEST_PY_RC:-0}"
mkdir -p coverage-py web/coverage
echo '<coverage><class filename="a.py"/></coverage>' > "$COVERAGE_XML"
echo 'SF:web/b.ts' > web/coverage/lcov.info
exit "${TEST_PY_RC:-0}"
""",
            )
            fixture(
                "fork/scripts/sonar-coverage-check.py",
                "import os\nassert os.environ['BROWSER_COVERAGE'] == 'false'",
            )
            for gates, rc in [("coverage", "0"), ("python,coverage,vitest", "1")]:
                report = root / f"report-{rc}"
                report.mkdir()
                result = subprocess.run(
                    ["bash", str(SCRIPTS / "check.sh"), "--gates", gates],
                    cwd=root,
                    env={
                        **os.environ,
                        "PATH": str(root / "bin") + os.pathsep + os.environ["PATH"],
                        "FORK_BASE": "HEAD",
                        "FORK_DOCKER_LOCK": str(root / "lock"),
                        "TEST_PY_RC": rc,
                        "FORK_GATE_REPORT": str(report),
                    },
                    capture_output=True,
                    text=True,
                )
                self.assertEqual(
                    result.returncode, int(rc), result.stdout + result.stderr
                )
                # D89: every gate's exit code, and the full log of each one
                # that failed, kept after check.sh deletes its own.
                self.assertCountEqual(
                    (report / "results").read_text().splitlines(),
                    ["vitest=0", f"python={rc}", f"coverage={rc}"],
                )
                kept = sorted(path.name for path in report.glob("*.log"))
                self.assertEqual(
                    kept, [] if rc == "0" else ["coverage.log", "python.log"]
                )
                if rc == "1":
                    self.assertIn(
                        "py-checks exits 1", (report / "python.log").read_text()
                    )
                    self.assertIn(
                        f"last 40 lines of {report}/python.log", result.stdout
                    )
                self.assertGreater(json.loads((root / "holder").read_text())["pid"], 0)
                self.assertFalse((root / "lock").exists())
            self.assertEqual(
                (root / "web-runs").read_text().splitlines(), ["run --coverage"] * 2
            )
            # The gates' own commands never see the report directory.
            self.assertEqual(
                (root / "python-runs").read_text().splitlines(), ["python unset"] * 2
            )

    def android_check(self, root: Path, *args: str, change: str = "") -> str:
        """Runs check.sh in a repository whose Android check records its lock.

        The stub check fails, so the run must still give the lock back.
        `change` names an untracked file, which --fast counts as changed.
        The run gets locks of its own and a Docker that is not running: the
        scripts gate runs these tests holding the shared Docker lock, which
        a nested python gate would otherwise wait on forever.
        """
        git = ["git", "-c", "user.name=test", "-c", "user.email=test@example.com"]
        subprocess.run([*git, "init", "-q", str(root)], check=True)
        for name, content in {
            "fork/scripts/e2e-port.py": "print(4190)",
            "fork/scripts/targets.sh": "#!/bin/sh\necho frigate",
            "fork/scripts/ci-changes.sh": (SCRIPTS / "ci-changes.sh").read_text(),
            "docker/main/requirements-dev.txt": "ruff==1",
            "bin/gitleaks": "#!/bin/sh\nexit 0",
            "bin/docker": "#!/bin/sh\nexit 1",
            "fork/android/scripts/check.sh": """#!/bin/sh
test -z "$*" || exit 2
cat "$FORK_ANDROID_LOCK/owner" > android-ran
exit 1
""",
        }.items():
            path = root / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(content)
            path.chmod(0o755)
        subprocess.run([*git, "add", "."], cwd=root, check=True)
        subprocess.run([*git, "commit", "-qm", "base"], cwd=root, check=True)
        if change:
            (root / change).parent.mkdir(parents=True, exist_ok=True)
            (root / change).write_text("changed\n")
        result = subprocess.run(
            ["bash", str(SCRIPTS / "check.sh"), *args],
            cwd=root,
            capture_output=True,
            text=True,
            env={
                **{k: v for k, v in os.environ.items() if not k.startswith("FORK_")},
                "PATH": str(root / "bin") + os.pathsep + os.environ["PATH"],
                "FORK_BASE": "HEAD",
                "FORK_ANDROID_LOCK": str(root / "lock"),
                "FORK_DOCKER_LOCK": str(root / "docker-lock"),
            },
        )
        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertFalse((root / "lock").exists())
        self.assertFalse((root / "docker-lock").exists())
        return result.stdout

    def test_android_gate_runs_the_full_check_holding_the_android_lock(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            out = self.android_check(root, "--gates", "android")
            owner = json.loads((root / "android-ran").read_text())
            self.assertEqual(owner["purpose"], f"android gate {root.name}")
            self.assertIn("✗  android", out)

    def test_fast_check_runs_android_only_for_android_paths(self):
        for change, selected in (
            ("fork/android/app/src/main/java/App.kt", True),
            ("docs/static/frigate-api.yaml", True),
            ("fork/README.md", False),
        ):
            with self.subTest(change=change), tempfile.TemporaryDirectory() as tmp:
                out = self.android_check(Path(tmp), "--fast", change=change)
                self.assertEqual((Path(tmp) / "android-ran").exists(), selected)
                skipped = "android    not run: no Android changes"
                self.assertEqual(skipped in out, not selected, out)

    def test_an_unknown_gate_stops_before_anything_runs(self):
        result = self.check("--gates", "lint,bogus")
        self.assertEqual(result.returncode, 2)
        self.assertIn("unknown gate: bogus", result.stderr)

    def test_an_empty_gate_list_is_a_usage_error(self):
        result = self.check("--gates", "")
        self.assertEqual(result.returncode, 2)
        self.assertIn("usage", result.stderr)


class TestInstallWeb(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.worktree = self.root / "wt"
        self.web = self.worktree / "web"
        (self.web / "patches").mkdir(parents=True)
        (self.web / "package-lock.json").write_text('{"lockfileVersion": 3}\n')
        (self.web / "package.json").write_text(
            json.dumps({"scripts": {"postinstall": "patch-package"}})
        )
        (self.web / "patches" / "pkg+1.0.0.patch").write_text("diff a\n")
        self.log = self.root / "ci.log"
        runner = object.__new__(local_ci.Runner)
        runner.worktree = self.worktree
        runner.home = self.root / "home"
        runner.repo_root = self.root / "repo"
        self.runner = runner

    def test_installs_with_ignore_scripts_then_postinstall_and_caches(self):
        calls: list[tuple[list[str], Path | None]] = []

        def fake_logged(cmd, _log, cwd=None, **_kwargs):
            calls.append((list(cmd), cwd))
            return 0

        with patch.object(self.runner, "logged", side_effect=fake_logged):
            self.assertEqual(self.runner.install_web(self.log), 0)
            self.assertEqual(
                calls,
                [
                    (
                        ["npm", "ci", "--ignore-scripts", "--no-audit", "--no-fund"],
                        self.web,
                    ),
                    (["npm", "run", "-s", "--if-present", "postinstall"], self.web),
                ],
            )
            calls.clear()
            # Unchanged inputs reuse the existing node_modules stamp.
            self.assertEqual(self.runner.install_web(self.log), 0)
            self.assertEqual(calls, [])

    def test_patch_and_postinstall_changes_invalidate_install_stamp(self):
        with patch.object(self.runner, "logged", return_value=0) as logged:
            self.assertEqual(self.runner.install_web(self.log), 0)
            self.assertEqual(logged.call_count, 2)

            # Edit patch contents
            patch_file = self.web / "patches" / "pkg+1.0.0.patch"
            patch_file.write_text("diff b\n")
            self.assertEqual(self.runner.install_web(self.log), 0)
            self.assertEqual(logged.call_count, 4)

            # Rename patch file with identical contents
            renamed = self.web / "patches" / "pkg+1.0.1.patch"
            patch_file.rename(renamed)
            self.assertEqual(self.runner.install_web(self.log), 0)
            self.assertEqual(logged.call_count, 6)

            # Delete patch file
            renamed.unlink()
            self.assertEqual(self.runner.install_web(self.log), 0)
            self.assertEqual(logged.call_count, 8)

            # Change postinstall script in package.json
            (self.web / "package.json").write_text(
                json.dumps(
                    {"scripts": {"postinstall": "patch-package --error-on-fail"}}
                )
            )
            self.assertEqual(self.runner.install_web(self.log), 0)
            self.assertEqual(logged.call_count, 10)

    def test_npm_ci_failure_skips_postinstall_and_stamp(self):
        with patch.object(self.runner, "logged", return_value=1) as logged:
            self.assertEqual(self.runner.install_web(self.log), 1)
            self.assertEqual(logged.call_count, 1)
            self.assertEqual(
                logged.call_args.args[0],
                ["npm", "ci", "--ignore-scripts", "--no-audit", "--no-fund"],
            )
        self.assertFalse((self.web / "node_modules" / ".local-ci-lock").exists())

    def test_postinstall_failure_does_not_write_stamp(self):
        with patch.object(self.runner, "logged", side_effect=[0, 2]) as logged:
            self.assertEqual(self.runner.install_web(self.log), 2)
            self.assertEqual(logged.call_count, 2)
        self.assertFalse((self.web / "node_modules" / ".local-ci-lock").exists())

    def test_malformed_package_json_returns_nonzero_and_logs(self):
        (self.web / "package.json").write_text("{invalid json")
        self.assertEqual(self.runner.install_web(self.log), 1)
        self.assertIn("failed to hash web install inputs", self.log.read_text())

    def test_non_object_package_json_returns_nonzero_and_logs(self):
        for payload in ("[]", '"not-an-object"', "42", "null"):
            with self.subTest(payload=payload):
                self.log.unlink(missing_ok=True)
                (self.web / "package.json").write_text(payload)
                self.assertEqual(self.runner.install_web(self.log), 1)
                text = self.log.read_text()
                self.assertIn("failed to hash web install inputs", text)
                self.assertIn("JSON object", text)

    def test_wt_script_compares_patches_before_cloning_node_modules(self):
        wt = (SCRIPTS / "wt.sh").read_text()
        self.assertIn('diff -rq "$main/web/patches" "$dir/web/patches"', wt)
        self.assertIn("&& patches_match", wt)
        self.assertIn("npm ci --ignore-scripts --no-audit --no-fund", wt)
        self.assertIn("npm run -s --if-present postinstall", wt)


if __name__ == "__main__":
    unittest.main()
