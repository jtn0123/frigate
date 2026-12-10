"""Host-runnable unit tests for frigate.fork.credential_scrub (E56)."""

import importlib.util
import re
import sys
import time
import types
import unittest
from pathlib import Path
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[2]
SPEC = importlib.util.spec_from_file_location(
    "credential_scrub", ROOT / "frigate/fork/credential_scrub.py"
)
assert SPEC is not None and SPEC.loader is not None
SCRUB = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(SCRUB)

scrub_encoded_credentials = SCRUB.scrub_encoded_credentials
scrub_log_text = SCRUB.scrub_log_text
scrub_onvif_probe_result = SCRUB.scrub_onvif_probe_result
mask_raw_credential_urls = SCRUB._mask_raw_credential_urls

LEAK_MARKER = "S3cr3t-E56"


def _builtin_clean_camera_user_pass_stub(line: str) -> str:
    """Host-only convenience mirror of frigate.util.builtin.clean_camera_user_pass.

    Importing frigate.util.builtin pulls in image/runtime dependencies unavailable
    on the bare host; frigate/test/test_fork_camera_log_redaction.py exercises
    scrub_log_text against the real clean_camera_user_pass inside the test image.
    """
    url_end_re = re.compile(r"\s|://")
    delim_re = re.compile(r"[\s/?#:\[\]]")
    auth_end_re = re.compile(r"[\s/?#]")
    query_key_re = re.compile(
        r"(?i)[?&](?:user(?:name)?|usr|login|pass(?:word|wd)?|pwd"
        r"|(?:[a-z_]*_)?token|(?:[a-z_]*_)?secret|client_private|api_?key)="
    )
    query_param_re = re.compile(
        r"(?i)([?&](?:user(?:name)?|usr|login|pass(?:word|wd)?|pwd"
        r"|(?:[a-z_]*_)?token|(?:[a-z_]*_)?secret|client_private|api_?key)=)[^&\s]*"
    )

    parts: list[str] = []
    copied = 0
    start = line.find("://")
    while start != -1:
        u_start = start + 3
        end_m = url_end_re.search(line, u_start)
        u_end = end_m.start() if end_m else len(line)
        d_m = delim_re.search(line, u_start, u_end)
        at: int | None = None
        if d_m is not None and d_m.group(0) == ":":
            found = line.rfind("@", d_m.end(), u_end)
            if found != -1:
                at = found
        if at is None:
            a_m = auth_end_re.search(line, u_start, u_end)
            found = line.rfind("@", u_start, a_m.start() if a_m else u_end)
            if found > u_start:
                at = found
        if at is None:
            start = line.find("://", u_start)
            continue
        parts.append(line[copied:start])
        userinfo = line[u_start:at]
        rest = line[at + 1 : u_end]
        if query_key_re.search(userinfo):
            parts.append("://*:*@")
        else:
            parts.append(f"://*:*@{rest}")
        copied = u_end
        start = line.find("://", u_end)
    parts.append(line[copied:])
    return query_param_re.sub(r"\1*", "".join(parts))


