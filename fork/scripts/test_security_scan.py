"""Local triage behavior with saved scanner responses."""

import json
import sys
import tempfile
import unittest
from contextlib import redirect_stdout
from io import StringIO
from pathlib import Path
from unittest.mock import patch

import security_scan


class TestReview(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.report = Path(tmp.name)
        self.semgrep = {
            "results": [
                {
                    "path": "app.py",
                    "start": {"line": 7},
                    "check_id": "rule",
                    "extra": {"severity": "ERROR"},
                },
                {"extra": {"severity": "WARNING"}},
            ],
            "errors": [{"level": "warn"}],
        }
        self.osv = {
            "results": [
                {
                    "source": {"path": str(Path.cwd() / "requirements.lock")},
                    "packages": [
                        {
                            "package": {"name": "pkg", "version": "1.0"},
                            "vulnerabilities": [
                                {
                                    "id": "B",
                                    "database_specific": {"severity": "CRITICAL"},
                                }
                            ],
                            "groups": [
                                {"max_severity": "7.0", "ids": ["A"]},
                                {"max_severity": "", "ids": ["B"]},
                                {"max_severity": "6.9", "ids": ["C"]},
                                {"max_severity": "", "ids": ["D"]},
                            ],
                        }
                    ],
                }
            ]
        }

    def run_scan(self, semgrep=0, osv=1, *args):
        (self.report / "semgrep.json").write_text(json.dumps(self.semgrep))
        (self.report / "osv.json").write_text(json.dumps(self.osv))
        stdout = StringIO()
        with (
            patch.object(
                sys, "argv", ["scan", str(self.report), str(semgrep), str(osv), *args]
            ),
            redirect_stdout(stdout),
        ):
            return security_scan.main(), stdout.getvalue()

    def test_new_high_and_critical_survive_comparison(self):
        reviewed = self.report / "reviewed"
        reviewed.write_text("semgrep app.py:7 rule\n")
        code, text = self.run_scan(0, 1, "--reviewed", str(reviewed))
        self.assertEqual(code, 1)
        self.assertIn("3 total, 2 awaiting review", text)
        self.assertIn("REVIEWED semgrep app.py:7 rule", text)
        self.assertIn("NEW osv requirements.lock pkg@1.0 B", text)
        self.assertIn("1 unscored", text)

    def test_reviewed_high_does_not_break_optional_scan(self):
        reviewed = self.report / "reviewed"
        reviewed.write_text("semgrep app.py:7 rule\n")
        code, text = self.run_scan(0, "skipped", "--reviewed", str(reviewed))
        self.assertEqual(code, 0)
        self.assertIn("Install OSV-Scanner", text)

    def test_scanner_failure_takes_precedence(self):
        self.assertEqual(self.run_scan(2, 1)[0], 2)
        self.assertEqual(self.run_scan(0, 128)[0], 2)
        self.semgrep["errors"].append({"level": "error"})
        self.assertEqual(self.run_scan()[0], 2)

    def test_empty_scan_and_missing_report_fields(self):
        self.semgrep["results"] = []
        self.osv = {"results": None}
        self.assertEqual(self.run_scan(0, 0)[0], 0)
        self.osv = {}
        self.assertEqual(self.run_scan(0, 1)[0], 2)
