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
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import org.eclipse.jetty.http.HttpFields;
import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.http.MetaData;
import org.eclipse.jetty.http3.frames.SettingsFrame;
import org.hamcrest.MatcherAssert;
import org.hamcrest.Matchers;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * {@link Http3Server} over real QUIC: Jetty's HTTP/3 client against the server, with a
 * slice that echoes what it received.
 *
 * <p>This test was disabled with "no quiche binding implementation found". The binding
 * was there; what failed was the client: it used {@code Transport.TCP_IP} (HTTP/3 over a
 * TCP connection, refused by the UDP listener) and had no QUIC transport on the test
 * classpath. The same message is what the Alpine image printed: its libquiche needs
 * glibc and libstdc++.</p>
 *
 * @since 0.31
 */
@SuppressWarnings("PMD.TooManyMethods")
@Timeout(value = 2L, unit = TimeUnit.MINUTES)
final class Http3ServerTest {

    /**
     * Flow-control window of a stream in these tests: what a client may send before the
     * server reads, and what the server may send before a client reads. Shrunk from
     * Jetty's defaults (16 MiB and 8 MiB) so that the held bodies stay small.
     */
    private static final long WINDOW = 1024L * 1024L;

    /**
     * Multi-MB body size.
     */
    private static final int LARGE = 5 * 1024 * 1024 + 17;

    /**
     * Test slice.
     */
    private EchoSlice slice;

    /**
     * Server.
     */
    private Http3Server server;

    /**
     * Server port.
     */
    private int port;

    /**
     * Client.
     */
    private Http3TestClient client;

    @BeforeEach
    void init() throws Exception {
        final int port = Http3TestClient.freePort();
        this.port = port;
        this.slice = new EchoSlice();
        this.server = new Http3Server(this.slice, port, Http3TestClient.serverTls());
        this.server.receiveWindow(Http3ServerTest.WINDOW);
        this.server.start();
        this.client = Http3TestClient.connect(port);
    }

    @AfterEach
    void stop() throws Exception {
        this.slice.release();
        this.client.close();
        this.server.stop();
    }

    @Test
    void passesPathWithRawQueryString() throws Exception {
        MatcherAssert.assertThat(
            this.client.send("GET", "/echo/a%20b?x=1&y=%2F&z").header("X-Echo-Target"),
            new IsEqual<>("/echo/a%20b?x=1&y=%2F&z")
        );
    }

    @Test
    void hostComesFromAuthority() throws Exception {
        final Http3TestClient.Reply reply = this.client.send("GET", "/echo");
        MatcherAssert.assertThat(
            "Host is the :authority",
            reply.header("X-Echo-Host"),
            Matchers.startsWith("127.0.0.1:")
        );
        MatcherAssert.assertThat(
            "no pseudo-header reaches the slice",
            reply.header("X-Echo-Pseudo"),
            new IsEqual<>("0")
        );
    }

    @Test
    void refusesAuthorityThatDiffersFromHost() throws Exception {
        MatcherAssert.assertThat(
            this.client.send(
                this.client.request(
                    "GET", "/echo", HttpFields.build().put("Host", "other.example")
                ),
                null
            ).status(),
            new IsEqual<>(400)
        );
    }

    @Test
    void headAnswerHasNoBody() throws Exception {
        final Http3TestClient.Reply reply = this.client.send(
            this.client.request("HEAD", "/large?size=4096", HttpFields.EMPTY), null
        );
        MatcherAssert.assertThat("status", reply.status(), new IsEqual<>(200));
        MatcherAssert.assertThat(
            "Content-Length of the GET", reply.header("Content-Length"), new IsEqual<>("4096")
        );
        MatcherAssert.assertThat("no body", reply.body().length, new IsEqual<>(0));
    }

