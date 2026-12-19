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

import com.amihaiemil.eoyaml.Yaml;
import com.auto1.pantera.api.v1.admin.AdminDiagnostics;
import com.auto1.pantera.auth.DbRevocationBlocklist;
import com.auto1.pantera.auth.JwtTokens;
import com.auto1.pantera.cooldown.impl.NoopCooldownService;
import com.auto1.pantera.cooldown.metadata.NoopCooldownMetadataService;
import com.auto1.pantera.db.DbManager;
import com.auto1.pantera.db.PostgreSQLTestConfig;
import com.auto1.pantera.db.dao.AuthSettingsDao;
import com.auto1.pantera.db.dao.RevocationDao;
import com.auto1.pantera.db.dao.UserTokenDao;
import com.auto1.pantera.db.migration.YamlToDbMigrator;
import com.auto1.pantera.scheduling.QuartzService;
import com.auto1.pantera.security.policy.CachedDbPolicy;
import com.auto1.pantera.settings.YamlSettings;
import com.auto1.pantera.test.vertxmain.TestVertxMainBuilder;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * The first-login password change, end to end: the bootstrap administrator of
 * a fresh install signs in to the management API of a server with a
 * database, which refuses everything but the change itself until the
 * password is changed. The server is wired as {@code VertxMain} wires it: the
 * settings of {@code pantera.yml} with the database, the token check with
 * the revocation list and the enabled flag of the policy, and the API
 * verticle.
 *
 * @since 2.2.21
 */
@Testcontainers
final class PasswordChangeRequiredIT {

    /**
     * Database.
     */
    @Container
    static final PostgreSQLContainer<?> PG = PostgreSQLTestConfig.createContainer();

    /**
     * The code of the refusal.
     */
    private static final String REFUSED = "PASSWORD_CHANGE_REQUIRED";

    /**
     * New password of the bootstrap administrator.
     */
    private static final String ADMIN_PASS = "Admin-Changed-2026!";

    /**
     * Password of the user an administrator creates.
     */
    private static final String CAROL_PASS = "Carol-Secret-2026!";

    /**
     * How long the poll waits for a flag set in the database: the cache reads
     * it again on a request made ten seconds after the last read, and the
     * poll keeps making requests; the rest is margin for a loaded build
     * machine. A bound for the poll, not a latency assertion.
     */
    private static final Duration FLAG_SEEN = Duration.ofSeconds(60L);

    /**
     * Connection pool of the test.
     */
    private static HikariDataSource source;

    /**
     * Home of the server: the generated bootstrap password is written here.
     */
    @TempDir
    Path dir;

    /**
     * Vert.x of the API.
     */
    private Vertx vertx;

    /**
     * Settings of the server.
     */
    private YamlSettings settings;

    /**
     * Port of the API.
     */
    private int port;

    /**
     * Password the bootstrap gave the administrator.
     */
    private String bootstrap;

    /**
     * Client of the test.
     */
    private final HttpClient http = HttpClient.newHttpClient();

    @BeforeAll
    static void migrate() {
        PasswordChangeRequiredIT.source = PasswordChangeRequiredIT.pool();
        DbManager.migrate(PasswordChangeRequiredIT.source);
    }

    @AfterAll
    static void close() {
        if (PasswordChangeRequiredIT.source != null) {
            PasswordChangeRequiredIT.source.close();
        }
    }

