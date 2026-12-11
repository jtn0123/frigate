"""Fork (I191): compact server health summary endpoint for Frigate Viewer."""

import asyncio
import logging
import threading
import time
from collections.abc import Awaitable, Callable, Mapping
from datetime import datetime
from typing import Annotated, Any, Generic, Literal, TypeVar

from fastapi import APIRouter, Depends, FastAPI, Query, Request
from peewee import fn

from frigate.api.auth import allow_any_authenticated, get_allowed_cameras_for_filter
from frigate.api.defs.response.fork_app_health_response import (
    AppHealthHistoryResponse,
    AppHealthResponse,
)
from frigate.api.defs.tags import Tags
from frigate.api.fork_go2rtc_state import get_reader as get_go2rtc_reader
from frigate.config import FrigateConfig
from frigate.const import RECORD_DIR, REPLAY_CAMERA_PREFIX
from frigate.detectors.device import runner_names
from frigate.fork.app_health import (
    HISTORY_MAX_POINTS,
    HISTORY_RANGES,
    MAX_CACHE_ENTRIES,
    AppHealthCache,
    AppHealthHistoryCache,
    HistoryRange,
    SlowReaderCache,
    build_app_health,
    build_app_health_history,
    compute_detector_baselines,
    configured_retention_days,
)
from frigate.fork.go2rtc_state import (
    camera_states,
    camera_stream_names,
    configured_sources,
)
from frigate.fork.start_log import read_restarts_24h
from frigate.fork.updates import get_checker
from frigate.models import Recordings
from frigate.stats.system_history import read_history
from frigate.version import VERSION

logger = logging.getLogger(__name__)

router = APIRouter(tags=[Tags.app])

# 7 days at 15-minute buckets gives 672 points so 1 hour of history spans 4 buckets.
_BASELINE_WINDOW_SECONDS = 7 * 86400
_BASELINE_POINTS = 672

K = TypeVar("K")
T = TypeVar("T")


class _ReaderFailureTracker:
    """Log each reader's failure streak once at warning with traceback, then debug."""

    def __init__(self) -> None:
        self._lock = threading.Lock()
        self._failing: set[str] = set()

    def record_failure(self, name: str, err: BaseException) -> None:
        with self._lock:
            first = name not in self._failing
            self._failing.add(name)
        if first:
            logger.warning(
                "App health reader %s failed",
                name,
                exc_info=(type(err), err, err.__traceback__),
            )
        else:
            logger.debug(
                "App health reader %s still failing: %s", name, type(err).__name__
            )

    def record_success(self, name: str) -> None:
        with self._lock:
            self._failing.discard(name)


class _KeyedAsyncLocks(Generic[K]):
    """Per-cache-key asyncio locks so concurrent misses wait for a single build."""

    def __init__(self, max_locks: int = MAX_CACHE_ENTRIES) -> None:
        self._max_locks = max_locks
        self._locks: dict[K, asyncio.Lock] = {}

    def for_key(self, key: K) -> asyncio.Lock:
        lock = self._locks.get(key)
        if lock is not None:
            return lock
        if len(self._locks) >= self._max_locks:
            for existing_key, existing_lock in list(self._locks.items()):
                if not existing_lock.locked():
                    self._locks.pop(existing_key, None)
                    if len(self._locks) < self._max_locks:
                        break
        lock = asyncio.Lock()
        self._locks[key] = lock
        return lock


def get_cache(app: FastAPI) -> AppHealthCache:
    """Return the app's 5-second per-role health summary cache."""
    cache: AppHealthCache | None = getattr(app.state, "fork_app_health_cache", None)
    if cache is None:
        cache = AppHealthCache()
        app.state.fork_app_health_cache = cache
    return cache


def get_slow_cache(app: FastAPI) -> SlowReaderCache:
    """Return the app's 60-second cross-role cache for expensive readers."""
    cache: SlowReaderCache | None = getattr(
        app.state, "fork_app_health_slow_cache", None
    )
    if cache is None:
        cache = SlowReaderCache()
        app.state.fork_app_health_slow_cache = cache
    return cache


