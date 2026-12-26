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
package com.auto1.pantera.terraform;

import com.auto1.pantera.asto.Key;
import com.auto1.pantera.asto.ListResult;
import com.auto1.pantera.asto.Storage;
import java.util.Collection;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;

/**
 * The storage of a {@code terraform-proxy} as a listing of {@code /releases/}
 * shows it, in plain text or on the browse page: without the sums the cache
 * writer keeps beside a stored file ({@code <file>.sha256}), which are not
 * files of a release and answer 404 when fetched. Only {@code list} differs;
 * reads and writes reach the storage as they are.
 *
 * @since 2.2.21
 */
public final class ReleasesListingStorage extends Storage.Wrap {

    /**
     * Ctor.
     *
     * @param origin Storage of the repository
     */
    public ReleasesListingStorage(final Storage origin) {
        super(origin);
    }

    @Override
    public CompletableFuture<Collection<Key>> list(final Key prefix) {
        return super.list(prefix).thenApply(
            keys -> keys.stream()
                .filter(ReleasesListingStorage::listed)
                .collect(Collectors.toList())
        );
    }

    @Override
    public CompletableFuture<ListResult> list(final Key prefix, final String delimiter) {
        return super.list(prefix, delimiter).thenApply(
            res -> new ListResult.Simple(
                res.files().stream()
                    .filter(ReleasesListingStorage::listed)
                    .collect(Collectors.toList()),
                res.directories()
            )
        );
    }

    /**
     * Whether a key is listed.
     *
     * @param key Key
     * @return False for a sum the cache writer keeps
     */
    private static boolean listed(final Key key) {
        return !key.string().toLowerCase(Locale.ROOT).endsWith(".sha256");
    }
}
