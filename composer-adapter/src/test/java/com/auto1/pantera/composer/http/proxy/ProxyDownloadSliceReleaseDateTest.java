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
package com.auto1.pantera.composer.http.proxy;

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.asto.Key;
import com.auto1.pantera.asto.Storage;
import com.auto1.pantera.asto.memory.InMemoryStorage;
import com.auto1.pantera.composer.cooldown.ComposerCooldownResponseFactory;
import com.auto1.pantera.cooldown.api.CooldownBlock;
import com.auto1.pantera.cooldown.api.CooldownDependency;
import com.auto1.pantera.cooldown.api.CooldownInspector;
import com.auto1.pantera.cooldown.api.CooldownReason;
import com.auto1.pantera.cooldown.api.CooldownRequest;
import com.auto1.pantera.cooldown.api.CooldownResult;
import com.auto1.pantera.cooldown.api.CooldownService;
import com.auto1.pantera.cooldown.response.CooldownResponseRegistry;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.RsStatus;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqMethod;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A dist archive that is not cached is judged by the release date the stored
 * package list gives for its version. The download can come before any list
 * request has judged the version (the list was refreshed in the background,
 * or the archive is asked for directly); the date must still keep a version
 * inside the cooldown window from being fetched.
 *
 * @since 2.2.21
 */
final class ProxyDownloadSliceReleaseDateTest {

    /**
     * Cooldown window of the test service.
     */
    private static final Duration WINDOW = Duration.ofHours(72);

    /**
     * Release time as Packagist writes it.
     */
    private static final DateTimeFormatter TIME =
        DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssxxx").withZone(ZoneOffset.UTC);

    @BeforeEach
    void setUp() {
        CooldownResponseRegistry.instance().register(
            "php-proxy", new ComposerCooldownResponseFactory()
        );
    }

    @Test
    void refusesAVersionTheStoredListDatesInsideTheWindow() {
        final Storage storage = new InMemoryStorage();
        ProxyDownloadSliceReleaseDateTest.list(
            storage,
            "{\"packages\":{\"acme/widget\":["
                + ProxyDownloadSliceReleaseDateTest.entry("v1.1.2", Duration.ofHours(1))
                + "]}}"
        );
        final AtomicInteger asked = new AtomicInteger();
        final Response rsp = ProxyDownloadSliceReleaseDateTest.get(storage, asked, "v1.1.2");
        MatcherAssert.assertThat("403", rsp.status(), new IsEqual<>(RsStatus.FORBIDDEN));
        MatcherAssert.assertThat("upstream not asked", asked.get(), new IsEqual<>(0));
    }

    @Test
    void refusesAVersionWhoseDateTheMinifiedListInherits() {
        final Storage storage = new InMemoryStorage();
        // composer/2.0 minified: an entry leaves out what equals the entry
        // before it, here the release time.
        ProxyDownloadSliceReleaseDateTest.list(
            storage,
            "{\"minified\":\"composer/2.0\",\"packages\":{\"acme/widget\":["
                + ProxyDownloadSliceReleaseDateTest.entry("v1.1.3", Duration.ofHours(1))
                + ",{\"version\":\"v1.1.2\",\"dist\":"
                + ProxyDownloadSliceReleaseDateTest.dist("v1.1.2") + "}"
                + "]}}"
        );
        final AtomicInteger asked = new AtomicInteger();
        final Response rsp = ProxyDownloadSliceReleaseDateTest.get(storage, asked, "v1.1.2");
        MatcherAssert.assertThat("403", rsp.status(), new IsEqual<>(RsStatus.FORBIDDEN));
        MatcherAssert.assertThat("upstream not asked", asked.get(), new IsEqual<>(0));
    }

    @Test
    void fetchesAVersionTheStoredListDatesBeforeTheWindow() {
        final Storage storage = new InMemoryStorage();
        ProxyDownloadSliceReleaseDateTest.list(
            storage,
            "{\"packages\":{\"acme/widget\":["
                + ProxyDownloadSliceReleaseDateTest.entry("v1.0.0", Duration.ofDays(30))
                + "]}}"
        );
        final AtomicInteger asked = new AtomicInteger();
        final Response rsp = ProxyDownloadSliceReleaseDateTest.get(storage, asked, "v1.0.0");
        MatcherAssert.assertThat("200", rsp.status(), new IsEqual<>(RsStatus.OK));
        MatcherAssert.assertThat("upstream asked once", asked.get(), new IsEqual<>(1));
    }

