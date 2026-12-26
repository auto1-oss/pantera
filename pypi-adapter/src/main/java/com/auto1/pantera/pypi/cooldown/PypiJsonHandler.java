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
package com.auto1.pantera.pypi.cooldown;

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.asto.Remaining;
import com.auto1.pantera.asto.Storage;
import com.auto1.pantera.asto.cache.Cache;
import com.auto1.pantera.audit.AuditContext;
import com.auto1.pantera.audit.AuditLogger;
import com.auto1.pantera.cooldown.api.CooldownRequest;
import com.auto1.pantera.cooldown.api.CooldownResult;
import com.auto1.pantera.cooldown.api.CooldownService;
import com.auto1.pantera.cooldown.response.CooldownVerdicts;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.log.EcsLogger;
import com.auto1.pantera.http.log.RequestContextHeaders;
import com.auto1.pantera.http.log.ServerErrorLog;
import com.auto1.pantera.http.rq.RequestLine;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import hu.akarnokd.rxjava2.interop.SingleInterop;
import io.reactivex.Flowable;

import java.io.ByteArrayOutputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Orchestrates cooldown-aware filtering of PyPI JSON API responses
 * ({@code /pypi/<name>/json}).
 *
 * <p>Closes the unbounded-resolution gap on the JSON-API surface —
 * tools like {@code poetry}, {@code pip-tools}, and pip's speed-paths
 * read {@code info.version} from this document to resolve
 * {@code <package>} with no pin. Without this filter a blocked version
 * would leak straight through.</p>
 *
 * <p>Mirrors {@link PypiSimpleHandler} and the Go handler pattern
 * ({@code GoLatestHandler}):</p>
 * <ol>
 *   <li>Fetch upstream via the shared slice.</li>
 *   <li>On non-2xx, forward body + status unchanged.</li>
 *   <li>Parse the JSON. If malformed → pass through.</li>
 *   <li>Evaluate every key in {@code releases} against cooldown;
 *       collect the blocked set.</li>
 *   <li>Run {@link PypiJsonMetadataFilter}. Possible outcomes:
 *       <ul>
 *         <li>{@code Filtered} — return 200 + rewritten JSON.</li>
 *         <li>{@code Passthrough} — return 200 + upstream bytes
 *             (cannot happen for parseable input; guards exotic
 *             upstream shapes).</li>
 *         <li>{@code AllBlocked} — return 404. pip's convention for
 *             "package not found" produces a clean error and avoids
 *             the weird edge cases of serving an empty-releases JSON.
 *             </li>
 *       </ul>
 *   </li>
 * </ol>
 *
 * @since 2.2.0
 */
public final class PypiJsonHandler {

    /**
     * JSON API Content-Type per PyPI convention.
     */
    private static final String CONTENT_TYPE = "application/json";

    /**
     * Upstream slice (shared with main PyPI proxy). Used directly only
     * when {@link #baseLoader} is absent (no cache/storage configured —
     * preserves the pre-WS6.3 unconditional-fetch behaviour for callers
     * that construct this handler without them, e.g. unit tests).
     */
    private final Slice upstream;

    /**
     * Cache-backed, TTL, single-flighted, serve-stale-on-outage loader
     * for the JSON-API base document (WS6.3 — brings this resolution
     * surface under the same contract as Maven metadata / Go
     * {@code @v/list}). {@code null} when no cache/storage was supplied,
     * in which case {@link #upstream} is hit directly on every request.
     */
    private final PypiJsonBaseLoader baseLoader;

    /**
     * Cooldown evaluation service.
     */
    private final CooldownService cooldown;

    /**
     * Repository type.
     */
    private final String repoType;

    /**
     * Repository name.
     */
    private final String repoName;

    /**
     * Path detector.
     */
    private final PypiJsonMetadataRequestDetector detector;

    /**
     * Pure filter.
     */
    private final PypiJsonMetadataFilter filter;

    /**
     * Jackson for parsing responses to enumerate release keys.
     */
    private final ObjectMapper mapper;

