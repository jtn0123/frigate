"""nginx keeps the upstream fixes ported by E34 and E65."""

import re
import unittest
from pathlib import Path

CONF_DIR = (
    Path(__file__).resolve().parents[2] / "docker/main/rootfs/usr/local/nginx/conf"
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


class TestNginxUpstreamFixes(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.auth_location = (CONF_DIR / "auth_location.conf").read_text()
        cls.nginx = (CONF_DIR / "nginx.conf").read_text()
        cls.proxy = (CONF_DIR / "proxy.conf").read_text()

    def test_auth_does_not_warn_about_the_stream_proxy_marker(self):
        # only the go2rtc stream locations set $go2rtc_stream_proxy, so every
        # other request logged a warning (upstream #24682)
        auth = block(self.auth_location, "location /auth {")
        self.assertIn("$go2rtc_stream_proxy", auth)
        self.assertIn("uninitialized_variable_warn off;", auth)

    def test_review_thumbnails_skip_the_open_file_cache(self):
        # review thumbnails are rewritten in place, and a cached file size
        # served them truncated or aborted mid-transfer (upstream #24727)
        self.assertIn("open_file_cache max=", self.nginx)
        clips = block(self.nginx, "location /clips/ {")
        self.assertIn("include auth_request.conf;", clips)
        review = block(clips, "location /clips/review/ {")
        self.assertIn("open_file_cache off;", review)

    def test_upgrade_headers_are_forwarded_only_for_websocket_upstreams(self):
        # upstream #25185: proxy.conf must not send Connection: Upgrade to the
        # API or non-WebSocket requests, only to WebSocket backends
        self.assertIn("proxy_set_header Upgrade $forward_upgrade;", self.proxy)
        self.assertIn("proxy_set_header Connection $forward_connection;", self.proxy)
        self.assertNotIn("proxy_set_header Upgrade $http_upgrade;", self.proxy)
        self.assertNotIn('proxy_set_header Connection "Upgrade";', self.proxy)

        upgrade_map = block(
            self.nginx, 'map "$proxy_host:$http_upgrade" $forward_upgrade {'
        )
        self.assertIn("volatile;", upgrade_map)
        self.assertIn('default "";', upgrade_map)
        pattern_match = re.search(r'"~\*([^"]+)"\s+"websocket";', upgrade_map)
        self.assertIsNotNone(pattern_match, upgrade_map)
        regex = re.compile(pattern_match.group(1), re.IGNORECASE)

        for allowed in (
            "mqtt_ws:websocket",
            "jsmpeg:websocket",
            "go2rtc:websocket",
            "go2rtc:WebSocket",
        ):
            self.assertRegex(allowed, regex)

        for denied in (
            "frigate_api:websocket",
            "frigate_api:",
            "mqtt_ws:",
            "mqtt_ws:h2c",
            "go2rtc:h2c",
            "go2rtc:websocket, h2c",
        ):
            self.assertNotRegex(denied, regex)

        conn_map = block(self.nginx, "map $forward_upgrade $forward_connection {")
        self.assertIn("volatile;", conn_map)
        self.assertIn('default "";', conn_map)
        self.assertIn('"websocket" "Upgrade";', conn_map)

    def test_locations_use_proxy_conf_without_hardcoded_upgrade_headers(self):
        # WebSocket locations must target allowed upstreams and include proxy.conf
        ws_locations = {
            "location /ws {": "proxy_pass http://mqtt_ws;",
            "location /live/jsmpeg/ {": "proxy_pass http://jsmpeg/;",
            "location /live/mse/api/ws {": "proxy_pass http://go2rtc/api/ws;",
            "location /live/webrtc/api/ws {": "proxy_pass http://go2rtc/api/ws;",
        }
        for header, expected_pass in ws_locations.items():
            loc = block(self.nginx, header)
            self.assertIn(expected_pass, loc)
            self.assertIn("include proxy.conf;", loc)

        # No location in nginx.conf should bypass the maps with hardcoded headers
        self.assertNotIn("proxy_set_header Upgrade", self.nginx)
        self.assertNotIn("proxy_set_header Connection", self.nginx)

        # API locations proxy to frigate_api via proxy.conf (which never upgrades)
        api_loc = block(self.nginx, "location /api/ {")
        self.assertIn("proxy_pass http://frigate_api/;", api_loc)
        self.assertIn("include proxy.conf;", api_loc)
        share_authed = block(self.nginx, "location @fork_share_authed {")
        self.assertIn("proxy_pass http://frigate_api;", share_authed)
        self.assertIn("include proxy.conf;", share_authed)


if __name__ == "__main__":
    unittest.main()
