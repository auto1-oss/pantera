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

import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.headers.Header;
import com.auto1.pantera.http.headers.ReasonPhrase;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import org.eclipse.jetty.http.HttpFields;
import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.http.HttpStatus;
import org.eclipse.jetty.http.HttpVersion;
import org.eclipse.jetty.http.MetaData;
import org.eclipse.jetty.http3.HTTP3ErrorCode;
import org.eclipse.jetty.http3.api.Stream;
import org.eclipse.jetty.http3.frames.DataFrame;
import org.eclipse.jetty.http3.frames.Frame;
import org.eclipse.jetty.http3.frames.HeadersFrame;
import org.eclipse.jetty.util.Promise;
import org.eclipse.jetty.util.thread.Invocable;
import org.reactivestreams.Subscriber;
import org.reactivestreams.Subscription;

/**
 * Sends a Pantera {@link Response} on an HTTP/3 stream.
 *
 * <p>The head goes out with the first byte of the body, or at its end when it has none,
 * so a body that fails before any byte is answered with a status that says so (502 for
 * an I/O failure, else 500), as on HTTP/1.1 and HTTP/2. The body is streamed one buffer
 * at a time: the next buffer is requested only when the previous DATA frame was
 * written, so a slow client holds the producer back through QUIC flow control. A
 * response to {@code HEAD}, a {@code 1xx}, {@code 204} or {@code 304} carries no body;
 * its body is drained and dropped. A {@code Content-Length} is passed on, and one is
 * added when the body size is known; a body that turns out longer or shorter than it is
 * broken off. Connection-specific header fields, which HTTP/3 forbids, and Pantera's
 * internal reason phrase header are not sent.</p>
 *
 * <p>A body that fails after the head was sent is broken off with a stream reset, never
 * ended as if it were complete.</p>
 *
 * <p>Two faults of the QUIC library under Jetty 12.1.16 stall a response for good, and
 * the DATA frames are shaped so that neither can happen. The end of the stream rides on
 * the last bytes of the body: the last part of each buffer, up to 64 KiB, is copied and
 * kept until the next buffer or the end of the body comes. An end of the stream sent
 * alone, in a STREAM frame without data, is not sent again when its packet is lost
 * together with earlier data, and the client then waits for it until its timeout. And a
 * DATA frame carries at most 64 KiB: when the library cannot take a frame at once, Jetty
 * waits until the client lets it send the whole rest of the frame, which for a frame
 * larger than the client lets the server send ahead never comes. The cap avoids that
 * wait for a client that lets the server send more than 64 KiB ahead on a stream; one
 * with a smaller stream window can still meet it.</p>
 *
 * @since 0.31
 */
public final class Http3Connection {

    /**
     * Header fields HTTP/3 forbids (RFC 9114, section 4.2), lower case.
     */
    private static final Set<String> FORBIDDEN = Set.of(
        "connection", "keep-alive", "proxy-connection", "transfer-encoding", "upgrade"
    );

    /**
     * Largest DATA frame written, in bytes.
     */
    private static final int FRAME = 64 * 1024;

    /**
     * HTTP/3 server stream.
     */
    private final Stream.Server stream;

    /**
     * Gets the failure of a body that was drained, not sent: a {@code HEAD}, 1xx,
     * {@code 204} or {@code 304} answer.
     */
    private final Consumer<Throwable> drained;

    /**
     * Body writer, once a response with a body is being sent.
     */
    private volatile Writer writer;

    /**
     * Ctor.
     * @param stream HTTP/3 server stream
     */
    public Http3Connection(final Stream.Server stream) {
        this(stream, error -> { });
    }

    /**
     * Ctor.
     * @param stream HTTP/3 server stream
     * @param drained Gets the failure of a body that was drained, not sent
     */
    public Http3Connection(final Stream.Server stream, final Consumer<Throwable> drained) {
        this.stream = stream;
        this.drained = drained;
    }

    /**
     * Send a response to a request that is not {@code HEAD}.
     * @param response Pantera response to send
     * @return Completes when the last frame was written; fails with
     *  {@link Http3Connection.Failed} when the response could not be sent in full
     */
    public CompletableFuture<Void> send(final Response response) {
        return this.send(response, false);
    }

