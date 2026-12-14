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

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.RequestBodyTooLargeException;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.auth.AuthzSlice;
import com.auto1.pantera.http.body.BoundedContent;
import com.auto1.pantera.http.headers.Header;
import com.auto1.pantera.http.log.EcsLogger;
import com.auto1.pantera.http.log.FailureCause;
import com.auto1.pantera.http.log.LogSanitizer;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqMethod;
import com.auto1.pantera.http.trace.SpanContext;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiFunction;
import java.util.function.LongSupplier;
import org.eclipse.jetty.http.HttpField;
import org.eclipse.jetty.http.HttpFields;
import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.http.HttpStatus;
import org.eclipse.jetty.http.HttpURI;
import org.eclipse.jetty.http.HttpVersion;
import org.eclipse.jetty.http.MetaData;
import org.eclipse.jetty.http3.HTTP3ErrorCode;
import org.eclipse.jetty.http3.api.Stream;
import org.eclipse.jetty.http3.frames.HeadersFrame;
import org.eclipse.jetty.util.Promise;
import org.eclipse.jetty.util.thread.Scheduler;
import org.reactivestreams.Subscriber;
import org.reactivestreams.Subscription;

/**
 * One HTTP/3 request: hands it to the slice and sends the slice's response.
 *
 * <p>The slice gets what it gets over HTTP/1.1: the method, the path with its raw query
 * string, the header fields with {@code Host} from {@code :authority}, and the body,
 * read from the stream as the slice consumes it. The same rules apply as on HTTP/1.1 and
 * HTTP/2: {@code /.health} is answered here; a method Pantera does not serve gets 405;
 * a body over the request-size limit gets 413; a small declared body is read whole
 * before the slice runs; a request with no body or a small declared one gets 503 when
 * the slice does not answer within the request timeout, counted from the moment the
 * slice runs ({@link Timer}); a slice that throws or fails gets 500. A request that cannot be read (its {@code :authority} and {@code Host} disagree,
 * its target or {@code Content-Length} cannot be parsed, its body does not match its
 * {@code Content-Length}) gets 400.</p>
 *
 * <p>Once the response is complete, a request body the slice did not read is refused
 * with {@code STOP_SENDING} ({@code H3_NO_ERROR}), so the client stops uploading it,
 * and a slice still subscribed to it gets an {@link IOException}.</p>
 *
 * @since 2.2.21
 */
@SuppressWarnings({"PMD.GodClass", "PMD.TooManyMethods", "PMD.CouplingBetweenObjects"})
final class Http3Exchange implements Stream.Server.Listener {

    /**
     * Logger of the HTTP/3 listener.
     */
    static final String LOGGER = "com.auto1.pantera.jetty.http3";

    /**
     * Version in the request line.
     */
    private static final String VERSION = "HTTP/3";

    /**
     * Methods Pantera serves.
     */
    private static final List<String> METHODS = Arrays.stream(RqMethod.values())
        .map(RqMethod::value).toList();

    /**
     * Builds the slice for the QUIC peer and trace of a request.
     */
    private final BiFunction<String, SpanContext, Slice> entry;

    /**
     * Request-size limit in bytes.
     */
    private final LongSupplier limit;

    /**
     * Request timeout and the requests it applies to.
     */
    private final Timer timer;

    /**
     * Whether the response is decided: only one is sent.
     */
    private final AtomicBoolean answered;

    /**
     * Request stream.
     */
    private volatile Stream.Server stream;

    /**
     * Request body, when the request has one.
     */
    private volatile Http3RequestBody body;

    /**
     * Response writer, once the response is being sent.
     */
    private volatile Http3Connection connection;

    /**
     * Why the stream went away, or null.
     */
    private volatile Throwable gone;

    /**
     * Whether the request has a body that is not read to its end yet.
     */
    private volatile boolean unread;

    /**
     * Method, for the log.
     */
    private volatile String method;

    /**
     * Path and query, for the log.
     */
    private volatile String target;

    /**
     * QUIC peer address, for the log.
     */
    private volatile String peer;

    /**
     * Trace id, for the log.
     */
    private volatile String trace;

