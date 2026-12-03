"""Tests for release.sh and install.sh against a fake Gradle build.

Each test copies the scripts into a throwaway git repository whose gradlew
writes the release outputs AGP would, so no SDK, device or signing key is used.

python3 -m unittest discover -s scripts -p "test_*.py"   (from fork/android)
"""

import os
import re
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

SCRIPTS = Path(__file__).resolve().parent
GIT_ENV = {
    "GIT_AUTHOR_NAME": "Test",
    "GIT_AUTHOR_EMAIL": "test@example.com",
    "GIT_COMMITTER_NAME": "Test",
    "GIT_COMMITTER_EMAIL": "test@example.com",
    "GIT_CONFIG_GLOBAL": os.devnull,
    "GIT_CONFIG_NOSYSTEM": "1",
}
# Writes what assembleRelease leaves in app/build/outputs, as AGP formats it.
# FAKE_GRADLE=fail fails the build; FAKE_GRADLE=no-mapping skips R8's mapping.
GRADLEW = """#!/bin/sh
echo "$@" >> gradle-calls
[ "$FAKE_GRADLE" = fail ] && exit 1
mkdir -p app/build/outputs/apk/release app/build/outputs/mapping/release
printf 'apk built from %s' "$(cat source.txt)" > app/build/outputs/apk/release/app-release.apk
cat > app/build/outputs/apk/release/output-metadata.json <<'EOF'
{
  "version": 3,
  "artifactType": {
    "type": "APK",
    "kind": "Directory"
  },
  "applicationId": "com.jtn.frigateviewer",
  "variantName": "release",
  "elements": [
    {
      "type": "SINGLE",
      "filters": [],
      "attributes": [],
      "versionCode": 9,
      "versionName": "0.5.1",
      "outputFile": "app-release.apk"
    }
  ],
  "elementType": "File",
  "minSdkVersionForDexing": 26
}
EOF
[ "$FAKE_GRADLE" = no-mapping ] && exit 0
printf 'com.jtn.frigateviewer.A -> a:\\n' > app/build/outputs/mapping/release/mapping.txt
"""
# Answers install.sh's adb calls and records them.
ADB = """#!/bin/sh
echo "$@" >> "$ADB_LOG"
case "$*" in
  connect*) echo "connected to $2" ;;
  *dumpsys*) echo "    versionName=0.5.1" ;;
esac
"""


