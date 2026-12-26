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
package com.auto1.pantera.pypi.http;

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.asto.FailedCompletionStage;
import com.auto1.pantera.asto.Key;
import com.auto1.pantera.asto.Meta;
import com.auto1.pantera.asto.Storage;
import com.auto1.pantera.asto.ValueNotFoundException;
import com.auto1.pantera.asto.blocking.BlockingStorage;
import com.auto1.pantera.asto.cache.Cache;
import com.auto1.pantera.asto.cache.FromStorageCache;
import com.auto1.pantera.asto.ext.KeyLastPart;
import com.auto1.pantera.asto.memory.InMemoryStorage;
import com.auto1.pantera.cooldown.api.CooldownService;
import com.auto1.pantera.cooldown.impl.NoopCooldownService;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.RsStatus;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.client.ClientSlices;
import com.auto1.pantera.http.client.auth.Authenticator;
import com.auto1.pantera.http.headers.Authorization;
import com.auto1.pantera.http.headers.ContentType;
import com.auto1.pantera.http.headers.Header;
import com.auto1.pantera.http.hm.RsHasBody;
import com.auto1.pantera.http.hm.RsHasHeaders;
import com.auto1.pantera.http.hm.RsHasStatus;
import com.auto1.pantera.http.hm.SliceHasResponse;
import com.auto1.pantera.http.log.RequestReasons;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqMethod;
import com.auto1.pantera.http.slice.PathPrefixStripSlice;
import com.auto1.pantera.http.slice.SliceSimple;
import com.auto1.pantera.scheduling.ProxyArtifactEvent;
import java.nio.charset.StandardCharsets;
import java.nio.file.NoSuchFileException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.LinkedList;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.hamcrest.MatcherAssert;
import org.hamcrest.Matchers;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Test for {@link ProxySlice}.
 */
class ProxySliceTest {

    private static final String USER = "pypi-user";
    private static final String PASSWORD = "secret";

    private Storage storage;
    private Queue<ProxyArtifactEvent> events;
    private Headers authorization;

    @BeforeEach
    void init() {
        this.storage = new InMemoryStorage();
        this.events = new LinkedList<>();
        this.authorization = Headers.from(new Authorization.Basic(USER, PASSWORD));
    }

    @Test
    void getsContentFromRemoteAndAddsItToCache() {
        final byte[] body = "some html".getBytes(StandardCharsets.UTF_8);
        final TestClientSlices clients = new TestClientSlices(line ->
            ResponseBuilder.internalError().build()
        );
        MatcherAssert.assertThat(
            "Returns body from remote",
            this.newProxySlice(
                new SliceSimple(
                    ResponseBuilder.ok().header(ContentType.mime("smth"))
                        .body(body)
                        .build()
                ),
                clients,
                Optional.of(this.events)
            ),
            new SliceHasResponse(
                Matchers.allOf(
                    new RsHasBody(body),
                    new RsHasHeaders(
                        ContentType.mime("smth"),
                        new Header("Content-Length", String.valueOf(body.length))
                    )
                ),
                new RequestLine(RqMethod.GET, "/index"),
                this.authorization,
                Content.EMPTY
            )
        );
        MatcherAssert.assertThat(
            "Stores index in cache",
            new BlockingStorage(this.storage).value(new Key.From("index")),
            new IsEqual<>(body)
        );
        Assertions.assertTrue(this.events.isEmpty(), "Index requests should not enqueue events");
        Assertions.assertFalse(clients.invoked(), "Mirror client should not be used for index");
    }

    @ParameterizedTest
    @CsvSource({
        "my project versions list in html,text/html,my-project",
        "my project wheel,*,my-project.whl",
        "my project zip,application/zip,my-project.zip",
        "my project tar,application/gzip,my-project.tar.gz"
    })
    void getsFromCacheOnError(final String data, final String header, final String key) {
        final byte[] body = data.getBytes(StandardCharsets.UTF_8);
        this.storage.save(new Key.From(key), new Content.From(body)).join();
        final TestClientSlices clients = new TestClientSlices(line ->
            ResponseBuilder.internalError().build()
        );
        MatcherAssert.assertThat(
            "Returns body from cache",
            this.newProxySlice(
                new SliceSimple(ResponseBuilder.internalError().build()),
                clients,
                Optional.of(this.events)
            ),
            new SliceHasResponse(
                Matchers.allOf(
                    new RsHasStatus(RsStatus.OK),
                    new RsHasBody(body),
                    new RsHasHeaders(
                        ContentType.mime(header)
                    )
                ),
                new RequestLine(RqMethod.GET, String.format("/%s", key)),
                this.authorization,
                Content.EMPTY
            )
        );
        MatcherAssert.assertThat(
            "Data stays intact in cache",
            new BlockingStorage(this.storage).value(new Key.From(key)),
            new IsEqual<>(body)
        );
        // A cache hit is a read, not a publish — the artifact was already
        // published to the DB the first time it was cached. No
        // ProxyArtifactEvent should be enqueued here regardless of path type.
        MatcherAssert.assertThat(
            "Cache fallback does not enqueue a publish event",
            this.events.size(),
            Matchers.is(0)
        );
        this.events.clear();
        Assertions.assertFalse(clients.invoked(), "Mirror client should not be used when cache hit");
    }

