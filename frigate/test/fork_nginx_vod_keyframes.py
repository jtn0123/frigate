"""End-to-end keyframe alignment test against the real nginx-vod binary (D102).

Generates a short H.264 MP4 with a 12288 timescale whose second keyframe lands
at tick 48300 (3930.664 ms), runs probe_recording_integrity and plan_clip on
both the probed row and a simulated pre-B69 rounded 3931 row, serves each
mapping through the compiled nginx-vod with the real vod directives from
nginx.conf, and verifies that the served fMP4 stream starts on the 48300/12288
keyframe while the unshifted pre-B69 clipFrom=3931 control fails to deliver it.

Selected in the runtime CI gate (fork/scripts/test_rootless_runtime.py), which
builds the current nginx-vod-module binary. Never skips when dependencies are
missing: missing nginx, ffmpeg, or ffprobe fails the test.
"""

import asyncio
import http.client
import json
import os
import re
import shutil
import signal
import socket
import subprocess
import tempfile
import threading
import time
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from types import SimpleNamespace
from urllib.parse import urljoin

from frigate.api.media import _build_vod_clip
from frigate.fork.recording_integrity import (
    RecordingIntegrity,
    probe_recording_integrity,
)
from frigate.util.recording_coverage import ClipPlan, plan_clip

NGINX = "/usr/local/nginx/sbin/nginx"
DEFAULT_FFMPEG = "/usr/lib/ffmpeg/8.0/bin/ffmpeg"
DEFAULT_FFPROBE = "/usr/lib/ffmpeg/8.0/bin/ffprobe"
ROOT = Path(__file__).resolve().parents[2]
CONF_DIR = ROOT / "docker/main/rootfs/usr/local/nginx/conf"

FRAME_WIDTH = 64
FRAME_HEIGHT = 64
FRAME_BYTES = FRAME_WIDTH * FRAME_HEIGHT * 3
TIMESCALE = 12288
FRAME_TICKS = 2415
GOP_FRAMES = 20
TOTAL_FRAMES = GOP_FRAMES * 3
EXPECTED_KEYFRAME_TICKS = [0, 48300, 96600]
EXPECTED_DURATION_S = (TOTAL_FRAMES * FRAME_TICKS) / TIMESCALE
RECORDING_START_TS = 1000.0
MID_FILE_OFFSET_S = 4.5

_EXT_X_MAP_RE = re.compile(r'#EXT-X-MAP:URI="([^"]+)"')


def _find_binary(preferred: str, fallback_name: str) -> str:
    if os.path.isfile(preferred) and os.access(preferred, os.X_OK):
        return preferred
    resolved = shutil.which(fallback_name)
    if resolved is not None:
        return resolved
    raise AssertionError(f"Required binary not found: {preferred} or {fallback_name}")


def _block(text: str, header: str) -> str:
    """Return the first `header { ... }` block with balanced braces."""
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


def _vod_settings(conf: str) -> str:
    """Extract the server-level vod directives from nginx.conf."""
    first_start = conf.index("vod_base_url '';")
    first_end_marker = "vod_segment_duration 10000;"
    first = conf[first_start : conf.index(first_end_marker) + len(first_end_marker)]

    second_start = conf.index("vod_open_file_thread_pool default;")
    second_end_marker = "vod_mapping_cache mapping_cache 5m 10m;"
    second = conf[second_start : conf.index(second_end_marker) + len(second_end_marker)]
    second = second.replace(
        "vod_metadata_cache metadata_cache 512m;",
        "vod_metadata_cache metadata_cache 16m;",
    )
    return f"{first}\n        {second}"


