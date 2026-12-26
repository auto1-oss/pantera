#!/usr/bin/env bash
# =================================================================
# Maven client test against the running local stack (real `mvn`).
#
# Covers:
#   --resolve   the sample project (pom.xml here) resolves all its
#               dependencies and plugins through maven_group
#   --deploy    `mvn deploy` of a tiny generated project (unique version
#               per run) to the hosted repo `maven`, read back through
#               maven_group, release immutability, delete
#   --snapshot  `mvn deploy` of a -SNAPSHOT (twice) and its resolution
#               through maven_group
#   --auth      no credentials -> 401 (HTTP and `mvn deploy`)
#   --cooldown  on maven_proxy and maven_group: a version released in the
#               last days (found upstream right now) is hidden from
#               maven-metadata.xml, its files answer 403 "blocked" and
#               `mvn dependency:get` fails; an older version of the same
#               artifact is listed, downloads and resolves
# No flag = everything.
#
# Prerequisites: the local stack is up; mvn, curl, jq, python3 installed.
# Repositories (created from ../../repo/*.yaml when missing): maven,
# maven_proxy, groovy, remotes, maven_group.
# Everything the client writes lives in a temp dir; ~/.m2 is not touched.
#
# Usage: ./test.sh [--resolve] [--deploy] [--snapshot] [--auth] [--cooldown]
# =================================================================
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
. "$HERE/../lib/common.sh"

SECTIONS=" $* "
want() { [ "$SECTIONS" = "  " ] || case "$SECTIONS" in *" --$1 "*) return 0 ;; *) return 1 ;; esac; }

RUN_ID="$(date +%s)"
TEST_GROUP="com.pantera.clienttest"
TEST_ARTIFACT="maven-client-test"
TEST_VERSION="1.0.$RUN_ID"
GROUP_PATH="${TEST_GROUP//.//}"

api_login

echo "Maven client test ($PANTERA_URL)"
if ! need_cmd mvn curl jq python3; then summary maven; fi
ensure_repo maven maven_proxy groovy remotes maven_group

# ---------------------------------------------------------------
# Helpers
# ---------------------------------------------------------------

xml_escape() { printf '%s' "$1" | sed -e 's/&/\&amp;/g' -e 's/</\&lt;/g' -e 's/>/\&gt;/g'; }

# write_settings <file> <mirror repo|-> <with credentials yes|no>
# A mirror of everything to the repository, the credentials for the server
# ids used here, and the `central` profile with snapshots on (the Maven
# guide: the super-POM central has snapshots off).
write_settings() {
  local file=$1 repo=$2 creds=$3 user pass
  user=$(xml_escape "$PANTERA_USER")
  pass=$(xml_escape "$PANTERA_PASS")
  {
    echo '<settings><servers>'
    if [ "$creds" = yes ]; then
      for id in pantera mvn-local pantera-proxy; do
        echo "<server><id>$id</id><username>$user</username><password>$pass</password></server>"
      done
    fi
    echo '</servers>'
    if [ "$repo" != "-" ]; then
      echo "<mirrors><mirror><id>pantera</id><mirrorOf>*</mirrorOf><url>$PANTERA_URL/$repo</url></mirror></mirrors>"
      echo "<profiles><profile><id>pantera</id>"
      echo "<repositories><repository><id>central</id><url>$PANTERA_URL/$repo</url>"
      echo "<releases><enabled>true</enabled></releases><snapshots><enabled>true</enabled></snapshots></repository></repositories>"
      echo "<pluginRepositories><pluginRepository><id>central</id><url>$PANTERA_URL/$repo</url>"
      echo "<releases><enabled>true</enabled></releases><snapshots><enabled>true</enabled></snapshots></pluginRepository></pluginRepositories>"
      echo "</profile></profiles><activeProfiles><activeProfile>pantera</activeProfile></activeProfiles>"
    fi
    echo '</settings>'
  } > "$file"
}

# mvnc <settings> <local repo> <args...>: mvn with temp settings and local repo.
mvnc() {
  local settings=$1 localrepo=$2
  shift 2
  mvn -s "$settings" "-Dmaven.repo.local=$localrepo" -B -ntp "$@"
}

