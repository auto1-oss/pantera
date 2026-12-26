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
import com.auto1.pantera.npm.proxy.model.NpmAsset;
import com.auto1.pantera.npm.proxy.model.NpmPackage;
import io.reactivex.Completable;
import io.reactivex.Maybe;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import org.apache.commons.io.IOUtils;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsSame;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Test NPM Proxy works.
 *
 * @since 0.1
 */
@ExtendWith(MockitoExtension.class)
public final class NpmProxyTest {

    /**
     * Last modified date for both package and asset.
     */
    private static final String LAST_MODIFIED = "Tue, 24 Mar 2020 12:15:16 GMT";

    /**
     * Asset Content-Type.
     */
    private static final String DEF_CONTENT_TYPE = "application/octet-stream";

    /**
     * Assert content.
     */
    private static final String DEF_CONTENT = "foobar";

    /**
     * NPM Proxy instance.
     */
    private NpmProxy npm;

    /**
     * Mocked NPM Proxy storage instance.
     */
    @Mock
    private NpmProxyStorage storage;

    /**
     * Mocked NPM Proxy remote client instance.
     */
    @Mock
    private NpmRemote remote;

    @Test
    public void getsPackage() throws IOException {
        final String name = "asdas";
        final NpmPackage expected = defaultPackage(OffsetDateTime.now());
        Mockito.when(this.storage.getPackage(name)).thenReturn(Maybe.empty());
        Mockito.doReturn(Maybe.just(expected)).when(this.remote).loadPackage(name);
        Mockito.when(this.storage.save(expected)).thenReturn(Completable.complete());
        MatcherAssert.assertThat(
            this.npm.getPackage(name).blockingGet(),
            new IsSame<>(expected)
        );
        Mockito.verify(this.storage).getPackage(name);
        Mockito.verify(this.remote).loadPackage(name);
        Mockito.verify(this.storage).save(expected);
    }

    @Test
    public void getsAsset() {
        // Phase 12: cache-miss path now uses storage.saveStreamThrough(asset)
        // instead of storage.save(asset).andThen(storage.getAsset(path)) so
        // the client receives bytes as the upstream delivers them — no
        // post-save reload. Verify the stream-through path is taken.
        final String path = "asdas/-/asdas-1.0.0.tgz";
        final NpmAsset loaded = defaultAsset();
        final NpmAsset streamed = defaultAsset();
        Mockito.when(this.storage.getAsset(path)).thenReturn(Maybe.empty());
        Mockito.when(
            this.remote.loadAsset(Mockito.eq(path), Mockito.any())
        ).thenReturn(Maybe.just(loaded));
        Mockito.when(this.storage.saveStreamThrough(Mockito.any(NpmAsset.class)))
            .thenReturn(Maybe.just(streamed));
        MatcherAssert.assertThat(
            this.npm.getAsset(path).blockingGet(),
            new IsSame<>(streamed)
        );
        Mockito.verify(this.storage).getAsset(path);
        Mockito.verify(this.remote).loadAsset(Mockito.eq(path), Mockito.any());
        Mockito.verify(this.storage).saveStreamThrough(Mockito.any(NpmAsset.class));
        // Critical Phase 12 assertion: NO post-save reload.
        Mockito.verify(this.storage, Mockito.never()).save(Mockito.any(NpmAsset.class));
    }

    @Test
    public void getsPackageFromCache() throws IOException {
        final String name = "asdas";
        final NpmPackage expected = defaultPackage(OffsetDateTime.now());
        Mockito.doReturn(Maybe.just(expected)).when(this.storage).getPackage(name);
        MatcherAssert.assertThat(
            this.npm.getPackage(name).blockingGet(),
            new IsSame<>(expected)
        );
        Mockito.verify(this.storage).getPackage(name);
    }

    @Test
    public void getsAssetFromCache() {
        final String path = "asdas/-/asdas-1.0.0.tgz";
        final NpmAsset expected = defaultAsset();
        Mockito.when(this.storage.getAsset(path)).thenReturn(Maybe.just(expected));
        MatcherAssert.assertThat(
            this.npm.getAsset(path).blockingGet(),
            new IsSame<>(expected)
        );
        Mockito.verify(this.storage).getAsset(path);
    }

    @Test
    public void doesNotFindPackage() {
        final String name = "asdas";
        Mockito.when(this.storage.getPackage(name)).thenReturn(Maybe.empty());
        Mockito.when(this.remote.loadPackage(name)).thenReturn(Maybe.empty());
        MatcherAssert.assertThat(
            "Unexpected package found",
            this.npm.getPackage(name).isEmpty().blockingGet()
        );
        Mockito.verify(this.storage).getPackage(name);
        Mockito.verify(this.remote).loadPackage(name);
    }

