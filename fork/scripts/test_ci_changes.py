"""ci-changes.sh must run the suites for every file a gate depends on."""

import os
import re
import subprocess
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).with_name("ci-changes.sh")


def jobs_for(*changed: str, event: dict[str, str] | None = None) -> dict[str, str]:
    """Return the script's outputs for a commit that changes these files.

    `event` sets GITHUB_EVENT_NAME and GITHUB_REF; without it the run looks
    like a pull request, which keeps the path filter.
    """
    with tempfile.TemporaryDirectory() as directory:
        repo = Path(directory)

        def git(*args: str) -> str:
            result = subprocess.run(
                ["git", "-c", "user.name=t", "-c", "user.email=t@example.com", *args],
                cwd=repo,
                check=True,
                capture_output=True,
                text=True,
            )
            return result.stdout.strip()

        git("init", "-q")
        (repo / "README.md").write_text("base\n")
        git("add", ".")
        git("commit", "-q", "-m", "base")
        base = git("rev-parse", "HEAD")
        for name in changed:
            path = repo / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text("changed\n")
        git("add", ".")
        git("commit", "-q", "-m", "change")
        env = {
            key: value
            for key, value in os.environ.items()
            if not key.startswith("GITHUB_")
        }
        env.update(event or {})
        result = subprocess.run(
            ["bash", str(SCRIPT), base],
            cwd=repo,
            check=True,
            capture_output=True,
            text=True,
            env=env,
        )
    return dict(line.split("=", 1) for line in result.stdout.split())


def outputs(
    web: bool,
    python: bool,
    backend: bool,
    coverage: bool,
    android: bool = False,
    android_device: bool = False,
) -> dict[str, str]:
    """The area outputs as the script writes them."""
    flags = {
        "web": web,
        "python": python,
        "backend": backend,
        "coverage": coverage,
        "android": android,
        "android_device": android_device,
    }
    return {name: str(value).lower() for name, value in flags.items()}


EVERYTHING = outputs(web=True, python=True, backend=True, coverage=True)
PUSH_TO_NEXT = {"GITHUB_EVENT_NAME": "push", "GITHUB_REF": "refs/heads/next"}


def check_pattern(name: str) -> str:
    """Return a path pattern check.sh assigns to `name`."""
    check = SCRIPT.with_name("check.sh").read_text()
    return re.search(rf"^{name}='([^']+)'$", check, re.MULTILINE).group(1)


def matches(path: str, pattern: str) -> bool:
    """Whether the extended regex `pattern` selects `path`, as touches does."""
    selected = subprocess.run(
        ["bash", "-c", '[[ "$1" =~ $2 ]]', "selector", path, pattern], check=False
    )
    return selected.returncode == 0


