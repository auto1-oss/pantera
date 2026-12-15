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

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.eclipse.jetty.http.HttpFields;
import org.hamcrest.MatcherAssert;
import org.hamcrest.Matchers;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * {@link Http3Server} recovers from lost packets: Jetty's HTTP/3 client over real QUIC,
 * through a relay that loses the server's datagrams for a while.
 *
 * @since 2.2.21
 */
@Timeout(value = 1L, unit = TimeUnit.MINUTES)
final class Http3PacketLossTest {

    /**
     * Seconds the upload may take. With the loss it takes about half a second; a client
     * whose retransmissions are never acknowledged waits far longer.
     */
    private static final long DEADLINE = 10L;

    /**
     * Test slice.
     */
    private EchoSlice slice;

    /**
     * Server.
     */
    private Http3Server server;

    /**
     * Relay between the client and the server.
     */
    private LossyUdpRelay relay;

    @BeforeEach
    void init() throws Exception {
        final int port = Http3TestClient.freePort();
        this.slice = new EchoSlice();
        this.server = new Http3Server(this.slice, port, Http3TestClient.serverTls());
        this.server.start();
        this.relay = new LossyUdpRelay(port);
    }

    @AfterEach
    void stop() throws Exception {
        // init() may have failed before the relay, or the server, was made: the
        // server is stopped whatever happened to the relay.
        try {
            if (this.relay != null) {
                this.relay.close();
            }
        } finally {
            if (this.server != null) {
                this.server.stop();
            }
        }
    }

    /**
     * The server's datagrams are lost for 400 ms while the client uploads, so the
     * client gets no acknowledgement and sends again data the server already has. The
     * server must acknowledge those packets too, although they make no stream read:
     * otherwise the client backs off further with every retransmission and the upload
     * waits until a timer runs out.
     *
     * <p>The loss starts once the client has the server's SETTINGS and has had 200 ms
     * to acknowledge them, so the server has nothing unacknowledged of its own in flight
     * whose retransmission would carry the acknowledgements.</p>
     * @throws Exception On error
     */
    @Test
    void acknowledgesRetransmittedData() throws Exception {
        final byte[] body = EchoSlice.generate(256 * 1024);
        try (Http3TestClient client = Http3TestClient.connect(this.relay.port())) {
            client.settings();
            Thread.sleep(200L);
            this.relay.loseReplies(Duration.ofMillis(400L));
            final Http3TestClient.Reply reply = client.start(
                client.request(
                    "PUT", "/upload",
                    HttpFields.build().put("Content-Length", String.valueOf(body.length))
                ),
                body
            ).reply().get(Http3PacketLossTest.DEADLINE, TimeUnit.SECONDS);
            MatcherAssert.assertThat("status", reply.status(), new IsEqual<>(200));
            MatcherAssert.assertThat(
                "the server got the whole body",
                reply.header("X-Echo-Length"), new IsEqual<>(String.valueOf(body.length))
            );
            MatcherAssert.assertThat(
                "the relay lost datagrams of the server", this.relay.lost(),
                Matchers.greaterThan(0)
            );
        }
    }
}
