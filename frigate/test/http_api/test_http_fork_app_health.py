"""HTTP API tests for GET /fork/app/health (I191)."""

import asyncio
import time
from types import SimpleNamespace
from typing import Any
from unittest.mock import Mock, patch

from fastapi.testclient import TestClient
from peewee import fn

from frigate.api.auth import get_allowed_cameras_for_filter
from frigate.api.defs.response.fork_app_health_response import AppHealthResponse
from frigate.api.fork_app_health import app_health
from frigate.const import RECORD_DIR
from frigate.fork.app_health import AppHealthCache, SlowReaderCache
from frigate.fork.go2rtc_state import Go2rtcStateReader
from frigate.fork.updates import CHECK_INTERVAL_SECONDS, ForkUpdateChecker
from frigate.models import Event, Notice, NoticeStats, Recordings, ReviewSegment
from frigate.notices.registry import NoticeRegistry
from frigate.test.http_api.base_http_test import AuthTestClient, BaseTestHttp

VIEWER = {"remote-user": "viewer", "remote-role": "viewer"}
LIMITED = {"remote-user": "reader", "remote-role": "limited"}


def _make_stats(now: float) -> dict[str, Any]:
    return {
        "cameras": {
            "front_door": {
                "camera_fps": 5.0,
                "process_fps": 5.0,
                "skipped_fps": 0.0,
                "skipped_pct": 0.0,
                "dropped_fps": 0.0,
                "dropped_pct": 0.0,
                "detection_fps": 1.0,
                "detection_enabled": True,
                "audio_dBFS": -45.0,
                "hwaccel_fallback": False,
                "outage_since": None,
                "outages_24h": 0,
                "restarts_24h": 0,
                "connection_quality": "excellent",
                "expected_fps": 5,
                "reconnects_last_hour": 0,
                "stalls_last_hour": 0,
                "ffmpeg_cpu": "1.0",
                "capture_cpu": "0.5",
                "detect_cpu": "0.5",
            },
            "garage": {
                "camera_fps": 0.0,
                "process_fps": 0.0,
                "skipped_fps": 0.0,
                "skipped_pct": 0.0,
                "dropped_fps": 0.0,
                "dropped_pct": 0.0,
                "detection_fps": 0.0,
                "detection_enabled": True,
                "audio_dBFS": 0.0,
                "hwaccel_fallback": False,
                "outage_since": now - 180,
                "outages_24h": 1,
                "restarts_24h": 2,
                "connection_quality": "unusable",
                "expected_fps": 5,
                "reconnects_last_hour": 2,
                "stalls_last_hour": 0,
                "ffmpeg_cpu": "0.0",
                "capture_cpu": "0.1",
                "detect_cpu": "0.1",
            },
        },
        "detectors": {
            "cpu": {
                "inference_speed": 15.0,
                "detection_start": 0.0,
                "pid": 110,
                "cpu": "12.5",
                "mem": "1.1",
            }
        },
        "gpu_usages": {},
        "cpu_usages": {
            "frigate.full_system": {"cpu": "14.2", "mem": "32.8"},
            "125": {"cpu": "3.0", "mem": "0.4"},
        },
        "processes": {
            "go2rtc": {"pid": 125, "cpu": "3.0", "mem": "0.4"},
        },
        "service": {
            "uptime": 7200,
            "version": "0.18.4-1234567",
            "last_updated": now - 4,
            "retention_unmet": False,
            "storage": {
                RECORD_DIR: {
                    "total": 1_000_000.0,
                    "used": 400_000.0,
                    "free": 600_000.0,
                    "mount_type": "ext4",
                },
                "/dev/shm": {
                    "total": 512.0,
                    "used": 120.0,
                    "free": 392.0,
                    "min_shm": 208,
                },
            },
        },
    }


GO2RTC_PAYLOAD: dict[str, Any] = {
    "front_door": {
        "producers": [
            {
                "url": "rtsp://user:secret@10.0.0.10:554/stream",
                "medias": ["video, recvonly, H264 High 4.1"],
                "bytes_recv": 2048,
            }
        ],
        "consumers": [],
    },
    "garage": {
        "producers": [{"url": "rtsp://user:secret@10.0.0.11:554/stream"}],
        "consumers": [],
    },
}


