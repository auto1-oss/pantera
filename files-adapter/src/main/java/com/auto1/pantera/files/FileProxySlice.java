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
package com.auto1.pantera.files;

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.asto.Key;
import com.auto1.pantera.asto.Storage;
import com.auto1.pantera.asto.cache.Cache;
import com.auto1.pantera.asto.cache.CacheControl;
import com.auto1.pantera.asto.cache.StreamThroughCache;
import com.auto1.pantera.asto.cache.FromStorageCache;
import com.auto1.pantera.asto.cache.Remote;
import com.auto1.pantera.cooldown.api.CooldownInspector;
import com.auto1.pantera.cooldown.api.CooldownRequest;
import com.auto1.pantera.cooldown.response.CooldownResponseRegistry;
import com.auto1.pantera.cooldown.api.CooldownResult;
import com.auto1.pantera.cooldown.api.CooldownService;
import com.auto1.pantera.cooldown.response.CooldownVerdicts;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.cache.BaseCachedProxySlice;
import com.auto1.pantera.http.cache.FileProxyMetadataSettingsRegistry;
import com.auto1.pantera.http.cache.MetadataFreshness;
import com.auto1.pantera.http.cache.UpstreamMiss;
import com.auto1.pantera.http.log.EcsLogger;
import com.auto1.pantera.http.log.RequestTrace;
import com.auto1.pantera.http.resilience.SingleFlight;
import com.auto1.pantera.http.client.ClientSlices;
import com.auto1.pantera.http.client.UriClientSlice;
import com.auto1.pantera.http.client.auth.AuthClientSlice;
import com.auto1.pantera.http.client.auth.Authenticator;
import com.auto1.pantera.http.headers.ContentType;
import com.auto1.pantera.http.headers.Login;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqMethod;
import com.auto1.pantera.http.slice.EcsLoggingSlice;
import com.auto1.pantera.http.slice.KeyFromPath;
import com.auto1.pantera.http.slice.PlainDirectorySlice;
import com.auto1.pantera.publishdate.PublishDateRegistries;
import com.auto1.pantera.publishdate.RegistryBackedInspector;
import com.auto1.pantera.scheduling.ArtifactEvent;
import com.auto1.pantera.scheduling.RepositoryEvents;
import io.reactivex.Flowable;

import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * Binary files proxy {@link Slice} implementation.
 *
 * <p>G7 (T-P09, analysis/plan/v2/IMPLEMENTATION.md): the files adapter
 * already wires {@link StreamThroughCache} into its cache pipeline. The
 * upstream body is tee'd to the client publisher and a temp file in a
 * single pass; the temp file commits to storage on stream completion.
 * Migrating to {@code ProxyCacheWriter.streamThroughAndCommit} would
 * swap one stream-through primitive for another with no TTFB win — the
 * universal-tee gap (G7) is therefore <em>already closed</em> at the
 * cache abstraction layer.</p>
 *
 * <p>A Troubleshoot replay ({@link RequestTrace}) is answered as a client
 * is and leaves the proxy as it found it: a file the upstream has is
 * handed on without being stored, and no artifact event is written.</p>
 */
public final class FileProxySlice implements Slice {

    /**
     * How long a key is left alone after a failed refresh at most; bounded,
     * per node, in memory.
     */
    private static final Duration BACKOFF = Duration.ofMinutes(5);

    /**
     * When the last refresh of a key failed, by {@code repository:key}.
     */
    private static final com.github.benmanes.caffeine.cache.Cache<String, Instant> FAILED =
        com.github.benmanes.caffeine.cache.Caffeine.newBuilder()
            .maximumSize(10_000).expireAfterWrite(BACKOFF).build();

    /**
     * Background refreshes in flight, one per repository and key. Shared by
     * every slice of the process: a repository with several remotes has one
     * slice per remote, and all of them find the same stored copy stale.
     */
    private static final SingleFlight<String, Void> REFRESHES = new SingleFlight<>(
        Duration.ofMinutes(10), 10_000, ForkJoinPool.commonPool()
    );

    /**
     * Repository type.
     */
    private static final String REPO_TYPE = "file-proxy";

    /**
     * Remote slice.
     */
    private final Slice remote;

    /**
     * Cache.
     */
    private final Cache cache;

