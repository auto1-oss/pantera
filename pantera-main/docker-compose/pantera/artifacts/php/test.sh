#!/usr/bin/env bash
# =================================================================
# Composer (PHP) repositories with the real composer client.
#
# Covers:
#   --upload    hosted `php`: archives built with `composer archive` and
#               uploaded as documented (version from composer.json, and
#               from the file name), package JSON registrations with and
#               without `?version=`, the re-upload rules (same content
#               201, other content 409). Every version is listed at once
#               in p2 of `php` and `php_group`, its archive downloads with
#               the listed SHA-1, and search shows the version as recorded.
#               At the end the run deletes the version folders it uploaded:
#               204, and every version of the run leaves p2 and search (the
#               package JSONs go with the archive their dist points at).
#   --install   `composer require` in a temp project through `php_group`:
#               the versions just published (hosted: no cooldown) and an
#               old Packagist package, then `composer install` from the
#               lock file; one more project installs through `php_proxy`.
#   --metadata  packages.json and p2 of `php_proxy` and `php_group`: dist
#               URLs point back at Pantera, an old archive downloads, the
#               prefixed path works, no credentials 401, unknown 404.
#   --cooldown  `php_proxy` and `php_group`: a Packagist version released
#               inside the cooldown window, found upstream now. Its dist
#               archive is refused with 403 (asked for before and after
#               the package list), it is missing from p2 (as is every
#               version inside the window, while every version older than
#               the window is listed), `composer require` of it fails and
#               an install from a lock file that names it gets 403. An old
#               version of the same package is listed, downloads and
#               installs. Then --firstfetch.
#   --firstfetch  on temporary proxies made from php_proxy (created and
#               deleted by the run, nothing stored): the dist archive of
#               a fresh version asked for before the package list answers
#               403 blocked (not 404), also when asked again, and an old
#               one 200; `composer install` from a lock file that names the
#               fresh version fails with 403, the old one installs.
#
# Pantera dates a Packagist version by its `time` in the stored package
# list (p2/<vendor>/<package>.json); this script reads the same field from
# repo.packagist.org.
#
# Prerequisites: the local stack is up; composer, php, curl, jq, python3.
# The sample repositories php, php_proxy and php_group are created when
# missing. Composer runs with its own COMPOSER_HOME in a temp directory.
#
# Usage:
#   ./test.sh                # everything
#   ./test.sh --upload | --install | --metadata | --cooldown | --firstfetch
#                            # (can be combined)
# =================================================================
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
# shellcheck source=../lib/common.sh
. "$SCRIPT_DIR/../lib/common.sh"

RUN_UPLOAD=0; RUN_INSTALL=0; RUN_METADATA=0; RUN_COOLDOWN=0; RUN_FIRSTFETCH=0
if [ $# -eq 0 ]; then RUN_UPLOAD=1; RUN_INSTALL=1; RUN_METADATA=1; RUN_COOLDOWN=1; RUN_FIRSTFETCH=1; fi
for a in "$@"; do
  case "$a" in
    --upload) RUN_UPLOAD=1 ;;
    --install) RUN_INSTALL=1 ;;
    --metadata) RUN_METADATA=1 ;;
    --cooldown) RUN_COOLDOWN=1; RUN_FIRSTFETCH=1 ;;
    --firstfetch) RUN_FIRSTFETCH=1 ;;
    *) echo "unknown option $a" >&2; exit 2 ;;
  esac
done
# The install checks use the versions this run publishes.
if [ "$RUN_INSTALL" = 1 ]; then RUN_UPLOAD=1; fi

need_cmd composer php curl jq python3 || summary "php"
api_login || { fail "cannot sign in to the management API"; summary "php"; }
ensure_repo php php_proxy php_group || summary "php"

HOSTED="$PANTERA_URL/php"
PROXY="$PANTERA_URL/php_proxy"
GROUP="$PANTERA_URL/php_group"
FIXTURE="$SCRIPT_DIR/helper-lib"
PKG="pantera-ct/helper-lib"
FILE_BASE="pantera-ct-helper-lib"
RUN_ID="$(date +%s)"
V_JSON="1.0.$RUN_ID"    # archive, version in composer.json
V_FILE="1.1.$RUN_ID"    # archive, version only in the file name
V_QUERY="1.2.$RUN_ID"   # package JSON, version from ?version=
V_BODY="1.3.$RUN_ID"    # package JSON, version in the body
V_TAG="v1.4.$RUN_ID"    # archive, tag-style version with a v
# Old Packagist packages without dependencies (released 2021 and 2024).
OLD_PKG="psr/log"; OLD_PKG_VERSION="3.0.2"
OLD_PKG2="psr/container"; OLD_PKG2_VERSION="2.0.2"
# Packagist packages that release several times a week; the first one with
# a version inside the cooldown window is used (PHP_COOLDOWN_CANDIDATES
# overrides the list).
CANDIDATES="${PHP_COOLDOWN_CANDIDATES:-aws/aws-sdk-php rector/rector google/apiclient-services laravel/framework}"

# Composer: own home, cache and credentials; never the user's.
REG_HOST="${PANTERA_URL#*://}"; REG_HOST="${REG_HOST%%/*}"
unset COMPOSER COMPOSER_AUTH COMPOSER_VENDOR_DIR COMPOSER_BIN_DIR
export COMPOSER_HOME="$SCRATCH/composer"
export COMPOSER_CACHE_DIR="$SCRATCH/composer/cache"
export COMPOSER_NO_INTERACTION=1 COMPOSER_NO_AUDIT=1
mkdir -p "$COMPOSER_HOME" "$SCRATCH/dist"
(
  umask 077
  CT_USER="$PANTERA_USER" CT_PASS="$PANTERA_PASS" jq -n --arg h "$REG_HOST" \
    '{"http-basic": {($h): {username: env.CT_USER, password: env.CT_PASS}}}' \
    > "$COMPOSER_HOME/auth.json"
)

