"""Regression tests for runtime camera add and delete handling."""

import asyncio
import os
import sys
import tempfile
import threading
import time
import unittest
from types import SimpleNamespace
from unittest.mock import MagicMock, patch

from frigate.data_processing.types import PostProcessDataEnum

# LicensePlatePostProcessor is imported via the maintainer rather than from
# data_processing.post.license_plate, which circularly imports back through
# frigate.embeddings before that package finishes initializing
from frigate.embeddings.maintainer import (
    AudioTranscriptionPostProcessor,
    EmbeddingMaintainer,
    LicensePlatePostProcessor,
    ObjectDescriptionProcessor,
    ReviewDescriptionProcessor,
)
from frigate.ptz.autotrack import PtzAutoTracker
from frigate.review.maintainer import ReviewSegmentMaintainer
from frigate.track.object_processing import TrackedObjectProcessor
from frigate.util import camera_cleanup

# the processor modules, looked up once the maintainer has loaded them
audio_transcription = sys.modules[AudioTranscriptionPostProcessor.__module__]
object_descriptions = sys.modules[ObjectDescriptionProcessor.__module__]


def _make_processor() -> TrackedObjectProcessor:
    """Build a processor with no cameras, bypassing __init__."""
    processor = TrackedObjectProcessor.__new__(TrackedObjectProcessor)
    processor.camera_states = {}
    processor.camera_states_lock = threading.Lock()
    processor.config = SimpleNamespace(cameras={})
    processor.event_sender = MagicMock()
    processor.detection_publisher = MagicMock()
    processor.ongoing_manual_events = {}
    return processor


class TestObjectProcessorUnknownCamera(unittest.TestCase):
    def test_save_lpr_snapshot_ignores_unknown_camera(self):
        processor = _make_processor()

        # 1x1 png, base64; decoding must not be what fails
        payload = (
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==",
            "1234.5-abcdef",
            "deleted_cam",
        )

        processor.save_lpr_snapshot(payload)

        processor.event_sender.publish.assert_not_called()

    def test_create_manual_event_ignores_unknown_camera(self):
        processor = _make_processor()

        payload = (
            1234.5,
            "deleted_cam",
            "person",
            "1234.5-abcdef",
            True,
            0.9,
            None,
            None,
            "api",
            False,
            None,
            None,
        )

        processor.create_manual_event(payload)

        processor.event_sender.publish.assert_not_called()
        self.assertEqual(processor.ongoing_manual_events, {})

    def test_create_lpr_event_ignores_unknown_camera(self):
        processor = _make_processor()

        payload = (
            1234.5,
            "deleted_cam",
            "license_plate",
            "1234.5-abcdef",
            True,
            0.9,
            None,
            "ABC123",
        )

        processor.create_lpr_event(payload)

        processor.event_sender.publish.assert_not_called()
        self.assertEqual(processor.ongoing_manual_events, {})

    def test_create_manual_event_ignores_camera_added_but_not_yet_drained(self):
        """The add window: present in config.cameras, absent from camera_states.

        debug_replay writes the camera into the shared config before publishing
        add, so a guard on config.cameras passes here and falls through to
        camera_states. This test fails against such a guard.
        """
        processor = _make_processor()
        processor.config = SimpleNamespace(
            cameras={
                "new_cam": SimpleNamespace(
                    record=SimpleNamespace(event_pre_capture=5, enabled=True)
                )
            }
        )

        payload = (
            1234.5,
            "new_cam",
            "person",
            "1234.5-abcdef",
            True,
            0.9,
            None,
            None,
            "api",
            False,
            None,
            None,
        )

        processor.create_manual_event(payload)

        processor.event_sender.publish.assert_not_called()


