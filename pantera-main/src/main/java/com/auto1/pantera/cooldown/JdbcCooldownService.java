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
package com.auto1.pantera.cooldown;

import com.auto1.pantera.cache.CacheInvalidationPubSub;
import com.auto1.pantera.cooldown.api.BlockAlignment;
import com.auto1.pantera.cooldown.api.CooldownBlock;
import com.auto1.pantera.cooldown.api.CooldownInspector;
import com.auto1.pantera.cooldown.api.CooldownReason;
import com.auto1.pantera.cooldown.api.CooldownRequest;
import com.auto1.pantera.cooldown.api.CooldownResult;
import com.auto1.pantera.cooldown.api.CooldownService;
import com.auto1.pantera.cooldown.cache.CooldownCache;
import com.auto1.pantera.cooldown.config.CooldownCircuitBreaker;
import com.auto1.pantera.cooldown.config.CooldownSettings;
import com.auto1.pantera.cooldown.metadata.FilteredMetadataCache;
import com.auto1.pantera.cooldown.metrics.CooldownMetrics;
import com.auto1.pantera.files.FileProxySlice;
import com.auto1.pantera.http.log.EcsLogger;
import com.auto1.pantera.http.resilience.SingleFlight;
import com.auto1.pantera.publishdate.PublishDateRegistries;
import com.auto1.pantera.publishdate.PublishDateRegistry;
import com.auto1.pantera.publishdate.PublishDateUnavailable;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;


final class JdbcCooldownService implements CooldownService {

    private final CooldownSettings settings;
    private final CooldownRepository repository;
    private final Executor executor;
    private final CooldownCache cache;
    private final CooldownCircuitBreaker circuitBreaker;

    /**
     * Held while the stored blocks are brought in line with the settings.
     */
    private final Object aligning = new Object();

    /**
     * Per-repository resolvers of versions released together with a
     * manually unblocked one (docker: digests reachable from a tag).
     */
    private final CooldownLinkedVersions linked;

    /**
     * Per-key single-flight for {@link #evaluate}. Closes the
     * thundering-herd window between L1-cooldown-miss and the
     * DB lookup that follows: N concurrent callers asking about the
     * same {@link CooldownKey} share one downstream evaluation.
     *
     * <p>TTL 30 s is comfortably above the {@code inspector.releaseDate}
     * 1.7 s timeout in {@link #checkNewArtifactAndCache} and the
     * synchronous DB calls in {@link #checkExistingBlockWithTimestamp}.
     * Max 10000 distinct keys is well above any realistic per-instance
     * burst — Caffeine's LRU eviction handles overflow without
     * affecting in-flight callers.
     *
     * <p>The coalescer holds <em>in-flight work only</em>; result
     * caching is handled by the existing 3-tier {@link CooldownCache}.
     */
    private final SingleFlight<CooldownKey, CooldownResult> evaluateSingleFlight;

    /**
     * Callback invoked when a cooldown block expires or is removed,
     * to invalidate the filtered metadata cache. Without this, the
     * metadata cache continues to serve a response with the version
     * stripped out even after the block is gone.
     *
     * <p>Set via {@link #setOnBlockRemoved} after construction to
     * break the circular dependency between CooldownService and
     * CooldownMetadataService. Never null — defaults to no-op.</p>
     */
    private volatile OnBlockRemoved onBlockRemoved = OnBlockRemoved.NOOP;

    /**
     * Callback for metadata cache invalidation on block removal.
     * Called from {@link #expire} and {@link #checkExistingBlockWithTimestamp}
     * when a block is found to be expired.
     */
    @FunctionalInterface
    interface OnBlockRemoved {
        OnBlockRemoved NOOP = (repoType, repoName, artifact, version) -> { };
        void accept(String repoType, String repoName, String artifact, String version);
    }

    /**
     * Optional filtered-metadata envelope cache invalidator. When non-null,
     * every block state change (new block, unblock, bulk mark/unmark) fires
     * an invalidation so the envelope gets re-filtered on the next request
     * rather than serving a stale "0 blocked" snapshot frozen in Valkey.
     * Nullable: unit tests and the pre-2.2.0 wiring leave this as null.
     */
    private volatile FilteredMetadataCache envelopeInvalidator;

    /**
     * Optional cross-instance pub/sub for cache invalidation fan-out. When
     * non-null, every block state change broadcasts the per-version block
     * decision on {@link #CHANNEL_DECISIONS} (keyed by {@link
     * CooldownCache#blockKey}) so peers' Caffeine L1 entries drop
     * immediately rather than waiting on per-entry TTL. Envelope drops are
     * broadcast by {@link FilteredMetadataCache} itself (its invalidation
     * publisher, wired in {@code CooldownSupport}) with the exact dropped
     * keys — including every variant — so no per-key publish lives here
     * any more.
     *
     * <p>Nullable: single-instance deployments and unit tests leave this
     * as null. Self-message filtering is handled by {@code
     * CacheInvalidationPubSub} via instance UUID — no extra guard needed
     * here. The receive side calls {@link CooldownCache#invalidate(String)}
     * and {@link FilteredMetadataCache#invalidate(String)}, both of which
     * deliberately do <em>not</em> re-publish — that's the no-loop
     * guarantee for this wiring.</p>
     */
    private volatile CacheInvalidationPubSub pubsub;

    /**
     * Pub/sub channel name for cooldown decision (per-version block state)
     * invalidations. Keys are {@link CooldownCache#blockKey} outputs.
     */
    private static final String CHANNEL_DECISIONS = "cooldown-decisions";

    /**
     * Pub/sub channel name for filtered-metadata envelope invalidations.
     * Used here only for the bulk ({@code publishAll}) broadcast on
     * {@code unblockAll}; per-key envelope drops are published by
     * {@link FilteredMetadataCache} itself with the exact dropped keys.
     */
    private static final String CHANNEL_ENVELOPE = "cooldown-envelope";

    private static final String SYSTEM_ACTOR = "system";

    /**
     * Version a 2.2.20 node names every file of a file-proxy by.
     */
    private static final String FILE_PROXY_PLACEHOLDER = "latest";

    /**
     * Blocks read and changed per round of {@link #alignBlocks(String)}.
     */
    private static final int ALIGN_PAGE = 500;

    /**
     * Limits the record of a failed release-date lookup to one per
     * repository, package and minute.
     */
    private static final com.auto1.pantera.http.log.LogThrottle DATE_FAILURES =
        new com.auto1.pantera.http.log.LogThrottle(Duration.ofMinutes(1), 1024);

    JdbcCooldownService(final CooldownSettings settings, final CooldownRepository repository) {
        this(settings, repository, ForkJoinPool.commonPool(), new CooldownCache(), new CooldownCircuitBreaker());
    }

    JdbcCooldownService(
        final CooldownSettings settings,
        final CooldownRepository repository,
        final Executor executor
    ) {
        this(settings, repository, executor, new CooldownCache(), new CooldownCircuitBreaker());
    }

    JdbcCooldownService(
        final CooldownSettings settings,
        final CooldownRepository repository,
        final Executor executor,
        final CooldownCache cache
    ) {
        this(settings, repository, executor, cache, new CooldownCircuitBreaker());
    }

    JdbcCooldownService(
        final CooldownSettings settings,
        final CooldownRepository repository,
        final Executor executor,
        final CooldownCache cache,
        final CooldownCircuitBreaker circuitBreaker
    ) {
        this.settings = Objects.requireNonNull(settings);
        this.repository = Objects.requireNonNull(repository);
        this.executor = com.auto1.pantera.http.context.ContextualExecutor
            .contextualize(Objects.requireNonNull(executor));
        this.cache = Objects.requireNonNull(cache);
        this.circuitBreaker = Objects.requireNonNull(circuitBreaker);
        this.linked = CooldownLinkedVersions.instance();
        this.evaluateSingleFlight = new SingleFlight<>(
            Duration.ofSeconds(30), 10_000, this.executor
        );
    }

    /**
     * Coalescing key for {@link #evaluate}. Stable record of the
     * upstream-affecting tuple — {@code requestedAt} and
     * {@code requestedBy} deliberately excluded so concurrent callers
     * with slightly different request metadata still share the same
     * underlying evaluation.
     */
    private record CooldownKey(
        String repoType, String repoName, String artifact, String version
    ) {
        static CooldownKey of(final CooldownRequest request) {
            return new CooldownKey(
                request.repoType(), request.repoName(),
                request.artifact(), request.version()
            );
        }
    }

    /**
     * Get the cooldown cache instance.
     * Used by MetadataFilterService for cache sharing.
     * @return CooldownCache instance
     */
    public CooldownCache cache() {
        return this.cache;
    }

    /**
     * Set the callback invoked when a block is removed (expired or
     * released). The callback should invalidate the metadata cache
     * for the affected package so clients see the unblocked version
     * immediately instead of waiting for the metadata cache TTL.
     *
     * <p>Called from {@link CooldownSupport#createMetadataService}
     * after the metadata service is constructed, breaking the
     * circular dependency.</p>
     *
     * @param callback Block-removed callback
     */
    void setOnBlockRemoved(final OnBlockRemoved callback) {
        this.onBlockRemoved = callback != null ? callback : OnBlockRemoved.NOOP;
    }

    /**
     * Wire the filtered-metadata cache for envelope invalidation. Called
     * by CooldownSupport.createMetadataService after the cache instance
     * is constructed, since that happens AFTER the JdbcCooldownService
     * is built.
     *
     * @param cache Filtered-metadata cache to invalidate on block changes,
     *              or null to disable invalidation (no-op)
     */
    public void setEnvelopeInvalidator(final FilteredMetadataCache cache) {
        this.envelopeInvalidator = cache;
    }