    /**
     * Ctor without a resolution-surface cache — the JSON-API document is
     * fetched from {@code upstream} unconditionally on every request, with
     * no TTL, single-flighting, or serve-stale-on-outage. Kept for callers
     * (tests) that have no repository storage to back a cache with; the
     * cache-backed constructor below is what production wiring
     * ({@code ProxySlice}) uses.
     *
     * @param upstream Upstream PyPI proxy slice
     * @param cooldown Cooldown evaluation service
     * @param repoType Repository type
     * @param repoName Repository name
     */
    public PypiJsonHandler(
        final Slice upstream,
        final CooldownService cooldown,
        final String repoType,
        final String repoName
    ) {
        this(upstream, null, null, cooldown, repoType, repoName);
    }

    /**
     * Ctor with a cache-backed resolution-surface loader (WS6.3): the
     * JSON-API base document is TTL-cached, single-flighted, and served
     * stale on an upstream outage rather than fetched unconditionally on
     * every request — closing the "public-registry blip breaks resolution
     * even for cached artifacts" gap for this surface.
     *
     * @param upstream Upstream PyPI JSON-API slice
     * @param cache Storage-backed cache for the base document
     * @param storage Backing storage (TTL + stale fallback)
     * @param cooldown Cooldown evaluation service
     * @param repoType Repository type
     * @param repoName Repository name
     */
    public PypiJsonHandler(
        final Slice upstream,
        final Cache cache,
        final Storage storage,
        final CooldownService cooldown,
        final String repoType,
        final String repoName
    ) {
        this.upstream = upstream;
        this.baseLoader = cache == null || storage == null
            ? null : new PypiJsonBaseLoader(upstream, cache, storage, repoName);
        this.cooldown = cooldown;
        this.repoType = repoType;
        this.repoName = repoName;
        this.detector = new PypiJsonMetadataRequestDetector();
        this.mapper = new ObjectMapper();
        this.filter = new PypiJsonMetadataFilter(this.mapper);
    }

    /**
     * Fetch the JSON-API document at {@code line}'s path — through
     * {@link #baseLoader} when configured (WS6.3: cached, single-flighted,
     * serve-stale-on-outage), or directly from {@link #upstream} otherwise.
     * Normalises both paths to a plain {@link Response} so callers
     * (({@link #handle}, {@link #handleVersion})) don't need to know which
     * path served it. A 5xx answered without a document (nothing cached,
     * upstream failed) leaves a cause record correlated to the request;
     * the single-flighted loader logs the underlying throwable.
     */
    private CompletableFuture<Response> fetchUpstream(
        final RequestLine line, final Headers headers
    ) {
        if (this.baseLoader == null) {
            return this.upstream.response(line, Headers.EMPTY, Content.EMPTY);
        }
        return this.baseLoader.load(line.uri().getPath(), headers).thenApply(outcome -> {
            if (outcome.isAvailable()) {
                return ResponseBuilder.ok().body(outcome.body()).build();
            }
            if (outcome.status().serverError()) {
                new ServerErrorLog("com.auto1.pantera.pypi", "metadata_fetch", headers)
                    .repository(this.repoName)
                    .path(line.uri().getPath())
                    .status(outcome.status().code())
                    .reason(outcome.circuitOpen() ? "circuit_open" : "upstream_unavailable")
                    .warnUnlessExpected("PyPI JSON API document unavailable, nothing cached");
            }
            final ResponseBuilder unavailable = ResponseBuilder.from(outcome.status())
                .body(outcome.errorBody());
            if (outcome.circuitOpen()) {
                // Preserve the circuit-open marker through this funnel — a
                // group resolver wrapping this handler must treat a
                // breaker fast-fail as "member skipped", never "member
                // failed" (see UpstreamCircuitOpenException).
                unavailable.header(
                    com.auto1.pantera.http.UpstreamCircuitOpenException.HEADER, "true"
                );
                if (outcome.retryAfterSeconds() > 0) {
                    unavailable.header(
                        "Retry-After", Long.toString(outcome.retryAfterSeconds())
                    );
                }
            }
            return unavailable.build();
        });
    }

    /**
     * Whether this handler should intercept the given path.
     *
     * @param path Request path
     * @return true for {@code /pypi/<name>/json} and
     *  {@code /pypi/<name>/<version>/json}
     */
    public boolean matches(final String path) {
        return this.detector.isMetadataRequest(path)
            && this.detector.extractPackageName(path).isPresent()
            || this.detector.isVersionMetadataRequest(path);
    }

