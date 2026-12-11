"""Unit tests for the pure server health summary builder (I191)."""

import unittest
from typing import Any

from frigate.fork.app_health import (
    HISTORY_MAX_POINTS,
    HISTORY_RANGES,
    OBJECT_PROCESSING_BEHIND_DROPPED_PCT,
    AppHealthCache,
    AppHealthHistoryCache,
    SlowReaderCache,
    _notice_is_recent,
    build_app_health,
    build_app_health_history,
    classify_camera,
    classify_detector,
    classify_storage,
    classify_system_resources,
    compute_detector_baselines,
    configured_retention_days,
    reduce_camera_stream,
)
from frigate.stats.system_history import bucket_seconds

NOW = 1_700_000_000.0


def _camera_stats(
    *,
    camera_fps: float = 5.0,
    expected_fps: float = 5.0,
    detection_fps: float = 1.0,
    skipped_pct: float | None = 0.0,
    skipped_fps: float = 0.0,
    dropped_pct: float = 0.0,
    connection_quality: str = "excellent",
    reconnects_last_hour: int = 0,
    stalls_last_hour: int = 0,
    outage_since: float | None = None,
    outages_24h: int = 0,
    restarts_24h: int = 0,
    hwaccel_fallback: bool = False,
    audio_dBFS: float = -42.0,
    ffmpeg_cpu: str = "1.2",
    capture_cpu: str = "0.3",
    detect_cpu: str = "0.5",
) -> dict[str, Any]:
    entry: dict[str, Any] = {
        "camera_fps": camera_fps,
        "expected_fps": expected_fps,
        "detection_fps": detection_fps,
        "skipped_fps": skipped_fps,
        "dropped_pct": dropped_pct,
        "detection_enabled": True,
        "connection_quality": connection_quality,
        "reconnects_last_hour": reconnects_last_hour,
        "stalls_last_hour": stalls_last_hour,
        "outage_since": outage_since,
        "outages_24h": outages_24h,
        "restarts_24h": restarts_24h,
        "hwaccel_fallback": hwaccel_fallback,
        "audio_dBFS": audio_dBFS,
        "ffmpeg_cpu": ffmpeg_cpu,
        "capture_cpu": capture_cpu,
        "detect_cpu": detect_cpu,
    }
    if skipped_pct is not None:
        entry["skipped_pct"] = skipped_pct
    return entry


def _base_stats(
    *,
    uptime: int = 3600,
    last_updated: float = NOW - 5,
    cameras: dict[str, dict[str, Any]] | None = None,
    detectors: dict[str, dict[str, Any]] | None = None,
    cpu: str = "20.0",
    mem: str = "40.0",
    retention_unmet: bool = False,
    rec_free_mb: float = 500_000.0,
    rec_used_mb: float = 500_000.0,
    rec_total_mb: float = 1_000_000.0,
    shm_total: float = 512.0,
    shm_used: float = 128.0,
    shm_min: float = 208.0,
) -> dict[str, Any]:
    return {
        "cameras": cameras if cameras is not None else {"front": _camera_stats()},
        "detectors": (
            detectors
            if detectors is not None
            else {
                "openvino:GPU": {
                    "inference_speed": 10.0,
                    "pid": 101,
                    "cpu": "4.5",
                    "mem": "1.2",
                    "temperature": 48.5,
                }
            }
        ),
        "gpu_usages": {
            "intel-gpu": {
                "vendor": "intel",
                "gpu": "25.5%",
                "mem": "12.0%",
                "temp": "50",
            }
        },
        "cpu_usages": {
            "frigate.full_system": {"cpu": cpu, "mem": mem},
            "200": {"cpu": "2.0", "mem": "1.5"},
        },
        "processes": {
            "go2rtc": {"pid": 200, "cpu": "2.0", "mem": "1.5"},
            "recording": {"pid": None, "cpu": None, "mem": None},
        },
        "service": {
            "uptime": uptime,
            "version": "0.18.4-abc1234",
            "last_updated": last_updated,
            "retention_unmet": retention_unmet,
            "storage": {
                "/media/frigate/recordings": {
                    "total": rec_total_mb,
                    "used": rec_used_mb,
                    "free": rec_free_mb,
                    "mount_type": "ext4",
                },
                "/dev/shm": {
                    "total": shm_total,
                    "used": shm_used,
                    "free": max(0.0, shm_total - shm_used),
                    "min_shm": shm_min,
                },
            },
        },
    }


def _base_cameras_config() -> dict[str, dict[str, Any]]:
    return {
        "front": {
            "enabled": True,
            "expected_fps": 5.0,
            "detect_enabled": True,
            "record_enabled": True,
            "audio_enabled": True,
        }
    }


