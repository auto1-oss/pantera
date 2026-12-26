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
package com.auto1.pantera.pypi.http;

import com.auto1.pantera.asto.PanteraIOException;
import com.auto1.pantera.asto.Content;
import com.auto1.pantera.asto.Key;
import com.auto1.pantera.asto.Storage;
import com.auto1.pantera.asto.ValueNotFoundException;
import com.auto1.pantera.asto.cache.Cache;
import com.auto1.pantera.asto.cache.CacheControl;
import com.auto1.pantera.asto.cache.FromStorageCache;
import com.auto1.pantera.asto.cache.Remote;
import com.auto1.pantera.asto.ext.KeyLastPart;
import com.auto1.pantera.audit.AuditContext;
import com.auto1.pantera.audit.AuditLogger;
import com.auto1.pantera.cooldown.api.CooldownInspector;
import com.auto1.pantera.cooldown.api.CooldownRequest;
import com.auto1.pantera.cooldown.api.CooldownResult;
import com.auto1.pantera.cooldown.response.CooldownResponseFactory;
import com.auto1.pantera.cooldown.response.CooldownResponseRegistry;
import com.auto1.pantera.cooldown.api.CooldownService;
import com.auto1.pantera.cooldown.response.CooldownVerdicts;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.cache.ListRevalidation;
import com.auto1.pantera.http.cache.NegativeCache;
import com.auto1.pantera.http.cache.UpstreamMiss;
import com.auto1.pantera.http.context.ContextualExecutor;
import com.auto1.pantera.http.log.AnswerReason;
import com.auto1.pantera.http.log.EcsLogger;
import com.auto1.pantera.http.log.EcsMdc;
import com.auto1.pantera.http.log.RequestContextHeaders;
import com.auto1.pantera.http.log.RequestReasons;
import com.auto1.pantera.http.log.RequestTrace;
import com.auto1.pantera.http.resilience.SingleFlight;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.client.ClientSlices;
import com.auto1.pantera.http.client.auth.AuthClientSlice;
import com.auto1.pantera.http.client.auth.Authenticator;
import com.auto1.pantera.http.headers.Header;
import com.auto1.pantera.http.headers.Login;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqMethod;
import com.auto1.pantera.http.slice.KeyFromPath;
import com.auto1.pantera.pypi.NormalizedProjectName;
import com.auto1.pantera.pypi.cooldown.PypiJsonHandler;
import com.auto1.pantera.pypi.cooldown.PypiSimpleHandler;
import com.auto1.pantera.scheduling.ProxyArtifactEvent;
import com.github.benmanes.caffeine.cache.Caffeine;
import java.util.Locale;

import java.io.IOException;
import java.net.URI;
import java.net.URLConnection;
import java.nio.charset.StandardCharsets;
import java.nio.ByteBuffer;
import java.nio.file.NoSuchFileException;
import java.util.Arrays;
import java.time.Instant;
import java.time.Duration;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.StreamSupport;
import java.util.stream.Collectors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.MDC;

/**
 * Slice that proxies request with given request line and empty headers and body,
 * caches and returns response from remote.
 */
final class ProxySlice implements Slice {

    /**
     * Request header with which {@link CachedPyProxySlice} says it stores the
     * distribution file it asks for, after checking it against the digests
     * its project page lists: this slice then hands the upstream's bytes on
     * without a copy of its own, which would be stored unchecked (and
     * written twice).
     */
    static final String STORED_BY_CALLER = "X-Pantera-Stored-By-Caller";

    /**
     * Path of a distribution file, of every kind PyPI has served: source
     * archives ({@code .tar.gz}, {@code .tgz}, {@code .tar.bz2}, {@code .tbz},
     * {@code .tar.xz}, {@code .txz}, {@code .tar.Z}, {@code .tar}, {@code .zip})
     * and built distributions ({@code .whl}, {@code .egg}, {@code .exe},
     * {@code .msi}, {@code .rpm}, {@code .dmg}, {@code .deb}). A file is an
     * artifact: cooldown is evaluated for it, the search index is told about
     * it and it is streamed, never buffered like a project page.
     */
    static final String FORMATS =
        ".*\\.(whl|egg|tar\\.gz|tgz|tar\\.bz2|tbz|tar\\.xz|txz|tar\\.Z|tar|zip"
            + "|exe|msi|rpm|dmg|deb)";

    /**
     * Reason of the 404 for a project page the upstream served without files.
     */
    private static final String NO_FILES = "upstream_no_files";

    /**
     * Key used for an empty last path segment (the root project index).
     * The root index is declined in {@link #response}, so nothing is ever
     * stored under it; normalised project names never contain {@code _}.
     */
    private static final Key ROOT_INDEX = new Key.From("_root_index");

    /**
     * Pattern to rewrite HTML links pointing to upstream packages.
     * Captures href and all other attributes (like data-yanked) to preserve them.
     */
    private static final Pattern HREF_PACKAGES =
        Pattern.compile("<a\\s+([^>]*?href\\s*=\\s*\")(https?://[^\\\"#]+)(/packages/[^\\\"#]*)(#[^\\\"]*)?\"([^>]*)>");

    /**
     * Pattern to rewrite JSON urls pointing to upstream packages.
     */
    private static final Pattern JSON_PACKAGES =
        Pattern.compile("\\\"url\\\"\\s*:\\s*\\\"(https?://[^\\\"#]+)(/packages/[^\\\"#]*)(#[^\\\"]*)?\\\"");

    private static final DateTimeFormatter RFC_1123 = DateTimeFormatter.RFC_1123_DATE_TIME;

    /**
     * Outcome of a page refresh that stored the page the upstream sent.
     */
    private static final String REFRESHED = "refreshed";

    /**
     * Outcome of a page refresh the upstream answered {@code 304}: the
     * stored page is current.
     */
    private static final String NOT_MODIFIED = "not_modified";

    /**
     * Outcome of a page refresh that kept the stored page because the
     * upstream sent a page without files.
     */
    private static final String UNCHANGED = "unchanged";

    /**
     * Origin.
     */
    private final Slice origin;

    /**
     * HTTP clients.
     */
    private final ClientSlices clients;

    /**
     * Authenticator to access upstream remotes.
     */
    private final Authenticator auth;

    /**
     * Record of upstream credentials not sent to an untrusted mirror host.
     */
    private static final com.auto1.pantera.http.client.auth.WithheldCredentialsLog WITHHELD =
        new com.auto1.pantera.http.client.auth.WithheldCredentialsLog(
            "com.auto1.pantera.pypi", "mirror_credentials_withheld", "Mirror"
        );

    /**
     * Which mirror hosts may receive {@link #auth}: the configured upstream
     * host, its parent domain, or the allowlist. Unknown upstream (legacy
     * ctors) = credentials never leave for a mirror (2.2.9).
     */
    private final com.auto1.pantera.http.client.auth.RealmTrust mirrorTrust;

    /**
     * Cache.
     */
    private final Cache cache;

    /**
     * Proxy artifacts events.
     */
    private final Optional<Queue<ProxyArtifactEvent>> events;

    /**
     * Repository storage (async) for cache-first lookup.
     */
    private final Storage asyncStorage;

    /**
     * Repository name.
     */
    private final String rname;

    /**
     * Repository type.
     */
    private final String rtype;

    /**
     * Cooldown service.
     */
    private final CooldownService cooldown;

    /**
     * Cooldown inspector.
     */
    private final CooldownInspector inspector;

    /**
     * Mirror map repository path -> upstream URI.
     * Bounded cache to prevent unbounded memory growth from accumulating package links.
     * Size: 10,000 entries (typical: 100 packages × 50 versions × 2 (artifact + metadata) = 10k)
     * TTL: 1 hour (index pages are typically cached upstream for similar duration)
     */
    private final com.github.benmanes.caffeine.cache.Cache<String, URI> mirrors;

    /**
     * Cache control for index pages (metadata).
     * Uses TTL-based validation to refresh stale index pages from upstream.
     */
    private final CacheControl indexCacheControl;

    /**
     * Index pages currently being refreshed in background (stale-while-revalidate).
     * Prevents duplicate refresh operations for the same index; entries older
     * than ten minutes are treated as abandoned (a hung refresh must not pin
     * its key until restart — see {@link com.auto1.pantera.http.resilience.InFlightGuard}).
     */
    private final com.auto1.pantera.http.resilience.InFlightGuard refreshing;

    /**
     * Validators of the stored pages and the upstream's {@code 304}
     * answers, for conditional refreshes.
     */
    private final ListRevalidation lists;

    /**
     * Lifetime of a project page.
     */
    private final Duration listLifetime;

    /**
     * Cache control for the PEP 658 metadata of a file, which does not
     * change.
     */
    private final CacheControl fileMetadataControl;

    /**
     * {@code /simple/<pkg>/} cooldown handler. Filters blocked versions
     * out of PEP 503 HTML (or PEP 691 JSON) Simple Index responses.
     *
     * <p>Before this wiring the registered {@code PypiMetadataFilter}
     * bundle was dead infrastructure — the proxy's {@link #serveNonArtifact}
     * path never invoked {@code MetadataFilterService.filterMetadata}
     * (exactly the same failure mode Go had before commit
     * {@code 1eb53ceb}). This handler is where that trio now runs.</p>
     */
    private final PypiSimpleHandler simpleHandler;

    /**
     * {@code /pypi/<pkg>/json} cooldown handler. Closes the unbounded
     * resolution gap on the JSON API surface — tools like poetry and
     * pip-tools resolve {@code pip install foo} via this endpoint, and
     * without filtering a blocked version would leak to the client.
     */
    private final PypiJsonHandler jsonHandler;

    /**
     * Largest project page rewritten, in bytes.
     */
    private final int indexLimit;

    /**
     * Project pages fetched or refreshed from the upstream to date a file
     * that is not cached: concurrent misses of one project share one
     * request for its page.
     */
    private final SingleFlight<String, ProjectPage> pages;

    /**
     * Ctor with the default lifetime of a project page.
     * @param clients HTTP clients
     * @param auth Authenticator
     * @param origin Origin slice
     * @param backend Backend storage
     * @param cache Cache
     * @param events Artifact events queue
     * @param rname Repository name
     * @param rtype Repository type
     * @param cooldown Cooldown service
     * @param inspector Cooldown inspector
     */
    ProxySlice(final ClientSlices clients, final Authenticator auth,
        final Slice origin, final Storage backend, final Cache cache,
        final Optional<Queue<ProxyArtifactEvent>> events,
        final String rname,
        final String rtype,
        final CooldownService cooldown,
        final CooldownInspector inspector,
        final Slice jsonApiUpstream) {
        this(clients, auth, origin, backend, cache, events, rname, rtype,
            cooldown, inspector, jsonApiUpstream, CacheTimeControl.DEFAULT_TTL);
    }

    /**
     * Ctor with configurable metadata TTL.
     * @param clients HTTP clients
     * @param auth Authenticator
     * @param origin Origin slice
     * @param backend Backend storage
     * @param cache Cache
     * @param events Artifact events queue
     * @param rname Repository name
     * @param rtype Repository type
     * @param cooldown Cooldown service
     * @param inspector Cooldown inspector
     * @param jsonApiUpstream Direct upstream slice for /pypi/{pkg}/{ver}/json
     *  (used by PypiJsonHandler to filter blocked versions out of PyPI's JSON
     *  metadata response — typically pypi.org regardless of the Simple-API mirror)
     * @param metadataTtl TTL for index page cache
     */
    ProxySlice(final ClientSlices clients, final Authenticator auth,
        final Slice origin, final Storage backend, final Cache cache,
        final Optional<Queue<ProxyArtifactEvent>> events,
        final String rname,
        final String rtype,
        final CooldownService cooldown,
        final CooldownInspector inspector,
        final Slice jsonApiUpstream,
        final Duration metadataTtl) {
        this(clients, auth, origin, backend, cache, events, rname, rtype,
            cooldown, inspector, jsonApiUpstream, metadataTtl, null);
    }

    /**
     * Ctor aware of the configured upstream so mirror fetches can bind the
     * upstream credentials to trusted hosts only, with the default bound of
     * a project page the proxy rewrites.
     * @param clients HTTP clients
     * @param auth Authenticator
     * @param origin Origin slice
     * @param backend Backend storage
     * @param cache Cache
     * @param events Artifact events queue
     * @param rname Repository name
     * @param rtype Repository type
     * @param cooldown Cooldown service
     * @param inspector Cooldown inspector
     * @param jsonApiUpstream Direct upstream slice for /pypi/{pkg}/{ver}/json
     * @param metadataTtl TTL for index page cache
     * @param upstream Configured upstream URI the credentials belong to (nullable)
     */
    ProxySlice(final ClientSlices clients, final Authenticator auth,
        final Slice origin, final Storage backend, final Cache cache,
        final Optional<Queue<ProxyArtifactEvent>> events,
        final String rname,
        final String rtype,
        final CooldownService cooldown,
        final CooldownInspector inspector,
        final Slice jsonApiUpstream,
        final Duration metadataTtl,
        final java.net.URI upstream) {
        this(clients, auth, origin, backend, cache, events, rname, rtype,
            cooldown, inspector, jsonApiUpstream, metadataTtl, upstream,
            ProxySlice.MAX_INDEX_SIZE);
    }

