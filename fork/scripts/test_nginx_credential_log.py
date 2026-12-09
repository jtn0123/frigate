"""nginx keeps camera logins out of the access log (E53).

The camera wizard sends a camera login in the query string of four admin
requests. The maps in credential_log_masks.conf mask it in the request line the
main log format writes. These tests check how nginx.conf wires the maps in and
run their regular expression with Python's re, one map pass after the other,
the way nginx chains them. frigate/test/test_fork_nginx_credential_log.py runs
the same maps in a real nginx.
"""

import re
import unittest
from pathlib import Path

CONF_DIR = (
    Path(__file__).resolve().parents[2] / "docker/main/rootfs/usr/local/nginx/conf"
)
MASKS = CONF_DIR / "credential_log_masks.conf"
SHARE_ID = "abcDEF_1234567890-token"
# a made-up camera password; no masked line may contain it
LEAK_MARKER = "Wiz4rd-pw"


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


def map_entries(text: str, header: str) -> list[tuple[str, str]]:
    """Return the (key, value) pairs of a map block, quotes removed."""
    body = block(text, header)
    body = body[body.index("{") + 1 : body.rindex("}")]
    entries = []
    for line in body.strip().splitlines():
        match = re.fullmatch(r'\s*("(?:[^"\\]|\\.)*"|\S+)\s+(.+);\s*', line)
        if match is None:
            raise AssertionError(f"unexpected map line: {line!r}")
        key, value = (part.strip('"') for part in match.groups())
        entries.append((key, value))
    return entries


def compile_key(key: str) -> re.Pattern:
    """Compile a `~*` map key the way nginx does: case-insensitive PCRE."""
    if not key.startswith("~*"):
        raise AssertionError(f"not a case-insensitive regex: {key}")
    # PCRE named groups to Python's spelling
    return re.compile(key[2:].replace("(?<cred_", "(?P<cred_"), re.IGNORECASE)


class MaskChain:
    """The three map passes and the request line choice, run in Python."""

    def __init__(self, masks: str) -> None:
        self.passes = [
            map_entries(masks, "map $request_uri $cred_masked_uri_1 {"),
            map_entries(masks, "map $cred_masked_uri_1 $cred_masked_uri_2 {"),
            map_entries(masks, "map $cred_masked_uri_2 $cred_masked_uri {"),
        ]
        self.regex = compile_key(self.passes[0][0][0])

    @staticmethod
    def _value(template: str, match: re.Match) -> str:
        return re.sub(r"\$(cred_\w+)", lambda name: match[name[1]], template)

    def masked_uri(self, uri: str) -> str:
        """$cred_masked_uri for a request URI: "" when nothing was masked.

        The first pass defaults to "", the later ones to their input, which
        test_the_three_passes_run_one_expression checks in the conf.
        """
        value = uri
        for index, ((_, template), _default) in enumerate(self.passes):
            match = self.regex.search(value)
            if match is not None:
                value = self._value(template, match)
            elif index == 0:
                return ""
        return value

    def request_line(self, method: str, uri: str) -> str:
        """$loggable_request for a request (the raw line when nothing masked)."""
        masked = self.masked_uri(uri)
        return f"{method} {masked or uri} HTTP/1.1"


