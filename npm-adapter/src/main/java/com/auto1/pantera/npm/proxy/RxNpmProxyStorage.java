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

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.asto.Key;
import com.auto1.pantera.asto.rx.RxFuture;
import com.auto1.pantera.asto.rx.RxStorage;
import com.auto1.pantera.http.PanteraHttpException;
import com.auto1.pantera.http.RsStatus;
import com.auto1.pantera.http.context.ContextualExecutor;
import com.auto1.pantera.http.log.EcsLogger;
import com.auto1.pantera.http.log.FailureCause;
import com.auto1.pantera.http.misc.StorageExecutors;
import com.auto1.pantera.npm.misc.AbbreviatedMetadataStream;
import com.auto1.pantera.npm.proxy.model.NpmAsset;
import com.auto1.pantera.npm.proxy.model.NpmPackage;
import com.auto1.pantera.npm.proxy.model.PackumentBody;
import com.auto1.pantera.npm.proxy.model.PackumentSink;
import com.fasterxml.jackson.core.JsonParseException;
import io.reactivex.Completable;
import io.reactivex.Maybe;
import io.reactivex.Scheduler;
import io.reactivex.Single;
import io.reactivex.schedulers.Schedulers;
import io.vertx.core.json.JsonObject;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executor;
import java.util.function.BiConsumer;

/**
 * Base NPM Proxy storage implementation. It encapsulates storage format details
 * and allows to handle both primary data and metadata files within one calls.
 * It uses underlying RxStorage and works in Rx-way.
 */
public final class RxNpmProxyStorage implements NpmProxyStorage {
    /**
     * Reason and {@code event.action} of a read that ran out of file descriptors.
     */
    private static final String FILE_DESCRIPTORS = "file_descriptors_exhausted";

    /**
     * Underlying storage.
     */
    private final RxStorage storage;

    /**
     * Phase 11.5 — fine-grained sub-phase recorder. Receives
     * (phase name, durationNs). No-op default so existing call sites and
     * tests stay unchanged.
     */
    private final BiConsumer<String, Long> phaseRecorder;

    /**
     * Executor for the blocking parts of a packument save (abbreviated
     * generation, temp-file reads and deletes).
     */
    private final Executor executor;

    /**
     * {@link #executor} as a scheduler.
     */
    private final Scheduler blocking;

    /**
     * Directory for abbreviated-packument temp files.
     */
    private final Path tmp;

    /**
     * Ctor.
     * @param storage Underlying storage
     */
    public RxNpmProxyStorage(final RxStorage storage) {
        this(storage, null);
    }

    /**
     * Ctor with phase recorder for Phase 11.5 sub-phase profiling.
     *
     * @param storage Underlying storage
     * @param phaseRecorder (phase, durationNs) recorder; null treated as no-op
     */
    public RxNpmProxyStorage(
        final RxStorage storage,
        final BiConsumer<String, Long> phaseRecorder
    ) {
        this(
            storage,
            phaseRecorder,
            ContextualExecutor.contextualize(StorageExecutors.WRITE),
            Path.of(System.getProperty("java.io.tmpdir"))
        );
    }

    /**
     * Ctor with explicit blocking executor and temp directory.
     *
     * @param storage Underlying storage
     * @param phaseRecorder (phase, durationNs) recorder; null treated as no-op
     * @param executor Executor for blocking packument-save work
     * @param tmp Directory for abbreviated-packument temp files
     */
    RxNpmProxyStorage(
        final RxStorage storage,
        final BiConsumer<String, Long> phaseRecorder,
        final Executor executor,
        final Path tmp
    ) {
        this.storage = storage;
        this.phaseRecorder = phaseRecorder == null ? (phase, ns) -> { } : phaseRecorder;
        this.executor = executor;
        this.blocking = Schedulers.from(executor);
        this.tmp = tmp;
    }

    /**
     * Phase 11.5 — emit sub-phase duration via the configured recorder.
     * Recorder failures are swallowed so the serve path is never affected.
     *
     * @param phase phase name (e.g. {@code "npm_storage_save_meta"})
     * @param startNs nanoTime captured at phase entry
     */
    private void recordPhase(final String phase, final long startNs) {
        try {
            this.phaseRecorder.accept(phase, System.nanoTime() - startNs);
        } catch (final Exception thrown) {
            // Never break serve path on a profiler failure.
            EcsLogger.debug("com.auto1.pantera.npm")
                .message("npm storage phaseRecorder threw; serve path unaffected phase=" + phase)
                .error(thrown)
                .field("log.source", "application")
                .log();
        }
    }

