#!/bin/bash -e
baseDir="$(dirname $0)"
cd "$baseDir"

# The S3 integration tests run a MinIO server inside the client images
# (prepMinio.sh). Its binaries come as a tarball with bin/minio and bin/mc:
# MINIO_FIXTURE names it. The tarball is not in this repository: by default
# it is restored from the upstream Artipie history (the `upstream` remote,
# https://github.com/artipie/artipie) and checked against its SHA-256.
# Without it the images still build, without MinIO, and only the *S3ITCase
# tests fail. See README.md.
MINIO_FIXTURE="${MINIO_FIXTURE:-../pantera-main/src/test/resources/minio-bin-20231120.txz}"
MINIO_UPSTREAM="127171085:artipie-main/src/test/resources/minio-bin-20231120.txz"
MINIO_SHA256="3190fccd92a41bcc6ab212313a8fcf74b2efb4308dab5d93b6146990b8b31003"
sha256() {
  if command -v sha256sum >/dev/null; then sha256sum "$1"; else shasum -a 256 "$1"; fi | cut -d' ' -f1
}
if [ ! -s "$MINIO_FIXTURE" ] && git cat-file -e "$MINIO_UPSTREAM" 2>/dev/null; then
  git cat-file -p "$MINIO_UPSTREAM" > "$MINIO_FIXTURE.part"
  if [ "$(sha256 "$MINIO_FIXTURE.part")" = "$MINIO_SHA256" ]; then
    mv "$MINIO_FIXTURE.part" "$MINIO_FIXTURE"
    echo "Restored the MinIO fixture from the upstream history: $MINIO_FIXTURE"
  else
    rm -f "$MINIO_FIXTURE.part"
    echo "The upstream MinIO fixture does not match its SHA-256, not used" >&2
  fi
fi
if [ ! -s "$MINIO_FIXTURE" ]; then
  echo "WARNING: no MinIO fixture at $MINIO_FIXTURE: the images build without MinIO" >&2
  echo "and the *S3ITCase tests fail. Run 'git fetch upstream' or set MINIO_FIXTURE." >&2
fi
# Copies the MinIO tarball, or an empty one prepMinio.sh skips, into a context.
minio() {
  if [ -s "$MINIO_FIXTURE" ]; then
    cp -fv "$MINIO_FIXTURE" "$1/minio-bin-20231120.txz"
  else
    : > "$1/minio-bin-20231120.txz"
  fi
  cp -fv ./prepMinio.sh "$1/"
}

# The Pantera server image TestDeployment starts, built from this source.
(cd .. && mvn -B -q package -pl pantera-main -am -DskipTests -Pdocker-build)
JAR_FILE="$(cd ../pantera-main/target && ls pantera-main-*.jar | grep -v -e sources -e javadoc | head -1)"
docker build --progress=plain --build-arg JAR_FILE="$JAR_FILE" \
  -t "pantera/pantera-tests:1.0-SNAPSHOT" ../pantera-main -f ../pantera-main/Dockerfile-tests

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
docker build --progress=plain --build-arg CONDA_VER="$CONDA_VER" -t "pantera/conda-tests:$CONDA_VER" _context -f ./Dockerfile.conda

rm -rf ./_context

mkdir -p ./_context/adapter
cp -rfv ../pantera-main/src/test/resources/rpm ./_context/
cp -rfv ../rpm-adapter/src/test/resources-binary/ ./_context/adapter
minio ./_context
RPM_FVER="1.0"
docker build --progress=plain --build-arg RPM_FVER="$RPM_FVER" -t "pantera/rpm-tests-fedora:$RPM_FVER" _context -f ./Dockerfile.rpm_fedora

rm -rf ./_context

mkdir -p ./_context/adapter
cp -rfv ../pantera-main/src/test/resources/rpm ./_context/
cp -rfv ../rpm-adapter/src/test/resources-binary/ ./_context/adapter
minio ./_context
RPM_UVER="1.0"
docker build --progress=plain --build-arg RPM_UVER="$RPM_UVER" -t "pantera/rpm-tests-ubi:$RPM_UVER" _context -f ./Dockerfile.rpm_fedora

rm -rf ./_context

mkdir -p ./_context/adapter
cp -rfv ../pantera-main/src/test/resources/debian ./_context/
cp -rfv ../debian-adapter/src/test/resources/ ./_context/adapter
minio ./_context
DEB_VER="1.0"
docker build --progress=plain --build-arg DEB_VER="$DEB_VER" -t "pantera/deb-tests:$DEB_VER" _context -f ./Dockerfile.debian

rm -rf ./_context

mkdir -p ./_context/adapter
cp -rfv ../pantera-main/src/test/resources/conan ./_context/
cp -rfv ../conan-adapter/src/test/resources/ ./_context/adapter
minio ./_context
CONAN_VER="1.0"
docker build --progress=plain --build-arg CONAN_VER="$CONAN_VER" -t "pantera/conan-tests:$CONAN_VER" _context -f ./Dockerfile.conan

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
docker run --name "$TMP_CONT" --privileged pantera/docker-tests:1.0 sh -c 'rc-service docker start;sleep 0.5;docker pull alpine:3.11;docker pull alpine:3.19.1;docker pull debian:stable-slim;rc-service docker stop;sleep 0.5;'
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