    /**
     * Artifact events queue.
     */
    private final Optional<Queue<ArtifactEvent>> events;

    /**
     * Reository name.
     */
    private final String rname;

    /**
     * Cooldown service.
     */
    private final CooldownService cooldown;

    /**
     * Cooldown inspector.
     */
    private final CooldownInspector inspector;

    /**
     * Repository type cooldown rows and the 403 factory are keyed by.
     */
    private final String rtype;

    /**
     * Upstream URL for metrics.
     */
    private final String upstreamUrl;

    /**
     * Optional storage for cache-first lookup (offline mode support).
     */
    private final Optional<Storage> storage;

    /**
     * Metadata paths and the age of their stored copy that starts a
     * background refresh: read on every hit, so a change of the global
     * settings or of the repository's own applies at once.
     */
    private final Supplier<MetadataFreshness> metadata;

    /**
     * New files proxy slice.
     * @param clients HTTP clients
     * @param remote Remote URI
     */
    public FileProxySlice(final ClientSlices clients, final URI remote) {
        this(new UriClientSlice(clients, remote), Cache.NOP, Optional.empty(), FilesSlice.ANY_REPO,
            com.auto1.pantera.cooldown.impl.NoopCooldownService.INSTANCE, "unknown", Optional.empty());
    }

    /**
     * New files proxy slice.
     * @param clients HTTP clients
     * @param remote Remote URI
     * @param auth Authenticator
     * @param asto Cache storage
     */
    public FileProxySlice(final ClientSlices clients, final URI remote,
        final Authenticator auth, final Storage asto) {
        this(
            new AuthClientSlice(new UriClientSlice(clients, remote), auth),
            new StreamThroughCache(asto), Optional.empty(), FilesSlice.ANY_REPO,
            com.auto1.pantera.cooldown.impl.NoopCooldownService.INSTANCE, remote.toString(), Optional.of(asto)
        );
    }

    /**
     * New files proxy slice.
     * @param clients HTTP clients
     * @param remote Remote URI
     * @param asto Cache storage
     * @param events Artifact events
     * @param rname Repository name
     */
    public FileProxySlice(final ClientSlices clients, final URI remote, final Storage asto,
        final Queue<ArtifactEvent> events, final String rname) {
        this(
            new AuthClientSlice(new UriClientSlice(clients, remote), Authenticator.ANONYMOUS),
            new StreamThroughCache(asto), Optional.of(events), rname,
            com.auto1.pantera.cooldown.impl.NoopCooldownService.INSTANCE, remote.toString(), Optional.of(asto)
        );
    }

    /**
     * @param remote Remote slice
     * @param cache Cache
     */
    FileProxySlice(final Slice remote, final Cache cache) {
        this(remote, cache, Optional.empty(), FilesSlice.ANY_REPO,
            com.auto1.pantera.cooldown.impl.NoopCooldownService.INSTANCE, "unknown", Optional.empty());
    }

    /**
     * @param remote Remote slice
     * @param cache Cache
     * @param events Artifact events
     * @param rname Repository name
     * @param cooldown Cooldown service
     */
    public FileProxySlice(
        final Slice remote, final Cache cache,
        final Optional<Queue<ArtifactEvent>> events, final String rname,
        final CooldownService cooldown
    ) {
        this(remote, cache, events, rname, cooldown, "unknown", Optional.empty());
    }

    /**
     * Full constructor with upstream URL for metrics.
     * @param remote Remote slice
     * @param cache Cache
     * @param events Artifact events
     * @param rname Repository name
     * @param cooldown Cooldown service
     * @param upstreamUrl Upstream URL for metrics
     */
    public FileProxySlice(
        final Slice remote, final Cache cache,
        final Optional<Queue<ArtifactEvent>> events, final String rname,
        final CooldownService cooldown, final String upstreamUrl
    ) {
        this(remote, cache, events, rname, cooldown, upstreamUrl, Optional.empty());
    }

    /**
     * Full constructor with upstream URL and storage for cache-first lookup.
     * @param remote Remote slice
     * @param cache Cache
     * @param events Artifact events
     * @param rname Repository name
     * @param cooldown Cooldown service
     * @param upstreamUrl Upstream URL for metrics
     * @param storage Optional storage for cache-first lookup
     */
    public FileProxySlice(
        final Slice remote, final Cache cache,
        final Optional<Queue<ArtifactEvent>> events, final String rname,
        final CooldownService cooldown, final String upstreamUrl,
        final Optional<Storage> storage
    ) {
        this(remote, cache, events, rname, "file-proxy", cooldown, upstreamUrl, storage);
    }