    /**
     * Wire the cross-instance pub/sub bus for cache invalidation fan-out.
     * Called by {@code CooldownSupport.createMetadataService} when a Valkey
     * pub/sub is available. Null is well-tolerated: single-instance
     * deployments and unit tests skip this wiring and every publish becomes
     * a no-op.
     *
     * @param bus Pub/sub bus, or null to disable peer fan-out
     */
    public void setCacheInvalidationPubSub(final CacheInvalidationPubSub bus) {
        this.pubsub = bus;
    }

    /**
     * Broadcast a per-key cooldown-decisions invalidation. No-op if pub/sub
     * is unwired. Swallows any publish failure with a debug log — a Valkey
     * stutter must not break the state-change operation that triggered it.
     */
    private void publishDecisionInvalidation(
        final String repoName, final String artifact, final String version
    ) {
        final CacheInvalidationPubSub bus = this.pubsub; // NOPMD CloseResource - lifecycle owned by YamlSettings.cachePubSub (closed on shutdown); this is just a snapshot of the volatile field
        if (bus == null) {
            return;
        }
        try {
            bus.publish(CHANNEL_DECISIONS, this.cache.blockKey(repoName, artifact, version));
            EcsLogger.debug("com.auto1.pantera.cooldown")
                .message("Published cooldown-decisions invalidation")
                .eventCategory("database")
                .eventAction("pubsub_publish")
                .eventOutcome("success")
                .field("repository.name", repoName)
                .field("package.name", artifact)
                .field("package.version", version)
                .field("log.source", "application")
                .log();
        } catch (final Exception ex) {
            EcsLogger.debug("com.auto1.pantera.cooldown")
                .message("Failed to publish cooldown-decisions invalidation; peers will TTL-expire")
                .eventCategory("database")
                .eventAction("pubsub_publish")
                .eventOutcome("failure")
                .field("repository.name", repoName)
                .field("package.name", artifact)
                .field("package.version", version)
                .error(ex)
                .field("log.source", "application")
                .log();
        }
    }

    /**
     * Broadcast a bulk invalidation on both pub/sub channels. Used by
     * {@code unblockAll}; coarser than per-key but acceptable since
     * unblockAll is a rare admin op and the cooldown L1 namespace is
     * shared across repos.
     */
    private void publishBulkInvalidation() {
        final CacheInvalidationPubSub bus = this.pubsub; // NOPMD CloseResource - lifecycle owned by YamlSettings.cachePubSub (closed on shutdown); this is just a snapshot of the volatile field
        if (bus == null) {
            return;
        }
        try {
            bus.publishAll(CHANNEL_DECISIONS);
            bus.publishAll(CHANNEL_ENVELOPE);
            EcsLogger.debug("com.auto1.pantera.cooldown")
                .message("Published bulk cooldown invalidation (decisions + envelope)")
                .eventCategory("database")
                .eventAction("pubsub_publish_all")
                .eventOutcome("success")
                .field("log.source", "application")
                .log();
        } catch (final Exception ex) {
            EcsLogger.debug("com.auto1.pantera.cooldown")
                .message("Failed to publish bulk cooldown invalidation; peers will TTL-expire")
                .eventCategory("database")
                .eventAction("pubsub_publish_all")
                .eventOutcome("failure")
                .error(ex)
                .field("log.source", "application")
                .log();
        }
    }

    /**
     * Invalidate the filtered-metadata envelope for a single package.
     * Swallows exceptions and logs a WARN so that an invalidation failure
     * does not break the block-state-change operation that triggered it.
     *
     * @param repoType  Repository type (e.g. "maven-proxy")
     * @param repoName  Repository name (e.g. "central")
     * @param artifact  Package name (e.g. "com/google/guava/guava")
     */
    private void invalidateEnvelope(
        final String repoType, final String repoName, final String artifact
    ) {
        final FilteredMetadataCache cache = this.envelopeInvalidator;
        if (cache != null) {
            try {
                cache.invalidate(repoType, repoName, artifact);
            } catch (final Exception ex) {
                EcsLogger.warn("com.auto1.pantera.cooldown")
                    .message("Envelope invalidation failed; will expire via TTL")
                    .eventCategory("database")
                    .eventAction("envelope_invalidate")
                    .eventOutcome("failure")
                    .field("repository.type", repoType)
                    .field("repository.name", repoName)
                    .field("package.name", artifact)
                    .error(ex)
                    .field("log.source", "application")
                    .log();
            }
        }
    }

    /**
     * Invalidate all filtered-metadata envelopes for a repository.
     * Used when the entire repo is unblocked (unblockAll path).
     *
     * @param repoType Repository type
     * @param repoName Repository name
     */
    private void invalidateAllEnvelopes(final String repoType, final String repoName) {
        final FilteredMetadataCache cache = this.envelopeInvalidator;
        if (cache != null) {
            try {
                cache.invalidateAll(repoType, repoName);
            } catch (final Exception ex) {
                EcsLogger.warn("com.auto1.pantera.cooldown")
                    .message("Envelope invalidation (all) failed; will expire via TTL")
                    .eventCategory("database")
                    .eventAction("envelope_invalidate_all")
                    .eventOutcome("failure")
                    .field("repository.type", repoType)
                    .field("repository.name", repoName)
                    .error(ex)
                    .field("log.source", "application")
                    .log();
            }
        }
    }

    /**
     * Initialize metrics from database on startup.
     * Loads actual active block counts and updates gauges.
     * Should be called once after service construction.
     */
    public void initializeMetrics() {
        if (!CooldownMetrics.isAvailable()) {
            EcsLogger.warn("com.auto1.pantera.cooldown")
                .message("CooldownMetrics not available - metrics will not be initialized")
                .eventCategory("database")
                .eventAction("metrics_init")
                .field("log.source", "application")
                .log();
            return;
        }
        // Eagerly get instance to ensure global gauges are registered even with 0 blocks
        final CooldownMetrics metrics = CooldownMetrics.getInstance();
        if (metrics == null) {
            EcsLogger.warn("com.auto1.pantera.cooldown")
                .message("CooldownMetrics instance is null - metrics will not be initialized")
                .eventCategory("database")
                .eventAction("metrics_init")
                .field("log.source", "application")
                .log();
            return;
        }
        CompletableFuture.runAsync(() -> {
            try {
                // Load active blocks per repo
                final Map<String, Long> counts = this.repository.countAllActiveBlocks();
                for (Map.Entry<String, Long> entry : counts.entrySet()) {
                    final String[] parts = entry.getKey().split(":", 2);
                    if (parts.length == 2) {
                        metrics.updateActiveBlocks(parts[0], parts[1], entry.getValue());
                    }
                }
                final long total = counts.values().stream().mapToLong(Long::longValue).sum();

                // Load all-blocked packages count
                final long allBlocked = this.repository.countAllBlockedPackages();
                metrics.setAllBlockedPackages(allBlocked);

                EcsLogger.info("com.auto1.pantera.cooldown")
                    .message(String.format(
                        "Initialized cooldown metrics from database: %d repositories, %d total blocks, %d all-blocked packages",
                        counts.size(), total, allBlocked))
                    .eventCategory("database")
                    .eventAction("metrics_init")
                    .field("log.source", "application")
                    .log();
            } catch (Exception e) {
                EcsLogger.error("com.auto1.pantera.cooldown")
                    .message("Failed to initialize cooldown metrics")
                    .eventCategory("database")
                    .eventAction("metrics_init")
                    .error(e)
                    .field("log.source", "application")
                    .field("event.outcome", "failure")
                    .log();
            }
        }, this.executor);
    }

    /**
     * Increment active blocks metric for a repository (O(1), no DB query).
     */
    private void incrementActiveBlocksMetric(final String repoType, final String repoName) {
        if (CooldownMetrics.isAvailable()) {
            CooldownMetrics.getInstance().incrementActiveBlocks(repoType, repoName);
        }
    }

    /**
     * Decrement active blocks metric for a repository (O(1), no DB query).
     */
    private void decrementActiveBlocksMetric(final String repoType, final String repoName) {
        if (CooldownMetrics.isAvailable()) {
            CooldownMetrics.getInstance().decrementActiveBlocks(repoType, repoName);
        }
    }

    /**
     * Record a version blocked event (counter metric).
     */
    private void recordVersionBlockedMetric(final String repoType, final String repoName) {
        if (CooldownMetrics.isAvailable()) {
            CooldownMetrics.getInstance().recordVersionBlocked(repoType, repoName);
        }
    }

    /**
     * Record a version allowed event (counter metric).
     */
    private void recordVersionAllowedMetric(final String repoType, final String repoName) {
        if (CooldownMetrics.isAvailable()) {
            CooldownMetrics.getInstance().recordVersionAllowed(repoType, repoName);
        }
    }

    @Override
    public CompletableFuture<CooldownResult> evaluate(
        final CooldownRequest request,
        final CooldownInspector inspector
    ) {
        // Check if cooldown is enabled (per-repo-name override beats per-type beats global)
        if (!this.effectiveEnabled(request)) {
            EcsLogger.debug("com.auto1.pantera.cooldown")
                .message("Cooldown disabled for repo type - allowing")
                .eventCategory("database")
                .eventAction("allowed")
                .eventOutcome("success")
                .field("repository.type", request.repoType())
                .field("package.name", request.artifact())
                .field("package.version", request.version())
                .field("log.source", "application")
                .log();
            return CompletableFuture.completedFuture(CooldownResult.allowed());
        }

        // Exempt package: no cache, DB or inspector work at all
        if (this.settings.exempt(request.repoName(), request.artifact())) {
            EcsLogger.debug("com.auto1.pantera.cooldown")
                .message("Package exempt from cooldown - allowing")
                .eventCategory("database")
                .eventAction("allowed")
                .eventOutcome("success")
                .field("repository.name", request.repoName())
                .field("package.name", request.artifact())
                .field("package.version", request.version())
                .field("log.source", "application")
                .log();
            return CompletableFuture.completedFuture(CooldownResult.allowed());
        }

        // Circuit breaker: the service is degraded, the version is not
        // judged. Callers follow one rule (CooldownVerdicts): a cached
        // version is served, one not cached yet is refused, a list decides
        // by the release date alone.
        if (!this.circuitBreaker.shouldEvaluate()) {
            EcsLogger.warn("com.auto1.pantera.cooldown")
                .message("Circuit breaker OPEN - artifact not evaluated;"
                    + " versions not cached yet are refused")
                .eventCategory("database")
                .eventAction("evaluate")
                .eventOutcome("failure")
                .field("event.reason", "cooldown_unavailable")
                .field("package.name", request.artifact())
                .field("package.version", request.version())
                .field("log.source", "application")
                .log();
            return CompletableFuture.completedFuture(CooldownResult.unchecked());
        }
        
        EcsLogger.debug("com.auto1.pantera.cooldown")
            .message("Evaluating cooldown for artifact")
            .eventCategory("database")
            .eventAction("evaluate")
            .field("repository.type", request.repoType())
            .field("repository.name", request.repoName())
            .field("package.name", request.artifact())
            .field("package.version", request.version())
            .field("log.source", "application")
            .log();

        return this.evaluateSingleFlight.load(
            CooldownKey.of(request),
            () -> this.evaluateCoalesced(request, inspector)
        ).exceptionally(err -> this.failed(request, err));
    }