class TestCameraClassification(unittest.TestCase):
    def test_healthy_camera(self):
        status, reasons, issues = classify_camera(
            "front",
            enabled=True,
            cam_stats=_camera_stats(),
            record_enabled=True,
            recording={
                "status": "ok",
                "coverage_percent": 100.0,
                "missing_seconds": 0.0,
                "longest_gap_seconds": 0.0,
            },
            stream={"connected": True, "codecs": ["H264"]},
            uptime_seconds=600,
        )
        self.assertEqual(status, "ok")
        self.assertEqual(reasons, [])
        self.assertEqual(issues, [])

    def test_disabled_camera_never_raises_issue(self):
        status, reasons, issues = classify_camera(
            "garage",
            enabled=False,
            cam_stats=_camera_stats(
                camera_fps=0.0, outage_since=NOW - 60, restarts_24h=20
            ),
            record_enabled=True,
            recording={
                "status": "gaps",
                "coverage_percent": 10.0,
                "missing_seconds": 5000.0,
                "longest_gap_seconds": 5000.0,
            },
            stream={"connected": False, "codecs": []},
            uptime_seconds=600,
        )
        self.assertEqual(status, "disabled")
        self.assertEqual(reasons, [])
        self.assertEqual(issues, [])

    def test_offline_by_zero_fps_or_outage_since(self):
        status_zero, reasons_zero, issues_zero = classify_camera(
            "front",
            enabled=True,
            cam_stats=_camera_stats(camera_fps=0.0, connection_quality="unusable"),
            record_enabled=False,
            recording=None,
            stream={"connected": False, "codecs": []},
            uptime_seconds=600,
        )
        self.assertEqual(status_zero, "problem")
        self.assertEqual(reasons_zero, ["offline"])
        self.assertEqual([i["code"] for i in issues_zero], ["offline"])

        status_outage, reasons_outage, issues_outage = classify_camera(
            "front",
            enabled=True,
            cam_stats=_camera_stats(camera_fps=5.0, outage_since=NOW - 30),
            record_enabled=False,
            recording=None,
            stream=None,
            uptime_seconds=600,
        )
        self.assertEqual(status_outage, "problem")
        self.assertEqual(reasons_outage, ["offline"])
        self.assertEqual(issues_outage[0]["since"], NOW - 30)

        # Stats entry present without camera_fps key is treated as offline (like web).
        no_fps_stats = _camera_stats()
        del no_fps_stats["camera_fps"]
        status_missing_fps, reasons_missing_fps, issues_missing_fps = classify_camera(
            "front",
            enabled=True,
            cam_stats=no_fps_stats,
            record_enabled=False,
            recording=None,
            stream=None,
            uptime_seconds=600,
        )
        self.assertEqual(status_missing_fps, "problem")
        self.assertEqual(reasons_missing_fps, ["offline"])
        self.assertEqual([i["code"] for i in issues_missing_fps], ["offline"])

    def test_camera_without_stats_is_unknown_with_no_issue(self):
        # During startup grace: starting, no issue.
        grace_status, grace_reasons, grace_issues = classify_camera(
            "front",
            enabled=True,
            cam_stats=None,
            record_enabled=False,
            recording=None,
            stream=None,
            uptime_seconds=60,
        )
        self.assertEqual(grace_status, "starting")
        self.assertEqual(grace_reasons, [])
        self.assertEqual(grace_issues, [])

        # Past startup grace: unknown with no_stats reason and no issue.
        status, reasons, issues = classify_camera(
            "front",
            enabled=True,
            cam_stats=None,
            record_enabled=False,
            recording=None,
            stream=None,
            uptime_seconds=120,
        )
        self.assertEqual(status, "unknown")
        self.assertEqual(reasons, ["no_stats"])
        self.assertEqual(issues, [])

    def test_low_fps_boundary(self):
        ok_status, ok_reasons, _ = classify_camera(
            "front",
            enabled=True,
            cam_stats=_camera_stats(camera_fps=2.5, expected_fps=5.0),
            record_enabled=False,
            recording=None,
            stream=None,
            uptime_seconds=600,
        )
        self.assertEqual(ok_status, "ok")
        self.assertEqual(ok_reasons, [])

        warn_status, warn_reasons, warn_issues = classify_camera(
            "front",
            enabled=True,
            cam_stats=_camera_stats(camera_fps=2.49, expected_fps=5.0),
            record_enabled=False,
            recording=None,
            stream=None,
            uptime_seconds=600,
        )
        self.assertEqual(warn_status, "warning")
        self.assertEqual(warn_reasons, ["low_fps"])
        self.assertEqual(warn_issues[0]["severity"], "warning")
        self.assertEqual(warn_issues[0]["limit"], 2.5)

    def test_skipped_pct_boundary(self):
        ok_status, ok_reasons, _ = classify_camera(
            "front",
            enabled=True,
            cam_stats=_camera_stats(skipped_pct=49.9),
            record_enabled=False,
            recording=None,
            stream=None,
            uptime_seconds=600,
        )
        self.assertEqual(ok_status, "ok")
        self.assertEqual(ok_reasons, [])

        warn_status, warn_reasons, warn_issues = classify_camera(
            "front",
            enabled=True,
            cam_stats=_camera_stats(skipped_pct=50.0),
            record_enabled=False,
            recording=None,
            stream=None,
            uptime_seconds=600,
        )
        self.assertEqual(warn_status, "warning")
        self.assertEqual(warn_reasons, ["skipping"])
        self.assertEqual(warn_issues[0]["limit"], 50.0)

        # Fallback computation when skipped_pct is omitted.
        derived_status, derived_reasons, _ = classify_camera(
            "front",
            enabled=True,
            cam_stats=_camera_stats(camera_fps=5.0, skipped_pct=None, skipped_fps=2.5),
            record_enabled=False,
            recording=None,
            stream=None,
            uptime_seconds=600,
        )
        self.assertEqual(derived_status, "warning")
        self.assertEqual(derived_reasons, ["skipping"])

    def test_stalls_and_connection_quality_boundaries(self):
        ok_status, ok_reasons, _ = classify_camera(
            "front",
            enabled=True,
            cam_stats=_camera_stats(connection_quality="fair", stalls_last_hour=4),
            record_enabled=False,
            recording=None,
            stream=None,
            uptime_seconds=600,
        )
        self.assertEqual(ok_status, "ok")
        self.assertEqual(ok_reasons, [])

        stalls_status, stalls_reasons, stalls_issues = classify_camera(
            "front",
            enabled=True,
            cam_stats=_camera_stats(connection_quality="excellent", stalls_last_hour=5),
            record_enabled=False,
            recording=None,
            stream=None,
            uptime_seconds=600,
        )
        self.assertEqual(stalls_status, "warning")
        self.assertEqual(stalls_reasons, ["unstable"])
        self.assertEqual(stalls_issues[0]["value"], 5)
        self.assertEqual(stalls_issues[0]["limit"], 5)

        for quality in ("poor", "unusable"):
            q_status, q_reasons, _ = classify_camera(
                "front",
                enabled=True,
                cam_stats=_camera_stats(connection_quality=quality, stalls_last_hour=0),
                record_enabled=False,
                recording=None,
                stream=None,
                uptime_seconds=600,
            )
            self.assertEqual(q_status, "warning")
            self.assertEqual(q_reasons, ["unstable"])

    def test_restarts_24h_boundary(self):
        ok_status, ok_reasons, _ = classify_camera(
            "front",
            enabled=True,
            cam_stats=_camera_stats(restarts_24h=5),
            record_enabled=False,
            recording=None,
            stream=None,
            uptime_seconds=600,
        )
        self.assertEqual(ok_status, "ok")
        self.assertEqual(ok_reasons, [])

        warn_status, warn_reasons, warn_issues = classify_camera(
            "front",
            enabled=True,
            cam_stats=_camera_stats(restarts_24h=6),
            record_enabled=False,
            recording=None,
            stream=None,
            uptime_seconds=600,
        )
        self.assertEqual(warn_status, "warning")
        self.assertEqual(warn_reasons, ["restarting"])
        self.assertEqual(warn_issues[0]["value"], 6)
        self.assertEqual(warn_issues[0]["limit"], 6)

    def test_recording_coverage_boundaries(self):
        prob_status, prob_reasons, prob_issues = classify_camera(
            "front",
            enabled=True,
            cam_stats=_camera_stats(),
            record_enabled=True,
            recording={
                "status": "gaps",
                "coverage_percent": 89.9,
                "missing_seconds": 8726.0,
                "longest_gap_seconds": 300.0,
            },
            stream=None,
            uptime_seconds=600,
        )
        self.assertEqual(prob_status, "problem")
        self.assertEqual(prob_reasons, ["recording_gaps"])
        self.assertEqual(prob_issues[0]["severity"], "problem")

        warn_status, warn_reasons, warn_issues = classify_camera(
            "front",
            enabled=True,
            cam_stats=_camera_stats(),
            record_enabled=True,
            recording={
                "status": "gaps",
                "coverage_percent": 90.0,
                "missing_seconds": 8640.0,
                "longest_gap_seconds": 60.1,
            },
            recording_gap_count=1,
            stream=None,
            uptime_seconds=600,
        )
        self.assertEqual(warn_status, "warning")
        self.assertEqual(warn_reasons, ["recording_gaps"])
        self.assertEqual(warn_issues[0]["severity"], "warning")

        # Two brief gaps in 24h also warn even when each is <= 60s.
        two_gaps_status, two_gaps_reasons, _ = classify_camera(
            "front",
            enabled=True,
            cam_stats=_camera_stats(),
            record_enabled=True,
            recording={
                "status": "gaps",
                "coverage_percent": 99.5,
                "missing_seconds": 30.0,
                "longest_gap_seconds": 15.0,
            },
            recording_gap_count=2,
            stream=None,
            uptime_seconds=600,
        )
        self.assertEqual(two_gaps_status, "warning")
        self.assertEqual(two_gaps_reasons, ["recording_gaps"])

        # A single brief gap (<= 60s) does not keep the camera yellow for 24h.
        blip_status, blip_reasons, _ = classify_camera(
            "front",
            enabled=True,
            cam_stats=_camera_stats(),
            record_enabled=True,
            recording={
                "status": "gaps",
                "coverage_percent": 99.8,
                "missing_seconds": 60.0,
                "longest_gap_seconds": 60.0,
            },
            recording_gap_count=1,
            stream=None,
            uptime_seconds=600,
        )
        self.assertEqual(blip_status, "ok")
        self.assertEqual(blip_reasons, [])

        ok_status, ok_reasons, _ = classify_camera(
            "front",
            enabled=True,
            cam_stats=_camera_stats(),
            record_enabled=True,
            recording={
                "status": "ok",
                "coverage_percent": 90.0,
                "missing_seconds": 0.0,
                "longest_gap_seconds": 0.0,
            },
            stream=None,
            uptime_seconds=600,
        )
        self.assertEqual(ok_status, "ok")
        self.assertEqual(ok_reasons, [])

        # Ignored when recording is disabled for the camera.
        off_status, off_reasons, _ = classify_camera(
            "front",
            enabled=True,
            cam_stats=_camera_stats(),
            record_enabled=False,
            recording={
                "status": "gaps",
                "coverage_percent": 50.0,
                "missing_seconds": 1000.0,
                "longest_gap_seconds": 500.0,
            },
            stream=None,
            uptime_seconds=600,
        )
        self.assertEqual(off_status, "ok")
        self.assertEqual(off_reasons, [])

    def test_stream_reduction_is_neutral_info(self):
        # Unconfigured go2rtc stream is ignored completely (stream is None).
        self.assertIsNone(
            reduce_camera_stream(
                [
                    {
                        "configured": False,
                        "connected": False,
                        "consumers": 0,
                        "codecs": [],
                    }
                ]
            )
        )

        # Configured streams keep connected/codecs as neutral display info and
        # never raise an issue even when connected is False.
        reduced = reduce_camera_stream(
            [
                {
                    "configured": True,
                    "connected": True,
                    "consumers": 1,
                    "codecs": ["H264", "PCMA"],
                },
                {
                    "configured": True,
                    "connected": False,
                    "consumers": 0,
                    "codecs": ["H265", "H264"],
                },
                {"configured": False, "connected": False, "consumers": 0, "codecs": []},
            ]
        )
        self.assertEqual(
            reduced, {"connected": False, "codecs": ["H264", "PCMA", "H265"]}
        )

        status, reasons, issues = classify_camera(
            "front",
            enabled=True,
            cam_stats=_camera_stats(camera_fps=5.0),
            record_enabled=False,
            recording=None,
            stream=reduced,
            uptime_seconds=600,
        )
        self.assertEqual(status, "ok")
        self.assertEqual(reasons, [])
        self.assertEqual(issues, [])

    def test_software_decoding_is_note_only(self):
        status, reasons, issues = classify_camera(
            "front",
            enabled=True,
            cam_stats=_camera_stats(hwaccel_fallback=True),
            record_enabled=False,
            recording=None,
            stream=None,
            uptime_seconds=600,
        )
        self.assertEqual(status, "ok")
        self.assertEqual(reasons, [])
        self.assertEqual(issues, [])

    def test_startup_grace_boundary(self):
        starting_status, starting_reasons, starting_issues = classify_camera(
            "front",
            enabled=True,
            cam_stats=_camera_stats(camera_fps=0.0),
            record_enabled=False,
            recording=None,
            stream=None,
            uptime_seconds=119,
        )
        self.assertEqual(starting_status, "starting")
        self.assertEqual(starting_reasons, [])
        self.assertEqual(starting_issues, [])

        post_status, post_reasons, post_issues = classify_camera(
            "front",
            enabled=True,
            cam_stats=_camera_stats(camera_fps=0.0),
            record_enabled=False,
            recording=None,
            stream=None,
            uptime_seconds=120,
        )
        self.assertEqual(post_status, "problem")
        self.assertEqual(post_reasons, ["offline"])
        self.assertEqual(len(post_issues), 1)


