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
package com.auto1.pantera.group;

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.asto.Key;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.LocalRefusal;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.RsStatus;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.UpstreamCircuitOpenException;
import com.auto1.pantera.http.cache.NegativeCache;
import com.auto1.pantera.http.context.ContextualExecutor;
import com.auto1.pantera.http.resilience.SingleFlight;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.log.EcsLogger;
import com.auto1.pantera.http.log.RequestReasons;
import io.micrometer.core.instrument.DistributionSummary;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Maven-specific group slice with sequential-first metadata fetch.
 *
 * <p>For maven-metadata.xml requests:
 * <ul>
 *   <li>Tries members sequentially in declared order; returns the first
 *       successful response (cooldown-filtered).</li>
 *   <li>Caches the filtered winning bytes per node (10 minute TTL,
 *       invalidated by cooldown package events — see
 *       {@link GroupMetadataCache}).</li>
 *   <li>A member answering with Pantera's cooldown verdict (the
 *       {@code X-Pantera-Cooldown} marker, e.g. the all-versions-blocked
 *       403) ends the walk: the verdict is relayed verbatim, never cached,
 *       never replaced by stale bytes.</li>
 *   <li>A member whose cooldown could not check
 *       ({@code X-Pantera-Cooldown: unavailable}) does not end the walk:
 *       its refusal is kept and the next member is asked. It is the
 *       group's answer only when no member serves the metadata; it is never
 *       cached, never remembered as a miss, never replaced by stale
 *       bytes.</li>
 *   <li>If no member returns 200, falls back to last-known-good stale
 *       cache, otherwise 404.</li>
 * </ul>
 *
 * <p><b>v2.2.0 BREAKING:</b> previously this slice fanned out to ALL members
 * in parallel and merged every member's {@code maven-metadata.xml} version
 * list into a union. That added per-request upstream amplification with no
 * real benefit — in well-organised configs (the only kind we support) the
 * chance two members both serve the same artifact is near-zero, member
 * namespaces are disjoint, and merge collisions land back on whichever
 * member would have answered first anyway. JFrog Artifactory and Sonatype
 * Nexus virtual repos behave the same way (sequential-first, no merge).
 * Cooldown filtering is preserved on the single winning response so blocked
 * versions still never reach the client.
 *
 * <p>For all other requests:
 * <ul>
 *   <li>Returns first successful response (standard group behavior via
 *       {@link Slice} delegate).</li>
 * </ul>
 *
 * @since 1.0
 */
public final class MavenGroupSlice implements Slice {

    /**
     * Delegate group slice for non-metadata requests.
     */
    private final Slice delegate;

    /**
     * Member repository names.
     */
    private final List<String> members;

    /**
     * Names of the members that are proxy repositories.
     */
    private final Set<String> proxies;

    /**
     * Slice resolver for getting member slices.
     */
    private final SliceResolver resolver;

    /**
     * Server port.
     */
    private final int port;

    /**
     * Group repository name.
     */
    private final String group;

    /**
     * Nesting depth.
     */
    private final int depth;

    /**
     * Two-tier metadata cache (L1: Caffeine, L2: Valkey).
     */
    private final GroupMetadataCache metadataCache;

    /**
     * In-flight metadata fetches keyed by {@code group:path}.
     *
     * <p>Serves as a request coalescer: when N concurrent requests arrive for
     * the same {@code maven-metadata.xml} with a cold L1+L2 cache, the first
     * installs a gate inside the {@link SingleFlight} and runs the full
     * N-member fanout + merge.  Late arrivals park on the gate and retry
     * {@link #response} once the leader completes.  On retry the L1 cache is
     * warm, so followers return immediately without touching the network.
     * The combination of coalescer + two-tier cache collapses a thundering
     * herd of N concurrent misses into exactly ONE upstream fanout + merge —
     * same pattern as {@code GroupResolver#proxyOnlyFanout}.
     *
     * <p>This coalescer deliberately does NOT share the winning {@link Response}
     * object across callers: {@link Content} is a one-shot reactive stream
     * that cannot be subscribed to twice.  Instead followers re-enter
     * {@code response()} and read the freshly-populated cache.
     *
     * <p>{@link SingleFlight} replaces the hand-rolled {@code ConcurrentHashMap}
     * dance from commit {@code b37deea2} — see §6.4 of
     * {@code docs/analysis/v2.2-target-architecture.md} and A6/A7/A8/A9 in
     * {@code v2.1.3-architecture-review.md}.
     */
    private final SingleFlight<String, Void> inFlightMetadataFetches =
        new SingleFlight<>(
            Duration.ofMinutes(5),
            10_000,
            ContextualExecutor.contextualize(ForkJoinPool.commonPool())
        );

    /**
     * Constructor.
     * @param delegate Delegate group slice
     * @param group Group repository name
     * @param members Member repository names
     * @param resolver Slice resolver
     * @param port Server port
     * @param depth Nesting depth
     */
    public MavenGroupSlice(
        final Slice delegate,
        final String group,
        final List<String> members,
        final SliceResolver resolver,
        final int port,
        final int depth
    ) {
        this(delegate, group, members, resolver, port, depth,
            new GroupMetadataCache(group), "maven-group");
    }

