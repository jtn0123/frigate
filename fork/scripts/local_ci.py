#!/usr/bin/env python3
"""Runs the fork's CI on this machine and reports it to GitHub (I163).

GitHub Actions can stop running for the repository (it did in November 2026),
and pull requests then cannot merge, because next requires "Checks passed".
This runs the same jobs here and posts their result to the commit as a
"Checks passed" status, which satisfies that rule (the rule accepts the status
from any source).

    fork/scripts/local_ci.py pr 252          # one pull request
    fork/scripts/local_ci.py ref next        # a branch head, every job
    fork/scripts/local_ci.py watch           # every open pull request, then poll
    fork/scripts/local_ci.py pr 252 --no-post   # run without reporting
    fork/scripts/local_ci.py verify --full <sha>   # match a status to its run

A pull request is tested as CI tests it: its head merged into its base, in a
worktree of its own (frigate-wt/ci), with the jobs fork/scripts/ci-changes.sh
picks for the change. Those run through fork/scripts/check.sh --gates from
this checkout, so the gate list is always the current one. ci-changes.sh's
android area selects the Android gate, and its android_device area the
instrumented tests on an emulator; --device asks for those for any change and
also permits a phone. A push (ref) runs every job.

Each run writes a record beside its log (D89): the commits tested, every
gate's result, the device tests and the log's SHA-256. The status names the
record's digest, and verify matches a "Checks passed" status to a record on
this machine, so a status posted by hand cannot clear make promote.

Not run here: the Sonar quality gate, which needs the owner's SONAR_TOKEN.
The status description says so.

Only branches of this repository are run. A pull request from another
repository's fork could run anything on this machine, so it is refused.
"""

from __future__ import annotations

import argparse
import datetime
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import time
import xml.etree.ElementTree as ET
from dataclasses import asdict, dataclass, field
from pathlib import Path
from xml.parsers import expat

from ci_lock import release, take

CONTEXT = "Checks passed"
SCRIPTS = Path(__file__).resolve().parent
DOCKER_LOCK = "/tmp/frigate-docker.lock"
ANDROID_LOCK = "/tmp/frigate-android.lock"
# Every gate check.sh --gates knows, in the order CI's jobs list them.
ALL_GATES = (
    "gitleaks",
    "lint",
    "typecheck",
    "ratchet",
    "i18n",
    "android",
    "build",
    "e2e",
    "vitest",
    "python",
    "coverage",
    "ruff",
    "mypy_fork",
    "scripts",
    "locks",
    "runtime",
    "audio",
)
DOCKER_GATES = {"python", "runtime", "audio"}
# Pending statuses older than this are from a run that died.
STALE_PENDING_S = 4 * 3600
DESCRIPTION_MAX = 140
# Hex digits of a run record's SHA-256 that its status names.
DIGEST_LEN = 12
# Device test outcomes a passing run can have.
DEVICE_OK = ("passed", "not_selected", "no_device")


@dataclass(frozen=True)
class Target:
    """A commit to test and where its status goes."""

    label: str
    sha: str  # the commit the status is posted to
    base: str | None  # merged in before testing (a pull request's base)
    everything: bool  # run every job, as CI does for a push


def utc_now() -> str:
    """The current time in UTC, to the second."""
    return datetime.datetime.now(datetime.UTC).isoformat(timespec="seconds")


def file_sha256(path: Path) -> str:
    with path.open("rb") as handle:
        return hashlib.file_digest(handle, "sha256").hexdigest()


def record_digest(payload: bytes) -> str:
    """The short digest a status names for a run record's bytes."""
    return hashlib.sha256(payload).hexdigest()[:DIGEST_LEN]


@dataclass
class RunRecord:
    """What one run tested and how it ended, saved as JSON beside its log (D89).

    The record lives only on this machine: the log holds local paths, so
    neither is uploaded. The status names the record's digest instead.
    """

    sha: str  # the commit the status is posted to
    target: str  # "#252", or the branch a ref run tested
    started: str = field(default_factory=utc_now)
    ended: str | None = None
    base_sha: str | None = None  # the pull request's base, merged in
    merge_base: str | None = None  # of the head and that base
    tested_sha: str | None = None  # what the gates ran on (the merge, for a PR)
    gates: dict[str, str] = field(default_factory=dict)  # passed/failed/not_run
    # Full logs of failed gates, relative to the run log's directory.
    failed_gate_logs: dict[str, str] = field(default_factory=dict)
    device_tests: str = "not_selected"  # or passed, failed, no_device
    state: str = "error"  # success or failure once the run finishes
    log_sha256: str = ""

    def save(self, log: Path) -> str:
        """Writes the record beside its finished log; returns its digest."""
        self.ended = utc_now()
        self.log_sha256 = file_sha256(log)
        data = {
            **asdict(self),
            "android_ran": self.gates.get("android", "not_run") != "not_run",
        }
        payload = (json.dumps(data, indent=2, sort_keys=True) + "\n").encode()
        log.with_suffix(".json").write_bytes(payload)
        return record_digest(payload)


