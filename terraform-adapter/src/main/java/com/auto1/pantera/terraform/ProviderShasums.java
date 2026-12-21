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
import com.auto1.pantera.cooldown.api.CooldownBlock;
import com.auto1.pantera.cooldown.api.CooldownDependency;
import com.auto1.pantera.cooldown.api.CooldownInspector;
import com.auto1.pantera.cooldown.api.CooldownRequest;
import com.auto1.pantera.cooldown.api.CooldownResult;
import com.auto1.pantera.cooldown.api.CooldownService;
import com.auto1.pantera.cooldown.response.CooldownResponseFactory;
import com.auto1.pantera.cooldown.response.CooldownVerdicts;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.RsStatus;
import com.auto1.pantera.http.UpstreamStatusException;
import com.auto1.pantera.http.cache.UpstreamMiss;
import com.auto1.pantera.http.context.CallerContext;
import com.auto1.pantera.http.headers.Login;
import com.auto1.pantera.http.log.EcsLogger;
import com.auto1.pantera.http.log.FailureCause;
import com.auto1.pantera.http.log.RequestReasons;
import com.auto1.pantera.http.log.RequestTrace;
import com.auto1.pantera.http.log.ServerErrorLog;
import com.auto1.pantera.http.misc.StorageExecutors;
import com.auto1.pantera.scheduling.ArtifactEvent;
import com.auto1.pantera.security.pgp.ScopedKeyring;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.json.Json;

/**
 * The {@code SHA256SUMS} of a provider version, checked before anything of
 * the version is served: steps 3 to 6 of a provider download answer, shared
 * with the package files and the signed releases.
 *
 * <ol>
 *   <li>The registry's download answer for the platform; every URL in it
 *   must be allowed by {@link DownloadHosts}, else 502
 *   {@code download_host_not_allowed}, and its {@code filename} must be
 *   {@code terraform-provider-<type>_<version>_<os>_<arch>.zip}, else 403
 *   {@code tampered}: a signed file of another version is no answer.</li>
 *   <li>The {@code SHA256SUMS} and its signature: from storage when stored,
 *   else from the download host (at most {@value #MAX_SUMS} and
 *   {@value #MAX_SIGNATURE} bytes, else 502). A stored copy is checked again
 *   below, never trusted because it is stored, and the upstream's copy does
 *   not replace it.</li>
 *   <li>Cooldown, while it applies to the repository: the release date is
 *   the newest of the registry's date (from its versions list, cached ten
 *   minutes per provider) and the {@code Last-Modified} of the
 *   {@code SHA256SUMS}, so a registry cannot make a fresh version look old.
 *   A stored copy passed that check when it was stored; it is judged again
 *   by the registry's date and the {@code Last-Modified} remembered for it,
 *   and only when neither is known (after a restart) is the download host
 *   asked for the date again. So the answer for a stored version asks the
 *   registry for its download answer and nothing else. No date: allowed. A
 *   blocked version, with or without the block's details: 403
 *   {@code cooldown_active}. When cooldown cannot check the version (its
 *   evaluation failed or gave no verdict, or the registry could not give its
 *   dates now and the {@code SHA256SUMS} has no date either) a version whose
 *   {@code SHA256SUMS} is stored was admitted earlier and goes on, and one
 *   whose is not is 403 {@code cooldown_unavailable}.</li>
 *   <li>{@link ProviderTrust} against the scope
 *   {@code terraform:<registry host>/<namespace>}: a refusal is a 403 with
 *   its reason; a keyring that cannot be read is 503
 *   {@code keyring_unavailable}. A Troubleshoot replay checks through
 *   {@link ProviderTrust#replay()}: it pins no key, stores no pending one
 *   and marks no scope, and its refusal says what a client's request would
 *   have done.</li>
 *   <li>The file must list the registry's {@code filename} with the
 *   registry's {@code shasum}, else 403 {@code tampered}; a file that is not
 *   a {@code SHA256SUMS} is 403 {@code malformed}.</li>
 *   <li>Stored under {@code providers/<ns>/<type>/<version>/}, the
 *   signature first, unless the request is a Troubleshoot replay.</li>
 * </ol>
 *
 * <p>Storage keys are built from the validated path segments only, the
 * namespace and type in lower case, never from what the registry
 * answers.</p>
 *
 * @since 2.2.21
 */
@SuppressWarnings("PMD.TooManyMethods")
public final class ProviderShasums {

    /**
     * Largest {@code SHA256SUMS} read.
     */
    public static final int MAX_SUMS = 1024 * 1024;

    /**
     * Largest signature read.
     */
    public static final int MAX_SIGNATURE = 64 * 1024;

    /**
     * Repository type.
     */
    private static final String TYPE = "terraform-proxy";

    /**
     * Logger name.
     */
    private static final String LOGGER = "com.auto1.pantera.terraform";

    /**
     * Reason: cooldown blocks the version.
     */
    private static final String COOLDOWN = "cooldown_active";

    /**
     * A line of a {@code SHA256SUMS}: a hex sum, blanks, a file name (in
     * binary mode after a {@code *}).
     */
    private static final Pattern LINE = Pattern.compile("([0-9A-Fa-f]{64})[ \\t]+\\*?(\\S.*)");

    /**
     * Registry.
     */
    private final RegistryClient registry;

    /**
     * Hosts files may be fetched from.
     */
    private final DownloadHosts hosts;

    /**
     * Storage of the repository.
     */
    private final Storage storage;

    /**
     * Signature check.
     */
    private final ProviderTrust trust;

