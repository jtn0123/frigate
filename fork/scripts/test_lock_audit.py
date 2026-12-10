"""A scanner is only useful if an unreviewed advisory fails the build."""

import importlib.util
import json
import subprocess
import sys
import tempfile
import tomllib
import unittest
import unittest.mock
from pathlib import Path

_SPEC = importlib.util.spec_from_file_location(
    "lock_audit", Path(__file__).with_name("lock-audit.py")
)
_MODULE = importlib.util.module_from_spec(_SPEC)
_SPEC.loader.exec_module(_MODULE)
_FIXTURES = Path(__file__).with_name("fixtures") / "lock-audit"

REPORT = {
    "dependencies": [
        {
            "name": "transformers",
            "version": "4.57.6",
            "vulns": [{"id": "PYSEC-2026-2289"}, {"id": "PYSEC-2026-2290"}],
        },
        {"name": "numpy", "version": "1.26.4", "vulns": []},
    ]
}


def exceptions(*ids: str) -> dict[str, object]:
    return {
        "exceptions": [
            {
                "id": identifier,
                "package": "transformers",
                "reviewed": "2026-09-13",
                "reason": "not reachable in this image",
            }
            for identifier in ids
        ]
    }


class LockAuditTests(unittest.TestCase):
    def test_published_image_and_scanner_locks_are_all_audited(self):
        root = Path(__file__).resolve().parents[2]
        locks = {
            str(path.relative_to(root))
            for pattern in (
                "fork/requirements-runtime-*.lock",
                "docker/main/requirements*.lock",
                "docker/rocm/requirements*.lock",
            )
            for path in root.glob(pattern)
        }
        locks.add("fork/requirements-audit.txt")
        self.assertEqual(locks - _MODULE.TARGETS.keys(), set())

    def test_findings_are_flattened_and_deduplicated(self):
        self.assertEqual(
            _MODULE.findings(REPORT),
            [
                ("transformers", "4.57.6", "PYSEC-2026-2289"),
                ("transformers", "4.57.6", "PYSEC-2026-2290"),
            ],
        )

    def test_an_advisory_without_an_exception_fails(self):
        problems = _MODULE.review(
            _MODULE.findings(REPORT), exceptions("PYSEC-2026-2289")
        )
        self.assertEqual(len(problems), 1)
        self.assertIn("PYSEC-2026-2290", problems[0])

    def test_every_advisory_reviewed_passes(self):
        rows = _MODULE.findings(REPORT)
        allowed = exceptions("PYSEC-2026-2289", "PYSEC-2026-2290")
        self.assertEqual(_MODULE.review(rows, allowed), [])

    def test_an_exception_nothing_reports_is_stale(self):
        allowed = exceptions("PYSEC-2026-2289", "PYSEC-2026-2290", "PYSEC-2020-0001")
        problems = _MODULE.review(_MODULE.findings(REPORT), allowed)
        self.assertEqual(len(problems), 1)
        self.assertIn("no longer reported", problems[0])

    def test_the_command_passes_on_a_report_the_exceptions_cover(self):
        payload = json.loads(_MODULE.EXCEPTIONS.read_text())
        report = {
            "dependencies": [
                {
                    "name": entry["package"],
                    "version": "4.57.6",
                    "vulns": [{"id": entry["id"]}],
                }
                for entry in payload["exceptions"]
            ]
        }
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "report.json"
            path.write_text(json.dumps(report))
            with unittest.mock.patch.object(
                sys, "argv", ["lock-audit.py", "--json", str(path)]
            ):
                self.assertEqual(_MODULE.main(), 0)

    def test_the_command_fails_on_an_unreviewed_advisory(self):
        report = {
            "dependencies": [
                {"name": "numpy", "version": "1.26.4", "vulns": [{"id": "PYSEC-X"}]}
            ]
        }
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "report.json"
            path.write_text(json.dumps(report))
            with unittest.mock.patch.object(
                sys, "argv", ["lock-audit.py", "--json", str(path)]
            ):
                self.assertEqual(_MODULE.main(), 1)

    def test_the_repository_exceptions_file_is_well_formed(self):
        payload = json.loads(_MODULE.EXCEPTIONS.read_text())
        # An empty list is the goal: every advisory fixed rather than excused.
        self.assertIsInstance(payload["exceptions"], list)
        for entry in payload["exceptions"]:
            self.assertTrue(entry["id"] and entry["package"])
            self.assertTrue(entry["reviewed"] and entry["reason"])


