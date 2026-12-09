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
# Every shell-level curl, wget, download_https, git clone, pip install with
# -r/URL, and inline Python urllib/requests fetch must be verified or listed.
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
INTEL_KEY_FINGERPRINTS = {
    "E0258B57D9C442D5DB1855C271740E4DE392BFE3",
    "4E9EFCDEF82800256C1E7C64B02DB9BD8C321DCB",
}
DOCKERFILES = ("docker/main/Dockerfile", "docker/rocm/Dockerfile")
DIGEST = re.compile(r"[0-9a-f]{64}")
COMMIT_SHA = re.compile(r"[0-9a-f]{40}")
GPG_FPR = re.compile(r"[0-9A-F]{40}")
CHECK = re.compile(r'^echo "(?P<digest>\S+)  (?P<path>\S+)" \| sha256sum -c -$')
GPG_CHECK = re.compile(r"^gpg --show-keys --with-colons (?P<path>\S+) \| awk -F: '$")
# a curl or wget invocation, as opposed to the package names in apt-get install
DOWNLOAD_COMMAND = re.compile(r"(?:^RUN|&&|;|\||\()\s*(?:curl|wget)\s")
SHELL_COMPOUND = re.compile(r"[;&|`]|(?:\$\()")
APT_INSTALL_ONLY = re.compile(
    r"^apt-get\s+(?:-[A-Za-z0-9-]+\s+)*(?:install|build-dep)\b"
)
CURL_OR_WGET = re.compile(r"\b(?:curl|wget)\b")
DOWNLOAD_HELPER_WORD = re.compile(r"\bdownload_https\b")
DOWNLOAD_HELPER_BODY = "curl --proto '=https' --proto-redir '=https' -fsSL \"$@\""
GIT_CLONE = re.compile(r"\bgit\s+clone\b")
GIT_CHECKOUT = re.compile(r'^git\s+checkout\s+"?(?P<ref>[^"\s]+)"?$')
PIP_INSTALL = re.compile(r"\b(?:pip3?|python3?\s+-m\s+pip)\s+install\b")
PIP_REMOTE_OR_REQ = re.compile(r"(?:\s(?:-r|--requirement)(?:\s|=)|https?://|git\+)")
PYTHON_FETCH = re.compile(
    r"\b(?:urllib\.request|urllib2|http\.client|requests\.(?:get|post|request|Session))\b"
)
LOOKUP = re.compile(r"^\$\{(?P<map>[a-z0-9_]+)\[\$\{(?P<key>[A-Za-z_]+)\}\]\}$")
VAR_REF = re.compile(r"^\$\{(?P<name>[A-Z0-9_]+)\}$")


def string_vars(text: str) -> dict[str, str]:
    """Parse simple double-quoted variable assignments in a shell script."""
    return dict(re.findall(r'^\s*([A-Z0-9_]+)="([^"$`\\]*)"$', text, re.MULTILINE))


def joined_text_lines(text: str) -> list[str]:
    """Split script text with continuation lines joined and stripped."""
    return [line.strip() for line in text.replace("\\\n", " ").splitlines()]


def joined_lines(path: str) -> list[str]:
    """Read a script or Dockerfile with continuation lines joined and stripped."""
    return joined_text_lines((ROOT / path).read_text())


def _is_pure_apt_install(line: str) -> bool:
    """True when line is a plain apt-get install/build-dep package list."""
    code = line.split(" #", 1)[0]
    return (
        APT_INSTALL_ONLY.match(code) is not None
        and SHELL_COMPOUND.search(code) is None
        and "://" not in code
    )


def _extract_gpg_fingerprints(
    lines: list[str], start: int
) -> tuple[str, set[str]] | None:
    """Parse a gpg --show-keys --with-colons ... | awk block starting at start."""
    match = GPG_CHECK.match(lines[start])
    if match is None:
        return None
    body_lines: list[str] = []
    for follow in lines[start + 1 :]:
        if follow == "'":
            body = "\n".join(body_lines)
            if (
                '$1 == "pub"' in body
                and '$1 == "sub"' in body
                and '$1 == "fpr"' in body
            ):
                return match["path"], set(GPG_FPR.findall(body))
            return None
        body_lines.append(follow)
    return None


