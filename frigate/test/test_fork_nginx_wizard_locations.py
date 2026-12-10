"""nginx keeps wizard routes uncached and quiet on error while caching go2rtc GET (E57).

Runs the image's real nginx with the full location /api/ block from nginx.conf
against a local upstream stub, verifying:
- location precedence and /api prefix rewrite preserving query strings;
- proxy_cache off on /api/ffprobe, /api/ffprobe/snapshot, /api/onvif/probe,
  and /api/config/set;
- 5s proxy caching with X-Cache-Status (MISS -> HIT) kept on GET
  /api/go2rtc/streams/<name>, while PUT is not cached;
- upstream 502 failures on all five credential-bearing routes write no
  request line or password to the error log (while a control /api/events
  failure does reach the error log).
"""

import http.client
import json
import shutil
import signal
import socket
import subprocess
import tempfile
import threading
import time
import unittest
from collections import defaultdict
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

NGINX = "/usr/local/nginx/sbin/nginx"
ROOT = Path(__file__).resolve().parents[2]
CONF_DIR = ROOT / "docker/main/rootfs/usr/local/nginx/conf"
ERROR_PASSWORDS = (
    "Err502-onvif",
    "Err502-ffprobe",
    "Err502-snap",
    "Err502-cfgset",
    "Err502-go2rtc",
)


class _UnixConnection(http.client.HTTPConnection):
    def __init__(self, path: str) -> None:
        super().__init__("localhost", timeout=10)
        self.socket_path = path

    def connect(self) -> None:
        self.sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        self.sock.settimeout(self.timeout)
        self.sock.connect(self.socket_path)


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


def _logging_section(conf: str, log_path: Path) -> str:
    start = conf.index("map $request_uri $is_share_uri {")
    last = "access_log /dev/stdout share_masked if=$is_share_uri;"
    section = conf[start : conf.index(last) + len(last)]
    return section.replace("/dev/stdout", str(log_path))


def _limit_zones_section(conf: str) -> str:
    start = conf.index("map $uri $fork_share_token {")
    last = "limit_conn_zone $binary_remote_addr zone=fork_share_addr_conn:1m;"
    return conf[start : conf.index(last) + len(last)]


def _cache_path_line(conf: str, cache_dir: Path) -> str:
    for line in conf.splitlines():
        stripped = line.strip()
        if stripped.startswith("proxy_cache_path "):
            return stripped.replace("/dev/shm/nginx_cache", str(cache_dir))
    raise AssertionError("proxy_cache_path not found in nginx.conf")


class _StubBackend:
    """In-process HTTP server returning JSON counters or dropping fail=1 sockets."""

    def __init__(self) -> None:
        self.lock = threading.Lock()
        self.counts: dict[tuple[str, str], int] = defaultdict(int)
        backend = self

        class Handler(BaseHTTPRequestHandler):
            def _handle(self, method: str) -> None:
                if "fail=1" in self.path:
                    self.close_connection = True
                    self.connection.close()
                    return
                with backend.lock:
                    backend.counts[(method, self.path)] += 1
                    count = backend.counts[(method, self.path)]
                body = json.dumps(
                    {"method": method, "path": self.path, "count": count}
                ).encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def do_GET(self) -> None:
                self._handle("GET")

            def do_PUT(self) -> None:
                self._handle("PUT")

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