    /**
     * Handle a JSON-API request with cooldown filtering.
     *
     * @param line Request line
     * @param user Authenticated user
     * @param headers Inbound request headers, used to capture the audit
     *                correlation context before any async hop
     * @return Future response
     */
    public CompletableFuture<Response> handle(
        final RequestLine line, final String user, final Headers headers
    ) {
        // Captured on the calling thread (same thread as EcsLoggingSlice) —
        // must not be re-read from MDC inside the thenCompose/thenApply
        // continuations below, which may run on a worker thread that never
        // had MDC bound.
        RequestContextHeaders.bindToMdc(headers);
        final AuditContext ctx = new AuditContext(headers);
        final String path = line.uri().getPath();
        final Optional<String[]> versioned = this.detector.extractPackageAndVersion(path);
        if (versioned.isPresent()) {
            return this.handleVersion(
                line,
                new com.auto1.pantera.pypi.NormalizedProjectName.Simple(
                    versioned.get()[0]
                ).value(),
                versioned.get()[1],
                user,
                ctx,
                headers
            );
        }
        // PEP 503 normalization (lowercase + collapse runs of [-_.] to single
        // '-'): the artifact-publish path stores release dates under the
        // canonical name (see ProxySlice's NormalizedProjectName.Simple uses),
        // so the cooldown lookup must use the same form. A request for
        // /pypi/Foo_Bar/json with raw name "Foo_Bar" otherwise misses the DB
        // row for "foo-bar" and the filter silently falls open ("0 blocked"),
        // leaking blocked versions to pip / Poetry clients.
        final String pkg = new com.auto1.pantera.pypi.NormalizedProjectName.Simple(
            this.detector.extractPackageName(path).orElseThrow(
                () -> new IllegalArgumentException("Not a /pypi/<name>/json path: " + path)
            )
        ).value();
        return this.fetchUpstream(line, headers)
            .thenCompose(resp -> {
                if (!resp.status().success()) {
                    return bodyBytes(resp.body()).thenApply(bytes ->
                        ResponseBuilder.from(resp.status())
                            .headers(resp.headers())
                            .body(bytes)
                            .build()
                    );
                }
                return bodyBytes(resp.body()).thenCompose(bytes ->
                    this.processUpstream(bytes, pkg, user, ctx)
                );
            });
    }

    /**
     * Serve {@code /pypi/<name>/<version>/json} from the JSON API upstream,
     * gated by the cooldown decision for that single version: a blocked
     * version answers 404 exactly like a version that does not exist, so
     * its metadata cannot leak while its files are held back.
     *
     * @param line Request line
     * @param pkg Normalized package name
     * @param version Requested version
     * @param user Authenticated user
     * @param ctx Audit context captured before any async hop
     * @param headers Request headers (trace.id for a 5xx cause record)
     * @return Future response
     */
    private CompletableFuture<Response> handleVersion(
        final RequestLine line, final String pkg, final String version,
        final String user, final AuditContext ctx, final Headers headers
    ) {
        return this.fetchUpstream(line, headers)
            .thenCompose(resp -> bodyBytes(resp.body()).thenCompose(bytes -> {
                if (!resp.status().success()) {
                    return CompletableFuture.completedFuture(
                        ResponseBuilder.from(resp.status())
                            .headers(resp.headers())
                            .body(bytes)
                            .build()
                    );
                }
                final AtomicBoolean unchecked = new AtomicBoolean();
                return this.isBlocked(
                    pkg, version, this.versionReleaseDate(bytes), user, unchecked, false
                ).thenApply(blocked -> this.versionResponse(
                    bytes, pkg, version, blocked, user, ctx, unchecked.get()
                ));
            }));
    }

    /**
     * Build the per-version response once the cooldown decision is known.
     *
     * @param bytes Upstream document
     * @param pkg Normalized package name
     * @param version Requested version
     * @param blocked Whether cooldown blocks the version
     * @param user Authenticated user
     * @param ctx Audit context
     * @return Response
     */
    @SuppressWarnings("PMD.ExcessiveParameterList")
    private Response versionResponse(
        final byte[] bytes, final String pkg, final String version,
        final boolean blocked, final String user, final AuditContext ctx,
        final boolean unchecked
    ) {
        final Response result;
        if (blocked) {
            AuditLogger.resolution(
                ctx, this.repoType, this.repoName, pkg, user, List.of(version)
            );
            EcsLogger.info("com.auto1.pantera.pypi")
                .message("/pypi/<pkg>/<ver>/json blocked by cooldown - returning 404")
                .eventCategory("web")
                .eventAction("json_filter")
                .eventOutcome("failure")
                .field("event.reason", "version_blocked")
                .field("repository.name", this.repoName)
                .field("package.name", pkg)
                .field("package.version", version)
                .field("log.source", "application")
                .log();
            result = ResponseBuilder.notFound()
                .header(
                    "X-Pantera-Cooldown",
                    unchecked ? CooldownVerdicts.UNAVAILABLE : "blocked"
                )
                .textBody(
                    "Version '" + version + "' of '" + pkg + "' is under cooldown."
                )
                .build();
        } else {
            AuditLogger.resolution(
                ctx, this.repoType, this.repoName, pkg, user, List.of()
            );
            result = ResponseBuilder.ok()
                .header("Content-Type", CONTENT_TYPE)
                .body(bytes)
                .build();
        }
        return result;
    }

