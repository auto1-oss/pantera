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
import com.auto1.pantera.audit.AuditContext;
import com.auto1.pantera.audit.AuditLogger;
import com.auto1.pantera.composer.MinifiedMetadata;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.client.ClientSlices;
import com.auto1.pantera.http.client.UriClientSlice;
import com.auto1.pantera.http.headers.Login;
import com.auto1.pantera.http.log.EcsLogger;
import com.auto1.pantera.http.log.RequestContextHeaders;
import com.auto1.pantera.http.log.RequestTrace;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.cooldown.api.CooldownInspector;
import com.auto1.pantera.cooldown.api.CooldownRequest;
import com.auto1.pantera.cooldown.api.CooldownResult;
import com.auto1.pantera.cooldown.response.CooldownResponseRegistry;
import com.auto1.pantera.cooldown.response.CooldownVerdicts;
import com.auto1.pantera.cooldown.api.CooldownService;
import com.auto1.pantera.scheduling.ProxyArtifactEvent;

import javax.json.Json;
import javax.json.JsonObject;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.net.URI;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;

/**
 * Slice for downloading actual package zip files through proxy.
 * Emits events to database when packages are actually downloaded.
 *
 * <p><b>Trace context contract.</b> Trace context (trace.id / span.id /
 * span.parent.id) is inherited from the {@code EcsLoggingSlice} MDC scope
 * set at request entry. Any async hop introduced in this slice MUST use
 * {@code ContextualExecutor.contextualize(...)} (or an equivalent MDC
 * capture-and-restore) to preserve trace.id across the executor
 * boundary — without it, log lines emitted from the worker thread
 * surface in Kibana with no trace correlation back to the originating
 * request.
 *
 * @since 1.0
 */
public final class ProxyDownloadSlice implements Slice {

    /**
     * Pattern to match rewritten download URLs.
     * The repo prefix is stripped by TrimPathSlice, so path arrives as:
     * /dist/{vendor}/{package}/{version}.zip  (new format)
     * /dist/{vendor}/{package}/{version}      (legacy, no extension)
     */
    private static final Pattern DOWNLOAD_PATTERN = Pattern.compile(
        "^/dist/(?<vendor>[^/]+)/(?<package>[^/]+)/(?<version>.+?)(?:\\.zip)?$"
    );

    /**
     * Remote slice to fetch from (for same-host requests).
     */
    private final Slice remote;

    /**
     * HTTP clients for building dynamic slices per host.
     */
    private final ClientSlices clients;

    /**
     * Remote base URI (used to detect same-host downloads).
     */
    private final URI remoteBase;


    /**
     * Proxy artifact events queue.
     */
    private final Optional<Queue<ProxyArtifactEvent>> events;

    /**
     * Repository name.
     */
    private final String rname;
    
    /**
     * Repository type.
     */
    private final String rtype;
    
    /**
     * Storage to read cached metadata.
     */
    private final Storage storage;

    /**
     * Cooldown service.
     */
    private final CooldownService cooldown;

    /**
     * Cooldown inspector.
     */
    private final CooldownInspector inspector;

    /**
     * Ctor.
     *
     * @param remote Remote slice (AuthClientSlice over remoteBase)
     * @param clients HTTP clients
     * @param remoteBase Remote base URI
     * @param events Events queue
     * @param rname Repository name
     * @param rtype Repository type
     * @param storage Storage for reading cached metadata
     * @param cooldown Cooldown service
     * @param inspector Cooldown inspector
     */
    public ProxyDownloadSlice(
        final Slice remote,
        final ClientSlices clients,
        final URI remoteBase,
        final Optional<Queue<ProxyArtifactEvent>> events,
        final String rname,
        final String rtype,
        final Storage storage,
        final CooldownService cooldown,
        final CooldownInspector inspector
    ) {
        this.remote = remote;
        this.clients = clients;
        this.remoteBase = remoteBase;
        this.events = events;
        this.rname = rname;
        this.rtype = rtype;
        this.storage = storage;
        this.cooldown = cooldown;
        this.inspector = inspector;
    }

