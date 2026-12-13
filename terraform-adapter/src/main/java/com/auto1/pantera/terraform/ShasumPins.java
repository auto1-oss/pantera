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

import java.util.Optional;

/**
 * Pins of the SHA-256 sum of a provider package, set when the package is
 * first seen. A later sum that differs is reported, never stored.
 *
 * @since 2.2.21
 */
public interface ShasumPins {

    /**
     * Pin a sum unless one is pinned already.
     *
     * @param scope Key scope of the namespace
     * @param provider Provider, {@code <namespace>/<type>}
     * @param version Provider version
     * @param platform Platform, {@code <os>_<arch>}
     * @param shasum Sum seen now
     * @return The pinned sum when it differs from {@code shasum}; empty when
     *  {@code shasum} was newly pinned or equals the pin
     */
    Optional<String> pinIfAbsent(
        String scope, String provider, String version, String platform, String shasum
    );
}
