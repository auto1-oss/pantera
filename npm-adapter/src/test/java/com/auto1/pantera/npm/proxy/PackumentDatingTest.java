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
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.hamcrest.core.IsInstanceOf;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Test for {@link PackumentDating}.
 *
 * @since 2.2.21
 */
@Timeout(30)
final class PackumentDatingTest {

    /**
     * Package name.
     */
    private static final String NAME = "@scope/pkg";

    /**
     * Packument stored, null when none is.
     */
    private final AtomicReference<String> doc = new AtomicReference<>();

    /**
     * Refreshes asked for.
     */
    private final AtomicInteger refreshes = new AtomicInteger();

    @Test
    void refreshesOnceForConcurrentLookupsOfOnePackage() {
        final CompletableFuture<Void> upstream = new CompletableFuture<>();
        final PackumentDating dating = new PackumentDating(
            this::stored,
            (name, whole) -> {
                this.refreshes.incrementAndGet();
                return upstream.thenApply(
                    done -> {
                        this.doc.set(
                            "{\"name\":\"@scope/pkg\",\"versions\":{\"1.0.0\":{},\"1.0.1\":{},"
                                + "\"1.0.2\":{}},\"time\":{\"1.0.0\":\"2020-01-01T00:00:00.000Z\","
                                + "\"1.0.1\":\"2026-12-20T00:00:00.000Z\"}}"
                        );
                        return true;
                    }
                );
            },
            Runnable::run
        );
        final List<CompletableFuture<ListedVersions>> lookups = List.of(
            dating.listing(PackumentDatingTest.NAME, "1.0.0"),
            dating.listing(PackumentDatingTest.NAME, "1.0.1"),
            dating.listing(PackumentDatingTest.NAME, "1.0.2")
        );
        upstream.complete(null);
        MatcherAssert.assertThat(
            "one refresh for the three lookups", this.refreshes.get(), new IsEqual<>(1)
        );
        MatcherAssert.assertThat(
            "each version listed",
            lookups.get(0).join().lists("1.0.0") && lookups.get(1).join().lists("1.0.1")
                && lookups.get(2).join().lists("1.0.2"),
            new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "dated from time",
            lookups.get(1).join().released("1.0.1"),
            new IsEqual<>(Optional.of(Instant.parse("2026-12-20T00:00:00.000Z")))
        );
        MatcherAssert.assertThat(
            "listed without a date", lookups.get(2).join().released("1.0.2"),
            new IsEqual<>(Optional.empty())
        );
    }

    @Test
    void readsTheStoredPackumentWithoutRefreshingWhenItListsTheVersion() {
        this.doc.set(
            "{\"name\":\"@scope/pkg\",\"versions\":{\"1.0.0\":{\"dist\":{}}},"
                + "\"time\":{\"created\":\"2019-01-01T00:00:00.000Z\","
                + "\"1.0.0\":\"2020-01-01T00:00:00.000Z\"}}"
        );
        final ListedVersions listed = this.dating().listing(PackumentDatingTest.NAME, "1.0.0")
            .join();
        MatcherAssert.assertThat("no refresh", this.refreshes.get(), new IsEqual<>(0));
        MatcherAssert.assertThat(
            "dated", listed.released("1.0.0"),
            new IsEqual<>(Optional.of(Instant.parse("2020-01-01T00:00:00.000Z")))
        );
    }

    @Test
    void refreshesAStoredPackumentThatDoesNotListTheVersion() {
        this.doc.set("{\"name\":\"@scope/pkg\",\"versions\":{\"1.0.0\":{}},\"time\":{}}");
        final ListedVersions listed = this.dating().listing(PackumentDatingTest.NAME, "2.0.0")
            .join();
        MatcherAssert.assertThat("refreshed once", this.refreshes.get(), new IsEqual<>(1));
        MatcherAssert.assertThat("still not listed", listed.lists("2.0.0"), new IsEqual<>(false));
    }

