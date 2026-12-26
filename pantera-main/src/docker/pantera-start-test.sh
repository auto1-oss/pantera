#!/usr/bin/env bash
# Tests of pantera-start and pantera-health (pantera-start.c), run by the image
# build (pantera-main/Dockerfile) as root and as the image's user.
#
# pantera-start replaces the `sh -c` command of the earlier images, so most
# cases compare it with that command's own shell code: the limits it sets, the
# line it prints, the words $JVM_ARGS becomes and the JVM_ARGS the JVM
# inherits must be the same. That code ran in busybox ash (Alpine); here bash
# runs it, which gives the same results in every case but one (checked side
# by side): a limit past 64 bits, see 'past 64 bits' below. Never sh: where sh is dash, `ulimit -u` is not an option and
# `ulimit -n 4096 8192` is an error, so the oracle itself would be wrong. A heap dump name carries the
# start time, which differs between the two runs, so it is compared as
# -<yyyymmdd>-<HHMMSS>-.
#
# Usage: pantera-start-test.sh <path of pantera-start>
# Needs bash, sed, mktemp, timeout and jwebserver (a JDK) on the PATH.
set -u
# The build image has no locale but C; bash would warn on every start.
export LC_ALL=C

START=$(cd "$(dirname "$1")" && pwd)/$(basename "$1")
work=$(mktemp -d)
trap 'kill "${server:-}" 2>/dev/null; rm -rf "$work"' EXIT
ln -s "$START" "$work/pantera-health"
HEALTH=$work/pantera-health

passed=0
failed=0

check() { # name expected actual
  if [ "$2" = "$3" ]; then
    passed=$((passed + 1))
  else
    failed=$((failed + 1))
    printf 'FAIL %s\n  expected: %s\n  actual:   %s\n' "$1" "$2" "$3"
  fi
}

host=$(hostname 2>/dev/null || cat /proc/sys/kernel/hostname)
stamp() { sed -E 's/-[0-9]{8}-[0-9]{6}-/-<stamp>-/g'; }

# The limit and JVM_ARGS code of the earlier `sh -c` command, verbatim but
# for `hostname`, which the build image lacks.
OLD_LIMITS='ulimit -n ${ULIMIT_NOFILE} 2>/dev/null || ulimit -n $(ulimit -Hn) 2>/dev/null || true &&
ulimit -u ${ULIMIT_NPROC} 2>/dev/null || ulimit -u $(ulimit -Hu) 2>/dev/null || true &&
echo '"'"'Ulimits - nofile: '"'"'$(ulimit -n)'"'"' nproc: '"'"'$(ulimit -u)'
OLD_ARGS='JVM_ARGS=$(printf '"'"'%s'"'"' "$JVM_ARGS" | sed -E "s#(-XX:HeapDumpPath=[^ ]*)[.]hprof#\1-$(date +%Y%m%d-%H%M%S)-'"$host"'.hprof#")'
SHOW_LIMITS='echo "$(ulimit -Sn) $(ulimit -Hn) $(ulimit -Su) $(ulimit -Hu)"'

# Limits and the printed line: last two lines of each run. The earlier command
# also printed the soft limit when a variable was empty (`ulimit -n` alone
# shows it); that line is not part of the comparison.
limits_case() { # name, then env assignments
  local name=$1
  shift
  local old new
  old=$(env "$@" bash -c "$OLD_LIMITS && $SHOW_LIMITS" 2>&1 | tail -n 2)
  new=$(env "$@" "$START" bash -c "$SHOW_LIMITS" 2>&1 | tail -n 2)
  check "limits: $name" "$old" "$new"
}

hard_nofile=$(ulimit -Hn)
limits_case 'variables unset' -u ULIMIT_NOFILE -u ULIMIT_NPROC
limits_case 'variables empty' ULIMIT_NOFILE= ULIMIT_NPROC=
limits_case 'image defaults' ULIMIT_NOFILE=1048576 ULIMIT_NPROC=65536
limits_case 'below the hard limit' ULIMIT_NOFILE=$((hard_nofile / 2)) ULIMIT_NPROC=70000
# Above any finite hard limit, still within 64 bits.
limits_case 'above any hard limit' ULIMIT_NOFILE=99999999999 ULIMIT_NPROC=9999999999999999999
limits_case 'not a number' ULIMIT_NOFILE=abc ULIMIT_NPROC=12abc
limits_case 'negative' ULIMIT_NOFILE=-5 ULIMIT_NPROC=-1
limits_case 'unlimited' ULIMIT_NOFILE=unlimited ULIMIT_NPROC=unlimited
limits_case 'blanks around' ULIMIT_NOFILE="  4096  " ULIMIT_NPROC=$'\t70000\n'
limits_case 'two words' ULIMIT_NOFILE="4096 8192" ULIMIT_NPROC="70000 1"

