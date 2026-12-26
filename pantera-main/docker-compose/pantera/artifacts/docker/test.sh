#!/usr/bin/env bash
# =================================================================
# Docker registries (docker, docker-proxy, docker-group) with the real
# docker client and the Registry v2 API.
#
# Covers:
#   --registry  Registry API with curl: /v2/ asks for credentials (401 with
#               WWW-Authenticate) and answers 200 with them, wrong password
#               401, a push to the proxy or the group is refused with 405
#               UNSUPPORTED, a tags list without credentials 401.
#   --pull      docker login (--password-stdin); small old images pulled
#               through docker_group by tag (also on the prefixed path) and
#               by digest; an image of the second upstream (Elastic).
#   --push      docker build of ./Dockerfile (base image through the group),
#               push to docker_local with a unique tag; tags list, catalog,
#               manifest HEAD and GET with Accept headers, through the
#               local repository and the group; the image is removed
#               locally, pulled back by tag and by digest and run; then its
#               manifest is deleted.
#   --cooldown  docker_proxy and docker_group: a Docker Hub tag whose image
#               was built inside the cooldown window, found upstream now.
#               Its manifest by tag answers 404 MANIFEST_UNKNOWN with
#               X-Pantera-Cooldown: blocked, by digest 403 blocked; once
#               asked for, the tag is gone from tags/list; `docker pull` and
#               `docker manifest inspect` of it fail. An old tag of the same
#               image is listed, its manifest answers 200 and `docker
#               manifest inspect` resolves it. (Images of the candidates are
#               large: the pull of an old image is the --pull section.)
#
# Pantera dates an image by the `created` time of its image config (for a
# multi-arch index, the config of its first image). This script reads the
# same config from Docker Hub for the fresh tag. An old tag is chosen by
# its Docker Hub push time, which is never before `created`.
#
# Prerequisites: the local stack is up; docker with a running daemon that
# may use localhost registries over HTTP; curl, jq, python3, perl. The
# sample repositories docker_local, docker_proxy and docker_group are
# created when missing. Every docker command runs with a temp
# DOCKER_CONFIG and a credential helper that keeps the login in it:
# ~/.docker/config.json and the system keychain are not used.
#
# Usage:
#   ./test.sh                # everything
#   ./test.sh --registry | --pull | --push | --cooldown   (can be combined)
# =================================================================
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
# shellcheck source=../lib/common.sh
. "$SCRIPT_DIR/../lib/common.sh"

RUN_REGISTRY=0; RUN_PULL=0; RUN_PUSH=0; RUN_COOLDOWN=0
if [ $# -eq 0 ]; then RUN_REGISTRY=1; RUN_PULL=1; RUN_PUSH=1; RUN_COOLDOWN=1; fi
for a in "$@"; do
  case "$a" in
    --registry) RUN_REGISTRY=1 ;;
    --pull) RUN_PULL=1 ;;
    --push) RUN_PUSH=1 ;;
    --cooldown) RUN_COOLDOWN=1 ;;
    *) echo "unknown option $a" >&2; exit 2 ;;
  esac
done

need_cmd curl jq python3 perl || summary "docker"
api_login || { fail "cannot sign in to the management API"; summary "docker"; }
ensure_repo docker_local docker_proxy docker_group || summary "docker"

REG="${PANTERA_URL#*://}"; REG="${REG%%/*}"
V2="$PANTERA_URL/v2"
RUN_ID="$(date +%s)"
IMAGE="pantera-ct/hello"
TAG="1.0.$RUN_ID"
ACCEPT='application/vnd.oci.image.index.v1+json, application/vnd.docker.distribution.manifest.list.v2+json, application/vnd.oci.image.manifest.v1+json, application/vnd.docker.distribution.manifest.v2+json'
# Small, old images pulled through the group; the first one is also the base
# image of ./Dockerfile.
SMALL_IMAGES="library/busybox:1.36.1 library/alpine:3.18.12"
# An image of docker.elastic.co, the proxy's other upstream (released 2025).
ELASTIC_IMAGE="beats/filebeat:9.1.2"
# Docker Hub images that publish version tags several times a week; the
# first one with a tag inside the cooldown window is used
# (DOCKER_COOLDOWN_CANDIDATES overrides the list).
CANDIDATES="${DOCKER_COOLDOWN_CANDIDATES:-amazon/aws-cli renovate/renovate n8nio/n8n oven/bun}"
VERSION_TAG='^v?[0-9]+(\.[0-9]+){2,3}$'

