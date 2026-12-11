"""Fork (I191): pure health classification and summary builder for Frigate Viewer.

All classification functions take plain dicts and scalar values and perform no
I/O, so they can be unit-tested without a running Frigate server or optional
runtime dependencies.
"""

import math
import statistics
import threading
import time
from collections.abc import Callable, Iterable, Mapping
from typing import Any, Literal

# Status thresholds aligned with web/src/lib/fork/camera-health.ts and
# web/src/types/graph.ts.
STARTUP_GRACE_SECONDS = 120.0
STALE_STATS_SECONDS = 60.0
LOW_FPS_RATIO = 0.5
SKIPPED_PCT_WARNING = 50.0
STALLS_PER_HOUR_WARNING = 5
RESTARTS_24H_WARNING = 6
# Notices stay active until someone acknowledges them, so one can describe a
# fault that stopped weeks ago. Only notices seen within this window feed the
# summary; the web System page keeps the full list. The watchdog raises
# detector_stuck again on every stuck cycle, and recording integrity notices
# repeat while the fault lasts, so their last_seen stays fresh while it matters.
NOTICE_RECENT_SECONDS = 86400.0
# model_download_failed is raised once per start and resolved when the model
# downloads, so an active one is current at any age.
_NOTICES_WITHOUT_AGE_LIMIT = frozenset({"model_download_failed"})
# object_processing_behind is raised once per episode and never resolved; an
# old one still counts while the live dropped share stays at the threshold the
# stats emitter uses (DROPPED_FRAMES_PCT in frigate/stats/emitter.py).
OBJECT_PROCESSING_BEHIND_DROPPED_PCT = 5.0
RECORDING_COVERAGE_PROBLEM = 90.0
RECORDING_GAP_WARNING_SECONDS = 60.0
RECORDING_GAP_WARNING_COUNT = 2
DETECTOR_WARNING_MS = 50.0
DETECTOR_PROBLEM_MS = 100.0
DETECTOR_BASELINE_WARNING_RATIO = 1.5
DETECTOR_BASELINE_WARNING_FLOOR_MS = 10.0
DETECTOR_BASELINE_PROBLEM_RATIO = 3.0
DETECTOR_BASELINE_PROBLEM_FLOOR_MS = 50.0
DETECTOR_LOAD_WARNING_PCT = 80.0
SYSTEM_WARNING_PCT = 85.0
SYSTEM_PROBLEM_PCT = 95.0
STORAGE_CRITICAL_DAYS = 1.0
BASELINE_MIN_SECONDS = 3600

MAX_ISSUES = 20
CACHE_SECONDS = 5.0
SLOW_CACHE_SECONDS = 60.0
HISTORY_CACHE_SECONDS = CACHE_SECONDS
HISTORY_MAX_POINTS = 48
MAX_CACHE_ENTRIES = 64
MAX_STREAM_CODECS = 6
DEFAULT_RECORD_DIR = "/media/frigate/recordings"
REPLAY_CAMERA_PREFIX = "_replay_"

VerdictStatus = Literal["ok", "warning", "problem", "starting", "unknown"]
CameraStatus = Literal["ok", "warning", "problem", "starting", "disabled", "unknown"]
DetectorStatus = Literal["ok", "warning", "problem", "starting", "unknown"]
IssueSeverity = Literal["problem", "warning"]
HistoryRange = Literal["1h", "24h", "7d"]
HistoryStatus = Literal["ok", "disabled", "unavailable"]

# (window_seconds, cell_seconds) aligned to system_history.BUCKET_LADDER:
# 1h -> 30 cells of 120 s, 24h -> 48 cells of 1800 s, 7d -> 42 cells of 14400 s.
HISTORY_RANGES: dict[HistoryRange, tuple[int, int]] = {
    "1h": (3600, 120),
    "24h": (86400, 1800),
    "7d": (604800, 14400),
}

_CAMERA_STATUS_ORDER: dict[str, int] = {
    "problem": 0,
    "warning": 1,
    "starting": 2,
    "unknown": 3,
    "ok": 4,
    "disabled": 5,
}

_SEVERITY_ORDER: dict[str, int] = {
    "problem": 0,
    "warning": 1,
}

_CODE_PRIORITY: dict[str, int] = {
    "stats_unavailable": 0,
    "stats_stale": 0,
    "go2rtc_unavailable": 1,
    "retention_unmet": 2,
    "storage_low": 3,
    "detector_stuck": 4,
    "detector_slow": 5,
    "offline": 6,
    "recording_gaps": 7,
    "system_cpu_high": 8,
    "system_mem_high": 9,
    "model_download_failed": 10,
    "storage_below_retention": 11,
    "shm_too_low": 12,
    "detector_high_load": 13,
    "low_fps": 14,
    "skipping": 15,
    "unstable": 16,
    "restarting": 17,
    "object_processing_behind": 18,
    "recording_video_integrity": 19,
    "recording_audio_integrity": 20,
    "failed_login": 21,
}

# Notices surfaced as health issues. `detector_stuck` is handled alongside
# detectors; `shm_too_low` is derived from storage.shm.ok; `update_available`
# never affects the verdict; `skipped_detections` uses a 5% threshold whereas
# S1 uses 50%.
_SURFACED_NOTICES: dict[str, tuple[IssueSeverity, str]] = {
    "model_download_failed": ("problem", "system"),
    "failed_login": ("warning", "login"),
    "recording_video_integrity": ("warning", "camera"),
    "recording_audio_integrity": ("warning", "camera"),
    "object_processing_behind": ("warning", "system"),
}

# Complete set of issue codes the server health builder can emit (classifier
# codes plus surfaced notice kinds). Exported for cross-client contract tests.
ISSUE_CODES: frozenset[str] = frozenset(_CODE_PRIORITY) | frozenset(_SURFACED_NOTICES)


def parse_float(value: Any) -> float | None:
    """Parse a finite float from a number or string such as '12.5%' or '55 C'."""
    if isinstance(value, bool) or value is None:
        return None
    if isinstance(value, (int, float)):
        result = float(value)
        return result if math.isfinite(result) else None
    if not isinstance(value, str):
        return None
    text = value.strip()
    if not text:
        return None
    for suffix in ("%", "°C", "C"):
        if text.endswith(suffix):
            text = text[: -len(suffix)].strip()
            break
    try:
        result = float(text)
    except ValueError:
        return None
    return result if math.isfinite(result) else None


def parse_int(value: Any) -> int | None:
    """Parse an integer from a numeric or numeric-string value."""
    parsed = parse_float(value)
    return int(parsed) if parsed is not None else None


def make_issue(
    code: str,
    severity: IssueSeverity,
    kind: str,
    scope: str | None = None,
    since: float | None = None,
    value: float | int | str | None = None,
    limit: float | int | str | None = None,
    notice_id: str | None = None,
) -> dict[str, Any]:
    """Construct one issue dictionary matching the S1 contract."""
    return {
        "code": code,
        "severity": severity,
        "kind": kind,
        "scope": scope,
        "since": since,
        "value": value,
        "limit": limit,
        "notice_id": notice_id,
    }


