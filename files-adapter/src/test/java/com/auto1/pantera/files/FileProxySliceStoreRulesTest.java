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
import com.auto1.pantera.asto.cache.Cache;
import com.auto1.pantera.asto.cache.FromStorageCache;
import com.auto1.pantera.asto.fs.FileStorage;
import com.auto1.pantera.cooldown.impl.NoopCooldownService;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.RsStatus;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqMethod;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.hamcrest.core.StringContains;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * What a file proxy stores, and what a listing of it shows. The storage is a
 * {@link FileStorage}: an in-memory storage lets a file and a directory share
 * a name, a disk does not.
 *
 * @since 2.2.21
 */
@Timeout(120)
final class FileProxySliceStoreRulesTest {

    /**
     * A browser's Accept header.
     */
    private static final String BROWSER =
        "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8";

    @ParameterizedTest
    @ValueSource(strings = {"/consul/", "/", "/consul/1.6.2/"})
    void listingShowsCacheWithoutUpstream(final String path, @TempDir final Path dir)
        throws Exception {
        final Storage storage = new FileStorage(dir);
        storage.save(
            new Key.From("consul/1.6.2/c.zip"), new Content.From("z".getBytes())
        ).join();
        final AtomicInteger upstream = new AtomicInteger();
        final Response rsp = FileProxySliceStoreRulesTest.get(
            FileProxySliceStoreRulesTest.proxy(upstream, storage, false), path, Headers.EMPTY
        );
        MatcherAssert.assertThat("status", rsp.status(), new IsEqual<>(RsStatus.OK));
        MatcherAssert.assertThat(
            "lists the cached version",
            new String(rsp.body().asBytesFuture().get(30, TimeUnit.SECONDS), StandardCharsets.UTF_8),
            new StringContains("consul/1.6.2/c.zip")
        );
        MatcherAssert.assertThat("upstream not asked", upstream.get(), new IsEqual<>(0));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/consul/", "/"})
    void browserListingNeverReachesUpstream(final String path, @TempDir final Path dir)
        throws Exception {
        final AtomicInteger upstream = new AtomicInteger();
        final Response rsp = FileProxySliceStoreRulesTest.get(
            FileProxySliceStoreRulesTest.proxy(upstream, new FileStorage(dir), false), path,
            Headers.from("Accept", FileProxySliceStoreRulesTest.BROWSER)
        );
        MatcherAssert.assertThat(
            "a browser gets 404 here so the HTML index can follow",
            rsp.status(), new IsEqual<>(RsStatus.NOT_FOUND)
        );
        MatcherAssert.assertThat("upstream not asked", upstream.get(), new IsEqual<>(0));
    }

    @Test
    void listingOfAnEmptyCacheIsEmptyNotUpstream(@TempDir final Path dir) throws Exception {
        final AtomicInteger upstream = new AtomicInteger();
        final Response rsp = FileProxySliceStoreRulesTest.get(
            FileProxySliceStoreRulesTest.proxy(upstream, new FileStorage(dir), false),
            "/nothing/", Headers.EMPTY
        );
        MatcherAssert.assertThat("upstream not asked", upstream.get(), new IsEqual<>(0));
        MatcherAssert.assertThat("answered", rsp.status(), new IsEqual<>(RsStatus.OK));
    }

    @Test
    void undatedFileIsStored(@TempDir final Path dir) throws Exception {
        final Storage storage = new FileStorage(dir);
        final Response rsp = FileProxySliceStoreRulesTest.get(
            FileProxySliceStoreRulesTest.proxy(new AtomicInteger(), storage, false),
            "/terraform/index.json", Headers.EMPTY
        );
        rsp.body().asBytesFuture().get(30, TimeUnit.SECONDS);
        FileProxySliceStoreRulesTest.await(storage, new Key.From("terraform/index.json"));
        MatcherAssert.assertThat(
            "the undated file is stored",
            storage.exists(new Key.From("terraform/index.json")).join(), new IsEqual<>(true)
        );
    }

    @Test
    void staleListingFileBlockingADirectoryIsRemoved(@TempDir final Path dir) throws Exception {
        final Storage storage = new FileStorage(dir);
        storage.save(new Key.From("consul"), new Content.From("<html>".getBytes())).join();
        final Response rsp = FileProxySliceStoreRulesTest.get(
            FileProxySliceStoreRulesTest.proxy(new AtomicInteger(), storage, false),
            "/consul/1.6.2/c.zip", Headers.EMPTY
        );
        rsp.body().asBytesFuture().get(30, TimeUnit.SECONDS);
        final Key stored = new Key.From("consul/1.6.2/c.zip");
        FileProxySliceStoreRulesTest.await(storage, stored);
        MatcherAssert.assertThat(
            "the file is stored", storage.exists(stored).join(), new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "the stale listing file is gone",
            storage.exists(new Key.From("consul")).join(), new IsEqual<>(false)
        );
    }

    @Test
    void failedFetchLeavesTheBlockingFileAlone(@TempDir final Path dir) throws Exception {
        final Storage storage = new FileStorage(dir);
        storage.save(new Key.From("consul"), new Content.From("<html>".getBytes())).join();
        final Response rsp = FileProxySliceStoreRulesTest.get(
            FileProxySliceStoreRulesTest.proxy(new AtomicInteger(), storage, true),
            "/consul/1.6.2/c.zip", Headers.EMPTY
        );
        rsp.body().asBytesFuture().get(30, TimeUnit.SECONDS);
        MatcherAssert.assertThat(
            "nothing will be stored, so nothing is removed",
            storage.exists(new Key.From("consul")).join(), new IsEqual<>(true)
        );
    }

    @Test
    void directoryIsNeverDeleted(@TempDir final Path dir) throws Exception {
        final Storage storage = new FileStorage(dir);
        storage.save(new Key.From("consul/old/a.zip"), new Content.From("a".getBytes())).join();
        final Response rsp = FileProxySliceStoreRulesTest.get(
            FileProxySliceStoreRulesTest.proxy(new AtomicInteger(), storage, false),
            "/consul/1.6.2/c.zip", Headers.EMPTY
        );
        rsp.body().asBytesFuture().get(30, TimeUnit.SECONDS);
        FileProxySliceStoreRulesTest.await(storage, new Key.From("consul/1.6.2/c.zip"));
        MatcherAssert.assertThat(
            "files in the directory stay",
            storage.exists(new Key.From("consul/old/a.zip")).join(), new IsEqual<>(true)
        );
    }

    @Test
    void cacheHitMakesOneStorageRead(@TempDir final Path dir) throws Exception {
        final Storage origin = new FileStorage(dir);
        origin.save(new Key.From("a/b.zip"), new Content.From("zip".getBytes())).join();
        final Counting storage = new Counting(origin);
        final AtomicInteger upstream = new AtomicInteger();
        final Response rsp = FileProxySliceStoreRulesTest.get(
            FileProxySliceStoreRulesTest.proxy(upstream, storage, false), "/a/b.zip",
            Headers.EMPTY
        );
        MatcherAssert.assertThat(
            "served from the cache",
            new String(rsp.body().asBytesFuture().get(30, TimeUnit.SECONDS), StandardCharsets.UTF_8),
            new IsEqual<>("zip")
        );
        MatcherAssert.assertThat("one read of the content", storage.values.get(), new IsEqual<>(1));
        MatcherAssert.assertThat(
            "the cache's own presence check is the only other call",
            storage.exists.get(), new IsEqual<>(1)
        );
        MatcherAssert.assertThat(
            "no parent cleanup, list, save or delete on a hit",
            storage.others.get(), new IsEqual<>(0)
        );
        MatcherAssert.assertThat("upstream not asked", upstream.get(), new IsEqual<>(0));
    }

    private static void await(final Storage storage, final Key key) throws Exception {
        for (int idx = 0; idx < 400 && !storage.exists(key).join(); idx += 1) {
            TimeUnit.MILLISECONDS.sleep(25L);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"/consul/", "/"})
    void withoutStorageListingIsAskedOfTheUpstream(final String path) throws Exception {
        // A file proxy without storage has no cache to list: as in 2.2.20 the
        // listing is the upstream's, passed through and stored nowhere.
        final AtomicInteger calls = new AtomicInteger();
        final Slice proxy = new FileProxySlice(
            (line, headers, body) -> {
                calls.incrementAndGet();
                return CompletableFuture.completedFuture(
                    ResponseBuilder.ok()
                        .body(("upstream " + line.uri().getPath()).getBytes(StandardCharsets.UTF_8))
                        .build()
                );
            },
            Cache.NOP, Optional.empty(), "files_proxy", "file-proxy",
            NoopCooldownService.INSTANCE, "http://upstream.example.com/", Optional.empty()
        );
        final Response rsp = FileProxySliceStoreRulesTest.get(proxy, path, Headers.EMPTY);
        MatcherAssert.assertThat("status", rsp.status(), new IsEqual<>(RsStatus.OK));
        MatcherAssert.assertThat(
            "the upstream's listing",
            new String(rsp.body().asBytes(), StandardCharsets.UTF_8),
            new IsEqual<>("upstream " + path)
        );
        MatcherAssert.assertThat("upstream asked once", calls.get(), new IsEqual<>(1));
    }

    private static Slice proxy(
        final AtomicInteger calls, final Storage storage, final boolean fails
    ) {
        final Slice upstream = (line, headers, body) -> {
            calls.incrementAndGet();
            final CompletableFuture<Response> res;
            if (line.uri().getPath().endsWith("/")) {
                res = CompletableFuture.failedFuture(
                    new IllegalStateException("a listing must not reach the upstream")
                );
            } else if (fails) {
                res = CompletableFuture.completedFuture(ResponseBuilder.notFound().build());
            } else {
                res = CompletableFuture.completedFuture(
                    ResponseBuilder.ok().body("body".getBytes(StandardCharsets.UTF_8)).build()
                );
            }
            return res;
        };
        return new FileProxySlice(
            upstream, new FromStorageCache(storage), Optional.empty(), "files_proxy",
            "file-proxy", NoopCooldownService.INSTANCE, "http://upstream.example.com/",
            Optional.of(storage)
        );
    }

    private static Response get(final Slice slice, final String path, final Headers headers)
        throws Exception {
        return slice.response(new RequestLine(RqMethod.GET, path), headers, Content.EMPTY)
            .get(30, TimeUnit.SECONDS);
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