    @Override
    public Completable save(final NpmPackage pkg) {
        final Key key = new Key.From(pkg.name(), "meta.json");
        final Key metaKey = new Key.From(pkg.name(), "meta.meta");
        final Key abbreviatedKey = new Key.From(pkg.name(), "meta.abbreviated.json");
        final PackumentBody full = pkg.body();
        // MEMORY: the packument is never materialised. The full document is
        // a temp file (proxy ingest) streamed into storage with a known size;
        // the abbreviated document is generated by streaming over it into a
        // second temp file, then streamed into storage the same way. Both
        // temp files are released when the save terminates (success, error
        // or dispose). The generation and the hashing are blocking, so the
        // whole save is subscribed on the blocking executor, never on the
        // caller's (possibly event-loop) thread.
        return Completable.using(
            () -> this.generateAbbreviated(pkg.name(), full),
            abbreviated -> {
                // PERF: Pre-compute content hashes at write time (Fix 2.1).
                // At read time, derive ETag from stored hash + tarball prefix
                // (~100 bytes) instead of SHA-256 of the transformed content.
                // WS6.1: thread the upstream ETag through so
                // NpmProxy.conditionalRefresh (gated on
                // metadata.upstreamEtag().isPresent()) has something to send
                // as If-None-Match.
                final NpmPackage.Metadata enrichedMeta =
                    RxNpmProxyStorage.enriched(pkg, abbreviated);
                // Save metadata FIRST, then data. This ensures readers always
                // see metadata when data exists (they check metadata to
                // validate). Sequential saves are safer than parallel -
                // parallel can still leave partial state visible to readers.
                return Completable.concatArray(
                    this.storage.save(
                        metaKey,
                        new Content.From(
                            enrichedMeta.json().encode().getBytes(StandardCharsets.UTF_8)
                        )
                    ),
                    this.storage.save(key, full.content()),
                    this.storage.save(abbreviatedKey, abbreviated.content())
                );
            },
            PackumentBody::release
        ).subscribeOn(this.blocking).doFinally(full::release);
    }

    /**
     * Generate abbreviated metadata from the full content, streaming.
     * Includes time field for pnpm compatibility. A well-formed packument
     * that cannot be abbreviated (a shape npm metadata does not have, such as
     * a non-object {@code versions}) yields an empty body (stored as an empty
     * {@code meta.abbreviated.json} without hash, as before).
     *
     * <p>A document that is not one JSON object (an upstream 200 with a
     * truncated or otherwise invalid body) is refused as an upstream failure
     * before anything is written: the save fails with a 502
     * {@link PanteraHttpException}, so a first fetch answers as for an
     * unreachable upstream and a refresh keeps the cached copy.</p>
     *
     * @param packageName Package name for logging context
     * @param full Full package JSON content
     * @return Abbreviated JSON body, owned by the caller
     * @throws PanteraHttpException When the document is not one JSON object
     */
    private PackumentBody generateAbbreviated(final String packageName, final PackumentBody full) {
        try (PackumentSink sink = new PackumentSink(this.tmp, this.executor)) {
            new AbbreviatedMetadataStream(full::open).writeTo(sink);
            final PackumentBody result = sink.commit();
            // Note: Release dates are included in abbreviated metadata via the "time" field
            // (added for pnpm compatibility). No separate cache needed - cooldown filtering
            // parses dates directly from abbreviated metadata.
            EcsLogger.debug("com.auto1.pantera.npm")
                .message(String.format("Generated abbreviated metadata: abbreviated=%d bytes, full=%d bytes", result.size(), full.size()))
                .eventCategory("database")
                .eventAction("generate_abbreviated")
                .eventOutcome("success")
                .field("package.name", packageName)
                .field("log.source", "application")
                .log();
            return result;
        } catch (final JsonParseException invalid) {
            EcsLogger.warn("com.auto1.pantera.npm")
                .message(
                    String.format(
                        "Upstream packument is not a valid JSON object, not caching it: %d bytes", full.size()
                    )
                )
                .eventCategory("web")
                .eventAction("get_package")
                .eventOutcome("failure")
                .field("event.reason", "invalid_upstream_document")
                .field("package.name", packageName)
                .error(invalid)
                .field("log.source", "application")
                .log();
            throw new PanteraHttpException(
                RsStatus.BAD_GATEWAY, "Upstream packument is not valid JSON", invalid
            );
        } catch (final Exception e) {
            EcsLogger.error("com.auto1.pantera.npm")
                .message(String.format("Failed to generate abbreviated metadata: full=%d bytes", full.size()))
                .eventCategory("database")
                .eventAction("generate_abbreviated")
                .eventOutcome("failure")
                .field("package.name", packageName)
                .error(e)
                .field("log.source", "application")
                .log();
            return new PackumentBody.Bytes(new byte[0]);
        }
    }

