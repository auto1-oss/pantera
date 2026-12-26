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
package com.auto1.pantera.composer.http.proxy;

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.asto.Key;
import com.auto1.pantera.asto.Storage;
import com.auto1.pantera.http.log.EcsLogger;
import com.auto1.pantera.http.log.EcsMdc;
import com.auto1.pantera.http.log.RequestContextHeaders;
import com.auto1.pantera.http.log.RequestTrace;
import com.auto1.pantera.http.log.ServerErrorLog;
import com.auto1.pantera.http.cache.UpstreamMiss;
import com.auto1.pantera.http.slice.EcsLoggingSlice;
import com.auto1.pantera.asto.cache.Cache;
import com.auto1.pantera.asto.cache.CacheControl;
import com.auto1.pantera.asto.cache.FromStorageCache;
import com.auto1.pantera.asto.cache.Remote;
import com.auto1.pantera.composer.ComposerBaseUrl;
import com.auto1.pantera.composer.JsonPackages;
import com.auto1.pantera.composer.Repository;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.RsStatus;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.UpstreamCircuitOpenException;
import com.auto1.pantera.http.cache.ListRevalidation;
import com.auto1.pantera.http.cache.ProxyCacheWriter;
import com.auto1.pantera.http.context.ContextualExecutor;
import com.auto1.pantera.http.context.RequestContext;
import com.auto1.pantera.http.fault.Fault;
import com.auto1.pantera.http.fault.Fault.ChecksumAlgo;
import com.auto1.pantera.http.fault.Result;
import com.auto1.pantera.http.headers.Header;
import com.auto1.pantera.http.headers.Login;
import com.auto1.pantera.http.resilience.InFlightGuard;
import com.auto1.pantera.http.resilience.SingleFlight;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqMethod;
import com.auto1.pantera.scheduling.ProxyArtifactEvent;
import io.micrometer.core.instrument.MeterRegistry;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.nio.charset.StandardCharsets;
import java.time.format.DateTimeParseException;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import org.slf4j.MDC;

/**
 * Composer proxy slice — pure cache + URL-rewrite + primary-artifact
 * integrity. Per-version cooldown filtering is owned by
 * {@link com.auto1.pantera.composer.cooldown.ComposerPackageMetadataHandler}
 * and {@link com.auto1.pantera.composer.cooldown.ComposerRootPackagesHandler},
 * which sit upstream of this slice; this slice never blocks a metadata
 * response on cooldown, it only serves cached (and rewritten) bytes.
 *
 * <p>Primary artifact writes (the {@code *.zip} / {@code *.tar} / {@code *.phar}
 * dist archives) flow through {@link ProxyCacheWriter} so the packagist.org
 * {@code dist.shasum} SHA-256 sidecar is verified against the downloaded
 * bytes before anything lands in the cache — giving the Composer adapter
 * the same primary+sidecar integrity guarantee the Maven adapter received
 * in WI-07 (§9.5). The metadata-JSON flow (the dominant traffic shape
 * through this slice) is unchanged.
 */
final class CachedProxySlice implements Slice {

    /**
     * Primary artifact extensions that participate in the coupled
     * primary+sidecar write path via {@link ProxyCacheWriter}.
     */
    private static final List<String> PRIMARY_EXTENSIONS = List.of(
        ".zip", ".tar", ".phar"
    );

    /**
     * A stored list this young is taken as the upstream's current one by a
     * download whose version it does not hold ({@link #current}): the
     * upstream is not asked again for it.
     */
    static final Duration RECHECK = Duration.ofMinutes(1);

    private final Slice remote;
    private final Cache cache;
    private final Repository repo;

    /**
     * Proxy artifact events queue.
     */
    private final Optional<Queue<ProxyArtifactEvent>> events;

    /**
     * Repository name.
     */
    private final String rname;

    /**
     * Base URL for metadata rewriting.
     */
    private final ComposerBaseUrl base;

    /**
     * Upstream URL for metrics.
     */
    private final String upstreamUrl;

    /**
     * Packages currently being refreshed in background (stale-while-revalidate).
     * An entry older than ten minutes is taken as abandoned, so a refresh
     * that never completes does not stop the list from being refreshed.
     */
    private final InFlightGuard refreshing;

    /**
     * Validators of the stored lists and the upstream's {@code 304}
     * answers, for conditional refreshes.
     */
    private final ListRevalidation lists;

    /**
     * Single-source-of-truth cache writer introduced by WI-07 (§9.5 of the
     * v2.2 target architecture). Fetches the primary dist archive + the
     * Composer {@code .sha256} sidecar in one coupled batch, verifies the
     * declared claim against the bytes we just downloaded, and atomically
     * commits the pair. Non-null whenever {@code repo.storage()} is set.
     */
    private final ProxyCacheWriter cacheWriter;

    /**
     * Per-key single-flight gate for the primary-artifact path (T-P07).
     * Concurrent callers for the same uncached dist archive collapse to a
     * single upstream call; followers wait on the gate then re-enter
     * {@link #verifyAndServePrimary} which hits the now-warm cache.
     */
    private final SingleFlight<Key, Void> primarySingleFlight;

    /**
     * Lists fetched for downloads ({@link #current}), by list name:
     * concurrent downloads of one package wait on one fetch.
     */
    private final SingleFlight<String, Fetched> fetches;

    /**
     * @param remote Remote slice
     * @param repo Repository
     * @param cache Cache
     */
    CachedProxySlice(Slice remote, Repository repo, Cache cache) {
        this(remote, repo, cache, Optional.empty(), "composer",
            "http://localhost:8080", "unknown"
        );
    }

    /**
     * Full constructor.
     *
     * @param remote Remote slice
     * @param repo Repository
     * @param cache Cache
     * @param events Proxy artifact events queue
     * @param rname Repository name
     * @param baseUrl Base URL for this Pantera instance
     */
    CachedProxySlice(
        final Slice remote,
        final Repository repo,
        final Cache cache,
        final Optional<Queue<ProxyArtifactEvent>> events,
        final String rname,
        final String baseUrl
    ) {
        this(remote, repo, cache, events, rname, baseUrl, "unknown");
    }

    /**
     * Full constructor with upstream URL for metrics.
     *
     * @param remote Remote slice
     * @param repo Repository
     * @param cache Cache
     * @param events Proxy artifact events queue
     * @param rname Repository name
     * @param baseUrl Base URL for this Pantera instance
     * @param upstreamUrl Upstream URL for metrics
     */
    CachedProxySlice(
        final Slice remote,
        final Repository repo,
        final Cache cache,
        final Optional<Queue<ProxyArtifactEvent>> events,
        final String rname,
        final String baseUrl,
        final String upstreamUrl
    ) {
        this(
            remote, repo, cache, events, rname,
            new ComposerBaseUrl(Optional.of(baseUrl), rname), upstreamUrl
        );
    }

