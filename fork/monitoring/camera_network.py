"""Observe go2rtc producers and RTSP TCP counters without opening camera streams."""

import argparse
import http.client
import json
import re
import sqlite3
import subprocess
import time
from collections import defaultdict
from contextlib import closing
from dataclasses import dataclass
from typing import Any

INTERVAL = 10
RETENTION = 48 * 3600
HISTORY = "/var/lib/frigate-camera-network/history.sqlite"
Producer = tuple[tuple[int, ...], int]
Socket = tuple[str, str]
Counters = tuple[int, int]


def _streams() -> dict[str, Any]:
    # A direct localhost connection avoids redirects and proxy environment variables.
    with closing(http.client.HTTPConnection("127.0.0.1", 5000, timeout=3)) as conn:
        conn.request("GET", "/api/go2rtc/streams")
        response = conn.getresponse()
        if response.status != 200:
            raise ValueError("Stream status unavailable")
        data = json.loads(response.read(2**20))
        if not isinstance(data, dict):
            raise ValueError("Invalid stream status")
        return data


def _command(*args: str) -> str:
    return subprocess.check_output(
        args, text=True, stderr=subprocess.DEVNULL, timeout=3
    )


def _sockets() -> str:
    pid = int(_command("docker", "inspect", "-f", "{{.State.Pid}}", "frigate"))
    if pid < 1:
        raise ValueError("Frigate unavailable")
    return _command(
        "nsenter",
        "-t",
        str(pid),
        "-n",
        "ss",
        "-tinpH",
        "state",
        "established",
        "( dport = :554 or dport = :80 or dport = :8554 )",
    )


@dataclass
class Baseline:
    """Internal comparison state. Neither addresses nor producer IDs go to disk."""

    producers: dict[str, Producer]
    sockets: dict[Socket, Counters]


def _producer(rows: list[dict[str, Any]]) -> Producer | None:
    active = [p for p in rows if "bytes_recv" in p]
    if not active or any(
        type(p.get("id")) is not int
        or type(p["bytes_recv"]) is not int
        or p["bytes_recv"] < 0
        for p in active
    ):
        return None
    return tuple(sorted(p["id"] for p in active)), sum(p["bytes_recv"] for p in active)


def _network(
    raw: str,
    owners: dict[str, set[str]],
    forwarded: dict[Socket, set[str]],
    previous: Baseline,
    current: Baseline,
) -> tuple[dict[str, Any], int]:
    # Main and sub often share a peer. Attribute only at the camera level.
    grouped: dict[str, list[Socket]] = defaultdict(list)
    unknown = 0
    # A local FFmpeg publisher owns both the connection to go2rtc and
    # the upstream camera socket. Require both endpoints and the same PID.
    publishers: dict[str, set[str]] = defaultdict(set)
    forwarded_peers = {peer for _, peer in forwarded}
    upstream = []
    for block in re.split(r"\n(?=\S)", raw.strip()):
        header, _, info = block.partition("\n")
        fields = header.split()
        if len(fields) < 4:
            continue
        local, peer = fields[2:4]
        match = re.fullmatch(
            r'users:\(\("ffmpeg",pid=(\d+),fd=\d+\)\)', "".join(fields[4:])
        )
        pid = match[1] if match else ""
        if peer.endswith(":8554"):
            if pid and peer == "127.0.0.1:8554":
                publishers[pid].add(local)
            continue
        if peer.endswith(":554") or (pid and peer.endswith(":80")):
            upstream.append((local, peer, pid, info))

    for local, peer, pid, info in upstream:
        names = owners.get(peer, set()).copy()
        if peer in forwarded_peers:
            endpoints = publishers.get(pid, set())
            if len(endpoints) != 1:
                unknown += 1
                continue
            matched = forwarded.get((next(iter(endpoints)), peer))
            if not matched:
                unknown += 1
                continue
            names.update(matched)
        segments = re.search(r"\bdata_segs_in:(\d+)", info)
        if len(names) != 1 or "" in names or not segments:
            unknown += 1
            continue
        key = (local, peer)
        ooo = re.search(r"\brcv_ooopack:(\d+)", info)
        current.sockets[key] = int(segments[1]), int(ooo[1]) if ooo else 0
        grouped[next(iter(names))].append(key)

    result = {}
    for name, keys in grouped.items():
        deltas = []
        for key in keys:
            old = previous.sockets.get(key)
            packets, unordered = current.sockets[key]
            if old and packets >= old[0] and unordered >= old[1]:
                deltas.append((packets - old[0], unordered - old[1]))
        result[name] = {
            "connections": len(keys),
            "comparable": len(deltas),
            "segments": sum(v[0] for v in deltas) if deltas else None,
            "out_of_order": sum(v[1] for v in deltas) if deltas else None,
        }
    return result, unknown


