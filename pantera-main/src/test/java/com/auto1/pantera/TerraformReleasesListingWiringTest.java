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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A listing under {@code /releases/} of a {@code terraform-proxy} repository,
 * through the real {@link RepositorySlices} wiring, shows what the repository
 * stores and never asks an upstream: a browser gets the HTML index, any other
 * client the plain-text listing, as for a {@code file-proxy}. Outside
 * {@code /releases/} a browser gets the registry routes' own 404.
 *
 * @since 2.2.21
 */
final class TerraformReleasesListingWiringTest {

    /**
     * Repository name.
     */
    private static final String REPO = "my-tf";

    /**
     * Accept header of a browser navigation.
     */
    private static final String BROWSER =
        "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8";

    /**
     * A cached file of a release.
     */
    private static final String SUMS = "releases/terraform/1.6.6/terraform_1.6.6_SHA256SUMS";

    /**
     * Temp dir.
     */
    @TempDir
    Path tmp;

    /**
     * Requests the registry received.
     */
    private final AtomicInteger asked = new AtomicInteger();

    /**
     * The registry.
     */
    private HttpServer registry;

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
        this.registry = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        this.registry.createContext(
            "/",
            exchange -> {
                this.asked.incrementAndGet();
                exchange.sendResponseHeaders(500, -1);
                exchange.close();
            }
        );
        this.registry.start();
        for (final String key : List.of(
            TerraformReleasesListingWiringTest.SUMS,
            "releases/terraform/1.6.6/terraform_1.6.6_linux_amd64.zip",
            "releases/terraform/1.6.6/terraform_1.6.6_linux_amd64.zip.sha256",
            "providers/hashicorp/aws/5.0.0/terraform-provider-aws_5.0.0_SHA256SUMS",
            "modules/hashicorp/consul/aws/0.1.0.tar.gz"
        )) {
            new FileStorage(this.tmp).save(
                new Key.From(TerraformReleasesListingWiringTest.REPO, key),
                new Content.From("cached".getBytes(StandardCharsets.UTF_8))
            ).get(30, TimeUnit.SECONDS);
        }
    }

    @AfterEach
    void stop() {
        this.registry.stop(0);
    }

    @Test
    void browserGetsHtmlListingOfCache() throws Exception {
        final Response rsp = this.get(TerraformReleasesListingWiringTest.BROWSER);
        MatcherAssert.assertThat("status", rsp.status(), new IsEqual<>(RsStatus.OK));
        MatcherAssert.assertThat(
            "HTML index",
            rsp.headers().values("Content-Type").get(0), new StringStartsWith("text/html")
        );
        MatcherAssert.assertThat(
            "shows the cache",
            new String(rsp.body().asBytesFuture().get(30, TimeUnit.SECONDS), StandardCharsets.UTF_8),
            new StringContains("1.6.6")
        );
        MatcherAssert.assertThat("upstream not asked", this.asked.get(), new IsEqual<>(0));
    }

    @Test
    void browsePageHidesTheSumsTheCacheKeeps() throws Exception {
        final Response rsp = this.get(
            "/my-tf/releases/terraform/1.6.6/", TerraformReleasesListingWiringTest.BROWSER
        );
        MatcherAssert.assertThat("status", rsp.status(), new IsEqual<>(RsStatus.OK));
        final String html = new String(
            rsp.body().asBytesFuture().get(30, TimeUnit.SECONDS), StandardCharsets.UTF_8
        );
        MatcherAssert.assertThat(
            "the cached file is listed", html, new StringContains("terraform_1.6.6_linux_amd64.zip")
        );
        MatcherAssert.assertThat(
            "its sum, which answers 404, is not",
            html.toLowerCase(java.util.Locale.ROOT).contains(".sha256"), new IsEqual<>(false)
        );
    }

    @Test
    void plainListingHidesTheSumsToo() throws Exception {
        final String text = new String(
            this.get("/my-tf/releases/", null).body().asBytesFuture()
                .get(30, TimeUnit.SECONDS),
            StandardCharsets.UTF_8
        );
        MatcherAssert.assertThat(
            "no sum in the plain listing",
            text.toLowerCase(java.util.Locale.ROOT).contains(".sha256"), new IsEqual<>(false)
        );
    }

    @Test
    void browsePageOfAFileRepositoryStillListsEverything() throws Exception {
        new FileStorage(this.tmp).save(
            new Key.From("plain-files", "tool.zip.sha256"),
            new Content.From("x".getBytes(StandardCharsets.UTF_8))
        ).get(30, TimeUnit.SECONDS);
        final YamlMappingBuilder repo = Yaml.createYamlMappingBuilder()
            .add("type", "file")
            .add(
                "storage",
                Yaml.createYamlMappingBuilder()
                    .add("type", "fs").add("path", this.tmp.toString()).build()
            );
        final RepoConfig cfg = RepoConfig.from(
            Yaml.createYamlMappingBuilder().add("repo", repo.build()).build(),
            new StorageByAlias(Yaml.createYamlMappingBuilder().build()),
            new Key.From("plain-files"), new StoragesCache(), false
        );
        final Response rsp = new RepositorySlices(
            new TestSettings(), new Single(cfg), this.tokens
        ).slice(new Key.From("plain-files"), 8080).response(
            new RequestLine(RqMethod.GET, "/plain-files/"),
            Headers.from(new Authorization.Bearer(this.jwt))
                .add("Accept", TerraformReleasesListingWiringTest.BROWSER),
            Content.EMPTY
        ).get(30, TimeUnit.SECONDS);
        MatcherAssert.assertThat("status", rsp.status(), new IsEqual<>(RsStatus.OK));
        MatcherAssert.assertThat(
            "another repository lists its .sha256 file as before",
            new String(rsp.body().asBytesFuture().get(30, TimeUnit.SECONDS), StandardCharsets.UTF_8),
            new StringContains("tool.zip.sha256")
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "/my-tf/providers/", "/my-tf/providers/hashicorp/aws/5.0.0", "/my-tf/modules/"
    })
    void browserGetsPlain404OutsideReleases(final String path) throws Exception {
        final Response rsp = this.get(path, TerraformReleasesListingWiringTest.BROWSER);
        MatcherAssert.assertThat(
            "a registry path answers its own 404, never a listing of what is cached",
            rsp.status(), new IsEqual<>(RsStatus.NOT_FOUND)
        );
        MatcherAssert.assertThat("upstream not asked", this.asked.get(), new IsEqual<>(0));
    }

    @Test
    void curlGetsPlainListingOfCache() throws Exception {
        final Response rsp = this.get(null);
        MatcherAssert.assertThat("status", rsp.status(), new IsEqual<>(RsStatus.OK));
        MatcherAssert.assertThat(
            "plain text",
            rsp.headers().values("Content-Type").get(0), new StringStartsWith("text/plain")
        );
        MatcherAssert.assertThat(
            "shows the cache",
            new String(rsp.body().asBytesFuture().get(30, TimeUnit.SECONDS), StandardCharsets.UTF_8),
            new StringContains(TerraformReleasesListingWiringTest.SUMS)
        );
        MatcherAssert.assertThat("upstream not asked", this.asked.get(), new IsEqual<>(0));
    }

    private Response get(final String accept) throws Exception {
        return this.get("/my-tf/releases/terraform/", accept);
    }

    private Response get(final String path, final String accept) throws Exception {
        final Headers headers = Headers.from(new Authorization.Bearer(this.jwt));
        if (accept != null) {
            headers.add("Accept", accept);
        }
        final YamlMappingBuilder repo = Yaml.createYamlMappingBuilder()
            .add("type", "terraform-proxy")
            .add(
                "storage",
                Yaml.createYamlMappingBuilder()
                    .add("type", "fs").add("path", this.tmp.toString()).build()
            )
            .add(
                "remotes",
                Yaml.createYamlSequenceBuilder().add(
                    Yaml.createYamlMappingBuilder()
                        .add("url", "http://127.0.0.1:" + this.registry.getAddress().getPort())
                        .build()
                ).build()
            );
        final RepoConfig cfg = RepoConfig.from(
            Yaml.createYamlMappingBuilder().add("repo", repo.build()).build(),
            new StorageByAlias(Yaml.createYamlMappingBuilder().build()),
            new Key.From(TerraformReleasesListingWiringTest.REPO),
            new StoragesCache(),
            false
        );
        return new RepositorySlices(new TestSettings(), new Single(cfg), this.tokens)
            .slice(new Key.From(TerraformReleasesListingWiringTest.REPO), 8080)
            .response(new RequestLine(RqMethod.GET, path), headers, Content.EMPTY)
            .get(30, TimeUnit.SECONDS);
    }

    /**
     * Repositories holding exactly one config.
     *
     * @since 2.2.21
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
