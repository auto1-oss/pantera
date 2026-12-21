#!/usr/bin/env bash
# =================================================================
# npm / yarn / pnpm / corepack conformance harness.
#
# Guards the status codes of the npm endpoints (registry root, ping, search,
# keys, audit, packuments, dist-tags, declined endpoints) and what the real
# clients do against the running local stack, so that a status that changes
# shape fails here rather than being discovered months later. The cooldown
# section checks that a version published upstream inside the cooldown
# window is hidden from, and refused by, npm_proxy and npm_group, and that
# a proxy refuses its tarball when asked for it before the packument (as
# `npm ci` does), on temporary proxies the script creates and deletes.
#
# Prerequisites: the local Pantera stack (nginx on :8081, Pantera on :8088,
# with npm, npm_proxy, npm_group), npm; yarn, pnpm and corepack for their
# sections; curl, jq, python3; internet access to registry.npmjs.org for the
# cooldown section. npm runs with a temp user config and cache.
#
# Usage:
#   ./test.sh                 # everything
#   ./test.sh --endpoints     # endpoint matrix only
#   ./test.sh --clients       # npm / yarn / pnpm installs only
#   ./test.sh --corepack      # corepack only
#   ./test.sh --rev           # packument revision lifecycle only
#   ./test.sh --unpublish     # single-version unpublish via the npm CLI only
#   ./test.sh --cooldown      # cooldown only: a fresh upstream version is hidden and blocked
#   ./test.sh --firstfetch    # cooldown of a tarball asked for before its packument only
# =================================================================
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
cd "$SCRIPT_DIR"

. "$SCRIPT_DIR/../lib/common.sh"
api_login

# Backend directly, bypassing the nginx artifact cache.
HOST="${PANTERA_HOST:-$PANTERA_BACKEND}"
# Clients need port 8081 for correct tarball URLs (in client_base_host_allowlist)
CLIENT_HOST="${PANTERA_CLIENT_HOST:-$PANTERA_URL}"
CREDS="$PANTERA_CREDS"
LOCAL="$HOST/test_prefix/api/npm"
PROXY="$HOST/npm_proxy"
GROUP="$HOST/npm_group"
CLIENT_GROUP="$CLIENT_HOST/npm_group"
PKG='@ayd/npm-proxy-test'
PKG_ENC='@ayd%2fnpm-proxy-test'
UPSTREAM_PKG='lodash'

# Encode credentials as base64 for .npmrc
base64_creds() {
  printf '%s' "$1" | base64
}

# expect_code <label> <method> <url> <expected-code> [json-body]
expect_code() {
  local label=$1 method=$2 url=$3 want=$4 body=${5:-} got
  if [ -n "$body" ]; then
    got=$(curl -s -o /dev/null -w '%{http_code}' --max-time 30 \
          -u "$CREDS" -X "$method" -H 'Content-Type: application/json' \
          -d "$body" "$url" 2>/dev/null || echo "000")
  else
    got=$(curl -s -o /dev/null -w '%{http_code}' --max-time 30 \
          -u "$CREDS" -X "$method" "$url" 2>/dev/null || echo "000")
  fi
  if [ "$got" = "$want" ]; then pass "$label ($got)"; else
    fail "$label: expected $want, got $got"
  fi
}

# expect_declined <label> <url> — 404, a reason header, and never a 5xx
expect_declined() {
  local label=$1 url=$2 hdrs code reason
  hdrs=$(curl -s -D - -o /dev/null --max-time 30 -u "$CREDS" "$url" 2>/dev/null || true)
  code=$(printf '%s' "$hdrs" | awk 'NR==1{print $2}')
  reason=$(printf '%s' "$hdrs" | tr -d '\r' \
           | awk -F': ' 'tolower($1)=="x-pantera-reason"{print $2}')
  if [ "${code:-000}" -ge 500 ] 2>/dev/null; then
    fail "$label: status $code is >= 500, npm clients will retry it for ~70s"
  elif [ "$code" != "404" ]; then
    fail "$label: expected 404, got ${code:-none}"
  elif [ "$reason" != "not_implemented" ]; then
    fail "$label: missing X-Pantera-Reason: not_implemented (got '${reason:-none}')"
  else
    pass "$label (404 + reason)"
  fi
}

# ensure_local_pkg: publishes this folder's package ($PKG) to the hosted npm
# repository when it is not there yet; the checks below read it.
ensure_local_pkg() {
  command -v npm >/dev/null 2>&1 || return 0
  [ "$(http_status GET "$LOCAL/$PKG")" = "200" ] && return 0
  local dir="$SCRATCH/seed"
  mkdir -p "$dir"
  cp "$SCRIPT_DIR/package.json" "$dir/package.json"
  {
    printf 'registry=%s/test_prefix/api/npm/\n' "$CLIENT_HOST"
    printf 'cache=%s/.cache\n' "$dir"
    printf '//%s/test_prefix/api/npm/:_auth=%s\n' "${CLIENT_HOST#*://}" "$(base64_creds "$CREDS")"
  } > "$dir/.npmrc"
  if ( cd "$dir" && NPM_CONFIG_USERCONFIG="$dir/.npmrc" npm publish --registry "$CLIENT_HOST/test_prefix/api/npm/" --access public --silent >/dev/null 2>&1 ); then
    info "published $PKG to the hosted npm repository (it was missing)"
  else
    info "could not publish $PKG; the checks on it will fail"
  fi
}

