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
package com.auto1.pantera.npm.proxy.http;

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.asto.Key;
import com.auto1.pantera.asto.Storage;
import com.auto1.pantera.asto.memory.InMemoryStorage;
import com.auto1.pantera.asto.test.TestResource;
import com.auto1.pantera.cooldown.api.CooldownBlock;
import com.auto1.pantera.cooldown.api.CooldownDependency;
import com.auto1.pantera.cooldown.api.CooldownInspector;
import com.auto1.pantera.cooldown.api.CooldownReason;
import com.auto1.pantera.cooldown.api.CooldownRequest;
import com.auto1.pantera.cooldown.api.CooldownResult;
import com.auto1.pantera.cooldown.api.CooldownService;
import com.auto1.pantera.cooldown.response.CooldownResponseRegistry;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.RsStatus;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.cache.NegativeCache;
import com.auto1.pantera.http.headers.ContentType;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqMethod;
import com.auto1.pantera.npm.cooldown.NpmCooldownResponseFactory;
import com.auto1.pantera.npm.proxy.NpmProxy;
import com.auto1.pantera.scheduling.ProxyArtifactEvent;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.json.Json;
import javax.json.JsonObjectBuilder;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A tarball that is not cached is judged by the release date its packument
 * gives the version ({@code time[<version>]}), before anything is fetched.
 * The tarball of a version inside the cooldown window used to be fetched and
 * stored when it was asked for before any packument request dated it
 * ({@code npm ci} with a lockfile), and every later request was a cache hit.
 *
 * @since 2.2.21
 */
@Timeout(60)
final class DownloadAssetSliceReleaseDateTest {

    /**
     * Repository name.
     */
    private static final String RNAME = "npm_proxy";

    /**
     * Repository type.
     */
    private static final String RTYPE = "npm-proxy";

    /**
     * Scoped package.
     */
    private static final String NAME = "@hello/simple-npm-project";

    /**
     * Tarball path of version 1.0.1.
     */
    private static final String TGZ =
        "@hello/simple-npm-project/-/@hello/simple-npm-project-1.0.1.tgz";

    /**
     * Queue of the proxy events.
     */
    private Queue<ProxyArtifactEvent> events;

    /**
     * Storage of the proxy.
     */
    private Storage storage;

    /**
     * Fake upstream registry.
     */
    private Upstream upstream;

    /**
     * Cooldown with a seven-day window.
     */
    private Window cooldown;

    @BeforeAll
    static void register() {
        CooldownResponseRegistry.instance().register(
            DownloadAssetSliceReleaseDateTest.RTYPE, new NpmCooldownResponseFactory()
        );
    }

    @BeforeEach
    void setUp() {
        this.events = new ConcurrentLinkedQueue<>();
        this.storage = new InMemoryStorage();
        this.upstream = new Upstream();
        this.cooldown = new Window();
    }

    @Test
    void blocksUncachedTarballThePackumentDatesInsideTheWindow() {
        this.upstream.serve(
            DownloadAssetSliceReleaseDateTest.packument(
                Map.of("1.0.1", Optional.of(Instant.now().minus(Duration.ofDays(1))))
            )
        );
        final Response rsp = this.get(this.slice(new NpmProxy(this.storage, this.upstream)));
        MatcherAssert.assertThat("403", rsp.status().code(), new IsEqual<>(403));
        MatcherAssert.assertThat(
            "blocked marker",
            rsp.headers().values("X-Pantera-Cooldown"), new IsEqual<>(List.of("blocked"))
        );
        MatcherAssert.assertThat(
            "judged by the packument's date",
            this.cooldown.calls(), new IsEqual<>(List.of("dated 1.0.1"))
        );
        MatcherAssert.assertThat(
            "tarball not requested upstream", this.upstream.tarballs(), new IsEqual<>(0)
        );
        MatcherAssert.assertThat(
            "tarball not stored", this.stored(DownloadAssetSliceReleaseDateTest.TGZ),
            new IsEqual<>(false)
        );
        MatcherAssert.assertThat("nothing queued", this.events.isEmpty(), new IsEqual<>(true));
    }

