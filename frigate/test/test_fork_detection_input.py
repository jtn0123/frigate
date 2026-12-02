"""Regression tests for shared detection input and inference timing."""

import unittest
from types import SimpleNamespace
from unittest.mock import Mock, call, patch

import numpy as np

from frigate.app import FrigateApp
from frigate.camera import maintainer
from frigate.object_detection import base, util


class TestDetectionInput(unittest.TestCase):
    def setUp(self):
        self.models = [
            SimpleNamespace(width=3, height=2, scene="default", merged_labelmap={}),
            SimpleNamespace(width=4, height=4, scene="thermal"),
        ]
        self.create = self.enterContext(patch.object(util, "UntrackedSharedMemory"))

    def test_new_segment_fits_largest_model(self):
        self.assertIs(
            util.create_detection_input_shm("front", self.models),
            self.create.return_value,
        )
        self.create.assert_called_once_with(name="front", create=True, size=48)

    def test_startup_sizes_small_camera_for_both_models(self):
        config = Mock(models=self.models, cameras={"front": Mock()})
        config.model_for_camera.return_value = self.models[0]
        config.devices_for_model.return_value = []
        app = SimpleNamespace(config=config, detection_shms=[])
        with patch("frigate.app.UntrackedSharedMemory") as output:
            FrigateApp.start_detectors(app)
        self.create.assert_called_once_with(name="front", create=True, size=48)
        self.assertEqual(
            app.detection_shms, [self.create.return_value, output.return_value]
        )

    def test_runtime_add_sizes_input_even_if_output_already_exists(self):
        subject = maintainer.CameraMaintainer.__new__(maintainer.CameraMaintainer)
        subject.config = Mock(models=self.models)
        subject.config.model_for_camera.return_value = self.models[0]
        subject.camera_stop_events = {"front": Mock()}
        subject.metrics_manager = Mock()
        subject.camera_metrics, subject.ptz_metrics, subject.region_grids = {}, {}, {}
        subject.detection_queues = {"default": Mock()}
        subject.detected_frames_queue = Mock()
        subject.camera_processes = {}
        with (
            patch.object(maintainer, "CameraMetrics"),
            patch.object(maintainer, "PTZMetrics"),
            patch.object(maintainer, "get_camera_regions_grid"),
            patch.object(
                maintainer, "UntrackedSharedMemory", side_effect=FileExistsError
            ),
            patch.object(maintainer, "CameraTracker") as tracker,
        ):
            subject._CameraMaintainer__start_camera_processor(
                "front", Mock(), runtime=True
            )
        self.create.assert_called_once_with(name="front", create=True, size=48)
        self.create.return_value.close.assert_called_once()
        tracker.return_value.start.assert_called_once()

    def test_adequate_segment_stays_mapped(self):
        segment = Mock(size=60)
        self.create.side_effect = [FileExistsError(), segment]
        self.assertIs(util.create_detection_input_shm("front", self.models), segment)
        segment.unlink.assert_not_called()
        segment.close.assert_not_called()

    def test_undersized_segment_is_replaced(self):
        stale, replacement = Mock(size=18), Mock()
        self.create.side_effect = [FileExistsError(), stale, replacement]
        self.assertIs(
            util.create_detection_input_shm("front", self.models), replacement
        )
        self.assertEqual(stale.method_calls, [call.close(), call.unlink()])
        self.assertEqual(
            self.create.call_args_list,
            [
                call(name="front", create=True, size=48),
                call(name="front"),
                call(name="front", create=True, size=48),
            ],
        )

    def test_missing_or_short_input_is_skipped(self):
        manager = Mock()
        for buf in (None, bytearray(17)):
            with self.subTest(buf=buf):
                manager.write.return_value = buf
                self.assertIsNone(
                    base.map_input_frame(manager, "front", self.models[0])
                )


class TestDetectorTiming(unittest.TestCase):
    def setUp(self):
        self.stop = Mock()
        self.requests = Mock()
        self.requests.get.return_value = "front"
        self.model = SimpleNamespace(height=2, width=3)
        self.segment = bytearray(range(48))
        self.manager = Mock()
        self.manager.write.return_value = memoryview(self.segment)
        self.metric = SimpleNamespace(value=0.0)
        self.args = (
            "detector",
            self.requests,
            [],
            self.metric,
            SimpleNamespace(value=0),
            Mock(),
            SimpleNamespace(model=self.model),
            self.stop,
        )

    def test_idle_process_reports_zero(self):
        with patch.object(base.ObjectDetectProcess, "start_or_restart"):
            process = base.ObjectDetectProcess(
                "detector", self.requests, [], Mock(), Mock(), self.stop
            )
        self.assertEqual(process.avg_inference_speed.value, 0.0)

    def assert_model_input(self, tensor):
        self.assertEqual(tensor.shape, (1, 2, 3, 3))
        self.assertEqual(tensor.tobytes(), self.segment[:18])

    def test_sync_runner_maps_model_prefix_and_seeds_average(self):
        runner = base.DetectorRunner(*self.args)
        runner.outputs["front"] = {"np": np.zeros((20, 6))}
        self.stop.is_set.side_effect = [False, False, True]
        with (
            patch.object(runner, "pre_run_setup"),
            patch.object(base, "SharedMemoryFrameManager", return_value=self.manager),
            patch.object(base, "LocalObjectDetector") as detector,
            patch.object(base, "ObjectDetectorPublisher"),
            patch.object(base.time, "monotonic", side_effect=[0, 0.25, 1, 1.5]),
        ):
            detector.return_value.detect_raw.return_value = np.ones((20, 6))
            runner.run()
        self.assert_model_input(detector.return_value.detect_raw.call_args.args[0])
        self.assertAlmostEqual(self.metric.value, 0.275)

    def test_async_workers_map_model_prefix_and_seed_average(self):
        runner = base.AsyncDetectorRunner(*self.args)
        runner._detector = Mock()
        runner._frame_manager = self.manager
        runner._publisher = Mock()
        runner.outputs["front"] = {"np": np.zeros((20, 6))}
        runner._detector.async_receive_output.return_value = ("front", np.ones((20, 6)))
        self.stop.is_set.side_effect = [False, True, False, True]
        with patch.object(base.time, "perf_counter", side_effect=[1, 1.5]):
            runner._detect_worker()
            runner._result_worker()
        tensor, camera = runner._detector.async_send_input.call_args.args
        self.assert_model_input(tensor)
        self.assertEqual(camera, "front")
        self.assertEqual(self.metric.value, 0.5)
