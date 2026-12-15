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
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.eclipse.jetty.io.ByteBufferPool;
import org.eclipse.jetty.io.RetainableByteBuffer;
import org.eclipse.jetty.util.BufferUtil;

/**
 * Packets of one QUIC connection, taken off the thread that reads the listening socket
 * and handed to quiche on a worker.
 *
 * <p>One thread reads the UDP socket of a listener for every connection. Jetty 12.1.16
 * hands each packet to quiche on that thread, under the connection's lock, before it
 * reads the next one; a connection busy in quiche, or a client sending fast, then holds
 * up every other connection, and the socket's receive buffer overflows. Here the reader
 * only copies the packet of an established connection into a pooled buffer; one worker
 * per connection feeds the waiting packets to quiche in the order they came, sends what
 * quiche has to send once it fed them all, as quiche's own examples do, and then lets
 * Jetty produce the stream tasks on another thread, so a stream that is busy never
 * holds up the packets of its own connection.</p>
 *
 * <p>The packets waiting in every inbox of a listener are limited; a packet over the
 * limit is dropped, as a full socket buffer would drop it, and QUIC sends it again.</p>
 *
 * @since 2.2.21
 */
final class QuicInbox {

    /**
     * The connection the packets are for.
     */
    private final Target target;

    /**
     * Runs the worker.
     */
    private final Executor executor;

    /**
     * Buffers for the copies.
     */
    private final ByteBufferPool pool;

    /**
     * Bytes waiting in every inbox of the listener.
     */
    private final AtomicLong held;

    /**
     * Most bytes every inbox of the listener may hold.
     */
    private final long limit;

    /**
     * Packets waiting.
     */
    private final Queue<Packet> packets;

    /**
     * Whether a worker runs or is about to run.
     */
    private final AtomicBoolean scheduled;

    /**
     * Whether quiche refused a packet: the connection is failed.
     */
    private volatile boolean failed;

    /**
     * Ctor.
     * @param target The connection the packets are for
     * @param executor Runs the worker
     * @param pool Buffers for the copies
     * @param held Bytes waiting in every inbox of the listener
     * @param limit Most bytes every inbox of the listener may hold
     * @checkstyle ParameterNumberCheck (5 lines)
     */
    QuicInbox(
        final Target target, final Executor executor, final ByteBufferPool pool,
        final AtomicLong held, final long limit
    ) {
        this.target = target;
        this.executor = executor;
        this.pool = pool;
        this.held = held;
        this.limit = limit;
        this.packets = new ConcurrentLinkedQueue<>();
        this.scheduled = new AtomicBoolean();
    }

    /**
     * Take a packet for the worker. Called by the one thread that reads the socket; the
     * packet is copied and consumed.
     * @param remote Address of the client
     * @param cipher Packet
     * @return Whether it was taken; false when it was dropped
     */
    boolean offer(final SocketAddress remote, final ByteBuffer cipher) {
        final int size = cipher.remaining();
        final boolean taken;
        if (this.failed || this.held.addAndGet(size) > this.limit) {
            if (!this.failed) {
                this.held.addAndGet(-size);
            }
            cipher.position(cipher.limit());
            taken = false;
        } else {
            final RetainableByteBuffer copy = this.pool.acquire(size, true);
            final ByteBuffer bytes = copy.getByteBuffer();
            final int pos = BufferUtil.flipToFill(bytes);
            bytes.put(cipher);
            BufferUtil.flipToFlush(bytes, pos);
            this.packets.add(new Packet(remote, copy, size));
            taken = this.schedule();
        }
        return taken;
    }

    /**
     * Have the worker send for the connection and produce its stream tasks, after any
     * packet waiting.
     */
    void produce() {
        this.schedule();
    }

    /**
     * Start a worker unless one runs.
     * @return False when the executor refused the worker; the waiting packets are
     *  dropped then
     */
    private boolean schedule() {
        boolean started = true;
        if (this.scheduled.compareAndSet(false, true)) {
            try {
                this.executor.execute(this::work);
            } catch (final RejectedExecutionException err) {
                this.drop();
                this.scheduled.set(false);
                started = false;
            }
        }
        return started;
    }

    /**
     * Feed the waiting packets in order, send, and produce the stream tasks; again while
     * packets came in the meantime.
     */
    private void work() {
        do {
            try {
                this.feed();
                if (!this.failed) {
                    try {
                        this.target.send();
                    } catch (final RuntimeException err) {
                        QuicConnector.sendFailed(err);
                    }
                    this.target.streams();
                }
            } finally {
                this.scheduled.set(false);
            }
        } while (!this.packets.isEmpty() && this.scheduled.compareAndSet(false, true));
    }

    /**
     * Feed the waiting packets to quiche; on a refusal fail the connection and drop the
     * rest.
     */
    private void feed() {
        Packet next = this.packets.poll();
        while (next != null) {
            try {
                if (!this.failed) {
                    this.target.feed(next.remote, next.buffer.getByteBuffer());
                }
            } catch (final IOException | RuntimeException err) {
                this.failed = true;
                this.target.fail(err);
            } finally {
                next.buffer.release();
                this.held.addAndGet(-next.size);
            }
            next = this.packets.poll();
        }
    }

    /**
     * Release every waiting packet.
     */
    private void drop() {
        Packet next = this.packets.poll();
        while (next != null) {
            next.buffer.release();
            this.held.addAndGet(-next.size);
            next = this.packets.poll();
        }
    }

    /**
     * The connection the packets are for.
     * @since 2.2.21
     */
    interface Target {

        /**
         * Hand a packet to quiche.
         * @param remote Address of the client
         * @param cipher Packet
         * @throws IOException When quiche refuses it
         */
        void feed(SocketAddress remote, ByteBuffer cipher) throws IOException;

        /**
         * Send what quiche has to send.
         */
        void send();

        /**
         * Have the stream tasks produced on another thread.
         */
        void streams();

        /**
         * Fail the connection: quiche refused a packet.
         * @param err Refusal
         */
        void fail(Throwable err);
    }

    /**
     * A packet waiting.
     * @param remote Address of the client
     * @param buffer Copy of the packet
     * @param size Bytes
     * @since 2.2.21
     */
    private record Packet(SocketAddress remote, RetainableByteBuffer buffer, int size) {
    }
}
