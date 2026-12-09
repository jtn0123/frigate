"""Check the real Android catalog, settings pins, and outdated.sh in the full checkout.

These read files under fork/android/ that fork/Dockerfile.test does not copy
into the thin backend coverage image, so this module stays out of targets.sh's
py_script_tests and runs in the host scripts gate (like test_build_scripts.py).
"""

import shutil
import subprocess
import tempfile
import tomllib
import unittest
from pathlib import Path

import android_outdated as outdated

ANDROID_OUTDATED_SH = (
    Path(__file__).resolve().parents[1] / "android" / "scripts" / "outdated.sh"
)


class TestAndroidCheckoutScripts(unittest.TestCase):
    def test_real_android_catalog_and_settings_pins_all_have_version_keys(self):
        with outdated.CATALOG.open("rb") as source:
            catalog = tomllib.load(source)
        settings_text = outdated.SETTINGS.read_text(encoding="utf-8")
        entries = list(outdated.pins(catalog, settings_text))
        self.assertTrue(entries)
        aliases = {alias: (module, pin) for alias, module, pin in entries}
        self.assertIn("guava-android", aliases)
        self.assertIn("guava-jre", aliases)
        self.assertIn("settings logback-classic", aliases)
        self.assertEqual(
            aliases["settings logback-classic"][0], "ch.qos.logback:logback-classic"
        )
        for alias, module, pin in entries:
            with self.subTest(alias=alias, module=module, pin=pin):
                self.assertIsNotNone(outdated.version_key(pin))

    def test_outdated_script_fails_before_uv_when_osv_scanner_is_missing(self):
        dirname = shutil.which("dirname")
        self.assertIsNotNone(dirname)
        assert dirname is not None
        with tempfile.TemporaryDirectory() as directory:
            fake_bin = Path(directory)
            (fake_bin / "dirname").symlink_to(dirname)
            uv_marker = fake_bin / "uv-ran"
            uv = fake_bin / "uv"
            uv.write_text(f"#!/bin/sh\necho ran > {uv_marker}\nexit 0\n")
            uv.chmod(0o755)
            result = subprocess.run(
                ["/bin/bash", str(ANDROID_OUTDATED_SH)],
                env={"PATH": str(fake_bin)},
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertFalse(uv_marker.exists())
        self.assertEqual(result.returncode, 1)
        self.assertIn("osv-scanner is required", result.stderr)

    def test_outdated_script_preserves_catalog_exit_status(self):
        dirname = shutil.which("dirname")
        self.assertIsNotNone(dirname)
        assert dirname is not None
        with tempfile.TemporaryDirectory() as directory:
            fake_bin = Path(directory)
            (fake_bin / "dirname").symlink_to(dirname)
            for name, code in [("osv-scanner", 0), ("uv", 2), ("python3", 0)]:
                stub = fake_bin / name
                stub.write_text(f"#!/bin/sh\nexit {code}\n")
                stub.chmod(0o755)
            result = subprocess.run(
                ["/bin/bash", str(ANDROID_OUTDATED_SH)],
                env={"PATH": str(fake_bin)},
                capture_output=True,
                text=True,
                check=False,
            )
        self.assertEqual(result.returncode, 2)


if __name__ == "__main__":
    unittest.main()