    @Override
    public CompletableFuture<Response> response(
        final RequestLine line,
        final Headers headers,
        final Content body
    ) {
        // Captured before any async hop below so the access-audit record
        // reflects THIS request's correlation context, not whatever (or
        // nothing) is bound to the worker thread that eventually runs the
        // storage/network continuations.
        final AuditContext ctx = this.captureAuditContext(headers);
        // CRITICAL FIX: Consume request body to prevent Vert.x resource leak
        // GET requests should have empty body, but we must consume it to complete the request
        return body.asBytesFuture().thenCompose(ignored -> {
            final String path = line.uri().getPath();
            EcsLogger.info("com.auto1.pantera.composer")
                .message("ProxyDownloadSlice handling request")
                .eventCategory("web")
                .eventAction("proxy_download")
                .field("url.path", path)
                .field("http.request.method", line.method().value())
                .field("log.source", "http")
                .log();
            EcsLogger.debug("com.auto1.pantera.composer")
                .message("Full request URI")
                .eventCategory("web")
                .eventAction("proxy_download")
                .field("url.full", line.uri().toString())
                .field("log.source", "application")
                .log();

            // Extract package info from rewritten URL
            final Matcher matcher = DOWNLOAD_PATTERN.matcher(path);
            if (!matcher.matches()) {
                EcsLogger.warn("com.auto1.pantera.composer")
                    .message("URL doesn't match download pattern (expected pattern: /dist/vendor/package/version)")
                    .eventCategory("web")
                    .eventAction("proxy_download")
                    .eventOutcome("failure")
                    .field("url.path", path)
                    .field("log.source", "application")
                    .log();
                // Still proxy to remote in case it's a valid request
                return this.remote.response(line, Headers.EMPTY, Content.EMPTY);
            }

            final String vendor = matcher.group("vendor");
            final String pkg = matcher.group("package");
            final String version = matcher.group("version");
            final String packageName = vendor + "/" + pkg;

            EcsLogger.info("com.auto1.pantera.composer")
                .message("Download request for package")
                .eventCategory("web")
                .eventAction("proxy_download")
                .field("package.name", packageName)
                .field("package.version", version)
                .field("log.source", "application")
                .log();

            // Evaluate cooldown before proceeding
            final String owner = new Login(headers).getValue();
            // Keyed like the metadata handlers (ComposerMetadataRequestDetector):
            // Composer names are case-insensitive, one block row per package.
            final CooldownRequest cdreq = new CooldownRequest(
                this.rtype,
                this.rname,
                packageName.toLowerCase(Locale.ROOT),
                version,
                owner,
                Instant.now()
            );

            // Cache-first: check local storage before network calls
            // New format uses .zip extension; also check legacy key without it.
            // A dev-branch dist requested for a specific commit (?ref=) is
            // cached per reference and never answered from the version-only
            // keys, which hold whatever commit the branch pointed at before.
            final DevDistReference refs = new DevDistReference();
            final Optional<String> ref = refs.requested(version, line.uri().getRawQuery());
            final Key distKey = ref
                .map(r -> refs.key(vendor, pkg, version, r))
                .orElseGet(() -> new Key.From("dist", vendor, pkg, version + ".zip"));
            final Key legacyKey = new Key.From("dist", vendor, pkg, version);
            return this.storage.exists(distKey).thenCompose(cached -> {
                if (cached) {
                    return CompletableFuture.completedFuture(distKey);
                }
                if (ref.isPresent()) {
                    return CompletableFuture.completedFuture((Key) null);
                }
                // Fall back to legacy key (no .zip)
                return this.storage.exists(legacyKey).thenApply(
                    legacy -> legacy ? legacyKey : null
                );
            }).thenCompose(foundKey -> {
                if (foundKey != null) {
                    // Cache hit: artifact was already published to the DB
                    // the first time it was cached — this is a read, not a
                    // publish. No ProxyArtifactEvent here; audit as access.
                    EcsLogger.info("com.auto1.pantera.composer")
                        .message("Cache HIT for dist artifact")
                        .eventCategory("web")
                        .eventAction("cache_hit")
                        .eventOutcome("success")
                        .field("package.name", packageName)
                        .field("package.version", version)
                        .field("log.source", "application")
                        .log();
                    return this.storage.value(foundKey).thenApply(content -> {
                        AuditLogger.access(
                            ctx, this.rtype, this.rname, packageName, version,
                            content.size().orElse(0L), owner,
                            AuditLogger.OUTCOME_SUCCESS, null
                        );
                        return ResponseBuilder.ok()
                            .header("Content-Type", "application/zip")
                            .body(content)
                            .build();
                    });
                }
                // Cache miss — evaluate cooldown, then fetch from upstream.
                // The version is judged by the release date of the stored
                // package list: the download can come before any list
                // request judged it (the list was refreshed in the
                // background, or the archive is asked for directly), and
                // Composer has no other source of the date.
                return this.findListed(packageName, version, ref).thenCompose(
                    listed -> this.judge(cdreq, listed).thenCompose(result -> {
                    if (result.blocked()) {
                        EcsLogger.info("com.auto1.pantera.composer")
                            .message("Cooldown blocked download")
                            .eventCategory("web")
                            .eventAction("proxy_download")
                            .eventOutcome("failure")
                            .field("event.reason", "cooldown_active")
                            .field("package.name", packageName)
                            .field("package.version", version)
                            .field("log.source", "application")
                            .log();
                        AuditLogger.access(
                            ctx, this.rtype, this.rname, packageName, version, 0L,
                            owner, AuditLogger.OUTCOME_FAILURE, AuditLogger.REASON_COOLDOWN_ACTIVE
                        );
                        return CompletableFuture.completedFuture(
                            CooldownResponseRegistry.instance()
                                .getOrThrow(this.rtype)
                                .forbidden(result.block().orElseThrow())
                        );
                    }
                    if (CooldownVerdicts.refusesDownload(result, false)) {
                        return CompletableFuture.completedFuture(
                            CooldownVerdicts.unavailable(cdreq, headers)
                        );
                    }
                    return this.fetchAndCache(
                        line, headers, ctx, packageName, version, distKey, ref, listed
                    );
                }));
            });
        });
    }