def sample(names: list[str], previous: Baseline) -> tuple[dict[str, Any], Baseline]:
    """Keep partial evidence on failures. Never persist API or subprocess output."""
    current = Baseline({}, {})
    try:
        streams = _streams()
    except (ValueError, OSError, http.client.HTTPException):
        return {"streams": None, "tcp": None, "unknown": None}, current

    owners: dict[str, set[str]] = defaultdict(set)
    forwarded: dict[Socket, set[str]] = defaultdict(set)
    sources = {}
    aliases = {name + "_sub": name for name in names}
    aliases.update({name: name for name in names})
    for alias, stream in streams.items():
        if not isinstance(stream, dict) or not isinstance(
            stream.get("producers"), list
        ):
            continue
        rows = [p for p in stream["producers"] if isinstance(p, dict)]
        name = aliases.get(alias)
        for producer in rows:
            addr = producer.get("remote_addr")
            if not isinstance(addr, str):
                continue
            relay = re.fullmatch(
                r"(127\.0\.0\.1:\d+) forwarded (\d+\.\d+\.\d+\.\d+)(:554|:80)?", addr
            )
            if relay:
                # A portless HTTP source must match a real FFmpeg port 80 socket.
                peer = relay[2] + (relay[3] or ":80")
                forwarded[relay[1], peer].add(name or "")
                owners[peer].add(name or "")
            elif addr.endswith(":554"):
                # Another stream on the same peer can make a match ambiguous.
                owners[addr].add(name or "")
        if not name:
            continue
        value = _producer(rows)
        if value is None:
            continue
        current.producers[alias] = value
        prior = previous.producers.get(alias)
        reset = None if prior is None else prior[0] != value[0] or prior[1] > value[1]
        sources[alias] = {
            "bytes": value[1],
            "delta": value[1] - prior[1] if prior and not reset else None,
            "reconnected": reset,
        }
    result: dict[str, Any] = {
        "streams": {alias: sources.get(alias) for alias in aliases},
        "tcp": None,
        "unknown": None,
    }
    try:
        raw = _sockets()
    except (ValueError, OSError, subprocess.SubprocessError):
        return result, current
    tcp, unknown = _network(raw, owners, forwarded, previous, current)
    result["tcp"] = {name: tcp.get(name) for name in names}
    result["unknown"] = unknown
    return result, current


def main() -> None:
    """Print one safe snapshot or record a rolling two-day history inside the CT."""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--once", action="store_true")
    parser.add_argument("cameras", nargs="+")
    args = parser.parse_args()
    if not all(re.fullmatch(r"[a-zA-Z0-9_-]{1,128}", n) for n in args.cameras):
        parser.error("Use camera names only")
    previous = Baseline({}, {})
    if args.once:
        print(json.dumps(sample(args.cameras, previous)[0]))
        return
    with closing(sqlite3.connect(HISTORY)) as db:
        db.execute(
            "CREATE TABLE IF NOT EXISTS samples(time INTEGER PRIMARY KEY, data TEXT)"
        )
        while True:
            now = int(time.time())
            row, previous = sample(args.cameras, previous)
            with db:
                db.execute(
                    "DELETE FROM samples WHERE time <= ? OR time >= ?",
                    (now - RETENTION, now),
                )
                db.execute("INSERT INTO samples VALUES (?, ?)", (now, json.dumps(row)))
            time.sleep(INTERVAL)


if __name__ == "__main__":
    main()
