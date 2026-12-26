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
import com.auto1.pantera.asto.Meta;
import com.auto1.pantera.asto.Storage;
import com.auto1.pantera.asto.memory.InMemoryStorage;
import com.auto1.pantera.composer.AstoRepository;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.RsStatus;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqMethod;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A stored package list is used for ten minutes; after that the next request
 * is answered from it and refreshes it in the background with a conditional
 * request, and a {@code 304} starts the ten minutes again.
 *
 * @since 2.2.21
 */
final class ComposerListLifetimeTest {

    /**
     * Upstream Last-Modified of the list.
     */
    private static final String MODIFIED = "Mon, 21 Dec 2026 12:25:38 GMT";

    /**
     * Upstream ETag of the list.
     */
    private static final String ETAG = "\"widget-v1\"";

    /**
     * Stored list.
     */
    private static final Key LIST = new Key.From("acme/widget.json");

    @Test
    @Timeout(20)
    void aListOlderThanTenMinutesIsRefreshed() throws Exception {
        final Clocked storage = new Clocked(new InMemoryStorage());
        storage.save(ComposerListLifetimeTest.LIST, new Content.From(ComposerListLifetimeTest.list()))
            .join();
        storage.storedAgo(ComposerListLifetimeTest.LIST, Duration.ofMinutes(11));
        final Upstream upstream = new Upstream();
        final Slice proxy = ComposerListLifetimeTest.proxy(upstream, storage);
        MatcherAssert.assertThat(ComposerListLifetimeTest.get(proxy), new IsEqual<>(200));
        upstream.await(1);
        MatcherAssert.assertThat("refreshed once", upstream.asked(), new IsEqual<>(1));
    }

    @Test
    @Timeout(20)
    void aListYoungerThanTenMinutesIsServedWithoutAskingTheUpstream() throws Exception {
        final Clocked storage = new Clocked(new InMemoryStorage());
        storage.save(ComposerListLifetimeTest.LIST, new Content.From(ComposerListLifetimeTest.list()))
            .join();
        storage.storedAgo(ComposerListLifetimeTest.LIST, Duration.ofMinutes(9));
        final Upstream upstream = new Upstream();
        final Slice proxy = ComposerListLifetimeTest.proxy(upstream, storage);
        MatcherAssert.assertThat(ComposerListLifetimeTest.get(proxy), new IsEqual<>(200));
        TimeUnit.MILLISECONDS.sleep(300L);
        MatcherAssert.assertThat("not asked", upstream.asked(), new IsEqual<>(0));
    }

    @Test
    @Timeout(20)
    void theRefreshAsksWhetherTheListChangedAndANotModifiedAnswerStartsTheTenMinutesAgain()
        throws Exception {
        final Clocked storage = new Clocked(new InMemoryStorage());
        final Upstream upstream = new Upstream();
        final Slice proxy = ComposerListLifetimeTest.proxy(upstream, storage);
        MatcherAssert.assertThat("first fetch", ComposerListLifetimeTest.get(proxy), new IsEqual<>(200));
        final byte[] stored = storage.value(ComposerListLifetimeTest.LIST).join().asBytes();
        storage.storedAgo(ComposerListLifetimeTest.LIST, Duration.ofMinutes(11));
        MatcherAssert.assertThat("stale copy", ComposerListLifetimeTest.get(proxy), new IsEqual<>(200));
        upstream.await(2);
        MatcherAssert.assertThat(
            "the refresh asks with the Last-Modified the upstream sent with the stored list",
            upstream.since(), new IsEqual<>(List.of("", ComposerListLifetimeTest.MODIFIED))
        );
        // Requests keep coming after the 304: a list the 304 did not make
        // fresh again would start another refresh once the first one ended.
        for (int idx = 0; idx < 20; idx += 1) {
            MatcherAssert.assertThat(
                "confirmed copy", ComposerListLifetimeTest.get(proxy), new IsEqual<>(200)
            );
            TimeUnit.MILLISECONDS.sleep(50L);
        }
        MatcherAssert.assertThat("no refresh after the 304", upstream.asked(), new IsEqual<>(2));
        MatcherAssert.assertThat(
            "the stored list is kept as it was",
            storage.value(ComposerListLifetimeTest.LIST).join().asBytes(), new IsEqual<>(stored)
        );
    }

