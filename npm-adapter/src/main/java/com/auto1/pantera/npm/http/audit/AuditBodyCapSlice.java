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
package com.auto1.pantera.npm.http.audit;

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.RequestBodyTooLargeException;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.body.BoundedContent;
import com.auto1.pantera.http.log.EcsLogger;
import com.auto1.pantera.http.log.RequestReasons;
import com.auto1.pantera.http.misc.ConfigDefaults;
import com.auto1.pantera.http.rq.RequestLine;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.LongSupplier;
import javax.json.Json;
import javax.json.JsonObject;

/**
 * Caps the request body of an {@code npm audit} on an npm proxy or group.
 *
 * <p>The audit body is a list of packages and versions that the repository forwards:
 * a proxy reads it whole and posts it to each remote, a group reads it whole and
 * posts it to each member. It is held in memory on every hop, so it is bounded before
 * anything reads it. A body declared (through {@code Content-Length}) above the cap is
 * refused without being read; any other body is metered by {@link BoundedContent} and
 * cancelled the moment it passes the cap. Both answer {@code 413} with a JSON
 * {@code error} body, and the access record carries the reason
 * {@value #REASON}. The cap is read on every request.</p>
 *
 * <p>The cap is {@value #DEFAULT_MAX_BODY_BYTES} bytes (16 MiB) unless
 * {@value #ENV} sets another, and never above the repository's
 * {@code content-length-max} or the server's request-size limit (see
 * {@link #cap(long, Optional, LongSupplier)}).</p>
 *
 * @since 2.2.21
 */
public final class AuditBodyCapSlice implements Slice {

    /**
     * Environment variable that sets the cap, in bytes.
     */
    public static final String ENV = "PANTERA_NPM_AUDIT_MAX_BODY_BYTES";

    /**
     * Default cap: 16 MiB, room for the dependency tree of a large project.
     */
    public static final long DEFAULT_MAX_BODY_BYTES = 16L * 1024 * 1024;

    /**
     * Smallest cap {@value #ENV} may set: 1 MiB, the smallest request-size limit.
     */
    public static final long MIN_BODY_BYTES = 1024L * 1024;

    /**
     * Reason of the access record of a refused audit.
     */
    static final String REASON = "audit_body_too_large";

    /**
     * Logger name.
     */
    private static final String LOGGER = "com.auto1.pantera.npm";

    /**
     * Wrapped audit slice.
     */
    private final Slice origin;

    /**
     * Cap in force, read on every request.
     */
    private final LongSupplier limit;

    /**
     * Repository name, for the log.
     */
    private final String repo;

    /**
     * Ctor.
     * @param origin Audit slice: the proxy, or the group's audit
     * @param limit Cap in force, in bytes, read on every request
     * @param repo Repository name, for the log
     */
    public AuditBodyCapSlice(final Slice origin, final LongSupplier limit, final String repo) {
        this.origin = origin;
        this.limit = limit;
        this.repo = repo;
    }

    @Override
    public CompletableFuture<Response> response(
        final RequestLine line,
        final Headers headers,
        final Content body
    ) {
        final long cap = this.limit.getAsLong();
        final Optional<Long> declared = body.size();
        final CompletableFuture<Response> result;
        if (declared.map(size -> size > cap).orElse(false)) {
            // Declared too large: refuse without subscribing to the body.
            result = CompletableFuture.completedFuture(
                this.tooLarge(line, headers, cap, declared.get())
            );
        } else {
            result = this.origin.response(line, headers, new BoundedContent(body, cap)).handle(
                (response, error) -> {
                    if (error == null) {
                        return response;
                    }
                    final Optional<RequestBodyTooLargeException> over =
                        AuditBodyCapSlice.overflow(error);
                    if (over.isPresent()) {
                        return this.tooLarge(
                            line, headers, over.get().limit(), over.get().observed()
                        );
                    }
                    if (error instanceof CompletionException completion) {
                        throw completion;
                    }
                    throw new CompletionException(error);
                }
            );
        }
        return result;
    }