    /**
     * Cooldown.
     */
    private final CooldownService cooldown;

    /**
     * Cooldown window in force; zero or negative when cooldown is off.
     */
    private final Supplier<Duration> window;

    /**
     * Repository name.
     */
    private final String rname;

    /**
     * Host of the registry, lower case, for the key scope.
     */
    private final String host;

    /**
     * Clock.
     */
    private final Clock clock;

    /**
     * Where the keyring is read: it may block.
     */
    private final Executor executor;

    /**
     * Cooldown answers.
     */
    private final TerraformCooldownResponseFactory responses;

    /**
     * {@code Last-Modified} of stored {@code SHA256SUMS}, by storage key: the
     * upstream's date of the copy that was stored, which storage does not
     * keep. A stored copy never changes, so neither does its date.
     */
    private final Cache<String, Instant> modified;

    /**
     * Lookups of the registry's date of a stored version, by version: one at
     * a time, and one that failed is not repeated for a minute.
     */
    private final Cache<String, Looked> looked;

    /**
     * Ctor with the system clock, reading the keyring on the storage read
     * pool.
     *
     * @param registry Registry
     * @param hosts Hosts files may be fetched from
     * @param storage Storage of the repository
     * @param trust Signature check
     * @param cooldown Cooldown
     * @param window Cooldown window in force, zero or negative when off
     * @param rname Repository name
     * @param host Host of the registry
     * @checkstyle ParameterNumberCheck (10 lines)
     */
    public ProviderShasums(
        final RegistryClient registry, final DownloadHosts hosts, final Storage storage,
        final ProviderTrust trust, final CooldownService cooldown,
        final Supplier<Duration> window, final String rname, final String host
    ) {
        this(
            registry, hosts, storage, trust, cooldown, window, rname, host,
            Clock.systemUTC(), StorageExecutors.READ
        );
    }

    /**
     * Ctor.
     *
     * @param registry Registry
     * @param hosts Hosts files may be fetched from
     * @param storage Storage of the repository
     * @param trust Signature check
     * @param cooldown Cooldown
     * @param window Cooldown window in force, zero or negative when off
     * @param rname Repository name
     * @param host Host of the registry
     * @param clock Clock
     * @param executor Where the keyring is read
     * @checkstyle ParameterNumberCheck (10 lines)
     */
    public ProviderShasums(
        final RegistryClient registry, final DownloadHosts hosts, final Storage storage,
        final ProviderTrust trust, final CooldownService cooldown,
        final Supplier<Duration> window, final String rname, final String host,
        final Clock clock, final Executor executor
    ) {
        this.registry = registry;
        this.hosts = hosts;
        this.storage = storage;
        this.trust = trust;
        this.cooldown = cooldown;
        this.window = window;
        this.rname = rname;
        this.host = host.toLowerCase(Locale.ROOT);
        this.clock = clock;
        this.executor = executor;
        this.responses = new TerraformCooldownResponseFactory();
        this.modified = Caffeine.newBuilder().maximumSize(10_000L).build();
        this.looked = Caffeine.newBuilder().maximumSize(10_000L).build();
    }

    /**
     * Make sure the {@code SHA256SUMS} of a provider version is checked and
     * stored, for one platform's download answer.
     *
     * @param ns Namespace
     * @param type Type
     * @param version Version
     * @param os Operating system
     * @param arch Architecture
     * @param headers Request headers: reason slot, replay marker, login
     * @return Ready, or the refusal to answer; never fails
     * @checkstyle ParameterNumberCheck (10 lines)
     */
    public CompletableFuture<ShasumsOutcome> ensure(
        final String ns, final String type, final String version, final String os,
        final String arch, final Headers headers
    ) {
        final Asked asked = new Asked(
            this.rname, ns.toLowerCase(Locale.ROOT), type.toLowerCase(Locale.ROOT), version, os,
            arch, headers, ProviderShasums.user(headers), this.clock.instant(),
            new CallerContext()
        );
        final CompletableFuture<Optional<DownloadInfo>> info;
        final CompletableFuture<Optional<Instant>> released;
        final boolean applies;
        try {
            info = this.registry.providerDownload(ns, type, version, os, arch);
            applies = this.applies(asked);
            if (applies) {
                released = this.released(ns, type, version);
            } else {
                released = CompletableFuture.completedFuture(Optional.empty());
            }
        } catch (final IllegalArgumentException err) {
            return CompletableFuture.completedFuture(
                this.refusal(asked, RsStatus.NOT_FOUND, "not_found", "Not found")
            );
        }
        return info.thenCompose(
            found -> {
                final CompletableFuture<ShasumsOutcome> res;
                if (found.isPresent()) {
                    res = this.checked(asked, found.get(), applies, released);
                } else {
                    res = CompletableFuture.completedFuture(
                        this.refusal(
                            asked, RsStatus.BAD_GATEWAY, "upstream_malformed",
                            "The registry's download answer is unusable"
                        )
                    );
                }
                return res;
            }
        ).exceptionally(err -> this.failed(asked, err));
    }

