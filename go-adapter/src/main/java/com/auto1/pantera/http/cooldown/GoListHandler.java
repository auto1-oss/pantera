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
package com.auto1.pantera.http.cooldown;

import com.auto1.pantera.audit.AuditContext;
import com.auto1.pantera.audit.AuditLogger;
import com.auto1.pantera.cooldown.api.CooldownInspector;
import com.auto1.pantera.cooldown.api.CooldownRequest;
import com.auto1.pantera.cooldown.api.CooldownResult;
import com.auto1.pantera.cooldown.api.CooldownService;
import com.auto1.pantera.cooldown.metadata.MetadataParseException;
import com.auto1.pantera.cooldown.metadata.VersionComparators;
import com.auto1.pantera.cooldown.response.CooldownVerdicts;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.log.EcsLogger;
import com.auto1.pantera.http.log.RequestContextHeaders;
import com.auto1.pantera.http.log.ServerErrorLog;
import com.auto1.pantera.http.rq.RequestLine;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Orchestrates cooldown-aware filtering of Go {@code /@v/list} responses.
 *
 * <p>This is where {@link GoMetadataFilter} and {@link GoMetadataParser}
 * — the pair registered via the cooldown SPI in {@code CooldownWiring} —
 * are actually consumed on the serve path. Without this handler the
 * registered bundle would be dead infrastructure: {@code /@v/list}
 * responses would pass through unfiltered and blocked versions would
 * leak to {@code go list -m -versions &lt;module&gt;}, {@code go mod
 * download}, and MVS resolution. Future readers: do not delete the
 * {@code goBundle} registration in {@code CooldownWiring} — its parser
 * and filter are live via this class.</p>
 *
 * <p>The flow mirrors {@link GoLatestHandler}:</p>
 * <ol>
 *   <li>Resolve the raw {@code /@v/list} base document via
 *       {@link GoMetadataBaseLoader} (WS4-go.2): TTL-cached, offline-safe
 *       on a warm module, single-flighted on a cold miss. Cooldown state
 *       changes independently of the list, so every request re-runs the
 *       filter below over the (cached) base — only the base fetch itself
 *       is cached.</li>
 *   <li>When nothing is available anywhere (upstream failed / returned
 *       non-2xx and no cached copy exists), forward that status + body
 *       unchanged — never transform upstream errors.</li>
 *   <li>Parse the newline-delimited body via {@link GoMetadataParser}. If
 *       parsing fails, pass the base bytes through unchanged.</li>
 *   <li>Evaluate every parsed version against cooldown and collect the
 *       blocked set; hand that set plus the parsed list to
 *       {@link GoMetadataFilter#filter(List, Set)}.</li>
 *   <li>Re-serialise as newline-separated plain text (matching the
 *       wire format Go clients expect) and return 200 with
 *       {@code text/plain; charset=utf-8}. Trailing newline is
 *       preserved when the base body had one.</li>
 *   <li>If every version is blocked, return 403 with a Go-client-parseable
 *       text body, matching the convention used by
 *       {@link GoCooldownResponseFactory} and {@link GoLatestHandler}.</li>
 * </ol>
 *
 * @since 2.2.0
 */
public final class GoListHandler {

    /**
     * Content-type returned for the list payload. The Go protocol serves
     * {@code /@v/list} as plain UTF-8 text; explicit charset avoids any
     * upstream ambiguity being forwarded to the client.
     */
    private static final String CONTENT_TYPE = "text/plain; charset=utf-8";

    /**
     * Max versions to evaluate for cooldown per request (WS4-go.5). MVS
     * resolution can surface hundreds of published versions in a single
     * {@code @v/list}; cooldown only ever targets recent releases, so
     * evaluating every one of them unbounded (unlike {@link
     * GoLatestHandler}, which already caps at this same constant) wastes
     * cooldown-service calls without changing the outcome for old
     * versions. Candidates beyond the cap are treated as not-blocked and
     * still served — only the *evaluation* fan-out is bounded, never the
     * served list.
     */
    private static final int MAX_VERSIONS_TO_EVALUATE = 50;

    /**
     * TTL-cached, single-flighted loader for the {@code @v/list} base
     * document (WS4-go.2). Resolves the raw, unfiltered upstream body
     * through the shared {@code Cache}, offline-safe on a warm module.
     */
    private final GoMetadataBaseLoader baseLoader;

    /**
     * Cooldown service for per-version block evaluation.
     */
    private final CooldownService cooldown;

    /**
     * Cooldown inspector for release-date lookups.
     */
    private final CooldownInspector inspector;

    /**
     * Repository type (e.g. {@code "go"}, {@code "go-proxy"}).
     */
    private final String repoType;

    /**
     * Repository name.
     */
    private final String repoName;

    /**
     * Path detector for {@code /@v/list} endpoints.
     */
    private final GoMetadataRequestDetector detector;

    /**
     * Parser for newline-delimited {@code /@v/list} bodies.
     */
    private final GoMetadataParser parser;

    /**
     * Filter that removes blocked versions from the parsed list.
     */
    private final GoMetadataFilter filter;

    /**
     * Constructor.
     *
     * @param baseLoader TTL-cached, single-flighted base-document loader
     * @param cooldown Cooldown evaluation service
     * @param inspector Cooldown inspector for release-date lookups
     * @param repoType Repository type identifier (e.g. {@code "go"})
     * @param repoName Repository name
     */
    public GoListHandler(
        final GoMetadataBaseLoader baseLoader,
        final CooldownService cooldown,
        final CooldownInspector inspector,
        final String repoType,
        final String repoName
    ) {
        this.baseLoader = baseLoader;
        this.cooldown = cooldown;
        this.inspector = inspector;
        this.repoType = repoType;
        this.repoName = repoName;
        this.detector = new GoMetadataRequestDetector();
        this.parser = new GoMetadataParser();
        this.filter = new GoMetadataFilter();
    }

    /**
     * Whether the handler should intercept the given path.
     *
     * @param path Request path
     * @return true for {@code /<module>/@v/list} paths with a non-empty module
     */
    public boolean matches(final String path) {
        return this.detector.isMetadataRequest(path)
            && this.detector.extractPackageName(path).isPresent();
    }

    /**
     * Handle a {@code /@v/list} request with cooldown-aware filtering.
     *
     * @param line Request line (must be an {@code /@v/list} path)
     * @param headers Inbound request headers, used to bind trace/client-ip
     *                context onto this thread's MDC before any async hop
     * @param user Authenticated user (for cooldown bookkeeping)
     * @return Future response
     */
    public CompletableFuture<Response> handle(
        final RequestLine line, final Headers headers, final String user
    ) {
        RequestContextHeaders.bindToMdc(headers);
        final AuditContext ctx = new AuditContext(headers);
        final String path = line.uri().getPath();
        final String module = this.detector.extractPackageName(path).orElseThrow(
            () -> new IllegalArgumentException("Not a @v/list path: " + path)
        );
        return this.baseLoader.load(path, module, headers).thenCompose(outcome -> {
            if (!outcome.isAvailable()) {
                // Nothing cached anywhere and upstream failed / returned
                // non-2xx — forward its status + body unchanged, no filtering.
                if (outcome.status().serverError()) {
                    new ServerErrorLog("com.auto1.pantera.http.cooldown", "metadata_fetch", headers)
                        .repository(this.repoName)
                        .path(path)
                        .status(outcome.status().code())
                        .reason(outcome.circuitOpen() ? "circuit_open" : "upstream_unavailable")
                        .warnUnlessExpected("Go module metadata unavailable, nothing cached");
                }
                return CompletableFuture.completedFuture(outcome.forward());
            }
            return this.processUpstream(outcome.body(), module, user, ctx);
        });
    }

    /**
     * Process the resolved base document: parse, evaluate, filter, and
     * re-serialise. Falls back to pass-through on parse failure and to
     * 403 when every parsed version is blocked.
     */
    private CompletableFuture<Response> processUpstream(
        final byte[] upstreamBytes,
        final String module,
        final String user,
        final AuditContext ctx
    ) {
        final List<String> versions;
        try {
            versions = this.parser.parse(upstreamBytes);
        } catch (final MetadataParseException ex) {
            EcsLogger.warn("com.auto1.pantera.http.cooldown")
                .message("Failed to parse @v/list body — passing upstream body through")
                .eventCategory("web")
                .eventAction("list_filter")
                .eventOutcome("success")
                .field("event.reason", "upstream_malformed")
                .field("repository.name", this.repoName)
                .field("package.name", module)
                .error(ex)
                .field("log.source", "application")
                .log();
            // A listing was still served (unfiltered fallback) — audit it.
            AuditLogger.resolutionDetailUnknown(
                ctx, this.repoType, this.repoName, module, user,
                "@v/list parse fallback (unfiltered upstream bytes)"
            );
            return CompletableFuture.completedFuture(
                ResponseBuilder.ok()
                    .header("Content-Type", CONTENT_TYPE)
                    .body(upstreamBytes)
                    .build()
            );
        }
        if (versions.isEmpty()) {
            // Nothing to filter; forward the upstream bytes verbatim so
            // trailing-newline / whitespace quirks survive round-trip.
            // Still a metadata listing view — one audit record.
            AuditLogger.resolution(ctx, this.repoType, this.repoName, module, user, List.of());
            return CompletableFuture.completedFuture(
                ResponseBuilder.ok()
                    .header("Content-Type", CONTENT_TYPE)
                    .body(upstreamBytes)
                    .build()
            );
        }
        final AtomicBoolean unchecked = new AtomicBoolean();
        return this.blockedVersions(module, versions, user, unchecked).thenApply(blocked -> {
            if (blocked.isEmpty()) {
                // Fast path: nothing blocked, hand the upstream bytes back
                // unchanged so any trailing newline / ordering is preserved.
                AuditLogger.resolution(ctx, this.repoType, this.repoName, module, user, null);
                return ResponseBuilder.ok()
                    .header("Content-Type", CONTENT_TYPE)
                    .body(upstreamBytes)
                    .build();
            }
            final List<String> kept = this.filter.filter(versions, blocked);
            if (kept.isEmpty()) {
                // Every version hidden — the request still asked for the
                // listing; audit with the full blocked list before the 403.
                AuditLogger.resolution(
                    ctx, this.repoType, this.repoName, module, user, List.copyOf(blocked)
                );
                return this.allBlockedResponse(module, unchecked.get());
            }
            EcsLogger.info("com.auto1.pantera.http.cooldown")
                .message("@v/list filtered: removed cooldown-blocked versions"
                    + " (total=" + versions.size()
                    + ", blocked=" + blocked.size()
                    + ", served=" + kept.size() + ")")
                .eventCategory("web")
                .eventAction("list_filter")
                .eventOutcome("success")
                .field("repository.name", this.repoName)
                .field("package.name", module)
                .field("log.source", "application")
                .log();
            AuditLogger.resolution(
                ctx, this.repoType, this.repoName, module, user, List.copyOf(blocked)
            );
            final byte[] body = serialise(kept, endsWithNewline(upstreamBytes));
            return ResponseBuilder.ok()
                .header("Content-Type", CONTENT_TYPE)
                .body(body)
                .build();
        });
    }

    /**
     * 403 response for "every version blocked" — mirrors the analogous
     * branch in {@link GoLatestHandler#handle}. Go toolchain surfaces
     * the body verbatim to the operator, so a human-readable reason is
     * appropriate.
     */
    private Response allBlockedResponse(final String module, final boolean unchecked) {
        EcsLogger.info("com.auto1.pantera.http.cooldown")
            .message("@v/list has no non-blocked versions — returning 403")
            .eventCategory("web")
            .eventAction("list_filter")
            .eventOutcome("failure")
            .field("event.reason", "all_versions_blocked")
            .field("repository.name", this.repoName)
            .field("package.name", module)
            .field("log.source", "application")
            .log();
        return ResponseBuilder.forbidden()
            .header("X-Pantera-Cooldown", CooldownVerdicts.allHidden(unchecked))
            .textBody(
                "All versions of '" + module
                    + "' are under cooldown; no versions available."
            )
            .build();
    }

    /**
     * Evaluate the newest {@link #MAX_VERSIONS_TO_EVALUATE} candidates
     * (by {@link VersionComparators#semver()}) against cooldown and
     * collect the hidden set (WS4-go.5). Candidates beyond the cap are
     * never evaluated and therefore never added to the hidden set — the
     * caller still serves them, since cooldown targets recent releases
     * and older versions pass through as allowed. A version cooldown
     * cannot check is judged by its release date alone, so a cooldown
     * outage cannot deny every list response.
     */
    private CompletableFuture<Set<String>> blockedVersions(
        final String module, final List<String> candidates, final String user,
        final AtomicBoolean unchecked
    ) {
        final List<String> sorted = new ArrayList<>(candidates);
        final Comparator<String> semverDesc = VersionComparators.semver().reversed();
        sorted.sort(semverDesc);
        final List<String> bounded = sorted.size() > MAX_VERSIONS_TO_EVALUATE
            ? sorted.subList(0, MAX_VERSIONS_TO_EVALUATE)
            : sorted;
        if (sorted.size() > MAX_VERSIONS_TO_EVALUATE) {
            // WS5.4: the cap (WS4-go.5) already bounded the fan-out; this
            // makes the truncation an observable event instead of a silent
            // drop — an operator investigating "why didn't cooldown block
            // an old tag" needs to see the cap fired, not guess.
            EcsLogger.info("com.auto1.pantera.http.cooldown")
                .message("@v/list cooldown evaluation capped: "
                    + sorted.size() + " version(s) total, evaluated the newest "
                    + MAX_VERSIONS_TO_EVALUATE + "; "
                    + (sorted.size() - MAX_VERSIONS_TO_EVALUATE)
                    + " oldest version(s) served without an explicit cooldown "
                    + "evaluation (treated as allowed)")
                .eventCategory("database")
                .eventAction("list_filter_eval_cap")
                .eventOutcome("success")
                .field("event.reason", "eval_cap_truncated")
                .field("repository.name", this.repoName)
                .field("package.name", module)
                .field("log.source", "application")
                .log();
        }
        final List<CompletableFuture<Boolean>> futures = new ArrayList<>(bounded.size());
        for (final String version : bounded) {
            futures.add(this.isBlocked(module, version, user, unchecked));
        }
        return CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]))
            .thenApply(ignored -> {
                final Set<String> blocked = new HashSet<>();
                for (int idx = 0; idx < bounded.size(); idx++) {
                    if (futures.get(idx).join()) {
                        blocked.add(bounded.get(idx));
                    }
                }
                return blocked;
            });
    }

    /**
     * Ask the cooldown service whether {@code version} is currently
     * hidden for this repo. A version cooldown cannot check (no verdict,
     * or a failed evaluation) is judged by its release date alone
     * ({@link CooldownVerdicts#listHides}).
     */
    private CompletableFuture<Boolean> isBlocked(
        final String module, final String version, final String user,
        final AtomicBoolean unchecked
    ) {
        final CooldownRequest req = new CooldownRequest(
            this.repoType,
            this.repoName,
            module,
            version,
            user == null ? "go-list" : user,
            Instant.now()
        );
        return this.cooldown.evaluate(req, this.inspector)
            .exceptionally(err -> {
                EcsLogger.warn("com.auto1.pantera.http.cooldown")
                    .message("Cooldown evaluation failed; the version is judged by its release date")
                    .eventCategory("database")
                    .eventAction("cooldown_evaluate")
                    .eventOutcome("failure")
                    .field("repository.name", this.repoName)
                    .field("package.name", module)
                    .field("package.version", version)
                    .error(err)
                    .field("log.source", "application")
                    .log();
                return CooldownResult.unchecked();
            })
            .thenCompose(
                result -> CooldownVerdicts.listHides(
                    this.cooldown, req, CooldownVerdicts.noted(result, unchecked),
                    () -> this.inspector.releaseDate(module, version)
                )
            );
    }

    /**
     * Serialise the kept versions to newline-delimited UTF-8, preserving
     * the upstream's trailing-newline convention. Some Go clients are
     * strict about the list format, so we mirror what the origin emitted.
     */
    private static byte[] serialise(
        final List<String> versions, final boolean trailingNewline
    ) {
        final StringBuilder sb = new StringBuilder(versions.size() * 16);
        for (int idx = 0; idx < versions.size(); idx++) {
            if (idx > 0) {
                sb.append('\n');
            }
            sb.append(versions.get(idx));
        }
        if (trailingNewline) {
            sb.append('\n');
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Check whether {@code bytes} ends with a newline (so we round-trip
     * the upstream's framing exactly).
     */
    private static boolean endsWithNewline(final byte[] bytes) {
        return bytes != null && bytes.length > 0
            && bytes[bytes.length - 1] == (byte) '\n';
    }

}
