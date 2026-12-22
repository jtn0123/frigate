"""Regression tests for the passive camera network sampler."""

import json
import sqlite3
import subprocess
import tempfile
import unittest
from contextlib import closing
from pathlib import Path
from unittest.mock import patch

import camera_network as net


def producer(ident=1, received=200, peer="192.0.2.1:554"):
    return {
        "producers": [
            {
                "remote_addr": peer,
                "bytes_recv": received,
                "id": ident,
                "url": "rtsp://private",
            },
            {"url": "inactive"},
        ],
        "consumers": [{"source": "private"}],
    }


def socket(port, segments, unordered=0):
    return (
        f"0 0 192.0.2.2:{port} 192.0.2.1:554\n"
        f"\tcubic data_segs_in:{segments} rcv_ooopack:{unordered}\n"
    )


class NetworkTest(unittest.TestCase):
    def setUp(self):
        self.previous = net.Baseline({}, {})

    def read(self, streams, sockets):
        with (
            patch.object(net, "_streams", return_value=streams),
            patch.object(net, "_sockets", return_value=sockets),
        ):
            sample, self.previous = net.sample(["yard", "gate"], self.previous)
        self.assertNotIn("private", json.dumps(sample))
        self.assertNotIn("192.0.", json.dumps(sample))
        return sample

    def test_aggregate_camera_sockets_and_count_only_comparable_deltas(self):
        streams = {"yard": producer(), "yard_sub": producer(2)}
        state = self.read(streams, socket(1, 50) + socket(2, 10))
        self.assertIsNone(state["tcp"]["yard"]["segments"])
        self.assertIsNone(state["streams"]["yard"]["reconnected"])
        streams["yard"] = producer(received=205)
        state = self.read(streams, socket(1, 55, 3) + socket(2, 12) + socket(3, 7))
        self.assertEqual(
            state["tcp"]["yard"],
            {"connections": 3, "comparable": 2, "segments": 7, "out_of_order": 3},
        )
        self.assertEqual(state["streams"]["yard"]["delta"], 5)
        self.assertEqual(state["streams"]["yard_sub"]["delta"], 0)
        self.assertFalse(state["streams"]["yard_sub"]["reconnected"])
        self.assertIsNone(state["streams"]["gate"])

    def test_no_attribution_when_peer_is_shared_or_not_in_inventory(self):
        for alias in ("gate", "unlisted"):
            state = self.read({"yard": producer(), alias: producer(2)}, socket(1, 4))
            self.assertEqual(state["unknown"], 1)
            self.assertIsNone(state["tcp"]["yard"])
        state = self.read({"unlisted": producer()}, socket(1, 4))
        self.assertEqual(state["unknown"], 1)
        self.assertNotIn("unlisted", json.dumps(state))

    def test_forwarded_sockets_need_matching_camera_and_local_ffmpeg(self):
        publisher = (
            '0 0 127.0.0.1:1423 127.0.0.1:8554 users:(("ffmpeg",pid=21,fd=4))\n'
            "\tcubic data_segs_in:1\n"
        )
        for suffix, port in ((":554", 554), ("", 80), (":80", 80)):
            stream = producer(peer=f"127.0.0.1:1423 forwarded 192.0.2.1{suffix}")
            source = (
                f'0 0 192.0.2.2:72 192.0.2.1:{port} users:(("ffmpeg",pid=21,fd=3))\n'
                "\tcubic data_segs_in:120 rcv_ooopack:8\n"
            )
            state = self.read({"yard": stream}, source + publisher)
            self.assertEqual(state["tcp"]["yard"]["connections"], 1)
            self.assertEqual(state["unknown"], 0)
            self.assertNotIn("1423", json.dumps(state))
            for wrong in (
                "",
                publisher.replace("pid=21", "pid=22"),
                publisher.replace("1423", "1424"),
                publisher + publisher.replace("1423", "1424"),
            ):
                state = self.read({"yard": stream}, wrong + source)
                self.assertIsNone(state["tcp"]["yard"])
                self.assertEqual(state["unknown"], 1)
            self.assertIsNone(
                self.read({"yard": stream, "gate": stream}, source + publisher)["tcp"][
                    "yard"
                ]
            )
            self.assertIsNone(self.read({"yard": stream}, socket(1, 20))["tcp"]["yard"])

    def test_local_encoder_reconnects_and_no_negative_deltas(self):
        for ident, received in ((1, 50), (2, 90), (2, 20)):
            state = self.read(
                {"yard": producer(ident, received, "127.0.0.1:1200")}, socket(1, 10)
            )
            self.assertEqual(state["unknown"], 1)
            self.assertIsNone(state["tcp"]["yard"])
            self.assertIsNone(state["streams"]["yard"]["delta"])
            if ident == 2:
                self.assertTrue(state["streams"]["yard"]["reconnected"])

    def test_unavailable_data_preserves_only_valid_evidence(self):
        self.assertIsNone(
            self.read({"yard": producer(received=False)}, "")["streams"]["yard"]
        )
        with (
            patch.object(net, "_streams", return_value={"yard": producer()}),
            patch.object(
                net, "_sockets", side_effect=subprocess.TimeoutExpired("ss", 3)
            ),
        ):
            result, previous = net.sample(["yard"], self.previous)
            self.assertIsNone(result["tcp"])
            self.assertEqual(result["streams"]["yard"]["bytes"], 200)
        with patch.object(net, "_streams", side_effect=OSError("private")):
            result, previous = net.sample(["yard"], previous)
            self.assertEqual(result, {"streams": None, "tcp": None, "unknown": None})
            self.assertEqual(previous, net.Baseline({}, {}))

    def test_local_probe_only_reads_expected_fields_and_never_follows_redirects(self):
        with (
            patch.object(net.http.client, "HTTPConnection") as connection,
            patch.object(
                net.subprocess, "check_output", side_effect=["12", socket(1, 30)]
            ) as command,
            patch("sys.argv", ["collector", "--once", "yard"]),
            patch("builtins.print") as emit,
        ):
            response = connection.return_value.getresponse.return_value
            response.status = 200
            response.read.return_value = json.dumps({"yard": producer()}).encode()
            net.main()
            result = emit.call_args.args[0]
            self.assertNotIn("private", result)
            self.assertEqual(json.loads(result)["tcp"]["yard"]["connections"], 1)
            connection.return_value.request.assert_called_once_with(
                "GET", "/api/go2rtc/streams"
            )
            self.assertEqual(
                command.call_args.args[0][:5], ("nsenter", "-t", "12", "-n", "ss")
            )
            response.status = 302
            self.assertRaises(ValueError, net._streams)
            response.status = 200
            response.read.return_value = b"[]"
            self.assertRaises(ValueError, net._streams)
        with patch.object(net, "_command", return_value="0"):
            self.assertRaises(ValueError, net._sockets)

    def test_retention_and_clock_reversal(self):
        with (
            tempfile.TemporaryDirectory() as folder,
            patch.object(net, "HISTORY", str(Path(folder) / "history.sqlite")),
            patch("sys.argv", ["collector", "yard"]),
            patch.object(
                net.time,
                "time",
                side_effect=[1, 10, net.RETENTION + 5, net.RETENTION + 2],
            ),
            patch.object(
                net.time, "sleep", side_effect=[None, None, None, KeyboardInterrupt]
            ),
            patch.object(net, "_streams", return_value={"yard": producer()}),
            patch.object(net, "_sockets", return_value=""),
        ):
            self.assertRaises(KeyboardInterrupt, net.main)
            with closing(sqlite3.connect(net.HISTORY)) as db:
                rows = db.execute(
                    "SELECT time, data FROM samples ORDER BY time"
                ).fetchall()
            self.assertEqual([t for t, _ in rows], [10, net.RETENTION + 2])
            self.assertNotIn("private", str(rows))
