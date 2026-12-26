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
package com.auto1.pantera.adapters.npm;

import com.auto1.pantera.metrics.MicrometerMetrics;
import com.auto1.pantera.npm.proxy.ReadAhead;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Read-ahead settings an npm proxy repository is wired with.
 *
 * @since 2.2.21
 */
final class NpmProxyAdapterReadAheadTest {

    @BeforeAll
    static void metrics() {
        MicrometerMetrics.initialize(new SimpleMeterRegistry());
    }

    @AfterEach
    void clearProperties() {
        System.clearProperty("pantera.npm.read.ahead");
    }

    @Test
    void countsEachOutcomeByRepository() {
        final double before = NpmProxyAdapterReadAheadTest.count("npm_proxy", "fetched");
        NpmProxyAdapter.readAhead("npm_proxy").outcomes().accept("fetched");
        MatcherAssert.assertThat(
            NpmProxyAdapterReadAheadTest.count("npm_proxy", "fetched") - before,
            new IsEqual<>(1.0)
        );
    }

    @Test
    void isOnByDefault() {
        MatcherAssert.assertThat(
            NpmProxyAdapter.readAhead("npm_proxy").enabled(), new IsEqual<>(true)
        );
    }

    @Test
    void canBeSwitchedOff() {
        System.setProperty("pantera.npm.read.ahead", "false");
        final ReadAhead.Settings settings = NpmProxyAdapter.readAhead("npm_proxy");
        MatcherAssert.assertThat("off", settings.enabled(), new IsEqual<>(false));
        MatcherAssert.assertThat("named", settings.repo(), new IsEqual<>("npm_proxy"));
    }

    private static double count(final String repo, final String outcome) {
        final Counter counter = MicrometerMetrics.getInstance().getRegistry()
            .find("pantera.npm.read_ahead.total")
            .tags("repo_name", repo, "outcome", outcome)
            .counter();
        final double result;
        if (counter == null) {
            result = 0.0;
        } else {
            result = counter.count();
        }
        return result;
    }
}
