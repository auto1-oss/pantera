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
import com.auto1.pantera.audit.AuditContext;
import com.auto1.pantera.audit.AuditLogger;
import com.auto1.pantera.cooldown.response.CooldownVerdicts;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.cache.NegativeCache;
import com.auto1.pantera.http.headers.ContentType;
import com.auto1.pantera.http.headers.Login;
import com.auto1.pantera.http.log.RequestContextHeaders;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.npm.misc.DateTimeNowStr;
import com.auto1.pantera.npm.proxy.NpmProxy;
import com.auto1.pantera.scheduling.ProxyArtifactEvent;
import com.google.common.base.Strings;

import com.auto1.pantera.cooldown.api.CooldownInspector;
import com.auto1.pantera.cooldown.api.CooldownRequest;
import com.auto1.pantera.cooldown.response.CooldownResponseRegistry;
import com.auto1.pantera.cooldown.api.CooldownResult;
import com.auto1.pantera.cooldown.api.CooldownService;
import com.auto1.pantera.http.log.EcsLogger;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.time.Instant;

/**
 * HTTP slice for download asset requests.
 */
public final class DownloadAssetSlice implements Slice {
    /**
     * NPM Proxy facade.
     */
    private final NpmProxy npm;

    /**
     * Asset path helper.
     */
    private final AssetPath path;

    /**
     * Queue with packages and owner names.
     */
    private final Optional<Queue<ProxyArtifactEvent>> packages;

    /**
     * Repository name.
     */
    private final String repoName;

    /**
     * Repository type.
     */
    private final String repoType;

    /**
     * Cooldown service.
     */
    private final CooldownService cooldown;

    /**
     * Cooldown inspector.
     */
    private final CooldownInspector inspector;

    /**
     * @param npm NPM Proxy facade
     * @param path Asset path helper
     * @param packages Queue with proxy packages and owner
     * @param repoName Repository name
     * @param repoType Repository type
     * @param cooldown Cooldown service
     * @param inspector Cooldown inspector
     */
    public DownloadAssetSlice(final NpmProxy npm, final AssetPath path,
        final Optional<Queue<ProxyArtifactEvent>> packages, final String repoName,
        final String repoType, final CooldownService cooldown, final CooldownInspector inspector) {
        this.npm = npm;
        this.path = path;
        this.packages = packages;
        this.repoName = repoName;
        this.repoType = repoType;
        this.cooldown = cooldown;
        this.inspector = inspector;
    }

    @Override
    public CompletableFuture<Response> response(final RequestLine line,
                                                final Headers rqheaders,
                                                final Content body) {
        // Phase 10.5 profiler — total npm tarball wall time per request.
        final long entryNs = System.nanoTime();
        // Captured before any async hop below so the access-audit record
        // reflects THIS request's correlation context, not whatever (or
        // nothing) is bound to the worker thread that eventually runs the
        // storage/network continuations.
        final AuditContext ctx = this.captureAuditContext(rqheaders);
        // CRITICAL FIX: Consume request body to prevent Vert.x resource leak
        return body.asBytesFuture().thenCompose(ignored -> {
            // URL-decode path to handle scoped packages like @authn8%2fmcp-server -> @authn8/mcp-server
            final String rawPath = this.path.value(line.uri().getPath());
            final String tgz = URLDecoder.decode(rawPath, StandardCharsets.UTF_8);
            // CRITICAL FIX: Check cache FIRST before any network calls (cooldown/inspector)
            // This ensures offline mode works - serve cached content even when upstream is down
            return this.checkCacheFirst(tgz, rqheaders, ctx);
        }).whenComplete((r, e) -> recordPhase("asset_total", entryNs))
        .exceptionally(error -> new FailureResponse("get_asset", this.repoName)
            // CRITICAL: Convert exceptions to proper HTTP responses to prevent
            // "Parse Error: Expected HTTP/" errors in npm client. The cause is
            // logged; the body never carries exception text.
            .answer(error, rqheaders, line.uri().getPath()));
    }
    

