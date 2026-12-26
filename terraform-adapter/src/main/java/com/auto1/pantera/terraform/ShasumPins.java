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
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Pins of the SHA-256 sum of a provider package, set when the package is
 * first seen. A later sum that differs is reported, never stored. A pin is
 * keyed by scope, provider, version and platform; scope, provider and
 * platform are compared in lower case, and so are the sums.
 *
 * @since 2.2.21
 */
public interface ShasumPins {

    /**
     * A SHA-256 sum: 64 hex digits.
     */
    Pattern SHA256 = Pattern.compile("[0-9A-Fa-f]{64}");

    /**
     * Pin a sum unless one is pinned already.
     *
     * @param scope Key scope of the namespace
     * @param provider Provider, {@code <namespace>/<type>}
     * @param version Provider version
     * @param platform Platform, {@code <os>_<arch>}
     * @param shasum Sum seen now
     * @return The pinned sum, in lower case, when it differs from
     *  {@code shasum}; empty when {@code shasum} was newly pinned or equals
     *  the pin
     * @throws IllegalArgumentException When {@code shasum} is not 64 hex
     *  digits
     */
    Optional<String> pinIfAbsent(
        String scope, String provider, String version, String platform, String shasum
    );

    /**
     * The pinned sum, read without pinning: what a Troubleshoot replay asks,
     * since it must leave the pins as it found them.
     *
     * @param scope Key scope of the namespace
     * @param provider Provider, {@code <namespace>/<type>}
     * @param version Provider version
     * @param platform Platform, {@code <os>_<arch>}
     * @return The pin, in lower case; empty when none
     */
    Optional<String> pinned(String scope, String provider, String version, String platform);

    /**
     * A sum as pins keep it.
     *
     * @param shasum Sum
     * @return The sum in lower case
     * @throws IllegalArgumentException When it is not 64 hex digits
     */
    static String sum(final String shasum) {
        if (shasum == null || !ShasumPins.SHA256.matcher(shasum).matches()) {
            throw new IllegalArgumentException("A SHA-256 sum is 64 hex digits");
        }
        return shasum.toLowerCase(Locale.ROOT);
    }
}
