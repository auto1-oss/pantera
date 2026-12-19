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
package com.auto1.pantera.api.v1;

import com.auth0.jwt.JWT;
import com.auth0.jwt.algorithms.Algorithm;
import com.auto1.pantera.asto.Storage;
import com.auto1.pantera.asto.memory.InMemoryStorage;
import com.auto1.pantera.auth.JwtTokens;
import com.auto1.pantera.cooldown.impl.NoopCooldownService;
import com.auto1.pantera.db.DbManager;
import com.auto1.pantera.db.PostgreSQLTestConfig;
import com.auto1.pantera.http.auth.AuthUser;
import com.auto1.pantera.http.auth.Authentication;
import com.auto1.pantera.index.ArtifactIndex;
import com.auto1.pantera.security.policy.Policy;
import com.auto1.pantera.settings.PanteraSecurity;
import com.auto1.pantera.test.TestPanteraCaches;
import com.auto1.pantera.test.TestSettings;
import com.auto1.pantera.test.vertxmain.TestVertxMainBuilder;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.client.HttpRequest;
import io.vertx.ext.web.client.HttpResponse;
import io.vertx.ext.web.client.WebClient;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.ExtendWith;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Test base for AsyncApiVerticle integration tests.
 */
@ExtendWith(VertxExtension.class)
@Testcontainers
public class AsyncApiTestBase {

    @Container
    static final PostgreSQLContainer<?> PG = PostgreSQLTestConfig.createContainer();

    private static HikariDataSource sharedDs;

    /**
     * Per-request timeout, in seconds. This is a hang-detector, NOT a latency
     * assertion (CLAUDE.md): these Vert.x API tests share one server + rate
     * limiter + pool across a class and run under a {@code -T8} reactor where
     * a request that normally completes in well under a second can be starved
     * far longer by sibling JVMs. Set generously (~30x the idle latency) so
     * contention slowness is never a false failure, while a genuinely hung
     * request still fails deterministically. Bumped from 5s after
     * {@code SearchHandlerTest}/{@code AuthHandlerTest} flaked with
     * {@code TimeoutException} under load.
     */
    static final long TEST_TIMEOUT = Duration.ofSeconds(30).toSeconds();

    /**
     * Service host.
     */
    static final String HOST = "127.0.0.1";

    /**
     * RS256 test token, generated dynamically in setUp.
     */
    static String TEST_TOKEN;

    /**
     * Attempts to start the verticle on a fresh port.
     */
    private static final int BIND_ATTEMPTS = 5;

    /**
     * Server port.
     */
    private int port;

    @BeforeAll
    static void initDb() {
        // API fixtures create fs repositories under /tmp and the JVM temp dir;
        // approve those roots for the FsStorageRootPolicy (2.2.9), whose
        // production default is the documented /var/pantera/data only.
        System.setProperty(
            com.auto1.pantera.settings.repo.FsStorageRootPolicy.PROPERTY,
            "/tmp" + java.io.File.pathSeparator + System.getProperty("java.io.tmpdir")
        );
        final HikariConfig cfg = new HikariConfig();
        cfg.setJdbcUrl(PG.getJdbcUrl());
        cfg.setUsername(PG.getUsername());
        cfg.setPassword(PG.getPassword());
        cfg.setMaximumPoolSize(4);
        cfg.setMinimumIdle(1);
        sharedDs = new HikariDataSource(cfg);
        DbManager.migrate(sharedDs);
    }

    @AfterAll
    static void closeDb() {
        if (sharedDs != null) {
            sharedDs.close();
        }
    }

    /**
     * Expose the shared Testcontainers-backed DataSource so subclasses
     * can instantiate DAOs (e.g. AuthSettingsDao) in individual tests
     * that need to mutate DB state (auth settings flags, etc.).
     */
    protected static DataSource sharedDs() {
        return sharedDs;
    }