    /**
     * Cooldown verdict on a download: by the release date of the stored
     * package list when it gives one, otherwise by the inspector.
     *
     * @param request Cooldown request
     * @param listed The version in the stored package list, if it is there
     * @return Verdict
     */
    private CompletableFuture<CooldownResult> judge(
        final CooldownRequest request, final Optional<Listed> listed
    ) {
        final Optional<Instant> released = listed.flatMap(Listed::released);
        final CompletableFuture<CooldownResult> verdict;
        if (released.isPresent()) {
            verdict = this.cooldown.evaluateWithKnownDate(request, released);
        } else {
            verdict = this.cooldown.evaluate(request, this.inspector);
        }
        return verdict;
    }

    /**
     * Fetch dist from upstream, cache to storage, then return response.
     */
    private CompletableFuture<Response> fetchAndCache(
        final RequestLine line,
        final Headers headers,
        final AuditContext ctx,
        final String packageName,
        final String version,
        final Key distKey,
        final Optional<String> ref,
        final Optional<Listed> listed
    ) {
        final String owner = new Login(headers).getValue();
        final Optional<String> found = listed.map(Listed::url);
        return CompletableFuture.completedFuture(found).thenCompose(originalUrl -> {
            if (originalUrl.isEmpty()) {
                EcsLogger.error("com.auto1.pantera.composer")
                    .message("Could not find original URL for package")
                    .eventCategory("web")
                    .eventAction("proxy_download")
                    .eventOutcome("failure")
                    .field("package.name", packageName)
                    .field("package.version", version)
                    .field("log.source", "application")
                    .log();
                AuditLogger.access(
                    ctx, this.rtype, this.rname, packageName, version, 0L,
                    owner, AuditLogger.OUTCOME_FAILURE, AuditLogger.REASON_NOT_FOUND
                );
                return CompletableFuture.completedFuture(
                    ResponseBuilder.notFound().build()
                );
            }
            final String orig = originalUrl.get();
            final URI ouri = URI.create(orig);
            final Slice target;
            if (sameHost(this.remoteBase, ouri)) {
                target = this.remote;
            } else {
                // SECURITY (2.2.9): dist.url is publisher-influenced metadata.
                // A cross-host dist is only dialed when the egress policy
                // allows the destination (the Jetty resolver re-checks after
                // DNS); a denied destination is an upstream failure.
                final java.util.Optional<String> denied = ProxyDownloadSlice.egressDenial(ouri);
                if (denied.isPresent()) {
                    EcsLogger.warn("com.auto1.pantera.composer")
                        .message("dist.url refused by egress policy: " + denied.get())
                        .eventCategory("network")
                        .eventAction("egress_denied")
                        .eventOutcome("failure")
                        .field("url.full", orig)
                        .field("destination.address", ouri.getHost())
                        .field("event.reason", denied.get())
                        .field("repository.name", this.rname)
                        .field("log.source", "application")
                        .log();
                    return CompletableFuture.completedFuture(
                        ResponseBuilder.from(com.auto1.pantera.http.RsStatus.byCode(502))
                            .textBody("dist destination not allowed")
                            .build()
                    );
                }
                target = new UriClientSlice(this.clients, baseOf(ouri));
            }
            final String pathWithQuery = buildPathWithQuery(ouri);
            final RequestLine newLine = RequestLine.from(
                line.method().value() + " " + pathWithQuery + " " + line.version()
            );
            final Headers out = buildUpstreamHeaders(headers);
            EcsLogger.debug("com.auto1.pantera.composer")
                .message("Fetching dist from upstream")
                .eventCategory("web")
                .eventAction("proxy_download")
                .field("url.original", orig)
                .field("log.source", "application")
                .log();
            return target.response(newLine, out, Content.EMPTY).thenCompose(response -> {
                if (!response.status().success()) {
                    EcsLogger.warn("com.auto1.pantera.composer")
                        .message("Upstream download failed with status "
                            + response.status().code() + " (relayed)")
                        .eventCategory("web")
                        .eventAction("proxy_download")
                        .eventOutcome("failure")
                        .field("event.reason", "upstream_status_" + response.status().code())
                        .field("package.name", packageName)
                        .field("package.version", version)
                        .field("http.response.status_code", response.status().code())
                        .field("url.full", orig)
                        .requestContext(headers)
                        .field("log.source", "http")
                        .log();
                    AuditLogger.access(
                        ctx, this.rtype, this.rname, packageName, version, 0L, owner,
                        AuditLogger.OUTCOME_FAILURE,
                        response.status().code() == 404
                            ? AuditLogger.REASON_NOT_FOUND
                            : AuditLogger.REASON_UPSTREAM_UNAVAILABLE
                    );
                    return CompletableFuture.completedFuture(response);
                }
                if (RequestTrace.instance().traced(headers)) {
                    // A Troubleshoot replay asks what a client would get: the
                    // upstream's archive is handed on as it comes. It is not
                    // stored, so no event for the search index is written:
                    // an index row for this proxy would change which member
                    // a group asks from then on.
                    return CompletableFuture.completedFuture(
                        ResponseBuilder.ok()
                            .header("Content-Type", "application/zip")
                            .body(response.body())
                            .build()
                    );
                }
                // STREAM the dist through to the client and the cache at once.
                // Before 2.2.9 the whole upstream body was materialised with
                // asBytesFuture() — an artifact of any size the upstream chose
                // to send sat in heap before the first byte reached anyone
                // (resource-dos F53). ProxyCacheWriter tees the upstream stream
                // to the response and to a temp file that commits on completion.
                final com.auto1.pantera.http.cache.ProxyCacheWriter writer =
                    new com.auto1.pantera.http.cache.ProxyCacheWriter(this.storage, this.rname);
                final com.auto1.pantera.http.context.RequestContext rctx =
                    new com.auto1.pantera.http.context.RequestContext(
                        ctx.traceId(), null, this.rname, orig
                    );
                return writer.streamThroughAndCommit(
                    distKey, orig, response.body().size(), response.body(), null, null, rctx
                ).toCompletableFuture().thenApply(result -> {
                    if (result instanceof com.auto1.pantera.http.fault.Result.Err<?>) {
                        AuditLogger.access(
                            ctx, this.rtype, this.rname, packageName, version, 0L,
                            owner, AuditLogger.OUTCOME_FAILURE,
                            AuditLogger.REASON_UPSTREAM_UNAVAILABLE
                        );
                        return ResponseBuilder.badGateway()
                            .textBody("Upstream temporarily unavailable")
                            .build();
                    }
                    @SuppressWarnings("unchecked")
                    final com.auto1.pantera.http.cache.ProxyCacheWriter.StreamedArtifact streamed =
                        ((com.auto1.pantera.http.fault.Result.Ok<
                            com.auto1.pantera.http.cache.ProxyCacheWriter.StreamedArtifact
                        >) result).value();
                    // Publish + audit only once the cache write actually commits —
                    // a genuine cache miss + successful upstream fetch is the only
                    // branch that should publish.
                    // The size is read back from the committed cache entry:
                    // upstreams that stream without Content-Length (GitHub
                    // zipballs) declare no size, and 0 is not a valid audit
                    // package.size.
                    streamed.verificationOutcome()
                        .thenCompose(outcome -> {
                            if (outcome instanceof com.auto1.pantera.http.fault.Result.Ok<?>) {
                                return this.committedSize(distKey).thenApply(Optional::of);
                            }
                            return CompletableFuture.completedFuture(Optional.<Long>empty());
                        })
                        .thenAccept(committed -> committed.ifPresent(size -> {
                            EcsLogger.info("com.auto1.pantera.composer")
                                .message("Cached streamed dist artifact to storage")
                                .eventCategory("web")
                                .eventAction("proxy_download")
                                .eventOutcome("success")
                                .field("package.name", packageName)
                                .field("package.version", version)
                                .field("file.size", size)
                                .field("log.source", "application")
                                .log();
                            this.emitEvent(packageName, version, headers);
                            AuditLogger.access(
                                ctx, this.rtype, this.rname, packageName, version,
                                size, owner, AuditLogger.OUTCOME_SUCCESS, null
                            );
                        }));
                    return ResponseBuilder.ok()
                        .header("Content-Type", "application/zip")
                        .body(streamed.body())
                        .build();
                });
            });
        });
    }

