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
package com.auto1.pantera.http.cache;

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.asto.Key;
import com.auto1.pantera.asto.Storage;
import com.auto1.pantera.asto.cache.Cache;
import com.auto1.pantera.asto.cache.CacheControl;
import com.auto1.pantera.asto.cache.Remote;
import com.auto1.pantera.http.slice.EcsLoggingSlice;
import com.auto1.pantera.audit.AuditContext;
import com.auto1.pantera.audit.AuditLogger;
import com.auto1.pantera.cooldown.api.CooldownBlock;
import com.auto1.pantera.cooldown.api.CooldownInspector;
import com.auto1.pantera.cooldown.api.CooldownRequest;
import com.auto1.pantera.cooldown.config.CooldownAdapterRegistry;
import com.auto1.pantera.cooldown.response.CooldownResponseFactory;
import com.auto1.pantera.cooldown.response.CooldownResponseRegistry;
import com.auto1.pantera.cooldown.response.CooldownVerdicts;
import com.auto1.pantera.cooldown.api.CooldownResult;
import com.auto1.pantera.cooldown.api.CooldownService;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.RsStatus;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.UpstreamCircuitOpenException;
import com.auto1.pantera.http.context.ContextualExecutor;
import com.auto1.pantera.http.log.UpstreamUrl;
import com.auto1.pantera.http.headers.Header;
import com.auto1.pantera.http.headers.Login;
import com.auto1.pantera.http.log.EcsLogger;
import com.auto1.pantera.http.log.RequestReasons;
import com.auto1.pantera.http.log.RequestTrace;
import com.auto1.pantera.http.log.RequestContextHeaders;
import com.auto1.pantera.http.log.ServerErrorLog;
import com.auto1.pantera.http.misc.ConfigDefaults;
import com.auto1.pantera.http.resilience.SingleFlight;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.security.PathTraversalGuard;
import com.auto1.pantera.http.slice.KeyFromPath;
import com.auto1.pantera.scheduling.ProxyArtifactEvent;
import java.io.IOException;
import java.net.ConnectException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;

/**
 * Abstract base class for all proxy adapter cache slices.
 *
 * <p>Implements the shared proxy flow via template method pattern:
 * <ol>
 *   <li>Check negative cache - fast-fail on known 404s</li>
 *   <li>Pre-process hook - adapter-specific short-circuit (e.g. Maven
 *       primary artifacts route through {@code verifyAndServePrimary}
 *       in {@code maven-adapter/CachedProxySlice})</li>
 *   <li>Cacheability check - {@code isCacheable(path)}</li>
 *   <li>Cache-first lookup - serve from local cache if present (no
 *       upstream)</li>
 *   <li>Evaluate cooldown on cache miss - block if in cooldown period</li>
 *   <li>Single-flight gate around the upstream fetch + cache write -
 *       N concurrent callers collapse to exactly 1 upstream call; the
 *       leader runs {@code fetchAndCacheLeader}, followers park on the
 *       gate and re-enter {@code cacheFirstFlow} on completion</li>
 *   <li>On 200: cache content, compute digests, generate sidecars,
 *       enqueue event</li>
 *   <li>On 404: update negative cache</li>
 *   <li>Record metrics</li>
 * </ol>
 *
 * <p>The single-flight placement at step 6 is the post-Finding-#2
 * (2026-05-13) shape — pre-fix the SingleFlight wrapped only the
 * cache-write step, so concurrent callers each fired their own upstream
 * call. See {@code analysis/03-findings.md} finding #2 for evidence.</p>
 *
 * <p>Adapters override only the hooks they need:
 * {@link #isCacheable(String)}, {@link #buildCooldownRequest(String, Headers)},
 * {@link #digestAlgorithms()}, {@link #buildArtifactEvent(Key, Headers, long, String)},
 * {@link #postProcess(Response, RequestLine)}, {@link #generateSidecars(String, Map)}.
 *
 * @since 1.20.13
 */
public abstract class BaseCachedProxySlice implements Slice {

    /**
     * Upstream remote slice.
     */
    private final Slice client;

    /**
     * Asto cache for artifact storage.
     */
    /**
     * Internal request header: serve from cache only, never contact the
     * upstream. Set by the group resolver when probing a circuit-open
     * member — a blocked member can still serve bytes it already has
     * (the Nexus serve-cached-while-auto-blocked behaviour). Honoured
     * only when {@link EcsLoggingSlice#INTERNAL_ROUTING_HEADER} is also
     * present, so an external client cannot force cache-only mode.
     */
    public static final String CACHE_ONLY_HEADER = "X-Pantera-Cache-Only";

    private final Cache cache;

    /**
     * Largest checksum or signature file that is read into memory to be
     * stored; a longer answer is relayed as it is.
     */
    private static final int CHECKSUM_LIMIT = 64 * 1024;

    /**
     * Repository name.
     */
    private final String repoName;

    /**
     * Repository type (e.g., "maven", "npm", "pypi").
     */
    private final String repoType;

    /**
     * Upstream base URL for metrics.
     */
    private final String upstreamUrl;

    /**
     * Optional local storage for metadata and sidecars.
     */
    private final Optional<CachedArtifactMetadataStore> metadataStore;

    /**
     * Whether cache is backed by persistent storage.
     */
    private final boolean storageBacked;

    /**
     * Event queue for proxy artifact events.
     */
    private final Optional<Queue<ProxyArtifactEvent>> events;

    /**
     * Unified proxy configuration.
     */
    private final ProxyCacheConfig config;

    /**
     * Negative cache for 404 responses.
     */
    private final NegativeCache negativeCache;

    /**
     * Cooldown service (null if cooldown disabled).
     */
    protected final CooldownService cooldownService;

    /**
     * Cooldown inspector (null if cooldown disabled).
     */
    private final CooldownInspector cooldownInspector;

    /**
     * Per-key leader/follower gate. Concurrent callers for the same cache
     * key collapse: the first caller becomes the leader and runs the
     * upstream fetch + cache write; subsequent callers park on a {@link
     * java.util.concurrent.CompletableFuture}{@code <Void>} gate. When the
     * leader completes (normally or exceptionally), the gate fires and the
     * followers re-enter {@link #cacheFirstFlow} — which hits the now-warm
     * cache and returns without firing upstream again. Mirrors the pattern
     * used by {@code GroupResolver.proxyOnlyFanout} and
     * {@code MavenGroupSlice.mergeMetadata}.
     *
     * <p>Pre-Finding-#2 (2026-05-13) this field was typed
     * {@code SingleFlight<Key, FetchSignal>} and only collapsed the
     * cache-write step — so concurrent callers each fired their own
     * upstream call. The type change to {@code <Key, Void>} matches the
     * gate semantics of the new placement.</p>
     */
    private final SingleFlight<Key, Void> singleFlight;

    /**
     * Raw storage for direct saves (bypasses FromStorageCache lazy tee-content).
     */
    private final Optional<Storage> storage;

    /**
     * Streaming-tee cache writer. Available when {@link #storage} is
     * present. Used by {@link #streamingCacheWrite} (T-P04). The
     * Maven adapter retains its own {@link ProxyCacheWriter} instance
     * for the sidecar-verifying path; this field exists for adapters
     * that pass empty sidecars (npm, pypi, composer, go, …) and want
     * the same tee semantics without the verification dance.
     */
    private final ProxyCacheWriter teeCacheWriter;

    /**
     * Optional post-write callback (Phase-4 / Task-19a extension point). Fires
     * once per successful primary cache-write; callback exceptions are caught +
     * logged and never propagate to the cache-write path. Defaults to a no-op.
     *
     * <p>This mirrors {@link ProxyCacheWriter#fireOnWrite} for the actual
     * production cache-write path used by every proxy adapter.
     */
    private final Consumer<CacheWriteEvent> onCacheWrite;

    /** No-op {@link CacheWriteEvent} consumer used when no callback is supplied. */
    private static final Consumer<CacheWriteEvent> NO_OP_ON_CACHE_WRITE = event -> { };

    /**
     * Per-repo bulkhead injected post-construction by
     * {@code RepositorySlices.wire(...)} (T-P12). Null until wired —
     * tests, early bootstrap, and adapters that haven't been migrated
     * still construct cleanly. When non-null, every non-trivial branch
     * of {@link #response(RequestLine, Headers, Content)} acquires a
     * semaphore permit; saturation returns a 503 with
     * {@code Retry-After}. Volatile because the wire-up call happens on
     * a different thread than the request path that reads it.
     */
    private volatile com.auto1.pantera.http.resilience.RepoBulkhead bulkhead;

    /**
     * Constructor with cooldown + post-write callback.
     *
     * @param client Upstream remote slice
     * @param cache Asto cache for artifact storage
     * @param repoName Repository name
     * @param repoType Repository type
     * @param upstreamUrl Upstream base URL
     * @param storage Optional local storage
     * @param events Event queue for proxy artifacts
     * @param config Unified proxy configuration
     * @param cooldownService Cooldown service (nullable, required if cooldown enabled)
     * @param cooldownInspector Cooldown inspector (nullable, required if cooldown enabled)
     * @param onCacheWrite Optional post-write callback. May be {@code null}
     *     (treated as no-op). Throwables propagated from the callback are
     *     caught + logged and do NOT affect the cache-write outcome.
     */
    protected BaseCachedProxySlice(
        final Slice client,
        final Cache cache,
        final String repoName,
        final String repoType,
        final String upstreamUrl,
        final Optional<Storage> storage,
        final Optional<Queue<ProxyArtifactEvent>> events,
        final ProxyCacheConfig config,
        final CooldownService cooldownService,
        final CooldownInspector cooldownInspector,
        final Consumer<CacheWriteEvent> onCacheWrite
    ) {
        this.client = Objects.requireNonNull(client, "client");
        this.cache = Objects.requireNonNull(cache, "cache");
        this.repoName = Objects.requireNonNull(repoName, "repoName");
        this.repoType = Objects.requireNonNull(repoType, "repoType");
        this.upstreamUrl = Objects.requireNonNull(upstreamUrl, "upstreamUrl");
        this.events = Objects.requireNonNull(events, "events");
        this.config = Objects.requireNonNull(config, "config");
        this.storage = storage;
        this.teeCacheWriter = storage.map(s -> new ProxyCacheWriter(s, repoName)).orElse(null);
        this.metadataStore = storage.map(CachedArtifactMetadataStore::new);
        this.storageBacked = this.metadataStore.isPresent()
            && !Objects.equals(this.cache, Cache.NOP);
        if (!config.negativeCacheEnabled()) {
            this.negativeCache = null;
        } else if (NegativeCacheRegistry.instance().isSharedCacheSet()) {
            this.negativeCache = NegativeCacheRegistry.instance().sharedCache();
        } else {
            // No shared bean wired (tests, early startup) — give this slice
            // its own private cache so other slices' state cannot leak in.
            this.negativeCache = new NegativeCache(
                new com.auto1.pantera.cache.NegativeCacheConfig()
            );
        }
        this.cooldownService = cooldownService;
        this.cooldownInspector = cooldownInspector;
        this.onCacheWrite = onCacheWrite == null ? NO_OP_ON_CACHE_WRITE : onCacheWrite;
        // Zombie TTL honours PANTERA_DEDUP_MAX_AGE_MS (default 5 min). 10K max
        // in-flight entries bounds memory. Completion hops via
        // ForkJoinPool.commonPool() — the same executor pattern used by the
        // other WI-05 sites (CachedNpmProxySlice migration).
        this.singleFlight = new SingleFlight<>(
            Duration.ofMillis(
                ConfigDefaults.getLong("PANTERA_DEDUP_MAX_AGE_MS", 300_000L)
            ),
            10_000,
            ContextualExecutor.contextualize(ForkJoinPool.commonPool())
        );
    }