class TestEmbeddingsUnknownCamera(unittest.TestCase):
    def _make_maintainer(self) -> EmbeddingMaintainer:
        maintainer = EmbeddingMaintainer.__new__(EmbeddingMaintainer)
        maintainer.config = SimpleNamespace(cameras={})
        maintainer.event_end_subscriber = MagicMock()
        maintainer.realtime_processors = [MagicMock()]
        # spec is required: the dispatch loop is a chain of isinstance checks,
        # and a bare MagicMock matches none of them, so the crashing branch
        # would never run and the test would pass against unfixed code
        maintainer.post_processors = [MagicMock(spec=LicensePlatePostProcessor)]
        maintainer.detected_license_plates = {"1234.5-abcdef": {"obj_data": {}}}
        maintainer.recordings_available_through = {"deleted_cam": 1234.5}
        maintainer.event_metadata_publisher = MagicMock()
        return maintainer

    def test_process_finalized_skips_unknown_camera(self):
        maintainer = self._make_maintainer()
        # updated_db=False bypasses the Event.get branch, which would hit the
        # database and mask the KeyError this test is about
        maintainer.event_end_subscriber.check_for_update.side_effect = [
            ("1234.5-abcdef", "deleted_cam", False),
            None,
        ]

        maintainer._process_finalized()

        maintainer.post_processors[0].process_data.assert_not_called()

    def test_process_finalized_still_expires_realtime_state(self):
        """The guard must not skip per-event cleanup, only post processing."""
        maintainer = self._make_maintainer()
        maintainer.event_end_subscriber.check_for_update.side_effect = [
            ("1234.5-abcdef", "deleted_cam", False),
            None,
        ]

        maintainer._process_finalized()

        maintainer.realtime_processors[0].expire_object.assert_called_once_with(
            "1234.5-abcdef", "deleted_cam"
        )

    def test_process_finalized_releases_descriptions_for_unknown_camera(self):
        """Tracked thumbnails for a removed camera must not leak."""
        maintainer = self._make_maintainer()
        descriptions = MagicMock(spec=ObjectDescriptionProcessor)
        maintainer.post_processors = [descriptions]
        maintainer.event_end_subscriber.check_for_update.side_effect = [
            ("1234.5-abcdef", "deleted_cam", False),
            None,
        ]

        maintainer._process_finalized()

        descriptions.cleanup_event.assert_called_once_with("1234.5-abcdef")
        descriptions.process_data.assert_not_called()

    def test_expire_dedicated_lpr_keeps_expiring_known_cameras(self):
        maintainer = self._make_maintainer()
        maintainer.config = SimpleNamespace(
            cameras={"lpr_cam": SimpleNamespace(lpr=SimpleNamespace(expire_time=5))}
        )
        maintainer.detected_license_plates = {
            "old": {"camera": "lpr_cam", "last_seen": 1.0},
            "fresh": {"camera": "lpr_cam", "last_seen": time.time()},
            "unseen": {"camera": "lpr_cam"},
        }

        maintainer._expire_dedicated_lpr()

        self.assertEqual(set(maintainer.detected_license_plates), {"fresh", "unseen"})
        maintainer.event_metadata_publisher.publish.assert_called_once()
        self.assertEqual(
            maintainer.event_metadata_publisher.publish.call_args.args[0][0], "old"
        )

    def test_expire_dedicated_lpr_drops_entry_for_unknown_camera(self):
        maintainer = self._make_maintainer()
        maintainer.detected_license_plates = {
            "1234.5-abcdef": {"camera": "deleted_cam", "last_seen": 1.0}
        }

        maintainer._expire_dedicated_lpr()

        self.assertEqual(maintainer.detected_license_plates, {})


class TestReviewMaintainerRemoval(unittest.TestCase):
    def test_camera_removal_ends_segment_and_clears_state(self):
        maintainer = ReviewSegmentMaintainer.__new__(ReviewSegmentMaintainer)
        maintainer.active_review_segments = {"deleted_cam": MagicMock()}
        maintainer.indefinite_events = {"deleted_cam": {"1234.5-abcdef": 1.0}}
        maintainer.recent_classification_state_changes = {
            "deleted_cam": [{"model": "gate", "from": "a", "to": "b", "timestamp": 1.0}]
        }
        maintainer.forcibly_end_segment = MagicMock()
        maintainer.frame_manager = MagicMock()

        maintainer._handle_camera_removed("deleted_cam")

        maintainer.forcibly_end_segment.assert_called_once_with("deleted_cam")
        maintainer.frame_manager.close_camera.assert_called_once_with("deleted_cam")
        self.assertNotIn("deleted_cam", maintainer.indefinite_events)
        self.assertNotIn("deleted_cam", maintainer.recent_classification_state_changes)


