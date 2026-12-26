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
import com.auto1.pantera.asto.test.TestResource;
import com.auto1.pantera.auth.AuthFromEnv;
import com.auto1.pantera.auth.JwtTokens;
import com.auto1.pantera.cache.StoragesCache;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.auth.AuthUser;
import com.auto1.pantera.http.headers.Authorization;
import com.auto1.pantera.http.headers.ClientBaseUrlSettings;
import com.auto1.pantera.http.headers.ClientBaseUrlSettingsRegistry;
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
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import org.hamcrest.MatcherAssert;
import org.hamcrest.Matchers;
import org.hamcrest.core.IsEqual;
import org.hamcrest.core.StringContains;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * With {@code client_base_url} set, a repository on its own port still links
 * to the origin it is served on: the canonical base names the main port,
 * which does not serve such a repository.
 *
 * @since 2.2.21
 */
final class DedicatedPortLinksTest {

    /**
     * Canonical base URL: the main port's origin.
     */
    private static final String CANONICAL = "https://registry.example.com";

    /**
     * Port the repositories are served on.
     */
    private static final int PORT = 8081;

    /**
     * Host the client reached the port by.
     */
    private static final String HOST = "pantera:8081";

    /**
     * Storage root.
     */
    @TempDir
    Path tmp;

    /**
     * Fake upstream registry.
     */
    private HttpServer upstream;

    /**
     * Tokens.
     */
    private JwtTokens tokens;

