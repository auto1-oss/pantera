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
import com.auto1.pantera.http.RsStatus;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.log.RequestTrace;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqMethod;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;
import javax.json.Json;
import javax.json.JsonArray;
import javax.json.JsonObject;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Test;

/**
 * Test for {@link VersionsSlice}.
 *
 * @since 2.2.21
 */
@SuppressWarnings("PMD.TooManyMethods")
final class VersionsSliceTest {

    /**
     * Now.
     */
    private static final Instant NOW = Instant.parse("2026-06-10T00:00:00Z");

    /**
     * Provider versions path.
     */
    private static final String PROVIDER = "/v1/providers/example/demo/versions";

    /**
     * Module versions path.
     */
    private static final String MODULE = "/v1/modules/example/vpc/aws/versions";

    @Test
    void youngVersionRemoved() throws Exception {
        final Response res = VersionsSliceTest.provider(
            new Cool(false),
            VersionsSliceTest.listing(
                VersionsSliceTest.entry("1.0.0", 30), VersionsSliceTest.entry("1.1.0", 2)
            )
        ).response(VersionsSliceTest.get(VersionsSliceTest.PROVIDER), Headers.EMPTY, Content.EMPTY)
            .get();
        MatcherAssert.assertThat("served", res.status(), new IsEqual<>(RsStatus.OK));
        MatcherAssert.assertThat(
            "only the old one", VersionsSliceTest.versions(res), new IsEqual<>(List.of("1.0.0"))
        );
    }

    @Test
    void oldVersionKept() throws Exception {
        final Cool cool = new Cool(false);
        final Response res = VersionsSliceTest.provider(
            cool,
            VersionsSliceTest.listing(
                VersionsSliceTest.entry("1.0.0", 30), VersionsSliceTest.entry("1.1.0", 8)
            )
        ).response(VersionsSliceTest.get(VersionsSliceTest.PROVIDER), Headers.EMPTY, Content.EMPTY)
            .get();
        MatcherAssert.assertThat(
            "both kept",
            VersionsSliceTest.versions(res), new IsEqual<>(List.of("1.0.0", "1.1.0"))
        );
        MatcherAssert.assertThat(
            "older than the window is not evaluated", cool.seen.size(), new IsEqual<>(0)
        );
    }

    @Test
    void undatedKept() throws Exception {
        final Response res = VersionsSliceTest.provider(
            new Cool(false),
            "{\"versions\":[{\"version\":\"1.0.0\",\"discovered\":\"2026-01-01T00:00:00Z\"},"
                + "{\"version\":\"1.1.0\"}]}"
        ).response(VersionsSliceTest.get(VersionsSliceTest.PROVIDER), Headers.EMPTY, Content.EMPTY)
            .get();
        MatcherAssert.assertThat(
            "a version the registry gives no date stays",
            VersionsSliceTest.versions(res), new IsEqual<>(List.of("1.0.0", "1.1.0"))
        );
    }

    @Test
    void undatedHiddenWhileTheDatesCannotBeRead() throws Exception {
        final String body =
            "{\"versions\":[{\"version\":\"1.0.0\",\"discovered\":\"2026-01-01T00:00:00Z\"},"
                + "{\"version\":\"1.1.0\"}]}";
        final Response res = VersionsSliceTest.over(
            (line, headers, none) -> CompletableFuture.completedFuture(
                line.uri().getPath().startsWith("/v2/")
                    ? ResponseBuilder.internalError().build()
                    : ResponseBuilder.ok().body(body.getBytes(StandardCharsets.UTF_8)).build()
            )
        ).response(VersionsSliceTest.get(VersionsSliceTest.PROVIDER), Headers.EMPTY, Content.EMPTY)
            .get();
        MatcherAssert.assertThat(
            "a version whose date lookup failed is hidden, the old one stays",
            VersionsSliceTest.versions(res), new IsEqual<>(List.of("1.0.0"))
        );
    }