# ---------------------------------------------------------------
# Helpers
# ---------------------------------------------------------------

# new_project <dir> <repository url>: a project that only knows that repository.
new_project() {
  rm -rf "$1"; mkdir -p "$1"
  jq -n --arg url "$2" '{
    name: "pantera-ct/consumer", type: "project",
    repositories: [{type: "composer", url: $url}, {packagist: false}],
    config: {"secure-http": false, "allow-plugins": false}
  }' > "$1/composer.json"
}

# composer_in <dir> <log> <args...>: runs composer in the project; its exit code.
composer_in() {
  local dir=$1 log=$2
  shift 2
  composer --working-dir="$dir" --no-interaction --no-plugins "$@" > "$log" 2>&1
}

# installed_version <dir> <package>: the version composer installed, or nothing.
installed_version() {
  [ -f "$1/vendor/composer/installed.json" ] || return 0
  jq -r --arg p "$2" '(.packages // .)[] | select(.name == $p) | .version' \
    "$1/vendor/composer/installed.json" 2>/dev/null | head -1
}

# last_lines <log>: the last lines of a client log, for a failure message.
last_lines() {
  grep -v -E '^\s*$' "$1" | tail -n "${2:-4}" | while IFS= read -r l; do info "| $l"; done
}

# build_archive <version or empty> <file base> [variant]: builds the fixture
# with `composer archive`; prints the archive path. A variant changes the
# content (for the re-upload check).
build_archive() {
  local version=$1 base=$2 variant=${3:-} dir="$SCRATCH/src-$2${3:+-$3}"
  rm -rf "$dir"; cp -R "$FIXTURE" "$dir"
  if [ -n "$version" ]; then
    jq --arg v "$version" '. + {version: $v}' "$FIXTURE/composer.json" > "$dir/composer.json"
  fi
  if [ -n "$variant" ]; then
    printf '// variant %s\n' "$variant" >> "$dir/src/Helper.php"
  fi
  mkdir -p "$SCRATCH/dist${variant:+-$variant}"
  if composer archive --working-dir="$dir" --no-interaction --format=zip \
      --dir="$SCRATCH/dist${variant:+-$variant}" --file="$base" > "$SCRATCH/archive.log" 2>&1; then
    echo "$SCRATCH/dist${variant:+-$variant}/$base.zip"
  fi
}

# put_file <url> <file>: uploads like the docs (curl --upload-file); the status.
put_file() {
  curl -s -o "$SCRATCH/put.out" -w '%{http_code}' --max-time 120 -u "$PANTERA_CREDS" \
    --upload-file "$2" "$1" 2>/dev/null || echo "000"
}

# put_json <url> <json>: registers a package JSON; the status.
put_json() {
  printf '%s' "$2" | curl -s -o "$SCRATCH/put.out" -w '%{http_code}' --max-time 60 \
    -u "$PANTERA_CREDS" -X PUT -H 'Content-Type: application/json' --data-binary @- "$1" \
    2>/dev/null || echo "000"
}

# p2_versions <file> <package>: the versions a p2 document lists, one per line.
p2_versions() {
  jq -r --arg p "$2" '.packages[$p] // empty
    | if type == "object" then keys[] else .[].version end' "$1" 2>/dev/null || true
}

# p2_entry <file> <package> <version>: the entry of one version (JSON).
p2_entry() {
  jq -c --arg p "$2" --arg v "$3" '.packages[$p] // empty
    | if type == "object" then .[$v] else (.[] | select(.version == $v)) end // empty' "$1" 2>/dev/null || true
}

# expect_listed / expect_unlisted <label> <versions, one per line> <version>:
# exact match of a whole line (the lib helpers match substrings, and 2.9.7
# is a substring of 12.9.7).
expect_listed() {
  if printf '%s\n' "$2" | grep -qxF -- "$3"; then pass "$1"; else fail "$1: '$3' is not listed"; fi
}
expect_unlisted() {
  if printf '%s\n' "$2" | grep -qxF -- "$3"; then fail "$1: '$3' is listed"; else pass "$1"; fi
}

# is_zip <file>: true when the file is a zip archive.
is_zip() { [ "$(head -c 2 "$1" 2>/dev/null)" = "PK" ]; }

sha1_of() { shasum -a 1 "$1" | awk '{print $1}'; }

# packagist_tsv <p2 file> <package>: "epoch<TAB>time<TAB>version" of every
# version, newest first. Expands a minified (composer/2.0) list, in which an
# entry leaves out what equals the entry before it.
packagist_tsv() {
  python3 -I -c '
import datetime, json, sys
doc = json.load(open(sys.argv[1]))
entries = doc.get("packages", {}).get(sys.argv[2], [])
if isinstance(entries, dict):
    entries = list(entries.values())
rows, prev = [], {}
for e in entries:
    cur = dict(prev) if doc.get("minified") else {}
    for k, v in e.items():
        if v == "__unset":
            cur.pop(k, None)
        else:
            cur[k] = v
    prev = cur
    t, v = cur.get("time"), cur.get("version")
    if not t or not v:
        continue
    try:
        ts = datetime.datetime.fromisoformat(t.replace("Z", "+00:00"))
    except ValueError:
        continue
    if ts.tzinfo is None:
        ts = ts.replace(tzinfo=datetime.timezone.utc)
    rows.append((int(ts.timestamp()), t, v))
rows.sort(reverse=True)
for r in rows:
    print("%d\t%s\t%s" % r)
' "$1" "$2"
}