class TestDetectorClassification(unittest.TestCase):
    def test_absolute_inference_boundaries(self):
        status_50, issues_50 = classify_detector(
            "coral",
            inference_ms=50.0,
            baseline_ms=None,
            load_percent=20.0,
            stuck_since=None,
            has_stuck_notice=False,
            uptime_seconds=600,
        )
        self.assertEqual(status_50, "ok")
        self.assertEqual(issues_50, [])

        status_501, issues_501 = classify_detector(
            "coral",
            inference_ms=50.1,
            baseline_ms=None,
            load_percent=20.0,
            stuck_since=None,
            has_stuck_notice=False,
            uptime_seconds=600,
        )
        self.assertEqual(status_501, "warning")
        self.assertEqual(issues_501[0]["code"], "detector_slow")
        self.assertEqual(issues_501[0]["severity"], "warning")

        status_100, issues_100 = classify_detector(
            "coral",
            inference_ms=100.0,
            baseline_ms=None,
            load_percent=20.0,
            stuck_since=None,
            has_stuck_notice=False,
            uptime_seconds=600,
        )
        self.assertEqual(status_100, "warning")
        self.assertEqual(issues_100[0]["severity"], "warning")

        status_1001, issues_1001 = classify_detector(
            "coral",
            inference_ms=100.1,
            baseline_ms=None,
            load_percent=20.0,
            stuck_since=None,
            has_stuck_notice=False,
            uptime_seconds=600,
        )
        self.assertEqual(status_1001, "problem")
        self.assertEqual(issues_1001[0]["severity"], "problem")

    def test_baseline_warning_ratio_and_10ms_floor(self):
        # 17.9 > 1.5 * 8 (12) but delta is 9.9 ms (< 10 ms floor) -> ok.
        status_ok, issues_ok = classify_detector(
            "coral",
            inference_ms=17.9,
            baseline_ms=8.0,
            load_percent=10.0,
            stuck_since=None,
            has_stuck_notice=False,
            uptime_seconds=600,
        )
        self.assertEqual(status_ok, "ok")
        self.assertEqual(issues_ok, [])

        # 18.0 > 12 and delta is 10.0 ms (>= 10 ms floor) -> warning.
        status_warn, issues_warn = classify_detector(
            "coral",
            inference_ms=18.0,
            baseline_ms=8.0,
            load_percent=10.0,
            stuck_since=None,
            has_stuck_notice=False,
            uptime_seconds=600,
        )
        self.assertEqual(status_warn, "warning")
        self.assertEqual(issues_warn[0]["code"], "detector_slow")
        self.assertEqual(issues_warn[0]["severity"], "warning")

        # Baseline 20: 30.0 is exactly 1.5x (strict >) -> ok; 30.1 -> warning.
        self.assertEqual(
            classify_detector(
                "gpu",
                inference_ms=30.0,
                baseline_ms=20.0,
                load_percent=10.0,
                stuck_since=None,
                has_stuck_notice=False,
                uptime_seconds=600,
            )[0],
            "ok",
        )
        self.assertEqual(
            classify_detector(
                "gpu",
                inference_ms=30.1,
                baseline_ms=20.0,
                load_percent=10.0,
                stuck_since=None,
                has_stuck_notice=False,
                uptime_seconds=600,
            )[0],
            "warning",
        )

    def test_baseline_problem_ratio_and_50ms_floor(self):
        # Baseline 10: 50.0 is > 3x (30) but not > 50 floor -> warning only.
        status_50, issues_50 = classify_detector(
            "coral",
            inference_ms=50.0,
            baseline_ms=10.0,
            load_percent=10.0,
            stuck_since=None,
            has_stuck_notice=False,
            uptime_seconds=600,
        )
        self.assertEqual(status_50, "warning")
        self.assertEqual(issues_50[0]["severity"], "warning")

        # 50.1 is > 3x (30) and > 50 floor -> problem.
        status_501, issues_501 = classify_detector(
            "coral",
            inference_ms=50.1,
            baseline_ms=10.0,
            load_percent=10.0,
            stuck_since=None,
            has_stuck_notice=False,
            uptime_seconds=600,
        )
        self.assertEqual(status_501, "problem")
        self.assertEqual(issues_501[0]["severity"], "problem")

        # Baseline 20: 60.0 is not > 3x (60) -> warning (> 50); 60.1 -> problem.
        self.assertEqual(
            classify_detector(
                "gpu",
                inference_ms=60.0,
                baseline_ms=20.0,
                load_percent=10.0,
                stuck_since=None,
                has_stuck_notice=False,
                uptime_seconds=600,
            )[0],
            "warning",
        )
        self.assertEqual(
            classify_detector(
                "gpu",
                inference_ms=60.1,
                baseline_ms=20.0,
                load_percent=10.0,
                stuck_since=None,
                has_stuck_notice=False,
                uptime_seconds=600,
            )[0],
            "problem",
        )

    def test_detector_load_boundary(self):
        self.assertEqual(
            classify_detector(
                "coral",
                inference_ms=10.0,
                baseline_ms=None,
                load_percent=80.0,
                stuck_since=None,
                has_stuck_notice=False,
                uptime_seconds=600,
            )[0],
            "ok",
        )
        status, issues = classify_detector(
            "coral",
            inference_ms=10.0,
            baseline_ms=None,
            load_percent=80.1,
            stuck_since=None,
            has_stuck_notice=False,
            uptime_seconds=600,
        )
        self.assertEqual(status, "warning")
        self.assertEqual(issues[0]["code"], "detector_high_load")
        self.assertEqual(issues[0]["limit"], 80.0)

    def test_detector_stuck_notice(self):
        status, issues = classify_detector(
            "coral",
            inference_ms=10.0,
            baseline_ms=None,
            load_percent=10.0,
            stuck_since=NOW - 45,
            has_stuck_notice=True,
            uptime_seconds=600,
        )
        self.assertEqual(status, "problem")
        self.assertEqual(issues[0]["code"], "detector_stuck")
        self.assertEqual(issues[0]["since"], NOW - 45)

    def test_compute_detector_baselines_requires_one_hour(self):
        # 3 buckets of 900s = 45 min -> under 1 hour -> empty.
        short_samples = [
            {
                "service": {"last_updated": NOW - i * 900},
                "detectors": {"coral": {"inference_speed": 10.0 + i}},
            }
            for i in range(3)
        ]
        self.assertEqual(
            compute_detector_baselines(short_samples, resolution_seconds=900), {}
        )

        # Single coarse 7200s bucket cannot prove 1 hour -> empty.
        single_coarse = [
            {
                "service": {"last_updated": NOW},
                "detectors": {"coral": {"inference_speed": 10.0}},
            }
        ]
        self.assertEqual(
            compute_detector_baselines(single_coarse, resolution_seconds=7200), {}
        )

        # 4 buckets of 900s = 1 hour -> median of [8, 9, 10, 50] is 9.5.
        speeds = [8.0, 9.0, 10.0, 50.0]
        full_samples = [
            {
                "service": {"last_updated": NOW - (3 - i) * 900},
                "detectors": {"coral": {"inference_speed": speed}},
            }
            for i, speed in enumerate(speeds)
        ]
        self.assertEqual(
            compute_detector_baselines(full_samples, resolution_seconds=900),
            {"coral": 9.5},
        )


