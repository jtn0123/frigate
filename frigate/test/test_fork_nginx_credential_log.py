"""nginx keeps camera logins out of the access log (E53).

Runs the image's nginx with the log maps, formats and access_log lines of the
real nginx.conf (credential_log_masks.conf included), sends the camera
wizard's requests over a Unix socket and reads the access log it wrote.
fork/scripts/test_nginx_credential_log.py checks the same maps with Python's re.
"""

import http.client
import shutil
import signal
import socket
import subprocess
import tempfile
import time
import unittest
from pathlib import Path

NGINX = "/usr/local/nginx/sbin/nginx"
CONF_DIR = (
    Path(__file__).resolve().parents[2] / "docker/main/rootfs/usr/local/nginx/conf"
)
SHARE_ID = "abcDEF_1234567890-token"
# made-up camera passwords; none may reach the access log
PASSWORDS = (
    "Wiz4rd-onvif",
    "Wiz4rd-probe",
    "Wiz4rd-snap",
    "Wiz4rd-src",
    "Wiz4rd-flv",
    "Wiz4rd-hash",
    "Wiz4rd-path",
    "Wiz4rd-nest",
    "Wiz4rd-atpath",
    "Wiz4rd-attok",
    "Wiz4rd-apikey",
    "Wiz4rd-priv",
    "Wiz4rd-dotted",
    "Wiz4rd-slash",
    "Wiz4rd-xkey",
)


class _UnixConnection(http.client.HTTPConnection):
    def __init__(self, path: str) -> None:
        super().__init__("localhost", timeout=10)
        self.socket_path = path

    def connect(self) -> None:
        self.sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        self.sock.settimeout(self.timeout)
        self.sock.connect(self.socket_path)


def _logging_section(conf: str, log_path: Path) -> str:
    """The http block's log maps, formats and access_log lines of nginx.conf."""
    start = conf.index("map $request_uri $is_share_uri {")
    last = "access_log /dev/stdout share_masked if=$is_share_uri;"
    section = conf[start : conf.index(last) + len(last)]
    return section.replace(
        "include credential_log_masks.conf;",
        f"include {CONF_DIR / 'credential_log_masks.conf'};",
    ).replace("/dev/stdout", str(log_path))