def ci_home() -> Path:
    """The runner's venv, logs and run records."""
    return Path(os.environ.get("FORK_CI_HOME", Path.home() / ".cache" / "frigate-ci"))


class Refused(Exception):
    """The target must not run on this machine."""


def run(cmd: list[str], cwd: Path | None = None, check: bool = True) -> str:
    """Runs a command and returns its stdout."""
    result = subprocess.run(cmd, cwd=cwd, check=check, capture_output=True, text=True)
    return result.stdout.strip()


def gates_for(areas: dict[str, bool], everything: bool) -> list[str]:
    """Maps ci-changes.sh's areas to check.sh gates, the way CI maps them to jobs.

    The secrets scan runs for every change, like CI's gitleaks job.
    """
    if everything:
        return list(ALL_GATES)
    wanted = {"gitleaks"}
    if areas.get("web"):
        wanted |= {"lint", "typecheck", "ratchet", "i18n", "build", "e2e"}
    if areas.get("android") or areas.get("android_device"):
        wanted.add("android")
    if areas.get("coverage"):
        wanted |= {"vitest", "python", "coverage"}
    if areas.get("python"):
        wanted |= {"ruff", "mypy_fork", "scripts", "locks"}
    if areas.get("backend"):
        wanted |= {"runtime", "audio"}
    return [gate for gate in ALL_GATES if gate in wanted]


def parse_areas(output: str) -> dict[str, bool]:
    """Reads ci-changes.sh's key=value lines."""
    areas: dict[str, bool] = {}
    for line in output.splitlines():
        key, sep, value = line.partition("=")
        if sep:
            areas[key.strip()] = value.strip() == "true"
    return areas


def read_gate_report(report: Path, record: RunRecord) -> None:
    """Records check.sh's exit code for each gate and lists failed gates' logs.

    check.sh writes `<gate>=<exit code>` lines to `results` and copies each
    failed gate's full log beside it (FORK_GATE_REPORT). A gate with no line
    stays not_run, which fails the run. The directory is kept only when it
    holds a log.
    """
    results = report / "results"
    lines = results.read_text().splitlines() if results.exists() else []
    for line in lines:
        name, _, code = line.partition("=")
        if name in record.gates:
            record.gates[name] = "passed" if code == "0" else "failed"
    results.unlink(missing_ok=True)
    for path in sorted(report.glob("*.log")):
        record.failed_gate_logs[path.stem] = f"{report.name}/{path.name}"
    if not record.failed_gate_logs:
        report.rmdir()


def read_junit(report: Path) -> ET.Element:
    """Parse Gradle's plain XML with the CI bootstrap interpreter's stdlib."""

    def reject_doctype(
        name: str, system_id: str | None, public_id: str | None, internal: int
    ) -> None:
        raise ValueError("JUnit reports cannot declare a DOCTYPE")

    tree = ET.TreeBuilder()
    parser = expat.ParserCreate()
    parser.StartDoctypeDeclHandler = reject_doctype
    parser.StartElementHandler = tree.start
    parser.EndElementHandler = tree.end
    parser.CharacterDataHandler = tree.data
    with report.open("rb") as handle:
        parser.ParseFile(handle)
    return tree.close()


