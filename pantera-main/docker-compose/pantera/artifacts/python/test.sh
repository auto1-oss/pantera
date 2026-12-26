#!/usr/bin/env bash
# =================================================================
# PyPI test with the real clients: pip, twine (and python -m build).
#
# Covers (repositories pypi, pypi_proxy, pypi_group; created from
# ../../repo/*.yaml when the stack lacks them):
#   --hosted    build the sample package `hello` (unique version per run),
#               twine upload to `pypi`, pip install through `pypi_group` at
#               once, PEP 503 HTML and PEP 691 JSON pages list it, an upload
#               whose file name is longer than 255 bytes answers 400,
#               an old upstream package installs through the group,
#               no credentials answer 401, the test upload is deleted again
#   --cooldown  a version released upstream inside the cooldown window is
#               hidden by `pypi_proxy` and `pypi_group` (HTML and JSON pages),
#               its file answers 403 blocked, pip cannot download it, while
#               an old version of the same project is listed and downloads;
#               then --firstfetch
#   --firstfetch  on temporary proxies made from pypi_proxy (created and
#               deleted by the run, nothing stored): the file of a fresh
#               version asked for before the project page answers 403
#               blocked, also when asked again, and an old file 200 with the
#               upstream sha256; pip installing the fresh file by its URL (as
#               from a lock file) fails with 403, the old one installs
#
# Prerequisites:
#   - the local Pantera stack (nginx on $PANTERA_URL), python3 with venv, curl, jq
#   - internet access to pypi.org (the cooldown check asks it for release dates)
#   The clients run in a venv under a temp dir; pip and twine read no user
#   configuration (no pip.conf, no ~/.pypirc); credentials are never printed.
#   Behind a TLS-inspecting proxy, set SSL_CERT_FILE / PIP_CERT to its CA bundle.
#
# Usage:
#   ./test.sh               # everything
#   ./test.sh --hosted      # hosted upload / install only
#   ./test.sh --cooldown    # cooldown only (with --firstfetch)
#   ./test.sh --firstfetch  # a file asked for before its project page only
# =================================================================
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
. "$SCRIPT_DIR/../lib/common.sh"
. "$SCRIPT_DIR/pypi-fresh.sh"

SECTION="${1:-all}"
case "$SECTION" in all|--hosted|--cooldown|--firstfetch) ;; *) echo "unknown option $SECTION" >&2; exit 2 ;; esac

HOSTED="$PANTERA_URL/pypi"
GROUP_SIMPLE="$PANTERA_URL/pypi_group/simple"
PROXY_SIMPLE="$PANTERA_URL/pypi_proxy/simple"
UP_PASS=$(python3 -I -c 'import sys,urllib.parse; print(urllib.parse.quote(sys.argv[1], safe=""))' "$PANTERA_PASS")
UP_USER=$(python3 -I -c 'import sys,urllib.parse; print(urllib.parse.quote(sys.argv[1], safe=""))' "$PANTERA_USER")
VENV="$SCRATCH/venv"
UPLOADED=""

# index_url <repo-simple-url>: the URL with the credentials in it (never printed).
index_url() { printf '%s' "$1" | sed "s#^\(https\{0,1\}://\)#\1$UP_USER:$UP_PASS@#"; }

# mask: hides the credentials in client output.
mask() { sed -e "s#$UP_USER:$UP_PASS@#***:***@#g" -e "s#$PANTERA_PASS#***#g"; }

# pip_tail: the last line of the pip log, cut short.
pip_tail() { tail -1 "$SCRATCH/pip.log" | cut -c1-160; }

# pip_in <index-simple-url> <pip args...>: pip of the venv, no user config,
# own cache; output in $SCRATCH/pip.log (masked), status returned.
pip_in() {
  local idx=$1 rc
  shift
  PIP_CONFIG_FILE=/dev/null PIP_INDEX_URL="$(index_url "$idx")" PIP_NO_INPUT=1 \
    PIP_DISABLE_PIP_VERSION_CHECK=1 PIP_CACHE_DIR="$SCRATCH/pip-cache" \
    "$VENV/bin/pip" "$@" > "$SCRATCH/pip.raw" 2>&1 && rc=0 || rc=$?
  mask < "$SCRATCH/pip.raw" > "$SCRATCH/pip.log"
  return $rc
}

