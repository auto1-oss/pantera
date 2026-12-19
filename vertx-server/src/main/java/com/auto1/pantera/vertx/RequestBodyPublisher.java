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
package com.auto1.pantera.vertx;

import com.auto1.pantera.http.log.EcsLogger;
import io.netty.buffer.ByteBuf;
import io.vertx.core.Context;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.streams.ReadStream;
import java.nio.ByteBuffer;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.reactivestreams.Publisher;
import org.reactivestreams.Subscriber;
import org.reactivestreams.Subscription;

/**
 * Reactive-streams view of an inbound HTTP request body that confines every
 * interaction with the Vert.x {@link ReadStream} to the request's own context.
 *
 * <p>Replaces {@code HttpServerRequest#toFlowable()} on the streaming upload
 * path. That adapter forwards {@code Subscription.request(n)} straight into
 * {@code ReadStream.fetch(n)} on whatever thread the subscriber calls from —
 * for a file-storage upload, a rio writer thread. On HTTP/2,
 * {@code Http2ServerRequest.fetch} throws {@code IllegalStateException("Request
 * has already been read")} once the body's end has been delivered, and the
 * adapter only stops forwarding demand after its end handler ran: a writer
 * thread calling {@code request(n)} in between gets the exception thrown into
 * its own task (violating Reactive Streams §3.6/§3.16). rio's write loop dies
 * on it with its "running" flag still set, so the queued completion is never
 * processed, the save never completes, no response is sent and the client
 * waits until the connection idle timeout. HTTP/1.1's {@code fetch} has no such
 * check, which is why only HTTP/2 uploads hung.</p>
 *
 * <p>Here {@code request(n)} only accumulates demand and schedules a single
 * coalesced task on the request context; handler installation, {@code fetch},
 * cancellation and every downstream signal run on that context, serialized
 * with the stream's own end/reset delivery. A fetch can therefore never be
 * issued after the body ended, and {@code request}/{@code cancel} never throw
 * on the caller's thread.</p>
 *
 * <p>Single-use: one subscriber per request body.</p>
 *
 * <p>Once the subscriber lets go of the body (cancel, failure) or the request was
 * answered without it ({@link #discard(Runnable)}), the rest of the body is read
 * and thrown away, and its bytes and its end are still counted: {@link #ended()}
 * tells whether the body was read to its end, which decides whether an HTTP/1.x
 * connection can carry another request (see {@link UnreadBody}).</p>
 *
 * @since 2.2.11
 */
final class RequestBodyPublisher implements Publisher<ByteBuffer> {

    /**
     * Logger name.
     */
    private static final String LOGGER = "com.auto1.pantera.vertx";

    /**
     * Request body stream.
     */
    private final ReadStream<Buffer> stream;

    /**
     * Context the stream delivers its events on.
     */
    private final Context context;

    /**
     * Guards the single subscription.
     */
    private final AtomicBoolean subscribed;

    /**
     * Whether the body's end was read: delivered to the subscriber, or read
     * while the rest of the body was thrown away.
     */
    private final AtomicBoolean ended;

    /**
     * Declared length of the body, or -1 when it is not declared (chunked).
     */
    private final long declared;

    /**
     * Body bytes read so far: delivered to the subscriber or thrown away.
     */
    private final AtomicLong received;

    /**
     * The subscription, once there is one.
     */
    private final AtomicReference<BodySubscription> current;

    /**
     * Whether the rest of the body is being read and thrown away
     * (context-confined).
     */
    private boolean draining;

    /**
     * What to run once the body's end is read, or the stream fails, while the
     * body is thrown away (context-confined).
     */
    private Runnable whenDone;

    /**
     * Ctor for a body of unknown length. Must be called on {@code context}.
     * @param stream Request body stream
     * @param context Context the stream delivers its events on
     */
    RequestBodyPublisher(final ReadStream<Buffer> stream, final Context context) {
        this(stream, context, -1L);
    }

    /**
     * Ctor. Must be called on {@code context}: the stream is paused at once
     * so no body bytes are delivered before a subscriber asks for them.
     * @param stream Request body stream
     * @param context Context the stream delivers its events on
     * @param declared Declared length of the body, or -1 when it is not declared
     */
    RequestBodyPublisher(
        final ReadStream<Buffer> stream, final Context context, final long declared
    ) {
        this.stream = Objects.requireNonNull(stream, "stream must not be null");
        this.context = Objects.requireNonNull(context, "context must not be null");
        this.subscribed = new AtomicBoolean();
        this.ended = new AtomicBoolean();
        this.declared = declared;
        this.received = new AtomicLong();
        this.current = new AtomicReference<>();
        stream.pause();
    }

