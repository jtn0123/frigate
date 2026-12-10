#!/usr/bin/env python3
"""Publish a kept signed Android release APK to a GitHub release.

Usage:
  scripts/publish-release.py [release_dir] [--dry-run | --publish] [--notes-file FILE]

Defaults to --dry-run (prints the plan without modifying the release dir or
calling `gh release create`). Publishing requires an explicit --publish.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import shlex
import shutil
import subprocess
import sys
from dataclasses import dataclass
from pathlib import Path

DEFAULT_REPO = "jtn0123/frigate"
TAG_PREFIX = "android-v"
APK_SOURCE_NAME = "app-release.apk"
METADATA_NAME = "metadata.properties"
MANIFEST_NAME = "release.json"
MAX_RELEASE_NOTES_CHARS = 2000
MAX_DRAFT_TITLE_CHARS = 120
SHA256_RE = re.compile(r"^[0-9a-f]{64}$")
COMMIT_SHA_RE = re.compile(r"^[0-9a-f]{40}$")
VERSION_NAME_RE = re.compile(r"^[0-9]+(?:\.[0-9]+)+(?:-[A-Za-z0-9.+_-]+)?$")
SIGNER_PREFIX = r"^(?:Signer #1|V\d+ Signer:?) certificate "
DIR_VERSION_RE = re.compile(r"^(\d+)-")
SDK_VERSION_RE = re.compile(
    r"^(?:minSdkVersion|sdkVersion):\s*'?(\d+)'?\s*$", re.MULTILINE
)
LEDGER_ID_RE = re.compile(r"^([A-Za-z]+)(\d+)$")


class PublishError(RuntimeError):
    """Raised when a release fails validation or publishing prerequisites."""


@dataclass(frozen=True)
class ReleaseMetadata:
    version_name: str
    version_code: int
    commit: str
    dirty: bool
    signing: str
    build_time: str


@dataclass(frozen=True)
class SignerInfo:
    sha256: str
    dn: str
    is_debug: bool


def android_root() -> Path:
    return Path(__file__).resolve().parent.parent


def default_releases_root() -> Path:
    override = os.environ.get("FRIGATE_ANDROID_RELEASE_DIR")
    if override:
        return Path(override)
    xdg_data = os.environ.get("XDG_DATA_HOME") or str(Path.home() / ".local/share")
    return Path(xdg_data) / "frigate-android/releases"


def select_release_dir(explicit: str | None) -> Path:
    if explicit:
        path = Path(explicit).expanduser().resolve()
        if not path.is_dir():
            raise PublishError(f"Release directory does not exist: {path}")
        return path

    root = default_releases_root()
    if not root.is_dir():
        raise PublishError(f"Releases directory does not exist: {root}")

    candidates: list[tuple[int, str, Path]] = []
    for entry in root.iterdir():
        if not entry.is_dir() or entry.name.startswith("."):
            continue
        match = DIR_VERSION_RE.match(entry.name)
        if not match:
            continue
        version_code = int(match.group(1))
        meta_path = entry / METADATA_NAME
        build_time = ""
        if meta_path.is_file():
            meta = read_properties(meta_path)
            build_time = meta.get("buildTime", "")
        candidates.append((version_code, build_time, entry))

    if not candidates:
        raise PublishError(f"No release directories found in {root}")

    candidates.sort(key=lambda item: (item[0], item[1], item[2].name))
    return candidates[-1][2].resolve()


def read_properties(path: Path) -> dict[str, str]:
    values: dict[str, str] = {}
    for line in path.read_text(encoding="utf-8").splitlines():
        stripped = line.strip()
        if not stripped or stripped.startswith("#") or "=" not in stripped:
            continue
        key, value = stripped.split("=", 1)
        values[key.strip()] = value.strip()
    return values


def load_metadata(release_dir: Path) -> ReleaseMetadata:
    meta_path = release_dir / METADATA_NAME
    if not meta_path.is_file():
        raise PublishError(f"Missing {METADATA_NAME} in {release_dir}")
    raw = read_properties(meta_path)
    version_name = raw.get("versionName", "").strip()
    version_code_raw = raw.get("versionCode", "").strip()
    commit = raw.get("commit", "").strip().lower()
    if not version_name or not VERSION_NAME_RE.match(version_name):
        raise PublishError(f"Invalid versionName in {meta_path}: {version_name!r}")
    if not version_code_raw.isdigit() or int(version_code_raw) <= 0:
        raise PublishError(f"Invalid versionCode in {meta_path}: {version_code_raw!r}")
    if not COMMIT_SHA_RE.match(commit):
        raise PublishError(f"Invalid or missing 40-char commit SHA in {meta_path}")
    return ReleaseMetadata(
        version_name=version_name,
        version_code=int(version_code_raw),
        commit=commit,
        dirty=raw.get("dirty", "").strip().lower() == "true",
        signing=raw.get("signing", "").strip().lower(),
        build_time=raw.get("buildTime", "").strip(),
    )


def read_expected_cert_sha256(cert_file: Path) -> str:
    if not cert_file.is_file():
        raise PublishError(
            f"Expected certificate fingerprint file not found: {cert_file}"
        )
    lines = [
        line.strip()
        for line in cert_file.read_text(encoding="utf-8").splitlines()
        if line.strip() and not line.strip().startswith("#")
    ]
    if len(lines) != 1 or not SHA256_RE.match(lines[0].lower()):
        raise PublishError(f"Invalid SHA-256 fingerprint in {cert_file}")
    return lines[0].lower()


def find_sdk_dir() -> str:
    sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT") or ""
    if not sdk:
        mac_default = Path.home() / "Library/Android/sdk"
        if mac_default.is_dir():
            sdk = str(mac_default)
    return sdk


def _newest_tool(candidates: list[Path]) -> str:
    best = max(
        candidates,
        key=lambda p: (
            tuple(int(part) for part in re.findall(r"\d+", p.parent.name)),
            p.parent.name,
        ),
    )
    return str(best)


def find_build_tool(tool_name: str) -> str | None:
    sdk = find_sdk_dir()
    if sdk:
        build_tools = Path(sdk) / "build-tools"
        if build_tools.is_dir():
            candidates = [
                p
                for p in build_tools.glob(f"*/{tool_name}")
                if p.is_file() and os.access(p, os.X_OK)
            ]
            if candidates:
                return _newest_tool(candidates)
    return shutil.which(tool_name)


def find_apkanalyzer() -> str | None:
    sdk = find_sdk_dir()
    if sdk:
        cmdline_tools = Path(sdk) / "cmdline-tools"
        if cmdline_tools.is_dir():
            candidates = [
                p
                for p in cmdline_tools.glob("*/bin/apkanalyzer")
                if p.is_file() and os.access(p, os.X_OK)
            ]
            if candidates:
                best = max(
                    candidates,
                    key=lambda p: (
                        p.parent.parent.name == "latest",
                        tuple(
                            int(part)
                            for part in re.findall(r"\d+", p.parent.parent.name)
                        ),
                        p.parent.parent.name,
                    ),
                )
                return str(best)
        legacy = Path(sdk) / "tools/bin/apkanalyzer"
        if legacy.is_file() and os.access(legacy, os.X_OK):
            return str(legacy)
    return shutil.which("apkanalyzer")


def find_apksigner() -> str:
    found = find_build_tool("apksigner")
    if found:
        return found
    raise PublishError(
        "Could not find apksigner under ANDROID_HOME/build-tools or PATH"
    )


def read_apk_min_sdk(apk_path: Path) -> int:
    aapt2 = find_build_tool("aapt2")
    if aapt2:
        proc = subprocess.run(
            [aapt2, "dump", "badging", str(apk_path)],
            capture_output=True,
            text=True,
            check=False,
        )
        if proc.returncode != 0:
            detail = proc.stderr.strip() or proc.stdout.strip() or "aapt2 failed"
            raise PublishError(f"aapt2 failed to inspect {apk_path}: {detail}")
        match = SDK_VERSION_RE.search(proc.stdout)
        if not match or int(match.group(1)) <= 0:
            raise PublishError(
                f"Could not parse sdkVersion from aapt2 output for {apk_path}"
            )
        return int(match.group(1))

    apkanalyzer = find_apkanalyzer()
    if apkanalyzer:
        proc = subprocess.run(
            [apkanalyzer, "manifest", "min-sdk", str(apk_path)],
            capture_output=True,
            text=True,
            check=False,
        )
        if proc.returncode != 0:
            detail = proc.stderr.strip() or proc.stdout.strip() or "apkanalyzer failed"
            raise PublishError(f"apkanalyzer failed to inspect {apk_path}: {detail}")
        raw = proc.stdout.strip()
        if not raw.isdigit() or int(raw) <= 0:
            raise PublishError(
                f"Could not parse minSdk from apkanalyzer output for {apk_path}: {raw!r}"
            )
        return int(raw)

    raise PublishError(
        "Could not find aapt2 or apkanalyzer under ANDROID_HOME or PATH to read minSdk from APK"
    )


def verify_apk_signature(apk_path: Path) -> SignerInfo:
    apksigner = find_apksigner()
    proc = subprocess.run(
        [apksigner, "verify", "--print-certs", str(apk_path)],
        capture_output=True,
        text=True,
        check=False,
    )
    if proc.returncode != 0:
        detail = proc.stderr.strip() or proc.stdout.strip() or "apksigner failed"
        raise PublishError(f"apksigner failed to verify {apk_path}: {detail}")

    digest: str | None = None
    dn: str | None = None
    for line in proc.stdout.splitlines():
        if digest is None:
            match = re.match(
                SIGNER_PREFIX + r"SHA-256 digest:\s*([0-9a-fA-F]{64})\s*$",
                line,
            )
            if match:
                digest = match.group(1).lower()
                continue
        if dn is None:
            match = re.match(SIGNER_PREFIX + r"DN:\s*(.*)$", line)
            if match:
                dn = match.group(1).strip()

    if digest is None or dn is None:
        raise PublishError(
            "Could not parse signing certificate SHA-256 digest and DN from apksigner"
        )

    is_debug = bool(re.search(r"(?:^|,)\s*CN=Android Debug\s*(?:,|$)", dn))
    return SignerInfo(sha256=digest, dn=dn, is_debug=is_debug)


def compute_sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        while chunk := handle.read(65536):
            digest.update(chunk)
    return digest.hexdigest()


def git_repo_root(start: Path) -> Path:
    proc = subprocess.run(
        ["git", "rev-parse", "--show-toplevel"],
        cwd=start,
        capture_output=True,
        text=True,
        check=False,
    )
    if proc.returncode != 0:
        raise PublishError("Could not locate git repository root")
    return Path(proc.stdout.strip())


def is_gh_not_found(proc: subprocess.CompletedProcess[str]) -> bool:
    combined = f"{proc.stderr}\n{proc.stdout}".lower()
    return "not found" in combined or "http 404" in combined or "404" in combined


def require_gh() -> str:
    gh = shutil.which("gh")
    if not gh:
        raise PublishError("gh CLI is required on PATH")
    return gh


def verify_commit_on_remote(commit: str, repo: str, repo_root: Path) -> None:
    gh = require_gh()
    proc = subprocess.run(
        [gh, "api", f"repos/{repo}/commits/{commit}"],
        cwd=repo_root,
        capture_output=True,
        text=True,
        check=False,
    )
    if proc.returncode != 0:
        detail = proc.stderr.strip() or proc.stdout.strip() or "commit not found"
        raise PublishError(
            f"Built commit {commit} is not present on {repo} (push/merge it first): {detail}"
        )


def tag_exists(tag: str, repo: str, repo_root: Path) -> bool:
    local = subprocess.run(
        ["git", "rev-parse", "--verify", "--quiet", f"refs/tags/{tag}"],
        cwd=repo_root,
        capture_output=True,
        text=True,
        check=False,
    )
    if local.returncode == 0:
        return True

    gh = require_gh()
    remote_release = subprocess.run(
        [gh, "release", "view", tag, "--repo", repo],
        cwd=repo_root,
        capture_output=True,
        text=True,
        check=False,
    )
    if remote_release.returncode == 0:
        return True
    if not is_gh_not_found(remote_release):
        detail = remote_release.stderr.strip() or remote_release.stdout.strip()
        raise PublishError(
            f"Could not check whether release {tag} exists on {repo}: {detail}"
        )

    remote_tag = subprocess.run(
        [gh, "api", f"repos/{repo}/git/ref/tags/{tag}"],
        cwd=repo_root,
        capture_output=True,
        text=True,
        check=False,
    )
    if remote_tag.returncode == 0:
        return True
    if not is_gh_not_found(remote_tag):
        detail = remote_tag.stderr.strip() or remote_tag.stdout.strip()
        raise PublishError(
            f"Could not check whether tag {tag} exists on {repo}: {detail}"
        )
    return False


def parse_ledger_row_text(text: str) -> tuple[str, str, str, str] | None:
    for line in text.splitlines():
        stripped = line.strip()
        if not stripped.startswith("|"):
            continue
        cells = [cell.strip() for cell in stripped.strip("|").split("|")]
        if len(cells) >= 4 and cells[0]:
            return cells[0], cells[1], cells[2], cells[3]
    return None


def is_android_ledger_row(entry_id: str, area: str, files_cell: str) -> bool:
    return (
        entry_id.startswith("AN")
        or "android" in area.lower()
        or "fork/android/" in files_cell
    )


def extract_short_title(summary: str, max_chars: int = MAX_DRAFT_TITLE_CHARS) -> str:
    collapsed = " ".join(summary.split())
    if ": " in collapsed:
        title = collapsed.split(": ", 1)[0].strip()
    elif ". " in collapsed:
        title = collapsed.split(". ", 1)[0].strip().rstrip(".")
    else:
        title = collapsed
    if len(title) <= max_chars:
        return title
    cutoff = max_chars - 3
    trimmed = title[:cutoff].rsplit(" ", 1)[0].rstrip(" ,;:")
    if not trimmed:
        trimmed = title[:cutoff]
    return f"{trimmed}..."


def ledger_sort_key(entry_id: str) -> tuple[str, int, str]:
    match = LEDGER_ID_RE.match(entry_id)
    if match:
        return (match.group(1), int(match.group(2)), entry_id)
    return (entry_id, 0, entry_id)


def read_ledger_at_ref(repo_root: Path, target_ref: str, rel_path: str) -> str | None:
    shown = subprocess.run(
        ["git", "show", f"{target_ref}:{rel_path}"],
        cwd=repo_root,
        capture_output=True,
        text=True,
        check=False,
    )
    if shown.returncode == 0:
        return shown.stdout
    full_path = repo_root / rel_path
    if full_path.is_file():
        return full_path.read_text(encoding="utf-8")
    return None


def collect_android_ledger_titles(
    repo_root: Path,
    previous_tag: str,
    target_ref: str,
) -> list[tuple[str, str]]:
    log_proc = subprocess.run(
        [
            "git",
            "log",
            "--format=COMMIT:%H",
            "--diff-filter=A",
            "--name-only",
            f"{previous_tag}..{target_ref}",
            "--",
            "fork/ledger/",
        ],
        cwd=repo_root,
        capture_output=True,
        text=True,
        check=False,
    )
    if log_proc.returncode != 0:
        return []

    commit_batches: list[list[str]] = []
    current_batch: list[str] = []
    for raw_line in log_proc.stdout.splitlines():
        line = raw_line.strip()
        if not line:
            continue
        if line.startswith("COMMIT:"):
            if current_batch:
                commit_batches.append(current_batch)
            current_batch = []
        else:
            current_batch.append(line)
    if current_batch:
        commit_batches.append(current_batch)

    rows: list[tuple[str, str]] = []
    seen_ids: set[str] = set()
    for batch in commit_batches:
        batch_rows: list[tuple[str, str]] = []
        for rel_path in batch:
            path_obj = Path(rel_path)
            if path_obj.parent != Path("fork/ledger") or not rel_path.endswith(".md"):
                continue
            if path_obj.name.upper() == "README.MD":
                continue
            text = read_ledger_at_ref(repo_root, target_ref, rel_path)
            if text is None:
                continue
            parsed = parse_ledger_row_text(text)
            if parsed is None:
                continue
            row_id, area, files_cell, summary = parsed
            if row_id in seen_ids or not is_android_ledger_row(
                row_id, area, files_cell
            ):
                continue
            seen_ids.add(row_id)
            batch_rows.append((row_id, extract_short_title(summary)))
        batch_rows.sort(key=lambda item: ledger_sort_key(item[0]), reverse=True)
        rows.extend(batch_rows)
    return rows


def generate_default_notes(
    repo_root: Path,
    target_tag: str,
    meta: ReleaseMetadata,
) -> str:
    tags_proc = subprocess.run(
        ["git", "tag", "-l", f"{TAG_PREFIX}*", "--sort=-v:refname"],
        cwd=repo_root,
        capture_output=True,
        text=True,
        check=False,
    )
    previous_tag = next(
        (
            t.strip()
            for t in tags_proc.stdout.splitlines()
            if t.strip() and t.strip() != target_tag
        ),
        None,
    )
    target_ref = "HEAD"
    verify_commit = subprocess.run(
        ["git", "cat-file", "-e", f"{meta.commit}^{{commit}}"],
        cwd=repo_root,
        capture_output=True,
        text=True,
        check=False,
    )
    if verify_commit.returncode == 0:
        target_ref = meta.commit

    rows = (
        collect_android_ledger_titles(repo_root, previous_tag, target_ref)
        if previous_tag
        else []
    )
    if rows:
        header = (
            f"Draft changes since {previous_tag} (newest first; pass --notes-file to publish):"
            if previous_tag
            else f"Frigate Viewer {meta.version_name} (Android):"
        )
        bullets = "\n".join(f"- {row_id}: {title}" for row_id, title in rows)
        return f"{header}\n\n{bullets}\n"
    return f"Frigate Viewer {meta.version_name} (versionCode {meta.version_code}).\n"


def validate_release(
    release_dir: Path,
    expected_cert_file: Path,
    repo: str,
    repo_root: Path,
) -> tuple[ReleaseMetadata, SignerInfo, Path, str]:
    if "-dirty-" in release_dir.name:
        raise PublishError(f"Refusing dirty build directory: {release_dir.name}")

    meta = load_metadata(release_dir)
    if meta.dirty:
        raise PublishError(
            f"Refusing dirty build (dirty=true in {METADATA_NAME}): {release_dir}"
        )

    apk_path = release_dir / APK_SOURCE_NAME
    if not apk_path.is_file() or apk_path.stat().st_size == 0:
        raise PublishError(f"Missing or empty {APK_SOURCE_NAME} in {release_dir}")

    signer = verify_apk_signature(apk_path)
    expected_sha = read_expected_cert_sha256(expected_cert_file)
    if signer.sha256 != expected_sha:
        if signer.is_debug or meta.signing == "debug":
            raise PublishError(
                f"Refusing unpinned debug-signed APK ({signer.dn}): SHA-256 {signer.sha256} "
                f"does not match expected {expected_sha} from {expected_cert_file}"
            )
        raise PublishError(
            f"Signing certificate SHA-256 mismatch: APK has {signer.sha256}, "
            f"expected {expected_sha} from {expected_cert_file}"
        )

    verify_commit_on_remote(meta.commit, repo, repo_root)

    tag = f"{TAG_PREFIX}{meta.version_name}"
    if tag_exists(tag, repo, repo_root):
        raise PublishError(f"Tag or release already exists: {tag}")

    return meta, signer, apk_path, tag


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="Publish a signed Android release APK to GitHub releases (defaults to --dry-run).",
    )
    parser.add_argument(
        "release_dir",
        nargs="?",
        help="Kept release directory from release.sh (default: newest by versionCode)",
    )
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument(
        "--dry-run",
        action="store_true",
        help="Validate and print what would be published without uploading (default)",
    )
    mode.add_argument(
        "--publish",
        action="store_true",
        help="Actually write assets and create the GitHub release via gh",
    )
    parser.add_argument(
        "--notes-file",
        help="Path to release notes file (required for --publish; dry run shows a draft from ledger titles)",
    )
    parser.add_argument(
        "--repo",
        default=DEFAULT_REPO,
        help=f"GitHub repository in owner/name form (default: {DEFAULT_REPO})",
    )
    parser.add_argument(
        "--min-sdk",
        type=int,
        help="Override minSdk written to release.json (default: read from the APK via aapt2 or apkanalyzer)",
    )
    return parser


def main(argv: list[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    publish = bool(args.publish)

    try:
        if publish and not args.notes_file:
            raise PublishError(
                "--publish requires --notes-file (run a dry run first to preview draft notes, "
                "then pass a concise user-facing notes file)"
            )

        release_dir = select_release_dir(args.release_dir)
        root = android_root()
        repo_root = git_repo_root(root)
        expected_cert_file = (root / "release-cert.sha256").resolve()

        meta, signer, apk_path, tag = validate_release(
            release_dir=release_dir,
            expected_cert_file=expected_cert_file,
            repo=args.repo,
            repo_root=repo_root,
        )

        if args.min_sdk is not None:
            if args.min_sdk <= 0:
                raise PublishError(f"Invalid --min-sdk value: {args.min_sdk}")
            min_sdk = args.min_sdk
        else:
            min_sdk = read_apk_min_sdk(apk_path)

        apk_sha256 = compute_sha256(apk_path)
        apk_asset_name = f"frigate-viewer-{meta.version_name}.apk"
        manifest = {
            "versionCode": meta.version_code,
            "versionName": meta.version_name,
            "apk": apk_asset_name,
            "sha256": apk_sha256,
            "minSdk": min_sdk,
        }
        manifest_text = json.dumps(manifest, indent=2) + "\n"
        title = f"Frigate Viewer {meta.version_name} (Android)"

        if args.notes_file:
            notes_path = Path(args.notes_file).expanduser().resolve()
            if not notes_path.is_file():
                raise PublishError(f"Notes file does not exist: {notes_path}")
            notes_text = notes_path.read_text(encoding="utf-8")
            if not notes_text.strip():
                raise PublishError(f"Notes file is empty: {notes_path}")
        else:
            notes_path = None
            notes_text = generate_default_notes(repo_root, tag, meta)

        notes_length = len(notes_text.strip())
        if notes_length > MAX_RELEASE_NOTES_CHARS:
            print(
                f"warning: release notes are {notes_length} characters "
                f"(the app truncates notes above {MAX_RELEASE_NOTES_CHARS} characters)",
                file=sys.stderr,
            )

        cmd_base = [
            "gh",
            "release",
            "create",
            tag,
            "--repo",
            args.repo,
            "--target",
            meta.commit,
            "--title",
            title,
            "--latest=false",
            "--notes-file",
            str(notes_path) if notes_path else "<notes-file-required-for-publish>",
            str(release_dir / apk_asset_name),
            str(release_dir / MANIFEST_NAME),
        ]

        if not publish:
            print("DRY RUN (pass --publish to upload):")
            print(f"Release dir:   {release_dir}")
            print(f"Tag:           {tag}")
            print(f"Target commit: {meta.commit}")
            print(f"Title:         {title}")
            print(f"Repo:          {args.repo}")
            print(f"Signing cert:  {signer.sha256} ({signer.dn})")
            print(f"APK asset:     {apk_asset_name} (sha256={apk_sha256})")
            print(f"Manifest:      {MANIFEST_NAME}")
            print("Excluded:      mapping.txt (never uploaded)")
            print("release.json:")
            print(manifest_text.rstrip())
            print("Release notes:")
            print(notes_text.rstrip())
            print("Command:")
            print(" ".join(shlex.quote(part) for part in cmd_base))
            return 0

        if notes_path is None:
            raise PublishError("--publish requires --notes-file")

        gh = require_gh()
        apk_copy = release_dir / apk_asset_name
        manifest_file = release_dir / MANIFEST_NAME
        shutil.copy2(apk_path, apk_copy)
        if compute_sha256(apk_copy) != apk_sha256:
            apk_copy.unlink(missing_ok=True)
            raise PublishError(
                f"Copied APK {apk_copy} did not match source SHA-256 {apk_sha256}"
            )
        manifest_file.write_text(manifest_text, encoding="utf-8")

        cmd = [
            gh,
            "release",
            "create",
            tag,
            "--repo",
            args.repo,
            "--target",
            meta.commit,
            "--title",
            title,
            "--latest=false",
            "--notes-file",
            str(notes_path),
            str(apk_copy),
            str(manifest_file),
        ]
        proc = subprocess.run(cmd, cwd=repo_root, check=False)
        if proc.returncode != 0:
            raise PublishError(
                f"gh release create exited with status {proc.returncode}"
            )

        return 0
    except PublishError as err:
        print(f"error: {err}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