    /**
     * Earliest upload time among the {@code urls} of a per-version JSON
     * document (the version's release date), or null when unknown or the
     * document does not parse.
     *
     * @param bytes Upstream document
     * @return Release date or null
     */
    private Instant versionReleaseDate(final byte[] bytes) {
        Instant earliest = null;
        try {
            final JsonNode urls = this.mapper.readTree(bytes).get("urls");
            if (urls != null && urls.isArray()) {
                for (final JsonNode file : urls) {
                    final Instant uploaded = parseUploadTime(file);
                    if (uploaded != null && (earliest == null || uploaded.isBefore(earliest))) {
                        earliest = uploaded;
                    }
                }
            }
        } catch (final java.io.IOException ex) {
            // EXPECTED: an unparseable upstream document has no release date;
            // cooldown then evaluates with an unknown date.
            earliest = null;
        }
        return earliest;
    }

    /**
     * Parse → evaluate → filter → serialise.
     */
    private CompletableFuture<Response> processUpstream(
        final byte[] upstreamBytes, final String pkg, final String user, final AuditContext ctx
    ) {
        final JsonNode root;
        try {
            root = this.mapper.readTree(upstreamBytes);
        } catch (final java.io.IOException ex) {
            // Malformed upstream JSON — pass through verbatim; clients
            // see exactly what upstream sent (no surprise transforms).
            AuditLogger.resolution(
                ctx, this.repoType, this.repoName, pkg, user, List.of()
            );
            return CompletableFuture.completedFuture(
                ResponseBuilder.ok()
                    .header("Content-Type", CONTENT_TYPE)
                    .body(upstreamBytes)
                    .build()
            );
        }
        final List<String> versions = extractReleaseKeys(root);
        if (versions.isEmpty()) {
            // No releases — pass through.
            AuditLogger.resolution(
                ctx, this.repoType, this.repoName, pkg, user, List.of()
            );
            return CompletableFuture.completedFuture(
                ResponseBuilder.ok()
                    .header("Content-Type", CONTENT_TYPE)
                    .body(upstreamBytes)
                    .build()
            );
        }
        final Map<String, Instant> releaseDates = extractReleaseDates(root);
        final AtomicBoolean unchecked = new AtomicBoolean();
        return this.blockedVersions(pkg, versions, releaseDates, user, unchecked).thenApply(blocked -> {
            final PypiJsonMetadataFilter.Result result =
                this.filter.filter(upstreamBytes, blocked);
            if (result instanceof PypiJsonMetadataFilter.Result.AllBlocked) {
                AuditLogger.resolution(
                    ctx, this.repoType, this.repoName, pkg, user, List.copyOf(blocked)
                );
                return this.allBlockedResponse(pkg, unchecked.get());
            }
            if (result instanceof PypiJsonMetadataFilter.Filtered filtered) {
                EcsLogger.info("com.auto1.pantera.pypi")
                    .message("/pypi/<pkg>/json filtered: removed cooldown-blocked versions"
                        + " (total=" + versions.size()
                        + ", blocked=" + blocked.size() + ")")
                    .eventCategory("web")
                    .eventAction("json_filter")
                    .eventOutcome("success")
                    .field("repository.name", this.repoName)
                    .field("package.name", pkg)
                    .field("log.source", "application")
                    .log();
                AuditLogger.resolution(
                    ctx, this.repoType, this.repoName, pkg, user, List.copyOf(blocked)
                );
                return ResponseBuilder.ok()
                    .header("Content-Type", CONTENT_TYPE)
                    .body(filtered.bytes())
                    .build();
            }
            // Passthrough: upstream shape we couldn't parse — forward
            // verbatim rather than break clients.
            final PypiJsonMetadataFilter.Passthrough through =
                (PypiJsonMetadataFilter.Passthrough) result;
            AuditLogger.resolution(
                ctx, this.repoType, this.repoName, pkg, user, List.of()
            );
            return ResponseBuilder.ok()
                .header("Content-Type", CONTENT_TYPE)
                .body(through.bytes())
                .build();
        });
    }

