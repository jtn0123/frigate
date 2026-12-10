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