# A tiny project with one class, version $1, to be deployed to the hosted repo.
write_project() {
  local dir=$1 version=$2
  mkdir -p "$dir/src/main/java/clienttest"
  cat > "$dir/src/main/java/clienttest/Hello.java" <<EOF
package clienttest;

public final class Hello {
    public static String hi() { return "hello $version"; }
}
EOF
  cat > "$dir/pom.xml" <<EOF
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>$TEST_GROUP</groupId>
  <artifactId>$TEST_ARTIFACT</artifactId>
  <version>$version</version>
  <properties>
    <maven.compiler.release>11</maven.compiler.release>
    <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
  </properties>
  <distributionManagement>
    <repository><id>pantera</id><url>$PANTERA_URL/maven</url></repository>
    <snapshotRepository><id>pantera</id><url>$PANTERA_URL/maven</url></snapshotRepository>
  </distributionManagement>
</project>
EOF
}

SETTINGS_GROUP="$SCRATCH/settings-group.xml"
SETTINGS_NOCREDS="$SCRATCH/settings-nocreds.xml"
write_settings "$SETTINGS_GROUP" maven_group yes
write_settings "$SETTINGS_NOCREDS" maven_group no
M2="$SCRATCH/m2"
HOSTED="$PANTERA_URL/maven/$GROUP_PATH/$TEST_ARTIFACT"
GROUPURL="$PANTERA_URL/maven_group/$GROUP_PATH/$TEST_ARTIFACT"

# ---------------------------------------------------------------
# Sample project through the group
# ---------------------------------------------------------------
if want resolve; then
  section "Sample project resolves through maven_group"
  out="$SCRATCH/resolve.log"
  if mvn -s "$SETTINGS_GROUP" "-Dmaven.repo.local=$SCRATCH/m2-sample" -B -f "$HERE/pom.xml" dependency:resolve -U >"$out" 2>&1; then
    pass "mvn dependency:resolve of the sample pom"
  else
    fail "mvn dependency:resolve of the sample pom (see below)"
    tail -15 "$out" | sed 's/^/       /'
  fi
  # A fresh local repository: everything below came through the mirror.
  for f in com/google/guava/guava/33.8.0-jre/guava-33.8.0-jre.jar \
           org/apache/commons/commons-lang3/3.18.0/commons-lang3-3.18.0.jar \
           com/fasterxml/jackson/core/jackson-databind/2.22.3/jackson-databind-2.22.3.jar; do
    if [ -s "$SCRATCH/m2-sample/$f" ]; then pass "downloaded $(basename "$f")"; else fail "missing $f"; fi
  done
  if grep -q "Downloaded from pantera: $PANTERA_URL/maven_group" "$out"; then pass "downloads came from $PANTERA_URL/maven_group"; else fail "no download from maven_group in the log"; fi
  if grep -E '^Downloaded from ' "$out" | grep -qv "^Downloaded from pantera: $PANTERA_URL/maven_group/"; then
    fail "a download bypassed maven_group"
  else
    pass "no download bypassed maven_group"
  fi
  expect_status "the same group answers under the global prefix" 200 GET \
    "$PANTERA_URL/$PANTERA_PREFIX/maven_group/com/google/guava/guava/33.8.0-jre/guava-33.8.0-jre.pom"
fi