    private static Slice proxy(final Slice upstream, final Storage storage) {
        return new CachedProxySlice(
            upstream,
            new AstoRepository(storage),
            new ComposerStorageCache(new AstoRepository(storage)),
            Optional.empty(),
            "php_proxy",
            "http://localhost:8080/php_proxy",
            "https://packagist.example"
        );
    }

    private static int get(final Slice proxy) {
        final Response resp = proxy.response(
            new RequestLine(RqMethod.GET, "/p2/acme/widget.json"), Headers.EMPTY, Content.EMPTY
        ).join();
        resp.body().asBytes();
        return resp.status().code();
    }

    private static byte[] list() {
        return (
            "{\"packages\":{\"acme/widget\":[{\"name\":\"acme/widget\",\"version\":\"1.0.0\","
                + "\"dist\":{\"type\":\"zip\",\"url\":\"https://dist.example/acme/widget/1.0.0.zip\"}}]}}"
        ).getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Upstream with one package list that carries validators: {@code 304}
     * when asked with them.
     */
    private static final class Upstream implements Slice {

        /**
         * If-None-Match and If-Modified-Since of each request for the list.
         */
        private final Queue<String> asked = new ConcurrentLinkedQueue<>();

        int asked() {
            return this.asked.size();
        }

        List<String> since() {
            return this.asked.stream()
                .map(condition -> condition.substring(condition.indexOf('|') + 1))
                .toList();
        }

        void await(final int expected) throws InterruptedException {
            final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (this.asked() < expected) {
                if (System.nanoTime() > deadline) {
                    throw new AssertionError("no refresh (asked=" + this.asked() + ")");
                }
                TimeUnit.MILLISECONDS.sleep(5L);
            }
        }

        @Override
        public CompletableFuture<Response> response(
            final RequestLine line, final Headers headers, final Content body
        ) {
            final Response res;
            if (line.uri().getPath().contains("acme/widget")) {
                final String etag = headers.values("If-None-Match").stream()
                    .findFirst().orElse("");
                final String since = headers.values("If-Modified-Since").stream()
                    .findFirst().orElse("");
                if (ComposerListLifetimeTest.ETAG.equals(etag)
                    || ComposerListLifetimeTest.MODIFIED.equals(since)) {
                    res = ResponseBuilder.from(RsStatus.NOT_MODIFIED).build();
                } else {
                    res = ResponseBuilder.ok()
                        .header("ETag", ComposerListLifetimeTest.ETAG)
                        .header("Last-Modified", ComposerListLifetimeTest.MODIFIED)
                        .header("Content-Type", "application/json")
                        .body(ComposerListLifetimeTest.list())
                        .build();
                }
                this.asked.add(etag + "|" + since);
            } else {
                res = ResponseBuilder.notFound().build();
            }
            return CompletableFuture.completedFuture(res);
        }
    }

    /**
     * Storage that reports when each entry was saved, and lets the test make
     * an entry look saved some time ago.
     */
    private static final class Clocked extends Storage.Wrap {
        /**
         * Save time by key.
         */
        private final Map<String, Instant> saved = new ConcurrentHashMap<>();

        Clocked(final Storage delegate) {
            super(delegate);
        }

        void storedAgo(final Key key, final Duration age) {
            this.saved.put(key.string(), Instant.now().minus(age));
        }

        @Override
        public CompletableFuture<Void> save(final Key key, final Content content) {
            return super.save(key, content).thenRun(
                () -> this.saved.put(key.string(), Instant.now())
            );
        }

        @Override
        public CompletableFuture<? extends Meta> metadata(final Key key) {
            return super.metadata(key).thenApply(meta -> new Meta() {
                @Override
                public <T> T read(final ReadOperator<T> opr) {
                    final Map<String, String> raw = new HashMap<>(meta.read(Map::copyOf));
                    final Instant at = Clocked.this.saved.get(key.string());
                    if (at != null) {
                        raw.put("updated-at", at.toString());
                    }
                    return opr.take(raw);
                }
            });
        }
    }
}