    /**
     * Constructor with injectable cache (for testing).
     * @param delegate Delegate group slice
     * @param group Group repository name
     * @param members Member repository names
     * @param resolver Slice resolver
     * @param port Server port
     * @param depth Nesting depth
     * @param cache Group metadata cache to use
     */
    public MavenGroupSlice(
        final Slice delegate,
        final String group,
        final List<String> members,
        final SliceResolver resolver,
        final int port,
        final int depth,
        final GroupMetadataCache cache
    ) {
        this(delegate, group, members, resolver, port, depth, cache, "maven-group");
    }

    /**
     * Constructor of a group that knows none of its members to be a proxy.
     *
     * @param delegate Delegate group slice
     * @param group Group repository name
     * @param members Member repository names
     * @param resolver Slice resolver
     * @param port Server port
     * @param depth Nesting depth
     * @param cache Group metadata cache to use
     * @param repoType Repo type ("maven-group" or "gradle-group")
     */
    public MavenGroupSlice(
        final Slice delegate,
        final String group,
        final List<String> members,
        final SliceResolver resolver,
        final int port,
        final int depth,
        final GroupMetadataCache cache,
        final String repoType
    ) {
        this(delegate, group, members, resolver, port, depth, cache, repoType, Set.of());
    }

    /** Repo type ("maven-group" / "gradle-group") — used only for audit records. */
    private final String repoType;

    /**
     * Full constructor.
     *
     * <p>Cooldown is deliberately NOT a group concern — it is a proxy-repo
     * feature. Each {@code -proxy} member filters its own
     * {@code maven-metadata.xml} (see {@code CachedProxySlice.handleMetadata})
     * and records blocks under ITS repo identity. A group only relays the
     * winning member's already-filtered metadata; it never runs cooldown nor
     * persists blocks under its own name. The sequential-first walk serves a
     * single winner (no cross-member merge), so a proxy winner is already
     * filtered and a hosted winner's versions are first-party — both correct
     * to serve verbatim.
     *
     * @param delegate Delegate group slice
     * @param group Group repository name
     * @param members Member repository names
     * @param resolver Slice resolver
     * @param port Server port
     * @param depth Nesting depth
     * @param cache Group metadata cache to use
     * @param repoType Repo type ("maven-group" or "gradle-group")
     * @param proxies Names of the members that are proxy repositories: one
     *  of them failing or being skipped does not fail the group, see
     *  {@link #walkTerminal}
     */
    public MavenGroupSlice(
        final Slice delegate,
        final String group,
        final List<String> members,
        final SliceResolver resolver,
        final int port,
        final int depth,
        final GroupMetadataCache cache,
        final String repoType,
        final Set<String> proxies
    ) {
        this.proxies = Set.copyOf(proxies);
        this.delegate = delegate;
        this.group = group;
        this.members = members;
        this.resolver = resolver;
        this.port = port;
        this.depth = depth;
        this.metadataCache = cache;
        this.repoType = repoType;
    }

    @Override
    public CompletableFuture<Response> response(
        final RequestLine line,
        final Headers headers,
        final Content body
    ) {
        final String path = line.uri().getPath();
        final String method = line.method().value();

        // Only merge metadata for GET requests
        if ("GET".equals(method) && path.endsWith("maven-metadata.xml")) {
            return mergeMetadata(line, headers, body, path);
        }

        // Handle checksum requests for merged metadata: every sidecar must be
        // the digest of the bytes this group serves for the metadata, so none
        // of them may be forwarded to a member (whose answer would describe
        // different bytes, or be the metadata XML itself).
        if ("GET".equals(method) && metadataChecksumAlgorithm(path).isPresent()) {
            return handleChecksumRequest(line, headers, body, path);
        }

        // All other requests use standard group behavior
        return delegate.response(line, headers, body);
    }

    /**
     * JCA digest algorithm of a {@code maven-metadata.xml} checksum sidecar.
     * @param path Request path
     * @return Algorithm name, or empty when the path is not a metadata sidecar
     */
    private static java.util.Optional<String> metadataChecksumAlgorithm(final String path) {
        final String algorithm;
        if (path.endsWith("maven-metadata.xml.sha1")) {
            algorithm = "SHA-1";
        } else if (path.endsWith("maven-metadata.xml.md5")) {
            algorithm = "MD5";
        } else if (path.endsWith("maven-metadata.xml.sha256")) {
            algorithm = "SHA-256";
        } else if (path.endsWith("maven-metadata.xml.sha512")) {
            algorithm = "SHA-512";
        } else {
            algorithm = null;
        }
        return java.util.Optional.ofNullable(algorithm);
    }

