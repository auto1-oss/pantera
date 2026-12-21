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
import com.auto1.pantera.http.cache.UpstreamMiss;
import com.auto1.pantera.http.headers.Login;
import com.auto1.pantera.http.log.EcsLogger;
import com.auto1.pantera.http.log.RequestReasons;
import com.auto1.pantera.scheduling.ArtifactEvent;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import javax.json.Json;
import javax.json.JsonObject;

/**
 * Cooldown of a module version, judged before its location is asked for
 * and before its archive is fetched: the download answer and every archive
 * that is not stored yet.
 *
 * <p>While cooldown applies to the repository and the module, the release
 * date is the one the registry's versions list gives the version, as for
 * the filtered list. A version the list does not have is 404
 * {@code not_found}; a version the registry gives no date is allowed; a
 * blocked one, with or without the block's details, is 403
 * {@code cooldown_active}. When cooldown cannot check the version (its
 * evaluation failed or gave no verdict, or the registry could not give the
 * dates now) a version that is stored was admitted earlier and is allowed,
 * and one that is not is 403 {@code cooldown_unavailable}
 * ({@link #unavailable}); a list that cannot be read is answered as the
 * registry's failure.</p>
 *
 * @since 2.2.21
 */
final class ModuleCooldown {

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
     * How long the dates a stored archive is judged by are kept, as the
     * registry client keeps its v2 dates.
     */
    private static final Duration DATES_TTL = Duration.ofMinutes(10);

    /**
     * How long a failed lookup of those dates is kept.
     */
    private static final Duration DATES_FAIL_TTL = Duration.ofSeconds(60);

    /**
     * Registry.
     */
    private final RegistryClient registry;

    /**
     * Versions of a module as the registry listed them, by
     * {@code ns/name/provider}, for the judgment of stored archives only.
     */
    private final Cache<String, Dated> dates;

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
     * Clock.
     */
    private final Clock clock;

    /**
     * Cooldown answers.
     */
    private final TerraformCooldownResponseFactory responses;

    /**
     * Ctor.
     *
     * @param registry Registry
     * @param cooldown Cooldown
     * @param window Cooldown window in force, zero or negative when off
     * @param rname Repository name
     * @param clock Clock
     * @checkstyle ParameterNumberCheck (10 lines)
     */
    ModuleCooldown(
        final RegistryClient registry, final CooldownService cooldown,
        final Supplier<Duration> window, final String rname, final Clock clock
    ) {
        this.registry = registry;
        this.cooldown = cooldown;
        this.window = window;
        this.rname = rname;
        this.clock = clock;
        this.responses = new TerraformCooldownResponseFactory();
        this.dates = Caffeine.newBuilder().maximumSize(10_000L).build();
    }

    /**
     * Judge a module version.
     *
     * @param module Module version
     * @param path Path of the request, for logs
     * @param headers Request headers: reason slot, login
     * @return The verdict; never fails
     */
    CompletableFuture<Verdict> check(
        final ModuleCoordinates module, final String path, final Headers headers
    ) {
        return this.check(
            module, path, headers, () -> CompletableFuture.completedFuture(false)
        );
    }

    /**
     * Judge a module version that may be stored.
     *
     * @param module Module version
     * @param path Path of the request, for logs
     * @param headers Request headers: reason slot, login
     * @param stored Whether the version's archive is stored, asked only when
     *  cooldown cannot check the version
     * @return The verdict; never fails
     */
    CompletableFuture<Verdict> check(
        final ModuleCoordinates module, final String path, final Headers headers,
        final Supplier<CompletableFuture<Boolean>> stored
    ) {
        final CooldownRequest request = new CooldownRequest(
            ModuleCooldown.TYPE, this.rname, module.artifact(), module.version(),
            ModuleCooldown.user(headers), this.clock.instant()
        );
        final Duration span = this.window.get();
        final CompletableFuture<Verdict> res;
        if (span == null || span.isZero() || span.isNegative()
            || !this.cooldown.applies(request)) {
            res = CompletableFuture.completedFuture(Verdict.allowed(Optional.empty()));
        } else {
            res = this.registry.moduleListing(module.ns(), module.name(), module.provider())
                .handle(
                    (listing, err) -> {
                        final CompletableFuture<Verdict> next;
                        if (err == null) {
                            next = this.dated(request, module, listing, headers, stored);
                        } else {
                            next = CompletableFuture.completedFuture(
                                Verdict.refused(
                                    new UpstreamMiss(
                                        ModuleCooldown.LOGGER, this.rname, path, headers
                                    ).failed(err, "Module versions list"),
                                    "upstream"
                                )
                            );
                        }
                        return next;
                    }
                ).thenCompose(next -> next);
        }
        return res;
    }

