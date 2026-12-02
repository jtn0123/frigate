# Security finding triage

The standing record of what the fork decided about each open scanner
finding, so an accepted risk can be told apart from one nobody looked at.
Reporting instructions are in [`SECURITY.md`](../SECURITY.md).

**Reviewed:** 2026-12-01, on `next` at `39064133f`.
**Next review:** by 2027-03-01, or when a scanner reports a new finding.

## Keeping it current

- Add a row when a scanner reports a finding that is not fixed in the same
  change. Remove the row, or mark it fixed with the commit, once the scanner
  confirms the finding closed.
- **Accepted** means the finding is understood and not worth changing, with
  the reason. **Mitigated** means the risk is reduced but the fix (usually an
  upgrade) is still wanted. **Open** means no decision yet.
- Revisit every row at the review date above. An accepted risk whose
  reasoning no longer holds becomes Open again.

At each quarterly review, run `fork/scripts/security-scan.sh` from the repo.
It uses uvx to run pinned Semgrep with the Python, TypeScript and Kotlin
registry rules. Install [OSV-Scanner v2](https://google.github.io/osv-scanner/installation/)
to include the Python locks, npm locks and Gradle verification metadata.
A missing OSV binary is recorded as a skipped dependency scan.

The gitignored `.codex-output/security-scan/` holds a dated directory for each
run with the scanner reports and `summary.txt`. Exit 1 means a new high or
critical finding. Exit 2 means the scan failed. To compare against previously
reviewed findings, pass `--reviewed <file>`. Use one exact finding ID per line
(the text after `NEW ` or `REVIEWED `), and record its disposition here first.
Without that file every high finding needs review. Keep the raw reports local.

## Current status

GitHub API results checked 2026-12-01. The Actions permission is enabled,
but the December 1 CodeQL and Dependabot update jobs sampled were queued.
An alert can arrive even while its update job is waiting.

| Source | Latest evidence | Open findings |
|---|---|---|
| [CodeQL](https://github.com/jtn0123/frigate/security/code-scanning) | Last completed analyses on `next`: 2026-11-06 for Python, JavaScript/TypeScript and Actions, 2026-10-31 for Java/Kotlin | 11. One high clear-text logging alert (#54 in `frigate/api/auth.py`), nine medium workflow permission alerts and one medium socket binding alert. Open pending a fresh analysis. |
| SonarCloud, `next` | Last analysis 2026-11-06. Dormant. The local coverage gate checks coverage only. | The saved branch analysis lists zero unresolved vulnerabilities and zero hotspots to review. Historical decisions are below. |
| [Dependabot](https://github.com/jtn0123/frigate/security/dependabot) | Active. Newest alert created 2026-12-01. Security updates enabled. | 27 alerts: 2 critical, 12 high, 11 medium, 2 low. See below. |
| GitHub secret scanning | Secret scanning and push protection enabled on 2026-12-01. The alert API returned an empty list. | 0 alerts. The API response gives no last scan date. |

### Local scan, 2026-12-01

| Source | Result | Disposition |
|---|---|---|
| Semgrep 1.187.0 | 235 rules. One high (`ERROR`) and nine warnings. 55 partial-parse diagnostics. | Open: explicit HTTP camera discovery at `frigate/util/camera_discovery.py:36` sends camera credentials without transport encryption when HTTP is selected. Six warnings concern logging, two HTML rendering in docs, and one file permissions. |
| OSV-Scanner 2.7.1 | 14 lockfiles. 39 advisory groups counted per locked package and source. 26 high or critical by CVSS (7.0 or above) or advisory severity. | Open: 15 in docs tooling, three in the web lock (cross-spawn, minimatch, ws) and eight in Gradle metadata (Guava, jose4j, Bouncy Castle, FreeMarker, JDOM). The two critical Android matches are Bouncy Castle and FreeMarker. Check which configurations use each component before assigning app impact. The Python locks returned no matches. |

### H11 authentication findings

Source and regression test review on `39064133f`:

- **Logout and password changes.** [Session handling](../frigate/fork/sessions.py)
  revokes the current session ID on logout. Password changes revoke the user's
  sessions and persist an issue-time cutoff that also covers older tokens
  without a session ID. A legacy token needs a refresh to acquire its own ID.
  The [session tests](../frigate/test/http_api/test_http_fork_sessions.py)
  cover a copied token after logout, other sessions, password reset and restart.
- **Login throttling.** The default is 10 failures per minute and 100 per
  hour per client. An explicit null disables it. The
  [budget check](../frigate/fork/login_throttle.py) runs before password work
  and charges failures only. The [HTTP tests](../frigate/test/http_api/test_http_login_throttle.py)
  cover both windows, successful logins, proxy handling and the opt-out.

Earlier Sonar batches and their fixes are described in
`fork/SONAR-BLOCKERS-SECURITY.md`, `fork/SONAR-SECURITY-RELIABILITY.md`,
`fork/SONAR-DOWNLOAD-SECURITY.md` and `fork/SONAR-SECURITY-REDESIGN.md`.

## SonarCloud

These decisions predate the last hosted scan. Links refer to the historical issues.

| Finding | Where | Status | Reason |
|---|---|---|---|
| [python:S5443](https://sonarcloud.io/project/issues?id=jtn0123_frigate&branch=next&open=AaCOHy4u9tFduPng09-m), [python:S5443](https://sonarcloud.io/project/issues?id=jtn0123_frigate&branch=next&open=AaCOHy4u9tFduPng09-n) publicly writable directory | `frigate/const.py:15-16` (`/tmp/cache`) | Mitigated | Upstream path constant. `/tmp/cache` is inside the container, not the host's `/tmp`, and the image's prepare step refuses to start unless it is a real directory (not a symlink) owned by the user Frigate runs as, then sets it to mode 0700 (`ensure_private_directory`, fork I19). The same check applies to the images that run as root. Moving the path would diverge every place that writes recording segments. |
| python:S5443 publicly writable directory (marked `NOSONAR`) | `frigate/fork/log_summary.py` `LOG_PATHS` (`/dev/shm/logs/*/current`) | False positive | The s6 log files upstream's `/logs` endpoint also reads (`frigate/api/app.py`). The log summary (I58) only opens them for reading and never creates anything there. |
| pythonsecurity:S2083 and S8707 path traversal (marked `NOSONAR`) | `docs/scripts/generate_ui_tabs.py` `process_file`, `regenerate_file` | False positive | Upstream docs helper run by hand. The path it writes is the Markdown file named on its command line, or that file's mirror under `--outdir`; rewriting it is the tool's purpose. Flagged after SonarCloud's 2026-09-30 rule update because the fork's 2026-09-12 reformat put these lines in the 30-day new-code window. |
| [typescript:S5332](https://sonarcloud.io/project/issues?id=jtn0123_frigate&branch=next&open=AaCOHzhd9tFduPng0-ML), [typescript:S5332](https://sonarcloud.io/project/issues?id=jtn0123_frigate&branch=next&open=AaCOHzhd9tFduPng0-MM) clear-text `http` URL | `web/src/types/cameraWizard.ts:33,37` | Accepted | Upstream code. The camera wizard's Reolink FLV template and example URL; those cameras serve FLV only over HTTP on the local network. |
| [docker:S6471](https://sonarcloud.io/project/issues?id=jtn0123_frigate&branch=next&open=AaCOHz9Y9tFduPng0-WZ) and four more image runs as root | `docker/rpi`, `docker/rockchip`, `docker/synaptics`, `docker/tensorrt` (amd64 and arm64) Dockerfiles | Accepted | Upstream accelerator images the fork does not build or ship. They need device access that the upstream image design grants through root. See `fork/SONAR-SECURITY-REDESIGN.md`. The other three: [rockchip](https://sonarcloud.io/project/issues?id=jtn0123_frigate&branch=next&open=AaCOH0L89tFduPng0-Y9), [synaptics](https://sonarcloud.io/project/issues?id=jtn0123_frigate&branch=next&open=AaCOH0N99tFduPng0-ZD), [tensorrt amd64](https://sonarcloud.io/project/issues?id=jtn0123_frigate&branch=next&open=AaCOH0Ge9tFduPng0-YT), [tensorrt arm64](https://sonarcloud.io/project/issues?id=jtn0123_frigate&branch=next&open=AaCOH0DV9tFduPng0-YD). |
| [shell:S8541](https://sonarcloud.io/project/issues?id=jtn0123_frigate&branch=next&open=AaCtJHQFOC7F2a_-QVze) `pip install` without `--only-binary` | `.devcontainer/features/onnxruntime-gpu/install.sh:10` | Accepted | Upstream devcontainer feature, run only when a developer builds the devcontainer, and installing from PyPI's `onnxruntime-gpu` wheels. Not part of any shipped image. |

## Dependabot

| Finding | Where | Status | Reason |
|---|---|---|---|
| One high `@faker-js/faker` 5.5.3 alert (code execution through `helpers.fake`), dismissed on GitHub as a tolerable risk | `docs/package-lock.json` | Accepted | `postman-collection` 5.3.1, the latest release, pins faker 5.5.3 and reads its v5 generators when it loads, so faker 10.5.0 breaks the API docs build. The build never calls `helpers.fake` and converts only the repository's own API spec, so no untrusted template reaches it. After F28 this is the only docs lock advisory reported by npm and OSV. The fork does not ship the docs tooling or host the site. Revisit when `postman-collection` moves off faker 5. |
| 16 `onnx` alerts (seven high), dismissed on GitHub as not used | `docker/tensorrt/requirements-models-arm64.txt` | Accepted | Only the NVIDIA Jetson (arm64 TensorRT) image installs this file, and the fork never builds or ships that image. Upstream pins the same onnx 1.14.0. The fixed 1.22.0 cannot be tested against JetPack's TensorRT here. Reopen the alerts if the fork starts building the Jetson image. |

GitHub marked all seven previously recorded audio trial alerts (#234 through
#240, `transformers` and `torch`) fixed on 2026-10-17.

Fixed on 2026-12-02: the web lock's `minimatch` and `glob` alerts (F23), six
docs lock alerts for `tinypool`, `serialize-javascript` and `uuid` (F24), and
the two TensorRT amd64 `protobuf` alerts (F25).
