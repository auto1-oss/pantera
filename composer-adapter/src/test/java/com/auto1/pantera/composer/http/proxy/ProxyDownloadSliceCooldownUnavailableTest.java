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
import com.auto1.pantera.cooldown.api.CooldownBlock;
import com.auto1.pantera.cooldown.api.CooldownDependency;
import com.auto1.pantera.cooldown.api.CooldownInspector;
import com.auto1.pantera.cooldown.api.CooldownRequest;
import com.auto1.pantera.cooldown.api.CooldownResult;
import com.auto1.pantera.cooldown.api.CooldownService;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.RsStatus;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqMethod;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Test;

/**
 * While cooldown cannot check a version, a dist archive that is cached is
 * served and one that is not is refused (403
 * {@code X-Pantera-Cooldown: unavailable}) without asking the upstream.
 *
 * @since 2.2.21
 */
final class ProxyDownloadSliceCooldownUnavailableTest {

    @Test
    void refusesAnArchiveNotCached() {
        // The stored list has the version: a version no list has is looked
        // up in the upstream's list first.
        final Storage storage = new InMemoryStorage();
        storage.save(
            new Key.From("acme/widget.json"),
            new Content.From(
                ("{\"packages\":{\"acme/widget\":[{\"version\":\"1.0.0\",\"dist\":"
                    + "{\"url\":\"https://upstream.example/acme/widget/1.0.0.zip\"}}]}}")
                    .getBytes(StandardCharsets.UTF_8)
            )
        ).join();
        final AtomicInteger asked = new AtomicInteger();
        final Response rsp = ProxyDownloadSliceCooldownUnavailableTest.get(storage, asked);
        MatcherAssert.assertThat("403", rsp.status(), new IsEqual<>(RsStatus.FORBIDDEN));
        MatcherAssert.assertThat(
            "marker",
            rsp.headers().values("X-Pantera-Cooldown"), new IsEqual<>(List.of("unavailable"))
        );
        MatcherAssert.assertThat("upstream not asked", asked.get(), new IsEqual<>(0));
    }

    @Test
    void servesACachedArchive() {
        final Storage storage = new InMemoryStorage();
        storage.save(
            new Key.From("dist", "acme", "widget", "1.0.0.zip"),
            new Content.From("zip".getBytes(StandardCharsets.UTF_8))
        ).join();
        final AtomicInteger asked = new AtomicInteger();
        final Response rsp = ProxyDownloadSliceCooldownUnavailableTest.get(storage, asked);
        MatcherAssert.assertThat("served", rsp.status(), new IsEqual<>(RsStatus.OK));
        MatcherAssert.assertThat("upstream not asked", asked.get(), new IsEqual<>(0));
    }

    private static Response get(final Storage storage, final AtomicInteger asked) {
        return new ProxyDownloadSlice(
            (line, headers, body) -> {
                asked.incrementAndGet();
                return CompletableFuture.completedFuture(ResponseBuilder.notFound().build());
            },
            null, URI.create("https://upstream.example"), Optional.empty(),
            "composer-proxy", "php", storage, new Unchecked(), new NoDates()
        ).response(
            new RequestLine(RqMethod.GET, "/dist/acme/widget/1.0.0.zip"),
            Headers.EMPTY, Content.EMPTY
        ).join();
    }

    /**
     * Cooldown that cannot check anything.
     */
    private static final class Unchecked implements CooldownService {

        @Override
        public CompletableFuture<CooldownResult> evaluate(
            final CooldownRequest request, final CooldownInspector inspector
        ) {
            return CompletableFuture.completedFuture(CooldownResult.unchecked());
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
    }

    /**
     * Inspector with no release dates.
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
