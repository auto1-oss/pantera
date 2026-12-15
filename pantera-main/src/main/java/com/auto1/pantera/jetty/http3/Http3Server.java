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

import com.auto1.pantera.PanteraException;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.log.EcsLogger;
import com.auto1.pantera.http.misc.ConfigDefaults;
import com.auto1.pantera.http.trace.SpanContext;
import com.auto1.pantera.settings.policy.RequestLimitsSettingsLoader;
import com.auto1.pantera.vertx.VertxSliceServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.StandardSocketOptions;
import java.nio.channels.DatagramChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.LongSupplier;
import org.eclipse.jetty.http.HttpException;
import org.eclipse.jetty.http.HttpFields;
import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.http.HttpStatus;
import org.eclipse.jetty.http.HttpVersion;
import org.eclipse.jetty.http.MetaData;
import org.eclipse.jetty.http3.api.Session;
import org.eclipse.jetty.http3.api.Stream;
import org.eclipse.jetty.http3.frames.HeadersFrame;
import org.eclipse.jetty.http3.server.HTTP3ServerQuicConfiguration;
import org.eclipse.jetty.http3.server.RawHTTP3ServerConnectionFactory;
import org.eclipse.jetty.http3.server.internal.HTTP3SessionServer;
import org.eclipse.jetty.quic.quiche.server.QuicheServerConnector;
import org.eclipse.jetty.quic.quiche.server.QuicheServerQuicConfiguration;
import org.eclipse.jetty.server.ProxyConnectionFactory;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.util.Promise;
import org.eclipse.jetty.util.ssl.SslContextFactory;

/**
 * HTTP/3 listener of a repository port: Jetty's HTTP/3 server over QUIC (quiche), which
 * hands every request to the same slice chain as the HTTP/1.1 and HTTP/2 listener.
 *
 * <p>Each request stream is served by an {@link Http3Exchange}. As on HTTP/1.1, a small
 * declared request body is read whole before the slice runs and a larger one is read
 * from the stream as the slice consumes it, under the same request-size limit;
 * responses are streamed with backpressure. See {@link Http3Exchange} for the rules.</p>
 *
 * @since 0.31
 */
public final class Http3Server {

    /**
     * Idle timeout of a stream and of a QUIC connection, as on the HTTP/1.1 and HTTP/2
     * listener.
     */
    static final long IDLE_TIMEOUT = 60_000L;

    /**
     * Jetty's QUIC entry point. Initialising it loads the native quiche library.
     */
    static final String QUICHE = "org.eclipse.jetty.quic.quiche.Quiche";

    /**
     * Requests a QUIC connection may have open at once.
     */
    static final long STREAMS = 100L;

    /**
     * Request timeout when none is given, as on the HTTP/1.1 and HTTP/2 listener.
     */
    private static final Duration DEFAULT_TIMEOUT = Duration.ofMinutes(2);

    /**
     * Whether the HTTP/3 connector should accept a PROXY-protocol-v2 prelude
     * before the QUIC/HTTP/3 bytes. Mirrors the existing Vert.x
     * {@code setUseProxyProtocol} toggle on the HTTP/1–2 listeners
     * (see {@code AsyncApiVerticle} / {@code VertxMain}).
     *
     * <p>Default {@code false}; override via
     * {@code PANTERA_HTTP3_PROXY_PROTOCOL=true}. The planned YAML path
     * {@code meta.http3.proxyProtocol} (see plan Task H.3) is not wired here
     * because {@link Http3Server} is currently constructed without a
     * {@code Settings} reference (see {@code VertxMain}:~302 and ~802).
     * Threading {@code Settings} through would require a signature change;
     * until then the env-var is the sole entry point and operators fronting
     * the HTTP/3 listener with an NLB / PROXYv2 proxy set it explicitly.</p>
     *
     * <p>When {@code true}, a {@link ProxyConnectionFactory} is prepended to
     * the connector's factory chain so that the upstream proxy's
     * PROXY-protocol prelude is parsed before the HTTP/3 handshake and the
     * real client IP (not the TCP peer) is surfaced to request handlers.</p>
     */
    private static final boolean PROXY_PROTOCOL_ENABLED = ConfigDefaults.getBoolean(
        "PANTERA_HTTP3_PROXY_PROTOCOL", false
    );