def junit_error(root: ET.Element) -> str | None:
    """Describe a failing or empty connected Android test report."""
    if root.tag not in ("testsuite", "testsuites"):
        return f"invalid JUnit root {root.tag}"
    cases = list(root.iter("testcase"))
    for case in cases:
        name = case.get("name", "(unnamed)")
        for issue in case:
            if issue.tag in ("failure", "error"):
                detail = (
                    f"{issue.get('message', '')} {(issue.text or '').strip()}".strip()
                )
                return f"{name} {issue.tag}: {detail}"
        if name == "testRunFailed":
            return name
    for suite in root.iter():
        if suite.tag not in ("testsuite", "testsuites"):
            continue
        for key in ("errors", "failures"):
            if int(suite.get(key, "0")):
                return f"{suite.get(key)} {key}"
    tests = int(root.get("tests", str(len(cases))))
    if tests <= int(root.get("skipped", "0")) or not any(
        case.find("skipped") is None for case in cases
    ):
        return "zero tests ran"
    return None


def file_clock_ns(directory: Path) -> int:
    """Return the current time as this directory's file system records it.

    Linux stamps files from a coarse kernel clock that can trail time.time_ns()
    by a few milliseconds, so a report written right after a start time read
    from the system clock could look older than the run. A marker written in
    the same directory gives a start time from the same clock as the reports.
    """
    directory.mkdir(parents=True, exist_ok=True)
    marker = directory / ".started"
    marker.touch()
    stamp = marker.stat().st_mtime_ns
    marker.unlink()
    return stamp


def device_result_error(directory: Path, started_ns: int) -> str | None:
    """Return the first problem in this variant's connected JUnit reports."""
    reports = sorted(directory.rglob("*.xml"))
    if not reports:
        return "missing JUnit XML"
    for report in reports:
        if report.stat().st_mtime_ns < started_ns:
            return f"{report.name}: stale JUnit XML"
        try:
            reason = junit_error(read_junit(report))
        except (expat.ExpatError, ValueError) as err:
            reason = f"invalid JUnit XML: {err}"
        if reason:
            return f"{report.name}: {reason}"
    return None


def description(
    state: str, gates: list[str], device_skipped: bool = False, record: str = ""
) -> str:
    """The status line GitHub shows next to "Checks passed".

    It names no machine and no path: the status is public, and host names and
    home directories carry user names. `record` is the run record's digest.
    """
    count = len(gates)
    words = {
        "pending": f"Local CI: running {count} gates",
        "success": f"Local CI: {count} gates passed (Sonar not run)",
        "failure": f"Local CI: failed ({count} gates run)",
    }
    status = words.get(state, f"Local CI: {state}")
    if record:
        status += f", record {record}"
    if device_skipped:
        status += ", device tests not run"
    return status[:DESCRIPTION_MAX]


def find_record(logs: Path, sha: str, digest: str) -> Path | None:
    """The run record for this commit whose bytes have this digest."""
    for path in sorted(logs.glob(f"*-{sha[:9]}.json")):
        if record_digest(path.read_bytes()) == digest:
            return path
    return None


def record_problem(
    record: dict[str, object], sha: str, status: str, digest: str, full: bool
) -> str | None:
    """Why a run record does not back a success status, or None if it does."""
    gates = record.get("gates")
    device = record.get("device_tests")
    if record.get("sha") != sha:
        return f"it is for commit {record.get('sha')}"
    if record.get("state") != "success":
        return f"the run ended in {record.get('state')}"
    if not isinstance(gates, dict) or not gates:
        return "it lists no gates"
    failed = sorted(name for name, result in gates.items() if result != "passed")
    if failed:
        return "these gates did not pass: " + ", ".join(failed)
    if device not in DEVICE_OK:
        return f"the device tests {device}"
    expected = description("success", list(gates), device == "no_device", digest)
    if status != expected:
        return f"the status says {status!r}, the record gives {expected!r}"
    if full:
        if record.get("base_sha") is not None or record.get("tested_sha") != sha:
            return "it tested a merge; promotion needs a ref run of the commit"
        missing = [gate for gate in ALL_GATES if gate not in gates]
        if missing:
            return "promotion needs every gate, and these did not run: " + ", ".join(
                missing
            )
    return None