    /**
     * Cooldown of a version whose archive is stored: the refusal when the
     * version is inside the window, by the date the registry's versions list
     * gives it. Where cooldown does not apply nothing is asked of anybody. A
     * list that cannot be read, a version it no longer has, a version
     * without a date or a check that cannot be made admits the archive, as it
     * was when it was stored, and says nothing: only a block refuses.
     *
     * @param module Module version
     * @param headers Request headers: reason slot, login
     * @return The refusal, empty to serve the archive; never fails
     */
    CompletableFuture<Optional<Response>> blockedStored(
        final ModuleCoordinates module, final Headers headers
    ) {
        final CooldownRequest request = new CooldownRequest(
            ModuleCooldown.TYPE, this.rname, module.artifact(), module.version(),
            ModuleCooldown.user(headers), this.clock.instant()
        );
        final Duration span = this.window.get();
        CompletableFuture<Optional<Response>> res;
        if (span == null || span.isZero() || span.isNegative()
            || !this.cooldown.applies(request)) {
            res = CompletableFuture.completedFuture(Optional.empty());
        } else {
            try {
                res = this.listed(module)
                    .thenCompose(
                        versions -> {
                            final Optional<Instant> date = versions.stream()
                                .filter(ver -> ver.version().equals(module.version()))
                                .findFirst().flatMap(ModuleVersion::released);
                            final CompletableFuture<Optional<Response>> next;
                            if (date.isPresent()) {
                                next = this.judged(
                                    request, module, date.get(), headers,
                                    () -> CompletableFuture.completedFuture(true)
                                ).thenApply(
                                    verdict -> verdict.cooled() ? verdict.refusal()
                                        : Optional.<Response>empty()
                                );
                            } else {
                                next = CompletableFuture.completedFuture(Optional.empty());
                            }
                            return next;
                        }
                    ).exceptionally(err -> Optional.empty());
            } catch (final IllegalArgumentException err) {
                res = CompletableFuture.completedFuture(Optional.empty());
            }
        }
        return res;
    }

    /**
     * Versions of a module for the judgment of a stored archive: kept for
     * ten minutes, a failed lookup for sixty seconds, so an outage costs one
     * wait and not one per archive. What the versions list and the download
     * answer see is not touched.
     *
     * @param module Module version
     * @return The versions; fails as the registry's listing does
     */
    private CompletableFuture<List<ModuleVersion>> listed(final ModuleCoordinates module) {
        final String key = String.join(
            "/", module.ns().toLowerCase(java.util.Locale.ROOT),
            module.name().toLowerCase(java.util.Locale.ROOT),
            module.provider().toLowerCase(java.util.Locale.ROOT)
        );
        final Instant now = this.clock.instant();
        final Dated kept = this.dates.asMap().compute(
            key,
            (none, old) -> {
                final Dated res;
                if (old != null && old.fresh(now)) {
                    res = old;
                } else {
                    res = new Dated(
                        this.registry.moduleListing(
                            module.ns(), module.name(), module.provider()
                        ),
                        now
                    );
                }
                return res;
            }
        );
        return kept.listing().thenApply(RegistryClient.Listing::versions);
    }

    /**
     * Judge a version by the date the list gives it.
     *
     * @param request Cooldown request
     * @param module Module version
     * @param listing The registry's versions
     * @param headers Request headers
     * @param stored Whether the version is stored
     * @return Verdict
     * @checkstyle ParameterNumberCheck (10 lines)
     */
    private CompletableFuture<Verdict> dated(
        final CooldownRequest request, final ModuleCoordinates module,
        final RegistryClient.Listing<ModuleVersion> listing, final Headers headers,
        final Supplier<CompletableFuture<Boolean>> stored
    ) {
        final Optional<ModuleVersion> found = listing.versions().stream()
            .filter(ver -> ver.version().equals(module.version()))
            .findFirst();
        final CompletableFuture<Verdict> res;
        if (found.isEmpty()) {
            RequestReasons.instance().note(headers, "not_found");
            res = CompletableFuture.completedFuture(
                Verdict.refused(ResponseBuilder.notFound().build(), "not_found")
            );
        } else if (found.get().released().isEmpty() && listing.dated()) {
            // The registry gives the version no date: allowed.
            res = CompletableFuture.completedFuture(Verdict.allowed(Optional.empty()));
        } else if (found.get().released().isEmpty()) {
            res = ModuleCooldown.unchecked(request, headers, stored, Optional.empty());
        } else {
            res = this.judged(request, module, found.get().released().get(), headers, stored);
        }
        return res;
    }

