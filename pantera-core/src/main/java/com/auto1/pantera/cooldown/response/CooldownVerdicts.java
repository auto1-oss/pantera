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
package com.auto1.pantera.cooldown.response;

import com.auto1.pantera.audit.AuditContext;
import com.auto1.pantera.audit.AuditLogger;
import com.auto1.pantera.cooldown.api.CooldownRequest;
import com.auto1.pantera.cooldown.api.CooldownResult;
import com.auto1.pantera.cooldown.api.CooldownService;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.log.EcsLogger;
import com.auto1.pantera.http.log.RequestReasons;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/**
 * The one rule, for every repository type, for a version cooldown could not
 * check ({@link CooldownResult#evaluated()} is false: the cooldown circuit
 * breaker is open, the evaluation failed, or the release date could not be
 * looked up). Versions already in the cache keep being served; versions not
 * cached yet are refused until cooldown works again.
 *
 * <ul>
 *   <li>A download of a version that is not cached is refused
 *       ({@link #refusesDownload}, answered with {@link #unavailable}: 403,
 *       {@code X-Pantera-Cooldown: unavailable}, {@code Retry-After}, reason
 *       {@code cooldown_unavailable}). A cache hit never reaches cooldown.</li>
 *   <li>A version list decides by the release date alone
 *       ({@link #listHides}): a version released before the window stays, one
 *       released inside it is hidden, one whose date lookup failed is hidden,
 *       one that has no date at all stays.</li>
 * </ul>
 *
 * @since 2.2.21
 */
public final class CooldownVerdicts {

    /**
     * Value of {@link CooldownResponseFactory#HEADER} on a refusal of a
     * version cooldown could not check.
     */
    public static final String UNAVAILABLE = "unavailable";

    /**
     * Reason token of such a refusal ({@code event.reason}).
     */
    public static final String REASON = "cooldown_unavailable";

    /**
     * Seconds a client waits before it asks again: the time the cooldown
     * circuit breaker stays open.
     */
    public static final long RETRY_AFTER = 30L;

    /**
     * Logger name.
     */
    private static final String LOGGER = "com.auto1.pantera.cooldown";

    /**
     * Utility class.
     */
    private CooldownVerdicts() {
    }

    /**
     * Whether a download is refused because cooldown could not check the
     * version: the result is no verdict and the version is not cached. A
     * blocked result is answered as a block, a cached version is served.
     *
     * @param result Result of the evaluation
     * @param cached Whether the version is already cached (stored)
     * @return True when the download is answered with {@link #unavailable}
     */
    public static boolean refusesDownload(final CooldownResult result, final boolean cached) {
        return !result.blocked() && !result.evaluated() && !cached;
    }

    /**
     * The refusal of a download cooldown could not check: 403 with
     * {@code X-Pantera-Cooldown: unavailable} and a short
     * {@code Retry-After}. Notes {@link #REASON} for the access record and
     * writes one record of the refusal.
     *
     * @param request Cooldown request of the version
     * @param headers Headers of the client's request
     * @return Response
     */
    public static Response unavailable(final CooldownRequest request, final Headers headers) {
        CooldownVerdicts.refused(request, headers);
        return ResponseBuilder.forbidden()
            .header("Retry-After", String.valueOf(CooldownVerdicts.RETRY_AFTER))
            .header(CooldownResponseFactory.HEADER, CooldownVerdicts.UNAVAILABLE)
            .textBody(
                String.format(
                    "%s %s cannot be checked against cooldown now; versions that are"
                        + " not cached yet are refused until it can. Retry later.",
                    request.artifact(), request.version()
                )
            )
            .build();
    }

    /**
     * Note, log and audit the refusal of a download cooldown could not check,
     * for an adapter that answers it in its own format (with
     * {@link #UNAVAILABLE} and {@link #RETRY_AFTER}): one
     * {@code artifact_access} failure record with reason
     * {@code cooldown_unavailable}.
     *
     * @param request Cooldown request of the version
     * @param headers Headers of the client's request
     */
    public static void refused(final CooldownRequest request, final Headers headers) {
        RequestReasons.instance().note(headers, CooldownVerdicts.REASON);
        AuditLogger.access(
            new AuditContext(headers), request.repoType(), request.repoName(),
            request.artifact(), request.version(), 0L, request.requestedBy(),
            AuditLogger.OUTCOME_FAILURE, AuditLogger.REASON_COOLDOWN_UNAVAILABLE
        );
        EcsLogger.info(CooldownVerdicts.LOGGER)
            .message("Version not cached is refused: cooldown cannot check it now")
            .eventCategory("web")
            .eventAction("cooldown_unavailable")
            .eventOutcome("failure")
            .field("event.reason", CooldownVerdicts.REASON)
            .field("repository.type", request.repoType())
            .field("repository.name", request.repoName())
            .field("package.name", request.artifact())
            .field("package.version", request.version())
            .requestContext(headers)
            .field("log.source", "application")
            .log();
    }