    /**
     * Full constructor honouring the slice's configured repository type
     * for cooldown lookups. Other ctors default {@code rtype} to
     * {@code "file-proxy"} since that is the only repository type
     * {@code RepositorySlices} routes through this slice.
     *
     * @param remote Remote slice
     * @param cache Cache
     * @param events Artifact events
     * @param rname Repository name
     * @param rtype Repository type (matches {@code cfg.type()})
     * @param cooldown Cooldown service
     * @param upstreamUrl Upstream URL for metrics
     * @param storage Optional storage for cache-first lookup
     */
    public FileProxySlice(
        final Slice remote, final Cache cache,
        final Optional<Queue<ArtifactEvent>> events, final String rname,
        final String rtype,
        final CooldownService cooldown, final String upstreamUrl,
        final Optional<Storage> storage
    ) {
        this(
            remote, cache, events, rname, rtype, cooldown, upstreamUrl, storage,
            FileProxyMetadataSettingsRegistry::active
        );
    }

    /**
     * Full constructor with the metadata rule of the repository.
     *
     * @param remote Remote slice
     * @param cache Cache
     * @param events Artifact events
     * @param rname Repository name
     * @param rtype Repository type (matches {@code cfg.type()})
     * @param cooldown Cooldown service
     * @param upstreamUrl Upstream URL for metrics
     * @param storage Optional storage for cache-first lookup
     * @param metadata Metadata paths and period, read on every request
     */
    public FileProxySlice(
        final Slice remote, final Cache cache,
        final Optional<Queue<ArtifactEvent>> events, final String rname,
        final String rtype,
        final CooldownService cooldown, final String upstreamUrl,
        final Optional<Storage> storage, final Supplier<MetadataFreshness> metadata
    ) {
        this.remote = remote;
        this.cache = cache;
        this.events = events;
        this.rname = rname;
        this.cooldown = cooldown;
        this.rtype = rtype;
        // The upstream Last-Modified is the only source of a file's age;
        // the registry stays as fallback for dates recorded elsewhere.
        this.inspector = new FileProxyCooldownInspector(
            remote, new RegistryBackedInspector(rtype, PublishDateRegistries.instance())
        );
        this.upstreamUrl = upstreamUrl;
        this.storage = storage;
        this.metadata = metadata;
    }

    @Override
    public CompletableFuture<Response> response(
        RequestLine line, Headers rqheaders, Content pub
    ) {
        // A listing shows the cache. Without storage there is no cache to
        // show: the listing is the upstream's, passed through and stored
        // nowhere, as in 2.2.20.
        if (this.storage.isPresent() && FileProxySlice.listing(line.uri().getPath())) {
            return this.listing(line, rqheaders, pub);
        }
        final AtomicReference<Headers> rshdr = new AtomicReference<>();
        final KeyFromPath key = new KeyFromPath(line.uri().getPath());
        final String artifact = line.uri().getPath();
        final String user = new Login(rqheaders).getValue();
        if (FileProxySlice.isCacheOnly(rqheaders)) {
            return this.cacheOnly(key);
        }
        // CRITICAL FIX: Check cache FIRST before any network calls (cooldown/inspector)
        // This ensures offline mode works - serve cached content even when upstream is down
        return this.checkCacheFirst(line, key, artifact, user, rshdr, rqheaders);
    }

    /**
     * Whether a path is a directory listing: it ends with a slash, the root
     * {@code /} included.
     *
     * @param path Request path
     * @return True for a listing
     */
    static boolean listing(final String path) {
        return path.endsWith("/");
    }

