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
package com.auto1.pantera.npm.proxy.http;

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.asto.Key;
import com.auto1.pantera.asto.Storage;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.RsStatus;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.cache.FetchSignal;
import com.auto1.pantera.http.cache.NegativeCache;
import com.auto1.pantera.http.cache.NegativeCacheRegistry;
import com.auto1.pantera.http.context.ContextualExecutor;
import com.auto1.pantera.http.log.EcsLogger;
import com.auto1.pantera.http.log.RequestTrace;
import com.auto1.pantera.http.log.ServerErrorLog;
import com.auto1.pantera.http.resilience.SingleFlight;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqMethod;
import com.auto1.pantera.http.slice.KeyFromPath;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ForkJoinPool;

/**
 * NPM proxy slice with negative caching and signal-based request deduplication.
 * Wraps NpmProxySlice to add caching layer that prevents repeated
 * 404 requests and deduplicates concurrent requests.
 *
 * <p>Uses the unified {@link SingleFlight} coalescer (WI-05): concurrent
 * requests for the same package wait for the first request to complete, then
 * fetch from NpmProxy's storage cache. This eliminates memory buffering while
 * maintaining full deduplication. The retained {@link FetchSignal} enum is
 * the same signal contract as the legacy path — only the coalescer
 * implementation changed.</p>
 *
 * <p>G7 (T-P05, analysis/plan/v2/IMPLEMENTATION.md): npm tarball cache
 * writes already stream-through via {@code RxNpmProxyStorage.saveStreamThrough}
 * (Phase 12) — the upstream body is tee'd to both the client publisher and
 * an in-memory buffer that lands in storage on completion. Migration to
 * {@code ProxyCacheWriter.streamThroughAndCommit} would replace the
 * NpmProxy / NpmProxyStorage abstraction (RxJava {@code Maybe} semantics)
 * with no TTFB win because the existing path already emits bytes to the
 * client as the upstream delivers them. The Phase 12 buffer is in-memory
 * (typical tarball 10 KB–1 MB; 50 MB worst case) versus the
 * ProxyCacheWriter NIO temp-file pattern — a future heap-pressure
 * optimisation, not a correctness fix. NPM tarballs are therefore
 * <em>already correct</em> for the universal-tee gap (G7); the
 * adapter-level structural change is deferred.</p>
 *
 * @since 1.0
 */
public final class CachedNpmProxySlice implements Slice {

    /**
     * Header naming the upstream HTTP status that produced a laundered
     * (non-authoritative) 404 -- see {@link #handleSignal}. Never present on
     * a genuine upstream 404, which needs no annotation.
     */
    private static final String UPSTREAM_STATUS_HEADER = "X-Pantera-Upstream-Status";


    /**
     * Origin slice (NpmProxySlice).
     */
    private final Slice origin;

    /**
     * Negative cache for 404 responses.
     */
    private final NegativeCache negativeCache;

    /**
     * Repository name.
     */
    private final String repoName;

    /**
     * Upstream URL.
     */
    private final String upstreamUrl;

    /**
     * Repository type.
     */
    private final String repoType;

    /**
     * Per-key request coalescer. Concurrent requests for the same cache key
     * share one upstream fetch, each receiving the same {@link UpstreamOutcome}
     * terminal state. Wired in WI-05.
     */
    private final SingleFlight<Key, UpstreamOutcome> deduplicator;

    /**
     * Request coalescing for {@code HEAD}, kept apart from {@link #deduplicator}
     * so a {@code GET} never joins a {@code HEAD}'s fetch. A {@code HEAD} that
     * 404s on a route served only on {@code GET} would otherwise hand its 404
     * to a {@code GET} arriving while the entry is still in flight or, since
     * a finished entry is evicted asynchronously, just after it finished.
     */
    private final SingleFlight<Key, UpstreamOutcome> headDeduplicator;

    /**
     * Ctor with default settings.
     *
     * @param origin Origin slice
     * @param storage Storage for metadata cache (optional)
     */
    public CachedNpmProxySlice(
        final Slice origin,
        final Optional<Storage> storage
    ) {
        this(origin, storage, "default", "unknown", "npm");
    }