    /**
     * The cap in force for a repository: the configured cap, never above the
     * repository's {@code content-length-max} or the server's request-size limit,
     * which is read on every call.
     * @param configured Configured cap, see {@link #configured()}
     * @param repository The repository's {@code content-length-max}, if it has one
     * @param server The server's request-size limit
     * @return Cap in force
     */
    public static LongSupplier cap(
        final long configured, final Optional<Long> repository, final LongSupplier server
    ) {
        final long own = Math.min(configured, repository.orElse(Long.MAX_VALUE));
        return () -> Math.min(own, server.getAsLong());
    }

    /**
     * The cap {@value #ENV} sets (or the system property
     * {@code pantera.npm.audit.max.body.bytes}), else {@value #DEFAULT_MAX_BODY_BYTES}.
     * @return Cap, in bytes
     */
    public static long configured() {
        return AuditBodyCapSlice.configured(ConfigDefaults.get(AuditBodyCapSlice.ENV, ""));
    }

    /**
     * The cap a configured value sets: a whole number of bytes, at least
     * {@value #MIN_BODY_BYTES}. Any other value is ignored with a {@code WARN}, and
     * the default applies.
     * @param value Configured value, empty when none is set
     * @return Cap, in bytes
     */
    static long configured(final String value) {
        long cap = AuditBodyCapSlice.DEFAULT_MAX_BODY_BYTES;
        if (!value.isBlank()) {
            try {
                final long parsed = Long.parseLong(value.trim());
                if (parsed >= AuditBodyCapSlice.MIN_BODY_BYTES) {
                    cap = parsed;
                } else {
                    AuditBodyCapSlice.ignored(value);
                }
            } catch (final NumberFormatException ex) {
                AuditBodyCapSlice.ignored(value);
            }
        }
        return cap;
    }

    /**
     * The body-limit failure in the cause chain of an error, if there is one.
     * @param error Error
     * @return The failure
     */
    private static Optional<RequestBodyTooLargeException> overflow(final Throwable error) {
        Throwable cause = error;
        while (cause != null && !(cause instanceof RequestBodyTooLargeException)) {
            cause = cause.getCause();
        }
        return Optional.ofNullable((RequestBodyTooLargeException) cause);
    }

    /**
     * Log a configured value that is ignored.
     * @param value Configured value
     */
    private static void ignored(final String value) {
        EcsLogger.warn(AuditBodyCapSlice.LOGGER)
            .message(
                String.format(
                    "Ignoring %s='%s': it must be a whole number of bytes, at least %d;"
                        + " the npm audit body cap is %d bytes",
                    AuditBodyCapSlice.ENV, value, AuditBodyCapSlice.MIN_BODY_BYTES,
                    AuditBodyCapSlice.DEFAULT_MAX_BODY_BYTES
                )
            )
            .eventCategory("configuration")
            .eventAction("npm_audit_cap_load")
            .eventOutcome("failure")
            .field("event.reason", "invalid_value")
            .field("log.source", "application")
            .log();
    }

    /**
     * The 413 answer for a body over the cap.
     * @param line Request line
     * @param headers Request headers
     * @param cap Cap that was passed, in bytes
     * @param bytes Bytes declared, or read when the cap tripped
     * @return Response
     */
    private Response tooLarge(
        final RequestLine line, final Headers headers, final long cap, final long bytes
    ) {
        RequestReasons.instance().note(headers, AuditBodyCapSlice.REASON);
        EcsLogger.warn(AuditBodyCapSlice.LOGGER)
            .message(
                String.format(
                    "npm audit refused: its body passes %d bytes, the lowest of %s,"
                        + " the repository's content-length-max and the request-size limit",
                    cap, AuditBodyCapSlice.ENV
                )
            )
            .eventCategory("web")
            .eventAction("npm_audit")
            .eventOutcome("failure")
            .field("event.reason", AuditBodyCapSlice.REASON)
            .field("repository.name", this.repo)
            .field("url.path", line.uri().getPath())
            .field("http.request.body.bytes", bytes)
            .field("http.response.status_code", 413)
            .field("log.source", "application")
            .log();
        return ResponseBuilder.payloadTooLarge()
            .jsonBody(AuditBodyCapSlice.tooLargeBody())
            .build();
    }

    /**
     * Body of the 413 answer to an audit body over the cap, which a group also
     * answers when every proxy member found the body too large.
     * @return JSON body
     */
    static JsonObject tooLargeBody() {
        return Json.createObjectBuilder()
            .add("error", "audit request body is too large")
            .build();
    }
}
