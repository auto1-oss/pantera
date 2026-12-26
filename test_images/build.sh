#!/bin/bash -e
baseDir="$(dirname $0)"
cd "$baseDir"

# The S3 integration tests run a MinIO server inside the client images
# (prepMinio.sh). Its binaries come as a tarball with bin/minio and bin/mc.
# MinIO no longer publishes community binaries or images, so
# Dockerfile.minio builds them from their official source (the Go module
# proxy), pinned and hash-checked, for this machine's architecture.
# MINIO_FIXTURE names another tarball with the same layout instead.
MINIO_FIXTURE="${MINIO_FIXTURE:-../pantera-main/src/test/resources/minio-bin-20231120.tgz}"
if [ ! -s "$MINIO_FIXTURE" ]; then
  mkdir -p ./_minio
  docker build --progress=plain -t "pantera/minio-bin:20231120" -f ./Dockerfile.minio ./_minio
  rm -rf ./_minio
  docker run --rm "pantera/minio-bin:20231120" cat /minio-bin-20231120.tgz > "$MINIO_FIXTURE.part"
  mv "$MINIO_FIXTURE.part" "$MINIO_FIXTURE"
fi
# Copies the MinIO tarball and its setup script into a build context.
minio() {
  cp -fv "$MINIO_FIXTURE" "$1/minio-bin-20231120.tgz"
  cp -fv ./prepMinio.sh "$1/"
}

# The Pantera server image TestDeployment starts, built from this source with
# the definition of the published image. Its base images come from dhi.io:
# run `docker login dhi.io` once before.
PANTERA_TESTS_IMAGE="${PANTERA_TESTS_IMAGE:-pantera/pantera-tests:1.0-SNAPSHOT}"
(cd .. && mvn -B -q package -pl pantera-main -am -DskipTests -Pdocker-build)
JAR_FILE="$(cd ../pantera-main/target && ls pantera-main-*.jar | grep -v -e sources -e javadoc | head -1)"
docker build --progress=plain --build-arg JAR_FILE="$JAR_FILE" \
  -t "$PANTERA_TESTS_IMAGE" ../pantera-main -f ../pantera-main/Dockerfile

# AppCDS for the test server, as the image Dockerfile-tests built until 2.2.20:
# run Pantera once for a moment so the JVM writes an archive of the classes it
# loaded, then commit the archive into the image and add
# -XX:SharedArchiveFile=<archive> to the image's own start command (read from
# the image, so the command stays the published one). The published image has
# none (the Dockerfile has no shell to run the JVM in); the archive only
# speeds up the start of each test container. Without the archive the JVM
# starts as before: any failure in this step is a warning and leaves the image
# as the Dockerfile built it. Both the archive and the image are for this
# machine's architecture.
add_appcds() {
  local cont="pantera-tests-appcds-$$" file="/usr/lib/pantera/pantera-d.jsa" out cmd
  docker rm -f -v "$cont" > /dev/null 2>&1 || :
  cmd=$(docker inspect --format '{{json .Config.Cmd}}' "$PANTERA_TESTS_IMAGE") || return 1
  case "$cmd" in
    '["java",'*) ;;
    *) echo "the image's start command does not begin with java: $cmd"; return 1 ;;
  esac
  docker create --name "$cont" "$PANTERA_TESTS_IMAGE" \
    java "-XX:ArchiveClassesAtExit=$file" -Dorg.bouncycastle.native.cpu_variant=java \
    --add-opens java.base/java.util=ALL-UNNAMED --add-opens java.base/java.security=ALL-UNNAMED \
    -cp "/usr/lib/pantera/pantera.jar:/usr/lib/pantera/lib/*" com.auto1.pantera.VertxMain \
    --config-file=/etc/pantera/pantera.yml --port=8080 --api-port=8086 > /dev/null || return 1
  (sleep 30; docker stop -t 30 "$cont" > /dev/null 2>&1) &
  local timer=$!
  out=$(docker start -a "$cont" 2>&1 | tail -n 5) || :
  kill "$timer" > /dev/null 2>&1 || :
  wait "$timer" > /dev/null 2>&1 || :
  if ! docker cp "$cont:$file" - > /dev/null 2>&1; then
    echo "the JVM wrote no archive; last output: $out"
    docker rm -f -v "$cont" > /dev/null 2>&1 || :
    return 1
  fi
  docker commit \
    --change "CMD $(printf '%s' "$cmd" | sed "s#^\[\"java\",#[\"java\",\"-XX:SharedArchiveFile=$file\",#")" \
    "$cont" "$PANTERA_TESTS_IMAGE" > /dev/null || { docker rm -f -v "$cont" > /dev/null 2>&1; return 1; }
  docker rm -f -v "$cont" > /dev/null 2>&1 || :
}
add_appcds || echo "WARNING: no AppCDS for $PANTERA_TESTS_IMAGE (see above); it starts without it"

rm -rf ./_context

mkdir -p ./_context/projects
cp -rfv ../pantera-main/src/test/resources/helloworld-src  ../pantera-main/src/test/resources/snapshot-src _context/projects
cp -rfv ../maven-adapter/src/test/resources-binary/helloworld-src _context/projects/helloworld-adapter
sed -i.bak 's/host.testcontainers.internal:%d/localhost:8080/' _context/projects/helloworld-adapter/pom.xml.template
rm -f _context/projects/helloworld-adapter/pom.xml.template.bak
mv -v _context/projects/helloworld-adapter/pom.xml.template _context/projects/helloworld-adapter/pom.xml
cp -rfv ../pantera-main/src/test/resources/com/auto1/pantera ../pantera-main/src/test/resources/maven _context
cp -fv ./fetchPomDeps.sh _context/
echo '<settings></settings>' > _context/settings.xml
MAVER_VER="1.0"
docker build --progress=plain --build-arg MAVER_VER="$MAVER_VER" -t "pantera/maven-tests:$MAVER_VER" _context -f ./Dockerfile.maven

