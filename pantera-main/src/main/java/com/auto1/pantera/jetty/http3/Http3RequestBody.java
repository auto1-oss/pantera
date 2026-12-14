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

import java.nio.ByteBuffer;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.eclipse.jetty.http3.api.Stream;
import org.eclipse.jetty.io.Content;
import org.reactivestreams.Publisher;
import org.reactivestreams.Subscriber;
import org.reactivestreams.Subscription;

/**
 * The request body of an HTTP/3 stream as a publisher that reads the stream on demand.
 *
 * <p>Nothing is read before the subscriber asks for it. Each {@code request(n)} reads
 * what the stream has received, at most {@link #MERGE} bytes per buffer, and asks the
 * stream for more ({@link Stream#demand()}) only while the subscriber still wants some.
 * Every chunk read is copied into a buffer the subscriber owns and released at once, so
 * Jetty gets its buffers back and a slow subscriber holds the client through QUIC flow
 * control: the upload is never held in memory as a whole.</p>
 *
 * <p>The body ends at the last DATA frame or at a trailer, which is ignored. A failure of
 * the stream (the client reset or cancelled it, the stream idled out) ends it with that
 * failure. When the request declared a {@code Content-Length}, a body that does not have
 * exactly that many bytes ends with {@link Http3RequestBody.Malformed}.</p>
 *
 * @since 2.2.21
 */
final class Http3RequestBody implements Publisher<ByteBuffer> {

    /**
     * Most bytes handed over in one buffer: chunks that are already received are merged
     * up to this size, so a storage writer is not called once per QUIC packet.
     */
    static final int MERGE = 64 * 1024;

    /**
     * The request stream.
     */
    private final Stream stream;

    /**
     * Declared {@code Content-Length}, or -1 when the request declared none.
     */
    private final long declared;

    /**
     * The one subscriber.
     */
    private final AtomicReference<Subscriber<? super ByteBuffer>> subscriber;

    /**
     * Buffers the subscriber asked for and did not get yet.
     */
    private final AtomicLong requested;

    /**
     * Serialises the reads: only the thread that raised it from zero reads.
     */
    private final AtomicInteger wip;

    /**
     * Whether the stream was asked for more data that did not come yet.
     */
    private final AtomicBoolean waiting;

    /**
     * Failure of the stream, or of a bad request(n).
     */
    private final AtomicReference<Throwable> failure;

    /**
     * Whether the last byte of the body was read.
     */
    private final AtomicBoolean read;

    /**
     * Whether the subscriber cancelled.
     */
    private volatile boolean cancelled;

    /**
     * Whether a terminal signal went to the subscriber (read loop only).
     */
    private boolean done;

    /**
     * Bytes handed over so far (read loop only).
     */
    private long received;

    /**
     * Ctor.
     * @param stream Request stream
     * @param declared Declared {@code Content-Length}, or -1 when there is none
     */
    Http3RequestBody(final Stream stream, final long declared) {
        this.stream = stream;
        this.declared = declared;
        this.subscriber = new AtomicReference<>();
        this.requested = new AtomicLong();
        this.wip = new AtomicInteger();
        this.waiting = new AtomicBoolean();
        this.failure = new AtomicReference<>();
        this.read = new AtomicBoolean();
    }

    @Override
    public void subscribe(final Subscriber<? super ByteBuffer> sub) {
        Objects.requireNonNull(sub, "subscriber");
        if (this.subscriber.compareAndSet(null, sub)) {
            sub.onSubscribe(new Demand());
            this.drain();
        } else {
            // A subscription of its own that does nothing: requests on it must not
            // drive the reads of the subscriber that owns the body.
            sub.onSubscribe(new Refused());
            sub.onError(
                new IllegalStateException("The body of an HTTP/3 request can be read once")
            );
        }
    }

    /**
     * The stream has data for the reader, or reached its end.
     */
    void onDataAvailable() {
        this.waiting.set(false);
        this.drain();
    }

    /**
     * The stream failed: the reader ends with this failure.
     * @param error Failure
     */
    void fail(final Throwable error) {
        this.failure.compareAndSet(null, error);
        this.drain();
    }

    /**
     * Whether the whole body was read, up to its end on the stream.
     * @return True once the last byte was read
     */
    boolean complete() {
        return this.read.get();
    }

    /**
     * Run the read loop unless another thread runs it; then it runs again.
     */
    private void drain() {
        if (this.wip.getAndIncrement() == 0) {
            int missed = 1;
            while (missed != 0) {
                this.readAll();
                missed = this.wip.addAndGet(-missed);
            }
        }
    }