    @Override
    public CompletableFuture<Optional<CooldownResult>> storedVerdict(
        final CooldownRequest request
    ) {
        final CompletableFuture<Optional<CooldownResult>> res;
        if (!this.applies(request)) {
            res = CompletableFuture.completedFuture(Optional.of(CooldownResult.allowed()));
        } else if (!this.circuitBreaker.shouldEvaluate()) {
            // The database is not asked while the breaker is open: no row
            // can be read, the version cannot be checked.
            res = CompletableFuture.completedFuture(Optional.empty());
        } else {
            // The row alone, as evaluateFromDatabase reads it before any
            // release-date lookup; nothing is remembered in the decision
            // cache, and no date is looked up.
            res = CompletableFuture.supplyAsync(
                () -> this.checkExistingBlockWithTimestamp(request), this.executor
            ).thenCompose(
                row -> {
                    final CompletableFuture<Optional<CooldownResult>> found;
                    if (row.isEmpty()) {
                        found = CompletableFuture.completedFuture(Optional.empty());
                    } else if (row.get().blocked) {
                        found = this.getBlockResult(request).thenApply(Optional::of);
                    } else {
                        found = CompletableFuture.completedFuture(
                            Optional.of(CooldownResult.allowed())
                        );
                    }
                    return found;
                }
            ).whenComplete(
                (row, err) -> {
                    if (err == null) {
                        this.circuitBreaker.recordSuccess();
                    } else {
                        this.circuitBreaker.recordFailure();
                    }
                }
            );
        }
        return res;
    }

    @Override
    public void releaseDateFailed(final CooldownRequest request, final Throwable error) {
        // As for the service's own lookups (checkNewArtifactAndCache,
        // shouldBlockNewArtifact): only a publish-date table that could not
        // be read is a database failure.
        if (JdbcCooldownService.databaseFailed(error)) {
            this.circuitBreaker.recordFailure();
        }
    }

    @Override
    public boolean applies(final CooldownRequest request) {
        return this.effectiveEnabled(request)
            && !this.settings.exempt(request.repoName(), request.artifact());
    }

    @Override
    public Duration window(final CooldownRequest request) {
        final Duration window;
        if (this.applies(request)) {
            window = this.effectiveDuration(request);
        } else {
            window = Duration.ZERO;
        }
        return window;
    }

    @Override
    public CompletableFuture<CooldownResult> evaluateWithKnownDate(
        final CooldownRequest request,
        final Optional<Instant> knownReleaseDate
    ) {
        if (!this.effectiveEnabled(request)
            || this.settings.exempt(request.repoName(), request.artifact())) {
            return CompletableFuture.completedFuture(CooldownResult.allowed());
        }
        if (!this.circuitBreaker.shouldEvaluate()) {
            return CompletableFuture.completedFuture(CooldownResult.unchecked());
        }
        return this.evaluateSingleFlight.load(
            CooldownKey.of(request),
            () -> this.evaluateCoalescedKnownDate(request, knownReleaseDate)
        ).exceptionally(err -> this.failed(request, err));
    }

    /**
     * The result of an evaluation once it completed: what the decision
     * cache did not remember ({@link Uncached}) is answered as it is; any
     * other failure is no verdict ({@link CooldownResult#unchecked()}) and
     * counts against the circuit breaker. A success counts for it.
     *
     * @param request Cooldown request
     * @param result Result, null when the evaluation failed
     * @param error Failure, null when it completed
     * @return Result for the caller
     */
    private CooldownResult settled(
        final CooldownRequest request, final CooldownResult result, final Throwable error
    ) {
        final CooldownResult res;
        if (error == null) {
            this.circuitBreaker.recordSuccess();
            res = result;
        } else {
            final Throwable cause = JdbcCooldownService.unwrap(error);
            if (cause instanceof Uncached uncached) {
                if (uncached.failure()) {
                    this.circuitBreaker.recordFailure();
                } else {
                    this.circuitBreaker.recordSuccess();
                }
                res = uncached.result();
            } else {
                this.circuitBreaker.recordFailure();
                res = this.failed(request, cause);
            }
        }
        return res;
    }

    /**
     * A failed evaluation: no verdict.
     *
     * @param request Cooldown request
     * @param error Failure
     * @return {@link CooldownResult#unchecked()}
     */
    private CooldownResult failed(final CooldownRequest request, final Throwable error) {
        final Throwable cause = JdbcCooldownService.unwrap(error);
        final CooldownResult res;
        if (cause instanceof Uncached uncached) {
            res = uncached.result();
        } else {
            EcsLogger.error("com.auto1.pantera.cooldown")
                .message("Cooldown evaluation failed; the version is not checked"
                    + " (not cached yet: refused)")
                .eventCategory("database")
                .eventAction("evaluate")
                .eventOutcome("failure")
                .field("event.reason", "cooldown_unavailable")
                .field("repository.name", request.repoName())
                .field("package.name", request.artifact())
                .field("package.version", request.version())
                .error(cause)
                .field("log.source", "application")
                .log();
            res = CooldownResult.unchecked();
        }
        return res;
    }

    /**
     * Whether an insert failed only because the row exists already: a
     * unique violation (SQL state {@code 23505}).
     *
     * @param error Failure
     * @return True for a unique violation
     */
    private static boolean duplicate(final Throwable error) {
        Throwable cause = error;
        boolean res = false;
        while (cause != null && !res) {
            res = cause instanceof java.sql.SQLException sql
                && "23505".equals(sql.getSQLState());
            cause = cause.getCause();
        }
        return res;
    }

    /**
     * Whether a failed release-date lookup is a failure of the database: the
     * table of publish dates could not be read
     * ({@link PublishDateUnavailable#database()}). A date source that failed
     * or timed out, fresh or replayed from the registry's memory of recent
     * failures, is not one, and does not count against the circuit breaker.
     *
     * @param error Failure
     * @return True when the table of publish dates could not be read
     */
    private static boolean databaseFailed(final Throwable error) {
        Throwable cause = error;
        boolean res = false;
        while (cause != null && !res) {
            res = cause instanceof PublishDateUnavailable unavailable && unavailable.database();
            cause = cause.getCause();
        }
        return res;
    }

    /**
     * The cause of a completion failure.
     *
     * @param error Failure
     * @return Its cause, past {@link java.util.concurrent.CompletionException}s
     */
    private static Throwable unwrap(final Throwable error) {
        Throwable cause = error;
        while (cause instanceof java.util.concurrent.CompletionException
            && cause.getCause() != null) {
            cause = cause.getCause();
        }
        return cause;
    }

    /**
     * Coalesced evaluation that bypasses the inspector network fetch.
     * The release date is supplied by the caller (extracted from the
     * already-parsed upstream packument) so the {@code orTimeout(1.7s)}
     * inspector path is avoided entirely on metadata-filter hot paths.
     *
     * <p>A remembered "allowed" does not decide a version the caller dates
     * inside the window: it may have been decided without the date (a
     * download that could not date the version is allowed and remembered),
     * and it would then keep the version out of cooldown with no block
     * recorded. The stored row decides such a version (an unblock keeps it
     * allowed), and without a row its date does.</p>
     */
    private CompletableFuture<CooldownResult> evaluateCoalescedKnownDate(
        final CooldownRequest request,
        final Optional<Instant> knownReleaseDate
    ) {
        final AtomicBoolean decided = new AtomicBoolean();
        return this.cache.isBlocked(
            request.repoName(),
            request.artifact(),
            request.version(),
            () -> {
                decided.set(true);
                return this.decideWithKnownDate(request, knownReleaseDate);
            }
        ).thenCompose(blocked -> {
            final CompletableFuture<Boolean> verdict;
            if (blocked || decided.get() || !this.inWindow(request, knownReleaseDate)) {
                verdict = CompletableFuture.completedFuture(blocked);
            } else {
                verdict = this.decideWithKnownDate(request, knownReleaseDate);
            }
            return verdict;
        }).thenCompose(blocked -> {
            if (blocked) {
                this.recordVersionBlockedMetric(request.repoType(), request.repoName());
                return this.getBlockResult(request);
            }
            this.recordVersionAllowedMetric(request.repoType(), request.repoName());
            return CompletableFuture.completedFuture(CooldownResult.allowed());
        }).handle((result, error) -> this.settled(request, result, error));
    }

