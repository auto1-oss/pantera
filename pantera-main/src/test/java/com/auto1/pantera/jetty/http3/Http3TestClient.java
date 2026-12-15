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

import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.eclipse.jetty.http.HttpFields;
import org.eclipse.jetty.http.HttpURI;
import org.eclipse.jetty.http.HttpVersion;
import org.eclipse.jetty.http.MetaData;
import org.eclipse.jetty.http3.HTTP3ErrorCode;
import org.eclipse.jetty.http3.api.Session;
import org.eclipse.jetty.http3.api.Stream;
import org.eclipse.jetty.http3.client.HTTP3Client;
import org.eclipse.jetty.http3.client.HTTP3ClientQuicConfiguration;
import org.eclipse.jetty.http3.frames.DataFrame;
import org.eclipse.jetty.http3.frames.HeadersFrame;
import org.eclipse.jetty.http3.frames.SettingsFrame;
import org.eclipse.jetty.io.Content;
import org.eclipse.jetty.quic.quiche.client.QuicheClientQuicConfiguration;
import org.eclipse.jetty.quic.quiche.client.QuicheTransport;
import org.eclipse.jetty.util.Promise;
import org.eclipse.jetty.util.ssl.SslContextFactory;
import org.eclipse.jetty.util.ssl.SslContextFactory.Server;

/**
 * Jetty's HTTP/3 client over real QUIC (quiche), for tests of {@link Http3Server}.
 *
 * <p>One client holds one QUIC connection to {@code 127.0.0.1}; each request is a stream
 * of it. Response bodies are read with the read/release/demand cycle of the low-level
 * API.</p>
 *
 * @since 2.2.21
 */
public final class Http3TestClient implements AutoCloseable {

    /**
     * Seconds a request may take before the test fails instead of hanging
     * (system property {@code http3.test.timeout}, default 60).
     */
    public static final long TIMEOUT = Long.getLong("http3.test.timeout", 60L);

    /**
     * Seconds a QUIC handshake with a server on this machine may take. It takes
     * milliseconds; on a runner that drops local UDP each test fails here, not after
     * {@link #TIMEOUT}. A failed handshake fails only its own connect.
     */
    private static final long HANDSHAKE = 10L;

    /**
     * UDP receive buffer of the client's socket, 7 MiB, as the server asks for. Jetty's
     * client sends only when a stream reads or writes: a packet that makes neither (a
     * probe, data it already has) is not acknowledged, so a packet the client's socket
     * dropped can hold a transfer for seconds while the server backs off. A large
     * buffer keeps the client from dropping what the server sends.
     */
    private static final int RECEIVE_BUFFER = 7 * 1024 * 1024;

    /**
     * Keystore of the test server.
     */
    private static final String KEYSTORE = "src/test/resources/ssl/keystore.jks";

    /**
     * Jetty client.
     */
    private final HTTP3Client client;

    /**
     * QUIC connection.
     */
    private final Session.Client session;

    /**
     * Server port.
     */
    private final int port;

    /**
     * The SETTINGS the server sent.
     */
    private final CompletableFuture<Map<Long, Long>> settings;

    /**
     * Ctor.
     * @param client Jetty client
     * @param session QUIC connection
     * @param port Server port
     */
    private Http3TestClient(
        final HTTP3Client client, final Session.Client session, final int port,
        final CompletableFuture<Map<Long, Long>> settings
    ) {
        this.client = client;
        this.session = session;
        this.port = port;
        this.settings = settings;
    }

    /**
     * TLS of the test server: the self-signed test keystore.
     * @return Server TLS factory
     */
    public static Server serverTls() {
        final SslContextFactory.Server ssl = new SslContextFactory.Server();
        ssl.setKeyStoreType("jks");
        ssl.setKeyStorePath(Http3TestClient.KEYSTORE);
        ssl.setKeyStorePassword("secret");
        return ssl;
    }

    /**
     * A UDP port that is free now.
     * @return Port
     * @throws java.io.IOException When no socket can be opened
     */
    public static int freePort() throws java.io.IOException {
        try (java.net.DatagramSocket socket = new java.net.DatagramSocket(0)) {
            return socket.getLocalPort();
        }
    }

    /**
     * Connect to an HTTP/3 server on {@code 127.0.0.1}.
     * @param port Server UDP port
     * @return Connected client
     * @throws Exception When the QUIC handshake fails
     */
    public static Http3TestClient connect(final int port) throws Exception {
        return Http3TestClient.connect(port, 0L);
    }

