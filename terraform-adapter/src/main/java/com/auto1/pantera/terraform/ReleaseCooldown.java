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
import com.auto1.pantera.cooldown.api.CooldownRequest;
import com.auto1.pantera.cooldown.api.CooldownService;
import com.auto1.pantera.cooldown.response.CooldownResponseFactory;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.cache.UpstreamMiss;
import com.auto1.pantera.http.log.EcsLogger;
import com.auto1.pantera.http.log.RequestReasons;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/**
 * Cooldown of a HashiCorp release, judged before a file of it that is not
 * stored is fetched.
 *
 * <p>While cooldown applies to the repository and the release (named
 * {@code <product>}, as its row in the search index), the release date is
 * the {@code Last-Modified} releases.hashicorp.com gives its
 * {@code SHA256SUMS}. No date: 403
 * {@code undated}. A blocked release, with or without the block's details:
 * 403 {@code cooldown_active}. A failed evaluation: 403
 * {@code cooldown_active} (fails closed). A date that cannot be asked for is
 * answered as releases.hashicorp.com's failure.</p>
 *
 * @since 2.2.21
 */
final class ReleaseCooldown {

    /**
     * Repository type.
     */
    private static final String TYPE = "terraform-proxy";

    /**
     * Logger name.
     */
    private static final String LOGGER = "com.auto1.pantera.terraform";

    /**
     * Reason: cooldown blocks the release, or could not tell.
     */
    private static final String COOLDOWN = "cooldown_active";

    /**
     * Reason: no release date while cooldown applies.
     */
    private static final String UNDATED = "undated";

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
     * @param cooldown Cooldown
     * @param window Cooldown window in force, zero or negative when off
     * @param rname Repository name
     * @param clock Clock
     */
    ReleaseCooldown(
        final CooldownService cooldown, final Supplier<Duration> window, final String rname,
        final Clock clock
    ) {
        this.cooldown = cooldown;
        this.window = window;
        this.rname = rname;
        this.clock = clock;
        this.responses = new TerraformCooldownResponseFactory();
    }

    /**
     * Judge a release.
     *
     * @param file A file of the release
     * @param date Its release date, asked for only when cooldown applies
     * @param headers Request headers: reason slot, login
     * @return The verdict; never fails
     */
    CompletableFuture<ModuleCooldown.Verdict> check(
        final ReleasePath file, final Supplier<CompletableFuture<Optional<Instant>>> date,
        final Headers headers
    ) {
        final CooldownRequest request = new CooldownRequest(
            ReleaseCooldown.TYPE, this.rname, file.artifact(), file.version(),
            ModuleCooldown.user(headers), this.clock.instant()
        );
        final Duration span = this.window.get();
        final CompletableFuture<ModuleCooldown.Verdict> res;
        if (span == null || span.isZero() || span.isNegative()
            || !this.cooldown.applies(request)) {
            res = CompletableFuture.completedFuture(
                ModuleCooldown.Verdict.allowed(Optional.empty())
            );
        } else {
            res = date.get().handle(
                (found, err) -> {
                    final CompletableFuture<ModuleCooldown.Verdict> next;
                    if (err != null) {
                        next = CompletableFuture.completedFuture(
                            ModuleCooldown.Verdict.refused(
                                new UpstreamMiss(
                                    ReleaseCooldown.LOGGER, this.rname, file.path(), headers
                                ).failed(err, "HashiCorp release SHA256SUMS date"),
                                "upstream"
                            )
                        );
                    } else if (found.isEmpty()) {
                        next = CompletableFuture.completedFuture(this.undated(file, headers));
                    } else {
                        next = this.judged(request, file, found.get(), headers);
                    }
                    return next;
                }
            ).thenCompose(next -> next);
        }
        return res;
    }