def check_script_downloads(
    path: str,
    text: str,
    exceptions: dict[tuple[str, str], str] = UNPINNED_EXCEPTIONS,
) -> tuple[list[str], int, set[tuple[str, str]]]:
    """Audit all download/install commands in one shell script.

    Returns (problems, download_count, used_exceptions).
    """
    maps = checksum_maps(text)
    variables = string_vars(text)
    lines = [
        line for line in joined_text_lines(text) if line and not line.startswith("#")
    ]
    problems: list[str] = []
    used_exceptions: set[tuple[str, str]] = set()
    downloads = 0

    for index, line in enumerate(lines):
        if (path, line) in exceptions:
            used_exceptions.add((path, line))
            continue

        if line == "download_https() {":
            continue

        if (
            line == DOWNLOAD_HELPER_BODY
            and index > 0
            and lines[index - 1] == "download_https() {"
        ):
            continue

        if _is_pure_apt_install(line):
            continue

        if PYTHON_FETCH.search(line):
            problems.append(f"{path}: unverified inline Python fetch: {line}")
            continue

        if PIP_INSTALL.search(line) and PIP_REMOTE_OR_REQ.search(line):
            if "--require-hashes" not in line:
                problems.append(
                    f"{path}: pip install must use --require-hashes or be an explicit exception: {line}"
                )
            continue

        if GIT_CLONE.search(line):
            checkout_ref = None
            for follow in lines[index + 1 : index + 5]:
                match = GIT_CHECKOUT.match(follow)
                if match is not None:
                    checkout_ref = match["ref"]
                    break
            if checkout_ref is None:
                problems.append(
                    f"{path}: git clone must be followed by a commit-pinned git checkout: {line}"
                )
            else:
                var = VAR_REF.match(checkout_ref)
                resolved = (
                    variables.get(var["name"], "") if var is not None else checkout_ref
                )
                if not COMMIT_SHA.fullmatch(resolved or ""):
                    problems.append(
                        f"{path}: git checkout must pin a 40-hex commit SHA, got {checkout_ref!r}"
                    )
            continue

        if DOWNLOAD_HELPER_WORD.search(line):
            if not line.startswith("download_https ") or SHELL_COMPOUND.search(line):
                problems.append(
                    f"{path}: download_https must be a standalone command followed by verification: {line}"
                )
                continue
            downloads += 1
            if index + 1 >= len(lines):
                problems.append(
                    f"{path}: download must be followed by a checksum or fingerprint check: {line}"
                )
                continue
            target = download_target(line)
            gpg_check = _extract_gpg_fingerprints(lines, index + 1)
            if gpg_check is not None:
                checked_path, fingerprints = gpg_check
                if target is not None and checked_path != target:
                    problems.append(
                        f"{path}: gpg fingerprint check targets {checked_path!r}, expected {target!r}"
                    )
                if not fingerprints:
                    problems.append(
                        f"{path}: gpg fingerprint check must require at least one 40-hex primary fingerprint"
                    )
                continue
            check = CHECK.match(lines[index + 1])
            if check is None:
                problems.append(
                    f"{path}: download must be followed on the next line by sha256sum -c - or gpg fingerprint check: {line}"
                )
                continue
            digest = check["digest"]
            lookup = LOOKUP.match(digest)
            var = VAR_REF.match(digest)
            if lookup is not None:
                if lookup["map"] not in maps:
                    problems.append(f"{path}: unknown checksum map {lookup['map']!r}")
            elif var is not None:
                if var["name"] not in variables or not DIGEST.fullmatch(
                    variables[var["name"]]
                ):
                    problems.append(
                        f"{path}: checksum variable {var['name']!r} is missing or not a 64-hex SHA-256"
                    )
            elif not DIGEST.fullmatch(digest):
                problems.append(f"{path}: invalid SHA-256 digest {digest!r}")
            if target is not None and check["path"] != target:
                problems.append(
                    f"{path}: sha256sum check targets {check['path']!r}, expected {target!r}"
                )
            continue

        if CURL_OR_WGET.search(line):
            problems.append(f"{path}: unverified curl/wget command: {line}")

    return problems, downloads, used_exceptions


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
            with self.subTest(path=path):
                problems, downloads, used = check_script_downloads(path, text)
                self.assertEqual(problems, [])
                used_exceptions |= used
                if path in VERIFIED_SCRIPTS:
                    self.assertGreater(downloads, 0, "no downloads found")

        # A stale exception must be removed, not left to excuse a future change.
        self.assertEqual(used_exceptions, set(UNPINNED_EXCEPTIONS))

    def test_download_guard_flags_unverified_mutations(self):
        mutations = (
            "if ! curl -fsSL https://example.com/x -o x; then exit 1; fi",
            'fetch() { curl -fsSL "$@"; }',
            "env wget -q https://example.com/x",
            "if true; then wget -q https://example.com/x; fi",
            "key=$(download_https https://example.com/x)",
            "if ! download_https --output x https://example.com/x; then exit 1; fi",
            "cd /tmp && download_https --output x https://example.com/x",
            "pip3 install https://example.com/x.whl",
            "python3 -m pip install -r req.txt",
            "python3 -c \"import urllib.request; urllib.request.urlretrieve('https://example.com/x', 'x')\"",
            "apt-get install -y curl && curl -fsSL https://example.com/x",
            "git clone https://example.com/repo.git\ncd repo\ngit checkout v1.0.0",
            "download_https https://example.com/x.tar.gz | tar -xz",
            "download_https --output x https://example.com/x",
            "pip install git+https://example.com/pkg.git",
        )
        for snippet in mutations:
            with self.subTest(snippet=snippet):
                script = (
                    "#!/bin/bash\nset -euxo pipefail\n"
                    f"download_https() {{\n    {DOWNLOAD_HELPER_BODY}\n}}\n"
                    f"{snippet}\n"
                )
                problems, _downloads, _used = check_script_downloads(
                    "docker/main/synthetic.sh", script, exceptions={}
                )
                self.assertTrue(problems, f"Guard failed to flag: {snippet}")

    def test_intel_graphics_key_fingerprints_match_across_scripts(self):
        scripts = (
            "docker/main/install_deps.sh",
            "docker/main/build_intel_media_driver.sh",
        )
        for path in scripts:
            with self.subTest(path=path):
                lines = [
                    line
                    for line in joined_lines(path)
                    if line and not line.startswith("#")
                ]
                found = [
                    result
                    for index in range(len(lines))
                    if (result := _extract_gpg_fingerprints(lines, index)) is not None
                ]
                self.assertEqual(
                    found,
                    [("/tmp/intel-graphics.key", INTEL_KEY_FINGERPRINTS)],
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