class TestSystemAndStorageClassification(unittest.TestCase):
    def test_cpu_and_memory_boundaries(self):
        self.assertEqual(classify_system_resources(84.9, 84.9), [])

        warn = classify_system_resources(85.0, 94.9)
        self.assertEqual(
            [(i["code"], i["severity"]) for i in warn],
            [
                ("system_cpu_high", "warning"),
                ("system_mem_high", "warning"),
            ],
        )

        prob = classify_system_resources(95.0, 95.0)
        self.assertEqual(
            [(i["code"], i["severity"]) for i in prob],
            [
                ("system_cpu_high", "problem"),
                ("system_mem_high", "problem"),
            ],
        )

    def test_storage_capacity_and_retention_boundaries(self):
        # Full disk with plenty of capacity is healthy.
        self.assertEqual(
            classify_storage(
                {
                    "retention_unmet": False,
                    "days_capacity": 7.0,
                    "days_configured": 7.0,
                },
                {"total_mb": 208.0, "min_mb": 208.0, "ok": True},
            ),
            [],
        )

        # Under configured days (6.99 < 7.0) -> warning.
        below = classify_storage(
            {
                "retention_unmet": False,
                "days_capacity": 6.99,
                "days_configured": 7.0,
            },
            None,
        )
        self.assertEqual(
            [(i["code"], i["severity"]) for i in below],
            [("storage_below_retention", "warning")],
        )

        # Exactly 1.0 day with 7 configured -> warning, not problem.
        at_one = classify_storage(
            {
                "retention_unmet": False,
                "days_capacity": 1.0,
                "days_configured": 7.0,
            },
            None,
        )
        self.assertEqual(
            [(i["code"], i["severity"]) for i in at_one],
            [("storage_below_retention", "warning")],
        )

        # Under 1 day (0.99) -> problem storage_low.
        critical = classify_storage(
            {
                "retention_unmet": False,
                "days_capacity": 0.99,
                "days_configured": 7.0,
            },
            None,
        )
        self.assertEqual(
            [(i["code"], i["severity"]) for i in critical],
            [("storage_low", "problem")],
        )

        # retention_unmet -> problem.
        unmet = classify_storage(
            {
                "retention_unmet": True,
                "days_capacity": 5.0,
                "days_configured": 7.0,
            },
            None,
        )
        self.assertEqual(
            [(i["code"], i["severity"]) for i in unmet],
            [("retention_unmet", "problem")],
        )

        # shm ok == False -> warning.
        shm_bad = classify_storage(
            None,
            {"total_mb": 64.0, "min_mb": 208.0, "ok": False},
        )
        self.assertEqual(
            [(i["code"], i["severity"]) for i in shm_bad],
            [("shm_too_low", "warning")],
        )

    def test_configured_retention_days(self):
        self.assertIsNone(configured_retention_days([]))
        self.assertIsNone(
            configured_retention_days(
                [{"enabled": False, "continuous_days": 30, "motion_days": 30}]
            )
        )
        # Event-only retention (continuous and motion 0) yields None even if
        # alert/detection retention keys are passed.
        self.assertIsNone(
            configured_retention_days(
                [
                    {
                        "enabled": True,
                        "continuous_days": 0,
                        "motion_days": 0,
                        "alert_days": 10,
                        "detection_days": 10,
                    }
                ]
            )
        )
        days = configured_retention_days(
            [
                {
                    "enabled": True,
                    "continuous_days": 7,
                    "motion_days": 3,
                    "sub_enabled": True,
                    "sub_continuous_days": 14,
                    "sub_motion_days": 0,
                },
                {
                    "enabled": True,
                    "continuous_days": 3,
                    "motion_days": 10,
                    "sub_enabled": False,
                    "sub_continuous_days": 90,
                    "sub_motion_days": 90,
                },
            ]
        )
        self.assertEqual(days, 14.0)

        # With days_configured=None (event-only), below-retention never fires,
        # while days_capacity < 1 and retention_unmet still fire.
        self.assertEqual(
            classify_storage(
                {
                    "retention_unmet": False,
                    "days_capacity": 3.5,
                    "days_configured": None,
                },
                None,
            ),
            [],
        )
        self.assertEqual(
            [
                i["code"]
                for i in classify_storage(
                    {
                        "retention_unmet": False,
                        "days_capacity": 0.5,
                        "days_configured": None,
                    },
                    None,
                )
            ],
            ["storage_low"],
        )