    /**
     * Handle checksum requests for merged metadata.
     * Computes checksum of the merged metadata and returns it.
     */
    private CompletableFuture<Response> handleChecksumRequest(
        final RequestLine line,
        final Headers headers,
        final Content body,
        final String path
    ) {
        // Determine checksum type
        final String algorithm = metadataChecksumAlgorithm(path).orElseThrow();
        final String metadataPath = path.substring(0, path.lastIndexOf('.'));

        // Get merged metadata from cache or merge it
        final RequestLine metadataLine = new RequestLine(
            line.method(),
            URI.create(metadataPath),
            line.version()
        );

        return mergeMetadata(metadataLine, headers, body, metadataPath)
            .thenApply(metadataResponse -> {
                if (metadataResponse.status() != RsStatus.OK) {
                    // No metadata to digest (cooldown verdict, 404, error):
                    // relay the metadata answer instead of a 200 checksum
                    // of an error body.
                    return CompletableFuture.completedFuture(metadataResponse);
                }
                // Extract body from metadata response
                return metadataResponse.body().asBytesFuture()
                    .thenApply(metadataBytes -> {
                        try {
                            // Compute checksum
                            final java.security.MessageDigest digest = java.security.MessageDigest.getInstance(
                                algorithm
                            );
                            final byte[] checksumBytes = digest.digest(metadataBytes);

                            // Convert to hex string
                            final String hex = java.util.HexFormat.of().formatHex(checksumBytes);

                            return ResponseBuilder.ok()
                                .header("Content-Type", "text/plain")
                                .body(hex.getBytes(java.nio.charset.StandardCharsets.UTF_8))
                                .build();
                        } catch (java.security.NoSuchAlgorithmException e) {
                            EcsLogger.error("com.auto1.pantera.group")
                                .requestContext(headers)
                                .message("Failed to compute checksum")
                                .eventCategory("web")
                                .eventAction("checksum_compute")
                                .eventOutcome("failure")
                                .field("url.path", path)
                                .error(e)
                                .field("log.source", "application")
                                .log();
                            return ResponseBuilder.internalError()
                                .textBody("Failed to compute checksum")
                                .build();
                        }
                    });
            })
            .thenCompose(future -> future);
    }

    /**
     * Merge maven-metadata.xml from all members.
     *
     * <p>Fast path: L1/L2 cache hit → return cached bytes.  Slow path: miss →
     * coalesce concurrent callers through the in-flight {@link SingleFlight}
     * so exactly one leader does the N-member fanout + merge while followers
     * park on the leader's gate and re-enter {@code response()} once the
     * cache is warm.  See {@code GroupSlice#proxyOnlyFanout} for the same
     * pattern.
     */
    private CompletableFuture<Response> mergeMetadata(
        final RequestLine line,
        final Headers headers,
        final Content body,
        final String path
    ) {
        final String cacheKey = path;

        // Check two-tier cache (L1 then L2 if miss)
        return this.metadataCache.get(cacheKey).thenCompose(cached -> {
            if (cached.isPresent()) {
                // Cache HIT (L1 or L2)
                EcsLogger.debug("com.auto1.pantera.group")
                    .requestContext(headers)
                    .message("Returning cached merged metadata (cache hit)")
                    .eventCategory("web")
                    .eventAction("metadata_merge")
                    .eventOutcome("success")
                    .field("repository.name", this.group)
                    .field("url.path", path)
                    .field("log.source", "application")
                    .log();
                // The merged bytes were cooldown-filtered when the leader
                // computed them, but the filtered-version detail did not
                // survive the byte-only cache — audit the listing view with
                // the detail-unknown variant so cache hits are not an audit
                // blind spot.
                com.auto1.pantera.http.log.RequestContextHeaders.bindToMdc(headers);
                final com.auto1.pantera.audit.AuditContext hitCtx =
                    new com.auto1.pantera.audit.AuditContext(headers);
                final String hitPkg =
                    new com.auto1.pantera.maven.cooldown.MavenMetadataCoordinates()
                        .packageName(path)
                        .orElse(path);
                com.auto1.pantera.audit.AuditLogger.resolutionDetailUnknown(
                    hitCtx, this.repoType, this.group, hitPkg,
                    new com.auto1.pantera.http.headers.Login(headers).getValue(),
                    "group merged-metadata cache"
                );
                return CompletableFuture.completedFuture(
                    ResponseBuilder.ok()
                        .header("Content-Type", "application/xml")
                        .body(cached.get())
                        .build()
                );
            }

            if (this.metadataCache.knownMiss(cacheKey)) {
                return CompletableFuture.completedFuture(this.rememberedMiss(headers, path));
            }

            // Cache MISS: coalesce concurrent callers so only one does the
            // N-member fanout + merge. Leader-vs-follower is distinguished by
            // a flag the loader sets on the caller's thread (Caffeine runs
            // the bifunction synchronously for the first absent key). The
            // leader does the real fetch + merge and returns the Response
            // directly; followers park on the gate and re-enter response()
            // once the L1 cache is warm — same pattern as
            // {@code GroupSlice#proxyOnlyFanout}. SingleFlight handles zombie
            // eviction and stack-flat completion (A6/A7/A8/A9, WI-05).
            final String dedupKey = this.group + ":" + path;
            final boolean[] isLeader = {false};
            final CompletableFuture<Void> leaderGate = new CompletableFuture<>();
            final CompletableFuture<Void> gate = this.inFlightMetadataFetches.load(
                dedupKey,
                () -> {
                    isLeader[0] = true;
                    return leaderGate;
                }
            );
            if (isLeader[0]) {
                return fetchAndMergeFromMembers(line, headers, path, cacheKey)
                    .whenComplete(
                        (resp, err) -> leaderGate.complete(null)
                    );
            }
            EcsLogger.debug("com.auto1.pantera.group")
                .requestContext(headers)
                .message("Coalescing with in-flight metadata fetch")
                .eventCategory("web")
                .eventAction("metadata_fetch_coalesce")
                .field("repository.name", this.group)
                .field("url.path", path)
                .field("log.source", "application")
                .log();
            // Follower: re-enter response() once the gate resolves. Swallow
            // any exception the gate might carry — the L1/L2 cache is the
            // source of truth on retry.
            return gate.exceptionally(err -> null).thenCompose(
                ignored -> this.response(line, headers, body)
            );
        });
    }