    /**
     * Ctor with full parameters.
     *
     * @param origin Origin slice
     * @param storage Storage for metadata cache (optional)
     * @param repoName Repository name for cache key isolation
     * @param upstreamUrl Upstream URL for metrics
     * @param repoType Repository type
     */
    public CachedNpmProxySlice(
        final Slice origin,
        final Optional<Storage> storage, //NOPMD UnusedFormalParameter - kept for source compatibility; the metadata-cache short-circuit was removed (body-less response bug) but callers still pass storage handle.
        final String repoName,
        final String upstreamUrl,
        final String repoType
    ) {
        this.origin = origin;
        this.repoName = repoName;
        this.upstreamUrl = upstreamUrl;
        this.repoType = repoType;
        this.negativeCache = NegativeCacheRegistry.instance().sharedCache();
        // 5-minute zombie TTL (PANTERA_DEDUP_MAX_AGE_MS = 300 000 ms).
        // 10K max entries bounds memory.
        this.deduplicator = new SingleFlight<>(
            Duration.ofMinutes(5),
            10_000,
            ContextualExecutor.contextualize(ForkJoinPool.commonPool())
        );
        this.headDeduplicator = new SingleFlight<>(
            Duration.ofMinutes(5),
            10_000,
            ContextualExecutor.contextualize(ForkJoinPool.commonPool())
        );
    }

    @Override
    public CompletableFuture<Response> response(
        final RequestLine line,
        final Headers headers,
        final Content body
    ) {
        final String path = line.uri().getPath();
        // Skip caching for special npm endpoints
        if (isSpecialEndpoint(path)) {
            return this.origin.response(line, headers, body);
        }
        final Key key = new KeyFromPath(path);
        // Check negative cache first (404s)
        if (this.negativeCache.isKnown404(this.negKey(path))) {
            com.auto1.pantera.http.log.RequestReasons.instance().note(
                headers, com.auto1.pantera.http.log.RequestReasons.NEGATIVE_CACHE
            );
            return CompletableFuture.completedFuture(
                CachedNpmProxySlice.notFoundBuilder(path).build()
            );
        }
        // Tarball / package.json reads always traverse dedup → origin; the
        // origin slice serves from NpmProxy's storage cache on a hit. The
        // metadata store only tracks response headers (not bodies), so a
        // hit there cannot produce a complete 200 — short-circuiting on it
        // would return Content-Length pointing at bytes we don't have.
        return this.fetchWithDedup(line, headers, body, key);
    }

    /**
     * Checks if path is a special endpoint that shouldn't be cached.
     * @param path Request path
     * @return True if path is a special endpoint
     */
    private static boolean isSpecialEndpoint(final String path) {
        // The whole registry API namespace: "/-/whoami", "/-/user/...",
        // "/-/v1/search", "/-/npm/v1/security/...", "/-/npm/v1/keys",
        // "/-/npm/v1/attestations/...". None of it is a package or a
        // tarball, so none of it is negative-cached or coalesced as one.
        return path.startsWith("/-/")
            || path.contains("/auth");
    }

    /**
     * Fetches from origin with signal-based request coalescing.
     * Uses shared {@link SingleFlight}: the leader (the request whose loader
     * actually runs) fetches from origin once and serves THAT response
     * directly. Concurrent followers wait for the signal, then re-fetch from
     * origin, which serves from NpmProxy's now-warm storage cache.
     *
     * <p>The leader must NOT re-fetch: origin traversal is where per-request
     * side effects live (the {@code artifact_resolution}/{@code
     * artifact_access} audit records, phase metrics), so a probe-then-refetch
     * leader emitted every audit record twice for a single client request —
     * same trace.id, milliseconds apart. It also discarded the probe
     * response's body unconsumed. One client request = one origin traversal.</p>
     */
    private CompletableFuture<Response> fetchWithDedup(
        final RequestLine line,
        final Headers headers,
        final Content body,
        final Key key
    ) {
        // Set only by THIS caller's loader. The loader runs for exactly one
        // caller per concurrent burst (the leader); followers join the
        // in-flight signal and their reference stays null.
        final java.util.concurrent.atomic.AtomicReference<Response> leaderResponse =
            new java.util.concurrent.atomic.AtomicReference<>();
        final SingleFlight<Key, UpstreamOutcome> flight;
        if (line.method() == RqMethod.HEAD) {
            flight = this.headDeduplicator;
        } else {
            flight = this.deduplicator;
        }
        final CompletableFuture<UpstreamOutcome> fetched;
        if (RequestTrace.instance().traced(headers)) {
            // A Troubleshoot replay stores nothing, so it fetches on its
            // own: a client that joined its flight would be sent, on
            // SUCCESS, to a cache the replay did not fill.
            fetched = this.doFetch(line, headers, body, key, leaderResponse);
        } else {
            fetched = flight.load(
                key,
                () -> this.doFetch(line, headers, body, key, leaderResponse)
            );
        }
        return fetched.thenCompose(outcome -> {
            final Response captured = leaderResponse.get();
            if (captured != null) {
                if (outcome.signal() == FetchSignal.SUCCESS) {
                    // Leader: serve the response we already have — origin was
                    // traversed exactly once for this request.
                    return CompletableFuture.completedFuture(captured);
                }
                // Leader on a non-success signal: handleSignal builds the
                // synthetic 404/503 (the raw upstream status must not become
                // the response status — RaceSlice's fallback contract depends
                // on the 404 mapping; handleSignal still names it in the
                // X-Pantera-Upstream-Status header for non-authoritative
                // misses). Drain the captured body so the publisher is not
                // leaked.
                captured.body().asBytesFuture().whenComplete((b, e) -> { });
            }
            return this.handleSignal(outcome, line, headers);
        });
    }