    @Test
    void revalidateReplacesACachedIndexAndDropsItsEnvelopes() throws Exception {
        final byte[] fresh = "<html><body><a href=\"x\">my-project-2.0.0.tar.gz</a></body></html>"
            .getBytes(StandardCharsets.UTF_8);
        this.storage.save(
            new Key.From("my-project"),
            new Content.From("<html>stale</html>".getBytes(StandardCharsets.UTF_8))
        ).join();
        final com.auto1.pantera.cooldown.metadata.FilteredMetadataCacheRegistry registry =
            com.auto1.pantera.cooldown.metadata.FilteredMetadataCacheRegistry.instance();
        final Optional<com.auto1.pantera.cooldown.metadata.FilteredMetadataCache> prior =
            registry.sharedCache();
        final com.auto1.pantera.cooldown.metadata.FilteredMetadataCache envelopes =
            new com.auto1.pantera.cooldown.metadata.FilteredMetadataCache(
                100, java.time.Duration.ofMinutes(5), java.time.Duration.ofMinutes(5), null
            );
        envelopes.getEntry(
            "pypi-proxy", "my-pypi-proxy", "default", "my-project",
            () -> CompletableFuture.completedFuture(
                com.auto1.pantera.cooldown.metadata.FilteredMetadataCache.CacheEntry
                    .noBlockedVersions(new byte[]{1}, java.time.Duration.ofMinutes(5))
            )
        ).join();
        registry.setSharedCache(envelopes);
        try {
            final String outcome = this.newProxySlice(
                new SliceSimple(
                    ResponseBuilder.ok().header(ContentType.mime("text/html")).body(fresh).build()
                ),
                new TestClientSlices(line -> ResponseBuilder.internalError().build()),
                Optional.empty()
            ).revalidate("My_Project").get(10, java.util.concurrent.TimeUnit.SECONDS);
            MatcherAssert.assertThat(
                "the cached HTML index was refreshed (the JSON variant was never cached)",
                outcome, new IsEqual<>("refreshed,not_cached")
            );
            MatcherAssert.assertThat(
                "the cached index now carries the upstream's new version",
                new String(
                    this.storage.value(new Key.From("my-project")).join().asBytes(),
                    StandardCharsets.UTF_8
                ),
                Matchers.containsString("my-project-2.0.0.tar.gz")
            );
            MatcherAssert.assertThat(
                "the project's filtered envelope was dropped",
                envelopes.probe("my-pypi-proxy", "my-project").join().l1Present(),
                new IsEqual<>(false)
            );
        } finally {
            if (prior.isPresent()) {
                registry.setSharedCache(prior.get());
            } else {
                registry.setSharedCache(null);
            }
        }
    }

    @Test
    void returnsNotFoundWhenRemoteReturnedBadRequest() {
        MatcherAssert.assertThat(
            "Status 400 returned",
            this.newProxySlice(
                new SliceSimple(ResponseBuilder.badRequest().build()),
                new TestClientSlices(line -> ResponseBuilder.badRequest().build()),
                Optional.of(this.events)
            ),
            new SliceHasResponse(
                new RsHasStatus(RsStatus.NOT_FOUND),
                new RequestLine(RqMethod.GET, "/any"),
                this.authorization,
                Content.EMPTY
            )
        );
        MatcherAssert.assertThat(
            "Cache storage is empty",
            this.storage.list(Key.ROOT).join().isEmpty(),
            new IsEqual<>(true)
        );
        MatcherAssert.assertThat("Queue is empty", this.events.isEmpty());
    }

    @ParameterizedTest
    @CsvSource({
        "My_Project,my-project",
        "My.Project.whl,My.Project.whl",
        "Johns.Project.tar.gz,Johns.Project.tar.gz",
        "AnotherIndex,anotherindex"
    })
    void normalisesNamesWhenNecessary(final String line, final String key) {
        final byte[] body = "python artifact".getBytes(StandardCharsets.UTF_8);
        final TestClientSlices clients = new TestClientSlices(l ->
            ResponseBuilder.internalError().build()
        );
        MatcherAssert.assertThat(
            "Returns body from remote",
            this.newProxySlice(
                new SliceSimple(
                    ResponseBuilder.ok().header(ContentType.mime("smth"))
                        .body(body)
                        .build()
                ),
                clients,
                Optional.empty()
            ),
            new SliceHasResponse(
                Matchers.allOf(
                    new RsHasBody(body),
                    new RsHasHeaders(
                        ContentType.mime("smth"),
                        new Header("Content-Length", String.valueOf(body.length))
                    )
                ),
                new RequestLine(RqMethod.GET, String.format("/%s", line)),
                this.authorization,
                Content.EMPTY
            )
        );
        MatcherAssert.assertThat(
            "Stores content in cache",
            new BlockingStorage(this.storage).value(new Key.From(key)),
            new IsEqual<>(body)
        );
        Assertions.assertFalse(clients.invoked());
    }

    @Test
    void returnsBadGatewayOnCacheError() {
        final TestClientSlices clients = new TestClientSlices(line ->
            ResponseBuilder.internalError().build()
        );
        MatcherAssert.assertThat(
            "A failing cache is a failure, not a missing file: a 404 would be negative-cached",
            this.newProxySlice(
                new SliceSimple(ResponseBuilder.badRequest().build()),
                cacheFailing(),
                clients,
                Optional.empty()
            ),
            new SliceHasResponse(
                new RsHasStatus(RsStatus.BAD_GATEWAY),
                new RequestLine(RqMethod.GET, "/anything"),
                this.authorization,
                Content.EMPTY
            )
        );
        MatcherAssert.assertThat(
            "Cache storage is empty",
            this.storage.list(Key.ROOT).join().isEmpty(),
            new IsEqual<>(true)
        );
    }

    @ParameterizedTest
    @CsvSource({
        "example_project-1.2.3-py3-none-any.whl,false",
        "example_project-1.2.3.tar.gz,false",
        "example_project-1.2.3.egg,true"
    })
    void leavesTheCopyOfADistributionToTheCallerThatStoresIt(
        final String filename, final boolean stored
    ) throws Exception {
        final byte[] data = "file body".getBytes(StandardCharsets.UTF_8);
        final Headers headers = Headers.from(new Authorization.Basic(USER, PASSWORD))
            .add(ProxySlice.STORED_BY_CALLER, "true");
        final Response response = this.newProxySlice(
            new SliceSimple(ResponseBuilder.ok().body(data).build()),
            new TestClientSlices(line -> ResponseBuilder.internalError().build()),
            Optional.of(this.events)
        ).response(
            new RequestLine(RqMethod.GET, String.format("/%s", filename)), headers, Content.EMPTY
        ).join();
        MatcherAssert.assertThat(
            "the file is served", response.body().asBytes(), new IsEqual<>(data)
        );
        // A copy is saved once the body ends; give it the time it takes.
        Thread.sleep(300L);
        MatcherAssert.assertThat(
            "the caller's writer stores and checks a wheel or sdist; this slice keeps no"
                + " second copy (other files are not the caller's)",
            this.storage.exists(new Key.From(filename)).join(),
            new IsEqual<>(stored)
        );
        MatcherAssert.assertThat("the download is still announced", this.events.size(), Matchers.is(1));
    }