# ---------------------------------------------------------------
# Deploy a release and read it back
# ---------------------------------------------------------------
if want deploy; then
  section "mvn deploy of $TEST_GROUP:$TEST_ARTIFACT:$TEST_VERSION to maven, resolve through maven_group"
  proj="$SCRATCH/proj-release"
  write_project "$proj" "$TEST_VERSION"
  out="$SCRATCH/deploy.log"
  if mvnc "$SETTINGS_GROUP" "$M2" -f "$proj/pom.xml" deploy >"$out" 2>&1; then
    pass "mvn deploy"
  else
    fail "mvn deploy"
    tail -15 "$out" | sed 's/^/       /'
  fi
  for ext in pom jar jar.sha1 jar.md5 pom.sha1; do
    expect_status "hosted maven has $TEST_ARTIFACT-$TEST_VERSION.$ext" 200 GET "$HOSTED/$TEST_VERSION/$TEST_ARTIFACT-$TEST_VERSION.$ext"
  done
  meta=$(curl -s -u "$PANTERA_CREDS" "$HOSTED/maven-metadata.xml" || true)
  expect_present "hosted maven-metadata.xml lists the version" "$meta" "<version>$TEST_VERSION</version>"

  gmeta=$(curl -s -u "$PANTERA_CREDS" "$GROUPURL/maven-metadata.xml" || true)
  expect_present "maven_group maven-metadata.xml lists the version" "$gmeta" "<version>$TEST_VERSION</version>"

  rm -rf "$SCRATCH/m2-roundtrip"
  if mvnc "$SETTINGS_GROUP" "$SCRATCH/m2-roundtrip" dependency:get \
      "-Dartifact=$TEST_GROUP:$TEST_ARTIFACT:$TEST_VERSION" -Dtransitive=false >"$SCRATCH/get.log" 2>&1; then
    pass "mvn dependency:get through maven_group"
  else
    fail "mvn dependency:get through maven_group"
    tail -12 "$SCRATCH/get.log" | sed 's/^/       /'
  fi
  if [ -s "$SCRATCH/m2-roundtrip/$GROUP_PATH/$TEST_ARTIFACT/$TEST_VERSION/$TEST_ARTIFACT-$TEST_VERSION.jar" ]; then
    pass "the jar is in the local repository"
  else
    fail "the jar is not in the local repository"
  fi

  # Releases are immutable: different bytes on a stored file are refused.
  expect_status "re-upload of different bytes to a stored release file is refused" 409 PUT \
    "$HOSTED/$TEST_VERSION/$TEST_ARTIFACT-$TEST_VERSION.jar" --data-binary "not the same bytes"

  # Delete what this run uploaded.
  expect_status "delete of the version" 204 DELETE "$HOSTED/$TEST_VERSION"
  expect_status "the deleted version is gone" 404 GET "$HOSTED/$TEST_VERSION/$TEST_ARTIFACT-$TEST_VERSION.pom"
  meta=$(curl -s -u "$PANTERA_CREDS" "$HOSTED/maven-metadata.xml" || true)
  expect_absent "the deleted version is out of maven-metadata.xml" "$meta" "<version>$TEST_VERSION</version>"
fi

# ---------------------------------------------------------------
# SNAPSHOT
# ---------------------------------------------------------------
if want snapshot; then
  SNAP="1.0.$RUN_ID-SNAPSHOT"
  section "SNAPSHOT $SNAP: deploy twice, resolve through maven_group"
  proj="$SCRATCH/proj-snap"
  write_project "$proj" "$SNAP"
  ok=1
  for i in 1 2; do
    if mvnc "$SETTINGS_GROUP" "$M2" -f "$proj/pom.xml" deploy >"$SCRATCH/snap$i.log" 2>&1; then
      pass "mvn deploy of the SNAPSHOT, run $i (snapshots stay writable)"
    else
      fail "mvn deploy of the SNAPSHOT, run $i"
      tail -12 "$SCRATCH/snap$i.log" | sed 's/^/       /'
      ok=0
    fi
  done
  expect_status "hosted maven has the SNAPSHOT's maven-metadata.xml" 200 GET "$HOSTED/$SNAP/maven-metadata.xml"
  if [ "$ok" = 1 ]; then
    rm -rf "$SCRATCH/m2-snap"
    if mvnc "$SETTINGS_GROUP" "$SCRATCH/m2-snap" -U dependency:get \
        "-Dartifact=$TEST_GROUP:$TEST_ARTIFACT:$SNAP" -Dtransitive=false >"$SCRATCH/snapget.log" 2>&1; then
      pass "mvn dependency:get of the SNAPSHOT through maven_group"
    else
      fail "mvn dependency:get of the SNAPSHOT through maven_group"
      tail -12 "$SCRATCH/snapget.log" | sed 's/^/       /'
    fi
  fi
  expect_status "delete of the SNAPSHOT version" 204 DELETE "$HOSTED/$SNAP"
fi