    /**
     * Decide a version from its stored row, or without one from the release
     * date the caller supplied, and remember the decision.
     *
     * @param request Cooldown request
     * @param knownReleaseDate Release date from the caller, empty if unknown
     * @return True when the version is blocked
     */
    private CompletableFuture<Boolean> decideWithKnownDate(
        final CooldownRequest request,
        final Optional<Instant> knownReleaseDate
    ) {
        return CompletableFuture.supplyAsync(
            () -> this.checkExistingBlockWithTimestamp(request), this.executor
        ).thenCompose(existing -> {
            if (existing.isPresent()) {
                final BlockCacheEntry entry = existing.get();
                if (entry.blocked && entry.blockedUntil != null) {
                    this.cache.putBlocked(
                        request.repoName(), request.artifact(),
                        request.version(), entry.blockedUntil
                    );
                } else {
                    this.cache.put(
                        request.repoName(), request.artifact(),
                        request.version(), entry.blocked
                    );
                }
                return CompletableFuture.completedFuture(entry.blocked);
            }
            return this.shouldBlockNewArtifact(request, knownReleaseDate);
        });
    }

    /**
     * Whether a release date lies inside the request's cooldown window.
     *
     * @param request Cooldown request
     * @param release Release date, empty if unknown
     * @return True when the date is known and the window has not ended
     */
    private boolean inWindow(final CooldownRequest request, final Optional<Instant> release) {
        final Duration fresh = this.effectiveDuration(request);
        return release.isPresent() && !fresh.isZero() && !fresh.isNegative()
            && release.get().plus(fresh).isAfter(request.requestedAt());
    }

    /**
     * Coalesced evaluation body — runs at most once per concurrent
     * burst sharing the same {@link CooldownKey}. The 3-tier
     * {@link CooldownCache} stays as the result store; this wrapper
     * only collapses the parallel cache-miss → DB-lookup window that
     * would otherwise produce N DB queries for the same package
     * version.
     */
    private CompletableFuture<CooldownResult> evaluateCoalesced(
        final CooldownRequest request,
        final CooldownInspector inspector
    ) {
        return this.cache.isBlocked(
            request.repoName(),
            request.artifact(),
            request.version(),
            () -> this.evaluateFromDatabase(request, inspector)
        ).thenCompose(blocked -> {
            if (blocked) {
                EcsLogger.debug("com.auto1.pantera.cooldown")
                    .message("Artifact BLOCKED by cooldown (cache/db)")
                    .eventCategory("database")
                    .eventAction("evaluate")
                    .eventOutcome("failure")
                    .field("event.reason", "cooldown_active")
                    .field("package.name", request.artifact())
                    .field("package.version", request.version())
                    .field("log.source", "application")
                    .log();
                // Record blocked version counter metric
                this.recordVersionBlockedMetric(request.repoType(), request.repoName());
                // Blocked: Fetch full block details from database (async)
                return this.getBlockResult(request);
            } else {
                EcsLogger.debug("com.auto1.pantera.cooldown")
                    .message("Artifact ALLOWED by cooldown")
                    .eventCategory("database")
                    .eventAction("allowed")
                    .eventOutcome("success")
                    .field("package.name", request.artifact())
                    .field("package.version", request.version())
                    .field("log.source", "application")
                    .log();
                // Record allowed version counter metric
                this.recordVersionAllowedMetric(request.repoType(), request.repoName());
                return CompletableFuture.completedFuture(CooldownResult.allowed());
            }
        }).handle((result, error) -> this.settled(request, result, error));
    }

    @Override
    public CompletableFuture<Void> unblock(
        final String repoType,
        final String repoName,
        final String artifact,
        final String version,
        final String actor
    ) {
        // Update cache to false first (immediate effect)
        this.cache.unblock(repoName, artifact, version);
        // Peer fan-out for the cooldown-decisions channel: covers the case where no DB
        // record exists (find() returns empty inside unblockSingle and release() never
        // runs) — without this, peer L1 entries would stick around until TTL even though
        // the local L1 was just cleared. When release() does run it also publishes; the
        // duplicate publish is harmless (self-message filtering is by instanceId).
        this.publishDecisionInvalidation(repoName, artifact, version);
        // Then update database and metrics
        return CompletableFuture.supplyAsync(
            () -> {
                final Optional<DbBlockRecord> released =
                    this.unblockSingle(repoType, repoName, artifact, version, actor);
                // Decrement active blocks metric (O(1), no DB query), only for a
                // block this call released: an unblock of a version with no
                // active block (a file-proxy unblock asks for "latest" too)
                // leaves the gauge alone.
                if (released.isPresent()) {
                    this.decrementActiveBlocksMetric(repoType, repoName);
                }
                // Unmark all-blocked status and decrement metric
                this.unmarkAllBlockedPackage(repoType, repoName, artifact);
                return released;
            },
            this.executor
        ).thenCompose(
            released -> released
                .map(rec -> this.releaseLinked(rec, actor))
                .orElseGet(() -> CompletableFuture.completedFuture(null))
        );
    }

    /**
     * Release the versions linked to a just-released block (see
     * {@link CooldownLinkedVersions}; for docker: the digests reachable from a
     * released tag; for a file-proxy: the other name of the file, see
     * {@link #otherFileProxyName(DbBlockRecord)}). A linked version with an
     * ACTIVE row is released like the named one; one with no row yet (a child
     * manifest never pulled while the tag was blocked, a file a node of the
     * other version has not asked for yet) gets a row that is released on
     * creation, so its first request is allowed instead of opening a fresh
     * block; one already released is left alone. Failures are logged — the
     * named version is released regardless.
     *
     * @param source Released block
     * @param actor Unblocking user
     * @return Completion
     */
    private CompletableFuture<Void> releaseLinked(final DbBlockRecord source, final String actor) {
        final List<String> other = JdbcCooldownService.otherFileProxyName(source);
        final CompletableFuture<List<String>> linked;
        try {
            linked = this.linked.forRepo(source.repoName()).linked(source.artifact(), source.version());
        } catch (final RuntimeException ex) {
            this.warnLinkedFailure(source, ex);
            return CompletableFuture.completedFuture(null);
        }
        return linked
            .thenAcceptAsync(
                versions -> java.util.stream.Stream.concat(versions.stream(), other.stream())
                    .filter(v -> !v.equals(source.version()))
                    .distinct()
                    .forEach(v -> this.releaseLinkedVersion(source, v, actor)),
                this.executor
            )
            .exceptionally(err -> {
                this.warnLinkedFailure(source, err);
                return null;
            });
    }

    /**
     * The other name cooldown knows a file of a file-proxy by. 2.2.21 names it
     * by its file name ({@link FileProxySlice#cooldownVersion(String)}), 2.2.20
     * by the placeholder {@code latest}. A node of each version may run on the
     * same database (rolling upgrade, rollback), and each looks up only its own
     * name: a released block of one name has to be released under the other
     * as well, or the other node blocks the file again on its next cache miss.
     *
     * @param source Released block
     * @return The other name, or nothing for another repository type
     */
    private static List<String> otherFileProxyName(final DbBlockRecord source) {
        final List<String> res;
        if ("file-proxy".equals(source.repoType())) {
            final String file = FileProxySlice.cooldownVersion(source.artifact());
            if (file.equals(source.version())) {
                res = List.of(JdbcCooldownService.FILE_PROXY_PLACEHOLDER);
            } else if (JdbcCooldownService.FILE_PROXY_PLACEHOLDER.equals(source.version())) {
                res = List.of(file);
            } else {
                res = List.of();
            }
        } else {
            res = List.of();
        }
        return res;
    }

    /**
     * Release one version linked to {@code source}.
     */
    private void releaseLinkedVersion(
        final DbBlockRecord source, final String version, final String actor
    ) {
        this.cache.unblock(source.repoName(), source.artifact(), version);
        final Optional<DbBlockRecord> existing = this.repository.find(
            source.repoType(), source.repoName(), source.artifact(), version
        );
        if (existing.isPresent()) {
            if (existing.get().status() == BlockStatus.ACTIVE) {
                this.release(existing.get(), actor, Instant.now());
                this.decrementActiveBlocksMetric(source.repoType(), source.repoName());
            }
            return;
        }
        final DbBlockRecord created;
        try {
            created = this.repository.insertBlock(
                source.repoType(), source.repoName(), source.artifact(), version,
                source.reason(), Instant.now(), source.blockedUntil(), SYSTEM_ACTOR,
                Optional.empty(), source.releaseDate()
            );
        } catch (final IllegalStateException raced) {
            // A concurrent pull created the row between find and insert:
            // release that one instead.
            this.repository.find(source.repoType(), source.repoName(), source.artifact(), version)
                .filter(rec -> rec.status() == BlockStatus.ACTIVE)
                .ifPresent(rec -> this.release(rec, actor, Instant.now()));
            return;
        }
        if ("file-proxy".equals(source.repoType())) {
            // The row exists only to hold the release under the file's other
            // name; the unblock is in the history under the name that was
            // blocked, and a second entry would list it twice.
            this.repository.release(created.id(), actor);
        } else {
            this.repository.archiveAndRelease(created.id(), ArchiveReason.MANUAL_UNBLOCK, actor);
        }
        EcsLogger.info("com.auto1.pantera.cooldown")
            .message("Released linked cooldown version with its unblocked parent "
                + source.version() + " (kept INACTIVE until blocked_until=" + source.blockedUntil()
                + ", unblocked_by=" + actor + ")")
            .eventCategory("database")
            .eventAction("block_released")
            .eventOutcome("success")
            .userContext(actor)
            .field("package.name", source.artifact())
            .field("package.version", version)
            .field("repository.type", source.repoType())
            .field("repository.name", source.repoName())
            .field("log.source", "application")
            .log();
        this.publishDecisionInvalidation(source.repoName(), source.artifact(), version);
    }

    private void warnLinkedFailure(final DbBlockRecord source, final Throwable err) {
        EcsLogger.warn("com.auto1.pantera.cooldown")
            .message("Failed to release versions linked to the unblocked version; "
                + "they stay blocked until released individually")
            .eventCategory("database")
            .eventAction("block_released")
            .eventOutcome("failure")
            .field("package.name", source.artifact())
            .field("package.version", source.version())
            .field("repository.type", source.repoType())
            .field("repository.name", source.repoName())
            .error(err)
            .field("log.source", "application")
            .log();
    }

