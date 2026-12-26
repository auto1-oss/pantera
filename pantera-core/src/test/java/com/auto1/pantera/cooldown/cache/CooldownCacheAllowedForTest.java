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
package com.auto1.pantera.cooldown.cache;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Test;

/**
 * An allowed verdict on a version whose release date is not known yet is
 * remembered for the time given, never longer than any allowed verdict,
 * and answered from L1 meanwhile.
 *
 * @since 2.2.21
 */
final class CooldownCacheAllowedForTest {

    @Test
    void remembersForTheTimeGiven() {
        final CooldownCache cache = new CooldownCache(100, Duration.ofHours(24), null);
        cache.putAllowedFor("docker", "library/busybox", "1.37", Duration.ofHours(1));
        MatcherAssert.assertThat(
            "no longer than given",
            cache.expiresIn("docker", "library/busybox", "1.37").orElseThrow()
                .compareTo(Duration.ofHours(1)) <= 0,
            new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "answered from the cache, no evaluation",
            cache.isBlocked(
                "docker", "library/busybox", "1.37",
                () -> CompletableFuture.failedFuture(new AssertionError("evaluated"))
            ).join(),
            new IsEqual<>(false)
        );
    }

    @Test
    void neverLongerThanAnAllowedVerdict() {
        final CooldownCache cache = new CooldownCache(100, Duration.ofMinutes(5), null);
        cache.putAllowedFor("docker", "library/busybox", "1.37", Duration.ofHours(1));
        MatcherAssert.assertThat(
            cache.expiresIn("docker", "library/busybox", "1.37").orElseThrow()
                .compareTo(Duration.ofMinutes(5)) <= 0,
            new IsEqual<>(true)
        );
    }

    @Test
    void laterVerdictIsRememberedForTheUsualTime() {
        final CooldownCache cache = new CooldownCache(100, Duration.ofHours(24), null);
        cache.putAllowedFor("docker", "library/busybox", "1.37", Duration.ofHours(1));
        cache.put("docker", "library/busybox", "1.37", false);
        MatcherAssert.assertThat(
            cache.expiresIn("docker", "library/busybox", "1.37").orElseThrow()
                .compareTo(Duration.ofHours(23)) > 0,
            new IsEqual<>(true)
        );
    }
}