class TestHttpForkAppHealth(BaseTestHttp):
    def setUp(self):
        super().setUp([Event, Recordings, ReviewSegment, Notice, NoticeStats])
        self.now = time.time()
        self.minimal_config["auth"] = {"roles": {"limited": ["front_door"]}}
        self.minimal_config["go2rtc"] = {
            "streams": {
                "front_door": ["rtsp://user:secret@10.0.0.10:554/stream"],
                "garage": ["rtsp://user:secret@10.0.0.11:554/stream"],
            }
        }
        self.minimal_config["cameras"]["front_door"]["ffmpeg"]["inputs"][0]["roles"] = [
            "detect",
            "record",
            "audio",
        ]
        self.minimal_config["cameras"]["front_door"]["record"] = {
            "enabled": True,
            "continuous": {"days": 7},
            "alerts": {"retain": {"days": 7}},
            "detections": {"retain": {"days": 7}},
        }
        self.minimal_config["cameras"]["front_door"]["audio"] = {"enabled": True}
        self.minimal_config["cameras"]["garage"] = {
            "ffmpeg": {
                "inputs": [
                    {"path": "rtsp://127.0.0.1:8554/garage", "roles": ["detect"]}
                ]
            },
            "detect": {"height": 1080, "width": 1920, "fps": 5},
        }
        self.minimal_config["cameras"]["porch"] = {
            "enabled": False,
            "ffmpeg": {
                "inputs": [{"path": "rtsp://10.0.0.12:554/stream", "roles": ["detect"]}]
            },
            "detect": {"height": 1080, "width": 1920, "fps": 5},
        }

        self.registry = NoticeRegistry()
        self.stats_mock = Mock(side_effect=lambda: _make_stats(self.now))
        self.camera_history_mock = Mock(
            return_value={
                "cameras": {
                    "front_door": {
                        "uptime": 99.8,
                        "samples": 200,
                        "states": ["ok"] * 24,
                    },
                    "garage": {
                        "uptime": 91.0,
                        "samples": 200,
                        "states": ["ok"] * 23 + ["offline"],
                    },
                }
            }
        )
        self.recording_health_mock = Mock(
            return_value={
                "front_door": {
                    "status": "ok",
                    "coverage_percent": 100.0,
                    "missing_seconds": 0.0,
                    "longest_gap_seconds": 0.0,
                    "gap_count": 0,
                }
            }
        )
        self.usages_mock = Mock(
            return_value={
                "front_door": {"usage": 20_000.0, "bandwidth": 500.0},
                "garage": {"usage": 10_000.0, "bandwidth": 500.0},
            }
        )

        self.app = self.create_app(
            notice_registry=self.registry, enforce_default_admin=True
        )
        self.insert_mock_recording("rec-oldest", self.now - 86400, self.now - 86390)
        self.registry.raise_notice("failed_login", scope="admin", params={})

        self._attach_mocks(self.app)
        self.app.dependency_overrides[get_allowed_cameras_for_filter] = lambda: [
            "front_door"
        ]

        self.checker_mock = SimpleNamespace(
            cached_state=Mock(
                return_value={
                    "status": "available",
                    "latest_tag": "fork/0.18.5-20261215.1",
                    "newer_count": 2,
                }
            )
        )
        history_samples = [
            {
                "service": {"last_updated": self.now - (4 - i) * 900},
                "detectors": {"cpu": {"inference_speed": 14.0}},
            }
            for i in range(5)
        ]
        self.read_history_mock = Mock(return_value=(history_samples, 900))
        patch_updates = patch(
            "frigate.api.fork_app_health.get_checker", return_value=self.checker_mock
        )
        patch_history = patch(
            "frigate.api.fork_app_health.read_history",
            side_effect=self.read_history_mock,
        )
        patch_updates.start()
        patch_history.start()
        self.addCleanup(patch_updates.stop)
        self.addCleanup(patch_history.stop)

    def _attach_mocks(self, app):
        app.stats_emitter = SimpleNamespace(
            get_latest_stats=self.stats_mock,
            camera_history=SimpleNamespace(read=self.camera_history_mock),
            recording_health=SimpleNamespace(read=self.recording_health_mock),
        )
        app.storage_maintainer = SimpleNamespace(
            calculate_camera_usages=self.usages_mock
        )
        app.state.fork_go2rtc_state = Go2rtcStateReader(fetch=lambda: GO2RTC_PAYLOAD)
        app.state.fork_camera_ping = {
            "front_door": {
                "reachable": True,
                "ms": 4.2,
                "loss": 0.0,
                "method": "icmp",
                "checked": self.now,
            },
            "garage": {
                "reachable": False,
                "ms": None,
                "loss": 1.0,
                "method": "icmp",
                "checked": self.now,
            },
        }
        self.cache_clock = [100.0]
        app.state.fork_app_health_cache = AppHealthCache(
            clock=lambda: self.cache_clock[0]
        )
        self.slow_cache_clock = [100.0]
        app.state.fork_app_health_slow_cache = SlowReaderCache(
            clock=lambda: self.slow_cache_clock[0]
        )

    def test_anonymous_requires_authentication(self):
        with TestClient(self.app) as client:
            response = client.get("/fork/app/health")
        self.assertEqual(response.status_code, 401)

    def test_viewer_with_real_auth_middleware_gets_200(self):
        # Exercises the real require_admin_by_default middleware and real auth
        # dependencies without overrides; fails with 403 if /fork/app/health is
        # missing from EXEMPT_PATHS in frigate/api/auth.py.
        self.app.dependency_overrides.clear()

        with TestClient(self.app) as client:
            anon = client.get("/fork/app/health")
            self.assertEqual(anon.status_code, 401)

            viewer = client.get("/fork/app/health", headers=VIEWER)
            self.assertEqual(viewer.status_code, 200)
            viewer_parsed = AppHealthResponse.model_validate(viewer.json())
            self.assertEqual(viewer_parsed.role, "viewer")
            self.assertTrue(viewer_parsed.limited)
            self.assertEqual(
                set(viewer_parsed.cameras), {"front_door", "garage", "porch"}
            )
            self.assertIsNone(viewer_parsed.system.processes)
            self.assertIsNone(viewer_parsed.cameras["front_door"].cpu_percent)
            self.assertNotIn(
                "failed_login", [i.code for i in viewer_parsed.verdict.issues]
            )

            limited = client.get("/fork/app/health", headers=LIMITED)
            self.assertEqual(limited.status_code, 200)
            limited_parsed = AppHealthResponse.model_validate(limited.json())
            self.assertEqual(limited_parsed.role, "viewer")
            self.assertTrue(limited_parsed.limited)
            self.assertEqual(set(limited_parsed.cameras), {"front_door"})
            self.assertEqual(limited_parsed.verdict.status, "ok")

    def test_admin_gets_full_unredacted_summary(self):
        with AuthTestClient(self.app) as client:
            response = client.get("/fork/app/health")
        self.assertEqual(response.status_code, 200)
        body = response.json()
        parsed = AppHealthResponse.model_validate(body)

        self.assertEqual(parsed.role, "admin")
        self.assertFalse(parsed.limited)
        self.assertEqual(parsed.unavailable, [])
        self.assertEqual(set(parsed.cameras), {"front_door", "garage", "porch"})
        self.assertEqual(parsed.cameras["porch"].status, "disabled")
        self.assertEqual(parsed.cameras["garage"].status, "problem")
        self.assertEqual(parsed.cameras["front_door"].status, "ok")
        self.assertEqual(parsed.cameras["front_door"].cpu_percent, 2.0)
        self.assertEqual(parsed.cameras["front_door"].storage.used_mb, 20_000.0)
        self.assertEqual(parsed.cameras["front_door"].ping.ms, 4.2)
        self.assertEqual(parsed.cameras["front_door"].audio_dbfs, -45.0)
        self.assertEqual(parsed.cameras["front_door"].uptime_24h_percent, 99.8)
        self.assertEqual(len(parsed.cameras["front_door"].states_24h), 24)
        self.assertIsNotNone(parsed.system.processes)
        self.assertTrue(parsed.system.processes["go2rtc"].running)
        self.assertEqual(parsed.system.go2rtc.available, True)
        self.assertEqual(parsed.detectors["cpu"].baseline_ms, 14.0)
        self.assertEqual(parsed.service.update.status, "available")
        self.assertIsNone(parsed.service.restarts_24h)
        self.assertEqual(parsed.storage.recordings.days_configured, 7.0)
        self.assertAlmostEqual(
            parsed.storage.recordings.oldest_recording, self.now - 86400, delta=1.0
        )
        codes = [issue.code for issue in parsed.verdict.issues]
        self.assertIn("offline", codes)
        self.assertIn("failed_login", codes)
        self.assertNotIn("secret", response.text)

    def test_viewer_is_scoped_and_redacted(self):
        with AuthTestClient(self.app) as client:
            response = client.get("/fork/app/health", headers=VIEWER)
        self.assertEqual(response.status_code, 200)
        body = response.json()
        parsed = AppHealthResponse.model_validate(body)

        self.assertEqual(parsed.role, "viewer")
        self.assertTrue(parsed.limited)
        self.assertEqual(set(parsed.cameras), {"front_door"})
        self.assertNotIn("garage", response.text)
        self.assertIsNone(parsed.cameras["front_door"].cpu_percent)
        self.assertIsNone(parsed.cameras["front_door"].storage)
        self.assertEqual(parsed.cameras["front_door"].ping.reachable, True)
        self.assertIsNone(parsed.cameras["front_door"].ping.ms)
        self.assertIsNone(parsed.system.processes)
        # Whole-system figures stay available to viewers.
        self.assertEqual(parsed.system.cpu_percent, 14.2)
        self.assertEqual(parsed.system.mem_percent, 32.8)
        self.assertEqual(parsed.detectors["cpu"].inference_ms, 15.0)
        self.assertIsNotNone(parsed.storage.recordings.total_mb)
        # Hidden garage offline and admin failed_login are both excluded.
        self.assertEqual(parsed.verdict.status, "ok")
        self.assertEqual(parsed.verdict.issues, [])

    def test_go2rtc_stream_cases_unconfigured_idle_and_watched_down(self):
        # Three cameras with live frames:
        # - front_door: no go2rtc stream configured at all (only default live.streams)
        # - idle_cam: configured in go2rtc, unwatched (consumers=[]), not connected
        # - watched_cam: configured in go2rtc, watched (consumers=[...]), not connected
        self.minimal_config["go2rtc"] = {
            "streams": {
                "idle_cam": ["rtsp://user:secret@10.0.0.20:554/stream"],
                "watched_cam": ["rtsp://user:secret@10.0.0.21:554/stream"],
            }
        }
        self.minimal_config["cameras"] = {
            "front_door": {
                "ffmpeg": {
                    "inputs": [
                        {"path": "rtsp://10.0.0.10:554/stream", "roles": ["detect"]}
                    ]
                },
                "detect": {"height": 1080, "width": 1920, "fps": 5},
            },
            "idle_cam": {
                "ffmpeg": {
                    "inputs": [
                        {"path": "rtsp://10.0.0.20:554/stream", "roles": ["detect"]}
                    ]
                },
                "detect": {"height": 1080, "width": 1920, "fps": 5},
            },
            "watched_cam": {
                "ffmpeg": {
                    "inputs": [
                        {"path": "rtsp://10.0.0.21:554/stream", "roles": ["detect"]}
                    ]
                },
                "detect": {"height": 1080, "width": 1920, "fps": 5},
            },
        }
        stats = _make_stats(self.now)
        cam_ok = stats["cameras"]["front_door"]
        stats["cameras"] = {
            "front_door": dict(cam_ok),
            "idle_cam": dict(cam_ok),
            "watched_cam": dict(cam_ok),
        }
        go2rtc_payload = {
            "idle_cam": {
                "producers": [{"url": "rtsp://user:secret@10.0.0.20:554/stream"}],
                "consumers": [],
            },
            "watched_cam": {
                "producers": [{"url": "rtsp://user:secret@10.0.0.21:554/stream"}],
                "consumers": [{"id": 1}],
            },
        }
        registry = NoticeRegistry()
        registry.resolve_kind("failed_login")
        app = self.create_app(notice_registry=registry, enforce_default_admin=True)
        self._attach_mocks(app)
        app.stats_emitter.get_latest_stats = lambda: stats
        app.state.fork_go2rtc_state = Go2rtcStateReader(fetch=lambda: go2rtc_payload)

        with AuthTestClient(app) as client:
            response = client.get("/fork/app/health")

        self.assertEqual(response.status_code, 200)
        parsed = AppHealthResponse.model_validate(response.json())

        # Camera with no go2rtc stream: stream is null, status ok.
        self.assertIsNone(parsed.cameras["front_door"].stream)
        self.assertEqual(parsed.cameras["front_door"].status, "ok")

        # Idle unwatched stream: connected=False in payload, but no warning.
        self.assertEqual(parsed.cameras["idle_cam"].stream.connected, False)
        self.assertEqual(parsed.cameras["idle_cam"].status, "ok")
        self.assertEqual(parsed.cameras["idle_cam"].reasons, [])

        # Watched stream with no connected producer: live_stream_down warning.
        self.assertEqual(parsed.cameras["watched_cam"].stream.connected, False)
        self.assertEqual(parsed.cameras["watched_cam"].status, "warning")
        self.assertEqual(parsed.cameras["watched_cam"].reasons, ["live_stream_down"])
        self.assertEqual(parsed.verdict.status, "warning")
        self.assertEqual(
            [(i.code, i.scope) for i in parsed.verdict.issues],
            [("live_stream_down", "watched_cam")],
        )

    def test_event_only_retention_leaves_days_configured_null(self):
        # Continuous=0 and motion=0 with alerts/detections=10 must leave
        # days_configured as None and never fire storage_below_retention.
        self.minimal_config["cameras"]["front_door"]["record"] = {
            "enabled": True,
            "continuous": {"days": 0},
            "motion": {"days": 0},
            "alerts": {"retain": {"days": 10}},
            "detections": {"retain": {"days": 10}},
        }
        registry = NoticeRegistry()
        registry.resolve_kind("failed_login")
        app = self.create_app(notice_registry=registry, enforce_default_admin=True)
        self._attach_mocks(app)
        # Capacity ~3.5 days: (30_000 + 600_000) / (7500 * 24) = 3.5 days.
        app.storage_maintainer.calculate_camera_usages = lambda: {
            "front_door": {"usage": 30_000.0, "bandwidth": 7500.0}
        }
        stats = _make_stats(self.now)
        stats["cameras"] = {"front_door": stats["cameras"]["front_door"]}
        app.stats_emitter.get_latest_stats = lambda: stats

        with AuthTestClient(app) as client:
            response = client.get("/fork/app/health")

        self.assertEqual(response.status_code, 200)
        parsed = AppHealthResponse.model_validate(response.json())
        self.assertIsNone(parsed.storage.recordings.days_configured)
        self.assertAlmostEqual(parsed.storage.recordings.days_capacity, 3.5, delta=0.1)
        self.assertNotIn(
            "storage_below_retention", [i.code for i in parsed.verdict.issues]
        )

    def test_cache_is_5s_and_keyed_per_role_class(self):
        with AuthTestClient(self.app) as client:
            # Lifespan startup can read stats in the background; count only
            # fetches made by /fork/app/health.
            self.stats_mock.reset_mock()
            first_admin = client.get("/fork/app/health").json()
            second_admin = client.get("/fork/app/health").json()
            first_viewer = client.get("/fork/app/health", headers=VIEWER).json()
            second_viewer = client.get("/fork/app/health", headers=VIEWER).json()

            self.assertEqual(first_admin["generated"], second_admin["generated"])
            self.assertEqual(first_viewer["generated"], second_viewer["generated"])
            # One fetch for admin class, one for viewer class.
            self.assertEqual(self.stats_mock.call_count, 2)
            self.assertEqual(self.camera_history_mock.call_count, 2)

            # Different viewer camera set gets its own cache key.
            self.app.dependency_overrides[get_allowed_cameras_for_filter] = lambda: [
                "front_door",
                "porch",
            ]
            client.get("/fork/app/health", headers=VIEWER)
            self.assertEqual(self.stats_mock.call_count, 3)
            self.assertEqual(self.camera_history_mock.call_count, 3)

            # Advancing clock past 5s expires admin cache.
            self.cache_clock[0] += 5.1
            client.get("/fork/app/health")
            self.assertEqual(self.stats_mock.call_count, 4)
            self.assertEqual(self.camera_history_mock.call_count, 4)

    def test_slow_cache_shared_across_roles_and_60s_ttl(self):
        with (
            patch(
                "frigate.api.fork_app_health._read_oldest_recording",
                return_value=self.now - 86400,
            ) as oldest_mock,
            AuthTestClient(self.app) as client,
        ):
            # Admin miss, viewer miss, and post-5s admin miss all share one
            # slow-cache entry while within 60s.
            client.get("/fork/app/health")
            client.get("/fork/app/health", headers=VIEWER)
            self.cache_clock[0] += 6.0
            client.get("/fork/app/health")

            self.assertEqual(self.usages_mock.call_count, 1)
            self.assertEqual(self.read_history_mock.call_count, 1)
            self.assertEqual(oldest_mock.call_count, 1)

            # Advancing slow cache past 60s refreshes all three expensive readers.
            self.cache_clock[0] += 6.0
            self.slow_cache_clock[0] += 61.0
            client.get("/fork/app/health")

            self.assertEqual(self.usages_mock.call_count, 2)
            self.assertEqual(self.read_history_mock.call_count, 2)
            self.assertEqual(oldest_mock.call_count, 2)

    def test_oldest_recording_query_uses_index(self):
        sql, params = Recordings.select(fn.MIN(Recordings.start_time)).sql()
        plan_rows = self.db.execute_sql(f"EXPLAIN QUERY PLAN {sql}", params).fetchall()
        plan_text = " ".join(str(row) for row in plan_rows)
        self.assertIn("USING COVERING INDEX recordings_start_time", plan_text)
        self.assertNotIn("SCAN recordings", plan_text)

    def test_updates_never_triggers_network_fetch(self):
        clock_now = [1_000_000.0]
        fetch_mock = Mock(
            return_value=[
                {
                    "tag_name": "fork/0.18.5-20261215.1",
                    "name": "0.18.5",
                    "body": "<!-- fork-build: aaaaaaa -->",
                    "published_at": "2026-12-15T00:00:00Z",
                    "html_url": "https://example.test/release",
                    "draft": False,
                    "prerelease": False,
                }
            ]
        )
        checker = ForkUpdateChecker(
            "0.18.4-bbbbbbb", fetch=fetch_mock, clock=lambda: clock_now[0]
        )

        with (
            patch("frigate.api.fork_app_health.get_checker", return_value=checker),
            AuthTestClient(self.app) as client,
        ):
            # Before any background refresh, health does not call fetch.
            first = client.get("/fork/app/health")
            self.assertEqual(first.status_code, 200)
            self.assertIsNone(first.json()["service"]["update"])
            fetch_mock.assert_not_called()

            # Simulate background refresh populating the checker's cache.
            checker.state(force=False)
            self.assertEqual(fetch_mock.call_count, 1)

            # Even past CHECK_INTERVAL_SECONDS, health reads cached state only.
            clock_now[0] += CHECK_INTERVAL_SECONDS + 100
            self.cache_clock[0] += 6.0
            second = client.get("/fork/app/health")
            self.assertEqual(second.status_code, 200)
            self.assertEqual(
                second.json()["service"]["update"]["latest_tag"],
                "fork/0.18.5-20261215.1",
            )
            self.assertEqual(fetch_mock.call_count, 1)

    def test_failing_readers_return_200_and_report_unavailable(self):
        self.camera_history_mock.side_effect = RuntimeError("corrupt file")
        self.recording_health_mock.side_effect = OSError("disk read failed")
        self.usages_mock.side_effect = ZeroDivisionError("unexpected math error")
        self.checker_mock.cached_state.side_effect = RuntimeError("broken checker")

        with (
            patch(
                "frigate.api.fork_app_health.read_history",
                side_effect=OSError("history missing"),
            ),
            patch(
                "frigate.api.fork_app_health._read_oldest_recording",
                side_effect=RuntimeError("query failed"),
            ),
            AuthTestClient(self.app) as client,
        ):
            response = client.get("/fork/app/health")

        self.assertEqual(response.status_code, 200)
        body = response.json()
        parsed = AppHealthResponse.model_validate(body)

        self.assertEqual(
            set(parsed.unavailable),
            {
                "camera_history",
                "recording_health",
                "storage_usages",
                "updates",
                "system_history",
                "oldest_recording",
            },
        )
        self.assertIsNone(parsed.cameras["front_door"].states_24h)
        self.assertIsNone(parsed.cameras["front_door"].recording)
        self.assertIsNone(parsed.cameras["front_door"].storage)
        self.assertIsNone(parsed.service.update)
        self.assertIsNone(parsed.detectors["cpu"].baseline_ms)
        self.assertIsNone(parsed.storage.recordings.oldest_recording)
        self.assertIsNone(parsed.storage.recordings.days_capacity)

    def test_reader_failure_logs_once_per_streak(self):
        self.camera_history_mock.side_effect = ZeroDivisionError("boom")

        with (
            patch("frigate.api.fork_app_health.logger") as mock_logger,
            AuthTestClient(self.app) as client,
        ):
            r1 = client.get("/fork/app/health")
            self.assertEqual(r1.status_code, 200)
            self.assertIn("camera_history", r1.json()["unavailable"])
            self.assertEqual(mock_logger.warning.call_count, 1)
            self.assertIsNotNone(mock_logger.warning.call_args.kwargs.get("exc_info"))

            # Expire 5s cache; repeated failure in the same streak logs at debug only.
            self.cache_clock[0] += 6.0
            r2 = client.get("/fork/app/health")
            self.assertEqual(r2.status_code, 200)
            self.assertEqual(mock_logger.warning.call_count, 1)
            self.assertGreaterEqual(mock_logger.debug.call_count, 1)

            # Recovery clears the streak so a later failure logs warning again.
            self.camera_history_mock.side_effect = None
            self.cache_clock[0] += 6.0
            r3 = client.get("/fork/app/health")
            self.assertNotIn("camera_history", r3.json()["unavailable"])

            self.camera_history_mock.side_effect = RuntimeError("failed again")
            self.cache_clock[0] += 6.0
            r4 = client.get("/fork/app/health")
            self.assertIn("camera_history", r4.json()["unavailable"])
            self.assertEqual(mock_logger.warning.call_count, 2)

    def test_single_flight_deduplicates_concurrent_cache_misses(self):
        # Two concurrent cache misses for the same key share a single build.
        def slow_history(_range_key: str) -> dict[str, Any]:
            time.sleep(0.05)
            return {
                "cameras": {
                    "front_door": {
                        "uptime": 100.0,
                        "samples": 10,
                        "states": ["ok"] * 24,
                    }
                }
            }

        history_mock = Mock(side_effect=slow_history)
        self.app.stats_emitter.camera_history = SimpleNamespace(read=history_mock)
        fake_request = SimpleNamespace(app=self.app, headers={"remote-role": "admin"})

        async def run_two():
            return await asyncio.gather(
                app_health(fake_request, ["front_door"]),
                app_health(fake_request, ["front_door"]),
            )

        first, second = asyncio.run(run_two())
        self.assertEqual(first["generated"], second["generated"])
        self.assertEqual(history_mock.call_count, 1)

    def test_disabled_version_check_and_history_not_marked_unavailable(self):
        self.minimal_config["telemetry"] = {
            "version_check": False,
            "stats": {"history": {"enabled": False}},
        }
        app = self.create_app(notice_registry=self.registry, enforce_default_admin=True)
        self._attach_mocks(app)

        with AuthTestClient(app) as client:
            response = client.get("/fork/app/health")

        self.assertEqual(response.status_code, 200)
        parsed = AppHealthResponse.model_validate(response.json())
        self.assertIsNone(parsed.service.update)
        self.assertIsNone(parsed.detectors["cpu"].baseline_ms)
        self.assertEqual(parsed.unavailable, [])