    /**
     * Primary ctor.
     *
     * @param remote Remote slice
     * @param repo Repository
     * @param cache Cache
     * @param events Proxy artifact events
     * @param rname Repository name
     * @param base Client-facing base the served links are rooted at, per request
     * @param upstreamUrl Upstream URL
     * @checkstyle ParameterNumberCheck (10 lines)
     */
    CachedProxySlice(
        final Slice remote,
        final Repository repo,
        final Cache cache,
        final Optional<Queue<ProxyArtifactEvent>> events,
        final String rname,
        final ComposerBaseUrl base,
        final String upstreamUrl
    ) {
        this.remote = remote;
        this.cache = cache;
        this.repo = repo;
        this.events = events;
        this.rname = rname;
        this.base = base;
        this.upstreamUrl = upstreamUrl;
        this.refreshing = new InFlightGuard(Duration.ofMinutes(10));
        this.lists = new ListRevalidation();
        final Storage storage = repo.storage();
        this.cacheWriter = storage == null
            ? null
            : new ProxyCacheWriter(storage, rname, meterRegistry());
        this.primarySingleFlight = new SingleFlight<>(
            Duration.ofMinutes(5),
            10_000,
            ContextualExecutor.contextualize(ForkJoinPool.commonPool())
        );
        this.fetches = new SingleFlight<>(
            Duration.ofMinutes(5),
            10_000,
            ContextualExecutor.contextualize(ForkJoinPool.commonPool())
        );
    }

    /**
     * The package list {@code name} ({@code vendor/pkg}, or
     * {@code vendor/pkg~dev} for the dev branches) as the upstream has it
     * now, for a dist download whose version the stored list does not hold
     * (or with no list stored): the archive is judged by the release date
     * of its version, which only the list gives. The list is fetched and
     * stored as for a client's list request ({@link #fetchThroughCache}),
     * conditionally when a list is stored, and is not stored for a
     * Troubleshoot replay. A stored list younger than {@link #RECHECK}, or
     * confirmed unchanged by the upstream within it, is taken as current
     * without asking the upstream. Concurrent calls for one list share one
     * fetch.
     *
     * @param name List name
     * @param rqheaders Headers of the download request
     * @return 200 with the list fetched; 304 when the stored list is the
     *  current one (read it from storage); 404 when the upstream has no such
     *  package; another status (502 with the upstream breaker's marker kept)
     *  when the upstream could not answer
     */
    CompletableFuture<Response> current(final String name, final Headers rqheaders) {
        final Headers headers = CachedProxySlice.withRequestContext(rqheaders);
        final CompletableFuture<Fetched> fetched;
        if (!CachedProxySlice.isStorableName(name)) {
            fetched = CompletableFuture.completedFuture(new Fetched(RsStatus.NOT_FOUND));
        } else if (RequestTrace.instance().traced(headers)) {
            // A replay fetches for itself: what it fetched is not stored,
            // so another download must not take it for the stored list.
            fetched = this.fetchCurrent(name, headers);
        } else {
            fetched = this.fetches.load(name, () -> this.fetchCurrent(name, headers));
        }
        return fetched.thenApply(Fetched::response);
    }

    /**
     * Fetch the list {@code name} for {@link #current}, unless the stored one
     * is young enough to be taken as current.
     *
     * @param name List name
     * @param headers Request headers carrying the request context
     * @return What the upstream answered, the body read
     */
    private CompletableFuture<Fetched> fetchCurrent(final String name, final Headers headers) {
        final Storage storage = this.repo.storage();
        final Key stored = new Key.From(name + ".json");
        final RequestLine line = new RequestLine(RqMethod.GET, "/p2/" + name + ".json");
        return storage.exists(stored).thenCompose(exists -> {
            final CompletableFuture<Boolean> recent;
            if (exists) {
                recent = new CacheTimeControl(storage, CachedProxySlice.RECHECK)
                    .validate(stored, Remote.EMPTY).toCompletableFuture()
                    .thenApply(
                        young -> young
                            || this.lists.confirmedWithin(name, CachedProxySlice.RECHECK)
                    );
            } else {
                recent = CompletableFuture.completedFuture(false);
            }
            return recent.thenCompose(current -> {
                final CompletableFuture<Fetched> res;
                if (current) {
                    res = CompletableFuture.completedFuture(new Fetched(RsStatus.NOT_MODIFIED));
                } else {
                    // Conditional only against a stored list: without one a
                    // 304 would leave nothing to read the version from.
                    res = this.fetchThroughCache(
                        line, headers, name, false,
                        exists ? this.lists.conditional(name) : Headers.EMPTY,
                        CacheControl.Standard.NO_CACHE
                    ).thenCompose(
                        resp -> resp.body().asBytesFuture().thenApply(bytes -> {
                            if (resp.status() == RsStatus.NOT_MODIFIED
                                && !RequestTrace.instance().traced(headers)) {
                                // The stored list is current: fresh for another lifetime
                                this.lists.notModified(name);
                            }
                            return new Fetched(resp.status(), resp.headers(), bytes);
                        })
                    );
                }
                return res;
            });
        });
    }

    @Override
    public CompletableFuture<Response> response(
        final RequestLine line, final Headers rqheaders, final Content body
    ) {
        // Captured synchronously on the caller's thread, before any async
        // hop: continuations (and the stale-while-revalidate refresh) run on
        // pooled threads that may still hold an earlier request's MDC.
        final Headers headers = CachedProxySlice.withRequestContext(rqheaders);
        // CRITICAL FIX: Consume request body to prevent Vert.x resource leak
        // GET requests should have empty body, but we must consume it to complete the request
        return body.asBytesFuture().thenCompose(ignored -> {
            final String path = line.uri().getPath();
            EcsLogger.info("com.auto1.pantera.composer")
                .message("Composer proxy request")
                .eventCategory("web")
                .eventAction("proxy_request")
                .field("url.path", path)
                .field("log.source", "application")
                .log();

            // WI-07 §9.5 — integrity-verified atomic primary+sidecar write on
            // cache-miss. Runs only when the request path resolves to a
            // primary dist archive (.zip / .tar / .phar). Metadata JSON
            // paths fall through to the existing flow unchanged.
            if (this.cacheWriter != null && isPrimaryArtifact(path)) {
                return this.verifyAndServePrimary(line, rqheaders, path);
            }

            // Keep ~dev suffix in cache key to avoid collision between stable and dev metadata
            final String name = path
                .replaceAll("^/p2?/", "")
                .replaceAll("^/+", "")
                .replaceAll("\\^.*", "")
                .replaceAll("\\.json$", "");
            if (!CachedProxySlice.isStorableName(name)) {
                // Not a package metadata name (e.g. the repository root or a
                // path with empty / parent segments): there is nothing to
                // cache or look up, and building a storage key would fail.
                return CompletableFuture.completedFuture(
                    ResponseBuilder.notFound().build()
                );
            }

            // Check cache FIRST before any network calls — offline mode
            // serves cached content even when upstream is unreachable.
            return this.checkCacheFirst(line, headers, name);
        });
    }

