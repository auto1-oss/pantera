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
package com.auto1.pantera.npm.proxy;

import com.auto1.pantera.asto.Storage;
import com.auto1.pantera.asto.rx.RxStorageWrapper;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.client.ClientSlices;
import com.auto1.pantera.http.client.UriClientSlice;
import com.auto1.pantera.http.context.ContextualExecutor;
import com.auto1.pantera.http.context.RequestContext;
import com.auto1.pantera.http.resilience.SingleFlight;
import com.auto1.pantera.asto.rx.RxFuture;
import com.auto1.pantera.npm.proxy.model.NpmAsset;
import com.auto1.pantera.npm.proxy.model.NpmPackage;
import com.auto1.pantera.http.log.EcsLogger;
import io.reactivex.Maybe;
import io.reactivex.Scheduler;
import io.reactivex.schedulers.Schedulers;
import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import com.auto1.pantera.http.resilience.InFlightGuard;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * NPM Proxy.
 * @since 0.1
 */
public class NpmProxy {

    /**
     * Default metadata TTL (10 minutes): how long a stored packument (the
     * version list) is used before the next request refreshes it. The
     * refresh runs in the background, sends the stored ETag
     * ({@code If-None-Match}) and costs a {@code 304} when nothing changed,
     * so a new version is seen within minutes.
     */
    public static final Duration DEFAULT_METADATA_TTL = Duration.ofMinutes(10);

    /**
     * The storage.
     */
    private final NpmProxyStorage storage;

    /**
     * Remote repository client.
     */
    private final NpmRemote remote;

    /**
     * Metadata TTL - how long before cached metadata is considered stale.
     */
    private final Duration metadataTtl;

    /**
     * Age past which an in-flight background refresh is considered
     * abandoned (hung upstream connection, dropped subscription) and its
     * dedup entry may be taken over by the next request. Before 2.2.7 a
     * refresh that never reached a terminal event pinned its package in
     * the dedup set until restart — every later refresh was silently
     * skipped and the packument was served stale forever with no log
     * trace.
     */
    private static final Duration REFRESH_STUCK_AGE = Duration.ofMinutes(10);

    /**
     * Metadata TTL of a {@link Replay}: nothing it reads is stale, so it
     * starts no background refresh. A refresh writes to the storage.
     */
    private static final Duration NEVER_STALE = ChronoUnit.FOREVER.getDuration();

    /**
     * Packages currently being refreshed in background (stale-while-revalidate).
     * Prevents duplicate refresh operations for the same package; entries
     * older than {@link #REFRESH_STUCK_AGE} are treated as abandoned.
     */
    private final InFlightGuard refreshing;

    /**
     * Contextualised RxJava scheduler for background refresh.
     * Propagates ThreadContext (ECS fields) and APM span automatically,
     * replacing the per-call MDC capture/restore pattern.
     */
    private final Scheduler backgroundScheduler;

    /**
     * Optional cache-write hook fired after a successful asset save (cache miss
     * → upstream fetch → persist to storage). Receives the asset path so the
     * consumer can materialise the freshly-saved bytes (typically into a temp
     * file) and fire a {@link com.auto1.pantera.http.cache.CacheWriteEvent}.
     *
     * <p>Default is a no-op so existing constructors and tests stay unchanged.
     * Production wiring (see {@code NpmProxyAdapter}) installs a consumer that
     * bridges to {@link com.auto1.pantera.http.cache.CacheWriteCallbackRegistry}
     * for prefetch dispatch — mirrors the path
     * {@code BaseCachedProxySlice} / {@code ProxyCacheWriter} use for the other
     * proxy adapters.
     *
     * <p>Hook is invoked synchronously after {@code storage.save} completes,
     * before the asset is reloaded for the response. Throws are swallowed by
     * the consumer per the {@code CacheWriteEvent} contract — never on the
     * serve path.</p>
     */
    private final Consumer<String> cacheWriteHook;

    /**
     * Optional packument-write hook fired after a successful packument save
     * — a genuine cache-miss fetch ({@code remotePackageAndSave}) or a
     * conditional stale-while-revalidate refresh whose ETag came back
     * changed ({@code conditionalRefresh}). NOT fired on a 304 (unchanged)
     * refresh, which only touches the refresh timestamp. Receives the
     * package name.
     *
     * <p>Originally added for Phase 13 speculative packument prefetch
     * (deleted in M2, see {@code NpmProxyAdapter}); production wiring now
     * uses it to invalidate the cooldown {@code FilteredMetadataCache}
     * envelope for the package (WS5.2, 2.3.0) — a background refresh that
     * pulls a changed upstream packument must drop any envelope filtered
     * from the stale bytes, or a newly-published version stays invisible
     * behind the envelope's own TTL (up to 24h) on top of the packument
     * TTL. The hook surface stays generic (just the package name) so any
     * future consumer — prefetch or otherwise — can reuse it without
     * another constructor change.</p>
     *
     * <p>Default is a no-op so existing constructors and tests stay
     * unchanged.</p>
     */
    private final Consumer<String> packumentWriteHook;

    /**
     * Phase 11.5 — fine-grained sub-phase recorder for the cold-cache asset
     * path (cache_check / upstream_fetch_and_save / save / reload). Receives
     * (phase name, durationNs). Default = no-op so existing constructors and
     * tests stay unchanged. Production wiring (see {@code NpmProxyAdapter})
     * installs a consumer that bridges to
     * {@link com.auto1.pantera.metrics.MicrometerMetrics#recordProxyPhaseDuration}.
     *
     * <p>Phase 11.5 instrumentation only — no behaviour change.
     */
    private final BiConsumer<String, Long> phaseRecorder;

    /**
     * Versions and release dates of the packuments, for judging the download
     * of a tarball that is not cached ({@link #listing}).
     */
    private final PackumentDating dating;

    /**
     * Packument read-ahead.
     */
    private final ReadAhead ahead;