    /**
     * Constructor with cooldown; no explicit post-write callback. Delegates
     * to the 11-arg ctor with the {@link CacheWriteCallbackRegistry} shared
     * callback so a future cache-write consumer can be installed once at
     * boot rather than threaded through each adapter ctor. With no consumer
     * installed the registry returns a no-op.
     */
    protected BaseCachedProxySlice(
        final Slice client,
        final Cache cache,
        final String repoName,
        final String repoType,
        final String upstreamUrl,
        final Optional<Storage> storage,
        final Optional<Queue<ProxyArtifactEvent>> events,
        final ProxyCacheConfig config,
        final CooldownService cooldownService,
        final CooldownInspector cooldownInspector
    ) {
        this(client, cache, repoName, repoType, upstreamUrl,
            storage, events, config, cooldownService, cooldownInspector,
            CacheWriteCallbackRegistry.instance().sharedCallback());
    }

    /**
     * Convenience constructor without cooldown or explicit post-write
     * callback. Delegates with the {@link CacheWriteCallbackRegistry} shared
     * callback so a future cache-write consumer can be installed once at
     * boot without per-adapter ctor surgery.
     */
    protected BaseCachedProxySlice(
        final Slice client,
        final Cache cache,
        final String repoName,
        final String repoType,
        final String upstreamUrl,
        final Optional<Storage> storage,
        final Optional<Queue<ProxyArtifactEvent>> events,
        final ProxyCacheConfig config
    ) {
        this(client, cache, repoName, repoType, upstreamUrl,
            storage, events, config, null, null,
            CacheWriteCallbackRegistry.instance().sharedCallback());
    }

    /**
     * Inject the per-repo bulkhead. Called once at wire-up time by
     * {@code RepositorySlices.wire(...)} for every proxy slice that
     * has a matching repo entry. Idempotent — re-setting to the same
     * (or any) instance is safe. {@code null} disables gating (the
     * default).
     *
     * @param bulkhead Per-repo bulkhead, or {@code null} to disable.
     * @since 2.2.0 (T-P12)
     */
    public final void setBulkhead(
        final com.auto1.pantera.http.resilience.RepoBulkhead bulkhead
    ) {
        this.bulkhead = bulkhead;
    }

    @Override
    public final CompletableFuture<Response> response(
        final RequestLine line, final Headers headers, final Content body
    ) {
        final long entryNs = System.nanoTime();
        final String rawPath = line.uri().getPath();
        if ("/".equals(rawPath) || rawPath == null || rawPath.isEmpty()) {
            return this.handleRootPath(line, headers)
                .whenComplete((r, e) -> recordProxyPhase("root_path", entryNs));
        }
        // T-S01: path-traversal guard. Reject `..`, `%2e%2e`, NUL bytes,
        // double-encoded variants, backslash probes, and other unsafe forms
        // with 400 before any further processing. Sits at the entry point so
        // every adapter inherits identical handling — no per-adapter shortcut
        // can bypass it.
        final Optional<String> canonical =
            PathTraversalGuard.instance().canonicalise(rawPath);
        if (canonical.isEmpty()) {
            this.logDebug("Rejected unsafe path", rawPath);
            recordProxyPhase("path_traversal_reject", entryNs);
            return CompletableFuture.completedFuture(
                ResponseBuilder.badRequest()
                    .textBody("Unsafe request path")
                    .build()
            );
        }
        // T-P12: bulkhead acquire. Wraps every non-trivial branch — the
        // two early returns above (root path, unsafe path) are trivial
        // sync responses that never hit upstream, so they bypass the
        // semaphore. Everything else (negative cache, preProcess,
        // fetchDirect, cacheFirstFlow) might fan out to upstream and
        // must be gated. On semaphore-full the bulkhead synthesises a
        // 503 with Retry-After and increments
        // pantera_bulkhead_overflow_total{repo}. The bulkhead is
        // resolved in this order: (1) explicit setter from wire-up,
        // (2) JVM-wide RepoBulkheadRegistry by repoName, (3) no gate.
        com.auto1.pantera.http.resilience.RepoBulkhead bh = this.bulkhead;
        if (bh == null) {
            bh = com.auto1.pantera.http.resilience.RepoBulkheadRegistry.instance()
                .bulkheadFor(this.repoName).orElse(null);
        }
        if (bh == null) {
            return this.dispatchAfterGuard(line, headers, canonical.get(), entryNs);
        }
        final java.util.concurrent.CompletionStage<
            com.auto1.pantera.http.fault.Result<Response>
        > gated = bh.run(
            () -> this.dispatchAfterGuard(line, headers, canonical.get(), entryNs)
                .thenApply(com.auto1.pantera.http.fault.Result::ok)
        );
        return gated.toCompletableFuture().thenApply(
            r -> this.translateBulkheadResult(r, headers, canonical.get())
        );
    }

    /**
     * Body of {@link #response} after the path-traversal guard.
     * Extracted so {@link #response} can call it either gated by
     * {@code bulkhead.run} or directly (when no bulkhead is wired).
     */
    private CompletableFuture<Response> dispatchAfterGuard(
        final RequestLine line, final Headers headers,
        final String path, final long entryNs
    ) {
        final Key key = new KeyFromPath(path);
        // Step 1: Negative cache fast-fail
        if (this.negativeCache != null
            && this.negativeCache.isKnown404(this.negKey(path))) {
            this.logDebug("Negative cache hit", path);
            RequestReasons.instance().note(headers, RequestReasons.NEGATIVE_CACHE);
            recordProxyPhase("negative_cache_short_circuit", entryNs);
            return CompletableFuture.completedFuture(ResponseBuilder.notFound().build());
        }
        // Step 1.5: cache-only probe (group resolver, circuit-open member).
        // Serve a warm cache entry; otherwise 404 WITHOUT touching the
        // upstream, cooldown, or the dedup gate. The resolver treats the
        // 404 as "member skipped", never as an authoritative not-found.
        if (this.isCacheOnly(headers)) {
            return this.cacheOnlyFlow(line, key, path)
                .whenComplete((r, e) -> recordProxyPhase("cache_only_probe", entryNs));
        }
        // Step 2: Pre-process hook (adapter-specific short-circuit)
        final long preProcessNs = System.nanoTime();
        final Optional<CompletableFuture<Response>> pre =
            this.preProcess(line, headers, key, path);
        if (pre.isPresent()) {
            return pre.get().whenComplete(
                (r, e) -> recordProxyPhase("pre_process_branch", preProcessNs)
            );
        }
        // Step 3: Check if path is cacheable at all
        if (!this.isCacheable(path)) {
            return this.fetchDirect(line, key, headers, new Login(headers).getValue())
                .whenComplete((r, e) -> recordProxyPhase("fetch_direct_uncacheable", entryNs));
        }
        // Step 4: Cache-first (offline-safe) — check cache before any network calls
        if (this.storageBacked) {
            return this.cacheFirstFlow(line, headers, key, path)
                .whenComplete((r, e) -> recordProxyPhase("cache_first_flow", entryNs));
        }
        // No persistent storage — go directly to upstream
        return this.fetchDirect(line, key, headers, new Login(headers).getValue())
            .whenComplete((r, e) -> recordProxyPhase("fetch_direct_no_storage", entryNs));
    }

    /**
     * Translate the bulkhead's {@code Result<Response>} back to a plain
     * {@code Response}. On {@code Fault.Overload} synthesises a 503 with
     * {@code Retry-After} and increments
     * {@code pantera_bulkhead_overflow_total{repo}}. Other fault kinds
     * are not reachable from the gated body but are mapped defensively
     * to a 500 so the request never disappears.
     */
    private Response translateBulkheadResult(
        final com.auto1.pantera.http.fault.Result<Response> r,
        final Headers headers, final String path
    ) {
        if (r instanceof com.auto1.pantera.http.fault.Result.Ok<Response> ok) {
            return ok.value();
        }
        final com.auto1.pantera.http.fault.Fault fault =
            ((com.auto1.pantera.http.fault.Result.Err<Response>) r).fault();
        if (fault instanceof com.auto1.pantera.http.fault.Fault.Overload overload) {
            if (com.auto1.pantera.metrics.MicrometerMetrics.isInitialized()) {
                com.auto1.pantera.metrics.MicrometerMetrics.getInstance()
                    .recordBulkheadOverflow(this.repoName);
            }
            final long secs = Math.max(1L, overload.retryAfter().toSeconds());
            new ServerErrorLog(this.logger(), "bulkhead_dispatch", headers)
                .repository(this.repoName)
                .path(path)
                .status(RsStatus.SERVICE_UNAVAILABLE.code())
                .reason("bulkhead_full")
                .debug("Per-repo bulkhead is full, request refused");
            return ResponseBuilder.from(RsStatus.SERVICE_UNAVAILABLE)
                .header("Retry-After", Long.toString(secs))
                .header(com.auto1.pantera.http.LocalRefusal.BULKHEAD, "true")
                .textBody("Per-repo bulkhead is full")
                .build();
        }
        // Defensively unreachable: if it ever fires, the fault kind must reach
        // the log — the response body deliberately names nothing internal.
        com.auto1.pantera.http.log.EcsLogger.error("com.auto1.pantera.http")
            .message("Bulkhead dispatch failed with an unexpected fault kind")
            .eventCategory("web")
            .eventAction("bulkhead_dispatch")
            .eventOutcome("failure")
            .field("repository.name", this.repoName)
            .field("event.reason", fault.getClass().getSimpleName())
            .field("log.source", "application")
            .log();
        return ResponseBuilder.from(RsStatus.INTERNAL_ERROR)
            .textBody("Bulkhead dispatch failed")
            .build();
    }

    /**
     * Phase 7.5 profiler helper — record per-phase latency on the proxy
     * cache slice. Tagged with {@code repo_name} so individual proxies are
     * separable in the dashboard.
     *
     * @param phase   phase name (e.g. {@code "cache_first_flow"})
     * @param startNs nanoTime captured at phase start
     */
    private void recordProxyPhase(final String phase, final long startNs) {
        if (com.auto1.pantera.metrics.MicrometerMetrics.isInitialized()) {
            com.auto1.pantera.metrics.MicrometerMetrics.getInstance()
                .recordProxyPhaseDuration(this.repoName, phase, System.nanoTime() - startNs);
        }
    }

