"""Tests for the Axelera detector's threads, preprocessing and error paths."""

import json
import os
import queue
import tempfile
import threading
import unittest
from types import SimpleNamespace
from unittest.mock import MagicMock, patch

import numpy as np

from frigate.detectors.detector_config import ModelTypeEnum, PixelFormatEnum
from frigate.detectors.plugins import axelera as ax
from frigate.test.test_axelera_detector import (
    MANIFEST,
    _FakeContext,
    _FakeOnnx,
    _fused_row,
    _make_compiled_model,
    _make_engine,
)

FRAME = np.zeros((640, 640, 3), np.uint8)
RAW_HEADS = [np.zeros((1, 80, 80, 128), np.int8)]


class AxeleraTestCase(unittest.TestCase):
    def setUp(self) -> None:
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = tmp.name

    def engine(self, outputs=None):
        outputs = _fused_row(320, 320, 64, 64, 1.0, 0.9) if outputs is None else outputs
        engine = _make_engine(self.root, outputs)
        self.addCleanup(engine.stop)
        return engine


class TestPipeline(AxeleraTestCase):
    """Frames go through both worker threads and come back in order."""

    def test_results_come_back_in_submission_order(self):
        engine = self.engine()
        names = [f"cam{i}" for i in range(ax.BUFFER_SETS * 3)]

        for name in names:
            engine.submit(name, FRAME)

        results = [engine.collect() for _ in names]

        self.assertEqual([name for name, _ in results], names)
        for _, rows in results:
            self.assertAlmostEqual(float(rows[0][1]), 0.9, places=5)

    def test_a_failed_inference_still_returns_an_empty_result(self):
        engine = self.engine()
        engine._instance = MagicMock()
        engine._instance.run.side_effect = [RuntimeError("card error"), None]

        with self.assertLogs(ax.logger, "ERROR"):
            engine.submit("broken", FRAME)
            name, rows = engine.collect()

        self.assertEqual(name, "broken")
        self.assertFalse(rows.any())

        # the buffers went back to the pool, so the next frame works
        engine.submit("next", FRAME)
        name, rows = engine.collect()
        self.assertEqual(name, "next")
        self.assertTrue(rows.any())

    def test_a_failed_decode_still_returns_an_empty_result(self):
        engine = self.engine()

        with (
            patch.object(engine, "_decode", side_effect=ValueError("bad heads")),
            self.assertLogs(ax.logger, "ERROR"),
        ):
            engine.submit("broken", FRAME)
            name, rows = engine.collect()

        self.assertEqual(name, "broken")
        self.assertFalse(rows.any())
        self.assertEqual(engine._pool.qsize(), ax.BUFFER_SETS)

    def test_a_frame_without_a_free_buffer_returns_an_empty_result(self):
        engine = self.engine()
        engine._pool = MagicMock()
        engine._pool.get.side_effect = queue.Empty

        with self.assertLogs(ax.logger, "ERROR"):
            engine.submit("starved", FRAME)
            name, rows = engine.collect()

        self.assertEqual(name, "starved")
        self.assertFalse(rows.any())

    def test_a_full_result_queue_waits_instead_of_dropping(self):
        engine = self.engine()
        engine._result_q = queue.Queue(maxsize=1)
        engine._result_q.put(("first", None))

        with self.assertLogs(ax.logger, "WARNING"):
            worker = threading.Thread(target=engine._push_result, args=("second", None))
            worker.start()
            # one put attempt times out after 0.25 s and logs before retrying
            worker.join(timeout=0.5)
            self.assertTrue(worker.is_alive())
            self.assertEqual(engine.collect()[0], "first")
            worker.join(timeout=2)

        self.assertFalse(worker.is_alive())
        self.assertEqual(engine.collect()[0], "second")

    def test_stopping_ends_the_threads_and_survives_a_failed_release(self):
        engine = self.engine()
        engine.submit("cam", FRAME)
        engine.collect()
        engine._ctx = MagicMock()
        engine._ctx.release.side_effect = RuntimeError("already gone")

        engine.stop()

        self.assertFalse(engine._producer_thread.is_alive())
        self.assertFalse(engine._consumer_thread.is_alive())
        with self.assertLogs(ax.logger, "WARNING"):
            engine._push_result("late", None)