    /**
     * Cooldown of a version whose package is stored: the answer refusing it
     * when it is inside the window, judged by the date alone (the newest of
     * the registry's cached date and the {@code Last-Modified} remembered
     * for the stored {@code SHA256SUMS}). Where cooldown does not apply
     * nothing is asked of anybody. A date that cannot be had, a check that
     * cannot be made or any other failure admits the version, as it was when
     * it was stored: only a block refuses.
     *
     * @param ns Namespace
     * @param type Type
     * @param version Version
     * @param headers Request headers: reason slot, login
     * @return The refusal, empty to serve the stored package; never fails
     */
    public CompletableFuture<Optional<Response>> blockedStored(
        final String ns, final String type, final String version, final Headers headers
    ) {
        CompletableFuture<Optional<Response>> res;
        try {
            final Asked asked = new Asked(
                this.rname, ns.toLowerCase(Locale.ROOT), type.toLowerCase(Locale.ROOT), version,
                "", "", headers, ProviderShasums.user(headers), this.clock.instant(),
                new CallerContext()
            );
            if (this.applies(asked)) {
                res = this.lookedUp(asked).handle(
                    (date, err) -> {
                        final Optional<Instant> remembered = Optional.ofNullable(
                            this.modified.getIfPresent(asked.sumsKey().string())
                        );
                        final Optional<Instant> registered;
                        if (err == null) {
                            registered = date;
                        } else {
                            registered = Optional.empty();
                        }
                        return ProviderShasums.newest(registered, remembered);
                    }
                ).thenCompose(
                    date -> {
                        final CompletableFuture<Optional<Response>> next;
                        if (date.isPresent()) {
                            next = this.cooled(asked, date.get(), true).thenApply(
                                out -> out
                                    .filter(
                                        refusal -> refusal instanceof ShasumsOutcome.Refusal found
                                            && ProviderShasums.COOLDOWN.equals(found.reason())
                                    ).map(refusal -> ((ShasumsOutcome.Refusal) refusal).response())
                            );
                        } else {
                            next = CompletableFuture.completedFuture(Optional.empty());
                        }
                        return next;
                    }
                ).exceptionally(err -> Optional.empty());
            } else {
                res = CompletableFuture.completedFuture(Optional.empty());
            }
        } catch (final IllegalArgumentException | IllegalStateException err) {
            res = CompletableFuture.completedFuture(Optional.empty());
        }
        return res;
    }

    /**
     * The registry's date of a stored version, shared between requests while
     * it is asked for, and a failed lookup remembered for a minute.
     *
     * @param asked What was asked
     * @return Date; fails as the registry's lookup does
     */
    private CompletableFuture<Optional<Instant>> lookedUp(final Asked asked) {
        final Instant now = this.clock.instant();
        return this.looked.asMap().compute(
            String.join("/", asked.ns(), asked.type(), asked.version()),
            (key, old) -> {
                final Looked next;
                if (old != null && old.fresh(now)) {
                    next = old;
                } else {
                    next = new Looked(this.released(asked.ns(), asked.type(), asked.version()), now);
                }
                return next;
            }
        ).date();
    }

    /**
     * Check a download answer of the registry.
     *
     * @param asked What was asked
     * @param info Download answer
     * @param applies Whether cooldown applies
     * @param released Release date the registry gives
     * @return Outcome
     */
    private CompletableFuture<ShasumsOutcome> checked(
        final Asked asked, final DownloadInfo info, final boolean applies,
        final CompletableFuture<Optional<Instant>> released
    ) {
        final List<URI> urls = new ArrayList<>(3);
        urls.add(info.downloadUrl());
        urls.add(info.shasumsUrl());
        info.shasumsSignatureUrl().ifPresent(urls::add);
        final Optional<URI> foreign = urls.stream().filter(url -> !this.hosts.allowed(url))
            .findFirst();
        final CompletableFuture<ShasumsOutcome> res;
        if (foreign.isPresent()) {
            res = CompletableFuture.completedFuture(
                this.notAllowed(asked, String.valueOf(foreign.get().getHost()))
            );
        } else if (!asked.packageName().equalsIgnoreCase(info.filename())) {
            // A genuine, signed SHA256SUMS of another version or platform
            // would pass every other check: the name says what is served.
            res = CompletableFuture.completedFuture(
                this.suspicious(
                    asked, ProviderTrust.TAMPERED,
                    "The registry names " + info.filename() + " as the package of "
                        + asked.packageName()
                )
            );
        } else {
            res = this.material(asked, info).thenCompose(
                mat -> this.dated(asked, info, mat, applies, released)
            );
        }
        return res;
    }

    /**
     * The {@code SHA256SUMS} and signature: stored, else fetched.
     *
     * @param asked What was asked
     * @param info Download answer
     * @return Files
     */
    private CompletableFuture<Material> material(final Asked asked, final DownloadInfo info) {
        final CompletableFuture<Optional<byte[]>> sums =
            this.load(asked.sumsKey(), ProviderShasums.MAX_SUMS);
        final CompletableFuture<Optional<byte[]>> sig =
            this.load(asked.signatureKey(), ProviderShasums.MAX_SIGNATURE);
        return sums.thenCombine(sig, (stored, signature) -> stored.map(
            bytes -> new Material(bytes, signature, true, Optional.<Instant>empty())
        )).thenCompose(
            stored -> {
                final CompletableFuture<Material> res;
                if (stored.isPresent()) {
                    res = CompletableFuture.completedFuture(stored.get());
                } else {
                    res = this.fetched(info);
                }
                return res;
            }
        );
    }

    /**
     * The {@code SHA256SUMS} and signature from the download host.
     *
     * @param info Download answer
     * @return Files, not stored
     */
    private CompletableFuture<Material> fetched(final DownloadInfo info) {
        final CompletableFuture<Fetched> sums =
            this.fetch(info.shasumsUrl(), ProviderShasums.MAX_SUMS);
        final CompletableFuture<Optional<byte[]>> sig = info.shasumsSignatureUrl()
            .map(
                url -> this.fetch(url, ProviderShasums.MAX_SIGNATURE)
                    .thenApply(got -> Optional.of(got.bytes()))
            ).orElseGet(() -> CompletableFuture.completedFuture(Optional.empty()));
        return sums.thenCombine(
            sig, (got, signature) -> new Material(got.bytes(), signature, false, got.modified())
        );
    }