# ---------------------------------------------------------------
# docker client: temp config, own credential helper
# ---------------------------------------------------------------
HAVE_DOCKER=0
LOGGED_IN=0
LOCAL_REFS=""
export DOCKER_CONFIG="$SCRATCH/docker"
mkdir -p "$DOCKER_CONFIG/cli-plugins" "$SCRATCH/bin"
cat > "$SCRATCH/bin/docker-credential-pantera-ct" <<'HELPER'
#!/usr/bin/env bash
# Credential helper of the client test: keeps logins in a file of the
# test's own DOCKER_CONFIG, never in the system keychain.
set -euo pipefail
store="${DOCKER_CONFIG:?}/pantera-ct-credentials.json"
[ -f "$store" ] || { umask 077; echo '{}' > "$store"; }
input=$(cat)
python3 -I -c '
import json, os, sys
op, path, data = sys.argv[1], sys.argv[2], sys.argv[3]
with open(path) as f:
    creds = json.load(f)
def save():
    tmp = path + ".tmp"
    with open(os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600), "w") as f:
        json.dump(creds, f)
    os.replace(tmp, path)
if op == "store":
    c = json.loads(data)
    creds[c["ServerURL"]] = {"Username": c["Username"], "Secret": c["Secret"]}
    save()
elif op == "get":
    url = data.strip()
    if url not in creds:
        print("credentials not found in native keychain")
        sys.exit(1)
    print(json.dumps(dict(ServerURL=url, **creds[url])))
elif op == "erase":
    creds.pop(data.strip(), None)
    save()
elif op == "list":
    print(json.dumps({k: v["Username"] for k, v in creds.items()}))
else:
    sys.exit(1)
' "${1:-}" "$store" "$input"
HELPER
chmod 700 "$SCRATCH/bin/docker-credential-pantera-ct"
echo '{"auths": {}, "credsStore": "pantera-ct"}' > "$DOCKER_CONFIG/config.json"
export PATH="$SCRATCH/bin:$PATH"
# BuildKit needs the buildx plugin, which the temp config does not have.
if [ -x "$HOME/.docker/cli-plugins/docker-buildx" ]; then
  ln -s "$HOME/.docker/cli-plugins/docker-buildx" "$DOCKER_CONFIG/cli-plugins/docker-buildx"
else
  export DOCKER_BUILDKIT=0
fi

cleanup() {
  local ref
  if [ "$HAVE_DOCKER" = 1 ]; then
    for ref in $LOCAL_REFS; do docker image rm "$ref" >/dev/null 2>&1 || true; done
    if [ "$LOGGED_IN" = 1 ]; then docker logout "$REG" >/dev/null 2>&1 || true; fi
  fi
  cleanup_scratch
}
trap cleanup EXIT

if command -v docker >/dev/null 2>&1; then
  if docker info > "$SCRATCH/info.log" 2>&1; then
    HAVE_DOCKER=1
  else
    info "docker daemon not reachable with a temp DOCKER_CONFIG (set DOCKER_HOST if it is not the default socket)"
  fi
fi

# ---------------------------------------------------------------
# Helpers
# ---------------------------------------------------------------

# need_docker: true when the docker client and daemon can be used, else one SKIP.
need_docker() {
  if [ "$HAVE_DOCKER" = 1 ]; then return 0; fi
  skip "docker client checks: docker or its daemon is not available"
  return 1
}