    /**
     * Perform the actual fetch from origin, returning an UpstreamOutcome and
     * capturing the raw response for the leader's direct serve.
     */
    private CompletableFuture<UpstreamOutcome> doFetch(
        final RequestLine line,
        final Headers headers,
        final Content body,
        final Key key,
        final java.util.concurrent.atomic.AtomicReference<Response> capture
    ) {
        final long startTime = System.currentTimeMillis();
        return this.origin.response(line, headers, body)
            .thenApply(response -> {
                capture.set(response);
                final long duration = System.currentTimeMillis() - startTime;
                if (CachedNpmProxySlice.isCooldownVerdict(response)) {
                    // Pantera's own cooldown 403, not an upstream answer: it is
                    // authoritative, so serve it as-is (the body names
                    // blocked_until, Retry-After says when to retry). Laundering
                    // it into the non-authoritative 404 below hid the reason
                    // from clients. RaceSlice keeps racing other remotes on a
                    // 403 and returns it only when none answers 2xx; a group
                    // walk treats it as authoritative, like every other
                    // adapter's cooldown 403. Never negative-cached, so an
                    // unblock is visible on the next request. Followers
                    // re-fetch origin, which re-evaluates the cooldown.
                    return new UpstreamOutcome(FetchSignal.SUCCESS, response.status().code());
                }
                if (response.status().code() == 404
                    && !response.headers().values(NegativeCache.SKIP_HEADER).isEmpty()) {
                    // A 404 the origin says must not be remembered: a tarball
                    // whose version the stored packument does not list (yet).
                    // Not negative-cached, and answered with the marker so a
                    // fronting group does not cache it either.
                    this.recordProxyMetric("not_found", duration);
                    return new UpstreamOutcome(FetchSignal.NOT_FOUND_UNVERIFIED, 404);
                }
                if (response.status().code() == 404) {
                    // WS8 Bug B2: a probe request must not be able to
                    // poison a real one. A HEAD reaching this point 404'd
                    // either on a genuine absence check (fine either way)
                    // or -- for any route this repository does not (yet)
                    // serve on HEAD -- on the generic FALLBACK stub, which
                    // is a routing gap, not an authoritative "does not
                    // exist" signal. Only a GET-driven 404 is trusted to
                    // negative-cache; HEAD may still read a cache a prior
                    // GET populated (line ~152 above).
                    if (line.method() != RqMethod.HEAD) {
                        this.negativeCache.cacheNotFound(this.negKey(key.string()));
                        com.auto1.pantera.http.log.RequestReasons.instance().note(
                            headers, com.auto1.pantera.http.log.RequestReasons.upstream(404)
                        );
                    }
                    this.recordProxyMetric("not_found", duration);
                    return new UpstreamOutcome(FetchSignal.NOT_FOUND, response.status().code());
                }
                if (response.status().success()
                    || response.status().code() == 304) {
                    this.recordProxyMetric("success", duration);
                    return new UpstreamOutcome(FetchSignal.SUCCESS, response.status().code());
                }
                if (response.status().code() >= 500) {
                    this.recordProxyMetric("error", duration);
                    this.recordUpstreamErrorMetric(
                        new RuntimeException("HTTP " + response.status().code())
                    );
                    return new UpstreamOutcome(FetchSignal.ERROR, response.status().code());
                }
                // Non-404 upstream 4xx (403 rate-limit / unauthorized, 410 Gone for
                // unpublished, 451, 409, etc.) means "this remote doesn't
                // serve this artifact" — semantically equivalent to NOT_FOUND
                // from the RaceSlice's perspective. Mapping to ERROR (→ 503)
                // would short-circuit the race because RaceSlice's contract
                // is "404 → try next remote; anything else → this remote
                // wins". Surface as NOT_FOUND so a multi-remote npm proxy
                // (e.g. npmjs + a private mirror) can fall back when one
                // remote rate-limits. The "client_error" metric still fires
                // for observability.
                //
                // Fix 2: this 404 is NOT an authoritative absence — the
                // artifact may exist and the upstream merely throttled us. Use
                // the UNVERIFIED signal so handleSignal marks the response and a
                // fronting group does NOT negative-cache it (which would produce
                // a long-lived false 404). NOT_FOUND (genuine upstream 404, line
                // above) stays cacheable. The raw status is logged here (and
                // named on the response by handleSignal) so a legally blocked
                // package (451) is distinguishable from a typo in dashboards.
                this.recordProxyMetric("client_error", duration);
                EcsLogger.info("com.auto1.pantera.npm")
                    .message("Upstream returned a non-authoritative miss")
                    .eventCategory("web")
                    .eventAction("proxy_upstream_miss")
                    .eventOutcome("failure")
                    .field("http.response.status_code", response.status().code())
                    .field("repository.name", this.repoName)
                    .field("package.name", key.string())
                    .field("log.source", "application")
                    .log();
                return new UpstreamOutcome(FetchSignal.NOT_FOUND_UNVERIFIED, response.status().code());
            })
            .exceptionally(error -> {
                final long duration = System.currentTimeMillis() - startTime;
                this.recordProxyMetric("exception", duration);
                this.recordUpstreamErrorMetric(error);
                final String reason =
                    new com.auto1.pantera.http.log.FailureCause(error).reason();
                EcsLogger.warn("com.auto1.pantera.npm")
                    .message("NPM proxy: upstream request failed (cause: " + reason + ")")
                    .eventCategory("web")
                    .eventAction("proxy_request")
                    .eventOutcome("failure")
                    .field("event.reason", reason)
                    .field("repository.name", this.repoName)
                    .field("package.name", key.string())
                    .field("url.path", line.uri().getPath())
                    .requestContext(headers)
                    .error(error)
                    .field("log.source", "application")
                    .log();
                return new UpstreamOutcome(FetchSignal.ERROR);
            });
    }

