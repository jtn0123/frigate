"""Tests for release.sh and install.sh against a fake Gradle build.

Each test copies the scripts into a throwaway git repository whose gradlew
and apksigner stubs mimic AGP and the SDK, so no SDK, device or signing key
is used.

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
SIGNING_VARS = (
    "FRIGATE_RELEASE_KEYSTORE",
    "FRIGATE_RELEASE_KEYSTORE_PASSWORD",
    "FRIGATE_RELEASE_KEY_ALIAS",
    "FRIGATE_RELEASE_KEY_PASSWORD",
)
RELEASE_CERT_SHA256 = "a" * 64
DEBUG_CERT_SHA256 = "b" * 64

# Writes what assembleRelease leaves in app/build/outputs, as AGP formats it.
# FAKE_GRADLE=fail fails the build; FAKE_GRADLE=no-mapping skips R8's mapping.
# FAKE_RELEASE_KEY=set stands for the four FRIGATE_RELEASE_* values, which the
# real build reads from Gradle properties or the environment; without it,
# -Pfrigate.requireReleaseKey=true stops the build as build.gradle.kts does.
GRADLEW = """#!/bin/sh
echo "$@" >> gradle-calls
[ "$FAKE_GRADLE" = fail ] && exit 1
case " $* " in
  *" -Pfrigate.requireReleaseKey=true "*)
    if [ "$FAKE_RELEASE_KEY" != set ]; then
      echo "Release signing is required (--require-release-key) but none of [FRIGATE_RELEASE_KEYSTORE] is set" >&2
      exit 1
    fi ;;
esac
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