    /**
     * Cooldown, then the signature check.
     *
     * @param asked What was asked
     * @param info Download answer
     * @param mat Files
     * @param applies Whether cooldown applies
     * @param released Release date the registry gives
     * @return Outcome
     * @checkstyle ParameterNumberCheck (10 lines)
     */
    private CompletableFuture<ShasumsOutcome> dated(
        final Asked asked, final DownloadInfo info, final Material mat, final boolean applies,
        final CompletableFuture<Optional<Instant>> released
    ) {
        final CompletableFuture<ShasumsOutcome> res;
        if (applies) {
            // The registry's dates that could not be read now are unknown,
            // not absent: the version may still be dated by its SHA256SUMS.
            final java.util.concurrent.atomic.AtomicBoolean unread =
                new java.util.concurrent.atomic.AtomicBoolean();
            res = released.exceptionally(
                err -> {
                    if (new FailureCause(err).root() instanceof RegistryClient.DatesUnavailable) {
                        unread.set(true);
                        return Optional.empty();
                    }
                    throw new java.util.concurrent.CompletionException(err);
                }
            ).thenCompose(
                registered -> this.modified(asked, info, mat, registered).thenApply(
                    modified -> ProviderShasums.newest(registered, modified)
                )
            ).thenCompose(
                date -> {
                    final CompletableFuture<ShasumsOutcome> next;
                    if (date.isEmpty() && unread.get()) {
                        next = this.unchecked(asked, info, mat);
                    } else if (date.isEmpty()) {
                        // Nobody gives the version a date: allowed.
                        next = this.trusted(asked, info, mat, date);
                    } else {
                        next = this.cooled(asked, date.get(), mat.stored()).thenCompose(
                            blocked -> blocked.<CompletableFuture<ShasumsOutcome>>map(
                                CompletableFuture::completedFuture
                            ).orElseGet(() -> this.trusted(asked, info, mat, date))
                        );
                    }
                    return next;
                }
            );
        } else {
            res = this.trusted(asked, info, mat, Optional.empty());
        }
        return res;
    }

    /**
     * {@code Last-Modified} of the {@code SHA256SUMS} for the release date.
     * A fetched copy brings its own. A stored copy has the one remembered
     * when it was stored or last asked for; when none is remembered (after a
     * restart) and the registry gives no date, the download host is asked
     * again for it (its bytes are not used) and it is remembered; otherwise
     * the registry's date judges the stored copy.
     *
     * @param asked What was asked
     * @param info Download answer
     * @param mat Files
     * @param registered Release date the registry gives
     * @return Last-Modified, when known
     */
    private CompletableFuture<Optional<Instant>> modified(
        final Asked asked, final DownloadInfo info, final Material mat,
        final Optional<Instant> registered
    ) {
        final CompletableFuture<Optional<Instant>> res;
        final Optional<Instant> known = Optional.ofNullable(
            this.modified.getIfPresent(asked.sumsKey().string())
        );
        if (!mat.stored() || known.isPresent()) {
            res = CompletableFuture.completedFuture(mat.stored() ? known : mat.modified());
        } else if (registered.isEmpty()) {
            res = this.fetch(info.shasumsUrl(), ProviderShasums.MAX_SUMS).thenApply(
                got -> {
                    got.modified().ifPresent(
                        when -> this.modified.put(asked.sumsKey().string(), when)
                    );
                    return got.modified();
                }
            );
        } else {
            res = CompletableFuture.completedFuture(Optional.empty());
        }
        return res;
    }

    /**
     * Evaluate cooldown for a release date.
     *
     * @param asked What was asked
     * @param date Release date
     * @param stored Whether the version's {@code SHA256SUMS} is stored
     * @return The refusal when blocked, or when cooldown cannot tell (failed or
     *  unchecked) and the version is not stored; empty when allowed
     */
    private CompletableFuture<Optional<ShasumsOutcome>> cooled(
        final Asked asked, final Instant date, final boolean stored
    ) {
        CompletableFuture<CooldownResult> res;
        try {
            res = this.cooldown.evaluate(asked.request(), ProviderShasums.inspector(date));
        } catch (final IllegalArgumentException | IllegalStateException err) {
            res = CompletableFuture.failedFuture(err);
        }
        return res.exceptionally(
            err -> {
                EcsLogger.warn(ProviderShasums.LOGGER)
                    .message("Cooldown evaluation failed, the version is not checked")
                    .eventCategory("database")
                    .eventAction("cooldown_evaluate")
                    .eventOutcome("failure")
                    .field("repository.name", this.rname)
                    .field("package.name", asked.artifact())
                    .field("package.version", asked.version())
                    .requestContext(asked.headers())
                    .error(err)
                    .field("log.source", "application")
                    .log();
                return CooldownResult.unchecked();
            }
        ).thenApply(
            result -> {
                final Optional<ShasumsOutcome> out;
                if (result.blocked()) {
                    out = Optional.of(this.blocked(asked, result.block()));
                } else if (CooldownVerdicts.refusesDownload(result, stored)) {
                    out = Optional.of(this.unavailable(asked));
                } else {
                    out = Optional.empty();
                }
                return out;
            }
        );
    }