    /**
     * Emit 404 when every version is blocked. pip / poetry / pip-tools
     * all handle 404 on {@code /pypi/<pkg>/json} cleanly as "package
     * not found". Returning 200 with an empty {@code releases} object
     * is valid JSON but produces weirder secondary failures because
     * some tools treat it as "package exists but has zero releases" —
     * a distinct-and-confusing error class.
     */
    private Response allBlockedResponse(final String pkg, final boolean unchecked) {
        EcsLogger.info("com.auto1.pantera.pypi")
            .message("/pypi/<pkg>/json has no non-blocked versions — returning 404")
            .eventCategory("web")
            .eventAction("json_filter")
            .eventOutcome("failure")
            .field("event.reason", "all_versions_blocked")
            .field("repository.name", this.repoName)
            .field("package.name", pkg)
            .field("log.source", "application")
            .log();
        return ResponseBuilder.notFound()
            .header("X-Pantera-Cooldown", CooldownVerdicts.allHidden(unchecked))
            .textBody(
                "All versions of '" + pkg
                    + "' are under cooldown; no versions available."
            )
            .build();
    }

    /**
     * Extract version keys from {@code releases}. Empty list when the
     * upstream document lacks a parseable releases object — the caller
     * then passes the bytes through unchanged.
     */
    private static List<String> extractReleaseKeys(final JsonNode root) {
        if (root == null || !root.has("releases")) {
            return List.of();
        }
        final JsonNode releases = root.get("releases");
        if (releases == null || !releases.isObject()) {
            return List.of();
        }
        final List<String> out = new ArrayList<>();
        final Iterator<String> it = releases.fieldNames();
        while (it.hasNext()) {
            out.add(it.next());
        }
        return out;
    }

    /**
     * Extract a {@code version -> earliest upload time} map from the
     * PyPI JSON API document. Each {@code releases[version]} is an
     * array of file objects; each file carries either
     * {@code upload_time_iso_8601} (preferred — explicit UTC offset)
     * or {@code upload_time} (no offset, treated as UTC). The earliest
     * upload across all files for a version is "when this version first
     * appeared" — exactly what the cooldown gate evaluates.
     *
     * <p>Versions whose entries have no parseable timestamp are omitted;
     * the cooldown filter then treats them as release-date-unknown and
     * allows. Matches the npm/composer packument-inline semantics from
     * {@code dbdde1736}.</p>
     *
     * @param root Parsed PyPI JSON document
     * @return Immutable {@code version -> Instant} map (may be empty)
     */
    private static Map<String, Instant> extractReleaseDates(final JsonNode root) {
        if (root == null || !root.has("releases")) {
            return Map.of();
        }
        final JsonNode releases = root.get("releases");
        if (releases == null || !releases.isObject()) {
            return Map.of();
        }
        final Map<String, Instant> result = new HashMap<>();
        final Iterator<Map.Entry<String, JsonNode>> entries = releases.fields();
        while (entries.hasNext()) {
            final Map.Entry<String, JsonNode> entry = entries.next();
            final JsonNode files = entry.getValue();
            if (files == null || !files.isArray()) {
                continue;
            }
            Instant earliest = null;
            for (final JsonNode file : files) {
                final Instant uploaded = parseUploadTime(file);
                if (uploaded == null) {
                    continue;
                }
                if (earliest == null || uploaded.isBefore(earliest)) {
                    earliest = uploaded;
                }
            }
            if (earliest != null) {
                result.put(entry.getKey(), earliest);
            }
        }
        return Map.copyOf(result);
    }

