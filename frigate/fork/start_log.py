"""Fork (I192): persistent Frigate process start log for 24-hour restart counts.

Appends the current epoch timestamp at Frigate boot to a compact JSON file
under `CONFIG_DIR`, retaining 30 days of history (plus the newest prior anchor
when all older starts have aged out) so restarts after long uptime still know
an earlier start existed while the very first start after install is not
counted as a restart.
"""

from __future__ import annotations

import json
import logging
import math
import os
import tempfile
import time
from collections.abc import Iterable
from pathlib import Path
from typing import Any

from frigate.const import CONFIG_DIR

logger = logging.getLogger(__name__)

START_LOG_PATH = Path(CONFIG_DIR) / ".start_log.json"
RETENTION_SECONDS = 30 * 86400
RESTART_WINDOW_SECONDS = 86400
CLOCK_SKEW_SECONDS = 60.0
MAX_FILE_BYTES = 1024 * 1024
MAX_ENTRIES = 10_000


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


def _merge_and_prune(existing: list[float], moment: float) -> list[float]:
    """Merge `moment` into sorted `existing` starts with clock-jump and anchor safety.

    Rules:
    - If `existing` contains any entry at or before `moment + CLOCK_SKEW_SECONDS`,
      entries strictly later than `moment + CLOCK_SKEW_SECONDS` are future-dated
      outliers from an earlier bad-clock boot and are dropped.
    - If every existing entry is later than `moment + CLOCK_SKEW_SECONDS` (for
      example a boot with the clock reset to 1970, or a first boot whose clock
      was ahead), keep `existing` intact rather than wiping real history; reads
      exclude future-dated entries relative to the current clock.
    - If `moment` jumps more than `RETENTION_SECONDS` ahead of the newest prior
      entry, skip age pruning on this write so a bogus forward clock jump
      cannot wipe real history (and a restart after >30 days uptime still keeps
      the prior start).
    - Otherwise prune entries older than `moment - RETENTION_SECONDS`, keeping
      the newest pruned entry as an anchor whenever no surviving prior entry
      predates the 24-hour restart window so restarts after >30 days uptime
      keep counting accurately.
    """
    if not existing:
        return [moment]

    upper = moment + CLOCK_SKEW_SECONDS
    prior = [ts for ts in existing if ts <= upper]
    if not prior:
        return sorted([*existing, moment])[-MAX_ENTRIES:]

    if moment - prior[-1] > RETENTION_SECONDS:
        return sorted([*prior, moment])[-MAX_ENTRIES:]

    cutoff = moment - RETENTION_SECONDS
    older = [ts for ts in prior if ts < cutoff]
    recent = [ts for ts in prior if ts >= cutoff]
    anchor_cutoff = moment - RESTART_WINDOW_SECONDS
    keep_anchor = bool(older) and (not recent or recent[0] >= anchor_cutoff)
    kept = ([older[-1]] if keep_anchor else []) + recent
    kept.append(moment)
    return sorted(kept)[-MAX_ENTRIES:]


def _cleanup_stale_tmp_files(path: Path) -> None:
    """Remove leftover temp files from an interrupted earlier write."""
    try:
        candidates = list(path.parent.glob(f"{path.name}*.tmp"))
    except OSError:
        return
    for candidate in candidates:
        try:
            candidate.unlink(missing_ok=True)
        except OSError:
            logger.debug("Could not remove stale start log temp file %s", candidate)


def read_starts(path: Path = START_LOG_PATH) -> list[float] | None:
    """Read recorded boot timestamps from `path`.

    Returns `None` when the file does not exist yet. Raises `ValueError` (or
    `RecursionError` on deeply nested JSON) when the file is corrupt or exceeds
    the size limit, and `OSError` on read errors.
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
    """Count starts within `[now - window_seconds, now + CLOCK_SKEW_SECONDS]` after an earlier start.

    The earliest recorded start has no preceding start, so a fresh install's
    initial boot returns 0. Entries further in the future than
    `now + CLOCK_SKEW_SECONDS` are ignored so a bad-clock boot cannot count as
    a restart until real time catches up.
    """
    upper = now + CLOCK_SKEW_SECONDS
    ordered = sorted(
        float(ts)
        for ts in starts
        if not isinstance(ts, bool)
        and isinstance(ts, (int, float))
        and math.isfinite(float(ts))
        and float(ts) <= upper
    )
    if len(ordered) < 2:
        return 0
    cutoff = now - window_seconds
    return sum(1 for ts in ordered[1:] if cutoff <= ts <= upper)


def read_restarts_24h(
    path: Path = START_LOG_PATH,
    now: float | None = None,
) -> int | None:
    """Return Frigate restarts over the last 24 hours, or None if no log exists.

    Raises `ValueError`, `RecursionError`, or `OSError` if the file exists but
    cannot be parsed or read so callers can isolate and report the failure.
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
    """Append the current boot timestamp to `path`, pruning aged entries safely.

    Tolerates missing or corrupt files (including deeply nested JSON) by
    starting fresh and logging at warning, cleans up stale temp files from
    interrupted writes, and writes atomically via a sibling temporary file.
    All failures are logged and suppressed so boot never fails.
    """
    try:
        moment = time.time() if now is None else float(now)
        try:
            existing = read_starts(path)
            starts = list(existing) if existing is not None else []
        except OSError as err:
            logger.warning("Could not read start log %s (%s)", path, type(err).__name__)
            return []
        except Exception as err:
            logger.warning(
                "Start log %s is corrupt (%s); starting fresh",
                path,
                type(err).__name__,
            )
            starts = []

        starts = _merge_and_prune(starts, moment)
        payload = {"version": 1, "starts": starts}
        staged: Path | None = None
        try:
            path.parent.mkdir(parents=True, exist_ok=True)
            _cleanup_stale_tmp_files(path)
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
        except Exception as err:
            logger.warning(
                "Could not write start log %s (%s)", path, type(err).__name__
            )
        finally:
            if staged is not None:
                try:
                    staged.unlink(missing_ok=True)
                except OSError:
                    logger.warning("Could not remove staged start log %s", staged)

        return starts
    except Exception as err:
        logger.warning("Start log update failed (%s)", type(err).__name__)
        return []