    /**
     * Send a response.
     * @param response Pantera response to send
     * @param head Whether the request was {@code HEAD}: no body is sent
     * @return Completes when the last frame was written; fails with
     *  {@link Http3Connection.Failed} when the response could not be sent in full
     */
    public CompletableFuture<Void> send(final Response response, final boolean head) {
        final int status = response.status().code();
        final HttpFields.Mutable fields = Http3Connection.fields(response);
        if (status < HttpStatus.OK_200 || status == HttpStatus.NO_CONTENT_204) {
            fields.remove(HttpHeader.CONTENT_LENGTH);
        }
        final CompletableFuture<Void> done = new CompletableFuture<>();
        if (head || status < HttpStatus.OK_200 || status == HttpStatus.NO_CONTENT_204
            || status == HttpStatus.NOT_MODIFIED_304) {
            this.stream.respond(
                new HeadersFrame(Http3Connection.meta(status, fields), true),
                Http3Connection.promise(
                    () -> done.complete(null),
                    error -> done.completeExceptionally(new Failed(error, true, status, 0L))
                )
            );
            response.body().subscribe(new Drain());
        } else {
            final Optional<Long> size = response.body().size();
            long declared = Http3Connection.declared(fields);
            if (declared < 0L && size.isPresent()) {
                declared = size.get();
                fields.put(HttpHeader.CONTENT_LENGTH, String.valueOf(declared));
            }
            final Writer body = new Writer(status, fields, declared, done);
            this.writer = body;
            response.body().subscribe(body);
        }
        return done;
    }

    /**
     * The stream failed or the client went away: stop reading the body.
     * @param cause Why
     */
    void cancel(final Throwable cause) {
        final Writer body = this.writer;
        if (body != null) {
            body.cancel(cause);
        }
    }

    /**
     * Header fields of the response that may be sent on HTTP/3.
     *
     * <p>A name the slice set more than once is sent once, with its last value:
     * the HTTP/1.1 and HTTP/2 listener copies headers with Vert.x
     * {@code putHeader}, which does the same. Two {@code content-length}
     * fields make an HTTP/3 response malformed (RFC 9114 section 4.1.2), and
     * clients such as curl drop such a response.
     * @param response Response
     * @return Fields
     */
    private static HttpFields.Mutable fields(final Response response) {
        final HttpFields.Mutable fields = HttpFields.build();
        for (final Header header : response.headers()) {
            final String name = header.getKey().toLowerCase(Locale.ROOT);
            if (!Http3Connection.FORBIDDEN.contains(name)
                && !ReasonPhrase.NAME.equalsIgnoreCase(name)) {
                fields.put(header.getKey(), header.getValue());
            }
        }
        return fields;
    }

    /**
     * The {@code Content-Length} the response declares.
     * @param fields Response fields
     * @return Declared length, or -1 when there is none or it cannot be read
     */
    private static long declared(final HttpFields fields) {
        final String value = fields.get(HttpHeader.CONTENT_LENGTH);
        long res = -1L;
        if (value != null) {
            try {
                res = Long.parseLong(value.trim());
            } catch (final NumberFormatException ignored) {
                res = -1L;
            }
        }
        return res;
    }

    /**
     * Response metadata.
     * @param status Status
     * @param fields Fields
     * @return Metadata
     */
    private static MetaData.Response meta(final int status, final HttpFields fields) {
        return new MetaData.Response(
            status, HttpStatus.getMessage(status), HttpVersion.HTTP_3, fields
        );
    }

    /**
     * A promise whose callbacks may block, so Jetty does not run them on its QUIC thread.
     * @param success Run when the frame was written
     * @param failure Run when it could not be written
     * @return Promise
     */
    private static Promise.Invocable<Stream> promise(
        final Runnable success, final Consumer<Throwable> failure
    ) {
        return Promise.Invocable.from(
            Invocable.InvocationType.BLOCKING, ignored -> success.run(), failure
        );
    }

    /**
     * Whether a body failure is an I/O failure (upstream or storage), answered 502 when
     * no byte went out yet, as on HTTP/1.1 and HTTP/2.
     * @param error Failure
     * @return True for an I/O failure
     */
    private static boolean ioFailure(final Throwable error) {
        Throwable cursor = error;
        int hops = 0;
        boolean res = false;
        while (cursor != null && hops < 8 && !res) {
            res = cursor instanceof IOException;
            cursor = cursor.getCause();
            hops += 1;
        }
        return res;
    }

    /**
     * Why a response could not be sent in full.
     */
    static final class Failed extends IOException {

        private static final long serialVersionUID = 1L;

        /**
         * Whether the client went away, as opposed to the body failing here.
         */
        private final boolean client;

        /**
         * Status sent, or the one that would have been.
         */
        private final int status;

        /**
         * Body bytes written.
         */
        private final long sent;

        /**
         * Ctor.
         * @param cause Cause
         * @param client Whether the client went away
         * @param status Status sent
         * @param sent Body bytes written
         */
        Failed(final Throwable cause, final boolean client, final int status, final long sent) {
            super(cause.getMessage(), cause);
            this.client = client;
            this.status = status;
            this.sent = sent;
        }

        /**
         * Whether the client went away, as opposed to the body failing here.
         * @return True when the client is gone
         */
        boolean client() {
            return this.client;
        }