    @Test
    void sliceSeesHead() throws Exception {
        MatcherAssert.assertThat(
            this.client.send(this.client.request("HEAD", "/echo", HttpFields.EMPTY), null)
                .header("X-Echo-Method"),
            new IsEqual<>("HEAD")
        );
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1024, Http3ServerTest.LARGE})
    void putBodyArrivesByteForByte(final int size) throws Exception {
        final byte[] body = EchoSlice.generate(size);
        final Http3TestClient.Reply reply = this.client.send(
            this.client.request(
                "PUT", "/upload", HttpFields.build().put("Content-Length", String.valueOf(size))
            ),
            body
        );
        MatcherAssert.assertThat("status", reply.status(), new IsEqual<>(200));
        MatcherAssert.assertThat(
            "the slice got the bytes", EchoSlice.sha256(reply.body()),
            new IsEqual<>(EchoSlice.sha256(body))
        );
        MatcherAssert.assertThat(
            "Content-Length of the answer", reply.header("Content-Length"),
            new IsEqual<>(String.valueOf(size))
        );
    }

    @Test
    void postBodyWithoutContentLengthArrives() throws Exception {
        final byte[] body = "{\"q\":\"pantera\"}".getBytes(StandardCharsets.UTF_8);
        final Http3TestClient.Reply reply = this.client.send(
            this.client.request("POST", "/search", HttpFields.EMPTY), body
        );
        MatcherAssert.assertThat("method", reply.header("X-Echo-Method"), new IsEqual<>("POST"));
        MatcherAssert.assertThat("body", reply.body(), new IsEqual<>(body));
    }

    @Test
    void ignoresTrailers() throws Exception {
        final byte[] body = "with trailer".getBytes(StandardCharsets.UTF_8);
        final Http3TestClient.Exchange exchange = this.client.open(
            this.client.request("PUT", "/upload", HttpFields.EMPTY), false
        );
        exchange.resume();
        exchange.uploadWithTrailer(body, HttpFields.build().put("X-Checksum", "abc"));
        MatcherAssert.assertThat(
            exchange.reply().get(Http3TestClient.TIMEOUT, TimeUnit.SECONDS).body(),
            new IsEqual<>(body)
        );
    }

    @Test
    void answersContinueWhenExpected() throws Exception {
        final Http3TestClient.Reply reply = this.client.send(
            this.client.request(
                "PUT", "/upload", HttpFields.build().put("Expect", "100-continue")
            ),
            new byte[] {1, 2, 3}
        );
        MatcherAssert.assertThat("interim", reply.interim(), Matchers.contains(100));
        MatcherAssert.assertThat("final", reply.status(), new IsEqual<>(200));
    }

    @Test
    void passesNotFoundOfTheSlice() throws Exception {
        MatcherAssert.assertThat(
            this.client.send("GET", "/missing").status(), new IsEqual<>(404)
        );
    }

    @Test
    void slicesThatThrowAnswer500() throws Exception {
        MatcherAssert.assertThat(this.client.send("GET", "/throw").status(), new IsEqual<>(500));
    }

    @Test
    void failedFutureAnswers500() throws Exception {
        MatcherAssert.assertThat(this.client.send("GET", "/fail").status(), new IsEqual<>(500));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/no-content", "/not-modified"})
    void bodylessStatusesSendNoBody(final String path) throws Exception {
        MatcherAssert.assertThat(this.client.send("GET", path).body().length, new IsEqual<>(0));
    }

    @Test
    void failedBodyOfAHeadAnswerIsLogged() throws Exception {
        try (LogCapture capture = LogCapture.of(Http3Exchange.LOGGER)) {
            MatcherAssert.assertThat(
                "status", this.client.send("HEAD", "/broken").status(), new IsEqual<>(200)
            );
            final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5L);
            while (capture.action("response_stream").isEmpty() && System.nanoTime() < deadline) {
                Thread.sleep(50L);
            }
            MatcherAssert.assertThat(
                "record",
                String.valueOf(capture.action("response_stream")),
                Matchers.containsString("broken body")
            );
        }
    }

    @Test
    void repeatedResponseHeaderIsSentOnceWithItsLastValue() throws Exception {
        final Http3TestClient.Reply reply = this.client.send("GET", "/twice");
        MatcherAssert.assertThat(
            "Content-Length", reply.fields().getValuesList(HttpHeader.CONTENT_LENGTH),
            Matchers.contains("5")
        );
        MatcherAssert.assertThat(
            "other header", reply.fields().getValuesList("X-Echo-Twice"),
            Matchers.contains("second")
        );
    }

    @Test
    void advertisesNoQpackDynamicTable() throws Exception {
        // Jetty 12.1.15 can lose the client's unidirectional streams (control, QPACK)
        // when they arrive while the connection starts. A request head that refers
        // to the client's dynamic table then waits forever, and so does every later
        // request of the connection. Without a dynamic table every head stands alone.
        final Map<Long, Long> settings = this.client.settings();
        MatcherAssert.assertThat(
            "table capacity", settings.getOrDefault(SettingsFrame.MAX_TABLE_CAPACITY, 0L),
            new IsEqual<>(0L)
        );
        MatcherAssert.assertThat(
            "blocked streams", settings.getOrDefault(SettingsFrame.MAX_BLOCKED_STREAMS, 0L),
            new IsEqual<>(0L)
        );
    }

    @Test
    void answersHealthCheck() throws Exception {
        final Http3TestClient.Reply reply = this.client.send("GET", "/.health");
        MatcherAssert.assertThat("status", reply.status(), new IsEqual<>(200));
        MatcherAssert.assertThat(
            "body", new String(reply.body(), StandardCharsets.UTF_8),
            new IsEqual<>("{\"status\":\"ok\"}")
        );
    }

    @Test
    void refusesUnknownMethodWith405() throws Exception {
        final Http3TestClient.Reply reply = this.client.send(
            this.client.request("BREW", "/echo", HttpFields.EMPTY), null
        );
        MatcherAssert.assertThat("status", reply.status(), new IsEqual<>(405));
        MatcherAssert.assertThat("Allow", reply.header("Allow"), Matchers.containsString("PUT"));
    }

    @Test
    void refusesUnreadableTargetWith400() throws Exception {
        MatcherAssert.assertThat(
            this.client.send("GET", "/bad<path>").status(), new IsEqual<>(400)
        );
    }

    @Test
    void refusesTwoHostHeadersWith400() throws Exception {
        MatcherAssert.assertThat(
            this.client.send(
                this.client.request(
                    "GET", "/echo",
                    HttpFields.build().add("Host", "a.example").add("Host", "b.example")
                ),
                null
            ).status(),
            new IsEqual<>(400)
        );
    }

    @Test
    void refusesBodyThatDoesNotMatchContentLength() throws Exception {
        MatcherAssert.assertThat(
            this.client.send(
                this.client.request("PUT", "/upload", HttpFields.build().put("Content-Length", "10")),
                new byte[] {1, 2, 3}
            ).status(),
            new IsEqual<>(400)
        );
    }

    @Test
    void refusesDeclaredBodyOverTheLimitBeforeReadingIt() throws Exception {
        final long declared = 11L * 1024L * 1024L * 1024L;
        final Http3TestClient.Exchange exchange = this.client.open(
            this.client.request(
                "PUT", "/upload",
                HttpFields.build().put("Content-Length", String.valueOf(declared))
            ),
            false
        );
        exchange.resume();
        MatcherAssert.assertThat(
            exchange.reply().get(Http3TestClient.TIMEOUT, TimeUnit.SECONDS).status(),
            new IsEqual<>(413)
        );
    }

    @Test
    void servesConcurrentStreamsOfOneConnection() throws Exception {
        final List<Http3TestClient.Exchange> exchanges = new ArrayList<>(16);
        final List<byte[]> bodies = new ArrayList<>(16);
        for (int idx = 0; idx < 16; idx += 1) {
            final byte[] body = EchoSlice.generate(256 * 1024 + idx);
            bodies.add(body);
            exchanges.add(
                this.client.start(this.client.request("PUT", "/s/" + idx, HttpFields.EMPTY), body)
            );
        }
        final List<String> got = new ArrayList<>(16);
        final List<String> expected = new ArrayList<>(16);
        for (int idx = 0; idx < 16; idx += 1) {
            final Http3TestClient.Reply reply = exchanges.get(idx).reply()
                .get(Http3TestClient.TIMEOUT, TimeUnit.SECONDS);
            got.add(reply.header("X-Echo-Target") + " " + EchoSlice.sha256(reply.body()));
            expected.add("/s/" + idx + " " + EchoSlice.sha256(bodies.get(idx)));
        }
        MatcherAssert.assertThat(got, new IsEqual<>(expected));
    }

    @Test
    void servesMoreRequestsThanItsConcurrentStreamCapInTurn() throws Exception {
        // At most Http3Server.STREAMS requests are open at once, and the cap is raised as
        // they end: a long-lived connection is not cut off after that many.
        int ok = 0;
        for (int idx = 0; idx < Http3Server.STREAMS + 50L; idx += 1) {
            if (this.client.send("GET", "/echo/" + idx).status() == 200) {
                ok += 1;
            }
        }
        MatcherAssert.assertThat(ok, new IsEqual<>((int) Http3Server.STREAMS + 50));
    }

    @Test
    void streamPastTheConcurrentStreamCapIsRefusedWhileTheCapIsHeld() throws Exception {
        // The listener lets a client open Http3Server.STREAMS request streams at once
        // (QUIC initial_max_streams_bidi); quiche refuses the client one more stream.
        final List<Http3TestClient.Exchange> held = new ArrayList<>();
        for (long idx = 0L; idx < Http3Server.STREAMS; idx += 1L) {
            held.add(
                this.client.start(this.client.request("GET", "/hold", HttpFields.EMPTY), null)
            );
        }
        final long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(Http3TestClient.TIMEOUT);
        while (this.slice.arrived() < Http3Server.STREAMS && System.nanoTime() < until) {
            Thread.sleep(10L);
        }
        String refusal = "not refused";
        try {
            this.client.start(this.client.request("GET", "/echo/past", HttpFields.EMPTY), null);
        } catch (final ExecutionException ex) {
            Throwable cause = ex;
            while (cause.getCause() != null) {
                cause = cause.getCause();
            }
            refusal = cause.getMessage();
        }
        MatcherAssert.assertThat(
            "one stream past the cap is refused and does not reach the slice",
            refusal.contains("QUICHE_ERR_STREAM_LIMIT") + " " + this.slice.arrived(),
            new IsEqual<>("true " + Http3Server.STREAMS)
        );
        this.slice.release();
        int ok = 0;
        for (final Http3TestClient.Exchange exchange : held) {
            if (exchange.reply().get(Http3TestClient.TIMEOUT, TimeUnit.SECONDS).status() == 200) {
                ok += 1;
            }
        }
        MatcherAssert.assertThat(
            "the streams that held the cap are served", ok,
            new IsEqual<>((int) Http3Server.STREAMS)
        );
    }

    @Test
    void streamsLargeResponse() throws Exception {
        final int size = 32 * 1024 * 1024 + 5;
        final Http3TestClient.Reply reply = this.client.send("GET", "/large?size=" + size);
        MatcherAssert.assertThat(
            "Content-Length", reply.header("Content-Length"), new IsEqual<>(String.valueOf(size))
        );
        MatcherAssert.assertThat(
            "bytes", EchoSlice.sha256(reply.body()),
            new IsEqual<>(EchoSlice.sha256(EchoSlice.generate(size)))
        );
    }

    @Test
    void slowReaderHoldsTheResponseBodyBack() throws Exception {
        final int size = 8 * 1024 * 1024;
        final Http3TestClient.Reply reply;
        final long held;
        try (Http3TestClient small = Http3TestClient.connect(this.port, Http3ServerTest.WINDOW)) {
            final Http3TestClient.Exchange exchange = small.open(
                small.request("GET", "/large?size=" + size, HttpFields.EMPTY), true
            );
            exchange.head().get(Http3TestClient.TIMEOUT, TimeUnit.SECONDS);
            held = Http3ServerTest.settle(this.slice::produced);
            exchange.resume();
            reply = exchange.reply().get(Http3TestClient.TIMEOUT, TimeUnit.SECONDS);
        }
        MatcherAssert.assertThat(
            "the body is produced only as the client reads it", held,
            Matchers.lessThan((long) size / 2)
        );
        MatcherAssert.assertThat("whole body", reply.body().length, new IsEqual<>(size));
    }

    @Test
    void sliceThatDoesNotReadHoldsTheUploadBack() throws Exception {
        final int size = 4 * 1024 * 1024;
        final byte[] body = EchoSlice.generate(size);
        final Http3TestClient.Exchange exchange = this.client.open(
            this.client.request(
                "PUT", "/hold", HttpFields.build().put("Content-Length", String.valueOf(size))
            ),
            false
        );
        exchange.resume();
        exchange.upload(ByteBuffer.wrap(body), 0L);
        final long held = Http3ServerTest.settle(exchange::sent);
        this.slice.release();
        final Http3TestClient.Reply reply = exchange.reply()
            .get(Http3TestClient.TIMEOUT, TimeUnit.SECONDS);
        MatcherAssert.assertThat(
            "the client cannot send more than the stream window while nothing is read", held,
            Matchers.lessThanOrEqualTo(Http3ServerTest.WINDOW)
        );
        MatcherAssert.assertThat(
            "the whole body arrives once read", reply.header("X-Echo-Sha256"),
            new IsEqual<>(EchoSlice.sha256(body))
        );
    }

    @Test
    void bodyLeftUnreadWhenTheSliceAnswersFailsItsRead() throws Exception {
        final Http3TestClient.Exchange exchange = this.client.open(
            this.client.request(
                "PUT", "/early", HttpFields.build().put("Content-Length", "8388608")
            ),
            false
        );
        exchange.resume();
        exchange.upload(ByteBuffer.wrap(EchoSlice.generate(8 * 1024 * 1024)), 1024L * 1024L);
        MatcherAssert.assertThat(
            "answered",
            exchange.reply().get(Http3TestClient.TIMEOUT, TimeUnit.SECONDS).status(),
            new IsEqual<>(200)
        );
        MatcherAssert.assertThat(
            "the read ends with the refusal",
            String.valueOf(
                this.slice.outcome().get(5L, TimeUnit.SECONDS)
            ),
            new IsEqual<>("java.io.IOException: request body refused after the response")
        );
    }

    @Test
    void clientResetStopsTheSliceRead() throws Exception {
        final Http3TestClient.Exchange exchange = this.client.open(
            this.client.request(
                "PUT", "/consume", HttpFields.build().put("Content-Length", "8388608")
            ),
            false
        );
        exchange.upload(ByteBuffer.wrap(EchoSlice.generate(8 * 1024 * 1024)), 1024L * 1024L);
        Http3ServerTest.settle(exchange::sent);
        exchange.reset();
        MatcherAssert.assertThat(
            this.slice.outcome().get(Http3TestClient.TIMEOUT, TimeUnit.SECONDS),
            Matchers.notNullValue()
        );
    }

    /**
     * Wait until a counter stops moving for a second, and return its value.
     * @param counter Counter
     * @return Value it settled at
     * @throws InterruptedException When interrupted
     */
    static long settle(final LongSupplier counter) throws InterruptedException {
        long last = -1L;
        int still = 0;
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(Http3TestClient.TIMEOUT);
        while (still < 10 && System.nanoTime() < deadline) {
            Thread.sleep(100L);
            final long now = counter.getAsLong();
            if (now == last) {
                still += 1;
            } else {
                still = 0;
                last = now;
            }
        }
        return last;
    }
}
