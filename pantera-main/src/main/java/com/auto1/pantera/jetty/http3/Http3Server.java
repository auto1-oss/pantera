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
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.RsStatus;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.headers.Header;
import com.auto1.pantera.http.log.EcsLogger;
import com.auto1.pantera.http.misc.ConfigDefaults;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.asto.Content;
import io.reactivex.Flowable;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.eclipse.jetty.http.MetaData;
import org.eclipse.jetty.http3.api.Session;
import org.eclipse.jetty.http3.api.Stream;
import org.eclipse.jetty.http3.frames.HeadersFrame;
import org.eclipse.jetty.http3.server.HTTP3ServerConnectionFactory;
import org.eclipse.jetty.http3.server.HTTP3ServerQuicConfiguration;
import org.eclipse.jetty.http3.server.RawHTTP3ServerConnectionFactory;
import org.eclipse.jetty.quic.quiche.server.QuicheServerConnector;
import org.eclipse.jetty.quic.quiche.server.QuicheServerQuicConfiguration;
import org.eclipse.jetty.server.ProxyConnectionFactory;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.util.ssl.SslContextFactory;

/**
 * Http3 server.
 * @since 0.31
 * @checkstyle ClassDataAbstractionCouplingCheck (500 lines)
 * @checkstyle MagicNumberCheck (500 lines)
 */
public final class Http3Server {

    /**
     * Protocol version.
     */
    private static final String HTTP_3 = "HTTP/3";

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
     * Builds the slice that serves a request from the address of the QUIC peer
     * (null when the peer is unknown).
     */
    private final Function<String, Slice> slices;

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
        this.slices = slices;
        this.port = port;
        this.ssl = ssl;
        this.server = new Server();
    }

    /**
     * Starts http3 server with native QUIC support via Quiche.
     * @throws com.auto1.pantera.PanteraException On Error
     */
    public void start() {
        try {
            // Create PEM directory for QUIC native library (required by Quiche)
            final Path pemDir = Files.createTempDirectory("http3-pem");
            pemDir.toFile().deleteOnExit();
            
            // Configure QUIC with Quiche native library
            final QuicheServerQuicConfiguration serverQuicConfig = 
                HTTP3ServerQuicConfiguration.configure(
                    new QuicheServerQuicConfiguration(pemDir)
                );
            // Configure max number of requests per QUIC connection
            serverQuicConfig.setBidirectionalMaxStreams(1024 * 1024);
            
            // Create HTTP/3 connection factory with low-level API
            final RawHTTP3ServerConnectionFactory http3 =
                new RawHTTP3ServerConnectionFactory(this.listener());
            http3.getHTTP3Configuration().setStreamIdleTimeout(15_000);

            // Build the connector's factory chain. When PROXY_PROTOCOL_ENABLED
            // is true, prepend Jetty's ProxyConnectionFactory so the upstream
            // LB's PROXY-protocol-v2 prelude is parsed before the HTTP/3 frames
            // and Jetty's Server API surfaces the real client IP (not the TCP
            // peer) to handlers. Mirrors the Vert.x setUseProxyProtocol
            // behavior on the HTTP/1–2 listeners.
            final QuicheServerConnector connector; // NOPMD CloseResource - lifecycle owned by Jetty Server (this.server.addConnector(connector) below; closed on server stop)
            if (Http3Server.PROXY_PROTOCOL_ENABLED) {
                connector = new QuicheServerConnector(
                    this.server,
                    this.ssl,
                    serverQuicConfig,
                    new ProxyConnectionFactory(),
                    http3
                );
                EcsLogger.info("com.auto1.pantera.jetty.http3")
                    .message("HTTP/3 proxy-protocol prelude parsing enabled")
                    .eventCategory("configuration")
                    .eventAction("http3_proxy_protocol_enabled")
                    .field("url.port", this.port)
                    .field("log.source", "application")
                    .log();
            } else {
                connector = new QuicheServerConnector(
                    this.server,
                    this.ssl,
                    serverQuicConfig,
                    http3
                );
            }
            connector.setPort(this.port);

            this.server.addConnector(connector);
            this.server.start();
        // @checkstyle IllegalCatchCheck (5 lines)
        } catch (final Exception err) {
            throw new PanteraException(err);
        }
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
    static String peer(final Stream.Server stream) {
        final Session session = stream.getSession();
        final SocketAddress addr = session == null ? null : session.getRemoteSocketAddress();
        String res = null;
        if (addr instanceof InetSocketAddress) {
            final InetSocketAddress inet = (InetSocketAddress) addr;
            if (inet.getAddress() != null) {
                res = inet.getAddress().getHostAddress();
            }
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
     * Implementation of {@link Session.Server.Listener} which hands each request stream
     * to a {@link StreamListener}.
     * @since 0.31
     */
    private final class SliceListener implements Session.Server.Listener {

        @Override
        public Stream.Server.Listener onRequest(
            final Session.Server session, final HeadersFrame frame
        ) {
            return new StreamListener();
        }
    }

    /**
     * Implementation of {@link Stream.Server.Listener} which passes the request to the
     * slice, built for the QUIC peer, and sends the response to {@link Stream.Server}
     * via {@link  Http3Connection}.
     * @since 0.31
     * @checkstyle AnonInnerLengthCheck (500 lines)
     */
    private final class StreamListener implements Stream.Server.Listener {

        @Override
        public void onRequest(final Stream.Server stream, final HeadersFrame frame) {
            final MetaData.Request request = (MetaData.Request) frame.getMetaData();
            if (frame.isLast()) {
                // Request with no body
                Http3Server.this.slices.apply(Http3Server.peer(stream)).response(
                    RequestLine.from(
                        request.getMethod() + " " +
                        request.getHttpURI().getPath() + " " +
                        Http3Server.HTTP_3
                    ),
                    new Headers(
                        request.getHttpFields().stream()
                            .map(field -> new Header(field.getName(), field.getValue()))
                            .collect(Collectors.toList())
                    ),
                    Content.EMPTY
                ).whenComplete(
                    (response, err) -> {
                        if (err == null) {
                            new Http3Connection(stream).send(response);
                        } else {
                            EcsLogger.error("com.auto1.pantera.jetty.http3")
                                .message("HTTP/3 request failed")
                                .eventCategory("web")
                                .eventAction("http3_request")
                                .eventOutcome("failure")
                                .field("log.source", "application")
                                .error(err)
                                .log();
                            new Http3Connection(stream).send(
                                ResponseBuilder.internalError().build()
                            );
                        }
                    }
                );
            } else {
                // Request bodies are not read over HTTP/3 yet: answer at once instead of
                // leaving the stream to the idle timeout. No demand, so no data events.
                EcsLogger.warn("com.auto1.pantera.jetty.http3")
                    .message("HTTP/3 request with a body is not supported")
                    .eventCategory("web")
                    .eventAction("http3_request")
                    .eventOutcome("failure")
                    .field("event.reason", "http3_body_not_supported")
                    .field("http.request.method", request.getMethod())
                    .field("log.source", "application")
                    .log();
                new Http3Connection(stream).send(
                    ResponseBuilder.from(RsStatus.NOT_IMPLEMENTED).build()
                );
            }
        }
    }

}