api_login
need_cmd python3 curl jq || summary "python"
ensure_repo pypi pypi_proxy pypi_group || summary "python"

# ---------------------------------------------------------------
# venv with build and twine (installed through Pantera when possible)
# ---------------------------------------------------------------
bootstrap_venv() {
  section "client tools (venv)"
  if ! python3 -m venv "$VENV" >/dev/null 2>&1; then
    skip "python3 -m venv failed"; return 1
  fi
  if pip_in "$GROUP_SIMPLE" install setuptools wheel build twine; then
    pass "build and twine installed into a venv through pypi_group"
  else
    info "install through pypi_group failed ($(pip_tail)); trying pypi.org"
    if PIP_CONFIG_FILE=/dev/null PIP_CACHE_DIR="$SCRATCH/pip-cache" \
         "$VENV/bin/pip" install -q setuptools wheel build twine >"$SCRATCH/pip.log" 2>&1; then
      fail "build and twine need pypi.org: installing through pypi_group failed"
    else
      skip "cannot install build and twine (see TLS note in the header): $(pip_tail)"
      return 1
    fi
  fi
  return 0
}

# ---------------------------------------------------------------
# Hosted repository
# ---------------------------------------------------------------
section_hosted() {
  section "hosted pypi: twine upload, pip install through pypi_group"
  local ver="1.0.$(date +%s)" src="$SCRATCH/hello" f names
  mkdir -p "$src"
  cp -R "$SCRIPT_DIR/pyproject.toml" "$SCRIPT_DIR/README.md" "$SCRIPT_DIR/MANIFEST.in" \
        "$SCRIPT_DIR/LICENSE" "$SCRIPT_DIR/src" "$src/"
  sed -i.bak "s/^version = .*/version = \"$ver\"/" "$src/pyproject.toml" && rm -f "$src/pyproject.toml.bak"
  if ( cd "$src" && "$VENV/bin/python" -m build --no-isolation --outdir dist >"$SCRATCH/build.log" 2>&1 ); then
    pass "python -m build hello $ver (sdist and wheel)"
  else
    fail "python -m build failed: $(tail -3 "$SCRATCH/build.log")"; return
  fi
  if "$VENV/bin/twine" check "$src"/dist/* >"$SCRATCH/twine.log" 2>&1; then
    pass "twine check"
  else
    fail "twine check: $(tail -3 "$SCRATCH/twine.log")"
  fi
  names=$(cd "$src/dist" && ls)

  if TWINE_USERNAME="$PANTERA_USER" TWINE_PASSWORD="$PANTERA_PASS" \
       "$VENV/bin/twine" upload --config-file /dev/null --non-interactive --disable-progress-bar \
       --repository-url "$HOSTED" "$src"/dist/* 2>&1 | mask > "$SCRATCH/twine.log" \
     && ! grep -qiE 'error|HTTPError' "$SCRATCH/twine.log"; then
    pass "twine upload hello $ver to pypi"
    UPLOADED="$names"; UPLOADED_VER=$ver
  else
    fail "twine upload failed: $(tail -3 "$SCRATCH/twine.log")"; return
  fi

  # Pip installs the file at once, through the group (hosted member first).
  if pip_in "$GROUP_SIMPLE" install --no-deps --target "$SCRATCH/target-hello" "hello==$ver"; then
    pass "pip install hello==$ver through pypi_group"
  else
    fail "pip install hello==$ver through pypi_group: $(pip_tail)"
  fi
  if [ -f "$SCRATCH/target-hello/hello/cli.py" ] \
     && PYTHONPATH="$SCRATCH/target-hello" "$VENV/bin/python" -I -c 'import sys; sys.path.insert(0, sys.argv[1]); import hello' "$SCRATCH/target-hello" 2>/dev/null; then
    pass "installed package imports"
  else
    fail "installed package is missing or does not import"
  fi

  # Simple pages: PEP 503 HTML and PEP 691 JSON.
  local html json
  html=$(curl -s --max-time 60 -u "$PANTERA_CREDS" -H 'Accept: text/html' "$GROUP_SIMPLE/hello/")
  for f in $names; do expect_present "PEP 503 HTML page of the group lists $f" "$html" "$f"; done
  json=$(curl -s --max-time 60 -u "$PANTERA_CREDS" -H 'Accept: application/vnd.pypi.simple.v1+json' "$GROUP_SIMPLE/hello/")
  if printf '%s' "$json" | jq -e --arg v "$ver" '.name == "hello" and ([.files[].filename] | map(contains($v)) | any)' >/dev/null 2>&1; then
    pass "PEP 691 JSON page of the group lists hello $ver"
  else
    fail "PEP 691 JSON page of the group does not list hello $ver"
  fi
  json=$(curl -s --max-time 60 -u "$PANTERA_CREDS" -H 'Accept: application/vnd.pypi.simple.v1+json' "$HOSTED/simple/hello/")
  if printf '%s' "$json" | jq -e --arg v "$ver" '[.files[] | select(.filename | contains($v)) | .hashes.sha256] | length > 0' >/dev/null 2>&1; then
    pass "PEP 691 JSON page of the hosted repository lists hello $ver with a sha256"
  else
    fail "PEP 691 JSON page of the hosted repository lacks hello $ver or its sha256"
  fi

  # A file name longer than 255 bytes is refused with 400.
  local long code
  long="hello-$ver-$(printf 'a%.0s' $(seq 1 260)).tar.gz"
  code=$(curl -s -o "$SCRATCH/long.out" -w '%{http_code}' --max-time 60 -u "$PANTERA_CREDS" \
    -F ':action=file_upload' -F 'protocol_version=1' -F 'name=hello' -F "version=$ver" \
    -F 'filetype=sdist' -F "content=@$src/dist/hello-$ver.tar.gz;filename=$long" "$HOSTED/")
  if [ "$code" = "400" ]; then pass "upload with a ${#long}-byte file name answers 400"; else
    fail "upload with a ${#long}-byte file name: expected 400, got $code"; fi

  # An old upstream package through the group (proxy member).
  if pip_in "$GROUP_SIMPLE" install --no-deps --target "$SCRATCH/target-six" "six==1.16.0"; then
    pass "pip install six==1.16.0 (upstream, old) through pypi_group"
  else
    fail "pip install six==1.16.0 through pypi_group: $(pip_tail)"
  fi
  [ -f "$SCRATCH/target-six/six.py" ] && pass "six.py installed" || fail "six.py was not installed"

  # No credentials: 401.
  expect_status_anon "simple page of pypi_group without credentials" 401 "$GROUP_SIMPLE/hello/"
  expect_status_anon "simple page of pypi without credentials" 401 "$HOSTED/simple/hello/"
  code=$(curl -s -o /dev/null -w '%{http_code}' --max-time 60 -F ':action=file_upload' \
    -F 'name=hello' -F "version=$ver" -F "content=@$src/dist/hello-$ver.tar.gz" "$HOSTED/" || true)
  if [ "$code" = "401" ]; then pass "upload without credentials (401)"; else fail "upload without credentials: expected 401, got $code"; fi
  # pip with an index URL without credentials must fail.
  if PIP_CONFIG_FILE=/dev/null PIP_INDEX_URL="$GROUP_SIMPLE/" PIP_NO_INPUT=1 PIP_CACHE_DIR="$SCRATCH/pip-cache-anon" \
       "$VENV/bin/pip" download --no-deps -d "$SCRATCH/anon2" "hello==$ver" >/dev/null 2>&1; then
    fail "pip without credentials downloaded hello"
  else
    pass "pip without credentials cannot download hello"
  fi

  # Clean up what this run uploaded.
  for f in $UPLOADED; do
    code=$(http_status DELETE "$HOSTED/hello/$ver/$f")
    if [ "$code" = "200" ]; then :; else info "cleanup of $f answered $code"; fi
  done
}

expect_status_anon() {
  local got
  got=$(curl -s -o /dev/null -w '%{http_code}' --max-time 60 "$3" || echo 000)
  if [ "$got" = "$2" ]; then pass "$1 ($got)"; else fail "$1: expected $2, got $got"; fi
}

# ---------------------------------------------------------------
# Cooldown
# ---------------------------------------------------------------
cooldown_check() {
  local label=$1 simple=$2 filebase=$3 f html json path file name
  local fnames
  fnames=$(printf '%s\n' "$FRESH_FILES" | cut -d'|' -f1)
  html=$(curl -s --max-time 60 -u "$PANTERA_CREDS" -H 'Accept: text/html' "$simple/$FRESH_PKG/")
  json=$(curl -s --max-time 60 -u "$PANTERA_CREDS" -H 'Accept: application/vnd.pypi.simple.v1+json' "$simple/$FRESH_PKG/")
  # The old version proves the page was served at all.
  expect_present "$label: HTML page lists old $FRESH_PKG $OLD_VER" "$html" "$OLD_FILE"
  if printf '%s' "$json" | jq -e --arg f "$OLD_FILE" '[.files[].filename] | index($f) != null' >/dev/null 2>&1; then
    pass "$label: JSON page lists old $FRESH_PKG $OLD_VER"
  else
    fail "$label: JSON page does not list old $FRESH_PKG $OLD_VER"
  fi
  for name in $fnames; do
    expect_absent "$label: HTML page hides fresh $name" "$html" "$name"
    expect_absent "$label: JSON page hides fresh $name" "$json" "$name"
  done
  # The file URL of the fresh version is blocked.
  while IFS='|' read -r name path; do
    [ -n "$name" ] || continue
    expect_cooldown_block "$label: file $name" "$filebase/packages/$path"
  done <<EOF2
$FRESH_FILES
EOF2
  # The old file downloads with 200.
  file=$(printf '%s' "$json" | jq -r --arg f "$OLD_FILE" '.files[] | select(.filename == $f) | .url' | head -1)
  if [ -n "$file" ]; then
    case "$file" in http*) ;; *) file="$PANTERA_URL$file" ;; esac
    expect_status "$label: old file $OLD_FILE downloads" 200 GET "$file"
  else
    fail "$label: no URL for $OLD_FILE"
  fi
  # The real client.
  if pip_in "$simple/" download --no-deps -d "$SCRATCH/dl-fresh-$$" "$FRESH_PKG==$FRESH_VER"; then
    fail "$label: pip downloaded fresh $FRESH_PKG==$FRESH_VER"
  elif grep -q 'No matching distribution\|Could not find a version' "$SCRATCH/pip.log" \
       && ! grep -E 'from versions' "$SCRATCH/pip.log" | grep -qE "[ (]$(printf '%s' "$FRESH_VER" | sed 's/\./\\./g')[,)]"; then
    pass "$label: pip cannot download $FRESH_PKG==$FRESH_VER (not offered)"
  else
    fail "$label: pip failed, but not as 'no matching version': $(pip_tail)"
  fi
  if pip_in "$simple/" download --no-deps -d "$SCRATCH/dl-old-$$" "$FRESH_PKG==$OLD_VER"; then
    pass "$label: pip downloads old $FRESH_PKG==$OLD_VER"
  else
    fail "$label: pip cannot download old $FRESH_PKG==$OLD_VER: $(pip_tail)"
  fi
}

section_cooldown() {
  section "cooldown: pypi_proxy and pypi_group"
  cooldown_start pypi_proxy || return 0
  pypi_find_fresh "$COOLDOWN_WINDOW" || return 0
  # Control: the upstream does offer the fresh version.
  local up
  up=$(upstream "https://pypi.org/simple/$FRESH_PKG/" -H 'Accept: application/vnd.pypi.simple.v1+json' --compressed)
  if printf '%s' "$up" | grep -qF "$(printf '%s\n' "$FRESH_FILES" | head -1 | cut -d'|' -f1)"; then
    pass "control: pypi.org offers $FRESH_PKG $FRESH_VER"
  else
    fail "control: pypi.org simple page does not list $FRESH_PKG $FRESH_VER"
  fi
  cooldown_check "pypi_proxy" "$PROXY_SIMPLE" "$PANTERA_URL/pypi_proxy"
  cooldown_check "pypi_group" "$GROUP_SIMPLE" "$PANTERA_URL/pypi_group"
}

# ---------------------------------------------------------------
# Cooldown of a file asked for before its project page
#
# A lock or requirements file holds the file URLs, so pip and uv can ask
# for a file without reading the project page. A proxy that has no page of
# the project dates the version from the page it fetches first and refuses
# a fresh one. Checked on new proxies made from repo/pypi_proxy.yaml, which
# the run deletes at the end. The proxy serves a file at
# /<repo>/packages/<path below files.pythonhosted.org/packages/>, the link
# its project pages carry (ProxySlice.rewriteJsonLinks).
# ---------------------------------------------------------------

# direct_req <file> <project> <file URL> <sha256>: a requirements file that
# pins the file by URL and hash; the URL carries the credentials (never printed).
direct_req() {
  printf '%s @ %s --hash=sha256:%s\n' "$2" "$(index_url "$3")" "$4" > "$1"
}

section_firstfetch() {
  section "cooldown: a file asked for before its project page (temporary proxies)"
  local ffcurl="" ffpip="" code base req
  # curl: nothing stored on the proxy, the files are the first requests.
  temp_proxy_repo pypi_proxy ffcurl || return 0
  cooldown_start "$ffcurl" || return 0
  if [ -z "${FRESH_PKG:-}" ]; then pypi_find_fresh "$COOLDOWN_WINDOW" || return 0; fi
  if [ -z "$FRESH_WHEEL_PATH" ] || [ -z "$OLD_PATH" ] || [ -z "$OLD_SHA256" ]; then
    fail "pypi.org gave no file path or sha256 for $FRESH_PKG $FRESH_VER / $OLD_VER"; return 0
  fi
  base="$PANTERA_URL/$ffcurl/packages"
  expect_cooldown_block "$ffcurl: file $FRESH_WHEEL asked for first" "$base/$FRESH_WHEEL_PATH"
  expect_cooldown_block "$ffcurl: same file asked for again (nothing was stored)" "$base/$FRESH_WHEEL_PATH"
  code=$(fetch "$base/$OLD_PATH" "$SCRATCH/ff-old-file")
  if [ "$code" != "200" ]; then
    fail "$ffcurl: old file $OLD_FILE asked for first: expected 200, got $code"
  elif [ "$(shasum -a 256 "$SCRATCH/ff-old-file" | awk '{print $1}')" = "$OLD_SHA256" ]; then
    pass "$ffcurl: old file $OLD_FILE asked for first (200, sha256 as upstream)"
  else
    fail "$ffcurl: old file $OLD_FILE: the bytes do not match the upstream sha256"
  fi

  # pip: the real client is the first to ask this proxy for the files.
  temp_proxy_repo pypi_proxy ffpip || return 0
  base="$PANTERA_URL/$ffpip/packages"
  req="$SCRATCH/ff-fresh.txt"
  direct_req "$req" "$FRESH_PKG" "$base/$FRESH_WHEEL_PATH" "$FRESH_WHEEL_SHA256"
  if pip_in "$PANTERA_URL/$ffpip/simple/" install --no-index --no-deps --require-hashes --no-cache-dir \
       --target "$SCRATCH/ff-target-fresh" -r "$req"; then
    fail "$ffpip: pip installed fresh $FRESH_WHEEL by its URL"
  elif grep -q '403' "$SCRATCH/pip.log"; then
    pass "$ffpip: pip install of fresh $FRESH_WHEEL by its URL fails with 403"
  else
    fail "$ffpip: pip install of fresh $FRESH_WHEEL failed without a 403: $(pip_tail)"
  fi
  expect_cooldown_block "$ffpip: file $FRESH_WHEEL after pip (nothing was stored)" "$base/$FRESH_WHEEL_PATH"
  req="$SCRATCH/ff-old.txt"
  direct_req "$req" "$FRESH_PKG" "$base/$OLD_PATH" "$OLD_SHA256"
  if pip_in "$PANTERA_URL/$ffpip/simple/" install --no-index --no-deps --require-hashes --no-cache-dir \
       --target "$SCRATCH/ff-target-old" -r "$req" \
     && ls -d "$SCRATCH/ff-target-old/"*"-$OLD_VER.dist-info" >/dev/null 2>&1; then
    pass "$ffpip: pip installs old $OLD_FILE by its URL (hash checked)"
  else
    fail "$ffpip: pip install of old $OLD_FILE by its URL: $(pip_tail)"
  fi
}

if bootstrap_venv; then
  case "$SECTION" in
    --hosted) section_hosted ;;
    --cooldown) section_cooldown; section_firstfetch ;;
    --firstfetch) section_firstfetch ;;
    *) section_hosted; section_cooldown; section_firstfetch ;;
  esac
fi
summary "python"
