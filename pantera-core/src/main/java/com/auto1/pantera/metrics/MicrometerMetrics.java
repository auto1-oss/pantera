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
package com.auto1.pantera.metrics;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.Tags;
import io.micrometer.prometheus.PrometheusMeterRegistry;
import com.auto1.pantera.http.log.EcsLogger;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;

/**
 * Micrometer metrics for Pantera.
 * Provides comprehensive observability across all repository types, caches, and upstreams.
 * Uses Micrometer with Prometheus registry for pull-based metrics collection.
 *
 * @since 1.20.2
 */
public final class MicrometerMetrics {

    private static volatile MicrometerMetrics instance;

    private final MeterRegistry registry;

    // === Upstream availability tracking ===
    private final Map<String, AtomicLong> upstreamAvailability = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> consecutiveFailures = new ConcurrentHashMap<>();

    private MicrometerMetrics(final MeterRegistry registry) {
        this.registry = registry;

        EcsLogger.info("com.auto1.pantera.metrics.MicrometerMetrics")
            .message("Micrometer metrics initialized with Prometheus registry")
            .eventCategory("configuration")
            .eventAction("micrometer_metrics_init")
            .eventOutcome("success")
            .field("log.source", "application")
            .log();
    }

    /**
     * Initialize metrics with a MeterRegistry.
     * Should be called once during application startup.
     *
     * @param registry The MeterRegistry to use
     */
    public static void initialize(final MeterRegistry registry) {
        if (instance == null) {
            synchronized (MicrometerMetrics.class) {
                if (instance == null) {
                    instance = new MicrometerMetrics(registry);
                }
            }
        }
    }

    /**
     * Get the singleton instance.
     *
     * @return MicrometerMetrics instance
     * @throws IllegalStateException if not initialized
     */
    public static MicrometerMetrics getInstance() {
        if (instance == null) {
            throw new IllegalStateException("MicrometerMetrics not initialized. Call initialize() first.");
        }
        return instance;
    }

    /**
     * Check if metrics are initialized.
     *
     * @return true if initialized
     */
    public static boolean isInitialized() {
        return instance != null;
    }

    /**
     * Get the MeterRegistry.
     *
     * @return MeterRegistry instance
     */
    public MeterRegistry getRegistry() {
        return this.registry;
    }

    /**
     * Get Prometheus scrape content (if using PrometheusMeterRegistry).
     *
     * @return Prometheus format metrics
     */
    public String getPrometheusMetrics() {
        if (this.registry instanceof PrometheusMeterRegistry) {
            return ((PrometheusMeterRegistry) this.registry).scrape();
        }
        return "";
    }

    // ========== HTTP Request Metrics ==========

    /**
     * Record one HTTP request of all traffic, without repository tags.
     * @param method HTTP method
     * @param statusCode HTTP status code
     * @param durationMs Request duration in milliseconds
     */
    public void recordHttpRequest(String method, String statusCode, long durationMs) {
        Counter.builder("pantera.http.requests")
            .description("Total HTTP requests")
            .tags("method", method, "status_code", statusCode)
            .register(registry)
            .increment();

        Timer.builder("pantera.http.request.duration")
            .description("HTTP request duration")
            .tags("method", method, "status_code", statusCode)
            .register(registry)
            .record(java.time.Duration.ofMillis(durationMs));
    }

    /**
     * Record one request a client sent to a repository. These meters have
     * names of their own: Prometheus keeps one set of tag keys per name, so
     * per-repository series under {@code pantera.http.requests} were dropped.
     * @param method HTTP method
     * @param statusCode HTTP status code
     * @param durationMs Request duration in milliseconds
     * @param repoName Repository name
     * @param repoType Repository type
     */
    public void recordRepoRequest(String method, String statusCode, long durationMs,
                                  String repoName, String repoType) {
        Counter.builder("pantera.repo.requests")
            .description("Requests clients sent to a repository")
            .tags("method", method, "status_code", statusCode,
                "repo_name", repoName, "repo_type", repoType)
            .register(registry)
            .increment();

        Timer.builder("pantera.repo.request.duration")
            .description("Duration of requests clients sent to a repository")
            .tags("method", method, "status_code", statusCode,
                "repo_name", repoName, "repo_type", repoType)
            .register(registry)
            .record(java.time.Duration.ofMillis(durationMs));
    }

    public void recordHttpRequestSize(String method, long bytes) {
        DistributionSummary.builder("pantera.http.request.size.bytes")
            .description("HTTP request body size")
            .tags("method", method)
            .baseUnit("bytes")
            .register(registry)
            .record(bytes);
    }

    public void recordHttpResponseSize(String method, String statusCode, long bytes) {
        DistributionSummary.builder("pantera.http.response.size.bytes")
            .description("HTTP response body size")
            .tags("method", method, "status_code", statusCode)
            .baseUnit("bytes")
            .register(registry)
            .record(bytes);
    }

    // ========== Repository Operation Metrics ==========