def configured_retention_days(
    camera_records: Iterable[Mapping[str, Any]],
) -> float | None:
    """Return the longest configured continuous/motion retention in days, or None.

    Only continuous and motion recording retention days are considered (plus sub
    stream continuous and motion days when sub recording is enabled). Alert and
    detection clip retention days are intentionally excluded so event-only
    setups do not get false storage_below_retention warnings against raw full
    write-rate capacity.
    """
    longest = 0.0
    for rec in camera_records:
        if not rec.get("enabled"):
            continue
        candidates = [
            parse_float(rec.get("continuous_days")) or 0.0,
            parse_float(rec.get("motion_days")) or 0.0,
        ]
        if rec.get("sub_enabled"):
            candidates.append(parse_float(rec.get("sub_continuous_days")) or 0.0)
            candidates.append(parse_float(rec.get("sub_motion_days")) or 0.0)
        best = max(candidates)
        if best > longest:
            longest = best
    return round(longest, 2) if longest > 0 else None


def compute_detector_baselines(
    samples: Iterable[Any] | None,
    resolution_seconds: int = 60,
) -> dict[str, float]:
    """Compute 7-day median inference_speed per detector from history samples.

    A detector gets a baseline only when history holds at least one hour of
    readings for it; otherwise it is omitted so callers fall back to absolute
    thresholds.
    """
    if samples is None or resolution_seconds <= 0:
        return {}

    readings: dict[str, list[tuple[float | None, float]]] = {}
    for sample in samples:
        if not isinstance(sample, Mapping):
            continue
        service = sample.get("service")
        timestamp = (
            parse_float(service.get("last_updated"))
            if isinstance(service, Mapping)
            else None
        )
        detectors = sample.get("detectors")
        if not isinstance(detectors, Mapping):
            continue
        for name, entry in detectors.items():
            if not isinstance(entry, Mapping):
                continue
            speed = parse_float(entry.get("inference_speed"))
            if speed is None or speed <= 0:
                continue
            readings.setdefault(str(name), []).append((timestamp, speed))

    baselines: dict[str, float] = {}
    for name, points in readings.items():
        if not _has_minimum_history(points, resolution_seconds):
            continue
        values = [speed for _, speed in points]
        baselines[name] = round(float(statistics.median(values)), 2)

    return baselines


def _has_minimum_history(
    points: list[tuple[float | None, float]], resolution_seconds: int
) -> bool:
    """Return whether collected points represent at least one hour of history."""
    if not points:
        return False
    # One bucket spanning >= 1h cannot prove an hour of samples were collected.
    if resolution_seconds >= BASELINE_MIN_SECONDS and len(points) < 2:
        return False
    if len(points) * resolution_seconds < BASELINE_MIN_SECONDS:
        return False
    timestamps = [ts for ts, _ in points if ts is not None]
    if len(timestamps) >= 2:
        span = max(timestamps) - min(timestamps)
        if span + resolution_seconds < BASELINE_MIN_SECONDS:
            return False
    return True


def reduce_camera_stream(
    streams: Iterable[Any] | None,
) -> dict[str, Any] | None:
    """Reduce a camera's configured go2rtc streams to their display state.

    Streams not configured in go2rtc (`configured == False`) are ignored so
    cameras relying on Frigate's default `live.streams` placeholder without
    go2rtc return None. Because go2rtc connects lazily and drops readers whose
    dial fails, stream state is neutral display info and never raises an issue.
    """
    if streams is None:
        return None
    configured = [
        s
        for s in streams
        if isinstance(s, Mapping) and s.get("configured", True) is not False
    ]
    if not configured:
        return None

    connected = all(bool(s.get("connected")) for s in configured)
    codecs: list[str] = []
    for item in configured:
        raw_codecs = item.get("codecs")
        if not isinstance(raw_codecs, list):
            continue
        for codec in raw_codecs:
            if isinstance(codec, str) and codec and codec not in codecs:
                codecs.append(codec)
                if len(codecs) >= MAX_STREAM_CODECS:
                    break
        if len(codecs) >= MAX_STREAM_CODECS:
            break
    return {"connected": connected, "codecs": codecs}


def classify_camera(
    name: str,
    *,
    enabled: bool,
    cam_stats: Mapping[str, Any] | None,
    record_enabled: bool,
    recording: Mapping[str, Any] | None,
    stream: Mapping[str, Any] | None,
    uptime_seconds: float | None,
    recording_gap_count: int | None = None,
) -> tuple[CameraStatus, list[str], list[dict[str, Any]]]:
    """Classify one camera's health state, reason codes, and verdict issues."""
    del stream  # Neutral display info; go2rtc stream state never raises an issue.
    if not enabled:
        return "disabled", [], []

    in_startup = uptime_seconds is not None and uptime_seconds < STARTUP_GRACE_SECONDS

    if cam_stats is None:
        if in_startup:
            return "starting", [], []
        return "unknown", ["no_stats"], []

    camera_fps = parse_float(cam_stats.get("camera_fps"))
    expected_fps = parse_float(cam_stats.get("expected_fps"))
    skipped_pct = _camera_skipped_pct(cam_stats, camera_fps, enabled)
    connection_quality = _string_or_none(cam_stats.get("connection_quality"))
    stalls_last_hour = parse_int(cam_stats.get("stalls_last_hour"))
    outage_since = parse_float(cam_stats.get("outage_since"))
    restarts_24h = parse_int(cam_stats.get("restarts_24h"))

    reasons: list[str] = []
    issues: list[dict[str, Any]] = []

    # Mirror web/src/lib/fork/camera-health.ts: missing or zero camera_fps is offline.
    if camera_fps is None or camera_fps <= 0 or outage_since is not None:
        reasons.append("offline")
        issues.append(
            make_issue(
                code="offline",
                severity="problem",
                kind="camera",
                scope=name,
                since=outage_since,
                value=camera_fps,
                limit=None,
            )
        )
    else:
        if (
            expected_fps is not None
            and expected_fps > 0
            and camera_fps < LOW_FPS_RATIO * expected_fps
        ):
            reasons.append("low_fps")
            issues.append(
                make_issue(
                    code="low_fps",
                    severity="warning",
                    kind="camera",
                    scope=name,
                    value=round(camera_fps, 2),
                    limit=round(LOW_FPS_RATIO * expected_fps, 2),
                )
            )

        if skipped_pct is not None and skipped_pct >= SKIPPED_PCT_WARNING:
            reasons.append("skipping")
            issues.append(
                make_issue(
                    code="skipping",
                    severity="warning",
                    kind="camera",
                    scope=name,
                    value=round(skipped_pct, 1),
                    limit=SKIPPED_PCT_WARNING,
                )
            )

        poor_conn = connection_quality in ("poor", "unusable")
        too_many_stalls = (
            stalls_last_hour is not None and stalls_last_hour >= STALLS_PER_HOUR_WARNING
        )
        if poor_conn or too_many_stalls:
            reasons.append("unstable")
            issues.append(
                make_issue(
                    code="unstable",
                    severity="warning",
                    kind="camera",
                    scope=name,
                    value=stalls_last_hour if too_many_stalls else connection_quality,
                    limit=STALLS_PER_HOUR_WARNING if too_many_stalls else None,
                )
            )

    if restarts_24h is not None and restarts_24h >= RESTARTS_24H_WARNING:
        reasons.append("restarting")
        issues.append(
            make_issue(
                code="restarting",
                severity="warning",
                kind="camera",
                scope=name,
                value=restarts_24h,
                limit=RESTARTS_24H_WARNING,
            )
        )

    if record_enabled and isinstance(recording, Mapping):
        coverage = parse_float(recording.get("coverage_percent"))
        rec_status = _string_or_none(recording.get("status"))
        longest_gap = parse_float(recording.get("longest_gap_seconds")) or 0.0
        gap_count = (
            recording_gap_count
            if recording_gap_count is not None
            else parse_int(recording.get("gap_count"))
        )
        if coverage is not None and coverage < RECORDING_COVERAGE_PROBLEM:
            reasons.append("recording_gaps")
            issues.append(
                make_issue(
                    code="recording_gaps",
                    severity="problem",
                    kind="camera",
                    scope=name,
                    value=round(coverage, 2),
                    limit=RECORDING_COVERAGE_PROBLEM,
                )
            )
        elif rec_status == "gaps" and (
            longest_gap > RECORDING_GAP_WARNING_SECONDS
            or (gap_count is not None and gap_count >= RECORDING_GAP_WARNING_COUNT)
        ):
            reasons.append("recording_gaps")
            issues.append(
                make_issue(
                    code="recording_gaps",
                    severity="warning",
                    kind="camera",
                    scope=name,
                    value=round(coverage, 2) if coverage is not None else None,
                    limit=RECORDING_COVERAGE_PROBLEM,
                )
            )

    if not issues:
        return "ok", [], []

    if in_startup:
        return "starting", [], []

    has_problem = any(issue["severity"] == "problem" for issue in issues)
    status: CameraStatus = "problem" if has_problem else "warning"
    return status, reasons, issues


