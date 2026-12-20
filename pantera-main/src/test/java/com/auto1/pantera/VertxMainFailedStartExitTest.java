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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.hamcrest.MatcherAssert;
import org.hamcrest.Matchers;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * A start that fails ends the process. Pantera runs in a JVM of its own here,
 * as it does in its image: with the API port taken it exits with a non-zero
 * status, and its log names the port. Vert.x threads are not daemon threads, so
 * a start that only threw left the process running without its API.
 *
 * @since 2.2.21
 */
@Timeout(300)
final class VertxMainFailedStartExitTest {

    /**
     * Longest wait for the process to end, in seconds: it boots a JVM.
     */
    private static final long EXIT_WAIT = 120L;

    @TempDir
    private Path temp;

    @Test
    void aTakenApiPortEndsTheProcessWithAFailureStatus() throws Exception {
        final Path cfg = new MetaBuilder()
            .withRepoDir(Files.createDirectories(this.temp.resolve("repo")))
            .withSecurityDir(Files.createDirectories(this.temp.resolve("security")))
            .build(this.temp);
        final Path out = this.temp.resolve("pantera.log");
        try (HeldPort held = new HeldPort()) {
            final Process proc = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"),
                VertxMain.class.getName(),
                "--config-file=" + cfg,
                "--port=" + TestVertxMainBuilder.freePort(),
                "--api-port=" + held.port()
            ).redirectErrorStream(true).redirectOutput(out.toFile()).start();
            final boolean ended;
            try {
                ended = proc.waitFor(VertxMainFailedStartExitTest.EXIT_WAIT, TimeUnit.SECONDS);
            } finally {
                proc.destroyForcibly().waitFor(30L, TimeUnit.SECONDS);
            }
            final String log = Files.readString(out, StandardCharsets.UTF_8);
            MatcherAssert.assertThat(
                String.format(
                    "the process ends within %d s; its output:%n%s",
                    VertxMainFailedStartExitTest.EXIT_WAIT, VertxMainFailedStartExitTest.tail(log)
                ),
                ended, new IsEqual<>(true)
            );
            MatcherAssert.assertThat(
                "with a failure status", proc.exitValue(), Matchers.not(new IsEqual<>(0))
            );
            MatcherAssert.assertThat(
                "an ERROR record names the port",
                log.lines().anyMatch(
                    line -> line.contains("\"ERROR\"") && line.contains("port " + held.port())
                ),
                new IsEqual<>(true)
            );
        }
    }

    /**
     * The end of a log, for a failure message.
     * @param log Log
     * @return Its last 4000 characters
     */
    private static String tail(final String log) {
        return log.substring(Math.max(0, log.length() - 4000));
    }
}
