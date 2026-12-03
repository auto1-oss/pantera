/*
 * Copyright (c) 2025-2026 Auto1 Group
 * Maintainers: Auto1 DevOps Team
 * Lead Maintainer: Ayd Asraf
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License v3.0.
 *
 * Originally based on Artipie (https://github.com/artipie/artipie), MIT License.
 */
package com.auto1.pantera.http.slice;

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.RsStatus;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqMethod;
import com.auto1.pantera.metrics.MicrometerMetrics;
import io.micrometer.prometheus.PrometheusConfig;
import io.micrometer.prometheus.PrometheusMeterRegistry;
import io.reactivex.Flowable;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Optional;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * What {@link RepoMetricsSlice} records, read from a Prometheus scrape as
 * the metrics endpoint serves it. Every test uses a repository name of its
 * own, because the registry is shared by the class (one JVM per test class
 * in this module).
 *
 * @since 2.2.20
 */
final class RepoMetricsSlicePrometheusTest {

    /**
     * Registry the metrics endpoint would scrape.
     */
    private static PrometheusMeterRegistry registry;

    @BeforeAll
    static void metrics() {
        RepoMetricsSlicePrometheusTest.registry =
            new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        MicrometerMetrics.initialize(RepoMetricsSlicePrometheusTest.registry);
    }

    @Test
    void perRepositoryRequestsReachPrometheus() {
        MicrometerMetrics.getInstance().recordHttpRequest("GET", "200", 5L);
        RepoMetricsSlicePrometheusTest.send(
            new RepoMetricsSlice(
                (line, headers, body) -> ResponseBuilder.ok().textBody("abc").completedFuture(),
                "maven", "maven"
            ),
            RqMethod.GET, "/maven/a.jar", Headers.EMPTY, Content.EMPTY
        );
        MatcherAssert.assertThat(
            "one request of the repository, with its tags",
            RepoMetricsSlicePrometheusTest.value(
                "pantera_repo_requests_total", "repo_name=\"maven\"", "repo_type=\"maven\"",
                "method=\"GET\"", "status_code=\"200\""
            ),
            new IsEqual<>(Optional.of(1.0))
        );
        MatcherAssert.assertThat(
            "the all-traffic series is still there, without repository tags",
            RepoMetricsSlicePrometheusTest.scrape().lines().anyMatch(
                line -> line.startsWith("pantera_http_requests_total{")
                    && !line.contains("repo_name=")
            ),
            new IsEqual<>(true)
        );
    }

    @Test
    void memberCallOfAGroupIsNotCounted() {
        RepoMetricsSlicePrometheusTest.send(
            RepoMetricsSlicePrometheusTest.serving("maven-member"),
            RqMethod.GET, "/maven-member/a.jar",
            Headers.from(EcsLoggingSlice.INTERNAL_ROUTING_HEADER, "true"), Content.EMPTY
        );
        MatcherAssert.assertThat(
            "no request counted",
            RepoMetricsSlicePrometheusTest.value(
                "pantera_repo_requests_total", "repo_name=\"maven-member\""
            ),
            new IsEqual<>(Optional.empty())
        );
        MatcherAssert.assertThat(
            "no download counted",
            RepoMetricsSlicePrometheusTest.value(
                "pantera_artifact_downloads_total", "repo_name=\"maven-member\""
            ),
            new IsEqual<>(Optional.empty())
        );
        MatcherAssert.assertThat(
            "no downloaded bytes counted",
            RepoMetricsSlicePrometheusTest.value(
                "pantera_repo_bytes_downloaded_bytes_total", "repo_name=\"maven-member\""
            ),
            new IsEqual<>(Optional.empty())
        );
    }

    @Test
    void clientRequestIsCounted() {
        RepoMetricsSlicePrometheusTest.send(
            RepoMetricsSlicePrometheusTest.serving("maven-client"),
            RqMethod.GET, "/maven-client/a.jar", Headers.EMPTY, Content.EMPTY
        );
        MatcherAssert.assertThat(
            RepoMetricsSlicePrometheusTest.value(
                "pantera_repo_requests_total", "repo_name=\"maven-client\""
            ),
            new IsEqual<>(Optional.of(1.0))
        );
    }

