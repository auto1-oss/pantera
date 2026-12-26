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
package com.auto1.pantera.group;

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.asto.Key;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.LocalRefusal;
import com.auto1.pantera.http.PartialUpstreamFailure;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.UpstreamCircuitOpenException;
import com.auto1.pantera.http.RsStatus;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.cache.NegativeCache;
import com.auto1.pantera.http.cache.NegativeCacheKey;
import com.auto1.pantera.http.context.ContextualExecutor;
import com.auto1.pantera.http.fault.Fault;
import com.auto1.pantera.http.fault.FaultTranslator;
import com.auto1.pantera.http.fault.Result;
import com.auto1.pantera.http.headers.Header;
import com.auto1.pantera.http.log.AnswerReason;
import com.auto1.pantera.http.log.EcsLogger;
import com.auto1.pantera.http.log.RequestReasons;
import com.auto1.pantera.http.resilience.SingleFlight;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqMethod;
import com.auto1.pantera.http.slice.EcsLoggingSlice;
import com.auto1.pantera.http.slice.KeyFromPath;
import com.auto1.pantera.http.slice.MethodNotAllowedSlice;
import com.auto1.pantera.index.ArtifactIndex;
import com.auto1.pantera.index.IndexOutcome;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ForkJoinPool;
import java.util.function.Function;
import java.util.stream.Collectors;

import com.auto1.pantera.http.timeout.AutoBlockRegistry;

/**
 * Group resolution engine implementing the 5-path decision tree from
 * {@code docs/analysis/v2.2-target-architecture.md} section 2.
 *
 * <p>Canonical group-resolution layer (replaces the legacy GroupSlice,
 * removed in v2.2.0). Wires together:
 * <ul>
 *   <li>{@link Fault} + {@link Result} (WI-01) for typed error paths</li>
 *   <li>{@link FaultTranslator} (WI-01) as the single HTTP-status site</li>
 *   <li>{@link SingleFlight} (WI-05) for proxy fanout coalescing</li>
 *   <li>{@link IndexOutcome} for typed index results</li>
 *   <li>{@link NegativeCache} for 404 caching</li>
 * </ul>
 *
 * <h2>Decision tree</h2>
 * <pre>
 * 1. NegativeCache.isKnown404(groupScope, type, name, ver/file)
 *      hit  -> 404 [PATH A]
 *      miss -> step 1.5
 * 1.5 Sibling pin (name + version, never for metadata)
 *      pinned member serves -> 2xx/304/403 [PATH OK]
 *      otherwise -> drop the pin, step 2
 * 2. ArtifactIndex.locateByName(name)
 *      DBFailure/Timeout -> Fault.IndexUnavailable -> 500 [PATH B]
 *      Hit -> targeted storage read [step 3]
 *      Miss -> index-miss fanout [step 3']
 * 3. StorageRead -> 2xx [PATH OK]
 *      NotFound (TOCTOU) -> fall through to step 3'
 *      StorageFault -> Fault.StorageUnavailable -> 500 [PATH B]
 * 3'. Index-miss fanout: untried hosted members, then proxy members
 *      no members left -> cache negative + 404 [PATH A]
 *      first 2xx  -> stream + cancel + drain [PATH OK]
 *      all 404    -> cache negative + 404 [PATH A]
 *      any 5xx, no 2xx -> Fault.AllProxiesFailed [PATH B -> pass-through]
 * 4. FaultTranslator.translate(result, ctx) [single translation site]
 * </pre>
 *
 * <h2>Key behaviour characteristics</h2>
 * <ul>
 *   <li><b>TOCTOU fallthrough (A11 fix):</b> Index hit + targeted member 404
 *       falls through to proxy fanout instead of returning 500.</li>
 *   <li><b>AllProxiesFailed pass-through:</b> All proxy 5xx returns the best-ranked
 *       upstream response verbatim via {@link FaultTranslator}.</li>
 *   <li><b>Typed index errors:</b> DB error returns {@link Fault.IndexUnavailable}
 *       instead of silently falling through to full fanout.</li>
 * </ul>
 *
 * @since 2.2.0
 */
public final class GroupResolver implements Slice {

    /**
     * Per-coordinate sibling-member pin TTL. Long enough to cover the gap
     * between a Maven client's {@code .pom} fetch and the immediately-following
     * {@code .pom.sha1} / {@code .jar} fetch (typically &lt;1 s); short enough
     * that a member going offline isn't sticky.
     */
    private static final Duration MEMBER_PIN_TTL = Duration.ofSeconds(60);

    /**
     * Member-pin cache size. One entry per artifact name seen in the last
     * {@link #MEMBER_PIN_TTL}. ~50 bytes per entry → ~2.5 MB worst case.
     */
    private static final long MEMBER_PIN_MAX = 50_000L;

    /**
     * PyPI simple-index project page: {@code <prefix>/simple/<name>[/]}.
     */
    private static final java.util.regex.Pattern PYPI_SIMPLE_NAME =
        java.util.regex.Pattern.compile("^(.*/simple/)([^/]+)(/?)$");

    /**
     * PEP 503 name separators: runs of {@code - _ .} collapse to one hyphen.
     */
    private static final java.util.regex.Pattern PYPI_NAME_SEPARATORS =
        java.util.regex.Pattern.compile("[-_.]+");

    private final String group;
    private final List<MemberSlice> members;
    private final List<RoutingRule> routingRules;
    private final Optional<ArtifactIndex> artifactIndex;
    private final String repoType;
    private final NegativeCache negativeCache;
    private final SingleFlight<String, Void> inFlightFanouts;
    private final java.util.concurrent.Executor drainExecutor;

    /**
     * Per-coordinate sibling-member pin, keyed by artifact name + version.
     * When a request for version {@code V} of artifact {@code X} is served
     * successfully by member {@code M}, subsequent requests for any other
     * file of {@code X:V} within {@link #MEMBER_PIN_TTL} (absolute, not
     * renewed by pin-routed hits) are routed to {@code M} directly,
     * bypassing the index lookup and the fanout. This keeps
     * {@code .pom} and {@code .pom.sha1} fetches on the same upstream — the
     * race that produced the "Checksum validation failed" warnings when the
     * index was momentarily inconsistent with member-side cache state.
     */
    private final Cache<String, String> memberPin;

    /**
     * Full constructor.
     *
     * <p><b>Sequential-only fanout.</b> Members are tried in declared order;
     * the first 2xx wins; subsequent members are only consulted on 404 from
     * the previous one. There is no parallel mode. The YAML parser tolerates
     * an unrecognised {@code members_strategy} key for forward-compat with
     * pre-2.2.0 configs but the value is discarded silently.
     *
     * @param group Group repository name
     * @param members Flattened member slices with circuit breakers
     * @param routingRules Routing rules for path-based member selection
     * @param artifactIndex Optional artifact index for O(log n) lookups
     * @param repoType Repository type for name parsing
     * @param proxyMembers Names of proxy repository members
     * @param negativeCache Negative cache for 404 results
     * @param drainExecutor Per-repo drain executor from {@link com.auto1.pantera.http.resilience.RepoBulkhead}
     */
    public GroupResolver(
        final String group,
        final List<MemberSlice> members,
        final List<RoutingRule> routingRules,
        final Optional<ArtifactIndex> artifactIndex,
        final String repoType,
        final Set<String> proxyMembers, // NOPMD UnusedFormalParameter - public API; reserved (proxyMembers list now consulted via the buildMembers wiring path)
        final NegativeCache negativeCache,
        final java.util.concurrent.Executor drainExecutor
    ) {
        this.group = Objects.requireNonNull(group, "group");
        this.members = Objects.requireNonNull(members, "members");
        this.routingRules = routingRules != null ? routingRules : Collections.emptyList();
        this.artifactIndex = artifactIndex != null ? artifactIndex : Optional.empty();
        this.repoType = repoType != null ? repoType : "";
        this.negativeCache = Objects.requireNonNull(negativeCache, "negativeCache");
        this.drainExecutor = Objects.requireNonNull(drainExecutor, "drainExecutor");
        this.inFlightFanouts = new SingleFlight<>(
            Duration.ofMinutes(5),
            10_000,
            ContextualExecutor.contextualize(ForkJoinPool.commonPool())
        );
        this.memberPin = Caffeine.newBuilder()
            .maximumSize(MEMBER_PIN_MAX)
            .expireAfterWrite(MEMBER_PIN_TTL)
            .build();
    }

    /**
     * Wiring-site-friendly constructor.
     *
     * <p>Accepts member repository <em>names</em> and builds the
     * {@link MemberSlice} list inline via {@code resolver.slice(...)} so that
     * call-sites in {@code RepositorySlices} do not need to duplicate the
     * member-wrapping logic.  Delegates to the member-accepting constructor
     * above.
     *
     * <p>The {@code depth} parameter is accepted for API compatibility but
     * ignored (group nesting is resolved upstream).
     *
     * @param resolver Slice resolver/cache used to materialize member slices
     * @param group Group repository name
     * @param memberNames Member repository names (deduplicated, order preserved)
     * @param port Server port passed to the slice resolver
     * @param depth Nesting depth (accepted and ignored for API compat)
     * @param timeoutSeconds Timeout hint (unused here, preserved for API compat)
     * @param routingRules Routing rules for path-based member selection
     * @param artifactIndex Optional artifact index for O(log n) lookups
     * @param proxyMembers Names of proxy repository members
     * @param repoType Repository type for name parsing
     * @param negativeCache Pre-constructed negative cache
     * @param registrySupplier Function mapping member name to its shared
     *                         {@link AutoBlockRegistry} (may be {@code null})
     * @param repoDrainExecutor Per-repo drain executor
     */
    public GroupResolver(
        final SliceResolver resolver,
        final String group,
        final List<String> memberNames,
        final int port,
        final int depth, // NOPMD UnusedFormalParameter - public API; reserved for legacy depth-limited recursion (unused since v2.2.0 sequential-only fanout)
        final long timeoutSeconds, // NOPMD UnusedFormalParameter - public API; reserved for legacy timeout (unused since v2.2.0 sequential-only fanout)
        final List<RoutingRule> routingRules,
        final Optional<ArtifactIndex> artifactIndex,
        final Set<String> proxyMembers,
        final String repoType,
        final NegativeCache negativeCache,
        final Function<String, AutoBlockRegistry> registrySupplier,
        final java.util.concurrent.Executor repoDrainExecutor
    ) {
        this(
            group,
            buildMembers(resolver, memberNames, port, proxyMembers, registrySupplier),
            routingRules,
            artifactIndex,
            repoType,
            proxyMembers,
            negativeCache,
            repoDrainExecutor
        );
    }

    /**
     * Build the flattened {@link MemberSlice} list from member names:
     * deduplicate preserving order, then wrap each name with either the
     * shared-registry 4-arg {@link MemberSlice} constructor (when the supplier
     * returns non-null) or the 3-arg variant (when the supplier is null or
     * returns null).
     */
    private static List<MemberSlice> buildMembers(
        final SliceResolver resolver,
        final List<String> memberNames,
        final int port,
        final Set<String> proxyMembers,
        final Function<String, AutoBlockRegistry> registrySupplier
    ) {
        final Set<String> safeProxies = proxyMembers != null
            ? proxyMembers : Collections.emptySet();
        final Function<String, AutoBlockRegistry> supplier =
            registrySupplier != null ? registrySupplier : n -> null;
        final List<MemberSlice> out = new ArrayList<>();
        for (final String name : new LinkedHashSet<>(memberNames)) {
            final AutoBlockRegistry reg = supplier.apply(name);
            if (reg != null) {
                out.add(new MemberSlice(
                    name,
                    currentMemberSlice(resolver, name, port),
                    reg,
                    safeProxies.contains(name)
                ));
            } else {
                out.add(new MemberSlice(
                    name,
                    currentMemberSlice(resolver, name, port),
                    safeProxies.contains(name)
                ));
            }
        }
        return out;
    }

