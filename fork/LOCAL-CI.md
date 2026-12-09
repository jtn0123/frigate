# Local CI

`fork/scripts/local_ci.py` runs the fork's CI on this Mac and reports the
result to GitHub as the commit's "Checks passed" status. It exists because
GitHub Actions can stop running for the repository (it did in November 2026),
and `next` only merges a pull request whose head has "Checks passed".

```
make ci PR=252                         # one pull request
make ci-watch                          # every open pull request and next, polled every 5 minutes
python3 fork/scripts/local_ci.py ref next          # a branch head, every job
python3 fork/scripts/local_ci.py pr 252 --no-post  # run without reporting
python3 fork/scripts/local_ci.py pr 252 --device   # also the instrumented Android tests
python3 fork/scripts/local_ci.py verify --full <sha>  # match a status to its run (read only)
```

## What a run does

1. Checks the pull request's head out in its own worktree, `frigate-wt/ci`,
   and merges its base into it, as CI tests the merge. A merge conflict fails
   the run right away.
2. Asks `fork/scripts/ci-changes.sh` which areas changed, and runs the gates
   CI would run for them through `fork/scripts/check.sh --gates`:

   | Area | Gates (CI job) |
   |---|---|
   | always | gitleaks (Secrets) |
   | web | lint, typecheck, ratchet, i18n, build, e2e (Web) |
   | coverage | vitest (Web unit), python (mypy, API spec, unittest), coverage |
   | python | ruff, mypy_fork, scripts, locks (Python - Lint) |
   | backend | runtime (non-root NVR runtime), audio (Audio companion) |
   | android | android (full Gradle check and both instrumentation builds) |

   The `android` area is `fork/android/`, the API spec, the Android workflow
   and `check.sh`, which holds the gate. The device-sensitive paths
   (`android_device`, see [device tests](#device-tests)) select it too. Both rules live only in
   `ci-changes.sh`. A `ref` run and plain `make check` always run the Android
   gate, and `make check-fast` runs it when those paths changed, uncommitted
   and untracked files included. On this Mac (2026-12-02) the gate took 2 s
   with nothing to rebuild, 7 s in a new worktree, where Gradle's build cache
   supplied the tasks, and 3.5 minutes with every task rerun and no cache.
   Waits for the Android lock come on top.
3. Posts "Checks passed" as pending, then success or failure, and writes the
   run's record (see [run records](#run-records-and-verification)). The full
   log is in `~/.cache/frigate-ci/logs/`, and each failed gate's own full log
   is kept beside it.

The Docker gates and script tests that inspect Bake graphs hold `/tmp/frigate-docker.lock` and the Android gate holds
`/tmp/frigate-android.lock`, so a run waits for other work using them instead
of building beside it. Each lock records a PID, start time and purpose.
Waiters report its holder and age every minute. They reclaim a lock when its
PID has exited, or after six hours for a bare directory without an owner file. Only one run happens at a time.

Python gates run in a Python 3.11 venv built from the fork's hash-pinned dev,
Sonar and audit locks (`~/.cache/frigate-ci/venv`, rebuilt when a lock
changes), and web gates use the worktree's own `npm ci` install.

The `locks` gate audits the Python locks with pip-audit, runs
`npm audit --package-lock-only` on the web and root lockfiles, and scans
`fork/android/gradle/verification-metadata.xml` with `osv-scanner` v2 (F33).
It includes dev dependencies and needs registry/OSV API access plus `npm` and
`osv-scanner` v2 on `PATH` (install on macOS with `brew install osv-scanner`,
or see the OSV-Scanner v2 installation guide); missing tools fail the gate.
The docs lock is excluded while the Postman dependency chain still uses the
affected Faker version (F24). Each reviewed exception in
`fork/audit-exceptions.json` needs an explicit package (use `npm:<package>`
for npm and `maven:<group>:<artifact>` for Android/Gradle), an advisory ID, a
reason and an ISO review date (`YYYY-MM-DD`); blanket ignores are not
supported. Unreviewed advisories and exceptions that no audited lock reports
fail the gate.

Gates run in three lanes: host, Docker and e2e. vitest runs first, and the
Docker lane waits for it, because image builds share the disk with it and can
push its tests past their 5 s timeout. e2e runs last, alone.

Run `fork/scripts/check.sh --gates coverage` to measure the web unit suite and
the backend suite in Docker. Local CI selects it for web and Python code.
It checks the Python and unit-only web floors in `fork/coverage-floor.json`
and requires at least 80% of changed executable lines in each report to be
covered, measured against the merge base with `origin/next` (in local CI, with
the base commit it merged). The report lists
uncovered lines by file. With no diff, only the floors apply.

### Device tests

Device tests run for changes to the app's keep rules, the app build file, the
version catalog, the instrumented tests and their workflow. CI uses an online
emulator for the debug build and then the R8-minified build, under one lock.
Before each variant, CI clears its old JUnit XML. Passing requires a
successful Gradle exit and fresh XML showing at least one executed test, with
no failures, errors or instrumentation crashes (`testRunFailed`). The log
includes the failing testcase and its message when available. `--device`
requests both tests for any change and permits a connected phone when no
emulator is online. If no eligible device is available, the final status
says "device tests not run".

## Run records and verification

The rulesets accept "Checks passed" from any source, and the runner posts it
with the owner's `gh` credentials, so anything holding that token could post a
success without running a gate (D89). Each run therefore leaves evidence on
this Mac, and promotion checks it. None of it is uploaded, because the logs
hold local paths.

Beside each run's log, `~/.cache/frigate-ci/logs/<run>.log`, the runner writes:

- `<run>.json`, the run record. It holds the commit the status goes to, the
  target (`#252` or the branch), the commit the gates ran on (the merge, for
  a pull request), the base commit merged in and the merge base, each gate's
  result (`passed`, `failed` or `not_run`), whether the Android gate ran, the
  device tests (`passed`, `failed`, `no_device` or `not_selected`), the start
  and end times in UTC, the run's state and the SHA-256 of the full log. A
  runner error still writes one, with the state `error`.
- `<run>.gates/<gate>.log`, the full log of each gate that failed, listed in
  the record's `failed_gate_logs`. `check.sh` deletes its own gate logs, and
  the run log keeps only their last 40 lines.

Each gate's result comes from `check.sh` itself (`FORK_GATE_REPORT`), so a gate
that never reported counts as not run and fails the run. The success and
failure statuses name the record by the first 12 hex digits of its file's
SHA-256, with the gate count, and never the machine or a path:

```
Local CI: 17 gates passed (Sonar not run), record 3f9a1c0b7e42, device tests not run
```

`python3 fork/scripts/local_ci.py verify [--full] <sha>` reads the commit's
"Checks passed" status from GitHub, read only, and passes only when:

- the status is success and names a record;
- this Mac has a record for that commit whose file has that digest;
- every gate in the record passed, its device tests passed or did not run,
  and the status gives the same gate count;
- the run's log still has the recorded SHA-256.

`--full` also requires a `ref` run: the commit itself, with no merge, and
every gate. `make promote` runs `verify --full` on `next`'s tip, and
`make release-local` on the `main` commit it publishes, so a status posted by
hand, or by a run on another machine, neither promotes nor publishes. When GitHub
Actions runs, a passing "Checks passed" check run from the Actions app is
accepted instead, since only that app can create one.

This proves a run left its evidence on this Mac. It does not stop something
that can write to `~/.cache/frigate-ci` here, which could forge a record and a
log to match a status it posted.

Agents never post the "Checks passed" status, or any commit status, by hand.
Only `local_ci.py` posts it, after a run.

## Not covered

- The Sonar quality gate: it needs the owner's `SONAR_TOKEN`. Every success
  description says "Sonar not run".
- The signed Android release. CI builds and tests the R8-minified app but
  never signs a release APK. The owner runs
  `fork/android/scripts/release.sh --require-release-key`, which keeps each
  signed APK with its R8 mapping and signing metadata under
  `${XDG_DATA_HOME:-$HOME/.local/share}/frigate-android/releases/<versionCode>-<commit>/`
  (see the app's README, "Releasing").
- The audio gate builds an amd64 image, which on Apple silicon needs an amd64
  emulator registered in Colima (see "amd64 emulation in Colima" below). The
  gate checks first and prints the command that registers it.
- Publishing. Promoting pushes `main`, and "Fork - Build image" (a GitHub
  Actions workflow) is what builds and pushes `ghcr.io/jtn0123/frigate:main`
  and the GitHub Release. Without Actions, `make promote` moves `main` but no
  image or release follows; `make release-local` publishes them (below).

## Refreshing base image digests

`docker/main/Dockerfile` pins `debian:12`, `debian:12-slim` and the tagged Go
builder by digest (F30). Monthly, hold the shared Docker lock and run
`DOCKER_CONTEXT=colima docker buildx imagetools inspect <tag>` for each.
Check that each index lists linux/amd64 and linux/arm64, update each use of the
tag with its top-level digest, then run the runtime gate.

## amd64 emulation in Colima

The audio gate and `make release-local ARGS="--emulator qemu"` build amd64
images in Colima, which on Apple silicon run them under QEMU. With `binfmt: true`, Colima registers the QEMU 7.0.0
baked into its VM every time it starts. That version has no AVX2 and crashes
gcc partway through the dependency build. Turn it off and register a pinned
current QEMU once the VM is up, in `~/.colima/default/colima.yaml`:

```yaml
binfmt: false
provision:
  - mode: ready
    script: docker run --privileged --rm tonistiigi/binfmt:qemu-v10.2.3@sha256:400a4873b838d1b89194d982c45e5fb3cda4593fbfd7e08a02e76b03b21166f0 --install amd64
```

Then run `colima restart`, which stops every container. To check the emulator,
run `/lib64/ld-linux-x86-64.so.2 --help` in a `--platform linux/amd64` Debian
container. A current QEMU lists `x86-64-v3 (supported, searched)`, and 7.0.0
lists a bare `x86-64-v3`. `make release-local` runs the same check in a
one-step build with its builder before it builds. It also restarts its
builder once when the builder lists no amd64: Docker starts the builder
before the provision step runs, and BuildKit looks for emulators only when it
starts. Without a restart, replace the registered
emulator directly:

```bash
docker --context colima run --privileged --rm tonistiigi/binfmt:qemu-v10.2.3@sha256:400a4873b838d1b89194d982c45e5fb3cda4593fbfd7e08a02e76b03b21166f0 --uninstall qemu-x86_64
docker --context colima run --privileged --rm tonistiigi/binfmt:qemu-v10.2.3@sha256:400a4873b838d1b89194d982c45e5fb3cda4593fbfd7e08a02e76b03b21166f0 --install amd64
```

Keep the `frigate-release` builder's cache between releases: the next
dependency build reuses its layers. To free space, cap it with
`docker buildx prune --builder frigate-release --max-used-space 60gb`, never
`-af`, which costs the next release a cold dependency build of about an hour.
Refreshing the base image digests (above) recompiles everything anyway.

## The release VM

`make release-local` builds in a Lima VM of its own, where Rosetta runs the
amd64 steps instead of QEMU. Rosetta compiled intel-media-driver, the slowest
dependency, in about 730 s, where QEMU in Colima took 2640 s, and a cold build
of all the dependencies takes about 15 minutes instead of about 50. The image
it built had the same packages and files as the QEMU build of that commit and
passed the same non-root runtime check.
`fork/release-vm/frigate-release.yaml` describes the VM:

- Rootful Docker. Rootless Docker hides sysfs files that OpenVINO reads when
  the dependency build converts its models, and the converter crashes.
- Docker's built-in builder (the `docker` driver). A docker-container builder
  fails BuildKit's Rosetta check and quietly falls back to its bundled QEMU,
  which lacks x86-64-v3 (moby/buildkit#7052). The containerd image store,
  which the template turns on, lets the built-in builder push registry caches
  and attestations.
- 16 CPUs, 24 GiB and a 150 GiB disk. The Mac has 18 cores and 48 GiB, and
  Colima keeps 20 GiB; a cold build peaked at about 7 GiB in use. The release
  takes the Docker lock that local CI's Docker gates hold, so the two never
  build at once.
- No host mounts (`mounts: null`). Builds stream over the Docker socket, so the
  VM does not mount `~` or any other host folder. `null` (not `[]`) is required
  so Lima clears the default `~` mount inherited from `base:`.

The VM only builds. Frigate stalls at startup when it runs there under
Rosetta, whichever emulator built the image, so check images in Colima or on
the server.

Create it once. Lima keeps the disk under `LIMA_HOME`, and on an HFS+ drive
the disk takes its full size, so pick a drive with room. Set `LIMA_HOME` on
each command rather than exporting it in a shell that also runs `colima`,
which runs Lima under a home of its own:

```bash
LIMA_HOME=/Volumes/2TB/lima-rosetta limactl start --name frigate-release fork/release-vm/frigate-release.yaml
docker context create lima-frigate-release --docker "host=unix:///Volumes/2TB/lima-rosetta/frigate-release/sock/docker.sock"
```

Template changes such as `mounts: null` do not apply to a VM that was already
created: an existing `frigate-release` VM must be recreated to pick them up,
and recreating it resets its local BuildKit cache (so the next release starts
with a cold dependency build).

Before a release, start it with
`LIMA_HOME=/Volumes/2TB/lima-rosetta limactl start frigate-release`, and stop
it afterwards to give its memory back. `make release-local` checks that it
answers and that an amd64 step lists `x86-64-v3 (supported`, as under QEMU,
and `make release-local ARGS="--emulator qemu"` builds in Colima instead. The
VM's builder lists only `linux/arm64`, because BuildKit's own emulator check
rejects Rosetta, yet the kernel runs its amd64 steps under Rosetta; the test
build is what shows they work. To free space in the VM, cap the build cache
with `docker --context lima-frigate-release builder prune --max-used-space 60gb`
and remove pushed images with
`docker --context lima-frigate-release image prune -a`; the registry keeps
them.

## Publishing a release

`make release-local` does what "Fork - Build image" does for a `main` push,
from this Mac (`fork/scripts/release_local.py`):

1. verifies "Checks passed" on the fetched `origin/main` commit or an identical
   Git tree in the fetched history of `origin/next` (an Actions check run, or a
   status that `local_ci.py verify --full` matches to a run recorded here), then checks that commit out in a worktree of its own, `frigate-wt/release`;
2. builds the amd64 image with `dependency_images.py`, holding the Docker
   lock, attaches maximum BuildKit provenance and an SBOM, and pushes it as `:main`, `:<version>` and `:<sha>-amd64`;
3. publishes the GitHub Release `fork/<version>` with `release_notes.py`'s
   notes and the pushed manifest digest. A rebuild refreshes the digest in
   the existing release. The notes end with the build marker the app's update check reads.

Run `make promote` and `make release-local` from a checkout whose
`fork/scripts` matches the commit being published: `origin/next` for a
promote, `origin/main` for a release. Both fetch that commit but run the
checkout's own scripts, so an older checkout would skip newer checks and
leave sections out of the notes; they refuse it and list the files that
differ. Right after a promote, one checkout detached at `origin/next`
(`git switch --detach origin/next`) serves for both. The release worktree
defaults to `frigate-wt/release` beside the main clone; set
`FORK_RELEASE_WORKTREE` to put it elsewhere, such as on a faster drive, and
`FORK_RELEASE_HOME` to move the builder state and build logs.

Versions are `<upstream base>-<date>.local<n>`, so they never collide with the
workflow's `<date>.<run number>`. A commit that already has a release keeps
its version and gets no second one. There is no ROCm image: the server does
not use it. `make release-local ARGS=--dry-run` prints the plan and stops;
`ARGS=--rebuild-dependencies` refreshes the system packages. Build logs go to
`~/.cache/frigate-release/builds/`.

The release prints the repository and immutable digest from Bake metadata.
To sign it, install `cosign` and set `FORK_COSIGN_KEY` in the release
environment to your existing cosign key reference (a key file path or KMS URI).
Cosign handles the key. If either setting is missing, the script reports the
image as unsigned. A signing error stops publication of the release notes.

A cold build (dependencies included) takes about 16 minutes in the release VM
and about an hour under QEMU in Colima. A build that reuses
the dependency image takes minutes.
The image is reused while its key is unchanged: `dependency_images.py` hashes
`docker/main`, the bake file, the label maps and the runtime locks with the
UTC month, and a test checks that the key covers every file the dependency
stages read. It needs the release VM running (or, with `--emulator qemu`,
Colima with a current amd64 emulator), and Docker signed in to `ghcr.io` with a token that can write packages. The
owner signs in once (agents never read or create the token):

```bash
gh auth refresh -h github.com -s write:packages
gh auth token | docker login ghcr.io -u jtn0123 --password-stdin
```

The script checks both before it builds and prints the command that fixes a
missing one. Updating the server stays a separate, owner-approved step.

## Trust

The runner executes the code it tests, so it only runs pull requests whose
branch lives in this repository, targeting `next` or `main`. A pull request
from another repository's fork is refused.

## The merge rule

The `next` and `main` rulesets require the "Checks passed" status from any
source, so a status posted by this runner satisfies them, and so does the
GitHub Actions job of the same name when Actions runs. `make promote` checks
the same status on `next`'s tip and verifies it against this Mac's run record
(above), so `python3 fork/scripts/local_ci.py ref next` is what clears it for a
promotion.