class AuditProcessTests(unittest.TestCase):
    """pip-audit's output is parsed, and its silence is an error, not an empty pass."""

    def fake_run(self, stdout: str, stderr: str = ""):
        def run(*_args: object, **_kwargs: object):
            return subprocess.CompletedProcess(
                args=[], returncode=1, stdout=stdout, stderr=stderr
            )

        return run

    def test_a_report_is_parsed(self):
        with unittest.mock.patch.object(
            _MODULE.subprocess, "run", self.fake_run(json.dumps(REPORT))
        ):
            report = _MODULE.audit("fork/requirements-dev.lock", [])
        self.assertEqual(_MODULE.findings(report)[0][0], "transformers")

    def test_no_output_is_an_error(self):
        with unittest.mock.patch.object(
            _MODULE.subprocess, "run", self.fake_run("", "pip-audit exploded")
        ):
            with self.assertRaises(RuntimeError) as caught:
                _MODULE.audit("fork/requirements-dev.lock", [])
        self.assertIn("pip-audit exploded", str(caught.exception))

    def test_the_command_scans_every_target(self):
        scanned = []

        def run(argv, **_kwargs):
            if argv[0] == "npm":
                scanned.append(
                    Path(argv[argv.index("--prefix") + 1]) / "package-lock.json"
                )
                self.assertIn("--include=dev", argv)
                self.assertIn("--include=prod", argv)
                self.assertIn("--package-lock-only", argv)
                return subprocess.CompletedProcess(
                    argv, 0, stdout=(_FIXTURES / "npm-clean.json").read_text()
                )
            if argv[0] == "osv-scanner":
                scanned.append(argv[argv.index("-L") + 1])
                self.assertIn("--config", argv)
                self.assertEqual(
                    argv[argv.index("--config") + 1], str(_MODULE.OSV_EMPTY_CONFIG)
                )
                self.assertIn("--format", argv)
                self.assertEqual(argv[argv.index("--format") + 1], "json")
                return subprocess.CompletedProcess(
                    argv, 0, stdout=(_FIXTURES / "osv-clean.json").read_text()
                )
            scanned.append(argv[argv.index("-r") + 1])
            return subprocess.CompletedProcess(
                args=argv, returncode=0, stdout=json.dumps({"dependencies": []})
            )

        with unittest.mock.patch.object(_MODULE.subprocess, "run", run):
            with unittest.mock.patch.object(_MODULE, "EXCEPTIONS", _MODULE.EXCEPTIONS):
                with (
                    unittest.mock.patch.dict(_MODULE.TARGETS, {}, clear=False),
                    unittest.mock.patch.object(sys, "argv", ["lock-audit.py"]),
                    unittest.mock.patch.object(_MODULE, "review", return_value=[]),
                ):
                    self.assertEqual(_MODULE.main(), 0)
        self.assertCountEqual(
            scanned,
            [
                *(str(_MODULE._REPO_ROOT / target) for target in _MODULE.TARGETS),
                (_MODULE._REPO_ROOT / "web/package-lock.json").resolve(),
                (_MODULE._REPO_ROOT / "package-lock.json").resolve(),
                *(str(_MODULE._REPO_ROOT / lock) for lock in _MODULE.ANDROID_LOCKS),
            ],
        )


