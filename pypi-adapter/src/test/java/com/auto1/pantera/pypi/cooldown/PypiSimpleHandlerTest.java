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

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;

/**
 * Integration-style tests for {@link PypiSimpleHandler}.
 *
 * @since 2.2.0
 */
final class PypiSimpleHandlerTest {

    private ScriptedSlice upstream;
    private ScriptedCooldown cooldown;
    private PypiSimpleHandler handler;

    @BeforeEach
    void setUp() {
        this.upstream = new ScriptedSlice();
        this.cooldown = new ScriptedCooldown();
        this.handler = new PypiSimpleHandler(
            this.upstream, this.cooldown, "pypi-proxy", "pypi-test"
        );
    }

    @Test
    void matchesSimplePathButNotJson() {
        assertThat(this.handler.matches("/simple/foo/"), is(true));
        assertThat(this.handler.matches("/simple/foo"), is(true));
        assertThat(this.handler.matches("/pypi/foo/json"), is(false));
        assertThat(this.handler.matches("/packages/foo-1.0.0.tar.gz"), is(false));
    }

    @Test
    void blockedVersionRemovedFromSimpleIndex() throws Exception {
        this.upstream.put(
            "/simple/foo/",
            simpleHtml("foo", "1.0.0", "1.1.0", "1.2.0")
        );
        this.cooldown.block("1.2.0");
        final Response resp = this.handler.handle(
            new RequestLine(RqMethod.GET, "/simple/foo/"), false, "alice", Headers.EMPTY
        ).get();
        assertThat(resp.status().success(), is(true));
        final String body = new String(bodyBytes(resp), StandardCharsets.UTF_8);
        assertThat(body, containsString("foo-1.0.0.tar.gz"));
        assertThat(body, containsString("foo-1.1.0.tar.gz"));
        assertThat(body, not(containsString("foo-1.2.0.tar.gz")));
    }

    @Test
    void decidesByUploadTimeWhenCooldownCannotCheck() throws Exception {
        final String yesterday = Instant.now().minus(java.time.Duration.ofDays(1)).toString();
        this.upstream.put(
            "/simple/foo/",
            "<!DOCTYPE html><html><body>\n"
                + "<a href=\"../../packages/foo-1.0.0.tar.gz#sha256=abc\""
                + " data-upload-time=\"2024-01-01T00:00:00Z\">foo-1.0.0.tar.gz</a>\n"
                + "<a href=\"../../packages/foo-2.0.0.tar.gz#sha256=abc\""
                + " data-upload-time=\"" + yesterday + "\">foo-2.0.0.tar.gz</a>\n"
                + "<a href=\"../../packages/foo-3.0.0.tar.gz#sha256=abc\">foo-3.0.0.tar.gz</a>\n"
                + "</body></html>"
        );
        this.cooldown.unchecked();
        final Response resp = this.handler.handle(
            new RequestLine(RqMethod.GET, "/simple/foo/"), false, "alice", Headers.EMPTY
        ).get();
        final String body = new String(bodyBytes(resp), StandardCharsets.UTF_8);
        assertThat("released long ago: kept", body, containsString("foo-1.0.0.tar.gz"));
        assertThat("released yesterday: hidden", body, not(containsString("foo-2.0.0.tar.gz")));
        assertThat("no upload time: kept", body, containsString("foo-3.0.0.tar.gz"));
    }

    @Test
    void allHiddenWhileCooldownCannotCheckSaysSo() throws Exception {
        this.upstream.put(
            "/simple/foo/",
            "<!DOCTYPE html><html><body>\n"
                + "<a href=\"../../packages/foo-2.0.0.tar.gz#sha256=abc\" data-upload-time=\""
                + Instant.now().minus(java.time.Duration.ofDays(1)) + "\">foo-2.0.0.tar.gz</a>\n"
                + "</body></html>"
        );
        this.cooldown.unchecked();
        final Response resp = this.handler.handle(
            new RequestLine(RqMethod.GET, "/simple/foo/"), false, "alice", Headers.EMPTY
        ).get();
        assertThat(
            resp.headers().values("X-Pantera-Cooldown"), equalTo(List.of("unavailable"))
        );
    }

    @Test
    void allBlockedReturns404() throws Exception {
        this.upstream.put(
            "/simple/foo/",
            simpleHtml("foo", "1.0.0", "1.1.0")
        );
        this.cooldown.block("1.0.0", "1.1.0");
        final Response resp = this.handler.handle(
            new RequestLine(RqMethod.GET, "/simple/foo/"), false, "alice", Headers.EMPTY
        ).get();
        assertThat(resp.status().code(), equalTo(404));
    }

