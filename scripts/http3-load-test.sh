#!/usr/bin/env bash
#
# http3-load-test.sh
#
# Load test of Pantera's HTTP/3 listener with many QUIC connections at once.
#
# Starts a Pantera container from the given image on a network of its own, with
# an HTTP/3 file repository (and an HTTP/1.1 one for comparison), runs the
# scenarios below with curl, prints one table row per run, and removes every
# container, network and volume it created. Images are kept.
#
# Each connection is one curl process that uploads a file, downloads it, asks
# for it with HEAD and asks for a missing file, on one QUIC connection. A
# connection completes when all four answer as expected (201, 200, 200, 404)
# within the per-request limit; a request that hits the limit is a stall.
#
# Scenarios:
#   sequential   70 connections one after another, 3 runs (4 MiB files)
#   burst        70 connections at once, 1 run (4 MiB files)
#   small        10 connections at once, 8 runs (100 KiB files)
#   large        5, 10 and 20 connections at once, 3 runs each (4 MiB files)
#   http1        70 connections at once over HTTP/1.1, 1 run (4 MiB files)
#
# Usage:
#     scripts/http3-load-test.sh --image <tag> [options]
#
#       --image <tag>              Pantera image to test. Required.
#       --client-image <image>     Image whose curl runs the requests. It needs a
#                                  POSIX sh, openssl, and curl built with HTTP/3.
#                                  It also generates the test keys and reads the
#                                  server's UDP counters. Default:
#                                  buildpack-deps:trixie-curl (Debian 13: curl
#                                  8.14 on OpenSSL's QUIC).
#       --client host              Run the requests with this machine's curl
#                                  instead, for example one built on ngtcp2. The
#                                  server's ports are then published on 127.0.0.1.
#       --curl <path>              curl for --client host. Default: curl.
#       --receive-buffer <bytes>   PANTERA_HTTP3_UDP_RECEIVE_BUFFER of the server.
#                                  Default: the image's (7 MiB).
#       --scenarios <list>         Comma-separated subset of the scenarios above.
#                                  Default: sequential,burst,small,large,http1.
#       --timeout <seconds>        Per-request limit (curl --max-time). Default: 20.
#       --platform <platform>      docker --platform of the server, for example
#                                  linux/amd64 under emulation. The client runs
#                                  natively.
#       -h, --help                 This help.
#
# Exit status: 0 when every connection of every run completed, 1 when one did
# not, 2 on a usage or setup error.
#
# Needs docker. Nothing is downloaded but the client image, when it is missing.

set -euo pipefail

IMAGE=""
CLIENT_IMAGE="buildpack-deps:trixie-curl"
CLIENT="container"
HOST_CURL="curl"
RECEIVE_BUFFER=""
SCENARIOS="sequential,burst,small,large,http1"
TIMEOUT=20
PLATFORM=""

usage() {
    sed -n '2,/^$/p' "$0" | sed 's/^# \{0,1\}//'
}

die() {
    echo "http3-load-test: $*" >&2
    exit 2
}

while [ $# -gt 0 ]; do
    case "$1" in
        --image) IMAGE="${2:?}"; shift 2 ;;
        --client-image) CLIENT_IMAGE="${2:?}"; shift 2 ;;
        --client) CLIENT="${2:?}"; shift 2 ;;
        --curl) HOST_CURL="${2:?}"; shift 2 ;;
        --receive-buffer) RECEIVE_BUFFER="${2:?}"; shift 2 ;;
        --scenarios) SCENARIOS="${2:?}"; shift 2 ;;
        --timeout) TIMEOUT="${2:?}"; shift 2 ;;
        --platform) PLATFORM="${2:?}"; shift 2 ;;
        -h|--help) usage; exit 0 ;;
        *) die "unknown option $1 (see --help)" ;;
    esac
done

[ -n "$IMAGE" ] || die "--image is required (see --help)"
case "$CLIENT" in container|host) ;; *) die "--client is container or host" ;; esac
case "$TIMEOUT" in ''|*[!0-9]*) die "--timeout takes whole seconds" ;; esac
case "$RECEIVE_BUFFER" in *[!0-9]*) die "--receive-buffer takes bytes" ;; esac
for scenario in ${SCENARIOS//,/ }; do
    case "$scenario" in
        sequential|burst|small|large|http1) ;;
        *) die "unknown scenario $scenario" ;;
    esac
done
command -v docker >/dev/null || die "docker is required"
if [ "$CLIENT" = host ]; then
    "$HOST_CURL" -V | grep -q 'HTTP3' || die "$HOST_CURL is not built with HTTP/3"
fi