    /**
     * Build the header set that should accompany an upstream proxy request.
     * Forwards the client's {@code User-Agent} and {@code Accept} so the
     * remote registry sees a native ecosystem tool (e.g. {@code npm/...},
     * {@code Go-http-client/1.1}) rather than Pantera. When the inbound
     * request omitted {@code User-Agent} entirely, falls back to a realistic
     * default for this adapter's repo type — so an unidentified client
     * still doesn't make us look like a bot to the upstream.
     *
     * <p>Everything else is dropped (Authorization, Cookie, Host,
     * X-Forwarded-*, etc.) — those are local-to-Pantera and would either
     * leak credentials or confuse the upstream router.
     *
     * @param incoming Headers from the client request to Pantera (may be empty)
     * @return Headers safe to forward to the upstream proxy target
     */
    protected Headers upstreamHeaders(final Headers incoming) {
        final Headers out = new Headers();
        final java.util.List<com.auto1.pantera.http.headers.Header> ua =
            incoming.find("User-Agent");
        if (ua.isEmpty()) {
            out.add("User-Agent",
                com.auto1.pantera.http.EcosystemUserAgents.defaultFor(this.repoType));
        } else {
            out.add(ua.get(0), true);
        }
        final java.util.List<com.auto1.pantera.http.headers.Header> accept =
            incoming.find("Accept");
        if (!accept.isEmpty()) {
            out.add(accept.get(0), true);
        }
        return out;
    }

    // ===== Abstract hooks — adapters override these =====

    /**
     * Determine if a request path is cacheable.
     * @param path Request path (e.g., "/com/example/foo/1.0/foo-1.0.jar")
     * @return True if this path should be cached
     */
    protected abstract boolean isCacheable(String path);

    // ===== Overridable hooks with defaults =====

    /**
     * Build a cooldown request from the path.
     * Return empty to skip cooldown for this path.
     * @param path Request path
     * @param headers Request headers
     * @return Cooldown request or empty
     */
    protected Optional<CooldownRequest> buildCooldownRequest(
        final String path, final Headers headers
    ) {
        return Optional.empty();
    }

    /**
     * Return the set of digest algorithms to compute during cache streaming.
     * Return empty set to skip digest computation.
     * Override in adapters to enable digest computation (e.g., SHA-256, MD5).
     * @return Set of algorithm names (e.g., "SHA-256", "MD5")
     */
    protected java.util.Set<String> digestAlgorithms() {
        return Collections.emptySet();
    }

    /**
     * Build a proxy artifact event for the event queue.
     * Return empty to skip event emission.
     * @param key Artifact cache key
     * @param responseHeaders Upstream response headers
     * @param size Artifact size in bytes
     * @param owner Authenticated user login
     * @return Proxy artifact event or empty
     */
    protected Optional<ProxyArtifactEvent> buildArtifactEvent(
        final Key key, final Headers responseHeaders, final long size,
        final String owner
    ) {
        return Optional.empty();
    }

    /**
     * Post-process response before returning to caller.
     * Default: identity (no transformation).
     * @param response The response to post-process
     * @param line Original request line
     * @return Post-processed response
     */
    protected Response postProcess(final Response response, final RequestLine line) {
        return response;
    }

    /**
     * Generate sidecar files from computed digests.
     * Default: empty list (no sidecars).
     * @param path Original artifact path
     * @param digests Computed digests map (algorithm -> hex value)
     * @return List of sidecar files to store alongside the artifact
     */
    protected List<SidecarFile> generateSidecars(
        final String path, final Map<String, String> digests
    ) {
        return Collections.emptyList();
    }

    /**
     * Check if path is a sidecar checksum file that should be served from cache.
     * Default: false. Override in adapters that generate checksum sidecars.
     * @param path Request path
     * @return True if this is a checksum sidecar file
     */
    protected boolean isChecksumSidecar(final String path) {
        return false;
    }

    /**
     * Pre-process a request before the standard flow.
     * If non-empty, the returned response short-circuits the standard flow.
     * Use for adapter-specific handling (e.g., Maven metadata cache).
     * Default: empty (use standard flow for all paths).
     * @param line Request line
     * @param headers Request headers
     * @param key Cache key
     * @param path Request path
     * @return Optional future response to short-circuit, or empty for standard flow
     */
    protected Optional<CompletableFuture<Response>> preProcess(
        final RequestLine line, final Headers headers, final Key key, final String path
    ) {
        return Optional.empty();
    }

    // ===== Protected accessors for subclass use =====

    /**
     * @return Repository name
     */
    protected final String repoName() {
        return this.repoName;
    }

    /**
     * @return Repository type
     */
    protected final String repoType() {
        return this.repoType;
    }

    /**
     * The answer to a Troubleshoot replay for a file the upstream has and
     * the proxy does not hold: the status a client would get, without the
     * body. The replay ({@link RequestTrace}) must leave the proxy as it
     * found it, so the file is neither stored nor announced to the search
     * index.
     *
     * @return Response
     */
    protected static Response notStored() {
        return new NotStored().response();
    }

    /**
     * @return The lookup of release dates, null when cooldown is not wired
     */
    protected final CooldownInspector inspector() {
        return this.cooldownInspector;
    }

    /**
     * @return Upstream URL
     */
    protected final String upstreamUrl() {
        return this.upstreamUrl;
    }

    /**
     * @return The upstream client slice
     */
    protected final Slice client() {
        return this.client;
    }

    /**
     * @return The asto cache
     */
    protected final Cache cache() {
        return this.cache;
    }

    /**
     * @return Proxy cache config
     */
    protected final ProxyCacheConfig config() {
        return this.config;
    }

    /**
     * @return Metadata store if storage-backed
     */
    protected final Optional<CachedArtifactMetadataStore> metadataStore() {
        return this.metadataStore;
    }

    // ===== Internal flow implementation =====

    /**
     * Cache-first flow: check cache, then evaluate cooldown, then fetch.
     *
     * <p>Every exit from this method that serves (or denies) an actual
     * artifact — cache hit, cooldown block, or a cache-miss upstream fetch —
     * emits exactly one {@link AuditLogger#access} event via {@link
     * #auditAccessResult}. Checksum sidecars are not "the artifact" (see
     * class-level scope note on {@link AuditLogger}) and are excluded.
     */
    /**
     * True when the request carries the internal cache-only marker AND
     * the internal-routing header proving it came from the group
     * resolver, not an external client.
     */
    private boolean isCacheOnly(final Headers headers) {
        return !headers.find(BaseCachedProxySlice.CACHE_ONLY_HEADER).isEmpty()
            && !headers.find(EcsLoggingSlice.INTERNAL_ROUTING_HEADER).isEmpty();
    }

    /**
     * Cache-only flow: mirror of {@link #cacheFirstFlow}'s hit branch
     * with the miss branch replaced by an immediate 404. No cooldown,
     * no dedup, no upstream — the caller is probing whether a
     * circuit-open member can serve from its warm cache.
     */
    private CompletableFuture<Response> cacheOnlyFlow(
        final RequestLine line,
        final Key key,
        final String path
    ) {
        if (!this.storageBacked || !this.isCacheable(path)) {
            return CompletableFuture.completedFuture(ResponseBuilder.notFound().build());
        }
        final CachedArtifactMetadataStore store = this.metadataStore.orElseThrow();
        return this.cache.load(key, Remote.EMPTY, CacheControl.Standard.ALWAYS)
            .thenCompose(cached -> {
                if (cached.isEmpty()) {
                    return CompletableFuture.completedFuture(
                        ResponseBuilder.notFound().build()
                    );
                }
                this.logDebug("Cache-only probe hit", path);
                return store.load(key).thenApply(meta -> {
                    final ResponseBuilder builder = ResponseBuilder.ok()
                        .body(cached.get());
                    meta.ifPresent(m -> builder.headers(stripContentEncoding(m.headers())));
                    return this.postProcess(builder.build(), line);
                }).toCompletableFuture();
            }).toCompletableFuture();
    }

    private CompletableFuture<Response> cacheFirstFlow(
        final RequestLine line,
        final Headers headers,
        final Key key,
        final String path
    ) {
        // Checksum sidecars: serve from storage if present, else try upstream
        if (this.isChecksumSidecar(path)) {
            final long sidecarStartNs = System.nanoTime();
            return this.serveChecksumFromStorage(line, key, headers, new Login(headers).getValue())
                .whenComplete((r, e) -> recordProxyPhase("serve_checksum_sidecar", sidecarStartNs));
        }
        final AuditContext ctx = this.captureAuditContext(headers);
        final String owner = new Login(headers).getValue();
        final CachedArtifactMetadataStore store = this.metadataStore.orElseThrow();
        final long cacheLoadStartNs = System.nanoTime();
        return this.cache.load(key, Remote.EMPTY, CacheControl.Standard.ALWAYS)
            .thenCompose(cached -> {
                recordProxyPhase("cache_load", cacheLoadStartNs);
                if (cached.isPresent()) {
                    this.logDebug("Cache hit", path);
                    // Fast path: serve from cache with async metadata
                    final long metaStartNs = System.nanoTime();
                    return store.load(key).thenApply(meta -> {
                        recordProxyPhase("metadata_load_on_hit", metaStartNs);
                        final ResponseBuilder builder = ResponseBuilder.ok()
                            .body(cached.get());
                        meta.ifPresent(m -> builder.headers(stripContentEncoding(m.headers())));
                        final Response resp = this.postProcess(builder.build(), line);
                        this.auditAccessResult(ctx, path, headers, owner, resp);
                        return resp;
                    });
                }
                // Cache miss: evaluate cooldown then fetch
                final long missStartNs = System.nanoTime();
                return this.evaluateCooldownAndFetch(line, headers, key, path, store, ctx, owner)
                    .whenComplete((r, e) -> recordProxyPhase("cooldown_and_fetch_miss", missStartNs));
            }).toCompletableFuture();
    }

    /**
     * Evaluate cooldown, then fetch from upstream if allowed. Emits the
     * {@link AuditLogger#access} event on both the block branch and the
     * eventual fetch outcome — {@link #fetchAndCache}'s result is audited
     * here rather than inside it because only this call site knows whether
     * cooldown ran at all (adapters with no {@link CooldownRequest} for the
     * path skip straight to {@link #fetchAndCache}).
     */
    private CompletableFuture<Response> evaluateCooldownAndFetch(
        final RequestLine line,
        final Headers headers,
        final Key key,
        final String path,
        final CachedArtifactMetadataStore store,
        final AuditContext ctx,
        final String owner
    ) {
        if (this.cooldownService != null
            && this.cooldownInspector != null) {
            final Optional<CooldownRequest> request =
                this.buildCooldownRequest(path, headers);
            if (request.isPresent()) {
                return this.cooldownService.evaluate(request.get(), this.cooldownInspector)
                    .thenCompose(result -> {
                        if (result.blocked()) {
                            final CooldownBlock block = result.block().orElseThrow();
                            final Response resp = buildForbiddenResponse(block, this.repoType);
                            AuditLogger.access(
                                ctx, this.repoType, this.repoName,
                                request.get().artifact(), request.get().version(), 0L, owner,
                                AuditLogger.OUTCOME_FAILURE, AuditLogger.REASON_COOLDOWN_ACTIVE
                            );
                            return CompletableFuture.completedFuture(resp);
                        }
                        if (CooldownVerdicts.refusesDownload(result, false)) {
                            return CompletableFuture.completedFuture(
                                CooldownVerdicts.unavailable(request.get(), headers)
                            );
                        }
                        return this.fetchAndCache(line, key, headers, store)
                            .thenApply(resp -> {
                                this.auditAccessResult(ctx, path, headers, owner, resp);
                                return resp;
                            });
                    });
            }
        }
        return this.fetchAndCache(line, key, headers, store)
            .thenApply(resp -> {
                this.auditAccessResult(ctx, path, headers, owner, resp);
                return resp;
            });
    }