    @Test
    public void doesNotFindAsset() {
        final String path = "asdas/-/asdas-1.0.0.tgz";
        Mockito.when(this.storage.getAsset(path)).thenReturn(Maybe.empty());
        Mockito.when(
            this.remote.loadAsset(Mockito.eq(path), Mockito.any())
        ).thenReturn(Maybe.empty());
        MatcherAssert.assertThat(
            "Unexpected asset found",
            this.npm.getAsset(path).isEmpty().blockingGet()
        );
        Mockito.verify(this.storage).getAsset(path);
    }

    @BeforeEach
    void setUp() throws IOException {
        // Use 1-hour TTL for tests (shorter than default 12h for faster testing)
        this.npm = new NpmProxy(this.storage, this.remote, java.time.Duration.ofHours(1));
        Mockito.doNothing().when(this.remote).close();
    }

    @AfterEach
    void tearDown() throws IOException {
        this.npm.close();
        Mockito.verify(this.remote).close();
    }

    private static NpmPackage defaultPackage(final OffsetDateTime refreshed) throws IOException {
        return new NpmPackage(
            "asdas",
            IOUtils.resourceToString(
                "/json/cached.json",
                StandardCharsets.UTF_8
            ),
            NpmProxyTest.LAST_MODIFIED,
            refreshed
        );
    }

    private static NpmAsset defaultAsset() {
        return new NpmAsset(
            "asdas/-/asdas-1.0.0.tgz",
            new Content.From(NpmProxyTest.DEF_CONTENT.getBytes()),
            NpmProxyTest.LAST_MODIFIED,
            NpmProxyTest.DEF_CONTENT_TYPE
        );
    }

    /**
     * Tests with metadata TTL exceeded.
     * @since 0.2
     */
    @Nested
    class MetadataTtlExceeded {
        @Test
        public void getsPackage() throws IOException {
            final String name = "asdas";
            final NpmPackage original = NpmProxyTest.defaultPackage(
                OffsetDateTime.now().minus(2, ChronoUnit.HOURS)
            );
            final NpmPackage refreshed = defaultPackage(OffsetDateTime.now());
            Mockito.doReturn(Maybe.just(original))
                .when(NpmProxyTest.this.storage).getPackage(name);
            Mockito.doReturn(Maybe.just(refreshed))
                .when(NpmProxyTest.this.remote).loadPackage(name);
            Mockito.when(
                NpmProxyTest.this.storage.save(refreshed)
            ).thenReturn(Completable.complete());
            MatcherAssert.assertThat(
                NpmProxyTest.this.npm.getPackage(name).blockingGet(),
                new IsSame<>(refreshed)
            );
            Mockito.verify(NpmProxyTest.this.storage).getPackage(name);
            Mockito.verify(NpmProxyTest.this.remote).loadPackage(name);
            Mockito.verify(NpmProxyTest.this.storage).save(refreshed);
        }

        @Test
        public void getsPackageFromCache() throws IOException {
            final String name = "asdas";
            final NpmPackage original = NpmProxyTest.defaultPackage(
                OffsetDateTime.now().minus(2, ChronoUnit.HOURS)
            );
            Mockito.doReturn(Maybe.just(original))
                .when(NpmProxyTest.this.storage).getPackage(name);
            Mockito.when(
                NpmProxyTest.this.remote.loadPackage(name)
            ).thenReturn(Maybe.empty());
            MatcherAssert.assertThat(
                NpmProxyTest.this.npm.getPackage(name).blockingGet(),
                new IsSame<>(original)
            );
            Mockito.verify(NpmProxyTest.this.storage).getPackage(name);
            Mockito.verify(NpmProxyTest.this.remote).loadPackage(name);
        }