    @Override
    public Completable save(final NpmAsset asset) {
        final Key key = new Key.From(asset.path());
        final Key metaKey = new Key.From(String.format("%s.meta", asset.path()));
        // Phase 12: parallelise meta + data writes via mergeArray.
        //
        // Previously this was concatArray(meta, data) which forced the small
        // meta write (with directory allocation + atomic move) onto the
        // critical path BEFORE the larger tarball write started. Phase 11.5
        // profiling showed save_meta = 46 ms/req vs save_data of similar
        // magnitude — meta-then-data wasted ~46 ms on every cache miss.
        //
        // Safety: the existing meta-then-data ordering existed to make the
        // .meta file visible whenever the .tgz is visible. With parallel
        // writes, meta and data may finish in either order, and a concurrent
        // reader could in principle observe data without meta. This is safe
        // because:
        //   1. SingleFlight dedup (NpmProxy.refreshing / DownloadAsset) makes
        //      a second cache-miss read for the same key wait for the first.
        //   2. RxNpmProxyStorage.getAsset checks storage.exists(data) THEN
        //      reads both data + meta via zipWith. If meta is missing, the
        //      zip fails and the caller treats it as a miss → re-fetch. The
        //      same is true for the post-save reload, but that path waits
        //      for BOTH save Completables (mergeArray semantics) to complete
        //      before subscribing.
        //   3. The Phase 12 stream-through (saveStreamThrough) eliminates the
        //      post-save reload entirely — meta is written in parallel with
        //      the data tee.
        return Completable.mergeArray(
            Completable.defer(() -> {
                final long metaStartNs = System.nanoTime();
                return this.storage.save(
                    metaKey,
                    new Content.From(
                        asset.meta().json().encode().getBytes(StandardCharsets.UTF_8)
                    )
                ).doOnComplete(() -> recordPhase("npm_storage_save_meta", metaStartNs));
            }),
            Completable.defer(() -> {
                final long dataStartNs = System.nanoTime();
                return this.storage.save(
                    key,
                    new Content.From(asset.dataPublisher())
                ).doOnComplete(() -> recordPhase("npm_storage_save_data", dataStartNs));
            })
        );
    }

    /**
     * Phase 12 — stream-through cache write.
     *
     * <p>Instead of consuming the upstream Publisher into storage and then
     * reloading from disk to serve the client, this method tees the upstream
     * byte stream so the client receives bytes as they arrive while the same
     * bytes accumulate in memory and are persisted to storage on completion.
     * This eliminates the {@code save → reload} round-trip (Phase 11.5
     * measured ~23 ms/req) and gets the first byte to the client as fast as
     * the upstream remote can deliver it.
     *
     * <p>The returned {@link NpmAsset} carries a tee'd
     * {@code Publisher<ByteBuffer>} as its data publisher. When the client
     * subscribes (typically via {@code DownloadAssetSlice} → response body),
     * each chunk is forwarded downstream AND a copy is appended to an
     * in-memory buffer. On stream completion the buffered bytes are
     * persisted to storage via {@link #save(NpmAsset)} which writes meta +
     * data in parallel (see {@code mergeArray} above). Errors abort the
     * client stream and skip the storage save (no partial write is
     * committed).
     *
     * <p>Mirrors the {@code FromStorageCache.teeContent} pattern used by the
     * Maven proxy cache; the buffer-then-save trade-off is acceptable for
     * npm tarballs (typical size 10 KB–1 MB; ~50 MB worst case) and matches
     * the existing memory profile of the code path.
     *
     * @param asset Asset whose data publisher is tee'd to client + storage
     * @return Asset with a tee'd data publisher; subscribing drives both
     *     client delivery and background storage save
     */
    @Override
    public Maybe<NpmAsset> saveStreamThrough(final NpmAsset asset) {
        return Maybe.just(this.streamThrough(asset));
    }

