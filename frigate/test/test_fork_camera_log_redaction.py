"""Camera passwords stay out of server logs and probe responses are uncached (E56)."""

import logging
from subprocess import CompletedProcess
from unittest.mock import AsyncMock, MagicMock, patch

import requests
from onvif import ONVIFError

from frigate.api import camera as camera_api
from frigate.config import FrigateConfig
from frigate.fork.credential_scrub import scrub_log_text
from frigate.models import Event, Recordings, ReviewSegment
from frigate.test.http_api.base_http_test import AuthTestClient, BaseTestHttp
from frigate.util.builtin import clean_camera_user_pass

LEAK_MARKER = "S3cr3t-E56-LogCheck"


def _response(ok: bool = True, status: int = 200, text: str = "") -> MagicMock:
    response = MagicMock()
    response.ok = ok
    response.status_code = status
    response.text = text
    response.json.return_value = {}
    return response


def _onvif_camera(*, stream_uris: list[dict[str, str]]) -> MagicMock:
    camera = MagicMock()
    device = MagicMock()
    device.GetDeviceInformation = AsyncMock(
        return_value={"Manufacturer": "Acme", "Model": "C1", "FirmwareVersion": "1.0"}
    )
    camera.create_devicemgmt_service = AsyncMock(return_value=device)

    media = MagicMock()
    media.GetProfiles = AsyncMock(return_value=[{"token": "main"}])
    media.GetStreamUri = AsyncMock(side_effect=stream_uris)
    camera.create_media_service = AsyncMock(return_value=media)

    camera.create_ptz_service = AsyncMock(side_effect=ONVIFError("no ptz"))
    camera.close = AsyncMock()
    return camera


