"""HTTP API tests for GET /fork/app/health (I191)."""

import asyncio
import time
from pathlib import Path
from tempfile import TemporaryDirectory
from types import SimpleNamespace
from typing import Any
from unittest.mock import Mock, patch

from fastapi.testclient import TestClient
from peewee import fn

from frigate.api.auth import get_allowed_cameras_for_filter
from frigate.api.defs.response.fork_app_health_response import (
    AppHealthHistoryResponse,
    AppHealthResponse,
)
from frigate.api.fork_app_health import app_health, app_health_history
from frigate.const import RECORD_DIR
from frigate.fork.app_health import (
    AppHealthCache,
    AppHealthHistoryCache,
    SlowReaderCache,
)
from frigate.fork.go2rtc_state import Go2rtcStateReader
from frigate.fork.start_log import read_restarts_24h, record_start
from frigate.fork.updates import CHECK_INTERVAL_SECONDS, ForkUpdateChecker
from frigate.models import Event, Notice, NoticeStats, Recordings, ReviewSegment
from frigate.notices.registry import NoticeRegistry
from frigate.stats.system_history import (
    read_history as real_read_history,
)
from frigate.stats.system_history import (
    save_sample,
)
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
        self.temp_dir = TemporaryDirectory()
        self.addCleanup(self.temp_dir.cleanup)
        self.start_log_path = Path(self.temp_dir.name) / ".start_log.json"

        patch_updates = patch(
            "frigate.api.fork_app_health.get_checker", return_value=self.checker_mock
        )
        patch_history = patch(
            "frigate.api.fork_app_health.read_history",
            side_effect=self.read_history_mock,
        )
        patch_start_log = patch(
            "frigate.api.fork_app_health.read_restarts_24h",
            side_effect=lambda: read_restarts_24h(self.start_log_path, now=self.now),
        )
        patch_updates.start()
        patch_history.start()
        patch_start_log.start()
        self.addCleanup(patch_updates.stop)
        self.addCleanup(patch_history.stop)
        self.addCleanup(patch_start_log.stop)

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
        self.history_cache_clock = [100.0]
        app.state.fork_app_health_history_cache = AppHealthHistoryCache(
            clock=lambda: self.history_cache_clock[0]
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

    def test_go2rtc_stream_info_is_neutral_and_ignores_unconfigured(self):
        # Two cameras with live frames:
        # - front_door: no go2rtc stream configured at all (only default live.streams)
        # - idle_cam: configured in go2rtc, unwatched (consumers=[]), not connected
        self.minimal_config["go2rtc"] = {
            "streams": {
                "idle_cam": ["rtsp://user:secret@10.0.0.20:554/stream"],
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
        }
        stats = _make_stats(self.now)
        cam_ok = stats["cameras"]["front_door"]
        stats["cameras"] = {
            "front_door": dict(cam_ok),
            "idle_cam": dict(cam_ok),
        }
        go2rtc_payload = {
            "idle_cam": {
                "producers": [{"url": "rtsp://user:secret@10.0.0.20:554/stream"}],
                "consumers": [],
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

        # Idle configured stream: connected=False in payload as neutral info, no issue.
        self.assertEqual(parsed.cameras["idle_cam"].stream.connected, False)
        self.assertEqual(parsed.cameras["idle_cam"].status, "ok")
        self.assertEqual(parsed.cameras["idle_cam"].reasons, [])
        self.assertEqual(parsed.verdict.status, "ok")
        self.assertEqual(parsed.verdict.issues, [])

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

    def test_restarts_24h_populated_and_corrupt_start_log_isolated(self):
        record_start(self.start_log_path, now=self.now - 3 * 86400)
        record_start(self.start_log_path, now=self.now - 7200)
        record_start(self.start_log_path, now=self.now - 600)

        with AuthTestClient(self.app) as client:
            response = client.get("/fork/app/health")
        self.assertEqual(response.status_code, 200)
        parsed = AppHealthResponse.model_validate(response.json())
        self.assertEqual(parsed.service.restarts_24h, 2)
        self.assertEqual(parsed.unavailable, [])

        # Corrupt start log nulls only service.restarts_24h and marks start_log unavailable.
        self.start_log_path.write_text("{broken", encoding="utf-8")
        self.cache_clock[0] += 6.0
        with AuthTestClient(self.app) as client:
            degraded = client.get("/fork/app/health")
        self.assertEqual(degraded.status_code, 200)
        degraded_parsed = AppHealthResponse.model_validate(degraded.json())
        self.assertIsNone(degraded_parsed.service.restarts_24h)
        self.assertEqual(degraded_parsed.unavailable, ["start_log"])
        self.assertIsNotNone(degraded_parsed.system.cpu_percent)

    def test_notice_id_present_and_acknowledgable(self):
        self.registry.raise_notice("detector_stuck", scope="cpu", params={})
        with AuthTestClient(self.app) as client:
            admin_resp = client.get("/fork/app/health")
            viewer_resp = client.get("/fork/app/health", headers=VIEWER)

            admin_parsed = AppHealthResponse.model_validate(admin_resp.json())
            viewer_parsed = AppHealthResponse.model_validate(viewer_resp.json())

            admin_by_code = {i.code: i for i in admin_parsed.verdict.issues}
            self.assertEqual(
                admin_by_code["failed_login"].notice_id, "failed_login:admin"
            )
            self.assertEqual(
                admin_by_code["detector_stuck"].notice_id, "detector_stuck:cpu"
            )
            self.assertIsNone(admin_by_code["offline"].notice_id)

            viewer_by_code = {i.code: i for i in viewer_parsed.verdict.issues}
            self.assertNotIn("failed_login", viewer_by_code)
            self.assertIn("detector_stuck", viewer_by_code)
            # Viewers never get notice_id because /notices/acknowledge is admin only.
            self.assertIsNone(viewer_by_code["detector_stuck"].notice_id)

            # Confirm POST /notices/acknowledge accepts the returned notice_id for admin.
            ack = client.post(
                "/notices/acknowledge",
                json={"id": admin_by_code["detector_stuck"].notice_id},
            )
            self.assertEqual(ack.status_code, 200)
            self.assertTrue(ack.json()["success"])

    def test_history_auth_ranges_and_no_camera_leak(self):
        self.app.dependency_overrides.clear()
        history_samples = [
            {
                "service": {"last_updated": self.now - 3600},
                "detectors": {"cpu": {"inference_speed": 14.0}},
            },
            {
                "service": {"last_updated": self.now - 1800},
                "system": {"cpu": 22.5, "mem": 48.0},
                "storage": {"free_mb": 550_000.5},
                "detectors": {"cpu": {"inference_speed": 15.5}},
            },
        ]
        self.read_history_mock.return_value = (history_samples, 1800)

        with TestClient(self.app) as client:
            self.assertEqual(client.get("/fork/app/health/history").status_code, 401)

            admin = client.get(
                "/fork/app/health/history",
                headers={"remote-user": "admin", "remote-role": "admin"},
            )
            viewer = client.get("/fork/app/health/history", headers=VIEWER)
            limited = client.get("/fork/app/health/history", headers=LIMITED)

            self.assertEqual(admin.status_code, 200)
            self.assertEqual(viewer.status_code, 200)
            self.assertEqual(limited.status_code, 200)

            admin_body = admin.json()
            self.assertEqual(admin_body, viewer.json())
            self.assertEqual(admin_body, limited.json())
            # No camera names appear in history response.
            self.assertNotIn("front_door", viewer.text)
            self.assertNotIn("garage", viewer.text)

            parsed = AppHealthHistoryResponse.model_validate(admin_body)
            self.assertEqual(parsed.status, "ok")
            self.assertEqual(parsed.range, "24h")
            self.assertEqual(parsed.cell_seconds, 1800)
            self.assertEqual(len(parsed.series.system.cpu), 48)
            self.assertEqual(len(parsed.series.detectors["cpu"].inference_ms), 48)
            self.assertIn(22.5, parsed.series.system.cpu)
            self.assertIn(48.0, parsed.series.system.mem)
            self.assertIn(550_000.5, parsed.series.storage.free_mb)
            self.assertIn(None, parsed.series.system.cpu)

            # 1h and 7d ranges validate; invalid range returns 422.
            r_1h = client.get("/fork/app/health/history?range=1h", headers=VIEWER)
            self.assertEqual(r_1h.status_code, 200)
            p_1h = AppHealthHistoryResponse.model_validate(r_1h.json())
            self.assertEqual(p_1h.cell_seconds, 120)
            self.assertEqual(len(p_1h.series.system.cpu), 30)

            r_7d = client.get("/fork/app/health/history?range=7d", headers=VIEWER)
            self.assertEqual(r_7d.status_code, 200)
            p_7d = AppHealthHistoryResponse.model_validate(r_7d.json())
            self.assertEqual(p_7d.cell_seconds, 14400)
            self.assertEqual(len(p_7d.series.system.cpu), 42)

            bad = client.get("/fork/app/health/history?range=30d", headers=VIEWER)
            self.assertEqual(bad.status_code, 422)

    def test_history_disabled_and_unavailable_status(self):
        self.minimal_config["telemetry"] = {"stats": {"history": {"enabled": False}}}
        disabled_app = self.create_app(
            notice_registry=self.registry, enforce_default_admin=True
        )
        self._attach_mocks(disabled_app)
        with AuthTestClient(disabled_app) as client:
            resp = client.get("/fork/app/health/history?range=1h")
        self.assertEqual(resp.status_code, 200)
        parsed = AppHealthHistoryResponse.model_validate(resp.json())
        self.assertEqual(parsed.status, "disabled")
        self.assertEqual(parsed.series.system.cpu, [])
        self.assertEqual(parsed.series.detectors, {})
        self.assertEqual(parsed.series.storage.free_mb, [])

        # Reader error returns status="unavailable", never 500, and caches for 5s.
        self.read_history_mock.reset_mock()
        self.read_history_mock.side_effect = OSError("sqlite locked")
        with AuthTestClient(self.app) as client:
            err_resp = client.get("/fork/app/health/history?range=24h")
            err_cached = client.get("/fork/app/health/history?range=24h")
        self.assertEqual(err_resp.status_code, 200)
        self.assertEqual(err_cached.status_code, 200)
        err_parsed = AppHealthHistoryResponse.model_validate(err_resp.json())
        self.assertEqual(err_parsed.status, "unavailable")
        self.assertEqual(err_parsed.series.system.cpu, [])
        self.assertEqual(err_parsed.series.detectors, {})
        # Second poll within 5s hits the cached unavailable payload without re-reading.
        self.assertEqual(self.read_history_mock.call_count, 1)

        # Advancing clock past 5s retries and recovers once the reader succeeds.
        self.read_history_mock.side_effect = None
        self.read_history_mock.return_value = ([], 1800)
        self.history_cache_clock[0] += 5.1
        with AuthTestClient(self.app) as client:
            recovered = client.get("/fork/app/health/history?range=24h")
        self.assertEqual(recovered.status_code, 200)
        self.assertEqual(recovered.json()["status"], "ok")
        self.assertEqual(self.read_history_mock.call_count, 2)

    def test_history_end_to_end_against_real_sqlite_store(self):
        db_path = Path(self.temp_dir.name) / "system-metrics-history.sqlite"
        fixed_now = 1_700_000_517.0
        cell_s = 120
        end_bucket = int(fixed_now // cell_s)
        start_bucket = end_bucket - 30 + 1

        # Cell 0: pre-I192 row lacking derived system/storage fields.
        save_sample(
            {
                "service": {"last_updated": start_bucket * cell_s},
                "detectors": {"coral": {"inference_speed": 11.0}},
            },
            retain_days=30,
            path=db_path,
            now=start_bucket * cell_s,
        )
        # Cell 1: intentionally empty gap.
        # Cell 2: two minute samples averaged into one 120s cell.
        for offset, cpu, mem, free_mb, speed in (
            (0, "20.0", "40.0", 500_000.0, 8.0),
            (60, "30.0", "50.0", 400_000.0, 12.0),
        ):
            ts = (start_bucket + 2) * cell_s + offset
            save_sample(
                {
                    "service": {
                        "last_updated": ts,
                        "storage": {RECORD_DIR: {"free": free_mb}},
                    },
                    "cpu_usages": {
                        "frigate.full_system": {"cpu": cpu, "mem": mem},
                        "42": {"cmdline": "ffmpeg -i rtsp://user:secret@cam"},
                    },
                    "detectors": {"coral": {"inference_speed": speed}},
                },
                retain_days=30,
                path=db_path,
                now=ts,
            )
        # Last cell (index 29): recent sample inside the current bucket.
        last_ts = end_bucket * cell_s
        save_sample(
            {
                "service": {
                    "last_updated": last_ts,
                    "storage": {RECORD_DIR: {"free": 350_000.5}},
                },
                "cpu_usages": {
                    "frigate.full_system": {"cpu": "45.5", "mem": "61.25"},
                },
                "detectors": {"coral": {"inference_speed": 9.5}},
            },
            retain_days=30,
            path=db_path,
            now=last_ts,
        )

        with (
            patch(
                "frigate.api.fork_app_health.read_history",
                side_effect=lambda window, points: real_read_history(
                    window, points, path=db_path, now=fixed_now
                ),
            ),
            patch("frigate.api.fork_app_health.time.time", return_value=fixed_now),
            AuthTestClient(self.app) as client,
        ):
            resp = client.get("/fork/app/health/history?range=1h", headers=VIEWER)

        self.assertEqual(resp.status_code, 200)
        self.assertNotIn("secret", resp.text)
        parsed = AppHealthHistoryResponse.model_validate(resp.json())
        self.assertEqual(parsed.status, "ok")
        self.assertEqual(parsed.range, "1h")
        self.assertEqual(parsed.cell_seconds, cell_s)
        self.assertEqual(parsed.start, start_bucket * cell_s)
        self.assertEqual(len(parsed.series.system.cpu), 30)

        # Cell 0 (pre-I192 row): detector present, derived system/storage are null.
        self.assertIsNone(parsed.series.system.cpu[0])
        self.assertIsNone(parsed.series.system.mem[0])
        self.assertIsNone(parsed.series.storage.free_mb[0])
        self.assertEqual(parsed.series.detectors["coral"].inference_ms[0], 11.0)

        # Cell 1 (gap): null across every series.
        self.assertIsNone(parsed.series.system.cpu[1])
        self.assertIsNone(parsed.series.system.mem[1])
        self.assertIsNone(parsed.series.storage.free_mb[1])
        self.assertIsNone(parsed.series.detectors["coral"].inference_ms[1])

        # Cell 2: exact average of the two minute samples.
        self.assertEqual(parsed.series.system.cpu[2], 25.0)
        self.assertEqual(parsed.series.system.mem[2], 45.0)
        self.assertEqual(parsed.series.storage.free_mb[2], 450_000.0)
        self.assertEqual(parsed.series.detectors["coral"].inference_ms[2], 10.0)

        # Last cell (index 29): exact reading.
        self.assertEqual(parsed.series.system.cpu[-1], 45.5)
        self.assertEqual(parsed.series.system.mem[-1], 61.25)
        self.assertEqual(parsed.series.storage.free_mb[-1], 350_000.5)
        self.assertEqual(parsed.series.detectors["coral"].inference_ms[-1], 9.5)

    def test_history_cache_5s_per_range_and_single_flight(self):
        self.read_history_mock.reset_mock()
        with AuthTestClient(self.app) as client:
            r1 = client.get("/fork/app/health/history?range=24h")
            r2 = client.get("/fork/app/health/history?range=24h", headers=VIEWER)
            r3 = client.get("/fork/app/health/history?range=1h", headers=VIEWER)
            self.assertEqual(r1.status_code, 200)
            self.assertEqual(r2.status_code, 200)
            self.assertEqual(r3.status_code, 200)
            # Admin + viewer hit same 24h cache entry; 1h gets its own entry.
            self.assertEqual(self.read_history_mock.call_count, 2)

            self.history_cache_clock[0] += 5.1
            client.get("/fork/app/health/history?range=24h")
            self.assertEqual(self.read_history_mock.call_count, 3)

        # Single-flight lock deduplicates concurrent misses on the same range.
        self.history_cache_clock[0] += 5.1
        slow_calls = [0]

        def slow_read(_window: int, _points: int) -> tuple[list[dict[str, Any]], int]:
            slow_calls[0] += 1
            time.sleep(0.05)
            return ([], 14400)

        fake_request = SimpleNamespace(app=self.app)
        with patch("frigate.api.fork_app_health.read_history", side_effect=slow_read):

            async def run_two():
                return await asyncio.gather(
                    app_health_history(fake_request, "7d"),
                    app_health_history(fake_request, "7d"),
                )

            first, second = asyncio.run(run_two())
        self.assertEqual(first, second)
        self.assertEqual(slow_calls[0], 1)