    /**
     * Handle result for a request based on the dedup outcome.
     */
    private CompletableFuture<Response> handleSignal(
        final UpstreamOutcome outcome,
        final RequestLine line,
        final Headers headers
    ) {
        switch (outcome.signal()) {
            case SUCCESS:
                // Data is now in NpmProxy's storage cache — re-fetch from origin
                // which will serve from cache (no upstream request)
                return this.origin.response(line, headers, Content.EMPTY);
            case NOT_FOUND:
                // WS8 Bug B5: the origin (VersionManifestResolver /
                // DownloadPackageSlice) already built an honest body naming
                // the package and the unresolved reference for a
                // single-version-shaped path -- reconstruct the same shape
                // here instead of the bare empty 404 the old code returned,
                // so proxy/group match local mode's SingleVersionSlice#notFound.
                // A genuine 404 needs no upstream-status annotation.
                return CompletableFuture.completedFuture(
                    CachedNpmProxySlice.notFoundBuilder(line.uri().getPath()).build()
                );
            case NOT_FOUND_UNVERIFIED:
                // 404 to the client (RaceSlice fall-through contract), but flag
                // it so a fronting group does not negative-cache a non-
                // authoritative absence (Fix 2), and name the upstream status
                // that produced it -- a 451/403/429 reads very differently
                // from a mistyped package name -- without changing the
                // response status itself.
                return CompletableFuture.completedFuture(
                    CachedNpmProxySlice.withUpstreamStatus(
                        CachedNpmProxySlice.notFoundBuilder(line.uri().getPath())
                            .header(NegativeCache.SKIP_HEADER, "true"),
                        outcome.status()
                    ).build()
                );
            case ERROR:
            default:
                // One record per 503 answered: the upstream status, or
                // upstream_request_failed when the fetch threw. The throwable
                // itself is logged once, by the request that led the
                // coalesced fetch (doFetch, under the leader's trace.id); a
                // SingleFlight follower's record carries no throwable and is
                // not joined to the leader's by trace.id — match them by
                // repository.name, url.path and time.
                new ServerErrorLog("com.auto1.pantera.npm", "proxy_request", headers)
                    .repository(this.repoName)
                    .path(line.uri().getPath())
                    .status(RsStatus.SERVICE_UNAVAILABLE.code())
                    .reason(
                        outcome.status() > 0
                            ? "upstream_status_" + outcome.status()
                            : "upstream_request_failed"
                    )
                    .warn("NPM proxy could not fetch from upstream");
                return CompletableFuture.completedFuture(
                    CachedNpmProxySlice.withUpstreamStatus(
                        ResponseBuilder.unavailable()
                            .textBody("Upstream temporarily unavailable - please retry"),
                        outcome.status()
                    ).build()
                );
        }
    }

