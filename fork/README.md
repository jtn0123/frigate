# fork/

Tooling that exists only in this fork. Nothing here is shipped in the image.

- `Dockerfile.test` layers the working tree's Python sources over the matching
  upstream image so backend unit tests, mypy, and the API-spec check run against
  the reviewed architecture runtime lock without a full application image build.
  Dev tools and the complete runtime dependency lock are installed
  before the sources are copied, so a Python edit rebuilds it in about a second.
  Used by `make test-py` and local CI.
- `scripts/check.sh` runs every CI gate locally (`make check`), the Android
  app's included, or only what changed since `origin/next` (`make check-fast`). Host gates run one after
  another, the Docker gates beside them; see the script header for why.
- `scripts/local_ci.py` runs CI on this machine and posts the result to the
  pull request as its "Checks passed" status (`make ci PR=<n>`, or
  `make ci-watch` for every open pull request and `next`). See [local CI](LOCAL-CI.md).
- `scripts/release_notes.py` writes a release's notes from the fork's own
  commits (tests: `scripts/test_release_notes.py`).
  Add upgrade or rollback steps to [`compat/<ID>.md`](compat/README.md) for the Compatibility section.
- `scripts/release_local.py` checks that `main` passed checks (as `make promote`
  does, with `local_ci.py verify --full`), builds and pushes
  its amd64 image, then publishes the GitHub Release with those notes
  (`make release-local`). See [publishing a release](LOCAL-CI.md#publishing-a-release).
- `scripts/promote.sh` moves `main` to `next` (`make promote`) once
  "Checks passed" is green on `next` and matches a full run recorded here
  (`local_ci.py verify --full`), after previewing the release notes. Both it
  and `make release-local` refuse a checkout whose `fork/scripts` differs from
  the commit they publish.
- `scripts/py-checks.sh` runs mypy, the API spec check and unittest in the test
  image at the same time (`make check-py`, CI "Python - mypy, API spec, unittest").
  unittest includes the `audio_trial` and `monitoring` suites, as in CI.
- `scripts/ci-changes.sh` selects the suites local CI runs for each change.
  The coverage gate enforces the floors and 80% coverage of changed lines.
- `scripts/sonar-token-expiry.py` belongs to the dormant SonarCloud workflow.
- `scripts/wt.sh` creates a section worktree with node_modules and its own e2e
  port (`make wt NAME=<name>`).
- `scripts/e2e-port.py` reserves ports 4190-4299 under a shared Git lock,
  checking other worktrees and actual listeners. `E2E_PORT=<unused port>` is
  an explicit override. Exhaustion and duplicate overrides fail; Playwright
  never reuses an existing server and Vite requires the selected port.
- `scripts/lock-audit.py` audits all ten runtime, add-on and tooling locks.
  `--no-deps --disable-pip` checks their already locked closures without
  resolving a different platform's wheels. Exceptions require a reviewed entry.
- `demo/` overlays this checkout on the shared runtime image with three looping sample
  cameras (`make demo-up` / `demo-down` / `demo-logs`). Ports are loopback-only.
  See `fork/demo/README.md`.

Inner loop (from the repo root):

```
make wt NAME=<name>                        # new worktree: branch, deps, e2e port
make check-fast                            # changed-only gates, for every commit
make check                                 # every CI gate, before a PR
make ci PR=<n>                             # CI for a pull request, here; posts its status
make dev-web PROXY_HOST=<frigate-host>:5000   # vite against a live Frigate
make lint                                  # ruff + eslint + e2e spec lint
make typecheck                             # tsc for the app and e2e specs (incremental)
make test-web                              # vitest
make e2e                                   # playwright, fully mocked (port from web/.e2e-port)
make test-py TESTS=frigate.test.test_x     # backend unittest in the thin image
make check-py                              # mypy + API spec drift + unittest, in parallel
make promote                               # owner moves main to the checked next revision
make release-local                         # main's image + release from this Mac
make demo-up                               # local overlay Frigate on 127.0.0.1:8971
make demo-down
make demo-logs
```

## Owner setup

The workflows under `.github/workflows/` have been dormant since 2026-11-06.
For current CI and releases, use [the local runbook](LOCAL-CI.md). The token
instructions below apply only if the owner restores Actions. Agents never
create, read or print these tokens.

### `FORK_SYNC_TOKEN` (upstream sync)

"Fork - Upstream sync" pushes upstream's commits to `dev` (and a clean merge,
if there ever is one, to `sync/upstream`). Those commits change
`.github/workflows`, which GitHub refuses from the default `GITHUB_TOKEN`, so
the workflow's first step asks the GitHub API whether this secret works and
stops with an error naming the cause when it is missing, expired, revoked or
lacks the repository (I18, I27, I72). From 14 days before the token's expiry
the same step warns.

1. GitHub > Settings > Developer settings > Personal access tokens >
   Fine-grained tokens > Generate new token.
2. Resource owner `jtn0123`; Repository access: Only select repositories,
   `jtn0123/frigate`.