    @Test
    void unblockedYoungKept() throws Exception {
        final Cool cool = new Cool(true);
        final Response res = VersionsSliceTest.provider(
            cool,
            VersionsSliceTest.listing(
                VersionsSliceTest.entry("1.0.0", 30), VersionsSliceTest.entry("1.1.0", 2)
            )
        ).response(VersionsSliceTest.get(VersionsSliceTest.PROVIDER), Headers.EMPTY, Content.EMPTY)
            .get();
        MatcherAssert.assertThat(
            "the unblocked young version stays",
            VersionsSliceTest.versions(res), new IsEqual<>(List.of("1.0.0", "1.1.0"))
        );
        MatcherAssert.assertThat("evaluated", cool.seen.size(), new IsEqual<>(1));
    }

    @Test
    void uncheckedYoungVersionRemoved() throws Exception {
        final Response res = VersionsSliceTest.provider(
            Cool.breakerOpen(),
            VersionsSliceTest.listing(
                VersionsSliceTest.entry("1.0.0", 30), VersionsSliceTest.entry("1.1.0", 2)
            )
        ).response(VersionsSliceTest.get(VersionsSliceTest.PROVIDER), Headers.EMPTY, Content.EMPTY)
            .get();
        MatcherAssert.assertThat("served", res.status(), new IsEqual<>(RsStatus.OK));
        MatcherAssert.assertThat(
            "a young version cooldown did not judge is hidden",
            VersionsSliceTest.versions(res), new IsEqual<>(List.of("1.0.0"))
        );
    }

    @Test
    void allHiddenWhileCooldownCannotCheckSaysSo() throws Exception {
        final Response res = VersionsSliceTest.provider(
            Cool.breakerOpen(), VersionsSliceTest.listing(VersionsSliceTest.entry("1.1.0", 2))
        ).response(VersionsSliceTest.get(VersionsSliceTest.PROVIDER), Headers.EMPTY, Content.EMPTY)
            .get();
        MatcherAssert.assertThat(
            res.headers().values("X-Pantera-Cooldown"), new IsEqual<>(List.of("unavailable"))
        );
    }

    @Test
    void storedVersionKeptWhileTheDatesCannotBeRead() throws Exception {
        final String body =
            "{\"versions\":[{\"version\":\"1.0.0\",\"discovered\":\"2026-01-01T00:00:00Z\"},"
                + "{\"version\":\"1.1.0\"},{\"version\":\"1.2.0\"}]}";
        final com.auto1.pantera.asto.Storage storage =
            new com.auto1.pantera.asto.memory.InMemoryStorage();
        storage.save(
            new com.auto1.pantera.asto.Key.From(
                "providers/example/demo/1.1.0/terraform-provider-demo_1.1.0_SHA256SUMS"
            ),
            new Content.From("sums".getBytes(StandardCharsets.UTF_8))
        ).join();
        final Response res = new VersionsSlice(
            new RegistryClient(
                (line, headers, none) -> CompletableFuture.completedFuture(
                    line.uri().getPath().startsWith("/v2/")
                        ? ResponseBuilder.internalError().build()
                        : ResponseBuilder.ok().body(body.getBytes(StandardCharsets.UTF_8)).build()
                ),
                VersionsSliceTest.clock(), URI.create("https://registry.example.org")
            ),
            new Cool(false), "tf", VersionsSlice.Kind.PROVIDER,
            () -> Duration.ofDays(7), VersionsSliceTest.clock(), storage
        ).response(VersionsSliceTest.get(VersionsSliceTest.PROVIDER), Headers.EMPTY, Content.EMPTY)
            .get();
        MatcherAssert.assertThat(
            "the stored version stays, the one not stored is hidden",
            VersionsSliceTest.versions(res), new IsEqual<>(List.of("1.0.0", "1.1.0"))
        );
    }

