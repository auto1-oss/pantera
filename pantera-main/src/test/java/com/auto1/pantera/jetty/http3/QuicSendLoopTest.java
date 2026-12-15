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

import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.eclipse.jetty.util.Callback;
import org.eclipse.jetty.util.IteratingCallback;
import org.hamcrest.MatcherAssert;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Test of {@link QuicSendLoop}. The listener and the connections are modelled on Jetty
 * 12.1.16: the listener writes the datagrams of every connection through one
 * {@link IteratingCallback}, and each connection sends one datagram at a time through
 * its own.
 * @since 2.2.21
 */
@Timeout(30)
final class QuicSendLoopTest {

    /**
     * A connection whose write found the listener idle sends its next datagram while
     * the other connections keep the listener writing.
     * @throws Exception On a failure
     */
    @Test
    void connectionSendsAgainWhileOthersKeepTheListenerWriting() throws Exception {
        final ExecutorService pool = Executors.newCachedThreadPool();
        final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
        final AtomicBoolean busy = new AtomicBoolean(true);
        try {
            final QuicSendLoop loop = new QuicSendLoop(pool);
            final Listener listener = new Listener();
            for (int idx = 0; idx < 4; idx += 1) {
                new Busy(loop, listener, busy).iterate();
            }
            timer.schedule(() -> busy.set(false), 2L, TimeUnit.SECONDS);
            final Datagrams one = new Datagrams(loop, listener, busy, 2);
            one.iterate();
            MatcherAssert.assertThat(
                "the connection sent its two datagrams",
                one.done.await(10L, TimeUnit.SECONDS), Matchers.is(true)
            );
            MatcherAssert.assertThat(
                "the connection did not wait for the others to stop sending",
                one.whileBusy, Matchers.is(true)
            );
        } finally {
            busy.set(false);
            timer.shutdownNow();
            pool.shutdownNow();
        }
    }

    @Test
    void writeFromOutsideTheLoopRunsOnTheExecutor() {
        final List<Runnable> tasks = new ArrayList<>(1);
        final List<String> ran = new ArrayList<>(1);
        new QuicSendLoop(tasks::add).write(() -> ran.add("write"), Callback.NOOP);
        MatcherAssert.assertThat("not run by the caller", ran, Matchers.empty());
        MatcherAssert.assertThat("handed to the executor", tasks, Matchers.hasSize(1));
        tasks.get(0).run();
        MatcherAssert.assertThat("run by the executor", ran, Matchers.contains("write"));
    }

    @Test
    void writeInsideTheLoopRunsAtOnce() {
        final List<Runnable> tasks = new ArrayList<>(1);
        final List<String> ran = new ArrayList<>(3);
        final QuicSendLoop loop = new QuicSendLoop(tasks::add);
        loop.write(
            () -> {
                ran.add("outer");
                loop.write(() -> ran.add("inner"), Callback.NOOP);
                ran.add("outer done");
            },
            Callback.NOOP
        );
        tasks.get(0).run();
        MatcherAssert.assertThat(
            "the inner write ran inside the outer one",
            ran, Matchers.contains("outer", "inner", "outer done")
        );
        MatcherAssert.assertThat("one task only", tasks, Matchers.hasSize(1));
    }

    @Test
    void refusedWriteFailsItsCallback() {
        final RejectedExecutionException refusal = new RejectedExecutionException("stopped");
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        new QuicSendLoop(
            task -> {
                throw refusal;
            }
        ).write(() -> { }, Callback.from(() -> { }, failure::set));
        MatcherAssert.assertThat(failure.get(), Matchers.sameInstance(refusal));
    }

    @Test
    void failedWriteFailsItsCallback() {
        final IllegalStateException broken = new IllegalStateException("broken");
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        new QuicSendLoop(Runnable::run).write(
            () -> {
                throw broken;
            },
            Callback.from(() -> { }, failure::set)
        );
        MatcherAssert.assertThat(failure.get(), Matchers.sameInstance(broken));
    }

    /**
     * The listener, as Jetty's {@code ServerQuicheConnection.Flusher}: a write joins the
     * queue, and the thread that finds the queue idle writes it until it is empty,
     * completing each write (a UDP send completes at once) on that thread.
     * @since 2.2.21
     */
    private static final class Listener extends IteratingCallback {

        /**
         * Writes waiting.
         */
        private final Queue<Callback> queue = new ConcurrentLinkedQueue<>();

        /**
         * The write being written.
         */
        private Callback current;

        /**
         * Write a datagram.
         * @param callback Its callback
         */
        void write(final Callback callback) {
            this.queue.offer(callback);
            this.iterate();
        }

        /**
         * A datagram that waits for the listener without starting it.
         * @param callback Its callback
         */
        void waiting(final Callback callback) {
            this.queue.offer(callback);
        }

        @Override
        protected Action process() {
            this.current = this.queue.poll();
            final Action action;
            if (this.current == null) {
                action = Action.IDLE;
            } else {
                this.succeeded();
                action = Action.SCHEDULED;
            }
            return action;
        }

        @Override
        protected void onSuccess() {
            this.current.succeeded();
        }
    }

    /**
     * A connection that sends while {@code busy}; its first datagram already waits for
     * the listener.
     * @since 2.2.21
     */
    private static final class Busy extends IteratingCallback {

        /**
         * Where writes run.
         */
        private final QuicSendLoop loop;

        /**
         * The listener.
         */
        private final Listener listener;

        /**
         * Whether to keep sending.
         */
        private final AtomicBoolean busy;

        /**
         * Whether the first datagram was queued.
         */
        private boolean started;

        /**
         * Ctor.
         * @param loop Where writes run
         * @param listener The listener
         * @param busy Whether to keep sending
         */
        Busy(final QuicSendLoop loop, final Listener listener, final AtomicBoolean busy) {
            this.loop = loop;
            this.listener = listener;
            this.busy = busy;
        }

        @Override
        protected Action process() {
            final Action action;
            if (!this.busy.get()) {
                action = Action.IDLE;
            } else if (this.started) {
                this.loop.write(() -> this.listener.write(this), this);
                action = Action.SCHEDULED;
            } else {
                this.started = true;
                this.listener.waiting(this);
                action = Action.SCHEDULED;
            }
            return action;
        }
    }

    /**
     * A connection that sends a few datagrams, one at a time.
     * @since 2.2.21
     */
    private static final class Datagrams extends IteratingCallback {

        /**
         * Counts down when every datagram was sent.
         */
        private final CountDownLatch done = new CountDownLatch(1);

        /**
         * Where writes run.
         */
        private final QuicSendLoop loop;

        /**
         * The listener.
         */
        private final Listener listener;

        /**
         * Whether the other connections still send.
         */
        private final AtomicBoolean busy;

        /**
         * Datagrams left.
         */
        private int left;

        /**
         * Whether the other connections still sent when the last datagram was.
         */
        private volatile boolean whileBusy;

        /**
         * Ctor.
         * @param loop Where writes run
         * @param listener The listener
         * @param busy Whether the other connections still send
         * @param count Datagrams to send
         */
        Datagrams(
            final QuicSendLoop loop, final Listener listener, final AtomicBoolean busy,
            final int count
        ) {
            this.loop = loop;
            this.listener = listener;
            this.busy = busy;
            this.left = count;
        }

        @Override
        protected Action process() {
            final Action action;
            if (this.left == 0) {
                this.whileBusy = this.busy.get();
                this.done.countDown();
                action = Action.SUCCEEDED;
            } else {
                this.left -= 1;
                this.loop.write(() -> this.listener.write(this), this);
                action = Action.SCHEDULED;
            }
            return action;
        }
    }
}