    /**
     * Member slice that resolves the member's CURRENT repository slice on
     * every request instead of capturing the one that existed when the
     * group was built. The resolver is a cache lookup, so this is cheap;
     * it makes a member's config change (a re-pointed upstream, a new
     * storage, a deleted repository) apply to every group that embeds the
     * member as soon as the member itself is invalidated, and it never
     * serves through a slice whose upstream client lease was released on
     * eviction.
     *
     * @param resolver Slice resolver
     * @param name Member repository name
     * @param port Server port
     * @return Delegating slice
     */
    private static Slice currentMemberSlice(
        final SliceResolver resolver, final String name, final int port
    ) {
        final Key key = new Key.From(name);
        return (line, headers, body) -> resolver.slice(key, port, 0)
            .response(line, headers, body);
    }

    /**
     * Group repository name.
     *
     * @return Group name
     */
    String groupName() {
        return this.group;
    }

    /**
     * Flattened members in declared order, sharing this resolver's
     * per-member breaker registries.
     *
     * @return Members
     */
    List<MemberSlice> members() {
        return this.members;
    }

    @Override
    public CompletableFuture<Response> response(
        final RequestLine original,
        final Headers headers,
        final Content body
    ) {
        final RequestLine line = this.normalizePypiProjectName(original);
        final String method = line.method().value();
        final String path = line.uri().getPath();

        final boolean isReadOperation = "GET".equals(method) || "HEAD".equals(method);
        final boolean isNpmAudit = "POST".equals(method) && path.contains("/-/npm/v1/security/");
        if (!isReadOperation && !isNpmAudit) {
            return new MethodNotAllowedSlice("GET, HEAD").response(line, headers, body);
        }

        // Reject Maven/Gradle version-range coordinates that leaked into the
        // artifact path (e.g. a misconfigured dependency requesting
        // `graphql-utils-[,7.2079-test-1).jar`). The range metacharacters
        // `[ ] ( )` never appear in a valid Maven/Gradle artifact path, but
        // GroupResolver is the shared response() for EVERY group type
        // (npm/gem/go/pypi/docker/file/php-group too) — a file-group upload
        // can legitimately be named "backup[v2].zip" or "summary(final).pdf".
        // Scope the guard to Maven/Gradle-shaped groups only, where these
        // characters are unambiguously a malformed version range. Forwarding
        // such a request makes upstreams 502 on the unescaped brackets, and
        // the walk would then recordFailure() against a HEALTHY member —
        // fabricated evidence that can trip its circuit breaker
        // (breaker-cascade). Answer 404 here, before any index lookup or
        // member is touched.
        final boolean isMavenShaped =
            "maven-group".equals(this.repoType) || "gradle-group".equals(this.repoType);
        if (isMavenShaped && containsVersionRangeSyntax(path)) {
            EcsLogger.debug("com.auto1.pantera.group")
                .message("Rejected malformed version-range artifact path, returning 404")
                .eventCategory("web")
                .eventAction("group_malformed_range_path")
                .field("repository.name", this.group)
                .field("url.path", path)
                .field("log.source", "application")
                .log();
            return CompletableFuture.completedFuture(
                ResponseBuilder.notFound().build()
            );
        }

        if (this.members.isEmpty()) {
            return CompletableFuture.completedFuture(
                ResponseBuilder.notFound().build()
            );
        }

        final long requestStartTime = System.currentTimeMillis();

        // Stream the winning member's response straight through to the client.
        // GET, HEAD and the npm-audit POST all relay the member body untouched,
        // never materialising it into a byte[]. Buffering here (the pre-2.2.9
        // requestDedup coalescer) read the whole artifact into heap before a
        // byte reached the client — a multi-hundred-MB Docker layer included —
        // causing memory pressure and upstream-stall 502s on large pulls.
        //
        // Its RCA-1 rationale (a concurrent burst of same-path GETs whose
        // member stream-throughs raced on the same cache file) is now handled
        // where the race actually is, not by serialising through a group-level
        // buffer: (a) the proxy member's own commit-spanning single-flight
        // (BaseCachedProxySlice#coalesceUpstream) collapses concurrent same-key
        // fills to a single upstream fetch and a single cache write, holding
        // followers until the commit is durable; (b) FileStorage renames the
        // cache file atomically. The Docker proxy never writes a cache at all
        // (ProxyBlob streams the upstream body straight through), so it had no
        // write to race in the first place.
        return resolve(line, headers, body, path)
            .whenComplete((resp, err) -> recordMetrics(resp, err, requestStartTime));
    }

    /**
     * PEP 503: rewrite {@code /simple/<name>/} to the normalised project
     * name for a pypi-group before the member walk. Hosted pypi members
     * answer a non-normalised name with a 301 whose Location is member-
     * relative (it cannot be relayed through the group), and the index is
     * keyed by the normalised name anyway, so the group resolves the
     * normalised page directly. Other group types are returned unchanged.
     *
     * @param line Incoming request line
     * @return Request line with a normalised project name
     */
    private RequestLine normalizePypiProjectName(final RequestLine line) {
        if (!"pypi-group".equals(this.repoType)) {
            return line;
        }
        final String raw = line.uri().getRawPath();
        final java.util.regex.Matcher matcher = PYPI_SIMPLE_NAME.matcher(raw);
        if (!matcher.matches()) {
            return line;
        }
        final String name = matcher.group(2);
        final String normalized = PYPI_NAME_SEPARATORS.matcher(name)
            .replaceAll("-").toLowerCase(java.util.Locale.ROOT);
        if (normalized.equals(name)) {
            return line;
        }
        final StringBuilder uri = new StringBuilder(matcher.group(1))
            .append(normalized).append(matcher.group(3));
        if (line.uri().getRawQuery() != null) {
            uri.append('?').append(line.uri().getRawQuery());
        }
        return new RequestLine(line.method().value(), uri.toString(), line.version());
    }

    /**
     * Whether {@code path} carries Maven version-range metacharacters
     * ({@code [ ] ( )}). Their presence means a version range (e.g.
     * {@code [,7.2079-test-1)}) leaked into the artifact coordinate — typically
     * from a misconfigured Gradle dependency — which is never a valid artifact
     * request. Such paths must not reach members: upstreams 502 on the
     * unescaped brackets and the walk would convict a healthy member.
     *
     * @param path Request path
     * @return {@code true} if any range metacharacter is present
     */
    /**
     * Whether a member answered with Pantera's own cooldown verdict. Such a
     * response is authoritative for the walk (the version is blocked, not
     * missing — a later member must not serve it) and must never be
     * negative-cached, whatever its status.
     *
     * @param resp Member response
     * @return True when the response carries the cooldown marker header
     */
    static boolean isCooldownVerdict(final Response resp) {
        return !resp.headers().values(
            com.auto1.pantera.cooldown.response.CooldownResponseFactory.HEADER
        ).isEmpty();
    }

    /**
     * Whether a member refused because its cooldown could not check the
     * version and the member does not hold it ({@code X-Pantera-Cooldown:
     * unavailable}). Not authoritative: a later member that holds the
     * version serves it; the refusal is the group's answer only when no
     * member serves. Never negative-cached (it carries the cooldown marker).
     *
     * @param resp Member response
     * @return True for such a refusal
     */
    static boolean isCooldownUnavailable(final Response resp) {
        return resp.headers().values(
            com.auto1.pantera.cooldown.response.CooldownResponseFactory.HEADER
        ).contains(com.auto1.pantera.cooldown.response.CooldownVerdicts.UNAVAILABLE);
    }

    private static boolean containsVersionRangeSyntax(final String path) {
        for (int idx = 0; idx < path.length(); idx++) {
            final char chr = path.charAt(idx);
            if (chr == '[' || chr == ']' || chr == '(' || chr == ')') {
                return true;
            }
        }
        return false;
    }

    /**
     * Core resolution logic implementing the 5-path decision tree.
     */
    private CompletableFuture<Response> resolve(
        final RequestLine line,
        final Headers headers,
        final Content body,
        final String path
    ) {
        // Phase 7.5 profiler: total resolve() wall — should track
        // pantera_group_resolution_duration_seconds_sum, but with
        // strictly-equal counts so per-phase ratios are honest.
        final long resolveStartNs = System.nanoTime();
        // ---- No index configured → full two-phase fanout ----
        if (this.artifactIndex.isEmpty()) {
            return fullTwoPhaseFanout(line, headers, body)
                .whenComplete((r, e) -> recordPhase("resolve_total", resolveStartNs));
        }

        final ArtifactIndex idx = this.artifactIndex.get(); // NOPMD CloseResource - ArtifactIndex is a long-lived shared service; lifecycle owned by RepositorySlices
        final Optional<String> parsedName = ArtifactNameParser.parse(this.repoType, path);
        if (parsedName.isEmpty()) {
            EcsLogger.debug("com.auto1.pantera.group")
                .message("Name unparseable, using full two-phase fanout")
                .eventCategory("web")
                .eventAction("group_direct_fanout")
                .field("url.path", path)
                .field("log.source", "application")
                .log();
            return fullTwoPhaseFanout(line, headers, body)
                .whenComplete((r, e) -> recordPhase("resolve_total", resolveStartNs));
        }

        final String artifactName = parsedName.get();

        // ---- STEP 1: Negative cache check ----
        // Best-effort version extraction from the URL so the admin UI has a
        // real Version column. Uses NegativeCacheKey.fromPath solely to parse
        // the path; we keep our own (ArtifactNameParser-derived) artifactName
        // to stay consistent with the index lookup format (and with the
        // name-based upload / DbConsumer invalidation).
        final long negCacheStartNs = System.nanoTime();
        final String parsedVersion = NegativeCacheKey
            .fromPath(this.group, this.repoType, path).artifactVersion();
        final NegativeCacheKey negCacheKey = new NegativeCacheKey(
            this.group, this.repoType, artifactName,
            negativeCacheVersion(parsedVersion, path)
        );
        final String pinKey = pinKey(artifactName, parsedVersion);
        final boolean known404 = this.negativeCache.isKnown404(negCacheKey);
        recordPhase("negative_cache_check", negCacheStartNs);
        if (known404) {
            EcsLogger.debug("com.auto1.pantera.group")
                .message("Negative cache hit, returning 404 without DB query")
                .eventCategory("database")
                .eventAction("group_negative_cache_hit")
                .field("url.path", path)
                .field("log.source", "application")
                .log();
            RequestReasons.instance().note(headers, RequestReasons.NEGATIVE_CACHE);
            recordPhase("resolve_total", resolveStartNs);
            return CompletableFuture.completedFuture(ResponseBuilder.notFound().build());
        }

        // ---- STEP 1.5: Sibling-member pin ----
        // If this same artifact VERSION was served successfully within the
        // last MEMBER_PIN_TTL, route directly to that member. This eliminates
        // the window where a .pom resolves to member A (via fanout) and the
        // immediately-following .pom.sha1 — fetched before the index has
        // caught up — resolves to a different member, producing a body /
        // sidecar pair from two different upstreams. The pin is scoped to
        // (name, version): a module-wide pin routed every local version of a
        // Go module (or a PyPI / npm index page) to the proxy that served an
        // unrelated upstream version. Version-less (metadata / index)
        // requests are never pinned. A pinned member that cannot serve the
        // file drops the pin and falls back to the full declared-order
        // resolution below.
        final String pinnedRepo = pinKey == null ? null : this.memberPin.getIfPresent(pinKey);
        final Optional<MemberSlice> pinned = pinnedRepo == null ? Optional.empty()
            : this.members.stream().filter(m -> m.name().equals(pinnedRepo)).findFirst();
        if (pinned.isPresent() && pinned.get().isCircuitOpen()) {
            // The pinned read bypasses open-circuit gating, so a pin must
            // never route to a member whose group breaker is open: drop it
            // and let the walk skip the member / probe its warm cache.
            this.memberPin.invalidate(pinKey);
        } else if (pinned.isPresent()) {
            return pinnedRead(
                pinned.get(), idx, line, headers, body, artifactName, negCacheKey, pinKey
            ).whenComplete((r, e) -> recordPhase("resolve_total", resolveStartNs));
        }
        return indexLookup(idx, line, headers, body, artifactName, negCacheKey, pinKey, Set.of())
            .whenComplete((r, e) -> recordPhase("resolve_total", resolveStartNs));
    }