class TestBuildAppHealth(unittest.TestCase):
    def test_stale_stats_boundary(self):
        fresh = build_app_health(
            now=NOW,
            role="admin",
            cameras_config=_base_cameras_config(),
            stats=_base_stats(last_updated=NOW - 60),
        )
        self.assertEqual(fresh["stats_age_seconds"], 60.0)
        self.assertEqual(fresh["verdict"]["status"], "ok")

        stale = build_app_health(
            now=NOW,
            role="admin",
            cameras_config=_base_cameras_config(),
            stats=_base_stats(last_updated=NOW - 61),
        )
        self.assertEqual(stale["stats_age_seconds"], 61.0)
        self.assertEqual(stale["verdict"]["status"], "unknown")
        self.assertIn("stats_stale", [i["code"] for i in stale["verdict"]["issues"]])

    def test_startup_grace_verdict_is_starting(self):
        # During startup grace (< 120s), camera faults, system CPU/mem spikes,
        # detector_slow, and detector load are all suppressed.
        result = build_app_health(
            now=NOW,
            role="admin",
            cameras_config=_base_cameras_config(),
            stats=_base_stats(
                uptime=60,
                cpu="98.0",
                mem="97.0",
                cameras={"front": _camera_stats(camera_fps=0.0, detection_fps=20.0)},
                detectors={
                    "openvino:GPU": {
                        "inference_speed": 250.0,
                        "pid": 101,
                        "cpu": "90.0",
                        "mem": "2.0",
                    }
                },
            ),
        )
        self.assertEqual(result["verdict"]["status"], "starting")
        self.assertEqual(result["verdict"]["issues"], [])
        self.assertEqual(result["cameras"]["front"]["status"], "starting")
        self.assertEqual(result["detectors"]["openvino:GPU"]["status"], "starting")

        # detector_stuck notices still count during startup grace.
        stuck = build_app_health(
            now=NOW,
            role="admin",
            cameras_config=_base_cameras_config(),
            stats=_base_stats(uptime=60),
            notices=[
                {
                    "kind": "detector_stuck",
                    "scope": "openvino:GPU",
                    "first_seen": NOW - 30,
                }
            ],
        )
        self.assertEqual(stuck["verdict"]["status"], "problem")
        self.assertEqual(
            [i["code"] for i in stuck["verdict"]["issues"]], ["detector_stuck"]
        )
        self.assertEqual(stuck["detectors"]["openvino:GPU"]["status"], "problem")

        # At uptime == 120s, grace is over and CPU/mem/detector faults fire.
        after_grace = build_app_health(
            now=NOW,
            role="admin",
            cameras_config=_base_cameras_config(),
            stats=_base_stats(
                uptime=120,
                cpu="96.0",
                mem="96.0",
                cameras={"front": _camera_stats(camera_fps=5.0, detection_fps=10.0)},
                detectors={
                    "openvino:GPU": {
                        "inference_speed": 150.0,
                        "pid": 101,
                        "cpu": "90.0",
                        "mem": "2.0",
                    }
                },
            ),
        )
        self.assertEqual(after_grace["verdict"]["status"], "problem")
        codes = {i["code"] for i in after_grace["verdict"]["issues"]}
        self.assertTrue(
            {
                "system_cpu_high",
                "system_mem_high",
                "detector_slow",
                "detector_high_load",
            }.issubset(codes)
        )

    def test_camera_missing_from_stats_is_unknown_without_issue(self):
        cams_cfg = {
            **_base_cameras_config(),
            "back": {
                "enabled": True,
                "expected_fps": 5.0,
                "detect_enabled": True,
                "record_enabled": False,
                "audio_enabled": False,
            },
        }
        result = build_app_health(
            now=NOW,
            role="admin",
            cameras_config=cams_cfg,
            stats=_base_stats(uptime=300, cameras={"front": _camera_stats()}),
        )
        self.assertEqual(result["cameras"]["back"]["status"], "unknown")
        self.assertEqual(result["cameras"]["back"]["reasons"], ["no_stats"])
        self.assertEqual(result["verdict"]["status"], "ok")
        self.assertEqual(result["verdict"]["issues"], [])

    def test_updates_never_affect_verdict(self):
        result = build_app_health(
            now=NOW,
            role="admin",
            cameras_config=_base_cameras_config(),
            stats=_base_stats(),
            updates={
                "status": "available",
                "latest_tag": "fork/0.18.5-20261215.1",
                "newer_count": 3,
            },
            notices=[
                {
                    "kind": "update_available",
                    "severity": "info",
                    "scope": "0.18.5",
                    "first_seen": NOW - 100,
                }
            ],
        )
        self.assertEqual(result["verdict"]["status"], "ok")
        self.assertEqual(result["verdict"]["issues"], [])
        self.assertEqual(
            result["service"]["update"],
            {
                "status": "available",
                "latest_tag": "fork/0.18.5-20261215.1",
                "newer_count": 3,
            },
        )

    def test_sort_order_and_cap_20(self):
        cams_cfg: dict[str, dict[str, Any]] = {}
        cams_stats: dict[str, dict[str, Any]] = {}
        # 12 offline cameras (problem) + 13 restarting cameras (warning) = 25 issues.
        for idx in range(12):
            name = f"prob_{idx:02d}"
            cams_cfg[name] = {
                "enabled": True,
                "expected_fps": 5.0,
                "detect_enabled": True,
                "record_enabled": False,
                "audio_enabled": False,
            }
            cams_stats[name] = _camera_stats(camera_fps=0.0)
        for idx in range(13):
            name = f"warn_{idx:02d}"
            cams_cfg[name] = {
                "enabled": True,
                "expected_fps": 5.0,
                "detect_enabled": True,
                "record_enabled": False,
                "audio_enabled": False,
            }
            cams_stats[name] = _camera_stats(restarts_24h=8)
        cams_cfg["disabled_cam"] = {
            "enabled": False,
            "expected_fps": 5.0,
            "detect_enabled": False,
            "record_enabled": False,
            "audio_enabled": False,
        }
        cams_cfg["ok_cam"] = {
            "enabled": True,
            "expected_fps": 5.0,
            "detect_enabled": True,
            "record_enabled": False,
            "audio_enabled": False,
        }
        cams_stats["ok_cam"] = _camera_stats()

        result = build_app_health(
            now=NOW,
            role="admin",
            cameras_config=cams_cfg,
            stats=_base_stats(cameras=cams_stats),
        )
        verdict = result["verdict"]
        self.assertEqual(verdict["status"], "problem")
        self.assertEqual(verdict["counts"], {"problem": 12, "warning": 13})
        self.assertEqual(len(verdict["issues"]), 20)
        # All 12 problems come before the 8 remaining warnings.
        severities = [i["severity"] for i in verdict["issues"]]
        self.assertEqual(severities[:12], ["problem"] * 12)
        self.assertEqual(severities[12:], ["warning"] * 8)

        # Camera map is ordered: problems, warnings, ok, disabled.
        cam_statuses = [c["status"] for c in result["cameras"].values()]
        self.assertEqual(cam_statuses[:12], ["problem"] * 12)
        self.assertEqual(cam_statuses[12:25], ["warning"] * 13)
        self.assertEqual(cam_statuses[25], "ok")
        self.assertEqual(cam_statuses[26], "disabled")

    def test_viewer_redaction_and_scoping(self):
        cams_cfg = {
            "front": {
                "enabled": True,
                "expected_fps": 5.0,
                "detect_enabled": True,
                "record_enabled": True,
                "audio_enabled": False,
            },
            "back": {
                "enabled": True,
                "expected_fps": 5.0,
                "detect_enabled": True,
                "record_enabled": True,
                "audio_enabled": False,
            },
        }
        stats = _base_stats(
            cameras={
                "front": _camera_stats(camera_fps=5.0),
                "back": _camera_stats(camera_fps=0.0),
            }
        )
        pings = {
            "front": {"reachable": True, "ms": 3.5, "loss": 0.0},
            "back": {"reachable": False, "ms": None, "loss": 1.0},
        }
        usages = {
            "front": {"usage": 1000.0, "bandwidth": 50.0},
            "back": {"usage": 2000.0, "bandwidth": 100.0},
        }
        notices = [
            {
                "kind": "failed_login",
                "severity": "warning",
                "scope": "admin",
                "first_seen": NOW - 60,
                "count": 4,
            }
        ]

        admin = build_app_health(
            now=NOW,
            role="admin",
            cameras_config=cams_cfg,
            stats=stats,
            pings=pings,
            storage_usages=usages,
            notices=notices,
        )
        self.assertEqual(admin["role"], "admin")
        self.assertFalse(admin["limited"])
        self.assertEqual(set(admin["cameras"]), {"front", "back"})
        self.assertEqual(admin["cameras"]["front"]["cpu_percent"], 2.0)
        self.assertEqual(
            admin["cameras"]["front"]["storage"],
            {"used_mb": 1000.0, "mb_per_hour": 50.0},
        )
        self.assertEqual(admin["cameras"]["front"]["ping"]["ms"], 3.5)
        self.assertIsNotNone(admin["system"]["processes"])
        self.assertEqual(admin["verdict"]["status"], "problem")
        self.assertIn("failed_login", [i["code"] for i in admin["verdict"]["issues"]])

        viewer = build_app_health(
            now=NOW,
            role="viewer",
            allowed_cameras=["front"],
            cameras_config=cams_cfg,
            stats=stats,
            pings=pings,
            storage_usages=usages,
            notices=notices,
        )
        self.assertEqual(viewer["role"], "viewer")
        self.assertTrue(viewer["limited"])
        self.assertEqual(set(viewer["cameras"]), {"front"})
        self.assertIsNone(viewer["cameras"]["front"]["cpu_percent"])
        self.assertIsNone(viewer["cameras"]["front"]["storage"])
        self.assertEqual(
            viewer["cameras"]["front"]["ping"],
            {"reachable": True, "ms": None, "loss": 0.0},
        )
        self.assertIsNone(viewer["system"]["processes"])
        # Whole-system CPU, mem, disk totals, and detector speed remain visible.
        self.assertEqual(viewer["system"]["cpu_percent"], 20.0)
        self.assertEqual(viewer["system"]["mem_percent"], 40.0)
        self.assertIsNotNone(viewer["storage"]["recordings"]["total_mb"])
        self.assertEqual(viewer["detectors"]["openvino:GPU"]["inference_ms"], 10.0)
        # Hidden camera problem and login warning are stripped, so viewer sees ok.
        self.assertEqual(viewer["verdict"]["status"], "ok")
        self.assertEqual(viewer["verdict"]["issues"], [])

    def test_each_null_block(self):
        # 1. stats is None
        no_stats = build_app_health(
            now=NOW,
            role="admin",
            cameras_config=_base_cameras_config(),
            stats=None,
            unavailable=["stats"],
        )
        self.assertEqual(no_stats["verdict"]["status"], "unknown")
        self.assertIsNone(no_stats["stats_age_seconds"])
        self.assertIsNone(no_stats["service"]["uptime_seconds"])
        self.assertIsNone(no_stats["detectors"])
        self.assertIsNone(no_stats["system"]["cpu_percent"])
        self.assertIsNone(no_stats["system"]["gpus"])
        self.assertIsNone(no_stats["system"]["processes"])
        self.assertIsNone(no_stats["storage"]["recordings"])
        self.assertIsNone(no_stats["storage"]["shm"])
        self.assertEqual(no_stats["cameras"]["front"]["status"], "unknown")
        self.assertEqual(no_stats["unavailable"], ["stats"])

        # 2. All optional sub-readers None while stats is present.
        minimal = build_app_health(
            now=NOW,
            role="admin",
            cameras_config=_base_cameras_config(),
            stats=_base_stats(),
            camera_history=None,
            recording_health=None,
            go2rtc=None,
            pings=None,
            storage_usages=None,
            notices=None,
            updates=None,
            detector_baselines=None,
            oldest_recording=None,
            unavailable=[
                "camera_history",
                "recording_health",
                "go2rtc",
                "ping",
                "storage_usages",
                "notices",
                "updates",
                "system_history",
                "oldest_recording",
            ],
        )
        self.assertEqual(minimal["verdict"]["status"], "ok")
        cam = minimal["cameras"]["front"]
        self.assertIsNone(cam["uptime_24h_percent"])
        self.assertIsNone(cam["states_24h"])
        self.assertIsNone(cam["recording"])
        self.assertIsNone(cam["stream"])
        self.assertIsNone(cam["ping"])
        self.assertIsNone(cam["storage"])
        self.assertIsNone(minimal["service"]["update"])
        self.assertIsNone(minimal["service"]["restarts_24h"])
        self.assertIsNone(minimal["system"]["go2rtc"])
        self.assertIsNone(minimal["detectors"]["openvino:GPU"]["baseline_ms"])
        self.assertIsNone(minimal["storage"]["recordings"]["mb_per_hour"])
        self.assertIsNone(minimal["storage"]["recordings"]["days_capacity"])
        self.assertIsNone(minimal["storage"]["recordings"]["oldest_recording"])
        self.assertEqual(len(minimal["unavailable"]), 9)

    def test_go2rtc_down_is_problem(self):
        result = build_app_health(
            now=NOW,
            role="admin",
            cameras_config=_base_cameras_config(),
            stats=_base_stats(),
            go2rtc={"available": False, "updated": NOW, "cameras": {}},
        )
        self.assertEqual(result["system"]["go2rtc"], {"available": False})
        self.assertEqual(result["verdict"]["status"], "problem")
        self.assertIn(
            "go2rtc_unavailable", [i["code"] for i in result["verdict"]["issues"]]
        )

    def test_audio_dbfs_null_when_audio_disabled(self):
        cams_cfg = {
            "front": {
                "enabled": True,
                "expected_fps": 5.0,
                "detect_enabled": True,
                "record_enabled": False,
                "audio_enabled": False,
            },
            "back": {
                "enabled": True,
                "expected_fps": 5.0,
                "detect_enabled": True,
                "record_enabled": False,
                "audio_enabled": True,
            },
        }
        result = build_app_health(
            now=NOW,
            role="admin",
            cameras_config=cams_cfg,
            stats=_base_stats(
                cameras={
                    "front": _camera_stats(audio_dBFS=-35.0),
                    "back": _camera_stats(audio_dBFS=-48.2),
                }
            ),
        )
        self.assertIsNone(result["cameras"]["front"]["audio_dbfs"])
        self.assertEqual(result["cameras"]["back"]["audio_dbfs"], -48.2)

    def test_detector_load_calculation(self):
        # Total detection_fps = 10 + 6 = 16; 2 detectors at 100ms -> 16*100/10/2 = 80.0%.
        # Bump one camera to 10.1 -> 16.1*100/10/2 = 80.5% -> warning!
        stats = _base_stats(
            cameras={
                "front": _camera_stats(detection_fps=10.1),
                "back": _camera_stats(detection_fps=6.0),
            },
            detectors={
                "cpu:0": {"inference_speed": 100.0, "pid": 1, "cpu": "50", "mem": "2"},
                "cpu:1": {"inference_speed": 100.0, "pid": 2, "cpu": "50", "mem": "2"},
            },
        )
        result = build_app_health(
            now=NOW,
            role="admin",
            stats=stats,
        )
        self.assertEqual(result["detectors"]["cpu:0"]["load_percent"], 80.5)
        self.assertEqual(result["detectors"]["cpu:0"]["type"], "cpu")
        self.assertIn(
            "detector_high_load", [i["code"] for i in result["verdict"]["issues"]]
        )


