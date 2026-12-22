"""Update notices from this fork's GitHub releases.

"Fork - Build image" publishes a release for every image built from `main`,
and each release body ends with a `<!-- fork-build: <sha> -->` marker
(fork/scripts/release_notes.py). `make version` puts the build's short SHA at
the end of VERSION, so finding that SHA among the releases tells which ones
are newer than the running build without parsing any version numbers.

Only the fork's repository is checked. Tracking upstream is left to the
"Fork - Upstream sync" workflow, which files an issue per upstream release.
"""

import logging
import re
import threading
import time
from collections.abc import Callable
from dataclasses import asdict, dataclass
from typing import Any

import requests
from requests.exceptions import RequestException

from frigate.version import VERSION

logger = logging.getLogger(__name__)

FORK_REPO = "jtn0123/frigate"
RELEASES_URL = f"https://api.github.com/repos/{FORK_REPO}/releases?per_page=30"
LATEST_RELEASE_URL = f"https://api.github.com/repos/{FORK_REPO}/releases/latest"

CHECK_INTERVAL_SECONDS = 24 * 60 * 60
# The anonymous GitHub API budget is shared across the whole network.
MIN_REFRESH_SECONDS = 15 * 60
FAILED_REFRESH_SECONDS = 60 * 60

BUILD_MARKER = re.compile(r"<!--\s*fork-build:\s*([0-9a-f]{7,40})\s*-->")
VERSION_SHA = re.compile(r"-([0-9a-f]{7,40})$")
FOLD_SUMMARY = re.compile(r"<summary>(.*?)</summary>")
FOLD_TAGS = re.compile(r"^\s*</?details>\s*$", re.MULTILINE)


@dataclass(frozen=True)
class ForkRelease:
    tag: str
    name: str
    sha: str
    published_at: str
    url: str
    notes: str


def clean_notes(body: str) -> str:
    """Release notes as plain markdown for the web UI: no build marker, and the
    folded "Under the hood" block as a heading, which the dialog folds."""
    body = BUILD_MARKER.sub("", body)
    body = FOLD_TAGS.sub("", body)
    body = FOLD_SUMMARY.sub(r"### \1", body)
    return re.sub(r"\n{3,}", "\n\n", body).strip()


def parse_release(raw: dict[str, Any]) -> ForkRelease | None:
    """A published fork release, or None for drafts, pre-releases and
    releases without a build marker."""
    if raw.get("draft") or raw.get("prerelease"):
        return None
    body = str(raw.get("body") or "")
    marker = BUILD_MARKER.search(body)
    if marker is None:
        return None
    tag = str(raw.get("tag_name") or "")
    return ForkRelease(
        tag=tag,
        name=str(raw.get("name") or tag.removeprefix("fork/")),
        sha=marker.group(1),
        published_at=str(raw.get("published_at") or ""),
        url=str(raw.get("html_url") or ""),
        notes=clean_notes(body),
    )


def build_sha(version: str) -> str | None:
    """The commit `make version` appended to VERSION, if any."""
    match = VERSION_SHA.search(version)
    return match.group(1) if match else None


def same_commit(a: str, b: str) -> bool:
    shortest = min(len(a), len(b))
    return shortest >= 7 and a[:shortest] == b[:shortest]


def summarize(
    version: str,
    releases: list[ForkRelease],
    checked_at: float | None,
    error: str | None,
) -> dict[str, Any]:
    """The state the web UI renders. `releases` is newest first."""
    sha = build_sha(version)
    index = next(
        (i for i, r in enumerate(releases) if sha and same_commit(r.sha, sha)),
        None,
    )
    if index is None:
        # A local build, or a release too old to be in the fetched page.
        status = "unknown" if error and not releases else "development"
    else:
        status = "up-to-date" if index == 0 else "available"

    return {
        "status": status,
        "repo": FORK_REPO,
        "current_version": version,
        "current_sha": sha,
        "current_tag": releases[index].tag if index is not None else None,
        "latest_tag": releases[0].tag if releases else None,
        "newer_count": index or 0,
        "releases": [asdict(r) for r in releases],
        "checked_at": checked_at,
        "error": error,
    }


def fetch_releases() -> list[dict[str, Any]]:
    response = requests.get(
        RELEASES_URL,
        timeout=10,
        headers={"Accept": "application/vnd.github+json"},
    )
    response.raise_for_status()
    data = response.json()
    if not isinstance(data, list):
        raise ValueError("GitHub releases response is not a list")
    return data


class ForkUpdateChecker:
    """Caches the fork's releases and refreshes them daily."""

    def __init__(
        self,
        version: str,
        fetch: Callable[[], list[dict[str, Any]]] = fetch_releases,
        clock: Callable[[], float] = time.time,
    ) -> None:
        self._version = version
        self._fetch = fetch
        self._clock = clock
        self._lock = threading.Lock()
        self._releases: list[ForkRelease] = []
        self._checked_at: float | None = None
        self._error: str | None = None
        # Fork (B6): True while one caller is fetching, outside the lock.
        self._refreshing = False

    def state(self, force: bool = False) -> dict[str, Any]:
        """Current update state, refetching when stale or when forced.

        The fetch runs outside the lock (B6), so a slow GitHub never holds up
        other callers: while one caller refreshes, the others get the cached
        state right away, which may be stale or still empty.
        """
        with self._lock:
            now = self._clock()
            age = None if self._checked_at is None else now - self._checked_at
            min_refresh = FAILED_REFRESH_SECONDS if self._error else MIN_REFRESH_SECONDS
            refresh = not self._refreshing and (
                age is None
                or age >= CHECK_INTERVAL_SECONDS
                or (force and age >= min_refresh)
            )
            if refresh:
                self._refreshing = True

        if refresh:
            self._refresh(now)

        with self._lock:
            return summarize(
                self._version, self._releases, self._checked_at, self._error
            )

    def cached_state(self) -> dict[str, Any] | None:
        """Return the last cached update state without triggering a fetch.

        Returns None before the first check has completed so callers that must
        stay fast and offline-safe never trigger an outbound GitHub request.
        """
        with self._lock:
            if self._checked_at is None:
                return None
            return summarize(
                self._version, self._releases, self._checked_at, self._error
            )

    def _refresh(self, now: float) -> None:
        """Fetch without the lock, then store the result and end the refresh."""
        # B11: what stays in place when the fetch raises something unexpected.
        error: str | None = "failed"
        releases: list[ForkRelease] | None = None
        try:
            releases = self._fetch_releases()
            error = None if releases is not None else "unreachable"
        finally:
            with self._lock:
                # Every outcome ends the refresh and counts as a check, or an
                # unexpected error would refetch on every poll with no backoff.
                self._refreshing = False
                if releases is not None:
                    self._releases = releases
                self._error = error
                self._checked_at = now

    def _fetch_releases(self) -> list[ForkRelease] | None:
        """The published releases, or None when GitHub cannot be reached."""
        try:
            raw = self._fetch()
        except (RequestException, ValueError) as err:
            logger.debug("Fork update check failed: %s", err)
            return None

        parsed = (parse_release(item) for item in raw if isinstance(item, dict))
        return [r for r in parsed if r is not None]


# All request threads in this process share the same lock and refresh budget.
_checker = ForkUpdateChecker(VERSION)


def get_checker() -> ForkUpdateChecker:
    """Return the process-wide release checker."""
    return _checker
