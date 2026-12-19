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
package com.auto1.pantera.vertx;

import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.Slice;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpConnection;
import io.vertx.core.http.Http2Settings;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerOptions;
import io.vertx.core.http.HttpVersion;
import io.vertx.core.http.PoolOptions;
import io.vertx.reactivex.core.Vertx;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * An answer given while the request body is still unread, over a raw HTTP/1.1
 * socket. The server has not read the body to its end, so the next bytes on the
 * connection are the rest of that body, not a request: the answer carries
 * {@code Connection: close} and the server closes the connection after it. A body
 * the server read to its end keeps the connection open for the next request, and
 * HTTP/2, which has no such header and resets only the stream, keeps its connection.
 *
 * @since 2.2.21
 */
final class VertxSliceServerUnreadBodyTest {

    /**
     * Host of the server under test.
     */
    private static final String HOST = "127.0.0.1";

    /**
     * Request-size limit of the server under test.
     */
    private static final long LIMIT = 8L * 1024 * 1024;

    /**
     * Declared length of a large body: streamed (above the buffer threshold) and
     * within the request-size limit.
     */
    private static final int LARGE = 4 * 1024 * 1024;

    /**
     * Bytes of a large body the client sends before it reads the answer.
     */
    private static final int SENT = 64 * 1024;

    /**
     * How long the client waits for an answer or for the end of the connection.
     * The server closes within milliseconds; the bound turns a connection left
     * open into a failed test.
     */
    private static final int WAIT_MS = 10_000;

    /**
     * Vert.x instance.
     */
    private Vertx vertx;

    /**
     * Server under test.
     */
    private VertxSliceServer server;

    /**
     * Port of the server.
     */
    private int port;

    @BeforeEach
    void setUp() {
        this.vertx = Vertx.vertx();
        this.server = new VertxSliceServer(
            this.vertx,
            VertxSliceServerUnreadBodyTest.slice(),
            // The options of the server Pantera starts, on the loopback address.
            new HttpServerOptions()
                .setPort(0)
                .setHost(VertxSliceServerUnreadBodyTest.HOST)
                .setIdleTimeout(60)
                .setInitialSettings(new Http2Settings().setInitialWindowSize(16 * 1024 * 1024))
                .setHttp2ConnectionWindowSize(128 * 1024 * 1024)
                .setCompressionSupported(true)
                .setCompressionLevel(1),
            Duration.ZERO,
            () -> VertxSliceServerUnreadBodyTest.LIMIT
        );
        // Ephemeral port, read back from start(): probing then binding races.
        this.port = this.server.start();
    }

    @AfterEach
    void tearDown() {
        this.server.close();
        this.vertx.close();
    }

    @Test
    @Timeout(60)
    void answerBeforeTheDeclaredBodyIsReadClosesTheConnection() throws Exception {
        try (Socket socket = this.socket()) {
            final OutputStream out = socket.getOutputStream();
            out.write(VertxSliceServerUnreadBodyTest.head("/repo/refuse", LARGE));
            out.write(new byte[SENT]);
            out.flush();
            final InputStream in = new BufferedInputStream(socket.getInputStream());
            final Answer answer = Answer.read(in);
            MatcherAssert.assertThat(
                "the slice refused the body before reading it", answer.status, new IsEqual<>(413)
            );
            MatcherAssert.assertThat(
                "the answer says that the connection closes",
                answer.header("connection"), new IsEqual<>("close")
            );
            MatcherAssert.assertThat(
                "the server closes the connection after the answer: the rest of the body"
                    + " is never read as a request",
                VertxSliceServerUnreadBodyTest.closed(in), new IsEqual<>(true)
            );
        }
    }