    @Test
    void enqueuesEventWithReleaseInfoForArtifacts() {
        final byte[] data = "wheel body".getBytes(StandardCharsets.UTF_8);
        final Instant released = Instant.parse("2024-03-01T10:15:30Z");
        final String filename = "example_project-1.2.3-py3-none-any.whl";
        final Headers headers = Headers.from(
            new Authorization.Basic(USER, PASSWORD)
        );
        final TestClientSlices clients = new TestClientSlices(line ->
            ResponseBuilder.internalError().build()
        );
        MatcherAssert.assertThat(
            "Returns body from remote",
            this.newProxySlice(
                new SliceSimple(
                    ResponseBuilder.ok()
                        .header(ContentType.mime("application/octet-stream"))
                        .header(
                            new Header(
                                "Last-Modified",
                                DateTimeFormatter.RFC_1123_DATE_TIME.format(released.atZone(ZoneOffset.UTC))
                            )
                        )
                        .body(data)
                        .build()
                ),
                clients,
                Optional.of(this.events)
            ),
            new SliceHasResponse(
                Matchers.allOf(
                    new RsHasStatus(RsStatus.OK),
                    new RsHasBody(data)
                ),
                // Use a generic artifact path that does not rely on /packages/ routing,
                // since /packages/ is now reserved for CDN mirrors (files.pythonhosted.org).
                new RequestLine(RqMethod.GET, String.format("/%s", filename)),
                headers,
                Content.EMPTY
            )
        );
        MatcherAssert.assertThat("Event was enqueued", this.events.size(), Matchers.is(1));
        final ProxyArtifactEvent event = this.events.peek();
        MatcherAssert.assertThat("Owner recorded", event.ownerLogin(), Matchers.equalTo(USER));
        MatcherAssert.assertThat("Repository name recorded", event.repoName(), Matchers.equalTo("my-pypi-proxy"));
        MatcherAssert.assertThat(
            "Release timestamp stored",
            event.releaseMillis(),
            Matchers.equalTo(Optional.of(released.toEpochMilli()))
        );
        MatcherAssert.assertThat(
            "Artifact key contains filename",
            new KeyLastPart(event.artifactKey()).get(),
            Matchers.equalTo(filename)
        );
    }

    @Test
    void rewritesUpstreamPackageLinksToProxyPath() {
        final String upstream =
            "https://files.pythonhosted.org/packages/aa/bb/pkg-1.0.0-py3-none-any.whl#sha256=abc";
        final String html = String.format(
            "<html><body><a href=\"%s\">pkg</a></body></html>", upstream
        );
        final TestClientSlices clients = new TestClientSlices(line ->
            ResponseBuilder.ok().body(Content.EMPTY).build()
        );
        final ProxySlice slice = this.newProxySlice(
            new SliceSimple(
                ResponseBuilder.ok().htmlBody(html, StandardCharsets.UTF_8).build()
            ),
            clients,
            Optional.of(this.events)
        );
        final Response response = slice.response(
            new RequestLine(RqMethod.GET, "/my-pypi-proxy/requests/"),
            this.authorization,
            Content.EMPTY
        ).toCompletableFuture().join();
        final String body = new String(response.body().asBytes(), StandardCharsets.UTF_8);
        MatcherAssert.assertThat(
            body,
            Matchers.containsString(
                "href=\"/my-pypi-proxy/packages/aa/bb/pkg-1.0.0-py3-none-any.whl#sha256=abc\""
            )
        );
        Assertions.assertFalse(clients.invoked(), "Mirror fetch should not happen for index");
    }

    @Test
    void fetchesPackageViaMirrorMapping() throws Exception {
        final byte[] pkg = "package".getBytes(StandardCharsets.UTF_8);
        final String upstream =
            "https://files.pythonhosted.org/packages/aa/bb/pkg-1.0.0-py3-none-any.whl#sha256=abc";
        final String html = String.format(
            "<html><body><a href=\"%s\">pkg</a></body></html>", upstream
        );
        final TestClientSlices clients = new TestClientSlices(line ->
            ResponseBuilder.ok().body(new Content.From(pkg)).build()
        );
        final ProxySlice slice = this.newProxySlice(
            new SliceSimple(ResponseBuilder.ok().htmlBody(html, StandardCharsets.UTF_8).build()),
            clients,
            Optional.of(this.events)
        );
        slice.response(
            new RequestLine(RqMethod.GET, "/my-pypi-proxy/requests/"),
            this.authorization,
            Content.EMPTY
        ).toCompletableFuture().join();
        final Response pkgResp = slice.response(
            new RequestLine(RqMethod.GET, "/my-pypi-proxy/packages/aa/bb/pkg-1.0.0-py3-none-any.whl"),
            this.authorization,
            Content.EMPTY
        ).toCompletableFuture().join();
        Assertions.assertTrue(clients.invoked(), "Mirror client must be used");
        MatcherAssert.assertThat(clients.host(), Matchers.equalTo("files.pythonhosted.org"));
        MatcherAssert.assertThat(
            clients.lastLine().uri().getPath(),
            Matchers.equalTo("/packages/aa/bb/pkg-1.0.0-py3-none-any.whl")
        );
        // Consume body to trigger StreamThroughCache background save
        pkgResp.body().asBytesFuture().join();
        // Wait for async storage save to complete
        Thread.sleep(200);
        final byte[] cached = new BlockingStorage(this.storage)
            .value(new Key.From("my-pypi-proxy/packages/aa/bb/pkg-1.0.0-py3-none-any.whl"));
        MatcherAssert.assertThat(cached, Matchers.equalTo(pkg));
    }

    @Test
    void returnsNotFoundWhenIndexHasNoLinks() {
        final String html = "<!DOCTYPE html><html><body><h1>Links for hello</h1></body></html>";
        final TestClientSlices clients = new TestClientSlices(line -> ResponseBuilder.ok().build());
        final ProxySlice slice = this.newProxySlice(
            new SliceSimple(ResponseBuilder.ok().htmlBody(html, StandardCharsets.UTF_8).build()),
            clients,
            Optional.of(this.events)
        );
        final Response response = slice.response(
            new RequestLine(RqMethod.GET, "/my-pypi-proxy/hello/"),
            this.authorization,
            Content.EMPTY
        ).toCompletableFuture().join();
        MatcherAssert.assertThat(response.status(), Matchers.is(RsStatus.NOT_FOUND));
        Assertions.assertFalse(clients.invoked(), "Remote fetch must not be triggered");
    }