    /**
     * Record repository bytes downloaded (total traffic).
     * @param repoName Repository name
     * @param repoType Repository type
     * @param bytes Bytes downloaded
     */
    private void recordRepoBytesDownloaded(String repoName, String repoType, long bytes) {
        Counter.builder("pantera.repo.bytes.downloaded")
            .description("Total bytes downloaded from repository")
            .tags("repo_name", repoName, "repo_type", repoType)
            .baseUnit("bytes")
            .register(registry)
            .increment(bytes);
    }

    /**
     * Record repository bytes uploaded (total traffic).
     * @param repoName Repository name
     * @param repoType Repository type
     * @param bytes Bytes uploaded
     */
    private void recordRepoBytesUploaded(String repoName, String repoType, long bytes) {
        Counter.builder("pantera.repo.bytes.uploaded")
            .description("Total bytes uploaded to repository")
            .tags("repo_name", repoName, "repo_type", repoType)
            .baseUnit("bytes")
            .register(registry)
            .increment(bytes);
    }

    public void recordDownload(String repoName, String repoType, long sizeBytes) {
        Counter.builder("pantera.artifact.downloads")
            .description("Artifact download count")
            .tags("repo_name", repoName, "repo_type", repoType)
            .register(registry)
            .increment();

        if (sizeBytes > 0) {
            DistributionSummary.builder("pantera.artifact.size.bytes")
                .description("Artifact size distribution")
                .tags("repo_name", repoName, "repo_type", repoType, "operation", "download")
                .baseUnit("bytes")
                .register(registry)
                .record(sizeBytes);

            // Also record total traffic
            recordRepoBytesDownloaded(repoName, repoType, sizeBytes);
        }
    }

    public void recordUpload(String repoName, String repoType, long sizeBytes) {
        Counter.builder("pantera.artifact.uploads")
            .description("Artifact upload count")
            .tags("repo_name", repoName, "repo_type", repoType)
            .register(registry)
            .increment();

        if (sizeBytes > 0) {
            DistributionSummary.builder("pantera.artifact.size.bytes")
                .description("Artifact size distribution")
                .tags("repo_name", repoName, "repo_type", repoType, "operation", "upload")
                .baseUnit("bytes")
                .register(registry)
                .record(sizeBytes);

            // Also record total traffic
            recordRepoBytesUploaded(repoName, repoType, sizeBytes);
        }
    }

    public void recordMetadataOperation(String repoName, String repoType, String operation) {
        Counter.builder("pantera.metadata.operations")
            .description("Metadata operations count")
            .tags("repo_name", repoName, "repo_type", repoType, "operation", operation)
            .register(registry)
            .increment();
    }

    public void recordMetadataGenerationDuration(String repoName, String repoType, long durationMs) {
        Timer.builder("pantera.metadata.generation.duration")
            .description("Metadata generation duration")
            .tags("repo_name", repoName, "repo_type", repoType)
            .register(registry)
            .record(java.time.Duration.ofMillis(durationMs));
    }

    // ========== Sign-in Metrics ==========

    /**
     * A password check sent to an external identity provider.
     * @param provider Provider type: {@code okta}, {@code keycloak},
     *  {@code github}
     * @param outcome {@code accepted}, {@code rejected}, {@code refused} or
     *  {@code unavailable}
     */
    public void recordProviderCheck(final String provider, final String outcome) {
        Counter.builder("pantera.auth.provider.checks")
            .description("Password checks sent to an external identity provider")
            .tags("provider", provider, "outcome", outcome)
            .register(this.registry)
            .increment();
    }

    /**
     * A login that was refused without being checked.
     * @param reason Why: {@code login_delayed}, {@code sign_in_paused},
     *  {@code account_locked} or {@code sign_in_busy}
     */
    public void recordLoginRefused(final String reason) {
        Counter.builder("pantera.auth.login.refused")
            .description("Logins refused by the login delay, the sign-in pause or the account lock")
            .tags("reason", reason)
            .register(this.registry)
            .increment();
    }

    /**
     * An API key that was rejected.
     * @param reason Why: {@code api_key_expired}, {@code api_key_revoked},
     *  {@code api_key_refused} or {@code api_key_unknown}
     */
    public void recordApiKeyRejected(final String reason) {
        Counter.builder("pantera.auth.api_key.rejected")
            .description("API keys rejected, by reason")
            .tags("reason", reason)
            .register(this.registry)
            .increment();
    }

    /**
     * A sign-in whose password was accepted but whose second factor was not
     * confirmed.
     */
    public void recordSecondFactorFailure() {
        Counter.builder("pantera.auth.second_factor.failures")
            .description("Sign-ins whose second factor was not confirmed")
            .register(this.registry)
            .increment();
    }

    /**
     * Password sign-in of a user was paused after unconfirmed second factors.
     */
    public void recordSignInPause() {
        Counter.builder("pantera.auth.sign_in.pauses")
            .description("Password sign-ins paused after unconfirmed second factors")
            .register(this.registry)
            .increment();
    }

    /**
     * A user was locked after failed logins.
     */
    public void recordAccountLock() {
        Counter.builder("pantera.auth.account.locks")
            .description("Users locked after failed logins")
            .register(this.registry)
            .increment();
    }