    /**
     * A listing shows what the cache holds and never asks the upstream: a
     * client gets the listing of the storage that its {@code Accept} asks
     * for ({@code application/json}: a JSON array of keys, otherwise plain
     * text, see {@link ListingAccept}); a browser gets 404, so that the
     * wrapping browse slice renders its HTML index of the same storage.
     *
     * @param line Request line
     * @param headers Request headers
     * @param body Request body
     * @return Response future
     */
    private CompletableFuture<Response> listing(
        final RequestLine line, final Headers headers, final Content body
    ) {
        final CompletableFuture<Response> res;
        switch (ListingAccept.of(headers)) {
            case JSON:
                res = this.storage.orElseThrow()
                    .list(new KeyFromPath(line.uri().getPath()))
                    .thenApply(
                        keys -> ResponseBuilder.ok()
                            .header(ContentType.mime("application/json"))
                            .body(
                                BlobListFormat.Standard.JSON.apply(keys)
                                    .getBytes(StandardCharsets.UTF_8)
                            )
                            .build()
                    );
                break;
            case HTML:
                res = CompletableFuture.completedFuture(ResponseBuilder.notFound().build());
                break;
            default:
                res = new PlainDirectorySlice(this.storage.orElseThrow())
                    .response(line, Headers.EMPTY, body);
                break;
        }
        return res;
    }

    /**
     * Remove the stored files that stop a key from being stored: a stored
     * parent of the key, at {@code a} or {@code a/b} for {@code a/b/c}, is a
     * file where a directory is needed (a listing of the upstream that an
     * earlier version stored as a file). A directory is never removed: only
     * a key that {@code exists} as a file is.
     *
     * @param key Key about to be stored
     * @return Completion, also when a removal failed
     */
    private CompletableFuture<Void> removeBlockingParents(final Key key) {
        CompletableFuture<Void> res = CompletableFuture.completedFuture(null);
        if (this.storage.isEmpty()) {
            return res;
        }
        final Storage asto = this.storage.get();
        final java.util.List<String> parts = key.parts();
        for (int end = 1; end < parts.size(); end += 1) {
            final Key parent = new Key.From(parts.subList(0, end));
            res = res.thenCompose(
                nothing -> asto.exists(parent).thenCompose(
                    file -> {
                        final CompletableFuture<Void> done;
                        if (file) {
                            done = asto.delete(parent).thenRun(
                                () -> this.logRemoved(parent, key)
                            );
                        } else {
                            done = CompletableFuture.completedFuture(null);
                        }
                        return done;
                    }
                )
            ).exceptionally(
                err -> {
                    EcsLogger.warn("com.auto1.pantera.files")
                        .message("Stored file blocking a directory could not be removed")
                        .eventCategory("file")
                        .eventAction("file_proxy_listing_removed")
                        .eventOutcome("failure")
                        .field("file.path", parent.string())
                        .field("repository.name", this.rname)
                        .field("log.source", "application")
                        .error(err)
                        .log();
                    return null;
                }
            );
        }
        return res;
    }

    private void logRemoved(final Key parent, final Key key) {
        EcsLogger.warn("com.auto1.pantera.files")
            .message(
                String.format(
                    "Stored file removed, it blocked the directory of %s", key.string()
                )
            )
            .eventCategory("file")
            .eventAction("file_proxy_listing_removed")
            .eventOutcome("success")
            .field("file.path", parent.string())
            .field("repository.name", this.rname)
            .field("log.source", "application")
            .log();
    }

    /**
     * True when the group resolver probes this (circuit-open) member for a
     * warm-cache hit: the cache-only marker plus the internal-routing header,
     * so an external client cannot force cache-only mode.
     *
     * @param headers Request headers
     * @return Whether the upstream must not be contacted
     */
    private static boolean isCacheOnly(final Headers headers) {
        return !headers.find(BaseCachedProxySlice.CACHE_ONLY_HEADER).isEmpty()
            && !headers.find(EcsLoggingSlice.INTERNAL_ROUTING_HEADER).isEmpty();
    }

    /**
     * Cache-only lookup: serve a stored copy, or answer 404 without any
     * cooldown evaluation or upstream request.
     *
     * @param key Cache key
     * @return Response future
     */
    private CompletableFuture<Response> cacheOnly(final KeyFromPath key) {
        if (this.storage.isEmpty()) {
            return CompletableFuture.completedFuture(ResponseBuilder.notFound().build());
        }
        return this.cached(key).thenApply(
            cached -> cached.<Response>map(content -> ResponseBuilder.ok().body(content).build())
                .orElseGet(() -> ResponseBuilder.notFound().build())
        );
    }