    /**
     * Value of {@link CooldownResponseFactory#HEADER} on the answer for a
     * list whose every version is hidden: {@link #UNAVAILABLE} when cooldown
     * could not check a version of it (the reason is then
     * {@code cooldown_unavailable}), {@code all-blocked} otherwise.
     *
     * @param unchecked Whether cooldown could not check a version of the list
     * @return Header value
     */
    public static String allHidden(final boolean unchecked) {
        final String res;
        if (unchecked) {
            res = CooldownVerdicts.UNAVAILABLE;
        } else {
            res = "all-blocked";
        }
        return res;
    }

    /**
     * The result, noting in {@code unchecked} when it is no verdict: a list
     * whose every version ends hidden then says that cooldown could not
     * check ({@link #allHidden}).
     *
     * @param result Result of an evaluation
     * @param unchecked Set when the result is no verdict
     * @return The result
     */
    public static CooldownResult noted(
        final CooldownResult result, final java.util.concurrent.atomic.AtomicBoolean unchecked
    ) {
        if (!result.evaluated() && !result.blocked()) {
            unchecked.set(true);
        }
        return result;
    }

    /**
     * Whether a list shows a version without asking cooldown: its release
     * date is known and lies before the window (or cooldown does not apply).
     * A list judges every version it carries, and a version this old is
     * allowed whatever is stored for it, as a stored block is judged again
     * by the current window; {@link #listHides} keeps it on the same grounds
     * when cooldown could not check it. Asking would cost one cache or
     * database lookup per old version. A download still asks.
     *
     * @param cooldown Cooldown service
     * @param request Request for the version
     * @param released Release date the list gives, empty if none
     * @return True when the version is shown without asking; false when the
     *  date is unknown, lies inside the window, or the service does not tell
     *  its window
     */
    public static boolean releasedBeforeWindow(
        final CooldownService cooldown, final CooldownRequest request,
        final Optional<Instant> released
    ) {
        boolean res = false;
        if (released.isPresent()) {
            try {
                res = !released.get().plus(cooldown.window(request))
                    .isAfter(request.requestedAt());
            } catch (final UnsupportedOperationException ignored) {
                res = false;
            }
        }
        return res;
    }

    /**
     * Whether a list hides a version, with the window of the service.
     *
     * @param cooldown Cooldown service that evaluated the version
     * @param request Request it evaluated
     * @param result Result of the evaluation
     * @param released Lookup of the release date (see
     *  {@link #listHides(CooldownResult, Supplier, Duration, Instant)})
     * @return Completes true when the version is hidden; never fails
     */
    public static CompletableFuture<Boolean> listHides(
        final CooldownService cooldown, final CooldownRequest request,
        final CooldownResult result,
        final Supplier<CompletableFuture<Optional<Instant>>> released
    ) {
        final CompletableFuture<Boolean> res;
        if (result.evaluated() || result.blocked()) {
            res = CompletableFuture.completedFuture(result.blocked());
        } else {
            res = CooldownVerdicts.listHides(
                result, released, cooldown.window(request), request.requestedAt()
            );
        }
        return res;
    }

    /**
     * Whether a list hides a version. A verdict decides: a blocked version
     * is hidden, an allowed one stays. A result that is no verdict is decided
     * by the release date alone: a version released before the window stays,
     * one released inside it is hidden, one whose date lookup failed is
     * hidden, one that has no date at all stays.
     *
     * @param result Result of the evaluation
     * @param released Lookup of the release date, asked only when the result
     *  is no verdict: completes empty when the version has no date at all,
     *  fails when the lookup failed
     * @param window Cooldown window in force
     * @param now Time of the request
     * @return Completes true when the version is hidden; never fails
     */
    public static CompletableFuture<Boolean> listHides(
        final CooldownResult result,
        final Supplier<CompletableFuture<Optional<Instant>>> released,
        final Duration window, final Instant now
    ) {
        final CompletableFuture<Boolean> res;
        if (result.evaluated() || result.blocked()) {
            res = CompletableFuture.completedFuture(result.blocked());
        } else {
            CompletableFuture<Optional<Instant>> date;
            try {
                date = released.get();
            } catch (final RuntimeException err) {
                date = CompletableFuture.failedFuture(err);
            }
            res = date.handle(
                (found, err) -> err != null || found == null
                    || found.map(when -> when.plus(window).isAfter(now)).orElse(false)
            );
        }
        return res;
    }
}