    /**
     * Locks that ended.
     * @param cause How: {@code admin}, {@code automatic} or {@code lock_off}
     * @param count Number of locks
     */
    public void recordAccountUnlock(final String cause, final int count) {
        Counter.builder("pantera.auth.account.unlocks")
            .description("Account locks that ended")
            .tags("cause", cause)
            .register(this.registry)
            .increment(count);
    }

    // ========== Cache Metrics ==========

    public void recordCacheHit(String cacheType, String cacheTier) {
        Counter.builder("pantera.cache.requests")
            .description("Cache requests")
            .tags("cache_type", cacheType, "cache_tier", cacheTier, "result", "hit")
            .register(registry)
            .increment();
    }

    public void recordCacheMiss(String cacheType, String cacheTier) {
        Counter.builder("pantera.cache.requests")
            .description("Cache requests")
            .tags("cache_type", cacheType, "cache_tier", cacheTier, "result", "miss")
            .register(registry)
            .increment();
    }

    public void recordCacheEviction(String cacheType, String cacheTier, String reason) {
        Counter.builder("pantera.cache.evictions")
            .description("Cache evictions")
            .tags("cache_type", cacheType, "cache_tier", cacheTier, "reason", reason)
            .register(registry)
            .increment();
    }

    public void recordCacheError(String cacheType, String cacheTier, String errorType) {
        Counter.builder("pantera.cache.errors")
            .description("Cache errors")
            .tags("cache_type", cacheType, "cache_tier", cacheTier, "error_type", errorType)
            .register(registry)
            .increment();
    }

    public void recordCacheOperationDuration(String cacheType, String cacheTier, String operation, long durationMs) {
        Timer.builder("pantera.cache.operation.duration")
            .description("Cache operation latency")
            .tags("cache_type", cacheType, "cache_tier", cacheTier, "operation", operation)
            .register(registry)
            .record(java.time.Duration.ofMillis(durationMs));
    }

    public void recordCacheDeduplication(String cacheType, String cacheTier) {
        Counter.builder("pantera.cache.deduplications")
            .description("Deduplicated cache requests")
            .tags("cache_type", cacheType, "cache_tier", cacheTier)
            .register(registry)
            .increment();
    }

    // ========== Publish-Date Registry Metrics ==========

    /**
     * Records one publish-date lookup outcome.
     *
     * @param repoType repo type ("maven", "npm", ...)
     * @param outcome  one of: l1_hit, l2_hit, source_hit, source_miss, source_error
     * @param durationMs total time spent in {@code publishDate(...)} for this call
     */
    public void recordPublishDateLookup(
        final String repoType, final String outcome, final long durationMs
    ) {
        Timer.builder("pantera.publish_date.lookup")
            .description("Publish-date registry lookup latency")
            .tags("repository.type", repoType, "outcome", outcome)
            .register(registry)
            .record(java.time.Duration.ofMillis(durationMs));
    }

    // ========== Storage Metrics ==========

    public void recordStorageOperation(String operation, String result, long durationMs) {
        Counter.builder("pantera.storage.operations")
            .description("Storage operations count")
            .tags("operation", operation, "result", result)
            .register(registry)
            .increment();

        Timer.builder("pantera.storage.operation.duration")
            .description("Storage operation duration")
            .tags("operation", operation, "result", result)
            .register(registry)
            .record(java.time.Duration.ofMillis(durationMs));
    }

    // ========== WS1.6: BlobStore-tier + cache-tier metrics (spec sect 3.G) ==========
    //
    // Distinct from recordStorageOperation() above (that one meters the
    // FileStorage-oriented Storage interface verbs -- exists/value/save/...
    // with no backend dimension). These meter the BlobStore interface's own
    // verbs (get/head/put/delete/list) plus a bounded `backend` dimension,
    // recorded by MeteredBlobStore (pantera-storage-core) via the
    // BlobStoreMetricsCollector dependency-inversion seam -- see
    // BlobStoreMetricsRecorder, the bridge installed at boot.

    /**
     * Record one {@code BlobStore}-tier call (GET/HEAD/PUT/DELETE/LIST).
     * Emits {@code pantera_storage_blobstore_requests_total{backend,
     * operation, outcome}} (count) and {@code
     * pantera_storage_blobstore_request_duration_seconds{backend, operation,
     * outcome}} (latency, transfer SLO ladder -- see {@code VertxMain}).
     *
     * @param backend Bounded backend kind (e.g. {@code "s3"}).
     * @param operation Bounded {@code BlobStore} verb (e.g. {@code "get"}).
     * @param outcome Bounded outcome: {@code "success"}, {@code "throttled"},
     *  or {@code "error"}.
     * @param durationMs Call duration in milliseconds.
     * @since 2.3.0
     */
    public void recordBlobStoreOperation(
        final String backend, final String operation, final String outcome, final long durationMs
    ) {
        Counter.builder("pantera.storage.blobstore.requests")
            .description("BlobStore-tier (S3 and compatible) calls, labelled by backend kind, "
                + "operation, and outcome. Zero on a cache.mode:index hit by design -- only "
                + "calls that actually reach the object store are counted here.")
            .tags("backend", backend, "operation", operation, "outcome", outcome)
            .register(registry)
            .increment();
        Timer.builder("pantera.storage.blobstore.request.duration")
            .description("BlobStore-tier call latency, labelled by backend kind, operation, and outcome.")
            .tags("backend", backend, "operation", operation, "outcome", outcome)
            .register(registry)
            .record(java.time.Duration.ofMillis(durationMs));
    }

