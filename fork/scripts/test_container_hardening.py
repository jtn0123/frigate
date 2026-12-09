"""Container hardening kept from upstream's phase 1 (E36, see fork/HARDENING.md)."""

import re
import shlex
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]

# The image-build scripts that download artifacts. Each download must be
# checked against a pinned sha256 digest before anything installs or runs it.
VERIFIED_SCRIPTS = (
    "docker/main/build_intel_media_driver.sh",
    "docker/main/build_nginx.sh",
    "docker/main/build_pysqlite3.sh",
    "docker/main/build_sqlite_vec.sh",
    "docker/main/install_deps.sh",
    "docker/main/install_s6_overlay.sh",
    "docker/main/install_tempio.sh",
    "docker/main/install_hailort.sh",
    "docker/main/install_memryx.sh",
)
# Named, reasoned exceptions for unverified network installs in docker/main/*.sh.
# Every curl, wget, download_https and git clone must be verified (no exceptions).
# Keyed by (repo-relative script path, stripped command line).
UNPINNED_EXCEPTIONS: dict[tuple[str, str], str] = {
    (
        "docker/main/install_memryx.sh",
        "pip3 install --only-binary=:all: -r /opt/mx_accl_frigate/freeze",
    ): (
        "Runs in the deps stage against /opt/mx_accl_frigate/freeze from the "
        "SHA-256-verified MemryX v2.1.0 zip; hash-pinning requires a fork-maintained "
        "multi-arch lockfile for MemryX's loose ~= ranges that conflict with the "
        "runtime lock."
    ),
}
DOCKERFILES = ("docker/main/Dockerfile", "docker/rocm/Dockerfile")
DIGEST = re.compile(r"[0-9a-f]{64}")
COMMIT_SHA = re.compile(r"[0-9a-f]{40}")
CHECK = re.compile(r'^echo "(?P<digest>\S+)  (?P<path>\S+)" \| sha256sum -c -$')
# a curl or wget invocation, as opposed to the package names in apt-get install
DOWNLOAD_COMMAND = re.compile(r"(?:^RUN|&&|;|\||\()\s*(?:curl|wget)\s")
RAW_SHELL_DOWNLOAD = re.compile(r"(?:^|[;&|(]\s*)(?:curl|wget)\s")
GIT_CLONE = re.compile(r"(?:^|[;&|(]\s*)git\s+clone\b")
GIT_CHECKOUT = re.compile(r'^git\s+checkout\s+"?(?P<ref>[^"\s]+)"?$')
PIP_REQUIREMENTS_INSTALL = re.compile(r"^pip3?\s+install\b.*\s-r\s")
LOOKUP = re.compile(r"^\$\{(?P<map>[a-z0-9_]+)\[\$\{(?P<key>[A-Za-z_]+)\}\]\}$")
VAR_REF = re.compile(r"^\$\{(?P<name>[A-Z0-9_]+)\}$")


def string_vars(text: str) -> dict[str, str]:
    """Parse simple double-quoted variable assignments in a shell script."""
    return dict(re.findall(r'^\s*([A-Z0-9_]+)="([^"$`\\]*)"$', text, re.MULTILINE))


def joined_lines(path: str) -> list[str]:
    """Read a script or Dockerfile with continuation lines joined and stripped."""
    text = (ROOT / path).read_text().replace("\\\n", " ")
    return [line.strip() for line in text.splitlines()]


def checksum_maps(text: str) -> dict[str, dict[str, str]]:
    """Parse every `declare -A <name>=( ["key"]="value" ... )` block."""
    maps: dict[str, dict[str, str]] = {}
    for match in re.finditer(
        r"declare -A (\w+)=\(\n(.*?)\n\s*\)", text, re.MULTILINE | re.DOTALL
    ):
        entries = re.findall(r'^\s*\["([^"]+)"\]="([^"]*)"$', match[2], re.MULTILINE)
        keys = [key for key, _ in entries]
        if len(keys) != len(set(keys)):
            raise AssertionError(f"duplicate key in {match[1]}")
        maps[match[1]] = dict(entries)
    return maps


def download_target(command: str) -> str | None:
    """Return the file a `download_https` call writes, or None for a variable URL."""
    tokens = shlex.split(command, posix=False)
    if "--output" in tokens:
        return tokens[tokens.index("--output") + 1].strip('"')
    url = next(token.strip('"') for token in tokens if "://" in token or "$" in token)
    return None if url.startswith("$") else url.rsplit("/", 1)[1]


