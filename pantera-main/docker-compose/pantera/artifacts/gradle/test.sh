#!/usr/bin/env bash
# =================================================================
# Gradle client test against the running local stack (real `gradle`).
#
# Covers:
#   --resolve   the sample project (this folder) builds with its dependencies
#               and its plugin resolved through gradle_group
#   --publish   `gradle publish` of the sample with a unique version per run
#               to the hosted repo `gradle`, resolved back through
#               gradle_group, then deleted
#   --auth      no credentials -> 401 (HTTP and a Gradle build)
#   --cooldown  on gradle_proxy and gradle_group: a version released in the
#               last days (found upstream right now) is hidden from
#               maven-metadata.xml, its files answer 403 "blocked" and a
#               Gradle build that depends on it fails; an older version of
#               the same artifact is listed, downloads and resolves
# No flag = everything.
#
# Prerequisites: the local stack is up; gradle, java, curl, jq, python3
# installed. Repositories (created from ../../repo/*.yaml when missing):
# gradle, gradle_proxy, gradle_group.
# Gradle writes into a temp GRADLE_USER_HOME; the login reaches Gradle as
# environment variables of the Gradle process only, never in a file.
# The sample project is copied to a temp dir, nothing is built in the repo.
#
# Usage: ./test.sh [--resolve] [--publish] [--auth] [--cooldown]
# =================================================================
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
. "$HERE/../lib/common.sh"

SECTIONS=" $* "
want() { [ "$SECTIONS" = "  " ] || case "$SECTIONS" in *" --$1 "*) return 0 ;; *) return 1 ;; esac; }

RUN_ID="$(date +%s)"
PUB_VERSION="1.0.$RUN_ID"
GROUP_PATH="com/example"
ARTIFACT="hello"

api_login

echo "Gradle client test ($PANTERA_URL)"
if ! need_cmd gradle java curl jq python3; then summary gradle; fi
ensure_repo gradle gradle_proxy gradle_group

export GRADLE_USER_HOME="$SCRATCH/gradle-home"

# gr <project dir> <args...>: gradle in a project, login in the environment.
gr() {
  local dir=$1
  shift
  (cd "$dir" && PANTERA_URL="$PANTERA_URL" PANTERA_USER="$PANTERA_USER" PANTERA_PASS="$PANTERA_PASS" \
    gradle --no-daemon --console=plain -q "$@")
}

# The sample project, copied without build output.
PROJ="$SCRATCH/sample"
mkdir -p "$PROJ"
(cd "$HERE" && tar cf - --exclude=build --exclude=.gradle --exclude=.DS_Store --exclude=test.sh .) | tar xf - -C "$PROJ"

# A consumer project that only resolves one dependency (-Pdep=g:a:v[@ext]) from
# the repository named by -Prepo, without its transitive dependencies.
CONSUMER="$SCRATCH/consumer"
mkdir -p "$CONSUMER"
echo "rootProject.name = 'consumer'" > "$CONSUMER/settings.gradle"
cat > "$CONSUMER/build.gradle" <<'GRADLE'
configurations { probe }
repositories {
    maven {
        url = "${System.getenv('PANTERA_URL')}/${findProperty('repo')}"
        allowInsecureProtocol = true
        credentials {
            username = System.getenv('PANTERA_USER')
            password = System.getenv('PANTERA_PASS')
        }
    }
}
dependencies {
    probe(findProperty('dep')) { transitive = false }
}
tasks.register('resolve') {
    doLast {
        configurations.probe.resolve().each { println "RESOLVED ${it.name}" }
    }
}
GRADLE

HOSTED="$PANTERA_URL/gradle/$GROUP_PATH/$ARTIFACT"
GROUPURL="$PANTERA_URL/gradle_group/$GROUP_PATH/$ARTIFACT"

