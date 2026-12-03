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
            runner.prepare = MagicMock(return_value=True)
            runner.changes = MagicMock(return_value={"android_device": True})
            runner.run_jobs = MagicMock(return_value=True)
            runner.device_tests = MagicMock(return_value=None)
            runner.post = MagicMock()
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
    def test_counts_the_android_job_and_names_no_machine(self):
        text = local_ci.description("success", ["gitleaks", "scripts", "android"])
        self.assertEqual(text, "Local CI: 3 jobs passed (Sonar not run)")
        self.assertLessEqual(len(text), local_ci.DESCRIPTION_MAX)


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
echo python >> python-runs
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
                result = subprocess.run(
                    ["bash", str(SCRIPTS / "check.sh"), "--gates", gates],
                    cwd=root,
                    env={
                        **os.environ,
                        "PATH": str(root / "bin") + os.pathsep + os.environ["PATH"],
                        "FORK_BASE": "HEAD",
                        "FORK_DOCKER_LOCK": str(root / "lock"),
                        "TEST_PY_RC": rc,
                    },
                    capture_output=True,
                    text=True,
                )
                self.assertEqual(
                    result.returncode, int(rc), result.stdout + result.stderr
                )
                self.assertGreater(json.loads((root / "holder").read_text())["pid"], 0)
                self.assertFalse((root / "lock").exists())
            self.assertEqual(
                (root / "web-runs").read_text().splitlines(), ["run --coverage"] * 2
            )
            self.assertEqual(
                (root / "python-runs").read_text().splitlines(), ["python"] * 2
            )

    def android_check(self, root: Path, *args: str, change: str = "") -> str:
        """Runs check.sh in a repository whose Android check records its lock.

        The stub check fails, so the run must still give the lock back.
        `change` names an untracked file, which --fast counts as changed.
        """
        git = ["git", "-c", "user.name=test", "-c", "user.email=test@example.com"]
        subprocess.run([*git, "init", "-q", str(root)], check=True)
        for name, content in {
            "fork/scripts/e2e-port.py": "print(4190)",
            "fork/scripts/targets.sh": "#!/bin/sh\necho frigate",
            "fork/scripts/ci-changes.sh": (SCRIPTS / "ci-changes.sh").read_text(),
            "docker/main/requirements-dev.txt": "ruff==1",
            "bin/gitleaks": "#!/bin/sh\nexit 0",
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
                **os.environ,
                "PATH": str(root / "bin") + os.pathsep + os.environ["PATH"],
                "FORK_BASE": "HEAD",
                "FORK_ANDROID_LOCK": str(root / "lock"),
            },
        )
        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertFalse((root / "lock").exists())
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


if __name__ == "__main__":
    unittest.main()