    /**
     * STEP 2: query the index and branch on its outcome.
     */
    private CompletableFuture<Response> indexLookup(
        final ArtifactIndex idx,
        final RequestLine line,
        final Headers headers,
        final Content body,
        final String artifactName,
        final NegativeCacheKey negCacheKey,
        final String pinKey,
        final Set<String> excluded
    ) {
        // Phase 7.5 profiler: time the index lookup itself, separate from
        // the downstream targeted/fanout work. Recorded both on success
        // and on failure paths so the sum / count metric is honest.
        final long indexStartNs = System.nanoTime();
        return idx.locateByName(artifactName)
            .thenApply(IndexOutcome::fromLegacy)
            .exceptionally(ex -> new IndexOutcome.DBFailure(ex, "locateByName:" + artifactName))
            .thenCompose(outcome -> {
                recordPhase("index_lookup", indexStartNs);
                return handleIndexOutcome(
                    outcome, line, headers, body, line.uri().getPath(),
                    artifactName, negCacheKey, pinKey, excluded
                );
            });
    }

    /**
     * STEP 1.5 read: route to the pinned member. A pin-routed hit does NOT
     * renew the pin (its TTL is absolute from the resolution that created
     * it), so a busy coordinate cannot stay pinned forever.
     *
     * <p>Any non-authoritative answer drops the pin and continues the normal
     * resolution (index lookup, targeted read, index-miss fanout) with the
     * pinned member EXCLUDED: it is asked once per request, records at most
     * one breaker failure, and the other members still get their turn. A
     * 404 keeps the negative-cache key (the pinned member's absence is
     * authoritative); a failure, a circuit-open skip or an unverified 404
     * disables the negative-cache write. The pinned outcome is folded into
     * the continuation's terminal the way the sequential walk folds it.
     */
    private CompletableFuture<Response> pinnedRead(
        final MemberSlice pinned,
        final ArtifactIndex idx,
        final RequestLine line,
        final Headers headers,
        final Content body,
        final String artifactName,
        final NegativeCacheKey negCacheKey,
        final String pinKey
    ) {
        EcsLogger.debug("com.auto1.pantera.group")
            .message("Sibling-pin hit: routing " + pinKey + " to " + pinned.name())
            .eventCategory("web")
            .eventAction("group_sibling_pin_hit")
            .field("url.path", line.uri().getPath())
            .field("repository.name", pinned.name())
            .field("log.source", "application")
            .log();
        return body.asBytesFuture().thenCompose(bytes ->
            querySequentially(
                List.of(pinned), line, headers, new Content.From(bytes), true, null,
                new WalkState(true)
            ).thenCompose(resp -> {
                if (isAuthoritative(resp)) {
                    return CompletableFuture.completedFuture(resp);
                }
                this.memberPin.invalidate(pinKey);
                if (GroupResolver.isCooldownUnavailable(resp)) {
                    // The pinned member cannot check cooldown for a version
                    // it no longer holds: another member may serve it; its
                    // refusal is the answer only when none does.
                    return indexLookup(
                        idx, line, headers, new Content.From(bytes), artifactName, null,
                        pinKey, Set.of(pinned.name())
                    ).thenApply(
                        next -> {
                            final Response answer;
                            if (isAuthoritative(next)) {
                                drainBody(resp.body());
                                answer = next;
                            } else {
                                drainBody(next.body());
                                answer = resp;
                            }
                            return answer;
                        }
                    );
                }
                drainBody(resp.body());
                final PinnedMiss miss = PinnedMiss.of(resp);
                this.logPinDropped(pinned, line, headers, pinKey, resp.status(), miss);
                return indexLookup(
                    idx, line, headers, new Content.From(bytes), artifactName,
                    miss == PinnedMiss.NOT_FOUND ? negCacheKey : null, pinKey,
                    Set.of(pinned.name())
                ).thenApply(next -> this.afterPinnedMiss(
                    pinned, line, headers, miss, resp, next
                ));
            })
        );
    }

    /**
     * Log a dropped sibling pin: DEBUG for a 404 (normal fallthrough), WARN
     * for a failure or a circuit-open skip (a state transition an operator
     * needs to see).
     */
    private void logPinDropped(
        final MemberSlice pinned,
        final RequestLine line,
        final Headers headers,
        final String pinKey,
        final RsStatus status,
        final PinnedMiss miss
    ) {
        final String message = "Pinned member " + pinned.name() + " could not serve "
            + pinKey + " (status " + status.code()
            + "); pin dropped, resolving the remaining members in declared order";
        if (miss == PinnedMiss.NOT_FOUND || miss == PinnedMiss.UNVERIFIED) {
            EcsLogger.debug("com.auto1.pantera.group")
                .message(message)
                .eventCategory("web")
                .eventAction("group_sibling_pin_miss")
                .field("repository.name", this.group)
                .field("url.path", line.uri().getPath())
                .field("http.response.status_code", status.code())
                .field("log.source", "application")
                .log();
        } else {
            EcsLogger.warn("com.auto1.pantera.group")
                .message(message)
                .eventCategory("web")
                .eventAction("group_sibling_pin_failed")
                .eventOutcome("failure")
                .field("event.reason", GroupResolver.memberReason(status, miss))
                .field("repository.name", this.group)
                .field("url.path", line.uri().getPath())
                .field("http.response.status_code", status.code())
                .requestContext(headers)
                .field("log.source", "application")
                .log();
        }
    }

    /**
     * Fold the pinned member's outcome into the continuation's answer, with
     * the sequential walk's precedence: an authoritative answer wins; then a
     * genuine failure (502 / storage fault); then a circuit-open skip (503 +
     * Retry-After); then 404. A pinned proxy that failed or was skipped does
     * not turn the 404 of the remaining members into a 5xx: the 404 is
     * relayed, marked so it is not remembered.
     */
    private Response afterPinnedMiss(
        final MemberSlice pinned,
        final RequestLine line,
        final Headers headers,
        final PinnedMiss miss,
        final Response pinnedAnswer,
        final Response next
    ) {
        final long retryAfter = parseRetryAfterSeconds(pinnedAnswer);
        if (isAuthoritative(next)
            || miss == PinnedMiss.NOT_FOUND || miss == PinnedMiss.UNVERIFIED) {
            return next;
        }
        final boolean nextFailed = next.status().serverError()
            && !new LocalRefusal(next).present();
        if (nextFailed || miss == PinnedMiss.SKIPPED && next.status().serverError()) {
            return next;
        }
        if (pinned.isProxy() && this.members.size() > 1
            && next.status() == RsStatus.NOT_FOUND && !new LocalRefusal(pinnedAnswer).bulkhead()) {
            // The pinned proxy could not answer and the other members do not
            // have the file: the same 404 nobody remembers as at the end of
            // a walk. A group of that one proxy keeps its 5xx — nobody said
            // "not found".
            if (miss == PinnedMiss.SKIPPED) {
                RequestReasons.instance().note(headers, RequestReasons.CIRCUIT_OPEN);
            }
            return new Response(
                next.status(),
                next.headers().copy().add(new Header(NegativeCache.SKIP_HEADER, "true")),
                next.body()
            );
        }
        drainBody(next.body());
        if (miss == PinnedMiss.SKIPPED) {
            final WalkState walk = new WalkState();
            walk.skippedOpen.set(true);
            walk.noteRetryAfter(retryAfter);
            return this.circuitSkippedTerminal(walk, line, headers);
        }
        final Fault fault;
        if (pinned.isProxy()) {
            fault = new Fault.AllProxiesFailed(
                this.group, java.util.List.of(), java.util.Optional.empty()
            );
        } else {
            fault = new Fault.StorageUnavailable(null, line.uri().getPath());
        }
        return FaultTranslator.translate(fault, null);
    }

    /**
     * {@code event.reason} of a dropped pin that is logged as a failure.
     */
    private static String memberReason(final RsStatus status, final PinnedMiss miss) {
        if (miss == PinnedMiss.SKIPPED) {
            return "circuit_open";
        }
        return "member_status_" + status.code();
    }

    /**
     * Non-authoritative outcome of a single-member pinned read.
     */
    private enum PinnedMiss {
        /** Authoritative 404. */
        NOT_FOUND,
        /** 404 marked non-authoritative (laundered throttle, redirect). */
        UNVERIFIED,
        /** Skipped: the member's upstream circuit is open (marked 503). */
        SKIPPED,
        /** Genuine failure (5xx, other 4xx, exception). */
        FAILED;

        static PinnedMiss of(final Response resp) {
            final PinnedMiss miss;
            if (resp.status() == RsStatus.NOT_FOUND) {
                if (resp.headers().values(NegativeCache.SKIP_HEADER).isEmpty()) {
                    miss = NOT_FOUND;
                } else {
                    miss = UNVERIFIED;
                }
            } else if (!new LocalRefusal(resp).present()) {
                miss = FAILED;
            } else {
                miss = SKIPPED;
            }
            return miss;
        }
    }

    /**
     * Whether a member response is an authoritative answer that ends a walk:
     * 2xx, 304, 403 or a cooldown verdict.
     */
    private static boolean isAuthoritative(final Response resp) {
        final RsStatus status = resp.status();
        return !GroupResolver.isCooldownUnavailable(resp)
            && (status.success()
                || status == RsStatus.NOT_MODIFIED
                || status == RsStatus.FORBIDDEN
                || GroupResolver.isCooldownVerdict(resp));
    }