    /**
     * Ctor.
     * @param entry Builds the slice for the QUIC peer and trace of a request
     * @param limit Request-size limit in bytes
     * @param timer Request timeout and the requests it applies to
     */
    Http3Exchange(
        final BiFunction<String, SpanContext, Slice> entry, final LongSupplier limit,
        final Timer timer
    ) {
        this.entry = entry;
        this.limit = limit;
        this.timer = timer;
        this.answered = new AtomicBoolean();
    }

    @Override
    @SuppressWarnings("PMD.CognitiveComplexity")
    public void onRequest(final Stream.Server strm, final HeadersFrame frame) {
        this.stream = strm;
        this.peer = Http3Server.peer(strm);
        final MetaData.Request request = (MetaData.Request) frame.getMetaData();
        final HttpURI uri = request.getHttpURI();
        this.method = request.getMethod();
        this.target = uri == null ? null : uri.getPathQuery();
        this.unread = !frame.isLast();
        final boolean head = RqMethod.HEAD.value().equals(this.method);
        if (uri != null && "/.health".equals(uri.getPath())) {
            this.answer(ResponseBuilder.ok().jsonBody("{\"status\":\"ok\"}").build(), head);
            return;
        }
        if (!Http3Exchange.METHODS.contains(this.method)) {
            this.refuseMethod();
            return;
        }
        final Headers headers;
        final long declared;
        final RequestLine line;
        try {
            headers = Http3Exchange.headers(request);
            declared = Http3Exchange.declared(request.getHttpFields());
            if (frame.isLast() && declared > 0L) {
                throw new BadRequest(
                    "the request declares a Content-Length of " + declared + " and has no body"
                );
            }
            if (this.target == null || this.target.isEmpty()) {
                throw new BadRequest("the request has no :path");
            }
            line = new RequestLine(this.method, this.target, Http3Exchange.VERSION);
        } catch (final BadRequest | IllegalArgumentException ex) {
            this.badRequest(ex.getMessage());
            return;
        }
        final SpanContext span = SpanContext.extract(headers);
        this.trace = span.traceId();
        if (declared > this.limit.getAsLong()) {
            this.tooLarge(declared);
            return;
        }
        if (frame.isLast()) {
            this.serve(line, headers, Content.EMPTY, span, this.timer.times(true, declared));
            return;
        }
        final Http3RequestBody reader = new Http3RequestBody(strm, declared);
        this.body = reader;
        if (Http3Exchange.expectsContinue(headers)) {
            strm.respond(
                new HeadersFrame(
                    new MetaData.Response(
                        HttpStatus.CONTINUE_100, null, HttpVersion.HTTP_3, HttpFields.EMPTY
                    ),
                    false
                ),
                Promise.Invocable.noop()
            );
        }
        if (this.timer.buffers(declared)) {
            // As the HTTP/1.1 and HTTP/2 listener does: a small declared body is read
            // whole before the slice runs, and the request timeout starts once it is in.
            // The declared size is not passed on: it would size the buffer before any
            // byte arrives and before authentication. The buffer grows with the bytes
            // received, and the reader fails a body longer or shorter than declared.
            new Content.From(reader).asBytesFuture().whenComplete(
                (bytes, error) -> {
                    if (error == null) {
                        this.serve(
                            line, headers, new Content.From(bytes), span,
                            this.timer.times(false, declared)
                        );
                    } else {
                        this.failed(error, head);
                    }
                }
            );
        } else {
            final Content origin;
            if (declared >= 0L) {
                origin = new Content.From(declared, reader);
            } else {
                origin = new Content.From(reader);
            }
            this.serve(
                line, headers, new BoundedContent(origin, this.limit.getAsLong()), span, false
            );
        }
    }

