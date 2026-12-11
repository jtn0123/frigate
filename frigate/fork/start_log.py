"""Fork (I192): persistent Frigate process start log for 24-hour restart counts.

Appends the current epoch timestamp at Frigate boot to a compact JSON file
under `CONFIG_DIR`, retaining 30 days of history so restarts after long uptime
still know an earlier start existed while the very first start after install is
not counted as a restart.
"""

from __future__ import annotations

import json
import logging
import math
import os
import tempfile
import threading
import time
from collections.abc import Iterable
from pathlib import Path
from typing import Any

from frigate.const import CONFIG_DIR

logger = logging.getLogger(__name__)

START_LOG_PATH = Path(CONFIG_DIR) / ".start_log.json"
RETENTION_SECONDS = 30 * 86400
RESTART_WINDOW_SECONDS = 86400
MAX_FILE_BYTES = 1024 * 1024
MAX_ENTRIES = 10_000

_warn_lock = threading.Lock()
_warned_corrupt: set[Path] = set()


def _warn_corrupt_once(path: Path, detail: str) -> None:
    """Log a corrupt start log at warning once per path until a clean write."""
    with _warn_lock:
        first = path not in _warned_corrupt
        _warned_corrupt.add(path)
    if first:
        logger.warning("Start log %s is corrupt (%s); starting fresh", path, detail)
    else:
        logger.debug("Start log %s still corrupt (%s); starting fresh", path, detail)


def _clear_corrupt_warning(path: Path) -> None:
    with _warn_lock:
        _warned_corrupt.discard(path)


def _parse_payload(raw_text: str) -> list[float]:
    """Decode and validate a serialized start log payload."""
    data: Any = json.loads(raw_text)
    if not isinstance(data, dict) or data.get("version") != 1:
        raise ValueError("unexpected start log schema")
    raw_starts = data.get("starts")
    if not isinstance(raw_starts, list):
        raise ValueError("starts must be a list")

    starts: list[float] = []
    for item in raw_starts:
        if isinstance(item, bool) or not isinstance(item, (int, float)):
            raise ValueError("start timestamp is not numeric")
        ts = float(item)
        if not math.isfinite(ts):
            raise ValueError("start timestamp is not finite")
        starts.append(ts)

    starts.sort()
    return starts


def read_starts(path: Path = START_LOG_PATH) -> list[float] | None:
    """Read recorded boot timestamps from `path`.

    Returns `None` when the file does not exist yet. Raises `ValueError` when
    the file is corrupt or exceeds the size limit, and `OSError` on read errors.
    """
    try:
        size = path.stat().st_size
    except FileNotFoundError:
        return None
    if size > MAX_FILE_BYTES:
        raise ValueError("start log exceeds size limit")
    try:
        raw_text = path.read_text(encoding="utf-8")
    except FileNotFoundError:
        return None
    return _parse_payload(raw_text)


def count_restarts(
    starts: Iterable[float],
    now: float,
    window_seconds: float = RESTART_WINDOW_SECONDS,
) -> int:
    """Count starts within `window_seconds` of `now` that followed an earlier start.

    The earliest recorded start has no preceding start, so a fresh install's
    initial boot returns 0. A start at `ts == now - window_seconds` is included;
    any start strictly older than `now - window_seconds` is excluded.
    """
    ordered = sorted(
        float(ts)
        for ts in starts
        if not isinstance(ts, bool)
        and isinstance(ts, (int, float))
        and math.isfinite(float(ts))
    )
    if len(ordered) < 2:
        return 0
    cutoff = now - window_seconds
    return sum(1 for ts in ordered[1:] if ts >= cutoff)


def read_restarts_24h(
    path: Path = START_LOG_PATH,
    now: float | None = None,
) -> int | None:
    """Return Frigate restarts over the last 24 hours, or None if no log exists.

    Raises `ValueError` or `OSError` if the file exists but cannot be parsed or
    read so callers can isolate and report the failure.
    """
    starts = read_starts(path)
    if starts is None:
        return None
    moment = time.time() if now is None else float(now)
    return count_restarts(starts, moment)


def record_start(
    path: Path = START_LOG_PATH,
    now: float | None = None,
) -> list[float]:
    """Append the current boot timestamp to `path`, pruning entries past 30 days.

    Tolerates missing or corrupt files by starting fresh (logging once at
    warning on corruption) and writes atomically via a sibling temporary file.
    Filesystem errors are logged and suppressed so boot never fails.
    """
    moment = time.time() if now is None else float(now)
    try:
        existing = read_starts(path)
        starts = list(existing) if existing is not None else []
    except (ValueError, UnicodeDecodeError) as err:
        _warn_corrupt_once(path, str(err))
        starts = []
    except OSError as err:
        logger.warning("Could not read start log %s (%s)", path, type(err).__name__)
        return []

    cutoff = moment - RETENTION_SECONDS
    starts.append(moment)
    starts = sorted(ts for ts in starts if ts >= cutoff)[-MAX_ENTRIES:]

    payload = {"version": 1, "starts": starts}
    staged: Path | None = None
    try:
        path.parent.mkdir(parents=True, exist_ok=True)
        with tempfile.NamedTemporaryFile(
            "w",
            dir=path.parent,
            prefix=path.name,
            suffix=".tmp",
            delete=False,
            encoding="utf-8",
        ) as handle:
            staged = Path(handle.name)
            json.dump(payload, handle, separators=(",", ":"), allow_nan=False)
            handle.flush()
            os.fsync(handle.fileno())
        staged.replace(path)
        _clear_corrupt_warning(path)
    except OSError as err:
        logger.warning("Could not write start log %s (%s)", path, type(err).__name__)
    finally:
        if staged is not None:
            try:
                staged.unlink(missing_ok=True)
            except OSError:
                logger.warning("Could not remove staged start log %s", staged)

    return starts
