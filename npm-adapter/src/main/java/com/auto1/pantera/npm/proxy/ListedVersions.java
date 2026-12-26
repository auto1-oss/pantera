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

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The versions a package's packument lists ({@code versions}), each with the
 * release date its {@code time} gives, when it gives one. These are the dates
 * the cooldown filter of the packument judges the versions by
 * ({@code NpmMetadataParser#releaseDates}), so a download judged by them gets
 * the verdict the packument gets.
 *
 * @since 2.2.21
 */
public final class ListedVersions {

    /**
     * Versions listed.
     */
    private final Set<String> versions;

    /**
     * Release date of each version that has one.
     */
    private final Map<String, Instant> released;

    /**
     * No version: no packument is stored, or the upstream has none.
     */
    public ListedVersions() {
        this(List.of(), Map.of());
    }

    /**
     * Ctor.
     *
     * @param versions Versions listed
     * @param released Release dates by version; a date of a version that is
     *  not listed is never read
     */
    public ListedVersions(
        final Collection<String> versions, final Map<String, Instant> released
    ) {
        this.versions = Set.copyOf(versions);
        this.released = Map.copyOf(released);
    }

    /**
     * Whether the packument lists a version.
     *
     * @param version Version
     * @return True when it is in {@code versions}
     */
    public boolean lists(final String version) {
        return this.versions.contains(version);
    }

    /**
     * Release date of a version.
     *
     * @param version Version
     * @return Its date; empty when it is not listed or listed without one
     */
    public Optional<Instant> released(final String version) {
        final Optional<Instant> res;
        if (this.lists(version)) {
            res = Optional.ofNullable(this.released.get(version));
        } else {
            res = Optional.empty();
        }
        return res;
    }
}