# window_check <upstream tsv> <pantera p2> <package> <window secs>: compares
# the lists. Prints one line "old|missing|missing sample|fresh|listed|listed
# sample": how many versions are older than the window (with the margin) and
# how many of them Pantera does not list; how many are inside the window and
# how many of them Pantera lists.
window_check() {
  python3 -I -c '
import json, sys, time
tsv, p2, name, window, margin = sys.argv[1], sys.argv[2], sys.argv[3], int(sys.argv[4]), int(sys.argv[5])
doc = json.load(open(p2))
entries = doc.get("packages", {}).get(name, {})
listed = set(entries.keys()) if isinstance(entries, dict) else {e.get("version") for e in entries}
now = int(time.time())
old, fresh = [], []
for line in open(tsv):
    epoch, _, version = line.rstrip("\n").split("\t")
    age = now - int(epoch)
    if age > window + margin:
        old.append(version)
    elif 0 <= age < window - margin:
        fresh.append(version)
missing = [v for v in old if v not in listed]
leaked = [v for v in fresh if v in listed]
print("|".join(str(x) for x in (len(old), len(missing), ",".join(missing[:5]) or "-",
                                len(fresh), len(leaked), ",".join(leaked[:5]) or "-")))
' "$1" "$2" "$3" "$4" "$COOLDOWN_MARGIN_SECS"
}

# status_anon <method> <url> [curl args...]: the status code of a request
# without credentials.
status_anon() {
  local method=$1 url=$2
  shift 2
  curl -s -o /dev/null -w '%{http_code}' --max-time 60 -X "$method" "$@" "$url" 2>/dev/null || echo "000"
}

# stable <version>: a release version (no -alpha/-beta/-RC/dev).
stable() { printf '%s' "$1" | grep -qE '^v?[0-9]+(\.[0-9]+){1,3}$'; }

# php_find_fresh <window secs>: the first of $CANDIDATES with a version
# inside the window (a stable one when there is one) and a stable version
# older than the window. Sets CPKG FRESH FRESH_T OLDV OLDV_T, and
# $SCRATCH/chosen.tsv (packagist_tsv) and $SCRATCH/chosen.json (its p2);
# false with one SKIP when no candidate has both.
CPKG=""
php_find_fresh() {
  local window=$1 cand newest f ft fs fst o ot t v ages=""
  CPKG=""; FRESH=""; FRESH_T=""; OLDV=""; OLDV_T=""
  for cand in $CANDIDATES; do
    upstream "https://repo.packagist.org/p2/$cand.json" > "$SCRATCH/up.json"
    packagist_tsv "$SCRATCH/up.json" "$cand" > "$SCRATCH/up.tsv" 2>/dev/null || true
    if [ ! -s "$SCRATCH/up.tsv" ]; then ages="$ages $cand (no answer from Packagist)"; continue; fi
    newest=$(head -1 "$SCRATCH/up.tsv" | cut -f2)
    ages="$ages $cand $(head -1 "$SCRATCH/up.tsv" | cut -f3) ($(age_of "$newest") old);"
    f=""; ft=""; fs=""; fst=""; o=""; ot=""
    while IFS="$(printf '\t')" read -r _ t v; do
      if fresh_in_window "$t" "$window"; then
        [ -n "$f" ] || { f=$v; ft=$t; }
        if [ -z "$fs" ] && stable "$v"; then fs=$v; fst=$t; fi
      elif old_enough "$t" "$window" && stable "$v"; then
        o=$v; ot=$t; break
      fi
    done < "$SCRATCH/up.tsv"
    if [ -n "$fs" ]; then f=$fs; ft=$fst; fi
    if [ -n "$f" ] && [ -n "$o" ]; then
      CPKG=$cand; FRESH=$f; FRESH_T=$ft; OLDV=$o; OLDV_T=$ot
      cp "$SCRATCH/up.tsv" "$SCRATCH/chosen.tsv"
      cp "$SCRATCH/up.json" "$SCRATCH/chosen.json"
      info "package $CPKG: fresh $FRESH (released $FRESH_T, $(age_of "$FRESH_T") ago), old $OLDV (released $OLDV_T, $(age_of "$OLDV_T") ago)"
      return 0
    fi
  done
  skip "no candidate has a version inside the window on Packagist:$ages"
  return 1
}

