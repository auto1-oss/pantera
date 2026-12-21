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
package com.auto1.pantera.pypi.http;

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.asto.Key;
import com.auto1.pantera.asto.Storage;
import com.auto1.pantera.asto.fs.FileStorage;
import com.auto1.pantera.cooldown.impl.NoopCooldownService;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.RsStatus;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.client.ClientSlices;
import com.auto1.pantera.http.client.auth.Authenticator;
import com.auto1.pantera.http.headers.Header;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqMethod;
import com.auto1.pantera.scheduling.ProxyArtifactEvent;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * A stored project page is used for ten minutes; after that the next request
 * is answered from it and refreshes it in the background with a conditional
 * request, and a {@code 304} starts the ten minutes again.
 *
 * @since 2.2.21
 */
final class PyProxySliceListLifetimeTest {

    /**
     * Source of repository names: the negative cache is shared.
     */
    private static final AtomicInteger REPOS = new AtomicInteger();

    /**
     * Stored page.
     */
    private static final String PAGE = "example-pkg.json";

    /**
     * Upstream ETag of the page.
     */
    private static final String ETAG = "\"page-v1\"";

    @Test
    @Timeout(60)
    void aPageOlderThanTenMinutesIsRefreshed(@TempDir final Path dir) throws Exception {
        final Upstream upstream = new Upstream();
        final Slice proxy = PyProxySliceListLifetimeTest.proxy(upstream, dir);
        PyProxySliceListLifetimeTest.get(proxy);
        PyProxySliceListLifetimeTest.storedAgo(dir, Duration.ofMinutes(11));
        PyProxySliceListLifetimeTest.get(proxy);
        upstream.await(2);
        MatcherAssert.assertThat("refreshed once", upstream.asked(), new IsEqual<>(2));
    }

    @Test
    @Timeout(60)
    void aPageYoungerThanTenMinutesIsServedWithoutAskingTheUpstream(@TempDir final Path dir)
        throws Exception {
        final Upstream upstream = new Upstream();
        final Slice proxy = PyProxySliceListLifetimeTest.proxy(upstream, dir);
        PyProxySliceListLifetimeTest.get(proxy);
        PyProxySliceListLifetimeTest.storedAgo(dir, Duration.ofMinutes(9));
        PyProxySliceListLifetimeTest.get(proxy);
        TimeUnit.MILLISECONDS.sleep(300L);
        MatcherAssert.assertThat("only the first fetch", upstream.asked(), new IsEqual<>(1));
    }

    @Test
    @Timeout(60)
    void theRefreshAsksWithTheETagAndANotModifiedAnswerStartsTheTenMinutesAgain(
        @TempDir final Path dir
    ) throws Exception {
        final Upstream upstream = new Upstream();
        final Slice proxy = PyProxySliceListLifetimeTest.proxy(upstream, dir);
        PyProxySliceListLifetimeTest.get(proxy);
        PyProxySliceListLifetimeTest.storedAgo(dir, Duration.ofMinutes(11));
        PyProxySliceListLifetimeTest.get(proxy);
        upstream.await(2);
        MatcherAssert.assertThat(
            "the refresh asks whether the page changed",
            upstream.conditions(),
            new IsEqual<>(List.of("", PyProxySliceListLifetimeTest.ETAG))
        );
        // Requests keep coming after the 304: a page the 304 did not make
        // fresh again would start another refresh once the first one ended.
        String body = "";
        for (int idx = 0; idx < 20; idx += 1) {
            body = PyProxySliceListLifetimeTest.get(proxy);
            TimeUnit.MILLISECONDS.sleep(50L);
        }
        MatcherAssert.assertThat("no refresh after the 304", upstream.asked(), new IsEqual<>(2));
        MatcherAssert.assertThat(
            "the stored page is served",
            body.contains("example_pkg-1.0.0-py3-none-any.whl"), new IsEqual<>(true)
        );
    }