    /**
     * Hand the request to the slice and send what it answers.
     * @param line Request line
     * @param headers Request headers
     * @param content Request body
     * @param span Trace context of the request
     * @param timed Whether the request timeout applies
     */
    private void serve(
        final RequestLine line, final Headers headers, final Content content,
        final SpanContext span, final boolean timed
    ) {
        final boolean head = RqMethod.HEAD.value().equals(this.method);
        CompletionStage<Response> future;
        try {
            future = this.entry.apply(this.peer, span).response(line, headers, content);
        } catch (final Exception ex) {
            future = CompletableFuture.failedFuture(ex);
        }
        final CompletableFuture<Response> pending = future.toCompletableFuture();
        final Scheduler.Task task;
        if (timed) {
            task = this.timer.scheduler().schedule(
                () -> this.timedOut(pending, head),
                this.timer.timeout().toMillis(), TimeUnit.MILLISECONDS
            );
        } else {
            task = null;
        }
        pending.whenComplete(
            (response, error) -> {
                if (task != null) {
                    task.cancel();
                }
                if (error == null) {
                    this.answer(response, head);
                } else {
                    this.failed(error, head);
                }
            }
        );
    }

    @Override
    public void onDataAvailable(final Stream.Server strm) {
        final Http3RequestBody reader = this.body;
        if (reader != null) {
            reader.onDataAvailable();
        }
    }

    @Override
    public void onTrailer(final Stream.Server strm, final HeadersFrame frame) {
        // Trailers are ignored, as on HTTP/1.1 and HTTP/2: the read that met them
        // returns the end of the body.
    }

    @Override
    public void onIdleTimeout(
        final Stream.Server strm, final TimeoutException failure, final Promise<Boolean> promise
    ) {
        this.record(
            EcsLogger.warn(Http3Exchange.LOGGER)
                .message("HTTP/3 stream idle for longer than the idle timeout; reset")
                .eventAction("http_request")
                .field("event.reason", "idle_timeout")
        ).log();
        this.lost(failure);
        promise.succeeded(true);
    }

    @Override
    public void onFailure(final Stream.Server strm, final long error, final Throwable failure) {
        this.lost(failure);
    }

    /**
     * Send a response, unless one is sent already.
     * @param response Response
     * @param head Whether the request was {@code HEAD}
     */
    private void answer(final Response response, final boolean head) {
        if (this.answered.compareAndSet(false, true)) {
            this.send(response, head);
        } else {
            response.body().subscribe(new Cancel());
        }
    }

    /**
     * Send the response this exchange decided on.
     * @param response Response
     * @param head Whether the request was {@code HEAD}
     */
    private void send(final Response response, final boolean head) {
        if (this.gone != null) {
            response.body().subscribe(new Cancel());
            this.clientGone(response.status().code(), 0L);
            return;
        }
        final int status = response.status().code();
        final Http3Connection writer = new Http3Connection(
            this.stream,
            error -> this.record(
                EcsLogger.warn(Http3Exchange.LOGGER)
                    .message("Body of an answer sent without one failed while it was drained")
                    .eventAction("response_stream")
                    .field("event.reason", new FailureCause(error).reason())
                    .field("http.response.status_code", status)
                    .error(error)
            ).log()
        );
        this.connection = writer;
        if (this.gone != null) {
            writer.cancel(this.gone);
        }
        writer.send(response, head).whenComplete(
            (ignored, error) -> {
                if (error == null) {
                    this.refuseRest();
                } else {
                    this.unsent(error, status);
                }
            }
        );
    }

    /**
     * The slice failed: answer what the failure calls for.
     * @param error Failure of the slice's future
     * @param head Whether the request was {@code HEAD}
     */
    private void failed(final Throwable error, final boolean head) {
        if (this.answered.get()) {
            return;
        }
        final Throwable cause = Http3Exchange.unwrap(error);
        final Http3RequestBody.Malformed malformed = Http3Exchange.malformed(cause);
        if (this.gone != null) {
            if (this.answered.compareAndSet(false, true)) {
                this.clientGone(0, 0L);
            }
        } else if (RequestBodyTooLargeException.isCause(cause)) {
            this.tooLarge(-1L);
        } else if (malformed != null) {
            this.badRequest(malformed.getMessage());
        } else {
            this.record(
                EcsLogger.error(Http3Exchange.LOGGER)
                    .message("HTTP/3 request failed; answering 500")
                    .eventAction("request_serve")
                    .field("event.reason", new FailureCause(cause).reason())
                    .field("http.response.status_code", HttpStatus.INTERNAL_SERVER_ERROR_500)
                    .error(cause)
            ).log();
            this.answer(
                ResponseBuilder.internalError().textBody("Internal Server Error").build(), head
            );
        }
    }

