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
package com.auto1.pantera.docker.cache;

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.docker.Digest;
import com.auto1.pantera.docker.ManifestReference;
import com.auto1.pantera.docker.ManifestVariant;
import com.auto1.pantera.docker.Manifests;
import com.auto1.pantera.docker.Repo;
import com.auto1.pantera.docker.Tags;
import com.auto1.pantera.docker.manifest.Manifest;
import com.auto1.pantera.docker.manifest.ManifestLayer;
import com.auto1.pantera.docker.misc.ImageTag;
import com.auto1.pantera.docker.misc.JoinedTagsSource;
import com.auto1.pantera.docker.misc.Pagination;
import com.auto1.pantera.http.log.EcsLogger;
import com.auto1.pantera.scheduling.ArtifactEvent;
import org.slf4j.MDC;

import javax.json.Json;
import javax.json.JsonException;
import javax.json.JsonObject;
import javax.json.JsonReader;
import java.io.ByteArrayInputStream;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Collection;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Function;

/**
 * Cache implementation of {@link Repo}.
 */
public final class CacheManifests implements Manifests {

    /**
     * Repository type.
     */
    private static final String REPO_TYPE = "docker-proxy";

    /**
     * Repository (image) name.
     */
    private final String name;

    /**
     * Origin repository.
     */
    private final Repo origin;

    /**
     * Cache repository.
     */
    private final Repo cache;

    /**
     * Events queue.
     */
    private final Optional<Queue<ArtifactEvent>> events;

    /**
     * Pantera repository name.
     */
    private final String rname;

    /**
     * Cooldown inspector carrying request context.
     */
    private final Optional<DockerProxyCooldownInspector> inspector;

    /**
     * Upstream URL for metrics.
     */
    private final String upstreamUrl;

    /**
     * Cache copies in flight, keyed by image and reference, shared by every
     * {@link CacheManifests} of one proxy repository so concurrent first
     * pulls of a tag store it (and publish it) once.
     */
    private final ConcurrentMap<String, CompletableFuture<Void>> inflight;

    /**
     * When a manifest of the origin is copied into the cache.
     */
    private final ManifestCopies copies;

    /**
     * @param name Repository name.
     * @param origin Origin repository.
     * @param cache Cache repository.
     * @param events Artifact metadata events
     * @param registryName Pantera repository name
     */
    public CacheManifests(String name, Repo origin, Repo cache,
        Optional<Queue<ArtifactEvent>> events, String registryName,
        Optional<DockerProxyCooldownInspector> inspector) {
        this(name, origin, cache, events, registryName, inspector, "unknown");
    }

    /**
     * @param name Repository name.
     * @param origin Origin repository.
     * @param cache Cache repository.
     * @param events Artifact metadata events
     * @param registryName Pantera repository name
     * @param inspector Cooldown inspector
     * @param upstreamUrl Upstream URL for metrics
     */
    public CacheManifests(String name, Repo origin, Repo cache,
        Optional<Queue<ArtifactEvent>> events, String registryName,
        Optional<DockerProxyCooldownInspector> inspector, String upstreamUrl) {
        this(
            name, origin, cache, events, registryName, inspector, upstreamUrl,
            new ConcurrentHashMap<>()
        );
    }

    /**
     * @param name Repository name.
     * @param origin Origin repository.
     * @param cache Cache repository.
     * @param events Artifact metadata events
     * @param registryName Pantera repository name
     * @param inspector Cooldown inspector
     * @param upstreamUrl Upstream URL for metrics
     * @param inflight Cache copies in flight, shared per proxy repository
     * @checkstyle ParameterNumberCheck (5 lines)
     */
    public CacheManifests(String name, Repo origin, Repo cache,
        Optional<Queue<ArtifactEvent>> events, String registryName,
        Optional<DockerProxyCooldownInspector> inspector, String upstreamUrl,
        ConcurrentMap<String, CompletableFuture<Void>> inflight) {
        this(
            name, origin, cache, events, registryName, inspector, upstreamUrl, inflight,
            ManifestCopies.AT_ONCE
        );
    }