    /**
     * Build a minimal set of upstream headers.
     * Copies User-Agent from client if present; otherwise sets a default.
     * Adds a generic Accept header suitable for binary content.
     */
    private static Headers buildUpstreamHeaders(final Headers incoming) {
        final Headers out = new Headers();
        final java.util.List<com.auto1.pantera.http.headers.Header> ua = incoming.find("User-Agent");
        if (!ua.isEmpty()) {
            out.add(ua.getFirst(), true);
        } else {
            out.add("User-Agent",
                com.auto1.pantera.http.PanteraUserAgent.userAgentWithComponent("composer-proxy"));
        }
        out.add("Accept", "application/octet-stream, */*");
        return out;
    }

    /**
     * Name-level / literal-IP egress check for a cross-host dist (no DNS —
     * this runs on the reactive path; the resolver guards resolved names).
     * Judged by the live admin egress policy (DB-backed, env fallback), the
     * same one the outbound resolver enforces.
     * @param uri Dist URI
     * @return Reason when denied, else empty
     */
    private static java.util.Optional<String> egressDenial(final URI uri) {
        final com.auto1.pantera.http.client.egress.EgressPolicy policy =
            com.auto1.pantera.http.client.egress.EgressSettingsRegistry.policy().get();
        final String host = uri.getHost();
        final java.util.Optional<String> byName = policy.hostRejection(host);
        if (byName.isPresent()) {
            return byName;
        }
        // DNS-free: only a strictly valid IP literal is parsed; a hostname
        // (or a malformed numeric host) is left to the egress resolver.
        return policy.literalRejection(host);
    }

