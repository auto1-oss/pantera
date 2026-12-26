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

import com.auto1.pantera.http.Headers;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

/**
 * What a proxy knows about the version lists it stores, to refresh them with
 * conditional requests: the upstream's validators ({@code ETag},
 * {@code Last-Modified}) of each stored list, and when the upstream last
 * answered that a list did not change ({@code 304}).
 *
 * <p>A list's age is the time it was stored. A {@code 304} does not store
 * anything, so it is remembered here: a list the upstream confirmed within
 * the lifetime is as fresh as one stored within it. The record is kept per
 * node and in memory only; after a restart the first refresh of a list is
 * unconditional, as it always was.</p>
 *
 * @since 2.2.21
 */
public final class ListRevalidation {

    /**
     * Lists remembered at most.
     */
    private static final long MAX_LISTS = 10_000L;

    /**
     * How long a list is remembered after it was stored or confirmed.
     */
    private static final Duration KEEP = Duration.ofHours(24);

    /**
     * Remembered lists by key.
     */
    private final Cache<String, Known> lists;

    /**
     * Clock.
     */
    private final Clock clock;

    /**
     * Ctor.
     */
    public ListRevalidation() {
        this(Clock.systemUTC());
    }

    /**
     * Ctor.
     *
     * @param clock Clock
     */
    public ListRevalidation(final Clock clock) {
        this.clock = clock;
        this.lists = Caffeine.newBuilder()
            .maximumSize(ListRevalidation.MAX_LISTS)
            .expireAfterWrite(ListRevalidation.KEEP)
            .build();
    }

    /**
     * A list was fetched and stored: remember the validators the upstream
     * sent with it. The time it was stored decides its age from now on.
     *
     * @param key List key
     * @param upstream Headers of the upstream answer that was stored
     */
    public void stored(final String key, final Headers upstream) {
        this.lists.put(
            key,
            new Known(
                ConditionalRequest.extractEtag(upstream),
                ConditionalRequest.extractLastModified(upstream),
                Optional.empty()
            )
        );
    }

    /**
     * The upstream answered that the stored list did not change.
     *
     * @param key List key
     */
    public void notModified(final String key) {
        final Instant now = this.clock.instant();
        this.lists.asMap().computeIfPresent(
            key, (name, known) -> new Known(known.etag(), known.modified(), Optional.of(now))
        );
    }

    /**
     * Conditional headers for a refresh of the stored list.
     *
     * @param key List key
     * @return {@code If-None-Match} and {@code If-Modified-Since} when known,
     *  otherwise no headers
     */
    public Headers conditional(final String key) {
        final Known known = this.lists.getIfPresent(key);
        final Headers res;
        if (known == null) {
            res = Headers.EMPTY;
        } else {
            res = ConditionalRequest.conditionalHeaders(known.etag(), known.modified());
        }
        return res;
    }

    /**
     * Whether the upstream confirmed the stored list within the lifetime.
     *
     * @param key List key
     * @param lifetime Lifetime of a list
     * @return True when a {@code 304} for it came within the lifetime
     */
    public boolean confirmedWithin(final String key, final Duration lifetime) {
        final Known known = this.lists.getIfPresent(key);
        return known != null && known.confirmed()
            .map(at -> Duration.between(at, this.clock.instant()).compareTo(lifetime) < 0)
            .orElse(false);
    }

    /**
     * What is known about one stored list.
     *
     * @param etag Upstream {@code ETag}
     * @param modified Upstream {@code Last-Modified}
     * @param confirmed When the upstream last answered {@code 304}
     */
    private record Known(
        Optional<String> etag, Optional<String> modified, Optional<Instant> confirmed
    ) {
    }
}