    /**
     * Whether the origin's response is Pantera's own cooldown verdict (a 403
     * tagged {@code X-Pantera-Cooldown} by the cooldown response factory or
     * the all-versions-blocked packument path) rather than an upstream
     * refusal.
     *
     * @param response Origin response
     * @return True for a cooldown 403
     */
    private static boolean isCooldownVerdict(final Response response) {
        return response.status() == RsStatus.FORBIDDEN
            && !response.headers().values(
                com.auto1.pantera.cooldown.response.CooldownResponseFactory.HEADER
            ).isEmpty();
    }

    /**
     * Name the upstream HTTP status that produced a synthetic response, when
     * it is known and would not already be implied by the response status
     * itself -- a genuine 404 needs no annotation.
     *
     * @param builder Response builder to annotate, mutated in place
     * @param status Upstream HTTP status observed, or 0 when there was none
     *  (exception/timeout -- {@link UpstreamOutcome}'s no-status constructor)
     * @return The same builder, for chaining
     */
    private static ResponseBuilder withUpstreamStatus(final ResponseBuilder builder, final int status) {
        if (status != 0 && status != 404) {
            builder.header(CachedNpmProxySlice.UPSTREAM_STATUS_HEADER, Integer.toString(status));
        }
        return builder;
    }

    /**
     * Records proxy request metric.
     */
    private void recordProxyMetric(final String result, final long duration) {
        this.recordMetric(() -> {
            if (com.auto1.pantera.metrics.MicrometerMetrics.isInitialized()) {
                com.auto1.pantera.metrics.MicrometerMetrics.getInstance()
                    .recordProxyRequest(this.repoName, this.upstreamUrl, result, duration);
            }
        });
    }

    /**
     * Records upstream error metric.
     */
    private void recordUpstreamErrorMetric(final Throwable error) {
        this.recordMetric(() -> {
            if (com.auto1.pantera.metrics.MicrometerMetrics.isInitialized()) {
                String errorType = "unknown";
                if (error instanceof java.util.concurrent.TimeoutException) {
                    errorType = "timeout";
                } else if (error instanceof java.net.ConnectException) {
                    errorType = "connection";
                }
                com.auto1.pantera.metrics.MicrometerMetrics.getInstance()
                    .recordUpstreamError(this.repoName, this.upstreamUrl, errorType);
            }
        });
    }

    /**
     * Records metric safely, ignoring errors.
     */
    private void recordMetric(final Runnable metric) {
        try {
            if (com.auto1.pantera.metrics.PanteraMetrics.isEnabled()) {
                metric.run();
            }
        } catch (final Exception ex) {
            EcsLogger.debug("com.auto1.pantera.npm")
                .message("Failed to record metric")
                .error(ex)
                .field("log.source", "application")
                .log();
        }
    }

    /**
     * Build a structured negative-cache key for a request path.
     */
    private com.auto1.pantera.http.cache.NegativeCacheKey negKey(final String path) {
        return com.auto1.pantera.http.cache.NegativeCacheKey.forFile(
            this.repoName, this.repoType, path);
    }

    /**
     * WS8 Bug B5: an honest 404 naming both the package and the unresolved
     * reference for a single-version-shaped path ({@code /<pkg>/<ref>} or
     * {@code /@scope/<pkg>/<ref>}) -- the same shape {@code
     * VersionManifestResolver}'s own not-found response builds,
     * reconstructed here (rather than reused) because that response's real
     * body is not always available at this point: a coalesced follower
     * never traversed origin itself, and a warm negative-cache hit never
     * traverses it at all. {@link VersionManifestResolver#parse} is
     * package-private in this same package, so this reuses it directly
     * without any resolution-logic change. A bare packument path (no
     * reference segment) keeps the pre-existing empty-body 404, matching
     * local mode's own out-of-scope behaviour for that shape.
     *
     * @param path Request path
     * @return A {@link ResponseBuilder} pre-populated with 404 status and,
     *  when the path names a version reference, an honest JSON body
     */
    private static ResponseBuilder notFoundBuilder(final String path) {
        final ResponseBuilder builder = ResponseBuilder.notFound();
        VersionManifestResolver.parse(path).ifPresent(ref -> builder.jsonBody(
            String.format(
                "{\"error\":\"version not found: %s\",\"package\":\"%s\"}",
                ref.ref(), ref.pkg()
            )
        ));
        return builder;
    }
}