# ---------------------------------------------------------------
# Sample project through the group
# ---------------------------------------------------------------
if want resolve; then
  section "Sample project builds through gradle_group"
  out="$SCRATCH/build.log"
  if gr "$PROJ" build "-PpublishVersion=$PUB_VERSION" >"$out" 2>&1; then
    pass "gradle build of the sample (dependencies, plugin, javadoc, tests)"
  else
    fail "gradle build of the sample"
    tail -15 "$out" | sed 's/^/       /'
  fi
  if [ -s "$PROJ/build/libs/$ARTIFACT-$PUB_VERSION.jar" ]; then pass "build/libs/$ARTIFACT-$PUB_VERSION.jar exists"; else fail "no jar was built"; fi
  # What the build resolved is now cached in gradle_proxy.
  expect_status "gradle_proxy holds commons-lang3 3.14.0 (a dependency of the sample)" 200 GET \
    "$PANTERA_URL/gradle_proxy/org/apache/commons/commons-lang3/3.14.0/commons-lang3-3.14.0.pom"
  expect_status "gradle_group serves the marker of the sample's plugin" 200 GET \
    "$PANTERA_URL/gradle_group/com/github/ben-manes/versions/com.github.ben-manes.versions.gradle.plugin/0.53.0/com.github.ben-manes.versions.gradle.plugin-0.53.0.pom"
fi

# ---------------------------------------------------------------
# Publish and read back
# ---------------------------------------------------------------
if want publish; then
  section "gradle publish of com.example:$ARTIFACT:$PUB_VERSION to gradle, resolve through gradle_group"
  out="$SCRATCH/publish.log"
  if gr "$PROJ" publish "-PpublishVersion=$PUB_VERSION" >"$out" 2>&1; then
    pass "gradle publish"
  else
    fail "gradle publish"
    tail -15 "$out" | sed 's/^/       /'
  fi
  for f in "$ARTIFACT-$PUB_VERSION.pom" "$ARTIFACT-$PUB_VERSION.jar" "$ARTIFACT-$PUB_VERSION.module" "$ARTIFACT-$PUB_VERSION-sources.jar" "$ARTIFACT-$PUB_VERSION.pom.sha1"; do
    expect_status "hosted gradle has $f" 200 GET "$HOSTED/$PUB_VERSION/$f"
  done
  gmeta=$(curl -s -u "$PANTERA_CREDS" "$GROUPURL/maven-metadata.xml" || true)
  expect_present "gradle_group maven-metadata.xml lists the version" "$gmeta" "<version>$PUB_VERSION</version>"
  if gr "$CONSUMER" resolve -Prepo=gradle_group "-Pdep=com.example:$ARTIFACT:$PUB_VERSION" >"$SCRATCH/consume.log" 2>&1 \
      && grep -q "RESOLVED $ARTIFACT-$PUB_VERSION.jar" "$SCRATCH/consume.log"; then
    pass "a Gradle build resolves the published version through gradle_group"
  else
    fail "a Gradle build could not resolve the published version through gradle_group"
    tail -12 "$SCRATCH/consume.log" | sed 's/^/       /'
  fi
  expect_status "re-upload of different bytes to a stored release file is refused" 409 PUT \
    "$HOSTED/$PUB_VERSION/$ARTIFACT-$PUB_VERSION.jar" --data-binary "not the same bytes"
  expect_status "delete of the version" 204 DELETE "$HOSTED/$PUB_VERSION"
  expect_status "the deleted version is gone" 404 GET "$HOSTED/$PUB_VERSION/$ARTIFACT-$PUB_VERSION.pom"
fi