class TestNginxCredentialLog(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.tmp = Path(tempfile.mkdtemp(prefix="nginx-e53-"))
        # cleanups also run when setUpClass fails, unlike tearDownClass
        cls.addClassCleanup(shutil.rmtree, cls.tmp, True)
        cls.socket_path = str(cls.tmp / "nginx.sock")
        cls.access_log = cls.tmp / "access.log"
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
error_log stderr warn;
events {{
    worker_connections 16;
}}
http {{
    map_hash_bucket_size 256;
{temp_paths}
    {_logging_section(conf, cls.access_log)}
    server {{
        listen unix:{cls.socket_path};
        location / {{
            return 204;
        }}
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
        cls.sent = [cls._send(method, uri) for method, uri in cls._requests()]
        # a graceful stop finishes every request, so every log line is written
        cls.nginx.send_signal(signal.SIGQUIT)
        _, cls.stderr = cls.nginx.communicate(timeout=10)
        cls.lines = cls.access_log.read_text().splitlines()

    @classmethod
    def _stop_nginx(cls) -> None:
        if cls.nginx.poll() is None:
            cls.nginx.kill()
            cls.nginx.communicate()

    @classmethod
    def _wait_for_socket(cls) -> None:
        # the socket file appears at bind(), before listen(), so wait until a
        # connection is accepted rather than until the file exists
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
                raise AssertionError(f"nginx did not start: {stderr.decode()}")
            if time.monotonic() > deadline:
                raise AssertionError("nginx did not open its socket in 10 seconds")
            time.sleep(0.05)

    @classmethod
    def _send(cls, method: str, uri: str) -> int:
        connection = _UnixConnection(cls.socket_path)
        try:
            connection.request(method, uri, headers={"Connection": "close"})
            return connection.getresponse().status
        finally:
            connection.close()

    @staticmethod
    def _requests() -> list[tuple[str, str]]:
        (
            onvif,
            probe,
            snap,
            src,
            flv,
            hashed,
            path,
            nest,
            atpath,
            attok,
            apikey,
            priv,
            dotted,
            slash,
            xkey,
        ) = PASSWORDS
        return [
            (
                "GET",
                "/api/onvif/probe?host=192.168.1.10&port=80&username=admin"
                f"&password={onvif}%26x&test=false&auth_type=basic",
            ),
            (
                "GET",
                f"/api/ffprobe?paths=rtsp:%2F%2Fadmin:{probe}%40192.168.1.10:554"
                "%2Fstream1&detailed=true",
            ),
            (
                "GET",
                f"/api/ffprobe?paths=rtsp://admin:{probe}@192.168.1.10:554/stream1",
            ),
            (
                "GET",
                f"/api/ffprobe/snapshot?url=rtsp%3A%2F%2Fadmin%3A{snap}%2540x"
                "%40192.168.1.10%3A554%2Fh264",
            ),
            (
                "PUT",
                "/api/go2rtc/streams/wizard_1_1764800000000?src=ffmpeg:rtsp:%2F%2F"
                f"admin:{src}%40192.168.1.10:554%2Fstream1",
            ),
            (
                "PUT",
                "/api/go2rtc/streams/wizard_2?src=ffmpeg:http:%2F%2F192.168.1.10"
                "%2Fflv%3Fport%3D1935%26user%3Dadmin%26password%3D"
                f"{flv}%23video%3Dcopy",
            ),
            (
                "GET",
                "/api/ffprobe?paths="
                + ",".join(
                    f"rtsp:%2F%2Fu:{probe}{index}%40h{index}%2Fs" for index in range(4)
                ),
            ),
            ("GET", "/live/mse/api/ws?src=front_door"),
            ("GET", f"/api/fork/share/{SHARE_ID}/clip.mp4"),
            (
                "GET",
                "/api/ffprobe?paths=http:%2F%2F192.168.1.10%2Fflv%3Fport%3D1935"
                f"%26user%3Dadmin%26password%3D%23{hashed}%26x&detailed=true",
            ),
            (
                "GET",
                "/api/ffprobe?paths=rtsp:%2F%2F192.168.1.10:554%2Fuser%3Dadmin"
                f"_password%3D{path}_channel%3D1_stream%3D0.sdp&detailed=true",
            ),
            (
                "PUT",
                "/api/go2rtc/streams/garden?src=nest:%3Fclient_id%3Dabc"
                f"%26client_secret%3D{nest}%26refresh_token%3D{nest}2",
            ),
            (
                "GET",
                "/api/ffprobe?paths=rtsp://192.168.1.10:554/user=admin"
                f"_password=ab@{atpath}_channel=1",
            ),
            (
                "PUT",
                "/api/go2rtc/streams/cam?src=rtsp://192.168.1.10:554/live"
                f"?token=ab@{attok}",
            ),
            (
                "GET",
                f"/api/x?api_key={apikey}1&apikey={apikey}2&client_private={priv}",
            ),
            (
                "PUT",
                f"/api/config/set?cameras.front.onvif.password={dotted}",
            ),
            (
                "GET",
                f"/api/ffprobe?paths=rtsp://admin:{slash}/token=zz@10.0.0.1/live"
                "&detailed=true",
            ),
            (
                "GET",
                f"/api/x?api-key={xkey}1&x-api-key={xkey}2",
            ),
            ("GET", "/assets/index.pass=1.js"),
            ("GET", "/api/export/1/?name=my.pass=word"),
        ]

    def request_lines(self) -> list[str]:
        return [line.split('"')[1] for line in self.lines]

    def test_nginx_ran_every_request(self) -> None:
        self.assertEqual(self.sent, [204] * len(self._requests()))
        self.assertEqual(len(self.lines), len(self._requests()), self.stderr)

    def test_no_password_reaches_the_access_log(self) -> None:
        log = self.access_log.read_text()
        for password in PASSWORDS:
            self.assertNotIn(password, log)
        self.assertEqual(log.count("<redacted>"), 22)

    def test_camera_wizard_requests_are_masked(self) -> None:
        self.assertEqual(
            self.request_lines()[:7],
            [
                "GET /api/onvif/probe?host=192.168.1.10&port=80&username=admin"
                "&password=<redacted>&test=false&auth_type=basic HTTP/1.1",
                "GET /api/ffprobe?paths=rtsp:%2F%2F<redacted>%40192.168.1.10:554"
                "%2Fstream1&detailed=true HTTP/1.1",
                "GET /api/ffprobe?paths=rtsp://<redacted>@192.168.1.10:554/stream1"
                " HTTP/1.1",
                "GET /api/ffprobe/snapshot?url=rtsp%3A%2F%2F<redacted>"
                "%40192.168.1.10%3A554%2Fh264 HTTP/1.1",
                "PUT /api/go2rtc/streams/wizard_1_1764800000000?src=ffmpeg:rtsp:%2F%2F"
                "<redacted>%40192.168.1.10:554%2Fstream1 HTTP/1.1",
                "PUT /api/go2rtc/streams/wizard_2?src=ffmpeg:http:%2F%2F192.168.1.10"
                "%2Fflv%3Fport%3D1935%26user%3Dadmin%26password%3D<redacted>"
                " HTTP/1.1",
                "GET /api/ffprobe?paths=rtsp:%2F%2F<redacted>%40h0%2Fs,"
                "rtsp:%2F%2F<redacted>%40h1%2Fs,rtsp:%2F%2F<redacted> HTTP/1.1",
            ],
        )

    def test_other_logins_are_masked(self) -> None:
        self.assertEqual(
            self.request_lines()[9:],
            [
                "GET /api/ffprobe?paths=http:%2F%2F192.168.1.10%2Fflv%3Fport%3D1935"
                "%26user%3Dadmin%26password%3D<redacted>&detailed=true HTTP/1.1",
                "GET /api/ffprobe?paths=rtsp:%2F%2F192.168.1.10:554%2Fuser%3Dadmin"
                "_password%3D<redacted>&detailed=true HTTP/1.1",
                "PUT /api/go2rtc/streams/garden?src=nest:%3Fclient_id%3Dabc"
                "%26client_secret%3D<redacted> HTTP/1.1",
                "GET /api/ffprobe?paths=rtsp://<redacted> HTTP/1.1",
                "PUT /api/go2rtc/streams/cam?src=rtsp://<redacted> HTTP/1.1",
                "GET /api/x?api_key=<redacted>&apikey=<redacted>"
                "&client_private=<redacted> HTTP/1.1",
                "PUT /api/config/set?cameras.front.onvif.password=<redacted> HTTP/1.1",
                "GET /api/ffprobe?paths=rtsp://<redacted>&detailed=true HTTP/1.1",
                "GET /api/x?api-key=<redacted>&x-api-key=<redacted> HTTP/1.1",
                "GET /assets/index.pass=1.js HTTP/1.1",
                "GET /api/export/1/?name=my.pass=word HTTP/1.1",
            ],
        )

    def test_live_stream_names_log_unchanged(self) -> None:
        self.assertEqual(
            self.request_lines()[7], "GET /live/mse/api/ws?src=front_door HTTP/1.1"
        )

    def test_share_links_stay_masked_as_before(self) -> None:
        self.assertEqual(
            self.request_lines()[8],
            "GET /api/fork/share/<redacted>/clip.mp4 HTTP/1.1",
        )
        self.assertNotIn(SHARE_ID, self.access_log.read_text())


if __name__ == "__main__":
    unittest.main()