    @Override
    public CompletableFuture<Void> unblockAll(
        final String repoType,
        final String repoName,
        final String actor
    ) {
        // Update all cache entries to false (immediate effect)
        this.cache.unblockAll(repoName);
        // Peer fan-out: broadcast bulk invalidation on both channels. unblockAll is rare
        // (admin op) so coarse broadcast (peers drop all cooldown-decision + envelope L1
        // entries, not just this repo's) is acceptable — the alternative is keying every
        // entry, which costs an L1 scan on every peer.
        this.publishBulkInvalidation();
        // Then update database and metrics
        return CompletableFuture.supplyAsync(
            () -> {
                final List<DbBlockRecord> blocks =
                    this.repository.findActiveForRepo(repoType, repoName);
                final int unblockedCount = this.unblockAllBlocking(repoType, repoName, actor, blocks);
                // Decrement active blocks metric by count (O(1), no DB query)
                for (int i = 0; i < unblockedCount; i++) {
                    this.decrementActiveBlocksMetric(repoType, repoName);
                }
                // Unmark all all-blocked packages in this repo and update metric
                this.unmarkAllBlockedForRepo(repoType, repoName);
                // Envelope cache invalidation (coherency): drop all cached filtered-metadata
                // envelopes for the repo unconditionally — active per-version blocks have been
                // cleared so every package's next metadata request must re-filter.
                this.invalidateAllEnvelopes(repoType, repoName);
                return blocks;
            },
            this.executor
        ).thenCompose(
            // Linked versions that never had a row (docker child manifests)
            // must be released too; ones the bulk release covered are skipped.
            blocks -> CompletableFuture.allOf(
                blocks.stream()
                    .map(rec -> this.releaseLinked(rec, actor))
                    .toArray(CompletableFuture[]::new)
            )
        );
    }

    @Override
    public CompletableFuture<BlockAlignment> alignBlocks(final String actor) {
        return CompletableFuture.supplyAsync(
            () -> this.align(actor, JdbcCooldownService.ALIGN_PAGE), this.executor
        );
    }

    /**
     * Bring the stored blocks in line with the settings in force, one page
     * of blocks at a time, and forget the decisions remembered under the
     * earlier settings. One run at a time per node: a second caller waits
     * and then finds the blocks already in line.
     *
     * @param actor Who changed the settings
     * @param page Blocks read and changed per round
     * @return What changed
     */
    BlockAlignment align(final String actor, final int page) {
        final BlockAlignment done;
        final Set<RepoRef> touched = new HashSet<>();
        synchronized (this.aligning) {
            final Instant now = Instant.now();
            int released = 0;
            int expired = 0;
            int moved = 0;
            long after = 0L;
            List<DbBlockRecord> rows;
            do {
                rows = this.repository.storedAfter(after, page);
                final List<Long> release = new ArrayList<>(rows.size());
                final List<Long> expire = new ArrayList<>(rows.size());
                final Map<Long, Instant> moves = new HashMap<>();
                final Map<Long, Instant> ended = new HashMap<>();
                for (final DbBlockRecord row : rows) {
                    after = row.id();
                    final CooldownRequest request = new CooldownRequest(
                        row.repoType(), row.repoName(), row.artifact(), row.version(),
                        actor, now
                    );
                    final BlockUnderPolicy block = new BlockUnderPolicy(
                        row, this.effectiveEnabled(request), this.effectiveDuration(request)
                    );
                    final BlockUnderPolicy.Verdict verdict = block.verdict(now);
                    if (verdict == BlockUnderPolicy.Verdict.RELEASE) {
                        release.add(row.id());
                        touched.add(new RepoRef(row.repoType(), row.repoName()));
                    } else if (verdict == BlockUnderPolicy.Verdict.EXPIRE) {
                        // The history row carries the end under the window
                        // in force, not the one the block was made with.
                        ended.put(row.id(), block.until());
                        expire.add(row.id());
                        touched.add(new RepoRef(row.repoType(), row.repoName()));
                    } else if (verdict == BlockUnderPolicy.Verdict.MOVE) {
                        moves.put(row.id(), block.until());
                    }
                }
                moved += this.repository.moveUntil(moves);
                this.repository.moveUntil(ended);
                released += this.repository.archiveAndDelete(
                    release, ArchiveReason.MANUAL_UNBLOCK, actor
                );
                expired += this.repository.archiveAndDelete(
                    expire, ArchiveReason.EXPIRED, SYSTEM_ACTOR
                );
            } while (rows.size() == page);
            done = new BlockAlignment(released, expired, moved);
        }
        // Decisions were remembered under the earlier settings, also for
        // versions that have no block: forget them on this node and on its
        // peers whether or not a block changed.
        this.cache.clear();
        this.publishBulkInvalidation();
        for (final RepoRef repo : touched) {
            this.unmarkAllBlockedForRepo(repo.type(), repo.name());
            this.invalidateAllEnvelopes(repo.type(), repo.name());
            if (CooldownMetrics.isAvailable()) {
                CooldownMetrics.getInstance().updateActiveBlocks(
                    repo.type(), repo.name(),
                    this.repository.countActiveBlocks(repo.type(), repo.name())
                );
            }
        }
        final EcsLogger log = done.changed()
            ? EcsLogger.info("com.auto1.pantera.cooldown")
            : EcsLogger.debug("com.auto1.pantera.cooldown");
        log.message(
            String.format(
                "Cooldown blocks brought in line with the settings: %d released,"
                    + " %d expired, %d recalculated (changed_by=%s)",
                done.released(), done.expired(), done.moved(), actor
            )
        )
            .eventCategory("configuration")
            .eventAction("cooldown_blocks_align")
            .eventOutcome("success")
            .userContext(actor)
            .field("log.source", "application")
            .log();
        return done;
    }

    /**
     * A repository by type and name.
     *
     * @param type Repository type
     * @param name Repository name
     */
    private record RepoRef(String type, String name) {
    }

    @Override
    public CompletableFuture<List<CooldownBlock>> activeBlocks(
        final String repoType,
        final String repoName
    ) {
        return CompletableFuture.supplyAsync(
            () -> this.repository.findActiveForRepo(repoType, repoName).stream()
                .filter(record -> record.status() == BlockStatus.ACTIVE)
                .map(this::toCooldownBlock)
                .collect(Collectors.toList()),
            this.executor
        );
    }

    /**
     * Query database and evaluate if artifact should be blocked.
     * Returns true if blocked, false if allowed.
     * @param request Cooldown request
     * @param inspector Inspector for artifact metadata
     * @return CompletableFuture with boolean result
     */
    private CompletableFuture<Boolean> evaluateFromDatabase(
        final CooldownRequest request,
        final CooldownInspector inspector
    ) {
        // Step 1: Check database for existing block (async)
        return CompletableFuture.supplyAsync(() -> {
            return this.checkExistingBlockWithTimestamp(request);
        }, this.executor).thenCompose(result -> {
            if (result.isPresent()) {
                final BlockCacheEntry entry = result.get();
                EcsLogger.debug("com.auto1.pantera.cooldown")
                    .message((entry.blocked ? "Database block found" : "Database no block") + " (blocked: " + entry.blocked + ")")
                    .eventCategory("database")
                    .eventAction("db_check")
                    .field("package.name", request.artifact())
                    .field("package.version", request.version())
                    .field("log.source", "application")
                    .log();
                // Cache the result with appropriate TTL
                if (entry.blocked && entry.blockedUntil != null) {
                    this.cache.putBlocked(request.repoName(), request.artifact(),
                        request.version(), entry.blockedUntil);
                } else {
                    this.cache.put(request.repoName(), request.artifact(),
                        request.version(), entry.blocked);
                }
                return CompletableFuture.completedFuture(entry.blocked);
            }
            // Step 2: No existing block - check if artifact should be blocked
            return this.checkNewArtifactAndCache(request, inspector);
        });
    }

    /**
     * Get full block result with details from database.
     * Only called when cache says artifact is blocked.
     */
    private CompletableFuture<CooldownResult> getBlockResult(final CooldownRequest request) {
        return CompletableFuture.supplyAsync(() -> {
            final Optional<DbBlockRecord> record = this.repository.find(
                request.repoType(),
                request.repoName(),
                request.artifact(),
                request.version()
            );
            if (record.isPresent()) {
                final DbBlockRecord rec = record.get();
                EcsLogger.debug("com.auto1.pantera.cooldown")
                    .message(String.format(
                        "Block record found in database: status=%s, reason=%s, blockedAt=%s, blockedUntil=%s",
                        rec.status().name(), rec.reason().name(), rec.blockedAt(), rec.blockedUntil()))
                    .eventCategory("database")
                    .eventAction("block_lookup")
                    .field("package.name", request.artifact())
                    .field("package.version", request.version())
                    .field("log.source", "application")
                    .log();
                
                if (rec.status() == BlockStatus.ACTIVE) {
                    // DYNAMIC re-evaluation against current
                    // minimumAllowedAge — see
                    // checkExistingBlockWithTimestamp for the rationale.
                    // When release_date is unknown, fall back to the
                    // stored blocked_until.
                    final Instant now = Instant.now();
                    final Instant effectiveBlockedUntil = rec.releaseDate()
                        .map(rd -> rd.plus(this.effectiveDuration(request)))
                        .orElse(rec.blockedUntil());
                    if (effectiveBlockedUntil.isBefore(now)) {
                        EcsLogger.info("com.auto1.pantera.cooldown")
                            .message(String.format(
                                "Block has EXPIRED (effective blockedUntil=%s by current policy; "
                                    + "stored=%s) — allowing artifact",
                                effectiveBlockedUntil, rec.blockedUntil()))
                            .eventCategory("database")
                            .eventAction("block_expired")
                            .field("package.name", request.artifact())
                            .field("package.version", request.version())
                            .field("log.source", "application")
                            .log();
                        // Expire the block
                        this.expire(rec, now);
                        // Update cache to allowed
                        this.cache.put(request.repoName(), request.artifact(), request.version(), false);
                        return CooldownResult.allowed();
                    }
                    return CooldownResult.blocked(this.toCooldownBlock(rec));
                }
            } else {
                EcsLogger.warn("com.auto1.pantera.cooldown")
                    .message("Cache said blocked but no DB record found - allowing")
                    .eventCategory("database")
                    .eventAction("block_lookup")
                    .field("package.name", request.artifact())
                    .field("package.version", request.version())
                    .field("log.source", "application")
                    .log();
            }
            return CooldownResult.allowed();
        }, this.executor);
    }