class TestBuildDownloadsArePinned(unittest.TestCase):
    def test_every_download_is_followed_by_its_digest_check(self):
        all_scripts = sorted(
            path.relative_to(ROOT).as_posix()
            for path in (ROOT / "docker/main").glob("*.sh")
        )
        self.assertTrue(set(VERIFIED_SCRIPTS) <= set(all_scripts))
        used_exceptions: set[tuple[str, str]] = set()
        for key, reason in UNPINNED_EXCEPTIONS.items():
            self.assertTrue(reason.strip(), f"Exception {key} needs a reason")

        for path in all_scripts:
            text = (ROOT / path).read_text()
            maps = checksum_maps(text)
            variables = string_vars(text)
            lines = [
                line for line in joined_lines(path) if line and not line.startswith("#")
            ]
            downloads = 0
            for index, line in enumerate(lines):
                if (path, line) in UNPINNED_EXCEPTIONS:
                    used_exceptions.add((path, line))
                    continue

                if RAW_SHELL_DOWNLOAD.search(line):
                    # Only the download_https() helper body may call curl directly.
                    self.assertEqual(
                        line,
                        "curl --proto '=https' --proto-redir '=https' -fsSL \"$@\"",
                        f"{path}: unverified raw download: {line}",
                    )
                    continue

                if GIT_CLONE.search(line):
                    with self.subTest(path=path, clone=line):
                        checkout_ref = None
                        for follow in lines[index + 1 : index + 5]:
                            match = GIT_CHECKOUT.match(follow)
                            if match is not None:
                                checkout_ref = match["ref"]
                                break
                        self.assertIsNotNone(
                            checkout_ref,
                            f"{path}: git clone must be followed by a commit-pinned git checkout",
                        )
                        var = VAR_REF.match(checkout_ref or "")
                        resolved = (
                            variables.get(var["name"], "")
                            if var is not None
                            else checkout_ref
                        )
                        self.assertRegex(
                            resolved or "",
                            f"^{COMMIT_SHA.pattern}$",
                            f"{path}: git checkout must pin a 40-hex commit SHA, got {checkout_ref!r}",
                        )
                    continue

                if PIP_REQUIREMENTS_INSTALL.match(line):
                    with self.subTest(path=path, pip=line):
                        self.assertIn(
                            "--require-hashes",
                            line,
                            f"{path}: pip -r install must use --require-hashes or be an explicit exception",
                        )
                    continue

                if not line.startswith("download_https "):
                    continue
                downloads += 1
                with self.subTest(path=path, download=line):
                    self.assertLess(
                        index + 1,
                        len(lines),
                        "download must be followed by a sha256sum check",
                    )
                    check = CHECK.match(lines[index + 1])
                    self.assertIsNotNone(check, "the next line must verify it")
                    digest = check["digest"]
                    lookup = LOOKUP.match(digest)
                    var = VAR_REF.match(digest)
                    if lookup is not None:
                        self.assertIn(lookup["map"], maps)
                    elif var is not None:
                        self.assertIn(var["name"], variables)
                        self.assertRegex(variables[var["name"]], f"^{DIGEST.pattern}$")
                    else:
                        self.assertRegex(digest, f"^{DIGEST.pattern}$")
                    target = download_target(line)
                    if target is not None:
                        self.assertEqual(check["path"], target)
            if path in VERIFIED_SCRIPTS:
                with self.subTest(path=path):
                    self.assertGreater(downloads, 0, "no downloads found")

        # A stale exception must be removed, not left to excuse a future change.
        self.assertEqual(used_exceptions, set(UNPINNED_EXCEPTIONS))

    def test_intel_graphics_key_digest_matches_across_scripts(self):
        deps = string_vars((ROOT / "docker/main/install_deps.sh").read_text())
        media = string_vars(
            (ROOT / "docker/main/build_intel_media_driver.sh").read_text()
        )
        self.assertRegex(
            deps.get("INTEL_GRAPHICS_GPG_SHA256", ""), f"^{DIGEST.pattern}$"
        )
        self.assertEqual(
            deps["INTEL_GRAPHICS_GPG_SHA256"],
            media.get("INTEL_GRAPHICS_GPG_SHA256"),
        )

    def test_checksum_maps_hold_only_sha256_digests(self):
        for path in VERIFIED_SCRIPTS:
            for name, entries in checksum_maps((ROOT / path).read_text()).items():
                for key, value in entries.items():
                    with self.subTest(path=path, map=name, key=key):
                        self.assertRegex(value, f"^{DIGEST.pattern}$")

    def test_arch_keyed_digests_cover_both_architectures(self):
        expected = {
            "s6_checksums": {"noarch", "x86_64", "aarch64"},
            "tempio_checksums": {"amd64", "aarch64"},
            "hailort_checksums": {"amd64", "arm64", "x86_64", "aarch64"},
            "edgetpu_checksums": {"amd64", "arm64"},
            "yq_checksums": {"amd64", "arm64"},
        }
        found: dict[str, set[str]] = {}
        for path in VERIFIED_SCRIPTS:
            for name, entries in checksum_maps((ROOT / path).read_text()).items():
                found[name] = set(entries)
        for name, keys in expected.items():
            with self.subTest(map=name):
                self.assertEqual(found.get(name), keys)

    def test_every_intel_deb_has_exactly_one_digest(self):
        text = (ROOT / "docker/main/install_deps.sh").read_text()
        digests = checksum_maps(text)["intel_checksums"]
        fetched = re.findall(r"^\s*fetch_intel_deb (https://\S+)$", text, re.MULTILINE)
        names = [url.rsplit("/", 1)[1] for url in fetched]
        self.assertEqual(len(names), 13)
        self.assertEqual(sorted(names), sorted(digests))
        # the helper is the only remaining Intel download, and it verifies
        self.assertNotRegex(text, r"(?m)^\s*download_https --remote-name https://")

    def test_image_and_runtime_installers_pin_the_same_artifacts(self):
        # The image bakes HailoRT and MemryX in; the runtime installer can fetch
        # them again. A version bump in one place must not leave the other behind.
        pairs = (
            ("docker/main/install_hailort.sh", "frigate/detectors/plugins/hailo.py"),
            ("docker/main/install_memryx.sh", "frigate/detectors/plugins/memryx.py"),
        )
        for script, manifest in pairs:
            with self.subTest(script=script):
                image = set(DIGEST.findall((ROOT / script).read_text()))
                runtime = set(DIGEST.findall((ROOT / manifest).read_text()))
                self.assertTrue(image)
                self.assertEqual(image, runtime)