    /**
     * @param name Repository name.
     * @param origin Origin repository.
     * @param cache Cache repository.
     * @param events Artifact metadata events
     * @param registryName Pantera repository name
     * @param inspector Cooldown inspector
     * @param upstreamUrl Upstream URL for metrics
     * @param inflight Cache copies in flight, shared per proxy repository
     * @param copies When a manifest of the origin is copied into the cache:
     *  at once, never (a request that must leave the repository as it found
     *  it) or once the request is answered (cooldown decides on it)
     * @checkstyle ParameterNumberCheck (5 lines)
     */
    CacheManifests(String name, Repo origin, Repo cache,
        Optional<Queue<ArtifactEvent>> events, String registryName,
        Optional<DockerProxyCooldownInspector> inspector, String upstreamUrl,
        ConcurrentMap<String, CompletableFuture<Void>> inflight, ManifestCopies copies) {
        this.name = name;
        this.origin = origin;
        this.cache = cache;
        this.events = events;
        this.rname = registryName;
        this.inspector = inspector;
        this.upstreamUrl = upstreamUrl;
        this.inflight = inflight;
        this.copies = copies;
    }

    @Override
    public CompletableFuture<Manifest> put(final ManifestReference ref, final Content content) {
        throw new UnsupportedOperationException();
    }

    @Override
    public CompletableFuture<Collection<String>> delete(final ManifestReference ref) {
        // Deletes target the authoritative (local) store only — see
        // WS4-docker.5 §3. Maps to 405 via ErrorHandlingSlice.
        throw new UnsupportedOperationException();
    }

    @Override
    public CompletableFuture<Optional<Manifest>> get(final ManifestReference ref) {
        return this.get(ref, ManifestVariant.any());
    }

    /**
     * {@inheritDoc}
     *
     * <p>WS4-docker.7: the origin fetch forwards the negotiated {@code Accept}
     * upstream and the cache is keyed by the variant
     * ({@link ManifestReference#withVariant(ManifestVariant)}), so a
     * v2-manifest and an OCI-index representation of the same tag are cached
     * independently. A request whose {@code Accept} does not match a cached
     * variant misses that variant's key and fetches the correct one upstream;
     * on upstream failure the offline fallback serves the matching cached
     * variant rather than cross-serving a different media type.</p>
     */
    @Override
    public CompletableFuture<Optional<Manifest>> get(
        final ManifestReference ref, final ManifestVariant variant
    ) {
        final long startTime = System.currentTimeMillis();
        final String requestOwner = MDC.get("user.name");
        // Capture trace.id + client.ip from the request-thread MDC at the
        // entrypoint so the audit log emitted later (from the worker that
        // commits the manifest) carries them. Without this both fields are
        // missing on the artifact_publish audit record because the chain
        // hops through .thenCompose callbacks on a worker pool that doesn't
        // inherit MDC.
        final String requestTraceId = MDC.get(com.auto1.pantera.http.log.EcsMdc.TRACE_ID);
        final String requestClientIp = MDC.get(com.auto1.pantera.http.log.EcsMdc.CLIENT_IP);
        return this.origin.manifests().get(ref, variant).handle(
            (original, throwable) -> {
                final long duration = System.currentTimeMillis() - startTime;
                final CompletionStage<Optional<Manifest>> result;
                if (throwable == null) {
                    if (original.isPresent()) {
                        this.recordProxyMetric("success", duration);
                        EcsLogger.info("com.auto1.pantera.docker.cache")
                            .message("CacheManifests origin returned manifest")
                            .eventCategory("web")
                            .eventAction("cache_manifest_get")
                            .eventOutcome("success")
                            .field("repository.name", this.rname)
                            .field("container.image.name", this.name)
                            .field("container.image.hash.all", ref.digest())
                            .field("url.original", this.upstreamUrl)
                            .duration(duration)
                            .field("log.source", "application")
                            .log();
                        Manifest manifest = original.get();
                        if (CacheManifests.cacheable(manifest)) {
                            this.copies.submit(
                                () -> this.copy(
                                    ref, variant, manifest, requestOwner, requestTraceId,
                                    requestClientIp
                                )
                            );
                            result = CompletableFuture.completedFuture(original);
                        } else {
                            EcsLogger.warn("com.auto1.pantera.docker")
                                .message("Cannot add manifest to cache")
                                .eventCategory("web")
                                .eventAction("manifest_cache")
                                .eventOutcome("failure")
                                .field("repository.name", this.rname)
                                .field("container.image.name", this.name)
                                .field("container.image.hash.all", ref.digest())
                                .field("file.type", manifest.mediaType())
                                .field("log.source", "application")
                                .log();
                            result = CompletableFuture.completedFuture(original);
                        }
                    } else {
                        this.recordProxyMetric("not_found", duration);
                        EcsLogger.info("com.auto1.pantera.docker.cache")
                            .message("CacheManifests origin returned empty, falling back to cache")
                            .eventCategory("web")
                            .eventAction("cache_manifest_get")
                            .eventOutcome("failure")
                            .field("event.reason", "artifact_not_found")
                            .field("repository.name", this.rname)
                            .field("container.image.name", this.name)
                            .field("container.image.hash.all", ref.digest())
                            .field("url.original", this.upstreamUrl)
                            .duration(duration)
                            .field("log.source", "application")
                            .log();
                        result = this.cache.manifests().get(ref.withVariant(variant))
                            .exceptionally(ignored -> original);
                    }
                } else {
                    this.recordProxyMetric("exception", duration);
                    this.recordUpstreamErrorMetric(throwable);
                    EcsLogger.error("com.auto1.pantera.docker")
                        .message("Failed getting manifest")
                        .eventCategory("web")
                        .eventAction("manifest_get")
                        .eventOutcome("failure")
                        .field("repository.name", this.rname)
                        .field("container.image.name", this.name)
                        .field("container.image.hash.all", ref.digest())
                        .field("url.original", this.upstreamUrl)
                        .error(throwable)
                        .field("log.source", "application")
                        .log();
                    // The cached copy stands in for an origin that could
                    // not answer. Without one the failure is the answer:
                    // "absent" would be served as 404 MANIFEST_UNKNOWN.
                    result = this.cache.manifests().get(ref.withVariant(variant)).thenCompose(
                        cached -> cached.isPresent()
                            ? CompletableFuture.completedFuture(cached)
                            : CompletableFuture.failedFuture(throwable)
                    );
                }
                return result;
            }
        ).thenCompose(Function.identity());
    }