    /**
     * Check cache first to keep offline mode functional — cached
     * metadata is served even when the upstream is unavailable.
     *
     * @param line Request line
     * @param headers Request headers (carry the request's trace id)
     * @param name Package name
     * @return Response future
     */
    private CompletableFuture<Response> checkCacheFirst(
        final RequestLine line,
        final Headers headers,
        final String name
    ) {
        // Check storage cache FIRST before any network calls. Metadata is
        // written as <name>.json (fetchThroughCache), so the lookup and the
        // freshness check must use that same key.
        final Key cachedKey = new Key.From(name + ".json");
        return new FromStorageCache(this.repo.storage()).load(
            cachedKey,
            Remote.EMPTY,
            CacheControl.Standard.ALWAYS
        ).thenCompose(cached -> {
            if (cached.isPresent()) {
                EcsLogger.info("com.auto1.pantera.composer")
                    .message("Cache hit, serving cached metadata (offline-safe)")
                    .eventCategory("web")
                    .eventAction("cache_hit")
                    .eventOutcome("success")
                    .field("package.name", name)
                    .field("log.source", "application")
                    .log();
                return cached.get().asBytesFuture().thenCompose(bytes -> {
                    // Stale-while-revalidate: check freshness, trigger background refresh if stale
                    // Fresh when stored within the lifetime, or confirmed
                    // unchanged by the upstream (304) within it.
                    return new CacheTimeControl(this.repo.storage()).validate(
                        cachedKey, Remote.EMPTY
                    ).thenApply(
                        stored -> stored
                            || this.lists.confirmedWithin(name, CacheTimeControl.LIFETIME)
                    ).thenCompose(fresh -> {
                        // A Troubleshoot replay is served the stale copy as a
                        // client is, but starts no refresh: the refresh
                        // writes the document it fetched.
                        if (!fresh && !RequestTrace.instance().traced(headers)) {
                            this.backgroundRefresh(line, headers, name);
                        }
                        return this.serveCachedMetadata(bytes, headers);
                    });
                });
            }
            // Cache MISS - fetch through cache. Per-version cooldown is
            // owned by ComposerPackageMetadataHandler / ComposerRootPackagesHandler;
            // CachedProxySlice's job is pure cache + URL-rewrite + integrity.
            return this.fetchThroughCache(line, headers, name, true);
        }).toCompletableFuture();
    }

    /**
     * Serve cached metadata bytes: rewrite URLs (idempotent — already
     * rewritten at write time), build response.
     *
     * @param bytes Cached metadata bytes
     * @return Response future
     */
    private CompletableFuture<Response> serveCachedMetadata(
        final byte[] bytes, final Headers headers
    ) {
        final byte[] rewritten = this.rewriteMetadata(bytes, headers);
        return CompletableFuture.completedFuture(
            ResponseBuilder.ok()
                .header("Content-Type", "application/json")
                .varyHeader(this.base.vary(headers))
                .body(new Content.From(rewritten))
                .build()
        );
    }

    /**
     * Trigger background refresh of metadata (stale-while-revalidate pattern).
     * Serves stale content immediately while refreshing in background. The
     * client already got the stale copy, so a failed refresh is reported as
     * such — never as the 502 a foreground miss would answer.
     *
     * @param line Request line
     * @param headers Request headers (carry the request's trace id)
     * @param name Package name
     */
    private void backgroundRefresh(
        final RequestLine line,
        final Headers headers,
        final String name
    ) {
        if (this.refreshing.tryBegin(name)) {
            // The headers carry the request context captured in response();
            // the pool worker that runs the refresh may still hold an
            // earlier, unrelated request's MDC, so that is cleared first.
            // The refresh holds no thread while it waits on the upstream.
            final String trace = CachedProxySlice.traceId(headers);
            CompletableFuture.runAsync(() -> {
                MDC.remove(EcsMdc.TRACE_ID);
                MDC.remove(EcsMdc.CLIENT_IP);
                RequestContextHeaders.bindToMdc(headers);
                try {
                    this.refresh(line, headers, name, trace).whenComplete(
                        (ignored, err) -> this.refreshing.end(name)
                    );
                } catch (final RuntimeException err) {
                    this.refreshing.end(name);
                    this.refreshFailed(headers, name, trace, err);
                } finally {
                    MDC.remove(EcsMdc.TRACE_ID);
                    MDC.remove(EcsMdc.CLIENT_IP);
                }
            });
        }
    }

    /**
     * Run one stale-while-revalidate refresh and log its outcome, without
     * holding a thread while the upstream answers.
     *
     * @param line Request line
     * @param headers Request headers carrying the request context
     * @param name Package name
     * @param trace Trace id of the originating request, or null
     * @return Future completed once the outcome is logged; never failed
     */
    private CompletableFuture<Void> refresh(
        final RequestLine line,
        final Headers headers,
        final String name,
        final String trace
    ) {
        return this.fetchThroughCache(line, headers, name, false).thenCompose(
            refreshed -> refreshed.body().discard().thenApply(ignored -> refreshed)
        ).handle(
            (refreshed, err) -> {
                // The outcome is logged on the thread that completed the
                // refresh: the request context is bound for the log lines
                // and that thread's own context put back afterwards.
                final Map<String, String> previous = MDC.getCopyOfContextMap();
                try {
                    RequestContextHeaders.bindToMdc(headers);
                    if (err != null) {
                        this.refreshFailed(headers, name, trace, err);
                    } else {
                        this.refreshed(refreshed, name, trace);
                    }
                } finally {
                    if (previous == null) {
                        MDC.clear();
                    } else {
                        MDC.setContextMap(previous);
                    }
                }
                return null;
            }
        );
    }

    /**
     * Record and log the outcome of a stale-while-revalidate refresh.
     *
     * @param refreshed Response of the refresh
     * @param name Package name
     * @param trace Trace id of the originating request, or null
     */
    private void refreshed(final Response refreshed, final String name, final String trace) {
        if (refreshed.status() == RsStatus.NOT_MODIFIED) {
            // The stored list is current: fresh for another lifetime
            this.lists.notModified(name);
            EcsLogger.debug("com.auto1.pantera.composer")
                .message("Background refresh: list not modified")
                .eventCategory("database")
                .eventAction("stale_while_revalidate")
                .eventOutcome("success")
                .field("repository.name", this.rname)
                .field("package.name", name)
                .field("trace.id", trace)
                .field("log.source", "application")
                .log();
        } else if (refreshed.status().success()) {
            EcsLogger.debug("com.auto1.pantera.composer")
                .message("Background refresh completed")
                .eventCategory("database")
                .eventAction("stale_while_revalidate")
                .eventOutcome("success")
                .field("repository.name", this.rname)
                .field("package.name", name)
                .field("trace.id", trace)
                .field("log.source", "application")
                .log();
        } else {
            EcsLogger.warn("com.auto1.pantera.composer")
                .message(
                    "Background refresh of stale metadata failed (status "
                        + refreshed.status().code()
                        + "); the cached copy stays served"
                )
                .eventCategory("database")
                .eventAction("stale_while_revalidate")
                .eventOutcome("failure")
                .field("event.reason", "upstream_unavailable")
                .field("repository.name", this.rname)
                .field("package.name", name)
                .field("trace.id", trace)
                .field("log.source", "application")
                .log();
        }
    }

