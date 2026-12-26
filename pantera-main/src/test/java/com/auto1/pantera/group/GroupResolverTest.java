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
import com.auto1.pantera.cache.NegativeCacheConfig;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.RsStatus;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.cache.NegativeCache;
import com.auto1.pantera.http.fault.FaultTranslator;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.timeout.AutoBlockRegistry;
import com.auto1.pantera.http.timeout.AutoBlockSettings;
import com.auto1.pantera.index.ArtifactDocument;
import com.auto1.pantera.index.ArtifactIndex;
import com.auto1.pantera.index.SearchResult;
import io.reactivex.Flowable;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;
import org.reactivestreams.Subscriber;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for {@link GroupResolver} covering every branch of the 5-path
 * decision tree from {@code docs/analysis/v2.2-target-architecture.md} section 2.
 *
 * <ul>
 *   <li>PATH A: 404 paths (negative cache hit, all-proxy-404, no-proxy-members)</li>
 *   <li>PATH B: 500 paths (DB timeout, DB failure, StorageUnavailable)</li>
 *   <li>PATH OK: success paths (index hit serves, proxy fanout first-wins)</li>
 *   <li>TOCTOU: index hit but member 404, falls through to proxy fanout (A11 fix)</li>
 *   <li>AllProxiesFailed: any proxy 5xx with no 2xx, pass-through via FaultTranslator</li>
 * </ul>
 *
 * @since 2.2.0
 */
final class GroupResolverTest {

    private static final String SKIP =
        com.auto1.pantera.http.cache.NegativeCache.SKIP_HEADER;

    private static final String GROUP = "maven-group";
    private static final String REPO_TYPE = "maven-group";
    private static final String HOSTED = "libs-release-local";
    private static final String PROXY_A = "maven-central";
    private static final String PROXY_B = "jboss-proxy";
    private static final String JAR_PATH =
        "/com/google/guava/guava/31.1/guava-31.1.jar";
    private static final String PARSED_NAME = "com.google.guava.guava";
    /**
     * Version component GroupResolver writes to the negative cache for
     * {@link #JAR_PATH}: the version {@link com.auto1.pantera.http.cache.NegativeCacheKey#fromPath}
     * extracts plus the file name, so a 404 for one file never hides the
     * other files of the same version.
     */
    private static final String PARSED_VERSION = "31.1/guava-31.1.jar";

    // ---- PATH A: negativeCacheHit_returns404WithoutDbQuery ----

    @Test
    void negativeCacheHit_returns404WithoutDbQuery() {
        final RecordingIndex idx = new RecordingIndex(Optional.of(List.of(HOSTED)));
        final NegativeCache negCache = buildNegativeCache();
        // Pre-populate the negative cache
        negCache.cacheNotFound(new com.auto1.pantera.http.cache.NegativeCacheKey(
            GROUP, REPO_TYPE, PARSED_NAME, PARSED_VERSION));

        final GroupResolver resolver = buildResolver(
            idx, List.of(HOSTED, PROXY_A), Set.of(PROXY_A), negCache,
            Map.of(HOSTED, okSlice(), PROXY_A, okSlice())
        );
        final Response resp = resolver.response(
            new RequestLine("GET", JAR_PATH), Headers.EMPTY, Content.EMPTY
        ).join();

        assertEquals(404, resp.status().code(),
            "Negative cache hit must return 404");
        assertTrue(idx.locateByNameCalls.isEmpty(),
            "DB must NOT be queried when negative cache hits");
    }

    // ---- PATH OK: indexHit_servesFromTargetedMember ----

    @Test
    void indexHit_servesFromTargetedMember() {
        final RecordingIndex idx = new RecordingIndex(Optional.of(List.of(HOSTED)));
        final AtomicInteger hostedCount = new AtomicInteger(0);
        final AtomicInteger proxyCount = new AtomicInteger(0);
        final Map<String, Slice> slices = new HashMap<>();
        slices.put(HOSTED, countingSlice(hostedCount, RsStatus.OK));
        slices.put(PROXY_A, countingSlice(proxyCount, RsStatus.OK));

        final GroupResolver resolver = buildResolver(
            idx, List.of(HOSTED, PROXY_A), Set.of(PROXY_A), buildNegativeCache(), slices
        );
        final Response resp = resolver.response(
            new RequestLine("GET", JAR_PATH), Headers.EMPTY, Content.EMPTY
        ).join();

        assertEquals(200, resp.status().code(),
            "Index hit must return 200 from targeted member");
        assertEquals(1, hostedCount.get(),
            "Only the indexed member should be queried");
        assertEquals(0, proxyCount.get(),
            "Proxy must NOT be queried on index hit");
    }

    // ---- TOCTOU: indexHit_toctouDrift_fallsThroughToProxyFanout (A11 fix) ----

    @Test
    void indexHit_toctouDrift_fallsThroughToProxyFanout() {
        // Index says artifact is in HOSTED, but HOSTED returns 404 (TOCTOU)
        final RecordingIndex idx = new RecordingIndex(Optional.of(List.of(HOSTED)));
        final AtomicInteger hostedCount = new AtomicInteger(0);
        final AtomicInteger proxyCount = new AtomicInteger(0);
        final Map<String, Slice> slices = new HashMap<>();
        slices.put(HOSTED, countingSlice(hostedCount, RsStatus.NOT_FOUND));
        slices.put(PROXY_A, countingSlice(proxyCount, RsStatus.OK));

        final GroupResolver resolver = buildResolver(
            idx, List.of(HOSTED, PROXY_A), Set.of(PROXY_A), buildNegativeCache(), slices
        );
        final Response resp = resolver.response(
            new RequestLine("GET", JAR_PATH), Headers.EMPTY, Content.EMPTY
        ).join();

        assertEquals(200, resp.status().code(),
            "TOCTOU drift must fall through to proxy fanout and succeed");
        assertEquals(1, hostedCount.get(),
            "Hosted member must be queried first (index hit)");
        assertEquals(1, proxyCount.get(),
            "Proxy must be queried after hosted 404 (TOCTOU fallthrough)");
    }

    // ---- PATH OK: indexMiss_proxyFanout_firstWins_cancelsOthers ----

    @Test
    void indexMiss_proxyFanout_firstWins_cancelsOthers() {
        final RecordingIndex idx = new RecordingIndex(Optional.of(List.of())); // miss
        final AtomicInteger proxyACount = new AtomicInteger(0);
        final AtomicInteger proxyBCount = new AtomicInteger(0);
        final Map<String, Slice> slices = new HashMap<>();
        slices.put(PROXY_A, countingSlice(proxyACount, RsStatus.OK));
        slices.put(PROXY_B, countingSlice(proxyBCount, RsStatus.OK));

        final GroupResolver resolver = buildResolver(
            idx,
            List.of(PROXY_A, PROXY_B),
            Set.of(PROXY_A, PROXY_B),
            buildNegativeCache(),
            slices
        );
        final Response resp = resolver.response(
            new RequestLine("GET", JAR_PATH), Headers.EMPTY, Content.EMPTY
        ).join();

        assertEquals(200, resp.status().code(),
            "Proxy fanout must return 200 when at least one proxy succeeds");
        // At least one proxy was queried
        assertTrue(proxyACount.get() + proxyBCount.get() >= 1,
            "At least one proxy member must be queried");
    }

    // ---- FIX 2: a rate-limit-laundered 404 must not poison the negative cache ----

    @Test
    void markedNonAuthoritative404IsNotNegativeCached() {
        // A proxy member launders an upstream throttle (403/429/410) into a 404
        // for the multi-remote race, flagging it with NegativeCache.SKIP_HEADER.
        // The group must serve the 404 but NOT cache it — the artifact may exist
        // and the upstream was merely throttling; caching would create a
        // long-lived false 404. JAR_PATH parses to a NON-empty version, so only
        // the marker (not Fix 1) prevents caching here.
        final RecordingIndex idx = new RecordingIndex(Optional.of(List.of())); // index miss
        final NegativeCache negCache = buildNegativeCache();
        final Map<String, Slice> slices = new HashMap<>();
        slices.put(PROXY_A, unverifiedNotFoundSlice());

        final GroupResolver resolver = buildResolver(
            idx, List.of(PROXY_A), Set.of(PROXY_A), negCache, slices
        );
        final Response resp = resolver.response(
            new RequestLine("GET", JAR_PATH), Headers.EMPTY, Content.EMPTY
        ).join();

        assertEquals(404, resp.status().code(),
            "a marked non-authoritative absence is still returned as 404");
        final com.auto1.pantera.http.cache.NegativeCacheKey negKey =
            new com.auto1.pantera.http.cache.NegativeCacheKey(
                GROUP, REPO_TYPE, PARSED_NAME, PARSED_VERSION);
        assertFalse(negCache.isKnown404(negKey),
            "a rate-limit-laundered 404 must NOT be negative-cached");
    }

    @Test
    void plainAll404IsStillNegativeCached() {
        // Counterpart guard: an UNmarked all-members 404 is a genuine absence
        // and must still be cached (thundering-herd protection preserved).
        final RecordingIndex idx = new RecordingIndex(Optional.of(List.of())); // index miss
        final NegativeCache negCache = buildNegativeCache();
        final Map<String, Slice> slices = new HashMap<>();
        slices.put(PROXY_A, notFoundSlice());

        final GroupResolver resolver = buildResolver(
            idx, List.of(PROXY_A), Set.of(PROXY_A), negCache, slices
        );
        resolver.response(
            new RequestLine("GET", JAR_PATH), Headers.EMPTY, Content.EMPTY
        ).join();

        final com.auto1.pantera.http.cache.NegativeCacheKey negKey =
            new com.auto1.pantera.http.cache.NegativeCacheKey(
                GROUP, REPO_TYPE, PARSED_NAME, PARSED_VERSION);
        assertTrue(negCache.isKnown404(negKey),
            "a genuine all-members 404 (unmarked) must still be negative-cached");
    }

    // ---- 2.2.9: a member's cooldown verdict is authoritative and never negative-cached ----

    @Test
    void cooldownMarked404StopsTheWalkAndIsNotNegativeCached() {
        // A proxy member's "all versions blocked" / blocked-tag answer is a
        // 404 carrying X-Pantera-Cooldown. A later member must NOT serve the
        // blocked artifact (cooldown bypass), and the 404 must not be cached
        // or it would outlive the unblock.
        final RecordingIndex idx = new RecordingIndex(Optional.of(List.of()));
        final NegativeCache negCache = buildNegativeCache();
        final AtomicInteger laterCalls = new AtomicInteger();
        final Map<String, Slice> slices = new HashMap<>();
        slices.put(PROXY_A, cooldownSlice(RsStatus.NOT_FOUND, "all-blocked"));
        slices.put(PROXY_B, countingSlice(laterCalls, RsStatus.OK));
        final GroupResolver resolver = buildResolver(
            idx, List.of(PROXY_A, PROXY_B), Set.of(PROXY_A, PROXY_B), negCache, slices
        );
        final Response resp = resolver.response(
            new RequestLine("GET", JAR_PATH), Headers.EMPTY, Content.EMPTY
        ).join();
        assertEquals(404, resp.status().code(), "the cooldown verdict is relayed");
        assertEquals(List.of("all-blocked"),
            resp.headers().values("X-Pantera-Cooldown"), "marker preserved");
        assertEquals(0, laterCalls.get(), "a later member must not serve a blocked artifact");
        assertFalse(negCache.isKnown404(new com.auto1.pantera.http.cache.NegativeCacheKey(
            GROUP, REPO_TYPE, PARSED_NAME, PARSED_VERSION)),
            "a cooldown 404 must never be negative-cached");
    }