    /**
     * Connect to an HTTP/3 server on {@code 127.0.0.1}.
     * @param port Server UDP port
     * @param window Bytes the server may send on a response stream before the client
     *  reads them; 0 keeps Jetty's default (8 MiB)
     * @return Connected client
     * @throws Exception When the QUIC handshake fails
     */
    public static Http3TestClient connect(final int port, final long window) throws Exception {
        return Http3TestClient.connect(port, window, Http3TestClient.HANDSHAKE);
    }

    /**
     * Connect to an HTTP/3 server on {@code 127.0.0.1}.
     * @param port Server UDP port
     * @param window Bytes the server may send on a response stream before the client
     *  reads them; 0 keeps Jetty's default (8 MiB)
     * @param handshake Seconds the QUIC handshake may take
     * @return Connected client
     * @throws Exception When the QUIC handshake fails
     */
    static Http3TestClient connect(final int port, final long window, final long handshake)
        throws Exception {
        final Path pem = Files.createTempDirectory("h3-client-pem");
        pem.toFile().deleteOnExit();
        final QuicheClientQuicConfiguration quic = HTTP3ClientQuicConfiguration.configure(
            new QuicheClientQuicConfiguration(pem)
        );
        if (window > 0L) {
            quic.setLocalBidirectionalStreamMaxData(window);
        }
        final HTTP3Client client = new HTTP3Client(quic);
        client.getClientConnector().setReceiveBufferSize(Http3TestClient.RECEIVE_BUFFER);
        client.getHTTP3Configuration().setStreamIdleTimeout(TimeUnit.SECONDS.toMillis(120L));
        final CompletableFuture<Map<Long, Long>> settings = new CompletableFuture<>();
        final Session.Client session;
        try {
            client.start();
            final CompletableFuture<Session.Client> connected = new CompletableFuture<>();
            client.connect(
                new QuicheTransport(quic),
                new SslContextFactory.Client(true),
                new InetSocketAddress("127.0.0.1", port),
                new Session.Client.Listener() {
                    @Override
                    public void onSettings(final Session session, final SettingsFrame frame) {
                        settings.complete(frame.getSettings());
                    }
                },
                Promise.Invocable.toPromise(connected)
            );
            session = connected.get(handshake, TimeUnit.SECONDS);
        } catch (final Throwable ex) {
            // Whatever failed, the client this connect started does not outlive it.
            Http3TestClient.stop(client);
            throw ex;
        }
        return new Http3TestClient(client, session, port, settings);
    }

    /**
     * The SETTINGS the server sent; a setting it left out is 0 (RFC 9114 section 7.2.4.1).
     * @return Setting values by identifier
     * @throws Exception When none arrived in time
     */
    public Map<Long, Long> settings() throws Exception {
        return this.settings.get(Http3TestClient.TIMEOUT, TimeUnit.SECONDS);
    }

    /**
     * A request to the server, with {@code :authority} {@code 127.0.0.1:port}.
     * @param method Method
     * @param target Path and query
     * @param fields Header fields
     * @return Request
     */
    public MetaData.Request request(
        final String method, final String target, final HttpFields fields
    ) {
        return new MetaData.Request(
            method,
            HttpURI.build().scheme("https").host("127.0.0.1").port(this.port).pathQuery(target),
            HttpVersion.HTTP_3,
            fields
        );
    }

    /**
     * Send a request and read the whole response.
     * @param method Method
     * @param target Path and query
     * @return Response
     * @throws Exception When the exchange fails or times out
     */
    public Reply send(final String method, final String target) throws Exception {
        return this.send(this.request(method, target, HttpFields.EMPTY), null);
    }

    /**
     * Send a request and read the whole response.
     * @param request Request head
     * @param body Request body, or null for none (the HEADERS frame ends the stream)
     * @return Response
     * @throws Exception When the exchange fails or times out
     */
    public Reply send(final MetaData.Request request, final byte[] body) throws Exception {
        return this.start(request, body).reply().get(Http3TestClient.TIMEOUT, TimeUnit.SECONDS);
    }

    /**
     * Start a request: send its head and its body, and read the response as it comes.
     * @param request Request head
     * @param body Request body, or null for none (the HEADERS frame ends the stream)
     * @return Exchange in progress
     * @throws Exception When the stream cannot be opened
     */
    public Exchange start(final MetaData.Request request, final byte[] body) throws Exception {
        final Exchange exchange = new Exchange(true);
        final CompletableFuture<Stream> opened = new CompletableFuture<>();
        this.session.newRequest(
            new HeadersFrame(request, body == null), exchange, Promise.Invocable.toPromise(opened)
        );
        final Stream stream = opened.get(Http3TestClient.TIMEOUT, TimeUnit.SECONDS);
        exchange.stream = (Stream.Client) stream;
        if (body != null) {
            exchange.upload(ByteBuffer.wrap(body), 0);
        }
        return exchange;
    }