    /**
     * Packument fetches in flight, by package: one upstream fetch per
     * package at a time, shared by client requests and read-ahead.
     */
    private final SingleFlight<String, ReadAhead.Outcome> fetching;

    /**
     * Ctor.
     * @param remote Uri remote
     * @param storage Adapter storage
     * @param client Client slices
     */
    public NpmProxy(final URI remote, final Storage storage, final ClientSlices client) {
        this(
            new RxNpmProxyStorage(new RxStorageWrapper(storage)),
            new HttpNpmRemote(new UriClientSlice(client, remote)),
            DEFAULT_METADATA_TTL
        );
    }

    /**
     * Ctor.
     * @param storage Adapter storage
     * @param client Client slice
     */
    public NpmProxy(final Storage storage, final Slice client) {
        this(
            new RxNpmProxyStorage(new RxStorageWrapper(storage)),
            new HttpNpmRemote(client),
            DEFAULT_METADATA_TTL
        );
    }

    /**
     * Ctor with configurable metadata TTL.
     * @param storage Adapter storage
     * @param client Client slice
     * @param metadataTtl Metadata TTL duration
     */
    public NpmProxy(final Storage storage, final Slice client, final Duration metadataTtl) {
        this(
            new RxNpmProxyStorage(new RxStorageWrapper(storage)),
            new HttpNpmRemote(client),
            metadataTtl
        );
    }

    /**
     * Ctor with cache-write hook.
     *
     * <p>Used by production wiring to fire {@code CacheWriteEvent} after each
     * successful asset save so the speculative-prefetch dispatcher can warm
     * the cache for direct dependencies. The hook receives the asset path
     * (e.g. {@code @scope/pkg/-/pkg-1.2.3.tgz}) immediately after
     * {@code storage.save(asset)} completes and is responsible for
     * materialising the bytes + invoking the registry callback.</p>
     *
     * @param storage Adapter storage
     * @param client Client slice
     * @param metadataTtl Metadata TTL duration
     * @param cacheWriteHook Post-save hook invoked with the asset path on
     *                       cache-miss writes; null treated as no-op
     */
    public NpmProxy(
        final Storage storage,
        final Slice client,
        final Duration metadataTtl,
        final Consumer<String> cacheWriteHook
    ) {
        this(
            new RxNpmProxyStorage(new RxStorageWrapper(storage)),
            new HttpNpmRemote(client),
            metadataTtl,
            cacheWriteHook,
            null,
            null
        );
    }

    /**
     * Production ctor with phase recorder (Phase 11.5).
     *
     * <p>Wires fine-grained sub-phase timers for the cold-cache asset path
     * (cache_check / upstream_fetch_and_save / save / reload) into the
     * supplied {@code BiConsumer<phase, durationNs>}. Used by
     * {@code NpmProxyAdapter} to bridge into
     * {@link com.auto1.pantera.metrics.MicrometerMetrics#recordProxyPhaseDuration}
     * tagged by repository name.
     *
     * @param storage Adapter storage
     * @param client Client slice
     * @param metadataTtl Metadata TTL duration
     * @param cacheWriteHook Post-save hook on cache-miss writes; null treated as no-op
     * @param phaseRecorder Sub-phase timer recorder; null treated as no-op
     */
    public NpmProxy(
        final Storage storage,
        final Slice client,
        final Duration metadataTtl,
        final Consumer<String> cacheWriteHook,
        final BiConsumer<String, Long> phaseRecorder
    ) {
        this(
            new RxNpmProxyStorage(new RxStorageWrapper(storage), phaseRecorder),
            new HttpNpmRemote(client),
            metadataTtl,
            cacheWriteHook,
            null,
            phaseRecorder
        );
    }

    /**
     * Production ctor with packument write hook (Phase 13).
     *
     * <p>Adds a packument-write hook fired after a successful packument
     * save so the prefetch dispatcher can parse the packument JSON and
     * issue speculative packument GETs for direct deps. See
     * {@link #packumentWriteHook} for rationale.</p>
     *
     * @param storage Adapter storage
     * @param client Client slice
     * @param metadataTtl Metadata TTL duration
     * @param cacheWriteHook Post-save hook on cache-miss tarball writes; null treated as no-op
     * @param packumentWriteHook Post-save hook on packument writes; null treated as no-op
     * @param phaseRecorder Sub-phase timer recorder; null treated as no-op
     */
    public NpmProxy(
        final Storage storage,
        final Slice client,
        final Duration metadataTtl,
        final Consumer<String> cacheWriteHook,
        final Consumer<String> packumentWriteHook,
        final BiConsumer<String, Long> phaseRecorder
    ) {
        this(
            storage, client, metadataTtl, cacheWriteHook, packumentWriteHook, phaseRecorder,
            ReadAhead.Settings.OFF
        );
    }

    /**
     * Ctor with packument read-ahead ({@link ReadAhead}).
     *
     * @param storage Adapter storage
     * @param client Client slice
     * @param metadataTtl Metadata TTL duration
     * @param cacheWriteHook Post-save hook on cache-miss tarball writes; null treated as no-op
     * @param packumentWriteHook Post-save hook on packument writes; null treated as no-op
     * @param phaseRecorder Sub-phase timer recorder; null treated as no-op
     * @param readAhead Read-ahead settings
     * @checkstyle ParameterNumberCheck (10 lines)
     */
    public NpmProxy(
        final Storage storage,
        final Slice client,
        final Duration metadataTtl,
        final Consumer<String> cacheWriteHook,
        final Consumer<String> packumentWriteHook,
        final BiConsumer<String, Long> phaseRecorder,
        final ReadAhead.Settings readAhead
    ) {
        this(
            new RxNpmProxyStorage(new RxStorageWrapper(storage), phaseRecorder),
            new HttpNpmRemote(client),
            metadataTtl,
            cacheWriteHook,
            packumentWriteHook,
            phaseRecorder,
            readAhead
        );
    }