    @BeforeEach
    void start() throws Exception {
        try (Connection conn = PasswordChangeRequiredIT.source.getConnection();
            Statement stmt = conn.createStatement()) {
            stmt.execute("DELETE FROM user_tokens");
            stmt.execute("DELETE FROM revocation_blocklist");
            stmt.execute("DELETE FROM user_roles");
            stmt.execute("DELETE FROM users");
            stmt.execute("DELETE FROM roles");
            stmt.execute("DELETE FROM settings");
            stmt.execute("DELETE FROM auth_providers");
            stmt.execute("DELETE FROM login_failures");
        }
        // The first start of a fresh install: no administrator yet, and no
        // PANTERA_BOOTSTRAP_ADMIN_PASSWORD, so the password is generated and
        // written to <pantera.home>/bootstrap-admin-password.
        final String home = System.getProperty("pantera.home");
        System.setProperty("pantera.home", this.dir.toString());
        try {
            new YamlToDbMigrator(
                PasswordChangeRequiredIT.source,
                this.dir.resolve("security"), this.dir.resolve("repo")
            ).migrate();
        } finally {
            if (home == null) {
                System.clearProperty("pantera.home");
            } else {
                System.setProperty("pantera.home", home);
            }
        }
        this.bootstrap = Files.readString(this.dir.resolve("bootstrap-admin-password")).strip();
        // The server's own pool, as VertxMain shares one: the settings close
        // it when they are closed.
        final HikariDataSource server = PasswordChangeRequiredIT.pool();
        this.settings = new YamlSettings(
            Yaml.createYamlInput(
                String.join(
                    "\n",
                    "meta:",
                    "  storage:",
                    "    type: fs",
                    "    path: " + this.dir.resolve("repo"),
                    "  credentials:",
                    "    - type: local",
                    "  policy:",
                    "    type: local",
                    "    storage:",
                    "      type: fs",
                    "      path: " + this.dir.resolve("security")
                )
            ).readYamlMapping(),
            this.dir, new QuartzService(), Optional.of(server)
        );
        final KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048);
        final KeyPair keys = gen.generateKeyPair();
        final JwtTokens tokens = new JwtTokens(
            (RSAPrivateKey) keys.getPrivate(), (RSAPublicKey) keys.getPublic(),
            new UserTokenDao(server),
            new AuthSettingsDao(server),
            new DbRevocationBlocklist(new RevocationDao(server)),
            ((CachedDbPolicy) this.settings.authz().policy())::isEnabled
        );
        final AsyncApiVerticle api = new AsyncApiVerticle(
            this.settings, TestVertxMainBuilder.freePort(), null, server, tokens,
            NoopCooldownService.INSTANCE, NoopCooldownMetadataService.INSTANCE,
            new AdminDiagnostics(), new StorageMetaCache()
        );
        this.vertx = Vertx.vertx();
        this.vertx.deployVerticle(api).toCompletionStage().toCompletableFuture()
            .get(1L, TimeUnit.MINUTES);
        final long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(1L);
        while (api.actualPort() < 0 && System.nanoTime() < deadline) {
            TimeUnit.MILLISECONDS.sleep(50L);
        }
        this.port = api.actualPort();
    }

    @AfterEach
    void stop() throws Exception {
        if (this.vertx != null) {
            this.vertx.close().toCompletionStage().toCompletableFuture()
                .get(1L, TimeUnit.MINUTES);
        }
        if (this.settings != null) {
            this.settings.close();
        }
    }

    @Test
    void bootstrapAdminChangesThePasswordBeforeUsingTheApi() throws Exception {
        final JsonObject session = this.signIn("admin", this.bootstrap);
        final String token = session.getString("token");
        final JsonObject alice = new JsonObject()
            .put("type", "plain").put("pass", "Alice-Secret-2026!");
        final HttpResponse<String> refused = this.call("PUT", "/api/v1/users/alice", token, alice);
        MatcherAssert.assertThat(
            "a flagged administrator cannot create a user",
            refused.statusCode(), new IsEqual<>(403)
        );
        MatcherAssert.assertThat(
            "the refusal says the password must be changed",
            PasswordChangeRequiredIT.code(refused), new IsEqual<>(PasswordChangeRequiredIT.REFUSED)
        );
        MatcherAssert.assertThat(
            "nor read the repositories",
            PasswordChangeRequiredIT.code(this.call("GET", "/api/v1/repositories", token, null)),
            new IsEqual<>(PasswordChangeRequiredIT.REFUSED)
        );
        // Dot segments are sent as they are (java.net.http does not resolve
        // them) and resolved by the router: the filter judges the route the
        // router serves, not the text of the request line.
        MatcherAssert.assertThat(
            "nor reach them through a dot segment after an allowed route",
            PasswordChangeRequiredIT.code(
                this.call("GET", "/api/v1/auth/me/../../repositories", token, null)
            ),
            new IsEqual<>(PasswordChangeRequiredIT.REFUSED)
        );
        MatcherAssert.assertThat(
            "a dot segment that leads to an allowed route reaches it",
            this.call("GET", "/api/v1/repositories/../auth/me", token, null).statusCode(),
            new IsEqual<>(200)
        );
        final HttpResponse<String> own = this.call("GET", "/api/v1/auth/me", token, null);
        MatcherAssert.assertThat(
            "the UI still learns who signed in", own.statusCode(), new IsEqual<>(200)
        );
        MatcherAssert.assertThat(
            "and that the password must be changed",
            new JsonObject(own.body()).getBoolean("must_change_password"), new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "the session can still be refreshed",
            this.call(
                "POST", "/api/v1/auth/refresh", session.getString("refresh_token"), null
            ).statusCode(),
            new IsEqual<>(200)
        );
        MatcherAssert.assertThat(
            "the administrator changes the own password",
            this.call(
                "POST", "/api/v1/users/admin/password", token,
                new JsonObject().put("old_pass", this.bootstrap)
                    .put("new_pass", PasswordChangeRequiredIT.ADMIN_PASS)
            ).statusCode(),
            new IsEqual<>(200)
        );
        MatcherAssert.assertThat(
            "the change ends the sessions of before it, as every password change does",
            this.call("GET", "/api/v1/auth/me", token, null).statusCode(),
            new IsEqual<>(401)
        );
        final String fresh = this.signIn("admin", PasswordChangeRequiredIT.ADMIN_PASS)
            .getString("token");
        MatcherAssert.assertThat(
            "signed in with the new password, the administrator creates the user",
            this.call("PUT", "/api/v1/users/alice", fresh, alice).statusCode(),
            new IsEqual<>(201)
        );
        MatcherAssert.assertThat(
            "and the password no longer has to be changed",
            new JsonObject(this.call("GET", "/api/v1/auth/me", fresh, null).body())
                .getBoolean("must_change_password"),
            new IsEqual<>(false)
        );
    }

    @Test
    void apiTokenOfAFlaggedUserIsRefusedUntilThePasswordIsChanged() throws Exception {
        final String admin = this.changedAdmin();
        MatcherAssert.assertThat(
            "the administrator creates carol",
            this.call(
                "PUT", "/api/v1/users/carol", admin,
                new JsonObject().put("type", "plain").put("pass", PasswordChangeRequiredIT.CAROL_PASS)
            ).statusCode(),
            new IsEqual<>(201)
        );
        final String key = this.apiToken(PasswordChangeRequiredIT.CAROL_PASS);
        MatcherAssert.assertThat(
            "carol's API token works",
            this.call("GET", "/api/v1/auth/tokens", key, null).statusCode(),
            new IsEqual<>(200)
        );
        try (Connection conn = PasswordChangeRequiredIT.source.getConnection();
            PreparedStatement stmt = conn.prepareStatement(
                "UPDATE users SET must_change_password = TRUE WHERE username = ?"
            )) {
            stmt.setString(1, "carol");
            stmt.executeUpdate();
        }
        MatcherAssert.assertThat(
            "the API token of a flagged user is refused once the server reads the flag",
            this.refusedWithin(key), new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "it reads the own user",
            new JsonObject(this.call("GET", "/api/v1/auth/me", key, null).body())
                .getBoolean("must_change_password"),
            new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "it cannot change the password of another user",
            PasswordChangeRequiredIT.code(
                this.call(
                    "POST", "/api/v1/users/admin/password", key,
                    new JsonObject().put("new_pass", "Someone-Else-2026!")
                )
            ),
            new IsEqual<>(PasswordChangeRequiredIT.REFUSED)
        );
        MatcherAssert.assertThat(
            "it changes the own password",
            this.call(
                "POST", "/api/v1/users/carol/password", key,
                new JsonObject().put("old_pass", PasswordChangeRequiredIT.CAROL_PASS)
                    .put("new_pass", "Carol-Changed-2026!")
            ).statusCode(),
            new IsEqual<>(200)
        );
        MatcherAssert.assertThat(
            "the change revokes the API tokens of before it, as every password change does",
            this.call("GET", "/api/v1/auth/tokens", key, null).statusCode(),
            new IsEqual<>(401)
        );
        MatcherAssert.assertThat(
            "an API token carol makes after the change is accepted",
            this.call(
                "GET", "/api/v1/auth/tokens", this.apiToken("Carol-Changed-2026!"), null
            ).statusCode(),
            new IsEqual<>(200)
        );
    }

    /**
     * The bootstrap administrator after the password change.
     * @return Session token of the administrator
     * @throws Exception On a failed request
     */
    private String changedAdmin() throws Exception {
        final String first = this.signIn("admin", this.bootstrap).getString("token");
        final HttpResponse<String> changed = this.call(
            "POST", "/api/v1/users/admin/password", first,
            new JsonObject().put("old_pass", this.bootstrap)
                .put("new_pass", PasswordChangeRequiredIT.ADMIN_PASS)
        );
        if (changed.statusCode() != 200) {
            throw new IllegalStateException("Password change answered " + changed.statusCode());
        }
        return this.signIn("admin", PasswordChangeRequiredIT.ADMIN_PASS).getString("token");
    }

    /**
     * An API token of carol, made with a session of hers.
     * @param pass Carol's password
     * @return API token
     * @throws Exception On a failed request
     */
    private String apiToken(final String pass) throws Exception {
        final HttpResponse<String> made = this.call(
            "POST", "/api/v1/auth/token/generate",
            this.signIn("carol", pass).getString("token"),
            new JsonObject().put("expiry_days", 1).put("label", "ci")
        );
        if (made.statusCode() != 200) {
            throw new IllegalStateException("Token generation answered " + made.statusCode());
        }
        return new JsonObject(made.body()).getString("token");
    }

    /**
     * Whether the API refuses the token for the password change within
     * {@link #FLAG_SEEN}.
     * @param token Token
     * @return True once refused so
     * @throws Exception On a failed request
     */
    private boolean refusedWithin(final String token) throws Exception {
        final long deadline = System.nanoTime() + PasswordChangeRequiredIT.FLAG_SEEN.toNanos();
        boolean refused = false;
        while (!refused && System.nanoTime() < deadline) {
            refused = PasswordChangeRequiredIT.REFUSED.equals(
                PasswordChangeRequiredIT.code(this.call("GET", "/api/v1/auth/tokens", token, null))
            );
            if (!refused) {
                TimeUnit.MILLISECONDS.sleep(500L);
            }
        }
        return refused;
    }

    /**
     * Sign in.
     * @param name User name
     * @param pass Password
     * @return Answer of the token endpoint
     * @throws Exception On a failed request
     */
    private JsonObject signIn(final String name, final String pass) throws Exception {
        final HttpResponse<String> res = this.call(
            "POST", "/api/v1/auth/token", null,
            new JsonObject().put("name", name).put("pass", pass)
        );
        if (res.statusCode() != 200) {
            throw new IllegalStateException(
                "Sign-in of " + name + " answered " + res.statusCode() + ": " + res.body()
            );
        }
        return new JsonObject(res.body());
    }

    /**
     * Send a request to the API.
     * @param method Method
     * @param path Path
     * @param token Bearer token, or null for none
     * @param body JSON body, or null for none
     * @return Response
     * @throws Exception On a failed request
     */
    private HttpResponse<String> call(final String method, final String path,
        final String token, final JsonObject body) throws Exception {
        final HttpRequest.Builder req = HttpRequest.newBuilder(
            URI.create("http://127.0.0.1:" + this.port + path)
        ).timeout(Duration.ofSeconds(30L));
        if (token != null) {
            req.header("Authorization", "Bearer " + token);
        }
        if (body == null) {
            req.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            req.header("Content-Type", "application/json")
                .method(method, HttpRequest.BodyPublishers.ofString(body.encode()));
        }
        return this.http.send(req.build(), HttpResponse.BodyHandlers.ofString());
    }

    /**
     * A connection pool on the database.
     * @return Pool
     */
    private static HikariDataSource pool() {
        final HikariConfig cfg = new HikariConfig();
        cfg.setJdbcUrl(PasswordChangeRequiredIT.PG.getJdbcUrl());
        cfg.setUsername(PasswordChangeRequiredIT.PG.getUsername());
        cfg.setPassword(PasswordChangeRequiredIT.PG.getPassword());
        cfg.setMaximumPoolSize(8);
        return new HikariDataSource(cfg);
    }

    /**
     * The error code of an answer.
     * @param res Response
     * @return Its {@code error}, or the status when the body is not an error
     */
    private static String code(final HttpResponse<String> res) {
        String code;
        try {
            code = new JsonObject(res.body()).getString("error", String.valueOf(res.statusCode()));
        } catch (final io.vertx.core.json.DecodeException ex) {
            code = String.valueOf(res.statusCode());
        }
        return code;
    }
}