# docker_login: logs in once; true when logged in.
docker_login() {
  if [ "$LOGGED_IN" = 1 ]; then return 0; fi
  if printf '%s' "$PANTERA_PASS" | docker login "$REG" -u "$PANTERA_USER" --password-stdin > "$SCRATCH/login.log" 2>&1; then
    LOGGED_IN=1
    pass "docker login $REG with --password-stdin (credentials kept in the temp DOCKER_CONFIG)"
    return 0
  fi
  fail "docker login $REG"; last_lines "$SCRATCH/login.log"
  return 1
}

# with_timeout <secs> <cmd...>
with_timeout() {
  local secs=$1
  shift
  perl -e 'alarm shift; exec @ARGV' "$secs" "$@"
}

last_lines() {
  grep -v -E '^\s*$' "$1" | tail -n "${2:-3}" | while IFS= read -r l; do info "| $l"; done
}

# header_value <header file> <name>: the value of a response header.
header_value() {
  awk -v n="$2" 'BEGIN{n=tolower(n)} {k=tolower($1); sub(/:$/, "", k)} k==n {v=$0; sub(/^[^:]*:[ \t]*/, "", v); gsub(/\r/, "", v); print v}' "$1" 2>/dev/null | tail -1
}

# status_anon <method> <url> [curl args...]: status code without credentials.
status_anon() {
  local method=$1 url=$2
  shift 2
  curl -s -o /dev/null -w '%{http_code}' --max-time 60 -X "$method" "$@" "$url" 2>/dev/null || echo "000"
}

# manifest <GET|HEAD> <url>: asks Pantera for a manifest with the Accept
# header of a docker client. Sets PM_CODE, PM_DIGEST, PM_MARKER (the
# X-Pantera-Cooldown header), PM_ERROR (first Registry error code) and
# PM_BODY (body file).
manifest() {
  local method=$1 url=$2 hdr="$SCRATCH/pm.h"
  PM_BODY="$SCRATCH/pm.json"; : > "$PM_BODY"; : > "$hdr"
  if [ "$method" = HEAD ]; then
    PM_CODE=$(curl -s -I -o /dev/null -D "$hdr" -w '%{http_code}' --max-time 120 \
      -u "$PANTERA_CREDS" -H "Accept: $ACCEPT" "$url" 2>/dev/null || echo "000")
  else
    PM_CODE=$(curl -s -o "$PM_BODY" -D "$hdr" -w '%{http_code}' --max-time 120 \
      -u "$PANTERA_CREDS" -H "Accept: $ACCEPT" "$url" 2>/dev/null || echo "000")
  fi
  PM_DIGEST=$(header_value "$hdr" docker-content-digest)
  PM_MARKER=$(header_value "$hdr" x-pantera-cooldown)
  PM_ERROR=$(jq -r '.errors[0].code // empty' "$PM_BODY" 2>/dev/null || true)
}

# expect_manifest <label> <GET|HEAD> <url> [digest]: 200, with that digest when given.
expect_manifest() {
  manifest "$2" "$3"
  if [ "$PM_CODE" != 200 ]; then
    fail "$1: expected 200, got $PM_CODE${PM_ERROR:+ $PM_ERROR}${PM_MARKER:+ (X-Pantera-Cooldown: $PM_MARKER)}"
  elif [ -n "${4:-}" ] && [ "$PM_DIGEST" != "$4" ]; then
    fail "$1: digest ${PM_DIGEST:-none}, expected $4"
  else
    pass "$1 (200${PM_DIGEST:+, ${PM_DIGEST:0:19}...})"
  fi
}

# expect_tag_blocked <label> <url>: the documented refusal of a manifest by
# tag: 404 MANIFEST_UNKNOWN with X-Pantera-Cooldown: blocked.
expect_tag_blocked() {
  manifest GET "$2"
  if [ "$PM_CODE" = 404 ] && [ "$PM_MARKER" = blocked ] && [ "$PM_ERROR" = MANIFEST_UNKNOWN ]; then
    pass "$1 (404 MANIFEST_UNKNOWN, X-Pantera-Cooldown: blocked)"
  else
    fail "$1: expected 404 MANIFEST_UNKNOWN with X-Pantera-Cooldown: blocked, got $PM_CODE ${PM_ERROR:-} ${PM_MARKER:-}"
  fi
}

