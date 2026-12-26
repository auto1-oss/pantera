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
import com.auto1.pantera.http.context.ContextualExecutor;
import com.auto1.pantera.http.log.EcsLogger;
import com.auto1.pantera.http.resilience.SingleFlight;
import com.auto1.pantera.npm.cooldown.NpmMetadataParser;
import com.auto1.pantera.npm.misc.PackumentSkeleton;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ForkJoinPool;
import java.util.function.Function;

/**
 * The versions of a package and their release dates, read from its
 * packument, for judging the download of a tarball that is not cached
 * before anything is fetched.
 *
 * <p>The stored packument is read first. It is refreshed from the upstream
 * only when none is stored or the stored one does not list the version (a
 * version published since it was stored), and read again; when the stored
 * one cannot be read, it is fetched again whole (a conditional request would
 * be answered {@code 304} and leave it as it is). Concurrent lookups of one
 * package share one read and one refresh, so a cold {@code npm ci} asks the
 * upstream for each packument at most once at a time. A package the
 * upstream does not have lists no version. A refresh that fails, or a
 * packument that cannot be read after it, fails the lookup: the version
 * cannot be dated.</p>
 *
 * @since 2.2.21
 */
final class PackumentDating {

    /**
     * Time after which a read or refresh that never finished is dropped, so
     * the next lookup starts its own (the upstream client has its own,
     * shorter timeouts).
     */
    private static final Duration IN_FLIGHT = Duration.ofMinutes(5);

    /**
     * Packages read or refreshed at the same time, at most.
     */
    private static final int MAX_IN_FLIGHT = 10_000;

    /**
     * Stored packument of a package: the document to read the versions
     * from, empty when none is stored.
     */
    private final Function<String, CompletableFuture<Optional<Content>>> stored;

    /**
     * Refresh of a package's stored packument from the upstream.
     */
    private final Refresh refresh;

    /**
     * Reads of stored packuments in flight, by package.
     */
    private final SingleFlight<String, ListedVersions> reads;

    /**
     * Conditional refreshes in flight, by package.
     */
    private final SingleFlight<String, ListedVersions> refreshes;

    /**
     * Whole fetches in flight (the stored packument cannot be read), by
     * package.
     */
    private final SingleFlight<String, ListedVersions> fetches;

    /**
     * Ctor.
     *
     * @param stored Stored packument of a package, empty when none is stored
     * @param refresh Refresh of a package's stored packument from the upstream
     */
    PackumentDating(
        final Function<String, CompletableFuture<Optional<Content>>> stored,
        final Refresh refresh
    ) {
        this(stored, refresh, ContextualExecutor.contextualize(ForkJoinPool.commonPool()));
    }

    /**
     * Ctor.
     *
     * @param stored Stored packument of a package, empty when none is stored
     * @param refresh Refresh of a package's stored packument from the upstream
     * @param executor Executor the waiting lookups complete on
     */
    PackumentDating(
        final Function<String, CompletableFuture<Optional<Content>>> stored,
        final Refresh refresh,
        final Executor executor
    ) {
        this.stored = stored;
        this.refresh = refresh;
        this.reads = new SingleFlight<>(
            PackumentDating.IN_FLIGHT, PackumentDating.MAX_IN_FLIGHT, executor
        );
        this.refreshes = new SingleFlight<>(
            PackumentDating.IN_FLIGHT, PackumentDating.MAX_IN_FLIGHT, executor
        );
        this.fetches = new SingleFlight<>(
            PackumentDating.IN_FLIGHT, PackumentDating.MAX_IN_FLIGHT, executor
        );
    }

    /**
     * The versions of a package, from a packument that lists the version
     * when the upstream has one that does.
     *
     * @param name Package name
     * @param version Version to be judged
     * @return Versions and release dates; the version is not listed when
     *  neither the stored nor the upstream packument lists it, or the
     *  upstream does not have the package. Fails when the upstream cannot be
     *  asked, or the packument cannot be read after it was.
     */
    CompletableFuture<ListedVersions> listing(final String name, final String version) {
        return this.reads.load(name, () -> this.storedListing(name)).handle(
            (listed, err) -> {
                final CompletableFuture<ListedVersions> res;
                if (err != null) {
                    res = this.fetches.load(name, () -> this.refreshed(name, true));
                } else if (listed.lists(version)) {
                    res = CompletableFuture.completedFuture(listed);
                } else {
                    res = this.refreshes.load(name, () -> this.refreshed(name, false));
                }
                return res;
            }
        ).thenCompose(Function.identity());
    }

    /**
     * Read the stored packument, logging a read that failed.
     *
     * @param name Package name
     * @return Its versions; none when it is not stored
     */
    private CompletableFuture<ListedVersions> storedListing(final String name) {
        return this.read(name).whenComplete(
            (listed, err) -> {
                if (err != null) {
                    EcsLogger.warn("com.auto1.pantera.npm.proxy")
                        .message(
                            "Stored packument cannot be read to date a tarball; fetching it again"
                        )
                        .eventCategory("file")
                        .eventAction("packument_read")
                        .eventOutcome("failure")
                        .field("package.name", name)
                        .error(err)
                        .field("log.source", "application")
                        .log();
                }
            }
        );
    }

    /**
     * Refresh the packument from the upstream, then read it.
     *
     * @param name Package name
     * @param whole Whether to fetch it whole, ignoring the stored one
     * @return Its versions; none when the upstream does not have the package
     */
    private CompletableFuture<ListedVersions> refreshed(final String name, final boolean whole) {
        return this.refresh.refresh(name, whole).thenCompose(
            present -> {
                final CompletableFuture<ListedVersions> res;
                if (present) {
                    res = this.read(name);
                } else {
                    res = CompletableFuture.completedFuture(new ListedVersions());
                }
                return res;
            }
        );
    }

    /**
     * Read the stored packument.
     *
     * @param name Package name
     * @return Its versions; none when it is not stored
     */
    private CompletableFuture<ListedVersions> read(final String name) {
        return this.stored.apply(name).thenCompose(
            doc -> doc.map(
                body -> new PackumentSkeleton(body).bytes().thenApply(PackumentDating::listed)
            ).orElseGet(() -> CompletableFuture.completedFuture(new ListedVersions()))
        );
    }

    /**
     * Versions and release dates of a packument skeleton, read as the
     * cooldown filter of the packument reads them.
     *
     * @param skeleton Skeleton JSON
     * @return Versions
     */
    private static ListedVersions listed(final byte[] skeleton) {
        final NpmMetadataParser parser = new NpmMetadataParser();
        final JsonNode doc = parser.parse(skeleton);
        return new ListedVersions(parser.extractVersions(doc), parser.releaseDates(doc));
    }

    /**
     * Refresh of a package's stored packument from the upstream.
     *
     * @since 2.2.21
     */
    @FunctionalInterface
    interface Refresh {

        /**
         * Refresh the stored packument of a package from the upstream.
         *
         * @param name Package name
         * @param whole Whether to fetch the packument whole: the stored one
         *  cannot be read, so it must not be revalidated
         *  ({@code If-None-Match}) but replaced
         * @return True when the stored packument is now the upstream's,
         *  false when the upstream does not have the package; fails when the
         *  upstream cannot be asked
         */
        CompletableFuture<Boolean> refresh(String name, boolean whole);
    }
}