    /**
     * Try members in declared order; return the first successful response
     * (cooldown-filtered) as the group's authoritative
     * {@code maven-metadata.xml}. Only the coalescer leader runs this path;
     * followers re-enter {@link #response} after the leader populates the
     * cache.
     *
     * <p>v2.2.0 sequential-first replacement for the previous fanout+merge —
     * see class javadoc. Cooldown filter applies to the single winning
     * response so behaviour is unchanged from a client perspective for the
     * 99 %+ of artifacts that live in a single member.
     */
    private CompletableFuture<Response> fetchAndMergeFromMembers(
        final RequestLine line,
        final Headers headers,
        final String path,
        final String cacheKey
    ) {
        // CRITICAL: Consume original body to prevent OneTimePublisher errors.
        // GET requests for maven-metadata.xml have empty bodies, but Content
        // is still reference-counted.
        return CompletableFuture.completedFuture((byte[]) null).thenCompose(ignored -> {
            final long fetchStartTime = System.currentTimeMillis();
            final MetadataWalk walk = new MetadataWalk(this.metadataCache.startWalk(cacheKey));
            return tryMembersSequentially(line, headers, path, cacheKey, 0, fetchStartTime, walk)
                .whenComplete((resp, err) -> walk.abandon())
                .exceptionally(err -> {
                    final Throwable cause = err.getCause() != null ? err.getCause() : err;
                    EcsLogger.error("com.auto1.pantera.group")
                        .requestContext(headers)
                        .message("Failed to fetch metadata sequentially")
                        .eventCategory("web")
                        .eventAction("metadata_fetch")
                        .eventOutcome("failure")
                        .field("repository.name", this.group)
                        .field("url.path", path)
                        .error(cause)
                        .field("log.source", "application")
                        .log();
                    return ResponseBuilder.internalError()
                        .textBody("Failed to fetch metadata")
                        .build();
                });
        });
    }

