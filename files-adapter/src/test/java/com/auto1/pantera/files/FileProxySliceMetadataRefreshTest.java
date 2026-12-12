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
package com.auto1.pantera.files;

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.asto.Key;
import com.auto1.pantera.asto.Storage;
import com.auto1.pantera.asto.cache.FromStorageCache;
import com.auto1.pantera.asto.fs.FileStorage;
import com.auto1.pantera.cooldown.api.CooldownBlock;
import com.auto1.pantera.cooldown.api.CooldownInspector;
import com.auto1.pantera.cooldown.api.CooldownReason;
import com.auto1.pantera.cooldown.api.CooldownRequest;
import com.auto1.pantera.cooldown.api.CooldownResult;
import com.auto1.pantera.cooldown.api.CooldownService;
import com.auto1.pantera.cooldown.impl.NoopCooldownService;
import com.auto1.pantera.cooldown.response.CooldownResponseRegistry;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.RsStatus;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.cache.MetadataFreshness;
import com.auto1.pantera.http.log.RequestTrace;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqMethod;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Metadata paths of {@link FileProxySlice}: a stored copy older than the
 * period is served at once and fetched again in the background; content
 * paths never are; metadata is not held back by cooldown. The storage is a
 * {@link FileStorage}, which dates a file by its modification time.
 *
 * @since 2.2.21
 */
@Timeout(120)
final class FileProxySliceMetadataRefreshTest {

    /**
     * Rule: every {@code index.json} is metadata, two hours old is stale.
     */
    private static final MetadataFreshness RULE = new MetadataFreshness(
        List.of("**/index.json"), Duration.ofHours(2)
    );

    /**
     * Metadata under test.
     */
    private static final Key META = new Key.From("tool/index.json");

    @BeforeEach
    void setUp() {
        CooldownResponseRegistry.instance().register(new FileProxyCooldownResponseFactory());
    }

    @Test
    void staleMetadataServedThenRefreshed(@TempDir final Path dir) throws Exception {
        final Storage storage = new FileStorage(dir);
        FileProxySliceMetadataRefreshTest.store(dir, storage, META, "old", Duration.ofHours(3));
        final Upstream upstream = new Upstream("new");
        final CompletableFuture<Void> gate = new CompletableFuture<>();
        upstream.gate(gate);
        final Response rsp = FileProxySliceMetadataRefreshTest.get(
            FileProxySliceMetadataRefreshTest.proxy(storage, upstream, NoopCooldownService.INSTANCE),
            "/tool/index.json", Headers.EMPTY
        );
        MatcherAssert.assertThat(
            "the stored copy is served while the refresh is still waiting for the upstream",
            FileProxySliceMetadataRefreshTest.text(rsp), new IsEqual<>("old")
        );
        MatcherAssert.assertThat("answered 200", rsp.status(), new IsEqual<>(RsStatus.OK));
        gate.complete(null);
        FileProxySliceMetadataRefreshTest.awaitText(storage, META, "new");
        MatcherAssert.assertThat(
            "the upstream was asked once",
            upstream.calls.get(), new IsEqual<>(1)
        );
        MatcherAssert.assertThat(
            "the stored copy is the new one",
            FileProxySliceMetadataRefreshTest.stored(storage, META), new IsEqual<>("new")
        );
    }

    @Test
    void oneRefreshInFlightPerKey(@TempDir final Path dir) throws Exception {
        final Storage storage = new FileStorage(dir);
        FileProxySliceMetadataRefreshTest.store(dir, storage, META, "old", Duration.ofHours(3));
        final Upstream upstream = new Upstream("new");
        final CompletableFuture<Void> gate = new CompletableFuture<>();
        upstream.gate(gate);
        final Slice slice = FileProxySliceMetadataRefreshTest.proxy(
            storage, upstream, NoopCooldownService.INSTANCE
        );
        for (int idx = 0; idx < 5; idx += 1) {
            FileProxySliceMetadataRefreshTest.text(
                FileProxySliceMetadataRefreshTest.get(slice, "/tool/index.json", Headers.EMPTY)
            );
        }
        MatcherAssert.assertThat(
            "five stale hits while a refresh runs make one upstream request",
            upstream.calls.get(), new IsEqual<>(1)
        );
        gate.complete(null);
        FileProxySliceMetadataRefreshTest.awaitText(storage, META, "new");
    }

