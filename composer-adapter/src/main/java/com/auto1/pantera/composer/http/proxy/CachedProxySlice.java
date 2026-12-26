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
import com.auto1.pantera.http.context.ContextualExecutor;
import com.auto1.pantera.http.headers.Header;
import com.auto1.pantera.http.headers.Login;
import com.auto1.pantera.http.resilience.InFlightGuard;
import com.auto1.pantera.http.resilience.SingleFlight;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqMethod;
import com.auto1.pantera.scheduling.ProxyArtifactEvent;

import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.nio.charset.StandardCharsets;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ForkJoinPool;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.slf4j.MDC;

/**
 * Composer proxy slice — pure cache + URL-rewrite for package metadata.
 * Per-version cooldown filtering is owned by
 * {@link com.auto1.pantera.composer.cooldown.ComposerPackageMetadataHandler}
 * and {@link com.auto1.pantera.composer.cooldown.ComposerRootPackagesHandler},
 * which sit upstream of this slice; this slice never blocks a metadata
 * response on cooldown, it only serves cached (and rewritten) bytes.
 *
 * <p>Primary dist archive downloads (the {@code *.zip} / {@code *.tar} /
 * {@code *.phar} files) do NOT flow through this slice — they are routed
 * to {@link ProxyDownloadSlice} by {@link ComposerProxySlice}'s dispatch,
 * which resolves the real (frequently cross-host — GitHub, other CDNs,
 * not this repository's configured upstream) dist URL from the cached
 * packument and verifies it against the packument's declared
 * {@code dist.shasum} (WS4-composer.3/.4, S7 of
 * {@code 00-security-integrity-decisions.md}). An earlier revision of
 * this class attempted that integrity check here via a phantom
 * {@code .sha256} sidecar fetch (Composer has no such sidecar resource —
 * the real claim is the SHA-1 {@code dist.shasum} field inline in the
 * packument) gated on a path shape ({@code PACKAGE}, i.e.
 * {@code /p2/<vendor>/<pkg>.json}) that a rewritten dist URL
 * ({@code /dist/<vendor>/<pkg>/<version>.zip}) never matches — so the
 * code never ran in production. It has been removed in favour of the
 * real, reachable integrity path in {@link ProxyDownloadSlice}.
 */
final class CachedProxySlice implements Slice {

    /**
     * A stored list this young is taken as the upstream's current one by a
     * download whose version it does not hold ({@link #current}): the
     * upstream is not asked again for it. A list the upstream confirmed
     * unchanged is re-saved ({@link #touchCache}), so it counts from then.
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
     * Store for upstream Last-Modified headers (conditional requests), by
     * list path: the {@code Last-Modified} of the list stored for it, so
     * recorded only once that list is stored ({@link Validator}).
     */
    private final ConcurrentHashMap<String, String> lastModifiedStore;