    @Test
    void memberThatCannotCheckCooldownDoesNotEndTheWalk() {
        // Proxy A has no copy and its cooldown cannot check the version: it
        // answers 403 "unavailable". Proxy B holds the version in its cache:
        // the group serves B's copy.
        final RecordingIndex idx = new RecordingIndex(Optional.of(List.of()));
        final AtomicInteger laterCalls = new AtomicInteger();
        final Map<String, Slice> slices = new HashMap<>();
        slices.put(PROXY_A, cooldownSlice(RsStatus.FORBIDDEN, "unavailable"));
        slices.put(PROXY_B, countingSlice(laterCalls, RsStatus.OK));
        final GroupResolver resolver = buildResolver(
            idx, List.of(PROXY_A, PROXY_B), Set.of(PROXY_A, PROXY_B), buildNegativeCache(), slices
        );
        final Response resp = resolver.response(
            new RequestLine("GET", JAR_PATH), Headers.EMPTY, Content.EMPTY
        ).join();
        assertEquals(200, resp.status().code(), "the cached copy of a later member is served");
        assertEquals(1, laterCalls.get(), "the later member is asked");
    }

    @Test
    void cannotCheckIsTheAnswerWhenNoMemberServes() {
        final RecordingIndex idx = new RecordingIndex(Optional.of(List.of()));
        final NegativeCache negCache = buildNegativeCache();
        final Map<String, Slice> slices = new HashMap<>();
        slices.put(PROXY_A, cooldownSlice(RsStatus.FORBIDDEN, "unavailable"));
        slices.put(PROXY_B, notFoundSlice());
        final GroupResolver resolver = buildResolver(
            idx, List.of(PROXY_A, PROXY_B), Set.of(PROXY_A, PROXY_B), negCache, slices
        );
        final Response resp = resolver.response(
            new RequestLine("GET", JAR_PATH), Headers.EMPTY, Content.EMPTY
        ).join();
        assertEquals(403, resp.status().code(), "the member's refusal is the answer");
        assertEquals(List.of("unavailable"),
            resp.headers().values("X-Pantera-Cooldown"), "marker preserved");
        assertEquals("{\"error\":\"version in cooldown\"}",
            new String(resp.body().asBytes(), java.nio.charset.StandardCharsets.UTF_8),
            "the member's body is relayed");
        assertFalse(negCache.isKnown404(new com.auto1.pantera.http.cache.NegativeCacheKey(
            GROUP, REPO_TYPE, PARSED_NAME, PARSED_VERSION)),
            "nothing is negative-cached");
    }

    @Test
    void cooldownForbiddenIsRelayedWithBody() {
        final RecordingIndex idx = new RecordingIndex(Optional.of(List.of()));
        final Map<String, Slice> slices = new HashMap<>();
        slices.put(PROXY_A, cooldownSlice(RsStatus.FORBIDDEN, "blocked"));
        final GroupResolver resolver = buildResolver(
            idx, List.of(PROXY_A), Set.of(PROXY_A), buildNegativeCache(), slices
        );
        final Response resp = resolver.response(
            new RequestLine("GET", JAR_PATH), Headers.EMPTY, Content.EMPTY
        ).join();
        assertEquals(403, resp.status().code(), "cooldown 403 is relayed");
        assertEquals("{\"error\":\"version in cooldown\"}",
            new String(resp.body().asBytes(), java.nio.charset.StandardCharsets.UTF_8),
            "cooldown body is relayed");
    }

    @Test
    void cooldownVerdictOnIndexedMemberIsNotTreatedAsDrift() {
        // Index says PROXY_A holds the artifact; its cooldown 404 must be
        // served as-is, not treated as TOCTOU drift and fanned out.
        final RecordingIndex idx = new RecordingIndex(Optional.of(List.of(PROXY_A)));
        final AtomicInteger otherCalls = new AtomicInteger();
        final Map<String, Slice> slices = new HashMap<>();
        slices.put(PROXY_A, cooldownSlice(RsStatus.NOT_FOUND, "blocked"));
        slices.put(PROXY_B, countingSlice(otherCalls, RsStatus.OK));
        final GroupResolver resolver = buildResolver(
            idx, List.of(PROXY_A, PROXY_B), Set.of(PROXY_A, PROXY_B), buildNegativeCache(), slices
        );
        final Response resp = resolver.response(
            new RequestLine("GET", JAR_PATH), Headers.EMPTY, Content.EMPTY
        ).join();
        assertEquals(404, resp.status().code(), "cooldown verdict served");
        assertEquals(0, otherCalls.get(), "no fan-out past a cooldown verdict");
    }

    // ---- WS8 Bug B5: the walk terminal must not discard a member's own honest 404 body ----

    @Test
    void allMembers404_terminalPreservesFirstMemberHonestBody() throws Exception {
        // Regression for the live-server bug: GroupResolver's sequential walk
        // used to drainBody() every member 404 and, once every member was
        // exhausted, manufacture a bare ResponseBuilder.notFound().build() --
        // discarding a proxy member's own honest "version not found" JSON
        // (e.g. what CachedNpmProxySlice builds for npm's /<pkg>/<version>
        // shape). This drives GroupResolver's real member-walk boundary --
        // the same Slice interface production member adapters implement --
        // with a stub whose 404 body/shape matches CachedNpmProxySlice's
        // actual output exactly, so it fails on the pre-fix walk exactly as a
        // live npm_group /<pkg>/<bad-version> lookup did.
        final RecordingIndex idx = new RecordingIndex(Optional.of(List.of())); // index miss
        final NegativeCache negCache = buildNegativeCache();
        final String honestBody =
            "{\"error\":\"version not found: 999.999.999\",\"package\":\"pnpm\"}";
        final Map<String, Slice> slices = new HashMap<>();
        slices.put(PROXY_A, honestNotFoundSlice(honestBody));

        final GroupResolver resolver = buildResolver(
            idx, List.of(PROXY_A), Set.of(PROXY_A), negCache, slices
        );
        final Response resp = resolver.response(
            new RequestLine("GET", JAR_PATH), Headers.EMPTY, Content.EMPTY
        ).join();

        MatcherAssert.assertThat(
            "the walk terminal must still answer 404",
            resp.status(),
            new IsEqual<>(RsStatus.NOT_FOUND)
        );
        MatcherAssert.assertThat(
            "the walk terminal must forward the member's own honest body, not a bare empty one",
            resp.body().asBytesFuture().get(),
            new IsEqual<>(honestBody.getBytes(java.nio.charset.StandardCharsets.UTF_8))
        );
    }

    @Test
    void allMembers404_unverifiedMarkerAlsoPreservesHonestBody() throws Exception {
        // The anyUnverified terminal (Fix 2's SKIP_HEADER re-attachment) had
        // the exact same bare-body bug as the plain terminal above -- cover
        // it separately since it is a distinct branch in tryNextSequentialMember.
        final RecordingIndex idx = new RecordingIndex(Optional.of(List.of())); // index miss
        final NegativeCache negCache = buildNegativeCache();
        final String honestBody =
            "{\"error\":\"version not found: 999.999.999\",\"package\":\"pnpm\"}";
        final Map<String, Slice> slices = new HashMap<>();
        slices.put(PROXY_A, honestUnverifiedNotFoundSlice(honestBody));

        final GroupResolver resolver = buildResolver(
            idx, List.of(PROXY_A), Set.of(PROXY_A), negCache, slices
        );
        final Response resp = resolver.response(
            new RequestLine("GET", JAR_PATH), Headers.EMPTY, Content.EMPTY
        ).join();

        MatcherAssert.assertThat(resp.status(), new IsEqual<>(RsStatus.NOT_FOUND));
        MatcherAssert.assertThat(
            "the non-authoritative-404 terminal must also forward the member's honest body",
            resp.body().asBytesFuture().get(),
            new IsEqual<>(honestBody.getBytes(java.nio.charset.StandardCharsets.UTF_8))
        );
        final com.auto1.pantera.http.cache.NegativeCacheKey negKey =
            new com.auto1.pantera.http.cache.NegativeCacheKey(
                GROUP, REPO_TYPE, PARSED_NAME, PARSED_VERSION);
        MatcherAssert.assertThat(
            "a laundered 404 must still not be negative-cached, even with a preserved body",
            negCache.isKnown404(negKey),
            new IsEqual<>(false)
        );
    }

    // ---- FIX 5: malformed version-range path rejected before any walk ----

    @Test
    void versionRangePath_rejected404_withoutTouchingMembersOrIndex() {
        // A broken Gradle dependency can leak a Maven version RANGE into the
        // artifact coordinate (e.g. `graphql-utils-[,7.2079-test-1).jar`). The
        // range metacharacters `[ ] ( )` are never part of a valid artifact
        // path; forwarding them makes upstreams 502 on the unescaped brackets
        // and the walk would recordFailure() against a HEALTHY member
        // (fabricated breaker evidence). The resolver must 404 before the index
        // lookup or any member is queried.
        final RecordingIndex idx = new RecordingIndex(Optional.of(List.of(HOSTED)));
        final AtomicInteger hostedCount = new AtomicInteger(0);
        final AtomicInteger proxyCount = new AtomicInteger(0);
        final Map<String, Slice> slices = new HashMap<>();
        slices.put(HOSTED, countingSlice(hostedCount, RsStatus.OK));
        slices.put(PROXY_A, countingSlice(proxyCount, RsStatus.OK));

        final GroupResolver resolver = buildResolver(
            idx, List.of(HOSTED, PROXY_A), Set.of(PROXY_A), buildNegativeCache(), slices
        );
        final String rangePath =
            "/test-automation/graphql-utils/[,7.2079-test-1)/graphql-utils-[,7.2079-test-1).jar";
        final Response resp = resolver.response(
            new RequestLine("GET", rangePath), Headers.EMPTY, Content.EMPTY
        ).join();

        assertEquals(404, resp.status().code(),
            "Malformed version-range path must be rejected with 404");
        assertEquals(0, hostedCount.get(),
            "No member may be queried for a malformed range path");
        assertEquals(0, proxyCount.get(),
            "No proxy may be queried for a malformed range path");
        assertTrue(idx.locateByNameCalls.isEmpty(),
            "The index must not be queried for a malformed range path");
    }