    @Test
    void storedProviderVersionsFoundWithOneListing() throws Exception {
        final String body =
            "{\"versions\":[{\"version\":\"1.0.0\",\"discovered\":\"2026-01-01T00:00:00Z\"},"
                + "{\"version\":\"1.1.0\"},{\"version\":\"1.2.0\"},{\"version\":\"1.3.0\"}]}";
        final Counting storage = new Counting();
        for (final String version : List.of("1.1.0", "1.3.0")) {
            storage.save(
                new com.auto1.pantera.asto.Key.From(
                    "providers/example/demo/" + version + "/terraform-provider-demo_"
                        + version + "_SHA256SUMS"
                ),
                new Content.From("sums".getBytes(StandardCharsets.UTF_8))
            ).join();
        }
        storage.save(
            new com.auto1.pantera.asto.Key.From(
                "providers/example/demo/1.2.0/terraform-provider-demo_1.2.0_linux_amd64.zip"
            ),
            new Content.From("zip".getBytes(StandardCharsets.UTF_8))
        ).join();
        final Response res = new VersionsSlice(
            VersionsSliceTest.v2Down(body), new Cool(false), "tf", VersionsSlice.Kind.PROVIDER,
            () -> Duration.ofDays(7), VersionsSliceTest.clock(), storage
        ).response(VersionsSliceTest.get(VersionsSliceTest.PROVIDER), Headers.EMPTY, Content.EMPTY)
            .get();
        MatcherAssert.assertThat(
            "versions whose SHA256SUMS is stored stay",
            VersionsSliceTest.versions(res), new IsEqual<>(List.of("1.0.0", "1.1.0", "1.3.0"))
        );
        MatcherAssert.assertThat("one listing", storage.lists.get(), new IsEqual<>(1));
        MatcherAssert.assertThat("no HEAD per version", storage.heads.get(), new IsEqual<>(0));
    }

    @Test
    void storedModuleVersionsFoundWithOneListing() throws Exception {
        final String body = "{\"modules\":[{\"source\":\"example/vpc/aws\",\"versions\":["
            + "{\"version\":\"3.0.0\",\"discovered\":\"2026-01-01T00:00:00Z\"},"
            + "{\"version\":\"3.1.0\"},{\"version\":\"3.2.0\"}]}]}";
        final Counting storage = new Counting();
        storage.save(
            new com.auto1.pantera.asto.Key.From("modules/example/vpc/aws/3.2.0.tar.gz"),
            new Content.From("tgz".getBytes(StandardCharsets.UTF_8))
        ).join();
        final Response res = new VersionsSlice(
            VersionsSliceTest.v2Down(body), new Cool(false), "tf", VersionsSlice.Kind.MODULE,
            () -> Duration.ofDays(7), VersionsSliceTest.clock(), storage
        ).response(VersionsSliceTest.get(VersionsSliceTest.MODULE), Headers.EMPTY, Content.EMPTY)
            .get();
        final List<String> got = new ArrayList<>(0);
        for (final var ver : VersionsSliceTest.json(res).getJsonArray("modules").getJsonObject(0)
            .getJsonArray("versions")) {
            got.add(ver.asJsonObject().getString("version"));
        }
        MatcherAssert.assertThat(
            "the stored module version stays", got, new IsEqual<>(List.of("3.0.0", "3.2.0"))
        );
        MatcherAssert.assertThat("one listing", storage.lists.get(), new IsEqual<>(1));
        MatcherAssert.assertThat("no HEAD per version", storage.heads.get(), new IsEqual<>(0));
    }

    @Test
    void allBlocked403() throws Exception {
        final Headers headers = Headers.from("X-Pantera-Ctx-Probe", "x");
        final Response res = VersionsSliceTest.provider(
            new Cool(false),
            VersionsSliceTest.listing(VersionsSliceTest.entry("1.1.0", 2))
        ).response(VersionsSliceTest.get(VersionsSliceTest.PROVIDER), headers, Content.EMPTY).get();
        MatcherAssert.assertThat("forbidden", res.status(), new IsEqual<>(RsStatus.FORBIDDEN));
        MatcherAssert.assertThat(
            "marker",
            res.headers().values("X-Pantera-Cooldown"), new IsEqual<>(List.of("all-blocked"))
        );
    }

