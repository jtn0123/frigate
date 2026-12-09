#!/usr/bin/env python3
"""Publish main as a server release from this Mac while Actions cannot (I164).

Pushing main normally starts "Fork - Build image", which publishes the image
the server pulls (ghcr.io/jtn0123/frigate:main) and a GitHub Release whose
notes end with the build marker the app's update check looks for
(frigate/fork/updates.py). When GitHub Actions does not run for this
repository, this does the same from the Mac:

1. checks origin/main out in a worktree of its own (frigate-wt/release);
2. builds the amd64 image with dependency_images.py and pushes it as :main,
   :<version> and :<sha>-amd64 (no ROCm variant: the server does not use it);
3. publishes the release fork/<version> with release_notes.py's notes.

    make release-local                                 # build, push, release
    python3 fork/scripts/release_local.py --dry-run    # only print the plan
    make release-local ARGS="--emulator qemu"          # build in Colima

The build runs in the release VM (fork/release-vm), where Rosetta runs the
amd64 steps several times faster than QEMU does in Colima (I183).

Versions are <upstream base>-<date>.local<n>, so they never collide with the
workflow's <date>.<run number>. A commit that already has a release keeps its
version and gets no second release, as in the workflow. The build and the
notes run this checkout's scripts on main's sources, so it refuses a checkout
whose fork/scripts differs from main's. The build holds the Docker lock.
Pushing needs a ghcr.io login; see fork/LOCAL-CI.md, "Publishing a release".
"""

from __future__ import annotations

import argparse
import json
import os
import re
import shutil
import subprocess
import sys
import time
from dataclasses import dataclass
from pathlib import Path

from ci_lock import release as release_lock
from ci_lock import take
from local_ci import DOCKER_LOCK, Refused, ci_home, run, verify
from previous_release import list_releases, newest_server_release

SCRIPTS = Path(__file__).resolve().parent
REPO = "jtn0123/frigate"
BUILDER = "frigate-release"
# The workflow's BuildKit setting: two operations at a time bounds memory.
BUILDKITD_CONFIG = "[worker.oci]\n  max-parallelism = 2\n"
SERVER_TAG_PREFIX = "fork/"
# The docker context of the Lima VM fork/release-vm/frigate-release.yaml
# describes. Docker names a context's built-in builder after the context.
RELEASE_VM_CONTEXT = "lima-frigate-release"
COLIMA_CONTEXT = "colima"
# The amd64 emulator that fork/LOCAL-CI.md registers in Colima, pinned by digest.
BINFMT_IMAGE = (
    "tonistiigi/binfmt:qemu-v10.2.3@sha256:"
    "400a4873b838d1b89194d982c45e5fb3cda4593fbfd7e08a02e76b03b21166f0"
)
REGISTER_EMULATOR = (
    f"  docker --context {COLIMA_CONTEXT} run --privileged --rm {BINFMT_IMAGE} --uninstall qemu-x86_64\n"
    f"  docker --context {COLIMA_CONTEXT} run --privileged --rm {BINFMT_IMAGE} --install amd64"
)
# glibc's loader lists the x86-64 levels the CPU offers. QEMU before 7.2 has no
# AVX2, so it lacks x86-64-v3; Colima registers its own QEMU 7.0.0 when it
# starts, and that one crashes gcc partway through the dependency build. A
# one-step build, not a container, so the emulator checked is the builder's.
EMULATOR_PROBE = (
    "FROM debian:12@sha256:"
    "1d04200c2ece1d4d75a2a6f8e11ebce7d86a2ae28b34bb2c9cbb3ee9f4953e75\n"
    "RUN /lib64/ld-linux-x86-64.so.2 --help\n"
)


class ReleaseError(Exception):
    """A precondition failed; the message says what to do."""