    /**
     * Simple tuple for cache entry with timestamp.
     */
    private static class BlockCacheEntry {
        final boolean blocked;
        final Instant blockedUntil;
        
        BlockCacheEntry(boolean blocked, Instant blockedUntil) {
            this.blocked = blocked;
            this.blockedUntil = blockedUntil;
        }
    }
    
    /**
     * Check if artifact has existing block in database.
     * Returns cache entry with block status and expiration.
     * @param request Cooldown request
     * @return Optional with cache entry if block exists
     */
    private Optional<BlockCacheEntry> checkExistingBlockWithTimestamp(final CooldownRequest request) {
        final Instant now = request.requestedAt();
        final Optional<DbBlockRecord> existing = this.repository.find(
            request.repoType(),
            request.repoName(),
            request.artifact(),
            request.version()
        );
        if (existing.isPresent()) {
            final DbBlockRecord record = existing.get();
            if (record.status() == BlockStatus.ACTIVE) {
                // DYNAMIC re-evaluation against the CURRENT
                // minimumAllowedAge config — admin lowering the cooldown
                // duration from (say) 30 d to 15 d should release blocks
                // that no longer qualify under the new policy on the very
                // next evaluation, not wait out the stale 30 d window
                // baked into `blocked_until` at creation time.
                //
                // Re-evaluation requires release_date. When release_date
                // is unknown (older block rows that pre-date Track-5
                // Phase-1B) we fall back to the stored `blocked_until`
                // — same behaviour as before this change.
                final Instant effectiveBlockedUntil = record.releaseDate()
                    .map(rd -> rd.plus(this.effectiveDuration(request)))
                    .orElse(record.blockedUntil());
                if (effectiveBlockedUntil.isAfter(now)) {
                    return Optional.of(new BlockCacheEntry(true, effectiveBlockedUntil));
                }
                // Current policy says this block is no longer warranted
                // (either time elapsed or duration shortened by config).
                // Archive the row and treat as allowed.
                this.expire(record, now);
                return Optional.of(new BlockCacheEntry(false, null));
            }
            // Inactive block = allowed
            return Optional.of(new BlockCacheEntry(false, null));
        }
        return Optional.empty();
    }

    /**
     * Check if new artifact should be blocked and cache result.
     * @param request Cooldown request
     * @param inspector Inspector for artifact metadata
     * @return CompletableFuture with boolean (true=blocked, false=allowed)
     */
    private CompletableFuture<Boolean> checkNewArtifactAndCache(
        final CooldownRequest request,
        final CooldownInspector inspector
    ) {
        // Async fetch release date with timeout to prevent hanging.
        // Budget is slightly larger than the per-source HTTP timeout so the
        // source's own timeout fires (populating its negative cache) rather
        // than the parent cancelling first and leaving the source dangling.
        // A lookup that failed is not "no release date": the version cannot
        // be checked, and that is neither a verdict nor remembered.
        return inspector.releaseDate(request.artifact(), request.version())
            .orTimeout(1_700, java.util.concurrent.TimeUnit.MILLISECONDS)
            .handle((release, error) -> {
                if (error != null) {
                    // One record per package and minute: a listing asks for many
                    // versions of one package and they fail together.
                    JdbcCooldownService.DATE_FAILURES.admit(
                        request.repoName() + '|' + request.artifact()
                    ).ifPresent(
                        skipped -> EcsLogger.warn("com.auto1.pantera.cooldown")
                            .message(
                                "Failed to fetch release date; the version is not checked ("
                                    + skipped + " more failure(s) of this package not logged)"
                            )
                            .eventCategory("database")
                            .eventAction("release_date_fetch")
                            .eventOutcome("failure")
                            .field("event.reason", "cooldown_unavailable")
                            .field("repository.name", request.repoName())
                            .field("repository.type", request.repoType())
                            .field("package.name", request.artifact())
                            .field("package.version", request.version())
                            .error(error)
                            .field("log.source", "application")
                            .log()
                    );
                    // Only a failed read of the publish-date table is a
                    // database failure; a date source that failed or timed
                    // out is not.
                    throw new Uncached(
                        CooldownResult.unchecked(), JdbcCooldownService.databaseFailed(error),
                        "release date lookup failed"
                    );
                }
                return release;
            })
            .thenCompose(
                release -> this.shouldBlockNewArtifact(
                    request, release,
                    inspector.undatedFor(request.artifact(), request.version())
                )
            );
    }

    /**
     * Check if new artifact should be blocked given a known release date.
     * Returns boolean and creates database record if blocking.
     * @param request Cooldown request
     * @param release Release date (may be empty)
     * @return CompletableFuture with boolean (true=blocked, false=allowed)
     */
    private CompletableFuture<Boolean> shouldBlockNewArtifact(
        final CooldownRequest request,
        final Optional<Instant> release
    ) {
        return this.shouldBlockNewArtifact(request, release, Optional.empty());
    }

    /**
     * Check if new artifact should be blocked given a known release date.
     * Returns boolean and creates database record if blocking.
     * @param request Cooldown request
     * @param release Release date (may be empty)
     * @param undated How long to remember "no date" at most, when it is not
     *  final ({@link CooldownInspector#undatedFor}); empty for the usual time
     * @return CompletableFuture with boolean (true=blocked, false=allowed)
     */
    private CompletableFuture<Boolean> shouldBlockNewArtifact(
        final CooldownRequest request,
        final Optional<Instant> release,
        final Optional<Duration> undated
    ) {
        if (release.isEmpty()) {
            // RCA-pypi-B (v2.2.0): when the caller couldn't supply an inline
            // release date — e.g. PypiSimpleHandler when upstream's PEP 503
            // HTML omits data-upload-time, or any future adapter handing us
            // Optional.empty() — consult the canonical artifact_publish_dates
            // row before silently allowing. The row is already populated by
            // the cache-write event pipeline (see PublishDateExtractors), so
            // this is a pure-local lookup. CACHE_ONLY mode prevents a
            // fallback upstream HEAD even if the registry has a network
            // source registered for this repo type — keeps the contract that
            // metadata-filter is zero-extra-RTT.
            return PublishDateRegistries.instance()
                .publishDate(
                    request.repoType(),
                    request.artifact(),
                    request.version(),
                    PublishDateRegistry.Mode.CACHE_ONLY
                )
                .handle((dbDate, ex) -> {
                    if (ex != null) {
                        // The lookup failed: the version cannot be checked.
                        // The database failed only when the table could not
                        // be read; a source failure the registry remembers
                        // and replays here is not one.
                        throw new Uncached(
                            CooldownResult.unchecked(), JdbcCooldownService.databaseFailed(ex),
                            "publish date lookup failed"
                        );
                    }
                    return dbDate;
                })
                .thenCompose(dbDate -> {
                    if (dbDate.isPresent()) {
                        return this.shouldBlockNewArtifact(request, dbDate);
                    }
                    EcsLogger.debug("com.auto1.pantera.cooldown")
                        .message("No release date found - allowing")
                        .eventCategory("database")
                        .eventAction("allowed")
                        .eventOutcome("success")
                        .field("repository.type", request.repoType())
                        .field("repository.name", request.repoName())
                        .field("package.name", request.artifact())
                        .field("package.version", request.version())
                        .field("log.source", "application")
                        .log();
                    // "No date" is an answer, not a failure (a failed lookup
                    // fails the future above): allowed, and remembered like
                    // any allowed version. When the inspector may learn the
                    // date later (a Docker tag nobody pulled through the
                    // proxy yet), it is remembered no longer than the
                    // inspector says, then evaluated again.
                    if (undated.isPresent()) {
                        this.cache.putAllowedFor(
                            request.repoName(), request.artifact(), request.version(),
                            undated.get()
                        );
                        this.recordVersionAllowedMetric(
                            request.repoType(), request.repoName()
                        );
                        throw new Uncached(
                            CooldownResult.allowed(), false, "release date not known yet"
                        );
                    }
                    this.cache.put(
                        request.repoName(), request.artifact(), request.version(), false
                    );
                    return CompletableFuture.completedFuture(false);
                });
        }
        final Instant now = request.requestedAt();

        // Use per-repo-name duration if configured, otherwise per-type, otherwise global
        final Duration fresh = this.effectiveDuration(request);
        final Instant date = release.get();
        
        // Per evaluated version: DEBUG. The decision that matters, a block,
        // is logged at INFO below.
        EcsLogger.debug("com.auto1.pantera.cooldown")
            .message(String.format(
                "Evaluating freshness: cooldown=%s, release+cooldown=%s, requestTime=%s, isFresh=%s",
                fresh, date.plus(fresh), now, date.plus(fresh).isAfter(now)))
            .eventCategory("database")
            .eventAction("freshness_check")
            .field("package.name", request.artifact())
            .field("package.version", request.version())
            .field("package.release_date", date.toString())
            .field("log.source", "application")
            .log();

        if (date.plus(fresh).isAfter(now)
            && !fresh.isZero() && !fresh.isNegative()) {
            final Instant until = date.plus(fresh);
            EcsLogger.info("com.auto1.pantera.cooldown")
                .message("BLOCKING artifact - too fresh (released: " + date.toString() + ", blocked until: " + until.toString() + ")")
                .eventCategory("database")
                .eventAction("evaluate")
                .eventOutcome("failure")
                .field("event.reason", "cooldown_active")
                .field("package.name", request.artifact())
                .field("package.version", request.version())
                .field("package.release_date", date.toString())
                .field("log.source", "application")
                .log();
            // Create block in database (async)
            return this.createBlockInDatabase(request, CooldownReason.FRESH_RELEASE, until, release)
                .thenApply(success -> {
                    // Cache as blocked with dynamic TTL (until block expires)
                    this.cache.putBlocked(request.repoName(), request.artifact(),
                        request.version(), until);
                    return true;
                })
                .exceptionally(error -> {
                    if (JdbcCooldownService.duplicate(error)) {
                        // Another node inserted the same block first: the
                        // row exists and the database did not fail. The
                        // decided block is the answer; the next request
                        // reads the row.
                        throw new Uncached(
                            CooldownResult.blocked(
                                new CooldownBlock(
                                    request.repoType(), request.repoName(), request.artifact(),
                                    request.version(), CooldownReason.FRESH_RELEASE,
                                    request.requestedAt(), until,
                                    java.util.Collections.emptyList()
                                )
                            ),
                            false, "block exists already"
                        );
                    }
                    EcsLogger.error("com.auto1.pantera.cooldown")
                        .message("Failed to create block (blocking anyway)")
                        .eventCategory("database")
                        .eventAction("block_create")
                        .eventOutcome("failure")
                        .field("package.name", request.artifact())
                        .field("package.version", request.version())
                        .field("error.message", error.getMessage())
                        .field("log.source", "application")
                        .log();
                    // The decided block is the answer, without a read of the
                    // row that is not there. It is not remembered either: the
                    // next request decides again and tries to save it again.
                    throw new Uncached(
                        CooldownResult.blocked(
                            new CooldownBlock(
                                request.repoType(), request.repoName(), request.artifact(),
                                request.version(), CooldownReason.FRESH_RELEASE,
                                request.requestedAt(), until, java.util.Collections.emptyList()
                            )
                        ),
                        true, "block could not be saved"
                    );
                });
        }

        EcsLogger.debug("com.auto1.pantera.cooldown")
            .message("ALLOWING artifact - old enough")
            .eventCategory("database")
            .eventAction("allowed")
            .eventOutcome("success")
            .field("package.name", request.artifact())
            .field("package.version", request.version())
            .field("package.release_date", date.toString())
            .field("package.age", Duration.between(date, now).getSeconds())
            .field("log.source", "application")
            .log();
        this.cache.put(request.repoName(), request.artifact(), request.version(), false);
        return CompletableFuture.completedFuture(false);
    }

