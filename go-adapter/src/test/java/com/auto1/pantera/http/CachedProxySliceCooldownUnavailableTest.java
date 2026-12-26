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
package com.auto1.pantera.http;

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.asto.Key;
import com.auto1.pantera.asto.Storage;
import com.auto1.pantera.asto.cache.FromStorageCache;
import com.auto1.pantera.asto.memory.InMemoryStorage;
import com.auto1.pantera.cooldown.api.CooldownBlock;
import com.auto1.pantera.cooldown.api.CooldownDependency;
import com.auto1.pantera.cooldown.api.CooldownInspector;
import com.auto1.pantera.cooldown.api.CooldownRequest;
import com.auto1.pantera.cooldown.api.CooldownResult;
import com.auto1.pantera.cooldown.api.CooldownService;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqMethod;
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
 * While cooldown cannot check a version, a Go proxy serves a module file it
 * holds and refuses one it does not (403 {@code X-Pantera-Cooldown:
 * unavailable}) without asking the upstream.
 *
 * @since 2.2.21
 */
final class CachedProxySliceCooldownUnavailableTest {

    /**
     * Module file.
     */
    private static final String ZIP = "example.com/mod/@v/v1.0.0.zip";

    @Test
    void refusesAFileNotCached() {
        final AtomicInteger asked = new AtomicInteger();
        final Response rsp = CachedProxySliceCooldownUnavailableTest.get(
            new InMemoryStorage(), asked
        );
        MatcherAssert.assertThat("403", rsp.status(), new IsEqual<>(RsStatus.FORBIDDEN));
        MatcherAssert.assertThat(
            "marker",
            rsp.headers().values("X-Pantera-Cooldown"), new IsEqual<>(List.of("unavailable"))
        );
        MatcherAssert.assertThat("upstream not asked", asked.get(), new IsEqual<>(0));
    }

    @Test
    void servesACachedFile() {
        final Storage storage = new InMemoryStorage();
        storage.save(
            new Key.From(CachedProxySliceCooldownUnavailableTest.ZIP),
            new Content.From("zip".getBytes(StandardCharsets.UTF_8))
        ).join();
        final AtomicInteger asked = new AtomicInteger();
        final Response rsp = CachedProxySliceCooldownUnavailableTest.get(storage, asked);
        MatcherAssert.assertThat("served", rsp.status(), new IsEqual<>(RsStatus.OK));
        MatcherAssert.assertThat("upstream not asked", asked.get(), new IsEqual<>(0));
    }

    @Test
    void failedDateLookupDoesNotFailAnAllowedDownload() {
        final Response rsp = new CachedProxySlice(
            (line, headers, body) -> CompletableFuture.completedFuture(
                ResponseBuilder.ok().body("zip".getBytes(StandardCharsets.UTF_8)).build()
            ),
            new FromStorageCache(new InMemoryStorage()),
            Optional.empty(),
            Optional.of(new InMemoryStorage()),
            "go-proxy-test",
            "go-proxy",
            new Unchecked(CooldownResult.allowed()),
            new FailingDates()
        ).response(
            new RequestLine(RqMethod.GET, "/" + CachedProxySliceCooldownUnavailableTest.ZIP),
            Headers.EMPTY, Content.EMPTY
        ).join();
        rsp.body().asBytesFuture().join();
        // The date of the event is only missing.
        MatcherAssert.assertThat(rsp.status(), new IsEqual<>(RsStatus.OK));
    }

    private static Response get(final Storage storage, final AtomicInteger asked) {
        final Response rsp = new CachedProxySlice(
            (line, headers, body) -> {
                asked.incrementAndGet();
                return CompletableFuture.completedFuture(
                    ResponseBuilder.ok().body("zip".getBytes(StandardCharsets.UTF_8)).build()
                );
            },
            new FromStorageCache(storage),
            Optional.empty(),
            Optional.of(storage),
            "go-proxy-test",
            "go-proxy",
            new Unchecked(),
            new NoDates()
        ).response(
            new RequestLine(RqMethod.GET, "/" + CachedProxySliceCooldownUnavailableTest.ZIP),
            Headers.EMPTY, Content.EMPTY
        ).join();
        rsp.body().asBytesFuture().join();
        return rsp;
    }

    /**
     * Cooldown that answers one result: by default, it cannot check anything.
     */
    private static final class Unchecked implements CooldownService {

        /**
         * Result.
         */
        private final CooldownResult result;

        Unchecked() {
            this(CooldownResult.unchecked());
        }

        Unchecked(final CooldownResult result) {
            this.result = result;
        }

        @Override
        public CompletableFuture<CooldownResult> evaluate(
            final CooldownRequest request, final CooldownInspector inspector
        ) {
            return CompletableFuture.completedFuture(this.result);
        }

        @Override
        public CompletableFuture<Void> unblock(
            final String type, final String name, final String artifact,
            final String version, final String actor
        ) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<Void> unblockAll(
            final String type, final String name, final String actor
        ) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<List<CooldownBlock>> activeBlocks(
            final String type, final String name
        ) {
            return CompletableFuture.completedFuture(List.of());
        }
    }

    /**
     * Inspector whose lookups fail.
     */
    private static final class FailingDates implements CooldownInspector {

        @Override
        public CompletableFuture<Optional<Instant>> releaseDate(
            final String artifact, final String version
        ) {
            return CompletableFuture.failedFuture(new IllegalStateException("source down"));
        }

        @Override
        public CompletableFuture<List<CooldownDependency>> dependencies(
            final String artifact, final String version
        ) {
            return CompletableFuture.completedFuture(List.of());
        }
    }

    /**
     * Inspector without dates.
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
