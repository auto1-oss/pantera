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

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.auth.AuthzSlice;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.RsStatus;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.headers.Header;
import com.auto1.pantera.http.headers.ReasonPhrase;
import com.auto1.pantera.http.server.SecurityHeadersSlice;
import com.auto1.pantera.http.log.ClientAddress;
import com.auto1.pantera.http.log.EcsLogEvent;
import com.auto1.pantera.http.log.EcsLogger;
import com.auto1.pantera.http.misc.ConfigDefaults;
import com.auto1.pantera.http.slice.EcsLoggingSlice;
import com.auto1.pantera.http.log.LogSanitizer;
import co.elastic.apm.api.ElasticApm;
import co.elastic.apm.api.Transaction;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.trace.SpanContext;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.reactivex.Flowable;
import io.vertx.core.Handler;
import io.vertx.core.http.Http2Settings;
import io.vertx.core.http.HttpServerOptions;
import io.vertx.core.http.HttpVersion;
import io.vertx.reactivex.core.Vertx;
import io.vertx.reactivex.core.buffer.Buffer;
import io.vertx.reactivex.core.http.HttpServer;
import io.vertx.reactivex.core.http.HttpServerRequest;
import io.vertx.reactivex.core.http.HttpServerResponse;

import java.io.Closeable;
import java.net.HttpURLConnection;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import java.util.Objects;

/**
 * Vert.x Slice.
 *
 * <p>Multiple distinct error sites — this is the HTTP-server boundary
 * and each request-path / response-path / shutdown failure is logged
 * separately because each represents a distinct decision (return an
 * HTTP error, abort the response stream, force-close the server).
 * Kept separate by design.
 * See audit/aggressive-items.md (Tier 4 B7 duplicate-error bucket).
 */
public final class VertxSliceServer implements Closeable {

    /**
     * Body returned to the client for any unhandled server-side failure.
     *
     * <p>Deliberately carries no exception detail. A rendered throwable
     * discloses internal class names, package layout and absolute filesystem
     * paths to anyone able to provoke an error. The full stack trace is written
     * to the ERROR log instead, where it stays server-side.</p>
     */
    private static final String INTERNAL_ERROR_BODY = "Internal Server Error";

    /**
     * The request methods a handler exists for, in the order the
     * {@code Allow} header lists them. A request with any other method
     * token is refused before it reaches a slice.
     */
    private static final java.util.List<String> METHODS = java.util.Arrays.stream(
        com.auto1.pantera.http.rq.RqMethod.values()
    ).map(com.auto1.pantera.http.rq.RqMethod::value).toList();

    /**
     * Body returned when an upstream stream dies mid-response.
     */
    private static final String BAD_GATEWAY_BODY =
        "Bad Gateway: upstream stream closed prematurely";

    /**
     * Default maximum time to wait for slice response.
     */
    private static final Duration DEFAULT_REQUEST_TIMEOUT = Duration.ofMinutes(2);

    /**
     * Default maximum time to wait for in-flight requests to drain during shutdown.
     */
    private static final Duration DEFAULT_DRAIN_TIMEOUT = Duration.ofSeconds(30);

    /**
     * Longest time the rest of a request body is read and thrown away after an
     * HTTP/1.x answer given before that body was read, before the connection is
     * closed (see {@link UnreadBody}). nginx's default {@code lingering_time}: long
     * enough for a client that writes the whole body before it reads the answer to
     * finish writing a body of a few hundred MiB on a fast link, short enough that a
     * refused upload of many GiB does not hold the connection.
     */
    static final Duration DEFAULT_LINGERING = Duration.ofSeconds(30);

    /**
     * Default body buffer threshold in bytes (1 MB).
     * Request bodies smaller than this value are buffered in memory for simpler error handling.
     * Request bodies equal to or larger than this value are streamed from disk to avoid OOM.
     * Can be overridden via {@code PANTERA_BODY_BUFFER_THRESHOLD} environment variable
     * or {@code pantera.body.buffer.threshold} system property.
     */
    public static final long DEFAULT_BODY_BUFFER_THRESHOLD = 1_048_576L;

    /**
     * Environment variable name for overriding the body buffer threshold.
     */
    private static final String ENV_BODY_BUFFER_THRESHOLD = "PANTERA_BODY_BUFFER_THRESHOLD";

    /**
     * Default hard cap on a single request body, in bytes (10 GiB).
     *
     * <p>Applied to EVERY request regardless of per-repository
     * {@code content-length-max}: a declared {@code Content-Length} above it
     * is rejected with 413 before a byte is read, and a chunked body is
     * metered as it streams and rejected with 413 once it exceeds the cap.
     * Before 2.2.9 there was no server-level cap at all — the only limiter
     * was per-repository, opt-in, unset in every shipped config, and
     * trusted the declared header (resource-dos F31/F17). Override via
     * {@code PANTERA_MAX_REQUEST_BODY_BYTES}.</p>
     */
    public static final long DEFAULT_MAX_REQUEST_BODY_BYTES = 10L * 1024L * 1024L * 1024L;

    /**
     * Environment variable name for overriding the request-body cap.
     */
    private static final String ENV_MAX_REQUEST_BODY_BYTES = "PANTERA_MAX_REQUEST_BODY_BYTES";

    /**
     * HTTP/2 forbidden headers per RFC 7540 Section 8.1.2.
     * These connection-specific headers MUST NOT be included in HTTP/2 messages.
     */
    private static final Set<String> HTTP2_FORBIDDEN_HEADERS = Set.of(
        "connection",
        "keep-alive",
        "proxy-connection",
        "transfer-encoding",
        "upgrade"
    );

    /**
     * Content types that should NOT be compressed (already compressed or binary).
     * When Vert.x compression is enabled, these types get {@code Content-Encoding: identity}
     * to skip wasteful re-compression of already-compressed artifacts.
     */
    private static final Set<String> INCOMPRESSIBLE_TYPES = Set.of(
        "application/octet-stream",
        "application/java-archive",
        "application/gzip",
        "application/x-gzip",
        "application/zip",
        "application/x-tar",
        "application/x-xz",
        "application/x-bzip2",
        "application/x-rpm",
        "application/x-debian-package",
        "application/x-compressed",
        "application/x-compress",
        "application/zstd",
        "application/vnd.docker.image.rootfs.diff.tar.gzip",
        "application/vnd.oci.image.layer.v1.tar+gzip"
    );

    /**
     * File name endings of archives and other compressed files. A response
     * without a Content-Type for a path with one of these endings is not
     * compressed again: storage serves Go module zips, Python wheels and
     * sdists, and the files of a file proxy without a type, and gzip spent
     * the event loop's CPU on them for nothing. A response without a type
     * for any other path (Helm index.yaml, Conda repodata.json) is still
     * compressed.
     */
    private static final List<String> ARCHIVE_ENDINGS = List.of(
        ".zip", ".whl", ".egg", ".jar", ".war", ".ear", ".aar",
        ".gz", ".tgz", ".bz2", ".xz", ".zst", ".7z",
        ".rpm", ".deb", ".gem", ".nupkg", ".snupkg", ".crate", ".conda"
    );

    /**
     * The Vert.x.
     */
    private final Vertx vertx;

    /**
     * The slice to be served.
     */
    private final Slice served;

    /**
     * Represents options used by an HttpServer instance.
     */
    private final HttpServerOptions options;

    /**
     * Maximum time to process a single request.
     */
    private final Duration requestTimeout;

    /**
     * Maximum time to wait for in-flight requests to drain during shutdown.
     */
    private final Duration drainTimeout;

    /**
     * Body buffer threshold in bytes. Request bodies smaller than this value are
     * buffered in memory; bodies equal to or larger are streamed from disk.
     */
    private final long bodyBufferThreshold;

    /**
     * Hard cap on a single request body in bytes — see
     * {@link #DEFAULT_MAX_REQUEST_BODY_BYTES}.
     */
    private final LongSupplier maxRequestBodyBytes;

    /**
     * Longest time the rest of an unread body is read and thrown away before the
     * connection closes; see {@link #DEFAULT_LINGERING}.
     */
    private final Duration lingering;