@dataclass(frozen=True)
class Emulator:
    """Where a release builds, and what to do when that Docker cannot."""

    context: str
    builder: str
    # The release creates this docker-container builder itself and restarts it
    # when it started before the emulator was registered.
    own_builder: bool
    not_running: str
    no_amd64: str
    too_old: str

    def docker(self, *args: str) -> list[str]:
        """A docker command line for this emulator's context."""
        return ["docker", "--context", self.context, *args]

    def build_env(self) -> dict[str, str]:
        """The environment of dependency_images.py for this emulator.

        It takes the context from DOCKER_CONTEXT, because its --context accepts
        only the benchmark contexts and the script is part of the dependency
        key. DOCKER_HOST would override DOCKER_CONTEXT, so it is dropped.
        """
        env = dict(os.environ)
        env.pop("DOCKER_HOST", None)
        env["DOCKER_CONTEXT"] = self.context
        return env


RELEASE_VM_HELP = 'fork/LOCAL-CI.md, "The release VM"'
EMULATORS = {
    # Only dockerd's built-in builder runs amd64 steps under Rosetta: a
    # docker-container builder rejects it and quietly falls back to its own
    # QEMU, which has no x86-64-v3 (moby/buildkit#7052).
    "rosetta": Emulator(
        context=RELEASE_VM_CONTEXT,
        builder=RELEASE_VM_CONTEXT,
        own_builder=False,
        not_running=(
            "The release VM does not answer. Start it with limactl start "
            "frigate-release, using the LIMA_HOME it was created in, or create "
            f"it once as {RELEASE_VM_HELP} shows. To build in Colima under "
            "QEMU instead, pass --emulator qemu"
        ),
        no_amd64=(
            "The release VM cannot run amd64 steps. It needs Rosetta with "
            "binfmt, as fork/release-vm/frigate-release.yaml sets; recreate it "
            f"as {RELEASE_VM_HELP} shows, or pass --emulator qemu"
        ),
        too_old=(
            "The release VM's amd64 emulation lacks x86-64-v3, so it is not "
            "Rosetta. Recreate the VM from fork/release-vm/frigate-release.yaml "
            f"as {RELEASE_VM_HELP} shows, or pass --emulator qemu"
        ),
    ),
    "qemu": Emulator(
        context=COLIMA_CONTEXT,
        builder=BUILDER,
        own_builder=True,
        not_running="Docker is not running. Start it: colima start",
        no_amd64=(
            "The builder cannot build amd64 (Colima loses its emulation when it "
            "restarts). Register it, then run this again:\n" + REGISTER_EMULATOR
        ),
        too_old=(
            "The amd64 emulator is too old to compile the dependencies (Colima "
            "registers QEMU 7.0.0 when it starts, and gcc crashes under it). "
            "Register a current one, then run this again:\n"
            + REGISTER_EMULATOR
            + "\nfork/LOCAL-CI.md shows how to keep it registered across restarts."
        ),
    ),
}


@dataclass
class Plan:
    sha: str
    version: str
    released: bool
    image: str
    tags: list[str]
    previous: str | None


def released_version(releases: list[dict[str, object]], sha: str) -> str | None:
    """The version of the published server release built from sha, if any."""
    marker = f"fork-build: {sha} -->"
    for release in releases:
        tag = str(release.get("tag_name") or "")
        if (
            tag.startswith(SERVER_TAG_PREFIX)
            and not release.get("draft")
            and marker in str(release.get("body") or "")
        ):
            return tag.removeprefix(SERVER_TAG_PREFIX)
    return None


def next_version(base: str, date: str, tags: list[str]) -> str:
    """<base>-<date>.local<n>, one past the day's highest local release."""
    stem = f"{base}-{date}.local"
    pattern = re.compile(re.escape(SERVER_TAG_PREFIX + stem) + r"(\d+)")
    numbers = [int(m.group(1)) for tag in tags if (m := pattern.fullmatch(tag))]
    return f"{stem}{max(numbers, default=0) + 1}"


def image_tags(image: str, sha: str, version: str) -> list[str]:
    """The workflow's tags for a main build, minus the ROCm ones."""
    return [f"{image}:{sha[:7]}-amd64", f"{image}:{version}", f"{image}:main"]