    /**
     * The slice did not answer a timed request within the request timeout.
     * @param pending The slice's response
     * @param head Whether the request was {@code HEAD}
     */
    private void timedOut(final CompletableFuture<Response> pending, final boolean head) {
        if (pending.isDone() || !this.answered.compareAndSet(false, true)) {
            return;
        }
        pending.cancel(true);
        this.record(
            EcsLogger.warn(Http3Exchange.LOGGER)
                .message(
                    "Upstream processing timeout exceeded (" + this.timer.timeout().toMillis() + "ms)"
                )
                .eventAction("request_timeout")
                .field("event.reason", "request_timeout")
        ).log();
        this.send(
            ResponseBuilder.unavailable()
                .textBody(
                    String.format(
                        "Processing timed out after %d ms", this.timer.timeout().toMillis()
                    )
                )
                .build(),
            head
        );
    }

    /**
     * Answer 413: the body is over the request-size limit.
     * @param declared Declared length, or -1 when the limit tripped on the bytes read
     */
    private void tooLarge(final long declared) {
        this.record(
            EcsLogger.warn(Http3Exchange.LOGGER)
                .message("Request body exceeds the hard cap; rejected with 413")
                .eventAction("request_body_limit")
                .field("http.request.body.bytes", declared)
                .field("http.response.status_code", HttpStatus.PAYLOAD_TOO_LARGE_413)
        ).log();
        final String detail = "request body exceeds the configured limit of "
            + this.limit.getAsLong() + " bytes";
        final Response response;
        if (this.target != null && this.target.startsWith("/v2/")) {
            response = ResponseBuilder.payloadTooLarge()
                .jsonBody(
                    String.format(
                        "{\"errors\":[{\"code\":\"SIZE_INVALID\",\"message\":\"%s\"}]}", detail
                    )
                )
                .build();
        } else {
            response = ResponseBuilder.payloadTooLarge()
                .textBody("Payload Too Large: " + detail)
                .build();
        }
        this.answer(response, false);
    }

    /**
     * Answer 400: the request cannot be read.
     * @param why What is wrong with it
     */
    private void badRequest(final String why) {
        this.record(
            EcsLogger.info(Http3Exchange.LOGGER)
                .message("HTTP/3 request cannot be read; answering 400: " + why)
                .eventAction("http_request")
                .field("event.reason", "bad_request")
                .field("http.response.status_code", HttpStatus.BAD_REQUEST_400)
        ).log();
        this.answer(
            ResponseBuilder.badRequest().textBody("Bad Request: " + why).build(),
            RqMethod.HEAD.value().equals(this.method)
        );
    }

    /**
     * Answer 405 with the methods that are served.
     */
    private void refuseMethod() {
        final String name = this.method == null ? "" : this.method;
        EcsLogger.info(Http3Exchange.LOGGER)
            .message("Request with an unknown HTTP method refused; answering 405")
            .eventCategory("web")
            .eventAction("http_request")
            .eventOutcome("failure")
            .field("event.reason", "method_not_allowed")
            .field("http.request.method", name.length() > 32 ? name.substring(0, 32) : name)
            .field("http.response.status_code", HttpStatus.METHOD_NOT_ALLOWED_405)
            .field("url.path", LogSanitizer.sanitizeUrl(String.valueOf(this.target)))
            .field("network.protocol.version", "3")
            .traceContext(null, this.peer)
            .field("log.source", "application")
            .log();
        this.answer(
            ResponseBuilder.methodNotAllowed()
                .header("Allow", String.join(", ", Http3Exchange.METHODS))
                .build(),
            false
        );
    }

    /**
     * The stream went away (reset by the client, idle, failed): stop reading the body
     * and writing the response.
     * @param failure Why
     */
    private void lost(final Throwable failure) {
        if (this.gone == null) {
            this.gone = failure;
        }
        final Http3RequestBody reader = this.body;
        if (reader != null) {
            reader.fail(failure);
        }
        final Http3Connection writer = this.connection;
        if (writer != null) {
            writer.cancel(failure);
        }
    }

