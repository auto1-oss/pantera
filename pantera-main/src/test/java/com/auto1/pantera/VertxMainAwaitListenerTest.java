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

import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import java.net.BindException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.hamcrest.MatcherAssert;
import org.hamcrest.Matchers;
import org.hamcrest.core.IsEqual;
import org.hamcrest.core.IsInstanceOf;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The wait of the start for a listener deployed as a verticle is bounded, and
 * whatever ends it without a listener fails the start with the verticle and
 * the port named.
 *
 * @since 2.2.21
 */
@Timeout(60)
final class VertxMainAwaitListenerTest {

    @Test
    void aListenerNotDoneInTimeFailsTheStartNamingTheVerticleAndThePort() {
        try (LogCapture capture = LogCapture.of("com.auto1.pantera")) {
            final VertxMain.ListenerFailure err = Assertions.assertThrows(
                VertxMain.ListenerFailure.class,
                () -> VertxMain.awaitListener(
                    "SlowVerticle", 4242, Promise.<String>promise().future(),
                    Duration.ofSeconds(1)
                ),
                "a wait that runs out fails the start"
            );
            MatcherAssert.assertThat(
                "the failure names the verticle, the port and the bound",
                err.getMessage(),
                new IsEqual<>("SlowVerticle did not listen on port 4242 within 1 s")
            );
            MatcherAssert.assertThat(
                "the cause is the timeout", err.getCause(), new IsInstanceOf(TimeoutException.class)
            );
            MatcherAssert.assertThat("it names the port", err.port(), new IsEqual<>(4242));
            final List<Map<String, Object>> errors = capture.action("server_start");
            MatcherAssert.assertThat("one record", errors.size(), new IsEqual<>(1));
            MatcherAssert.assertThat(
                "an ERROR", errors.get(0).get("log.level"), new IsEqual<>("ERROR")
            );
            MatcherAssert.assertThat(
                "naming the port", errors.get(0).get("url.port"), new IsEqual<>(4242)
            );
            MatcherAssert.assertThat(
                "and the verticle", String.valueOf(errors.get(0).get("message")),
                Matchers.containsString("SlowVerticle")
            );
        }
    }

    @Test
    void aWaitOnAnEventLoopFailsAtOnce() throws Exception {
        final Vertx vertx = Vertx.vertx();
        try {
            final CompletableFuture<Throwable> failure = new CompletableFuture<>();
            final long start = System.nanoTime();
            vertx.runOnContext(
                ignored -> {
                    try {
                        VertxMain.awaitListener(
                            "SomeVerticle", 4244, Promise.<String>promise().future(),
                            Duration.ofSeconds(20)
                        );
                        failure.complete(null);
                    } catch (final RuntimeException err) {
                        failure.complete(err);
                    }
                }
            );
            final Throwable err = failure.get(40L, TimeUnit.SECONDS);
            final long took = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            MatcherAssert.assertThat(
                "a wait on an event loop fails", err, new IsInstanceOf(IllegalStateException.class)
            );
            MatcherAssert.assertThat(
                "at once, without blocking the event loop until the bound", took,
                Matchers.lessThan(5_000L)
            );
            MatcherAssert.assertThat(
                "and says why", err.getMessage(), Matchers.containsString("event-loop thread")
            );
        } finally {
            vertx.close().toCompletionStage().toCompletableFuture().get(30L, TimeUnit.SECONDS);
        }
    }

    @Test
    void aFailedDeploymentFailsTheStartWithItsCause() {
        final BindException bind = new BindException("Address already in use");
        final VertxMain.ListenerFailure err = Assertions.assertThrows(
            VertxMain.ListenerFailure.class,
            () -> VertxMain.awaitListener(
                "SomeVerticle", 4243, Future.failedFuture(bind), Duration.ofSeconds(5)
            ),
            "a failed deployment fails the start"
        );
        MatcherAssert.assertThat(
            "the failure names the verticle and the port",
            err.getMessage(), new IsEqual<>("SomeVerticle failed to start on port 4243")
        );
        MatcherAssert.assertThat(
            "the root cause is the failed bind", VertxMain.rootCause(err), new IsEqual<>(bind)
        );
    }
}
