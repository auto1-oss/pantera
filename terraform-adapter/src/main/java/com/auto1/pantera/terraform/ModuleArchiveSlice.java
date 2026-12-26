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
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.RsStatus;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.cache.ProxyCacheWriter;
import com.auto1.pantera.http.cache.UpstreamMiss;
import com.auto1.pantera.http.context.ContextualExecutor;
import com.auto1.pantera.http.context.RequestContext;
import com.auto1.pantera.http.fault.Result;
import com.auto1.pantera.http.log.EcsLogger;
import com.auto1.pantera.http.log.FailureCause;
import com.auto1.pantera.http.log.RequestContextHeaders;
import com.auto1.pantera.http.log.RequestReasons;
import com.auto1.pantera.http.log.RequestTrace;
import com.auto1.pantera.http.log.ServerErrorLog;
import com.auto1.pantera.http.resilience.SingleFlight;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.scheduling.ArtifactEvent;
import io.reactivex.Flowable;
import java.net.URI;
import java.nio.ByteBuffer;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

/**
 * Archive of a module version,
 * {@code GET /modules/{ns}/{name}/{provider}/{version}.tar.gz}, the link of
 * the download answer ({@link ModuleDownloadSlice}).
 *
 * <ul>
 *   <li><b>Stored:</b> served with one storage read, after cooldown judged
 *   the version again by its date (nothing is asked where cooldown does not
 *   apply): only a block refuses it. The
 *   archive stored is the one fetched first: a tag moved upstream later does
 *   not change what clients get, until the archive is evicted. The request
 *   that takes the writer's slot reads storage again first, and its commit
 *   never replaces a stored archive ({@link FirstCommit}): a writer that
 *   comes late hands its client its own checked copy, stores nothing and
 *   queues no event.</li>
 *   <li><b>Not stored:</b> cooldown is judged again ({@link ModuleCooldown},
 *   it fails closed), then the registry is asked where the version is: it
 *   must be a GitHub repository at a ref ({@link GitHubSource}), else 502
 *   {@code module_source_unsupported}. The archive of that ref is fetched
 *   from {@code https://codeload.github.com/<owner>/<repo>/tar.gz/<ref>}
 *   through {@link DownloadHosts} (codeload must be one of the
 *   repository's download hosts, and so must every redirect hop), re-packed
 *   while it streams without its top directory ({@link StripTopDirectory}),
 *   and streamed to the client through a {@link ProxyCacheWriter}, which
 *   stores it under {@code modules/{ns}/{name}/{provider}/{version}.tar.gz}
 *   once it ended whole. An archive refused before its first megabyte went
 *   out is 502 {@code module_archive_invalid}; refused later, its body is
 *   broken off before the end of the gzip stream, so the client never has a
 *   whole archive, and nothing is stored. One request at a time stores an
 *   archive, as for provider packages: a request that comes while another
 *   one's download of it is under way fetches and re-packs its own copy and
 *   hands it on without storing it. Once the archive is stored, one artifact
 *   event names the version, with the path prefix
 *   {@code modules/{ns}/{name}/{provider}}.</li>
 * </ul>
 *
 * <p>Storage keys and URLs are built from the validated path segments and
 * the parsed source only. A Troubleshoot replay is answered as a client's
 * request would be, and stores nothing and queues no event.</p>
 *
 * @since 2.2.21
 */
@SuppressWarnings("PMD.TooManyMethods")
public final class ModuleArchiveSlice implements Slice {

    /**
     * Repository type.
     */
    private static final String TYPE = "terraform-proxy";

    /**
     * Logger name.
     */
    private static final String LOGGER = "com.auto1.pantera.terraform";

    /**
     * Reason: the archive is refused.
     */
    private static final String INVALID = "module_archive_invalid";

    /**
     * Longest a download is taken for the one storing an archive.
     */
    private static final Duration FILL_TTL = Duration.ofMinutes(30);

    /**
     * Registry.
     */
    private final RegistryClient registry;