def verify(repo: str, sha: str, full: bool, logs: Path) -> str:
    """Matches a commit's "Checks passed" status to a run recorded here (D89).

    Anything holding the owner's token can post a success status, and the
    rulesets accept it from any source. A status local CI posted names the
    digest of a run record on this machine; that record must be this commit's,
    every gate in it must have passed, and its log must still hash to what the
    record says. `full` also requires a ref run with every gate. Returns a
    summary line; raises Refused with the first problem.
    """
    if not re.fullmatch(r"[0-9a-f]{40}", sha):
        raise Refused(f"{sha!r} is not a full commit SHA")
    query = f'[.statuses[] | select(.context == "{CONTEXT}")][0] // {{}}'
    status = json.loads(
        run(["gh", "api", f"repos/{repo}/commits/{sha}/status", "--jq", query]) or "{}"
    )
    state = status.get("state") or "missing"
    if state != "success":
        raise Refused(f"{CONTEXT} on {sha[:9]} is {state}, not success")
    text = str(status.get("description") or "")
    named = re.search(rf"\brecord ([0-9a-f]{{{DIGEST_LEN}}})\b", text)
    if not named:
        raise Refused(
            f"{CONTEXT} on {sha[:9]} names no run record ({text!r}), "
            "so local CI did not post it"
        )
    digest = named[1]
    path = find_record(logs, sha, digest)
    if path is None:
        raise Refused(f"no run record {digest} for {sha[:9]} in {logs}")
    record = json.loads(path.read_bytes())
    if not isinstance(record, dict):
        raise Refused(f"run record {digest} is not a JSON object")
    problem = record_problem(record, sha, text, digest, full)
    log = path.with_suffix(".log")
    if problem is None and not log.is_file():
        problem = f"its log {log.name} is missing"
    if problem is None and file_sha256(log) != record.get("log_sha256"):
        problem = f"its log {log.name} changed after the run"
    if problem:
        raise Refused(f"run record {digest} does not back the status: {problem}")
    gates = record.get("gates")
    count = len(gates) if isinstance(gates, dict) else 0
    return (
        f"{CONTEXT} on {sha[:9]} matches run record {digest}: "
        f"{count} gates passed ({path})"
    )


def check_trusted(pr: dict[str, object], owner: str) -> None:
    """Refuses pull requests whose code comes from outside this repository."""
    if pr.get("isCrossRepository"):
        raise Refused(f"#{pr.get('number')} comes from another repository")
    head_owner = pr.get("headRepositoryOwner")
    login = head_owner.get("login") if isinstance(head_owner, dict) else None
    if login and login != owner:
        raise Refused(f"#{pr.get('number')} head belongs to {login}")
    if pr.get("baseRefName") not in ("next", "main"):
        raise Refused(f"#{pr.get('number')} does not target next or main")


def needs_run(statuses: list[dict[str, object]], now: float) -> bool:
    """Whether a commit has no settled "Checks passed" status yet.

    A pending one from a run that died (older than STALE_PENDING_S) does not
    count. GitHub lists a commit's statuses newest first.
    """
    for status in statuses:
        if status.get("context") != CONTEXT:
            continue
        if status.get("state") in ("success", "failure", "error"):
            return False
        updated = str(status.get("updated_at", ""))
        try:
            stamp = datetime.datetime.fromisoformat(updated.replace("Z", "+00:00"))
        except ValueError:
            return True
        return now - stamp.timestamp() > STALE_PENDING_S
    return True


def web_install_digest(web_dir: Path) -> str:
    """Hash everything that determines web/node_modules contents.

    Covers the lockfile, the package.json postinstall command, and every file
    under web/patches/ (relative path and content) so patch edits, renames,
    additions, and deletions all invalidate the cached install.
    """
    digest = hashlib.sha256(b"web-install-ignore-scripts-v1\0")

    def feed(label: str, data: bytes) -> None:
        digest.update(label.encode("utf-8"))
        digest.update(b"\0")
        digest.update(str(len(data)).encode("ascii"))
        digest.update(b"\0")
        digest.update(data)
        digest.update(b"\0")

    feed("package-lock.json", (web_dir / "package-lock.json").read_bytes())

    package_json = web_dir / "package.json"
    postinstall = ""
    if package_json.is_file():
        data = json.loads(package_json.read_text(encoding="utf-8"))
        if not isinstance(data, dict):
            raise ValueError(
                f"{package_json} must contain a JSON object, got {type(data).__name__}"
            )
        scripts = data.get("scripts")
        if isinstance(scripts, dict) and isinstance(scripts.get("postinstall"), str):
            postinstall = scripts["postinstall"]
    feed("postinstall", postinstall.encode("utf-8"))

    patches_dir = web_dir / "patches"
    if patches_dir.is_dir():
        patch_files = sorted(
            (path for path in patches_dir.rglob("*") if path.is_file()),
            key=lambda path: path.relative_to(patches_dir).as_posix(),
        )
        for path in patch_files:
            rel = path.relative_to(patches_dir).as_posix()
            feed(f"patches/{rel}", path.read_bytes())

    return digest.hexdigest()


