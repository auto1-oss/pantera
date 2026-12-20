## Pantera test images

The integration tests (`*IT.java`, `*ITCase.java`, run with `-Pitcase`) start Pantera and the
clients of each repository type in containers. This folder builds those images.

- `pantera/pantera-tests:1.0-SNAPSHOT`: the Pantera server `TestDeployment` starts, built from
  the current source with `pantera-main/Dockerfile`, the definition of the published image. Its
  base images come from Docker Hardened Images: run `docker login dhi.io` (any Docker account)
  once before `build.sh`. The image has no shell; `TestDeployment` waits for Pantera's start
  message instead of running commands in it. `build.sh` then runs the server once for a moment,
  commits the AppCDS archive of the classes it loaded into the image and starts the JVM with
  it (the published image has no archive).
- One client image per repository type (`pantera/maven-tests:1.0`, `pantera/conda-tests:1.0`,
  ...). They hold the client and the packages the tests need, so a test run downloads little.
  For the maven client, an AppCDS cache and tier-1 JIT shorten the start of every test.

Usage, from the repository root:

```
cd test_images && ./build.sh && cd ..
mvn clean verify -Pitcase -T 1C
```

`build.sh` runs on Linux and macOS. Build again after a change to the server code, or the
`TestDeployment` tests run the old server.

The client images whose tests check x86-64 packages are always `linux/amd64`:
`pantera/conda-tests` (the tests upload and install `linux-64` packages),
`pantera/deb-tests` (the fixtures are `amd64` packages), `pantera/rpm-tests-fedora` and
`pantera/rpm-tests-ubi` (`x86_64` packages), and `pantera/conan-tests` (it takes
`zlib/1.2.13` prebuilt from conancenter, which has that package for x86-64 only, and
`ConanITCase` checks for its package id). The other images are built for the machine's
architecture. On an arm64 machine Docker runs the `amd64` images emulated (Rosetta on Docker
Desktop and OrbStack, QEMU binfmt on Linux).

CI does not build these images or run the `itcase` profile: it runs the unit tests, PMD and
the license check (`.github/workflows/ci.yml`). Run the integration tests locally.

### Signing keys

Pantera does not start without its RS256 token key pair. The tests generate a throwaway pair
per run (`TestJwtKeys`): `TestDeployment` copies it into the container at
`/etc/pantera/keys/` and sets `JWT_PRIVATE_KEY_PATH` and `JWT_PUBLIC_KEY_PATH`, as
`docker-compose` does for the real image. No key is stored in the repository.

### MinIO for the S3 tests

The `*S3ITCase` tests run a MinIO server inside the client image. `prepMinio.sh` unpacks it
from `minio-bin-20231120.tgz`, a gzip tarball holding `bin/minio` and `bin/mc`.

MinIO no longer publishes its community binaries or images (`dl.min.io` answers `410 Gone`,
and the official images cannot be pulled). `build.sh` therefore builds them with
`Dockerfile.minio` from their official source, the Go module proxy, at the releases the tests
were written against: minio `RELEASE.2023-11-20T22-40-07Z` (commit `f56a182b719c`) and mc
`RELEASE.2023-11-20T16-30-59Z` (commit `937b34616f01`). Each module must match its pinned
hash, the one the Go checksum database records, and the Go image is pinned by digest. The
binaries are built for the machine's architecture, amd64 or arm64.

The tarball is written to `pantera-main/src/test/resources/minio-bin-20231120.tgz` (ignored by
git) and reused by later runs. Set `MINIO_FIXTURE` to use another tarball with the same layout.

## Updating images

1. Update the Dockerfile of the repository type.
2. Update the image version in `build.sh` and in the tests that use it.
3. Build the images with `./build.sh` and run the tests.
4. Update the image version in `upload.sh` if the image is published.