    @Test
    @Timeout(60)
    void aRequestThatFoundThePageStaleStartsNoRefreshOnceA304MadeItFresh(
        @TempDir final Path dir
    ) throws Exception {
        final Upstream upstream = new Upstream();
        final HeldRead storage = new HeldRead(
            new FileStorage(dir), new Key.From(PyProxySliceListLifetimeTest.PAGE)
        );
        final Slice proxy = PyProxySliceListLifetimeTest.proxy(upstream, storage);
        try (LogCapture logs = LogCapture.of("com.auto1.pantera.pypi")) {
            PyProxySliceListLifetimeTest.get(proxy);
            PyProxySliceListLifetimeTest.storedAgo(dir, Duration.ofMinutes(11));
            final CompletableFuture<Void> answer = upstream.holdNotModified();
            // The first request finds the page stale: its refresh asks the
            // upstream, whose 304 waits
            PyProxySliceListLifetimeTest.get(proxy);
            upstream.await(2);
            // The second request finds the page stale too, and is held while
            // it reads the page, before it would start a refresh
            storage.arm();
            final CompletableFuture<Response> late = proxy.response(
                new RequestLine(RqMethod.GET, "/example-pkg/"),
                Headers.from(new Header("Accept", "text/html")),
                Content.EMPTY
            );
            storage.awaitReading();
            // The 304 arrives and the first refresh ends
            answer.complete(null);
            PyProxySliceListLifetimeTest.awaitDecisions(logs, 1);
            storage.release();
            final Response rsp = late.get(30, TimeUnit.SECONDS);
            rsp.body().asBytesFuture().get(30, TimeUnit.SECONDS);
            MatcherAssert.assertThat(
                "the late request is served", rsp.status(), new IsEqual<>(RsStatus.OK)
            );
            PyProxySliceListLifetimeTest.awaitDecisions(logs, 2);
            MatcherAssert.assertThat(
                "the page the 304 made fresh is not refreshed again",
                upstream.asked(), new IsEqual<>(2)
            );
        }
    }

    private static Slice proxy(final ClientSlices upstream, final Path dir) {
        return PyProxySliceListLifetimeTest.proxy(upstream, new FileStorage(dir));
    }

    private static Slice proxy(final ClientSlices upstream, final Storage storage) {
        final String name = "pypi_lifetime_" + PyProxySliceListLifetimeTest.REPOS.incrementAndGet();
        final Queue<ProxyArtifactEvent> events = new ConcurrentLinkedQueue<>();
        return new CachedPyProxySlice(
            new PyProxySlice(
                upstream, URI.create("https://pypi.example/simple"),
                Authenticator.ANONYMOUS, storage, Optional.of(events),
                name, "pypi-proxy", NoopCooldownService.INSTANCE
            ),
            Optional.of(storage), Duration.ofHours(24), true,
            name, "https://pypi.example/simple", "pypi-proxy"
        );
    }

    /**
     * Ask for the project page and wait until it is stored.
     * @param proxy Proxy
     * @return Body of the answer
     * @throws Exception On failure
     */
    private static String get(final Slice proxy) throws Exception {
        final Response response = proxy.response(
            new RequestLine(RqMethod.GET, "/example-pkg/"),
            Headers.from(new Header("Accept", "text/html")),
            Content.EMPTY
        ).get(30, TimeUnit.SECONDS);
        MatcherAssert.assertThat(response.status(), new IsEqual<>(RsStatus.OK));
        return new String(
            response.body().asBytesFuture().get(30, TimeUnit.SECONDS), StandardCharsets.UTF_8
        );
    }

    /**
     * Wait until background refreshes decided as often as expected: each one
     * logs that it completed, or that it did not start because the page is
     * fresh again. The decisions are waited for, not timed.
     * @param logs Captured logs of the proxy
     * @param expected Number of decisions
     * @throws InterruptedException When interrupted
     */
    private static void awaitDecisions(final LogCapture logs, final int expected)
        throws InterruptedException {
        while (logs.action("stale_while_revalidate").stream()
            .map(rec -> String.valueOf(rec.get("message")))
            .filter(
                msg -> msg.startsWith("Background refresh completed")
                    || msg.startsWith("Background refresh not started")
            )
            .count() < expected) {
            TimeUnit.MILLISECONDS.sleep(5L);
        }
    }

    /**
     * Make the stored page look stored some time ago.
     * @param dir Storage directory
     * @param age Age of the page
     * @throws Exception On failure
     */
    private static void storedAgo(final Path dir, final Duration age) throws Exception {
        final Path page = dir.resolve(PyProxySliceListLifetimeTest.PAGE);
        final FileStorage storage = new FileStorage(dir);
        final Key key = new Key.From(PyProxySliceListLifetimeTest.PAGE);
        for (int idx = 0; idx < 400 && !storage.exists(key).join(); idx += 1) {
            TimeUnit.MILLISECONDS.sleep(25L);
        }
        Files.setLastModifiedTime(page, FileTime.from(Instant.now().minus(age)));
    }