    /**
     * Build an {@link AuditContext} for the current request from its internal
     * {@code X-Pantera-Ctx-*} headers, which are authoritative on any thread
     * (the thread's MDC is never read: a pooled thread can hold another
     * request's values). The headers are also bound to this thread's MDC for
     * the application logs that follow.
     *
     * @param headers Inbound request headers
     * @return Context carrying the request's trace id / client IP
     */
    protected final AuditContext captureAuditContext(final Headers headers) {
        RequestContextHeaders.bindToMdc(headers);
        return new AuditContext(headers);
    }

    /**
     * Emit {@link AuditLogger#access} for a final {@link Response}, deriving
     * outcome/reason from its status. Artifact name/version come from {@link
     * #buildCooldownRequest} (the same per-adapter path parser cooldown
     * already uses) when available; falls back to the raw storage key so an
     * access event still fires (with a less precise identity) when a format
     * has no cooldown wiring for this path at all.
     */
    private void auditAccessResult(
        final AuditContext ctx, final String path, final Headers headers,
        final String owner, final Response resp
    ) {
        final Optional<CooldownRequest> parsed = this.buildCooldownRequest(path, headers);
        final String artifactName = parsed.map(CooldownRequest::artifact)
            .orElseGet(() -> new KeyFromPath(path).string());
        final String version = parsed.map(CooldownRequest::version).orElse(null);
        final RsStatus status = resp.status();
        if (status.success() || status == RsStatus.NOT_MODIFIED) {
            AuditLogger.access(
                ctx, this.repoType, this.repoName, artifactName, version,
                contentLengthOf(resp), owner, AuditLogger.OUTCOME_SUCCESS, null
            );
        } else if (status == RsStatus.NOT_FOUND) {
            AuditLogger.access(
                ctx, this.repoType, this.repoName, artifactName, version,
                0L, owner, AuditLogger.OUTCOME_FAILURE, AuditLogger.REASON_NOT_FOUND
            );
        } else if (status.serverError() || status == RsStatus.BAD_GATEWAY) {
            AuditLogger.access(
                ctx, this.repoType, this.repoName, artifactName, version,
                0L, owner, AuditLogger.OUTCOME_FAILURE, AuditLogger.REASON_UPSTREAM_UNAVAILABLE
            );
        }
        // Other 4xx (403 already audited at the cooldown-block call site,
        // auth failures audited by the security layer) are intentionally
        // not re-audited here.
    }

    /**
     * Best-effort {@code Content-Length} from a response's headers, for the
     * {@code package.size} field on an access audit event. Returns 0 when
     * absent or unparseable rather than throwing.
     */
    private static long contentLengthOf(final Response resp) {
        return resp.headers().find("Content-Length").stream().findFirst()
            .map(h -> {
                try {
                    return Long.parseLong(h.getValue());
                } catch (final NumberFormatException ex) {
                    return 0L;
                }
            }).orElse(0L);
    }

    /**
     * Gate the supplied async action with a cooldown evaluation.
     *
     * <p>When cooldown is enabled and a {@link CooldownRequest} can be built
     * for the path, the request is evaluated first. If blocked, a 403
     * response is returned immediately and {@code onAllow} is never called.
     * If allowed (or if cooldown is disabled / not applicable), {@code onAllow}
     * is invoked and its result returned. A version cooldown could not check
     * (no verdict, or a failed evaluation) is refused with
     * {@link CooldownVerdicts#unavailable}: the gate stands before a fetch of a
     * version that is not cached.</p>
     *
     * <p>Use this in subclass {@link #preProcess} overrides to gate
     * adapter-specific short-circuit paths that bypass
     * {@link #evaluateCooldownAndFetch} (e.g., the Maven ProxyCacheWriter
     * path introduced by WI-07).</p>
     *
     * @param headers Request headers (used by {@link #buildCooldownRequest})
     * @param path    Request path (used by {@link #buildCooldownRequest})
     * @param onAllow Supplier of the downstream action to run if allowed
     * @return Future that resolves to either a 403 block response or the
     *     result of {@code onAllow}
     */
    protected final CompletableFuture<Response> evaluateCooldownOrProceed(
        final Headers headers,
        final String path,
        final Supplier<CompletableFuture<Response>> onAllow
    ) {
        if (this.cooldownService != null
            && this.cooldownInspector != null) {
            final Optional<CooldownRequest> request =
                this.buildCooldownRequest(path, headers);
            if (request.isPresent()) {
                final AuditContext ctx = this.captureAuditContext(headers);
                final String owner = new Login(headers).getValue();
                return this.cooldownService.evaluate(request.get(), this.cooldownInspector)
                    // A failed evaluation cannot check the version: the
                    // gate stands before a fetch, so it refuses (versions
                    // already cached never reach it). A failure of the
                    // fetch itself is not taken for one.
                    .exceptionally(err -> {
                        EcsLogger.warn("com.auto1.pantera.http.cache")
                            .message("Cooldown evaluate failed; the version is refused")
                            .eventCategory("database")
                            .eventAction("cooldown_evaluate_failure")
                            .eventOutcome("failure")
                            .field("repository.type", this.repoType)
                            .field("repository.name", this.repoName)
                            .field("url.path", path)
                            .error(err)
                            .field("log.source", "application")
                            .log();
                        return CooldownResult.unchecked();
                    })
                    .thenCompose(result -> {
                        if (result.blocked()) {
                            AuditLogger.access(
                                ctx, this.repoType, this.repoName,
                                request.get().artifact(), request.get().version(), 0L, owner,
                                AuditLogger.OUTCOME_FAILURE, AuditLogger.REASON_COOLDOWN_ACTIVE
                            );
                            return CompletableFuture.completedFuture(
                                buildForbiddenResponse(result.block().orElseThrow(), this.repoType)
                            );
                        }
                        if (CooldownVerdicts.refusesDownload(result, false)) {
                            return CompletableFuture.completedFuture(
                                CooldownVerdicts.unavailable(request.get(), headers)
                            );
                        }
                        return onAllow.get();
                    });
            }
        }
        return onAllow.get();
    }

    /**
     * Build a 403 Forbidden response for a cooldown block.
     * Uses the per-adapter {@link CooldownResponseFactory} from the
     * {@link CooldownAdapterRegistry} when a bundle is registered for the
     * repo type; otherwise falls back to the {@link CooldownResponseRegistry}
     * factory for the same repo type. Factory registration is mandatory —
     * if neither registry has an entry for {@code repoType}, this method
     * throws {@link IllegalStateException} (fail-fast; no silent defaults).
     *
     * @param block Block details
     * @param repoType Repository type for factory lookup
     * @return HTTP 403 response
     * @throws IllegalStateException if no factory is registered for the
     *     given repo type in either registry
     */
    protected static Response buildForbiddenResponse(
        final CooldownBlock block,
        final String repoType
    ) {
        return CooldownAdapterRegistry.instance().get(repoType)
            .map(bundle -> bundle.responseFactory().forbidden(block))
            .orElseGet(() -> CooldownResponseRegistry.instance().getOrThrow(repoType).forbidden(block));
    }

    /**
     * Fetch from upstream and cache the result, with request deduplication.
     * Uses NIO temp file streaming to avoid buffering full artifacts on heap.
     *
     * <p><b>Single-flight placement (Finding #2, analysis/03-findings.md).</b>
     * The leader does the upstream fetch + cache write inside the
     * {@link SingleFlight#load} loader. Concurrent followers park on the
     * leader's gate; when the leader completes they re-enter
     * {@link #cacheFirstFlow}, which now hits the freshly-warm cache
     * without re-firing upstream. On leader 404, the negative cache is
     * populated inside {@link #handle404} so followers short-circuit on
     * re-entry. On leader 5xx / exception, the gate completes anyway and
     * followers retry from a cold cache — same upstream cost as if dedup
     * had never been involved, but no per-caller request amplification
     * during the leader's in-flight window.</p>
     *
     * <p>Mirrors the leader/follower pattern already used by
     * {@code GroupResolver.proxyOnlyFanout} and
     * {@code MavenGroupSlice.mergeMetadata}.</p>
     */
    private CompletableFuture<Response> fetchAndCache(
        final RequestLine line,
        final Key key,
        final Headers headers,
        final CachedArtifactMetadataStore store
    ) {
        final boolean[] isLeader = {false};
        final CompletableFuture<Void> leaderGate = new CompletableFuture<>();
        final CompletableFuture<Void> gate = this.singleFlight.load(key, () -> {
            isLeader[0] = true;
            return leaderGate;
        });
        if (isLeader[0]) {
            return this.fetchAndCacheLeader(line, key, headers, store)
                .whenComplete((r, e) -> leaderGate.complete(null));
        }
        // Follower: wait for leader, then re-enter cacheFirstFlow which
        // hits the now-warm cache (or, on leader failure, retries from a
        // cold cache — identical outcome to no-dedup at the cost of a
        // small parking delay).
        return gate.exceptionally(err -> null).thenCompose(
            ignored -> this.cacheFirstFlow(line, headers, key, line.uri().getPath())
        );
    }

