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
import io.vertx.core.http.HttpVersion;
import io.vertx.reactivex.core.http.HttpServerRequest;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/**
 * An HTTP/1.x request answered while its body is still unread: a {@code 413}
 * decided from the declared {@code Content-Length}, a {@code 401} or {@code 403}
 * to an upload, any answer that does not read the body to its end.
 *
 * <p>HTTP/1.1 frames the next request right after the body. A body the server
 * has not read to its end is still on the connection (or the client is still
 * sending it), and its bytes would be read as the next request, or the
 * connection would stall with the body paused. So the answer carries
 * {@code Connection: close}, and the server closes the connection once the
 * answer is written: the rest of the body is never read. A body read to its
 * end keeps the connection for the next request.</p>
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
     * Whether the answer was marked {@code Connection: close}.
     */
    private final AtomicBoolean closing;

    /**
     * Ctor.
     * @param req The request
     */
    UnreadBody(final HttpServerRequest req) {
        this.req = req;
        this.closing = new AtomicBoolean();
    }

    /**
     * Watch the body of an HTTP/1.x request: just before the head of the answer
     * is written, whatever writes it, mark the answer {@code Connection: close}
     * when the body was not read to its end by then. Nothing on HTTP/2.
     * @param read Whether the body was read to its end
     */
    void watch(final BooleanSupplier read) {
        if (this.req.version() != HttpVersion.HTTP_2) {
            this.req.response().headersEndHandler(
                ignored -> {
                    if (!read.getAsBoolean()) {
                        this.req.response().putHeader("Connection", "close");
                        this.closing.set(true);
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
            this.req.response().putHeader("Connection", "close");
            this.closing.set(true);
        }
    }

    /**
     * Close the connection when the answer was marked {@code Connection: close}.
     * Call once the answer ended: the connection writes out what it holds, the
     * answer included, before it closes.
     */
    void close() {
        if (this.closing.get()) {
            EcsLogger.debug(UnreadBody.LOGGER)
                .message(
                    "Answered before the request body was read: closing the connection"
                        + " so that the rest of the body is not read as a request"
                )
                .eventCategory("web")
                .eventAction("request_body_unread")
                .field("http.request.method", this.req.method().name())
                .field("url.path", LogSanitizer.sanitizeUrl(this.req.uri()))
                .field("http.response.status_code", this.req.response().getStatusCode())
                .field("log.source", "http")
                .log();
            this.req.connection().getDelegate().close();
        }
    }
}
