"""Exercise changed-line enforcement with committed edits and two unit reports."""

import io
import subprocess
import tempfile
import unittest
from contextlib import chdir, redirect_stdout
from pathlib import Path

import changed_coverage


class TestChangedCoverage(unittest.TestCase):
    def test_separate_floors_and_empty_diff(self):
        with tempfile.TemporaryDirectory() as directory, chdir(directory):

            def git(*args):
                subprocess.run(
                    [
                        "git",
                        "-c",
                        "user.name=test",
                        "-c",
                        "user.email=test@example.com",
                        *args,
                    ],
                    check=True,
                    capture_output=True,
                )

            git("init")
            git("commit", "--allow-empty", "-m", "base")
            Path("a.py").write_text("a = 1\n")
            Path("b.ts").write_text("const b = 2;\n")
            git("add", ".")
            git("commit", "-m", "change")
            Path("coverage-py").mkdir()
            Path("coverage-py/coverage.xml").write_text(
                '<coverage><class filename="a.py"><lines><line number="1" hits="3"/>'
                "</lines></class></coverage>"
            )
            Path("web/coverage").mkdir(parents=True)
            lcov = Path("web/coverage/lcov.info")
            lcov.write_text("SF:b.ts\nDA:1,0\nend_of_record\n")
            out = io.StringIO()
            with redirect_stdout(out):
                self.assertEqual(changed_coverage.main("HEAD^"), 1)
                self.assertEqual(changed_coverage.main("HEAD"), 0)
                lcov.write_text("SF:b.ts\nDA:1,1\nend_of_record\n")
                self.assertEqual(changed_coverage.main("HEAD^"), 0)
                git("mv", "b.ts", "renamed.ts")
                git("commit", "-m", "rename")
                lcov.write_text("SF:renamed.ts\nDA:1,0\nend_of_record\n")
                self.assertEqual(changed_coverage.main("HEAD^"), 0)
            self.assertIn("b.ts: uncovered lines 1", out.getvalue())
            self.assertIn("Python: 1/1", out.getvalue())
            self.assertIn("Web: no changed coverable lines", out.getvalue())
