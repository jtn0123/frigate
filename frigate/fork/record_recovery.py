"""Recover dedicated recorders that stopped producing segments during an outage."""

from datetime import datetime
from typing import TYPE_CHECKING, Any

from frigate.const import STREAM_TYPE_MAIN
from frigate.util.builtin import get_record_segment_time

if TYPE_CHECKING:
    from frigate.video.ffmpeg import CameraWatchdog


def reconnect_window(
    watchdog: "CameraWatchdog", process: dict[str, Any], now: datetime
) -> int | None:
    """Shorten the stale window only for a known outage with no recording progress."""
    if (
        not watchdog.reconnect_timestamps
        or process.get("roles") != ["record"]
        or not watchdog.main_cache_reported
        or watchdog._last_detect_status != "online"
        or watchdog.camera_fps.value <= 0
        or process["process"].poll() is not None
    ):
        return None

    # A fresh segment in cache rules out a stalled producer even if the storage
    # worker hasn't validated it yet. Never accelerate first startup, either.
    reconnect = watchdog.reconnect_timestamps[-1]
    valid = watchdog.latest_valid_segment_time[STREAM_TYPE_MAIN]
    latest = max(
        valid,
        watchdog.latest_cache_segment_time[STREAM_TYPE_MAIN],
        watchdog.latest_invalid_segment_time[STREAM_TYPE_MAIN],
    )
    if valid <= 0 or latest >= reconnect:
        return None

    # Allow two full segments after detect reconnects. The extra 30s accounts
    # for publication lag and the start timestamps used by the maintainer.
    segment = get_record_segment_time(watchdog.config)
    window = 2 * segment + 30
    timestamp = now.timestamp()
    if (
        0 < segment
        and 2 * segment <= timestamp - reconnect < 90
        and timestamp - latest > window
        and window < watchdog.record_stale_threshold[STREAM_TYPE_MAIN]
    ):
        return window
    return None
