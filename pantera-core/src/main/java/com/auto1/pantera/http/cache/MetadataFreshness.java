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
package com.auto1.pantera.http.cache;

import java.nio.file.FileSystems;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.PatternSyntaxException;

/**
 * Which paths of a file-proxy repository are metadata and how old a stored
 * copy of one may get before it is fetched again in the background.
 *
 * <p>A path is metadata when it matches one of the globs
 * ({@link java.nio.file.FileSystem#getPathMatcher} syntax, relative to the
 * repository root, no leading slash). A glob that starts with {@code **}{@code /}
 * also matches at the root, so {@code **}{@code /index.json} matches
 * {@code index.json} as well as {@code a/b/index.json}.</p>
 *
 * @param globs Path globs, never blank
 * @param maxAge Age after which a stored copy is stale, positive
 * @since 2.2.21
 */
public record MetadataFreshness(List<String> globs, Duration maxAge) {

    /**
     * Default glob.
     */
    public static final String DEFAULT_GLOB = "**/index.json";

    /**
     * Default period.
     */
    public static final Duration DEFAULT_MAX_AGE = Duration.ofHours(2);

    /**
     * Compiled globs: the set of globs an installation uses is small and
     * fixed by its configuration.
     */
    private static final Map<String, PathMatcher> MATCHERS = new ConcurrentHashMap<>();

    /**
     * Validating constructor.
     *
     * @param globs Path globs
     * @param maxAge Period
     * @throws IllegalArgumentException For a blank or invalid glob, or a
     *  period that is not positive
     */
    public MetadataFreshness {
        if (globs == null || maxAge == null) {
            throw new IllegalArgumentException("Metadata globs and period are required");
        }
        globs = List.copyOf(globs); // NOPMD UnusedAssignment - the record keeps an immutable copy
        for (final String glob : globs) {
            MetadataFreshness.matcher(glob);
        }
        if (maxAge.isZero() || maxAge.isNegative()) {
            throw new IllegalArgumentException(
                "Metadata period must be positive, got " + maxAge
            );
        }
    }

    /**
     * The global defaults: {@code **}{@code /index.json}, two hours.
     *
     * @return Defaults
     */
    public static MetadataFreshness defaults() {
        return new MetadataFreshness(
            List.of(MetadataFreshness.DEFAULT_GLOB), MetadataFreshness.DEFAULT_MAX_AGE
        );
    }

    /**
     * Parse an ISO-8601 period such as {@code PT2H}.
     *
     * @param raw Text
     * @return Period
     * @throws IllegalArgumentException When the text is not an ISO-8601 duration
     */
    public static Duration parsePeriod(final String raw) {
        if (raw == null) {
            throw new IllegalArgumentException("Metadata period is required");
        }
        try {
            return Duration.parse(raw.trim());
        } catch (final DateTimeException ex) {
            throw new IllegalArgumentException(
                String.format("'%s' is not an ISO-8601 duration such as PT2H", raw), ex
            );
        }
    }

    /**
     * Whether a path is metadata.
     *
     * @param path Path relative to the repository root, a leading slash is ignored
     * @return True when it matches one of the globs
     */
    public boolean isMetadata(final String path) {
        String rel = path;
        while (rel.startsWith("/")) {
            rel = rel.substring(1);
        }
        final Path target;
        try {
            target = Path.of(rel);
        } catch (final InvalidPathException ex) {
            return false;
        }
        boolean res = false;
        for (final String glob : this.globs) {
            if (MetadataFreshness.matcher(glob).matches(target)
                || glob.startsWith("**/")
                && MetadataFreshness.matcher(glob.substring(3)).matches(target)) {
                res = true;
                break;
            }
        }
        return res;
    }

    /**
     * Whether a stored copy is older than the period.
     *
     * @param storedAt When the copy was stored, empty when unknown
     * @param now Current time
     * @return True when older than the period, or when its time is unknown
     */
    public boolean stale(final Optional<Instant> storedAt, final Instant now) {
        return storedAt.map(at -> Duration.between(at, now).compareTo(this.maxAge) > 0).orElse(true);
    }

    /**
     * Compile a glob.
     *
     * @param glob Glob
     * @return Matcher
     */
    private static PathMatcher matcher(final String glob) {
        if (glob == null || glob.isBlank()) {
            throw new IllegalArgumentException("A metadata glob must not be blank");
        }
        final PathMatcher cached = MetadataFreshness.MATCHERS.get(glob);
        if (cached != null) {
            return cached;
        }
        try {
            final PathMatcher created = FileSystems.getDefault().getPathMatcher("glob:" + glob);
            MetadataFreshness.MATCHERS.putIfAbsent(glob, created);
            return created;
        } catch (final PatternSyntaxException ex) {
            throw new IllegalArgumentException(
                String.format("'%s' is not a valid glob: %s", glob, ex.getDescription()), ex
            );
        }
    }
}
