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
package com.auto1.pantera.http.slice;

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.auth.VerifiedPrincipal;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.RsStatus;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.auth.AuthzSlice;
import com.auto1.pantera.http.cache.BaseCachedProxySlice;
import com.auto1.pantera.http.context.RequestContext;
import com.auto1.pantera.http.headers.ClientBaseUrl;
import com.auto1.pantera.http.headers.Header;
import com.auto1.pantera.http.log.EcsMdc;
import com.auto1.pantera.http.log.AnswerReason;
import com.auto1.pantera.http.log.AnsweringRepository;
import com.auto1.pantera.http.log.ClientAddress;
import com.auto1.pantera.http.log.EcsLogEvent;
import com.auto1.pantera.http.log.FailureCause;
import com.auto1.pantera.http.log.RequestReasons;
import com.auto1.pantera.http.log.RequestTrace;
import com.auto1.pantera.http.log.StatusReason;
import com.auto1.pantera.http.log.LogSanitizer;
import com.auto1.pantera.http.observability.StructuredLogger;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.trace.SpanContext;
import com.auto1.pantera.security.AnonymousAccessSlice;
import org.apache.logging.log4j.ThreadContext;
import org.slf4j.MDC;

import java.util.ArrayList;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;

/**
 * ECS-compliant HTTP access logging slice.
 *
 * <p>Replaces the old LoggingSlice with proper ECS field mapping and trace context.
 * Automatically logs all HTTP requests with:
 * <ul>
 *   <li>Proper ECS fields (client.ip, url.*, http.*, user_agent.*, etc.)</li>
 *   <li>Trace context (trace.id from MDC)</li>
 *   <li>Request/response timing</li>
 *   <li>Automatic log level selection (ERROR for 5xx, WARN for 4xx, DEBUG for success)</li>
 * </ul>
 *
 * <p>This slice is the client-facing entry point: it drops every internal
 * header a client sends ({@link #INTERNAL_ROUTING_HEADER}, {@code pantera_login},
 * {@link #CTX_TRACE_ID_HEADER}, {@link #CTX_CLIENT_IP_HEADER},
 * {@link AnonymousAccessSlice#GRANT}, {@link #NO_REDIRECTS_HEADER}) and stamps the
 * server-derived request context. GroupResolver dispatches to members
 * in-process, below this slice, so every request that reaches it is a client
 * request and gets an access-log record.
 *
 * <p>This slice should be used at the top level of the slice chain to ensure
 * all HTTP requests are logged consistently.
 *
 * @since 1.18.24
 */
public final class EcsLoggingSlice implements Slice {

    /**
     * Request header set by GroupResolver when dispatching to a member slice
     * in-process. It is never accepted from a client: this slice drops it at
     * request entry. The header is group-internal and does NOT propagate to
     * upstream remotes (proxy slice implementations forward
     * {@code Headers.EMPTY} upstream).
     */
    public static final String INTERNAL_ROUTING_HEADER = "X-Pantera-Internal";

    /**
     * Request header that makes the HTTP client hand a redirect back instead
     * of following it (the http-client's {@code ClientSlices.NO_REDIRECTS}).
     * Only a proxy that checks every hop sets it on its own upstream call.
     */
    public static final String NO_REDIRECTS_HEADER = "X-Pantera-No-Redirects";

    /**
     * Internal header carrying the request's {@code trace.id} forward
     * across async slice boundaries. MDC is per-thread and is dropped on
     * every Vert.x / RxJava worker-thread hop in the slice pipeline;
     * passing the value through the {@link Headers} object (which is an
     * explicit method argument on every Slice call) is the only carrier
     * that survives those hops without an MDC-propagating executor on
     * every downstream slice. Consumed by downstream slices via
     * {@link com.auto1.pantera.http.log.RequestContextHeaders#bindToMdc(Headers)}
     * to restore MDC on the consuming thread right before constructing
     * {@code ProxyArtifactEvent} / {@code ArtifactEvent} or emitting an
     * audit-log record. Read-only — downstream code MUST NOT overwrite.
     */
    public static final String CTX_TRACE_ID_HEADER = "X-Pantera-Ctx-Trace-Id";

