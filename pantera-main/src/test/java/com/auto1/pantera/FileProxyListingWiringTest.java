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
package com.auto1.pantera;

import com.amihaiemil.eoyaml.Yaml;
import com.amihaiemil.eoyaml.YamlMappingBuilder;
import com.auto1.pantera.asto.Content;
import com.auto1.pantera.asto.Key;
import com.auto1.pantera.asto.fs.FileStorage;
import com.auto1.pantera.auth.JwtTokens;
import com.auto1.pantera.cache.StoragesCache;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.RsStatus;
import com.auto1.pantera.http.auth.AuthUser;
import com.auto1.pantera.http.headers.Authorization;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqMethod;
import com.auto1.pantera.settings.StorageByAlias;
import com.auto1.pantera.settings.repo.RepoConfig;
import com.auto1.pantera.settings.repo.Repositories;
import com.auto1.pantera.test.TestSettings;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.hamcrest.core.StringContains;
import org.hamcrest.core.StringStartsWith;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A listing of a {@code file-proxy} repository, through the real
 * {@link RepositorySlices} wiring, shows what the repository stores and never
 * asks the upstream: a browser gets the HTML index, any other client the
 * plain-text listing of a hosted {@code file} repository.
 *
 * @since 2.2.21
 */
final class FileProxyListingWiringTest {

    /**
     * Repository name.
     */
    private static final String REPO = "my-proxy";

    /**
     * Accept header of a browser navigation.
     */
    private static final String BROWSER =
        "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8";

    /**
     * Temp dir.
     */
    @TempDir
    Path tmp;

    /**
     * Upstream requests received.
     */
    private final AtomicInteger asked = new AtomicInteger();

    /**
     * Upstream.
     */
    private HttpServer upstream;

    /**
     * Tokens.
     */
    private JwtTokens tokens;

    /**
     * Valid access token.
     */
    private String jwt;