    /**
     * Default-scoped ctor (for tests).
     * @param storage NPM storage
     * @param remote Remote repository client
     */
    NpmProxy(final NpmProxyStorage storage, final NpmRemote remote) {
        this(storage, remote, DEFAULT_METADATA_TTL, null, null, null);
    }

    /**
     * Default-scoped ctor with TTL (for tests).
     * @param storage NPM storage
     * @param remote Remote repository client
     * @param metadataTtl Metadata TTL duration
     */
    NpmProxy(final NpmProxyStorage storage, final NpmRemote remote, final Duration metadataTtl) {
        this(storage, remote, metadataTtl, null, null, null);
    }

    /**
     * Default-scoped ctor with TTL and cache-write hook (for tests + wiring).
     * @param storage NPM storage
     * @param remote Remote repository client
     * @param metadataTtl Metadata TTL duration
     * @param cacheWriteHook Post-save hook on cache-miss writes; null treated as no-op
     */
    NpmProxy(
        final NpmProxyStorage storage,
        final NpmRemote remote,
        final Duration metadataTtl,
        final Consumer<String> cacheWriteHook
    ) {
        this(storage, remote, metadataTtl, cacheWriteHook, null, null);
    }

    /**
     * Default-scoped ctor with TTL, cache-write hook, and phase recorder.
     * Phase 11.5 fine-grained sub-phase profiling. Packument hook left null.
     *
     * @param storage NPM storage
     * @param remote Remote repository client
     * @param metadataTtl Metadata TTL duration
     * @param cacheWriteHook Post-save hook on cache-miss writes; null treated as no-op
     * @param phaseRecorder (phase, durationNs) recorder; null treated as no-op
     */
    NpmProxy(
        final NpmProxyStorage storage,
        final NpmRemote remote,
        final Duration metadataTtl,
        final Consumer<String> cacheWriteHook,
        final BiConsumer<String, Long> phaseRecorder
    ) {
        this(storage, remote, metadataTtl, cacheWriteHook, null, phaseRecorder);
    }

    /**
     * Default-scoped ctor with TTL, cache-write hook, packument-write hook,
     * and phase recorder. Phase 13 — speculative packument prefetch.
     *
     * @param storage NPM storage
     * @param remote Remote repository client
     * @param metadataTtl Metadata TTL duration
     * @param cacheWriteHook Post-save hook on cache-miss tarball writes; null treated as no-op
     * @param packumentWriteHook Post-save hook on packument writes; null treated as no-op
     * @param phaseRecorder (phase, durationNs) recorder; null treated as no-op
     */
    NpmProxy(
        final NpmProxyStorage storage,
        final NpmRemote remote,
        final Duration metadataTtl,
        final Consumer<String> cacheWriteHook,
        final Consumer<String> packumentWriteHook,
        final BiConsumer<String, Long> phaseRecorder
    ) {
        this(
            storage, remote, metadataTtl, cacheWriteHook, packumentWriteHook, phaseRecorder,
            ReadAhead.Settings.OFF
        );
    }

    /**
     * Default-scoped ctor with every hook and the read-ahead settings.
     *
     * @param storage NPM storage
     * @param remote Remote repository client
     * @param metadataTtl Metadata TTL duration
     * @param cacheWriteHook Post-save hook on cache-miss tarball writes; null treated as no-op
     * @param packumentWriteHook Post-save hook on packument writes; null treated as no-op
     * @param phaseRecorder (phase, durationNs) recorder; null treated as no-op
     * @param readAhead Read-ahead settings
     * @checkstyle ParameterNumberCheck (10 lines)
     */
    NpmProxy(
        final NpmProxyStorage storage,
        final NpmRemote remote,
        final Duration metadataTtl,
        final Consumer<String> cacheWriteHook,
        final Consumer<String> packumentWriteHook,
        final BiConsumer<String, Long> phaseRecorder,
        final ReadAhead.Settings readAhead
    ) {
        this.storage = storage;
        this.remote = remote;
        this.metadataTtl = metadataTtl;
        this.refreshing = new InFlightGuard(REFRESH_STUCK_AGE);
        // Wrap ForkJoinPool.commonPool with ContextualExecutor so background
        // refresh callbacks inherit the caller's ThreadContext (trace.id etc.)
        // and APM span. This replaces the per-call MDC capture/restore.
        final Executor ctxExec = ContextualExecutor.contextualize(ForkJoinPool.commonPool());
        this.backgroundScheduler = Schedulers.from(ctxExec);
        this.cacheWriteHook = cacheWriteHook == null ? path -> { } : cacheWriteHook;
        this.packumentWriteHook = packumentWriteHook == null ? name -> { } : packumentWriteHook;
        this.phaseRecorder = phaseRecorder == null ? (phase, ns) -> { } : phaseRecorder;
        this.dating = new PackumentDating(this::storedPackument, this::refreshForDating);
        this.fetching = new SingleFlight<>(Duration.ofMinutes(5), 10_000, ctxExec);
        this.ahead = new ReadAhead(readAhead, this::prefetch, this::storedPackument);
    }

    /**
     * Packument read-ahead of this proxy.
     *
     * @return Read-ahead; does nothing when switched off
     */
    public ReadAhead readAhead() {
        return this.ahead;
    }

    /**
     * Fetch a packument from upstream and store it, unless it is stored.
     *
     * @param name Package name
     * @return What happened
     */
    CompletableFuture<ReadAhead.Outcome> prefetch(final String name) {
        return this.storage.getPackageMetadata(name)
            .map(meta -> true)
            .toSingle(false)
            .to(hu.akarnokd.rxjava2.interop.SingleInterop.get())
            .toCompletableFuture()
            .thenCompose(
                stored -> {
                    final CompletableFuture<ReadAhead.Outcome> result;
                    if (stored) {
                        result = CompletableFuture.completedFuture(ReadAhead.Outcome.STORED);
                    } else {
                        final AtomicBoolean led = new AtomicBoolean();
                        result = this.fetching.load(
                            name,
                            () -> {
                                led.set(true);
                                return this.fetchAndSave(name, RequestContext.CALLER_TAG_READ_AHEAD);
                            }
                        ).thenApply(
                            outcome -> {
                                final ReadAhead.Outcome own;
                                if (outcome == ReadAhead.Outcome.FETCHED && !led.get()) {
                                    own = ReadAhead.Outcome.STORED;
                                } else {
                                    own = outcome;
                                }
                                return own;
                            }
                        );
                    }
                    return result;
                }
            );
    }