class TestNginxCredentialLogConf(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.conf = (CONF_DIR / "nginx.conf").read_text()
        cls.masks = MASKS.read_text()
        cls.chain = MaskChain(cls.masks)

    def assert_masked(self, method: str, uri: str, expected: str) -> None:
        line = self.chain.request_line(method, uri)
        self.assertEqual(line, f"{method} {expected} HTTP/1.1")
        self.assertNotIn(LEAK_MARKER, line)

    def test_masks_are_included_in_the_http_block(self):
        http = self.conf[self.conf.index("http {") : self.conf.index("server {")]
        self.assertEqual(http.count("include credential_log_masks.conf;"), 1)
        self.assertTrue(MASKS.is_file())

    def test_main_format_logs_the_loggable_request(self):
        main = self.conf[
            self.conf.index("log_format main") : self.conf.index(
                "log_format share_masked"
            )
        ]
        self.assertIn('"$loggable_request"', main)
        self.assertNotIn('"$request"', main)
        self.assertNotIn("$request_uri", main)

    def test_share_lines_keep_their_own_format(self):
        self.assertIn("access_log /dev/stdout main if=$is_not_share_uri;", self.conf)
        self.assertIn(
            "access_log /dev/stdout share_masked if=$is_share_uri;", self.conf
        )
        start = self.conf.index("log_format share_masked")
        masked = self.conf[start : self.conf.index("access_log /dev/stdout main")]
        self.assertIn('"$request_method $loggable_uri $server_protocol"', masked)
        self.assertNotIn("loggable_request", masked)

    def test_the_three_passes_run_one_expression(self):
        keys = {entries[0][0] for entries in self.chain.passes}
        self.assertEqual(len(keys), 1)
        values = [entries[0][1] for entries in self.chain.passes]
        self.assertEqual(
            values,
            [
                "$cred_head<redacted>$cred_tail",
                "$cred_head<redacted>$cred_tail",
                "$cred_head<redacted>",
            ],
        )
        defaults = [entries[1] for entries in self.chain.passes]
        self.assertEqual(
            defaults,
            [
                ("default", ""),
                ("default", "$cred_masked_uri_1"),
                ("default", "$cred_masked_uri_2"),
            ],
        )

    def test_request_line_is_unchanged_without_a_login(self):
        self.assertEqual(
            map_entries(self.masks, "map $cred_masked_uri $loggable_request {"),
            [
                ("", "$request"),
                ("default", "$request_method $cred_masked_uri $server_protocol"),
            ],
        )

    def test_onvif_probe_password_parameter(self):
        # axios keeps ":" and "," plain and encodes "&" as %26
        self.assert_masked(
            "GET",
            "/api/onvif/probe?host=192.168.1.10&port=80&username=admin"
            f"&password={LEAK_MARKER}&test=false&auth_type=basic",
            "/api/onvif/probe?host=192.168.1.10&port=80&username=admin"
            "&password=<redacted>&test=false&auth_type=basic",
        )
        self.assert_masked(
            "GET",
            f"/api/onvif/probe?host=h&password={LEAK_MARKER}%26x%3Dy%23z&test=true",
            "/api/onvif/probe?host=h&password=<redacted>&test=true",
        )
        self.assert_masked(
            "GET",
            f"/api/onvif/probe?host=h&PASSWORD={LEAK_MARKER}",
            "/api/onvif/probe?host=h&PASSWORD=<redacted>",
        )

    def test_password_parameter_spellings(self):
        for name in ("pass", "passwd", "pwd"):
            self.assert_masked(
                "GET",
                f"/api/x?{name}={LEAK_MARKER}&a=1",
                f"/api/x?{name}=<redacted>&a=1",
            )

    def test_ffprobe_paths_userinfo(self):
        host_path = "192.168.1.10:554%2Fcam%2Frealmonitor%3Fchannel%3D1"
        for prefix in ("rtsp:%2F%2F", "rtsp%3A%2F%2F", "rtsp%3a%2f%2f"):
            colon = "%3A" if prefix.startswith("rtsp%") else ":"
            self.assert_masked(
                "GET",
                f"/api/ffprobe?paths={prefix}admin{colon}{LEAK_MARKER}%40{host_path}"
                "&detailed=true",
                f"/api/ffprobe?paths={prefix}<redacted>%40{host_path}&detailed=true",
            )
        self.assert_masked(
            "GET",
            f"/api/ffprobe?paths=rtsp://admin:{LEAK_MARKER}@192.168.1.10:554/live"
            "&detailed=true",
            "/api/ffprobe?paths=rtsp://<redacted>@192.168.1.10:554/live&detailed=true",
        )

    def test_ffprobe_snapshot_url_userinfo(self):
        # a password with "@", "/" or "#" in it, which Frigate accepts
        for password in (
            f"{LEAK_MARKER}%2540x",
            f"{LEAK_MARKER}%2Fx",
            f"{LEAK_MARKER}%23x",
        ):
            self.assert_masked(
                "GET",
                f"/api/ffprobe/snapshot?url=rtsp:%2F%2Fadmin:{password}"
                "%40192.168.1.10:554%2Fh264",
                "/api/ffprobe/snapshot?url=rtsp:%2F%2F<redacted>"
                "%40192.168.1.10:554%2Fh264",
            )
        self.assert_masked(
            "GET",
            f"/api/ffprobe/snapshot?url=rtsp://admin:{LEAK_MARKER}@cam.local/h264",
            "/api/ffprobe/snapshot?url=rtsp://<redacted>@cam.local/h264",
        )

    def test_go2rtc_stream_src_userinfo(self):
        self.assert_masked(
            "PUT",
            "/api/go2rtc/streams/wizard_1_1764800000000?src=ffmpeg:rtsp:%2F%2F"
            f"admin:{LEAK_MARKER}%40192.168.1.10:554%2Fstream1",
            "/api/go2rtc/streams/wizard_1_1764800000000?src=ffmpeg:rtsp:%2F%2F"
            "<redacted>%40192.168.1.10:554%2Fstream1",
        )
        self.assert_masked(
            "PUT",
            "/api/go2rtc/streams/wizard_1?src=rtsp%3A%2F%2F"
            f"admin%3A{LEAK_MARKER}%40192.168.1.10%2Fs",
            "/api/go2rtc/streams/wizard_1?src=rtsp%3A%2F%2F<redacted>%40192.168.1.10%2Fs",
        )
        self.assert_masked(
            "PUT",
            f"/api/go2rtc/streams/wizard_1?src=rtsp://{LEAK_MARKER}@192.168.1.10/s",
            "/api/go2rtc/streams/wizard_1?src=rtsp://<redacted>@192.168.1.10/s",
        )

    def test_password_nested_in_a_url_parameter(self):
        # a Reolink http-flv URL, with the "@" in its password percent-encoded
        flv = (
            "http:%2F%2F192.168.1.10:80%2Fflv%3Fport%3D1935%26app%3Dbcs"
            "%26stream%3Dchannel0_main.bcs%26user%3Dadmin%26password%3D"
        )
        # a Reolink http-flv URL with "@" in its password is ambiguous with
        # URL userinfo, so the entire URL is masked rather than splitting at "@"
        self.assert_masked(
            "PUT",
            f"/api/go2rtc/streams/wizard_1?src=ffmpeg:{flv}{LEAK_MARKER}%40x"
            "%23video%3Dcopy",
            "/api/go2rtc/streams/wizard_1?src=ffmpeg:http:%2F%2F<redacted>",
        )
        self.assert_masked(
            "GET",
            f"/api/ffprobe?paths={flv}{LEAK_MARKER}%2526x&detailed=true",
            f"/api/ffprobe?paths={flv}<redacted>&detailed=true",
        )

    def test_nested_password_with_a_raw_hash_or_ampersand(self):
        # cameraWizard.ts puts the raw password into the Reolink URL and axios
        # then encodes "#" as %23 and "&" as %26; neither may end the mask
        flv = "http:%2F%2F192.168.1.10%2Fflv%3Fport%3D1935%26user%3Dadmin%26password%3D"
        for password in (
            f"{LEAK_MARKER}%23Qz7rest",
            f"{LEAK_MARKER}%26Qz7rest",
            f"%23{LEAK_MARKER}",
            f"%26{LEAK_MARKER}",
        ):
            for method, uri in (
                ("GET", f"/api/ffprobe?paths={flv}{password}&detailed=true"),
                ("GET", f"/api/ffprobe/snapshot?url={flv}{password}"),
                ("PUT", f"/api/go2rtc/streams/wizard_1?src=ffmpeg:{flv}{password}"),
            ):
                with self.subTest(password=password, uri=uri):
                    line = self.chain.request_line(method, uri)
                    self.assertIn("password%3D<redacted>", line)
                    self.assertNotIn(LEAK_MARKER, line)
                    self.assertNotIn("Qz7rest", line)

    def test_login_written_into_a_camera_path(self):
        # XiongMai-style cameras take the login as path segments
        path = (
            "rtsp:%2F%2F192.168.1.10:554%2Fuser%3Dadmin_password%3D"
            f"{LEAK_MARKER}_channel%3D1_stream%3D0.sdp%3Freal_stream"
        )
        self.assert_masked(
            "GET",
            f"/api/ffprobe?paths={path}&detailed=true",
            "/api/ffprobe?paths=rtsp:%2F%2F192.168.1.10:554%2Fuser%3Dadmin"
            "_password%3D<redacted>&detailed=true",
        )
        self.assert_masked(
            "GET",
            "/api/ffprobe?paths=rtsp://192.168.1.10:554/user=admin_password="
            f"{LEAK_MARKER}_channel=1&detailed=true",
            "/api/ffprobe?paths=rtsp://192.168.1.10:554/user=admin_password="
            "<redacted>&detailed=true",
        )

    def test_secret_and_token_parameters(self):
        # go2rtc sources saved from settings: Nest's OAuth values and RTSP
        # tokens carry no password but are just as secret
        nest = (
            "nest:%3Fclient_id%3Dabc%26client_secret%3D"
            f"{LEAK_MARKER}1%26refresh_token%3D{LEAK_MARKER}2%26project_id%3Dp"
        )
        line = self.chain.request_line("PUT", f"/api/go2rtc/streams/garden?src={nest}")
        self.assertEqual(
            line,
            "PUT /api/go2rtc/streams/garden?src=nest:%3Fclient_id%3Dabc"
            "%26client_secret%3D<redacted> HTTP/1.1",
        )
        for name in ("token", "secret", "access_token"):
            self.assert_masked(
                "PUT",
                f"/api/go2rtc/streams/cam?src=rtsp:%2F%2Fhost%2Flive%3F{name}%3D"
                f"{LEAK_MARKER}",
                f"/api/go2rtc/streams/cam?src=rtsp:%2F%2Fhost%2Flive%3F{name}%3D"
                "<redacted>",
            )
            self.assert_masked(
                "GET",
                f"/api/x?{name}={LEAK_MARKER}&a=1",
                f"/api/x?{name}=<redacted>&a=1",
            )

    def test_several_logins_in_one_request(self):
        paths = ",".join(
            f"rtsp:%2F%2Fu{index}:{LEAK_MARKER}{index}%40h{index}%2Fs"
            for index in range(2)
        )
        self.assert_masked(
            "GET",
            f"/api/ffprobe?paths={paths}&detailed=true",
            "/api/ffprobe?paths=rtsp:%2F%2F<redacted>%40h0%2Fs,"
            "rtsp:%2F%2F<redacted>%40h1%2Fs&detailed=true",
        )
        self.assert_masked(
            "GET",
            f"/api/onvif/probe?host=h&password={LEAK_MARKER}&x=rtsp://u:{LEAK_MARKER}@h/s",
            "/api/onvif/probe?host=h&password=<redacted>&x=rtsp://<redacted>@h/s",
        )

    def test_more_logins_than_passes_drop_the_tail(self):
        paths = ",".join(
            f"rtsp:%2F%2Fu{index}:{LEAK_MARKER}{index}%40h{index}%2Fs"
            for index in range(5)
        )
        self.assert_masked(
            "GET",
            f"/api/ffprobe?paths={paths}&detailed=true",
            "/api/ffprobe?paths=rtsp:%2F%2F<redacted>%40h0%2Fs,"
            "rtsp:%2F%2F<redacted>%40h1%2Fs,rtsp:%2F%2F<redacted>",
        )

    def test_urls_without_a_login_are_not_touched(self):
        for uri in (
            "/live/mse/api/ws?src=front_door",
            "/live/webrtc/api/ws?src=front_door_sub",
            "/api/go2rtc/streams/front_door?src=rtsp:%2F%2F192.168.1.10:554%2Fs",
            "/api/ffprobe?paths=rtsp://192.168.1.10:554/s&detailed=true",
            "/api/ffprobe?paths=camera:front_door",
            "/api/x?password=",
            "/api/x?username=admin&passport=1",
            "/api/x?tokens=3&secretary=1",
            "/api/x?private=1&api=2&key=3",
            "/api/config/set?cameras.front.detect.enabled=true",
            "/assets/index.pass=1.js",
            "/api/export/1/?name=my.pass=word",
            "/api/go2rtc/streams/cam.token=abc",
            "/vod/front_door/start/1764800000/end/1764803600/index.m3u8",
            "/clips/front_door-1764800000.123456-abc123.jpg",
            "/api/events?limit=10&before=1764800000",
            "/api/review?cameras=front_door,back_yard",
        ):
            self.assertEqual(self.chain.masked_uri(uri), "", uri)
            self.assertEqual(
                self.chain.request_line("GET", uri), f"GET {uri} HTTP/1.1", uri
            )

    def test_share_links_log_as_before(self):
        # share links log through share_masked, and hold no login
        for uri in (
            f"/api/fork/share/{SHARE_ID}/clip.mp4",
            f"/share/{SHARE_ID}?x=1",
        ):
            self.assertEqual(self.chain.masked_uri(uri), "", uri)
        key = map_entries(self.conf, "map $request_uri $loggable_uri {")[0][0]
        loggable = re.compile(key[1:].replace("(?<", "(?P<"))
        match = loggable.search(f"/api/fork/share/{SHARE_ID}/clip.mp4")
        self.assertEqual(
            f"{match['share_prefix']}<redacted>{match['share_rest']}",
            "/api/fork/share/<redacted>/clip.mp4",
        )

    def test_a_masked_login_is_not_masked_again(self):
        # a second pass skips a login the first one already masked
        once = self.chain.masked_uri(
            f"/api/ffprobe?paths=rtsp://admin:{LEAK_MARKER}@h:554/s,rtsp://h2/s"
        )
        self.assertEqual(
            once, "/api/ffprobe?paths=rtsp://<redacted>@h:554/s,rtsp://h2/s"
        )
        self.assertIsNotNone(self.chain.regex.search("/x?u=rtsp://a:b@h"))
        self.assertIsNone(self.chain.regex.search("/x?u=rtsp://<redacted>@h"))
        self.assertIsNone(self.chain.regex.search("/x?password=<redacted>&a=1"))

    def test_passwords_with_at_sign_after_path_or_secret_params(self):
        # E57: when a credential parameter appears before "@" in a URL with a
        # colon (host:port or user:pass), neither split is safe, so the whole
        # URL is masked and nothing before or after "@" leaks.
        cases = [
            (
                "GET",
                "/api/ffprobe?paths=rtsp://192.168.1.10:554/user=admin"
                f"_password=ab@{LEAK_MARKER}_channel=1",
                "/api/ffprobe?paths=rtsp://<redacted>",
            ),
            (
                "GET",
                "/api/ffprobe?paths=rtsp:%2F%2F192.168.1.10:554%2Fuser%3Dadmin"
                f"_password%3Dab%40{LEAK_MARKER}_channel%3D1&detailed=true",
                "/api/ffprobe?paths=rtsp:%2F%2F<redacted>&detailed=true",
            ),
            (
                "PUT",
                "/api/go2rtc/streams/cam?src=rtsp://192.168.1.10:554/live"
                f"?token=ab@{LEAK_MARKER}",
                "/api/go2rtc/streams/cam?src=rtsp://<redacted>",
            ),
            (
                "PUT",
                "/api/go2rtc/streams/cam?src=rtsp:%2F%2F192.168.1.10:554%2Flive"
                f"%3Ftoken%3Dab%40{LEAK_MARKER}",
                "/api/go2rtc/streams/cam?src=rtsp:%2F%2F<redacted>",
            ),
            (
                "PUT",
                "/api/go2rtc/streams/cam?src=http://192.168.1.10:80/flv"
                f"?secret=ab@{LEAK_MARKER}",
                "/api/go2rtc/streams/cam?src=http://<redacted>",
            ),
            (
                "PUT",
                "/api/go2rtc/streams/cam?src=http:%2F%2F192.168.1.10:80%2Fflv"
                f"%3Fapi_key%3Dab%40{LEAK_MARKER}",
                "/api/go2rtc/streams/cam?src=http:%2F%2F<redacted>",
            ),
            (
                "PUT",
                "/api/go2rtc/streams/cam?src=homekit://192.168.1.10:51827"
                f"?client_private=ab@{LEAK_MARKER}",
                "/api/go2rtc/streams/cam?src=homekit://<redacted>",
            ),
            # A userinfo password containing "/" and a credential key before "@"
            # is masked whole so neither the prefix nor the suffix leaks.
            (
                "GET",
                f"/api/ffprobe?paths=rtsp://admin:{LEAK_MARKER}/token=zz@10.0.0.1/live"
                "&detailed=true",
                "/api/ffprobe?paths=rtsp://<redacted>&detailed=true",
            ),
        ]
        for method, uri, expected in cases:
            with self.subTest(uri=uri):
                self.assert_masked(method, uri, expected)

    def test_userinfo_password_with_literal_or_encoded_at_sign(self):
        self.assert_masked(
            "GET",
            f"/api/ffprobe?paths=rtsp://admin:ab@{LEAK_MARKER}@192.168.1.10:554/live",
            "/api/ffprobe?paths=rtsp://<redacted>@192.168.1.10:554/live",
        )
        self.assert_masked(
            "GET",
            f"/api/ffprobe?paths=rtsp%3A%2F%2Fadmin%3Aab%40{LEAK_MARKER}"
            "%40192.168.1.10%3A554%2Flive&detailed=true",
            "/api/ffprobe?paths=rtsp%3A%2F%2F<redacted>"
            "%40192.168.1.10%3A554%2Flive&detailed=true",
        )

    def test_api_key_client_private_and_dotted_config_set_parameters(self):
        for name in ("api_key", "apikey", "api-key", "x-api-key", "client_private"):
            self.assert_masked(
                "GET",
                f"/api/x?{name}={LEAK_MARKER}&a=1",
                f"/api/x?{name}=<redacted>&a=1",
            )
            self.assert_masked(
                "PUT",
                f"/api/go2rtc/streams/cam?src=http:%2F%2Fhost%2Flive%3F{name}%3D"
                f"{LEAK_MARKER}",
                f"/api/go2rtc/streams/cam?src=http:%2F%2Fhost%2Flive%3F{name}%3D"
                "<redacted>",
            )
        self.assert_masked(
            "PUT",
            f"/api/config/set?cameras.front.onvif.password={LEAK_MARKER}&a=1",
            "/api/config/set?cameras.front.onvif.password=<redacted>&a=1",
        )
        self.assert_masked(
            "PUT",
            f"/api/config/set?cameras%2Efront%2Eonvif%2Epassword={LEAK_MARKER}&a=1",
            "/api/config/set?cameras%2Efront%2Eonvif%2Epassword=<redacted>&a=1",
        )

    def test_credential_routes_lower_error_log_and_keep_go2rtc_get_cache(self):
        api_block = block(self.conf, "location /api/ {")
        wizard_match = re.search(
            r"location ~ (\^/api/\(\?:onvif/probe[^\s]+) \{", api_block
        )
        self.assertIsNotNone(wizard_match)
        assert wizard_match is not None
        wizard_pattern = re.compile(wizard_match.group(1))
        for uri in (
            "/api/onvif/probe",
            "/api/ffprobe",
            "/api/ffprobe/snapshot",
            "/api/config/set",
        ):
            self.assertIsNotNone(wizard_pattern.search(uri), uri)
        for uri in (
            "/api/go2rtc/streams",
            "/api/go2rtc/streams/front_door",
            "/api/go2rtc/streams/front_door/bitrate",
            "/api/config",
            "/api/events",
            f"/api/fork/share/{SHARE_ID}",
        ):
            self.assertIsNone(wizard_pattern.search(uri), uri)

        wizard_loc = block(api_block, f"location ~ {wizard_match.group(1)} {{")
        self.assertIn("error_log /dev/stdout crit;", wizard_loc)
        self.assertIn("proxy_cache off;", wizard_loc)
        self.assertIn("include auth_request.conf;", wizard_loc)
        self.assertIn("rewrite ^/api(/.*)$ $1 break;", wizard_loc)
        self.assertIn("proxy_pass http://frigate_api;", wizard_loc)
        self.assertIn("include proxy.conf;", wizard_loc)

        go2rtc_match = re.search(
            r"location ~ (\^/api/go2rtc/streams/[^\s]+) \{", api_block
        )
        self.assertIsNotNone(go2rtc_match)
        assert go2rtc_match is not None
        go2rtc_pattern = re.compile(go2rtc_match.group(1))
        self.assertIsNotNone(go2rtc_pattern.search("/api/go2rtc/streams/front_door"))
        self.assertIsNone(go2rtc_pattern.search("/api/go2rtc/streams"))
        self.assertIsNone(
            go2rtc_pattern.search("/api/go2rtc/streams/front_door/bitrate")
        )

        go2rtc_loc = block(api_block, f"location ~ {go2rtc_match.group(1)} {{")
        self.assertIn("error_log /dev/stdout crit;", go2rtc_loc)
        self.assertNotIn("proxy_cache off;", go2rtc_loc)
        self.assertIn("proxy_cache_bypass $http_x_cache_bypass;", go2rtc_loc)
        self.assertIn("proxy_no_cache $should_not_cache;", go2rtc_loc)
        self.assertIn("add_header X-Cache-Status $upstream_cache_status;", go2rtc_loc)
        self.assertIn("include auth_request.conf;", go2rtc_loc)
        self.assertIn("rewrite ^/api(/.*)$ $1 break;", go2rtc_loc)
        self.assertIn("proxy_pass http://frigate_api;", go2rtc_loc)
        self.assertIn("include proxy.conf;", go2rtc_loc)


if __name__ == "__main__":
    unittest.main()