section_endpoints() {
  echo "--- 1. Endpoint matrix ---"
  ensure_local_pkg
  for base in "$LOCAL" "$PROXY" "$GROUP"; do
    expect_code "registry root      $base" GET "$base/" 200
    expect_code "ping               $base" GET "$base/-/ping" 200
    expect_code "search             $base" GET "$base/-/v1/search?text=lodash" 200
    expect_code "keys               $base" GET "$base/-/npm/v1/keys" 200
    expect_code "audit bulk         $base" POST \
      "$base/-/npm/v1/security/advisories/bulk" 200 '{"lodash":["4.17.21"]}'
  done

  # Package resolution: each mode against a package it owns.
  expect_code "local packument"  GET "$LOCAL/$PKG" 200
  expect_code "proxy packument"  GET "$PROXY/$UPSTREAM_PKG" 200
  expect_code "group packument"  GET "$GROUP/$UPSTREAM_PKG" 200
  expect_code "group local pkg"  GET "$GROUP/$PKG" 200
  expect_code "local dist-tags"  GET "$LOCAL/-/package/$PKG_ENC/dist-tags" 200
  expect_code "group dist-tags"  GET "$GROUP/-/package/$PKG_ENC/dist-tags" 200

  # Abbreviated (corgi) packument must be honoured in every mode.
  for base in "$LOCAL/$PKG" "$PROXY/$UPSTREAM_PKG" "$GROUP/$UPSTREAM_PKG"; do
    code=$(curl -s -o /dev/null -w '%{http_code}' --max-time 30 -u "$CREDS" \
           -H 'Accept: application/vnd.npm.install-v1+json' "$base" 2>/dev/null)
    if [ "$code" = "200" ]; then pass "corgi packument $base"; else
      fail "corgi packument $base: expected 200, got $code"
    fi
  done

  # Identity is answered from the caller's own credentials in every mode
  # (no member walk, no upstream call).
  for base in "$LOCAL" "$PROXY" "$GROUP"; do
    expect_code "whoami             $base" GET "$base/-/whoami" 200
    expect_code "profile get        $base" GET "$base/-/npm/v1/user" 200
  done

  # Declined endpoints: fast, explicit, never 5xx.
  for base in "$LOCAL" "$PROXY" "$GROUP"; do
    expect_declined "tokens  $base" "$base/-/npm/v1/tokens"
    expect_declined "hooks   $base" "$base/-/npm/v1/hooks"
    expect_declined "team    $base" "$base/-/team/x/y/user"
  done
}