class TestAppHealthCache(unittest.TestCase):
    def test_cache_keys_and_expiration(self):
        now = [100.0]
        cache = AppHealthCache(ttl_seconds=5.0, clock=lambda: now[0])
        admin_key = AppHealthCache.key_for("admin", ["front"])
        viewer_a = AppHealthCache.key_for("viewer", ["back", "front"])
        viewer_a_reordered = AppHealthCache.key_for("viewer", ["front", "back"])
        viewer_b = AppHealthCache.key_for("viewer", ["front"])

        self.assertEqual(viewer_a, viewer_a_reordered)
        self.assertNotEqual(admin_key, viewer_a)
        self.assertNotEqual(viewer_a, viewer_b)

        cache.set(admin_key, {"role": "admin"})
        cache.set(viewer_a, {"role": "viewer", "set": "ab"})
        self.assertEqual(cache.get(admin_key), {"role": "admin"})
        self.assertEqual(cache.get(viewer_a_reordered), {"role": "viewer", "set": "ab"})
        self.assertIsNone(cache.get(viewer_b))

        now[0] += 4.9
        self.assertIsNotNone(cache.get(admin_key))

        now[0] += 0.2
        self.assertIsNone(cache.get(admin_key))

    def test_cache_eviction_and_clear(self):
        now = [10.0]
        cache = AppHealthCache(ttl_seconds=5.0, clock=lambda: now[0], max_entries=2)
        k1 = AppHealthCache.key_for("viewer", ["a"])
        k2 = AppHealthCache.key_for("viewer", ["b"])
        k3 = AppHealthCache.key_for("viewer", ["c"])

        cache.set(k1, {"n": 1})
        now[0] += 1.0
        cache.set(k2, {"n": 2})
        now[0] += 1.0
        cache.set(k3, {"n": 3})

        # k1 was oldest and should be evicted.
        self.assertIsNone(cache.get(k1))
        self.assertEqual(cache.get(k2), {"n": 2})
        self.assertEqual(cache.get(k3), {"n": 3})

        cache.clear()
        self.assertIsNone(cache.get(k2))

    def test_slow_reader_cache_ttl(self):
        now = [500.0]
        slow = SlowReaderCache(ttl_seconds=60.0, clock=lambda: now[0])
        self.assertEqual(slow.get("storage_usages"), (False, None))

        slow.set("storage_usages", {"front": {"usage": 100.0}})
        self.assertEqual(
            slow.get("storage_usages"), (True, {"front": {"usage": 100.0}})
        )

        now[0] += 59.9
        self.assertEqual(slow.get("storage_usages")[0], True)

        now[0] += 0.2
        self.assertEqual(slow.get("storage_usages"), (False, None))


