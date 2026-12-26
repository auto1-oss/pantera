#!/usr/bin/env bash
# =================================================================
# Generic file repositories (file, file-proxy, file-group) with real
# HTTP clients (curl, and wget when installed).
#
# Covers:
#   --hosted    hosted `file`: upload, download (sha256), HEAD, listing,
#               20 parallel uploads, overwrite rule, delete, no credentials
#   --proxy     `file_proxy`: fetch, HEAD stores nothing, listing is
#               answered from the cache, `file_group` serves both
#   --cooldown  `file_proxy`/`file_group`: a file the upstream changed
#               inside the cooldown window is blocked, an old one is served
#
# Prerequisites: the local stack is up, curl, jq, python3. The sample
# repositories file, file_proxy and file_group are created when missing.
# The proxy's upstream is the Node.js nightly download directory: it
# publishes every day, so a fresh file always exists. Pantera dates a
# proxied file by the upstream's Last-Modified (HEAD), as this script does.
#
# Usage:
#   ./test.sh                # everything
#   ./test.sh --hosted | --proxy | --cooldown   (can be combined)
# =================================================================
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
# shellcheck source=../lib/common.sh
. "$SCRIPT_DIR/../lib/common.sh"

RUN_HOSTED=0; RUN_PROXY=0; RUN_COOLDOWN=0
if [ $# -eq 0 ]; then RUN_HOSTED=1; RUN_PROXY=1; RUN_COOLDOWN=1; fi
for a in "$@"; do
  case "$a" in
    --hosted) RUN_HOSTED=1 ;;
    --proxy) RUN_PROXY=1 ;;
    --cooldown) RUN_COOLDOWN=1 ;;
    *) echo "unknown option $a" >&2; exit 2 ;;
  esac
done

need_cmd curl jq python3 || summary "file"
api_login || { fail "cannot sign in to the management API"; summary "file"; }
ensure_repo file file_proxy file_group || { summary "file"; }

FILE="$PANTERA_URL/file"
PROXY="$PANTERA_URL/file_proxy"
GROUP="$PANTERA_URL/file_group"
UPSTREAM_BASE="https://nodejs.org/download/nightly"
RUN_ID="$(date +%s)-$$"
DIR="ct-$RUN_ID"
UPLOADED=""

cleanup() {
  local p
  for p in $UPLOADED; do
    curl -s -o /dev/null --max-time 30 -u "$PANTERA_CREDS" -X DELETE "$FILE/$p" || true
  done
  cleanup_scratch
}
trap cleanup EXIT

sha() { shasum -a 256 "$1" | awk '{print $1}'; }