    @Override
    public CompletableFuture<Tags> tags(Pagination pagination) {
        return new JoinedTagsSource(
            this.name, pagination, this.origin.manifests(), this.cache.manifests()
        ).tags();
    }

    /**
     * Bring a tag the cache holds up to date with the origin, for a request
     * of it. The origin is asked for the digest the tag names now (a
     * {@code HEAD}); the manifest is downloaded only when that digest is not
     * the cached one. A new manifest is copied as {@link ManifestCopies}
     * decide, and the answer waits for the copy: it is what the cache holds
     * afterwards, so a manifest cooldown refuses to store leaves the cached
     * one in place and served. Without copies (a Troubleshoot replay) the
     * new manifest is the answer and nothing is stored.
     *
     * @param ref Tag
     * @param cached Manifest the cache holds under the tag
     * @return The manifest to serve for the tag, empty when the origin does
     *  not have the tag; a failure when the origin could not be asked
     */
    CompletionStage<Optional<Manifest>> refresh(
        final ManifestReference ref, final Manifest cached
    ) {
        final String owner = MDC.get("user.name");
        final String trace = MDC.get(com.auto1.pantera.http.log.EcsMdc.TRACE_ID);
        final String client = MDC.get(com.auto1.pantera.http.log.EcsMdc.CLIENT_IP);
        return this.origin.manifests().digest(ref).thenCompose(
            named -> {
                final CompletionStage<Optional<Manifest>> res;
                if (named.isEmpty()) {
                    res = CompletableFuture.completedFuture(Optional.empty());
                } else if (named.get().string().equals(cached.digest().string())) {
                    this.refreshed(ref, cached, "unchanged", trace, client);
                    res = CompletableFuture.completedFuture(Optional.of(cached));
                } else {
                    res = this.origin.manifests().get(ref).thenCompose(
                        fetched -> fetched.isPresent()
                            ? this.renewed(ref, fetched.get(), owner, trace, client)
                            : CompletableFuture.completedFuture(Optional.empty())
                    );
                }
                return res;
            }
        ).whenComplete(
            (found, err) -> {
                if (err != null) {
                    EcsLogger.warn("com.auto1.pantera.docker.cache")
                        .traceContext(trace, client)
                        .message("Failed to check a cached tag against the upstream; serving the cached manifest")
                        .eventCategory("web")
                        .eventAction("docker_tag_refresh")
                        .eventOutcome("failure")
                        .field("repository.name", this.rname)
                        .field("container.image.name", this.name)
                        .field("container.image.tag", ref.digest())
                        .field("url.original", this.upstreamUrl)
                        .error(err)
                        .field("log.source", "application")
                        .log();
                }
            }
        );
    }

