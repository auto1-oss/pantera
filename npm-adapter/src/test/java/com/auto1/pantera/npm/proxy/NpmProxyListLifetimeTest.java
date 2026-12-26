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
package com.auto1.pantera.npm.proxy;

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.asto.memory.InMemoryStorage;
import com.auto1.pantera.asto.rx.RxStorageWrapper;
import com.auto1.pantera.asto.test.TestResource;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.RsStatus;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.npm.proxy.model.NpmPackage;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.hamcrest.MatcherAssert;
import org.hamcrest.Matchers;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A stored packument is used for ten minutes; after that the next request is
 * answered from it and refreshes it in the background with a conditional
 * request, and a {@code 304} starts the ten minutes again.
 *
 * @since 2.2.21
 */
final class NpmProxyListLifetimeTest {

    /**
     * Package name.
     */
    private static final String NAME = "asdas";

    /**
     * Upstream ETag.
     */
    private static final String ETAG = "\"v1-etag\"";

    @Test
    @Timeout(10)
    void aPackumentOlderThanTenMinutesIsRefreshed() throws Exception {
        final Origin origin = new Origin();
        final NpmProxyStorage storage = NpmProxyListLifetimeTest.storage();
        final NpmProxy npm = NpmProxyListLifetimeTest.proxy(storage, origin);
        npm.getPackageMetadataOnly(NpmProxyListLifetimeTest.NAME).blockingGet();
        NpmProxyListLifetimeTest.refreshedAgo(storage, Duration.ofMinutes(11));
        npm.getPackageMetadataOnly(NpmProxyListLifetimeTest.NAME).blockingGet();
        NpmProxyListLifetimeTest.awaitCalls(origin, 2);
        MatcherAssert.assertThat("refreshed once", origin.calls(), new IsEqual<>(2));
    }

    @Test
    @Timeout(10)
    void aPackumentYoungerThanTenMinutesIsServedWithoutAskingTheUpstream() throws Exception {
        final Origin origin = new Origin();
        final NpmProxyStorage storage = NpmProxyListLifetimeTest.storage();
        final NpmProxy npm = NpmProxyListLifetimeTest.proxy(storage, origin);
        npm.getPackageMetadataOnly(NpmProxyListLifetimeTest.NAME).blockingGet();
        NpmProxyListLifetimeTest.refreshedAgo(storage, Duration.ofMinutes(9));
        npm.getPackageMetadataOnly(NpmProxyListLifetimeTest.NAME).blockingGet();
        TimeUnit.MILLISECONDS.sleep(300L);
        MatcherAssert.assertThat("only the first fetch", origin.calls(), new IsEqual<>(1));
    }

    @Test
    @Timeout(10)
    void aNotModifiedAnswerStartsTheTenMinutesAgain() throws Exception {
        final Origin origin = new Origin();
        final NpmProxyStorage storage = NpmProxyListLifetimeTest.storage();
        final NpmProxy npm = NpmProxyListLifetimeTest.proxy(storage, origin);
        npm.getPackageMetadataOnly(NpmProxyListLifetimeTest.NAME).blockingGet();
        NpmProxyListLifetimeTest.refreshedAgo(storage, Duration.ofMinutes(11));
        npm.getPackageMetadataOnly(NpmProxyListLifetimeTest.NAME).blockingGet();
        NpmProxyListLifetimeTest.awaitCalls(origin, 2);
        NpmProxyListLifetimeTest.awaitRestamped(storage);
        npm.getPackageMetadataOnly(NpmProxyListLifetimeTest.NAME).blockingGet();
        TimeUnit.MILLISECONDS.sleep(300L);
        MatcherAssert.assertThat("no refresh after the 304", origin.calls(), new IsEqual<>(2));
        MatcherAssert.assertThat(
            "the 304 restamped the packument",
            Duration.between(
                storage.getPackageMetadata(NpmProxyListLifetimeTest.NAME)
                    .blockingGet().lastRefreshed(),
                OffsetDateTime.now()
            ),
            Matchers.lessThan(Duration.ofMinutes(1))
        );
    }

    private static NpmProxyStorage storage() {
        return new RxNpmProxyStorage(new RxStorageWrapper(new InMemoryStorage()));
    }

    private static NpmProxy proxy(final NpmProxyStorage storage, final Origin origin) {
        return new NpmProxy(storage, new HttpNpmRemote(origin), NpmProxy.DEFAULT_METADATA_TTL);
    }

    private static void refreshedAgo(final NpmProxyStorage storage, final Duration age) {
        final NpmPackage.Metadata stored =
            storage.getPackageMetadata(NpmProxyListLifetimeTest.NAME).blockingGet();
        storage.saveMetadataOnly(
            NpmProxyListLifetimeTest.NAME,
            new NpmPackage.Metadata(
                stored.lastModified(),
                OffsetDateTime.now().minus(age),
                stored.contentHash().orElse(null),
                stored.abbreviatedHash().orElse(null),
                stored.upstreamEtag().orElse(null)
            )
        ).blockingAwait();
    }

    private static void awaitCalls(final Origin origin, final int expected) throws Exception {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (origin.calls() < expected) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("no refresh (calls=" + origin.calls() + ")");
            }
            TimeUnit.MILLISECONDS.sleep(5L);
        }
    }

    private static void awaitRestamped(final NpmProxyStorage storage) throws Exception {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (Duration.between(
            storage.getPackageMetadata(NpmProxyListLifetimeTest.NAME).blockingGet().lastRefreshed(),
            OffsetDateTime.now()
        ).compareTo(Duration.ofMinutes(1)) > 0) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("the 304 did not restamp the packument");
            }
            TimeUnit.MILLISECONDS.sleep(5L);
        }
    }

    /**
     * Upstream: the packument with an ETag, or {@code 304} when asked with it.
     */
    private static final class Origin implements Slice {
        /**
         * Requests answered.
         */
        private final AtomicInteger calls = new AtomicInteger();

        int calls() {
            return this.calls.get();
        }

        @Override
        public CompletableFuture<Response> response(
            final RequestLine line, final Headers headers, final Content body
        ) {
            final CompletableFuture<Response> res;
            if (headers.values("If-None-Match").contains(NpmProxyListLifetimeTest.ETAG)) {
                res = ResponseBuilder.from(RsStatus.NOT_MODIFIED).completedFuture();
            } else {
                res = ResponseBuilder.ok()
                    .header("Last-Modified", "Tue, 24 Mar 2020 12:15:16 GMT")
                    .header("ETag", NpmProxyListLifetimeTest.ETAG)
                    .body(new TestResource("json/original.json").asBytes())
                    .completedFuture();
            }
            this.calls.incrementAndGet();
            return res;
        }
    }
}