    /**
     * Whether the request body was read to its end: its end was read (delivered
     * to the subscriber, or read after the subscriber let go of the body), or
     * every declared byte was. The second covers a subscriber that cancels once it
     * has the declared length, before the end is signalled, as the S3 client does:
     * the connection then holds nothing more of this request. False while nobody
     * subscribed and while the body is still arriving.
     * @return True once the body was read to its end
     */
    boolean ended() {
        return this.ended.get()
            || this.declared >= 0L && this.received.get() >= this.declared;
    }

    /**
     * Body bytes read so far, delivered to the subscriber or thrown away.
     * @return Bytes
     */
    long received() {
        return this.received.get();
    }

    /**
     * Read the rest of the body and throw it away, then run {@code done} once the
     * body's end is read: at once when it already was, or when the stream fails
     * (the connection closed). A subscriber that still holds the body gets an
     * error, and a subscriber that comes later is refused: the request was
     * answered without its body. Callable from any thread.
     * @param done What to run once the body ended or failed
     */
    void discard(final Runnable done) {
        this.onContext(
            () -> {
                this.whenDone = done;
                this.subscribed.set(true);
                final BodySubscription sub = this.current.get();
                if (sub != null) {
                    sub.abandon();
                }
                if (!this.ended.get()) {
                    this.drain();
                }
                if (this.ended()) {
                    this.finish();
                }
            }
        );
    }

    @Override
    public void subscribe(final Subscriber<? super ByteBuffer> subscriber) {
        Objects.requireNonNull(subscriber, "subscriber must not be null");
        if (!this.subscribed.compareAndSet(false, true)) {
            subscriber.onSubscribe(new Rejected());
            subscriber.onError(
                new IllegalStateException("Request body allows only a single subscriber")
            );
            return;
        }
        final BodySubscription sub = new BodySubscription(subscriber);
        this.current.set(sub);
        subscriber.onSubscribe(sub);
        this.onContext(sub::install);
    }

    /**
     * Run {@code task} on the request context: inline when already there,
     * otherwise queued. Never throws on the caller's thread.
     * @param task Context-confined task
     */
    private void onContext(final Runnable task) {
        if (this.context.equals(Vertx.currentContext())) {
            task.run();
            return;
        }
        try {
            this.context.runOnContext(ignored -> task.run());
        } catch (final RuntimeException ex) {
            // Event loop shut down: the connection is gone with it.
            EcsLogger.debug(LOGGER)
                .message("Request body signal dropped: request context no longer accepts tasks")
                .eventCategory("web")
                .eventAction("request_body_signal")
                .eventOutcome("failure")
                .error(ex)
                .field("log.source", "application")
                .log();
        }
    }

    /**
     * Read the rest of the body and throw it away, counting its bytes and marking
     * its end, so the connection is not left paused. Runs on the context.
     */
    private void drain() {
        if (this.draining) {
            return;
        }
        this.draining = true;
        try {
            this.stream.handler(buffer -> this.received.addAndGet(buffer.length()));
            this.stream.endHandler(
                ignored -> {
                    this.ended.set(true);
                    this.finish();
                }
            );
            this.stream.exceptionHandler(ignored -> this.finish());
            this.stream.resume();
        } catch (final IllegalStateException ignored) {
            // The end was already read (HTTP/1.x refuses handlers then), or the
            // HTTP/2 stream ended or was reset: nothing is left to read.
            this.finish();
        }
    }

    /**
     * Run what waits for the end of a discarded body, once. Runs on the context.
     */
    private void finish() {
        final Runnable task = this.whenDone;
        this.whenDone = null;
        if (task != null) {
            task.run();
        }
    }

    /**
     * Copy a Vert.x buffer into a fresh heap {@link ByteBuffer}.
     * @param buffer Vert.x buffer
     * @return Independent, flipped byte buffer
     */
    private static ByteBuffer copy(final Buffer buffer) {
        final ByteBuf netty = buffer.getByteBuf();
        final ByteBuffer nio = ByteBuffer.allocate(netty.readableBytes());
        netty.getBytes(netty.readerIndex(), nio);
        nio.flip();
        return nio;
    }

    /**
     * Subscription handed to a rejected second subscriber.
     */
    private static final class Rejected implements Subscription {
        @Override
        public void request(final long amount) {
            // Already terminated with an error.
        }

        @Override
        public void cancel() {
            // Already terminated with an error.
        }
    }

    /**
     * The one subscription. Fields other than {@link #demand} and
     * {@link #scheduled} are confined to the request context.
     */
    private final class BodySubscription implements Subscription {

        /**
         * Downstream subscriber.
         */
        private final Subscriber<? super ByteBuffer> downstream;