    @Test
    void returnsNotFoundForTrimmedPathIndexWithoutLinks() {
        final String html = "<!DOCTYPE html><html><body><h1>Links for hello</h1></body></html>";
        final TestClientSlices clients = new TestClientSlices(line -> ResponseBuilder.ok().build());
        final ProxySlice slice = this.newProxySlice(
            new SliceSimple(ResponseBuilder.ok().htmlBody(html, StandardCharsets.UTF_8).build()),
            clients,
            Optional.of(this.events)
        );
        final Response response = slice.response(
            new RequestLine(RqMethod.GET, "/hello/"),
            this.authorization,
            Content.EMPTY
        ).toCompletableFuture().join();
        MatcherAssert.assertThat(response.status(), Matchers.is(RsStatus.NOT_FOUND));
        Assertions.assertFalse(clients.invoked(), "Remote fetch must not be triggered");
    }

    @Test
    void fetchesMetadataViaMirrorMapping() {
        final String upstream =
            "https://files.pythonhosted.org/packages/aa/bb/pkg-1.0.0-py3-none-any.whl#sha256=abc";
        final String html = String.format(
            "<html><body><a href=\"%s\">pkg</a></body></html>", upstream
        );
        final TestClientSlices clients = new TestClientSlices(line ->
            ResponseBuilder.ok().body(Content.EMPTY).build()
        );
        final ProxySlice slice = this.newProxySlice(
            new SliceSimple(ResponseBuilder.ok().htmlBody(html, StandardCharsets.UTF_8).build()),
            clients,
            Optional.of(this.events)
        );
        slice.response(
            new RequestLine(RqMethod.GET, "/my-pypi-proxy/requests/"),
            this.authorization,
            Content.EMPTY
        ).toCompletableFuture().join();
        slice.response(
            new RequestLine(RqMethod.GET, "/my-pypi-proxy/packages/aa/bb/pkg-1.0.0-py3-none-any.whl.metadata"),
            this.authorization,
            Content.EMPTY
        ).toCompletableFuture().join();
        Assertions.assertTrue(clients.invoked(), "Mirror client must be used for metadata");
        MatcherAssert.assertThat(
            clients.lastLine().uri().getPath(),
            Matchers.equalTo("/packages/aa/bb/pkg-1.0.0-py3-none-any.whl.metadata")
        );
    }

    @Test
    void fetchesPackageViaMirrorMappingWithoutRepoPrefix() {
        final byte[] pkg = "trimmed".getBytes(StandardCharsets.UTF_8);
        final String upstream =
            "https://files.pythonhosted.org/packages/aa/bb/pkg-2.0.0-py3-none-any.whl#sha256=def";
        final String html = String.format(
            "<html><body><a href=\"%s\">pkg</a></body></html>", upstream
        );
        final TestClientSlices clients = new TestClientSlices(line ->
            ResponseBuilder.ok().body(new Content.From(pkg)).build()
        );
        final ProxySlice slice = this.newProxySlice(
            new SliceSimple(ResponseBuilder.ok().htmlBody(html, StandardCharsets.UTF_8).build()),
            clients,
            Optional.of(this.events)
        );
        slice.response(
            new RequestLine(RqMethod.GET, "/my-pypi-proxy/project/"),
            this.authorization,
            Content.EMPTY
        ).toCompletableFuture().join();
        clients.reset();
        slice.response(
            new RequestLine(RqMethod.GET, "/packages/aa/bb/pkg-2.0.0-py3-none-any.whl"),
            this.authorization,
            Content.EMPTY
        ).toCompletableFuture().join();
        Assertions.assertTrue(clients.invoked(), "Mirror client must be used for trimmed path");
        MatcherAssert.assertThat(clients.host(), Matchers.equalTo("files.pythonhosted.org"));
        MatcherAssert.assertThat(
            clients.lastLine().uri().getPath(),
            Matchers.equalTo("/packages/aa/bb/pkg-2.0.0-py3-none-any.whl")
        );
    }

    @Test
    void fetchesMetadataViaMirrorMappingWithoutRepoPrefix() {
        final String upstream =
            "https://files.pythonhosted.org/packages/aa/bb/pkg-2.1.0-py3-none-any.whl#sha256=abc";
        final String html = String.format(
            "<html><body><a href=\"%s\">pkg</a></body></html>", upstream
        );
        final TestClientSlices clients = new TestClientSlices(line ->
            ResponseBuilder.ok().body(Content.EMPTY).build()
        );
        final ProxySlice slice = this.newProxySlice(
            new SliceSimple(ResponseBuilder.ok().htmlBody(html, StandardCharsets.UTF_8).build()),
            clients,
            Optional.of(this.events)
        );
        slice.response(
            new RequestLine(RqMethod.GET, "/my-pypi-proxy/project/"),
            this.authorization,
            Content.EMPTY
        ).toCompletableFuture().join();
        clients.reset();
        slice.response(
            new RequestLine(RqMethod.GET, "/packages/aa/bb/pkg-2.1.0-py3-none-any.whl.metadata"),
            this.authorization,
            Content.EMPTY
        ).toCompletableFuture().join();
        Assertions.assertTrue(clients.invoked(), "Mirror client must be used for trimmed metadata");
        MatcherAssert.assertThat(
            clients.lastLine().uri().getPath(),
            Matchers.equalTo("/packages/aa/bb/pkg-2.1.0-py3-none-any.whl.metadata")
        );
    }

    // ===== M1 fix: PEP 658 .metadata sidecars must honour cooldown =====

    @Test
    void metadataSidecarBlockedByCooldownReturns404BeforeFetching() {
        final TestClientSlices clients = new TestClientSlices(line ->
            ResponseBuilder.ok()
                .body("must-not-be-served".getBytes(StandardCharsets.UTF_8))
                .build()
        );
        final ProxySlice slice = this.newProxySliceWithCooldown(
            clients, new VersionBlockingCooldownService("sample-pkg", "9.9.9")
        );
        final Response response = slice.response(
            new RequestLine(
                RqMethod.GET, "/packages/aa/bb/sample_pkg-9.9.9-py3-none-any.whl.metadata"
            ),
            this.authorization,
            Content.EMPTY
        ).toCompletableFuture().join();
        MatcherAssert.assertThat(
            "a cooldown-blocked version's PEP 658 .metadata must 404",
            response.status(), Matchers.is(RsStatus.NOT_FOUND)
        );
        Assertions.assertFalse(
            clients.invoked(),
            "the cooldown gate must reject BEFORE any upstream fetch/serve is attempted"
        );
    }