    @Test
    void bracketCharactersAreServedNormallyForNonMavenGroupTypes() {
        // The version-range guard is Maven/Gradle-specific: `[ ] ( )` are only
        // ever a malformed version range in THAT ecosystem. GroupResolver is
        // also the shared response() for file/php/npm/gem/go/pypi/docker-group,
        // where a bracket is a perfectly legitimate file name (e.g. an upload
        // named "backup[v2].zip"). The guard must not fire outside
        // maven-group/gradle-group.
        final RecordingIndex idx = new RecordingIndex(Optional.of(List.of(HOSTED)));
        final AtomicInteger hostedCount = new AtomicInteger(0);
        final Map<String, Slice> slices = new HashMap<>();
        slices.put(HOSTED, countingSlice(hostedCount, RsStatus.OK));

        final GroupResolver resolver = buildResolver(
            idx, List.of(HOSTED), Set.of(), buildNegativeCache(), slices, "file-group"
        );
        final String bracketPath = "/reports/backup[v2].zip";
        final Response resp = resolver.response(
            new RequestLine("GET", bracketPath), Headers.EMPTY, Content.EMPTY
        ).join();

        assertEquals(200, resp.status().code(),
            "A legitimate bracket-containing file name must be served, not rejected as a version range");
        assertEquals(1, hostedCount.get(),
            "The member must be queried normally for a file-group request");
    }

    // ---- PATH A: indexMiss_allProxy404_negCachePopulated ----

    @Test
    void indexMiss_allProxy404_negCachePopulated() {
        final RecordingIndex idx = new RecordingIndex(Optional.of(List.of())); // miss
        final NegativeCache negCache = buildNegativeCache();
        final Map<String, Slice> slices = new HashMap<>();
        slices.put(PROXY_A, notFoundSlice());
        slices.put(PROXY_B, notFoundSlice());

        final GroupResolver resolver = buildResolver(
            idx,
            List.of(PROXY_A, PROXY_B),
            Set.of(PROXY_A, PROXY_B),
            negCache,
            slices
        );
        final Response resp = resolver.response(
            new RequestLine("GET", JAR_PATH), Headers.EMPTY, Content.EMPTY
        ).join();

        assertEquals(404, resp.status().code(),
            "All-proxy-404 must return 404");
        final com.auto1.pantera.http.cache.NegativeCacheKey negKey =
            new com.auto1.pantera.http.cache.NegativeCacheKey(GROUP, REPO_TYPE, PARSED_NAME, PARSED_VERSION);
        assertTrue(negCache.isKnown404(negKey),
            "Negative cache must be populated after all-proxy-404");
    }

    // ---- PATH B: indexMiss_anyProxy5xx_allProxiesFailedPassThrough ----

    @Test
    void indexMiss_anyProxy5xx_allProxiesFailedPassThrough() {
        final RecordingIndex idx = new RecordingIndex(Optional.of(List.of())); // miss
        final Map<String, Slice> slices = new HashMap<>();
        slices.put(PROXY_A, staticSlice(RsStatus.INTERNAL_ERROR));
        slices.put(PROXY_B, staticSlice(RsStatus.SERVICE_UNAVAILABLE));

        final GroupResolver resolver = buildResolver(
            idx,
            List.of(PROXY_A, PROXY_B),
            Set.of(PROXY_A, PROXY_B),
            buildNegativeCache(),
            slices
        );
        final Response resp = resolver.response(
            new RequestLine("GET", JAR_PATH), Headers.EMPTY, Content.EMPTY
        ).join();

        // FaultTranslator should pass through the best 5xx (503 beats 500)
        assertTrue(resp.status().serverError(),
            "AllProxiesFailed must return a server error");
        assertTrue(resp.headers().stream()
                .anyMatch(h -> h.getKey().equals(FaultTranslator.HEADER_FAULT)),
            "Response must contain X-Pantera-Fault header");
    }

    // ---- PATH B: dbTimeout_returnsIndexUnavailable500 ----

    @Test
    void dbTimeout_returnsIndexUnavailable500() {
        final ArtifactIndex idx = timeoutIndex();
        final Map<String, Slice> slices = new HashMap<>();
        slices.put(HOSTED, okSlice());
        slices.put(PROXY_A, okSlice());

        final GroupResolver resolver = buildResolver(
            idx, List.of(HOSTED, PROXY_A), Set.of(PROXY_A), buildNegativeCache(), slices
        );
        final Response resp = resolver.response(
            new RequestLine("GET", JAR_PATH), Headers.EMPTY, Content.EMPTY
        ).join();

        assertEquals(500, resp.status().code(),
            "DB timeout must return 500");
        assertTrue(resp.headers().stream()
                .anyMatch(h -> h.getKey().equals(FaultTranslator.HEADER_FAULT)
                    && h.getValue().equals("index-unavailable")),
            "Response must have X-Pantera-Fault: index-unavailable");
    }

    // ---- PATH B: dbFailure_returnsIndexUnavailable500 ----

    @Test
    void dbFailure_returnsIndexUnavailable500() {
        final ArtifactIndex idx = failingIndex();
        final Map<String, Slice> slices = new HashMap<>();
        slices.put(HOSTED, okSlice());
        slices.put(PROXY_A, okSlice());

        final GroupResolver resolver = buildResolver(
            idx, List.of(HOSTED, PROXY_A), Set.of(PROXY_A), buildNegativeCache(), slices
        );
        final Response resp = resolver.response(
            new RequestLine("GET", JAR_PATH), Headers.EMPTY, Content.EMPTY
        ).join();

        assertEquals(500, resp.status().code(),
            "DB failure must return 500");
        assertTrue(resp.headers().stream()
                .anyMatch(h -> h.getKey().equals(FaultTranslator.HEADER_FAULT)
                    && h.getValue().equals("index-unavailable")),
            "Response must have X-Pantera-Fault: index-unavailable");
    }

    // ---- PATH A: noProxyMembers_indexMiss_returns404 ----

    @Test
    void noProxyMembers_indexMiss_returns404() {
        final RecordingIndex idx = new RecordingIndex(Optional.of(List.of())); // miss
        final AtomicInteger hostedCount = new AtomicInteger(0);
        final NegativeCache negCache = buildNegativeCache();
        final Map<String, Slice> slices = new HashMap<>();
        slices.put(HOSTED, countingSlice(hostedCount, RsStatus.NOT_FOUND));

        final GroupResolver resolver = buildResolver(
            idx,
            List.of(HOSTED),
            Collections.emptySet(), // no proxy members
            negCache,
            slices
        );
        final Response resp = resolver.response(
            new RequestLine("GET", JAR_PATH), Headers.EMPTY, Content.EMPTY
        ).join();

        assertEquals(404, resp.status().code(),
            "Index miss with no proxy members must return 404");
        assertEquals(1, hostedCount.get(),
            "Hosted member must be probed on index miss (the index is written "
                + "asynchronously, a fresh upload may not be indexed yet)");
        final com.auto1.pantera.http.cache.NegativeCacheKey negKey =
            new com.auto1.pantera.http.cache.NegativeCacheKey(GROUP, REPO_TYPE, PARSED_NAME, PARSED_VERSION);
        assertTrue(negCache.isKnown404(negKey),
            "Negative cache must be populated");
    }

    // ---- WS8 Bug 2: a HEAD probe must never poison the negative cache ----

    @Test
    void headProbe_noProxyMembers_doesNotNegativeCache_andFollowingGetStillQueries() {
        // Counterpart to noProxyMembers_indexMiss_returns404 above, driven by
        // HEAD instead of GET. A HEAD probe (health check, scanner, routine
        // existence check) hitting the same no-proxy-members dead end must
        // NOT write a negative-cache entry -- only a GET's 404 is trusted.
        final RecordingIndex idx = new RecordingIndex(Optional.of(List.of())); // miss
        final NegativeCache negCache = buildNegativeCache();
        final GroupResolver resolver = buildResolver(
            idx,
            List.of(HOSTED),
            Collections.emptySet(), // no proxy members
            negCache,
            Map.of(HOSTED, notFoundSlice())
        );

        final Response headResp = resolver.response(
            new RequestLine("HEAD", JAR_PATH), Headers.EMPTY, Content.EMPTY
        ).join();
        assertEquals(404, headResp.status().code(),
            "HEAD with no proxy members must still return 404");
        final com.auto1.pantera.http.cache.NegativeCacheKey negKey =
            new com.auto1.pantera.http.cache.NegativeCacheKey(GROUP, REPO_TYPE, PARSED_NAME, PARSED_VERSION);
        assertFalse(negCache.isKnown404(negKey),
            "A HEAD probe 404 must NOT negative-cache");

        // A following GET must re-query rather than short-circuit off a
        // negative-cache entry the HEAD probe should never have written --
        // negativeCacheHit_returns404WithoutDbQuery above proves a poisoned
        // cache skips the index query entirely, so this is the direct
        // counter-proof that the HEAD did not poison it.
        final int callsBeforeGet = idx.locateByNameCalls.size();
        final Response getResp = resolver.response(
            new RequestLine("GET", JAR_PATH), Headers.EMPTY, Content.EMPTY
        ).join();
        assertEquals(404, getResp.status().code(),
            "GET with no proxy members still returns 404 -- there is nothing to serve it");
        assertTrue(idx.locateByNameCalls.size() > callsBeforeGet,
            "The GET must re-query the index, proving it was not short-circuited "
                + "by a HEAD-poisoned negative cache");
    }

    @Test
    void headProbe_allMembers404_doesNotNegativeCache_andFollowingGetSucceeds() {
        // Counterpart to indexMiss_allProxy404_negCachePopulated below, driven
        // by HEAD. All proxy members answer 404 to the HEAD probe; the group
        // must still answer 404 but must NOT negative-cache it. A following
        // GET for the same coordinate, now that the artifact has actually been
        // published, must succeed -- proving the HEAD never shadowed the GET.
        final RecordingIndex idx = new RecordingIndex(Optional.of(List.of())); // miss
        final NegativeCache negCache = buildNegativeCache();
        final Map<String, Slice> slices = new HashMap<>();
        slices.put(PROXY_A, notFoundThenOkSlice());

        final GroupResolver resolver = buildResolver(
            idx, List.of(PROXY_A), Set.of(PROXY_A), negCache, slices
        );

        final Response headResp = resolver.response(
            new RequestLine("HEAD", JAR_PATH), Headers.EMPTY, Content.EMPTY
        ).join();
        assertEquals(404, headResp.status().code(),
            "HEAD against a not-yet-published artifact must return 404");
        final com.auto1.pantera.http.cache.NegativeCacheKey negKey =
            new com.auto1.pantera.http.cache.NegativeCacheKey(GROUP, REPO_TYPE, PARSED_NAME, PARSED_VERSION);
        assertFalse(negCache.isKnown404(negKey),
            "A HEAD-driven all-proxies-404 must NOT negative-cache");

        final Response getResp = resolver.response(
            new RequestLine("GET", JAR_PATH), Headers.EMPTY, Content.EMPTY
        ).join();
        assertEquals(200, getResp.status().code(),
            "A following GET for the now-published artifact must succeed, "
                + "not be shadowed by a HEAD-poisoned negative cache");
    }

    // ---- Index hit + member 5xx: returns StorageUnavailable 500 ----

    @Test
    void indexHit_memberServerError_returnsStorageUnavailable() {
        final RecordingIndex idx = new RecordingIndex(Optional.of(List.of(HOSTED)));
        final Map<String, Slice> slices = new HashMap<>();
        slices.put(HOSTED, staticSlice(RsStatus.INTERNAL_ERROR));
        slices.put(PROXY_A, okSlice());

        final GroupResolver resolver = buildResolver(
            idx, List.of(HOSTED, PROXY_A), Set.of(PROXY_A), buildNegativeCache(), slices
        );
        final Response resp = resolver.response(
            new RequestLine("GET", JAR_PATH), Headers.EMPTY, Content.EMPTY
        ).join();

        assertEquals(500, resp.status().code(),
            "Index hit + member 5xx must return 500 (StorageUnavailable)");
        assertTrue(resp.headers().stream()
                .anyMatch(h -> h.getKey().equals(FaultTranslator.HEADER_FAULT)
                    && h.getValue().equals("storage-unavailable")),
            "Response must have X-Pantera-Fault: storage-unavailable");
    }