def has_registry_login(config: Path, registry: str = "ghcr.io") -> bool:
    """Whether docker has credentials for registry (its config, not the secret)."""
    try:
        data = json.loads(config.read_text())
    except (OSError, ValueError):
        return False
    names = set(data.get("auths") or {}) | set(data.get("credHelpers") or {})
    return any(name.removeprefix("https://").rstrip("/") == registry for name in names)


def fetch_releases(repo: str) -> list[dict[str, object]]:
    """Every release of repo with its tag, draft flag and body."""
    output = run(
        [
            "gh",
            "api",
            "--paginate",
            f"repos/{repo}/releases?per_page=100",
            "--jq",
            ".[] | {tag_name, draft, body}",
        ]
    )
    return [json.loads(line) for line in output.splitlines() if line.strip()]


def plan(repo: str, repo_root: Path, sha: str) -> Plan:
    """Work out the version and tags of a release of sha."""
    releases = fetch_releases(repo)
    image = f"ghcr.io/{repo.lower()}"
    version = released_version(releases, sha)
    released = version is not None
    if version is None:
        # upstream_base.py reads sha's history and files from git, not a checkout
        base = run(
            [
                sys.executable,
                str(SCRIPTS / "upstream_base.py"),
                "--ref",
                sha,
                "--upstream",
                "origin/dev",
                "--tag",
            ],
            cwd=repo_root,
        ).removeprefix("v")
        tags = [str(release.get("tag_name") or "") for release in releases]
        version = next_version(base, time.strftime("%Y%m%d", time.gmtime()), tags)
    previous = newest_server_release(list_releases(repo))
    return Plan(
        sha, version, released, image, image_tags(image, sha, version), previous
    )


def checks_passed(repo: str, sha: str) -> bool:
    """Whether "Checks passed" on this commit is a result nothing else could post.

    A check run from the GitHub Actions app counts, since only that app can
    create one. Local CI posts a commit status, which anything holding the
    owner's token could post, so it counts only when it matches a full run
    recorded on this Mac (local_ci.py verify --full), as for make promote (D89).
    """
    hosted = run(
        [
            "gh",
            "api",
            f"repos/{repo}/commits/{sha}/check-runs?check_name=Checks+passed",
            "--jq",
            '[.check_runs[] | select(.app.slug == "github-actions")][0] // {}'
            ' | (.status == "completed" and .conclusion == "success")',
        ]
    )
    if hosted == "true":
        return True
    try:
        verify(repo, sha, True, ci_home() / "logs")
    except (Refused, OSError, ValueError) as error:
        print(f"  {sha[:9]} not verified: {error}", file=sys.stderr, flush=True)
        return False
    return True


def require_current_scripts(root: Path, sha: str) -> None:
    """Refuse a checkout whose fork/scripts differs from sha's (I176).

    The plan, the build and the notes run this checkout's scripts on sha's
    sources, so an older copy would skip newer checks or leave sections, such
    as the compatibility notes, out of the release.
    """
    stale = run(
        ["git", "diff", "--no-ext-diff", "--name-only", sha, "--", "fork/scripts"],
        cwd=root,
    )
    if stale:
        files = "\n".join(f"  {name}" for name in stale.splitlines())
        raise ReleaseError(
            f"fork/scripts in {root} differs from main {sha[:9]}:\n{files}\n"
            "Publish from a checkout of origin/main, such as one made with "
            "git switch --detach origin/main, and run it again"
        )


def require_checked_main(repo: str, root: Path, sha: str) -> None:
    """Require success on this commit or identical contents in next's history."""
    if checks_passed(repo, sha):
        return
    tree = run(["git", "rev-parse", f"{sha}^{{tree}}"], cwd=root)
    history = run(["git", "log", "--format=%H %T", "origin/next"], cwd=root)
    for line in history.splitlines():
        candidate, candidate_tree = line.split()
        if (
            candidate != sha
            and candidate_tree == tree
            and checks_passed(repo, candidate)
        ):
            return
    raise ReleaseError(
        f"Cannot publish main {sha[:9]}: no verified 'Checks passed' result "
        "for this commit or an identical tree on next; run "
        "python3 fork/scripts/local_ci.py ref next on this Mac first"
    )