    /**
     * A version cooldown cannot check: one whose {@code SHA256SUMS} is stored
     * was admitted earlier and goes on; one whose is not is refused.
     *
     * @param asked What was asked
     * @param info Download answer
     * @param mat Files
     * @return Outcome
     */
    private CompletableFuture<ShasumsOutcome> unchecked(
        final Asked asked, final DownloadInfo info, final Material mat
    ) {
        final CompletableFuture<ShasumsOutcome> res;
        if (mat.stored()) {
            res = this.trusted(asked, info, mat, Optional.empty());
        } else {
            res = CompletableFuture.completedFuture(this.unavailable(asked));
        }
        return res;
    }

    /**
     * Refusal of a version cooldown cannot check and that is not stored.
     *
     * @param asked What was asked
     * @return Refusal
     */
    private ShasumsOutcome unavailable(final Asked asked) {
        return new ShasumsOutcome.Refusal(
            ModuleCooldown.unavailable(asked.request(), asked.headers()),
            CooldownVerdicts.REASON
        );
    }

    /**
     * Check the signature on a worker, then the file.
     *
     * @param asked What was asked
     * @param info Download answer
     * @param mat Files
     * @param date Release date cooldown judged
     * @return Outcome
     */
    private CompletableFuture<ShasumsOutcome> trusted(
        final Asked asked, final DownloadInfo info, final Material mat,
        final Optional<Instant> date
    ) {
        final String scope = asked.scope(this.host);
        // A replay leaves the keyring as it found it: no pin, no pending key,
        // no mark, no audit event.
        final ProviderTrust check;
        if (RequestTrace.instance().traced(asked.headers())) {
            check = this.trust.replay();
        } else {
            check = this.trust;
        }
        return this.work(
            asked,
            () -> {
                final ProviderTrust.Verdict verdict = check.verify(
                    scope, mat.sums(), mat.signature(), info.signingKeys(),
                    asked.requestedFor()
                );
                final List<ScopedKeyring.ScopedKey> signers;
                if (verdict instanceof ProviderTrust.Verified) {
                    signers = check.signers(scope);
                } else {
                    signers = List.of();
                }
                return new Judged(verdict, signers);
            }
        ).thenCompose(
            judged -> {
                final CompletableFuture<ShasumsOutcome> res;
                if (judged.isEmpty()) {
                    res = CompletableFuture.completedFuture(
                        new ShasumsOutcome.Refusal(
                            ResponseBuilder.unavailable()
                                .jsonBody(ProviderShasums.errors("The PGP keyring cannot be read"))
                                .build(),
                            "keyring_unavailable"
                        )
                    );
                } else {
                    res = this.accepted(asked, info, mat, date, judged.get(), scope);
                }
                return res;
            }
        );
    }

    /**
     * Check the file against the download answer and store it.
     *
     * @param asked What was asked
     * @param info Download answer
     * @param mat Files
     * @param date Release date cooldown judged
     * @param judged Verdict of the signature
     * @param scope Key scope
     * @return Outcome
     * @checkstyle ParameterNumberCheck (10 lines)
     */
    private CompletableFuture<ShasumsOutcome> accepted(
        final Asked asked, final DownloadInfo info, final Material mat,
        final Optional<Instant> date, final Judged judged, final String scope
    ) {
        final CompletableFuture<ShasumsOutcome> res;
        final Optional<Map<String, String>> sums = ProviderShasums.parse(mat.sums());
        if (judged.verdict() instanceof ProviderTrust.Refused refused) {
            res = CompletableFuture.completedFuture(
                this.refusal(
                    asked, RsStatus.FORBIDDEN, refused.reason(),
                    ProviderShasums.refusedText(asked, refused)
                )
            );
        } else if (sums.isEmpty()) {
            res = CompletableFuture.completedFuture(
                this.suspicious(
                    asked, ProviderTrust.MALFORMED,
                    "The SHA256SUMS of the version is not a list of sums"
                )
            );
        } else if (!info.shasum().equals(sums.get().get(info.filename()))) {
            res = CompletableFuture.completedFuture(
                this.suspicious(
                    asked, ProviderTrust.TAMPERED,
                    "The registry's sum of " + info.filename()
                        + " is not the one the SHA256SUMS of the version lists"
                )
            );
        } else {
            final ShasumsOutcome ready = new ShasumsOutcome.Ready(
                info, judged.verdict(), scope, asked.archiveKey(), asked.sumsKey(),
                mat.signature().map(sig -> asked.signatureKey()), sums.get(), date,
                judged.signers(), mat.sums(), mat.signature()
            );
            if (mat.stored() || RequestTrace.instance().traced(asked.headers())) {
                res = CompletableFuture.completedFuture(ready);
            } else {
                res = this.store(asked, mat).thenApply(
                    none -> {
                        mat.modified().ifPresent(
                            when -> this.modified.put(asked.sumsKey().string(), when)
                        );
                        return ready;
                    }
                );
            }
        }
        return res;
    }

