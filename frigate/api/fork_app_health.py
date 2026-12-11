"""Fork (I191): compact server health summary endpoint for Frigate Viewer."""

import asyncio
import logging
import sqlite3
import time
from collections.abc import Mapping
from datetime import datetime
from typing import Annotated, Any, Literal

from fastapi import APIRouter, Depends, FastAPI, Request
from peewee import PeeweeException, fn

from frigate.api.auth import allow_any_authenticated, get_allowed_cameras_for_filter
from frigate.api.defs.response.fork_app_health_response import AppHealthResponse
from frigate.api.defs.tags import Tags
from frigate.api.fork_go2rtc_state import get_reader as get_go2rtc_reader
from frigate.config import FrigateConfig
from frigate.const import RECORD_DIR, REPLAY_CAMERA_PREFIX
from frigate.detectors.device import runner_names
from frigate.fork.app_health import (
    AppHealthCache,
    build_app_health,
    compute_detector_baselines,
    configured_retention_days,
)
from frigate.fork.go2rtc_state import (
    camera_states,
    camera_stream_names,
    configured_sources,
)
from frigate.fork.updates import get_checker
from frigate.models import Recordings
from frigate.stats.system_history import read_history
from frigate.version import VERSION

logger = logging.getLogger(__name__)

router = APIRouter(tags=[Tags.app])

# 7 days at 15-minute buckets gives 672 points so 1 hour of history spans 4 buckets.
_BASELINE_WINDOW_SECONDS = 7 * 86400
_BASELINE_POINTS = 672


def get_cache(app: FastAPI) -> AppHealthCache:
    """Return the app's health summary cache, creating it on first use."""
    cache: AppHealthCache | None = getattr(app.state, "fork_app_health_cache", None)
    if cache is None:
        cache = AppHealthCache()
        app.state.fork_app_health_cache = cache
    return cache


def _extract_cameras_config(config: FrigateConfig) -> dict[str, dict[str, Any]]:
    """Extract plain per-camera flags needed by the health builder."""
    cameras: dict[str, dict[str, Any]] = {}
    for name, camera in config.cameras.items():
        if name.startswith(REPLAY_CAMERA_PREFIX):
            continue
        cameras[name] = {
            "enabled": bool(camera.enabled),
            "expected_fps": float(camera.detect.fps),
            "detect_enabled": bool(camera.detect.enabled),
            "record_enabled": bool(camera.record.enabled),
            "audio_enabled": bool(camera.audio.enabled),
        }
    return cameras


def _extract_retention_days(config: FrigateConfig) -> float | None:
    """Extract the longest configured recording retention across enabled cameras."""
    records: list[dict[str, Any]] = []
    for name, camera in config.cameras.items():
        if name.startswith(REPLAY_CAMERA_PREFIX) or not camera.enabled:
            continue
        rec = camera.record
        records.append(
            {
                "enabled": rec.enabled,
                "continuous_days": rec.continuous.days,
                "motion_days": rec.motion.days,
                "alert_days": rec.effective_alert_days,
                "detection_days": rec.effective_detection_days,
                "sub_enabled": rec.sub.enabled,
                "sub_continuous_days": rec.sub.continuous.days,
                "sub_motion_days": rec.sub.motion.days,
            }
        )
    return configured_retention_days(records)


def _extract_detector_types(config: FrigateConfig) -> dict[str, str]:
    """Map detector runner names to their configured detector type."""
    models = getattr(config, "models", None)
    if not models:
        return {}
    try:
        devices = [spec for model in models for spec in config.devices_for_model(model)]
    except (AttributeError, KeyError, TypeError):
        return {}
    return {name: spec.detector for name, spec in zip(runner_names(devices), devices)}


def _read_oldest_recording() -> float | None:
    """Return the oldest recording segment start_time as a unix timestamp."""
    value: Any = Recordings.select(fn.MIN(Recordings.start_time)).scalar()
    if value is None:
        return None
    if isinstance(value, datetime):
        return value.timestamp()
    if isinstance(value, (int, float)):
        return float(value)
    return None