    /**
     * UDP receive buffer the HTTP/3 listener asks for, in bytes; 0 keeps the system's
     * size. 7 MiB, as quic-go asks for. Override via
     * {@code PANTERA_HTTP3_UDP_RECEIVE_BUFFER} (see {@link #receiveBuffer(String)} for
     * the accepted values). See {@link QuicConnector}.
     */
    private static final int RECEIVE_BUFFER = Http3Server.receiveBuffer(
        ConfigDefaults.get("PANTERA_HTTP3_UDP_RECEIVE_BUFFER", null)
    );

    /**
     * Declared body size below which a request is timed. The HTTP/1.1 and HTTP/2
     * listener buffers such a body and applies the request timeout; a larger one is
     * streamed and not timed. Read from the same variable, with the same default,
     * as {@link VertxSliceServer}.
     */
    private static final long BUFFERED = ConfigDefaults.getLong(
        "PANTERA_BODY_BUFFER_THRESHOLD", VertxSliceServer.DEFAULT_BODY_BUFFER_THRESHOLD
    );

    /**
     * Builds the slice that serves a request from the address of the QUIC peer (null
     * when the peer is unknown) and the trace of the request.
     */
    private final BiFunction<String, SpanContext, Slice> entry;

    /**
     * Http3 server.
     */
    private final Server server;

    /**
     * Port.
     */
    private final int port;

    /**
     * SSL factory.
     */
    private final SslContextFactory.Server ssl;

    /**
     * Request-size limit in bytes, read for every request.
     */
    private final LongSupplier limit;

    /**
     * Request timeout of a request without a body or with a small declared one; zero
     * for none.
     */
    private final Duration timeout;

    /**
     * Bytes a client may send on a request stream before the body is read; 0 keeps
     * Jetty's default (16 MiB).
     */
    private long window;

    /**
     * Ctor.
     *
     * @param slice Pantera slice
     * @param port Port to start server on
     * @param ssl SSL factory
     */
    public Http3Server(final Slice slice, final int port, final SslContextFactory.Server ssl) {
        this(peer -> slice, port, ssl);
    }

    /**
     * Ctor.
     *
     * @param slices Builds the slice for the address of the QUIC peer of a request
     *  (null when it is unknown)
     * @param port Port to start server on
     * @param ssl SSL factory
     */
    public Http3Server(
        final Function<String, Slice> slices, final int port, final SslContextFactory.Server ssl
    ) {
        this(
            (peer, span) -> slices.apply(peer), port, ssl,
            RequestLimitsSettingsLoader.maxRequestBodyBytes(), Http3Server.DEFAULT_TIMEOUT
        );
    }

    /**
     * Ctor.
     *
     * @param entry Builds the slice for the address of the QUIC peer of a request (null
     *  when it is unknown) and the trace of the request
     * @param port Port to start server on
     * @param ssl SSL factory
     * @param limit Request-size limit in bytes, read for every request
     * @param timeout Request timeout of a request without a body or with a small
     *  declared one; zero for none
     */
    public Http3Server(
        final BiFunction<String, SpanContext, Slice> entry, final int port,
        final SslContextFactory.Server ssl, final LongSupplier limit, final Duration timeout
    ) {
        if (timeout.isNegative()) {
            throw new IllegalArgumentException("The request timeout must be zero or positive");
        }
        this.entry = entry;
        this.port = port;
        this.ssl = ssl;
        this.limit = limit;
        this.timeout = timeout;
        this.server = new Server();
    }

    /**
     * UDP receive buffer to ask for, from {@code PANTERA_HTTP3_UDP_RECEIVE_BUFFER}:
     * {@code 0} (the system's size) or a number of bytes up to
     * {@link Integer#MAX_VALUE}. Another value (not a whole number, too large,
     * negative) is logged as a {@code WARN} and the default, 7 MiB, is asked for.
     * @param value Configured value, or null when unset
     * @return Bytes to ask for; 0 keeps the system's size
     */
    static int receiveBuffer(final String value) {
        final int fallback = 7 * 1024 * 1024;
        if (value == null || value.isBlank()) {
            return fallback;
        }
        int res;
        try {
            res = Integer.parseInt(value.trim());
        } catch (final NumberFormatException err) {
            res = -1;
        }
        if (res < 0) {
            EcsLogger.warn(Http3Exchange.LOGGER)
                .message(
                    String.format(
                        "PANTERA_HTTP3_UDP_RECEIVE_BUFFER is '%s', not 0 or a number of"
                            + " bytes up to %d: the HTTP/3 listener asks for %d",
                        value, Integer.MAX_VALUE, fallback
                    )
                )
                .eventCategory("configuration")
                .eventAction("http3_receive_buffer")
                .field("log.source", "application")
                .log();
            res = fallback;
        }
        return res;
    }

