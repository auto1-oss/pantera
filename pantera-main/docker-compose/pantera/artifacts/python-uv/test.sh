#!/usr/bin/env bash
# =================================================================
# PEP 691 JSON Simple API, PEP 700 upload-time and cooldown, with uv
#
# The repositories pypi, pypi_proxy and pypi_group are created from
# ../../repo/*.yaml when the stack lacks them. The script uploads its own
# `hello` package (a unique version per run, built from ../python with
# `uv build`, published with `uv publish`) and deletes it at the end, so it
# does not depend on python/test.sh having run.
#
# Prerequisites:
#   - the local Pantera stack (nginx on $PANTERA_URL), uv, python3, curl, jq
#   - internet access to pypi.org (cooldown asks it for release dates)
#   uv reads no user configuration (XDG_CONFIG_HOME points to a temp dir) and uses its own cache; the project is
#   copied to a temp dir, so uv.lock and pyproject.toml here stay untouched.
#   Credentials are never printed.
#
# Usage:
#   ./test.sh                # everything
#   ./test.sh --json-only    # just the raw JSON endpoint
#   ./test.sh --lock-only    # JSON + uv lock + exclude-newer checks (no install)
#   ./test.sh --cooldown     # cooldown only: a fresh upstream version is not
#                            # resolved through pypi_group, an old one is;
#                            # then --firstfetch
#   ./test.sh --firstfetch   # on a temporary proxy made from pypi_proxy
#                            # (created and deleted by the run, nothing
#                            # stored) `uv pip install` of a fresh file by
#                            # its URL, as from a lock file, fails with 403
#                            # and the file stays refused; the old one installs
#
# (The pytest suite in tests/ reads the index from the environment variable
# PANTERA_URL as a full index URL, so it is run here with that set.)
# =================================================================
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
. "$SCRIPT_DIR/../lib/common.sh"
. "$SCRIPT_DIR/../python/pypi-fresh.sh"

MODE="${1:-all}"
case "$MODE" in all|--json-only|--lock-only|--cooldown|--firstfetch) ;; *) echo "unknown option $MODE" >&2; exit 2 ;; esac

HOSTED="$PANTERA_URL/pypi"
UP_USER=$(python3 -I -c 'import sys,urllib.parse; print(urllib.parse.quote(sys.argv[1], safe=""))' "$PANTERA_USER")
UP_PASS=$(python3 -I -c 'import sys,urllib.parse; print(urllib.parse.quote(sys.argv[1], safe=""))' "$PANTERA_PASS")
GROUP_PLAIN="$PANTERA_URL/pypi_group/simple/"
INDEX_URL=$(printf '%s' "$GROUP_PLAIN" | sed "s#^\(https\{0,1\}://\)#\1$UP_USER:$UP_PASS@#")
HELLO_VER="1.0.$(date +%s)"
HELLO_UPLOADED=""

mask() { sed -e "s#$UP_USER:$UP_PASS@#***:***@#g" -e "s#$PANTERA_PASS#***#g"; }

# uv_in <dir> <uv args...>: uv without user configuration, own cache; output
# (masked) in $SCRATCH/uv.log; status returned.
uv_in() {
  local dir=$1 rc
  shift
  ( cd "$dir" && XDG_CONFIG_HOME="$SCRATCH/xdg" UV_CACHE_DIR="$SCRATCH/uv-cache" UV_NO_PROGRESS=1 \
      UV_DEFAULT_INDEX="$INDEX_URL" uv "$@" ) > "$SCRATCH/uv.raw" 2>&1 && rc=0 || rc=$?
  mask < "$SCRATCH/uv.raw" > "$SCRATCH/uv.log"
  return $rc
}
uv_tail() { tail -3 "$SCRATCH/uv.log" | cut -c1-200 | tr '\n' ' '; }

need_cmd uv python3 curl jq || summary "python-uv"
api_login
ensure_repo pypi pypi_proxy pypi_group || summary "python-uv"

