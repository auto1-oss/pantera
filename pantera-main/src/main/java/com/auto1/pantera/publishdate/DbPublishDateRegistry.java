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
package com.auto1.pantera.publishdate;

import com.auto1.pantera.http.log.EcsLogger;
import com.auto1.pantera.metrics.MicrometerMetrics;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/**
 * Default {@link PublishDateRegistry}: Caffeine L1 + Postgres L2 + per-ecosystem
 * {@link PublishDateSource} fallback. Rows are immutable; absence is not cached.
 *
 * @since 2.2.0
 */
public final class DbPublishDateRegistry implements PublishDateRegistry {

    private static final String SELECT_SQL =
        "SELECT published_at FROM artifact_publish_dates "
        + "WHERE repo_type = ? AND name = ? AND version = ?";

    private static final String INSERT_SQL =
        "INSERT INTO artifact_publish_dates (repo_type, name, version, published_at, source) "
        + "VALUES (?, ?, ?, ?, ?) "
        + "ON CONFLICT (repo_type, name, version) DO NOTHING";

    private final DataSource ds;
    private final Map<String, PublishDateSource> sourcesByRepoType;
    private final Cache<CacheKey, Instant> l1;
    /**
     * Short-TTL cache of recent source answers without a date: presence
     * means "the source just said it has no date, don't ask again for
     * {@link #NEGATIVE_TTL}".
     */
    private final Cache<CacheKey, Boolean> negativeL1;

    /**
     * Short-TTL cache of recent fetch failures. Avoids hammering a slow or
     * unreachable upstream registry once we know it's not answering for a
     * given (repoType, name, version): for {@link #NEGATIVE_TTL} a lookup
     * fails at once with the remembered failure. A failure is never an
     * empty answer: cooldown cannot check a version whose date lookup
     * failed.
     */
    private final Cache<CacheKey, PublishDateUnavailable> failedL1;
    private static final java.time.Duration NEGATIVE_TTL = java.time.Duration.ofSeconds(60);

    /**
     * Limits the record of a failed source fetch to one per repository
     * type, package and minute.
     */
    private static final com.auto1.pantera.http.log.LogThrottle FETCH_FAILURES =
        new com.auto1.pantera.http.log.LogThrottle(java.time.Duration.ofMinutes(1), 1024);

    /**
     * In-flight upstream lookups, keyed by {@link CacheKey}. Coalesces
     * concurrent {@link #publishDate} calls for the same key into one
     * upstream HTTP request: the first caller starts the fetch, subsequent
     * callers attach to the same future.
     *
     * <p>Without this, a {@code go get} fanout that probes the same module
     * version from multiple goroutines (transitive resolution probes parent
     * paths and version aliases) fires N redundant requests to
     * proxy.golang.org. The upstream throttles at ~100 concurrent and our
     * own per-request timeout (1500ms) fires before any of them complete —
     * everything fails open and we never populate the L1/L2 cache.
     *
     * <p>Entries are removed from this map on completion (success or
     * failure) so memory cannot grow unbounded.
     */
    private final java.util.concurrent.ConcurrentMap<CacheKey,
        CompletableFuture<Optional<Instant>>> inFlight =
            new java.util.concurrent.ConcurrentHashMap<>();

    public DbPublishDateRegistry(
        final DataSource ds,
        final Map<String, PublishDateSource> sourcesByRepoType
    ) {
        this.ds = ds;
        this.sourcesByRepoType = Map.copyOf(sourcesByRepoType);
        this.l1 = Caffeine.newBuilder()
            .maximumSize(100_000)
            .recordStats()
            .build();
        this.negativeL1 = Caffeine.newBuilder()
            .maximumSize(50_000)
            .expireAfterWrite(NEGATIVE_TTL)
            .recordStats()
            .build();
        this.failedL1 = Caffeine.newBuilder()
            .maximumSize(50_000)
            .expireAfterWrite(NEGATIVE_TTL)
            .build();
    }

    @Override
    public CompletableFuture<Optional<Instant>> publishDate(
        final String repoType, final String name, final String version
    ) {
        return this.publishDate(repoType, name, version, Mode.NETWORK_FALLBACK);
    }

