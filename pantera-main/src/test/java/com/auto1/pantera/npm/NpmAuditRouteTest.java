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
package com.auto1.pantera.npm;

import com.amihaiemil.eoyaml.Yaml;
import com.amihaiemil.eoyaml.YamlMappingBuilder;
import com.auto1.pantera.RepositorySlices;
import com.auto1.pantera.asto.Content;
import com.auto1.pantera.asto.Key;
import com.auto1.pantera.asto.memory.InMemoryStorage;
import com.auto1.pantera.auth.JwtTokens;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.auth.AuthUser;
import com.auto1.pantera.http.headers.Authorization;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqMethod;
import com.auto1.pantera.npm.http.audit.AuditBodyCapSlice;
import com.auto1.pantera.security.policy.PolicyByUsername;
import com.auto1.pantera.settings.StorageByAlias;
import com.auto1.pantera.settings.repo.RepoConfig;
import com.auto1.pantera.settings.repo.Repositories;
import com.auto1.pantera.test.TestSettings;
import com.auto1.pantera.test.TestStoragesCache;
import com.sun.net.httpserver.HttpServer;
import io.reactivex.Flowable;
import java.io.StringReader;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.json.Json;
import javax.json.JsonReader;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.reactivestreams.Subscriber;

/**
 * {@code npm audit} on an npm proxy and an npm group, through the real
 * {@link RepositorySlices} wiring and a real token service: an audit needs what a read
 * of the repository needs. The token {@code npm login} issues to a user who may read
 * the repository audits it, and the audit reaches the upstream with its body; the
 * token of a user who may not read it gets 403; credentials that do not authenticate
 * get 401; without credentials, only a repository with {@code anonymous_read} serves
 * it. A body over the audit cap (16 MiB) gets 413, unread when it is declared, cut
 * off at the cap when it is streamed. In every refusal the upstream is never asked.
 *
 * @since 2.2.21
 */
final class NpmAuditRouteTest {

    /**
     * Path of the bulk advisory request below a repository.
     */
    private static final String AUDIT = "/-/npm/v1/security/advisories/bulk";

    /**
     * Audit body, as {@code npm audit} sends it.
     */
    private static final String BODY = "{\"lodash\":[\"4.17.20\"],\"minimist\":[\"1.2.5\"]}";

    /**
     * The answer to an audit body over the cap.
     */
    private static final String TOO_LARGE = "{\"error\":\"audit request body is too large\"}";

    /**
     * Password of the test users.
     */
    private static final String PASSWORD = "audit-test-password";

    /**
     * What the upstream was asked: method, path and body of each request.
     */
    private final List<String> asked = new CopyOnWriteArrayList<>();

    /**
     * Fake upstream registry.
     */
    private HttpServer upstream;

    /**
     * Token service.
     */
    private JwtTokens tokens;