    /**
     * Log a stale-while-revalidate refresh that failed with an error.
     *
     * @param headers Request headers carrying the request context
     * @param name Package name
     * @param trace Trace id of the originating request, or null
     * @param err Error
     */
    private void refreshFailed(
        final Headers headers, final String name, final String trace, final Throwable err
    ) {
        RequestContextHeaders.bindToMdc(headers);
        EcsLogger.warn("com.auto1.pantera.composer")
            .message("Background refresh of stale metadata failed; the cached copy stays served")
            .eventCategory("database")
            .eventAction("stale_while_revalidate")
            .eventOutcome("failure")
            .field("repository.name", this.rname)
            .field("package.name", name)
            .field("trace.id", trace)
            .error(err)
            .field("log.source", "application")
            .log();
    }

    /**
     * Request headers with the internal request-context headers filled in
     * from the calling thread's MDC when the caller did not supply them.
     *
     * @param headers Request headers
     * @return Copy of the headers carrying the request context when known
     */
    private static Headers withRequestContext(final Headers headers) {
        final Headers out = headers.copy();
        CachedProxySlice.fill(out, EcsLoggingSlice.CTX_TRACE_ID_HEADER, EcsMdc.TRACE_ID);
        CachedProxySlice.fill(out, EcsLoggingSlice.CTX_CLIENT_IP_HEADER, EcsMdc.CLIENT_IP);
        return out;
    }

    /**
     * Add a context header from the MDC when the headers lack it.
     *
     * @param headers Headers to fill
     * @param header Context header name
     * @param key MDC key
     */
    private static void fill(final Headers headers, final String header, final String key) {
        final String mdc = MDC.get(key);
        if (headers.find(header).isEmpty() && mdc != null && !mdc.isEmpty()) {
            headers.add(header, mdc);
        }
    }

    /**
     * Trace id of the request, from the internal context header.
     *
     * @param headers Request headers
     * @return Trace id, or null when absent
     */
    private static String traceId(final Headers headers) {
        return headers.find(EcsLoggingSlice.CTX_TRACE_ID_HEADER).stream()
            .findFirst().map(Header::getValue).orElse(null);
    }

    /**
     * Fetch package through cache.
     *
     * @param line Request line
     * @param headers Request headers (carry the request's trace id)
     * @param name Package name
     * @param foreground Whether the client waits on this lookup (false for a
     *  stale-while-revalidate refresh, whose caller reports the outcome). A
     *  refresh asks whether the stored list changed, and is answered
     *  {@code 304} when it did not.
     * @return Response future
     */
    private CompletableFuture<Response> fetchThroughCache(
        final RequestLine line,
        final Headers headers,
        final String name,
        final boolean foreground
    ) {
        return this.fetchThroughCache(
            line, headers, name, foreground,
            foreground ? Headers.EMPTY : this.lists.conditional(name),
            new CacheTimeControl(this.repo.storage())
        );
    }

    /**
     * Fetch package through cache.
     *
     * @param line Request line
     * @param headers Request headers (carry the request's trace id)
     * @param name Package name
     * @param foreground Whether the client waits on this lookup (false when
     *  the caller reports the outcome)
     * @param conditions Conditional headers sent to the upstream, empty for
     *  an unconditional request
     * @param control Whether the cache's copy is taken: the lifetime of a
     *  list, or never when the upstream must be asked
     * @return Response future
     * @checkstyle ParameterNumberCheck (10 lines)
     */
    private CompletableFuture<Response> fetchThroughCache(
        final RequestLine line,
        final Headers headers,
        final String name,
        final boolean foreground,
        final Headers conditions,
        final CacheControl control
    ) {
        // Package name for merge: strip ~dev suffix since Packagist JSON uses base name
        final String packageName = name.replaceAll("~dev$", "");
        // Records whether the upstream failed to answer (unreachable, 5xx,
        // malformed body) as opposed to answering "no such package": only
        // the latter may become a 404.
        final UpstreamFailure failure = new UpstreamFailure();
        final Exchange exchange = new Exchange(conditions);
        return this.load(
            new Key.From(name),  // Cache key keeps ~dev to prevent collision
            CachedProxySlice.recording(
                failure,
                // The upstream document is merged with an empty registry: a
                // proxy holds no package of its own (it takes no upload), and
                // the root Repository#packages() reads names none (every read
                // regenerates it, with an empty "packages", by a storage write).
                () -> new JsonPackages().content()
                    .thenCombine(
                        this.packageFromRemote(line, headers, failure, exchange),
                        (lcl, rmt) -> new MergePackage.WithRemote(packageName, lcl).merge(rmt)
                    ).thenCompose(Function.identity())
                    .thenCompose(contentOpt -> {
                        // Write-time URL rewriting: rewrite before caching
                        if (contentOpt.isPresent()) {
                            return contentOpt.get().asBytesFuture().thenApply(bytes -> {
                                final byte[] rewritten = this.rewriteMetadata(bytes, headers);
                                EcsLogger.debug("com.auto1.pantera.composer")
                                    .message("Pre-rewrote metadata URLs at write time")
                                    .eventCategory("web")
                                    .eventAction("metadata_rewrite")
                                    .field("package.name", name)
                                    .field("log.source", "application")
                                    .log();
                                return Optional.of(
                                    (Content) new Content.From(rewritten)
                                );
                            });
                        }
                        EcsLogger.debug("com.auto1.pantera.composer")
                            .message("No content from remote for package")
                            .eventCategory("web")
                            .eventAction("metadata_fetch")
                            .field("package.name", name)
                            .field("log.source", "application")
                            .log();
                        return CompletableFuture.completedFuture(
                            Optional.<Content>empty()
                        );
                    })
            ),
            control
        ).thenCompose((java.util.Optional<? extends Content> pkgs) -> {
            if (pkgs.isEmpty() && exchange.unchanged.get()) {
                return CompletableFuture.completedFuture(
                    ResponseBuilder.from(RsStatus.NOT_MODIFIED).build()
                );
            }
            if (pkgs.isEmpty()) {
                return CompletableFuture.completedFuture(
                    this.missResponse(failure, name, headers, foreground)
                );
            }
            // Content is already pre-rewritten at write time.
            // Persist the rewritten bytes under {name}.json, the one write of
            // the lookup (load does not let the cache store it): a later
            // request is served it, and ProxyDownloadSlice resolves
            // original_url from it. Per-version cooldown is handled by
            // ComposerPackageMetadataHandler upstream of this slice.
            return pkgs.get().asBytesFuture().thenCompose(bytes -> {
                if (RequestTrace.instance().traced(headers)) {
                    // A Troubleshoot replay gets the document a client would
                    // get. It is not kept: the replay must leave the proxy as
                    // it found it.
                    return CompletableFuture.completedFuture(
                        ResponseBuilder.ok()
                            .header("Content-Type", "application/json")
                            .varyHeader(this.base.vary(headers))
                            .body(new Content.From(bytes))
                            .build()
                    );
                }
                final Key metadataKey = new Key.From(name + ".json");
                return this.repo.storage().save(metadataKey, new Content.From(bytes))
                    .thenApply(ignored -> {
                        // The validators of the list now stored, when the
                        // upstream sent it (not when the cache held it)
                        final Headers answered = exchange.answered.get();
                        if (answered != null) {
                            this.lists.stored(name, answered);
                        }
                        EcsLogger.debug("com.auto1.pantera.composer")
                            .message("Saved metadata to storage")
                            .eventCategory("web")
                            .eventAction("metadata_save")
                            .field("package.name", metadataKey.string())
                            .field("log.source", "application")
                            .log();
                        return ResponseBuilder.ok()
                            .header("Content-Type", "application/json")
                            .varyHeader(this.base.vary(headers))
                            .body(new Content.From(bytes))
                            .build();
                    });
            });
        }).exceptionally(throwable -> {
            EcsLogger.warn("com.auto1.pantera.composer")
                .field("repository.name", this.rname)
                .message("Failed to read cached item")
                .eventCategory("web")
                .eventAction("cache_read")
                .eventOutcome("failure")
                .error(throwable)
                .field("log.source", "application")
                .log();
            return this.missResponse(failure, name, headers, foreground);
        }).toCompletableFuture();
    }