# ---------------------------------------------------------------
# Upload to the hosted repository
# ---------------------------------------------------------------
PUBLISHED=""
if [ "$RUN_UPLOAD" = 1 ]; then
  section "Upload to php (hosted)"

  A_ZIP=$(build_archive "$V_JSON" "$FILE_BASE-$V_JSON")
  B_ZIP=$(build_archive "" "$FILE_BASE-$V_FILE")
  T_ZIP=$(build_archive "$V_TAG" "$FILE_BASE-$V_TAG")
  if [ -z "$A_ZIP" ] || [ -z "$B_ZIP" ] || [ -z "$T_ZIP" ]; then
    fail "composer archive could not build the fixture"; last_lines "$SCRATCH/archive.log"
  else
    pass "composer archive built 3 archives of $PKG"
    code=$(put_file "$HOSTED/$FILE_BASE-$V_JSON.zip" "$A_ZIP")
    if [ "$code" = 201 ]; then pass "upload $V_JSON (version in composer.json) to /php/ (201)"; PUBLISHED="$PUBLISHED $V_JSON"
    else fail "upload $V_JSON to /php/: expected 201, got $code: $(head -c 200 "$SCRATCH/put.out")"; fi
    code=$(put_file "$PANTERA_URL/$PANTERA_PREFIX/php/$FILE_BASE-$V_FILE.zip" "$B_ZIP")
    if [ "$code" = 201 ]; then pass "upload $V_FILE (version from the file name) to /$PANTERA_PREFIX/php/ (201)"; PUBLISHED="$PUBLISHED $V_FILE"
    else fail "upload $V_FILE to /$PANTERA_PREFIX/php/: expected 201, got $code: $(head -c 200 "$SCRATCH/put.out")"; fi
    code=$(put_file "$PANTERA_URL/$PANTERA_PREFIX/api/composer/php/$FILE_BASE-$V_TAG.zip" "$T_ZIP")
    if [ "$code" = 201 ]; then pass "upload $V_TAG to /$PANTERA_PREFIX/api/composer/php/ (201)"; PUBLISHED="$PUBLISHED $V_TAG"
    else fail "upload $V_TAG to /$PANTERA_PREFIX/api/composer/php/: expected 201, got $code: $(head -c 200 "$SCRATCH/put.out")"; fi
  fi

  # Immutable releases: the same archive again is accepted, other content is not.
  if [ -n "${A_ZIP:-}" ] && printf '%s' "$PUBLISHED" | grep -q "$V_JSON"; then
    expect_status "re-upload of $V_JSON with the same content" 201 PUT "$HOSTED/$FILE_BASE-$V_JSON.zip" --upload-file "$A_ZIP"
    A2_ZIP=$(build_archive "$V_JSON" "$FILE_BASE-$V_JSON" changed)
    if [ -n "$A2_ZIP" ]; then
      expect_status "re-upload of $V_JSON with other content is refused" 409 PUT "$HOSTED/$FILE_BASE-$V_JSON.zip" --upload-file "$A2_ZIP"
    fi
  fi

  # Package JSON registrations. The dist points at the archive of V_JSON.
  code=$(fetch "$HOSTED/p2/$PKG.json" "$SCRATCH/hosted-p2.json")
  A_DIST=$(p2_entry "$SCRATCH/hosted-p2.json" "$PKG" "$V_JSON" | jq -r '.dist.url // empty' 2>/dev/null || true)
  if [ -z "$A_DIST" ]; then
    fail "p2 of php does not give the dist URL of $V_JSON (status $code); package JSON registrations not checked"
  else
    body=$(jq -c --arg url "$A_DIST" '. + {dist: {url: $url, type: "zip"}} | del(.archive)' "$FIXTURE/composer.json")
    code=$(put_json "$HOSTED/?version=$V_QUERY" "$body")
    if [ "$code" = 201 ]; then pass "package JSON without a version, PUT /php/?version=$V_QUERY (201)"; PUBLISHED="$PUBLISHED $V_QUERY"
    else fail "PUT /php/?version=$V_QUERY: expected 201, got $code: $(head -c 200 "$SCRATCH/put.out")"; fi
    body=$(printf '%s' "$body" | jq -c --arg v "$V_BODY" '. + {version: $v}')
    code=$(put_json "$HOSTED/" "$body")
    if [ "$code" = 201 ]; then pass "package JSON with version $V_BODY, PUT /php/ (201)"; PUBLISHED="$PUBLISHED $V_BODY"
    else fail "PUT /php/ with version $V_BODY: expected 201, got $code: $(head -c 200 "$SCRATCH/put.out")"; fi
  fi

  # Listed at once, in the hosted repository and through the group.
  for base in "$HOSTED" "$GROUP"; do
    name=${base##*/}
    code=$(fetch "$base/p2/$PKG.json" "$SCRATCH/p2-$name.json")
    if [ "$code" != 200 ]; then fail "p2 of $PKG through $name: $code"; continue; fi
    listed=$(p2_versions "$SCRATCH/p2-$name.json" "$PKG")
    for v in $PUBLISHED; do
      expect_listed "$v is listed in p2 through $name" "$listed" "$v"
    done
  done
  if printf '%s' "$PUBLISHED" | grep -q "$V_QUERY"; then
    got=$(p2_entry "$SCRATCH/p2-php.json" "$PKG" "$V_QUERY" | jq -r '.version // empty' 2>/dev/null || true)
    if [ "$got" = "$V_QUERY" ]; then pass "the ?version= entry carries \"version\": \"$V_QUERY\""
    else fail "the ?version= entry carries version '${got:-none}', expected $V_QUERY (composer fails with Undefined array key \"version\")"; fi
  fi
  if printf '%s' "$PUBLISHED" | grep -q "$V_FILE"; then
    got=$(p2_entry "$SCRATCH/p2-php.json" "$PKG" "$V_FILE" | jq -r '.version // empty' 2>/dev/null || true)
    if [ "$got" = "$V_FILE" ]; then pass "the version of an archive without one is taken from the file name ($V_FILE)"
    else fail "archive without a version: listed as '${got:-none}', expected $V_FILE"; fi
  fi

  # The archive listed through the group downloads and has the listed SHA-1.
  entry=$(p2_entry "$SCRATCH/p2-php_group.json" "$PKG" "$V_JSON")
  url=$(printf '%s' "$entry" | jq -r '.dist.url // empty' 2>/dev/null || true)
  sum=$(printf '%s' "$entry" | jq -r '.dist.shasum // empty' 2>/dev/null || true)
  if [ -z "$url" ]; then
    fail "no dist URL for $V_JSON through php_group"
  else
    code=$(fetch "$url" "$SCRATCH/a.zip")
    if [ "$code" = 200 ] && is_zip "$SCRATCH/a.zip"; then pass "archive of $V_JSON downloads through its listed URL (200)"
    else fail "archive of $V_JSON at $url: $code"; fi
    if [ -n "$sum" ] && [ "$(sha1_of "$SCRATCH/a.zip")" = "$sum" ]; then pass "archive SHA-1 equals the listed dist.shasum"
    else fail "archive SHA-1 $(sha1_of "$SCRATCH/a.zip") differs from dist.shasum '${sum:-none}'"; fi
  fi

  # Search lists the version as it is recorded (a v-tag stays v1.4..., not vv1.4...).
  if printf '%s' "$PUBLISHED" | grep -q "$V_TAG"; then
    q=$(jq -rn --arg q "name:$PKG AND version:$V_TAG" '$q|@uri')
    found=""
    for i in 1 2 3 4 5 6 7 8 9 10; do
      found=$(api GET "/api/v1/search?q=$q&size=20" | jq -r --arg r php '.items[]? | select(.repo_name == $r) | .version' 2>/dev/null || true)
      [ -z "$found" ] || break
      sleep 2
    done
    if [ -z "$found" ]; then fail "search does not find $PKG $V_TAG in php after 20 s"
    elif printf '%s\n' "$found" | grep -qxF "$V_TAG"; then pass "search shows the version as recorded ($V_TAG)"
    else fail "search shows the version as '$(printf '%s' "$found" | tr '\n' ' ')', expected $V_TAG"; fi
  fi

  if [ -n "${A_ZIP:-}" ]; then
    code=$(status_anon PUT "$HOSTED/$FILE_BASE-9.9.$RUN_ID.zip" --upload-file "$A_ZIP")
    if [ "$code" = 401 ]; then pass "upload without credentials is refused (401)"
    else fail "upload without credentials: expected 401, got $code"; fi
  fi
fi

# ---------------------------------------------------------------
# composer install through the group and the proxy
# ---------------------------------------------------------------
if [ "$RUN_INSTALL" = 1 ]; then
  section "composer require / install through php_group and php_proxy"
  P1="$SCRATCH/project-group"
  new_project "$P1" "$GROUP"
  if ! printf '%s' "$PUBLISHED" | grep -q "$V_QUERY"; then
    skip "nothing was published in this run: no hosted package to install"
  else
    if composer_in "$P1" "$SCRATCH/require1.log" require --no-progress "$PKG:$V_QUERY" "$OLD_PKG:$OLD_PKG_VERSION"; then
      pass "composer require $PKG:$V_QUERY $OLD_PKG:$OLD_PKG_VERSION through php_group"
    else
      fail "composer require through php_group failed"; last_lines "$SCRATCH/require1.log" 6
    fi
    got=$(installed_version "$P1" "$PKG")
    if [ "$got" = "$V_QUERY" ]; then pass "hosted package uploaded seconds ago is installed ($got, registered with ?version=)"
    else fail "installed $PKG version '${got:-none}', expected $V_QUERY"; fi
    got=$(installed_version "$P1" "$OLD_PKG")
    if [ "$got" = "$OLD_PKG_VERSION" ]; then pass "old upstream package installed through the group ($OLD_PKG $got)"
    else fail "installed $OLD_PKG version '${got:-none}', expected $OLD_PKG_VERSION"; fi
    out=$(cd "$P1" && php -r 'require "vendor/autoload.php"; echo \PanteraCt\Helper\Helper::greet("Pantera");' 2>&1 || true)
    if [ "$out" = "Hello, Pantera!" ]; then pass "the installed package runs (php: $out)"
    else fail "running the installed package printed: $out"; fi

    for v in "$V_FILE" "$V_TAG" "$V_JSON"; do
      if ! printf '%s' "$PUBLISHED" | grep -q "$v"; then continue; fi
      if composer_in "$P1" "$SCRATCH/require-$v.log" require --no-progress "$PKG:$v" \
          && [ "$(installed_version "$P1" "$PKG")" = "$v" ]; then
        pass "composer require $PKG:$v installs it"
      else
        fail "composer require $PKG:$v"; last_lines "$SCRATCH/require-$v.log"
      fi
    done

    # A clean install from the lock file checks every download against dist.shasum.
    rm -rf "$P1/vendor"; rm -rf "$COMPOSER_CACHE_DIR"
    if composer_in "$P1" "$SCRATCH/install1.log" install --no-progress; then
      pass "composer install from the lock file (archives match their shasum)"
    else
      fail "composer install from the lock file"; last_lines "$SCRATCH/install1.log" 6
    fi
  fi

  P2="$SCRATCH/project-proxy"
  new_project "$P2" "$PROXY"
  if composer_in "$P2" "$SCRATCH/require2.log" require --no-progress "$OLD_PKG2:$OLD_PKG2_VERSION" \
      && [ "$(installed_version "$P2" "$OLD_PKG2")" = "$OLD_PKG2_VERSION" ]; then
    pass "composer require $OLD_PKG2:$OLD_PKG2_VERSION straight through php_proxy"
  else
    fail "composer require $OLD_PKG2:$OLD_PKG2_VERSION through php_proxy"; last_lines "$SCRATCH/require2.log" 6
  fi
fi

# ---------------------------------------------------------------
# Repository metadata of the proxy and the group
# ---------------------------------------------------------------
if [ "$RUN_METADATA" = 1 ]; then
  section "packages.json and p2 metadata (php_proxy, php_group)"
  for base in "$PROXY" "$GROUP"; do
    name=${base##*/}
    code=$(fetch "$base/packages.json" "$SCRATCH/root-$name.json")
    murl=$(jq -r '."metadata-url" // empty' "$SCRATCH/root-$name.json" 2>/dev/null || true)
    if [ "$code" = 200 ] && printf '%s' "$murl" | grep -q "$name/p2/%package%.json"; then
      pass "packages.json of $name sends Composer to its own p2 ($murl)"
    else
      fail "packages.json of $name: status $code, metadata-url '${murl:-none}'"
    fi
    code=$(fetch "$base/p2/$OLD_PKG.json" "$SCRATCH/old-$name.json")
    entry=$(p2_entry "$SCRATCH/old-$name.json" "$OLD_PKG" "$OLD_PKG_VERSION")
    if [ "$code" = 200 ] && [ -n "$entry" ]; then pass "p2 of $OLD_PKG through $name lists $OLD_PKG_VERSION"
    else fail "p2 of $OLD_PKG through $name: status $code, $OLD_PKG_VERSION listed: ${entry:+yes}"; fi
    url=$(printf '%s' "$entry" | jq -r '.dist.url // empty' 2>/dev/null || true)
    case "$url" in
      */$name/dist/*)
        pass "dist URL points back at $name ($url)"
        code=$(fetch "$url" "$SCRATCH/old-$name.zip")
        if [ "$code" = 200 ] && is_zip "$SCRATCH/old-$name.zip"; then pass "old archive downloads through $name (200)"
        else fail "old archive through $name: $code"; fi
        ;;
      *) fail "dist URL of $OLD_PKG $OLD_PKG_VERSION through $name does not point at Pantera: '${url:-none}'" ;;
    esac
  done
  expect_status "prefixed path /$PANTERA_PREFIX/php_group/p2/$OLD_PKG.json" 200 GET "$PANTERA_URL/$PANTERA_PREFIX/php_group/p2/$OLD_PKG.json"
  expect_status "unknown package through php_group" 404 GET "$GROUP/p2/pantera-ct/no-such-package-$RUN_ID.json"
  for base in "$PROXY" "$GROUP"; do
    code=$(status_anon GET "$base/p2/$OLD_PKG.json")
    if [ "$code" = 401 ]; then pass "p2 through ${base##*/} without credentials (401)"
    else fail "p2 through ${base##*/} without credentials: expected 401, got $code"; fi
  done
fi

# ---------------------------------------------------------------
# Cooldown
# ---------------------------------------------------------------
if [ "$RUN_COOLDOWN" = 1 ]; then
  section "Cooldown (php_proxy, php_group)"
  if cooldown_start php_proxy; then
    if php_find_fresh "$COOLDOWN_WINDOW"; then
      # (b) Asked for directly, before this run reads the package list. When
      # the proxy has not stored the list of the package yet, this is the
      # archive request that comes before any list request.
      expect_cooldown_block "dist archive of $CPKG $FRESH through php_group" "$GROUP/dist/$CPKG/$FRESH.zip"
      expect_cooldown_block "dist archive of $CPKG $FRESH through php_proxy" "$PROXY/dist/$CPKG/$FRESH.zip"

      # (a) The version lists: nothing inside the window, everything older.
      for base in "$PROXY" "$GROUP"; do
        name=${base##*/}
        code=$(fetch "$base/p2/$CPKG.json" "$SCRATCH/cd-$name.json")
        if [ "$code" != 200 ]; then fail "p2 of $CPKG through $name: $code"; continue; fi
        listed=$(p2_versions "$SCRATCH/cd-$name.json" "$CPKG")
        expect_unlisted "fresh $FRESH is not in p2 through $name" "$listed" "$FRESH"
        expect_listed "old $OLDV is in p2 through $name" "$listed" "$OLDV"
        IFS='|' read -r n_old n_missing s_missing n_fresh n_listed s_listed <<EOT
$(window_check "$SCRATCH/chosen.tsv" "$SCRATCH/cd-$name.json" "$CPKG" "$COOLDOWN_WINDOW")
EOT
        if [ "${n_listed:-x}" = 0 ]; then pass "none of the $n_fresh versions inside the window is listed through $name"
        else fail "${n_listed:-?} of the ${n_fresh:-?} versions inside the window are listed through $name: ${s_listed:-?}"; fi
        if [ "${n_missing:-x}" = 0 ]; then pass "all $n_old versions older than the window are listed through $name"
        else fail "${n_missing:-?} of the ${n_old:-?} versions older than the window are not listed through $name: ${s_missing:-?}"; fi
      done

      # (b) Again after the list was read, at the URL Pantera writes for an old version.
      old_entry=$(p2_entry "$SCRATCH/cd-php_group.json" "$CPKG" "$OLDV")
      old_url=$(printf '%s' "$old_entry" | jq -r '.dist.url // empty' 2>/dev/null || true)
      fresh_url=""
      case "$old_url" in
        */$OLDV.zip) fresh_url="${old_url%/$OLDV.zip}/$FRESH.zip" ;;
        */$OLDV) fresh_url="${old_url%/$OLDV}/$FRESH" ;;
      esac
      if [ -n "$fresh_url" ]; then
        expect_cooldown_block "dist archive of $FRESH at the URL Pantera writes ($fresh_url)" "$fresh_url"
      else
        fail "cannot derive the dist URL of $FRESH from that of $OLDV ('${old_url:-none}')"
      fi

      # (c) The old version downloads.
      if [ -n "$old_url" ]; then
        code=$(fetch "$old_url" "$SCRATCH/cd-old.zip")
        if [ "$code" = 200 ] && is_zip "$SCRATCH/cd-old.zip"; then pass "archive of old $OLDV downloads through php_group (200)"
        else fail "archive of old $OLDV through php_group: $code"; fi
      else
        fail "no dist URL for old $OLDV through php_group"
      fi

      # (d) The real client.
      P3="$SCRATCH/project-cooldown"
      new_project "$P3" "$GROUP"
      if composer_in "$P3" "$SCRATCH/cd-fresh.log" require --no-progress "$CPKG:$FRESH"; then
        fail "composer require $CPKG:$FRESH succeeded: a version inside the window was installed"
      elif grep -q -E 'could not be resolved|does not match' "$SCRATCH/cd-fresh.log"; then
        pass "composer require $CPKG:$FRESH fails: the version is not offered"
      else
        fail "composer require $CPKG:$FRESH failed for another reason"; last_lines "$SCRATCH/cd-fresh.log"
      fi

      # A lock file made elsewhere names the fresh version: the download is refused.
      P4="$SCRATCH/project-locked"
      new_project "$P4" "$GROUP"
      jq --arg p "$CPKG" --arg v "$FRESH" '. + {require: {($p): $v}}' "$P4/composer.json" > "$P4/c.json" && mv "$P4/c.json" "$P4/composer.json"
      jq -n --arg p "$CPKG" --arg v "$FRESH" --arg url "$GROUP/dist/$CPKG/$FRESH.zip" '{
        "_readme": ["Lock file of the Pantera client test"],
        "content-hash": "00000000000000000000000000000000",
        packages: [{name: $p, version: $v, type: "library",
                    dist: {type: "zip", url: $url, reference: "0000000000000000000000000000000000000000", shasum: ""}}],
        "packages-dev": [], aliases: [], "minimum-stability": "stable", "stability-flags": {},
        "prefer-stable": false, "prefer-lowest": false, platform: {}, "platform-dev": {},
        "plugin-api-version": "2.6.0"
      }' > "$P4/composer.lock"
      if composer_in "$P4" "$SCRATCH/cd-locked.log" install --no-progress; then
        fail "composer install of locked $CPKG $FRESH succeeded"
      elif grep -q '403' "$SCRATCH/cd-locked.log"; then
        pass "composer install of a lock file with $CPKG $FRESH fails with 403"
      else
        fail "composer install of locked $CPKG $FRESH failed without a 403"; last_lines "$SCRATCH/cd-locked.log"
      fi

      if composer_in "$P3" "$SCRATCH/cd-old.log" require --no-progress "$CPKG:$OLDV" \
          && [ "$(installed_version "$P3" "$CPKG")" = "$OLDV" ]; then
        pass "composer require $CPKG:$OLDV installs the old version through php_group"
      else
        fail "composer require $CPKG:$OLDV through php_group"; last_lines "$SCRATCH/cd-old.log" 6
      fi
    fi
  fi