class TestAutotrackerMoveQueue(unittest.TestCase):
    def test_move_queue_drops_move_for_removed_camera(self):
        tracker = PtzAutoTracker.__new__(PtzAutoTracker)
        tracker.stop_event = MagicMock()
        # one pass through the loop, then stop
        tracker.stop_event.is_set.side_effect = [False, True]
        tracker.ptz_metrics = {}
        tracker.move_queues = {"deleted_cam": asyncio.Queue()}
        tracker.move_queue_locks = {"deleted_cam": asyncio.Lock()}
        tracker.onvif = MagicMock()
        tracker.config = SimpleNamespace(cameras={})
        tracker.move_queues["deleted_cam"].put_nowait((1234.5, 0.1, 0.1, 0.0))

        asyncio.run(tracker._process_move_queue("deleted_cam"))

        tracker.onvif._move_relative.assert_not_called()


class TestCameraStateAccessors(unittest.TestCase):
    def test_get_camera_state_returns_none_for_unknown_camera(self):
        processor = _make_processor()

        self.assertIsNone(processor.get_camera_state("deleted_cam"))

    def test_get_camera_states_returns_a_snapshot_not_a_view(self):
        """A live values() view raises RuntimeError if the writer pops mid-iteration."""
        processor = _make_processor()
        processor.camera_states = {"one": MagicMock(), "two": MagicMock()}

        states = processor.get_camera_states()
        processor.camera_states.pop("one")

        self.assertEqual(len(states), 2)

    def test_get_current_frame_time_is_zero_for_unknown_camera(self):
        processor = _make_processor()

        self.assertEqual(processor.get_current_frame_time("deleted_cam"), 0.0)


class TestReviewMaintainerRunLoopRemoval(unittest.TestCase):
    def test_remove_topic_closes_out_each_deleted_camera(self):
        maintainer = ReviewSegmentMaintainer.__new__(ReviewSegmentMaintainer)
        maintainer.stop_event = MagicMock()
        # one pass through the loop, then stop
        maintainer.stop_event.is_set.side_effect = [False, True]
        maintainer.config_subscriber = MagicMock()
        maintainer.config_subscriber.check_for_updates.return_value = {
            "remove": ["deleted_cam", "other_cam"]
        }
        maintainer.detection_subscriber = MagicMock()
        maintainer.detection_subscriber.check_for_update.return_value = None
        maintainer.requestor = MagicMock()
        maintainer.indefinite_events = {"deleted_cam": {"1234.5-abcdef": 1.0}}
        maintainer.recent_classification_state_changes = {}
        maintainer.forcibly_end_segment = MagicMock()
        maintainer.frame_manager = MagicMock()

        maintainer.run()

        self.assertEqual(
            [c.args for c in maintainer.forcibly_end_segment.call_args_list],
            [("deleted_cam",), ("other_cam",)],
        )
        self.assertEqual(
            [c.args for c in maintainer.frame_manager.close_camera.call_args_list],
            [("deleted_cam",), ("other_cam",)],
        )
        self.assertEqual(maintainer.indefinite_events, {})


