#!/usr/bin/env bash
# =================================================================
# Go client test against the running local stack (real `go`).
#
# Covers:
#   --publish   example.com/hello (the sample module in this folder) is
#               packaged and uploaded with a unique version per run to the
#               hosted repo `go`; `go mod download`, `go get`, `go mod verify`
#               and a program that uses it work at once through go_group;
#               immutability (409) and delete
#   --proxy     old upstream modules download through go_proxy and go_group
#   --auth      no credentials -> 401 (HTTP and the go command)
#   --cooldown  on go_proxy and go_group: a module version tagged in the last
#               days (found upstream right now) is missing from @v/list and
#               @latest, its .info/.mod/.zip answer 403 "blocked" and
#               `go mod download` / `go get` of it fail; an older version of
#               the same module is listed and downloads
# No flag = everything. This script replaces publish-module.sh and
# test-proxy.sh.
#
# Prerequisites: the local stack is up; go, curl, jq, python3, zip installed.
# Repositories (created from ../../repo/*.yaml when missing): go, go_proxy,
# go_group.
#
# How the go command reaches Pantera: the go command sends credentials over
# https only. When it trusts the certificate of $PANTERA_HTTPS_URL
# (default https://localhost:8443; on Linux point SSL_CERT_FILE at
# ../../nginx/ssl/nginx.crt, macOS needs the certificate in the keychain,
# and this script never changes that) the script uses it, with a temp NETRC.
# Otherwise it starts a small local forwarder in the temp dir that adds the
# login and passes the requests to $PANTERA_URL over plain http; the go
# command talks to the forwarder without credentials. Say which is used.
# GOPATH, GOMODCACHE, GOCACHE and NETRC are temp; ~/.netrc and the go env
# file are not touched.
#
# Usage: ./test.sh [--publish] [--proxy] [--auth] [--cooldown]
# =================================================================
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
. "$HERE/../lib/common.sh"

SECTIONS=" $* "
want() { [ "$SECTIONS" = "  " ] || case "$SECTIONS" in *" --$1 "*) return 0 ;; *) return 1 ;; esac; }

RUN_ID="$(date +%s)"
MODULE="example.com/hello"
VERSION="v1.0.$RUN_ID"
PANTERA_HTTPS_URL="${PANTERA_HTTPS_URL:-https://localhost:8443}"
FORWARDER_PID=""

api_login

echo "Go client test ($PANTERA_URL)"
if ! need_cmd go curl jq python3 zip; then summary go; fi
ensure_repo go go_proxy go_group

stop_forwarder() {
  if [ -n "$FORWARDER_PID" ]; then
    kill "$FORWARDER_PID" 2>/dev/null || true
    wait "$FORWARDER_PID" 2>/dev/null || true
    FORWARDER_PID=""
  fi
}
cleanup_go() {
  stop_forwarder
  chmod -R u+w "$SCRATCH" 2>/dev/null || true
  cleanup_scratch
}
trap cleanup_go EXIT

# The go environment of this run: nothing outside the temp dir.
export GO111MODULE=on
export GOPATH="$SCRATCH/gopath" GOMODCACHE="$SCRATCH/gomodcache" GOCACHE="$SCRATCH/gocache"
export GOFLAGS=-modcacherw
export GOTOOLCHAIN=local
export GONOSUMDB="example.com"
export GOENV="$SCRATCH/goenv"
unset GOPRIVATE GONOPROXY GOINSECURE GOAUTH 2>/dev/null || true
export NETRC="$SCRATCH/netrc"
{
  printf 'machine localhost login %s password %s\n' "$PANTERA_USER" "$PANTERA_PASS"
  printf 'machine localhost:8443 login %s password %s\n' "$PANTERA_USER" "$PANTERA_PASS"
} > "$NETRC"
chmod 600 "$NETRC"

# ---------------------------------------------------------------
# How the go command reaches Pantera
# ---------------------------------------------------------------
PROBE="$SCRATCH/probe"
mkdir -p "$PROBE"
(cd "$PROBE" && go mod init probe >/dev/null 2>&1)

GO_VIA=""
GO_BASE=""
if (cd "$PROBE" && GOPROXY="$PANTERA_HTTPS_URL/go_group" go list -m -versions rsc.io/quote >/dev/null 2>&1); then
  GO_VIA=https
  GO_BASE="$PANTERA_HTTPS_URL"
  info "go talks to $PANTERA_HTTPS_URL with credentials from a temp NETRC"
