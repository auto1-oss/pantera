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
import com.auto1.pantera.asto.Storage;
import com.auto1.pantera.asto.memory.InMemoryStorage;
import com.auto1.pantera.asto.rx.RxStorageWrapper;
import com.auto1.pantera.cooldown.impl.NoopCooldownService;
import com.auto1.pantera.cooldown.metadata.CooldownMetadataService;
import com.auto1.pantera.cooldown.metadata.MetadataFilter;
import com.auto1.pantera.cooldown.metadata.MetadataParser;
import com.auto1.pantera.cooldown.metadata.MetadataRewriter;
import com.auto1.pantera.cooldown.metadata.NoopCooldownMetadataService;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.RsStatus;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.headers.Header;
import com.auto1.pantera.http.log.RequestTrace;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqMethod;
import com.auto1.pantera.npm.proxy.http.CachedNpmProxySlice;
import com.auto1.pantera.npm.proxy.http.NpmProxySlice;
import com.auto1.pantera.npm.proxy.model.NpmPackage;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Packument read-ahead of {@link NpmProxy}, through the slices a repository
 * is served with.
 *
 * @since 2.2.21
 */
final class NpmProxyReadAheadTest {

    private static final String LAST_MODIFIED = "Tue, 24 Mar 2020 12:15:16 GMT";

    @TempDir
    Path tmp;

    private ExecutorService executor;

    private Storage storage;

    private Upstream upstream;

    @BeforeEach
    void setUp() {
        this.executor = Executors.newFixedThreadPool(4);
        this.storage = new InMemoryStorage();
        this.upstream = new Upstream();
    }

    @AfterEach
    void tearDown() {
        this.executor.shutdownNow();
    }

    @Test
    @Timeout(60)
    void aClientRequestJoinsTheReadAheadOfTheSamePackage() throws Exception {
        this.upstream.with("b", NpmProxyReadAheadTest.packument("b", "1.0.0", Map.of()));
        final CountDownLatch release = this.upstream.hold("/b");
        final NpmProxy npm = this.npm(Duration.ofHours(1), ReadAhead.Settings.OFF);
        final CompletableFuture<ReadAhead.Outcome> ahead = npm.prefetch("b");
        NpmProxyReadAheadTest.await(() -> this.upstream.asked("/b") == 1, "the read-ahead asked");
        final CompletableFuture<Optional<NpmPackage.Metadata>> client = CompletableFuture.supplyAsync(
            () -> npm.getPackageMetadataOnly("b").map(Optional::of)
                .toSingle(Optional.empty()).blockingGet(),
            this.executor
        );
        TimeUnit.MILLISECONDS.sleep(300L);
        release.countDown();
        MatcherAssert.assertThat(
            "the client gets the packument", client.get(30, TimeUnit.SECONDS).isPresent(),
            new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "the read-ahead fetched it", ahead.get(30, TimeUnit.SECONDS),
            new IsEqual<>(ReadAhead.Outcome.FETCHED)
        );
        MatcherAssert.assertThat("upstream asked once", this.upstream.asked("/b"), new IsEqual<>(1));
    }

    @Test
    @Timeout(60)
    void readAheadOfAStoredPackageAsksUpstreamNothing() throws Exception {
        this.upstream.with("b", NpmProxyReadAheadTest.packument("b", "1.0.0", Map.of()));
        final NpmProxy npm = this.npm(Duration.ofMillis(1), ReadAhead.Settings.OFF);
        npm.getPackageMetadataOnly("b").blockingGet();
        TimeUnit.MILLISECONDS.sleep(20L);
        MatcherAssert.assertThat(
            "stored, even when stale", npm.prefetch("b").get(30, TimeUnit.SECONDS),
            new IsEqual<>(ReadAhead.Outcome.STORED)
        );
        TimeUnit.MILLISECONDS.sleep(300L);
        MatcherAssert.assertThat(
            "no refresh either", this.upstream.asked("/b"), new IsEqual<>(1)
        );
    }

    @Test
    @Timeout(60)
    void readAheadOfAMissingPackageIsNotFound() throws Exception {
        MatcherAssert.assertThat(
            this.npm(Duration.ofHours(1), ReadAhead.Settings.OFF).prefetch("nope")
                .get(30, TimeUnit.SECONDS),
            new IsEqual<>(ReadAhead.Outcome.NOT_FOUND)
        );
    }