    /**
     * The tag names another manifest at the origin than in the cache: copy
     * it, then answer with what the cache holds.
     *
     * @param ref Tag
     * @param fetched Manifest the origin names now
     * @param owner Authenticated user login captured from request thread
     * @param trace Request trace.id, nullable
     * @param client Request client.ip, nullable
     * @return Manifest to serve
     */
    private CompletionStage<Optional<Manifest>> renewed(
        final ManifestReference ref, final Manifest fetched,
        final String owner, final String trace, final String client
    ) {
        final CompletionStage<Optional<Manifest>> res;
        if (CacheManifests.cacheable(fetched)) {
            res = this.copies.now(
                () -> this.copy(ref, ManifestVariant.any(), fetched, owner, trace, client)
            )
                .thenCompose(
                    copied -> copied
                        ? this.cache.manifests().get(ref).thenApply(
                            held -> held.or(() -> Optional.of(fetched))
                        )
                        : CompletableFuture.completedFuture(Optional.of(fetched))
                )
                .thenApply(
                    served -> {
                        final boolean moved =
                            served.get().digest().string().equals(fetched.digest().string());
                        this.refreshed(
                            ref, served.get(), moved ? "moved" : "kept", trace, client
                        );
                        return served;
                    }
                );
        } else {
            res = CompletableFuture.completedFuture(Optional.of(fetched));
        }
        return res;
    }

    /**
     * Log the outcome of a tag check.
     *
     * @param ref Tag
     * @param served Manifest served for it
     * @param outcome {@code unchanged}: the origin names the cached
     *  manifest; {@code moved}: the tag names a new one, served (and cached
     *  unless nothing is stored); {@code kept}: the tag names a new one that
     *  was not cached (cooldown refuses it), the cached one is served
     * @param trace Request trace.id, nullable: the record is written on the
     *  thread that completed the check
     * @param client Request client.ip, nullable
     */
    private void refreshed(
        final ManifestReference ref, final Manifest served, final String outcome,
        final String trace, final String client
    ) {
        final EcsLogger log;
        if ("unchanged".equals(outcome)) {
            log = EcsLogger.debug("com.auto1.pantera.docker.cache");
        } else {
            log = EcsLogger.info("com.auto1.pantera.docker.cache");
        }
        log.traceContext(trace, client)
            .message("Cached tag checked against the upstream: " + outcome)
            .eventCategory("web")
            .eventAction("docker_tag_refresh")
            .eventOutcome("success")
            .field("repository.name", this.rname)
            .field("container.image.name", this.name)
            .field("container.image.tag", ref.digest())
            .field("container.image.hash.all", served.digest().string())
            .field("url.original", this.upstreamUrl)
            .field("log.source", "application")
            .log();
    }

    /**
     * Whether a manifest is of a type the cache keeps.
     *
     * @param manifest Manifest
     * @return True for image manifests and image indexes
     */
    private static boolean cacheable(final Manifest manifest) {
        return Manifest.MANIFEST_SCHEMA2.equals(manifest.mediaType())
            || Manifest.MANIFEST_OCI_V1.equals(manifest.mediaType())
            || Manifest.MANIFEST_LIST_SCHEMA2.equals(manifest.mediaType())
            || Manifest.MANIFEST_OCI_INDEX.equals(manifest.mediaType());
    }

