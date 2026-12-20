"""Check the image build scripts and their setup hints in the whole checkout.

These read docker/main and fork/LOCAL-CI.md, which the thin coverage image
does not carry, so this file is not in targets.sh's py_script_tests.
"""

import os
import re
import subprocess
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
SCRIPTS = ROOT / "docker/main"


def shell_options(text: str) -> set[str]:
    """Collect the options a script's set lines turn on, in long form."""
    names = {"e": "errexit", "u": "nounset", "x": "xtrace"}
    options: set[str] = set()
    for line in re.findall(r"(?m)^set (.+)$", text):
        words = iter(line.split())
        for word in words:
            if not re.fullmatch(r"-[a-z]+", word):
                continue
            letters = word[1:]
            # -o takes the next word, as the last letter of a group or alone.
            if letters.endswith("o"):
                options.add(next(words, ""))
                letters = letters[:-1]
            options |= {names.get(letter, letter) for letter in letters}
    return options


class TestMakePreviewPort(unittest.TestCase):
    def test_ci_forwards_only_explicit_preview_ports(self):
        # Run the real recipes against a stand-in runner, without fetching a PR.
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            for name, content in {
                "docker/main/test.mk": "",
                "fork/runtime-base.env": "",
                "fork/scripts/targets.sh": "#!/bin/sh\n",
                "fork/scripts/local_ci.py": 'import os\nprint(os.getenv("E2E_PORT", ""))\n',
                "web/.e2e-port": "4190\n",
            }.items():
                path = root / name
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text(content)
            (root / "fork/scripts/targets.sh").chmod(0o755)
            for target in ("ci", "ci-watch"):
                for override in ("", "4201"):
                    with self.subTest(target=target, override=override):
                        result = subprocess.run(
                            [
                                "make",
                                "-s",
                                "-f",
                                str(ROOT / "Makefile"),
                                target,
                                "PR=1",
                                "COMMIT_HASH=test",
                                *([f"E2E_PORT={override}"] if override else []),
                            ],
                            cwd=root,
                            env={"PATH": os.environ["PATH"]},
                            check=True,
                            capture_output=True,
                            text=True,
                        )
                        self.assertEqual(result.stdout.strip(), override)


class TestBuildScripts(unittest.TestCase):
    def test_build_scripts_stop_at_the_first_failure(self):
        scripts = sorted(SCRIPTS.glob("*.sh"))
        self.assertGreater(len(scripts), 5)
        for script in scripts:
            text = script.read_text()
            with self.subTest(script=script.name):
                self.assertLessEqual(
                    {"errexit", "nounset", "pipefail"}, shell_options(text)
                )
                for number, line in enumerate(text.splitlines(), 1):
                    if line.lstrip().startswith("#"):
                        continue
                    # errexit ignores a failure anywhere but the last command of
                    # an && list, so a failed compile or install would carry on.
                    self.assertNotIn("&&", line, f"{script.name}:{number}")
                    # With pipefail, yes exits 141 when its reader finishes.
                    self.assertNotRegex(
                        line, r"\byes\s*\|(?!\|)", f"{script.name}:{number}"
                    )

    def test_option_parsing_reads_short_and_long_forms(self):
        self.assertEqual(
            shell_options("set -euxo pipefail\n"),
            {"errexit", "nounset", "xtrace", "pipefail"},
        )
        self.assertEqual(
            shell_options("set -o errexit -o nounset -o pipefail\n"),
            {"errexit", "nounset", "pipefail"},
        )
        self.assertEqual(shell_options("set -e\n"), {"errexit"})


class TestEmulatorHints(unittest.TestCase):
    def test_every_registration_hint_names_the_same_pinned_emulator(self):
        # Imported here, not at the top: test_local_ci.py replaces local_ci in
        # sys.modules while tests are collected, and a release_local imported
        # before that would hold a different Refused than test_release_local's.
        import release_local

        for name in ("fork/LOCAL-CI.md", "fork/scripts/check.sh"):
            text = (ROOT / name).read_text()
            self.assertIn(release_local.BINFMT_IMAGE, text, name)
            self.assertNotIn("tonistiigi/binfmt --install", text, name)

    def test_the_release_vm_docs_create_the_vm_and_context_releases_use(self):
        import release_local  # see above

        vm = ROOT / "fork/release-vm/frigate-release.yaml"
        config = vm.read_text()
        docs = (ROOT / "fork/LOCAL-CI.md").read_text()
        # Docker's own builder in a rootful VM is what runs under Rosetta.
        self.assertIn("base: template:docker-rootful", config)
        self.assertRegex(config, r"rosetta:\n\s+enabled: true\n\s+binfmt: true")
        self.assertIn(
            "limactl start --name frigate-release fork/release-vm/frigate-release.yaml",
            docs,
        )
        self.assertIn(
            f"docker context create {release_local.RELEASE_VM_CONTEXT} --docker "
            '"host=unix:///Volumes/2TB/lima-rosetta/frigate-release/sock/docker.sock"',
            docs,
        )

    def test_the_release_vm_mounts_no_host_folders(self):
        vm = ROOT / "fork/release-vm/frigate-release.yaml"
        config = vm.read_text()
        docs = (ROOT / "fork/LOCAL-CI.md").read_text()
        # Lima merges list fields from base:, so mounts: [] still inherits ~;
        # mounts: null is required to drop the inherited home mount (E60).
        self.assertRegex(config, r"(?m)^mounts:\s*null$")
        self.assertNotRegex(config, r"(?m)^mounts:\s*\[\s*\]$")
        self.assertIn("mounts: null", docs)
        self.assertIn("recreated", docs)
        self.assertIn("BuildKit cache", docs)


if __name__ == "__main__":
    unittest.main()