    /**
     * Read the stored copy of a key, never contacting the upstream.
     *
     * @param key Cache key
     * @return Stored content, empty on a miss
     */
    private CompletableFuture<Optional<? extends Content>> cached(final KeyFromPath key) {
        return new FromStorageCache(this.storage.orElseThrow())
            .load(key, Remote.EMPTY, CacheControl.Standard.ALWAYS)
            .toCompletableFuture();
    }

    /**
     * Check cache first before evaluating cooldown. This ensures offline mode works -
     * cached content is served even when upstream/network is unavailable.
     *
     * @param line Request line
     * @param key Cache key
     * @param artifact Artifact path
     * @param user User name
     * @param rshdr Response headers reference
     * @return Response future
     */
    private CompletableFuture<Response> checkCacheFirst(
        final RequestLine line,
        final KeyFromPath key,
        final String artifact,
        final String user,
        final AtomicReference<Headers> rshdr,
        final Headers headers
    ) {
        // If no storage is configured, skip cache-first check and go directly to cooldown
        if (this.storage.isEmpty()) {
            return this.evaluateCooldownAndFetch(line, key, artifact, user, rshdr, headers);
        }
        // Check storage cache FIRST before any network calls
        // Use FromStorageCache pattern: check storage directly, serve if present
        return this.cached(key)
            .thenCompose(cached -> {
                if (cached.isPresent()) {
                    // Cache HIT - serve immediately without any network calls.
                    // A stale metadata file starts a refresh that nobody waits for.
                    this.refreshWhenStale(cached.get(), line, key, user, headers);
                    return CompletableFuture.completedFuture(
                        ResponseBuilder.ok()
                            .body(cached.get())
                            .build()
                    );
                }
                // Cache MISS - now we need network, evaluate cooldown first
                return this.evaluateCooldownAndFetch(line, key, artifact, user, rshdr, headers);
            }).toCompletableFuture();
    }

    /**
     * The version a file of a file-proxy is known by to cooldown: its file
     * name, the last segment of the path. Its block is stored, listed,
     * refused and audited as the path with this version. Before 2.2.21 it
     * was the placeholder {@code latest}.
     *
     * @param path Path of the file as requested, with its leading slash
     * @return File name, or the path when it has none
     */
    public static String cooldownVersion(final String path) {
        final String name = path.substring(path.lastIndexOf('/') + 1);
        final String res;
        if (name.isEmpty()) {
            res = path;
        } else {
            res = name;
        }
        return res;
    }