fi

# ---------------------------------------------------------------
# Cooldown of a dist archive asked for before its package list
#
# `composer install` takes the dist URL from composer.lock and asks for
# the archive without reading the package list. A proxy that has no list
# of the package dates the version from the list it fetches first, and
# refuses a fresh one with 403 (up to 2.2.20 it answered 404). Checked on
# new proxies made from repo/php_proxy.yaml, which the run deletes at the
# end. The dist URL is built here (/<repo>/dist/<vendor>/<package>/<version>.zip,
# ProxyDownloadSlice): the sample's url: setting names php_proxy.
# ---------------------------------------------------------------

# packagist_dist <p2 file> <package> <version>: "url<TAB>reference" of the
# version's dist in an upstream (possibly minified) list.
packagist_dist() {
  python3 -I -c '
import json, sys
doc = json.load(open(sys.argv[1]))
entries = doc.get("packages", {}).get(sys.argv[2], [])
if isinstance(entries, dict):
    entries = list(entries.values())
prev = {}
for e in entries:
    cur = dict(prev) if doc.get("minified") else {}
    for k, v in e.items():
        if v == "__unset":
            cur.pop(k, None)
        else:
            cur[k] = v
    prev = cur
    if cur.get("version") == sys.argv[3]:
        dist = cur.get("dist") or {}
        print("%s\t%s" % (dist.get("url", ""), dist.get("reference", "")))
        break
' "$1" "$2" "$3"
}