def _generate_fractional_keyframe_mp4(ffmpeg: str, output: Path) -> None:
    """Create a 3-GOP H.264 MP4 (red, lime, blue) with a keyframe at 48300/12288."""
    # Rate 4096/805 fps in timescale 12288 gives exact integer frame duration
    # 2415 ticks, placing keyframes at ticks 0, 48300 (3930.664 ms), and 96600.
    # Reset per-clip PTS before concat without altering frame pacing.
    size = f"{FRAME_WIDTH}x{FRAME_HEIGHT}"
    filter_complex = (
        f"color=c=red:s={size}:r=4096/805,trim=end_frame={GOP_FRAMES},"
        "setpts=PTS-STARTPTS[c0];"
        f"color=c=lime:s={size}:r=4096/805,trim=end_frame={GOP_FRAMES},"
        "setpts=PTS-STARTPTS[c1];"
        f"color=c=blue:s={size}:r=4096/805,trim=end_frame={GOP_FRAMES},"
        "setpts=PTS-STARTPTS[c2];"
        "[c0][c1][c2]concat=n=3:v=1:a=0"
    )
    subprocess.run(
        [
            ffmpeg,
            "-hide_banner",
            "-loglevel",
            "error",
            "-y",
            "-filter_complex",
            filter_complex,
            "-r",
            "4096/805",
            "-frames:v",
            str(TOTAL_FRAMES),
            "-c:v",
            "libx264",
            "-preset",
            "ultrafast",
            "-pix_fmt",
            "yuv420p",
            "-g",
            str(GOP_FRAMES),
            "-keyint_min",
            str(GOP_FRAMES),
            "-sc_threshold",
            "0",
            "-bf",
            "0",
            "-video_track_timescale",
            str(TIMESCALE),
            "-movflags",
            "+faststart",
            str(output),
        ],
        check=True,
        capture_output=True,
    )


def _probe_video_packets(ffprobe: str, path: Path) -> dict:
    raw = subprocess.check_output(
        [
            ffprobe,
            "-v",
            "error",
            "-select_streams",
            "v:0",
            "-show_entries",
            "stream=time_base:packet=pts,pts_time,duration_time,flags",
            "-show_packets",
            "-of",
            "json",
            str(path),
        ],
        stderr=subprocess.PIPE,
    )
    return json.loads(raw)


def _average_rgb(chunk: bytes) -> tuple[int, int, int]:
    pixel_count = len(chunk) // 3
    r = sum(chunk[0::3]) // pixel_count
    g = sum(chunk[1::3]) // pixel_count
    b = sum(chunk[2::3]) // pixel_count
    return r, g, b


def _decoded_frame_rgbs(ffmpeg: str, path: Path) -> list[tuple[int, int, int]]:
    """Decode every frame in a 64x64 video to its average (R, G, B)."""
    raw = subprocess.check_output(
        [
            ffmpeg,
            "-hide_banner",
            "-loglevel",
            "error",
            "-i",
            str(path),
            "-f",
            "rawvideo",
            "-pix_fmt",
            "rgb24",
            "pipe:1",
        ],
        stderr=subprocess.PIPE,
    )
    if len(raw) < FRAME_BYTES or len(raw) % FRAME_BYTES != 0:
        raise AssertionError(
            f"Unexpected decoded frame byte length {len(raw)} for {FRAME_WIDTH}x{FRAME_HEIGHT}"
        )
    return [
        _average_rgb(raw[offset : offset + FRAME_BYTES])
        for offset in range(0, len(raw), FRAME_BYTES)
    ]


def _first_frame_rgb(ffmpeg: str, path: Path) -> tuple[int, int, int]:
    """Return the average (R, G, B) of the first decoded video frame."""
    raw = subprocess.check_output(
        [
            ffmpeg,
            "-hide_banner",
            "-loglevel",
            "error",
            "-i",
            str(path),
            "-frames:v",
            "1",
            "-f",
            "rawvideo",
            "-pix_fmt",
            "rgb24",
            "pipe:1",
        ],
        stderr=subprocess.PIPE,
    )
    if len(raw) < 3:
        raise AssertionError("ffmpeg decoded no pixels from served segment")
    return _average_rgb(raw)


def _is_red_gop(rgb: tuple[int, int, int]) -> bool:
    r, g, b = rgb
    return r > g + 150 and r > b + 150


def _is_green_gop(rgb: tuple[int, int, int]) -> bool:
    r, g, b = rgb
    return g > r + 150 and g > b + 150