    /**
     * Evaluate cooldown for a release date.
     *
     * @param request Cooldown request
     * @param module Module version
     * @param date Release date
     * @param headers Request headers
     * @param stored Whether the version is stored
     * @return Verdict; a failed or unchecked evaluation is judged by
     *  {@link #unchecked}
     * @checkstyle ParameterNumberCheck (10 lines)
     */
    private CompletableFuture<Verdict> judged(
        final CooldownRequest request, final ModuleCoordinates module, final Instant date,
        final Headers headers, final Supplier<CompletableFuture<Boolean>> stored
    ) {
        CompletableFuture<CooldownResult> res;
        try {
            res = this.cooldown.evaluate(request, ModuleCooldown.inspector(date));
        } catch (final IllegalArgumentException | IllegalStateException err) {
            res = CompletableFuture.failedFuture(err);
        }
        return res.exceptionally(
            err -> {
                EcsLogger.warn(ModuleCooldown.LOGGER)
                    .message("Cooldown evaluation failed, the module version is not checked")
                    .eventCategory("database")
                    .eventAction("cooldown_evaluate")
                    .eventOutcome("failure")
                    .field("repository.name", this.rname)
                    .field("package.name", module.artifact())
                    .field("package.version", module.version())
                    .requestContext(headers)
                    .error(err)
                    .field("log.source", "application")
                    .log();
                return CooldownResult.unchecked();
            }
        ).thenCompose(
            result -> {
                final CompletableFuture<Verdict> out;
                if (result.blocked()) {
                    out = CompletableFuture.completedFuture(
                        this.blocked(module, result.block(), headers)
                    );
                } else if (result.evaluated()) {
                    out = CompletableFuture.completedFuture(Verdict.allowed(Optional.of(date)));
                } else {
                    out = ModuleCooldown.unchecked(request, headers, stored, Optional.of(date));
                }
                return out;
            }
        );
    }

    /**
     * The verdict on a version cooldown could not check: a stored version
     * was admitted earlier and is allowed, one that is not stored is refused.
     *
     * @param request Cooldown request
     * @param headers Request headers
     * @param stored Whether the version is stored
     * @param date Release date, when known
     * @return Verdict
     */
    static CompletableFuture<Verdict> unchecked(
        final CooldownRequest request, final Headers headers,
        final Supplier<CompletableFuture<Boolean>> stored, final Optional<Instant> date
    ) {
        CompletableFuture<Boolean> held;
        try {
            held = stored.get();
        } catch (final RuntimeException err) {
            held = CompletableFuture.failedFuture(err);
        }
        return held.exceptionally(err -> false).thenApply(
            found -> {
                final Verdict res;
                if (found) {
                    res = Verdict.allowed(date);
                } else {
                    res = Verdict.refused(
                        ModuleCooldown.unavailable(request, headers), CooldownVerdicts.REASON
                    );
                }
                return res;
            }
        );
    }

    /**
     * Refusal of a version cooldown cannot check and that is not stored:
     * 403 with {@code X-Pantera-Cooldown: unavailable}, a short
     * {@code Retry-After} and the registry error document; reason
     * {@code cooldown_unavailable}.
     *
     * @param request Cooldown request
     * @param headers Request headers
     * @return Refusal
     */
    static Response unavailable(final CooldownRequest request, final Headers headers) {
        CooldownVerdicts.refused(request, headers);
        return ResponseBuilder.forbidden()
            .header("Retry-After", String.valueOf(CooldownVerdicts.RETRY_AFTER))
            .header(CooldownResponseFactory.HEADER, CooldownVerdicts.UNAVAILABLE)
            .jsonBody(
                ModuleCooldown.errors(
                    String.format(
                        "%s %s cannot be checked against cooldown now and is not cached;"
                            + " retry later",
                        request.artifact(), request.version()
                    )
                )
            ).build();
    }

