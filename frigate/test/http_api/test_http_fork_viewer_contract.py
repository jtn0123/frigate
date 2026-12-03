"""Compare real HTTP replies to the Android consumer's golden responses.

Set REGENERATE_APP_CONTRACT=1 to update the files in the test environment.
The Android gate selection also triggers on docs/static/frigate-api.yaml.
"""

import asyncio
import datetime
import json
import os
from copy import deepcopy
from pathlib import Path
from unittest.mock import Mock, patch

from httpx import Response

from frigate.jobs.export import ExportJob
from frigate.models import Event, Export, Recordings, ReviewSegment, UserReviewStatus
from frigate.ptz.onvif import OnvifController
from frigate.review.types import SeverityEnum
from frigate.stats.util import stats_snapshot
from frigate.test.http_api.base_http_test import AuthTestClient, BaseTestHttp
from frigate.test.test_removed_camera_resolved_config import camera_metrics

GOLDENS = (
    Path(__file__).resolve().parents[3] / "fork/android/app/src/test/resources/contract"
)
CAMERA = "front_door"
START = 1700000000
WINDOW = f"after={START - 10}&before={START + 40}"


class TestViewerContract(BaseTestHttp):
    def setUp(self):
        super().setUp([ReviewSegment, UserReviewStatus, Event, Export, Recordings])
        self.minimal_config.update(
            ffmpeg={
                "hwaccel_args": [],
                "path": "/usr",
                "input_args": ["-rtsp_transport", "tcp"],
            },
            semantic_search={"enabled": True},
            auth={"refresh_time": 90},
            go2rtc={"streams": {"entrance": "rtsp://example.test/video"}},
        )
        camera = self.minimal_config["cameras"][CAMERA]
        camera.update(
            friendly_name="Front entrance",
            ui={"order": 7},
            live={"streams": {"Main": "entrance"}},
            onvif={"host": "example.test"},
        )
        camera["detect"]["enabled"] = False
        camera["ffmpeg"]["inputs"][0]["path"] = "rtsp://example.test/video"
        self.insert_mock_review_segment(
            "review-id",
            START,
            START + 20,
            data={
                "objects": ["person"],
                "detections": ["event-id"],
                "audio": ["speech"],
                "zones": ["porch"],
                "sub_labels": ["guest"],
                "metadata": {"shortSummary": "Arrival"},
            },
        )
        ReviewSegment.update(
            thumb_path="/media/frigate/clips/review/view.webp"
        ).execute()
        self.insert_mock_review_segment(
            "detection-id", START + 2, START + 5, severity=SeverityEnum.detection
        )
        UserReviewStatus.create(
            user_id="admin", review_segment="review-id", has_been_reviewed=True
        )
        self.insert_mock_event("event-id", START, START + 20)
        Event.update(
            label="person",
            sub_label="guest",
            data={
                "description": "Guest at door",
                "attributes": [{"label": "face"}],
                "recognized_license_plate": "SAMPLE",
            },
        ).execute()
        self.insert_mock_recording("segment-a", START, START + 10, motion=2)
        self.insert_mock_recording("segment-b", START + 15, START + 25, motion=5)
        Export.create(
            id="export-id",
            camera=CAMERA,
            name="Entrance",
            date=START,
            video_path="/tmp/contract/export.mp4",
            thumb_path="/tmp/contract/export.jpg",
            in_progress=True,
        )

    def _golden(self, name: str, reply: Response, status: int = 200):
        self.assertEqual(reply.status_code, status, f"{name}: {reply.text}")
        if name == "version":
            self.assertTrue(reply.headers["content-type"].startswith("text/plain"))
            value = reply.text
        else:
            value = reply.json()
        if name == "config":
            # The detector builds these two arrays from sets.
            for model in value["models"]:
                model["all_attributes"].sort()
                model["non_logo_attributes"].sort()
        path = GOLDENS / (name + (".txt" if name == "version" else ".json"))
        if os.getenv("REGENERATE_APP_CONTRACT") == "1":
            path.write_text(
                value
                if name == "version"
                else json.dumps(value, indent=2, sort_keys=True) + "\n"
            )
        else:
            expected = path.read_text()
            self.assertEqual(
                value, expected if name == "version" else json.loads(expected), name
            )

    def _stats_snapshot(self, config):
        metrics = camera_metrics()
        metrics.process_fps.value = 4
        metrics.detection_fps.value = 3
        metrics.skipped_fps.value = 1
        detector = Mock(detect_process=None)
        detector.detector_config.type = "cpu"
        detector.avg_inference_speed.value = 0.09143
        detector.detection_start.value = 0
        hardware = Mock()
        readings = {
            "cpu_usages": {"frigate.full_system": {"cpu": "12.3", "mem": "4.5"}},
            "gpu_usages": {"gpu": {"gpu": "2%", "mem": "3%"}},
        }
        hardware.update_stats.side_effect = lambda snapshot: snapshot.update(readings)
        with (
            patch("frigate.stats.util.VERSION", "0.10.1"),
            patch("frigate.stats.util.time.time", return_value=START),
            patch("frigate.stats.util.get_hardware_temperatures", return_value=[]),
            patch("frigate.stats.util.shutil.disk_usage", side_effect=OSError),
            patch(
                "frigate.stats.util.calculate_shm_requirements",
                return_value=self.test_stats["service"]["storage"]["/dev/shm"],
            ),
        ):
            return stats_snapshot(
                config,
                {
                    "camera_metrics": {CAMERA: metrics},
                    "detectors": {"cpu1": detector},
                    "started": START - 101113,
                    "latest_frigate_version": "0.11",
                    "processes": {},
                },
                hardware,
            )

    def test_limited_android_session_keeps_config_and_stats_fields(self):
        self.minimal_config["auth"]["roles"] = {"limited": [CAMERA]}
        stats = Mock()
        app = self.create_app(stats=stats)
        snapshot = self._stats_snapshot(app.frigate_config)
        stats.get_latest_stats.return_value = snapshot
        headers = {"remote-role": "limited", "remote-user": "reader"}
        with AuthTestClient(app) as client:
            compact = client.get("/fork/app/config", headers=headers).json()
            full = client.get("/config", headers=headers).json()
            stats_reply = client.get("/stats", headers=headers).json()

        self.assertEqual(set(full["cameras"]), {CAMERA})
        self.assertEqual(set(compact["cameras"]), {CAMERA})
        camera = full["cameras"][CAMERA]
        small = compact["cameras"][CAMERA]
        for field in ("friendly_name", "enabled"):
            self.assertEqual(small[field], camera[field])
        for section, fields in (
            ("ui", ("order", "dashboard")),
            ("detect", ("width", "height")),
            ("live", ("streams",)),
        ):
            for field in fields:
                self.assertEqual(small[section][field], camera[section][field])
        self.assertEqual(small["onvif_configured"], bool(camera["onvif"]["host"]))
        self.assertEqual(compact["refresh_time"], full["auth"]["refresh_time"])
        self.assertEqual(
            compact["semantic_search_enabled"], full["semantic_search"]["enabled"]
        )
        self.assertEqual(set(compact["stream_names"]), set(full["go2rtc"]["streams"]))
        for small_model, model in zip(compact["models"], full["models"], strict=True):
            self.assertEqual(
                set(small_model["all_attributes"]), set(model["all_attributes"])
            )
            self.assertEqual(small_model["attributes_map"], model["attributes_map"])
        for field in ("cameras", "detectors", "gpu_usages", "service"):
            self.assertEqual(stats_reply[field], snapshot[field])
        self.assertEqual(
            stats_reply["cpu_usages"]["frigate.full_system"],
            {"cpu": "12.3", "mem": "4.5"},
        )

    def test_review_request_windows(self):
        now = START + 3600
        cutoff = now - 86400
        for name, start, end, severity in (
            ("future", now, now + 20, SeverityEnum.alert),
            ("new-detection", START + 10, START + 20, SeverityEnum.detection),
            ("overlap", cutoff - 10, cutoff + 5, SeverityEnum.detection),
            ("expired", cutoff - 20, cutoff, SeverityEnum.detection),
            ("yesterday", START - 86400, START - 86380, SeverityEnum.alert),
            (
                "last-week",
                START - 7 * 86400,
                START - 7 * 86400 + 20,
                SeverityEnum.alert,
            ),
        ):
            self.insert_mock_review_segment(name, start, end, severity)

        expected = {
            "rolling": ["review-id", "new-detection", "detection-id"],
            "cursor": ["detection-id", "overlap"],
            "after": [
                "review-id",
                "yesterday",
                "last-week",
                "new-detection",
                "detection-id",
                "overlap",
                "expired",
            ],
            "calendar": ["yesterday", "overlap", "expired"],
            "timeline": ["review-id", "new-detection", "detection-id"],
        }
        # The largest limit the day pager can ask for must stay within the cap.
        expected["largest"] = expected["after"]
        paths = json.loads((GOLDENS / "requests.json").read_text())["reviews"]
        self.assertEqual(paths.keys(), expected.keys())
        with (
            AuthTestClient(self.create_app()) as client,
            patch("frigate.api.review.datetime", wraps=datetime) as clock,
        ):
            clock.datetime.now.return_value = datetime.datetime.fromtimestamp(
                now, datetime.UTC
            )
            for name, ids in expected.items():
                with self.subTest(name=name):
                    # nginx strips the public /api prefix before FastAPI.
                    reply = client.get(paths[name].removeprefix("/api"))
                    self.assertEqual(reply.status_code, 200)
                    self.assertEqual([row["id"] for row in reply.json()], ids)
                    self._golden("reviews_" + name, reply)

    def test_export_page_request(self):
        """The app's next-page request returns the exports after its last row."""
        for export_id, date in (
            ("newer", START + 60),
            ("export-z", START),
            ("export-a", START),
            ("earlier", START - 60),
        ):
            Export.create(
                id=export_id,
                camera=CAMERA,
                name=export_id,
                date=date,
                video_path=f"/tmp/contract/{export_id}.mp4",
                thumb_path=f"/tmp/contract/{export_id}.jpg",
                in_progress=False,
            )
        paths = json.loads((GOLDENS / "requests.json").read_text())["exports"]
        self.assertEqual(paths.keys(), {"saved", "older", "single"})
        with AuthTestClient(self.create_app()) as client:
            # The app's last row was export-id, so its tie export-a comes next.
            reply = client.get(paths["older"].removeprefix("/api"))
        self.assertEqual(reply.status_code, 200)
        self.assertEqual([row["id"] for row in reply.json()], ["export-a", "earlier"])

    def test_live_stream_auth_requests(self):
        cameras = self.minimal_config["cameras"]
        cameras["garage"] = deepcopy(cameras[CAMERA])
        cameras["garage"]["live"]["streams"] = {"Main": "garage_main"}
        self.minimal_config["go2rtc"]["streams"]["garage_main"] = (
            "rtsp://example.test/garage"
        )
        for camera in cameras.values():
            camera["live"]["transcode"] = {"enabled": True}
        self.minimal_config["auth"].update(enabled=False, roles={"limited": [CAMERA]})
        self.minimal_config["proxy"] = {"header_map": {"role": "x-viewer-role"}}

        front = {CAMERA, "entrance", "front_door_transcode_480p"}
        garage = {"garage", "garage_main", "garage_transcode_480p"}
        paths = json.loads((GOLDENS / "requests.json").read_text())["streams"]
        self.assertEqual(paths.keys(), front | garage | {"unknown"})
        listing = Mock(ok=True)
        listing.json.return_value = {
            "front_door_transcode_480p": {},
            "garage_transcode_480p": {},
        }
        with (
            AuthTestClient(self.create_app()) as client,
            patch("frigate.api.auth.requests.get", return_value=listing),
        ):
            for role, admitted in (("viewer", front | garage), ("limited", front)):
                for stream, path in paths.items():
                    with self.subTest(role=role, stream=stream):
                        reply = client.get(
                            "/auth",
                            headers={"x-original-url": path, "x-viewer-role": role},
                        )
                        self.assertEqual(
                            reply.status_code, 202 if stream in admitted else 403
                        )
                        if stream in admitted:
                            self.assertEqual(reply.headers["remote-role"], role)

    def test_viewer_replies(self):
        stats = Mock()
        app = self.create_app(stats=stats)
        stats.get_latest_stats.return_value = self._stats_snapshot(app.frigate_config)
        app.embeddings = Mock()
        app.embeddings.search_description.return_value = [("event-id", 0.25)]
        app.embeddings.desc_stats.normalize.side_effect = lambda distances, save: (
            distances
        )
        app.embeddings.search_thumbnail.return_value = []
        app.embeddings.thumb_stats.normalize.return_value = []
        job = ExportJob(
            id="export-id",
            camera=CAMERA,
            name="Entrance",
            status="failed",
            error_message="No frames",
            request_start_time=START,
            request_end_time=START + 20,
        )
        with (
            AuthTestClient(app) as client,
            patch("frigate.api.app.VERSION", "0.17.0-contract"),
            patch("frigate.api.export.get_export_job", return_value=job),
            patch("frigate.api.export.start_export_job"),
            patch("frigate.api.export._generate_export_id", return_value="export-id"),
        ):
            # Retain the real controller's response builder, without connecting hardware.
            onvif = OnvifController.__new__(OnvifController)
            onvif.config = app.frigate_config
            onvif.loop = client.portal.call(asyncio.get_running_loop)
            onvif.cams = {
                CAMERA: {
                    "init": True,
                    "features": ["pt", "zoom"],
                    "presets": ["Home"],
                    "profiles": [],
                }
            }
            app.onvif = onvif
            exports = json.loads((GOLDENS / "requests.json").read_text())["exports"]
            for name, path in {
                "reviews": f"/review?{WINDOW}&severity=alert",
                "review": "/review/review-id",
                "review_for_object": "/review/event/event-id",
                "review_summary": "/review/summary?timezone=UTC",
                "motion": f"/review/activity/motion?{WINDOW}&scale=5",
                "event": "/events/event-id",
                "search": "/events/search?query=guest&search_type=thumbnail,description",
                "exports": exports["saved"].removeprefix("/api"),
                "export": exports["single"].removeprefix("/api"),
                "job": "/jobs/export/export-id",
                "recordings": f"/{CAMERA}/recordings?{WINDOW}",
                "coverage": f"/{CAMERA}/recordings/coverage?{WINDOW}&timelines=true",
                "recorded_days": f"/{CAMERA}/recordings/summary?timezone=UTC",
                "ptz": f"/{CAMERA}/ptz/info",
                "profile": "/profile",
                "labels": "/labels",
                "stats": "/stats",
                "version": "/version",
                "viewer_config": "/fork/app/config",
                "config": "/config",
            }.items():
                self._golden(name, client.get(path))
            self._golden(
                "start_export",
                client.post(
                    f"/export/{CAMERA}/start/{START}/end/{START + 20}",
                    json={"source": "recordings", "name": "Entrance"},
                ),
                202,
            )
            self._golden(
                "mark_reviewed",
                client.post(
                    "/reviews/viewed", json={"ids": ["review-id"], "reviewed": True}
                ),
            )
            Export.update(in_progress=False).execute()
            self._golden(
                "delete_export",
                client.post("/exports/delete", json={"ids": ["export-id"]}),
            )
