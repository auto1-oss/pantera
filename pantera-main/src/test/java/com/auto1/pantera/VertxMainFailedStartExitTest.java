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
import com.auto1.pantera.test.vertxmain.MetaBuilder;
import com.auto1.pantera.test.vertxmain.TestVertxMainBuilder;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.hamcrest.MatcherAssert;
import org.hamcrest.Matchers;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * What a failed start does to the process. Pantera runs in a JVM of its own
 * here, as it does in its image. A port that cannot be bound ends the process
 * with status 1 and a log that names the port; Vert.x threads are not daemon
 * threads, so a start that only threw left the process running. A failure
 * after the main port listens that is not a port leaves the process serving.
 *
 * @since 2.2.21
 */
@Timeout(300)
final class VertxMainFailedStartExitTest {

    /**
     * Longest wait for the process to end or to start, in seconds: it boots a JVM.
     */
    private static final long WAIT = 120L;

    /**
     * Message of the record of the exit.
     */
    private static final String EXIT = "Pantera did not start and exits with status 1";

    @TempDir
    private Path temp;

    @Test
    void aTakenApiPortEndsTheProcessWithStatusOne() throws Exception {
        final Path cfg = this.config(new MetaBuilder());
        try (HeldPort held = new HeldPort()) {
            final Ended run = this.run(cfg, TestVertxMainBuilder.freePort(), held.port());
            run.assertStatusOne();
            MatcherAssert.assertThat(
                "an ERROR record names the port",
                run.lines("\"ERROR\"", "port " + held.port()).isEmpty(), new IsEqual<>(false)
            );
            final List<String> exit = run.lines(VertxMainFailedStartExitTest.EXIT);
            MatcherAssert.assertThat("one exit record", exit.size(), new IsEqual<>(1));
            MatcherAssert.assertThat(
                "it names the root cause, the failed bind",
                exit.get(0), Matchers.containsString("\"error.type\":\"java.net.BindException\"")
            );
            MatcherAssert.assertThat(
                "without the stack trace, which the record of the port has",
                exit.get(0), Matchers.not(Matchers.containsString("error.stack_trace"))
            );
        }
    }

    @Test
    void aTakenRepositoryPortEndsTheProcessWithStatusOne() throws Exception {
        try (HeldPort held = new HeldPort()) {
            new TestVertxMainBuilder(this.temp).withDockerRepo(
                "dedicated", held.port(), Files.createDirectories(this.temp.resolve("data"))
            );
            final Ended run = this.run(
                this.config(new MetaBuilder()),
                TestVertxMainBuilder.freePort(), TestVertxMainBuilder.freePort()
            );
            run.assertStatusOne();
            MatcherAssert.assertThat(
                "an ERROR record names the repository and its port",
                run.lines("\"ERROR\"", "dedicated", "port " + held.port()).isEmpty(),
                new IsEqual<>(false)
            );
        }
    }