    @BeforeEach
    void setUp() throws Exception {
        ClientBaseUrlSettingsRegistry.install(
            () -> new ClientBaseUrlSettings(false, List.of(), DedicatedPortLinksTest.CANONICAL)
        );
        this.upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        this.upstream.start();
        final KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048);
        final KeyPair keys = gen.generateKeyPair();
        this.tokens = new JwtTokens(
            (RSAPrivateKey) keys.getPrivate(), (RSAPublicKey) keys.getPublic(),
            null, null, null
        );
    }

    @AfterEach
    void tearDown() {
        ClientBaseUrlSettingsRegistry.uninstall();
        this.upstream.stop(0);
    }

    @Test
    void npmProxyLinksTarballsToThePort() throws Exception {
        this.serve(
            "/@hello",
            "application/json",
            String.join(
                "",
                "{\"name\":\"@hello/simple-npm-project\",",
                "\"dist-tags\":{\"latest\":\"1.0.1\"},",
                "\"time\":{\"1.0.1\":\"2020-01-01T00:00:00.000Z\"},",
                "\"versions\":{\"1.0.1\":{\"name\":\"@hello/simple-npm-project\",",
                "\"version\":\"1.0.1\",\"dist\":{\"tarball\":\"",
                this.upstreamUrl(),
                "/@hello/simple-npm-project/-/simple-npm-project-1.0.1.tgz\"}}}}"
            )
        );
        final Response rsp = this.request(
            "my-npm-proxy",
            Yaml.createYamlMappingBuilder().add("type", "npm-proxy").add(
                "remotes",
                Yaml.createYamlSequenceBuilder().add(
                    Yaml.createYamlMappingBuilder().add("url", this.upstreamUrl()).build()
                ).build()
            ),
            new RequestLine(RqMethod.GET, "/my-npm-proxy/@hello%2fsimple-npm-project"),
            Headers.from(this.bearer())
        );
        MatcherAssert.assertThat(
            "the packument varies on the Host its links embed",
            rsp.headers().values("Vary"),
            Matchers.hasItem(new StringContains("Host"))
        );
        MatcherAssert.assertThat(
            "the packument links its tarball under the port the repository is served on",
            DedicatedPortLinksTest.body(rsp),
            Matchers.allOf(
                new StringContains(
                    "\"http://pantera:8081/my-npm-proxy/@hello/simple-npm-project/-/"
                ),
                Matchers.not(new StringContains(DedicatedPortLinksTest.CANONICAL))
            )
        );
    }

    @Test
    void pypiRedirectsToThePort() throws Exception {
        final Response rsp = this.request(
            "my-pypi",
            Yaml.createYamlMappingBuilder().add("type", "pypi"),
            new RequestLine(RqMethod.GET, "/my-pypi/simple/Hello_World/"),
            Headers.from(this.bearer())
        );
        MatcherAssert.assertThat(
            "the redirect stays on the port the repository is served on",
            rsp.headers().values("Location"),
            new IsEqual<>(List.of("http://pantera:8081/my-pypi/simple/hello-world/"))
        );
    }

    @Test
    void hexLinksAPublishedReleaseToThePort() throws Exception {
        final Response rsp = this.request(
            "my-hexpm",
            Yaml.createYamlMappingBuilder().add("type", "hexpm"),
            new RequestLine(RqMethod.POST, "/my-hexpm/publish?replace=false"),
            Headers.from(new Authorization.Basic("alice", "123"))
                .add("Accept", "application/json"),
            new Content.From(new TestResource("hexpm/decimal-2.0.0.tar").asBytes())
        );
        MatcherAssert.assertThat(
            "the published release is linked under the port the repository is served on",
            DedicatedPortLinksTest.body(rsp),
            new StringContains("\"http://pantera:8081/my-hexpm/tarballs/decimal-2.0.0.tar\"")
        );
    }

    @Test
    void terraformLinksAModuleToThePort() throws Exception {
        this.serve(
            "/v1/modules/hashicorp/consul/aws/0.1.0/download",
            Map.of(
                "X-Terraform-Get",
                "git::https://github.com/hashicorp/terraform-aws-consul?ref=v0.1.0"
            )
        );
        final Response rsp = this.request(
            "my-tf",
            Yaml.createYamlMappingBuilder().add("type", "terraform-proxy").add(
                "remotes",
                Yaml.createYamlSequenceBuilder().add(
                    Yaml.createYamlMappingBuilder().add("url", this.upstreamUrl()).build()
                ).build()
            ),
            new RequestLine(RqMethod.GET, "/my-tf/v1/modules/hashicorp/consul/aws/0.1.0/download"),
            Headers.from(this.bearer())
        );
        MatcherAssert.assertThat(
            "the module is linked under the port the repository is served on",
            rsp.headers().values("X-Terraform-Get"),
            new IsEqual<>(
                List.of("http://pantera:8081/my-tf/modules/hashicorp/consul/aws/0.1.0.tar.gz")
            )
        );
    }

    /**
     * Ask a repository on its own port, the way the dedicated-port listener
     * passes the request on.
     *
     * @param name Repository name
     * @param repo Repository settings without storage
     * @param line Request line
     * @param headers Request headers, without Host
     * @return Response
     * @throws Exception On error
     */
    private Response request(
        final String name, final YamlMappingBuilder repo, final RequestLine line,
        final Headers headers
    ) throws Exception {
        return this.request(name, repo, line, headers, Content.EMPTY);
    }

    /**
     * Ask a repository on its own port, the way the dedicated-port listener
     * passes the request on.
     *
     * @param name Repository name
     * @param repo Repository settings without storage
     * @param line Request line
     * @param headers Request headers, without Host
     * @param body Request body
     * @return Response
     * @throws Exception On error
     * @checkstyle ParameterNumberCheck (5 lines)
     */
    private Response request(
        final String name, final YamlMappingBuilder repo, final RequestLine line,
        final Headers headers, final Content body
    ) throws Exception {
        final RepoConfig cfg = RepoConfig.from(
            Yaml.createYamlMappingBuilder().add(
                "repo",
                repo.add("port", String.valueOf(DedicatedPortLinksTest.PORT)).add(
                    "storage",
                    Yaml.createYamlMappingBuilder()
                        .add("type", "fs").add("path", this.tmp.toString()).build()
                ).build()
            ).build(),
            new StorageByAlias(Yaml.createYamlMappingBuilder().build()),
            new Key.From(name),
            new StoragesCache(),
            false
        );
        final Slice slice = VertxMain.dedicatedPort(
            new RepositorySlices(
                new TestSettings(
                    new AuthFromEnv(
                        Map.of("PANTERA_USER_NAME", "alice", "PANTERA_USER_PASS", "123")
                    )
                ),
                new Single(cfg), this.tokens
            )
                .slice(new Key.From(name), DedicatedPortLinksTest.PORT)
        );
        return slice.response(
            line, headers.copy().add("Host", DedicatedPortLinksTest.HOST), body
        ).get(30, TimeUnit.SECONDS);
    }

    /**
     * Bearer token of alice.
     *
     * @return Authorization header
     */
    private Authorization.Bearer bearer() {
        return new Authorization.Bearer(this.tokens.generate(new AuthUser("alice", "test")));
    }

    /**
     * Answer a path of the upstream with a body.
     *
     * @param path Path
     * @param type Content type
     * @param body Body
     */
    private void serve(final String path, final String type, final String body) {
        this.upstream.createContext(
            path,
            exchange -> {
                final byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", type);
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
                exchange.close();
            }
        );
    }

    /**
     * Answer a path of the upstream with 204 and headers.
     *
     * @param path Path
     * @param headers Response headers
     */
    private void serve(final String path, final Map<String, String> headers) {
        this.upstream.createContext(
            path,
            exchange -> {
                headers.forEach((key, value) -> exchange.getResponseHeaders().add(key, value));
                exchange.sendResponseHeaders(204, -1);
                exchange.close();
            }
        );
    }

    /**
     * URL of the upstream.
     *
     * @return URL
     */
    private String upstreamUrl() {
        return String.format("http://127.0.0.1:%d", this.upstream.getAddress().getPort());
    }

    /**
     * Body of a response.
     *
     * @param rsp Response
     * @return Body
     * @throws Exception On error
     */
    private static String body(final Response rsp) throws Exception {
        MatcherAssert.assertThat(
            "the repository answers",
            rsp.status().code(),
            Matchers.lessThan(300)
        );
        return new String(
            rsp.body().asBytesFuture().get(30, TimeUnit.SECONDS), StandardCharsets.UTF_8
        );
    }

    /**
     * Repositories of one config.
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
