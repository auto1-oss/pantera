# shellcheck shell=bash
# =================================================================
# Shared helpers of the client test scripts under artifacts/.
#
# Source it from a test script:
#   . "$(cd "$(dirname "$0")" && pwd)/../lib/common.sh"
#
# Environment (all optional):
#   PANTERA_URL      where clients talk to Pantera   (default http://localhost:8081)
#   PANTERA_BACKEND  Pantera's own port, no nginx     (default http://localhost:8088)
#   PANTERA_API      management API                   (default http://localhost:8086)
#   PANTERA_PREFIX   global prefix of the local stack (default test_prefix)
#   PANTERA_CREDS    user:password; default: the `pantera` user of
#                    ../security/users/pantera.yaml (local stack fixture)
#
# Works with the bash 3.2 that macOS ships: no associative arrays.
# =================================================================

ARTIFACTS_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
COMPOSE_PANTERA_DIR="$(cd "$ARTIFACTS_DIR/.." && pwd)"
REPO_DIR="$COMPOSE_PANTERA_DIR/repo"

PANTERA_URL="${PANTERA_URL:-http://localhost:8081}"
PANTERA_BACKEND="${PANTERA_BACKEND:-http://localhost:8088}"
PANTERA_API="${PANTERA_API:-http://localhost:8086}"
PANTERA_PREFIX="${PANTERA_PREFIX:-test_prefix}"

# ---------------------------------------------------------------
# Credentials
# ---------------------------------------------------------------
if [ -z "${PANTERA_CREDS:-}" ]; then
  _fixture="$COMPOSE_PANTERA_DIR/security/users/pantera.yaml"
  if [ -f "$_fixture" ]; then
    _pass=$(awk -F': *' '/^pass:/{v=$2; sub(/[ \t]*#.*/,"",v); gsub(/"/,"",v); print v; exit}' "$_fixture")
    PANTERA_CREDS="pantera:${_pass}"
    unset _pass
  fi
  unset _fixture
fi
if [ -z "${PANTERA_CREDS:-}" ]; then
  echo "Set PANTERA_CREDS=user:password" >&2
  exit 2
fi
PANTERA_USER="${PANTERA_CREDS%%:*}"
PANTERA_PASS="${PANTERA_CREDS#*:}"
export PANTERA_URL PANTERA_BACKEND PANTERA_API PANTERA_PREFIX PANTERA_CREDS

# ---------------------------------------------------------------
# Results
# ---------------------------------------------------------------
PASSES=0
FAILURES=0
SKIPS=0

pass() { printf '  \033[32mPASS\033[0m %s\n' "$1"; PASSES=$((PASSES + 1)); }
fail() { printf '  \033[31mFAIL\033[0m %s\n' "$1"; FAILURES=$((FAILURES + 1)); }
skip() { printf '  \033[33mSKIP\033[0m %s\n' "$1"; SKIPS=$((SKIPS + 1)); }
info() { printf '       %s\n' "$1"; }
section() { printf '\n\033[1m== %s\033[0m\n' "$1"; }

# summary <name>: prints the totals and exits 1 when anything failed.
summary() {
  printf '\n%s: %d passed, %d failed, %d skipped\n' "${1:-result}" "$PASSES" "$FAILURES" "$SKIPS"
  if [ "$FAILURES" -gt 0 ]; then exit 1; fi
  exit 0
}

# need_cmd <cmd>...: true when every command is installed; otherwise one SKIP.
need_cmd() {
  local c missing=""
  for c in "$@"; do
    command -v "$c" >/dev/null 2>&1 || missing="$missing $c"
  done
  if [ -n "$missing" ]; then
    skip "not installed:$missing"
    return 1
  fi
  return 0
}

# Scratch directory, removed on exit. Scripts that need their own EXIT
# trap call cleanup_scratch from it.
SCRATCH="$(mktemp -d "${TMPDIR:-/tmp}/pantera-ct.XXXXXX")"
cleanup_scratch() { rm -rf "$SCRATCH"; }
trap cleanup_scratch EXIT