RUN_ID="h3lt-$$-$RANDOM"
NETWORK="$RUN_ID"
SERVER="$RUN_ID-server"
CLIENT_BOX="$RUN_ID-client"
CONFIG="$RUN_ID-config"
USER_NAME="h3load"
USER_PASS="$(od -An -N12 -tx1 /dev/urandom | tr -d ' \n')"
HOST_DIR=""
PLATFORM_ARGS=()
if [ -n "$PLATFORM" ]; then
    PLATFORM_ARGS=(--platform "$PLATFORM")
fi

cleanup() {
    docker rm -f -v "$SERVER" "$CLIENT_BOX" >/dev/null 2>&1 || true
    docker network rm "$NETWORK" >/dev/null 2>&1 || true
    docker volume rm "$CONFIG" >/dev/null 2>&1 || true
    if [ -n "$HOST_DIR" ] && [ -d "$HOST_DIR" ]; then
        rm -f "$HOST_DIR/load.sh" "$HOST_DIR/large.bin" "$HOST_DIR/small.bin"
        rmdir "$HOST_DIR" 2>/dev/null || true
    fi
}
trap cleanup EXIT
trap 'exit 130' INT TERM

# One run: N curl processes at once (or one after another with SEQ=1), each one
# QUIC connection with an upload, a download, a HEAD and a missing file. Prints
# the curl errors, then one RESULT line.
LOAD_SCRIPT='#!/bin/sh
base=$1; payload=$2; n=$3; tag=$4; cred=$5; curl=$6; proto=$7; limit=$8
out=$(mktemp -d)
one() {
    c="$proto -k -sS --max-time $limit -u $cred -o /dev/null"
    "$curl" $c -w "put=%{http_code}/%{time_total} " -T "$payload" "$base/$tag-$1.bin" \
        --next $c -w "get=%{http_code}/%{size_download}/%{time_total} " "$base/$tag-$1.bin" \
        --next $c -I -w "head=%{http_code}/%{time_total} " "$base/$tag-$1.bin" \
        --next $c -w "missing=%{http_code}/%{time_total}" "$base/$tag-none-$1.bin" \
        > "$out/c$1" 2> "$out/c$1.err"
}
size=$(wc -c < "$payload" | tr -d " ")
now() {
    t=$(date +%s.%N 2>/dev/null)
    case "$t" in
        *N*|"") perl -MTime::HiRes=time -e "printf qq(%.3f\n), time" ;;
        *) echo "$t" ;;
    esac
}
t0=$(now)
i=1
while [ "$i" -le "$n" ]; do
    if [ -n "$SEQ" ]; then one "$i"; else one "$i" & fi
    i=$((i + 1))
done
wait
t1=$(now)
i=1; ok=0; stalls=0; errors=0
while [ "$i" -le "$n" ]; do
    line="$(cat "$out/c$i")"
    stalls=$((stalls + $(grep -c "curl: (28)" "$out/c$i.err" || true)))
    errors=$((errors + $(grep "curl: (" "$out/c$i.err" | grep -vc "curl: (28)" || true)))
    case "$line" in
        "put=201/"*" get=200/$size/"*" head=200/"*" missing=404/"*)
            if [ -s "$out/c$i.err" ]; then echo "BAD c$i $line"; else ok=$((ok + 1)); fi ;;
        *) echo "BAD c$i $line" ;;
    esac
    printf "%s\n" "$line" >> "$out/all"
    i=$((i + 1))
done
grep -h "curl: (" "$out"/c*.err 2>/dev/null | sed "s/^\(curl: ([0-9]*)\).*/\1/" | sort | uniq -c \
    | while read -r count code; do
        first=$(grep -h -F "$code" "$out"/c*.err | head -1 | cut -c1-160)
        echo "ERROR $count x $code, first: $first"
    done
puts=$(grep -o "put=201/[0-9.]*" "$out/all" | cut -d/ -f2 | sort -n)
gets=$(grep -o "get=200/$size/[0-9.]*" "$out/all" | cut -d/ -f3 | sort -n)
pmed=$(echo "$puts" | awk "NF{a[++k]=\$1} END{if(k) print a[int((k+1)/2)]; else print \"-\"}")
pmax=$(echo "$puts" | awk "NF{m=\$1} END{print (m==\"\" ? \"-\" : m)}")
gmax=$(echo "$gets" | awk "NF{m=\$1} END{print (m==\"\" ? \"-\" : m)}")
wall=$(awk -v a="$t0" -v b="$t1" "BEGIN{printf \"%.1f\", b-a}")
echo "RESULT $ok $n $stalls $errors $wall $pmed $pmax $gmax"
rm -rf "$out"
'