# ---------------------------------------------------------------
if [ "$RUN_HOSTED" = 1 ]; then
  section "hosted file repository"
  SRC="$SCRATCH/payload.bin"
  head -c 65536 /dev/urandom > "$SRC"
  WANT=$(sha "$SRC")
  P="$DIR/payload.bin"

  code=$(curl -s -o /dev/null -w '%{http_code}' --max-time 60 -u "$PANTERA_CREDS" -T "$SRC" "$FILE/$P" || echo 000)
  UPLOADED="$UPLOADED $P"
  if [ "$code" = 201 ]; then pass "curl PUT upload ($code)"; else fail "curl PUT upload: expected 201, got $code"; fi

  code=$(fetch "$FILE/$P" "$SCRATCH/got.bin")
  if [ "$code" = 200 ] && [ "$(sha "$SCRATCH/got.bin")" = "$WANT" ]; then
    pass "GET returns the identical bytes (sha256)"
  else fail "GET: status $code or content differs"; fi

  hdr=$(curl -sI --max-time 30 -u "$PANTERA_CREDS" "$FILE/$P" || true)
  len=$(printf '%s' "$hdr" | awk 'tolower($1)=="content-length:"{gsub(/\r/,"",$2); print $2}' | tail -1)
  if [ "$len" = "65536" ]; then pass "HEAD reports Content-Length 65536"; else fail "HEAD Content-Length: '$len'"; fi

  listing=$(curl -s --max-time 30 -u "$PANTERA_CREDS" "$FILE/$DIR/" || true)
  expect_present "directory listing shows the upload" "$listing" "payload.bin"
  jl=$(curl -s --max-time 30 -u "$PANTERA_CREDS" -H 'Accept: application/json' "$FILE/$DIR/" || true)
  if printf '%s' "$jl" | jq -e 'type=="array" and (map(tostring)|any(test("payload.bin")))' >/dev/null 2>&1; then
    pass "JSON listing is an array that contains the upload"
  else fail "JSON listing: $jl"; fi

  if command -v wget >/dev/null 2>&1; then
    if wget -q --user="$PANTERA_USER" --password="$PANTERA_PASS" --auth-no-challenge \
        -O "$SCRATCH/wget.bin" "$FILE/$P" 2>/dev/null && [ "$(sha "$SCRATCH/wget.bin")" = "$WANT" ]; then
      pass "wget download returns the identical bytes"
    else fail "wget download failed or differs"; fi
  else skip "wget is not installed"; fi

  # Many uploads at once: none may fail.
  PAR="$SCRATCH/par"; mkdir -p "$PAR"
  i=1
  while [ "$i" -le 20 ]; do
    printf 'parallel upload %s of run %s\n' "$i" "$RUN_ID" > "$PAR/f$i.txt"
    ( curl -s -o /dev/null -w '%{http_code}' --max-time 60 -u "$PANTERA_CREDS" -T "$PAR/f$i.txt" \
        "$FILE/$DIR/par/f$i.txt" > "$PAR/f$i.code" 2>/dev/null || echo 000 > "$PAR/f$i.code" ) &
    i=$((i + 1))
  done
  wait
  UPLOADED="$UPLOADED $DIR/par"
  bad=0; i=1
  while [ "$i" -le 20 ]; do
    c=$(cat "$PAR/f$i.code"); [ "$c" = 201 ] || { bad=$((bad + 1)); info "f$i.txt answered $c"; }
    i=$((i + 1))
  done
  if [ "$bad" = 0 ]; then pass "20 parallel uploads all answered 201"; else fail "$bad of 20 parallel uploads failed"; fi
  bad=0; i=1
  while [ "$i" -le 20 ]; do
    code=$(fetch "$FILE/$DIR/par/f$i.txt" "$SCRATCH/pg.txt")
    if [ "$code" != 200 ] || ! cmp -s "$SCRATCH/pg.txt" "$PAR/f$i.txt"; then bad=$((bad + 1)); fi
    i=$((i + 1))
  done
  if [ "$bad" = 0 ]; then pass "all 20 parallel uploads read back identical"; else fail "$bad parallel uploads read back wrong"; fi

  # Overwrite rule: the repository's own "immutable" setting decides.
  imm=$(api GET /api/v1/repositories/file | jq -r '.repo.immutable // "default"')
  printf 'other content %s\n' "$RUN_ID" > "$SCRATCH/other.bin"
  code=$(curl -s -o /dev/null -w '%{http_code}' --max-time 60 -u "$PANTERA_CREDS" -T "$SCRATCH/other.bin" "$FILE/$P" || echo 000)
  if [ "$imm" = "false" ]; then
    if [ "$code" = 201 ] || [ "$code" = 200 ]; then pass "overwrite accepted: immutable is off ($code)"; else fail "overwrite with immutable off: $code"; fi
  else
    if [ "$code" = 409 ]; then pass "overwrite with other content refused (409, immutable $imm)"; else fail "overwrite: expected 409, got $code"; fi
    code=$(curl -s -o /dev/null -w '%{http_code}' --max-time 60 -u "$PANTERA_CREDS" -T "$SRC" "$FILE/$P" || echo 000)
    if [ "$code" = 201 ]; then pass "identical re-upload is accepted (201)"; else fail "identical re-upload: expected 201, got $code"; fi
    code=$(fetch "$FILE/$P" "$SCRATCH/got2.bin")
    if [ "$(sha "$SCRATCH/got2.bin")" = "$WANT" ]; then pass "stored file unchanged after the refused overwrite"; else fail "stored file changed"; fi
  fi

  expect_status "DELETE the upload" 204 DELETE "$FILE/$P"
  expect_status "GET after DELETE" 404 GET "$FILE/$P"
  expect_status "DELETE of a missing file" 404 DELETE "$FILE/$P"

  c=$(curl -s -o /dev/null -w '%{http_code}' --max-time 30 "$FILE/$DIR/par/f1.txt" || echo 000)
  if [ "$c" = 401 ]; then pass "GET without credentials is refused (401)"; else fail "GET without credentials: expected 401, got $c"; fi
  c=$(curl -s -o /dev/null -w '%{http_code}' --max-time 30 -T "$SRC" "$FILE/$DIR/anon.bin" || echo 000)
  if [ "$c" = 401 ]; then pass "PUT without credentials is refused (401)"; else fail "PUT without credentials: expected 401, got $c"; fi