class TestCiChanges(unittest.TestCase):
    def test_fast_gate_includes_runtime_scripts_and_benchmarks(self):
        check = SCRIPT.with_name("check.sh").read_text()
        pattern = re.search(r"^py_gates='([^']+)'$", check, re.MULTILINE).group(1)
        for path in (
            "fork/scripts/runtime_lock.py",
            "fork/scripts/test_runtime_lock.py",
            "fork/benchmarks/review_summary.py",
        ):
            with self.subTest(path=path):
                selected = subprocess.run(
                    ["bash", "-c", '[[ "$1" =~ $2 ]]', "selector", path, pattern],
                    check=False,
                )
                self.assertEqual(selected.returncode, 0)
                self.assertEqual(jobs_for(path)["python"], "true")

    def test_benchmark_changes_run_python(self):
        self.assertEqual(
            jobs_for("fork/benchmarks/review_summary.py"),
            outputs(web=False, python=True, backend=True, coverage=True),
        )

    def test_a_generated_document_runs_the_check_that_compares_it(self):
        path = "docs/static/frigate-analytics-schema.json"
        self.assertEqual(
            jobs_for(path),
            outputs(web=False, python=True, backend=True, coverage=True),
        )

    def test_docs_only_skips_every_suite_and_sonar(self):
        for path in (
            "CONTRIBUTING.md",
            "SECURITY.md",
            "docs/static/img/branding/frigate.png",
        ):
            with self.subTest(path=path):
                self.assertEqual(
                    jobs_for(path),
                    outputs(web=False, python=False, backend=False, coverage=False),
                )

    def test_grade_report_guarded_docs_run_the_light_python_job(self):
        # H17: test_grade_report_links.py checks these docs and archived reports,
        # so edits must trigger the light python job (without Docker builds) and
        # gate_scripts in make check-fast.
        gate = check_pattern("scripts_gates")
        for path, android in (
            ("AGENTS.md", False),
            ("README.md", False),
            ("FORK.md", False),
            ("fork/README.md", False),
            ("fork/PLAN.md", False),
            ("fork/archive/GRADE-REPORT-2026-09-18.md", False),
            ("fork/android/README.md", True),
            ("docs/docs/index.md", False),
        ):
            with self.subTest(path=path):
                self.assertEqual(
                    jobs_for(path),
                    outputs(
                        web=False,
                        python=True,
                        backend=False,
                        coverage=False,
                        android=android,
                    ),
                )
                self.assertTrue(matches(path, gate))

    def test_android_only_skips_the_backend_suite_and_sonar(self):
        # I69: PR #191 waited 18 minutes for "Checks passed" on python_tests,
        # which nothing in it could break; Sonar excludes fork/android/**.
        self.assertEqual(
            jobs_for(
                "fork/android/app/build.gradle.kts",
                "fork/android/app/src/main/res/values/strings.xml",
                "fork/android/README.md",
                "fork/ledger/AN10.md",
            ),
            outputs(
                web=False,
                python=True,
                backend=False,
                coverage=False,
                android=True,
                android_device=True,
            ),
        )
        # Without a ledger row nothing in this workflow covers it; Fork -
        # Android does.
        self.assertEqual(
            jobs_for("fork/android/app/src/main/java/com/jtn/frigateviewer/App.kt"),
            outputs(
                web=False, python=False, backend=False, coverage=False, android=True
            ),
        )

    def test_android_and_device_paths(self):
        # I168: the rules local_ci.py's ANDROID_RE and ANDROID_DEVICE_RE held,
        # now in this one place. Device paths always run the Android gate too,
        # and check.sh holds the gate, so it runs it (I37).
        for path, android, device in (
            ("fork/android/app/proguard-rules.pro", True, True),
            ("fork/android/app/build.gradle.kts", True, True),
            ("fork/android/gradle/libs.versions.toml", True, True),
            ("fork/android/app/src/androidTest/java/Test.kt", True, True),
            ("fork/android/app/src/test/Test.kt", True, False),
            ("fork/android/README.md", True, False),
            ("docs/static/frigate-api.yaml", True, False),
            (".github/workflows/fork-android.yml", True, False),
            (".github/workflows/fork-android-device.yml", True, True),
            ("fork/scripts/check.sh", True, False),
            ("fork/scripts/promote.sh", False, False),
            ("web/src/App.tsx", False, False),
            ("fork/ledger/X1.md", False, False),
        ):
            with self.subTest(path=path):
                result = jobs_for(path)
                self.assertEqual(result["android"], str(android).lower())
                self.assertEqual(result["android_device"], str(device).lower())

    def test_files_on_stdin_select_what_a_commit_of_them_would(self):
        # check.sh --fast passes its changed files, uncommitted ones included.
        env = {k: v for k, v in os.environ.items() if not k.startswith("GITHUB_")}
        for changed in (
            ("fork/android/app/src/main/java/App.kt",),
            ("fork/android/app/build.gradle.kts", "fork/ledger/AN10.md"),
            ("web/src/App.tsx", "fork/PLAN.md"),
            ("fork/scripts/ledger.py",),
            ("fork/PLAN.md",),
        ):
            with self.subTest(changed=changed), tempfile.TemporaryDirectory() as tmp:
                result = subprocess.run(
                    ["bash", str(SCRIPT), "--files"],
                    input="\n".join(changed) + "\n",
                    cwd=tmp,
                    check=True,
                    capture_output=True,
                    text=True,
                    env=env,
                )
                stdin = dict(line.split("=", 1) for line in result.stdout.split())
                self.assertEqual(stdin, jobs_for(*changed))

    def test_an_npm_lock_runs_the_lock_audit(self):
        # F29: the locks gate in the light Python job audits these locks.
        self.assertEqual(
            jobs_for("package-lock.json"),
            outputs(web=False, python=True, backend=False, coverage=True),
        )
        self.assertEqual(
            jobs_for("web/package-lock.json"),
            outputs(web=True, python=True, backend=False, coverage=True),
        )

    def test_android_verification_metadata_runs_the_lock_audit(self):
        # F33: the locks gate audits fork/android/gradle/verification-metadata.xml
        # with osv-scanner, alongside the Android gate.
        self.assertEqual(
            jobs_for("fork/android/gradle/verification-metadata.xml"),
            outputs(
                web=False,
                python=True,
                backend=False,
                coverage=False,
                android=True,
            ),
        )

    def test_a_ledger_row_runs_only_the_light_python_job(self):
        # I69: test_ledger.py runs in Python - Lint with the whole checkout;
        # the backend image adds nothing a row can break.
        for path in ("fork/ledger/B10.md", "FORK.md"):
            with self.subTest(path=path):
                self.assertEqual(
                    jobs_for(path),
                    outputs(web=False, python=True, backend=False, coverage=False),
                )

    def test_a_backend_source_runs_the_backend_and_both_coverage_suites(self):
        for path in (
            "frigate/app.py",
            "migrations/040_example.py",
            "testing-scripts/example.py",
            "fork/Dockerfile.rootless-test",
            ".dockerignore",
            ".github/workflows/fork-build-benchmark.yml",
        ):
            with self.subTest(path=path):
                self.assertEqual(
                    jobs_for(path),
                    outputs(web=False, python=True, backend=True, coverage=True),
                )

    def test_a_file_sonar_reads_runs_the_coverage_suites(self):
        # Neither web nor backend, but Sonar analyzes it, and Sonar needs both
        # coverage reports from the same revision.
        for path in ("docs/src/pages/index.js", ".github/workflows/ci.yml"):
            with self.subTest(path=path):
                self.assertEqual(
                    jobs_for(path),
                    outputs(
                        web=False,
                        python=False,
                        backend=False,
                        coverage=True,
                    ),
                )

    def test_files_checked_by_script_tests_run_the_light_python_job(self):
        # D99: test_ledger.py, test_build_scripts.py, test_fork_workflows.py,
        # test_download_security.py and test_android_scripts.py inspect these
        # paths, so edits must select the python job (without triggering
        # backend Docker builds) and run gate_scripts in make check-fast.
        gate = check_pattern("scripts_gates")
        cases = (
            ("fork/compat/I10.md", False, False, False),
            ("fork/LOCAL-CI.md", False, False, False),
            ("fork/release-vm/frigate-release.yaml", True, False, False),
            (".github/workflows/fork-build.yml", True, False, False),
            (".github/workflows/fork-android.yml", True, True, False),
            (".github/actions/fork-custom/action.yml", True, False, False),
            (".devcontainer/post_create.sh", True, False, False),
            ("fork/android/gradle/libs.versions.toml", False, True, True),
            ("fork/android/settings.gradle.kts", False, True, False),
            ("fork/android/scripts/outdated.sh", False, True, False),
        )
        for path, coverage, android, android_device in cases:
            with self.subTest(path=path):
                self.assertEqual(
                    jobs_for(path),
                    outputs(
                        web=False,
                        python=True,
                        backend=False,
                        coverage=coverage,
                        android=android,
                        android_device=android_device,
                    ),
                )
                self.assertTrue(matches(path, gate))

    def test_the_coverage_floor_runs_everything(self):
        # sonar-coverage-check.py holds both reports to this file.
        self.assertEqual(jobs_for("fork/coverage-floor.json"), EVERYTHING)

    def test_a_push_to_next_runs_everything(self):
        for path in ("fork/PLAN.md", "fork/android/README.md", "web/src/App.tsx"):
            with self.subTest(path=path):
                self.assertEqual(
                    jobs_for(path, event=PUSH_TO_NEXT),
                    {**EVERYTHING, "android": "true"},
                )

    def test_a_push_elsewhere_keeps_the_backend_and_coverage_suites(self):
        push_to_main = {"GITHUB_EVENT_NAME": "push", "GITHUB_REF": "refs/heads/main"}
        self.assertEqual(
            jobs_for("fork/android/README.md", event=push_to_main),
            outputs(web=False, python=True, backend=True, coverage=True, android=True),
        )

    def test_workflow_dispatch_runs_everything(self):
        dispatch = {"GITHUB_EVENT_NAME": "workflow_dispatch"}
        self.assertEqual(
            jobs_for("fork/PLAN.md", event=dispatch),
            {**EVERYTHING, "android": "true", "android_device": "true"},
        )

    def test_a_gate_shell_script_runs_everything(self):
        for name in ("check.sh", "promote.sh", "py-checks.sh", "ci-changes.sh"):
            with self.subTest(name=name):
                self.assertEqual(
                    jobs_for(f"fork/scripts/{name}"),
                    {**EVERYTHING, "android": str(name == "check.sh").lower()},
                )

    def test_the_sonar_expiry_file_runs_everything(self):
        self.assertEqual(jobs_for("fork/sonar-token.env"), EVERYTHING)

    def test_a_python_script_runs_the_python_suites_only(self):
        # The image runs the scripts tests under coverage, so Sonar's report
        # for a changed script comes from the backend suite.
        self.assertEqual(
            jobs_for("fork/scripts/ledger.py"),
            outputs(web=False, python=True, backend=True, coverage=True),
        )

    def test_shared_runtime_base_runs_backend_validation(self):
        self.assertEqual(
            jobs_for("fork/runtime-base.env"),
            outputs(web=False, python=True, backend=True, coverage=True),
        )

    def test_a_runtime_lock_runs_the_python_suites(self):
        # I67: the test image installs these locks, so a change can break
        # the backend tests, in CI and in make check-fast
        gate = check_pattern("py_gates")
        for arch in ("amd64", "arm64"):
            path = f"fork/requirements-runtime-{arch}.lock"
            with self.subTest(path=path):
                self.assertEqual(
                    jobs_for(path),
                    outputs(web=False, python=True, backend=True, coverage=True),
                )
                self.assertTrue(matches(path, gate))

    def test_fast_mode_runs_the_scripts_tests_for_shell_scripts_and_ledgers(self):
        # I67, D99: gate_scripts validates shell gates, ledger/compat rows,
        # build scripts, workflows, release VM docs, and lock/coverage configs.
        gate = check_pattern("scripts_gates")
        for path in (
            "fork/scripts/ci-changes.sh",
            "fork/scripts/ledger.py",
            "fork/ledger/B10.md",
            "FORK.md",
            "fork/compat/I10.md",
            "fork/release-vm/frigate-release.yaml",
            "fork/LOCAL-CI.md",
            "docker/main/build_nginx.sh",
            "docker/rocm/Dockerfile",
            ".github/workflows/fork-build.yml",
            ".github/actions/fork-web-setup/action.yml",
            ".devcontainer/post_create.sh",
            "fork/runtime-base.env",
            "fork/audit-exceptions.json",
            "fork/coverage-floor.json",
            "fork/sonar-token.env",
            "fork/requirements-dev.lock",
            "fork/audio_trial/requirements.txt",
            "AGENTS.md",
            "README.md",
            "fork/README.md",
            "fork/archive/GRADE-REPORT-2026-09-18.md",
            "docs/docs/index.md",
        ):
            with self.subTest(path=path):
                self.assertTrue(matches(path, gate))
        self.assertFalse(matches("CONTRIBUTING.md", gate))

    def test_android_contract_files_run_the_backend_and_android_suites(self):
        # I184: Dockerfile.test copies fork/android/app/src/test/resources/contract/
        # for test_http_fork_viewer_contract.py, so contract edits must run the
        # server suite as well as Android, in CI and in make check-fast.
        gate = check_pattern("py_gates")
        for path in (
            "fork/android/app/src/test/resources/contract/requests.json",
            "fork/android/app/src/test/resources/contract/replies/review.json",
        ):
            with self.subTest(path=path):
                self.assertEqual(
                    jobs_for(path),
                    outputs(
                        web=False,
                        python=True,
                        backend=True,
                        coverage=True,
                        android=True,
                    ),
                )
                self.assertTrue(matches(path, gate))
        other = "fork/android/app/src/test/resources/other.json"
        self.assertFalse(matches(other, gate))
        self.assertEqual(
            jobs_for(other),
            outputs(
                web=False, python=False, backend=False, coverage=False, android=True
            ),
        )

    def test_android_health_contract_files_run_the_backend_and_android_suites(self):
        # AN84: Dockerfile.test copies health.json and HealthFormattingTest.kt
        # for test_fork_app_health_android_contract.py, so edits to either file
        # must run the server suite as well as Android, in CI and check-fast.
        gate = check_pattern("py_gates")
        for path in (
            "fork/android/app/src/test/resources/health.json",
            "fork/android/app/src/test/java/com/jtn/frigateviewer/ui/HealthFormattingTest.kt",
        ):
            with self.subTest(path=path):
                self.assertEqual(
                    jobs_for(path),
                    outputs(
                        web=False,
                        python=True,
                        backend=True,
                        coverage=True,
                        android=True,
                    ),
                )
                self.assertTrue(matches(path, gate))
        other = "fork/android/app/src/test/java/com/jtn/frigateviewer/ui/HealthScreenTest.kt"
        self.assertFalse(matches(other, gate))
        self.assertEqual(
            jobs_for(other),
            outputs(
                web=False, python=False, backend=False, coverage=False, android=True
            ),
        )

    def test_web_sources_run_the_web_suites_only(self):
        self.assertEqual(
            jobs_for("web/src/App.tsx"),
            outputs(web=True, python=False, backend=False, coverage=True),
        )


if __name__ == "__main__":
    unittest.main()
