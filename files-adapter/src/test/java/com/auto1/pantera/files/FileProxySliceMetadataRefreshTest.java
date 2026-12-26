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
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.apache.logging.log4j.message.MapMessage;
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
        FileProxySliceMetadataRefreshTest.settle();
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
        FileProxySliceMetadataRefreshTest.settle();
        MatcherAssert.assertThat(
            "a content file is stored once and never asked for again",
            upstream.calls.get(), new IsEqual<>(0)
        );
    }

    @Test
    void refreshFailureKeepsOldCopyAndBacksOff(@TempDir final Path dir) throws Exception {
        final Storage storage = new FileStorage(dir);
        FileProxySliceMetadataRefreshTest.store(dir, storage, META, "old", Duration.ofHours(3));
        final Upstream upstream = new Upstream("new");
        upstream.status(RsStatus.INTERNAL_ERROR);
        final Slice slice = FileProxySliceMetadataRefreshTest.proxy(
            storage, upstream, NoopCooldownService.INSTANCE
        );
        try (Capture capture = Capture.of("com.auto1.pantera.files")) {
            MatcherAssert.assertThat(
                "the stored copy is served",
                FileProxySliceMetadataRefreshTest.text(
                    FileProxySliceMetadataRefreshTest.get(slice, "/tool/index.json", Headers.EMPTY)
                ),
                new IsEqual<>("old")
            );
            FileProxySliceMetadataRefreshTest.awaitCalls(upstream, 1);
            for (int idx = 0; idx < 400
                && capture.action("file_proxy_metadata_refresh").isEmpty(); idx += 1) {
                TimeUnit.MILLISECONDS.sleep(25L);
            }
            MatcherAssert.assertThat(
                "a second stale hit within the pause is served and asks nothing",
                FileProxySliceMetadataRefreshTest.text(
                    FileProxySliceMetadataRefreshTest.get(slice, "/tool/index.json", Headers.EMPTY)
                ),
                new IsEqual<>("old")
            );
            FileProxySliceMetadataRefreshTest.settle();
            MatcherAssert.assertThat(
                "one upstream call: the key is left alone after a failure",
                upstream.calls.get(), new IsEqual<>(1)
            );
            MatcherAssert.assertThat(
                "the failure is logged once, as a WARN",
                capture.action("file_proxy_metadata_refresh").size(), new IsEqual<>(1)
            );
            MatcherAssert.assertThat(
                "outcome",
                capture.action("file_proxy_metadata_refresh").get(0).get("event.outcome"),
                new IsEqual<>("failure")
            );
        }
        MatcherAssert.assertThat(
            "the stored copy is the old one",
            FileProxySliceMetadataRefreshTest.stored(storage, META), new IsEqual<>("old")
        );
    }

    @Test
    void failedCallKeepsOldCopy(@TempDir final Path dir) throws Exception {
        final Storage storage = new FileStorage(dir);
        FileProxySliceMetadataRefreshTest.store(dir, storage, META, "old", Duration.ofHours(3));
        final Upstream upstream = new Upstream("new");
        upstream.fail(true);
        final Slice slice = FileProxySliceMetadataRefreshTest.proxy(
            storage, upstream, NoopCooldownService.INSTANCE
        );
        FileProxySliceMetadataRefreshTest.text(
            FileProxySliceMetadataRefreshTest.get(slice, "/tool/index.json", Headers.EMPTY)
        );
        FileProxySliceMetadataRefreshTest.awaitCalls(upstream, 1);
        FileProxySliceMetadataRefreshTest.settle();
        MatcherAssert.assertThat(
            FileProxySliceMetadataRefreshTest.stored(storage, META), new IsEqual<>("old")
        );
    }

    @Test
    void refreshedCopyIsFreshOnTheNextHit(@TempDir final Path dir) throws Exception {
        final Storage storage = new FileStorage(dir);
        FileProxySliceMetadataRefreshTest.store(dir, storage, META, "old", Duration.ofHours(3));
        final Upstream upstream = new Upstream("new");
        final Slice slice = FileProxySliceMetadataRefreshTest.proxy(
            storage, upstream, NoopCooldownService.INSTANCE
        );
        FileProxySliceMetadataRefreshTest.text(
            FileProxySliceMetadataRefreshTest.get(slice, "/tool/index.json", Headers.EMPTY)
        );
        FileProxySliceMetadataRefreshTest.awaitText(storage, META, "new");
        FileProxySliceMetadataRefreshTest.settle();
        MatcherAssert.assertThat(
            "the next hit serves the refreshed copy",
            FileProxySliceMetadataRefreshTest.text(
                FileProxySliceMetadataRefreshTest.get(slice, "/tool/index.json", Headers.EMPTY)
            ),
            new IsEqual<>("new")
        );
        FileProxySliceMetadataRefreshTest.settle();
        MatcherAssert.assertThat(
            "and asks the upstream no more",
            upstream.calls.get(), new IsEqual<>(1)
        );
    }

    @Test
    void headOnStaleMetadataNeverStoresAnEmptyCopy(@TempDir final Path dir) throws Exception {
        final Storage storage = new FileStorage(dir);
        FileProxySliceMetadataRefreshTest.store(dir, storage, META, "old", Duration.ofHours(3));
        final Upstream upstream = new Upstream("new");
        upstream.headEmpty(true);
        final Slice slice = FileProxySliceMetadataRefreshTest.proxy(
            storage, upstream, NoopCooldownService.INSTANCE
        );
        final Response rsp = slice.response(
            new RequestLine(RqMethod.HEAD, "/tool/index.json"), Headers.EMPTY, Content.EMPTY
        ).get(30, TimeUnit.SECONDS);
        FileProxySliceMetadataRefreshTest.text(rsp);
        MatcherAssert.assertThat("a HEAD hit is answered", rsp.status(), new IsEqual<>(RsStatus.OK));
        FileProxySliceMetadataRefreshTest.awaitText(storage, META, "new");
        MatcherAssert.assertThat(
            "the refresh asked with GET and stored its body, not the empty HEAD answer",
            FileProxySliceMetadataRefreshTest.stored(storage, META), new IsEqual<>("new")
        );
    }

    @Test
    void headMissStoresNothing(@TempDir final Path dir) throws Exception {
        final Storage storage = new FileStorage(dir);
        final Upstream upstream = new Upstream("real");
        upstream.headEmpty(true);
        final Slice slice = FileProxySliceMetadataRefreshTest.proxy(
            storage, upstream, NoopCooldownService.INSTANCE
        );
        final Response head = slice.response(
            new RequestLine(RqMethod.HEAD, "/a/b.zip"), Headers.EMPTY, Content.EMPTY
        ).get(30, TimeUnit.SECONDS);
        FileProxySliceMetadataRefreshTest.text(head);
        FileProxySliceMetadataRefreshTest.settle();
        MatcherAssert.assertThat("HEAD answered", head.status(), new IsEqual<>(RsStatus.OK));
        MatcherAssert.assertThat(
            "a HEAD miss stores nothing",
            storage.exists(new Key.From("a/b.zip")).join(), new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "a following GET serves the real body",
            FileProxySliceMetadataRefreshTest.text(
                FileProxySliceMetadataRefreshTest.get(slice, "/a/b.zip", Headers.EMPTY)
            ),
            new IsEqual<>("real")
        );
        FileProxySliceMetadataRefreshTest.awaitText(storage, new Key.From("a/b.zip"), "real");
        MatcherAssert.assertThat(
            "and stores it",
            FileProxySliceMetadataRefreshTest.stored(storage, new Key.From("a/b.zip")),
            new IsEqual<>("real")
        );
    }

    @Test
    void emptyBodyWithDeclaredLengthIsNotStored(@TempDir final Path dir) throws Exception {
        final Storage storage = new FileStorage(dir);
        final Upstream upstream = new Upstream("real");
        upstream.emptyDeclared(true);
        final Slice slice = FileProxySliceMetadataRefreshTest.proxy(
            storage, upstream, NoopCooldownService.INSTANCE
        );
        final Response rsp = FileProxySliceMetadataRefreshTest.get(slice, "/a/b.zip", Headers.EMPTY);
        try {
            rsp.body().asBytesFuture().get(30, TimeUnit.SECONDS);
        } catch (final java.util.concurrent.ExecutionException ignored) {
            // the broken body fails the read, which is the point
        }
        FileProxySliceMetadataRefreshTest.settle();
        MatcherAssert.assertThat(
            "an empty body where a length was declared is never stored",
            storage.exists(new Key.From("a/b.zip")).join(), new IsEqual<>(false)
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
        FileProxySliceMetadataRefreshTest.settle();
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
     * Let a refresh that was started finish before a test asserts that none was.
     */
    private static void settle() throws Exception {
        TimeUnit.MILLISECONDS.sleep(300L);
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

        private volatile boolean headEmpty;

        private volatile boolean emptyDeclared;

        Upstream(final String body) {
            this.body = body;
        }

        void gate(final CompletableFuture<Void> latch) {
            this.gate.set(latch);
        }

        void status(final RsStatus code) {
            this.status.set(code);
        }

        void headEmpty(final boolean value) {
            this.headEmpty = value;
        }

        void emptyDeclared(final boolean value) {
            this.emptyDeclared = value;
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
                    } else if (this.headEmpty && line.method() == RqMethod.HEAD) {
                        // A real upstream answers HEAD with the headers of the file, no body.
                        res = CompletableFuture.completedFuture(
                            ResponseBuilder.from(this.status.get())
                                .header("Content-Length", String.valueOf(this.body.length()))
                                .build()
                        );
                    } else if (this.emptyDeclared) {
                        res = CompletableFuture.completedFuture(
                            ResponseBuilder.from(this.status.get())
                                .header("Content-Length", String.valueOf(this.body.length()))
                                .build()
                        );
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

    /**
     * Log records of one logger.
     */
    private static final class Capture extends AbstractAppender implements AutoCloseable {

        private final List<Map<String, Object>> events =
            Collections.synchronizedList(new ArrayList<>());

        private final Logger logger;

        private Capture(final Logger logger) {
            super("FileProxySliceMetadataRefreshTest", null, null, true, Property.EMPTY_ARRAY);
            this.logger = logger;
        }

        static Capture of(final String name) {
            final Capture capture = new Capture((Logger) LogManager.getLogger(name));
            capture.start();
            capture.logger.addAppender(capture);
            capture.logger.setLevel(Level.DEBUG);
            return capture;
        }

        List<Map<String, Object>> action(final String action) {
            final List<Map<String, Object>> out = new ArrayList<>();
            synchronized (this.events) {
                for (final Map<String, Object> event : this.events) {
                    if (action.equals(String.valueOf(event.get("event.action")))
                        && "failure".equals(String.valueOf(event.get("event.outcome")))) {
                        out.add(event);
                    }
                }
            }
            return out;
        }

        @Override
        public void append(final LogEvent event) {
            if (event.getMessage() instanceof MapMessage<?, ?> map) {
                final Map<String, Object> data = new HashMap<>();
                map.getData().forEach((key, value) -> data.put(String.valueOf(key), value));
                this.events.add(data);
            }
        }

        @Override
        public void close() {
            this.logger.removeAppender(this);
            this.stop();
        }
    }
}
