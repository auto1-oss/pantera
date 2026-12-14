## Pantera test images

The integration tests (`*IT.java`, `*ITCase.java`, run with `-Pitcase`) start Pantera and the
clients of each repository type in containers. This folder builds those images.

- `pantera/pantera-tests:1.0-SNAPSHOT`: the Pantera server `TestDeployment` starts, built from
  the current source with `pantera-main/Dockerfile-tests`.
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

### Signing keys

Pantera does not start without its RS256 token key pair. The tests generate a throwaway pair
per run (`TestJwtKeys`): `TestDeployment` copies it into the container at
`/etc/pantera/keys/` and sets `JWT_PRIVATE_KEY_PATH` and `JWT_PUBLIC_KEY_PATH`, as
`docker-compose` does for the real image. No key is stored in the repository.

### MinIO for the S3 tests

The `*S3ITCase` tests run a MinIO server inside the client image. `prepMinio.sh` unpacks it
from `minio-bin-20231120.txz`, a tarball holding `bin/minio` and `bin/mc` (linux-amd64,
MinIO `RELEASE.2023-11-20T22-40-07Z`, mc `RELEASE.2023-11-20T16-30-59Z`).

The tarball is not in this repository. `build.sh` restores it from the upstream Artipie history
(`git fetch upstream`, remote `https://github.com/artipie/artipie.git`) into
`pantera-main/src/test/resources/minio-bin-20231120.txz` and checks its SHA-256
(`3190fccd92a41bcc6ab212313a8fcf74b2efb4308dab5d93b6146990b8b31003`). Set `MINIO_FIXTURE` to
use another tarball with the same layout.

Without the tarball the images build without MinIO and only the `*S3ITCase` tests fail. On an
arm64 machine the amd64 binaries need amd64 emulation in the container runtime (OrbStack and
Docker Desktop with Rosetta have it).

## Updating images

1. Update the Dockerfile of the repository type.
2. Update the image version in `build.sh` and in the tests that use it.
3. Build the images with `./build.sh` and run the tests.
4. Update the image version in `upload.sh` if the image is published.
