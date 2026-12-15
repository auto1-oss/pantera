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

import com.auto1.pantera.http.log.EcsLogger;
import java.io.IOException;
import java.net.SocketAddress;
import java.net.StandardSocketOptions;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.util.Iterator;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import org.eclipse.jetty.io.Connection;
import org.eclipse.jetty.io.EndPoint;
import org.eclipse.jetty.quic.api.Session;
import org.eclipse.jetty.quic.quiche.Quiche;
import org.eclipse.jetty.quic.quiche.server.QuicheServerConnectionFactory;
import org.eclipse.jetty.quic.quiche.server.QuicheServerConnector;
import org.eclipse.jetty.quic.quiche.server.QuicheServerQuicConfiguration;
import org.eclipse.jetty.quic.quiche.server.internal.ServerQuicheConnection;
import org.eclipse.jetty.quic.quiche.server.internal.ServerQuicheSession;
import org.eclipse.jetty.server.ConnectionFactory;
import org.eclipse.jetty.server.Connector;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.util.ssl.SslContextFactory;

/**
 * Jetty's QUIC connector, with every packet received answered.
 *
 * <p>quiche expects its user to call {@code send} after every {@code recv}: that is
 * how acknowledgements, and anything else the received packet calls for, go out. Jetty
 * 12.1.16 hands a received packet to quiche and sends only when a stream reads or
 * writes, or when the quiche timer it set at its last send fires. A packet that makes
 * no stream read or write (a retransmission of data the server already has, a
 * {@code PING}, an acknowledgement-eliciting control frame) is therefore never
 * acknowledged. A client that lost the server's acknowledgements (a full UDP receive
 * buffer, a lossy network) retransmits, gets no answer, backs off exponentially and
 * stalls until the stale timer fires, about the client's idle timeout later, or until
 * it opens another request on the connection.</p>
 *
 * <p>Here every connection that received packets sends once the socket has no more
 * packets to read, as quiche's own examples do: they receive until the socket is empty,
 * then send for each connection. A send after each packet would answer every data packet
 * with its own acknowledgement and made a single 4 MiB upload about half as fast.</p>
 *
 * <p>The listening socket also asks for a larger UDP receive buffer. One thread reads
 * the socket; when several connections transfer at once their packets arrive in
 * bursts, and Linux's default buffer (about 208 KiB) overflows and drops them. QUIC
 * recovers lost packets, but a client must resend what they carried: curl built on
 * OpenSSL's QUIC stack does not resend a lost {@code MAX_STREAM_DATA}, so the server
 * never learns it may send more and the download stops until curl's timeout.</p>
 *
 * <p>{@link #newConnection(EndPoint)} and
 * {@code AnsweringConnection.newServerQuicheSession} replicate Eclipse Jetty 12.1.16
 * code (EPL-2.0 OR Apache-2.0): {@code AbstractQuicheServerConnectionFactory.newConnection}
 * and {@code AbstractConnectionFactory.configure}, and
 * {@code ServerQuicheConnection.newServerQuicheSession}
 * ({@code org.eclipse.jetty.quic.quiche.server} and {@code org.eclipse.jetty.server}).
 * They and the overridden {@code ServerQuicheSession.feed} must be checked again
 * against a new Jetty release; {@code QuicConnectorJettyVersionTest} fails until
 * they are.</p>
 *
 * @since 2.2.21
 */
final class QuicConnector extends QuicheServerConnector {