    /**
     * Parse a single file entry's upload time. Prefers
     * {@code upload_time_iso_8601} (ISO 8601 with offset); falls back
     * to {@code upload_time} (no offset — treated as UTC).
     */
    private static Instant parseUploadTime(final JsonNode file) {
        if (file == null || !file.isObject()) {
            return null;
        }
        final JsonNode iso = file.get("upload_time_iso_8601");
        if (iso != null && iso.isTextual()) {
            final Instant parsed = tryParseInstant(iso.asText());
            if (parsed != null) {
                return parsed;
            }
        }
        final JsonNode plain = file.get("upload_time");
        if (plain != null && plain.isTextual()) {
            final String raw = plain.asText();
            // upload_time is documented without offset — treat as UTC.
            final Instant asUtc = tryParseInstant(raw + "Z");
            if (asUtc != null) {
                return asUtc;
            }
            return tryParseInstant(raw);
        }
        return null;
    }

    private static Instant tryParseInstant(final String value) {
        try {
            return OffsetDateTime.parse(value).toInstant();
        } catch (final DateTimeParseException ex) {
            return null;
        }
    }

    /**
     * Evaluate each candidate for cooldown in parallel; collect blocked
     * set. Uses {@code evaluateWithKnownDate} with release dates
     * extracted from {@code releases[ver][].upload_time_iso_8601} —
     * skips the inspector entirely (no DB or upstream lookup needed).
     * A version cooldown cannot check (no verdict, or a failed evaluation)
     * is judged by its release date alone ({@link CooldownVerdicts#listHides}).
     */
    private CompletableFuture<Set<String>> blockedVersions(
        final String pkg, final List<String> candidates,
        final Map<String, Instant> releaseDates, final String user,
        final AtomicBoolean unchecked
    ) {
        final List<CompletableFuture<Boolean>> futures =
            new ArrayList<>(candidates.size());
        for (final String version : candidates) {
            futures.add(
                this.isBlocked(pkg, version, releaseDates.get(version), user, unchecked, true)
            );
        }
        return CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]))
            .thenApply(ignored -> {
                final Set<String> blocked = new HashSet<>();
                for (int idx = 0; idx < candidates.size(); idx++) {
                    if (futures.get(idx).join()) {
                        blocked.add(candidates.get(idx));
                    }
                }
                return blocked;
            });
    }

    /**
     * Whether cooldown hides a version.
     *
     * @param listed True for a version of a list: one released before the
     *  window is shown without a lookup. A single version asked for by its
     *  own path is always evaluated.
     */
    private CompletableFuture<Boolean> isBlocked(
        final String pkg, final String version,
        final Instant releaseDate, final String user,
        final AtomicBoolean unchecked, final boolean listed
    ) {
        final CooldownRequest req = new CooldownRequest(
            this.repoType,
            this.repoName,
            pkg,
            version,
            user == null ? "pypi-json" : user,
            Instant.now()
        );
        if (listed && CooldownVerdicts.releasedBeforeWindow(
            this.cooldown, req, Optional.ofNullable(releaseDate)
        )) {
            // Released before the window: shown without a lookup.
            return CompletableFuture.completedFuture(false);
        }
        return this.cooldown.evaluateWithKnownDate(req, Optional.ofNullable(releaseDate))
            .exceptionally(err -> {
                EcsLogger.warn("com.auto1.pantera.pypi")
                    .message("Cooldown evaluation failed; the version is judged by its release date")
                    .eventCategory("database")
                    .eventAction("cooldown_evaluate")
                    .eventOutcome("failure")
                    .field("repository.name", this.repoName)
                    .field("package.name", pkg)
                    .field("package.version", version)
                    .error(err)
                    .field("log.source", "application")
                    .log();
                return CooldownResult.unchecked();
            })
            .thenCompose(
                result -> CooldownVerdicts.listHides(
                    this.cooldown, req, CooldownVerdicts.noted(result, unchecked),
                    () -> CompletableFuture.completedFuture(Optional.ofNullable(releaseDate))
                )
            );
    }

    /**
     * Drain a reactive-streams body to a byte array.
     */
    private static CompletableFuture<byte[]> bodyBytes(
        final org.reactivestreams.Publisher<ByteBuffer> body
    ) {
        return Flowable.fromPublisher(body)
            .reduce(new ByteArrayOutputStream(), (stream, buffer) -> {
                try {
                    stream.write(new Remaining(buffer).bytes());
                    return stream;
                } catch (final java.io.IOException error) {
                    throw new UncheckedIOException(error);
                }
            })
            .map(ByteArrayOutputStream::toByteArray)
            .onErrorReturnItem(new byte[0])
            .to(SingleInterop.get())
            .toCompletableFuture();
    }
}