client_sh() {
    docker exec -i "$CLIENT_BOX" sh -s -- "$@"
}

udp_drops() {
    docker run --rm --network "container:$SERVER" "$CLIENT_IMAGE" \
        awk '/^Udp: [0-9]/{print $6}' /proc/net/snmp
}

echo "== Setting up (run $RUN_ID)"
docker network create "$NETWORK" >/dev/null
docker volume create "$CONFIG" >/dev/null
docker run -d --name "$CLIENT_BOX" --network "$NETWORK" \
    -v "$CONFIG:/cfg" "$CLIENT_IMAGE" sleep infinity >/dev/null
client_sh "$USER_NAME" "$USER_PASS" <<'SETUP'
set -e
user=$1; pass=$2
command -v openssl >/dev/null || { echo "the client image has no openssl" >&2; exit 1; }
mkdir -p /cfg/keys /cfg/repo /cfg/security/users
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 \
    -out /cfg/keys/jwt-private.pem 2>/dev/null
openssl pkey -in /cfg/keys/jwt-private.pem -pubout -out /cfg/keys/jwt-public.pem
cat > /cfg/pantera.yml <<'EOF'
meta:
  jwt:
    private-key-path: /etc/pantera/keys/jwt-private.pem
    public-key-path: /etc/pantera/keys/jwt-public.pem
  storage:
    type: fs
    path: /etc/pantera/repo
  credentials:
    - type: local
      storage:
        type: fs
        path: /etc/pantera/security
  policy:
    type: local
    storage:
      type: fs
      path: /etc/pantera/security
EOF
cat > /cfg/repo/h3.yaml <<'EOF'
repo:
  type: file
  storage:
    type: fs
    path: /var/pantera/data
  port: 9443
  http3: true
  http3_ssl:
    jks:
      path: /etc/pantera/keystore.jks
      password: h3load
EOF
cat > /cfg/repo/h1.yaml <<'EOF'
repo:
  type: file
  storage:
    type: fs
    path: /var/pantera/data
EOF
cat > "/cfg/security/users/$user.yaml" <<EOF
type: plain
pass: $pass
permissions:
  adapter_basic_permissions:
    "*":
      - "*"
EOF
chmod -R a+rwX /cfg
head -c 4194304 /dev/urandom > /tmp/large.bin
head -c 102400 /dev/urandom > /tmp/small.bin
SETUP
docker run --rm ${PLATFORM_ARGS[@]+"${PLATFORM_ARGS[@]}"} -v "$CONFIG:/cfg" --entrypoint keytool "$IMAGE" \
    -genkeypair -alias pantera -keyalg RSA -keysize 2048 -validity 2 \
    -dname "CN=localhost" -storetype JKS -keystore /cfg/keystore.jks \
    -storepass h3load -keypass h3load >/dev/null 2>&1 \
    || die "keytool of $IMAGE could not write the keystore"

PUBLISH=()
if [ "$CLIENT" = host ]; then
    PUBLISH=(-p 127.0.0.1::9443/udp -p 127.0.0.1::8080)
fi
ENVS=()
if [ -n "$RECEIVE_BUFFER" ]; then
    ENVS=(-e "PANTERA_HTTP3_UDP_RECEIVE_BUFFER=$RECEIVE_BUFFER")
fi
docker run -d --name "$SERVER" ${PLATFORM_ARGS[@]+"${PLATFORM_ARGS[@]}"} --network "$NETWORK" \
    ${PUBLISH[@]+"${PUBLISH[@]}"} ${ENVS[@]+"${ENVS[@]}"} -v "$CONFIG:/etc/pantera" "$IMAGE" >/dev/null

echo "== Waiting for $IMAGE to answer"
started=""
for _ in $(seq 1 180); do
    if client_sh "$SERVER" <<'PROBE' >/dev/null 2>&1
curl -s -o /dev/null -m 2 -w '%{http_code}' "http://$1:8080/.health" | grep -q 200
PROBE
    then
        started=yes
        break
    fi
    sleep 1
done
if [ -z "$started" ]; then
    docker logs "$SERVER" 2>&1 | tail -20 >&2
    die "the server did not answer within 180 s"
fi

if [ "$CLIENT" = host ]; then
    HOST_DIR="$(mktemp -d)"
    printf '%s' "$LOAD_SCRIPT" > "$HOST_DIR/load.sh"
    docker exec "$CLIENT_BOX" cat /tmp/large.bin > "$HOST_DIR/large.bin"
    docker exec "$CLIENT_BOX" cat /tmp/small.bin > "$HOST_DIR/small.bin"
    H3_BASE="https://$(docker port "$SERVER" 9443/udp | head -1)/h3"
    H1_BASE="http://$(docker port "$SERVER" 8080/tcp | head -1)/h1"
    CURL_BIN="$HOST_CURL"
    LARGE="$HOST_DIR/large.bin"
    SMALL="$HOST_DIR/small.bin"