    @Test
    void metadataSidecarAllowedByCooldownServesNormally() {
        final byte[] metadataBody =
            "Metadata-Version: 2.1\nName: sample-pkg\n".getBytes(StandardCharsets.UTF_8);
        final TestClientSlices clients = new TestClientSlices(line ->
            ResponseBuilder.ok().body(metadataBody).build()
        );
        // Same slice, same blocked version as above — proves the gate is
        // version-specific, not a blanket .metadata block.
        final ProxySlice slice = this.newProxySliceWithCooldown(
            clients, new VersionBlockingCooldownService("sample-pkg", "9.9.9")
        );
        final Response response = slice.response(
            new RequestLine(
                RqMethod.GET, "/packages/aa/bb/sample_pkg-1.0.0-py3-none-any.whl.metadata"
            ),
            this.authorization,
            Content.EMPTY
        ).toCompletableFuture().join();
        MatcherAssert.assertThat(
            "an unblocked version's .metadata must still serve normally",
            response.status(), Matchers.is(RsStatus.OK)
        );
        MatcherAssert.assertThat(
            new String(
                response.body().asBytesFuture().toCompletableFuture().join(),
                StandardCharsets.UTF_8
            ),
            Matchers.equalTo(new String(metadataBody, StandardCharsets.UTF_8))
        );
        Assertions.assertTrue(
            clients.invoked(), "an allowed .metadata request must still reach upstream"
        );
    }

    @ParameterizedTest
    @CsvSource({"unchecked", "failed"})
    void metadataSidecarIsHiddenWhileCooldownCannotCheck(final String outcome) {
        final TestClientSlices clients = new TestClientSlices(line ->
            ResponseBuilder.ok()
                .body("must-not-be-served".getBytes(StandardCharsets.UTF_8))
                .build()
        );
        final CompletableFuture<com.auto1.pantera.cooldown.api.CooldownResult> result;
        if ("failed".equals(outcome)) {
            result = CompletableFuture.failedFuture(new IllegalStateException("database down"));
        } else {
            result = CompletableFuture.completedFuture(
                com.auto1.pantera.cooldown.api.CooldownResult.unchecked()
            );
        }
        final String slot = RequestReasons.instance().open();
        final Headers headers = new Headers().add(RequestReasons.SLOT_HEADER, slot);
        headers.addAll(this.authorization);
        final Response response = this.newProxySliceWithCooldown(
            clients, new FixedCooldownService(result)
        ).response(
            new RequestLine(
                RqMethod.GET, "/packages/aa/bb/sample_pkg-9.9.9-py3-none-any.whl.metadata"
            ),
            headers,
            Content.EMPTY
        ).toCompletableFuture().join();
        MatcherAssert.assertThat(
            "the .metadata of a version cooldown cannot check is hidden; the client"
                + " falls back to the file, which decides cached or new",
            response.status(), Matchers.is(RsStatus.NOT_FOUND)
        );
        MatcherAssert.assertThat(
            "the answer says cooldown could not check the version",
            response.headers().values("X-Pantera-Cooldown"),
            Matchers.contains("unavailable")
        );
        MatcherAssert.assertThat(
            "the access record names why",
            RequestReasons.instance().close(slot),
            Matchers.is(Optional.of("cooldown_unavailable"))
        );
        Assertions.assertFalse(clients.invoked(), "the upstream is not asked");
    }

    @Test
    void rewritesTheFileLinksOfAJsonPageAndKeepsTheRest() {
        final String page = "{\"meta\":{\"api-version\":\"1.1\"},\"name\":\"pkg\",\"files\":["
            + "{\"filename\":\"pkg-1.0.0-py3-none-any.whl\",\"url\":"
            + "\"https://files.pythonhosted.org/packages/aa/bb/pkg-1.0.0-py3-none-any.whl#sha256=abc\","
            + "\"hashes\":{\"sha256\":\"abc\"},\"yanked\":\"see <a href=\\\"https://example.org/\\\">notes</a>\"},"
            + "{\"filename\":\"pkg-1.0.0.tar.gz\",\"url\": \"https://files.pythonhosted.org/packages/cc/dd/pkg-1.0.0.tar.gz\","
            + "\"hashes\":{\"sha256\":\"def\"}}],\"versions\":[\"1.0.0\"]}";
        final String expected = page
            .replace(
                "\"url\":\"https://files.pythonhosted.org/packages/aa/bb/pkg-1.0.0-py3-none-any.whl#sha256=abc\"",
                "\"url\":\"/my-pypi-proxy/packages/aa/bb/pkg-1.0.0-py3-none-any.whl#sha256=abc\""
            )
            .replace(
                "\"url\": \"https://files.pythonhosted.org/packages/cc/dd/pkg-1.0.0.tar.gz\"",
                "\"url\":\"/my-pypi-proxy/packages/cc/dd/pkg-1.0.0.tar.gz\""
            );
        final Response response = this.newProxySlice(
            new SliceSimple(ProxySliceTest.jsonPage(page)),
            new TestClientSlices(line -> ResponseBuilder.ok().build()),
            Optional.of(this.events)
        ).response(
            new RequestLine(RqMethod.GET, "/my-pypi-proxy/pkg/"), this.authorization, Content.EMPTY
        ).toCompletableFuture().join();
        MatcherAssert.assertThat(
            "only the file links change",
            new String(response.body().asBytes(), StandardCharsets.UTF_8),
            new IsEqual<>(expected)
        );
    }

    @Test
    void servesAJsonPageWhoseLinksPointHereAsSent() {
        final String page = "{\"meta\":{\"api-version\":\"1.1\"},\"name\":\"pkg\",\"files\":["
            + "{\"filename\":\"pkg-1.0.0.tar.gz\",\"url\":\"/my-pypi-proxy/packages/cc/dd/pkg-1.0.0.tar.gz\","
            + "\"hashes\":{\"sha256\":\"def\"}}],\"versions\":[\"1.0.0\"]}\n";
        final Response response = this.newProxySlice(
            new SliceSimple(ProxySliceTest.jsonPage(page)),
            new TestClientSlices(line -> ResponseBuilder.ok().build()),
            Optional.of(this.events)
        ).response(
            new RequestLine(RqMethod.GET, "/my-pypi-proxy/pkg/"), this.authorization, Content.EMPTY
        ).toCompletableFuture().join();
        MatcherAssert.assertThat(
            new String(response.body().asBytes(), StandardCharsets.UTF_8), new IsEqual<>(page)
        );
    }