    /**
     * Cooldown of module versions.
     */
    private final ModuleCooldown gate;

    /**
     * Hosts an archive may be fetched from.
     */
    private final DownloadHosts hosts;

    /**
     * Storage of the repository.
     */
    private final Storage storage;

    /**
     * Artifact events queue.
     */
    private final Optional<Queue<ArtifactEvent>> events;

    /**
     * Repository name.
     */
    private final String rname;

    /**
     * How long the download that stores an archive may go unread before the
     * next request may store it.
     */
    private final Duration claim;

    /**
     * Clock.
     */
    private final Clock clock;

    /**
     * Downloads that store an archive, by storage key: one at a time.
     */
    private final SingleFlight<String, Void> fills;

    /**
     * Ctor.
     *
     * @param registry Registry
     * @param gate Cooldown of module versions
     * @param hosts Hosts an archive may be fetched from
     * @param storage Storage of the repository
     * @param events Artifact events queue
     * @param rname Repository name
     * @param claim How long the download that stores an archive may go
     *  unread
     * @checkstyle ParameterNumberCheck (10 lines)
     */
    ModuleArchiveSlice(
        final RegistryClient registry, final ModuleCooldown gate, final DownloadHosts hosts,
        final Storage storage, final Optional<Queue<ArtifactEvent>> events, final String rname,
        final Duration claim
    ) {
        this.registry = registry;
        this.gate = gate;
        this.hosts = hosts;
        this.storage = storage;
        this.events = events;
        this.rname = rname;
        this.claim = claim;
        this.clock = Clock.systemUTC();
        this.fills = new SingleFlight<>(
            ModuleArchiveSlice.FILL_TTL, 10_000,
            ContextualExecutor.contextualize(ForkJoinPool.commonPool())
        );
    }

    @Override
    public CompletableFuture<Response> response(
        final RequestLine line, final Headers headers, final Content body
    ) {
        RequestContextHeaders.bindToMdc(headers);
        final Optional<ModuleCoordinates> module = ModuleCoordinates.archive(line.uri().getPath());
        final CompletableFuture<Response> res;
        if (module.isPresent()) {
            res = this.served(new Asked(module.get(), headers, new AuditContext(headers)));
        } else {
            RequestReasons.instance().note(headers, "not_found");
            res = CompletableFuture.completedFuture(ResponseBuilder.notFound().build());
        }
        return res;
    }

    /**
     * Serve an archive: from storage, else fetched.
     *
     * @param asked What was asked
     * @return Answer
     */
    private CompletableFuture<Response> served(final Asked asked) {
        return FirstCommit.stored(this.storage, asked.module().key()).thenCompose(
            found -> {
                final CompletableFuture<Response> res;
                if (found.isPresent()) {
                    res = this.judged(asked, found.get());
                } else if (asked.replay()) {
                    res = this.fill(asked, false).thenApply(Fill::response);
                } else {
                    res = this.single(asked);
                }
                return res;
            }
        ).exceptionally(
            err -> {
                new ServerErrorLog(ModuleArchiveSlice.LOGGER, "cache_read", asked.headers())
                    .repository(this.rname)
                    .path(asked.module().archivePath())
                    .status(RsStatus.INTERNAL_ERROR.code())
                    .failure(err)
                    .error("A module archive could not be served");
                return ResponseBuilder.internalError().build();
            }
        );
    }

    /**
     * A stored archive: judged again by cooldown by the date of its version
     * ({@link ModuleCooldown#blockedStored}), then served. Where cooldown
     * does not apply nothing is asked of anybody. Only a block refuses it: a
     * version cooldown cannot check, a versions list that cannot be read or
     * a version the list no longer has serves the archive, which was
     * admitted when it was stored.
     *
     * @param asked What was asked
     * @param content Stored content
     * @return Answer
     */
    private CompletableFuture<Response> judged(final Asked asked, final Content content) {
        final ModuleCoordinates module = asked.module();
        return this.gate.blockedStored(module, asked.headers()).thenApply(
            refusal -> {
                final Response res;
                if (refusal.isPresent()) {
                    AuditLogger.access(
                        asked.audit(), ModuleArchiveSlice.TYPE, this.rname,
                        module.artifact(), module.version(), 0L, asked.user(),
                        AuditLogger.OUTCOME_FAILURE, AuditLogger.REASON_COOLDOWN_ACTIVE
                    );
                    res = refusal.get();
                } else {
                    res = this.hit(asked, content);
                }
                return res;
            }
        );
    }