    /**
     * Build base URI (scheme://host[:port]) for given URI.
     *
     * @param uri Input URI
     * @return Base URI
     */
    private static URI baseOf(final URI uri) {
        final int port = uri.getPort();
        final String auth = (port == -1)
            ? String.format("%s://%s", uri.getScheme(), uri.getHost())
            : String.format("%s://%s:%d", uri.getScheme(), uri.getHost(), port);
        return URI.create(auth);
    }

    /**
     * Build path with optional query for request line.
     *
     * @param uri URI
     * @return Path with query
     */
    private static String buildPathWithQuery(final URI uri) {
        final String path = (uri.getRawPath() == null || uri.getRawPath().isEmpty()) ? "/" : uri.getRawPath();
        final String query = uri.getRawQuery();
        if (query == null || query.isEmpty()) {
            return path;
        }
        return path + "?" + query;
    }

    /**
     * Check if two URIs point to the same host:port and scheme.
     *
     * @param a First URI
     * @param b Second URI
     * @return True if same scheme, host and port
     */
    private static boolean sameHost(final URI a, final URI b) {
        return safeEq(a.getScheme(), b.getScheme())
            && safeEq(a.getHost(), b.getHost())
            && effectivePort(a) == effectivePort(b);
    }

    private static int effectivePort(final URI u) {
        final int p = u.getPort();
        if (p != -1) {
            return p;
        }
        final String scheme = u.getScheme();
        if ("https".equalsIgnoreCase(scheme)) {
            return 443;
        }
        if ("http".equalsIgnoreCase(scheme)) {
            return 80;
        }
        return -1;
    }

