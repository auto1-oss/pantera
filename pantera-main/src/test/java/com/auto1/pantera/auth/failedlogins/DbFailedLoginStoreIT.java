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
package com.auto1.pantera.auth.failedlogins;

import com.auto1.pantera.db.DbManager;
import com.auto1.pantera.db.PostgreSQLTestConfig;
import com.auto1.pantera.settings.policy.FailedLoginsConfig;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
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
 * {@link DbFailedLoginStore} against a real PostgreSQL with the project's
 * migrations: the same contract as the in-memory store, including failures
 * counted from many connections at once.
 */
@Testcontainers
final class DbFailedLoginStoreIT extends FailedLoginStoreContract {

    /**
     * Database.
     */
    @Container
    static final PostgreSQLContainer<?> PG = PostgreSQLTestConfig.createContainer();

    /**
     * Last error of a call in the concurrency test.
     */
    private static final AtomicReference<Throwable> LAST = new AtomicReference<>();

    /**
     * Connection pool.
     */
    private static HikariDataSource source;

    @BeforeAll
    static void migrate() {
        final HikariConfig cfg = new HikariConfig();
        cfg.setJdbcUrl(DbFailedLoginStoreIT.PG.getJdbcUrl());
        cfg.setUsername(DbFailedLoginStoreIT.PG.getUsername());
        cfg.setPassword(DbFailedLoginStoreIT.PG.getPassword());
        cfg.setMaximumPoolSize(8);
        DbFailedLoginStoreIT.source = new HikariDataSource(cfg);
        DbManager.migrate(DbFailedLoginStoreIT.source);
    }

    @AfterAll
    static void close() {
        if (DbFailedLoginStoreIT.source != null) {
            DbFailedLoginStoreIT.source.close();
        }
    }

    @Override
    FailedLoginStore store() {
        try (Connection conn = DbFailedLoginStoreIT.source.getConnection();
            Statement stmt = conn.createStatement()) {
            stmt.execute("DELETE FROM login_failures");
        } catch (final SQLException err) {
            throw new IllegalStateException(err);
        }
        return new DbFailedLoginStore(DbFailedLoginStoreIT.source);
    }

    @Override
    void elapse(final Duration time) {
        try (Connection conn = DbFailedLoginStoreIT.source.getConnection();
            PreparedStatement stmt = conn.prepareStatement(
                String.join(
                    " ",
                    "UPDATE login_failures SET",
                    "last_failure_at = last_failure_at - make_interval(secs => ?),",
                    "locked_at = locked_at - make_interval(secs => ?),",
                    "last_second_factor_at = last_second_factor_at - make_interval(secs => ?),",
                    "full_lock_count_start = full_lock_count_start - make_interval(secs => ?)"
                )
            )) {
            final double secs = time.toSeconds();
            stmt.setDouble(1, secs);
            stmt.setDouble(2, secs);
            stmt.setDouble(3, secs);
            stmt.setDouble(4, secs);
            stmt.executeUpdate();
        } catch (final SQLException err) {
            throw new IllegalStateException(err);
        }
    }

    @Test
    void failureForgottenByTimeDoesNotCountTowardsTheFullLock() throws SQLException {
        final FailedLoginStore store = this.store();
        final FailedLoginsConfig policy = new FailedLoginsConfig(
            0, 1, 60, 3, 0, 30, false, true, 5, 15, true, 3
        );
        final LoginOrigin origin = new LoginOrigin("192.0.2.7", "curl", "repository", "password");
        store.fail("alice", "A", policy, origin);
        store.fail("alice", "B", policy, origin);
        try (Connection conn = DbFailedLoginStoreIT.source.getConnection();
            Statement stmt = conn.createStatement()) {
            stmt.execute(
                "UPDATE login_failures SET last_failure_at = last_failure_at - INTERVAL '2 hours'"
                    + " WHERE username = 'alice' AND address = 'A'"
            );
        }
        MatcherAssert.assertThat(
            "the failure of two hours ago is forgotten, two addresses are left",
            store.fail("alice", "C", policy, origin).fullLock(), new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "a fourth address brings the count to three",
            store.fail("alice", "D", policy, origin).fullLock(), new IsEqual<>(true)
        );
    }

