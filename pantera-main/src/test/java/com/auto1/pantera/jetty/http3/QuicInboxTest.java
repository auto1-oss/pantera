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
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.eclipse.jetty.io.ArrayByteBufferPool;
import org.hamcrest.MatcherAssert;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * {@link QuicInbox} takes the packets of one QUIC connection off the thread that reads
 * the listening socket, and hands them to quiche on a worker, one worker at a time.
 *
 * @since 2.2.21
 */
@Timeout(value = 60L, unit = TimeUnit.SECONDS)
final class QuicInboxTest {

    /**
     * Address of the client.
     */
    private static final SocketAddress CLIENT = new InetSocketAddress("127.0.0.1", 50_000);

    /**
     * Size of a packet.
     */
    private static final int PACKET = 1200;

    /**
     * Workers.
     */
    private final ExecutorService workers = Executors.newCachedThreadPool();

    /**
     * Buffer pool that keeps account of what it lent.
     */
    private final ArrayByteBufferPool.Tracking pool = new ArrayByteBufferPool.Tracking();

    /**
     * Bytes held by every inbox of the listener.
     */
    private final AtomicLong held = new AtomicLong();

    @AfterEach
    void stop() throws InterruptedException {
        this.workers.shutdownNow();
        MatcherAssert.assertThat(
            "workers stopped", this.workers.awaitTermination(10L, TimeUnit.SECONDS),
            Matchers.is(true)
        );
    }