    @Test
    void moduleListFilteredTheSameWay() throws Exception {
        final Cool cool = new Cool(false);
        final String body = "{\"modules\":[{\"source\":\"example/vpc/aws\",\"versions\":["
            + "{\"version\":\"3.0.0\",\"discovered\":\"2026-01-01T00:00:00Z\"},"
            + "{\"version\":\"3.1.0\",\"discovered\":\"2026-06-09T00:00:00Z\"}]}]}";
        final Response res = new VersionsSlice(
            new RegistryClient(
                VersionsSliceTest.upstream(body, new ArrayList<>(0)), VersionsSliceTest.clock(),
                URI.create("https://registry.example.org")
            ),
            cool, "tf", VersionsSlice.Kind.MODULE, () -> Duration.ofDays(7), VersionsSliceTest.clock()
        ).response(VersionsSliceTest.get(VersionsSliceTest.MODULE), Headers.EMPTY, Content.EMPTY)
            .get();
        final JsonObject json = VersionsSliceTest.json(res);
        MatcherAssert.assertThat(
            "shape kept",
            json.getJsonArray("modules").getJsonObject(0).getString("source"),
            new IsEqual<>("example/vpc/aws")
        );
        final List<String> got = new ArrayList<>(0);
        for (final var ver : json.getJsonArray("modules").getJsonObject(0)
            .getJsonArray("versions")) {
            got.add(ver.asJsonObject().getString("version"));
        }
        MatcherAssert.assertThat("young module removed", got, new IsEqual<>(List.of("3.0.0")));
        MatcherAssert.assertThat(
            "artifact is ns/name/provider",
            cool.seen.get(0).artifact(), new IsEqual<>("example/vpc/aws")
        );
    }

    @Test
    void replayStoresNothing() throws Exception {
        final List<String> asked = new CopyOnWriteArrayList<>();
        final Response res = new VersionsSlice(
            new RegistryClient(
                VersionsSliceTest.upstream(
                    VersionsSliceTest.listing(
                        VersionsSliceTest.entry("1.0.0", 30), VersionsSliceTest.entry("1.1.0", 2)
                    ),
                    asked
                ),
                VersionsSliceTest.clock(), URI.create("https://registry.example.org")
            ),
            new Cool(false), "tf", VersionsSlice.Kind.PROVIDER,
            () -> Duration.ofDays(7), VersionsSliceTest.clock()
        ).response(
            VersionsSliceTest.get(VersionsSliceTest.PROVIDER),
            Headers.from(RequestTrace.HEADER, "t1"), Content.EMPTY
        ).get();
        MatcherAssert.assertThat("answered", res.status(), new IsEqual<>(RsStatus.OK));
        MatcherAssert.assertThat(
            "filtered as for a client",
            VersionsSliceTest.versions(res), new IsEqual<>(List.of("1.0.0"))
        );
        MatcherAssert.assertThat(
            "only the registry was asked, one call", asked.size(), new IsEqual<>(1)
        );
    }

    @Test
    void youngBeyondFiftyRemoved() throws Exception {
        final List<String> entries = new ArrayList<>(0);
        for (int idx = 1; idx <= 60; idx = idx + 1) {
            entries.add(VersionsSliceTest.entry("1." + idx + ".0", 2));
        }
        final Cool cool = new Cool(true);
        final Response res = VersionsSliceTest.provider(
            cool, VersionsSliceTest.listing(entries.toArray(new String[0]))
        ).response(VersionsSliceTest.get(VersionsSliceTest.PROVIDER), Headers.EMPTY, Content.EMPTY)
            .get();
        MatcherAssert.assertThat(
            "the newest fifty are evaluated", cool.seen.size(), new IsEqual<>(50)
        );
        final List<String> got = VersionsSliceTest.versions(res);
        MatcherAssert.assertThat("fifty kept", got.size(), new IsEqual<>(50));
        MatcherAssert.assertThat(
            "the oldest young ones are removed, never let through unevaluated",
            got.contains("1.1.0") || got.contains("1.10.0"), new IsEqual<>(false)
        );
    }

