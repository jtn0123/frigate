"""Tests for publish-release.py with mocked gh and apksigner.

Each test runs in a throwaway git repository with fake apksigner and gh
executables on PATH so no real GitHub release, tag, SDK, or keystore is touched.

python3 -m unittest discover -s scripts -p "test_*.py"   (from fork/android)
"""

from __future__ import annotations

import hashlib
import json
import os
import shutil
import subprocess
import sys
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
PINNED_DEBUG_CERT_SHA256 = "a" * 64
UNPINNED_DEBUG_CERT_SHA256 = "b" * 64
UNPINNED_RELEASE_CERT_SHA256 = "c" * 64

APKSIGNER_STUB = f"""#!/bin/sh
echo "$@" >> "$APKSIGNER_LOG"
[ "$FAKE_APKSIGNER" = fail ] && {{ echo "signature invalid" >&2; exit 1; }}
cert="${{FAKE_CERT:-pinned_debug}}"
if [ "$cert" = pinned_debug ]; then
  dn="C=US, O=Android, CN=Android Debug"
  digest="{PINNED_DEBUG_CERT_SHA256.upper()}"
elif [ "$cert" = other_debug ]; then
  dn="C=US, O=Android, CN=Android Debug"
  digest="{UNPINNED_DEBUG_CERT_SHA256}"
elif [ "$cert" = other_release ]; then
  dn="CN=Frigate Viewer"
  digest="{UNPINNED_RELEASE_CERT_SHA256}"
else
  dn="CN=Frigate Viewer"
  digest="{PINNED_DEBUG_CERT_SHA256.upper()}"
fi
echo "V2 Signer: certificate DN: $dn"
echo "V2 Signer: certificate SHA-256 digest: $digest"
"""

AAPT2_STUB = """#!/bin/sh
echo "$@" >> "$AAPT2_LOG"
[ "$FAKE_AAPT2" = fail ] && { echo "aapt2 dump failed" >&2; exit 1; }
echo "package: name='com.jtn.frigateviewer' versionCode='14' versionName='0.10.0'"
if [ "$FAKE_AAPT2" = legacy_sdk ]; then
  echo "sdkVersion:'${FAKE_MIN_SDK:-29}'"
elif [ "$FAKE_AAPT2" != missing_sdk ]; then
  echo "minSdkVersion:'${FAKE_MIN_SDK:-29}'"
fi
echo "targetSdkVersion:'36'"
"""

APKANALYZER_STUB = """#!/bin/sh
if [ "$1" = "manifest" ] && [ "$2" = "min-sdk" ]; then
  [ "$FAKE_APKANALYZER" = fail ] && { echo "apkanalyzer failed" >&2; exit 1; }
  echo "${FAKE_MIN_SDK:-29}"
  exit 0
fi
exit 1
"""

GH_STUB = """#!/bin/sh
echo "$@" >> "$GH_LOG"
if [ "$1" = "release" ] && [ "$2" = "view" ]; then
  if [ "$FAKE_GH_AUTH_ERROR" = "1" ]; then
    echo "HTTP 401: Bad credentials" >&2
    exit 1
  fi
  if [ "$FAKE_REMOTE_EXISTS" = "1" ]; then
    echo "release found"
    exit 0
  fi
  echo "release not found" >&2
  exit 1
fi
if [ "$1" = "api" ]; then
  case "$2" in
    repos/*/commits/*)
      if [ "$FAKE_COMMIT_MISSING" = "1" ]; then
        echo "HTTP 404: No commit found for SHA" >&2
        exit 1
      fi
      echo '{"sha":"ok"}'
      exit 0
      ;;
    repos/*/git/ref/tags/*)
      if [ "$FAKE_REMOTE_TAG_EXISTS" = "1" ]; then
        echo '{"ref":"refs/tags/android-v0.10.0"}'
        exit 0
      fi
      echo "HTTP 404: Not Found" >&2
      exit 1
      ;;
  esac
fi
if [ "$1" = "release" ] && [ "$2" = "create" ]; then
  prev=""
  for arg in "$@"; do
    if [ "$prev" = "--notes-file" ]; then
      cp "$arg" "$GH_NOTES_CAPTURED"
    fi
    prev="$arg"
  done
  [ "$FAKE_GH_CREATE" = fail ] && exit 1
  echo "https://github.com/jtn0123/frigate/releases/tag/$3"
  exit 0
fi
exit 1
"""