def _get_failure_tracker(app: FastAPI) -> _ReaderFailureTracker:
    tracker: _ReaderFailureTracker | None = getattr(
        app.state, "fork_app_health_failures", None
    )
    if tracker is None:
        tracker = _ReaderFailureTracker()
        app.state.fork_app_health_failures = tracker
    return tracker


def _get_keyed_locks(
    app: FastAPI,
) -> _KeyedAsyncLocks[tuple[str, tuple[str, ...]]]:
    locks: _KeyedAsyncLocks[tuple[str, tuple[str, ...]]] | None = getattr(
        app.state, "fork_app_health_locks", None
    )
    if locks is None:
        locks = _KeyedAsyncLocks()
        app.state.fork_app_health_locks = locks
    return locks


def get_history_cache(app: FastAPI) -> AppHealthHistoryCache:
    """Return the app's short per-range health history cache."""
    cache: AppHealthHistoryCache | None = getattr(
        app.state, "fork_app_health_history_cache", None
    )
    if cache is None:
        cache = AppHealthHistoryCache()
        app.state.fork_app_health_history_cache = cache
    return cache


def _get_history_locks(app: FastAPI) -> _KeyedAsyncLocks[HistoryRange]:
    locks: _KeyedAsyncLocks[HistoryRange] | None = getattr(
        app.state, "fork_app_health_history_locks", None
    )
    if locks is None:
        locks = _KeyedAsyncLocks()
        app.state.fork_app_health_history_locks = locks
    return locks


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
    """Extract the longest configured continuous/motion retention across cameras."""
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
    """Return the oldest recording start_time via the recordings_start_time index.

    Migration 020 created `recordings_start_time (start_time)`, which SQLite
    satisfies with a single covering-index B-tree seek (`SEARCH recordings
    USING COVERING INDEX recordings_start_time`).
    """
    value: Any = Recordings.select(fn.MIN(Recordings.start_time)).scalar()
    if value is None:
        return None
    if isinstance(value, datetime):
        return value.timestamp()
    if isinstance(value, (int, float)):
        return float(value)
    return None


async def _run_reader(
    name: str,
    reader: Callable[[], Awaitable[tuple[T | None, bool]]],
    tracker: _ReaderFailureTracker,
) -> tuple[T | None, str | None]:
    """Run one sub-reader, catching any exception and logging once per streak.

    `reader()` returns `(value, available)`: `available=False` marks the reader
    unavailable without raising (for example when a required component is absent).
    """
    try:
        value, available = await reader()
    except Exception as err:
        tracker.record_failure(name, err)
        return None, name
    if not available:
        return None, name
    tracker.record_success(name)
    return value, None


async def _run_cached_slow_reader(
    name: str,
    reader: Callable[[], Awaitable[tuple[T | None, bool]]],
    slow_cache: SlowReaderCache,
    tracker: _ReaderFailureTracker,
) -> tuple[T | None, str | None]:
    """Serve an expensive reader from the shared slow cache when fresh."""
    hit, cached = slow_cache.get(name)
    if hit:
        return cached, None
    value, err_name = await _run_reader(name, reader, tracker)
    if err_name is None:
        slow_cache.set(name, value)
    return value, err_name


async def _fetch_stats(app: Any) -> tuple[dict[str, Any] | None, bool]:
    emitter = getattr(app, "stats_emitter", None)
    if emitter is None:
        return None, False
    raw = await asyncio.to_thread(emitter.get_latest_stats)
    if not isinstance(raw, Mapping) or not raw:
        return None, False
    return dict(raw), True


async def _fetch_camera_history(app: Any) -> tuple[dict[str, Any] | None, bool]:
    emitter = getattr(app, "stats_emitter", None)
    history = getattr(emitter, "camera_history", None)
    if history is None:
        return None, False
    data = await asyncio.to_thread(history.read, "24h")
    if not isinstance(data, Mapping):
        return None, False
    return dict(data), True