    /**
     * Check storage cache first before evaluating cooldown. This ensures offline mode works -
     * cached content is served even when upstream/network is unavailable.
     *
     * @param tgz Asset path (tarball)
     * @param headers Request headers
     * @return Response future
     */
    private CompletableFuture<Response> checkCacheFirst(
        final String tgz, final Headers headers, final AuditContext ctx
    ) {
        // Pure storage existence probe — NOT the combined check-then-fetch
        // NpmProxy.getAsset/getAssetAsync, whose Maybe resolves present for
        // ANY asset that exists upstream (it fetches-and-saves on miss
        // internally). Using that combined result to gate "was this a
        // cache hit" would misclassify every fresh fetch as a hit AND
        // would evaluate cooldown only after the artifact was already
        // fetched and saved. This probe is what actually distinguishes the
        // two cases before either cooldown or the publish decision.
        final long cacheCheckNs = System.nanoTime();
        return this.npm.hasAssetInStorageAsync(tgz)
            .whenComplete((r, e) -> recordPhase("asset_cache_check", cacheCheckNs))
            .thenCompose(cached -> {
                if (!cached) {
                    // Cache miss — evaluate cooldown then fetch from upstream
                    return this.evaluateCooldownAndFetch(tgz, headers, ctx);
                }
                // Genuine cache hit — serve immediately (offline-safe). The
                // artifact was already published to the DB the first time
                // it was cached — this is a read, not a publish. No
                // ProxyArtifactEvent here; audit as access instead.
                EcsLogger.info("com.auto1.pantera.npm")
                    .message("Cache hit for asset, serving cached (offline-safe)")
                    .eventCategory("web")
                    .eventAction("cache_hit")
                    .eventOutcome("success")
                    .field("package.name", tgz)
                    .field("log.source", "application")
                    .log();
                this.auditAccess(ctx, tgz, headers, 0L, AuditLogger.OUTCOME_SUCCESS, null);
                return this.npm.getAssetAsync(tgz).thenApply(optAsset -> {
                    final var asset = optAsset.orElseThrow();
                    String mime = asset.meta().contentType();
                    if (Strings.isNullOrEmpty(mime)) {
                        throw new IllegalStateException("Failed to get 'Content-Type'");
                    }
                    String lastModified = asset.meta().lastModified();
                    if (Strings.isNullOrEmpty(lastModified)) {
                        lastModified = new DateTimeNowStr().value();
                    }
                    return ResponseBuilder.ok()
                        .header(ContentType.mime(mime))
                        .header("Last-Modified", lastModified)
                        .body(asset.dataPublisher())
                        .build();
                });
            });
    }

    /**
     * Evaluate cooldown (if applicable) then fetch from upstream.
     * Only called when cache miss - requires network access.
     *
     * <p>The version is judged by the release date its packument gives it
     * ({@code time[<version>]}), before the tarball is fetched: a tarball can
     * be asked for before any packument request judged the version
     * ({@code npm ci} with a lockfile asks for the tarball URLs only), and a
     * tarball fetched once is a cache hit for good. A version the packument
     * does not list is not found; one it lists without a date is judged
     * without one; one that cannot be dated (the packument cannot be read or
     * the upstream cannot be asked) cannot be checked, and is refused.</p>
     *
     * @param tgz Asset path
     * @param headers Request headers
     * @return Response future
     */
    private CompletableFuture<Response> evaluateCooldownAndFetch(
        final String tgz,
        final Headers headers,
        final AuditContext ctx
    ) {
        final Optional<CooldownRequest> request = this.cooldownRequest(tgz, headers);
        if (request.isEmpty()) {
            return this.serveAsset(tgz, headers, ctx);
        }
        final CooldownRequest req = request.get();
        return this.judge(req, headers)
            .thenCompose(verdict -> {
                RequestContextHeaders.bindToMdc(headers);
                if (verdict.isEmpty()) {
                    EcsLogger.debug("com.auto1.pantera.npm")
                        .message("Tarball of a version the packument does not list: not fetched")
                        .eventCategory("web")
                        .eventAction("get_asset")
                        .eventOutcome("failure")
                        .field("event.reason", "artifact_not_found")
                        .field("repository.name", this.repoName)
                        .field("package.name", req.artifact())
                        .field("package.version", req.version())
                        .field("log.source", "application")
                        .log();
                    this.auditAccess(
                        ctx, tgz, headers, 0L,
                        AuditLogger.OUTCOME_FAILURE, AuditLogger.REASON_NOT_FOUND
                    );
                    // Not remembered as missing (no negative cache, here or
                    // in a group): the stored packument may lag behind the
                    // upstream, or the upstream's own copy may, and a 404
                    // remembered for a version published since would outlive
                    // its cooldown window. The next request asks again.
                    return CompletableFuture.completedFuture(
                        ResponseBuilder.notFound()
                            .header(NegativeCache.SKIP_HEADER, "true")
                            .build()
                    );
                }
                final CooldownResult result = verdict.get();
                if (result.blocked()) {
                    final var block = result.block().orElseThrow();
                    EcsLogger.info("com.auto1.pantera.npm")
                        .message(String.format(
                            "Asset download blocked by cooldown: reason=%s, blockedUntil=%s",
                            block.reason(), block.blockedUntil()))
                        .eventCategory("database")
                        .eventAction("asset_blocked")
                        .field("package.name", req.artifact())
                        .field("package.version", req.version())
                        .field("log.source", "application")
                        .log();
                    this.auditAccess(
                        ctx, tgz, headers, 0L,
                        AuditLogger.OUTCOME_FAILURE, AuditLogger.REASON_COOLDOWN_ACTIVE
                    );
                    return CompletableFuture.completedFuture(
                        CooldownResponseRegistry.instance()
                            .getOrThrow(this.repoType)
                            .forbidden(block)
                    );
                }
                if (CooldownVerdicts.refusesDownload(result, false)) {
                    return CompletableFuture.completedFuture(
                        CooldownVerdicts.unavailable(req, headers)
                    );
                }
                return this.serveAsset(tgz, headers, ctx);
            });
    }