    @Test
    @Timeout(60)
    void servingAPackumentReadsAheadWhatItsLatestDependsOn() throws Exception {
        this.upstream
            .with("a", NpmProxyReadAheadTest.packument("a", "1.0.0", Map.of("1.0.0", "b")))
            .with("b", NpmProxyReadAheadTest.packument("b", "1.0.0", Map.of()));
        final Slice slice = this.slice(NoopCooldownMetadataService.INSTANCE, this.on());
        MatcherAssert.assertThat(
            "a is served", NpmProxyReadAheadTest.ask(slice, "/a", false), new IsEqual<>(RsStatus.OK)
        );
        NpmProxyReadAheadTest.await(() -> this.upstream.asked("/b") == 1, "b is read ahead");
        MatcherAssert.assertThat(
            "b is served", NpmProxyReadAheadTest.ask(slice, "/b", false), new IsEqual<>(RsStatus.OK)
        );
        MatcherAssert.assertThat(
            "from storage", this.upstream.asked("/b"), new IsEqual<>(1)
        );
    }

    @Test
    @Timeout(60)
    void withCooldownReadsAheadTheVersionCooldownAllows() throws Exception {
        this.upstream
            .with(
                "a",
                NpmProxyReadAheadTest.packument(
                    "a", "2.0.0", Map.of("1.0.0", "old", "2.0.0", "new")
                )
            )
            .with("old", NpmProxyReadAheadTest.packument("old", "1.0.0", Map.of()))
            .with("new", NpmProxyReadAheadTest.packument("new", "1.0.0", Map.of()));
        final Slice slice = this.slice(new Cooled("2.0.0", "1.0.0"), this.on());
        MatcherAssert.assertThat(
            "a is served", NpmProxyReadAheadTest.ask(slice, "/a", false), new IsEqual<>(RsStatus.OK)
        );
        NpmProxyReadAheadTest.await(
            () -> this.upstream.asked("/old") == 1, "the allowed version's dependency is read ahead"
        );
        TimeUnit.MILLISECONDS.sleep(300L);
        MatcherAssert.assertThat(
            "the withheld version's dependency is not", this.upstream.asked("/new"),
            new IsEqual<>(0)
        );
    }

    @Test
    @Timeout(60)
    void aReplayReadsNothingAhead() throws Exception {
        this.upstream
            .with("a", NpmProxyReadAheadTest.packument("a", "1.0.0", Map.of("1.0.0", "b")))
            .with("b", NpmProxyReadAheadTest.packument("b", "1.0.0", Map.of()));
        final Slice slice = this.slice(NoopCooldownMetadataService.INSTANCE, this.on());
        MatcherAssert.assertThat(
            "a is replayed", NpmProxyReadAheadTest.ask(slice, "/a", true), new IsEqual<>(RsStatus.OK)
        );
        TimeUnit.MILLISECONDS.sleep(500L);
        MatcherAssert.assertThat("b is not read ahead", this.upstream.asked("/b"), new IsEqual<>(0));
    }

    private ReadAhead.Settings on() {
        return new ReadAhead.Settings(true, 4, 100, "npm-proxy", outcome -> { });
    }

    private NpmProxy npm(final Duration ttl, final ReadAhead.Settings settings) {
        return new NpmProxy(
            new RxNpmProxyStorage(new RxStorageWrapper(this.storage), null, this.executor, this.tmp),
            new HttpNpmRemote(this.upstream, this.executor, this.tmp),
            ttl, null, null, null, settings
        );
    }

    private Slice slice(final CooldownMetadataService cooldown, final ReadAhead.Settings settings) {
        return new CachedNpmProxySlice(
            new NpmProxySlice(
                "", this.npm(Duration.ofHours(1), settings), Optional.empty(), "npm-proxy",
                "npm-proxy", NoopCooldownService.INSTANCE, cooldown, this.upstream
            ),
            Optional.of(this.storage), "npm-proxy", "https://registry.npmjs.org", "npm-proxy"
        );
    }

    /**
     * Packument with one dependency per version.
     *
     * @param name Package name
     * @param latest Latest version
     * @param deps Dependency by version; a version without one has none
     * @return Document
     */
    private static String packument(
        final String name, final String latest, final Map<String, String> deps
    ) {
        final StringBuilder versions = new StringBuilder();
        final StringBuilder time = new StringBuilder();
        final Set<String> all = new java.util.TreeSet<>(deps.keySet());
        all.add(latest);
        for (final String version : all) {
            if (versions.length() > 0) {
                versions.append(',');
                time.append(',');
            }
            versions.append('"').append(version).append("\":{\"name\":\"").append(name)
                .append("\",\"version\":\"").append(version).append('"');
            if (deps.containsKey(version)) {
                versions.append(",\"dependencies\":{\"").append(deps.get(version))
                    .append("\":\"^1.0.0\"}");
            }
            versions.append(",\"dist\":{\"tarball\":\"/").append(name).append("/-/")
                .append(name).append('-').append(version).append(".tgz\"}}");
            time.append('"').append(version).append("\":\"2020-01-0")
                .append(version.charAt(0)).append("T00:00:00.000Z\"");
        }
        return "{\"name\":\"" + name + "\",\"dist-tags\":{\"latest\":\"" + latest + "\"},"
            + "\"versions\":{" + versions + "},\"time\":{" + time + "}}";
    }