    /**
     * Version component of the group negative-cache key. The file name is
     * part of it: a 404 for one file of a version (a missing
     * {@code -sources.jar}, a {@code .module}) must never hide the other
     * files of the same version. Version-less (metadata) requests keep an
     * empty version, which {@link NegativeCache#cacheNotFound} never caches.
     *
     * @param parsedVersion Version parsed from the path, may be empty
     * @param path Request path
     * @return {@code "<version>/<file>"}, or empty for version-less paths
     */
    static String negativeCacheVersion(final String parsedVersion, final String path) {
        return NegativeCacheKey.fileVersion(parsedVersion, path);
    }

    /**
     * Sibling-pin key: artifact name plus version, or {@code null} for a
     * version-less (metadata / index) request, which is never pinned.
     */
    private static String pinKey(final String artifactName, final String parsedVersion) {
        if (parsedVersion.isEmpty()) {
            return null;
        }
        return artifactName + "@" + parsedVersion;
    }

    /**
     * Phase 7.5 profiler helper — record a phase end-time delta against
     * {@link com.auto1.pantera.metrics.MicrometerMetrics#recordHandlerPhaseDuration}.
     * Cheap when metrics are not initialized (single static volatile read).
     *
     * @param phase   phase name tag (e.g. {@code "index_lookup"})
     * @param startNs nanoTime captured at phase start
     */
    private void recordPhase(final String phase, final long startNs) {
        if (com.auto1.pantera.metrics.MicrometerMetrics.isInitialized()) {
            com.auto1.pantera.metrics.MicrometerMetrics.getInstance()
                .recordHandlerPhaseDuration(this.group, phase, System.nanoTime() - startNs);
        }
    }

    /**
     * Branch on the index outcome.
     */
    private CompletableFuture<Response> handleIndexOutcome(
        final IndexOutcome outcome,
        final RequestLine line,
        final Headers headers,
        final Content body,
        final String path,
        final String artifactName,
        final NegativeCacheKey negCacheKey,
        final String pinKey,
        final Set<String> excluded
    ) {
        return switch (outcome) { // NOPMD SwitchDensity - exhaustive IndexOutcome sealed-type dispatch; per-branch logging required
            case IndexOutcome.Hit hit -> targetedLocalRead(
                hit.repos(), line, headers, body, path, artifactName, negCacheKey, pinKey,
                excluded
            );
            case IndexOutcome.Miss miss -> indexMissFanout(
                line, headers, body, artifactName, negCacheKey, pinKey, excluded, excluded
            );
            case IndexOutcome.Timeout t -> {
                final EcsLogger log = EcsLogger.warn("com.auto1.pantera.group")
                    .message("Index query timed out, returning 500")
                    .eventCategory("database")
                    .eventAction("group_index_timeout")
                    .eventOutcome("failure")
                    .field("event.reason", "index_timeout")
                    .field("repository.name", this.group)
                    .field("url.path", path)
                    .field("http.response.status_code", RsStatus.INTERNAL_ERROR.code())
                    .requestContext(headers)
                    .field("log.source", "application");
                if (t.cause() != null) {
                    log.error(t.cause());
                }
                log.log();
                yield CompletableFuture.completedFuture(
                    FaultTranslator.translate(
                        new Fault.IndexUnavailable(t.cause(), "locateByName:" + artifactName),
                        null
                    )
                );
            }
            case IndexOutcome.DBFailure db -> {
                final EcsLogger log = EcsLogger.warn("com.auto1.pantera.group")
                    .message("Index DB error, returning 500")
                    .eventCategory("database")
                    .eventAction("group_index_error")
                    .eventOutcome("failure")
                    .field("event.reason", "index_unavailable")
                    .field("repository.name", this.group)
                    .field("url.path", path)
                    .field("http.response.status_code", RsStatus.INTERNAL_ERROR.code())
                    .requestContext(headers)
                    .field("log.source", "application");
                if (db.cause() != null) {
                    log.error(db.cause());
                }
                log.log();
                yield CompletableFuture.completedFuture(
                    FaultTranslator.translate(
                        new Fault.IndexUnavailable(db.cause(), db.query()),
                        null
                    )
                );
            }
        };
    }

    /**
     * STEP 3: Index hit -- targeted local read.
     *
     * <p>On 404 from the targeted member (TOCTOU drift, A11 fix), falls through
     * to proxy fanout instead of returning 500 -- this is the key behaviour
     * change from the old GroupSlice.
     *
     * <p>The index matches by artifact name, without the version. For a
     * hosted member that is authoritative enough: it is asked, and its
     * answer counts. For a proxy member it is only a hint: the proxy is
     * asked for its cache alone ({@code X-Pantera-Cache-Only}), a cached
     * file is served, and anything else falls through to the walk over the
     * members in their order. Asking the named proxy as an ordinary request
     * made it the group's answer for versions it does not hold: its cooldown
     * verdict, or the open circuit of its upstream, where an earlier member
     * serves the file, and a 5xx for a file that exists nowhere.
     */
    private CompletableFuture<Response> targetedLocalRead(
        final List<String> repos,
        final RequestLine line,
        final Headers headers,
        final Content body,
        final String path,
        final String artifactName,
        final NegativeCacheKey negCacheKey,
        final String pinKey,
        final Set<String> excluded
    ) {
        // Phase 7.5 profiler: time the targeted local-read path end-to-end
        // including the (possible) TOCTOU fallthrough into proxy fanout.
        final long phaseStartNs = System.nanoTime();
        return targetedLocalReadInternal(
            repos, line, headers, body, path, artifactName, negCacheKey, pinKey, excluded
        ).whenComplete((r, e) -> recordPhase("targeted_local_read", phaseStartNs));
    }

    private CompletableFuture<Response> targetedLocalReadInternal(
        final List<String> repos,
        final RequestLine line,
        final Headers headers,
        final Content body,
        final String path,
        final String artifactName,
        final NegativeCacheKey negCacheKey,
        final String pinKey,
        final Set<String> excluded
    ) {
        final Set<String> wanted = new HashSet<>(repos);
        final List<MemberSlice> targeted = this.members.stream()
            .filter(m -> wanted.contains(m.name()) && !excluded.contains(m.name()))
            .toList();
        if (targeted.isEmpty() && !excluded.isEmpty()) {
            // Every member the index names was already asked for this request
            // (a failed sibling pin): walk the remaining members instead.
            return indexMissFanout(
                line, headers, body, artifactName, negCacheKey, pinKey, excluded, excluded
            );
        }
        if (targeted.isEmpty()) {
            EcsLogger.debug("com.auto1.pantera.group")
                .message("Index hit references repo not in flattened member list, "
                    + "falling through to full fanout")
                .eventCategory("web")
                .eventAction("group_index_orphan")
                .field("url.path", path)
                .field("log.source", "application")
                .log();
            return fullTwoPhaseFanout(line, headers, body);
        }
        EcsLogger.debug("com.auto1.pantera.group")
            .message("Index hit via name: targeting " + targeted.size() + " member(s)")
            .eventCategory("web")
            .eventAction("group_index_hit")
            .field("url.path", path)
            .field("log.source", "application")
            .log();

        // Sequential-only fanout (v2.2.0). Walk targeted members in declared
        // order. The TOCTOU postprocessing below only inspects the response
        // status, so we plug the sequential result into the same .thenCompose
        // chain. isTargetedLocalRead=true bypasses open-circuit gating because
        // index-hit reads are authoritative on hosted state — a tripped
        // breaker against the hosted member would otherwise mask the
        // index-vs-storage drift behind a fanout.
        // Hosted members that say "not found" here are not asked again. A
        // proxy was only asked for its cache: the walk that follows a miss
        // asks it in its place, as it asks every member.
        final Set<String> tried = new HashSet<>(excluded);
        targeted.stream().filter(m -> !m.isProxy()).forEach(m -> tried.add(m.name()));
        final WalkState walk = new WalkState();
        return querySequentially(targeted, line, headers, body, true, pinKey, walk)
            .thenCompose(resp -> {
                if (isAuthoritative(resp)) {
                    return CompletableFuture.completedFuture(resp);
                }
                if (resp.status() == RsStatus.NOT_FOUND) {
                    EcsLogger.debug("com.auto1.pantera.group")
                        .message("TOCTOU drift (sequential): index hit but no "
                            + "member returned bytes, falling through to the "
                            + "remaining hosted members and the proxy fanout")
                        .eventCategory("web")
                        .eventAction("group_toctou_fallthrough")
                        .field("url.path", line.uri().getPath())
                        .field("log.source", "application")
                        .log();
                    drainBody(resp.body());
                    // A non-authoritative targeted 404 (laundered throttle,
                    // member redirect) must not let the fallthrough cache a
                    // negative result: null disables the cache write.
                    final boolean unverified = !resp.headers()
                        .values(NegativeCache.SKIP_HEADER).isEmpty();
                    return indexMissFanout(
                        line, headers, body, artifactName,
                        unverified ? null : negCacheKey, pinKey, tried, excluded
                    );
                }
                if (resp.status().serverError()) {
                    return CompletableFuture.completedFuture(
                        this.targetedReadFailure(resp, walk, line, headers)
                    );
                }
                return CompletableFuture.completedFuture(resp);
            });
    }

    /**
     * Answer for an index-hit read whose members could not serve the file.
     * An open upstream circuit relays the walk's 503 + Retry-After + marker
     * (temporarily unavailable, never a storage fault); a hosted member's
     * failure is a storage fault (500); a proxy member's failure is an
     * upstream fault (502 {@code proxies-failed}).
     *
     * @param resp Walk terminal (5xx)
     * @param walk Walk state of the targeted read
     * @param line Request line
     * @return Response
     */
    private Response targetedReadFailure(
        final Response resp, final WalkState walk, final RequestLine line,
        final Headers headers
    ) {
        if (new LocalRefusal(resp).present()) {
            return resp;
        }
        drainBody(resp.body());
        final Fault fault;
        final String answer;
        if (walk.hostedFailed.get()) {
            fault = new Fault.StorageUnavailable(null, line.uri().getPath());
            answer = "500 storage-unavailable";
        } else {
            fault = new Fault.AllProxiesFailed(
                this.group, java.util.List.of(), java.util.Optional.empty()
            );
            answer = "502 proxies-failed";
        }
        EcsLogger.warn("com.auto1.pantera.group")
            .message("Index-hit member(s) failed with status "
                + resp.status().code() + "; answering " + answer)
            .eventCategory("web")
            .eventAction("group_targeted_read_failed")
            .eventOutcome("failure")
            .field("event.reason", "member_status_" + resp.status().code())
            .field("repository.name", this.group)
            .field("url.path", line.uri().getPath())
            .field("http.response.status_code", resp.status().code())
            .requestContext(headers)
            .field("log.source", "application")
            .log();
        return FaultTranslator.translate(fault, null);
    }

    /**
     * STEP 3': index-miss fanout.
     *
     * <p>Called when:
     * <ul>
     *   <li>Index returns Miss (artifact not in any indexed repo)</li>
     *   <li>Index hit but the targeted members 404 (TOCTOU drift)</li>
     * </ul>
     *
     * <p>Walks the hosted members that were not already tried (declared
     * order), then the proxy members (declared order). Hosted members are
     * probed because the index is written asynchronously by
     * {@code DbConsumer}: a freshly-uploaded artifact is served by its
     * hosted member before its index row lands, and skipping hosted members
     * here made the group answer 404 (and negative-cache it) for that
     * window. Hosted reads are local storage lookups, so the probe is cheap.
     */
    private CompletableFuture<Response> indexMissFanout(
        final RequestLine line,
        final Headers headers,
        final Content body,
        final String artifactName,
        final NegativeCacheKey negCacheKey,
        final String pinKey,
        final Set<String> tried,
        final Set<String> excluded
    ) {
        final long phaseStartNs = System.nanoTime();
        return indexMissFanoutInternal(
            line, headers, body, artifactName, negCacheKey, pinKey, tried, excluded
        ).whenComplete((r, e) -> recordPhase("proxy_only_fanout", phaseStartNs));
    }