def classify_detector(
    name: str,
    *,
    inference_ms: float | None,
    baseline_ms: float | None,
    load_percent: float | None,
    stuck_since: float | None,
    has_stuck_notice: bool,
    uptime_seconds: float | None,
    stuck_notice_id: str | None = None,
) -> tuple[DetectorStatus, list[dict[str, Any]]]:
    """Classify one detector's health state and issues."""
    issues: list[dict[str, Any]] = []
    in_startup = uptime_seconds is not None and uptime_seconds < STARTUP_GRACE_SECONDS

    if has_stuck_notice:
        issues.append(
            make_issue(
                code="detector_stuck",
                severity="problem",
                kind="detector",
                scope=name,
                since=stuck_since,
                notice_id=stuck_notice_id,
            )
        )

    suppressed_startup_fault = False

    if inference_ms is not None and not (in_startup and inference_ms <= 0):
        slow_problem = inference_ms > DETECTOR_PROBLEM_MS or (
            baseline_ms is not None
            and baseline_ms > 0
            and inference_ms > DETECTOR_BASELINE_PROBLEM_RATIO * baseline_ms
            and inference_ms > DETECTOR_BASELINE_PROBLEM_FLOOR_MS
        )
        slow_warning = inference_ms > DETECTOR_WARNING_MS or (
            baseline_ms is not None
            and baseline_ms > 0
            and inference_ms > DETECTOR_BASELINE_WARNING_RATIO * baseline_ms
            and (inference_ms - baseline_ms) >= DETECTOR_BASELINE_WARNING_FLOOR_MS
        )
        if slow_problem or slow_warning:
            if in_startup:
                suppressed_startup_fault = True
            elif slow_problem:
                if inference_ms > DETECTOR_PROBLEM_MS:
                    limit = DETECTOR_PROBLEM_MS
                else:
                    assert baseline_ms is not None
                    limit = round(
                        max(
                            DETECTOR_BASELINE_PROBLEM_RATIO * baseline_ms,
                            DETECTOR_BASELINE_PROBLEM_FLOOR_MS,
                        ),
                        2,
                    )
                issues.append(
                    make_issue(
                        code="detector_slow",
                        severity="problem",
                        kind="detector",
                        scope=name,
                        value=round(inference_ms, 2),
                        limit=limit,
                    )
                )
            else:
                if inference_ms > DETECTOR_WARNING_MS:
                    limit = DETECTOR_WARNING_MS
                else:
                    assert baseline_ms is not None
                    limit = round(
                        max(
                            DETECTOR_BASELINE_WARNING_RATIO * baseline_ms,
                            baseline_ms + DETECTOR_BASELINE_WARNING_FLOOR_MS,
                        ),
                        2,
                    )
                issues.append(
                    make_issue(
                        code="detector_slow",
                        severity="warning",
                        kind="detector",
                        scope=name,
                        value=round(inference_ms, 2),
                        limit=limit,
                    )
                )

    if load_percent is not None and load_percent > DETECTOR_LOAD_WARNING_PCT:
        if in_startup:
            suppressed_startup_fault = True
        else:
            issues.append(
                make_issue(
                    code="detector_high_load",
                    severity="warning",
                    kind="detector",
                    scope=name,
                    value=round(load_percent, 1),
                    limit=DETECTOR_LOAD_WARNING_PCT,
                )
            )

    if any(issue["severity"] == "problem" for issue in issues):
        return "problem", issues
    if issues:
        return "warning", issues
    if inference_ms is None:
        return ("starting" if in_startup else "unknown"), []
    if in_startup and (inference_ms <= 0 or suppressed_startup_fault):
        return "starting", []
    return "ok", []


def classify_system_resources(
    cpu_percent: float | None,
    mem_percent: float | None,
    *,
    uptime_seconds: float | None = None,
) -> list[dict[str, Any]]:
    """Classify whole-system CPU and memory usage."""
    if uptime_seconds is not None and uptime_seconds < STARTUP_GRACE_SECONDS:
        return []
    issues: list[dict[str, Any]] = []
    for code, value in (
        ("system_cpu_high", cpu_percent),
        ("system_mem_high", mem_percent),
    ):
        if value is None:
            continue
        if value >= SYSTEM_PROBLEM_PCT:
            issues.append(
                make_issue(
                    code=code,
                    severity="problem",
                    kind="system",
                    value=round(value, 1),
                    limit=SYSTEM_PROBLEM_PCT,
                )
            )
        elif value >= SYSTEM_WARNING_PCT:
            issues.append(
                make_issue(
                    code=code,
                    severity="warning",
                    kind="system",
                    value=round(value, 1),
                    limit=SYSTEM_WARNING_PCT,
                )
            )
    return issues


def classify_storage(
    recordings: Mapping[str, Any] | None, shm: Mapping[str, Any] | None
) -> list[dict[str, Any]]:
    """Classify recordings disk retention capacity and /dev/shm."""
    issues: list[dict[str, Any]] = []

    if isinstance(recordings, Mapping):
        retention_unmet = bool(recordings.get("retention_unmet"))
        days_capacity = parse_float(recordings.get("days_capacity"))
        days_configured = parse_float(recordings.get("days_configured"))

        if retention_unmet:
            issues.append(
                make_issue(
                    code="retention_unmet",
                    severity="problem",
                    kind="storage",
                    scope="recordings",
                    value=days_capacity,
                    limit=days_configured,
                )
            )

        if days_capacity is not None:
            if days_capacity < STORAGE_CRITICAL_DAYS:
                issues.append(
                    make_issue(
                        code="storage_low",
                        severity="problem",
                        kind="storage",
                        scope="recordings",
                        value=days_capacity,
                        limit=STORAGE_CRITICAL_DAYS,
                    )
                )
            elif (
                not retention_unmet
                and days_configured is not None
                and days_capacity < days_configured
            ):
                issues.append(
                    make_issue(
                        code="storage_below_retention",
                        severity="warning",
                        kind="storage",
                        scope="recordings",
                        value=days_capacity,
                        limit=days_configured,
                    )
                )

    if isinstance(shm, Mapping) and shm.get("ok") is False:
        issues.append(
            make_issue(
                code="shm_too_low",
                severity="warning",
                kind="storage",
                scope="shm",
                value=parse_float(shm.get("total_mb")),
                limit=parse_float(shm.get("min_mb")),
            )
        )

    return issues