    /**
     * Canonical ctor.
     * @param clients HTTP clients
     * @param auth Authenticator
     * @param origin Origin slice
     * @param backend Backend storage
     * @param cache Cache
     * @param events Artifact events queue
     * @param rname Repository name
     * @param rtype Repository type
     * @param cooldown Cooldown service
     * @param inspector Cooldown inspector
     * @param jsonApiUpstream Direct upstream slice for /pypi/{pkg}/{ver}/json
     * @param metadataTtl TTL for index page cache
     * @param upstream Configured upstream URI the credentials belong to (nullable)
     * @param indexLimit Largest project page rewritten, in bytes (see
     *  {@link #MAX_INDEX_SIZE}); tests use a small one
     */
    ProxySlice(final ClientSlices clients, final Authenticator auth,
        final Slice origin, final Storage backend, final Cache cache,
        final Optional<Queue<ProxyArtifactEvent>> events,
        final String rname,
        final String rtype,
        final CooldownService cooldown,
        final CooldownInspector inspector,
        final Slice jsonApiUpstream,
        final Duration metadataTtl,
        final java.net.URI upstream,
        final int indexLimit) {
        this.indexLimit = indexLimit;
        this.mirrorTrust = com.auto1.pantera.http.client.auth.RealmTrust.forUpstream(upstream);
        this.origin = origin;
        this.clients = clients;
        this.auth = auth;
        this.cache = cache;
        this.events = events;
        this.rname = rname;
        this.rtype = rtype;
        this.cooldown = cooldown;
        this.inspector = inspector;
        this.mirrors = Caffeine.newBuilder()
            .maximumSize(10_000)
            .expireAfterWrite(Duration.ofHours(1))
            .build();
        this.asyncStorage = backend;
        this.indexCacheControl = new CacheTimeControl(backend, metadataTtl);
        this.listLifetime = metadataTtl;
        this.fileMetadataControl = new CacheTimeControl(backend, CacheTimeControl.FILE_METADATA_TTL);
        this.refreshing = new com.auto1.pantera.http.resilience.InFlightGuard(Duration.ofMinutes(10));
        this.lists = new ListRevalidation();
        this.pages = new SingleFlight<>(
            Duration.ofMinutes(5), 10_000,
            ContextualExecutor.contextualize(ForkJoinPool.commonPool())
        );
        // Cooldown handlers. The Simple handler consumes the proxy's
        // own post-processing flow (URL rewriting happens inside
        // serveNonArtifact before filtering) so /simple/ links point
        // at the proxy path, not upstream CDNs. The JSON handler goes
        // directly to the separate PyPI JSON API slice the inspector
        // already owns — it has no URL-rewriting dependency for the
        // filter to be useful.
        final Slice simpleUpstream = (simpleLine, simpleHeaders, simpleBody) ->
            this.serveNonArtifact(simpleLine, simpleHeaders, simpleBody,
                new Login(simpleHeaders).getValue());
        // Handlers use evaluateWithKnownDate with the per-link
        // data-upload-time / releases[ver][].upload_time_iso_8601
        // extracted by their parsers — no inspector is threaded in.
        // Same packument-inline shortcut npm and composer take. Stops
        // the silent fail-open we hit when no PublishDateSource is
        // registered for pypi in DbPublishDateRegistry.
        // WS5.5: share the cooldown-filtered metadata cache so the parse +
        // per-version cooldown fan-out + filter + rewrite of a /simple/ index
        // is paid once per (content, cutoff) instead of on every request. The
        // shared instance is the one every invalidation hook already targets
        // (upload, proxy refresh, JDBC block/unblock, cross-instance pub/sub,
        // policy wipe), so PyPI entries stay coherent without a second cache.
        // Null when cooldown metadata caching is not wired — the handler then
        // recomputes per request, exactly as before.
        this.simpleHandler = new PypiSimpleHandler(
            simpleUpstream, cooldown, rtype, rname,
            com.auto1.pantera.cooldown.metadata.FilteredMetadataCacheRegistry
                .instance().sharedCache().orElse(null)
        );
        // WS6.3: route the JSON-API resolution surface through the same
        // cache/storage this repository already uses for the Simple-API
        // index — TTL-cached, single-flighted, serve-stale-on-outage
        // (PypiJsonBaseLoader), instead of hitting pypi.org unconditionally
        // on every /pypi/<pkg>/json request. PypiJsonBaseLoader namespaces
        // its keys so they never collide with the index cache entries.
        // The loader first asks its cache what it holds, with no remote to
        // fall back to. The proxy's own cache (StreamThroughCache) answers
        // that question with a failure when it holds nothing, so the
        // documents are cached by a FromStorageCache over the same storage.
        this.jsonHandler = new PypiJsonHandler(
            jsonApiUpstream, new FromStorageCache(backend), this.asyncStorage,
            cooldown, rtype, rname
        );
        // Admin "refresh package": revalidate a project's cached simple
        // index through the same refresh path stale-while-revalidate uses.
        com.auto1.pantera.cooldown.metadata.ProxyMetadataRevalidators.instance()
            .register(rname, this::revalidate);
    }

    /**
     * Revalidate a project's cached simple index (PEP 503 HTML and PEP 691
     * JSON variants) against the upstream now, keeping the cached copy on
     * any upstream failure. Variants not cached are left alone — the next
     * client read fetches them fresh.
     *
     * @param project Project name, any spelling (normalised here)
     * @return Future of the joined per-variant outcome
     */
    CompletableFuture<String> revalidate(final String project) {
        final String normalized = new NormalizedProjectName.Simple(project).value();
        final RequestLine line = new RequestLine(
            com.auto1.pantera.http.rq.RqMethod.GET, String.format("/%s/", normalized)
        );
        final java.util.List<CompletableFuture<String>> variants = new java.util.ArrayList<>(2);
        for (final SimpleApiFormat format : SimpleApiFormat.values()) {
            final Key key = ProxySlice.keyFromPath(line, format);
            variants.add(
                this.asyncStorage.exists(key).thenCompose(exists -> {
                    if (!exists) {
                        return CompletableFuture.completedFuture("not_cached");
                    }
                    return this.refreshIndex(key, line, this.upstreamLine(line), format);
                })
            );
        }
        return CompletableFuture.allOf(variants.toArray(new CompletableFuture[0]))
            .thenApply(ignored -> variants.stream()
                .map(CompletableFuture::join)
                .distinct()
                .collect(java.util.stream.Collectors.joining(",")));
    }

    @Override
    public CompletableFuture<Response> response(
        final RequestLine line, final Headers rqheaders, final Content body
    ) {
        final Optional<ArtifactCoordinates> coords = this.extract(line);
        final String user = new Login(rqheaders).getValue();

        // Cooldown metadata handlers run ahead of the artifact /
        // non-artifact split so blocked versions never leak into pip's
        // resolver view. Matches the Go adapter dispatch pattern
        // established in commit 1eb53ceb.
        final String path = line.uri().getPath();
        if (ProxySlice.isRootIndex(path)) {
            return this.declineRootIndex(path, body);
        }
        if (this.jsonHandler != null && this.jsonHandler.matches(path)) {
            EcsLogger.debug("com.auto1.pantera.pypi")
                .message("Dispatching /pypi/<pkg>/json to cooldown JSON handler")
                .eventCategory("web")
                .eventAction("proxy_request")
                .field("url.path", path)
                .field("repository.name", this.rname)
                .field("log.source", "application")
                .log();
            return this.jsonHandler.handle(line, user, rqheaders);
        }
        if (coords.isEmpty() && this.simpleHandler.matches(path)) {
            final boolean clientWantsJson =
                SimpleApiFormat.fromHeaders(rqheaders) == SimpleApiFormat.JSON;
            EcsLogger.debug("com.auto1.pantera.pypi")
                .message("Dispatching /simple/<pkg>/ to cooldown Simple handler")
                .eventCategory("web")
                .eventAction("proxy_request")
                .field("url.path", path)
                .field("repository.name", this.rname)
                .field("simple.format", clientWantsJson ? "json" : "html")
                .field("log.source", "application")
                .log();
            return this.simpleHandler.handle(line, clientWantsJson, user, rqheaders)
                .thenApply(resp -> SimpleApiFormat.negotiated(resp, rqheaders));
        }

        // For artifacts: CRITICAL FIX - Check cache FIRST before any network calls
        // This ensures offline mode works - serve cached content even when upstream is down
        if (coords.isPresent()) {
            final ArtifactCoordinates info = coords.get();
            // Captured before any async hop below so the access-audit record
            // reflects THIS request's correlation context, not whatever (or
            // nothing) is bound to the worker thread that eventually runs
            // the storage/network continuations.
            final AuditContext ctx = this.captureAuditContext(rqheaders);
            return this.checkCacheFirst(line, rqheaders, info, user, ctx);
        }

        // A PEP 658 `.metadata` sidecar (/packages/{hash}/{file}.metadata) is
        // not a distribution archive, so `extract()` above never matches it,
        // yet it describes exactly one (name, version): gate it behind the
        // same cooldown decision as the distribution file it belongs to, or a
        // blocked version's core metadata (dependencies, requires-python)
        // stays retrievable while its bytes are correctly held back.
        final Optional<ArtifactCoordinates> metadataCoords = this.extractMetadataCoordinates(line);
        if (metadataCoords.isPresent()) {
            final AuditContext ctx = this.captureAuditContext(rqheaders);
            return this.checkMetadataCooldown(line, rqheaders, body, metadataCoords.get(), user, ctx);
        }

        return this.serveNegotiatedNonArtifact(line, rqheaders, body, user);
    }

    /**
     * Non-artifacts (index pages, metadata): serve directly from cache/upstream.
     * Their body is negotiated on Accept (HTML vs PEP 691 JSON).
     *
     * @param line Request line
     * @param rqheaders Request headers
     * @param body Request body
     * @param user Authenticated user
     * @return Negotiated response
     */
    private CompletableFuture<Response> serveNegotiatedNonArtifact(
        final RequestLine line, final Headers rqheaders, final Content body, final String user
    ) {
        return this.serveNonArtifact(line, rqheaders, body, user)
            .thenApply(resp -> SimpleApiFormat.negotiated(resp, rqheaders));
    }

    /**
     * Whether the path is the root project index. {@code /simple/} reaches
     * this slice as {@code /} once the {@code simple} alias is stripped.
     *
     * @param path Request path
     * @return True for the root project index
     */
    private static boolean isRootIndex(final String path) {
        return new KeyLastPart(new KeyFromPath(path)).get().isEmpty();
    }

    /**
     * Answer the root project index without contacting the upstream.
     *
     * <p>The upstream root index lists every project it hosts (pypi.org's is
     * tens of megabytes) with host-absolute links, and pip never requests it:
     * it always resolves {@code /simple/<project>/}. Fetching it would buffer
     * the whole body per request, so it is declined cheaply and consistently
     * with {@code 404} and {@code X-Pantera-Reason: not_implemented}, the
     * same shape as other endpoints this registry does not implement.</p>
     *
     * @param path Request path
     * @param body Request body, drained and never materialised
     * @return 404 response
     */
    private CompletableFuture<Response> declineRootIndex(
        final String path, final Content body
    ) {
        EcsLogger.debug("com.auto1.pantera.pypi")
            .message("Root project index is not proxied; answering 404 not_implemented")
            .eventCategory("web")
            .eventAction("proxy_request")
            .eventOutcome("failure")
            .field("url.path", path)
            .field("repository.name", this.rname)
            .field("log.source", "application")
            .log();
        return body.discard().thenApply(
            ignored -> ResponseBuilder.notFound()
                .header("X-Pantera-Reason", "not_implemented")
                .textBody(
                    "The root project index is not implemented by this registry;"
                        + " request /simple/<project>/ instead"
                )
                .build()
        );
    }

    /**
     * Gate a PEP 658 {@code .metadata} sidecar request behind the same
     * cooldown evaluation the distribution file it describes gets. A
     * blocked version 404s instead of the artifact path's cooldown-forbidden
     * response — PEP 658 already defines a missing {@code .metadata} as "not
     * available, fall back to the full distribution download", which then
     * correctly re-evaluates cooldown on the actual artifact bytes. Allowed
     * requests fall through unchanged to the non-artifact serving path. A
     * version cooldown cannot check (no verdict, or a failed evaluation)
     * 404s the same way, marked {@code X-Pantera-Cooldown: unavailable}: the
     * fallback download then serves a cached file and refuses a new one.
     * @checkstyle ParameterNumberCheck (5 lines)
     */
    private CompletableFuture<Response> checkMetadataCooldown(
        final RequestLine line, final Headers rqheaders, final Content body,
        final ArtifactCoordinates info, final String user, final AuditContext ctx
    ) {
        final CooldownRequest request = new CooldownRequest(
            this.rtype, this.rname, info.artifact(), info.version(), user, Instant.now()
        );
        return this.cooldown.evaluate(request, this.inspector).exceptionally(err -> {
            EcsLogger.warn("com.auto1.pantera.pypi")
                .message("Cooldown evaluation failed; PEP 658 .metadata is hidden")
                .eventCategory("database")
                .eventAction("cooldown_evaluate")
                .eventOutcome("failure")
                .field("repository.name", this.rname)
                .field("package.name", info.artifact())
                .field("package.version", info.version())
                .error(err)
                .field("log.source", "application")
                .log();
            return CooldownResult.unchecked();
        }).thenCompose(evaluation -> {
            if (CooldownVerdicts.refusesDownload(evaluation, false)) {
                CooldownVerdicts.refused(request, rqheaders);
                return CompletableFuture.completedFuture(
                    ResponseBuilder.notFound()
                        .header(CooldownResponseFactory.HEADER, CooldownVerdicts.UNAVAILABLE)
                        .build()
                );
            }
            if (evaluation.blocked()) {
                EcsLogger.warn("com.auto1.pantera.pypi")
                    .message("PEP 658 .metadata BLOCKED by cooldown")
                    .eventCategory("web")
                    .eventAction("cooldown_evaluation")
                    .eventOutcome("failure")
                    .field("package.name", info.artifact())
                    .field("package.version", info.version())
                    .field("url.path", line.uri().getPath())
                    .field("log.source", "application")
                    .log();
                AuditLogger.access(
                    ctx, this.rtype, this.rname, info.artifact(), info.version(), 0L,
                    user, AuditLogger.OUTCOME_FAILURE, AuditLogger.REASON_COOLDOWN_ACTIVE
                );
                return CompletableFuture.completedFuture(ResponseBuilder.notFound().build());
            }
            return this.serveNegotiatedNonArtifact(line, rqheaders, body, user);
        });
    }