class NpmAuditTests(unittest.TestCase):
    def scan(self, report, rc):
        with unittest.mock.patch.object(
            _MODULE.subprocess,
            "run",
            return_value=subprocess.CompletedProcess([], rc, stdout=report, stderr=""),
        ):
            return _MODULE.npm_findings("web/package-lock.json")

    def test_review_advisories_once_across_dependent_packages(self):
        rows = self.scan((_FIXTURES / "npm-advisory.json").read_text(), 1)
        self.assertEqual(
            rows, [("npm:@faker-js/faker", "<=10.4.0", "GHSA-qxc2-j82w-r537")]
        )
        self.assertIn("no reviewed exception", _MODULE.review(rows, exceptions())[0])
        allowed = exceptions("GHSA-qxc2-j82w-r537")
        entry = allowed["exceptions"][0]
        entry["package"] = "npm:@faker-js/faker"
        self.assertEqual(_MODULE.review(rows, allowed), [])
        clean = self.scan((_FIXTURES / "npm-clean.json").read_text(), 0)
        self.assertIn("no longer reported", _MODULE.review(clean, allowed)[0])

        for field, value in [("reason", " "), ("reviewed", "2026-14-01")]:
            with self.subTest(field=field):
                invalid = {"exceptions": [{**entry, field: value}]}
                self.assertEqual(len(_MODULE.review(rows, invalid)), 1)

    def test_error_responses_cannot_pass_as_clean(self):
        clean = (_FIXTURES / "npm-clean.json").read_text()
        for report in ["", '{"error":{"code":"ENOAUDIT"}}', clean]:
            with (
                self.subTest(report=report),
                self.assertRaisesRegex(RuntimeError, "web/package-lock.json"),
            ):
                self.scan(report, 1)

    def test_command_reviews_both_npm_locks_together(self):
        clean = subprocess.CompletedProcess(
            [], 0, (_FIXTURES / "npm-clean.json").read_text()
        )
        affected = subprocess.CompletedProcess(
            [], 1, (_FIXTURES / "npm-advisory.json").read_text()
        )
        allowed = exceptions("GHSA-qxc2-j82w-r537")
        allowed["exceptions"][0]["package"] = "npm:@faker-js/faker"
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "exceptions.json"
            with (
                unittest.mock.patch.object(_MODULE, "EXCEPTIONS", path),
                unittest.mock.patch.dict(_MODULE.TARGETS, {}, clear=True),
                unittest.mock.patch.object(_MODULE, "ANDROID_LOCKS", ()),
                unittest.mock.patch.object(sys, "argv", ["lock-audit.py"]),
            ):
                for reports, policy, expected in [
                    ([affected, clean], exceptions(), 1),
                    ([affected, clean], allowed, 0),
                    ([clean, clean], allowed, 1),
                ]:
                    path.write_text(json.dumps(policy))
                    with (
                        self.subTest(expected=expected, policy=policy),
                        unittest.mock.patch.object(
                            _MODULE.subprocess, "run", side_effect=reports
                        ),
                    ):
                        self.assertEqual(_MODULE.main(), expected)

    def test_missing_npm_fails_clearly(self):
        with unittest.mock.patch.object(
            _MODULE.subprocess, "run", side_effect=FileNotFoundError
        ):
            with self.assertRaisesRegex(RuntimeError, "npm is required"):
                _MODULE.npm_findings("web/package-lock.json")