    /**
     * The response is complete: stop the client sending a body nobody reads, and end
     * the read of a slice that is still subscribed to it, as the stream will not
     * deliver the rest.
     */
    private void refuseRest() {
        final Http3RequestBody reader = this.body;
        if (this.unread && (reader == null || !reader.complete())) {
            if (reader != null) {
                reader.fail(new IOException("request body refused after the response"));
            }
            this.stream.disconnect(HTTP3ErrorCode.NO_ERROR.code(), null, Promise.Invocable.noop());
        }
    }

    /**
     * The response could not be sent in full: one record says why.
     * @param error Failure of the response
     * @param status Status of the response
     */
    private void unsent(final Throwable error, final int status) {
        final Throwable cause = Http3Exchange.unwrap(error);
        if (cause instanceof Http3Connection.Failed failed && failed.client()) {
            this.clientGone(failed.status(), failed.sent());
        } else {
            final int sent;
            final long bytes;
            if (cause instanceof Http3Connection.Failed failed) {
                sent = failed.status();
                bytes = failed.sent();
            } else {
                sent = status;
                bytes = 0L;
            }
            final Throwable root = cause.getCause() == null ? cause : cause.getCause();
            final String reason = new FailureCause(root).reason();
            this.record(
                EcsLogger.error(Http3Exchange.LOGGER)
                    .message("Error streaming response (cause: " + reason + ")")
                    .eventAction("response_stream")
                    .field("event.reason", reason)
                    .field("http.response.status_code", sent)
                    .field("http.response.body.bytes", bytes)
                    .error(root)
            ).log();
        }
    }

    /**
     * The client went away before the response was complete.
     * @param status Status sent, or 0 when none was
     * @param bytes Body bytes sent
     */
    private void clientGone(final int status, final long bytes) {
        final EcsLogger logger = this.record(
            EcsLogger.warn(Http3Exchange.LOGGER)
                .message(
                    String.format(
                        "Client reset the HTTP/3 stream before the response was complete "
                            + "(wrote %d bytes)",
                        bytes
                    )
                )
                .eventAction("response_stream")
                .field("event.reason", "client_disconnected")
                .field("http.response.body.bytes", bytes)
        );
        if (status > 0) {
            logger.field("http.response.status_code", status);
        }
        logger.log();
    }

    /**
     * Fields every record of the exchange carries.
     * @param logger Record under construction
     * @return The record
     */
    private EcsLogger record(final EcsLogger logger) {
        return logger.eventCategory("web")
            .eventOutcome("failure")
            .field("http.request.method", this.method)
            .field("url.path", LogSanitizer.sanitizeUrl(String.valueOf(this.target)))
            .field("network.protocol.version", "3")
            .traceContext(this.trace, this.peer)
            .field("log.source", "application");
    }

    /**
     * Request header fields as the slice gets them: {@code Host} comes from
     * {@code :authority} (RFC 9114, section 4.3.1), and the internal login header is
     * dropped, as on HTTP/1.1.
     * @param request Request
     * @return Headers
     * @throws BadRequest When {@code :authority} and {@code Host} disagree or are missing
     */
    private static Headers headers(final MetaData.Request request) throws BadRequest {
        final List<Header> list = new ArrayList<>(request.getHttpFields().size() + 1);
        final List<String> hosts = new ArrayList<>(1);
        for (final HttpField field : request.getHttpFields()) {
            if (AuthzSlice.LOGIN_HDR.equalsIgnoreCase(field.getName())) {
                continue;
            }
            if (field.getHeader() == HttpHeader.HOST) {
                hosts.add(field.getValue());
            }
            list.add(new Header(field.getName(), field.getValue()));
        }
        final HttpURI uri = request.getHttpURI();
        final String authority = uri == null ? null : uri.getAuthority();
        if (hosts.size() > 1) {
            throw new BadRequest("the request has more than one Host header");
        }
        if (hosts.isEmpty()) {
            if (authority == null || authority.isEmpty()) {
                throw new BadRequest("the request has no :authority and no Host header");
            }
            list.add(new Header("Host", authority));
        } else if (hosts.get(0) == null || hosts.get(0).isBlank()) {
            throw new BadRequest("the Host header is empty");
        } else if (authority != null && !authority.isEmpty()
            && !authority.equalsIgnoreCase(hosts.get(0).trim())) {
            throw new BadRequest("the :authority and the Host header differ");
        }
        return new Headers(list);
    }