    @Test
    void countedListsAtMostMaxCountedNamesNewestFirst() throws SQLException {
        final FailedLoginStore store = this.store();
        final int names = FailedLoginStore.MAX_COUNTED + 5;
        try (Connection conn = DbFailedLoginStoreIT.source.getConnection();
            PreparedStatement stmt = conn.prepareStatement(
                String.join(
                    " ",
                    "INSERT INTO login_failures (username, address, failures, last_failure_at)",
                    "SELECT 'user' || g, 'A', 1, clock_timestamp() - make_interval(secs => g)",
                    "FROM generate_series(1, ?) g"
                )
            )) {
            stmt.setInt(1, names);
            stmt.executeUpdate();
        }
        final List<String> counted = store.counted(FailedLoginsConfig.defaults());
        MatcherAssert.assertThat(
            "the newest names, as many as are kept, newest first",
            List.of(
                String.valueOf(counted.size()), counted.get(0),
                counted.get(counted.size() - 1)
            ),
            new IsEqual<>(
                List.of(
                    String.valueOf(FailedLoginStore.MAX_COUNTED), "user1",
                    "user" + FailedLoginStore.MAX_COUNTED
                )
            )
        );
    }

    @Test
    void nameWithOnlyALockInForceStaysPendingThroughTheLocks() {
        final FailedLoginStore store = this.store();
        final FailedLoginsConfig policy = FailedLoginsConfig.defaults();
        final FailedLogins node = new FailedLogins(store, () -> policy);
        for (int idx = 0; idx < 3; idx += 1) {
            node.failed("alice", new LoginOrigin("192.0.2.7", "curl", "repository", "password"));
        }
        this.elapse(Duration.ofHours(25L));
        node.refresh();
        MatcherAssert.assertThat(
            "the failures of a day ago no longer count, so the name is not read as counted",
            store.counted(policy), new IsEqual<>(List.of())
        );
        MatcherAssert.assertThat(
            "but its lock is in force, and the name stays pending through it",
            List.of(node.pending("alice"), node.locked("alice", "192.0.2.7")),
            new IsEqual<>(List.of(true, true))
        );
    }

    @Test
    void oldFailuresAreFoundThroughAPartialIndex() throws SQLException {
        this.store();
        try (Connection conn = DbFailedLoginStoreIT.source.getConnection();
            PreparedStatement stmt = conn.prepareStatement(
                "SELECT indexdef FROM pg_indexes WHERE tablename = 'login_failures'"
                    + " AND indexname = 'idx_login_failures_last_failure'"
            );
            ResultSet res = stmt.executeQuery()) {
            MatcherAssert.assertThat(
                "V160 indexes the time of the last failure of the rows with failures",
                res.next() ? res.getString(1).replaceAll(".* USING ", "") : "none",
                new IsEqual<>("btree (last_failure_at) WHERE (failures > 0)")
            );
        }
        try (Connection conn = DbFailedLoginStoreIT.source.getConnection()) {
            conn.setAutoCommit(false);
            final StringBuilder plan = new StringBuilder();
            try (Statement stmt = conn.createStatement()) {
                stmt.execute("SET LOCAL enable_seqscan = off");
                // The shape of the purge: the oldest failures first.
                try (ResultSet res = stmt.executeQuery(
                    String.join(
                        " ",
                        "EXPLAIN SELECT username FROM login_failures",
                        "WHERE address <> '*' AND failures > 0",
                        "AND last_failure_at <= clock_timestamp() - make_interval(secs => 60)",
                        "ORDER BY last_failure_at LIMIT 1000"
                    )
                )) {
                    while (res.next()) {
                        plan.append(res.getString(1)).append('\n');
                    }
                }
            } finally {
                conn.rollback();
                conn.setAutoCommit(true);
            }
            MatcherAssert.assertThat(
                "the purge can read the oldest failures through it: " + plan,
                plan.toString().contains("idx_login_failures_last_failure"),
                new IsEqual<>(true)
            );
        }
    }

