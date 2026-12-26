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
package com.auto1.pantera.settings;

import com.amihaiemil.eoyaml.Yaml;
import com.amihaiemil.eoyaml.YamlMapping;
import com.auto1.pantera.api.v1.AuthHandler;
import com.auto1.pantera.auth.AuthFromDb;
import com.auto1.pantera.auth.JwtTokens;
import com.auto1.pantera.auth.failedlogins.FailedLogins;
import com.auto1.pantera.auth.failedlogins.InMemoryFailedLoginStore;
import com.auto1.pantera.db.DbManager;
import com.auto1.pantera.db.PostgreSQLTestConfig;
import com.auto1.pantera.http.auth.Authentication;
import com.auto1.pantera.security.policy.Policy;
import com.auto1.pantera.settings.policy.FailedLoginsConfig;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpServer;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.client.HttpResponse;
import io.vertx.ext.web.client.WebClient;
import io.vertx.ext.web.handler.BodyHandler;
import io.vertx.junit5.VertxExtension;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * With a database the {@code env} credentials provider signs nobody in: the
 * credential chain Pantera builds refuses the env credentials, the token
 * endpoint issues no token for them, with no database user of that name
 * and with one that has no password. Without a database they sign in.
 *
 * @since 2.2.21
 */
@Testcontainers
@ExtendWith(VertxExtension.class)
final class EnvProviderWithDatabaseTest {

    @Container
    static final PostgreSQLContainer<?> PG = PostgreSQLTestConfig.createContainer();

    /**
     * Environment of the env provider.
     */
    private static final Map<String, String> ENV = Map.of(
        "PANTERA_USER_NAME", "env-admin", "PANTERA_USER_PASS", "Env-Secret-123!"
    );

    private static HikariDataSource source;

    private FailedLogins logins;

    private HttpServer server;

    private WebClient client;

    @BeforeAll
    static void migrate() {
        final HikariConfig cfg = new HikariConfig();
        cfg.setJdbcUrl(PG.getJdbcUrl());
        cfg.setUsername(PG.getUsername());
        cfg.setPassword(PG.getPassword());
        cfg.setMaximumPoolSize(3);
        source = new HikariDataSource(cfg);
        DbManager.migrate(source);
    }

    @AfterAll
    static void close() {
        source.close();
    }

    @BeforeEach
    void setUp() throws Exception {
        try (var conn = source.getConnection()) {
            conn.createStatement().execute("DELETE FROM user_roles");
            conn.createStatement().execute("DELETE FROM users");
        }
        this.logins = new FailedLogins(
            new InMemoryFailedLoginStore(),
            () -> new FailedLoginsConfig(0, 1, 60, 3, 0, 0, false)
        );
    }

    @AfterEach
    void tearDown() throws Exception {
        if (this.client != null) {
            this.client.close();
            this.server.close().toCompletionStage().toCompletableFuture()
                .get(30, TimeUnit.SECONDS);
        }
    }

    @Test
    void envCredentialsAreRefusedWithoutADatabaseUser() {
        MatcherAssert.assertThat(
            "no user of that name in the database",
            this.chain(true).user("env-admin", "Env-Secret-123!").isPresent(),
            new IsEqual<>(false)
        );
    }

    @Test
    void envCredentialsAreRefusedWithAPasswordlessDatabaseUser() throws Exception {
        for (final String hash : new String[] {null, ""}) {
            try (var conn = source.getConnection()) {
                conn.createStatement().execute("DELETE FROM users");
            }
            try (var conn = source.getConnection();
                var ps = conn.prepareStatement(
                    "INSERT INTO users (username, password_hash, auth_provider, enabled) "
                        + "VALUES ('env-admin', ?, 'local', true)"
                )) {
                ps.setString(1, hash);
                ps.executeUpdate();
            }
            final Authentication chain = this.chain(true);
            MatcherAssert.assertThat(
                String.format("a database user with the hash '%s'", hash),
                chain.user("env-admin", "Env-Secret-123!").isPresent(),
                new IsEqual<>(false)
            );
            MatcherAssert.assertThat(
                "and no password at all signs it in",
                chain.user("env-admin", "").isPresent(), new IsEqual<>(false)
            );
        }
    }

    @Test
    void tokenEndpointIssuesNoTokenForTheEnvCredentials(final Vertx vertx) throws Exception {
        for (final boolean row : new boolean[] {false, true}) {
            try (var conn = source.getConnection()) {
                conn.createStatement().execute("DELETE FROM users");
                if (row) {
                    conn.createStatement().execute(
                        "INSERT INTO users (username, password_hash, auth_provider, enabled) "
                            + "VALUES ('env-admin', '', 'local', true)"
                    );
                }
            }
            this.serve(vertx, this.chain(true));
            final HttpResponse<Buffer> rsp = this.client
                .post(this.server.actualPort(), "127.0.0.1", "/api/v1/auth/token")
                .putHeader("Content-Type", "application/json")
                .sendJsonObject(
                    new JsonObject().put("name", "env-admin").put("pass", "Env-Secret-123!")
                ).toCompletionStage().toCompletableFuture().get(30, TimeUnit.SECONDS);
            MatcherAssert.assertThat(
                String.format("401 (database row: %s)", row),
                rsp.statusCode(), new IsEqual<>(401)
            );
            MatcherAssert.assertThat(
                "no token", rsp.bodyAsJsonObject().containsKey("token"), new IsEqual<>(false)
            );
            this.tearDown();
        }
    }

    @Test
    void envCredentialsSignInWithoutADatabase() {
        MatcherAssert.assertThat(
            "the env user signs in",
            this.chain(false).user("env-admin", "Env-Secret-123!").isPresent(),
            new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "with its own password only",
            this.chain(false).user("env-admin", "wrong").isPresent(), new IsEqual<>(false)
        );
    }

    /**
     * The credential chain of {@code credentials: [env]}.
     * @param database Whether a database is configured
     * @return The chain
     */
    private Authentication chain(final boolean database) {
        final YamlMapping meta;
        try {
            meta = Yaml.createYamlInput("credentials:\n  - type: env\n").readYamlMapping();
        } catch (final java.io.IOException err) {
            throw new IllegalStateException(err);
        }
        return YamlSettings.withProviders(
            database ? new AuthFromDb(source) : (name, pass) -> java.util.Optional.empty(),
            meta, database ? source : null, null, this.logins,
            EnvProviderWithDatabaseTest.ENV
        );
    }

    private void serve(final Vertx vertx, final Authentication auth) throws Exception {
        final KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048);
        final KeyPair pair = gen.generateKeyPair();
        final AuthHandler handler = new AuthHandler(
            new JwtTokens(
                (RSAPrivateKey) pair.getPrivate(), (RSAPublicKey) pair.getPublic(),
                null, null, null
            ),
            auth, null, Policy.FREE, null, null, null, this.logins
        );
        final Router router = Router.router(vertx);
        router.route().handler(BodyHandler.create());
        handler.register(router);
        this.server = vertx.createHttpServer().requestHandler(router).listen(0, "127.0.0.1")
            .toCompletionStage().toCompletableFuture().get(30, TimeUnit.SECONDS);
        this.client = WebClient.create(vertx);
    }
}
