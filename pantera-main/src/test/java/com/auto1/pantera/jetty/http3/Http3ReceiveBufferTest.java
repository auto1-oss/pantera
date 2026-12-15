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
package com.auto1.pantera.jetty.http3;

import java.net.StandardSocketOptions;
import java.nio.channels.DatagramChannel;
import java.util.concurrent.TimeUnit;
import org.hamcrest.MatcherAssert;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * {@link Http3Server} asks for a UDP receive buffer larger than the system's default,
 * so that a burst of packets from many connections waits in the buffer instead of
 * being dropped before quiche reads it.
 *
 * @since 2.2.21
 */
@Timeout(value = 1L, unit = TimeUnit.MINUTES)
final class Http3ReceiveBufferTest {

    @Test
    void asksForMoreThanTheSystemDefault() throws Exception {
        final int system;
        try (DatagramChannel plain = DatagramChannel.open()) {
            system = plain.getOption(StandardSocketOptions.SO_RCVBUF);
        }
        final Http3Server server = new Http3Server(
            new EchoSlice(), Http3TestClient.freePort(), Http3TestClient.serverTls()
        );
        server.start();
        try {
            MatcherAssert.assertThat(
                "receive buffer of the listener, in bytes",
                server.receiveBuffer(), Matchers.greaterThan(system)
            );
        } finally {
            server.stop();
        }
    }
}
