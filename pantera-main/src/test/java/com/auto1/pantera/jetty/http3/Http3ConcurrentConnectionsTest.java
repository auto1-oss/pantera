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

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.eclipse.jetty.http.HttpFields;
import org.hamcrest.MatcherAssert;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Many QUIC connections transfer at once on one {@link Http3Server}, each within the
 * per-request time a client allows.
 *
 * <p>With Jetty reading every packet of every connection on one thread and handing it
 * to quiche there, ten connections each uploading 4 MiB at once had every upload time
 * out after 20 s.</p>
 *
 * @since 2.2.21
 */
@Timeout(value = 3L, unit = TimeUnit.MINUTES)
final class Http3ConcurrentConnectionsTest {

    /**
     * Connections at once.
     */
    private static final int CONNECTIONS = 10;

    /**
     * Bytes uploaded, and downloaded, by each connection: 4 MiB.
     */
    private static final int SIZE = 4 * 1024 * 1024;

    /**
     * Seconds each request may take.
     */
    private static final long DEADLINE = 20L;

    @Test
    void connectionsAtOnceAnswerInTime() throws Exception {
        final int port = Http3TestClient.freePort();
        final Http3Server server = new Http3Server(
            new EchoSlice(), port, Http3TestClient.serverTls()
        );
        server.start();
        final ConcurrentLinkedQueue<String> misses = new ConcurrentLinkedQueue<>();
        final ExecutorService pool =
            Executors.newFixedThreadPool(Http3ConcurrentConnectionsTest.CONNECTIONS);
        try {
            final byte[] body = EchoSlice.generate(Http3ConcurrentConnectionsTest.SIZE);
            final CountDownLatch start = new CountDownLatch(1);
            final List<CompletableFuture<Void>> all =
                new ArrayList<>(Http3ConcurrentConnectionsTest.CONNECTIONS);
            for (int idx = 0; idx < Http3ConcurrentConnectionsTest.CONNECTIONS; idx += 1) {
                final String name = "c" + idx;
                all.add(
                    CompletableFuture.runAsync(
                        () -> Http3ConcurrentConnectionsTest.connection(
                            port, name, start, body, misses
                        ),
                        pool
                    )
                );
            }
            start.countDown();
            CompletableFuture.allOf(all.toArray(CompletableFuture[]::new))
                .get(2L, TimeUnit.MINUTES);
        } finally {
            pool.shutdownNow();
            server.stop();
        }
        MatcherAssert.assertThat("requests over the deadline", misses, Matchers.empty());
    }

    /**
     * One connection: an upload, a download, a {@code HEAD} and a missing file.
     * @param port Server port
     * @param name Connection name
     * @param start Opened when every connection may start
     * @param body Upload
     * @param misses Requests that failed or took too long
     */
    private static void connection(
        final int port, final String name, final CountDownLatch start, final byte[] body,
        final ConcurrentLinkedQueue<String> misses
    ) {
        try {
            start.await();
            try (Http3TestClient client = Http3TestClient.connect(port)) {
                final String large = "/large?size=" + Http3ConcurrentConnectionsTest.SIZE;
                Http3ConcurrentConnectionsTest.one(
                    client, name + " PUT", "PUT", "/upload", body, 200, body.length, misses
                );
                Http3ConcurrentConnectionsTest.one(
                    client, name + " GET", "GET", large, null, 200,
                    Http3ConcurrentConnectionsTest.SIZE, misses
                );
                Http3ConcurrentConnectionsTest.one(
                    client, name + " HEAD", "HEAD", large, null, 200, 0, misses
                );
                Http3ConcurrentConnectionsTest.one(
                    client, name + " missing", "GET", "/missing", null, 404, -1, misses
                );
            }
        } catch (final Exception ex) {
            misses.add(String.format("%s connect: %s", name, ex));
        }
    }

    /**
     * One request, which must answer within the deadline.
     * @param client Client
     * @param name Request name
     * @param method Method
     * @param target Target
     * @param body Body, or null
     * @param status Status expected
     * @param length Bytes of the answer expected, or -1 for any
     * @param misses Requests that failed or took too long
     * @checkstyle ParameterNumberCheck (5 lines)
     */
    private static void one(
        final Http3TestClient client, final String name, final String method,
        final String target, final byte[] body, final int status, final int length,
        final ConcurrentLinkedQueue<String> misses
    ) {
        final long begin = System.nanoTime();
        Http3TestClient.Exchange exchange = null;
        try {
            final HttpFields fields;
            if (body == null) {
                fields = HttpFields.EMPTY;
            } else {
                fields = HttpFields.build().put("Content-Length", String.valueOf(body.length));
            }
            exchange = client.start(client.request(method, target, fields), body);
            final Http3TestClient.Reply reply = exchange.reply()
                .get(Http3ConcurrentConnectionsTest.DEADLINE, TimeUnit.SECONDS);
            if (reply.status() != status || length >= 0 && reply.body().length != length) {
                misses.add(
                    String.format(
                        "%s answered %d with %d bytes", name, reply.status(), reply.body().length
                    )
                );
            }
        } catch (final Exception ex) {
            final long sent;
            final long got;
            if (exchange == null) {
                sent = -1L;
                got = -1L;
            } else {
                sent = exchange.sent();
                got = exchange.received();
            }
            misses.add(
                String.format(
                    "%s after %d ms, %d bytes sent, %d received: %s", name,
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin), sent, got, ex
                )
            );
        }
    }
}
