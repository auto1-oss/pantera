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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.hamcrest.MatcherAssert;
import org.hamcrest.Matchers;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * A port of the server that cannot be bound fails the start with one record
 * that names the listener and the port, and whose {@code error.type} is the
 * failed bind: the main port, and the dedicated port of a repository.
 *
 * @since 2.2.21
 */
@Timeout(180)
final class VertxMainPortFailureTest {

    /**
     * The failed bind, as {@code error.type}.
     */
    private static final String BIND = "java.net.BindException";

    @TempDir
    private Path temp;

    @Test
    void aTakenMainPortFailsTheStartWithTheBindAsItsCause() throws Exception {
        try (HeldPort held = new HeldPort();
            LogCapture capture = LogCapture.of("com.auto1.pantera")) {
            final TestVertxMainBuilder builder = new TestVertxMainBuilder(this.temp);
            final int api = TestVertxMainBuilder.freePort();
            final RuntimeException err = Assertions.assertThrows(
                RuntimeException.class,
                () -> builder.build(held.port(), api),
                "a taken main port fails the start"
            );
            MatcherAssert.assertThat(
                "the failure names the port",
                err.getMessage(), Matchers.containsString("port " + held.port())
            );
            final List<Map<String, Object>> named = VertxMainPortFailureTest.errors(
                capture, "server_start", "url.port", held.port()
            );
            MatcherAssert.assertThat(
                "one ERROR record names the port", named.size(), new IsEqual<>(1)
            );
            MatcherAssert.assertThat(
                "its error.type is the failed bind, not the wrapper of the blocking listen",
                named.get(0).get("error.type"), new IsEqual<>(VertxMainPortFailureTest.BIND)
            );
        }
    }

    @Test
    void aTakenRepositoryPortFailsTheStartNamingTheRepositoryAndThePort() throws Exception {
        try (HeldPort held = new HeldPort();
            LogCapture capture = LogCapture.of("com.auto1.pantera")) {
            final TestVertxMainBuilder builder = new TestVertxMainBuilder(this.temp)
                .withDockerRepo(
                    "dedicated", held.port(), Files.createDirectories(this.temp.resolve("data"))
                );
            final int main = TestVertxMainBuilder.freePort();
            final int api = TestVertxMainBuilder.freePort();
            final RuntimeException err = Assertions.assertThrows(
                RuntimeException.class,
                () -> builder.build(main, api),
                "a taken repository port fails the start"
            );
            MatcherAssert.assertThat(
                "the failure names the repository and the port",
                err.getMessage(),
                Matchers.allOf(
                    Matchers.containsString("dedicated"),
                    Matchers.containsString("port " + held.port())
                )
            );
            MatcherAssert.assertThat(
                "the failed bind is its cause",
                TestVertxMainBuilder.lostPort(err), new IsEqual<>(true)
            );
            final List<Map<String, Object>> named = VertxMainPortFailureTest.errors(
                capture, "repo_start", "destination.port", held.port()
            );
            MatcherAssert.assertThat(
                "one ERROR record names the port", named.size(), new IsEqual<>(1)
            );
            MatcherAssert.assertThat(
                "and the repository",
                named.get(0).get("repository.name"), new IsEqual<>("dedicated")
            );
            MatcherAssert.assertThat(
                "its error.type is the failed bind",
                named.get(0).get("error.type"), new IsEqual<>(VertxMainPortFailureTest.BIND)
            );
        }
    }

    /**
     * ERROR records of an action that carry a port in a field.
     * @param capture Log capture
     * @param action Event action
     * @param field Field of the port
     * @param port Port
     * @return Records
     */
    private static List<Map<String, Object>> errors(
        final LogCapture capture, final String action, final String field, final int port
    ) {
        return capture.action(action).stream()
            .filter(event -> "ERROR".equals(event.get("log.level")))
            .filter(event -> Integer.valueOf(port).equals(event.get(field)))
            .collect(Collectors.toList());
    }
}
