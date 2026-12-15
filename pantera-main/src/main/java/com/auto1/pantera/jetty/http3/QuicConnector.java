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
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import org.eclipse.jetty.io.Connection;
import org.eclipse.jetty.io.EndPoint;
import org.eclipse.jetty.quic.api.Session;
import org.eclipse.jetty.quic.api.frames.ConnectionCloseFrame;
import org.eclipse.jetty.quic.quiche.Quiche;
import org.eclipse.jetty.quic.quiche.server.QuicheServerConnectionFactory;
import org.eclipse.jetty.quic.quiche.server.QuicheServerConnector;
import org.eclipse.jetty.quic.quiche.server.QuicheServerQuicConfiguration;
import org.eclipse.jetty.quic.quiche.server.internal.ServerQuicheConnection;
import org.eclipse.jetty.quic.quiche.server.internal.ServerQuicheSession;
import org.eclipse.jetty.server.ConnectionFactory;
import org.eclipse.jetty.server.Connector;
import org.eclipse.jetty.quic.util.ErrorCode;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.util.Callback;
import org.eclipse.jetty.util.Promise;
import org.eclipse.jetty.util.ssl.SslContextFactory;
import org.eclipse.jetty.util.thread.Invocable;

/**
 * Jetty's QUIC connector, with every packet received answered, and the packets of
 * established connections handed to quiche off the thread that reads the socket.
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
 * <p>One thread reads the socket for every connection. Jetty hands each packet to quiche
 * on that thread, under the connection's lock, and hands the reading over to another
 * thread after each packet of an established connection; with many connections at once
 * the reader fell behind, the socket's buffer overflowed, and uploads timed out. Here
 * the reader puts a packet of an established connection in the connection's
 * {@link QuicInbox} and reads on: a worker per connection feeds quiche, sends, and has
 * the stream tasks produced. Handshake packets are still fed by the reader.</p>
 *
 * <p>Jetty writes the datagrams of every connection through one queue, on the thread
 * whose write found it idle, until it is empty; a connection's send that started it
 * could not send again until then. A write from outside that loop now runs on the
 * executor ({@link QuicSendLoop}).</p>
 *
 * <p>The listening socket also asks for a larger UDP receive buffer. When several
 * connections transfer at once their packets arrive in bursts, and Linux's default
 * buffer (about 208 KiB) overflows and drops them. QUIC recovers lost packets, but a
 * client must resend what they carried: curl built on OpenSSL's QUIC stack does not
 * resend a lost {@code MAX_STREAM_DATA}, so the server never learns it may send more and
 * the download stops until curl's timeout.</p>
 *
 * <p>{@link #newConnection(EndPoint)} and
 * {@code AnsweringConnection.newServerQuicheSession} replicate Eclipse Jetty 12.1.16
 * code (EPL-2.0 OR Apache-2.0): {@code AbstractQuicheServerConnectionFactory.newConnection}
 * and {@code AbstractConnectionFactory.configure}, and
 * {@code ServerQuicheConnection.newServerQuicheSession}
 * ({@code org.eclipse.jetty.quic.quiche.server} and {@code org.eclipse.jetty.server}).
 * They, the overridden {@code ServerQuicheConnection.onFillable} and {@code write},
 * {@code ServerQuicheSession.feed}, {@code produce} and {@code isConnectionEstablished},
 * and what the worker and the writes rely on ({@code ServerQuicheSession.process} calls
 * {@code feed}, then {@code produce} for an established connection;
 * {@code QuicheSession.dispatch} produces the stream tasks on another thread;
 * {@code ServerQuicheConnection.write} queues the datagram and writes the queue on the
 * calling thread) must be checked again against a new
 * Jetty release; {@code QuicConnectorJettyVersionTest} fails until they are.</p>
 *
 * @since 2.2.21
 */
final class QuicConnector extends QuicheServerConnector {

    /**
     * Most bytes of received packets a listener holds for its workers, 16 MiB; a packet
     * over it is dropped, as a full socket buffer would drop it.
     */
    static final long INBOX = 16L * 1024L * 1024L;

