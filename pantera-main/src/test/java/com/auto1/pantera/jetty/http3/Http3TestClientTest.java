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

import com.auto1.pantera.http.ResponseBuilder;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A QUIC handshake that fails fails one connect: the next connect of the test client
 * tries again.
 *
 * @since 2.2.21
 */
@Timeout(value = 2, unit = TimeUnit.MINUTES)
final class Http3TestClientTest {

    @Test
    void failedHandshakeDoesNotFailTheNextConnect() throws Exception {
        try (DatagramSocket silent = new DatagramSocket(0, InetAddress.getLoopbackAddress())) {
            Assertions.assertThrows(
                TimeoutException.class,
                () -> Http3TestClient.connect(silent.getLocalPort(), 0L, 1L)
            );
        }
        final int port = Http3TestClient.freePort();
        final Http3Server server = new Http3Server(
            (line, headers, body) -> ResponseBuilder.ok().completedFuture(),
            port, Http3TestClient.serverTls()
        );
        server.start();
        try (Http3TestClient client = Http3TestClient.connect(port)) {
            MatcherAssert.assertThat(client.send("GET", "/").status(), new IsEqual<>(200));
        } finally {
            server.stop();
        }
    }
}