    @Test
    void getCountsOneDownloadAndItsBytes() {
        RepoMetricsSlicePrometheusTest.send(
            RepoMetricsSlicePrometheusTest.answering("get-repo", 1000),
            RqMethod.GET, "/get-repo/a.jar", Headers.EMPTY, Content.EMPTY
        );
        MatcherAssert.assertThat(
            "one download",
            RepoMetricsSlicePrometheusTest.value(
                "pantera_artifact_downloads_total", "repo_name=\"get-repo\""
            ),
            new IsEqual<>(Optional.of(1.0))
        );
        MatcherAssert.assertThat(
            "its bytes once",
            RepoMetricsSlicePrometheusTest.value(
                "pantera_repo_bytes_downloaded_bytes_total", "repo_name=\"get-repo\""
            ),
            new IsEqual<>(Optional.of(1000.0))
        );
        MatcherAssert.assertThat(
            "one size sample",
            RepoMetricsSlicePrometheusTest.value(
                "pantera_artifact_size_bytes_count", "repo_name=\"get-repo\"",
                "operation=\"download\""
            ),
            new IsEqual<>(Optional.of(1.0))
        );
    }

    @Test
    void downloadWithoutLengthCountsTheBytesSent() {
        RepoMetricsSlicePrometheusTest.send(
            new RepoMetricsSlice(
                (line, headers, body) -> ResponseBuilder.ok()
                    .body(
                        new Content.From(
                            Flowable.just(
                                ByteBuffer.wrap(new byte[512]), ByteBuffer.wrap(new byte[512])
                            )
                        )
                    )
                    .completedFuture(),
                "streamed-repo", "npm"
            ),
            RqMethod.GET, "/streamed-repo/pkg/-/pkg-1.0.0.tgz", Headers.EMPTY, Content.EMPTY
        );
        MatcherAssert.assertThat(
            "one download: npm tarballs and upstream answers relayed on a cache miss"
                + " carry no length",
            RepoMetricsSlicePrometheusTest.value(
                "pantera_artifact_downloads_total", "repo_name=\"streamed-repo\""
            ),
            new IsEqual<>(Optional.of(1.0))
        );
        MatcherAssert.assertThat(
            "the bytes the body carried",
            RepoMetricsSlicePrometheusTest.value(
                "pantera_repo_bytes_downloaded_bytes_total", "repo_name=\"streamed-repo\""
            ),
            new IsEqual<>(Optional.of(1024.0))
        );
    }

    @Test
    void redirectedDownloadIsCounted() {
        RepoMetricsSlicePrometheusTest.send(
            new RepoMetricsSlice(
                (line, headers, body) -> ResponseBuilder.found()
                    .header("Location", "https://bucket.example/blob?X-Amz-Signature=abc")
                    .completedFuture(),
                "redirect-repo", "docker"
            ),
            RqMethod.GET, "/redirect-repo/v2/app/blobs/sha256:abc", Headers.EMPTY, Content.EMPTY
        );
        MatcherAssert.assertThat(
            "one download: the storage sends the bytes",
            RepoMetricsSlicePrometheusTest.value(
                "pantera_artifact_downloads_total", "repo_name=\"redirect-repo\""
            ),
            new IsEqual<>(Optional.of(1.0))
        );
        MatcherAssert.assertThat(
            "no bytes: none passed through Pantera",
            RepoMetricsSlicePrometheusTest.value(
                "pantera_repo_bytes_downloaded_bytes_total", "repo_name=\"redirect-repo\""
            ),
            new IsEqual<>(Optional.empty())
        );
    }

    @Test
    void dockerChunkCountsAsAnUpload() {
        RepoMetricsSlicePrometheusTest.send(
            RepoMetricsSlicePrometheusTest.reading("docker-push", "docker", RsStatus.ACCEPTED),
            RqMethod.PATCH, "/docker-push/v2/app/blobs/uploads/0f3c", Headers.EMPTY,
            new Content.From(new byte[4096])
        );
        MatcherAssert.assertThat(
            "one upload",
            RepoMetricsSlicePrometheusTest.value(
                "pantera_artifact_uploads_total", "repo_name=\"docker-push\""
            ),
            new IsEqual<>(Optional.of(1.0))
        );
        MatcherAssert.assertThat(
            "the layer's bytes",
            RepoMetricsSlicePrometheusTest.value(
                "pantera_repo_bytes_uploaded_bytes_total", "repo_name=\"docker-push\""
            ),
            new IsEqual<>(Optional.of(4096.0))
        );
    }

