"""Row files in fork/ledger must each hold one valid, unclaimed ledger row."""

import contextlib
import io
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import ledger

FORK_MD = "\n".join(
    [
        "# Fork ledger",
        "",
        ledger.HEADER,
        ledger.DIVIDER,
        "| B2 | backend | `a.py` | second | |",
        "| B10 | backend | `b.py` | tenth | |",
        "| A1 | web | `c.ts` | first | candidate |",
        "| D19 (committed as D16) | web tests | `d.ts` | noted | |",
        "",
    ]
)
ROW = "| C30 | web: share | `Share.tsx` | the dialog stays open | |\n"


class TestSplitRow(unittest.TestCase):
    def test_splits_on_unescaped_pipes_only(self):
        cells = ledger.split_row("| C1 | web | `a \\| b` | why | |")
        self.assertEqual(cells, ["C1", "web", "`a \\| b`", "why", ""])

    def test_rejects_a_line_without_the_frame(self):
        with self.assertRaises(ValueError):
            ledger.split_row("C1 | web | file | why |")


class TestTableIds(unittest.TestCase):
    def test_reads_ids_and_skips_the_header(self):
        self.assertEqual(ledger.table_ids(FORK_MD), {"A1", "B2", "B10", "D19"})


class TestCheckRowFile(unittest.TestCase):
    def test_accepts_a_valid_row(self):
        self.assertEqual(ledger.check_row_file("C30.md", ROW, {"A1"}), [])

    def test_rejects_a_name_that_is_not_an_id(self):
        problems = ledger.check_row_file("notes.md", ROW, set())
        self.assertIn("name it <ID>.md", problems[0])

    def test_rejects_two_rows(self):
        problems = ledger.check_row_file("C30.md", ROW + ROW, set())
        self.assertIn("exactly one table row", problems[0])

    def test_rejects_an_id_that_differs_from_the_name(self):
        problems = ledger.check_row_file("C31.md", ROW, set())
        self.assertTrue(any("'C30', not 'C31'" in p for p in problems))

    def test_rejects_a_stray_pipe(self):
        row = "| C30 | web | `a | b` | why | |"
        problems = ledger.check_row_file("C30.md", row, set())
        self.assertTrue(any("expected 5 cells, found 6" in p for p in problems))

    def test_rejects_an_empty_required_cell(self):
        row = "| C30 | web | `a.ts` | | |"
        problems = ledger.check_row_file("C30.md", row, set())
        self.assertTrue(any("only the Upstream PR cell" in p for p in problems))

    def test_rejects_an_id_the_table_already_defines(self):
        problems = ledger.check_row_file("C30.md", ROW, {"C30"})
        self.assertTrue(any("already has a C30 row" in p for p in problems))


class TestRender(unittest.TestCase):
    def test_merges_and_sorts_by_letter_then_number(self):
        table = ledger.render(
            FORK_MD, {"B3.md": "| B3 | backend | `d.py` | third | |\n"}
        )
        ids = [ledger.split_row(line)[0].split()[0] for line in table.splitlines()[2:]]
        self.assertEqual(ids, ["A1", "B2", "B3", "B10", "D19"])
        self.assertTrue(table.startswith(ledger.HEADER + "\n" + ledger.DIVIDER))