class PublishReleaseTest(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        root = Path(self._tmp.name).resolve()
        self.root = root
        self.repo = root / "repo"
        self.android = self.repo / "fork/android"
        self.releases = root / "releases"
        self.sdk = root / "sdk"
        bin_dir = root / "bin"

        (self.android / "scripts").mkdir(parents=True)
        (self.android / "app").mkdir(parents=True)
        (self.repo / "fork/ledger").mkdir(parents=True)
        (self.sdk / "build-tools/37.0.0").mkdir(parents=True)
        bin_dir.mkdir()
        self.releases.mkdir()

        script_dst = self.android / "scripts/publish-release.py"
        shutil.copy(SCRIPTS / "publish-release.py", script_dst)
        script_dst.chmod(0o755)

        (self.android / "release-cert.sha256").write_text(
            f"{PINNED_DEBUG_CERT_SHA256}\n"
        )
        (self.android / "app/build.gradle.kts").write_text(
            'defaultConfig {\n    minSdk = 29\n    versionCode = 14\n    versionName = "0.10.0"\n}\n'
        )
        (self.repo / "fork/ledger/AN75.md").write_text(
            "| AN75 | Android version | `fork/android/app/build.gradle.kts` | Release 0.9.0 | n/a |\n"
        )

        self.executable(self.sdk / "build-tools/37.0.0/apksigner", APKSIGNER_STUB)
        self.executable(self.sdk / "build-tools/37.0.0/aapt2", AAPT2_STUB)
        self.executable(bin_dir / "gh", GH_STUB)

        self.env = {
            **os.environ,
            **GIT_ENV,
            "PATH": f"{bin_dir}{os.pathsep}{os.environ['PATH']}",
            "HOME": str(root / "home"),
            "ANDROID_HOME": str(self.sdk),
            "FRIGATE_ANDROID_RELEASE_DIR": str(self.releases),
            "APKSIGNER_LOG": str(root / "apksigner-calls"),
            "AAPT2_LOG": str(root / "aapt2-calls"),
            "GH_LOG": str(root / "gh-calls"),
            "GH_NOTES_CAPTURED": str(root / "gh-notes.md"),
        }
        for var in (
            "ANDROID_SDK_ROOT",
            "XDG_DATA_HOME",
            "FAKE_APKSIGNER",
            "FAKE_AAPT2",
            "FAKE_APKANALYZER",
            "FAKE_MIN_SDK",
            "FAKE_CERT",
            "FAKE_REMOTE_EXISTS",
            "FAKE_REMOTE_TAG_EXISTS",
            "FAKE_COMMIT_MISSING",
            "FAKE_GH_AUTH_ERROR",
            "FAKE_GH_CREATE",
        ):
            self.env.pop(var, None)

        self.git("init", "-q")
        self.git("add", ".")
        self.git("commit", "-q", "-m", "AN75: baseline 0.9.0")
        self.git("tag", "android-v0.9.0")

        (self.repo / "fork/ledger/AN76.md").write_text(
            "| AN76 | android | `fork/android/...` | In-app GitHub updates | fork-only |\n"
        )
        (self.repo / "fork/ledger/AN77.md").write_text(
            "| AN77 | android | `fork/android/scripts/publish-release.py` | Release publish script | fork-only |\n"
        )
        self.git("add", ".")
        self.git("commit", "-q", "-m", "AN76/AN77: updater and publish script")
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

    def make_release_dir(
        self,
        name: str | None = None,
        version_code: int = 14,
        version_name: str = "0.10.0",
        dirty: bool = False,
        signing: str = "debug",
        commit: str | None = None,
        apk_bytes: bytes = b"signed-release-apk-bytes",
    ) -> Path:
        sha = commit if commit is not None else self.commit
        dir_name = name or f"{version_code}-{sha[:12]}"
        folder = self.releases / dir_name
        folder.mkdir(parents=True, exist_ok=True)
        (folder / "app-release.apk").write_bytes(apk_bytes)
        (folder / "mapping.txt").write_text("com.jtn.A -> a:\n")
        (folder / "metadata.properties").write_text(
            f"versionName={version_name}\n"
            f"versionCode={version_code}\n"
            f"commit={sha}\n"
            f"dirty={'true' if dirty else 'false'}\n"
            f"buildTime=2026-12-09T20:00:00Z\n"
            f"signing={signing}\n"
            f"signingCertSha256={PINNED_DEBUG_CERT_SHA256}\n"
        )
        return folder

    def run_publish(self, *args: str, **env: str) -> subprocess.CompletedProcess:
        run_env = {**self.env, **env}
        return subprocess.run(
            [sys.executable, str(self.android / "scripts/publish-release.py"), *args],
            cwd=self.android,
            env=run_env,
            capture_output=True,
            text=True,
        )

    def test_pinned_debug_cert_dry_run_is_accepted_and_never_creates_release(
        self,
    ) -> None:
        self.make_release_dir(version_code=13, version_name="0.9.1", signing="debug")
        newest = self.make_release_dir(
            version_code=14, version_name="0.10.0", signing="debug"
        )
        expected_sha = hashlib.sha256(b"signed-release-apk-bytes").hexdigest()

        result = self.run_publish(FAKE_CERT="pinned_debug")

        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("DRY RUN", result.stdout)
        self.assertIn(str(newest), result.stdout)
        self.assertIn("android-v0.10.0", result.stdout)
        self.assertIn(f"--target {self.commit}", result.stdout)
        self.assertIn("--latest=false", result.stdout)
        self.assertIn(expected_sha, result.stdout)
        self.assertIn("AN76: In-app GitHub updates", result.stdout)
        self.assertIn("AN77: Release publish script", result.stdout)
        self.assertLess(
            result.stdout.index("AN77: Release publish script"),
            result.stdout.index("AN76: In-app GitHub updates"),
        )
        self.assertNotIn("AN75:", result.stdout)
        self.assertFalse((newest / "release.json").exists())
        self.assertFalse((newest / "frigate-viewer-0.10.0.apk").exists())
        gh_log = (
            Path(self.env["GH_LOG"]).read_text()
            if Path(self.env["GH_LOG"]).exists()
            else ""
        )
        self.assertNotIn("release create", gh_log)

    def test_publish_requires_notes_file(self) -> None:
        release_dir = self.make_release_dir(signing="debug")

        result = self.run_publish(
            str(release_dir), "--publish", FAKE_CERT="pinned_debug"
        )

        self.assertEqual(2, result.returncode)
        self.assertIn("--notes-file", result.stderr)
        self.assertFalse((release_dir / "release.json").exists())
        self.assertFalse((release_dir / "frigate-viewer-0.10.0.apk").exists())
        gh_log = (
            Path(self.env["GH_LOG"]).read_text()
            if Path(self.env["GH_LOG"]).exists()
            else ""
        )
        self.assertNotIn("release create", gh_log)

    def test_publish_refuses_empty_notes_file(self) -> None:
        release_dir = self.make_release_dir(signing="debug")
        empty_notes = self.root / "empty-notes.md"
        empty_notes.write_text("   \n\n")

        result = self.run_publish(
            str(release_dir),
            "--publish",
            "--notes-file",
            str(empty_notes),
            FAKE_CERT="pinned_debug",
        )

        self.assertEqual(2, result.returncode)
        self.assertIn("empty", result.stderr.lower())

    def test_publish_writes_assets_passes_target_commit_and_excludes_mapping(
        self,
    ) -> None:
        release_dir = self.make_release_dir(signing="debug")
        notes_file = self.root / "release-notes.md"
        notes_file.write_text("What's new in 0.10.0:\n- In-app updates\n")
        expected_sha = hashlib.sha256(b"signed-release-apk-bytes").hexdigest()

        result = self.run_publish(
            str(release_dir),
            "--publish",
            "--notes-file",
            str(notes_file),
            FAKE_CERT="pinned_debug",
        )

        self.assertEqual(0, result.returncode, result.stderr)
        apk_copy = release_dir / "frigate-viewer-0.10.0.apk"
        manifest_path = release_dir / "release.json"
        self.assertTrue(apk_copy.is_file())
        self.assertEqual(b"signed-release-apk-bytes", apk_copy.read_bytes())
        manifest = json.loads(manifest_path.read_text())
        self.assertEqual(
            {
                "versionCode": 14,
                "versionName": "0.10.0",
                "apk": "frigate-viewer-0.10.0.apk",
                "sha256": expected_sha,
                "minSdk": 29,
            },
            manifest,
        )

        gh_calls = Path(self.env["GH_LOG"]).read_text().splitlines()
        create_calls = [line for line in gh_calls if line.startswith("release create ")]
        self.assertEqual(1, len(create_calls))
        create_cmd = create_calls[0]
        self.assertIn("android-v0.10.0", create_cmd)
        self.assertIn("--repo jtn0123/frigate", create_cmd)
        self.assertIn(f"--target {self.commit}", create_cmd)
        self.assertIn("--title Frigate Viewer 0.10.0 (Android)", create_cmd)
        self.assertIn("--latest=false", create_cmd)
        self.assertIn(str(apk_copy), create_cmd)
        self.assertIn(str(manifest_path), create_cmd)
        self.assertNotIn("mapping.txt", create_cmd)

        notes = Path(self.env["GH_NOTES_CAPTURED"]).read_text()
        self.assertEqual("What's new in 0.10.0:\n- In-app updates\n", notes)

    def test_dry_run_draft_uses_newest_first_short_titles_and_warns_above_2000_chars(
        self,
    ) -> None:
        (self.repo / "fork/ledger/C51.md").write_text(
            "| C51 | android | `fork/android/app/src/...` | "
            "Fix cancel progress race: long internal details that should not appear in the draft title | fork-only |\n"
        )
        (self.repo / "fork/ledger/B99.md").write_text(
            "| B99 | backend | `frigate/api/app.py` | Server-only change | fork-only |\n"
        )
        self.git("add", ".")
        self.git("commit", "-q", "-m", "C51: cancel race fix")
        newer_commit = self.git("rev-parse", "HEAD")

        release_dir = self.make_release_dir(commit=newer_commit)
        result = self.run_publish(str(release_dir), FAKE_CERT="pinned_debug")

        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("- C51: Fix cancel progress race", result.stdout)
        self.assertNotIn("long internal details", result.stdout)
        self.assertNotIn("B99:", result.stdout)
        self.assertLess(
            result.stdout.index("- C51: Fix cancel progress race"),
            result.stdout.index("- AN77: Release publish script"),
        )
        self.assertLess(
            result.stdout.index("- AN77: Release publish script"),
            result.stdout.index("- AN76: In-app GitHub updates"),
        )
        self.assertEqual("", result.stderr)

        # Oversized notes (> 2000 chars) emit a warning on stderr for both custom and generated drafts.
        long_notes = self.root / "long-notes.md"
        long_notes.write_text("x" * 2001 + "\n")
        warn_res = self.run_publish(
            str(release_dir), "--notes-file", str(long_notes), FAKE_CERT="pinned_debug"
        )
        self.assertEqual(0, warn_res.returncode)
        self.assertIn("warning:", warn_res.stderr.lower())
        self.assertIn("2000", warn_res.stderr)

        for idx in range(30):
            (self.repo / f"fork/ledger/AN{200 + idx}.md").write_text(
                f"| AN{200 + idx} | android | `fork/android/app/src/A.kt` | "
                f"Short title number {idx:02d} describing a user visible improvement in detail | fork-only |\n"
            )
        self.git("add", ".")
        self.git("commit", "-q", "-m", "AN200-229: many android updates")
        many_commit = self.git("rev-parse", "HEAD")
        many_dir = self.make_release_dir(
            name=f"14-{many_commit[:12]}", commit=many_commit
        )
        draft_warn = self.run_publish(str(many_dir), FAKE_CERT="pinned_debug")
        self.assertEqual(0, draft_warn.returncode)
        self.assertIn("warning:", draft_warn.stderr.lower())
        self.assertIn("2000", draft_warn.stderr)

    def test_custom_notes_file_is_used(self) -> None:
        release_dir = self.make_release_dir()
        custom_notes = self.root / "custom-notes.md"
        custom_notes.write_text("Custom release notes body.\n")

        result = self.run_publish(
            str(release_dir), "--publish", "--notes-file", str(custom_notes)
        )

        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(
            "Custom release notes body.\n",
            Path(self.env["GH_NOTES_CAPTURED"]).read_text(),
        )

    def test_refuses_dirty_build_by_dir_name_or_metadata(self) -> None:
        dirty_name = self.make_release_dir(
            name=f"14-{self.commit[:12]}-dirty-20261209T200000Z"
        )
        res_name = self.run_publish(str(dirty_name))
        self.assertEqual(2, res_name.returncode)
        self.assertIn("dirty", res_name.stderr.lower())

        dirty_meta = self.make_release_dir(name=f"14-{self.commit[:12]}", dirty=True)
        res_meta = self.run_publish(str(dirty_meta))
        self.assertEqual(2, res_meta.returncode)
        self.assertIn("dirty", res_meta.stderr.lower())

    def test_refuses_unpinned_debug_cert(self) -> None:
        release_dir = self.make_release_dir(signing="debug")
        result = self.run_publish(str(release_dir), FAKE_CERT="other_debug")

        self.assertEqual(2, result.returncode)
        self.assertIn("unpinned debug-signed", result.stderr)

    def test_refuses_unpinned_release_cert(self) -> None:
        release_dir = self.make_release_dir(signing="release")
        result = self.run_publish(str(release_dir), FAKE_CERT="other_release")

        self.assertEqual(2, result.returncode)
        self.assertIn("SHA-256 mismatch", result.stderr)

    def test_refuses_commit_missing_on_remote(self) -> None:
        release_dir = self.make_release_dir()
        result = self.run_publish(str(release_dir), FAKE_COMMIT_MISSING="1")

        self.assertEqual(2, result.returncode)
        self.assertIn("not present on", result.stderr)

    def test_refuses_existing_local_or_remote_tag_and_fails_closed_on_gh_error(
        self,
    ) -> None:
        existing_local = self.make_release_dir(version_code=13, version_name="0.9.0")
        res_local = self.run_publish(str(existing_local))
        self.assertEqual(2, res_local.returncode)
        self.assertIn("already exists", res_local.stderr)

        fresh = self.make_release_dir(version_code=14, version_name="0.10.0")
        res_remote = self.run_publish(str(fresh), FAKE_REMOTE_EXISTS="1")
        self.assertEqual(2, res_remote.returncode)
        self.assertIn("already exists", res_remote.stderr)

        res_remote_tag = self.run_publish(str(fresh), FAKE_REMOTE_TAG_EXISTS="1")
        self.assertEqual(2, res_remote_tag.returncode)
        self.assertIn("already exists", res_remote_tag.stderr)

        res_auth = self.run_publish(str(fresh), FAKE_GH_AUTH_ERROR="1")
        self.assertEqual(2, res_auth.returncode)
        self.assertIn("Could not check whether release", res_auth.stderr)

    def test_refuses_invalid_version_name_or_commit_sha(self) -> None:
        bad_version = self.make_release_dir(name="14-badver", version_name="../evil")
        res_ver = self.run_publish(str(bad_version))
        self.assertEqual(2, res_ver.returncode)
        self.assertIn("Invalid versionName", res_ver.stderr)

        bad_commit = self.make_release_dir(name="14-badsha", commit="not-a-sha")
        res_sha = self.run_publish(str(bad_commit))
        self.assertEqual(2, res_sha.returncode)
        self.assertIn("40-char commit SHA", res_sha.stderr)

    def test_refuses_apksigner_failure(self) -> None:
        release_dir = self.make_release_dir()
        result = self.run_publish(str(release_dir), FAKE_APKSIGNER="fail")

        self.assertEqual(2, result.returncode)
        self.assertIn("apksigner failed", result.stderr)

    def test_rejects_expected_cert_file_override_flag(self) -> None:
        release_dir = self.make_release_dir()
        other_pin = self.root / "other.sha256"
        other_pin.write_text(f"{UNPINNED_RELEASE_CERT_SHA256}\n")

        result = self.run_publish(
            str(release_dir),
            "--expected-cert-file",
            str(other_pin),
            FAKE_CERT="other_release",
        )

        self.assertEqual(2, result.returncode)
        self.assertIn("unrecognized arguments", result.stderr)
        self.assertIn("--expected-cert-file", result.stderr)

    def test_reads_min_sdk_from_built_apk_instead_of_working_tree(self) -> None:
        release_dir = self.make_release_dir()
        # Mutate and even delete working-tree build.gradle.kts: minSdk must still come from the APK.
        (self.android / "app/build.gradle.kts").write_text(
            'defaultConfig {\n    minSdk = 21\n    versionCode = 14\n    versionName = "0.10.0"\n}\n'
        )
        res_diff = self.run_publish(
            str(release_dir), FAKE_CERT="pinned_debug", FAKE_MIN_SDK="31"
        )
        self.assertEqual(0, res_diff.returncode, res_diff.stderr)
        self.assertIn('"minSdk": 31', res_diff.stdout)

        (self.android / "app/build.gradle.kts").unlink()
        res_missing = self.run_publish(
            str(release_dir),
            FAKE_CERT="pinned_debug",
            FAKE_AAPT2="legacy_sdk",
            FAKE_MIN_SDK="30",
        )
        self.assertEqual(0, res_missing.returncode, res_missing.stderr)
        self.assertIn('"minSdk": 30', res_missing.stdout)

    def test_falls_back_to_apkanalyzer_when_aapt2_is_absent(self) -> None:
        release_dir = self.make_release_dir()
        (self.sdk / "build-tools/37.0.0/aapt2").unlink()
        analyzer = self.sdk / "cmdline-tools/latest/bin/apkanalyzer"
        analyzer.parent.mkdir(parents=True, exist_ok=True)
        self.executable(analyzer, APKANALYZER_STUB)

        result = self.run_publish(
            str(release_dir), FAKE_CERT="pinned_debug", FAKE_MIN_SDK="32"
        )
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn('"minSdk": 32', result.stdout)

    def test_refuses_aapt2_failure_or_missing_sdk_version(self) -> None:
        release_dir = self.make_release_dir()

        res_fail = self.run_publish(str(release_dir), FAKE_AAPT2="fail")
        self.assertEqual(2, res_fail.returncode)
        self.assertIn("aapt2 failed", res_fail.stderr)

        res_missing = self.run_publish(str(release_dir), FAKE_AAPT2="missing_sdk")
        self.assertEqual(2, res_missing.returncode)
        self.assertIn("sdkVersion", res_missing.stderr)

    def test_refuses_when_neither_aapt2_nor_apkanalyzer_is_found(self) -> None:
        release_dir = self.make_release_dir()
        (self.sdk / "build-tools/37.0.0/aapt2").unlink()
        git_bin = shutil.which("git")
        self.assertIsNotNone(git_bin)
        assert git_bin is not None
        minimal_path = os.pathsep.join(
            dict.fromkeys(
                [str(self.root / "bin"), str(Path(git_bin).parent), "/usr/bin", "/bin"]
            )
        )

        result = self.run_publish(
            str(release_dir),
            FAKE_CERT="pinned_debug",
            PATH=minimal_path,
        )
        self.assertEqual(2, result.returncode)
        self.assertIn("aapt2 or apkanalyzer", result.stderr)


if __name__ == "__main__":
    unittest.main()