    /**
     * The answer for a blocked version: the cooldown 403 with its end, or,
     * when cooldown gave no details, a 403 that says so.
     *
     * @param module Module version
     * @param block Block, when cooldown gave its details
     * @param headers Request headers
     * @return Verdict
     */
    private Verdict blocked(
        final ModuleCoordinates module, final Optional<CooldownBlock> block,
        final Headers headers
    ) {
        RequestReasons.instance().note(headers, ModuleCooldown.COOLDOWN);
        EcsLogger.info(ModuleCooldown.LOGGER)
            .message(
                "Module version blocked by cooldown: "
                    + block.map(found -> found.reason().toString()).orElse("no details")
            )
            .eventCategory("web")
            .eventAction("proxy_request")
            .eventOutcome("failure")
            .field("event.reason", ModuleCooldown.COOLDOWN)
            .field("repository.name", this.rname)
            .field("package.name", module.artifact())
            .field("package.version", module.version())
            .requestContext(headers)
            .field("log.source", "application")
            .log();
        final Response answer = block.map(this.responses::forbidden).orElseGet(
            () -> ResponseBuilder.forbidden()
                .header(CooldownResponseFactory.HEADER, "blocked")
                .jsonBody(
                    ModuleCooldown.errors(
                        String.format(
                            "%s %s is blocked by cooldown", module.artifact(), module.version()
                        )
                    )
                ).build()
        );
        return Verdict.refused(answer, ModuleCooldown.COOLDOWN);
    }

    /**
     * Registry error document.
     *
     * @param text Message
     * @return {@code {"errors":["..."]}}
     */
    static JsonObject errors(final String text) {
        return Json.createObjectBuilder()
            .add("errors", Json.createArrayBuilder().add(text))
            .build();
    }

    /**
     * Login of the request, {@code anonymous} without credentials.
     *
     * @param headers Request headers
     * @return User name
     */
    static String user(final Headers headers) {
        final String login = new Login(headers).getValue();
        return ArtifactEvent.DEF_OWNER.equals(login) ? "anonymous" : login;
    }

    /**
     * Inspector that knows one release date.
     *
     * @param date Release date
     * @return Inspector
     */
    static CooldownInspector inspector(final Instant date) {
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
     * Versions of a module as listed, and when they were asked for.
     *
     * @param listing The lookup
     * @param since When it was started
     * @since 2.2.21
     */
    private record Dated(
        CompletableFuture<RegistryClient.Listing<ModuleVersion>> listing, Instant since
    ) {

        /**
         * Whether it is still kept.
         *
         * @param now Now
         * @return True while within its time to live
         */
        boolean fresh(final Instant now) {
            final Duration span;
            if (this.listing.isCompletedExceptionally()
                || this.listing.isDone() && !this.listing.join().dated()) {
                // A lookup that failed, or a list whose dates could not be
                // had, is not kept for long.
                span = ModuleCooldown.DATES_FAIL_TTL;
            } else {
                span = ModuleCooldown.DATES_TTL;
            }
            return this.since.plus(span).isAfter(now);
        }
    }

    /**
     * What cooldown says of a version.
     *
     * @param refusal The answer when the version is not served
     * @param reason Reason of the refusal, empty when allowed
     * @param released Release date cooldown judged, when it did
     * @since 2.2.21
     */
    record Verdict(Optional<Response> refusal, String reason, Optional<Instant> released) {

        /**
         * The version may be served.
         *
         * @param released Release date cooldown judged, when it did
         * @return Verdict
         */
        static Verdict allowed(final Optional<Instant> released) {
            return new Verdict(Optional.empty(), "", released);
        }

        /**
         * The version is not served.
         *
         * @param response Answer
         * @param reason Reason
         * @return Verdict
         */
        static Verdict refused(final Response response, final String reason) {
            return new Verdict(Optional.of(response), reason, Optional.empty());
        }

        /**
         * Whether cooldown blocked the version.
         *
         * @return True for a block
         */
        boolean cooled() {
            return ModuleCooldown.COOLDOWN.equals(this.reason);
        }
    }
}