class TestReadRowFiles(unittest.TestCase):
    def test_a_missing_directory_is_no_rows(self):
        self.assertEqual(ledger.read_row_files(Path("/nonexistent/ledger")), {})

    def test_excludes_readme_and_reserved_directory(self):
        rows = ledger.read_row_files()
        self.assertNotIn("README.md", rows)
        self.assertNotIn("reserved", rows)

    def test_excludes_readme_in_reserved_directory(self):
        self.assertTrue((ledger.RESERVED_DIR / "README.md").is_file())
        reserved = ledger.read_row_files(ledger.RESERVED_DIR)
        self.assertNotIn("README.md", reserved)

    def test_ignores_dotfiles_in_ledger_and_reserved_directories(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            row_dir = root / "ledger"
            reserved_dir = row_dir / "reserved"
            reserved_dir.mkdir(parents=True)

            (row_dir / "README.md").write_text("# Ledger\n", encoding="utf-8")
            (row_dir / ".DS_Store").write_bytes(b"\x00\x00\x00\x01Bud1\xff")
            (row_dir / ".C99.md").write_text("hidden\n", encoding="utf-8")
            (row_dir / "C30.md").write_text(ROW, encoding="utf-8")

            (reserved_dir / "README.md").write_text("# Reserved\n", encoding="utf-8")
            (reserved_dir / ".DS_Store").write_bytes(b"\x00\x00\x00\x01Bud1\xff")
            (reserved_dir / ".gitkeep").write_text("", encoding="utf-8")
            (reserved_dir / "C31.md").write_text("pending item\n", encoding="utf-8")

            rows = ledger.read_row_files(row_dir)
            reserved = ledger.read_row_files(reserved_dir)
            self.assertEqual(list(rows), ["C30.md"])
            self.assertEqual(list(reserved), ["C31.md"])
            self.assertEqual(ledger.check(FORK_MD, rows, {}, reserved), [])


class TestReservedIds(unittest.TestCase):
    def test_accepts_valid_reservation_file(self):
        self.assertEqual(
            ledger.check_reserved_file(
                "C31.md", "pending audit item\n", {"A1"}, {"C30"}
            ),
            [],
        )

    def test_rejects_bad_names_and_leading_zeros(self):
        for name in ("notes.md", "C31.txt", "C031.md", "bad-id.md"):
            with self.subTest(name=name):
                problems = ledger.check_reserved_file(name, "summary\n", set(), set())
                self.assertEqual(len(problems), 1)
                self.assertIn("name it <ID>.md", problems[0])

    def test_rejects_empty_or_multiline_reservation_files(self):
        for body in ("", "   \n", "first line\nsecond line\n"):
            with self.subTest(body=body):
                problems = ledger.check_reserved_file("C31.md", body, set(), set())
                self.assertEqual(len(problems), 1)
                self.assertIn("expected exactly one summary line", problems[0])

    def test_rejects_collision_with_row_file(self):
        problems = ledger.check(
            FORK_MD, {"C30.md": ROW}, {}, {"C30.md": "pending web share item\n"}
        )
        self.assertEqual(len(problems), 1)
        self.assertIn("fork/ledger/C30.md", problems[0])
        self.assertIn("fork/ledger/reserved/C30.md", problems[0])

    def test_rejects_collision_with_fork_md_table(self):
        problems = ledger.check(FORK_MD, {}, {}, {"B2.md": "already in FORK.md\n"})
        self.assertEqual(len(problems), 1)
        self.assertIn("B2 is already defined in FORK.md", problems[0])

    def test_rejects_missing_reserved_directory(self):
        problems = ledger.check(FORK_MD, {"C30.md": ROW}, {}, None)
        self.assertEqual(problems, ["fork/ledger/reserved: directory is missing"])

    def test_accepts_disjoint_reserved_ids(self):
        problems = ledger.check(
            FORK_MD,
            {"C30.md": ROW},
            {},
            {"C31.md": "pending audit item\n", "E99.md": "another audit item\n"},
        )
        self.assertEqual(problems, [])

    def test_check_cli_accepts_zero_reserved_ids_with_readme(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            fork_md = root / "FORK.md"
            fork_md.write_text(FORK_MD, encoding="utf-8")
            row_dir = root / "ledger"
            reserved_dir = row_dir / "reserved"
            compat_dir = root / "compat"
            reserved_dir.mkdir(parents=True)
            compat_dir.mkdir(parents=True)
            (row_dir / "C30.md").write_text(ROW, encoding="utf-8")
            (reserved_dir / "README.md").write_text("# Reserved\n", encoding="utf-8")

            stdout = io.StringIO()
            with (
                patch.object(ledger, "LEDGER", fork_md),
                patch.object(ledger, "ROW_DIR", row_dir),
                patch.object(ledger, "COMPAT_DIR", compat_dir),
                patch.object(ledger, "RESERVED_DIR", reserved_dir),
                contextlib.redirect_stdout(stdout),
            ):
                rc = ledger.main(["--check"])
            self.assertEqual(rc, 0)
            self.assertIn("0 reserved ID(s) are valid", stdout.getvalue())


class TestRepository(unittest.TestCase):
    def test_checks_compatibility_notes_against_both_ledger_locations(self):
        problems = ledger.check(
            FORK_MD,
            {"C30.md": ROW},
            {"B2.md": "- Old row", "C30.md": "- New row"},
            {},
        )
        self.assertEqual(problems, [])

    def test_reports_orphan_and_blank_compatibility_notes(self):
        problems = ledger.check(
            FORK_MD, {}, {"B2.md": " \n", "B3.md": "- No ledger row"}, {}
        )
        self.assertEqual(
            problems,
            [
                "fork/compat/B2.md: compatibility note is empty",
                "fork/compat/B3.md: expected <ID>.md with a matching ledger row",
            ],
        )

    def test_the_repository_row_files_are_valid(self):
        self.assertTrue(ledger.RESERVED_DIR.is_dir())
        problems = ledger.check(
            ledger.LEDGER.read_text(encoding="utf-8"),
            ledger.read_row_files(),
            ledger.read_row_files(ledger.COMPAT_DIR),
            ledger.read_row_files(ledger.RESERVED_DIR),
        )
        self.assertEqual(problems, [])


if __name__ == "__main__":
    unittest.main()
