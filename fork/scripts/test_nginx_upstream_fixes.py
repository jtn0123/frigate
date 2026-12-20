"""nginx keeps the upstream fixes ported by E34 and E65."""

import re
import unittest
from pathlib import Path

NGINX_DIR = Path(__file__).resolve().parents[2] / "docker/main/rootfs/usr/local/nginx"
CONF_DIR = NGINX_DIR / "conf"
TEMPLATES_DIR = NGINX_DIR / "templates"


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


def _block_at(text: str, start: int) -> str:
    """Return the brace-balanced block beginning at `start`."""
    depth = 0
    for index in range(text.index("{", start), len(text)):
        if text[index] == "{":
            depth += 1
        elif text[index] == "}":
            depth -= 1
            if depth == 0:
                return text[start : index + 1]
    raise AssertionError(f"unbalanced block at offset {start}")


def _strip_nested_locations(location_block: str) -> str:
    """Return a location block with any nested location blocks removed."""
    open_brace = location_block.index("{")
    body = location_block[open_brace + 1 : -1]
    out: list[str] = []
    pos = 0
    for match in re.finditer(r"^\s*(location\s+[^{]+\{)", body, re.MULTILINE):
        if match.start(1) < pos:
            continue
        out.append(body[pos : match.start(1)])
        nested = _block_at(body, match.start(1))
        pos = match.start(1) + len(nested)
    out.append(body[pos:])
    return location_block[: open_brace + 1] + "".join(out) + "}"


def _proxied_locations(nginx_conf: str) -> list[tuple[str, str, str]]:
    """Return (header, upstream_host, own_body) for every proxied location."""
    results: list[tuple[str, str, str]] = []
    for match in re.finditer(r"^\s*(location\s+[^{]+\{)", nginx_conf, re.MULTILINE):
        full = _block_at(nginx_conf, match.start(1))
        own = _strip_nested_locations(full)
        proxy_match = re.search(r"^\s*proxy_pass\s+http://([^/;\s]+)", own, re.M)
        if proxy_match is None:
            continue
        results.append((match.group(1), proxy_match.group(1), own))
    return results