        /**
         * Demand requested by the subscriber and not yet passed to fetch.
         */
        private final AtomicLong demand;

        /**
         * Whether a demand-forwarding task is already queued on the context.
         */
        private final AtomicBoolean scheduled;

        /**
         * Stream handlers installed (context-confined).
         */
        private boolean installed;

        /**
         * Terminated or cancelled (context-confined).
         */
        private boolean done;

        /**
         * Ctor.
         * @param downstream Downstream subscriber
         */
        BodySubscription(final Subscriber<? super ByteBuffer> downstream) {
            this.downstream = downstream;
            this.demand = new AtomicLong();
            this.scheduled = new AtomicBoolean();
        }

        @Override
        public void request(final long amount) {
            if (amount <= 0L) {
                RequestBodyPublisher.this.onContext(
                    () -> this.fail(
                        new IllegalArgumentException(
                            "Reactive Streams §3.9: request amount must be positive, got " + amount
                        )
                    )
                );
                return;
            }
            this.demand.accumulateAndGet(
                amount, (cur, add) -> cur + add < 0L ? Long.MAX_VALUE : cur + add
            );
            if (this.scheduled.compareAndSet(false, true)) {
                RequestBodyPublisher.this.onContext(
                    () -> {
                        this.scheduled.set(false);
                        this.forward();
                    }
                );
            }
        }

        @Override
        public void cancel() {
            RequestBodyPublisher.this.onContext(
                () -> {
                    if (!this.done) {
                        this.done = true;
                        this.release();
                    }
                }
            );
        }

        /**
         * Install the stream handlers, then forward any demand that arrived
         * before they were in place. Runs on the context.
         */
        void install() {
            if (this.done) {
                return;
            }
            if (RequestBodyPublisher.this.draining) {
                // The request was answered and its body thrown away before the
                // subscriber got here.
                this.abandon();
                return;
            }
            try {
                RequestBodyPublisher.this.stream.handler(this::next);
                RequestBodyPublisher.this.stream.endHandler(ignored -> this.complete());
                RequestBodyPublisher.this.stream.exceptionHandler(this::fail);
            } catch (final IllegalStateException ex) {
                // The stream already ended (e.g. the client reset it) before
                // the subscriber got here: fail instead of waiting forever.
                this.fail(ex);
                return;
            }
            this.installed = true;
            this.forward();
        }

        /**
         * Pass accumulated demand to the stream. Runs on the context.
         */
        private void forward() {
            if (this.done || !this.installed) {
                return;
            }
            final long amount = this.demand.getAndSet(0L);
            if (amount == 0L) {
                return;
            }
            try {
                RequestBodyPublisher.this.stream.fetch(amount);
            } catch (final IllegalStateException ex) {
                // Unreachable while confined to the context (end and reset
                // are delivered here and mark the subscription done first);
                // kept so a Vert.x change cannot reintroduce a silent hang.
                this.fail(ex);
            }
        }

        /**
         * Body chunk. Runs on the context.
         * @param buffer Chunk
         */
        private void next(final Buffer buffer) {
            if (!this.done) {
                RequestBodyPublisher.this.received.addAndGet(buffer.length());
                this.downstream.onNext(RequestBodyPublisher.copy(buffer));
            }
        }

        /**
         * Body end. Runs on the context.
         */
        private void complete() {
            if (!this.done) {
                this.done = true;
                this.detach();
                RequestBodyPublisher.this.ended.set(true);
                this.downstream.onComplete();
            }
        }

        /**
         * Body failure. Runs on the context.
         * @param err Failure
         */
        private void fail(final Throwable err) {
            if (!this.done) {
                this.done = true;
                this.release();
                this.downstream.onError(err);
            }
        }

        /**
         * Take the body from the subscriber, which gets an error: the request was
         * answered without it. Runs on the context.
         */
        void abandon() {
            if (!this.done) {
                this.done = true;
                if (!RequestBodyPublisher.this.draining) {
                    // Draining has handlers of its own on the stream.
                    this.detach();
                }
                this.downstream.onError(
                    new IllegalStateException("The request was answered before its body was read")
                );
            }
        }

        /**
         * Detach from the stream and read the rest of the body, throwing it away,
         * so the connection is not left paused (cancel or failure before the
         * end). Runs on the context.
         */
        private void release() {
            this.detach();
            RequestBodyPublisher.this.drain();
        }

        /**
         * Remove this subscription's handlers from the stream. Runs on the
         * context.
         */
        private void detach() {
            final ReadStream<Buffer> src = RequestBodyPublisher.this.stream;
            src.handler(null);
            src.endHandler(null);
            src.exceptionHandler(null);
        }
    }
}
