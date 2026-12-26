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
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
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
import java.util.stream.StreamSupport;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.is;

/**
 * Tests for {@link ComposerPackageMetadataHandler}.
 *
 * <p>Structured like {@code DockerTagsListHandlerTest} /
 * {@code PypiSimpleHandlerTest}: an in-memory scripted {@link Slice}
 * returns canned bodies for exact paths, and a scripted
 * {@link CooldownService} marks a mutable set of versions as
 * blocked.</p>
 *
 * @since 2.2.0
 */
final class ComposerPackageMetadataHandlerTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * Composer v2 p2 document as packagist serves it: newest first, each
     * entry carrying only what changed from the previous one. The newest
     * was released yesterday, inside the window; the others long before it.
     */
    private static final String MINIFIED = """
        {"minified":"composer/2.0","packages":{"acme/foo":[\
        {"name":"acme/foo","description":"Foo","version":"2.0.0",\
        "version_normalized":"2.0.0.0","license":["MIT"],\
        "time":"%s",\
        "dist":{"type":"zip","url":"https://example.org/foo-2.0.0.zip","reference":"c200","shasum":""},\
        "require":{"php":">=8.1"},"require-dev":{"phpunit/phpunit":"^10"}},\
        {"version":"1.1.0","version_normalized":"1.1.0.0",\
        "time":"2024-05-01T10:00:00+00:00",\
        "dist":{"type":"zip","url":"https://example.org/foo-1.1.0.zip","reference":"c110","shasum":""}},\
        {"version":"1.0.0","version_normalized":"1.0.0.0",\
        "time":"2024-01-01T10:00:00+00:00",\
        "dist":{"type":"zip","url":"https://example.org/foo-1.0.0.zip","reference":"c100","shasum":""},\
        "require":{"php":">=7.4"},"require-dev":"__unset"}]}}""".formatted(
        Instant.now().minus(java.time.Duration.ofDays(1))
            .truncatedTo(java.time.temporal.ChronoUnit.SECONDS)
    );

    private ScriptedSlice upstream;
    private ScriptedCooldown cooldown;
    private ComposerPackageMetadataHandler handler;

    @BeforeEach
    void setUp() {
        this.upstream = new ScriptedSlice();
        this.cooldown = new ScriptedCooldown();
        this.handler = new ComposerPackageMetadataHandler(
            this.upstream, this.cooldown, "php", "composer-test"
        );
    }

    @Test
    void matchesP2AndPackagesPerPackage() {
        assertThat(
            this.handler.matches("/p2/acme/foo.json"),
            is(true)
        );
        assertThat(
            this.handler.matches("/packages/acme/foo.json"),
            is(true)
        );
        assertThat(
            this.handler.matches("/packages.json"),
            is(false)
        );
        assertThat(
            this.handler.matches("/repo.json"),
            is(false)
        );
        assertThat(
            this.handler.matches("/dist/acme/foo/1.0.0/foo-1.0.0.zip"),
            is(false)
        );
    }

    @Test
    void passesThroughWhenNothingBlocked() throws Exception {
        final String body = perPackageJson("acme/foo", "1.0.0", "1.1.0", "2.0.0");
        this.upstream.put("/p2/acme/foo.json", body);
        final Response resp = this.handler.handle(
            new RequestLine(RqMethod.GET, "/p2/acme/foo.json"),
            "alice", com.auto1.pantera.audit.AuditContext.NONE
        ).get();
        assertThat(resp.status().success(), is(true));
        final JsonNode node = MAPPER.readTree(bodyToBytes(resp));
        assertThat(
            versionsOf(node, "acme/foo"),
            containsInAnyOrder("1.0.0", "1.1.0", "2.0.0")
        );
        assertThat(
            contentType(resp).toLowerCase(),
            is("application/json")
        );
    }

    @Test
    void dropsBlockedVersion() throws Exception {
        final String body = perPackageJson("acme/foo", "1.0.0", "1.1.0", "2.0.0");
        this.upstream.put("/p2/acme/foo.json", body);
        this.cooldown.block("2.0.0");
        final Response resp = this.handler.handle(
            new RequestLine(RqMethod.GET, "/p2/acme/foo.json"),
            "alice", com.auto1.pantera.audit.AuditContext.NONE
        ).get();
        assertThat(resp.status().success(), is(true));
        final JsonNode node = MAPPER.readTree(bodyToBytes(resp));
        assertThat(
            versionsOf(node, "acme/foo"),
            containsInAnyOrder("1.0.0", "1.1.0")
        );
    }

    @Test
    void returns404WhenAllVersionsBlocked() throws Exception {
        final String body = perPackageJson("acme/foo", "1.0.0", "1.1.0", "2.0.0");
        this.upstream.put("/p2/acme/foo.json", body);
        this.cooldown.block("1.0.0", "1.1.0", "2.0.0");
        final Response resp = this.handler.handle(
            new RequestLine(RqMethod.GET, "/p2/acme/foo.json"),
            "alice", com.auto1.pantera.audit.AuditContext.NONE
        ).get();
        assertThat(resp.status().code(), equalTo(404));
    }

    @Test
    void allHiddenWhileCooldownCannotCheckSaysSo() throws Exception {
        this.upstream.put(
            "/p2/acme/foo.json",
            String.format(
                "{\"packages\":{\"acme/foo\":{\"2.0.0\":{\"version\":\"2.0.0\",\"time\":\"%s\"}}}}",
                Instant.now().minus(java.time.Duration.ofDays(1))
            )
        );
        this.cooldown.unchecked();
        final Response resp = this.handler.handle(
            new RequestLine(RqMethod.GET, "/p2/acme/foo.json"),
            "alice", com.auto1.pantera.audit.AuditContext.NONE
        ).get();
        assertThat(
            resp.headers().values("X-Pantera-Cooldown"), equalTo(List.of("unavailable"))
        );
    }

    @Test
    void forwardsUpstream404Unchanged() throws Exception {
        // Nothing scripted at the path → ScriptedSlice returns 404.
        final Response resp = this.handler.handle(
            new RequestLine(RqMethod.GET, "/p2/acme/unknown.json"),
            "alice", com.auto1.pantera.audit.AuditContext.NONE
        ).get();
        assertThat(resp.status().code(), equalTo(404));
    }

    @Test
    void forwardsUpstream500Unchanged() throws Exception {
        this.upstream.put500("/p2/acme/foo.json");
        final Response resp = this.handler.handle(
            new RequestLine(RqMethod.GET, "/p2/acme/foo.json"),
            "alice", com.auto1.pantera.audit.AuditContext.NONE
        ).get();
        assertThat(resp.status().code(), equalTo(500));
    }

    @Test
    void passesThroughMalformedJson() throws Exception {
        this.upstream.put("/p2/acme/foo.json", "not-json-at-all");
        final Response resp = this.handler.handle(
            new RequestLine(RqMethod.GET, "/p2/acme/foo.json"),
            "alice", com.auto1.pantera.audit.AuditContext.NONE
        ).get();
        assertThat(resp.status().success(), is(true));
        assertThat(
            new String(bodyToBytes(resp), StandardCharsets.UTF_8),
            equalTo("not-json-at-all")
        );
    }

    @Test
    void handlesPackagesV1Endpoint() throws Exception {
        final String body = perPackageJson("acme/foo", "1.0.0", "2.0.0");
        this.upstream.put("/packages/acme/foo.json", body);
        this.cooldown.block("2.0.0");
        final Response resp = this.handler.handle(
            new RequestLine(RqMethod.GET, "/packages/acme/foo.json"),
            "alice", com.auto1.pantera.audit.AuditContext.NONE
        ).get();
        assertThat(resp.status().success(), is(true));
        final JsonNode node = MAPPER.readTree(bodyToBytes(resp));
        assertThat(
            versionsOf(node, "acme/foo"),
            containsInAnyOrder("1.0.0")
        );
    }

    @Test
    void preservesContentType() throws Exception {
        final String body = perPackageJson("acme/foo", "1.0.0");
        this.upstream.put("/p2/acme/foo.json", body);
        final Response resp = this.handler.handle(
            new RequestLine(RqMethod.GET, "/p2/acme/foo.json"),
            "alice", com.auto1.pantera.audit.AuditContext.NONE
        ).get();
        assertThat(
            contentType(resp).toLowerCase(),
            is("application/json")
        );
    }

    @Test
    void preservesPerVersionMetadataFields() throws Exception {
        final String body = """
            {
              "packages": {
                "acme/foo": {
                  "1.0.0": {
                    "name": "acme/foo",
                    "version": "1.0.0",
                    "require": {"php": ">=8.1"},
                    "dist": {"url": "https://example.com/a.zip"}
                  },
                  "2.0.0": {
                    "name": "acme/foo",
                    "version": "2.0.0"
                  }
                }
              }
            }
            """;
        this.upstream.put("/p2/acme/foo.json", body);
        this.cooldown.block("2.0.0");
        final Response resp = this.handler.handle(
            new RequestLine(RqMethod.GET, "/p2/acme/foo.json"),
            "alice", com.auto1.pantera.audit.AuditContext.NONE
        ).get();
        final JsonNode node = MAPPER.readTree(bodyToBytes(resp));
        final JsonNode kept = node.get("packages").get("acme/foo").get("1.0.0");
        assertThat(kept.get("require").get("php").asText(), equalTo(">=8.1"));
        assertThat(kept.get("dist").get("url").asText(),
            equalTo("https://example.com/a.zip"));
    }

    @Test
    void emptyVersionMapPassesThrough() throws Exception {
        final String body = """
            {"packages": {"acme/foo": {}}}
            """;
        this.upstream.put("/p2/acme/foo.json", body);
        final Response resp = this.handler.handle(
            new RequestLine(RqMethod.GET, "/p2/acme/foo.json"),
            "alice", com.auto1.pantera.audit.AuditContext.NONE
        ).get();
        assertThat(resp.status().success(), is(true));
        final JsonNode node = MAPPER.readTree(bodyToBytes(resp));
        assertThat(node.get("packages").get("acme/foo").size(), equalTo(0));
    }

    @Test
    void releaseDateFromPackumentIsForwardedToCooldown() throws Exception {
        // Both inside the window: a version released before it is not asked.
        final Instant first = Instant.now().minus(java.time.Duration.ofDays(2))
            .truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        final Instant second = Instant.now().minus(java.time.Duration.ofDays(1))
            .truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        final String body = """
            {
              "packages": {
                "acme/foo": {
                  "1.0.0": {"version": "1.0.0", "time": "%s"},
                  "2.0.0": {"version": "2.0.0", "time": "%s"}
                }
              }
            }
            """.formatted(first, second);
        this.upstream.put("/p2/acme/foo.json", body);
        this.handler.handle(
            new RequestLine(RqMethod.GET, "/p2/acme/foo.json"),
            "alice", com.auto1.pantera.audit.AuditContext.NONE
        ).get();
        assertThat(
            "evaluateWithKnownDate must be invoked per version",
            this.cooldown.knownDateCalls(),
            equalTo(2)
        );
        assertThat(
            "evaluate (inspector path) must not be invoked",
            this.cooldown.evaluateCalls(),
            equalTo(0)
        );
        assertThat(this.cooldown.knownDateFor("1.0.0"), equalTo(Optional.of(first)));
        assertThat(this.cooldown.knownDateFor("2.0.0"), equalTo(Optional.of(second)));
    }

    @Test
    void versionReleasedBeforeTheWindowIsShownWithoutAskingCooldown() throws Exception {
        final String yesterday = Instant.now().minus(java.time.Duration.ofDays(1)).toString();
        final String body = """
            {
              "packages": {
                "acme/foo": {
                  "1.0.0": {"version": "1.0.0", "time": "2024-01-01T00:00:00+00:00"},
                  "2.0.0": {"version": "2.0.0", "time": "%s"},
                  "3.0.0": {"version": "3.0.0"}
                }
              }
            }
            """.formatted(yesterday);
        this.upstream.put("/p2/acme/foo.json", body);
        // Cooldown would hide every version it is asked about.
        this.cooldown.block("1.0.0", "2.0.0", "3.0.0");
        final Response resp = this.handler.handle(
            new RequestLine(RqMethod.GET, "/p2/acme/foo.json"),
            "alice", com.auto1.pantera.audit.AuditContext.NONE
        ).get();
        final String text = new String(bodyToBytes(resp), StandardCharsets.UTF_8);
        assertThat("released long ago: shown", text.contains("\"1.0.0\""), is(true));
        assertThat("released yesterday: asked, hidden", text.contains("\"2.0.0\""), is(false));
        assertThat("no release date: asked, hidden", text.contains("\"3.0.0\""), is(false));
        assertThat(
            "only versions inside the window or without a date are asked",
            this.cooldown.askedVersions(), containsInAnyOrder("2.0.0", "3.0.0")
        );
    }

    @Test
    void decidesByReleaseDateWhenCooldownCannotCheck() throws Exception {
        this.upstream.put("/p2/acme/foo.json", ComposerPackageMetadataHandlerTest.dated());
        this.cooldown.unchecked();
        final Response resp = this.handler.handle(
            new RequestLine(RqMethod.GET, "/p2/acme/foo.json"),
            "alice", com.auto1.pantera.audit.AuditContext.NONE
        ).get();
        assertThat(
            "old and undated kept, young hidden",
            versionsOf(MAPPER.readTree(bodyToBytes(resp)), "acme/foo"),
            containsInAnyOrder("1.0.0", "3.0.0")
        );
    }

    @Test
    void decidesByReleaseDateWhenTheEvaluationFails() throws Exception {
        this.upstream.put("/p2/acme/foo.json", ComposerPackageMetadataHandlerTest.dated());
        this.cooldown.failing();
        final Response resp = this.handler.handle(
            new RequestLine(RqMethod.GET, "/p2/acme/foo.json"),
            "alice", com.auto1.pantera.audit.AuditContext.NONE
        ).get();
        assertThat(
            versionsOf(MAPPER.readTree(bodyToBytes(resp)), "acme/foo"),
            containsInAnyOrder("1.0.0", "3.0.0")
        );
    }

    @Test
    void nestedPathsAreRejected() {
        assertThat(
            this.handler.matches("/packages/vendor/package/extra.json"),
            is(false)
        );
        assertThat(
            this.handler.matches("/p2/vendor"),
            is(false)
        );
    }

    @Test
    void devFileEvaluatesCooldownUnderTheBasePackageName() throws Exception {
        this.upstream.put(
            "/p2/acme/foo~dev.json", perPackageJson("acme/foo", "dev-main", "1.x-dev")
        );
        this.cooldown.block("dev-main");
        final Response resp = this.handler.handle(
            new RequestLine(RqMethod.GET, "/p2/acme/foo~dev.json"),
            "alice", com.auto1.pantera.audit.AuditContext.NONE
        ).get();
        MatcherAssert.assertThat(
            "dev file still served", resp.status().success(), new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "blocked dev version dropped",
            versionsOf(MAPPER.readTree(bodyToBytes(resp)), "acme/foo"),
            new IsEqual<>(Set.of("1.x-dev"))
        );
        MatcherAssert.assertThat(
            "cooldown keyed under the dist-download name",
            this.cooldown.artifacts(), new IsEqual<>(Set.of("acme/foo"))
        );
    }

    @Test
    void minifiedMetadataKeepsInheritedFieldsWhenTheNewestIsBlocked() throws Exception {
        this.upstream.put("/p2/acme/foo.json", MINIFIED);
        this.cooldown.block("2.0.0");
        final Response resp = this.handler.handle(
            new RequestLine(RqMethod.GET, "/p2/acme/foo.json"),
            "alice", com.auto1.pantera.audit.AuditContext.NONE
        ).get();
        final JsonNode doc = MAPPER.readTree(bodyToBytes(resp));
        final JsonNode versions = doc.get("packages").get("acme/foo");
        MatcherAssert.assertThat(
            "blocked newest entry removed", versions.size(), new IsEqual<>(2)
        );
        final JsonNode first = versions.get(0);
        MatcherAssert.assertThat(
            "1.1.0 now leads the list", first.get("version").asText(), new IsEqual<>("1.1.0")
        );
        MatcherAssert.assertThat(
            "1.1.0 keeps the inherited name", first.path("name").asText(), new IsEqual<>("acme/foo")
        );
        MatcherAssert.assertThat(
            "1.1.0 keeps the inherited require",
            first.path("require").path("php").asText(), new IsEqual<>(">=8.1")
        );
        MatcherAssert.assertThat(
            "1.1.0 keeps the inherited require-dev",
            first.has("require-dev"), new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "1.1.0 keeps its own dist",
            first.path("dist").path("reference").asText(), new IsEqual<>("c110")
        );
        final JsonNode last = versions.get(1);
        MatcherAssert.assertThat(
            "1.0.0 overrides require", last.path("require").path("php").asText(),
            new IsEqual<>(">=7.4")
        );
        MatcherAssert.assertThat(
            "1.0.0 honours __unset of require-dev", last.has("require-dev"), new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "1.0.0 keeps the inherited name", last.path("name").asText(), new IsEqual<>("acme/foo")
        );
        MatcherAssert.assertThat(
            "served expanded, so the minified marker is gone",
            doc.has("minified"), new IsEqual<>(false)
        );
    }

    @Test
    void minifiedMetadataPassesThroughVerbatimWhenNothingIsBlocked() throws Exception {
        this.upstream.put("/p2/acme/foo.json", MINIFIED);
        final Response resp = this.handler.handle(
            new RequestLine(RqMethod.GET, "/p2/acme/foo.json"),
            "alice", com.auto1.pantera.audit.AuditContext.NONE
        ).get();
        MatcherAssert.assertThat(
            new String(bodyToBytes(resp), StandardCharsets.UTF_8), new IsEqual<>(MINIFIED)
        );
    }

    // ===== Helpers =====

    /**
     * Metadata of acme/foo: 1.0.0 released long ago, 2.0.0 yesterday, 3.0.0
     * without a date.
     * @return JSON
     */
    private static String dated() {
        return String.format(
            "{\"packages\":{\"acme/foo\":{"
                + "\"1.0.0\":{\"version\":\"1.0.0\",\"time\":\"2024-01-01T00:00:00+00:00\"},"
                + "\"2.0.0\":{\"version\":\"2.0.0\",\"time\":\"%s\"},"
                + "\"3.0.0\":{\"version\":\"3.0.0\"}}}}",
            Instant.now().minus(java.time.Duration.ofDays(1)).toString()
        );
    }

    private static String perPackageJson(final String name, final String... versions) {
        final StringBuilder sb = new StringBuilder();
        sb.append("{\"packages\":{\"").append(name).append("\":{");
        for (int idx = 0; idx < versions.length; idx++) {
            if (idx > 0) {
                sb.append(',');
            }
            final String v = versions[idx];
            sb.append('"').append(v).append("\":{\"name\":\"").append(name)
                .append("\",\"version\":\"").append(v).append("\"}");
        }
        sb.append("}}}");
        return sb.toString();
    }

    private static Set<String> versionsOf(final JsonNode node, final String pkg) {
        final Set<String> out = new HashSet<>();
        final JsonNode vers = node.get("packages").get(pkg);
        if (vers != null && vers.isObject()) {
            vers.fieldNames().forEachRemaining(out::add);
        }
        return out;
    }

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

    /** Scripted cooldown service: flags listed versions as blocked. */
    private static final class ScriptedCooldown implements CooldownService {
        private final Set<String> blocked = new HashSet<>();
        private final Set<String> artifacts = new HashSet<>();
        private final Map<String, Optional<Instant>> knownDates = new HashMap<>();
        private int evaluateCalls;
        private int knownDateCalls;
        private String mode = "verdict";

        void unchecked() {
            this.mode = "unchecked";
        }

        void failing() {
            this.mode = "failing";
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

        Set<String> artifacts() {
            return this.artifacts;
        }

        int evaluateCalls() {
            return this.evaluateCalls;
        }

        int knownDateCalls() {
            return this.knownDateCalls;
        }

        Set<String> askedVersions() {
            return this.knownDates.keySet();
        }

        Optional<Instant> knownDateFor(final String version) {
            return this.knownDates.getOrDefault(version, Optional.empty());
        }

        @Override
        public CompletableFuture<CooldownResult> evaluate(
            final CooldownRequest request, final CooldownInspector inspector
        ) {
            this.evaluateCalls++;
            return this.decide(request);
        }

        @Override
        public CompletableFuture<CooldownResult> evaluateWithKnownDate(
            final CooldownRequest request, final Optional<Instant> knownReleaseDate
        ) {
            this.knownDateCalls++;
            this.knownDates.put(request.version(), knownReleaseDate);
            return this.decide(request);
        }

        private CompletableFuture<CooldownResult> decide(final CooldownRequest request) {
            this.artifacts.add(request.artifact());
            if ("unchecked".equals(this.mode)) {
                return CompletableFuture.completedFuture(CooldownResult.unchecked());
            }
            if ("failing".equals(this.mode)) {
                return CompletableFuture.failedFuture(new IllegalStateException("cooldown down"));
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

}
