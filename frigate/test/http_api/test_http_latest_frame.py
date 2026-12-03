import os
import shutil
import tempfile
from unittest.mock import MagicMock, patch

import cv2
import numpy as np

from frigate.output.preview import PREVIEW_FRAME_TYPE
from frigate.test.http_api.base_http_test import AuthTestClient, BaseTestHttp


class TestHttpLatestFrame(BaseTestHttp):
    def setUp(self):
        super().setUp([])
        self.app = super().create_app()
        self.app.detected_frames_processor = MagicMock()

        # a directory of its own so test groups running in parallel can't
        # delete each other's preview frames
        self.preview_dir = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, self.preview_dir, ignore_errors=True)
        cache_dir_patch = patch(
            "frigate.output.preview.PREVIEW_CACHE_DIR", self.preview_dir
        )
        cache_dir_patch.start()
        self.addCleanup(cache_dir_patch.stop)

    def test_latest_frame_fallback_to_preview(self):
        camera = "front_door"
        # 1. Mock frame processor to return None (simulating offline/missing frame)
        self.app.detected_frames_processor.get_current_frame.return_value = None
        # Return a timestamp that is after our dummy preview frame
        self.app.detected_frames_processor.get_current_frame_time.return_value = (
            1234567891.0
        )

        # 2. Create a dummy preview file
        dummy_frame = np.zeros((180, 320, 3), np.uint8)
        cv2.putText(
            dummy_frame,
            "PREVIEW",
            (50, 50),
            cv2.FONT_HERSHEY_SIMPLEX,
            1,
            (255, 255, 255),
            2,
        )
        preview_path = os.path.join(
            self.preview_dir, f"preview_{camera}-1234567890.0.{PREVIEW_FRAME_TYPE}"
        )
        cv2.imwrite(preview_path, dummy_frame)

        with AuthTestClient(self.app) as client:
            response = client.get(f"/{camera}/latest.webp")
            assert response.status_code == 200
            assert response.headers.get("X-Frigate-Offline") == "true"
            assert "X-Frigate-Placeholder" not in response.headers
            # Verify we got an image (webp)
            assert response.headers.get("content-type") == "image/webp"

    def test_latest_frame_no_fallback_when_live(self):
        camera = "front_door"
        # 1. Mock frame processor to return a live frame
        dummy_frame = np.zeros((180, 320, 3), np.uint8)
        self.app.detected_frames_processor.get_current_frame.return_value = dummy_frame
        self.app.detected_frames_processor.get_current_frame_time.return_value = (
            2000000000.0  # Way in the future
        )

        with AuthTestClient(self.app) as client:
            response = client.get(f"/{camera}/latest.webp")
            assert response.status_code == 200
            assert "X-Frigate-Offline" not in response.headers
            assert "X-Frigate-Placeholder" not in response.headers

    def test_latest_frame_stale_falls_back_to_preview(self):
        camera = "front_door"
        # 1. Mock frame processor to return a stale frame
        dummy_frame = np.zeros((180, 320, 3), np.uint8)
        self.app.detected_frames_processor.get_current_frame.return_value = dummy_frame
        # Return a timestamp that is after our dummy preview frame, but way in the past
        self.app.detected_frames_processor.get_current_frame_time.return_value = 1000.0

        # 2. Create a dummy preview file
        preview_path = os.path.join(
            self.preview_dir, f"preview_{camera}-999.0.{PREVIEW_FRAME_TYPE}"
        )
        cv2.imwrite(preview_path, dummy_frame)

        with AuthTestClient(self.app) as client:
            response = client.get(f"/{camera}/latest.webp")
            assert response.status_code == 200
            assert response.headers.get("X-Frigate-Offline") == "true"

    def test_latest_frame_marks_the_camera_error_image(self):
        self.app.detected_frames_processor.get_current_frame_time.return_value = 1000.0
        self.app.camera_error_image = np.zeros((20, 40, 3), np.uint8)
        stale_frame = np.full((30, 60, 3), 255, np.uint8)

        with AuthTestClient(self.app) as client:
            for frame in (None, stale_frame):
                with self.subTest(missing=frame is None):
                    self.app.detected_frames_processor.get_current_frame.return_value = frame
                    response = client.get("/front_door/latest.jpg")

                    assert response.status_code == 200
                    assert response.headers["X-Frigate-Placeholder"] == "true"
                    assert "X-Frigate-Offline" not in response.headers
                    image = cv2.imdecode(
                        np.frombuffer(response.content, np.uint8), cv2.IMREAD_COLOR
                    )
                    # JPEG is lossy, so allow a small difference; the stale frame is
                    # white and the error image black, so a wrong image still fails.
                    np.testing.assert_allclose(
                        image, self.app.camera_error_image, atol=2
                    )

    def test_latest_frame_without_error_image_reports_no_valid_frame(self):
        self.app.detected_frames_processor.get_current_frame.return_value = None
        self.app.detected_frames_processor.get_current_frame_time.return_value = 1000.0
        self.app.camera_error_image = None

        # no live frame, no preview frame and no camera-error.jpg on disk
        with patch("frigate.api.media.glob.glob", return_value=[]):
            with AuthTestClient(self.app) as client:
                response = client.get("/front_door/latest.webp")

        assert response.status_code == 500
        assert response.json()["message"] == "Unable to get valid frame"

    def test_openapi_declares_offline_and_placeholder_headers(self):
        op = self.app.openapi()["paths"]["/{camera_name}/latest.{extension}"]["get"]
        headers = op["responses"]["200"]["headers"]
        assert set(headers) >= {"X-Frigate-Offline", "X-Frigate-Placeholder"}
        for name in ("X-Frigate-Offline", "X-Frigate-Placeholder"):
            assert headers[name]["schema"] == {"type": "string", "enum": ["true"]}

    def test_openapi_declares_recordings_coverage_response_model(self):
        schema = self.app.openapi()["paths"]["/{camera_name}/recordings/coverage"][
            "get"
        ]["responses"]["200"]["content"]["application/json"]["schema"]
        assert schema == {"$ref": "#/components/schemas/RecordingCoverageResponse"}