    /**
     * Sequentially try {@code members[idx]}; on 200 apply the cooldown filter
     * + cache, on 404/5xx drain the body and recurse to the next member.
     * Once the index walks past the end, fall back to the last-known-good
     * stale cache, then 404.
     */
    private CompletableFuture<Response> tryMembersSequentially(
        final RequestLine line,
        final Headers headers,
        final String path,
        final String cacheKey,
        final int idx,
        final long fetchStartTime,
        final MetadataWalk walk
    ) {
        if (idx >= this.members.size()) {
            final java.util.Optional<Response> refused = walk.unavailable();
            if (refused.isPresent()) {
                // A member could not check cooldown and no member served
                // the metadata: its refusal is the answer, nothing is
                // remembered.
                walk.abandon();
                return CompletableFuture.completedFuture(refused.get());
            }
            return staleFallbackOrNotFound(headers, path, cacheKey, fetchStartTime)
                .thenApply(answer -> this.walkTerminal(walk, answer, headers, path));
        }
        final String member = this.members.get(idx);
        final Slice memberSlice = this.resolver.slice(
            new Key.From(member), this.port, this.depth + 1
        );
        // Member slices are wrapped in TrimPathSlice which expects paths
        // with the member name as the first segment.
        final RequestLine memberLine = rewritePath(line, member);
        return GroupResolver.noted(
            memberSlice.response(memberLine, dropFullPathHeader(headers), Content.EMPTY),
            headers
        )
            .thenCompose(resp -> {
                if (GroupResolver.isCooldownUnavailable(resp)) {
                    // Its cooldown could not check: not the group's answer
                    // while a later member may serve the metadata. Kept for
                    // the end of the walk.
                    EcsLogger.info("com.auto1.pantera.group")
                        .requestContext(headers)
                        .message("Member cannot check cooldown for metadata; trying next")
                        .eventCategory("web")
                        .eventAction("metadata_fetch")
                        .eventOutcome("failure")
                        .field("event.reason", "cooldown_unavailable")
                        .field("repository.name", this.group)
                        .field("member.name", member)
                        .field("http.response.status_code", resp.status().code())
                        .field("url.path", path)
                        .field("log.source", "application")
                        .log();
                    return resp.body().asBytesFuture()
                        .exceptionally(err -> new byte[0])
                        .thenCompose(bytes -> {
                            walk.noteUnavailable(resp, bytes);
                            return tryMembersSequentially(
                                line, headers, path, cacheKey, idx + 1, fetchStartTime, walk
                            );
                        });
                }
                if (isCooldownVerdict(resp)) {
                    // The member's own cooldown verdict (e.g. every version
                    // blocked) is authoritative for the whole group: a later
                    // member must not serve the blocked versions and stale
                    // bytes must not mask the verdict. Relay it verbatim;
                    // never cache it.
                    EcsLogger.info("com.auto1.pantera.group")
                        .requestContext(headers)
                        .message("Member returned a cooldown verdict for metadata; relaying it")
                        .eventCategory("web")
                        .eventAction("metadata_fetch")
                        .eventOutcome("failure")
                        .field("event.reason", "cooldown_active")
                        .field("repository.name", this.group)
                        .field("member.name", member)
                        .field("http.response.status_code", resp.status().code())
                        .field("url.path", path)
                        .field("log.source", "application")
                        .log();
                    return CompletableFuture.completedFuture(resp);
                }
                if (resp.status() == RsStatus.OK) {
                    return readResponseBody(resp.body())
                        .thenCompose(rawBytes -> {
                            this.recordMemberBodySize(rawBytes.length);
                            return auditMetadataResolution(path, rawBytes, headers)
                                .thenApply(memberBytes -> {
                                    final long fetchDuration =
                                        System.currentTimeMillis() - fetchStartTime;
                                    // Cache the winning member's bytes so late
                                    // callers + the L2 cache see the same
                                    // (member-filtered) view. Cooldown was
                                    // applied by the proxy member, not here.
                                    MavenGroupSlice.this.metadataCache.put(
                                        cacheKey, memberBytes
                                    );
                                    recordMetadataOperation("fetch", fetchDuration);
                                    if (fetchDuration > 500) {
                                        EcsLogger.debug("com.auto1.pantera.group")
                                            .requestContext(headers)
                                            .message("Slow sequential metadata fetch")
                                            .eventCategory("web")
                                            .eventAction("metadata_fetch")
                                            .eventOutcome("success")
                                            .field("repository.name", this.group)
                                            .field("url.path", path)
                                            .field("event.duration", fetchDuration)
                                            .field("member.name", member)
                                            .field("log.source", "application")
                                            .log();
                                    }
                                    return ResponseBuilder.ok()
                                        .header("Content-Type", "application/xml")
                                        .body(memberBytes)
                                        .build();
                                });
                        });
                }
                // Non-OK: drain body to release upstream connection, then
                // recurse to the next member. 404 is normal (artifact not
                // present in this member); 5xx logs at WARN and falls
                // through identically — the next member may still answer.
                if (!walk.note(resp, this.proxies.contains(member))) {
                    EcsLogger.warn("com.auto1.pantera.group")
                        .requestContext(headers)
                        .message("Member returned non-OK status; trying next")
                        .eventCategory("web")
                        .eventAction("metadata_fetch")
                        .eventOutcome("failure")
                        .field("repository.name", this.group)
                        .field("member.name", member)
                        .field("http.response.status_code", resp.status().code())
                        .field("url.path", path)
                        .field("log.source", "http")
                        .log();
                }
                return resp.body().asBytesFuture()
                    .thenCompose(drained -> tryMembersSequentially(
                        line, headers, path, cacheKey, idx + 1, fetchStartTime, walk
                    ));
            })
            .exceptionally(err -> {
                walk.threw(this.proxies.contains(member));
                EcsLogger.warn("com.auto1.pantera.group")
                    .requestContext(headers)
                    .message("Member fetch threw; trying next: " + member)
                    .eventCategory("web")
                    .eventAction("metadata_fetch")
                    .eventOutcome("failure")
                    .field("repository.name", this.group)
                    .field("member.name", member)
                    .field("url.path", path)
                    .error(err)
                    .field("log.source", "application")
                    .log();
                return null;
            })
            .thenCompose(resp -> {
                if (resp != null) {
                    return CompletableFuture.completedFuture(resp);
                }
                // Exception path collapsed to null — try next.
                return tryMembersSequentially(
                    line, headers, path, cacheKey, idx + 1, fetchStartTime, walk
                );
            });
    }

    /**
     * Answer for a path remembered as a miss: 404 without asking a member.
     */
    private Response rememberedMiss(final Headers headers, final String path) {
        EcsLogger.debug("com.auto1.pantera.group")
            .requestContext(headers)
            .message("Metadata is a remembered miss, returning 404 without a member walk")
            .eventCategory("web")
            .eventAction("group_negative_cache_hit")
            .field("repository.name", this.group)
            .field("url.path", path)
            .field("log.source", "application")
            .log();
        RequestReasons.instance().note(headers, RequestReasons.NEGATIVE_CACHE);
        return ResponseBuilder.notFound().build();
    }