    // ---- Index hit on a proxy member: upstream fault, not storage fault ----

    // ---- Index hit on a proxy member: its cache only, then the ordered walk ----

    @Test
    void indexHitOnProxy_isReadFromItsCacheOnly() {
        final RecordingIndex idx = new RecordingIndex(Optional.of(List.of(PROXY_B)));
        final ProxyCalls named = new ProxyCalls(RsStatus.OK, RsStatus.OK);
        final AtomicInteger central = new AtomicInteger();
        final AtomicInteger hosted = new AtomicInteger();
        final Map<String, Slice> slices = new HashMap<>();
        slices.put(HOSTED, countingSlice(hosted, RsStatus.NOT_FOUND));
        slices.put(PROXY_A, countingSlice(central, RsStatus.OK));
        slices.put(PROXY_B, named);
        final Response resp = buildResolver(
            idx, List.of(HOSTED, PROXY_A, PROXY_B), Set.of(PROXY_A, PROXY_B),
            buildNegativeCache(), slices
        ).response(new RequestLine("GET", JAR_PATH), Headers.EMPTY, Content.EMPTY).join();
        MatcherAssert.assertThat(
            "the cached file is served", resp.status(), new IsEqual<>(RsStatus.OK)
        );
        MatcherAssert.assertThat(
            "the proxy the index names is asked for its cache, once",
            List.of(named.cacheOnly.get(), named.normal.get()), new IsEqual<>(List.of(1, 0))
        );
        MatcherAssert.assertThat(
            "nobody else is asked",
            List.of(hosted.get(), central.get()), new IsEqual<>(List.of(0, 0))
        );
    }

    @Test
    void indexHitOnProxy_notCached_walksTheMembersInOrder() {
        final RecordingIndex idx = new RecordingIndex(Optional.of(List.of(PROXY_B)));
        final ProxyCalls named = new ProxyCalls(RsStatus.NOT_FOUND, RsStatus.OK);
        final AtomicInteger central = new AtomicInteger();
        final AtomicInteger hosted = new AtomicInteger();
        final Map<String, Slice> slices = new HashMap<>();
        slices.put(HOSTED, countingSlice(hosted, RsStatus.NOT_FOUND));
        slices.put(PROXY_A, countingSlice(central, RsStatus.OK));
        slices.put(PROXY_B, named);
        final Response resp = buildResolver(
            idx, List.of(HOSTED, PROXY_A, PROXY_B), Set.of(PROXY_A, PROXY_B),
            buildNegativeCache(), slices
        ).response(new RequestLine("GET", JAR_PATH), Headers.EMPTY, Content.EMPTY).join();
        MatcherAssert.assertThat(
            "the file is served", resp.status(), new IsEqual<>(RsStatus.OK)
        );
        MatcherAssert.assertThat(
            "the members are walked in their order: hosted, then the first proxy, which has it",
            List.of(hosted.get(), central.get()), new IsEqual<>(List.of(1, 1))
        );
        MatcherAssert.assertThat(
            "the named proxy was asked for its cache only and never sent to its upstream",
            List.of(named.cacheOnly.get(), named.normal.get()), new IsEqual<>(List.of(1, 0))
        );
    }

    @Test
    void indexHitOnProxy_itsRefusalIsNotTheGroupsAnswer() {
        // The index matches by name: it named a proxy that blocks the version
        // (cooldown 403), while an earlier member serves it.
        final RecordingIndex idx = new RecordingIndex(Optional.of(List.of(PROXY_B)));
        final Map<String, Slice> slices = new HashMap<>();
        slices.put(PROXY_A, okSlice());
        slices.put(PROXY_B, cooldownSlice(RsStatus.FORBIDDEN, "blocked"));
        final Response resp = buildResolver(
            idx, List.of(HOSTED, PROXY_A, PROXY_B), Set.of(PROXY_A, PROXY_B),
            buildNegativeCache(), slices
        ).response(new RequestLine("GET", JAR_PATH), Headers.EMPTY, Content.EMPTY).join();
        MatcherAssert.assertThat(
            resp.status(), new IsEqual<>(RsStatus.OK)
        );
    }

    @Test
    void indexHitOnProxy_whoseUpstreamIsDown_isServedByAnotherMember() {
        // The index named a proxy whose upstream circuit is open, while an
        // earlier member serves the file.
        final RecordingIndex idx = new RecordingIndex(Optional.of(List.of(PROXY_B)));
        final Map<String, Slice> slices = new HashMap<>();
        slices.put(PROXY_A, okSlice());
        slices.put(PROXY_B, circuitOpenSlice("17"));
        final Response resp = buildResolver(
            idx, List.of(HOSTED, PROXY_A, PROXY_B), Set.of(PROXY_A, PROXY_B),
            buildNegativeCache(), slices
        ).response(new RequestLine("GET", JAR_PATH), Headers.EMPTY, Content.EMPTY).join();
        MatcherAssert.assertThat(
            resp.status(), new IsEqual<>(RsStatus.OK)
        );
    }

    @Test
    void indexHitOnProxy_fileThatExistsNowhere_isNotFoundNotAServerError() {
        // Only the name is indexed. The named proxy cannot be reached and no
        // member has this file: the build tool gets its 404.
        final RecordingIndex idx = new RecordingIndex(Optional.of(List.of(PROXY_B)));
        final NegativeCache negCache = buildNegativeCache();
        final Map<String, Slice> slices = new HashMap<>();
        slices.put(PROXY_B, circuitOpenSlice("17"));
        final Response resp = buildResolver(
            idx, List.of(HOSTED, PROXY_A, PROXY_B), Set.of(PROXY_A, PROXY_B), negCache, slices
        ).response(new RequestLine("GET", JAR_PATH), Headers.EMPTY, Content.EMPTY).join();
        MatcherAssert.assertThat(
            "the other members said not found, and the one that could not answer is a proxy",
            resp.status(), new IsEqual<>(RsStatus.NOT_FOUND)
        );
        MatcherAssert.assertThat(
            "the 404 is not remembered: the file may exist on the unreachable upstream",
            negCache.isKnown404(new com.auto1.pantera.http.cache.NegativeCacheKey(
                GROUP, REPO_TYPE, PARSED_NAME, PARSED_VERSION)),
            new IsEqual<>(false)
        );
    }

    @Test
    void indexHitOnProxy_failingUpstream_isNotFoundWhenAnotherMemberSaysSo() {
        final RecordingIndex idx = new RecordingIndex(Optional.of(List.of(PROXY_A)));
        final Map<String, Slice> slices = new HashMap<>();
        slices.put(PROXY_A, staticSlice(RsStatus.BAD_GATEWAY));
        final Response resp = buildResolver(
            idx, List.of(HOSTED, PROXY_A), Set.of(PROXY_A), buildNegativeCache(), slices
        ).response(new RequestLine("GET", JAR_PATH), Headers.EMPTY, Content.EMPTY).join();
        MatcherAssert.assertThat(
            "an unreachable proxy does not fail the group when a member said not found",
            resp.status(), new IsEqual<>(RsStatus.NOT_FOUND)
        );
    }

    @Test
    void indexHitOnProxy_onlyMember_isAskedNormallyAfterItsCacheMiss() {
        final RecordingIndex idx = new RecordingIndex(Optional.of(List.of(PROXY_A)));
        final ProxyCalls named = new ProxyCalls(RsStatus.NOT_FOUND, RsStatus.OK);
        final Map<String, Slice> slices = new HashMap<>();
        slices.put(PROXY_A, named);
        final Response resp = buildResolver(
            idx, List.of(HOSTED, PROXY_A), Set.of(PROXY_A), buildNegativeCache(), slices
        ).response(new RequestLine("GET", JAR_PATH), Headers.EMPTY, Content.EMPTY).join();
        MatcherAssert.assertThat(
            "the file is fetched from the upstream", resp.status(), new IsEqual<>(RsStatus.OK)
        );
        MatcherAssert.assertThat(
            "first its cache, then, in the walk, the proxy itself",
            List.of(named.cacheOnly.get(), named.normal.get()), new IsEqual<>(List.of(1, 1))
        );
    }

    @Test
    void indexHitOnHostedAndProxy_hostedDrift_isServedFromTheProxysCache() {
        final RecordingIndex idx = new RecordingIndex(Optional.of(List.of(HOSTED, PROXY_A)));
        final ProxyCalls named = new ProxyCalls(RsStatus.OK, RsStatus.OK);
        final Map<String, Slice> slices = new HashMap<>();
        slices.put(PROXY_A, named);
        final Response resp = buildResolver(
            idx, List.of(HOSTED, PROXY_A), Set.of(PROXY_A), buildNegativeCache(), slices
        ).response(new RequestLine("GET", JAR_PATH), Headers.EMPTY, Content.EMPTY).join();
        MatcherAssert.assertThat(
            "served", resp.status(), new IsEqual<>(RsStatus.OK)
        );
        MatcherAssert.assertThat(
            "from the proxy's cache",
            List.of(named.cacheOnly.get(), named.normal.get()), new IsEqual<>(List.of(1, 0))
        );
    }

    @Test
    void indexHitOnProxy_cacheHitPinsNoSiblingToIt() {
        // A pin would send the artifact's other files to this proxy as
        // ordinary requests; a name match is no reason to prefer it.
        final RecordingIndex idx = new RecordingIndex(Optional.of(List.of(PROXY_B)));
        final ProxyCalls named = new ProxyCalls(RsStatus.OK, RsStatus.NOT_FOUND);
        final Map<String, Slice> slices = new HashMap<>();
        slices.put(PROXY_B, named);
        final GroupResolver resolver = buildResolver(
            idx, List.of(HOSTED, PROXY_A, PROXY_B), Set.of(PROXY_A, PROXY_B),
            buildNegativeCache(), slices
        );
        resolver.response(new RequestLine("GET", JAR_PATH), Headers.EMPTY, Content.EMPTY).join();
        resolver.response(
            new RequestLine("GET", JAR_PATH.replace(".jar", ".pom")), Headers.EMPTY, Content.EMPTY
        ).join();
        MatcherAssert.assertThat(
            "the sibling file is looked up again, not sent to the proxy as a pinned read",
            List.of(idx.locateByNameCalls.size(), named.normal.get()),
            new IsEqual<>(List.of(2, 0))
        );
    }