class Runner:
    """Runs targets in the CI worktree and posts their statuses."""

    def __init__(self, post: bool, device: bool) -> None:
        self.post_enabled = post
        self.device = device
        self.repo_root = Path(run(["git", "rev-parse", "--show-toplevel"]))
        common = Path(
            run(["git", "rev-parse", "--path-format=absolute", "--git-common-dir"])
        )
        main = common.parent
        self.worktree = Path(
            os.environ.get("FORK_CI_WORKTREE", main.parent / "frigate-wt" / "ci")
        )
        self.home = ci_home()
        self.repo = run(
            ["gh", "repo", "view", "--json", "nameWithOwner", "-q", ".nameWithOwner"],
            cwd=self.repo_root,
        )
        self.owner = self.repo.split("/")[0]

    # ---- GitHub ----

    def post(self, sha: str, state: str, text: str) -> None:
        """Posts the "Checks passed" status on a commit."""
        print(f"status {state}: {text}", flush=True)
        if not self.post_enabled:
            return
        run(
            [
                "gh",
                "api",
                "-X",
                "POST",
                f"repos/{self.repo}/statuses/{sha}",
                "-f",
                f"state={state}",
                "-f",
                f"context={CONTEXT}",
                "-f",
                f"description={text}",
            ]
        )

    def statuses(self, sha: str) -> list[dict[str, object]]:
        """The commit's statuses, newest first."""
        out = run(["gh", "api", f"repos/{self.repo}/commits/{sha}/statuses"])
        data = json.loads(out or "[]")
        return data if isinstance(data, list) else []

    def pr_target(self, number: int) -> Target:
        """Looks up an open pull request and checks it may run here."""
        fields = (
            "number,headRefOid,baseRefName,isCrossRepository,headRepositoryOwner,state"
        )
        pr = json.loads(
            run(
                ["gh", "pr", "view", str(number), "--repo", self.repo, "--json", fields]
            )
        )
        check_trusted(pr, self.owner)
        if pr.get("state") != "OPEN":
            raise Refused(f"#{number} is {str(pr.get('state')).lower()}")
        base = str(pr["baseRefName"])
        return Target(f"#{number}", str(pr["headRefOid"]), base, everything=False)

    def ref_target(self, ref: str) -> Target:
        """A branch head of this repository, tested whole as a push is."""
        self.fetch()
        sha = run(
            ["git", "rev-parse", f"refs/remotes/origin/{ref}"], cwd=self.repo_root
        )
        return Target(ref, sha, None, everything=True)

    def open_prs(self) -> list[dict[str, object]]:
        fields = "number,headRefOid,baseRefName,isCrossRepository,headRepositoryOwner"
        out = run(
            [
                "gh",
                "pr",
                "list",
                "--repo",
                self.repo,
                "--state",
                "open",
                "--limit",
                "100",
                "--json",
                fields,
            ]
        )
        data = json.loads(out or "[]")
        return data if isinstance(data, list) else []

    # ---- the worktree ----

    def fetch(self) -> None:
        run(["git", "fetch", "-q", "origin"], cwd=self.repo_root)

    def prepare(self, target: Target, record: RunRecord) -> bool:
        """Checks the target out in the CI worktree; False if it cannot merge."""
        self.fetch()
        run(
            ["git", "fetch", "-q", "origin", target.sha],
            cwd=self.repo_root,
            check=False,
        )
        if not (self.worktree / ".git").exists():
            self.worktree.parent.mkdir(parents=True, exist_ok=True)
            run(
                [
                    "git",
                    "worktree",
                    "add",
                    "-q",
                    "--detach",
                    str(self.worktree),
                    target.sha,
                ],
                cwd=self.repo_root,
            )
        git = ["git", "-c", "core.hooksPath=/dev/null"]
        run(git + ["merge", "--abort"], cwd=self.worktree, check=False)
        run(
            git + ["checkout", "-q", "--detach", "--force", target.sha],
            cwd=self.worktree,
        )
        # Keep the installed node_modules, the e2e port and Gradle's project cache.
        run(
            git
            + [
                "clean",
                "-q",
                "-ffdx",
                "-e",
                "web/node_modules",
                "-e",
                "web/.e2e-port",
                "-e",
                "fork/android/.gradle",
            ],
            cwd=self.worktree,
        )
        if target.base is None:
            return True
        record.base_sha = run(
            ["git", "rev-parse", f"origin/{target.base}"], cwd=self.worktree
        )
        # Unrelated histories have none; the merge below then fails.
        record.merge_base = (
            run(
                ["git", "merge-base", target.sha, record.base_sha],
                cwd=self.worktree,
                check=False,
            )
            or None
        )
        merged = subprocess.run(
            git
            + [
                "-c",
                "user.name=local-ci",
                "-c",
                "user.email=local-ci@localhost",
                "merge",
                "-q",
                "--no-ff",
                "--no-edit",
                record.base_sha,
            ],
            cwd=self.worktree,
            capture_output=True,
            text=True,
        )
        if merged.returncode != 0:
            run(git + ["merge", "--abort"], cwd=self.worktree, check=False)
            return False
        return True

    def install_web(self, log: Path) -> int:
        """Installs web deps without dependency lifecycle scripts when inputs changed."""
        web_dir = self.worktree / "web"
        try:
            digest = web_install_digest(web_dir)
        except (OSError, ValueError) as err:
            with log.open("a") as out:
                out.write(f"install_web: failed to hash web install inputs: {err}\n")
            return 1
        stamp = web_dir / "node_modules" / ".local-ci-lock"
        if stamp.exists() and stamp.read_text().strip() == digest:
            return 0
        rc = self.logged(
            ["npm", "ci", "--ignore-scripts", "--no-audit", "--no-fund"],
            log,
            cwd=web_dir,
        )
        if rc != 0:
            return rc
        rc = self.logged(
            ["npm", "run", "-s", "--if-present", "postinstall"], log, cwd=web_dir
        )
        if rc == 0:
            stamp.parent.mkdir(parents=True, exist_ok=True)
            stamp.write_text(digest)
        return rc

    def python_env(self, log: Path) -> dict[str, str] | None:
        """A Python 3.11 venv with the dev, Sonar and audit locks, as CI installs.

        Rebuilt when one of the locks changes. None if it cannot be built.
        """
        locks = [
            self.worktree / "fork" / name
            for name in (
                "requirements-dev.lock",
                "requirements-sonar.txt",
                "requirements-audit.txt",
            )
        ]
        digest = hashlib.sha256(
            b"".join(path.read_bytes() for path in locks)
        ).hexdigest()
        venv = self.home / "venv"
        stamp = venv / ".local-ci-locks"
        if not (stamp.exists() and stamp.read_text().strip() == digest):
            shutil.rmtree(venv, ignore_errors=True)
            steps = [
                ["uv", "venv", "-q", "--python", "3.11", str(venv)],
                [
                    "uv",
                    "pip",
                    "install",
                    "-q",
                    "--python",
                    str(venv / "bin" / "python"),
                    "--require-hashes",
                    "--only-binary",
                    ":all:",
                ]
                + [arg for path in locks for arg in ("-r", str(path))],
            ]
            for step in steps:
                if self.logged(step, log) != 0:
                    return None
            stamp.write_text(digest)
        env = dict(os.environ)
        env["PATH"] = f"{venv / 'bin'}{os.pathsep}{env.get('PATH', '')}"
        env["VIRTUAL_ENV"] = str(venv)
        return env

    # ---- running ----

    def logged(
        self,
        cmd: list[str],
        log: Path,
        cwd: Path | None = None,
        env: dict[str, str] | None = None,
    ) -> int:
        """Runs a command with its output appended to the log."""
        with log.open("a") as handle:
            handle.write(f"\n$ {' '.join(cmd)}\n")
            handle.flush()
            return subprocess.run(
                cmd,
                cwd=cwd or self.worktree,
                env=env,
                stdout=handle,
                stderr=subprocess.STDOUT,
            ).returncode

    def locked(
        self,
        lock: str,
        cmd: list[str],
        log: Path,
        cwd: Path,
        env: dict[str, str] | None = None,
    ) -> int:
        """Runs a command holding a lock directory, as the fork's agents do."""
        take(lock, cmd[0])
        try:
            return self.logged(cmd, log, cwd=cwd, env=env)
        finally:
            release(lock)

    def changes(self, base: str) -> dict[str, bool]:
        """ci-changes.sh's areas, against the base."""
        out = subprocess.run(
            [str(SCRIPTS / "ci-changes.sh"), base],
            cwd=self.worktree,
            capture_output=True,
            text=True,
            env={**os.environ, "GITHUB_OUTPUT": "/dev/stdout"},
            check=True,
        ).stdout
        return parse_areas(out)

    def test(self, target: Target) -> bool:
        """Runs one target and posts its result. True when it passed.

        One run at a time: they share the CI worktree. A runner error posts
        "error" rather than leaving the status pending.
        """
        self.home.mkdir(parents=True, exist_ok=True)
        lock = str(self.home / "run.lock")
        take(lock, f"CI {target.label}")
        try:
            return self.test_locked(target)
        except (OSError, subprocess.CalledProcessError) as err:
            self.post(target.sha, "error", "Local CI: the runner failed; see its log")
            print(f"   runner error: {err}", file=sys.stderr)
            return False
        finally:
            release(lock)

    def test_locked(self, target: Target) -> bool:
        logs = self.home / "logs"
        logs.mkdir(parents=True, exist_ok=True)
        # A unique name: the run record beside it must never be overwritten.
        with tempfile.NamedTemporaryFile(
            dir=logs,
            prefix=time.strftime("%Y%m%d-%H%M%S-"),
            suffix=f"-{target.sha[:9]}.log",
            delete=False,
        ) as handle:
            log = Path(handle.name)
        print(f"== {target.label} {target.sha[:9]}  log: {log}", flush=True)
        record = RunRecord(target.sha, target.label)
        conflict = f"Local CI: conflicts with {target.base}; merge it into the branch"
        try:
            merged = self.prepare(target, record)
            if merged:
                self.run_gates(target, record, log)
            else:
                record.state = "failure"
                with log.open("a") as out:
                    print(conflict, file=out)
        finally:
            # Also after a runner error, so every log has its record.
            digest = record.save(log)
        text = conflict
        if merged:
            no_device = record.device_tests == "no_device"
            text = description(record.state, list(record.gates), no_device, digest)
        self.post(target.sha, record.state, text)
        print(f"   {record.state}: {log}", flush=True)
        return record.state == "success"

    def run_gates(self, target: Target, record: RunRecord, log: Path) -> None:
        """Runs the gates and device tests the change needs, into the record."""
        record.tested_sha = run(["git", "rev-parse", "HEAD"], cwd=self.worktree)
        areas = self.changes(record.base_sha or "HEAD^")
        if self.device:
            areas["android_device"] = True
        gates = gates_for(areas, target.everything)
        record.gates = dict.fromkeys(gates, "not_run")
        self.post(target.sha, "pending", description("pending", gates))
        ok = self.run_jobs(record, log)
        if areas.get("android_device"):
            result = self.device_tests(log)
            outcomes = {None: "no_device", True: "passed", False: "failed"}
            record.device_tests = outcomes[result]
            ok = ok and result is not False
        record.state = "success" if ok else "failure"

    def run_jobs(self, record: RunRecord, log: Path) -> bool:
        """Runs the record's gates through check.sh and records each result."""
        gates = record.gates
        env = self.python_env(log)
        web = {"lint", "typecheck", "ratchet", "i18n", "build", "e2e", "vitest"}
        if env is None or (web & gates.keys() and self.install_web(log) != 0):
            return False
        env["FORK_DOCKER_LOCK"] = DOCKER_LOCK
        if record.base_sha:
            # Changed lines are measured against the base that was merged,
            # which a fetch in another worktree cannot move mid-run.
            env["FORK_BASE"] = record.base_sha
        report = log.with_suffix(".gates")
        report.mkdir()
        env["FORK_GATE_REPORT"] = str(report)
        check = str(SCRIPTS / "check.sh")
        code = self.logged(["bash", check, "--gates", ",".join(gates)], log, env=env)
        read_gate_report(report, record)
        if DOCKER_GATES & gates.keys():
            # Rebuilt tags leave their old images untagged; drop only those.
            self.locked(
                DOCKER_LOCK, ["docker", "image", "prune", "-f"], log, cwd=self.worktree
            )
        return code == 0 and all(result == "passed" for result in gates.values())

    def device_tests(self, log: Path) -> bool | None:
        """Run both variants on one eligible device, or return None if absent."""
        take(ANDROID_LOCK, "Android device tests")
        try:
            env = dict(os.environ)
            sdk = env.setdefault(
                "ANDROID_HOME", str(Path.home() / "Library/Android/sdk")
            )
            adb = shutil.which("adb") or str(Path(sdk) / "platform-tools/adb")
            try:
                devices = run([adb, "devices"])
            except FileNotFoundError:
                return None
            online = [
                parts[0]
                for line in devices.splitlines()
                if len(parts := line.split()) == 2 and parts[1] == "device"
            ]
            serial = next((s for s in online if s.startswith("emulator-")), None)
            if serial is None and self.device and online:
                serial = online[0]
            if serial is None:
                return None
            env["ANDROID_SERIAL"] = serial
            app = self.worktree / "fork/android"
            for variant in ("debug", "minified"):
                reports = (
                    app / "app/build/outputs/androidTest-results/connected" / variant
                )
                for old in reports.rglob("*.xml"):
                    old.unlink()
                cmd = ["./gradlew"]
                if variant == "minified":
                    cmd.append("-Pfrigate.testBuildType=minified")
                cmd.append(f":app:connected{variant.capitalize()}AndroidTest")
                started_ns = file_clock_ns(reports)
                code = self.logged(cmd, log, cwd=app, env=env)
                error = device_result_error(reports, started_ns)
                if code or error:
                    message = (
                        f"{variant} device tests: {error or f'Gradle exited {code}'}"
                    )
                    print(message, flush=True)
                    with log.open("a") as handle:
                        print(message, file=handle)
                    return False
            return True
        finally:
            release(ANDROID_LOCK)

    def watch(self, interval: int, once: bool) -> None:
        """Tests every open pull request (and next) that has no result yet."""
        while True:
            self.fetch()
            for pr in self.open_prs():
                sha = str(pr.get("headRefOid"))
                try:
                    check_trusted(pr, self.owner)
                except Refused as reason:
                    print(f"skip: {reason}", flush=True)
                    continue
                if needs_run(self.statuses(sha), time.time()):
                    base = str(pr.get("baseRefName"))
                    self.test(
                        Target(f"#{pr.get('number')}", sha, base, everything=False)
                    )
            head = self.ref_target("next")
            if needs_run(self.statuses(head.sha), time.time()):
                self.test(head)
            if once:
                return
            time.sleep(interval)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter
    )
    sub = parser.add_subparsers(dest="command", required=True)
    pr = sub.add_parser("pr", help="test one pull request")
    pr.add_argument("number", type=int)
    ref = sub.add_parser("ref", help="test a branch head with every job")
    ref.add_argument("name")
    watch = sub.add_parser(
        "watch", help="test open pull requests and next as they change"
    )
    watch.add_argument(
        "--interval", type=int, default=300, help="seconds between polls"
    )
    watch.add_argument("--once", action="store_true", help="one pass, then exit")
    for command in (pr, ref, watch):
        command.add_argument(
            "--no-post", action="store_true", help="do not post statuses"
        )
        command.add_argument(
            "--device",
            action="store_true",
            help="also run the Android instrumented tests on a connected device",
        )
    verifier = sub.add_parser(
        "verify", help="match a commit's status to a run recorded here (read only)"
    )
    verifier.add_argument("sha", help="the full commit SHA")
    verifier.add_argument(
        "--full", action="store_true", help="require a ref run with every gate"
    )
    verifier.add_argument("--repo", help="owner/name (default: this clone's)")
    args = parser.parse_args(argv)

    if args.command == "verify":
        try:
            repo = args.repo or run(
                [
                    "gh",
                    "repo",
                    "view",
                    "--json",
                    "nameWithOwner",
                    "-q",
                    ".nameWithOwner",
                ]
            )
            print(verify(repo, args.sha, args.full, ci_home() / "logs"))
        except (Refused, OSError, ValueError, subprocess.CalledProcessError) as err:
            print(f"not verified: {err}", file=sys.stderr)
            return 1
        return 0

    runner = Runner(post=not args.no_post, device=args.device)
    try:
        if args.command == "pr":
            return 0 if runner.test(runner.pr_target(args.number)) else 1
        if args.command == "ref":
            return 0 if runner.test(runner.ref_target(args.name)) else 1
        runner.watch(args.interval, args.once)
    except Refused as reason:
        print(f"refused: {reason}", file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    sys.exit(main())