    /**
     * Open a request stream whose body the caller sends, and whose response body is
     * read only after {@link Exchange#resume()}.
     * @param request Request head
     * @param last Whether the HEADERS frame ends the request
     * @return Exchange in progress
     * @throws Exception When the stream cannot be opened
     */
    public Exchange open(final MetaData.Request request, final boolean last) throws Exception {
        final Exchange exchange = new Exchange(false);
        final CompletableFuture<Stream> opened = new CompletableFuture<>();
        this.session.newRequest(
            new HeadersFrame(request, last), exchange, Promise.Invocable.toPromise(opened)
        );
        exchange.stream = (Stream.Client) opened.get(Http3TestClient.TIMEOUT, TimeUnit.SECONDS);
        return exchange;
    }

    /**
     * Stop the client, waiting for it at most 5 seconds.
     *
     * <p>After the server refused a request body (an answer before the body, then
     * {@code STOP_SENDING}), Jetty's HTTP/3 client sometimes takes a minute or more
     * to close the connection: it waits inside {@code ClientQuicheConnection.close()}.
     * The server is not involved: it keeps serving that connection, and curl closes
     * such a connection at once. The stop goes on in the background instead of
     * holding the test.</p>
     * @throws InterruptedException When interrupted while waiting
     */
    @Override
    public void close() throws InterruptedException {
        Http3TestClient.stop(this.client);
    }

    /**
     * Stop a client, waiting for it at most 5 seconds (see {@link #close()}).
     * @param client Client
     * @throws InterruptedException When interrupted while waiting
     */
    private static void stop(final HTTP3Client client) throws InterruptedException {
        final Thread stop = new Thread(
            () -> {
                try {
                    client.stop();
                } catch (final Exception ignored) {
                    // The test is over; the client goes away with the JVM.
                }
            },
            "http3-test-client-stop"
        );
        stop.setDaemon(true);
        stop.start();
        stop.join(TimeUnit.SECONDS.toMillis(5L));
    }

    /**
     * A response read in full.
     * @param status Final status
     * @param fields Header fields
     * @param body Body bytes
     * @param interim Statuses of the interim responses before it
     */
    public record Reply(int status, HttpFields fields, byte[] body, List<Integer> interim) {

        /**
         * A header value.
         * @param name Header name
         * @return Value, or null
         */
        public String header(final String name) {
            return this.fields.get(name);
        }
    }

    /**
     * One request stream: sends the body, reads the response.
     */
    public static final class Exchange implements Stream.Client.Listener {

        /**
         * Size of the DATA frames of a body.
         */
        private static final int FRAME = 64 * 1024;

        /**
         * The response, once read in full.
         */
        private final CompletableFuture<Reply> reply;

        /**
         * The response head.
         */
        private final CompletableFuture<MetaData.Response> head;

        /**
         * Body bytes the stream accepted.
         */
        private final AtomicLong sent;

        /**
         * Body bytes received.
         */
        private final AtomicLong received;

        /**
         * The response body.
         */
        private final ByteArrayOutputStream body;

        /**
         * Interim statuses.
         */
        private final List<Integer> interim;

        /**
         * Whether the response body is read as it comes.
         */
        private volatile boolean reading;

        /**
         * Whether the first demand for the response body was made: a second one before
         * the data arrives is a {@code ReadPendingException}.
         */
        private final java.util.concurrent.atomic.AtomicBoolean demanded =
            new java.util.concurrent.atomic.AtomicBoolean();

        /**
         * The stream.
         */
        private volatile Stream.Client stream;

        /**
         * Final response head.
         */
        private volatile MetaData.Response response;

        /**
         * Ctor.
         * @param reading Whether the response body is read as it comes
         */
        Exchange(final boolean reading) {
            this.reading = reading;
            this.reply = new CompletableFuture<>();
            this.head = new CompletableFuture<>();
            this.sent = new AtomicLong();
            this.received = new AtomicLong();
            this.body = new ByteArrayOutputStream();
            this.interim = new ArrayList<>(1);
        }

        /**
         * The response, once read in full.
         * @return Future of the response
         */
        public CompletableFuture<Reply> reply() {
            return this.reply;
        }

        /**
         * The final response head, as soon as it arrives.
         * @return Future of the head
         */
        public CompletableFuture<MetaData.Response> head() {
            return this.head;
        }

        /**
         * Body bytes the stream accepted so far: with QUIC flow control, at most what the
         * server let the client send.
         * @return Byte count
         */
        public long sent() {
            return this.sent.get();
        }

