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
import com.auto1.pantera.test.vertxmain.TestVertxMain;
import com.auto1.pantera.test.vertxmain.TestVertxMainBuilder;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.hamcrest.MatcherAssert;
import org.hamcrest.Matchers;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * The bind of the management API decides whether Pantera starts. A taken API
 * port fails {@link VertxMain#start(int)} with the port named, the way a taken
 * main port does; a free one starts, and the log says so once.
 *
 * @since 2.2.21
 */
@Timeout(180)
final class VertxMainApiPortTest {

    /**
     * Message of the log record of a started API.
     */
    private static final String STARTED = "AsyncApiVerticle started";

    @TempDir
    private Path temp;

    @Test
    void aTakenApiPortFailsTheStartAndNamesThePort() throws Exception {
        final long before = VertxMainApiPortTest.eventLoops();
        try (HeldPort held = new HeldPort();
            LogCapture capture = LogCapture.of("com.auto1.pantera")) {
            final TestVertxMainBuilder builder = new TestVertxMainBuilder(this.temp);
            final int main = TestVertxMainBuilder.freePort();
            final RuntimeException err = Assertions.assertThrows(
                RuntimeException.class,
                () -> builder.build(main, held.port()),
                "a taken API port fails the start"
            );
            MatcherAssert.assertThat(
                "the failure names the port",
                err.getMessage(), Matchers.containsString("port " + held.port())
            );
            MatcherAssert.assertThat(
                "the failed bind is its cause",
                TestVertxMainBuilder.lostPort(err), new IsEqual<>(true)
            );
            final List<Map<String, Object>> errors = capture.action("server_start").stream()
                .filter(event -> "ERROR".equals(event.get("log.level")))
                .collect(Collectors.toList());
            MatcherAssert.assertThat(
                "one ERROR record of the failed start", errors.size(), new IsEqual<>(1)
            );
            MatcherAssert.assertThat(
                "it names the port", errors.get(0).get("url.port"), new IsEqual<>(held.port())
            );
            MatcherAssert.assertThat(
                "its message names the port too",
                String.valueOf(errors.get(0).get("message")),
                Matchers.containsString("port " + held.port())
            );
            MatcherAssert.assertThat(
                "it names the cause",
                errors.get(0).get("error.type"), new IsEqual<>("java.net.BindException")
            );
            MatcherAssert.assertThat(
                "nothing says the API started",
                VertxMainApiPortTest.started(capture), Matchers.empty()
            );
        }
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (VertxMainApiPortTest.eventLoops() > before && System.nanoTime() < deadline) {
            Thread.sleep(100L);
        }
        MatcherAssert.assertThat(
            "the stop after the failed start closed the Vert.x event loops",
            VertxMainApiPortTest.eventLoops(), Matchers.lessThanOrEqualTo(before)
        );
    }

    @Test
    void aFreeApiPortStartsAndSaysSoOnce() throws Exception {
        final int api = TestVertxMainBuilder.freePort();
        try (LogCapture capture = LogCapture.of("com.auto1.pantera");
            TestVertxMain server = new TestVertxMainBuilder(this.temp)
                .build(TestVertxMainBuilder.freePort(), api)) {
            final List<Map<String, Object>> started = VertxMainApiPortTest.started(capture);
            MatcherAssert.assertThat(
                "the API start is logged once, though several instances serve it",
                started.size(), new IsEqual<>(1)
            );
            MatcherAssert.assertThat(
                "as a success", started.get(0).get("event.outcome"), new IsEqual<>("success")
            );
            MatcherAssert.assertThat(
                "on the API port", started.get(0).get("url.port"), new IsEqual<>(api)
            );
            final HttpResponse<String> health = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10)).build()
                .send(
                    HttpRequest.newBuilder(
                        URI.create(String.format("http://127.0.0.1:%d/api/v1/health", api))
                    ).timeout(Duration.ofSeconds(30)).GET().build(),
                    HttpResponse.BodyHandlers.ofString()
                );
            MatcherAssert.assertThat(
                "the API answers by the time the start returns",
                health.statusCode(), new IsEqual<>(200)
            );
            MatcherAssert.assertThat(
                "the main port is served", server.port(), Matchers.greaterThan(0)
            );
        }
    }

    /**
     * Records that say the API started.
     * @param capture Log capture
     * @return Records
     */
    private static List<Map<String, Object>> started(final LogCapture capture) {
        return capture.action("server_start").stream()
            .filter(event -> VertxMainApiPortTest.STARTED.equals(event.get("message")))
            .collect(Collectors.toList());
    }

    /**
     * Vert.x event-loop threads alive.
     * @return Count
     */
    private static long eventLoops() {
        return Thread.getAllStackTraces().keySet().stream()
            .filter(thread -> thread.getName().startsWith("vert.x-eventloop-thread"))
            .count();
    }
}