    /**
     * Record bytes freed by one WS1.4 index-driven eviction (the "eviction
     * bytes/sec" metric WS1.4 deferred -- a rate is a query-time {@code
     * rate()} over this monotonic counter). Emits {@code
     * pantera_cache_eviction_bytes_total{cache_type, cache_tier}}.
     *
     * @param cacheType Bounded cache type (e.g. {@code "blob_disk"}).
     * @param cacheTier Bounded cache tier (e.g. {@code "disk"}).
     * @param bytes Bytes freed.
     * @since 2.3.0
     */
    public void recordCacheEvictionBytes(final String cacheType, final String cacheTier, final long bytes) {
        Counter.builder("pantera.cache.eviction.bytes")
            .description("Bytes freed by cache eviction. Chart rate() for an eviction-bytes/sec panel.")
            .tags("cache_type", cacheType, "cache_tier", cacheTier)
            .baseUnit("bytes")
            .register(registry)
            .increment(bytes);
    }

    /**
     * Record a WS1.5 cross-node storage-cache invalidation lifecycle event
     * (the publish/receive/drop metrics WS1.5 deferred). Emits {@code
     * pantera_storage_invalidation_total{stage, outcome}}.
     *
     * @param stage One of {@code "published"} (this node sent one), {@code
     *  "received"} (this node's bus delivered one to its listeners), or
     *  {@code "applied"} (a {@code CachedBlobStorage} listener actually
     *  dropped its local entry as a result).
     * @param outcome Bounded, stage-specific outcome -- for {@code
     *  "received"}: {@code "ok"}/{@code "malformed"}; for {@code "applied"}:
     *  {@code "applied"}/{@code "ignored_pending_write"}/{@code
     *  "ignored_superseded_by_local_write"}/{@code "ignored_not_cached"}.
     * @since 2.3.0
     */
    public void recordStorageInvalidation(final String stage, final String outcome) {
        Counter.builder("pantera.storage.invalidation")
            .description("WS1.5 cross-node cache-invalidation lifecycle: publish (sender), "
                + "receive (bus delivery, incl. malformed-message drops), and apply "
                + "(CachedBlobStorage's own accept/ignore decision).")
            .tags("stage", stage, "outcome", outcome)
            .register(registry)
            .increment();
    }

    /**
     * Record a WS1.7 (spec &sect;3.B2) presigned-direct-download serving
     * decision for one redirect-eligible byte-object GET (Docker blob GET is
     * the first wired route -- see docker-adapter's {@code GetBlobsSlice}).
     * Emits {@code pantera_storage_download_decision_total{repo_name,
     * decision}} -- both dashboards WS7 wants come from this one counter:
     * the "presign issuance rate" is the rate of {@code decision="redirect"},
     * and the "redirect-vs-stream ratio" is {@code redirect} vs {@code
     * stream}'s relative share. Never recorded for metadata routes -- those
     * are never wired to reach this call at all.
     *
     * @param repoName Bounded repo name ({@code RepoNameMeterFilter} caps
     *  cardinality).
     * @param decision {@code "redirect"} (a presigned {@code 302} was
     *  issued) or {@code "stream"} (bytes were served through Pantera --
     *  either the repo's configured {@code download-mode} is {@code
     *  stream}, or a {@code redirect}/{@code auto} attempt fell back because
     *  the object was not durably present or presigning was not configured).
     * @since 2.3.0
     */
    public void recordDownloadDecision(final String repoName, final String decision) {
        Counter.builder("pantera.storage.download.decision")
            .description("WS1.7 presigned-direct-download serving decision per redirect-eligible "
                + "byte GET: \"redirect\" (302 to a presigned URL, zero blob-store round trip on "
                + "Pantera's side) or \"stream\" (bytes served through Pantera -- explicit stream "
                + "mode, or a redirect/auto fallback). Feeds both the redirect-vs-stream ratio and "
                + "the presign issuance rate panels.")
            .tags("repo_name", repoName, "decision", decision)
            .register(registry)
            .increment();
    }

    // ========== Proxy & Upstream Metrics ==========

    public void recordProxyRequest(String repoName, String upstream, String result, long durationMs) {
        Counter.builder("pantera.proxy.requests")
            .description("Proxy upstream requests")
            .tags("repo_name", repoName, "upstream", upstream, "result", result)
            .register(registry)
            .increment();

        Timer.builder("pantera.proxy.request.duration")
            .description("Proxy upstream request duration")
            .tags("repo_name", repoName, "upstream", upstream, "result", result)
            .register(registry)
            .record(java.time.Duration.ofMillis(durationMs));
    }

    public void recordUpstreamLatency(String upstream, String result, long durationMs) {
        Timer.builder("pantera.upstream.latency")
            .description("Upstream request latency")
            .tags("upstream", upstream, "result", result)
            .register(registry)
            .record(java.time.Duration.ofMillis(durationMs));
    }

