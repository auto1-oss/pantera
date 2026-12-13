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
 * A decision remembered briefly (an allowed version without a release date)
 * is answered like any other and forgotten within a minute; an ordinary
 * decision keeps its full time.
 *
 * @since 2.2.21
 */
final class CooldownCacheBriefTest {

    @Test
    void briefDecisionIsForgottenWithinAMinute() {
        final CooldownCache cache = new CooldownCache(100, Duration.ofHours(24), null);
        cache.putBriefly("npm", "left-pad", "1.0.0", false);
        cache.put("npm", "left-pad", "2.0.0", false);
        MatcherAssert.assertThat(
            "brief: at most a minute",
            cache.expiresIn("npm", "left-pad", "1.0.0").orElseThrow()
                .compareTo(Duration.ofSeconds(60)) <= 0,
            new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "ordinary: the full time",
            cache.expiresIn("npm", "left-pad", "2.0.0").orElseThrow()
                .compareTo(Duration.ofHours(23)) > 0,
            new IsEqual<>(true)
        );
    }

    @Test
    void briefDecisionIsAnswered() {
        final CooldownCache cache = new CooldownCache(100, Duration.ofHours(24), null);
        cache.putBriefly("npm", "left-pad", "1.0.0", false);
        MatcherAssert.assertThat(
            cache.isBlocked(
                "npm", "left-pad", "1.0.0",
                () -> CompletableFuture.failedFuture(new AssertionError("not asked"))
            ).join(),
            new IsEqual<>(false)
        );
    }
}
