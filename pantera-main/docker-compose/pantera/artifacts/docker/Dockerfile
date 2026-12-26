# Image of the Docker client test: test.sh builds it with a unique BUILD_ID
# and pushes it to docker_local. The base image comes through docker_group:
# a small, old, pinned tag, so cooldown never blocks it.
ARG BASE_IMAGE=localhost:8081/docker_group/library/busybox:1.36.1
FROM ${BASE_IMAGE}
ARG BUILD_ID=local
RUN echo "$BUILD_ID" > /build-id
CMD ["cat", "/build-id"]
