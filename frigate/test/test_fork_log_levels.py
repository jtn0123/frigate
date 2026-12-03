"""urllib3 stays quiet at a debug log level (E53).

urllib3 logs each request line at debug, so with `logger: default: debug` the
Reolink detection request, which carries the camera password in its query
string, would be printed. apply_log_levels quiets urllib3 by default.
"""

import logging
import threading
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

from urllib3 import HTTPConnectionPool

from frigate.log import LogLevel, apply_log_levels

PASSWORD = "Wiz4rd-reolink"


class _Handler(BaseHTTPRequestHandler):
    def do_GET(self) -> None:
        self.send_response(200)
        self.send_header("Content-Length", "2")
        self.end_headers()
        self.wfile.write(b"[]")

    def log_message(self, format: str, *args: object) -> None:
        """Keep the test server's own request lines off stderr."""


class _Records(logging.Handler):
    def __init__(self) -> None:
        super().__init__(logging.DEBUG)
        self.messages: list[str] = []

    def emit(self, record: logging.LogRecord) -> None:
        self.messages.append(f"{record.name} {record.getMessage()}")


class TestUrllib3LogLevel(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.server = ThreadingHTTPServer(("127.0.0.1", 0), _Handler)
        cls.thread = threading.Thread(target=cls.server.serve_forever, daemon=True)
        cls.thread.start()

    @classmethod
    def tearDownClass(cls) -> None:
        cls.server.shutdown()
        cls.server.server_close()
        cls.thread.join()

    def setUp(self) -> None:
        # apply_log_levels changes process-wide loggers; put them back
        root = logging.getLogger()
        saved = {
            name: logger.level
            for name, logger in root.manager.loggerDict.items()
            if isinstance(logger, logging.Logger)
        }
        saved_root = root.level

        def restore() -> None:
            for name, logger in root.manager.loggerDict.items():
                if isinstance(logger, logging.Logger):
                    logger.setLevel(saved.get(name, logging.NOTSET))
            root.setLevel(saved_root)

        self.addCleanup(restore)
        self.records = _Records()
        root.addHandler(self.records)
        self.addCleanup(root.removeHandler, self.records)

    def reolink_request(self) -> None:
        port = self.server.server_address[1]
        with HTTPConnectionPool("127.0.0.1", port=port, timeout=5) as pool:
            response = pool.request(
                "GET",
                f"/api.cgi?cmd=GetEnc&user=admin&password={PASSWORD}",
                retries=False,
            )
        self.assertEqual(response.status, 200)

    def test_debug_level_does_not_print_urllib3_request_lines(self) -> None:
        apply_log_levels("DEBUG", {})
        self.assertTrue(logging.getLogger().isEnabledFor(logging.DEBUG))
        self.assertEqual(logging.getLogger("urllib3").level, logging.WARNING)
        self.reolink_request()
        self.assertEqual(
            [message for message in self.records.messages if PASSWORD in message],
            [],
        )

    def test_a_configured_urllib3_level_still_wins(self) -> None:
        # the leak the default prevents: urllib3 at debug prints the password
        apply_log_levels("DEBUG", {"urllib3": LogLevel.debug})
        self.assertEqual(logging.getLogger("urllib3").level, logging.DEBUG)
        self.reolink_request()
        self.assertTrue(
            any(
                message.startswith("urllib3.connectionpool") and PASSWORD in message
                for message in self.records.messages
            ),
            self.records.messages,
        )


if __name__ == "__main__":
    unittest.main()