    @Test
    void otherFieldsKept() throws Exception {
        final Response res = VersionsSliceTest.provider(
            new Cool(false),
            "{\"id\":\"example/demo\",\"versions\":[{\"version\":\"1.0.0\","
                + "\"protocols\":[\"5.0\"],\"discovered\":\"2026-01-01T00:00:00Z\"}]}"
        ).response(VersionsSliceTest.get(VersionsSliceTest.PROVIDER), Headers.EMPTY, Content.EMPTY)
            .get();
        final JsonObject json = VersionsSliceTest.json(res);
        MatcherAssert.assertThat("id", json.getString("id"), new IsEqual<>("example/demo"));
        MatcherAssert.assertThat(
            "protocols",
            json.getJsonArray("versions").getJsonObject(0).getJsonArray("protocols").getString(0),
            new IsEqual<>("5.0")
        );
    }

    @Test
    void loginIsTheCooldownUser() throws Exception {
        final Cool cool = new Cool(false);
        VersionsSliceTest.provider(
            cool, VersionsSliceTest.listing(VersionsSliceTest.entry("1.1.0", 2))
        ).response(
            VersionsSliceTest.get(VersionsSliceTest.PROVIDER),
            Headers.from("pantera_login", "alice"), Content.EMPTY
        ).get();
        VersionsSliceTest.provider(
            cool, VersionsSliceTest.listing(VersionsSliceTest.entry("1.1.0", 2))
        ).response(VersionsSliceTest.get(VersionsSliceTest.PROVIDER), Headers.EMPTY, Content.EMPTY)
            .get();
        MatcherAssert.assertThat(
            "login", cool.seen.get(0).requestedBy(), new IsEqual<>("alice")
        );
        MatcherAssert.assertThat(
            "no credentials", cool.seen.get(1).requestedBy(), new IsEqual<>("anonymous")
        );
        MatcherAssert.assertThat(
            "artifact is ns/type", cool.seen.get(0).artifact(), new IsEqual<>("example/demo")
        );
        MatcherAssert.assertThat(
            "type", cool.seen.get(0).repoType(), new IsEqual<>("terraform-proxy")
        );
    }

    @Test
    void invalidSegmentIs404() throws Exception {
        MatcherAssert.assertThat(
            VersionsSliceTest.provider(new Cool(false), "{\"versions\":[]}").response(
                VersionsSliceTest.get("/v1/providers/exa%20mple/demo/versions"),
                Headers.EMPTY, Content.EMPTY
            ).get().status(),
            new IsEqual<>(RsStatus.NOT_FOUND)
        );
    }

    @Test
    void upstreamFailureMapped() throws Exception {
        final Slice down = (line, headers, body) ->
            CompletableFuture.completedFuture(ResponseBuilder.internalError().build());
        final Slice gone = (line, headers, body) ->
            CompletableFuture.completedFuture(ResponseBuilder.notFound().build());
        MatcherAssert.assertThat(
            "5xx is a bad gateway",
            VersionsSliceTest.over(down).response(
                VersionsSliceTest.get(VersionsSliceTest.PROVIDER), Headers.EMPTY, Content.EMPTY
            ).get().status(),
            new IsEqual<>(RsStatus.BAD_GATEWAY)
        );
        MatcherAssert.assertThat(
            "404 stays 404",
            VersionsSliceTest.over(gone).response(
                VersionsSliceTest.get(VersionsSliceTest.PROVIDER), Headers.EMPTY, Content.EMPTY
            ).get().status(),
            new IsEqual<>(RsStatus.NOT_FOUND)
        );
    }