    @Test
    @Timeout(60)
    void purgeLeavesTheRowsAChangeOfTheirNameHolds() throws Exception {
        final FailedLoginStore store = this.store();
        final FailedLoginsConfig policy =
            new FailedLoginsConfig(2, 1, 60, 3, 0, 30, false, true, 5, 15, true, 3);
        final LoginOrigin origin = new LoginOrigin("192.0.2.7", "curl", "repository", "password");
        store.fail("alice", "A", policy, origin);
        store.fail("bob", "A", policy, origin);
        this.elapse(Duration.ofHours(1L));
        try (Connection held = DbFailedLoginStoreIT.source.getConnection()) {
            held.setAutoCommit(false);
            // A change of alice is under way: it holds her rows.
            try (Statement stmt = held.createStatement()) {
                stmt.executeQuery(
                    "SELECT 1 FROM login_failures WHERE username = 'alice' FOR UPDATE"
                ).close();
            }
            MatcherAssert.assertThat(
                "the purge does not wait for alice: it removes the two rows of bob",
                store.purge(policy, 1000).rows(), new IsEqual<>(2)
            );
            held.commit();
        }
        MatcherAssert.assertThat(
            "the rows of alice go with the next purge",
            store.purge(policy, 1000).rows(), new IsEqual<>(2)
        );
    }

    @Test
    @Timeout(120)
    void purgeBesideFailuresOfTheSameNamesLosesNoFailure() throws Exception {
        final FailedLoginStore store = this.store();
        final FailedLoginsConfig policy =
            new FailedLoginsConfig(0, 1, 60, 0, 0, 30, false, true, 5, 15, true, 3);
        final int names = 400;
        try (Connection conn = DbFailedLoginStoreIT.source.getConnection();
            PreparedStatement stmt = conn.prepareStatement(
                String.join(
                    " ",
                    "INSERT INTO login_failures (username, address, failures, last_failure_at)",
                    "SELECT 'user' || g, a, CASE WHEN a = '*' THEN 0 ELSE 2 END,",
                    "CASE WHEN a = '*' THEN NULL",
                    "ELSE clock_timestamp() - INTERVAL '2 hours' END",
                    "FROM generate_series(1, ?) g CROSS JOIN (VALUES ('*'), ('A')) v(a)"
                )
            )) {
            stmt.setInt(1, names);
            stmt.executeUpdate();
        }
        final LoginOrigin origin = new LoginOrigin("A", "curl", "repository", "password");
        final ExecutorService pool = Executors.newFixedThreadPool(5);
        final AtomicBoolean running = new AtomicBoolean(true);
        final AtomicInteger errors = new AtomicInteger();
        final AtomicInteger removed = new AtomicInteger();
        try {
            final List<Future<?>> done = new ArrayList<>(5);
            done.add(
                pool.submit(
                    () -> {
                        while (running.get()) {
                            try {
                                removed.addAndGet(store.purge(policy, 25).rows());
                            } catch (final RuntimeException err) {
                                errors.incrementAndGet();
                                DbFailedLoginStoreIT.LAST.set(err);
                            }
                        }
                    }
                )
            );
            for (int part = 0; part < 4; part += 1) {
                final int first = part;
                done.add(
                    pool.submit(
                        () -> {
                            // Every other name fails once more while the purge runs.
                            for (int idx = 1 + first * 2; idx <= names; idx += 8) {
                                try {
                                    store.fail("user" + idx, "A", policy, origin);
                                } catch (final RuntimeException err) {
                                    errors.incrementAndGet();
                                    DbFailedLoginStoreIT.LAST.set(err);
                                }
                            }
                        }
                    )
                );
            }
            for (final Future<?> one : done.subList(1, done.size())) {
                one.get(60, TimeUnit.SECONDS);
            }
            running.set(false);
            done.get(0).get(60, TimeUnit.SECONDS);
        } finally {
            running.set(false);
            pool.shutdownNow();
        }
        MatcherAssert.assertThat(
            "no call failed, a deadlock included: " + DbFailedLoginStoreIT.LAST.get(),
            errors.get(), new IsEqual<>(0)
        );
        final List<String> lost = new ArrayList<>(0);
        for (int idx = 1; idx <= names; idx += 2) {
            if (store.read("user" + idx, "A").state().failures() != 1) {
                lost.add("user" + idx);
            }
        }
        MatcherAssert.assertThat(
            "each failure counted during the purge is kept, as the first of a new count",
            lost, new IsEqual<>(List.of())
        );
        store.purge(policy, 10_000);
        try (Connection conn = DbFailedLoginStoreIT.source.getConnection();
            Statement stmt = conn.createStatement();
            ResultSet res = stmt.executeQuery(
                String.join(
                    " ",
                    "SELECT COUNT(*) AS rows, COUNT(*) FILTER",
                    "(WHERE CAST(substring(username FROM 5) AS INTEGER) % 2 = 0) AS even",
                    "FROM login_failures"
                )
            )) {
            res.next();
            MatcherAssert.assertThat(
                "the names that failed again keep two rows each; the others have none left",
                List.of(res.getInt("rows"), res.getInt("even")),
                new IsEqual<>(List.of(names, 0))
            );
        }
        MatcherAssert.assertThat(
            "the purge ran beside the failures", removed.get() > 0, new IsEqual<>(true)
        );
    }