else
  cat > "$SCRATCH/forwarder.py" <<'PY'
# Adds the Basic login to every request and passes it on, for the go command
# that does not send credentials over plain http. Args: backend-url login port-file
import base64, http.client, http.server, socketserver, sys, urllib.parse

backend = urllib.parse.urlsplit(sys.argv[1])
auth = "Basic " + base64.b64encode(sys.argv[2].encode()).decode()
HOP = {"connection", "keep-alive", "transfer-encoding", "te", "trailer", "upgrade",
       "proxy-authorization", "proxy-authenticate", "host", "authorization", "content-length"}

class Handler(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.0"
    def do_GET(self):
        conn = http.client.HTTPConnection(backend.hostname, backend.port or 80, timeout=300)
        try:
            conn.request("GET", self.path, headers={"Authorization": auth, "Accept-Encoding": "identity"})
            res = conn.getresponse()
            body = res.read()
            self.send_response(res.status)
            for k, v in res.getheaders():
                if k.lower() not in HOP:
                    self.send_header(k, v)
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
        except Exception as err:
            self.send_error(502, str(err))
        finally:
            conn.close()
    do_HEAD = do_GET
    def log_message(self, *a):
        pass

class Server(http.server.ThreadingHTTPServer):
    def server_bind(self):  # skip the reverse lookup of the bound address
        socketserver.TCPServer.server_bind(self)
        self.server_name, self.server_port = "localhost", self.server_address[1]

srv = Server(("127.0.0.1", 0), Handler)
open(sys.argv[3], "w").write(str(srv.server_address[1]))
srv.serve_forever()
PY
  python3 -I "$SCRATCH/forwarder.py" "$PANTERA_URL" "$PANTERA_CREDS" "$SCRATCH/forwarder.port" >/dev/null 2>&1 &
  FORWARDER_PID=$!
  for _ in 1 2 3 4 5 6 7 8 9 10; do [ -s "$SCRATCH/forwarder.port" ] && break; sleep 0.5; done
  if [ ! -s "$SCRATCH/forwarder.port" ]; then
    fail "the local forwarder did not start"
    summary go
  fi
  GO_VIA=forwarder
  GO_BASE="http://127.0.0.1:$(cat "$SCRATCH/forwarder.port")"
  info "the certificate of $PANTERA_HTTPS_URL is not trusted by go here: go talks to a local forwarder ($GO_BASE) that adds the login and passes requests to $PANTERA_URL"
fi

# gonew <name>: a new empty module in a temp dir; prints the dir.
gonew() {
  local d="$SCRATCH/mod-$1"
  rm -rf "$d"
  mkdir -p "$d"
  (cd "$d" && go mod init "example.com/consumer-$1" >/dev/null 2>&1)
  echo "$d"
}

# goin <dir> <repo> <go args...>: the go command in <dir> with GOPROXY at <repo>.
goin() {
  local dir=$1 repo=$2
  shift 2
  (cd "$dir" && GOPROXY="$GO_BASE/$repo" go "$@")
}

# line_present / line_absent <label> <text> <line>: whole-line match.
line_present() { if printf '%s\n' "$2" | grep -qxF -- "$3"; then pass "$1"; else fail "$1: '$3' is not listed"; fi; }
line_absent() { if printf '%s\n' "$2" | grep -qxF -- "$3"; then fail "$1: '$3' is listed"; else pass "$1"; fi; }

# ---------------------------------------------------------------
# Publish the sample module, resolve it through the group at once
# ---------------------------------------------------------------
if want publish; then
  section "Publish $MODULE@$VERSION to go, resolve through go_group"
  stage="$SCRATCH/stage"
  rm -rf "$stage"
  mkdir -p "$stage/$MODULE@$VERSION"
  (cd "$HERE/$MODULE" && tar cf - --exclude=.git .) | tar xf - -C "$stage/$MODULE@$VERSION"
  # zip -D: no directory entries, or `go mod verify` fails for consumers.
  (cd "$stage" && zip -qrD "$VERSION.zip" "$MODULE@$VERSION")
  cp "$HERE/$MODULE/go.mod" "$stage/$VERSION.mod"
  printf '{"Version":"%s","Time":"%s"}\n' "$VERSION" "$(date -u +%Y-%m-%dT%H:%M:%SZ)" > "$stage/$VERSION.info"

  base="$PANTERA_URL/go/$MODULE/@v"
  # .info and .mod first, .zip last (the zip adds the version to @v/list)
  for f in info mod zip; do
    expect_status "upload of $VERSION.$f" 201 PUT "$base/$VERSION.$f" --data-binary "@$stage/$VERSION.$f"
  done
  hosted=$(curl -s -u "$PANTERA_CREDS" "$base/list" || true)
  line_present "go @v/list lists $VERSION" "$hosted" "$VERSION"
  group=$(curl -s -u "$PANTERA_CREDS" "$PANTERA_URL/go_group/$MODULE/@v/list" || true)
  line_present "go_group @v/list lists $VERSION at once" "$group" "$VERSION"
  expect_status "go_group serves $VERSION.info" 200 GET "$PANTERA_URL/go_group/$MODULE/@v/$VERSION.info"

  d=$(gonew pub)
  if goin "$d" go_group mod download -json "$MODULE@$VERSION" >"$SCRATCH/dl.json" 2>"$SCRATCH/dl.err"; then
    pass "go mod download $MODULE@$VERSION through go_group"
  else
    fail "go mod download $MODULE@$VERSION through go_group"
    tail -5 "$SCRATCH/dl.err" | sed 's/^/       /'
  fi
  if goin "$d" go_group list -m -versions "$MODULE" 2>"$SCRATCH/lm.err" | grep -qF "$VERSION"; then
    pass "go list -m -versions $MODULE through go_group shows $VERSION"
  else
    fail "go list -m -versions $MODULE through go_group does not show $VERSION"
    tail -5 "$SCRATCH/lm.err" | sed 's/^/       /'
  fi
  if goin "$d" go_group get "$MODULE@$VERSION" >"$SCRATCH/get.log" 2>&1; then
    pass "go get $MODULE@$VERSION through go_group"
    if (cd "$d" && GOPROXY="$GO_BASE/go_group" go mod verify >"$SCRATCH/verify.log" 2>&1); then
      pass "go mod verify (the zip is as Go expects)"
    else
      fail "go mod verify"
      tail -5 "$SCRATCH/verify.log" | sed 's/^/       /'
    fi
    cat > "$d/main.go" <<'GO'
package main

import (
	"fmt"

	"example.com/hello"
)

func main() { fmt.Println(hello.Greet("pantera")) }
GO
    if out=$(cd "$d" && GOPROXY="$GO_BASE/go_group" go run . 2>&1) && [ "$out" = "Hello, pantera!" ]; then
      pass "a program built against the module prints \"$out\""
    else
      fail "a program built against the module: $out"
    fi
  else
    fail "go get $MODULE@$VERSION through go_group"
    tail -5 "$SCRATCH/get.log" | sed 's/^/       /'
  fi

  # Versions are immutable: a different .zip for a stored version is refused.
  expect_status "a different .zip for $VERSION is refused" 409 PUT "$base/$VERSION.zip" --data-binary "not the same bytes"
  for f in info mod zip; do
    expect_status "delete of $VERSION.$f" 204 DELETE "$base/$VERSION.$f"
  done
  hosted=$(curl -s -u "$PANTERA_CREDS" "$base/list" || true)
  line_absent "go @v/list no longer lists $VERSION" "$hosted" "$VERSION"
fi

# ---------------------------------------------------------------
# Old upstream modules
# ---------------------------------------------------------------
if want proxy; then
  section "Old upstream modules through go_proxy and go_group"
  for repo in go_proxy go_group; do
    d=$(gonew "old-$repo")
    for m in github.com/google/uuid@v1.6.0 github.com/pkg/errors@v0.9.1 golang.org/x/sync@v0.12.0; do
      if goin "$d" "$repo" mod download -json "$m" >"$SCRATCH/old.json" 2>"$SCRATCH/old.err" \
          && [ -s "$(jq -r '.Zip // empty' "$SCRATCH/old.json")" ]; then
        pass "$repo: go mod download $m"
      else
        fail "$repo: go mod download $m"
        tail -4 "$SCRATCH/old.err" | sed 's/^/       /'
      fi
    done
    cat > "$d/main.go" <<'GO'
package main

import (
	"fmt"

	"github.com/google/uuid"
)

func main() { fmt.Println(uuid.NewString()) }
GO
    if goin "$d" "$repo" get github.com/google/uuid@v1.6.0 >"$SCRATCH/get.log" 2>&1 \
        && out=$(goin "$d" "$repo" run . 2>&1) && [ ${#out} -eq 36 ]; then
      pass "$repo: go get and go run of a program that uses github.com/google/uuid"
    else
      fail "$repo: go get / go run of a program that uses github.com/google/uuid"
      tail -5 "$SCRATCH/get.log" | sed 's/^/       /'
    fi
  done
  expect_status "go_proxy holds uuid v1.6.0 after the downloads" 200 GET "$PANTERA_URL/go_proxy/github.com/google/uuid/@v/v1.6.0.zip"
  list=$(curl -s -u "$PANTERA_CREDS" "$PANTERA_URL/go_group/github.com/google/uuid/@v/list" || true)
  line_present "go_group @v/list of uuid lists v1.6.0" "$list" "v1.6.0"
fi

# ---------------------------------------------------------------
# No credentials
# ---------------------------------------------------------------
if want auth; then
  section "No credentials"
  for repo in go_group go_proxy; do
    code=$(curl -s -o /dev/null -w '%{http_code}' --max-time 30 "$PANTERA_URL/$repo/github.com/google/uuid/@v/list" || echo 000)
    if [ "$code" = 401 ]; then pass "GET @v/list from $repo without credentials (401)"; else fail "GET @v/list from $repo without credentials: expected 401, got $code"; fi
  done
  code=$(curl -s -o /dev/null -w '%{http_code}' --max-time 30 -X PUT --data-binary x "$PANTERA_URL/go/example.com/hello/@v/v0.0.0.info" || echo 000)
  if [ "$code" = 401 ]; then pass "PUT to go without credentials (401)"; else fail "PUT to go without credentials: expected 401, got $code"; fi
  code=$(curl -s -o /dev/null -w '%{http_code}' --max-time 30 -u "$PANTERA_USER:wrong-$RUN_ID" "$PANTERA_URL/go_group/github.com/google/uuid/@v/list" || echo 000)
  if [ "$code" = 401 ]; then pass "GET with a wrong password (401)"; else fail "GET with a wrong password: expected 401, got $code"; fi
  # The go command straight at Pantera over plain http sends no credentials.
  d=$(gonew nocreds)
  if (cd "$d" && GOMODCACHE="$SCRATCH/gomodcache-nocreds" GOPROXY="$PANTERA_URL/go_group" go mod download github.com/google/uuid@v1.6.0) >"$SCRATCH/nocreds.log" 2>&1; then
    fail "the go command without credentials downloaded a module"
  elif grep -q '401' "$SCRATCH/nocreds.log"; then
    pass "the go command without credentials fails with 401"
  else
    fail "the go command without credentials failed, but not with 401"
    tail -4 "$SCRATCH/nocreds.log" | sed 's/^/       /'
  fi
fi

# ---------------------------------------------------------------
# Cooldown
# ---------------------------------------------------------------

# Modules that tag very often (the AWS SDK tags every service module at each release).
CANDIDATES="github.com/aws/aws-sdk-go-v2/service/s3 github.com/aws/aws-sdk-go-v2/service/sqs github.com/aws/aws-sdk-go-v2/service/dynamodb github.com/aws/aws-sdk-go-v2/service/ec2 github.com/aws/aws-sdk-go-v2/service/iam github.com/aws/aws-sdk-go-v2 github.com/aws/aws-sdk-go google.golang.org/api"
UPSTREAM_PROXY="https://proxy.golang.org"

# Pantera judges a Go version by the Time of the upstream's <version>.info
# (pantera-main publishdate/sources/GoProxySource); so does this script.
# find_versions <module> <window>: sets FRESH_V, FRESH_T (tagged inside the
# window) and OLD_V, OLD_T (older than the window), scanning the upstream's
# release versions newest first. False when there is no fresh one.
find_versions() {
  local m=$1 window=$2 v info t n=0 list
  FRESH_V="" FRESH_T="" OLD_V="" OLD_T=""
  list=$(upstream "$UPSTREAM_PROXY/$m/@v/list" | python3 -I -c '
import re, sys
vs = [l.strip() for l in sys.stdin if re.fullmatch(r"v\d+\.\d+\.\d+", l.strip())]
vs.sort(key=lambda s: tuple(int(x) for x in s[1:].split(".")), reverse=True)
print("\n".join(vs))')
  [ -n "$list" ] || return 1
  for v in $list; do
    n=$((n + 1))
    [ "$n" -le 40 ] || break
    info=$(upstream "$UPSTREAM_PROXY/$m/@v/$v.info")
    t=$(printf '%s' "$info" | jq -r '.Time // empty' 2>/dev/null || true)
    [ -n "$t" ] || continue
    if [ -z "$FRESH_V" ] && fresh_in_window "$t" "$window"; then
      FRESH_V=$v FRESH_T=$t
    elif [ -z "$OLD_V" ] && old_enough "$t" "$window"; then
      OLD_V=$v OLD_T=$t
    fi
    if [ -n "$FRESH_V" ] && [ -n "$OLD_V" ]; then return 0; fi
    if [ -z "$FRESH_V" ] && old_enough "$t" "$window"; then return 1; fi
  done
  [ -n "$FRESH_V" ] && [ -n "$OLD_V" ]
}

if want cooldown; then
  section "Cooldown: a version tagged in the last days is held back"
  if cooldown_start go_proxy; then
    WINDOW=$COOLDOWN_WINDOW
    NEWEST=""
    PICK=""
    for m in $CANDIDATES; do
      if find_versions "$m" "$WINDOW"; then PICK=$m; break; fi
      NEWEST="$NEWEST $m=${FRESH_V:-none}"
    done
    if [ -z "$PICK" ]; then
      skip "no candidate has a version inside the $(human_age "$WINDOW") window right now:$NEWEST"
    else
      m=$PICK
      info "$m  fresh $FRESH_V (tagged $(age_of "$FRESH_T") ago), old $OLD_V (tagged $(age_of "$OLD_T") ago)"
      for repo in go_proxy go_group; do
        base="$PANTERA_URL/$repo/$m/@v"
        echo "  -- through $repo"
        list=$(curl -s -u "$PANTERA_CREDS" --max-time 120 "$base/list" || true)
        line_present "$repo: @v/list lists the old version $OLD_V" "$list" "$OLD_V"
        line_absent "$repo: @v/list does not list the fresh version $FRESH_V" "$list" "$FRESH_V"
        latest=$(curl -s -u "$PANTERA_CREDS" --max-time 60 "$PANTERA_URL/$repo/$m/@latest" | jq -r '.Version // empty' 2>/dev/null || true)
        if [ -z "$latest" ]; then
          fail "$repo: @latest did not answer a version"
        elif [ "$latest" = "$FRESH_V" ]; then
          fail "$repo: @latest names the fresh version $FRESH_V"
        else
          pass "$repo: @latest names $latest, not the fresh version"
        fi
        for ext in info mod zip; do
          expect_cooldown_block "$repo: fresh $FRESH_V.$ext is blocked" "$base/$FRESH_V.$ext"
        done
        for ext in info mod; do
          expect_status "$repo: old $OLD_V.$ext downloads" 200 GET "$base/$OLD_V.$ext"
        done
        d=$(gonew "cd-$repo")
        if goin "$d" "$repo" mod download "$m@$FRESH_V" >"$SCRATCH/cd-fresh.log" 2>&1; then
          fail "$repo: go mod download of the fresh version succeeded"
        elif grep -q '403' "$SCRATCH/cd-fresh.log"; then
          pass "$repo: go mod download of the fresh version fails (403)"
        else
          fail "$repo: go mod download of the fresh version failed, but not with 403"
          tail -4 "$SCRATCH/cd-fresh.log" | sed 's/^/       /'
        fi
        if goin "$d" "$repo" get "$m@$FRESH_V" >"$SCRATCH/cd-get.log" 2>&1; then
          fail "$repo: go get of the fresh version succeeded"
        elif grep -q '403' "$SCRATCH/cd-get.log"; then
          pass "$repo: go get of the fresh version fails (403)"
        else
          fail "$repo: go get of the fresh version failed, but not with 403"
          tail -4 "$SCRATCH/cd-get.log" | sed 's/^/       /'
        fi
        if goin "$d" "$repo" mod download -json "$m@$OLD_V" >"$SCRATCH/cd-old.json" 2>"$SCRATCH/cd-old.err" \
            && [ -s "$(jq -r '.Zip // empty' "$SCRATCH/cd-old.json")" ]; then
          pass "$repo: go mod download of the old version $OLD_V"
        else
          fail "$repo: go mod download of the old version $OLD_V"
          tail -4 "$SCRATCH/cd-old.err" | sed 's/^/       /'
        fi
      done
    fi
  fi
fi

summary go
