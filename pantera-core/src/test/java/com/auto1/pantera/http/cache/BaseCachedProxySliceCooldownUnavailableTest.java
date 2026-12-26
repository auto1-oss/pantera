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
package com.auto1.pantera.http.cache;

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.asto.Key;
import com.auto1.pantera.asto.Storage;
import com.auto1.pantera.asto.cache.FromStorageCache;
import com.auto1.pantera.asto.memory.InMemoryStorage;
import com.auto1.pantera.cooldown.api.CooldownBlock;
import com.auto1.pantera.cooldown.api.CooldownInspector;
import com.auto1.pantera.cooldown.api.CooldownRequest;
import com.auto1.pantera.cooldown.api.CooldownResult;
import com.auto1.pantera.cooldown.api.CooldownService;
import com.auto1.pantera.cooldown.response.CooldownResponseFactory;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.RsStatus;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.log.AnswerReason;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqMethod;
import com.auto1.pantera.http.slice.ReasonSlice;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * While cooldown cannot check a version, a proxy serves the copy it holds
 * and refuses to fetch one it does not hold: 403
 * {@code X-Pantera-Cooldown: unavailable}, reason {@code cooldown_unavailable},
 * and the upstream is not asked.
 *
 * @since 2.2.21
 */
final class BaseCachedProxySliceCooldownUnavailableTest {

    /**
     * Requested path.
     */
    private static final String PATH = "/com/example/foo/1.0/foo-1.0.jar";

    @Test
    @Timeout(20)
    void refusesAVersionNotCached() throws Exception {
        final AtomicInteger asked = new AtomicInteger();
        final Response answer = BaseCachedProxySliceCooldownUnavailableTest.get(
            new ReasonSlice(
                new TestProxy(
                    BaseCachedProxySliceCooldownUnavailableTest.upstream(asked),
                    new InMemoryStorage(),
                    CompletableFuture.completedFuture(CooldownResult.unchecked())
                )
            )
        );
        MatcherAssert.assertThat("403", answer.status(), new IsEqual<>(RsStatus.FORBIDDEN));
        MatcherAssert.assertThat(
            "marker",
            answer.headers().values(CooldownResponseFactory.HEADER),
            new IsEqual<>(List.of("unavailable"))
        );
        MatcherAssert.assertThat(
            "reason",
            new AnswerReason(answer).token(),
            new IsEqual<>(Optional.of("cooldown_unavailable"))
        );
        MatcherAssert.assertThat("upstream not asked", asked.get(), new IsEqual<>(0));
    }

    @Test
    @Timeout(20)
    void servesACachedVersion() throws Exception {
        final Storage storage = new InMemoryStorage();
        storage.save(
            new Key.From(BaseCachedProxySliceCooldownUnavailableTest.PATH.substring(1)),
            new Content.From("cached".getBytes(StandardCharsets.UTF_8))
        ).join();
        final AtomicInteger asked = new AtomicInteger();
        final Response answer = BaseCachedProxySliceCooldownUnavailableTest.get(
            new TestProxy(
                BaseCachedProxySliceCooldownUnavailableTest.upstream(asked), storage,
                CompletableFuture.completedFuture(CooldownResult.unchecked())
            )
        );
        MatcherAssert.assertThat("served", answer.status(), new IsEqual<>(RsStatus.OK));
        MatcherAssert.assertThat("upstream not asked", asked.get(), new IsEqual<>(0));
    }

    @Test
    @Timeout(20)
    void gateRefusesWhatCooldownCouldNotCheck() throws Exception {
        final AtomicInteger proceeded = new AtomicInteger();
        final TestProxy proxy = new TestProxy(
            BaseCachedProxySliceCooldownUnavailableTest.upstream(new AtomicInteger()),
            new InMemoryStorage(),
            CompletableFuture.completedFuture(CooldownResult.unchecked())
        );
        final Response answer = proxy.gate(proceeded).get(10, TimeUnit.SECONDS);
        MatcherAssert.assertThat("403", answer.status(), new IsEqual<>(RsStatus.FORBIDDEN));
        MatcherAssert.assertThat("not proceeded", proceeded.get(), new IsEqual<>(0));
    }