    @Test
    void blocksAnUnscopedPackageThePackumentDatesInsideTheWindow() {
        this.upstream.serve(
            DownloadAssetSliceReleaseDateTest.packument(
                "left-pad",
                Map.of("1.3.0", Optional.of(Instant.now().minus(Duration.ofHours(2))))
            )
        );
        final String tgz = "left-pad/-/left-pad-1.3.0.tgz";
        final Response rsp = this.get(
            this.slice(new NpmProxy(this.storage, this.upstream)), tgz
        );
        MatcherAssert.assertThat("403", rsp.status().code(), new IsEqual<>(403));
        MatcherAssert.assertThat(
            "packument asked once", this.upstream.packuments(), new IsEqual<>(1)
        );
        MatcherAssert.assertThat(
            "tarball not requested upstream", this.upstream.tarballs(), new IsEqual<>(0)
        );
        MatcherAssert.assertThat("tarball not stored", this.stored(tgz), new IsEqual<>(false));
    }

    @Test
    void storesThePackumentItFetchedToDateTheVersion() {
        this.upstream.serve(
            DownloadAssetSliceReleaseDateTest.packument(
                Map.of("1.0.1", Optional.of(Instant.now().minus(Duration.ofDays(1))))
            )
        );
        this.get(this.slice(new NpmProxy(this.storage, this.upstream)));
        MatcherAssert.assertThat(
            this.stored(DownloadAssetSliceReleaseDateTest.NAME + "/meta.json"),
            new IsEqual<>(true)
        );
    }

    @Test
    void judgesByTheStoredPackumentWithoutAskingUpstream() {
        final NpmProxy npm = new NpmProxy(this.storage, this.upstream);
        this.seed(
            npm,
            DownloadAssetSliceReleaseDateTest.packument(
                Map.of("1.0.1", Optional.of(Instant.now().minus(Duration.ofDays(3))))
            )
        );
        final Response rsp = this.get(this.slice(npm));
        MatcherAssert.assertThat("403", rsp.status().code(), new IsEqual<>(403));
        MatcherAssert.assertThat(
            "upstream not asked at all", this.upstream.requests(), new IsEqual<>(0)
        );
        MatcherAssert.assertThat(
            "tarball not stored", this.stored(DownloadAssetSliceReleaseDateTest.TGZ),
            new IsEqual<>(false)
        );
    }

    @Test
    void refreshesAStoredPackumentThatDoesNotListTheVersion() {
        final NpmProxy npm = new NpmProxy(this.storage, this.upstream);
        this.seed(
            npm,
            DownloadAssetSliceReleaseDateTest.packument(
                Map.of("1.0.0", Optional.of(Instant.now().minus(Duration.ofDays(400))))
            )
        );
        final Map<String, Optional<Instant>> later = new LinkedHashMap<>();
        later.put("1.0.0", Optional.of(Instant.now().minus(Duration.ofDays(400))));
        later.put("1.0.1", Optional.of(Instant.now().minus(Duration.ofDays(1))));
        this.upstream.serve(DownloadAssetSliceReleaseDateTest.packument(later));
        final Response rsp = this.get(this.slice(npm));
        MatcherAssert.assertThat("403", rsp.status().code(), new IsEqual<>(403));
        MatcherAssert.assertThat(
            "packument refreshed once", this.upstream.packuments(), new IsEqual<>(1)
        );
        MatcherAssert.assertThat(
            "tarball not requested upstream", this.upstream.tarballs(), new IsEqual<>(0)
        );
        MatcherAssert.assertThat(
            "refreshed packument stored",
            new String(
                this.storage.value(
                    new Key.From(DownloadAssetSliceReleaseDateTest.NAME, "meta.json")
                ).join().asBytesFuture().join(),
                StandardCharsets.UTF_8
            ).contains("\"1.0.1\""),
            new IsEqual<>(true)
        );
    }

    @Test
    void refusesWhenThePackumentCannotBeObtained() {
        this.upstream.fail();
        final Response rsp = this.get(this.slice(new NpmProxy(this.storage, this.upstream)));
        MatcherAssert.assertThat("403", rsp.status().code(), new IsEqual<>(403));
        MatcherAssert.assertThat(
            "unavailable marker",
            rsp.headers().values("X-Pantera-Cooldown"), new IsEqual<>(List.of("unavailable"))
        );
        MatcherAssert.assertThat(
            "Retry-After", rsp.headers().values("Retry-After").isEmpty(), new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "tarball not requested upstream", this.upstream.tarballs(), new IsEqual<>(0)
        );
        MatcherAssert.assertThat(
            "tarball not stored", this.stored(DownloadAssetSliceReleaseDateTest.TGZ),
            new IsEqual<>(false)
        );
        MatcherAssert.assertThat("nothing queued", this.events.isEmpty(), new IsEqual<>(true));
    }