    /**
     * PEP 658 {@code .metadata} sidecar coordinates — the same
     * {@code (name, version)} as the distribution file it describes, since
     * the sidecar path is always exactly {@code <distribution-path>.metadata}
     * (see the mirror registration in {@link #storeMirror} / {@link
     * #metadataUri}). Derived by stripping the {@code .metadata} suffix and
     * running the result through the same filename parser {@link
     * #extract(RequestLine)} uses for the artifact itself, so the two paths
     * can never disagree on which version gates which cooldown check.
     *
     * @param line Request line
     * @return Coordinates, or empty when the path is not a {@code .metadata}
     *         request or the underlying filename does not parse
     */
    private Optional<ArtifactCoordinates> extractMetadataCoordinates(final RequestLine line) {
        final String path = line.uri().getPath();
        if (path == null || !path.endsWith(".metadata")) {
            return Optional.empty();
        }
        final String withoutSuffix = path.substring(0, path.length() - ".metadata".length());
        // Only the metadata of a distribution file, as extract() admits.
        if (!withoutSuffix.matches(ProxySlice.FORMATS)) {
            return Optional.empty();
        }
        final int slash = withoutSuffix.lastIndexOf('/');
        final String filename = slash >= 0 ? withoutSuffix.substring(slash + 1) : withoutSuffix;
        return this.coordinatesFromFilename(filename);
    }

    /**
     * Check cache first before evaluating cooldown. This ensures offline mode works -
     * cached content is served even when upstream/network is unavailable.
     *
     * @param line Request line
     * @param rqheaders Request headers
     * @param info Artifact coordinates
     * @param user User name
     * @return Response future
     */
    private CompletableFuture<Response> checkCacheFirst(
        final RequestLine line,
        final Headers rqheaders,
        final ArtifactCoordinates info,
        final String user,
        final AuditContext ctx
    ) {
        final Key key = ProxySlice.keyFromPath(line);

        // Check storage cache FIRST before any network calls
        // Use FromStorageCache directly to avoid FromRemoteCache issues with Remote.EMPTY
        return new FromStorageCache(this.asyncStorage).load(key, Remote.EMPTY, CacheControl.Standard.ALWAYS)
            .thenCompose(cached -> {
                if (cached.isPresent()) {
                    // Cache HIT - serve immediately without any network calls.
                    // The artifact was already published to the DB the first
                    // time it was cached — this is a read, not a publish. No
                    // ProxyArtifactEvent here; audit as access instead.
                    EcsLogger.debug("com.auto1.pantera.pypi")
                        .message("Cache hit, serving cached artifact (offline-safe)")
                        .eventCategory("web")
                        .eventAction("cache_hit")
                        .eventOutcome("success")
                        .field("package.name", info.artifact())
                        .field("package.version", info.version())
                        .field("log.source", "application")
                        .log();
                    AuditLogger.access(
                        ctx, this.rtype, this.rname, info.artifact(), info.version(),
                        cached.get().size().orElse(0L), user,
                        AuditLogger.OUTCOME_SUCCESS, null
                    );
                    // Serve cached content
                    return this.serveArtifactContent(line, cached.get(), Headers.EMPTY);
                }
                // Cache MISS - now we need network, evaluate cooldown first
                return this.evaluateCooldownAndFetch(line, rqheaders, info, user, ctx);
            }).toCompletableFuture();
    }

    /**
     * Evaluate cooldown (if applicable) then fetch from upstream.
     * Only called when cache miss - requires network access.
     *
     * <p>The version is judged by the release date the project page gives
     * it, before anything is fetched: a client can ask for a file before the
     * page (a lock file holds the file links), and a file fetched without a
     * date would be stored and then served from the cache for good, also
     * after the page hides the version. A version the page does not list is
     * not found; while the page cannot be obtained the file is refused as
     * one cooldown cannot check.</p>
     *
     * @param line Request line
     * @param rqheaders Request headers
     * @param info Artifact coordinates
     * @param user User name
     * @return Response future
     */
    private CompletableFuture<Response> evaluateCooldownAndFetch(
        final RequestLine line,
        final Headers rqheaders,
        final ArtifactCoordinates info,
        final String user,
        final AuditContext ctx
    ) {
        final CooldownRequest request = new CooldownRequest(
            this.rtype,
            this.rname,
            info.artifact(),
            info.version(),
            user,
            Instant.now()
        );
        EcsLogger.debug("com.auto1.pantera.pypi")
            .message("Evaluating cooldown for artifact")
            .eventCategory("web")
            .eventAction("cooldown_evaluation")
            .field("package.name", info.artifact())
            .field("package.version", info.version())
            .field("user.name", user)
            .field("repository.type", this.rtype)
            .field("repository.name", this.rname)
            .field("log.source", "application")
            .log();
        return this.release(request, line, rqheaders, user).thenCompose(release -> {
            // The page may come from a request shared with other files of the
            // project, completed on a thread that holds another request's
            // context: the logs that follow belong to this request
            RequestContextHeaders.bindToMdc(rqheaders);
            if (release.listing() == ProjectPage.Listing.ABSENT) {
                return CompletableFuture.completedFuture(
                    this.notListed(line, rqheaders, info, user, ctx)
                );
            }
            return this.verdict(request, release, rqheaders).thenCompose(
                evaluation -> {
                    RequestContextHeaders.bindToMdc(rqheaders);
                    return this.afterVerdict(
                        evaluation, request, line, rqheaders, info, user, ctx
                    );
                }
            );
        });
    }

    /**
     * Answer a file that is not cached once cooldown judged its version.
     *
     * @param evaluation Verdict
     * @param request Cooldown request of the version
     * @param line Request line
     * @param rqheaders Request headers
     * @param info Artifact coordinates
     * @param user User name
     * @param ctx Audit context of the request
     * @return Response future
     */
    private CompletableFuture<Response> afterVerdict(
        final CooldownResult evaluation,
        final CooldownRequest request,
        final RequestLine line,
        final Headers rqheaders,
        final ArtifactCoordinates info,
        final String user,
        final AuditContext ctx
    ) {
        if (evaluation.blocked()) {
            EcsLogger.warn("com.auto1.pantera.pypi")
                .field("repository.name", this.rname)
                .message("Artifact BLOCKED by cooldown")
                .eventCategory("web")
                .eventAction("cooldown_evaluation")
                .eventOutcome("failure")
                .field("package.name", info.artifact())
                .field("package.version", info.version())
                .field("log.source", "application")
                .log();
            AuditLogger.access(
                ctx, this.rtype, this.rname, info.artifact(), info.version(), 0L,
                user, AuditLogger.OUTCOME_FAILURE, AuditLogger.REASON_COOLDOWN_ACTIVE
            );
            return CompletableFuture.completedFuture(
                CooldownResponseRegistry.instance()
                    .getOrThrow(this.rtype)
                    .forbidden(evaluation.block().orElseThrow())
            );
        }
        if (CooldownVerdicts.refusesDownload(evaluation, false)) {
            return CompletableFuture.completedFuture(
                CooldownVerdicts.unavailable(request, rqheaders)
            );
        }
        EcsLogger.debug("com.auto1.pantera.pypi")
            .message("Artifact ALLOWED by cooldown - serving content")
            .eventCategory("web")
            .eventAction("cooldown_evaluation")
            .eventOutcome("success")
            .field("package.name", info.artifact())
            .field("package.version", info.version())
            .field("log.source", "application")
            .log();
        // Cooldown passed - now serve the artifact (no further cooldown checks)
        return this.serveArtifact(line, rqheaders, user, ctx);
    }

    /**
     * Cooldown verdict on a file that is not cached: by the release date of
     * its version when the project page gives one, as before (without a
     * date) when the page lists it without one, and no verdict while the
     * page cannot be obtained or the evaluation fails.
     *
     * @param request Cooldown request of the version
     * @param release What the project page says about the version
     * @param rqheaders Request headers
     * @return Verdict
     */
    private CompletableFuture<CooldownResult> verdict(
        final CooldownRequest request, final ProjectPage.Release release,
        final Headers rqheaders
    ) {
        final CompletableFuture<CooldownResult> verdict;
        if (release.listing() == ProjectPage.Listing.UNAVAILABLE) {
            verdict = CompletableFuture.completedFuture(CooldownResult.unchecked());
        } else if (release.date().isPresent()) {
            verdict = this.cooldown.evaluateWithKnownDate(request, release.date());
        } else {
            verdict = this.cooldown.evaluate(request, this.inspector);
        }
        return verdict.exceptionally(err -> {
            RequestContextHeaders.bindToMdc(rqheaders);
            EcsLogger.warn("com.auto1.pantera.pypi")
                .message("Cooldown evaluation failed: the version is treated as one cooldown"
                    + " cannot check")
                .eventCategory("web")
                .eventAction("cooldown_evaluation")
                .eventOutcome("failure")
                .field("repository.name", this.rname)
                .field("package.name", request.artifact())
                .field("package.version", request.version())
                .error(err)
                .field("log.source", "application")
                .log();
            return CooldownResult.unchecked();
        });
    }

    /**
     * What the project page says about the version of a file that is not
     * cached. The stored page is read first; when it is not stored or does
     * not list the version, it is fetched or refreshed from the upstream
     * through the proxy's own page path, which stores it for the requests
     * that follow (a Troubleshoot replay stores nothing). Nothing is read
     * where cooldown does not apply, nor for a file whose version the page
     * filter cannot read from its name: such a version is judged without a
     * date, as before.
     *
     * @param request Cooldown request of the version
     * @param line Request line of the file
     * @param rqheaders Request headers
     * @param user User name
     * @return What the page says about the version
     */
    private CompletableFuture<ProjectPage.Release> release(
        final CooldownRequest request, final RequestLine line,
        final Headers rqheaders, final String user
    ) {
        if (!this.cooldown.applies(request)) {
            return CompletableFuture.completedFuture(ProjectPage.Release.UNDATED);
        }
        final String path = line.uri().getPath();
        final Optional<String> version = ProjectPage.version(
            path.substring(path.lastIndexOf('/') + 1)
        );
        if (version.isEmpty()) {
            EcsLogger.debug("com.auto1.pantera.pypi")
                .message("The page filter cannot read the version of this file name:"
                    + " judged without a release date")
                .eventCategory("web")
                .eventAction("cooldown_evaluation")
                .field("repository.name", this.rname)
                .field("url.path", path)
                .field("log.source", "application")
                .log();
            return CompletableFuture.completedFuture(ProjectPage.Release.UNDATED);
        }
        final String project = request.artifact();
        return this.storedPage(project).thenCompose(stored -> {
            final CompletableFuture<ProjectPage> page;
            if (stored.isPresent()
                && stored.get().release(version.get()).listing() == ProjectPage.Listing.LISTED) {
                page = CompletableFuture.completedFuture(stored.get());
            } else {
                page = this.upstreamPage(project, stored.isPresent(), rqheaders, user);
            }
            return page;
        }).thenApply(page -> page.release(version.get())).exceptionally(err -> {
            RequestContextHeaders.bindToMdc(rqheaders);
            EcsLogger.warn("com.auto1.pantera.pypi")
                .message("Project page could not be obtained to date a file that is not"
                    + " cached: cooldown cannot check the version")
                .eventCategory("web")
                .eventAction("cooldown_evaluation")
                .eventOutcome("failure")
                .field("repository.name", this.rname)
                .field("package.name", project)
                .field("package.version", version.get())
                .error(err)
                .field("log.source", "application")
                .log();
            return ProjectPage.Release.UNKNOWN;
        });
    }

    /**
     * The project page in storage.
     *
     * @param project Normalised project name
     * @return The page, empty when it is not stored
     */
    private CompletableFuture<Optional<ProjectPage>> storedPage(final String project) {
        final Key key = ProxySlice.pageKey(project);
        return this.asyncStorage.exists(key).thenCompose(exists -> {
            final CompletableFuture<Optional<ProjectPage>> page;
            if (exists) {
                page = this.asyncStorage.value(key)
                    .thenCompose(Content::asBytesFuture)
                    .thenApply(bytes -> Optional.of(ProjectPage.read(bytes)));
            } else {
                page = CompletableFuture.completedFuture(Optional.empty());
            }
            return page;
        }).exceptionallyCompose(err -> {
            final CompletableFuture<Optional<ProjectPage>> page;
            if (ProxySlice.isVanishedCacheEntry(err)) {
                page = CompletableFuture.completedFuture(Optional.empty());
            } else {
                page = CompletableFuture.failedFuture(err);
            }
            return page;
        });
    }

    /**
     * The project page from the upstream, fetched when none is stored and
     * refreshed when the stored one does not list the version. Concurrent
     * callers for one project share one request; a Troubleshoot replay asks
     * on its own and stores nothing.
     *
     * @param project Normalised project name
     * @param stored Whether a page is stored
     * @param rqheaders Request headers
     * @param user User name
     * @return The page
     */
    private CompletableFuture<ProjectPage> upstreamPage(
        final String project, final boolean stored, final Headers rqheaders, final String user
    ) {
        final CompletableFuture<ProjectPage> page;
        if (RequestTrace.instance().traced(rqheaders) && stored) {
            page = this.replayedPage(project);
        } else if (RequestTrace.instance().traced(rqheaders)) {
            page = this.fetchedPage(project, rqheaders, user);
        } else if (stored) {
            page = this.pages.load(project, () -> this.refreshedPage(project));
        } else {
            page = this.pages.load(project, () -> this.fetchedPage(project, rqheaders, user));
        }
        return page;
    }