    @Override
    public CompletableFuture<Optional<Instant>> publishDate(
        final String repoType, final String name, final String version, final Mode mode
    ) {
        final long startNanos = System.nanoTime();
        final CacheKey key = new CacheKey(repoType, name, version);
        final Instant l1hit = this.l1.getIfPresent(key);
        if (l1hit != null) {
            recordOutcome(repoType, "l1_hit", startNanos);
            return CompletableFuture.completedFuture(Optional.of(l1hit));
        }
        // Recent fetch failure within the negative TTL: fail at once with
        // it, don't retry the upstream fetch (avoids retry storms). It stays
        // a source failure, in every mode: the database did not fail. A
        // recent answer without a date is "no date" for as long.
        final PublishDateUnavailable failed = this.failedL1.getIfPresent(key);
        if (failed != null) {
            recordOutcome(repoType, "negative_hit", startNanos);
            return CompletableFuture.failedFuture(failed);
        }
        if (this.negativeL1.getIfPresent(key) != null) {
            recordOutcome(repoType, "negative_hit", startNanos);
            return CompletableFuture.completedFuture(Optional.empty());
        }
        return CompletableFuture.supplyAsync(() -> readDb(key))
            .thenCompose(dbHit -> {
                if (dbHit.isPresent()) {
                    this.l1.put(key, dbHit.get());
                    recordOutcome(repoType, "l2_hit", startNanos);
                    return CompletableFuture.completedFuture(dbHit);
                }
                // 2.2.0 cleanup: gradle-proxy and maven-proxy share the same
                // Maven slice in RepositorySlices, and pre-2.2.0 every event
                // landed under repo_type='maven-proxy' due to the hardcoded
                // constant in MavenProxyPackageProcessor. The forward fix
                // makes new rows arrive under the correct repo_type, but
                // existing rows still need to be reachable — otherwise the
                // cooldown evaluator queries with repo_type='gradle-proxy'
                // and falls back to an upstream HEAD even though the row
                // exists under the sibling key. Alias lookup is bounded
                // (single retry under the sibling key) and only fires
                // AFTER the primary readDb miss, so the happy path is
                // unaffected.
                final Optional<Instant> aliasHit = lookupAlias(key, repoType, startNanos);
                if (aliasHit.isPresent()) {
                    return CompletableFuture.completedFuture(aliasHit);
                }
                // Track 5 Phase 2A: CACHE_ONLY callers explicitly forbid the
                // upstream-source step. Return empty without firing any
                // network I/O. Used by cache-hit hot paths so the registry
                // can never become a back-door for upstream HEAD calls.
                if (mode == Mode.CACHE_ONLY) {
                    recordOutcome(repoType, "cache_only_miss", startNanos);
                    return CompletableFuture.completedFuture(Optional.<Instant>empty());
                }
                final PublishDateSource src = this.sourcesByRepoType.get(repoType);
                if (src == null) {
                    recordOutcome(repoType, "source_miss", startNanos);
                    return CompletableFuture.completedFuture(Optional.<Instant>empty());
                }
                return coalescedFetch(key, src, name, version, repoType, startNanos);
            });
    }

    /**
     * Cleanup mechanism for historical rows written under the wrong repo_type
     * due to the pre-2.2.0 hardcoded constant in MavenProxyPackageProcessor.
     * For {@code gradle-proxy} / {@code gradle} lookups that missed under
     * their own key, retry under the {@code maven-proxy} / {@code maven}
     * sibling. Successful alias hits are written through L1 under the
     * <em>original</em> repo_type so the next call short-circuits without
     * touching L2 again — the alias path becomes dead code over time as new
     * rows land correctly and stale rows roll off.
     *
     * @param key Primary cache key for the lookup (with original repo_type)
     * @param repoType Original repo_type requested by the caller
     * @param startNanos Lookup start time for outcome metric
     * @return Aliased L1/L2 hit, or {@link Optional#empty()} if no alias applies
     * @since 2.2.0
     */
    private Optional<Instant> lookupAlias(
        final CacheKey key, final String repoType, final long startNanos
    ) {
        final String aliased = aliasFor(repoType);
        if (aliased == null) {
            return Optional.empty();
        }
        final CacheKey aliasKey = new CacheKey(aliased, key.name, key.version);
        final Instant aliasL1 = this.l1.getIfPresent(aliasKey);
        if (aliasL1 != null) {
            this.l1.put(key, aliasL1);
            recordOutcome(repoType, "l1_alias_hit", startNanos);
            return Optional.of(aliasL1);
        }
        final Optional<Instant> aliasDb = readDb(aliasKey);
        if (aliasDb.isPresent()) {
            this.l1.put(key, aliasDb.get());
            recordOutcome(repoType, "l2_alias_hit", startNanos);
            return aliasDb;
        }
        return Optional.empty();
    }

    /**
     * Map a repo_type to its alias for the cleanup lookup. Currently only the
     * {@code gradle} <-> {@code maven} pair is aliased; callers requesting any
     * other repo_type receive {@code null} (no alias) so unrelated lookups do
     * not drift across ecosystems.
     *
     * @param repoType Caller-provided repo_type
     * @return Aliased repo_type, or {@code null} when no alias applies
     * @since 2.2.0
     */
    private static String aliasFor(final String repoType) {
        if ("gradle-proxy".equals(repoType)) {
            return "maven-proxy";
        }
        if ("gradle".equals(repoType)) {
            return "maven";
        }
        return null;
    }