    /**
     * Copy the manifest the origin just returned into the cache, unless the
     * cache already holds this reference at the same digest. Concurrent
     * copies of the same reference (and {@code Accept}-variant) share one
     * run, so a burst of first pulls stores (and publishes) the tag once.
     *
     * @param ref Manifest reference.
     * @param variant Negotiated {@code Accept}-variant (WS4-docker.7): the
     *                cache entry is keyed by
     *                {@link ManifestReference#withVariant(ManifestVariant)},
     *                so distinct variants of one tag are stored, checked and
     *                deduplicated independently.
     * @param manifest Manifest returned by the origin.
     * @param owner Authenticated user login captured from request thread.
     * @param traceId Request {@code trace.id} captured from MDC on the
     *                request thread; threaded through to the downstream
     *                ArtifactEvent for audit-log propagation. Nullable.
     * @param clientIp Request {@code client.ip} captured from MDC on the
     *                 request thread; same propagation purpose as
     *                 {@code traceId}. Nullable.
     * @return Copy completion.
     */
    private CompletionStage<Void> copy(
        final ManifestReference ref, final ManifestVariant variant, final Manifest manifest,
        final String owner, final String traceId, final String clientIp
    ) {
        final ManifestReference stored = ref.withVariant(variant);
        final String key = this.name + '@' + stored.link().string();
        final CompletableFuture<Void> mine = new CompletableFuture<>();
        final CompletableFuture<Void> running = this.inflight.putIfAbsent(key, mine);
        if (running != null) {
            return running;
        }
        this.cache.manifests().get(stored)
            .exceptionally(ignored -> Optional.empty())
            .thenCompose(cached -> {
                if (cached.isPresent()
                    && cached.get().digest().string().equals(manifest.digest().string())) {
                    // Already cached at this digest: a cache refresh, not a
                    // fetch-and-store — no rewrite, no publish record.
                    return CompletableFuture.<Void>completedFuture(null);
                }
                return this.copySequentially(
                    ref, variant, manifest, owner, traceId, clientIp, cached.isPresent()
                );
            })
            .handle(
                (ignored, ex) -> {
                    if (ex != null) {
                        EcsLogger.error("com.auto1.pantera.docker")
                            .message("Failed to cache manifest")
                            .eventCategory("web")
                            .eventAction("manifest_cache")
                            .eventOutcome("failure")
                            .field("repository.name", this.rname)
                            .field("container.image.name", this.name)
                            .field("container.image.hash.all", ref.digest())
                            .error(ex)
                            .field("log.source", "application")
                            .log();
                    }
                    return null;
                }
            )
            .whenComplete((ignored, err) -> {
                this.inflight.remove(key, mine);
                mine.complete(null);
            });
        return mine;
    }

    /**
     * Cache manifest JSON and record events. Blobs are now cached via CachingBlob
     * on first access, so no separate blob pre-fetching is needed.
     *
     * @param ref Manifest reference
     * @param variant Negotiated {@code Accept}-variant used to key the cache entry.
     * @param manifest The manifest
     * @param owner Authenticated user login captured from request thread.
     * @param traceId Request trace.id, nullable
     * @param clientIp Request client.ip, nullable
     * @param renewal Whether the cache holds the reference on another
     *  manifest (a tag the origin moved)
     * @return Completion when manifest is cached
     * @checkstyle ParameterNumberCheck (10 lines)
     */
    private CompletionStage<Void> copySequentially(
        final ManifestReference ref,
        final ManifestVariant variant,
        final Manifest manifest,
        final String owner,
        final String traceId,
        final String clientIp,
        final boolean renewal
    ) {
        final boolean needRelease = this.events.isPresent() || this.inspector.isPresent();
        final CompletionStage<Optional<Long>> release = needRelease
            ? this.releaseTimestamp(manifest)
                .exceptionally(ex -> {
                    EcsLogger.warn("com.auto1.pantera.docker")
                        .message("Failed to extract release timestamp")
                        .eventCategory("web")
                        .eventAction("manifest_cache")
                        .eventOutcome("failure")
                        .field("repository.name", this.rname)
                        .field("container.image.name", this.name)
                        .field("container.image.hash.all", ref.digest())
                        .error(ex)
                        .field("log.source", "application")
                        .log();
                    return Optional.empty();
                })
            : CompletableFuture.completedFuture(Optional.empty());
        return release.thenCompose(
            rel -> this.finalizeManifestCache(
                ref, variant, manifest, rel, owner, traceId, clientIp, renewal
            )
        );
    }