def sort_issues(issues: list[dict[str, Any]]) -> list[dict[str, Any]]:
    """Sort issues most severe first with a stable priority tie-breaker."""
    return sorted(
        issues,
        key=lambda item: (
            _SEVERITY_ORDER.get(str(item.get("severity")), 99),
            _CODE_PRIORITY.get(str(item.get("code")), 50),
            str(item.get("scope") or ""),
            str(item.get("code") or ""),
        ),
    )


def build_verdict(
    issues: list[dict[str, Any]],
    *,
    stats_missing: bool,
    stats_stale: bool,
    uptime_seconds: float | None,
) -> dict[str, Any]:
    """Assemble verdict status, counts, and top capped issues."""
    ordered = sort_issues(issues)
    problem_count = sum(1 for item in ordered if item.get("severity") == "problem")
    warning_count = sum(1 for item in ordered if item.get("severity") == "warning")

    if stats_missing or stats_stale:
        status: VerdictStatus = "unknown"
    elif problem_count > 0:
        status = "problem"
    elif warning_count > 0:
        status = "warning"
    elif uptime_seconds is not None and uptime_seconds < STARTUP_GRACE_SECONDS:
        status = "starting"
    else:
        status = "ok"

    return {
        "status": status,
        "counts": {"problem": problem_count, "warning": warning_count},
        "issues": ordered[:MAX_ISSUES],
    }


def _notice_is_recent(notice: Mapping[str, Any], now: float) -> bool:
    """Whether a notice was last seen within NOTICE_RECENT_SECONDS.

    Falls back to first_seen, and keeps a notice that carries neither time.
    """
    seen = parse_float(notice.get("last_seen"))
    if seen is None:
        seen = parse_float(notice.get("first_seen"))
    return seen is None or seen >= now - NOTICE_RECENT_SECONDS


def _surfaced_notice_is_current(
    notice: Mapping[str, Any],
    kind_name: str,
    now: float,
    raw_stats_cameras: Mapping[str, Any],
) -> bool:
    """Whether a surfaced notice still describes a current fault."""
    if kind_name in _NOTICES_WITHOUT_AGE_LIMIT or _notice_is_recent(notice, now):
        return True
    if kind_name == "object_processing_behind":
        return any(
            (parse_float(cam.get("dropped_pct")) or 0.0)
            >= OBJECT_PROCESSING_BEHIND_DROPPED_PCT
            for name, cam in raw_stats_cameras.items()
            if isinstance(cam, Mapping)
            and not str(name).startswith(REPLAY_CAMERA_PREFIX)
        )
    return False