rm -rf ./_context

mkdir -p ./_context/adapter
cp -rfv ../pantera-main/src/test/resources/conda ./_context/ # example-project; *.bz2; etc.
cp -rfv ../conda-adapter/src/test/resources-binary/example-project ./_context/adapter/
minio ./_context
CONDA_VER="1.0"
docker build --progress=plain --platform linux/amd64 --build-arg CONDA_VER="$CONDA_VER" -t "pantera/conda-tests:$CONDA_VER" _context -f ./Dockerfile.conda

rm -rf ./_context

mkdir -p ./_context/adapter
cp -rfv ../pantera-main/src/test/resources/rpm ./_context/
cp -rfv ../rpm-adapter/src/test/resources-binary/ ./_context/adapter
minio ./_context
RPM_FVER="1.0"
docker build --progress=plain --platform linux/amd64 --build-arg RPM_FVER="$RPM_FVER" -t "pantera/rpm-tests-fedora:$RPM_FVER" _context -f ./Dockerfile.rpm_fedora

rm -rf ./_context

mkdir -p ./_context/adapter
cp -rfv ../pantera-main/src/test/resources/rpm ./_context/
cp -rfv ../rpm-adapter/src/test/resources-binary/ ./_context/adapter
minio ./_context
RPM_UVER="1.0"
docker build --progress=plain --platform linux/amd64 --build-arg RPM_UVER="$RPM_UVER" -t "pantera/rpm-tests-ubi:$RPM_UVER" _context -f ./Dockerfile.rpm_fedora

rm -rf ./_context

mkdir -p ./_context/adapter
cp -rfv ../pantera-main/src/test/resources/debian ./_context/
cp -rfv ../debian-adapter/src/test/resources/ ./_context/adapter
minio ./_context
DEB_VER="1.0"
docker build --progress=plain --platform linux/amd64 --build-arg DEB_VER="$DEB_VER" -t "pantera/deb-tests:$DEB_VER" _context -f ./Dockerfile.debian

rm -rf ./_context

mkdir -p ./_context/adapter
cp -rfv ../pantera-main/src/test/resources/conan ./_context/
cp -rfv ../conan-adapter/src/test/resources/ ./_context/adapter
minio ./_context
CONAN_VER="1.0"
# Always linux/amd64, as the conda, rpm and deb images: the image takes
# zlib/1.2.13 prebuilt from conancenter, which has it for x86-64 only, and
# ConanITCase checks for that package id. On an arm64 host Docker runs it
# emulated (Rosetta, QEMU binfmt).
docker build --progress=plain --platform linux/amd64 --build-arg CONAN_VER="$CONAN_VER" -t "pantera/conan-tests:$CONAN_VER" _context -f ./Dockerfile.conan

rm -rf ./_context

mkdir -p ./_context/adapter
cp -rfv ../pantera-main/src/test/resources/pypi-repo ./_context/
cp -rfv ../pypi-adapter/src/test/resources/ ./_context/adapter
minio ./_context
PYPI_VER="1.0"
docker build --progress=plain --build-arg PYPI_VER="$PYPI_VER" -t "pantera/pypi-tests:$PYPI_VER" _context -f ./Dockerfile.pypi

rm -rf ./_context

mkdir -p ./_context/adapter
cp -rfv ../pantera-main/src/test/resources/docker ./_context/
cp -rfv ../docker-adapter/src/test/resources/ ./_context/adapter
minio ./_context
DOCKER_VER="1.0"
docker build --progress=plain --build-arg DOCKER_VER="$DOCKER_VER" -t "pantera/docker-tests:$DOCKER_VER" _context -f ./Dockerfile.docker
# Caching test images. Needs privileged mode.
TMP_CONT="local-pantera-docker-test-cache"
docker stop "$TMP_CONT" || :
docker container rm "$TMP_CONT" || :
docker run --name "$TMP_CONT" --privileged pantera/docker-tests:1.0 sh -ec 'rc-service docker start; timeout 60 sh -c "until docker info >/dev/null 2>&1; do sleep 0.5; done"; docker pull alpine:3.11; docker pull alpine:3.19.1; docker pull debian:stable-slim; rc-service docker stop; sleep 2'
hash=$(docker commit "$TMP_CONT")
docker tag "$hash" "pantera/docker-tests:$DOCKER_VER"
docker stop "$TMP_CONT"
docker container rm "$TMP_CONT"

rm -rf ./_context

mkdir -p ./_context/adapter
cp -rfv ../pantera-main/src/test/resources/file-repo ./_context/
cp -rfv ../pypi-adapter/src/test/resources/ ./_context/adapter
FILE_VER="1.0"
docker build --progress=plain --build-arg FILE_VER="$FILE_VER" -t "pantera/file-tests:$FILE_VER" _context -f ./Dockerfile.file

rm -rf ./_context

mkdir -p ./_context/adapter
cp -rfv ../pantera-main/src/test/resources/helm ./_context/
cp -rfv ../helm-adapter/src/test/resources/ ./_context/adapter
HELM_VER="1.0"
docker build --progress=plain --build-arg FILE_VER="$HELM_VER" -t "pantera/helm-tests:$HELM_VER" _context -f ./Dockerfile.helm

rm -rf ./_context