        /**
         * Status sent, or the one that would have been.
         * @return Status code
         */
        int status() {
            return this.status;
        }

        /**
         * Body bytes written.
         * @return Byte count
         */
        long sent() {
            return this.sent;
        }
    }

    /**
     * Reads and drops the body of a response that carries none on the wire.
     */
    private final class Drain implements Subscriber<ByteBuffer> {
        @Override
        public void onSubscribe(final Subscription sub) {
            sub.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(final ByteBuffer item) {
            // Dropped: a HEAD, 1xx, 204 or 304 response carries no body.
        }

        @Override
        public void onError(final Throwable error) {
            // The response went out without a body; the failure is only recorded.
            Http3Connection.this.drained.accept(error);
        }

        @Override
        public void onComplete() {
            // Drained.
        }
    }

    /**
     * Writes the body one buffer at a time, in DATA frames of at most 64 KiB, and keeps a
     * copy of the last frame of each buffer until the next buffer or the end of the body
     * comes, so the end of the stream goes out with bytes. Every signal (a buffer, the
     * end, a failure, a written frame) runs one serialised loop, so frames never overlap
     * and a publisher that answers a request at once does not recurse.
     */
    private final class Writer implements Subscriber<ByteBuffer> {

        /**
         * Status.
         */
        private final int status;

        /**
         * Header fields.
         */
        private final HttpFields fields;

        /**
         * Declared length, or -1.
         */
        private final long declared;

        /**
         * Completion of the response.
         */
        private final CompletableFuture<Void> done;

        /**
         * Body bytes received from the body.
         */
        private final AtomicLong sent;

        /**
         * Serialises the loop.
         */
        private final AtomicInteger wip;

        /**
         * Whether the loop is over.
         */
        private final AtomicBoolean finished;

        /**
         * Subscription to the body.
         */
        private volatile Subscription subscription;

        /**
         * Buffer received and not written in full yet.
         */
        private volatile ByteBuffer pending;

        /**
         * Copy of the last frame of the latest buffer, written when the next buffer or
         * the end of the body comes, or null (loop only).
         */
        private ByteBuffer held;

        /**
         * Whether a frame is being written.
         */
        private volatile boolean writing;

        /**
         * Whether the next buffer may be requested.
         */
        private volatile boolean ready;

        /**
         * Whether the body ended.
         */
        private volatile boolean ended;

        /**
         * Failure of the body.
         */
        private volatile Throwable error;

        /**
         * Why the stream went away (a write failed, the client reset it), or null.
         */
        private volatile Throwable gone;

        /**
         * Whether the head was sent (loop only).
         */
        private boolean head;

        /**
         * Ctor.
         * @param status Status
         * @param fields Header fields
         * @param declared Declared length, or -1
         * @param done Completion of the response
         */
        Writer(
            final int status, final HttpFields fields, final long declared,
            final CompletableFuture<Void> done
        ) {
            this.status = status;
            this.fields = fields;
            this.declared = declared;
            this.done = done;
            this.sent = new AtomicLong();
            this.wip = new AtomicInteger();
            this.finished = new AtomicBoolean();
        }

        @Override
        public void onSubscribe(final Subscription sub) {
            this.subscription = sub;
            this.ready = true;
            this.drain();
        }

        @Override
        public void onNext(final ByteBuffer item) {
            final long total = this.sent.addAndGet(item.remaining());
            if (this.declared >= 0L && total > this.declared) {
                this.error = new IOException(
                    String.format(
                        "Response body is longer than its Content-Length of %d bytes",
                        this.declared
                    )
                );
            } else {
                this.pending = item;
            }
            this.drain();
        }

        @Override
        public void onError(final Throwable failure) {
            this.error = failure;
            this.drain();
        }

        @Override
        public void onComplete() {
            this.ended = true;
            this.drain();
        }

        /**
         * The stream went away: stop reading the body.
         * @param cause Why
         */
        void cancel(final Throwable cause) {
            if (this.gone == null) {
                this.gone = cause;
            }
            this.drain();
        }

        /**
         * Run the loop unless another thread runs it; then it runs again.
         */
        private void drain() {
            if (this.wip.getAndIncrement() == 0) {
                int missed = 1;
                while (missed != 0) {
                    this.step();
                    missed = this.wip.addAndGet(-missed);
                }
            }
        }

        /**
         * Do what the signals received so far call for.
         */
        @SuppressWarnings("PMD.CognitiveComplexity")
        private void step() {
            boolean more = true;
            while (more && !this.finished.get()) {
                final Throwable lost = this.gone;
                if (lost != null) {
                    this.stop();
                    this.done.completeExceptionally(
                        new Failed(lost, true, this.status, this.sent.get())
                    );
                    more = false;
                } else if (this.writing) {
                    more = false;
                } else if (this.pending != null) {
                    this.next();
                } else if (this.error != null) {
                    this.stop();
                    this.broken(this.error);
                    more = false;
                } else if (this.ended) {
                    this.last();
                } else if (this.ready && this.subscription != null) {
                    this.ready = false;
                    this.subscription.request(1L);
                } else {
                    more = false;
                }
            }
        }