    private CompletableFuture<Response> indexMissFanoutInternal(
        final RequestLine line,
        final Headers headers,
        final Content body,
        final String artifactName,
        final NegativeCacheKey negCacheKey,
        final String pinKey,
        final Set<String> tried,
        final Set<String> excluded
    ) {
        final List<MemberSlice> fanoutMembers = new ArrayList<>();
        this.members.stream()
            .filter(m -> !m.isProxy() && !tried.contains(m.name()))
            .forEach(fanoutMembers::add);
        this.members.stream()
            .filter(m -> m.isProxy() && !excluded.contains(m.name()))
            .forEach(fanoutMembers::add);
        if (fanoutMembers.isEmpty()) {
            // WS8 Bug 2: a HEAD probe (proxy, scanner, health check, or a
            // client's routine existence check) hitting an index-miss dead
            // end must not poison the negative cache for a following real
            // GET -- mirrors the HEAD guard in
            // CachedNpmProxySlice#doFetch. Only a GET's 404 is trusted.
            if (line.method() == RqMethod.HEAD || negCacheKey == null) {
                EcsLogger.debug("com.auto1.pantera.group")
                    .message("No members left to query on a HEAD probe or after a "
                        + "non-authoritative member answer; not negative-caching")
                    .eventCategory("web")
                    .eventAction("group_negative_cache_skip_head")
                    .field("url.path", line.uri().getPath())
                    .field("log.source", "application")
                    .log();
            } else {
                this.negativeCache.cacheNotFound(negCacheKey);
                EcsLogger.debug("com.auto1.pantera.group")
                    .message("No members left to query, caching 404 and returning")
                    .eventCategory("web")
                    .eventAction("group_index_miss")
                    .field("url.path", line.uri().getPath())
                    .field("log.source", "application")
                    .log();
            }
            return CompletableFuture.completedFuture(ResponseBuilder.notFound().build());
        }

        // Request coalescing via SingleFlight
        final String dedupKey = this.group + ":" + artifactName;
        final boolean[] isLeader = {false};
        final CompletableFuture<Void> leaderGate = new CompletableFuture<>();
        final CompletableFuture<Void> gate = this.inFlightFanouts.load(
            dedupKey,
            () -> {
                isLeader[0] = true;
                return leaderGate;
            }
        );
        if (isLeader[0]) {
            EcsLogger.debug("com.auto1.pantera.group")
                .message("Index miss: fanning out to "
                    + fanoutMembers.size() + " member(s), hosted first")
                .eventCategory("network")
                .eventAction("group_index_miss")
                .field("url.path", line.uri().getPath())
                .field("log.source", "application")
                .log();
            return executeProxyFanout(fanoutMembers, line, headers, body, pinKey, negCacheKey)
                .whenComplete((resp, err) -> leaderGate.complete(null));
        }
        EcsLogger.debug("com.auto1.pantera.group")
            .message("Coalescing with in-flight fanout for " + artifactName)
            .eventCategory("web")
            .eventAction("group_fanout_coalesce")
            .field("log.source", "application")
            .log();
        return gate.exceptionally(err -> null)
            .thenCompose(ignored -> indexMissFanout(
                line, headers, body, artifactName, negCacheKey, pinKey, tried, excluded
            ));
    }

    /**
     * Execute the proxy fanout, returning the result with Fault-typed errors.
     */
    private CompletableFuture<Response> executeProxyFanout(
        final List<MemberSlice> fanoutMembers,
        final RequestLine line,
        final Headers headers,
        final Content body,
        final String pinKey,
        final NegativeCacheKey negCacheKey
    ) {
        // Sequential-only fanout (v2.2.0). The previous parallel branch and
        // its outcome-aggregation helpers (handleProxyMemberResponse,
        // handleProxyMemberFailure, completeProxyIfAllExhausted) are removed;
        // querySequentially walks members in declared order and FaultTranslator
        // is invoked here on a 5xx terminal to preserve the X-Pantera-Fault
        // header behaviour of the legacy parallel path.
        return querySequentially(fanoutMembers, line, headers, body, false, pinKey)
            .thenApply(resp -> {
                if (new LocalRefusal(resp).present()) {
                    // Circuit-skip terminal (503 + Retry-After + marker) or a
                    // member's marked fast-fail: pass through verbatim. It is
                    // neither an AllProxiesFailed fault (nothing actually
                    // failed) nor a 404 (nothing said "does not exist"), so
                    // no fault translation and no negative-cache write.
                    return resp;
                }
                if (resp.status().serverError()) {
                    // Sequential walk reached terminal 5xx: any member 5xx in
                    // the walk -> AllProxiesFailed wrapped through
                    // FaultTranslator. querySequentially does not carry per-
                    // member outcomes through; pass an empty outcomes list so
                    // FaultTranslator picks no winning failure (the synthesized
                    // 502 response stays as the body).
                    final Fault.AllProxiesFailed fault = new Fault.AllProxiesFailed(
                        this.group, java.util.List.of(), java.util.Optional.empty()
                    );
                    return FaultTranslator.translate(fault, null);
                }
                if (GroupResolver.isCooldownVerdict(resp)) {
                    // A member's cooldown answer (e.g. a PyPI all-versions-
                    // blocked 404, a Docker blocked-tag MANIFEST_UNKNOWN) is
                    // authoritative and temporary: relay it, never negative-
                    // cache it, or it would outlive the unblock / expiry.
                    return resp;
                }
                if (resp.status() == RsStatus.NOT_FOUND) {
                    // Fix 2: a member may launder a non-authoritative upstream
                    // 4xx (rate-limit / 403 / 429 / 410) into a 404 to satisfy
                    // the multi-remote race contract, marking it with
                    // NegativeCache.SKIP_HEADER. Do NOT negative-cache such a
                    // 404 — the artifact may exist and the upstream was merely
                    // throttling; caching it would produce a long-lived false
                    // 404. Still return the 404 to the client.
                    final boolean unverified = !resp.headers().values(
                        com.auto1.pantera.http.cache.NegativeCache.SKIP_HEADER).isEmpty();
                    // WS8 Bug 2: a HEAD probe reaching an authoritative
                    // all-members-404 must not poison the cache for a
                    // following real GET -- same rationale as the
                    // fanoutMembers.isEmpty() branch above and
                    // CachedNpmProxySlice#doFetch's HEAD guard.
                    if (unverified || negCacheKey == null) {
                        EcsLogger.debug("com.auto1.pantera.group")
                            .message("Member 404 marked non-authoritative "
                                + "(upstream throttle or redirect); not negative-caching")
                            .eventCategory("database")
                            .eventAction("group_negative_cache_skip_unverified")
                            .field("log.source", "application")
                            .log();
                    } else if (line.method() == RqMethod.HEAD) {
                        EcsLogger.debug("com.auto1.pantera.group")
                            .message("All proxies returned 404 on a HEAD probe; "
                                + "not negative-caching")
                            .eventCategory("database")
                            .eventAction("group_negative_cache_skip_head")
                            .field("log.source", "application")
                            .log();
                    } else {
                        this.negativeCache.cacheNotFound(negCacheKey);
                        EcsLogger.debug("com.auto1.pantera.group")
                            .message("All proxies returned 404, caching negative result")
                            .eventCategory("database")
                            .eventAction("group_negative_cache_populate")
                            .field("log.source", "application")
                            .log();
                    }
                }
                return resp;
            });
    }

    /**
     * Full two-phase fanout -- safety net when artifact name cannot be parsed
     * or index is not configured. Hosted members first, then proxy.
     */
    private CompletableFuture<Response> fullTwoPhaseFanout(
        final RequestLine line,
        final Headers headers,
        final Content body
    ) {
        final long phaseStartNs = System.nanoTime();
        final List<MemberSlice> eligible = filterByRoutingRules(line.uri().getPath());
        if (eligible.isEmpty()) {
            recordPhase("full_two_phase_fanout", phaseStartNs);
            return CompletableFuture.completedFuture(ResponseBuilder.notFound().build());
        }
        return queryHostedFirstThenProxy(eligible, line, headers, body)
            .whenComplete((r, e) -> recordPhase("full_two_phase_fanout", phaseStartNs));
    }

    /**
     * Two-phase: hosted first, then proxy.
     */
    private CompletableFuture<Response> queryHostedFirstThenProxy(
        final List<MemberSlice> targeted,
        final RequestLine line,
        final Headers headers,
        final Content body
    ) {
        final List<MemberSlice> hosted = targeted.stream()
            .filter(m -> !m.isProxy())
            .toList();
        final List<MemberSlice> proxy = targeted.stream()
            .filter(MemberSlice::isProxy)
            .toList();
        if (hosted.isEmpty() || proxy.isEmpty()) {
            return queryTargetedMembers(targeted, line, headers, body, false);
        }
        return queryTargetedMembers(hosted, line, headers, body, false)
            .thenCompose(resp -> {
                if (resp.status().success()) {
                    return CompletableFuture.completedFuture(resp);
                }
                return queryTargetedMembers(proxy, line, headers, body, false);
            });
    }

    /**
     * Query a list of members sequentially (v2.2.0: parallel mode removed).
     * Used for full two-phase fanout only (not the indexed path); thin wrapper
     * around {@link #querySequentially}.
     */
    private CompletableFuture<Response> queryTargetedMembers(
        final List<MemberSlice> targeted,
        final RequestLine line,
        final Headers headers,
        final Content body,
        final boolean isTargetedLocalRead
    ) {
        return querySequentially(targeted, line, headers, body, isTargetedLocalRead, null);
    }

    /**
     * Sequential member walk: try each member in declared order, return the
     * first 2xx (or 403, which is authoritative); 404 -> continue; 5xx /
     * other failures -> record on the member's circuit and continue.
     * Open-circuit members are skipped without an upstream call. Mirrors
     * Nexus / JFrog group-resolution semantics. When every member exhausts:
     * return 502 if any 5xx was observed, else 404.
     *
     * @param targeted             Members in declared YAML order.
     * @param line                 Request line forwarded to {@link
     *                             #queryMemberDirect}.
     * @param headers              Request headers.
     * @param body                 Request body (buffered once into a byte[]
     *                             so it can be replayed to each member).
     * @param isTargetedLocalRead  When true, open-circuit gating is bypassed
     *                             (mirrors the parallel path's behaviour for
     *                             local-read fallbacks).
     */
    private CompletableFuture<Response> querySequentially(
        final List<MemberSlice> targeted,
        final RequestLine line,
        final Headers headers,
        final Content body,
        final boolean isTargetedLocalRead,
        final String pinArtifactName
    ) {
        return querySequentially(
            targeted, line, headers, body, isTargetedLocalRead, pinArtifactName, new WalkState()
        );
    }