    /**
     * Single-flight gate for subclasses that own a custom upstream
     * fetch path (e.g. Maven's {@code fetchVerifyAndCache} which streams
     * the body through {@code ProxyCacheWriter} rather than reusing
     * {@link #fetchAndCache}). Concurrent callers for the same {@code key}
     * collapse: the first caller becomes the leader and runs
     * {@code leaderFetch}; followers park on the leader's gate and
     * then run {@code followerLookup} which is expected to hit the
     * now-warm cache.
     *
     * <p>The leader receives a {@link CompletableFuture} which it MUST
     * complete when the cache is fully committed (not when the response
     * future resolves — for stream-through caches the response carries
     * a not-yet-drained body, so followers waiting on the response
     * future would re-fire upstream against a still-empty cache). For
     * adapters that commit synchronously inside their leader fetch, the
     * caller can complete the gate via {@code .whenComplete} on the
     * response future; for adapters with a streaming commit (Maven's
     * {@code streamThroughAndCommit}) the leader hooks the gate to the
     * artifact's {@code verificationOutcome}.</p>
     *
     * <p>On leader failure (exception or non-2xx) the gate still
     * completes; followers run {@code followerLookup} against a cold
     * cache — same as the no-dedup path, at the cost of a small parking
     * delay.</p>
     *
     * @param key Cache key used as the per-flight identifier.
     * @param leaderFetch Function invoked exactly once per flight. The
     *     argument is the leader-gate future the implementation must
     *     complete when the cache write is fully durable. Returns the
     *     {@link Response} the leader observed.
     * @param followerLookup Supplier invoked for every follower after
     *     the leader completes its gate. Typically re-enters the cache
     *     lookup flow so the warm cache serves the response without
     *     firing upstream again.
     * @return Response — the leader's response for the leader, the
     *     follower-lookup's response for followers.
     * @since 2.2.0 (M4: extends Finding #2 coalescing into adapter-
     *     specific upstream fetch paths).
     */
    protected final CompletableFuture<Response> coalesceUpstream(
        final Key key,
        final java.util.function.Function<
            CompletableFuture<Void>, CompletableFuture<Response>> leaderFetch,
        final java.util.function.Supplier<CompletableFuture<Response>> followerLookup
    ) {
        final boolean[] isLeader = {false};
        final CompletableFuture<Void> leaderGate = new CompletableFuture<>();
        final CompletableFuture<Void> gate = this.singleFlight.load(key, () -> {
            isLeader[0] = true;
            return leaderGate;
        });
        if (isLeader[0]) {
            // The leader's response future typically resolves BEFORE the
            // cache write commits (stream-through pattern: body is still
            // being teed to the temp file). On a 2xx leader response the
            // adapter wires {@code leaderGate} to the cache-durability
            // signal (e.g. {@code StreamedArtifact.verificationOutcome})
            // so followers retry against a warm cache. For every other
            // terminal state — exception OR non-2xx Response — the cache
            // was not populated; release followers eagerly so they retry
            // against the (still-cold) cache rather than parking on a
            // gate the leader will never close. Without this, the
            // adapter's {@code Err} / {@code mapUpstreamStatus} branches
            // (which return a Response with {@code e == null}) leak the
            // gate and every follower hits its inbound request timeout.
            return leaderFetch.apply(leaderGate)
                .whenComplete((r, e) -> {
                    final boolean leaderFailed =
                        e != null || (r != null && !r.status().success());
                    if (leaderFailed && !leaderGate.isDone()) {
                        leaderGate.complete(null);
                    }
                });
        }
        return gate.exceptionally(err -> null).thenCompose(ignored -> followerLookup.get());
    }

    /**
     * Streaming cache-write helper for adapters that have no upstream
     * sidecar files (npm, pypi, composer, go, …). Fetches the primary,
     * tees bytes through {@link ProxyCacheWriter#streamThroughAndCommit}
     * to both the client and storage in one pass, wires the
     * single-flight leader gate to the verification outcome, and
     * returns a {@link Response} the caller passes directly to the
     * response builder. T-P04 of {@code analysis/plan/v2/IMPLEMENTATION.md},
     * closing the universal-tee half of gap G7.
     *
     * <p>Compared with the legacy
     * {@code BaseCachedProxySlice.cacheResponse} path, this method
     * does NOT buffer the body to a temp file before serving — the
     * client gets the first byte at upstream TTFB + a few ms, not
     * after the storage write completes. The single-flight gate
     * resolves when the cache write is durable, so followers re-enter
     * the cache lookup against a warm cache.
     *
     * <p>The helper does NOT handle metadata, sidecars, or event
     * enqueue. Adapters that need those wire them via the existing
     * {@link #generateSidecars}, {@link #buildArtifactEvent}, and
     * {@link #digestAlgorithms} hooks <em>plus</em> their own
     * post-stream wiring; the primary write itself is enough for
     * 90 % of the cold-walk latency gain.
     *
     * <p><b>Storage requirement.</b> The helper requires
     * {@link Storage} to be wired (the constructor sets
     * {@link #teeCacheWriter} from it). Adapters without storage
     * still use {@link #fetchDirect} via the {@code response()}
     * dispatch.
     *
     * @param line        Request line forwarded to the upstream.
     * @param headers     Inbound headers; the helper applies
     *                    {@link #upstreamHeaders} before forwarding.
     * @param key         Cache key for the primary artifact.
     * @param leaderGate  Single-flight leader gate; completed when
     *                    the cache write is durable so followers can
     *                    proceed against the warm cache.
     * @return Response carrying the tee'd body. Non-2xx upstream
     *         responses are propagated via {@link #handleNonSuccess}
     *         and {@link #handle404}; exceptions surface as 502.
     * @since 2.2.0
     */
    protected final CompletableFuture<Response> streamingCacheWrite(
        final RequestLine line,
        final Headers headers,
        final Key key,
        final CompletableFuture<Void> leaderGate
    ) {
        if (this.teeCacheWriter == null) {
            throw new IllegalStateException(
                "streamingCacheWrite called without storage configured for repo "
                    + this.repoName
            );
        }
        final String owner = new Login(headers).getValue();
        final long startTime = System.currentTimeMillis();
        return this.client.response(line, this.upstreamHeaders(headers), Content.EMPTY)
            .thenCompose(resp -> {
                final long duration = System.currentTimeMillis() - startTime;
                final int code = resp.status().code();
                if (code == 404) {
                    RequestReasons.instance().note(headers, RequestReasons.upstream(code));
                    return this.handle404(resp, key, duration).thenApply(signal -> {
                        if (!leaderGate.isDone()) {
                            leaderGate.complete(null);
                        }
                        return ResponseBuilder.notFound().build();
                    });
                }
                if (!resp.status().success()) {
                    return this.handleNonSuccess(resp, duration, key, line, headers).thenApply(r -> {
                        if (!leaderGate.isDone()) {
                            leaderGate.complete(null);
                        }
                        return r;
                    });
                }
                this.recordProxyMetric("success", duration);
                final String upstreamUri = new UpstreamUrl(this.upstreamUrl).of(line.uri().getPath());
                final com.auto1.pantera.http.context.RequestContext ctx =
                    new com.auto1.pantera.http.context.RequestContext(
                        org.apache.logging.log4j.ThreadContext.get("trace.id"),
                        null,
                        this.repoName,
                        line.uri().getPath()
                    );
                return this.teeCacheWriter.streamThroughAndCommit(
                    key, upstreamUri, resp.body().size(), resp.body(),
                    java.util.Map.of(),
                    null, ctx
                ).toCompletableFuture().thenApply(result -> {
                    if (result instanceof com.auto1.pantera.http.fault.Result.Err) {
                        if (!leaderGate.isDone()) {
                            leaderGate.complete(null);
                        }
                        return ResponseBuilder.badGateway()
                            .textBody("Upstream temporarily unavailable")
                            .build();
                    }
                    @SuppressWarnings("unchecked")
                    final ProxyCacheWriter.StreamedArtifact artifact =
                        ((com.auto1.pantera.http.fault.Result.Ok<ProxyCacheWriter.StreamedArtifact>)
                            result).value();
                    artifact.verificationOutcome().whenComplete((outcome, vErr) -> {
                        if (!leaderGate.isDone()) {
                            leaderGate.complete(null);
                        }
                        if (vErr == null
                            && outcome instanceof com.auto1.pantera.http.fault.Result.Ok) {
                            this.enqueueEvent(
                                key, resp.headers(),
                                artifact.body().size().orElse(0L), owner
                            );
                        }
                    });
                    return this.postProcess(
                        ResponseBuilder.ok()
                            .headers(stripContentEncoding(resp.headers()))
                            .body(artifact.body())
                            .build(),
                        line
                    );
                });
            })
            .exceptionally(error -> {
                if (!leaderGate.isDone()) {
                    leaderGate.complete(null);
                }
                final long duration = System.currentTimeMillis() - startTime;
                this.trackUpstreamFailure(error);
                this.recordProxyMetric("exception", duration);
                new ServerErrorLog(this.logger(), "proxy_upstream", headers)
                    .repository(this.repoName)
                    .path(line.uri().getPath())
                    .upstream(new UpstreamUrl(this.upstreamUrl).of(line.uri().getPath()))
                    .status(RsStatus.BAD_GATEWAY.code())
                    .failure(error)
                    .warnUnlessExpected("Streaming cache write failed after " + duration + " ms");
                return ResponseBuilder.badGateway()
                    .textBody("Upstream temporarily unavailable")
                    .build();
            });
    }

    /**
     * The leader's body of {@link #fetchAndCache}: fires the upstream
     * call, handles all status branches, caches success. Identical
     * behaviour to the pre-2026-05 placement except for the move into a
     * helper so the gate management above stays readable.
     */
    private CompletableFuture<Response> fetchAndCacheLeader(
        final RequestLine line,
        final Key key,
        final Headers headers,
        final CachedArtifactMetadataStore store
    ) {
        final String owner = new Login(headers).getValue();
        final long startTime = System.currentTimeMillis();
        return this.client.response(line, this.upstreamHeaders(headers), Content.EMPTY)
            .thenCompose(resp -> {
                final long duration = System.currentTimeMillis() - startTime;
                if (resp.status().code() == 404) {
                    RequestReasons.instance().note(headers, RequestReasons.upstream(404));
                    return this.handle404(resp, key, duration)
                        .thenCompose(signal ->
                            this.signalToResponse(signal, line, key, store, headers, null));
                }
                if (!resp.status().success()) {
                    return this.handleNonSuccess(resp, duration, key, line, headers);
                }
                this.recordProxyMetric("success", duration);
                if (RequestTrace.instance().traced(headers)) {
                    // A Troubleshoot replay: the upstream has the file. It
                    // is answered, not stored, and no event is written.
                    return resp.body().asBytesFuture()
                        .thenApply(ignored -> BaseCachedProxySlice.notStored());
                }
                // The cache-write signal is passed through: a failed write
                // used to be mapped to SUCCESS, so the follow-up cache read
                // missed and the client got a 404 for an artifact the
                // upstream had just served.
                final java.util.concurrent.atomic.AtomicReference<Throwable> failure =
                    new java.util.concurrent.atomic.AtomicReference<>();
                return this.cacheResponse(resp, key, owner, store, headers, failure)
                    .thenCompose(signal ->
                        this.signalToResponse(
                            signal, line, key, store, headers, failure.get()
                        ));
            })
            .handle((resp, error) -> {
                if (error != null) {
                    final long duration = System.currentTimeMillis() - startTime;
                    this.trackUpstreamFailure(error);
                    this.recordProxyMetric("exception", duration);
                    return this.staleOrUnavailable(
                        key, line,
                        new ServerErrorLog(this.logger(), "proxy_upstream", headers)
                            .upstream(new UpstreamUrl(this.upstreamUrl).of(line.uri().getPath()))
                            .failure(error),
                        true,
                        "Upstream request failed with exception after " + duration + " ms"
                    );
                }
                return CompletableFuture.completedFuture(resp);
            })
            .thenCompose(future -> future);
    }