def build_app_health(
    *,
    now: float,
    role: Literal["admin", "viewer"],
    allowed_cameras: Iterable[str] | None = None,
    cameras_config: Mapping[str, Mapping[str, Any]] | None = None,
    stats: Mapping[str, Any] | None = None,
    camera_history: Mapping[str, Any] | None = None,
    recording_health: Mapping[str, Mapping[str, Any]] | None = None,
    go2rtc: Mapping[str, Any] | None = None,
    pings: Mapping[str, Mapping[str, Any]] | None = None,
    storage_usages: Mapping[str, Mapping[str, Any]] | None = None,
    notices: Iterable[Mapping[str, Any]] | None = None,
    updates: Mapping[str, Any] | None = None,
    detector_baselines: Mapping[str, float] | None = None,
    detector_types: Mapping[str, str] | None = None,
    days_configured: float | None = None,
    oldest_recording: float | None = None,
    service_restarts_24h: int | None = None,
    version_fallback: str | None = None,
    record_dir: str = DEFAULT_RECORD_DIR,
    unavailable: Iterable[str] = (),
) -> dict[str, Any]:
    """Build the complete GET /api/fork/app/health response payload."""
    is_admin = role == "admin"
    limited = not is_admin
    allowed_set = None if is_admin else {str(cam) for cam in (allowed_cameras or ())}
    cfg_cameras = cameras_config or {}
    stats_map: Mapping[str, Any] | None = (
        stats if isinstance(stats, Mapping) and bool(stats) else None
    )
    raw_service = stats_map.get("service") if stats_map is not None else None
    stats_service: Mapping[str, Any] | None = (
        raw_service if isinstance(raw_service, Mapping) else None
    )

    uptime_seconds = (
        parse_int(stats_service.get("uptime")) if stats_service is not None else None
    )
    last_updated = (
        parse_float(stats_service.get("last_updated"))
        if stats_service is not None
        else None
    )
    stats_age_seconds = (
        round(max(0.0, now - last_updated), 2) if last_updated is not None else None
    )
    stats_stale = (
        stats_age_seconds is not None and stats_age_seconds > STALE_STATS_SECONDS
    )

    version = (
        _string_or_none(stats_service.get("version"))
        if stats_service is not None
        else None
    ) or version_fallback

    update_block = _build_update_block(updates)
    service_block: dict[str, Any] = {
        "uptime_seconds": uptime_seconds,
        "version": version,
        "update": update_block,
        "restarts_24h": service_restarts_24h,
    }

    issues: list[dict[str, Any]] = []
    if stats_map is None:
        issues.append(make_issue("stats_unavailable", "problem", "system"))
    elif stats_stale:
        issues.append(
            make_issue(
                code="stats_stale",
                severity="problem",
                kind="system",
                since=last_updated,
                value=stats_age_seconds,
                limit=STALE_STATS_SECONDS,
            )
        )

    # Index active notices once for detector_stuck and other surfaced notices.
    active_notices = (
        [n for n in notices if isinstance(n, Mapping)] if notices is not None else []
    )
    stuck_detectors: dict[str, tuple[float | None, str | None]] = {}
    # Running detectors keep their startup names until a restart even if the
    # config is saved with new ones, so accept a name from either source.
    raw_dets = stats_map.get("detectors") if stats_map is not None else None
    known_detectors = set(detector_types or {}) | (
        {str(name) for name in raw_dets} if isinstance(raw_dets, Mapping) else set()
    )
    for notice in active_notices:
        if notice.get("kind") == "detector_stuck":
            scope = _string_or_none(notice.get("scope"))
            # detector_stuck is never resolved, so a recovered or removed
            # detector would otherwise read as stuck forever.
            if not _notice_is_recent(notice, now):
                continue
            if known_detectors and scope not in known_detectors:
                continue
            if scope:
                stuck_detectors[scope] = (
                    parse_float(notice.get("first_seen")),
                    _string_or_none(notice.get("id")),
                )

    # Cameras: build from all non-replay cameras, then filter for viewers.
    raw_cams = stats_map.get("cameras") if stats_map is not None else None
    raw_stats_cameras: Mapping[str, Any] = (
        raw_cams if isinstance(raw_cams, Mapping) else {}
    )
    raw_hist_cams = (
        camera_history.get("cameras") if isinstance(camera_history, Mapping) else None
    )
    history_cameras: Mapping[str, Any] | None = (
        raw_hist_cams if isinstance(raw_hist_cams, Mapping) else None
    )
    go2rtc_available = (
        bool(go2rtc.get("available")) if isinstance(go2rtc, Mapping) else None
    )
    raw_go2rtc_cams = (
        go2rtc.get("cameras")
        if isinstance(go2rtc, Mapping) and go2rtc_available
        else None
    )
    go2rtc_cameras: Mapping[str, Any] | None = (
        raw_go2rtc_cams if isinstance(raw_go2rtc_cams, Mapping) else None
    )

    all_camera_names = _collect_camera_names(cfg_cameras, raw_stats_cameras)
    disabled_cameras: set[str] = set()
    built_cameras: dict[str, dict[str, Any]] = {}

    for name in all_camera_names:
        cam_cfg = cfg_cameras.get(name)
        enabled = (
            bool(cam_cfg.get("enabled", True)) if isinstance(cam_cfg, Mapping) else True
        )
        if not enabled:
            disabled_cameras.add(name)

        if allowed_set is not None and name not in allowed_set:
            continue

        raw_cam_stats = raw_stats_cameras.get(name)
        cam_stats = raw_cam_stats if isinstance(raw_cam_stats, Mapping) else None

        detect_enabled = (
            bool(cam_stats["detection_enabled"])
            if cam_stats is not None and "detection_enabled" in cam_stats
            else bool(cam_cfg.get("detect_enabled", False))
            if isinstance(cam_cfg, Mapping)
            else False
        )
        record_enabled = (
            bool(cam_cfg.get("record_enabled", False))
            if isinstance(cam_cfg, Mapping)
            else False
        )
        audio_enabled = (
            bool(cam_cfg.get("audio_enabled", False))
            if isinstance(cam_cfg, Mapping)
            else False
        )

        rec_entry = (
            recording_health.get(name)
            if isinstance(recording_health, Mapping)
            and isinstance(recording_health.get(name), Mapping)
            else None
        )
        recording_block = _build_camera_recording(rec_entry)
        rec_gap_count = (
            parse_int(rec_entry.get("gap_count")) if rec_entry is not None else None
        )

        stream_block: dict[str, Any] | None = None
        if go2rtc_cameras is not None:
            cam_go2rtc = go2rtc_cameras.get(name)
            if isinstance(cam_go2rtc, Mapping):
                stream_block = reduce_camera_stream(cam_go2rtc.get("streams"))

        ping_block = _build_camera_ping(
            pings.get(name) if isinstance(pings, Mapping) else None,
            is_admin=is_admin,
        )

        cam_status, reasons, cam_issues = classify_camera(
            name,
            enabled=enabled,
            cam_stats=cam_stats,
            record_enabled=record_enabled,
            recording=recording_block,
            stream=stream_block,
            uptime_seconds=uptime_seconds,
            recording_gap_count=rec_gap_count,
        )
        issues.extend(cam_issues)

        camera_fps = parse_float(cam_stats.get("camera_fps")) if cam_stats else None
        expected_fps = parse_float(cam_stats.get("expected_fps")) if cam_stats else None
        if expected_fps is None and isinstance(cam_cfg, Mapping):
            expected_fps = parse_float(cam_cfg.get("expected_fps"))
        detection_fps = (
            parse_float(cam_stats.get("detection_fps")) if cam_stats else None
        )
        skipped_pct = (
            _camera_skipped_pct(cam_stats, camera_fps, enabled) if cam_stats else None
        )
        dropped_pct = (
            _camera_dropped_pct(cam_stats, camera_fps, enabled) if cam_stats else None
        )

        hist_entry = (
            history_cameras.get(name)
            if history_cameras is not None
            and isinstance(history_cameras.get(name), Mapping)
            else None
        )
        uptime_24h, states_24h = _extract_camera_history(hist_entry)

        cpu_percent = _camera_cpu_percent(cam_stats) if is_admin and cam_stats else None
        cam_storage = (
            _build_camera_storage(
                storage_usages.get(name)
                if isinstance(storage_usages, Mapping)
                else None
            )
            if is_admin
            else None
        )

        audio_dbfs = (
            parse_float(cam_stats.get("audio_dBFS"))
            if audio_enabled and cam_stats is not None
            else None
        )

        built_cameras[name] = {
            "status": cam_status,
            "reasons": reasons,
            "enabled": enabled,
            "camera_fps": camera_fps,
            "expected_fps": expected_fps,
            "detection_fps": detection_fps,
            "skipped_pct": skipped_pct,
            "dropped_pct": dropped_pct,
            "detect_enabled": detect_enabled,
            "record_enabled": record_enabled,
            "audio_enabled": audio_enabled,
            "connection_quality": (
                _string_or_none(cam_stats.get("connection_quality"))
                if cam_stats
                else None
            ),
            "reconnects_last_hour": (
                parse_int(cam_stats.get("reconnects_last_hour")) if cam_stats else None
            ),
            "stalls_last_hour": (
                parse_int(cam_stats.get("stalls_last_hour")) if cam_stats else None
            ),
            "outage_since": (
                parse_float(cam_stats.get("outage_since")) if cam_stats else None
            ),
            "outages_24h": (
                parse_int(cam_stats.get("outages_24h")) if cam_stats else None
            ),
            "restarts_24h": (
                parse_int(cam_stats.get("restarts_24h")) if cam_stats else None
            ),
            "uptime_24h_percent": uptime_24h,
            "software_decoding": (
                bool(cam_stats.get("hwaccel_fallback", False)) if cam_stats else False
            ),
            "recording": recording_block,
            "stream": stream_block,
            "ping": ping_block,
            "audio_dbfs": audio_dbfs,
            "states_24h": states_24h,
            "cpu_percent": cpu_percent,
            "storage": cam_storage,
        }

    # Sort cameras: problems first, then warnings, starting/unknown, ok, disabled.
    sorted_cameras = dict(
        sorted(
            built_cameras.items(),
            key=lambda item: (
                _CAMERA_STATUS_ORDER.get(item[1]["status"], 99),
                item[0],
            ),
        )
    )

    # Detectors (system-wide, visible to both admins and viewers).
    detectors_block: dict[str, dict[str, Any]] | None = None
    if stats_map is not None:
        raw_detectors = stats_map.get("detectors")
        det_map: Mapping[str, Any] = (
            raw_detectors if isinstance(raw_detectors, Mapping) else {}
        )
        total_detection_fps = _total_detection_fps(stats_map, raw_stats_cameras)
        detector_count = len(det_map)
        baselines = detector_baselines or {}
        det_types = detector_types or {}
        detectors_block = {}
        seen_stuck: set[str] = set()

        for det_name, det_entry in det_map.items():
            if not isinstance(det_entry, Mapping):
                continue
            name_str = str(det_name)
            inference_ms = parse_float(det_entry.get("inference_speed"))
            baseline_ms = parse_float(baselines.get(name_str))
            load_percent = (
                round(total_detection_fps * inference_ms / 10.0 / detector_count, 1)
                if inference_ms is not None and detector_count > 0
                else None
            )
            stuck_info = stuck_detectors.get(name_str)
            has_stuck = stuck_info is not None
            if has_stuck:
                seen_stuck.add(name_str)

            det_status, det_issues = classify_detector(
                name_str,
                inference_ms=inference_ms,
                baseline_ms=baseline_ms,
                load_percent=load_percent,
                stuck_since=stuck_info[0] if stuck_info is not None else None,
                has_stuck_notice=has_stuck,
                uptime_seconds=uptime_seconds,
                stuck_notice_id=(
                    stuck_info[1] if (stuck_info is not None and is_admin) else None
                ),
            )
            issues.extend(det_issues)

            det_type = det_types.get(name_str) or _infer_detector_type(name_str)
            detectors_block[name_str] = {
                "status": det_status,
                "type": det_type,
                "inference_ms": inference_ms,
                "baseline_ms": baseline_ms,
                "load_percent": load_percent,
                "cpu_percent": parse_float(det_entry.get("cpu")),
                "mem_percent": parse_float(det_entry.get("mem")),
                "temperature": parse_float(det_entry.get("temperature")),
            }

        for det_name, (since, stuck_id) in stuck_detectors.items():
            if det_name not in seen_stuck:
                issues.append(
                    make_issue(
                        code="detector_stuck",
                        severity="problem",
                        kind="detector",
                        scope=det_name,
                        since=since,
                        notice_id=stuck_id if is_admin else None,
                    )
                )
    else:
        for det_name, (since, stuck_id) in stuck_detectors.items():
            issues.append(
                make_issue(
                    code="detector_stuck",
                    severity="problem",
                    kind="detector",
                    scope=det_name,
                    since=since,
                    notice_id=stuck_id if is_admin else None,
                )
            )

    # System resources, GPUs, processes, and go2rtc.
    system_cpu: float | None = None
    system_mem: float | None = None
    gpus_block: dict[str, dict[str, Any]] | None = None
    processes_block: dict[str, dict[str, Any]] | None = None

    if stats_map is not None:
        cpu_usages = stats_map.get("cpu_usages")
        cpu_map: Mapping[str, Any] = (
            cpu_usages if isinstance(cpu_usages, Mapping) else {}
        )
        full_system = cpu_map.get("frigate.full_system")
        if isinstance(full_system, Mapping):
            system_cpu = parse_float(full_system.get("cpu"))
            system_mem = parse_float(full_system.get("mem"))
        issues.extend(
            classify_system_resources(
                system_cpu, system_mem, uptime_seconds=uptime_seconds
            )
        )

        gpus_block = _build_gpus_block(stats_map.get("gpu_usages"))
        if is_admin:
            processes_block = _build_processes_block(
                stats_map.get("processes"), cpu_map
            )

    go2rtc_block: dict[str, Any] | None = None
    if go2rtc_available is not None:
        go2rtc_block = {"available": go2rtc_available}
        in_startup = (
            uptime_seconds is not None and uptime_seconds < STARTUP_GRACE_SECONDS
        )
        if not go2rtc_available and not in_startup:
            issues.append(
                make_issue(
                    code="go2rtc_unavailable",
                    severity="problem",
                    kind="system",
                    scope="go2rtc",
                )
            )

    system_block: dict[str, Any] = {
        "cpu_percent": system_cpu,
        "mem_percent": system_mem,
        "gpus": gpus_block,
        "processes": processes_block,
        "go2rtc": go2rtc_block,
    }

    # Storage: recordings and /dev/shm.
    recordings_storage: dict[str, Any] | None = None
    shm_storage: dict[str, Any] | None = None
    if stats_service is not None:
        raw_storage = stats_service.get("storage")
        storage_map = raw_storage if isinstance(raw_storage, Mapping) else {}
        recordings_storage = _build_recordings_storage(
            storage_map.get(record_dir),
            retention_unmet=bool(stats_service.get("retention_unmet", False)),
            storage_usages=storage_usages,
            days_configured=days_configured,
            oldest_recording=oldest_recording,
        )
        shm_storage = _build_shm_storage(storage_map.get("/dev/shm"))

    issues.extend(classify_storage(recordings_storage, shm_storage))
    storage_block: dict[str, Any] = {
        "recordings": recordings_storage,
        "shm": shm_storage,
    }

    # Surface remaining relevant notices (respecting disabled cameras and viewer redaction).
    for notice in active_notices:
        kind_name = _string_or_none(notice.get("kind"))
        if kind_name is None or kind_name not in _SURFACED_NOTICES:
            continue
        if not _surfaced_notice_is_current(notice, kind_name, now, raw_stats_cameras):
            continue
        severity, issue_kind = _SURFACED_NOTICES[kind_name]
        scope = _string_or_none(notice.get("scope"))
        if issue_kind == "login" and not is_admin:
            continue
        if issue_kind == "camera":
            if scope in disabled_cameras:
                continue
            if cfg_cameras and scope not in cfg_cameras:
                continue
            if allowed_set is not None and scope not in allowed_set:
                continue
        issues.append(
            make_issue(
                code=kind_name,
                severity=severity,
                kind=issue_kind,
                scope=scope,
                since=parse_float(notice.get("first_seen")),
                value=parse_int(notice.get("count")),
                notice_id=_string_or_none(notice.get("id")) if is_admin else None,
            )
        )

    # Viewer redaction pass on issues (defensive guard).
    if not is_admin:
        issues = [
            issue
            for issue in issues
            if issue.get("kind") != "login"
            and (
                issue.get("kind") != "camera"
                or (allowed_set is not None and issue.get("scope") in allowed_set)
            )
        ]

    verdict = build_verdict(
        issues,
        stats_missing=stats_map is None,
        stats_stale=stats_stale,
        uptime_seconds=uptime_seconds,
    )

    unavailable_list = list(dict.fromkeys(str(item) for item in unavailable))

    return {
        "generated": round(now, 3),
        "stats_age_seconds": stats_age_seconds,
        "role": role,
        "limited": limited,
        "verdict": verdict,
        "service": service_block,
        "cameras": sorted_cameras,
        "detectors": detectors_block,
        "system": system_block,
        "storage": storage_block,
        "unavailable": unavailable_list,
    }