# ---------------------------------------------------------------
# HTTP
# ---------------------------------------------------------------

# http_status <method> <url> [curl args...]: the status code, 000 when the
# request failed. Sends the test credentials.
http_status() {
  local method=$1 url=$2
  shift 2
  curl -s -o /dev/null -w '%{http_code}' --max-time 60 -u "$PANTERA_CREDS" \
    -X "$method" "$@" "$url" 2>/dev/null || echo "000"
}

# expect_status <label> <want> <method> <url> [curl args...]
expect_status() {
  local label=$1 want=$2 method=$3 url=$4 got
  shift 4
  got=$(http_status "$method" "$url" "$@")
  if [ "$got" = "$want" ]; then pass "$label ($got)"; else fail "$label: expected $want, got $got"; fi
}

# fetch <url> <file> [curl args...]: downloads with the test credentials;
# prints the status code.
fetch() {
  local url=$1 out=$2
  shift 2
  curl -s -o "$out" -w '%{http_code}' --max-time 120 -u "$PANTERA_CREDS" "$@" "$url" 2>/dev/null || echo "000"
}

# upstream <url> [curl args...]: GET from an upstream registry, no Pantera
# credentials; the body on stdout, nothing when it failed.
upstream() {
  local url=$1
  shift
  curl -sfL --max-time 60 "$@" "$url" 2>/dev/null || true
}

# ---------------------------------------------------------------
# Management API
# ---------------------------------------------------------------
_API_TOKEN=""

# api_login: signs in to the management API once; call it at the top level of
# a script (not inside $(...)) so the token is kept for the later calls.
api_login() {
  if [ -z "$_API_TOKEN" ]; then
    _API_TOKEN=$(jq -n --arg n "$PANTERA_USER" --arg p "$PANTERA_PASS" '{name:$n, pass:$p}' \
      | curl -s --max-time 30 -X POST -H 'Content-Type: application/json' \
          --data-binary @- "$PANTERA_API/api/v1/auth/token" \
      | jq -r '.token // empty' 2>/dev/null || true)
    if [ -z "$_API_TOKEN" ]; then
      echo "Cannot sign in to $PANTERA_API as $PANTERA_USER" >&2
      return 1
    fi
  fi
  return 0
}

# api <method> <path> [curl args...]: the response body.
api() {
  local method=$1 path=$2
  shift 2
  api_login || return 1
  curl -s --max-time 60 -X "$method" -H "Authorization: Bearer $_API_TOKEN" "$@" "$PANTERA_API$path"
}

# api_status <method> <path> [curl args...]: the status code.
api_status() {
  local method=$1 path=$2
  shift 2
  api_login || { echo "000"; return 0; }
  curl -s -o /dev/null -w '%{http_code}' --max-time 60 -X "$method" \
    -H "Authorization: Bearer $_API_TOKEN" "$@" "$PANTERA_API$path" 2>/dev/null || echo "000"
}

# yaml_to_json <file>
yaml_to_json() {
  if python3 -c 'import yaml' >/dev/null 2>&1; then
    python3 -c 'import json,sys,yaml; print(json.dumps(yaml.safe_load(open(sys.argv[1]))))' "$1"
  elif command -v ruby >/dev/null 2>&1; then
    ruby -ryaml -rjson -e 'puts JSON.generate(YAML.safe_load(File.read(ARGV[0])))' "$1"
  else
    echo "yaml_to_json needs python3 with PyYAML, or ruby" >&2
    return 1
  fi
}