    /**
     * Evaluate cooldown for a release date.
     *
     * @param request Cooldown request
     * @param file A file of the release
     * @param date Release date
     * @param headers Request headers
     * @return Verdict; a failed or unchecked evaluation refuses
     */
    private CompletableFuture<ModuleCooldown.Verdict> judged(
        final CooldownRequest request, final ReleasePath file, final Instant date,
        final Headers headers
    ) {
        CompletableFuture<ModuleCooldown.Verdict> res;
        try {
            res = this.cooldown.evaluate(request, ModuleCooldown.inspector(date))
                .thenApply(ModuleCooldown::evaluated)
                .thenApply(
                    result -> {
                        final ModuleCooldown.Verdict out;
                        if (result.blocked()) {
                            out = this.blocked(file, result.block(), headers);
                        } else {
                            out = ModuleCooldown.Verdict.allowed(Optional.of(date));
                        }
                        return out;
                    }
                );
        } catch (final IllegalArgumentException | IllegalStateException err) {
            res = CompletableFuture.failedFuture(err);
        }
        return res.exceptionally(
            err -> {
                EcsLogger.warn(ReleaseCooldown.LOGGER)
                    .message("Cooldown evaluation failed, the HashiCorp release is refused")
                    .eventCategory("database")
                    .eventAction("cooldown_evaluate")
                    .eventOutcome("failure")
                    .field("event.reason", ReleaseCooldown.COOLDOWN)
                    .field("repository.name", this.rname)
                    .field("package.name", file.artifact())
                    .field("package.version", file.version())
                    .requestContext(headers)
                    .error(err)
                    .field("log.source", "application")
                    .log();
                RequestReasons.instance().note(headers, ReleaseCooldown.COOLDOWN);
                return ModuleCooldown.Verdict.refused(
                    ResponseBuilder.forbidden().jsonBody(
                        ModuleCooldown.errors(
                            String.format(
                                "%s %s cannot be checked against cooldown now; retry later",
                                file.artifact(), file.version()
                            )
                        )
                    ).build(),
                    ReleaseCooldown.COOLDOWN
                );
            }
        );
    }

    /**
     * The answer for a blocked release: the cooldown 403 with its end, or,
     * when cooldown gave no details, a 403 that says so.
     *
     * @param file A file of the release
     * @param block Block, when cooldown gave its details
     * @param headers Request headers
     * @return Verdict
     */
    private ModuleCooldown.Verdict blocked(
        final ReleasePath file, final Optional<CooldownBlock> block, final Headers headers
    ) {
        RequestReasons.instance().note(headers, ReleaseCooldown.COOLDOWN);
        EcsLogger.info(ReleaseCooldown.LOGGER)
            .message(
                "HashiCorp release blocked by cooldown: "
                    + block.map(found -> found.reason().toString()).orElse("no details")
            )
            .eventCategory("web")
            .eventAction("proxy_request")
            .eventOutcome("failure")
            .field("event.reason", ReleaseCooldown.COOLDOWN)
            .field("repository.name", this.rname)
            .field("package.name", file.artifact())
            .field("package.version", file.version())
            .requestContext(headers)
            .field("log.source", "application")
            .log();
        final Response answer = block.map(this.responses::forbidden).orElseGet(
            () -> ResponseBuilder.forbidden()
                .header(CooldownResponseFactory.HEADER, "blocked")
                .jsonBody(
                    ModuleCooldown.errors(
                        String.format(
                            "%s %s is blocked by cooldown", file.artifact(), file.version()
                        )
                    )
                ).build()
        );
        return ModuleCooldown.Verdict.refused(answer, ReleaseCooldown.COOLDOWN);
    }

    /**
     * Refusal of a release without a release date.
     *
     * @param file A file of the release
     * @param headers Request headers
     * @return Verdict
     */
    private ModuleCooldown.Verdict undated(final ReleasePath file, final Headers headers) {
        EcsLogger.info(ReleaseCooldown.LOGGER)
            .message(
                "HashiCorp release has no release date (its SHA256SUMS has no Last-Modified)"
                    + " and is refused while cooldown is on"
            )
            .eventCategory("web")
            .eventAction("proxy_request")
            .eventOutcome("failure")
            .field("event.reason", ReleaseCooldown.UNDATED)
            .field("repository.name", this.rname)
            .field("package.name", file.artifact())
            .field("package.version", file.version())
            .requestContext(headers)
            .field("log.source", "application")
            .log();
        RequestReasons.instance().note(headers, ReleaseCooldown.UNDATED);
        return ModuleCooldown.Verdict.refused(
            ResponseBuilder.forbidden().jsonBody(
                ModuleCooldown.errors(
                    String.format(
                        "%s %s has no release date; cooldown cannot judge it",
                        file.artifact(), file.version()
                    )
                )
            ).build(),
            ReleaseCooldown.UNDATED
        );
    }
}
