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
package com.auto1.pantera.composer.http.proxy;

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.asto.Key;
import com.auto1.pantera.asto.Meta;
import com.auto1.pantera.asto.Storage;
import com.auto1.pantera.asto.cache.CacheControl;
import com.auto1.pantera.asto.cache.Remote;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Check if saved item is expired by comparing time value.
 */
final class CacheTimeControl implements CacheControl {
    /**
     * Name to file which contains info about cached items (e.g. when an item was saved).
     */
    static final Key CACHE_FILE = new Key.From("cache-info.json");

    /**
     * Lifetime of a stored package list: 10 minutes. A stale list is still
     * served; the request that finds it stale refreshes it in the
     * background with a conditional request, so a new version is seen within
     * minutes and an unchanged list costs a {@code 304}.
     */
    static final Duration LIFETIME = Duration.ofMinutes(10);

    /**
     * Time during which the file is valid.
     */
    private final Duration expiration;

    /**
     * Storage.
     */
    private final Storage storage;

    /**
     * Ctor with the lifetime of a package list.
     * @param storage Storage
     */
    CacheTimeControl(final Storage storage) {
        this(storage, CacheTimeControl.LIFETIME);
    }

    /**
     * Ctor.
     * @param storage Storage
     * @param expiration Time after which cached items are not valid
     */
    CacheTimeControl(final Storage storage, final Duration expiration) {
        this.storage = storage;
        this.expiration = expiration;
    }

    @Override
    public CompletionStage<Boolean> validate(final Key item, final Remote content) {
        // Use file metadata (last modified time) instead of separate cache-info.json
        // This avoids lock contention and is more reliable
        return this.storage.exists(item)
            .thenCompose(
                exists -> {
                    final CompletionStage<Boolean> res;
                    if (exists) {
                        res = this.storage.metadata(item)
                            .thenApply(
                                // A storage that reports no updated-at gives no
                                // evidence of freshness: treat the entry as
                                // stale (refresh) rather than fresh forever.
                                metadata -> metadata.read(Meta.OP_UPDATED_AT)
                                    .map(
                                        updated -> Duration.between(updated, Instant.now())
                                            .compareTo(this.expiration) < 0
                                    )
                                    .orElse(false)
                            );
                    } else {
                        res = CompletableFuture.completedFuture(false);
                    }
                    return res;
                }
            );
    }

    /**
     * Validate time by comparing difference with time of expiration.
     * @param time Time of uploading
     * @return True is valid as not expired yet, false otherwise.
     */
    private boolean notExpired(final String time) {
        return !Duration.between(
            Instant.now().atZone(ZoneOffset.UTC),
            ZonedDateTime.parse(time)
        ).plus(this.expiration)
        .isNegative();
    }
}
