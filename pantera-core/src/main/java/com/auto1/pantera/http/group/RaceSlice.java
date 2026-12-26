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
package com.auto1.pantera.http.group;

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.LocalRefusal;
import com.auto1.pantera.http.PartialUpstreamFailure;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.RsStatus;
import com.auto1.pantera.http.log.EcsLogger;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.function.Function;

/**
 * Races multiple slices in parallel and returns the first 200 response.
 *
 * <p>Targets that share one cache (the remotes of one proxy repository) can
 * pass a presence check: when the resource is already cached, only the first
 * target serves it, so the hit is read and audited once.</p>
 *
 * <p>This is a low-level utility for "first response wins" patterns —
 * NOT a group repository resolver. For group/virtual repository resolution
 * with index lookup, member flattening, and negative caching, see
 * {@link com.auto1.pantera.group.GroupResolver} in pantera-main.
 *
 * <p><b>Trace context contract.</b> Trace context (trace.id / span.id /
 * span.parent.id) is inherited from the {@code EcsLoggingSlice} MDC scope
 * set at request entry. Per-leg completion callbacks may execute on the
 * executor that completed the upstream future; late-arriving losers in
 * particular can drop MDC. Any async hop introduced in this slice MUST
 * use {@code ContextualExecutor.contextualize(...)} (or an equivalent
 * MDC capture-and-restore) so leg logs stay correlated to the originating
 * request.
 */
public final class RaceSlice implements Slice {

    /**
     * Target slices.
     */
    private final List<Slice> targets;

    /**
     * Shared-cache presence check, see {@link #leader}.
     */
    private final Function<RequestLine, CompletableFuture<Boolean>> cached;

    /**
     * New race slice.
     * @param targets Slices to race
     */
    public RaceSlice(final Slice... targets) {
        this(Arrays.asList(targets));
    }

    /**
     * New race slice.
     * @param targets Slices to race
     */
    public RaceSlice(final List<Slice> targets) {
        this(targets, line -> CompletableFuture.completedFuture(false));
    }

    /**
     * New race slice over targets that share one cache.
     * @param targets Slices to race
     * @param cached Whether the requested resource is already in the shared
     *  cache; when it is, only the first target is asked (see {@link #leader})
     */
    public RaceSlice(
        final List<Slice> targets,
        final Function<RequestLine, CompletableFuture<Boolean>> cached
    ) {
        this.targets = Collections.unmodifiableList(targets);
        this.cached = cached;
    }

    @Override
    public CompletableFuture<Response> response(
        RequestLine line, Headers headers, Content body
    ) {
        // Parallel race strategy:
        // try all repositories simultaneously and return the first successful
        // response (non-404). This reduces latency when the artifact is only
        // available in later repositories.

        if (this.targets.isEmpty()) {
            // Drain the request body to prevent a Vert.x request leak; nothing
            // reads it, so it is never buffered.
            return body.discard().thenApply(ignored ->
                ResponseBuilder.notFound().build()
            );
        }

        // Consume the original request body once and create fresh
        // {@link Content} instances for each member. This is required for
        // POST requests (such as npm audit), where the body must be forwarded
        // to all members. For GET/HEAD requests the body is typically empty,
        // so the additional buffering is negligible. The buffer grows with the
        // bytes received: the declared Content-Length is not passed on, because
        // the npm audit POST reaches a proxy before any credential is checked.
        return new Content.From(body).asBytesFuture().thenCompose(requestBytes -> {
            if (this.targets.size() < 2) {
                return this.race(this.targets, line, headers, requestBytes);
            }
            return this.cached.apply(line)
                .exceptionally(err -> false)
                .thenCompose(hit -> hit
                    ? this.leader(line, headers, requestBytes)
                    : this.race(this.targets, line, headers, requestBytes)
                );
        });
    }

    /**
     * Cache-hit path: every target shares one cache, so the first target
     * alone serves the hit. Racing the rest would make each of them read and
     * audit the same cached file. Anything but a 2xx/3xx falls back to the
     * full race, so a hit never loses the other remotes as fallbacks.
     */
    private CompletableFuture<Response> leader(
        final RequestLine line, final Headers headers, final byte[] requestBytes
    ) {
        return this.targets.get(0)
            .response(line, headers, RaceSlice.memberBody(requestBytes))
            .thenCompose(res -> {
                final int code = res.status().code();
                if (code >= 200 && code < 400) {
                    return CompletableFuture.completedFuture(res);
                }
                return res.body().discard().thenCompose(
                    ignored -> this.race(this.targets, line, headers, requestBytes)
                );
            });
    }

