"""Directory locks shared with the fork's bare mkdir/rmdir clients."""

import argparse
import fcntl
import json
import os
import tempfile
import time
from collections.abc import Iterator
from contextlib import contextmanager
from pathlib import Path


@contextmanager
def _transition(lock: Path) -> Iterator[None]:
    # Serialize inspection, recovery and publication among participating clients.
    # The stable parent inode survives removal and recreation of the lock.
    fd = os.open(lock.parent, os.O_RDONLY)
    try:
        fcntl.flock(fd, fcntl.LOCK_EX)
        yield
    finally:
        os.close(fd)


def release(lock: str | Path) -> None:
    """Remove the owner record and return the directory to mkdir clients."""
    path = Path(lock)
    with _transition(path):
        (path / "owner").unlink()
        path.rmdir()


def _holder(path: Path) -> tuple[str, float, bool]:
    owner = path / "owner"
    try:
        record = json.loads(owner.read_text())
        pid = int(record["pid"])
        start = float(record["start"])
        purpose = record["purpose"]
        if pid <= 0:
            raise ValueError("invalid PID")
    except FileNotFoundError:
        age = time.time() - path.stat().st_mtime
        return "unrecorded owner", age, age > 6 * 3600
    except (KeyError, TypeError, ValueError):
        return "invalid owner record", time.time() - path.stat().st_mtime, False
    stale = False
    try:
        os.kill(pid, 0)
    except ProcessLookupError:
        stale = True
    except PermissionError:
        pass  # The process exists under another user.
    return f"{purpose} (PID {pid})", time.time() - start, stale


def take(lock: str | Path, purpose: str, pid: int | None = None) -> None:
    """Acquire a lock, reporting waits and reclaiming abandoned directories."""
    path = Path(lock)
    next_report = 0.0
    while True:
        with _transition(path):
            try:
                path.mkdir()
            except FileExistsError:
                try:
                    holder, age, stale = _holder(path)
                    if stale:
                        (path / "owner").unlink(missing_ok=True)
                        path.rmdir()
                        continue
                except FileNotFoundError:
                    continue  # A bare mkdir client just finished.
                if time.monotonic() >= next_report:
                    print(
                        f"Waiting for {path.name}: {holder}, age {age:.0f}s", flush=True
                    )
                    next_report = time.monotonic() + 60
            else:
                record = {
                    "pid": pid or os.getpid(),
                    "start": time.time(),
                    "purpose": purpose,
                }
                # Publish a complete record. A killed writer leaves a bare
                # directory eligible for age-based recovery, never partial JSON.
                with tempfile.NamedTemporaryFile(
                    mode="w", dir=path.parent, delete=False
                ) as tmp:
                    try:
                        json.dump(record, tmp)
                        tmp.flush()
                        os.replace(tmp.name, path / "owner")
                    finally:
                        Path(tmp.name).unlink(missing_ok=True)
                return
        time.sleep(15)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("take", "release"))
    parser.add_argument("lock")
    parser.add_argument("purpose", nargs="?", default="Docker gate")
    args = parser.parse_args()
    if args.action == "take":
        take(args.lock, args.purpose, os.getppid())
    else:
        release(args.lock)