class TestPreprocess(AxeleraTestCase):
    """Frames are quantized into the content area of the padded input."""

    def _buffer(self, engine, frame):
        buf = np.zeros((1, 642, 656, 4), np.int8)
        engine._preprocess(frame, buf)
        return buf

    def test_bgr_frames_become_quantized_rgb_inside_the_padding(self):
        frame = np.empty((640, 640, 3), np.uint8)
        frame[:] = (0, 128, 255)

        buf = self._buffer(self.engine(), frame)

        self.assertEqual(buf[0, 1, 0].tolist(), [127, 0, -128, 127])
        self.assertEqual(buf[0, 640, 639].tolist(), [127, 0, -128, 127])
        # the compiler's padding keeps the zero point
        self.assertTrue((buf[0, 0] == ax.INPUT_Q_ZERO).all())
        self.assertTrue((buf[0, :, 640:] == ax.INPUT_Q_ZERO).all())

    def test_rgb_frames_keep_their_channel_order(self):
        engine = self.engine()
        engine._flip_channels = False
        frame = np.empty((640, 640, 3), np.uint8)
        frame[:] = (0, 128, 255)

        buf = self._buffer(engine, frame)

        self.assertEqual(buf[0, 1, 0].tolist(), [-128, 0, 127, 127])


class TestOverlappingBoxes(AxeleraTestCase):
    """NMS drops duplicates of a class but keeps other classes."""

    def _rows(self, second_class):
        out = np.zeros((1, 8400, 85), np.float32)
        out[0, 0, :5] = [320, 320, 64, 64, 1.0]
        out[0, 0, 5] = 0.9
        out[0, 1, :5] = [322, 320, 64, 64, 1.0]
        out[0, 1, 5 + second_class] = 0.8
        rows = self.engine([out])._decode(RAW_HEADS)
        return [int(row[0]) for row in rows if row[1] > 0]

    def test_a_duplicate_of_the_same_class_is_dropped(self):
        self.assertEqual(self._rows(second_class=0), [0])

    def test_an_overlapping_object_of_another_class_is_kept(self):
        self.assertEqual(self._rows(second_class=2), [0, 2])

    def test_nothing_in_gives_nothing_out(self):
        kept = ax._nms_per_class(np.zeros((0, 4)), np.zeros(0), np.zeros(0), 0.45)

        self.assertEqual(kept.size, 0)


class TestUnusableModels(AxeleraTestCase):
    """A model or card the plugin cannot use stops it with a clear error."""

    def _init(self, manifest=None, context=_FakeContext, onnx=_FakeOnnx):
        model_json = _make_compiled_model(self.root)

        if manifest is not None:
            path = os.path.join(os.path.dirname(model_json), "manifest.json")
            with open(path, "w") as f:
                f.write(manifest if isinstance(manifest, str) else json.dumps(manifest))

        return ax._AxeleraRuntimeInference(
            model_json=model_json,
            model_type=ModelTypeEnum.yolox,
            width=640,
            height=640,
            runtime_factory=context,
            onnx_factory=onnx,
        )

    def test_unusable_manifests_are_refused(self):
        without_dequant = {
            k: v for k, v in MANIFEST.items() if k != "dequantize_params"
        }
        cases = {
            "not json": ("{", "could not parse"),
            "missing key": (without_dequant, "missing required keys"),
            "input layout": (
                {**MANIFEST, "input_shapes": [[1, 642, 656, 3]]},
                "unsupported compiled input",
            ),
            "head counts": (
                {**MANIFEST, "dequantize_params": []},
                "output counts mismatch",
            ),
            "head shapes": (
                {**MANIFEST, "output_shapes": [[1, 40, 40, 128]]},
                "cannot map postprocess input",
            ),
        }

        for name, (manifest, message) in cases.items():
            with (
                self.subTest(name),
                tempfile.TemporaryDirectory() as self.root,
                self.assertRaisesRegex(ValueError, message),
            ):
                self._init(manifest)

    def test_the_content_is_centered_without_padding_details(self):
        engine = self._init({**MANIFEST, "n_padded_ch_inputs": []})

        self.assertEqual((engine._content_top, engine._content_left), (1, 8))

    def test_a_missing_manifest_or_postprocess_graph_is_named(self):
        model_dir = os.path.dirname(_make_compiled_model(self.root))
        os.unlink(os.path.join(model_dir, "postprocess_graph.onnx"))
        arguments = {
            "model_json": os.path.join(model_dir, "model.json"),
            "model_type": ModelTypeEnum.yolox,
            "width": 640,
            "height": 640,
            "runtime_factory": _FakeContext,
            "onnx_factory": _FakeOnnx,
        }

        with self.assertRaisesRegex(FileNotFoundError, "postprocess_graph.onnx"):
            ax._AxeleraRuntimeInference(**arguments)

        os.unlink(os.path.join(model_dir, "manifest.json"))
        with self.assertRaisesRegex(FileNotFoundError, "manifest not found"):
            ax._AxeleraRuntimeInference(**arguments)

    def test_a_graph_with_other_inputs_is_refused(self):
        onnx = MagicMock()
        onnx.InferenceSession.return_value.get_inputs.return_value = []

        with self.assertRaisesRegex(ValueError, "input count mismatch"):
            self._init(onnx=onnx)

    def test_no_card_is_a_clear_error(self):
        context = MagicMock()
        context.return_value.list_devices.return_value = []

        with self.assertRaisesRegex(RuntimeError, "no Metis device"):
            self._init(context=context)

    def test_a_missing_runtime_is_a_clear_error(self):
        with self.assertRaisesRegex(ImportError, "not available"):
            self._init(context=None)


