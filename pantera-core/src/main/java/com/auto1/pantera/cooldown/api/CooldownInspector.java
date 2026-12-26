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
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;

/**
 * Provides repository specific data required to evaluate cooldown decisions.
 */
public interface CooldownInspector {

    /**
     * Resolve release timestamp for artifact version if available.
     *
     * @param artifact Artifact identifier
     * @param version Artifact version
     * @return Future with optional release timestamp
     */
    CompletableFuture<Optional<Instant>> releaseDate(String artifact, String version);

    /**
     * How long cooldown may remember the version as allowed when
     * {@link #releaseDate} has no date for it and no other source has one,
     * if that "no date" is not final: the inspector learns the date later
     * (a Docker proxy reads the date of a tag when the tag is fetched
     * through it, not when it is listed). After that time the version is
     * evaluated again. Empty when "no date" is final, the version has no
     * release date: it is remembered like any allowed version.
     *
     * @param artifact Artifact identifier
     * @param version Artifact version
     * @return Longest time to remember the allowed verdict; empty for the
     *  usual time
     */
    default Optional<Duration> undatedFor(final String artifact, final String version) {
        return Optional.empty();
    }

    /**
     * Resolve dependencies for the artifact version.
     *
     * @param artifact Artifact identifier
     * @param version Artifact version
     * @return Future with dependencies
     */
    CompletableFuture<List<CooldownDependency>> dependencies(String artifact, String version);

    /**
     * Batch resolve release timestamps for dependency coordinates.
     * Default implementation parallelizes single-item {@link #releaseDate(String, String)} calls.
     * Implementations may override for efficiency.
     *
     * @param deps Dependency coordinates
     * @return Future with a map of dependency -> optional release timestamp
     */
    default CompletableFuture<Map<CooldownDependency, Optional<Instant>>> releaseDatesBatch(
        final Collection<CooldownDependency> deps
    ) {
        if (deps == null || deps.isEmpty()) {
            return CompletableFuture.completedFuture(java.util.Collections.emptyMap());
        }
        final List<CompletableFuture<Map.Entry<CooldownDependency, Optional<Instant>>>> futures =
            deps.stream()
                .map(dep -> this.releaseDate(dep.artifact(), dep.version())
                    .thenApply(ts -> Map.entry(dep, ts)))
                .collect(Collectors.toList());
        return CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]))
            .thenApply(v -> futures.stream()
                .map(CompletableFuture::join)
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue)));
    }
}