section_rev() {
  echo "--- 2. Packument revision lifecycle ---"
  local rev
  ensure_local_pkg
  rev=$(curl -s --max-time 30 -u "$CREDS" "$LOCAL/$PKG" \
        | python3 -c 'import json,sys
try: print(json.load(sys.stdin).get("_rev",""))
except Exception: print("")')
  if [ -z "$rev" ]; then
    fail "packument carries no _rev; unpublish cannot be validated"
    return
  fi
  pass "packument carries _rev ($rev)"
  expect_code "unpublish with literal 'undefined' is refused" DELETE \
    "$LOCAL/$PKG/-rev/undefined" 428
  expect_code "unpublish with a stale revision is refused" DELETE \
    "$LOCAL/$PKG/-rev/9-0000000000000000000000000000000" 409
  expect_code "package survived both refusals" GET "$LOCAL/$PKG" 200
}

section_unpublish() {
  echo "--- 2b. Single-version unpublish: PUT packument, then DELETE tarball ---"
  command -v npm >/dev/null 2>&1 || { fail "npm not installed"; return; }
  local reg="$CLIENT_HOST/test_prefix/api/npm/"
  local creds_b64
  creds_b64=$(base64_creds "$CREDS")
  local probe='@ayd/unpublish-probe'
  local dir="$SCRATCH/unpublish"
  mkdir -p "$dir"
  {
    printf 'registry=%s\n' "$reg"
    printf 'cache=%s/.cache\n' "$dir"
    printf '//localhost:8081/test_prefix/api/npm/:_auth=%s\n' "$creds_b64"
  } > "$dir/.npmrc"
  # Also use that file as the *user* config: npm resolves credentials by the
  # longest matching nerf-dart key across every config level, so a stale
  # //localhost:8081/...:_authToken in ~/.npmrc would silently replace these
  # credentials on whichever request happens to match it best.
  local npm_env="NPM_CONFIG_USERCONFIG=$dir/.npmrc"
  # A leftover from an aborted run would make the publishes below collide.
  local rev
  rev=$(curl -s --max-time 30 -u "$CREDS" "$LOCAL/$probe" 2>/dev/null \
        | python3 -c 'import json,sys
try: print(json.load(sys.stdin).get("_rev",""))
except Exception: print("")')
  if [ -n "$rev" ]; then
    curl -s -o /dev/null --max-time 30 -u "$CREDS" -X DELETE "$LOCAL/$probe/-rev/$rev"
  fi
  for v in 1.0.0 2.0.0; do
    printf '{"name":"%s","version":"%s","description":"unpublish probe"}\n' \
      "$probe" "$v" > "$dir/package.json"
    if ( cd "$dir" && env "$npm_env" npm publish --access public --silent >/dev/null 2>&1 ); then
      pass "publish $probe@$v"
    else
      fail "publish $probe@$v"
      return
    fi
  done
  # The CLI reads the packument, PUTs it minus the version, re-reads it for
  # the new revision, then DELETEs the version's tarball with that revision.
  # Before 2.2.9 the last leg was answered 409 (the tarball path was taken
  # for a package name), so the CLI reported failure after the version had
  # already been removed and the tarball blob stayed behind.
  if ( cd "$dir" && env "$npm_env" npm unpublish "$probe@1.0.0" --silent >/dev/null 2>&1 ); then
    pass "npm unpublish $probe@1.0.0 exits 0"
  else
    fail "npm unpublish $probe@1.0.0"
  fi
  local has
  has=$(curl -s --max-time 30 -u "$CREDS" "$LOCAL/$probe" \
        | python3 -c 'import json,sys; print("1.0.0" in json.load(sys.stdin).get("versions",{}))')
  if [ "$has" = "False" ]; then pass "1.0.0 is gone from the packument"; else
    fail "1.0.0 is still in the packument"
  fi
  expect_code "1.0.0 tarball removed"  GET "$LOCAL/$probe/-/$probe-1.0.0.tgz" 404
  expect_code "2.0.0 tarball survives" GET "$LOCAL/$probe/-/$probe-2.0.0.tgz" 200
  if ( cd "$dir" && env "$npm_env" npm unpublish "$probe" --force --silent >/dev/null 2>&1 ); then
    pass "npm unpublish $probe --force (cleanup)"
  else
    fail "npm unpublish $probe --force (cleanup)"
  fi
  expect_code "probe package fully removed" GET "$LOCAL/$probe" 404
}

section_clients() {
  echo "--- 3. Clients: npm / yarn 1.x / pnpm ---"
  local reg="$CLIENT_GROUP/"
  local creds_b64=$(base64_creds "$CREDS")
  for client in npm yarn pnpm; do
    command -v "$client" >/dev/null 2>&1 || { fail "$client not installed"; continue; }
    local dir="$SCRATCH/$client"
    mkdir -p "$dir"
    printf '{"name":"h-%s","version":"1.0.0","dependencies":{"is-positive":"3.1.0"}}\n' \
      "$client" > "$dir/package.json"

    # npm and yarn both require credentials scoped to the full registry
    # path, not just the host. npm's fetch layer does walk the request
    # path upward looking for credentials, but its config layer
    # (getCredentialsByURI), which actually builds the request's auth,
    # does an exact match against the registry URI with no walk-up, so
    # host-root-scoped credentials are silently never applied. yarn 1.x
    # has the same full-path requirement, plus always-auth=true (npm
    # does not need always-auth; it is deprecated/removed in npm 7+).
    # pnpm gets the same full-path scoping here for consistency: a
    # host-root pass in this harness could just as easily mean a warm
    # local store as a correct config.
    # Each client gets its own .npmrc to avoid cross-client compatibility issues.
    if [ "$client" = "yarn" ]; then
      {
        printf 'registry=%s\n' "$reg"
        printf 'cache-folder=%s/.yarn-cache\n' "$dir"
        printf '//localhost:8081/npm_group/:_auth=%s\n' "$creds_b64"
        printf 'always-auth=true\n'
      } > "$dir/.npmrc"
    elif [ "$client" = "pnpm" ]; then
      {
        printf 'registry=%s\n' "$reg"
        printf 'cache=%s/.cache\n' "$dir"
        printf '//localhost:8081/npm_group/:_auth=%s\n' "$creds_b64"
        printf 'store-dir=%s/.pnpm-store\n' "$dir"
      } > "$dir/.npmrc"
    else
      # npm
      {
        printf 'registry=%s\n' "$reg"
        printf 'cache=%s/.cache\n' "$dir"
        printf '//localhost:8081/npm_group/:_auth=%s\n' "$creds_b64"
      } > "$dir/.npmrc"
    fi

    if ( cd "$dir" && "$client" install --silent >/dev/null 2>&1 ); then
      pass "$client install"
    else
      fail "$client install"
      continue
    fi
    # The failure mode a plain exit code cannot see: a lockfile whose
    # resolved URL points upstream, silently bypassing the registry.
    if [ -f "$dir/package-lock.json" ] \
       && grep -q '"resolved": "http' "$dir/package-lock.json" \
       && ! grep -q '"resolved": "'"$CLIENT_HOST" "$dir/package-lock.json"; then
      fail "$client resolved a tarball from a host other than Pantera"
    else
      pass "$client resolved through Pantera"
    fi
  done
  expect_code "npm search via group" GET "$GROUP/-/v1/search?text=is-positive" 200
}

section_corepack() {
  echo "--- 4. corepack ---"
  command -v corepack >/dev/null 2>&1 || { fail "corepack not installed"; return; }
  local dir="$SCRATCH/corepack"
  mkdir -p "$dir"
  # Integrity verification stays ENABLED. corepack checks package-manager
  # tarball signatures against npm's bundled keys; signatures cover
  # <package>@<version>:<integrity>, so Pantera's dist.tarball rewrite must
  # leave dist.signatures and dist.integrity untouched. Setting
  # COREPACK_INTEGRITY_KEYS=0 here would delete the only assertion that matters.
  #
  # corepack does not read .npmrc credentials at all -- unlike the npm/yarn/
  # pnpm blocks above, it authenticates only via its own COREPACK_NPM_TOKEN or
  # COREPACK_NPM_USERNAME/COREPACK_NPM_PASSWORD env vars. Do not "simplify"
  # this to an .npmrc _auth entry to match those blocks: it silently no-ops.
  # COREPACK_HOME is pointed at a fresh scratch dir so this stays a real,
  # cold fetch through Pantera rather than a hit on corepack's shared cache.
  local npmrc="$dir/.npmrc"
  printf 'registry=%s\n' "$CLIENT_GROUP/" > "$npmrc"
  local corepack_username="${CREDS%%:*}"
  local corepack_password="${CREDS#*:}"
  if ( cd "$dir" && COREPACK_NPM_REGISTRY="$CLIENT_GROUP/" \
        COREPACK_NPM_USERNAME="$corepack_username" \
        COREPACK_NPM_PASSWORD="$corepack_password" \
        COREPACK_HOME="$dir/.corepack-home" \
        corepack prepare pnpm@11.17.0 --activate >/dev/null 2>&1 ); then
    pass "corepack prepare through Pantera with integrity verification enabled"
  else
    fail "corepack prepare failed — check dist.signatures survived the packument rewrite"
  fi
}

# ---------------------------------------------------------------
# Cooldown
#
# Date source: Pantera judges an npm version by the packument's `time` map
# (NpmMetadataParser.releaseDates, the upstream publish time of each version).
# This section reads the same map from registry.npmjs.org and takes the newest
# version published inside the window, so it is fresh whenever it runs.
# ---------------------------------------------------------------
NPM_COOLDOWN_CANDIDATES="${NPM_COOLDOWN_CANDIDATES:-typescript @aws-sdk/client-s3 @aws-sdk/client-sts @aws-sdk/client-dynamodb @types/aws-lambda}"
# A fresh version must be older than this, so the proxy's cached packument
# (kept 10 minutes) knows it and its absence is the cooldown filter's doing.
NPM_FRESH_MIN_AGE_SECS="${NPM_FRESH_MIN_AGE_SECS:-1200}"

# npm_find_fresh <window secs>: sets CD_PKG CD_FRESH CD_FRESH_ISO CD_FRESH_TGZ
# (path of the tarball) CD_OLD CD_OLD_TGZ; false with one SKIP when no
# candidate has a version inside the window.
npm_find_fresh() {
  local window=$1 pkg enc json out notes=""
  CD_PKG="" CD_FRESH="" CD_FRESH_ISO="" CD_FRESH_TGZ="" CD_FRESH_ALL="" CD_OLD="" CD_OLD_TGZ="" CD_OLD_DEPS=0
  for pkg in $NPM_COOLDOWN_CANDIDATES; do
    enc=$(printf '%s' "$pkg" | sed 's#/#%2f#')
    json="$SCRATCH/upstream-$(printf '%s' "$pkg" | tr '/@' '__').json"
    upstream "https://registry.npmjs.org/$enc" --compressed > "$json"
    if [ ! -s "$json" ]; then notes="$notes $pkg(no answer)"; continue; fi
    out=$(python3 -I - "$json" "$(now_epoch)" "$window" "$COOLDOWN_MARGIN_SECS" "$NPM_FRESH_MIN_AGE_SECS" <<'PY'
import datetime, json, sys
path, now, window, margin, minage = sys.argv[1], *map(int, sys.argv[2:6])
d = json.load(open(path))
def ts(s):
    return int(datetime.datetime.fromisoformat(s.replace("Z", "+00:00")).timestamp())
vers = sorted(((ts(t), v, t) for v, t in d["time"].items()
               if v not in ("created", "modified") and v in d["versions"]), reverse=True)
def tgz(v):
    return d["versions"][v]["dist"]["tarball"].split("://", 1)[1].split("/", 1)[1]
fresh = [x for x in vers if minage <= now - x[0] < window - margin]
old = [x for x in vers if now - x[0] > window + margin and "-" not in x[1]]
if vers:
    print("NEWEST\t%s\t%d" % (vers[0][1], now - vers[0][0]))
if fresh and old:
    for x in fresh[:8]:
        print("FRESH\t%s\t%s\t%s" % (x[1], x[2], tgz(x[1])))
    print("OLD\t%s\t%s\t%d" % (old[0][1], tgz(old[0][1]), len(d["versions"][old[0][1]].get("dependencies", {}))))
PY
    ) || out=""
    if printf '%s\n' "$out" | grep -q '^FRESH'; then
      CD_PKG=$pkg
      CD_FRESH=$(printf '%s\n' "$out" | awk -F'\t' '$1=="FRESH"{print $2; exit}')
      CD_FRESH_ISO=$(printf '%s\n' "$out" | awk -F'\t' '$1=="FRESH"{print $3; exit}')
      CD_FRESH_TGZ=$(printf '%s\n' "$out" | awk -F'\t' '$1=="FRESH"{print $4; exit}')
      CD_FRESH_ALL=$(printf '%s\n' "$out" | awk -F'\t' '$1=="FRESH"{print $2 "|" $4}')
      CD_OLD_DEPS=$(printf '%s\n' "$out" | awk -F'\t' '$1=="OLD"{print $4}')
      CD_OLD=$(printf '%s\n' "$out" | awk -F'\t' '$1=="OLD"{print $2}')
      CD_OLD_TGZ=$(printf '%s\n' "$out" | awk -F'\t' '$1=="OLD"{print $3}')
      info "fresh candidate: $pkg@$CD_FRESH, published $CD_FRESH_ISO ($(age_of "$CD_FRESH_ISO") ago); old: $CD_OLD"
      return 0
    fi
    notes="$notes $pkg(newest $(printf '%s\n' "$out" | awk -F'\t' '$1=="NEWEST"{print $2 ", " int($3/3600) "h old"}'))"
  done
  skip "no version inside the cooldown window among:$notes"
  return 1
}

# npm_client <dir> <registry> <npm args...>: npm with a temp user config and
# cache, credentials scoped to the registry path; output in $SCRATCH/npm.log.
npm_client() {
  local dir=$1 reg=$2 rc
  shift 2
  mkdir -p "$dir"
  {
    printf 'registry=%s\n' "$reg"
    printf 'cache=%s/.cache\n' "$dir"
    printf 'update-notifier=false\n'
    printf '//%s:_auth=%s\n' "${reg#*://}" "$(base64_creds "$CREDS")"
  } > "$dir/.npmrc"
  ( cd "$dir" && NPM_CONFIG_USERCONFIG="$dir/.npmrc" npm "$@" --ignore-scripts --no-audit --no-fund ) \
    > "$SCRATCH/npm.log" 2>&1 && rc=0 || rc=$?
  return $rc
}

cooldown_one() {
  local label=$1 repo=$2 enc packument vs
  enc=$(printf '%s' "$CD_PKG" | sed 's#/#%2f#')
  packument=$(curl -s --max-time 120 -u "$CREDS" "$CLIENT_HOST/$repo/$enc")
  if ! printf '%s' "$packument" | jq -e '.versions' >/dev/null 2>&1; then
    fail "$label: no packument for $CD_PKG"; return
  fi
  if printf '%s' "$packument" | jq -e --arg v "$CD_OLD" '.versions[$v] != null' >/dev/null; then
    pass "$label: packument lists old $CD_PKG@$CD_OLD"
  else
    fail "$label: packument does not list old $CD_PKG@$CD_OLD"
  fi
  if printf '%s' "$packument" | jq -e --arg v "$CD_FRESH" '.versions[$v] == null' >/dev/null; then
    pass "$label: packument versions hide fresh $CD_FRESH"
  else
    fail "$label: packument versions list fresh $CD_FRESH"
  fi
  if printf '%s' "$packument" | jq -e --arg v "$CD_FRESH" '[."dist-tags"[]] | index($v) == null' >/dev/null; then
    pass "$label: no dist-tag points at fresh $CD_FRESH (latest: $(printf '%s' "$packument" | jq -r '."dist-tags".latest // "none"'))"
  else
    fail "$label: a dist-tag points at fresh $CD_FRESH"
  fi
  # The tarball of every fresh version (the newest eight) is refused. A
  # stored tarball is served without a check, so a 200 means the proxy
  # cached it: before 2.2.21 a tarball asked for before its packument was
  # fetched without a date and cached, or the version was unblocked.
  local entry v t code hdr="$SCRATCH/cd-hdr"
  for entry in $CD_FRESH_ALL; do
    v=${entry%%|*}; t=${entry#*|}
    code=$(curl -s -o /dev/null -D "$hdr" -w '%{http_code}' --max-time 60 -u "$CREDS" "$CLIENT_HOST/$repo/$t" || echo 000)
    if [ "$code" = "403" ] && grep -qi '^x-pantera-cooldown: blocked' "$hdr"; then
      pass "$label: tarball of fresh $v (403, X-Pantera-Cooldown: blocked)"
    elif [ "$code" = "200" ]; then
      fail "$label: tarball of fresh $CD_PKG@$v answered 200: it is served from the cache (stored before the upgrade to 2.2.21, or unblocked); to find and delete such files see docs/admin-guide/upgrade-procedures.md, \"Upgrading to 2.2.21\""
    else
      fail "$label: tarball of fresh $v: expected 403 with X-Pantera-Cooldown: blocked, got $code"
    fi
  done
  expect_code "$label: tarball of old $CD_OLD" GET "$CLIENT_HOST/$repo/$CD_OLD_TGZ" 200
  # The real client.
  if npm_client "$SCRATCH/cd-$repo-fresh" "$CLIENT_HOST/$repo/" install "$CD_PKG@$CD_FRESH"; then
    fail "$label: npm install $CD_PKG@$CD_FRESH succeeded"
  elif grep -qE 'ETARGET|No matching version|notarget' "$SCRATCH/npm.log"; then
    pass "$label: npm install $CD_PKG@$CD_FRESH fails (no matching version)"
  else
    fail "$label: npm install of the fresh version failed, but not as 'no matching version': $(tail -2 "$SCRATCH/npm.log" | cut -c1-160 | tr '\n' ' ')"
  fi
  # A package with dependencies is fetched with `npm pack` (its own
  # packument and tarball only): an older release may depend on a newer
  # release of a sibling that cooldown hides, which is the filter working.
  if ! printf '%s' "$packument" | jq -e --arg v "$CD_OLD" --arg h "$CLIENT_HOST/" '.versions[$v].dist.tarball | startswith($h)' >/dev/null; then
    skip "$label: npm install of old $CD_OLD: the packument links its tarballs outside $CLIENT_HOST (a url: setting of the repository), so the client would bypass Pantera"
  elif [ "${CD_OLD_DEPS:-0}" = "0" ]; then
    if npm_client "$SCRATCH/cd-$repo-old" "$CLIENT_HOST/$repo/" install "$CD_PKG@$CD_OLD" \
       && [ "$(jq -r '.version' "$SCRATCH/cd-$repo-old/node_modules/$CD_PKG/package.json" 2>/dev/null)" = "$CD_OLD" ]; then
      pass "$label: npm install $CD_PKG@$CD_OLD works"
    else
      fail "$label: npm install of old $CD_PKG@$CD_OLD: $(tail -2 "$SCRATCH/npm.log" | cut -c1-160 | tr '\n' ' ')"
    fi
  elif npm_client "$SCRATCH/cd-$repo-old" "$CLIENT_HOST/$repo/" pack "$CD_PKG@$CD_OLD" && ls "$SCRATCH/cd-$repo-old"/*.tgz >/dev/null 2>&1; then
    pass "$label: npm pack $CD_PKG@$CD_OLD works (it has dependencies, so no full install)"
  else
    fail "$label: npm pack of old $CD_PKG@$CD_OLD: $(tail -2 "$SCRATCH/npm.log" | cut -c1-160 | tr '\n' ' ')"
  fi
}

# ---------------------------------------------------------------
# Cooldown of a tarball asked for before its packument
#
# `npm ci` takes the tarball URL from package-lock.json and asks for it
# without reading the packument. A proxy that has no packument of the
# package dates the version from the packument it fetches first, and
# refuses a fresh one. Checked on new proxies made from repo/npm_proxy.yaml
# (nothing stored), which the run deletes at the end, with a package whose
# versions have no dependencies, so that a lock file of one package is
# complete. The tarball path is built here: a url: setting of the sample
# would make packuments link tarballs elsewhere.
# ---------------------------------------------------------------
NPM_FIRSTFETCH_CANDIDATES="${NPM_FIRSTFETCH_CANDIDATES:-electron-to-chromium caniuse-lite @types/aws-lambda}"

# npm_find_nodeps <window secs>: sets FF_PKG, FF_FRESH, FF_FRESH_ISO,
# FF_FRESH_TGZ (tarball path), FF_FRESH_INT (dist.integrity), and FF_OLD,
# FF_OLD_TGZ, FF_OLD_INT, FF_OLD_SHA1 (dist.shasum) for a fresh version and
# an old release, both without dependencies; false with one SKIP when no
# candidate has both.
npm_find_nodeps() {
  local window=$1 pkg enc json out notes=""
  FF_PKG="" FF_FRESH="" FF_FRESH_ISO="" FF_FRESH_TGZ="" FF_FRESH_INT=""
  FF_OLD="" FF_OLD_TGZ="" FF_OLD_INT="" FF_OLD_SHA1=""
  for pkg in $NPM_FIRSTFETCH_CANDIDATES; do
    enc=$(printf '%s' "$pkg" | sed 's#/#%2f#')
    json="$SCRATCH/ff-upstream-$(printf '%s' "$pkg" | tr '/@' '__').json"
    upstream "https://registry.npmjs.org/$enc" --compressed > "$json"
    if [ ! -s "$json" ]; then notes="$notes $pkg(no answer)"; continue; fi
    out=$(python3 -I - "$json" "$(now_epoch)" "$window" "$COOLDOWN_MARGIN_SECS" "$NPM_FRESH_MIN_AGE_SECS" <<'PY'
import base64, datetime, json, sys
path, now, window, margin, minage = sys.argv[1], *map(int, sys.argv[2:6])
d = json.load(open(path))
def ts(s):
    return int(datetime.datetime.fromisoformat(s.replace("Z", "+00:00")).timestamp())
def alone(v):
    m = d["versions"][v]
    return not any(m.get(k) for k in ("dependencies", "optionalDependencies", "peerDependencies",
                                      "bundleDependencies", "bundledDependencies"))
def row(tag, v):
    dist = d["versions"][v]["dist"]
    sha1 = dist.get("shasum", "")
    integrity = dist.get("integrity") or ("sha1-" + base64.b64encode(bytes.fromhex(sha1)).decode())
    return "\t".join((tag, v, d["time"][v], dist["tarball"].split("://", 1)[1].split("/", 1)[1],
                      integrity, sha1))
vers = sorted(((ts(t), v) for v, t in d["time"].items()
               if v not in ("created", "modified") and v in d["versions"]), reverse=True)
fresh = [v for t, v in vers if minage <= now - t < window - margin and alone(v)]
old = [v for t, v in vers if now - t > window + margin and "-" not in v and alone(v)]
if vers:
    print("NEWEST\t%s\t%d" % (vers[0][1], now - vers[0][0]))
if fresh and old:
    print(row("FRESH", fresh[0]))
    print(row("OLD", old[0]))
PY
    ) || out=""
    if printf '%s\n' "$out" | grep -q '^FRESH'; then
      FF_PKG=$pkg
      IFS="$(printf '\t')" read -r _ FF_FRESH FF_FRESH_ISO FF_FRESH_TGZ FF_FRESH_INT _ <<EOF
$(printf '%s\n' "$out" | grep '^FRESH')
EOF
      IFS="$(printf '\t')" read -r _ FF_OLD _ FF_OLD_TGZ FF_OLD_INT FF_OLD_SHA1 <<EOF
$(printf '%s\n' "$out" | grep '^OLD')
EOF
      info "package without dependencies: $pkg@$FF_FRESH, published $FF_FRESH_ISO ($(age_of "$FF_FRESH_ISO") ago); old: $FF_OLD"
      return 0
    fi
    notes="$notes $pkg(newest $(printf '%s\n' "$out" | awk -F'\t' '$1=="NEWEST"{print $2 ", " int($3/3600) "h old"}'))"
  done
  skip "no version without dependencies inside the cooldown window among:$notes"
  return 1
}

# npm_bytes_match <file> <integrity> <sha1 hex>: true when the file hashes to
# the upstream's dist.integrity and dist.shasum.
npm_bytes_match() {
  python3 -I - "$1" "$2" "$3" <<'PY'
import base64, hashlib, sys
data = open(sys.argv[1], "rb").read()
ok = bool(data)
for item in sys.argv[2].split():
    algo, _, digest = item.partition("-")
    if algo in ("sha1", "sha256", "sha384", "sha512"):
        ok = ok and base64.b64encode(hashlib.new(algo, data).digest()).decode() == digest
if sys.argv[3]:
    ok = ok and hashlib.sha1(data).hexdigest() == sys.argv[3]
sys.exit(0 if ok else 1)
PY
}

# npm_lock_project <dir> <package> <version> <resolved URL> <integrity>: a
# project whose package-lock.json (lockfileVersion 3) pins the version at
# that URL, as `npm install` writes it.
npm_lock_project() {
  rm -rf "$1"; mkdir -p "$1"
  jq -n --arg p "$2" --arg v "$3" \
    '{name: "ff-probe", version: "1.0.0", private: true, dependencies: {($p): $v}}' > "$1/package.json"
  jq -n --arg p "$2" --arg v "$3" --arg r "$4" --arg i "$5" '{
    name: "ff-probe", version: "1.0.0", lockfileVersion: 3, requires: true,
    packages: {
      "": {name: "ff-probe", version: "1.0.0", dependencies: {($p): $v}},
      ("node_modules/" + $p): {version: $v, resolved: $r, integrity: $i}
    }}' > "$1/package-lock.json"
}

# npm_log_tail: the last lines of the npm log, masked, on one line.
npm_log_tail() { tail -3 "$SCRATCH/npm.log" | mask | cut -c1-200 | tr '\n' ' '; }

section_firstfetch() {
  echo "--- 6. Cooldown: a tarball asked for before its packument (temporary proxies) ---"
  command -v npm >/dev/null 2>&1 || { skip "npm not installed"; return; }
  local ffcurl="" ffnpm="" code dir
  # curl: nothing stored on the proxy, the tarballs are the first requests.
  temp_proxy_repo npm_proxy ffcurl || return 0
  cooldown_start "$ffcurl" || return 0
  npm_find_nodeps "$COOLDOWN_WINDOW" || return 0
  expect_cooldown_block "$ffcurl: tarball of fresh $FF_PKG@$FF_FRESH asked for first" \
    "$CLIENT_HOST/$ffcurl/$FF_FRESH_TGZ"
  expect_cooldown_block "$ffcurl: same tarball asked for again (nothing was stored)" \
    "$CLIENT_HOST/$ffcurl/$FF_FRESH_TGZ"
  code=$(fetch "$CLIENT_HOST/$ffcurl/$FF_OLD_TGZ" "$SCRATCH/ff-old.tgz")
  if [ "$code" != "200" ]; then
    fail "$ffcurl: tarball of old $FF_PKG@$FF_OLD asked for first: expected 200, got $code"
  elif npm_bytes_match "$SCRATCH/ff-old.tgz" "$FF_OLD_INT" "$FF_OLD_SHA1"; then
    pass "$ffcurl: tarball of old $FF_PKG@$FF_OLD asked for first (200, sha512 and sha1 as upstream)"
  else
    fail "$ffcurl: tarball of old $FF_PKG@$FF_OLD: the bytes do not match the upstream dist.integrity/shasum"
  fi

  # npm ci: the real client is the first to ask this proxy for the tarballs.
  temp_proxy_repo npm_proxy ffnpm || return 0
  dir="$SCRATCH/ff-ci-fresh"
  npm_lock_project "$dir" "$FF_PKG" "$FF_FRESH" "$CLIENT_HOST/$ffnpm/$FF_FRESH_TGZ" "$FF_FRESH_INT"
  if npm_client "$dir" "$CLIENT_HOST/$ffnpm/" ci; then
    fail "$ffnpm: npm ci of a lock file with fresh $FF_PKG@$FF_FRESH succeeded"
  elif grep -q 'E403' "$SCRATCH/npm.log"; then
    pass "$ffnpm: npm ci of a lock file with fresh $FF_PKG@$FF_FRESH fails with E403"
  else
    fail "$ffnpm: npm ci of a lock file with fresh $FF_PKG@$FF_FRESH failed without E403: $(npm_log_tail)"
  fi
  expect_cooldown_block "$ffnpm: tarball of fresh $FF_PKG@$FF_FRESH after npm ci (nothing was stored)" \
    "$CLIENT_HOST/$ffnpm/$FF_FRESH_TGZ"
  dir="$SCRATCH/ff-ci-old"
  npm_lock_project "$dir" "$FF_PKG" "$FF_OLD" "$CLIENT_HOST/$ffnpm/$FF_OLD_TGZ" "$FF_OLD_INT"
  if npm_client "$dir" "$CLIENT_HOST/$ffnpm/" ci \
     && [ "$(jq -r '.version' "$dir/node_modules/$FF_PKG/package.json" 2>/dev/null)" = "$FF_OLD" ]; then
    pass "$ffnpm: npm ci of a lock file with old $FF_PKG@$FF_OLD installs it"
  else
    fail "$ffnpm: npm ci of a lock file with old $FF_PKG@$FF_OLD: $(npm_log_tail)"
  fi
}

section_cooldown() {
  echo "--- 5. Cooldown: a version published inside the window is hidden and blocked ---"
  command -v npm >/dev/null 2>&1 || { skip "npm not installed"; return; }
  ensure_repo npm_proxy npm_group || return
  if cooldown_start npm_proxy && npm_find_fresh "$COOLDOWN_WINDOW"; then
    # Control: the upstream does offer the fresh version.
    if upstream "https://registry.npmjs.org/$(printf '%s' "$CD_PKG" | sed 's#/#%2f#')/$CD_FRESH" | jq -e '.version' >/dev/null 2>&1; then
      pass "control: registry.npmjs.org serves $CD_PKG@$CD_FRESH"
    else
      fail "control: registry.npmjs.org does not serve $CD_PKG@$CD_FRESH"
    fi
    cooldown_one "npm_proxy" "npm_proxy"
    cooldown_one "npm_group" "npm_group"
  fi
  section_firstfetch
}

RUN_ALL=1
case "${1:-}" in
  --endpoints) RUN_ALL=0; section_endpoints ;;
  --clients)   RUN_ALL=0; section_clients ;;
  --corepack)  RUN_ALL=0; section_corepack ;;
  --rev)       RUN_ALL=0; section_rev ;;
  --unpublish) RUN_ALL=0; section_unpublish ;;
  --cooldown)  RUN_ALL=0; section_cooldown ;;
  --firstfetch) RUN_ALL=0; section_firstfetch ;;
esac
if [ "$RUN_ALL" = "1" ]; then
  section_endpoints; section_rev; section_unpublish; section_clients; section_corepack; section_cooldown
fi

summary "npm"