    @Test
    void npmRegistryCallsAreNotUploads() {
        RepoMetricsSlicePrometheusTest.send(
            RepoMetricsSlicePrometheusTest.reading("npm-api", "npm-group", RsStatus.OK),
            RqMethod.POST, "/npm-api/-/npm/v1/security/audits/quick", Headers.EMPTY,
            new Content.From(new byte[300])
        );
        RepoMetricsSlicePrometheusTest.send(
            RepoMetricsSlicePrometheusTest.reading("npm-api", "npm-group", RsStatus.CREATED),
            RqMethod.PUT, "/npm-api/-/user/org.couchdb.user:alice", Headers.EMPTY,
            new Content.From(new byte[100])
        );
        RepoMetricsSlicePrometheusTest.send(
            RepoMetricsSlicePrometheusTest.reading("npm-api", "npm-group", RsStatus.OK),
            RqMethod.PUT, "/npm-api/pkg/-rev/3-abc", Headers.EMPTY,
            new Content.From(new byte[100])
        );
        MatcherAssert.assertThat(
            "audit, login and unpublish store no package",
            RepoMetricsSlicePrometheusTest.value(
                "pantera_artifact_uploads_total", "repo_name=\"npm-api\""
            ),
            new IsEqual<>(Optional.empty())
        );
    }

    @Test
    void npmPublishIsAnUpload() {
        RepoMetricsSlicePrometheusTest.send(
            RepoMetricsSlicePrometheusTest.reading("npm-pub", "npm", RsStatus.OK),
            RqMethod.PUT, "/npm-pub/@scope/pkg", Headers.EMPTY, new Content.From(new byte[500])
        );
        RepoMetricsSlicePrometheusTest.send(
            RepoMetricsSlicePrometheusTest.reading("npm-pub", "npm", RsStatus.CREATED),
            RqMethod.PUT, "/npm-pub/pkg/-/pkg-1.0.0.tgz", Headers.EMPTY,
            new Content.From(new byte[500])
        );
        MatcherAssert.assertThat(
            RepoMetricsSlicePrometheusTest.value(
                "pantera_artifact_uploads_total", "repo_name=\"npm-pub\""
            ),
            new IsEqual<>(Optional.of(2.0))
        );
    }

    @Test
    void condaSignInIsNotAnUpload() {
        RepoMetricsSlicePrometheusTest.send(
            RepoMetricsSlicePrometheusTest.reading("conda-in", "conda", RsStatus.OK),
            RqMethod.POST, "/conda-in/authentications", Headers.EMPTY,
            new Content.From(new byte[80])
        );
        MatcherAssert.assertThat(
            RepoMetricsSlicePrometheusTest.value(
                "pantera_artifact_uploads_total", "repo_name=\"conda-in\""
            ),
            new IsEqual<>(Optional.empty())
        );
    }

    @Test
    void conanUploadUrlRequestIsNotAnUpload() {
        RepoMetricsSlicePrometheusTest.send(
            RepoMetricsSlicePrometheusTest.reading("conan-urls", "conan", RsStatus.OK),
            RqMethod.POST, "/conan-urls/v1/conans/zlib/1.3/_/_/upload_urls", Headers.EMPTY,
            new Content.From(new byte[120])
        );
        MatcherAssert.assertThat(
            RepoMetricsSlicePrometheusTest.value(
                "pantera_artifact_uploads_total", "repo_name=\"conan-urls\""
            ),
            new IsEqual<>(Optional.empty())
        );
    }

    @Test
    void headCountsNoDownload() {
        RepoMetricsSlicePrometheusTest.send(
            RepoMetricsSlicePrometheusTest.answering("head-repo", 1000),
            RqMethod.HEAD, "/head-repo/a.jar", Headers.EMPTY, Content.EMPTY
        );
        MatcherAssert.assertThat(
            "no download",
            RepoMetricsSlicePrometheusTest.value(
                "pantera_artifact_downloads_total", "repo_name=\"head-repo\""
            ),
            new IsEqual<>(Optional.empty())
        );
        MatcherAssert.assertThat(
            "no downloaded bytes",
            RepoMetricsSlicePrometheusTest.value(
                "pantera_repo_bytes_downloaded_bytes_total", "repo_name=\"head-repo\""
            ),
            new IsEqual<>(Optional.empty())
        );
    }

    @Test
    void putCountsOneUploadAndItsBytes() {
        RepoMetricsSlicePrometheusTest.send(
            RepoMetricsSlicePrometheusTest.reading("put-repo", RsStatus.CREATED),
            RqMethod.PUT, "/put-repo/a.jar", Headers.EMPTY,
            new Content.From(new byte[2048])
        );
        MatcherAssert.assertThat(
            "one upload",
            RepoMetricsSlicePrometheusTest.value(
                "pantera_artifact_uploads_total", "repo_name=\"put-repo\""
            ),
            new IsEqual<>(Optional.of(1.0))
        );
        MatcherAssert.assertThat(
            "its bytes once",
            RepoMetricsSlicePrometheusTest.value(
                "pantera_repo_bytes_uploaded_bytes_total", "repo_name=\"put-repo\""
            ),
            new IsEqual<>(Optional.of(2048.0))
        );
    }