    /**
     * Evaluate cooldown (if applicable) then fetch from upstream.
     * Only called when cache miss - requires network access.
     *
     * @param line Request line
     * @param key Cache key
     * @param artifact Artifact path
     * @param user User name
     * @param rshdr Response headers reference
     * @return Response future
     */
    private CompletableFuture<Response> evaluateCooldownAndFetch(
        final RequestLine line,
        final KeyFromPath key,
        final String artifact,
        final String user,
        final AtomicReference<Headers> rshdr,
        final Headers headers
    ) {
        final CooldownRequest request = new CooldownRequest(
            this.rtype,
            this.rname,
            artifact,
            FileProxySlice.cooldownVersion(artifact),
            user,
            java.time.Instant.now()
        );

        // Metadata is not held by cooldown: the upstream's Last-Modified of
        // such a file moves with every release. The files it lists are
        // checked when they are downloaded.
        final CompletableFuture<CooldownResult> verdict;
        if (this.metadata.get().isMetadata(key.string())) {
            verdict = CompletableFuture.completedFuture(CooldownResult.allowed());
        } else {
            verdict = this.cooldown.evaluate(request, this.inspector);
        }
        return verdict
            .thenCompose(result -> {
                if (result.blocked()) {
                    return java.util.concurrent.CompletableFuture.completedFuture(
                        CooldownResponseRegistry.instance()
                            .getOrThrow(this.rtype)
                            .forbidden(result.block().orElseThrow())
                    );
                }
                if (CooldownVerdicts.refusesDownload(result, false)) {
                    return CompletableFuture.completedFuture(
                        CooldownVerdicts.unavailable(request, headers)
                    );
                }
                final long startTime = System.currentTimeMillis();
                // What the upstream said when it gave no content: the answer
                // for the client. Only the upstream's own 404 is a 404; a
                // failure is a 5xx, which no group or cache remembers.
                final com.auto1.pantera.http.cache.UpstreamMiss miss =
                    new com.auto1.pantera.http.cache.UpstreamMiss(
                        "com.auto1.pantera.files", this.rname, artifact, headers
                    );
                final AtomicReference<Response> missed = new AtomicReference<>();
                // A Troubleshoot replay asks what a client would get and must
                // leave the proxy as it found it. The cache stores what its
                // remote gives it, so for a replay it is told that the remote
                // gave nothing: it reads its storage as for a client and has
                // nothing to write. The upstream's body is kept here and
                // handed to the caller as it is.
                // A HEAD miss is forwarded the same way: its answer has no body, and
                // an empty body must never be stored as the file.
                final boolean replay = RequestTrace.instance().traced(headers)
                    || line.method() == RqMethod.HEAD;
                final AtomicReference<Content> unstored = new AtomicReference<>();
                return this.cache.load(key,
                new Remote.WithErrorHandling(
                    () -> this.fetchUpstream(
                        line, key, user, replay, rshdr, missed, unstored, miss, startTime
                    )
                ),
                CacheControl.Standard.ALWAYS
            ).toCompletableFuture()
            .handle((content, throwable) -> {
                    final Content direct = unstored.get();
                    if (direct != null) {
                        // The upstream had the file: the replay gets its
                        // body, as a client does. A cache that asks the
                        // upstream before its storage has answered "nothing"
                        // with the copy it holds, if it holds one. That copy
                        // is read to its end and dropped: a body nobody
                        // subscribes to keeps what it holds.
                        if (throwable == null) {
                            content.ifPresent(FileProxySlice::discard);
                        }
                        return ResponseBuilder.ok()
                            .headers(rshdr.get())
                            .body(direct)
                            .build();
                    }
                    if (throwable == null && content.isPresent()) {
                        // A cache hit completes without contacting the upstream, so no
                        // upstream headers were captured: serve with the body's own.
                        final Headers upstream = rshdr.get();
                        return ResponseBuilder.ok()
                            .headers(upstream == null ? Headers.EMPTY : upstream)
                            .body(content.get())
                            .build();
                    }
                    final Response answer;
                    if (missed.get() != null) {
                        answer = missed.get();
                    } else if (throwable != null) {
                        answer = miss.failed(throwable, "File fetch through cache failed");
                    } else {
                        answer = ResponseBuilder.notFound().build();
                    }
                    return answer;
                }
            );
            });
    }

    /**
     * Start a background refresh of a stored metadata file whose copy is older
     * than the metadata period. The age is the modification time the storage
     * returned with the bytes being served, so a hit costs no further storage
     * call. A replay starts none: it leaves the proxy as it found it.
     *
     * @param hit Stored copy being served
     * @param line Request line
     * @param key Cache key
     * @param user User name
     * @param headers Request headers
     */
    private void refreshWhenStale(
        final Content hit, final RequestLine line, final KeyFromPath key,
        final String user, final Headers headers
    ) {
        if (RequestTrace.instance().traced(headers)) {
            return;
        }
        final MetadataFreshness rule = this.metadata.get();
        if (rule.isMetadata(key.string()) && rule.stale(hit.lastModified(), Instant.now())) {
            this.refresh(line, key, user);
        }
    }