    /**
     * Answer of a walk no member won, by the rules {@code GroupResolver}
     * applies to artifacts. Stale bytes, when there are any, are served as
     * before. Without them: when a member said the metadata is absent and
     * every member that failed or was not asked is a proxy, it is a 404 an
     * outer group must not remember — an unreachable proxy does not fail the
     * group. Otherwise a member that failed makes it a 502; a member
     * that was not asked (its upstream circuit is open, its bulkhead has no
     * free permit) makes it a 503 with {@code Retry-After} and the refusal
     * marker; a member that answered without saying the metadata is absent
     * makes it a 404 an outer group must not remember; and only when every
     * member answered an authoritative 404 is the miss remembered.
     *
     * @param walk What the members answered
     * @param answer Stale bytes, or the 404 of {@link #staleFallbackOrNotFound}
     * @param headers Request headers
     * @param path Request path
     * @return Answer of the group
     */
    private Response walkTerminal(
        final MetadataWalk walk, final Response answer, final Headers headers, final String path
    ) {
        final Response result;
        if (answer.status() != RsStatus.NOT_FOUND) {
            walk.abandon();
            result = answer;
        } else if (walk.onlyProxiesUnreachable()) {
            // A member said "not found" and every member that failed or was
            // not asked is a proxy: an unreachable proxy does not fail the
            // group. The 404 is marked so nobody remembers it.
            walk.abandon();
            if (walk.refused.get()) {
                RequestReasons.instance().note(headers, RequestReasons.CIRCUIT_OPEN);
            }
            result = ResponseBuilder.notFound()
                .header(NegativeCache.SKIP_HEADER, "true")
                .build();
        } else if (walk.failed.get()) {
            walk.abandon();
            result = ResponseBuilder.from(RsStatus.BAD_GATEWAY).build();
        } else if (walk.refused.get()) {
            walk.abandon();
            result = this.membersUnavailable(walk, headers, path);
        } else if (walk.unverified.get()) {
            walk.abandon();
            result = ResponseBuilder.notFound()
                .header(NegativeCache.SKIP_HEADER, "true")
                .build();
        } else {
            walk.missing();
            result = answer;
        }
        return result;
    }

    /**
     * 503 of a walk in which nobody answered and at least one member was
     * not asked. Never a 404: that asserts absence and would be remembered.
     */
    private Response membersUnavailable(
        final MetadataWalk walk, final Headers headers, final String path
    ) {
        final long retry = Math.max(5L, walk.retryAfter.get());
        RequestReasons.instance().note(headers, RequestReasons.CIRCUIT_OPEN);
        EcsLogger.warn("com.auto1.pantera.group")
            .requestContext(headers)
            .message(
                "No member has the metadata and at least one is circuit-open or without"
                    + " a free permit — returning 503, Retry-After " + retry + "s"
            )
            .eventCategory("network")
            .eventAction("group_all_members_circuit_open")
            .eventOutcome("failure")
            .field("event.reason", "circuit_open")
            .field("repository.name", this.group)
            .field("url.path", path)
            .field("http.response.status_code", RsStatus.SERVICE_UNAVAILABLE.code())
            .requestContext(headers)
            .field("log.source", "application")
            .log();
        return ResponseBuilder.from(RsStatus.SERVICE_UNAVAILABLE)
            .header("Retry-After", Long.toString(retry))
            .header(UpstreamCircuitOpenException.HEADER, "true")
            .textBody("All group members are temporarily unavailable")
            .build();
    }

    /**
     * What the members of one metadata walk answered.
     */
    private static final class MetadataWalk {

        /**
         * The cache's handle of the walk.
         */
        private final GroupMetadataCache.Walk handle;

        /**
         * The handle was finished.
         */
        private final AtomicBoolean finished = new AtomicBoolean();

        /**
         * A member answered 5xx or 429, or threw.
         */
        private final AtomicBoolean failed = new AtomicBoolean();

        /**
         * A member was not asked: circuit open or bulkhead full.
         */
        private final AtomicBoolean refused = new AtomicBoolean();

        /**
         * A member answered neither the metadata nor an authoritative 404.
         */
        private final AtomicBoolean unverified = new AtomicBoolean();

        /**
         * A member answered 404.
         */
        private final AtomicBoolean absent = new AtomicBoolean();

        /**
         * A member that is no proxy failed or was not asked: it may hold
         * the metadata. Also set by a full bulkhead, which clears in a
         * moment and keeps its 503.
         */
        private final AtomicBoolean hosted = new AtomicBoolean();

        /**
         * Largest {@code Retry-After} of a refusal, seconds.
         */
        private final AtomicLong retryAfter = new AtomicLong();

        /**
         * First refusal of a member whose cooldown could not check.
         */
        private final java.util.concurrent.atomic.AtomicReference<Response> refusal =
            new java.util.concurrent.atomic.AtomicReference<>();

        MetadataWalk(final GroupMetadataCache.Walk handle) {
            this.handle = handle;
        }

        /**
         * Keep the first refusal of a member whose cooldown could not check.
         * @param resp Member answer
         * @param bytes Its body, read
         */
        void noteUnavailable(final Response resp, final byte[] bytes) {
            this.refusal.compareAndSet(
                null, new Response(resp.status(), resp.headers(), new Content.From(bytes))
            );
        }