    /**
     * Upstream with one project page that carries an ETag: {@code 304} when
     * asked with it.
     */
    private static final class Upstream implements ClientSlices {

        /**
         * If-None-Match of each request for the page, empty when absent.
         */
        private final Queue<String> asked = new ConcurrentLinkedQueue<>();

        /**
         * When set, the next 304 waits for it.
         */
        private final AtomicReference<CompletableFuture<Void>> held =
            new AtomicReference<>();

        @Override
        public Slice http(final String host) {
            return this.slice();
        }

        @Override
        public Slice http(final String host, final int port) {
            return this.slice();
        }

        @Override
        public Slice https(final String host) {
            return this.slice();
        }

        @Override
        public Slice https(final String host, final int port) {
            return this.slice();
        }

        int asked() {
            return this.asked.size();
        }

        /**
         * Make the next 304 wait.
         * @return Complete it to send the 304
         */
        CompletableFuture<Void> holdNotModified() {
            final CompletableFuture<Void> gate = new CompletableFuture<>();
            this.held.set(gate);
            return gate;
        }

        List<String> conditions() {
            return List.copyOf(this.asked);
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

        private Slice slice() {
            return (line, headers, body) -> {
                final Response res;
                CompletableFuture<Void> gate = CompletableFuture.completedFuture(null);
                if ("/simple/example-pkg/".equals(line.uri().getPath())) {
                    final String condition = headers.values("If-None-Match").stream()
                        .findFirst().orElse("");
                    if (PyProxySliceListLifetimeTest.ETAG.equals(condition)) {
                        res = ResponseBuilder.from(RsStatus.NOT_MODIFIED).build();
                        final CompletableFuture<Void> waits = this.held.getAndSet(null);
                        if (waits != null) {
                            gate = waits;
                        }
                    } else {
                        res = ResponseBuilder.ok()
                            .header("ETag", PyProxySliceListLifetimeTest.ETAG)
                            .header("Content-Type", "application/vnd.pypi.simple.v1+json")
                            .body(PyProxySliceListLifetimeTest.page())
                            .build();
                    }
                    this.asked.add(condition);
                } else {
                    res = ResponseBuilder.notFound().build();
                }
                return gate.thenApply(ignored -> res);
            };
        }
    }

    /**
     * Storage whose next read of one key, once armed, waits until released.
     */
    private static final class HeldRead extends Storage.Wrap {

        /**
         * Key whose read waits.
         */
        private final Key key;

        /**
         * Whether the next read of the key waits.
         */
        private final AtomicBoolean armed = new AtomicBoolean();

        /**
         * Counted down when the held read started.
         */
        private final CountDownLatch reading = new CountDownLatch(1);

        /**
         * Completed to let the held read go on.
         */
        private final CompletableFuture<Void> gate = new CompletableFuture<>();

        /**
         * Ctor.
         * @param origin Storage
         * @param key Key whose read waits
         */
        HeldRead(final Storage origin, final Key key) {
            super(origin);
            this.key = key;
        }

        @Override
        public CompletableFuture<Content> value(final Key target) {
            final CompletableFuture<Content> res;
            if (target.equals(this.key) && this.armed.compareAndSet(true, false)) {
                this.reading.countDown();
                res = this.gate.thenCompose(ignored -> super.value(target));
            } else {
                res = super.value(target);
            }
            return res;
        }

        /**
         * Hold the next read of the key.
         */
        void arm() {
            this.armed.set(true);
        }

        /**
         * Wait until the held read started.
         * @throws InterruptedException When interrupted
         */
        void awaitReading() throws InterruptedException {
            MatcherAssert.assertThat(
                "the page is read", this.reading.await(30, TimeUnit.SECONDS), new IsEqual<>(true)
            );
        }

        /**
         * Let the held read go on.
         */
        void release() {
            this.gate.complete(null);
        }
    }

    private static byte[] page() {
        return (
            "{\"meta\":{\"api-version\":\"1.1\"},\"name\":\"example-pkg\",\"files\":[{"
                + "\"filename\":\"example_pkg-1.0.0-py3-none-any.whl\","
                + "\"url\":\"https://files.pythonhosted.org/packages/aa/bb/"
                + "example_pkg-1.0.0-py3-none-any.whl\","
                + "\"hashes\":{},\"upload-time\":\"2020-01-01T00:00:00Z\"}]}"
        ).getBytes(StandardCharsets.UTF_8);
    }
}