    @Test
    void memberRejectingTheMethodIsSkippedWithoutConviction() {
        final AutoBlockRegistry registry = new AutoBlockRegistry(
            new AutoBlockSettings(
                0.5, 1, 30, Duration.ofSeconds(60), Duration.ofMinutes(5))
        );
        final MemberSlice proxy = new MemberSlice(
            PROXY_A, staticSlice(RsStatus.METHOD_NOT_ALLOWED), registry, true
        );
        final GroupResolver resolver = new GroupResolver(
            GROUP,
            List.of(new MemberSlice(HOSTED, notFoundSlice(), false), proxy),
            Collections.emptyList(),
            Optional.of(new RecordingIndex(Optional.of(List.of(PROXY_A)))),
            REPO_TYPE,
            Set.of(PROXY_A),
            buildNegativeCache(),
            java.util.concurrent.ForkJoinPool.commonPool()
        );
        final Response resp = resolver.response(
            new RequestLine("HEAD", JAR_PATH), Headers.EMPTY, Content.EMPTY
        ).join();
        MatcherAssert.assertThat(
            "a member that cannot answer the method is not a server fault",
            resp.status(), new IsEqual<>(RsStatus.NOT_FOUND)
        );
        MatcherAssert.assertThat(
            "the member is not convicted for rejecting the method",
            proxy.isCircuitOpen(), new IsEqual<>(false)
        );
    }

    @Test
    void membersAreResolvedPerRequestSoConfigChangesApply() {
        final AtomicInteger generation = new AtomicInteger(0);
        final SliceResolver resolver = (name, port, depth) -> {
            final int gen = generation.get();
            return (line, headers, body) -> CompletableFuture.completedFuture(
                ResponseBuilder.ok().textBody("gen-" + gen).build()
            );
        };
        final GroupResolver group = new GroupResolver(
            resolver, GROUP, List.of(PROXY_A), 8080, 0, 10L,
            Collections.emptyList(), Optional.empty(), Set.of(PROXY_A), REPO_TYPE,
            buildNegativeCache(), null, Runnable::run
        );
        group.response(new RequestLine("GET", JAR_PATH), Headers.EMPTY, Content.EMPTY)
            .join().body().asString();
        generation.set(1);
        MatcherAssert.assertThat(
            "the group serves through the member's current slice",
            group.response(new RequestLine("GET", JAR_PATH), Headers.EMPTY, Content.EMPTY)
                .join().body().asString(),
            new IsEqual<>("gen-1")
        );
    }

    // ---- No index configured: full two-phase fanout ----

    @Test
    void noIndex_fullTwoPhaseFanout() {
        final AtomicInteger hostedCount = new AtomicInteger(0);
        final AtomicInteger proxyCount = new AtomicInteger(0);
        final Map<String, Slice> slices = new HashMap<>();
        slices.put(HOSTED, countingSlice(hostedCount, RsStatus.OK));
        slices.put(PROXY_A, countingSlice(proxyCount, RsStatus.OK));

        final GroupResolver resolver = buildResolver(
            null, // no index
            List.of(HOSTED, PROXY_A),
            Set.of(PROXY_A),
            buildNegativeCache(),
            slices
        );
        final Response resp = resolver.response(
            new RequestLine("GET", JAR_PATH), Headers.EMPTY, Content.EMPTY
        ).join();

        assertEquals(200, resp.status().code(),
            "Full two-phase fanout must return 200 when a member serves");
        assertTrue(hostedCount.get() > 0,
            "Hosted member must be queried in full fanout");
    }

    // ---- Metadata URL (unparseable) skips index, does full fanout ----

    @Test
    void metadataUrl_skipsIndex_fullFanout() {
        final RecordingIndex idx = new RecordingIndex(Optional.of(List.of(HOSTED)));
        final AtomicInteger memberCount = new AtomicInteger(0);
        final Map<String, Slice> slices = new HashMap<>();
        slices.put("member-a", countingSlice(memberCount, RsStatus.OK));
        slices.put("member-b", countingSlice(new AtomicInteger(0), RsStatus.OK));

        final GroupResolver resolver = buildResolver(
            idx,
            List.of("member-a", "member-b"),
            Set.of("member-a"),
            buildNegativeCache(),
            slices,
            "helm-group"
        );
        // /index.yaml is unparseable for helm
        final Response resp = resolver.response(
            new RequestLine("GET", "/index.yaml"), Headers.EMPTY, Content.EMPTY
        ).join();

        assertTrue(idx.locateByNameCalls.isEmpty(),
            "locateByName must NOT be called for metadata URL");
    }

    // ---- Mixed 404 + 5xx in proxy fanout: a 404 nobody remembers ----

    @Test
    void failedProxyDoesNotTurnNotFoundIntoAServerError() {
        final RecordingIndex idx = new RecordingIndex(Optional.of(List.of())); // miss
        final Map<String, Slice> slices = new HashMap<>();
        slices.put(PROXY_A, notFoundSlice());
        slices.put(PROXY_B, staticSlice(RsStatus.INTERNAL_ERROR));
        final NegativeCache negCache = buildNegativeCache();
        final GroupResolver resolver = buildResolver(
            idx,
            List.of(PROXY_A, PROXY_B),
            Set.of(PROXY_A, PROXY_B),
            negCache,
            slices
        );
        final Response resp = resolver.response(
            new RequestLine("GET", JAR_PATH), Headers.EMPTY, Content.EMPTY
        ).join();
        MatcherAssert.assertThat(
            "one proxy says not found, the other failed: the group says not found",
            resp.status(), new IsEqual<>(RsStatus.NOT_FOUND)
        );
        MatcherAssert.assertThat(
            "marked so that an outer group does not remember it",
            resp.headers().values(SKIP).isEmpty(), new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "and not remembered here: the failed proxy may have the file",
            negCache.isKnown404(new com.auto1.pantera.http.cache.NegativeCacheKey(
                GROUP, REPO_TYPE, PARSED_NAME, PARSED_VERSION)),
            new IsEqual<>(false)
        );
    }

    @Test
    void failedHostedMemberKeepsTheServerError() {
        // The hosted member may hold the file: its failure is not softened
        // by the proxy that says "not found".
        final Map<String, Slice> slices = new HashMap<>();
        slices.put(HOSTED, staticSlice(RsStatus.INTERNAL_ERROR));
        slices.put(PROXY_A, notFoundSlice());
        final Response resp = buildResolver(
            new RecordingIndex(Optional.of(List.of())),
            List.of(HOSTED, PROXY_A), Set.of(PROXY_A), buildNegativeCache(), slices
        ).response(new RequestLine("GET", JAR_PATH), Headers.EMPTY, Content.EMPTY).join();
        MatcherAssert.assertThat(
            resp.status().serverError(), new IsEqual<>(true)
        );
    }

    @Test
    void groupOfUnreachableProxiesOnlyStaysUnavailable() {
        // Nobody said "not found": every member failed.
        final Map<String, Slice> slices = new HashMap<>();
        slices.put(PROXY_A, staticSlice(RsStatus.BAD_GATEWAY));
        slices.put(PROXY_B, staticSlice(RsStatus.SERVICE_UNAVAILABLE));
        final Response resp = buildResolver(
            new RecordingIndex(Optional.of(List.of())),
            List.of(PROXY_A, PROXY_B), Set.of(PROXY_A, PROXY_B),
            buildNegativeCache(), slices
        ).response(new RequestLine("GET", JAR_PATH), Headers.EMPTY, Content.EMPTY).join();
        MatcherAssert.assertThat(
            resp.status().serverError(), new IsEqual<>(true)
        );
    }

    // ---- HEAD request works like GET ----

    @Test
    void headRequestWorks() {
        final RecordingIndex idx = new RecordingIndex(Optional.of(List.of(HOSTED)));
        final Map<String, Slice> slices = new HashMap<>();
        slices.put(HOSTED, okSlice());
        slices.put(PROXY_A, okSlice());

        final GroupResolver resolver = buildResolver(
            idx, List.of(HOSTED, PROXY_A), Set.of(PROXY_A), buildNegativeCache(), slices
        );
        final Response resp = resolver.response(
            new RequestLine("HEAD", JAR_PATH), Headers.EMPTY, Content.EMPTY
        ).join();

        assertEquals(200, resp.status().code(),
            "HEAD must be handled like GET");
    }

    // ---- Non-GET/HEAD/POST returns 405 ----

    @Test
    void putReturns405() {
        final Map<String, Slice> slices = Map.of(HOSTED, okSlice());
        final GroupResolver resolver = buildResolver(
            null, List.of(HOSTED), Collections.emptySet(),
            buildNegativeCache(), slices
        );
        final Response resp = resolver.response(
            new RequestLine("PUT", JAR_PATH), Headers.EMPTY, Content.EMPTY
        ).join();

        assertEquals(405, resp.status().code(),
            "PUT must return 405 Method Not Allowed");
    }

    // ---- Empty members returns 404 ----

    @Test
    void emptyMembersReturns404() {
        final GroupResolver resolver = new GroupResolver(
            GROUP,
            Collections.emptyList(),
            Collections.emptyList(),
            Optional.empty(),
            REPO_TYPE,
            Collections.emptySet(),
            buildNegativeCache(),
            java.util.concurrent.ForkJoinPool.commonPool()
        );
        final Response resp = resolver.response(
            new RequestLine("GET", JAR_PATH), Headers.EMPTY, Content.EMPTY
        ).join();

        assertEquals(404, resp.status().code(),
            "Empty members must return 404");
    }

    // ---- Single-member smoke (sequential is the only fanout mode in v2.2.0+) ----

    @Test
    void singleMemberWithArtifactSucceeds() throws Exception {
        final byte[] payload = "ok".getBytes();
        final Slice only = (line, headers, body) ->
            CompletableFuture.completedFuture(ResponseBuilder.ok().body(payload).build());
        final List<MemberSlice> members = List.of(
            new MemberSlice("only", only, true)
        );
        final GroupResolver resolver = new GroupResolver(
            GROUP,
            members,
            Collections.emptyList(),
            Optional.empty(),
            REPO_TYPE,
            Set.of("only"),
            buildNegativeCache(),
            java.util.concurrent.ForkJoinPool.commonPool()
        );
        final Response resp = resolver.response(
            new RequestLine("GET", JAR_PATH), Headers.EMPTY, Content.EMPTY
        ).join();
        assertEquals(200, resp.status().code());
        assertArrayEquals(payload, resp.body().asBytes());
    }

    // ---- Breaker-cascade fixes: marker skip, 503 terminal, cache-only probe ----

    @Test
    void circuitMarker502_skipsWithoutConviction_nextMemberServes() {
        final RecordingIndex idx = new RecordingIndex(Optional.of(List.of())); // miss
        final Map<String, Slice> slices = new HashMap<>();
        slices.put(PROXY_A, circuitOpenSlice("17"));
        slices.put(PROXY_B, okSlice());

        final GroupResolver resolver = buildResolver(
            idx, List.of(PROXY_A, PROXY_B), Set.of(PROXY_A, PROXY_B),
            buildNegativeCache(), slices
        );
        final Response resp = resolver.response(
            new RequestLine("GET", JAR_PATH), Headers.EMPTY, Content.EMPTY
        ).join();

        assertEquals(200, resp.status().code(),
            "A marker-502 member must be skipped and the next member must serve");
    }

