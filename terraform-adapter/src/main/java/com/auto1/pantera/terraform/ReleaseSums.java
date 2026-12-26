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
import com.auto1.pantera.asto.ValueNotFoundException;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.RsStatus;
import com.auto1.pantera.http.UpstreamStatusException;
import com.auto1.pantera.http.cache.UpstreamMiss;
import com.auto1.pantera.http.context.CallerContext;
import com.auto1.pantera.http.log.EcsLogger;
import com.auto1.pantera.http.log.FailureCause;
import com.auto1.pantera.http.log.RequestReasons;
import com.auto1.pantera.http.log.ServerErrorLog;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * The {@code SHA256SUMS} of a HashiCorp release, checked against one of its
 * signature files before anything of the release is served.
 *
 * <ul>
 *   <li>The {@code SHA256SUMS} and the signature: from storage when stored,
 *   else from releases.hashicorp.com (at most
 *   {@value ProviderShasums#MAX_SUMS} and
 *   {@value ProviderShasums#MAX_SIGNATURE} bytes). A stored copy is checked
 *   again, never trusted because it is stored.</li>
 *   <li>No signature published: 403 {@code unsigned}, whatever the scope
 *   allows for providers: a release is never served unsigned.</li>
 *   <li>The signature must be made by a key an admin pre-seeded in the scope
 *   {@value #SCOPE}, the scope of HashiCorp's providers: a key pinned on
 *   first use by a {@code hashicorp/*} provider download trusts a release as
 *   well. The check only reads the keyring
 *   ({@link ProviderTrust#readOnly()}): no key is offered, pinned or stored
 *   pending, and no scope is marked. No trusted key, or a signature by
 *   another key: 403 {@code untrusted_key}, telling the admin to pre-seed
 *   HashiCorp's key; a signature that does not match the file: 403
 *   {@code tampered}; one that cannot be read, or a file that is not a
 *   {@code SHA256SUMS}: 403 {@code malformed}; a keyring that cannot be
 *   read: 503 {@code keyring_unavailable}.</li>
 *   <li>The files fetched are stored by {@link #store}, the signature first,
 *   when the caller decides; never for a Troubleshoot replay.</li>
 * </ul>
 *
 * @since 2.2.21
 */
final class ReleaseSums {

    /**
     * Scope of HashiCorp's keys, as the keyring keeps it (lower case): the
     * namespace of HashiCorp's providers on registry.terraform.io, whatever
     * the remote of the repository is, since releases are HashiCorp's. An
     * admin pre-seeds a key in it, or a {@code hashicorp/*} provider download
     * pins one on first use; releases only read it.
     */
    static final String SCOPE = "terraform:registry.terraform.io/hashicorp";

    /**
     * What an admin has to do when no key verifies a release.
     */
    static final String PRESEED =
        "pre-seed HashiCorp's key in the PGP keyring under scope " + ReleaseSums.SCOPE;

    /**
     * Logger name.
     */
    private static final String LOGGER = "com.auto1.pantera.terraform";

    /**
     * Hosts files may be fetched from.
     */
    private final DownloadHosts hosts;

    /**
     * Storage of the repository.
     */
    private final Storage storage;

    /**
     * Signature check that only reads the keyring.
     */
    private final ProviderTrust trust;

    /**
     * Repository name.
     */
    private final String rname;

    /**
     * Where the keyring is read: it may block.
     */
    private final Executor executor;

    /**
     * {@code Last-Modified} of stored {@code SHA256SUMS}, by storage key: the
     * upstream's date of the copy that was stored, which storage does not
     * keep.
     */
    private final Cache<String, Instant> modified;

    /**
     * Lookups of the date of a stored {@code SHA256SUMS}, by storage key:
     * one at a time, and one that failed or found no date is not repeated
     * for a minute.
     */
    private final Cache<String, Lookup> looked;

    /**
     * Clock.
     */
    private final Clock clock;

    /**
     * Ctor.
     *
     * @param hosts Hosts files may be fetched from
     * @param storage Storage of the repository
     * @param trust Signature check; only its read-only form is used
     * @param rname Repository name
     * @param executor Where the keyring is read
     * @param clock Clock
     * @checkstyle ParameterNumberCheck (10 lines)
     */
    ReleaseSums(
        final DownloadHosts hosts, final Storage storage, final ProviderTrust trust,
        final String rname, final Executor executor, final Clock clock
    ) {
        this.clock = clock;
        this.looked = Caffeine.newBuilder().maximumSize(10_000L).build();
        this.hosts = hosts;
        this.storage = storage;
        this.trust = trust.readOnly();
        this.rname = rname;
        this.executor = executor;
        this.modified = Caffeine.newBuilder().maximumSize(10_000L).build();
    }

    /**
     * Check the {@code SHA256SUMS} of a release against a signature file.
     *
     * @param signature The signature file
     * @param headers Request headers: reason slot, trace
     * @param caller Logging context of the request
     * @return Ready, or the refusal to answer; never fails
     */
    CompletableFuture<Outcome> checked(
        final ReleasePath signature, final Headers headers, final CallerContext caller
    ) {
        final ReleasePath sums = signature.sums();
        final CompletableFuture<Optional<byte[]>> stored =
            this.load(sums.key(), ProviderShasums.MAX_SUMS);
        final CompletableFuture<Optional<byte[]>> signed =
            this.load(signature.key(), ProviderShasums.MAX_SIGNATURE);
        return stored.thenCombine(signed, Material::new).handle(
            (mat, err) -> {
                final CompletableFuture<Outcome> res;
                if (err == null) {
                    res = this.completed(mat, new Asked(sums, signature, headers, caller));
                } else {
                    res = CompletableFuture.completedFuture(
                        this.unreadable(sums, headers, err)
                    );
                }
                return res;
            }
        ).thenCompose(Function.identity());
    }

    /**
     * Store what a check fetched, the signature first, so a stored
     * {@code SHA256SUMS} always has a signature beside it. A failed write is
     * logged; the answer stands, and a later request fetches the files again.
     *
     * @param ready Checked files
     * @param headers Request headers
     * @return Completion; never fails
     */
    CompletableFuture<Void> store(final Ready ready, final Headers headers) {
        final CompletableFuture<Void> sig;
        if (ready.fetched().signature()) {
            sig = this.storage.save(
                ready.signature().key(), new Content.From(ready.signatureFile())
            );
        } else {
            sig = CompletableFuture.completedFuture(null);
        }
        final CompletableFuture<Void> res;
        if (ready.fetched().sums()) {
            res = sig.thenCompose(
                none -> this.storage.save(ready.sums().key(), new Content.From(ready.sumsFile()))
            ).thenRun(
                () -> ready.modified().ifPresent(
                    when -> this.modified.put(ready.sums().key().string(), when)
                )
            );
        } else {
            res = sig;
        }
        return res.exceptionally(
            err -> {
                EcsLogger.warn(ReleaseSums.LOGGER)
                    .message("The checked SHA256SUMS of a HashiCorp release could not be stored")
                    .eventCategory("file")
                    .eventAction("cache_write")
                    .eventOutcome("failure")
                    .field("repository.name", this.rname)
                    .field("url.path", ready.sums().path())
                    .requestContext(headers)
                    .error(err)
                    .field("log.source", "application")
                    .log();
                return null;
            }
        );
    }

    /**
     * Release date of a checked {@code SHA256SUMS}: the {@code Last-Modified}
     * releases.hashicorp.com sent with it. A stored copy has the one
     * remembered when it was stored or last asked for; when none is
     * remembered (after a restart) releases.hashicorp.com is asked for the
     * file again (its bytes are not used) and the date is remembered.
     *
     * @param ready Checked files
     * @return Date, when known
     */
    CompletableFuture<Optional<Instant>> released(final Ready ready) {
        final CompletableFuture<Optional<Instant>> res;
        final Optional<Instant> known = Optional.ofNullable(
            this.modified.getIfPresent(ready.sums().key().string())
        );
        if (ready.fetched().sums() || known.isPresent()) {
            res = CompletableFuture.completedFuture(
                ready.fetched().sums() ? ready.modified() : known
            );
        } else {
            res = this.fetch(ready.sums().upstream(), ProviderShasums.MAX_SUMS, false).thenApply(
                got -> {
                    got.modified().ifPresent(
                        when -> this.modified.put(ready.sums().key().string(), when)
                    );
                    return got.modified();
                }
            );
        }
        return res;
    }

    /**
     * Release date of a stored {@code SHA256SUMS}, without checking it: the
     * {@code Last-Modified} remembered for it; when none is remembered (after
     * a restart) and the file is stored, releases.hashicorp.com is asked for
     * it again (its bytes are not used) and the date is remembered. A
     * {@code SHA256SUMS} that is not stored has no date.
     *
     * @param sums The {@code SHA256SUMS}
     * @return Date, when known; fails when it cannot be asked for
     */
    CompletableFuture<Optional<Instant>> storedRelease(final ReleasePath sums) {
        final Optional<Instant> known = Optional.ofNullable(
            this.modified.getIfPresent(sums.key().string())
        );
        final CompletableFuture<Optional<Instant>> res;
        if (known.isPresent()) {
            res = CompletableFuture.completedFuture(known);
        } else {
            final Instant now = this.clock.instant();
            res = this.looked.asMap().compute(
                sums.key().string(),
                (key, old) -> {
                    final Lookup next;
                    if (old != null && old.fresh(now)) {
                        next = old;
                    } else {
                        next = new Lookup(this.dateOf(sums), now);
                    }
                    return next;
                }
            ).date();
        }
        return res;
    }

    /**
     * Last-Modified of a stored {@code SHA256SUMS}, asked of the release
     * host with a HEAD: no bytes are read. Remembered when found.
     *
     * @param sums The {@code SHA256SUMS}
     * @return Date, when the file is stored and the host gives one
     */
    private CompletableFuture<Optional<Instant>> dateOf(final ReleasePath sums) {
        return this.storage.exists(sums.key()).thenCompose(
            held -> {
                final CompletableFuture<Optional<Instant>> next;
                if (held) {
                    next = this.hosts.head(sums.upstream()).thenCompose(
                        res -> res.body().discard().handle((none, err) -> null).thenCompose(
                            none -> {
                                final CompletableFuture<Optional<Instant>> out;
                                if (res.status().success()) {
                                    final Optional<Instant> when =
                                        ProviderShasums.lastModified(res.headers());
                                    when.ifPresent(
                                        found -> this.modified.put(sums.key().string(), found)
                                    );
                                    out = CompletableFuture.completedFuture(when);
                                } else {
                                    out = CompletableFuture.failedFuture(
                                        new UpstreamStatusException(
                                            res.status().code(), res.headers()
                                        )
                                    );
                                }
                                return out;
                            }
                        )
                    );
                } else {
                    next = CompletableFuture.completedFuture(Optional.empty());
                }
                return next;
            }
        );
    }

    /**
     * Fetch what is not stored, then check it.
     *
     * @param mat The stored copies
     * @param asked What was asked
     * @return Outcome; never fails
     */
    private CompletableFuture<Outcome> completed(final Material mat, final Asked asked) {
        final CompletableFuture<Fetched> file = mat.sums()
            .map(bytes -> CompletableFuture.completedFuture(Fetched.stored(bytes)))
            .orElseGet(
                () -> this.fetch(asked.sums().upstream(), ProviderShasums.MAX_SUMS, false)
            );
        final CompletableFuture<Fetched> sig = mat.signature()
            .map(bytes -> CompletableFuture.completedFuture(Fetched.stored(bytes)))
            .orElseGet(
                () -> this.fetch(asked.signature().upstream(), ProviderShasums.MAX_SIGNATURE, true)
            );
        return file.thenCombine(sig, Pair::new)
            .thenCompose(pair -> this.verified(asked, pair))
            .exceptionally(err -> this.failed(asked.sums(), asked.headers(), err));
    }

    /**
     * The answer when a stored {@code SHA256SUMS} or signature cannot be read:
     * the cache fails, not releases.hashicorp.com, and nothing is fetched in
     * its place.
     *
     * @param sums The {@code SHA256SUMS}
     * @param headers Request headers
     * @param err Failure
     * @return Refusal, 503 {@code storage_unavailable}
     */
    private Outcome unreadable(final ReleasePath sums, final Headers headers, final Throwable err) {
        new ServerErrorLog(ReleaseSums.LOGGER, "cache_read", headers)
            .repository(this.rname)
            .path(sums.path())
            .status(RsStatus.SERVICE_UNAVAILABLE.code())
            .reason("storage_unavailable")
            .failure(err)
            .error("The stored SHA256SUMS of a HashiCorp release, or its signature, cannot be read");
        RequestReasons.instance().note(headers, "storage_unavailable");
        return new Refused(
            ResponseBuilder.unavailable()
                .jsonBody(ModuleCooldown.errors("The cache of this repository cannot be read now"))
                .build(),
            "storage_unavailable"
        );
    }

    /**
     * Check the signature on a worker, then the file.
     *
     * @param asked What was asked
     * @param pair The {@code SHA256SUMS} and its signature
     * @return Outcome
     */
    private CompletableFuture<Outcome> verified(final Asked asked, final Pair pair) {
        final CompletableFuture<Outcome> res;
        if (pair.signature().bytes().isEmpty() || pair.signature().bytes().get().length == 0) {
            res = CompletableFuture.completedFuture(
                this.refused(
                    asked, ProviderTrust.UNSIGNED,
                    String.format(
                        "%s has no signature %s; a HashiCorp release is never served unsigned",
                        asked.what(), asked.signature().name()
                    )
                )
            );
        } else {
            res = this.judged(asked, pair).thenApply(
                verdict -> verdict.map(found -> this.accepted(asked, pair, found)).orElseGet(
                    () -> {
                        RequestReasons.instance().note(asked.headers(), "keyring_unavailable");
                        return new Refused(
                            ResponseBuilder.unavailable()
                                .jsonBody(ModuleCooldown.errors("The PGP keyring cannot be read"))
                                .build(),
                            "keyring_unavailable"
                        );
                    }
                )
            );
        }
        return res;
    }

    /**
     * The verdict on the signature, judged on the executor. A scope with no
     * key that may verify is refused before the signature is looked at: a
     * release is never checked as unsigned.
     *
     * @param asked What was asked
     * @param pair The {@code SHA256SUMS} and its signature
     * @return Verdict; empty when the keyring cannot be read
     */
    private CompletableFuture<Optional<ProviderTrust.Verdict>> judged(
        final Asked asked, final Pair pair
    ) {
        final Supplier<ProviderTrust.Verdict> task = () -> {
            final ProviderTrust.Verdict verdict;
            if (this.trust.signers(ReleaseSums.SCOPE).isEmpty()) {
                verdict = new ProviderTrust.Refused(ProviderTrust.UNTRUSTED);
            } else {
                verdict = this.trust.verify(
                    ReleaseSums.SCOPE, pair.sums().bytes().get(), pair.signature().bytes(),
                    List.of(), asked.what() + " in repository " + this.rname
                );
            }
            return verdict;
        };
        return asked.caller().resume(
            CompletableFuture.supplyAsync(
                () -> {
                    final AtomicReference<Optional<ProviderTrust.Verdict>> out =
                        new AtomicReference<>(Optional.empty());
                    asked.caller().run(
                        () -> {
                            try {
                                out.set(Optional.of(task.get()));
                            } catch (final IllegalStateException err) {
                                new ServerErrorLog(
                                    ReleaseSums.LOGGER, "pgp_keyring", asked.headers()
                                ).repository(this.rname)
                                    .path(asked.signature().path())
                                    .status(RsStatus.SERVICE_UNAVAILABLE.code())
                                    .reason("keyring_unavailable")
                                    .failure(err)
                                    .error("The PGP keyring cannot be read");
                            }
                        }
                    );
                    return out.get();
                },
                this.executor
            )
        );
    }

    /**
     * The outcome of a verdict.
     *
     * @param asked What was asked
     * @param pair The {@code SHA256SUMS} and its signature
     * @param verdict Verdict on the signature
     * @return Ready only for a signature a trusted key verified
     */
    private Outcome accepted(
        final Asked asked, final Pair pair, final ProviderTrust.Verdict verdict
    ) {
        final Outcome res;
        if (verdict instanceof ProviderTrust.Verified) {
            final Optional<Map<String, String>> listed =
                ProviderShasums.parse(pair.sums().bytes().get());
            if (listed.isEmpty()) {
                res = this.refused(
                    asked, ProviderTrust.MALFORMED,
                    "The SHA256SUMS of " + asked.what() + " is not a list of sums"
                );
            } else {
                res = new Ready(
                    asked.sums(), asked.signature(), pair.sums().bytes().get(),
                    pair.signature().bytes().get(), listed.get(), pair.sums().modified(),
                    new Fetches(!pair.sums().stored(), !pair.signature().stored())
                );
            }
        } else if (verdict instanceof ProviderTrust.Refused refused
            && !ProviderTrust.UNSIGNED.equals(refused.reason())) {
            res = this.refused(asked, refused.reason(), ReleaseSums.text(asked, refused.reason()));
        } else {
            // A signature is there, so a verdict of "unsigned" only means no
            // key of the scope could judge it (the keys were dropped since
            // they were read): never served unsigned.
            res = this.refused(
                asked, ProviderTrust.UNTRUSTED, ReleaseSums.text(asked, ProviderTrust.UNTRUSTED)
            );
        }
        return res;
    }

    /**
     * A refusal with the error document Terraform prints, logged for the
     * admin.
     *
     * @param asked What was asked
     * @param reason Reason token, noted for the access record
     * @param text Message
     * @return Refusal
     */
    private Outcome refused(final Asked asked, final String reason, final String text) {
        EcsLogger.warn(ReleaseSums.LOGGER)
            .message(text)
            .eventCategory("web")
            .eventAction("proxy_request")
            .eventOutcome("failure")
            .field("event.reason", reason)
            .field("repository.name", this.rname)
            .field("package.name", asked.sums().product())
            .field("package.version", asked.sums().version())
            .field("url.path", asked.signature().path())
            .requestContext(asked.headers())
            .field("log.source", "application")
            .log();
        RequestReasons.instance().note(asked.headers(), reason);
        return new Refused(
            ResponseBuilder.forbidden().jsonBody(ModuleCooldown.errors(text)).build(), reason
        );
    }

    /**
     * The answer to a failure on the way: a host or a redirect that is not
     * allowed, or what releases.hashicorp.com answered.
     *
     * @param sums The {@code SHA256SUMS}
     * @param headers Request headers
     * @param err Failure
     * @return Refusal
     */
    private Outcome failed(final ReleasePath sums, final Headers headers, final Throwable err) {
        final Throwable root = new FailureCause(err).root();
        final Outcome res;
        if (root instanceof DownloadHosts.NotAllowed refused) {
            res = new Refused(
                ReleaseSums.notAllowed(this.rname, sums, headers, refused.host()),
                "download_host_not_allowed"
            );
        } else {
            final String reason;
            if (root instanceof UpstreamStatusException status) {
                reason = RequestReasons.upstream(status.status());
            } else {
                reason = new FailureCause(err).reason();
            }
            res = new Refused(
                new UpstreamMiss(ReleaseSums.LOGGER, this.rname, sums.path(), headers)
                    .failed(err, "HashiCorp release SHA256SUMS"),
                reason
            );
        }
        return res;
    }

    /**
     * Read a stored file.
     *
     * @param key Key
     * @param limit Most bytes
     * @return Bytes; empty when not stored; fails when the stored file cannot
     *  be read
     */
    private CompletableFuture<Optional<byte[]>> load(final Key key, final int limit) {
        return this.storage.value(key)
            .thenCompose(content -> DownloadHosts.read(content, limit))
            .thenApply(Optional::of)
            .exceptionally(
                err -> {
                    if (new FailureCause(err).root() instanceof ValueNotFoundException) {
                        return Optional.empty();
                    }
                    throw new CompletionException(err);
                }
            );
    }

    /**
     * Fetch a file of releases.hashicorp.com.
     *
     * @param url URL
     * @param limit Most bytes
     * @param optional Whether a 404 means there is no such file (a signature)
     *  rather than a failure
     * @return Bytes, when there are, and the Last-Modified; an answer that is
     *  not 2xx (nor an optional file's 404) fails with
     *  {@link UpstreamStatusException}
     */
    private CompletableFuture<Fetched> fetch(
        final URI url, final int limit, final boolean optional
    ) {
        return this.hosts.get(url).thenCompose(
            res -> {
                final CompletableFuture<Fetched> next;
                if (res.status().success()) {
                    final Optional<Instant> modified = ProviderShasums.lastModified(res.headers());
                    next = DownloadHosts.read(res.body(), limit)
                        .thenApply(bytes -> new Fetched(Optional.of(bytes), modified, false));
                } else if (optional && res.status() == RsStatus.NOT_FOUND) {
                    next = res.body().discard().handle((none, err) -> null).thenApply(
                        none -> new Fetched(Optional.empty(), Optional.empty(), false)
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
        );
    }

    /**
     * Refusal of a host, or of a redirect hop, that is not allowed.
     *
     * @param rname Repository name
     * @param file File asked
     * @param headers Request headers
     * @param refused Host refused
     * @return Answer
     */
    static Response notAllowed(
        final String rname, final ReleasePath file, final Headers headers, final String refused
    ) {
        EcsLogger.warn(ReleaseSums.LOGGER)
            .message(
                "A HashiCorp release is fetched from a host that is not in download_hosts: "
                    + refused
            )
            .eventCategory("network")
            .eventAction("proxy_request")
            .eventOutcome("failure")
            .field("event.reason", "download_host_not_allowed")
            .field("destination.address", refused)
            .field("repository.name", rname)
            .field("url.path", file.path())
            .requestContext(headers)
            .field("log.source", "application")
            .log();
        RequestReasons.instance().note(headers, "download_host_not_allowed");
        return ResponseBuilder.badGateway().jsonBody(
            ModuleCooldown.errors(
                "HashiCorp releases are fetched from a host this repository does not allow: "
                    + refused
            )
        ).build();
    }

    /**
     * Message of a refused signature.
     *
     * @param asked What was asked
     * @param reason Reason
     * @return Message
     */
    private static String text(final Asked asked, final String reason) {
        final String res;
        if (ProviderTrust.UNTRUSTED.equals(reason)) {
            res = String.format(
                "%s is not signed by a key this repository trusts for HashiCorp releases; %s",
                asked.what(), ReleaseSums.PRESEED
            );
        } else if (ProviderTrust.TAMPERED.equals(reason)) {
            res = String.format(
                "The signature %s does not match the SHA256SUMS of %s",
                asked.signature().name(), asked.what()
            );
        } else {
            res = String.format(
                "The signature %s of %s cannot be read", asked.signature().name(), asked.what()
            );
        }
        return res;
    }

    /**
     * What {@link #checked} came to.
     *
     * @since 2.2.21
     */
    sealed interface Outcome permits Ready, Refused {
    }

    /**
     * A lookup of a date, and when it was started.
     *
     * @param date The lookup
     * @param since When it started
     */
    private record Lookup(CompletableFuture<Optional<Instant>> date, Instant since) {

        /**
         * Whether it is shared: one under way is, one that failed or found no
         * date for a minute.
         *
         * @param now Now
         * @return True to reuse it
         */
        boolean fresh(final Instant now) {
            return !this.date.isDone() || this.since.plusSeconds(60L).isAfter(now);
        }
    }

    /**
     * A {@code SHA256SUMS} signed by a key an admin pre-seeded.
     *
     * @param sums The {@code SHA256SUMS}
     * @param signature The signature that verified it
     * @param sumsFile Its bytes
     * @param signatureFile The signature's bytes
     * @param listed Lower-case hex SHA-256 by file name, as the file lists them
     * @param modified Last-Modified of a {@code SHA256SUMS} fetched now
     * @param fetched Which of the two were fetched, not read from storage
     * @since 2.2.21
     * @checkstyle ParameterNumberCheck (10 lines)
     */
    record Ready(
        ReleasePath sums, ReleasePath signature, byte[] sumsFile, byte[] signatureFile,
        Map<String, String> listed, Optional<Instant> modified, Fetches fetched
    ) implements Outcome {
    }

    /**
     * A refusal: the answer for the client, its reason already noted.
     *
     * @param response Answer
     * @param reason Reason token
     * @since 2.2.21
     */
    record Refused(Response response, String reason) implements Outcome {
    }

    /**
     * Which files a check fetched from releases.hashicorp.com.
     *
     * @param sums Whether the {@code SHA256SUMS} was fetched
     * @param signature Whether the signature was fetched
     * @since 2.2.21
     */
    record Fetches(boolean sums, boolean signature) {
    }

    /**
     * What was asked.
     *
     * @param sums The {@code SHA256SUMS}
     * @param signature The signature it is checked against
     * @param headers Request headers
     * @param caller Logging context of the request
     */
    private record Asked(
        ReleasePath sums, ReleasePath signature, Headers headers, CallerContext caller
    ) {

        /**
         * The release, for messages.
         *
         * @return {@code HashiCorp release <product> <version>}
         */
        String what() {
            return String.format(
                "HashiCorp release %s %s", this.sums.product(), this.sums.version()
            );
        }
    }

    /**
     * The stored copies.
     *
     * @param sums The {@code SHA256SUMS}, when stored
     * @param signature The signature, when stored
     */
    private record Material(Optional<byte[]> sums, Optional<byte[]> signature) {
    }

    /**
     * A file, stored or fetched.
     *
     * @param bytes Its bytes; empty for a signature releases.hashicorp.com
     *  does not have
     * @param modified Last-Modified of a fetched file
     * @param stored Whether it was read from storage
     */
    private record Fetched(Optional<byte[]> bytes, Optional<Instant> modified, boolean stored) {

        /**
         * A stored file.
         *
         * @param bytes Its bytes
         * @return File
         */
        static Fetched stored(final byte[] bytes) {
            return new Fetched(Optional.of(bytes), Optional.empty(), true);
        }
    }

    /**
     * The {@code SHA256SUMS} and its signature.
     *
     * @param sums The {@code SHA256SUMS}
     * @param signature Its signature
     */
    private record Pair(Fetched sums, Fetched signature) {
    }
}