# ensure_repo <name>...: creates every named repository that the server does
# not have, from ../repo/<name>.yaml, members of a group first. A repository
# that exists is left exactly as it is.
ensure_repo() {
  local name file json code member
  for name in "$@"; do
    code=$(api_status GET "/api/v1/repositories/$name")
    if [ "$code" = "200" ]; then continue; fi
    file="$REPO_DIR/$name.yaml"
    if [ ! -f "$file" ]; then
      fail "repository $name is missing and there is no $file to create it from"
      return 1
    fi
    json=$(yaml_to_json "$file") || return 1
    for member in $(printf '%s' "$json" | jq -r '.repo.members[]? // empty'); do
      ensure_repo "$member" || return 1
    done
    code=$(printf '%s' "$json" | api_status PUT "/api/v1/repositories/$name" \
      -H 'Content-Type: application/json' --data-binary @-)
    case "$code" in
      200|201) info "created repository $name from repo/$name.yaml" ;;
      *) fail "creating repository $name: API answered $code"; return 1 ;;
    esac
  done
  return 0
}

# ---------------------------------------------------------------
# Time
# ---------------------------------------------------------------

now_epoch() { date +%s; }

# iso_epoch <ISO-8601 time>: seconds since the epoch, empty when unreadable.
# Takes 2026-12-20T10:11:12Z, ...12.345678Z, ...+00:00, and RFC 1123 dates
# (HTTP Last-Modified).
iso_epoch() {
  python3 -I -c '
import sys, datetime, email.utils
s = sys.argv[1].strip()
try:
    if s[:1].isdigit():
        s = s.replace("Z", "+00:00")
        if "." in s:
            head, rest = s.split(".", 1)
            frac = ""
            while rest and rest[0].isdigit():
                frac, rest = frac + rest[0], rest[1:]
            s = head + "." + (frac + "000000")[:6] + rest
        t = datetime.datetime.fromisoformat(s)
        if t.tzinfo is None:
            t = t.replace(tzinfo=datetime.timezone.utc)
    else:
        t = email.utils.parsedate_to_datetime(s)
    print(int(t.timestamp()))
except Exception:
    pass
' "$1"
}

# duration_secs <7d | 12h | 30m | P7D | PT12H | P1DT2H>: seconds, empty when unreadable.
duration_secs() {
  python3 -I -c '
import re, sys
s = sys.argv[1].strip()
m = re.fullmatch(r"(\d+)\s*([smhdw])", s, re.I)
if m:
    print(int(m.group(1)) * {"s":1,"m":60,"h":3600,"d":86400,"w":604800}[m.group(2).lower()])
    sys.exit()
m = re.fullmatch(r"P(?:(\d+)W)?(?:(\d+)D)?(?:T(?:(\d+)H)?(?:(\d+)M)?(?:(\d+)S)?)?", s, re.I)
if m and any(m.groups()):
    w, d, h, mi, se = (int(x or 0) for x in m.groups())
    print(w*604800 + d*86400 + h*3600 + mi*60 + se)
' "$1"
}

# human_age <seconds>
human_age() {
  local s=$1
  if [ "$s" -ge 86400 ]; then echo "$((s / 86400))d$(((s % 86400) / 3600))h"
  elif [ "$s" -ge 3600 ]; then echo "$((s / 3600))h$(((s % 3600) / 60))m"
  else echo "$((s / 60))m"; fi
}

# ---------------------------------------------------------------
# Cooldown
# ---------------------------------------------------------------

# Margin kept from both edges of the window, so a version does not age out
# between the check and the request.
COOLDOWN_MARGIN_SECS="${COOLDOWN_MARGIN_SECS:-3600}"