else
    printf '%s' "$LOAD_SCRIPT" | docker exec -i "$CLIENT_BOX" sh -c 'cat > /tmp/load.sh'
    H3_BASE="https://$SERVER:9443/h3"
    H1_BASE="http://$SERVER:8080/h1"
    CURL_BIN="curl"
    LARGE="/tmp/large.bin"
    SMALL="/tmp/small.bin"
fi

# Run the load script where the client runs.
load() {
    if [ "$CLIENT" = host ]; then
        SEQ="${SEQ:-}" sh "$HOST_DIR/load.sh" "$@"
    else
        docker exec -e "SEQ=${SEQ:-}" "$CLIENT_BOX" sh /tmp/load.sh "$@"
    fi
}

probe="$(load "$H3_BASE" "$SMALL" 1 probe "$USER_NAME:$USER_PASS" "$CURL_BIN" --http3-only "$TIMEOUT" | tail -1)"
case "$probe" in
    "RESULT 1 1 "*) ;;
    *) docker logs "$SERVER" 2>&1 | tail -20 >&2; die "the HTTP/3 probe failed: $probe" ;;
esac
granted="$(docker logs "$SERVER" 2>&1 | grep -o 'HTTP/3 UDP receive buffer is [0-9]* bytes, below the [0-9]* asked for' | head -1 || true)"

if [ "$CLIENT" = host ]; then
    client_desc="host: $("$HOST_CURL" -V | head -1)"
else
    client_desc="$CLIENT_IMAGE: $(docker exec "$CLIENT_BOX" curl -V | head -1)"
fi
echo "== Image:    $IMAGE${PLATFORM:+ ($PLATFORM)}"
echo "== Client:   $client_desc"
echo "== Receive buffer asked for: ${RECEIVE_BUFFER:-image default}${granted:+ ($granted)}"
echo "== Per-request limit: ${TIMEOUT} s"
echo
printf '%-12s %5s %4s %9s %7s %7s %7s %8s %8s %8s %9s\n' \
    scenario conns run complete stalls errors wall_s put_med put_max get_max udp_drops
FAILED=0

# One table row: scenario name, connections, run number, then the load arguments.
row() {
    local name=$1 conns=$2 run=$3 base=$4 payload=$5 proto=$6
    local before after output result
    before="$(udp_drops)"
    output="$(load "$base" "$payload" "$conns" "$name-$run" "$USER_NAME:$USER_PASS" \
        "$CURL_BIN" "$proto" "$TIMEOUT")"
    after="$(udp_drops)"
    result="$(printf '%s\n' "$output" | grep '^RESULT' | tail -1 || true)"
    if [ -z "$result" ]; then
        result="RESULT 0 $conns - - - - - -"
    fi
    set -- $result
    printf '%-12s %5s %4s %9s %7s %7s %7s %8s %8s %8s %9s\n' \
        "$name" "$conns" "$run" "$2/$3" "$4" "$5" "$6" "$7" "$8" "$9" "$((after - before))"
    printf '%s\n' "$output" | grep '^ERROR' | sed 's/^ERROR/             error:/' || true
    printf '%s\n' "$output" | grep '^BAD' | head -5 | sed 's/^BAD/             incomplete:/' || true
    if [ "$2" != "$3" ]; then
        FAILED=1
    fi
}

for scenario in ${SCENARIOS//,/ }; do
    case "$scenario" in
        sequential)
            for run in 1 2 3; do
                SEQ=1 row sequential 70 "$run" "$H3_BASE" "$LARGE" --http3-only
            done ;;
        burst)
            row burst 70 1 "$H3_BASE" "$LARGE" --http3-only ;;
        small)
            for run in 1 2 3 4 5 6 7 8; do
                row small 10 "$run" "$H3_BASE" "$SMALL" --http3-only
            done ;;
        large)
            for conns in 5 10 20; do
                for run in 1 2 3; do
                    row "large-$conns" "$conns" "$run" "$H3_BASE" "$LARGE" --http3-only
                done
            done ;;
        http1)
            row http1 70 1 "$H1_BASE" "$LARGE" --http1.1 ;;
    esac
done

echo
if [ "$FAILED" = 0 ]; then
    echo "== Every connection completed."
else
    echo "== Some connections did not complete."
fi
exit "$FAILED"