    /**
     * UDP receive buffer to ask for, in bytes; 0 keeps the system's size.
     */
    private final int buffer;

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
        super(server, ssl, quic, factories);
        this.buffer = buffer;
    }

    /**
     * The listening socket, with the receive buffer asked for. Linux grants at most
     * {@code net.core.rmem_max}, macOS refuses a size above {@code kern.ipc.maxsockbuf}.
     * A smaller buffer than asked for is logged.
     * @return Bound socket
     * @throws IOException When the socket cannot be opened or bound
     */
    @Override
    protected DatagramChannel openDatagramChannel() throws IOException {
        return this.sized(super.openDatagramChannel());
    }

    /**
     * Ask for the receive buffer on a bound socket, and log a smaller one than asked
     * for. The size Java reports is what the system granted: the Linux kernel doubles
     * the size for its bookkeeping ({@code socket(7)}) and the JDK halves what the
     * kernel reports, so a full grant reads as the size asked for.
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
            final int got;
            try {
                got = channel.getOption(StandardSocketOptions.SO_RCVBUF);
            } catch (final IOException | RuntimeException err) {
                try {
                    channel.close();
                } catch (final IOException closing) {
                    err.addSuppressed(closing);
                }
                throw err;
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
                    QuicConnector.sendFailed(err);
                }
            }
        } finally {
            more.run();
        }
    }

    /**
     * Log a send for one QUIC connection that failed; the caller goes on with the others.
     * @param err Failure
     */
    static void sendFailed(final RuntimeException err) {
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
         * Bytes of received packets waiting in the inboxes of the sessions.
         */
        private final AtomicLong held = new AtomicLong();

        /**
         * Where the writes of the sessions run.
         */
        private final QuicSendLoop sends;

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
            this.sends = new QuicSendLoop(connector.getExecutor());
        }

        /**
         * Write a datagram of a session. Jetty writes the queue of every session's
         * datagrams on the thread whose write found it idle, until it is empty; a write
         * from outside that loop runs on the executor, so that the session's send
         * returns at once.
         * @param callback Completes the write
         * @param remote Address of the client
         * @param buffers Datagram
         */
        @Override
        public void write(
            final Callback callback, final SocketAddress remote, final ByteBuffer... buffers
        ) {
            this.sends.write(() -> super.write(callback, remote, buffers), callback);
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
         * Read the socket on this thread, running the per-packet tasks here as well. The
         * task of a packet for an established session only puts the packet in the
         * session's inbox; read as blocking, Jetty would hand the reading over to another
         * thread after every such packet.
         */
        @Override
        public void onFillable() {
            Invocable.invokeNonBlocking(super::onFillable);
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
         * An inbox for a session.
         * @param session Session
         * @return Inbox
         */
        QuicInbox inbox(final AnsweringSession session) {
            return new QuicInbox(
                session.new Worker(), session.getExecutor(), this.getByteBufferPool(),
                this.held, QuicConnector.INBOX
            );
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
     * Once established, its packets go through a {@link QuicInbox}.
     * @since 2.2.21
     */
    private static final class AnsweringSession extends ServerQuicheSession {

        /**
         * Connection of the listening socket.
         */
        private final AnsweringConnection owner;

        /**
         * Packets for the worker.
         */
        private final QuicInbox inbox;

        /**
         * Whether the handshake completed; it never goes back.
         */
        private volatile boolean established;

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
            this.inbox = connection.inbox(this);
        }

        /**
         * A packet of an established session goes to its inbox; a handshake packet is
         * fed here, and the session sends once the socket has no more packets to read.
         * @param remote Address of the client
         * @param cipher Packet
         * @throws IOException When quiche refuses a handshake packet
         */
        @Override
        public void feed(final SocketAddress remote, final ByteBuffer cipher) throws IOException {
            if (this.established) {
                this.inbox.offer(remote, cipher);
            } else {
                super.feed(remote, cipher);
                this.owner.fed(this);
            }
        }

        /**
         * Jetty runs this after a packet of an established session: the inbox's worker
         * feeds the waiting packets, sends, and has the stream tasks produced.
         */
        @Override
        public void produce() {
            this.inbox.produce();
        }

        /**
         * Whether the handshake completed. Jetty asks after every packet, and quiche
         * answers under the session's lock that the worker holds while it feeds; once
         * true, quiche is not asked again.
         * @return Whether established
         */
        @Override
        public boolean isConnectionEstablished() {
            if (!this.established) {
                this.established = super.isConnectionEstablished();
            }
            return this.established;
        }

        /**
         * What the inbox's worker does for this session.
         * @since 2.2.21
         */
        private final class Worker implements QuicInbox.Target {

            @Override
            public void feed(final SocketAddress remote, final ByteBuffer cipher)
                throws IOException {
                AnsweringSession.super.feed(remote, cipher);
            }

            @Override
            public void send() {
                AnsweringSession.this.flush();
            }

            @Override
            public void streams() {
                AnsweringSession.this.dispatch();
            }

            /**
             * Close the session as Jetty does when quiche refuses a packet
             * ({@code ServerQuicheSession.process}).
             * @param err Refusal
             */
            @Override
            public void fail(final Throwable err) {
                AnsweringSession.this.disconnect(
                    new ConnectionCloseFrame(
                        ErrorCode.CONNECTION_REFUSED_ERROR.code(), "session_failure"
                    ),
                    err, Promise.Invocable.noop()
                );
            }
        }
    }
}