def preflight(docker_config: Path, emulator: Emulator) -> None:
    """Fail before a long build when it could not push."""
    if subprocess.run(emulator.docker("info"), capture_output=True).returncode:
        raise ReleaseError(emulator.not_running)
    if not has_registry_login(docker_config):
        raise ReleaseError(
            "Docker is not signed in to ghcr.io, so the image cannot be pushed.\n"
            "The owner signs in once with a token that can write packages:\n"
            "  gh auth refresh -h github.com -s write:packages\n"
            "  gh auth token | docker login ghcr.io -u jtn0123 --password-stdin"
        )


def ensure_builder(home: Path, emulator: Emulator) -> None:
    """A builder that runs amd64 steps on an emulator that compiles reliably.

    Under QEMU it is a docker-container builder like the workflow's; in the
    release VM it is that Docker's built-in builder.
    """
    # The release VM's builder never lists amd64: BuildKit's own emulator check
    # rejects Rosetta (moby/buildkit#7052), yet the kernel runs its amd64 steps
    # under Rosetta all the same. The test build below is what shows that.
    if emulator.own_builder:
        create_builder(home, emulator)
    if "x86-64-v3 (supported" not in probe_emulator(emulator):
        raise ReleaseError(emulator.too_old)


def create_builder(home: Path, emulator: Emulator) -> None:
    """Create the docker-container builder if missing, and make it see amd64."""
    builder = emulator.builder
    if subprocess.run(
        emulator.docker("buildx", "inspect", builder), capture_output=True
    ).returncode:
        config = home / "buildkitd.toml"
        config.write_text(BUILDKITD_CONFIG)
        run(
            emulator.docker(
                "buildx",
                "create",
                "--name",
                builder,
                "--driver",
                "docker-container",
                "--buildkitd-config",
                str(config),
            )
        )
    platforms = run(emulator.docker("buildx", "inspect", "--bootstrap", builder))
    if "linux/amd64" not in platforms:
        # BuildKit looks for emulators only when it starts, and Docker restarts
        # the builder before Colima's ready provision step registers QEMU.
        run(emulator.docker("buildx", "stop", builder))
        platforms = run(emulator.docker("buildx", "inspect", "--bootstrap", builder))
    if "linux/amd64" not in platforms:
        raise ReleaseError(emulator.no_amd64)


def probe_emulator(emulator: Emulator) -> str:
    """What glibc's loader prints in an amd64 step of emulator's builder."""
    result = subprocess.run(
        emulator.docker(
            "buildx",
            "build",
            "--builder",
            emulator.builder,
            "--platform",
            "linux/amd64",
            "--no-cache",
            "--progress",
            "plain",
            "--output",
            "type=cacheonly",
            "-",
        ),
        input=EMULATOR_PROBE,
        capture_output=True,
        text=True,
    )
    if result.returncode:
        tail = "\n".join(result.stderr.strip().splitlines()[-5:])
        raise ReleaseError(f"{emulator.no_amd64}\nThe amd64 test build failed:\n{tail}")
    return result.stdout + result.stderr


def checkout(repo_root: Path, worktree: Path, sha: str) -> None:
    """Puts exactly sha in the release worktree, with nothing left over."""
    if not (worktree / ".git").exists():
        worktree.parent.mkdir(parents=True, exist_ok=True)
        run(["git", "worktree", "add", "--detach", str(worktree), sha], cwd=repo_root)
    run(["git", "checkout", "--detach", "--force", sha], cwd=worktree)
    run(["git", "clean", "-ffdxq"], cwd=worktree)
    # frigate/version.py, which the image's VERSION (and the update check) reads
    run(["make", "version"], cwd=worktree)