    /**
     * Fetch the project page as a client's first request for it does: the
     * upstream's PEP 691 page, stored with its links rewritten (not for a
     * Troubleshoot replay).
     *
     * @param project Normalised project name
     * @param rqheaders Request headers
     * @param user User name
     * @return The page; {@link ProjectPage#NONE} when the upstream has no
     *  page of the project or a page without files
     */
    private CompletableFuture<ProjectPage> fetchedPage(
        final String project, final Headers rqheaders, final String user
    ) {
        final RequestLine page = ProxySlice.pageLine(project);
        return this.fetchNonArtifact(
            page, rqheaders, Content.EMPTY, user, ProxySlice.pageKey(project),
            this.upstreamLine(page), new AtomicReference<>(Headers.EMPTY),
            new AtomicBoolean(false), SimpleApiFormat.JSON
        ).thenCompose(resp -> resp.body().asBytesFuture().thenApply(bytes -> {
            final ProjectPage res;
            if (resp.status().success()) {
                res = ProjectPage.read(bytes);
            } else if (resp.status().code() == 404
                && resp.headers().values(NegativeCache.SKIP_HEADER).isEmpty()) {
                res = ProjectPage.NONE;
            } else {
                res = ProjectPage.UNAVAILABLE;
            }
            return res;
        }));
    }

    /**
     * The upstream's project page for a Troubleshoot replay where a page is
     * stored: asked for as the refresh of a client's request asks for it,
     * and judged the same way, but nothing is stored and the stored page is
     * never served instead (a client's refresh does not fall back to it
     * either).
     *
     * @param project Normalised project name
     * @return The page; {@link ProjectPage#NONE} when the upstream has no
     *  page of the project or one with files
     */
    private CompletableFuture<ProjectPage> replayedPage(final String project) {
        final RequestLine page = ProxySlice.pageLine(project);
        return this.fetchFromUpstreamWithHeaders(
            page, this.upstreamLine(page),
            Headers.from(new Header("Accept", SimpleApiFormat.JSON.contentType()))
        ).thenCompose(response -> {
            final CompletableFuture<ProjectPage> res;
            if (response.status().success()) {
                res = this.preRewriteContent(response.body(), response.headers(), page, true)
                    .thenCompose(
                        rewritten -> rewritten
                            .map(content -> content.asBytesFuture().thenApply(ProjectPage::read))
                            .orElseGet(() -> CompletableFuture.completedFuture(ProjectPage.NONE))
                    );
            } else {
                final int code = response.status().code();
                res = response.body().asBytesFuture().thenApply(
                    ignored -> ProxySlice.missingPage(RequestReasons.upstream(code))
                );
            }
            return res;
        });
    }

    /**
     * What a page refresh that did not store a page says about the project:
     * no page when the upstream has none (or one without files), unknown
     * when it failed.
     *
     * @param outcome Outcome of the refresh
     * @return Page
     */
    private static ProjectPage missingPage(final String outcome) {
        final ProjectPage res;
        if (ProxySlice.UNCHANGED.equals(outcome)
            || RequestReasons.upstream(404).equals(outcome)
            || RequestReasons.upstream(410).equals(outcome)) {
            res = ProjectPage.NONE;
        } else {
            res = ProjectPage.UNAVAILABLE;
        }
        return res;
    }

    /**
     * Refresh the stored project page through the proxy's refresh path (a
     * conditional request) and read the page that is then stored.
     *
     * @param project Normalised project name
     * @return The page; {@link ProjectPage#NONE} when the upstream no longer
     *  has a page of the project or one with files
     */
    private CompletableFuture<ProjectPage> refreshedPage(final String project) {
        final RequestLine page = ProxySlice.pageLine(project);
        return this.refreshIndex(
            ProxySlice.pageKey(project), page, this.upstreamLine(page), SimpleApiFormat.JSON
        ).thenCompose(outcome -> {
            final CompletableFuture<ProjectPage> res;
            if (ProxySlice.REFRESHED.equals(outcome) || ProxySlice.NOT_MODIFIED.equals(outcome)) {
                res = this.storedPage(project).thenApply(
                    stored -> stored.orElse(ProjectPage.UNAVAILABLE)
                );
            } else {
                res = CompletableFuture.completedFuture(ProxySlice.missingPage(outcome));
            }
            return res;
        });
    }

    /**
     * Answer for a file whose version the project page does not list: not
     * found, nothing fetched. The upstream says the version does not exist,
     * so the reason is the upstream's own "not found"; the answer carries the
     * negative-cache skip marker, so neither this proxy nor a group remembers
     * it.
     *
     * @param line Request line
     * @param rqheaders Request headers
     * @param info Artifact coordinates
     * @param user User name
     * @param ctx Audit context of the request
     * @return 404
     */
    private Response notListed(
        final RequestLine line, final Headers rqheaders, final ArtifactCoordinates info,
        final String user, final AuditContext ctx
    ) {
        EcsLogger.info("com.auto1.pantera.pypi")
            .message("The project page does not list the version of the file: not found,"
                + " the file is not fetched")
            .eventCategory("web")
            .eventAction("cooldown_evaluation")
            .eventOutcome("failure")
            .field("repository.name", this.rname)
            .field("package.name", info.artifact())
            .field("package.version", info.version())
            .field("url.path", line.uri().getPath())
            .field("log.source", "application")
            .log();
        this.auditArtifactAccess(
            ctx, line, user, 0L, AuditLogger.OUTCOME_FAILURE, AuditLogger.REASON_NOT_FOUND
        );
        final String reason = RequestReasons.upstream(404);
        RequestReasons.instance().note(rqheaders, reason);
        return new AnswerReason(
            ResponseBuilder.notFound()
                // Not remembered as a missing file: the page can lag behind
                // the upstream (a version published minutes ago), and the
                // file exists once the page lists the version
                .header(NegativeCache.SKIP_HEADER, "true")
                .textBody(
                    String.format(
                        "%s %s is not listed on the project page of the upstream",
                        info.artifact(), info.version()
                    )
                )
                .build()
        ).stamped(reason);
    }

    /**
     * Client-shaped request line of a project page.
     *
     * @param project Normalised project name
     * @return Request line
     */
    private static RequestLine pageLine(final String project) {
        return new RequestLine(RqMethod.GET, String.format("/%s/", project));
    }

    /**
     * Storage key of the PEP 691 project page, the one the page filter
     * stores.
     *
     * @param project Normalised project name
     * @return Key
     */
    private static Key pageKey(final String project) {
        return ProxySlice.keyFromPath(ProxySlice.pageLine(project), SimpleApiFormat.JSON);
    }

    private CompletableFuture<Response> serveNonArtifact(
        final RequestLine line, final Headers rqheaders, final Content body, final String user
    ) {
        final AtomicReference<Headers> remote = new AtomicReference<>(Headers.EMPTY);
        final AtomicBoolean remoteSuccess = new AtomicBoolean(false);
        final SimpleApiFormat format = SimpleApiFormat.fromHeaders(rqheaders);
        final Key key = ProxySlice.keyFromPath(line, format);
        final RequestLine upstream = this.upstreamLine(line);
        final boolean replay = RequestTrace.instance().traced(rqheaders);
        // Stale-while-revalidate: check if we have stale cached content
        return this.asyncStorage.exists(key).thenCompose(exists -> {
            if (exists) {
                return this.fresh(line, key).thenCompose(fresh -> {
                    if (!fresh) {
                        // Stale content - serve it, then refresh in the
                        // background. The page is read before the refresh
                        // starts: a refresh that is quick to store the new
                        // page must not replace the one this answer serves.
                        // A Troubleshoot replay gets the stale page as a client
                        // does, without the refresh: it replaces the stored page.
                        return this.asyncStorage.value(key).thenCompose(cached -> {
                            if (!replay) {
                                this.backgroundRefreshIndex(key, line, upstream, format);
                            }
                            return this.afterHit(line, rqheaders, key, cached, Headers.EMPTY, false);
                        });
                    }
                    // Fresh cache hit - serve from storage
                    return this.asyncStorage.value(key).thenCompose(cached ->
                        this.afterHit(line, rqheaders, key, cached, Headers.EMPTY, false)
                    );
                });
            }
            // Cache miss - fetch from upstream with write-time rewriting
            return this.fetchNonArtifact(
                line, rqheaders, body, user, key, upstream, remote, remoteSuccess, format
            );
        }).handle((resp, err) -> {
            if (err != null && ProxySlice.isVanishedCacheEntry(err)) {
                // Cache entry evicted between exists() and the cached read
                // (TOCTOU with DiskCache eviction / rollback). Refetch from
                // upstream instead of returning a spurious 404 for an index
                // that still exists upstream.
                return this.fetchNonArtifact(
                    line, rqheaders, body, user, key, upstream,
                    remote, remoteSuccess, format
                );
            }
            if (err != null) {
                EcsLogger.warn("com.auto1.pantera.pypi")
                    .field("repository.name", this.rname)
                    .message("Non-artifact request failed")
                    .eventCategory("web")
                    .eventAction("proxy_request")
                    .eventOutcome("failure")
                    .field("url.path", line.uri().getPath())
                    .error(err)
                    .field("log.source", "application")
                    .log();
                // A failed cache read or refresh is a failure, never "not
                // found": a 404 here would be negative-cached above.
                return CompletableFuture.completedFuture(
                    this.miss(line, rqheaders).failed(err, "PyPI index serve failed")
                );
            }
            return CompletableFuture.completedFuture(resp);
        }).thenCompose(Function.identity());
    }

    /**
     * Whether a storage-read failure is the "entry vanished under us" TOCTOU
     * family that should trigger an upstream refetch rather than a spurious
     * 404. Walks the full cause chain because {@code FileStorage.value/metadata}
     * wrap the underlying {@link NoSuchFileException} inside a
     * {@link ValueNotFoundException} (itself typically under a
     * {@code CompletionException}).
     *
     * @param err Error from the cached-index read path.
     * @return {@code true} if any cause is a NoSuchFile / ValueNotFound.
     */
    private static boolean isVanishedCacheEntry(final Throwable err) {
        Throwable cause = err;
        while (cause != null) {
            if (cause instanceof NoSuchFileException
                || cause instanceof ValueNotFoundException) {
                return true;
            }
            cause = cause.getCause();
        }
        return false;
    }

    /**
     * Fetch non-artifact content from upstream with write-time URL rewriting.
     * URLs are rewritten once at write time and cached pre-rewritten.
     */
    private CompletableFuture<Response> fetchNonArtifact(
        final RequestLine line, final Headers rqheaders, final Content body,
        final String user, final Key key, final RequestLine upstream,
        final AtomicReference<Headers> remote, final AtomicBoolean remoteSuccess,
        final SimpleApiFormat format
    ) {
        final UpstreamMiss miss = this.miss(line, rqheaders);
        final AtomicReference<Response> missed = new AtomicReference<>();
        // A Troubleshoot replay is answered with what the upstream sent and
        // leaves nothing behind: no stored page, no validator of one, no
        // artifact event, no mirror learned from its links.
        final boolean replay = RequestTrace.instance().traced(rqheaders);
        return this.load(
            replay,
            key,
            new Remote.WithErrorHandling(
                () -> {
                    final CompletableFuture<Response> fetch = ProxySlice.recorded(
                        () -> this.fetchFromUpstream(line, upstream, format), miss, missed
                    );
                    return fetch.thenCompose(
                        (Response response) -> {
                            remote.set(response.headers());
                            if (response.status().success()) {
                                remoteSuccess.set(true);
                                if (!replay) {
                                    this.storeLastModified(key, response.headers());
                                }
                                if (!replay && ProxySlice.this.extract(line).isPresent()) {
                                    ProxySlice.this.extract(line).ifPresent(info -> {
                                        final Optional<Instant> releaseDate =
                                            ProxySlice.this.releaseInstant(
                                                response.headers()
                                            );
                                        // Bounded ProxyArtifactEvent queue — offer() + drop counter.
                                        ProxySlice.this.events.ifPresent(queue -> {
                                            if (!queue.offer(new ProxyArtifactEvent(
                                                key, ProxySlice.this.rname, user,
                                                releaseDate.map(Instant::toEpochMilli)
                                            ))) {
                                                com.auto1.pantera.metrics.EventsQueueMetrics
                                                    .recordDropped(ProxySlice.this.rname);
                                            }
                                        });
                                    });
                                }
                                final String path = line.uri().getPath();
                                if (path != null && path.endsWith(".metadata")) {
                                    final CompletionStage<Optional<? extends Content>>
                                        res = CompletableFuture.completedFuture(
                                            Optional.of(response.body())
                                        );
                                    return res;
                                }
                                return ProxySlice.this.preRewriteContent(
                                    response.body(), response.headers(), line, replay
                                ).<Optional<? extends Content>>thenApply(opt -> {
                                    if (opt.isEmpty()) {
                                        // The upstream answered a project
                                        // page without files: not found. The
                                        // stream-through cache reads a remote
                                        // without content as a failed one, so
                                        // the answer is kept here; else the
                                        // client got 502 and a group counted
                                        // a failure of this member.
                                        missed.set(ProxySlice.withoutFiles(rqheaders));
                                    }
                                    return opt;
                                });
                            }
                            missed.set(
                                miss.answered(response.status().code(), response.headers())
                            );
                            return response.body().asBytesFuture().thenApply(
                                ignored -> Optional.<Content>empty()
                            );
                        }
                    );
                }
            ),
            this.indexCacheControl
        ).handle(
            (content, throwable) -> {
                if (throwable != null || content.isEmpty()) {
                    final Response answer = ProxySlice.missAnswer(
                        miss, missed.get(), throwable
                    );
                    return body.asBytesFuture().thenApply(ignored -> answer);
                }
                // Content is pre-rewritten at write time — serve directly
                if (remoteSuccess.get()) {
                    return this.servePreRewritten(line, content.get(), remote.get());
                }
                // Cache hit — may need rewriting for pre-optimization cached content
                return this.afterHit(
                    line, rqheaders, key, content.get(), remote.get(), false
                );
            }
        ).thenCompose(Function.identity()).toCompletableFuture();
    }

