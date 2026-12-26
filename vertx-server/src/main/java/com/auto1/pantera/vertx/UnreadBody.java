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
import com.auto1.pantera.http.log.LogSanitizer;
import io.vertx.core.Context;
import io.vertx.core.http.HttpConnection;
import io.vertx.core.http.HttpVersion;
import io.vertx.reactivex.core.http.HttpServerRequest;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * An HTTP/1.x request answered while its body is still unread: a {@code 413}
 * decided from the declared {@code Content-Length}, a {@code 401} or {@code 403}
 * to an upload, any answer whose head is written before the body was read to its
 * end.
 *
 * <p>HTTP/1.1 frames the next request right after the body. A body the server
 * has not read to its end is still on the connection (or the client is still
 * sending it), and the server had stopped reading it, so the connection would
 * stall. So the answer carries {@code Connection: close}; once it is written, the
 * rest of the body is read and thrown away until its end, or for the lingering
 * bound at most, and then the connection is closed. Reading the rest first lets a
 * client that writes the whole body before it reads the answer get the answer,
 * not a reset. The connection is never reused: a request that arrives after the
 * body on it is not served (see {@link #closes(HttpServerRequest, Set)}). A body
 * read to its end keeps the connection for the next request.</p>
 *
 * <p>HTTP/2 is left alone: {@code Connection} is a connection-specific header,
 * which HTTP/2 forbids (RFC 9113 8.2.2), and an HTTP/2 connection carries other
 * streams; the body of one stream never frames another.</p>
 *
 * @since 2.2.21
 */
final class UnreadBody {

    /**
     * Logger name.
     */
    private static final String LOGGER = "com.auto1.pantera.vertx";

    /**
     * The request.
     */
    private final HttpServerRequest req;

    /**
     * Connections whose answer was marked {@code Connection: close}, shared by
     * the server.
     */
    private final Set<HttpConnection> closing;

    /**
     * Longest time the rest of the body is read before the connection closes.
     */
    private final Duration lingering;

    /**
     * Context of the request, or null when created off a Vert.x context.
     */
    private final Context context;

    /**
     * The body, once watched.
     */
    private final AtomicReference<RequestBodyPublisher> body;

    /**
     * Whether the answer was marked {@code Connection: close}.
     */
    private final AtomicBoolean marked;

    /**
     * Whether the read of the rest of the body began.
     */
    private final AtomicBoolean lingers;

    /**
     * Whether the connection was closed.
     */
    private final AtomicBoolean shut;

    /**
     * Ctor. Call it on the request's context.
     * @param req The request
     * @param closing Connections whose answer was marked {@code Connection: close}
     * @param lingering Longest time the rest of the body is read before the
     *  connection closes
     */
    UnreadBody(
        final HttpServerRequest req, final Set<HttpConnection> closing, final Duration lingering
    ) {
        this.req = req;
        this.closing = closing;
        this.lingering = lingering;
        this.context = io.vertx.core.Vertx.currentContext();
        this.body = new AtomicReference<>();
        this.marked = new AtomicBoolean();
        this.lingers = new AtomicBoolean();
        this.shut = new AtomicBoolean();
    }

    /**
     * Whether a request arrived on an HTTP/1.x connection whose earlier answer
     * was marked {@code Connection: close} because its body was not read: it
     * must not be served, the client was told the connection closes.
     * @param req The request
     * @param closing Connections whose answer was marked {@code Connection: close}
     * @return True when the request must not be served
     */
    static boolean closes(final HttpServerRequest req, final Set<HttpConnection> closing) {
        return req.version() != HttpVersion.HTTP_2
            && closing.contains(req.connection().getDelegate());
    }

    /**
     * Watch the body of an HTTP/1.x request: just before the head of the answer
     * is written, whatever writes it, mark the answer {@code Connection: close}
     * when the body was not read to its end by then. Nothing on HTTP/2.
     * @param src The body
     */
    void watch(final RequestBodyPublisher src) {
        if (this.req.version() != HttpVersion.HTTP_2) {
            this.body.set(src);
            this.req.response().headersEndHandler(
                ignored -> {
                    if (!src.ended()) {
                        this.mark();
                    }
                }
            );
        }
    }

    /**
     * Mark the answer of an HTTP/1.x request {@code Connection: close} now, when
     * its body is known to be left unread. Nothing on HTTP/2, nor once the head
     * of the answer is written.
     */
    void refuse() {
        if (this.req.version() != HttpVersion.HTTP_2 && !this.req.response().headWritten()) {
            this.mark();
        }
    }

    /**
     * Once the answer ended: when it was marked {@code Connection: close}, read
     * the rest of the body and throw it away, then close the connection at the
     * body's end or when the lingering bound expires, whichever comes first.
     * Callable from any thread, more than once.
     */
    void close() {
        if (!this.marked.get() || !this.lingers.compareAndSet(false, true)) {
            return;
        }
        final RequestBodyPublisher src = this.body.get();
        if (src == null || this.context == null) {
            this.shut("no body to read");
            return;
        }
        this.context.runOnContext(
            ignored -> {
                final io.vertx.core.Vertx vertx = this.context.owner();
                final long timer = vertx.setTimer(
                    this.lingering.toMillis(),
                    fired -> this.shut(
                        String.format(
                            "the body did not end within %d ms", this.lingering.toMillis()
                        )
                    )
                );
                src.discard(
                    () -> {
                        vertx.cancelTimer(timer);
                        this.shut("the body ended");
                    }
                );
            }
        );
    }

    /**
     * Mark the answer {@code Connection: close} and the connection as one that
     * serves no further request.
     */
    private void mark() {
        this.req.response().putHeader("Connection", "close");
        this.marked.set(true);
        this.closing.add(this.req.connection().getDelegate());
    }

    /**
     * Close the connection, once.
     * @param why Why now
     */
    private void shut(final String why) {
        if (this.shut.compareAndSet(false, true)) {
            final RequestBodyPublisher src = this.body.get();
            final long read;
            if (src == null) {
                read = -1L;
            } else {
                read = src.received();
            }
            EcsLogger.debug(UnreadBody.LOGGER)
                .message(
                    String.format(
                        "Answered before the request body was read: closing the connection"
                            + " (%s) so that no request after the body is read",
                        why
                    )
                )
                .eventCategory("web")
                .eventAction("request_body_unread")
                .field("http.request.method", this.req.method().name())
                .field("url.path", LogSanitizer.sanitizeUrl(this.req.uri()))
                .field("http.response.status_code", this.req.response().getStatusCode())
                .field("http.request.body.bytes", read)
                .field("log.source", "http")
                .log();
            this.req.connection().getDelegate().close();
        }
    }
}