    /**
     * Finalize manifest caching: save manifest and record events.
     * This method avoids blocking calls by using async composition.
     *
     * @param ref Manifest reference
     * @param variant Negotiated {@code Accept}-variant; the manifest is stored
     *                under {@link ManifestReference#withVariant(ManifestVariant)}
     *                so distinct variants of one tag do not overwrite each other.
     * @param manifest The manifest
     * @param rel Release timestamp from config
     * @param owner Authenticated user login captured from request thread.
     * @param traceId Request trace.id, nullable
     * @param clientIp Request client.ip, nullable
     * @param renewal Whether the cache holds the reference on another
     *  manifest (a tag the origin moved)
     * @return Completion when manifest is saved and events recorded
     * @checkstyle ParameterNumberCheck (10 lines)
     */
    @SuppressWarnings("PMD.ExcessiveParameterList")
    private CompletionStage<Void> finalizeManifestCache(
        final ManifestReference ref,
        final ManifestVariant variant,
        final Manifest manifest,
        final Optional<Long> rel,
        final String owner,
        final String traceId,
        final String clientIp,
        final boolean renewal
    ) {
        // Get inspector release date asynchronously (FIX: removed blocking .join())
        final CompletionStage<Optional<Long>> inspectorReleaseFuture = this.inspector
            .map(ins -> ins.releaseDate(this.name, ref.digest())
                .thenApply(opt -> opt.map(Instant::toEpochMilli))
                .exceptionally(err -> Optional.empty()))
            .orElse(CompletableFuture.completedFuture(Optional.empty()));

        return inspectorReleaseFuture.thenCompose(inspectorRelease -> {
            final Optional<Long> effectiveRelease = rel.isPresent() ? rel : inspectorRelease;
            // Dated before the verdict, which reads the dates. A tag the
            // cache holds on another manifest is dated only once the new
            // manifest is stored under it: when cooldown refuses the new one,
            // the cache keeps serving the old one under the tag, and the tag
            // keeps the old one's date.
            effectiveRelease.ifPresent(
                millis -> this.inspector.ifPresent(ins -> {
                    final Instant instant = Instant.ofEpochMilli(millis);
                    if (!renewal) {
                        ins.recordRelease(this.name, ref.digest(), instant);
                    }
                    ins.recordRelease(this.name, manifest.digest().string(), instant);
                })
            );
            final CompletionStage<Long> sizeFuture = manifest.isManifestList()
                ? resolveManifestListSize(this.origin, manifest)
                : CompletableFuture.completedFuture(
                    manifest.layers().stream().mapToLong(ManifestLayer::size).sum()
                );
            // Asked once the release date is recorded: a verdict of cooldown
            // finds it without a request of its own to the origin.
            return sizeFuture.thenCompose(
                size -> this.copies.stores(this.name, ref, manifest).thenCompose(
                    stores -> {
                        final CompletionStage<Void> res;
                        if (stores) {
                            if (renewal) {
                                effectiveRelease.ifPresent(
                                    millis -> this.inspector.ifPresent(
                                        ins -> ins.recordRelease(
                                            this.name, ref.digest(), Instant.ofEpochMilli(millis)
                                        )
                                    )
                                );
                            }
                            res = this.store(
                                ref, ref.withVariant(variant), manifest, size, effectiveRelease,
                                owner, traceId, clientIp
                            );
                        } else {
                            EcsLogger.debug("com.auto1.pantera.docker")
                                .message("Manifest not cached: cooldown refuses the version")
                                .eventCategory("web")
                                .eventAction("manifest_cache")
                                .field("event.reason", "cooldown_active")
                                .field("repository.name", this.rname)
                                .field("container.image.name", this.name)
                                .field("container.image.hash.all", ref.digest())
                                .field("log.source", "application")
                                .log();
                            res = CompletableFuture.completedFuture(null);
                        }
                        return res;
                    }
                )
            );
        });
    }

