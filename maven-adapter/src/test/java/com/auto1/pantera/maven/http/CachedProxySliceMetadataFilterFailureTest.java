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
import com.auto1.pantera.asto.memory.InMemoryStorage;
import com.auto1.pantera.cooldown.api.CooldownDependency;
import com.auto1.pantera.cooldown.api.CooldownInspector;
import com.auto1.pantera.cooldown.impl.NoopCooldownService;
import com.auto1.pantera.cooldown.metadata.AllVersionsBlockedException;
import com.auto1.pantera.cooldown.metadata.CooldownMetadataService;
import com.auto1.pantera.cooldown.metadata.MetadataFilter;
import com.auto1.pantera.cooldown.metadata.MetadataParser;
import com.auto1.pantera.cooldown.metadata.MetadataRewriter;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.RsStatus;
import com.auto1.pantera.http.cache.ProxyCacheConfig;
import com.auto1.pantera.http.log.AnswerReason;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqMethod;
import com.auto1.pantera.http.slice.ReasonSlice;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Test;

/**
 * A {@code maven-metadata.xml} whose cooldown filtering fails is decided as
 * a list cooldown cannot check: by the release dates of its versions alone.
 * Up to 2.2.20 it was served unfiltered, which listed versions inside the
 * cooldown window.
 *
 * @since 2.2.21
 */
final class CachedProxySliceMetadataFilterFailureTest {

    /**
     * Metadata the upstream serves: 1.0 old, 2.0 inside the window.
     */
    private static final byte[] UPSTREAM = String.join(
        "",
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?><metadata>",
        "<groupId>com.example</groupId><artifactId>lib</artifactId>",
        "<versioning><latest>2.0</latest><release>2.0</release>",
        "<versions><version>1.0</version><version>2.0</version></versions>",
        "</versioning></metadata>"
    ).getBytes(StandardCharsets.UTF_8);

    /**
     * The same metadata decided by release date: 2.0 hidden.
     */
    private static final byte[] DATED = String.join(
        "",
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?><metadata>",
        "<groupId>com.example</groupId><artifactId>lib</artifactId>",
        "<versioning><latest>1.0</latest><release>1.0</release>",
        "<versions><version>1.0</version></versions>",
        "</versioning></metadata>"
    ).getBytes(StandardCharsets.UTF_8);

    @Test
    void filterFailureIsDecidedByReleaseDate() throws Exception {
        final Filtering service = new Filtering(
            CompletableFuture.completedFuture(CachedProxySliceMetadataFilterFailureTest.DATED)
        );
        final Response res = CachedProxySliceMetadataFilterFailureTest.get(service);
        MatcherAssert.assertThat(
            "served", res.status(), new IsEqual<>(RsStatus.OK)
        );
        MatcherAssert.assertThat(
            "the list decided by release date, not the upstream's",
            new String(res.body().asBytes(), StandardCharsets.UTF_8),
            new IsEqual<>(new String(CachedProxySliceMetadataFilterFailureTest.DATED, StandardCharsets.UTF_8))
        );
        MatcherAssert.assertThat(
            "decided for the package of the request",
            service.dated, new IsEqual<>("com.example.lib")
        );
    }

    @Test
    void filterFailureWithEveryVersionHiddenByDateIsRefused() throws Exception {
        final Response res = CachedProxySliceMetadataFilterFailureTest.get(
            new Filtering(
                CompletableFuture.failedFuture(
                    new AllVersionsBlockedException("com.example.lib", Set.of("2.0"), true)
                )
            )
        );
        MatcherAssert.assertThat(
            "refused", res.status(), new IsEqual<>(RsStatus.FORBIDDEN)
        );
        MatcherAssert.assertThat(
            "cooldown could not check",
            res.headers().values("X-Pantera-Cooldown"), new IsEqual<>(List.of("unavailable"))
        );
    }