    @Test
    void freshMetadataNoUpstreamCall(@TempDir final Path dir) throws Exception {
        final Storage storage = new FileStorage(dir);
        FileProxySliceMetadataRefreshTest.store(dir, storage, META, "old", Duration.ofMinutes(5));
        final Upstream upstream = new Upstream("new");
        final Response rsp = FileProxySliceMetadataRefreshTest.get(
            FileProxySliceMetadataRefreshTest.proxy(storage, upstream, NoopCooldownService.INSTANCE),
            "/tool/index.json", Headers.EMPTY
        );
        MatcherAssert.assertThat(
            "served from the cache",
            FileProxySliceMetadataRefreshTest.text(rsp), new IsEqual<>("old")
        );
        MatcherAssert.assertThat(
            "a copy younger than the period is not refreshed",
            upstream.calls.get(), new IsEqual<>(0)
        );
    }

    @Test
    void freshMetadataHitAddsNoStorageCall(@TempDir final Path dir) throws Exception {
        final Storage origin = new FileStorage(dir);
        FileProxySliceMetadataRefreshTest.store(dir, origin, META, "old", Duration.ofMinutes(5));
        final Counting storage = new Counting(origin);
        final Upstream upstream = new Upstream("new");
        final Response rsp = FileProxySliceMetadataRefreshTest.get(
            FileProxySliceMetadataRefreshTest.proxy(
                storage, upstream, NoopCooldownService.INSTANCE
            ),
            "/tool/index.json", Headers.EMPTY
        );
        MatcherAssert.assertThat(
            "served from the cache",
            FileProxySliceMetadataRefreshTest.text(rsp), new IsEqual<>("old")
        );
        MatcherAssert.assertThat(
            "the age comes with the read: one presence check and one read, as for content",
            storage.exists.get() + storage.values.get(), new IsEqual<>(2)
        );
        MatcherAssert.assertThat(
            "no list, save or delete", storage.others.get(), new IsEqual<>(0)
        );
        MatcherAssert.assertThat("no upstream call", upstream.calls.get(), new IsEqual<>(0));
    }

    @Test
    void contentPathNeverRefreshed(@TempDir final Path dir) throws Exception {
        final Storage storage = new FileStorage(dir);
        final Key zip = new Key.From("tool/1.0/tool.zip");
        FileProxySliceMetadataRefreshTest.store(dir, storage, zip, "zip", Duration.ofDays(30));
        final Upstream upstream = new Upstream("new");
        final Response rsp = FileProxySliceMetadataRefreshTest.get(
            FileProxySliceMetadataRefreshTest.proxy(storage, upstream, NoopCooldownService.INSTANCE),
            "/tool/1.0/tool.zip", Headers.EMPTY
        );
        MatcherAssert.assertThat(
            "served from the cache",
            FileProxySliceMetadataRefreshTest.text(rsp), new IsEqual<>("zip")
        );
        MatcherAssert.assertThat(
            "a content file is stored once and never asked for again",
            upstream.calls.get(), new IsEqual<>(0)
        );
    }

    @Test
    void refreshFailureKeepsOldCopy(@TempDir final Path dir) throws Exception {
        final Storage storage = new FileStorage(dir);
        FileProxySliceMetadataRefreshTest.store(dir, storage, META, "old", Duration.ofHours(3));
        final Upstream upstream = new Upstream("new");
        upstream.status(RsStatus.INTERNAL_ERROR);
        final Slice slice = FileProxySliceMetadataRefreshTest.proxy(
            storage, upstream, NoopCooldownService.INSTANCE
        );
        MatcherAssert.assertThat(
            "the stored copy is served",
            FileProxySliceMetadataRefreshTest.text(
                FileProxySliceMetadataRefreshTest.get(slice, "/tool/index.json", Headers.EMPTY)
            ),
            new IsEqual<>("old")
        );
        FileProxySliceMetadataRefreshTest.awaitCalls(upstream, 1);
        upstream.fail(true);
        FileProxySliceMetadataRefreshTest.awaitIdle(slice, upstream, 2);
        MatcherAssert.assertThat(
            "an upstream error and a failed call both keep the stored copy",
            FileProxySliceMetadataRefreshTest.stored(storage, META), new IsEqual<>("old")
        );
        MatcherAssert.assertThat(
            "and it is still served",
            FileProxySliceMetadataRefreshTest.text(
                FileProxySliceMetadataRefreshTest.get(slice, "/tool/index.json", Headers.EMPTY)
            ),
            new IsEqual<>("old")
        );
    }

