"""Camera access on review queries and updates."""

from time import time

from frigate.api.auth import get_allowed_cameras_for_filter
from frigate.models import Event, Recordings, ReviewSegment, UserReviewStatus
from frigate.test.http_api.base_http_test import AuthTestClient, BaseTestHttp

_LIMITED = {"remote-user": "limited", "remote-role": "limited_user"}


class TestReviewsViewedCameraAccess(BaseTestHttp):
    def setUp(self):
        super().setUp([Event, Recordings, ReviewSegment, UserReviewStatus])
        self.minimal_config["auth"] = {"roles": {"limited_user": ["front_door"]}}
        self.minimal_config["cameras"]["back_door"] = {
            "ffmpeg": {
                "inputs": [{"path": "rtsp://10.0.0.2:554/video", "roles": ["detect"]}]
            },
            "detect": {"height": 1080, "width": 1920, "fps": 5},
        }
        self.app = super().create_app()
        super().insert_mock_review_segment("own1", camera="front_door")
        super().insert_mock_review_segment("foreign", camera="back_door")
        super().insert_mock_review_segment("own2", camera="front_door")

    def tearDown(self):
        self.app.dependency_overrides.clear()
        super().tearDown()

    def test_client_review_windows_for_a_limited_user(self):
        del self.app.dependency_overrides[get_allowed_cameras_for_filter]
        now = int(time())
        day = 86400
        old = now - 3 * day
        for row_id, start, camera in [
            ("own1", now - 300, "front_door"),
            ("own2", old, "front_door"),
            ("foreign", old, "back_door"),
        ]:
            ReviewSegment.update(
                start_time=start,
                end_time=start + 20,
                camera=camera,
                data={"objects": ["person"], "zones": ["porch"]},
            ).where(ReviewSegment.id == row_id).execute()
        UserReviewStatus.create(
            user_id="limited", review_segment_id="own2", has_been_reviewed=True
        )
        cameras = {"cameras": "front_door,back_door"}
        alert = {"severity": "alert", "limit": 10}
        window = {"after": old + 10, "before": old + 30}
        cases = [
            ("Android initial day and clock probe", {"limit": 1}, ["own1"]),
            ("Web live alerts", {**cameras, **alert, "reviewed": 0}, ["own1"]),
            ("Android detection refill", {"severity": "detection", "limit": 10}, []),
            ("Android recent refresh", {"after": now - day, "limit": 10}, ["own1"]),
            (
                "Android alert poll",
                {**cameras, **alert, "after": old, "labels": "person"},
                ["own1", "own2"],
            ),
            (
                "Android reviewed items",
                {**cameras, **alert, "after": old, "reviewed": 1},
                ["own2"],
            ),
            ("Web Spotlights", {**cameras, "after": old}, ["own1", "own2"]),
            ("Web mark all", {"after": 1, "reviewed": 0, "limit": 500}, ["own1"]),
            ("Historical before-only cursor", {**alert, "before": old + 1}, ["own2"]),
            ("Explicit before zero", {"before": 0}, []),
            ("Android selected day", {**window, "limit": 10}, ["own2"]),
            (
                "Android rolling day cursor",
                {**alert, "after": now - day, "before": now - 100},
                ["own1"],
            ),
            ("Android selected day cursor", {**window, **alert}, ["own2"]),
            ("Web and Android timeline overlap", {**window, **cameras}, ["own2"]),
            (
                "Android search page",
                {**window, **cameras, "labels": "person", "limit": 100},
                ["own2"],
            ),
            (
                "Web Review filters",
                {**window, **cameras, "labels": "person", "zones": "porch"},
                ["own2"],
            ),
            (
                "Android search from epoch",
                {"after": 0, "before": old + 1, **cameras, "limit": 100},
                ["own2"],
            ),
        ]
        with AuthTestClient(self.app) as client:
            for name, params, expected in cases:
                with self.subTest(name=name):
                    response = client.get("/review", headers=_LIMITED, params=params)
                    self.assertEqual(response.status_code, 200)
                    self.assertEqual([row["id"] for row in response.json()], expected)

    def test_one_inaccessible_id_marks_nothing(self):
        with AuthTestClient(self.app) as client:
            resp = client.post(
                "/reviews/viewed",
                headers=_LIMITED,
                json={"ids": ["own1", "foreign", "own2"], "reviewed": True},
            )

        self.assertEqual(resp.status_code, 403)
        self.assertEqual(UserReviewStatus.select().count(), 0)

    def test_accessible_ids_are_all_marked(self):
        with AuthTestClient(self.app) as client:
            resp = client.post(
                "/reviews/viewed",
                headers=_LIMITED,
                json={"ids": ["own1", "own2"], "reviewed": True},
            )

        self.assertEqual(resp.status_code, 200)
        marked = {
            status.review_segment_id
            for status in UserReviewStatus.select().where(
                UserReviewStatus.user_id == "limited",
                UserReviewStatus.has_been_reviewed == True,  # noqa: E712
            )
        }
        self.assertEqual(marked, {"own1", "own2"})

    def test_manual_generation_requires_admin_even_for_own_camera(self):
        with AuthTestClient(self.app) as client:
            response = client.put(
                "/review/own1/regenerate_description", headers=_LIMITED
            )
        self.assertEqual(response.status_code, 403)