    @Test
    void servesAndStoresAVersionOlderThanTheWindow() throws Exception {
        this.upstream.serve(
            DownloadAssetSliceReleaseDateTest.packument(
                Map.of("1.0.1", Optional.of(Instant.now().minus(Duration.ofDays(30))))
            )
        );
        final Response rsp = this.get(this.slice(new NpmProxy(this.storage, this.upstream)));
        MatcherAssert.assertThat("200", rsp.status().code(), new IsEqual<>(200));
        rsp.body().asBytesFuture().join();
        MatcherAssert.assertThat(
            "judged by the packument's date",
            this.cooldown.calls(), new IsEqual<>(List.of("dated 1.0.1"))
        );
        MatcherAssert.assertThat(
            "tarball requested once", this.upstream.tarballs(), new IsEqual<>(1)
        );
        MatcherAssert.assertThat(
            "tarball stored", this.eventuallyStored(DownloadAssetSliceReleaseDateTest.TGZ),
            new IsEqual<>(true)
        );
        MatcherAssert.assertThat("one event queued", this.events.size(), new IsEqual<>(1));
    }

    @Test
    void allowsAVersionListedWithoutADate() {
        this.upstream.serve(
            DownloadAssetSliceReleaseDateTest.packument(Map.of("1.0.1", Optional.empty()))
        );
        final Response rsp = this.get(this.slice(new NpmProxy(this.storage, this.upstream)));
        rsp.body().asBytesFuture().join();
        MatcherAssert.assertThat("200", rsp.status().code(), new IsEqual<>(200));
        MatcherAssert.assertThat(
            "judged as before, without a date",
            this.cooldown.calls(), new IsEqual<>(List.of("undated 1.0.1"))
        );
    }

    @Test
    void answersNotFoundForAVersionThePackumentDoesNotList() {
        this.upstream.serve(
            DownloadAssetSliceReleaseDateTest.packument(
                Map.of("1.0.0", Optional.of(Instant.now().minus(Duration.ofDays(400))))
            )
        );
        final Response rsp = this.get(this.slice(new NpmProxy(this.storage, this.upstream)));
        MatcherAssert.assertThat("404", rsp.status().code(), new IsEqual<>(404));
        MatcherAssert.assertThat(
            "tarball not requested upstream", this.upstream.tarballs(), new IsEqual<>(0)
        );
        MatcherAssert.assertThat(
            "not judged", this.cooldown.calls(), new IsEqual<>(List.of())
        );
    }

    @Test
    void doesNotRememberAVersionThePackumentDoesNotListYet() {
        final NpmProxy npm = new NpmProxy(this.storage, this.upstream);
        this.upstream.serve(
            DownloadAssetSliceReleaseDateTest.packument(
                Map.of("1.0.0", Optional.of(Instant.now().minus(Duration.ofDays(400))))
            )
        );
        final Slice cached = new CachedNpmProxySlice(
            this.slice(npm), Optional.empty(),
            "npm_proxy_not_listed_" + UUID.randomUUID(), "https://registry.npmjs.org",
            DownloadAssetSliceReleaseDateTest.RTYPE
        );
        final String tgz = "@hello/simple-npm-project/-/simple-npm-project-1.0.1.tgz";
        final Response first = this.get(cached, tgz);
        MatcherAssert.assertThat("first: 404", first.status().code(), new IsEqual<>(404));
        MatcherAssert.assertThat(
            "first: a group must not remember the 404 either",
            first.headers().values(NegativeCache.SKIP_HEADER), new IsEqual<>(List.of("true"))
        );
        final Map<String, Optional<Instant>> later = new LinkedHashMap<>();
        later.put("1.0.0", Optional.of(Instant.now().minus(Duration.ofDays(400))));
        later.put("1.0.1", Optional.of(Instant.now().minus(Duration.ofDays(30))));
        this.upstream.serve(DownloadAssetSliceReleaseDateTest.packument(later));
        final Response second = this.get(cached, tgz);
        second.body().asBytesFuture().join();
        MatcherAssert.assertThat(
            "second, once the upstream lists the version: served",
            second.status().code(), new IsEqual<>(200)
        );
    }