    private static boolean safeEq(final String s1, final String s2) {
        return s1 == null ? s2 == null : s1.equalsIgnoreCase(s2);
    }
    
    /**
     * Find a version in the cached package list: its original download URL
     * and its release date.
     *
     * @param packageName Package name (vendor/package)
     * @param version Version
     * @param ref Requested dist reference (dev versions), if any
     * @return The version as listed, or empty
     */
    private CompletableFuture<Optional<Listed>> findListed(
        final String packageName,
        final String version,
        final Optional<String> ref
    ) {
        // Metadata is cached by CachedProxySlice with .json extension. Stable
        // and dev-branch versions live in separate files (Composer v2 serves
        // dev branches from /p2/<pkg>~dev.json, cached as <pkg>~dev.json), so
        // a version absent from the stable file is looked up in the dev file.
        return this.listedFrom(new Key.From(packageName + ".json"), packageName, version, ref)
            .thenCompose(found -> {
                if (found.isPresent()) {
                    return CompletableFuture.completedFuture(found);
                }
                return this.listedFrom(
                    new Key.From(packageName + "~dev.json"), packageName, version, ref
                );
            });
    }

    /**
     * Resolve a version's original dist URL and release date from one cached
     * metadata file.
     *
     * @param metadataKey Cached metadata file
     * @param packageName Package name ({@code vendor/pkg})
     * @param version Version
     * @param ref Requested dist reference: the version's current
     *     {@code dist.reference} must match it, otherwise the URL (which
     *     builds a different commit) is not returned
     * @return The version as listed, or empty when the file or the version
     *     is absent
     */
    private CompletableFuture<Optional<Listed>> listedFrom(
        final Key metadataKey,
        final String packageName,
        final String version,
        final Optional<String> ref
    ) {
        return this.storage.exists(metadataKey).thenCompose(exists -> {
            if (!exists) {
                EcsLogger.warn("com.auto1.pantera.composer")
                    .message("Metadata not found for package")
                    .eventCategory("web")
                    .eventAction("proxy_download")
                    .eventOutcome("failure")
                    .field("package.name", packageName)
                    .field("log.source", "application")
                    .log();
                return CompletableFuture.completedFuture(Optional.empty());
            }
            
            return this.storage.value(metadataKey).thenCompose(content ->
                content.asBytesFuture().thenApply(bytes -> {
                    try {
                        // A composer/2.0 minified list leaves out of an entry what
                        // equals the entry before it, the release time included.
                        final String json = new String(
                            new MinifiedMetadata().expandBytes(bytes), StandardCharsets.UTF_8
                        );
                        final JsonObject metadata = Json.createReader(new StringReader(json)).readObject();
                        
                        final JsonObject packages = metadata.getJsonObject("packages");
                        if (packages == null) {
                            return Optional.empty();
                        }
                        final javax.json.JsonValue pkgVal = packages.get(packageName);
                        if (pkgVal == null) {
                            return Optional.empty();
                        }

                        JsonObject versionData = null;
                        if (pkgVal.getValueType() == javax.json.JsonValue.ValueType.ARRAY) {
                            final javax.json.JsonArray arr = pkgVal.asJsonArray();
                            for (javax.json.JsonValue v : arr) {
                                final JsonObject vo = v.asJsonObject();
                                final String vstr = vo.getString("version", "");
                                if (versionEquals(vstr, version)) {
                                    versionData = vo;
                                    break;
                                }
                            }
                        } else {
                            final JsonObject versions = pkgVal.asJsonObject();
                            versionData = versions.getJsonObject(version);
                            if (versionData == null) {
                                // try normalized key without leading 'v'
                                versionData = versions.getJsonObject(stripV(version));
                            }
                        }

                        if (versionData == null) {
                            return Optional.empty();
                        }

                        final JsonObject dist = versionData.getJsonObject("dist");
                        if (dist == null) {
                            return Optional.empty();
                        }
                        if (ref.isPresent() && !ref.get().equals(referenceOf(dist))) {
                            EcsLogger.warn("com.auto1.pantera.composer")
                                .message("Requested dev dist reference is not the current one in metadata")
                                .eventCategory("web")
                                .eventAction("proxy_download")
                                .eventOutcome("failure")
                                .field("package.name", packageName)
                                .field("package.version", version)
                                .field("log.source", "application")
                                .log();
                            return Optional.empty();
                        }

                        // Get original URL from cached metadata
                        // Cached file now has rewritten format with "original_url" field
                        // containing the actual remote URL (GitHub/packagist)
                        String originalUrl = null;
                        if (dist.containsKey("original_url")) {
                            originalUrl = dist.getString("original_url");
                            EcsLogger.info("com.auto1.pantera.composer")
                                .message("Using original_url from metadata")
                                .eventCategory("web")
                                .eventAction("proxy_download")
                                .field("package.name", packageName)
                                .field("package.version", version)
                                .field("url.original", originalUrl)
                                .field("log.source", "application")
                                .log();
                        } else if (dist.containsKey("url")) {
                            // Fallback to "url" for backward compatibility
                            originalUrl = dist.getString("url");
                            EcsLogger.warn("com.auto1.pantera.composer")
                                .message("No original_url found in dist, using url field")
                                .eventCategory("web")
                                .eventAction("proxy_download")
                                .field("package.name", packageName)
                                .field("package.version", version)
                                .field("url.original", originalUrl)
                                .field("log.source", "application")
                                .log();
                        }
                        if (originalUrl == null || originalUrl.isEmpty()) {
                            EcsLogger.warn("com.auto1.pantera.composer")
                                .message("No dist URL found for package")
                                .eventCategory("web")
                                .eventAction("proxy_download")
                                .eventOutcome("failure")
                                .field("package.name", packageName)
                                .field("package.version", version)
                                .field("log.source", "application")
                                .log();
                            return Optional.empty();
                        }
                        EcsLogger.info("com.auto1.pantera.composer")
                            .message("Found original URL for package")
                            .eventCategory("web")
                            .eventAction("proxy_download")
                            .field("package.name", packageName)
                            .field("package.version", version)
                            .field("url.original", originalUrl)
                            .field("log.source", "application")
                            .log();
                        return Optional.of(
                            new Listed(originalUrl, ProxyDownloadSlice.released(versionData))
                        );
                    } catch (Exception ex) {
                        EcsLogger.error("com.auto1.pantera.composer")
                            .message("Failed to parse metadata")
                            .eventCategory("web")
                            .eventAction("proxy_download")
                            .eventOutcome("failure")
                            .field("package.name", packageName)
                            .error(ex)
                            .field("log.source", "application")
                            .log();
                        return Optional.empty();
                    }
                })
            );
        });
    }

