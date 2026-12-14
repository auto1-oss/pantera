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
package com.auto1.pantera.db.migration;

import com.amihaiemil.eoyaml.Yaml;
import com.auto1.pantera.db.DbManager;
import com.auto1.pantera.db.PostgreSQLTestConfig;
import com.auto1.pantera.http.auth.LoginSource;
import com.auto1.pantera.http.auth.PasswordCheck;
import com.auto1.pantera.scheduling.QuartzService;
import com.auto1.pantera.settings.YamlSettings;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Optional;
import org.apache.commons.codec.digest.DigestUtils;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mindrot.jbcrypt.BCrypt;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * A user of {@code security/users} signs in after {@link YamlToDbMigrator}
 * imported it into the database: through the sign-in chain that
 * {@link YamlSettings} builds for a server with a database, called the way
 * the token endpoint calls it ({@link PasswordCheck}), where
 * {@link com.auto1.pantera.auth.AuthFromDb} checks the stored hash.
 */
@Testcontainers
final class YamlUserSignInIT {

    /**
     * Database.
     */
    @Container
    static final PostgreSQLContainer<?> PG = PostgreSQLTestConfig.createContainer();

    /**
     * Where the logins come from: the token endpoint of the REST API.
     */
    private static final LoginSource API = new LoginSource("192.0.2.10", "curl/8", "api");

    /**
     * Connection pool of the test itself.
     */
    private static HikariDataSource source;

    /**
     * Directory with {@code security/} and {@code repo/}.
     */
    @TempDir
    Path dir;

    /**
     * Settings of the server, once a test signs in.
     */
    private YamlSettings settings;

    @BeforeAll
    static void migrate() {
        YamlUserSignInIT.source = YamlUserSignInIT.pool();
        DbManager.migrate(YamlUserSignInIT.source);
    }

    @AfterAll
    static void close() {
        if (YamlUserSignInIT.source != null) {
            YamlUserSignInIT.source.close();
        }
    }

    @BeforeEach
    void clean() throws SQLException {
        try (Connection conn = YamlUserSignInIT.source.getConnection();
            Statement stmt = conn.createStatement()) {
            stmt.execute("DELETE FROM user_roles");
            stmt.execute("DELETE FROM users");
            stmt.execute("DELETE FROM roles");
            stmt.execute("DELETE FROM settings");
            stmt.execute("DELETE FROM auth_providers");
            stmt.execute("DELETE FROM login_failures");
        }
    }

    @AfterEach
    void stop() {
        if (this.settings != null) {
            this.settings.close();
        }
    }

    @Test
    void plainUserSignsInAfterTheImport() throws Exception {
        this.user("alice", "type: plain", "pass: Alice-Secret-1");
        this.importUsers();
        MatcherAssert.assertThat(
            this.signsIn("alice", "Alice-Secret-1"), new IsEqual<>(true)
        );
    }

    @Test
    void plainPasswordIsStoredAsOneBcryptHash() throws Exception {
        this.user("alice", "type: plain", "pass: Alice-Secret-1");
        this.importUsers();
        MatcherAssert.assertThat(
            BCrypt.checkpw("Alice-Secret-1", YamlUserSignInIT.stored("alice")),
            new IsEqual<>(true)
        );
    }

    @Test
    void sha256UserSignsInWithThePasswordAfterTheImport() throws Exception {
        final String digest = DigestUtils.sha256Hex("Bob-Secret-1");
        this.user("bob", "type: sha256", "pass: " + digest);
        this.importUsers();
        MatcherAssert.assertThat(
            "the password whose digest the file holds signs in",
            this.signsIn("bob", "Bob-Secret-1"), new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "the digest itself is no password",
            this.signsIn("bob", digest), new IsEqual<>(false)
        );
    }

    /**
     * Write a user file.
     * @param name User name
     * @param lines Lines of the file
     * @throws IOException On a write error
     */
    private void user(final String name, final String... lines) throws IOException {
        final Path users = this.dir.resolve("security").resolve("users");
        Files.createDirectories(users);
        Files.writeString(users.resolve(name + ".yaml"), String.join("\n", lines));
    }

    /**
     * Start as a server with a database starts: the import runs.
     */
    private void importUsers() {
        new YamlToDbMigrator(
            YamlUserSignInIT.source, this.dir.resolve("security"), this.dir.resolve("repo")
        ).migrate();
    }

    /**
     * Sign in through the chain of the server's settings.
     * @param name User name
     * @param pass Password
     * @return Whether the chain accepted the login
     * @throws IOException On a settings error
     */
    private boolean signsIn(final String name, final String pass) throws IOException {
        if (this.settings == null) {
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
                this.dir, new QuartzService(), Optional.of(YamlUserSignInIT.pool())
            );
        }
        return new PasswordCheck(this.settings.authz().authentication(), YamlUserSignInIT.API)
            .now(name, pass).user().isPresent();
    }

    /**
     * The stored password hash of a user.
     * @param name User name
     * @return Stored hash
     * @throws SQLException On a database error
     */
    private static String stored(final String name) throws SQLException {
        try (Connection conn = YamlUserSignInIT.source.getConnection();
            PreparedStatement stmt = conn.prepareStatement(
                "SELECT password_hash FROM users WHERE username = ?"
            )) {
            stmt.setString(1, name);
            try (ResultSet rows = stmt.executeQuery()) {
                if (!rows.next()) {
                    throw new IllegalStateException("No user " + name);
                }
                return rows.getString(1);
            }
        }
    }

    /**
     * A new connection pool to the database. The settings of a server
     * close theirs.
     * @return Pool
     */
    private static HikariDataSource pool() {
        final HikariConfig cfg = new HikariConfig();
        cfg.setJdbcUrl(YamlUserSignInIT.PG.getJdbcUrl());
        cfg.setUsername(YamlUserSignInIT.PG.getUsername());
        cfg.setPassword(YamlUserSignInIT.PG.getPassword());
        cfg.setMaximumPoolSize(4);
        return new HikariDataSource(cfg);
    }
}