    private CompletableFuture<Response> querySequentially(
        final List<MemberSlice> targeted,
        final RequestLine line,
        final Headers headers,
        final Content body,
        final boolean isTargetedLocalRead,
        final String pinArtifactName,
        final WalkState walk
    ) {
        return body.asBytesFuture().thenCompose(requestBytes -> {
            final CompletableFuture<Response> result = new CompletableFuture<>();
            tryNextSequentialMember(
                targeted.iterator(), line, headers, requestBytes,
                isTargetedLocalRead, walk, result, pinArtifactName
            );
            return result;
        });
    }

    private void tryNextSequentialMember(
        final java.util.Iterator<MemberSlice> iter,
        final RequestLine line,
        final Headers headers,
        final byte[] requestBytes,
        final boolean isTargetedLocalRead,
        final WalkState walk,
        final CompletableFuture<Response> result,
        final String pinArtifactName
    ) {
        if (!iter.hasNext()) {
            final java.util.Optional<Response> unavailable = walk.unavailable();
            if (unavailable.isPresent()) {
                // A member could not check cooldown for a version it does
                // not hold, and no member served it: its refusal is the
                // answer (never negative-cached: it carries the marker).
                result.complete(unavailable.get());
                return;
            }
            if (!isTargetedLocalRead && walk.onlyProxiesUnreachable()) {
                // A member said "not found" and every member that did not
                // answer is a proxy: failed, or skipped with its circuit
                // open. An unreachable proxy does not fail the group — the
                // client gets the 404 its build tool moves on from, as from
                // Artifactory or Nexus. The 404 is marked so nobody
                // remembers it: the file may exist on the proxy's upstream.
                if (walk.skippedOpen.get()) {
                    RequestReasons.instance().note(headers, RequestReasons.CIRCUIT_OPEN);
                }
                result.complete(
                    walk.notFoundResponse()
                        .header(com.auto1.pantera.http.cache.NegativeCache.SKIP_HEADER, "true")
                        .build()
                );
            } else if (walk.anyServerError.get()) {
                result.complete(ResponseBuilder.from(RsStatus.BAD_GATEWAY).build());
            } else if (walk.skippedOpen.get()) {
                // At least one member was skipped with its circuit open and
                // no member said "not found" — nobody answered at all, so
                // "temporarily unavailable" is the only honest answer.
                result.complete(this.circuitSkippedTerminal(walk, line, headers));
            } else if (walk.anyUnverified.get()) {
                // Fix 2: every member 404'd but at least one 404 was a laundered
                // upstream throttle, not an authoritative absence. Return 404 but
                // re-carry the marker so the caller does not negative-cache it.
                // WS8 Bug B5: still reuse a captured member 404 body when one
                // exists, same as the plain-404 branch below.
                result.complete(
                    walk.notFoundResponse()
                        .header(com.auto1.pantera.http.cache.NegativeCache.SKIP_HEADER, "true")
                        .build()
                );
            } else {
                // WS8 Bug B5: every member 404'd -- reuse the first member's
                // own honest 404 body/headers (captured above as each 404 was
                // observed) instead of manufacturing a bare empty one. This is
                // the terminal that a live /<pkg>/<bad-version> lookup against
                // npm_group (and, via RaceSlice, npm_proxy) actually reaches.
                result.complete(walk.notFoundResponse().build());
            }
            return;
        }
        final MemberSlice member = iter.next();
        if (isTargetedLocalRead && !walk.partial && member.isProxy()) {
            // The index names a proxy (a sibling-pin read, the other targeted
            // walk, is partial and asks its member as an ordinary request). It matches by artifact name, without
            // the version, so it is a hint that this proxy may hold the file
            // in its cache and no more: the proxy is asked for its cache
            // only, and only a served file is taken. Its upstream is not
            // contacted here, and nothing else it says (a refusal, a
            // cooldown verdict, an upstream failure of a slice that does not
            // know the cache-only header) is the group's answer: the walk
            // over the members in their order decides that.
            final long probeStartMs = System.currentTimeMillis();
            queryMemberCacheOnly(member, line, headers, requestBytes)
                .whenComplete((resp, err) -> {
                    if (err == null && resp != null
                        && (resp.status().success()
                            || resp.status() == RsStatus.NOT_MODIFIED)) {
                        recordMemberOutcome(
                            member, "success", System.currentTimeMillis() - probeStartMs
                        );
                        result.complete(resp);
                        return;
                    }
                    if (resp != null) {
                        drainBody(resp.body());
                    }
                    EcsLogger.debug("com.auto1.pantera.group")
                        .message("Index names a proxy member that has no cached copy,"
                            + " walking the members in order")
                        .eventCategory("web")
                        .eventAction("group_index_proxy_cache_miss")
                        .field("repository.name", this.group)
                        .field("member.name", member.name())
                        .field("url.path", line.uri().getPath())
                        .field("log.source", "application")
                        .log();
                    tryNextSequentialMember(iter, line, headers, requestBytes,
                        isTargetedLocalRead, walk, result, pinArtifactName);
                });
            return;
        }
        if (!isTargetedLocalRead && member.isCircuitOpen()) {
            walk.noteSkipped(member);
            walk.noteRetryAfter(member.retryAfterSeconds());
            // Circuit-open member: probe its warm cache before moving on
            // (Nexus-style serve-cached-while-blocked). Cache-only probes
            // never reach the upstream and record nothing on the member's
            // health window — a cache hit says nothing about upstream health.
            final long probeStartMs = System.currentTimeMillis();
            queryMemberCacheOnly(member, line, headers, requestBytes)
                .whenComplete((resp, err) -> {
                    if (err == null && resp != null && resp.status().success()) {
                        recordMemberOutcome(
                            member, "success",
                            System.currentTimeMillis() - probeStartMs
                        );
                        EcsLogger.info("com.auto1.pantera.group")
                            .message("Circuit-open member served from warm cache")
                            .eventCategory("web")
                            .eventAction("group_member_cache_only_hit")
                            .eventOutcome("success")
                            .field("repository.name", this.group)
                            .field("member.name", member.name())
                            .field("url.path", line.uri().getPath())
                            .field("log.source", "application")
                            .log();
                        result.complete(resp);
                        return;
                    }
                    if (resp != null) {
                        drainBody(resp.body());
                    }
                    tryNextSequentialMember(iter, line, headers, requestBytes,
                        isTargetedLocalRead, walk, result, pinArtifactName);
                });
            return;
        }
        final long memberStartMs = System.currentTimeMillis();
        queryMemberDirect(member, line, headers, requestBytes).whenComplete((resp, err) -> {
            final long memberLatency = System.currentTimeMillis() - memberStartMs;
            if (err != null) {
                if (!(err instanceof java.util.concurrent.CancellationException)) {
                    member.recordFailure();
                    walk.noteFailure(member);
                    recordMemberOutcome(member, "error", memberLatency);
                    // A member whose slice failed exceptionally used to fall
                    // through with no record at all: this is the only place
                    // its throwable is seen.
                    final String reason =
                        new com.auto1.pantera.http.log.FailureCause(err).reason();
                    EcsLogger.warn("com.auto1.pantera.group")
                        .message("Group member " + member.name()
                            + " failed with an exception (cause: " + reason + "), trying next")
                        .eventCategory("web")
                        .eventAction("group_member_fallthrough")
                        .eventOutcome("failure")
                        .field("event.reason", reason)
                        .field("repository.name", this.group)
                        .field("url.path", line.uri().getPath())
                        .requestContext(headers)
                        .error(err)
                        .field("log.source", "application")
                        .log();
                }
                tryNextSequentialMember(iter, line, headers, requestBytes,
                    isTargetedLocalRead, walk, result, pinArtifactName);
                return;
            }
            final RsStatus status = resp.status();
            if (GroupResolver.isCooldownUnavailable(resp)) {
                // Its cooldown could not check a version it does not hold:
                // not this group's answer while a later member may hold it.
                // Kept for the end of the walk; the member is not pinned.
                member.recordSuccess();
                recordMemberOutcome(member, "client_error", memberLatency);
                resp.body().asBytesFuture().whenComplete((bytes, drainErr) -> {
                    walk.noteUnavailable(
                        resp, drainErr == null ? bytes : new byte[0]
                    );
                    tryNextSequentialMember(iter, line, headers, requestBytes,
                        isTargetedLocalRead, walk, result, pinArtifactName);
                });
                return;
            }
            if (status == RsStatus.OK || status == RsStatus.PARTIAL_CONTENT
                || status == RsStatus.NOT_MODIFIED || status == RsStatus.FORBIDDEN
                || GroupResolver.isCooldownVerdict(resp)) {
                member.recordSuccess();
                recordMemberOutcome(member, "success", memberLatency);
                // Record the winning member for sibling pinning. NOT_MODIFIED
                // and FORBIDDEN also count — they confirm authoritative
                // ownership by this member. The cache TTL keeps the pin
                // bounded so a member going offline doesn't strand
                // subsequent requests.
                if (pinArtifactName != null) {
                    this.memberPin.put(pinArtifactName, member.name());
                }
                result.complete(resp);
                return;
            }
            if (status == RsStatus.NOT_FOUND) {
                walk.anyNotFound.set(true);
                // Fix 2: propagate a member's non-authoritative 404 marker
                // (upstream throttle laundered into a 404) so the terminal 404
                // synthesized on walk exhaustion re-carries it and the caller
                // skips negative-caching a possibly-existing artifact.
                if (!resp.headers().values(
                        com.auto1.pantera.http.cache.NegativeCache.SKIP_HEADER).isEmpty()) {
                    walk.anyUnverified.set(true);
                }
                recordMemberOutcome(member, "not_found", memberLatency);
                // RCA-6 (v2.2.0): keep member fall-through investigable. A
                // maven_proxy 404 silently falling through to groovy once hid
                // group upstream-amplification during perf diagnosis. Logged at
                // DEBUG, not INFO: a 404 fall-through is the normal group
                // cache-miss path and fires on nearly every proxied pull, so it
                // must not sit in steady-state logs — enable DEBUG on
                // com.auto1.pantera.group to trace it. Genuine 5xx member
                // failures remain WARN below.
                EcsLogger.debug("com.auto1.pantera.group")
                    .message("Group member returned 404, trying next")
                    .eventCategory("web")
                    .eventAction("group_member_fallthrough")
                    .field("repository.name", this.group)
                    .field("member.name", member.name())
                    .field("http.response.status_code", 404)
                    .field("url.path", line.uri().getPath())
                    .field("log.source", "application")
                    .log();
                // WS8 Bug B5: capture this member's own 404 body (e.g. a
                // proxy member's honest "version not found" JSON) instead of
                // the old fire-and-forget drainBody(), so the terminal 404
                // built once every member is exhausted (below) can reuse it
                // rather than manufacturing a bare empty-body response.
                resp.body().asBytesFuture().whenComplete((bytes, drainErr) -> {
                    if (drainErr == null && bytes.length > 0) {
                        walk.noteNotFoundBody(resp.headers(), bytes);
                    }
                    tryNextSequentialMember(iter, line, headers, requestBytes,
                        isTargetedLocalRead, walk, result, pinArtifactName);
                });
                return;
            }
            if (status.redirection() || status == RsStatus.METHOD_NOT_ALLOWED) {
                // A member redirect (e.g. a PEP 503 hosted index answering
                // 301 to the normalised project name) is not a failure and
                // not an authoritative absence: its Location is member-
                // relative, so it cannot be relayed through the group. A
                // member that does not support the method (405, e.g. HEAD
                // on a GET-only endpoint) is not failing either. Skip the
                // member without conviction and mark the walk so a
                // terminal 404 is not negative-cached.
                drainBody(resp.body());
                walk.anyUnverified.set(true);
                recordMemberOutcome(
                    member,
                    status.redirection() ? "redirect" : "method_not_allowed",
                    memberLatency
                );
                EcsLogger.debug("com.auto1.pantera.group")
                    .message("Group member answered " + status.code()
                        + " (redirect or unsupported method), trying next")
                    .eventCategory("web")
                    .eventAction("group_member_fallthrough")
                    .field("repository.name", this.group)
                    .field("member.name", member.name())
                    .field("http.response.status_code", status.code())
                    .field("url.path", line.uri().getPath())
                    .field("log.source", "application")
                    .log();
                tryNextSequentialMember(iter, line, headers, requestBytes,
                    isTargetedLocalRead, walk, result, pinArtifactName);
                return;
            }
            // Outbound-breaker fast-fail (X-Pantera-Circuit-Open marker):
            // the member never failed — the HTTP client's breaker refused
            // the call locally. Skip WITHOUT recordFailure(): counting
            // these convicted every member of a group on one upstream 5xx
            // (breaker-cascade RCA, fabricated-evidence amplification).
            // The same holds when the member's bulkhead had no free permit
            // (X-Pantera-Bulkhead-Overflow): backpressure Pantera applied
            // itself is not a failure of the member.
            final LocalRefusal refusal = new LocalRefusal(resp);
            if (refusal.present()) {
                drainBody(resp.body());
                walk.noteSkipped(member);
                if (refusal.bulkhead()) {
                    walk.busy.set(true);
                }
                walk.noteRetryAfter(parseRetryAfterSeconds(resp));
                recordMemberOutcome(
                    member, refusal.bulkhead() ? "bulkhead_full" : "circuit_open", -1L
                );
                EcsLogger.info("com.auto1.pantera.group")
                    .message(
                        refusal.bulkhead()
                            ? "Member's bulkhead had no free permit, skipping without conviction"
                            : "Member's upstream circuit is open, skipping without conviction"
                    )
                    .eventCategory("network")
                    .eventAction("group_member_circuit_skip")
                    .field("repository.name", this.group)
                    .field("member.name", member.name())
                    .field("url.path", line.uri().getPath())
                    .field("log.source", "application")
                    .log();
                tryNextSequentialMember(iter, line, headers, requestBytes,
                    isTargetedLocalRead, walk, result, pinArtifactName);
                return;
            }
            if (this.skipOnClientError(member, resp, line, walk, memberLatency)) {
                tryNextSequentialMember(iter, line, headers, requestBytes,
                    isTargetedLocalRead, walk, result, pinArtifactName);
                return;
            }
            // 429 or any 5xx -> record failure, cascade. A proxy member of
            // which only some remotes failed is not convicted: its other
            // remotes answered, and blocking the member would take them out
            // of the group together with the one that is down. The walk still
            // ends in a 5xx when nobody has the file.
            final boolean someRemotes = new PartialUpstreamFailure(resp).present();
            drainBody(resp.body());
            if (!someRemotes) {
                member.recordFailure();
            }
            walk.noteFailure(member);
            recordMemberOutcome(member, "error", memberLatency);
            EcsLogger.warn("com.auto1.pantera.group")
                .message("Group member returned " + status.code() + ", trying next")
                .eventCategory("web")
                .eventAction("group_member_fallthrough")
                .eventOutcome("failure")
                .field("event.reason", "member_status_" + status.code())
                .field("repository.name", this.group)
                .field("member.name", member.name())
                .field("http.response.status_code", status.code())
                .field("url.path", line.uri().getPath())
                .requestContext(headers)
                .field("log.source", "application")
                .log();
            tryNextSequentialMember(iter, line, headers, requestBytes,
                isTargetedLocalRead, walk, result, pinArtifactName);
        });
    }