    @Test
    void cooldownOffServesTheListAsIs() throws Exception {
        final Response res = new VersionsSlice(
            new RegistryClient(
                VersionsSliceTest.upstream(
                    "{\"versions\":[{\"version\":\"1.0.0\"}]}", new ArrayList<>(0)
                ),
                VersionsSliceTest.clock(), URI.create("https://registry.example.org")
            ),
            new Cool(false), "tf", VersionsSlice.Kind.PROVIDER,
            () -> Duration.ZERO, VersionsSliceTest.clock()
        ).response(VersionsSliceTest.get(VersionsSliceTest.PROVIDER), Headers.EMPTY, Content.EMPTY)
            .get();
        MatcherAssert.assertThat(
            "no window, nothing hidden",
            VersionsSliceTest.versions(res), new IsEqual<>(List.of("1.0.0"))
        );
    }

    @Test
    void mixedCaseProviderIsOneArtifact() throws Exception {
        final Cool cool = new Cool(false);
        VersionsSliceTest.provider(
            cool, VersionsSliceTest.listing(VersionsSliceTest.entry("1.1.0", 2))
        ).response(
            VersionsSliceTest.get("/v1/providers/Example/Demo/versions"), Headers.EMPTY,
            Content.EMPTY
        ).get();
        MatcherAssert.assertThat(
            "cooldown blocks and unblocks one spelling",
            cool.seen.get(0).artifact(), new IsEqual<>("example/demo")
        );
    }

    private static VersionsSlice provider(final Cool cool, final String body) {
        return new VersionsSlice(
            new RegistryClient(
                VersionsSliceTest.upstream(body, new ArrayList<>(0)), VersionsSliceTest.clock(),
                URI.create("https://registry.example.org")
            ),
            cool, "tf", VersionsSlice.Kind.PROVIDER,
            (Supplier<Duration>) () -> Duration.ofDays(7), VersionsSliceTest.clock()
        );
    }

    private static VersionsSlice over(final Slice upstream) {
        return new VersionsSlice(
            new RegistryClient(
                upstream, VersionsSliceTest.clock(), URI.create("https://registry.example.org")
            ),
            new Cool(false), "tf", VersionsSlice.Kind.PROVIDER,
            () -> Duration.ofDays(7), VersionsSliceTest.clock()
        );
    }

    private static Clock clock() {
        return Clock.fixed(VersionsSliceTest.NOW, ZoneOffset.UTC);
    }

    private static RequestLine get(final String path) {
        return new RequestLine(RqMethod.GET, path);
    }

    private static String entry(final String version, final int days) {
        return String.format(
            "{\"version\":\"%s\",\"discovered\":\"%s\"}",
            version, VersionsSliceTest.NOW.minus(Duration.ofDays(days))
        );
    }

    private static String listing(final String... entries) {
        return "{\"versions\":[" + String.join(",", entries) + "]}";
    }

    private static Slice upstream(final String body, final List<String> asked) {
        return (line, headers, none) -> {
            asked.add(line.uri().getPath());
            return CompletableFuture.completedFuture(
                ResponseBuilder.ok().body(body.getBytes(StandardCharsets.UTF_8)).build()
            );
        };
    }

    private static JsonObject json(final Response res) throws Exception {
        return Json.createReader(
            new java.io.StringReader(
                new String(res.body().asBytesFuture().get(), StandardCharsets.UTF_8)
            )
        ).readObject();
    }

    private static List<String> versions(final Response res) throws Exception {
        final JsonArray arr = VersionsSliceTest.json(res).getJsonArray("versions");
        final List<String> out = new ArrayList<>(arr.size());
        for (final var item : arr) {
            out.add(item.asJsonObject().getString("version"));
        }
        return out;
    }

    /**
     * Cooldown fake: a version evaluated is blocked unless it says allowed.
     */
    private static final class Cool implements CooldownService {
        /**
         * Requests evaluated.
         */
        private final List<CooldownRequest> seen = new CopyOnWriteArrayList<>();