    /**
     * Fetch a metadata file again and store it, as a miss does (the stored
     * parent files of the key are removed first), one fetch per key at a time
     * and not again for a while after a failure. Nobody waits for it: a failure
     * leaves the stored copy in place and is logged once.
     *
     * @param line Request line
     * @param key Cache key
     * @param user User name
     */
    private void refresh(final RequestLine line, final KeyFromPath key, final String user) {
        final String flight = String.format("%s:%s", this.rname, key.string());
        final Duration pause = this.metadata.get().maxAge().compareTo(FileProxySlice.BACKOFF) < 0
            ? this.metadata.get().maxAge() : FileProxySlice.BACKOFF;
        final Instant failed = FileProxySlice.FAILED.getIfPresent(flight);
        if (failed != null && Duration.between(failed, Instant.now()).compareTo(pause) < 0) {
            return;
        }
        // A refresh always asks with GET: the client's request may be a HEAD,
        // whose answer has no body.
        final RequestLine get = new RequestLine(
            RqMethod.GET, line.uri(), line.version()
        );
        FileProxySlice.REFRESHES.load(
            flight, () -> this.fetchAgain(get, key, user)
        ).whenComplete(
            (done, err) -> {
                if (err == null) {
                    FileProxySlice.FAILED.invalidate(flight);
                    EcsLogger.info("com.auto1.pantera.files")
                        .message("Metadata file refreshed from the upstream")
                        .eventCategory("file")
                        .eventAction("file_proxy_metadata_refresh")
                        .eventOutcome("success")
                        .field("file.path", key.string())
                        .field("repository.name", this.rname)
                        .field("log.source", "application")
                        .log();
                } else {
                    FileProxySlice.FAILED.put(flight, Instant.now());
                    EcsLogger.warn("com.auto1.pantera.files")
                        .message(
                            "Metadata file refresh failed, the stored copy stays: "
                                + err.getMessage()
                        )
                        .eventCategory("file")
                        .eventAction("file_proxy_metadata_refresh")
                        .eventOutcome("failure")
                        .field("file.path", key.string())
                        .field("repository.name", this.rname)
                        .field("log.source", "application")
                        .log();
                }
            }
        );
    }

    /**
     * The fetch of a refresh: the upstream is asked as for a miss (parent
     * cleanup, metrics, artifact event) and the body is saved straight into the
     * storage, streamed and never held in memory. The returned future
     * completes when the save has, so the single-flight slot is held until
     * the copy is durable.
     *
     * @param line Request line (GET)
     * @param key Cache key
     * @param user User name
     * @return Completion; fails when the upstream gave no content or the save failed
     */
    private CompletableFuture<Void> fetchAgain(
        final RequestLine line, final KeyFromPath key, final String user
    ) {
        final long started = System.currentTimeMillis();
        final AtomicReference<Headers> rshdr = new AtomicReference<>();
        final AtomicReference<Response> missed = new AtomicReference<>();
        final AtomicReference<Content> unstored = new AtomicReference<>();
        final UpstreamMiss miss = new UpstreamMiss(
            "com.auto1.pantera.files", this.rname, key.string(), Headers.EMPTY
        );
        return new Remote.WithErrorHandling(
            () -> this.fetchUpstream(
                line, key, user, false, rshdr, missed, unstored, miss, started
            )
        ).get().toCompletableFuture().thenCompose(
            content -> {
                final CompletableFuture<Void> res;
                if (content.isPresent()) {
                    res = this.storage.orElseThrow().save(key, content.get());
                } else {
                    final Response answer = missed.get();
                    res = CompletableFuture.failedFuture(
                        new IllegalStateException(
                            answer == null
                                ? "the upstream gave no content"
                                : "the upstream answered " + answer.status().code()
                        )
                    );
                }
                return res;
            }
        );
    }