    public void recordUpstreamError(String repoName, String upstream, String errorType) {
        Counter.builder("pantera.upstream.errors")
            .description("Upstream errors")
            .tags("repo_name", repoName, "upstream", upstream, "error_type", errorType)
            .register(registry)
            .increment();

        // Track consecutive failures
        consecutiveFailures.computeIfAbsent(upstream, k -> new AtomicLong(0)).incrementAndGet();
    }

    public void recordUpstreamSuccess(String upstream) {
        // Reset consecutive failures on success
        AtomicLong failures = consecutiveFailures.get(upstream);
        if (failures != null) {
            failures.set(0);
        }
    }

    public void setUpstreamAvailability(String upstream, boolean available) {
        upstreamAvailability.computeIfAbsent(upstream, k -> {
            AtomicLong gauge = new AtomicLong(0);
            Gauge.builder("pantera.upstream.available", gauge, AtomicLong::get)
                .description("Upstream availability (1=available, 0=unavailable)")
                .tags("upstream", upstream)
                .register(registry);
            return gauge;
        }).set(available ? 1 : 0);
    }

    // ========== Group Repository Metrics ==========

    public void recordGroupRequest(String groupName, String result) {
        Counter.builder("pantera.group.requests")
            .description("Group repository requests")
            .tags("group_name", groupName, "result", result)
            .register(registry)
            .increment();
    }

    public void recordGroupMemberRequest(String groupName, String memberName, String result) {
        Counter.builder("pantera.group.member.requests")
            .description("Group member requests")
            .tags("group_name", groupName, "member_name", memberName, "result", result)
            .register(registry)
            .increment();
    }

    public void recordGroupMemberLatency(String groupName, String memberName, String result, long durationMs) {
        Timer.builder("pantera.group.member.latency")
            .description("Group member request latency")
            .tags("group_name", groupName, "member_name", memberName, "result", result)
            .register(registry)
            .record(java.time.Duration.ofMillis(durationMs));
    }

    public void recordGroupResolutionDuration(String groupName, long durationMs) {
        Timer.builder("pantera.group.resolution.duration")
            .description("Group resolution duration")
            .tags("group_name", groupName)
            .register(registry)
            .record(java.time.Duration.ofMillis(durationMs));
    }

    /**
     * Record the duration of a single phase inside the group-resolution
     * handler chain (Phase 7.5 profiler instrumentation).
     *
     * <p>Emits {@code pantera_handler_phase_seconds{group_name,phase}} so
     * dashboards can compute per-phase wall contribution as
     * {@code phase_sum / total_count}. Phases overlap when async work runs
     * concurrently — the sum across phases will exceed wall time when this
     * happens, which is itself a useful signal.
     *
     * @param groupName group repository name
     * @param phase     phase name (e.g. {@code "index_lookup"},
     *                  {@code "targeted_local_read"},
     *                  {@code "proxy_only_fanout"},
     *                  {@code "full_two_phase_fanout"})
     * @param durationNs phase duration in nanoseconds
     */
    public void recordHandlerPhaseDuration(
        final String groupName, final String phase, final long durationNs
    ) {
        Timer.builder("pantera.handler.phase")
            .description("Per-stage latency inside the group-resolution handler "
                + "(Phase 7.5 profiler instrumentation)")
            .tags("group_name", groupName, "phase", phase)
            .register(registry)
            .record(java.time.Duration.ofNanos(durationNs));
    }

    /**
     * Record per-phase latency on a proxy cache slice
     * ({@link com.auto1.pantera.http.cache.BaseCachedProxySlice}).
     *
     * <p>Emits {@code pantera_proxy_phase_seconds{repo_name,phase}} so we
     * can decompose the in-pantera per-request handler time on the
     * member-slice side (cache-hit serve, pre-process branch, fetch-direct,
     * etc.) — the missing half of the Phase 7.5 profiler.
     *
     * @param repoName  repository name (e.g. {@code "maven_proxy"})
     * @param phase     phase name (e.g. {@code "cache_first_flow"})
     * @param durationNs phase duration in nanoseconds
     */
    public void recordProxyPhaseDuration(
        final String repoName, final String phase, final long durationNs
    ) {
        Timer.builder("pantera.proxy.phase")
            .description("Per-stage latency inside the proxy cache slice "
                + "(Phase 7.5 profiler instrumentation)")
            .tags("repo_name", repoName, "phase", phase)
            .register(registry)
            .record(java.time.Duration.ofNanos(durationNs));
    }

    // ========== M1 (Finding #8): Outbound observability foundation ==========
    //
    // Every outbound request (foreground proxy, cooldown HEAD, metadata
    // refresh — and historically prefetch, deleted in M2) increments one of
    // these counters. The amplification ratio
    //   sum(rate(pantera_upstream_requests_total[5m]))
    //     /
    //   sum(rate(pantera_http_requests_total{result="success"}[5m]))
    // is the primary gate the perf harness enforces: any sustained value
    // above 1.5 is a regression. See analysis/plan/v1/PLAN.md milestone M1.