    @BeforeEach
    void init() throws Exception {
        final KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048);
        final KeyPair keys = gen.generateKeyPair();
        this.tokens = new JwtTokens(
            (RSAPrivateKey) keys.getPrivate(), (RSAPublicKey) keys.getPublic(),
            null, null, null
        );
        this.upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        this.upstream.createContext(
            "/",
            exchange -> {
                this.asked.add(
                    String.join(
                        " ",
                        exchange.getRequestMethod(),
                        exchange.getRequestURI().getPath(),
                        new String(
                            exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8
                        )
                    )
                );
                final byte[] answer = "{}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, answer.length);
                exchange.getResponseBody().write(answer);
                exchange.close();
            }
        );
        this.upstream.start();
    }

    @AfterEach
    void stop() {
        this.upstream.stop(0);
    }

    @Test
    void credentialsThatDoNotAuthenticateGet401(@TempDir final Path dir) throws Exception {
        final RepositorySlices slices = this.slices(dir, false);
        for (final String repo : List.of("npm-proxy", "npm-group")) {
            for (final String credentials : List.of("Basic Zm9vOmJhcg==", "Bearer not-a-token")) {
                MatcherAssert.assertThat(
                    String.format("%s: %s is refused", repo, credentials),
                    NpmAuditRouteTest.audit(
                        slices, repo, Headers.from(Authorization.NAME, credentials)
                    ).status().code(),
                    new IsEqual<>(401)
                );
            }
        }
        MatcherAssert.assertThat(
            "the upstream was never asked", this.asked, new IsEqual<>(List.of())
        );
    }

    @Test
    void npmLoginTokenAuditsThroughTheUpstream(@TempDir final Path dir) throws Exception {
        final RepositorySlices slices = this.slices(dir, false);
        for (final String repo : List.of("npm-proxy", "npm-group")) {
            final String token = NpmAuditRouteTest.login(slices, repo, "alice");
            final Response response = NpmAuditRouteTest.audit(
                slices, repo, Headers.from(new Authorization.Bearer(token))
            );
            MatcherAssert.assertThat(
                String.format("%s: the npm token of a reader audits", repo),
                response.status().code(), new IsEqual<>(200)
            );
            response.body().asString();
        }
        MatcherAssert.assertThat(
            "the upstream received each audit with its body, the group's through its member",
            this.asked,
            new IsEqual<>(
                List.of(
                    NpmAuditRouteTest.forwarded(), NpmAuditRouteTest.forwarded()
                )
            )
        );
    }

    @Test
    void passwordOfAReaderAuditsThroughTheUpstream(@TempDir final Path dir) throws Exception {
        final RepositorySlices slices = this.slices(dir, false);
        for (final String repo : List.of("npm-proxy", "npm-group")) {
            final Response response = NpmAuditRouteTest.audit(
                slices, repo,
                Headers.from(new Authorization.Basic("alice", NpmAuditRouteTest.PASSWORD))
            );
            MatcherAssert.assertThat(
                String.format("%s: Basic credentials of a reader audit", repo),
                response.status().code(), new IsEqual<>(200)
            );
            response.body().asString();
        }
        MatcherAssert.assertThat(
            "the upstream received both audits",
            this.asked,
            new IsEqual<>(
                List.of(
                    NpmAuditRouteTest.forwarded(), NpmAuditRouteTest.forwarded()
                )
            )
        );
    }

    @Test
    void npmLoginTokenOfANonReaderIsForbidden(@TempDir final Path dir) throws Exception {
        final RepositorySlices slices = this.slices(dir, false);
        for (final String repo : List.of("npm-proxy", "npm-group")) {
            MatcherAssert.assertThat(
                String.format("%s: a user who may not read the repository may not audit", repo),
                NpmAuditRouteTest.audit(
                    slices, repo,
                    Headers.from(
                        new Authorization.Bearer(NpmAuditRouteTest.login(slices, repo, "bob"))
                    )
                ).status().code(),
                new IsEqual<>(403)
            );
        }
        MatcherAssert.assertThat(
            "the upstream was never asked", this.asked, new IsEqual<>(List.of())
        );
    }

    @Test
    void anonymousAuditOfAReadableRepositoryReachesTheUpstream(@TempDir final Path dir)
        throws Exception {
        final RepositorySlices slices = this.slices(dir, true);
        for (final String repo : List.of("npm-proxy", "npm-group")) {
            final Response response = NpmAuditRouteTest.audit(slices, repo, Headers.EMPTY.copy());
            MatcherAssert.assertThat(
                String.format("%s: anonymous_read serves the audit", repo),
                response.status().code(), new IsEqual<>(200)
            );
            response.body().asString();
        }
        MatcherAssert.assertThat(
            "the upstream received both audits",
            this.asked,
            new IsEqual<>(
                List.of(
                    NpmAuditRouteTest.forwarded(), NpmAuditRouteTest.forwarded()
                )
            )
        );
    }

    @Test
    void declaredBodyOverTheCapIsRefusedUnread(@TempDir final Path dir) throws Exception {
        final RepositorySlices slices = this.slices(dir, false);
        for (final String repo : List.of("npm-proxy", "npm-group")) {
            final AtomicBoolean subscribed = new AtomicBoolean();
            final Response response = NpmAuditRouteTest.audit(
                slices, repo, NpmAuditRouteTest.reader(),
                new Content() {
                    @Override
                    public Optional<Long> size() {
                        return Optional.of(AuditBodyCapSlice.DEFAULT_MAX_BODY_BYTES + 1L);
                    }

                    @Override
                    public void subscribe(final Subscriber<? super ByteBuffer> subscriber) {
                        subscribed.set(true);
                        Flowable.just(
                            ByteBuffer.wrap(NpmAuditRouteTest.BODY.getBytes(StandardCharsets.UTF_8))
                        ).subscribe(subscriber);
                    }
                }
            );
            MatcherAssert.assertThat(
                String.format("%s: a declared body over the cap is answered 413", repo),
                response.status().code(), new IsEqual<>(413)
            );
            MatcherAssert.assertThat(
                String.format("%s: the answer says why", repo),
                response.body().asString(), new IsEqual<>(NpmAuditRouteTest.TOO_LARGE)
            );
            MatcherAssert.assertThat(
                String.format("%s: the body is not read", repo),
                subscribed.get(), new IsEqual<>(false)
            );
        }
        MatcherAssert.assertThat(
            "the upstream was never asked", this.asked, new IsEqual<>(List.of())
        );
    }

    @Test
    void streamedBodyOverTheCapIsCutOff(@TempDir final Path dir) throws Exception {
        final RepositorySlices slices = this.slices(dir, false);
        final int chunks = 512;
        for (final String repo : List.of("npm-proxy", "npm-group")) {
            final AtomicInteger pulled = new AtomicInteger();
            final Response response = NpmAuditRouteTest.audit(
                slices, repo, NpmAuditRouteTest.reader(),
                new Content.From(
                    Flowable.range(0, chunks).map(
                        idx -> {
                            pulled.incrementAndGet();
                            return ByteBuffer.wrap(new byte[64 * 1024]);
                        }
                    )
                )
            );
            MatcherAssert.assertThat(
                String.format("%s: a streamed body over the cap is answered 413", repo),
                response.status().code(), new IsEqual<>(413)
            );
            MatcherAssert.assertThat(
                String.format("%s: the answer says why", repo),
                response.body().asString(), new IsEqual<>(NpmAuditRouteTest.TOO_LARGE)
            );
            MatcherAssert.assertThat(
                String.format("%s: the body is cancelled at the cap, not read to its end", repo),
                pulled.get(), new IsEqual<>(257)
            );
        }
        MatcherAssert.assertThat(
            "the upstream was never asked", this.asked, new IsEqual<>(List.of())
        );
    }

    /**
     * Credentials of a user who may read the repositories.
     * @return Headers
     */
    private static Headers reader() {
        return Headers.from(new Authorization.Basic("alice", NpmAuditRouteTest.PASSWORD));
    }

    /**
     * What the upstream receives for one audit.
     * @return Method, path and body
     */
    private static String forwarded() {
        return String.join(" ", "POST", NpmAuditRouteTest.AUDIT, NpmAuditRouteTest.BODY);
    }

    /**
     * Send an audit.
     * @param slices Slices
     * @param repo Repository
     * @param headers Request headers
     * @return Response
     * @throws Exception On error
     */
    private static Response audit(
        final RepositorySlices slices, final String repo, final Headers headers
    ) throws Exception {
        return NpmAuditRouteTest.audit(
            slices, repo, headers,
            new Content.From(NpmAuditRouteTest.BODY.getBytes(StandardCharsets.UTF_8))
        );
    }

    /**
     * Send an audit with a body.
     * @param slices Slices
     * @param repo Repository
     * @param headers Request headers
     * @param body Request body
     * @return Response
     * @throws Exception On error
     */
    private static Response audit(
        final RepositorySlices slices, final String repo, final Headers headers,
        final Content body
    ) throws Exception {
        return slices.slice(new Key.From(repo), 8080).response(
            new RequestLine(RqMethod.POST, "/" + repo + NpmAuditRouteTest.AUDIT),
            headers.add("Content-Type", "application/json"),
            body
        ).get(30, TimeUnit.SECONDS);
    }

    /**
     * Log in as {@code npm login} does and take the token it issues.
     * @param slices Slices
     * @param repo Repository
     * @param user User name
     * @return Token
     * @throws Exception On error
     */
    private static String login(
        final RepositorySlices slices, final String repo, final String user
    ) throws Exception {
        final Response response = slices.slice(new Key.From(repo), 8080).response(
            new RequestLine(
                RqMethod.PUT, String.format("/%s/-/user/org.couchdb.user:%s", repo, user)
            ),
            Headers.EMPTY.copy().add("Content-Type", "application/json"),
            new Content.From(
                Json.createObjectBuilder()
                    .add("_id", "org.couchdb.user:" + user)
                    .add("name", user)
                    .add("password", NpmAuditRouteTest.PASSWORD)
                    .add("type", "user")
                    .add("roles", Json.createArrayBuilder())
                    .build().toString()
                    .getBytes(StandardCharsets.UTF_8)
            )
        ).get(30, TimeUnit.SECONDS);
        try (JsonReader reader = Json.createReader(new StringReader(response.body().asString()))) {
            return reader.readObject().getString("token");
        }
    }

    /**
     * Slices over an npm proxy of the fake upstream and an npm group of it. Alice may
     * read them; Bob signs in but may not.
     * @param dir Storage dir
     * @param readable Whether both repositories allow anonymous reads
     * @return Repository slices
     */
    private RepositorySlices slices(final Path dir, final boolean readable) {
        return new RepositorySlices(
            new TestSettings(
                new InMemoryStorage(), Yaml.createYamlMappingBuilder().build(),
                new PolicyByUsername("alice"),
                (name, password) -> {
                    final Optional<AuthUser> user;
                    if (NpmAuditRouteTest.PASSWORD.equals(password)
                        && List.of("alice", "bob").contains(name)) {
                        user = Optional.of(new AuthUser(name, "test"));
                    } else {
                        user = Optional.empty();
                    }
                    return user;
                }
            ),
            new Repos(
                List.of(
                    NpmAuditRouteTest.repo(
                        "npm-proxy",
                        NpmAuditRouteTest.flag(
                            Yaml.createYamlMappingBuilder()
                                .add("type", "npm-proxy")
                                .add(
                                    "storage",
                                    Yaml.createYamlMappingBuilder()
                                        .add("type", "fs")
                                        .add("path", dir.resolve("proxy").toString())
                                        .build()
                                )
                                .add(
                                    "remotes",
                                    Yaml.createYamlSequenceBuilder().add(
                                        Yaml.createYamlMappingBuilder().add(
                                            "url",
                                            "http://127.0.0.1:"
                                                + this.upstream.getAddress().getPort()
                                        ).build()
                                    ).build()
                                ),
                            readable
                        )
                    ),
                    NpmAuditRouteTest.repo(
                        "npm-group",
                        NpmAuditRouteTest.flag(
                            Yaml.createYamlMappingBuilder()
                                .add("type", "npm-group")
                                .add(
                                    "members",
                                    Yaml.createYamlSequenceBuilder().add("npm-proxy").build()
                                ),
                            readable
                        )
                    )
                )
            ),
            this.tokens
        );
    }

    /**
     * Repo YAML with {@code anonymous_read} when readable.
     * @param repo Repo YAML
     * @param readable Whether anonymous reads are allowed
     * @return Builder
     */
    private static YamlMappingBuilder flag(final YamlMappingBuilder repo, final boolean readable) {
        final YamlMappingBuilder res;
        if (readable) {
            res = repo.add("anonymous_read", "true");
        } else {
            res = repo;
        }
        return res;
    }

    /**
     * Repo config.
     * @param name Name
     * @param repo Repo YAML
     * @return Config
     */
    private static RepoConfig repo(final String name, final YamlMappingBuilder repo) {
        return RepoConfig.from(
            Yaml.createYamlMappingBuilder().add("repo", repo.build()).build(),
            new StorageByAlias(Yaml.createYamlMappingBuilder().build()),
            new Key.From(name),
            new TestStoragesCache(),
            false
        );
    }

    /**
     * Fixed set of repositories.
     *
     * @since 2.2.21
     */
    private static final class Repos implements Repositories {

        /**
         * Configs.
         */
        private final List<RepoConfig> cfgs;

        /**
         * Ctor.
         * @param cfgs Configs
         */
        Repos(final List<RepoConfig> cfgs) {
            this.cfgs = cfgs;
        }

        @Override
        public Optional<RepoConfig> config(final String name) {
            return this.cfgs.stream().filter(cfg -> cfg.name().equals(name)).findFirst();
        }

        @Override
        public Collection<RepoConfig> configs() {
            return this.cfgs;
        }
    }
}