class TestFirmwarePaths(AxeleraTestCase):
    def _point(self, env, installed=True):
        omega = os.path.join(self.root, "axelera", "omega")
        if installed:
            os.makedirs(omega)

        with (
            patch.object(ax, "user_site", return_value=self.root),
            patch.dict(os.environ, env, clear=True),
        ):
            ax._point_runtime_at_installed_firmware()
            return omega, dict(os.environ)

    def test_points_at_the_installed_firmware(self):
        omega, env = self._point({})

        self.assertEqual(env["AXELERA_DEVICE_DIR"], omega)
        self.assertTrue(env["AIPU_FIRMWARE_OMEGA"].startswith(omega))
        self.assertTrue(env["AIPU_RUNTIME_STAGE0_OMEGA"].startswith(omega))

    def test_leaves_a_configured_directory_alone(self):
        env = {"AXELERA_DEVICE_DIR": "/custom"}

        self.assertEqual(self._point(env)[1], env)

    def test_does_nothing_without_the_firmware(self):
        self.assertEqual(self._point({}, installed=False)[1], {})


class TestDetector(unittest.TestCase):
    """The detection API in front of the engine."""

    def _detector(self, model):
        with (
            patch.object(ax.AxeleraDetector, "activate_dependencies"),
            patch.object(ax, "_ensure_runtime_enumeration_tools"),
            patch.object(ax, "_point_runtime_at_installed_firmware"),
            patch.object(ax, "_resolve_model_json", return_value="/m/1/model.json"),
            patch.object(ax, "_AxeleraRuntimeInference") as engine,
        ):
            return ax.AxeleraDetector(SimpleNamespace(model=model)), engine

    def _model(self):
        return SimpleNamespace(
            path="/m.zip",
            width=704,
            height=576,
            model_type=ModelTypeEnum.yolonas,
            input_pixel_format=PixelFormatEnum.rgb,
        )

    def test_requires_a_model(self):
        with self.assertRaisesRegex(ValueError, "model block is required"):
            self._detector(None)

    def test_starts_the_engine_from_the_model_settings(self):
        _, engine = self._detector(self._model())

        engine.assert_called_once_with(
            model_json="/m/1/model.json",
            model_type=ModelTypeEnum.yolonas,
            width=704,
            height=576,
            pixel_format="rgb",
        )

    def test_frames_are_copied_out_of_shared_memory(self):
        detector, _ = self._detector(self._model())
        shared = np.ones((1, 576, 704, 3), np.uint8)

        detector.send_input("cam", shared)
        shared[:] = 0

        name, frame = detector._inference.submit.call_args.args
        self.assertEqual(name, "cam")
        self.assertEqual(frame.shape, (576, 704, 3))
        self.assertTrue((frame == 1).all())

    def test_unusable_frames_are_refused(self):
        detector, _ = self._detector(self._model())

        for frame in (None, np.zeros((2, 576, 704, 3), np.uint8)):
            with self.subTest(frame=frame is None), self.assertRaises(ValueError):
                detector.send_input("cam", frame)

        detector._inference.submit.assert_not_called()

    def test_results_and_shutdown_come_from_the_engine(self):
        detector, _ = self._detector(self._model())
        detector._inference.collect.return_value = ("cam", "rows")

        self.assertEqual(detector.receive_output(), ("cam", "rows"))
        detector.shutdown()
        detector._inference.stop.assert_called_once_with()
        self.assertEqual(detector.detect_raw(FRAME), 0)


if __name__ == "__main__":
    unittest.main()