    /**
     * Load content for a request. For a client it is loaded through the
     * cache, which keeps a copy of what the upstream sent. A Troubleshoot
     * replay must leave the repository as it found it, and a file the
     * caller stores is stored by the caller: what the upstream sent is
     * handed on without a copy. When the upstream sent nothing the cache is
     * asked as it is for a client whose upstream sent nothing, so that the
     * request ends with the answer a client gets.
     *
     * @param uncopied Whether what the upstream sends is handed on without
     *  a copy: a Troubleshoot replay, or a file the caller stores
     * @param key Storage key
     * @param remote Upstream fetch
     * @param control Cache control
     * @return Content, empty when there is none
     */
    private CompletionStage<Optional<? extends Content>> load(
        final boolean uncopied, final Key key, final Remote remote, final CacheControl control
    ) {
        final CompletionStage<Optional<? extends Content>> res;
        if (uncopied) {
            res = remote.get().thenCompose(
                content -> {
                    final CompletionStage<Optional<? extends Content>> found;
                    if (content.isPresent()) {
                        found = CompletableFuture.completedFuture(content);
                    } else {
                        found = this.cache.load(key, Remote.EMPTY, control);
                    }
                    return found;
                }
            );
        } else {
            res = this.cache.load(key, remote, control);
        }
        return res;
    }

    /**
     * Fetch response from upstream (mirror, files.pythonhosted.org, or origin).
     * For index pages, forwards the Accept header to support PEP 691 JSON negotiation.
     */
    private CompletableFuture<Response> fetchFromUpstream(
        final RequestLine line, final RequestLine upstream, final SimpleApiFormat format
    ) {
        final URI mirror = this.mirrors.getIfPresent(line.uri().getPath());
        if (mirror != null) {
            EcsLogger.debug("com.auto1.pantera.pypi")
                .message("Serving via cached mirror")
                .eventCategory("web")
                .eventAction("proxy_request")
                .field("url.path", line.uri().getPath())
                .field("destination.address", mirror.toString())
                .field("log.source", "application")
                .log();
            return this.fetchFromMirror(line, mirror);
        }
        if (this.isPackageFilePath(line)) {
            final URI filesUri = URI.create(
                "https://files.pythonhosted.org" + line.uri().getPath()
            );
            EcsLogger.debug("com.auto1.pantera.pypi")
                .message("Package file request -> files.pythonhosted.org")
                .eventCategory("web")
                .eventAction("proxy_request")
                .field("url.path", line.uri().getPath())
                .field("log.source", "application")
                .log();
            return this.fetchFromMirror(line, filesUri);
        }
        final Headers upstreamHeaders = format == SimpleApiFormat.JSON
            ? Headers.from(new Header("Accept", SimpleApiFormat.JSON.contentType()))
            : Headers.EMPTY;
        EcsLogger.debug("com.auto1.pantera.pypi")
            .message("Forwarding to primary upstream")
            .eventCategory("web")
            .eventAction("proxy_request")
            .field("url.path", line.uri().getPath())
            .field("log.source", "application")
            .log();
        return this.origin.response(upstream, upstreamHeaders, Content.EMPTY);
    }

    /**
     * Fetch response from upstream without format negotiation (used for artifact fetches).
     */
    private CompletableFuture<Response> fetchFromUpstream(
        final RequestLine line, final RequestLine upstream
    ) {
        return this.fetchFromUpstream(line, upstream, SimpleApiFormat.HTML);
    }

    /**
     * Pre-rewrite index content at write time.
     * Rewrites URLs once before caching so reads serve pre-rewritten content.
     * For a Troubleshoot replay the links are rewritten and not remembered.
     */
    private CompletableFuture<Optional<Content>> preRewriteContent(
        final Content body, final Headers headers, final RequestLine line, final boolean replay
    ) {
        return body.asBytesFuture().thenApply(bytes -> {
            try {
                if (bytes.length == 0) {
                    if (this.packageIndexWithoutLinks(line, "")) {
                        return Optional.<Content>empty();
                    }
                    return Optional.<Content>of(new Content.From(bytes));
                }
                if (bytes.length > this.indexLimit) {
                    // Kept and served as the upstream sent it: its file links
                    // point at the upstream, not at this proxy. Logged once
                    // per store; a cache hit serves it the same way.
                    EcsLogger.warn("com.auto1.pantera.pypi")
                        .field("repository.name", this.rname)
                        .message(
                            "PyPI index too large to rewrite (" + bytes.length + " bytes, max: "
                                + this.indexLimit + " bytes): stored with the upstream's links"
                        )
                        .eventCategory("web")
                        .eventAction("index_rewrite")
                        .eventOutcome("failure")
                        .field("url.path", line.uri().getPath())
                        .field("log.source", "application")
                        .log();
                    return Optional.<Content>of(new Content.From(bytes));
                }
                final String original = new String(bytes, StandardCharsets.UTF_8);
                final Header ctype = ProxySlice.contentType(headers, line);
                final String rewritten = this.rewriteIndexBody(original, ctype, line, replay);
                // Check for package index pages with no download links
                if (this.packageIndexWithoutLinks(line, rewritten)) {
                    return Optional.<Content>empty();
                }
                if (rewritten.equals(original)) {
                    return Optional.<Content>of(new Content.From(bytes));
                }
                return Optional.<Content>of(
                    new Content.From(rewritten.getBytes(StandardCharsets.UTF_8))
                );
            } catch (final Exception ex) {
                EcsLogger.warn("com.auto1.pantera.pypi")
                    .field("repository.name", this.rname)
                    .message("Write-time rewriting failed, caching original")
                    .eventCategory("database")
                    .eventAction("pre_rewrite")
                    .eventOutcome("failure")
                    .error(ex)
                    .field("log.source", "application")
                    .log();
                return Optional.<Content>of(new Content.From(bytes));
            }
        });
    }

    /**
     * Serve pre-rewritten content directly (no rewrite needed on read).
     */
    private CompletableFuture<Response> servePreRewritten(
        final RequestLine line, final Content content, final Headers remote
    ) {
        final Header ctype = ProxySlice.contentType(remote, line);
        return CompletableFuture.completedFuture(
            ResponseBuilder.ok()
                .headers(Headers.from(ctype))
                .body(content)
                .build()
        );
    }

    /**
     * Remember the upstream's validators of a page that is stored, for
     * conditional refreshes.
     */
    private void storeLastModified(final Key key, final Headers headers) {
        if (headers != null) {
            this.lists.stored(key.string(), headers);
        }
    }

    /**
     * Whether a stored page is fresh: stored within its lifetime, or
     * confirmed unchanged by the upstream ({@code 304}) within it. The PEP
     * 658 metadata of a file keeps its own, longer lifetime.
     *
     * @param line Client-shaped request line of the page
     * @param key Storage key of the page
     * @return Future of true when fresh
     */
    private CompletionStage<Boolean> fresh(final RequestLine line, final Key key) {
        final String path = line.uri().getPath();
        final CacheControl control;
        final Duration lifetime;
        if (path != null && path.endsWith(".metadata")) {
            control = this.fileMetadataControl;
            lifetime = CacheTimeControl.FILE_METADATA_TTL;
        } else {
            control = this.indexCacheControl;
            lifetime = this.listLifetime;
        }
        return control.validate(key, Remote.EMPTY).thenApply(
            stored -> stored || this.lists.confirmedWithin(key.string(), lifetime)
        );
    }

    /**
     * Background refresh of index page (stale-while-revalidate pattern).
     * Serves stale content immediately while refreshing in background.
     * Uses a conditional request (If-None-Match, If-Modified-Since) when the
     * validators of the stored page are known; a 304 keeps it fresh.
     *
     * <p>The page is checked again once this refresh may begin: the request
     * found it stale before, and a refresh that ended in between (a 304, or
     * a stored new page) made it fresh, so asking the upstream again would
     * only repeat that answer.</p>
     */
    private void backgroundRefreshIndex(
        final Key key, final RequestLine line,
        final RequestLine upstream, final SimpleApiFormat format
    ) {
        final String keyStr = key.string();
        if (!this.refreshing.tryBegin(keyStr)) {
            return;
        }
        CompletableFuture.runAsync(() -> {
            try {
                this.fresh(line, key).toCompletableFuture().thenCompose(fresh -> {
                    final CompletableFuture<Optional<String>> refresh;
                    if (fresh) {
                        refresh = CompletableFuture.completedFuture(Optional.empty());
                    } else {
                        refresh = this.refreshIndex(key, line, upstream, format)
                            .thenApply(Optional::of);
                    }
                    return refresh;
                }).whenComplete((outcome, err) -> {
                    this.refreshing.end(keyStr);
                    if (err == null && outcome.isEmpty()) {
                        EcsLogger.debug("com.auto1.pantera.pypi")
                            .message(String.format(
                                "Background refresh not started for key '%s': the page is fresh"
                                    + " again, a refresh that ended meanwhile confirmed or replaced it",
                                keyStr
                            ))
                            .eventCategory("database")
                            .eventAction("stale_while_revalidate")
                            .eventOutcome("success")
                            .field("log.source", "application")
                            .log();
                    } else if (err != null) {
                        EcsLogger.warn("com.auto1.pantera.pypi")
                            .field("repository.name", this.rname)
                            .message(String.format("Background refresh failed for key '%s'", keyStr))
                            .eventCategory("database")
                            .eventAction("stale_while_revalidate")
                            .eventOutcome("failure")
                            .error(err)
                            .field("log.source", "application")
                            .log();
                    } else {
                        EcsLogger.debug("com.auto1.pantera.pypi")
                            .message(String.format("Background refresh completed for key '%s'", keyStr))
                            .eventCategory("database")
                            .eventAction("stale_while_revalidate")
                            .eventOutcome("success")
                            .field("log.source", "application")
                            .log();
                    }
                });
            } catch (final Exception ex) {
                this.refreshing.end(keyStr);
                EcsLogger.warn("com.auto1.pantera.pypi")
                    .field("repository.name", this.rname)
                    .message(String.format("Background refresh exception for key '%s'", keyStr))
                    .eventCategory("database")
                    .eventAction("stale_while_revalidate")
                    .eventOutcome("failure")
                    .error(ex)
                    .field("log.source", "application")
                    .log();
            }
        }, ContextualExecutor.contextualize(ForkJoinPool.commonPool()));
    }

    /**
     * Refresh one cached index page from the upstream: conditional request
     * (If-Modified-Since) when a validator is known, keep the cached page on
     * 304 or any non-success status, otherwise pre-rewrite and replace it.
     * A replaced project page drops the cooldown-filtered envelopes of the
     * project, so the new version list is served instead of the envelope
     * computed from the stale page.
     *
     * @param key Storage key of the cached page
     * @param line Client-shaped request line of the page
     * @param upstream Upstream request line
     * @param format Simple API serialization
     * @return Future of the outcome: {@code not_modified},
     *  {@code refreshed}, {@code unchanged} or {@code upstream_status_<code>}
     */
    private CompletableFuture<String> refreshIndex(
        final Key key, final RequestLine line,
        final RequestLine upstream, final SimpleApiFormat format
    ) {
        final String keyStr = key.string();
        // Ask whether the stored page changed (If-None-Match and
        // If-Modified-Since with what the upstream sent with it)
        Headers extra = this.lists.conditional(keyStr);
        // Include PEP 691 Accept header when client requested JSON
        if (format == SimpleApiFormat.JSON) {
            extra = extra.copy().add(
                new Header("Accept", SimpleApiFormat.JSON.contentType())
            );
        }
        return this.fetchFromUpstreamWithHeaders(line, upstream, extra)
            .thenCompose(response -> {
                if (response.status().code() == 304) {
                    // Not modified — keep cached version
                    EcsLogger.debug("com.auto1.pantera.pypi")
                        .message(String.format("Background refresh: 304 Not Modified for key '%s'", keyStr))
                        .eventCategory("database")
                        .eventAction("stale_while_revalidate")
                        .eventOutcome("success")
                        .field("log.source", "application")
                        .log();
                    return response.body().asBytesFuture().thenApply(ignored -> {
                        // The stored page is current: fresh for another lifetime
                        this.lists.notModified(keyStr);
                        return ProxySlice.NOT_MODIFIED;
                    });
                }
                if (!response.status().success()) {
                    // Keep the stale index (fail-open), but say so:
                    // before 2.2.7 a persistently failing upstream
                    // (404/5xx) was swallowed here with no log at all
                    // — the completion handler even reported success
                    // — leaving silently frozen simple indexes with
                    // zero ELK trace. The timestamp is NOT bumped, so
                    // the next request retries.
                    EcsLogger.warn("com.auto1.pantera.pypi")
                        .field("repository.name", this.rname)
                        .message(String.format(
                            "Background refresh got non-success upstream status for key '%s' — keeping stale index, will retry",
                            keyStr
                        ))
                        .eventCategory("database")
                        .eventAction("stale_while_revalidate")
                        .eventOutcome("failure")
                        .field("http.response.status_code", response.status().code())
                        .field("log.source", "application")
                        .log();
                    return response.body().asBytesFuture().thenApply(
                        ignored -> RequestReasons.upstream(response.status().code())
                    );
                }
                return this.replaceIndex(key, line, response);
            });
    }