def build(
    release: Plan, source: Path, output: Path, rebuild: bool, emulator: Emulator
) -> None:
    """Builds and pushes the amd64 image (caller holds the fork's Docker lock)."""
    command = [
        sys.executable,
        "-u",
        str(SCRIPTS / "dependency_images.py"),
        "--source",
        str(source),
        "--repository",
        release.image,
        "--cache",
        f"{release.image}:cache",
        "--attest",
        "--amd64-tags",
        ",".join(release.tags),
        "--builder",
        emulator.builder,
        "--output",
        str(output),
    ] + (["--rebuild-dependencies"] if rebuild else [])
    subprocess.run(command, check=True, env=emulator.build_env())


def pushed_image(release: Plan, output: Path) -> str:
    """Read the pushed manifest digest from this build's Bake metadata."""
    try:
        metadata = json.loads((output / "application-metadata.json").read_text())
        digest = metadata["amd64"]["containerimage.digest"]
    except (OSError, ValueError, KeyError, TypeError) as error:
        raise ReleaseError(
            "Missing amd64 digest in the release build metadata"
        ) from error
    if not isinstance(digest, str) or not re.fullmatch(r"sha256:[a-f0-9]{64}", digest):
        raise ReleaseError("Invalid amd64 digest in the release build metadata")
    return f"{release.image}@{digest}"


MAX_ERROR_OUTPUT = 4000


def _decode_output(stream: str | bytes | None) -> str:
    """Return stripped text from a subprocess stdout/stderr field, if present."""
    if isinstance(stream, bytes):
        return stream.decode(errors="replace").strip()
    if isinstance(stream, str):
        return stream.strip()
    return ""


def _tail_output(text: str, limit: int = MAX_ERROR_OUTPUT) -> str:
    """Keep the tail of captured command output so large failures stay readable."""
    if len(text) <= limit:
        return text
    return "... (truncated)\n" + text[-limit:]


def _safe_cosign_stderr(stderr: str | bytes | None, key: str) -> str:
    """Return cosign stderr on failure with any secret material removed."""
    text = _decode_output(stderr)
    if not text or "PRIVATE KEY" in text:
        return ""
    password = os.environ.get("COSIGN_PASSWORD", "")
    if len(password) >= 4:
        text = text.replace(password, "<redacted>")
    if "PRIVATE KEY" in key or "://" in key:
        text = text.replace(key, "<cosign-key>")
    return _tail_output(text)


def sign(image: str) -> None:
    """Sign the immutable image reference when owner signing is configured."""
    key = os.environ.get("FORK_COSIGN_KEY")
    cosign = shutil.which("cosign")
    if not key or not cosign:
        print("Release image is unsigned (requires cosign and FORK_COSIGN_KEY)")
        return
    result = subprocess.run(
        [cosign, "sign", "--yes", "--key", key, image],
        stdout=subprocess.DEVNULL,
        stderr=subprocess.PIPE,
        text=True,
    )
    if result.returncode:
        detail = _safe_cosign_stderr(result.stderr, key)
        if detail:
            raise ReleaseError(f"Cosign failed to sign the pushed image:\n{detail}")
        raise ReleaseError("Cosign failed to sign the pushed image")


