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
package com.auto1.pantera.test.vertxmain;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.hamcrest.MatcherAssert;
import org.hamcrest.Matchers;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The server builder starts on other ports when one of its own, the main port or the
 * API port, was taken meanwhile, and fails at once when a port the caller chose is taken.
 * With the main port of the caller, it picks the API port, its own, anew.
 *
 * @since 2.2.21
 */
final class TestVertxMainBuilderTest {

    @TempDir
    private Path temp;

    @Test
    void picksAnotherPairWhenTheMainPortIsTaken() throws Exception {
        final long before = TestVertxMainBuilderTest.eventLoops();
        try (HeldPort held = new HeldPort()) {
            final int taken = held.port();
            final Deque<Integer> queue = new ArrayDeque<>(
                List.of(taken, TestVertxMainBuilder.freePort())
            );
            final AtomicInteger asked = new AtomicInteger();
            final TestVertxMainBuilder builder = new TestVertxMainBuilder(this.temp)
                .withPortSource(
                    () -> {
                        asked.incrementAndGet();
                        final Integer next = queue.poll();
                        return next == null ? TestVertxMainBuilder.freePort() : next;
                    }
                );
            try (TestVertxMain server = builder.build()) {
                MatcherAssert.assertThat(
                    "the server runs on another port than the taken one",
                    server.port(), Matchers.not(new IsEqual<>(taken))
                );
                TestVertxMainBuilderTest.connect(server.port());
                MatcherAssert.assertThat(
                    "the first pair was dropped and a second one picked",
                    asked.get(), Matchers.greaterThanOrEqualTo(4)
                );
            }
            TestVertxMainBuilderTest.assertHeld(taken);
            final long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(30);
            while (TestVertxMainBuilderTest.eventLoops() > before && System.nanoTime() < deadline) {
                Thread.sleep(100L);
            }
            MatcherAssert.assertThat(
                "the Vert.x instances of the failed attempt and of the server are closed",
                TestVertxMainBuilderTest.eventLoops(), Matchers.lessThanOrEqualTo(before)
            );
        }
    }

    @Test
    void failsAtOnceWhenThePortOfTheCallerIsTaken() throws Exception {
        try (HeldPort held = new HeldPort()) {
            final AtomicInteger asked = new AtomicInteger();
            final TestVertxMainBuilder builder = new TestVertxMainBuilder(this.temp)
                .withPortSource(
                    () -> {
                        asked.incrementAndGet();
                        return TestVertxMainBuilder.freePort();
                    }
                );
            Assertions.assertThrows(
                RuntimeException.class,
                () -> builder.build(held.port()),
                "a taken port of the caller fails the build"
            );
            MatcherAssert.assertThat(
                "no second attempt: the builder picked one API port only",
                asked.get(), new IsEqual<>(1)
            );
        }
    }

    @Test
    void picksAnotherPairWhenTheApiPortIsTaken() throws Exception {
        try (HeldPort held = new HeldPort()) {
            final Deque<Integer> queue = new ArrayDeque<>(
                List.of(TestVertxMainBuilder.freePort(), held.port())
            );
            final List<Integer> given = new CopyOnWriteArrayList<>();
            final TestVertxMainBuilder builder = new TestVertxMainBuilder(this.temp)
                .withPortSource(
                    () -> {
                        final Integer next = queue.poll();
                        final int port = next == null ? TestVertxMainBuilder.freePort() : next;
                        given.add(port);
                        return port;
                    }
                );
            try (TestVertxMain server = builder.build()) {
                MatcherAssert.assertThat(
                    "the pair with the taken API port was dropped and another one picked",
                    given.size(), Matchers.greaterThanOrEqualTo(4)
                );
                final int api = given.get(given.size() - 1);
                MatcherAssert.assertThat(
                    "the server runs on the ports picked last",
                    server.port(), new IsEqual<>(given.get(given.size() - 2))
                );
                MatcherAssert.assertThat(
                    "its API runs on another port than the taken one",
                    api, Matchers.not(new IsEqual<>(held.port()))
                );
                TestVertxMainBuilderTest.connect(api);
            }
            TestVertxMainBuilderTest.assertHeld(held.port());
        }
    }

    @Test
    void picksAnotherApiPortOfItsOwnWhenItIsTakenAndTheMainPortIsTheCallers() throws Exception {
        try (HeldPort held = new HeldPort()) {
            final int main = TestVertxMainBuilder.freePort();
            final Deque<Integer> queue = new ArrayDeque<>(List.of(held.port()));
            final List<Integer> given = new CopyOnWriteArrayList<>();
            final TestVertxMainBuilder builder = new TestVertxMainBuilder(this.temp)
                .withPortSource(
                    () -> {
                        final Integer next = queue.poll();
                        final int port = next == null ? TestVertxMainBuilder.freePort() : next;
                        given.add(port);
                        return port;
                    }
                );
            try (TestVertxMain server = builder.build(main)) {
                MatcherAssert.assertThat(
                    "the server runs on the main port of the caller",
                    server.port(), new IsEqual<>(main)
                );
                MatcherAssert.assertThat(
                    "the taken API port was dropped and another one picked",
                    given.size(), Matchers.greaterThanOrEqualTo(2)
                );
                final int api = given.get(given.size() - 1);
                MatcherAssert.assertThat(
                    "its API runs on another port than the taken one",
                    api, Matchers.not(new IsEqual<>(held.port()))
                );
                TestVertxMainBuilderTest.connect(api);
            }
            TestVertxMainBuilderTest.assertHeld(held.port());
        }
    }

    private static long eventLoops() {
        return Thread.getAllStackTraces().keySet().stream()
            .filter(t -> t.getName().startsWith("vert.x-eventloop-thread")).count();
    }

    private static void connect(final int port) throws IOException {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 5_000);
        }
    }

    /**
     * The failed attempt closed what it had opened and did not touch the port of
     * another program: that port still belongs to the test.
     * @param port Port
     */
    private static void assertHeld(final int port) {
        Assertions.assertThrows(
            IOException.class,
            () -> {
                try (ServerSocket other = new ServerSocket()) {
                    other.setReuseAddress(false);
                    other.bind(new InetSocketAddress(port));
                }
            },
            "the held port is still taken"
        );
    }
}
