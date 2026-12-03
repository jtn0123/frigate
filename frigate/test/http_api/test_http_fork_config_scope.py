"""Camera and stream ownership for configuration reads."""

from copy import deepcopy

from frigate.test.http_api.base_http_test import AuthTestClient, BaseTestHttp


class TestConfigScope(BaseTestHttp):
    def setUp(self):
        super().setUp([])
        self.minimal_config["auth"] = {"roles": {"limited": ["front_door"]}}
        cameras = self.minimal_config["cameras"]
        cameras["back"] = deepcopy(cameras["front_door"])
        cameras["front_door"]["live"] = {"streams": {"Alternative": "side"}}
        self.streams = {"front_door", "back", "side", "unowned"}
        self.minimal_config["go2rtc"] = {
            "streams": {name: f"rtsp://example.test/{name}" for name in self.streams}
        }
        self.app = self.create_app(enforce_default_admin=True)

    def test_config_scope(self):
        with AuthTestClient(self.app) as client:
            for role, cameras, streams in (
                ("admin", {"front_door", "back"}, self.streams),
                ("viewer", {"front_door", "back"}, self.streams),
                ("limited", {"front_door"}, {"front_door", "side"}),
                ("removed", set(), set()),
            ):
                with self.subTest(role=role):
                    reply = client.get("/config", headers={"remote-role": role})
                    self.assertEqual(reply.status_code, 200)
                    self.assertEqual(set(reply.json()["cameras"]), cameras)
                    self.assertEqual(set(reply.json()["go2rtc"]["streams"]), streams)

    def test_compact_config_contains_only_presentation_fields(self):
        from fastapi.testclient import TestClient

        with TestClient(self.app) as client:
            self.assertEqual(client.get("/fork/app/config").status_code, 401)
            reply = client.get(
                "/fork/app/config",
                headers={"remote-user": "reader", "remote-role": "limited"},
            )
            self.assertEqual(reply.status_code, 200)
            payload = reply.json()
            self.assertEqual(set(payload["cameras"]), {"front_door"})
            self.assertEqual(payload["stream_names"], ["front_door", "side"])
            self.assertEqual(
                payload["cameras"]["front_door"],
                {
                    "friendly_name": None,
                    "enabled": True,
                    "detect": {"width": 1920, "height": 1080},
                    "ui": {"order": 0, "dashboard": True},
                    "live": {"streams": {"Alternative": "side"}},
                    "onvif_configured": False,
                },
            )
            self.assertEqual(
                set(payload),
                {
                    "cameras",
                    "stream_names",
                    "models",
                    "refresh_time",
                    "semantic_search_enabled",
                },
            )
            self.assertEqual(
                set(payload["models"][0]), {"all_attributes", "attributes_map"}
            )
            self.assertNotIn("rtsp://", reply.text)

    def test_generated_transcode_streams_are_scoped_by_role(self):
        cameras = self.minimal_config["cameras"]
        cameras["front_door"]["live"] = {
            "streams": {
                "480p": "front_door_transcode_480p",
                "Alternative": "side",
            },
            "transcode": {
                "enabled": True,
                "qualities": [{"height": 480, "bitrate": 500}],
            },
        }
        cameras["back"]["live"] = {
            "streams": {"Main": "back"},
            "transcode": {
                "enabled": True,
                "qualities": [{"height": 480, "bitrate": 500}],
            },
        }
        app = self.create_app(enforce_default_admin=True)

        with AuthTestClient(app) as client:
            for role, expected_compact, expected_full in (
                (
                    "admin",
                    self.streams | {"front_door_transcode_480p", "back_transcode_480p"},
                    self.streams,
                ),
                (
                    "viewer",
                    self.streams | {"front_door_transcode_480p", "back_transcode_480p"},
                    self.streams | {"front_door_transcode_480p", "back_transcode_480p"},
                ),
                (
                    "limited",
                    {"front_door", "side", "front_door_transcode_480p"},
                    {"front_door", "side", "front_door_transcode_480p"},
                ),
                ("removed", set(), set()),
            ):
                with self.subTest(role=role):
                    compact = client.get(
                        "/fork/app/config", headers={"remote-role": role}
                    )
                    full = client.get("/config", headers={"remote-role": role})
                    self.assertEqual(compact.status_code, 200)
                    self.assertEqual(full.status_code, 200)
                    self.assertEqual(
                        set(compact.json()["stream_names"]), expected_compact
                    )
                    self.assertEqual(
                        set(full.json()["go2rtc"]["streams"]), expected_full
                    )
                    if role == "limited":
                        first_stream = next(
                            iter(
                                compact.json()["cameras"]["front_door"]["live"][
                                    "streams"
                                ].values()
                            )
                        )
                        self.assertEqual(first_stream, "front_door_transcode_480p")
                        self.assertIn(first_stream, compact.json()["stream_names"])
                        self.assertNotIn(
                            "back_transcode_480p", compact.json()["stream_names"]
                        )
                        self.assertNotIn(
                            "back_transcode_480p", full.json()["go2rtc"]["streams"]
                        )