        /**
         * The kept refusal of a member whose cooldown could not check.
         * @return Answer, empty when no member refused that way
         */
        java.util.Optional<Response> unavailable() {
            return java.util.Optional.ofNullable(this.refusal.get());
        }

        /**
         * Note a member's non-2xx answer.
         * @param resp Answer
         * @param proxy Whether the member is a proxy repository
         * @return True when the answer is no failure of the member: a 404
         *  or a request Pantera itself refused to forward
         */
        boolean note(final Response resp, final boolean proxy) {
            final RsStatus status = resp.status();
            final boolean quiet;
            if (status == RsStatus.NOT_FOUND) {
                this.absent.set(true);
                if (!resp.headers().values(NegativeCache.SKIP_HEADER).isEmpty()) {
                    this.unverified.set(true);
                }
                quiet = true;
            } else if (new LocalRefusal(resp).present()) {
                this.refused.set(true);
                this.hosted.compareAndSet(false, !proxy || new LocalRefusal(resp).bulkhead());
                this.retryAfter.accumulateAndGet(
                    GroupResolver.parseRetryAfterSeconds(resp), Math::max
                );
                quiet = true;
            } else if (status.serverError() || status == RsStatus.TOO_MANY_REQUESTS) {
                this.failed.set(true);
                this.hosted.compareAndSet(false, !proxy);
                quiet = false;
            } else {
                this.unverified.set(true);
                quiet = false;
            }
            return quiet;
        }

        /**
         * A member threw.
         * @param proxy Whether the member is a proxy repository
         */
        void threw(final boolean proxy) {
            this.failed.set(true);
            this.hosted.compareAndSet(false, !proxy);
        }

        /**
         * Whether the walk ends in "not found" although members did not
         * answer: a member said 404, and every member that failed or was
         * not asked is a proxy.
         * @return True when the group answers a 404 nobody remembers
         */
        boolean onlyProxiesUnreachable() {
            return (this.failed.get() || this.refused.get())
                && this.absent.get() && !this.hosted.get();
        }

        /**
         * Every member answered an authoritative 404: remember the miss.
         */
        void missing() {
            if (this.finished.compareAndSet(false, true)) {
                this.handle.finish(true);
            }
        }

        /**
         * End the walk without remembering anything. No-op once ended.
         */
        void abandon() {
            if (this.finished.compareAndSet(false, true)) {
                this.handle.finish(false);
            }
        }
    }

    /**
     * All members exhausted: return last-known-good stale bytes if the L2
     * cache has them, otherwise 404. The stale read may answer on a Valkey
     * thread, so both records are correlated from the request's headers.
     */
    private CompletableFuture<Response> staleFallbackOrNotFound(
        final Headers headers,
        final String path,
        final String cacheKey,
        final long fetchStartTime
    ) {
        final long fetchDuration = System.currentTimeMillis() - fetchStartTime;
        return this.metadataCache.getStale(cacheKey)
            .thenApply(stale -> {
                if (stale.isPresent()) {
                    EcsLogger.warn("com.auto1.pantera.group")
                        .requestContext(headers)
                        .message("Returning stale metadata (all members 404)")
                        .eventCategory("web")
                        .eventAction("metadata_fetch")
                        .eventOutcome("success")
                        .field("event.reason", "stale_cache_fallback")
                        .field("repository.name", this.group)
                        .field("url.path", path)
                        .field("event.duration", fetchDuration)
                        .field("log.source", "application")
                        .log();
                    return ResponseBuilder.ok()
                        .header("Content-Type", "application/xml")
                        .body(stale.get())
                        .build();
                }
                EcsLogger.debug("com.auto1.pantera.group")
                    .requestContext(headers)
                    .message("No member returned metadata and no stale fallback")
                    .eventCategory("web")
                    .eventAction("metadata_fetch")
                    .eventOutcome("failure")
                    .field("repository.name", this.group)
                    .field("url.path", path)
                    .field("event.duration", fetchDuration)
                    .field("log.source", "application")
                    .log();
                return ResponseBuilder.notFound().build();
            });
    }

    /**
     * Emit the group's {@code artifact_resolution} audit record for a served
     * metadata listing and return the winning member's bytes verbatim.
     *
     * <p>The group performs NO cooldown filtering: cooldown is a proxy-repo
     * feature and each {@code -proxy} member already filtered its own
     * {@code maven-metadata.xml} (recording any block under the member's repo
     * identity). This method only satisfies the audit taxonomy — every
     * metadata listing view emits exactly one {@code artifact_resolution}
     * record — and relays the member bytes unchanged.
     *
     * @param path Request path (for the audited package coordinate)
     * @param mergedBytes The winning member's metadata bytes
     * @param headers Request headers (for trace/client-ip + owner)
     * @return The member bytes, unchanged
     */
    private CompletableFuture<byte[]> auditMetadataResolution(
        final String path, final byte[] mergedBytes, final Headers headers
    ) {
        final String pkg = new com.auto1.pantera.maven.cooldown.MavenMetadataCoordinates()
            .packageName(path)
            .orElse(path);
        // Capture correlation context before the audit emit — the audit record
        // must reflect this request, not whatever the worker thread has bound.
        com.auto1.pantera.http.log.RequestContextHeaders.bindToMdc(headers);
        com.auto1.pantera.audit.AuditLogger.resolutionDetailUnknown(
            new com.auto1.pantera.audit.AuditContext(headers),
            this.repoType, this.group, pkg,
            new com.auto1.pantera.http.headers.Login(headers).getValue(),
            "group relays member metadata verbatim; cooldown is enforced by proxy members"
        );
        return CompletableFuture.completedFuture(mergedBytes);
    }

