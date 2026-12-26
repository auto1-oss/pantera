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
package com.auto1.pantera.cooldown.api;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/**
 * Cooldown evaluation and management service.
 */
public interface CooldownService {

    /**
     * Evaluate request and either allow it or produce cooldown information.
     *
     * @param request Request details
     * @param inspector Repository-specific inspector to fetch data such as release date
     * @return Evaluation result; {@link CooldownResult#unchecked()} when the
     *  service could not check the version
     */
    CompletableFuture<CooldownResult> evaluate(CooldownRequest request, CooldownInspector inspector);

    /**
     * Whether cooldown applies to a request at all: it is switched on for
     * the repository and the artifact is not exempt. A caller that has to
     * fetch something only to evaluate (a release date from another
     * place) asks this first and saves the fetch.
     *
     * @param request Request
     * @return True when an evaluation can block; true when unknown
     */
    default boolean applies(final CooldownRequest request) {
        return true;
    }

    /**
     * The cooldown window in force for a request: a version released less
     * than this long before the request is inside it. Read from the
     * settings, never from the database, so it answers while the service
     * cannot evaluate; a list decides by it when an evaluation was not a
     * verdict (see {@code CooldownVerdicts}).
     *
     * @param request Request
     * @return Window; zero when cooldown does not apply
     * @throws UnsupportedOperationException When the service does not tell:
     *  there is no window to assume, as any would let versions through
     */
    default Duration window(final CooldownRequest request) {
        throw new UnsupportedOperationException(
            "The cooldown service does not tell its window: " + this.getClass().getName()
        );
    }

    /**
     * Evaluate request with a known release date. Skips the inspector
     * release_date fetch entirely (no network I/O). Used by the metadata
     * filter path where the release date is already in the parsed packument.
     *
     * @param request Request details
     * @param knownReleaseDate Release date from the upstream packument's inline metadata
     *                         (e.g. npm packument.time[version], pypi info.releases). Empty
     *                         => behave as "release date unknown" (allow).
     * @return Evaluation result
     */
    default CompletableFuture<CooldownResult> evaluateWithKnownDate(
        final CooldownRequest request, final Optional<Instant> knownReleaseDate
    ) {
        return CompletableFuture.completedFuture(CooldownResult.allowed());
    }

    /**
     * The verdict of the block row stored for a version, read without any
     * release-date lookup: blocked for a block in force, allowed for one an
     * administrator released or that has ended. A list asks this for a
     * version whose date lookup failed: the row decides it as it would a
     * download, and without a row the version cannot be checked.
     *
     * @param request Request
     * @return The row's verdict; empty when there is no row, or none can be
     *  read now (the future may also fail then)
     */
    default CompletableFuture<Optional<CooldownResult>> storedVerdict(
        final CooldownRequest request
    ) {
        return CompletableFuture.completedFuture(Optional.empty());
    }

    /**
     * A release-date lookup for the request, made outside the service,
     * failed: a caller looked the date up itself (a Maven proxy that fetches
     * an artifact, the date backfill of a version list) and could not get it.
     * It is counted as the service counts its own lookups: a failed read of
     * the publish-date table
     * ({@link com.auto1.pantera.publishdate.PublishDateUnavailable#database()})
     * counts against the cooldown circuit breaker like any cooldown database
     * failure; a date source that failed or timed out does not.
     *
     * @param request Request whose date could not be looked up
     * @param error Why the lookup failed
     */
    default void releaseDateFailed(final CooldownRequest request, final Throwable error) {
        // Counted by a service with a circuit breaker only.
    }

    /**
     * Manually unblock specific artifact version.
     *
     * @param repoType Repository type
     * @param repoName Repository name
     * @param artifact Artifact identifier
     * @param version Artifact version
     * @param actor Username who performed unblock
     * @return Completion future
     */
    CompletableFuture<Void> unblock(
        String repoType,
        String repoName,
        String artifact,
        String version,
        String actor
    );

    /**
     * Manually unblock all artifacts for repository.
     *
     * @param repoType Repository type
     * @param repoName Repository name
     * @param actor Username who performed unblock
     * @return Completion future
     */
    CompletableFuture<Void> unblockAll(String repoType, String repoName, String actor);

    /**
     * List currently active blocks for repository.
     *
     * @param repoType Repository type
     * @param repoName Repository name
     * @return Future with active blocks list
     */
    CompletableFuture<List<CooldownBlock>> activeBlocks(String repoType, String repoName);

    /**
     * Bring the stored blocks in line with the settings in force, after the
     * settings changed: a block of a repository or version cooldown no
     * longer applies to is released, a block whose release date is known
     * ends that date plus the window in force (and is closed when that has
     * passed), and decisions remembered under the earlier settings are
     * forgotten. Calling it when nothing changed changes nothing.
     *
     * @param actor Who changed the settings: recorded on the blocks released
     * @return What changed
     */
    default CompletableFuture<BlockAlignment> alignBlocks(final String actor) {
        return CompletableFuture.completedFuture(BlockAlignment.NONE);
    }

    /**
     * Mark a package as "all versions blocked".
     * Called when all versions of a package are blocked during metadata filtering.
     * Persists to database and updates metrics.
     *
     * @param repoType Repository type
     * @param repoName Repository name
     * @param artifact Artifact/package name
     */
    default void markAllBlocked(String repoType, String repoName, String artifact) {
        // Default no-op for NoopCooldownService
    }
}