    private static void list(final Storage storage, final String json) {
        storage.save(
            new Key.From("acme/widget.json"),
            new Content.From(json.getBytes(StandardCharsets.UTF_8))
        ).join();
    }

    private static String entry(final String version, final Duration age) {
        return "{\"version\":\"" + version + "\",\"time\":\""
            + ProxyDownloadSliceReleaseDateTest.TIME.format(Instant.now().minus(age))
            + "\",\"dist\":" + ProxyDownloadSliceReleaseDateTest.dist(version) + "}";
    }

    private static String dist(final String version) {
        return "{\"type\":\"zip\",\"url\":\"https://upstream.example/dists/acme/widget/"
            + version + ".zip\",\"reference\":\"" + version + "\"}";
    }

    private static Response get(
        final Storage storage, final AtomicInteger asked, final String version
    ) {
        return new ProxyDownloadSlice(
            (line, headers, body) -> {
                asked.incrementAndGet();
                return CompletableFuture.completedFuture(
                    ResponseBuilder.ok()
                        .header("Content-Type", "application/zip")
                        .body("zip".getBytes(StandardCharsets.UTF_8))
                        .build()
                );
            },
            null, URI.create("https://upstream.example"), Optional.empty(),
            "php_proxy", "php-proxy", storage, new Dated(), new NoDates()
        ).response(
            new RequestLine(RqMethod.GET, "/dist/acme/widget/" + version + ".zip"),
            Headers.EMPTY, Content.EMPTY
        ).join();
    }

    /**
     * Cooldown that blocks a version released inside the window, and knows
     * a release date only from the caller or the inspector.
     */
    private static final class Dated implements CooldownService {
        @Override
        public CompletableFuture<CooldownResult> evaluate(
            final CooldownRequest request, final CooldownInspector inspector
        ) {
            return inspector.releaseDate(request.artifact(), request.version())
                .thenApply(date -> Dated.decide(request, date));
        }

        @Override
        public CompletableFuture<CooldownResult> evaluateWithKnownDate(
            final CooldownRequest request, final Optional<Instant> date
        ) {
            return CompletableFuture.completedFuture(Dated.decide(request, date));
        }

        @Override
        public CompletableFuture<Void> unblock(
            final String repoType, final String repoName,
            final String artifact, final String version, final String actor
        ) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<Void> unblockAll(
            final String repoType, final String repoName, final String actor
        ) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<List<CooldownBlock>> activeBlocks(
            final String repoType, final String repoName
        ) {
            return CompletableFuture.completedFuture(List.of());
        }

        private static CooldownResult decide(
            final CooldownRequest request, final Optional<Instant> date
        ) {
            final CooldownResult res;
            if (date.isPresent()
                && date.get().plus(ProxyDownloadSliceReleaseDateTest.WINDOW)
                    .isAfter(request.requestedAt())) {
                res = CooldownResult.blocked(
                    new CooldownBlock(
                        request.repoType(), request.repoName(), request.artifact(),
                        request.version(), CooldownReason.FRESH_RELEASE,
                        request.requestedAt(),
                        date.get().plus(ProxyDownloadSliceReleaseDateTest.WINDOW),
                        List.of()
                    )
                );
            } else {
                res = CooldownResult.allowed();
            }
            return res;
        }
    }

    /**
     * Inspector with no release dates, as for Composer.
     */
    private static final class NoDates implements CooldownInspector {
        @Override
        public CompletableFuture<Optional<Instant>> releaseDate(
            final String artifact, final String version
        ) {
            return CompletableFuture.completedFuture(Optional.empty());
        }

        @Override
        public CompletableFuture<List<CooldownDependency>> dependencies(
            final String artifact, final String version
        ) {
            return CompletableFuture.completedFuture(List.of());
        }
    }
}