async def _read_stats(app: Any) -> tuple[dict[str, Any] | None, str | None]:
    emitter = getattr(app, "stats_emitter", None)
    if emitter is None:
        return None, "stats"
    try:
        raw = await asyncio.to_thread(emitter.get_latest_stats)
    except (
        RuntimeError,
        OSError,
        ValueError,
        KeyError,
        TypeError,
        AttributeError,
    ) as err:
        logger.warning("App health failed to read stats: %s", type(err).__name__)
        return None, "stats"
    if not isinstance(raw, Mapping) or not raw:
        return None, "stats"
    return dict(raw), None


async def _read_camera_history(app: Any) -> tuple[dict[str, Any] | None, str | None]:
    emitter = getattr(app, "stats_emitter", None)
    history = getattr(emitter, "camera_history", None)
    if history is None:
        return None, "camera_history"
    try:
        data = await asyncio.to_thread(history.read, "24h")
    except (
        RuntimeError,
        OSError,
        ValueError,
        KeyError,
        TypeError,
        AttributeError,
    ) as err:
        logger.warning(
            "App health failed to read camera history: %s", type(err).__name__
        )
        return None, "camera_history"
    if not isinstance(data, Mapping):
        return None, "camera_history"
    return dict(data), None


async def _read_recording_health(
    app: Any,
) -> tuple[dict[str, Any] | None, str | None]:
    emitter = getattr(app, "stats_emitter", None)
    rec_health = getattr(emitter, "recording_health", None)
    if rec_health is None:
        return None, "recording_health"
    try:
        data = await asyncio.to_thread(rec_health.read, "24h")
    except (
        RuntimeError,
        OSError,
        sqlite3.Error,
        ValueError,
        KeyError,
        TypeError,
        AttributeError,
    ) as err:
        logger.warning(
            "App health failed to read recording health: %s", type(err).__name__
        )
        return None, "recording_health"
    if not isinstance(data, Mapping):
        return None, "recording_health"
    return dict(data), None


async def _read_go2rtc(
    app: Any, config: FrigateConfig
) -> tuple[dict[str, Any] | None, str | None]:
    try:
        snapshot = await asyncio.to_thread(get_go2rtc_reader(app).read)
        stream_names = camera_stream_names(config)
        sources = configured_sources(config)
        return camera_states(snapshot, stream_names, sources), None
    except (
        RuntimeError,
        OSError,
        ValueError,
        KeyError,
        TypeError,
        AttributeError,
    ) as err:
        logger.warning("App health failed to read go2rtc state: %s", type(err).__name__)
        return None, "go2rtc"


def _read_pings(app: Any) -> tuple[dict[str, Any] | None, str | None]:
    try:
        raw = getattr(app.state, "fork_camera_ping", None)
        if raw is None:
            return None, None
        if not isinstance(raw, Mapping):
            raise TypeError("fork_camera_ping is not a mapping")
        return dict(raw), None
    except (RuntimeError, TypeError, ValueError, AttributeError) as err:
        logger.warning("App health failed to read ping state: %s", type(err).__name__)
        return None, "ping"


async def _read_storage_usages(app: Any) -> tuple[dict[str, Any] | None, str | None]:
    maintainer = getattr(app, "storage_maintainer", None)
    if maintainer is None:
        return None, "storage_usages"
    try:
        data = await asyncio.to_thread(maintainer.calculate_camera_usages)
    except (
        RuntimeError,
        OSError,
        PeeweeException,
        sqlite3.Error,
        ValueError,
        KeyError,
        TypeError,
        AttributeError,
    ) as err:
        logger.warning(
            "App health failed to read storage usages: %s", type(err).__name__
        )
        return None, "storage_usages"
    if not isinstance(data, Mapping):
        return None, "storage_usages"
    return dict(data), None


async def _read_notices(app: Any) -> tuple[list[dict[str, Any]] | None, str | None]:
    registry = getattr(app, "notice_registry", None)
    if registry is None:
        return None, "notices"
    try:
        data = await asyncio.to_thread(registry.active, False)
    except (
        RuntimeError,
        OSError,
        PeeweeException,
        sqlite3.Error,
        ValueError,
        KeyError,
        TypeError,
        AttributeError,
    ) as err:
        logger.warning("App health failed to read notices: %s", type(err).__name__)
        return None, "notices"
    if not isinstance(data, list):
        return None, "notices"
    return list(data), None


