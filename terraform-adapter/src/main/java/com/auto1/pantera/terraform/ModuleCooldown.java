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
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.RsStatus;
import com.auto1.pantera.http.cache.UpstreamMiss;
import com.auto1.pantera.http.headers.Login;
import com.auto1.pantera.http.log.EcsLogger;
import com.auto1.pantera.http.log.RequestReasons;
import com.auto1.pantera.scheduling.ArtifactEvent;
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
 * {@code not_found}; a version without a date is 403 {@code undated}; a
 * blocked one, with or without the block's details, is 403
 * {@code cooldown_active}; a failed evaluation is 403
 * {@code cooldown_active} (fails closed); a list that cannot be read is
 * answered as the registry's failure.</p>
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
     * Reason: cooldown blocks the version, or could not tell.
     */
    private static final String COOLDOWN = "cooldown_active";

    /**
     * Reason: no release date while cooldown applies.
     */
    private static final String UNDATED = "undated";

    /**
     * Registry.
     */
    private final RegistryClient registry;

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
            res = this.registry.moduleVersions(module.ns(), module.name(), module.provider())
                .handle(
                    (versions, err) -> {
                        final CompletableFuture<Verdict> next;
                        if (err == null) {
                            next = this.dated(request, module, versions, headers);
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
     * Judge a version by the date the list gives it.
     *
     * @param request Cooldown request
     * @param module Module version
     * @param versions The registry's versions
     * @param headers Request headers
     * @return Verdict
     */
    private CompletableFuture<Verdict> dated(
        final CooldownRequest request, final ModuleCoordinates module,
        final List<ModuleVersion> versions, final Headers headers
    ) {
        final Optional<ModuleVersion> found = versions.stream()
            .filter(ver -> ver.version().equals(module.version()))
            .findFirst();
        final CompletableFuture<Verdict> res;
        if (found.isEmpty()) {
            RequestReasons.instance().note(headers, "not_found");
            res = CompletableFuture.completedFuture(
                Verdict.refused(ResponseBuilder.notFound().build(), "not_found")
            );
        } else if (found.get().released().isEmpty()) {
            res = CompletableFuture.completedFuture(this.undated(module, headers));
        } else {
            res = this.judged(request, module, found.get().released().get(), headers);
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
     * @return Verdict; a failed or unchecked evaluation refuses
     */
    private CompletableFuture<Verdict> judged(
        final CooldownRequest request, final ModuleCoordinates module, final Instant date,
        final Headers headers
    ) {
        CompletableFuture<Verdict> res;
        try {
            res = this.cooldown.evaluate(request, ModuleCooldown.inspector(date))
                .thenApply(ModuleCooldown::evaluated)
                .thenApply(
                    result -> {
                        final Verdict out;
                        if (result.blocked()) {
                            out = this.blocked(module, result.block(), headers);
                        } else {
                            out = Verdict.allowed(Optional.of(date));
                        }
                        return out;
                    }
                );
        } catch (final IllegalArgumentException | IllegalStateException err) {
            res = CompletableFuture.failedFuture(err);
        }
        return res.exceptionally(
            err -> {
                EcsLogger.warn(ModuleCooldown.LOGGER)
                    .message("Cooldown evaluation failed, the module version is refused")
                    .eventCategory("database")
                    .eventAction("cooldown_evaluate")
                    .eventOutcome("failure")
                    .field("event.reason", ModuleCooldown.COOLDOWN)
                    .field("repository.name", this.rname)
                    .field("package.name", module.artifact())
                    .field("package.version", module.version())
                    .requestContext(headers)
                    .error(err)
                    .field("log.source", "application")
                    .log();
                RequestReasons.instance().note(headers, ModuleCooldown.COOLDOWN);
                return Verdict.refused(
                    ResponseBuilder.forbidden().jsonBody(
                        ModuleCooldown.errors(
                            String.format(
                                "%s %s cannot be checked against cooldown now; retry later",
                                module.artifact(), module.version()
                            )
                        )
                    ).build(),
                    ModuleCooldown.COOLDOWN
                );
            }
        );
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
     * Refusal of a version without a release date.
     *
     * @param module Module version
     * @param headers Request headers
     * @return Verdict
     */
    private Verdict undated(final ModuleCoordinates module, final Headers headers) {
        EcsLogger.info(ModuleCooldown.LOGGER)
            .message("Module version has no release date and is refused while cooldown is on")
            .eventCategory("web")
            .eventAction("proxy_request")
            .eventOutcome("failure")
            .field("event.reason", ModuleCooldown.UNDATED)
            .field("repository.name", this.rname)
            .field("package.name", module.artifact())
            .field("package.version", module.version())
            .requestContext(headers)
            .field("log.source", "application")
            .log();
        RequestReasons.instance().note(headers, ModuleCooldown.UNDATED);
        return Verdict.refused(
            ResponseBuilder.from(RsStatus.FORBIDDEN).jsonBody(
                ModuleCooldown.errors(
                    String.format(
                        "%s %s has no release date; cooldown cannot judge it",
                        module.artifact(), module.version()
                    )
                )
            ).build(),
            ModuleCooldown.UNDATED
        );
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
     * A result cooldown really judged. An unchecked one (the cooldown service
     * let the version through without judging it, as while its circuit
     * breaker is open) fails as an evaluation that failed does: what a
     * terraform proxy fetches is kept for good, so a version it could not
     * check is refused, never served.
     *
     * @param result Result of an evaluation
     * @return The result, when cooldown judged the version
     * @throws IllegalStateException When cooldown did not judge it
     */
    static CooldownResult evaluated(final CooldownResult result) {
        if (!result.evaluated()) {
            throw new IllegalStateException(
                "Cooldown did not evaluate the version (its circuit breaker is open)"
            );
        }
        return result;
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
         * Whether cooldown refused the version.
         *
         * @return True for a block or an evaluation that failed
         */
        boolean cooled() {
            return ModuleCooldown.COOLDOWN.equals(this.reason);
        }
    }
}