    @Test
    @Timeout(120)
    void failuresSuccessesForgettingAndUnlockingTogetherNeitherDeadlockNorFail()
        throws Exception {
        final FailedLoginStore store = this.store();
        final FailedLoginsConfig policy = new FailedLoginsConfig(
            0, 1, 60, 1, 0, 0, false, true, 5, 15, true, 2
        );
        final LoginOrigin origin = new LoginOrigin("192.0.2.7", "curl", "repository", "password");
        final int failing = 8;
        final ExecutorService pool = Executors.newFixedThreadPool(failing + 4);
        final AtomicBoolean running = new AtomicBoolean(true);
        final AtomicInteger errors = new AtomicInteger();
        final AtomicInteger rounds = new AtomicInteger();
        try {
            final List<Future<?>> done = new ArrayList<>(failing + 4);
            for (int idx = 0; idx < failing; idx += 1) {
                final String address = "10.0.0." + idx;
                done.add(
                    pool.submit(
                        () -> DbFailedLoginStoreIT.loop(
                            running, errors, rounds,
                            () -> store.fail("alice", address, policy, origin)
                        )
                    )
                );
            }
            done.add(
                pool.submit(
                    () -> DbFailedLoginStoreIT.loop(
                        running, errors, rounds, () -> store.forget("alice")
                    )
                )
            );
            // An admin unlocks the full lock alone, then one address.
            done.add(
                pool.submit(
                    () -> DbFailedLoginStoreIT.loop(
                        running, errors, rounds,
                        () -> {
                            store.unlockFullLock("alice");
                            store.forget("alice", "10.0.0.1");
                        }
                    )
                )
            );
            done.add(
                pool.submit(
                    () -> DbFailedLoginStoreIT.loop(
                        running, errors, rounds, store::unlockAll
                    )
                )
            );
            // The user signs in from one of the failing addresses.
            done.add(
                pool.submit(
                    () -> DbFailedLoginStoreIT.loop(
                        running, errors, rounds, () -> store.succeeded("alice", "10.0.0.2")
                    )
                )
            );
            Thread.sleep(4_000L);
            running.set(false);
            for (final Future<?> one : done) {
                one.get(60, TimeUnit.SECONDS);
            }
        } finally {
            running.set(false);
            pool.shutdownNow();
        }
        MatcherAssert.assertThat(
            "no call failed, a deadlock among them included: " + DbFailedLoginStoreIT.LAST.get(),
            errors.get(), new IsEqual<>(0)
        );
        MatcherAssert.assertThat(
            "and the calls did run", rounds.get() > failing, new IsEqual<>(true)
        );
        store.forget("alice");
        MatcherAssert.assertThat(
            "forgetting leaves nothing",
            store.locked().size() + store.counted(FailedLoginsConfig.defaults()).size(),
            new IsEqual<>(0)
        );
        store.fail("alice", "A", policy, origin);
        MatcherAssert.assertThat(
            "and the name counts as before",
            store.fail("alice", "B", policy, origin).fullLock(), new IsEqual<>(true)
        );
    }

    private static void loop(
        final AtomicBoolean running, final AtomicInteger errors, final AtomicInteger rounds,
        final Runnable step
    ) {
        while (running.get()) {
            try {
                step.run();
                rounds.incrementAndGet();
            } catch (final RuntimeException err) {
                errors.incrementAndGet();
                DbFailedLoginStoreIT.LAST.set(err);
            }
        }
    }
}
