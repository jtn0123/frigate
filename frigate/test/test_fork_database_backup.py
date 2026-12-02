"""Migration backup regressions using real SQLite databases and WAL files."""

import os
import sqlite3
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock, patch

from frigate.app import FrigateApp
from frigate.fork.database_backup import backup_database, find_unwritable_database_path


class MigrationReached(Exception):
    """Stop startup immediately after reaching the migration runner."""


class TestMigrationBackup(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.directory = Path(directory.name)

    def migrate(self, path, pending=True):
        app = SimpleNamespace(
            config=SimpleNamespace(database=SimpleNamespace(path=str(path)))
        )
        router = Mock(diff=["pending"] if pending else [])
        router.run.side_effect = MigrationReached
        with patch("frigate.app.Router", return_value=router):
            with self.assertRaises(MigrationReached):
                FrigateApp.init_database(app)
        return router

    def test_unwritable_database_stops_before_migrations(self):
        directory = self.directory / "missing"
        app = SimpleNamespace(
            config=SimpleNamespace(
                database=SimpleNamespace(path=str(directory / "events.db"))
            )
        )
        with (
            patch("frigate.app.Router") as router,
            self.assertLogs("frigate.app", "ERROR") as logged,
            self.assertRaises(SystemExit) as stopped,
        ):
            FrigateApp.init_database(app)
        self.assertEqual(stopped.exception.code, 1)
        self.assertIn(str(directory), logged.output[0])
        self.assertIn(f"uid {os.getuid()}, gid {os.getgid()}", logged.output[0])
        router.assert_not_called()

    def test_custom_filename_reaches_migrations_with_recoverable_backup(self):
        path = self.directory / "events.sqlite"
        with sqlite3.connect(path) as source:
            source.execute("create table evidence (value text)")
            source.execute("insert into evidence values ('committed')")
        self.migrate(path)
        with sqlite3.connect(self.directory / "events.backup.sqlite") as backup:
            self.assertEqual(
                backup.execute("select value from evidence").fetchall(),
                [("committed",)],
            )
        self.assertTrue(path.exists())

    def test_backup_includes_committed_rows_still_in_wal(self):
        path = self.directory / "frigate.db"
        source = sqlite3.connect(path)
        self.addCleanup(source.close)
        source.execute("pragma journal_mode=wal")
        source.execute("pragma wal_autocheckpoint=0")
        source.execute("create table evidence (value text)")
        source.commit()
        source.execute("pragma wal_checkpoint(truncate)")
        source.execute("insert into evidence values ('in the wal')")
        source.commit()
        self.assertGreater(Path(f"{path}-wal").stat().st_size, 0)
        self.migrate(path)
        with sqlite3.connect(self.directory / "backup.db") as backup:
            self.assertEqual(
                backup.execute("select value from evidence").fetchall(),
                [("in the wal",)],
            )
            self.assertEqual(backup.execute("pragma quick_check").fetchone(), ("ok",))

    def test_no_pending_migrations_do_not_create_a_backup(self):
        path = self.directory / "frigate.db"
        sqlite3.connect(path).close()
        self.migrate(path, pending=False)
        self.assertFalse((self.directory / "backup.db").exists())

    def test_failed_backup_prevents_migration_and_preserves_existing_backup(self):
        path = self.directory / "frigate.db"
        backup = self.directory / "backup.db"
        backup.write_bytes(b"previous backup")
        sqlite3.connect(path).close()
        app = SimpleNamespace(
            config=SimpleNamespace(database=SimpleNamespace(path=str(path)))
        )
        router = Mock(diff=["pending"])
        with (
            patch("frigate.app.Router", return_value=router),
            patch(
                "frigate.fork.database_backup.os.replace",
                side_effect=PermissionError("read only"),
            ),
            self.assertRaises(PermissionError),
        ):
            FrigateApp.init_database(app)
        router.run.assert_not_called()
        self.assertEqual(backup.read_bytes(), b"previous backup")
        self.assertEqual(
            sorted(p.name for p in self.directory.iterdir()),
            ["backup.db", "frigate.db"],
        )

    def test_source_named_backup_db_is_never_overwritten(self):
        path = self.directory / "backup.db"
        with sqlite3.connect(path) as source:
            source.execute("create table evidence (value text)")
            source.commit()
            destination = backup_database(source, str(path))
        self.assertEqual(destination.name, "backup.backup.db")
        self.assertEqual(destination.stat().st_mode & 0o777, 0o600)


class TestFindUnwritableDatabasePath(unittest.TestCase):
    def setUp(self) -> None:
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.db_dir = os.path.join(tmp.name, "db")
        os.mkdir(self.db_dir)
        # restore access so cleanup can remove the tree
        self.addCleanup(os.chmod, self.db_dir, 0o700)
        self.db_path = os.path.join(self.db_dir, "frigate.db")
        self.db_files = (
            self.db_path,
            f"{self.db_path}-wal",
            f"{self.db_path}-shm",
            os.path.join(self.db_dir, "backup.db"),
        )

    def test_writable_directory_without_database(self):
        assert find_unwritable_database_path(self.db_files) is None

    def test_writable_directory_and_database(self):
        open(self.db_path, "w").close()
        assert find_unwritable_database_path(self.db_files) is None

    def test_missing_directory(self):
        missing_dir = os.path.join(self.db_dir, "missing")
        db_files = (os.path.join(missing_dir, "frigate.db"),)
        assert find_unwritable_database_path(db_files) == missing_dir

    @unittest.skipIf(os.geteuid() == 0, "root bypasses permission checks")
    def test_unwritable_directory(self):
        os.chmod(self.db_dir, 0o500)
        assert find_unwritable_database_path(self.db_files) == self.db_dir

    @unittest.skipIf(os.geteuid() == 0, "root bypasses permission checks")
    def test_unwritable_database(self):
        open(self.db_path, "w").close()
        os.chmod(self.db_path, 0o444)
        assert find_unwritable_database_path(self.db_files) == self.db_path

    @unittest.skipIf(os.geteuid() == 0, "root bypasses permission checks")
    def test_unwritable_backup(self):
        backup = self.db_files[3]
        open(self.db_path, "w").close()
        open(backup, "w").close()
        os.chmod(backup, 0o444)
        assert find_unwritable_database_path(self.db_files) == backup