    /**
     * Fetch a packument from upstream and store it, unless it is stored by
     * now: one fetch per package at a time, shared by client requests and
     * read-ahead. The storage is checked again inside the shared fetch, so a
     * request that missed the cache while another fetch was saving does not
     * fetch the package a second time.
     *
     * @param name Package name
     * @return {@code FETCHED}, {@code STORED} or {@code NOT_FOUND}
     */
    private CompletableFuture<ReadAhead.Outcome> fetchOnce(final String name) {
        return this.fetching.load(name, () -> this.fetchAndSave(name, null));
    }

    /**
     * Fetch and store one packument unless it is stored.
     *
     * @param name Package name
     * @param tag Caller tag the upstream request is made with; null keeps
     *  the current one
     * @return {@code FETCHED}, {@code STORED} or {@code NOT_FOUND}
     */
    private CompletableFuture<ReadAhead.Outcome> fetchAndSave(final String name, final String tag) {
        return this.storage.getPackageMetadata(name)
            .map(meta -> ReadAhead.Outcome.STORED)
            .switchIfEmpty(
                Maybe.defer(
                    () -> {
                        final Maybe<NpmPackage> pckg = this.load(name, tag);
                        final Maybe<ReadAhead.Outcome> fetched;
                        if (pckg == null) {
                            fetched = Maybe.empty();
                        } else {
                            fetched = pckg.flatMap(
                                pkg -> this.storage.save(pkg)
                                    .doOnComplete(() -> this.firePackumentWriteHook(pkg.name()))
                                    .andThen(Maybe.just(ReadAhead.Outcome.FETCHED))
                            );
                        }
                        return fetched;
                    }
                )
            )
            .toSingle(ReadAhead.Outcome.NOT_FOUND)
            .to(hu.akarnokd.rxjava2.interop.SingleInterop.get())
            .toCompletableFuture();
    }

    /**
     * Start the upstream request for a packument.
     *
     * @param name Package name
     * @param tag Caller tag of the request; null keeps the current one
     * @return Package; null when the remote has no answer to give
     */
    @SuppressWarnings("PMD.AvoidCatchingGenericException")
    private Maybe<NpmPackage> load(final String name, final String tag) {
        final Maybe<NpmPackage> pckg;
        if (tag == null) {
            pckg = this.remote.loadPackage(name);
        } else {
            try (AutoCloseable bound = RequestContext.bindCallerTag(tag)) { // NOPMD UnusedLocalVariable - 'bound' is the AutoCloseable handle for the try-with-resources block
                pckg = this.remote.loadPackage(name);
            } catch (final Exception ex) {
                return Maybe.error(ex);
            }
        }
        return pckg;
    }

    /**
     * This proxy for one request that must leave the repository as it found
     * it: a Troubleshoot replay
     * ({@link com.auto1.pantera.http.log.RequestTrace}).
     *
     * <p>The replay reads the cache and asks the upstream as this proxy
     * does, so the request gets the answer a client would get. It writes
     * nothing to the storage ({@link NpmProxyStorage#unstored()}), fires
     * neither write hook - nothing was stored, so nothing is announced -
     * and starts no background refresh.</p>
     *
     * @return The proxy to serve the request with; release it when the
     *  answer has been read
     */
    public Replay replay() {
        return new Replay(this.storage.unstored(), this.remote, this.phaseRecorder);
    }

    /**
     * Retrieve package metadata.
     * @param name Package name
     * @return Package metadata (cached or downloaded from remote repository)
     */
    public Maybe<NpmPackage> getPackage(final String name) {
        return this.storage.getPackage(name).flatMap(
            pkg -> this.remotePackage(name).switchIfEmpty(Maybe.just(pkg))
        ).switchIfEmpty(Maybe.defer(() -> this.remotePackage(name)));
    }

    /**
     * Retrieve package metadata only (without loading full content into memory).
     * This is memory-efficient for large packages.
     * Checks TTL and refreshes from remote if stale.
     * @param name Package name
     * @return Package metadata or empty
     */
    public Maybe<NpmPackage.Metadata> getPackageMetadataOnly(final String name) {
        return this.storage.getPackageMetadata(name)
            .flatMap(metadata -> {
                if (this.isStale(metadata.lastRefreshed())) {
                    // Stale-while-revalidate: serve stale immediately,
                    // trigger background refresh for next request
                    this.backgroundRefresh(name);
                }
                return Maybe.just(metadata);
            })
            .switchIfEmpty(Maybe.defer(() -> this.remotePackageMetadataAndSave(name)));
    }

    /**
     * Retrieve package content as reactive stream (without loading into memory).
     * This is memory-efficient for large packages.
     * Checks TTL and refreshes from remote if stale.
     * @param name Package name
     * @return Package content as reactive Content or empty
     */
    public Maybe<com.auto1.pantera.asto.Content> getPackageContentStream(final String name) {
        return this.storage.getPackageMetadata(name)
            .flatMap(metadata -> {
                if (this.isStale(metadata.lastRefreshed())) {
                    // Stale-while-revalidate: serve stale immediately,
                    // trigger background refresh for next request
                    this.backgroundRefresh(name);
                }
                return this.storage.getPackageContent(name);
            })
            .switchIfEmpty(Maybe.defer(() -> {
                // Not in storage - fetch from remote, save, then reload content stream
                return this.coldFetch(name).flatMap(
                    saved -> this.storage.getPackageContent(name)
                );
            }));
    }