    /**
     * Record an outbound HTTP request to an upstream host.
     *
     * <p>Emits {@code pantera_upstream_requests_total{upstream_host, caller_tag,
     * outcome}} so dashboards can compute amplification ratio and per-source
     * outbound mix. The {@code outcome} label buckets status codes into
     * coarse groups + isolates {@code 429} for the rate-limit alerting path.
     *
     * <p>Also records latency under
     * {@code pantera_upstream_request_duration_seconds} with the same labels.
     *
     * @param upstreamHost the host of the upstream server (e.g.
     *     {@code "repo1.maven.org"}). Used as the {@code upstream_host} label.
     * @param callerTag    one of {@code "foreground"}, {@code "cooldown_head"},
     *     {@code "metadata_refresh"} — identifies which Pantera subsystem
     *     issued the outbound request. Defaulted from the
     *     {@code RequestContext.KEY_CALLER_TAG} ThreadContext entry by the
     *     calling slice.
     * @param outcome      one of {@code "2xx"}, {@code "3xx"}, {@code "4xx"},
     *     {@code "429"}, {@code "5xx"}, {@code "timeout"},
     *     {@code "connect_error"}, {@code "error"}. The {@code "429"} bucket
     *     is isolated for alerting.
     * @param durationMs   wall-clock duration of the upstream call in
     *     milliseconds (request send → response received).
     */
    public void recordOutboundRequest(
        final String upstreamHost,
        final String callerTag,
        final String outcome,
        final long durationMs
    ) {
        Counter.builder("pantera.upstream.requests.total")
            .description("Outbound HTTP requests to upstream registries, "
                + "labelled by caller subsystem and outcome bucket. "
                + "Drives the amplification-ratio alert.")
            .tags(
                "upstream_host", upstreamHost,
                "caller_tag", callerTag,
                "outcome", outcome
            )
            .register(registry)
            .increment();
        Timer.builder("pantera.upstream.request.duration")
            .description("Outbound HTTP request latency to upstream registries.")
            .tags(
                "upstream_host", upstreamHost,
                "caller_tag", callerTag,
                "outcome", outcome
            )
            .register(registry)
            .record(java.time.Duration.ofMillis(durationMs));
    }

    /**
     * Record an upstream {@code 429 Too Many Requests} response. Primary
     * alerting signal for "Maven Central / npm registry / packagist /
     * etc. is rate-limiting us."
     *
     * <p>Emits {@code pantera_proxy_429_total{upstream_host, repo_name}}.
     * Operators should alert on
     * {@code sum(increase(pantera_proxy_429_total[10m])) > 0} per host
     * — any sustained 429 from a known-throttling upstream means our
     * rate limiter is set too high or our amplification ratio is above 1.
     *
     * <p>Called from {@code JettyClientSlice} in addition to
     * {@link #recordOutboundRequest} (the latter buckets the same response
     * under {@code outcome="429"} for amplification context).
     *
     * @param upstreamHost host that returned 429 (e.g. {@code "repo1.maven.org"}).
     * @param repoName     repository the foreground request was for
     *     (e.g. {@code "maven_proxy"}); read from
     *     {@code ThreadContext.get(RequestContext.KEY_REPO_NAME)} by the
     *     caller. Pass {@code "unknown"} when not available.
     */
    public void recordUpstream429(final String upstreamHost, final String repoName) {
        Counter.builder("pantera.proxy.429.total")
            .description("Upstream 429 Too Many Requests responses received, "
                + "labelled by upstream host and originating repo. Primary "
                + "throttling alert signal.")
            .tags("upstream_host", upstreamHost, "repo_name", repoName)
            .register(registry)
            .increment();
    }

    /**
     * Record a self-imposed outbound rate-limit hit. Differs from
     * {@link #recordUpstream429}: this fires when Pantera's local
     * token-bucket gate denied an outbound request before it left the
     * JVM (M3 of {@code analysis/plan/v1/PLAN.md}). A non-zero count
     * here is normal — it means the limiter is doing its job; a
     * sustained high rate means the bucket size is too small for the
     * legitimate workload.
     *
     * <p>Emits {@code pantera_outbound_rate_limited_total{upstream_host,
     * reason}}. {@code reason} ∈ {@code "gate_closed"}
     * (per-host 429 / Retry-After gate is open) or {@code "bucket_empty"}
     * (steady-state RPS cap hit, gate is open).
     *
     * @param upstreamHost host whose limit was hit.
     * @param reason {@code "gate_closed"} or {@code "bucket_empty"}.
     * @since 2.2.0
     */
    public void recordOutboundRateLimited(final String upstreamHost, final String reason) {
        Counter.builder("pantera.outbound.rate_limited.total")
            .description("Outbound requests denied by Pantera's own per-host token-bucket "
                + "or 429 gate. Sustained non-zero rate hints the bucket is undersized "
                + "for legitimate traffic.")
            .tags("upstream_host", upstreamHost, "reason", reason)
            .register(registry)
            .increment();
    }