        @Test
        public void getsMetadataOnlyRefreshesWhenStale() throws Exception {
            final String name = "asdas";
            // Original metadata is 2 hours old (exceeds 1h TTL)
            final NpmPackage.Metadata stale = new NpmPackage.Metadata(
                NpmProxyTest.LAST_MODIFIED,
                OffsetDateTime.now().minus(2, ChronoUnit.HOURS)
            );
            final NpmPackage refreshed = defaultPackage(OffsetDateTime.now());
            Mockito.doReturn(Maybe.just(stale))
                .when(NpmProxyTest.this.storage).getPackageMetadata(name);
            Mockito.doReturn(Maybe.just(refreshed))
                .when(NpmProxyTest.this.remote).loadPackage(name);
            Mockito.when(
                NpmProxyTest.this.storage.save(refreshed)
            ).thenReturn(Completable.complete());
            final NpmPackage.Metadata result =
                NpmProxyTest.this.npm.getPackageMetadataOnly(name).blockingGet();
            // Stale-while-revalidate: returns stale immediately,
            // background refresh happens asynchronously
            MatcherAssert.assertThat(
                "Should return stale metadata immediately (stale-while-revalidate)",
                result,
                new IsSame<>(stale)
            );
            Mockito.verify(NpmProxyTest.this.storage, Mockito.atLeastOnce()).getPackageMetadata(name);
            // Wait for background refresh to complete
            Thread.sleep(500);
            Mockito.verify(NpmProxyTest.this.remote).loadPackage(name);
            Mockito.verify(NpmProxyTest.this.storage).save(refreshed);
        }

        @Test
        public void getsMetadataOnlyFallsBackToStaleOnRemoteFailure() throws Exception {
            final String name = "asdas";
            // Original metadata is 2 hours old (exceeds 1h TTL)
            final NpmPackage.Metadata stale = new NpmPackage.Metadata(
                NpmProxyTest.LAST_MODIFIED,
                OffsetDateTime.now().minus(2, ChronoUnit.HOURS)
            );
            Mockito.doReturn(Maybe.just(stale))
                .when(NpmProxyTest.this.storage).getPackageMetadata(name);
            // Remote returns empty (failure/not found)
            Mockito.when(
                NpmProxyTest.this.remote.loadPackage(name)
            ).thenReturn(Maybe.empty());
            final NpmPackage.Metadata result =
                NpmProxyTest.this.npm.getPackageMetadataOnly(name).blockingGet();
            MatcherAssert.assertThat(
                "Should return stale metadata immediately (stale-while-revalidate)",
                result,
                new IsSame<>(stale)
            );
            Mockito.verify(NpmProxyTest.this.storage, Mockito.atLeastOnce()).getPackageMetadata(name);
            // Wait for background refresh attempt
            Thread.sleep(500);
            Mockito.verify(NpmProxyTest.this.remote).loadPackage(name);
        }
    }

    /**
     * Tests with fresh metadata (TTL not exceeded).
     * @since 0.2
     */
    @Nested
    class MetadataStillFresh {
        @Test
        public void getsStoredMetadataWithHashesAfterFirstFetch() throws IOException {
            final String name = "asdas";
            final NpmPackage fetched = defaultPackage(OffsetDateTime.now());
            final NpmPackage.Metadata stored = new NpmPackage.Metadata(
                NpmProxyTest.LAST_MODIFIED, OffsetDateTime.now(), "full-hash", "abbreviated-hash"
            );
            // Missing for the request, missing again when the shared fetch
            // checks before asking upstream, stored once saved.
            Mockito.when(NpmProxyTest.this.storage.getPackageMetadata(name))
                .thenReturn(Maybe.empty(), Maybe.empty(), Maybe.just(stored));
            Mockito.doReturn(Maybe.just(fetched))
                .when(NpmProxyTest.this.remote).loadPackage(name);
            Mockito.when(NpmProxyTest.this.storage.save(fetched)).thenReturn(Completable.complete());
            MatcherAssert.assertThat(
                "First fetch answers with the stored meta.meta, which carries the hashes",
                NpmProxyTest.this.npm.getPackageMetadataOnly(name).blockingGet(),
                new IsSame<>(stored)
            );
        }

        @Test
        public void getsMetadataOnlyFromCacheWithoutRemoteCall() throws IOException {
            final String name = "asdas";
            // Fresh metadata (30 minutes old, within 1h TTL)
            final NpmPackage.Metadata fresh = new NpmPackage.Metadata(
                NpmProxyTest.LAST_MODIFIED,
                OffsetDateTime.now().minus(30, ChronoUnit.MINUTES)
            );
            Mockito.doReturn(Maybe.just(fresh))
                .when(NpmProxyTest.this.storage).getPackageMetadata(name);
            final NpmPackage.Metadata result =
                NpmProxyTest.this.npm.getPackageMetadataOnly(name).blockingGet();
            MatcherAssert.assertThat(
                "Should return cached metadata without calling remote",
                result,
                new IsSame<>(fresh)
            );
            Mockito.verify(NpmProxyTest.this.storage).getPackageMetadata(name);
            // Remote should NOT be called when cache is fresh
            Mockito.verify(NpmProxyTest.this.remote, Mockito.never()).loadPackage(name);
        }
    }
}
