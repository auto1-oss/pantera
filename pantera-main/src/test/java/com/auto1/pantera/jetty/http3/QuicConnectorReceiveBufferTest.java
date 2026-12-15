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
import java.io.IOException;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketAddress;
import java.net.SocketOption;
import java.net.StandardSocketOptions;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.nio.channels.MembershipKey;
import java.nio.channels.spi.SelectorProvider;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.eclipse.jetty.quic.quiche.server.QuicheServerQuicConfiguration;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.util.ssl.SslContextFactory;
import org.hamcrest.MatcherAssert;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link QuicConnector} asks for the UDP receive buffer and logs a smaller one than
 * asked for, comparing what the system really granted.
 *
 * @since 2.2.21
 */
final class QuicConnectorReceiveBufferTest {

    /**
     * Event action of the warning.
     */
    private static final String ACTION = "http3_receive_buffer";

    /**
     * Buffer asked for, 7 MiB.
     */
    private static final int ASKED = 7 * 1024 * 1024;

    /**
     * Directory for the PEM files of the QUIC configuration.
     */
    @TempDir
    Path pem;

    @Test
    void warnsWhenLinuxGrantsLessThanAsked() throws Exception {
        // rmem_max of 4 MiB: Linux grants 4 MiB and reports 8 MiB, more than
        // the 7 MiB asked for.
        final FakeChannel channel = new FakeChannel(8 * 1024 * 1024);
        try (LogCapture logs = LogCapture.of(Http3Exchange.LOGGER)) {
            this.connector(QuicConnectorReceiveBufferTest.ASKED, true).sized(channel);
            final List<Map<String, Object>> warns = logs.action(QuicConnectorReceiveBufferTest.ACTION);
            MatcherAssert.assertThat("one WARN", warns, Matchers.hasSize(1));
            MatcherAssert.assertThat(
                String.valueOf(warns.get(0).get("message")),
                Matchers.startsWith("HTTP/3 UDP receive buffer is 4194304 bytes, below the 7340032")
            );
        }
        MatcherAssert.assertThat("asked for", channel.asked, Matchers.contains(7340032));
    }

    @Test
    void noWarningWhenLinuxGrantsWhatWasAsked() throws Exception {
        try (LogCapture logs = LogCapture.of(Http3Exchange.LOGGER)) {
            this.connector(QuicConnectorReceiveBufferTest.ASKED, true)
                .sized(new FakeChannel(2 * QuicConnectorReceiveBufferTest.ASKED));
            MatcherAssert.assertThat(
                logs.action(QuicConnectorReceiveBufferTest.ACTION), Matchers.empty()
            );
        }
    }

    @Test
    void warnsWhenAnotherSystemGrantsLess() throws Exception {
        try (LogCapture logs = LogCapture.of(Http3Exchange.LOGGER)) {
            this.connector(QuicConnectorReceiveBufferTest.ASKED, false)
                .sized(new FakeChannel(4 * 1024 * 1024));
            MatcherAssert.assertThat(
                logs.action(QuicConnectorReceiveBufferTest.ACTION), Matchers.hasSize(1)
            );
        }
    }

    @Test
    void zeroKeepsTheSystemSize() throws Exception {
        final FakeChannel channel = new FakeChannel(212_992);
        try (LogCapture logs = LogCapture.of(Http3Exchange.LOGGER)) {
            MatcherAssert.assertThat(
                this.connector(0, true).sized(channel), Matchers.sameInstance(channel)
            );
            MatcherAssert.assertThat(
                logs.action(QuicConnectorReceiveBufferTest.ACTION), Matchers.empty()
            );
        }
        MatcherAssert.assertThat("nothing asked for", channel.asked, Matchers.empty());
    }

    @Test
    void refusedSizeIsLoggedWithTheRefusal() throws Exception {
        final FakeChannel channel = new FakeChannel(212_992);
        channel.refuse = new IOException("No buffer space available");
        try (LogCapture logs = LogCapture.of(Http3Exchange.LOGGER)) {
            this.connector(QuicConnectorReceiveBufferTest.ASKED, false).sized(channel);
            final List<Map<String, Object>> warns = logs.action(QuicConnectorReceiveBufferTest.ACTION);
            MatcherAssert.assertThat("one WARN", warns, Matchers.hasSize(1));
            MatcherAssert.assertThat(
                warns.get(0).get("error.message"),
                Matchers.equalTo("No buffer space available")
            );
        }
        MatcherAssert.assertThat("socket kept open", channel.isOpen(), Matchers.is(true));
    }

