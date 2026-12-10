"""nginx returns a JSON 401 body for unauthenticated /api/version requests (B72).

Runs the image's nginx with the real /api/version and @api_version_401 locations
from nginx.conf (plus auth_request.conf, proxy.conf and security_headers.conf),
and checks that the unauthenticated reply matches the shared Android contract
fixture byte for byte while authenticated requests still reach the backend.
"""

import http.client
import json
import shutil
import signal
import socket
import subprocess
import tempfile
import time
import unittest
from pathlib import Path

NGINX = "/usr/local/nginx/sbin/nginx"
ROOT = Path(__file__).resolve().parents[2]
CONF_DIR = ROOT / "docker/main/rootfs/usr/local/nginx/conf"
CONTRACT_DIR = ROOT / "fork/android/app/src/test/resources/contract"
UNAUTH_FIXTURE = CONTRACT_DIR / "version_unauthenticated.json"
VERSION_FIXTURE = CONTRACT_DIR / "version.txt"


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


class TestNginxVersionAuth(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.tmp = Path(tempfile.mkdtemp(prefix="nginx-b72-"))
        cls.addClassCleanup(shutil.rmtree, cls.tmp, True)
        for name in ("auth_request.conf", "proxy.conf", "security_headers.conf"):
            shutil.copy2(CONF_DIR / name, cls.tmp / name)

        cls.socket_path = str(cls.tmp / "nginx.sock")
        cls.backend_socket = str(cls.tmp / "backend.sock")
        cls.access_log = cls.tmp / "access.log"
        conf = (CONF_DIR / "nginx.conf").read_text()
        version_text = VERSION_FIXTURE.read_text()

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
    server_tokens off;
    default_type application/octet-stream;
    map_hash_bucket_size 256;
{temp_paths}
    access_log {cls.access_log};
    {_block(conf, "map $scheme $hsts_value {")}
    {_block(conf, "map $http_x_forwarded_host $forwarded_host {")}
    {_block(conf, 'map "$proxy_host:$http_upgrade" $forward_upgrade {')}
    {_block(conf, "map $forward_upgrade $forward_connection {")}
    upstream frigate_api {{
        server unix:{cls.backend_socket};
    }}
    server {{
        listen unix:{cls.backend_socket};
        access_log off;
        location = /version {{
            default_type text/plain;
            return 200 "{version_text}";
        }}
    }}
    server {{
        listen unix:{cls.socket_path};
        location = /auth {{
            internal;
            if ($http_cookie = "frigate_token=valid") {{
                return 202;
            }}
            return 401;
        }}
        {_block(conf, "location /api/version {")}
        {_block(conf, "location @api_version_401 {")}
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
        cls._wait_for_socket(cls.socket_path)
        cls._wait_for_socket(cls.backend_socket)
        cls.unauth_reply = cls._get("/api/version")
        cls.auth_reply = cls._get(
            "/api/version", headers={"Cookie": "frigate_token=valid"}
        )
        cls.nginx.send_signal(signal.SIGQUIT)
        _, cls.stderr = cls.nginx.communicate(timeout=10)

    @classmethod
    def _stop_nginx(cls) -> None:
        if cls.nginx.poll() is None:
            cls.nginx.kill()
            cls.nginx.communicate()

    @classmethod
    def _wait_for_socket(cls, path: str) -> None:
        deadline = time.monotonic() + 10
        while True:
            probe = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
            try:
                probe.connect(path)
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
    def _get(
        cls, uri: str, headers: dict[str, str] | None = None
    ) -> tuple[int, dict[str, str], str]:
        connection = _UnixConnection(cls.socket_path)
        try:
            req_headers = {"Connection": "close", **(headers or {})}
            connection.request("GET", uri, headers=req_headers)
            response = connection.getresponse()
            body = response.read().decode("utf-8")
            resp_headers = {k.lower(): v for k, v in response.getheaders()}
            return response.status, resp_headers, body
        finally:
            connection.close()

    def test_unauthenticated_version_matches_shared_contract_fixture(self) -> None:
        fixture = json.loads(UNAUTH_FIXTURE.read_text())
        status, headers, body = self.unauth_reply
        self.assertEqual(status, fixture["status"])
        self.assertEqual(headers.get("content-type"), fixture["content_type"])
        self.assertEqual(body, fixture["body"])
        self.assertEqual(headers.get("cache-control"), "no-store")
        self.assertEqual(headers.get("x-content-type-options"), "nosniff")

    def test_authenticated_version_reaches_upstream(self) -> None:
        status, headers, body = self.auth_reply
        self.assertEqual(status, 200)
        self.assertTrue(headers.get("content-type", "").startswith("text/plain"))
        self.assertEqual(body, VERSION_FIXTURE.read_text())

    def test_version_requests_stay_out_of_logs_and_emit_no_warnings(self) -> None:
        self.assertEqual(self.access_log.read_text(), "")
        self.assertEqual(self.stderr, b"")


if __name__ == "__main__":
    unittest.main()