    @Test
    void chunkedUploadCountsTheBytesRead() {
        RepoMetricsSlicePrometheusTest.send(
            RepoMetricsSlicePrometheusTest.reading("chunked-repo", RsStatus.CREATED),
            RqMethod.PUT, "/chunked-repo/a.jar", Headers.EMPTY,
            new Content.From(
                Flowable.just(ByteBuffer.wrap(new byte[1024]), ByteBuffer.wrap(new byte[1024]))
            )
        );
        MatcherAssert.assertThat(
            RepoMetricsSlicePrometheusTest.value(
                "pantera_repo_bytes_uploaded_bytes_total", "repo_name=\"chunked-repo\""
            ),
            new IsEqual<>(Optional.of(2048.0))
        );
    }

    @Test
    void refusedUploadIsNotCounted() {
        RepoMetricsSlicePrometheusTest.send(
            RepoMetricsSlicePrometheusTest.reading("refused-repo", RsStatus.INTERNAL_ERROR),
            RqMethod.PUT, "/refused-repo/a.jar", Headers.EMPTY,
            new Content.From(new byte[2048])
        );
        MatcherAssert.assertThat(
            "no upload",
            RepoMetricsSlicePrometheusTest.value(
                "pantera_artifact_uploads_total", "repo_name=\"refused-repo\""
            ),
            new IsEqual<>(Optional.empty())
        );
        MatcherAssert.assertThat(
            "no uploaded bytes",
            RepoMetricsSlicePrometheusTest.value(
                "pantera_repo_bytes_uploaded_bytes_total", "repo_name=\"refused-repo\""
            ),
            new IsEqual<>(Optional.empty())
        );
    }

    /**
     * Repository slice answering 200 with a body of the given size and its length.
     * @param repo Repository name
     * @param size Body size
     * @return Slice wrapped in {@link RepoMetricsSlice}
     */
    private static Slice answering(final String repo, final int size) {
        return new RepoMetricsSlice(
            (line, headers, body) -> ResponseBuilder.ok()
                .header("Content-Length", String.valueOf(size))
                .body(new byte[size])
                .completedFuture(),
            repo, "maven"
        );
    }

    /**
     * Repository slice that reads the whole request body, then answers.
     * @param repo Repository name
     * @param status Status of the answer
     * @return Slice wrapped in {@link RepoMetricsSlice}
     */
    private static Slice reading(final String repo, final RsStatus status) {
        return RepoMetricsSlicePrometheusTest.reading(repo, "maven", status);
    }

    /**
     * Repository slice of a type that reads the whole request body, then answers.
     * @param repo Repository name
     * @param type Repository type
     * @param status Status of the answer
     * @return Slice wrapped in {@link RepoMetricsSlice}
     */
    private static Slice reading(final String repo, final String type, final RsStatus status) {
        return new RepoMetricsSlice(
            (line, headers, body) -> body.asBytesFuture()
                .thenApply(bytes -> ResponseBuilder.from(status).build()),
            repo, type
        );
    }

    /**
     * Repository slice answering 200 with a 3-byte body and its length.
     * @param repo Repository name
     * @return Slice wrapped in {@link RepoMetricsSlice}
     */
    private static Slice serving(final String repo) {
        return new RepoMetricsSlice(
            (line, headers, body) -> ResponseBuilder.ok()
                .header("Content-Length", "3")
                .body("abc".getBytes(java.nio.charset.StandardCharsets.UTF_8))
                .completedFuture(),
            repo, "maven"
        );
    }

    /**
     * Send one request through a slice and wait for the answer.
     * @param slice Slice
     * @param method Method
     * @param path Path
     * @param headers Request headers
     * @param body Request body
     */
    static void send(
        final Slice slice, final RqMethod method, final String path,
        final Headers headers, final Content body
    ) {
        slice.response(new RequestLine(method, path), headers, body)
            .thenCompose(resp -> resp.body().asBytesFuture())
            .join();
    }

    /**
     * Value of the first sample of a family whose labels contain all given pairs.
     * @param name Sample name
     * @param labels Label pairs as they appear in the scrape, e.g. {@code repo_name="maven"}
     * @return Value, empty when no such sample exists
     */
    static Optional<Double> value(final String name, final String... labels) {
        return RepoMetricsSlicePrometheusTest.scrape().lines()
            .filter(line -> line.startsWith(name + "{"))
            .filter(line -> Arrays.stream(labels).allMatch(line::contains))
            .findFirst()
            .map(line -> Double.parseDouble(line.substring(line.lastIndexOf(' ') + 1)));
    }

    /**
     * Scrape text.
     * @return What the metrics endpoint would answer
     */
    static String scrape() {
        return RepoMetricsSlicePrometheusTest.registry.scrape();
    }
}