fi

# ---------------------------------------------------------------
if [ "$RUN_PROXY" = 1 ]; then
  section "file_proxy and file_group"
  # A small, stable upstream file: the checksum list of an old nightly build.
  OLD=""
  idx=$(upstream "$UPSTREAM_BASE/index.json" | jq -r '.[range(40;80)].version' 2>/dev/null | head -40 || true)
  for v in $idx; do OLD="$v"; break; done
  if [ -z "$OLD" ]; then
    skip "cannot read the upstream index: proxy checks not run"
  else
    PF="$OLD/SHASUMS256.txt"
    code=$(fetch "$PROXY/$PF" "$SCRATCH/p1.txt")
    if [ "$code" = 200 ] && [ -s "$SCRATCH/p1.txt" ]; then pass "GET of an upstream file through file_proxy (200, non-empty)"
    else fail "file_proxy GET $PF: status $code"; fi
    if cmp -s "$SCRATCH/p1.txt" <(upstream "$UPSTREAM_BASE/$PF"); then pass "proxied bytes equal the upstream's"
    else fail "proxied bytes differ from the upstream"; fi

    # A HEAD miss must not store an empty file.
    PF2="$(printf '%s' "$idx" | sed -n 2p)/SHASUMS256.txt"
    hc=$(http_status HEAD "$PROXY/$PF2" -I)
    if [ "$hc" = 200 ]; then pass "HEAD of an uncached file answers $hc"; else fail "HEAD of an uncached file: $hc"; fi
    code=$(fetch "$PROXY/$PF2" "$SCRATCH/p2.txt")
    if [ "$code" = 200 ] && [ -s "$SCRATCH/p2.txt" ]; then pass "GET after the HEAD returns the full non-empty body"
    else fail "GET after HEAD: status $code, $(wc -c < "$SCRATCH/p2.txt" | tr -d ' ') bytes"; fi

    # Listing: from the cache, never from the upstream.
    lst=$(curl -s --max-time 30 -u "$PANTERA_CREDS" "$PROXY/$OLD/" || true)
    expect_present "listing of a cached directory shows the cached file" "$lst" "SHASUMS256.txt"
    lc=$(http_status GET "$PROXY/$OLD/")
    if [ "$lc" = 200 ]; then pass "listing answers 200"; else fail "listing status $lc"; fi
    empty="ct-never-fetched-$RUN_ID"
    el=$(curl -s --max-time 30 -u "$PANTERA_CREDS" "$PROXY/$empty/" || true)
    ec=$(http_status GET "$PROXY/$empty/")
    if [ "$ec" = 200 ] && ! printf '%s' "$el" | grep -qi 'nightly'; then pass "listing of a never-fetched directory is empty, not the upstream's page"
    else fail "never-fetched directory listing: status $ec"; fi
    rl=$(curl -s --max-time 30 -u "$PANTERA_CREDS" "$PROXY/" || true)
    if printf '%s' "$rl" | grep -q 'Index of'; then fail "root listing is the upstream's page"; else pass "root listing is not the upstream's page"; fi
    code=$(fetch "$PROXY/$OLD/SHASUMS256.txt" "$SCRATCH/p3.txt")
    if [ "$code" = 200 ] && [ -s "$SCRATCH/p3.txt" ]; then pass "files below a listed directory are still served"; else fail "file below a listed directory: $code"; fi

    # Group: a hosted file and a proxied file.
    GP="ct-$RUN_ID-group.txt"
    printf 'group member %s\n' "$RUN_ID" > "$SCRATCH/g.txt"
    c=$(curl -s -o /dev/null -w '%{http_code}' --max-time 60 -u "$PANTERA_CREDS" -T "$SCRATCH/g.txt" "$FILE/$GP" || echo 000)
    UPLOADED="$UPLOADED $GP"
    code=$(fetch "$GROUP/$GP" "$SCRATCH/g2.txt")
    if [ "$c" = 201 ] && [ "$code" = 200 ] && cmp -s "$SCRATCH/g.txt" "$SCRATCH/g2.txt"; then pass "file_group serves a hosted file"
    else fail "file_group hosted file: upload $c, GET $code"; fi
    code=$(fetch "$GROUP/$PF" "$SCRATCH/g3.txt")
    if [ "$code" = 200 ] && cmp -s "$SCRATCH/g3.txt" "$SCRATCH/p1.txt"; then pass "file_group serves a proxied file"
    else fail "file_group proxied file: status $code"; fi
    expect_status "file_group answers 404 for a file no member has" 404 GET "$GROUP/ct-missing-$RUN_ID.bin"
    c=$(curl -s -o /dev/null -w '%{http_code}' --max-time 30 "$PROXY/$PF" || echo 000)
    if [ "$c" = 401 ]; then pass "file_proxy without credentials is refused (401)"; else fail "file_proxy without credentials: $c"; fi
  fi