class TestDockerfileDownloadsArePinned(unittest.TestCase):
    def instructions(self, path: str) -> list[str]:
        """Return the Dockerfile's instructions, one joined line each."""
        return [
            line
            for line in joined_lines(path)
            if line and not line.startswith("#") and re.match(r"^[A-Z]+ ", line)
        ]

    def test_remote_add_sources_carry_a_checksum(self):
        for path in DOCKERFILES:
            for line in self.instructions(path):
                if line.startswith("ADD ") and "https://" in line:
                    with self.subTest(path=path, add=line):
                        self.assertRegex(line, rf"--checksum=sha256:{DIGEST.pattern}\s")

    def test_run_downloads_are_verified_in_the_same_step(self):
        for path in DOCKERFILES:
            for line in self.instructions(path):
                if line.startswith("RUN ") and DOWNLOAD_COMMAND.search(line):
                    with self.subTest(path=path, run=line):
                        self.assertIn("| sha256sum -c -", line)


class TestRuntimeHardening(unittest.TestCase):
    def test_nginx_does_not_disclose_its_version(self):
        conf = (ROOT / "docker/main/rootfs/usr/local/nginx/conf/nginx.conf").read_text()
        http = conf[conf.index("http {") :]
        self.assertIn("server_tokens off;", http[: http.index("server {")])

    def test_generated_tls_key_is_private(self):
        run = (ROOT / "docker/main/rootfs/etc/s6-overlay/s6-rc.d/nginx/run").read_text()
        branch = run[run.index("Generating a self signed certificate") :]
        branch = branch[: branch.index("\nfi\n")]
        generate = branch.index("openssl req ")
        key = branch.index('chmod 600 "$letsencrypt_path/privkey.pem"')
        cert = branch.index('chmod 644 "$letsencrypt_path/fullchain.pem"')
        self.assertLess(generate, key)
        self.assertLess(generate, cert)


if __name__ == "__main__":
    unittest.main()