# Mimics `apksigner verify --print-certs` output, including a JVM warning on stderr.
# The APK carries the release certificate when FAKE_RELEASE_KEY=set and the
# debug keystore's otherwise; FAKE_CERT=debug or release overrides that.
# FAKE_APKSIGNER=fail exits nonzero; FAKE_APKSIGNER=no-digest omits the SHA-256 line.
APKSIGNER = f"""#!/bin/sh
echo "$@" >> "$APKSIGNER_LOG"
echo "WARNING: restricted method note on stderr" >&2
[ "$FAKE_APKSIGNER" = fail ] && exit 1
cert="$FAKE_CERT"
if [ -z "$cert" ]; then
  if [ "$FAKE_RELEASE_KEY" = set ]; then cert=release; else cert=debug; fi
fi
if [ "$cert" = release ]; then
  dn="CN=Frigate Viewer"
  digest="{RELEASE_CERT_SHA256.upper()}"
else
  dn="C=US, O=Android, CN=Android Debug"
  digest="{DEBUG_CERT_SHA256}"
fi
[ "$FAKE_APKSIGNER" = no-digest ] && {{ echo "Signer #1 certificate DN: $dn"; exit 0; }}
if [ "$FAKE_APKSIGNER" = v2-format ]; then
  echo "V2 Signer: certificate DN: $dn"
  echo "V2 Signer: certificate SHA-256 digest: $digest"
  echo "V2 Signer: certificate SHA-1 digest: 0000000000000000000000000000000000000000"
else
  echo "Signer #1 certificate DN: $dn"
  echo "Signer #1 certificate SHA-256 digest: $digest"
  echo "Signer #1 certificate SHA-1 digest: 0000000000000000000000000000000000000000"
fi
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
        self.root = root
        self.repo = root / "android"
        self.releases = root / "releases"
        self.sdk = root / "sdk"
        bin_dir = root / "bin"
        (self.repo / "scripts").mkdir(parents=True)
        (self.sdk / "build-tools" / "37.0.0").mkdir(parents=True)
        bin_dir.mkdir()
        for name in ("release.sh", "install.sh"):
            shutil.copy(SCRIPTS / name, self.repo / "scripts" / name)
        self.executable(self.repo / "gradlew", GRADLEW)
        self.executable(self.sdk / "build-tools" / "37.0.0" / "apksigner", APKSIGNER)
        self.executable(bin_dir / "adb", ADB)
        (self.repo / ".gitignore").write_text("app/build/\ngradle-calls\n")
        (self.repo / "source.txt").write_text("v1")
        self.env = {
            **os.environ,
            **GIT_ENV,
            "PATH": f"{bin_dir}{os.pathsep}{os.environ['PATH']}",
            "HOME": str(root / "home"),
            "JAVA_HOME": str(root / "jdk"),
            "ANDROID_HOME": str(self.sdk),
            "FRIGATE_ANDROID_RELEASE_DIR": str(self.releases),
            "ADB_LOG": str(root / "adb-calls"),
            "APKSIGNER_LOG": str(root / "apksigner-calls"),
        }
        for var in (
            *SIGNING_VARS,
            "XDG_DATA_HOME",
            "ANDROID_SDK_ROOT",
            "FAKE_GRADLE",
            "FAKE_APKSIGNER",
            "FAKE_RELEASE_KEY",
            "FAKE_CERT",
        ):
            self.env.pop(var, None)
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

    def run_script(
        self, *args: str, unset: tuple[str, ...] = (), **env: str
    ) -> subprocess.CompletedProcess:
        run_env = {**self.env, **env}
        for key in unset:
            run_env.pop(key, None)
        return subprocess.run(
            [str(self.repo / "scripts" / args[0]), *args[1:]],
            cwd=self.repo,
            env=run_env,
            capture_output=True,
            text=True,
        )

    def release(self, *args: str, **env: str) -> Path:
        result = self.run_script("release.sh", *args, **env)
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
                "signing": "debug",
                "signingCertSha256": DEBUG_CERT_SHA256,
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
        apksigner_calls = Path(self.env["APKSIGNER_LOG"]).read_text()
        self.assertEqual(
            "verify --print-certs app/build/outputs/apk/release/app-release.apk\n",
            apksigner_calls,
        )

    def test_a_release_key_from_gradle_properties_is_recorded(self) -> None:
        # The README keeps the values in ~/.gradle/gradle.properties, which
        # only Gradle reads: the environment has none of them.
        kept = self.release(FAKE_RELEASE_KEY="set")

        metadata = self.metadata(kept)
        self.assertEqual("release", metadata["signing"])
        self.assertEqual(RELEASE_CERT_SHA256, metadata["signingCertSha256"])

    def test_release_signing_records_release_mode_and_never_leaks_values(self) -> None:
        signing_env = {
            "FRIGATE_RELEASE_KEYSTORE": "/secret/path/test-release.jks",
            "FRIGATE_RELEASE_KEYSTORE_PASSWORD": "secret-store-password",
            "FRIGATE_RELEASE_KEY_ALIAS": "secret-key-alias",
            "FRIGATE_RELEASE_KEY_PASSWORD": "secret-key-password",
        }
        result = self.run_script(
            "release.sh", "--require-release-key", FAKE_RELEASE_KEY="set", **signing_env
        )

        self.assertEqual(0, result.returncode, result.stderr)
        kept = Path(result.stdout.strip())
        metadata = self.metadata(kept)
        self.assertEqual("release", metadata["signing"])
        self.assertEqual(RELEASE_CERT_SHA256, metadata["signingCertSha256"])
        self.assertEqual(
            "-q :app:assembleRelease -Pfrigate.requireReleaseKey=true\n",
            (self.repo / "gradle-calls").read_text(),
        )
        raw_metadata = (kept / "metadata.properties").read_text()
        for secret in signing_env.values():
            self.assertNotIn(secret, result.stdout)
            self.assertNotIn(secret, result.stderr)
            self.assertNotIn(secret, raw_metadata)

    def test_require_release_key_stops_the_build_without_a_key(self) -> None:
        result = self.run_script("release.sh", "--require-release-key")

        self.assertNotEqual(0, result.returncode)
        self.assertEqual("", result.stdout)
        self.assertIn("--require-release-key", result.stderr)
        self.assertEqual(
            "-q :app:assembleRelease -Pfrigate.requireReleaseKey=true\n",
            (self.repo / "gradle-calls").read_text(),
        )
        self.assertFalse(self.releases.exists() and any(self.releases.iterdir()))

    def test_require_release_key_refuses_an_apk_signed_with_the_debug_key(
        self,
    ) -> None:
        result = self.run_script(
            "release.sh",
            "--require-release-key",
            FAKE_RELEASE_KEY="set",
            FAKE_CERT="debug",
        )

        self.assertEqual(2, result.returncode)
        self.assertEqual("", result.stdout)
        self.assertIn("signed with the debug key", result.stderr)
        self.assertEqual([], list(self.releases.iterdir()))

    def test_signing_is_read_from_the_apk_not_the_environment(self) -> None:
        # Variables in the environment do not make a build release-signed;
        # the certificate in the APK decides.
        kept = self.release(
            FRIGATE_RELEASE_KEYSTORE="/secret/store.jks", FAKE_CERT="debug"
        )

        metadata = self.metadata(kept)
        self.assertEqual("debug", metadata["signing"])
        self.assertEqual(DEBUG_CERT_SHA256, metadata["signingCertSha256"])

    def test_newest_build_tools_apksigner_is_selected(self) -> None:
        for older in ("9.0.0", "35.0.0"):
            folder = self.sdk / "build-tools" / older
            folder.mkdir(parents=True)
            self.executable(folder / "apksigner", "#!/bin/sh\nexit 99\n")

        kept = self.release()

        self.assertEqual(DEBUG_CERT_SHA256, self.metadata(kept)["signingCertSha256"])

    def test_apksigner_v2_signer_output_format_is_parsed(self) -> None:
        for cert, digest in (
            ("debug", DEBUG_CERT_SHA256),
            ("release", RELEASE_CERT_SHA256),
        ):
            with self.subTest(cert=cert):
                kept = self.release(FAKE_APKSIGNER="v2-format", FAKE_CERT=cert)

                metadata = self.metadata(kept)
                self.assertEqual(cert, metadata["signing"])
                self.assertEqual(digest, metadata["signingCertSha256"])

    def test_apksigner_failure_or_missing_digest_keeps_nothing(self) -> None:
        for mode in ("fail", "no-digest"):
            with self.subTest(mode=mode):
                result = self.run_script("release.sh", FAKE_APKSIGNER=mode)

                self.assertNotEqual(0, result.returncode)
                self.assertEqual("", result.stdout)
                self.assertEqual([], list(self.releases.iterdir()))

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

    def test_without_the_variable_the_copy_goes_to_local_share(self) -> None:
        result = self.run_script("release.sh", unset=("FRIGATE_ANDROID_RELEASE_DIR",))

        self.assertEqual(0, result.returncode, result.stderr)
        home = Path(self.env["HOME"]).resolve()
        expected = (
            home / ".local/share/frigate-android/releases" / f"9-{self.commit[:12]}"
        )
        self.assertEqual(expected, Path(result.stdout.strip()))
        self.assertTrue((expected / "mapping.txt").is_file())
        self.assertNotIn(".cache/frigate-android/releases", result.stderr)

    def test_xdg_data_home_sets_the_default_folder(self) -> None:
        xdg_data = self.root / "xdg-data"
        result = self.run_script(
            "release.sh",
            unset=("FRIGATE_ANDROID_RELEASE_DIR",),
            XDG_DATA_HOME=str(xdg_data),
        )

        self.assertEqual(0, result.returncode, result.stderr)
        expected = xdg_data / "frigate-android/releases" / f"9-{self.commit[:12]}"
        self.assertEqual(expected, Path(result.stdout.strip()))
        self.assertTrue((expected / "mapping.txt").is_file())

    def test_release_dir_overrides_xdg_data_home(self) -> None:
        xdg_data = self.root / "xdg-data"
        kept = self.release(XDG_DATA_HOME=str(xdg_data))

        self.assertEqual(self.releases / f"9-{self.commit[:12]}", kept)
        self.assertFalse(xdg_data.exists())

    def test_old_cache_folder_with_builds_prints_a_one_line_note_and_stays_untouched(
        self,
    ) -> None:
        old_dir = Path(self.env["HOME"]) / ".cache/frigate-android/releases"
        old_mapping = old_dir / "8-000000000000" / "mapping.txt"
        old_mapping.parent.mkdir(parents=True)
        old_mapping.write_text("old mapping\n")

        result = self.run_script("release.sh", unset=("FRIGATE_ANDROID_RELEASE_DIR",))

        self.assertEqual(0, result.returncode, result.stderr)
        new_dir = (
            Path(self.env["HOME"]).resolve() / ".local/share/frigate-android/releases"
        )
        self.assertEqual(new_dir / f"9-{self.commit[:12]}", Path(result.stdout.strip()))
        note_lines = [
            line
            for line in result.stderr.splitlines()
            if "older kept builds remain in" in line
        ]
        self.assertEqual(1, len(note_lines), result.stderr)
        self.assertIn(str(old_dir), note_lines[0])
        self.assertIn(str(new_dir), note_lines[0])
        self.assertEqual("old mapping\n", old_mapping.read_text())

    def test_empty_old_cache_folder_prints_no_note(self) -> None:
        old_dir = Path(self.env["HOME"]) / ".cache/frigate-android/releases"
        old_dir.mkdir(parents=True)

        result = self.run_script("release.sh", unset=("FRIGATE_ANDROID_RELEASE_DIR",))

        self.assertEqual(0, result.returncode, result.stderr)
        self.assertNotIn("older kept builds remain in", result.stderr)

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
        self.assertEqual("debug", self.metadata(kept)["signing"])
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
