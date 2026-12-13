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

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * {@link ShasumPins} held in memory, for tests and for a server without a
 * database.
 *
 * @since 2.2.21
 */
public final class InMemoryShasumPins implements ShasumPins {

    /**
     * Pinned sums by key.
     */
    private final Map<String, String> pins = new ConcurrentHashMap<>();

    @Override
    public Optional<String> pinIfAbsent(
        final String scope, final String provider, final String version,
        final String platform, final String shasum
    ) {
        final String held = this.pins.putIfAbsent(
            String.join("\u0000", scope, provider, version, platform), shasum
        );
        final Optional<String> res;
        if (held == null || held.equals(shasum)) {
            res = Optional.empty();
        } else {
            res = Optional.of(held);
        }
        return res;
    }
}