3. Repository permissions: Contents: Read and write, and Workflows: Read and
   write. Leave everything else at No access (Metadata: Read-only is added
   automatically).
4. Pick an expiry, note the date, generate and copy the token.
5. In `jtn0123/frigate`: Settings > Secrets and variables > Actions > New
   repository secret. Name `FORK_SYNC_TOKEN`, value the token. Or, from a
   terminal, `gh secret set FORK_SYNC_TOKEN -R jtn0123/frigate` and paste it at
   the prompt.
6. Actions > "Fork - Upstream sync" > Run workflow. When it is green, close the
   open "Upstream sync failed" issue.

The token configured on 2026-09-20 expired on 2026-10-20, and the next run
(2026-11-01, issue #186) failed in the checkout. Rotate it before restarting the sync workflow.

### `SONAR_TOKEN` (rotation)

The token cannot be asked for its expiry, so the setting lives in
`fork/sonar-token.env`. The `sonar` job of "Fork - Checks" warns from 14 days
before a fixed date and verifies authentication once it has passed (I30).
The token rotated on 2026-10-16 has no fixed expiry. SonarCloud revokes it
after 60 days of inactivity. With Actions dormant, the workflow cannot verify
authentication. If the owner restores SonarCloud, check the token first.
To rotate it:

1. SonarCloud (`sonarcloud.io`, signed in as the project admin) > My Account >
   Access Tokens > Generate Token. Give it a name and the longest expiry
   offered, generate, and copy the token and the expiry setting shown.
2. In `jtn0123/frigate`: Settings > Secrets and variables > Actions >
   `SONAR_TOKEN` > Update secret, or `gh secret set SONAR_TOKEN -R
   jtn0123/frigate` and paste it at the prompt.
3. Set `SONAR_TOKEN_EXPIRES=<new expiry>` in `fork/sonar-token.env` (format
   `YYYY-MM-DD`, or `never` for "No expiration") and land that through a pull
   request to `next`. The pull request's own `sonar` job proves the new token
   works.
4. Revoke the old token on the same SonarCloud page.

Server switches (container environment, read once at startup):

- `FRIGATE_FORK_CLIP_SHARING=false` (also `0`, `no`, `off`) turns clip share
  links (UI11) off on the server: `POST /api/fork/share` answers 403 and every
  public `/api/fork/share/<token>` read answers 404, including links made
  before. Listing and revoking links still works. Setting it in the config's
  `environment_vars` block has no effect, so a config edit cannot turn sharing
  back on. The `clipSharing` UI flag only hides the button.

Caches live in `web/.cache/` (eslint, tsc) and are safe to delete. Each
worktree builds its own test image (`frigate-fork-test-<dir>`), so parallel
worktrees never test each other's sources.

Gotcha: `vite build --outDir` must stay inside `web/`. The monaco plugin joins
an absolute outDir onto `web/`, so `--outDir /tmp/x` writes worker bundles to
`web/tmp/x` and eslint then lints them.

Retire a local branch only after fetching `origin`, confirming every commit is
in `origin/next`, checking it is not used by a worktree or open PR, and recording
its revision for recovery. Preserve dirty and ignored artifacts before retiring
a worktree. A clean checkout alone does not establish that its preview is idle.

## Reviewed runtime behavior

Failed logins default to `10/minute;100/hour` per client address. Successful
logins do not consume the allowance; `auth.failed_login_rate_limit: null`
explicitly disables it. Normal nginx forwarding uses its appended client
address. Configure `auth.trusted_proxies` only for the actual proxy networks
when additional trusted hops sit in front of nginx.

Jina v1/v2 artifacts are pinned in `frigate/fork/model-artifacts.json` and
verified before model or tokenizer loading. Built-in tokenizers load local
data with remote code disabled. The first use downloads a separate cache under
the reviewed revision, so old mutable caches cannot satisfy the new checks.
An HTTPS `HF_ENDPOINT` mirror must serve the same reviewed bytes.

## Runtime and operations

- Open audit IDs live in [`fork/ledger/reserved/`](ledger/reserved/) and done items are rows in [`fork/ledger/`](ledger/) and [`FORK.md`](../FORK.md)
- [Archived engineering assessment (2026-09-23 snapshot)](archive/grade-report-2026-09-23.md)
- [Archived graded backlog (2026-09-18 snapshot)](archive/GRADE-REPORT-2026-09-18.md)
- [Architecture and message ownership](ARCHITECTURE.md)
- [Owner deployment, backup and rollback runbook](DEPLOYMENT.md)
- [Container hardening versus upstream](HARDENING.md)
- Shared demo/test image: `fork/runtime-base.env` (local tests may explicitly override `FORK_TEST_BASE`).
- Pre-commit checks the fork Python roots, fork-owned workflows with actionlint,
  and `fork/**/*.sh` with ShellCheck. Install with `pre-commit install`; run the
  hooks explicitly with `pre-commit run --all-files`. Upstream shell/workflow
  lint debt is outside these new hooks.