    @Test
    void readerIsNotHeldByABusyConnection() throws Exception {
        final Recorder target = new Recorder();
        target.gate = new CountDownLatch(1);
        final QuicInbox inbox = this.inbox(target, 1L << 20);
        final long begin = System.nanoTime();
        for (int idx = 0; idx < 3; idx += 1) {
            MatcherAssert.assertThat(
                "packet taken", inbox.offer(QuicInboxTest.CLIENT, QuicInboxTest.packet(idx)),
                Matchers.is(true)
            );
        }
        MatcherAssert.assertThat(
            "the reader went on while quiche was busy with the connection",
            TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin),
            Matchers.lessThan(1000L)
        );
        MatcherAssert.assertThat(
            "packets wait for the worker", this.held.get(), Matchers.greaterThan(0L)
        );
        target.gate.countDown();
        target.await(3, 1);
        MatcherAssert.assertThat(
            "fed in order, then sent once and the stream tasks started once",
            target.calls, Matchers.contains("feed 0", "feed 1", "feed 2", "send", "streams")
        );
        this.assertNothingHeld();
    }

    @Test
    void packetIsCopiedBeforeTheReaderReusesItsBuffer() throws Exception {
        final Recorder target = new Recorder();
        target.gate = new CountDownLatch(1);
        final QuicInbox inbox = this.inbox(target, 1L << 20);
        final ByteBuffer reused = QuicInboxTest.packet(7);
        inbox.offer(QuicInboxTest.CLIENT, reused);
        MatcherAssert.assertThat("packet consumed", reused.hasRemaining(), Matchers.is(false));
        reused.clear();
        reused.put(0, (byte) 99);
        target.gate.countDown();
        target.await(1, 1);
        MatcherAssert.assertThat(target.calls, Matchers.contains("feed 7", "send", "streams"));
        this.assertNothingHeld();
    }

    @Test
    void packetOverTheLimitIsDropped() throws Exception {
        final Recorder target = new Recorder();
        target.gate = new CountDownLatch(1);
        final QuicInbox inbox = this.inbox(target, 2L * QuicInboxTest.PACKET);
        MatcherAssert.assertThat(
            inbox.offer(QuicInboxTest.CLIENT, QuicInboxTest.packet(0)), Matchers.is(true)
        );
        MatcherAssert.assertThat(
            inbox.offer(QuicInboxTest.CLIENT, QuicInboxTest.packet(1)), Matchers.is(true)
        );
        final ByteBuffer third = QuicInboxTest.packet(2);
        MatcherAssert.assertThat(
            "the listener holds as much as it may", inbox.offer(QuicInboxTest.CLIENT, third),
            Matchers.is(false)
        );
        MatcherAssert.assertThat("dropped packet consumed", third.hasRemaining(), Matchers.is(false));
        target.gate.countDown();
        target.await(2, 1);
        MatcherAssert.assertThat(
            target.calls, Matchers.contains("feed 0", "feed 1", "send", "streams")
        );
        this.assertNothingHeld();
        MatcherAssert.assertThat(
            "taken again once there is room",
            inbox.offer(QuicInboxTest.CLIENT, QuicInboxTest.packet(3)), Matchers.is(true)
        );
        target.await(3, 2);
        this.assertNothingHeld();
    }

    @Test
    void failedFeedFailsTheConnectionAndReleasesItsPackets() throws Exception {
        final Recorder target = new Recorder();
        target.gate = new CountDownLatch(1);
        target.refuse = 1;
        final QuicInbox inbox = this.inbox(target, 1L << 20);
        for (int idx = 0; idx < 4; idx += 1) {
            inbox.offer(QuicInboxTest.CLIENT, QuicInboxTest.packet(idx));
        }
        target.gate.countDown();
        MatcherAssert.assertThat(
            "connection failed", target.failed.await(10L, TimeUnit.SECONDS), Matchers.is(true)
        );
        QuicInboxTest.awaitZero(this.held);
        MatcherAssert.assertThat(
            "nothing fed after the failure, nothing sent",
            target.calls, Matchers.contains("feed 0", "feed 1", "fail")
        );
        MatcherAssert.assertThat(
            "a failed connection takes no packet",
            inbox.offer(QuicInboxTest.CLIENT, QuicInboxTest.packet(9)), Matchers.is(false)
        );
        this.assertNothingHeld();
    }

    @Test
    void failedSendIsLoggedAndStreamsStillRun() throws Exception {
        final Recorder target = new Recorder();
        target.sendFails = true;
        final QuicInbox inbox = this.inbox(target, 1L << 20);
        try (LogCapture logs = LogCapture.of(Http3Exchange.LOGGER)) {
            inbox.offer(QuicInboxTest.CLIENT, QuicInboxTest.packet(0));
            target.await(1, 1);
            final List<java.util.Map<String, Object>> warns = logs.action("http3_send");
            MatcherAssert.assertThat("one WARN", warns, Matchers.hasSize(1));
        }
        MatcherAssert.assertThat(target.calls, Matchers.contains("feed 0", "send", "streams"));
        target.sendFails = false;
        inbox.offer(QuicInboxTest.CLIENT, QuicInboxTest.packet(1));
        target.await(2, 2);
        this.assertNothingHeld();
    }

    @Test
    void rejectedWorkerReleasesThePacketsAndTriesAgain() throws Exception {
        final Recorder target = new Recorder();
        final AtomicInteger rejections = new AtomicInteger(1);
        final QuicInbox inbox = new QuicInbox(
            target,
            task -> {
                if (rejections.getAndDecrement() > 0) {
                    throw new RejectedExecutionException("stopping");
                }
                this.workers.execute(task);
            },
            this.pool, this.held, 1L << 20
        );
        MatcherAssert.assertThat(
            "no worker took it", inbox.offer(QuicInboxTest.CLIENT, QuicInboxTest.packet(0)),
            Matchers.is(false)
        );
        this.assertNothingHeld();
        MatcherAssert.assertThat(
            "the next packet gets a worker",
            inbox.offer(QuicInboxTest.CLIENT, QuicInboxTest.packet(1)), Matchers.is(true)
        );
        target.await(1, 1);
        MatcherAssert.assertThat(target.calls, Matchers.contains("feed 1", "send", "streams"));
        this.assertNothingHeld();
    }

    @Test
    void everyPacketIsFedOnceAndInOrder() throws Exception {
        final int packets = 50_000;
        final Recorder target = new Recorder();
        target.quiet = true;
        final QuicInbox inbox = this.inbox(target, Long.MAX_VALUE);
        for (int idx = 0; idx < packets; idx += 1) {
            inbox.offer(QuicInboxTest.CLIENT, QuicInboxTest.packet(idx));
            if (idx % 1000 == 0) {
                inbox.produce();
            }
        }
        target.await(packets, 1);
        QuicInboxTest.awaitZero(this.held);
        MatcherAssert.assertThat("fed once each", target.fed.get(), Matchers.is(packets));
        MatcherAssert.assertThat("fed in order", target.disorder.get(), Matchers.is(0));
        this.assertNothingHeld();
    }

    @Test
    void produceWithoutPacketsSendsAndStartsStreams() throws Exception {
        final Recorder target = new Recorder();
        final QuicInbox inbox = this.inbox(target, 1L << 20);
        inbox.produce();
        target.await(0, 1);
        MatcherAssert.assertThat(target.calls, Matchers.contains("send", "streams"));
    }

    /**
     * Inbox under test, on the test's workers.
     * @param target Connection
     * @param limit Bytes the listener may hold
     * @return Inbox
     */
    private QuicInbox inbox(final Recorder target, final long limit) {
        return new QuicInbox(target, this.workers, this.pool, this.held, limit);
    }

    /**
     * No packet held, no pooled buffer still lent.
     * @throws InterruptedException When interrupted
     */
    private void assertNothingHeld() throws InterruptedException {
        QuicInboxTest.awaitZero(this.held);
        final long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10L);
        while (!this.pool.getLeaks().isEmpty() && System.nanoTime() < end) {
            Thread.sleep(10L);
        }
        MatcherAssert.assertThat("pooled buffers released", this.pool.getLeaks(), Matchers.empty());
    }

    /**
     * Wait until the counter is zero.
     * @param counter Counter
     * @throws InterruptedException When interrupted
     */
    private static void awaitZero(final AtomicLong counter) throws InterruptedException {
        final long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10L);
        while (counter.get() != 0L && System.nanoTime() < end) {
            Thread.sleep(5L);
        }
        MatcherAssert.assertThat("bytes held", counter.get(), Matchers.is(0L));
    }

    /**
     * A packet whose first four bytes are its number.
     * @param number Number
     * @return Packet, ready to read
     */
    private static ByteBuffer packet(final int number) {
        final ByteBuffer packet = ByteBuffer.allocate(QuicInboxTest.PACKET);
        packet.putInt(0, number);
        return packet;
    }

    /**
     * A connection that records what the inbox asks of it.
     * @since 2.2.21
     */
    private static final class Recorder implements QuicInbox.Target {

        /**
         * Calls, in order, unless quiet.
         */
        private final List<String> calls = new CopyOnWriteArrayList<>();

        /**
         * Packets fed.
         */
        private final AtomicInteger fed = new AtomicInteger();

        /**
         * Times the stream tasks were started.
         */
        private final AtomicInteger streams = new AtomicInteger();

        /**
         * Packets fed out of order.
         */
        private final AtomicInteger disorder = new AtomicInteger();

        /**
         * Counted down on the failure.
         */
        private final CountDownLatch failed = new CountDownLatch(1);

        /**
         * Number of the last packet fed.
         */
        private volatile int last = -1;

        /**
         * Opened before the first packet is fed, if set.
         */
        private volatile CountDownLatch gate;

        /**
         * Number of the packet whose feed fails, or -1.
         */
        private volatile int refuse = -1;

        /**
         * Whether a send fails.
         */
        private volatile boolean sendFails;

        /**
         * Whether calls are not recorded.
         */
        private volatile boolean quiet;

        @Override
        public void feed(final SocketAddress remote, final ByteBuffer cipher) throws IOException {
            final CountDownLatch wait = this.gate;
            if (wait != null) {
                try {
                    wait.await();
                } catch (final InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new IOException(ex);
                }
            }
            final int number = cipher.getInt(cipher.position());
            cipher.position(cipher.limit());
            if (!this.quiet) {
                this.calls.add("feed " + number);
            }
            if (number != this.last + 1 && this.last >= 0) {
                this.disorder.incrementAndGet();
            }
            this.last = number;
            this.fed.incrementAndGet();
            if (number == this.refuse) {
                throw new IOException("failed to receive packet");
            }
        }

        @Override
        public void send() {
            if (!this.quiet) {
                this.calls.add("send");
            }
            if (this.sendFails) {
                throw new IllegalStateException("send failed");
            }
        }

        @Override
        public void streams() {
            if (!this.quiet) {
                this.calls.add("streams");
            }
            this.streams.incrementAndGet();
        }

        @Override
        public void fail(final Throwable err) {
            this.calls.add("fail");
            this.failed.countDown();
        }

        /**
         * Wait until packets were fed and streams were produced.
         * @param packets Packets fed, at least
         * @param starts Times the stream tasks were started, at least
         * @throws InterruptedException When interrupted
         */
        void await(final int packets, final int starts) throws InterruptedException {
            final long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(30L);
            while ((this.fed.get() < packets || this.streams.get() < starts)
                && System.nanoTime() < end) {
                Thread.sleep(2L);
            }
            MatcherAssert.assertThat("fed", this.fed.get(), Matchers.greaterThanOrEqualTo(packets));
            MatcherAssert.assertThat(
                "stream tasks started", this.streams.get(), Matchers.greaterThanOrEqualTo(starts)
            );
        }
    }
}