# locked_project <dir> <repository url> <package> <version> <dist url> <reference>:
# a project whose composer.lock names the version with that dist URL, as a
# lock file made elsewhere does.
locked_project() {
  new_project "$1" "$2"
  jq --arg p "$3" --arg v "$4" '. + {require: {($p): $v}}' "$1/composer.json" > "$1/c.json" \
    && mv "$1/c.json" "$1/composer.json"
  jq -n --arg p "$3" --arg v "$4" --arg url "$5" --arg ref "$6" '{
    "_readme": ["Lock file of the Pantera client test"],
    "content-hash": "00000000000000000000000000000000",
    packages: [{name: $p, version: $v, type: "library",
                dist: {type: "zip", url: $url, reference: $ref, shasum: ""}}],
    "packages-dev": [], aliases: [], "minimum-stability": "stable", "stability-flags": {},
    "prefer-stable": false, "prefer-lowest": false, platform: {}, "platform-dev": {},
    "plugin-api-version": "2.6.0"
  }' > "$1/composer.lock"
}

# zip_package <zip>: the name in the archive's top composer.json.
zip_package() {
  python3 -I -c '
import json, sys, zipfile
z = zipfile.ZipFile(sys.argv[1])
names = sorted((n for n in z.namelist() if n.endswith("composer.json")), key=len)
print(json.load(z.open(names[0])).get("name", "") if names else "")
' "$1" 2>/dev/null || true
}

