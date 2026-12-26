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

import com.auto1.pantera.test.TestSettings;
import io.vertx.micrometer.backends.BackendRegistries;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.hamcrest.MatcherAssert;
import org.hamcrest.Matchers;
import org.hamcrest.core.IsEqual;
import org.hamcrest.core.IsNull;
import org.junit.jupiter.api.Test;

/**
 * A metrics registry that cannot be set up is not a port: the metrics endpoint
 * does not start, the failure is logged, and the start goes on.
 *
 * @since 2.2.21
 */
final class VertxMainMetricsRegistryTest {

    @Test
    void aRegistryThatCannotBeSetUpLeavesTheEndpointOutAndIsLogged() {
        MatcherAssert.assertThat(
            "no Vert.x with Micrometer runs here, so there is no registry to set up",
            BackendRegistries.getDefaultNow(), new IsNull<>()
        );
        try (LogCapture capture = LogCapture.of("com.auto1.pantera")) {
            MatcherAssert.assertThat(
                "no registry, so no metrics endpoint",
                VertxMain.metricsRegistry(new TestSettings(), 4246).isPresent(),
                new IsEqual<>(false)
            );
            final List<Map<String, Object>> errors = capture.action("metrics_verticle_deploy")
                .stream()
                .filter(event -> "ERROR".equals(event.get("log.level")))
                .collect(Collectors.toList());
            MatcherAssert.assertThat("one ERROR record", errors.size(), new IsEqual<>(1));
            MatcherAssert.assertThat(
                "naming the port of the endpoint",
                errors.get(0).get("destination.port"), new IsEqual<>(4246)
            );
            MatcherAssert.assertThat(
                "and saying Pantera keeps serving",
                String.valueOf(errors.get(0).get("message")),
                Matchers.containsString("keeps serving")
            );
        }
    }
}
