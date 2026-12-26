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
import com.auto1.pantera.http.log.AnswerReason;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqMethod;
import com.auto1.pantera.npm.http.audit.AuditBodyCapSlice;
import com.auto1.pantera.security.perms.AdapterBasicPermission;
import com.auto1.pantera.security.perms.EmptyPermissions;
import com.auto1.pantera.security.perms.FreePermissions;
import com.auto1.pantera.security.policy.Policy;
import com.auto1.pantera.settings.StorageByAlias;
import com.auto1.pantera.settings.policy.RequestLimitsSettingsLoader;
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
import java.security.PermissionCollection;
import java.security.Permissions;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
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
 * {@code npm audit} on an npm proxy, an npm group and a hosted npm repository, through
 * the real {@link RepositorySlices} wiring and a real token service: an audit needs what
 * a read of the repository needs. The token {@code npm login} issues to a user who may
 * read the repository audits it, and the audit reaches the upstream with its body (a
 * hosted repository answers its empty report); the token of a user who may not read it
 * gets 403; credentials that do not authenticate get 401; without credentials, only a
 * repository with {@code anonymous_read} serves it. A body over the audit cap (16 MiB
 * by default) gets 413, unread when it is declared, cut off at the cap when it is
 * streamed. In every refusal the upstream is never asked. A group audit reaches each
 * member as a read of it: a member the user may not read is left out. Only the proxy
 * members have advisories, so they decide: when no proxy member answers and one
 * refuses, the group relays the refusal; when every proxy member finds the body too
 * large, the group answers 413; and when every proxy member fails, 502. A hosted
 * member's empty report never makes the audit read as clean. A group's
 * {@code anonymous_read} opens its private members to the audit.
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
     * What the fake upstream answers to an audit.
     */
    private static final String ADVISORIES =
        "{\"lodash\":[{\"id\":1097,\"severity\":\"high\",\"vulnerable_versions\":\"<4.17.21\"}]}";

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
     * Fake upstream registry that fails every request.
     */
    private HttpServer down;

    /**
     * Requests the failing upstream was asked.
     */
    private final AtomicInteger failed = new AtomicInteger();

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
                final byte[] answer =
                    NpmAuditRouteTest.ADVISORIES.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, answer.length);
                exchange.getResponseBody().write(answer);
                exchange.close();
            }
        );
        this.upstream.start();
        this.down = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        this.down.createContext(
            "/",
            exchange -> {
                this.failed.incrementAndGet();
                exchange.getRequestBody().readAllBytes();
                exchange.sendResponseHeaders(500, -1);
                exchange.close();
            }
        );
        this.down.start();
    }

    @AfterEach
    void stop() {
        this.upstream.stop(0);
        this.down.stop(0);
    }

    @Test
    void credentialsThatDoNotAuthenticateGet401(@TempDir final Path dir) throws Exception {
        final RepositorySlices slices = this.slices(dir, false);
        for (final String repo : List.of("npm-proxy", "npm-group", "npm")) {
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
        for (final String repo : List.of("npm-proxy", "npm-group", "npm")) {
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
    void hostedAuditNeedsReadAccess(@TempDir final Path dir) throws Exception {
        final RepositorySlices slices = this.slices(dir, false);
        MatcherAssert.assertThat(
            "the password of a user who may not read the hosted repository does not audit it",
            NpmAuditRouteTest.audit(
                slices, "npm",
                Headers.from(new Authorization.Basic("bob", NpmAuditRouteTest.PASSWORD))
            ).status().code(),
            new IsEqual<>(403)
        );
        final List<Headers> readers = List.of(
            NpmAuditRouteTest.reader(),
            Headers.from(new Authorization.Bearer(NpmAuditRouteTest.login(slices, "npm", "alice")))
        );
        for (final Headers credentials : readers) {
            final Response response = NpmAuditRouteTest.audit(slices, "npm", credentials);
            MatcherAssert.assertThat(
                "a reader audits the hosted repository",
                response.status().code(), new IsEqual<>(200)
            );
            MatcherAssert.assertThat(
                "with its empty report",
                response.body().asString(), new IsEqual<>("{}")
            );
        }
    }

    @Test
    void anonymousHostedAuditNeedsAnonymousRead(@TempDir final Path dir) throws Exception {
        MatcherAssert.assertThat(
            "a hosted repository without anonymous_read asks for credentials",
            NpmAuditRouteTest.audit(
                this.slices(dir.resolve("private"), false), "npm", Headers.EMPTY.copy()
            ).status().code(),
            new IsEqual<>(401)
        );
        final Response response = NpmAuditRouteTest.audit(
            this.slices(dir.resolve("readable"), true), "npm", Headers.EMPTY.copy()
        );
        MatcherAssert.assertThat(
            "anonymous_read serves the audit of a hosted repository",
            response.status().code(), new IsEqual<>(200)
        );
        MatcherAssert.assertThat(
            "with its empty report", response.body().asString(), new IsEqual<>("{}")
        );
    }

    @Test
    void declaredBodyOverTheCapIsRefusedUnread(@TempDir final Path dir) throws Exception {
        final RepositorySlices slices = this.slices(dir, false);
        final long cap = NpmAuditRouteTest.cap();
        for (final String repo : List.of("npm-proxy", "npm-group")) {
            final AtomicBoolean subscribed = new AtomicBoolean();
            final Response response = NpmAuditRouteTest.audit(
                slices, repo, NpmAuditRouteTest.reader(),
                new Content() {
                    @Override
                    public Optional<Long> size() {
                        return Optional.of(cap + 1L);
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
        final int chunk = 64 * 1024;
        final long cap = NpmAuditRouteTest.cap();
        final int chunks = (int) (cap / chunk) + 2;
        for (final String repo : List.of("npm-proxy", "npm-group")) {
            final AtomicInteger pulled = new AtomicInteger();
            final Response response = NpmAuditRouteTest.audit(
                slices, repo, NpmAuditRouteTest.reader(),
                new Content.From(
                    Flowable.range(0, chunks).map(
                        idx -> {
                            pulled.incrementAndGet();
                            return ByteBuffer.wrap(new byte[chunk]);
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
                pulled.get(), new IsEqual<>((int) (cap / chunk) + 1)
            );
        }
        MatcherAssert.assertThat(
            "the upstream was never asked", this.asked, new IsEqual<>(List.of())
        );
    }

    @Test
    void groupLeavesOutAMemberTheUserMayNotRead(@TempDir final Path dir) throws Exception {
        final Response response = NpmAuditRouteTest.audit(
            this.slices(dir, Set.of()), "npm-group-2",
            Headers.from(new Authorization.Basic("carol", NpmAuditRouteTest.PASSWORD))
        );
        MatcherAssert.assertThat(
            "a reader of the group and one of its members audits",
            response.status().code(), new IsEqual<>(200)
        );
        MatcherAssert.assertThat(
            "with the advisories of the member she may read",
            response.body().asString(), new IsEqual<>(NpmAuditRouteTest.ADVISORIES)
        );
        MatcherAssert.assertThat(
            "only that member asked the upstream",
            this.asked, new IsEqual<>(List.of(NpmAuditRouteTest.forwarded()))
        );
    }

    @Test
    void groupRelaysTheRefusalOfEveryMember(@TempDir final Path dir) throws Exception {
        final RepositorySlices slices = this.slices(dir, Set.of());
        for (final String repo : List.of("npm-group", "npm-group-2")) {
            MatcherAssert.assertThat(
                String.format("%s: a reader of the group but of none of its members", repo),
                NpmAuditRouteTest.audit(
                    slices, repo,
                    Headers.from(new Authorization.Basic("dave", NpmAuditRouteTest.PASSWORD))
                ).status().code(),
                new IsEqual<>(403)
            );
        }
        MatcherAssert.assertThat(
            "the upstream was never asked", this.asked, new IsEqual<>(List.of())
        );
    }

    @Test
    void anonymousGroupAuditReachesItsPrivateMember(@TempDir final Path dir) throws Exception {
        final RepositorySlices slices = this.slices(dir, Set.of("npm-group"));
        final Response response = NpmAuditRouteTest.audit(slices, "npm-group", Headers.EMPTY.copy());
        MatcherAssert.assertThat(
            "the group's anonymous_read serves the audit",
            response.status().code(), new IsEqual<>(200)
        );
        MatcherAssert.assertThat(
            "with the advisories of its private member",
            response.body().asString(), new IsEqual<>(NpmAuditRouteTest.ADVISORIES)
        );
        MatcherAssert.assertThat(
            "the private member itself still refuses an anonymous audit",
            NpmAuditRouteTest.audit(slices, "npm-proxy", Headers.EMPTY.copy()).status().code(),
            new IsEqual<>(401)
        );
        MatcherAssert.assertThat(
            "the upstream was asked through the group's member",
            this.asked, new IsEqual<>(List.of(NpmAuditRouteTest.forwarded()))
        );
    }

    @Test
    void groupOfAHostedAndAProxyRelaysTheRefusalOfTheProxy(@TempDir final Path dir)
        throws Exception {
        final Response response = NpmAuditRouteTest.audit(
            this.slices(dir, Set.of()), "npm-mixed",
            Headers.from(new Authorization.Basic("erin", NpmAuditRouteTest.PASSWORD))
        );
        MatcherAssert.assertThat(
            "a reader of the group and its hosted member, not of its proxy, is refused",
            response.status().code(), new IsEqual<>(403)
        );
        MatcherAssert.assertThat(
            "not with an empty report", response.body().asString(), new IsEqual<>("")
        );
        MatcherAssert.assertThat(
            "the upstream was never asked", this.asked, new IsEqual<>(List.of())
        );
    }

    @Test
    void groupOfAHostedAndAProxyReportsTheAdvisoriesOfTheProxy(@TempDir final Path dir)
        throws Exception {
        final Response response = NpmAuditRouteTest.audit(
            this.slices(dir, Set.of()), "npm-mixed", NpmAuditRouteTest.reader()
        );
        MatcherAssert.assertThat(
            "a reader of every member audits", response.status().code(), new IsEqual<>(200)
        );
        MatcherAssert.assertThat(
            "with the advisories of the proxy",
            response.body().asString(), new IsEqual<>(NpmAuditRouteTest.ADVISORIES)
        );
        MatcherAssert.assertThat(
            "the proxy asked the upstream",
            this.asked, new IsEqual<>(List.of(NpmAuditRouteTest.forwarded()))
        );
    }

    @Test
    void groupAnswers413WhenEveryProxyMemberFindsTheBodyTooLarge(@TempDir final Path dir)
        throws Exception {
        final Response response = NpmAuditRouteTest.audit(
            this.slices(dir, Set.of()), "npm-mixed-small", NpmAuditRouteTest.reader()
        );
        MatcherAssert.assertThat(
            "the body passes the content-length-max of the only proxy member",
            response.status().code(), new IsEqual<>(413)
        );
        MatcherAssert.assertThat(
            "the answer says why",
            response.body().asString(), new IsEqual<>(NpmAuditRouteTest.TOO_LARGE)
        );
        MatcherAssert.assertThat(
            "the upstream was never asked", this.asked, new IsEqual<>(List.of())
        );
    }

    @Test
    void groupWhoseProxyMemberFailsAnswers502(@TempDir final Path dir) throws Exception {
        final Response response = NpmAuditRouteTest.audit(
            this.slices(dir, Set.of()), "npm-mixed-down", NpmAuditRouteTest.reader()
        );
        MatcherAssert.assertThat(
            "the only proxy member failed: 502, not the hosted member's empty report",
            response.status().code(), new IsEqual<>(502)
        );
        MatcherAssert.assertThat(
            "the answer says why",
            response.body().asString(),
            new IsEqual<>("{\"error\":\"no member of the group could run the audit\"}")
        );
        MatcherAssert.assertThat(
            "the access record says why",
            new AnswerReason(response).token(), new IsEqual<>(Optional.of("audit_members_failed"))
        );
        MatcherAssert.assertThat(
            "the failing upstream was asked",
            this.failed.get() > 0, new IsEqual<>(true)
        );
    }

    /**
     * The audit cap in force for the test repositories, which set no
     * {@code content-length-max}.
     * @return Cap, in bytes
     */
    private static long cap() {
        return AuditBodyCapSlice.cap(
            AuditBodyCapSlice.configured(), Optional.empty(),
            RequestLimitsSettingsLoader.maxRequestBodyBytes()
        ).getAsLong();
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
     * Slices over two npm proxies of the fake upstream, {@code npm-proxy} and
     * {@code npm-proxy-2}, a group {@code npm-group} of the first and a group
     * {@code npm-group-2} of both; a hosted {@code npm}, a group {@code npm-mixed} of it
     * and {@code npm-proxy}, and a group {@code npm-mixed-small} of it and
     * {@code npm-proxy-small}, a proxy whose {@code content-length-max} is below any
     * audit body; and a group {@code npm-mixed-down} of {@code npm} and
     * {@code npm-proxy-down}, a proxy of an upstream that fails every request. Alice may
     * read them all; Bob signs in but may read none; Carol may read both groups and
     * {@code npm-proxy-2}; Dave may read both groups but neither proxy; Erin may read
     * {@code npm-mixed} and {@code npm} only.
     * @param dir Storage dir
     * @param readable Whether the proxies, {@code npm-group}, {@code npm-group-2} and
     *  the hosted {@code npm} allow anonymous reads
     * @return Repository slices
     */
    private RepositorySlices slices(final Path dir, final boolean readable) {
        final Set<String> anonymous;
        if (readable) {
            anonymous = Set.of("npm-proxy", "npm-proxy-2", "npm-group", "npm-group-2", "npm");
        } else {
            anonymous = Set.of();
        }
        return this.slices(dir, anonymous);
    }

    /**
     * Slices as {@link #slices(Path, boolean)} describes.
     * @param dir Storage dir
     * @param anonymous Repositories that allow anonymous reads
     * @return Repository slices
     */
    private RepositorySlices slices(final Path dir, final Set<String> anonymous) {
        final Policy<PermissionCollection> policy = user -> {
            final PermissionCollection perms;
            if ("alice".equals(user.name())) {
                perms = new FreePermissions();
            } else if ("carol".equals(user.name())) {
                perms = NpmAuditRouteTest.readers("npm-group", "npm-group-2", "npm-proxy-2");
            } else if ("dave".equals(user.name())) {
                perms = NpmAuditRouteTest.readers("npm-group", "npm-group-2");
            } else if ("erin".equals(user.name())) {
                perms = NpmAuditRouteTest.readers("npm-mixed", "npm");
            } else {
                perms = EmptyPermissions.INSTANCE;
            }
            return perms;
        };
        return new RepositorySlices(
            new TestSettings(
                new InMemoryStorage(), Yaml.createYamlMappingBuilder().build(),
                policy,
                (name, password) -> {
                    final Optional<AuthUser> user;
                    if (NpmAuditRouteTest.PASSWORD.equals(password)
                        && List.of("alice", "bob", "carol", "dave", "erin").contains(name)) {
                        user = Optional.of(new AuthUser(name, "test"));
                    } else {
                        user = Optional.empty();
                    }
                    return user;
                }
            ),
            new Repos(
                List.of(
                    this.proxy(dir, "npm-proxy", anonymous),
                    this.proxy(dir, "npm-proxy-2", anonymous),
                    NpmAuditRouteTest.group("npm-group", List.of("npm-proxy"), anonymous),
                    NpmAuditRouteTest.group(
                        "npm-group-2", List.of("npm-proxy", "npm-proxy-2"), anonymous
                    ),
                    NpmAuditRouteTest.hosted(dir, "npm", anonymous),
                    NpmAuditRouteTest.repo(
                        "npm-proxy-small",
                        this.proxyYaml(dir, "npm-proxy-small").add("content-length-max", "10")
                    ),
                    NpmAuditRouteTest.group("npm-mixed", List.of("npm", "npm-proxy"), anonymous),
                    NpmAuditRouteTest.group(
                        "npm-mixed-small", List.of("npm", "npm-proxy-small"), anonymous
                    ),
                    NpmAuditRouteTest.repo(
                        "npm-proxy-down",
                        this.proxyYaml(dir, "npm-proxy-down", this.down)
                    ),
                    NpmAuditRouteTest.group(
                        "npm-mixed-down", List.of("npm", "npm-proxy-down"), anonymous
                    )
                )
            ),
            this.tokens
        );
    }

    /**
     * An npm proxy of the fake upstream.
     * @param dir Storage dir
     * @param name Repository name
     * @param anonymous Repositories that allow anonymous reads
     * @return Config
     */
    private RepoConfig proxy(final Path dir, final String name, final Set<String> anonymous) {
        return NpmAuditRouteTest.repo(
            name,
            NpmAuditRouteTest.flag(this.proxyYaml(dir, name), anonymous.contains(name))
        );
    }

    /**
     * YAML of an npm proxy of the fake upstream.
     * @param dir Storage dir
     * @param name Repository name
     * @return Builder
     */
    private YamlMappingBuilder proxyYaml(final Path dir, final String name) {
        return this.proxyYaml(dir, name, this.upstream);
    }

    /**
     * YAML of an npm proxy of an upstream.
     * @param dir Storage dir
     * @param name Repository name
     * @param remote Upstream
     * @return Builder
     */
    private YamlMappingBuilder proxyYaml(
        final Path dir, final String name, final HttpServer remote
    ) {
        return Yaml.createYamlMappingBuilder()
            .add("type", "npm-proxy")
            .add(
                "storage",
                Yaml.createYamlMappingBuilder()
                    .add("type", "fs")
                    .add("path", dir.resolve(name).toString())
                    .build()
            )
            .add(
                "remotes",
                Yaml.createYamlSequenceBuilder().add(
                    Yaml.createYamlMappingBuilder().add(
                        "url",
                        "http://127.0.0.1:" + remote.getAddress().getPort()
                    ).build()
                ).build()
            );
    }

    /**
     * A hosted npm repository.
     * @param dir Storage dir
     * @param name Repository name
     * @param anonymous Repositories that allow anonymous reads
     * @return Config
     */
    private static RepoConfig hosted(
        final Path dir, final String name, final Set<String> anonymous
    ) {
        return NpmAuditRouteTest.repo(
            name,
            NpmAuditRouteTest.flag(
                Yaml.createYamlMappingBuilder()
                    .add("type", "npm")
                    .add(
                        "storage",
                        Yaml.createYamlMappingBuilder()
                            .add("type", "fs")
                            .add("path", dir.resolve(name).toString())
                            .build()
                    ),
                anonymous.contains(name)
            )
        );
    }

    /**
     * An npm group.
     * @param name Repository name
     * @param members Member names
     * @param anonymous Repositories that allow anonymous reads
     * @return Config
     */
    private static RepoConfig group(
        final String name, final List<String> members, final Set<String> anonymous
    ) {
        var seq = Yaml.createYamlSequenceBuilder();
        for (final String member : members) {
            seq = seq.add(member);
        }
        return NpmAuditRouteTest.repo(
            name,
            NpmAuditRouteTest.flag(
                Yaml.createYamlMappingBuilder()
                    .add("type", "npm-group")
                    .add("members", seq.build()),
                anonymous.contains(name)
            )
        );
    }

    /**
     * Read permission on repositories.
     * @param repos Repository names
     * @return Permissions
     */
    private static PermissionCollection readers(final String... repos) {
        final Permissions perms = new Permissions();
        for (final String repo : repos) {
            perms.add(new AdapterBasicPermission(repo, "read"));
        }
        return perms;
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