async def _read_updates(
    config: FrigateConfig,
) -> tuple[dict[str, Any] | None, str | None]:
    if not config.telemetry.version_check:
        return None, None
    try:
        state = await asyncio.to_thread(get_checker().state, False)
    except (
        RuntimeError,
        OSError,
        ValueError,
        KeyError,
        TypeError,
        AttributeError,
    ) as err:
        logger.warning(
            "App health failed to read update status: %s", type(err).__name__
        )
        return None, "updates"
    if not isinstance(state, Mapping):
        return None, "updates"
    return dict(state), None


async def _read_detector_baselines(
    config: FrigateConfig,
) -> tuple[dict[str, float] | None, str | None]:
    if not config.telemetry.stats.history.enabled:
        return None, None
    try:
        samples, resolution = await asyncio.to_thread(
            read_history, _BASELINE_WINDOW_SECONDS, _BASELINE_POINTS
        )
    except (RuntimeError, OSError, sqlite3.Error, ValueError, TypeError) as err:
        logger.warning(
            "App health failed to read system history: %s", type(err).__name__
        )
        return None, "system_history"
    return compute_detector_baselines(samples, resolution_seconds=resolution), None


async def _read_oldest_recording_safe() -> tuple[float | None, str | None]:
    try:
        return await asyncio.to_thread(_read_oldest_recording), None
    except (
        RuntimeError,
        OSError,
        PeeweeException,
        sqlite3.Error,
        ValueError,
        TypeError,
    ) as err:
        logger.warning(
            "App health failed to read oldest recording: %s", type(err).__name__
        )
        return None, "oldest_recording"


@router.get(
    "/fork/app/health",
    response_model=AppHealthResponse,
    dependencies=[Depends(allow_any_authenticated())],
)
async def app_health(
    request: Request,
    allowed_cameras: Annotated[list[str], Depends(get_allowed_cameras_for_filter)],
) -> dict[str, Any]:
    """Return a compact, classified server health summary for Frigate Viewer.

    Args:
        request: Incoming request carrying the Frigate app state and headers.
        allowed_cameras: Cameras the caller is permitted to view.

    Returns:
        Classified server health summary scoped and redacted for the caller.
    """
    app: Any = request.app
    role: Literal["admin", "viewer"] = (
        "admin" if request.headers.get("remote-role") == "admin" else "viewer"
    )
    cache = get_cache(app)
    cache_key = AppHealthCache.key_for(role, allowed_cameras)
    cached = cache.get(cache_key)
    if cached is not None:
        return cached

    config: FrigateConfig = app.frigate_config

    (
        (stats, stats_err),
        (camera_history, history_err),
        (recording_health, rec_err),
        (go2rtc, go2rtc_err),
        (storage_usages, usages_err),
        (notices, notices_err),
        (updates, updates_err),
        (detector_baselines, sys_hist_err),
        (oldest_recording, oldest_err),
    ) = await asyncio.gather(
        _read_stats(app),
        _read_camera_history(app),
        _read_recording_health(app),
        _read_go2rtc(app, config),
        _read_storage_usages(app),
        _read_notices(app),
        _read_updates(config),
        _read_detector_baselines(config),
        _read_oldest_recording_safe(),
    )
    pings, ping_err = _read_pings(app)

    unavailable = [
        err
        for err in (
            stats_err,
            history_err,
            rec_err,
            go2rtc_err,
            ping_err,
            usages_err,
            notices_err,
            updates_err,
            sys_hist_err,
            oldest_err,
        )
        if err is not None
    ]

    payload = build_app_health(
        now=time.time(),
        role=role,
        allowed_cameras=allowed_cameras,
        cameras_config=_extract_cameras_config(config),
        stats=stats,
        camera_history=camera_history,
        recording_health=recording_health,
        go2rtc=go2rtc,
        pings=pings,
        storage_usages=storage_usages,
        notices=notices,
        updates=updates,
        detector_baselines=detector_baselines,
        detector_types=_extract_detector_types(config),
        days_configured=_extract_retention_days(config),
        oldest_recording=oldest_recording,
        version_fallback=VERSION,
        record_dir=RECORD_DIR,
        unavailable=unavailable,
    )

    cache.set(cache_key, payload)
    return payload
