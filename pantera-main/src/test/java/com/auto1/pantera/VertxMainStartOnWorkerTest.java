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

import io.vertx.core.Vertx;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Test;

/**
 * A repository created or updated at runtime starts its listener on a worker thread,
 * and the start records how it went.
 *
 * @since 2.2.21
 */
final class VertxMainStartOnWorkerTest {

    @Test
    void runtimeStartRecordsASuccessAndAFailureWithItsCause() throws Exception {
        final Vertx vertx = Vertx.vertx();
        try (LogCapture capture = LogCapture.of("com.auto1.pantera")) {
            VertxMain.startOnWorker(vertx, "served", 9444, () -> { })
                .toCompletionStage().toCompletableFuture().get(10L, TimeUnit.SECONDS);
            VertxMain.startOnWorker(
                vertx, "broken", 9445,
                () -> {
                    throw new IllegalStateException("bind failed");
                }
            ).otherwiseEmpty().toCompletionStage().toCompletableFuture()
                .get(10L, TimeUnit.SECONDS);
            MatcherAssert.assertThat(
                capture.action("repo_start").stream()
                    .map(
                        event -> String.join(
                            " ", String.valueOf(event.get("repository.name")),
                            String.valueOf(event.get("event.outcome")),
                            String.valueOf(event.get("error.message"))
                        )
                    ).toList(),
                new IsEqual<>(List.of("served success null", "broken failure bind failed"))
            );
        } finally {
            vertx.close().toCompletionStage().toCompletableFuture().get(10L, TimeUnit.SECONDS);
        }
    }
}