    @Test
    void allMembersCircuitMarker_returns503RetryAfter_notNegativeCached() {
        final RecordingIndex idx = new RecordingIndex(Optional.of(List.of())); // miss
        final NegativeCache negCache = buildNegativeCache();
        final Map<String, Slice> slices = new HashMap<>();
        slices.put(PROXY_A, circuitOpenSlice("17"));
        slices.put(PROXY_B, circuitOpenSlice("9"));

        final GroupResolver resolver = buildResolver(
            idx, List.of(PROXY_A, PROXY_B), Set.of(PROXY_A, PROXY_B), negCache, slices
        );
        final Response resp = resolver.response(
            new RequestLine("GET", JAR_PATH), Headers.EMPTY, Content.EMPTY
        ).join();

        assertEquals(503, resp.status().code(),
            "All-members-circuit-open must be 503 (temporarily unavailable), never 404");
        assertEquals(List.of("17"),
            resp.headers().values("Retry-After"),
            "Retry-After must carry the largest hint seen across skipped members");
        assertFalse(
            resp.headers().values(
                com.auto1.pantera.http.UpstreamCircuitOpenException.HEADER
            ).isEmpty(),
            "The 503 terminal must carry the circuit-open marker");
        final com.auto1.pantera.http.cache.NegativeCacheKey negKey =
            new com.auto1.pantera.http.cache.NegativeCacheKey(
                GROUP, REPO_TYPE, PARSED_NAME, PARSED_VERSION);
        assertFalse(negCache.isKnown404(negKey),
            "Circuit-skip terminal must NOT poison the negative cache");
    }

    @Test
    void memberWithoutAFreePermitIsSkippedWithoutConviction() {
        // 2026-11-17: the refusals of a proxy's bulkhead were counted as
        // failures of that member and opened its breaker twice.
        final AutoBlockRegistry registry = new AutoBlockRegistry(
            new AutoBlockSettings(
                0.5, 1, 30, Duration.ofSeconds(60), Duration.ofMinutes(5))
        );
        final MemberSlice busy = new MemberSlice(
            PROXY_A, bulkheadFullSlice("17"), registry, true
        );
        final NegativeCache negCache = buildNegativeCache();
        final GroupResolver resolver = new GroupResolver(
            GROUP,
            List.of(new MemberSlice(HOSTED, notFoundSlice(), false), busy),
            Collections.emptyList(),
            Optional.of(new RecordingIndex(Optional.of(List.of()))),
            REPO_TYPE,
            Set.of(PROXY_A),
            negCache,
            java.util.concurrent.ForkJoinPool.commonPool()
        );
        final Response resp = resolver.response(
            new RequestLine("GET", JAR_PATH), Headers.EMPTY, Content.EMPTY
        ).join();
        MatcherAssert.assertThat(
            "a member that could not be asked makes the artifact temporarily unavailable",
            resp.status(), new IsEqual<>(RsStatus.SERVICE_UNAVAILABLE)
        );
        MatcherAssert.assertThat(
            "the member's Retry-After reaches the client",
            resp.headers().values("Retry-After"), new IsEqual<>(List.of("17"))
        );
        MatcherAssert.assertThat(
            "nothing is negative-cached",
            negCache.isKnown404(new com.auto1.pantera.http.cache.NegativeCacheKey(
                GROUP, REPO_TYPE, PARSED_NAME, PARSED_VERSION)),
            new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "the member is not convicted for having no free permit",
            busy.isCircuitOpen(), new IsEqual<>(false)
        );
    }

    @Test
    void memberWithoutAFreePermitIsSkippedAndTheNextMemberServes() {
        final RecordingIndex idx = new RecordingIndex(Optional.of(List.of()));
        final Map<String, Slice> slices = new HashMap<>();
        slices.put(PROXY_A, bulkheadFullSlice("17"));
        slices.put(PROXY_B, okSlice());
        final GroupResolver resolver = buildResolver(
            idx, List.of(PROXY_A, PROXY_B), Set.of(PROXY_A, PROXY_B),
            buildNegativeCache(), slices
        );
        MatcherAssert.assertThat(
            resolver.response(
                new RequestLine("GET", JAR_PATH), Headers.EMPTY, Content.EMPTY
            ).join().status(),
            new IsEqual<>(RsStatus.OK)
        );
    }

    @Test
    void groupNotFoundSaysWhenAMemberAnsweredFromItsNegativeCache() {
        // Every member answers 404. One of them did not ask its upstream:
        // the access record of the group's 404 must say so.
        final RecordingIndex idx = new RecordingIndex(Optional.of(List.of()));
        final Map<String, Slice> slices = new HashMap<>();
        slices.put(PROXY_A, reasonedSlice(RsStatus.NOT_FOUND, "negative_cache"));
        slices.put(PROXY_B, reasonedSlice(RsStatus.NOT_FOUND, "upstream_status_404"));
        final Response answer = new com.auto1.pantera.http.slice.ReasonSlice(
            buildResolver(
                idx, List.of(PROXY_A, PROXY_B), Set.of(PROXY_A, PROXY_B),
                buildNegativeCache(), slices
            )
        ).response(new RequestLine("GET", JAR_PATH), Headers.EMPTY, Content.EMPTY).join();
        MatcherAssert.assertThat(
            "the group answers 404",
            answer.status(), new IsEqual<>(RsStatus.NOT_FOUND)
        );
        MatcherAssert.assertThat(
            "and names the cached answer of its member as the reason",
            new com.auto1.pantera.http.log.AnswerReason(answer).token(),
            new IsEqual<>(Optional.of("negative_cache"))
        );
    }

    @Test
    void groupFailureIsExplainedByTheMemberThatFailed() {
        final RecordingIndex idx = new RecordingIndex(Optional.of(List.of()));
        final Map<String, Slice> slices = new HashMap<>();
        slices.put(PROXY_A, reasonedSlice(RsStatus.BAD_GATEWAY, "connection_closed"));
        slices.put(PROXY_B, reasonedSlice(RsStatus.NOT_FOUND, "upstream_status_404"));
        final Response answer = new com.auto1.pantera.http.slice.ReasonSlice(
            buildResolver(
                idx, List.of(PROXY_A, PROXY_B), Set.of(PROXY_A, PROXY_B),
                buildNegativeCache(), slices
            )
        ).response(new RequestLine("GET", JAR_PATH), Headers.EMPTY, Content.EMPTY).join();
        MatcherAssert.assertThat(
            "the other proxy said not found, so the group does",
            answer.status(), new IsEqual<>(RsStatus.NOT_FOUND)
        );
        MatcherAssert.assertThat(
            "but its reason is how the member's upstream call failed, not not_found",
            new com.auto1.pantera.http.log.AnswerReason(answer).token(),
            new IsEqual<>(Optional.of("connection_closed"))
        );
    }

    @Test
    void groupNegativeCacheHitIsNamed() {
        final RecordingIndex idx = new RecordingIndex(Optional.of(List.of()));
        final Map<String, Slice> slices = new HashMap<>();
        slices.put(PROXY_A, reasonedSlice(RsStatus.NOT_FOUND, "upstream_status_404"));
        final Slice group = new com.auto1.pantera.http.slice.ReasonSlice(
            buildResolver(
                idx, List.of(PROXY_A), Set.of(PROXY_A), buildNegativeCache(), slices
            )
        );
        final Response first = group.response(
            new RequestLine("GET", JAR_PATH), Headers.EMPTY, Content.EMPTY
        ).join();
        final Response second = group.response(
            new RequestLine("GET", JAR_PATH), Headers.EMPTY, Content.EMPTY
        ).join();
        MatcherAssert.assertThat(
            "the first 404 is the member's upstream answer",
            new com.auto1.pantera.http.log.AnswerReason(first).token(),
            new IsEqual<>(Optional.of("upstream_status_404"))
        );
        MatcherAssert.assertThat(
            "the second is the group's own negative cache",
            new com.auto1.pantera.http.log.AnswerReason(second).token(),
            new IsEqual<>(Optional.of("negative_cache"))
        );
    }

    @Test
    void blockedMember_cacheOnlyProbe_servesWarmCache() {
        final java.util.concurrent.atomic.AtomicBoolean sawCacheOnly =
            new java.util.concurrent.atomic.AtomicBoolean(false);
        final Slice blockedSlice = (line, headers, body) -> {
            final boolean cacheOnly = !headers.values(
                com.auto1.pantera.http.cache.BaseCachedProxySlice.CACHE_ONLY_HEADER
            ).isEmpty();
            sawCacheOnly.set(cacheOnly);
            if (cacheOnly) {
                return CompletableFuture.completedFuture(
                    ResponseBuilder.ok().body("warm".getBytes()).build());
            }
            return CompletableFuture.completedFuture(
                ResponseBuilder.from(RsStatus.INTERNAL_ERROR).build());
        };
        final GroupResolver resolver = resolverWithBlockedMember(blockedSlice, null);
        final Response resp = resolver.response(
            new RequestLine("GET", JAR_PATH), Headers.EMPTY, Content.EMPTY
        ).join();

        assertEquals(200, resp.status().code(),
            "A circuit-open member must still serve from its warm cache");
        assertTrue(sawCacheOnly.get(),
            "The probe of a circuit-open member must carry the cache-only header");
    }

    @Test
    void blockedMember_cacheOnlyMiss_terminal503WithBlockRemainder() {
        final NegativeCache negCache = buildNegativeCache();
        final GroupResolver resolver = resolverWithBlockedMember(notFoundSlice(), negCache);
        final Response resp = resolver.response(
            new RequestLine("GET", JAR_PATH), Headers.EMPTY, Content.EMPTY
        ).join();

        assertEquals(503, resp.status().code(),
            "Blocked member with a cold cache must produce 503, not 404");
        final List<String> retry = resp.headers().values("Retry-After");
        assertFalse(retry.isEmpty(), "503 must carry Retry-After");
        assertTrue(Long.parseLong(retry.get(0)) >= 5L,
            "Retry-After must be at least the 5s floor");
        final com.auto1.pantera.http.cache.NegativeCacheKey negKey =
            new com.auto1.pantera.http.cache.NegativeCacheKey(
                GROUP, REPO_TYPE, PARSED_NAME, PARSED_VERSION);
        assertFalse(negCache.isKnown404(negKey),
            "Cache-only miss on a blocked member must NOT poison the negative cache");
    }

    // ---- Member 4xx is a refusal, not an outage ----

    @Test
    void member409_skipsWithoutConviction_nextMemberServes() {
        final AutoBlockRegistry registry = tripOnFirstFailureRegistry();
        final GroupResolver resolver = resolverWithRegistry(
            registry, staticSlice(RsStatus.CONFLICT), okSlice(), buildNegativeCache()
        );
        final Response resp = resolver.response(
            new RequestLine("GET", JAR_PATH), Headers.EMPTY, Content.EMPTY
        ).join();

        assertEquals(200, resp.status().code(),
            "A member answering 409 must be skipped and the next member must serve");
        assertFalse(registry.isBlocked(PROXY_A),
            "A member 4xx must not convict the member on the group breaker");
    }

