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

import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * {@link ShasumPins} held in memory, for tests and for a server without a
 * database: a restart forgets them.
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
        final String sum = ShasumPins.sum(shasum);
        final String held = this.pins.putIfAbsent(
            InMemoryShasumPins.key(scope, provider, version, platform), sum
        );
        final Optional<String> res;
        if (held == null || held.equals(sum)) {
            res = Optional.empty();
        } else {
            res = Optional.of(held);
        }
        return res;
    }

    @Override
    public Optional<String> pinned(
        final String scope, final String provider, final String version, final String platform
    ) {
        return Optional.ofNullable(
            this.pins.get(InMemoryShasumPins.key(scope, provider, version, platform))
        );
    }

    /**
     * Key of a pin.
     *
     * @param scope Scope
     * @param provider Provider
     * @param version Version
     * @param platform Platform
     * @return Key; scope, provider and platform in lower case
     */
    private static String key(
        final String scope, final String provider, final String version, final String platform
    ) {
        return String.join(
            "\u0000", scope.toLowerCase(Locale.ROOT), provider.toLowerCase(Locale.ROOT), version,
            platform.toLowerCase(Locale.ROOT)
        );
    }
}