class TestNginxUpstreamFixes(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.auth_location = (CONF_DIR / "auth_location.conf").read_text()
        cls.nginx = (CONF_DIR / "nginx.conf").read_text()
        cls.proxy = (CONF_DIR / "proxy.conf").read_text()
        cls.go2rtc_upstream = (CONF_DIR / "go2rtc_upstream.conf").read_text()

    def test_auth_does_not_warn_about_the_stream_proxy_marker(self):
        # only the go2rtc stream locations set $go2rtc_stream_proxy, so every
        # other request logged a warning (upstream #24682)
        auth = block(self.auth_location, "location /auth {")
        self.assertIn("$go2rtc_stream_proxy", auth)
        self.assertIn("uninitialized_variable_warn off;", auth)

    def test_vod_mapping_rechecks_camera_access(self):
        # The nginx-vod mapping cache has no per-user key (#25309).
        self.assertNotRegex(self.nginx, r"(?m)^\s*vod_mapping_cache\s")
        mapping = block(self.nginx, "location /api/vod/ {")
        self.assertIn("include auth_request.conf;", mapping)
        self.assertIn("proxy_cache off;", mapping)

    def test_all_clips_skip_the_open_file_cache(self):
        # Both in-place rewrites and replacements must be visible (#25264).
        self.assertIn("open_file_cache max=", self.nginx)
        clips = block(self.nginx, "location /clips/ {")
        self.assertIn("include auth_request.conf;", clips)
        self.assertIn("open_file_cache off;", _strip_nested_locations(clips))

    def test_gzip_types_are_inherited_and_logs_bypass_caching(self):
        # A server-level gzip_types list replaces the http list (#25243).
        types = re.findall(r"^\s*gzip_types\s+([^;]+);", self.nginx, re.MULTILINE)
        self.assertEqual(len(types), 1)
        for mime in ("application/json", "text/css", "application/vnd.apple.mpegurl"):
            self.assertIn(mime, types[0].split())
        self.assertIn("gzip_proxied any;", self.nginx)
        logs = block(self.nginx, "location /api/logs/ {")
        for directive in (
            "include auth_request.conf;",
            "proxy_cache off;",
            "proxy_pass http://frigate_api/logs/;",
            'add_header Cache-Control "no-store";',
        ):
            self.assertIn(directive, logs)

    def _upgrade_regex(self) -> re.Pattern[str]:
        upgrade_map = block(
            self.nginx, 'map "$proxy_host:$http_upgrade" $forward_upgrade {'
        )
        self.assertIn("volatile;", upgrade_map)
        self.assertIn('default "";', upgrade_map)
        pattern_match = re.search(r'"~\*([^"]+)"\s+"websocket";', upgrade_map)
        self.assertIsNotNone(pattern_match, upgrade_map)
        return re.compile(pattern_match.group(1), re.IGNORECASE)

    def _defined_upstreams(self) -> set[str]:
        self.assertIn("include go2rtc_upstream.conf;", self.nginx)
        go2rtc_names = re.findall(
            r"^\s*upstream\s+(\S+)\s*\{", self.go2rtc_upstream, re.MULTILINE
        )
        self.assertEqual(go2rtc_names, ["go2rtc"])
        nginx_names = re.findall(r"^\s*upstream\s+(\S+)\s*\{", self.nginx, re.MULTILINE)
        return set(nginx_names) | set(go2rtc_names)

    def test_upgrade_headers_are_forwarded_only_for_websocket_upstreams(self):
        # upstream #25185: proxy.conf must not send Connection: Upgrade to the
        # API or non-WebSocket requests, only to WebSocket backends
        self.assertIn("proxy_set_header Upgrade $forward_upgrade;", self.proxy)
        self.assertIn("proxy_set_header Connection $forward_connection;", self.proxy)
        self.assertNotIn("proxy_set_header Upgrade $http_upgrade;", self.proxy)
        self.assertNotIn('proxy_set_header Connection "Upgrade";', self.proxy)

        regex = self._upgrade_regex()
        defined_upstreams = self._defined_upstreams()
        self.assertIn("frigate_api", defined_upstreams)
        ws_upstreams = defined_upstreams - {"frigate_api"}
        self.assertGreaterEqual(ws_upstreams, {"mqtt_ws", "jsmpeg", "go2rtc"})

        for upstream in sorted(ws_upstreams):
            self.assertRegex(f"{upstream}:websocket", regex)
            self.assertRegex(f"{upstream}:WebSocket", regex)
            for denied in (
                f"{upstream}:",
                f"{upstream}:h2c",
                f"{upstream}:websocket, h2c",
            ):
                self.assertNotRegex(denied, regex)

        for denied in (
            "frigate_api:websocket",
            "frigate_api:WebSocket",
            "frigate_api:",
        ):
            self.assertNotRegex(denied, regex)

        conn_map = block(self.nginx, "map $forward_upgrade $forward_connection {")
        self.assertIn("volatile;", conn_map)
        self.assertIn('default "";', conn_map)
        self.assertIn('"websocket" "Upgrade";', conn_map)

    def test_locations_and_templates_respect_upgrade_header_rules(self):
        regex = self._upgrade_regex()
        defined_upstreams = self._defined_upstreams()
        proxied = _proxied_locations(self.nginx)
        self.assertTrue(proxied)

        ws_locations: list[str] = []
        api_locations: list[str] = []
        for header, upstream, own_body in proxied:
            self.assertIn(upstream, defined_upstreams, header)
            self.assertIn("include proxy.conf;", own_body, header)

            if upstream == "frigate_api":
                api_locations.append(header)
                self.assertNotRegex(f"{upstream}:websocket", regex, header)
                continue

            # Every non-API upstream location (including all WebSocket routes)
            # must resolve to an upstream permitted by $forward_upgrade.
            if (
                re.search(r"(?:/ws\b|/jsmpeg/)", header)
                or "/api/ws" in own_body
                or upstream in {"mqtt_ws", "jsmpeg"}
            ):
                ws_locations.append(header)
                self.assertRegex(f"{upstream}:websocket", regex, header)

        self.assertGreaterEqual(len(ws_locations), 4, ws_locations)
        self.assertIn("location /api/ {", api_locations)
        self.assertIn("location @fork_share_authed {", api_locations)

        # Check every conf and template file under nginx/: only proxy.conf (via
        # the maps) and base_path.gotmpl (loopback to nginx's own listener, never
        # directly to frigate_api) may set Upgrade or Connection headers.
        header_re = re.compile(r"^\s*proxy_set_header\s+(?:Upgrade|Connection)\b", re.M)
        for path in sorted([*CONF_DIR.glob("*.conf"), *TEMPLATES_DIR.glob("*.gotmpl")]):
            text = path.read_text()
            if path.name == "proxy.conf":
                continue
            if path.name == "base_path.gotmpl":
                self.assertIn(
                    "proxy_pass $scheme://127.0.0.1:{{ .listen.external_port }};",
                    text,
                )
                self.assertNotIn("frigate_api", text)
                continue
            self.assertIsNone(
                header_re.search(text),
                f"{path.name} sets Upgrade/Connection directly instead of using proxy.conf",
            )


if __name__ == "__main__":
    unittest.main()