class ReleaseTest(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        root = Path(self._tmp.name).resolve()
        self.repo = root / "android"
        self.releases = root / "releases"
        bin_dir = root / "bin"
        (self.repo / "scripts").mkdir(parents=True)
        bin_dir.mkdir()
        for name in ("release.sh", "install.sh"):
            shutil.copy(SCRIPTS / name, self.repo / "scripts" / name)
        self.executable(self.repo / "gradlew", GRADLEW)
        self.executable(bin_dir / "adb", ADB)
        (self.repo / ".gitignore").write_text("app/build/\ngradle-calls\n")
        (self.repo / "source.txt").write_text("v1")
        self.env = {
            **os.environ,
            **GIT_ENV,
            "PATH": f"{bin_dir}{os.pathsep}{os.environ['PATH']}",
            "HOME": str(root / "home"),
            "JAVA_HOME": str(root / "jdk"),
            "FRIGATE_ANDROID_RELEASE_DIR": str(self.releases),
            "ADB_LOG": str(root / "adb-calls"),
        }
        self.env.pop("FAKE_GRADLE", None)
        self.git("init", "-q")
        self.git("add", ".")
        self.git("commit", "-q", "-m", "initial")
        self.commit = self.git("rev-parse", "HEAD")

    def tearDown(self) -> None:
        self._tmp.cleanup()

    @staticmethod
    def executable(path: Path, text: str) -> None:
        path.write_text(text)
        path.chmod(0o755)

    def git(self, *args: str) -> str:
        return subprocess.run(
            ["git", *args],
            cwd=self.repo,
            env=self.env,
            check=True,
            capture_output=True,
            text=True,
        ).stdout.strip()

    def run_script(self, *args: str, **env: str) -> subprocess.CompletedProcess:
        return subprocess.run(
            [str(self.repo / "scripts" / args[0]), *args[1:]],
            cwd=self.repo,
            env={**self.env, **env},
            capture_output=True,
            text=True,
        )

    def release(self, **env: str) -> Path:
        result = self.run_script("release.sh", **env)
        self.assertEqual(0, result.returncode, result.stderr)
        return Path(result.stdout.strip())

    @staticmethod
    def metadata(kept: Path) -> dict[str, str]:
        lines = (kept / "metadata.properties").read_text().splitlines()
        return dict(line.split("=", 1) for line in lines)

    def test_a_clean_build_is_kept_by_version_code_and_commit(self) -> None:
        kept = self.release()

        self.assertEqual(self.releases / f"9-{self.commit[:12]}", kept)
        outputs = self.repo / "app/build/outputs"
        for name, built in (
            ("app-release.apk", outputs / "apk/release/app-release.apk"),
            ("mapping.txt", outputs / "mapping/release/mapping.txt"),
        ):
            self.assertEqual(built.read_bytes(), (kept / name).read_bytes())
        metadata = self.metadata(kept)
        self.assertEqual(
            {
                "versionName": "0.5.1",
                "versionCode": "9",
                "commit": self.commit,
                "dirty": "false",
            },
            {k: v for k, v in metadata.items() if k != "buildTime"},
        )
        self.assertRegex(metadata["buildTime"], r"^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\dZ$")
        self.assertEqual(
            {"app-release.apk", "mapping.txt", "metadata.properties"},
            {p.name for p in kept.iterdir()},
        )
        calls = (self.repo / "gradle-calls").read_text()
        self.assertEqual("-q :app:assembleRelease\n", calls)

    def test_rebuilding_a_commit_replaces_its_copy(self) -> None:
        first = self.release()
        second = self.release()

        self.assertEqual(first, second)
        self.assertEqual(
            {"app-release.apk", "mapping.txt", "metadata.properties"},
            {p.name for p in second.iterdir()},
        )
        self.assertEqual([second], [p for p in self.releases.iterdir()])

    def test_uncommitted_changes_are_kept_apart_and_marked_dirty(self) -> None:
        clean = self.release()
        (self.repo / "source.txt").write_text("v2")

        result = self.run_script("release.sh")

        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("uncommitted changes", result.stderr)
        dirty = Path(result.stdout.strip())
        pattern = rf"9-{self.commit[:12]}-dirty-\d{{8}}T\d{{6}}Z"
        self.assertRegex(dirty.name, pattern)
        self.assertEqual("true", self.metadata(dirty)["dirty"])
        self.assertEqual(b"apk built from v2", (dirty / "app-release.apk").read_bytes())
        self.assertEqual(b"apk built from v1", (clean / "app-release.apk").read_bytes())

    def test_untracked_files_count_as_uncommitted(self) -> None:
        (self.repo / "New.kt").write_text("class New")

        kept = self.release()

        self.assertIn("-dirty-", kept.name)
        self.assertEqual("true", self.metadata(kept)["dirty"])

    def test_without_the_variable_the_copy_goes_to_the_cache(self) -> None:
        env = {k: v for k, v in self.env.items() if k != "FRIGATE_ANDROID_RELEASE_DIR"}
        result = subprocess.run(
            [str(self.repo / "scripts/release.sh")],
            cwd=self.repo,
            env=env,
            capture_output=True,
            text=True,
        )

        self.assertEqual(0, result.returncode, result.stderr)
        home = Path(self.env["HOME"]).resolve()
        expected = home / ".cache/frigate-android/releases" / f"9-{self.commit[:12]}"
        self.assertEqual(expected, Path(result.stdout.strip()))
        self.assertTrue((expected / "mapping.txt").is_file())

    def test_a_failed_build_or_a_missing_mapping_keeps_nothing(self) -> None:
        for mode in ("fail", "no-mapping"):
            with self.subTest(mode=mode):
                result = self.run_script("release.sh", FAKE_GRADLE=mode)

                self.assertNotEqual(0, result.returncode)
                self.assertEqual("", result.stdout)
                self.assertEqual([], list(self.releases.iterdir()))
        self.assertIn("mapping.txt", result.stderr)

    def test_a_directory_inside_the_repository_is_refused(self) -> None:
        inside = self.repo / "kept"

        result = self.run_script("release.sh", FRIGATE_ANDROID_RELEASE_DIR=str(inside))

        self.assertEqual(2, result.returncode)
        self.assertIn("outside the repository", result.stderr)
        self.assertFalse((self.repo / "gradle-calls").exists())

    def test_options_are_refused_with_the_usage(self) -> None:
        result = self.run_script("release.sh", "--no-build")

        self.assertEqual(2, result.returncode)
        self.assertIn("scripts/release.sh", result.stderr)
        self.assertFalse((self.repo / "gradle-calls").exists())

    def test_install_builds_through_release_and_installs_the_kept_apk(self) -> None:
        result = self.run_script("install.sh", "phone.test:5555")

        self.assertEqual(0, result.returncode, result.stderr)
        kept = self.releases / f"9-{self.commit[:12]}"
        self.assertIn(f"Kept with its R8 mapping in {kept}", result.stdout)
        self.assertIn("Installed versionName=0.5.1", result.stdout)
        installs = [
            line
            for line in Path(self.env["ADB_LOG"]).read_text().splitlines()
            if " install " in line
        ]
        expected = f"-s phone.test:5555 install --user 0 -r {kept}/app-release.apk"
        self.assertEqual([expected], installs)

    def test_install_without_a_build_keeps_nothing_new(self) -> None:
        self.release()
        shutil.rmtree(self.releases)

        result = self.run_script("install.sh", "phone.test:5555", "--no-build")

        self.assertEqual(0, result.returncode, result.stderr)
        self.assertFalse(self.releases.exists())
        log = Path(self.env["ADB_LOG"]).read_text()
        self.assertTrue(
            re.search(
                r"install --user 0 -r app/build/outputs/apk/release/app-release.apk$",
                log,
                re.M,
            ),
            log,
        )


if __name__ == "__main__":
    unittest.main()