    /**
     * Internal header carrying the request's {@code client.ip} forward
     * across async slice boundaries. Same propagation contract as
     * {@link #CTX_TRACE_ID_HEADER}; see that field for the rationale.
     */
    public static final String CTX_CLIENT_IP_HEADER = "X-Pantera-Ctx-Client-Ip";

    /**
     * Lowest status whose access record carries {@code event.reason}.
     */
    private static final int ERRORS = 400;

    /**
     * Internal RESPONSE header on which the authz slices report the verified
     * principal ({@link VerifiedPrincipal}). The access log records it as
     * {@code user.name}; it is stripped before the response leaves Pantera.
     */
    public static final String AUTHENTICATED_USER_HEADER = VerifiedPrincipal.HEADER;

    /**
     * Origin slice.
     */
    private final Slice origin;

    /**
     * Remote address (client IP).
     */
    private final String remoteAddress;

    /**
     * Whether forwarding headers are ignored (peer-only listener).
     */
    private final boolean ignoreForwarded;

    /**
     * Repository name (nullable, for MDC propagation to audit logger).
     */
    private final String repoName;

    /**
     * Repository type (nullable, for MDC propagation to audit logger).
     */
    private final String repoType;

    /**
     * Trace context the server derived for the request, or null.
     */
    private final SpanContext known;

    /**
     * Ctor.
     * @param origin Origin slice
     */
    public EcsLoggingSlice(final Slice origin) {
        this(origin, null, null, null, null, false);
    }

    /**
     * Ctor with remote address.
     * @param origin Origin slice
     * @param remoteAddress Remote client address
     */
    public EcsLoggingSlice(final Slice origin, final String remoteAddress) {
        this(origin, remoteAddress, null, null, null, false);
    }

    /**
     * Ctor with full context for audit logging.
     * @param origin Origin slice
     * @param remoteAddress Remote client address
     * @param repoName Repository name (nullable)
     * @param repoType Repository type (nullable)
     */
    public EcsLoggingSlice(final Slice origin, final String remoteAddress,
        final String repoName, final String repoType) {
        this(origin, remoteAddress, repoName, repoType, null, false);
    }

    /**
     * Ctor for a server that already derived the trace context of the
     * request: the access record, the context headers and the server's own
     * records of the exchange then share one {@code trace.id}.
     * @param origin Origin slice
     * @param remoteAddress Remote client address
     * @param span Trace context of the request
     */
    public EcsLoggingSlice(final Slice origin, final String remoteAddress,
        final SpanContext span) {
        this(origin, remoteAddress, null, null, span, false);
    }

    /**
     * Ctor for a listener where forwarding headers may never decide the client
     * address: a proxy-protocol listener, or one with no trusted proxy such
     * as HTTP/3.
     * @param origin Origin slice
     * @param remoteAddress Remote client address
     * @param span Trace context of the request
     * @param ignoreForwarded Whether forwarding headers are ignored: the client address is then
     *  the peer, or null without one
     */
    public EcsLoggingSlice(final Slice origin, final String remoteAddress,
        final SpanContext span, final boolean ignoreForwarded) {
        this(origin, remoteAddress, null, null, span, ignoreForwarded);
    }

    /**
     * Primary ctor.
     * @param origin Origin slice
     * @param remoteAddress Remote client address
     * @param repoName Repository name (nullable)
     * @param repoType Repository type (nullable)
     * @param span Trace context of the request, or null to derive it from
     *  the request headers
     * @param ignoreForwarded Whether forwarding headers are ignored: the client address is then
     *  the peer, or null without one
     * @checkstyle ParameterNumberCheck (5 lines)
     */
    private EcsLoggingSlice(final Slice origin, final String remoteAddress,
        final String repoName, final String repoType, final SpanContext span,
        final boolean ignoreForwarded) {
        this.ignoreForwarded = ignoreForwarded;
        this.origin = origin;
        this.remoteAddress = remoteAddress;
        this.repoName = repoName;
        this.repoType = repoType;
        this.known = span;
    }