# A limit past 64 bits. busybox ash refused it ("invalid number") and fell back
# to the hard limit, as pantera-start does; bash wraps it modulo 2^64 instead
# and, where the hard limit is unlimited (the build container of a GitHub
# runner), sets the wrapped value. So the oracle here is the earlier code given
# a value every shell refuses.
past64=99999999999999999999999
old=$(env ULIMIT_NOFILE=abc ULIMIT_NPROC=abc bash -c "$OLD_LIMITS && $SHOW_LIMITS" 2>&1 | tail -n 2)
new=$(env ULIMIT_NOFILE=$past64 ULIMIT_NPROC=$past64 "$START" bash -c "$SHOW_LIMITS" 2>&1 | tail -n 2)
check 'limits: past 64 bits' "$old" "$new"

# The words $JVM_ARGS becomes, in a directory with files a glob can match.
mkdir -p "$work/cwd"
touch "$work/cwd/g1.jar" "$work/cwd/g2.jar" "$work/cwd/.hidden.jar" "$work/cwd/a*b"
args_case() { # name, then env assignments
  local name=$1
  shift
  local old new
  old=$(cd "$work/cwd" && env "$@" bash -c "$OLD_ARGS"' && printf "<%s>\n" before $JVM_ARGS after' | stamp)
  new=$(cd "$work/cwd" && env "$@" "$START" printf '<%s>\n' before '$JVM_ARGS' after | tail -n +2 | stamp)
  check "args: $name" "$old" "$new"
  old=$(cd "$work/cwd" && env "$@" bash -c "$OLD_ARGS"' && exec env' | grep '^JVM_ARGS=' | stamp)
  new=$(cd "$work/cwd" && env "$@" "$START" env | grep '^JVM_ARGS=' | stamp)
  check "exported JVM_ARGS: $name" "$old" "$new"
}

IMAGE_DEFAULT='-XX:+UseG1GC -XX:MaxGCPauseMillis=300   -XX:G1HeapRegionSize=16m   -XX:+UseStringDeduplication -XX:+ParallelRefProcEnabled   -XX:+UseContainerSupport -XX:MaxRAMPercentage=75.0   -XX:+ExitOnOutOfMemoryError -XX:+HeapDumpOnOutOfMemoryError   -XX:HeapDumpPath=/var/pantera/logs/dumps/heapdump.hprof   -Xlog:gc*:file=/var/pantera/logs/gc.log:time,uptime:filecount=5,filesize=100m   -Djava.io.tmpdir=/var/pantera/cache/tmp   -Dvertx.cacheDirBase=/var/pantera/cache/tmp   -Dio.netty.allocator.maxOrder=11   -Dio.netty.leakDetection.level=simple'
args_case 'image default' JVM_ARGS="$IMAGE_DEFAULT"
args_case 'unset' -u JVM_ARGS
args_case 'empty' JVM_ARGS=
args_case 'blanks only' JVM_ARGS=$' \t\n '
args_case 'spaces, tabs and newlines' JVM_ARGS=$'  -Xmx1g\t-Dx=1\n-Dy=2   -Dz=3  \n\n'
args_case 'quotes stay' JVM_ARGS="-Da=\"b c\" -Dq='x y' -Dr=\\\"s"
args_case 'dump path renamed' JVM_ARGS='-Xmx1g -XX:HeapDumpPath=/var/pantera/logs/dumps/heapdump.hprof -Xms1g'
args_case 'first dump path of a line only' JVM_ARGS='-XX:HeapDumpPath=/d/a.hprof -XX:HeapDumpPath=/d/b.hprof'
args_case 'first dump path of each line' JVM_ARGS=$'-XX:HeapDumpPath=/d/a.hprof\n-XX:HeapDumpPath=/d/b.hprof'
args_case 'dump directory unchanged' JVM_ARGS='-XX:HeapDumpPath=/var/pantera/logs/dumps/'
args_case 'last .hprof of the word' JVM_ARGS='-XX:HeapDumpPath=/d/x.hprof.hprof'
args_case '.hprof inside the word' JVM_ARGS='-XX:HeapDumpPath=/d/x.hprofile'
args_case 'dump path across a tab' JVM_ARGS=$'-XX:HeapDumpPath=/d/a\t-Dx=y.hprof'
args_case 'glob matches' JVM_ARGS='g*.jar -cp *.jar g?.jar [g]1.jar'
args_case 'glob matches nothing' JVM_ARGS='-Xlog:gc*:file=/var/pantera/logs/gc.log nomatch* -Dx=[abc'
args_case 'backslashes' JVM_ARGS='a\*b -Da=b\\c x\y'
args_case 'escaped patterns' JVM_ARGS='g\1*.jar g\z*.jar \[g]1.jar [\g]1.jar *\.jar q\?'

# The program runs in place of pantera-start, with the arguments as given.
out=$("$START" printf '<%s>' '$JVM_ARGS' 'x$JVM_ARGS' '' 'a b' 2>&1 | tail -n +2)
check 'other arguments are passed as given' '<x$JVM_ARGS><><a b>' "$out"
out=$(JVM_ARGS='-Da -Db' "$START" printf '<%s>' '$JVM_ARGS' '$JVM_ARGS' | tail -n +2)
check 'every placeholder is replaced' '<-Da><-Db><-Da><-Db>' "$out"
out=$(bash -c 'echo $$; exec "$1" sh -c "echo \$\$"' _ "$START")
check 'the program replaces pantera-start (same process)' \
  "$(printf '%s\n' "$out" | head -n 1)" "$(printf '%s\n' "$out" | tail -n 1)"