# ---------------------------------------------------------------
# No credentials
# ---------------------------------------------------------------
if want auth; then
  section "No credentials"
  for repo in gradle_group gradle_proxy; do
    code=$(curl -s -o /dev/null -w '%{http_code}' --max-time 30 "$PANTERA_URL/$repo/com/google/guava/guava/maven-metadata.xml" || echo 000)
    if [ "$code" = 401 ]; then pass "GET from $repo without credentials (401)"; else fail "GET from $repo without credentials: expected 401, got $code"; fi
  done
  code=$(curl -s -o /dev/null -w '%{http_code}' --max-time 30 -X PUT --data-binary x "$HOSTED/0.0.0/x.jar" || echo 000)
  if [ "$code" = 401 ]; then pass "PUT to gradle without credentials (401)"; else fail "PUT to gradle without credentials: expected 401, got $code"; fi
  code=$(curl -s -o /dev/null -w '%{http_code}' --max-time 30 -u "$PANTERA_USER:wrong-$RUN_ID" "$PANTERA_URL/gradle_group/com/google/guava/guava/maven-metadata.xml" || echo 000)
  if [ "$code" = 401 ]; then pass "GET with a wrong password (401)"; else fail "GET with a wrong password: expected 401, got $code"; fi
  # A build with an empty login: Gradle sends no credentials and reports the 401.
  if (cd "$CONSUMER" && PANTERA_URL="$PANTERA_URL" PANTERA_USER="" PANTERA_PASS="" \
        gradle --no-daemon --console=plain -q resolve -Prepo=gradle_group -Pdep=com.google.guava:guava:33.4.0-jre) \
      >"$SCRATCH/nocreds.log" 2>&1; then
    fail "a Gradle build without credentials resolved a dependency"
  elif grep -qE '401|Unauthorized' "$SCRATCH/nocreds.log"; then
    pass "a Gradle build without credentials fails with 401"
  else
    fail "a Gradle build without credentials failed, but not with 401"
    tail -8 "$SCRATCH/nocreds.log" | sed 's/^/       /'
  fi
fi

# ---------------------------------------------------------------
# Cooldown (same date logic as Maven: gradle-proxy shares the Maven adapter)
# ---------------------------------------------------------------
# Candidates "groupId:artifactId:ext" that release very often. ext is the file
# the client asks for: jar, or pom for a BOM.
CANDIDATES="software.amazon.awssdk:s3:jar software.amazon.awssdk:bom:pom software.amazon.awssdk:sqs:jar software.amazon.awssdk:dynamodb:jar software.amazon.awssdk:sns:jar software.amazon.awssdk:ec2:jar"
CENTRAL="https://repo1.maven.org/maven2"

# release_time <groupId> <artifactId> <version>: ISO-ish time Pantera judges
# the version by. Pantera reads the Last-Modified of the version's .pom on
# Maven Central (publishdate/sources/MavenHeadSource, and the same header in
# maven CachedProxySlice for a Central upstream); so does this.
release_time() {
  curl -sI --max-time 30 "$CENTRAL/${1//.//}/$2/$3/$2-$3.pom" 2>/dev/null \
    | tr -d '\r' | awk 'tolower($1)=="last-modified:"{sub(/^[^:]*: */,""); print; exit}'
}

# find_versions <groupId> <artifactId> <window>: sets FRESH_V, FRESH_T (a
# version younger than the window) and OLD_V, OLD_T (older than the window),
# from the upstream's version list newest first. False when there is no fresh one.
find_versions() {
  local g=$1 a=$2 window=$3 v t n=0 meta list
  FRESH_V="" FRESH_T="" OLD_V="" OLD_T=""
  meta=$(upstream "$CENTRAL/${g//.//}/$a/maven-metadata.xml")
  [ -n "$meta" ] || return 1
  list=$(printf '%s' "$meta" | grep -o '<version>[^<]*' | sed 's/<version>//' | grep -v -i -E 'snapshot' \
    | awk '{x[NR]=$0} END{for(i=NR;i>0;i--) print x[i]}')
  for v in $list; do
    n=$((n + 1))
    [ "$n" -le 40 ] || break
    t=$(release_time "$g" "$a" "$v")
    [ -n "$t" ] || continue
    if [ -z "$FRESH_V" ] && fresh_in_window "$t" "$window"; then
      FRESH_V=$v FRESH_T=$t
    elif [ -z "$OLD_V" ] && old_enough "$t" "$window"; then
      OLD_V=$v OLD_T=$t
    fi
    if [ -n "$FRESH_V" ] && [ -n "$OLD_V" ]; then return 0; fi
    # newest first: once past the window with no fresh version there is none
    if [ -z "$FRESH_V" ] && old_enough "$t" "$window"; then return 1; fi
  done
  [ -n "$FRESH_V" ] && [ -n "$OLD_V" ]
}

