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

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.asto.Storage;
import com.auto1.pantera.asto.cache.Cache;
import com.auto1.pantera.asto.cache.FromStorageCache;
import com.auto1.pantera.asto.memory.InMemoryStorage;
import com.auto1.pantera.cooldown.api.CooldownBlock;
import com.auto1.pantera.cooldown.api.CooldownDependency;
import com.auto1.pantera.cooldown.api.CooldownInspector;
import com.auto1.pantera.cooldown.api.CooldownReason;
import com.auto1.pantera.cooldown.api.CooldownRequest;
import com.auto1.pantera.cooldown.api.CooldownResult;
import com.auto1.pantera.cooldown.api.CooldownService;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqMethod;
import com.auto1.pantera.http.slice.KeyFromPath;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.StreamSupport;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.is;

/**
 * Tests for {@link GoListHandler} — the orchestration layer that
 * filters cooldown-blocked versions out of {@code /@v/list} responses.
 *
 * <p>Structured exactly like {@link GoLatestHandlerTest}: an in-memory
 * scripted {@link Slice} returns canned bodies for exact paths, and a
 * scripted {@link CooldownService} marks a mutable set of versions as
 * blocked. This keeps the handler contract tested without a Vertx or
 * database dependency.</p>
 *
 * @since 2.2.0
 */