    /**
     * Serve a stored archive: storage's own content is the body, so the
     * answer carries its date.
     *
     * @param asked What was asked
     * @param content Stored content
     * @return Answer
     */
    private Response hit(final Asked asked, final Content content) {
        this.accessed(asked, content.size().orElse(0L));
        return ResponseBuilder.ok().body(content).build();
    }

    /**
     * An archive not stored: the first request stores it; a request that
     * comes while that download is under way hands on a copy of its own
     * without storing it.
     *
     * @param asked What was asked
     * @return Answer
     */
    private CompletableFuture<Response> single(final Asked asked) {
        final AtomicBoolean first = new AtomicBoolean();
        final CompletableFuture<Void> done = new CompletableFuture<>();
        this.fills.load(
            asked.module().key().string(),
            () -> {
                first.set(true);
                return done;
            }
        );
        final CompletableFuture<Response> res;
        if (first.get()) {
            // Whatever happens, the next request may store the archive once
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
     * another writer may have stored the archive after this request read it.
     *
     * @param asked What was asked
     * @return The answer, and when its storing is over
     */
    private CompletableFuture<Fill> writing(final Asked asked) {
        return FirstCommit.stored(this.storage, asked.module().key()).thenCompose(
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
     * Give up the writer's slot of an archive when the client of the
     * download that stores it has not started reading it within the claim.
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
                            EcsLogger.info(ModuleArchiveSlice.LOGGER)
                                .message(
                                    String.format(
                                        "The download that stores %s was not read within %d ms;"
                                            + " the next request may store the archive",
                                        asked.module().archivePath(), this.claim.toMillis()
                                    )
                                )
                                .eventCategory("web")
                                .eventAction("cache_write")
                                .eventOutcome("failure")
                                .field("repository.name", this.rname)
                                .field("url.path", asked.module().archivePath())
                                .requestContext(asked.headers())
                                .field("log.source", "application")
                                .log();
                        }
                    }
                );
        }
    }

    /**
     * Judge cooldown, then find and fetch the archive.
     *
     * @param asked What was asked
     * @param store Whether this request stores the archive
     * @return The answer, and when its storing is over
     */
    private CompletableFuture<Fill> fill(final Asked asked, final boolean store) {
        final ModuleCoordinates module = asked.module();
        return this.gate.check(module, module.archivePath(), asked.headers()).thenCompose(
            verdict -> {
                final CompletableFuture<Fill> res;
                if (verdict.refusal().isPresent()) {
                    if (verdict.cooled()) {
                        AuditLogger.access(
                            asked.audit(), ModuleArchiveSlice.TYPE, this.rname,
                            module.artifact(), module.version(), 0L, asked.user(),
                            AuditLogger.OUTCOME_FAILURE, AuditLogger.REASON_COOLDOWN_ACTIVE
                        );
                    }
                    res = CompletableFuture.completedFuture(Fill.done(verdict.refusal().get()));
                } else {
                    res = this.located(asked, verdict.released(), store);
                }
                return res;
            }
        );
    }

    /**
     * Ask the registry where the version is.
     *
     * @param asked What was asked
     * @param released Release date cooldown judged
     * @param store Whether this request stores the archive
     * @return The answer, and when its storing is over
     */
    private CompletableFuture<Fill> located(
        final Asked asked, final Optional<Instant> released, final boolean store
    ) {
        final ModuleCoordinates module = asked.module();
        return this.registry.moduleDownload(
            module.ns(), module.name(), module.provider(), module.version()
        ).handle(
            (found, err) -> {
                final CompletableFuture<Fill> res;
                if (err == null) {
                    final Optional<String> source = found.map(
                        loc -> GitHubSource.absolute(loc.location(), loc.request())
                    );
                    final Optional<GitHubSource> github = source.flatMap(GitHubSource::parse);
                    if (github.isEmpty()) {
                        res = CompletableFuture.completedFuture(
                            Fill.done(
                                ModuleDownloadSlice.unsupported(
                                    this.rname, module, source, asked.headers()
                                )
                            )
                        );
                    } else {
                        res = this.fetched(asked, released, github.get().archive(), store);
                    }
                } else {
                    res = CompletableFuture.completedFuture(
                        Fill.done(
                            new UpstreamMiss(
                                ModuleArchiveSlice.LOGGER, this.rname, module.archivePath(),
                                asked.headers()
                            ).failed(err, "Module download answer")
                        )
                    );
                }
                return res;
            }
        ).thenCompose(Function.identity());
    }

    /**
     * Fetch the archive of the ref through the download hosts.
     *
     * @param asked What was asked
     * @param released Release date cooldown judged
     * @param url Archive at codeload
     * @param store Whether this request stores the archive
     * @return The answer, and when its storing is over
     */
    private CompletableFuture<Fill> fetched(
        final Asked asked, final Optional<Instant> released, final URI url, final boolean store
    ) {
        return this.hosts.get(url).thenCompose(
            res -> {
                final CompletableFuture<Fill> next;
                if (res.status().success()) {
                    next = this.repacked(asked, released, url, res, store);
                } else {
                    next = res.body().discard().handle((none, err) -> null).thenApply(
                        none -> Fill.done(
                            new UpstreamMiss(
                                ModuleArchiveSlice.LOGGER, this.rname,
                                asked.module().archivePath(), asked.headers()
                            ).answered(res.status().code(), res.headers())
                        )
                    );
                }
                return next;
            }
        ).exceptionally(
            err -> {
                final Throwable root = new FailureCause(err).root();
                final Response answer;
                if (root instanceof DownloadHosts.NotAllowed refused) {
                    answer = this.notAllowed(asked, refused.host());
                } else {
                    answer = new UpstreamMiss(
                        ModuleArchiveSlice.LOGGER, this.rname, asked.module().archivePath(),
                        asked.headers()
                    ).failed(err, "Module archive download");
                }
                return Fill.done(answer);
            }
        );
    }

    /**
     * Re-pack the archive while it streams; store it when this request is
     * the one that stores it.
     *
     * @param asked What was asked
     * @param released Release date cooldown judged
     * @param url Where it came from
     * @param res Answer of codeload
     * @param store Whether this request stores the archive
     * @return The answer, and when its storing is over
     * @checkstyle ParameterNumberCheck (10 lines)
     */
    private CompletableFuture<Fill> repacked(
        final Asked asked, final Optional<Instant> released, final URI url, final Response res,
        final boolean store
    ) {
        final StripTopDirectory strip = new StripTopDirectory(res.body());
        return strip.start().handle(
            (body, err) -> {
                final CompletableFuture<Fill> out;
                if (err == null) {
                    final Flowable<ByteBuffer> checked = body.doOnError(
                        failure -> {
                            if (failure instanceof StripTopDirectory.Refused) {
                                this.invalid(asked, failure.getMessage());
                            }
                        }
                    );
                    if (store && !asked.replay()) {
                        final FirstCommit commit = new FirstCommit(
                            this.storage, asked.module().key()
                        );
                        out = new ProxyCacheWriter(commit, this.rname).streamThroughAndCommit(
                            asked.module().key(), ModuleArchiveSlice.logged(url), Optional.empty(),
                            checked, Map.of(), Set.of(),
                            new RequestContext(
                                asked.audit().traceId(), null, this.rname,
                                asked.module().key().string()
                            )
                        ).toCompletableFuture().thenApply(
                            result -> this.committing(
                                asked, new Stored(released, strip, commit), result
                            )
                        );
                    } else {
                        this.accessed(asked, 0L);
                        out = CompletableFuture.completedFuture(
                            Fill.done(ResponseBuilder.ok().body(new Content.From(checked)).build())
                        );
                    }
                } else if (new FailureCause(err).root() instanceof StripTopDirectory.Refused) {
                    final String why = new FailureCause(err).root().getMessage();
                    out = CompletableFuture.completedFuture(
                        Fill.done(
                            ResponseBuilder.badGateway()
                                .jsonBody(ModuleCooldown.errors(this.invalid(asked, why)))
                                .build()
                        )
                    );
                } else {
                    out = CompletableFuture.completedFuture(
                        Fill.done(
                            new UpstreamMiss(
                                ModuleArchiveSlice.LOGGER, this.rname,
                                asked.module().archivePath(), asked.headers()
                            ).failed(err, "Module archive download")
                        )
                    );
                }
                return out;
            }
        ).thenCompose(Function.identity());
    }

    /**
     * The answer of an archive streaming through the cache writer.
     *
     * @param asked What was asked
     * @param stored What the commit is of
     * @param result What the writer made of it
     * @return The answer, and when its storing is over
     */
    private Fill committing(
        final Asked asked, final Stored stored,
        final Result<ProxyCacheWriter.StreamedArtifact> result
    ) {
        final Fill res;
        if (result instanceof Result.Ok<ProxyCacheWriter.StreamedArtifact> ok) {
            final ProxyCacheWriter.StreamedArtifact artifact = ok.value();
            this.accessed(asked, 0L);
            final CompletableFuture<Void> settled = artifact.verificationOutcome()
                .toCompletableFuture()
                .thenAccept(
                    outcome -> {
                        if (outcome instanceof Result.Ok) {
                            this.committed(asked, stored);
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
            // drained the re-packed body and logged the cause.
            RequestReasons.instance().note(asked.headers(), "storage_unavailable");
            res = Fill.done(
                ResponseBuilder.badGateway()
                    .jsonBody(ModuleCooldown.errors("The module archive cannot be cached now"))
                    .build()
            );
        }
        return res;
    }

    /**
     * A commit that went through: log it, with the commit GitHub named the
     * archive after, and queue the event of the archive when this writer
     * stored it. A writer that came late stored nothing and queues nothing.
     *
     * @param asked What was asked
     * @param stored What the commit is of
     */
    private void committed(final Asked asked, final Stored stored) {
        final ModuleCoordinates module = asked.module();
        final StripTopDirectory strip = stored.strip();
        if (stored.commit().saved()) {
            EcsLogger.info(ModuleArchiveSlice.LOGGER)
                .message(
                    String.format(
                        "Module archive of %s %s stored from the GitHub archive %s",
                        module.artifact(), module.version(), strip.top()
                    )
                )
                .eventCategory("file")
                .eventAction("cache_write")
                .eventOutcome("success")
                .field("repository.name", this.rname)
                .field("package.name", module.artifact())
                .field("package.version", module.version())
                .field("url.path", module.archivePath())
                .requestContext(asked.headers())
                .field("log.source", "application")
                .log();
            this.events.ifPresent(
                queue -> queue.add(
                    new ArtifactEvent(
                        ModuleArchiveSlice.TYPE, this.rname, asked.user(), module.artifact(),
                        module.version(), strip.size(), this.clock.millis(),
                        stored.released().map(Instant::toEpochMilli).orElse(null),
                        module.directory()
                    ).withChecksum(strip.sha256()).withRequestContext(asked.headers())
                )
            );
        } else {
            EcsLogger.info(ModuleArchiveSlice.LOGGER)
                .message(
                    String.format(
                        "Module archive of %s %s was stored first by another download;"
                            + " this one (GitHub archive %s) is not stored",
                        module.artifact(), module.version(), strip.top()
                    )
                )
                .eventCategory("file")
                .eventAction("cache_write")
                .field("repository.name", this.rname)
                .field("package.name", module.artifact())
                .field("package.version", module.version())
                .field("url.path", module.archivePath())
                .requestContext(asked.headers())
                .field("log.source", "application")
                .log();
        }
    }

    /**
     * Audit an archive served.
     *
     * @param asked What was asked
     * @param size Its size when known, else zero
     */
    private void accessed(final Asked asked, final long size) {
        AuditLogger.access(
            asked.audit(), ModuleArchiveSlice.TYPE, this.rname, asked.module().artifact(),
            asked.module().version(), size, asked.user(), AuditLogger.OUTCOME_SUCCESS, null
        );
    }

    /**
     * Log and note a refused archive.
     *
     * @param asked What was asked
     * @param why Why it is refused
     * @return Message for the client
     */
    private String invalid(final Asked asked, final String why) {
        final String text = String.format(
            "The archive of %s %s is not served. %s",
            asked.module().artifact(), asked.module().version(), why
        );
        EcsLogger.warn(ModuleArchiveSlice.LOGGER)
            .message(text + "; nothing is stored")
            .eventCategory("web")
            .eventAction("proxy_request")
            .eventOutcome("failure")
            .field("event.reason", ModuleArchiveSlice.INVALID)
            .field("repository.name", this.rname)
            .field("package.name", asked.module().artifact())
            .field("package.version", asked.module().version())
            .field("url.path", asked.module().archivePath())
            .requestContext(asked.headers())
            .field("log.source", "application")
            .log();
        RequestReasons.instance().note(asked.headers(), ModuleArchiveSlice.INVALID);
        return text;
    }

    /**
     * Refusal of a download URL, or of a redirect hop, that is not allowed.
     *
     * @param asked What was asked
     * @param refused Host refused
     * @return Answer
     */
    private Response notAllowed(final Asked asked, final String refused) {
        EcsLogger.warn(ModuleArchiveSlice.LOGGER)
            .message(
                "The module archive download leads to a host that is not in download_hosts: "
                    + refused
            )
            .eventCategory("network")
            .eventAction("proxy_request")
            .eventOutcome("failure")
            .field("event.reason", "download_host_not_allowed")
            .field("destination.address", refused)
            .field("repository.name", this.rname)
            .field("package.name", asked.module().artifact())
            .field("package.version", asked.module().version())
            .requestContext(asked.headers())
            .field("log.source", "application")
            .log();
        RequestReasons.instance().note(asked.headers(), "download_host_not_allowed");
        return ResponseBuilder.badGateway().jsonBody(
            ModuleCooldown.errors(
                "The module archive download leads to a host this repository does not allow: "
                    + refused
            )
        ).build();
    }

    /**
     * A URL as it may be logged: without its query.
     *
     * @param url URL
     * @return Scheme, host and path
     */
    private static String logged(final URI url) {
        return String.format("%s://%s%s", url.getScheme(), url.getRawAuthority(), url.getRawPath());
    }

    /**
     * What was asked.
     *
     * @param module Module version
     * @param headers Request headers
     * @param audit Audit context, captured before any hop
     * @since 2.2.21
     */
    private record Asked(ModuleCoordinates module, Headers headers, AuditContext audit) {

        /**
         * Login of the request, {@code anonymous} without credentials.
         *
         * @return User name
         */
        String user() {
            return ModuleCooldown.user(this.headers);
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
     * What a commit is of.
     *
     * @param released Release date cooldown judged
     * @param strip The re-pack
     * @param commit The storage the writer commits through
     * @since 2.2.21
     */
    private record Stored(
        Optional<Instant> released, StripTopDirectory strip, FirstCommit commit
    ) {
    }

    /**
     * An answer, and when what it stores is stored or given up.
     *
     * @param response Answer
     * @param settled Completes when the archive is stored or will not be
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
