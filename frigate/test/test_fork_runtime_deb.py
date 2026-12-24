"""Tests for detector runtimes that ship inside a Debian package."""

import subprocess
import tempfile
from pathlib import Path
from unittest.mock import patch

from frigate.test.test_runtime_deps import RuntimeDepsTestCase, sha256
from frigate.util import runtime_deps
from frigate.util.runtime_deps import (
    ArchiveDest,
    ArchiveMapping,
    Artifact,
    ArtifactKind,
    RuntimeDependencyError,
    RuntimeManifest,
    ensure_installed,
)

WHEEL_NAME = "sdk-1.0-py3-none-any.whl"
WHEEL = b"the wheel"
CONTROL = """Package: sdk
Version: 1.0
Architecture: all
Maintainer: Test <test@example.com>
Description: Test package
"""


def build_deb() -> bytes:
    """Build a real package holding a library, a tool and a wheel."""
    with tempfile.TemporaryDirectory() as tmp:
        root = Path(tmp) / "package"

        for name, content in {
            "DEBIAN/control": CONTROL.encode(),
            "usr/lib/libsdk.so.1": b"library",
            "usr/lib/other-arch/libsdk.so.1": b"other library",
            "usr/bin/sdk-tool": b"#!/bin/sh\n",
            f"usr/share/sdk/{WHEEL_NAME}": WHEEL,
            "etc/sdk.conf": b"belongs on the host",
        }.items():
            path = root / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(content)

        # dpkg-deb refuses other permissions, whatever the umask made of them
        (root / "DEBIAN").chmod(0o755)
        (root / "usr/bin/sdk-tool").chmod(0o755)
        (root / "usr/lib/libsdk.so").symlink_to("libsdk.so.1")
        output = Path(tmp) / "sdk.deb"
        subprocess.run(
            ["dpkg-deb", "--root-owner-group", "--build", str(root), str(output)],
            check=True,
            capture_output=True,
        )
        return output.read_bytes()


class TestDebArtifact(RuntimeDepsTestCase):
    @classmethod
    def setUpClass(cls) -> None:
        super().setUpClass()
        cls.deb = build_deb()

    def setUp(self) -> None:
        super().setUp()
        self.wheels: list[tuple[str, bytes]] = []

        def install_wheel(path: Path) -> None:
            self.wheels.append((path.name, path.read_bytes()))

        self.start(patch.object(runtime_deps, "_install_wheel", install_wheel))
        self.start(
            patch.object(runtime_deps.platform, "machine", return_value="x86_64")
        )

    def start(self, patcher) -> None:
        patcher.start()
        self.addCleanup(patcher.stop)

    def manifest(
        self,
        data: bytes | None = None,
        member: str = "sdk-*.whl",
        member_sha256: str = sha256(WHEEL),
    ) -> RuntimeManifest:
        data = self.deb if data is None else data
        manifest = RuntimeManifest(
            name="test",
            version="1.0",
            artifacts=(
                Artifact(
                    url="https://example.com/sdk.deb",
                    sha256=sha256(data),
                    kind=ArtifactKind.deb,
                    mappings=(
                        ArchiveMapping(
                            "./usr/lib/", ArchiveDest.lib, include=("libsdk.so*",)
                        ),
                        ArchiveMapping("./usr/bin/", ArchiveDest.bin),
                        ArchiveMapping(
                            "./etc/", ArchiveDest.lib, machines=("aarch64",)
                        ),
                    ),
                    member=member,
                    member_sha256=member_sha256,
                ),
            ),
        )
        self.preseed(manifest, data)
        return manifest

    def test_installs_the_mapped_files_and_the_wheel(self) -> None:
        ensure_installed(self.manifest())

        self.assertEqual((self.base / "lib/libsdk.so").read_bytes(), b"library")
        self.assertTrue((self.base / "lib/libsdk.so").is_symlink())
        self.assertTrue((self.base / "bin/sdk-tool").stat().st_mode & 0o100)
        self.assertEqual(self.wheels, [(WHEEL_NAME, WHEEL)])

    def test_leaves_files_for_the_host_and_other_machines_alone(self) -> None:
        ensure_installed(self.manifest())

        self.assertEqual(list(self.base.rglob("sdk.conf")), [])

    def test_a_package_without_the_expected_wheel_is_refused(self) -> None:
        with self.assertRaisesRegex(RuntimeDependencyError, "does not contain"):
            ensure_installed(self.manifest(member="missing-*.whl"))

        self.assertEqual(self.wheels, [])

    def test_a_wheel_with_another_checksum_is_never_installed(self) -> None:
        with self.assertRaisesRegex(RuntimeDependencyError, "Checksum mismatch"):
            ensure_installed(self.manifest(member_sha256="0" * 64))

        self.assertEqual(self.wheels, [])

    def test_a_package_that_does_not_unpack_is_an_error(self) -> None:
        with self.assertRaises(RuntimeDependencyError):
            ensure_installed(self.manifest(data=b"not a package"))

        self.assertEqual(self.wheels, [])

    def test_a_missing_dpkg_deb_is_named(self) -> None:
        with (
            patch.object(
                runtime_deps.subprocess, "Popen", side_effect=FileNotFoundError
            ),
            self.assertRaisesRegex(RuntimeDependencyError, "dpkg-deb is required"),
        ):
            ensure_installed(self.manifest())
