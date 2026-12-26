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
import com.auto1.pantera.asto.Key;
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
import com.auto1.pantera.http.context.CallerContext;
import com.auto1.pantera.http.context.ContextualExecutor;
import com.auto1.pantera.http.context.RequestContext;
import com.auto1.pantera.http.fault.Fault;
import com.auto1.pantera.http.fault.Result;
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
import com.auto1.pantera.scheduling.ArtifactEvent;
import io.reactivex.Flowable;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import javax.json.Json;
import javax.json.JsonObject;
import org.reactivestreams.Publisher;

/**
 * Package files of a provider version,
 * {@code GET /providers/{ns}/{type}/{version}/{file}}: the package of a
 * platform ({@code terraform-provider-<type>_<version>_<os>_<arch>.zip}), the
 * version's {@code SHA256SUMS} and its {@code .sig}, under the names the
 * download answer ({@link ProviderDownloadSlice}) links to. Any other file
 * name is 404 {@code not_found}, and nothing is asked upstream for it.
 *
 * <ul>
 *   <li><b>Stored:</b> a package is judged again by cooldown by its release
 *   date alone, and only a block refuses it (where cooldown does not apply
 *   nothing is asked); then served with one storage read. A file is stored only once it passed the checks
 *   below. Dropping a key from
 *   the keyring later does not take the packages it verified out of the
 *   cache; evicting them does.</li>
 *   <li><b>{@code SHA256SUMS} or signature not stored:</b> the registry's
 *   versions list names the platforms of the version, and the
 *   {@code SHA256SUMS} is checked and stored ({@link ProviderShasums#ensure})
 *   through the download answer of the first one, then served. A version
 *   the list does not have is 404 {@code not_found}.</li>
 *   <li><b>Package not stored:</b> the {@code SHA256SUMS} is checked for the
 *   platform asked, cooldown included (it fails closed); its line for the
 *   package is the sum the package must have. In a namespace that allows
 *   unsigned providers that sum is pinned the first time
 *   ({@link ShasumPins}), and a different sum later is 403
 *   {@code tampered}. The package is fetched from the registry's
 *   {@code download_url} for the platform through {@link DownloadHosts}
 *   (every redirect hop checked) and streamed to the client through a
 *   {@link ProxyCacheWriter}, which stores it only once its SHA-256 is that
 *   sum. A package with another sum is broken off before its last chunk
 *   ({@link CheckedBody}) and not stored; a download host whose answer
 *   declares an empty package ({@code Content-Length: 0}) is refused before
 *   anything is sent to the client (403 {@code tampered}). One request at a time stores a package: a request
 *   that comes while another one's download of it is under way fetches its
 *   own copy, checked the same way, and hands it on without storing it. No
 *   request waits for another client's download, which runs at that
 *   client's pace, and no two write one key. A download that stores a
 *   package and whose client does not start reading it within the claim
 *   (the repository's proxy timeout and a margin: the request has been
 *   answered otherwise) no longer keeps the next request from storing the
 *   package. The request that takes the writer's slot reads storage again
 *   first, and its commit never replaces a stored package nor puts a sum
 *   beside it ({@link FirstCommit}): a writer that comes late hands its
 *   client its own checked copy, stores nothing and queues no event. Once
 *   the package is stored, one artifact event names the version: every
 *   platform's package shares its row; the cache writer keeps the verified
 *   sum beside it ({@code <package>.sha256}, not served).</li>
 * </ul>
 *
 * <p>A Troubleshoot replay is answered as a client's request would be, and
 * stores no file, pins no sum and queues no event.</p>
 *
 * @since 2.2.21
 */
@SuppressWarnings("PMD.TooManyMethods")
public final class ProviderPackageSlice implements Slice {

    /**
     * Repository type.
     */
    private static final String TYPE = "terraform-proxy";

    /**
     * Logger name.
     */
    private static final String LOGGER = "com.auto1.pantera.terraform";

    /**
     * Reason: the file is not one of the version's.
     */
    private static final String NOT_FOUND = "not_found";

    /**
     * Reason: cooldown blocks the version, or could not tell.
     */
    private static final String COOLDOWN = "cooldown_active";

    /**
     * Reason: the pins could not be read or written.
     */
    private static final String PINS_UNAVAILABLE = "pins_unavailable";