async def _fetch_recording_health(app: Any) -> tuple[dict[str, Any] | None, bool]:
    emitter = getattr(app, "stats_emitter", None)
    rec_health = getattr(emitter, "recording_health", None)
    if rec_health is None:
        return None, False
    data = await asyncio.to_thread(rec_health.read, "24h")
    if not isinstance(data, Mapping):
        return None, False
    return dict(data), True


async def _fetch_go2rtc(
    app: Any, config: FrigateConfig
) -> tuple[dict[str, Any] | None, bool]:
    snapshot = await asyncio.to_thread(get_go2rtc_reader(app).read)
    stream_names = camera_stream_names(config)
    sources = configured_sources(config)
    return camera_states(snapshot, stream_names, sources), True


async def _fetch_pings(app: Any) -> tuple[dict[str, Any] | None, bool]:
    raw = getattr(app.state, "fork_camera_ping", None)
    if raw is None:
        return None, True
    if not isinstance(raw, Mapping):
        raise TypeError("fork_camera_ping is not a mapping")
    return dict(raw), True


async def _fetch_storage_usages(app: Any) -> tuple[dict[str, Any] | None, bool]:
    maintainer = getattr(app, "storage_maintainer", None)
    if maintainer is None:
        return None, False
    data = await asyncio.to_thread(maintainer.calculate_camera_usages)
    if not isinstance(data, Mapping):
        return None, False
    return dict(data), True


async def _fetch_notices(app: Any) -> tuple[list[dict[str, Any]] | None, bool]:
    registry = getattr(app, "notice_registry", None)
    if registry is None:
        return None, False
    data = await asyncio.to_thread(registry.active, False)
    if not isinstance(data, list):
        return None, False
    return list(data), True


async def _fetch_updates(config: FrigateConfig) -> tuple[dict[str, Any] | None, bool]:
    if not config.telemetry.version_check:
        return None, True
    state = get_checker().cached_state()
    if state is None:
        return None, True
    return dict(state), True


async def _fetch_detector_baselines(
    config: FrigateConfig,
) -> tuple[dict[str, float] | None, bool]:
    if not config.telemetry.stats.history.enabled:
        return None, True
    samples, resolution = await asyncio.to_thread(
        read_history, _BASELINE_WINDOW_SECONDS, _BASELINE_POINTS
    )
    return compute_detector_baselines(samples, resolution_seconds=resolution), True


async def _fetch_oldest_recording() -> tuple[float | None, bool]:
    oldest = await asyncio.to_thread(_read_oldest_recording)
    return oldest, True


async def _fetch_restarts_24h() -> tuple[int | None, bool]:
    restarts = await asyncio.to_thread(read_restarts_24h)
    return restarts, True