    /**
     * Issue one upstream fetch per (repoType, name, version) at a time.
     * Subsequent concurrent callers receive the in-flight future, avoiding
     * redundant HTTP calls that would otherwise trigger upstream rate-limits
     * during high-fanout dependency resolution.
     *
     * <p>Uses {@code putIfAbsent} (not {@code computeIfAbsent}) because the
     * cleanup callback removes the same entry — that would be a "recursive
     * update" inside {@code computeIfAbsent} and ConcurrentHashMap rejects
     * those at runtime.
     */
    private CompletableFuture<Optional<Instant>> coalescedFetch(
        final CacheKey key, final PublishDateSource src,
        final String name, final String version,
        final String repoType, final long startNanos
    ) {
        final CompletableFuture<Optional<Instant>> ours = new CompletableFuture<>();
        final CompletableFuture<Optional<Instant>> existing =
            this.inFlight.putIfAbsent(key, ours);
        if (existing != null) {
            return existing;
        }
        // We won the slot — fire the actual fetch and pipe the outcome
        // into `ours`. The in-flight map entry is cleared on completion
        // (success, miss, or exception) so future callers re-fetch.
        src.fetch(name, version)
            .thenApply(opt -> {
                if (opt.isPresent()) {
                    writeDb(key, opt.get(), src.sourceId());
                    this.l1.put(key, opt.get());
                    recordOutcome(repoType, "source_hit", startNanos);
                } else {
                    this.negativeL1.put(key, Boolean.TRUE);
                    recordOutcome(repoType, "source_miss", startNanos);
                }
                return opt;
            })
            .exceptionally(err -> {
                final PublishDateUnavailable failure = new PublishDateUnavailable(
                    "Publish date of " + repoType + " " + name + "@" + version
                        + " cannot be fetched",
                    err
                );
                this.failedL1.put(key, failure);
                recordOutcome(repoType, "source_error", startNanos);
                // One record per package and minute: the versions of one
                // package are looked up together and fail together.
                DbPublishDateRegistry.FETCH_FAILURES.admit(repoType + '|' + name).ifPresent(
                    skipped -> EcsLogger.warn("com.auto1.pantera.publishdate")
                        .message("Source fetch failed for "
                            + repoType + " " + name + "@" + version
                            + " (" + skipped + " more failure(s) of this package not logged)")
                        .eventCategory("network")
                        .eventAction("publish_date_fetch")
                        .eventOutcome("failure")
                        .field("repository.type", repoType)
                        .field("package.name", name)
                        .field("package.version", version)
                        .error(err)
                        .field("log.source", "application")
                        .log()
                );
                throw failure;
            })
            .whenComplete((opt, err) -> {
                this.inFlight.remove(key);
                if (err != null) {
                    ours.completeExceptionally(err);
                } else {
                    ours.complete(opt);
                }
            });
        return ours;
    }

    private static void recordOutcome(final String repoType, final String outcome, final long startNanos) {
        if (MicrometerMetrics.isInitialized()) {
            final long durationMs = (System.nanoTime() - startNanos) / 1_000_000L;
            MicrometerMetrics.getInstance().recordPublishDateLookup(repoType, outcome, durationMs);
        }
    }

    private Optional<Instant> readDb(final CacheKey key) {
        try (Connection conn = this.ds.getConnection();
             PreparedStatement ps = conn.prepareStatement(SELECT_SQL)) {
            ps.setString(1, key.repoType);
            ps.setString(2, key.name);
            ps.setString(3, key.version);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(rs.getTimestamp(1).toInstant());
                }
            }
        } catch (Exception ex) {
            EcsLogger.warn("com.auto1.pantera.publishdate")
                .message("DB read failed for publish_date; the date cannot be looked up")
                .eventCategory("database")
                .eventAction("publish_date_read")
                .eventOutcome("failure")
                .error(ex)
                .field("log.source", "application")
                .log();
            throw PublishDateUnavailable.ofDatabase(
                "Publish date of " + key.repoType + " " + key.name + "@" + key.version
                    + " cannot be read",
                ex
            );
        }
        return Optional.empty();
    }

    private void writeDb(final CacheKey key, final Instant when, final String source) {
        try (Connection conn = this.ds.getConnection();
             PreparedStatement ps = conn.prepareStatement(INSERT_SQL)) {
            ps.setString(1, key.repoType);
            ps.setString(2, key.name);
            ps.setString(3, key.version);
            ps.setTimestamp(4, Timestamp.from(when));
            ps.setString(5, source);
            ps.executeUpdate();
        } catch (Exception ex) {
            EcsLogger.warn("com.auto1.pantera.publishdate")
                .message("DB write failed for publish_date — value still served from L1")
                .eventCategory("database")
                .eventAction("publish_date_write")
                .eventOutcome("failure")
                .error(ex)
                .field("log.source", "application")
                .log();
        }
    }

    public void persist(
        final String repoType, final String name, final String version,
        final Instant when, final String source
    ) {
        final CacheKey key = new CacheKey(repoType, name, version);
        this.l1.put(key, when);
        this.negativeL1.invalidate(key);
        writeDb(key, when, source);
    }

    private record CacheKey(String repoType, String name, String version) { }
}