    @Test
    void filterFailureThatCannotBeDecidedByDateIsRefused() throws Exception {
        final Response res = CachedProxySliceMetadataFilterFailureTest.get(
            new Filtering(
                CompletableFuture.failedFuture(new IllegalStateException("not metadata"))
            )
        );
        MatcherAssert.assertThat(
            "refused, never the unfiltered list",
            res.status(), new IsEqual<>(RsStatus.FORBIDDEN)
        );
        MatcherAssert.assertThat(
            "cooldown could not check",
            res.headers().values("X-Pantera-Cooldown"), new IsEqual<>(List.of("unavailable"))
        );
        MatcherAssert.assertThat(
            "a client may retry",
            res.headers().values("Retry-After"), new IsEqual<>(List.of("30"))
        );
        MatcherAssert.assertThat(
            "the access record says why",
            new AnswerReason(res).token(), new IsEqual<>(Optional.of("cooldown_unavailable"))
        );
    }

    /**
     * GET the metadata of {@code com.example:lib} through a Maven proxy
     * served the way a repository is.
     *
     * @param service Cooldown metadata service
     * @return Answer, its body read
     * @throws Exception On error
     */
    private static Response get(final CooldownMetadataService service) throws Exception {
        final Response res = new ReasonSlice(
            new CachedProxySlice(
                (line, headers, body) -> CompletableFuture.completedFuture(
                    ResponseBuilder.ok()
                        .body(CachedProxySliceMetadataFilterFailureTest.UPSTREAM).build()
                ),
                (cacheKey, supplier, control) -> CompletableFuture.completedFuture(Optional.empty()),
                Optional.of(new LinkedList<>()), "maven-proxy",
                "https://repo.maven.apache.org/maven2", "maven-proxy",
                NoopCooldownService.INSTANCE, CachedProxySliceMetadataFilterFailureTest.inspector(),
                Optional.of(new InMemoryStorage()), ProxyCacheConfig.defaults(),
                new MetadataCache(Duration.ofMinutes(1)), service
            )
        ).response(
            new RequestLine(RqMethod.GET, "/com/example/lib/maven-metadata.xml"),
            Headers.EMPTY, Content.EMPTY
        ).get(20, TimeUnit.SECONDS);
        final byte[] body = res.body().asBytesFuture().get(20, TimeUnit.SECONDS);
        return new Response(res.status(), res.headers(), new Content.From(body));
    }

    private static CooldownInspector inspector() {
        return new CooldownInspector() {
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
        };
    }

    /**
     * Metadata service whose filtering fails, and whose decision by release
     * date answers as given.
     *
     * @since 2.2.21
     */
    private static final class Filtering implements CooldownMetadataService {

        /**
         * Answer of the decision by release date.
         */
        private final CompletableFuture<byte[]> answer;

        /**
         * Package decided by release date.
         */
        private volatile String dated = "";

        Filtering(final CompletableFuture<byte[]> answer) {
            this.answer = answer;
        }

        @Override
        public <T> CompletableFuture<byte[]> filterMetadata(
            final String repoType, final String repoName, final String packageName,
            final byte[] rawMetadata, final MetadataParser<T> parser,
            final MetadataFilter<T> filter, final MetadataRewriter<T> rewriter
        ) {
            return CompletableFuture.failedFuture(new IllegalStateException("database down"));
        }

        @Override
        public <T> CompletableFuture<byte[]> filterByReleaseDates(
            final String repoType, final String repoName, final String packageName,
            final byte[] rawMetadata, final MetadataParser<T> parser,
            final MetadataFilter<T> filter, final MetadataRewriter<T> rewriter
        ) {
            this.dated = packageName;
            return this.answer;
        }

        @Override
        public void invalidate(final String repoType, final String repoName, final String pkg) {
            // Nothing cached.
        }

        @Override
        public void invalidateAll(final String repoType, final String repoName) {
            // Nothing cached.
        }

        @Override
        public void clearAll() {
            // Nothing cached.
        }

        @Override
        public String stats() {
            return "failing";
        }
    }
}
