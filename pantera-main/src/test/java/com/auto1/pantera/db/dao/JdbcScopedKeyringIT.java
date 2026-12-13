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
package com.auto1.pantera.db.dao;

import com.auto1.pantera.db.DbManager;
import com.auto1.pantera.db.PostgreSQLTestConfig;
import com.auto1.pantera.security.pgp.JdbcKeyringStore;
import com.auto1.pantera.security.pgp.ScopedKeyring;
import com.auto1.pantera.security.pgp.ScopedKeyringContract;
import com.auto1.pantera.security.pgp.TestPgpKeys;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * {@link JdbcScopedKeyring} against a real PostgreSQL with the project's
 * migrations: the same contract as the in-memory keyring, first use on two
 * nodes at once, the Maven lookup, the cache, and the upgrade of keys stored
 * before scopes existed.
 *
 * @since 2.2.21
 */
@Testcontainers
final class JdbcScopedKeyringIT extends ScopedKeyringContract {

    /**
     * Database.
     */
    @Container
    static final PostgreSQLContainer<?> PG = PostgreSQLTestConfig.createContainer();

    /**
     * Connection pool.
     */
    private static HikariDataSource source;

    /**
     * A key whose primary key signs.
     */
    private static TestPgpKeys alpha;

    /**
     * Another key whose primary key signs.
     */
    private static TestPgpKeys beta;

    /**
     * A third key whose primary key signs.
     */
    private static TestPgpKeys gamma;

    @BeforeAll
    static void migrate() {
        final HikariConfig cfg = new HikariConfig();
        cfg.setJdbcUrl(JdbcScopedKeyringIT.PG.getJdbcUrl());
        cfg.setUsername(JdbcScopedKeyringIT.PG.getUsername());
        cfg.setPassword(JdbcScopedKeyringIT.PG.getPassword());
        cfg.setMaximumPoolSize(8);
        JdbcScopedKeyringIT.source = new HikariDataSource(cfg);
        DbManager.migrate(JdbcScopedKeyringIT.source);
        JdbcScopedKeyringIT.alpha = TestPgpKeys.generate("alpha@example.com");
        JdbcScopedKeyringIT.beta = TestPgpKeys.generate("beta@example.com");
        JdbcScopedKeyringIT.gamma = TestPgpKeys.generate("gamma@example.com");
    }

    @AfterAll
    static void close() {
        if (JdbcScopedKeyringIT.source != null) {
            JdbcScopedKeyringIT.source.close();
        }
    }

    @Override
    protected ScopedKeyring keyring() {
        try (Connection conn = JdbcScopedKeyringIT.source.getConnection();
            Statement stmt = conn.createStatement()) {
            stmt.execute("DELETE FROM pgp_keyring");
            stmt.execute("DELETE FROM pgp_scope_marks");
        } catch (final SQLException err) {
            throw new IllegalStateException(err);
        }
        return new JdbcScopedKeyring(JdbcScopedKeyringIT.source);
    }