final class GoListHandlerTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private ScriptedSlice upstream;
    private ScriptedCooldown cooldown;
    private CooldownInspector inspector;
    private WriteTimeStorage cacheStorage;
    private GoListHandler handler;
    private GoLatestHandler latestHandler;

    @BeforeEach
    void setUp() {
        this.upstream = new ScriptedSlice();
        this.cooldown = new ScriptedCooldown();
        this.inspector = new NullInspector();
        this.cacheStorage = new WriteTimeStorage(new InMemoryStorage());
        final GoMetadataBaseLoader baseLoader = newBaseLoader(this.upstream, this.cacheStorage);
        this.handler = new GoListHandler(
            baseLoader, this.cooldown, this.inspector, "go-proxy", "go-test"
        );
        this.latestHandler = new GoLatestHandler(
            baseLoader, this.cooldown, this.inspector, "go-proxy", "go-test"
        );
    }

    /**
     * New loader over a fresh cache backed by {@code storage} (an
     * {@link InMemoryStorage} reporting write times like a real storage,
     * so warm entries are fresh), so each test starts with a cold, empty
     * base-document cache.
     */
    private static GoMetadataBaseLoader newBaseLoader(
        final Slice upstream, final Storage storage
    ) {
        final Cache cache = new FromStorageCache(storage);
        return new GoMetadataBaseLoader(
            upstream, cache, Optional.of(storage), "go-test"
        );
    }

    @Test
    void matchesListPathButNotLatest() {
        assertThat(
            this.handler.matches("/foo/@v/list"),
            is(true)
        );
        assertThat(
            this.handler.matches("/github.com/foo/bar/@v/list"),
            is(true)
        );
        assertThat(
            this.handler.matches("/foo/@latest"),
            is(false)
        );
        // Root list with empty module must not match.
        assertThat(
            this.handler.matches("/@v/list"),
            is(false)
        );
    }

    @Test
    void passesThroughWhenNothingBlocked() throws Exception {
        final String body = "v1.0.0\nv1.1.0\nv1.2.0\n";
        this.upstream.put("/github.com/foo/bar/@v/list", body);
        final Response resp = this.handler.handle(
            new RequestLine(RqMethod.GET, "/github.com/foo/bar/@v/list"),
            com.auto1.pantera.http.Headers.EMPTY,
            "alice"
        ).get();
        assertThat(resp.status().success(), is(true));
        assertThat(
            new String(bodyToBytes(resp), StandardCharsets.UTF_8),
            equalTo(body)
        );
    }

    @Test
    void filtersBlockedVersions() throws Exception {
        this.upstream.put(
            "/github.com/foo/bar/@v/list",
            "v1.0.0\nv1.1.0\nv1.2.0\n"
        );
        this.cooldown.block("v1.1.0");
        final Response resp = this.handler.handle(
            new RequestLine(RqMethod.GET, "/github.com/foo/bar/@v/list"),
            com.auto1.pantera.http.Headers.EMPTY,
            "alice"
        ).get();
        assertThat(resp.status().success(), is(true));
        assertThat(
            new String(bodyToBytes(resp), StandardCharsets.UTF_8),
            equalTo("v1.0.0\nv1.2.0\n")
        );
    }

    @Test
    void evaluatesOnlyTheNewestVersionsOfALongList() throws Exception {
        final StringBuilder list = new StringBuilder();
        for (int minor = 0; minor < 300; minor += 1) {
            list.append("v1.").append(minor).append(".0\n");
        }
        this.upstream.put("/golang.org/toolchain/@v/list", list.toString());
        // The newest version is inside the cooldown window. The old one is
        // marked blocked too, to show that it is not asked about at all.
        this.cooldown.block("v1.299.0", "v1.10.0");
        final Response resp = this.handler.handle(
            new RequestLine(RqMethod.GET, "/golang.org/toolchain/@v/list"),
            com.auto1.pantera.http.Headers.EMPTY,
            "alice"
        ).get();
        final String body = new String(bodyToBytes(resp), StandardCharsets.UTF_8);
        assertThat(
            "cooldown is asked about the newest 50 versions, not all 300",
            this.cooldown.evaluateCalls.get(), equalTo(50)
        );
        assertThat(
            "the newest version is filtered out",
            body.contains("v1.299.0\n"), is(false)
        );
        assertThat(
            "an old version is served without being evaluated",
            body.contains("v1.10.0\n"), is(true)
        );
    }

    @Test
    void returnsForbiddenWhenAllVersionsBlocked() throws Exception {
        this.upstream.put(
            "/github.com/foo/bar/@v/list",
            "v1.0.0\nv1.1.0\nv1.2.0\n"
        );
        this.cooldown.block("v1.0.0", "v1.1.0", "v1.2.0");
        final Response resp = this.handler.handle(
            new RequestLine(RqMethod.GET, "/github.com/foo/bar/@v/list"),
            com.auto1.pantera.http.Headers.EMPTY,
            "alice"
        ).get();
        assertThat(resp.status().code(), equalTo(403));
        final String body = new String(bodyToBytes(resp), StandardCharsets.UTF_8);
        assertThat(body, containsString("cooldown"));
    }

    @Test
    void forwardsUpstream404Unchanged() throws Exception {
        // No scripted body -> upstream returns 404.
        final Response resp = this.handler.handle(
            new RequestLine(RqMethod.GET, "/github.com/foo/missing/@v/list"),
            com.auto1.pantera.http.Headers.EMPTY,
            "alice"
        ).get();
        assertThat(resp.status().code(), equalTo(404));
    }

    @Test
    void keepsTheCircuitOpenMarkerOfABreakerFastFail() throws Exception {
        // A group resolver must see a breaker fast-fail as "member skipped",
        // so the marker and Retry-After survive the metadata loader.
        this.upstream.circuitOpen(true);
        final Response resp = this.handler.handle(
            new RequestLine(RqMethod.GET, "/github.com/foo/open/@v/list"),
            com.auto1.pantera.http.Headers.EMPTY,
            "alice"
        ).get();
        org.hamcrest.MatcherAssert.assertThat(
            "status", resp.status().code(), new org.hamcrest.core.IsEqual<>(502)
        );
        org.hamcrest.MatcherAssert.assertThat(
            "circuit-open marker",
            resp.headers().values(com.auto1.pantera.http.UpstreamCircuitOpenException.HEADER),
            new org.hamcrest.core.IsEqual<>(java.util.List.of("true"))
        );
        org.hamcrest.MatcherAssert.assertThat(
            "Retry-After", resp.headers().values("Retry-After"),
            new org.hamcrest.core.IsEqual<>(java.util.List.of("30"))
        );
    }

    @Test
    void plainUpstreamFailureCarriesNoCircuitOpenMarker() throws Exception {
        this.upstream.fail(true);
        final Response resp = this.handler.handle(
            new RequestLine(RqMethod.GET, "/github.com/foo/down/@v/list"),
            com.auto1.pantera.http.Headers.EMPTY,
            "alice"
        ).get();
        org.hamcrest.MatcherAssert.assertThat(
            resp.headers().values(com.auto1.pantera.http.UpstreamCircuitOpenException.HEADER),
            new org.hamcrest.core.IsEqual<>(java.util.List.of())
        );
    }

    @Test
    void passesThroughMalformedBodyAsBestEffort() throws Exception {
        // GoMetadataParser tolerates non-version lines — it just collects every
        // non-empty trimmed line as a "version". The handler therefore
        // evaluates and filters on that best-effort parse. With nothing in the
        // block set, the output round-trips the input.
        final String body = "v1.0.0\ngarbage-line\nv1.1.0\n";
        this.upstream.put("/github.com/foo/bar/@v/list", body);
        final Response resp = this.handler.handle(
            new RequestLine(RqMethod.GET, "/github.com/foo/bar/@v/list"),
            com.auto1.pantera.http.Headers.EMPTY,
            "alice"
        ).get();
        assertThat(resp.status().success(), is(true));
        // Pass-through fast path: nothing blocked => upstream bytes verbatim.
        assertThat(
            new String(bodyToBytes(resp), StandardCharsets.UTF_8),
            equalTo(body)
        );
    }

    @Test
    void contentTypeIsPlainTextUtf8AfterFiltering() throws Exception {
        this.upstream.put(
            "/github.com/foo/bar/@v/list",
            "v1.0.0\nv1.1.0\n"
        );
        this.cooldown.block("v1.0.0");
        final Response resp = this.handler.handle(
            new RequestLine(RqMethod.GET, "/github.com/foo/bar/@v/list"),
            com.auto1.pantera.http.Headers.EMPTY,
            "alice"
        ).get();
        assertThat(
            contentType(resp),
            equalTo("text/plain; charset=utf-8")
        );
    }

    @Test
    void preservesTrailingNewlineWhenPresent() throws Exception {
        this.upstream.put(
            "/github.com/foo/bar/@v/list",
            "v1.0.0\nv1.1.0\n"
        );
        this.cooldown.block("v1.0.0");
        final Response resp = this.handler.handle(
            new RequestLine(RqMethod.GET, "/github.com/foo/bar/@v/list"),
            com.auto1.pantera.http.Headers.EMPTY,
            "alice"
        ).get();
        final String out = new String(bodyToBytes(resp), StandardCharsets.UTF_8);
        assertThat(out, equalTo("v1.1.0\n"));
    }

    @Test
    void omitsTrailingNewlineWhenAbsentUpstream() throws Exception {
        // Upstream body does NOT end with a newline; round-trip must match.
        this.upstream.put(
            "/github.com/foo/bar/@v/list",
            "v1.0.0\nv1.1.0"
        );
        this.cooldown.block("v1.0.0");
        final Response resp = this.handler.handle(
            new RequestLine(RqMethod.GET, "/github.com/foo/bar/@v/list"),
            com.auto1.pantera.http.Headers.EMPTY,
            "alice"
        ).get();
        final String out = new String(bodyToBytes(resp), StandardCharsets.UTF_8);
        assertThat(out, equalTo("v1.1.0"));
    }

    @Test
    void listAndLatestDecideByDateWhenCooldownCannotCheck() throws Exception {
        this.upstream.put(
            "/github.com/foo/bar/@v/list",
            "v1.0.0\nv1.1.0\nv1.2.0\nv1.3.0\n"
        );
        this.upstream.put(
            "/github.com/foo/bar/@latest",
            "{\"Version\":\"v1.3.0\",\"Time\":\"2024-05-12T00:00:00Z\"}"
        );
        this.cooldown.unchecked();
        final CooldownInspector dated = new DatedInspector();
        final GoMetadataBaseLoader loader = newBaseLoader(this.upstream, this.cacheStorage);
        final Response list = new GoListHandler(
            loader, this.cooldown, dated, "go-proxy", "go-test"
        ).handle(
            new RequestLine(RqMethod.GET, "/github.com/foo/bar/@v/list"),
            com.auto1.pantera.http.Headers.EMPTY,
            "alice"
        ).get();
        assertThat(
            "old and undated kept; young and failed-date hidden",
            new String(bodyToBytes(list), StandardCharsets.UTF_8),
            equalTo("v1.0.0\nv1.2.0\n")
        );
        final Response latest = new GoLatestHandler(
            loader, this.cooldown, dated, "go-proxy", "go-test"
        ).handle(
            new RequestLine(RqMethod.GET, "/github.com/foo/bar/@latest"),
            com.auto1.pantera.http.Headers.EMPTY,
            "alice"
        ).get();
        assertThat(
            "latest falls back past the hidden versions",
            MAPPER.readTree(bodyToBytes(latest)).get("Version").asText(),
            equalTo("v1.2.0")
        );
    }

    @Test
    void allHiddenWhileCooldownCannotCheckSaysSo() throws Exception {
        this.upstream.put("/github.com/foo/bar/@v/list", "v1.1.0\n");
        this.cooldown.unchecked();
        final Response resp = new GoListHandler(
            newBaseLoader(this.upstream, this.cacheStorage), this.cooldown,
            new DatedInspector(), "go-proxy", "go-test"
        ).handle(
            new RequestLine(RqMethod.GET, "/github.com/foo/bar/@v/list"),
            com.auto1.pantera.http.Headers.EMPTY,
            "alice"
        ).get();
        assertThat(
            resp.headers().values("X-Pantera-Cooldown"), equalTo(List.of("unavailable"))
        );
    }

    @Test
    void integrationBothHandlersCoexistOnSameRepo() throws Exception {
        // Seed three versions; block v1.1.0. /@v/list must drop it AND
        // /@latest must not fall back because its version (v1.2.0) is allowed.
        this.upstream.put(
            "/github.com/foo/bar/@v/list",
            "v1.0.0\nv1.1.0\nv1.2.0\n"
        );
        this.upstream.put(
            "/github.com/foo/bar/@latest",
            "{\"Version\":\"v1.2.0\",\"Time\":\"2024-05-12T00:00:00Z\"}"
        );
        this.cooldown.block("v1.1.0");
        final Response listResp = this.handler.handle(
            new RequestLine(RqMethod.GET, "/github.com/foo/bar/@v/list"),
            com.auto1.pantera.http.Headers.EMPTY,
            "alice"
        ).get();
        assertThat(
            new String(bodyToBytes(listResp), StandardCharsets.UTF_8),
            equalTo("v1.0.0\nv1.2.0\n")
        );
        final Response latestResp = this.latestHandler.handle(
            new RequestLine(RqMethod.GET, "/github.com/foo/bar/@latest"),
            com.auto1.pantera.http.Headers.EMPTY,
            "alice"
        ).get();
        assertThat(latestResp.status().success(), is(true));
        final JsonNode node = MAPPER.readTree(bodyToBytes(latestResp));
        assertThat(node.get("Version").asText(), equalTo("v1.2.0"));
    }

    @Test
    void cooldownAppliedAfterWarmupFiltersWithoutExtraUpstreamCall() throws Exception {
        // WS4-go.2: the base document is cached unfiltered; cooldown is
        // re-evaluated on every request against the (cached) base — a
        // block applied AFTER the base is warm must still be honoured,
        // with zero additional upstream calls.
        final String path = "/github.com/foo/bar/@v/list";
        this.upstream.put(path, "v1.0.0\nv1.1.0\nv1.2.0\n");

        final Response warm = this.handler.handle(
            new RequestLine(RqMethod.GET, path), Headers.EMPTY, "alice"
        ).get();
        assertThat(
            new String(bodyToBytes(warm), StandardCharsets.UTF_8),
            equalTo("v1.0.0\nv1.1.0\nv1.2.0\n")
        );
        assertThat(this.upstream.hits(path), equalTo(1));
        // The stream-through cache write lands in the background.
        this.cacheStorage.awaitPersisted(new KeyFromPath(path));

        this.cooldown.block("v1.2.0");
        final Response afterBlock = this.handler.handle(
            new RequestLine(RqMethod.GET, path), Headers.EMPTY, "alice"
        ).get();
        assertThat(
            new String(bodyToBytes(afterBlock), StandardCharsets.UTF_8),
            equalTo("v1.0.0\nv1.1.0\n")
        );
        assertThat(
            "the base document must be served from cache, not re-fetched",
            this.upstream.hits(path), equalTo(1)
        );
    }

    @Test
    void boundsCooldownEvaluationButServesEveryNonBlockedVersion() throws Exception {
        // WS4-go.5: a 500-version list must cap cooldown-service calls at
        // MAX_VERSIONS_TO_EVALUATE (50, mirroring GoLatestHandler) while
        // still serving every non-blocked version — including versions
        // far outside the cap, which are never evaluated and therefore
        // never blocked.
        final String path = "/github.com/foo/bar/@v/list";
        final StringBuilder body = new StringBuilder();
        for (int minor = 0; minor < 500; minor++) {
            body.append("v0.").append(minor).append(".0\n");
        }
        this.upstream.put(path, body.toString());
        final Response resp = this.handler.handle(
            new RequestLine(RqMethod.GET, path), Headers.EMPTY, "alice"
        ).get();
        assertThat(resp.status().success(), new org.hamcrest.core.Is<>(new org.hamcrest.core.IsEqual<>(true)));
        assertThat(
            "cooldown evaluation must be bounded at the shared cap",
            this.cooldown.evaluateCalls(), new org.hamcrest.core.IsEqual<>(50)
        );
        final String out = new String(bodyToBytes(resp), StandardCharsets.UTF_8);
        final Set<String> served = new HashSet<>(List.of(out.split("\n")));
        for (int minor = 0; minor < 500; minor++) {
            assertThat(
                "every non-blocked version must still be served, capped or not",
                served,
                new org.hamcrest.core.IsIterableContaining<>(
                    new org.hamcrest.core.IsEqual<>("v0." + minor + ".0")
                )
            );
        }
    }

    @Test
    void servesWarmCachedListWhenUpstreamGoesDown() throws Exception {
        // WS4-go.2 tentpole: a cached @v/list must survive an upstream
        // outage instead of hard-failing "go list -m -versions".
        final String path = "/github.com/foo/bar/@v/list";
        this.upstream.put(path, "v1.0.0\nv1.1.0\n");

        this.handler.handle(
            new RequestLine(RqMethod.GET, path), Headers.EMPTY, "alice"
        ).get();

        this.upstream.fail(true);
        final Response resp = this.handler.handle(
            new RequestLine(RqMethod.GET, path), Headers.EMPTY, "alice"
        ).get();
        assertThat(resp.status().success(), is(true));
        assertThat(
            new String(bodyToBytes(resp), StandardCharsets.UTF_8),
            equalTo("v1.0.0\nv1.1.0\n")
        );
    }

    // ===== Helpers =====

    private static byte[] bodyToBytes(final Response resp) throws Exception {
        return resp.body().asBytesFuture().get();
    }

    private static String contentType(final Response resp) {
        return StreamSupport.stream(resp.headers().spliterator(), false)
            .filter(h -> "Content-Type".equalsIgnoreCase(h.getKey()))
            .map(Map.Entry::getValue)
            .findFirst()
            .orElse("");
    }

    /** Minimal scripted {@link Slice}: serves canned bodies for exact paths. */
    private static final class ScriptedSlice implements Slice {
        private final Map<String, byte[]> script = new HashMap<>();
        private final Map<String, AtomicInteger> hits = new HashMap<>();
        private volatile boolean failing;
        private volatile boolean circuitOpen;

        void put(final String path, final String body) {
            this.script.put(path, body.getBytes(StandardCharsets.UTF_8));
            this.hits.put(path, new AtomicInteger(0));
        }

        void fail(final boolean value) {
            this.failing = value;
        }

        void circuitOpen(final boolean value) {
            this.circuitOpen = value;
        }

        int hits(final String path) {
            final AtomicInteger counter = this.hits.get(path);
            return counter == null ? 0 : counter.get();
        }

        @Override
        public CompletableFuture<Response> response(
            final RequestLine line, final Headers headers, final Content body
        ) {
            final String path = line.uri().getPath();
            final AtomicInteger counter = this.hits.computeIfAbsent(
                path, k -> new AtomicInteger(0)
            );
            counter.incrementAndGet();
            if (this.circuitOpen) {
                return CompletableFuture.completedFuture(
                    ResponseBuilder.badGateway()
                        .header(com.auto1.pantera.http.UpstreamCircuitOpenException.HEADER, "true")
                        .header("Retry-After", "30")
                        .build()
                );
            }
            if (this.failing) {
                return CompletableFuture.completedFuture(
                    ResponseBuilder.badGateway().build()
                );
            }
            final byte[] content = this.script.get(path);
            if (content == null) {
                return CompletableFuture.completedFuture(
                    ResponseBuilder.notFound().build()
                );
            }
            return CompletableFuture.completedFuture(
                ResponseBuilder.ok().body(content).build()
            );
        }
    }

    /** Scripted {@link CooldownService}: flags listed versions as blocked. */
    private static final class ScriptedCooldown implements CooldownService {
        private final Set<String> blocked = new HashSet<>();
        private final AtomicInteger evaluateCalls = new AtomicInteger(0);
        private volatile boolean unchecked;

        void unchecked() {
            this.unchecked = true;
        }

        @Override
        public java.time.Duration window(final CooldownRequest request) {
            return java.time.Duration.ofDays(7);
        }

        void block(final String... versions) {
            for (final String v : versions) {
                this.blocked.add(v);
            }
        }

        /**
         * @return number of times {@link #evaluate} has been invoked —
         *         proves the WS4-go.5 cooldown-fan-out bound by
         *         invocation count, never wall-clock.
         */
        int evaluateCalls() {
            return this.evaluateCalls.get();
        }

        @Override
        public CompletableFuture<CooldownResult> evaluate(
            final CooldownRequest request, final CooldownInspector inspector
        ) {
            this.evaluateCalls.incrementAndGet();
            if (this.unchecked) {
                return CompletableFuture.completedFuture(CooldownResult.unchecked());
            }
            if (!this.blocked.contains(request.version())) {
                return CompletableFuture.completedFuture(CooldownResult.allowed());
            }
            final CooldownBlock block = new CooldownBlock(
                request.repoType(),
                request.repoName(),
                request.artifact(),
                request.version(),
                CooldownReason.FRESH_RELEASE,
                Instant.now(),
                Instant.now().plusSeconds(3_600),
                List.of()
            );
            return CompletableFuture.completedFuture(CooldownResult.blocked(block));
        }

        @Override
        public CompletableFuture<Void> unblock(
            final String repoType, final String repoName,
            final String artifact, final String version, final String actor
        ) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<Void> unblockAll(
            final String repoType, final String repoName, final String actor
        ) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<List<CooldownBlock>> activeBlocks(
            final String repoType, final String repoName
        ) {
            return CompletableFuture.completedFuture(List.of());
        }
    }

    /**
     * Inspector: v1.0.0 released long ago, v1.1.0 yesterday, v1.2.0 has no
     * date, the lookup of v1.3.0 fails.
     */
    private static final class DatedInspector implements CooldownInspector {

        @Override
        public CompletableFuture<Optional<Instant>> releaseDate(
            final String artifact, final String version
        ) {
            final CompletableFuture<Optional<Instant>> res;
            if ("v1.0.0".equals(version)) {
                res = CompletableFuture.completedFuture(
                    Optional.of(Instant.parse("2024-01-01T00:00:00Z"))
                );
            } else if ("v1.1.0".equals(version)) {
                res = CompletableFuture.completedFuture(
                    Optional.of(Instant.now().minus(java.time.Duration.ofDays(1)))
                );
            } else if ("v1.3.0".equals(version)) {
                res = CompletableFuture.failedFuture(new IllegalStateException("proxy down"));
            } else {
                res = CompletableFuture.completedFuture(Optional.empty());
            }
            return res;
        }

        @Override
        public CompletableFuture<List<CooldownDependency>> dependencies(
            final String artifact, final String version
        ) {
            return CompletableFuture.completedFuture(List.of());
        }
    }

    /** Inspector that returns nothing — release dates fetched on-demand. */
    private static final class NullInspector implements CooldownInspector {

        @Override
        public CompletableFuture<Optional<Instant>> releaseDate(
            final String artifact, final String version
        ) {
            return CompletableFuture.completedFuture(Optional.empty());
        }

        @Override
        public CompletableFuture<List<CooldownDependency>> dependencies(
            final String artifact, final String version
        ) {
            return CompletableFuture.completedFuture(List.of());
        }
    }
}
