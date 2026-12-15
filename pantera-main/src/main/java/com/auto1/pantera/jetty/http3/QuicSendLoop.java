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

import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import org.eclipse.jetty.util.Callback;

/**
 * Where the writes of a QUIC listener run, so that no connection waits for the others
 * to stop sending.
 *
 * <p>Jetty 12.1.16's listener ({@code ServerQuicheConnection}) writes the datagrams of
 * every connection through one queue. The thread whose write finds the queue idle
 * writes it until it is empty, and completes each write on that thread: the connection
 * of a completed write sends its next datagram from there, which joins the queue. While
 * many connections transfer, the queue does not empty, and the thread stays in that
 * loop. When it is a connection's own send, that connection cannot send again until the
 * loop ends, since its send has not returned: it sends no acknowledgement and no data,
 * and the client backs off. With 70 uploads of 4 MiB at once, one upload waited 15 s
 * this way, until the others were done.
 *
 * <p>A write from outside the loop is therefore handed to the executor, and the send
 * returns at once; the executor's thread may start the loop. A write from inside the
 * loop, which only joins the queue, runs at once.
 * @since 2.2.21
 */
final class QuicSendLoop {

    /**
     * The loop this thread runs, if any.
     */
    private static final ThreadLocal<QuicSendLoop> RUNNING = new ThreadLocal<>();

    /**
     * Runs the writes from outside the loop.
     */
    private final Executor executor;

    /**
     * Ctor.
     * @param executor Runs the writes from outside the loop
     */
    QuicSendLoop(final Executor executor) {
        this.executor = executor;
    }

    /**
     * Run a write: at once inside the loop, on the executor otherwise.
     * @param write The write
     * @param callback Its callback, failed when the write cannot run
     */
    void write(final Runnable write, final Callback callback) {
        if (QuicSendLoop.RUNNING.get() == this) { // NOPMD CompareObjectsWithEquals - intentional identity check (this thread runs this listener's loop)
            QuicSendLoop.run(write, callback);
        } else {
            try {
                this.executor.execute(
                    () -> {
                        QuicSendLoop.RUNNING.set(this);
                        try {
                            QuicSendLoop.run(write, callback);
                        } finally {
                            QuicSendLoop.RUNNING.remove();
                        }
                    }
                );
            } catch (final RejectedExecutionException err) {
                callback.failed(err);
            }
        }
    }

    /**
     * Run a write; a write that throws fails its callback.
     * @param write The write
     * @param callback Its callback
     */
    private static void run(final Runnable write, final Callback callback) {
        try {
            write.run();
        } catch (final RuntimeException err) {
            callback.failed(err);
        }
    }
}