        /**
         * Take the next step with the pending buffer: send the head when it is not sent
         * yet, then the frame kept from the buffer before, then frames of at most 64 KiB;
         * the last frame of the buffer is copied and kept, and the next buffer may be
         * requested.
         */
        private void next() {
            final ByteBuffer item = this.pending;
            if (!item.hasRemaining()) {
                this.pending = null;
                this.ready = true;
            } else if (!this.head) {
                this.head = true;
                this.write(new HeadersFrame(this.meta(), false));
            } else if (this.held != null) {
                final ByteBuffer kept = this.held;
                this.held = null;
                this.write(new DataFrame(kept, false));
            } else if (item.remaining() > Http3Connection.FRAME) {
                final ByteBuffer frame = item.slice(item.position(), Http3Connection.FRAME);
                item.position(item.position() + Http3Connection.FRAME);
                this.write(new DataFrame(frame, false));
            } else {
                final ByteBuffer kept = ByteBuffer.allocate(item.remaining());
                kept.put(item).flip();
                this.held = kept;
            }
        }

        /**
         * The body ended: end the stream, or break it off when the body is short.
         */
        private void last() {
            final long total = this.sent.get();
            if (this.declared >= 0L && total != this.declared) {
                this.error = new IOException(
                    String.format(
                        "Incomplete transfer: expected %d bytes, wrote %d bytes",
                        this.declared, total
                    )
                );
                return;
            }
            this.finished.set(true);
            final Promise.Invocable<Stream> promise = Http3Connection.promise(
                () -> this.done.complete(null),
                failure -> this.done.completeExceptionally(
                    new Failed(failure, true, this.status, total)
                )
            );
            if (this.held != null) {
                final ByteBuffer kept = this.held;
                this.held = null;
                Http3Connection.this.stream.data(new DataFrame(kept, true), promise);
            } else {
                // The head goes out only with a buffer that has data, whose last part
                // is then held (next()): without held data the head is not sent yet,
                // and the end of the stream never goes alone in an empty DATA frame.
                assert !this.head : "the end of the body, after its head, with no data held";
                this.head = true;
                Http3Connection.this.stream.respond(new HeadersFrame(this.meta(), true), promise);
            }
        }

        /**
         * Write a frame; the loop goes on when it is written.
         * @param frame HEADERS or DATA frame
         */
        private void write(final Frame frame) {
            this.writing = true;
            final Promise.Invocable<Stream> promise = Http3Connection.promise(
                () -> {
                    this.writing = false;
                    this.drain();
                },
                failure -> {
                    this.writing = false;
                    this.cancel(failure);
                }
            );
            if (frame instanceof HeadersFrame headers) {
                Http3Connection.this.stream.respond(headers, promise);
            } else {
                Http3Connection.this.stream.data((DataFrame) frame, promise);
            }
        }

        /**
         * The body failed. Before the head, answer a status that says so; after it, break
         * the stream off so the client does not take a truncated body for a whole one.
         * @param failure Failure of the body
         */
        private void broken(final Throwable failure) {
            if (this.head) {
                Http3Connection.this.stream.disconnect(
                    HTTP3ErrorCode.INTERNAL_ERROR.code(), failure, Promise.Invocable.noop()
                );
                this.done.completeExceptionally(
                    new Failed(failure, false, this.status, this.sent.get())
                );
            } else {
                this.head = true;
                final int answered;
                final HttpFields.Mutable error = HttpFields.build();
                if (Http3Connection.ioFailure(failure)) {
                    answered = HttpStatus.BAD_GATEWAY_502;
                    error.put(HttpHeader.RETRY_AFTER, "2");
                } else {
                    answered = HttpStatus.INTERNAL_SERVER_ERROR_500;
                }
                error.put(HttpHeader.CONTENT_LENGTH, "0");
                Http3Connection.this.stream.respond(
                    new HeadersFrame(Http3Connection.meta(answered, error), true),
                    Promise.Invocable.noop()
                );
                this.done.completeExceptionally(new Failed(failure, false, answered, 0L));
            }
        }

        /**
         * Finish the loop and stop reading the body.
         */
        private void stop() {
            this.finished.set(true);
            this.pending = null;
            this.held = null;
            final Subscription sub = this.subscription;
            if (sub != null) {
                sub.cancel();
            }
        }

        /**
         * Response metadata.
         * @return Metadata
         */
        private MetaData.Response meta() {
            return Http3Connection.meta(this.status, this.fields);
        }
    }
}