    @BeforeEach
    final void setUp(final Vertx vertx, final VertxTestContext ctx) throws Exception {
        final Storage storage = new InMemoryStorage();
        final PanteraSecurity security = new PanteraSecurity() {
            @Override
            public Authentication authentication() {
                return (name, pswd) -> Optional.of(new AuthUser("pantera", "test"));
            }

            @Override
            public Policy<?> policy() {
                return AsyncApiTestBase.this.testPolicy();
            }

            @Override
            public Optional<Storage> policyStorage() {
                return Optional.of(storage);
            }
        };
        // Generate RS256 key pair for tests
        final KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048);
        final KeyPair kp = gen.generateKeyPair();
        final RSAPrivateKey privateKey = (RSAPrivateKey) kp.getPrivate();
        final RSAPublicKey publicKey = (RSAPublicKey) kp.getPublic();
        final Algorithm algorithm = Algorithm.RSA256(publicKey, privateKey);
        // Generate a valid RS256 test token
        TEST_TOKEN = JWT.create()
            .withSubject("pantera")
            .withClaim("context", "test")
            .withClaim("type", "access")
            .withJWTId(UUID.randomUUID().toString())
            .withIssuedAt(Instant.now())
            .withExpiresAt(Instant.now().plusSeconds(3600))
            .sign(algorithm);
        // JwtTokens needs RS256 keys — no DB, no settings, no blocklist for tests
        final JwtTokens jwtTokens = new JwtTokens(
            privateKey, publicKey, null, null, null
        );
        // The verticle listens on the wildcard address. A port the operating system
        // picks for a wildcard bind with address reuse can be one that another
        // program listens on at 127.0.0.1, which then answers the requests of the
        // test. So the port comes from a probe without address reuse, and a lost
        // race (the verticle logs the failed bind and never reports a port) is
        // answered with a fresh port.
        AsyncApiVerticle verticle = null;
        for (int attempt = 1; verticle == null; attempt++) {
            // AsyncApiVerticle still takes a JWTAuth parameter for backward compat,
            // but since 2.1.0 it's dead code (RS256 path via jwtTokens is mandatory).
            // The real server passes null here — mirror that to stay honest.
            final AsyncApiVerticle candidate = new AsyncApiVerticle(
                new TestPanteraCaches(),
                storage,
                TestVertxMainBuilder.freePort(),
                security,
                Optional.empty(),
                null,
                Optional.empty(),
                NoopCooldownService.INSTANCE,
                com.auto1.pantera.cooldown.metadata.NoopCooldownMetadataService.INSTANCE,
                new TestSettings(),
                this.testIndex(),
                sharedDs,
                jwtTokens
            );
            final String id = vertx.deployVerticle(candidate)
                .toCompletionStage().toCompletableFuture().get(TEST_TIMEOUT, TimeUnit.SECONDS);
            if (this.waitForActualPort(candidate, attempt < AsyncApiTestBase.BIND_ATTEMPTS)) {
                verticle = candidate;
            } else {
                vertx.undeploy(id).toCompletionStage().toCompletableFuture()
                    .get(TEST_TIMEOUT, TimeUnit.SECONDS);
            }
        }
        this.port = verticle.actualPort();
        ctx.completeNow();
    }

    /**
     * Get test server port.
     * @return The port int value
     */
    final int port() {
        return this.port;
    }

    /**
     * Security policy applied to the deployed verticle for this test class.
     * Defaults to {@link Policy#FREE} (implies every permission) — override
     * to exercise authorization-denial paths (e.g. a per-repo write check)
     * without standing up a full DB-backed roles/users fixture.
     * @return Policy used by {@code PanteraSecurity.policy()}
     */
    protected Policy<?> testPolicy() {
        return Policy.FREE;
    }

    /**
     * Search index backing the deployed verticle for this test class.
     * Defaults to {@link ArtifactIndex#NOP} (search always empty) so
     * existing subclasses that only exercise non-search endpoints are
     * unaffected — override to exercise search-response content against a
     * real, seeded index (e.g. a {@code DbArtifactIndex} bound to
     * {@link #sharedDs()}).
     * @return Artifact index used to construct the verticle
     */
    protected ArtifactIndex testIndex() {
        return ArtifactIndex.NOP;
    }

    /**
     * Perform HTTP request with test token.
     * @param vertx Vertx instance
     * @param ctx Test context
     * @param method HTTP method
     * @param path Request path
     * @param assertion Response assertion
     * @throws Exception On error
     */
    final void request(final Vertx vertx, final VertxTestContext ctx,
        final HttpMethod method, final String path,
        final Consumer<HttpResponse<Buffer>> assertion) throws Exception {
        this.request(vertx, ctx, method, path, null, assertion);
    }

    /**
     * Perform HTTP request with test token and body.
     * @param vertx Vertx instance
     * @param ctx Test context
     * @param method HTTP method
     * @param path Request path
     * @param body Request body (nullable)
     * @param assertion Response assertion
     * @throws Exception On error
     */
    final void request(final Vertx vertx, final VertxTestContext ctx,
        final HttpMethod method, final String path, final JsonObject body,
        final Consumer<HttpResponse<Buffer>> assertion) throws Exception {
        this.request(vertx, ctx, method, path, body, TEST_TOKEN, assertion);
    }

    /**
     * Perform HTTP request with specified token and body.
     * @param vertx Vertx instance
     * @param ctx Test context
     * @param method HTTP method
     * @param path Request path
     * @param body Request body (nullable)
     * @param token JWT token (nullable for no auth)
     * @param assertion Response assertion
     * @throws Exception On error
     */
    final void request(final Vertx vertx, final VertxTestContext ctx,
        final HttpMethod method, final String path, final JsonObject body,
        final String token,
        final Consumer<HttpResponse<Buffer>> assertion) throws Exception {
        this.request(vertx, ctx, method, path, body, token, TEST_TIMEOUT, assertion);
    }

    /**
     * Perform HTTP request with specified token, body and an explicit await
     * timeout. Use this overload (rather than bumping {@link #TEST_TIMEOUT}
     * for every subclass) when a specific test is known to exercise a
     * request path with extra blocking work — e.g. a handler that reads
     * {@code auth_settings} via synchronous JDBC directly on the Vert.x
     * event loop — that can occasionally run long under a contended shared
     * Testcontainers Postgres (`-T8` reactor load). A generous, explicit
     * bound here is a pure hang-guard: it costs nothing when the request is
     * fast (the common case) and only matters when the runner is loaded.
     * @param vertx Vertx instance
     * @param ctx Test context
     * @param method HTTP method
     * @param path Request path
     * @param body Request body (nullable)
     * @param token JWT token (nullable for no auth)
     * @param timeoutSeconds Seconds to await the response before failing
     * @param assertion Response assertion
     * @throws Exception On error
     * @checkstyle ParameterNumberCheck (5 lines)
     */
    final void request(final Vertx vertx, final VertxTestContext ctx,
        final HttpMethod method, final String path, final JsonObject body,
        final String token, final long timeoutSeconds,
        final Consumer<HttpResponse<Buffer>> assertion) throws Exception {
        final HttpRequest<Buffer> req = WebClient.create(vertx)
            .request(method, this.port, HOST, path);
        if (token != null) {
            req.bearerTokenAuthentication(token);
        }
        final var future = body != null ? req.sendJsonObject(body) : req.send();
        future.onSuccess(res -> {
                assertion.accept(res);
                ctx.completeNow();
            })
            .onFailure(ctx::failNow)
            .toCompletionStage().toCompletableFuture()
            .get(timeoutSeconds, TimeUnit.SECONDS);
    }

    /**
     * Waits until the verticle has started listening and the actual port is known.
     * @param verticle The deployed AsyncApiVerticle instance
     * @param retry Whether the caller starts another verticle when this one did not listen
     * @return True when it listens, false when it did not within the wait and a retry follows
     */
    private boolean waitForActualPort(final AsyncApiVerticle verticle, final boolean retry) {
        final long deadline = System.currentTimeMillis()
            + (retry ? Duration.ofSeconds(10) : Duration.ofMinutes(1)).toMillis();
        while (verticle.actualPort() < 0 && System.currentTimeMillis() < deadline) {
            try {
                TimeUnit.MILLISECONDS.sleep(50);
            } catch (final InterruptedException err) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        if (verticle.actualPort() < 0 && !retry) {
            Assertions.fail("AsyncApiVerticle did not start listening within timeout");
        }
        return verticle.actualPort() >= 0;
    }

}