    private static Content memberBody(final byte[] requestBytes) {
        return requestBytes.length == 0 ? Content.EMPTY : new Content.From(requestBytes);
    }

    /**
     * Race {@code targets} in parallel: the first 2xx/3xx wins, otherwise the
     * priority rules of {@link #completeBasedOnPriority} pick the answer.
     */
    private CompletableFuture<Response> race(
        final List<Slice> targets, final RequestLine line, final Headers headers,
        final byte[] requestBytes
    ) {
        // Create a result future
        final CompletableFuture<Response> result = new CompletableFuture<>();

        // Track how many remotes have completed (any outcome).
        final java.util.concurrent.atomic.AtomicInteger failedCount =
            new java.util.concurrent.atomic.AtomicInteger(0);

        // Track whether ANY remote returned a 5xx or threw — informs the
        // 502-vs-404 decision when no 2xx and no 403 was observed.
        final java.util.concurrent.atomic.AtomicBoolean anyServerError =
            new java.util.concurrent.atomic.AtomicBoolean(false);

        // Whether ANY remote answered about the file without failing (a 404,
        // another 4xx). With it, a 5xx of another remote is a failure of
        // that remote only: the 502 is marked so a group does not count it
        // against the whole repository (PartialUpstreamFailure).
        final java.util.concurrent.atomic.AtomicBoolean anyAnswered =
            new java.util.concurrent.atomic.AtomicBoolean(false);

        // First 403 captured (status, headers, drained bytes) so we can
        // forward it verbatim if the priority rules pick "forbidden" as
        // the final answer. Saved drained-form to avoid leaking the
        // underlying HTTP body — every per-target handler drains its
        // body, only the SAVED 403 is reconstituted at completion.
        final java.util.concurrent.atomic.AtomicReference<DrainedResponse> firstForbidden =
            new java.util.concurrent.atomic.AtomicReference<>();

        // First 404 captured the same way (WS8 Bug B5). completeBasedOnPriority's
        // "all targets failed, nothing forbidden, nothing 5xx" fallback used to
        // manufacture a bare bodyless 404 unconditionally, discarding a target's
        // own honest 404 body (e.g. CachedNpmProxySlice's "version not found: X"
        // JSON) that had already been drained into bytes just below. A single
        // npm-proxy remote is still raced through this class (RaceSlice wraps
        // even a one-element target list), so this loss reproduced on a live
        // server for both npm_proxy and npm_group even though the honest body
        // was correctly built one layer down.
        final java.util.concurrent.atomic.AtomicReference<DrainedResponse> firstNotFound =
            new java.util.concurrent.atomic.AtomicReference<>();

        // First 405 captured the same way, plus a count: when EVERY target
        // rejects the method (a PUT / DELETE to a read-only proxy), the
        // 405 is relayed instead of being collapsed into a bare 404 that
        // sends a mis-configured publisher hunting for a path problem.
        final java.util.concurrent.atomic.AtomicReference<DrainedResponse> firstNotAllowed =
            new java.util.concurrent.atomic.AtomicReference<>();
        final java.util.concurrent.atomic.AtomicInteger notAllowedCount =
            new java.util.concurrent.atomic.AtomicInteger(0);

        // First circuit-open fast-fail (a 5xx carrying the
        // X-Pantera-Circuit-Open marker) captured with its headers, so
        // the marker and Retry-After reach the group resolver when no
        // remote answered and none genuinely failed. Collapsing it into
        // a bare 502 made a group convict this repository on the
        // breaker's own output (CLAUDE.md breaker invariants).
        final java.util.concurrent.atomic.AtomicReference<DrainedResponse> firstCircuitOpen =
            new java.util.concurrent.atomic.AtomicReference<>();

        // Start all repository requests in parallel
        for (int i = 0; i < targets.size(); i++) {
            final int index = i;
            final Slice target = targets.get(i);

            // Create a fresh Content instance for each member from buffered bytes
            final Content memberBody = RaceSlice.memberBody(requestBytes);

            EcsLogger.debug("com.auto1.pantera.http")
                .message("Sending request to target (index: " + index + ")")
                .eventCategory("web")
                .eventAction("pending")
                .eventOutcome("unknown")
                .field("url.path", line.uri().getPath())
                .field("log.source", "application")
                .log();
            target.response(line, headers, memberBody)
            .thenCompose(res -> {
                // If result already completed (someone else won), consume and discard
                if (result.isDone()) {
                    EcsLogger.debug("com.auto1.pantera.http")
                        .message("Repository response arrived after race completed (index: " + index + ")")
                        .eventCategory("web")
                        .eventAction("group_race")
                        .eventOutcome("success")
                        .field("event.reason", "late_response")
                        .field("log.source", "application")
                        .log();
                    // Drain without materialising: on a cache hit the loser's
                    // body is the whole cached artifact (hundreds of MB).
                    return res.body().discard().thenApply(ignored -> null);
                }

                final int code = res.status().code();

                // Priority rule 1: 2xx / 3xx wins immediately. Don't drain
                // the body — it will be served to the client. Drain any
                // saved 403 since it lost.
                if (code >= 200 && code < 400) {
                    EcsLogger.debug("com.auto1.pantera.http")
                        .message("Repository found artifact (index: " + index + ")")
                        .eventCategory("web")
                        .eventAction("group_race")
                        .eventOutcome("success")
                        .field("http.response.status_code", code)
                        .field("log.source", "http")
                        .log();
                    result.complete(res);
                    final DrainedResponse savedForbidden = firstForbidden.getAndSet(null);
                    if (savedForbidden == null) {
                        return CompletableFuture.completedFuture(null);
                    }
                    // No body to drain — DrainedResponse already has bytes,
                    // and the underlying HTTP body was drained at capture
                    // time. Nothing further to release.
                    return CompletableFuture.completedFuture(null);
                }

                // Failure paths: drain body, classify, race-continue.
                final boolean isForbidden = code == RsStatus.FORBIDDEN.code();
                final boolean is5xx = code >= 500;
                // Circuit open, or the remote's bulkhead had no permit:
                // either way the remote was not asked.
                final boolean circuitOpen = new LocalRefusal(res).present();
                if (is5xx && !circuitOpen) {
                    anyServerError.set(true);
                } else if (!is5xx) {
                    anyAnswered.set(true);
                }
                EcsLogger.debug("com.auto1.pantera.http")
                    .message("Repository returned " + code
                        + " (index: " + index + "); race continues")
                    .eventCategory("web")
                    .eventAction("group_race")
                    .eventOutcome("failure")
                    .field("event.reason",
                        code == RsStatus.NOT_FOUND.code() ? "artifact_not_found"
                            : isForbidden ? "forbidden"
                            : is5xx ? "upstream_error"
                            : "client_error")
                    .field("http.response.status_code", code)
                    .field("log.source", "http")
                    .log();
                return res.body().asBytesFuture().thenApply(bytes -> {
                    if (isForbidden) {
                        // CAS — only the FIRST 403 wins; later 403s' bytes
                        // are dropped after the drain above (already done).
                        firstForbidden.compareAndSet(
                            null,
                            new DrainedResponse(res.status(), res.headers(), bytes)
                        );
                    } else if (code == RsStatus.NOT_FOUND.code()) {
                        // CAS — only the FIRST 404's body is kept (WS8 Bug B5).
                        firstNotFound.compareAndSet(
                            null,
                            new DrainedResponse(res.status(), res.headers(), bytes)
                        );
                    } else if (circuitOpen) {
                        firstCircuitOpen.compareAndSet(
                            null,
                            new DrainedResponse(res.status(), res.headers(), bytes)
                        );
                    } else if (code == RsStatus.METHOD_NOT_ALLOWED.code()) {
                        notAllowedCount.incrementAndGet();
                        firstNotAllowed.compareAndSet(
                            null,
                            new DrainedResponse(res.status(), res.headers(), bytes)
                        );
                    }
                    if (failedCount.incrementAndGet() == targets.size()) {
                        completeBasedOnPriority(
                            result, firstForbidden, firstNotFound, anyServerError, anyAnswered,
                            notAllowedCount.get() == targets.size()
                                ? firstNotAllowed.get() : null,
                            firstCircuitOpen.get()
                        );
                    }
                    return null;
                });
            })
            .exceptionally(err -> {
                if (result.isDone()) {
                    return null;
                }
                final String reason =
                    new com.auto1.pantera.http.log.FailureCause(err).reason();
                // The 502 this remote leads to is explained on the access
                // record by how the call to it failed.
                com.auto1.pantera.http.log.RequestReasons.instance().note(headers, reason);
                EcsLogger.warn("com.auto1.pantera.http")
                    .message("Failed to get response from repository (index: " + index
                        + ", cause: " + reason + ")")
                    .eventCategory("web")
                    .eventAction("group_race")
                    .eventOutcome("failure")
                    .field("event.reason", reason)
                    .field("url.path", line.uri().getPath())
                    .requestContext(headers)
                    .error(err)
                    .field("log.source", "application")
                    .log();
                // Treat exceptions the same as 5xx — race-continue + remember.
                anyServerError.set(true);
                if (failedCount.incrementAndGet() == targets.size()) {
                    completeBasedOnPriority(
                        result, firstForbidden, firstNotFound, anyServerError, anyAnswered, null,
                        firstCircuitOpen.get()
                    );
                }
                return null;
            });
        }

        return result;

    }

