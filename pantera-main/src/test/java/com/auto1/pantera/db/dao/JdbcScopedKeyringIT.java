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
import com.auto1.pantera.security.pgp.KeyringStore;
import com.auto1.pantera.security.pgp.PgpVerifier;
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
import org.hamcrest.core.IsNot;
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

    @Override
    protected void store(final ScopedKeyring keyring, final ScopedKeyring.ScopedKey key) {
        try (Connection conn = JdbcScopedKeyringIT.source.getConnection();
            PreparedStatement stmt = conn.prepareStatement(
                String.join(
                    " ",
                    "INSERT INTO pgp_keyring (scope, key_id_hex, fingerprint, public_key_armored,",
                    "state, requested_for, uploaded_by, uploaded_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)"
                )
            )) {
            stmt.setString(1, key.scope());
            stmt.setString(2, key.keyIdHex());
            stmt.setString(3, key.fingerprint());
            stmt.setString(4, key.armored());
            stmt.setString(5, key.state());
            stmt.setString(6, key.requestedFor());
            stmt.setString(7, key.uploadedBy());
            stmt.setTimestamp(8, java.sql.Timestamp.from(key.uploadedAt()));
            stmt.executeUpdate();
        } catch (final SQLException err) {
            throw new IllegalStateException(err);
        }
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
        final KeyringStore maven = new JdbcScopedKeyring(JdbcScopedKeyringIT.source)
            .trusted(ScopedKeyring.MAVEN);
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
    void noOpWritesKeepTheCache() {
        final ScopedKeyring keyring = this.keyring();
        final ScopedKeyring other = new JdbcScopedKeyring(JdbcScopedKeyringIT.source);
        final String scope = "terraform:registry.example.com/noop";
        keyring.offer(scope, JdbcScopedKeyringIT.alpha.armored(), "this node");
        keyring.unsignedWaiting(scope, "this node");
        MatcherAssert.assertThat(
            "this node reads the scope: beta is unknown",
            keyring.trust(scope, JdbcScopedKeyringIT.beta.keyId()),
            new IsEqual<>(ScopedKeyring.Trust.UNKNOWN)
        );
        // Another node changes the scope; this node does not hear of it.
        other.offer(scope, JdbcScopedKeyringIT.beta.armored(), "other node");
        // Writes that change nothing.
        MatcherAssert.assertThat(
            "offering the pinned key again changes nothing",
            keyring.offer(scope, JdbcScopedKeyringIT.alpha.armored(), "this node"),
            new IsEqual<>(ScopedKeyring.Trust.TRUSTED)
        );
        keyring.unsignedWaiting(scope, "this node again");
        MatcherAssert.assertThat(
            "so the snapshot this node read is kept",
            keyring.trust(scope, JdbcScopedKeyringIT.beta.keyId()),
            new IsEqual<>(ScopedKeyring.Trust.UNKNOWN)
        );
        keyring.invalidate();
        MatcherAssert.assertThat(
            "until the cache is invalidated",
            keyring.trust(scope, JdbcScopedKeyringIT.beta.keyId()),
            new IsEqual<>(ScopedKeyring.Trust.PENDING)
        );
    }

    @Test
    void writeInOneScopeKeepsOthersCached() {
        final ScopedKeyring keyring = this.keyring();
        final ScopedKeyring other = new JdbcScopedKeyring(JdbcScopedKeyringIT.source);
        final String read = "terraform:registry.example.com/read";
        final String written = "terraform:registry.example.com/written";
        MatcherAssert.assertThat(
            "this node reads a scope: beta is unknown",
            keyring.trust(read, JdbcScopedKeyringIT.beta.keyId()),
            new IsEqual<>(ScopedKeyring.Trust.UNKNOWN)
        );
        other.offer(read, JdbcScopedKeyringIT.beta.armored(), "other node");
        MatcherAssert.assertThat(
            "this node pins a key in another scope",
            keyring.offer(written, JdbcScopedKeyringIT.alpha.armored(), "this node"),
            new IsEqual<>(ScopedKeyring.Trust.TRUSTED)
        );
        MatcherAssert.assertThat(
            "which it sees at once",
            keyring.trust(written, JdbcScopedKeyringIT.alpha.keyId()),
            new IsEqual<>(ScopedKeyring.Trust.TRUSTED)
        );
        MatcherAssert.assertThat(
            "while the snapshot of the scope it read is kept",
            keyring.trust(read, JdbcScopedKeyringIT.beta.keyId()),
            new IsEqual<>(ScopedKeyring.Trust.UNKNOWN)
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
                new JdbcScopedKeyring(old).trusted(ScopedKeyring.MAVEN)
                    .findByKeyId(JdbcScopedKeyringIT.alpha.keyId()).isPresent(),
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
     * The keyring of 2.3.0 before scopes stored a Maven key once per key and
     * subkey, each row holding the whole uploaded block, and looked a key up
     * by the row of its own id. After the scope migration every row is a
     * trusted maven key that trusts what it trusted then, and no more: the
     * signing subkey of a key still verifies by its own row, the primary key
     * whose row an admin deleted does not, and the row of one key of an
     * uploaded block does not trust the other key of the block.
     * @throws Exception On a failure
     */
    @Test
    void upgradeKeepsMavenKeysStoredPerSubkey() throws Exception {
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
        final TestPgpKeys signer = TestPgpKeys.generate("subkey@example.com").withNewSubkey();
        try (HikariDataSource old = new HikariDataSource(cfg)) {
            Flyway.configure().dataSource(old).locations("classpath:db/migration")
                .target("153").load().migrate();
            final String armored = new String(signer.armored(), StandardCharsets.US_ASCII);
            final String block = new String(
                TestPgpKeys.block(JdbcScopedKeyringIT.alpha, JdbcScopedKeyringIT.beta),
                StandardCharsets.US_ASCII
            );
            try (Connection conn = old.getConnection();
                PreparedStatement stmt = conn.prepareStatement(
                    String.join(
                        " ",
                        "INSERT INTO pgp_keyring (key_id_hex, fingerprint, public_key_armored,",
                        "uploaded_by, description) VALUES (?, ?, ?, 'admin', 'release key')"
                    )
                )) {
                stmt.setString(1, signer.keyIdHex());
                stmt.setString(2, signer.fingerprint());
                stmt.setString(3, armored);
                stmt.executeUpdate();
                stmt.setString(1, TestPgpKeys.hex(signer.signingKeyId()));
                stmt.setString(2, "0123456789ABCDEF0123456789ABCDEF01234567");
                stmt.setString(3, armored);
                stmt.executeUpdate();
                stmt.setString(1, JdbcScopedKeyringIT.alpha.keyIdHex());
                stmt.setString(2, JdbcScopedKeyringIT.alpha.fingerprint());
                stmt.setString(3, block);
                stmt.executeUpdate();
                stmt.setString(1, JdbcScopedKeyringIT.beta.keyIdHex());
                stmt.setString(2, JdbcScopedKeyringIT.beta.fingerprint());
                stmt.setString(3, block);
                stmt.executeUpdate();
            }
            try (Connection conn = old.getConnection();
                PreparedStatement stmt = conn.prepareStatement(
                    "DELETE FROM pgp_keyring WHERE key_id_hex = ?"
                )) {
                stmt.setString(1, signer.keyIdHex());
                stmt.executeUpdate();
                stmt.setString(1, JdbcScopedKeyringIT.alpha.keyIdHex());
                stmt.executeUpdate();
            }
            DbManager.migrate(old);
            MatcherAssert.assertThat(
                "the rows left are trusted maven keys",
                JdbcScopedKeyringIT.count(
                    old,
                    "SELECT COUNT(*) FROM pgp_keyring WHERE scope = 'maven' AND state = 'trusted'",
                    null
                ),
                new IsEqual<>(2L)
            );
            final KeyringStore maven = new JdbcScopedKeyring(old).trusted(ScopedKeyring.MAVEN);
            MatcherAssert.assertThat(
                "Maven finds the signing subkey",
                maven.findByKeyId(signer.signingKeyId()).isPresent(),
                new IsEqual<>(true)
            );
            MatcherAssert.assertThat(
                "and may verify with it",
                maven.validSeconds(signer.signingKeyId()).isPresent(),
                new IsEqual<>(true)
            );
            final PgpVerifier verifier = new PgpVerifier(maven);
            final byte[] data = "artifact".getBytes(StandardCharsets.UTF_8);
            MatcherAssert.assertThat(
                "a signature of the subkey verifies",
                verifier.verify(data, signer.sign(data)),
                new IsEqual<>(PgpVerifier.Result.VERIFIED)
            );
            MatcherAssert.assertThat(
                "a signature of the primary key whose row was deleted does not",
                verifier.verify(data, signer.signWithPrimary(data)),
                new IsNot<>(new IsEqual<>(PgpVerifier.Result.VERIFIED))
            );
            MatcherAssert.assertThat(
                "the key of the block that kept its row verifies",
                verifier.verify(data, JdbcScopedKeyringIT.beta.sign(data)),
                new IsEqual<>(PgpVerifier.Result.VERIFIED)
            );
            MatcherAssert.assertThat(
                "the key of the block whose row was deleted does not",
                verifier.verify(data, JdbcScopedKeyringIT.alpha.sign(data)),
                new IsNot<>(new IsEqual<>(PgpVerifier.Result.VERIFIED))
            );
        } finally {
            try (Connection conn = JdbcScopedKeyringIT.source.getConnection();
                Statement stmt = conn.createStatement()) {
                stmt.execute("DROP DATABASE IF EXISTS " + name);
            }
        }
    }

    /**
     * On 2.2.20 Maven keys were added by hand, a row per id that signs, each
     * row holding the whole block: a key with its signing subkey stored under
     * both ids, and a block of two keys stored under each key's id. The rows
     * of the primary key and of one key of the block were deleted by hand,
     * which on 2.2.20 stopped trusting them. After the upgrade, every row left
     * still trusts only the key it is keyed by.
     */
    @Test
    void upgradeKeepsHandAddedMavenRowsToTheirOwnKey() throws Exception {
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
        final TestPgpKeys signer = TestPgpKeys.generate("subkey@example.com").withNewSubkey();
        try (HikariDataSource old = new HikariDataSource(cfg)) {
            Flyway.configure().dataSource(old).locations("classpath:db/migration")
                .target("154").load().migrate();
            final String armored = new String(signer.armored(), StandardCharsets.US_ASCII);
            final String block = new String(
                TestPgpKeys.block(JdbcScopedKeyringIT.alpha, JdbcScopedKeyringIT.beta),
                StandardCharsets.US_ASCII
            );
            try (Connection conn = old.getConnection();
                PreparedStatement stmt = conn.prepareStatement(
                    String.join(
                        " ",
                        "INSERT INTO pgp_keyring (key_id_hex, fingerprint, public_key_armored,",
                        "uploaded_by, description) VALUES (?, ?, ?, 'admin', 'release key')"
                    )
                )) {
                stmt.setString(1, signer.keyIdHex());
                stmt.setString(2, signer.fingerprint());
                stmt.setString(3, armored);
                stmt.executeUpdate();
                stmt.setString(1, TestPgpKeys.hex(signer.signingKeyId()));
                stmt.setString(2, "0123456789ABCDEF0123456789ABCDEF01234567");
                stmt.setString(3, armored);
                stmt.executeUpdate();
                stmt.setString(1, JdbcScopedKeyringIT.alpha.keyIdHex());
                stmt.setString(2, JdbcScopedKeyringIT.alpha.fingerprint());
                stmt.setString(3, block);
                stmt.executeUpdate();
                stmt.setString(1, JdbcScopedKeyringIT.beta.keyIdHex());
                stmt.setString(2, JdbcScopedKeyringIT.beta.fingerprint());
                stmt.setString(3, block);
                stmt.executeUpdate();
            }
            try (Connection conn = old.getConnection();
                PreparedStatement stmt = conn.prepareStatement(
                    "DELETE FROM pgp_keyring WHERE key_id_hex = ?"
                )) {
                stmt.setString(1, signer.keyIdHex());
                stmt.executeUpdate();
                stmt.setString(1, JdbcScopedKeyringIT.alpha.keyIdHex());
                stmt.executeUpdate();
            }
            DbManager.migrate(old);
            MatcherAssert.assertThat(
                "the rows left are trusted maven keys",
                JdbcScopedKeyringIT.count(
                    old,
                    "SELECT COUNT(*) FROM pgp_keyring WHERE scope = 'maven' AND state = 'trusted'",
                    null
                ),
                new IsEqual<>(2L)
            );
            final KeyringStore maven = new JdbcScopedKeyring(old).trusted(ScopedKeyring.MAVEN);
            MatcherAssert.assertThat(
                "the signing subkey is found",
                maven.findByKeyId(signer.signingKeyId()).isPresent(),
                new IsEqual<>(true)
            );
            final PgpVerifier verifier = new PgpVerifier(maven);
            final byte[] data = "artifact".getBytes(StandardCharsets.UTF_8);
            MatcherAssert.assertThat(
                "a signature of the subkey verifies",
                verifier.verify(data, signer.sign(data)),
                new IsEqual<>(PgpVerifier.Result.VERIFIED)
            );
            MatcherAssert.assertThat(
                "a signature of the primary key whose row was deleted does not",
                verifier.verify(data, signer.signWithPrimary(data)),
                new IsNot<>(new IsEqual<>(PgpVerifier.Result.VERIFIED))
            );
            MatcherAssert.assertThat(
                "the key of the block that kept its row verifies",
                verifier.verify(data, JdbcScopedKeyringIT.beta.sign(data)),
                new IsEqual<>(PgpVerifier.Result.VERIFIED)
            );
            MatcherAssert.assertThat(
                "the key of the block whose row was deleted does not",
                verifier.verify(data, JdbcScopedKeyringIT.alpha.sign(data)),
                new IsNot<>(new IsEqual<>(PgpVerifier.Result.VERIFIED))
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