    /**
     * Retrieve pre-computed abbreviated package content as reactive stream.
     * MEMORY OPTIMIZATION: This is the most efficient path for npm install requests.
     * Returns pre-computed abbreviated JSON without loading/parsing full metadata.
     * Checks TTL and refreshes from remote if stale.
     * @param name Package name
     * @return Abbreviated package content or empty (fall back to full if not available)
     */
    public Maybe<com.auto1.pantera.asto.Content> getAbbreviatedContentStream(final String name) {
        return this.storage.getPackageMetadata(name)
            .flatMap(metadata -> {
                if (this.isStale(metadata.lastRefreshed())) {
                    // Stale-while-revalidate: serve stale immediately,
                    // trigger background refresh for next request
                    this.backgroundRefresh(name);
                }
                return this.storage.getAbbreviatedContent(name);
            })
            .switchIfEmpty(Maybe.defer(() -> {
                // Not in storage - fetch from remote, save, then get abbreviated
                return this.coldFetch(name).flatMap(
                    saved -> this.storage.getAbbreviatedContent(name)
                );
            }));
    }

    /**
     * Check if abbreviated content is available for a package.
     * @param name Package name
     * @return True if abbreviated is cached
     */
    public Maybe<Boolean> hasAbbreviatedContent(final String name) {
        return this.storage.hasAbbreviatedContent(name);
    }

    /**
     * Check if cached metadata is stale based on TTL.
     * @param lastRefreshed When the metadata was last refreshed
     * @return True if metadata is stale and should be refreshed
     */
    private boolean isStale(final OffsetDateTime lastRefreshed) {
        final Duration age = Duration.between(lastRefreshed, OffsetDateTime.now());
        return age.compareTo(this.metadataTtl) > 0;
    }

    /**
     * Trigger background refresh of a package (stale-while-revalidate pattern).
     * Serves stale content immediately while refreshing in background.
     * Uses an {@link InFlightGuard} to deduplicate in-flight refreshes,
     * with a staleness takeover so a hung refresh cannot pin its package
     * until restart.
     *
     * <p>Uses a {@link ContextualExecutor}-wrapped scheduler so that
     * background callbacks inherit the caller's ThreadContext (trace.id,
     * client.ip) and APM span automatically — no per-call MDC capture needed.
     *
     * @param name Package name
     */
    private void backgroundRefresh(final String name) {
        if (this.refreshing.tryBegin(name)) {
            // Try conditional request first if we have a stored upstream ETag.
            // The backgroundScheduler propagates ThreadContext automatically.
            this.conditionalRefresh(name)
                .subscribeOn(this.backgroundScheduler)
                .doFinally(() -> this.refreshing.end(name))
                .subscribe(
                    saved ->
                        EcsLogger.debug("com.auto1.pantera.npm.proxy")
                            .message("Background refresh completed")
                            .eventCategory("database")
                            .eventAction("stale_while_revalidate")
                            .eventOutcome("success")
                            .field("package.name", name)
                            .field("log.source", "application")
                            .log(),
                    err ->
                        EcsLogger.warn("com.auto1.pantera.npm.proxy")
                            .message("Background refresh failed")
                            .eventCategory("database")
                            .eventAction("stale_while_revalidate")
                            .eventOutcome("failure")
                            .field("package.name", name)
                            .error(err)
                            .field("log.source", "application")
                            .log(),
                    () -> { }
                );
        }
    }

    /**
     * Revalidate a package's cached packument NOW, through the same
     * conditional-refresh path the stale-while-revalidate trigger uses: a
     * changed upstream packument is saved and fires the packument-write hook
     * (dropping the cooldown-filtered envelopes), an unchanged one only
     * re-arms the refresh timestamp, and an upstream failure keeps the
     * cached copy. Admin "refresh package" entry point.
     *
     * @param name Package name
     * @return Future of the outcome: {@code revalidated} (upstream answered
     *  and the cache is current), {@code upstream_gone} (a cached package
     *  now 404s upstream; the cached copy is kept) or {@code not_found}
     *  (neither cached nor available upstream)
     */
    public java.util.concurrent.CompletableFuture<String> revalidate(final String name) {
        final java.util.concurrent.CompletableFuture<String> result =
            new java.util.concurrent.CompletableFuture<>();
        this.conditionalRefresh(name)
            .map(saved -> saved ? "revalidated" : "upstream_gone")
            .subscribeOn(this.backgroundScheduler)
            .subscribe(
                result::complete,
                result::completeExceptionally,
                () -> result.complete("not_found")
            );
        return result;
    }

    /**
     * The versions a package's packument lists and their release dates
     * ({@code time}), for judging the download of a tarball that is not
     * cached before it is fetched. Read from the stored packument; when none
     * is stored, or the stored one does not list the version, the packument
     * is first refreshed from the upstream through {@link #revalidate}'s
     * conditional refresh, which stores it as a client's request would; a
     * stored one that cannot be read is fetched again whole. Concurrent
     * lookups of one package share one read and one refresh.
     *
     * @param name Package name
     * @param version Version whose tarball is asked for
     * @return Versions and release dates; the version is not listed when
     *  neither the stored nor the upstream packument lists it, or the
     *  upstream does not have the package (it answers 404). Fails when the
     *  upstream cannot be asked, or the packument cannot be read after it was.
     */
    public java.util.concurrent.CompletableFuture<ListedVersions> listing(
        final String name, final String version
    ) {
        return this.dating.listing(name, version);
    }

