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

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A UDP relay between one QUIC client and a server on {@code 127.0.0.1}, that can lose
 * the server's datagrams for a while, as a full UDP receive buffer or a lossy network
 * does.
 *
 * <p>The client connects to {@link #port()}; the relay passes every datagram of the
 * client to the server and every datagram of the server to the client, except the
 * server's datagrams during {@link #loseReplies(Duration)}.</p>
 *
 * @since 2.2.21
 */
public final class LossyUdpRelay implements AutoCloseable {

    /**
     * Largest datagram relayed.
     */
    private static final int MAX = 65_535;

    /**
     * Socket that faces both the client and the server.
     */
    private final DatagramSocket socket;

    /**
     * Server address.
     */
    private final InetSocketAddress server;

    /**
     * Relay thread.
     */
    private final Thread thread;

    /**
     * Server datagrams lost so far.
     */
    private final AtomicInteger lost;

    /**
     * Until when (in {@link System#nanoTime()}) the server's datagrams are lost.
     */
    private volatile long until;

    /**
     * The client's address, once it sent a datagram.
     */
    private volatile SocketAddress client;

    /**
     * Ctor.
     * @param port UDP port of the server on {@code 127.0.0.1}
     * @throws IOException When the relay socket cannot be opened
     */
    public LossyUdpRelay(final int port) throws IOException {
        this.server = new InetSocketAddress(InetAddress.getLoopbackAddress(), port);
        this.socket = new DatagramSocket(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        this.socket.setSoTimeout(100);
        this.lost = new AtomicInteger();
        this.until = System.nanoTime();
        this.thread = new Thread(this::relay, "lossy-udp-relay");
        this.thread.setDaemon(true);
        this.thread.start();
    }

    /**
     * Port the client connects to.
     * @return UDP port on {@code 127.0.0.1}
     */
    public int port() {
        return this.socket.getLocalPort();
    }

    /**
     * Lose every datagram the server sends from now on, for a while.
     * @param time How long
     */
    public void loseReplies(final Duration time) {
        this.until = System.nanoTime() + time.toNanos();
    }

    /**
     * Server datagrams lost so far.
     * @return Datagram count
     */
    public int lost() {
        return this.lost.get();
    }

    @Override
    public void close() throws InterruptedException {
        this.socket.close();
        this.thread.join(1000L);
    }

    /**
     * Pass datagrams on until the socket is closed.
     */
    private void relay() {
        final byte[] buf = new byte[LossyUdpRelay.MAX];
        while (!this.socket.isClosed()) {
            final DatagramPacket packet = new DatagramPacket(buf, buf.length);
            try {
                this.socket.receive(packet);
                if (this.server.equals(packet.getSocketAddress())) {
                    final SocketAddress peer = this.client;
                    if (System.nanoTime() - this.until < 0L) {
                        this.lost.incrementAndGet();
                    } else if (peer != null) {
                        this.socket.send(
                            new DatagramPacket(packet.getData(), packet.getLength(), peer)
                        );
                    }
                } else {
                    this.client = packet.getSocketAddress();
                    this.socket.send(
                        new DatagramPacket(packet.getData(), packet.getLength(), this.server)
                    );
                }
            } catch (final SocketTimeoutException ignored) {
                // Look at the socket again.
            } catch (final IOException ex) {
                if (!this.socket.isClosed()) {
                    throw new IllegalStateException(ex);
                }
            }
        }
    }
}