    /**
     * Build a tee'd asset for {@link #saveStreamThrough(NpmAsset)}. Extracted
     * so the non-Maybe form can be unit-tested directly without needing to
     * subscribe to the wrapping {@link Maybe}.
     *
     * @param asset Upstream asset
     * @return Asset with tee'd data publisher; meta save is fired immediately
     */
    NpmAsset streamThrough(final NpmAsset asset) {
        final Key key = new Key.From(asset.path());
        final Key metaKey = new Key.From(
            String.format("%s.meta", asset.path())
        );
        // Phase 12: kick the meta save IMMEDIATELY (not after data). The
        // metadata bytes are known before the upstream body starts flowing
        // (lastModified + contentType were extracted from response headers
        // by HttpNpmRemote), so there is no reason to gate the meta write on
        // the data tee. Fire-and-forget; failures are logged but never break
        // the serve path.
        final long metaStartNs = System.nanoTime();
        this.storage.save(
            metaKey,
            new Content.From(
                asset.meta().json().encode().getBytes(StandardCharsets.UTF_8)
            )
        ).subscribe(
            () -> recordPhase("npm_storage_save_meta", metaStartNs),
            err -> EcsLogger.warn("com.auto1.pantera.npm")
                .message("Stream-through: meta save failed; serve path unaffected")
                .eventCategory("database")
                .eventAction("stream_through_meta_save")
                .eventOutcome("failure")
                .field("url.path", asset.path())
                .error(err)
                .field("log.source", "application")
                .log()
        );
        // Phase 12: tee the upstream Publisher. Bytes flow to the client as
        // they arrive; copies accumulate in a ByteArrayOutputStream. On
        // upstream completion, fire storage.save(data) — at most once via
        // saveFired CAS — to persist the tarball.
        final java.io.ByteArrayOutputStream buffer =
            new java.io.ByteArrayOutputStream();
        final java.util.concurrent.atomic.AtomicBoolean saveFired =
            new java.util.concurrent.atomic.AtomicBoolean(false);
        final long dataStartNs = System.nanoTime();
        final io.reactivex.Flowable<java.nio.ByteBuffer> teed =
            io.reactivex.Flowable.fromPublisher(asset.dataPublisher())
                .doOnNext(buf -> {
                    // Use a read-only view so the original buffer's position
                    // is preserved for downstream subscribers — this is the
                    // exact pattern FromStorageCache.teeContent uses.
                    final java.nio.ByteBuffer copy = buf.asReadOnlyBuffer();
                    final byte[] bytes = new byte[copy.remaining()];
                    copy.get(bytes);
                    buffer.write(bytes);
                })
                .doOnComplete(() -> {
                    if (saveFired.compareAndSet(false, true)) {
                        try {
                            this.storage.save(
                                key,
                                new Content.From(buffer.toByteArray())
                            ).subscribe(
                                () -> recordPhase("npm_storage_save_data", dataStartNs),
                                err -> EcsLogger.warn("com.auto1.pantera.npm")
                                    .message(String.format(
                                        "Stream-through: data save failed for key '%s'; client already served",
                                        key.string()
                                    ))
                                    .eventCategory("database")
                                    .eventAction("stream_through_data_save")
                                    .eventOutcome("failure")
                                    .error(err)
                                    .field("log.source", "application")
                                    .log()
                            );
                        } catch (final Exception ex) {
                            EcsLogger.warn("com.auto1.pantera.npm")
                                .message(String.format(
                                    "Stream-through: exception initiating data save for key '%s'",
                                    key.string()
                                ))
                                .eventCategory("database")
                                .eventAction("stream_through_data_save")
                                .eventOutcome("failure")
                                .error(ex)
                                .log();
                        }
                    }
                });
        return new NpmAsset(asset.path(), teed, asset.meta());
    }

    @Override
    public Maybe<NpmPackage> getPackage(final String name) {
        return this.storage.exists(new Key.From(name, "meta.json"))
            .flatMapMaybe(
                exists -> exists ? this.readPackage(name).toMaybe() : Maybe.empty()
            );
    }