# cooldown_window_secs <repo>: the window that applies to the repository, in
# seconds; 0 when cooldown is off for it. A repository's own cooldown block
# wins over the settings of its type, which win over the global settings.
cooldown_window_secs() {
  local repo=$1 cfg own type cfgjson
  cfg=$(api GET "/api/v1/repositories/$repo") || { echo 0; return 0; }
  own=$(printf '%s' "$cfg" | jq -r '.repo.cooldown.duration // empty' 2>/dev/null)
  if [ -n "$own" ]; then duration_secs "$own"; return 0; fi
  type=$(printf '%s' "$cfg" | jq -r '.repo.type // empty' 2>/dev/null)
  cfgjson=$(api GET /api/v1/cooldown/config) || { echo 0; return 0; }
  printf '%s' "$cfgjson" | jq -r --arg t "$type" '
    (.repo_types[$t] // null) as $rt
    | if $rt != null and ($rt.enabled == true) then ($rt.minimum_allowed_age // .minimum_allowed_age)
      elif $rt != null and ($rt.enabled == false) then "0s"
      elif .enabled == true then .minimum_allowed_age
      else "0s" end' | while read -r d; do duration_secs "$d"; done
}

# fresh_in_window <published ISO time> <window secs>: true when the version is
# younger than the window, with COOLDOWN_MARGIN_SECS to spare.
fresh_in_window() {
  local t age
  t=$(iso_epoch "$1")
  [ -n "$t" ] || return 1
  age=$(($(now_epoch) - t))
  [ "$age" -ge 0 ] && [ "$age" -lt $(($2 - COOLDOWN_MARGIN_SECS)) ]
}

# old_enough <published ISO time> <window secs>: true when the version is
# older than the window, with COOLDOWN_MARGIN_SECS to spare.
old_enough() {
  local t age
  t=$(iso_epoch "$1")
  [ -n "$t" ] || return 1
  age=$(($(now_epoch) - t))
  [ "$age" -gt $(($2 + COOLDOWN_MARGIN_SECS)) ]
}

# age_of <published ISO time>: "3d4h" style.
age_of() {
  local t
  t=$(iso_epoch "$1")
  [ -n "$t" ] || { echo "?"; return 0; }
  human_age $(($(now_epoch) - t))
}

# cooldown_start <repo>: prints the window and sets COOLDOWN_WINDOW (seconds).
# False, with one SKIP, when cooldown is off for the repository.
cooldown_start() {
  COOLDOWN_WINDOW=$(cooldown_window_secs "$1")
  COOLDOWN_WINDOW=${COOLDOWN_WINDOW:-0}
  if [ "$COOLDOWN_WINDOW" -le 0 ]; then
    skip "cooldown is off for $1 on this server: no block to check"
    return 1
  fi
  info "cooldown window of $1: $(human_age "$COOLDOWN_WINDOW")"
  return 0
}

# expect_cooldown_block <label> <url> [curl args...]: 403 with
# X-Pantera-Cooldown: blocked.
expect_cooldown_block() {
  local label=$1 url=$2 hdr code marker
  shift 2
  hdr="$SCRATCH/cooldown-headers.$$"
  code=$(curl -s -o /dev/null -D "$hdr" -w '%{http_code}' --max-time 60 \
    -u "$PANTERA_CREDS" "$@" "$url" 2>/dev/null || echo "000")
  marker=$(awk 'tolower($1)=="x-pantera-cooldown:"{gsub(/\r/,"",$2); print tolower($2)}' "$hdr" 2>/dev/null | tail -1)
  rm -f "$hdr"
  if [ "$code" = "403" ] && [ "$marker" = "blocked" ]; then
    pass "$label (403, X-Pantera-Cooldown: blocked)"
  else
    fail "$label: expected 403 with X-Pantera-Cooldown: blocked, got $code${marker:+ ($marker)}"
  fi
}

# expect_absent <label> <text> <needle>: the needle is not in the text.
expect_absent() {
  if printf '%s' "$2" | grep -qF -- "$3"; then fail "$1: '$3' is listed"; else pass "$1"; fi
}

# expect_present <label> <text> <needle>: the needle is in the text.
expect_present() {
  if printf '%s' "$2" | grep -qF -- "$3"; then pass "$1"; else fail "$1: '$3' is not listed"; fi
}

# mask: copies stdin to stdout with the test password, plain and URL-encoded,
# replaced by ***. Pipe client output through it before printing it.
mask() {
  python3 -I -c '
import os, sys, urllib.parse
p = os.environ.get("PANTERA_CREDS", "").partition(":")[2]
s = sys.stdin.read()
if p:
    for v in {p, urllib.parse.quote(p, safe=""), urllib.parse.quote_plus(p)}:
        s = s.replace(v, "***")
sys.stdout.write(s)
'
}
