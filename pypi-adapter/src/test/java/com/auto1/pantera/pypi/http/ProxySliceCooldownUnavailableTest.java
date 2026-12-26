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
import com.auto1.pantera.asto.cache.FromStorageCache;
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
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.client.ClientSlices;
import com.auto1.pantera.http.client.auth.Authenticator;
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
 * While cooldown cannot check a version, a PyPI proxy serves a distribution
 * file it holds and refuses one it does not (403
 * {@code X-Pantera-Cooldown: unavailable}) without asking the upstream for
 * it. The upstream serves the project page that dates the version.
 *
 * @since 2.2.21
 */
final class ProxySliceCooldownUnavailableTest {

    /**
     * Distribution file.
     */
    private static final String FILE = "example_project-1.2.3-py3-none-any.whl";

    /**
     * Project page of the file as the proxy asks the upstream for it.
     */
    private static final String PAGE = "/example-project/";

    @Test
    void refusesAFileNotCached() {
        final AtomicInteger asked = new AtomicInteger();
        final Storage storage = new InMemoryStorage();
        final Response rsp = ProxySliceCooldownUnavailableTest.get(
            storage, asked, new AtomicInteger()
        );
        MatcherAssert.assertThat("403", rsp.status().code(), new IsEqual<>(403));
        MatcherAssert.assertThat(
            "marker",
            rsp.headers().values("X-Pantera-Cooldown"), new IsEqual<>(List.of("unavailable"))
        );
        MatcherAssert.assertThat("file not asked for", asked.get(), new IsEqual<>(0));
    }

    @Test
    void servesACachedFile() {
        final AtomicInteger all = new AtomicInteger();
        final Storage storage = new InMemoryStorage();
        storage.save(
            new Key.From(ProxySliceCooldownUnavailableTest.FILE),
            new Content.From("wheel".getBytes(StandardCharsets.UTF_8))
        ).join();
        final Response rsp = ProxySliceCooldownUnavailableTest.get(
            storage, new AtomicInteger(), all
        );
        MatcherAssert.assertThat("served", rsp.status().code(), new IsEqual<>(200));
        MatcherAssert.assertThat("upstream not asked", all.get(), new IsEqual<>(0));
    }

    @Test
    void servesACachedFileWhenTheDateLookupFails() {
        final Storage storage = new InMemoryStorage();
        storage.save(
            new Key.From(ProxySliceCooldownUnavailableTest.FILE),
            new Content.From("wheel".getBytes(StandardCharsets.UTF_8))
        ).join();
        final Response rsp = new ProxySlice(
            new NoClients(), Authenticator.ANONYMOUS,
            (line, headers, body) -> CompletableFuture.completedFuture(
                ResponseBuilder.notFound().build()
            ),
            storage, new FromStorageCache(storage), Optional.empty(), "my-pypi-proxy",
            "pypi-proxy", new Unchecked(), new FailingDates(),
            (line, headers, body) -> CompletableFuture.completedFuture(
                ResponseBuilder.notFound().build()
            )
        ).response(
            new RequestLine(RqMethod.GET, "/" + ProxySliceCooldownUnavailableTest.FILE),
            Headers.EMPTY, Content.EMPTY
        ).join();
        MatcherAssert.assertThat(rsp.status().code(), new IsEqual<>(200));
    }

    @Test
    void failedDateLookupDoesNotFailAnAllowedDownload() {
        final AtomicInteger asked = new AtomicInteger();
        final Storage storage = new InMemoryStorage();
        final Response rsp = new ProxySlice(
            new NoClients(), Authenticator.ANONYMOUS,
            ProxySliceCooldownUnavailableTest.upstream(asked, new AtomicInteger()),
            storage, new FromStorageCache(storage), Optional.empty(), "my-pypi-proxy",
            "pypi-proxy", new Unchecked(CooldownResult.allowed()), new FailingDates(),
            (line, headers, body) -> CompletableFuture.completedFuture(
                ResponseBuilder.notFound().build()
            )
        ).response(
            new RequestLine(RqMethod.GET, "/" + ProxySliceCooldownUnavailableTest.FILE),
            Headers.EMPTY, Content.EMPTY
        ).join();
        MatcherAssert.assertThat(
            "the date of the event is only missing", rsp.status().code(), new IsEqual<>(200)
        );
        MatcherAssert.assertThat("fetched", asked.get(), new IsEqual<>(1));
    }

    private static Response get(
        final Storage storage, final AtomicInteger asked, final AtomicInteger all
    ) {
        return new ProxySlice(
            new NoClients(), Authenticator.ANONYMOUS,
            ProxySliceCooldownUnavailableTest.upstream(asked, all), storage,
            new FromStorageCache(storage), Optional.empty(), "my-pypi-proxy", "pypi-proxy",
            new Unchecked(), new NoDates(),
            (line, headers, body) -> CompletableFuture.completedFuture(
                ResponseBuilder.notFound().build()
            )
        ).response(
            new RequestLine(RqMethod.GET, "/" + ProxySliceCooldownUnavailableTest.FILE),
            Headers.EMPTY, Content.EMPTY
        ).join();
    }

    /**
     * Upstream that serves the project page, which dates the version, and
     * the file.
     * @param asked Counter of the requests for the file
     * @param all Counter of all requests
     * @return Upstream
     */
    private static Slice upstream(final AtomicInteger asked, final AtomicInteger all) {
        return (line, headers, body) -> {
            all.incrementAndGet();
            final byte[] answer;
            if (ProxySliceCooldownUnavailableTest.PAGE.equals(line.uri().getPath())) {
                answer = String.format(
                    "{\"meta\":{\"api-version\":\"1.1\"},\"name\":\"example-project\","
                        + "\"files\":[{\"filename\":\"%1$s\","
                        + "\"url\":\"https://files.example/packages/aa/%1$s\","
                        + "\"hashes\":{},\"upload-time\":\"2020-01-01T00:00:00Z\"}]}",
                    ProxySliceCooldownUnavailableTest.FILE
                ).getBytes(StandardCharsets.UTF_8);
            } else {
                asked.incrementAndGet();
                answer = "wheel".getBytes(StandardCharsets.UTF_8);
            }
            return CompletableFuture.completedFuture(ResponseBuilder.ok().body(answer).build());
        };
    }

    /**
     * No mirror clients.
     */
    private static final class NoClients implements ClientSlices {

        @Override
        public Slice http(final String host) {
            throw new UnsupportedOperationException(host);
        }

        @Override
        public Slice http(final String host, final int port) {
            throw new UnsupportedOperationException(host);
        }

        @Override
        public Slice https(final String host) {
            throw new UnsupportedOperationException(host);
        }

        @Override
        public Slice https(final String host, final int port) {
            throw new UnsupportedOperationException(host);
        }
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
        public CompletableFuture<CooldownResult> evaluateWithKnownDate(
            final CooldownRequest request, final Optional<Instant> date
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