def _is_blue_gop(rgb: tuple[int, int, int]) -> bool:
    r, g, b = rgb
    return b > r + 150 and b > g + 150


class _UnixConnection(http.client.HTTPConnection):
    def __init__(self, path: str) -> None:
        super().__init__("localhost", timeout=10)
        self.socket_path = path

    def connect(self) -> None:
        self.sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        self.sock.settimeout(self.timeout)
        self.sock.connect(self.socket_path)


class _MappingBackend:
    """In-process HTTP server returning nginx-vod mapping JSON by case name."""

    def __init__(self, mappings: dict[str, dict]) -> None:
        self.mappings = mappings
        self.requested: list[str] = []
        self.lock = threading.Lock()
        backend = self

        class Handler(BaseHTTPRequestHandler):
            def do_GET(self) -> None:
                clean_path = self.path.split("?", 1)[0].rstrip("/")
                case = clean_path.rsplit("/", 1)[-1]
                with backend.lock:
                    backend.requested.append(clean_path)
                payload = backend.mappings.get(case)
                if payload is None:
                    self.send_response(404)
                    self.send_header("Content-Length", "0")
                    self.end_headers()
                    return
                body = json.dumps(payload).encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, format: str, *args: object) -> None:
                return

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.port = self.server.server_address[1]
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()

    def close(self) -> None:
        self.server.shutdown()
        self.server.server_close()
        self.thread.join(timeout=5)


def _mapping_for_clip(clip: dict, duration_ms: int) -> dict:
    return {
        "cache": False,
        "discontinuity": False,
        "consistentSequenceMediaInfo": True,
        "durations": [duration_ms],
        "sequences": [{"clips": [clip]}],
    }


def _parse_media_playlist(
    playlist_uri: str, text: str
) -> tuple[str | None, list[str], list[float]]:
    init_uri: str | None = None
    segments: list[str] = []
    extinfs: list[float] = []
    for raw_line in text.splitlines():
        line = raw_line.strip()
        if not line:
            continue
        if line.startswith("#EXT-X-MAP:"):
            match = _EXT_X_MAP_RE.search(line)
            if match is not None:
                init_uri = urljoin(playlist_uri, match.group(1))
        elif line.startswith("#EXTINF:"):
            value = line.split(":", 1)[1].split(",", 1)[0]
            extinfs.append(float(value))
        elif not line.startswith("#"):
            segments.append(urljoin(playlist_uri, line))
    return init_uri, segments, extinfs


