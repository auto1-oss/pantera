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
package com.auto1.pantera;

import io.micrometer.core.instrument.Timer;
import io.micrometer.prometheus.PrometheusConfig;
import io.micrometer.prometheus.PrometheusMeterRegistry;
import java.time.Duration;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Histogram ladders that {@link VertxMain} gives the timers when
 * {@code PANTERA_METRICS_PERCENTILES_HISTOGRAM} is on.
 *
 * @since 2.2.20
 */
final class VertxMainMetersTest {

    /**
     * System property {@code ConfigDefaults} reads for the setting.
     */
    private static final String HISTOGRAM = "pantera.metrics.percentiles.histogram";

    @BeforeAll
    static void histograms() {
        System.setProperty(VertxMainMetersTest.HISTOGRAM, "true");
    }

    @AfterAll
    static void reset() {
        System.clearProperty(VertxMainMetersTest.HISTOGRAM);
    }

    @Test
    void repositoryLatencyHasTheTransferLadder() {
        final PrometheusMeterRegistry registry =
            new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        VertxMain.configureMeters(registry);
        Timer.builder("pantera.repo.request.duration")
            .tags(
                "repo_name", "maven", "repo_type", "maven",
                "method", "GET", "status_code", "200"
            )
            .register(registry)
            .record(Duration.ofMillis(40L));
        MatcherAssert.assertThat(
            registry.scrape().lines().anyMatch(
                line -> line.startsWith("pantera_repo_request_duration_seconds_bucket{")
                    && line.contains("le=\"1200.0\"")
            ),
            new IsEqual<>(true)
        );
    }
}