    /**
     * Refresh a package's stored packument from the upstream now, to date a
     * tarball ({@link #listing}): through the conditional refresh of
     * {@link #revalidate}, or, when the stored packument cannot be read, by
     * fetching it whole (a conditional request would be answered
     * {@code 304}). Either stores what the upstream answered and fires the
     * packument-write hook.
     *
     * @param name Package name
     * @param whole Whether to fetch the packument whole
     * @return True when the stored packument is the upstream's, false when
     *  the upstream does not have the package (404); fails when the upstream
     *  cannot be asked
     */
    private java.util.concurrent.CompletableFuture<Boolean> refreshForDating(
        final String name, final boolean whole
    ) {
        final Maybe<Boolean> refresh;
        if (whole) {
            refresh = Maybe.defer(() -> this.remotePackageAndSave(name));
        } else {
            refresh = this.conditionalRefresh(name);
        }
        final java.util.concurrent.CompletableFuture<Boolean> result =
            new java.util.concurrent.CompletableFuture<>();
        refresh.subscribeOn(this.backgroundScheduler)
            .subscribe(
                result::complete,
                err -> {
                    // A conditional request propagates the upstream's 404 as
                    // an error (it is not "not modified"): the package is
                    // gone upstream, which is an answer, not a failure.
                    if (NpmProxy.notFound(err)) {
                        result.complete(false);
                    } else {
                        result.completeExceptionally(err);
                    }
                },
                () -> result.complete(false)
            );
        return result;
    }

    /**
     * Whether a failure is the upstream's 404.
     *
     * @param err Failure
     * @return True when its cause chain holds a 404 answer
     */
    private static boolean notFound(final Throwable err) {
        Throwable cause = err;
        boolean res = false;
        while (cause != null && !res) {
            res = cause instanceof com.auto1.pantera.http.PanteraHttpException http
                && http.status().code() == 404;
            cause = cause.getCause();
        }
        return res;
    }

    /**
     * The stored packument of a package, never asking the upstream: the
     * abbreviated document when one was generated (smaller, with the same
     * {@code time}), else the full one.
     *
     * @param name Package name
     * @return Document; empty when no packument is stored
     */
    private java.util.concurrent.CompletableFuture<java.util.Optional<com.auto1.pantera.asto.Content>>
        storedPackument(final String name) {
        return this.storage.getPackageMetadata(name)
            .flatMap(
                meta -> {
                    final Maybe<com.auto1.pantera.asto.Content> doc;
                    if (meta.abbreviatedHash().isPresent()) {
                        doc = this.storage.getAbbreviatedContent(name);
                    } else {
                        doc = this.storage.getPackageContent(name);
                    }
                    return doc;
                }
            )
            .map(java.util.Optional::of)
            .toSingle(java.util.Optional.empty())
            .to(hu.akarnokd.rxjava2.interop.SingleInterop.get())
            .toCompletableFuture();
    }

    /**
     * Attempt conditional refresh using stored upstream ETag.
     * If upstream returns 304 (not modified), just update the refresh timestamp.
     * Otherwise, do a full refresh.
     * @param name Package name
     * @return Completion signal
     */
    private Maybe<Boolean> conditionalRefresh(final String name) {
        return this.storage.getPackageMetadata(name)
            .flatMap(metadata -> {
                if (metadata.upstreamEtag().isPresent()
                    && this.remote instanceof HttpNpmRemote) {
                    // Try conditional request with If-None-Match
                    return ((HttpNpmRemote) this.remote)
                        .loadPackageConditional(name, metadata.upstreamEtag().get())
                        .flatMap(pkg -> this.storage.save(pkg)
                            // WS5.2: the ETag differed, so upstream genuinely
                            // changed the packument (new version published,
                            // dist-tag moved, ...). Fire the same hook
                            // remotePackageAndSave fires on a full refresh —
                            // without it, this (the common warm-cache SWR
                            // path) silently skipped invalidating any
                            // filtered-metadata envelope cached from the
                            // stale content, hiding the new version behind
                            // the envelope's own TTL.
                            .doOnComplete(() -> {
                                this.firePackumentWriteHook(pkg.name());
                                this.logRefreshOutcome(name, "content_changed");
                            })
                            .andThen(Maybe.just(Boolean.TRUE)))
                        .switchIfEmpty(Maybe.defer(() -> {
                            // 304 Not Modified — just update refresh timestamp.
                            // (An upstream 404 no longer lands here: since
                            // 2.2.7 loadPackageConditional propagates it as an
                            // error, so it cannot masquerade as "not modified"
                            // and re-arm the TTL on stale bytes.)
                            final NpmPackage.Metadata updated = new NpmPackage.Metadata(
                                metadata.lastModified(),
                                OffsetDateTime.now(),
                                metadata.contentHash().orElse(null),
                                metadata.abbreviatedHash().orElse(null),
                                metadata.upstreamEtag().orElse(null)
                            );
                            return this.storage.saveMetadataOnly(name, updated)
                                .doOnComplete(() -> this.logRefreshOutcome(name, "not_modified"))
                                .andThen(Maybe.just(Boolean.TRUE));
                        }));
                }
                // No stored ETag or not HttpNpmRemote — do full refresh. An
                // upstream 404 leaves the timestamp untouched (so the next
                // request retries) and is WARN-logged: a package we HAVE
                // cached vanishing upstream is operationally significant.
                return this.remotePackageAndSave(name)
                    .doOnSuccess(saved -> this.logRefreshOutcome(name, "full_refetch"))
                    .switchIfEmpty(Maybe.fromCallable(() -> {
                        EcsLogger.warn("com.auto1.pantera.npm.proxy")
                            .message("Previously cached packument now 404s upstream — keeping stale cache, will retry")
                            .eventCategory("database")
                            .eventAction("stale_while_revalidate")
                            .eventOutcome("failure")
                            .field("event.reason", "upstream_gone")
                            .field("package.name", name)
                            .field("log.source", "application")
                            .log();
                        return Boolean.FALSE;
                    }));
            })
            .switchIfEmpty(Maybe.defer(() -> this.remotePackageAndSave(name)
                .doOnSuccess(saved -> this.logRefreshOutcome(name, "full_refetch"))));
    }