    /**
     * Load the QUIC library, or refuse to start.
     *
     * <p>Jetty resolves its quiche binding when the class is initialised. When the
     * native library cannot be loaded, a listener started anyway fails on every packet
     * and only Jetty's {@code WARN} tells why; refusing to start makes the repository
     * start fail with this cause instead. The message names the failure (class and
     * message, see {@link #why(Throwable)}) and the libraries quiche needs.</p>
     * @param name Class whose initialisation loads the library
     * @throws PanteraException When it cannot be loaded
     */
    static void requireQuic(final String name) {
        try {
            Class.forName(name);
        } catch (final ClassNotFoundException | LinkageError err) {
            throw new PanteraException(
                String.format(
                    "HTTP/3 cannot start: the QUIC library (quiche) cannot be loaded: %s."
                        + " Its native library needs glibc, libstdc++ and libgcc_s",
                    Http3Server.why(err)
                ),
                err
            );
        }
    }

    /**
     * Why the QUIC library did not load: the first failure Jetty suppressed under its
     * own (the binding's failure, such as a missing shared library), else the deepest
     * cause.
     * @param err Failure of the class initialisation
     * @return Description of the failure
     */
    private static String why(final Throwable err) {
        Throwable cursor = err;
        Throwable deepest = err;
        String res = null;
        int hops = 0;
        while (cursor != null && res == null && hops < 8) {
            if (cursor.getSuppressed().length > 0) {
                res = cursor.getSuppressed()[0].toString();
            }
            deepest = cursor;
            cursor = cursor.getCause();
            hops += 1;
        }
        if (res == null) {
            res = deepest.toString();
        }
        return res;
    }

    /**
     * Starts http3 server with native QUIC support via Quiche.
     * @throws com.auto1.pantera.PanteraException On Error
     */
    public void start() {
        Http3Server.requireQuic(Http3Server.QUICHE);
        try {
            // Directory for the PEM files quiche reads the certificate from.
            final Path pemDir = Files.createTempDirectory("http3-pem");
            pemDir.toFile().deleteOnExit();
            final QuicheServerQuicConfiguration quic = HTTP3ServerQuicConfiguration.configure(
                new QuicheServerQuicConfiguration(pemDir)
            );
            // Concurrent requests per QUIC connection, as on HTTP/2 (Vert.x
            // SETTINGS_MAX_CONCURRENT_STREAMS 100). quiche raises the limit as
            // requests end, so a connection serves any number of them in turn.
            quic.setBidirectionalMaxStreams(Http3Server.STREAMS);
            if (this.window > 0L) {
                quic.setRemoteBidirectionalStreamMaxData(this.window);
            }
            final RawHTTP3ServerConnectionFactory http3 =
                new RawHTTP3ServerConnectionFactory(this.listener());
            http3.getHTTP3Configuration().setStreamIdleTimeout(Http3Server.IDLE_TIMEOUT);
            // No QPACK dynamic table for request heads. Jetty 12.1.15 can lose the
            // client's unidirectional streams (control, QPACK encoder) when they
            // arrive while the connection starts. A request head that refers to the
            // client's dynamic table then waits forever for an insert that is never
            // read, and every later request of the connection waits behind it. With
            // a capacity of 0 every head is encoded on its own (RFC 9204 section 3.2.3).
            http3.getHTTP3Configuration().setMaxDecoderTableCapacity(0);
            http3.getHTTP3Configuration().setMaxBlockedStreams(0);
            // Build the connector's factory chain. When PROXY_PROTOCOL_ENABLED
            // is true, prepend Jetty's ProxyConnectionFactory so the upstream
            // LB's PROXY-protocol-v2 prelude is parsed before the HTTP/3 frames
            // and Jetty's Server API surfaces the real client IP (not the TCP
            // peer) to handlers. Mirrors the Vert.x setUseProxyProtocol
            // behavior on the HTTP/1–2 listeners.
            final QuicheServerConnector connector; // NOPMD CloseResource - lifecycle owned by Jetty Server (this.server.addConnector(connector) below; closed on server stop)
            if (Http3Server.PROXY_PROTOCOL_ENABLED) {
                connector = new QuicConnector(
                    this.server, this.ssl, quic, Http3Server.RECEIVE_BUFFER,
                    new ProxyConnectionFactory(), http3
                );
                EcsLogger.info(Http3Exchange.LOGGER)
                    .message("HTTP/3 proxy-protocol prelude parsing enabled")
                    .eventCategory("configuration")
                    .eventAction("http3_proxy_protocol_enabled")
                    .field("url.port", this.port)
                    .field("log.source", "application")
                    .log();
            } else {
                connector = new QuicConnector(
                    this.server, this.ssl, quic, Http3Server.RECEIVE_BUFFER, http3
                );
            }
            connector.setPort(this.port);
            connector.setIdleTimeout(Http3Server.IDLE_TIMEOUT);
            this.server.addConnector(connector);
            this.server.start();
        // @checkstyle IllegalCatchCheck (5 lines)
        } catch (final Exception err) {
            throw new PanteraException(err);
        }
    }