    /**
     * Convert a dedup signal into an HTTP response.
     */
    private CompletableFuture<Response> signalToResponse(
        final FetchSignal signal,
        final RequestLine line,
        final Key key,
        final CachedArtifactMetadataStore store,
        final Headers headers,
        final Throwable failure
    ) {
        switch (signal) {
            case SUCCESS:
                // Read from cache (populated by the winning fetch)
                return this.cache.load(key, Remote.EMPTY, CacheControl.Standard.ALWAYS)
                    .thenCompose(cached -> {
                        if (cached.isPresent()) {
                            return store.load(key).thenApply(meta -> {
                                final ResponseBuilder builder = ResponseBuilder.ok()
                                    .body(cached.get());
                                meta.ifPresent(m -> builder.headers(stripContentEncoding(m.headers())));
                                return this.postProcess(builder.build(), line);
                            });
                        }
                        return CompletableFuture.completedFuture(
                            ResponseBuilder.notFound().build()
                        );
                    }).toCompletableFuture();
            case NOT_FOUND:
                return CompletableFuture.completedFuture(
                    ResponseBuilder.notFound().build()
                );
            case ERROR:
            default:
                // Coalescer fetch failed and stale cache unavailable → 503.
                // Previously this path emitted 503 silently (zero app-layer
                // log, only the access log). Pair the response with a
                // structured WARN so operators can distinguish this failure
                // mode from other 503 sources (circuit-breaker fast-fail,
                // RepoBulkhead overload, raw upstream passthrough).
                // The upstream answered 200 but its body could not be cached:
                // cacheResponse logged the throwable (one stack trace); this
                // record carries the answered status and the cause category,
                // classified from that throwable (a body that broke mid-stream
                // is connection_closed / read_timeout, a local disk failure
                // io_error).
                return this.staleOrUnavailable(
                    key, line,
                    new ServerErrorLog(this.logger(), "proxy_fetch_coalesced_error", headers)
                        .upstream(new UpstreamUrl(this.upstreamUrl).of(line.uri().getPath()))
                        .reason(
                            failure == null ? "cache_write_failed"
                                : new com.auto1.pantera.http.log.FailureCause(failure).reason()
                        ),
                    false,
                    "Upstream artifact could not be cached"
                );
        }
    }

