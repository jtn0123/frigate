#!/usr/bin/env bash
# Promotes next to main. main is the release branch the server pulls: pushing
# it makes "Fork - Build image" publish ghcr.io/jtn0123/frigate:main plus a
# versioned tag, and a GitHub Release with notes from release_notes.py.
#
#   fork/scripts/promote.sh [--yes] [--drop-main-commits]    # make promote
#
# Refuses when this checkout's fork/scripts differs from next's (it runs them,
# so an old checkout would skip newer checks), when "Checks passed" is not
# green on next's tip (a local CI status must also match a full run recorded
# here: local_ci.py verify), or when main has commits next lacks (someone
# pushed main directly; merge them into next first). A commit is on next when next has a patch-equivalent of it or a
# rebased copy (same author, author date and subject): rebasing next onto
# upstream with conflict edits changes the patch. --drop-main-commits lists
# the commits still missing and promotes over them once you type "drop"
# (--yes does not skip that); use it only when next has their change in
# another form, such as upstream's version of a backport. main is moved with
# --force-with-lease because next is rebased onto upstream from time to time,
# so the move is not always a fast-forward.
set -euo pipefail

yes=""
drop=""
for arg in "$@"; do
  case "$arg" in
    --yes) yes=1 ;;
    --drop-main-commits) drop=1 ;;
    *)
      echo "usage: fork/scripts/promote.sh [--yes] [--drop-main-commits]" >&2
      exit 2
      ;;
  esac
done
repo="jtn0123/frigate"
scripts="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$(git rev-parse --show-toplevel)"

git fetch -q --tags origin main next dev
next="$(git rev-parse origin/next)"
main="$(git rev-parse origin/main)"
if [[ "$next" == "$main" ]]; then
  echo "main is already at next (${next:0:9}); nothing to promote"
  exit 0
fi

# This checkout's scripts verify next and write the release notes, so they
# must be next's: an older copy would skip newer checks or leave sections,
# such as the compatibility notes, out of the preview (I176).
stale="$(git diff --no-ext-diff --name-only "$next" -- fork/scripts)"
if [[ -n "$stale" ]]; then
  echo "fork/scripts in $PWD differs from origin/next (${next:0:9}):" >&2
  while read -r file; do echo "  $file" >&2; done <<<"$stale"
  echo "Promote from a checkout of origin/next, such as one made with" >&2
  echo "git switch --detach origin/next, and run it again." >&2
  exit 1
fi

# Commits on main with no patch-equivalent on next would be lost by the move,
# unless next has a rebased copy: a rebase or cherry-pick keeps the author,
# author date and subject even when conflict edits change the patch.
key='%ae%x09%at%x09%s'
cherry="$(git cherry origin/next origin/main)"
rebased="$(git log --no-merges --format="$key" origin/main..origin/next)"
missing=""
while read -r mark sha; do
  [[ "$mark" == "+" ]] || continue
  commit_key="$(git log -1 --format="$key" "$sha")"
  grep -qxF -- "$commit_key" <<<"$rebased" || missing+="$sha"$'\n'
done <<<"$cherry"
if [[ -n "$missing" ]]; then
  echo "main has commits that next lacks:" >&2
  for sha in $missing; do git log -1 --format='  %h %s' "$sha" >&2; done
  if [[ -z "$drop" ]]; then
    echo "Merge or cherry-pick them into next, then promote again. If next has" >&2
    echo "their change in another form (upstream's version of a backport, say)," >&2
    echo "fork/scripts/promote.sh --drop-main-commits drops them from main." >&2
    exit 1
  fi
  read -r -p "Promoting drops these commits from main. Type drop to go on: " answer || answer=""
  [[ "$answer" == "drop" ]] || { echo "Not promoted." >&2; exit 1; }
fi

# "Checks passed" is what the next ruleset requires. When GitHub Actions runs,
# CI's last job reports it as a check run, which only the Actions app can
# create. Local CI posts it as a commit status, which anything holding the
# owner's token could post, so that must match a full run recorded on this
# Mac (D89).
run="$(gh api "repos/$repo/commits/$next/check-runs?check_name=Checks+passed" \
  --jq '[.check_runs[] | select(.app.slug == "github-actions")][0] // {} | "\(.status // "none")/\(.conclusion // "")"')"
if [[ "$run" != "completed/success" ]] &&
  ! python3 "$scripts/local_ci.py" verify --full --repo "$repo" "$next"; then
  echo "Run it on this Mac: python3 fork/scripts/local_ci.py ref next" >&2
  exit 1
fi

# The newest fork/* release: android-v* viewer releases are not server ones.
previous="$(python3 "$scripts/previous_release.py" --repo "$repo")"
echo "Promoting next ${next:0:9} over main ${main:0:9}. Release notes preview:"
echo
python3 fork/scripts/release_notes.py --ref origin/next --upstream origin/dev \
  ${previous:+--previous "$previous"}
echo

if [[ -z "$yes" ]]; then
  read -r -p "Push next to main and publish a release? [y/N] " answer
  [[ "$answer" == [yY] ]] || { echo "Not promoted."; exit 1; }
fi

git push --force-with-lease="main:$main" origin "$next:refs/heads/main"
echo "Pushed. The build and release: gh run list -R $repo --workflow 'Fork - Build image' --limit 1"
echo "If GitHub Actions does not run, publish them from here: make release-local"
