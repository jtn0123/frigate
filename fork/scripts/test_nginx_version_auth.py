"""nginx sends the shared JSON 401 reply for unauthenticated /api/version (B72).

Host-runnable structural check complementing frigate/test/test_fork_nginx_version_auth.py,
which runs the same locations in the image's real nginx.
"""

import json
import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
CONF = ROOT / "docker/main/rootfs/usr/local/nginx/conf/nginx.conf"
FIXTURE = (
    ROOT / "fork/android/app/src/test/resources/contract/version_unauthenticated.json"
)


def block(text: str, header: str) -> str:
    """Return the body of the first `header { ... }` block, braces balanced."""
    start = text.index(header)
    depth = 0
    for index in range(text.index("{", start), len(text)):
        if text[index] == "{":
            depth += 1
        elif text[index] == "}":
            depth -= 1
            if depth == 0:
                return text[start : index + 1]
    raise AssertionError(f"unbalanced block: {header}")


class TestNginxVersionAuthConf(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.conf = CONF.read_text()
        cls.fixture = json.loads(FIXTURE.read_text())
        cls.version = block(cls.conf, "location /api/version {")
        cls.unauth = block(cls.conf, "location @api_version_401 {")

    def test_api_version_routes_401_to_json_handler(self) -> None:
        self.assertIn("include auth_request.conf;", self.version)
        self.assertIn("error_page 401 = @api_version_401;", self.version)

    def test_api_version_401_matches_shared_contract_fixture(self) -> None:
        self.assertIn("access_log off;", self.unauth)
        self.assertIn("include security_headers.conf;", self.unauth)
        self.assertIn('add_header Cache-Control "no-store" always;', self.unauth)
        self.assertIn(f"default_type {self.fixture['content_type']};", self.unauth)
        match = re.search(r"return\s+(\d+)\s+'([^']+)';", self.unauth)
        self.assertIsNotNone(match)
        assert match is not None
        self.assertEqual(int(match.group(1)), self.fixture["status"])
        self.assertEqual(match.group(2), self.fixture["body"])


if __name__ == "__main__":
    unittest.main()