async def _collect_and_build(
    app: Any,
    role: Literal["admin", "viewer"],
    allowed_cameras: list[str],
) -> dict[str, Any]:
    """Gather all sub-readers with failure isolation and build the response."""
    config: FrigateConfig = app.frigate_config
    slow_cache = get_slow_cache(app)
    tracker = _get_failure_tracker(app)

    reader_specs: list[tuple[str, Awaitable[tuple[Any, str | None]]]] = [
        ("stats", _run_reader("stats", lambda: _fetch_stats(app), tracker)),
        (
            "camera_history",
            _run_reader("camera_history", lambda: _fetch_camera_history(app), tracker),
        ),
        (
            "recording_health",
            _run_reader(
                "recording_health", lambda: _fetch_recording_health(app), tracker
            ),
        ),
        (
            "go2rtc",
            _run_reader("go2rtc", lambda: _fetch_go2rtc(app, config), tracker),
        ),
        ("ping", _run_reader("ping", lambda: _fetch_pings(app), tracker)),
        (
            "storage_usages",
            _run_cached_slow_reader(
                "storage_usages",
                lambda: _fetch_storage_usages(app),
                slow_cache,
                tracker,
            ),
        ),
        ("notices", _run_reader("notices", lambda: _fetch_notices(app), tracker)),
        (
            "updates",
            _run_reader("updates", lambda: _fetch_updates(config), tracker),
        ),
        (
            "system_history",
            _run_cached_slow_reader(
                "system_history",
                lambda: _fetch_detector_baselines(config),
                slow_cache,
                tracker,
            ),
        ),
        (
            "oldest_recording",
            _run_cached_slow_reader(
                "oldest_recording",
                _fetch_oldest_recording,
                slow_cache,
                tracker,
            ),
        ),
        (
            "start_log",
            _run_reader("start_log", _fetch_restarts_24h, tracker),
        ),
    ]

    raw_results = await asyncio.gather(
        *(coro for _, coro in reader_specs),
        return_exceptions=True,
    )

    values: dict[str, Any] = {}
    unavailable: list[str] = []
    for (name, _), result in zip(reader_specs, raw_results):
        if isinstance(result, BaseException):
            if isinstance(
                result, (asyncio.CancelledError, KeyboardInterrupt, SystemExit)
            ):
                raise result
            tracker.record_failure(name, result)
            values[name] = None
            unavailable.append(name)
            continue
        value, err_name = result
        values[name] = value
        if err_name is not None:
            unavailable.append(err_name)

    return build_app_health(
        now=time.time(),
        role=role,
        allowed_cameras=allowed_cameras,
        cameras_config=_extract_cameras_config(config),
        stats=values["stats"],
        camera_history=values["camera_history"],
        recording_health=values["recording_health"],
        go2rtc=values["go2rtc"],
        pings=values["ping"],
        storage_usages=values["storage_usages"],
        notices=values["notices"],
        updates=values["updates"],
        detector_baselines=values["system_history"],
        detector_types=_extract_detector_types(config),
        days_configured=_extract_retention_days(config),
        oldest_recording=values["oldest_recording"],
        service_restarts_24h=values["start_log"],
        version_fallback=VERSION,
        record_dir=RECORD_DIR,
        unavailable=unavailable,
    )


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

    async with _get_keyed_locks(app).for_key(cache_key):
        cached = cache.get(cache_key)
        if cached is not None:
            return cached
        payload = await _collect_and_build(app, role, allowed_cameras)
        cache.set(cache_key, payload)
        return payload


@router.get(
    "/fork/app/health/history",
    response_model=AppHealthHistoryResponse,
    dependencies=[Depends(allow_any_authenticated())],
)
async def app_health_history(
    request: Request,
    window: Annotated[
        HistoryRange,
        Query(alias="range", description="History window: 1h, 24h, or 7d"),
    ] = "24h",
) -> dict[str, Any]:
    """Return bucketed system, detector, and storage history for Frigate Viewer.

    Args:
        request: Incoming request carrying the Frigate app state and config.
        window: Requested history window (`1h`, `24h`, or `7d`, default `24h`).

    Returns:
        Bucketed history series with at most 48 points per series and null for
        cells without data.
    """
    app: Any = request.app
    config: FrigateConfig = app.frigate_config
    if not config.telemetry.stats.history.enabled:
        return build_app_health_history(window, now=time.time(), status="disabled")

    cache = get_history_cache(app)
    cached = cache.get(window)
    if cached is not None:
        return cached

    async with _get_history_locks(app).for_key(window):
        cached = cache.get(window)
        if cached is not None:
            return cached
        tracker = _get_failure_tracker(app)
        window_seconds, _ = HISTORY_RANGES[window]
        try:
            samples, _ = await asyncio.to_thread(
                read_history, window_seconds, HISTORY_MAX_POINTS
            )
        except Exception as err:
            tracker.record_failure(f"history:{window}", err)
            payload = build_app_health_history(
                window, now=time.time(), status="unavailable"
            )
            cache.set(window, payload)
            return payload
        tracker.record_success(f"history:{window}")
        payload = build_app_health_history(
            window, now=time.time(), samples=samples, status="ok"
        )
        cache.set(window, payload)
        return payload
