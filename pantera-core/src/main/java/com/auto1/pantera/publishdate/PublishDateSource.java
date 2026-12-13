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
package com.auto1.pantera.publishdate;

import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/**
 * One implementation per ecosystem. Each source knows how to query its
 * canonical registry (Maven Central Solr, npm registry, PyPI JSON, etc.)
 * for the immutable publish date of a given (name, version).
 *
 * <p>Implementations MUST:
 * <ul>
 *   <li>Be safe for concurrent use</li>
 *   <li>Apply a per-call timeout (≤ 5s recommended)</li>
 *   <li>Return {@code Optional.empty()} only when the registry answered
 *       definitively that it has no date: the version is not there
 *       ({@code 404}, {@code 410}) or its answer carries no date</li>
 *   <li>Complete the future exceptionally on every other failure: network
 *       error, timeout, {@code 429}, any other {@code 4xx}, {@code 5xx}.
 *       Cooldown cannot check a version whose lookup failed, and allows one
 *       that has no date, so a failure read as "no date" lets a version
 *       through unchecked</li>
 * </ul>
 */
public interface PublishDateSource {

    /** The {@code repo_type} this source serves (e.g. "maven", "npm"). */
    String repoType();

    /** Free-form id stored in {@code artifact_publish_dates.source}. */
    String sourceId();

    /**
     * Look up canonical publish date for {@code (name, version)}.
     * @param name Artifact name (per Pantera's repo-type-specific naming convention)
     * @param version Artifact version
     * @return future of {@code Optional.of(instant)} if registry has it,
     *         {@code Optional.empty()} if registry confirms absence,
     *         exceptionally completed when the lookup failed.
     */
    CompletableFuture<Optional<Instant>> fetch(String name, String version);
}