    @Test
    @Timeout(60)
    void answerBeforeAChunkedBodyIsReadClosesTheConnection() throws Exception {
        try (Socket socket = this.socket()) {
            final OutputStream out = socket.getOutputStream();
            out.write(
                String.join(
                    "\r\n",
                    "PUT /repo/refuse HTTP/1.1",
                    "Host: localhost",
                    "Transfer-Encoding: chunked",
                    "",
                    "400",
                    ""
                ).getBytes(StandardCharsets.US_ASCII)
            );
            out.write(new byte[0x400]);
            out.write("\r\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();
            final InputStream in = new BufferedInputStream(socket.getInputStream());
            final Answer answer = Answer.read(in);
            MatcherAssert.assertThat(
                "the slice refused the body before reading it", answer.status, new IsEqual<>(413)
            );
            MatcherAssert.assertThat(
                "the answer says that the connection closes",
                answer.header("connection"), new IsEqual<>("close")
            );
            MatcherAssert.assertThat(
                "the server closes the connection after the answer",
                VertxSliceServerUnreadBodyTest.closed(in), new IsEqual<>(true)
            );
        }
    }

    @Test
    @Timeout(60)
    void declaredBodyAboveTheLimitClosesTheConnection() throws Exception {
        try (Socket socket = this.socket()) {
            final OutputStream out = socket.getOutputStream();
            out.write(VertxSliceServerUnreadBodyTest.head("/repo/read", (int) LIMIT * 2));
            out.write(new byte[SENT]);
            out.flush();
            final InputStream in = new BufferedInputStream(socket.getInputStream());
            final Answer answer = Answer.read(in);
            MatcherAssert.assertThat(
                "the server refused the declared body", answer.status, new IsEqual<>(413)
            );
            MatcherAssert.assertThat(
                "the answer says that the connection closes",
                answer.header("connection"), new IsEqual<>("close")
            );
            MatcherAssert.assertThat(
                "the server closes the connection after the answer",
                VertxSliceServerUnreadBodyTest.closed(in), new IsEqual<>(true)
            );
        }
    }

    @Test
    @Timeout(60)
    void streamedBodyReadToItsEndKeepsTheConnection() throws Exception {
        try (Socket socket = this.socket()) {
            final OutputStream out = socket.getOutputStream();
            out.write(VertxSliceServerUnreadBodyTest.head("/repo/read", LARGE));
            out.write(new byte[LARGE]);
            out.flush();
            final InputStream in = new BufferedInputStream(socket.getInputStream());
            final Answer answer = Answer.read(in);
            MatcherAssert.assertThat(
                "the slice read the whole body", answer.body, new IsEqual<>(Integer.toString(LARGE))
            );
            MatcherAssert.assertThat(
                "the answer keeps the connection",
                answer.header("connection"), new IsEqual<>(null)
            );
            out.write(VertxSliceServerUnreadBodyTest.get("/repo/next"));
            out.flush();
            MatcherAssert.assertThat(
                "the next request on the connection gets its own answer",
                Answer.read(in).body, new IsEqual<>("next")
            );
        }
    }

    @Test
    @Timeout(60)
    void bufferedBodyAnsweredUnreadKeepsTheConnection() throws Exception {
        try (Socket socket = this.socket()) {
            final OutputStream out = socket.getOutputStream();
            out.write(VertxSliceServerUnreadBodyTest.head("/repo/refuse", 100));
            out.write(new byte[100]);
            out.flush();
            final InputStream in = new BufferedInputStream(socket.getInputStream());
            final Answer answer = Answer.read(in);
            MatcherAssert.assertThat(
                "the slice refused the body", answer.status, new IsEqual<>(413)
            );
            MatcherAssert.assertThat(
                "the server had read the small body before the slice: the connection stays",
                answer.header("connection"), new IsEqual<>(null)
            );
            out.write(VertxSliceServerUnreadBodyTest.get("/repo/next"));
            out.flush();
            MatcherAssert.assertThat(
                "the next request on the connection gets its own answer",
                Answer.read(in).body, new IsEqual<>("next")
            );
        }
    }

    @Test
    @Timeout(60)
    void answerBeforeTheBodyIsReadKeepsAnHttp2Connection() throws Exception {
        final HttpClient h2 = this.vertx.getDelegate().createHttpClient(
            new HttpClientOptions()
                .setProtocolVersion(HttpVersion.HTTP_2)
                .setHttp2ClearTextUpgrade(false),
            new PoolOptions().setHttp2MaxSize(1)
        );
        final Set<HttpConnection> conns = ConcurrentHashMap.newKeySet();
        final AtomicBoolean closed = new AtomicBoolean();
        h2.connectionHandler(
            conn -> {
                conns.add(conn);
                conn.closeHandler(ignored -> closed.set(true));
            }
        );
        try {
            final Map<String, String> refused = VertxSliceServerUnreadBodyTest.h2Put(
                h2, this.port, "/repo/refuse", LARGE
            );
            MatcherAssert.assertThat(
                "the slice refused the body before reading it",
                refused.get(":status"), new IsEqual<>("413")
            );
            MatcherAssert.assertThat(
                "an HTTP/2 answer has no Connection header",
                refused.get("connection"), new IsEqual<>(null)
            );
            final Map<String, String> next = VertxSliceServerUnreadBodyTest.h2Put(
                h2, this.port, "/repo/read", 100
            );
            MatcherAssert.assertThat(
                "the next request on the same client is answered",
                next.get(":status"), new IsEqual<>("201")
            );
            MatcherAssert.assertThat(
                "over the one connection, which was not closed",
                closed.get() || conns.size() != 1, new IsEqual<>(false)
            );
        } finally {
            h2.close();
        }
    }

    /**
     * A socket to the server.
     * @return Socket
     * @throws IOException On error
     */
    private Socket socket() throws IOException {
        final Socket socket = new Socket(VertxSliceServerUnreadBodyTest.HOST, this.port);
        socket.setSoTimeout(VertxSliceServerUnreadBodyTest.WAIT_MS);
        return socket;
    }

    /**
     * The slice under test: {@code /repo/refuse} answers 413 without reading the
     * body, as a slice that refuses a declared size does; {@code /repo/read} reads
     * the body and answers 201 with its length; anything else answers 200 with the
     * last path segment.
     * @return Slice
     */
    private static Slice slice() {
        return (line, headers, body) -> {
            final String path = line.uri().getPath();
            final CompletableFuture<com.auto1.pantera.http.Response> res;
            if ("/repo/refuse".equals(path)) {
                res = CompletableFuture.completedFuture(
                    ResponseBuilder.payloadTooLarge().textBody("too large").build()
                );
            } else if ("/repo/read".equals(path)) {
                res = body.asBytesFuture().thenApply(
                    bytes -> ResponseBuilder.created()
                        .textBody(Integer.toString(bytes.length)).build()
                );
            } else {
                res = CompletableFuture.completedFuture(
                    ResponseBuilder.ok().textBody(path.substring(path.lastIndexOf('/') + 1))
                        .build()
                );
            }
            return res;
        };
    }

    /**
     * Head of a {@code PUT} that declares a body.
     * @param path Path
     * @param length Declared length
     * @return Bytes
     */
    private static byte[] head(final String path, final int length) {
        return String.join(
            "\r\n",
            "PUT " + path + " HTTP/1.1",
            "Host: localhost",
            "Content-Length: " + length,
            "",
            ""
        ).getBytes(StandardCharsets.US_ASCII);
    }

    /**
     * A {@code GET}.
     * @param path Path
     * @return Bytes
     */
    private static byte[] get(final String path) {
        return String.join("\r\n", "GET " + path + " HTTP/1.1", "Host: localhost", "", "")
            .getBytes(StandardCharsets.US_ASCII);
    }

    /**
     * Whether the server closed the connection: the stream ends, or the
     * connection is reset (the server closed it with bytes of the body unread).
     * @param in Stream after an answer
     * @return False when the connection is still open after the wait
     * @throws IOException On another error
     */
    private static boolean closed(final InputStream in) throws IOException {
        boolean res;
        try {
            res = in.read() == -1;
        } catch (final SocketTimeoutException ex) {
            res = false;
        } catch (final SocketException ex) {
            res = true;
        }
        return res;
    }

    /**
     * Send a {@code PUT} over HTTP/2.
     * @param h2 Client
     * @param port Port
     * @param path Path
     * @param size Body size
     * @return Pseudo-header {@code :status} and the headers of the answer
     * @throws Exception On error
     */
    private static Map<String, String> h2Put(
        final HttpClient h2, final int port, final String path, final int size
    ) throws Exception {
        return h2.request(HttpMethod.PUT, port, VertxSliceServerUnreadBodyTest.HOST, path)
            .compose(
                req -> req.putHeader("Content-Length", Integer.toString(size))
                    .send(io.vertx.core.buffer.Buffer.buffer(new byte[size]))
            )
            .compose(
                rsp -> rsp.body().map(
                    ignored -> {
                        final Map<String, String> res = new HashMap<>();
                        rsp.headers().forEach(
                            hdr -> res.put(hdr.getKey().toLowerCase(Locale.ROOT), hdr.getValue())
                        );
                        res.put(":status", Integer.toString(rsp.statusCode()));
                        return res;
                    }
                )
            )
            .toCompletionStage().toCompletableFuture()
            .get(VertxSliceServerUnreadBodyTest.WAIT_MS, TimeUnit.MILLISECONDS);
    }

    /**
     * An HTTP/1.1 answer read from a socket: status, headers (names in lower
     * case) and a body of the declared length.
     *
     * @since 2.2.21
     */
    private static final class Answer {

        /**
         * Status.
         */
        private final int status;

        /**
         * Headers, by lower-case name.
         */
        private final Map<String, String> headers;

        /**
         * Body.
         */
        private final String body;

        /**
         * Ctor.
         * @param status Status
         * @param headers Headers
         * @param body Body
         */
        private Answer(final int status, final Map<String, String> headers, final String body) {
            this.status = status;
            this.headers = headers;
            this.body = body;
        }

        /**
         * A header.
         * @param name Lower-case name
         * @return Value, null when absent
         */
        String header(final String name) {
            return this.headers.get(name);
        }

        /**
         * Read one answer.
         * @param in Stream
         * @return Answer
         * @throws IOException On error
         */
        static Answer read(final InputStream in) throws IOException {
            final String status = Answer.line(in);
            final Map<String, String> headers = new HashMap<>();
            String line = Answer.line(in);
            while (!line.isEmpty()) {
                final int colon = line.indexOf(':');
                headers.put(
                    line.substring(0, colon).trim().toLowerCase(Locale.ROOT),
                    line.substring(colon + 1).trim()
                );
                line = Answer.line(in);
            }
            final int length = Integer.parseInt(headers.getOrDefault("content-length", "0"));
            final byte[] body = in.readNBytes(length);
            return new Answer(
                Integer.parseInt(status.split(" ")[1]), headers,
                new String(body, StandardCharsets.UTF_8)
            );
        }

        /**
         * Read one line ending with CRLF.
         * @param in Stream
         * @return Line without its end
         * @throws IOException On error, or when the stream ends first
         */
        private static String line(final InputStream in) throws IOException {
            final ByteArrayOutputStream buf = new ByteArrayOutputStream();
            int prev = -1;
            int cur = in.read();
            while (cur != -1 && !(prev == '\r' && cur == '\n')) {
                buf.write(cur);
                prev = cur;
                cur = in.read();
            }
            if (cur == -1) {
                throw new IOException("The connection ended inside the answer");
            }
            final byte[] bytes = buf.toByteArray();
            return new String(bytes, 0, bytes.length - 1, StandardCharsets.US_ASCII);
        }
    }
}