    @Test
    void member409_restNotFound_unverified404_notNegativeCached() {
        final AutoBlockRegistry registry = tripOnFirstFailureRegistry();
        final NegativeCache negCache = buildNegativeCache();
        final GroupResolver resolver = resolverWithRegistry(
            registry, staticSlice(RsStatus.CONFLICT), notFoundSlice(), negCache
        );
        final Response resp = resolver.response(
            new RequestLine("GET", JAR_PATH), Headers.EMPTY, Content.EMPTY
        ).join();

        assertEquals(404, resp.status().code(),
            "A 409 plus 404s is a miss, not a 502 outage");
        assertFalse(
            resp.headers().values(NegativeCache.SKIP_HEADER).isEmpty(),
            "The 404 must carry the negative-cache skip marker");
        assertFalse(registry.isBlocked(PROXY_A),
            "A member 4xx must not convict the member on the group breaker");
        assertFalse(
            negCache.isKnown404(new com.auto1.pantera.http.cache.NegativeCacheKey(
                GROUP, REPO_TYPE, PARSED_NAME, PARSED_VERSION)),
            "A walk that saw a member 4xx must NOT poison the negative cache");
    }

    @Test
    void member5xx_stillConvicts() {
        final AutoBlockRegistry registry = tripOnFirstFailureRegistry();
        final GroupResolver resolver = resolverWithRegistry(
            registry, staticSlice(RsStatus.INTERNAL_ERROR), notFoundSlice(),
            buildNegativeCache()
        );
        final Response resp = resolver.response(
            new RequestLine("GET", JAR_PATH), Headers.EMPTY, Content.EMPTY
        ).join();

        assertEquals(404, resp.status().code(),
            "The other proxy said not found: the failed one does not fail the group");
        assertTrue(registry.isBlocked(PROXY_A),
            "A genuine member 5xx still convicts the member");
    }

    @Test
    void failureOfOneRemoteOfAProxyDoesNotConvictTheMember() {
        // PROXY_A has two remotes: one says "not found", the other times
        // out. Its 502 stands, but the member is not blocked: its first
        // remote still serves everything it has.
        final AutoBlockRegistry registry = tripOnFirstFailureRegistry();
        final Slice proxy = new com.auto1.pantera.http.group.RaceSlice(
            notFoundSlice(),
            (line, headers, body) -> CompletableFuture.failedFuture(
                new java.util.concurrent.TimeoutException("idle timeout")
            )
        );
        final GroupResolver resolver = resolverWithRegistry(
            registry, proxy, notFoundSlice(), buildNegativeCache()
        );
        final Response resp = resolver.response(
            new RequestLine("GET", JAR_PATH), Headers.EMPTY, Content.EMPTY
        ).join();
        MatcherAssert.assertThat(
            "the other member said not found, so the group does",
            resp.status(), new IsEqual<>(RsStatus.NOT_FOUND)
        );
        MatcherAssert.assertThat(
            "without anyone remembering it: a remote did not answer",
            resp.headers().values(SKIP).isEmpty(), new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "the member is not blocked for the failure of one remote",
            registry.isBlocked(PROXY_A), new IsEqual<>(false)
        );
    }

    @Test
    void failureOfEveryRemoteOfAProxyStillConvictsTheMember() {
        final AutoBlockRegistry registry = tripOnFirstFailureRegistry();
        final Slice proxy = new com.auto1.pantera.http.group.RaceSlice(
            staticSlice(RsStatus.SERVICE_UNAVAILABLE),
            (line, headers, body) -> CompletableFuture.failedFuture(
                new java.util.concurrent.TimeoutException("idle timeout")
            )
        );
        resolverWithRegistry(
            registry, proxy, notFoundSlice(), buildNegativeCache()
        ).response(new RequestLine("GET", JAR_PATH), Headers.EMPTY, Content.EMPTY).join();
        MatcherAssert.assertThat(
            registry.isBlocked(PROXY_A), new IsEqual<>(true)
        );
    }

    @Test
    void notFoundOfAGroupWithASkippedMemberIsExplainedByTheSkip() {
        // PROXY_A is blocked by the group's breaker and is skipped without
        // an answer; PROXY_B's upstream refused the request with a 401.
        // The 503 is caused by the member that was not asked.
        final AutoBlockRegistry registry = tripOnFirstFailureRegistry();
        registry.recordFailure(PROXY_A);
        final Response answer = new com.auto1.pantera.http.slice.ReasonSlice(
            resolverWithRegistry(
                registry, notFoundSlice(),
                reasonedSlice(RsStatus.NOT_FOUND, "upstream_status_401"),
                buildNegativeCache()
            )
        ).response(new RequestLine("GET", JAR_PATH), Headers.EMPTY, Content.EMPTY).join();
        MatcherAssert.assertThat(
            "the member that answered said not found, so the group does",
            answer.status(), new IsEqual<>(RsStatus.NOT_FOUND)
        );
        MatcherAssert.assertThat(
            "the reason is the open circuit, not the other member's 401",
            new com.auto1.pantera.http.log.AnswerReason(answer).token(),
            new IsEqual<>(Optional.of("circuit_open"))
        );
    }

    /**
     * Registry that blocks a member on its first recorded failure.
     */
    private static AutoBlockRegistry tripOnFirstFailureRegistry() {
        return new AutoBlockRegistry(
            new AutoBlockSettings(
                0.5, 1, 30, Duration.ofSeconds(60), Duration.ofMinutes(5))
        );
    }

    /**
     * Two-proxy resolver (PROXY_A then PROXY_B) sharing one registry.
     */
    private static GroupResolver resolverWithRegistry(
        final AutoBlockRegistry registry, final Slice first, final Slice second,
        final NegativeCache negCache
    ) {
        return new GroupResolver(
            GROUP,
            List.of(
                new MemberSlice(PROXY_A, first, registry, true),
                new MemberSlice(PROXY_B, second, registry, true)
            ),
            Collections.emptyList(),
            Optional.of(new RecordingIndex(Optional.of(List.of()))),
            REPO_TYPE,
            Set.of(PROXY_A, PROXY_B),
            negCache,
            java.util.concurrent.ForkJoinPool.commonPool()
        );
    }

    /**
     * A member answering with a status and the reason its own
     * {@code ReasonSlice} would have put on the answer.
     */
    private static Slice reasonedSlice(final RsStatus status, final String reason) {
        return (line, headers, body) -> CompletableFuture.completedFuture(
            new com.auto1.pantera.http.log.AnswerReason(ResponseBuilder.from(status).build())
                .stamped(reason)
        );
    }

    /**
     * Build a resolver whose single proxy member has its group-layer
     * circuit BLOCKED (one failure against a min-calls=1 registry).
     */
    private static GroupResolver resolverWithBlockedMember(
        final Slice slice, final NegativeCache negCache
    ) {
        final AutoBlockRegistry registry = new AutoBlockRegistry(
            new AutoBlockSettings(
                0.5, 1, 30, Duration.ofSeconds(60), Duration.ofMinutes(5))
        );
        registry.recordFailure(PROXY_A);
        final List<MemberSlice> members = List.of(
            new MemberSlice(PROXY_A, slice, registry, true)
        );
        return new GroupResolver(
            GROUP,
            members,
            Collections.emptyList(),
            Optional.of(new RecordingIndex(Optional.of(List.of()))),
            REPO_TYPE,
            Set.of(PROXY_A),
            negCache == null ? buildNegativeCache() : negCache,
            java.util.concurrent.ForkJoinPool.commonPool()
        );
    }

    private static Slice bulkheadFullSlice(final String retryAfter) {
        return (line, headers, body) ->
            CompletableFuture.completedFuture(
                ResponseBuilder.from(RsStatus.SERVICE_UNAVAILABLE)
                    .header("Retry-After", retryAfter)
                    .header("X-Pantera-Bulkhead-Overflow", "true")
                    .build()
            );
    }

    private static Slice circuitOpenSlice(final String retryAfter) {
        return (line, headers, body) ->
            CompletableFuture.completedFuture(
                ResponseBuilder.from(RsStatus.BAD_GATEWAY)
                    .header(com.auto1.pantera.http.UpstreamCircuitOpenException.HEADER, "true")
                    .header("Retry-After", retryAfter)
                    .build()
            );
    }

    // ---- Helpers ----

    private GroupResolver buildResolver(
        final ArtifactIndex idx,
        final List<String> memberNames,
        final Set<String> proxyMemberNames,
        final NegativeCache negCache,
        final Map<String, Slice> sliceMap
    ) {
        return buildResolver(idx, memberNames, proxyMemberNames, negCache, sliceMap, REPO_TYPE);
    }

    private GroupResolver buildResolver(
        final ArtifactIndex idx,
        final List<String> memberNames,
        final Set<String> proxyMemberNames,
        final NegativeCache negCache,
        final Map<String, Slice> sliceMap,
        final String repoType
    ) {
        final List<MemberSlice> members = memberNames.stream()
            .map(name -> {
                final Slice s = sliceMap.getOrDefault(name,
                    (line, headers, body) ->
                        CompletableFuture.completedFuture(ResponseBuilder.notFound().build()));
                return new MemberSlice(name, s, proxyMemberNames.contains(name));
            })
            .toList();
        return new GroupResolver(
            GROUP,
            members,
            Collections.emptyList(),
            idx != null ? Optional.of(idx) : Optional.empty(),
            repoType,
            proxyMemberNames,
            negCache,
            java.util.concurrent.ForkJoinPool.commonPool()
        );
    }

    private static NegativeCache buildNegativeCache() {
        final NegativeCacheConfig config = new NegativeCacheConfig(
            Duration.ofMinutes(5),
            10_000,
            false,
            NegativeCacheConfig.DEFAULT_L1_MAX_SIZE,
            NegativeCacheConfig.DEFAULT_L1_TTL,
            NegativeCacheConfig.DEFAULT_L2_MAX_SIZE,
            NegativeCacheConfig.DEFAULT_L2_TTL
        );
        return new NegativeCache(config);
    }

    private static Slice okSlice() {
        return (line, headers, body) ->
            CompletableFuture.completedFuture(ResponseBuilder.ok().build());
    }

    private static Slice notFoundSlice() {
        return (line, headers, body) ->
            CompletableFuture.completedFuture(ResponseBuilder.notFound().build());
    }

    /**
     * A member that returns a 404 with a non-empty JSON body, matching the
     * shape {@code CachedNpmProxySlice} builds for a proxy/group version
     * lookup (WS8 Bug B5). Used to prove {@link GroupResolver}'s walk
     * terminal forwards a real member's honest body instead of discarding it.
     *
     * @param body Honest 404 JSON body the member returns
     */
    private static Slice honestNotFoundSlice(final String body) {
        return (line, headers, requestBody) ->
            CompletableFuture.completedFuture(ResponseBuilder.notFound().jsonBody(body).build());
    }

    /**
     * Same as {@link #honestNotFoundSlice(String)}, but also marks the 404
     * non-authoritative (WS8 Fix 2), exercising the {@code anyUnverified}
     * terminal branch instead of the plain one.
     *
     * @param body Honest 404 JSON body the member returns
     */
    private static Slice honestUnverifiedNotFoundSlice(final String body) {
        return (line, headers, requestBody) ->
            CompletableFuture.completedFuture(
                ResponseBuilder.notFound()
                    .jsonBody(body)
                    .header(com.auto1.pantera.http.cache.NegativeCache.SKIP_HEADER, "true")
                    .build());
    }

    /**
     * A member that returns a 404 marked non-authoritative (as the npm proxy
     * does when it launders an upstream rate-limit / non-404 4xx into a 404 for
     * the multi-remote race). The group must NOT negative-cache such a 404.
     */
    private static Slice unverifiedNotFoundSlice() {
        return (line, headers, body) ->
            CompletableFuture.completedFuture(
                ResponseBuilder.notFound()
                    .header(com.auto1.pantera.http.cache.NegativeCache.SKIP_HEADER, "true")
                    .build());
    }