    /**
     * Lists fetched for downloads ({@link #current}) and by the
     * stale-while-revalidate refresh, by list name: concurrent downloads of
     * one package wait on one fetch, and a list is written by one of them
     * at a time.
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
        this.lastModifiedStore = new ConcurrentHashMap<>();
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
     * and is not stored for a Troubleshoot replay. A stored list younger
     * than {@link #RECHECK} is taken as current without asking the
     * upstream; an older one is first checked with the upstream's
     * {@code Last-Modified} when one was captured ({@link #recheck}).
     * Concurrent calls for one list share one fetch, and a call during a
     * stale-while-revalidate refresh of the list waits for it.
     *
     * @param name List name
     * @param rqheaders Headers of the download request
     * @return 200 with the list fetched; 304 when the stored list is the
     *  current one (read it from storage); 404 when the upstream has no such
     *  package; another status (502 with the upstream breaker's marker kept)
     *  when the upstream could not answer
     */
    CompletableFuture<Response> current(final String name, final Headers rqheaders) {
        final Headers headers = CachedProxySlice.unconditional(
            CachedProxySlice.withRequestContext(rqheaders)
        );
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
                    .validate(stored, Remote.EMPTY).toCompletableFuture();
            } else {
                recent = CompletableFuture.completedFuture(false);
            }
            return recent.thenCompose(current -> {
                final CompletableFuture<Response> answer;
                if (current) {
                    answer = CompletableFuture.completedFuture(
                        ResponseBuilder.from(RsStatus.NOT_MODIFIED).build()
                    );
                } else if (exists) {
                    answer = this.recheck(line, headers, name);
                } else {
                    // Unconditional without a stored list: a 304 would
                    // leave nothing to read the version from.
                    answer = this.fetchThroughCache(
                        line, headers, name, false, CacheControl.Standard.NO_CACHE
                    );
                }
                return answer.thenCompose(
                    resp -> resp.body().asBytesFuture().thenApply(
                        bytes -> new Fetched(resp.status(), resp.headers(), bytes)
                    )
                );
            });
        });
    }

    /**
     * Ask the upstream whether a stored list changed, as the
     * stale-while-revalidate refresh does ({@link #revalidateOrRefresh}):
     * with the {@code Last-Modified} captured for it, when there is one. A
     * {@code 304} re-saves the stored list, which makes it fresh again (a
     * Troubleshoot replay leaves it as it is); a changed list, or one with
     * no captured {@code Last-Modified}, is fetched and stored through
     * {@link #fetchThroughCache}, past the list's lifetime: a list stored
     * minutes ago that lacks the version must really be asked for again.
     *
     * @param line List request line
     * @param headers Request headers carrying the request context
     * @param name List name
     * @return 304 when the stored list is current, else the list fetch's answer
     */
    private CompletableFuture<Response> recheck(
        final RequestLine line, final Headers headers, final String name
    ) {
        final String since = this.lastModifiedStore.get(line.uri().getPath());
        if (since == null) {
            return this.fetchThroughCache(
                line, headers, name, false, CacheControl.Standard.NO_CACHE
            );
        }
        final UpstreamFailure failure = new UpstreamFailure();
        return this.remote.response(
            line, Headers.from("If-Modified-Since", since), Content.EMPTY
        ).thenCompose(response -> {
            final CompletableFuture<Response> res;
            if (response.status() == RsStatus.NOT_MODIFIED) {
                res = response.body().asBytesFuture().thenCompose(ignored -> {
                    final CompletableFuture<?> touched;
                    if (RequestTrace.instance().traced(headers)) {
                        touched = CompletableFuture.completedFuture(null);
                    } else {
                        touched = this.touchCache(name);
                    }
                    return touched.thenApply(
                        nothing -> ResponseBuilder.from(RsStatus.NOT_MODIFIED).build()
                    );
                });
            } else if (CachedProxySlice.isUpstreamFailure(response.status().code())) {
                failure.record(response.headers());
                res = response.body().asBytesFuture().thenApply(
                    ignored -> this.missResponse(failure, name, headers, false)
                );
            } else {
                // Changed (or the upstream does not honour the condition):
                // the merge + rewrite + save path stays the only writer.
                res = response.body().asBytesFuture().thenCompose(
                    ignored -> this.fetchThroughCache(
                        line, headers, name, false, CacheControl.Standard.NO_CACHE
                    )
                );
            }
            return res;
        }).exceptionally(err -> {
            failure.record(err);
            return this.missResponse(failure, name, headers, false);
        });
    }

    /**
     * Request headers without the client's conditions: the list fetched
     * for a download must come back whole, never as the {@code 304} a
     * client's {@code If-Modified-Since} would get.
     *
     * @param headers Request headers
     * @return Copy without {@code If-Modified-Since} / {@code If-None-Match}
     */
    private static Headers unconditional(final Headers headers) {
        return new Headers(
            headers.stream()
                .filter(
                    hdr -> !"If-Modified-Since".equalsIgnoreCase(hdr.getKey())
                        && !"If-None-Match".equalsIgnoreCase(hdr.getKey())
                )
                .collect(Collectors.toCollection(ArrayList::new))
        );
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
     * @param headers Request headers (carry the request's trace id, and the
     *  client's {@code If-Modified-Since} for the served response — WS6.2)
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
                    return new CacheTimeControl(this.repo.storage()).validate(
                        cachedKey, Remote.EMPTY
                    ).thenCompose(fresh -> {
                        // A Troubleshoot replay is served the stale copy as a
                        // client is, but starts no refresh: the refresh
                        // writes the document it fetched.
                        if (!fresh && !RequestTrace.instance().traced(headers)) {
                            this.backgroundRefresh(line, headers, name);
                        }
                        return this.serveCachedMetadata(line, headers, bytes);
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
     * @param line Request line (path is the {@link #lastModifiedStore} key)
     * @param headers Inbound request headers (client conditional GET)
     * @param bytes Cached metadata bytes
     * @return Response future
     */
    private CompletableFuture<Response> serveCachedMetadata(
        final RequestLine line, final Headers headers, final byte[] bytes
    ) {
        final byte[] rewritten = this.rewriteMetadata(bytes, headers);
        return CompletableFuture.completedFuture(
            this.buildMetadataResponse(line, headers, rewritten)
        );
    }

    /**
     * Build the served metadata response — the served-side half of the
     * conditional-request contract (WS6.2; {@link #revalidateOrRefresh} is
     * the upstream-facing half). Emits the upstream {@code Last-Modified}
     * captured for this path in {@link #lastModifiedStore} (recorded in
     * {@link #fetchThroughCache} once the list is stored) and, when the
     * client sent its own {@code If-Modified-Since} matching or newer than
     * that value, returns a bodiless {@code 304} instead of re-transferring
     * the packument.
     * Falls back to a plain {@code 200} with no {@code Last-Modified}
     * header when nothing has been captured for this path yet (a cold
     * cache entry written before this fix, or one populated by a path this
     * JVM instance never itself fetched — {@link #lastModifiedStore} is an
     * in-memory, per-instance map, matching the existing scope of the
     * upstream-side conditional store).
     *
     * @param line Request line (path is the {@link #lastModifiedStore} key)
     * @param headers Inbound request headers (conditional GET, and the
     *  client-facing base the body's links were rooted at: {@code Vary})
     * @param bytes Response body (already rewritten)
     * @return 200 OK with body, or 304 Not Modified with no body
     */
    private Response buildMetadataResponse(
        final RequestLine line, final Headers headers, final byte[] bytes
    ) {
        return this.buildMetadataResponse(
            line, headers, bytes, this.lastModifiedStore.get(line.uri().getPath())
        );
    }

    /**
     * Build the served metadata response with the {@code Last-Modified} of
     * the served bytes ({@link #buildMetadataResponse(RequestLine, Headers, byte[])}).
     *
     * @param line Request line
     * @param headers Inbound request headers
     * @param bytes Response body (already rewritten)
     * @param stored Upstream {@code Last-Modified} of the body, null when unknown
     * @return 200 OK with body, or 304 Not Modified with no body
     */
    private Response buildMetadataResponse(
        final RequestLine line, final Headers headers, final byte[] bytes, final String stored
    ) {
        if (stored != null) {
            final List<String> clientSince =
                new com.auto1.pantera.http.rq.RqHeaders(headers, "If-Modified-Since");
            if (!clientSince.isEmpty() && notModifiedSince(stored, clientSince.get(0))) {
                EcsLogger.info("com.auto1.pantera.composer")
                    .message("Client conditional GET matched cached Last-Modified — 304")
                    .eventCategory("web")
                    .eventAction("conditional_get")
                    .eventOutcome("success")
                    .field("url.path", line.uri().getPath())
                    .field("log.source", "application")
                    .log();
                return ResponseBuilder.from(RsStatus.NOT_MODIFIED)
                    .header("Last-Modified", stored)
                    .varyHeader(this.base.vary(headers))
                    .build();
            }
        }
        final ResponseBuilder builder = ResponseBuilder.ok()
            .header("Content-Type", "application/json")
            .varyHeader(this.base.vary(headers))
            .body(new Content.From(bytes));
        if (stored != null) {
            builder.header("Last-Modified", stored);
        }
        return builder.build();
    }

    /**
     * Compare two RFC 1123 HTTP-dates: true when {@code stored} (the
     * resource's captured Last-Modified instant) is at or before
     * {@code clientSince} (the client's {@code If-Modified-Since} instant)
     * — i.e. the resource has not changed since the client last saw it.
     * Unparseable dates fail open to "modified" (a full 200) rather than
     * risk a false 304 masking real content.
     *
     * @param stored Captured upstream Last-Modified (RFC 1123)
     * @param clientSince Client's If-Modified-Since header value (RFC 1123)
     * @return true if the resource is not modified since clientSince
     */
    private static boolean notModifiedSince(final String stored, final String clientSince) {
        try {
            final Instant storedInstant =
                Instant.from(DateTimeFormatter.RFC_1123_DATE_TIME.parse(stored));
            final Instant clientInstant =
                Instant.from(DateTimeFormatter.RFC_1123_DATE_TIME.parse(clientSince));
            return !storedInstant.isAfter(clientInstant);
        } catch (final DateTimeParseException ex) {
            return false;
        }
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
     * holding a thread while the upstream answers. The refresh is one of
     * the list's fetches ({@link #fetches}): a download that needs the list
     * meanwhile waits for it, and a refresh that comes while a download
     * fetches the list waits for that fetch. One of them writes the list at
     * a time, so a {@code 304} never puts an older list back over the one
     * another fetch just stored ({@link #touchCache}).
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
        return this.fetches.load(
            name,
            () -> this.revalidateOrRefresh(line, headers, name).thenCompose(
                rsp -> rsp.body().asBytesFuture().thenApply(
                    bytes -> new Fetched(rsp.status(), rsp.headers(), bytes)
                )
            )
        ).thenApply(Fetched::response).handle(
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
     * Log the outcome of a stale-while-revalidate refresh.
     *
     * @param refreshed Response of the refresh
     * @param name Package name
     * @param trace Trace id of the originating request, or null
     */
    private void refreshed(final Response refreshed, final String name, final String trace) {
        // 304: the list is current, as a download's fetch the refresh
        // joined found it (or the client of the refresh already had it).
        if (refreshed.status().success() || refreshed.status() == RsStatus.NOT_MODIFIED) {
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
     * Conditional stale-while-revalidate (WS4-composer.7): before doing the
     * full merge + rewrite + save cycle, issue a conditional GET using the
     * upstream {@code Last-Modified} value of the list stored for this path
     * (recorded in {@link #fetchThroughCache} once the list is stored). A
     * clean {@code 304} means nothing changed upstream — skip the
     * merge/rewrite entirely and just touch the cached entry's freshness
     * marker, so a repeat revalidation of unchanged metadata reads zero
     * upstream body bytes and does zero JSON re-parse/re-rewrite work.
     *
     * <p>Any other outcome (200 with a body, no stored {@code Last-Modified}
     * to validate against yet, or an upstream error) falls through to the
     * existing {@link #fetchThroughCache} path, which remains the single
     * source of truth for merge + URL rewriting + persistence. This trades
     * one extra upstream round trip in the (uncommon) case where content
     * genuinely changed between the conditional probe and the full fetch,
     * in exchange for not forking a second merge/rewrite implementation.
     *
     * @param line Request line
     * @param headers Request headers carrying the request context (a
     *  background refresh has no live client, so no client conditional
     *  header is honoured on the discarded returned response)
     * @param name Package name
     * @return Response of the refresh; its status reports the outcome
     */
    CompletableFuture<Response> revalidateOrRefresh(
        final RequestLine line, final Headers headers, final String name
    ) {
        final String stored = this.lastModifiedStore.get(line.uri().getPath());
        if (stored == null) {
            return this.fetchThroughCache(line, headers, name, false);
        }
        return this.remote.response(
            line, Headers.from("If-Modified-Since", stored), Content.EMPTY
        ).thenCompose(response -> {
            if (response.status().code() == RsStatus.NOT_MODIFIED.code()) {
                return response.body().asBytesFuture().thenCompose(
                    ignored -> this.touchCache(name)
                );
            }
            // Conditional probe indicates a change (or the upstream chose
            // not to honour If-Modified-Since) — drain this response and
            // fall through to the authoritative merge/rewrite/save path.
            return response.body().asBytesFuture().thenCompose(
                ignored -> this.fetchThroughCache(line, headers, name, false)
            );
        }).exceptionally(err -> {
            RequestContextHeaders.bindToMdc(headers);
            EcsLogger.warn("com.auto1.pantera.composer")
                .message("Conditional revalidation request failed; will retry on next cycle")
                .eventCategory("web")
                .eventAction("conditional_get")
                .eventOutcome("failure")
                .field("repository.name", this.rname)
                .field("package.name", name)
                .error(err)
                .field("log.source", "application")
                .log();
            return ResponseBuilder.badGateway().build();
        });
    }

    /**
     * A clean {@code 304}: the cached metadata is confirmed unchanged.
     * Re-saves the existing bytes unmodified so {@link CacheTimeControl}'s
     * updated-at freshness check sees a fresh write, without re-parsing,
     * re-merging, or re-rewriting anything.
     *
     * @param name Package name
     * @return The (unchanged) cached metadata as a 200 response
     */
    private CompletableFuture<Response> touchCache(final String name) {
        final Key metadataKey = new Key.From(name + ".json");
        return this.repo.storage().value(metadataKey).thenCompose(
            content -> content.asBytesFuture().thenCompose(
                bytes -> this.repo.storage().save(metadataKey, new Content.From(bytes))
                    .thenApply(ignored -> {
                        EcsLogger.info("com.auto1.pantera.composer")
                            .message("Conditional GET 304 — metadata unchanged, freshness refreshed")
                            .eventCategory("web")
                            .eventAction("conditional_get")
                            .eventOutcome("success")
                            .field("repository.name", this.rname)
                            .field("package.name", name)
                            .field("log.source", "application")
                            .log();
                        return ResponseBuilder.ok()
                            .header("Content-Type", "application/json")
                            .body(new Content.From(bytes))
                            .build();
                    })
            )
        );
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
     *  stale-while-revalidate refresh, whose caller reports the outcome)
     * @return Response future
     */
    private CompletableFuture<Response> fetchThroughCache(
        final RequestLine line,
        final Headers headers,
        final String name,
        final boolean foreground
    ) {
        return this.fetchThroughCache(
            line, headers, name, foreground, new CacheTimeControl(this.repo.storage())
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
     * @param control Whether the cache's copy is taken: the lifetime of a
     *  list, or never when the upstream must be asked
     * @return Response future
     */
    private CompletableFuture<Response> fetchThroughCache(
        final RequestLine line,
        final Headers headers,
        final String name,
        final boolean foreground,
        final CacheControl control
    ) {
        // Package name for merge: strip ~dev suffix since Packagist JSON uses base name
        final String packageName = name.replaceAll("~dev$", "");
        // Records whether the upstream failed to answer (unreachable, 5xx,
        // malformed body) as opposed to answering "no such package": only
        // the latter may become a 404.
        final UpstreamFailure failure = new UpstreamFailure();
        final Validator validator = new Validator();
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
                        this.packageFromRemote(line, headers, failure, validator),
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
            final String path = line.uri().getPath();
            return pkgs.get().asBytesFuture().thenCompose(bytes -> {
                if (RequestTrace.instance().traced(headers)) {
                    // A Troubleshoot replay gets the document a client would
                    // get. It is not kept: the replay must leave the proxy as
                    // it found it, its validator included.
                    return CompletableFuture.completedFuture(
                        this.buildMetadataResponse(
                            line, headers, bytes,
                            validator.served(this.lastModifiedStore.get(path))
                        )
                    );
                }
                final Key metadataKey = new Key.From(name + ".json");
                return this.repo.storage().save(metadataKey, new Content.From(bytes))
                    .thenApply(ignored -> {
                        // Only now: a probe with this Last-Modified is
                        // answered 304 for the list just stored.
                        validator.record(this.lastModifiedStore, path);
                        EcsLogger.debug("com.auto1.pantera.composer")
                            .message("Saved metadata to storage")
                            .eventCategory("web")
                            .eventAction("metadata_save")
                            .field("package.name", metadataKey.string())
                            .field("log.source", "application")
                            .log();
                        return this.buildMetadataResponse(
                            line, headers, bytes,
                            validator.served(this.lastModifiedStore.get(path))
                        );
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
     * The upstream's {@code Last-Modified} of the list one lookup fetched,
     * kept until the list is stored. A probe with it is answered
     * {@code 304} for the list the upstream has now, so it describes the
     * stored list only once that list is stored: recorded before the save,
     * or for a list a Troubleshoot replay does not store, it would confirm
     * an older stored list as current, and a version only the newer list
     * has would answer 404 until the upstream list changed again.
     */
    private static final class Validator {
        /**
         * Whether the list came from the upstream (not from the cache).
         */
        private volatile boolean upstream;

        /**
         * The upstream's {@code Last-Modified} of it, null when it sent none.
         */
        private volatile String modified;

        /**
         * Take the {@code Last-Modified} of a list the upstream answered.
         *
         * @param headers Upstream response headers
         */
        void fetched(final Headers headers) {
            this.modified = headers.stream()
                .filter(hdr -> "Last-Modified".equalsIgnoreCase(hdr.getKey()))
                .findFirst()
                .map(Header::getValue)
                .orElse(null);
            this.upstream = true;
        }

        /**
         * The {@code Last-Modified} of the list served.
         *
         * @param recorded The one recorded for the stored list, or null
         * @return The fetched list's one when the list came from the
         *  upstream, else the recorded one
         */
        String served(final String recorded) {
            final String res;
            if (this.upstream) {
                res = this.modified;
            } else {
                res = recorded;
            }
            return res;
        }

        /**
         * Record it for the list just stored: the stored list's old one goes
         * even when the upstream sent none for the new list.
         *
         * @param store Last-Modified by list path
         * @param path List path
         */
        void record(final Map<String, String> store, final String path) {
            if (this.upstream) {
                if (this.modified == null) {
                    store.remove(path);
                } else {
                    store.put(path, this.modified);
                }
            }
        }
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
     * @param validator Takes the upstream's {@code Last-Modified} of the
     *  list, which {@link #fetchThroughCache} records once it stored the list
     * @return Content from respond of remote. If there were some errors,
     *  empty will be returned and the failure recorded.
     */
    private CompletionStage<Optional<? extends Content>> packageFromRemote(
        final RequestLine line, final Headers headers, final UpstreamFailure failure,
        final Validator validator
    ) {
        final long startTime = System.currentTimeMillis();
        return CachedProxySlice.recording(
            failure,
            () -> {
                try {
                    return this.remote.response(line, Headers.EMPTY, Content.EMPTY)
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
                                // Not recorded yet: the list is not stored
                                // yet, and a replay never stores it.
                                validator.fetched(response.headers());
                                return CompletableFuture.completedFuture(Optional.of(response.body()));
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