    /**
     * Longest a download is taken for the one storing a package: one that
     * has not ended by then lets the next request store the package.
     */
    private static final Duration FILL_TTL = Duration.ofMinutes(30);

    /**
     * Checked sums.
     */
    private final ProviderShasums shasums;

    /**
     * Registry.
     */
    private final RegistryClient registry;

    /**
     * Hosts a package may be fetched from.
     */
    private final DownloadHosts hosts;

    /**
     * Storage of the repository.
     */
    private final Storage storage;

    /**
     * Pins of the package sums.
     */
    private final ShasumPins pins;

    /**
     * Artifact events queue.
     */
    private final Optional<Queue<ArtifactEvent>> events;

    /**
     * Repository name.
     */
    private final String rname;

    /**
     * How long the download that stores a package may go unread before the
     * next request may store it.
     */
    private final Duration claim;

    /**
     * Clock.
     */
    private final Clock clock;

    /**
     * Where the pins are read and written: they may block.
     */
    private final Executor executor;

    /**
     * Downloads that store a package, by storage key: one at a time.
     */
    private final SingleFlight<String, Void> fills;

    /**
     * Ctor with the system clock, using the pins on the storage read pool.
     *
     * @param shasums Checked sums
     * @param registry Registry
     * @param hosts Hosts a package may be fetched from
     * @param storage Storage of the repository
     * @param pins Pins of the package sums
     * @param events Artifact events queue
     * @param rname Repository name
     * @param claim How long the download that stores a package may go unread
     * @checkstyle ParameterNumberCheck (10 lines)
     */
    public ProviderPackageSlice(
        final ProviderShasums shasums, final RegistryClient registry, final DownloadHosts hosts,
        final Storage storage, final ShasumPins pins, final Optional<Queue<ArtifactEvent>> events,
        final String rname, final Duration claim
    ) {
        this(
            shasums, registry, hosts, storage, pins, events, rname, claim, Clock.systemUTC(),
            StorageExecutors.READ
        );
    }

    /**
     * Ctor.
     *
     * @param shasums Checked sums
     * @param registry Registry
     * @param hosts Hosts a package may be fetched from
     * @param storage Storage of the repository
     * @param pins Pins of the package sums
     * @param events Artifact events queue
     * @param rname Repository name
     * @param claim How long the download that stores a package may go unread
     * @param clock Clock
     * @param executor Where the pins are read and written
     * @checkstyle ParameterNumberCheck (10 lines)
     */
    public ProviderPackageSlice(
        final ProviderShasums shasums, final RegistryClient registry, final DownloadHosts hosts,
        final Storage storage, final ShasumPins pins, final Optional<Queue<ArtifactEvent>> events,
        final String rname, final Duration claim, final Clock clock, final Executor executor
    ) {
        this.shasums = shasums;
        this.registry = registry;
        this.hosts = hosts;
        this.storage = storage;
        this.pins = pins;
        this.events = events;
        this.rname = rname;
        this.claim = claim;
        this.clock = clock;
        this.executor = executor;
        this.fills = new SingleFlight<>(
            ProviderPackageSlice.FILL_TTL, 10_000,
            ContextualExecutor.contextualize(ForkJoinPool.commonPool())
        );
    }