    /**
     * Log a completed background refresh with its outcome: INFO when the
     * packument was downloaded again ({@code content_changed},
     * {@code full_refetch}), whose absence from the log stream is exactly
     * what made the 2.2.6 stale-metadata incident undiagnosable from ELK;
     * DEBUG for {@code not_modified}, which a package in use gets every
     * metadata-TTL window (10 minutes).
     *
     * @param name Package name
     * @param outcome One of {@code content_changed}, {@code not_modified},
     *  {@code full_refetch}
     */
    private void logRefreshOutcome(final String name, final String outcome) {
        final EcsLogger log;
        if ("not_modified".equals(outcome)) {
            log = EcsLogger.debug("com.auto1.pantera.npm.proxy");
        } else {
            log = EcsLogger.info("com.auto1.pantera.npm.proxy");
        }
        log.message("Packument background refresh: " + outcome)
            .eventCategory("database")
            .eventAction("stale_while_revalidate")
            .eventOutcome("success")
            .field("event.reason", outcome)
            .field("package.name", name)
            .field("log.source", "application")
            .log();
    }

    /**
     * Retrieve asset.
     *
     * <p>On cache miss the asset is fetched from the upstream remote, persisted
     * to storage, and reloaded for the response. Immediately after the save
     * completes (and before the reload) the configured
     * {@link #cacheWriteHook} is fired with the asset path so production
     * wiring can dispatch a {@link com.auto1.pantera.http.cache.CacheWriteEvent}
     * for speculative pre-fetch — symmetric with how
     * {@code BaseCachedProxySlice} fires its own callback after a successful
     * proxy cache write. The hook NEVER blocks the serve path: any throwable
     * is swallowed by the consumer per the registry contract.</p>
     *
     * @param path Asset path
     * @return Asset data (cached or downloaded from remote repository)
     */
    public Maybe<NpmAsset> getAsset(final String path) {
        // Phase 11.5: time each sub-phase of the cold-cache asset path so the
        // 54ms/req asset_total observed in Phase 10.5 can be decomposed.
        // Timers use Maybe.defer / Single.defer so duration reflects actual
        // subscription time (per-request), not assembly time.
        final long checkStartNs = System.nanoTime();
        return this.storage.getAsset(path)
            .doOnEvent((asset, err) -> recordPhase(
                "npm_storage_cache_check", checkStartNs
            ))
            .switchIfEmpty(
                Maybe.defer(() -> {
                    // Phase 12: cache-miss path now uses stream-through so the
                    // client receives bytes AS the upstream delivers them and
                    // the same byte stream is persisted to storage on
                    // completion. Eliminates the legacy save → reload
                    // round-trip (~23 ms/req in Phase 11.5 profiling).
                    final long fetchStartNs = System.nanoTime();
                    return this.remote.loadAsset(path, null)
                        .doOnEvent((asset, err) -> recordPhase(
                            "npm_upstream_fetch_open", fetchStartNs
                        ))
                        .flatMap(asset -> {
                            final long saveStartNs = System.nanoTime();
                            // Wrap the upstream data publisher so the
                            // cache-write hook fires on the SAME completion
                            // signal that commits the stream-through save —
                            // i.e. the client has consumed the full body
                            // (and the buffered copy has been handed to
                            // storage.save). If the client disconnects
                            // mid-stream the hook does NOT fire, mirroring
                            // the legacy save-then-hook semantics where the
                            // hook only fires after a successful save.
                            final NpmAsset hooked = new NpmAsset(
                                asset.path(),
                                io.reactivex.Flowable.fromPublisher(asset.dataPublisher())
                                    .doOnComplete(() -> this.fireCacheWriteHook(path)),
                                asset.meta()
                            );
                            return this.storage.saveStreamThrough(hooked)
                                .doOnEvent((a, err) -> recordPhase(
                                    "npm_storage_save", saveStartNs
                                ));
                        });
                })
            );
    }

    /**
     * Phase 11.5 — emit sub-phase duration via the configured recorder.
     * No-op when recorder is the default (null in ctor).
     *
     * @param phase phase name (e.g. {@code "npm_storage_save"})
     * @param startNs nanoTime captured at phase entry
     */
    private void recordPhase(final String phase, final long startNs) {
        try {
            this.phaseRecorder.accept(phase, System.nanoTime() - startNs);
        } catch (final Exception thrown) {
            // Recorder must never break the serve path.
            EcsLogger.debug("com.auto1.pantera.npm.proxy")
                .message("npm phaseRecorder threw; serve path unaffected phase=" + phase)
                .error(thrown)
                .field("log.source", "application")
                .log();
        }
    }

    /**
     * Fire the cache-write hook with the freshly-saved asset path. Throws are
     * swallowed: a broken consumer must never break the serve path.
     *
     * @param path Asset path that was just saved
     */
    private void fireCacheWriteHook(final String path) {
        try {
            this.cacheWriteHook.accept(path);
        } catch (final Exception thrown) {
            EcsLogger.warn("com.auto1.pantera.npm.proxy")
                .message("npm cacheWriteHook threw; serve path unaffected")
                .eventCategory("process")
                .eventAction("cache_write_hook")
                .eventOutcome("failure")
                .field("url.path", path)
                .error(thrown)
                .field("log.source", "application")
                .log();
        }
    }

    /**
     * CompletionStage-based boundary adapter for {@link #getAsset(String)}.
     * Converts the internal RxJava {@code Maybe<NpmAsset>} to
     * {@code CompletableFuture<Optional<NpmAsset>>} so callers on hot paths
     * (e.g. {@code DownloadAssetSlice}) can stay in the CompletionStage world
     * without importing RxJava types.
     *
     * @param path Asset path
     * @return Future containing the asset, or empty if not found
     */
    public java.util.concurrent.CompletableFuture<java.util.Optional<NpmAsset>> getAssetAsync(
        final String path
    ) {
        return this.getAsset(path)
            .map(java.util.Optional::of)
            .toSingle(java.util.Optional.empty())
            .to(hu.akarnokd.rxjava2.interop.SingleInterop.get())
            .toCompletableFuture();
    }