    @Test
    @Timeout(120)
    void concurrentFirstUseTrustsOneKey() throws Exception {
        this.keyring();
        // Two nodes: each has its own cache, both share the database.
        final ScopedKeyring left = new JdbcScopedKeyring(JdbcScopedKeyringIT.source);
        final ScopedKeyring right = new JdbcScopedKeyring(JdbcScopedKeyringIT.source);
        final ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 25; ++round) {
                final String scope = "terraform:registry.example.com/race" + round;
                final CountDownLatch start = new CountDownLatch(1);
                final Future<ScopedKeyring.Trust> one = pool.submit(
                    () -> {
                        start.await();
                        return left.offer(scope, JdbcScopedKeyringIT.alpha.armored(), "left");
                    }
                );
                final Future<ScopedKeyring.Trust> two = pool.submit(
                    () -> {
                        start.await();
                        return right.offer(scope, JdbcScopedKeyringIT.beta.armored(), "right");
                    }
                );
                start.countDown();
                final List<ScopedKeyring.Trust> results = new ArrayList<>(2);
                results.add(one.get(30, TimeUnit.SECONDS));
                results.add(two.get(30, TimeUnit.SECONDS));
                MatcherAssert.assertThat(
                    String.format(Locale.ROOT, "round %d: one offer pins, the other waits", round),
                    results.stream().filter(ScopedKeyring.Trust.TRUSTED::equals).count(),
                    new IsEqual<>(1L)
                );
                MatcherAssert.assertThat(
                    String.format(Locale.ROOT, "round %d: the other key is pending", round),
                    results.stream().filter(ScopedKeyring.Trust.PENDING::equals).count(),
                    new IsEqual<>(1L)
                );
                MatcherAssert.assertThat(
                    String.format(Locale.ROOT, "round %d: one trusted row", round),
                    JdbcScopedKeyringIT.count(
                        "SELECT COUNT(*) FROM pgp_keyring WHERE scope = ? AND state = 'trusted'",
                        scope
                    ),
                    new IsEqual<>(1L)
                );
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void mavenLookupIgnoresOtherScopes() {
        final ScopedKeyring keyring = this.keyring();
        keyring.add("maven", JdbcScopedKeyringIT.alpha.armored(), "maven key", "admin");
        MatcherAssert.assertThat(
            "a second maven key offered waits",
            keyring.offer("maven", JdbcScopedKeyringIT.beta.armored(), "maven request"),
            new IsEqual<>(ScopedKeyring.Trust.PENDING)
        );
        keyring.offer(
            "terraform:registry.example.com/example", JdbcScopedKeyringIT.gamma.armored(),
            "terraform request"
        );
        final JdbcKeyringStore maven = new JdbcKeyringStore(JdbcScopedKeyringIT.source);
        MatcherAssert.assertThat(
            "a trusted maven key is found",
            maven.findByKeyId(JdbcScopedKeyringIT.alpha.keyId()).isPresent(),
            new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "a pending maven key is not",
            maven.findByKeyId(JdbcScopedKeyringIT.beta.keyId()).isPresent(),
            new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "nor is a key trusted in another scope",
            maven.findByKeyId(JdbcScopedKeyringIT.gamma.keyId()).isPresent(),
            new IsEqual<>(false)
        );
    }

    @Test
    void differentKeyUnderStoredIdIsNotTrusted() throws Exception {
        final ScopedKeyring keyring = this.keyring();
        final String scope = "terraform:registry.example.com/collide";
        // A trusted key stored under alpha's id with another fingerprint, as
        // a key whose 64-bit id collides with alpha's would be.
        try (Connection conn = JdbcScopedKeyringIT.source.getConnection();
            PreparedStatement stmt = conn.prepareStatement(
                String.join(
                    " ",
                    "INSERT INTO pgp_keyring (scope, key_id_hex, fingerprint,",
                    "public_key_armored, uploaded_by, state) VALUES (?, ?, ?, ?, 'admin', 'trusted')"
                )
            )) {
            stmt.setString(1, scope);
            stmt.setString(2, JdbcScopedKeyringIT.alpha.keyIdHex());
            stmt.setString(3, "0123456789ABCDEF0123456789ABCDEF01234567");
            stmt.setString(
                4, new String(JdbcScopedKeyringIT.beta.armored(), StandardCharsets.US_ASCII)
            );
            stmt.executeUpdate();
        }
        MatcherAssert.assertThat(
            "a key that is not the stored one is not trusted under its id",
            keyring.offer(scope, JdbcScopedKeyringIT.alpha.armored(), "collision"),
            new IsEqual<>(ScopedKeyring.Trust.PENDING)
        );
        MatcherAssert.assertThat(
            "and the stored key is kept",
            keyring.all().get(0).fingerprint(),
            new IsEqual<>("0123456789ABCDEF0123456789ABCDEF01234567")
        );
    }

    @Test
    void invalidateShowsWhatAnotherNodeChanged() {
        final ScopedKeyring keyring = this.keyring();
        final ScopedKeyring other = new JdbcScopedKeyring(JdbcScopedKeyringIT.source);
        final String scope = "terraform:registry.example.com/cached";
        MatcherAssert.assertThat(
            "the key is unknown at first",
            keyring.trust(scope, JdbcScopedKeyringIT.alpha.keyId()),
            new IsEqual<>(ScopedKeyring.Trust.UNKNOWN)
        );
        other.offer(scope, JdbcScopedKeyringIT.alpha.armored(), "other node");
        other.unsignedWaiting(scope, "other node");
        MatcherAssert.assertThat(
            "the lookup is cached",
            keyring.trust(scope, JdbcScopedKeyringIT.alpha.keyId()),
            new IsEqual<>(ScopedKeyring.Trust.UNKNOWN)
        );
        keyring.invalidate();
        MatcherAssert.assertThat(
            "until the cache is invalidated",
            keyring.trust(scope, JdbcScopedKeyringIT.alpha.keyId()),
            new IsEqual<>(ScopedKeyring.Trust.TRUSTED)
        );
        MatcherAssert.assertThat(
            "which drops the cached marks too",
            keyring.mark(scope),
            new IsEqual<>(ScopedKeyring.Mark.UNSIGNED_WAITING)
        );
    }

    @Test
    void upgradeKeepsMavenKeysTrusted() throws Exception {
        final String name = "pgp_upgrade_" + UUID.randomUUID().toString().replace("-", "");
        try (Connection conn = JdbcScopedKeyringIT.source.getConnection();
            Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE DATABASE " + name);
        }
        final HikariConfig cfg = new HikariConfig();
        cfg.setJdbcUrl(JdbcScopedKeyringIT.PG.getJdbcUrl().replace("/artifacts", "/" + name));
        cfg.setUsername(JdbcScopedKeyringIT.PG.getUsername());
        cfg.setPassword(JdbcScopedKeyringIT.PG.getPassword());
        cfg.setMaximumPoolSize(2);
        try (HikariDataSource old = new HikariDataSource(cfg)) {
            Flyway.configure().dataSource(old).locations("classpath:db/migration")
                .target("154").load().migrate();
            try (Connection conn = old.getConnection();
                PreparedStatement stmt = conn.prepareStatement(
                    String.join(
                        " ",
                        "INSERT INTO pgp_keyring (key_id_hex, fingerprint, public_key_armored,",
                        "uploaded_by) VALUES (?, ?, ?, 'admin')"
                    )
                )) {
                stmt.setString(1, JdbcScopedKeyringIT.alpha.keyIdHex());
                stmt.setString(2, "0123456789ABCDEF0123456789ABCDEF01234567");
                stmt.setString(
                    3, new String(JdbcScopedKeyringIT.alpha.armored(), StandardCharsets.US_ASCII)
                );
                stmt.executeUpdate();
            }
            DbManager.migrate(old);
            MatcherAssert.assertThat(
                "a key stored before scopes is a trusted maven key",
                JdbcScopedKeyringIT.count(
                    old,
                    "SELECT COUNT(*) FROM pgp_keyring WHERE scope = 'maven' AND state = 'trusted'",
                    null
                ),
                new IsEqual<>(1L)
            );
            MatcherAssert.assertThat(
                "the unique constraints of single columns are gone",
                JdbcScopedKeyringIT.count(
                    old,
                    String.join(
                        " ",
                        "SELECT COUNT(*) FROM pg_constraint WHERE conrelid = 'pgp_keyring'::regclass",
                        "AND contype = 'u'"
                    ),
                    null
                ),
                new IsEqual<>(0L)
            );
            MatcherAssert.assertThat(
                "Maven still finds it",
                new JdbcKeyringStore(old).findByKeyId(JdbcScopedKeyringIT.alpha.keyId())
                    .isPresent(),
                new IsEqual<>(true)
            );
            final ScopedKeyring keyring = new JdbcScopedKeyring(old);
            MatcherAssert.assertThat(
                "the same key can be pinned in another scope",
                keyring.offer(
                    "terraform:registry.example.com/example",
                    JdbcScopedKeyringIT.alpha.armored(), "upgrade"
                ),
                new IsEqual<>(ScopedKeyring.Trust.TRUSTED)
            );
        } finally {
            try (Connection conn = JdbcScopedKeyringIT.source.getConnection();
                Statement stmt = conn.createStatement()) {
                stmt.execute("DROP DATABASE IF EXISTS " + name);
            }
        }
    }

    /**
     * Count rows in the test database.
     *
     * @param sql Query that counts, with at most one parameter
     * @param param Parameter
     * @return Count
     * @throws SQLException On a database failure
     */
    private static long count(final String sql, final String param) throws SQLException {
        return JdbcScopedKeyringIT.count(JdbcScopedKeyringIT.source, sql, param);
    }

    /**
     * Count rows.
     *
     * @param data Database
     * @param sql Query that counts, with at most one parameter
     * @param param Parameter, or null for none
     * @return Count
     * @throws SQLException On a database failure
     */
    private static long count(
        final javax.sql.DataSource data, final String sql, final String param
    ) throws SQLException {
        try (Connection conn = data.getConnection();
            PreparedStatement stmt = conn.prepareStatement(sql)) {
            if (param != null) {
                stmt.setString(1, param);
            }
            try (ResultSet rows = stmt.executeQuery()) {
                rows.next();
                return rows.getLong(1);
            }
        }
    }
}
