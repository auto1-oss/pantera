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
package com.auto1.pantera.publishdate.sources;

import com.auto1.pantera.publishdate.PublishDateSource;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import io.vertx.core.Vertx;
import io.vertx.ext.web.client.WebClient;
import io.vertx.ext.web.client.WebClientOptions;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicInteger;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.head;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class ChainedPublishDateSourceTest {

    @RegisterExtension
    static final WireMockExtension WM = WireMockExtension.newInstance()
        .options(options().dynamicPort()).build();

    /**
     * Path of the artifact's POM at Maven Central.
     */
    private static final String CENTRAL_PATH = "/com/example/artifact/1.0/artifact-1.0.pom";

    /**
     * Path of the artifact's POM in the JFrog storage API.
     */
    private static final String JFROG_PATH =
        "/api/storage/plugins-release/com/example/artifact/1.0/artifact-1.0.pom";

    static Vertx vertx;
    static WebClient client;

    @BeforeAll
    static void setUp() {
        vertx = Vertx.vertx();
        client = WebClient.create(vertx, new WebClientOptions().setUserAgent("pantera-test"));
    }

    @AfterAll
    static void tearDown() {
        client.close();
        vertx.close();
    }

    private static final Instant MAVEN_DATE = Instant.parse("2024-03-15T07:28:40Z");
    private static final Instant JFROG_DATE = Instant.parse("2024-06-30T07:19:16Z");

    @FunctionalInterface
    interface FetchFn {
        CompletableFuture<Optional<Instant>> apply(String name, String version);
    }

    private static PublishDateSource stub(
        final String repoType,
        final String sourceId,
        final FetchFn fn
    ) {
        return new PublishDateSource() {
            @Override
            public String repoType() {
                return repoType;
            }

            @Override
            public String sourceId() {
                return sourceId;
            }

            @Override
            public CompletableFuture<Optional<Instant>> fetch(
                final String name, final String version
            ) {
                return fn.apply(name, version);
            }
        };
    }

    @Test
    void returnsPrimaryWhenPresent() throws Exception {
        final AtomicInteger fallbackCalls = new AtomicInteger(0);
        final PublishDateSource primary = stub(
            "maven", "primary_id",
            (n, v) -> CompletableFuture.completedFuture(Optional.of(MAVEN_DATE))
        );
        final PublishDateSource fallback = stub(
            "maven", "fallback_id",
            (n, v) -> {
                fallbackCalls.incrementAndGet();
                return CompletableFuture.completedFuture(Optional.of(JFROG_DATE));
            }
        );
        final ChainedPublishDateSource chained = new ChainedPublishDateSource(primary, fallback);
        final Optional<Instant> result = chained.fetch("com.example.artifact", "1.0").get();
        assertEquals(Optional.of(MAVEN_DATE), result);
        assertEquals(0, fallbackCalls.get(), "Fallback must NOT be called when primary succeeds");
    }

    @Test
    void fallsBackWhenPrimaryEmpty() throws Exception {
        final PublishDateSource primary = stub(
            "maven", "primary_id",
            (n, v) -> CompletableFuture.completedFuture(Optional.empty())
        );
        final PublishDateSource fallback = stub(
            "maven", "fallback_id",
            (n, v) -> CompletableFuture.completedFuture(Optional.of(JFROG_DATE))
        );
        final ChainedPublishDateSource chained = new ChainedPublishDateSource(primary, fallback);
        final Optional<Instant> result = chained.fetch("com.example.artifact", "1.0").get();
        assertEquals(Optional.of(JFROG_DATE), result);
    }

    @Test
    void returnsEmptyWhenBothEmpty() throws Exception {
        final PublishDateSource primary = stub(
            "maven", "primary_id",
            (n, v) -> CompletableFuture.completedFuture(Optional.empty())
        );
        final PublishDateSource fallback = stub(
            "maven", "fallback_id",
            (n, v) -> CompletableFuture.completedFuture(Optional.empty())
        );
        final ChainedPublishDateSource chained = new ChainedPublishDateSource(primary, fallback);
        final Optional<Instant> result = chained.fetch("com.example.artifact", "1.0").get();
        assertTrue(result.isEmpty(), "Expected Optional.empty() when both sources return empty");
    }

    @Test
    void primaryFailureIsAFailure() {
        final AtomicInteger fallbackCalls = new AtomicInteger(0);
        final PublishDateSource primary = stub(
            "maven", "primary_id",
            (n, v) -> CompletableFuture.failedFuture(new RuntimeException("primary failure"))
        );
        final PublishDateSource fallback = stub(
            "maven", "fallback_id",
            (n, v) -> {
                fallbackCalls.incrementAndGet();
                return CompletableFuture.completedFuture(Optional.of(JFROG_DATE));
            }
        );
        final ChainedPublishDateSource chained = new ChainedPublishDateSource(primary, fallback);
        assertThrows(
            ExecutionException.class, () -> chained.fetch("com.example.artifact", "1.0").get(),
            "a primary that failed cannot say the artifact has no date there"
        );
        assertEquals(0, fallbackCalls.get(), "Fallback must NOT be asked when the primary failed");
    }

    @Test
    void secondaryFailureAfterNotFoundIsAFailure() {
        final PublishDateSource primary = stub(
            "maven", "primary_id",
            (n, v) -> CompletableFuture.completedFuture(Optional.empty())
        );
        final PublishDateSource fallback = stub(
            "maven", "fallback_id",
            (n, v) -> CompletableFuture.failedFuture(new RuntimeException("fallback failure"))
        );
        final ChainedPublishDateSource chained = new ChainedPublishDateSource(primary, fallback);
        assertThrows(
            ExecutionException.class, () -> chained.fetch("com.example.artifact", "1.0").get()
        );
    }

    @Test
    void centralRateLimitIsAFailureEvenWhenJfrogWouldSayNotFound() {
        WM.stubFor(head(urlEqualTo(CENTRAL_PATH)).willReturn(aResponse().withStatus(429)));
        WM.stubFor(get(urlEqualTo(JFROG_PATH)).willReturn(aResponse().withStatus(404)));
        assertThrows(
            ExecutionException.class,
            () -> ChainedPublishDateSourceTest.overHttp().fetch("com.example.artifact", "1.0").get()
        );
        WM.verify(0, getRequestedFor(urlEqualTo(JFROG_PATH)));
    }

    @Test
    void centralTimeoutIsAFailureEvenWhenJfrogWouldSayNotFound() {
        WM.stubFor(
            head(urlEqualTo(CENTRAL_PATH))
                .willReturn(aResponse().withStatus(200).withFixedDelay(3_000))
        );
        WM.stubFor(get(urlEqualTo(JFROG_PATH)).willReturn(aResponse().withStatus(404)));
        assertThrows(
            ExecutionException.class,
            () -> ChainedPublishDateSourceTest.overHttp().fetch("com.example.artifact", "1.0").get()
        );
        WM.verify(0, getRequestedFor(urlEqualTo(JFROG_PATH)));
    }

    @Test
    void centralNotFoundAsksJfrog() throws Exception {
        WM.stubFor(head(urlEqualTo(CENTRAL_PATH)).willReturn(aResponse().withStatus(404)));
        WM.stubFor(
            get(urlEqualTo(JFROG_PATH))
                .willReturn(okJson("{\"lastModified\":\"2024-06-30T07:19:16.000Z\"}"))
        );
        assertEquals(
            Optional.of(JFROG_DATE),
            ChainedPublishDateSourceTest.overHttp().fetch("com.example.artifact", "1.0").get()
        );
    }

    @Test
    void centralNotFoundAndJfrogNotFoundIsNoDate() throws Exception {
        WM.stubFor(head(urlEqualTo(CENTRAL_PATH)).willReturn(aResponse().withStatus(404)));
        WM.stubFor(get(urlEqualTo(JFROG_PATH)).willReturn(aResponse().withStatus(404)));
        assertEquals(
            Optional.empty(),
            ChainedPublishDateSourceTest.overHttp().fetch("com.example.artifact", "1.0").get()
        );
    }

    /**
     * Maven Central HEAD then JFrog storage API, both on the stub server.
     *
     * @return Chained source
     */
    private static ChainedPublishDateSource overHttp() {
        final String base = "http://localhost:" + WM.getPort();
        return new ChainedPublishDateSource(
            new MavenHeadSource(client, base),
            new JFrogStorageApiSource(client, base, "plugins-release")
        );
    }

    @Test
    void propagatesExceptionWhenBothFail() {
        final PublishDateSource primary = stub(
            "maven", "primary_id",
            (n, v) -> {
                final CompletableFuture<Optional<Instant>> failed = new CompletableFuture<>();
                failed.completeExceptionally(new RuntimeException("primary failure"));
                return failed;
            }
        );
        final PublishDateSource fallback = stub(
            "maven", "fallback_id",
            (n, v) -> {
                final CompletableFuture<Optional<Instant>> failed = new CompletableFuture<>();
                failed.completeExceptionally(new RuntimeException("fallback failure"));
                return failed;
            }
        );
        final ChainedPublishDateSource chained = new ChainedPublishDateSource(primary, fallback);
        assertThrows(Exception.class, () -> chained.fetch("com.example.artifact", "1.0").get());
    }

    @Test
    void repoTypeAndSourceIdFromPrimary() {
        final PublishDateSource primary = stub(
            "maven", "primary_id",
            (n, v) -> CompletableFuture.completedFuture(Optional.empty())
        );
        final PublishDateSource fallback = stub(
            "maven", "fallback_id",
            (n, v) -> CompletableFuture.completedFuture(Optional.empty())
        );
        final ChainedPublishDateSource chained = new ChainedPublishDateSource(primary, fallback);
        assertEquals("maven", chained.repoType());
        assertEquals("primary_id+fallback_id", chained.sourceId());
    }
}