    /**
     * Load a package document through the cache, which is only read: what
     * it holds is served, and what it lacks is fetched from the remote
     * without the cache storing it. {@link #fetchThroughCache} stores a
     * fetched document itself, once, under the key later requests read
     * ({@code <name>.json}), and not for a Troubleshoot replay
     * ({@link RequestTrace}), which must leave the proxy as it found it. A
     * cache handed the remote stores the document as well: the php-proxy's
     * cache keeps it under that same key in the same storage, so a miss
     * wrote it twice.
     *
     * @param key Cache key of the package
     * @param origin Remote the document is fetched from on a miss
     * @param control Freshness check of a cached document
     * @return The document, empty when neither the cache nor the remote has it
     */
    private CompletionStage<Optional<? extends Content>> load(
        final Key key, final Remote origin, final CacheControl control
    ) {
        return this.cache.load(key, Remote.EMPTY, control).thenCompose(
            held -> {
                final CompletionStage<Optional<? extends Content>> found;
                if (held.isPresent()) {
                    found = CompletableFuture.completedFuture(held);
                } else {
                    found = origin.get();
                }
                return found;
            }
        );
    }

    /**
     * Response for a metadata lookup that produced no content: 404 when the
     * upstream answered that the package does not exist, 502 when it could
     * not answer at all (an outage is not proof of absence, and a 404 would
     * make Composer report a missing package).
     *
     * @param failure Upstream failure record of this lookup
     * @param name Package name
     * @param headers Request headers (carry the request's trace id)
     * @param foreground Whether the 502 goes to a waiting client (logged
     *  here) or to a background refresh (logged by its caller)
     * @return Response
     */
    private Response missResponse(
        final UpstreamFailure failure, final String name, final Headers headers,
        final boolean foreground
    ) {
        if (!failure.failed()) {
            return ResponseBuilder.notFound().build();
        }
        if (foreground) {
            RequestContextHeaders.bindToMdc(headers);
            EcsLogger.warn("com.auto1.pantera.composer")
                .message("Upstream could not answer the metadata lookup; returning 502")
                .eventCategory("network")
                .eventAction("metadata_fetch")
                .eventOutcome("failure")
                .field("event.reason", "upstream_unavailable")
                .field("repository.name", this.rname)
                .field("package.name", name)
                .field("trace.id", CachedProxySlice.traceId(headers))
                .field("log.source", "application")
                .log();
        }
        final ResponseBuilder builder = ResponseBuilder.badGateway();
        if (failure.circuitOpen()) {
            // Preserve the upstream breaker's marker so a php-group does not
            // convict this member on a fast-failed call (see CLAUDE.md).
            builder.header(UpstreamCircuitOpenException.HEADER, "true");
            if (failure.retryAfter() > 0L) {
                builder.header("Retry-After", Long.toString(failure.retryAfter()));
            }
        }
        return builder
            .textBody("Upstream temporarily unavailable")
            .build();
    }

    /**
     * Wrap a remote so that any failure is recorded and turned into an
     * empty result (the cache contract), instead of being silently
     * swallowed as {@link Remote.WithErrorHandling} does.
     *
     * @param failure Failure record
     * @param origin Remote to guard
     * @return Guarded remote
     */
    private static Remote recording(final UpstreamFailure failure, final Remote origin) {
        return () -> {
            CompletionStage<Optional<? extends Content>> stage;
            try {
                stage = origin.get();
            } catch (final RuntimeException ex) {
                stage = CompletableFuture.failedFuture(ex);
            }
            return stage.handle((content, err) -> {
                if (err != null) {
                    failure.record(err);
                    EcsLogger.warn("com.auto1.pantera.composer")
                        .message("Remote metadata retrieval failed")
                        .eventCategory("network")
                        .eventAction("metadata_fetch")
                        .eventOutcome("failure")
                        .error(err)
                        .field("log.source", "application")
                        .log();
                    return Optional.empty();
                }
                return content;
            });
        };
    }

    /**
     * Whether an upstream status means the upstream could not answer (as
     * opposed to a definitive miss such as 404 / 410).
     *
     * @param code HTTP status code
     * @return True for server errors, throttling and upstream auth failures
     */
    private static boolean isUpstreamFailure(final int code) {
        return code >= 500 || code == 429 || code == 401 || code == 403
            || code == 407 || code == 408;
    }

    /**
     * Per-lookup record of an upstream failure, including whether it was a
     * fast-fail of the outbound circuit breaker (marker header or
     * {@link UpstreamCircuitOpenException}) and its Retry-After hint.
     */
    private static final class UpstreamFailure {
        /**
         * Whether a failure was observed.
         */
        private volatile boolean flag;

        /**
         * Whether the failure carried the circuit-open marker.
         */
        private volatile boolean open;

        /**
         * Retry-After hint of the circuit-open failure in seconds; 0 if unknown.
         */
        private volatile long retry;