class TestPostProcessorsUnknownCamera(unittest.TestCase):
    """GenAI and transcription post processors skip deleted cameras."""

    def test_review_description_skips_unknown_camera(self):
        processor = ReviewDescriptionProcessor.__new__(ReviewDescriptionProcessor)
        processor.config = SimpleNamespace(cameras={})
        processor.metrics = MagicMock()
        processor.review_desc_dps = MagicMock()
        processor.genai_manager = MagicMock()
        processor.start_analysis = MagicMock()

        processor.process_data(
            {"type": "end", "after": {"id": "r1", "camera": "deleted_cam"}},
            PostProcessDataEnum.review,
        )

        processor.start_analysis.assert_not_called()

    def test_object_description_regeneration_skips_unknown_camera(self):
        processor = ObjectDescriptionProcessor.__new__(ObjectDescriptionProcessor)
        processor.config = SimpleNamespace(cameras={})
        event = SimpleNamespace(id="1234.5-abcdef", camera="deleted_cam")

        with (
            patch.object(object_descriptions.Event, "get", return_value=event),
            patch.object(object_descriptions, "get_event_thumbnail_bytes") as thumb,
            self.assertLogs(object_descriptions.logger, "ERROR") as logs,
        ):
            processor.handle_request(
                "regenerate_description",
                {"event_id": event.id, "source": "thumbnails", "force": True},
            )

        thumb.assert_not_called()
        self.assertIn("Camera deleted_cam no longer exists", logs.output[0])

    def _audio_processor(self, cameras: dict) -> AudioTranscriptionPostProcessor:
        processor = AudioTranscriptionPostProcessor.__new__(
            AudioTranscriptionPostProcessor
        )
        processor.config = SimpleNamespace(cameras=cameras)
        return processor

    def _recording(self, camera: str) -> dict:
        return {
            "event_id": "1234.5-abcdef",
            "camera": camera,
            "frame_time": 100.0,
            "recordings_available": 130.0,
        }

    def test_audio_transcription_skips_unknown_camera(self):
        processor = self._audio_processor({})

        with patch.object(audio_transcription, "get_audio_from_recording") as audio:
            processor.process_data(
                self._recording("deleted_cam"), PostProcessDataEnum.recording
            )

        audio.assert_not_called()

    def test_audio_transcription_reads_the_known_camera_ffmpeg_config(self):
        ffmpeg = object()
        processor = self._audio_processor({"front": SimpleNamespace(ffmpeg=ffmpeg)})

        with patch.object(
            audio_transcription, "get_audio_from_recording", return_value=None
        ) as audio:
            processor.process_data(
                self._recording("front"), PostProcessDataEnum.recording
            )

        audio.assert_called_once_with(ffmpeg, "front", 100.0, 130.0, sample_rate=16000)


class TestCameraRecordingCleanup(unittest.TestCase):
    def test_delete_removes_recordings_and_keeps_colliding_dirs(self):
        own = [
            "recordings/2026-11-22/10/front/00.00.mp4",
            "recordings/2026-11-22/10/front@sub/00.00.mp4",
            "recordings/2026-11-23/03/front/10.00.mp4",
            "clips/thumbs/front/a.webp",
            "clips/previews/front/1.mp4",
            "clips/lpr/front/a/1.jpg",
            "clips/triggers/front/t.webp",
        ]
        other = [
            "recordings/2026-11-22/10/front_door/00.00.mp4",
            "recordings/front/keep.mp4",
            "recordings/archive/10/front/keep.mp4",
            "recordings/2026-11-22/24/front/keep.mp4",
            "outside/front/keep.mp4",
            "clips/front/dataset/a.jpg",
            "clips/thumbs/front_door/b.webp",
        ]

        with tempfile.TemporaryDirectory() as root:
            for name in own + other:
                path = os.path.join(root, name)
                os.makedirs(os.path.dirname(path), exist_ok=True)
                open(path, "w").close()

            os.symlink(
                os.path.join(root, "outside"),
                os.path.join(root, "recordings", "2026-11-22", "11"),
            )
            clips = os.path.join(root, "clips")
            with patch.multiple(
                camera_cleanup,
                CLIPS_DIR=clips,
                RECORD_DIR=os.path.join(root, "recordings"),
                THUMB_DIR=os.path.join(clips, "thumbs"),
            ):
                camera_cleanup.cleanup_camera_files("front")

            remaining = [
                n for n in own + other if os.path.exists(os.path.join(root, n))
            ]

        self.assertEqual(remaining, other)


class TestCameraFileCleanup(unittest.TestCase):
    def test_delete_keeps_media_of_camera_sharing_name_prefix(self):
        own = [
            "front-1700000000.123456-abc123.jpg",
            "front-1700000000.123456-abc123-clean.webp",
            "review/thumb-front-1700000000.5-abc123.webp",
        ]
        other = [
            "front-door-1700000000.123456-def456.jpg",
            "front-door-1700000000.123456-def456-clean.webp",
            "review/thumb-front-door-1700000000.5-def456.webp",
        ]

        with tempfile.TemporaryDirectory() as clips:
            os.makedirs(os.path.join(clips, "review"))
            for name in own + other:
                open(os.path.join(clips, name), "w").close()

            with patch.multiple(
                camera_cleanup, CLIPS_DIR=clips, RECORD_DIR=clips, THUMB_DIR=clips
            ):
                camera_cleanup.cleanup_camera_files("front")

            remaining = [
                n for n in own + other if os.path.exists(os.path.join(clips, n))
            ]

        self.assertEqual(remaining, other)