    /**
     * Cooldown verdict on the download of a tarball that is not cached. Where
     * cooldown applies, the version is judged by the release date of its
     * packument (the date the packument's own cooldown filter judges it by,
     * so the download and the list never disagree); a version listed without
     * a date, and every version where cooldown does not apply, is evaluated
     * as before, without one.
     *
     * @param req Cooldown request of the version
     * @param headers Request headers
     * @return Verdict; empty when the packument does not list the version
     */
    private CompletableFuture<Optional<CooldownResult>> judge(
        final CooldownRequest req, final Headers headers
    ) {
        final CompletableFuture<Optional<CooldownResult>> res;
        if (this.cooldown.applies(req)) {
            res = this.npm.listing(req.artifact(), req.version()).handle(
                (listed, err) -> {
                    final CompletableFuture<Optional<CooldownResult>> verdict;
                    if (err != null) {
                        verdict = CompletableFuture.completedFuture(
                            Optional.of(this.undated(req, headers, err))
                        );
                    } else if (!listed.lists(req.version())) {
                        verdict = CompletableFuture.completedFuture(Optional.empty());
                    } else {
                        final Optional<Instant> released = listed.released(req.version());
                        final CompletableFuture<CooldownResult> evaluated;
                        if (released.isPresent()) {
                            evaluated = this.cooldown.evaluateWithKnownDate(req, released);
                        } else {
                            evaluated = this.cooldown.evaluate(req, this.inspector);
                        }
                        verdict = evaluated.exceptionally(
                            failure -> CooldownResult.unchecked()
                        ).thenApply(Optional::of);
                    }
                    return verdict;
                }
            ).thenCompose(Function.identity());
        } else {
            res = this.cooldown.evaluate(req, this.inspector).thenApply(Optional::of);
        }
        return res;
    }

    /**
     * The verdict on a version whose packument could not be read or fetched:
     * cooldown cannot check it ({@link CooldownResult#unchecked()}).
     *
     * @param req Cooldown request of the version
     * @param headers Request headers
     * @param err Why the packument could not be read or fetched
     * @return Unchecked result
     */
    private CooldownResult undated(
        final CooldownRequest req, final Headers headers, final Throwable err
    ) {
        RequestContextHeaders.bindToMdc(headers);
        EcsLogger.warn("com.auto1.pantera.npm")
            .message(
                "Packument not available to date the version of a tarball that is not cached:"
                    + " cooldown cannot check it"
            )
            .eventCategory("web")
            .eventAction("cooldown_release_date")
            .eventOutcome("failure")
            .field("repository.name", this.repoName)
            .field("package.name", req.artifact())
            .field("package.version", req.version())
            .error(err)
            .field("log.source", "application")
            .log();
        this.cooldown.releaseDateFailed(req, err);
        return CooldownResult.unchecked();
    }

