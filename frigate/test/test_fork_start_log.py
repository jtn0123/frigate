"""Unit tests for the persistent Frigate boot start log (I192)."""

import json
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest.mock import patch

from frigate.fork.start_log import (
    CLOCK_SKEW_SECONDS,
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

    def test_future_entries_beyond_skew_are_ignored(self) -> None:
        earlier = NOW - 2 * 86400
        # Within small clock skew: still counted.
        self.assertEqual(count_restarts([earlier, NOW + CLOCK_SKEW_SECONDS], NOW), 1)
        # Beyond small clock skew: ignored, never counted as a restart.
        self.assertEqual(
            count_restarts([earlier, NOW + CLOCK_SKEW_SECONDS + 1.0], NOW), 0
        )
        self.assertEqual(
            count_restarts([earlier, NOW + 400 * 86400], NOW + 10 * 86400), 0
        )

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

    def test_restart_after_more_than_30_days_uptime_counts_as_one(self) -> None:
        # Single start 40 days ago, then restart now -> must count as 1.
        old_boot = NOW - 40 * 86400
        record_start(self.path, now=old_boot)
        record_start(self.path, now=NOW - 60)
        self.assertEqual(read_restarts_24h(self.path, now=NOW), 1)

        # A second crash an hour later still keeps the anchor and counts as 2.
        record_start(self.path, now=NOW + 3600)
        self.assertEqual(read_restarts_24h(self.path, now=NOW + 3600), 2)

        # Once the earlier in-retention boot is older than 24h, the 40d anchor prunes.
        later = NOW + 3 * 86400
        stored = record_start(self.path, now=later)
        self.assertNotIn(old_boot, stored)
        self.assertEqual(read_restarts_24h(self.path, now=later), 1)

    def test_clock_ahead_at_boot_does_not_wipe_history_or_count_forever(self) -> None:
        # Real history before bad-clock boot.
        record_start(self.path, now=NOW - 5 * 86400)
        record_start(self.path, now=NOW - 7200)
        record_start(self.path, now=NOW - 3600)

        # Host boots with clock 400 days ahead: must not wipe real history.
        record_start(self.path, now=NOW + 400 * 86400)
        self.assertEqual(read_restarts_24h(self.path, now=NOW), 2)
        self.assertEqual(read_restarts_24h(self.path, now=NOW + 10 * 86400), 0)

        # Once clock recovers and Frigate boots again, the future entry is dropped.
        stored = record_start(self.path, now=NOW + 1800)
        self.assertNotIn(NOW + 400 * 86400, stored)
        self.assertEqual(read_restarts_24h(self.path, now=NOW + 1860), 3)
        self.assertEqual(read_restarts_24h(self.path, now=NOW + 10 * 86400), 0)

        # Single prior start + clock ahead + recovered boot scenario.
        alt_path = Path(self.temp_dir.name) / ".alt_start_log.json"
        record_start(alt_path, now=NOW - 5 * 86400)
        record_start(alt_path, now=NOW + 400 * 86400)
        record_start(alt_path, now=NOW)
        self.assertEqual(read_restarts_24h(alt_path, now=NOW + 60), 1)
        self.assertEqual(read_restarts_24h(alt_path, now=NOW + 10 * 86400), 0)

    def test_clock_behind_at_boot_does_not_wipe_real_history(self) -> None:
        record_start(self.path, now=NOW - 5 * 86400)
        record_start(self.path, now=NOW - 3600)

        # Host boots with RTC reset to 1970: existing entries stay intact.
        stored = record_start(self.path, now=100.0)
        self.assertIn(NOW - 5 * 86400, stored)
        self.assertIn(NOW - 3600, stored)
        self.assertEqual(read_restarts_24h(self.path, now=NOW), 1)

        # Next normal boot prunes the bogus 1970 entry.
        after = record_start(self.path, now=NOW + 1800)
        self.assertNotIn(100.0, after)
        self.assertEqual(read_restarts_24h(self.path, now=NOW + 1800), 2)

    def test_corrupt_and_deeply_nested_files_start_fresh_without_crashing(self) -> None:
        bad_payloads = [
            "{not valid json",
            json.dumps({"version": 2, "starts": [NOW]}),
            json.dumps({"version": 1, "starts": "not-a-list"}),
            json.dumps({"version": 1, "starts": [True]}),
            json.dumps({"version": 1, "starts": ["bad"]}),
            "[" * 200_000,
        ]
        for idx, raw in enumerate(bad_payloads):
            corrupt_path = Path(self.temp_dir.name) / f".bad_{idx}.json"
            corrupt_path.write_text(raw, encoding="utf-8")
            with self.assertRaises((ValueError, RecursionError)):
                read_restarts_24h(corrupt_path, now=NOW)

            with patch("frigate.fork.start_log.logger") as mock_logger:
                stored = record_start(corrupt_path, now=NOW)
                self.assertEqual(stored, [NOW])
                self.assertEqual(mock_logger.warning.call_count, 1)

        # Arbitrary unexpected read failure never propagates from record_start.
        with (
            patch(
                "frigate.fork.start_log.read_starts", side_effect=RuntimeError("boom")
            ),
            patch("frigate.fork.start_log.logger") as mock_logger,
        ):
            stored = record_start(self.path, now=NOW)
            self.assertEqual(stored, [NOW])
            self.assertEqual(mock_logger.warning.call_count, 1)

    def test_oversized_file_treated_as_corrupt(self) -> None:
        self.path.write_bytes(b"x" * (MAX_FILE_BYTES + 1))
        with self.assertRaises(ValueError):
            read_starts(self.path)

        with patch("frigate.fork.start_log.logger") as mock_logger:
            stored = record_start(self.path, now=NOW)
            self.assertEqual(stored, [NOW])
            self.assertEqual(mock_logger.warning.call_count, 1)

    def test_cleans_up_stale_temp_files_on_write(self) -> None:
        stale_tmp = Path(self.temp_dir.name) / f"{self.path.name}leftover.tmp"
        stale_tmp.write_text("partial", encoding="utf-8")

        record_start(self.path, now=NOW)
        self.assertFalse(stale_tmp.exists())
        self.assertEqual(list(Path(self.temp_dir.name).iterdir()), [self.path])

    def test_unwritable_directory_does_not_raise_at_boot(self) -> None:
        with (
            patch("frigate.fork.start_log.logger") as mock_logger,
            patch.object(Path, "mkdir", side_effect=OSError("permission denied")),
        ):
            record_start(self.path, now=NOW)
            self.assertEqual(mock_logger.warning.call_count, 1)


if __name__ == "__main__":
    unittest.main()