        /**
         * Record a failed upstream response.
         *
         * @param headers Upstream response headers
         */
        void record(final Headers headers) {
            this.flag = true;
            if (!headers.values(UpstreamCircuitOpenException.HEADER).isEmpty()) {
                this.circuit(UpstreamFailure.seconds(headers.values("Retry-After")));
            }
        }

        /**
         * Record an upstream call that failed with an exception.
         *
         * @param err Failure, possibly wrapped
         */
        void record(final Throwable err) {
            this.flag = true;
            Throwable cur = err;
            while (cur != null) {
                if (cur instanceof UpstreamCircuitOpenException) {
                    this.circuit(((UpstreamCircuitOpenException) cur).retryAfterSeconds());
                    break;
                }
                cur = cur.getCause();
            }
        }

        /**
         * @return Whether a failure was recorded
         */
        boolean failed() {
            return this.flag;
        }

        /**
         * @return Whether a failure carried the circuit-open marker
         */
        boolean circuitOpen() {
            return this.open;
        }

        /**
         * @return Retry-After hint in seconds; 0 when unknown
         */
        long retryAfter() {
            return this.retry;
        }

        /**
         * Mark the failure as a circuit-open fast-fail.
         *
         * @param hint Retry-After hint in seconds
         */
        private void circuit(final long hint) {
            this.open = true;
            this.retry = Math.max(this.retry, hint);
        }

        /**
         * Delta-seconds value of the first Retry-After header; 0 if absent.
         *
         * @param values Retry-After header values
         * @return Seconds
         */
        private static long seconds(final List<String> values) {
            if (values.isEmpty()) {
                return 0L;
            }
            try {
                return Math.max(0L, Long.parseLong(values.get(0).trim()));
            } catch (final NumberFormatException ignored) {
                return 0L;
            }
        }
    }

    /**
     * Rewrite metadata content to proxy downloads through Pantera.
     * Returns byte[] directly to avoid unnecessary Content wrapping/unwrapping.
     *
     * @param headers Request headers the base is resolved from
     * @param original Original metadata bytes
     * @return Rewritten metadata bytes
     */
    private byte[] rewriteMetadata(final byte[] original, final Headers headers) {
        try {
            final String json = new String(original, StandardCharsets.UTF_8);
            final MetadataUrlRewriter rewriter = new MetadataUrlRewriter(this.base.resolve(headers));
            return rewriter.rewrite(json);
        } catch (Exception ex) {
            EcsLogger.error("com.auto1.pantera.composer")
                .field("repository.name", this.rname)
                .message("Failed to rewrite metadata")
                .eventCategory("web")
                .eventAction("metadata_rewrite")
                .eventOutcome("failure")
                .error(ex)
                .field("log.source", "application")
                .log();
            return original;
        }
    }

    /**
     * Emit event for downloaded package.
     *
     * @param name Package name
     * @param headers Request headers
     * @param content Package content
     */
    private void emitEvent(final String name, final Headers headers, final Optional<? extends Content> content) {
        if (this.events.isEmpty()) {
            EcsLogger.warn("com.auto1.pantera.composer")
                .field("repository.name", this.rname)
                .message("Events queue is empty, cannot emit event")
                .eventCategory("web")
                .eventAction("event_creation")
                .eventOutcome("failure")
                .field("package.name", name)
                .field("log.source", "application")
                .log();
            return;
        }
        if (content.isEmpty()) {
            EcsLogger.warn("com.auto1.pantera.composer")
                .field("repository.name", this.rname)
                .message("Content is empty, cannot emit event")
                .eventCategory("web")
                .eventAction("event_creation")
                .eventOutcome("failure")
                .field("package.name", name)
                .field("log.source", "application")
                .log();
            return;
        }
        final String owner = new Login(headers).getValue();
        final Long release = this.extractReleaseDate(headers);
        this.events.get().add(
            new ProxyArtifactEvent(
                new Key.From(name),
                this.rname,
                owner,
                Optional.ofNullable(release)
            )
        );
        EcsLogger.info("com.auto1.pantera.composer")
            .message("Added Composer proxy event (queue size: " + this.events.get().size() + ")")
            .eventCategory("web")
            .eventAction("event_creation")
            .eventOutcome("success")
            .field("package.name", name)
            .field("user.name", owner)
            .field("log.source", "application")
            .log();
    }

    /**
     * Extract release date from response headers.
     *
     * @param headers Response headers
     * @return Release timestamp in milliseconds, or null
     */
    private Long extractReleaseDate(final Headers headers) {
        try {
            return headers.stream()
                .filter(h -> "Last-Modified".equalsIgnoreCase(h.getKey()))
                .findFirst()
                .map(Header::getValue)
                .map(val -> Instant.from(DateTimeFormatter.RFC_1123_DATE_TIME.parse(val)).toEpochMilli())
                .orElse(null);
        } catch (final DateTimeParseException ex) {
            EcsLogger.debug("com.auto1.pantera.composer")
                .message("Failed to parse Last-Modified header for release date")
                .error(ex)
                .field("log.source", "application")
                .log();
            return null;
        }
    }

    /**
     * Obtains info about package from remote.
     * @param line The request line (usually like this `GET /p2/vendor/package.json HTTP_1_1`)
     * @param headers Request headers (carry the request's trace id)
     * @param failure Record of an upstream failure for this lookup
     * @param exchange Conditions sent and what the upstream answered
     * @return Content from respond of remote. If there were some errors,
     *  empty will be returned and the failure recorded; empty as well when
     *  the upstream answered that the stored list did not change.
     */
    private CompletionStage<Optional<? extends Content>> packageFromRemote(
        final RequestLine line, final Headers headers, final UpstreamFailure failure,
        final Exchange exchange
    ) {
        final long startTime = System.currentTimeMillis();
        return CachedProxySlice.recording(
            failure,
            () -> {
                try {
                    return this.remote.response(line, exchange.conditions, Content.EMPTY)
                        .thenCompose(response -> {
                            final long duration = System.currentTimeMillis() - startTime;
                            RequestContextHeaders.bindToMdc(headers);
                            EcsLogger.debug("com.auto1.pantera.composer")
                                .message("Remote response received")
                                .eventCategory("web")
                                .eventAction("remote_fetch")
                                .field("url.path", line.uri().getPath())
                                .field("http.response.status_code", response.status().code())
                                .field("log.source", "http")
                                .log();
                            if (response.status().success()) {
                                this.recordProxyMetric("success", duration);
                                exchange.answered.set(response.headers());
                                return CompletableFuture.completedFuture(Optional.of(response.body()));
                            }
                            if (response.status() == RsStatus.NOT_MODIFIED
                                && !exchange.conditions.isEmpty()) {
                                this.recordProxyMetric("not_modified", duration);
                                exchange.unchanged.set(true);
                                return response.body().asBytesFuture().thenApply(
                                    ignored -> Optional.empty()
                                );
                            }
                            // CRITICAL: Consume body to prevent Vert.x request leak
                            return response.body().asBytesFuture().thenApply(ignored -> {
                                final String result = response.status().code() == 404 ? "not_found" :
                                    (response.status().code() >= 500 ? "error" : "client_error");
                                this.recordProxyMetric(result, duration);
                                if (response.status().code() >= 500) {
                                    this.recordUpstreamErrorMetric(new RuntimeException("HTTP " + response.status().code()));
                                }
                                if (CachedProxySlice.isUpstreamFailure(response.status().code())) {
                                    failure.record(response.headers());
                                }
                                RequestContextHeaders.bindToMdc(headers);
                                EcsLogger.warn("com.auto1.pantera.composer")
                                    .message("Remote returned non-success status")
                                    .eventCategory("web")
                                    .eventAction("remote_fetch")
                                    .eventOutcome("failure")
                                    .field("repository.name", this.rname)
                                    .field("url.path", line.uri().getPath())
                                    .field("trace.id", CachedProxySlice.traceId(headers))
                                    .field("http.response.status_code", response.status().code())
                                    .field("log.source", "http")
                                    .log();
                                return Optional.empty();
                            });
                        });
                } catch (Exception error) {
                    final long duration = System.currentTimeMillis() - startTime;
                    this.recordProxyMetric("exception", duration);
                    this.recordUpstreamErrorMetric(error);
                    throw error;
                }
            }
        ).get();
    }