    @ParameterizedTest
    @CsvSource({
        "/my-pypi-proxy/packages/aa/bb/pkg-3.0.0-py3-none-any.whl,/packages/aa/bb/pkg-3.0.0-py3-none-any.whl",
        "/packages/aa/bb/pkg-3.0.0-py3-none-any.whl,/packages/aa/bb/pkg-3.0.0-py3-none-any.whl",
        "/my-pypi-proxy/packages/aa/bb/pkg-3.0.0-py3-none-any.whl.metadata,/packages/aa/bb/pkg-3.0.0-py3-none-any.whl.metadata",
        "/packages/aa/bb/pkg-3.0.0-py3-none-any.whl.metadata,/packages/aa/bb/pkg-3.0.0-py3-none-any.whl.metadata"
    })
    void fetchesAFileFromTheHostItsJsonPageNames(final String path, final String upstream) {
        // Not files.pythonhosted.org: a file without a mapping is fetched
        // from there, so only another host shows that the mapping is used.
        final String page = "{\"meta\":{\"api-version\":\"1.1\"},\"name\":\"pkg\",\"files\":["
            + "{\"filename\":\"pkg-3.0.0-py3-none-any.whl\",\"url\":"
            + "\"https://mirror.example:8443/packages/aa/bb/pkg-3.0.0-py3-none-any.whl#sha256=abc\","
            + "\"hashes\":{\"sha256\":\"abc\"}}],\"versions\":[\"3.0.0\"]}";
        final TestClientSlices clients = new TestClientSlices(
            line -> ResponseBuilder.ok().body(Content.EMPTY).build()
        );
        final ProxySlice slice = this.newProxySlice(
            new SliceSimple(ProxySliceTest.jsonPage(page)), clients, Optional.of(this.events)
        );
        slice.response(
            new RequestLine(RqMethod.GET, "/my-pypi-proxy/pkg/"), this.authorization, Content.EMPTY
        ).toCompletableFuture().join().body().asBytes();
        clients.reset();
        slice.response(
            new RequestLine(RqMethod.GET, path), this.authorization, Content.EMPTY
        ).toCompletableFuture().join().body().asBytes();
        MatcherAssert.assertThat("host", clients.host(), new IsEqual<>("mirror.example"));
        MatcherAssert.assertThat("port", clients.port(), new IsEqual<>(8443));
        MatcherAssert.assertThat(
            "path", clients.lastLine().uri().getPath(), new IsEqual<>(upstream)
        );
    }

    @Test
    void nonArtifactRaceRefetchesFromUpstreamInsteadOf404() {
        // The cached index entry is evicted between exists() and the direct
        // read (TOCTOU with DiskCache eviction / rollback), so the read throws
        // ValueNotFoundException. serveNonArtifact must refetch from upstream,
        // NOT return a spurious 404 for an index that still exists upstream.
        this.storage = new Storage.Wrap(new InMemoryStorage()) {
            @Override
            public CompletableFuture<Boolean> exists(final Key key) {
                return CompletableFuture.completedFuture(true);
            }

            @Override
            public CompletableFuture<Content> value(final Key key) {
                return CompletableFuture.failedFuture(
                    new ValueNotFoundException(key, new NoSuchFileException(key.string()))
                );
            }

            @Override
            public CompletableFuture<? extends Meta> metadata(final Key key) {
                return CompletableFuture.failedFuture(
                    new ValueNotFoundException(key, new NoSuchFileException(key.string()))
                );
            }
        };
        final byte[] body = "index-html-body".getBytes(StandardCharsets.UTF_8);
        final TestClientSlices clients = new TestClientSlices(line ->
            ResponseBuilder.internalError().build()
        );
        MatcherAssert.assertThat(
            "A vanished cache entry must refetch from upstream, not 404",
            this.newProxySlice(
                new SliceSimple(
                    ResponseBuilder.ok().header(ContentType.mime("text/html"))
                        .body(body)
                        .build()
                ),
                clients,
                Optional.of(this.events)
            ),
            new SliceHasResponse(
                Matchers.allOf(
                    new RsHasStatus(RsStatus.OK),
                    new RsHasBody(body)
                ),
                new RequestLine(RqMethod.GET, "/my-project"),
                this.authorization,
                Content.EMPTY
            )
        );
    }

    @ParameterizedTest
    @CsvSource({
        "/my-pypi-proxy/requests/",
        "/simple/requests/"
    })
    void indexResponsesVaryOnAccept(final String path) {
        // The same index URL answers HTML or PEP 691 JSON depending on
        // Accept, so shared caches must key on it (B93).
        final String html =
            "<html><body><a href=\"requests-1.0.0.tar.gz#sha256=abc\">r</a></body></html>";
        final Response response = this.newProxySlice(
            new SliceSimple(
                ResponseBuilder.ok().htmlBody(html, StandardCharsets.UTF_8).build()
            ),
            new TestClientSlices(line -> ResponseBuilder.ok().build()),
            Optional.of(this.events)
        ).response(
            new RequestLine(RqMethod.GET, path), this.authorization, Content.EMPTY
        ).toCompletableFuture().join();
        response.body().asBytes();
        MatcherAssert.assertThat(
            response.headers().values("Vary"),
            new IsEqual<>(java.util.List.of("Accept"))
        );
    }