    private static RsStatus ask(final Slice slice, final String path, final boolean replay)
        throws Exception {
        final Headers headers = Headers.from("Accept", "application/vnd.npm.install-v1+json");
        final String trace = RequestTrace.instance().open();
        if (replay) {
            headers.add(new Header(RequestTrace.HEADER, trace));
        }
        try {
            final Response response = slice.response(
                new RequestLine(RqMethod.GET, path), headers, Content.EMPTY
            ).get(30, TimeUnit.SECONDS);
            response.body().asBytesFuture().get(30, TimeUnit.SECONDS);
            return response.status();
        } finally {
            RequestTrace.instance().close(trace);
        }
    }

    private static void await(final BooleanSupplier condition, final String what)
        throws Exception {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("timed out waiting: " + what);
            }
            TimeUnit.MILLISECONDS.sleep(10L);
        }
    }

    /**
     * Upstream registry serving packuments by name, counting requests.
     */
    private static final class Upstream implements Slice {

        private final Map<String, byte[]> files = new ConcurrentHashMap<>();

        private final Map<String, AtomicInteger> requests = new ConcurrentHashMap<>();

        private final Map<String, CountDownLatch> held = new ConcurrentHashMap<>();

        @Override
        public CompletableFuture<Response> response(
            final RequestLine line, final Headers headers, final Content body
        ) {
            final String path = line.uri().getPath();
            this.requests.computeIfAbsent(path, key -> new AtomicInteger()).incrementAndGet();
            final CountDownLatch latch = this.held.get(path);
            final CompletableFuture<Void> ready;
            if (latch == null) {
                ready = CompletableFuture.completedFuture(null);
            } else {
                ready = CompletableFuture.runAsync(
                    () -> {
                        try {
                            latch.await(30, TimeUnit.SECONDS);
                        } catch (final InterruptedException ex) {
                            Thread.currentThread().interrupt();
                        }
                    }
                );
            }
            return ready.thenApply(
                ignored -> {
                    final byte[] file = this.files.get(path);
                    final Response response;
                    if (file == null) {
                        response = ResponseBuilder.notFound().build();
                    } else {
                        response = ResponseBuilder.ok()
                            .header("Last-Modified", NpmProxyReadAheadTest.LAST_MODIFIED)
                            .body(file)
                            .build();
                    }
                    return response;
                }
            );
        }

        Upstream with(final String name, final String doc) {
            this.files.put("/" + name, doc.getBytes(StandardCharsets.UTF_8));
            return this;
        }

        CountDownLatch hold(final String path) {
            final CountDownLatch latch = new CountDownLatch(1);
            this.held.put(path, latch);
            return latch;
        }

        int asked(final String path) {
            final AtomicInteger count = this.requests.get(path);
            return count == null ? 0 : count.get();
        }
    }

    /**
     * Cooldown that withholds one version and serves another as latest,
     * as the filter service does.
     */
    private static final class Cooled implements CooldownMetadataService {

        private final String blocked;

        private final String latest;

        Cooled(final String blocked, final String latest) {
            this.blocked = blocked;
            this.latest = latest;
        }

        @Override
        public <T> CompletableFuture<byte[]> filterMetadata(
            final String repoType,
            final String repoName,
            final String packageName,
            final byte[] rawMetadata,
            final MetadataParser<T> parser,
            final MetadataFilter<T> filter,
            final MetadataRewriter<T> rewriter
        ) {
            try {
                return CompletableFuture.completedFuture(
                    rewriter.rewrite(
                        filter.updateLatest(
                            filter.filter(parser.parse(rawMetadata), Set.of(this.blocked)),
                            this.latest
                        )
                    )
                );
            } catch (final Exception ex) {
                throw new CompletionException(ex);
            }
        }

        @Override
        public void invalidate(final String repoType, final String repoName, final String name) {
            // Nothing is cached.
        }

        @Override
        public void invalidateAll(final String repoType, final String repoName) {
            // Nothing is cached.
        }

        @Override
        public void clearAll() {
            // Nothing is cached.
        }

        @Override
        public String stats() {
            return "Cooled";
        }
    }
}