    /**
     * Save a successfully refreshed index page (pre-rewritten) and drop the
     * project's filtered-metadata envelopes.
     *
     * @param key Storage key of the cached page
     * @param line Client-shaped request line of the page
     * @param response Successful upstream response
     * @return Future of {@code refreshed} or {@code unchanged}
     */
    private CompletableFuture<String> replaceIndex(
        final Key key, final RequestLine line, final Response response
    ) {
        final String keyStr = key.string();
        // Pre-rewrite and save
        final String path = line.uri().getPath();
        final boolean metadataFile = path != null && path.endsWith(".metadata");
        final CompletableFuture<Optional<Content>> rewritten;
        if (metadataFile) {
            rewritten = CompletableFuture.completedFuture(
                Optional.of(response.body())
            );
        } else {
            rewritten = this.preRewriteContent(
                response.body(), response.headers(), line, false
            );
        }
        return rewritten.thenCompose(opt -> {
            if (opt.isEmpty()) {
                return CompletableFuture.completedFuture(ProxySlice.UNCHANGED);
            }
            return opt.get().asBytesFuture().thenCompose(bytes ->
                this.asyncStorage.save(
                    key, new Content.From(bytes)
                ).thenApply(saved -> {
                    // The validators of the page now stored
                    this.storeLastModified(key, response.headers());
                    // One INFO per genuine content refresh
                    // (at most once per index per TTL
                    // window) so refresh activity is
                    // visible in ELK — its total absence
                    // is what made the 2.2.6 stale-
                    // metadata incident undiagnosable.
                    EcsLogger.info("com.auto1.pantera.pypi")
                        .message(String.format(
                            "Background refresh replaced cached index for key '%s'",
                            keyStr
                        ))
                        .eventCategory("database")
                        .eventAction("stale_while_revalidate")
                        .eventOutcome("success")
                        .field("event.reason", "content_changed")
                        .field("log.source", "application")
                        .log();
                    if (!metadataFile) {
                        // Same contract as npm's packument-write hook: a
                        // refreshed project page must not keep being served
                        // through an envelope filtered from the stale page.
                        final String project = new KeyLastPart(new KeyFromPath(path)).get();
                        if (!project.isEmpty()) {
                            com.auto1.pantera.cooldown.metadata.FilteredMetadataCacheRegistry
                                .instance().invalidateAfterProxyRefresh(
                                    this.rtype,
                                    new NormalizedProjectName.Simple(project).value()
                                );
                        }
                    }
                    return ProxySlice.REFRESHED;
                })
            );
        });
    }

    /**
     * Fetch from upstream with custom headers (for conditional requests).
     */
    private CompletableFuture<Response> fetchFromUpstreamWithHeaders(
        final RequestLine line, final RequestLine upstream, final Headers extra
    ) {
        final Headers traced = com.auto1.pantera.http.trace.TraceHeaders.inject(extra);
        final URI mirror = this.mirrors.getIfPresent(line.uri().getPath());
        if (mirror != null) {
            final Slice slice = this.sliceForUri(mirror);
            final String path = Optional.ofNullable(mirror.getRawPath()).orElse("/");
            return slice.response(
                new RequestLine(line.method().value(), path, line.version()),
                traced, Content.EMPTY
            );
        }
        if (this.isPackageFilePath(line)) {
            final URI filesUri = URI.create(
                "https://files.pythonhosted.org" + line.uri().getPath()
            );
            final Slice slice = this.sliceForUri(filesUri);
            final String path = Optional.ofNullable(filesUri.getRawPath()).orElse("/");
            return slice.response(
                new RequestLine(line.method().value(), path, line.version()),
                traced, Content.EMPTY
            );
        }
        return this.origin.response(upstream, traced, Content.EMPTY);
    }

    private CompletableFuture<Response> serveArtifact(
        final RequestLine line, final Headers rqheaders, final String user,
        final AuditContext ctx
    ) {
        final UpstreamMiss miss = this.miss(line, rqheaders);
        final AtomicReference<Response> missed = new AtomicReference<>();
        final AtomicReference<Headers> remote = new AtomicReference<>(Headers.EMPTY);
        final Key key = ProxySlice.keyFromPath(line);
        final RequestLine upstream = this.upstreamLine(line);
        // A Troubleshoot replay gets the file the upstream sent; it is
        // neither stored nor announced to the search index, where it would
        // change which member a group asks from then on.
        final boolean replay = RequestTrace.instance().traced(rqheaders);
        // A wheel or sdist the caller stores is handed on without a copy:
        // the caller checks it against its project page before storing it.
        final boolean uncopied = replay || ProxySlice.storedByCaller(line, rqheaders);

        return this.load(
            uncopied,
            key,
            new Remote.WithErrorHandling(
                () -> ProxySlice.recorded(() -> {
                    final CompletableFuture<Response> fetch;
                    // Check mirror cache first for all paths
                    final URI mirror = this.mirrors.getIfPresent(line.uri().getPath());
                    if (mirror != null) {
                        EcsLogger.debug("com.auto1.pantera.pypi")
                            .message("Serving via cached mirror")
                            .eventCategory("web")
                            .eventAction("proxy_request")
                            .field("url.path", line.uri().getPath())
                            .field("destination.address", mirror.toString())
                            .field("log.source", "application")
                            .log();
                        fetch = this.fetchFromMirror(line, mirror);
                    } else if (this.isPackageFilePath(line)) {
                        // For /packages/ paths without mirror mapping:
                        // PyPI serves package files from files.pythonhosted.org, not pypi.org/simple
                        // Construct the CDN URL directly since pip may request files before index pages
                        final URI filesUri = URI.create("https://files.pythonhosted.org" + line.uri().getPath());
                        EcsLogger.debug("com.auto1.pantera.pypi")
                            .message("Package file request (no mirror) -> fetching from files.pythonhosted.org")
                            .eventCategory("web")
                            .eventAction("proxy_request")
                            .field("url.path", line.uri().getPath())
                            .field("destination.address", filesUri.toString())
                            .field("log.source", "application")
                            .log();
                        fetch = this.fetchFromMirror(line, filesUri).thenApply(resp -> {
                            EcsLogger.debug("com.auto1.pantera.pypi")
                                .message("files.pythonhosted.org response")
                                .eventCategory("web")
                                .eventAction("proxy_request")
                                .field("url.path", line.uri().getPath())
                                .field("http.response.status_code", resp.status().code())
                                .field("log.source", "http")
                                .log();
                            return resp;
                        });
                    } else {
                        // For other paths without mirrors, forward to upstream
                        EcsLogger.debug("com.auto1.pantera.pypi")
                            .message("Forwarding to primary upstream")
                            .eventCategory("web")
                            .eventAction("proxy_request")
                            .field("url.path", line.uri().getPath())
                            .field("destination.address", upstream.uri().toString())
                            .field("log.source", "application")
                            .log();
                        fetch = this.origin.response(upstream, Headers.EMPTY, Content.EMPTY);
                    }
                    return fetch;
                }, miss, missed).thenCompose(response -> {
                        remote.set(response.headers());
                        if (response.status().success()) {
                            // Genuine cache miss + successful upstream fetch —
                            // the only branch that should publish. Bind the
                            // already-resolved context onto whatever thread
                            // this runs on so the ProxyArtifactEvent ctor
                            // below auto-captures THIS request's trace.id /
                            // client.ip instead of null or a stale leftover
                            // value. Bounded ProxyArtifactEvent queue —
                            // offer() + drop counter.
                            ProxySlice.this.bindContext(ctx);
                            if (!replay) {
                                ProxySlice.this.events.ifPresent(queue -> {
                                    if (!queue.offer(new ProxyArtifactEvent(
                                        key,
                                        ProxySlice.this.rname,
                                        user,
                                        ProxySlice.this.releaseInstant(response.headers()).map(Instant::toEpochMilli)
                                    ))) {
                                        com.auto1.pantera.metrics.EventsQueueMetrics
                                            .recordDropped(ProxySlice.this.rname);
                                    }
                                });
                            }
                            // The access record is written once the body
                            // is cached (below), where its size is known
                            // even for a chunked upstream answer (R43).
                            return CompletableFuture.completedFuture(
                                Optional.<Content>of(response.body())
                            );
                        }
                        missed.set(
                            miss.answered(response.status().code(), response.headers())
                        );
                        // Drain the non-2xx body to release the connection.
                        return response.body().asBytesFuture().thenApply(
                            ignored -> Optional.<Content>empty()
                        );
                    })
            ),
            CacheControl.Standard.ALWAYS
        ).handle(
            (content, throwable) -> {
                if (throwable != null || content.isEmpty()) {
                    final Response answer = ProxySlice.missAnswer(
                        miss, missed.get(), throwable
                    );
                    this.auditArtifactAccess(
                        ctx, line, user, 0L,
                        AuditLogger.OUTCOME_FAILURE,
                        answer.status().serverError()
                            ? AuditLogger.REASON_UPSTREAM_UNAVAILABLE
                            : AuditLogger.REASON_NOT_FOUND
                    );
                    return CompletableFuture.completedFuture(answer);
                }
                // Cache hit or cache miss (a miss was enqueued as a publish
                // above): either way this serve is an access. The size is
                // the cached content's; a chunked upstream body does not
                // know it, so fall back to the upstream Content-Length.
                this.auditArtifactAccess(
                    ctx, line, user, ProxySlice.accessSize(content.get(), remote.get()),
                    AuditLogger.OUTCOME_SUCCESS, null
                );
                // Serve artifact content (cooldown already evaluated and passed)
                return this.serveArtifactContent(line, content.get(), remote.get());
            }
        ).thenCompose(Function.identity()).toCompletableFuture();
    }

    /**
     * Answer for a project page the upstream served without files: 404,
     * remembered like the upstream's own 404, with a reason that says the
     * upstream answered and listed no file.
     *
     * @param rqheaders Headers of the client request
     * @return 404
     */
    private static Response withoutFiles(final Headers rqheaders) {
        RequestReasons.instance().note(rqheaders, ProxySlice.NO_FILES);
        return new AnswerReason(ResponseBuilder.notFound().build()).stamped(ProxySlice.NO_FILES);
    }

    /**
     * Whether the caller stores the file asked for: {@link CachedPyProxySlice}
     * says so for the wheels and sdists it writes through its own cache
     * writer, and only those are left to it.
     *
     * @param line Request line
     * @param rqheaders Request headers
     * @return True when this slice keeps no copy of the file
     */
    private static boolean storedByCaller(final RequestLine line, final Headers rqheaders) {
        return !rqheaders.values(ProxySlice.STORED_BY_CALLER).isEmpty()
            && CachedPyProxySlice.isPrimaryArtifact(line.uri().getPath());
    }

    /**
     * What this proxy answers when the upstream gave no content.
     *
     * @param line Request line
     * @param rqheaders Headers of the client request
     * @return Mapping of the upstream outcome to the client answer
     */
    private UpstreamMiss miss(final RequestLine line, final Headers rqheaders) {
        return new UpstreamMiss(
            "com.auto1.pantera.pypi", this.rname, line.uri().getPath(), rqheaders
        );
    }

    /**
     * Run an upstream fetch and keep its failure for the answer. The cache
     * contract turns a failed remote into "no content"; without this record
     * a refused connection or a timeout would be answered 404.
     *
     * @param fetch Upstream fetch
     * @param miss Mapping of the upstream outcome to the client answer
     * @param missed Where the answer of a failed fetch is kept
     * @return The fetch
     */
    private static CompletableFuture<Response> recorded(
        final java.util.function.Supplier<CompletableFuture<Response>> fetch,
        final UpstreamMiss miss, final AtomicReference<Response> missed
    ) {
        CompletableFuture<Response> stage;
        try {
            stage = fetch.get();
        } catch (final RuntimeException ex) {
            stage = CompletableFuture.failedFuture(ex);
        }
        return stage.whenComplete((resp, err) -> {
            if (err != null) {
                missed.set(miss.failed(err, "PyPI upstream fetch failed"));
            }
        });
    }

    /**
     * Answer of a cache load that produced no content.
     *
     * @param miss Mapping of the upstream outcome to the client answer
     * @param missed Answer recorded for the upstream outcome, or null
     * @param failure Failure of the cache load itself, or null
     * @return 404 only when nothing failed
     */
    private static Response missAnswer(
        final UpstreamMiss miss, final Response missed, final Throwable failure
    ) {
        final Response answer;
        if (missed != null) {
            answer = missed;
        } else if (failure != null) {
            answer = miss.failed(failure, "PyPI fetch through cache failed");
        } else {
            answer = ResponseBuilder.notFound().build();
        }
        return answer;
    }

    private CompletableFuture<Response> serveArtifactContent(
        final RequestLine line, final Content content, final Headers remote
    ) {
        // Stream content directly without buffering into byte[].
        // StreamThroughCache or FromStorageCache provides Content with size info.
        final ResponseBuilder builder = ResponseBuilder.ok()
            .headers(Headers.from(ProxySlice.contentType(remote, line)))
            .body(content);
        content.size().ifPresent(size ->
            builder.header(
                new com.auto1.pantera.http.headers.ContentLength(size), true
            )
        );
        return CompletableFuture.completedFuture(builder.build());
    }

    private CompletableFuture<Response> afterHit(
        final RequestLine line,
        final Headers rqheaders,
        final Key key,
        final Content content,
        final Headers remote,
        final boolean remoteSuccess
    ) {
        final Optional<ArtifactCoordinates> coords = this.extract(line);
        if (coords.isEmpty()) {
            final String path = line.uri().getPath();
            // Serve .metadata files directly (no rewriting needed)
            if (path != null && path.endsWith(".metadata")) {
                final ResponseBuilder builder = ResponseBuilder.ok()
                    .headers(Headers.EMPTY)
                    .body(content);
                content.size().ifPresent(size ->
                    builder.header(
                        new com.auto1.pantera.http.headers.ContentLength(size), true
                    )
                );
                return CompletableFuture.completedFuture(builder.build());
            }
            // For cache hits, remote headers are empty so contentType()
            // falls back to text/html. But if the client asked for JSON
            // (PEP 691), we must serve the cached JSON body with the
            // correct Content-Type — otherwise strict clients like uv
            // will try to parse the JSON as HTML and find zero packages.
            final Header ctype;
            if (SimpleApiFormat.fromHeaders(rqheaders) == SimpleApiFormat.JSON) {
                ctype = new Header("content-type", SimpleApiFormat.JSON.contentType());
            } else {
                ctype = ProxySlice.contentType(remote, line);
            }
            // For cache hits: rewrite may be needed for pre-optimization cached content.
            // For post-optimization cached content, rewrite patterns won't match (no-op).
            return this.rewriteIndex(
                content, ctype, line, RequestTrace.instance().traced(rqheaders)
            )
                .thenApply(
                    updated -> updated
                        .map(
                            body -> ResponseBuilder.ok()
                                .headers(Headers.from(ctype))
                                .body(body)
                                .build()
                        )
                        .orElseGet(ResponseBuilder.notFound()::build)
                );
        }

        final ArtifactCoordinates info = coords.get();
        final String user = new Login(rqheaders).getValue();

        // Stream Content directly instead of materialising to byte[] — avoids
        // multi-MB heap allocation per request on the cache-hit artifact path.
        // All current callers pass remoteSuccess=false (cache hits); remote-fetch
        // flows save to storage inside this.cache.load(...), not here.
        return this.resolveRelease(info, remote, remoteSuccess)
            .thenApply(ctx -> {
                if (!remoteSuccess && this.events.isPresent()
                    && !RequestTrace.instance().traced(rqheaders)) {
                    this.events.get().add(
                        new ProxyArtifactEvent(
                            key,
                            this.rname,
                            user,
                            ctx.release().map(Instant::toEpochMilli)
                        )
                    );
                }
                EcsLogger.debug("com.auto1.pantera.pypi")
                    .message("Responding with cached artifact")
                    .eventCategory("web")
                    .eventAction("proxy_request")
                    .field("package.name", key.string())
                    .field("package.size", content.size().orElse(-1L))
                    .field("log.source", "application")
                    .log();
                final ResponseBuilder builder = ResponseBuilder.ok()
                    .headers(Headers.from(ProxySlice.contentType(remote, line)))
                    .body(content);
                content.size().ifPresent(size ->
                    builder.header(
                        new com.auto1.pantera.http.headers.ContentLength(size), true
                    )
                );
                return builder.build();
            }).toCompletableFuture();
    }