    @Test
    void fetchesThePackumentAgainWhenTheStoredOneCannotBeRead() {
        final NpmProxy npm = new NpmProxy(this.storage, this.upstream);
        final String doc = DownloadAssetSliceReleaseDateTest.packument(
            Map.of("1.0.1", Optional.of(Instant.now().minus(Duration.ofDays(1))))
        );
        this.seed(npm, doc);
        this.upstream.serve(doc);
        for (final String file : List.of("meta.json", "meta.abbreviated.json")) {
            this.storage.save(
                new Key.From(DownloadAssetSliceReleaseDateTest.NAME, file),
                new Content.From("{\"name\": \"@hello/sim".getBytes(StandardCharsets.UTF_8))
            ).join();
        }
        final Response rsp = this.get(this.slice(npm));
        MatcherAssert.assertThat("403", rsp.status().code(), new IsEqual<>(403));
        MatcherAssert.assertThat(
            "judged by the date of the packument fetched again",
            rsp.headers().values("X-Pantera-Cooldown"), new IsEqual<>(List.of("blocked"))
        );
        MatcherAssert.assertThat(
            "packument fetched once", this.upstream.packuments(), new IsEqual<>(1)
        );
        MatcherAssert.assertThat(
            "tarball not requested upstream", this.upstream.tarballs(), new IsEqual<>(0)
        );
    }

    @Test
    void answersNotFoundWhenTheUpstreamNoLongerHasAStoredPackage() {
        final NpmProxy npm = new NpmProxy(this.storage, this.upstream);
        this.seed(
            npm,
            DownloadAssetSliceReleaseDateTest.packument(
                Map.of("1.0.0", Optional.of(Instant.now().minus(Duration.ofDays(400))))
            )
        );
        this.upstream.serve(null);
        final Response rsp = this.get(this.slice(npm));
        MatcherAssert.assertThat("404", rsp.status().code(), new IsEqual<>(404));
        MatcherAssert.assertThat(
            "packument asked once", this.upstream.packuments(), new IsEqual<>(1)
        );
        MatcherAssert.assertThat(
            "tarball not requested upstream", this.upstream.tarballs(), new IsEqual<>(0)
        );
    }

    @Test
    void servesACachedTarballWithoutReadingAnyPackument() {
        this.storage.save(
            new Key.From(DownloadAssetSliceReleaseDateTest.TGZ),
            new Content.From(DownloadAssetSliceReleaseDateTest.tarball())
        ).join();
        this.storage.save(
            new Key.From(DownloadAssetSliceReleaseDateTest.TGZ + ".meta"),
            new Content.From(
                Json.createObjectBuilder()
                    .add("last-modified", "Thu, 17 Dec 2026 21:07:15 GMT")
                    .add("content-type", "application/octet-stream")
                    .build().toString().getBytes(StandardCharsets.UTF_8)
            )
        ).join();
        this.upstream.fail();
        final Response rsp = this.get(this.slice(new NpmProxy(this.storage, this.upstream)));
        MatcherAssert.assertThat("200", rsp.status().code(), new IsEqual<>(200));
        MatcherAssert.assertThat(
            "upstream not asked", this.upstream.requests(), new IsEqual<>(0)
        );
        MatcherAssert.assertThat(
            "cooldown not asked", this.cooldown.calls(), new IsEqual<>(List.of())
        );
    }

    /**
     * Slice under test.
     *
     * @param npm Proxy
     * @return Slice
     */
    private DownloadAssetSlice slice(final NpmProxy npm) {
        return new DownloadAssetSlice(
            npm, new AssetPath(""), Optional.of(this.events),
            DownloadAssetSliceReleaseDateTest.RNAME, DownloadAssetSliceReleaseDateTest.RTYPE,
            this.cooldown, new NoDates()
        );
    }

    /**
     * Ask for version 1.0.1 of the scoped package.
     *
     * @param slice Slice
     * @return Response
     */
    private Response get(final Slice slice) {
        return this.get(slice, DownloadAssetSliceReleaseDateTest.TGZ);
    }