# ---------------------------------------------------------------
# hello: build and publish with uv
# ---------------------------------------------------------------
publish_hello() {
  local src="$SCRATCH/hello-src" f
  mkdir -p "$src"
  cp -R "$SCRIPT_DIR/../python/pyproject.toml" "$SCRIPT_DIR/../python/README.md" \
        "$SCRIPT_DIR/../python/MANIFEST.in" "$SCRIPT_DIR/../python/LICENSE" \
        "$SCRIPT_DIR/../python/src" "$src/"
  sed -i.bak "s/^version = .*/version = \"$HELLO_VER\"/" "$src/pyproject.toml" && rm -f "$src/pyproject.toml.bak"
  if ! uv_in "$src" build --out-dir dist; then
    fail "uv build hello $HELLO_VER: $(uv_tail)"; return 1
  fi
  if ( cd "$src" && XDG_CONFIG_HOME="$SCRATCH/xdg" UV_CACHE_DIR="$SCRATCH/uv-cache" \
         uv publish --publish-url "$HOSTED/" --username "$PANTERA_USER" --password "$PANTERA_PASS" dist/* ) 2>&1 | mask > "$SCRATCH/uv.log"; then
    for f in "$src"/dist/*; do HELLO_UPLOADED="$HELLO_UPLOADED $(basename "$f")"; done
    pass "uv publish hello $HELLO_VER to pypi"
  else
    fail "uv publish hello $HELLO_VER: $(uv_tail)"; return 1
  fi
}

delete_hello() {
  local f
  for f in $HELLO_UPLOADED; do http_status DELETE "$HOSTED/hello/$HELLO_VER/$f" >/dev/null; done
}

# ---------------------------------------------------------------
# Test 1: raw PEP 691 JSON endpoint
# ---------------------------------------------------------------
test_json() {
  section "Test 1: raw PEP 691 JSON endpoint (hello, hosted member of pypi_group)"
  local code
  code=$(fetch "${GROUP_PLAIN}hello/" "$SCRATCH/pep691.json" -H 'Accept: application/vnd.pypi.simple.v1+json')
  if [ "$code" != "200" ]; then fail "expected HTTP 200, got $code"; return; fi
  pass "JSON page answers 200"
  if ! python3 -I -m json.tool "$SCRATCH/pep691.json" >/dev/null 2>&1; then
    fail "response is not valid JSON"; return
  fi
  if python3 -I - "$SCRATCH/pep691.json" <<'PY'
import json, sys
data = json.load(open(sys.argv[1]))
av = data.get('meta', {}).get('api-version', '')
assert av and tuple(int(x) for x in av.split('.')) >= (1, 1), 'api-version must be >= 1.1, got %r' % av
assert data.get('name') == 'hello', 'wrong name: %s' % data.get('name')
assert len(data.get('files', [])) > 0, 'no files in response'
for f in data['files']:
    url = f.get('url', '')
    assert not url.startswith('//'), 'protocol-relative URL: %s' % url
    assert 'sha256' in f.get('hashes', {}), 'missing sha256 for %s' % f.get('filename')
    yanked = f.get('yanked')
    assert yanked is False or isinstance(yanked, str), 'yanked must be false or string: %s' % yanked
PY
  then
    pass "PEP 691 structure: api-version >= 1.1, relative URLs, sha256, yanked"
  else
    fail "PEP 691 structure check failed"
  fi
}

# ---------------------------------------------------------------
# Tests 2-4: uv lock, exclude-newer
# ---------------------------------------------------------------
test_lock() {
  section "Test 2: uv lock (PEP 691 resolution of the project)"
  local proj="$SCRATCH/proj" cutoff resolved d
  mkdir -p "$proj"
  cp -R "$SCRIPT_DIR/pyproject.toml" "$SCRIPT_DIR/README.md" "$SCRIPT_DIR/src" "$SCRIPT_DIR/tests" "$proj/"
  sed -i.bak "s#^index-url = .*#index-url = \"$INDEX_URL\"#" "$proj/pyproject.toml" && rm -f "$proj/pyproject.toml.bak"
  if uv_in "$proj" lock; then pass "uv lock"; else fail "uv lock: $(uv_tail)"; fi

  section "Test 3: exclude-newer pins a proxied package to an old version"
  # requests 2.28.0 was published 2022-06-09, 2.28.1 2022-06-29: with the
  # cutoff 2022-06-15 uv must resolve exactly 2.28.0, which needs the
  # upload-time of the proxy's JSON page.
  d="$SCRATCH/exclude-proxy"; mkdir -p "$d"
  cat > "$d/pyproject.toml" <<PYPROJECT
[project]
name = "exclude-newer-proxy-test"
version = "0.1.0"
requires-python = ">=3.10"
dependencies = ["requests>=2.28.0"]

[build-system]
requires = ["hatchling"]
build-backend = "hatchling.build"

[tool.uv]
index-url = "$INDEX_URL"
exclude-newer = "2022-06-15T00:00:00Z"
PYPROJECT
  if uv_in "$d" lock; then
    resolved=$(grep -A1 'name = "requests"' "$d/uv.lock" | grep 'version' | head -1 | sed 's/.*"\(.*\)"/\1/')
    if [ "$resolved" = "2.28.0" ]; then pass "requests pinned to $resolved (the proxy forwards upload-time)"; else
      fail "expected requests==2.28.0, got ${resolved:-nothing}: the proxy is not forwarding PEP 700 upload-time"; fi
  else
    fail "uv lock with exclude-newer failed: $(uv_tail)"
  fi

  section "Test 4: exclude-newer rejects the hosted package uploaded just now"
  cutoff=$(python3 -I -c "from datetime import datetime, timedelta, timezone; print((datetime.now(timezone.utc) - timedelta(days=30)).strftime('%Y-%m-%dT00:00:00Z'))")
  d="$SCRATCH/exclude-hosted"; mkdir -p "$d"
  sed -e 's/exclude-newer-proxy-test/exclude-newer-hosted-test/' \
      -e 's/"requests>=2.28.0"/"hello>=0.2.0"/' \
      -e "s/^exclude-newer = .*/exclude-newer = \"$cutoff\"/" "$SCRATCH/exclude-proxy/pyproject.toml" > "$d/pyproject.toml"
  if uv_in "$d" lock; then
    fail "uv lock accepted hello although it was uploaded after $cutoff: upload-time is missing from the hosted JSON"
  elif grep -qi 'hello' "$SCRATCH/uv.log"; then
    pass "hello is excluded: uploaded after the cutoff $cutoff (PEP 700 upload-time works for hosted)"
  else
    fail "uv lock failed, but not because of hello: $(uv_tail)"
  fi
  if [ "$MODE" = "--lock-only" ]; then return; fi

  section "Test 5: uv sync + pytest"
  if uv_in "$proj" sync; then pass "uv sync"; else fail "uv sync: $(uv_tail)"; return; fi
  uv_in "$proj" add --dev pytest requests >/dev/null 2>&1 || true
  if ( cd "$proj" && PANTERA_URL="$INDEX_URL" XDG_CONFIG_HOME="$SCRATCH/xdg" UV_CACHE_DIR="$SCRATCH/uv-cache" \
         uv run python -m pytest tests/ -q ) 2>&1 | mask > "$SCRATCH/pytest.log"; then
    pass "pytest tests/ ($(tail -1 "$SCRATCH/pytest.log" | tr -d '=' | sed 's/^ *//'))"
  else
    fail "pytest tests/: $(tail -3 "$SCRATCH/pytest.log" | tr '\n' ' ')"
  fi
}

# ---------------------------------------------------------------
# Cooldown
# ---------------------------------------------------------------
test_cooldown() {
  section "Cooldown: uv resolves an old version, not the fresh one, through pypi_group"
  cooldown_start pypi_proxy || return 0
  pypi_find_fresh "$COOLDOWN_WINDOW" || return 0
  local d="$SCRATCH/cooldown" ver
  for ver in "$FRESH_VER" "$OLD_VER"; do
    mkdir -p "$d-$ver"
    cat > "$d-$ver/pyproject.toml" <<PYPROJECT
[project]
name = "cooldown-probe"
version = "0.1.0"
requires-python = ">=3.10"
dependencies = ["$FRESH_PKG==$ver"]

[tool.uv]
package = false
index-url = "$INDEX_URL"
PYPROJECT
  done
  # Fresh: no version matches, and the message names the package.
  if uv_in "$d-$FRESH_VER" lock; then
    fail "uv resolved fresh $FRESH_PKG==$FRESH_VER through pypi_group"
  elif grep -q "$FRESH_PKG" "$SCRATCH/uv.log" && grep -qiE 'no solution|not found|cannot be used|only the versions|no version' "$SCRATCH/uv.log"; then
    pass "uv cannot resolve $FRESH_PKG==$FRESH_VER (not offered by pypi_group)"
  else
    fail "uv failed on $FRESH_PKG==$FRESH_VER, but not as a missing version: $(uv_tail)"
  fi
  # Old: resolves, and the lock holds that version.
  if uv_in "$d-$OLD_VER" lock && grep -q "version = \"$OLD_VER\"" "$d-$OLD_VER/uv.lock"; then
    pass "uv resolves old $FRESH_PKG==$OLD_VER through pypi_group"
  else
    fail "uv cannot resolve old $FRESH_PKG==$OLD_VER: $(uv_tail)"
  fi
  # Same through the proxy index directly.
  local saved="$INDEX_URL"
  INDEX_URL=$(printf '%s' "$PANTERA_URL/pypi_proxy/simple/" | sed "s#^\(https\{0,1\}://\)#\1$UP_USER:$UP_PASS@#")
  sed -i.bak "s#^index-url = .*#index-url = \"$INDEX_URL\"#" "$d-$FRESH_VER/pyproject.toml" && rm -f "$d-$FRESH_VER/pyproject.toml.bak"
  rm -f "$d-$FRESH_VER/uv.lock"
  if uv_in "$d-$FRESH_VER" lock; then
    fail "uv resolved fresh $FRESH_PKG==$FRESH_VER through pypi_proxy"
  else
    pass "uv cannot resolve $FRESH_PKG==$FRESH_VER through pypi_proxy"
  fi
  INDEX_URL="$saved"
}

# ---------------------------------------------------------------
# Cooldown of a file asked for before its project page
#
# uv installs from a lock or requirements file by the file URL, without
# reading the project page. A proxy that has no page of the project dates
# the version from the page it fetches first and refuses a fresh one.
# Checked with uv as the first client of a new proxy made from
# repo/pypi_proxy.yaml, which the run deletes at the end. The file URL is
# /<repo>/packages/<path below files.pythonhosted.org/packages/>, the link
# the proxy's project pages carry.
# ---------------------------------------------------------------
test_firstfetch() {
  section "Cooldown: uv asks a temporary proxy for a file before its project page"
  local ff="" base url d="$SCRATCH/firstfetch" ver path sha
  temp_proxy_repo pypi_proxy ff || return 0
  cooldown_start "$ff" || return 0
  if [ -z "${FRESH_PKG:-}" ]; then pypi_find_fresh "$COOLDOWN_WINDOW" || return 0; fi
  if [ -z "$FRESH_WHEEL_PATH" ] || [ -z "$FRESH_WHEEL_SHA256" ] || [ -z "$OLD_PATH" ] || [ -z "$OLD_SHA256" ]; then
    fail "pypi.org gave no file path or sha256 for $FRESH_PKG $FRESH_VER / $OLD_VER"; return 0
  fi
  base="$PANTERA_URL/$ff/packages"
  mkdir -p "$d"
  for ver in fresh old; do
    if [ "$ver" = fresh ]; then path=$FRESH_WHEEL_PATH; sha=$FRESH_WHEEL_SHA256; else path=$OLD_PATH; sha=$OLD_SHA256; fi
    # The URL carries the credentials (never printed).
    url=$(printf '%s' "$base/$path" | sed "s#^\(https\{0,1\}://\)#\1$UP_USER:$UP_PASS@#")
    printf '%s @ %s --hash=sha256:%s\n' "$FRESH_PKG" "$url" "$sha" > "$d/$ver.txt"
  done
  if uv_in "$d" pip install --no-index --no-deps --require-hashes --no-cache \
       --target "$d/target-fresh" -r "$d/fresh.txt"; then
    fail "$ff: uv installed fresh $FRESH_WHEEL by its URL"
  elif grep -q '403' "$SCRATCH/uv.log"; then
    pass "$ff: uv pip install of fresh $FRESH_WHEEL by its URL fails with 403"
  else
    fail "$ff: uv pip install of fresh $FRESH_WHEEL failed without a 403: $(uv_tail)"
  fi
  expect_cooldown_block "$ff: file $FRESH_WHEEL after uv (nothing was stored)" "$base/$FRESH_WHEEL_PATH"
  if uv_in "$d" pip install --no-index --no-deps --require-hashes --no-cache \
       --target "$d/target-old" -r "$d/old.txt" \
     && ls -d "$d/target-old/"*"-$OLD_VER.dist-info" >/dev/null 2>&1; then
    pass "$ff: uv pip install of old $OLD_FILE by its URL works (hash checked)"
  else
    fail "$ff: uv pip install of old $OLD_FILE by its URL: $(uv_tail)"
  fi
}

case "$MODE" in
  --cooldown) test_cooldown; test_firstfetch ;;
  --firstfetch) test_firstfetch ;;
  --json-only) publish_hello && test_json; delete_hello ;;
  *)
    if publish_hello; then
      test_json
      test_lock
    fi
    delete_hello
    if [ "$MODE" = "all" ]; then test_cooldown; test_firstfetch; fi
    ;;
esac
summary "python-uv"