    /**
     * Whether a member answered with Pantera's own cooldown verdict (any
     * status carrying the {@code X-Pantera-Cooldown} marker).
     *
     * @param resp Member response
     * @return True for a cooldown verdict
     */
    private static boolean isCooldownVerdict(final Response resp) {
        return !resp.headers().values(
            com.auto1.pantera.cooldown.response.CooldownResponseFactory.HEADER
        ).isEmpty();
    }

    /**
     * Alert-only histogram of per-member metadata body size. Never
     * rejects; outliers are surfaced via the histogram's high quantiles.
     * No-op when {@link com.auto1.pantera.metrics.MicrometerMetrics} is
     * not initialised (e.g. unit tests).
     */
    private void recordMemberBodySize(final long bytes) {
        if (!com.auto1.pantera.metrics.MicrometerMetrics.isInitialized()) {
            return;
        }
        DistributionSummary.builder("pantera.maven.group.member_metadata_size_bytes")
            .description("Maven group member maven-metadata.xml body size (alert-only)")
            .baseUnit("bytes")
            .tags("repo_name", this.group)
            .register(
                com.auto1.pantera.metrics.MicrometerMetrics.getInstance().getRegistry()
            )
            .record(bytes);
    }

    /**
     * Read entire response body into byte array.
     */
    private CompletableFuture<byte[]> readResponseBody(final Content content) {
        final ByteArrayOutputStream baos = new ByteArrayOutputStream();
        final CompletableFuture<byte[]> result = new CompletableFuture<>();
        
        content.subscribe(new org.reactivestreams.Subscriber<>() {
            private org.reactivestreams.Subscription subscription;
            
            @Override
            public void onSubscribe(final org.reactivestreams.Subscription sub) {
                this.subscription = sub;
                sub.request(Long.MAX_VALUE);
            }
            
            @Override
            public void onNext(final ByteBuffer buffer) {
                final byte[] bytes = new byte[buffer.remaining()];
                buffer.get(bytes);
                try {
                    baos.write(bytes);
                } catch (Exception e) {
                    result.completeExceptionally(e);
                    this.subscription.cancel();
                }
            }
            
            @Override
            public void onError(final Throwable err) {
                result.completeExceptionally(err);
            }
            
            @Override
            public void onComplete() {
                result.complete(baos.toByteArray());
            }
        });
        
        return result;
    }

    /**
     * Drop X-FullPath header to avoid recursion detection issues.
     */
    private static Headers dropFullPathHeader(final Headers headers) {
        return new Headers(
            headers.asList().stream()
                .filter(h -> !"X-FullPath".equalsIgnoreCase(h.getKey()))
                .toList()
        );
    }

    /**
     * Rewrite request path to include member repository name.
     *
     * <p>Member slices are wrapped in TrimPathSlice which expects paths with member prefix.
     * This method adds the member prefix to the path.
     *
     * <p>Example: /org/apache/maven/plugins/maven-metadata.xml → /member/org/apache/maven/plugins/maven-metadata.xml
     *
     * @param original Original request line
     * @param member Member repository name to prefix
     * @return Rewritten request line with member prefix
     */
    private static RequestLine rewritePath(final RequestLine original, final String member) {
        final URI uri = original.uri();
        final String raw = uri.getRawPath();
        final String base = raw.startsWith("/") ? raw : "/" + raw;
        final String prefix = "/" + member + "/";

        // Avoid double-prefixing
        final String path = base.startsWith(prefix) ? base : ("/" + member + base);

        final StringBuilder full = new StringBuilder(path);
        if (uri.getRawQuery() != null) {
            full.append('?').append(uri.getRawQuery());
        }
        if (uri.getRawFragment() != null) {
            full.append('#').append(uri.getRawFragment());
        }

        try {
            return new RequestLine(
                original.method(),
                new URI(full.toString()),
                original.version()
            );
        } catch (URISyntaxException ex) {
            throw new IllegalArgumentException("Failed to rewrite path", ex);
        }
    }

    private void recordMetadataOperation(final String operation, final long duration) {
        if (com.auto1.pantera.metrics.MicrometerMetrics.isInitialized()) {
            com.auto1.pantera.metrics.MicrometerMetrics.getInstance()
                .recordMetadataOperation(this.group, "maven", operation);
            com.auto1.pantera.metrics.MicrometerMetrics.getInstance()
                .recordMetadataGenerationDuration(this.group, "maven", duration);
        }
    }

}