    @Test
    void replayDoesNotRefresh(@TempDir final Path dir) throws Exception {
        final Storage storage = new FileStorage(dir);
        FileProxySliceMetadataRefreshTest.store(dir, storage, META, "old", Duration.ofHours(3));
        final Upstream upstream = new Upstream("new");
        final String trace = RequestTrace.instance().open();
        try {
            final Response rsp = FileProxySliceMetadataRefreshTest.get(
                FileProxySliceMetadataRefreshTest.proxy(
                    storage, upstream, NoopCooldownService.INSTANCE
                ),
                "/tool/index.json", Headers.from(RequestTrace.HEADER, trace)
            );
            MatcherAssert.assertThat(
                "a replay is served from the cache",
                FileProxySliceMetadataRefreshTest.text(rsp), new IsEqual<>("old")
            );
        } finally {
            RequestTrace.instance().close(trace);
        }
        MatcherAssert.assertThat(
            "a replay starts no refresh",
            upstream.calls.get(), new IsEqual<>(0)
        );
    }

    @Test
    void metadataPathNotBlockedByCooldown(@TempDir final Path dir) throws Exception {
        final Storage storage = new FileStorage(dir);
        final Upstream upstream = new Upstream("meta");
        final Response rsp = FileProxySliceMetadataRefreshTest.get(
            FileProxySliceMetadataRefreshTest.proxy(storage, upstream, new BlockAll()),
            "/tool/index.json", Headers.EMPTY
        );
        MatcherAssert.assertThat("served", rsp.status(), new IsEqual<>(RsStatus.OK));
        MatcherAssert.assertThat(
            "served with the upstream body",
            FileProxySliceMetadataRefreshTest.text(rsp), new IsEqual<>("meta")
        );
        FileProxySliceMetadataRefreshTest.awaitText(storage, META, "meta");
        MatcherAssert.assertThat(
            "stored",
            FileProxySliceMetadataRefreshTest.stored(storage, META), new IsEqual<>("meta")
        );
    }

    @Test
    void contentPathStillBlockedByCooldown(@TempDir final Path dir) throws Exception {
        final Storage storage = new FileStorage(dir);
        final Upstream upstream = new Upstream("zip");
        final Response rsp = FileProxySliceMetadataRefreshTest.get(
            FileProxySliceMetadataRefreshTest.proxy(storage, upstream, new BlockAll()),
            "/tool/1.0/tool.zip", Headers.EMPTY
        );
        FileProxySliceMetadataRefreshTest.text(rsp);
        MatcherAssert.assertThat(
            "refused with the cooldown answer", rsp.status().code(), new IsEqual<>(403)
        );
        MatcherAssert.assertThat(
            "nothing is stored",
            storage.exists(new Key.From("tool/1.0/tool.zip")).join(), new IsEqual<>(false)
        );
    }

    private static void store(
        final Path dir, final Storage storage, final Key key, final String text,
        final Duration age
    ) throws Exception {
        storage.save(key, new Content.From(text.getBytes(StandardCharsets.UTF_8))).join();
        Files.setLastModifiedTime(
            dir.resolve(key.string()), FileTime.from(Instant.now().minus(age))
        );
    }

    private static String stored(final Storage storage, final Key key) {
        return new String(storage.value(key).join().asBytes(), StandardCharsets.UTF_8);
    }

    private static void awaitText(final Storage storage, final Key key, final String text)
        throws Exception {
        for (int idx = 0; idx < 400
            && !FileProxySliceMetadataRefreshTest.holds(storage, key, text); idx += 1) {
            TimeUnit.MILLISECONDS.sleep(25L);
        }
    }

    private static boolean holds(final Storage storage, final Key key, final String text) {
        boolean res = false;
        try {
            res = storage.exists(key).join()
                && text.equals(FileProxySliceMetadataRefreshTest.stored(storage, key));
        } catch (final RuntimeException ignored) {
            res = false;
        }
        return res;
    }

    private static void awaitCalls(final Upstream upstream, final int calls) throws Exception {
        for (int idx = 0; idx < 400 && upstream.calls.get() < calls; idx += 1) {
            TimeUnit.MILLISECONDS.sleep(25L);
        }
    }