    /**
     * Store the manifest in the cache, then queue its artifact_publish
     * event when it was read by a tag.
     *
     * @param ref Manifest reference
     * @param stored Reference the manifest is stored under: its tag link
     *  scoped to the Accept-variant it was read for (WS4-docker.7)
     * @param manifest The manifest
     * @param size Image size in bytes
     * @param release Release timestamp, if known
     * @param owner Authenticated user login captured from request thread
     * @param traceId Request trace.id, nullable
     * @param clientIp Request client.ip, nullable
     * @return Completion when the manifest is stored and its event queued
     * @checkstyle ParameterNumberCheck (5 lines)
     */
    private CompletionStage<Void> store(
        final ManifestReference ref, final ManifestReference stored, final Manifest manifest,
        final long size, final Optional<Long> release, final String owner, final String traceId,
        final String clientIp
    ) {
        return this.cache.manifests().putUnchecked(stored, manifest.content())
            .thenAccept(
                // Queued only once the manifest is in the cache: the
                // publish record describes a completed fetch-and-store.
                done -> this.events.filter(q -> ImageTag.valid(ref.digest()))
                    .ifPresent(
                        queue -> this.queuePublish(
                            queue, ref, stored, size, release, owner, traceId, clientIp
                        )
                    )
            );
    }

    /**
     * Queue the artifact_publish event of a completed fetch-and-store.
     *
     * @param queue Events queue
     * @param ref Manifest reference (a tag)
     * @param stored Reference the manifest was cached under (the tag's
     *  variant-scoped link), whose storage key the event records
     * @param size Image size in bytes
     * @param release Release timestamp, if known
     * @param owner Authenticated user login captured from request thread
     * @param traceId Request trace.id, nullable
     * @param clientIp Request client.ip, nullable
     * @checkstyle ParameterNumberCheck (5 lines)
     */
    private void queuePublish(
        final Queue<ArtifactEvent> queue, final ManifestReference ref,
        final ManifestReference stored, final long size,
        final Optional<Long> release, final String owner, final String traceId,
        final String clientIp
    ) {
        final long created = System.currentTimeMillis();
        // Get owner: 1. From inspector cache (skip UNKNOWN), 2. From request thread, 3. Default
        // Inspector may store UNKNOWN when DockerProxyCooldownSlice resolves the user
        // from pre-auth headers (Bearer token users have no pantera_login there).
        // Filter out UNKNOWN so we fall through to requestOwner from MDC.
        String effectiveOwner = this.inspector
            .flatMap(inspector -> inspector.ownerFor(this.rname, ref.digest()))
            .filter(o -> !ArtifactEvent.DEF_OWNER.equals(o))
            .orElse(null);
        if (effectiveOwner == null || effectiveOwner.isEmpty()) {
            if (owner != null && !owner.isEmpty() && !"anonymous".equals(owner)) {
                effectiveOwner = owner;
            } else {
                effectiveOwner = ArtifactEvent.DEF_OWNER;
            }
        }
        // Bind request-thread context onto the event so the
        // audit log written from DbConsumer (on a worker
        // thread with empty MDC) carries trace.id + client.ip.
        queue.add( // ok: unbounded ConcurrentLinkedDeque (ArtifactEvent queue)
            new ArtifactEvent(
                CacheManifests.REPO_TYPE,
                this.rname,
                effectiveOwner,
                this.name,
                ref.digest(),
                size,
                created,
                release.orElse(null),
                // Relative to the adapter's SubStorage
                // (RegistryRoot.V2) — restore the prefix so the key
                // resolves from the repository root.
                new com.auto1.pantera.asto.Key.From(
                    com.auto1.pantera.docker.asto.RegistryRoot.V2,
                    com.auto1.pantera.docker.asto.Layout
                        .manifest(this.name, stored)
                ).string()
            ).withContext(traceId, clientIp)
        );
    }

    private CompletionStage<Optional<Long>> releaseTimestamp(final Manifest manifest) {
        if (manifest.isManifestList()) {
            // Multi-arch tags (e.g. ubuntu:latest, python:3.12) resolve to
            // an OCI image index / Docker manifest list with no `config`
            // blob. Historically we returned empty here, which caused
            // cooldown to fail-open for every multi-arch image on first
            // pull. Resolve through: fetch the first child (typically
            // linux/amd64) and read its config's `created` timestamp.
            // All children of a single tag share a build run, so any
            // one of them gives a representative release date.
            return this.firstChildReleaseTimestamp(manifest);
        }
        return this.origin.layers().get(manifest.config()).thenCompose(
            blob -> {
                if (blob.isEmpty()) {
                    return CompletableFuture.completedFuture(Optional.empty());
                }
                return blob.get().content()
                    .thenCompose(Content::asBytesFuture)
                    .thenApply(this::extractCreatedTimestamp);
            }
        );
    }