    /**
     * Record proxy request metric.
     */
    private void recordProxyMetric(final String result, final long duration) {
        this.recordMetric(() -> {
            if (com.auto1.pantera.metrics.MicrometerMetrics.isInitialized()) {
                com.auto1.pantera.metrics.MicrometerMetrics.getInstance()
                    .recordProxyRequest(this.rname, this.upstreamUrl, result, duration);
            }
        });
    }

    /**
     * Record upstream error metric.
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
                    .recordUpstreamError(this.rname, this.upstreamUrl, errorType);
            }
        });
    }

    /**
     * Record metric safely (only if metrics are enabled).
     */
    private void recordMetric(final Runnable metric) {
        try {
            if (com.auto1.pantera.metrics.PanteraMetrics.isEnabled()) {
                metric.run();
            }
        } catch (final Exception ex) {
            EcsLogger.debug("com.auto1.pantera.composer")
                .message("Failed to record metric")
                .error(ex)
                .field("log.source", "application")
                .log();
        }
    }

    // ===== WI-07 §9.5: ProxyCacheWriter integration =====

    /**
     * Whether a metadata name derived from the request path can be used as a
     * storage key: non-blank, no empty segments, no parent references.
     *
     * @param name Name derived from the request path
     * @return True when the name is a usable relative key
     */
    private static boolean isStorableName(final String name) {
        if (name.isBlank()) {
            return false;
        }
        for (final String part : name.split("/", -1)) {
            if (part.isEmpty() || ".".equals(part) || "..".equals(part)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Check if path represents a Composer primary artifact (zip / tar /
     * phar dist archive) that should be routed through
     * {@link ProxyCacheWriter}.
     *
     * @param path Request path.
     * @return {@code true} if the path ends with a primary-artifact extension.
     */
    private static boolean isPrimaryArtifact(final String path) {
        if (path.endsWith("/")) {
            return false;
        }
        final String lower = path.toLowerCase(Locale.ROOT);
        for (final String ext : PRIMARY_EXTENSIONS) {
            if (lower.endsWith(ext)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Primary-artifact flow (T-P07): if the cache already has the primary,
     * serve from the cache; otherwise tee bytes from the upstream body to
     * both the client and storage in a single pass via
     * {@link ProxyCacheWriter#streamThroughAndCommit}. Concurrent callers
     * for the same uncached primary collapse via
     * {@link #primarySingleFlight} — only the leader fires upstream;
     * followers wait then re-enter this method against the now-warm cache.
     *
     * <p>Trade-off vs. the legacy buffered path: integrity failures no
     * longer fail-closed for the in-flight client (bytes are already in
     * the response stream when the sidecar comparison runs) — the cache
     * stays empty so the next request re-fetches cleanly. Matches the
     * Maven primary-path decision.
     */
    private CompletableFuture<Response> verifyAndServePrimary(
        final RequestLine line, final Headers headers, final String path
    ) {
        final Storage storage = this.repo.storage();
        final Key key = new Key.From(path.startsWith("/") ? path.substring(1) : path);
        return storage.exists(key).thenCompose(present -> {
            if (present) {
                return this.serveFromCache(storage, key);
            }
            // T-P07: single-flight the cache-miss leg. The leader streams
            // upstream → tee → client + storage; followers park on the gate
            // and re-enter verifyAndServePrimary which now hits the warm cache.
            final boolean[] isLeader = {false};
            final CompletableFuture<Void> leaderGate = new CompletableFuture<>();
            final CompletableFuture<Void> gate = this.primarySingleFlight.load(
                key,
                () -> {
                    isLeader[0] = true;
                    return leaderGate;
                }
            );
            if (isLeader[0]) {
                return this.streamPrimary(line, headers, key, path, leaderGate);
            }
            return gate.exceptionally(err -> null)
                .thenCompose(ignored -> this.verifyAndServePrimary(line, headers, path));
        }).exceptionally(err -> {
            new ServerErrorLog("com.auto1.pantera.composer", "cache_write", headers)
                .repository(this.rname)
                .path(path)
                .status(RsStatus.BAD_GATEWAY.code())
                .failure(err)
                .warnUnlessExpected("Composer primary-artifact verify-and-serve failed");
            return ResponseBuilder.badGateway().build();
        }).toCompletableFuture();
    }

    /**
     * Stream-through primary fetch (T-P07): tee upstream body bytes to the
     * client and the cache temp file in a single pass via
     * {@link ProxyCacheWriter#streamThroughAndCommit}. The
     * {@code leaderGate} resolves when the cache write is durable so
     * followers parked on {@link #primarySingleFlight} can re-enter
     * {@link #verifyAndServePrimary} against the warm cache. Integrity
     * failures keep the cache empty for the next request (the in-flight
     * bytes were already streamed to the client).
     */
    private CompletableFuture<Response> streamPrimary(
        final RequestLine line,
        final Headers headers,
        final Key key,
        final String path,
        final CompletableFuture<Void> leaderGate
    ) {
        final String upstream =
            new com.auto1.pantera.http.log.UpstreamUrl(this.upstreamUrl).of(path);
        final RequestContext ctx = new RequestContext(
            new com.auto1.pantera.audit.AuditContext(headers).traceId(),
            null,
            this.rname,
            path
        );
        final Map<ChecksumAlgo, Supplier<CompletionStage<Optional<InputStream>>>> sidecars =
            new EnumMap<>(ChecksumAlgo.class);
        sidecars.put(ChecksumAlgo.SHA256, () -> this.fetchSidecar(line, ".sha256"));
        return this.remote.response(line, Headers.EMPTY, Content.EMPTY)
            .thenCompose(resp -> {
                if (!resp.status().success()) {
                    // Drain non-2xx body to release the connection.
                    resp.body().asBytesFuture();
                    if (!leaderGate.isDone()) {
                        leaderGate.complete(null);
                    }
                    // 404/410: 404. Another 4xx: 404 that no cache remembers.
                    // 429, 5xx and a breaker fast-fail: 5xx with Retry-After
                    // and the circuit-open marker kept, so a php-group skips
                    // this member instead of convicting it.
                    return CompletableFuture.completedFuture(
                        new UpstreamMiss("com.auto1.pantera.composer", this.rname, path, headers)
                            .answered(resp.status().code(), resp.headers())
                    );
                }
                if (RequestTrace.instance().traced(headers)) {
                    // A Troubleshoot replay asks what a client would get: the
                    // upstream's archive is handed on as it comes. It is not
                    // stored, and the requests parked behind this one are
                    // let go to fetch it for themselves.
                    if (!leaderGate.isDone()) {
                        leaderGate.complete(null);
                    }
                    return CompletableFuture.completedFuture(
                        ResponseBuilder.ok().body(resp.body()).build()
                    );
                }
                return this.cacheWriter.streamThroughAndCommit(
                    key,
                    upstream,
                    resp.body().size(),
                    resp.body(),
                    sidecars,
                    // Composer's only sidecar is .sha256, which lives in
                    // NON_BLOCKING_DEFAULT; pass an empty non-blocking set so
                    // the verification keeps the cache empty on mismatch.
                    Collections.emptySet(),
                    ctx
                ).toCompletableFuture().thenApply(result -> {
                    if (result instanceof Result.Err<ProxyCacheWriter.StreamedArtifact> err) {
                        if (!leaderGate.isDone()) {
                            leaderGate.complete(null);
                        }
                        if (err.fault() instanceof Fault.UpstreamIntegrity ui) {
                            return ResponseBuilder.badGateway()
                                .header(
                                    "X-Pantera-Fault",
                                    "upstream-integrity:"
                                        + ui.algo().name().toLowerCase(Locale.ROOT)
                                )
                                .textBody("Upstream integrity verification failed")
                                .build();
                        }
                        return ResponseBuilder.badGateway()
                            .textBody("Upstream temporarily unavailable")
                            .build();
                    }
                    @SuppressWarnings("unchecked")
                    final ProxyCacheWriter.StreamedArtifact artifact =
                        ((Result.Ok<ProxyCacheWriter.StreamedArtifact>) result).value();
                    // Release followers only after the cache write commits.
                    artifact.verificationOutcome()
                        .whenComplete((r2, e2) -> {
                            if (!leaderGate.isDone()) {
                                leaderGate.complete(null);
                            }
                        });
                    return ResponseBuilder.ok().body(artifact.body()).build();
                });
            })
            .exceptionally(err -> {
                if (!leaderGate.isDone()) {
                    leaderGate.complete(null);
                }
                return new UpstreamMiss("com.auto1.pantera.composer", this.rname, path, headers)
                    .failed(err, "Composer stream-through primary fetch failed");
            });
    }

    /**
     * Fetch a sidecar for the primary at {@code line}. Returns
     * {@link Optional#empty()} for 4xx/5xx and I/O errors so the writer
     * treats the sidecar as absent; a transient sidecar failure never
     * blocks the primary write.
     */
    private CompletionStage<Optional<InputStream>> fetchSidecar(
        final RequestLine primary, final String extension
    ) {
        final String sidecarPath = primary.uri().getPath() + extension;
        final RequestLine sidecarLine = new RequestLine(RqMethod.GET, sidecarPath);
        return this.remote.response(sidecarLine, Headers.EMPTY, Content.EMPTY)
            .thenCompose(resp -> {
                if (!resp.status().success()) {
                    return resp.body().asBytesFuture()
                        .thenApply(ignored -> Optional.<InputStream>empty());
                }
                return resp.body().asBytesFuture()
                    .thenApply(bytes -> Optional.<InputStream>of(
                        new ByteArrayInputStream(bytes)
                    ));
            })
            .exceptionally(ignored -> Optional.<InputStream>empty());
    }

    /**
     * Serve the primary from storage after a successful atomic write.
     */
    private CompletionStage<Response> serveFromCache(final Storage storage, final Key key) {
        return storage.value(key).thenApply(content ->
            ResponseBuilder.ok().body(content).build()
        );
    }

    /**
     * Resolve the shared micrometer registry when metrics are enabled.
     *
     * @return Registry or {@code null} when metrics have not been
     *         initialised (e.g. test suites that skip bootstrap).
     */
    private static MeterRegistry meterRegistry() {
        try {
            if (com.auto1.pantera.metrics.MicrometerMetrics.isInitialized()) {
                return com.auto1.pantera.metrics.MicrometerMetrics.getInstance().getRegistry();
            }
        } catch (final Exception ex) {
            EcsLogger.debug("com.auto1.pantera.composer")
                .message("MicrometerMetrics registry unavailable; writer will run without metrics")
                .error(ex)
                .field("log.source", "application")
                .log();
        }
        return null;
    }


    /**
     * One lookup's exchange with the upstream: the conditions it sends, the
     * headers of a successful answer, and whether the upstream answered
     * that the stored list did not change.
     */
    private static final class Exchange {
        /**
         * Conditional request headers, empty for an unconditional request.
         */
        private final Headers conditions;

        /**
         * Headers of a successful answer, null until one came.
         */
        private final AtomicReference<Headers> answered;

        /**
         * Whether the upstream answered {@code 304}.
         */
        private final AtomicBoolean unchanged;

        /**
         * Ctor.
         * @param conditions Conditional request headers
         */
        Exchange(final Headers conditions) {
            this.conditions = conditions;
            this.answered = new AtomicReference<>();
            this.unchanged = new AtomicBoolean();
        }
    }

    /**
     * The answer of a list fetch for {@link #current}, its body read, so
     * every download waiting on the fetch gets a response of its own.
     */
    private static final class Fetched {
        /**
         * Status.
         */
        private final RsStatus status;

        /**
         * Headers.
         */
        private final Headers headers;

        /**
         * Body.
         */
        private final byte[] body;

        /**
         * Answer without headers or body.
         * @param status Status
         */
        private Fetched(final RsStatus status) {
            this(status, Headers.EMPTY, new byte[0]);
        }

        /**
         * Ctor.
         * @param status Status
         * @param headers Headers
         * @param body Body, not changed afterwards
         */
        private Fetched(final RsStatus status, final Headers headers, final byte[] body) {
            this.status = status;
            this.headers = headers;
            this.body = body;
        }

        /**
         * A response of this answer.
         * @return Response
         */
        Response response() {
            return ResponseBuilder.from(this.status)
                .headers(this.headers)
                .body(new Content.From(this.body))
                .build();
        }
    }
}
