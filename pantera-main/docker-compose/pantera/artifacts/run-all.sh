#!/usr/bin/env bash
# =================================================================
# Runs the client test of every format against the running local stack
# and prints one line per format.
#
# Usage:
#   ./run-all.sh                  # every format
#   ./run-all.sh maven php file   # only these
#
# Each <format>/test.sh exits 0 when nothing failed (skips allowed),
# 1 when a check failed. Its output is kept in $LOG_DIR/<format>.log.
# Environment: see lib/common.sh.
# =================================================================
set -uo pipefail

ARTIFACTS_DIR="$(cd "$(dirname "$0")" && pwd)"
FORMATS="npm python python-uv maven gradle go php docker helm gem file terraform"
LOG_DIR="${LOG_DIR:-$(mktemp -d "${TMPDIR:-/tmp}/pantera-client-tests.XXXXXX")}"

if [ "$#" -gt 0 ]; then FORMATS="$*"; fi

failed=0
results=""
for f in $FORMATS; do
  script="$ARTIFACTS_DIR/$f/test.sh"
  if [ ! -x "$script" ]; then
    results="$results$(printf '%-10s MISSING  %s' "$f" "no executable $f/test.sh")\n"
    failed=1
    continue
  fi
  printf '\n\033[1m######## %s ########\033[0m\n' "$f"
  start=$(date +%s)
  "$script" 2>&1 | tee "$LOG_DIR/$f.log"
  code=${PIPESTATUS[0]}
  took=$(($(date +%s) - start))
  totals=$(grep -E '^[^ ].*: [0-9]+ passed, [0-9]+ failed, [0-9]+ skipped$' "$LOG_DIR/$f.log" | tail -1 | sed 's/^[^:]*: //')
  if [ "$code" -eq 0 ]; then state="PASS"; else state="FAIL"; failed=1; fi
  results="$results$(printf '%-10s %-8s %-40s %4ss' "$f" "$state" "${totals:-no summary}" "$took")\n"
done

printf '\n\033[1mClient tests\033[0m (logs in %s)\n' "$LOG_DIR"
printf '%b' "$results"
exit "$failed"