    @Override
    public Maybe<NpmAsset> getAsset(final String path) {
        // Phase 11.5: time the storage.exists probe separately from readAsset
        // so the cache_check timer reflects only the existence test, not the
        // metadata + data stream open that follows on a hit.
        return Single.defer(() -> {
            final long existsStartNs = System.nanoTime();
            return this.storage.exists(new Key.From(path))
                .doOnSuccess(exists -> recordPhase("npm_storage_exists", existsStartNs));
        }).flatMapMaybe(
            exists -> exists ? this.readAsset(path).toMaybe() : Maybe.empty()
        ).onErrorResumeNext(err -> {
            // exists() said yes but the read failed — a concurrent
            // stream-through save is mid-commit for this key (the dedup
            // gate releases followers when the leader's RESPONSE resolves,
            // which is before the tee finishes writing), or the sidecar
            // landed before the binary. A cache entry we cannot read is
            // not a cache entry: degrade to a miss so the caller refetches
            // from upstream, instead of surfacing a 5xx that feeds the
            // group's circuit breaker. Found by the CI perf gate — a
            // 60s/30rps ramp reliably produced 5xx bursts through this
            // window and tripped the per-member breaker.
            if (FILE_DESCRIPTORS.equals(RxNpmProxyStorage.readFailureAction(err))) {
                EcsLogger.error("com.auto1.pantera.npm.proxy")
                    .message("Out of file descriptors reading a cached entry; served as a miss")
                    .eventCategory("file")
                    .eventAction(FILE_DESCRIPTORS)
                    .eventOutcome("failure")
                    .field("url.path", path)
                    .error(err)
                    .field("log.source", "application")
                    .log();
            } else {
                EcsLogger.warn("com.auto1.pantera.npm.proxy")
                    .message("Cache entry present but unreadable — treating as miss (concurrent save in flight?)")
                    .eventCategory("web")
                    .eventAction("cache_read_race")
                    .eventOutcome("failure")
                    .field("url.path", path)
                    .error(err)
                    .field("log.source", "application")
                    .log();
            }
            return Maybe.empty();
        });
    }

    /**
     * The {@code event.action} for a cached entry that could not be read.
     * @param err Read failure
     * @return {@code file_descriptors_exhausted} when the process ran out of
     *  file descriptors, else {@code cache_read_race}
     */
    static String readFailureAction(final Throwable err) {
        final String action;
        if (RxNpmProxyStorage.FILE_DESCRIPTORS.equals(new FailureCause(err).reason())) {
            action = RxNpmProxyStorage.FILE_DESCRIPTORS;
        } else {
            action = "cache_read_race";
        }
        return action;
    }

    @Override
    public Maybe<NpmPackage.Metadata> getPackageMetadata(final String name) {
        return this.storage.exists(new Key.From(name, "meta.meta"))
            .flatMapMaybe(exists -> {
                if (!exists) {
                    return Maybe.empty();
                }
                return this.storage.value(new Key.From(name, "meta.meta"))
                    .flatMap(content -> RxFuture.single(content.asBytesFuture()))
                    .map(metadata -> new String(metadata, StandardCharsets.UTF_8))
                    .map(JsonObject::new)
                    .map(NpmPackage.Metadata::new)
                    .toMaybe();
            });
    }

    @Override
    public Maybe<Content> getPackageContent(final String name) {
        return this.storage.exists(new Key.From(name, "meta.json"))
            .flatMapMaybe(exists -> {
                if (!exists) {
                    return Maybe.empty();
                }
                // Return Content directly - NO loading into memory!
                // Convert Single<Content> to Maybe<Content>
                return this.storage.value(new Key.From(name, "meta.json")).toMaybe();
            });
    }

    @Override
    public Maybe<Content> getAbbreviatedContent(final String name) {
        final Key abbreviatedKey = new Key.From(name, "meta.abbreviated.json");
        return this.storage.exists(abbreviatedKey)
            .flatMapMaybe(exists -> {
                if (!exists) {
                    return Maybe.empty();
                }
                // Return abbreviated Content directly - NO loading into memory!
                // This is the memory-efficient path for npm install requests
                return this.storage.value(abbreviatedKey).toMaybe();
            });
    }