    /**
     * Ask the upstream for a key and hand its body to the cache, which stores
     * it: the one place a file is fetched and stored, for a miss a client
     * waits for and for a refresh nobody waits for. A miss that will store
     * frees the key's directory first; a replay stores nothing and keeps the
     * body in {@code unstored}; an answer without content is kept in
     * {@code missed}.
     *
     * @param line Request line
     * @param key Cache key
     * @param user User name
     * @param replay Whether the request is a Troubleshoot replay
     * @param rshdr Receives the upstream's response headers
     * @param missed Receives the answer for the client when there is no content
     * @param unstored Receives the body of a replay
     * @param miss What the upstream said when it gave no content
     * @param startTime When the request started, in milliseconds
     * @return Content to store, empty when there is none
     */
    private CompletableFuture<Optional<? extends Content>> fetchUpstream(
        final RequestLine line, final KeyFromPath key, final String user,
        final boolean replay, final AtomicReference<Headers> rshdr,
        final AtomicReference<Response> missed, final AtomicReference<Content> unstored,
        final UpstreamMiss miss, final long startTime
    ) {
        final CompletableFuture<Optional<? extends Content>> promise = new CompletableFuture<>();
        this.remote.response(line, Headers.EMPTY, Content.EMPTY)
            .thenApply(
                response -> {
                    final long duration = System.currentTimeMillis() - startTime;
                    final CompletableFuture<Void> term = new CompletableFuture<>();
                    rshdr.set(response.headers());

                    if (response.status().success()) {
                        this.recordProxyMetric("success", duration);
                        final java.util.concurrent.atomic.AtomicLong totalSize =
                            new java.util.concurrent.atomic.AtomicLong(0);
                        Flowable<ByteBuffer> raw = Flowable.fromPublisher(response.body());
                        if (!replay && FileProxySlice.declaresBody(response.headers())) {
                            // An empty body where the upstream declared one is
                            // not the file: fail it, so nothing is stored.
                            raw = raw.switchIfEmpty(
                                Flowable.error(
                                    new IllegalStateException(
                                        "the upstream declared a body and sent none"
                                    )
                                )
                            );
                        }
                        final Flowable<ByteBuffer> body = raw
                            .doOnNext(buf -> totalSize.addAndGet(buf.remaining()))
                            .doOnError(term::completeExceptionally)
                            .doOnTerminate(() -> term.complete(null));

                        if (replay) {
                            unstored.set(new Content.From(body));
                            promise.complete(Optional.empty());
                        } else {
                            // A miss that will store: free the key's
                            // directory first, then let the cache save.
                            this.removeBlockingParents(key).whenComplete(
                                (nothing, err) -> promise.complete(
                                    Optional.of(new Content.From(body))
                                )
                            );
                        }

                        if (this.events.isPresent() && !replay) {
                            final String finalArtifact = key.string();
                            term.thenRun(() -> {
                                final long size = totalSize.get();
                                String relative = finalArtifact;
                                // Exclude repo name prefix if present
                                if (this.rname != null && !this.rname.isEmpty()
                                    && relative.startsWith(this.rname + "/")) {
                                    relative =
                                        relative.substring(this.rname.length() + 1);
                                }
                                // Replace folder separators with dots. The real
                                // key is kept as the event's pathPrefix — a dotted
                                // name cannot be reversed into a path.
                                final String aname = relative.replace('/', '.');
                                this.events.get().add(
                                    new ArtifactEvent(
                                        FileProxySlice.REPO_TYPE, this.rname, user,
                                        aname,
                                        RepositoryEvents.detectFileVersion(
                                            FileProxySlice.REPO_TYPE, aname
                                        ),
                                        size, System.currentTimeMillis(), null,
                                        relative
                                    )
                                );
                            });
                        }
                    } else {
                        missed.set(
                            miss.answered(
                                response.status().code(), response.headers()
                            )
                        );
                        // CRITICAL: Consume body to prevent Vert.x request leak
                        response.body().asBytesFuture().whenComplete((ignored, error) -> {
                            final String metricResult = response.status().code() == 404 ? "not_found" :
                                (response.status().code() >= 500 ? "error" : "client_error");
                            this.recordProxyMetric(metricResult, duration);
                            if (response.status().code() >= 500) {
                                this.recordUpstreamErrorMetric(new RuntimeException("HTTP " + response.status().code()));
                            }
                            promise.complete(Optional.empty());
                            term.complete(null);
                        });
                    }
                    return term;
                })
            .exceptionally(error -> {
                final long duration = System.currentTimeMillis() - startTime;
                missed.set(miss.failed(error, "File upstream fetch failed"));
                this.recordProxyMetric("exception", duration);
                this.recordUpstreamErrorMetric(error);
                promise.complete(Optional.empty());
                return null;
            });
        return promise;
    }

    /**
     * Whether response headers declare a body: a {@code Content-Length} above 0.
     *
     * @param headers Response headers
     * @return True when a body is declared
     */
    private static boolean declaresBody(final Headers headers) {
        boolean res = false;
        for (final String value : headers.values("Content-Length")) {
            try {
                res = res || Long.parseLong(value.trim()) > 0L;
            } catch (final NumberFormatException ignored) {
                res = false;
            }
        }
        return res;
    }

    /**
     * Read a body to its end and drop it, without holding it in memory.
     *
     * @param body Body nobody will read
     */
    private static void discard(final Content body) {
        Flowable.fromPublisher(body).subscribe(
            buf -> { },
            err -> { }
        );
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
            EcsLogger.debug("com.auto1.pantera.files")
                .message("Failed to record metric")
                .error(ex)
                .field("log.source", "application")
                .log();
        }
    }
}