class TestAppHealthHelpersAndEdgeCases(unittest.TestCase):
    def test_parse_float_variants(self):
        from frigate.fork.app_health import parse_float

        self.assertIsNone(parse_float(True))
        self.assertIsNone(parse_float(None))
        self.assertIsNone(parse_float(""))
        self.assertIsNone(parse_float("-%"))
        self.assertIsNone(parse_float(float("nan")))
        self.assertIsNone(parse_float(float("inf")))
        self.assertIsNone(parse_float([]))
        self.assertEqual(parse_float("55°C"), 55.0)
        self.assertEqual(parse_float("42 C"), 42.0)
        self.assertEqual(parse_float("12.5%"), 12.5)

    def test_replay_cameras_and_disabled_notices_ignored(self):
        cams_cfg = {
            "front": {
                "enabled": True,
                "expected_fps": 5.0,
                "detect_enabled": True,
                "record_enabled": True,
                "audio_enabled": False,
            },
            "garage": {
                "enabled": False,
                "expected_fps": 5.0,
                "detect_enabled": False,
                "record_enabled": False,
                "audio_enabled": False,
            },
            "_replay_front": {
                "enabled": True,
                "expected_fps": 5.0,
                "detect_enabled": True,
                "record_enabled": False,
                "audio_enabled": False,
            },
        }
        stats = _base_stats(
            cameras={
                "front": _camera_stats(),
                "_replay_front": _camera_stats(camera_fps=0.0),
            }
        )
        notices = [
            {
                "kind": "recording_video_integrity",
                "scope": "garage",
                "first_seen": NOW - 60,
                "count": 1,
            },
            {
                "kind": "recording_video_integrity",
                "scope": "front",
                "first_seen": NOW - 30,
                "count": 2,
            },
            {
                "kind": "model_download_failed",
                "scope": "yolo",
                "first_seen": NOW - 120,
                "count": 1,
            },
            {
                "kind": "detector_stuck",
                "scope": "missing_det",
                "first_seen": NOW - 10,
                "count": 1,
            },
        ]
        result = build_app_health(
            now=NOW,
            role="admin",
            cameras_config=cams_cfg,
            stats=stats,
            notices=notices,
            updates={"status": "disabled", "latest_tag": None, "newer_count": 0},
            # Configured but absent from stats: its stuck notice still counts.
            detector_types={"missing_det": "cpu"},
        )
        self.assertNotIn("_replay_front", result["cameras"])
        self.assertIsNone(result["service"]["update"])
        issue_pairs = [(i["code"], i["scope"]) for i in result["verdict"]["issues"]]
        self.assertIn(("recording_video_integrity", "front"), issue_pairs)
        self.assertNotIn(("recording_video_integrity", "garage"), issue_pairs)
        self.assertIn(("model_download_failed", "yolo"), issue_pairs)
        self.assertIn(("detector_stuck", "missing_det"), issue_pairs)

    def test_storage_days_capacity_and_zero_sample_history(self):
        result = build_app_health(
            now=NOW,
            role="admin",
            cameras_config=_base_cameras_config(),
            stats=_base_stats(rec_free_mb=2400.0, shm_total=64.0, shm_min=208.0),
            camera_history={
                "cameras": {
                    "front": {"uptime": 100.0, "samples": 0, "states": ["none"] * 24}
                }
            },
            storage_usages={"front": {"usage": 2400.0, "bandwidth": 100.0}},
            days_configured=7.0,
            oldest_recording=NOW - 3600,
        )
        # (2400 + 2400) / (100 * 24) = 2.0 days < 7.0 configured -> warning.
        rec = result["storage"]["recordings"]
        self.assertEqual(rec["mb_per_hour"], 100.0)
        self.assertEqual(rec["days_capacity"], 2.0)
        self.assertEqual(rec["oldest_recording"], NOW - 3600)
        self.assertFalse(result["storage"]["shm"]["ok"])
        self.assertIsNone(result["cameras"]["front"]["uptime_24h_percent"])
        self.assertEqual(len(result["cameras"]["front"]["states_24h"]), 24)
        codes = {i["code"] for i in result["verdict"]["issues"]}
        self.assertEqual(codes, {"storage_below_retention", "shm_too_low"})

    def test_old_and_orphaned_notices_do_not_feed_the_summary(self):
        day = 86400
        notices = [
            # Stuck notice for a detector no longer in the config.
            {
                "id": "detector_stuck:onnx",
                "kind": "detector_stuck",
                "scope": "onnx",
                "first_seen": NOW - 50 * day,
                "last_seen": NOW - 50 * day,
            },
            # Camera notice last seen a month ago.
            {
                "id": "recording_video_integrity:front",
                "kind": "recording_video_integrity",
                "scope": "front",
                "first_seen": NOW - 35 * day,
                "last_seen": NOW - 31 * day,
                "count": 3,
            },
            # Camera notice still recurring: first seen long ago, seen today.
            {
                "id": "recording_audio_integrity:front",
                "kind": "recording_audio_integrity",
                "scope": "front",
                "first_seen": NOW - 35 * day,
                "last_seen": NOW - 600,
                "count": 300,
            },
            # Fresh notice for a camera removed from the config.
            {
                "id": "recording_video_integrity:gone",
                "kind": "recording_video_integrity",
                "scope": "gone",
                "first_seen": NOW - 600,
                "last_seen": NOW - 60,
            },
            # System notice just past the window.
            {
                "id": "object_processing_behind",
                "kind": "object_processing_behind",
                "scope": None,
                "first_seen": NOW - 2 * day,
                "last_seen": NOW - day - 1,
            },
        ]
        result = build_app_health(
            now=NOW,
            role="admin",
            cameras_config=_base_cameras_config(),
            stats=_base_stats(),
            notices=notices,
            detector_types={"openvino:GPU": "openvino"},
        )
        keys = [(i["code"], i["scope"]) for i in result["verdict"]["issues"]]
        self.assertEqual(keys, [("recording_audio_integrity", "front")])
        self.assertEqual(result["verdict"]["status"], "warning")
        self.assertEqual(result["detectors"]["openvino:GPU"]["status"], "ok")

        # Exactly at the window edge the notice still counts.
        edge = build_app_health(
            now=NOW,
            role="admin",
            cameras_config=_base_cameras_config(),
            stats=_base_stats(),
            notices=[{**notices[4], "last_seen": NOW - day}],
        )
        self.assertEqual(
            [i["code"] for i in edge["verdict"]["issues"]],
            ["object_processing_behind"],
        )

    def test_stuck_notice_ages_out_and_running_detectors_count(self):
        day = 86400
        old_stuck = {
            "id": "detector_stuck:openvino:GPU",
            "kind": "detector_stuck",
            "scope": "openvino:GPU",
            "first_seen": NOW - 3 * day,
            "last_seen": NOW - 3 * day,
        }
        aged = build_app_health(
            now=NOW,
            role="admin",
            cameras_config=_base_cameras_config(),
            stats=_base_stats(),
            notices=[old_stuck],
            detector_types={"openvino:GPU": "openvino"},
        )
        self.assertEqual(aged["verdict"]["status"], "ok")
        self.assertEqual(aged["detectors"]["openvino:GPU"]["status"], "ok")

        # A detector still running under its startup name counts even when the
        # saved config no longer lists it.
        recent = build_app_health(
            now=NOW,
            role="admin",
            cameras_config=_base_cameras_config(),
            stats=_base_stats(),
            notices=[{**old_stuck, "last_seen": NOW - 120}],
            detector_types={"openvino:CPU": "openvino"},
        )
        self.assertEqual(recent["verdict"]["status"], "problem")
        self.assertEqual(recent["detectors"]["openvino:GPU"]["status"], "problem")

    def test_model_download_failure_counts_at_any_age(self):
        result = build_app_health(
            now=NOW,
            role="admin",
            cameras_config=_base_cameras_config(),
            stats=_base_stats(),
            notices=[
                {
                    "id": "model_download_failed:yolo",
                    "kind": "model_download_failed",
                    "scope": "yolo",
                    "first_seen": NOW - 10 * 86400,
                    "last_seen": NOW - 10 * 86400,
                },
                {
                    "id": "failed_login:admin",
                    "kind": "failed_login",
                    "scope": "admin",
                    "first_seen": NOW - 3 * 86400,
                    "last_seen": NOW - 2 * 86400,
                },
            ],
        )
        self.assertEqual(
            [(i["code"], i["scope"]) for i in result["verdict"]["issues"]],
            [("model_download_failed", "yolo")],
        )

    def test_old_processing_behind_counts_only_while_frames_drop(self):
        notice = {
            "id": "object_processing_behind",
            "kind": "object_processing_behind",
            "scope": None,
            "first_seen": NOW - 5 * 86400,
            "last_seen": NOW - 5 * 86400,
        }

        def codes(dropped_pct: float) -> list[str]:
            cam = {**_camera_stats(), "dropped_pct": dropped_pct}
            result = build_app_health(
                now=NOW,
                role="admin",
                cameras_config=_base_cameras_config(),
                stats=_base_stats(cameras={"front": cam}),
                notices=[notice],
            )
            return [i["code"] for i in result["verdict"]["issues"]]

        self.assertEqual(codes(5.0), ["object_processing_behind"])
        self.assertEqual(codes(4.9), [])

    def test_notice_recency_falls_back_to_first_seen(self):
        self.assertTrue(_notice_is_recent({"first_seen": NOW - 3600}, NOW))
        self.assertFalse(_notice_is_recent({"first_seen": NOW - 2 * 86400}, NOW))
        self.assertTrue(_notice_is_recent({}, NOW))
        self.assertTrue(
            _notice_is_recent(
                {"first_seen": NOW - 9 * 86400, "last_seen": NOW - 60}, NOW
            )
        )

    def test_processing_behind_threshold_matches_stats_emitter(self):
        from frigate.stats.emitter import DROPPED_FRAMES_PCT

        self.assertEqual(OBJECT_PROCESSING_BEHIND_DROPPED_PCT, DROPPED_FRAMES_PCT)

    def test_service_restarts_24h_and_notice_ids(self):
        notices = [
            {
                "id": "detector_stuck:openvino:GPU",
                "kind": "detector_stuck",
                "scope": "openvino:GPU",
                "first_seen": NOW - 60,
                "count": 1,
            },
            {
                "id": "detector_stuck:offline_det",
                "kind": "detector_stuck",
                "scope": "offline_det",
                "first_seen": NOW - 50,
                "count": 1,
            },
            {
                "id": "model_download_failed:yolo",
                "kind": "model_download_failed",
                "scope": "yolo",
                "first_seen": NOW - 40,
                "count": 1,
            },
            {
                "id": "failed_login:admin",
                "kind": "failed_login",
                "scope": "admin",
                "first_seen": NOW - 30,
                "count": 3,
            },
            {
                "id": "recording_video_integrity:front",
                "kind": "recording_video_integrity",
                "scope": "front",
                "first_seen": NOW - 20,
                "count": 2,
            },
        ]
        admin = build_app_health(
            now=NOW,
            role="admin",
            cameras_config=_base_cameras_config(),
            stats=_base_stats(cpu="90.0"),
            notices=notices,
            service_restarts_24h=3,
            detector_types={"openvino:GPU": "openvino", "offline_det": "cpu"},
        )
        self.assertEqual(admin["service"]["restarts_24h"], 3)
        by_key = {(i["code"], i["scope"]): i for i in admin["verdict"]["issues"]}
        self.assertEqual(
            by_key[("detector_stuck", "openvino:GPU")]["notice_id"],
            "detector_stuck:openvino:GPU",
        )
        self.assertEqual(
            by_key[("detector_stuck", "offline_det")]["notice_id"],
            "detector_stuck:offline_det",
        )
        self.assertEqual(
            by_key[("model_download_failed", "yolo")]["notice_id"],
            "model_download_failed:yolo",
        )
        self.assertEqual(
            by_key[("failed_login", "admin")]["notice_id"],
            "failed_login:admin",
        )
        self.assertEqual(
            by_key[("recording_video_integrity", "front")]["notice_id"],
            "recording_video_integrity:front",
        )
        # Non-notice issues have notice_id=None.
        self.assertIsNone(by_key[("system_cpu_high", None)]["notice_id"])

        # Viewers never receive notice_id because /notices/acknowledge is admin only.
        viewer = build_app_health(
            now=NOW,
            role="viewer",
            allowed_cameras=["front"],
            cameras_config=_base_cameras_config(),
            stats=_base_stats(),
            notices=notices,
            service_restarts_24h=3,
        )
        self.assertEqual(viewer["service"]["restarts_24h"], 3)
        viewer_by_key = {
            (i["code"], i["scope"]): i for i in viewer["verdict"]["issues"]
        }
        self.assertNotIn(("failed_login", "admin"), viewer_by_key)
        self.assertIsNone(
            viewer_by_key[("detector_stuck", "openvino:GPU")]["notice_id"]
        )
        self.assertIsNone(
            viewer_by_key[("recording_video_integrity", "front")]["notice_id"]
        )
        self.assertIsNone(viewer_by_key[("model_download_failed", "yolo")]["notice_id"])

        # Stats missing still carries notice_id for admin and None for viewer.
        no_stats_admin = build_app_health(
            now=NOW,
            role="admin",
            cameras_config=_base_cameras_config(),
            stats=None,
            notices=[notices[0]],
        )
        stuck_issue = next(
            i
            for i in no_stats_admin["verdict"]["issues"]
            if i["code"] == "detector_stuck"
        )
        self.assertEqual(stuck_issue["notice_id"], "detector_stuck:openvino:GPU")

        no_stats_viewer = build_app_health(
            now=NOW,
            role="viewer",
            allowed_cameras=["front"],
            cameras_config=_base_cameras_config(),
            stats=None,
            notices=[notices[0]],
        )
        stuck_viewer = next(
            i
            for i in no_stats_viewer["verdict"]["issues"]
            if i["code"] == "detector_stuck"
        )
        self.assertIsNone(stuck_viewer["notice_id"])


