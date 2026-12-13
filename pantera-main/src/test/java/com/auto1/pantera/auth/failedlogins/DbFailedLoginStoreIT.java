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