    /**
     * Pure storage existence check — unlike {@link #getAssetAsync(String)},
     * this never falls through to an upstream fetch on miss. Needed by
     * callers that must know whether an asset was already cached BEFORE
     * deciding whether to evaluate cooldown / enqueue a publish event.
     * {@link #getAsset(String)}'s combined check-then-fetch-on-miss Maybe
     * always resolves present for anything that exists upstream, so its
     * result alone cannot distinguish "served from cache" from "just
     * fetched" — the distinction this method exists to provide.
     *
     * @param path Asset path
     * @return Future resolving {@code true} iff the asset is already in storage
     */
    public java.util.concurrent.CompletableFuture<Boolean> hasAssetInStorageAsync(
        final String path
    ) {
        return this.storage.getAsset(path)
            .map(asset -> Boolean.TRUE)
            .toSingle(Boolean.FALSE)
            .to(hu.akarnokd.rxjava2.interop.SingleInterop.get())
            .toCompletableFuture();
    }

    /**
     * Close NPM Proxy adapter and underlying remote client.
     * @throws IOException when underlying remote client fails to close
     */
    public void close() throws IOException {
        this.remote.close();
    }

    /**
     * Access underlying remote client.
     * @return Remote client
     */
    public NpmRemote remoteClient() {
        return this.remote;
    }

    /**
     * Get package from remote repository and save it to storage.
     * @param name Package name
     * @return Npm Package
     */
    private Maybe<NpmPackage> remotePackage(final String name) {
        final Maybe<NpmPackage> res;
        final Maybe<NpmPackage> pckg = this.remote.loadPackage(name);
        if (pckg == null) {
            res = Maybe.empty();
        } else {
            res = pckg.flatMap(
                pkg -> this.storage.save(pkg)
                    .doOnComplete(() -> this.firePackumentWriteHook(pkg.name()))
                    .andThen(Maybe.just(pkg))
            );
        }
        return res;
    }

    /**
     * Get package from remote repository, save it to storage, and return a
     * completion signal.
     *
     * <p>Does not return the {@link NpmPackage} instance itself to avoid
     * keeping large package contents in memory; callers should reload from
     * storage using a streaming API.</p>
     *
     * @param name Package name
     * @return Completion signal (true if saved, empty if not found)
     */
    private Maybe<Boolean> remotePackageAndSave(final String name) {
        final Maybe<NpmPackage> pckg = this.remote.loadPackage(name);
        if (pckg == null) {
            return Maybe.empty();
        }
        return pckg.flatMap(
            pkg -> this.storage.save(pkg)
                .doOnComplete(() -> this.firePackumentWriteHook(pkg.name()))
                .andThen(Maybe.just(Boolean.TRUE))
        );
    }

    /**
     * Fetch a packument that is not stored, sharing the fetch with every
     * other client request and read-ahead for the package
     * ({@link #fetchOnce}). A refresh of a stored packument does not come
     * here: it fetches whatever is stored ({@link #remotePackageAndSave}).
     *
     * @param name Package name
     * @return True when it is stored; empty when upstream has no such package
     */
    private Maybe<Boolean> coldFetch(final String name) {
        return RxFuture.maybe(this.fetchOnce(name)).flatMap(
            outcome -> {
                final Maybe<Boolean> saved;
                if (outcome == ReadAhead.Outcome.NOT_FOUND) {
                    saved = Maybe.empty();
                } else {
                    saved = Maybe.just(Boolean.TRUE);
                }
                return saved;
            }
        );
    }

    /**
     * Get package from remote repository, save it to storage, and return
     * metadata only.
     *
     * <p>Used by {@link #getPackageMetadataOnly(String)} to avoid an extra
     * metadata read from storage after a cache miss while still persisting the
     * full package state.</p>
     *
     * @param name Package name
     * @return Package metadata or empty if not found
     */
    private Maybe<NpmPackage.Metadata> remotePackageMetadataAndSave(final String name) {
        // The stored meta.meta: only it carries the content hashes the
        // served ETag derives from, so the first serve gets the same ETag
        // as every later one.
        return this.coldFetch(name).flatMap(
            saved -> this.storage.getPackageMetadata(name)
        );
    }

    /**
     * Fire the packument-write hook with the freshly-saved package name.
     * Throws are swallowed: a broken consumer must never break the serve path.
     *
     * @param name Package name that was just saved
     */
    private void firePackumentWriteHook(final String name) {
        try {
            this.packumentWriteHook.accept(name);
        } catch (final Exception thrown) {
            EcsLogger.warn("com.auto1.pantera.npm.proxy")
                .message("npm packumentWriteHook threw; serve path unaffected")
                .eventCategory("process")
                .eventAction("packument_write_hook")
                .eventOutcome("failure")
                .field("package.name", name)
                .error(thrown)
                .field("log.source", "application")
                .log();
        }
    }

    /**
     * A proxy for one Troubleshoot replay, see {@link NpmProxy#replay()}.
     *
     * @since 2.2.15
     */
    public static final class Replay extends NpmProxy {

        /**
         * Storage view of the request.
         */
        private final NpmProxyStorage.Unstored view;

        /**
         * Ctor.
         *
         * @param view Storage view of the request
         * @param remote Remote repository client
         * @param phaseRecorder (phase, durationNs) recorder
         */
        Replay(
            final NpmProxyStorage.Unstored view,
            final NpmRemote remote,
            final BiConsumer<String, Long> phaseRecorder
        ) {
            super(view, remote, NpmProxy.NEVER_STALE, null, null, phaseRecorder);
            this.view = view;
        }

        /**
         * Free what the request fetched and did not store. Call it when
         * the answer has been read: a packument is served out of temp
         * files this deletes.
         */
        public void release() {
            this.view.release();
        }
    }
}