def publish(
    repo: str, release: Plan, repo_root: Path, output: Path, image: str
) -> None:
    """Publish release notes or refresh the digest in existing release notes."""
    tag = SERVER_TAG_PREFIX + release.version
    if release.released:
        notes = run(
            [
                "gh",
                "release",
                "view",
                tag,
                "-R",
                repo,
                "--json",
                "body",
                "--jq",
                ".body",
            ]
        )
    else:
        notes = run(
            [
                sys.executable,
                str(SCRIPTS / "release_notes.py"),
                "--ref",
                release.sha,
                "--upstream",
                "origin/dev",
                "--image",
                f"{release.image}:{release.version}",
            ]
            + (["--previous", release.previous] if release.previous else []),
            cwd=repo_root,
        )
    # Keep the app's build marker at the end and retain owner edits on rebuild.
    prefix = "Published image digest: "
    if notes.startswith(prefix):
        notes = notes.partition("\n")[2].removeprefix("\n")
    notes_file = output / "notes.md"
    notes_file.write_text(f"{prefix}`{image}`\n\n{notes}\n")
    if release.released:
        run(["gh", "release", "edit", tag, "-R", repo, "--notes-file", str(notes_file)])
        return
    run(
        [
            "gh",
            "release",
            "create",
            SERVER_TAG_PREFIX + release.version,
            "-R",
            repo,
            "--target",
            release.sha,
            "--title",
            release.version,
            "--notes-file",
            str(notes_file),
            "--latest",
        ]
    )


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--dry-run", action="store_true", help="print the plan only")
    parser.add_argument(
        "--rebuild-dependencies",
        action="store_true",
        help="refresh system packages, bypassing the dependency layer cache",
    )
    parser.add_argument(
        "--emulator",
        choices=sorted(EMULATORS),
        default="rosetta",
        help="build in the release VM under Rosetta (default) or in Colima under QEMU",
    )
    args = parser.parse_args(argv)
    emulator = EMULATORS[args.emulator]
    home = Path(
        os.environ.get("FORK_RELEASE_HOME", Path.home() / ".cache" / "frigate-release")
    )
    docker_config = (
        Path(os.environ.get("DOCKER_CONFIG", Path.home() / ".docker")) / "config.json"
    )
    failed_build_dir: Path | None = None
    try:
        repo_root = Path(run(["git", "rev-parse", "--show-toplevel"]))
        common = Path(
            run(["git", "rev-parse", "--path-format=absolute", "--git-common-dir"])
        )
        worktree = Path(
            os.environ.get(
                "FORK_RELEASE_WORKTREE", common.parent.parent / "frigate-wt" / "release"
            )
        )
        run(
            ["git", "fetch", "-q", "--tags", "origin", "main", "next", "dev"],
            cwd=repo_root,
        )
        sha = run(["git", "rev-parse", "origin/main"], cwd=repo_root)
        require_current_scripts(repo_root, sha)
        release = plan(REPO, repo_root, sha)
        print(f"main {sha[:9]} as {release.version}", flush=True)
        for tag in release.tags:
            print(f"  image {tag}", flush=True)
        if release.released:
            print(f"  release fork/{release.version} exists; not publishing it again")
        else:
            print(f"  release fork/{release.version} (previous: {release.previous})")
        print(f"  builder {emulator.builder} ({args.emulator})", flush=True)
        if args.dry_run:
            return 0
        require_checked_main(REPO, repo_root, sha)
        preflight(docker_config, emulator)
        home.mkdir(parents=True, exist_ok=True)
        checkout(repo_root, worktree, sha)
        # Hold the Docker lock once across builder setup/probe and build so no
        # CI job runs beside either; the release VM holds it too because
        # running beside Colima would ask more memory of the Mac than it has.
        take(DOCKER_LOCK, "release build")
        try:
            ensure_builder(home, emulator)
            stamp = time.strftime("%Y%m%d-%H%M%S")
            output = home / "builds" / f"{stamp}-{sha[:9]}"
            output.mkdir(parents=True)
            failed_build_dir = output
            build(release, worktree, output, args.rebuild_dependencies, emulator)
            failed_build_dir = None
        finally:
            release_lock(DOCKER_LOCK)
        image = pushed_image(release, output)
        print(f"Pushed {image}", flush=True)
        sign(image)
        publish(REPO, release, repo_root, output, image)
    except ReleaseError as error:
        print(f"release-local: {error}", file=sys.stderr)
        return 1
    except subprocess.CalledProcessError as error:
        headline = f"release-local: {error}"
        if failed_build_dir is not None:
            headline += f"; logs: {failed_build_dir}"
        detail = _decode_output(error.stderr) or _decode_output(error.stdout)
        if detail:
            print(f"{headline}\n{_tail_output(detail)}", file=sys.stderr)
        else:
            print(headline, file=sys.stderr)
        return 1
    print(f"Published {release.image}:main ({release.version})", flush=True)
    return 0


if __name__ == "__main__":
    sys.exit(main())