# tags_of <url> <file>: fetches a tags list; its status.
tags_of() { fetch "$1" "$2"; }

# tag_listed <file> <tag>: the tags list holds exactly that tag.
tag_listed() { jq -e --arg t "$2" '(.tags // []) | index($t) != null' "$1" >/dev/null 2>&1; }

# hub_tags <repo> <page>: "pushed<TAB>tag" of the version tags on one page of
# the Docker Hub tags API, newest push first.
hub_tags() {
  upstream "https://hub.docker.com/v2/repositories/$1/tags?page_size=100&ordering=last_updated&page=$2" \
    | jq -r --arg re "$VERSION_TAG" '.results[]? | select(.tag_last_pushed != null) | select(.name | test($re))
        | "\(.tag_last_pushed)\t\(.name)"' 2>/dev/null || true
}

# hub_pushed <repo> <tag>: the Docker Hub push time of a tag.
hub_pushed() {
  upstream "https://hub.docker.com/v2/repositories/$1/tags/$2" | jq -r '.tag_last_pushed // empty' 2>/dev/null || true
}

# hub_image <repo> <tag>: reads the tag from Docker Hub as Pantera dates it.
# Sets HUB_DIGEST (digest of the tag's manifest or index) and HUB_CREATED
# (created time of the config of the image, or of the first image of an
# index). False when it cannot be read.
hub_image() {
  local repo=$1 tag=$2 token hdr="$SCRATCH/hub.h" body="$SCRATCH/hub.json" first cfg
  HUB_DIGEST=""; HUB_CREATED=""
  token=$(upstream "https://auth.docker.io/token?service=registry.docker.io&scope=repository:$repo:pull" | jq -r '.token // empty' 2>/dev/null || true)
  [ -n "$token" ] || return 1
  curl -s --max-time 60 -D "$hdr" -o "$body" -H "Authorization: Bearer $token" -H "Accept: $ACCEPT" \
    "https://registry-1.docker.io/v2/$repo/manifests/$tag" 2>/dev/null || return 1
  HUB_DIGEST=$(header_value "$hdr" docker-content-digest)
  first=$(jq -r '.manifests[0].digest // empty' "$body" 2>/dev/null || true)
  if [ -n "$first" ]; then
    curl -s --max-time 60 -o "$body" -H "Authorization: Bearer $token" -H "Accept: $ACCEPT" \
      "https://registry-1.docker.io/v2/$repo/manifests/$first" 2>/dev/null || return 1
  fi
  cfg=$(jq -r '.config.digest // empty' "$body" 2>/dev/null || true)
  [ -n "$cfg" ] || return 1
  HUB_CREATED=$(curl -sL --max-time 60 -H "Authorization: Bearer $token" \
    "https://registry-1.docker.io/v2/$repo/blobs/$cfg" 2>/dev/null | jq -r '.created // empty' 2>/dev/null || true)
  [ -n "$HUB_DIGEST" ] && [ -n "$HUB_CREATED" ]
}

# pull <ref> <log>: docker pull with a time limit; its exit code.
pull() {
  with_timeout 300 docker pull "$1" > "$2" 2>&1
}

# forget <ref>: removes a local image of this test, so the next pull fetches it.
forget() {
  docker image rm "$1" >/dev/null 2>&1 || true
  case " $LOCAL_REFS " in *" $1 "*) ;; *) LOCAL_REFS="$LOCAL_REFS $1" ;; esac
}