    @Test
    void aCrontabThatDoesNotLoadLeavesTheProcessServing() throws Exception {
        final Path cfg = this.config(
            new MetaBuilder().withCrontab(VertxMainAfterMainPortTest.broken())
        );
        final Path out = this.temp.resolve("serving.log");
        final int main = TestVertxMainBuilder.freePort();
        final Process proc = VertxMainFailedStartExitTest.start(
            cfg, main, TestVertxMainBuilder.freePort(), out
        );
        try {
            final long deadline = System.nanoTime()
                + TimeUnit.SECONDS.toNanos(VertxMainFailedStartExitTest.WAIT);
            while (proc.isAlive() && System.nanoTime() < deadline
                && !Files.readString(out, StandardCharsets.UTF_8).contains("started successfully")) {
                Thread.sleep(200L);
            }
            final String log = Files.readString(out, StandardCharsets.UTF_8);
            MatcherAssert.assertThat(
                String.format(
                    "the process keeps running; its output:%n%s",
                    VertxMainFailedStartExitTest.tail(log)
                ),
                proc.isAlive(), new IsEqual<>(true)
            );
            MatcherAssert.assertThat(
                "an ERROR record says the start did not complete and Pantera keeps serving",
                log.lines().anyMatch(
                    line -> line.contains("\"ERROR\"") && line.contains("keeps serving")
                ),
                new IsEqual<>(true)
            );
            final HttpResponse<String> version = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10)).build()
                .send(
                    HttpRequest.newBuilder(
                        URI.create(String.format("http://127.0.0.1:%d/.version", main))
                    ).timeout(Duration.ofSeconds(30)).GET().build(),
                    HttpResponse.BodyHandlers.ofString()
                );
            MatcherAssert.assertThat(
                "the main port serves", version.statusCode(), new IsEqual<>(200)
            );
        } finally {
            proc.destroyForcibly().waitFor(30L, TimeUnit.SECONDS);
        }
    }

    /**
     * Writes the configuration of the server.
     * @param meta Meta configuration
     * @return Path of the configuration
     * @throws IOException If it cannot be written
     */
    private Path config(final MetaBuilder meta) throws IOException {
        return meta
            .withRepoDir(Files.createDirectories(this.temp.resolve("repo")))
            .withSecurityDir(Files.createDirectories(this.temp.resolve("security")))
            .build(this.temp);
    }

    /**
     * Runs Pantera until it ends, or kills it after the wait.
     * @param cfg Configuration
     * @param main Main port
     * @param api API port
     * @return How it ended
     * @throws Exception If it cannot be run
     */
    private Ended run(final Path cfg, final int main, final int api) throws Exception {
        final Path out = this.temp.resolve("pantera.log");
        final Process proc = VertxMainFailedStartExitTest.start(cfg, main, api, out);
        final boolean ended;
        try {
            ended = proc.waitFor(VertxMainFailedStartExitTest.WAIT, TimeUnit.SECONDS);
        } finally {
            proc.destroyForcibly().waitFor(30L, TimeUnit.SECONDS);
        }
        return new Ended(ended, proc.exitValue(), Files.readString(out, StandardCharsets.UTF_8));
    }

    /**
     * Starts Pantera in a JVM of its own.
     * @param cfg Configuration
     * @param main Main port
     * @param api API port
     * @param out File of its output
     * @return Process
     * @throws IOException If it cannot be started
     */
    private static Process start(final Path cfg, final int main, final int api, final Path out)
        throws IOException {
        return new ProcessBuilder(
            Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-cp", System.getProperty("java.class.path"),
            VertxMain.class.getName(),
            "--config-file=" + cfg,
            "--port=" + main,
            "--api-port=" + api
        ).redirectErrorStream(true).redirectOutput(out.toFile()).start();
    }

    /**
     * The end of a log, for a failure message.
     * @param log Log
     * @return Its last 4000 characters
     */
    private static String tail(final String log) {
        return log.substring(Math.max(0, log.length() - 4000));
    }

    /**
     * How a run of Pantera ended.
     * @param ended Whether it ended within the wait
     * @param status Its exit status
     * @param log Its output
     */
    private record Ended(boolean ended, int status, String log) {

        /**
         * Asserts the process ended with status 1.
         */
        void assertStatusOne() {
            MatcherAssert.assertThat(
                String.format(
                    "the process ends within %d s; its output:%n%s",
                    VertxMainFailedStartExitTest.WAIT, VertxMainFailedStartExitTest.tail(this.log)
                ),
                this.ended, new IsEqual<>(true)
            );
            MatcherAssert.assertThat("with status 1", this.status, new IsEqual<>(1));
        }

        /**
         * Lines of the output that contain every one of the texts.
         * @param texts Texts
         * @return Lines
         */
        List<String> lines(final String... texts) {
            return this.log.lines()
                .filter(line -> Arrays.stream(texts).allMatch(line::contains))
                .collect(Collectors.toList());
        }
    }
}