if [ "$RUN_FIRSTFETCH" = 1 ]; then
  section "Cooldown: a dist archive asked for before its package list (temporary proxies)"
  ffcurl=""; ffcomposer=""
  if temp_proxy_repo php_proxy ffcurl && cooldown_start "$ffcurl" \
     && { [ -n "$CPKG" ] || php_find_fresh "$COOLDOWN_WINDOW"; }; then
    IFS="$(printf '\t')" read -r _ old_ref <<EOT
$(packagist_dist "$SCRATCH/chosen.json" "$CPKG" "$OLDV")
EOT
    IFS="$(printf '\t')" read -r _ fresh_ref <<EOT
$(packagist_dist "$SCRATCH/chosen.json" "$CPKG" "$FRESH")
EOT
    # curl: nothing stored on the proxy, the archives are the first requests.
    expect_cooldown_block "$ffcurl: dist archive of $CPKG $FRESH asked for first" \
      "$PANTERA_URL/$ffcurl/dist/$CPKG/$FRESH.zip"
    expect_cooldown_block "$ffcurl: same archive asked for again (nothing was stored)" \
      "$PANTERA_URL/$ffcurl/dist/$CPKG/$FRESH.zip"
    code=$(fetch "$PANTERA_URL/$ffcurl/dist/$CPKG/$OLDV.zip" "$SCRATCH/ff-old.zip")
    if [ "$code" = 200 ] && is_zip "$SCRATCH/ff-old.zip" \
       && [ "$(zip_package "$SCRATCH/ff-old.zip")" = "$CPKG" ]; then
      pass "$ffcurl: dist archive of old $CPKG $OLDV asked for first (200, a zip of $CPKG)"
    else
      fail "$ffcurl: dist archive of old $CPKG $OLDV asked for first: $code, not a zip of $CPKG"
    fi

    # composer install: the real client is the first to ask this proxy.
    if temp_proxy_repo php_proxy ffcomposer; then
      P5="$SCRATCH/project-ff-fresh"
      locked_project "$P5" "$PANTERA_URL/$ffcomposer" "$CPKG" "$FRESH" \
        "$PANTERA_URL/$ffcomposer/dist/$CPKG/$FRESH.zip" "${fresh_ref:-}"
      if COMPOSER_CACHE_DIR="$SCRATCH/composer-ff-cache-1" \
           composer_in "$P5" "$SCRATCH/ff-fresh.log" install --no-progress; then
        fail "$ffcomposer: composer install of a lock file with fresh $CPKG $FRESH succeeded"
      elif grep -q '403' "$SCRATCH/ff-fresh.log"; then
        pass "$ffcomposer: composer install of a lock file with fresh $CPKG $FRESH fails with 403"
      else
        fail "$ffcomposer: composer install of a lock file with fresh $CPKG $FRESH failed without a 403"
        last_lines "$SCRATCH/ff-fresh.log"
      fi
      expect_cooldown_block "$ffcomposer: dist archive of $FRESH after composer (nothing was stored)" \
        "$PANTERA_URL/$ffcomposer/dist/$CPKG/$FRESH.zip"
      P6="$SCRATCH/project-ff-old"
      locked_project "$P6" "$PANTERA_URL/$ffcomposer" "$CPKG" "$OLDV" \
        "$PANTERA_URL/$ffcomposer/dist/$CPKG/$OLDV.zip" "${old_ref:-}"
      if COMPOSER_CACHE_DIR="$SCRATCH/composer-ff-cache-2" \
           composer_in "$P6" "$SCRATCH/ff-old.log" install --no-progress \
         && [ "$(installed_version "$P6" "$CPKG")" = "$OLDV" ]; then
        pass "$ffcomposer: composer install of a lock file with old $CPKG $OLDV installs it"
      else
        fail "$ffcomposer: composer install of a lock file with old $CPKG $OLDV"
        last_lines "$SCRATCH/ff-old.log" 6
      fi
    fi
  fi