    @Test
    void noBlockedVersionsForwardsUpstreamBytes() throws Exception {
        final String body = simpleHtml("foo", "1.0.0", "1.1.0");
        this.upstream.put("/simple/foo/", body);
        final Response resp = this.handler.handle(
            new RequestLine(RqMethod.GET, "/simple/foo/"), false, "alice", Headers.EMPTY
        ).get();
        assertThat(resp.status().success(), is(true));
        assertThat(
            new String(bodyBytes(resp), StandardCharsets.UTF_8),
            equalTo(body)
        );
    }

    @Test
    void normalisesPackageNameBeforeCooldownLookup() throws Exception {
        // Upstream serves the same content whether the request is for the raw
        // or normalized form — PyPI tolerates both. The handler must canon-
        // icalize before consulting cooldown, otherwise a request for
        // "/simple/Foo_Bar/" would look up release dates under "Foo_Bar"
        // while the publish path stored them under "foo-bar" (PEP 503).
        this.upstream.put(
            "/simple/Foo_Bar/",
            simpleHtml("foo-bar", "1.0.0")
        );
        this.handler.handle(
            new RequestLine(RqMethod.GET, "/simple/Foo_Bar/"), false, "alice", Headers.EMPTY
        ).get();
        assertThat(this.cooldown.lastArtifact(), equalTo("foo-bar"));
    }

    @Test
    void versionReleasedBeforeTheWindowIsShownWithoutAskingCooldown() throws Exception {
        final String yesterday = Instant.now().minus(java.time.Duration.ofDays(1)).toString();
        this.upstream.put(
            "/simple/foo/",
            "<!DOCTYPE html><html><body>\n"
                + "<a href=\"../../packages/foo-1.0.0.tar.gz#sha256=abc\""
                + " data-upload-time=\"2024-01-01T00:00:00Z\">foo-1.0.0.tar.gz</a>\n"
                + "<a href=\"../../packages/foo-2.0.0.tar.gz#sha256=abc\""
                + " data-upload-time=\"" + yesterday + "\">foo-2.0.0.tar.gz</a>\n"
                + "<a href=\"../../packages/foo-3.0.0.tar.gz#sha256=abc\">foo-3.0.0.tar.gz</a>\n"
                + "</body></html>"
        );
        // Cooldown would hide every version it is asked about.
        this.cooldown.block("1.0.0", "2.0.0", "3.0.0");
        final Response resp = this.handler.handle(
            new RequestLine(RqMethod.GET, "/simple/foo/"), false, "alice", Headers.EMPTY
        ).get();
        final String body = new String(bodyBytes(resp), StandardCharsets.UTF_8);
        assertThat("released long ago: shown", body, containsString("foo-1.0.0.tar.gz"));
        assertThat("released yesterday: asked, hidden", body, not(containsString("foo-2.0.0.tar.gz")));
        assertThat("no upload time: asked, hidden", body, not(containsString("foo-3.0.0.tar.gz")));
        assertThat(
            "only versions inside the window or without a date are asked",
            this.cooldown.asked(), containsInAnyOrder("2.0.0", "3.0.0")
        );
    }

    @Test
    void upstream404ForwardedUnchanged() throws Exception {
        final Response resp = this.handler.handle(
            new RequestLine(RqMethod.GET, "/simple/missing/"), false, "alice", Headers.EMPTY
        ).get();
        assertThat(resp.status().code(), equalTo(404));
    }

    // ===== Helpers =====

    private static byte[] bodyBytes(final Response resp) throws Exception {
        return resp.body().asBytesFuture().get();
    }

    /**
     * Build a minimal PEP 503 Simple Index HTML for {@code pkg} with
     * one {@code .tar.gz} link per version.
     */
    private static String simpleHtml(final String pkg, final String... versions) {
        final StringBuilder html = new StringBuilder();
        html.append("<!DOCTYPE html><html><body>\n");
        for (final String version : versions) {
            html.append("<a href=\"../../packages/").append(pkg).append('-')
                .append(version).append(".tar.gz#sha256=abc\">")
                .append(pkg).append('-').append(version)
                .append(".tar.gz</a>\n");
        }
        html.append("</body></html>");
        return html.toString();
    }

    /** Minimal scripted {@link Slice}. */
    private static final class ScriptedSlice implements Slice {
        private final Map<String, byte[]> script = new HashMap<>();

        void put(final String path, final String body) {
            this.script.put(path, body.getBytes(StandardCharsets.UTF_8));
        }

        @Override
        public CompletableFuture<Response> response(
            final RequestLine line, final Headers headers, final Content body
        ) {
            final byte[] content = this.script.get(line.uri().getPath());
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

    /** Scripted cooldown service. */
    private static final class ScriptedCooldown implements CooldownService {
        private final Set<String> blocked = new HashSet<>();
        private volatile String lastArtifact;
        private volatile boolean unchecked;
        private final List<String> asked = new java.util.concurrent.CopyOnWriteArrayList<>();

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

        String lastArtifact() {
            return this.lastArtifact;
        }

        List<String> asked() {
            return this.asked;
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
            this.lastArtifact = request.artifact();
            this.asked.add(request.version());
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

}
