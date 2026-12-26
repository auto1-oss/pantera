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
package com.auto1.pantera.docker.cooldown;

import java.util.concurrent.CompletableFuture;

/**
 * Whether a Docker proxy's cache holds a manifest. While cooldown cannot
 * check a manifest, one the cache holds is served and one it does not hold
 * is refused (see {@code CooldownVerdicts}).
 *
 * @since 2.2.21
 */
@FunctionalInterface
public interface StoredManifests {

    /**
     * A cache that holds nothing (a proxy without storage).
     */
    StoredManifests NONE = (name, digest) -> CompletableFuture.completedFuture(false);

    /**
     * Whether the cache holds a manifest.
     *
     * @param name Image name as in the request path
     * @param digest Manifest digest
     * @return True when the cache holds it; never fails
     */
    CompletableFuture<Boolean> holds(String name, String digest);
}