    @Override
    public CompletableFuture<Response> response(
        final RequestLine line,
        final Headers headers,
        final Content body
    ) {
        // The request's context is on this thread only while the slice chain
        // runs on it. An event loop serves many connections: left behind, the
        // trace.id of this request would mark every later record the thread
        // writes for somebody else, so the thread gets its own context back.
        final Map<String, String> prior = ThreadContext.getImmutableContext();
        try {
            return this.serve(line, headers, body);
        } finally {
            ThreadContext.clearMap();
            if (!prior.isEmpty()) {
                ThreadContext.putAll(prior);
            }
        }
    }

    /**
     * Serve the request with its context bound to the current thread.
     * @param line Request line
     * @param headers Request headers
     * @param body Request body
     * @return Response
     */
    private CompletableFuture<Response> serve(
        final RequestLine line,
        final Headers headers,
        final Content body
    ) {
        final long startTime = System.currentTimeMillis();

        // TRACE CONTEXT: Set MDC values at request start for propagation to all downstream logging
        // This enables auth, cooldown, and other services to log with request context
        final String clientIp = ClientAddress.of(headers, this.remoteAddress, this.ignoreForwarded);
        // user.name is NOT taken from the raw Authorization header: that is
        // an unverified claim (B55 — a failed Basic login was logged under
        // the claimed name, every Bearer client as "anonymous"). The authz
        // layer reports the verified principal on the response instead.

        // Extract or generate trace context from request headers (B3 / W3C / fallback)
        final SpanContext span = this.known == null ? SpanContext.extract(headers) : this.known;

        // Set MDC context for this request thread (constants from EcsMdc — no key drift)
        MDC.put(EcsMdc.TRACE_ID, span.traceId());
        MDC.put(EcsMdc.SPAN_ID, span.spanId());
        if (span.parentSpanId() != null) {
            MDC.put(EcsMdc.PARENT_SPAN_ID, span.parentSpanId());
        }
        // transaction.id — APM root-span correlation. If MDC already has one
        // (e.g. an upstream auth middleware seeded it from the APM agent),
        // preserve it; otherwise mint a fresh hex id so the access-log line
        // and every downstream log line share the same value.
        if (MDC.get(EcsMdc.TRANSACTION_ID) == null) {
            MDC.put(
                EcsMdc.TRANSACTION_ID,
                UUID.randomUUID().toString().replace("-", "").substring(0, 16)
            );
        }
        if (clientIp != null && !clientIp.isEmpty() && !"unknown".equals(clientIp)) {
            MDC.put(EcsMdc.CLIENT_IP, clientIp);
        }
        if (this.repoName != null) {
            MDC.put(EcsMdc.REPO_NAME, this.repoName);
        }
        if (this.repoType != null) {
            MDC.put(EcsMdc.REPO_TYPE, this.repoType);
        }

        // This slice is the client-facing entry point (built only by
        // VertxSliceServer); GroupResolver dispatches to members in-process
        // and never passes through it. Every internal header a client sends
        // is therefore forged and dropped (names compared ignoring case):
        // - X-Pantera-Internal would skip the access log and, together with
        //   X-Pantera-Cache-Only, force cache-only mode on proxy slices;
        // - pantera_login names the authenticated principal (audit user.name,
        //   artifact owner) and only the authorization slices may set it;
        // - the X-Pantera-Ctx-* headers feed client.ip / trace.id of audit
        //   records, so only the server-derived values below may carry them;
        // - the reason slot names where the cause of a non-2xx answer is
        //   noted, and only ReasonSlice may set it;
        // - X-Pantera-Anonymous lets a request without credentials be served
        //   as anonymous, and only AnonymousAccessSlice may set it;
        // - X-Pantera-No-Redirects tells the HTTP client not to follow a
        //   redirect; only a proxy that checks every hop sets it on its own
        //   upstream call;
        // - X-Pantera-Ctx-Transport says the request came over HTTP/3, which
        //   turns client-facing URLs to https and stops forwarded headers;
        //   only the HTTP/3 listener sets it, after this slice.
        // The context headers thread trace.id + client.ip forward so slices
        // and async package-processors that build ArtifactEvents can read
        // them WITHOUT relying on per-thread MDC, which is dropped on every
        // Vert.x worker hop. Skipped when clientIp / span.traceId is unset.
        final Headers downstreamHeaders = EcsLoggingSlice.without(
            headers, INTERNAL_ROUTING_HEADER, AuthzSlice.LOGIN_HDR,
            CTX_TRACE_ID_HEADER, CTX_CLIENT_IP_HEADER,
            BaseCachedProxySlice.CACHE_ONLY_HEADER,
            RequestReasons.SLOT_HEADER, AnswerReason.HEADER, RequestTrace.HEADER,
            AnsweringRepository.NAME_HEADER, AnsweringRepository.TYPE_HEADER,
            AnonymousAccessSlice.GRANT, NO_REDIRECTS_HEADER, ClientBaseUrl.TRANSPORT
        );
        if (span.traceId() != null && !span.traceId().isEmpty()) {
            downstreamHeaders.add(new Header(CTX_TRACE_ID_HEADER, span.traceId()));
        }
        if (clientIp != null && !clientIp.isEmpty() && !"unknown".equals(clientIp)) {
            downstreamHeaders.add(new Header(CTX_CLIENT_IP_HEADER, clientIp));
        }
        return this.origin.response(line, downstreamHeaders, body)
            .thenApply(stamped -> {
                final long duration = System.currentTimeMillis() - startTime;
                final VerifiedPrincipal principal = new VerifiedPrincipal(stamped);
                final String userName = principal.user().orElse(null);
                // The repository put the reason of a non-2xx answer on it
                // (see ReasonSlice); it goes to the access record and not
                // to the client.
                final AnswerReason answer = new AnswerReason(principal.stripped());
                // ... and its own name and type (see AnsweringRepository):
                // this slice sits above the routing and does not know which
                // repository the request was for.
                final AnsweringRepository repo = new AnsweringRepository(answer.stripped());
                final Response response = repo.stripped();
                final int status = response.status().code();
                final String reason = status < EcsLoggingSlice.ERRORS
                    ? null
                    : answer.token().orElseGet(() -> new StatusReason(status).token());

                // WI-03 §4.1: emit the access log via the Tier-1 builder.
                // The legacy EcsLogEvent emission that used to run alongside
                // here was removed to avoid doubling the access-log volume
                // in Kibana.  Rich user_agent.* sub-field parsing (name,
                // version, os.name, os.version) and url.query emission
                // migrate to StructuredLogger.access in a follow-up WI;
                // the core contract (trace.id, client.ip, user.name,
                // url.original, url.path, http.response.status_code,
                // event.duration, user_agent.original) is covered by
                // RequestContext; http.request.method is passed explicitly
                // from the RequestLine below (the record carries no method).
                final RequestContext rctx = buildRequestContext(
                    span, clientIp, userName, line,
                    EcsLoggingSlice.userAgent(headers),
                    repo.name().orElse(this.repoName),
                    repo.type().orElse(this.repoType)
                );
                StructuredLogger.access().forRequest(rctx)
                    .status(status)
                    .method(line.method().value())
                    .duration(duration)
                    .reason(reason)
                    .log();

                // Add traceparent response header for downstream correlation
                final Headers responseHeaders = response.headers().copy()
                    .add(new Header("traceparent",
                        String.format("00-%s-%s-01", span.traceId(), span.spanId())));
                return new Response(response.status(), responseHeaders, response.body());
            })
            .exceptionally(error -> {
                final long duration = System.currentTimeMillis() - startTime;
                // This continuation may run on whichever pooled thread failed
                // the chain: re-bind this request's correlation so the record
                // (the only one of this 500) carries its trace.id. The MDC is
                // cleared again by whenComplete below.
                MDC.put(EcsMdc.TRACE_ID, span.traceId());
                if (clientIp != null && !clientIp.isEmpty() && !"unknown".equals(clientIp)) {
                    MDC.put(EcsMdc.CLIENT_IP, clientIp);
                }

                // Log error with ECS fields
                // NOTE: client.ip, user.name, trace.id are in MDC — not added here
                // httpStatus is mandatory: without it the record carries no
                // http.response.status_code, so a failed request is invisible to
                // every 5xx query and dashboard built on the access log, and
                // EcsLogEvent emits it below ERROR. A throwable escaping the
                // slice chain is answered 500 by VertxSliceServer (timeouts are
                // handled above this slice and never reach here).
                new EcsLogEvent()
                    .httpMethod(line.method().value())
                    .httpVersion(line.version())
                    .httpStatus(RsStatus.INTERNAL_ERROR)
                    .urlPath(line.uri().getPath())
                    .userAgent(headers)
                    .duration(duration)
                    .outcome("failure")
                    .reason(new FailureCause(error).reason())
                    .error(error)
                    .message("Request processing failed")
                    .log();

                // Re-throw the error
                throw new RuntimeException(error);
            })
            .whenComplete((response, error) -> {
                // Clean up MDC after request completes (use constants — no key drift)
                MDC.remove(EcsMdc.TRACE_ID);
                MDC.remove(EcsMdc.SPAN_ID);
                MDC.remove(EcsMdc.PARENT_SPAN_ID);
                MDC.remove(EcsMdc.CLIENT_IP);
                MDC.remove(EcsMdc.USER_NAME);
                MDC.remove(EcsMdc.REPO_NAME);
                MDC.remove(EcsMdc.REPO_TYPE);
                MDC.remove(EcsMdc.TRANSACTION_ID);
            });
    }

