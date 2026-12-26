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
package com.auto1.pantera.composer.cooldown;

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.cooldown.api.CooldownBlock;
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
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.AbstractMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.stream.StreamSupport;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.is;

/**
 * Tests for {@link ComposerRootPackagesHandler}.
 *
 * @since 2.2.0
 */
final class ComposerRootPackagesHandlerTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private ScriptedSlice upstream;
    private ScriptedCooldown cooldown;
    private ComposerRootPackagesHandler handler;

    @BeforeEach
    void setUp() {
        this.upstream = new ScriptedSlice();
        this.cooldown = new ScriptedCooldown();
        this.handler = new ComposerRootPackagesHandler(
            this.upstream, this.cooldown, "php", "composer-test"
        );
    }

    @Test
    void matchesRootPaths() {
        assertThat(this.handler.matches("/packages.json"), is(true));
        assertThat(this.handler.matches("/repo.json"), is(true));
        assertThat(this.handler.matches("/p2/acme/foo.json"), is(false));
        assertThat(this.handler.matches("/packages/acme/foo.json"), is(false));
        assertThat(this.handler.matches("/"), is(false));
    }

    @Test
    void passesThroughLazyProvidersScheme() throws Exception {
        final String body = """
            {
              "packages": [],
              "providers-url": "/p/%package%$%hash%.json",
              "metadata-url": "/p2/%package%.json",
              "notify-batch": "/downloads/"
            }
            """;
        this.upstream.put("/packages.json", body);
        // Even if we "block" everything, lazy scheme is untouched.
        this.cooldown.blockPair("acme/foo", "1.0.0");
        final Response resp = this.handler.handle(
            new RequestLine(RqMethod.GET, "/packages.json"),
            "alice", com.auto1.pantera.audit.AuditContext.NONE
        ).get();
        assertThat(resp.status().success(), is(true));
        final JsonNode node = MAPPER.readTree(bodyToBytes(resp));
        assertThat(node.get("metadata-url").asText(),
            equalTo("/p2/%package%.json"));
        assertThat(node.get("notify-batch").asText(), equalTo("/downloads/"));
    }

    @Test
    void filtersInlineBlockedVersion() throws Exception {
        final String body = """
            {
              "packages": {
                "acme/foo": {
                  "1.0.0": {"name": "acme/foo", "version": "1.0.0"},
                  "2.0.0": {"name": "acme/foo", "version": "2.0.0"}
                },
                "acme/bar": {
                  "3.0.0": {"name": "acme/bar", "version": "3.0.0"}
                }
              },
              "notify-batch": "/downloads/"
            }
            """;
        this.upstream.put("/packages.json", body);
        this.cooldown.blockPair("acme/foo", "2.0.0");
        final Response resp = this.handler.handle(
            new RequestLine(RqMethod.GET, "/packages.json"),
            "alice", com.auto1.pantera.audit.AuditContext.NONE
        ).get();
        final JsonNode node = MAPPER.readTree(bodyToBytes(resp));
        final JsonNode foo = node.get("packages").get("acme/foo");
        assertThat(foo.has("1.0.0"), is(true));
        assertThat(foo.has("2.0.0"), is(false));
        // acme/bar untouched.
        assertThat(
            node.get("packages").get("acme/bar").has("3.0.0"),
            is(true)
        );
        // Top-level metadata preserved.
        assertThat(node.get("notify-batch").asText(), equalTo("/downloads/"));
    }

    @Test
    void dropsPackageWhenAllVersionsBlocked() throws Exception {
        final String body = """
            {
              "packages": {
                "acme/foo": {
                  "1.0.0": {}, "2.0.0": {}
                },
                "acme/bar": {
                  "3.0.0": {}
                }
              }
            }
            """;
        this.upstream.put("/packages.json", body);
        this.cooldown.blockPair("acme/foo", "1.0.0");
        this.cooldown.blockPair("acme/foo", "2.0.0");
        final Response resp = this.handler.handle(
            new RequestLine(RqMethod.GET, "/packages.json"),
            "alice", com.auto1.pantera.audit.AuditContext.NONE
        ).get();
        final JsonNode node = MAPPER.readTree(bodyToBytes(resp));
        assertThat(node.get("packages").has("acme/foo"), is(false));
        assertThat(node.get("packages").has("acme/bar"), is(true));
    }

    @Test
    void handlesRepoJsonEndpoint() throws Exception {
        final String body = """
            {
              "packages": {
                "acme/foo": {"1.0.0": {}, "2.0.0": {}}
              }
            }
            """;
        this.upstream.put("/repo.json", body);
        this.cooldown.blockPair("acme/foo", "2.0.0");
        final Response resp = this.handler.handle(
            new RequestLine(RqMethod.GET, "/repo.json"),
            "alice", com.auto1.pantera.audit.AuditContext.NONE
        ).get();
        final JsonNode node = MAPPER.readTree(bodyToBytes(resp));
        assertThat(
            node.get("packages").get("acme/foo").has("1.0.0"), is(true)
        );
        assertThat(
            node.get("packages").get("acme/foo").has("2.0.0"), is(false)
        );
    }

    @Test
    void passesThroughWhenNothingBlocked() throws Exception {
        final String body = """
            {
              "packages": {
                "acme/foo": {"1.0.0": {}, "2.0.0": {}}
              }
            }
            """;
        this.upstream.put("/packages.json", body);
        final Response resp = this.handler.handle(
            new RequestLine(RqMethod.GET, "/packages.json"),
            "alice", com.auto1.pantera.audit.AuditContext.NONE
        ).get();
        final JsonNode node = MAPPER.readTree(bodyToBytes(resp));
        assertThat(
            node.get("packages").get("acme/foo").has("1.0.0"), is(true)
        );
        assertThat(
            node.get("packages").get("acme/foo").has("2.0.0"), is(true)
        );
    }

    @Test
    void forwardsUpstream404Unchanged() throws Exception {
        // Nothing scripted → 404.
        final Response resp = this.handler.handle(
            new RequestLine(RqMethod.GET, "/packages.json"),
            "alice", com.auto1.pantera.audit.AuditContext.NONE
        ).get();
        assertThat(resp.status().code(), equalTo(404));
    }

    @Test
    void forwardsUpstream500Unchanged() throws Exception {
        this.upstream.put500("/packages.json");
        final Response resp = this.handler.handle(
            new RequestLine(RqMethod.GET, "/packages.json"),
            "alice", com.auto1.pantera.audit.AuditContext.NONE
        ).get();
        assertThat(resp.status().code(), equalTo(500));
    }

    @Test
    void passesThroughMalformedJson() throws Exception {
        this.upstream.put("/packages.json", "garbled{invalid");
        final Response resp = this.handler.handle(
            new RequestLine(RqMethod.GET, "/packages.json"),
            "alice", com.auto1.pantera.audit.AuditContext.NONE
        ).get();
        assertThat(resp.status().success(), is(true));
        assertThat(
            new String(bodyToBytes(resp), StandardCharsets.UTF_8),
            equalTo("garbled{invalid")
        );
    }

    @Test
    void preservesContentType() throws Exception {
        final String body = """
            {"packages": {"acme/foo": {"1.0.0": {}}}}
            """;
        this.upstream.put("/packages.json", body);
        final Response resp = this.handler.handle(
            new RequestLine(RqMethod.GET, "/packages.json"),
            "alice", com.auto1.pantera.audit.AuditContext.NONE
        ).get();
        assertThat(
            contentType(resp).toLowerCase(),
            is("application/json")
        );
    }

    @Test
    void allBlockedRootStillReturns200WithEmptyPackages() throws Exception {
        // Root aggregation: diverges from per-package — we return 200
        // even when everything is blocked, because the Composer
        // repository spec allows empty packages. A 404 at the root
        // would be interpreted as "repository doesn't exist" and
        // confuse client tooling.
        final String body = """
            {
              "packages": {
                "acme/foo": {"1.0.0": {}}
              },
              "metadata-url": "/p2/%package%.json"
            }
            """;
        this.upstream.put("/packages.json", body);
        this.cooldown.blockPair("acme/foo", "1.0.0");
        final Response resp = this.handler.handle(
            new RequestLine(RqMethod.GET, "/packages.json"),
            "alice", com.auto1.pantera.audit.AuditContext.NONE
        ).get();
        assertThat(resp.status().code(), equalTo(200));
        final JsonNode node = MAPPER.readTree(bodyToBytes(resp));
        assertThat(node.get("packages").size(), equalTo(0));
        assertThat(node.get("metadata-url").asText(),
            equalTo("/p2/%package%.json"));
    }

    @Test
    void boundsCooldownEvaluationPerPackageButServesEveryNonBlockedVersion() throws Exception {
        // WS5.4: a Satis snapshot root inlining 60 versions for one
        // package must cap the cooldown-service fan-out at the
        // per-package cap (50) while still serving every non-blocked
        // version, including the ones outside the cap. Release dates
        // run oldest (1.1.0) to newest (1.60.0); only the newest 50
        // (1.11.0..1.60.0) may be evaluated.
        final StringBuilder versions = new StringBuilder();
        for (int i = 1; i <= 60; i++) {
            if (i > 1) {
                versions.append(',');
            }
            // Inside the cooldown window: a version released before it is
            // shown without being evaluated, so the cap would not apply.
            final String time = java.time.OffsetDateTime.now(java.time.ZoneOffset.UTC)
                .minusDays(6).truncatedTo(java.time.temporal.ChronoUnit.SECONDS)
                .plusMinutes(i).toString();
            versions.append(String.format(
                "\"1.%d.0\": {\"name\": \"acme/foo\", \"version\": \"1.%d.0\", \"time\": \"%s\"}",
                i, i, time
            ));
        }
        final String body = "{\"packages\": {\"acme/foo\": {" + versions + "}}}";
        this.upstream.put("/packages.json", body);
        // Oldest version scripted as "blocked" — must be served anyway
        // because it falls outside the cap and is therefore never
        // evaluated (capped versions are treated as allowed, not denied).
        this.cooldown.blockPair("acme/foo", "1.1.0");
        // Newest version also scripted as blocked — must actually be
        // filtered out, proving the cap kept the NEWEST entries, not an
        // arbitrary/insertion-order subset.
        this.cooldown.blockPair("acme/foo", "1.60.0");
        final Response resp = this.handler.handle(
            new RequestLine(RqMethod.GET, "/packages.json"),
            "alice", com.auto1.pantera.audit.AuditContext.NONE
        ).get();
        assertThat(
            "cooldown evaluation must be bounded at the per-package cap (50), not 60",
            this.cooldown.evaluationCount(),
            new org.hamcrest.core.IsEqual<>(50)
        );
        final JsonNode packages = MAPPER.readTree(bodyToBytes(resp))
            .get("packages").get("acme/foo");
        assertThat(
            "oldest version outside the cap is served despite being "
                + "scripted as blocked — it was never evaluated",
            packages.has("1.1.0"),
            new org.hamcrest.core.IsEqual<>(true)
        );
        assertThat(
            "newest version inside the cap is genuinely filtered out",
            packages.has("1.60.0"),
            new org.hamcrest.core.IsEqual<>(false)
        );
        assertThat(
            "every other non-blocked version (59 of 60) is still served",
            packages.size(),
            new org.hamcrest.core.IsEqual<>(59)
        );
    }

    @Test
    void decidesByReleaseDateWhenCooldownCannotCheck() throws Exception {
        final String body = String.format(
            "{\"packages\":{\"acme/foo\":{"
                + "\"1.0.0\":{\"name\":\"acme/foo\",\"version\":\"1.0.0\","
                + "\"time\":\"2024-01-01T00:00:00+00:00\"},"
                + "\"2.0.0\":{\"name\":\"acme/foo\",\"version\":\"2.0.0\",\"time\":\"%s\"},"
                + "\"3.0.0\":{\"name\":\"acme/foo\",\"version\":\"3.0.0\"}}}}",
            Instant.now().minus(java.time.Duration.ofDays(1)).toString()
        );
        this.upstream.put("/packages.json", body);
        this.cooldown.unchecked();
        final Response resp = this.handler.handle(
            new RequestLine(RqMethod.GET, "/packages.json"),
            "alice", com.auto1.pantera.audit.AuditContext.NONE
        ).get();
        final JsonNode foo = MAPPER.readTree(bodyToBytes(resp)).get("packages").get("acme/foo");
        assertThat("released long ago: kept", foo.has("1.0.0"), is(true));
        assertThat("released yesterday: hidden", foo.has("2.0.0"), is(false));
        assertThat("no date: kept", foo.has("3.0.0"), is(true));
    }

    @Test
    void versionReleasedBeforeTheWindowIsShownWithoutAskingCooldown() throws Exception {
        final String body = String.format(
            "{\"packages\":{\"acme/foo\":{"
                + "\"1.0.0\":{\"name\":\"acme/foo\",\"version\":\"1.0.0\","
                + "\"time\":\"2024-01-01T00:00:00+00:00\"},"
                + "\"2.0.0\":{\"name\":\"acme/foo\",\"version\":\"2.0.0\",\"time\":\"%s\"},"
                + "\"3.0.0\":{\"name\":\"acme/foo\",\"version\":\"3.0.0\"}}}}",
            Instant.now().minus(java.time.Duration.ofDays(1)).toString()
        );
        this.upstream.put("/packages.json", body);
        // Cooldown would hide every version it is asked about.
        this.cooldown.blockPair("acme/foo", "1.0.0");
        this.cooldown.blockPair("acme/foo", "2.0.0");
        this.cooldown.blockPair("acme/foo", "3.0.0");
        final Response resp = this.handler.handle(
            new RequestLine(RqMethod.GET, "/packages.json"),
            "alice", com.auto1.pantera.audit.AuditContext.NONE
        ).get();
        final JsonNode foo = MAPPER.readTree(bodyToBytes(resp)).get("packages").get("acme/foo");
        assertThat("released long ago: shown", foo.has("1.0.0"), is(true));
        assertThat("released yesterday: asked, hidden", foo.has("2.0.0"), is(false));
        assertThat("no date: asked, hidden", foo.has("3.0.0"), is(false));
        assertThat(
            "only versions inside the window or without a date are asked",
            this.cooldown.asked(), containsInAnyOrder("2.0.0", "3.0.0")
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

    /** Minimal scripted slice: serves canned bodies for exact paths. */
    private static final class ScriptedSlice implements Slice {
        private final Map<String, byte[]> script = new HashMap<>();
        private final Set<String> error500 = new HashSet<>();

        void put(final String path, final String body) {
            this.script.put(path, body.getBytes(StandardCharsets.UTF_8));
        }

        void put500(final String path) {
            this.error500.add(path);
        }

        @Override
        public CompletableFuture<Response> response(
            final RequestLine line, final Headers headers, final Content body
        ) {
            final String path = line.uri().getPath();
            if (this.error500.contains(path)) {
                return CompletableFuture.completedFuture(
                    ResponseBuilder.internalError().build()
                );
            }
            final byte[] content = this.script.get(path);
            if (content == null) {
                return CompletableFuture.completedFuture(
                    ResponseBuilder.notFound().build()
                );
            }
            return CompletableFuture.completedFuture(
                ResponseBuilder.ok()
                    .header("Content-Type", "application/json")
                    .body(content)
                    .build()
            );
        }
    }

    /** Scripted cooldown: blocks specific (pkg, version) pairs. Counts evaluations. */
    private static final class ScriptedCooldown implements CooldownService {
        private final Set<Map.Entry<String, String>> blocked = new HashSet<>();
        private final java.util.concurrent.atomic.AtomicInteger evaluations =
            new java.util.concurrent.atomic.AtomicInteger();
        private final List<String> asked = new java.util.concurrent.CopyOnWriteArrayList<>();
        private boolean unchecked;

        List<String> asked() {
            return this.asked;
        }

        void unchecked() {
            this.unchecked = true;
        }

        @Override
        public java.time.Duration window(final CooldownRequest request) {
            return java.time.Duration.ofDays(7);
        }

        void blockPair(final String pkg, final String version) {
            this.blocked.add(
                new AbstractMap.SimpleEntry<>(pkg, version)
            );
        }

        /** Number of {@code evaluate}/{@code evaluateWithKnownDate} calls so far. */
        int evaluationCount() {
            return this.evaluations.get();
        }

        @Override
        public CompletableFuture<CooldownResult> evaluate(
            final CooldownRequest request, final CooldownInspector inspector
        ) {
            return this.decide(request);
        }

        @Override
        public CompletableFuture<CooldownResult> evaluateWithKnownDate(
            final CooldownRequest request, final Optional<Instant> knownReleaseDate
        ) {
            return this.decide(request);
        }

        private CompletableFuture<CooldownResult> decide(final CooldownRequest request) {
            this.evaluations.incrementAndGet();
            this.asked.add(request.version());
            if (this.unchecked) {
                return CompletableFuture.completedFuture(CooldownResult.unchecked());
            }
            final Map.Entry<String, String> key = new AbstractMap.SimpleEntry<>(
                request.artifact(), request.version()
            );
            if (!this.blocked.contains(key)) {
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

}
