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
package com.auto1.pantera.publishdate;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.hamcrest.core.IsInstanceOf;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

/**
 * A publish date that could not be looked up is a failure the caller can
 * tell from "no date": a failed source fetch and a failed database read fail
 * with {@link PublishDateUnavailable}, and a failed fetch is remembered for a
 * minute as that failure. A source that answered without a date is "no
 * date". Runs on a JDBC stand-in, no database.
 *
 * @since 2.2.21
 */
final class DbPublishDateRegistryFailureTest {

    @Test
    void failedSourceFetchIsAFailureRememberedBriefly() {
        final AtomicInteger calls = new AtomicInteger();
        final DbPublishDateRegistry reg = new DbPublishDateRegistry(
            DbPublishDateRegistryFailureTest.empty(false),
            Map.of(
                "npm",
                DbPublishDateRegistryFailureTest.source(
                    () -> {
                        calls.incrementAndGet();
                        return CompletableFuture.failedFuture(new IllegalStateException("down"));
                    }
                )
            )
        );
        for (int idx = 0; idx < 2; idx += 1) {
            final ExecutionException err = Assertions.assertThrows(
                ExecutionException.class,
                () -> reg.publishDate("npm", "left-pad", "1.0.0").get()
            );
            MatcherAssert.assertThat(
                "lookup " + idx + " fails as unavailable",
                err.getCause(), new IsInstanceOf(PublishDateUnavailable.class)
            );
            MatcherAssert.assertThat(
                "lookup " + idx + ": the source failed, not the database",
                ((PublishDateUnavailable) err.getCause()).database(), new IsEqual<>(false)
            );
        }
        MatcherAssert.assertThat("the source is asked once", calls.get(), new IsEqual<>(1));
        final ExecutionException replayed = Assertions.assertThrows(
            ExecutionException.class,
            () -> reg.publishDate(
                "npm", "left-pad", "1.0.0", PublishDateRegistry.Mode.CACHE_ONLY
            ).get()
        );
        MatcherAssert.assertThat(
            "a cache-only lookup replays the source failure, not a database failure",
            ((PublishDateUnavailable) replayed.getCause()).database(), new IsEqual<>(false)
        );
    }

    @Test
    void sourceWithoutADateIsNoDate() throws Exception {
        final DbPublishDateRegistry reg = new DbPublishDateRegistry(
            DbPublishDateRegistryFailureTest.empty(false),
            Map.of(
                "npm",
                DbPublishDateRegistryFailureTest.source(
                    () -> CompletableFuture.completedFuture(Optional.empty())
                )
            )
        );
        MatcherAssert.assertThat(
            reg.publishDate("npm", "left-pad", "1.0.0").get(), new IsEqual<>(Optional.empty())
        );
    }

    @Test
    void failedDatabaseReadIsAFailure() {
        final DbPublishDateRegistry reg = new DbPublishDateRegistry(
            DbPublishDateRegistryFailureTest.empty(true),
            Map.of(
                "npm",
                DbPublishDateRegistryFailureTest.source(
                    () -> CompletableFuture.completedFuture(Optional.of(Instant.EPOCH))
                )
            )
        );
        for (final PublishDateRegistry.Mode mode : PublishDateRegistry.Mode.values()) {
            final ExecutionException err = Assertions.assertThrows(
                ExecutionException.class,
                () -> reg.publishDate("npm", "left-pad", "1.0.0", mode).get()
            );
            MatcherAssert.assertThat(
                mode + ": unavailable",
                err.getCause(), new IsInstanceOf(PublishDateUnavailable.class)
            );
            MatcherAssert.assertThat(
                mode + ": the database failed",
                ((PublishDateUnavailable) err.getCause()).database(), new IsEqual<>(true)
            );
        }
    }

    /**
     * Source of npm dates.
     * @param fetch What a fetch answers
     * @return Source
     */
    private static PublishDateSource source(
        final java.util.function.Supplier<CompletableFuture<Optional<Instant>>> fetch
    ) {
        return new PublishDateSource() {
            @Override
            public String repoType() {
                return "npm";
            }

            @Override
            public String sourceId() {
                return "test";
            }

            @Override
            public CompletableFuture<Optional<Instant>> fetch(final String name, final String ver) {
                return fetch.get();
            }
        };
    }

    /**
     * A database without rows, or one that cannot be reached.
     * @param down Whether every connection fails
     * @return Data source
     */
    private static DataSource empty(final boolean down) {
        return (DataSource) Proxy.newProxyInstance(
            DbPublishDateRegistryFailureTest.class.getClassLoader(),
            new Class<?>[]{DataSource.class},
            (proxy, method, args) -> {
                if ("getConnection".equals(method.getName())) {
                    if (down) {
                        throw new SQLException("database unavailable");
                    }
                    return DbPublishDateRegistryFailureTest.connection();
                }
                return DbPublishDateRegistryFailureTest.none(method.getReturnType());
            }
        );
    }

    private static Connection connection() {
        return (Connection) Proxy.newProxyInstance(
            DbPublishDateRegistryFailureTest.class.getClassLoader(),
            new Class<?>[]{Connection.class},
            (proxy, method, args) -> {
                final Object res;
                if (method.getName().startsWith("prepare")) {
                    res = DbPublishDateRegistryFailureTest.statement();
                } else {
                    res = DbPublishDateRegistryFailureTest.none(method.getReturnType());
                }
                return res;
            }
        );
    }

    private static PreparedStatement statement() {
        return (PreparedStatement) Proxy.newProxyInstance(
            DbPublishDateRegistryFailureTest.class.getClassLoader(),
            new Class<?>[]{PreparedStatement.class},
            (proxy, method, args) -> {
                final Object res;
                if ("executeQuery".equals(method.getName())) {
                    res = Proxy.newProxyInstance(
                        DbPublishDateRegistryFailureTest.class.getClassLoader(),
                        new Class<?>[]{ResultSet.class},
                        (rsp, rsm, rsa) -> DbPublishDateRegistryFailureTest.none(rsm.getReturnType())
                    );
                } else if ("executeUpdate".equals(method.getName())) {
                    res = 1;
                } else {
                    res = DbPublishDateRegistryFailureTest.none(method.getReturnType());
                }
                return res;
            }
        );
    }

    private static Object none(final Class<?> type) {
        final Object res;
        if (type == boolean.class) {
            res = false;
        } else if (type == int.class) {
            res = 0;
        } else if (type == long.class) {
            res = 0L;
        } else {
            res = null;
        }
        return res;
    }
}