    @ParameterizedTest
    @CsvSource({"/simple/", "/simple", "/"})
    void declinesTheRootProjectIndexWithoutFetchingUpstream(final String path) {
        // The root /simple/ index lists every project upstream: pypi.org's
        // is ~46 MB. It must be answered cheaply and consistently, never
        // fetched, buffered or cached. Wired as in RepositorySlices, where
        // the "simple" alias is stripped and the root reaches ProxySlice as "/".
        final AtomicInteger upstream = new AtomicInteger();
        final byte[] huge = new byte[11 * 1024 * 1024];
        final Slice slice = new PathPrefixStripSlice(this.newProxySlice(
            (line, headers, body) -> {
                upstream.incrementAndGet();
                return CompletableFuture.completedFuture(
                    ResponseBuilder.ok().body(huge).build()
                );
            },
            new TestClientSlices(
                line -> {
                    upstream.incrementAndGet();
                    return ResponseBuilder.ok().body(huge).build();
                }
            ),
            Optional.of(this.events)
        ), "simple");
        for (int attempt = 1; attempt <= 3; attempt += 1) {
            final Response response = slice.response(
                new RequestLine(RqMethod.GET, path), this.authorization, Content.EMPTY
            ).toCompletableFuture().join();
            MatcherAssert.assertThat(
                String.format("request %d is declined with 404", attempt),
                response.status(), new IsEqual<>(RsStatus.NOT_FOUND)
            );
            MatcherAssert.assertThat(
                String.format("request %d names the reason", attempt),
                response.headers().values("X-Pantera-Reason"),
                new IsEqual<>(java.util.List.of("not_implemented"))
            );
        }
        MatcherAssert.assertThat(
            "the upstream is never asked for the root index",
            upstream.get(), new IsEqual<>(0)
        );
        MatcherAssert.assertThat(
            "nothing is cached for the root index",
            this.storage.list(Key.ROOT).join(), new IsEqual<>(java.util.List.of())
        );
    }

    @Test
    void proxiesPerVersionJsonApiToJsonUpstream() {
        // /pypi/<pkg>/<ver>/json must be served by the PyPI JSON API
        // upstream, not the simple mirror (which 404s it) (B92).
        final byte[] json = ("{\"info\":{\"name\":\"six\",\"version\":\"1.16.0\"},"
            + "\"urls\":[{\"filename\":\"six-1.16.0.tar.gz\","
            + "\"upload_time_iso_8601\":\"2021-05-05T14:18:18.000000Z\"}]}")
            .getBytes(StandardCharsets.UTF_8);
        final ProxySlice slice = new ProxySlice(
            new TestClientSlices(line -> ResponseBuilder.ok().build()),
            Authenticator.ANONYMOUS,
            new SliceSimple(ResponseBuilder.notFound().build()),
            this.storage,
            new FromStorageCache(this.storage),
            Optional.of(this.events),
            "my-pypi-proxy",
            "pypi-proxy",
            NoopCooldownService.INSTANCE,
            new com.auto1.pantera.publishdate.RegistryBackedInspector(
                "pypi", com.auto1.pantera.publishdate.PublishDateRegistries.instance()
            ),
            (line, headers, body) -> CompletableFuture.completedFuture(
                "/pypi/six/1.16.0/json".equals(line.uri().getPath())
                    ? ResponseBuilder.ok().jsonBody(new String(json, StandardCharsets.UTF_8))
                        .build()
                    : ResponseBuilder.notFound().build()
            )
        );
        final Response response = slice.response(
            new RequestLine(RqMethod.GET, "/pypi/six/1.16.0/json"),
            this.authorization,
            Content.EMPTY
        ).toCompletableFuture().join();
        MatcherAssert.assertThat(
            "per-version JSON must be answered by the JSON API upstream",
            response.status(),
            new IsEqual<>(RsStatus.OK)
        );
        MatcherAssert.assertThat(
            "the upstream document must be forwarded",
            new String(response.body().asBytes(), StandardCharsets.UTF_8),
            Matchers.containsString("\"version\":\"1.16.0\"")
        );
    }

    @Test
    void versionSpecificJsonPathIsRoutedThroughJsonApiUpstreamNotSimpleUpstream() {
        // WS4-pypi.9: /pypi/<name>/<ver>/json must be dispatched to the
        // cooldown-aware JSON handler (which talks to jsonApiUpstream),
        // never fall through to serveNonArtifact (which would talk to
        // the Simple-API "upstream" and never apply cooldown filtering).
        final byte[] versionJson = (
            "{\"info\":{\"name\":\"foo\",\"version\":\"1.0.0\"},"
                + "\"urls\":[{\"filename\":\"foo-1.0.0.tar.gz\"}]}"
        ).getBytes(StandardCharsets.UTF_8);
        final TestClientSlices clients = new TestClientSlices(line ->
            ResponseBuilder.internalError().build()
        );
        final Slice simpleUpstream = (line, headers, body) ->
            CompletableFuture.completedFuture(
                ResponseBuilder.internalError()
                    .textBody("simple-api upstream must not be hit for /pypi/.../json")
                    .build()
            );
        final Slice jsonApiUpstream = (line, headers, body) ->
            CompletableFuture.completedFuture(
                ResponseBuilder.ok().body(versionJson).build()
            );
        final ProxySlice slice = new ProxySlice(
            clients,
            Authenticator.ANONYMOUS,
            simpleUpstream,
            this.storage,
            new FromStorageCache(this.storage),
            Optional.of(this.events),
            "my-pypi-proxy",
            "pypi-proxy",
            NoopCooldownService.INSTANCE,
            new com.auto1.pantera.publishdate.RegistryBackedInspector(
                "pypi", com.auto1.pantera.publishdate.PublishDateRegistries.instance()
            ),
            jsonApiUpstream
        );
        MatcherAssert.assertThat(
            "Version-specific JSON path must be served via the JSON API "
                + "upstream (cooldown-filtered), not the simple-index upstream",
            slice,
            new SliceHasResponse(
                Matchers.allOf(
                    new RsHasStatus(RsStatus.OK),
                    new RsHasBody(versionJson)
                ),
                new RequestLine(RqMethod.GET, "/pypi/foo/1.0.0/json"),
                this.authorization,
                Content.EMPTY
            )
        );
    }

    private ProxySlice newProxySlice(
        final Slice upstream,
        final TestClientSlices clients,
        final Optional<Queue<ProxyArtifactEvent>> queue
    ) {
        return this.newProxySlice(
            upstream,
            new FromStorageCache(this.storage),
            clients,
            queue
        );
    }

