"""Tests for picking the config file path."""

import os
import tempfile
import unittest
from unittest.mock import patch

from frigate.util.config import find_config_file


class TestFindConfigFile(unittest.TestCase):
    def setUp(self) -> None:
        root = tempfile.TemporaryDirectory()
        self.addCleanup(root.cleanup)
        self.yml = os.path.join(root.name, "config.yml")
        self.yaml = os.path.join(root.name, "config.yaml")

    def find(self, configured: str) -> str:
        with patch.dict(os.environ, {"CONFIG_FILE": configured}):
            return find_config_file()

    def touch(self, path: str) -> None:
        with open(path, "w"):
            pass

    def test_the_configured_file_wins(self) -> None:
        self.touch(self.yml)
        self.touch(self.yaml)
        self.assertEqual(self.find(self.yml), self.yml)
        self.assertEqual(self.find(self.yaml), self.yaml)

    def test_falls_back_to_the_other_extension(self) -> None:
        self.touch(self.yaml)
        self.assertEqual(self.find(self.yml), self.yaml)

        os.remove(self.yaml)
        self.touch(self.yml)
        self.assertEqual(self.find(self.yaml), self.yml)

    def test_a_new_install_gets_the_configured_path(self) -> None:
        self.assertEqual(self.find(self.yml), self.yml)