    /**
     * Hit again until the upstream has been asked the given number of times:
     * a refresh still in flight when the hit comes joins it, so a hit may
     * not start a new one at once.
     */
    private static void awaitIdle(final Slice slice, final Upstream upstream, final int calls)
        throws Exception {
        for (int idx = 0; idx < 400 && upstream.calls.get() < calls; idx += 1) {
            FileProxySliceMetadataRefreshTest.text(
                FileProxySliceMetadataRefreshTest.get(slice, "/tool/index.json", Headers.EMPTY)
            );
            TimeUnit.MILLISECONDS.sleep(25L);
        }
        TimeUnit.MILLISECONDS.sleep(200L);
    }

    private static Slice proxy(
        final Storage storage, final Upstream upstream, final CooldownService cooldown
    ) {
        final Supplier<MetadataFreshness> rule = () -> FileProxySliceMetadataRefreshTest.RULE;
        // Refreshes in flight are shared per repository name and key: a name of
        // its own keeps one test's refresh out of the next one's.
        return new FileProxySlice(
            upstream, new FromStorageCache(storage), Optional.empty(),
            "files_proxy_" + System.nanoTime(),
            "file-proxy", cooldown, "http://upstream.example.com/", Optional.of(storage), rule
        );
    }

    private static Response get(final Slice slice, final String path, final Headers headers)
        throws Exception {
        return slice.response(new RequestLine(RqMethod.GET, path), headers, Content.EMPTY)
            .get(30, TimeUnit.SECONDS);
    }

    private static String text(final Response rsp) throws Exception {
        return new String(rsp.body().asBytesFuture().get(30, TimeUnit.SECONDS), StandardCharsets.UTF_8);
    }

    /**
     * Counting upstream with a body, a status, a failure switch and a gate
     * its answers wait for.
     */
    private static final class Upstream implements Slice {

        final AtomicInteger calls = new AtomicInteger();

        private final String body;

        private final AtomicReference<RsStatus> status = new AtomicReference<>(RsStatus.OK);

        private final AtomicReference<CompletableFuture<Void>> gate =
            new AtomicReference<>(CompletableFuture.completedFuture(null));

        private volatile boolean failing;

        Upstream(final String body) {
            this.body = body;
        }

        void gate(final CompletableFuture<Void> latch) {
            this.gate.set(latch);
        }

        void status(final RsStatus code) {
            this.status.set(code);
        }

        void fail(final boolean value) {
            this.failing = value;
        }

        @Override
        public CompletableFuture<Response> response(
            final RequestLine line, final Headers headers, final Content content
        ) {
            this.calls.incrementAndGet();
            return this.gate.get().thenCompose(
                ignored -> {
                    final CompletableFuture<Response> res;
                    if (this.failing) {
                        res = CompletableFuture.failedFuture(new IllegalStateException("down"));
                    } else {
                        res = CompletableFuture.completedFuture(
                            ResponseBuilder.from(this.status.get())
                                .body(this.body.getBytes(StandardCharsets.UTF_8)).build()
                        );
                    }
                    return res;
                }
            );
        }
    }

    /**
     * Cooldown that would block everything.
     */
    private static final class BlockAll implements CooldownService {
        @Override
        public CompletableFuture<CooldownResult> evaluate(
            final CooldownRequest request, final CooldownInspector inspector
        ) {
            return CompletableFuture.completedFuture(
                CooldownResult.blocked(
                    new CooldownBlock(
                        request.repoType(), request.repoName(), request.artifact(),
                        request.version(), CooldownReason.FRESH_RELEASE,
                        Instant.now(), Instant.now().plus(Duration.ofDays(7)), List.of()
                    )
                )
            );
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
     * Storage that counts calls.
     */
    private static final class Counting extends Storage.Wrap {

        final AtomicInteger values = new AtomicInteger();

        final AtomicInteger exists = new AtomicInteger();

        final AtomicInteger others = new AtomicInteger();

        Counting(final Storage origin) {
            super(origin);
        }

        @Override
        public CompletableFuture<Content> value(final Key key) {
            this.values.incrementAndGet();
            return super.value(key);
        }

        @Override
        public CompletableFuture<Boolean> exists(final Key key) {
            this.exists.incrementAndGet();
            return super.exists(key);
        }

        @Override
        public CompletableFuture<java.util.Collection<Key>> list(final Key prefix) {
            this.others.incrementAndGet();
            return super.list(prefix);
        }

        @Override
        public CompletableFuture<Void> save(final Key key, final Content content) {
            this.others.incrementAndGet();
            return super.save(key, content);
        }

        @Override
        public CompletableFuture<Void> delete(final Key key) {
            this.others.incrementAndGet();
            return super.delete(key);
        }
    }
}