    private CompletableFuture<Response> serveAsset(
        final String tgz, final Headers headers, final AuditContext ctx
    ) {
        // Convert RxJava Maybe at the NpmProxy boundary to CompletionStage.
        // Phase 10.5: this call drives upstream fetch + storage save when missing.
        final long upstreamNs = System.nanoTime();
        return this.npm.getAssetAsync(tgz)
            .whenComplete((r, e) -> recordPhase("asset_upstream_fetch_and_save", upstreamNs))
            .thenApply(optAsset -> {
                if (optAsset.isEmpty()) {
                    this.auditAccess(
                        ctx, tgz, headers, 0L,
                        AuditLogger.OUTCOME_FAILURE, AuditLogger.REASON_NOT_FOUND
                    );
                    return ResponseBuilder.notFound().build();
                }
                final var asset = optAsset.get();
                // Genuine cache miss + successful upstream fetch — the only
                // branch that should publish. Enqueue failures (bounded queue
                // full, lambda exception, ...) MUST NOT escape the serve
                // path — wrap the whole body.
                this.enqueueProxyEvent(tgz, headers, asset);
                this.auditAccess(ctx, tgz, headers, 0L, AuditLogger.OUTCOME_SUCCESS, null);
                String mime = asset.meta().contentType();
                if (Strings.isNullOrEmpty(mime)) {
                    throw new IllegalStateException("Failed to get 'Content-Type'");
                }
                String lastModified = asset.meta().lastModified();
                if (Strings.isNullOrEmpty(lastModified)) {
                    lastModified = new DateTimeNowStr().value();
                }
                // Stream content directly - no buffering needed.
                return ResponseBuilder.ok()
                    .header(ContentType.mime(mime))
                    .header("Last-Modified", lastModified)
                    .body(asset.dataPublisher())
                    .build();
            });
    }

    /**
     * Enqueue a proxy artifact event for the given asset.
     * Failures (bounded queue full, parse errors) are swallowed
     * so the serve path is never affected.
     *
     * @param tgz Asset path
     * @param headers Request headers
     * @param asset The resolved asset
     */
    private void enqueueProxyEvent(
        final String tgz,
        final Headers headers,
        final com.auto1.pantera.npm.proxy.model.NpmAsset asset
    ) {
        this.packages.ifPresent(queue -> {
            try {
                // Restore MDC on whatever thread this runs on (the upstream
                // fetch + storage save continuation may not be the request
                // thread) so the ProxyArtifactEvent ctor below auto-captures
                // THIS request's trace.id/client.ip instead of null or a
                // stale leftover value.
                RequestContextHeaders.bindToMdc(headers);
                Long millis = null;
                try {
                    final String lm = asset.meta().lastModified();
                    if (!Strings.isNullOrEmpty(lm)) {
                        millis = java.time.Instant.from(
                            java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME.parse(lm)
                        ).toEpochMilli();
                    }
                } catch (final Exception ex) {
                    EcsLogger.debug("com.auto1.pantera.npm")
                        .message("Failed to parse asset lastModified for proxy event")
                        .error(ex)
                        .field("log.source", "application")
                        .log();
                }
                final ProxyArtifactEvent event = new ProxyArtifactEvent(
                    new Key.From(tgz), this.repoName,
                    new Login(headers).getValue(),
                    java.util.Optional.ofNullable(millis)
                );
                if (!queue.offer(event)) {
                    com.auto1.pantera.metrics.EventsQueueMetrics
                        .recordDropped(this.repoName);
                }
            } catch (final Throwable t) {
                EcsLogger.warn("com.auto1.pantera.npm")
                    .message("Failed to enqueue proxy event; serve path unaffected")
                    .eventCategory("process")
                    .eventAction("queue_enqueue")
                    .eventOutcome("failure")
                    .field("repository.name", this.repoName)
                    .error(t)
                    .field("log.source", "application")
                    .log();
            }
        });
    }