    /**
     * Cache a successful upstream response using NIO temp file streaming.
     * Streams body to a temp file while computing digests incrementally,
     * then saves from temp file to cache. Never buffers the full artifact on heap.
     */
    private CompletableFuture<FetchSignal> cacheResponse(
        final Response resp,
        final Key key,
        final String owner,
        final CachedArtifactMetadataStore store,
        final Headers headers,
        final java.util.concurrent.atomic.AtomicReference<Throwable> failure
    ) {
        final Path tempFile;
        final FileChannel channel; // NOPMD CloseResource - closed by Subscriber.onComplete/onError below; lifecycle owned by streaming subscriber
        try {
            tempFile = Files.createTempFile("pantera-cache-", ".tmp");
            tempFile.toFile().deleteOnExit();
            channel = FileChannel.open(
                tempFile,
                StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING
            );
        } catch (final IOException ex) {
            failure.set(ex);
            // The upstream body is never subscribed now: release it.
            resp.body().subscribe(new org.reactivestreams.Subscriber<>() {
                @Override
                public void onSubscribe(final org.reactivestreams.Subscription sub) {
                    sub.request(Long.MAX_VALUE);
                }

                @Override
                public void onNext(final ByteBuffer item) {
                    // discard
                }

                @Override
                public void onError(final Throwable err) {
                    // drain failures are not actionable
                }

                @Override
                public void onComplete() {
                    // drained
                }
            });
            EcsLogger.warn("com.auto1.pantera." + this.repoType)
                .message("Failed to create temp file for cache streaming")
                .eventCategory("web")
                .eventAction("proxy_cache")
                .eventOutcome("failure")
                .field("event.reason", "storage_unavailable")
                .field("repository.name", this.repoName)
                .field("file.path", key.string())
                .requestContext(headers)
                .error(ex)
                .field("log.source", "application")
                .log();
            return CompletableFuture.completedFuture(
                FetchSignal.ERROR
            );
        }
        final Map<String, MessageDigest> digests =
            DigestComputer.createDigests(this.digestAlgorithms());
        final AtomicLong totalSize = new AtomicLong(0);
        final CompletableFuture<Void> streamDone = new CompletableFuture<>();
        resp.body().subscribe(new org.reactivestreams.Subscriber<>() {
            private org.reactivestreams.Subscription sub;

            @Override
            public void onSubscribe(final org.reactivestreams.Subscription subscription) {
                this.sub = subscription;
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(final ByteBuffer buf) {
                try {
                    final int nbytes = buf.remaining();
                    DigestComputer.updateDigests(digests, buf);
                    final ByteBuffer copy = buf.asReadOnlyBuffer();
                    while (copy.hasRemaining()) {
                        channel.write(copy);
                    }
                    totalSize.addAndGet(nbytes);
                } catch (final IOException ex) {
                    this.sub.cancel();
                    streamDone.completeExceptionally(ex);
                }
            }

            @Override
            public void onError(final Throwable throwable) {
                closeChannelQuietly(channel);
                deleteTempQuietly(tempFile);
                streamDone.completeExceptionally(throwable);
            }

            @Override
            public void onComplete() {
                try {
                    // Intentionally NO fsync (channel.force). The cache is a
                    // regenerable mirror of upstream — if a crash leaves the
                    // temp file unflushed we'll refetch on the next miss.
                    // fsync per primary added 5-10s wall on macOS APFS to a
                    // 500-artifact cold mvn walk (Phase 7 acceptance bench
                    // debug, 2026-05).
                    channel.close();
                    streamDone.complete(null);
                } catch (final IOException ex) {
                    closeChannelQuietly(channel);
                    streamDone.completeExceptionally(ex);
                }
            }
        });
        return streamDone.thenCompose(v -> {
            final Map<String, String> digestResults =
                DigestComputer.finalizeDigests(digests);
            final long size = totalSize.get();
            return this.saveFromTempFile(key, tempFile, size)
                .thenCompose(loaded -> {
                    final Map<String, String> digestsCopy =
                        new java.util.HashMap<>(digestResults);
                    final CachedArtifactMetadataStore.ComputedDigests computed =
                        new CachedArtifactMetadataStore.ComputedDigests(
                            size, digestsCopy
                        );
                    return store.save(key, stripContentEncoding(resp.headers()), computed);
                }).thenCompose(savedHeaders -> {
                    final List<SidecarFile> sidecars =
                        this.generateSidecars(key.string(), digestResults);
                    if (sidecars.isEmpty()) {
                        return CompletableFuture.completedFuture(
                            (Void) null
                        );
                    }
                    final CompletableFuture<?>[] writes;
                    if (this.storage.isPresent()) {
                        // Save sidecars directly to storage (avoids lazy tee-content)
                        writes = sidecars.stream()
                            .map(sc -> this.storage.get().save(
                                new Key.From(sc.path()),
                                new Content.From(sc.content())
                            ))
                            .toArray(CompletableFuture[]::new);
                    } else {
                        writes = sidecars.stream()
                            .map(sc -> this.cache.load(
                                new Key.From(sc.path()),
                                () -> CompletableFuture.completedFuture(
                                    Optional.of(new Content.From(sc.content()))
                                ),
                                CacheControl.Standard.ALWAYS
                            ))
                            .toArray(CompletableFuture[]::new);
                    }
                    return CompletableFuture.allOf(writes);
                }).thenApply(ignored -> {
                    this.enqueueEvent(key, resp.headers(), size, owner);
                    // Fire onCacheWrite BEFORE deleting the temp file: the
                    // CacheWriteEvent.bytesOnDisk() must still be a valid
                    // path at the moment the consumer receives it. Mirrors
                    // ProxyCacheWriter.commit() ordering (Task 11).
                    this.fireOnCacheWrite(key, tempFile, size);
                    deleteTempQuietly(tempFile);
                    return FetchSignal.SUCCESS;
                });
        }).exceptionally(err -> {
            deleteTempQuietly(tempFile);
            failure.set(err);
            EcsLogger.warn("com.auto1.pantera." + this.repoType)
                .message("Failed to cache upstream response")
                .eventCategory("web")
                .eventAction("proxy_cache")
                .eventOutcome("failure")
                .field("event.reason", new com.auto1.pantera.http.log.FailureCause(err).reason())
                .field("repository.name", this.repoName)
                .field("file.path", key.string())
                .requestContext(headers)
                .error(err)
                .field("log.source", "application")
                .log();
            return FetchSignal.ERROR;
        });
    }

    /**
     * Save content to cache from a temp file using NIO streaming.
     * Saves directly to storage to avoid FromStorageCache's lazy tee-content
     * which requires the returned Content to be consumed for the save to happen.
     * @param key Cache key
     * @param tempFile Temp file with content
     * @param size File size in bytes
     * @return Save future
     */
    private CompletableFuture<?> saveFromTempFile(
        final Key key, final Path tempFile, final long size
    ) {
        // The storage writer asks its source for more chunks while it still
        // has writes queued, so the source is asked again after it completed.
        // ProxyCacheWriter's file content ignores such a late request; reading
        // the closed file there failed the save of any artifact larger than a
        // few chunks.
        final Content content = ProxyCacheWriter.streamingFileContent(tempFile, size);
        if (this.storage.isPresent()) {
            return this.storage.get().save(key, content);
        }
        // Fallback: use cache.load (non-storage-backed mode)
        return this.cache.load(
            key,
            () -> CompletableFuture.completedFuture(Optional.of(content)),
            CacheControl.Standard.ALWAYS
        ).toCompletableFuture();
    }

    /**
     * Close a FileChannel quietly.
     * @param channel Channel to close
     */
    private static void closeChannelQuietly(final FileChannel channel) {
        try {
            if (channel.isOpen()) {
                channel.close();
            }
        } catch (final IOException ex) {
            EcsLogger.debug("com.auto1.pantera.http.cache")
                .message("Failed to close file channel")
                .error(ex)
                .field("log.source", "application")
                .log();
        }
    }

    /**
     * Delete a temp file quietly.
     * @param path Temp file to delete
     */
    private static void deleteTempQuietly(final Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (final IOException ex) {
            EcsLogger.debug("com.auto1.pantera.http.cache")
                .message("Failed to delete temp file")
                .error(ex)
                .field("log.source", "application")
                .log();
        }
    }

    /**
     * Fetch directly from upstream without caching (non-cacheable paths).
     */
    private CompletableFuture<Response> fetchDirect(
        final RequestLine line, final Key key,
        final Headers incomingHeaders, final String owner
    ) {
        final long startTime = System.currentTimeMillis();
        return this.client.response(line, this.upstreamHeaders(incomingHeaders), Content.EMPTY)
            .thenCompose(resp -> {
                final long duration = System.currentTimeMillis() - startTime;
                if (!resp.status().success()) {
                    final int code = resp.status().code();
                    if (code == 404) {
                        RequestReasons.instance()
                            .note(incomingHeaders, RequestReasons.upstream(code));
                        this.recordProxyMetric("not_found", duration);
                        // Single drain of the single-subscriber upstream body:
                        // seed the negative cache AND build the 404 response from
                        // ONE subscription (mirrors handle404). A second
                        // asBytesFuture() re-subscribes JettyContentSourcePublisher
                        // and throws IllegalStateException, which the exceptionally
                        // funnel collapses into a 502 for every uncacheable-path 404
                        // (directory listings, Gradle/Ivy version ranges).
                        return resp.body().asBytesFuture().thenApply(bytes -> {
                            if (this.negativeCache != null
                                && !this.isChecksumSidecar(key.string())) {
                                this.negativeCache.cacheNotFound(
                                    this.negKey(line.uri().getPath()));
                            }
                            return ResponseBuilder.notFound().build();
                        });
                    }
                    if (code >= 500) {
                        this.trackUpstreamFailure(
                            new RuntimeException("HTTP " + code)
                        );
                        this.recordProxyMetric("error", duration);
                        new ServerErrorLog(this.logger(), "proxy_upstream", incomingHeaders)
                            .repository(this.repoName)
                            .path(line.uri().getPath())
                            .upstream(new UpstreamUrl(this.upstreamUrl).of(line.uri().getPath()))
                            .status(RsStatus.SERVICE_UNAVAILABLE.code())
                            .reason(upstreamReason(resp, code))
                            .warnUnlessExpected("Upstream answered " + code + " for an uncacheable path");
                        return resp.body().asBytesFuture()
                            .thenApply(bytes -> ResponseBuilder.unavailable()
                                .textBody("Upstream temporarily unavailable")
                                .build());
                    }
                    // 4xx (non-404): propagate verbatim — preserves 429
                    // status + Retry-After, 403 auth signal, 410 Gone, etc.
                    // Crucially does not write NegativeCache for these.
                    RequestReasons.instance()
                        .note(incomingHeaders, RequestReasons.upstream(code));
                    this.recordProxyMetric("client_error", duration);
                    return CompletableFuture.completedFuture(resp);
                }
                this.recordProxyMetric("success", duration);
                this.enqueueEvent(key, resp.headers(), -1, owner);
                return CompletableFuture.completedFuture(
                    this.postProcess(
                        ResponseBuilder.ok()
                            .headers(stripContentEncoding(resp.headers()))
                            .body(resp.body())
                            .build(),
                        line
                    )
                );
            })
            .exceptionally(error -> {
                final long duration = System.currentTimeMillis() - startTime;
                this.trackUpstreamFailure(error);
                this.recordProxyMetric("exception", duration);
                new ServerErrorLog(this.logger(), "proxy_upstream", incomingHeaders)
                    .repository(this.repoName)
                    .path(line.uri().getPath())
                    .upstream(new UpstreamUrl(this.upstreamUrl).of(line.uri().getPath()))
                    .status(RsStatus.SERVICE_UNAVAILABLE.code())
                    .failure(error)
                    .warnUnlessExpected("Direct upstream request failed with exception after "
                        + duration + " ms");
                return ResponseBuilder.unavailable()
                    .textBody("Upstream error")
                    .build();
            });
    }

    private CompletableFuture<FetchSignal> handle404(
        final Response resp, final Key key, final long duration
    ) {
        this.recordProxyMetric("not_found", duration);
        return resp.body().asBytesFuture().thenApply(bytes -> {
            if (this.negativeCache != null && !this.isChecksumSidecar(key.string())) {
                this.negativeCache.cacheNotFound(this.negKey(key.string()));
            }
            return FetchSignal.NOT_FOUND;
        });
    }

    /**
     * Build a structured negative-cache key for a request path. Stores the
     * path as artifactName with empty version — sufficient for uniqueness
     * and gives operators meaningful scope/repoType columns in the admin UI.
     */
    private NegativeCacheKey negKey(final String path) {
        return NegativeCacheKey.forFile(this.repoName, this.repoType, path);
    }

    /**
     * Handle a non-success upstream response (4xx other than 404, or 5xx).
     * 404 has its own dedicated path via {@link #handle404}.
     *
     * <p>Behavior:
     * <ul>
     *   <li><b>5xx</b>: record upstream failure, drain upstream body to release the
     *       connection, then try stale-if-revalidate or return 503. Upstream body
     *       is not propagated (operators want a clean Pantera message, not the
     *       upstream's error page).</li>
     *   <li><b>4xx (non-404)</b>: propagate the upstream response verbatim —
     *       status, headers (including {@code Retry-After} on 429), and body.
     *       This covers 401, 403, 410, 429, etc. Crucially, the response is
     *       <em>not</em> written to {@link NegativeCache}: only true 404 belongs
     *       there. A transient 429 from upstream must not poison the cache for
     *       the 24h negative-cache TTL.</li>
     * </ul>
     */
    private CompletableFuture<Response> handleNonSuccess(
        final Response resp, final long duration, final Key key,
        final RequestLine line, final Headers headers
    ) {
        final int code = resp.status().code();
        if (code >= 500) {
            this.trackUpstreamFailure(
                new RuntimeException("HTTP " + code)
            );
            this.recordProxyMetric("error", duration);
            final String reason = upstreamReason(resp, code);
            return resp.body().asBytesFuture().thenCompose(ignored ->
                this.staleOrUnavailable(
                    key, line,
                    new ServerErrorLog(this.logger(), "proxy_upstream", headers)
                        .upstream(new UpstreamUrl(this.upstreamUrl).of(line.uri().getPath()))
                        .reason(reason),
                    false,
                    "Upstream answered " + code
                )
            );
        }
        RequestReasons.instance().note(headers, RequestReasons.upstream(code));
        this.recordProxyMetric("client_error", duration);
        return CompletableFuture.completedFuture(resp);
    }

    /**
     * Upstream failed: serve stale cached bytes when allowed, else 503. The
     * 503 is logged with its cause ({@code cause} — upstream status or
     * throwable); a stale serve is logged by {@link #tryServeStale}, and a
     * throwable that a stale serve absorbed is still logged here
     * ({@code failed}). A failing stale lookup (metadata store, storage)
     * still answers 503 and still logs the upstream cause, once.
     *
     * @param key Cache key
     * @param line Request line
     * @param cause Pre-filled cause record (reason / failure / upstream)
     * @param failed Whether {@code cause} carries a throwable
     * @param message What failed
     * @return Stale 200 or 503
     */
    private CompletableFuture<Response> staleOrUnavailable(
        final Key key, final RequestLine line,
        final ServerErrorLog cause, final boolean failed, final String message
    ) {
        final Supplier<Response> unavailable = () -> ResponseBuilder.unavailable()
            .textBody("Upstream temporarily unavailable")
            .build();
        CompletableFuture<Response> stale;
        try {
            stale = this.tryServeStale(
                key, () -> CompletableFuture.completedFuture(unavailable.get())
            );
        } catch (final RuntimeException ex) {
            stale = CompletableFuture.failedFuture(ex);
        }
        return stale.handle((resp, lookupErr) -> {
            cause.repository(this.repoName).path(line.uri().getPath());
            final Response answer;
            if (lookupErr != null) {
                // The stale lookup itself failed (metadata store / storage):
                // still answer 503 and still log the UPSTREAM cause — the
                // lookup failure is secondary and named in the message.
                answer = unavailable.get();
                cause.status(answer.status().code()).warn(
                    message + "; stale-copy lookup also failed: "
                        + new com.auto1.pantera.http.log.FailureCause(lookupErr).root()
                );
            } else if (resp.status().serverError()) {
                answer = resp;
                cause.status(resp.status().code()).warnUnlessExpected(message);
            } else {
                answer = resp;
                if (failed) {
                    cause.warn(message + "; served stale cached copy");
                }
            }
            return answer;
        });
    }

    /**
     * {@code event.reason} for an upstream 5xx answer: {@code circuit_open}
     * for the outbound breaker's fast-fail, else the upstream status.
     */
    private static String upstreamReason(final Response resp, final int code) {
        if (!resp.headers().values(UpstreamCircuitOpenException.HEADER).isEmpty()) {
            return "circuit_open";
        }
        return "upstream_status_" + code;
    }

    /**
     * Logger name of this proxy's application records.
     */
    private String logger() {
        return "com.auto1.pantera." + this.repoType;
    }

    /**
     * Try to serve stale cached bytes when upstream has failed.
     *
     * <p>If {@link ProxyCacheConfig#staleWhileRevalidateEnabled()} is true AND
     * the backing storage contains bytes for {@code key}, returns a 200 response
     * from storage with the {@code X-Pantera-Stale: true} header set.
     *
     * <p>Note on {@code staleMaxAge}: the backing {@link Storage} API (as implemented
     * by {@code InMemoryStorage} and {@code FileStorage}) does not guarantee that
     * {@code Meta.OP_UPDATED_AT} is populated. Age-based expiry is therefore not enforced
     * here; operators should rely on cache-layer TTL or eviction policies instead.
     *
     * @param key Cache key for the artifact
     * @param fallback Supplier of the original error response (used when stale is unavailable)
     * @return Future response — either stale 200 or the original error
     */
    private CompletableFuture<Response> tryServeStale(
        final Key key,
        final Supplier<CompletableFuture<Response>> fallback
    ) {
        if (!this.config.staleWhileRevalidateEnabled() || this.storage.isEmpty()) {
            return fallback.get();
        }
        if (this.metadataStore.isPresent()) {
            return this.metadataStore.get().load(key).thenCompose(metaOpt -> {
                if (metaOpt.isEmpty()) {
                    return this.serveStaleFromStorage(key, fallback);
                }
                final CachedArtifactMetadataStore.Metadata meta = metaOpt.get();
                final Duration age = Duration.between(meta.savedAt(), Instant.now());
                if (age.compareTo(this.config.staleMaxAge()) > 0) {
                    EcsLogger.warn("com.auto1.pantera." + this.repoType)
                        .message("Stale artifact too old, refusing to serve"
                            + " (age_seconds=" + age.getSeconds()
                            + ", max_age_seconds=" + this.config.staleMaxAge().getSeconds() + ")")
                        .eventCategory("network")
                        .eventAction("stale_too_old")
                        .eventOutcome("failure")
                        .field("repository.name", this.repoName)
                        .field("url.path", key.string())
                        .field("log.source", "application")
                        .log();
                    return fallback.get();
                }
                return this.serveStaleFromStorageWithAge(key, fallback, age);
            });
        }
        return this.serveStaleFromStorage(key, fallback);
    }

    private CompletableFuture<Response> serveStaleFromStorage(
        final Key key,
        final Supplier<CompletableFuture<Response>> fallback
    ) {
        final Storage store = this.storage.get();
        return store.exists(key).thenCompose(exists -> {
            if (!exists) {
                return fallback.get();
            }
            return serveStaleFromStorageWithAge(key, fallback, null);
        });
    }

    private CompletableFuture<Response> serveStaleFromStorageWithAge(
        final Key key,
        final Supplier<CompletableFuture<Response>> fallback,
        final Duration age
    ) {
        final Storage store = this.storage.get();
        return store.value(key)
            .thenApply(content -> {
                EcsLogger.warn("com.auto1.pantera." + this.repoType)
                    .message("Upstream failed, serving stale cached artifact")
                    .eventCategory("network")
                    .eventAction("stale_serve")
                    .eventOutcome("success")
                    .field("repository.name", this.repoName)
                    .field("url.path", key.string())
                    .field("log.source", "application")
                    .log();
                final ResponseBuilder builder = ResponseBuilder.ok()
                    .header("X-Pantera-Stale", "true");
                if (age != null) {
                    builder.header("Age", String.valueOf(age.getSeconds()));
                }
                return builder.body(content).build();
            })
            .exceptionallyCompose(err -> {
                EcsLogger.warn("com.auto1.pantera." + this.repoType)
                    .message("Failed to read stale artifact from storage")
                    .eventCategory("web")
                    .eventAction("stale_serve")
                    .eventOutcome("failure")
                    .field("repository.name", this.repoName)
                    .field("url.path", key.string())
                    .error(err)
                    .field("log.source", "application")
                    .log();
                return fallback.get();
            });
    }

    private CompletableFuture<Response> serveChecksumFromStorage(
        final RequestLine line, final Key key,
        final Headers incomingHeaders, final String owner
    ) {
        return this.cache.load(key, Remote.EMPTY, CacheControl.Standard.ALWAYS)
            .thenCompose(cached -> {
                if (cached.isPresent()) {
                    return CompletableFuture.completedFuture(
                        ResponseBuilder.ok()
                            .header("Content-Type", "text/plain")
                            .body(cached.get())
                            .build()
                    );
                }
                return this.fetchDirect(line, key, incomingHeaders, owner)
                    .thenCompose(resp -> this.keepChecksum(key, resp));
            }).toCompletableFuture();
    }

    /**
     * Store a checksum file the upstream just answered. A checksum file
     * that is not in the storage (the artifact was stored before checksums
     * were kept, or is not cached at all and a client only asks for its
     * checksum to see whether its own copy is current) sent every request
     * for it to the upstream: a build of nothing but cached artifacts
     * still failed when the upstream was down. It is now fetched once.
     *
     * <p>Storing it writes one small file and nothing else: a checksum path
     * produces no artifact event, so the search index gets no row for it,
     * and the artifact's own fetch later overwrites it with the checksums
     * verified against the artifact.</p>
     *
     * @param key Key of the checksum file
     * @param resp Answer of the upstream
     * @return The answer, with a body that can still be read
     */
    private CompletableFuture<Response> keepChecksum(final Key key, final Response resp) {
        final String path = key.string();
        if (!resp.status().success() || this.storage.isEmpty()
            || BaseCachedProxySlice.declaredLength(resp) > BaseCachedProxySlice.CHECKSUM_LIMIT) {
            return CompletableFuture.completedFuture(resp);
        }
        final Storage store = this.storage.get();
        return resp.body().asBytesFuture().thenCompose(
            bytes -> {
                final Response answer = new Response(
                    resp.status(), resp.headers(), new Content.From(bytes)
                );
                if (bytes.length == 0 || bytes.length > BaseCachedProxySlice.CHECKSUM_LIMIT) {
                    return CompletableFuture.completedFuture(answer);
                }
                return store.save(key, new Content.From(bytes))
                    .handle(
                        (ignored, err) -> {
                            if (err != null) {
                                EcsLogger.warn("com.auto1.pantera." + this.repoType)
                                    .message("Could not store the checksum file fetched"
                                        + " from the upstream; it is served and will be"
                                        + " fetched again")
                                    .eventCategory("file")
                                    .eventAction("checksum_store")
                                    .eventOutcome("failure")
                                    .field("repository.name", this.repoName)
                                    .field("url.path", path)
                                    .error(err)
                                    .field("log.source", "application")
                                    .log();
                            }
                            return answer;
                        }
                    );
            }
        );
    }

    /**
     * Length a response declares, or 0 when it declares none.
     */
    private static long declaredLength(final Response resp) {
        long length = 0L;
        final List<String> values = resp.headers().values("Content-Length");
        if (!values.isEmpty()) {
            try {
                length = Long.parseLong(values.get(0).trim());
            } catch (final NumberFormatException ignored) {
                length = 0L;
            }
        }
        return length;
    }

    private CompletableFuture<Response> handleRootPath(
        final RequestLine line, final Headers headers
    ) {
        return this.client.response(line, this.upstreamHeaders(headers), Content.EMPTY)
            .thenCompose(resp -> {
                if (resp.status().success()) {
                    return CompletableFuture.completedFuture(
                        ResponseBuilder.ok()
                            .headers(stripContentEncoding(resp.headers()))
                            .body(resp.body())
                            .build()
                    );
                }
                return resp.body().asBytesFuture()
                    .thenApply(ignored -> ResponseBuilder.notFound().build());
            });
    }

    /**
     * Invoke the configured {@link Consumer} with a fresh
     * {@link CacheWriteEvent}. Any throwable from the consumer is caught
     * and logged at WARN — it MUST NOT propagate, otherwise the cache-
     * write outcome would be tied to the consumer's correctness. Mirrors
     * the contract pinned by {@link ProxyCacheWriter#fireOnWrite}.
     *
     * @param key      Cache key of the primary artifact just written.
     * @param tempFile Filesystem path of the source bytes (alive at fire
     *                 time; deleted by the caller immediately after this
     *                 method returns).
     * @param size     Size in bytes of the primary.
     */
    private void fireOnCacheWrite(final Key key, final Path tempFile, final long size) {
        try {
            this.onCacheWrite.accept(new CacheWriteEvent(
                this.repoName, key.string(), tempFile, size, Instant.now()
            ));
        } catch (final Exception thrown) {
            EcsLogger.warn("com.auto1.pantera.http.cache")
                .message("BaseCachedProxySlice onCacheWrite callback threw: "
                    + thrown.getMessage())
                .field("repository.name", this.repoName)
                .field("url.path", key.string())
                .error(thrown)
                .field("log.source", "application")
                .log();
        }
    }

    private void enqueueEvent(
        final Key key, final Headers headers, final long size, final String owner
    ) {
        if (this.events.isEmpty()) {
            return;
        }
        try {
            final Optional<ProxyArtifactEvent> event =
                this.buildArtifactEvent(key, headers, size, owner);
            event.ifPresent(e -> {
                if (!this.events.get().offer(e)) {
                    com.auto1.pantera.metrics.EventsQueueMetrics
                        .recordDropped(this.repoName);
                }
            });
        } catch (final Throwable t) {
            EcsLogger.warn("com.auto1.pantera.http.cache")
                .message("Failed to enqueue proxy event; serve path unaffected")
                .eventCategory("process")
                .eventAction("queue_enqueue")
                .eventOutcome("failure")
                .field("repository.name", this.repoName)
                .error(t)
                .field("log.source", "application")
                .log();
        }
    }

    private void trackUpstreamFailure(final Throwable error) {
        final String errorType;
        if (error instanceof TimeoutException) {
            errorType = "timeout";
        } else if (error instanceof ConnectException) {
            errorType = "connection_refused";
        } else {
            errorType = "unknown";
        }
        this.recordMetric(() ->
            com.auto1.pantera.metrics.PanteraMetrics.instance()
                .upstreamFailure(this.repoName, this.upstreamUrl, errorType)
        );
    }

    private void recordProxyMetric(final String result, final long duration) {
        this.recordMetric(() -> {
            if (com.auto1.pantera.metrics.MicrometerMetrics.isInitialized()) {
                com.auto1.pantera.metrics.MicrometerMetrics.getInstance()
                    .recordProxyRequest(this.repoName, this.upstreamUrl, result, duration);
            }
        });
    }

    private void recordMetric(final Runnable metric) {
        try {
            if (com.auto1.pantera.metrics.PanteraMetrics.isEnabled()) {
                metric.run();
            }
        } catch (final Exception ex) {
            EcsLogger.debug("com.auto1.pantera.http.cache")
                .message("Failed to record metric")
                .error(ex)
                .field("log.source", "application")
                .log();
        }
    }

    private void logDebug(final String message, final String path) {
        EcsLogger.debug("com.auto1.pantera." + this.repoType)
            .message(message)
            .eventCategory("web")
            .eventAction("proxy_request")
            .field("repository.name", this.repoName)
            .field("url.path", path)
            .field("log.source", "application")
            .log();
    }

    /**
     * Strip {@code Content-Encoding} and {@code Content-Length} headers that indicate
     * the HTTP client already decoded the response body.
     *
     * <p>Jetty's {@code GZIPContentDecoder} (registered by default) auto-decodes gzip,
     * deflate and br response bodies but leaves the original {@code Content-Encoding}
     * header intact. Passing those headers through to callers creates a header/body
     * mismatch: the body is plain bytes while the header still claims it is compressed.
     * Any client that trusts the header will fail to inflate the body
     * ({@code Z_DATA_ERROR: zlib: incorrect header check}).
     *
     * <p>We strip {@code Content-Length} as well because it refers to the compressed
     * size, which no longer matches the decoded body length.
     *
     * @param headers Upstream response headers
     * @return Headers without Content-Encoding (gzip/deflate/br) and Content-Length
     */
    protected static Headers stripContentEncoding(final Headers headers) {
        final boolean hasDecoded = StreamSupport.stream(headers.spliterator(), false)
            .filter(h -> "content-encoding".equalsIgnoreCase(h.getKey()))
            .map(Header::getValue)
            .map(v -> v.toLowerCase(Locale.ROOT).trim())
            .anyMatch(v -> v.contains("gzip") || v.contains("deflate") || v.contains("br"));
        if (!hasDecoded) {
            return headers;
        }
        final List<Header> filtered = StreamSupport.stream(headers.spliterator(), false)
            .filter(h -> !"content-encoding".equalsIgnoreCase(h.getKey())
                && !"content-length".equalsIgnoreCase(h.getKey()))
            .collect(Collectors.toList());
        return new Headers(filtered);
    }

    /**
     * Extract Last-Modified timestamp from response headers.
     * @param headers Response headers
     * @return Optional epoch millis
     */
    protected static Optional<Long> extractLastModified(final Headers headers) {
        try {
            return StreamSupport.stream(headers.spliterator(), false)
                .filter(h -> "Last-Modified".equalsIgnoreCase(h.getKey()))
                .findFirst()
                .map(Header::getValue)
                .map(val -> Instant.from(
                    DateTimeFormatter.RFC_1123_DATE_TIME.parse(val)
                ).toEpochMilli());
        } catch (final DateTimeParseException ex) {
            EcsLogger.debug("com.auto1.pantera.http.cache")
                .message("Failed to parse Last-Modified header")
                .error(ex)
                .field("log.source", "application")
                .log();
            return Optional.empty();
        }
    }
}
