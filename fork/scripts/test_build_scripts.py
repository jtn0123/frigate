"""Check the image build scripts and their setup hints in the whole checkout.

These read docker/main and fork/LOCAL-CI.md, which the thin coverage image
does not carry, so this file is not in targets.sh's py_script_tests.
"""

import re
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


if __name__ == "__main__":
    unittest.main()