    /**
     * Per-host registry of circuit-breaker {@link BooleanSupplier}s that
     * back the {@code pantera_circuit_breaker_state} gauge. Serves two
     * purposes:
     *
     * <ol>
     *   <li><b>Idempotency.</b> {@link io.micrometer.core.instrument.MeterRegistry}
     *       does NOT deduplicate {@code register()} calls; registering the
     *       same gauge twice produces ambiguous scrapes. Presence of the
     *       key is the "already registered" signal.</li>
     *   <li><b>Strong reference retention.</b> Micrometer holds the
     *       second-arg state object of {@code Gauge.builder(name, obj, fn)}
     *       via a {@link java.lang.ref.WeakReference}. If the
     *       {@code BooleanSupplier} we pass is only referenced from the
     *       caller's stack at register time, GC clears it and the gauge
     *       returns {@code NaN} on every subsequent scrape. Storing the
     *       supplier here keeps it strongly reachable for the JVM lifetime.</li>
     * </ol>
     */
    private final Map<String, BooleanSupplier> circuitBreakerGaugeHosts = new ConcurrentHashMap<>();

    /**
     * Register a polling gauge {@code pantera_circuit_breaker_state{upstream_host}}
     * for the given host. The gauge reads from the supplied
     * {@link BooleanSupplier} on every scrape, so it reflects the live
     * state of the breaker (including auto-close after the block window
     * elapses) without needing explicit transition events.
     *
     * <p>Idempotent: calling with the same host twice registers the
     * gauge exactly once. The {@code BooleanSupplier} passed on
     * subsequent calls is ignored.
     *
     * @param upstreamHost upstream host this breaker protects.
     * @param isOpen supplier returning {@code true} when the breaker
     *     is currently open (blocking outbound calls).
     * @since 2.2.0 (T-P02b)
     */
    public void registerCircuitBreakerStateGauge(
        final String upstreamHost, final BooleanSupplier isOpen
    ) {
        // putIfAbsent + retained reference: the map STRONGLY holds the
        // BooleanSupplier so Micrometer's WeakReference inside the gauge
        // cannot clear it. Without this, the lambda goes out of scope
        // after this method returns and every subsequent scrape returns
        // NaN. Re-register attempts are no-ops (idempotent by host).
        final BooleanSupplier prev =
            this.circuitBreakerGaugeHosts.putIfAbsent(upstreamHost, isOpen);
        if (prev != null) {
            return;
        }
        Gauge.builder(
                "pantera.circuit_breaker.state",
                isOpen,
                supplier -> supplier.getAsBoolean() ? 1.0 : 0.0
            )
            .description("Per-upstream circuit-breaker state (1=open, 0=closed). "
                + "Open means outbound calls fast-fail with a synthetic 502. Sustained "
                + "open is a primary alert signal — surfaces upstream brokenness "
                + "before the rate-limit gate would.")
            .tags("upstream_host", upstreamHost)
            .register(registry);
    }

    /**
     * Increment {@code pantera_circuit_breaker_trips_total{upstream_host}}.
     * Fires once per state transition from closed → open. A trip burst
     * (several trips in quick succession) indicates either a real
     * upstream outage or a flapping connection — the rate of this
     * counter is the canonical "breaker is doing work" signal.
     *
     * @param upstreamHost host whose breaker tripped.
     * @since 2.2.0 (T-P02b)
     */
    public void recordCircuitBreakerTrip(final String upstreamHost) {
        Counter.builder("pantera.circuit_breaker.trips.total")
            .description("Circuit-breaker trip events per upstream host. A trip is a "
                + "transition from closed to open; sustained trip rate indicates "
                + "upstream brokenness or flap.")
            .tags("upstream_host", upstreamHost)
            .register(registry)
            .increment();
    }

    /**
     * Increment {@code pantera_circuit_breaker_fastfail_total{upstream_host}}.
     * Fires every time a client request hits an open breaker and receives
     * a synthesised 502 without reaching the upstream. High fast-fail
     * counts during an outage are EXPECTED — they prove the breaker is
     * absorbing the would-be amplification.
     *
     * @param upstreamHost host whose breaker fast-failed the request.
     * @since 2.2.0 (T-P02b)
     */
    public void recordCircuitBreakerFastfail(final String upstreamHost) {
        Counter.builder("pantera.circuit_breaker.fastfail.total")
            .description("Synthetic 502 responses returned by the circuit-breaker "
                + "fast-fail path. High counts during an outage are expected and "
                + "indicate the breaker is suppressing upstream amplification.")
            .tags("upstream_host", upstreamHost)
            .register(registry)
            .increment();
    }

    /**
     * Increment {@code pantera_bulkhead_overflow_total{repo}}. Fires every
     * time a request hits the per-repo bulkhead while its semaphore is
     * full and gets fast-failed with a 503. The rate of this counter is
     * the canonical "this repo is saturating" alert signal.
     *
     * @param repo repository name whose bulkhead rejected the request.
     * @since 2.2.0 (T-P12)
     */
    public void recordBulkheadOverflow(final String repo) {
        Counter.builder("pantera.bulkhead.overflow.total")
            .description("Per-repo bulkhead refusals: a 503 with Retry-After was returned "
                + "because no permit came free within the wait bound, or too many requests "
                + "were already waiting. Non-zero means the repository is overloaded.")
            .tags("repo", repo)
            .register(registry)
            .increment();
    }