    /**
     * Set how many bytes a client may send on a request stream before the body is
     * read. Tests shrink it so that a held upload is small; call before {@link #start()}.
     * @param bytes Receive window of a request stream
     */
    void receiveWindow(final long bytes) {
        this.window = bytes;
    }

    /**
     * Size of the UDP receive buffer of the listening socket, as the system reports it.
     * Call after {@link #start()}.
     * @return Bytes
     * @throws IOException When the socket cannot be read
     */
    int receiveBuffer() throws IOException {
        return ((DatagramChannel) this.server.getConnectors()[0].getTransport())
            .getOption(StandardSocketOptions.SO_RCVBUF);
    }

    /**
     * Session listener that passes requests to the slice.
     * @return Listener
     */
    Session.Server.Listener listener() {
        return new SliceListener();
    }

    /**
     * Address of the QUIC peer of a stream: the UDP source of the connection.
     * @param stream HTTP/3 server stream
     * @return Peer host address, or null when it is not known
     */
    static String peer(final Stream stream) {
        final Session session = stream.getSession();
        final SocketAddress addr = session == null ? null : session.getRemoteSocketAddress();
        String res = null;
        if (addr instanceof InetSocketAddress inet && inet.getAddress() != null) {
            res = inet.getAddress().getHostAddress();
        }
        return res;
    }

    /**
     * Stops the server.
     * @throws Exception On error
     */
    public void stop() throws Exception {
        this.server.stop();
    }

    /**
     * Hands each request stream to an {@link Http3Exchange}, and answers 400 to a request
     * whose head cannot be read.
     * @since 0.31
     */
    private final class SliceListener implements HTTP3SessionServer.Listener {

        @Override
        public Stream.Server.Listener onRequest(
            final Session.Server session, final HeadersFrame frame
        ) {
            return new Http3Exchange(
                Http3Server.this.entry, Http3Server.this.limit,
                new Http3Exchange.Timer(
                    Http3Server.this.timeout, Http3Server.BUFFERED,
                    Http3Server.this.server.getScheduler()
                )
            );
        }

        @Override
        public void onStreamFailure(final Stream stream, final Throwable failure) {
            int status = HttpStatus.BAD_REQUEST_400;
            if (failure instanceof HttpException http) {
                status = http.getCode();
            }
            EcsLogger.info(Http3Exchange.LOGGER)
                .message("HTTP/3 request head cannot be read; answering " + status)
                .eventCategory("web")
                .eventAction("http_request")
                .eventOutcome("failure")
                .field("event.reason", "bad_request")
                .field("http.response.status_code", status)
                .field("network.protocol.version", "3")
                .error(failure)
                .traceContext(null, Http3Server.peer(stream))
                .field("log.source", "application")
                .log();
            if (stream instanceof Stream.Server server) {
                final HttpFields fields = HttpFields.build()
                    .put(HttpHeader.CONTENT_LENGTH, "0");
                server.respond(
                    new HeadersFrame(
                        new MetaData.Response(status, null, HttpVersion.HTTP_3, fields), true
                    ),
                    Promise.Invocable.noop()
                );
            }
        }
    }
}