fi

# ---------------------------------------------------------------
if [ "$RUN_COOLDOWN" = 1 ]; then
  section "cooldown on file_proxy and file_group"
  if cooldown_start file_proxy; then
    # The newest nightly directories; Pantera dates a file by the upstream's
    # Last-Modified (HEAD), so ask for exactly that.
    versions=$(upstream "$UPSTREAM_BASE/index.json" | jq -r '.[].version' 2>/dev/null || true)
    FRESH=""; FRESH_LM=""; OLDF=""; OLDF_LM=""; n=0; newest_age=""
    for v in $versions; do
      n=$((n + 1)); [ "$n" -le 40 ] || break
      lm=$(curl -sI --max-time 30 "$UPSTREAM_BASE/$v/SHASUMS256.txt" | awk -F': ' 'tolower($1)=="last-modified"{gsub(/\r/,"",$2); print $2}' | tail -1)
      [ -n "$lm" ] || continue
      [ -n "$newest_age" ] || newest_age=$(age_of "$lm")
      if [ -z "$FRESH" ] && fresh_in_window "$lm" "$COOLDOWN_WINDOW"; then FRESH="$v/SHASUMS256.txt"; FRESH_LM="$lm"; fi
      if [ -z "$OLDF" ] && old_enough "$lm" "$COOLDOWN_WINDOW"; then OLDF="$v/SHASUMS256.txt"; OLDF_LM="$lm"; fi
      [ -z "$FRESH" ] || [ -z "$OLDF" ] || break
    done
    if [ -z "$FRESH" ]; then
      skip "no file changed inside the window upstream (nightly index; newest SHASUMS256.txt is $newest_age old)"
    else
      info "fresh file: $FRESH (Last-Modified $FRESH_LM, $(age_of "$FRESH_LM") old)"
      expect_cooldown_block "fresh file is blocked through file_proxy" "$PROXY/$FRESH"
      expect_cooldown_block "fresh file is blocked through file_group" "$GROUP/$FRESH"
      c=$(curl -s -o /dev/null -w '%{http_code}' --max-time 30 -u "$PANTERA_CREDS" -I "$PROXY/$FRESH" || echo 000)
      info "HEAD of the fresh file answers $c"
    fi
    if [ -z "$OLDF" ]; then
      skip "no file older than the window among the newest 40 nightly directories"
    else
      info "old file: $OLDF (Last-Modified $OLDF_LM, $(age_of "$OLDF_LM") old)"
      code=$(fetch "$PROXY/$OLDF" "$SCRATCH/c1.txt")
      if [ "$code" = 200 ] && [ -s "$SCRATCH/c1.txt" ]; then pass "old file is served through file_proxy (200)"; else fail "old file via file_proxy: $code"; fi
      code=$(fetch "$GROUP/$OLDF" "$SCRATCH/c2.txt")
      if [ "$code" = 200 ] && [ -s "$SCRATCH/c2.txt" ]; then pass "old file is served through file_group (200)"; else fail "old file via file_group: $code"; fi
    fi
  fi
fi

summary "file"