    @Override
    public Completable saveMetadataOnly(final String name, final NpmPackage.Metadata metadata) {
        final Key metaKey = new Key.From(name, "meta.meta");
        return this.storage.save(
            metaKey,
            new Content.From(metadata.json().encode().getBytes(StandardCharsets.UTF_8))
        );
    }

    @Override
    public Maybe<Boolean> hasAbbreviatedContent(final String name) {
        final Key abbreviatedKey = new Key.From(name, "meta.abbreviated.json");
        return this.storage.exists(abbreviatedKey).toMaybe();
    }

    @Override
    public NpmProxyStorage.Unstored unstored() {
        return new UnstoredView();
    }

    /**
     * Metadata as it is stored with a packument: the metadata of the fetched
     * package with the hashes of its full and its abbreviated document.
     *
     * @param pkg Fetched package
     * @param abbreviated Its abbreviated document, empty when there is none
     * @return Metadata to store
     */
    private static NpmPackage.Metadata enriched(
        final NpmPackage pkg, final PackumentBody abbreviated
    ) {
        return new NpmPackage.Metadata(
            pkg.meta().lastModified(),
            pkg.meta().lastRefreshed(),
            pkg.body().sha256(),
            abbreviated.size() > 0 ? abbreviated.sha256() : null,
            pkg.meta().upstreamEtag().orElse(null)
        );
    }

    /**
     * Read NPM package from storage.
     * @param name Package name
     * @return NPM package
     */
    private Single<NpmPackage> readPackage(final String name) {
        return this.storage.value(new Key.From(name, "meta.json"))
            .flatMap(content -> RxFuture.single(content.asBytesFuture()))
            .zipWith(
                this.storage.value(new Key.From(name, "meta.meta"))
                    .flatMap(content -> RxFuture.single(content.asBytesFuture()))
                    .map(metadata -> new String(metadata, StandardCharsets.UTF_8))
                    .map(JsonObject::new),
                (content, metadata) ->
                    new NpmPackage(
                        name,
                        new PackumentBody.Bytes(content),
                        new NpmPackage.Metadata(metadata)
                    )
                );
    }

    /**
     * Read NPM Asset from storage.
     * @param path Asset path
     * @return NPM asset
     */
    private Single<NpmAsset> readAsset(final String path) {
        // Phase 11.5: time the data-stream open and meta read+parse separately
        // so the reload phase can be decomposed (the data Single resolves once
        // the stream is opened — it does NOT include downstream client-side
        // streaming, which is part of asset_total minus the sub-phases).
        final long dataOpenStartNs = System.nanoTime();
        final Single<com.auto1.pantera.asto.Content> dataSingle =
            this.storage.value(new Key.From(path))
                .doOnSuccess(c -> recordPhase("npm_storage_read_data_open", dataOpenStartNs));
        final long metaReadStartNs = System.nanoTime();
        final Single<JsonObject> metaSingle =
            this.storage.value(new Key.From(String.format("%s.meta", path)))
                .flatMap(content -> RxFuture.single(content.asBytesFuture()))
                .map(metadata -> new String(metadata, StandardCharsets.UTF_8))
                .map(JsonObject::new)
                .doOnSuccess(j -> recordPhase("npm_storage_read_meta", metaReadStartNs));
        return dataSingle.zipWith(
            metaSingle,
            (content, metadata) ->
                new NpmAsset(
                    path,
                    content,
                    new NpmAsset.Metadata(metadata)
                )
        );
    }

    /**
     * Packument a request fetched and did not store.
     *
     * @param name Package name
     * @param meta Metadata as a save would have stored it
     * @param full Full document
     * @param abbreviated Abbreviated document
     */
    private record Kept(
        String name, NpmPackage.Metadata meta, PackumentBody full, PackumentBody abbreviated
    ) {
    }

    /**
     * This storage for one Troubleshoot replay: what is stored is read from
     * the storage, and nothing is written to it.
     *
     * <p>A replay is a diagnosis and must leave the repository as it found
     * it. The packument such a request fetched is kept here, with the
     * metadata and the abbreviated document a save would have written, and
     * read back in place of a stored one: the request is answered with the
     * document a client would get, from temp files that {@link #release()}
     * deletes. A tarball is handed back as it came from the upstream.</p>
     */
    private final class UnstoredView implements NpmProxyStorage.Unstored {

        /**
         * Documents this view owns: handed to it, or made by it.
         */
        private final List<PackumentBody> owned = new ArrayList<>(2);