class AppHealthCache:
    """Thread-safe 5-second cache keyed per role class."""

    def __init__(
        self,
        ttl_seconds: float = CACHE_SECONDS,
        clock: Callable[[], float] = time.monotonic,
        max_entries: int = MAX_CACHE_ENTRIES,
    ) -> None:
        self._ttl = ttl_seconds
        self._clock = clock
        self._max_entries = max_entries
        self._lock = threading.Lock()
        self._entries: dict[
            tuple[str, tuple[str, ...]], tuple[float, dict[str, Any]]
        ] = {}

    @staticmethod
    def key_for(
        role: Literal["admin", "viewer"], allowed_cameras: Iterable[str]
    ) -> tuple[str, tuple[str, ...]]:
        """Build the cache key for a caller's role class."""
        if role == "admin":
            return ("admin", ())
        return ("viewer", tuple(sorted({str(cam) for cam in allowed_cameras})))

    def get(self, key: tuple[str, tuple[str, ...]]) -> dict[str, Any] | None:
        """Return a fresh cached payload for key, or None if absent or expired."""
        now = self._clock()
        with self._lock:
            entry = self._entries.get(key)
            if entry is None:
                return None
            stored_at, payload = entry
            if now - stored_at >= self._ttl:
                self._entries.pop(key, None)
                return None
            return payload

    def set(self, key: tuple[str, tuple[str, ...]], payload: dict[str, Any]) -> None:
        """Store a payload for key, pruning expired or oldest entries if needed."""
        now = self._clock()
        with self._lock:
            expired = [
                k
                for k, (stored_at, _) in self._entries.items()
                if now - stored_at >= self._ttl
            ]
            for k in expired:
                self._entries.pop(k, None)
            if key not in self._entries and len(self._entries) >= self._max_entries:
                oldest_key = min(self._entries, key=lambda k: self._entries[k][0])
                self._entries.pop(oldest_key, None)
            self._entries[key] = (now, payload)

    def clear(self) -> None:
        """Remove all cached entries."""
        with self._lock:
            self._entries.clear()