        /**
         * Whether the admin unblocked everything.
         */
        private final boolean allowed;

        /**
         * Whether every version comes back unjudged, as while the circuit
         * breaker of the cooldown service is open.
         */
        private final boolean unchecked;

        Cool(final boolean allowed) {
            this(allowed, false);
        }

        private Cool(final boolean allowed, final boolean unchecked) {
            this.allowed = allowed;
            this.unchecked = unchecked;
        }

        /**
         * Cooldown whose circuit breaker is open.
         * @return Fake that judges nothing
         */
        static Cool breakerOpen() {
            return new Cool(false, true);
        }

        @Override
        public CompletableFuture<CooldownResult> evaluate(
            final CooldownRequest request, final CooldownInspector inspector
        ) {
            throw new IllegalStateException("the release date is known");
        }

        @Override
        public CompletableFuture<CooldownResult> evaluateWithKnownDate(
            final CooldownRequest request, final Optional<Instant> date
        ) {
            this.seen.add(request);
            final CompletableFuture<CooldownResult> res;
            if (this.unchecked) {
                res = CompletableFuture.completedFuture(CooldownResult.unchecked());
            } else if (this.allowed) {
                res = CompletableFuture.completedFuture(CooldownResult.allowed());
            } else {
                res = CompletableFuture.completedFuture(
                    CooldownResult.blocked(
                        new CooldownBlock(
                            request.repoType(), request.repoName(), request.artifact(),
                            request.version(), CooldownReason.FRESH_RELEASE,
                            VersionsSliceTest.NOW, VersionsSliceTest.NOW.plusSeconds(60),
                            List.of()
                        )
                    )
                );
            }
            return res;
        }

        @Override
        public CompletableFuture<Void> unblock(
            final String type, final String repo, final String artifact,
            final String version, final String actor
        ) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<Void> unblockAll(
            final String type, final String repo, final String actor
        ) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<List<CooldownBlock>> activeBlocks(
            final String type, final String repo
        ) {
            return CompletableFuture.completedFuture(List.of());
        }
    }

    /**
     * Registry whose versions list answers {@code body} and whose v2 API
     * fails: the dates cannot be read.
     * @param body Versions list
     * @return Registry client
     */
    private static RegistryClient v2Down(final String body) {
        return new RegistryClient(
            (line, headers, none) -> CompletableFuture.completedFuture(
                line.uri().getPath().startsWith("/v2/")
                    ? ResponseBuilder.internalError().build()
                    : ResponseBuilder.ok().body(body.getBytes(StandardCharsets.UTF_8)).build()
            ),
            VersionsSliceTest.clock(), URI.create("https://registry.example.org")
        );
    }

    /**
     * Storage in memory that counts the existence checks and listings asked
     * of it.
     */
    private static final class Counting extends com.auto1.pantera.asto.Storage.Wrap {

        /**
         * Existence checks.
         */
        private final java.util.concurrent.atomic.AtomicInteger heads =
            new java.util.concurrent.atomic.AtomicInteger();

        /**
         * Listings.
         */
        private final java.util.concurrent.atomic.AtomicInteger lists =
            new java.util.concurrent.atomic.AtomicInteger();

        Counting() {
            super(new com.auto1.pantera.asto.memory.InMemoryStorage());
        }

        @Override
        public CompletableFuture<Boolean> exists(final com.auto1.pantera.asto.Key key) {
            this.heads.incrementAndGet();
            return super.exists(key);
        }

        @Override
        public CompletableFuture<java.util.Collection<com.auto1.pantera.asto.Key>> list(
            final com.auto1.pantera.asto.Key prefix
        ) {
            this.lists.incrementAndGet();
            return super.list(prefix);
        }

        @Override
        public CompletableFuture<com.auto1.pantera.asto.ListResult> list(
            final com.auto1.pantera.asto.Key prefix, final String delimiter
        ) {
            this.lists.incrementAndGet();
            return super.list(prefix, delimiter);
        }
    }
}