if want cooldown; then
  section "Cooldown: a version released in the last days is held back"
  if cooldown_start gradle_proxy; then
    WINDOW=$COOLDOWN_WINDOW
    NEWEST=""
    PICK=""
    for c in $CANDIDATES; do
      g=${c%%:*}; rest=${c#*:}; a=${rest%%:*}; ext=${rest#*:}
      if find_versions "$g" "$a" "$WINDOW"; then PICK=$c; break; fi
      NEWEST="$NEWEST $g:$a=${FRESH_V:-none}"
    done
    if [ -z "$PICK" ]; then
      skip "no candidate has a version inside the $(human_age "$WINDOW") window right now:$NEWEST"
    else
      g=${PICK%%:*}; rest=${PICK#*:}; a=${rest%%:*}; ext=${rest#*:}
      gp="${g//.//}/$a"
      info "$g:$a  fresh $FRESH_V (released $(age_of "$FRESH_T") ago), old $OLD_V (released $(age_of "$OLD_T") ago)"
      for repo in gradle_proxy gradle_group; do
        base="$PANTERA_URL/$repo/$gp"
        echo "  -- through $repo"
        meta=$(curl -s -u "$PANTERA_CREDS" --max-time 120 "$base/maven-metadata.xml" || true)
        expect_present "$repo: maven-metadata.xml lists the old version $OLD_V" "$meta" "<version>$OLD_V</version>"
        expect_absent "$repo: maven-metadata.xml does not list the fresh version $FRESH_V" "$meta" ">$FRESH_V<"
        expect_cooldown_block "$repo: fresh .pom is blocked" "$base/$FRESH_V/$a-$FRESH_V.pom"
        if [ "$ext" = jar ]; then
          expect_cooldown_block "$repo: fresh .jar is blocked" "$base/$FRESH_V/$a-$FRESH_V.jar"
        fi
        expect_status "$repo: old .pom downloads" 200 GET "$base/$OLD_V/$a-$OLD_V.pom"
        if [ "$ext" = jar ]; then
          expect_status "$repo: old .jar downloads" 200 GET "$base/$OLD_V/$a-$OLD_V.jar"
        fi
        dep="$g:$a:$FRESH_V"
        [ "$ext" = jar ] || dep="$dep@pom"
        if gr "$CONSUMER" resolve "-Prepo=$repo" "-Pdep=$dep" >"$SCRATCH/cd-fresh.log" 2>&1; then
          fail "$repo: a Gradle build resolved the fresh version $FRESH_V"
        elif grep -q '403' "$SCRATCH/cd-fresh.log"; then
          pass "$repo: a Gradle build depending on the fresh version fails (403)"
        else
          fail "$repo: a Gradle build depending on the fresh version failed, but not with 403"
          tail -8 "$SCRATCH/cd-fresh.log" | sed 's/^/       /'
        fi
        dep="$g:$a:$OLD_V"
        [ "$ext" = jar ] || dep="$dep@pom"
        if gr "$CONSUMER" resolve "-Prepo=$repo" "-Pdep=$dep" >"$SCRATCH/cd-old.log" 2>&1 \
            && grep -q "RESOLVED $a-$OLD_V.$ext" "$SCRATCH/cd-old.log"; then
          pass "$repo: a Gradle build resolves the old version $OLD_V"
        else
          fail "$repo: a Gradle build could not resolve the old version $OLD_V"
          tail -8 "$SCRATCH/cd-old.log" | sed 's/^/       /'
        fi
      done
    fi
  fi
fi

summary gradle