class TestNginxWizardLocations(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.tmp = Path(tempfile.mkdtemp(prefix="nginx-e57-"))
        cls.addClassCleanup(shutil.rmtree, cls.tmp, True)
        for name in (
            "auth_request.conf",
            "proxy.conf",
            "security_headers.conf",
            "credential_log_masks.conf",
        ):
            shutil.copy2(CONF_DIR / name, cls.tmp / name)

        cls.cache_dir = cls.tmp / "cache"
        cls.cache_dir.mkdir()
        cls.socket_path = str(cls.tmp / "nginx.sock")
        cls.access_log = cls.tmp / "access.log"
        cls.error_log = cls.tmp / "error.log"

        cls.backend = _StubBackend()
        cls.addClassCleanup(cls.backend.close)

        conf = (CONF_DIR / "nginx.conf").read_text()
        api_block = _block(conf, "location /api/ {").replace(
            "error_log /dev/stdout crit;", f"error_log {cls.error_log} crit;"
        )
        share_authed = _block(conf, "location @fork_share_authed {").replace(
            "error_log /dev/stdout crit;", f"error_log {cls.error_log} crit;"
        )
        version_401 = _block(conf, "location @api_version_401 {")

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
    {_logging_section(conf, cls.access_log)}
    {_limit_zones_section(conf)}
    {_cache_path_line(conf, cls.cache_dir)}
    {_block(conf, "map $sent_http_content_type $should_not_cache {")}
    {_block(conf, "map $scheme $hsts_value {")}
    {_block(conf, "map $http_x_forwarded_host $forwarded_host {")}
    {_block(conf, 'map "$proxy_host:$http_upgrade" $forward_upgrade {')}
    {_block(conf, "map $forward_upgrade $forward_connection {")}
    upstream frigate_api {{
        server 127.0.0.1:{cls.backend.port};
    }}
    server {{
        listen unix:{cls.socket_path};
        location = /auth {{
            internal;
            return 202;
        }}
        {api_block}
        {share_authed}
        {version_401}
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

        # 1. Wizard and config-set routes: rewrite + proxy_cache off
        cls.ffprobe_1 = cls._request("GET", "/api/ffprobe?paths=rtsp://10.0.0.1/s")
        cls.ffprobe_2 = cls._request("GET", "/api/ffprobe?paths=rtsp://10.0.0.1/s")
        cls.snap_1 = cls._request("GET", "/api/ffprobe/snapshot?url=rtsp://10.0.0.1/s")
        cls.snap_2 = cls._request("GET", "/api/ffprobe/snapshot?url=rtsp://10.0.0.1/s")
        cls.onvif_1 = cls._request("GET", "/api/onvif/probe?host=10.0.0.1&port=80")
        cls.onvif_2 = cls._request("GET", "/api/onvif/probe?host=10.0.0.1&port=80")
        cls.cfgset = cls._request(
            "PUT", "/api/config/set?cameras.front.detect.enabled=true"
        )

        # 2. go2rtc stream routes: GET keeps 5s cache + X-Cache-Status; PUT uncached
        cls.go2rtc_get_1 = cls._request("GET", "/api/go2rtc/streams/front_door")
        cls.go2rtc_get_2 = cls._request("GET", "/api/go2rtc/streams/front_door")
        cls.go2rtc_put_1 = cls._request(
            "PUT", "/api/go2rtc/streams/wizard_1?src=rtsp://10.0.0.1/s"
        )
        cls.go2rtc_put_2 = cls._request(
            "PUT", "/api/go2rtc/streams/wizard_1?src=rtsp://10.0.0.1/s"
        )

        # 3. Upstream 502 failures on credential routes plus a control route
        onvif_pw, ffprobe_pw, snap_pw, cfg_pw, go2rtc_pw = ERROR_PASSWORDS
        cls.fail_statuses = [
            cls._request(
                "GET", f"/api/onvif/probe?host=10.0.0.1&password={onvif_pw}&fail=1"
            )[0],
            cls._request(
                "GET",
                f"/api/ffprobe?paths=rtsp://admin:{ffprobe_pw}@10.0.0.1/s&fail=1",
            )[0],
            cls._request(
                "GET",
                f"/api/ffprobe/snapshot?url=rtsp://admin:{snap_pw}@10.0.0.1/s&fail=1",
            )[0],
            cls._request(
                "PUT",
                f"/api/config/set?cameras.front.onvif.password={cfg_pw}&fail=1",
            )[0],
            cls._request(
                "PUT",
                f"/api/go2rtc/streams/wizard_fail?src=rtsp://admin:{go2rtc_pw}@10.0.0.1/s&fail=1",
            )[0],
        ]
        cls.control_fail = cls._request("GET", "/api/events?marker=control_err&fail=1")

        cls.nginx.send_signal(signal.SIGQUIT)
        _, cls.stderr = cls.nginx.communicate(timeout=10)
        cls.error_text = cls.error_log.read_text()
        cls.access_text = cls.access_log.read_text()

    @classmethod
    def _stop_nginx(cls) -> None:
        if cls.nginx.poll() is None:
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
                raise AssertionError(f"nginx did not start: {stderr.decode()}")
            if time.monotonic() > deadline:
                raise AssertionError("nginx did not open its socket in 10 seconds")
            time.sleep(0.05)

    @classmethod
    def _request(cls, method: str, uri: str) -> tuple[int, dict[str, str], str]:
        connection = _UnixConnection(cls.socket_path)
        try:
            connection.request(method, uri, headers={"Connection": "close"})
            response = connection.getresponse()
            body = response.read().decode("utf-8")
            headers = {k.lower(): v for k, v in response.getheaders()}
            return response.status, headers, body
        finally:
            connection.close()

    def test_wizard_and_config_set_routes_rewrite_and_skip_proxy_cache(self) -> None:
        for first, second, expected_path in (
            (self.ffprobe_1, self.ffprobe_2, "/ffprobe?paths=rtsp://10.0.0.1/s"),
            (self.snap_1, self.snap_2, "/ffprobe/snapshot?url=rtsp://10.0.0.1/s"),
            (self.onvif_1, self.onvif_2, "/onvif/probe?host=10.0.0.1&port=80"),
        ):
            with self.subTest(path=expected_path):
                self.assertEqual(first[0], 200)
                self.assertEqual(second[0], 200)
                self.assertEqual(json.loads(first[2])["path"], expected_path)
                self.assertEqual(json.loads(first[2])["count"], 1)
                self.assertEqual(json.loads(second[2])["count"], 2)
                self.assertNotIn("x-cache-status", second[1])

        self.assertEqual(self.cfgset[0], 200)
        self.assertEqual(
            json.loads(self.cfgset[2])["path"],
            "/config/set?cameras.front.detect.enabled=true",
        )

    def test_go2rtc_stream_get_keeps_proxy_cache_while_put_is_uncached(self) -> None:
        self.assertEqual(self.go2rtc_get_1[0], 200)
        self.assertEqual(self.go2rtc_get_2[0], 200)
        self.assertEqual(
            json.loads(self.go2rtc_get_1[2])["path"], "/go2rtc/streams/front_door"
        )
        self.assertEqual(json.loads(self.go2rtc_get_1[2])["count"], 1)
        self.assertEqual(json.loads(self.go2rtc_get_2[2])["count"], 1)
        self.assertEqual(self.go2rtc_get_1[1].get("x-cache-status"), "MISS")
        self.assertEqual(self.go2rtc_get_2[1].get("x-cache-status"), "HIT")

        self.assertEqual(self.go2rtc_put_1[0], 200)
        self.assertEqual(self.go2rtc_put_2[0], 200)
        self.assertEqual(
            json.loads(self.go2rtc_put_1[2])["path"],
            "/go2rtc/streams/wizard_1?src=rtsp://10.0.0.1/s",
        )
        self.assertEqual(json.loads(self.go2rtc_put_1[2])["count"], 1)
        self.assertEqual(json.loads(self.go2rtc_put_2[2])["count"], 2)

    def test_upstream_errors_on_credential_routes_stay_out_of_error_and_access_logs(
        self,
    ) -> None:
        self.assertEqual(self.fail_statuses, [502] * len(ERROR_PASSWORDS))
        self.assertEqual(self.control_fail[0], 502)
        # Positive control: an error outside the quiet locations reaches error_log.
        self.assertIn("control_err", self.error_text)
        for password in ERROR_PASSWORDS:
            self.assertNotIn(password, self.error_text)
            self.assertNotIn(password, self.access_text)


if __name__ == "__main__":
    unittest.main()
