# The Pantera image: Eclipse Temurin JRE 21 on Debian 13 (glibc) from Docker
# Hardened Images. Building it needs `docker login dhi.io` with a Docker
# account. The runtime image has no shell and no package manager; the build
# stage prepares everything it needs.
#
# The JDK is pinned to a release that carries the fix for CVE-2026-114938
# (21.0.13.1 or later), by tag and digest; scripts/check-jvm-cve-2026-114938.sh
# fails an older or an unpinned one. Raise all four FROM lines together for
# every JDK security release.

# The runtime base, read by the build stage for its user and group files.
FROM dhi.io/eclipse-temurin:21.0.13.1-debian13@sha256:8142e83a54809cefbfa06bc75e3b5e5f374bbb273b105f70a5cf98d754daf35c AS runtime-base

# jattach (jmap + jstack + jcmd + jinfo for a JRE), built from source: the
# release tag and the SHA-256 of its source archive (github.com/jattach/jattach,
# the "Source code (tar.gz)" of the v2.2 release, tag commit
# 030d74328bd6b04114f804ba1b4de2ddfa031b55; the release publishes no checksum:
# the hash was computed from one download of that archive). The binary is
# linked statically, for the architecture this stage runs on, and is the only
# file the runtime image takes from this stage.
FROM dhi.io/eclipse-temurin:21.0.13.1-jdk-debian13-dev@sha256:6ed16118772b11d9a377316db0a204b2526a4538eb02bf7f64643c24b89d9954 AS jattach
ARG TARGETARCH
ARG JATTACH_VERSION=2.2
ARG JATTACH_SHA256=dc29ebb4fe795a026698fd77d04072cfb39295276a541cfc5e77d20b1509a1cf
ENV LC_ALL=C
RUN apt-get update && \
    apt-get install -y --no-install-recommends ca-certificates curl gcc gzip libc6-dev make && \
    rm -rf /var/lib/apt/lists/*
WORKDIR /src
RUN case "${TARGETARCH}" in \
        amd64) machine=x86_64 ;; \
        arm64) machine=aarch64 ;; \
        *) echo "No jattach build for ${TARGETARCH}" && exit 1 ;; \
    esac && \
    test "$(uname -m)" = "${machine}" && \
    curl -fsSL -o jattach.tar.gz \
      "https://github.com/jattach/jattach/archive/refs/tags/v${JATTACH_VERSION}.tar.gz" && \
    echo "${JATTACH_SHA256}  jattach.tar.gz" | sha256sum -c - && \
    tar -xzf jattach.tar.gz --strip-components=1 --no-same-owner && \
    make CFLAGS="-O2 -static" && \
    ./build/jattach 2>&1 | grep -q "jattach ${JATTACH_VERSION} " && \
    install -D -m 0755 build/jattach /out/jattach

FROM dhi.io/eclipse-temurin:21.0.13.1-jdk-debian13-dev@sha256:6ed16118772b11d9a377316db0a204b2526a4538eb02bf7f64643c24b89d9954 AS build
ARG APM_VERSION=1.57.1
# Maven Central's elastic-apm-agent-${APM_VERSION}.jar.sha256
ARG APM_SHA256=5f8a297e015fc4e225a35f6f65f4ec46d716bbabb0b33c780e9173db621deb93

# The image sets a locale this stage does not have; its tools need none.
ENV LC_ALL=C
RUN apt-get update && \
    apt-get install -y --no-install-recommends ca-certificates curl gcc gzip libc6-dev && \
    rm -rf /var/lib/apt/lists/*

# pantera-start (the entrypoint) and pantera-health (the health probe), with
# their tests, as root and as the image's user.
WORKDIR /build
COPY src/docker/pantera-start.c src/docker/pantera-start-test.sh ./
RUN gcc -O2 -static -Wall -Wextra -Werror -o pantera-start pantera-start.c && \
    bash pantera-start-test.sh ./pantera-start && \
    setpriv --reuid=2021 --regid=2020 --clear-groups bash pantera-start-test.sh ./pantera-start

# The files of the runtime image, under /rootfs.
RUN mkdir -p /rootfs/etc /rootfs/usr/local/bin /rootfs/opt/apm \
      /rootfs/etc/pantera /rootfs/usr/lib/pantera /rootfs/home/pantera \
      /rootfs/var/pantera/logs/dumps /rootfs/var/pantera/cache/tmp && \
    install -m 0755 pantera-start /rootfs/usr/local/bin/pantera-start && \
    ln -s pantera-start /rootfs/usr/local/bin/pantera-health && \
    curl -fsSL -o /rootfs/opt/apm/elastic-apm-agent.jar \
      "https://repo1.maven.org/maven2/co/elastic/apm/elastic-apm-agent/${APM_VERSION}/elastic-apm-agent-${APM_VERSION}.jar" && \
    echo "${APM_SHA256}  /rootfs/opt/apm/elastic-apm-agent.jar" | sha256sum -c -

COPY --from=jattach /out/jattach /rootfs/usr/local/bin/jattach

# The image's user and group, pantera (2021:2020), as in the earlier images.
COPY --from=runtime-base /etc/passwd /etc/group /rootfs/etc/
RUN echo 'pantera:x:2021:2020::/home/pantera:/sbin/nologin' >> /rootfs/etc/passwd && \
    echo 'pantera:x:2020:pantera' >> /rootfs/etc/group && \
    chown -R 2021:2020 /rootfs/etc/pantera /rootfs/usr/lib/pantera /rootfs/home/pantera \
      /rootfs/var/pantera /rootfs/opt/apm/elastic-apm-agent.jar && \
    chmod 2755 /rootfs/home/pantera

FROM dhi.io/eclipse-temurin:21.0.13.1-debian13@sha256:8142e83a54809cefbfa06bc75e3b5e5f374bbb273b105f70a5cf98d754daf35c
ARG JAR_FILE

COPY --from=build /rootfs/ /

ENV JVM_ARGS="-XX:+UseG1GC -XX:MaxGCPauseMillis=300 \
  -XX:G1HeapRegionSize=16m \
  -XX:+UseStringDeduplication -XX:+ParallelRefProcEnabled \
  -XX:+UseContainerSupport -XX:MaxRAMPercentage=75.0 \
  -XX:+ExitOnOutOfMemoryError -XX:+HeapDumpOnOutOfMemoryError \
  -XX:HeapDumpPath=/var/pantera/logs/dumps/heapdump.hprof \
  -Xlog:gc*:file=/var/pantera/logs/gc.log:time,uptime:filecount=5,filesize=100m \
  -Djava.io.tmpdir=/var/pantera/cache/tmp \
  -Dvertx.cacheDirBase=/var/pantera/cache/tmp \
  -Dio.netty.allocator.maxOrder=11 \
  -Dio.netty.leakDetection.level=simple"

ENV TMPDIR=/var/pantera/cache/tmp
ENV PANTERA_VERSION=2.2.21

USER 2021:2020

COPY target/dependency  /usr/lib/pantera/lib
COPY target/${JAR_FILE} /usr/lib/pantera/pantera.jar

VOLUME /var/pantera /etc/pantera
WORKDIR /var/pantera

EXPOSE 8080 8086

# Default ulimit values (will be raised to Docker's hard limit at runtime)
ENV ULIMIT_NOFILE=1048576
ENV ULIMIT_NPROC=65536

# pantera-start (src/docker/pantera-start.c) does what the shell command of
# the earlier images did, then runs the CMD in its place, so Java is process 1:
# it raises the limits to ULIMIT_NOFILE / ULIMIT_NPROC (or to the hard
# limits) and prints them, gives a -XX:HeapDumpPath=<name>.hprof in JVM_ARGS
# the start time and host name (the JVM never overwrites a dump), and replaces
# the argument "$JVM_ARGS" with the words of JVM_ARGS, split as sh splits an
# unquoted $JVM_ARGS. CMD is in exec form: nothing else expands "$JVM_ARGS".
#
# -Dorg.bouncycastle.native.cpu_variant=java keeps BouncyCastle on its Java
# implementation, as in every earlier image: its native libraries, built for
# glibc, could not load on the Alpine base those images had. Moving to the
# native code is a change of its own.
ENTRYPOINT ["/usr/local/bin/pantera-start"]
CMD ["java", \
  "-javaagent:/opt/apm/elastic-apm-agent.jar", \
  "$JVM_ARGS", \
  "-Dorg.bouncycastle.native.cpu_variant=java", \
  "--add-opens", "java.base/java.util=ALL-UNNAMED", \
  "--add-opens", "java.base/java.security=ALL-UNNAMED", \
  "-cp", "/usr/lib/pantera/pantera.jar:/usr/lib/pantera/lib/*", \
  "com.auto1.pantera.VertxMain", \
  "--config-file=/etc/pantera/pantera.yml", \
  "--port=8080", \
  "--api-port=8086"]