# ---------------------------------------------------------------
# Registry API
# ---------------------------------------------------------------
if [ "$RUN_REGISTRY" = 1 ]; then
  section "Registry API (curl)"
  hdr="$SCRATCH/ping.h"
  code=$(curl -s -o /dev/null -D "$hdr" -w '%{http_code}' --max-time 30 "$V2/" 2>/dev/null || echo 000)
  www=$(header_value "$hdr" www-authenticate)
  if [ "$code" = 401 ] && [ -n "$www" ]; then pass "/v2/ without credentials asks for them (401, WWW-Authenticate: $www)"
  else fail "/v2/ without credentials: expected 401 with WWW-Authenticate, got $code '${www}'"; fi
  expect_status "/v2/ with credentials" 200 GET "$V2/"
  code=$(status_anon GET "$V2/" -u "$PANTERA_USER:wrong-$RUN_ID")
  if [ "$code" = 401 ]; then pass "/v2/ with a wrong password (401)"; else fail "/v2/ with a wrong password: expected 401, got $code"; fi
  for repo in docker_proxy docker_group; do
    code=$(curl -s -o "$SCRATCH/up.json" -w '%{http_code}' --max-time 30 -u "$PANTERA_CREDS" -X POST \
      "$V2/$repo/$IMAGE/blobs/uploads/" 2>/dev/null || echo 000)
    err=$(jq -r '.errors[0].code // empty' "$SCRATCH/up.json" 2>/dev/null || true)
    if [ "$code" = 405 ] && [ "$err" = UNSUPPORTED ]; then pass "push to $repo is refused (405 UNSUPPORTED)"
    else fail "push to $repo: expected 405 UNSUPPORTED, got $code ${err}"; fi
  done
  code=$(status_anon GET "$V2/docker_group/library/busybox/tags/list")
  if [ "$code" = 401 ]; then pass "tags list without credentials (401)"; else fail "tags list without credentials: expected 401, got $code"; fi
fi