        /**
         * Response body bytes received so far.
         * @return Byte count
         */
        public long received() {
            return this.received.get();
        }

        /**
         * Start reading the response body.
         */
        public void resume() {
            this.reading = true;
            if (this.response != null && this.demanded.compareAndSet(false, true)) {
                this.stream.demand();
            }
        }

        /**
         * Send a body in DATA frames, each once the previous one was accepted.
         * @param data Body
         * @param pause Bytes after which sending stops, the stream left open; 0 for none
         */
        public void upload(final ByteBuffer data, final long pause) {
            if (!data.hasRemaining()) {
                this.stream.data(new DataFrame(data, true), Promise.Invocable.noop());
                return;
            }
            final int size = Math.min(Exchange.FRAME, data.remaining());
            final ByteBuffer frame = data.slice(data.position(), size);
            data.position(data.position() + size);
            final boolean last = !data.hasRemaining();
            this.stream.data(
                new DataFrame(frame, last),
                Promise.Invocable.from(
                    org.eclipse.jetty.util.thread.Invocable.InvocationType.NON_BLOCKING,
                    done -> {
                        final long total = this.sent.addAndGet(size);
                        if (!last && (pause <= 0L || total < pause)) {
                            this.upload(data, pause);
                        }
                    },
                    this.reply::completeExceptionally
                )
            );
        }

        /**
         * Send a body in one DATA frame, then a trailer that ends the request.
         * @param data Body
         * @param trailer Trailer fields
         */
        public void uploadWithTrailer(final byte[] data, final HttpFields trailer) {
            this.stream.data(
                new DataFrame(ByteBuffer.wrap(data), false),
                Promise.Invocable.from(
                    org.eclipse.jetty.util.thread.Invocable.InvocationType.NON_BLOCKING,
                    done -> done.trailer(
                        new HeadersFrame(new MetaData(HttpVersion.HTTP_3, trailer), true),
                        Promise.Invocable.noop()
                    ),
                    this.reply::completeExceptionally
                )
            );
        }

        /**
         * Reset the stream, as a client that gives up does.
         */
        public void reset() {
            this.stream.disconnect(
                HTTP3ErrorCode.REQUEST_CANCELLED_ERROR.code(),
                new java.io.IOException("cancelled by the test client"),
                Promise.Invocable.noop()
            );
        }

        @Override
        public void onResponse(final Stream.Client strm, final HeadersFrame frame) {
            final MetaData.Response meta = (MetaData.Response) frame.getMetaData();
            if (meta.getStatus() < 200) {
                synchronized (this.interim) {
                    this.interim.add(meta.getStatus());
                }
                return;
            }
            this.response = meta;
            this.head.complete(meta);
            if (frame.isLast()) {
                this.finish();
            } else if (this.reading && this.demanded.compareAndSet(false, true)) {
                strm.demand();
            }
        }

        @Override
        public void onDataAvailable(final Stream.Client strm) {
            boolean more = true;
            while (more) {
                final Content.Chunk chunk = strm.read();
                if (chunk == null) {
                    strm.demand();
                    more = false;
                } else if (Content.Chunk.isFailure(chunk)) {
                    this.reply.completeExceptionally(chunk.getFailure());
                    more = false;
                } else {
                    final ByteBuffer buf = chunk.getByteBuffer();
                    final byte[] bytes = new byte[buf.remaining()];
                    buf.get(bytes);
                    synchronized (this.body) {
                        this.body.write(bytes, 0, bytes.length);
                    }
                    this.received.addAndGet(bytes.length);
                    chunk.release();
                    if (chunk.isLast()) {
                        this.finish();
                        more = false;
                    }
                }
            }
        }

        @Override
        public void onIdleTimeout(
            final Stream.Client strm, final Throwable failure, final Promise<Boolean> promise
        ) {
            this.reply.completeExceptionally(failure);
            this.head.completeExceptionally(failure);
            promise.succeeded(true);
        }

        @Override
        public void onFailure(final Stream.Client strm, final long error, final Throwable failure) {
            final Throwable cause = failure == null
                ? new java.io.IOException("stream failed with error 0x" + Long.toHexString(error))
                : failure;
            this.reply.completeExceptionally(cause);
            this.head.completeExceptionally(cause);
        }

        /**
         * The response is complete.
         */
        private void finish() {
            final byte[] bytes;
            synchronized (this.body) {
                bytes = this.body.toByteArray();
            }
            final List<Integer> statuses;
            synchronized (this.interim) {
                statuses = List.copyOf(this.interim);
            }
            this.reply.complete(
                new Reply(
                    this.response.getStatus(), this.response.getHttpFields(), bytes, statuses
                )
            );
        }
    }
}