class TestNginxVodKeyframes(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        if not os.path.isfile(NGINX) or not os.access(NGINX, os.X_OK):
            raise AssertionError(f"Real nginx binary is required at {NGINX}")
        cls.ffmpeg = _find_binary(DEFAULT_FFMPEG, "ffmpeg")
        cls.ffprobe = _find_binary(DEFAULT_FFPROBE, "ffprobe")

        cls.tmp = Path(tempfile.mkdtemp(prefix="nginx-d102-"))
        cls.addClassCleanup(shutil.rmtree, cls.tmp, True)

        cls.mp4 = cls.tmp / "clip.mp4"
        _generate_fractional_keyframe_mp4(cls.ffmpeg, cls.mp4)

        cls.source_probe = _probe_video_packets(cls.ffprobe, cls.mp4)
        cls.integrity: RecordingIntegrity = asyncio.run(
            probe_recording_integrity(cls.ffprobe, str(cls.mp4), EXPECTED_DURATION_S)
        )
        duration = cls.integrity.video_seconds or EXPECTED_DURATION_S
        start_ts = RECORDING_START_TS + MID_FILE_OFFSET_S
        end_ts = RECORDING_START_TS + duration

        cls.probed_row = SimpleNamespace(
            path=str(cls.mp4),
            start_time=RECORDING_START_TS,
            end_time=RECORDING_START_TS + duration,
            duration=duration,
            keyframes=list(cls.integrity.keyframes),
            has_audio=False,
            audio_duration=None,
        )
        cls.probed_plan: ClipPlan = plan_clip(cls.probed_row, start_ts, end_ts)
        probed_built = _build_vod_clip(cls.probed_row, start_ts, end_ts)
        if probed_built is None:
            raise AssertionError("plan_clip unexpectedly skipped probed row")

        # Simulate a pre-B69 row where 3930.664 ms was rounded up to 3931 ms.
        cls.rounded_row = SimpleNamespace(
            path=str(cls.mp4),
            start_time=RECORDING_START_TS,
            end_time=RECORDING_START_TS + duration,
            duration=duration,
            keyframes=[0, 3931, 7861],
            has_audio=False,
            audio_duration=None,
        )
        cls.rounded_plan: ClipPlan = plan_clip(cls.rounded_row, start_ts, end_ts)
        rounded_built = _build_vod_clip(cls.rounded_row, start_ts, end_ts)
        if rounded_built is None:
            raise AssertionError("plan_clip unexpectedly skipped rounded row")

        # Control: the broken pre-B69 mapping with unshifted clipFrom=3931.
        broken_duration_ms = int(duration * 1000) - 3931
        broken_clip = {
            "type": "source",
            "path": str(cls.mp4),
            "clipFrom": 3931,
            "keyFrameDurations": [7861 - 3931],
        }

        cls.mappings = {
            "b69": _mapping_for_clip(*probed_built),
            "pre_b69_fixed": _mapping_for_clip(*rounded_built),
            "pre_b69_broken": _mapping_for_clip(broken_clip, broken_duration_ms),
        }

        for name in ("auth_request.conf", "security_headers.conf"):
            shutil.copy2(CONF_DIR / name, cls.tmp / name)

        cls.backend = _MappingBackend(cls.mappings)
        cls.addClassCleanup(cls.backend.close)

        cls.socket_path = str(cls.tmp / "nginx.sock")
        cls.error_log = cls.tmp / "error.log"
        conf = (CONF_DIR / "nginx.conf").read_text()
        temp_paths = "\n".join(
            f"    {kind}_temp_path {cls.tmp / kind};"
            for kind in ("client_body", "proxy", "fastcgi", "uwsgi", "scgi")
        )
        test_conf = cls.tmp / "nginx.conf"
        test_conf.write_text(
            f"""daemon off;
master_process off;
pid {cls.tmp / "nginx.pid"};
error_log {cls.error_log} warn;
events {{
    worker_connections 32;
}}
http {{
    server_tokens off;
    default_type application/octet-stream;
    map_hash_bucket_size 256;
{temp_paths}
    access_log off;
    {_block(conf, "map $scheme $hsts_value {")}
    server {{
        listen unix:{cls.socket_path};
        {_vod_settings(conf)}
        location = /auth {{
            internal;
            return 202;
        }}
        location /api/ {{
            internal;
            proxy_pass http://127.0.0.1:{cls.backend.port};
        }}
        {_block(conf, "location /vod/ {")}
    }}
}}
"""
        )

        cls.nginx = subprocess.Popen(
            [NGINX, "-p", str(cls.tmp), "-e", "stderr", "-c", str(test_conf)],
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
        )
        cls.addClassCleanup(cls._stop_nginx)
        cls._wait_for_socket()

    @classmethod
    def _stop_nginx(cls) -> None:
        if cls.nginx.poll() is None:
            cls.nginx.send_signal(signal.SIGQUIT)
            try:
                cls.nginx.communicate(timeout=10)
            except subprocess.TimeoutExpired:
                cls.nginx.kill()
                cls.nginx.communicate()

    @classmethod
    def _wait_for_socket(cls) -> None:
        deadline = time.monotonic() + 10
        while True:
            probe = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
            try:
                probe.connect(cls.socket_path)
            except (FileNotFoundError, ConnectionRefusedError):
                pass
            else:
                return
            finally:
                probe.close()
            if cls.nginx.poll() is not None:
                _, stderr = cls.nginx.communicate()
                err_file = cls.error_log.read_text() if cls.error_log.exists() else ""
                raise AssertionError(
                    f"nginx did not start: {stderr.decode()}\n{err_file}"
                )
            if time.monotonic() > deadline:
                raise AssertionError("nginx did not open its socket in 10 seconds")
            time.sleep(0.05)

    @classmethod
    def _get(cls, uri: str) -> tuple[int, dict[str, str], bytes]:
        connection = _UnixConnection(cls.socket_path)
        try:
            connection.request("GET", uri, headers={"Connection": "close"})
            response = connection.getresponse()
            body = response.read()
            headers = {k.lower(): v for k, v in response.getheaders()}
            return response.status, headers, body
        finally:
            connection.close()

    def _fetch_served_playlist(
        self, case: str
    ) -> tuple[int, str, str | None, list[str], list[float]]:
        playlist_uri = f"/vod/{case}/index.m3u8"
        status, _headers, body = self._get(playlist_uri)
        text = body.decode("utf-8", errors="replace")
        if status == 200 and "#EXT-X-STREAM-INF" in text:
            variant = next(
                line.strip()
                for line in text.splitlines()
                if line.strip() and not line.strip().startswith("#")
            )
            playlist_uri = urljoin(playlist_uri, variant)
            status, _headers, body = self._get(playlist_uri)
            text = body.decode("utf-8", errors="replace")
        init_uri, segments, extinfs = _parse_media_playlist(playlist_uri, text)
        return status, text, init_uri, segments, extinfs

    def _assert_serves_from_second_keyframe(self, case: str) -> None:
        status, text, init_uri, segments, extinfs = self._fetch_served_playlist(case)
        self.assertEqual(status, 200, f"{case} playlist failed:\n{text}")
        self.assertIn("#EXT-X-VERSION:6", text)
        self.assertIsNotNone(init_uri, f"{case} playlist missing EXT-X-MAP:\n{text}")
        self.assertTrue(segments, f"{case} playlist has no media segments:\n{text}")

        assert init_uri is not None
        init_status, _headers, init_bytes = self._get(init_uri)
        self.assertEqual(init_status, 200, f"{case} init segment failed")
        self.assertGreater(len(init_bytes), 0)

        total_frames = 0
        for idx, seg_uri in enumerate(segments):
            seg_status, _headers, seg_bytes = self._get(seg_uri)
            self.assertEqual(seg_status, 200, f"{case} segment {idx} failed")
            self.assertGreater(len(seg_bytes), 0)

            combined = self.tmp / f"{case}_seg_{idx}.mp4"
            combined.write_bytes(init_bytes + seg_bytes)
            packets = _probe_video_packets(self.ffprobe, combined)["packets"]
            self.assertGreater(len(packets), 0, f"{case} segment {idx} has no frames")
            self.assertIn(
                "K",
                str(packets[0].get("flags", "")),
                f"{case} segment {idx} does not start on a keyframe",
            )
            if idx == 0:
                rgb = _first_frame_rgb(self.ffmpeg, combined)
                self.assertTrue(
                    _is_green_gop(rgb),
                    f"{case} first frame RGB {rgb} is not GOP 1 (48300/12288 green)",
                )
            total_frames += len(packets)

        self.assertEqual(total_frames, GOP_FRAMES * 2)
        expected_served_s = (TOTAL_FRAMES - GOP_FRAMES) * FRAME_TICKS / TIMESCALE
        self.assertAlmostEqual(
            sum(extinfs), expected_served_s, delta=FRAME_TICKS / TIMESCALE
        )

    def test_generated_mp4_has_exact_fractional_keyframe(self) -> None:
        streams = self.source_probe["streams"]
        self.assertEqual(streams[0]["time_base"], f"1/{TIMESCALE}")
        keyframe_packets = [
            packet
            for packet in self.source_probe["packets"]
            if "K" in str(packet.get("flags", ""))
        ]
        self.assertEqual(
            [packet["pts"] for packet in keyframe_packets],
            EXPECTED_KEYFRAME_TICKS,
        )
        self.assertAlmostEqual(
            float(keyframe_packets[1]["pts_time"]),
            48300 / TIMESCALE,
            places=5,
        )
        frame_rgbs = _decoded_frame_rgbs(self.ffmpeg, self.mp4)
        self.assertEqual(len(frame_rgbs), TOTAL_FRAMES)
        self.assertTrue(
            _is_red_gop(frame_rgbs[0]), f"GOP 0 frame 0 not red: {frame_rgbs[0]}"
        )
        self.assertTrue(
            _is_green_gop(frame_rgbs[GOP_FRAMES]),
            f"GOP 1 frame {GOP_FRAMES} not green: {frame_rgbs[GOP_FRAMES]}",
        )
        self.assertTrue(
            _is_blue_gop(frame_rgbs[GOP_FRAMES * 2]),
            f"GOP 2 frame {GOP_FRAMES * 2} not blue: {frame_rgbs[GOP_FRAMES * 2]}",
        )

    def test_probe_and_plan_clip_floor_and_shift_keyframes(self) -> None:
        self.assertEqual(self.integrity.reason, "ok")
        self.assertEqual(self.integrity.keyframes, (0, 3930, 7861))
        self.assertEqual(self.probed_plan.clip_from_ms, 3929)
        self.assertEqual(self.rounded_plan.clip_from_ms, 3930)

    def test_real_nginx_vod_serves_probed_b69_clip_from_keyframe(self) -> None:
        self._assert_serves_from_second_keyframe("b69")

    def test_real_nginx_vod_serves_pre_b69_rounded_row_via_plan_clip(self) -> None:
        self._assert_serves_from_second_keyframe("pre_b69_fixed")

    def test_unshifted_pre_b69_clip_from_3931_loses_second_keyframe(self) -> None:
        status, text, init_uri, segments, _extinfs = self._fetch_served_playlist(
            "pre_b69_broken"
        )
        self.assertEqual(status, 200, f"pre_b69_broken playlist failed:\n{text}")
        self.assertIn("#EXT-X-VERSION:6", text)
        self.assertIsNotNone(
            init_uri, f"pre_b69_broken playlist missing EXT-X-MAP:\n{text}"
        )
        self.assertTrue(
            segments, f"pre_b69_broken playlist has no media segments:\n{text}"
        )

        assert init_uri is not None
        init_status, _headers, init_bytes = self._get(init_uri)
        self.assertEqual(init_status, 200, "pre_b69_broken init segment failed")
        self.assertGreater(len(init_bytes), 0)

        total_frames = 0
        first_delivered_rgb: tuple[int, int, int] | None = None
        for idx, seg_uri in enumerate(segments):
            seg_status, _headers, seg_bytes = self._get(seg_uri)
            if seg_status != 200 or not seg_bytes:
                continue
            combined = self.tmp / f"pre_b69_broken_seg_{idx}.mp4"
            combined.write_bytes(init_bytes + seg_bytes)
            packets = _probe_video_packets(self.ffprobe, combined)["packets"]
            if not packets:
                continue
            self.assertIn(
                "K",
                str(packets[0].get("flags", "")),
                f"pre_b69_broken segment {idx} does not start on a keyframe",
            )
            if first_delivered_rgb is None:
                first_delivered_rgb = _first_frame_rgb(self.ffmpeg, combined)
            total_frames += len(packets)

        # Unshifted clipFrom=3931 sits 0.336 ms past the 48300/12288 lime
        # keyframe, so nginx-vod skips GOP 1 and serves only the 20-frame blue
        # GOP starting at 96600/12288.
        self.assertIsNotNone(
            first_delivered_rgb,
            f"pre_b69_broken delivered no video frames\nplaylist:\n{text}",
        )
        assert first_delivered_rgb is not None
        self.assertTrue(
            _is_blue_gop(first_delivered_rgb),
            f"Expected clipFrom=3931 to skip to blue GOP 2, got RGB {first_delivered_rgb}",
        )
        self.assertEqual(total_frames, GOP_FRAMES)


if __name__ == "__main__":
    unittest.main()
