"""D103: recover a stuck dedicated recorder after the detect stream returns."""

from datetime import timedelta
from unittest import TestCase
from unittest.mock import MagicMock, patch

from frigate.config.camera.ffmpeg import CameraRoleEnum
from frigate.test.test_camera_watchdog import build_watchdog
from frigate.test.test_record_watchdog import START
from frigate.video.ffmpeg import _check_record_staleness


class TestReconnectStall(TestCase):
    def setUp(self):
        self.dog = build_watchdog()
        self.dog.camera_fps.value = 5
        self.dog._last_detect_status = "online"
        self.dog.reconnect_timestamps.append(START.timestamp() - 25)
        self.dog.latest_valid_segment_time["main"] = START.timestamp() - 62
        self.process = {
            "cmd": ["ffmpeg"],
            "roles": [CameraRoleEnum.record],
            "logpipe": MagicMock(),
            "process": MagicMock(**{"poll.return_value": None}),
        }
        self.scan(52)

    def scan(self, age, stream="main"):
        timestamp = START.timestamp() - age if age is not None else None
        self.dog.segment_subscriber.check_for_update.side_effect = [
            ("recordings/latest", (self.dog.config.name, stream, timestamp, None)),
            (None, None),
        ]
        self.dog._drain_segment_updates()

    def check(self, can_restart=True):
        return _check_record_staleness(
            self.dog, self.process, ["main"], 100.0, START, can_restart
        )

    @patch("frigate.video.ffmpeg.start_or_restart_ffmpeg")
    @patch("frigate.video.ffmpeg.stop_ffmpeg")
    def test_restart_only_recorder_once_with_full_grace(self, stop, start):
        old_recorder = self.process["process"]
        start.return_value.poll.return_value = None
        self.assertFalse(self.check(can_restart=False))
        self.assertTrue(self.check())
        stop.assert_called_once_with(old_recorder, self.dog.logger)
        start.assert_called_once()
        self.assertEqual(
            self.dog.stream_grace_until, {"main": START + timedelta(seconds=120)}
        )
        self.dog.requestor.send_data.assert_called_once_with(
            f"{self.dog.config.name}/status/record", "offline"
        )
        self.assertFalse(self.check())

    @patch("frigate.video.ffmpeg.start_or_restart_ffmpeg")
    @patch("frigate.video.ffmpeg.stop_ffmpeg")
    def test_empty_cache_report_also_confirms_no_progress(self, stop, start):
        self.scan(None)
        self.assertTrue(self.check())
        stop.assert_called_once()
        start.assert_called_once()

    def test_healthy_cache_and_slow_validation_do_not_restart(self):
        self.scan(5)
        self.assertFalse(self.check())
        self.scan(50)
        self.assertFalse(self.check())
        self.scan(52)
        self.dog.latest_valid_segment_time["main"] = START.timestamp() - 5
        self.assertFalse(self.check())

    def test_silent_maintainer_and_unrelated_scans_do_not_restart(self):
        self.dog.segment_subscriber.check_for_update.side_effect = [(None, None)]
        self.dog._drain_segment_updates()
        self.assertFalse(self.check())
        self.scan(52, stream="sub")
        self.assertFalse(self.check())

    def test_detect_must_have_returned_after_recent_reconnect(self):
        for age in (None, 5, 110):
            self.dog.reconnect_timestamps.clear()
            if age:
                self.dog.reconnect_timestamps.append(START.timestamp() - age)
            self.assertFalse(self.check())
        self.dog.reconnect_timestamps.append(START.timestamp() - 25)
        self.dog._last_detect_status = "offline"
        self.assertFalse(self.check())
        self.dog._last_detect_status = "online"
        self.dog.camera_fps.value = 0
        self.assertFalse(self.check())

    def test_recent_progress_must_not_be_mistaken_for_the_same_outage(self):
        self.dog.reconnect_timestamps.clear()
        self.dog.reconnect_timestamps.append(START.timestamp() - 65)
        self.assertFalse(self.check())

    def test_startup_and_never_validated_recorders_keep_normal_grace(self):
        self.dog.record_enable_time = START - timedelta(seconds=89)
        self.assertFalse(self.check())
        self.dog.record_enable_time = None
        self.dog.latest_valid_segment_time.clear()
        self.assertFalse(self.check())

    def test_long_segments_and_shared_roles_keep_normal_threshold(self):
        self.dog.config.ffmpeg.output_args.record = (
            "-f segment -segment_time 60 -c copy"
        )
        self.assertFalse(self.check())
        self.dog.config.ffmpeg.output_args.record = (
            "-f segment -segment_time 10 -c copy"
        )
        self.process["roles"].append(CameraRoleEnum.audio)
        self.assertFalse(self.check())
        self.assertIsNone(self.dog._stream_staleness("main", START))