    @Test
    @Timeout(20)
    void gateRefusesWhenTheEvaluationFails() throws Exception {
        final AtomicInteger proceeded = new AtomicInteger();
        final TestProxy proxy = new TestProxy(
            BaseCachedProxySliceCooldownUnavailableTest.upstream(new AtomicInteger()),
            new InMemoryStorage(),
            CompletableFuture.failedFuture(new IllegalStateException("cooldown down"))
        );
        final Response answer = proxy.gate(proceeded).get(10, TimeUnit.SECONDS);
        MatcherAssert.assertThat(
            "marker",
            answer.headers().values(CooldownResponseFactory.HEADER),
            new IsEqual<>(List.of("unavailable"))
        );
        MatcherAssert.assertThat("not proceeded", proceeded.get(), new IsEqual<>(0));
    }

    @Test
    @Timeout(20)
    void gateDoesNotTakeAFailedFetchForCooldown() {
        final TestProxy proxy = new TestProxy(
            BaseCachedProxySliceCooldownUnavailableTest.upstream(new AtomicInteger()),
            new InMemoryStorage(),
            CompletableFuture.completedFuture(CooldownResult.allowed())
        );
        final java.util.concurrent.CompletionException err = org.junit.jupiter.api.Assertions
            .assertThrows(
                java.util.concurrent.CompletionException.class,
                () -> proxy.failingGate().join()
            );
        MatcherAssert.assertThat(
            err.getCause().getMessage(), new IsEqual<>("fetch failed")
        );
    }

    private static Response get(final Slice proxy) throws Exception {
        final Response answer = proxy.response(
            new RequestLine(RqMethod.GET, BaseCachedProxySliceCooldownUnavailableTest.PATH),
            Headers.EMPTY, Content.EMPTY
        ).get(10, TimeUnit.SECONDS);
        answer.body().asBytesFuture().get(10, TimeUnit.SECONDS);
        return answer;
    }

    private static Slice upstream(final AtomicInteger asked) {
        return (line, headers, body) -> {
            asked.incrementAndGet();
            return CompletableFuture.completedFuture(
                ResponseBuilder.ok().textBody("upstream").build()
            );
        };
    }

    /**
     * Proxy whose cooldown answers one result for every version.
     */
    private static final class TestProxy extends BaseCachedProxySlice {

        TestProxy(
            final Slice upstream, final Storage storage,
            final CompletableFuture<CooldownResult> result
        ) {
            super(
                upstream,
                new FromStorageCache(storage),
                "test-repo",
                "maven-proxy",
                "http://upstream",
                Optional.of(storage),
                Optional.empty(),
                ProxyCacheConfig.defaults(),
                new Fixed(result),
                new NoDates()
            );
        }

        @Override
        protected boolean isCacheable(final String path) {
            return true;
        }

        @Override
        protected Optional<CooldownRequest> buildCooldownRequest(
            final String path, final Headers headers
        ) {
            return Optional.of(
                new CooldownRequest(
                    "maven-proxy", "test-repo", "com.example.foo", "1.0", "alice",
                    Instant.now()
                )
            );
        }

        CompletableFuture<Response> failingGate() {
            return this.evaluateCooldownOrProceed(
                Headers.EMPTY, BaseCachedProxySliceCooldownUnavailableTest.PATH,
                () -> CompletableFuture.failedFuture(new IllegalStateException("fetch failed"))
            );
        }

        CompletableFuture<Response> gate(final AtomicInteger proceeded) {
            return this.evaluateCooldownOrProceed(
                Headers.EMPTY, BaseCachedProxySliceCooldownUnavailableTest.PATH,
                () -> {
                    proceeded.incrementAndGet();
                    return CompletableFuture.completedFuture(ResponseBuilder.ok().build());
                }
            );
        }
    }

    /**
     * Cooldown that answers one result.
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
        public CompletableFuture<List<com.auto1.pantera.cooldown.api.CooldownDependency>>
            dependencies(final String artifact, final String version) {
            return CompletableFuture.completedFuture(List.of());
        }
    }
}