    /**
     * Create block record in database.
     * @param request Cooldown request
     * @param reason Block reason
     * @param blockedUntil Block expiration time
     * @return CompletableFuture<Boolean> (always returns true)
     */
    private CompletableFuture<Boolean> createBlockInDatabase(
        final CooldownRequest request,
        final CooldownReason reason,
        final Instant blockedUntil,
        final Optional<Instant> releaseDate
    ) {
        return CompletableFuture.supplyAsync(() -> {
            final Instant now = request.requestedAt();
            // Pass the user who tried to install as installed_by
            final Optional<String> installedBy = Optional.ofNullable(request.requestedBy())
                .filter(s -> !s.isEmpty() && !"anonymous".equals(s));
            this.repository.insertBlock(
                request.repoType(),
                request.repoName(),
                request.artifact(),
                request.version(),
                reason,
                now,
                blockedUntil,
                SYSTEM_ACTOR,
                installedBy,
                releaseDate
            );
            return true;
        }, this.executor).thenApply(result -> {
            // Increment active blocks metric (O(1), no DB query)
            this.incrementActiveBlocksMetric(request.repoType(), request.repoName());
            // Envelope cache invalidation (coherency): drop cached filtered metadata so next request
            // re-filters with the new block state rather than serving a stale "0 blocked" snapshot.
            this.invalidateEnvelope(request.repoType(), request.repoName(), request.artifact());
            return result;
        });
    }

    /**
     * Maven SNAPSHOT timestamp pattern used to recognise versions that should
     * honour the SNAPSHOT-specific knob. Matches the canonical form
     * {@code <base>-yyyyMMdd.HHmmss-N} (e.g. {@code 1.0-20260519.090000-1})
     * which is what {@code CachedProxySlice.extractSnapshotVersion} emits.
     */
    private static final java.util.regex.Pattern SNAPSHOT_TIMESTAMP =
        java.util.regex.Pattern.compile(".+-\\d{8}\\.\\d{6}-\\d+$");

    /**
     * Whether cooldown enforcement is active for this request.
     * SNAPSHOT precedence: per-repo SNAPSHOT override → per-repo override →
     * global SNAPSHOT policy → per-type override → global. Non-SNAPSHOT
     * versions delegate to {@link CooldownSettings#effectiveEnabled(String, String)}
     * — the single source of truth for the per-name → per-type → global
     * chain shared with {@link com.auto1.pantera.cooldown.metadata.MetadataFilterService}.
     */
    boolean effectiveEnabled(final CooldownRequest request) {
        if (isSnapshotVersion(request.version())) {
            final CooldownSettings.SnapshotPolicy perRepo =
                this.settings.repoNameSnapshotOverrides().get(request.repoName());
            if (perRepo != null && perRepo.enabled().isPresent()) {
                return perRepo.enabled().get();
            }
            if (this.settings.isRepoNameOverridePresent(request.repoName())) {
                return this.settings.enabledForRepoName(request.repoName());
            }
            final Optional<Boolean> globalSnap = this.settings.snapshotPolicy().enabled();
            if (globalSnap.isPresent()) {
                return globalSnap.get();
            }
            return this.settings.enabledFor(request.repoType());
        }
        return this.settings.effectiveEnabled(request.repoType(), request.repoName());
    }

    /**
     * Effective minimum allowed age for this request. Same precedence ladder
     * as {@link #effectiveEnabled} — SNAPSHOT versions consult the SNAPSHOT
     * tiers first; the non-SNAPSHOT path delegates to
     * {@link CooldownSettings#effectiveMinimumAllowedAge(String, String)} so
     * request-time evaluation and metadata-filter pre-selection share a
     * single source of truth.
     */
    Duration effectiveDuration(final CooldownRequest request) {
        if (isSnapshotVersion(request.version())) {
            final CooldownSettings.SnapshotPolicy perRepo =
                this.settings.repoNameSnapshotOverrides().get(request.repoName());
            if (perRepo != null && perRepo.minimumAllowedAge().isPresent()) {
                return perRepo.minimumAllowedAge().get();
            }
            if (this.settings.isRepoNameOverridePresent(request.repoName())) {
                return this.settings.minimumAllowedAgeForRepoName(request.repoName());
            }
            final Optional<Duration> globalSnap = this.settings.snapshotPolicy().minimumAllowedAge();
            if (globalSnap.isPresent()) {
                return globalSnap.get();
            }
            return this.settings.minimumAllowedAgeFor(request.repoType());
        }
        return this.settings.effectiveMinimumAllowedAge(request.repoType(), request.repoName());
    }

    /**
     * @param version Cooldown request version
     * @return true if this is a Maven SNAPSHOT timestamp version
     */
    private static boolean isSnapshotVersion(final String version) {
        return version != null && SNAPSHOT_TIMESTAMP.matcher(version).matches();
    }

    private void expire(final DbBlockRecord record, final Instant when) {
        EcsLogger.info("com.auto1.pantera.cooldown")
            .message("Deleting expired cooldown block: reason=" + record.reason().name()
                + " blocked_at=" + record.blockedAt()
                + " blocked_until=" + record.blockedUntil()
                + " blocked_by=" + record.blockedBy()
                + " expired_at=" + when)
            .eventCategory("database")
            .eventAction("block_expired_delete")
            .field("package.name", record.artifact())
            .field("package.version", record.version())
            .field("repository.type", record.repoType())
            .field("repository.name", record.repoName())
            .field("log.source", "application")
            .log();
        this.repository.archiveAndDelete(
            record.id(),
            ArchiveReason.EXPIRED,
            SYSTEM_ACTOR);
        // Update the local L1 + L2 caches to "allowed". Without this the
        // cache keeps blocked=true after the DB row is archived, and the
        // very next request gets cache-hit→DB-miss and logs the WARN
        // "Cache said blocked but no DB record found - allowing". The
        // peer pubsub at the end of this method covers OTHER instances;
        // unblock() updates THIS instance.
        this.cache.unblock(record.repoName(), record.artifact(), record.version());
        // Decrement active blocks metric (O(1), no DB query)
        this.decrementActiveBlocksMetric(record.repoType(), record.repoName());
        // Envelope cache invalidation (coherency): drop cached filtered metadata so next request
        // re-filters with the new block state (block expired → version now visible in metadata).
        this.invalidateEnvelope(record.repoType(), record.repoName(), record.artifact());
        // Invalidate the filtered metadata cache so clients see the
        // unblocked version immediately. Without this, the metadata
        // cache serves the old filtered response (with the version
        // stripped out) until its TTL expires — which can be hours.
        // The L1 Caffeine cache is especially sticky because L2
        // purge doesn't clear it.
        try {
            this.onBlockRemoved.accept(
                record.repoType(), record.repoName(),
                record.artifact(), record.version()
            );
        } catch (final Exception err) {
            EcsLogger.warn("com.auto1.pantera.cooldown")
                .message("Failed to invalidate metadata cache on block expiry")
                .eventCategory("database")
                .eventAction("metadata_cache_invalidate")
                .eventOutcome("failure")
                .field("package.name", record.artifact())
                .error(err)
                .field("log.source", "application")
                .log();
        }
        // Peer fan-out: local L1+L2 are already updated; broadcast so other
        // instances drop their L1 immediately rather than waiting on TTL.
        this.publishDecisionInvalidation(record.repoName(), record.artifact(), record.version());
    }