    /**
     * Store the files: the signature first, so a stored {@code SHA256SUMS}
     * always has its signature beside it. A failed write is logged; the
     * answer stands, and a later request fetches the files again.
     *
     * @param asked What was asked
     * @param mat Files
     * @return Completion
     */
    private CompletableFuture<Void> store(final Asked asked, final Material mat) {
        final CompletableFuture<Void> sig = mat.signature()
            .map(bytes -> this.storage.save(asked.signatureKey(), new Content.From(bytes)))
            .orElseGet(() -> CompletableFuture.completedFuture(null));
        return sig.thenCompose(
            none -> this.storage.save(asked.sumsKey(), new Content.From(mat.sums()))
        ).exceptionally(
            err -> {
                EcsLogger.warn(ProviderShasums.LOGGER)
                    .message("The checked SHA256SUMS of a provider version could not be stored")
                    .eventCategory("file")
                    .eventAction("cache_write")
                    .eventOutcome("failure")
                    .field("repository.name", this.rname)
                    .field("url.path", asked.sumsKey().string())
                    .requestContext(asked.headers())
                    .error(err)
                    .field("log.source", "application")
                    .log();
                return null;
            }
        );
    }

    /**
     * Run keyring work on the executor, under the caller's logging context.
     *
     * @param asked What was asked
     * @param task Work
     * @param <T> Result type
     * @return Result; empty when the keyring cannot be read
     */
    private <T> CompletableFuture<Optional<T>> work(final Asked asked, final Supplier<T> task) {
        return asked.caller().resume(
            CompletableFuture.supplyAsync(
                () -> {
                    final AtomicReference<Optional<T>> out = new AtomicReference<>(Optional.empty());
                    asked.caller().run(
                        () -> {
                            try {
                                out.set(Optional.of(task.get()));
                            } catch (final IllegalStateException err) {
                                new ServerErrorLog(
                                    ProviderShasums.LOGGER, "pgp_keyring", asked.headers()
                                ).repository(this.rname)
                                    .path(asked.path())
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
     * Read a stored file.
     *
     * @param key Key
     * @param limit Most bytes
     * @return Bytes; empty when not stored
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
     * Fetch a file of the download host.
     *
     * @param url URL
     * @param limit Most bytes
     * @return Bytes and Last-Modified; a non-2xx answer fails with
     *  {@link UpstreamStatusException}
     */
    private CompletableFuture<Fetched> fetch(final URI url, final int limit) {
        return this.hosts.get(url).thenCompose(
            res -> {
                final CompletableFuture<Fetched> next;
                if (res.status().success()) {
                    final Optional<Instant> modified = ProviderShasums.lastModified(res.headers());
                    next = DownloadHosts.read(res.body(), limit)
                        .thenApply(bytes -> new Fetched(bytes, modified));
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
     * Release date the registry gives a version.
     *
     * @param ns Namespace
     * @param type Type
     * @param version Version
     * @return Date, when the registry knows it
     */
    private CompletableFuture<Optional<Instant>> released(
        final String ns, final String type, final String version
    ) {
        return this.registry.providerRelease(ns, type, version);
    }

    /**
     * Whether cooldown applies to the request: on for the repository and the
     * provider not exempt.
     *
     * @param asked What was asked
     * @return True when it can block
     */
    private boolean applies(final Asked asked) {
        final Duration span = this.window.get();
        return span != null && !span.isZero() && !span.isNegative()
            && this.cooldown.applies(asked.request());
    }

    /**
     * The cooldown answer for a blocked version: the cooldown 403 with its
     * end, or, when cooldown gave no details, a 403 that says so.
     *
     * @param asked What was asked
     * @param block Block, when cooldown gave its details
     * @return Refusal
     */
    private ShasumsOutcome blocked(final Asked asked, final Optional<CooldownBlock> block) {
        RequestReasons.instance().note(asked.headers(), ProviderShasums.COOLDOWN);
        EcsLogger.info(ProviderShasums.LOGGER)
            .message(
                "Provider version blocked by cooldown: "
                    + block.map(found -> found.reason().toString()).orElse("no details")
            )
            .eventCategory("web")
            .eventAction("proxy_request")
            .eventOutcome("failure")
            .field("event.reason", ProviderShasums.COOLDOWN)
            .field("repository.name", this.rname)
            .field("package.name", asked.artifact())
            .field("package.version", asked.version())
            .requestContext(asked.headers())
            .field("log.source", "application")
            .log();
        final Response answer = block.map(this.responses::forbidden).orElseGet(
            () -> ResponseBuilder.forbidden()
                .header(CooldownResponseFactory.HEADER, "blocked")
                .jsonBody(
                    ProviderShasums.errors(
                        String.format(
                            "%s %s is blocked by cooldown", asked.artifact(), asked.version()
                        )
                    )
                ).build()
        );
        return new ShasumsOutcome.Refusal(answer, ProviderShasums.COOLDOWN);
    }

    /**
     * Refusal of a URL that is not allowed.
     *
     * @param asked What was asked
     * @param refused Host refused
     * @return Refusal
     */
    private ShasumsOutcome notAllowed(final Asked asked, final String refused) {
        EcsLogger.warn(ProviderShasums.LOGGER)
            .message(
                "The registry names a download host that is not in download_hosts: " + refused
            )
            .eventCategory("network")
            .eventAction("proxy_request")
            .eventOutcome("failure")
            .field("event.reason", "download_host_not_allowed")
            .field("destination.address", refused)
            .field("repository.name", this.rname)
            .field("package.name", asked.artifact())
            .field("package.version", asked.version())
            .requestContext(asked.headers())
            .field("log.source", "application")
            .log();
        return this.refusal(
            asked, RsStatus.BAD_GATEWAY, "download_host_not_allowed",
            "The registry names a download host this repository does not allow: " + refused
        );
    }

    /**
     * A refusal worth a warning: what the registry or the download host
     * served does not hold together.
     *
     * @param asked What was asked
     * @param reason Reason
     * @param text What is wrong
     * @return Refusal
     */
    private ShasumsOutcome suspicious(final Asked asked, final String reason, final String text) {
        EcsLogger.warn(ProviderShasums.LOGGER)
            .message(text)
            .eventCategory("web")
            .eventAction("proxy_request")
            .eventOutcome("failure")
            .field("event.reason", reason)
            .field("repository.name", this.rname)
            .field("package.name", asked.artifact())
            .field("package.version", asked.version())
            .requestContext(asked.headers())
            .field("log.source", "application")
            .log();
        return this.refusal(asked, RsStatus.FORBIDDEN, reason, text);
    }

    /**
     * The answer to a failure on the way.
     *
     * @param asked What was asked
     * @param err Failure
     * @return Refusal
     */
    private ShasumsOutcome failed(final Asked asked, final Throwable err) {
        final Throwable root = new FailureCause(err).root();
        final ShasumsOutcome res;
        if (root instanceof DownloadHosts.NotAllowed refused) {
            res = this.notAllowed(asked, refused.host());
        } else {
            final String reason;
            if (root instanceof UpstreamStatusException status) {
                reason = RequestReasons.upstream(status.status());
            } else {
                reason = new FailureCause(err).reason();
            }
            res = new ShasumsOutcome.Refusal(
                new UpstreamMiss(ProviderShasums.LOGGER, this.rname, asked.path(), asked.headers())
                    .failed(err, "Provider download answer"),
                reason
            );
        }
        return res;
    }

    /**
     * A refusal with the registry error document Terraform prints.
     *
     * @param asked What was asked
     * @param status Status
     * @param reason Reason token, noted for the access record
     * @param text Message for the client
     * @return Refusal
     */
    private ShasumsOutcome refusal(
        final Asked asked, final RsStatus status, final String reason, final String text
    ) {
        RequestReasons.instance().note(asked.headers(), reason);
        return new ShasumsOutcome.Refusal(
            ResponseBuilder.from(status).jsonBody(ProviderShasums.errors(text)).build(), reason
        );
    }

    /**
     * Message of a refused signature. A replay's refusal says what a
     * client's request would have done and that the replay changed nothing,
     * never that a key waits.
     *
     * @param asked What was asked
     * @param refused Refusal
     * @return Message
     */
    private static String refusedText(final Asked asked, final ProviderTrust.Refused refused) {
        final String reason = refused.reason();
        final String what = asked.artifact() + " " + asked.version();
        final String res;
        final String note = refused.note();
        if (ProviderTrust.UNSIGNED.equals(reason) && note.isEmpty()) {
            res = what + " is not signed, and its namespace does not allow unsigned providers;"
                + " an administrator decides in the PGP keyring";
        } else if (ProviderTrust.UNSIGNED.equals(reason)) {
            res = what + " is not signed, and its namespace does not allow unsigned providers: "
                + note;
        } else if (ProviderTrust.UNTRUSTED.equals(reason) && note.isEmpty()) {
            res = what + " is not signed by a key this registry trusts for its namespace;"
                + " a new key waits for an administrator in the PGP keyring";
        } else if (ProviderTrust.UNTRUSTED.equals(reason)) {
            res = what + " is not signed by a key this registry trusts for its namespace: "
                + note;
        } else if (ProviderTrust.TAMPERED.equals(reason)) {
            res = "The signature of " + what + " does not match its SHA256SUMS";
        } else {
            res = "The signature of " + what + " cannot be read";
        }
        return res;
    }

    /**
     * Registry error document.
     *
     * @param text Message
     * @return {@code {"errors":["..."]}}
     */
    private static javax.json.JsonObject errors(final String text) {
        return Json.createObjectBuilder()
            .add("errors", Json.createArrayBuilder().add(text))
            .build();
    }

    /**
     * Sums by file name.
     *
     * @param bytes A {@code SHA256SUMS}
     * @return Lower-case hex sums by file name; empty when a line is not a
     *  sum, a name is listed with two sums, or nothing is listed
     */
    static Optional<Map<String, String>> parse(final byte[] bytes) {
        final Map<String, String> sums = new LinkedHashMap<>();
        boolean valid = true;
        for (final String raw : new String(bytes, StandardCharsets.UTF_8).split("\n")) {
            final String line = raw.strip();
            if (!line.isEmpty()) {
                final Matcher matcher = ProviderShasums.LINE.matcher(line);
                if (matcher.matches()) {
                    final String hex = matcher.group(1).toLowerCase(Locale.ROOT);
                    final String held = sums.putIfAbsent(matcher.group(2), hex);
                    valid = held == null || held.equals(hex);
                } else {
                    valid = false;
                }
            }
            if (!valid) {
                break;
            }
        }
        final Optional<Map<String, String>> res;
        if (valid && !sums.isEmpty()) {
            res = Optional.of(Map.copyOf(sums));
        } else {
            res = Optional.empty();
        }
        return res;
    }

    /**
     * Newest of two dates.
     *
     * @param first A date
     * @param second Another
     * @return The later one of those present
     */
    private static Optional<Instant> newest(
        final Optional<Instant> first, final Optional<Instant> second
    ) {
        final Optional<Instant> res;
        if (first.isPresent() && second.isPresent()) {
            res = Optional.of(first.get().isAfter(second.get()) ? first.get() : second.get());
        } else if (first.isPresent()) {
            res = first;
        } else {
            res = second;
        }
        return res;
    }

    /**
     * {@code Last-Modified} of an answer.
     *
     * @param headers Answer headers
     * @return Date, empty when absent or malformed
     */
    static Optional<Instant> lastModified(final Headers headers) {
        Optional<Instant> res = Optional.empty();
        final List<String> values = headers.values("Last-Modified");
        if (!values.isEmpty()) {
            try {
                res = Optional.of(
                    Instant.from(DateTimeFormatter.RFC_1123_DATE_TIME.parse(values.get(0).trim()))
                );
            } catch (final DateTimeException err) {
                res = Optional.empty();
            }
        }
        return res;
    }

    /**
     * Inspector that knows one release date.
     *
     * @param date Release date
     * @return Inspector
     */
    private static CooldownInspector inspector(final Instant date) {
        return new CooldownInspector() {
            @Override
            public CompletableFuture<Optional<Instant>> releaseDate(
                final String artifact, final String version
            ) {
                return CompletableFuture.completedFuture(Optional.of(date));
            }

            @Override
            public CompletableFuture<List<CooldownDependency>> dependencies(
                final String artifact, final String version
            ) {
                return CompletableFuture.completedFuture(List.of());
            }
        };
    }

    /**
     * Login of the request, {@code anonymous} without credentials.
     *
     * @param headers Request headers
     * @return User name
     */
    private static String user(final Headers headers) {
        final String login = new Login(headers).getValue();
        return ArtifactEvent.DEF_OWNER.equals(login) ? "anonymous" : login;
    }

    /**
     * What was asked.
     *
     * @param repo Repository name
     * @param ns Namespace, lower case
     * @param type Type, lower case
     * @param version Version
     * @param os Operating system
     * @param arch Architecture
     * @param headers Request headers
     * @param user Requesting user
     * @param now When it was asked
     * @param caller Logging context of the request
     * @checkstyle ParameterNumberCheck (10 lines)
     */
    private record Asked(
        String repo, String ns, String type, String version, String os, String arch,
        Headers headers, String user, Instant now, CallerContext caller
    ) {

        /**
         * Artifact name, {@code <ns>/<type>}.
         *
         * @return Name
         */
        String artifact() {
            return TerraformArtifact.provider(this.ns, this.type);
        }

        /**
         * Cooldown request.
         *
         * @return Request
         */
        CooldownRequest request() {
            return new CooldownRequest(
                ProviderShasums.TYPE, this.repo, this.artifact(), this.version, this.user,
                this.now
            );
        }

        /**
         * Key scope of the namespace.
         *
         * @param host Registry host
         * @return Scope
         */
        String scope(final String host) {
            return "terraform:" + host + "/" + this.ns;
        }

        /**
         * What asked, for an admin.
         *
         * @return Text
         */
        String requestedFor() {
            return String.format(
                "%s %s %s_%s in repository %s", this.artifact(), this.version, this.os,
                this.arch, this.repo
            );
        }

        /**
         * File name of the package asked for.
         *
         * @return {@code terraform-provider-<type>_<version>_<os>_<arch>.zip}
         */
        String packageName() {
            return TerraformArtifact.providerPackage(this.type, this.version, this.os, this.arch);
        }

        /**
         * Storage key of the package: its path under this repository.
         *
         * @return Key
         */
        Key archiveKey() {
            return new Key.From(this.directory(), this.packageName());
        }

        /**
         * Storage key of the {@code SHA256SUMS}.
         *
         * @return Key
         */
        Key sumsKey() {
            return new Key.From(
                this.directory(), TerraformArtifact.providerShasums(this.type, this.version)
            );
        }

        /**
         * Storage key of the signature.
         *
         * @return Key
         */
        Key signatureKey() {
            return new Key.From(
                this.directory(), TerraformArtifact.providerSignature(this.type, this.version)
            );
        }

        /**
         * Directory of the version under this repository.
         *
         * @return {@code providers/<ns>/<type>/<version>}
         */
        String directory() {
            return TerraformArtifact.providerDirectory(this.ns, this.type, this.version);
        }

        /**
         * Path of the request, for logs.
         *
         * @return Path
         */
        String path() {
            return String.format(
                "/v1/providers/%s/%s/%s/download/%s/%s",
                this.ns, this.type, this.version, this.os, this.arch
            );
        }
    }

    /**
     * The {@code SHA256SUMS} and its signature.
     *
     * @param sums The file
     * @param signature Its signature
     * @param stored Whether both came from storage
     * @param modified Last-Modified of a fetched file
     */
    private record Material(
        byte[] sums, Optional<byte[]> signature, boolean stored, Optional<Instant> modified
    ) {
    }

    /**
     * A fetched file.
     *
     * @param bytes Bytes
     * @param modified Its Last-Modified
     */
    private record Fetched(byte[] bytes, Optional<Instant> modified) {
    }

    /**
     * A lookup of the registry's date of a version, and when it started.
     *
     * @param date The lookup
     * @param since When it started
     */
    private record Looked(CompletableFuture<Optional<Instant>> date, Instant since) {

        /**
         * Whether it is shared: one under way is, a failed one for a minute.
         * A date found is the registry client's to keep.
         *
         * @param now Now
         * @return True to reuse it
         */
        boolean fresh(final Instant now) {
            return !this.date.isDone()
                || this.date.isCompletedExceptionally()
                && this.since.plusSeconds(60L).isAfter(now);
        }
    }

    /**
     * Verdict of the signature and the keys to hand out.
     *
     * @param verdict Verdict
     * @param signers Trusted keys that may verify
     */
    private record Judged(ProviderTrust.Verdict verdict, List<ScopedKeyring.ScopedKey> signers) {
    }
}