    /**
     * Hand over what the subscriber asked for and the stream has.
     */
    @SuppressWarnings("PMD.CognitiveComplexity")
    private void readAll() {
        final Subscriber<? super ByteBuffer> sub = this.subscriber.get();
        if (sub == null || this.done) {
            return;
        }
        if (this.cancelled) {
            this.done = true;
            return;
        }
        final Throwable error = this.failure.get();
        if (error != null) {
            this.done = true;
            sub.onError(error);
            return;
        }
        while (this.requested.get() > 0L && !this.cancelled) {
            final Batch batch = this.batch();
            if (batch.bytes != null) {
                this.requested.decrementAndGet();
                sub.onNext(batch.bytes);
            }
            if (batch.error != null) {
                this.done = true;
                sub.onError(batch.error);
                return;
            }
            if (batch.last) {
                this.done = true;
                this.read.set(true);
                sub.onComplete();
                return;
            }
            if (batch.stalled) {
                if (this.waiting.compareAndSet(false, true)) {
                    this.stream.demand();
                }
                return;
            }
        }
    }

    /**
     * Read the chunks the stream has received, up to {@link #MERGE} bytes.
     * @return What was read
     */
    private Batch batch() {
        final Batch batch = new Batch();
        ByteBuffer merged = null;
        while (merged == null || merged.position() < Http3RequestBody.MERGE) {
            final Content.Chunk chunk;
            try {
                chunk = this.stream.read();
            } catch (final Exception ex) {
                batch.error = ex;
                break;
            }
            if (chunk == null) {
                batch.stalled = true;
                break;
            }
            if (Content.Chunk.isFailure(chunk)) {
                batch.error = chunk.getFailure();
                break;
            }
            final ByteBuffer data = chunk.getByteBuffer();
            final int size = data.remaining();
            if (size > 0) {
                merged = Http3RequestBody.append(merged, data);
            }
            batch.last = chunk.isLast();
            chunk.release();
            this.received += size;
            if (this.declared >= 0L && this.received > this.declared) {
                batch.error = new Malformed(this.declared, this.received, false);
                break;
            }
            if (batch.last) {
                if (this.declared >= 0L && this.received != this.declared) {
                    batch.error = new Malformed(this.declared, this.received, true);
                    batch.last = false;
                }
                break;
            }
        }
        if (merged != null && batch.error == null) {
            merged.flip();
            batch.bytes = merged;
        }
        return batch;
    }

    /**
     * Copy the data into the buffer, growing it when it is too small.
     * @param merged Buffer, or null for a new one
     * @param data Data to copy
     * @return Buffer holding the data
     */
    private static ByteBuffer append(final ByteBuffer merged, final ByteBuffer data) {
        final ByteBuffer target;
        if (merged == null) {
            target = ByteBuffer.allocate(Math.max(Http3RequestBody.MERGE, data.remaining()));
        } else if (merged.remaining() < data.remaining()) {
            merged.flip();
            target = ByteBuffer.allocate(merged.remaining() + data.remaining()).put(merged);
        } else {
            target = merged;
        }
        return target.put(data);
    }

    /**
     * What one pass of reads got.
     */
    private static final class Batch {
        /**
         * Bytes read, or null.
         */
        private ByteBuffer bytes;

        /**
         * Whether the body ended.
         */
        private boolean last;

        /**
         * Whether the stream had nothing more for now.
         */
        private boolean stalled;

        /**
         * Failure, or null.
         */
        private Throwable error;
    }

    /**
     * The subscription of the one subscriber.
     */
    private final class Demand implements Subscription {
        @Override
        public void request(final long count) {
            if (count <= 0L) {
                Http3RequestBody.this.fail(
                    new IllegalArgumentException("Rule 3.9: request a positive count, not " + count)
                );
                return;
            }
            Http3RequestBody.this.requested.accumulateAndGet(
                count, (have, more) -> have + more < 0L ? Long.MAX_VALUE : have + more
            );
            Http3RequestBody.this.drain();
        }

        @Override
        public void cancel() {
            Http3RequestBody.this.cancelled = true;
            Http3RequestBody.this.drain();
        }
    }

    /**
     * The subscription of a subscriber that came after the one that reads the body.
     */
    private static final class Refused implements Subscription {
        @Override
        public void request(final long count) {
            // Refused: the subscriber gets onError.
        }

        @Override
        public void cancel() {
            // Refused: nothing to cancel.
        }
    }

    /**
     * A request body whose length is not the {@code Content-Length} it declared: the
     * request is malformed (RFC 9114, section 4.1.2).
     */
    static final class Malformed extends IllegalStateException {

        private static final long serialVersionUID = 1L;

        /**
         * Ctor.
         * @param declared Declared length
         * @param received Bytes received
         * @param ended Whether the body ended short of the declared length
         */
        Malformed(final long declared, final long received, final boolean ended) {
            super(
                String.format(
                    "Request body of %s%d bytes does not match its Content-Length of %d",
                    ended ? "" : "more than ", ended ? received : declared, declared
                )
            );
        }
    }
}