    /**
     * Ask for a tarball.
     *
     * @param slice Slice
     * @param tgz Tarball path
     * @return Response
     */
    private Response get(final Slice slice, final String tgz) {
        return slice.response(
            new RequestLine(RqMethod.GET, "/" + tgz), Headers.EMPTY, Content.EMPTY
        ).join();
    }

    /**
     * Store a packument as a client request through the proxy stores it,
     * then forget the upstream requests that made.
     *
     * @param npm Proxy
     * @param doc Packument
     */
    private void seed(final NpmProxy npm, final String doc) {
        this.upstream.serve(doc);
        npm.revalidate(DownloadAssetSliceReleaseDateTest.NAME).join();
        this.upstream.reset();
    }

    /**
     * Whether a key is stored.
     *
     * @param key Key
     * @return True when it is
     */
    private boolean stored(final String key) {
        return this.storage.exists(new Key.From(key)).join();
    }

    /**
     * Whether a key gets stored: a tarball is stored once its stream
     * completed, after the response.
     *
     * @param key Key
     * @return True when it is stored within the test timeout
     * @throws InterruptedException When interrupted
     */
    private boolean eventuallyStored(final String key) throws InterruptedException {
        boolean res = this.stored(key);
        while (!res) {
            Thread.sleep(20L);
            res = this.stored(key);
        }
        return res;
    }

    /**
     * Tarball bytes of version 1.0.1.
     *
     * @return Bytes
     */
    private static byte[] tarball() {
        return new TestResource(
            String.format("storage/%s", DownloadAssetSliceReleaseDateTest.TGZ)
        ).asBytes();
    }

    /**
     * Packument of the scoped package.
     *
     * @param versions Versions and their release dates
     * @return JSON
     */
    private static String packument(final Map<String, Optional<Instant>> versions) {
        return DownloadAssetSliceReleaseDateTest.packument(
            DownloadAssetSliceReleaseDateTest.NAME, versions
        );
    }

    /**
     * Registry-shaped packument.
     *
     * @param name Package name
     * @param versions Versions and their release dates; empty for none
     * @return JSON
     */
    private static String packument(
        final String name, final Map<String, Optional<Instant>> versions
    ) {
        final String bare = name.substring(name.lastIndexOf('/') + 1);
        final JsonObjectBuilder vers = Json.createObjectBuilder();
        final JsonObjectBuilder time = Json.createObjectBuilder()
            .add("created", "2020-01-01T00:00:00.000Z")
            .add("modified", Instant.now().toString());
        String latest = "";
        for (final Map.Entry<String, Optional<Instant>> entry : versions.entrySet()) {
            latest = entry.getKey();
            vers.add(
                entry.getKey(),
                Json.createObjectBuilder()
                    .add("name", name)
                    .add("version", entry.getKey())
                    .add(
                        "dist",
                        Json.createObjectBuilder().add(
                            "tarball",
                            String.format(
                                "https://registry.npmjs.org/%s/-/%s-%s.tgz",
                                name, bare, entry.getKey()
                            )
                        )
                    )
            );
            entry.getValue().ifPresent(date -> time.add(entry.getKey(), date.toString()));
        }
        return Json.createObjectBuilder()
            .add("name", name)
            .add("dist-tags", Json.createObjectBuilder().add("latest", latest))
            .add("versions", vers)
            .add("time", time)
            .build()
            .toString();
    }

    /**
     * Upstream registry: answers a packument for any path that is not a
     * tarball, with an ETag, and {@code 304} to a matching
     * {@code If-None-Match}.
     *
     * @since 2.2.21
     */
    private static final class Upstream implements Slice {

        /**
         * Packument served, null for 404.
         */
        private final AtomicReference<String> doc = new AtomicReference<>();

        /**
         * Whether every request fails with 503.
         */
        private final AtomicReference<Boolean> failing = new AtomicReference<>(false);

        /**
         * Packument requests.
         */
        private final AtomicInteger packs = new AtomicInteger();

        /**
         * Tarball requests.
         */
        private final AtomicInteger tgzs = new AtomicInteger();