# ---------------------------------------------------------------
# No credentials
# ---------------------------------------------------------------
if want auth; then
  section "No credentials"
  code=$(curl -s -o /dev/null -w '%{http_code}' --max-time 30 "$PANTERA_URL/maven_group/com/google/guava/guava/maven-metadata.xml" || echo 000)
  if [ "$code" = 401 ]; then pass "GET from maven_group without credentials (401)"; else fail "GET from maven_group without credentials: expected 401, got $code"; fi
  code=$(curl -s -o /dev/null -w '%{http_code}' --max-time 30 "$PANTERA_URL/maven_proxy/com/google/guava/guava/maven-metadata.xml" || echo 000)
  if [ "$code" = 401 ]; then pass "GET from maven_proxy without credentials (401)"; else fail "GET from maven_proxy without credentials: expected 401, got $code"; fi
  code=$(curl -s -o /dev/null -w '%{http_code}' --max-time 30 -X PUT --data-binary x "$HOSTED/0.0.0/x.jar" || echo 000)
  if [ "$code" = 401 ]; then pass "PUT to maven without credentials (401)"; else fail "PUT to maven without credentials: expected 401, got $code"; fi
  code=$(curl -s -o /dev/null -w '%{http_code}' --max-time 30 -u "$PANTERA_USER:wrong-$RUN_ID" "$PANTERA_URL/maven_group/com/google/guava/guava/maven-metadata.xml" || echo 000)
  if [ "$code" = 401 ]; then pass "GET with a wrong password (401)"; else fail "GET with a wrong password: expected 401, got $code"; fi

  proj="$SCRATCH/proj-nocreds"
  write_project "$proj" "1.0.$RUN_ID-nocreds"
  # Settings without mirror and credentials: the plugins come from Maven
  # Central itself, only the upload goes to Pantera and must be refused.
  write_settings "$SCRATCH/settings-bare.xml" - no
  if mvnc "$SCRATCH/settings-bare.xml" "$SCRATCH/m2-bare" -f "$proj/pom.xml" deploy >"$SCRATCH/nocreds.log" 2>&1; then
    fail "mvn deploy without credentials succeeded"
  elif grep -qE '401|Unauthorized' "$SCRATCH/nocreds.log"; then
    pass "mvn deploy without credentials fails with 401"
  else
    fail "mvn deploy without credentials failed, but not with 401"
    tail -6 "$SCRATCH/nocreds.log" | sed 's/^/       /'
  fi
fi

# ---------------------------------------------------------------
# Cooldown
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
  if cooldown_start maven_proxy; then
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
      for repo in maven_proxy maven_group; do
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
        # the real client
        ssettings="$SCRATCH/settings-$repo.xml"
        write_settings "$ssettings" "$repo" yes
        crepo="$SCRATCH/m2-cooldown-$repo"
        if mvnc "$ssettings" "$crepo" dependency:get "-Dartifact=$g:$a:$FRESH_V:$ext" -Dtransitive=false >"$SCRATCH/cd-fresh.log" 2>&1; then
          fail "$repo: mvn dependency:get of the fresh version $FRESH_V succeeded"
        elif grep -q '403' "$SCRATCH/cd-fresh.log"; then
          pass "$repo: mvn dependency:get of the fresh version fails (403)"
        else
          fail "$repo: mvn dependency:get of the fresh version failed, but not with 403"
          tail -6 "$SCRATCH/cd-fresh.log" | sed 's/^/       /'
        fi
        if mvnc "$ssettings" "$crepo" dependency:get "-Dartifact=$g:$a:$OLD_V:$ext" -Dtransitive=false >"$SCRATCH/cd-old.log" 2>&1; then
          pass "$repo: mvn dependency:get of the old version $OLD_V succeeds"
        else
          fail "$repo: mvn dependency:get of the old version $OLD_V"
          tail -8 "$SCRATCH/cd-old.log" | sed 's/^/       /'
        fi
        if [ -s "$crepo/$gp/$OLD_V/$a-$OLD_V.$ext" ] && [ ! -e "$crepo/$gp/$FRESH_V/$a-$FRESH_V.$ext" ]; then
          pass "$repo: the old file is in the local repository, the fresh one is not"
        else
          fail "$repo: local repository content is wrong for $a $OLD_V / $FRESH_V"
        fi
      done
    fi
  fi
fi

summary maven