    /**
     * Largest project page whose links are rewritten to point at this proxy
     * (64 MiB). The page is already in memory when it is rewritten; the
     * rewrite makes about three more copies of it (the decoded text, the
     * rewritten text, its bytes), and this bound caps that amplification for
     * a page of any size an upstream sends. A page above it is stored and
     * served as the upstream sent it, with the upstream's links, on a cache
     * hit as on the first request. Pages of nightly-build projects
     * ({@code tf-nightly}, {@code tb-nightly}) are larger than 10 MB.
     */
    private static final int MAX_INDEX_SIZE = 64 * 1024 * 1024;

    private CompletableFuture<Optional<Content>> rewriteIndex(
        final Content content,
        final Header header,
        final RequestLine line,
        final boolean replay
    ) {
        return new com.auto1.pantera.asto.streams.ContentAsStream<Optional<Content>>(content)
            .process(stream -> {
                try {
                    final byte[] bytes = stream.readAllBytes();
                    if (bytes.length == 0) {
                        if (this.packageIndexWithoutLinks(line, "")) {
                            return Optional.empty();
                        }
                        return Optional.of(new Content.From(bytes));
                    }
                    // Size limit protection: a page too large to rewrite was
                    // stored as the upstream sent it (preRewriteContent) and
                    // is served the same way, never answered as missing.
                    if (bytes.length > this.indexLimit) {
                        EcsLogger.debug("com.auto1.pantera.pypi")
                            .field("repository.name", this.rname)
                            .message("PyPI index too large to rewrite (" + bytes.length + " bytes, max: " + this.indexLimit + " bytes): served as stored")
                            .eventCategory("web")
                            .eventAction("index_rewrite")
                            .field("url.path", line.uri().getPath())
                            .field("log.source", "application")
                            .log();
                        return Optional.of(new Content.From(bytes));
                    }
                    // Process in single pass to minimize memory copies
                    final String original = new String(bytes, StandardCharsets.UTF_8);
                    final String rewritten = this.rewriteIndexBody(original, header, line, replay);
                    if (this.packageIndexWithoutLinks(line, rewritten)) {
                        return Optional.empty();
                    }
                    // Reuse original bytes if no changes made
                    if (rewritten.equals(original)) {
                        return Optional.of(new Content.From(bytes));
                    }
                    return Optional.of(new Content.From(rewritten.getBytes(StandardCharsets.UTF_8)));
                } catch (final IOException ex) {
                    throw new PanteraIOException(ex);
                }
            })
            .toCompletableFuture()
            .handle(
                (Optional<Content> body, Throwable error) -> {
                    if (error != null) {
                        EcsLogger.warn("com.auto1.pantera.pypi")
                            .field("repository.name", this.rname)
                            .message("Failed to rewrite PyPI index content")
                            .eventCategory("web")
                            .eventAction("index_rewrite")
                            .eventOutcome("failure")
                            .error(error)
                            .field("log.source", "application")
                            .log();
                        return Optional.of(new Content.From(new byte[0]));
                    }
                    return body;
                }
            );
    }

    private boolean packageIndexWithoutLinks(final RequestLine line, final String body) {
        // JSON path: PEP 691 responses with "files":[] have no downloadable
        // artifacts. Caching them would let a group member "claim" a package
        // name that exists upstream but has zero published releases, blocking
        // the hosted member from serving the locally-uploaded version.
        if (this.looksLikeJson(body)) {
            return body.contains("\"files\":[]")
                || body.contains("\"files\": []");
        }
        if (!this.looksLikeHtml(body)) {
            return false;
        }
        final String lower = body.toLowerCase(Locale.ROOT);
        if (lower.contains("<a ") && lower.contains("href=")) {
            return false;
        }
        final List<String> segments = ProxySlice.pathSegments(line.uri().getPath());
        if (segments.isEmpty()) {
            return false;
        }
        String candidate = segments.get(segments.size() - 1);
        if ("index.html".equalsIgnoreCase(candidate) && segments.size() >= 2) {
            candidate = segments.get(segments.size() - 2);
        }
        return !"simple".equalsIgnoreCase(candidate);
    }

    private static List<String> pathSegments(final String path) {
        if (path == null || path.isEmpty()) {
            return List.of();
        }
        return Arrays.stream(path.split("/"))
            .filter(part -> !part.isEmpty())
            .collect(Collectors.toList());
    }

    private String rewriteIndexBody(
        final String body, final Header header, final RequestLine line, final boolean replay
    ) {
        // Extract base path from request URI, removing the package-specific trailing path.
        // Example: /test_prefix/api/pypi/pypi_group/workday/ -> /test_prefix/api/pypi/pypi_group
        // This ensures download links preserve the correct path prefix for proxy routing.
        final String base = this.extractBasePath();
        EcsLogger.debug("com.auto1.pantera.pypi")
            .message("Rewriting index body")
            .eventCategory("web")
            .eventAction("index_rewrite")
            .field("url.path", line.uri().getPath())
            .field("url.path", base)
            .field("log.source", "application")
            .log();
        String result = body;
        if (this.looksLikeJson(body)) {
            // A PEP 691 page: only its "url" values are links. An anchor in
            // one of its strings has escaped quotes the HTML pattern never
            // matches, so the page is not scanned (or lowercased) as HTML:
            // a page of a project with many files is several megabytes.
            result = this.rewriteJsonLinks(result, base, replay);
        } else {
            if (this.isHtml(header) || this.looksLikeHtml(body)) {
                result = this.rewriteHtmlLinks(result, base, replay);
            }
            if (this.isJson(header)) {
                result = this.rewriteJsonLinks(result, base, replay);
            }
        }
        return result;
    }

    /**
     * Extract base path from request URI for link rewriting.
     *
     * IMPORTANT: Pantera's routing layer (ApiRoutingSlice, SliceByPath) strips path prefixes
     * before requests reach ProxySlice. For example:
     * - External: /test_prefix/api/pypi/pypi_group/simple/requests/
     * - ProxySlice sees: /simple/requests/ (prefix already stripped!)
     *
     * Therefore, we ALWAYS use the repository name (this.rname) as the base path.
     * The routing layer will add the necessary prefix when serving responses.
     *
     * According to PEP 503:
     * - Index pages: /{repo}/simple/{package}/
     * - Download links: /{repo}/packages/{hash}/{filename}
     *
     * @return Base path (repository name, e.g., "/pypi_group")
     */
    private String extractBasePath() {
        // ALWAYS use repository name as base.
        // The routing layer handles path prefix mapping, we just need the repo name.
        return String.format("/%s", this.rname);
    }

    private boolean isHtml(final Header header) {
        return header != null
            && header.getValue() != null
            && header.getValue().toLowerCase(Locale.ROOT).contains("html");
    }

    private boolean isJson(final Header header) {
        return header != null
            && header.getValue() != null
            && header.getValue().toLowerCase(Locale.ROOT).contains("json");
    }

    private boolean looksLikeHtml(final String body) {
        final String trimmed = body.trim().toLowerCase(Locale.ROOT);
        return trimmed.startsWith("<!doctype") || trimmed.startsWith("<html") || trimmed.contains("<a ");
    }

    private boolean looksLikeJson(final String body) {
        // First and last characters past the white space trim() drops,
        // without the copy trim() makes of a page that has some.
        int first = 0;
        int last = body.length() - 1;
        while (first <= last && body.charAt(first) <= ' ') {
            first += 1;
        }
        while (last >= first && body.charAt(last) <= ' ') {
            last -= 1;
        }
        final boolean res;
        if (first < last) {
            final char open = body.charAt(first);
            final char close = body.charAt(last);
            res = open == '{' && close == '}' || open == '[' && close == ']';
        } else {
            res = false;
        }
        return res;
    }

    /**
     * Point the package links of an HTML page at this proxy and remember
     * the upstream location of each file.
     *
     * @param body Page
     * @param base Path the links are rewritten to
     * @param replay Whether the page is rewritten for a Troubleshoot replay,
     *  which must not teach the proxy where the files are
     * @return Rewritten page
     */
    private String rewriteHtmlLinks(final String body, final String base, final boolean replay) {
        final Matcher matcher = HREF_PACKAGES.matcher(body);
        if (!matcher.find()) {
            // Nothing to rewrite (a stored page already points here): the
            // page itself, not a copy of it.
            return body;
        }
        final StringBuilder buffer = new StringBuilder(body.length());
        int lastAppend = 0;
        int links = 0;
        do {
            final String prefix = matcher.group(1);          // "<a " + attributes before href
            final String upstreamHost = matcher.group(2);    // upstream host
            final String upstreamPath = matcher.group(3);    // /packages/...
            final String fragment = Optional.ofNullable(matcher.group(4)).orElse(""); // #sha256=...
            final String suffix = matcher.group(5);          // attributes after href (including data-yanked)
            final URI upstream = URI.create(upstreamHost + upstreamPath);
            if (!replay) {
                this.registerMirror(base + upstreamPath, upstream);
            }
            // CRITICAL: Preserve all attributes (especially data-yanked for PEP 592)
            buffer.append(body, lastAppend, matcher.start());
            buffer.append("<a ").append(prefix).append(base).append(upstreamPath)
                  .append(fragment).append("\"").append(suffix).append(">");
            lastAppend = matcher.end();
            links += 1;
        } while (matcher.find());
        buffer.append(body, lastAppend, body.length());
        this.logMirrors(links, replay);
        return buffer.toString();
    }

    /**
     * Point the package links of a PEP 691 document at this proxy and
     * remember the upstream location of each file.
     *
     * @param body Document
     * @param base Path the links are rewritten to
     * @param replay Whether the document is rewritten for a Troubleshoot
     *  replay, which must not teach the proxy where the files are
     * @return Rewritten document
     */
    private String rewriteJsonLinks(final String body, final String base, final boolean replay) {
        final Matcher matcher = JSON_PACKAGES.matcher(body);
        if (!matcher.find()) {
            // Nothing to rewrite (a stored page already points here): the
            // page itself, not a copy of it.
            return body;
        }
        final StringBuilder buffer = new StringBuilder(body.length());
        int lastAppend = 0;
        int links = 0;
        do {
            final String upstreamHost = matcher.group(1);
            final String upstreamPath = matcher.group(2);
            final String fragment = Optional.ofNullable(matcher.group(3)).orElse("");
            final URI upstream = URI.create(upstreamHost + upstreamPath);
            if (!replay) {
                this.registerMirror(base + upstreamPath, upstream);
            }
            buffer.append(body, lastAppend, matcher.start());
            buffer.append("\"url\":\"").append(base).append(upstreamPath)
                  .append(fragment).append("\"");
            lastAppend = matcher.end();
            links += 1;
        } while (matcher.find());
        buffer.append(body, lastAppend, body.length());
        this.logMirrors(links, replay);
        return buffer.toString();
    }

    /**
     * One DEBUG record per rewritten page for the file locations it taught
     * the proxy; a record per file cost more than the rewrite on a page of
     * thousands of files.
     *
     * @param links Links rewritten
     * @param replay Whether the page was rewritten for a Troubleshoot replay,
     *  which teaches the proxy nothing
     */
    private void logMirrors(final int links, final boolean replay) {
        if (!replay) {
            EcsLogger.debug("com.auto1.pantera.pypi")
                .message(
                    "Registered the upstream locations of " + links + " files (mirror cache size: "
                        + this.mirrors.estimatedSize() + ")"
                )
                .eventCategory("web")
                .eventAction("mirror_registration")
                .field("repository.name", this.rname)
                .field("log.source", "application")
                .log();
        }
    }

    /**
     * Check if request path matches PyPI package file patterns.
     *
     * PyPI structure:
     * - /packages/{hash}/{filename} -> package files (wheels, tarballs)
     * - /packages/{hash}/{filename}.metadata -> PEP 658 metadata files
     *
     * These can be forwarded directly to the configured upstream without
     * requiring index page parsing first.
     *
     * @param line Request line
     * @return true if path matches /packages/ pattern
     */
    private boolean isPackageFilePath(final RequestLine line) {
        String path = line.uri().getPath();

        // Remove repo prefix if present (routing may or may not strip it)
        final String repoPrefix = String.format("/%s", this.rname);
        if (path.startsWith(repoPrefix + "/")) {
            path = path.substring(repoPrefix.length());
        }

        // Pattern: /packages/{hash}/{filename} or /packages/{hash}/{filename}.metadata
        final boolean isPackage = path.startsWith("/packages/");
        EcsLogger.debug("com.auto1.pantera.pypi")
            .message("isPackageFilePath check: " + path + " (repo prefix: " + repoPrefix + ", is package: " + isPackage + ")")
            .eventCategory("web")
            .eventAction("path_classification")
            .field("url.original", line.uri().getPath())
            .field("log.source", "application")
            .log();
        return isPackage;
    }