    @BeforeEach
    void init() throws Exception {
        final KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048);
        final KeyPair keys = gen.generateKeyPair();
        this.tokens = new JwtTokens(
            (RSAPrivateKey) keys.getPrivate(), (RSAPublicKey) keys.getPublic(),
            null, null, null
        );
        this.jwt = this.tokens.generate(new AuthUser("alice", "test"));
        this.upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        this.upstream.createContext(
            "/",
            exchange -> {
                this.asked.incrementAndGet();
                final byte[] answer = ("upstream " + exchange.getRequestURI().getPath())
                    .getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, answer.length);
                exchange.getResponseBody().write(answer);
                exchange.close();
            }
        );
        this.upstream.start();
        new FileStorage(this.tmp).save(
            new Key.From(FileProxyListingWiringTest.REPO, "consul/1.6.2/c.zip"),
            new Content.From("z".getBytes(StandardCharsets.UTF_8))
        ).get(30, TimeUnit.SECONDS);
    }

    @AfterEach
    void stop() {
        this.upstream.stop(0);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/my-proxy/consul/", "/my-proxy/", "/my-proxy"})
    void browserGetsHtmlListingOfCache(final String path) throws Exception {
        final Response rsp = this.get(path, FileProxyListingWiringTest.BROWSER);
        MatcherAssert.assertThat("status", rsp.status(), new IsEqual<>(RsStatus.OK));
        MatcherAssert.assertThat(
            "HTML index",
            rsp.headers().values("Content-Type").get(0), new StringStartsWith("text/html")
        );
        MatcherAssert.assertThat(
            "shows the cache",
            new String(rsp.body().asBytesFuture().get(30, TimeUnit.SECONDS), StandardCharsets.UTF_8),
            new StringContains("consul")
        );
        MatcherAssert.assertThat("upstream not asked", this.asked.get(), new IsEqual<>(0));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/my-proxy/consul/", "/my-proxy/"})
    void curlGetsPlainListingOfCache(final String path) throws Exception {
        final Response rsp = this.get(path, null);
        MatcherAssert.assertThat("status", rsp.status(), new IsEqual<>(RsStatus.OK));
        MatcherAssert.assertThat(
            "plain text",
            rsp.headers().values("Content-Type").get(0), new StringStartsWith("text/plain")
        );
        MatcherAssert.assertThat(
            "shows the cache",
            new String(rsp.body().asBytesFuture().get(30, TimeUnit.SECONDS), StandardCharsets.UTF_8),
            new StringContains("consul/1.6.2/c.zip")
        );
        MatcherAssert.assertThat("upstream not asked", this.asked.get(), new IsEqual<>(0));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/my-proxy/consul/1.6.2/c.zip", "/my-proxy/consul/", "/my-proxy/"})
    void withoutStorageLoadsAndServesTheUpstream(final String path) throws Exception {
        // A file-proxy without storage is valid (it caches nothing): it loads,
        // and a file or a listing is the upstream's answer, as in 2.2.20.
        final Response rsp = this.get(path, null, false);
        MatcherAssert.assertThat("status", rsp.status(), new IsEqual<>(RsStatus.OK));
        MatcherAssert.assertThat(
            "the upstream's answer",
            new String(rsp.body().asBytesFuture().get(30, TimeUnit.SECONDS), StandardCharsets.UTF_8),
            new StringStartsWith("upstream /")
        );
        MatcherAssert.assertThat("upstream asked", this.asked.get(), new IsEqual<>(1));
    }

    @Test
    void withoutStorageBrowserListingIsTheUpstreams() throws Exception {
        final Response rsp = this.get("/my-proxy/consul/", FileProxyListingWiringTest.BROWSER, false);
        MatcherAssert.assertThat("status", rsp.status(), new IsEqual<>(RsStatus.OK));
        MatcherAssert.assertThat(
            "the upstream's listing, not an index of a cache",
            new String(rsp.body().asBytesFuture().get(30, TimeUnit.SECONDS), StandardCharsets.UTF_8),
            new IsEqual<>("upstream /consul/")
        );
    }

    private Response get(final String path, final String accept) throws Exception {
        return this.get(path, accept, true);
    }

    private Response get(final String path, final String accept, final boolean storage)
        throws Exception {
        final Headers headers = Headers.from(new Authorization.Bearer(this.jwt));
        if (accept != null) {
            headers.add("Accept", accept);
        }
        YamlMappingBuilder repo = Yaml.createYamlMappingBuilder()
            .add("type", "file-proxy");
        if (storage) {
            repo = repo.add(
                "storage",
                Yaml.createYamlMappingBuilder()
                    .add("type", "fs").add("path", this.tmp.toString()).build()
            );
        }
        repo = repo
            .add(
                "remotes",
                Yaml.createYamlSequenceBuilder().add(
                    Yaml.createYamlMappingBuilder()
                        .add("url", "http://127.0.0.1:" + this.upstream.getAddress().getPort())
                        .build()
                ).build()
            );
        final RepoConfig cfg = RepoConfig.from(
            Yaml.createYamlMappingBuilder().add("repo", repo.build()).build(),
            new StorageByAlias(Yaml.createYamlMappingBuilder().build()),
            new Key.From(FileProxyListingWiringTest.REPO),
            new StoragesCache(),
            false
        );
        return new RepositorySlices(new TestSettings(), new Single(cfg), this.tokens)
            .slice(new Key.From(FileProxyListingWiringTest.REPO), 8080)
            .response(new RequestLine(RqMethod.GET, path), headers, Content.EMPTY)
            .get(30, TimeUnit.SECONDS);
    }

    /**
     * Repositories holding exactly one config.
     */
    private static final class Single implements Repositories {

        /**
         * The config.
         */
        private final RepoConfig cfg;

        Single(final RepoConfig cfg) {
            this.cfg = cfg;
        }

        @Override
        public Optional<RepoConfig> config(final String name) {
            return this.cfg.name().equals(name) ? Optional.of(this.cfg) : Optional.empty();
        }

        @Override
        public Collection<RepoConfig> configs() {
            return List.of(this.cfg);
        }
    }
}
