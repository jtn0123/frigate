"""Unit tests for the persistent Frigate boot start log (I192)."""

import json
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest.mock import patch

from frigate.fork.start_log import (
    MAX_FILE_BYTES,
    RESTART_WINDOW_SECONDS,
    RETENTION_SECONDS,
    count_restarts,
    read_restarts_24h,
    read_starts,
    record_start,
)

NOW = 1_700_000_000.0


class TestCountRestarts(unittest.TestCase):
    def test_empty_and_first_start_not_counted(self) -> None:
        self.assertEqual(count_restarts([], NOW), 0)
        self.assertEqual(count_restarts([NOW - 60], NOW), 0)
        self.assertEqual(count_restarts([NOW - RESTART_WINDOW_SECONDS], NOW), 0)

    def test_counts_restarts_after_first_start(self) -> None:
        starts = [NOW - 7200, NOW - 3600, NOW - 60]
        self.assertEqual(count_restarts(starts, NOW), 2)

    def test_earlier_start_outside_24h_makes_in_window_start_a_restart(self) -> None:
        starts = [NOW - 3 * 86400, NOW - 1800]
        self.assertEqual(count_restarts(starts, NOW), 1)

    def test_exact_24h_boundary(self) -> None:
        earlier = NOW - 2 * 86400
        # Exactly 24h ago is inclusive.
        self.assertEqual(count_restarts([earlier, NOW - 86400], NOW), 1)
        # Strictly older than 24h ago is excluded.
        self.assertEqual(count_restarts([earlier, NOW - 86400 - 0.001], NOW), 0)
        # Just inside 24h is included.
        self.assertEqual(count_restarts([earlier, NOW - 86400 + 0.001], NOW), 1)

    def test_unsorted_and_non_finite_inputs(self) -> None:
        starts = [NOW - 10, NOW - 1000, NOW - 500, float("nan"), float("inf")]
        self.assertEqual(count_restarts(starts, NOW), 2)


class TestStartLogFileStore(unittest.TestCase):
    def setUp(self) -> None:
        self.temp_dir = TemporaryDirectory()
        self.addCleanup(self.temp_dir.cleanup)
        self.path = Path(self.temp_dir.name) / ".start_log.json"

    def test_missing_file_returns_none_on_read_and_creates_on_record(self) -> None:
        self.assertIsNone(read_starts(self.path))
        self.assertIsNone(read_restarts_24h(self.path, now=NOW))

        starts = record_start(self.path, now=NOW - 300)
        self.assertEqual(starts, [NOW - 300])
        self.assertTrue(self.path.exists())
        # Atomic write must not leave sibling temporary files behind.
        self.assertEqual(list(Path(self.temp_dir.name).iterdir()), [self.path])
        # First recorded start is not a restart.
        self.assertEqual(read_restarts_24h(self.path, now=NOW), 0)

        record_start(self.path, now=NOW - 60)
        self.assertEqual(read_restarts_24h(self.path, now=NOW), 1)

    def test_prunes_entries_older_than_30_days_on_write(self) -> None:
        too_old = NOW - RETENTION_SECONDS - 1
        on_boundary = NOW - RETENTION_SECONDS
        recent = NOW - 3600

        record_start(self.path, now=too_old)
        record_start(self.path, now=on_boundary)
        record_start(self.path, now=recent)
        stored = record_start(self.path, now=NOW)

        self.assertEqual(stored, [on_boundary, recent, NOW])
        self.assertEqual(read_starts(self.path), [on_boundary, recent, NOW])
        self.assertEqual(read_restarts_24h(self.path, now=NOW), 2)

    def test_corrupt_file_starts_fresh_and_logs_once_at_warning(self) -> None:
        bad_payloads = [
            "{not valid json",
            json.dumps({"version": 2, "starts": [NOW]}),
            json.dumps({"version": 1, "starts": "not-a-list"}),
            json.dumps({"version": 1, "starts": [True]}),
            json.dumps({"version": 1, "starts": ["bad"]}),
        ]
        for idx, raw in enumerate(bad_payloads):
            corrupt_path = Path(self.temp_dir.name) / f".bad_{idx}.json"
            corrupt_path.write_text(raw, encoding="utf-8")
            with self.assertRaises(ValueError):
                read_restarts_24h(corrupt_path, now=NOW)

            with patch("frigate.fork.start_log.logger") as mock_logger:
                stored = record_start(corrupt_path, now=NOW)
                self.assertEqual(stored, [NOW])
                self.assertEqual(mock_logger.warning.call_count, 1)

        # Repeated corruption without a successful write logs warning only once.
        stuck_path = Path(self.temp_dir.name) / ".stuck.json"
        stuck_path.write_text("{corrupt", encoding="utf-8")
        with (
            patch("frigate.fork.start_log.logger") as mock_logger,
            patch.object(Path, "replace", side_effect=OSError("read-only")),
        ):
            record_start(stuck_path, now=NOW)
            record_start(stuck_path, now=NOW + 10)
            corrupt_warnings = [
                call
                for call in mock_logger.warning.call_args_list
                if "corrupt" in str(call.args[0])
            ]
            self.assertEqual(len(corrupt_warnings), 1)
            self.assertGreaterEqual(mock_logger.debug.call_count, 1)

    def test_oversized_file_treated_as_corrupt(self) -> None:
        self.path.write_bytes(b"x" * (MAX_FILE_BYTES + 1))
        with self.assertRaises(ValueError):
            read_starts(self.path)

        with patch("frigate.fork.start_log.logger") as mock_logger:
            stored = record_start(self.path, now=NOW)
            self.assertEqual(stored, [NOW])
            self.assertEqual(mock_logger.warning.call_count, 1)

    def test_unwritable_directory_does_not_raise_at_boot(self) -> None:
        with (
            patch("frigate.fork.start_log.logger") as mock_logger,
            patch.object(Path, "mkdir", side_effect=OSError("permission denied")),
        ):
            record_start(self.path, now=NOW)
            self.assertEqual(mock_logger.warning.call_count, 1)


if __name__ == "__main__":
    unittest.main()
