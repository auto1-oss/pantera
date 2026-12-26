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

import com.auto1.pantera.test.vertxmain.HeldPort;
import com.auto1.pantera.test.vertxmain.TestVertxMainBuilder;
import io.vertx.micrometer.backends.BackendRegistries;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.hamcrest.MatcherAssert;
import org.hamcrest.Matchers;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * With metrics on, the bind of the metrics endpoint decides whether Pantera
 * starts, as the bind of the main port and of the API port do, and it does so
 * before the scheduler and its crontab start.
 *
 * @since 2.2.21
 */
@Timeout(180)
final class VertxMainMetricsPortTest {

    @TempDir
    private Path temp;

    @AfterEach
    void tearDown() {
        // Metrics register the process-wide default registry of Vert.x.
        BackendRegistries.stop("default");
    }

    @Test
    void aTakenMetricsPortFailsTheStartAndNamesThePort() throws Exception {
        try (HeldPort held = new HeldPort();
            LogCapture capture = LogCapture.of("com.auto1.pantera")) {
            final TestVertxMainBuilder builder = new TestVertxMainBuilder(this.temp)
                .withMetrics(held.port());
            final int main = TestVertxMainBuilder.freePort();
            final int api = TestVertxMainBuilder.freePort();
            final RuntimeException err = Assertions.assertThrows(
                RuntimeException.class,
                () -> builder.build(main, api),
                "a taken metrics port fails the start"
            );
            MatcherAssert.assertThat(
                "the failure names the port",
                err.getMessage(), Matchers.containsString("port " + held.port())
            );
            MatcherAssert.assertThat(
                "the failed bind is its cause",
                TestVertxMainBuilder.lostPort(err), new IsEqual<>(true)
            );
            final List<Map<String, Object>> named = capture.action("server_start").stream()
                .filter(event -> "ERROR".equals(event.get("log.level")))
                .filter(event -> Integer.valueOf(held.port()).equals(event.get("url.port")))
                .collect(Collectors.toList());
            MatcherAssert.assertThat(
                "an ERROR record names the port", named.size(), new IsEqual<>(1)
            );
            final List<Map<String, Object>> own = capture.action("metrics_server_start").stream()
                .filter(event -> "ERROR".equals(event.get("log.level")))
                .collect(Collectors.toList());
            MatcherAssert.assertThat(
                "the metrics endpoint logs its own failure once", own.size(), new IsEqual<>(1)
            );
            MatcherAssert.assertThat(
                "with its port",
                own.get(0).get("destination.port"), new IsEqual<>(held.port())
            );
        }
    }

    @Test
    void aTakenMetricsPortFailsTheStartBeforeTheSchedulerAndItsCrontab() throws Exception {
        try (HeldPort held = new HeldPort()) {
            final TestVertxMainBuilder builder = new TestVertxMainBuilder(this.temp)
                .withMetrics(held.port())
                .withCrontab(VertxMainAfterMainPortTest.broken());
            final int main = TestVertxMainBuilder.freePort();
            final int api = TestVertxMainBuilder.freePort();
            final RuntimeException err = Assertions.assertThrows(
                RuntimeException.class,
                () -> builder.build(main, api),
                "a taken metrics port fails the start"
            );
            MatcherAssert.assertThat(
                "the start fails on the metrics port, before the crontab, which does not load, is read",
                err.getMessage(), Matchers.containsString("port " + held.port())
            );
        }
    }
}
