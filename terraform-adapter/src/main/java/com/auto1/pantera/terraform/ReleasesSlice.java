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
package com.auto1.pantera.terraform;

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.asto.Storage;
import com.auto1.pantera.audit.AuditContext;
import com.auto1.pantera.audit.AuditLogger;
import com.auto1.pantera.cooldown.api.CooldownService;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.RsStatus;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.UpstreamStatusException;
import com.auto1.pantera.http.cache.FileProxyMetadataSettingsRegistry;
import com.auto1.pantera.http.cache.MetadataFreshness;
import com.auto1.pantera.http.cache.ProxyCacheWriter;
import com.auto1.pantera.http.cache.UpstreamMiss;
import com.auto1.pantera.http.context.CallerContext;
import com.auto1.pantera.http.context.ContextualExecutor;
import com.auto1.pantera.http.context.RequestContext;
import com.auto1.pantera.http.fault.Fault;
import com.auto1.pantera.http.fault.Result;
import com.auto1.pantera.http.headers.ContentType;
import com.auto1.pantera.http.headers.Login;
import com.auto1.pantera.http.log.EcsLogger;
import com.auto1.pantera.http.log.FailureCause;
import com.auto1.pantera.http.log.RequestContextHeaders;
import com.auto1.pantera.http.log.RequestReasons;
import com.auto1.pantera.http.log.RequestTrace;
import com.auto1.pantera.http.log.ServerErrorLog;
import com.auto1.pantera.http.misc.StorageExecutors;
import com.auto1.pantera.http.resilience.SingleFlight;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.slice.PlainDirectorySlice;
import com.auto1.pantera.scheduling.ArtifactEvent;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.reactivex.Flowable;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * Signed HashiCorp releases under {@code /releases/}, fetched from
 * {@value ReleasePath#UPSTREAM}, which must be one of the repository's
 * {@code download_hosts} (else 502 {@code download_host_not_allowed}).
 *
 * <ul>
 *   <li><b>A listing</b> (a path ending with {@code /}) shows what the cache
 *   holds under the path and never asks releases.hashicorp.com: a client
 *   that did not ask for HTML gets the plain listing; a browser gets 404, so
 *   that the repository's browse page renders its HTML index of the same
 *   storage. The sums the cache writer keeps beside a stored file
 *   ({@code <file>.sha256}) answer 404, so they are not listed.</li>
 *   <li><b>{@code index.json}</b>, at any level, is metadata: cached as
 *   fetched, never blocked by cooldown, and a stored copy older than the
 *   global metadata period is served at once and refreshed in the
 *   background (one refresh at a time; a failed one keeps the copy and is
 *   not retried for a while).</li>
 *   <li><b>{@code <product>_<version>_SHA256SUMS}</b> and its signatures,
 *   {@code …_SHA256SUMS.sig} and {@code …_SHA256SUMS.<KEYID>.sig}: the
 *   {@code SHA256SUMS} is checked against the signature asked for (the
 *   {@code .sig} for the {@code SHA256SUMS} itself) with HashiCorp's key,
 *   which is the trusted keys of the {@code hashicorp} namespace scope, pinned on
 *   first use by a {@code hashicorp/*} provider download or pre-seeded ({@link ReleaseSums}); both are stored once
 *   checked, then served.</li>
 *   <li><b>Any other file of a release</b> is served only when the checked
 *   {@code SHA256SUMS} lists its very name; otherwise it is 404
 *   {@code not_found} and nothing is fetched. Cooldown judges the release
 *   first ({@link ReleaseCooldown}). The file is then fetched, streamed to
 *   the client and stored only once its SHA-256 is the listed one, as a
 *   provider package is ({@link ProviderPackageSlice}): one request at a time
 *   stores it, its body is broken off before its last chunk when the sum
 *   differs ({@link CheckedBody}), the first copy stored wins
 *   ({@link FirstCommit}), and one artifact event names the release once it
 *   is stored. The verified sum the cache writer keeps beside it
 *   ({@code <file>.sha256}) is never served.</li>
 *   <li>Any other path is 404 {@code not_found}.</li>
 * </ul>
 *
 * <p>A stored file is served with one storage read, after cooldown judged its
 * release again (only a block refuses it): it was checked when it
 * was stored. Product and version segments are validated before any key or
 * URL is built from them. A Troubleshoot replay is answered as a client's
 * request would be, and stores nothing, refreshes nothing and queues no
 * event; no request ever writes the keyring.</p>
 *
 * @since 2.2.21
 */
@SuppressWarnings("PMD.TooManyMethods")
public final class ReleasesSlice implements Slice {

    /**
     * Repository type.
     */
    private static final String TYPE = "terraform-proxy";

    /**
     * Logger name.
     */
    private static final String LOGGER = "com.auto1.pantera.terraform";

    /**
     * Reason: no such file.
     */
    private static final String NOT_FOUND = "not_found";

    /**
     * Reason: cooldown blocks the release (a check that cannot be made is
     * {@code cooldown_unavailable}).
     */
    private static final String COOLDOWN = "cooldown_active";

    /**
     * Longest a download is taken for the one storing a file.
     */
    private static final Duration FILL_TTL = Duration.ofMinutes(30);

    /**
     * Longest a metadata file whose refresh failed is left alone.
     */
    private static final Duration BACKOFF = Duration.ofMinutes(5);

    /**
     * Event action of a metadata refresh.
     */
    private static final String REFRESH = "terraform_releases_metadata_refresh";

    /**
     * Hosts files may be fetched from.
     */
    private final DownloadHosts hosts;

    /**
     * Storage of the repository.
     */
    private final Storage storage;

    /**
     * Checked sums.
     */
    private final ReleaseSums sums;

    /**
     * Cooldown of the releases.
     */
    private final ReleaseCooldown cooldown;

    /**
     * Artifact events queue.
     */
    private final Optional<Queue<ArtifactEvent>> events;

    /**
     * Repository name.
     */
    private final String rname;

    /**
     * How long the download that stores a file may go unread before the
     * next request may store it.
     */
    private final Duration claim;

    /**
     * Period after which a stored {@code index.json} is refreshed.
     */
    private final Supplier<Duration> period;

    /**
     * Clock.
     */
    private final Clock clock;

    /**
     * Downloads that store a file, by storage key: one at a time.
     */
    private final SingleFlight<String, Void> fills;

    /**
     * Refreshes of metadata, by storage key: one at a time.
     */
    private final SingleFlight<String, Void> refreshes;

    /**
     * When the last refresh of a metadata file failed, by storage key.
     */
    private final Cache<String, Instant> failures;

    /**
     * Ctor with the global metadata period and the system clock.
     *
     * @param hosts Hosts files may be fetched from
     * @param storage Storage of the repository
     * @param trust Signature check; only its read-only form is used
     * @param cooldown Cooldown service
     * @param window Cooldown window in force, zero when cooldown is off
     * @param events Artifact events queue
     * @param rname Repository name
     * @param claim How long the download that stores a file may go unread
     * @checkstyle ParameterNumberCheck (10 lines)
     */
    public ReleasesSlice(
        final DownloadHosts hosts, final Storage storage, final ProviderTrust trust,
        final CooldownService cooldown, final Supplier<Duration> window,
        final Optional<Queue<ArtifactEvent>> events, final String rname, final Duration claim
    ) {
        this(
            hosts, storage, trust, cooldown, window, events, rname, claim,
            () -> FileProxyMetadataSettingsRegistry.active().maxAge(), Clock.systemUTC()
        );
    }

    /**
     * Ctor.
     *
     * @param hosts Hosts files may be fetched from
     * @param storage Storage of the repository
     * @param trust Signature check; only its read-only form is used
     * @param cooldown Cooldown service
     * @param window Cooldown window in force, zero when cooldown is off
     * @param events Artifact events queue
     * @param rname Repository name
     * @param claim How long the download that stores a file may go unread
     * @param period Period after which a stored {@code index.json} is
     *  refreshed, read on every hit
     * @param clock Clock
     * @checkstyle ParameterNumberCheck (10 lines)
     */
    ReleasesSlice(
        final DownloadHosts hosts, final Storage storage, final ProviderTrust trust,
        final CooldownService cooldown, final Supplier<Duration> window,
        final Optional<Queue<ArtifactEvent>> events, final String rname, final Duration claim,
        final Supplier<Duration> period, final Clock clock
    ) {
        this.hosts = hosts;
        this.storage = storage;
        this.sums = new ReleaseSums(hosts, storage, trust, rname, StorageExecutors.READ, clock);
        this.cooldown = new ReleaseCooldown(cooldown, window, rname, clock);
        this.events = events;
        this.rname = rname;
        this.claim = claim;
        this.period = period;
        this.clock = clock;
        this.fills = new SingleFlight<>(
            ReleasesSlice.FILL_TTL, 10_000,
            ContextualExecutor.contextualize(ForkJoinPool.commonPool())
        );
        this.refreshes = new SingleFlight<>(
            ReleasesSlice.FILL_TTL, 10_000,
            ContextualExecutor.contextualize(ForkJoinPool.commonPool())
        );
        this.failures = Caffeine.newBuilder().maximumSize(10_000L).build();
    }

    @Override
    public CompletableFuture<Response> response(
        final RequestLine line, final Headers headers, final Content body
    ) {
        RequestContextHeaders.bindToMdc(headers);
        final String path = line.uri().getPath();
        final CompletableFuture<Response> res;
        if (path.endsWith("/")) {
            res = new PlainDirectorySlice(new ReleasesListingStorage(this.storage))
                .response(line, headers, body);
        } else {
            final Optional<ReleasePath> file = ReleasePath.parse(path);
            if (file.isPresent()) {
                res = this.served(
                    new Asked(file.get(), headers, new AuditContext(headers), new CallerContext())
                );
            } else {
                res = CompletableFuture.completedFuture(ReleasesSlice.notFound(headers));
            }
        }
        return res;
    }

    /**
     * Serve a file: from storage, else checked and fetched.
     *
     * @param asked What was asked
     * @return Answer
     */
    private CompletableFuture<Response> served(final Asked asked) {
        return FirstCommit.stored(this.storage, asked.file().key()).thenCompose(
            found -> {
                final CompletableFuture<Response> res;
                if (found.isPresent() && asked.file().kind() == ReleasePath.Kind.FILE) {
                    res = this.judged(asked, found.get());
                } else if (found.isPresent()) {
                    res = CompletableFuture.completedFuture(this.hit(asked, found.get()));
                } else if (!this.hosts.allowed(asked.file().upstream())) {
                    res = CompletableFuture.completedFuture(
                        this.notAllowed(asked, asked.file().upstream().getHost())
                    );
                } else if (asked.file().kind() == ReleasePath.Kind.INDEX) {
                    res = this.metadata(asked);
                } else if (asked.file().kind() == ReleasePath.Kind.FILE) {
                    if (asked.replay()) {
                        res = this.fill(asked, false).thenApply(Fill::response);
                    } else {
                        res = this.single(asked);
                    }
                } else {
                    res = this.signed(asked);
                }
                return res;
            }
        ).exceptionally(
            err -> {
                new ServerErrorLog(ReleasesSlice.LOGGER, "cache_read", asked.headers())
                    .repository(this.rname)
                    .path(asked.file().path())
                    .status(RsStatus.INTERNAL_ERROR.code())
                    .failure(err)
                    .error("A file of a HashiCorp release could not be served");
                return ResponseBuilder.internalError().build();
            }
        );
    }

    /**
     * A stored file of a release: judged again by cooldown as a file that is
     * not stored is ({@link ReleaseCooldown}, by the date of the stored
     * {@code SHA256SUMS}, no signature check), then served. Where cooldown
     * does not apply nothing is asked of anybody. Only a block refuses it: a
     * date that cannot be had now, or a check that cannot be made, serves the
     * file, which was admitted when it was stored.
     *
     * @param asked What was asked
     * @param content Stored content
     * @return Answer
     */
    private CompletableFuture<Response> judged(final Asked asked, final Content content) {
        final ReleasePath sums = asked.file().signature().sums();
        return this.cooldown.check(
            asked.file(),
            () -> this.sums.storedRelease(sums).exceptionally(err -> Optional.empty()),
            asked.headers(), true
        ).thenApply(
            verdict -> {
                final Response res;
                if (verdict.cooled()) {
                    this.denied(asked, verdict.reason());
                    res = verdict.refusal().get();
                } else {
                    res = this.hit(asked, content);
                }
                return res;
            }
        );
    }

    /**
     * Serve a stored file: it was checked when it was stored, and storage's
     * own content is the body. A stale {@code index.json} starts a refresh
     * that nobody waits for.
     *
     * @param asked What was asked
     * @param content Stored content
     * @return Answer
     */
    private Response hit(final Asked asked, final Content content) {
        final Response res;
        if (asked.file().kind() == ReleasePath.Kind.INDEX) {
            this.refreshWhenStale(asked, content);
            res = ReleasesSlice.json(content);
        } else {
            if (asked.file().kind() == ReleasePath.Kind.FILE) {
                this.accessed(asked, content.size().orElse(0L));
            }
            res = ResponseBuilder.ok().body(content).build();
        }
        return res;
    }

    /**
     * The {@code SHA256SUMS} or a signature, not stored: checked against the
     * signature asked for (the {@code .sig} for the {@code SHA256SUMS}),
     * stored, then served as checked.
     *
     * @param asked What was asked
     * @return Answer
     */
    private CompletableFuture<Response> signed(final Asked asked) {
        final ReleasePath file = asked.file();
        final ReleasePath signature;
        if (file.kind() == ReleasePath.Kind.SIGNATURE) {
            signature = file;
        } else {
            signature = file.signature();
        }
        return this.sums.checked(signature, asked.headers(), asked.caller()).thenCompose(
            outcome -> {
                final CompletableFuture<Response> res;
                if (outcome instanceof ReleaseSums.Ready ready) {
                    final byte[] bytes;
                    if (file.kind() == ReleasePath.Kind.SUMS) {
                        bytes = ready.sumsFile();
                    } else {
                        bytes = ready.signatureFile();
                    }
                    res = this.kept(asked, ready).thenApply(
                        none -> ResponseBuilder.ok().body(bytes).build()
                    );
                } else {
                    res = CompletableFuture.completedFuture(
                        ((ReleaseSums.Refused) outcome).response()
                    );
                }
                return res;
            }
        );
    }

    /**
     * Store what a check fetched, unless the request is a Troubleshoot
     * replay.
     *
     * @param asked What was asked
     * @param ready Checked files
     * @return Completion; never fails
     */
    private CompletableFuture<Void> kept(final Asked asked, final ReleaseSums.Ready ready) {
        final CompletableFuture<Void> res;
        if (asked.replay()) {
            res = CompletableFuture.completedFuture(null);
        } else {
            res = this.sums.store(ready, asked.headers());
        }
        return res;
    }

    /**
     * An {@code index.json} not stored: fetched, streamed to the client and
     * stored as it is, unless the request is a Troubleshoot replay.
     *
     * @param asked What was asked
     * @return Answer
     */
    private CompletableFuture<Response> metadata(final Asked asked) {
        final URI url = asked.file().upstream();
        return this.hosts.get(url).thenCompose(
            res -> {
                final CompletableFuture<Response> next;
                if (!res.status().success()) {
                    next = res.body().discard().handle((none, err) -> null).thenApply(
                        none -> new UpstreamMiss(
                            ReleasesSlice.LOGGER, this.rname, asked.file().path(), asked.headers()
                        ).answered(res.status().code(), res.headers())
                    );
                } else if (asked.replay()) {
                    next = CompletableFuture.completedFuture(ReleasesSlice.json(res.body()));
                } else {
                    next = this.cached(asked, url, res).thenApply(
                        result -> {
                            final Response answer;
                            if (result instanceof Result.Ok<ProxyCacheWriter.StreamedArtifact> ok) {
                                answer = ReleasesSlice.json(ok.value().body());
                            } else {
                                answer = ReleasesSlice.uncached(asked);
                            }
                            return answer;
                        }
                    );
                }
                return next;
            }
        ).exceptionally(err -> this.missed(asked, err, "HashiCorp releases index.json"));
    }

    /**
     * Refresh a stored {@code index.json} in the background when its copy is
     * older than the metadata period: never for a Troubleshoot replay, never
     * twice at once, and not again for a while after a failed refresh.
     *
     * @param asked What was asked
     * @param content Stored copy
     */
    private void refreshWhenStale(final Asked asked, final Content content) {
        final MetadataFreshness rule = this.freshness();
        final String key = asked.file().key().string();
        final Instant now = this.clock.instant();
        final Instant failed = this.failures.getIfPresent(key);
        final Duration wait = rule.maxAge().compareTo(ReleasesSlice.BACKOFF) < 0
            ? rule.maxAge() : ReleasesSlice.BACKOFF;
        if (!asked.replay() && rule.isMetadata(key) && rule.stale(content.lastModified(), now)
            && (failed == null || !now.isBefore(failed.plus(wait)))) {
            this.refreshes.load(key, () -> this.refresh(asked));
        }
    }

    /**
     * Fetch an {@code index.json} again and store it once it arrived whole.
     * A failure keeps the stored copy.
     *
     * @param asked What was asked
     * @return Completion; never fails
     */
    private CompletableFuture<Void> refresh(final Asked asked) {
        final URI url = asked.file().upstream();
        final String key = asked.file().key().string();
        return this.hosts.get(url).thenCompose(
            res -> {
                final CompletableFuture<Void> next;
                if (res.status().success()) {
                    next = this.cached(asked, url, res).thenCompose(
                        result -> {
                            final CompletableFuture<Void> done;
                            if (result instanceof Result.Ok<ProxyCacheWriter.StreamedArtifact> ok) {
                                done = ok.value().body().discard().thenCompose(
                                    none -> ok.value().verificationOutcome().toCompletableFuture()
                                ).thenCompose(
                                    outcome -> outcome instanceof Result.Ok
                                        ? CompletableFuture.<Void>completedFuture(null)
                                        : CompletableFuture.<Void>failedFuture(
                                            new IllegalStateException("The refreshed copy was not stored")
                                        )
                                );
                            } else {
                                done = CompletableFuture.failedFuture(
                                    new IllegalStateException("The refreshed copy cannot be cached now")
                                );
                            }
                            return done;
                        }
                    );
                } else {
                    next = res.body().discard().handle((none, err) -> null).thenCompose(
                        none -> CompletableFuture.failedFuture(
                            new UpstreamStatusException(res.status().code(), res.headers())
                        )
                    );
                }
                return next;
            }
        ).handle(
            (none, err) -> {
                if (err == null) {
                    this.failures.invalidate(key);
                    EcsLogger.info(ReleasesSlice.LOGGER)
                        .message("Metadata file of HashiCorp releases refreshed")
                        .eventCategory("file")
                        .eventAction(ReleasesSlice.REFRESH)
                        .eventOutcome("success")
                        .field("repository.name", this.rname)
                        .field("url.path", asked.file().path())
                        .field("log.source", "application")
                        .log();
                } else {
                    this.failures.put(key, this.clock.instant());
                    EcsLogger.warn(ReleasesSlice.LOGGER)
                        .message(
                            "Metadata file of HashiCorp releases could not be refreshed, the"
                                + " stored copy stays: " + new FailureCause(err).reason()
                        )
                        .eventCategory("file")
                        .eventAction(ReleasesSlice.REFRESH)
                        .eventOutcome("failure")
                        .field("repository.name", this.rname)
                        .field("url.path", asked.file().path())
                        .error(err)
                        .field("log.source", "application")
                        .log();
                }
                return null;
            }
        );
    }

    /**
     * Stream an {@code index.json} through the cache writer, which stores it
     * once its body ended.
     *
     * @param asked What was asked
     * @param url Where it came from
     * @param res Answer of releases.hashicorp.com
     * @return What the writer made of it
     */
    private CompletableFuture<Result<ProxyCacheWriter.StreamedArtifact>> cached(
        final Asked asked, final URI url, final Response res
    ) {
        return new ProxyCacheWriter(this.storage, this.rname).streamThroughAndCommit(
            asked.file().key(), ProviderPackageSlice.logged(url), res.body().size(), res.body(),
            Map.of(), Set.of(),
            new RequestContext(
                asked.audit().traceId(), null, this.rname, asked.file().key().string()
            )
        ).toCompletableFuture();
    }

    /**
     * A file not stored: the first request stores it; a request that comes
     * while that download is under way hands on a checked copy of its own
     * without storing it.
     *
     * @param asked What was asked
     * @return Answer
     */
    private CompletableFuture<Response> single(final Asked asked) {
        final AtomicBoolean writer = new AtomicBoolean();
        final CompletableFuture<Void> done = new CompletableFuture<>();
        this.fills.load(
            asked.file().key().string(),
            () -> {
                writer.set(true);
                return done;
            }
        );
        final CompletableFuture<Response> res;
        if (writer.get()) {
            // Whatever happens, the next request may store the file once
            // this one is over: a failure thrown at once included.
            res = CompletableFuture.<Void>completedFuture(null)
                .thenCompose(none -> this.writing(asked))
                .whenComplete(
                    (fill, err) -> {
                        if (err == null) {
                            fill.settled().whenComplete((none, failure) -> done.complete(null));
                            this.unclaimed(asked, fill, done);
                        } else {
                            done.complete(null);
                        }
                    }
                ).thenApply(Fill::response);
        } else {
            res = this.fill(asked, false).thenApply(Fill::response);
        }
        return res;
    }

    /**
     * The request that took the writer's slot: storage is read again, since
     * another writer may have stored the file after this request read it.
     *
     * @param asked What was asked
     * @return The answer, and when its storing is over
     */
    private CompletableFuture<Fill> writing(final Asked asked) {
        return FirstCommit.stored(this.storage, asked.file().key()).thenCompose(
            found -> {
                final CompletableFuture<Fill> res;
                if (found.isPresent()) {
                    res = CompletableFuture.completedFuture(
                        Fill.done(this.hit(asked, found.get()))
                    );
                } else {
                    res = this.fill(asked, true);
                }
                return res;
            }
        );
    }

    /**
     * Give up the writer's slot of a file when the client of the download
     * that stores it has not started reading it within the claim.
     *
     * @param asked What was asked
     * @param fill The writer's answer
     * @param done Completes to give up the slot
     */
    private void unclaimed(
        final Asked asked, final Fill fill, final CompletableFuture<Void> done
    ) {
        if (!fill.claimed().isDone()) {
            CompletableFuture.delayedExecutor(this.claim.toMillis(), TimeUnit.MILLISECONDS)
                .execute(
                    () -> {
                        if (!fill.claimed().isDone() && done.complete(null)) {
                            EcsLogger.info(ReleasesSlice.LOGGER)
                                .message(
                                    String.format(
                                        "The download that stores %s was not read within %d ms;"
                                            + " the next request may store the file",
                                        asked.file().name(), this.claim.toMillis()
                                    )
                                )
                                .eventCategory("web")
                                .eventAction("cache_write")
                                .eventOutcome("failure")
                                .field("repository.name", this.rname)
                                .field("url.path", asked.file().path())
                                .requestContext(asked.headers())
                                .field("log.source", "application")
                                .log();
                        }
                    }
                );
        }
    }

    /**
     * Check the {@code SHA256SUMS} of the release, look the file up in it,
     * judge cooldown, then fetch the file.
     *
     * @param asked What was asked
     * @param store Whether this request stores the file
     * @return The answer, and when its storing is over
     */
    private CompletableFuture<Fill> fill(final Asked asked, final boolean store) {
        return this.sums.checked(asked.file().signature(), asked.headers(), asked.caller())
            .thenCompose(
                outcome -> {
                    final CompletableFuture<Fill> res;
                    if (outcome instanceof ReleaseSums.Ready ready) {
                        final String sum = ready.listed().get(asked.file().name());
                        if (sum == null) {
                            res = CompletableFuture.completedFuture(
                                Fill.done(ReleasesSlice.notFound(asked.headers()))
                            );
                        } else {
                            res = this.cooled(asked, ready, sum, store);
                        }
                    } else {
                        final ReleaseSums.Refused refused = (ReleaseSums.Refused) outcome;
                        this.denied(asked, refused.reason());
                        res = CompletableFuture.completedFuture(Fill.done(refused.response()));
                    }
                    return res;
                }
            );
    }

    /**
     * Judge cooldown for a file the checked {@code SHA256SUMS} lists; when
     * it may be served, store the checked files and fetch it.
     *
     * @param asked What was asked
     * @param ready Checked sums
     * @param sum Sum the file must have
     * @param store Whether this request stores the file
     * @return The answer, and when its storing is over
     */
    private CompletableFuture<Fill> cooled(
        final Asked asked, final ReleaseSums.Ready ready, final String sum, final boolean store
    ) {
        return this.cooldown.check(
            asked.file(), () -> this.sums.released(ready), asked.headers()
        ).thenCompose(
            verdict -> {
                final CompletableFuture<Fill> res;
                if (verdict.refusal().isPresent()) {
                    this.denied(asked, verdict.reason());
                    res = CompletableFuture.completedFuture(Fill.done(verdict.refusal().get()));
                } else {
                    final Optional<Instant> released = verdict.released().or(ready::modified);
                    res = this.kept(asked, ready).thenCompose(
                        none -> this.fetched(asked, new Expected(sum, released), store)
                    );
                }
                return res;
            }
        );
    }

    /**
     * Fetch a file of the release from releases.hashicorp.com.
     *
     * @param asked What was asked
     * @param expected Its listed sum and the release date
     * @param store Whether this request stores the file
     * @return The answer, and when its storing is over
     */
    private CompletableFuture<Fill> fetched(
        final Asked asked, final Expected expected, final boolean store
    ) {
        final URI url = asked.file().upstream();
        return this.hosts.get(url).thenCompose(
            res -> {
                final CompletableFuture<Fill> next;
                if (res.status().success()) {
                    next = this.streamed(asked, expected, new Fetch(url, res, store));
                } else {
                    next = res.body().discard().handle((none, err) -> null).thenApply(
                        none -> Fill.done(
                            new UpstreamMiss(
                                ReleasesSlice.LOGGER, this.rname, asked.file().path(),
                                asked.headers()
                            ).answered(res.status().code(), res.headers())
                        )
                    );
                }
                return next;
            }
        ).exceptionally(err -> Fill.done(this.missed(asked, err, "HashiCorp release download")));
    }

    /**
     * Stream the file to the client, checked; store it when this request is
     * the one that stores it.
     *
     * @param asked What was asked
     * @param expected Its listed sum and the release date
     * @param fetch The download
     * @return The answer, and when its storing is over
     */
    private CompletableFuture<Fill> streamed(
        final Asked asked, final Expected expected, final Fetch fetch
    ) {
        final Response res = fetch.answer();
        final String sum = expected.sum();
        final CheckedBody checked = new CheckedBody(
            res.body(), sum, actual -> this.mismatch(asked, sum, actual)
        );
        final Optional<Long> size = res.body().size();
        final CompletableFuture<Fill> out;
        if (ProviderPackageSlice.declared(res.headers()).filter(len -> len == 0L).isPresent()) {
            // Nothing can be held back of an empty body: its answer would be
            // whole the moment its head is sent.
            out = res.body().discard().handle((none, err) -> null).thenApply(
                none -> Fill.done(
                    this.tampered(
                        asked,
                        "releases.hashicorp.com serves an empty file as " + asked.file().name()
                    )
                )
            );
        } else if (!fetch.store() || asked.replay()) {
            this.accessed(asked, size.orElse(0L));
            out = CompletableFuture.completedFuture(
                Fill.done(
                    ResponseBuilder.ok().body(new Content.From(size, checked.flowable())).build()
                )
            );
        } else {
            final FirstCommit commit = new FirstCommit(this.storage, asked.file().key());
            out = new ProxyCacheWriter(commit, this.rname).streamThroughAndCommit(
                asked.file().key(), ProviderPackageSlice.logged(fetch.url()), size,
                checked.flowable(),
                Map.of(Fault.ChecksumAlgo.SHA256, ProviderPackageSlice.sidecar(sum)), Set.of(),
                new RequestContext(
                    asked.audit().traceId(), null, this.rname, asked.file().key().string()
                )
            ).toCompletableFuture().thenApply(
                result -> this.committing(asked, new Commit(expected, checked, commit), result)
            );
        }
        return out;
    }

    /**
     * The answer of a file streaming through the cache writer.
     *
     * @param asked What was asked
     * @param commit What the commit is of
     * @param result What the writer made of it
     * @return The answer, and when its storing is over
     */
    private Fill committing(
        final Asked asked, final Commit commit,
        final Result<ProxyCacheWriter.StreamedArtifact> result
    ) {
        final Fill res;
        if (result instanceof Result.Ok<ProxyCacheWriter.StreamedArtifact> ok) {
            final ProxyCacheWriter.StreamedArtifact artifact = ok.value();
            this.accessed(asked, artifact.body().size().orElse(0L));
            final CompletableFuture<Void> settled = artifact.verificationOutcome()
                .toCompletableFuture()
                .thenAccept(
                    outcome -> {
                        if (outcome instanceof Result.Ok && commit.storage().saved()) {
                            this.queued(asked, commit.expected(), commit.checked().size());
                        } else if (outcome instanceof Result.Ok) {
                            this.late(asked);
                        }
                    }
                ).exceptionally(err -> null);
            final CompletableFuture<Void> claimed = new CompletableFuture<>();
            res = new Fill(
                ResponseBuilder.ok().body(
                    new Content.From(
                        artifact.body().size(),
                        Flowable.fromPublisher(artifact.body())
                            .doOnSubscribe(sub -> claimed.complete(null))
                    )
                ).build(),
                settled, claimed
            );
        } else {
            // The writer could not make its temp file: nothing was sent, it
            // drained the upstream body and logged the cause.
            res = Fill.done(ReleasesSlice.uncached(asked));
        }
        return res;
    }

    /**
     * Queue the event of a stored file: one row per release, which all its
     * files share.
     *
     * @param asked What was asked
     * @param expected Its sum and the release date
     * @param size Its size
     */
    private void queued(final Asked asked, final Expected expected, final long size) {
        final ReleasePath file = asked.file();
        this.events.ifPresent(
            queue -> queue.add(
                new ArtifactEvent(
                    ReleasesSlice.TYPE, this.rname, asked.user(), file.product(), file.version(),
                    size, this.clock.millis(),
                    expected.released().map(Instant::toEpochMilli).orElse(null),
                    file.directory()
                ).withChecksum(expected.sum()).withRequestContext(asked.headers())
            )
        );
    }

    /**
     * Log a writer that came late: another download stored the file first,
     * and this one is not stored.
     *
     * @param asked What was asked
     */
    private void late(final Asked asked) {
        EcsLogger.info(ReleasesSlice.LOGGER)
            .message(
                String.format(
                    "%s was stored first by another download; this one is not stored",
                    asked.file().name()
                )
            )
            .eventCategory("file")
            .eventAction("cache_write")
            .field("repository.name", this.rname)
            .field("package.name", asked.file().product())
            .field("package.version", asked.file().version())
            .field("url.path", asked.file().path())
            .requestContext(asked.headers())
            .field("log.source", "application")
            .log();
    }

    /**
     * Audit a file served.
     *
     * @param asked What was asked
     * @param size Its size when known, else zero
     */
    private void accessed(final Asked asked, final long size) {
        AuditLogger.access(
            asked.audit(), ReleasesSlice.TYPE, this.rname, asked.file().product(),
            asked.file().version(), size, asked.user(), AuditLogger.OUTCOME_SUCCESS, null
        );
    }

    /**
     * Audit a file refused by cooldown or because it is not the signed one.
     *
     * @param asked What was asked
     * @param reason Reason token of the refusal
     */
    private void denied(final Asked asked, final String reason) {
        final String why;
        if (ReleasesSlice.COOLDOWN.equals(reason)) {
            why = AuditLogger.REASON_COOLDOWN_ACTIVE;
        } else if (ProviderTrust.TAMPERED.equals(reason)) {
            why = AuditLogger.REASON_CHECKSUM_MISMATCH;
        } else {
            why = null;
        }
        if (why != null) {
            AuditLogger.access(
                asked.audit(), ReleasesSlice.TYPE, this.rname, asked.file().product(),
                asked.file().version(), 0L, asked.user(), AuditLogger.OUTCOME_FAILURE, why
            );
        }
    }

    /**
     * A file whose bytes are not the ones its {@code SHA256SUMS} lists: it is
     * broken off and not stored.
     *
     * @param asked What was asked
     * @param expected Sum listed
     * @param actual Sum of the bytes
     */
    private void mismatch(final Asked asked, final String expected, final String actual) {
        EcsLogger.warn(ReleasesSlice.LOGGER)
            .message(
                String.format(
                    "%s is not the file its SHA256SUMS lists (SHA-256 %s, listed %s);"
                        + " the download is broken off and nothing is stored",
                    asked.file().name(), actual, expected
                )
            )
            .eventCategory("web")
            .eventAction("proxy_request")
            .eventOutcome("failure")
            .field("event.reason", ProviderTrust.TAMPERED)
            .field("repository.name", this.rname)
            .field("package.name", asked.file().product())
            .field("package.version", asked.file().version())
            .field("url.path", asked.file().path())
            .requestContext(asked.headers())
            .field("log.source", "application")
            .log();
        this.denied(asked, ProviderTrust.TAMPERED);
        RequestReasons.instance().note(asked.headers(), ProviderTrust.TAMPERED);
    }

    /**
     * Refusal of a file that does not match its sums.
     *
     * @param asked What was asked
     * @param text What is wrong
     * @return Answer
     */
    private Response tampered(final Asked asked, final String text) {
        EcsLogger.warn(ReleasesSlice.LOGGER)
            .message(text)
            .eventCategory("web")
            .eventAction("proxy_request")
            .eventOutcome("failure")
            .field("event.reason", ProviderTrust.TAMPERED)
            .field("repository.name", this.rname)
            .field("package.name", asked.file().product())
            .field("package.version", asked.file().version())
            .field("url.path", asked.file().path())
            .requestContext(asked.headers())
            .field("log.source", "application")
            .log();
        this.denied(asked, ProviderTrust.TAMPERED);
        RequestReasons.instance().note(asked.headers(), ProviderTrust.TAMPERED);
        return ResponseBuilder.forbidden().jsonBody(ModuleCooldown.errors(text)).build();
    }

    /**
     * Refusal of a host, or of a redirect hop, that is not allowed.
     *
     * @param asked What was asked
     * @param refused Host refused
     * @return Answer
     */
    private Response notAllowed(final Asked asked, final String refused) {
        return ReleaseSums.notAllowed(this.rname, asked.file(), asked.headers(), refused);
    }

    /**
     * The answer to a download that failed without an answer.
     *
     * @param asked What was asked
     * @param err Failure
     * @param what What failed, for the log
     * @return Answer
     */
    private Response missed(final Asked asked, final Throwable err, final String what) {
        final Throwable root = new FailureCause(err).root();
        final Response res;
        if (root instanceof DownloadHosts.NotAllowed refused) {
            res = this.notAllowed(asked, refused.host());
        } else {
            res = new UpstreamMiss(
                ReleasesSlice.LOGGER, this.rname, asked.file().path(), asked.headers()
            ).failed(err, what);
        }
        return res;
    }

    /**
     * The metadata period in force.
     *
     * @return Freshness of {@code index.json}
     */
    private MetadataFreshness freshness() {
        MetadataFreshness res;
        try {
            res = new MetadataFreshness(List.of(MetadataFreshness.DEFAULT_GLOB), this.period.get());
        } catch (final IllegalArgumentException err) {
            res = MetadataFreshness.defaults();
        }
        return res;
    }

    /**
     * Answer when the cache writer cannot store the file now.
     *
     * @param asked What was asked
     * @return 502
     */
    private static Response uncached(final Asked asked) {
        RequestReasons.instance().note(asked.headers(), "storage_unavailable");
        return ResponseBuilder.badGateway()
            .jsonBody(ModuleCooldown.errors("The file cannot be cached now"))
            .build();
    }

    /**
     * An {@code index.json} answer.
     *
     * @param body Its body
     * @return 200 with a JSON content type
     */
    private static Response json(final Content body) {
        return ResponseBuilder.ok().header(ContentType.mime("application/json")).body(body).build();
    }

    /**
     * Not found.
     *
     * @param headers Request headers
     * @return 404
     */
    private static Response notFound(final Headers headers) {
        RequestReasons.instance().note(headers, ReleasesSlice.NOT_FOUND);
        return ResponseBuilder.notFound().build();
    }

    /**
     * What was asked.
     *
     * @param file The file
     * @param headers Request headers
     * @param audit Audit context, captured before any hop
     * @param caller Logging context of the request
     * @since 2.2.21
     */
    private record Asked(
        ReleasePath file, Headers headers, AuditContext audit, CallerContext caller
    ) {

        /**
         * Login of the request, {@code anonymous} without credentials.
         *
         * @return User name
         */
        String user() {
            final String login = new Login(this.headers).getValue();
            return ArtifactEvent.DEF_OWNER.equals(login) ? "anonymous" : login;
        }

        /**
         * Whether the request is a Troubleshoot replay.
         *
         * @return True for a replay
         */
        boolean replay() {
            return RequestTrace.instance().traced(this.headers);
        }
    }

    /**
     * What a file must be.
     *
     * @param sum Sum the {@code SHA256SUMS} lists
     * @param released Release date, when known
     * @since 2.2.21
     */
    private record Expected(String sum, Optional<Instant> released) {
    }

    /**
     * A download of a file.
     *
     * @param url Where it came from
     * @param answer Answer of releases.hashicorp.com
     * @param store Whether this request stores the file
     * @since 2.2.21
     */
    private record Fetch(URI url, Response answer, boolean store) {
    }

    /**
     * What a commit is of.
     *
     * @param expected Its sum and the release date
     * @param checked The checked body
     * @param storage The storage the writer commits through
     * @since 2.2.21
     */
    private record Commit(Expected expected, CheckedBody checked, FirstCommit storage) {
    }

    /**
     * An answer, and when what it stores is stored or given up.
     *
     * @param response Answer
     * @param settled Completes when the file is stored or will not be
     * @param claimed Completes when the client starts reading the answer
     * @since 2.2.21
     */
    private record Fill(
        Response response, CompletableFuture<Void> settled, CompletableFuture<Void> claimed
    ) {

        /**
         * An answer that stores nothing.
         *
         * @param response Answer
         * @return Fill
         */
        static Fill done(final Response response) {
            return new Fill(
                response, CompletableFuture.completedFuture(null),
                CompletableFuture.completedFuture(null)
            );
        }
    }
}
