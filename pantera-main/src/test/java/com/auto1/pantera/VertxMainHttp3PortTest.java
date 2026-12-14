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

import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.jetty.http3.Http3Server;
import io.vertx.core.Vertx;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Test;

/**
 * One HTTP/3 listener serves one repository: the first repository started on a UDP port
 * keeps it, and a second one is told it is not served.
 *
 * @since 2.2.21
 */
final class VertxMainHttp3PortTest {

    @Test
    void secondRepositoryOnThePortIsNotServedAndSaysSo() {
        final Map<Integer, String> owners = new ConcurrentHashMap<>();
        final Map<Integer, Http3Server> servers = new ConcurrentHashMap<>();
        final AtomicInteger started = new AtomicInteger();
        try (LogCapture capture = LogCapture.of("com.auto1.pantera")) {
            final boolean first = VertxMain.listenHttp3(
                owners, servers, "first", 9443, () -> VertxMainHttp3PortTest.server(started)
            );
            final boolean again = VertxMain.listenHttp3(
                owners, servers, "first", 9443, () -> VertxMainHttp3PortTest.server(started)
            );
            final boolean second = VertxMain.listenHttp3(
                owners, servers, "second", 9443, () -> VertxMainHttp3PortTest.server(started)
            );
            MatcherAssert.assertThat(
                "served: first, first again (an update), second",
                List.of(first, again, second), new IsEqual<>(List.of(true, true, false))
            );
            MatcherAssert.assertThat("listeners started", started.get(), new IsEqual<>(1));
            MatcherAssert.assertThat(
                "one warning, for the second repository",
                capture.action("repo_start").stream()
                    .map(event -> event.get("repository.name") + " " + event.get("event.reason"))
                    .toList(),
                new IsEqual<>(List.of("second http3_port_taken"))
            );
        }
    }

    /**
     * A repository created at runtime starts its listener on a worker thread. When its
     * HTTP/3 port is held by another repository, the start says so once, as a warning, and
     * completes: it is neither a failure nor a success.
     */
    @Test
    void repositoryStartedAtRuntimeOnATakenPortIsOnlyWarned() throws Exception {
        final Map<Integer, String> owners = new ConcurrentHashMap<>();
        final Map<Integer, Http3Server> servers = new ConcurrentHashMap<>();
        final AtomicInteger started = new AtomicInteger();
        final Vertx vertx = Vertx.vertx();
        try (LogCapture capture = LogCapture.of("com.auto1.pantera")) {
            VertxMain.listenHttp3(
                owners, servers, "first", 9443, () -> VertxMainHttp3PortTest.server(started)
            );
            VertxMain.startOnWorker(
                vertx, "second", 9443,
                () -> VertxMain.listenHttp3(
                    owners, servers, "second", 9443,
                    () -> VertxMainHttp3PortTest.server(started)
                )
            ).toCompletionStage().toCompletableFuture().get(10L, TimeUnit.SECONDS);
            MatcherAssert.assertThat(
                capture.action("repo_start").stream()
                    .map(event -> event.get("repository.name") + " " + event.get("event.reason"))
                    .toList(),
                new IsEqual<>(List.of("second http3_port_taken"))
            );
        } finally {
            vertx.close().toCompletionStage().toCompletableFuture().get(10L, TimeUnit.SECONDS);
        }
    }

    @Test
    void runtimeStartRecordsASuccessAndAFailureWithItsCause() throws Exception {
        final Vertx vertx = Vertx.vertx();
        try (LogCapture capture = LogCapture.of("com.auto1.pantera")) {
            VertxMain.startOnWorker(vertx, "served", 9444, () -> true)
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

    /**
     * A listener that is never started.
     * @param started Counts the listeners built
     * @return Listener
     */
    private static Http3Server server(final AtomicInteger started) {
        started.incrementAndGet();
        return new Http3Server(
            (line, headers, body) -> ResponseBuilder.ok().completedFuture(), 0, null
        );
    }
}