    /**
     * A member 4xx (409, 400, 401, 422, …; 403 and 404 are handled before
     * this) is the member refusing the request, not the member failing:
     * skip it WITHOUT {@code recordFailure()} — the same rule as the
     * upstream HTTP breaker, which never trips on 4xx. Convicting on a 4xx
     * let a handful of upstream 409s keep a member blocked and turned every
     * group miss into a 503 for the whole block window. The walk is marked
     * unverified so a terminal 404 is not negative-cached. 429 is excluded:
     * it is a capacity signal and keeps the failure path.
     *
     * @return {@code true} when the member was skipped and the walk must
     *     continue with the next member.
     */
    private boolean skipOnClientError(
        final MemberSlice member, final Response resp, final RequestLine line,
        final WalkState walk, final long memberLatency
    ) {
        final RsStatus status = resp.status();
        if (!status.clientError() || status == RsStatus.TOO_MANY_REQUESTS) {
            return false;
        }
        drainBody(resp.body());
        walk.anyUnverified.set(true);
        recordMemberOutcome(member, "client_error", memberLatency);
        EcsLogger.debug("com.auto1.pantera.group")
            .message("Group member answered " + status.code()
                + " (client error), trying next without conviction")
            .eventCategory("web")
            .eventAction("group_member_fallthrough")
            .field("repository.name", this.group)
            .field("member.name", member.name())
            .field("http.response.status_code", status.code())
            .field("url.path", line.uri().getPath())
            .field("log.source", "application")
            .log();
        return true;
    }

    /**
     * Cache-only probe of a circuit-open member: the member slice serves a
     * warm cache entry or answers 404 without contacting its upstream
     * (honoured by {@code BaseCachedProxySlice}; slices that predate the
     * header simply do a normal lookup whose fast-fail is then treated as
     * a skip by the marker branch above).
     */
    private CompletableFuture<Response> queryMemberCacheOnly(
        final MemberSlice member,
        final RequestLine line,
        final Headers headers,
        final byte[] requestBytes
    ) {
        final Content memberBody = requestBytes.length > 0
            ? new Content.From(requestBytes)
            : Content.EMPTY;
        final RequestLine rewritten = member.rewritePath(line);
        final Headers memberHeaders = sanitizeMemberHeaders(headers)
            .copy()
            .add(new Header(EcsLoggingSlice.INTERNAL_ROUTING_HEADER, "true"))
            .add(new Header(
                com.auto1.pantera.http.cache.BaseCachedProxySlice.CACHE_ONLY_HEADER, "true"
            ));
        return GroupResolver.noted(
            member.slice().response(rewritten, memberHeaders, memberBody), headers
        );
    }

    /**
     * Terminal for a walk where at least one member was skipped
     * circuit-open and nobody answered: 503 + Retry-After + the
     * circuit-open marker. Deliberately NOT 404 — 404 asserts absence
     * and gets negative-cached, outliving the outage.
     */
    private Response circuitSkippedTerminal(
        final WalkState walk, final RequestLine line, final Headers headers
    ) {
        final long retry = Math.max(5L, walk.retryAfterHint.get());
        // The 503 is caused by the member that was not asked. A member the
        // group skipped on its own breaker gave no answer to take a reason
        // from, and without this note the access record carried whatever
        // another member said (an upstream 401, a cached miss).
        RequestReasons.instance().note(headers, RequestReasons.CIRCUIT_OPEN);
        if (!walk.partial) {
            this.logAllMembersCircuitOpen(retry, line, headers);
        }
        return ResponseBuilder.from(RsStatus.SERVICE_UNAVAILABLE)
            .header("Retry-After", Long.toString(retry))
            .header(UpstreamCircuitOpenException.HEADER, "true")
            .textBody("All group members are temporarily unavailable")
            .build();
    }

    private void logAllMembersCircuitOpen(
        final long retry, final RequestLine line, final Headers headers
    ) {
        EcsLogger.warn("com.auto1.pantera.group")
            .message(
                "All remaining group members circuit-open or without a free permit — returning 503, Retry-After "
                    + retry + "s"
            )
            .eventCategory("network")
            .eventAction("group_all_members_circuit_open")
            .eventOutcome("failure")
            .field("event.reason", "circuit_open")
            .field("repository.name", this.group)
            .field("url.path", line.uri().getPath())
            .field("http.response.status_code", RsStatus.SERVICE_UNAVAILABLE.code())
            .requestContext(headers)
            .field("log.source", "application")
            .log();
    }

    /**
     * Parse a delta-seconds {@code Retry-After} from a member response;
     * 0 when absent or unparseable.
     */
    static long parseRetryAfterSeconds(final Response resp) {
        final java.util.List<String> values = resp.headers().values("Retry-After");
        if (values.isEmpty()) {
            return 0L;
        }
        try {
            return Long.parseLong(values.get(0).trim());
        } catch (final NumberFormatException ignored) {
            return 0L;
        }
    }

    /**
     * Mutable state threaded through one sequential member walk:
     * whether a genuine 5xx/exception was observed, whether any member
     * was skipped with its circuit open, and the largest Retry-After
     * hint seen (member block remainder or marker response header).
     */
    private static final class WalkState {
        /**
         * The walk covers only part of the group (a sibling-pin read of one
         * member): its terminal is not the group's answer, so it must not
         * log "all members circuit-open".
         */
        private final boolean partial;

        /** A member genuinely 5xx'd or threw. */
        private final java.util.concurrent.atomic.AtomicBoolean anyServerError =
            new java.util.concurrent.atomic.AtomicBoolean(false);

        /** A hosted (non-proxy) member genuinely 5xx'd or threw. */
        private final java.util.concurrent.atomic.AtomicBoolean hostedFailed =
            new java.util.concurrent.atomic.AtomicBoolean(false);

        /** A member was skipped due to an open circuit (either layer). */
        private final java.util.concurrent.atomic.AtomicBoolean skippedOpen =
            new java.util.concurrent.atomic.AtomicBoolean(false);

        /**
         * A member's 404 was marked non-authoritative (upstream throttle
         * laundered into a 404 via {@link NegativeCache#SKIP_HEADER}). When the
         * whole walk falls through to a terminal 404, the marker is re-attached
         * so the caller does NOT negative-cache a possibly-existing artifact.
         */
        private final java.util.concurrent.atomic.AtomicBoolean anyUnverified =
            new java.util.concurrent.atomic.AtomicBoolean(false);

        /** A member answered 404, authoritative or not. */
        private final java.util.concurrent.atomic.AtomicBoolean anyNotFound =
            new java.util.concurrent.atomic.AtomicBoolean(false);

        /**
         * A member's bulkhead had no free permit. That is Pantera holding a
         * request back for a moment, not an unreachable upstream: the walk
         * keeps its 503 and {@code Retry-After}.
         */
        private final java.util.concurrent.atomic.AtomicBoolean busy =
            new java.util.concurrent.atomic.AtomicBoolean(false);

        /** A hosted member was skipped with its circuit open. */
        private final java.util.concurrent.atomic.AtomicBoolean hostedSkipped =
            new java.util.concurrent.atomic.AtomicBoolean(false);

        /** Largest Retry-After hint observed, seconds. */
        private final java.util.concurrent.atomic.AtomicLong retryAfterHint =
            new java.util.concurrent.atomic.AtomicLong(0L);