# ---------------------------------------------------------------
# Pull small old images through the group
# ---------------------------------------------------------------
if [ "$RUN_PULL" = 1 ]; then
  section "docker pull through docker_group"
  if need_docker && docker_login; then
    window=$(cooldown_window_secs docker_proxy); window=${window:-0}
    first=1
    for img in $SMALL_IMAGES; do
      repo=${img%%:*}; tag=${img#*:}
      pushed=$(hub_pushed "$repo" "$tag")
      if [ "$window" -gt 0 ] && [ -n "$pushed" ] && ! old_enough "$pushed" "$window"; then
        skip "$img was pushed to Docker Hub $(age_of "$pushed") ago, inside the cooldown window: pick an older tag"
        continue
      fi
      if [ "$first" = 1 ]; then ref="$REG/docker_group/$img"; else ref="$REG/$PANTERA_PREFIX/docker_group/$img"; fi
      forget "$ref"
      if pull "$ref" "$SCRATCH/pull.log" && docker image inspect "$ref" >/dev/null 2>&1; then
        pass "docker pull $ref${pushed:+ (pushed $(age_of "$pushed") ago)}"
      else
        fail "docker pull $ref"; last_lines "$SCRATCH/pull.log"
      fi
      if [ "$first" = 1 ]; then
        # The same image by digest, as Pantera reports it for the tag.
        manifest HEAD "$V2/docker_group/$repo/manifests/$tag"
        if [ "$PM_CODE" = 200 ] && [ -n "$PM_DIGEST" ]; then
          dref="$REG/docker_group/$repo@$PM_DIGEST"
          forget "$dref"
          if pull "$dref" "$SCRATCH/pull.log"; then pass "docker pull by digest $repo@${PM_DIGEST:0:19}..."
          else fail "docker pull $dref"; last_lines "$SCRATCH/pull.log"; fi
        else
          fail "manifest HEAD of $img through docker_group: $PM_CODE, digest '${PM_DIGEST}'"
        fi
      fi
      first=0
    done
  fi
  # The proxy's other upstream: an image only docker.elastic.co has.
  expect_manifest "manifest of $ELASTIC_IMAGE (docker.elastic.co) through docker_group" GET \
    "$V2/docker_group/${ELASTIC_IMAGE%%:*}/manifests/${ELASTIC_IMAGE#*:}"
fi

# ---------------------------------------------------------------
# Build, push, pull back, delete
# ---------------------------------------------------------------
if [ "$RUN_PUSH" = 1 ]; then
  section "docker build / push to docker_local"
  if need_docker && docker_login; then
    ref="$REG/docker_local/$IMAGE:$TAG"
    base="$REG/docker_group/${SMALL_IMAGES%% *}"
    LOCAL_REFS="$LOCAL_REFS $ref $base"
    DIGEST=""
    if docker build -q --build-arg "BASE_IMAGE=$base" --build-arg "BUILD_ID=$RUN_ID" \
        -t "$ref" -f "$SCRIPT_DIR/Dockerfile" "$SCRIPT_DIR" > "$SCRATCH/build.log" 2>&1; then
      pass "docker build of ./Dockerfile (base $base)"
      if docker push "$ref" > "$SCRATCH/push.log" 2>&1; then
        DIGEST=$(grep -o 'digest: sha256:[0-9a-f]*' "$SCRATCH/push.log" | tail -1 | sed 's/^digest: //')
        pass "docker push $ref (${DIGEST:0:19}...)"
      else
        fail "docker push $ref"; last_lines "$SCRATCH/push.log"
      fi
    else
      fail "docker build"; last_lines "$SCRATCH/build.log" 5
    fi

    if [ -n "$DIGEST" ]; then
      for repo in docker_local docker_group; do
        code=$(tags_of "$V2/$repo/$IMAGE/tags/list" "$SCRATCH/tags.json")
        if [ "$code" = 200 ] && tag_listed "$SCRATCH/tags.json" "$TAG"; then pass "tags list of $IMAGE through $repo has $TAG"
        else fail "tags list of $IMAGE through $repo: status $code, $TAG missing"; fi
        expect_manifest "manifest HEAD $IMAGE:$TAG through $repo" HEAD "$V2/$repo/$IMAGE/manifests/$TAG" "$DIGEST"
      done
      expect_manifest "manifest GET $IMAGE by digest through docker_local" GET "$V2/docker_local/$IMAGE/manifests/$DIGEST" "$DIGEST"
      sum="sha256:$(shasum -a 256 "$PM_BODY" | awk '{print $1}')"
      if [ "$sum" = "$DIGEST" ]; then pass "manifest body hashes to its digest"
      else fail "manifest body hashes to $sum, not $DIGEST"; fi
      code=$(fetch "$V2/docker_local/_catalog" "$SCRATCH/catalog.json")
      if [ "$code" = 200 ] && jq -e --arg n "docker_local/$IMAGE" '(.repositories // []) | index($n) != null' "$SCRATCH/catalog.json" >/dev/null 2>&1; then
        pass "catalog of docker_local lists docker_local/$IMAGE"
      else
        fail "catalog of docker_local: status $code, docker_local/$IMAGE missing"
      fi
      code=$(status_anon GET "$V2/docker_local/$IMAGE/manifests/$TAG")
      if [ "$code" = 401 ]; then pass "manifest without credentials (401)"; else fail "manifest without credentials: expected 401, got $code"; fi

      # Pull it back: by tag, by digest, through the group, and run it.
      forget "$ref"
      if pull "$ref" "$SCRATCH/pull.log"; then pass "docker pull $ref (removed locally first)"
      else fail "docker pull $ref"; last_lines "$SCRATCH/pull.log"; fi
      dref="$REG/docker_local/$IMAGE@$DIGEST"
      forget "$dref"
      if pull "$dref" "$SCRATCH/pull.log"; then pass "docker pull by digest $IMAGE@${DIGEST:0:19}..."
      else fail "docker pull $dref"; last_lines "$SCRATCH/pull.log"; fi
      gref="$REG/docker_group/$IMAGE:$TAG"
      forget "$gref"
      if pull "$gref" "$SCRATCH/pull.log"; then pass "docker pull $gref (pushed seconds ago, served through the group at once)"
      else fail "docker pull $gref"; last_lines "$SCRATCH/pull.log"; fi
      out=$(docker run --rm "$dref" 2>&1 || true)
      if [ "$out" = "$RUN_ID" ]; then pass "docker run of the pulled image prints its build id"
      else fail "docker run of $dref printed: $out"; fi

      # Remove what this run pushed.
      code=$(http_status DELETE "$V2/docker_local/$IMAGE/manifests/$DIGEST")
      if [ "$code" = 202 ]; then pass "delete of the pushed manifest (202)"; else fail "delete of $IMAGE@$DIGEST: expected 202, got $code"; fi
      manifest HEAD "$V2/docker_local/$IMAGE/manifests/$TAG"
      if [ "$PM_CODE" = 404 ]; then pass "the deleted tag answers 404"; else fail "the deleted tag answers $PM_CODE"; fi
    fi
  fi
fi

# ---------------------------------------------------------------
# Cooldown
# ---------------------------------------------------------------
if [ "$RUN_COOLDOWN" = 1 ]; then
  section "Cooldown (docker_proxy, docker_group)"
  if cooldown_start docker_proxy; then
    CREPO=""; FRESH=""; FRESH_CREATED=""; FRESH_DIGEST=""; OLDT=""; OLDT_PUSHED=""; ages=""
    for cand in $CANDIDATES; do
      hub_tags "$cand" 1 > "$SCRATCH/hub1.tsv"
      if [ ! -s "$SCRATCH/hub1.tsv" ]; then ages="$ages $cand (no answer from Docker Hub);"; continue; fi
      ages="$ages $cand $(head -1 "$SCRATCH/hub1.tsv" | cut -f2) pushed $(age_of "$(head -1 "$SCRATCH/hub1.tsv" | cut -f1)") ago;"
      # Fresh: the newest version tags pushed inside the window, dated by their image config.
      f=""; fc=""; fd=""; tries=0
      while IFS="$(printf '\t')" read -r pushed tag; do
        fresh_in_window "$pushed" "$COOLDOWN_WINDOW" || break
        tries=$((tries + 1)); [ "$tries" -le 3 ] || break
        if hub_image "$cand" "$tag" && fresh_in_window "$HUB_CREATED" "$COOLDOWN_WINDOW"; then
          f=$tag; fc=$HUB_CREATED; fd=$HUB_DIGEST; break
        fi
        [ -z "$HUB_CREATED" ] || ages="$ages $cand:$tag built $(age_of "$HUB_CREATED") ago;"
      done < "$SCRATCH/hub1.tsv"
      [ -n "$f" ] || continue
      cp "$SCRATCH/hub1.tsv" "$SCRATCH/hub-fresh.tsv"
      # Old: the newest version tag pushed before the window (built before its push).
      o=""; op=""; page=1
      while [ -z "$o" ] && [ "$page" -le 15 ]; do
        [ "$page" = 1 ] || hub_tags "$cand" "$page" > "$SCRATCH/hub1.tsv"
        [ -s "$SCRATCH/hub1.tsv" ] || break
        while IFS="$(printf '\t')" read -r pushed tag; do
          if old_enough "$pushed" "$COOLDOWN_WINDOW"; then o=$tag; op=$pushed; break; fi
        done < "$SCRATCH/hub1.tsv"
        page=$((page + 1))
      done
      if [ -n "$o" ]; then
        CREPO=$cand; FRESH=$f; FRESH_CREATED=$fc; FRESH_DIGEST=$fd; OLDT=$o; OLDT_PUSHED=$op
        break
      fi
      ages="$ages $cand (no tag older than the window in 15 pages);"
    done

    if [ -z "$CREPO" ]; then
      skip "no candidate has a version tag built inside the window on Docker Hub:$ages"
    else
      info "image $CREPO: fresh tag $FRESH (built $FRESH_CREATED, $(age_of "$FRESH_CREATED") ago, ${FRESH_DIGEST:0:19}...), old tag $OLDT (pushed $OLDT_PUSHED, $(age_of "$OLDT_PUSHED") ago)"

      # (b) The fresh image asked for by tag and by digest.
      for repo in docker_proxy docker_group; do
        expect_tag_blocked "manifest of $CREPO:$FRESH by tag through $repo" "$V2/$repo/$CREPO/manifests/$FRESH"
        expect_cooldown_block "manifest of $CREPO@${FRESH_DIGEST:0:19}... by digest through $repo" \
          "$V2/$repo/$CREPO/manifests/$FRESH_DIGEST" -H "Accept: $ACCEPT"
      done

      # (c) The old image.
      for repo in docker_proxy docker_group; do
        expect_manifest "manifest of $CREPO:$OLDT by tag through $repo" GET "$V2/$repo/$CREPO/manifests/$OLDT"
        expect_manifest "manifest HEAD of $CREPO:$OLDT through $repo" HEAD "$V2/$repo/$CREPO/manifests/$OLDT"
      done

      # (a) tags/list: a tag pulled through the proxy is dated; one inside the
      # window is left out. Tags nobody pulled have no date yet and stay.
      for repo in docker_proxy docker_group; do
        code=$(tags_of "$V2/$repo/$CREPO/tags/list" "$SCRATCH/cd-tags.json")
        if [ "$code" != 200 ]; then fail "tags list of $CREPO through $repo: $code"; continue; fi
        if tag_listed "$SCRATCH/cd-tags.json" "$FRESH"; then fail "fresh tag $FRESH is in the tags list through $repo"
        else pass "fresh tag $FRESH is not in the tags list through $repo"; fi
        if tag_listed "$SCRATCH/cd-tags.json" "$OLDT"; then pass "old tag $OLDT is in the tags list through $repo"
        else fail "old tag $OLDT is not in the tags list through $repo"; fi
      done
      in_window=0; still=0
      while IFS="$(printf '\t')" read -r pushed tag; do
        fresh_in_window "$pushed" "$COOLDOWN_WINDOW" || break
        in_window=$((in_window + 1))
        if tag_listed "$SCRATCH/cd-tags.json" "$tag"; then still=$((still + 1)); fi
      done < "$SCRATCH/hub-fresh.tsv"
      info "$still of the $in_window version tags pushed inside the window are still listed through docker_group:"
      info "a tag is dated only once it is pulled through the proxy (documented); until then it stays listed"

      # (d) The real client.
      if need_docker && docker_login; then
        fref="$REG/docker_group/$CREPO:$FRESH"
        forget "$fref"
        start=$(date +%s)
        if pull "$fref" "$SCRATCH/cd-pull.log"; then
          fail "docker pull $fref succeeded: an image inside the window was served"
        else
          took=$(($(date +%s) - start))
          why=$(grep -i -E 'error|denied|forbidden|unknown|not found' "$SCRATCH/cd-pull.log" | tail -1 \
            | awk '{ if (length($0) > 150) print substr($0, 1, 50) " ... " substr($0, length($0) - 94); else print }')
          if [ "$took" -lt 120 ]; then pass "docker pull $fref fails in ${took}s"
          else fail "docker pull $fref failed only after ${took}s"; fi
          info "| ${why:-no error line}"
        fi
        if docker image inspect "$fref" >/dev/null 2>&1; then fail "the fresh image is in the local image store after the refused pull"; fi
        if with_timeout 120 docker manifest inspect --insecure "$fref" > "$SCRATCH/cd-inspect.log" 2>&1; then
          fail "docker manifest inspect $fref resolves the fresh tag"
        else
          pass "docker manifest inspect $fref fails: $(grep -v -E '^\s*$' "$SCRATCH/cd-inspect.log" | tail -1 | cut -c1-120)"
        fi
        oref="$REG/docker_group/$CREPO:$OLDT"
        if with_timeout 120 docker manifest inspect --insecure "$oref" > "$SCRATCH/cd-inspect.log" 2>&1 \
            && jq -e '.schemaVersion == 2' "$SCRATCH/cd-inspect.log" >/dev/null 2>&1; then
          pass "docker manifest inspect $oref resolves the old tag"
        else
          fail "docker manifest inspect $oref"; last_lines "$SCRATCH/cd-inspect.log"
        fi
      fi
    fi
  fi
fi

summary "docker"