    /**
     * Remember where a file of a page is: under its path with the repository
     * name and without it (routing may strip it), each with its PEP 658
     * metadata next to it.
     *
     * @param repoPath Path of the file with the repository name
     * @param upstream Location of the file upstream
     */
    private void registerMirror(final String repoPath, final URI upstream) {
        final URI metadata;
        if (repoPath.endsWith(".metadata")) {
            metadata = null;
        } else {
            metadata = ProxySlice.metadataUri(upstream);
        }
        this.storeMirror(repoPath, upstream, metadata);
        this.trimmedPath(repoPath).ifPresent(
            path -> this.storeMirror(path, upstream, metadata)
        );
    }

    private CompletableFuture<Response> fetchFromMirror(
        final RequestLine original,
        final URI target
    ) {
        final Slice slice = this.sliceForUri(target);
        final String path = Optional.ofNullable(target.getRawPath()).orElse("/");
        final StringBuilder full = new StringBuilder(path);
        if (target.getRawQuery() != null && !target.getRawQuery().isEmpty()) {
            full.append('?').append(target.getRawQuery());
        }
        return slice.response(
            new RequestLine(original.method().value(), full.toString(), original.version()),
            Headers.EMPTY,
            Content.EMPTY
        );
    }

    private Slice sliceForUri(final URI uri) {
        final Slice base;
        final String scheme = uri.getScheme();
        if ("https".equalsIgnoreCase(scheme)) {
            base = uri.getPort() > 0
                ? this.clients.https(uri.getHost(), uri.getPort())
                : this.clients.https(uri.getHost());
        } else if ("http".equalsIgnoreCase(scheme)) {
            base = uri.getPort() > 0
                ? this.clients.http(uri.getHost(), uri.getPort())
                : this.clients.http(uri.getHost());
        } else {
            throw new IllegalStateException(
                String.format("Unsupported mirror scheme: %s", scheme)
            );
        }
        // SECURITY (2.2.9): the mirror host comes from an upstream-supplied
        // index link. The configured upstream credentials are released only
        // to a host the upstream is trusted for; any other mirror is fetched
        // anonymously — never with another registry's credentials.
        final Authenticator mirrorAuth;
        if (this.mirrorTrust.trusts(uri)) {
            mirrorAuth = this.auth;
        } else {
            mirrorAuth = Authenticator.ANONYMOUS;
            if (this.auth != Authenticator.ANONYMOUS) {
                // True for every file of an index served from another
                // host: logged once per upstream and mirror host, then hourly.
                ProxySlice.WITHHELD.record(
                    this.mirrorTrust.upstreamHost(), uri,
                    "files are fetched from it without the configured credentials (nothing to do when the mirror is public, as files.pythonhosted.org is for pypi.org)"
                ).ifPresent(
                    record -> record
                        .eventCategory("network")
                        .eventOutcome("success")
                        .field("event.reason", "mirror_origin_untrusted")
                        .field("repository.name", this.rname)
                        .log()
                );
            }
        }
        return new com.auto1.pantera.http.client.auth.AuthClientSlice(base, mirrorAuth);
    }

    /**
     * Store the location of a file and, when given, of its metadata.
     *
     * @param path Path of the file
     * @param upstream Location of the file upstream
     * @param metadata Location of its PEP 658 metadata upstream; null for a
     *  path that is itself the metadata
     */
    private void storeMirror(final String path, final URI upstream, final URI metadata) {
        this.mirrors.put(path, upstream);
        if (metadata != null) {
            this.mirrors.put(path + ".metadata", metadata);
        }
    }

    private Optional<String> trimmedPath(final String repoPath) {
        final String prefix = "/" + this.rname;
        if (repoPath.equals(prefix)) {
            return Optional.of("/");
        }
        if (repoPath.startsWith(prefix + "/")) {
            return Optional.of(repoPath.substring(prefix.length()));
        }
        return Optional.empty();
    }

    private static URI metadataUri(final URI upstream) {
        final String path = Optional.ofNullable(upstream.getPath()).orElse("");
        try {
            return new URI(
                upstream.getScheme(),
                upstream.getUserInfo(),
                upstream.getHost(),
                upstream.getPort(),
                path + ".metadata",
                upstream.getQuery(),
                null
            );
        } catch (final Exception error) {
            throw new IllegalStateException(
                String.format("Failed to build metadata URI from %s", upstream),
                error
            );
        }
    }

    private RequestLine upstreamLine(final RequestLine original) {
        final URI uri = original.uri();
        final String prefix = String.format("/%s", this.rname);
        String path = uri.getPath();
        if (path.startsWith(prefix + "/")) {
            path = path.substring(prefix.length());
        }
        if (path.isEmpty()) {
            path = "/";
        }
        final StringBuilder target = new StringBuilder(path);
        if (uri.getQuery() != null) {
            target.append('?').append(uri.getQuery());
        }
        if (uri.getFragment() != null) {
            target.append('#').append(uri.getFragment());
        }
        return new RequestLine(original.method(), URI.create(target.toString()), original.version());
    }

    private CompletableFuture<ReleaseContext> resolveRelease(
        final ArtifactCoordinates info,
        final Headers remote,
        final boolean remoteSuccess
    ) {
        return this.dateOf(info).thenCompose(existing -> {
            final boolean known = existing.isPresent();
            if (remoteSuccess) {
                final Optional<Instant> header = this.releaseInstant(remote);
                return this.dateOf(info)
                    .thenApply(updated -> new ReleaseContext(
                        updated.or(() -> header),
                        known
                    ));
            }
            if (!known) {
                return this.dateOf(info)
                    .thenApply(updated -> new ReleaseContext(updated, false));
            }
            return CompletableFuture.completedFuture(new ReleaseContext(existing, true));
        });
    }

    /**
     * Release date of an artifact for its event: a lookup that fails leaves
     * the event undated, never the answer failed.
     *
     * @param info Artifact coordinates
     * @return Date, empty when unknown
     */
    private CompletableFuture<Optional<Instant>> dateOf(final ArtifactCoordinates info) {
        return this.inspector.releaseDate(info.artifact(), info.version())
            .exceptionally(err -> Optional.empty());
    }

    private Optional<Instant> releaseInstant(final Headers headers) {
        if (headers == null) {
            return Optional.empty();
        }
        return StreamSupport.stream(headers.spliterator(), false)
            .filter(header -> "last-modified".equalsIgnoreCase(header.getKey()))
            .map(Header::getValue)
            .findFirst()
            .flatMap(value -> {
                try {
                    return Optional.of(Instant.from(RFC_1123.parse(value)));
                } catch (final DateTimeParseException ex) {
                    EcsLogger.debug("com.auto1.pantera.pypi")
                        .message("Failed to parse Last-Modified header")
                        .error(ex)
                        .field("log.source", "application")
                        .log();
                    return Optional.empty();
                }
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
    private AuditContext captureAuditContext(final Headers headers) {
        RequestContextHeaders.bindToMdc(headers);
        return new AuditContext(headers);
    }

    /**
     * Push an already-resolved {@link AuditContext} onto the current
     * thread's MDC. Used at call sites several async hops removed from the
     * request — those only have the {@code AuditContext} captured earlier
     * on the request thread, not the original {@link Headers}, so there is
     * nothing left to re-derive it from. Required immediately before
     * constructing a {@link ProxyArtifactEvent}, whose constructor
     * auto-captures trace.id/client.ip from MDC.
     *
     * @param ctx Context to bind
     */
    private void bindContext(final AuditContext ctx) {
        if (ctx.traceId() != null) {
            MDC.put(EcsMdc.TRACE_ID, ctx.traceId());
        }
        if (ctx.clientIp() != null) {
            MDC.put(EcsMdc.CLIENT_IP, ctx.clientIp());
        }
    }

    /**
     * Emit an {@link AuditLogger#access} event for an artifact request,
     * deriving name/version from {@link #extract(RequestLine)}.
     */
    private void auditArtifactAccess(
        final AuditContext ctx, final RequestLine line, final String user,
        final long size, final String outcome, final String reason
    ) {
        final Optional<ArtifactCoordinates> info = this.extract(line);
        final String artifactName = info.map(ArtifactCoordinates::artifact)
            .orElseGet(() -> line.uri().getPath());
        final String version = info.map(ArtifactCoordinates::version).orElse(null);
        AuditLogger.access(
            ctx, this.rtype, this.rname, artifactName, version, size, user, outcome, reason
        );
    }

    /**
     * Size recorded in the {@code artifact_access} audit record of a served
     * artifact: the served (cached) content's size, else the Content-Length
     * the upstream announced (a chunked upstream body does not know its
     * size), else 0.
     * @param content Served content
     * @param remote Upstream response headers (empty or null on a cache hit)
     * @return Size in bytes
     */
    static long accessSize(final Content content, final Headers remote) {
        return content.size().or(() -> ProxySlice.contentLength(remote)).orElse(0L);
    }

    /**
     * The Content-Length an upstream response announced.
     * @param headers Upstream response headers (may be null on a cache hit)
     * @return Length, empty when absent or malformed
     */
    private static Optional<Long> contentLength(final Headers headers) {
        Optional<Long> result = Optional.empty();
        if (headers != null) {
            for (final Header header : headers) {
                if ("content-length".equalsIgnoreCase(header.getKey())) {
                    try {
                        result = Optional.of(Long.parseLong(header.getValue().trim()));
                    } catch (final NumberFormatException ignored) {
                        result = Optional.empty();
                    }
                }
            }
        }
        return result;
    }

    private Optional<ArtifactCoordinates> extract(final RequestLine line) {
        final String path = line.uri().getPath();
        if (!path.matches(ProxySlice.FORMATS)) {
            return Optional.empty();
        }
        final int slash = path.lastIndexOf('/');
        final String filename = slash >= 0 ? path.substring(slash + 1) : path;
        return this.coordinatesFromFilename(filename);
    }

    private static final class ReleaseContext {
        private final Optional<Instant> release;
        private final boolean knownBefore;

        ReleaseContext(final Optional<Instant> release, final boolean knownBefore) {
            this.release = release == null ? Optional.empty() : release;
            this.knownBefore = knownBefore;
        }

        Optional<Instant> release() {
            return this.release;
        }

        boolean knownBefore() {
            return this.knownBefore;
        }
    }

    /**
     * Project and version of a distribution file, read from its name.
     * @param filename Name of a file of one of the {@link #FORMATS}
     * @return Coordinates, empty when the name does not say them
     */
    private Optional<ArtifactCoordinates> coordinatesFromFilename(final String filename) {
        final DistFilename dist = new DistFilename(filename);
        return dist.project().flatMap(
            name -> dist.version().map(version -> new ArtifactCoordinates(name, version))
        );
    }

    private static final class ArtifactCoordinates {
        private final String artifact;
        private final String version;

        ArtifactCoordinates(final String artifact, final String version) {
            this.artifact = artifact;
            this.version = version;
        }

        String artifact() {
            return this.artifact;
        }

        String version() {
            return this.version;
        }
    }

    /**
     * Obtains content-type from remote's headers or trays to guess it by request line.
     * @param headers Header
     * @param line Request line
     * @return Cleaned up headers.
     */
    private static Header contentType(final Headers headers, final RequestLine line) {
        final String name = "content-type";
        // For metadata files, default to plain text for better compatibility
        final String path = line.uri().getPath();
        if (path != null && path.endsWith(".metadata")) {
            return new Header(name, "text/plain; charset=utf-8");
        }
        return Optional.ofNullable(headers).flatMap(
            hdrs -> StreamSupport.stream(hdrs.spliterator(), false)
                .filter(header -> header.getKey().equalsIgnoreCase(name)).findFirst()
                .map(Header::new)
            ).orElseGet(
                () -> {
                    final String ext = line.uri().toString();
                    if (ext.matches(ProxySlice.FORMATS)) {
                        return new Header(
                            name,
                            Optional.ofNullable(URLConnection.guessContentTypeFromName(ext))
                                .orElse("*")
                        );
                    }
                    return new Header(name, "text/html");
                }
            );
    }

    /**
     * Obtains key from request line with names normalization.
     * @param line Request line
     * @return Instance of {@link Key}.
     */
    private static Key keyFromPath(final RequestLine line) {
        return ProxySlice.keyFromPath(line, SimpleApiFormat.HTML);
    }

    /**
     * Obtains key from request line with names normalization.
     * For JSON format (PEP 691), appends ".json" suffix to avoid cache collisions with HTML.
     * @param line Request line
     * @param format Requested API format
     * @return Instance of {@link Key}.
     */
    private static Key keyFromPath(final RequestLine line, final SimpleApiFormat format) {
        final URI uri = line.uri();
        Key res = new KeyFromPath(uri.getPath());
        final String last = new KeyLastPart(res).get();
        final boolean artifactPath = uri.toString().matches(ProxySlice.FORMATS);
        if (last.isEmpty()) {
            // The root project index names no project, so there is nothing
            // to normalise. response() declines it before reaching here;
            // this guard only keeps an empty segment from throwing a 500.
            res = ProxySlice.ROOT_INDEX;
        } else if (!artifactPath && !last.endsWith(".metadata")) {
            res = new Key.From(
                res.string().replaceAll(
                    String.format("%s$", last), new NormalizedProjectName.Simple(last).value()
                )
            );
        }
        if (format == SimpleApiFormat.JSON && !artifactPath && !last.endsWith(".metadata")) {
            res = new Key.From(res.string() + ".json");
        }
        return res;
    }

}
