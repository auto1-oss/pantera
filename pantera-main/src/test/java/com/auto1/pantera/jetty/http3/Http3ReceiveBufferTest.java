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

import com.auto1.pantera.LogCapture;
import java.net.StandardSocketOptions;
import java.nio.channels.DatagramChannel;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.hamcrest.MatcherAssert;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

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

    @ParameterizedTest
    @ValueSource(strings = {"0", "1048576", "7340032", "2147483647", " 4194304 "})
    void acceptsZeroOrBytesSilently(final String value) {
        try (LogCapture logs = LogCapture.of(Http3Exchange.LOGGER)) {
            MatcherAssert.assertThat(
                Http3Server.receiveBuffer(value),
                Matchers.equalTo(Integer.parseInt(value.trim()))
            );
            MatcherAssert.assertThat(logs.action("http3_receive_buffer"), Matchers.empty());
        }
    }

    @Test
    void unsetAsksForSevenMebibytes() {
        try (LogCapture logs = LogCapture.of(Http3Exchange.LOGGER)) {
            MatcherAssert.assertThat(Http3Server.receiveBuffer(null), Matchers.equalTo(7340032));
            MatcherAssert.assertThat(logs.action("http3_receive_buffer"), Matchers.empty());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"7MiB", "2147483648", "-1", "1e6"})
    void badValueIsLoggedAndTheDefaultAskedFor(final String value) {
        try (LogCapture logs = LogCapture.of(Http3Exchange.LOGGER)) {
            MatcherAssert.assertThat(Http3Server.receiveBuffer(value), Matchers.equalTo(7340032));
            final List<Map<String, Object>> warns = logs.action("http3_receive_buffer");
            MatcherAssert.assertThat("one WARN", warns, Matchers.hasSize(1));
            MatcherAssert.assertThat(
                String.valueOf(warns.get(0).get("message")),
                Matchers.allOf(
                    Matchers.containsString("PANTERA_HTTP3_UDP_RECEIVE_BUFFER"),
                    Matchers.containsString(String.format("'%s'", value)),
                    Matchers.containsString("7340032")
                )
            );
        }
    }
}