    /**
     * Final-decision logic when all targets have responded with non-success.
     * Priority order, applied in sequence:
     * <ol>
     *   <li>If any target returned 403 — forward the FIRST 403 captured (its
     *       drained body, headers, status). 403 says "exists but blocked";
     *       outranks 404 (definitively absent) and 5xx (transient).</li>
     *   <li>If any target returned an unmarked 5xx (or threw) — return
     *       502, since at least one upstream's true state is unknown. When
     *       another target answered (a 404, another 4xx) the 502 carries
     *       {@link PartialUpstreamFailure#HEADER}: only some remotes failed,
     *       so a group does not convict the repository on it.</li>
     *   <li>If a target refused the request locally (see
     *       {@link LocalRefusal}: its outbound circuit breaker fast-failed,
     *       or its bulkhead had no permit) — relay that response with its
     *       marker and {@code Retry-After}: the remote was not asked, so
     *       this is neither a failure to convict on nor a proof of
     *       absence.</li>
     *   <li>If EVERY target answered 405 — forward the first 405: the
     *       method is not supported (e.g. an upload to a read-only proxy),
     *       which a 404 would misreport as a missing path.</li>
     *   <li>Otherwise (all 404 / similar definitive misses) — return 404,
     *       forwarding the FIRST target's own 404 body/headers when one was
     *       captured (WS8 Bug B5) instead of a bare empty body.</li>
     * </ol>
     */
    private static void completeBasedOnPriority(
        final CompletableFuture<Response> result,
        final java.util.concurrent.atomic.AtomicReference<DrainedResponse> firstForbidden,
        final java.util.concurrent.atomic.AtomicReference<DrainedResponse> firstNotFound,
        final java.util.concurrent.atomic.AtomicBoolean anyServerError,
        final java.util.concurrent.atomic.AtomicBoolean anyAnswered,
        final DrainedResponse allNotAllowed,
        final DrainedResponse circuitOpen
    ) {
        final DrainedResponse forbidden = firstForbidden.get();
        if (forbidden != null) {
            result.complete(new Response(
                forbidden.status, forbidden.headers, new Content.From(forbidden.bytes)
            ));
            return;
        }
        if (anyServerError.get()) {
            final ResponseBuilder failed = ResponseBuilder.badGateway();
            if (anyAnswered.get()) {
                result.complete(
                    failed.header(PartialUpstreamFailure.HEADER, "true")
                        .textBody("An upstream remote failed")
                        .build()
                );
            } else {
                result.complete(failed.textBody("All upstream remotes failed").build());
            }
            return;
        }
        if (circuitOpen != null) {
            result.complete(new Response(
                circuitOpen.status, circuitOpen.headers, new Content.From(circuitOpen.bytes)
            ));
            return;
        }
        if (allNotAllowed != null) {
            result.complete(new Response(
                allNotAllowed.status, allNotAllowed.headers, new Content.From(allNotAllowed.bytes)
            ));
            return;
        }
        final DrainedResponse notFound = firstNotFound.get();
        if (notFound != null) {
            result.complete(new Response(
                notFound.status, notFound.headers, new Content.From(notFound.bytes)
            ));
            return;
        }
        result.complete(ResponseBuilder.notFound().build());
    }

    /**
     * Captured 403, 404 or 405 response — status, headers, and fully-drained body
     * bytes. Held in an AtomicReference so the FIRST occurrence of either
     * status wins via CAS; later ones are dropped after their bodies are
     * drained at the per-target handler. If the priority rule selects
     * "forbidden" or "not found" as the final answer, we reconstitute a
     * Response from these fields instead of manufacturing a bare one.
     */
    private static final class DrainedResponse {
        final RsStatus status;
        final Headers headers;
        final byte[] bytes;

        DrainedResponse(final RsStatus status, final Headers headers, final byte[] bytes) {
            this.status = status;
            this.headers = headers;
            this.bytes = bytes; // NOPMD ArrayIsStoredDirectly - private inner record-like holder; bytes are an already-drained immutable HTTP body
        }
    }
}