    /**
     * Release the named version's ACTIVE block, if any.
     *
     * @return The block that was released (empty when nothing was ACTIVE)
     */
    private Optional<DbBlockRecord> unblockSingle(
        final String repoType,
        final String repoName,
        final String artifact,
        final String version,
        final String actor
    ) {
        final Optional<DbBlockRecord> record = this.repository.find(repoType, repoName, artifact, version)
            .filter(value -> value.status() == BlockStatus.ACTIVE);
        record.ifPresent(value -> this.release(value, actor, Instant.now()));
        return record;
    }

    private int unblockAllBlocking(
        final String repoType,
        final String repoName,
        final String actor,
        final List<DbBlockRecord> blocks
    ) {
        final Instant now = Instant.now();
        // Log each active block before the bulk release
        for (final DbBlockRecord record : blocks) {
            EcsLogger.debug("com.auto1.pantera.cooldown")
                .message("Releasing cooldown block (bulk unblock-all): reason=" + record.reason().name()
                    + " blocked_at=" + record.blockedAt()
                    + " blocked_until=" + record.blockedUntil()
                    + " blocked_by=" + record.blockedBy()
                    + " unblocked_by=" + actor
                    + " unblocked_at=" + now)
                .eventCategory("database")
                .eventAction("block_released")
                .userContext(actor)
                .field("package.name", record.artifact())
                .field("package.version", record.version())
                .field("repository.type", repoType)
                .field("repository.name", repoName)
                .field("log.source", "application")
                .log();
        }
        // Single bulk archive+release instead of N individual updates: every
        // unblocked row leaves a MANUAL_UNBLOCK history trail and stays in the
        // live table as INACTIVE, so the release survives decision-cache loss.
        return this.repository.archiveAndReleaseByRepo(
            repoType, repoName, ArchiveReason.MANUAL_UNBLOCK, actor);
    }

    private void release(final DbBlockRecord record, final String actor, final Instant when) {
        EcsLogger.info("com.auto1.pantera.cooldown")
            .message("Releasing cooldown block (manual unblock, kept INACTIVE until"
                + " blocked_until): reason=" + record.reason().name()
                + " blocked_at=" + record.blockedAt()
                + " blocked_until=" + record.blockedUntil()
                + " blocked_by=" + record.blockedBy()
                + " unblocked_by=" + actor
                + " unblocked_at=" + when)
            .eventCategory("database")
            .eventAction("block_released")
            .userContext(actor)
            .field("package.name", record.artifact())
            .field("package.version", record.version())
            .field("repository.type", record.repoType())
            .field("repository.name", record.repoName())
            .field("log.source", "application")
            .log();
        // Archive + mark INACTIVE (not delete): a deleted row let the next
        // evaluation that missed the decision cache re-create the block from
        // the release date, silently undoing the unblock.
        this.repository.archiveAndRelease(
            record.id(),
            ArchiveReason.MANUAL_UNBLOCK,
            actor);
        // Envelope cache invalidation (coherency): drop cached filtered metadata so next request
        // re-filters with the new block state (block released → version now visible in metadata).
        // Mirrors expire(): without this, manual unblock leaves the per-package envelope cache
        // stale until its TTL — clients keep seeing the version stripped out for up to an hour.
        this.invalidateEnvelope(record.repoType(), record.repoName(), record.artifact());
        // Invalidate the filtered metadata cache so clients see the unblocked version
        // immediately. Mirrors expire(): the L1 Caffeine cache is especially sticky because
        // L2 purge doesn't clear it, and the per-adapter metadata cache used by Maven, npm,
        // PyPI, Composer, Helm, etc. would otherwise stay stale for the cache TTL.
        try {
            this.onBlockRemoved.accept(
                record.repoType(), record.repoName(),
                record.artifact(), record.version()
            );
        } catch (final Exception err) {
            EcsLogger.warn("com.auto1.pantera.cooldown")
                .message("Failed to invalidate metadata cache on manual unblock")
                .eventCategory("database")
                .eventAction("metadata_cache_invalidate")
                .eventOutcome("failure")
                .field("package.name", record.artifact())
                .error(err)
                .field("log.source", "application")
                .log();
        }
        // Peer fan-out: local L1+L2 are already updated; broadcast so other instances drop
        // their L1 immediately rather than waiting on TTL.
        this.publishDecisionInvalidation(record.repoName(), record.artifact(), record.version());
    }

    private CooldownBlock toCooldownBlock(final DbBlockRecord record) {
        return new CooldownBlock(
            record.repoType(),
            record.repoName(),
            record.artifact(),
            record.version(),
            record.reason(),
            record.blockedAt(),
            record.blockedUntil(),
            java.util.Collections.emptyList()  // No dependencies tracked anymore
        );
    }

    @Override
    public void markAllBlocked(final String repoType, final String repoName, final String artifact) {
        CompletableFuture.runAsync(() -> {
            try {
                final boolean inserted = this.repository.markAllBlocked(repoType, repoName, artifact);
                if (inserted && CooldownMetrics.isAvailable()) {
                    CooldownMetrics.getInstance().incrementAllBlocked();
                    EcsLogger.debug("com.auto1.pantera.cooldown")
                        .message("Marked package as all-blocked")
                        .eventCategory("database")
                        .eventAction("all_blocked_mark")
                        .field("repository.type", repoType)
                        .field("repository.name", repoName)
                        .field("package.name", artifact)
                        .field("log.source", "application")
                        .log();
                }
                if (inserted) {
                    // Envelope cache invalidation (coherency): drop cached filtered metadata so next
                    // request re-filters with the new block state (all versions now blocked).
                    this.invalidateEnvelope(repoType, repoName, artifact);
                }
            } catch (Exception e) {
                EcsLogger.warn("com.auto1.pantera.cooldown")
                    .message("Failed to mark package as all-blocked")
                    .eventCategory("database")
                    .eventAction("all_blocked_mark")
                    .field("repository.type", repoType)
                    .field("package.name", artifact)
                    .error(e)
                    .field("log.source", "application")
                    .log();
            }
        }, this.executor);
    }

    /**
     * Unmark a package as "all versions blocked" and decrement metric.
     */
    private void unmarkAllBlockedPackage(final String repoType, final String repoName, final String artifact) {
        try {
            final boolean wasBlocked = this.repository.unmarkAllBlocked(repoType, repoName, artifact);
            if (wasBlocked && CooldownMetrics.isAvailable()) {
                CooldownMetrics.getInstance().decrementAllBlocked();
                EcsLogger.debug("com.auto1.pantera.cooldown")
                    .message("Unmarked package as all-blocked")
                    .eventCategory("database")
                    .eventAction("all_blocked_unmark")
                    .field("repository.type", repoType)
                    .field("repository.name", repoName)
                    .field("package.name", artifact)
                    .field("log.source", "application")
                    .log();
            }
            if (wasBlocked) {
                // Envelope cache invalidation (coherency): drop cached filtered metadata so next
                // request re-filters now that the package is no longer universally blocked.
                this.invalidateEnvelope(repoType, repoName, artifact);
            }
        } catch (Exception e) {
            EcsLogger.warn("com.auto1.pantera.cooldown")
                .message("Failed to unmark package as all-blocked")
                .eventCategory("database")
                .eventAction("all_blocked_unmark")
                .field("repository.type", repoType)
                .field("package.name", artifact)
                .error(e)
                .field("log.source", "application")
                .log();
        }
    }

    /**
     * Unmark all all-blocked packages for a repository (called on unblockAll).
     */
    private void unmarkAllBlockedForRepo(final String repoType, final String repoName) {
        try {
            final int count = this.repository.unmarkAllBlockedForRepo(repoType, repoName);
            if (count > 0 && CooldownMetrics.isAvailable()) {
                // Reload from database to ensure accuracy
                final long newTotal = this.repository.countAllBlockedPackages();
                CooldownMetrics.getInstance().setAllBlockedPackages(newTotal);
                EcsLogger.debug("com.auto1.pantera.cooldown")
                    .message(String.format(
                        "Unmarked all-blocked packages for repo: %d packages unmarked", count))
                    .eventCategory("database")
                    .eventAction("all_blocked_unmark_all")
                    .field("repository.type", repoType)
                    .field("repository.name", repoName)
                    .field("log.source", "application")
                    .log();
            }
            if (count > 0) {
                // Envelope cache invalidation (coherency): drop all cached filtered-metadata
                // envelopes for the repo so next requests re-filter with the cleared block state.
                this.invalidateAllEnvelopes(repoType, repoName);
            }
        } catch (Exception e) {
            EcsLogger.warn("com.auto1.pantera.cooldown")
                .message("Failed to unmark all-blocked packages for repo")
                .eventCategory("database")
                .eventAction("all_blocked_unmark_all")
                .field("repository.type", repoType)
                .field("repository.name", repoName)
                .error(e)
                .field("log.source", "application")
                .log();
        }
    }

    /**
     * A result that is answered but not remembered in the decision cache as
     * an ordinary decision: the version could not be checked (its release
     * date could not be looked up), or a block was decided and could not be
     * saved (or another node saved it first). It travels as the failure of
     * the cache lookup, which remembers results only, and {@link #settled}
     * answers it.
     *
     * @since 2.2.21
     */
    private static final class Uncached extends RuntimeException {

        private static final long serialVersionUID = 1L;

        /**
         * Result to answer.
         */
        private final transient CooldownResult answer;

        /**
         * Whether it counts against the circuit breaker (the database failed).
         */
        private final boolean fault;

        /**
         * Ctor.
         *
         * @param answer Result to answer
         * @param fault Whether the database failed
         * @param why What happened
         */
        Uncached(final CooldownResult answer, final boolean fault, final String why) {
            super(why, null, false, false);
            this.answer = answer;
            this.fault = fault;
        }

        CooldownResult result() {
            return this.answer;
        }

        boolean failure() {
            return this.fault;
        }
    }
}