class TestCredentialScrub(unittest.TestCase):
    def test_masks_percent_encoded_url_userinfo(self) -> None:
        cases = {
            f"url: http://127.0.0.1:1984/api/streams?name=cam&src=rtsp%3A%2F%2Fadmin%3A{LEAK_MARKER}%4010.0.0.1%3A554%2Fstream1": (
                "url: http://127.0.0.1:1984/api/streams?name=cam"
                "&src=rtsp%3A%2F%2F*:*%4010.0.0.1%3A554%2Fstream1"
            ),
            f"src=rtsp:%2F%2Fadmin:{LEAK_MARKER}%4010.0.0.1:554%2Fs&detailed=true": (
                "src=rtsp:%2F%2F*:*%4010.0.0.1:554%2Fs&detailed=true"
            ),
            f"src=rtsp%3a%2f%2fadmin%3a{LEAK_MARKER}%2540x%4010.0.0.1%2fs": (
                "src=rtsp%3a%2f%2f*:*%4010.0.0.1%2fs"
            ),
            f"src=tapo%3A%2F%2F{LEAK_MARKER}%4010.0.0.2": (
                "src=tapo%3A%2F%2F*:*%4010.0.0.2"
            ),
            f"src=rtsp%3A%2F%2Fadmin%3Aab%40{LEAK_MARKER}%4010.0.0.1%2Fs": (
                "src=rtsp%3A%2F%2F*:*%4010.0.0.1%2Fs"
            ),
        }
        for raw, expected in cases.items():
            with self.subTest(raw=raw):
                masked = scrub_encoded_credentials(raw)
                self.assertEqual(masked, expected)
                self.assertNotIn(LEAK_MARKER, masked)
                self.assertEqual(scrub_encoded_credentials(masked), masked)

    def test_masks_percent_encoded_query_and_path_credentials(self) -> None:
        cases = [
            (
                f"src=http%3A%2F%2F10.0.0.1%2Fflv%3Fport%3D1935%26user%3Dadmin%26password%3D{LEAK_MARKER}%23video%3Dcopy&other=1",
                "other=1",
            ),
            (
                f"src=http%3A%2F%2F10.0.0.1%3A80%2Fflv%3Fport%3D1935%26password%3Dab%40{LEAK_MARKER}&other=1",
                "other=1",
            ),
            (
                f"src=rtsp%3A%2F%2F10.0.0.1%3A554%2Fuser%3Dadmin_password%3D{LEAK_MARKER}_channel%3D1&detailed=true",
                "detailed=true",
            ),
            (
                f"src=nest%3A%3Fclient_id%3Dabc%26client_secret%3D{LEAK_MARKER}%26refresh_token%3D{LEAK_MARKER}2",
                "client_id%3Dabc",
            ),
            (
                f"src=homekit%3A%2F%2F10.0.0.1%3Fclient_private%3D{LEAK_MARKER}&ok=1",
                "ok=1",
            ),
            (
                f"url=http%3A%2F%2F10.0.0.1%2Fapi%3Fapi_key%3D{LEAK_MARKER}&ok=1",
                "ok=1",
            ),
            (
                f"url=http%3A%2F%2F10.0.0.1%2Fapi%3Fapi-key%3D{LEAK_MARKER}&ok=1",
                "ok=1",
            ),
            (
                f"url=http%3A%2F%2F10.0.0.1%2Fapi%3Fx-api-key%3D{LEAK_MARKER}&ok=1",
                "ok=1",
            ),
            (
                f"?cameras%2Efront%2Eonvif%2Epassword%3D{LEAK_MARKER}&ok=1",
                "ok=1",
            ),
        ]
        for raw, preserved in cases:
            with self.subTest(raw=raw):
                masked = scrub_encoded_credentials(raw)
                self.assertNotIn(LEAK_MARKER, masked)
                self.assertIn(preserved, masked)
                self.assertEqual(scrub_encoded_credentials(masked), masked)

    def test_masks_raw_path_hyphen_and_dotted_credentials(self) -> None:
        cases = {
            f"rtsp://10.0.0.1:554/user=admin_password={LEAK_MARKER}_channel=1": (
                "rtsp://10.0.0.1:554/user=admin_password=*"
            ),
            f"?cameras.front.onvif.password={LEAK_MARKER}&a=1": (
                "?cameras.front.onvif.password=*&a=1"
            ),
            f"cameras.front.onvif.password={LEAK_MARKER}&a=1": (
                "cameras.front.onvif.password=*&a=1"
            ),
            f"http://h/x?api-key={LEAK_MARKER}&x-api-key={LEAK_MARKER}2&a=1": (
                "http://h/x?api-key=*&x-api-key=*&a=1"
            ),
        }
        for raw, expected in cases.items():
            with self.subTest(raw=raw):
                masked = scrub_encoded_credentials(raw)
                self.assertEqual(masked, expected)
                self.assertNotIn(LEAK_MARKER, masked)
                self.assertEqual(scrub_encoded_credentials(masked), masked)

    def test_scrub_log_text_masks_raw_path_and_query_passwords_containing_at(
        self,
    ) -> None:
        fake_builtin = types.ModuleType("frigate.util.builtin")
        setattr(
            fake_builtin,
            "clean_camera_user_pass",
            _builtin_clean_camera_user_pass_stub,
        )
        fake_util = types.ModuleType("frigate.util")
        setattr(fake_util, "builtin", fake_builtin)
        fake_frigate = types.ModuleType("frigate")
        setattr(fake_frigate, "util", fake_util)

        delimiter_chars = (")", "'", '"', "]", "}", "<", ">")
        cases = [
            f"rtsp://h:554/user=a_password=ab@{LEAK_MARKER}",
            f"rtsp://h:554/user=a_password=ab@{LEAK_MARKER}_channel=1",
            f"Opening 'rtsp://h:554/user=a_password=ab@{LEAK_MARKER}' failed",
            f"Opening 'rtsp://h:554/user=a_password=a'b@{LEAK_MARKER}' failed",
            *(
                f"rtsp://h:554/user=a_password=a{ch}b@{LEAK_MARKER}"
                for ch in delimiter_chars
            ),
            *(
                f"rtsp://h:554/live?token=a{ch}b@{LEAK_MARKER}"
                for ch in delimiter_chars
            ),
            f"rtsp://h:554/user%3Da_password%3Dab@{LEAK_MARKER}",
            f"rtsp://h:554/live?api-key=ab@{LEAK_MARKER}",
            f"rtsp://h:554/live?x-api-key=ab@{LEAK_MARKER}",
            f"rtsp://h:554/live?cameras.front.onvif.password=ab@{LEAK_MARKER}",
            f"rtsp://admin:{LEAK_MARKER}/token=zz@10.0.0.1/live",
            f"rtsp%3A%2F%2Fh%3A554%2Fuser%3Da_password%3Dab%40{LEAK_MARKER}",
            f"rtsp://h:554/user=a_password=ab%40{LEAK_MARKER}",
            f"rtsp://h/user=a_password=ab@{LEAK_MARKER}",
        ]
        with patch.dict(
            sys.modules,
            {
                "frigate": fake_frigate,
                "frigate.util": fake_util,
                "frigate.util.builtin": fake_builtin,
            },
        ):
            for raw in cases:
                with self.subTest(raw=raw):
                    masked = scrub_log_text(raw)
                    self.assertNotIn(LEAK_MARKER, masked)
                    self.assertEqual(scrub_log_text(masked), masked)

            # Standard userinfo with '@' in password still preserves host/path.
            normal = scrub_log_text(f"rtsp://admin:ab@{LEAK_MARKER}@10.0.0.1:554/live")
            self.assertEqual(normal, "rtsp://*:*@10.0.0.1:554/live")
            self.assertNotIn(LEAK_MARKER, normal)
            # Trailing quote around ffmpeg error URL stays intact even when the
            # password itself contains a quote before '@'.
            quoted = scrub_log_text(
                f"Opening 'rtsp://h:554/user=a_password=a'b@{LEAK_MARKER}' failed"
            )
            self.assertEqual(quoted, "Opening 'rtsp://*:*@' failed")

    def test_scrub_log_text_r2_r3_table_and_edge_cases(self) -> None:
        fake_builtin = types.ModuleType("frigate.util.builtin")
        setattr(
            fake_builtin,
            "clean_camera_user_pass",
            _builtin_clean_camera_user_pass_stub,
        )
        fake_util = types.ModuleType("frigate.util")
        setattr(fake_util, "builtin", fake_builtin)
        fake_frigate = types.ModuleType("frigate")
        setattr(fake_frigate, "util", fake_util)

        secret1 = "TAILSECRET"
        secret2 = "SECONDSECRET"
        # (name, input, expected, forbidden_substrings)
        cases: list[tuple[str, str, str, tuple[str, ...]]] = [
            # R2 recheck examples: quote/bracket in path, dotted, or hyphenated
            # passwords without '@' or without port must never leak the tail.
            (
                "r2_path_paren_no_at",
                f"rtsp://h:554/user=a_password=abc){secret1}",
                "rtsp://h:554/user=a_password=*",
                (secret1, "abc"),
            ),
            (
                "r2_path_paren_no_port_with_at",
                f"rtsp://h/user=a_password=a)b@{secret1}",
                "rtsp://h/user=a_password=*",
                (secret1,),
            ),
            (
                "r2_dotted_bracket",
                f"rtsp://h:554/live?cameras.front.onvif.password=ab]{secret1}",
                "rtsp://h:554/live?cameras.front.onvif.password=*",
                (secret1,),
            ),
            (
                "r2_hyphen_api_key_quote",
                f'rtsp://h:554/live?api-key=ab"{secret1}',
                "rtsp://h:554/live?api-key=*",
                (secret1,),
            ),
            (
                "r2_encoded_path_paren",
                f"rtsp%3A%2F%2Fh%3A554%2Fuser%3Da_password%3Dabc){secret1}",
                "rtsp%3A%2F%2Fh%3A554%2Fuser%3D*",
                (secret1,),
            ),
            (
                "r2_encoded_userinfo_paren",
                f"src=rtsp%3A%2F%2Fadmin%3Aa)b{secret1}%4010.0.0.1%2Flive&ok=1",
                "src=rtsp%3A%2F%2F*:*%4010.0.0.1%2Flive&ok=1",
                (secret1,),
            ),
            (
                "r2_trailing_bracket_before_amp_not_leaked",
                f"rtsp://h:554/live?api-key=ab{secret1}]&ok=1",
                "rtsp://h:554/live?api-key=*&ok=1",
                (secret1, "]"),
            ),
            # B1 regression tests: scheme separators inside values must not cut
            # masking early for path-style, dotted, hyphenated, or encoded forms.
            (
                "b1_path_scheme_sep",
                f"rtsp://h:554/user=a_password=ab://c{secret1}",
                "rtsp://h:554/user=a_password=*",
                (secret1, "://c"),
            ),
            (
                "b1_dotted_scheme_sep",
                f"rtsp://10.0.0.1:554/live?cameras.front.onvif.password=ab://{secret1}",
                "rtsp://10.0.0.1:554/live?cameras.front.onvif.password=*",
                (secret1, "*://"),
            ),
            (
                "b1_x_api_key_scheme_sep",
                f"http://h/api?x-api-key=ab://{secret1}&a=1",
                "http://h/api?x-api-key=*&a=1",
                (secret1, "*://"),
            ),
            (
                "b1_encoded_api_key_encoded_scheme_sep",
                f"src=http%3A%2F%2Fh%2Fx%3Fapi-key%3Dab%3A%2F%2F{secret1}",
                "src=http%3A%2F%2Fh%2Fx%3Fapi-key%3D*",
                (secret1,),
            ),
            (
                "b1_encoded_path_raw_scheme_sep",
                f"src=rtsp%3A%2F%2Fh%3A554%2Fuser%3Da_password%3Dab://c{secret1}",
                "src=rtsp%3A%2F%2Fh%3A554%2Fuser%3D*",
                (secret1, "://c"),
            ),
            # R1 regression tests: whole-URL credential-key masks must not stop
            # at a scheme separator after '@' or '%40'.
            (
                "r1_encoded_port_brace_at_scheme_sep",
                f"src=http%3A%2F%2Fh:554%2Fx%3Fapi-key%3Dab}}c%40%3A%2F%2F{secret1}",
                "src=http%3A%2F%2F*:*@",
                (secret1,),
            ),
            (
                "r1_encoded_port_path_brace_at_scheme_sep",
                f"src=rtsp%3A%2F%2Fh%3A554%2Fuser%3Da_password%3Dab}}c%40x%3A%2F%2F{secret1}",
                "src=rtsp%3A%2F%2F*:*@",
                (secret1,),
            ),
            (
                "r1_raw_port_path_at_scheme_sep",
                "rtsp://h:554/user=a_password=abc@x://TAIL",
                "rtsp://*:*@",
                ("TAIL", "://TAIL"),
            ),
            # S1 pinned trade-offs: trailing punctuation on a bare password
            # stays visible so sentence/list wrappers survive; body stays masked.
            (
                "s1_trailing_period_on_bare_password",
                "rtsp://h:554/user=a_password=hunter2.",
                "rtsp://h:554/user=a_password=*.",
                ("hunter2",),
            ),
            (
                "s1_trailing_semicolon_on_bare_password",
                "rtsp://h:554/user=a_password=x.y:z;",
                "rtsp://h:554/user=a_password=*;",
                ("x.y:z",),
            ),
            (
                "s1_all_delimiters_bare_password",
                "rtsp://h:554/live?api-key=..;;",
                "rtsp://h:554/live?api-key=*..;;",
                (),
            ),
            # R3 recheck examples: surrounding wrapper and sentence/list
            # punctuation survive while credentials stay masked.
            (
                "r3_argv_list_comma",
                f"['ffmpeg', '-i', 'rtsp://h:554/user=a_password=ab@{secret1}', '-c', 'copy']",
                "['ffmpeg', '-i', 'rtsp://*:*@', '-c', 'copy']",
                (secret1,),
            ),
            (
                "r3_parens_colon",
                f"(rtsp://h:554/user=a_password=ab@{secret1}): refused",
                "(rtsp://*:*@): refused",
                (secret1,),
            ),
            (
                "r3_compact_json_prefers_overmasking",
                f'{{"url":"rtsp://h:554/user=a_password=ab@{secret1}","camera":"front","error":"timeout"}}',
                '{"url":"rtsp://*:*@"}',
                (secret1,),
            ),
            (
                "r3_spaced_json_preserves_fields",
                f'{{"url": "rtsp://h:554/user=a_password=ab@{secret1}", "camera": "front", "error": "timeout"}}',
                '{"url": "rtsp://*:*@", "camera": "front", "error": "timeout"}',
                (secret1,),
            ),
            (
                "r3_quoted_r2_path_keeps_quotes",
                f"Opening 'rtsp://h:554/user=a_password=abc){secret1}' failed",
                "Opening 'rtsp://h:554/user=a_password=*' failed",
                (secret1,),
            ),
            (
                "r3_argv_list_r2_path",
                f"['ffmpeg', '-i', 'rtsp://h:554/user=a_password=abc){secret1}', '-c', 'copy']",
                "['ffmpeg', '-i', 'rtsp://h:554/user=a_password=*', '-c', 'copy']",
                (secret1,),
            ),
            (
                "r3_parens_colon_dotted",
                f"(rtsp://h:554/live?cameras.front.onvif.password=ab]{secret1}): refused",
                "(rtsp://h:554/live?cameras.front.onvif.password=*): refused",
                (secret1,),
            ),
            (
                "r3_bracket_semicolon_api_key",
                f'[rtsp://h:554/live?api-key=ab"{secret1}]; retry',
                "[rtsp://h:554/live?api-key=*]; retry",
                (secret1,),
            ),
            (
                "r3_angle_period",
                f"<rtsp://h:554/user=a_password=ab@{secret1}>.",
                "<rtsp://*:*@>.",
                (secret1,),
            ),
            (
                "r3_encoded_parens_colon",
                f"(rtsp%3A%2F%2Fh%3A554%2Fuser%3Da_password%3Dab%40{secret1}): refused",
                "(rtsp%3A%2F%2F*:*@): refused",
                (secret1,),
            ),
            # Ports, no ports, and IPv6 hosts.
            (
                "port_userinfo",
                f"rtsp://admin:{secret1}@10.0.0.1:554/live",
                "rtsp://*:*@10.0.0.1:554/live",
                (secret1,),
            ),
            (
                "no_port_userinfo",
                f"rtsp://admin:{secret1}@10.0.0.1/live",
                "rtsp://*:*@10.0.0.1/live",
                (secret1,),
            ),
            (
                "ipv6_port_userinfo",
                f"rtsp://admin:{secret1}@[::1]:554/live",
                "rtsp://*:*@[::1]:554/live",
                (secret1,),
            ),
            (
                "ipv6_userinfo_with_at_in_password",
                f"rtsp://admin:p@{secret1}@[2001:db8::1]:554/live",
                "rtsp://*:*@[2001:db8::1]:554/live",
                (secret1,),
            ),
            (
                "ipv6_port_path_style_paren_and_at",
                f"rtsp://[::1]:554/user=a_password=a)b@{secret1}",
                "rtsp://[::1]:554/user=a_password=*",
                (secret1,),
            ),
            (
                "ipv6_no_port_hyphen_api_key",
                f'rtsp://[::1]/live?api-key=ab"{secret1}',
                "rtsp://[::1]/live?api-key=*",
                (secret1,),
            ),
            (
                "ipv6_dotted_query_preserves_following_param",
                f"http://[fe80::1]:8080/api?cameras.front.onvif.password=ab]{secret1}&ok=1",
                "http://[fe80::1]:8080/api?cameras.front.onvif.password=*&ok=1",
                (secret1,),
            ),
            # user:pass@ vs path-style and query strings.
            (
                "userinfo_with_quote_and_paren_in_argv",
                f"['ffmpeg', '-i', 'rtsp://admin:a'b){secret1}@10.0.0.1:554/live', '-c', 'copy']",
                "['ffmpeg', '-i', 'rtsp://*:*@10.0.0.1:554/live', '-c', 'copy']",
                (secret1,),
            ),
            (
                "userinfo_plus_query_api_key",
                f'rtsp://admin:{secret1}@10.0.0.1:554/live?api-key=ab"{secret2}',
                "rtsp://*:*@10.0.0.1:554/live?api-key=*",
                (secret1, secret2),
            ),
            (
                "standard_query_params_preserve_trailing_param",
                f"http://10.0.0.1:80/flv?user=admin&password=a){secret1}&stream=0",
                "http://10.0.0.1:80/flv?user=*&password=*&stream=0",
                (secret1,),
            ),
            (
                "x_api_key_query_param",
                f"http://10.0.0.1/api?x-api-key=ab'{secret1}&camera=front",
                "http://10.0.0.1/api?x-api-key=*&camera=front",
                (secret1,),
            ),
            # Multiple URLs per line.
            (
                "multi_url_quoted_sentence",
                f"Opening 'rtsp://h:554/user=a_password=ab@{secret1}' and 'rtsp://h:554/live?api-key=ab\"{secret2}' failed",
                "Opening 'rtsp://*:*@' and 'rtsp://h:554/live?api-key=*' failed",
                (secret1, secret2),
            ),
            (
                "multi_url_userinfo_and_ipv6_path",
                f"rtsp://admin:{secret1}@10.0.0.1:554/s1 rtsp://[::1]:554/user=a_password=a){secret2}",
                "rtsp://*:*@10.0.0.1:554/s1 rtsp://[::1]:554/user=a_password=*",
                (secret1, secret2),
            ),
            (
                "multi_url_comma_separated_userinfo",
                f"rtsp://admin:{secret1}@10.0.0.1:554/s1,rtsp://admin:{secret2}@10.0.0.2:554/s2",
                "rtsp://*:*@10.0.0.1:554/s1,rtsp://*:*@10.0.0.2:554/s2",
                (secret1, secret2),
            ),
            (
                "multi_url_argv_list",
                f"['rtsp://h:554/user=a_password=ab@{secret1}', 'rtsp://h:554/live?cameras.front.onvif.password=ab]{secret2}']",
                "['rtsp://*:*@', 'rtsp://h:554/live?cameras.front.onvif.password=*']",
                (secret1, secret2),
            ),
            # No credentials (unchanged).
            (
                "no_creds_ipv4",
                "rtsp://10.0.0.2:554/live",
                "rtsp://10.0.0.2:554/live",
                (),
            ),
            (
                "no_creds_ipv6",
                "rtsp://[::1]:554/live",
                "rtsp://[::1]:554/live",
                (),
            ),
            (
                "no_creds_argv_list",
                "['ffmpeg', '-i', 'rtsp://10.0.0.2:554/live', '-c', 'copy']",
                "['ffmpeg', '-i', 'rtsp://10.0.0.2:554/live', '-c', 'copy']",
                (),
            ),
            (
                "no_creds_email_query",
                "(http://10.0.0.1/snap.jpg?email=me@example.com): ok",
                "(http://10.0.0.1/snap.jpg?email=me@example.com): ok",
                (),
            ),
            (
                "no_creds_compact_json",
                '{"url":"rtsp://10.0.0.2:554/live","camera":"front"}',
                '{"url":"rtsp://10.0.0.2:554/live","camera":"front"}',
                (),
            ),
            (
                "no_creds_plain_text",
                "Camera front_door is not responding",
                "Camera front_door is not responding",
                (),
            ),
        ]

        with patch.dict(
            sys.modules,
            {
                "frigate": fake_frigate,
                "frigate.util": fake_util,
                "frigate.util.builtin": fake_builtin,
            },
        ):
            for name, raw, expected, forbidden in cases:
                with self.subTest(case=name):
                    masked = scrub_log_text(raw)
                    self.assertEqual(masked, expected)
                    for secret in forbidden:
                        self.assertNotIn(secret, masked)
                    self.assertEqual(scrub_log_text(masked), masked)

            for ch in (")", "'", '"', "]", "}", "<", ">"):
                for raw in (
                    f"rtsp://h:554/user=a_password=a{ch}{secret1}",
                    f"rtsp://h/user=a_password=a{ch}b@{secret1}",
                    f"rtsp://h:554/live?cameras.front.onvif.password=a{ch}{secret1}",
                    f"rtsp://h:554/live?api-key=a{ch}{secret1}",
                    f"rtsp://h:554/live?x-api-key=a{ch}{secret1}",
                ):
                    with self.subTest(ch=ch, raw=raw):
                        masked = scrub_log_text(raw)
                        self.assertNotIn(secret1, masked)
                        self.assertEqual(scrub_log_text(masked), masked)

    def test_linear_time_on_raw_urls_with_repeated_separators(self) -> None:
        start = time.perf_counter()
        mask_raw_credential_urls("rtsp://h:554/" + "?a." * 4000 + "@x")
        mask_raw_credential_urls("rtsp://u:p@" * 5000)
        mask_raw_credential_urls(
            "rtsp://h:554/user=a_password=" + ")'\"]}<>" * 5000 + "@TAIL"
        )
        mask_raw_credential_urls("rtsp://h:554/user=a_password=ab@" + ")" * 40000)
        self.assertLess(time.perf_counter() - start, 1.0)

    def test_safe_strings_and_commas_survive(self) -> None:
        for line in (
            "rtsp://10.0.0.2:554/live",
            "rtsp%3A%2F%2F10.0.0.2%3A554%2Flive",
            "rtsp%3A%2F%2Fa%2Fx,rtsp%3A%2F%2Fb%2Fy",
            "http://10.0.0.1/snap.jpg?email=me@x.com",
            "http://h/x?auth=a&author=b&user_agent=d&private=1&passthrough=1",
            "/assets/index.pass=1.js",
            "/api/export/1/?name=my.pass=word",
            "Camera front_door is not responding",
        ):
            with self.subTest(line=line):
                self.assertEqual(scrub_encoded_credentials(line), line)

    def test_linear_time_on_repeated_separators_and_underscores(self) -> None:
        start = time.perf_counter()
        scrub_encoded_credentials("%3A%2F%2F%3A" * 20000)
        scrub_encoded_credentials("rtsp%3A%2F%2F" + "u%3Ap%40" * 10000)
        scrub_encoded_credentials("_" * 16000 + " x=1")
        scrub_encoded_credentials("a_" * 8000 + " x=1")
        scrub_encoded_credentials("_" * 16000 + "%3D1")
        scrub_encoded_credentials("?a." * 8000 + "x=1")
        self.assertLess(time.perf_counter() - start, 1.0)

    def test_scrub_onvif_probe_result_copies_without_mutating(self) -> None:
        original = {
            "success": True,
            "rtsp_candidates": [
                {
                    "source": "GetStreamUri",
                    "uri": f"rtsp://admin:{LEAK_MARKER}@10.0.0.7/main",
                }
            ],
            "rtsp_tested": [
                {
                    "source": "GetStreamUri",
                    "uri": f"rtsp://admin:{LEAK_MARKER}@10.0.0.7/main",
                    "ok": True,
                }
            ],
        }
        cleaned = scrub_onvif_probe_result(
            original, lambda value: value.replace(LEAK_MARKER, "***")
        )
        self.assertNotIn(LEAK_MARKER, str(cleaned))
        self.assertIn(LEAK_MARKER, original["rtsp_candidates"][0]["uri"])
        self.assertIn(LEAK_MARKER, original["rtsp_tested"][0]["uri"])


if __name__ == "__main__":
    unittest.main()