        /**
         * First member's own honest 404 body/headers captured during the walk
         * (WS8 Bug B5), reused as the walk's terminal 404 instead of
         * manufacturing an empty one once every member is exhausted.
         */
        private final java.util.concurrent.atomic.AtomicReference<NotFoundSnapshot> notFoundSnapshot =
            new java.util.concurrent.atomic.AtomicReference<>();

        /**
         * First member refusal because its cooldown could not check the
         * version, as status, headers and body: the walk's answer when no
         * member serves.
         */
        private final java.util.concurrent.atomic.AtomicReference<Response> unavailable =
            new java.util.concurrent.atomic.AtomicReference<>();

        WalkState() {
            this(false);
        }

        WalkState(final boolean partial) {
            this.partial = partial;
        }

        /**
         * Keep the first refusal of a member whose cooldown could not check.
         * @param resp Member answer
         * @param bytes Its body, read
         */
        void noteUnavailable(final Response resp, final byte[] bytes) {
            this.unavailable.compareAndSet(
                null, new Response(resp.status(), resp.headers(), new Content.From(bytes))
            );
        }

        /**
         * The kept refusal of a member whose cooldown could not check.
         * @return Answer, empty when no member refused that way
         */
        java.util.Optional<Response> unavailable() {
            return java.util.Optional.ofNullable(this.unavailable.get());
        }

        /**
         * Record a member's genuine failure.
         * @param member Failed member
         */
        void noteFailure(final MemberSlice member) {
            this.anyServerError.set(true);
            if (!member.isProxy()) {
                this.hostedFailed.set(true);
            }
        }

        /**
         * Record a member that was not asked.
         * @param member Skipped member
         */
        void noteSkipped(final MemberSlice member) {
            this.skippedOpen.set(true);
            if (!member.isProxy()) {
                this.hostedSkipped.set(true);
            }
        }

        /**
         * Whether the walk ends in "not found" although members did not
         * answer: at least one member said 404, and every member that
         * failed or was skipped is a proxy. A hosted member that did not
         * answer may hold the file, and a full bulkhead clears in a moment,
         * so either keeps the walk's 5xx.
         * @return True when the group answers a 404 nobody remembers
         */
        boolean onlyProxiesUnreachable() {
            return (this.anyServerError.get() || this.skippedOpen.get())
                && this.anyNotFound.get() && !this.busy.get()
                && !this.hostedFailed.get() && !this.hostedSkipped.get();
        }

        /**
         * Track the largest positive Retry-After hint.
         * @param seconds Hint in seconds; ignored when not positive.
         */
        void noteRetryAfter(final long seconds) {
            if (seconds > 0L) {
                this.retryAfterHint.accumulateAndGet(seconds, Math::max);
            }
        }

        /**
         * Capture the first non-empty 404 body/headers seen during the walk.
         * CAS — only the FIRST member's 404 body is kept; later ones are
         * dropped (they were already drained into {@code bytes} by the caller
         * before this is invoked, so nothing leaks).
         *
         * @param headers Member's response headers.
         * @param bytes Member's response body bytes.
         */
        void noteNotFoundBody(final Headers headers, final byte[] bytes) {
            this.notFoundSnapshot.compareAndSet(null, new NotFoundSnapshot(headers, bytes));
        }

        /**
         * Build a 404 {@link ResponseBuilder} for the walk terminal: reuses
         * the first captured member 404 body/headers (WS8 Bug B5) when one
         * exists, otherwise falls back to the bare empty-body 404. Strips any
         * pre-existing {@link NegativeCache#SKIP_HEADER} from the captured
         * headers so the caller can decide fresh whether to re-attach it.
         *
         * @return A 404 builder, pre-populated with a body when one was captured.
         */
        ResponseBuilder notFoundResponse() {
            final NotFoundSnapshot snapshot = this.notFoundSnapshot.get();
            if (snapshot == null) {
                return ResponseBuilder.notFound();
            }
            final Headers filtered = new Headers(
                snapshot.headers.asList().stream()
                    .filter(h -> !NegativeCache.SKIP_HEADER.equalsIgnoreCase(h.getKey()))
                    .toList()
            );
            return ResponseBuilder.notFound().headers(filtered).body(snapshot.bytes);
        }
    }

    /**
     * Snapshot of a group member's own honest 404 response body, captured so
     * the sequential walk's terminal 404 can reuse it (WS8 Bug B5) instead of
     * manufacturing an empty one after every member has 404'd.
     */
    private static final class NotFoundSnapshot {
        private final Headers headers;
        private final byte[] bytes;

        NotFoundSnapshot(final Headers headers, final byte[] bytes) {
            this.headers = headers;
            this.bytes = bytes; // NOPMD ArrayIsStoredDirectly - private capture; bytes are an already-drained immutable HTTP body
        }
    }

    /**
     * Query a single member directly.
     */
    private CompletableFuture<Response> queryMemberDirect(
        final MemberSlice member,
        final RequestLine line,
        final Headers headers,
        final byte[] requestBytes
    ) {
        final Content memberBody = requestBytes.length > 0
            ? new Content.From(requestBytes)
            : Content.EMPTY;
        final RequestLine rewritten = member.rewritePath(line);
        final Headers memberHeaders = sanitizeMemberHeaders(headers)
            .copy()
            .add(new Header(EcsLoggingSlice.INTERNAL_ROUTING_HEADER, "true"));
        return GroupResolver.noted(
            member.slice().response(rewritten, memberHeaders, memberBody), headers
        );
    }

    /**
     * Note for the group's request why a member did not answer 2xx: the
     * reason its answer carries (every repository puts one on a non-2xx
     * answer, see {@code ReasonSlice}), or how the call to it failed. The
     * answer the group then gives, a 404 after every member or a 5xx after a
     * failed one, is explained by what its members said.
     *
     * @param answer Answer of the member
     * @param headers Headers of the group's request
     * @return The member's answer, unchanged
     */
    static CompletableFuture<Response> noted(
        final CompletableFuture<Response> answer, final Headers headers
    ) {
        return answer.whenComplete(
            (response, error) -> {
                if (error != null) {
                    RequestReasons.instance().note(
                        headers, new com.auto1.pantera.http.log.FailureCause(error).reason()
                    );
                } else if (response.status().code() >= 400) {
                    new AnswerReason(response).token().ifPresent(
                        reason -> RequestReasons.instance().note(headers, reason)
                    );
                }
            }
        );
    }

    /**
     * Drain response body on per-repo background executor from {@link com.auto1.pantera.http.resilience.RepoBulkhead}.
     */
    private void drainBody(final Content body) {
        this.drainExecutor.execute(() ->
            body.subscribe(new org.reactivestreams.Subscriber<>() {
                @Override
                public void onSubscribe(final org.reactivestreams.Subscription sub) {
                    sub.request(Long.MAX_VALUE);
                }

                @Override
                public void onNext(final java.nio.ByteBuffer item) {
                    // Discard
                }

                @Override
                public void onError(final Throwable err) {
                    // Drain failures are not actionable
                }

                @Override
                public void onComplete() {
                    // Body fully consumed
                }
            })
        );
    }

    /**
     * Strip request headers that must never survive a client's request into a
     * member dispatch: the {@code X-FullPath} routing hint, and a
     * CLIENT-supplied {@link com.auto1.pantera.http.cache.BaseCachedProxySlice#CACHE_ONLY_HEADER}.
     * GroupResolver adds the internal-routing marker itself on every member
     * call, and {@code BaseCachedProxySlice} honours cache-only ONLY alongside
     * that marker — so a client that sent its own {@code X-Pantera-Cache-Only}
     * (which entry stripping does not remove) would otherwise force a group's
     * proxy members offline. Only the resolver's own internally-set cache-only
     * header (see {@link #queryMemberCacheOnly}) may reach a member.
     *
     * @param headers Inbound (caller) request headers
     * @return Copy safe to hand a member slice
     */
    private static Headers sanitizeMemberHeaders(final Headers headers) {
        return new Headers(
            headers.asList().stream()
                .filter(h -> !"X-FullPath".equalsIgnoreCase(h.getKey()))
                .filter(h -> !com.auto1.pantera.http.cache.BaseCachedProxySlice
                    .CACHE_ONLY_HEADER.equalsIgnoreCase(h.getKey()))
                .toList()
        );
    }

    private List<MemberSlice> filterByRoutingRules(final String path) {
        if (this.routingRules.isEmpty()) {
            return this.members;
        }
        final Set<String> ruledMembers = this.routingRules.stream()
            .map(RoutingRule::member)
            .collect(Collectors.toSet());
        final Set<String> matchedMembers = this.routingRules.stream()
            .filter(rule -> rule.matches(path))
            .map(RoutingRule::member)
            .collect(Collectors.toSet());
        return this.members.stream()
            .filter(m -> matchedMembers.contains(m.name())
                || !ruledMembers.contains(m.name()))
            .toList();
    }

    // ---- Metrics helpers ----

    /**
     * Record one member's outcome (and latency when meaningful) on the
     * pantera.group.member.* meters. These went silent when the parallel
     * fanout was replaced by the sequential walk in 2.2.0 — the group
     * dashboard's member panels chart exactly these series.
     *
     * @param member    Member that was queried.
     * @param result    success / not_found / error / circuit_open.
     * @param latencyMs Wall latency; pass a negative value to skip the
     *                  latency timer (skips have no meaningful latency).
     */
    private void recordMemberOutcome(
        final MemberSlice member, final String result, final long latencyMs
    ) {
        if (com.auto1.pantera.metrics.MicrometerMetrics.isInitialized()) {
            com.auto1.pantera.metrics.MicrometerMetrics.getInstance()
                .recordGroupMemberRequest(this.group, member.name(), result);
            if (latencyMs >= 0L) {
                com.auto1.pantera.metrics.MicrometerMetrics.getInstance()
                    .recordGroupMemberLatency(this.group, member.name(), result, latencyMs);
            }
        }
    }

    /**
     * Record the group's answer on {@code pantera.group.requests}:
     * {@code success} (2xx, 304), {@code not_found} (404, 410),
     * {@code refused} (any other 4xx, such as a cooldown block) or
     * {@code error} (5xx, or the group failed).
     *
     * @param resp      The group's answer, null when it failed.
     * @param err       Failure, or null.
     * @param startTime When the group request started.
     */
    private void recordMetrics(
        final Response resp, final Throwable err, final long startTime
    ) {
        final long duration = System.currentTimeMillis() - startTime;
        final String result;
        if (err != null || resp.status().code() >= 500) {
            result = "error";
        } else if (resp.status() == RsStatus.NOT_FOUND || resp.status().code() == 410) {
            result = "not_found";
        } else if (resp.status().code() >= 400) {
            result = "refused";
        } else {
            result = "success";
        }
        recordGroupRequest(result, duration);
    }

    private void recordGroupRequest(final String result, final long duration) {
        if (com.auto1.pantera.metrics.MicrometerMetrics.isInitialized()) {
            com.auto1.pantera.metrics.MicrometerMetrics.getInstance()
                .recordGroupRequest(this.group, result);
            com.auto1.pantera.metrics.MicrometerMetrics.getInstance()
                .recordGroupResolutionDuration(this.group, duration);
        }
    }
}