check 'the limits line comes first' "1" \
  "$(printf '%s\n' "$out" | sed -n 2p | grep -c '^Ulimits - nofile: [0-9a-z]* nproc: [0-9a-z]*$')"
"$START" "$work/no-such-program" > /dev/null 2> "$work/err"
check 'a missing program exits 127' "127" "$?"
check 'a missing program is named' "1" "$(grep -c 'no-such-program' "$work/err")"
"$START" > /dev/null 2> "$work/err"
check 'no program exits 2' "2" "$?"
# A command that is only $JVM_ARGS, with no words in JVM_ARGS: nothing to run.
no_words_case() { # name, then env assignments
  local name=$1
  shift
  env "$@" "$START" '$JVM_ARGS' '$JVM_ARGS' > /dev/null 2> "$work/err"
  check "no words exits 2: $name" "2" "$?"
  check "no words prints the usage: $name" "1" "$(grep -c '^usage: pantera-start' "$work/err")"
}
no_words_case 'JVM_ARGS unset' -u JVM_ARGS
no_words_case 'JVM_ARGS empty' JVM_ARGS=
no_words_case 'JVM_ARGS blanks only' JVM_ARGS=$' \t\n '

# pantera-health: GET, 0 for a 2xx answer, 1 otherwise, a URL it does not
# take included (Docker reserves the health check exit code 2). The servers
# take a free port and print it; a JVM starts slowly where the build emulates
# another architecture (QEMU on a CI runner), so the wait is up to 5 minutes.
port_of() { # log file, pattern before the port
  local port=""
  for _ in $(seq 1 3000); do
    port=$(sed -n -E "s#.*$2([0-9]+).*#\\1#p" "$1" | head -n 1)
    [ -n "$port" ] && break
    sleep 0.1
  done
  printf '%s' "$port"
}
mkdir -p "$work/www"
echo ok > "$work/www/ok.txt"
jwebserver -b 127.0.0.1 -p 0 -d "$work/www" > "$work/server.log" 2>&1 &
server=$!
port=$(port_of "$work/server.log" 'http://127\.0\.0\.1:')
"$HEALTH" "http://127.0.0.1:$port/ok.txt"
check 'health: 200 is healthy' "0" "$?"
"$HEALTH" "http://localhost:$port/ok.txt"
check 'health: localhost is 127.0.0.1' "0" "$?"
"$HEALTH" "http://127.0.0.1:$port/missing" 2> "$work/err"
check 'health: 404 is unhealthy' "1" "$?"
check 'health: the answer is named' "1" "$(grep -c ' 404' "$work/err")"
"$HEALTH" "http://127.0.0.1:$port/$(printf '%03000d' 0)" 2> "$work/err"
check 'health: a URL too long' "1" "$?"
check 'health: a URL too long is named' "1" "$(grep -c 'URL too long' "$work/err")"
kill "$server"
wait "$server" 2> /dev/null
"$HEALTH" "http://127.0.0.1:$port/ok.txt" 2> /dev/null
check 'health: no listener is unhealthy' "1" "$?"
"$HEALTH" "https://127.0.0.1:$port/" 2> /dev/null
check 'health: only http' "1" "$?"
"$HEALTH" "http://example.org/" 2> "$work/err"
check 'health: only a numeric address or localhost' "1" "$?"
check 'health: a host name is named' "1" "$(grep -c 'numeric address or localhost' "$work/err")"
"$HEALTH" "http://127.0.0.1:0/" 2> /dev/null
check 'health: an unreadable port' "1" "$?"
"$HEALTH" "http://[::1/" 2> /dev/null
check 'health: an unreadable address' "1" "$?"
"$HEALTH" a b 2> "$work/err"
check 'health: one URL at most' "1" "$?"
check 'health: the usage names a numeric address' "1" "$(grep -c '^usage: pantera-health \[http://<numeric address or localhost>' "$work/err")"

# A listener that accepts and never answers: the probe gives up.
cat > "$work/Silent.java" <<'JAVA'
public class Silent {
    public static void main(String[] args) throws Exception {
        try (var socket = new java.net.ServerSocket(0, 5, java.net.InetAddress.getLoopbackAddress())) {
            System.out.println("port " + socket.getLocalPort());
            var held = socket.accept();
            Thread.sleep(120_000);
            held.close();
        }
    }
}
JAVA
java "$work/Silent.java" > "$work/silent.log" 2>&1 &
server=$!
port=$(port_of "$work/silent.log" 'port ')
timeout 60 "$HEALTH" "http://127.0.0.1:$port/" 2> "$work/err"
check 'health: no answer within its timeout is unhealthy' "1" "$?"
check 'health: the timeout is named' "1" "$(grep -c 'no answer' "$work/err")"
kill "$server" 2> /dev/null

echo "pantera-start tests: ${passed} passed, ${failed} failed"
[ "$failed" -eq 0 ]