    private ProxySlice newProxySlice(
        final Slice upstream,
        final Cache cache,
        final TestClientSlices clients,
        final Optional<Queue<ProxyArtifactEvent>> queue
    ) {
        return new ProxySlice(
            clients,
            Authenticator.ANONYMOUS,
            upstream,
            this.storage,
            cache,
            queue,
            "my-pypi-proxy",
            "pypi-proxy",
            NoopCooldownService.INSTANCE,
            new com.auto1.pantera.publishdate.RegistryBackedInspector(
                "pypi", com.auto1.pantera.publishdate.PublishDateRegistries.instance()
            ),
            // jsonApiUpstream — tests only exercise simple-API and artifact paths;
            // a stub that always 404s suffices since none of these tests touch
            // /pypi/{pkg}/{ver}/json
            (line, headers, body) -> java.util.concurrent.CompletableFuture.completedFuture(
                com.auto1.pantera.http.ResponseBuilder.notFound().build()
            )
        );
    }

    /**
     * A {@link ProxySlice} wired with a caller-supplied {@link CooldownService}
     * instead of {@link NoopCooldownService#INSTANCE} — used by the M1
     * {@code .metadata} cooldown-gating tests, which need a service that can
     * actually block a specific (artifact, version) pair.
     */
    private ProxySlice newProxySliceWithCooldown(
        final TestClientSlices clients, final CooldownService cooldown
    ) {
        return new ProxySlice(
            clients,
            Authenticator.ANONYMOUS,
            new SliceSimple(ResponseBuilder.notFound().build()),
            this.storage,
            new FromStorageCache(this.storage),
            Optional.of(this.events),
            "my-pypi-proxy",
            "pypi-proxy",
            cooldown,
            new com.auto1.pantera.publishdate.RegistryBackedInspector(
                "pypi", com.auto1.pantera.publishdate.PublishDateRegistries.instance()
            ),
            (line, headers, body) -> CompletableFuture.completedFuture(
                ResponseBuilder.notFound().build()
            )
        );
    }

    /**
     * Blocks exactly one (artifact, version) pair, allows everything else —
     * proves the M1 {@code .metadata} gate is version-specific, not a
     * blanket block on every {@code .metadata} request.
     */
    private static final class VersionBlockingCooldownService implements CooldownService {

        private final String blockedArtifact;
        private final String blockedVersion;

        VersionBlockingCooldownService(final String blockedArtifact, final String blockedVersion) {
            this.blockedArtifact = blockedArtifact;
            this.blockedVersion = blockedVersion;
        }

        @Override
        public CompletableFuture<com.auto1.pantera.cooldown.api.CooldownResult> evaluate(
            final com.auto1.pantera.cooldown.api.CooldownRequest request,
            final com.auto1.pantera.cooldown.api.CooldownInspector inspector
        ) {
            if (this.blockedArtifact.equals(request.artifact())
                && this.blockedVersion.equals(request.version())) {
                return CompletableFuture.completedFuture(
                    com.auto1.pantera.cooldown.api.CooldownResult.blocked(
                        new com.auto1.pantera.cooldown.api.CooldownBlock(
                            request.repoType(), request.repoName(),
                            request.artifact(), request.version(),
                            com.auto1.pantera.cooldown.api.CooldownReason.FRESH_RELEASE,
                            Instant.now(), Instant.now().plusSeconds(60),
                            java.util.List.of()
                        )
                    )
                );
            }
            return CompletableFuture.completedFuture(
                com.auto1.pantera.cooldown.api.CooldownResult.allowed()
            );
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
        public CompletableFuture<java.util.List<com.auto1.pantera.cooldown.api.CooldownBlock>> activeBlocks(
            final String repoType, final String repoName
        ) {
            return CompletableFuture.completedFuture(java.util.Collections.emptyList());
        }
    }

    /**
     * Cooldown that answers every evaluation with one outcome.
     */
    private static final class FixedCooldownService implements CooldownService {

        private final CompletableFuture<com.auto1.pantera.cooldown.api.CooldownResult> result;

        FixedCooldownService(
            final CompletableFuture<com.auto1.pantera.cooldown.api.CooldownResult> result
        ) {
            this.result = result;
        }

        @Override
        public CompletableFuture<com.auto1.pantera.cooldown.api.CooldownResult> evaluate(
            final com.auto1.pantera.cooldown.api.CooldownRequest request,
            final com.auto1.pantera.cooldown.api.CooldownInspector inspector
        ) {
            return this.result;
        }

        @Override
        public java.time.Duration window(
            final com.auto1.pantera.cooldown.api.CooldownRequest request
        ) {
            return java.time.Duration.ofDays(7L);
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
        public CompletableFuture<java.util.List<com.auto1.pantera.cooldown.api.CooldownBlock>> activeBlocks(
            final String repoType, final String repoName
        ) {
            return CompletableFuture.completedFuture(java.util.Collections.emptyList());
        }
    }

    /**
     * Upstream answer with a PEP 691 project page.
     *
     * @param page Page
     * @return Response
     */
    private static Response jsonPage(final String page) {
        return ResponseBuilder.ok()
            .header("Content-Type", "application/vnd.pypi.simple.v1+json")
            .body(page.getBytes(StandardCharsets.UTF_8))
            .build();
    }

    private static Cache cacheFailing() {
        return (key, remote, control) ->
            new FailedCompletionStage<>(
                new IllegalStateException("Failed to obtain item from cache")
            );
    }

    private static final class TestClientSlices implements ClientSlices {

        private final Function<RequestLine, Response> responder;
        private boolean invoked;
        private boolean secure;
        private String host;
        private Integer port;
        private RequestLine last;

        TestClientSlices(final Function<RequestLine, Response> responder) {
            this.responder = responder;
        }

        boolean invoked() {
            return this.invoked;
        }

        String host() {
            return this.host;
        }

        Integer port() {
            return this.port;
        }

        RequestLine lastLine() {
            return this.last;
        }

        @Override
        public Slice http(final String host) {
            return this.slice(false, host, null);
        }

        @Override
        public Slice http(final String host, final int port) {
            return this.slice(false, host, port);
        }

        @Override
        public Slice https(final String host) {
            return this.slice(true, host, null);
        }

        @Override
        public Slice https(final String host, final int port) {
            return this.slice(true, host, port);
        }

        private Slice slice(
            final boolean secure,
            final String host,
            final Integer port
        ) {
            return (line, headers, body) -> {
                this.invoked = true;
                this.secure = secure;
                this.host = host;
                this.port = port;
                this.last = line;
                return CompletableFuture.completedFuture(this.responder.apply(line));
            };
        }

        void reset() {
            this.invoked = false;
            this.secure = false;
            this.host = null;
            this.port = null;
            this.last = null;
        }
    }
}
