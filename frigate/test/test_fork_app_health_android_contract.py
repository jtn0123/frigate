"""Contract tests keeping the Android Server health fixtures and issue codes aligned with the server (AN84)."""

import json
import re
import unittest
from pathlib import Path

from frigate.api.defs.response.fork_app_health_response import AppHealthResponse
from frigate.fork.app_health import ISSUE_CODES

REPO_ROOT = Path(__file__).resolve().parents[2]
ANDROID_TEST_ROOT = REPO_ROOT / "fork/android/app/src/test"
CONTRACT_HEALTH_FIXTURE = ANDROID_TEST_ROOT / "resources/contract/health.json"
APP_HEALTH_FIXTURE = ANDROID_TEST_ROOT / "resources/health.json"
KOTLIN_FORMATTING_TEST = (
    ANDROID_TEST_ROOT / "java/com/jtn/frigateviewer/ui/HealthFormattingTest.kt"
)

_SERVER_ISSUES_BLOCK_RE = re.compile(
    r"val\s+serverIssues\s*=\s*listOf\((.*?)\n\s*\)",
    re.DOTALL,
)
_HEALTH_ISSUE_CODE_RE = re.compile(r'HealthIssue\(\s*"([a-z0-9_]+)"')


class TestForkAppHealthAndroidContract(unittest.TestCase):
    """Verify Android health JSON fixtures and issue-code coverage against server definitions."""

    def test_android_fixtures_validate_against_app_health_response(self) -> None:
        for fixture_path in (CONTRACT_HEALTH_FIXTURE, APP_HEALTH_FIXTURE):
            with self.subTest(fixture=fixture_path.relative_to(REPO_ROOT).as_posix()):
                payload = json.loads(fixture_path.read_text(encoding="utf-8"))
                parsed = AppHealthResponse.model_validate(payload)
                fixture_codes = {issue.code for issue in parsed.verdict.issues}
                unknown_codes = fixture_codes - ISSUE_CODES
                self.assertEqual(
                    set(),
                    unknown_codes,
                    f"{fixture_path.name} contains unknown issue codes: {sorted(unknown_codes)}",
                )

    def test_kotlin_all_codes_list_matches_server_issue_codes(self) -> None:
        source = KOTLIN_FORMATTING_TEST.read_text(encoding="utf-8")
        block = _SERVER_ISSUES_BLOCK_RE.search(source)
        self.assertIsNotNone(
            block,
            "Could not locate `val serverIssues = listOf(...)` in HealthFormattingTest.kt",
        )
        assert block is not None
        codes = _HEALTH_ISSUE_CODE_RE.findall(block.group(1))
        self.assertTrue(codes, "No HealthIssue codes found in serverIssues list")
        self.assertEqual(
            len(codes),
            len(set(codes)),
            f"Duplicate issue codes in HealthFormattingTest.kt: {codes}",
        )
        self.assertEqual(
            ISSUE_CODES,
            frozenset(codes),
            "Android all-codes test list drifted from frigate.fork.app_health.ISSUE_CODES",
        )


if __name__ == "__main__":
    unittest.main()