        /**
         * Packument the request fetched, if any.
         */
        private Kept kept;

        /**
         * Whether {@link #release()} ran.
         */
        private boolean released;

        @Override
        public Completable save(final NpmPackage pkg) {
            // The view owns the document from here on: however the save
            // ends, release() frees it.
            final Completable result;
            if (this.own(pkg.body())) {
                // What a save does up to its writes: the abbreviated
                // document and the hashes the served ETag derives from. A
                // document that is not one JSON object fails here as it
                // fails a save.
                result = Completable.fromAction(
                    () -> {
                        final PackumentBody abbreviated =
                            RxNpmProxyStorage.this.generateAbbreviated(pkg.name(), pkg.body());
                        if (this.own(abbreviated)) {
                            this.keep(
                                new Kept(
                                    pkg.name(), RxNpmProxyStorage.enriched(pkg, abbreviated),
                                    pkg.body(), abbreviated
                                )
                            );
                        }
                    }
                ).subscribeOn(RxNpmProxyStorage.this.blocking);
            } else {
                result = Completable.complete();
            }
            return result;
        }

        @Override
        public Completable save(final NpmAsset asset) {
            // Not stored, but read to its end: a body nobody reads leaks.
            return io.reactivex.Flowable.fromPublisher(asset.dataPublisher()).ignoreElements();
        }

        @Override
        public Maybe<NpmAsset> saveStreamThrough(final NpmAsset asset) {
            return Maybe.just(asset);
        }

        @Override
        public Maybe<NpmPackage> getPackage(final String name) {
            return RxNpmProxyStorage.this.getPackage(name);
        }

        @Override
        public Maybe<NpmAsset> getAsset(final String path) {
            return RxNpmProxyStorage.this.getAsset(path);
        }

        @Override
        public Maybe<NpmPackage.Metadata> getPackageMetadata(final String name) {
            return this.kept(name).map(pkg -> Maybe.just(pkg.meta()))
                .orElseGet(() -> RxNpmProxyStorage.this.getPackageMetadata(name));
        }

        @Override
        public Maybe<Content> getPackageContent(final String name) {
            return this.kept(name).map(pkg -> Maybe.just(pkg.full().content()))
                .orElseGet(() -> RxNpmProxyStorage.this.getPackageContent(name));
        }

        @Override
        public Maybe<Content> getAbbreviatedContent(final String name) {
            return this.kept(name).map(pkg -> Maybe.just(pkg.abbreviated().content()))
                .orElseGet(() -> RxNpmProxyStorage.this.getAbbreviatedContent(name));
        }

        @Override
        public Maybe<Boolean> hasAbbreviatedContent(final String name) {
            return this.kept(name).map(pkg -> Maybe.just(Boolean.TRUE))
                .orElseGet(() -> RxNpmProxyStorage.this.hasAbbreviatedContent(name));
        }

        @Override
        public Completable saveMetadataOnly(
            final String name, final NpmPackage.Metadata metadata
        ) {
            return Completable.complete();
        }

        @Override
        public NpmProxyStorage.Unstored unstored() {
            return this;
        }

        @Override
        public void release() {
            final List<PackumentBody> freed;
            synchronized (this) {
                this.released = true;
                this.kept = null;
                freed = new ArrayList<>(this.owned);
                this.owned.clear();
            }
            freed.forEach(PackumentBody::release);
        }

        /**
         * Take a document over, to be freed by {@link #release()}. After
         * the release it is freed at once: nobody reads this view any more.
         *
         * @param body The document
         * @return False when it was freed at once
         */
        private boolean own(final PackumentBody body) {
            final boolean taken;
            synchronized (this) {
                taken = !this.released;
                if (taken) {
                    this.owned.add(body);
                }
            }
            if (!taken) {
                body.release();
            }
            return taken;
        }

        /**
         * Keep a fetched packument for the request, in place of what was
         * kept before.
         *
         * @param pkg The packument
         */
        private synchronized void keep(final Kept pkg) {
            if (!this.released) {
                this.kept = pkg;
            }
        }

        /**
         * The packument kept for the request.
         *
         * @param name Package name
         * @return The kept packument when it is the one of this package
         */
        private synchronized Optional<Kept> kept(final String name) {
            return Optional.ofNullable(this.kept).filter(pkg -> pkg.name().equals(name));
        }
    }

}
