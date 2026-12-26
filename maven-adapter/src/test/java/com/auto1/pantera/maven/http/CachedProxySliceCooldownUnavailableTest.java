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
package com.auto1.pantera.maven.http;

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.asto.Key;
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
import com.auto1.pantera.http.cache.ProxyCacheConfig;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqMethod;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Test;

/**
 * While cooldown cannot check a version (no verdict, or the evaluation
 * failed), a Maven proxy refuses to fetch a primary artifact it does not hold:
 * 403 {@code X-Pantera-Cooldown: unavailable}, nothing stored. A cached one is
 * served without cooldown (see
 * {@code CachedProxySliceTest#verifyAndServePrimaryCacheHitIsLocalEvenWhenBlockIsActive}).
 *
 * @since 2.2.21
 */
final class CachedProxySliceCooldownUnavailableTest {

    /**
     * Requested primary artifact.
     */
    private static final String PATH = "/com/example/mylib/1.0/mylib-1.0.jar";

    @Test
    void refusesAnUncachedArtifactCooldownCannotCheck() {
        CachedProxySliceCooldownUnavailableTest.assertRefused(
            CompletableFuture.completedFuture(CooldownResult.unchecked())
        );
    }

    @Test
    void refusesAnUncachedArtifactWhenTheEvaluationFails() {
        CachedProxySliceCooldownUnavailableTest.assertRefused(
            CompletableFuture.failedFuture(new IllegalStateException("cooldown down"))
        );
    }

    @Test
    void refusalIsAuditedOnceAsUnavailable() throws Exception {
        try (LogCapture audit = LogCapture.of("artifact.audit")) {
            CachedProxySliceCooldownUnavailableTest.assertRefused(
                CompletableFuture.completedFuture(CooldownResult.unchecked())
            );
            MatcherAssert.assertThat(
                audit.action("artifact_access").stream()
                    .map(rec -> String.valueOf(rec.get("event.reason"))).toList(),
                new IsEqual<>(List.of("cooldown_unavailable"))
            );
        }
    }

    private static void assertRefused(final CompletableFuture<CooldownResult> result) {
        final InMemoryStorage storage = new InMemoryStorage();
        final Response response = new CachedProxySlice(
            (line, headers, body) -> CompletableFuture.completedFuture(
                ResponseBuilder.ok()
                    .header("Last-Modified", "Wed, 21 Oct 2015 07:28:00 GMT")
                    .body("artifact".getBytes(StandardCharsets.UTF_8))
                    .build()
            ),
            (cacheKey, supplier, control) -> supplier.get(),
            Optional.of(new LinkedList<>()),
            "maven_proxy",
            "https://repo.maven.apache.org/maven2",
            "maven-proxy",
            new Fixed(result),
            new NoDates(),
            Optional.of(storage),
            ProxyCacheConfig.withCooldown(),
            null
        ).response(
            new RequestLine(RqMethod.GET, CachedProxySliceCooldownUnavailableTest.PATH),
            Headers.EMPTY, Content.EMPTY
        ).join();
        MatcherAssert.assertThat(
            "403", response.status(), new IsEqual<>(RsStatus.FORBIDDEN)
        );
        MatcherAssert.assertThat(
            "marker",
            response.headers().values("X-Pantera-Cooldown"),
            new IsEqual<>(List.of("unavailable"))
        );
        MatcherAssert.assertThat(
            "nothing stored",
            storage.exists(
                new Key.From(CachedProxySliceCooldownUnavailableTest.PATH.substring(1))
            ).join(),
            new IsEqual<>(false)
        );
    }

    /**
     * Cooldown answering one result.
     */
    private static final class Fixed implements CooldownService {

        /**
         * Result.
         */
        private final CompletableFuture<CooldownResult> result;

        Fixed(final CompletableFuture<CooldownResult> result) {
            this.result = result;
        }

        @Override
        public CompletableFuture<CooldownResult> evaluate(
            final CooldownRequest request, final CooldownInspector inspector
        ) {
            return this.result;
        }

        @Override
        public CompletableFuture<CooldownResult> evaluateWithKnownDate(
            final CooldownRequest request, final Optional<Instant> date
        ) {
            return this.result;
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