    /**
     * Strong references to per-repo AIMD permit suppliers, mirroring the
     * circuit-breaker pattern above. Micrometer holds gauges weakly; without
     * this map the supplier lambda is GC'd after registration and the gauge
     * scrapes NaN forever.
     */
    private final Map<String, IntSupplier> bulkheadPermitsSuppliers = new ConcurrentHashMap<>();

    /**
     * Register a polling gauge {@code pantera_bulkhead_permits_current{repo}}
     * that reflects the current AIMD-tuned permit ceiling for the given
     * repository. Idempotent per repo — the first registration wins.
     *
     * @param repo Repository name.
     * @param permitsSupplier Supplier returning the current permit ceiling.
     * @since 2.2.0
     */
    public void registerBulkheadPermitsGauge(
        final String repo, final IntSupplier permitsSupplier
    ) {
        final IntSupplier prev =
            this.bulkheadPermitsSuppliers.putIfAbsent(repo, permitsSupplier);
        if (prev != null) {
            return;
        }
        Gauge.builder(
                "pantera.bulkhead.permits.current",
                permitsSupplier,
                IntSupplier::getAsInt
            )
            .description("Current permit ceiling of the per-repo bulkhead: the number of "
                + "requests of the repository that run at the same time. Grows from "
                + "initial_permits to max_permits and does not fall.")
            .tags("repo", repo)
            .register(registry);
    }

    /**
     * Strong references to the per-repo suppliers of the waiting-request
     * gauge; Micrometer holds gauges weakly.
     */
    private final Map<String, IntSupplier> bulkheadWaitingSuppliers = new ConcurrentHashMap<>();

    /**
     * Register a polling gauge {@code pantera_bulkhead_waiting{repo}}: the
     * requests of a repository that wait for a bulkhead permit right now.
     * Idempotent per repo — the first registration wins.
     *
     * @param repo Repository name.
     * @param waitingSupplier Supplier returning the number of waiting requests.
     * @since 2.2.12
     */
    public void registerBulkheadWaitingGauge(
        final String repo, final IntSupplier waitingSupplier
    ) {
        if (this.bulkheadWaitingSuppliers.putIfAbsent(repo, waitingSupplier) == null) {
            Gauge.builder(
                    "pantera.bulkhead.waiting",
                    waitingSupplier,
                    IntSupplier::getAsInt
                )
                .description("Requests waiting for a permit of the per-repo bulkhead. "
                    + "Above zero means the repository gets more concurrent requests than "
                    + "it has permits; they are served as permits come free.")
                .tags("repo", repo)
                .register(registry);
        }
    }

    /**
     * Increment {@code pantera_bulkhead_ramp_events_total{repo,direction}}.
     * Fires once per AIMD step that actually changed the permit ceiling.
     *
     * @param repo Repository name.
     * @param direction Either {@code "up"} (additive increase) or {@code "down"} (multiplicative decrease).
     * @since 2.2.0
     */
    public void recordBulkheadRampEvent(final String repo, final String direction) {
        Counter.builder("pantera.bulkhead.ramp.events.total")
            .description("Per-repo permit-ceiling adjustments. Up = a window without failed "
                + "requests raised the ceiling. The ceiling is not lowered, so no \"down\" "
                + "event is recorded since 2.2.12.")
            .tags("repo", repo, "direction", direction)
            .register(registry)
            .increment();
    }

    /**
     * Bucket a response status code into a coarse outcome label.
     * Isolates {@code 429} from the rest of {@code 4xx} for the alerting
     * path.
     *
     * @param statusCode HTTP status code from the upstream response.
     * @return one of {@code "2xx"}, {@code "3xx"}, {@code "4xx"},
     *     {@code "429"}, {@code "5xx"}, or {@code "unknown"}.
     */
    public static String outcomeBucket(final int statusCode) {
        if (statusCode == 429) {
            return "429";
        }
        if (statusCode >= 200 && statusCode < 300) {
            return "2xx";
        }
        if (statusCode >= 300 && statusCode < 400) {
            return "3xx";
        }
        if (statusCode >= 400 && statusCode < 500) {
            return "4xx";
        }
        if (statusCode >= 500 && statusCode < 600) {
            return "5xx";
        }
        return "unknown";
    }

    /**
     * Bucket an upstream-call failure into a coarse outcome label.
     *
     * @param failure the {@link Throwable} surfaced from the Jetty client.
     *     {@code null} returns {@code "error"} as a safe default.
     * @return one of {@code "timeout"}, {@code "connect_error"},
     *     {@code "error"}.
     */
    public static String outcomeFromFailure(final Throwable failure) {
        if (failure == null) {
            return "error";
        }
        if (failure instanceof java.util.concurrent.TimeoutException) {
            return "timeout";
        }
        if (failure instanceof java.net.ConnectException
            || failure instanceof java.net.SocketException) {
            return "connect_error";
        }
        // Jetty wraps connection failures sometimes; check the cause too.
        final Throwable cause = failure.getCause();
        if (cause instanceof java.net.ConnectException
            || cause instanceof java.net.SocketException) {
            return "connect_error";
        }
        if (cause instanceof java.util.concurrent.TimeoutException) {
            return "timeout";
        }
        return "error";
    }
}

