"""Row files in fork/ledger must each hold one valid, unclaimed ledger row."""

import unittest
from pathlib import Path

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
RESERVED_MD = "\n".join(
    [
        "# Reserved audit IDs",
        "",
        ledger.RESERVED_HEADER,
        ledger.RESERVED_DIVIDER,
        "| C31 | pending audit item |",
        "| E99 | another audit item |",
        "",
    ]
)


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

    def test_excludes_readme_and_reserved_files(self):
        rows = ledger.read_row_files()
        self.assertNotIn("README.md", rows)
        self.assertNotIn("RESERVED.md", rows)


class TestReservedIds(unittest.TestCase):
    def test_parses_valid_reserved_table(self):
        reserved, problems = ledger.parse_reserved(RESERVED_MD)
        self.assertEqual(problems, [])
        self.assertEqual(
            reserved,
            {"C31": "pending audit item", "E99": "another audit item"},
        )

    def test_accepts_empty_reserved_table(self):
        text = f"# Reserved\n\n{ledger.RESERVED_HEADER}\n{ledger.RESERVED_DIVIDER}\n"
        reserved, problems = ledger.parse_reserved(text)
        self.assertEqual(problems, [])
        self.assertEqual(reserved, {})

    def test_rejects_missing_header(self):
        reserved, problems = ledger.parse_reserved("# Reserved\n\n| C31 | note |\n")
        self.assertEqual(reserved, {})
        self.assertTrue(any("missing table header" in p for p in problems))

    def test_rejects_missing_or_invalid_divider(self):
        _, problems = ledger.parse_reserved(f"{ledger.RESERVED_HEADER}\n")
        self.assertTrue(any("missing table divider" in p for p in problems))

        _, problems = ledger.parse_reserved(
            f"{ledger.RESERVED_HEADER}\n| C31 | not a divider |\n"
        )
        self.assertTrue(any("expected divider row" in p for p in problems))

    def test_rejects_malformed_rows_and_duplicates(self):
        text = "\n".join(
            [
                ledger.RESERVED_HEADER,
                ledger.RESERVED_DIVIDER,
                "not a table row",
                "| C31 | a | extra |",
                "| bad-id | invalid id |",
                "| C32 | |",
                "| C31 | first |",
                "| C31 | duplicate |",
            ]
        )
        reserved, problems = ledger.parse_reserved(text)
        self.assertEqual(reserved, {"C31": "first"})
        self.assertTrue(any("starts and ends with |" in p for p in problems))
        self.assertTrue(any("expected 2 cells, found 3" in p for p in problems))
        self.assertTrue(any("'bad-id' is not a valid ledger ID" in p for p in problems))
        self.assertTrue(any("C32 is missing a summary" in p for p in problems))
        self.assertTrue(any("duplicate reserved ID C31" in p for p in problems))

    def test_rejects_collision_with_row_file(self):
        reserved_text = (
            f"{ledger.RESERVED_HEADER}\n{ledger.RESERVED_DIVIDER}\n"
            "| C30 | pending web share item |\n"
        )
        problems = ledger.check(FORK_MD, {"C30.md": ROW}, {}, reserved_text)
        self.assertEqual(len(problems), 1)
        self.assertIn("fork/ledger/C30.md", problems[0])
        self.assertIn("RESERVED.md", problems[0])

    def test_rejects_collision_with_fork_md_table(self):
        reserved_text = (
            f"{ledger.RESERVED_HEADER}\n{ledger.RESERVED_DIVIDER}\n"
            "| B2 | already in FORK.md |\n"
        )
        problems = ledger.check(FORK_MD, {}, {}, reserved_text)
        self.assertEqual(len(problems), 1)
        self.assertIn("B2 is already defined in FORK.md", problems[0])

    def test_accepts_disjoint_reserved_ids(self):
        problems = ledger.check(FORK_MD, {"C30.md": ROW}, {}, RESERVED_MD)
        self.assertEqual(problems, [])


class TestRepository(unittest.TestCase):
    def test_checks_compatibility_notes_against_both_ledger_locations(self):
        problems = ledger.check(
            FORK_MD, {"C30.md": ROW}, {"B2.md": "- Old row", "C30.md": "- New row"}
        )
        self.assertEqual(problems, [])

    def test_reports_orphan_and_blank_compatibility_notes(self):
        problems = ledger.check(
            FORK_MD, {}, {"B2.md": " \n", "B3.md": "- No ledger row"}
        )
        self.assertEqual(
            problems,
            [
                "fork/compat/B2.md: compatibility note is empty",
                "fork/compat/B3.md: expected <ID>.md with a matching ledger row",
            ],
        )

    def test_the_repository_row_files_are_valid(self):
        self.assertTrue(ledger.RESERVED_FILE.is_file())
        problems = ledger.check(
            ledger.LEDGER.read_text(encoding="utf-8"),
            ledger.read_row_files(),
            ledger.read_row_files(ledger.COMPAT_DIR),
            ledger.RESERVED_FILE.read_text(encoding="utf-8"),
        )
        self.assertEqual(problems, [])


if __name__ == "__main__":
    unittest.main()