    /**
     * Size of a committed cache entry; 0 when the storage cannot report it.
     *
     * @param key Cache key
     * @return Size in bytes
     */
    private CompletableFuture<Long> committedSize(final Key key) {
        return this.storage.metadata(key)
            .<Long>thenApply(
                meta -> meta.read(com.auto1.pantera.asto.Meta.OP_SIZE)
                    .map(Long::longValue).orElse(0L)
            )
            .exceptionally(err -> 0L);
    }

    /**
     * The {@code dist.reference} string of a dist, or null.
     *
     * @param dist Dist object
     * @return Reference or null
     */
    private static String referenceOf(final JsonObject dist) {
        final javax.json.JsonValue value = dist.get("reference");
        return value instanceof javax.json.JsonString str ? str.getString() : null;
    }

    /**
     * Release date of a version entry: its {@code time}, when it reads.
     *
     * @param entry Version entry of the package list
     * @return Release date, empty when absent or unreadable
     */
    private static Optional<Instant> released(final JsonObject entry) {
        final javax.json.JsonValue time = entry.get("time");
        Optional<Instant> res = Optional.empty();
        if (time instanceof javax.json.JsonString str) {
            try {
                res = Optional.of(OffsetDateTime.parse(str.getString()).toInstant());
            } catch (final DateTimeParseException ex) {
                res = Optional.empty();
            }
        }
        return res;
    }