class TestBuildAppHealthHistory(unittest.TestCase):
    def test_history_ranges_match_system_history_bucket_seconds(self):
        for range_key, (window_s, cell_s) in HISTORY_RANGES.items():
            with self.subTest(range_key=range_key):
                self.assertEqual(bucket_seconds(window_s, HISTORY_MAX_POINTS), cell_s)
                self.assertEqual(window_s % cell_s, 0)
                self.assertLessEqual(window_s // cell_s, HISTORY_MAX_POINTS)

    def test_every_range_is_bounded_to_at_most_48_cells(self):
        # Unaligned timestamp ensures partial leading buckets never produce 49 cells.
        unaligned_now = 1_700_000_517.0
        for range_key, (window_s, cell_s) in HISTORY_RANGES.items():
            # Include 49 buckets spanning before the window to verify truncation.
            end_bucket = int(unaligned_now // cell_s)
            samples = [
                {
                    "service": {"last_updated": (end_bucket - offset) * cell_s},
                    "system": {"cpu": 20.0 + offset, "mem": 40.0},
                    "storage": {"free_mb": 100_000.0},
                    "detectors": {"coral": {"inference_speed": 9.5}},
                }
                for offset in range(52)
            ]
            result = build_app_health_history(
                range_key, now=unaligned_now, samples=samples, status="ok"
            )
            expected_cells = window_s // cell_s
            self.assertLessEqual(expected_cells, HISTORY_MAX_POINTS)
            self.assertEqual(result["status"], "ok")
            self.assertEqual(result["range"], range_key)
            self.assertEqual(result["cell_seconds"], cell_s)
            self.assertEqual(len(result["series"]["system"]["cpu"]), expected_cells)
            self.assertEqual(len(result["series"]["system"]["mem"]), expected_cells)
            self.assertEqual(
                len(result["series"]["storage"]["free_mb"]), expected_cells
            )
            self.assertEqual(
                len(result["series"]["detectors"]["coral"]["inference_ms"]),
                expected_cells,
            )

    def test_gaps_and_old_rows_yield_none_never_zero(self):
        cell_s = HISTORY_RANGES["1h"][1]
        end_bucket = int(NOW // cell_s)
        start_bucket = end_bucket - 30 + 1

        samples = [
            # Old row (no system or storage fields) at cell 0
            {
                "service": {"last_updated": start_bucket * cell_s},
                "detectors": {"cpu": {"inference_speed": 15.0}},
            },
            # Cell 1 intentionally missing (gap -> None across all series)
            # Two samples inside cell 2 averaged together, including valid 0.0 reading
            {
                "service": {"last_updated": (start_bucket + 2) * cell_s},
                "system": {"cpu": 10.0, "mem": 0.0},
                "storage": {"free_mb": 0.0},
                "detectors": {"cpu": {"inference_speed": 12.0}},
            },
            {
                "service": {"last_updated": (start_bucket + 2) * cell_s + 60},
                "system": {"cpu": 20.0, "mem": 0.0},
                "storage": {"free_mb": 0.0},
                "detectors": {"cpu": {"inference_speed": 18.0}},
            },
        ]
        result = build_app_health_history("1h", now=NOW, samples=samples, status="ok")
        cpu = result["series"]["system"]["cpu"]
        mem = result["series"]["system"]["mem"]
        free_mb = result["series"]["storage"]["free_mb"]
        det = result["series"]["detectors"]["cpu"]["inference_ms"]

        self.assertIsNone(cpu[0])
        self.assertIsNone(mem[0])
        self.assertIsNone(free_mb[0])
        self.assertEqual(det[0], 15.0)

        self.assertIsNone(cpu[1])
        self.assertIsNone(mem[1])
        self.assertIsNone(free_mb[1])
        self.assertIsNone(det[1])

        self.assertEqual(cpu[2], 15.0)
        self.assertEqual(mem[2], 0.0)
        self.assertEqual(free_mb[2], 0.0)
        self.assertEqual(det[2], 15.0)

    def test_disabled_and_unavailable_return_empty_series(self):
        for status in ("disabled", "unavailable"):
            result = build_app_health_history("24h", now=NOW, status=status)
            self.assertEqual(result["status"], status)
            self.assertEqual(result["range"], "24h")
            self.assertEqual(result["cell_seconds"], 1800)
            self.assertEqual(
                result["series"],
                {
                    "system": {"cpu": [], "mem": []},
                    "detectors": {},
                    "storage": {"free_mb": []},
                },
            )


class TestAppHealthHistoryCache(unittest.TestCase):
    def test_per_range_ttl_and_clear(self):
        clock = [100.0]
        cache = AppHealthHistoryCache(ttl_seconds=5.0, clock=lambda: clock[0])
        self.assertIsNone(cache.get("24h"))

        payload_24h = {"status": "ok", "range": "24h"}
        payload_1h = {"status": "ok", "range": "1h"}
        cache.set("24h", payload_24h)
        cache.set("1h", payload_1h)

        self.assertIs(cache.get("24h"), payload_24h)
        self.assertIs(cache.get("1h"), payload_1h)
        self.assertIsNone(cache.get("7d"))

        clock[0] += 4.9
        self.assertIs(cache.get("24h"), payload_24h)

        clock[0] += 0.2
        self.assertIsNone(cache.get("24h"))

        cache.set("7d", {"status": "ok", "range": "7d"})
        cache.clear()
        self.assertIsNone(cache.get("7d"))


if __name__ == "__main__":
    unittest.main()