    /**
     * Resolve a manifest list's release timestamp by fetching the first
     * child manifest and reading its image-config {@code created} field.
     * Returns empty on any upstream failure — never throws — so the
     * caller falls through to the existing "no release date → allow"
     * branch rather than blocking on a transient upstream blip.
     *
     * <p>Cost is bounded: the result is cached in
     * {@link DockerProxyCooldownInspector}'s Caffeine cache
     * ({@code maximumSize=10_000}, {@code expireAfterWrite=24h}), so at
     * most one extra upstream pair per {@code image:tag} per day. The
     * child manifest and its config blob are also warmed in the
     * registry cache for the downstream pull.</p>
     */
    private CompletionStage<Optional<Long>> firstChildReleaseTimestamp(
        final Manifest manifestList
    ) {
        final Collection<Digest> children = manifestList.manifestListChildren();
        if (children.isEmpty()) {
            return CompletableFuture.completedFuture(Optional.empty());
        }
        final Digest firstChild = children.iterator().next();
        return this.origin.manifests()
            .get(ManifestReference.from(firstChild))
            .thenCompose(opt -> {
                // Defensive: nested manifest lists are not defined by
                // OCI but some registries emit them. Bail out rather
                // than recurse.
                if (opt.isEmpty() || opt.get().isManifestList()) {
                    return CompletableFuture.<Optional<Long>>completedFuture(Optional.empty());
                }
                return this.releaseTimestamp(opt.get());
            })
            .exceptionally(ex -> {
                EcsLogger.debug("com.auto1.pantera.docker")
                    .message("Could not resolve child manifest for release date")
                    .eventCategory("web")
                    .eventAction("manifest_cache")
                    .field("repository.name", this.rname)
                    .field("container.image.name", this.name)
                    .field("container.image.hash.all", firstChild.string())
                    .field("error.message", ex.getMessage())
                    .field("log.source", "application")
                    .log();
                return Optional.empty();
            });
    }

    private Optional<Long> extractCreatedTimestamp(final byte[] config) {
        try (JsonReader reader = Json.createReader(new ByteArrayInputStream(config))) {
            final JsonObject json = reader.readObject();
            final String created = json.getString("created", null);
            if (created != null && !created.isEmpty()) {
                return Optional.of(Instant.parse(created).toEpochMilli());
            }
        } catch (final DateTimeParseException | JsonException ex) {
            EcsLogger.debug("com.auto1.pantera.docker")
                .message("Unable to parse manifest config `created` field")
                .eventCategory("web")
                .eventAction("manifest_cache")
                .field("repository.name", this.rname)
                .field("container.image.name", this.name)
                .field("error.message", ex.getMessage())
                .field("log.source", "application")
                .log();
        }
        return Optional.empty();
    }

    /**
     * Resolve total size of a manifest list by fetching child manifests
     * from the origin repo and summing their layer sizes.
     *
     * @param repo Repository containing the child manifests
     * @param manifestList The manifest list
     * @return Future with total size in bytes
     */
    private static CompletableFuture<Long> resolveManifestListSize(
        final Repo repo, final Manifest manifestList
    ) {
        final Collection<Digest> children = manifestList.manifestListChildren();
        if (children.isEmpty()) {
            return CompletableFuture.completedFuture(0L);
        }
        CompletableFuture<Long> result = CompletableFuture.completedFuture(0L);
        for (final Digest child : children) {
            result = result.thenCompose(
                running -> repo.manifests()
                    .get(ManifestReference.from(child))
                    .thenApply(opt -> {
                        if (opt.isPresent() && !opt.get().isManifestList()) {
                            return running + opt.get().layers().stream()
                                .mapToLong(ManifestLayer::size).sum();
                        }
                        return running;
                    })
                    .exceptionally(ex -> running)
            );
        }
        return result;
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
            EcsLogger.debug("com.auto1.pantera.docker")
                .message("Failed to record metric")
                .error(ex)
                .field("log.source", "application")
                .log();
        }
    }
}