    @Test
    void socketIsClosedWhenItsSizeCannotBeRead() throws Exception {
        final FakeChannel channel = new FakeChannel(0);
        channel.unreadable = new IOException("Bad file descriptor");
        final IOException err = Assertions.assertThrows(
            IOException.class,
            () -> this.connector(QuicConnectorReceiveBufferTest.ASKED, true).sized(channel)
        );
        MatcherAssert.assertThat(err.getMessage(), Matchers.equalTo("Bad file descriptor"));
        MatcherAssert.assertThat("socket closed", channel.isOpen(), Matchers.is(false));
    }

    /**
     * Connector under test.
     * @param buffer Buffer to ask for
     * @param linux Whether the system reports twice what it grants
     * @return Connector
     * @throws IOException On a PEM directory failure
     */
    private QuicConnector connector(final int buffer, final boolean linux) throws IOException {
        return new QuicConnector(
            new Server(), new SslContextFactory.Server(),
            new QuicheServerQuicConfiguration(Files.createDirectories(this.pem)),
            buffer, linux
        );
    }

    /**
     * A socket whose receive buffer reads as given.
     * @since 2.2.21
     */
    private static final class FakeChannel extends DatagramChannel {

        /**
         * Sizes asked for.
         */
        private final List<Integer> asked = new ArrayList<>();

        /**
         * Receive buffer the socket reports.
         */
        private final int reported;

        /**
         * Failure of setting the size, if any.
         */
        private IOException refuse;

        /**
         * Failure of reading the size, if any.
         */
        private IOException unreadable;

        /**
         * Ctor.
         * @param reported Receive buffer the socket reports
         */
        FakeChannel(final int reported) {
            super(SelectorProvider.provider());
            this.reported = reported;
        }

        @Override
        public <T> DatagramChannel setOption(final SocketOption<T> name, final T value)
            throws IOException {
            if (this.refuse != null) {
                throw this.refuse;
            }
            if (StandardSocketOptions.SO_RCVBUF.equals(name)) {
                this.asked.add((Integer) value);
            }
            return this;
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> T getOption(final SocketOption<T> name) throws IOException {
            if (this.unreadable != null) {
                throw this.unreadable;
            }
            return (T) Integer.valueOf(this.reported);
        }

        @Override
        public Set<SocketOption<?>> supportedOptions() {
            return Set.of(StandardSocketOptions.SO_RCVBUF);
        }

        @Override
        public DatagramChannel bind(final SocketAddress local) {
            throw new UnsupportedOperationException();
        }

        @Override
        public DatagramSocket socket() {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean isConnected() {
            return false;
        }

        @Override
        public DatagramChannel connect(final SocketAddress remote) {
            throw new UnsupportedOperationException();
        }

        @Override
        public DatagramChannel disconnect() {
            return this;
        }

        @Override
        public SocketAddress getRemoteAddress() {
            return null;
        }

        @Override
        public SocketAddress receive(final ByteBuffer dst) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int send(final ByteBuffer src, final SocketAddress target) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int read(final ByteBuffer dst) {
            throw new UnsupportedOperationException();
        }

        @Override
        public long read(final ByteBuffer[] dsts, final int offset, final int length) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int write(final ByteBuffer src) {
            throw new UnsupportedOperationException();
        }

        @Override
        public long write(final ByteBuffer[] srcs, final int offset, final int length) {
            throw new UnsupportedOperationException();
        }

        @Override
        public SocketAddress getLocalAddress() {
            return null;
        }

        @Override
        public MembershipKey join(final InetAddress group, final NetworkInterface iface) {
            throw new UnsupportedOperationException();
        }

        @Override
        public MembershipKey join(
            final InetAddress group, final NetworkInterface iface, final InetAddress source
        ) {
            throw new UnsupportedOperationException();
        }

        @Override
        protected void implCloseSelectableChannel() {
            // Nothing to release.
        }

        @Override
        protected void implConfigureBlocking(final boolean block) {
            // Nothing to configure.
        }
    }
}