    @Test
    void doesNotListAVersionOnlyTimeNames() {
        this.doc.set(
            "{\"name\":\"@scope/pkg\",\"versions\":{},"
                + "\"time\":{\"3.0.0\":\"2026-12-20T00:00:00.000Z\",\"unpublished\":{\"time\":\"x\"}}}"
        );
        final ListedVersions listed = this.dating().listing(PackumentDatingTest.NAME, "3.0.0")
            .join();
        MatcherAssert.assertThat("not listed", listed.lists("3.0.0"), new IsEqual<>(false));
        MatcherAssert.assertThat(
            "no date", listed.released("3.0.0"), new IsEqual<>(Optional.empty())
        );
    }

    @Test
    void listsNothingWhenNoPackumentIsStoredOrUpstream() {
        MatcherAssert.assertThat(
            this.dating().listing(PackumentDatingTest.NAME, "1.0.0").join().lists("1.0.0"),
            new IsEqual<>(false)
        );
    }

    @Test
    void fetchesThePackumentWholeWhenTheStoredOneCannotBeRead() {
        this.doc.set("{\"name\": \"@scope/p");
        final List<Boolean> asked = new java.util.ArrayList<>();
        final PackumentDating dating = new PackumentDating(
            this::stored,
            (name, whole) -> {
                asked.add(whole);
                this.doc.set(
                    "{\"name\":\"@scope/pkg\",\"versions\":{\"1.0.0\":{}},"
                        + "\"time\":{\"1.0.0\":\"2020-01-01T00:00:00.000Z\"}}"
                );
                return CompletableFuture.completedFuture(true);
            },
            Runnable::run
        );
        final ListedVersions listed = dating.listing(PackumentDatingTest.NAME, "1.0.0").join();
        MatcherAssert.assertThat(
            "one refresh, whole", asked, new IsEqual<>(List.of(true))
        );
        MatcherAssert.assertThat(
            "dated from the packument fetched again", listed.released("1.0.0"),
            new IsEqual<>(Optional.of(Instant.parse("2020-01-01T00:00:00.000Z")))
        );
    }

    @Test
    void listsNothingWhenTheUpstreamDoesNotHaveThePackage() {
        this.doc.set("{\"name\":\"@scope/pkg\",\"versions\":{\"1.0.0\":{}},\"time\":{}}");
        final PackumentDating dating = new PackumentDating(
            this::stored,
            (name, whole) -> {
                this.refreshes.incrementAndGet();
                return CompletableFuture.completedFuture(false);
            },
            Runnable::run
        );
        final ListedVersions listed = dating.listing(PackumentDatingTest.NAME, "1.0.0")
            .join();
        MatcherAssert.assertThat("listed by the stored one", listed.lists("1.0.0"), new IsEqual<>(true));
        MatcherAssert.assertThat(
            "gone upstream: nothing listed",
            dating.listing(PackumentDatingTest.NAME, "2.0.0").join().lists("1.0.0"),
            new IsEqual<>(false)
        );
    }

    @Test
    void failsWhenTheUpstreamCannotBeAsked() {
        final PackumentDating dating = new PackumentDating(
            this::stored,
            (name, whole) -> CompletableFuture.failedFuture(
                new IllegalStateException("upstream 503")
            ),
            Runnable::run
        );
        final CompletionException err = Assertions.assertThrows(
            CompletionException.class,
            () -> dating.listing(PackumentDatingTest.NAME, "1.0.0").join()
        );
        MatcherAssert.assertThat(
            err.getCause(), new IsInstanceOf(IllegalStateException.class)
        );
    }

    /**
     * Dating whose refresh changes nothing.
     *
     * @return Dating
     */
    private PackumentDating dating() {
        return new PackumentDating(
            this::stored,
            (name, whole) -> {
                this.refreshes.incrementAndGet();
                return CompletableFuture.completedFuture(true);
            },
            Runnable::run
        );
    }

    /**
     * Stored packument.
     *
     * @param name Package name
     * @return Document, empty when none is stored
     */
    private CompletableFuture<Optional<Content>> stored(final String name) {
        return CompletableFuture.completedFuture(
            Optional.ofNullable(this.doc.get()).map(
                json -> new Content.From(json.getBytes(StandardCharsets.UTF_8))
            )
        );
    }
}