    /**
     * Build a {@link RequestContext} for the WI-03 {@link StructuredLogger}
     * access tier. The slice still maintains MDC directly (for legacy call
     * sites that read {@link MDC}); this method just assembles the same fields
     * into the immutable envelope the Tier-1 builder expects.
     */
    private RequestContext buildRequestContext(
        final SpanContext span,
        final String clientIp,
        final String userName,
        final RequestLine line,
        final String... request
    ) {
        // transaction.id is sourced from MDC (set above at request entry). If MDC
        // somehow lost it on this thread (e.g. an executor hop that didn't
        // contextualize), fall back to a fresh hex id rather than emit null —
        // null transaction.id breaks the access-log Kibana filter.
        final String transactionId;
        final String mdcTxId = MDC.get(EcsMdc.TRANSACTION_ID);
        if (mdcTxId == null) {
            transactionId =
                UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        } else {
            transactionId = mdcTxId;
        }
        return new RequestContext(
            span.traceId(),
            transactionId,
            span.spanId(),
            /* httpRequestId */ null,
            userName == null ? "anonymous" : userName,
            clientIp,
            /* userAgent */ request[0],
            /* repository.name */ request[1],
            /* repository.type */ request[2],
            RequestContext.ArtifactRef.EMPTY,
            // A /t/<token>/ path segment is a credential (conda channel
            // tokens, anaconda upload tickets): never log it.
            LogSanitizer.sanitizeUrl(line.uri().toString()),
            LogSanitizer.sanitizeUrl(line.uri().getPath()),
            com.auto1.pantera.http.context.Deadline.in(java.time.Duration.ofSeconds(30))
        );
    }

    /**
     * The client's {@code User-Agent}, for {@code user_agent.original}.
     *
     * @param headers Request headers
     * @return Header value with credentials masked, or null when absent
     */
    private static String userAgent(final Headers headers) {
        return headers.values("User-Agent").stream()
            .filter(val -> !val.isBlank())
            .findFirst()
            .map(LogSanitizer::sanitizeText)
            .orElse(null);
    }

    /**
     * Copy of the headers without the given names (compared ignoring case).
     *
     * @param headers Request headers
     * @param names Header names to drop
     * @return Mutable copy without those headers
     */
    private static Headers without(final Headers headers, final String... names) {
        return new Headers(
            headers.stream()
                .filter(hdr -> java.util.Arrays.stream(names).noneMatch(hdr.getKey()::equalsIgnoreCase))
                .collect(Collectors.toCollection(ArrayList::new))
        );
    }
}