fi

# ---------------------------------------------------------------
# Delete what this run published
# ---------------------------------------------------------------
if [ "$RUN_UPLOAD" = 1 ] && [ -n "$PUBLISHED" ]; then
  section "Delete this run's versions from php"
  for v in "$V_JSON" "$V_FILE" "$V_TAG"; do
    if ! printf '%s' "$PUBLISHED" | grep -q "$v"; then continue; fi
    expect_status "DELETE /php/artifacts/$PKG/$v" 204 DELETE "$HOSTED/artifacts/$PKG/$v"
  done
  code=$(fetch "$HOSTED/p2/$PKG.json" "$SCRATCH/p2-after.json")
  listed=$(p2_versions "$SCRATCH/p2-after.json" "$PKG")
  for v in $PUBLISHED; do
    expect_unlisted "deleted $v is gone from p2 of php" "$listed" "$v"
  done
  if printf '%s' "$PUBLISHED" | grep -q "$V_TAG"; then
    q=$(jq -rn --arg q "name:$PKG AND version:$V_TAG" '$q|@uri')
    found="x"
    for i in 1 2 3 4 5 6 7 8 9 10; do
      found=$(api GET "/api/v1/search?q=$q&size=20" | jq -r --arg r php '.items[]? | select(.repo_name == $r) | .version' 2>/dev/null || true)
      printf '%s\n' "$found" | grep -qxF "$V_TAG" || break
      sleep 2
    done
    if printf '%s\n' "$found" | grep -qxF "$V_TAG"; then fail "search still lists the deleted $V_TAG after 20 s"
    else pass "search no longer lists the deleted $V_TAG"; fi
  fi
fi

summary "php"