    private static boolean versionEquals(final String a, final String b) {
        return stripV(a).equals(stripV(b));
    }

    private static String stripV(final String v) {
        if (v == null) {
            return "";
        }
        return v.startsWith("v") || v.startsWith("V") ? v.substring(1) : v;
    }

    /**
     * Emit event for downloaded package.
     *
     * @param packageName Package name
     * @param version Package version
     * @param headers Request headers
     */
    private void emitEvent(final String packageName, final String version, final Headers headers) {
        if (this.events.isEmpty()) {
            EcsLogger.debug("com.auto1.pantera.composer")
                .message("Events queue is empty, skipping event")
                .eventCategory("web")
                .eventAction("proxy_download")
                .field("package.name", packageName)
                .field("log.source", "application")
                .log();
            return;
        }
        // Restore MDC on whatever thread this runs on (the storage-save
        // continuation may not be the request thread) so the
        // ProxyArtifactEvent ctor below auto-captures THIS request's
        // trace.id/client.ip instead of null or a stale leftover value.
        RequestContextHeaders.bindToMdc(headers);
        final String owner = new Login(headers).getValue();
        // Store key as "packageName/version" so processor knows which version was downloaded
        final Key eventKey = new Key.From(packageName, version);
        this.events.get().add(
            new ProxyArtifactEvent(
                eventKey,
                this.rname,
                owner,
                Optional.empty()  // No release date from download
            )
        );
        EcsLogger.info("com.auto1.pantera.composer")
            .message("Emitted download event (queue size: " + this.events.get().size() + ")")
            .eventCategory("web")
            .eventAction("proxy_download")
            .eventOutcome("success")
            .field("package.name", packageName)
            .field("package.version", version)
            .field("user.name", owner)
            .field("log.source", "application")
            .log();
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
     * A version as the cached package list gives it.
     *
     * @param url Original download URL
     * @param released Release date, empty when the list gives none
     */
    private record Listed(String url, Optional<Instant> released) {
    }
}
