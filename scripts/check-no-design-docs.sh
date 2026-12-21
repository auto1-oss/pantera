#!/usr/bin/env bash
# Design specs, implementation plans and analysis notes are kept out of this
# repository: not in a branch, not in its history. They live with the issue
# tracker. Every such path is also in .gitignore, so a plain `git add`
# refuses them; this guard catches a forced add.
#
# Fails when the tree tracks a file under one of the paths below, or, when
# BASE_SHA is set (CI sets it to the base of the pull request), when a
# commit of BASE_SHA..HEAD adds, changes or renames one, even if a later
# commit deletes it again: a merge keeps that commit in the history.
#
# Usage: [BASE_SHA=<commit>] bash scripts/check-no-design-docs.sh
set -euo pipefail

PATHS=(docs/specs docs/plans docs/superpowers docs/analysis analysis agents)

status=0

tracked=$(git ls-files -- "${PATHS[@]}")
if [ -n "$tracked" ]; then
  echo "FAIL: the tree tracks design specs, plans or analysis notes; keep them out of the repository:"
  printf '%s\n' "$tracked" | sed 's/^/  /'
  status=1
fi

if [ -n "${BASE_SHA:-}" ]; then
  added=$(git log --format='commit %h %s' --diff-filter=ACMR --name-only \
    "${BASE_SHA}..HEAD" -- "${PATHS[@]}")
  if [ -n "$added" ]; then
    echo "FAIL: a commit of this change adds design specs, plans or analysis notes; the history keeps them even after a later delete, so drop them from these commits:"
    printf '%s\n' "$added" | sed '/^$/d; s/^/  /'
    status=1
  fi
fi

if [ "$status" -eq 0 ]; then
  echo "No design specs, plans or analysis notes in the tree${BASE_SHA:+ or in ${BASE_SHA:0:9}..HEAD}: OK"
fi
exit "$status"