class TestCameraLogRedaction(BaseTestHttp):
    def setUp(self) -> None:
        super().setUp([Event, Recordings, ReviewSegment])
        self.app = self.create_app()

    def tearDown(self) -> None:
        self.app.dependency_overrides.clear()
        super().tearDown()

    def test_ffprobe_snapshot_scrubs_ffmpeg_stderr_in_error_log(self) -> None:
        stderr = (
            f"rtsp://admin:{LEAK_MARKER}@10.0.0.1:554/stream1: 401 Unauthorized\n"
            f"http://10.0.0.1/flv?user=admin&password={LEAK_MARKER}"
        )
        with (
            patch.object(
                camera_api, "run_ffmpeg_snapshot", return_value=(None, stderr)
            ),
            self.assertLogs("frigate.api.camera", level="ERROR") as logs,
            AuthTestClient(self.app) as client,
        ):
            response = client.get(
                "/ffprobe/snapshot",
                params={"url": f"rtsp://admin:{LEAK_MARKER}@10.0.0.1:554/stream1"},
            )

        self.assertEqual(response.status_code, 500)
        joined = "\n".join(logs.output)
        self.assertNotIn(LEAK_MARKER, joined)
        self.assertIn("rtsp://*:*@10.0.0.1:554/stream1", joined)

    def test_go2rtc_add_stream_scrubs_error_text_and_never_returns_raw_body(
        self,
    ) -> None:
        raw_reply = (
            f"failed to open rtsp://admin:{LEAK_MARKER}@10.0.0.1/s "
            f"(rtsp%3A%2F%2Fadmin%3A{LEAK_MARKER}%4010.0.0.1%2Fs)"
        )
        with (
            patch.object(
                camera_api.requests,
                "put",
                return_value=_response(False, status=500, text=raw_reply),
            ),
            self.assertLogs("frigate.api.camera", level="ERROR") as logs,
            AuthTestClient(self.app) as client,
        ):
            response = client.put(
                "/go2rtc/streams/wizard_cam",
                params={"src": f"rtsp://admin:{LEAK_MARKER}@10.0.0.1/s"},
            )

        self.assertEqual(response.status_code, 500)
        self.assertEqual(
            response.json(), {"success": False, "message": "Failed to add stream"}
        )
        self.assertNotIn(LEAK_MARKER, response.text)
        self.assertNotIn(LEAK_MARKER, "\n".join(logs.output))

    def test_go2rtc_add_stream_request_exception_logs_scrubbed_reason_without_traceback(
        self,
    ) -> None:
        # requests.put with params percent-encodes src inside the exception text.
        encoded_error = requests.ConnectionError(
            "HTTPConnectionPool(host='127.0.0.1', port=1984): Max retries exceeded "
            "with url: /api/streams?name=wizard_cam"
            f"&src=rtsp%3A%2F%2Fadmin%3A{LEAK_MARKER}%4010.0.0.1%3A554%2Fs"
            f"&fallback=http%3A%2F%2F10.0.0.1%2Fflv%3Fpassword%3D{LEAK_MARKER}"
        )
        with (
            patch.object(
                camera_api,
                "substitute_frigate_vars",
                return_value=f"rtsp://admin:{LEAK_MARKER}@10.0.0.1:554/s",
            ),
            patch.object(camera_api.requests, "put", side_effect=encoded_error),
            self.assertLogs("frigate.api.camera", level="ERROR") as logs,
            AuthTestClient(self.app) as client,
        ):
            response = client.put(
                "/go2rtc/streams/wizard_cam",
                params={"src": "rtsp://admin:{FRIGATE_PW}@10.0.0.1:554/s"},
            )

        self.assertEqual(response.status_code, 500)
        self.assertEqual(
            response.json(),
            {"success": False, "message": "Error communicating with go2rtc"},
        )
        joined = "\n".join(logs.output)
        self.assertNotIn(LEAK_MARKER, joined)
        self.assertTrue(all(record.exc_info is None for record in logs.records))
        self.assertIn("ConnectionError", joined)
        self.assertIn("Max retries exceeded", joined)

    def test_onvif_probe_masks_credentials_in_debug_logs_and_disables_cache(
        self,
    ) -> None:
        camera = _onvif_camera(
            stream_uris=[{"Uri": f"rtsp://admin:{LEAK_MARKER}@10.0.0.7:554/main"}]
        )
        with (
            patch.object(
                camera_api, "_connect_onvif_camera", AsyncMock(return_value=camera)
            ),
            patch.object(
                camera_api,
                "ffprobe_stream",
                side_effect=RuntimeError(
                    f"probe failed for rtsp://admin:{LEAK_MARKER}@10.0.0.7:554/main"
                ),
            ),
            self.assertLogs("frigate.api.camera", level="DEBUG") as logs,
            AuthTestClient(self.app) as client,
        ):
            response = client.get(
                "/onvif/probe",
                params={
                    "host": "10.0.0.7",
                    "port": 8000,
                    "username": "admin",
                    "password": LEAK_MARKER,
                    "test": "true",
                },
            )

        self.assertEqual(response.status_code, 200)
        self.assertEqual(response.headers.get("cache-control"), "no-store")
        # The admin client still receives the candidate URI, while logs stay scrubbed.
        body = response.json()
        self.assertEqual(
            body["rtsp_candidates"][0]["uri"],
            f"rtsp://admin:{LEAK_MARKER}@10.0.0.7:554/main",
        )
        self.assertEqual(
            body["rtsp_tested"][0]["uri"],
            f"rtsp://admin:{LEAK_MARKER}@10.0.0.7:554/main",
        )
        joined = "\n".join(logs.output)
        self.assertNotIn(LEAK_MARKER, joined)
        self.assertIn("rtsp://*:*@10.0.0.7:554/main", joined)

    def test_onvif_probe_error_log_scrubs_exception_credentials(self) -> None:
        with (
            patch.object(
                camera_api,
                "_connect_onvif_camera",
                AsyncMock(
                    side_effect=ONVIFError(
                        f"failed auth at http://admin:{LEAK_MARKER}@10.0.0.7/onvif"
                    )
                ),
            ),
            self.assertLogs("frigate.api.camera", level="WARNING") as logs,
            AuthTestClient(self.app) as client,
        ):
            response = client.get("/onvif/probe", params={"host": "10.0.0.7"})

        self.assertEqual(response.status_code, 400)
        self.assertNotIn(LEAK_MARKER, "\n".join(logs.output))

    def test_ffprobe_response_sends_cache_control_no_store(self) -> None:
        ok = CompletedProcess(args=[], returncode=0, stdout=b"{}", stderr=b"")
        with (
            patch.object(camera_api, "ffprobe_stream", return_value=ok),
            AuthTestClient(self.app) as client,
        ):
            response = client.get(
                "/ffprobe",
                params={"paths": f"rtsp://admin:{LEAK_MARKER}@10.0.0.1:554/live"},
            )

        self.assertEqual(response.status_code, 200)
        self.assertEqual(response.headers.get("cache-control"), "no-store")

    @patch.dict("frigate.util.env._CONTAINER_ENV", {"FRIGATE_CAM_PW": LEAK_MARKER})
    @patch.dict("frigate.util.env.FRIGATE_ENV_VARS", {"FRIGATE_CAM_PW": LEAK_MARKER})
    def test_startup_resolution_probe_failure_scrubs_resolved_input_path(self) -> None:
        config_data = {
            "mqtt": {"host": "mqtt"},
            "cameras": {
                "back": {
                    "ffmpeg": {
                        "inputs": [
                            {
                                "path": "rtsp://admin:{FRIGATE_CAM_PW}@10.0.0.1:554/video",
                                "roles": ["detect"],
                            }
                        ]
                    }
                }
            },
        }
        with (
            patch(
                "frigate.config.config.stream_info_retriever.get_stream_info",
                side_effect=RuntimeError("ffprobe timed out"),
            ),
            self.assertLogs("frigate.config.config", level=logging.WARNING) as logs,
        ):
            FrigateConfig(**config_data)

        joined = "\n".join(logs.output)
        self.assertNotIn(LEAK_MARKER, joined)
        self.assertIn("rtsp://*:*@10.0.0.1:554/video", joined)

    def test_scrub_log_text_masks_percent_encoded_without_changing_clean_camera_user_pass(
        self,
    ) -> None:
        encoded = (
            "http://127.0.0.1:1984/api/streams?name=cam"
            f"&src=rtsp%3A%2F%2Fadmin%3A{LEAK_MARKER}%4010.0.0.1%3A554%2Fs"
            f"&alt=http%3A%2F%2F10.0.0.1%2Fflv%3Fpassword%3D{LEAK_MARKER}"
        )
        cleaned = scrub_log_text(encoded)
        self.assertNotIn(LEAK_MARKER, cleaned)
        self.assertEqual(scrub_log_text(cleaned), cleaned)

        path_style = (
            "rtsp://10.0.0.1:554/user=admin_password=abc_channel=1_stream=0.sdp"
        )
        self.assertEqual(clean_camera_user_pass(path_style), path_style)
        self.assertNotIn("abc", scrub_log_text(path_style))

        at_tail_cases = [
            f"rtsp://h:554/user=a_password=ab@{LEAK_MARKER}",
            *(
                f"rtsp://h:554/user=a_password=a{ch}b@{LEAK_MARKER}"
                for ch in (")", "'", '"', "]", "}", "<", ">")
            ),
            f"Opening 'rtsp://h:554/user=a_password=a'b@{LEAK_MARKER}' failed",
            f"rtsp://h:554/live?api-key=ab@{LEAK_MARKER}",
            f"rtsp://h:554/live?cameras.front.onvif.password=ab@{LEAK_MARKER}",
            f"rtsp://admin:{LEAK_MARKER}/token=zz@10.0.0.1/live",
            f"rtsp%3A%2F%2Fh%3A554%2Fuser%3Da_password%3Dab%40{LEAK_MARKER}",
        ]
        for raw in at_tail_cases:
            with self.subTest(raw=raw):
                masked = scrub_log_text(raw)
                self.assertNotIn(LEAK_MARKER, masked)
                self.assertEqual(scrub_log_text(masked), masked)

        # clean_camera_user_pass stays unchanged for config-save round-trips.
        self.assertEqual(
            clean_camera_user_pass(f"rtsp://admin:{LEAK_MARKER}@10.0.0.1:554/live"),
            "rtsp://*:*@10.0.0.1:554/live",
        )

    def test_scrub_log_text_r2_r3_residuals_and_edge_cases(self) -> None:
        secret2 = "Second-Secret-E63"
        # (name, input, expected, forbidden_substrings)
        cases: list[tuple[str, str, str, tuple[str, ...]]] = [
            # R2 recheck examples: no password tail leaks after quote or bracket.
            (
                "r2_path_paren_no_at",
                f"rtsp://h:554/user=a_password=abc){LEAK_MARKER}",
                "rtsp://h:554/user=a_password=*",
                (LEAK_MARKER, "abc"),
            ),
            (
                "r2_path_paren_no_port_with_at",
                f"rtsp://h/user=a_password=a)b@{LEAK_MARKER}",
                "rtsp://h/user=a_password=*",
                (LEAK_MARKER,),
            ),
            (
                "r2_dotted_bracket",
                f"rtsp://h:554/live?cameras.front.onvif.password=ab]{LEAK_MARKER}",
                "rtsp://h:554/live?cameras.front.onvif.password=*",
                (LEAK_MARKER,),
            ),
            (
                "r2_hyphen_api_key_quote",
                f'rtsp://h:554/live?api-key=ab"{LEAK_MARKER}',
                "rtsp://h:554/live?api-key=*",
                (LEAK_MARKER,),
            ),
            (
                "r2_trailing_bracket_before_amp",
                f"rtsp://h:554/live?api-key=ab{LEAK_MARKER}]&ok=1",
                "rtsp://h:554/live?api-key=*&ok=1",
                (LEAK_MARKER, "]"),
            ),
            # B1 regression tests: scheme separators inside values stay masked.
            (
                "b1_path_scheme_sep",
                f"rtsp://h:554/user=a_password=ab://c{LEAK_MARKER}",
                "rtsp://h:554/user=a_password=*",
                (LEAK_MARKER, "://c"),
            ),
            (
                "b1_dotted_scheme_sep",
                f"rtsp://10.0.0.1:554/live?cameras.front.onvif.password=ab://{LEAK_MARKER}",
                "rtsp://10.0.0.1:554/live?cameras.front.onvif.password=*",
                (LEAK_MARKER, "*://"),
            ),
            (
                "b1_x_api_key_scheme_sep",
                f"http://h/api?x-api-key=ab://{LEAK_MARKER}&a=1",
                "http://h/api?x-api-key=*&a=1",
                (LEAK_MARKER, "*://"),
            ),
            (
                "b1_encoded_api_key_encoded_scheme_sep",
                f"src=http%3A%2F%2Fh%2Fx%3Fapi-key%3Dab%3A%2F%2F{LEAK_MARKER}",
                "src=http%3A%2F%2Fh%2Fx%3Fapi-key%3D*",
                (LEAK_MARKER,),
            ),
            (
                "b1_encoded_path_raw_scheme_sep",
                f"src=rtsp%3A%2F%2Fh%3A554%2Fuser%3Da_password%3Dab://c{LEAK_MARKER}",
                "src=rtsp%3A%2F%2Fh%3A554%2Fuser%3D*",
                (LEAK_MARKER, "://c"),
            ),
            # R1 regression tests: whole-URL credential-key masks must not stop
            # at a scheme separator after '@' or '%40'.
            (
                "r1_encoded_port_brace_at_scheme_sep",
                f"src=http%3A%2F%2Fh:554%2Fx%3Fapi-key%3Dab}}c%40%3A%2F%2F{LEAK_MARKER}",
                "src=http%3A%2F%2F*:*@",
                (LEAK_MARKER,),
            ),
            (
                "r1_encoded_port_path_brace_at_scheme_sep",
                f"src=rtsp%3A%2F%2Fh%3A554%2Fuser%3Da_password%3Dab}}c%40x%3A%2F%2F{LEAK_MARKER}",
                "src=rtsp%3A%2F%2F*:*@",
                (LEAK_MARKER,),
            ),
            (
                "r1_raw_port_path_at_scheme_sep",
                "rtsp://h:554/user=a_password=abc@x://TAIL",
                "rtsp://*:*@",
                ("TAIL", "://TAIL"),
            ),
            # S1 pinned trade-offs: trailing punctuation on bare passwords stays
            # visible so sentence/list wrappers survive; body stays masked.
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
            # R3 recheck examples: surrounding punctuation survives where safe.
            (
                "r3_argv_list_comma",
                f"['ffmpeg', '-i', 'rtsp://h:554/user=a_password=ab@{LEAK_MARKER}', '-c', 'copy']",
                "['ffmpeg', '-i', 'rtsp://*:*@', '-c', 'copy']",
                (LEAK_MARKER,),
            ),
            (
                "r3_parens_colon",
                f"(rtsp://h:554/user=a_password=ab@{LEAK_MARKER}): refused",
                "(rtsp://*:*@): refused",
                (LEAK_MARKER,),
            ),
            (
                "r3_compact_json_prefers_overmasking",
                f'{{"url":"rtsp://h:554/user=a_password=ab@{LEAK_MARKER}","camera":"front","error":"timeout"}}',
                '{"url":"rtsp://*:*@"}',
                (LEAK_MARKER,),
            ),
            (
                "r3_spaced_json_preserves_fields",
                f'{{"url": "rtsp://h:554/user=a_password=ab@{LEAK_MARKER}", "camera": "front", "error": "timeout"}}',
                '{"url": "rtsp://*:*@", "camera": "front", "error": "timeout"}',
                (LEAK_MARKER,),
            ),
            (
                "r3_quoted_r2_path",
                f"Opening 'rtsp://h:554/user=a_password=abc){LEAK_MARKER}' failed",
                "Opening 'rtsp://h:554/user=a_password=*' failed",
                (LEAK_MARKER,),
            ),
            (
                "r3_parens_colon_dotted",
                f"(rtsp://h:554/live?cameras.front.onvif.password=ab]{LEAK_MARKER}): refused",
                "(rtsp://h:554/live?cameras.front.onvif.password=*): refused",
                (LEAK_MARKER,),
            ),
            # Ports, IPv6, user:pass@ vs path-style, query strings, multi-URL, no creds.
            (
                "ipv6_port_userinfo",
                f"rtsp://admin:{LEAK_MARKER}@[::1]:554/live",
                "rtsp://*:*@[::1]:554/live",
                (LEAK_MARKER,),
            ),
            (
                "ipv6_port_path_style",
                f"rtsp://[::1]:554/user=a_password=a)b@{LEAK_MARKER}",
                "rtsp://[::1]:554/user=a_password=*",
                (LEAK_MARKER,),
            ),
            (
                "ipv6_no_port_hyphen_api_key",
                f'rtsp://[::1]/live?api-key=ab"{LEAK_MARKER}',
                "rtsp://[::1]/live?api-key=*",
                (LEAK_MARKER,),
            ),
            (
                "userinfo_and_query_combined",
                f'rtsp://admin:{LEAK_MARKER}@10.0.0.1:554/live?api-key=ab"{secret2}',
                "rtsp://*:*@10.0.0.1:554/live?api-key=*",
                (LEAK_MARKER, secret2),
            ),
            (
                "multi_url_quoted_line",
                f"Opening 'rtsp://h:554/user=a_password=ab@{LEAK_MARKER}' and 'rtsp://h:554/live?api-key=ab\"{secret2}' failed",
                "Opening 'rtsp://*:*@' and 'rtsp://h:554/live?api-key=*' failed",
                (LEAK_MARKER, secret2),
            ),
            (
                "no_creds_ipv6_and_argv",
                "['ffmpeg', '-i', 'rtsp://[::1]:554/live', '-c', 'copy']",
                "['ffmpeg', '-i', 'rtsp://[::1]:554/live', '-c', 'copy']",
                (),
            ),
            (
                "no_creds_email_query",
                "(http://10.0.0.1/snap.jpg?email=me@example.com): ok",
                "(http://10.0.0.1/snap.jpg?email=me@example.com): ok",
                (),
            ),
        ]
        for name, raw, expected, forbidden in cases:
            with self.subTest(case=name):
                masked = scrub_log_text(raw)
                self.assertEqual(masked, expected)
                for secret in forbidden:
                    self.assertNotIn(secret, masked)
                self.assertEqual(scrub_log_text(masked), masked)