class SlowReaderCache:
    """Thread-safe TTL cache shared across role classes for expensive reads."""

    def __init__(
        self,
        ttl_seconds: float = SLOW_CACHE_SECONDS,
        clock: Callable[[], float] = time.monotonic,
    ) -> None:
        self._ttl = ttl_seconds
        self._clock = clock
        self._lock = threading.Lock()
        self._entries: dict[str, tuple[float, Any]] = {}

    def get(self, name: str) -> tuple[bool, Any]:
        """Return `(hit, value)` for a cached reader name."""
        now = self._clock()
        with self._lock:
            entry = self._entries.get(name)
            if entry is None:
                return False, None
            stored_at, value = entry
            if now - stored_at >= self._ttl:
                self._entries.pop(name, None)
                return False, None
            return True, value

    def set(self, name: str, value: Any) -> None:
        """Store a successful read result under `name`."""
        now = self._clock()
        with self._lock:
            self._entries[name] = (now, value)

    def clear(self) -> None:
        """Remove all cached entries."""
        with self._lock:
            self._entries.clear()


def build_app_health_history(
    range_key: HistoryRange,
    *,
    now: float,
    samples: Iterable[Any] | None = None,
    status: HistoryStatus = "ok",
) -> dict[str, Any]:
    """Bucket system history samples into at most 48 cells for one range.

    Cells without data and rows written before derived system or storage fields
    existed yield None rather than zero. Disabled and unavailable responses
    carry empty series.
    """
    window_seconds, cell_seconds = HISTORY_RANGES[range_key]
    cell_count = min(HISTORY_MAX_POINTS, window_seconds // cell_seconds)
    end_bucket = int(now // cell_seconds)
    start_bucket = end_bucket - cell_count + 1
    start = start_bucket * cell_seconds

    if status != "ok":
        return {
            "status": status,
            "range": range_key,
            "start": start,
            "cell_seconds": cell_seconds,
            "series": {
                "system": {"cpu": [], "mem": []},
                "detectors": {},
                "storage": {"free_mb": []},
            },
        }

    cpu_cells: list[list[float]] = [[] for _ in range(cell_count)]
    mem_cells: list[list[float]] = [[] for _ in range(cell_count)]
    free_cells: list[list[float]] = [[] for _ in range(cell_count)]
    detector_cells: dict[str, list[list[float]]] = {}

    for sample in samples or ():
        if not isinstance(sample, Mapping):
            continue
        service = sample.get("service")
        ts = (
            parse_float(service.get("last_updated"))
            if isinstance(service, Mapping)
            else None
        )
        if ts is None:
            continue
        idx = int(ts // cell_seconds) - start_bucket
        if idx < 0 or idx >= cell_count:
            continue

        system = sample.get("system")
        if isinstance(system, Mapping):
            cpu = parse_float(system.get("cpu"))
            if cpu is not None and cpu >= 0.0:
                cpu_cells[idx].append(cpu)
            mem = parse_float(system.get("mem"))
            if mem is not None and mem >= 0.0:
                mem_cells[idx].append(mem)

        storage = sample.get("storage")
        if isinstance(storage, Mapping):
            free_mb = parse_float(storage.get("free_mb"))
            if free_mb is not None and free_mb >= 0.0:
                free_cells[idx].append(free_mb)

        detectors = sample.get("detectors")
        if isinstance(detectors, Mapping):
            for det_name, entry in detectors.items():
                if not isinstance(entry, Mapping):
                    continue
                speed = parse_float(entry.get("inference_speed"))
                if speed is None or speed < 0.0:
                    continue
                name_str = str(det_name)
                cells = detector_cells.get(name_str)
                if cells is None:
                    cells = [[] for _ in range(cell_count)]
                    detector_cells[name_str] = cells
                cells[idx].append(speed)

    def _average(buckets: list[list[float]], digits: int) -> list[float | None]:
        return [
            round(math.fsum(vals) / len(vals), digits) if vals else None
            for vals in buckets
        ]

    detector_series = {
        name: {"inference_ms": _average(detector_cells[name], 2)}
        for name in sorted(detector_cells)
    }

    return {
        "status": "ok",
        "range": range_key,
        "start": start,
        "cell_seconds": cell_seconds,
        "series": {
            "system": {
                "cpu": _average(cpu_cells, 2),
                "mem": _average(mem_cells, 2),
            },
            "detectors": detector_series,
            "storage": {
                "free_mb": _average(free_cells, 1),
            },
        },
    }


class AppHealthHistoryCache:
    """Thread-safe short TTL cache keyed by history range."""

    def __init__(
        self,
        ttl_seconds: float = HISTORY_CACHE_SECONDS,
        clock: Callable[[], float] = time.monotonic,
    ) -> None:
        self._ttl = ttl_seconds
        self._clock = clock
        self._lock = threading.Lock()
        self._entries: dict[HistoryRange, tuple[float, dict[str, Any]]] = {}

    def get(self, range_key: HistoryRange) -> dict[str, Any] | None:
        """Return a fresh cached history payload for range_key, or None."""
        now = self._clock()
        with self._lock:
            entry = self._entries.get(range_key)
            if entry is None:
                return None
            stored_at, payload = entry
            if now - stored_at >= self._ttl:
                self._entries.pop(range_key, None)
                return None
            return payload

    def set(self, range_key: HistoryRange, payload: dict[str, Any]) -> None:
        """Store a history payload for range_key."""
        now = self._clock()
        with self._lock:
            self._entries[range_key] = (now, payload)

    def clear(self) -> None:
        """Remove all cached entries."""
        with self._lock:
            self._entries.clear()


def _string_or_none(value: Any) -> str | None:
    return value if isinstance(value, str) and value else None


def _collect_camera_names(
    cfg_cameras: Mapping[str, Mapping[str, Any]],
    stats_cameras: Mapping[str, Any],
) -> list[str]:
    names: list[str] = []
    for source in (cfg_cameras, stats_cameras):
        for raw_name in source:
            name = str(raw_name)
            if name.startswith(REPLAY_CAMERA_PREFIX) or name in names:
                continue
            names.append(name)
    return names


def _camera_skipped_pct(
    cam_stats: Mapping[str, Any], camera_fps: float | None, enabled: bool
) -> float | None:
    pct = parse_float(cam_stats.get("skipped_pct"))
    if pct is not None:
        return pct
    skipped_fps = parse_float(cam_stats.get("skipped_fps"))
    if skipped_fps is None or camera_fps is None:
        return None
    if not enabled or camera_fps <= 0:
        return 0.0
    return round(skipped_fps / camera_fps * 100.0, 1)


def _camera_dropped_pct(
    cam_stats: Mapping[str, Any], camera_fps: float | None, enabled: bool
) -> float | None:
    pct = parse_float(cam_stats.get("dropped_pct"))
    if pct is not None:
        return pct
    dropped_fps = parse_float(cam_stats.get("dropped_fps"))
    if dropped_fps is None or camera_fps is None:
        return None
    if not enabled or camera_fps <= 0:
        return 0.0
    return round(dropped_fps / camera_fps * 100.0, 1)


def _camera_cpu_percent(cam_stats: Mapping[str, Any]) -> float | None:
    values = [
        parsed
        for key in ("ffmpeg_cpu", "capture_cpu", "detect_cpu")
        if (parsed := parse_float(cam_stats.get(key))) is not None
    ]
    if not values:
        return None
    return round(math.fsum(values), 2)


def _extract_camera_history(
    hist_entry: Mapping[str, Any] | None,
) -> tuple[float | None, list[str] | None]:
    if hist_entry is None:
        return None, None
    samples = parse_int(hist_entry.get("samples"))
    uptime = (
        parse_float(hist_entry.get("uptime"))
        if samples is not None and samples > 0
        else None
    )
    raw_states = hist_entry.get("states")
    states = (
        [str(cell) for cell in raw_states] if isinstance(raw_states, list) else None
    )
    return uptime, states


def _build_camera_recording(
    rec_entry: Mapping[str, Any] | None,
) -> dict[str, Any] | None:
    if rec_entry is None:
        return None
    status = _string_or_none(rec_entry.get("status"))
    if status is None:
        return None
    return {
        "status": status,
        "coverage_percent": parse_float(rec_entry.get("coverage_percent")),
        "missing_seconds": parse_float(rec_entry.get("missing_seconds")) or 0.0,
        "longest_gap_seconds": parse_float(rec_entry.get("longest_gap_seconds")) or 0.0,
    }


def _build_camera_ping(
    ping_entry: Mapping[str, Any] | None, *, is_admin: bool
) -> dict[str, Any] | None:
    if not isinstance(ping_entry, Mapping):
        return None
    reachable = ping_entry.get("reachable")
    if not isinstance(reachable, bool):
        return None
    loss = parse_float(ping_entry.get("loss"))
    return {
        "reachable": reachable,
        "ms": parse_float(ping_entry.get("ms")) if is_admin else None,
        "loss": loss if loss is not None else 0.0,
    }


def _build_camera_storage(
    usage_entry: Mapping[str, Any] | None,
) -> dict[str, Any] | None:
    if not isinstance(usage_entry, Mapping):
        return None
    used = parse_float(usage_entry.get("usage"))
    bandwidth = parse_float(usage_entry.get("bandwidth"))
    if used is None and bandwidth is None:
        return None
    return {
        "used_mb": round(used or 0.0, 1),
        "mb_per_hour": round(bandwidth or 0.0, 2),
    }


def _build_update_block(
    updates: Mapping[str, Any] | None,
) -> dict[str, Any] | None:
    if not isinstance(updates, Mapping):
        return None
    status = _string_or_none(updates.get("status"))
    if status is None or status == "disabled":
        return None
    return {
        "status": status,
        "latest_tag": _string_or_none(updates.get("latest_tag")),
        "newer_count": max(0, parse_int(updates.get("newer_count")) or 0),
    }


def _total_detection_fps(
    stats: Mapping[str, Any], raw_stats_cameras: Mapping[str, Any]
) -> float:
    total = 0.0
    found = False
    for name, cam in raw_stats_cameras.items():
        if str(name).startswith(REPLAY_CAMERA_PREFIX) or not isinstance(cam, Mapping):
            continue
        fps = parse_float(cam.get("detection_fps"))
        if fps is not None:
            total += max(0.0, fps)
            found = True
    if found:
        return total
    top_level = parse_float(stats.get("detection_fps"))
    return max(0.0, top_level) if top_level is not None else 0.0


def _infer_detector_type(name: str) -> str | None:
    if ":" in name:
        prefix = name.split(":", 1)[0].strip()
        return prefix or None
    return None


def _build_gpus_block(raw_gpus: Any) -> dict[str, dict[str, Any]]:
    if not isinstance(raw_gpus, Mapping):
        return {}
    gpus: dict[str, dict[str, Any]] = {}
    for name, entry in raw_gpus.items():
        if not isinstance(entry, Mapping):
            continue
        temp = parse_float(entry.get("temp"))
        if temp is None:
            temp = parse_float(entry.get("temperature"))
        gpus[str(name)] = {
            "gpu_percent": parse_float(entry.get("gpu")),
            "mem_percent": parse_float(entry.get("mem")),
            "temperature": temp,
        }
    return gpus


def _build_processes_block(
    raw_processes: Any, cpu_map: Mapping[str, Any]
) -> dict[str, dict[str, Any]]:
    if not isinstance(raw_processes, Mapping):
        return {}
    has_cpu_map = bool(cpu_map)
    processes: dict[str, dict[str, Any]] = {}
    for name, entry in raw_processes.items():
        if not isinstance(entry, Mapping):
            continue
        pid = parse_int(entry.get("pid"))
        cpu = parse_float(entry.get("cpu"))
        mem = parse_float(entry.get("mem"))
        if pid is None or pid <= 0:
            running = False
        elif has_cpu_map:
            running = str(pid) in cpu_map or cpu is not None or mem is not None
        else:
            running = True
        processes[str(name)] = {
            "running": running,
            "cpu_percent": cpu,
            "mem_percent": mem,
        }
    return processes


def _build_recordings_storage(
    raw_disk: Any,
    *,
    retention_unmet: bool,
    storage_usages: Mapping[str, Any] | None,
    days_configured: float | None,
    oldest_recording: float | None,
) -> dict[str, Any] | None:
    if not isinstance(raw_disk, Mapping) or not raw_disk:
        return None
    total_mb = parse_float(raw_disk.get("total"))
    used_mb = parse_float(raw_disk.get("used"))
    free_mb = parse_float(raw_disk.get("free"))

    mb_per_hour: float | None = None
    days_capacity: float | None = None
    if isinstance(storage_usages, Mapping):
        recordings_mb = 0.0
        total_rate = 0.0
        for usage_entry in storage_usages.values():
            if not isinstance(usage_entry, Mapping):
                continue
            recordings_mb += max(0.0, parse_float(usage_entry.get("usage")) or 0.0)
            total_rate += max(0.0, parse_float(usage_entry.get("bandwidth")) or 0.0)
        mb_per_hour = round(total_rate, 2)
        if free_mb is not None and total_rate > 0:
            days_capacity = round(
                (recordings_mb + max(0.0, free_mb)) / (total_rate * 24.0), 2
            )

    return {
        "total_mb": total_mb,
        "used_mb": used_mb,
        "free_mb": free_mb,
        "mb_per_hour": mb_per_hour,
        "retention_unmet": retention_unmet,
        "days_capacity": days_capacity,
        "days_configured": days_configured,
        "oldest_recording": oldest_recording,
    }


def _build_shm_storage(raw_shm: Any) -> dict[str, Any] | None:
    if not isinstance(raw_shm, Mapping) or not raw_shm:
        return None
    total_mb = parse_float(raw_shm.get("total"))
    used_mb = parse_float(raw_shm.get("used"))
    min_mb = parse_float(raw_shm.get("min_shm"))
    if total_mb is None and used_mb is None and min_mb is None:
        return None
    ok = not (total_mb is not None and min_mb is not None and total_mb < min_mb)
    return {
        "total_mb": total_mb,
        "used_mb": used_mb,
        "min_mb": min_mb,
        "ok": ok,
    }