    /**
     * A member that answers NOT_FOUND on its first invocation and OK on
     * every one after -- simulates an artifact that genuinely did not
     * exist when a HEAD probe checked, then was published before a
     * following GET arrived (WS8 Bug 2 regression coverage).
     */
    private static Slice notFoundThenOkSlice() {
        final AtomicInteger calls = new AtomicInteger(0);
        return (line, headers, body) -> CompletableFuture.completedFuture(
            calls.getAndIncrement() == 0
                ? ResponseBuilder.notFound().build()
                : ResponseBuilder.ok().build()
        );
    }

    /**
     * A member answering with a cooldown verdict: the given status, the
     * {@code X-Pantera-Cooldown} marker and a JSON reason body.
     */
    private static Slice cooldownSlice(final RsStatus status, final String marker) {
        return (line, headers, body) -> CompletableFuture.completedFuture(
            ResponseBuilder.from(status)
                .header("X-Pantera-Cooldown", marker)
                .jsonBody("{\"error\":\"version in cooldown\"}")
                .build()
        );
    }

    /**
     * Proxy member that tells a cache-only read from an ordinary one.
     */
    private static final class ProxyCalls implements Slice {

        /**
         * Cache-only reads.
         */
        private final AtomicInteger cacheOnly = new AtomicInteger();

        /**
         * Ordinary reads, which may go to the upstream.
         */
        private final AtomicInteger normal = new AtomicInteger();

        /**
         * Answer of the cache.
         */
        private final RsStatus cached;

        /**
         * Answer of an ordinary read.
         */
        private final RsStatus fetched;

        ProxyCalls(final RsStatus cached, final RsStatus fetched) {
            this.cached = cached;
            this.fetched = fetched;
        }

        @Override
        public CompletableFuture<Response> response(
            final RequestLine line, final Headers headers, final Content body
        ) {
            final RsStatus status;
            if (headers.find(
                com.auto1.pantera.http.cache.BaseCachedProxySlice.CACHE_ONLY_HEADER
            ).isEmpty()) {
                this.normal.incrementAndGet();
                status = this.fetched;
            } else {
                this.cacheOnly.incrementAndGet();
                status = this.cached;
            }
            return CompletableFuture.completedFuture(ResponseBuilder.from(status).build());
        }
    }

    private static Slice staticSlice(final RsStatus status) {
        return (line, headers, body) ->
            CompletableFuture.completedFuture(ResponseBuilder.from(status).build());
    }

    private static Slice countingSlice(final AtomicInteger counter, final RsStatus status) {
        return (line, headers, body) -> {
            counter.incrementAndGet();
            return CompletableFuture.completedFuture(ResponseBuilder.from(status).build());
        };
    }

    /**
     * Index that completes exceptionally with a RuntimeException wrapping
     * a TimeoutException.
     */
    private static ArtifactIndex timeoutIndex() {
        return new NopIndex() {
            @Override
            public CompletableFuture<Optional<List<String>>> locateByName(final String name) {
                return CompletableFuture.failedFuture(
                    new RuntimeException("statement timeout", new TimeoutException("500ms"))
                );
            }
        };
    }

    /**
     * Index that completes exceptionally with a generic DB error.
     */
    private static ArtifactIndex failingIndex() {
        return new NopIndex() {
            @Override
            public CompletableFuture<Optional<List<String>>> locateByName(final String name) {
                return CompletableFuture.failedFuture(
                    new RuntimeException("connection refused")
                );
            }
        };
    }

    /**
     * Recording index that tracks locateByName calls.
     */
    private static final class RecordingIndex extends NopIndex {
        final List<String> locateByNameCalls = new CopyOnWriteArrayList<>();
        final List<String> locateCalls = new CopyOnWriteArrayList<>();
        private final Optional<List<String>> result;

        RecordingIndex(final Optional<List<String>> result) {
            this.result = result;
        }

        @Override
        public CompletableFuture<Optional<List<String>>> locateByName(final String name) {
            this.locateByNameCalls.add(name);
            return CompletableFuture.completedFuture(this.result);
        }

        @Override
        public CompletableFuture<List<String>> locate(final String path) {
            this.locateCalls.add(path);
            return CompletableFuture.completedFuture(
                this.result.orElse(List.of())
            );
        }
    }

    /**
     * Minimal no-op index base class.
     */
    private static class NopIndex implements ArtifactIndex {

        @Override
        public CompletableFuture<Integer> removeVersion(
            final String repoName, final String name, final String version
        ) {
            return CompletableFuture.completedFuture(0);
        }

        @Override
        public CompletableFuture<Void> index(final ArtifactDocument doc) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<Void> remove(final String rn, final String ap) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<SearchResult> search(
            final String q, final int max, final int off
        ) {
            return CompletableFuture.completedFuture(SearchResult.EMPTY);
        }

        @Override
        public CompletableFuture<List<String>> locate(final String path) {
            return CompletableFuture.completedFuture(List.of());
        }

        @Override
        public CompletableFuture<Optional<List<String>>> locateByName(final String name) {
            return CompletableFuture.completedFuture(Optional.of(List.of()));
        }

        @Override
        public void close() {
        }
    }

    @Test
    void nonReadRefusalDrainsTheBodyWithoutMaterialisingIt() {
        final DeclaredHugeBody body = new DeclaredHugeBody();
        final Response resp = buildResolver(
            null, List.of(HOSTED), Collections.emptySet(),
            buildNegativeCache(), Map.of(HOSTED, okSlice())
        ).response(new RequestLine("PUT", JAR_PATH), Headers.EMPTY, body).join();
        MatcherAssert.assertThat(
            "a write to a group is refused", resp.status().code(), new IsEqual<>(405)
        );
        MatcherAssert.assertThat(
            "the refusal must not pre-allocate the client's declared Content-Length",
            body.materialised.get(), new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "the refusal still consumes the request body",
            body.subscribed.get(), new IsEqual<>(true)
        );
    }

    @Test
    void groupGetStreamsWinningMemberBodyWithoutBuffering() {
        // A group GET must relay the winning member's body straight through,
        // never materialise it into a byte[]. Buffering here (the pre-fix
        // requestDedup path) read a whole artifact — a multi-hundred-MB Docker
        // layer included — into heap before a byte reached the client, causing
        // memory pressure and upstream-stall 502s on large pulls.
        final TrackingResponseBody memberBody =
            new TrackingResponseBody("streamed-artifact".getBytes(StandardCharsets.UTF_8));
        final Slice member = (line, headers, requestBody) ->
            CompletableFuture.completedFuture(ResponseBuilder.ok().body(memberBody).build());
        final Response resp = buildResolver(
            null, List.of(HOSTED), Collections.emptySet(),
            buildNegativeCache(), Map.of(HOSTED, member)
        ).response(new RequestLine("GET", JAR_PATH), Headers.EMPTY, Content.EMPTY).join();

        MatcherAssert.assertThat(
            "the group serves the member's 200", resp.status().code(), new IsEqual<>(200)
        );
        MatcherAssert.assertThat(
            "the group must stream the member body through, never buffer it via asBytesFuture()",
            memberBody.materialised.get(), new IsEqual<>(false)
        );
        // The relayed body is still the member's own, fully consumable downstream.
        MatcherAssert.assertThat(
            "the streamed body is delivered intact when the client consumes it",
            resp.body().asBytesFuture().join(),
            new IsEqual<>("streamed-artifact".getBytes(StandardCharsets.UTF_8))
        );
    }

    @Test
    @Timeout(30)
    void concurrentGroupGetsEachReceiveTheirOwnStreamedBody() throws Exception {
        // With entrypoint buffering removed, concurrent same-path GETs no
        // longer share one buffered byte[]; each resolves independently and
        // must receive its own complete, subscribable body — no shared
        // single-subscriber publisher, no deadlock, no 502.
        final int callers = 32;
        final byte[] payload = "streamed-artifact-bytes".getBytes(StandardCharsets.UTF_8);
        final Slice member = (line, headers, requestBody) ->
            CompletableFuture.completedFuture(
                ResponseBuilder.ok().body(new TrackingResponseBody(payload.clone())).build()
            );
        final GroupResolver resolver = buildResolver(
            null, List.of(HOSTED), Collections.emptySet(),
            buildNegativeCache(), Map.of(HOSTED, member)
        );
        final List<CompletableFuture<Response>> futures = new ArrayList<>(callers);
        for (int i = 0; i < callers; i++) {
            futures.add(resolver.response(
                new RequestLine("GET", JAR_PATH), Headers.EMPTY, Content.EMPTY
            ));
        }
        for (final CompletableFuture<Response> future : futures) {
            final Response resp = future.get(10, TimeUnit.SECONDS);
            MatcherAssert.assertThat(
                "every concurrent group GET succeeds",
                resp.status().code(), new IsEqual<>(200)
            );
            MatcherAssert.assertThat(
                "every caller can read its own complete body",
                resp.body().asBytesFuture().get(10, TimeUnit.SECONDS),
                new IsEqual<>(payload)
            );
        }
    }

    /**
     * Request body that declares ~2 GB but carries a few bytes, and records
     * whether it was materialised with {@code asBytesFuture()} (which
     * pre-allocates from the declared length) or merely drained.
     */
    private static final class DeclaredHugeBody implements Content {

        private final AtomicBoolean materialised = new AtomicBoolean();

        private final AtomicBoolean subscribed = new AtomicBoolean();

        @Override
        public Optional<Long> size() {
            return Optional.of(2_000_000_000L);
        }

        @Override
        public CompletableFuture<byte[]> asBytesFuture() {
            this.materialised.set(true);
            return Content.super.asBytesFuture();
        }

        @Override
        public void subscribe(final Subscriber<? super ByteBuffer> subscriber) {
            this.subscribed.set(true);
            Flowable.just(
                ByteBuffer.wrap("ten  bytes".getBytes(StandardCharsets.UTF_8))
            ).subscribe(subscriber);
        }
    }

    /**
     * Response body that carries a real (small) payload and records whether it
     * was materialised via {@code asBytesFuture()} (buffered) or merely
     * subscribed to (streamed). Used to prove {@link GroupResolver} relays a
     * member's body straight through instead of reading it into a byte[].
     */
    private static final class TrackingResponseBody implements Content {

        private final byte[] payload;

        private final AtomicBoolean materialised = new AtomicBoolean();

        private final AtomicBoolean subscribed = new AtomicBoolean();

        TrackingResponseBody(final byte[] payload) {
            this.payload = payload.clone();
        }

        @Override
        public Optional<Long> size() {
            return Optional.of((long) this.payload.length);
        }

        @Override
        public CompletableFuture<byte[]> asBytesFuture() {
            this.materialised.set(true);
            return CompletableFuture.completedFuture(this.payload.clone());
        }

        @Override
        public void subscribe(final Subscriber<? super ByteBuffer> subscriber) {
            this.subscribed.set(true);
            Flowable.just(ByteBuffer.wrap(this.payload.clone())).subscribe(subscriber);
        }
    }
}