    /**
     * HTTP/1.x connections an answer marked {@code Connection: close} because their
     * body was not read: a request that comes after it on such a connection is
     * never served. Weak keys: a closed connection leaves the set with its object.
     */
    private final Set<io.vertx.core.http.HttpConnection> closing =
        java.util.Collections.synchronizedSet(
            java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>())
        );

    /**
     * Flag to reject new requests during graceful shutdown drain window.
     */
    private final AtomicBoolean shuttingDown = new AtomicBoolean(false);

    /**
     * Whether graceful shutdown has begun rejecting new requests. Package-private
     * observability hook so tests can poll for this transition deterministically
     * instead of racing it with a fixed sleep.
     *
     * @return True once {@link #stop()} has flagged rejection of new requests
     */
    boolean isShuttingDown() {
        return this.shuttingDown.get();
    }

    /**
     * Counter of currently in-flight requests.
     */
    private final AtomicInteger inFlightRequests = new AtomicInteger(0);

    /**
     * The Http server reference (lock-free).
     */
    private final AtomicReference<HttpServer> serverRef;

    /**
     * @param vertx The vertx.
     * @param served The slice to be served.
     */
    public VertxSliceServer(final Vertx vertx, final Slice served) {
        this(vertx, served, new HttpServerOptions().setPort(0), DEFAULT_REQUEST_TIMEOUT);
    }

    /**
     * @param served The slice to be served.
     * @param port The port.
     */
    public VertxSliceServer(final Slice served, final Integer port) {
        this(Vertx.vertx(), served, new HttpServerOptions().setPort(port), DEFAULT_REQUEST_TIMEOUT);
    }

    /**
     * @param vertx The vertx.
     * @param served The slice to be served.
     * @param port The port.
     */
    public VertxSliceServer(Vertx vertx, Slice served, Integer port) {
        this(vertx, served, new HttpServerOptions().setPort(port), DEFAULT_REQUEST_TIMEOUT);
    }

    /**
     * @param vertx The vertx.
     * @param served The slice to be served.
     * @param options The options to use.
     */
    public VertxSliceServer(Vertx vertx, Slice served, HttpServerOptions options) {
        this(vertx, served, options, DEFAULT_REQUEST_TIMEOUT);
    }

    /**
     * @param vertx The vertx.
     * @param served The slice to be served.
     * @param port The port.
     * @param requestTimeout Maximum time to process a single request. Zero disables timeout enforcement.
     */
    public VertxSliceServer(
        final Vertx vertx,
        final Slice served,
        final Integer port,
        final Duration requestTimeout
    ) {
        this(vertx, served, new HttpServerOptions()
            .setPort(port)
            .setIdleTimeout(60)  // Close idle connections after 60 seconds
            .setTcpKeepAlive(true)
            .setTcpNoDelay(true)
            .setUseAlpn(true)  // Enable ALPN for HTTP/2 negotiation
            .setHttp2ClearTextEnabled(true)  // Enable HTTP/2 over cleartext (h2c) for AWS NLB
            // HTTP/2 flow control windows — RFC 7540 default for both stream and connection is 64 KB,
            // which caps upload throughput to ~1 MB/s on a 55 ms LAN (window / RTT).
            // setInitialSettings controls the per-stream INITIAL_WINDOW_SIZE sent in the SETTINGS frame.
            // setHttp2ConnectionWindowSize controls the connection-level aggregate window (RFC 7540 §6.9).
            // Enterprise standard: 16 MB/stream, 128 MB connection = throughput effectively unconstrained.
            .setInitialSettings(
                new Http2Settings()
                    .setInitialWindowSize(16 * 1024 * 1024)
            )
            .setHttp2ConnectionWindowSize(128 * 1024 * 1024)
            // HTTP compression for text metadata (binary artifacts opt out, see
            // INCOMPRESSIBLE_TYPES). Level 1: on npm packuments it is ~1.7x
            // faster than level 6 for ~20% larger output. Deflate runs on the
            // event loop inside JNI critical sections that hold off GC, and
            // packuments reach tens of MB.
            .setCompressionSupported(true)
            .setCompressionLevel(1),
            requestTimeout);
    }

    /**
     * @param vertx The vertx.
     * @param served The slice to be served.
     * @param options The options to use.
     * @param requestTimeout Maximum time to process a single request. Zero disables timeout enforcement.
     */
    public VertxSliceServer(
        final Vertx vertx,
        final Slice served,
        final HttpServerOptions options,
        final Duration requestTimeout
    ) {
        this(vertx, served, options, requestTimeout, DEFAULT_DRAIN_TIMEOUT);
    }

    /**
     * Defaults for everything but the request-body cap, which is read
     * through the supplier on every request (DB-backed admin setting).
     * @param vertx The vertx.
     * @param served The slice to be served.
     * @param options The options to use.
     * @param requestTimeout Maximum time to process a single request. Zero disables timeout enforcement.
     * @param maxRequestBodyBytes Live source of the hard cap on a single request body in bytes.
     */
    public VertxSliceServer(
        final Vertx vertx,
        final Slice served,
        final HttpServerOptions options,
        final Duration requestTimeout,
        final LongSupplier maxRequestBodyBytes
    ) {
        this(vertx, served, options, requestTimeout, DEFAULT_DRAIN_TIMEOUT,
            ConfigDefaults.getLong(ENV_BODY_BUFFER_THRESHOLD, DEFAULT_BODY_BUFFER_THRESHOLD),
            maxRequestBodyBytes);
    }

    /**
     * @param vertx The vertx.
     * @param served The slice to be served.
     * @param options The options to use.
     * @param requestTimeout Maximum time to process a single request. Zero disables timeout enforcement.
     * @param drainTimeout Maximum time to wait for in-flight requests to drain during shutdown.
     */
    public VertxSliceServer(
        final Vertx vertx,
        final Slice served,
        final HttpServerOptions options,
        final Duration requestTimeout,
        final Duration drainTimeout
    ) {
        this(vertx, served, options, requestTimeout, drainTimeout,
            ConfigDefaults.getLong(ENV_BODY_BUFFER_THRESHOLD, DEFAULT_BODY_BUFFER_THRESHOLD));
    }

    /**
     * @param vertx The vertx.
     * @param served The slice to be served.
     * @param options The options to use.
     * @param requestTimeout Maximum time to process a single request. Zero disables timeout enforcement.
     * @param drainTimeout Maximum time to wait for in-flight requests to drain during shutdown.
     * @param bodyBufferThreshold Body buffer threshold in bytes; see the canonical ctor.
     */
    public VertxSliceServer(
        final Vertx vertx,
        final Slice served,
        final HttpServerOptions options,
        final Duration requestTimeout,
        final Duration drainTimeout,
        final long bodyBufferThreshold
    ) {
        this(vertx, served, options, requestTimeout, drainTimeout, bodyBufferThreshold,
            ConfigDefaults.getLong(ENV_MAX_REQUEST_BODY_BYTES, DEFAULT_MAX_REQUEST_BODY_BYTES));
    }

    /**
     * @param vertx The vertx.
     * @param served The slice to be served.
     * @param options The options to use.
     * @param requestTimeout Maximum time to process a single request. Zero disables timeout enforcement.
     * @param drainTimeout Maximum time to wait for in-flight requests to drain during shutdown.
     * @param bodyBufferThreshold Body buffer threshold in bytes. Bodies smaller than this are buffered
     *     in memory; bodies equal to or larger are streamed from disk. Must be positive.
     * @param maxRequestBodyBytes Hard cap on a single request body in bytes, metered on
     *     actual bytes for declared and chunked framing alike. Must be positive.
     */
    public VertxSliceServer(
        final Vertx vertx,
        final Slice served,
        final HttpServerOptions options,
        final Duration requestTimeout,
        final Duration drainTimeout,
        final long bodyBufferThreshold,
        final long maxRequestBodyBytes
    ) {
        this(vertx, served, options, requestTimeout, drainTimeout, bodyBufferThreshold,
            VertxSliceServer.fixedCap(maxRequestBodyBytes));
    }

    /**
     * Canonical ctor. The request-body cap is read through {@code
     * maxRequestBodyBytes} on every request, so a DB-backed admin setting
     * applies without a restart; the supplier must be cheap and non-blocking
     * (it runs on the event loop).
     * @param vertx The vertx.
     * @param served The slice to be served.
     * @param options The options to use.
     * @param requestTimeout Maximum time to process a single request. Zero disables timeout enforcement.
     * @param drainTimeout Maximum time to wait for in-flight requests to drain during shutdown.
     * @param bodyBufferThreshold Body buffer threshold in bytes; must be positive.
     * @param maxRequestBodyBytes Live source of the hard cap on a single request body in
     *     bytes, metered on actual bytes for declared and chunked framing alike.
     */
    public VertxSliceServer(
        final Vertx vertx,
        final Slice served,
        final HttpServerOptions options,
        final Duration requestTimeout,
        final Duration drainTimeout,
        final long bodyBufferThreshold,
        final LongSupplier maxRequestBodyBytes
    ) {
        this(
            vertx, served, options, requestTimeout, drainTimeout, bodyBufferThreshold,
            maxRequestBodyBytes, VertxSliceServer.DEFAULT_LINGERING
        );
    }

    /**
     * Canonical constructor, with the bound of the read of an unread body (tests).
     * @param vertx The vertx.
     * @param served The slice to be served.
     * @param options The options to use.
     * @param requestTimeout Maximum time to process a single request. Zero disables timeout enforcement.
     * @param drainTimeout Maximum time to wait for in-flight requests to drain during shutdown.
     * @param bodyBufferThreshold Body buffer threshold in bytes; must be positive.
     * @param maxRequestBodyBytes Live source of the hard cap on a single request body in bytes.
     * @param lingering Longest time the rest of a body answered unread is read and
     *     thrown away before the connection closes; must be positive.
     */
    VertxSliceServer(
        final Vertx vertx,
        final Slice served,
        final HttpServerOptions options,
        final Duration requestTimeout,
        final Duration drainTimeout,
        final long bodyBufferThreshold,
        final LongSupplier maxRequestBodyBytes,
        final Duration lingering
    ) {
        this.vertx = Objects.requireNonNull(vertx, "vertx must not be null");
        // T-S05: wrap the served slice in the outermost security-headers
        // decorator. Emit HSTS only when this listener is TLS-terminated
        // — a cleartext HTTP server emitting HSTS would coerce browsers
        // to HTTPS even though no TLS endpoint exists. options.isSsl()
        // is the authoritative signal Vert.x uses to configure the
        // server socket; mirroring it here keeps the slice and listener
        // in lockstep without an extra config knob.
        this.served = new SecurityHeadersSlice(
            Objects.requireNonNull(served, "served must not be null"),
            Objects.requireNonNull(options, "options must not be null").isSsl()
        );
        this.options = options;
        this.requestTimeout = Objects.requireNonNull(requestTimeout, "requestTimeout must not be null");
        this.drainTimeout = Objects.requireNonNull(drainTimeout, "drainTimeout must not be null");
        if (requestTimeout.isNegative()) {
            throw new IllegalArgumentException("requestTimeout must be zero or positive");
        }
        if (drainTimeout.isNegative()) {
            throw new IllegalArgumentException("drainTimeout must be zero or positive");
        }
        if (bodyBufferThreshold <= 0) {
            throw new IllegalArgumentException("bodyBufferThreshold must be positive");
        }
        this.maxRequestBodyBytes = Objects.requireNonNull(
            maxRequestBodyBytes, "maxRequestBodyBytes must not be null"
        );
        this.bodyBufferThreshold = bodyBufferThreshold;
        this.lingering = Objects.requireNonNull(lingering, "lingering must not be null");
        if (lingering.isZero() || lingering.isNegative()) {
            throw new IllegalArgumentException("lingering must be positive");
        }
        this.serverRef = new AtomicReference<>();
    }

    /**
     * Validate a fixed cap and wrap it.
     * @param maxRequestBodyBytes Cap in bytes, must be positive
     * @return Constant supplier
     */
    private static LongSupplier fixedCap(final long maxRequestBodyBytes) {
        if (maxRequestBodyBytes <= 0) {
            throw new IllegalArgumentException("maxRequestBodyBytes must be positive");
        }
        return () -> maxRequestBodyBytes;
    }

    /**
     * Get the configured request-body cap.
     * @return Cap in bytes
     */
    public long maxRequestBodyBytes() {
        return this.maxRequestBodyBytes.getAsLong();
    }

    /**
     * Get the configured port (may be 0 for random assignment).
     * Use actualPort() to get the port the server is actually listening on.
     * @return Configured port
     */
    public int configuredPort() {
        return options.getPort();
    }

    /**
     * Get the actual port the server is listening on.
     * @return Actual port, or -1 if server not started
     */
    public int actualPort() {
        HttpServer server = this.serverRef.get();
        return server != null ? server.actualPort() : -1;
    }

    /**
     * @deprecated Use configuredPort() or actualPort() instead
     * @return Configured port
     */
    @Deprecated
    public int port() {
        return configuredPort();
    }

    /**
     * Maximum attempts to bind the listening socket before giving up.
     * A freshly-released port (e.g. right after a fast restart, or a test
     * harness probing for a free ephemeral port and then handing it to us)
     * can still be caught in a brief OS-level TIME_WAIT/SO_REUSEADDR window —
     * a transient race, not a genuinely occupied port. Retrying the SAME
     * configured port a few times with a short backoff absorbs that race;
     * it never silently rebinds to a different port.
     */
    private static final int BIND_MAX_ATTEMPTS = 3;

    /**
     * Backoff between bind attempts.
     */
    private static final Duration BIND_RETRY_BACKOFF = Duration.ofMillis(50);

    /**
     * Start the server.
     *
     * <p>Blocks until the socket is bound. The bind itself completes on a
     * Vert.x event loop, so this method must never be called ON an event
     * loop: it would wait for itself forever and freeze every connection
     * pinned to that loop. Call it from a boot or worker thread
     * ({@code executeBlocking}).</p>
     *
     * @return Port the server is listening on.
     * @throws IllegalStateException When called on a Vert.x event-loop thread
     */
    public int start() {
        if (io.vertx.core.Context.isOnEventLoopThread()) {
            throw new IllegalStateException(
                "VertxSliceServer.start() blocks until the port is bound and must not "
                    + "run on a Vert.x event-loop thread; call it from a worker thread"
            );
        }
        this.shuttingDown.set(false);
        for (int attempt = 1; attempt <= BIND_MAX_ATTEMPTS; attempt++) {
            final HttpServer server = this.vertx.createHttpServer(this.options);
            server.requestHandler(this.proxyHandler());

            // Set atomically before blocking - fails if already started
            if (!this.serverRef.compareAndSet(null, server)) {
                throw new IllegalStateException("Server was already started");
            }

            try {
                // Block OUTSIDE of any lock
                server.rxListen().blockingGet();
                return server.actualPort();
            } catch (final RuntimeException ex) {
                this.serverRef.compareAndSet(server, null);
                if (attempt == BIND_MAX_ATTEMPTS || !isBindException(ex)) {
                    throw ex;
                }
                EcsLogger.warn("com.auto1.pantera.vertx")
                    .message(String.format(
                        "Bind attempt %d/%d failed transiently, retrying", attempt, BIND_MAX_ATTEMPTS))
                    .eventCategory("network")
                    .eventAction("server_bind_retry")
                    .field("log.source", "application")
                    .log();
                try {
                    Thread.sleep(BIND_RETRY_BACKOFF.toMillis() * attempt);
                } catch (final InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    ex.addSuppressed(interrupted);
                    throw ex;
                }
            }
        }
        // Unreachable: the loop above always either returns or throws.
        throw new IllegalStateException("Server failed to bind after " + BIND_MAX_ATTEMPTS + " attempts");
    }

    /**
     * Whether {@code ex} (or a cause in its chain) is a {@link java.net.BindException} —
     * RxJava's {@code blockingGet()} wraps the checked upstream failure in a
     * {@link RuntimeException}, so the real cause must be unwrapped.
     *
     * @param ex Exception thrown by {@code rxListen().blockingGet()}
     * @return True if a {@link java.net.BindException} is anywhere in the cause chain
     */
    private static boolean isBindException(final Throwable ex) {
        Throwable cause = ex;
        while (cause != null) {
            if (cause instanceof java.net.BindException) {
                return true;
            }
            cause = cause.getCause();
        }
        return false;
    }

    /**
     * Stop the server with graceful drain of in-flight requests.
     * This method blocks the calling thread for up to {@code drainTimeout}
     * while waiting for in-flight requests to complete.
     */
    public void stop() {
        HttpServer server = this.serverRef.getAndSet(null);
        if (server != null) {
            // Phase 1: Reject new requests immediately
            this.shuttingDown.set(true);
            EcsLogger.info("com.auto1.pantera.vertx")
                .message(String.format("Initiating graceful shutdown, draining %d in-flight requests", this.inFlightRequests.get()))
                .eventCategory("web")
                .eventAction("server_drain")
                .field("log.source", "application")
                .log();
            // Phase 2: Wait for in-flight requests to drain
            final long deadline = System.currentTimeMillis() + this.drainTimeout.toMillis();
            while (this.inFlightRequests.get() > 0 && System.currentTimeMillis() < deadline) {
                try {
                    Thread.sleep(100);
                } catch (InterruptedException e) {
                    // EXPECTED: outer shutdown re-interrupted us during
                    // drain — restore the flag and exit the wait loop;
                    // the remaining-count log below will report status.
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            final int remaining = this.inFlightRequests.get();
            if (remaining > 0) {
                EcsLogger.warn("com.auto1.pantera.vertx")
                    .message(String.format("Drain timeout expired with %d in-flight requests, forcing shutdown", remaining))
                    .eventCategory("web")
                    .eventAction("server_drain")
                    .eventOutcome("failure")
                    .field("event.reason", "request_timeout")
                    .field("log.source", "application")
                    .log();
            } else {
                EcsLogger.info("com.auto1.pantera.vertx")
                    .message("All in-flight requests drained successfully")
                    .eventCategory("web")
                    .eventAction("server_drain")
                    .eventOutcome("success")
                    .field("log.source", "application")
                    .log();
            }
            // Phase 3: Close the server
            server.rxClose().blockingAwait();
        } else {
            EcsLogger.warn("com.auto1.pantera.vertx")
                .message("stop() called but server was not started")
                .eventCategory("web")
                .eventAction("server_stop")
                .eventOutcome("unknown")
                .field("event.reason", "skipped")
                .field("log.source", "application")
                .log();
        }
    }

    /**
     * Get the current number of in-flight requests.
     * Returns a point-in-time snapshot that may be stale immediately.
     * @return Number of requests currently being processed
     */
    public int inFlightCount() {
        return this.inFlightRequests.get();
    }

    /**
     * Get the configured body buffer threshold in bytes.
     * Request bodies smaller than this value are buffered in memory;
     * bodies equal to or larger are streamed from disk.
     * @return Body buffer threshold in bytes
     */
    public long bodyBufferThreshold() {
        return this.bodyBufferThreshold;
    }

    @Override
    public void close() {
        this.stop();
    }

    /**
     * Refuse a request whose body exceeds the hard cap with
     * {@code 413 Payload Too Large}, logging the state transition. On
     * HTTP/1.x the answer is marked {@code Connection: close}, and the caller
     * closes the connection after it ({@link UnreadBody#close()}),
     * because an unread (declared) or partially-read (chunked) body would
     * otherwise desync keep-alive framing; on HTTP/2 only the stream is reset.
     *
     * @param req The request
     * @param guarded Thread-safe response guard
     * @param declared Declared Content-Length, or -1 when the cap tripped on
     *  a metered chunked body
     * @param unread The unread body of the request
     */
    private void rejectTooLarge(
        final HttpServerRequest req,
        final GuardedHttpServerResponse guarded,
        final long declared,
        final UnreadBody unread
    ) {
        EcsLogger.warn("com.auto1.pantera.vertx")
            .message("Request body exceeds the hard cap; rejected with 413")
            .eventCategory("web")
            .eventAction("request_body_limit")
            .eventOutcome("failure")
            .field("http.request.method", req.method().name())
            .field("url.path", LogSanitizer.sanitizeUrl(req.uri()))
            .field("http.request.body.bytes", declared)
            .field("http.response.status_code", HttpURLConnection.HTTP_ENTITY_TOO_LARGE)
            .field("log.source", "http")
            .log();
        final boolean h2 = req.version() == HttpVersion.HTTP_2;
        // HTTP/1.x: the unread body would desync keep-alive framing.
        // HTTP/2 forbids connection-specific headers (RFC 9113 8.2.2);
        // sending one is a protocol error that kills the whole h2c
        // connection, and every other stream multiplexed on it: refuse()
        // does nothing there.
        unread.refuse();
        final String detail = "request body exceeds the configured limit of "
            + this.maxRequestBodyBytes.getAsLong() + " bytes";
        final String message;
        if (req.path().startsWith("/v2/")) {
            // Docker Registry API: clients print OCI error bodies.
            if (!req.response().headWritten()) {
                req.response().putHeader("Content-Type", "application/json");
            }
            message = String.format(
                "{\"errors\":[{\"code\":\"SIZE_INVALID\",\"message\":\"%s\"}]}", detail
            );
        } else {
            message = "Payload Too Large: " + detail;
        }
        final boolean sent = guarded.safeSendError(
            "proxyHandler.requestBodyLimit", HttpURLConnection.HTTP_ENTITY_TOO_LARGE, message
        );
        if (h2 && sent) {
            // HTTP/2: the complete response was sent before the request body;
            // tell the client to stop sending it (RST_STREAM NO_ERROR,
            // RFC 9113 8.1) instead of closing the connection.
            req.response().reset(0L);
        }
    }

    /**
     * Answer a request whose method no handler exists for with 405 and the
     * methods that are served.
     *
     * @param req Request
     */
    private static void refuseMethod(final HttpServerRequest req) {
        final String method = req.method().name();
        EcsLogger.info("com.auto1.pantera.vertx")
            .message("Request with an unknown HTTP method refused; answering 405")
            .eventCategory("web")
            .eventAction("http_request")
            .eventOutcome("failure")
            .field("event.reason", "method_not_allowed")
            .field("http.request.method", method.length() > 32 ? method.substring(0, 32) : method)
            .field("http.response.status_code", HttpURLConnection.HTTP_BAD_METHOD)
            .field("url.path", req.path())
            .field("log.source", "application")
            .log();
        req.response()
            .setStatusCode(HttpURLConnection.HTTP_BAD_METHOD)
            .putHeader("Allow", String.join(", ", VertxSliceServer.METHODS))
            .end();
    }

    /**
     * A handler which proxy incoming requests to encapsulated slice.
     * @return The request handler.
     */
    private Handler<HttpServerRequest> proxyHandler() {
        return (HttpServerRequest req) -> {
            if (UnreadBody.closes(req, this.closing)) {
                // An earlier answer on this HTTP/1.x connection said Connection:
                // close, its body unread: a request after that body is not served.
                req.connection().getDelegate().close();
                return;
            }
            // FAST PATH: Handle NLB/load-balancer health checks directly in Vert.x
            // without going through any middleware (metrics, logging, timeouts, futures).
            // This guarantees zero connection leak risk and sub-millisecond response.
            final String path = req.path();
            if ("/.health".equals(path)) {
                req.response()
                    .setStatusCode(200)
                    .putHeader("Content-Type", "application/json;charset=utf-8")
                    .end("{\"status\":\"ok\"}");
                return;
            }
            if (!VertxSliceServer.METHODS.contains(req.method().name())) {
                // A method no handler exists for, including any made-up
                // token. It used to fail further down as a 500 with a stack
                // trace in the log; it is refused here, before a transaction,
                // a slice or a log record of more than one line is spent.
                VertxSliceServer.refuseMethod(req);
                return;
            }
            this.inFlightRequests.incrementAndGet();
            if (this.shuttingDown.get()) {
                this.inFlightRequests.decrementAndGet();
                req.response().setStatusCode(503);
                req.response().end("Service Unavailable: server is shutting down");
                return;
            }
            // Create APM transaction for this HTTP request.
            // Extract incoming W3C traceparent / B3 headers FIRST so the APM
            // transaction inherits the upstream trace.id, then EcsLoggingSlice
            // downstream re-derives the same trace.id from the same headers via
            // SpanContext.extract — keeping APM trace-id and ECS log trace.id
            // aligned for an inbound request that already carries one.
            final Transaction transaction = ElasticApm.startTransactionWithRemoteParent(
                req::getHeader
            );

            // Create request ID for logging and debugging
            final String requestId = req.method().name() + " " + extractRouteName(req.uri())
                + " (" + Integer.toHexString(System.identityHashCode(req)) + ")";

            // CRITICAL: Create guarded response to prevent race conditions between
            // timeout handler, normal completion, and error handlers.
            // This ensures response.end() is called exactly once.
            final GuardedHttpServerResponse guardedResponse = new GuardedHttpServerResponse(
                req.response(), requestId
            );
            // An HTTP/1.x answer given before the body was read to its end
            // closes the connection after it, once the rest of the body was
            // read and thrown away or the lingering bound expired (see
            // UnreadBody). Watched on the streaming path, where the slice reads
            // the body, and on the declared-size 413; a body below the buffer
            // threshold is read in full before the slice runs.
            final UnreadBody unread = new UnreadBody(req, this.closing, this.lingering);

            try {
                // Set transaction metadata
                transaction.setType(Transaction.TYPE_REQUEST);
                transaction.setName(req.method().name() + " " + extractRouteName(req.uri()));
                transaction.addLabel("http.method", req.method().name());
                transaction.addLabel("http.url", req.uri());
                transaction.addLabel("http.version", req.version().toString());

                // Add remote address if available
                if (req.remoteAddress() != null) {
                    transaction.addLabel("client.ip", req.remoteAddress().host());
                }

                // Detect whether the request carries a body:
                // 1. Content-Length header with non-zero value, OR
                // 2. Transfer-Encoding: chunked (no Content-Length, size unknown)
                final boolean hasContentLength = req.headers().contains("Content-Length")
                    && !"0".equals(req.getHeader("Content-Length"));
                final boolean isChunked = "chunked".equalsIgnoreCase(
                    req.getHeader("Transfer-Encoding"));
                final boolean hasBody = hasContentLength || isChunked;
                if (hasBody) {
                    final long contentLength = hasContentLength
                        ? Long.parseLong(req.getHeader("Content-Length")) : -1L;

                    // Hard request-body cap (resource-dos F31/F17, 2.2.9): a declared
                    // size above the cap is refused before a single body byte is read
                    // or any slice runs — the declared length used to flow straight
                    // into Content.From and, on an auth-denial path, into an eager
                    // allocation of that size. Chunked bodies are metered below.
                    if (contentLength > this.maxRequestBodyBytes.getAsLong()) {
                        if (req.version() != HttpVersion.HTTP_2) {
                            // Held paused until the answer is out, then read and
                            // thrown away before the connection closes.
                            final io.vertx.core.Context here = io.vertx.core.Vertx.currentContext();
                            unread.watch(
                                new RequestBodyPublisher(
                                    req.getDelegate(),
                                    here != null ? here : this.vertx.getDelegate().getOrCreateContext(),
                                    contentLength
                                )
                            );
                        }
                        this.rejectTooLarge(req, guardedResponse, contentLength, unread);
                        unread.close();
                        transaction.setResult("error");
                        transaction.end();
                        this.inFlightRequests.decrementAndGet();
                        return;
                    }

                    // For small bodies with known size (< threshold), buffer for simpler error handling.
                    // For large bodies or chunked transfers (unknown size), stream directly.
                    if (hasContentLength && contentLength < this.bodyBufferThreshold) {
                        // Small body - buffer for simpler error handling.
                        // The interim 100 must go out BEFORE buffering: a client
                        // that sent Expect: 100-continue withholds the body until
                        // it sees it, so waiting for the body first stalls every
                        // small upload until the client's own expect timeout.
                        continueResponseFut(VertxSliceServer.requestHeaders(req), req.response());
                        req.bodyHandler(body -> {
                            EcsLogger.debug("com.auto1.pantera.vertx")
                                .message("Small request body buffered")
                                .eventCategory("web")
                                .eventAction("request_buffer")
                                .field("http.request.body.bytes", body.length())
                                .field("log.source", "application")
                                .log();
                            this.serveWithBody(req, body, guardedResponse).whenComplete((result, throwable) -> {
                                try {
                                    if (throwable != null) {
                                        // The failure is on record already: by the serve stage,
                                        // or by the terminator that broke the response off.
                                        VertxSliceServer.answerFailure(
                                            transaction, throwable, guardedResponse,
                                            "proxyHandler.serveWithBody.error"
                                        );
                                    } else {
                                        transaction.setResult("success");
                                    }
                                } finally {
                                    transaction.end();
                                    this.inFlightRequests.decrementAndGet();
                                }
                            });
                        });
                    } else {
                        // Large body or chunked transfer - stream directly to slice
                        EcsLogger.debug("com.auto1.pantera.vertx")
                            .message("Streaming large request body")
                            .eventCategory("web")
                            .eventAction("request_stream")
                            .field("http.request.body.bytes", contentLength)
                            .field("log.source", "application")
                            .log();
                        this.serveWithStream(req, contentLength, guardedResponse, unread).whenComplete((result, throwable) -> {
                            try {
                                if (throwable != null
                                    && com.auto1.pantera.http.RequestBodyTooLargeException.isCause(throwable)) {
                                    // A metered (chunked) body crossed the hard cap while the
                                    // slice was consuming it — a limit, not a server fault.
                                    this.rejectTooLarge(req, guardedResponse, -1L, unread);
                                    transaction.setResult("error");
                                } else if (throwable != null) {
                                    // The failure is on record already: by the serve stage,
                                    // or by the terminator that broke the response off.
                                    VertxSliceServer.answerFailure(
                                        transaction, throwable, guardedResponse,
                                        "proxyHandler.serveWithStream.error"
                                    );
                                } else {
                                    transaction.setResult("success");
                                }
                            } finally {
                                // The answer ended, whichever path wrote it.
                                unread.close();
                                transaction.end();
                                this.inFlightRequests.decrementAndGet();
                            }
                        });
                    }
                } else {
                    // No body, serve immediately
                    this.serve(req, null, guardedResponse).whenComplete((result, throwable) -> {
                        try {
                            if (throwable != null) {
                                // The failure is on record already: by the serve stage,
                                // or by the terminator that broke the response off.
                                VertxSliceServer.answerFailure(
                                    transaction, throwable, guardedResponse,
                                    "proxyHandler.serve.error"
                                );
                            } else {
                                transaction.setResult("success");
                            }
                        } finally {
                            transaction.end();
                            this.inFlightRequests.decrementAndGet();
                        }
                    });
                }
            } catch (final Exception ex) {
                EcsLogger.error("com.auto1.pantera.vertx")
                    .message("Exception in proxy handler")
                    .eventCategory("web")
                    .eventAction("request_handle")
                    .eventOutcome("failure")
                    .error(ex)
                    .field("log.source", "application")
                    .log();
                transaction.captureException(ex);
                transaction.setResult("error");
                transaction.end();
                this.inFlightRequests.decrementAndGet();
                guardedResponse.safeSendError(
                    "proxyHandler.exception",
                    HttpURLConnection.HTTP_INTERNAL_ERROR,
                    INTERNAL_ERROR_BODY
                );
                unread.close();
            }
        };
    }

    /**
     * Finish a request whose serving failed: mark the APM transaction and
     * answer 500 unless the response is terminated already. The failure was
     * logged by the stage that saw it, so nothing is logged here, and a
     * response {@link ResponseTerminator} broke off is not ended again.
     *
     * @param transaction APM transaction of the request
     * @param throwable Failure
     * @param guarded Response guard
     * @param caller Name of the calling path, for the guard
     */
    private static void answerFailure(
        final Transaction transaction,
        final Throwable throwable,
        final GuardedHttpServerResponse guarded,
        final String caller
    ) {
        transaction.setResult("error");
        if (ReportedFailure.clientGone(throwable)) {
            return;
        }
        transaction.captureException(throwable);
        if (!guarded.isTerminated()) {
            guarded.safeSendError(
                caller, HttpURLConnection.HTTP_INTERNAL_ERROR, INTERNAL_ERROR_BODY
            );
        }
    }

    /**
     * Request headers with the authority normalised into a {@code Host} header.
     *
     * <p>HTTP/2 carries the authority in the {@code :authority} pseudo-header,
     * which Vert.x deliberately keeps out of {@link
     * io.vertx.reactivex.core.http.HttpServerRequest#headers()} — h2 forbids
     * {@code Host} on the wire. Every slice that derives a client-facing URL
     * reads {@code Host}, so an h2 request otherwise looks hostless and the
     * derivation falls back to a literal {@code localhost}, emitting
     * unreachable URLs in package metadata. Restoring it here keeps every
     * downstream slice protocol-agnostic.</p>
     *
     * <p>The port is carried only when the client sent one, so the value
     * matches what the same client would have put in an HTTP/1.1 {@code Host}
     * header — host-allowlist comparisons are exact, including any port.</p>
     *
     * <p>The internal login header ({@link AuthzSlice#LOGIN_HDR}) is dropped:
     * it names the authenticated user and is stamped by the authorization
     * slices only. Accepted from the wire it would let a client claim to be
     * someone else wherever a slice reads the login.</p>
     *
     * @param req Inbound request
     * @return Headers, with {@code Host} present whenever an authority is known
     */
    private static Headers requestHeaders(final HttpServerRequest req) {
        Headers result = Headers.from(req.headers());
        if (!result.find(AuthzSlice.LOGIN_HDR).isEmpty()) {
            final Headers clean = new Headers();
            for (final Header hdr : result) {
                if (!AuthzSlice.LOGIN_HDR.equalsIgnoreCase(hdr.getKey())) {
                    clean.add(hdr);
                }
            }
            result = clean;
        }
        if (result.values("Host").isEmpty()) {
            final io.vertx.reactivex.core.net.HostAndPort authority = req.authority();
            if (authority != null && authority.host() != null && !authority.host().isEmpty()) {
                final String value;
                if (authority.port() >= 0) {
                    value = String.format("%s:%d", authority.host(), authority.port());
                } else {
                    value = authority.host();
                }
                // Headers.from() backs itself with an immutable list; copy()
                // is what makes it appendable. Only the h2 path pays for it.
                result = result.copy().add(new Header("Host", value));
            }
        }
        return result;
    }

    /**
     * Extract route name from URI for transaction naming.
     * Simplifies paths like /maven-central/com/foo/bar/1.0/artifact.jar to /maven-central/*
     */
    private static String extractRouteName(String uri) {
        if (uri == null || uri.isEmpty()) {
            return "/";
        }
        // Split by '/' and keep first 2 segments (e.g., /maven-central/com/... -> /maven-central/*)
        String[] parts = uri.split("/");
        if (parts.length <= 2) {
            return uri;
        }
        // Return repo name pattern: /repo-name/*
        return "/" + parts[1] + "/*";
    }

    /**
     * Serve HTTP request with streaming body (for large uploads).
     *
     * <p>Converts Vert.x request stream directly to reactive Content without buffering,
     * enabling memory-efficient large file uploads. Supports both sized (Content-Length)
     * and chunked (Transfer-Encoding: chunked) request bodies.</p>
     *
     * @param req HTTP request.
     * @param contentLength Known content length, or -1 if unknown (chunked transfer).
     * @param guardedResponse Thread-safe response guard.
     * @param unread Marks an answer given before the body was read to its end.
     * @return Completion of request serving.
     */
    private CompletionStage<Void> serveWithStream(
        final HttpServerRequest req,
        final long contentLength,
        final GuardedHttpServerResponse guardedResponse,
        final UnreadBody unread
    ) {
        final Headers requestHeaders = VertxSliceServer.requestHeaders(req);
        // One trace context per request: the access slice and every record
        // this server writes for the exchange use the same trace.id.
        final SpanContext span = SpanContext.extract(requestHeaders);
        final RequestLogContext ctx = RequestLogContext.from(
            req, requestHeaders, span.traceId(), this.options.isUseProxyProtocol()
        );
        final Slice loggedSlice = new EcsLoggingSlice(
            this.served, ctx.remoteHost(), span, this.options.isUseProxyProtocol()
        );

        // Cancel hook installed by the response subscription (see accept()).
        // Fired when the client closes the connection, the response write fails,
        // or the incoming request body stream errors (upload path). This propagates
        // disconnect downstream so reactive tees (StreamThroughCache / DiskCacheStorage)
        // release file channels and temp files promptly.
        final java.util.concurrent.atomic.AtomicReference<Runnable> cancelHook =
            new java.util.concurrent.atomic.AtomicReference<>(() -> { });
        // Client closed connection mid-response — cancel upstream work.
        req.connection().closeHandler(v -> cancelHook.get().run());
        // Response write failed (TCP reset, buffer overrun) — same treatment.
        req.response().exceptionHandler(err -> cancelHook.get().run());
        // Incoming request body error (upload path) — ditto.
        req.exceptionHandler(err -> cancelHook.get().run());

        addRequestContext(
            EcsLogger.debug("com.auto1.pantera.vertx")
                .message("Serving request with streaming body")
                .eventCategory("web")
                .eventAction("request_serve_stream")
                .field("http.request.method", req.method().name())
                .field("url.path", LogSanitizer.sanitizeUrl(req.uri()))
                .field("http.request.body.bytes", contentLength)
                .field("log.source", "http"),
            ctx
        ).log();

        final boolean isHead = "HEAD".equals(req.method().name());

        // STREAMING: expose the request body as a reactive Publisher without buffering.
        // Not req.toFlowable(): that forwards request(n) into fetch() on the
        // subscriber's thread (a rio writer for file storage), and HTTP/2's fetch
        // throws once the body ended — killing the writer and hanging the upload
        // until the idle timeout. RequestBodyPublisher confines all stream access
        // to the request context.
        final io.vertx.core.Context reqContext = io.vertx.core.Vertx.currentContext();
        final RequestBodyPublisher bodyStream = new RequestBodyPublisher(
            req.getDelegate(),
            reqContext != null ? reqContext : this.vertx.getDelegate().getOrCreateContext(),
            contentLength
        );
        // An answer whose head is written before the slice read the body to its
        // end (it refused the body, or failed) closes an HTTP/1.x connection.
        unread.watch(bodyStream);

        // Create Content: with known size when Content-Length is present,
        // or without size for chunked transfers. Either way the ACTUAL bytes
        // are metered against the hard cap (a chunked body carries no
        // declared size to check up front — resource-dos F17).
        final Content requestBody = new com.auto1.pantera.http.body.BoundedContent(
            contentLength >= 0
                ? new Content.From(contentLength, bodyStream)
                : new Content.From(bodyStream),
            this.maxRequestBodyBytes.getAsLong()
        );

        // No request timeout on the streaming path: body ingestion duration is
        // unbounded (depends on file size and upload speed). The connection idle
        // timeout (setIdleTimeout) handles truly stalled/dead uploads.
        // This matches the Tomcat/Jetty model used by JFrog Artifactory and Nexus:
        // no total wall-clock deadline for uploads, only idle-based protection.
        final CompletionStage<Response> response = loggedSlice.response(
            new RequestLine(req.method().name(), req.uri(), req.version().toString()),
            requestHeaders,
            requestBody
        );
        final CompletionStage<Void> continueFuture = continueResponseFut(requestHeaders, req.response());
        return response.thenCombine(continueFuture, (resp, ignored) -> resp)
            .thenCompose(
                resp -> {
                    addRequestContext(
                        EcsLogger.debug("com.auto1.pantera.vertx")
                            .message("Accepting response (streaming)")
                            .eventCategory("web")
                            .eventAction("response_accept")
                            .field("http.request.method", req.method().name())
                            .field("url.path", LogSanitizer.sanitizeUrl(req.uri()))
                            .field("http.response.status_code", resp.status().code())
                            .field("log.source", "http"),
                        ctx
                    ).log();

                    final Transaction transaction = ElasticApm.currentTransaction();
                    if (transaction != null) {
                        transaction.addLabel("http.status_code", String.valueOf(resp.status().code()));
                    }

                    return VertxSliceServer.accept(req.response(), req.path(), resp.status(), resp.headers(), resp.body(), isHead, req.version(), guardedResponse, cancelHook, ctx);
                }
            )
            .whenComplete((result, error) -> {
                if (error != null && ReportedFailure.is(error)) {
                    // Logged once where the response was terminated.
                    return;
                }
                if (error != null) {
                    addRequestContext(
                        EcsLogger.error("com.auto1.pantera.vertx")
                            .message("Request failed (streaming)")
                            .eventCategory("web")
                            .eventAction("request_serve")
                            .eventOutcome("failure")
                            .field("http.request.method", req.method().name())
                            .field("url.path", LogSanitizer.sanitizeUrl(req.uri()))
                            .error(error)
                            .field("log.source", "http"),
                        ctx
                    ).log();
                } else {
                    addRequestContext(
                        EcsLogger.debug("com.auto1.pantera.vertx")
                            .message("Request completed successfully (streaming)")
                            .eventCategory("web")
                            .eventAction("request_serve")
                            .eventOutcome("success")
                            .field("http.request.method", req.method().name())
                            .field("url.path", LogSanitizer.sanitizeUrl(req.uri()))
                            .field("log.source", "http"),
                        ctx
                    ).log();
                }
            });
    }

    /**
     * Server HTTP request with buffered body (for small uploads below buffer threshold).
     *
     * @param req HTTP request.
     * @param body Buffered request body (null if no body).
     * @param guardedResponse Thread-safe response guard.
     * @return Completion of request serving.
     */
    private CompletionStage<Void> serveWithBody(
        final HttpServerRequest req,
        final Buffer body,
        final GuardedHttpServerResponse guardedResponse
    ) {
        final Headers requestHeaders = VertxSliceServer.requestHeaders(req);
        // One trace context per request: the access slice and every record
        // this server writes for the exchange use the same trace.id.
        final SpanContext span = SpanContext.extract(requestHeaders);
        final RequestLogContext ctx = RequestLogContext.from(
            req, requestHeaders, span.traceId(), this.options.isUseProxyProtocol()
        );
        final Slice loggedSlice = new EcsLoggingSlice(
            this.served, ctx.remoteHost(), span, this.options.isUseProxyProtocol()
        );

        // Cancel hook installed by the response subscription (see accept()).
        // Fired when the client closes the connection, the response write fails,
        // or the incoming request body stream errors (upload path). This propagates
        // disconnect downstream so reactive tees (StreamThroughCache / DiskCacheStorage)
        // release file channels and temp files promptly.
        final java.util.concurrent.atomic.AtomicReference<Runnable> cancelHook =
            new java.util.concurrent.atomic.AtomicReference<>(() -> { });
        // Client closed connection mid-response — cancel upstream work.
        req.connection().closeHandler(v -> cancelHook.get().run());
        // Response write failed (TCP reset, buffer overrun) — same treatment.
        req.response().exceptionHandler(err -> cancelHook.get().run());
        // Incoming request body error (upload path) — ditto.
        req.exceptionHandler(err -> cancelHook.get().run());

        addRequestContext(
            EcsLogger.debug("com.auto1.pantera.vertx")
                .message("Serving request with body")
                .eventCategory("web")
                .eventAction("request_serve")
                .field("http.request.method", req.method().name())
                .field("url.path", LogSanitizer.sanitizeUrl(req.uri()))
                .field("log.source", "http"),
            ctx
        ).log();

        final boolean isHead = "HEAD".equals(req.method().name());

        // Body already buffered, convert to Content (single copy via Netty ByteBuf)
        final ByteBuf nettyBuf = body.getByteBuf();
        final ByteBuffer nioBuf = ByteBuffer.allocate(nettyBuf.readableBytes());
        nettyBuf.getBytes(nettyBuf.readerIndex(), nioBuf);
        nioBuf.flip();
        final Content requestBody = new Content.From(
            Flowable.just(nioBuf)
        );

        final CompletionStage<Response> response = withRequestTimeout(
            loggedSlice.response(
                new RequestLine(req.method().name(), req.uri(), req.version().toString()),
                requestHeaders,
                requestBody
            ),
            req
        );
        // 100 Continue (if expected) was already written before buffering.
        return response
            .thenCompose(
                resp -> {
                    addRequestContext(
                        EcsLogger.debug("com.auto1.pantera.vertx")
                            .message("Accepting response")
                            .eventCategory("web")
                            .eventAction("response_accept")
                            .field("http.request.method", req.method().name())
                            .field("url.path", LogSanitizer.sanitizeUrl(req.uri()))
                            .field("http.response.status_code", resp.status().code())
                            .field("log.source", "http"),
                        ctx
                    ).log();

                    // Add HTTP status to current APM transaction
                    final Transaction transaction = ElasticApm.currentTransaction();
                    if (transaction != null) {
                        transaction.addLabel("http.status_code", String.valueOf(resp.status().code()));
                    }

                    return VertxSliceServer.accept(req.response(), req.path(), resp.status(), resp.headers(), resp.body(), isHead, req.version(), guardedResponse, cancelHook, ctx);
                }
            )
            .whenComplete((result, error) -> {
                if (error != null && ReportedFailure.is(error)) {
                    // Logged once where the response was terminated.
                    return;
                }
                if (error != null) {
                    addRequestContext(
                        EcsLogger.error("com.auto1.pantera.vertx")
                            .message("Request failed")
                            .eventCategory("web")
                            .eventAction("request_serve")
                            .eventOutcome("failure")
                            .field("http.request.method", req.method().name())
                            .field("url.path", LogSanitizer.sanitizeUrl(req.uri()))
                            .error(error)
                            .field("log.source", "http"),
                        ctx
                    ).log();
                } else {
                    addRequestContext(
                        EcsLogger.debug("com.auto1.pantera.vertx")
                            .message("Request completed successfully")
                            .eventCategory("web")
                            .eventAction("request_serve")
                            .eventOutcome("success")
                            .field("http.request.method", req.method().name())
                            .field("url.path", LogSanitizer.sanitizeUrl(req.uri()))
                            .field("log.source", "http"),
                        ctx
                    ).log();
                }
            });
    }

    /**
     * Server HTTP request without body.
     *
     * @param req HTTP request.
     * @param unused Unused parameter for signature compatibility.
     * @param guardedResponse Thread-safe response guard.
     * @return Completion of request serving.
     */
    private CompletionStage<Void> serve(
        final HttpServerRequest req,
        final Buffer unused,
        final GuardedHttpServerResponse guardedResponse
    ) {
        final Headers requestHeaders = VertxSliceServer.requestHeaders(req);
        // One trace context per request: the access slice and every record
        // this server writes for the exchange use the same trace.id.
        final SpanContext span = SpanContext.extract(requestHeaders);
        final RequestLogContext ctx = RequestLogContext.from(
            req, requestHeaders, span.traceId(), this.options.isUseProxyProtocol()
        );
        final Slice loggedSlice = new EcsLoggingSlice(
            this.served, ctx.remoteHost(), span, this.options.isUseProxyProtocol()
        );

        // Cancel hook installed by the response subscription (see accept()).
        // Fired when the client closes the connection or the response write fails.
        // Propagates disconnect to the slice subscription so downstream reactive
        // tees release resources promptly.
        final java.util.concurrent.atomic.AtomicReference<Runnable> cancelHook =
            new java.util.concurrent.atomic.AtomicReference<>(() -> { });
        req.connection().closeHandler(v -> cancelHook.get().run());
        req.response().exceptionHandler(err -> cancelHook.get().run());

        addRequestContext(
            EcsLogger.debug("com.auto1.pantera.vertx")
                .message("Serving request without body")
                .eventCategory("web")
                .eventAction("request_serve")
                .field("http.request.method", req.method().name())
                .field("url.path", LogSanitizer.sanitizeUrl(req.uri()))
                .field("log.source", "http"),
            ctx
        ).log();

        final boolean isHead = "HEAD".equals(req.method().name());

        // No body for this request
        final Content requestBody = Content.EMPTY;

        final CompletionStage<Response> response = withRequestTimeout(
            loggedSlice.response(
                new RequestLine(req.method().name(), req.uri(), req.version().toString()),
                requestHeaders,
                requestBody
            ),
            req
        );
        final CompletionStage<Void> continueFuture = continueResponseFut(requestHeaders, req.response());
        return response.thenCombine(continueFuture, (resp, ignored) -> resp)
            .thenCompose(
                resp -> {
                    addRequestContext(
                        EcsLogger.debug("com.auto1.pantera.vertx")
                            .message("Accepting response")
                            .eventCategory("web")
                            .eventAction("response_accept")
                            .field("http.request.method", req.method().name())
                            .field("url.path", LogSanitizer.sanitizeUrl(req.uri()))
                            .field("http.response.status_code", resp.status().code())
                            .field("log.source", "http"),
                        ctx
                    ).log();

                    // Add HTTP status to current APM transaction
                    final Transaction transaction = ElasticApm.currentTransaction();
                    if (transaction != null) {
                        transaction.addLabel("http.status_code", String.valueOf(resp.status().code()));
                    }

                    return VertxSliceServer.accept(req.response(), req.path(), resp.status(), resp.headers(), resp.body(), isHead, req.version(), guardedResponse, cancelHook, ctx);
                }
            )
            .whenComplete((result, error) -> {
                if (error != null && ReportedFailure.is(error)) {
                    // Logged once where the response was terminated.
                    return;
                }
                if (error != null) {
                    addRequestContext(
                        EcsLogger.error("com.auto1.pantera.vertx")
                            .message("Request failed")
                            .eventCategory("web")
                            .eventAction("request_serve")
                            .eventOutcome("failure")
                            .field("http.request.method", req.method().name())
                            .field("url.path", LogSanitizer.sanitizeUrl(req.uri()))
                            .error(error)
                            .field("log.source", "http"),
                        ctx
                    ).log();
                } else {
                    addRequestContext(
                        EcsLogger.debug("com.auto1.pantera.vertx")
                            .message("Request completed successfully")
                            .eventCategory("web")
                            .eventAction("request_serve")
                            .eventOutcome("success")
                            .field("http.request.method", req.method().name())
                            .field("url.path", LogSanitizer.sanitizeUrl(req.uri()))
                            .field("log.source", "http"),
                        ctx
                    ).log();
                }
            });
    }

    private CompletionStage<Response> withRequestTimeout(
        final CompletionStage<Response> original,
        final HttpServerRequest req
    ) {
        if (this.requestTimeout.isZero()) {
            return original;
        }
        final CompletableFuture<Response> delegate = toFuture(original);
        final CompletableFuture<Response> guarded = new CompletableFuture<>();
        final long timerId = this.vertx.setTimer(
            this.requestTimeout.toMillis(),
            ignored -> {
                final RequestTimeoutException timeout = new RequestTimeoutException(this.requestTimeout);
                if (guarded.completeExceptionally(timeout)) {
                    delegate.cancel(true);
                }
            }
        );
        delegate.whenComplete((resp, error) -> {
            this.vertx.cancelTimer(timerId);
            if (error != null) {
                guarded.completeExceptionally(error);
            } else {
                guarded.complete(resp);
            }
        });
        return guarded.handle((resp, error) -> {
            if (error == null) {
                return resp;
            }
            final Throwable cause = unwrapCompletionCause(error);
            if (cause instanceof RequestTimeoutException timeout) {
                final RequestLogContext timeoutCtx = RequestLogContext.from(
                    req, VertxSliceServer.requestHeaders(req), null,
                    this.options.isUseProxyProtocol()
                );
                addRequestContext(
                    EcsLogger.warn("com.auto1.pantera.vertx")
                        .message("Upstream processing timeout exceeded (" + timeout.timeout.toMillis() + "ms)")
                        .eventCategory("web")
                        .eventAction("request_timeout")
                        .eventOutcome("failure")
                        .field("event.reason", "request_timeout")
                        .field("http.request.method", req.method().name())
                        .field("url.path", LogSanitizer.sanitizeUrl(req.uri()))
                        .field("log.source", "http"),
                    timeoutCtx
                ).log();
                return ResponseBuilder.unavailable()
                    .textBody(
                        String.format(
                            "Processing timed out after %d ms",
                            timeout.timeout.toMillis()
                        )
                    )
                    .build();
            }
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new CompletionException(cause);
        });
    }


    /**
     * The reason phrase a slice asked for with {@link ReasonPhrase}, when it
     * is safe to put in a status line: 1 to 128 printable ASCII characters
     * (space and tab allowed, no CR/LF). Anything else is ignored and the
     * standard phrase is kept.
     * @param headers Response headers
     * @return Phrase or null
     */
    private static String reasonPhrase(final Headers headers) {
        String result = null;
        for (final Header header : headers) {
            if (ReasonPhrase.NAME.equalsIgnoreCase(header.getKey())) {
                final String value = header.getValue();
                if (!value.isEmpty() && value.length() <= 128
                    && value.chars().allMatch(chr -> chr == '\t' || chr >= 0x20 && chr < 0x7f)) {
                    result = value;
                }
            }
        }
        return result;
    }

    /**
     * Whether a response is sent without compression: its type is a
     * compressed or binary one, or it has no type and its path names an
     * archive.
     *
     * @param type Content-Type of the response, null if none
     * @param path Request path
     * @return True to send it as is
     */
    static boolean incompressible(final String type, final String path) {
        final boolean res;
        if (type == null) {
            final String name = path == null ? "" : path.toLowerCase(Locale.ROOT);
            res = ARCHIVE_ENDINGS.stream().anyMatch(name::endsWith);
        } else {
            final int semi = type.indexOf(';');
            res = INCOMPRESSIBLE_TYPES.contains(
                (semi < 0 ? type : type.substring(0, semi)).trim().toLowerCase(Locale.ROOT)
            );
        }
        return res;
    }

    private static CompletionStage<Void> accept(
        HttpServerResponse response, String path, RsStatus status, Headers headers, Content body,
        boolean isHead, io.vertx.core.http.HttpVersion version,
        GuardedHttpServerResponse guardedResponse,
        java.util.concurrent.atomic.AtomicReference<Runnable> cancelHook,
        RequestLogContext ctx
    ) {
        final CompletableFuture<Void> promise = new CompletableFuture<>();

        // Check if response already terminated by another code path (e.g., timeout handler)
        if (guardedResponse.isTerminated()) {
            EcsLogger.debug("com.auto1.pantera.vertx")
                .message("Response already terminated, skipping accept")
                .eventCategory("web")
                .eventAction("response_accept")
                .field("http.response.status_code", status.code())
                .field("log.source", "http")
                .log();
            promise.complete(null);
            return promise;
        }

        if (status == RsStatus.CONTINUE) {
            response.writeContinue();
            return CompletableFuture.completedFuture(null);
        }
        response.setStatusCode(status.code());
        // A slice may ask for a custom reason phrase (HTTP/1.x only; HTTP/2
        // has none). The internal header itself is never sent.
        final String phrase = VertxSliceServer.reasonPhrase(headers);
        if (phrase != null && version != HttpVersion.HTTP_2) {
            response.setStatusMessage(phrase);
        }

        // Filter HTTP/2 forbidden headers per RFC 7540 Section 8.1.2
        // Connection-specific headers MUST NOT be included in HTTP/2 messages
        final Headers filteredHeaders = version == HttpVersion.HTTP_2
            ? filterHttp2ForbiddenHeaders(headers)
            : headers;

        filteredHeaders.stream()
            .filter(h -> !ReasonPhrase.NAME.equalsIgnoreCase(h.getKey()))
            .forEach(h -> response.putHeader(h.getKey(), h.getValue()));

        // Skip compression for already-compressed binary artifacts (jar, gz, tar, rpm, etc.)
        // Setting Content-Encoding: identity tells Vert.x not to apply gzip compression,
        // which would waste CPU for zero benefit on these content types.
        if (VertxSliceServer.incompressible(response.headers().get("Content-Type"), path)) {
            response.putHeader("Content-Encoding", "identity");
        }

        final ResponseTerminator terminator = new ResponseTerminator(
            response, promise, guardedResponse, ctx
        );

        if (body == null || (body.size().isPresent() && body.size().get() == 0L)) {
            terminator.end();
            return promise;
        }

        final Flowable<Buffer> vpb = Flowable.fromPublisher(body)
            .map(VertxSliceServer::mapBuffer);
        if (response.headers().contains("Content-Length")) {
            response.setChunked(false);
            if (isHead) {
                // CRITICAL: Must execute on Vert.x event loop thread for thread safety
                // DO NOT use observeOn() - it breaks Vert.x threading model and causes corruption
                vpb.doOnSubscribe(sub -> cancelHook.set(() -> {
                        try { sub.cancel(); } catch (Throwable ignore) { /* idempotent */ } // NOPMD EmptyCatchBlock - cancel is idempotent; any throw is benign
                    }))
                    .subscribe(
                        buffer -> { },
                        terminator::fail,
                        () -> {
                            EcsLogger.debug("com.auto1.pantera.vertx")
                                .message("HEAD response body fully written")
                                .eventCategory("web")
                                .eventAction("response_write")
                                .eventOutcome("success")
                                .field("http.response.body.bytes", true)
                                .field("log.source", "application")
                                .log();
                            terminator.end();
                        }
                    );
            } else {
                // PRODUCTION-GRADE BACKPRESSURE STREAMING
                // Uses response.toSubscriber() which provides built-in backpressure via
                // WriteStreamSubscriber - the same mechanism used for chunked responses.
                // This handles writeQueueFull()/drainHandler() automatically.
                //
                // IMPORTANT: response.toSubscriber() automatically calls response.end() when
                // the Flowable completes. We must NOT call terminator.end() ourselves, as that
                // would cause "Response has already been written" errors.
                // Instead, use endHandler to detect when Vert.x finishes writing.
                final java.util.concurrent.atomic.AtomicLong bytesWritten = new java.util.concurrent.atomic.AtomicLong(0);
                final long expectedBytes = response.headers().contains("Content-Length")
                    ? Long.parseLong(response.headers().get("Content-Length"))
                    : -1L;

                // Register end handler BEFORE subscribing - Vert.x will call this when
                // response.end() is invoked by toSubscriber()
                // Vert.x also calls it when the connection is closed (or the
                // HTTP/2 stream reset) before the response ended: that is the
                // client going away, not a failure of this server.
                final AtomicBoolean produced = new AtomicBoolean(false);
                terminator.progress(bytesWritten, expectedBytes);
                response.endHandler(ignored -> {
                    final long bytes = bytesWritten.get();
                    if (!produced.get() && response.closed()) {
                        terminator.clientGone();
                    } else if (expectedBytes > 0 && bytes != expectedBytes) {
                        terminator.fail(new java.io.IOException(
                            String.format("Incomplete transfer: expected %d bytes, wrote %d bytes",
                                expectedBytes, bytes)));
                    } else {
                        terminator.completeWithoutEnding();
                    }
                });

                // Use toSubscriber() for backpressure - it will call response.end() on completion
                vpb.doOnNext(buffer -> bytesWritten.addAndGet(buffer.length()))
                   .doOnComplete(() -> produced.set(true))
                   .doOnError(terminator::fail)
                   // Capture the Subscription so client-disconnect handlers can cancel
                   // upstream work (see serveWithStream/serveWithBody cancelHook).
                   .doOnSubscribe(sub -> cancelHook.set(() -> {
                       try { sub.cancel(); } catch (Throwable ignore) { /* idempotent */ } // NOPMD EmptyCatchBlock - cancel is idempotent; any throw is benign
                   }))
                   .subscribe(response.toSubscriber());
            }
        } else {
            response.setChunked(true);
            if (isHead) {
                terminator.end();
            } else {
                final AtomicBoolean produced = new AtomicBoolean(false);
                final java.util.concurrent.atomic.AtomicLong sent =
                    new java.util.concurrent.atomic.AtomicLong(0);
                terminator.progress(sent, -1L);
                response.endHandler(ignored -> {
                    if (!produced.get() && response.closed()) {
                        // Closed before the last chunk: the client went away.
                        terminator.clientGone();
                        return;
                    }
                    EcsLogger.debug("com.auto1.pantera.vertx")
                        .message("Completing chunked response")
                        .eventCategory("web")
                        .eventAction("response_write")
                        .eventOutcome("success")
                        .field("log.source", "application")
                        .log();
                    terminator.completeWithoutEnding();
                });
                // CRITICAL: Must execute on Vert.x event loop thread for thread safety
                // DO NOT use observeOn() - it breaks Vert.x threading model and causes corruption
                vpb.doOnSubscribe(subscription -> {
                        // Capture the Subscription so client-disconnect handlers can
                        // cancel upstream work (see serveWithStream/serveWithBody cancelHook).
                        cancelHook.set(() -> {
                            try { subscription.cancel(); } catch (Throwable ignore) { /* idempotent */ } // NOPMD EmptyCatchBlock - cancel is idempotent; any throw is benign
                        });
                        EcsLogger.debug("com.auto1.pantera.vertx")
                            .message("Subscribed to chunked response body")
                            .eventCategory("web")
                            .eventAction("response_subscribe")
                            .field("log.source", "application")
                            .log();
                    })
                    .doOnNext(buffer -> sent.addAndGet(buffer.length()))
                    .doOnComplete(() -> produced.set(true))
                    .doOnError(terminator::fail)
                    .subscribe(response.toSubscriber());
            }
        }
        return promise;
    }

    /**
     * Allowlisted headers for ES injection via dot-notation.
     * Prevents mapping explosion — only headers with operational value are indexed.
     * Each becomes http.request.headers.&lt;name&gt; (ES object with dynamic:true).
     */
    private static final Set<String> HEADER_ALLOWLIST = Set.of(
        "content-type", "accept", "user-agent", "authorization",
        "x-forwarded-for", "x-real-ip", "x-request-id",
        "cache-control", "content-length", "host"
    );

    /**
     * Attach common request metadata to ECS logs.
     * NOTE: client.ip, user.name, trace.id are in MDC (set by EcsLoggingSlice).
     * EcsLayout includes all MDC entries in JSON output automatically.
     * Do NOT add them here — that causes duplicate fields in Elastic.
     *
     * <p>Headers are injected as individual dot-notated fields
     * (e.g., {@code http.request.headers.content-type}) so ES can map each
     * as a keyword sub-field under the {@code http.request.headers} object
     * (configured as {@code "type": "object", "dynamic": true}).
     * Passing a {@code Map} as a single field value causes EcsLayout to serialize
     * it via {@code .toString()}, producing a plain string incompatible with object mapping.
     *
     * @param logger Logger builder
     * @param ctx Request context
     * @return Enriched logger
     */
    private static EcsLogger addRequestContext(final EcsLogger logger, final RequestLogContext ctx) {
        // Correlated from the request itself: the thread writing the record
        // (an event loop, a storage or upstream thread) holds no context of
        // this request, or that of another one.
        logger.traceContext(ctx.traceId(), ctx.clientIp());
        if (ctx.remotePort() >= 0) {
            logger.field("client.port", ctx.remotePort());
        }
        if (ctx.userAgent() != null && !ctx.userAgent().isEmpty()) {
            logger.field("user_agent.original", ctx.userAgent());
        }
        // Inject each allowlisted header as a separate dot-notated field
        for (Map.Entry<String, String> entry : ctx.headers().entrySet()) {
            final String headerName = entry.getKey();
            if (HEADER_ALLOWLIST.contains(headerName)) {
                logger.field("http.request.headers." + headerName, entry.getValue());
            }
        }
        return logger;
    }

    /**
     * Request metadata snapshot for logging.
     */
    private static final class RequestLogContext {

        private final String remoteHost;
        private final int remotePort;
        private final String clientIp;
        private final String userAgent;
        private final Optional<String> username;
        private final Map<String, String> headers;

        /**
         * Trace id of the request, or null when the context is built
         * outside the serve path.
         */
        private final String traceId;

        /**
         * Request method.
         */
        private final String method;

        /**
         * Request URI, credentials masked.
         */
        private final String path;

        private RequestLogContext(
            final String remoteHost,
            final int remotePort,
            final String clientIp,
            final String userAgent,
            final Optional<String> username,
            final Map<String, String> headers,
            final String... request
        ) {
            this.remoteHost = remoteHost;
            this.remotePort = remotePort;
            this.clientIp = clientIp;
            this.userAgent = userAgent;
            this.username = username;
            this.headers = headers;
            this.traceId = request[0];
            this.method = request[1];
            this.path = request[2];
        }

        static RequestLogContext from(
            final HttpServerRequest req, final Headers headers, final String trace,
            final boolean ignoreForwarded
        ) {
            final io.vertx.reactivex.core.net.SocketAddress remote = req.remoteAddress();
            final String host = remote == null ? null : remote.host();
            final int port = remote == null ? -1 : remote.port();
            final String clientIp = ClientAddress.of(headers, host, ignoreForwarded);
            // Try MDC first (set by auth middleware), then fall back to header extraction
            final String mdcUser = org.slf4j.MDC.get(com.auto1.pantera.http.log.EcsMdc.USER_NAME);
            final Optional<String> username = (mdcUser != null && !mdcUser.isEmpty())
                ? Optional.of(mdcUser)
                : EcsLogEvent.extractUsername(headers);
            final String userAgent = headers.values("user-agent").stream().findFirst().orElse(null);
            final Map<String, String> snapshot = captureHeaders(headers);
            return new RequestLogContext(
                host, port, clientIp, userAgent, username, snapshot,
                trace, req.method().name(), LogSanitizer.sanitizeUrl(req.uri())
            );
        }

        String remoteHost() {
            return this.remoteHost;
        }

        String traceId() {
            return this.traceId;
        }

        String method() {
            return this.method;
        }

        String path() {
            return this.path;
        }

        int remotePort() {
            return this.remotePort;
        }

        String clientIp() {
            return this.clientIp;
        }

        String userAgent() {
            return this.userAgent;
        }

        Optional<String> username() {
            return this.username;
        }

        Map<String, String> headers() {
            return this.headers;
        }
    }

    /**
     * Capture a sanitized snapshot of incoming headers for auditing.
     * @param headers Request headers
     * @return Map of header names to values
     */
    private static Map<String, String> captureHeaders(final Headers headers) {
        final Map<String, String> snapshot = new LinkedHashMap<>();
        for (Header header : headers) {
            final String key = header.getKey();
            if (key == null) {
                continue;
            }
            String value = header.getValue();
            if (value == null) {
                continue;
            }
            if ("authorization".equalsIgnoreCase(key) || "proxy-authorization".equalsIgnoreCase(key)) {
                value = "<redacted>";
            } else if (value.length() > 256) {
                value = value.substring(0, 256) + "...";
            }
            final String normalized = key.toLowerCase(Locale.ROOT);
            snapshot.merge(normalized, value, (existing, update) -> existing + ", " + update);
            if (snapshot.size() >= 25) {
                break;
            }
        }
        return snapshot;
    }

    private static <T> CompletableFuture<T> toFuture(final CompletionStage<T> stage) {
        if (stage instanceof CompletableFuture<T> future) {
            return future;
        }
        final CompletableFuture<T> wrapper = new CompletableFuture<>();
        stage.whenComplete((value, error) -> {
            if (error != null) {
                wrapper.completeExceptionally(error);
            } else {
                wrapper.complete(value);
            }
        });
        return wrapper;
    }

    private static Throwable unwrapCompletionCause(final Throwable throwable) {
        Throwable cause = throwable;
        while ((cause instanceof CompletionException || cause instanceof ExecutionException)
            && cause.getCause() != null) {
            cause = cause.getCause();
        }
        return cause;
    }

    /**
     * Terminates one response exactly once and writes the single record of
     * a body that did not reach the client in full: {@code ERROR} when the
     * body failed on the server side (storage or upstream), {@code WARN}
     * with {@code event.reason=client_disconnected} when the client closed
     * the connection (HTTP/1.x) or reset the stream (HTTP/2) first. Either
     * way the promise fails with a {@link ReportedFailure}, so the stages
     * above neither log the failure again nor try to answer it.
     */
    private static final class ResponseTerminator {

        /**
         * Reason token of a body the client did not wait for.
         */
        private static final String CLIENT_GONE = "client_disconnected";

        private final HttpServerResponse response;
        private final CompletableFuture<Void> promise;
        private final AtomicBoolean finished = new AtomicBoolean(false);
        private final GuardedHttpServerResponse guardedResponse;

        /**
         * The request this response answers: trace id, method, path and
         * client of the failure record, which is written on a thread that
         * holds no context of the request.
         */
        private final RequestLogContext ctx;

        /**
         * Body bytes handed to the connection so far; null until the body
         * is subscribed.
         */
        private volatile java.util.concurrent.atomic.AtomicLong written;

        /**
         * Declared {@code Content-Length}, or -1 for a chunked body.
         */
        private volatile long expected = -1L;

        ResponseTerminator(
            final HttpServerResponse response,
            final CompletableFuture<Void> promise,
            final GuardedHttpServerResponse guardedResponse,
            final RequestLogContext ctx
        ) {
            this.response = response;
            this.promise = promise;
            this.guardedResponse = guardedResponse;
            this.ctx = ctx;
        }

        /**
         * Tell the terminator where the body's progress is counted.
         * @param counter Bytes written so far
         * @param declared Declared length, -1 when unknown
         */
        void progress(final java.util.concurrent.atomic.AtomicLong counter, final long declared) {
            this.written = counter;
            this.expected = declared;
        }

        void end() {
            if (this.finished.compareAndSet(false, true)) {
                // Use guarded response to safely end - this prevents double-end race conditions
                if (this.guardedResponse.safeEnd("ResponseTerminator.end")) {
                    this.promise.complete(null);
                } else {
                    // Response already ended by another path (e.g., timeout handler)
                    this.promise.complete(null);
                }
            } else {
                EcsLogger.debug("com.auto1.pantera.vertx")
                    .message("Duplicate response completion suppressed (method: end)")
                    .eventCategory("web")
                    .eventAction("response_complete")
                    .field("log.source", "application")
                    .log();
            }
        }

        void completeWithoutEnding() {
            if (this.finished.compareAndSet(false, true)) {
                // Mark as terminated so other paths know response is done
                this.guardedResponse.markTerminated("ResponseTerminator.completeWithoutEnding");
                this.promise.complete(null);
            } else {
                EcsLogger.debug("com.auto1.pantera.vertx")
                    .message("Duplicate response completion suppressed (method: handler)")
                    .eventCategory("web")
                    .eventAction("response_complete")
                    .field("log.source", "application")
                    .log();
            }
        }

        /**
         * The client closed the connection, or reset the HTTP/2 stream,
         * before the body was complete. Nothing is left to terminate; the
         * exchange gets one {@code WARN} record.
         */
        void clientGone() {
            if (this.finished.compareAndSet(false, true)) {
                this.guardedResponse.markTerminated("ResponseTerminator.clientGone");
                this.record(
                    EcsLogger.warn("com.auto1.pantera.vertx")
                        .message(
                            "Client closed the connection before the response body was complete ("
                                + this.progressText() + ")"
                        )
                        .field("event.reason", ResponseTerminator.CLIENT_GONE)
                        .field("http.response.status_code", this.response.getStatusCode())
                ).log();
                this.promise.completeExceptionally(
                    new ReportedFailure(
                        new java.io.IOException("Client closed the connection"), true
                    )
                );
            }
        }

        void fail(final Throwable error) {
            if (this.response.closed()) {
                // The connection is gone already: whatever fails now reaches
                // nobody, and is as a rule the cancelled body itself.
                this.clientGone();
                return;
            }
            if (this.finished.compareAndSet(false, true)) {
                // Status the client actually gets: a fresh 502/500 when the
                // head is not written yet, else the already-sent status with
                // a truncated body.
                final boolean head = this.response.headWritten();
                final int answered;
                if (head) {
                    answered = this.response.getStatusCode();
                } else if (isUpstreamTransient(error)) {
                    answered = HttpURLConnection.HTTP_BAD_GATEWAY;
                } else {
                    answered = HttpURLConnection.HTTP_INTERNAL_ERROR;
                }
                final String reason = new com.auto1.pantera.http.log.FailureCause(error).reason();
                this.record(
                    EcsLogger.error("com.auto1.pantera.vertx")
                        .message("Error streaming response (cause: " + reason
                            + (head ? "; body truncated after headers, " + this.progressText() : "")
                            + ")")
                        .field("event.reason", reason)
                        .field("http.response.status_code", answered)
                        .error(error)
                ).log();
                // The response is terminated on this path too: with an error
                // status while the head is unsent, by breaking it off after.
                // The guarded response keeps a second termination out.
                if (!this.guardedResponse.isTerminated()) {
                    try {
                        // Only set error status if headers haven't been sent yet
                        if (!this.response.headWritten()) {
                            // Classify the failure for correct HTTP status:
                            //  - Upstream transient errors (RST_STREAM mid-body,
                            //    raw EOF, IOException class) → 502 Bad Gateway
                            //    with a Retry-After hint so clients (Go,
                            //    Maven, Docker) retry idempotently.
                            //  - Everything else → 500 Internal Server Error.
                            final boolean upstreamTransient = isUpstreamTransient(error);
                            final int status = upstreamTransient
                                ? HttpURLConnection.HTTP_BAD_GATEWAY
                                : HttpURLConnection.HTTP_INTERNAL_ERROR;
                            // Bodies carry no exception detail — the throwable is
                            // already on the ERROR record logged above, and an
                            // exception message can hold internal paths.
                            final String errorMsg;
                            if (upstreamTransient) {
                                errorMsg = BAD_GATEWAY_BODY;
                                this.response.putHeader("Retry-After", "2");
                            } else {
                                errorMsg = INTERNAL_ERROR_BODY;
                            }
                            this.guardedResponse.safeSendError(
                                "ResponseTerminator.fail",
                                status,
                                errorMsg
                            );
                        } else {
                            // The head is with the client already, so the
                            // status cannot say that the body is incomplete.
                            // Break off the exchange instead: ending it
                            // normally leaves an HTTP/1.1 client waiting for
                            // the rest of the declared Content-Length until
                            // the idle timeout, and completes a chunked body
                            // that is in fact truncated.
                            this.guardedResponse.safeAbort("ResponseTerminator.fail");
                        }
                    } catch (Exception e) {
                        EcsLogger.warn("com.auto1.pantera.vertx")
                            .message("Failed to end error response")
                            .eventCategory("web")
                            .eventAction("response_end")
                            .eventOutcome("failure")
                            .traceContext(this.ctx.traceId(), this.ctx.clientIp())
                            .field("url.path", this.ctx.path())
                            .error(e)
                            .field("log.source", "application")
                            .log();
                    }
                }
                this.promise.completeExceptionally(new ReportedFailure(error, false));
            } else {
                EcsLogger.debug("com.auto1.pantera.vertx")
                    .message("Late failure after response completion")
                    .eventCategory("web")
                    .eventAction("response_fail")
                    .error(error)
                    .field("log.source", "application")
                    .log();
            }
        }

        /**
         * Fields every record of an unfinished body carries: which request
         * it was (trace id, method, path, client) and how far the body got.
         * @param logger Record under construction
         * @return The record
         */
        private EcsLogger record(final EcsLogger logger) {
            logger.eventCategory("web")
                .eventAction("response_stream")
                .eventOutcome("failure")
                .field("http.request.method", this.ctx.method())
                .field("url.path", this.ctx.path())
                .field("log.source", "application");
            final java.util.concurrent.atomic.AtomicLong counter = this.written;
            if (counter != null) {
                logger.field("http.response.body.bytes", counter.get());
            }
            return addRequestContext(logger, this.ctx);
        }

        /**
         * Progress of the body for the message of the record.
         * @return Text such as {@code wrote 4718592 of 6902150 bytes}
         */
        private String progressText() {
            final java.util.concurrent.atomic.AtomicLong counter = this.written;
            final long bytes = counter == null ? 0L : counter.get();
            final String text;
            if (this.expected >= 0L) {
                text = String.format("wrote %d of %d bytes", bytes, this.expected);
            } else {
                text = String.format("wrote %d bytes of a chunked body", bytes);
            }
            return text;
        }
    }

    /**
     * Failure of a response that {@link ResponseTerminator} has already
     * logged and terminated. The stages above only finish their bookkeeping.
     */
    private static final class ReportedFailure extends RuntimeException {

        private static final long serialVersionUID = 1L;

        /**
         * True when the client went away, false when the body failed here.
         */
        private final boolean gone;

        ReportedFailure(final Throwable cause, final boolean gone) {
            super(cause.getMessage(), cause);
            this.gone = gone;
        }

        /**
         * Is the failure, or one of its causes, an already reported one?
         * @param error Failure
         * @return True if nothing is left to log
         */
        static boolean is(final Throwable error) {
            return ReportedFailure.find(error) != null;
        }

        /**
         * Did the request end because its client went away?
         * @param error Failure
         * @return True for a client disconnect
         */
        static boolean clientGone(final Throwable error) {
            final ReportedFailure found = ReportedFailure.find(error);
            return found != null && found.gone;
        }

        private static ReportedFailure find(final Throwable error) {
            Throwable cursor = error;
            int hops = 0;
            ReportedFailure found = null;
            while (cursor != null && hops < 8 && found == null) {
                if (cursor instanceof ReportedFailure reported) {
                    found = reported;
                }
                cursor = cursor.getCause();
                hops += 1;
            }
            return found;
        }
    }

    private static final class RequestTimeoutException extends RuntimeException {
        private final Duration timeout;

        RequestTimeoutException(final Duration timeout) {
            super(String.format("Timed out after %d ms", timeout.toMillis()));
            this.timeout = timeout;
        }
    }

    /**
     * Classify a failure as an upstream-transient error that should
     * map to a 502 Bad Gateway (rather than a 500 Internal Server
     * Error). Any {@link java.io.IOException} on a body-streaming path
     * (upstream connection closed / timed-out while we were relaying
     * bytes) is treated as transient — matched on the exception chain
     * up to 8 levels deep.
     *
     * <p>Causes are unwrapped because Reactive Streams + CompletableFuture
     * commonly wrap failures in
     * {@link java.util.concurrent.CompletionException}.
     *
     * <p>The aim: clients (Go's {@code cmd/go}, Maven, Docker daemon)
     * see 502 and apply their built-in idempotent retry, instead of
     * 500 which they treat as fatal.
     *
     * @param error Failure throwable (may have nested causes).
     * @return {@code true} iff the failure is upstream-transient.
     */
    private static boolean isUpstreamTransient(final Throwable error) {
        Throwable cursor = error;
        int hops = 0;
        while (cursor != null && hops < 8) {
            if (cursor instanceof java.io.IOException) {
                return true;
            }
            cursor = cursor.getCause();
            hops += 1;
        }
        return false;
    }

    /**
     * Check if request expects 100-continue.
     *
     * @param headers Request headers
     * @return True if expects 100-continue
     */
    private static boolean expects100Continue(Headers headers) {
        for (Header h : headers.find("expect")) {
            if ("100-continue".equalsIgnoreCase(h.getValue())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Filter out HTTP/2 forbidden headers per RFC 7540 Section 8.1.2.
     * Connection-specific headers MUST NOT be included in HTTP/2 messages.
     *
     * @param headers Original headers
     * @return Filtered headers safe for HTTP/2
     */
    private static Headers filterHttp2ForbiddenHeaders(final Headers headers) {
        final List<Header> filtered = new ArrayList<>();
        for (final Header header : headers) {
            final String name = header.getKey().toLowerCase(Locale.US);
            if (!HTTP2_FORBIDDEN_HEADERS.contains(name)) {
                filtered.add(header);
            } else {
                EcsLogger.debug("com.auto1.pantera.vertx")
                    .message("Filtering HTTP/2 forbidden header: " + header.getKey())
                    .eventCategory("web")
                    .eventAction("header_filter")
                    .field("http.version", "2.0")
                    .field("log.source", "application")
                    .log();
            }
        }
        return new Headers(filtered);
    }

    /**
     * Send continue response if expected.
     *
     * @param headers Request headers
     * @param response Response to write to
     * @return CompletableFuture
     */
    private static CompletableFuture<Void> continueResponseFut(Headers headers, HttpServerResponse response) {
        if (expects100Continue(headers)) {
            // For 100-continue, just write the continue response directly
            // No need for the full guarded accept flow
            response.writeContinue();
        }
        return CompletableFuture.completedFuture(null);
    }

    /**
     * Map {@link ByteBuffer} to {@link Buffer} using zero-copy wrapping.
     *
     * <p>Uses Netty's {@link Unpooled#wrappedBuffer(ByteBuffer)} to create a Vert.x Buffer
     * that shares the ByteBuffer's memory directly, eliminating the double memory copy
     * (ByteBuffer to byte[] to Netty ByteBuf) that previously occurred on every response chunk.
     * For a 100MB artifact download, this avoids 200MB of unnecessary heap allocations.</p>
     *
     * @param buffer Java byte buffer
     * @return Vertx buffer wrapping the same memory (zero-copy)
     */
    private static Buffer mapBuffer(final ByteBuffer buffer) {
        return Buffer.buffer(Unpooled.wrappedBuffer(buffer));
    }
}