    @Override
    public CompletableFuture<Response> response(
        final RequestLine line, final Headers headers, final Content body
    ) {
        RequestContextHeaders.bindToMdc(headers);
        final Optional<PackageFile> file = PackageFile.parse(line.uri().getPath());
        final CompletableFuture<Response> res;
        if (file.isPresent()) {
            res = this.served(
                new Asked(file.get(), headers, new AuditContext(headers), new CallerContext())
            );
        } else {
            res = CompletableFuture.completedFuture(ProviderPackageSlice.notFound(headers));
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
                if (found.isPresent() && asked.file().kind() == Kind.PACKAGE) {
                    res = this.judged(asked, found.get());
                } else if (found.isPresent()) {
                    res = CompletableFuture.completedFuture(this.hit(asked, found.get()));
                } else if (asked.file().kind() != Kind.PACKAGE) {
                    res = this.sums(asked);
                } else if (asked.replay()) {
                    res = this.fill(asked, false).thenApply(Fill::response);
                } else {
                    res = this.single(asked);
                }
                return res;
            }
        ).exceptionally(
            err -> {
                new ServerErrorLog(ProviderPackageSlice.LOGGER, "cache_read", asked.headers())
                    .repository(this.rname)
                    .path(asked.path())
                    .status(RsStatus.INTERNAL_ERROR.code())
                    .failure(err)
                    .error("A provider package file could not be served");
                return ResponseBuilder.internalError().build();
            }
        );
    }

    /**
     * A stored package: judged again by cooldown, by its release date only
     * ({@link ProviderShasums#blockedStored}), then served. Where cooldown
     * does not apply nothing is asked of anybody. Only a block refuses it: a
     * date or a check that cannot be had serves the package, which was
     * admitted when it was stored.
     *
     * @param asked What was asked
     * @param content Stored content
     * @return Answer
     */
    private CompletableFuture<Response> judged(final Asked asked, final Content content) {
        final PackageFile file = asked.file();
        return this.shasums.blockedStored(
            file.ns(), file.type(), file.version(), asked.headers()
        ).thenApply(
            refusal -> {
                final Response res;
                if (refusal.isPresent()) {
                    this.denied(asked, ProviderPackageSlice.COOLDOWN);
                    res = refusal.get();
                } else {
                    res = this.hit(asked, content);
                }
                return res;
            }
        );
    }

    /**
     * Serve a stored file. It was checked when it was stored; storage's own
     * content is the body, so the answer carries its date.
     *
     * @param asked What was asked
     * @param content Stored content
     * @return Answer
     */
    private Response hit(final Asked asked, final Content content) {
        if (asked.file().kind() == Kind.PACKAGE) {
            AuditLogger.access(
                asked.audit(), ProviderPackageSlice.TYPE, this.rname, asked.artifact(),
                asked.file().version(), content.size().orElse(0L), asked.user(),
                AuditLogger.OUTCOME_SUCCESS, null
            );
        }
        return ResponseBuilder.ok().body(content).build();
    }

    /**
     * The {@code SHA256SUMS} or its signature, not stored: checked and stored
     * through the first platform the registry lists for the version, then
     * served as checked.
     *
     * @param asked What was asked
     * @return Answer
     */
    private CompletableFuture<Response> sums(final Asked asked) {
        final PackageFile file = asked.file();
        return this.registry.providerVersions(file.ns(), file.type()).thenCompose(
            versions -> {
                final Optional<Platform> first = versions.stream()
                    .filter(ver -> ver.version().equals(file.version()))
                    .findFirst()
                    .flatMap(ver -> ver.platforms().stream().findFirst());
                final CompletableFuture<Response> res;
                if (first.isPresent()) {
                    res = this.shasums.ensure(
                        file.ns(), file.type(), file.version(), first.get().os(),
                        first.get().arch(), asked.headers()
                    ).thenApply(outcome -> ProviderPackageSlice.sumsAnswer(asked, outcome));
                } else {
                    res = CompletableFuture.completedFuture(
                        ProviderPackageSlice.notFound(asked.headers())
                    );
                }
                return res;
            }
        ).exceptionally(
            err -> new UpstreamMiss(
                ProviderPackageSlice.LOGGER, this.rname, asked.path(), asked.headers()
            ).failed(err, "Provider versions list")
        );
    }

    /**
     * A package not stored: the first request stores it; a request that
     * comes while that download is under way hands on a checked copy of its
     * own without storing it.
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
            // Whatever happens, the next request may store the package once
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
     * another writer may have stored the package after this request read it.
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
     * Give up the writer's slot of a package when the client of the download
     * that stores it has not started reading it within the claim: its
     * request was answered otherwise (timed out), and the download may never
     * be read.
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
                            EcsLogger.info(ProviderPackageSlice.LOGGER)
                                .message(
                                    String.format(
                                        "The download that stores %s was not read within %d ms;"
                                            + " the next request may store the package",
                                        asked.file().name(), this.claim.toMillis()
                                    )
                                )
                                .eventCategory("web")
                                .eventAction("cache_write")
                                .eventOutcome("failure")
                                .field("repository.name", this.rname)
                                .field("url.path", asked.path())
                                .requestContext(asked.headers())
                                .field("log.source", "application")
                                .log();
                        }
                    }
                );
        }
    }

    /**
     * Check the sums for the platform asked, then fetch the package.
     *
     * @param asked What was asked
     * @param store Whether this request stores the package
     * @return The answer, and when its storing is over
     */
    private CompletableFuture<Fill> fill(final Asked asked, final boolean store) {
        final PackageFile file = asked.file();
        return this.shasums.ensure(
            file.ns(), file.type(), file.version(), file.os(), file.arch(), asked.headers()
        ).thenCompose(
            outcome -> {
                final CompletableFuture<Fill> res;
                if (outcome instanceof ShasumsOutcome.Ready ready) {
                    res = this.expected(asked, ready, store);
                } else {
                    final ShasumsOutcome.Refusal refusal = (ShasumsOutcome.Refusal) outcome;
                    this.denied(asked, refusal.reason());
                    res = CompletableFuture.completedFuture(Fill.done(refusal.response()));
                }
                return res;
            }
        );
    }

    /**
     * The sum the package must have, pinned in a namespace that allows
     * unsigned providers.
     *
     * @param asked What was asked
     * @param ready Checked sums
     * @param store Whether this request stores the package
     * @return The answer, and when its storing is over
     */
    private CompletableFuture<Fill> expected(
        final Asked asked, final ShasumsOutcome.Ready ready, final boolean store
    ) {
        final String name = ready.info().filename();
        final String sum = ready.sums().get(name);
        final CompletableFuture<Fill> res;
        if (sum == null) {
            res = CompletableFuture.completedFuture(
                Fill.done(
                    this.tampered(asked, "The SHA256SUMS of the version lists no sum for " + name)
                )
            );
        } else if (ready.verdict() instanceof ProviderTrust.Unsigned) {
            res = this.pinned(asked, ready, sum).thenCompose(
                refusal -> refusal.map(answer -> CompletableFuture.completedFuture(Fill.done(answer)))
                    .orElseGet(() -> this.fetched(asked, ready, sum, store))
            );
        } else {
            res = this.fetched(asked, ready, sum, store);
        }
        return res;
    }

    /**
     * Pin the sum of an unsigned package on first use; a Troubleshoot replay
     * only reads the pin.
     *
     * @param asked What was asked
     * @param ready Checked sums
     * @param sum Sum the {@code SHA256SUMS} lists
     * @return The refusal when another sum is pinned or the pins cannot be
     *  used; empty to go on
     */
    private CompletableFuture<Optional<Response>> pinned(
        final Asked asked, final ShasumsOutcome.Ready ready, final String sum
    ) {
        final PackageFile file = asked.file();
        final String scope = ready.scope();
        final String provider = asked.artifact();
        final String platform = file.os() + "_" + file.arch();
        final Supplier<Optional<String>> check;
        if (asked.replay()) {
            check = () -> this.pins.pinned(scope, provider, file.version(), platform)
                .filter(pin -> !pin.equalsIgnoreCase(sum));
        } else {
            check = () -> this.pins.pinIfAbsent(scope, provider, file.version(), platform, sum);
        }
        return asked.caller().resume(CompletableFuture.supplyAsync(check, this.executor)).handle(
            (pin, err) -> {
                final Optional<Response> res;
                if (err != null) {
                    res = Optional.of(this.pinsUnavailable(asked, err));
                } else if (pin.isPresent()) {
                    res = Optional.of(
                        this.tampered(
                            asked,
                            String.format(
                                "The SHA256SUMS of the version lists %s for %s, but %s was pinned"
                                    + " when the package was first served",
                                sum, file.name(), pin.get()
                            )
                        )
                    );
                } else {
                    res = Optional.empty();
                }
                return res;
            }
        );
    }

    /**
     * Fetch the package from the registry's download URL for the platform.
     *
     * @param asked What was asked
     * @param ready Checked sums
     * @param sum Sum the package must have
     * @param store Whether this request stores the package
     * @return The answer, and when its storing is over
     */
    private CompletableFuture<Fill> fetched(
        final Asked asked, final ShasumsOutcome.Ready ready, final String sum,
        final boolean store
    ) {
        final URI url = ready.info().downloadUrl();
        return this.hosts.get(url).thenCompose(
            res -> {
                final CompletableFuture<Fill> next;
                if (res.status().success()) {
                    next = this.streamed(asked, ready, sum, new Fetch(url, res, store));
                } else {
                    next = res.body().discard().handle((none, err) -> null).thenApply(
                        none -> Fill.done(
                            new UpstreamMiss(
                                ProviderPackageSlice.LOGGER, this.rname, asked.path(),
                                asked.headers()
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
                        ProviderPackageSlice.LOGGER, this.rname, asked.path(), asked.headers()
                    ).failed(err, "Provider package download");
                }
                return Fill.done(answer);
            }
        );
    }

    /**
     * Stream the package to the client, checked; store it when this request
     * is the one that stores it.
     *
     * @param asked What was asked
     * @param ready Checked sums
     * @param sum Sum the package must have
     * @param fetch The download
     * @return The answer, and when its storing is over
     */
    private CompletableFuture<Fill> streamed(
        final Asked asked, final ShasumsOutcome.Ready ready, final String sum, final Fetch fetch
    ) {
        final Response res = fetch.answer();
        final CheckedBody checked = new CheckedBody(
            res.body(), sum, actual -> this.mismatch(asked, sum, actual)
        );
        final Optional<Long> size = res.body().size();
        final CompletableFuture<Fill> out;
        if (ProviderPackageSlice.declared(res.headers()).filter(len -> len == 0L).isPresent()) {
            // Nothing can be held back of an empty body: its answer would be
            // whole the moment its head is sent. The HTTP client's bodies
            // carry no size; the length the host declared is in its head.
            out = res.body().discard().handle((none, err) -> null).thenApply(
                none -> Fill.done(
                    this.tampered(
                        asked,
                        "The download host serves an empty file as " + asked.file().name()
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
            final Publisher<ByteBuffer> body = checked.flowable();
            final FirstCommit commit = new FirstCommit(this.storage, asked.file().key());
            out = new ProxyCacheWriter(commit, this.rname).streamThroughAndCommit(
                asked.file().key(), ProviderPackageSlice.logged(fetch.url()), size, body,
                Map.of(Fault.ChecksumAlgo.SHA256, ProviderPackageSlice.sidecar(sum)), Set.of(),
                new RequestContext(
                    asked.audit().traceId(), null, this.rname, asked.file().key().string()
                )
            ).toCompletableFuture().thenApply(
                result -> this.committing(asked, new Commit(ready, sum, checked, commit), result)
            );
        }
        return out;
    }

    /**
     * The answer of a package streaming through the cache writer.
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
                            this.queued(
                                asked, commit.ready(), commit.sum(), commit.checked().size()
                            );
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
            // drained the upstream body and logged the cause. (The writer
            // checks the sum only once the body ended, so it never refuses
            // here for the sum.)
            RequestReasons.instance().note(asked.headers(), "storage_unavailable");
            res = Fill.done(
                ResponseBuilder.badGateway()
                    .jsonBody(ProviderPackageSlice.errors("The package cannot be cached now"))
                    .build()
            );
        }
        return res;
    }

    /**
     * Queue the event of a stored package: one row per version, which the
     * packages of every platform share.
     *
     * @param asked What was asked
     * @param ready Checked sums
     * @param sum Its sum
     * @param size Its size
     */
    private void queued(
        final Asked asked, final ShasumsOutcome.Ready ready, final String sum, final long size
    ) {
        final PackageFile file = asked.file();
        this.events.ifPresent(
            queue -> queue.add(
                new ArtifactEvent(
                    ProviderPackageSlice.TYPE, this.rname, asked.user(), asked.artifact(),
                    file.version(), size, this.clock.millis(),
                    ready.released().map(Instant::toEpochMilli).orElse(null),
                    TerraformArtifact.providerDirectory(file.ns(), file.type(), file.version())
                ).withChecksum(sum).withRequestContext(asked.headers())
            )
        );
    }

    /**
     * Log a writer that came late: another download stored the package
     * first, and this one is not stored.
     *
     * @param asked What was asked
     */
    private void late(final Asked asked) {
        EcsLogger.info(ProviderPackageSlice.LOGGER)
            .message(
                String.format(
                    "%s was stored first by another download; this one is not stored",
                    asked.file().name()
                )
            )
            .eventCategory("file")
            .eventAction("cache_write")
            .field("repository.name", this.rname)
            .field("package.name", asked.artifact())
            .field("package.version", asked.file().version())
            .field("url.path", asked.path())
            .requestContext(asked.headers())
            .field("log.source", "application")
            .log();
    }

    /**
     * Audit a package served.
     *
     * @param asked What was asked
     * @param size Its size when known, else zero
     */
    private void accessed(final Asked asked, final long size) {
        AuditLogger.access(
            asked.audit(), ProviderPackageSlice.TYPE, this.rname, asked.artifact(),
            asked.file().version(), size, asked.user(), AuditLogger.OUTCOME_SUCCESS, null
        );
    }

    /**
     * Audit a package refused by cooldown or because it is not the signed
     * one.
     *
     * @param asked What was asked
     * @param reason Reason of the refusal
     */
    private void denied(final Asked asked, final String reason) {
        final String why;
        if (ProviderPackageSlice.COOLDOWN.equals(reason)) {
            why = AuditLogger.REASON_COOLDOWN_ACTIVE;
        } else if (ProviderTrust.TAMPERED.equals(reason)) {
            why = AuditLogger.REASON_CHECKSUM_MISMATCH;
        } else {
            why = null;
        }
        if (why != null) {
            AuditLogger.access(
                asked.audit(), ProviderPackageSlice.TYPE, this.rname, asked.artifact(),
                asked.file().version(), 0L, asked.user(), AuditLogger.OUTCOME_FAILURE, why
            );
        }
    }

    /**
     * A package whose bytes are not the ones its {@code SHA256SUMS} lists: it
     * is broken off and not stored.
     *
     * @param asked What was asked
     * @param expected Sum listed
     * @param actual Sum of the bytes
     */
    private void mismatch(final Asked asked, final String expected, final String actual) {
        EcsLogger.warn(ProviderPackageSlice.LOGGER)
            .message(
                String.format(
                    "%s is not the package its SHA256SUMS lists (SHA-256 %s, listed %s);"
                        + " the download is broken off and nothing is stored",
                    asked.file().name(), actual, expected
                )
            )
            .eventCategory("web")
            .eventAction("proxy_request")
            .eventOutcome("failure")
            .field("event.reason", ProviderTrust.TAMPERED)
            .field("repository.name", this.rname)
            .field("package.name", asked.artifact())
            .field("package.version", asked.file().version())
            .field("url.path", asked.path())
            .requestContext(asked.headers())
            .field("log.source", "application")
            .log();
        this.denied(asked, ProviderTrust.TAMPERED);
        RequestReasons.instance().note(asked.headers(), ProviderTrust.TAMPERED);
    }

    /**
     * Refusal of a package that does not match its sums or its pin.
     *
     * @param asked What was asked
     * @param text What is wrong
     * @return Answer
     */
    private Response tampered(final Asked asked, final String text) {
        EcsLogger.warn(ProviderPackageSlice.LOGGER)
            .message(text)
            .eventCategory("web")
            .eventAction("proxy_request")
            .eventOutcome("failure")
            .field("event.reason", ProviderTrust.TAMPERED)
            .field("repository.name", this.rname)
            .field("package.name", asked.artifact())
            .field("package.version", asked.file().version())
            .field("url.path", asked.path())
            .requestContext(asked.headers())
            .field("log.source", "application")
            .log();
        this.denied(asked, ProviderTrust.TAMPERED);
        RequestReasons.instance().note(asked.headers(), ProviderTrust.TAMPERED);
        return ResponseBuilder.forbidden().jsonBody(ProviderPackageSlice.errors(text)).build();
    }

    /**
     * Refusal of a download URL, or of a redirect hop, that is not allowed.
     *
     * @param asked What was asked
     * @param refused Host refused
     * @return Answer
     */
    private Response notAllowed(final Asked asked, final String refused) {
        EcsLogger.warn(ProviderPackageSlice.LOGGER)
            .message("The package download leads to a host that is not in download_hosts: " + refused)
            .eventCategory("network")
            .eventAction("proxy_request")
            .eventOutcome("failure")
            .field("event.reason", "download_host_not_allowed")
            .field("destination.address", refused)
            .field("repository.name", this.rname)
            .field("package.name", asked.artifact())
            .field("package.version", asked.file().version())
            .requestContext(asked.headers())
            .field("log.source", "application")
            .log();
        RequestReasons.instance().note(asked.headers(), "download_host_not_allowed");
        return ResponseBuilder.badGateway().jsonBody(
            ProviderPackageSlice.errors(
                "The package download leads to a host this repository does not allow: " + refused
            )
        ).build();
    }

    /**
     * Answer when the pins cannot be read or written.
     *
     * @param asked What was asked
     * @param err Failure
     * @return Answer
     */
    private Response pinsUnavailable(final Asked asked, final Throwable err) {
        new ServerErrorLog(ProviderPackageSlice.LOGGER, "shasum_pins", asked.headers())
            .repository(this.rname)
            .path(asked.path())
            .status(RsStatus.SERVICE_UNAVAILABLE.code())
            .reason(ProviderPackageSlice.PINS_UNAVAILABLE)
            .failure(err)
            .error("The pinned sums of provider packages cannot be read or written");
        return ResponseBuilder.unavailable().jsonBody(
            ProviderPackageSlice.errors("The pinned sums of provider packages cannot be read now")
        ).build();
    }

    /**
     * Answer for a {@code SHA256SUMS} or a signature that is not stored.
     *
     * @param asked What was asked
     * @param outcome Checked sums
     * @return The file as checked, or the refusal
     */
    private static Response sumsAnswer(final Asked asked, final ShasumsOutcome outcome) {
        final Response res;
        if (outcome instanceof ShasumsOutcome.Ready ready) {
            if (asked.file().kind() == Kind.SUMS) {
                res = ResponseBuilder.ok().body(ready.sumsFile()).build();
            } else {
                res = ready.signatureFile()
                    .map(sig -> ResponseBuilder.ok().body(sig).build())
                    .orElseGet(() -> ProviderPackageSlice.notFound(asked.headers()));
            }
        } else {
            res = ((ShasumsOutcome.Refusal) outcome).response();
        }
        return res;
    }

    /**
     * Length the download host declared for its body.
     *
     * @param headers Headers of its answer
     * @return Length; empty when not declared or not a number
     */
    static Optional<Long> declared(final Headers headers) {
        Optional<Long> res = Optional.empty();
        final List<String> values = headers.values("Content-Length");
        if (!values.isEmpty()) {
            try {
                res = Optional.of(Long.parseLong(values.get(0).trim()));
            } catch (final NumberFormatException err) {
                res = Optional.empty();
            }
        }
        return res;
    }

    /**
     * The sum a package must have, as the cache writer reads a checksum
     * sidecar.
     *
     * @param sum Hex sum
     * @return Supplier of the sidecar
     */
    static Supplier<CompletionStage<Optional<InputStream>>> sidecar(final String sum) {
        return () -> CompletableFuture.completedFuture(
            Optional.of(new ByteArrayInputStream(sum.getBytes(StandardCharsets.US_ASCII)))
        );
    }

    /**
     * A download URL as it may be logged: without its query, which may carry
     * a token.
     *
     * @param url URL
     * @return Scheme, host and path
     */
    static String logged(final URI url) {
        return String.format("%s://%s%s", url.getScheme(), url.getRawAuthority(), url.getRawPath());
    }

    /**
     * Not found.
     *
     * @param headers Request headers
     * @return 404
     */
    private static Response notFound(final Headers headers) {
        RequestReasons.instance().note(headers, ProviderPackageSlice.NOT_FOUND);
        return ResponseBuilder.notFound().build();
    }

    /**
     * Registry error document.
     *
     * @param text Message
     * @return {@code {"errors":["..."]}}
     */
    private static JsonObject errors(final String text) {
        return Json.createObjectBuilder()
            .add("errors", Json.createArrayBuilder().add(text))
            .build();
    }

    /**
     * Kind of a package file.
     *
     * @since 2.2.21
     */
    enum Kind {
        /**
         * The package of a platform.
         */
        PACKAGE,

        /**
         * The {@code SHA256SUMS} of the version.
         */
        SUMS,

        /**
         * Its signature.
         */
        SIGNATURE
    }

    /**
     * A file of a provider version, from the validated segments of its path.
     *
     * @param ns Namespace, lower case
     * @param type Type, lower case
     * @param version Version
     * @param kind Kind
     * @param os Operating system of a package, else empty
     * @param arch Architecture of a package, else empty
     * @param name File name, as this repository serves it
     * @since 2.2.21
     * @checkstyle ParameterNumberCheck (10 lines)
     */
    record PackageFile(
        String ns, String type, String version, Kind kind, String os, String arch, String name
    ) {

        /**
         * The file a path names.
         *
         * @param path Decoded path, {@code /providers/<ns>/<type>/<version>/<file>}
         * @return The file; empty when a segment is not valid or the name is
         *  not one of the version's files
         */
        static Optional<PackageFile> parse(final String path) {
            final String[] seg = path.split("/");
            Optional<PackageFile> res = Optional.empty();
            if (seg.length == 6) {
                try {
                    RegistryClient.name(seg[2]);
                    RegistryClient.name(seg[3]);
                    RegistryClient.version(seg[4]);
                    res = PackageFile.named(
                        seg[2].toLowerCase(Locale.ROOT), seg[3].toLowerCase(Locale.ROOT), seg[4],
                        seg[5]
                    );
                } catch (final IllegalArgumentException err) {
                    res = Optional.empty();
                }
            }
            return res;
        }

        /**
         * Storage key: the path under this repository.
         *
         * @return Key
         */
        Key key() {
            return new Key.From(
                TerraformArtifact.providerDirectory(this.ns, this.type, this.version), this.name
            );
        }

        /**
         * The file a name is.
         *
         * @param ns Namespace, lower case
         * @param type Type, lower case
         * @param version Version
         * @param file File name
         * @return The file; empty when it is not one of the version's
         */
        private static Optional<PackageFile> named(
            final String ns, final String type, final String version, final String file
        ) {
            Optional<PackageFile> res = Optional.empty();
            if (file.equals(TerraformArtifact.providerShasums(type, version))) {
                res = Optional.of(new PackageFile(ns, type, version, Kind.SUMS, "", "", file));
            } else if (file.equals(TerraformArtifact.providerSignature(type, version))) {
                res = Optional.of(
                    new PackageFile(ns, type, version, Kind.SIGNATURE, "", "", file)
                );
            } else {
                final String prefix = String.format("terraform-provider-%s_%s_", type, version);
                final String suffix = ".zip";
                if (file.startsWith(prefix) && file.endsWith(suffix)) {
                    final String[] platform = file.substring(
                        prefix.length(), file.length() - suffix.length()
                    ).split("_", -1);
                    if (platform.length == 2) {
                        RegistryClient.platform(platform[0]);
                        RegistryClient.platform(platform[1]);
                        if (file.equals(
                            TerraformArtifact.providerPackage(type, version, platform[0], platform[1])
                        )) {
                            res = Optional.of(
                                new PackageFile(
                                    ns, type, version, Kind.PACKAGE, platform[0], platform[1], file
                                )
                            );
                        }
                    }
                }
            }
            return res;
        }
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
        PackageFile file, Headers headers, AuditContext audit, CallerContext caller
    ) {

        /**
         * Artifact name, {@code <ns>/<type>}.
         *
         * @return Name
         */
        String artifact() {
            return TerraformArtifact.provider(this.file.ns(), this.file.type());
        }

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

        /**
         * Path of the request, for logs.
         *
         * @return Path
         */
        String path() {
            return "/" + this.file.key().string();
        }
    }

    /**
     * A download of a package.
     *
     * @param url Where it came from
     * @param answer Answer of the download host
     * @param store Whether this request stores the package
     * @since 2.2.21
     */
    private record Fetch(URI url, Response answer, boolean store) {
    }

    /**
     * What a commit is of.
     *
     * @param ready Checked sums
     * @param sum Sum the package must have
     * @param checked The checked body
     * @param storage The storage the writer commits through
     * @since 2.2.21
     */
    private record Commit(
        ShasumsOutcome.Ready ready, String sum, CheckedBody checked, FirstCommit storage
    ) {
    }

    /**
     * An answer, and when what it stores is stored or given up.
     *
     * @param response Answer
     * @param settled Completes when the package is stored or will not be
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