    /**
     * Phase 10.5 profiler — emit per-phase histogram tagged by repo so the
     * npm cold-cache wall can be decomposed without bringing
     * {@link com.auto1.pantera.http.cache.BaseCachedProxySlice} into the
     * structurally-different npm path.
     */
    private void recordPhase(final String phase, final long startNs) {
        if (com.auto1.pantera.metrics.MicrometerMetrics.isInitialized()) {
            com.auto1.pantera.metrics.MicrometerMetrics.getInstance()
                .recordProxyPhaseDuration(this.repoName, phase, System.nanoTime() - startNs);
        }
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
    private AuditContext captureAuditContext(final Headers headers) {
        RequestContextHeaders.bindToMdc(headers);
        return new AuditContext(headers);
    }

    /**
     * Emit an {@link AuditLogger#access} event for a tarball request,
     * deriving artifact name/version from the same parser {@link
     * #cooldownRequest} uses; falls back to the raw asset path when the
     * path doesn't parse as a package/version tarball.
     */
    private void auditAccess(
        final AuditContext ctx, final String tgz, final Headers headers,
        final long size, final String outcome, final String reason
    ) {
        final Optional<CooldownRequest> parsed = this.cooldownRequest(tgz, headers);
        final String artifactName = parsed.map(CooldownRequest::artifact).orElse(tgz);
        final String version = parsed.map(CooldownRequest::version).orElse(null);
        AuditLogger.access(
            ctx, this.repoType, this.repoName, artifactName, version, size,
            new Login(headers).getValue(), outcome, reason
        );
    }

    private Optional<CooldownRequest> cooldownRequest(final String original, final Headers headers) {
        final String decoded = URLDecoder.decode(original, StandardCharsets.UTF_8);
        final int sep = decoded.indexOf("/-/");
        if (sep < 0) {
            return Optional.empty();
        }
        final String pkg = decoded.substring(0, sep);
        final String file = decoded.substring(decoded.lastIndexOf('/') + 1);
        if (!file.endsWith(".tgz")) {
            return Optional.empty();
        }
        final String base = file.substring(0, file.length() - 4);
        final String version = versionFromBase(base, pkg);
        if (version == null || version.isEmpty()) {
            return Optional.empty();
        }
        final String user = new Login(headers).getValue();
        return Optional.of(
            new CooldownRequest(
                this.repoType,
                this.repoName,
                pkg,
                version,
                user,
                Instant.now()
            )
        );
    }

    /**
     * Split the tarball basename (filename without {@code .tgz}) into the
     * version suffix, anchored on the KNOWN package name rather than
     * {@code lastIndexOf('-')}. A prerelease tarball such as
     * {@code pkg-1.2.3-beta.1.tgz} has a dash inside the version itself, so
     * the naive last-dash split previously yielded {@code beta.1} instead of
     * {@code 1.2.3-beta.1} — the cooldown lookup then keyed on the wrong
     * version and could block/allow the wrong release entirely (WS5.3).
     *
     * <p>The tarball filename never carries the npm scope (a scoped
     * package's tarball is {@code @scope/name/-/name-1.2.3.tgz}), so the
     * anchor is the package's bare (unscoped) name — the final path segment
     * of {@code pkg}.
     *
     * @param base Tarball filename with the {@code .tgz} suffix stripped
     * @param pkg Package name exactly as parsed from before the
     *     {@code /-/} separator (may be scoped, e.g. {@code @scope/name})
     * @return the version suffix, or {@code null} if {@code base} does not
     *     start with the expected {@code <bareName>-} prefix and no
     *     trailing dash exists to fall back on
     */
    private static String versionFromBase(final String base, final String pkg) {
        final int scopeSep = pkg.lastIndexOf('/');
        final String bareName = scopeSep >= 0 ? pkg.substring(scopeSep + 1) : pkg;
        final String anchor = bareName + "-";
        if (base.startsWith(anchor)) {
            return base.substring(anchor.length());
        }
        // Fallback for the (unexpected) case where the tarball filename
        // doesn't start with the package name the URL already told us —
        // best effort on the last dash rather than failing closed.
        final int dash = base.lastIndexOf('-');
        return dash < 0 ? null : base.substring(dash + 1);
    }
}