    /**
     * Whether this system is Linux.
     */
    private static final boolean LINUX =
        System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).startsWith("linux");

    /**
     * UDP receive buffer to ask for, in bytes; 0 keeps the system's size.
     */
    private final int buffer;

    /**
     * Whether the system reports twice the receive buffer it granted.
     */
    private final boolean linux;

    /**
     * Ctor.
     * @param server Jetty server
     * @param ssl TLS of the listener
     * @param quic QUIC configuration
     * @param buffer UDP receive buffer to ask for, in bytes; 0 keeps the system's size
     * @param factories Factories of the protocols QUIC carries
     * @checkstyle ParameterNumberCheck (5 lines)
     */
    QuicConnector(
        final Server server, final SslContextFactory.Server ssl,
        final QuicheServerQuicConfiguration quic, final int buffer,
        final ConnectionFactory... factories
    ) {
        this(server, ssl, quic, buffer, QuicConnector.LINUX, factories);
    }

    /**
     * Ctor.
     * @param server Jetty server
     * @param ssl TLS of the listener
     * @param quic QUIC configuration
     * @param buffer UDP receive buffer to ask for, in bytes; 0 keeps the system's size
     * @param linux Whether the system reports twice the receive buffer it granted
     * @param factories Factories of the protocols QUIC carries
     * @checkstyle ParameterNumberCheck (5 lines)
     */
    QuicConnector(
        final Server server, final SslContextFactory.Server ssl,
        final QuicheServerQuicConfiguration quic, final int buffer, final boolean linux,
        final ConnectionFactory... factories
    ) {
        super(server, ssl, quic, factories);
        this.buffer = buffer;
        this.linux = linux;
    }

    /**
     * The listening socket, with the receive buffer asked for. Linux grants at most
     * {@code net.core.rmem_max} and reports twice what it granted (the kernel doubles
     * the size for its bookkeeping, see {@code socket(7)}), so on Linux the reported
     * size is halved before it is compared with the size asked for; macOS refuses a
     * size above {@code kern.ipc.maxsockbuf}. A smaller buffer than asked for is logged.
     * @return Bound socket
     * @throws IOException When the socket cannot be opened or bound
     */
    @Override
    protected DatagramChannel openDatagramChannel() throws IOException {
        return this.sized(super.openDatagramChannel());
    }

    /**
     * Ask for the receive buffer on a bound socket, and log a smaller one than asked
     * for: on Linux half the reported size, what the kernel really granted.
     * @param channel Bound socket
     * @return The same socket
     * @throws IOException When the size cannot be read; the socket is closed then
     */
    DatagramChannel sized(final DatagramChannel channel) throws IOException {
        if (this.buffer > 0) {
            IOException refused = null;
            try {
                channel.setOption(StandardSocketOptions.SO_RCVBUF, this.buffer);
            } catch (final IOException err) {
                refused = err;
            }
            final int reported;
            try {
                reported = channel.getOption(StandardSocketOptions.SO_RCVBUF);
            } catch (final IOException | RuntimeException err) {
                try {
                    channel.close();
                } catch (final IOException closing) {
                    err.addSuppressed(closing);
                }
                throw err;
            }
            final int got;
            if (this.linux) {
                got = reported / 2;
            } else {
                got = reported;
            }
            if (got < this.buffer) {
                final EcsLogger log = EcsLogger.warn(Http3Exchange.LOGGER)
                    .message(
                        String.format(
                            "HTTP/3 UDP receive buffer is %d bytes, below the %d asked for:"
                                + " packets of several connections at once can be dropped,"
                                + " and downloads of some clients then stall. On Linux raise"
                                + " net.core.rmem_max to at least %<d",
                            got, this.buffer
                        )
                    );
                if (refused != null) {
                    log.error(refused);
                }
                log.eventCategory("configuration")
                    .eventAction("http3_receive_buffer")
                    .field("url.port", this.getPort())
                    .field("log.source", "application")
                    .log();
            }
        }
        return channel;
    }

    /**
     * The connection of the listening socket, as Jetty's factory makes it
     * ({@code AbstractQuicheServerConnectionFactory.newConnection} and
     * {@code AbstractConnectionFactory.configure}), whose sessions answer every packet.
     * @param endpoint The listening socket
     * @return Connection
     */
    @Override
    protected Connection newConnection(final EndPoint endpoint) {
        final QuicheServerConnectionFactory factory =
            (QuicheServerConnectionFactory) this.getDefaultConnectionFactory();
        final ServerQuicheConnection connection = new AnsweringConnection(
            this, factory.getSslContextFactory(), factory.getServerQuicConfiguration(),
            endpoint, factory.getSessionListenerFactory()
        );
        this.getEventListeners().forEach(connection::addEventListener);
        factory.getEventListeners().forEach(connection::addEventListener);
        connection.setInputBufferSize(factory.getInputBufferSize());
        return connection;
    }

    /**
     * Send for every session that received packets, then ask for more packets. A send
     * that fails is logged and the next session is served: the socket is shared by
     * every connection, and asking for more packets is what keeps it read.
     * @param fed Sessions that received packets; emptied
     * @param flush Sends what quiche has for a session
     * @param more Asks for more packets
     * @param <T> Session type
     */
    static <T> void answer(final Set<T> fed, final Consumer<T> flush, final Runnable more) {
        try {
            final Iterator<T> sessions = fed.iterator();
            while (sessions.hasNext()) {
                final T session = sessions.next();
                sessions.remove();
                try {
                    flush.accept(session);
                } catch (final RuntimeException err) {
                    EcsLogger.warn(Http3Exchange.LOGGER)
                        .message("HTTP/3 send for a QUIC connection failed; the listener"
                            + " goes on reading for every connection")
                        .error(err)
                        .eventCategory("network")
                        .eventAction("http3_send")
                        .eventOutcome("failure")
                        .field("log.source", "application")
                        .log();
                }
            }
        } finally {
            more.run();
        }
    }

    /**
     * Connection of the listening socket whose sessions answer every packet.
     * @since 2.2.21
     */
    private static final class AnsweringConnection extends ServerQuicheConnection {

        /**
         * Sessions that received packets since the socket last had none to read.
         */
        private final Set<ServerQuicheSession> fed = ConcurrentHashMap.newKeySet();

        /**
         * Ctor.
         * @param connector Connector
         * @param ssl TLS of the listener
         * @param quic QUIC configuration
         * @param endpoint The listening socket
         * @param listeners Session listener factory
         * @checkstyle ParameterNumberCheck (5 lines)
         */
        AnsweringConnection(
            final Connector connector, final SslContextFactory.Server ssl,
            final QuicheServerQuicConfiguration quic, final EndPoint endpoint,
            final Session.Listener.Factory listeners
        ) {
            super(connector, ssl, quic, endpoint, listeners);
        }

        /**
         * Jetty asks for more packets once it has read every packet the socket holds:
         * each session that received some sends what quiche has for it first.
         */
        @Override
        public void fillInterested() {
            QuicConnector.answer(this.fed, ServerQuicheSession::flush, super::fillInterested);
        }

        /**
         * Remember a session that received a packet, to send for it once the socket has
         * no more packets to read.
         * @param session Session
         */
        void fed(final ServerQuicheSession session) {
            this.fed.add(session);
        }

        /**
         * A session, as Jetty's {@code ServerQuicheConnection} makes it, that answers
         * every packet.
         * @param quiche QUIC connection
         * @param remote Address of the client
         * @return Session
         */
        @Override
        protected ServerQuicheSession newServerQuicheSession(
            final Quiche quiche, final SocketAddress remote
        ) {
            return new AnsweringSession(
                this, quiche,
                Quiche.toInetSocketAddress(this.getEndPoint().getLocalSocketAddress(), false),
                remote
            );
        }
    }

    /**
     * A QUIC connection that sends what quiche has to send after the packets it received.
     * @since 2.2.21
     */
    private static final class AnsweringSession extends ServerQuicheSession {

        /**
         * Connection of the listening socket.
         */
        private final AnsweringConnection owner;

        /**
         * Ctor.
         * @param connection Connection of the listening socket
         * @param quiche QUIC connection
         * @param local Local address
         * @param remote Address of the client
         */
        AnsweringSession(
            final AnsweringConnection connection, final Quiche quiche,
            final SocketAddress local, final SocketAddress remote
        ) {
            super(
                connection.getConnector(), connection.getServerQuicConfiguration(), quiche,
                connection, local, remote, connection.getSessionListenerFactory().newListener()
            );
            this.owner = connection;
        }

        @Override
        public void feed(final SocketAddress remote, final ByteBuffer cipher) throws IOException {
            super.feed(remote, cipher);
            this.owner.fed(this);
        }
    }
}