        @Override
        public CompletableFuture<Response> response(
            final RequestLine line, final Headers headers, final Content body
        ) {
            final Response rsp;
            final String doc = this.doc.get();
            if (line.uri().getPath().endsWith(".tgz")) {
                this.tgzs.incrementAndGet();
                if (this.failing.get()) {
                    rsp = ResponseBuilder.from(RsStatus.byCode(503)).build();
                } else {
                    rsp = ResponseBuilder.ok()
                        .header(ContentType.mime("application/octet-stream"))
                        .header("Last-Modified", "Thu, 17 Dec 2026 21:07:15 GMT")
                        .body(DownloadAssetSliceReleaseDateTest.tarball())
                        .build();
                }
            } else {
                this.packs.incrementAndGet();
                if (this.failing.get()) {
                    rsp = ResponseBuilder.from(RsStatus.byCode(503)).build();
                } else if (doc == null) {
                    rsp = ResponseBuilder.notFound().build();
                } else {
                    final String etag = String.format("\"%d\"", doc.hashCode());
                    if (headers.values("If-None-Match").contains(etag)) {
                        rsp = ResponseBuilder.from(RsStatus.NOT_MODIFIED).build();
                    } else {
                        rsp = ResponseBuilder.ok()
                            .header("ETag", etag)
                            .jsonBody(doc)
                            .build();
                    }
                }
            }
            return CompletableFuture.completedFuture(rsp);
        }

        /**
         * Serve a packument.
         *
         * @param packument JSON
         */
        void serve(final String packument) {
            this.doc.set(packument);
        }

        /**
         * Fail every request.
         */
        void fail() {
            this.failing.set(true);
        }

        /**
         * Forget the requests counted.
         */
        void reset() {
            this.packs.set(0);
            this.tgzs.set(0);
        }

        /**
         * Packument requests.
         *
         * @return Count
         */
        int packuments() {
            return this.packs.get();
        }

        /**
         * Tarball requests.
         *
         * @return Count
         */
        int tarballs() {
            return this.tgzs.get();
        }

        /**
         * All requests.
         *
         * @return Count
         */
        int requests() {
            return this.packs.get() + this.tgzs.get();
        }
    }

    /**
     * Cooldown of seven days that judges a dated version by its date and
     * allows an undated one, recording each evaluation.
     *
     * @since 2.2.21
     */
    private static final class Window implements CooldownService {

        /**
         * Window.
         */
        private static final Duration WINDOW = Duration.ofDays(7);

        /**
         * Evaluations made.
         */
        private final List<String> made = Collections.synchronizedList(new ArrayList<>());

        @Override
        public CompletableFuture<CooldownResult> evaluate(
            final CooldownRequest request, final CooldownInspector inspector
        ) {
            this.made.add("undated " + request.version());
            return CompletableFuture.completedFuture(CooldownResult.allowed());
        }

        @Override
        public CompletableFuture<CooldownResult> evaluateWithKnownDate(
            final CooldownRequest request, final Optional<Instant> known
        ) {
            this.made.add("dated " + request.version());
            final CooldownResult res;
            if (known.isPresent()
                && known.get().plus(Window.WINDOW).isAfter(request.requestedAt())) {
                res = CooldownResult.blocked(
                    new CooldownBlock(
                        request.repoType(), request.repoName(), request.artifact(),
                        request.version(), CooldownReason.FRESH_RELEASE,
                        request.requestedAt(), known.get().plus(Window.WINDOW), List.of()
                    )
                );
            } else {
                res = CooldownResult.allowed();
            }
            return CompletableFuture.completedFuture(res);
        }

        @Override
        public Duration window(final CooldownRequest request) {
            return Window.WINDOW;
        }

        @Override
        public CompletableFuture<Void> unblock(
            final String rtype, final String rname, final String artifact,
            final String version, final String actor
        ) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<Void> unblockAll(
            final String rtype, final String rname, final String actor
        ) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<List<CooldownBlock>> activeBlocks(
            final String rtype, final String rname
        ) {
            return CompletableFuture.completedFuture(List.of());
        }

        /**
         * Evaluations made.
         *
         * @return Copy
         */
        List<String> calls() {
            return List.copyOf(this.made);
        }
    }

    /**
     * Inspector without dates: npm has no publish-date source.
     *
     * @since 2.2.21
     */
    private static final class NoDates implements CooldownInspector {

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
