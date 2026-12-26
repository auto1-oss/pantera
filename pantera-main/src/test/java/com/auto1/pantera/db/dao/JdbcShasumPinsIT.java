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
import com.auto1.pantera.terraform.ShasumPins;
import com.auto1.pantera.terraform.ShasumPinsContract;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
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
 * {@link JdbcShasumPins} against a real PostgreSQL with the project's
 * migrations: the same contract as the pins in memory, and two nodes pinning
 * different sums of one package at once.
 *
 * @since 2.2.21
 */
@Testcontainers
final class JdbcShasumPinsIT extends ShasumPinsContract {

    /**
     * Database.
     */
    @Container
    static final PostgreSQLContainer<?> PG = PostgreSQLTestConfig.createContainer();

    /**
     * Connection pool.
     */
    private static HikariDataSource source;

    @BeforeAll
    static void migrate() {
        final HikariConfig cfg = new HikariConfig();
        cfg.setJdbcUrl(JdbcShasumPinsIT.PG.getJdbcUrl());
        cfg.setUsername(JdbcShasumPinsIT.PG.getUsername());
        cfg.setPassword(JdbcShasumPinsIT.PG.getPassword());
        cfg.setMaximumPoolSize(8);
        JdbcShasumPinsIT.source = new HikariDataSource(cfg);
        DbManager.migrate(JdbcShasumPinsIT.source);
    }

    @AfterAll
    static void close() {
        if (JdbcShasumPinsIT.source != null) {
            JdbcShasumPinsIT.source.close();
        }
    }

    @Override
    protected ShasumPins pins() {
        try (Connection conn = JdbcShasumPinsIT.source.getConnection();
            Statement stmt = conn.createStatement()) {
            stmt.execute("DELETE FROM terraform_package_pins");
        } catch (final SQLException err) {
            throw new IllegalStateException(err);
        }
        return new JdbcShasumPins(JdbcShasumPinsIT.source);
    }

    @Test
    void pinStoredInLowerCaseWithItsTime() throws Exception {
        this.pins().pinIfAbsent(
            "terraform:Registry.Example.com/Example", "Example/Demo", VERSION, "Linux_AMD64",
            FIRST.toUpperCase(Locale.ROOT)
        );
        try (Connection conn = JdbcShasumPinsIT.source.getConnection();
            PreparedStatement stmt = conn.prepareStatement(
                "SELECT scope, provider, version, platform, shasum, pinned_at"
                    + " FROM terraform_package_pins"
            );
            ResultSet rows = stmt.executeQuery()) {
            MatcherAssert.assertThat("one row", rows.next(), new IsEqual<>(true));
            MatcherAssert.assertThat(
                "names in lower case, the sum in lower case",
                String.join(
                    " ", rows.getString("scope"), rows.getString("provider"),
                    rows.getString("version"), rows.getString("platform"),
                    rows.getString("shasum")
                ),
                new IsEqual<>(String.join(" ", SCOPE, PROVIDER, VERSION, PLATFORM, FIRST))
            );
            MatcherAssert.assertThat(
                "dated by the database", rows.getTimestamp("pinned_at") != null,
                new IsEqual<>(true)
            );
        }
    }

    @Test
    @Timeout(120)
    void concurrentPinsAgreeOnOneSum() throws Exception {
        this.pins();
        // Two nodes, one database.
        final ShasumPins left = new JdbcShasumPins(JdbcShasumPinsIT.source);
        final ShasumPins right = new JdbcShasumPins(JdbcShasumPinsIT.source);
        final ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 25; ++round) {
                final String version = String.format(Locale.ROOT, "1.0.%d", round);
                final CountDownLatch start = new CountDownLatch(1);
                final Future<Optional<String>> one = pool.submit(
                    () -> {
                        start.await();
                        return left.pinIfAbsent(SCOPE, PROVIDER, version, PLATFORM, FIRST);
                    }
                );
                final Future<Optional<String>> two = pool.submit(
                    () -> {
                        start.await();
                        return right.pinIfAbsent(SCOPE, PROVIDER, version, PLATFORM, SECOND);
                    }
                );
                start.countDown();
                final List<Optional<String>> results = new ArrayList<>(2);
                results.add(one.get(30, TimeUnit.SECONDS));
                results.add(two.get(30, TimeUnit.SECONDS));
                final Optional<String> stored = left.pinned(SCOPE, PROVIDER, version, PLATFORM);
                MatcherAssert.assertThat(
                    String.format(Locale.ROOT, "round %d: one sum pinned", round),
                    results.stream().filter(Optional::isEmpty).count(),
                    new IsEqual<>(1L)
                );
                MatcherAssert.assertThat(
                    String.format(Locale.ROOT, "round %d: the other is told the pin", round),
                    results.stream().filter(Optional::isPresent).map(Optional::get).toList(),
                    new IsEqual<>(List.of(stored.orElseThrow()))
                );
            }
        } finally {
            pool.shutdownNow();
        }
    }
}