    /**
     * The declared {@code Content-Length}.
     * @param fields Request fields
     * @return Length, or -1 when none is declared
     * @throws BadRequest When it is not one non-negative number
     */
    private static long declared(final HttpFields fields) throws BadRequest {
        final List<String> values = fields.getValuesList(HttpHeader.CONTENT_LENGTH);
        long res = -1L;
        for (final String value : values) {
            final long parsed;
            try {
                parsed = Long.parseLong(value.trim());
            } catch (final NumberFormatException ex) {
                throw new BadRequest("the Content-Length is not a number", ex);
            }
            if (parsed < 0L || res >= 0L && parsed != res) {
                throw new BadRequest("the Content-Length is not one non-negative number");
            }
            res = parsed;
        }
        return res;
    }

    /**
     * Whether the client waits for a 100 before it sends the body.
     * @param headers Request headers
     * @return True for {@code Expect: 100-continue}
     */
    private static boolean expectsContinue(final Headers headers) {
        boolean res = false;
        for (final Header hdr : headers.find("expect")) {
            res = res || "100-continue".equalsIgnoreCase(hdr.getValue().trim());
        }
        return res;
    }

    /**
     * The failure under the completion wrappers.
     * @param error Failure
     * @return Its cause
     */
    private static Throwable unwrap(final Throwable error) {
        Throwable res = error;
        while (res instanceof CompletionException && res.getCause() != null) {
            res = res.getCause();
        }
        return res;
    }

    /**
     * A body that did not match its {@code Content-Length}, in the cause chain.
     * @param error Failure
     * @return The failure, or null
     */
    private static Http3RequestBody.Malformed malformed(final Throwable error) {
        Throwable cursor = error;
        int hops = 0;
        Http3RequestBody.Malformed res = null;
        while (cursor != null && hops < 8 && res == null) {
            if (cursor instanceof Http3RequestBody.Malformed found) {
                res = found;
            }
            cursor = cursor.getCause();
            hops += 1;
        }
        return res;
    }

    /**
     * A request that cannot be read.
     */
    private static final class BadRequest extends Exception {

        private static final long serialVersionUID = 1L;

        /**
         * Ctor.
         * @param why What is wrong
         */
        BadRequest(final String why) {
            super(why);
        }

        /**
         * Ctor.
         * @param why What is wrong
         * @param cause Cause
         */
        BadRequest(final String why, final Throwable cause) {
            super(why, cause);
        }
    }

    /**
     * The request timeout and the requests it applies to. As on the HTTP/1.1 and
     * HTTP/2 listener, a body declared smaller than {@code buffered} is read whole
     * before the slice runs; a request without a body, or with such a body, is timed
     * from the moment the slice runs. A larger body, or one of undeclared size, is
     * streamed to the slice and the request is not timed.
     * @param timeout Request timeout; zero for none
     * @param buffered Declared body size below which the body is read first and the
     *  request is timed
     * @param scheduler Scheduler of the timeout
     */
    record Timer(Duration timeout, long buffered, Scheduler scheduler) {

        /**
         * Whether a body is read whole before the slice runs.
         * @param declared Declared body size, or -1 when there is none
         * @return True for a body declared smaller than {@code buffered}
         */
        boolean buffers(final long declared) {
            return declared >= 0L && declared < this.buffered;
        }

        /**
         * Whether a request is timed.
         * @param last Whether the request has no body
         * @param declared Declared body size, or -1 when there is none
         * @return True when the request timeout applies
         */
        boolean times(final boolean last, final long declared) {
            return !this.timeout.isZero() && (last || this.buffers(declared));
        }
    }

    /**
     * Cancels a response body that is not sent, so its resources are released.
     */
    private static final class Cancel implements Subscriber<ByteBuffer> {
        @Override
        public void onSubscribe(final Subscription sub) {
            sub.cancel();
        }

        @Override
        public void onNext(final ByteBuffer item) {
            // Cancelled.
        }

        @Override
        public void onError(final Throwable error) {
            // Cancelled.
        }

        @Override
        public void onComplete() {
            // Cancelled.
        }
    }
}