class OsvAuditTests(unittest.TestCase):
    LOCK = "fork/android/gradle/verification-metadata.xml"

    def scan(self, report: str, rc: int, stderr: str = ""):
        with unittest.mock.patch.object(
            _MODULE.subprocess,
            "run",
            return_value=subprocess.CompletedProcess(
                [], rc, stdout=report, stderr=stderr
            ),
        ):
            return _MODULE.osv_findings(self.LOCK)

    def test_parses_maven_advisories_and_enforces_exceptions(self):
        rows = self.scan((_FIXTURES / "osv-advisory.json").read_text(), 1)
        self.assertEqual(
            rows,
            [
                (
                    "maven:org.apache.logging.log4j:log4j-core",
                    "2.14.1",
                    "GHSA-3pxv-7cmr-fjr4",
                )
            ],
        )
        self.assertIn("no reviewed exception", _MODULE.review(rows, exceptions())[0])

        allowed = exceptions("GHSA-3pxv-7cmr-fjr4")
        entry = allowed["exceptions"][0]
        entry["package"] = "maven:org.apache.logging.log4j:log4j-core"
        self.assertEqual(_MODULE.review(rows, allowed), [])

        clean = self.scan((_FIXTURES / "osv-clean.json").read_text(), 0)
        self.assertEqual(clean, [])
        self.assertIn("no longer reported", _MODULE.review(clean, allowed)[0])

    def test_error_responses_cannot_pass_as_clean(self):
        clean = (_FIXTURES / "osv-clean.json").read_text()
        advisory = (_FIXTURES / "osv-advisory.json").read_text()
        for report, rc in [
            ("", 0),
            ("", 127),
            ("not json", 0),
            ('{"results": "not-a-list"}', 0),
            (clean, 1),
            (clean, 127),
            (advisory, 0),
        ]:
            with (
                self.subTest(report=report[:30], rc=rc),
                self.assertRaisesRegex(RuntimeError, "verification-metadata.xml"),
            ):
                self.scan(report, rc, stderr="scanner error")

    def test_missing_osv_scanner_fails_clearly(self):
        with unittest.mock.patch.object(
            _MODULE.subprocess, "run", side_effect=FileNotFoundError
        ):
            with self.assertRaisesRegex(RuntimeError, "osv-scanner is required"):
                _MODULE.osv_findings(self.LOCK)

    def test_passes_explicit_empty_config_to_block_directory_ignores(self):
        self.assertTrue(_MODULE.OSV_EMPTY_CONFIG.is_file())
        self.assertEqual(
            tomllib.loads(_MODULE.OSV_EMPTY_CONFIG.read_text(encoding="utf-8")), {}
        )
        with unittest.mock.patch.object(
            _MODULE.subprocess,
            "run",
            return_value=subprocess.CompletedProcess(
                [], 0, stdout=(_FIXTURES / "osv-clean.json").read_text(), stderr=""
            ),
        ) as run_mock:
            self.assertEqual(_MODULE.osv_findings(self.LOCK), [])
        argv = run_mock.call_args.args[0]
        self.assertIn("--config", argv)
        self.assertEqual(
            argv[argv.index("--config") + 1], str(_MODULE.OSV_EMPTY_CONFIG)
        )
        self.assertEqual(
            argv[argv.index("-L") + 1], str(_MODULE._REPO_ROOT / self.LOCK)
        )

    def test_json_mode_ignores_npm_and_maven_exceptions(self):
        policy = {
            "exceptions": [
                {
                    "id": "GHSA-qxc2-j82w-r537",
                    "package": "npm:@faker-js/faker",
                    "reviewed": "2026-12-08",
                    "reason": "dev-only",
                },
                {
                    "id": "GHSA-3pxv-7cmr-fjr4",
                    "package": "maven:org.apache.logging.log4j:log4j-core",
                    "reviewed": "2026-12-08",
                    "reason": "build-time transitive only",
                },
            ]
        }
        with tempfile.TemporaryDirectory() as directory:
            exc_path = Path(directory) / "exceptions.json"
            exc_path.write_text(json.dumps(policy))
            report_path = Path(directory) / "report.json"
            report_path.write_text(json.dumps({"dependencies": []}))
            with (
                unittest.mock.patch.object(_MODULE, "EXCEPTIONS", exc_path),
                unittest.mock.patch.object(
                    sys, "argv", ["lock-audit.py", "--json", str(report_path)]
                ),
            ):
                self.assertEqual(_MODULE.main(), 0)

    def test_android_only_mode_reviews_maven_exceptions_without_python_or_npm(self):
        clean = subprocess.CompletedProcess(
            [], 0, (_FIXTURES / "osv-clean.json").read_text()
        )
        affected = subprocess.CompletedProcess(
            [], 1, (_FIXTURES / "osv-advisory.json").read_text()
        )
        maven_entry = {
            "id": "GHSA-3pxv-7cmr-fjr4",
            "package": "maven:org.apache.logging.log4j:log4j-core",
            "reviewed": "2026-12-08",
            "reason": "build-time transitive only",
        }
        npm_entry = {
            "id": "GHSA-qxc2-j82w-r537",
            "package": "npm:@faker-js/faker",
            "reviewed": "2026-12-08",
            "reason": "dev-only",
        }
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "exceptions.json"
            with (
                unittest.mock.patch.object(_MODULE, "EXCEPTIONS", path),
                unittest.mock.patch.object(
                    sys, "argv", ["lock-audit.py", "--android-only"]
                ),
            ):
                for report, policy, expected in [
                    (clean, {"exceptions": [npm_entry]}, 0),
                    (affected, {"exceptions": [npm_entry]}, 1),
                    (affected, {"exceptions": [npm_entry, maven_entry]}, 0),
                    (clean, {"exceptions": [npm_entry, maven_entry]}, 1),
                ]:
                    path.write_text(json.dumps(policy))
                    with (
                        self.subTest(expected=expected, policy=policy),
                        unittest.mock.patch.object(
                            _MODULE.subprocess, "run", return_value=report
                        ) as run_mock,
                    ):
                        self.assertEqual(_MODULE.main(), expected)
                        self.assertEqual(run_mock.call_count, 1)
                        self.assertEqual(run_mock.call_args.args[0][0], "osv-scanner")


if __name__ == "__main__":
    unittest.main()
