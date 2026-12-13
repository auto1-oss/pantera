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
package com.auto1.pantera.cooldown;

import com.auto1.pantera.cooldown.api.CooldownDependency;
import com.auto1.pantera.cooldown.api.CooldownInspector;
import com.auto1.pantera.cooldown.api.CooldownRequest;
import com.auto1.pantera.cooldown.api.CooldownResult;
import com.auto1.pantera.cooldown.cache.CooldownCache;
import com.auto1.pantera.cooldown.config.CooldownCircuitBreaker;
import com.auto1.pantera.cooldown.config.CooldownSettings;
import com.auto1.pantera.publishdate.PublishDateRegistries;
import com.auto1.pantera.publishdate.PublishDateRegistry;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@link JdbcCooldownService} when it cannot check a version: a failed
 * evaluation, a failed release-date lookup and an open breaker are not a
 * verdict ({@link CooldownResult#unchecked()}); a version with no release
 * date at all is allowed; a block it decided but could not save still
 * blocks. Runs on a JDBC stand-in, no database.
 *
 * @since 2.2.21
 */
final class JdbcCooldownServiceCannotCheckTest {

    /**
     * Cooldown window.
     */
    private static final Duration WINDOW = Duration.ofDays(7);

    /**
     * Publish-date registry before the test.
     */
    private PublishDateRegistry before;

    @BeforeEach
    void keep() {
        this.before = PublishDateRegistries.instance();
    }

    @AfterEach
    void restore() {
        PublishDateRegistries.installDefault(this.before);
    }

    @Test
    void decidedBlockThatCannotBeSavedStillBlocks() {
        final Jdbc jdbc = new Jdbc(false, true);
        final JdbcCooldownService service = JdbcCooldownServiceCannotCheckTest.service(jdbc);
        final Instant released = Instant.now().minus(Duration.ofHours(1));
        final CooldownResult first = service.evaluate(
            JdbcCooldownServiceCannotCheckTest.request(), new Dated(released)
        ).join();
        MatcherAssert.assertThat("blocked", first.blocked(), new IsEqual<>(true));
        MatcherAssert.assertThat("a verdict", first.evaluated(), new IsEqual<>(true));
        MatcherAssert.assertThat(
            "until release + window",
            first.block().orElseThrow().blockedUntil(),
            new IsEqual<>(released.plus(JdbcCooldownServiceCannotCheckTest.WINDOW))
        );
        final CooldownResult again = service.evaluate(
            JdbcCooldownServiceCannotCheckTest.request(), new Dated(released)
        ).join();
        MatcherAssert.assertThat("still blocked", again.blocked(), new IsEqual<>(true));
        MatcherAssert.assertThat("insert asked again", jdbc.inserts.get(), new IsEqual<>(2));
    }

    @Test
    void duplicateBlockIsNotAFault() {
        // Another node inserted the same block first: the row exists, the
        // version is blocked, and the database did not fail.
        final JdbcCooldownService service = JdbcCooldownServiceCannotCheckTest.service(
            new Jdbc(false, true, "23505"), new CooldownCache(100, Duration.ofHours(24), null),
            new CooldownCircuitBreaker(1, Duration.ofHours(1), 1)
        );
        final CooldownResult first = service.evaluate(
            JdbcCooldownServiceCannotCheckTest.request(),
            new Dated(Instant.now().minus(Duration.ofHours(1)))
        ).join();
        MatcherAssert.assertThat("blocked", first.blocked(), new IsEqual<>(true));
        final CooldownResult next = service.evaluate(
            new CooldownRequest("npm-proxy", "npm", "other", "1.0.0", "alice", Instant.now()),
            new Dated(Instant.now().minus(Duration.ofDays(30)))
        ).join();
        MatcherAssert.assertThat(
            "the breaker stays closed", next.evaluated(), new IsEqual<>(true)
        );
    }

    @Test
    void failedInsertIsAFault() {
        final JdbcCooldownService service = JdbcCooldownServiceCannotCheckTest.service(
            new Jdbc(false, true), new CooldownCache(100, Duration.ofHours(24), null),
            new CooldownCircuitBreaker(1, Duration.ofHours(1), 1)
        );
        service.evaluate(
            JdbcCooldownServiceCannotCheckTest.request(),
            new Dated(Instant.now().minus(Duration.ofHours(1)))
        ).join();
        MatcherAssert.assertThat(
            service.evaluate(
                new CooldownRequest("npm-proxy", "npm", "other", "1.0.0", "alice", Instant.now()),
                new Dated(Instant.now().minus(Duration.ofDays(30)))
            ).join().evaluated(),
            new IsEqual<>(false)
        );
    }

    @Test
    void failedReleaseDateLookupIsNotAVerdict() {
        final CooldownResult res = JdbcCooldownServiceCannotCheckTest.service(
            new Jdbc(false, false)
        ).evaluate(JdbcCooldownServiceCannotCheckTest.request(), new Failing()).join();
        MatcherAssert.assertThat("not blocked", res.blocked(), new IsEqual<>(false));
        MatcherAssert.assertThat("not a verdict", res.evaluated(), new IsEqual<>(false));
    }

    @Test
    void failedLookupIsNotRememberedAsAllowed() {
        final JdbcCooldownService service = JdbcCooldownServiceCannotCheckTest.service(
            new Jdbc(false, true)
        );
        service.evaluate(JdbcCooldownServiceCannotCheckTest.request(), new Failing()).join();
        final CooldownResult res = service.evaluate(
            JdbcCooldownServiceCannotCheckTest.request(),
            new Dated(Instant.now().minus(Duration.ofHours(1)))
        ).join();
        MatcherAssert.assertThat(res.blocked(), new IsEqual<>(true));
    }

    @Test
    void failedPublishDateLookupIsNotAVerdict() {
        PublishDateRegistries.installDefault(
            (type, name, version) -> CompletableFuture.failedFuture(
                new IllegalStateException("publish dates unavailable")
            )
        );
        final CooldownResult res = JdbcCooldownServiceCannotCheckTest.service(
            new Jdbc(false, false)
        ).evaluateWithKnownDate(
            JdbcCooldownServiceCannotCheckTest.request(), Optional.empty()
        ).join();
        MatcherAssert.assertThat("not blocked", res.blocked(), new IsEqual<>(false));
        MatcherAssert.assertThat("not a verdict", res.evaluated(), new IsEqual<>(false));
    }

    @Test
    void noReleaseDateIsAllowed() {
        PublishDateRegistries.installDefault(
            (type, name, version) -> CompletableFuture.completedFuture(Optional.empty())
        );
        final CooldownResult res = JdbcCooldownServiceCannotCheckTest.service(
            new Jdbc(false, false)
        ).evaluate(JdbcCooldownServiceCannotCheckTest.request(), new Dated(null)).join();
        MatcherAssert.assertThat("not blocked", res.blocked(), new IsEqual<>(false));
        MatcherAssert.assertThat("a verdict", res.evaluated(), new IsEqual<>(true));
    }

    @Test
    void noReleaseDateIsRememberedBriefly() {
        PublishDateRegistries.installDefault(
            (type, name, version) -> CompletableFuture.completedFuture(Optional.empty())
        );
        final CooldownCache cache = new CooldownCache(100, Duration.ofHours(24), null);
        final CooldownRequest request = JdbcCooldownServiceCannotCheckTest.request();
        final CooldownResult res = JdbcCooldownServiceCannotCheckTest.service(
            new Jdbc(false, false), cache, JdbcCooldownServiceCannotCheckTest.closed()
        ).evaluate(request, new Dated(null)).join();
        MatcherAssert.assertThat("allowed", res.blocked(), new IsEqual<>(false));
        MatcherAssert.assertThat(
            "remembered for a minute at most",
            cache.expiresIn(request.repoName(), request.artifact(), request.version())
                .orElseThrow().compareTo(Duration.ofSeconds(60)) <= 0,
            new IsEqual<>(true)
        );
    }

    @Test
    void failedPublishDateLookupCountsAgainstTheBreaker() {
        PublishDateRegistries.installDefault(
            (type, name, version) -> CompletableFuture.failedFuture(
                new IllegalStateException("publish dates unavailable")
            )
        );
        final JdbcCooldownService service = JdbcCooldownServiceCannotCheckTest.service(
            new Jdbc(false, false), new CooldownCache(100, Duration.ofHours(24), null),
            new CooldownCircuitBreaker(1, Duration.ofHours(1), 1)
        );
        service.evaluateWithKnownDate(
            JdbcCooldownServiceCannotCheckTest.request(), Optional.empty()
        ).join();
        final CooldownResult res = service.evaluate(
            new CooldownRequest("npm-proxy", "npm", "other", "1.0.0", "alice", Instant.now()),
            new Dated(Instant.now().minus(Duration.ofDays(30)))
        ).join();
        MatcherAssert.assertThat(
            "the database failed: the breaker opened", res.evaluated(), new IsEqual<>(false)
        );
    }

    @Test
    void failedEvaluationIsNotAVerdict() {
        final CooldownResult res = JdbcCooldownServiceCannotCheckTest.service(
            new Jdbc(true, false)
        ).evaluate(
            JdbcCooldownServiceCannotCheckTest.request(),
            new Dated(Instant.now().minus(Duration.ofHours(1)))
        ).join();
        MatcherAssert.assertThat("not blocked", res.blocked(), new IsEqual<>(false));
        MatcherAssert.assertThat("not a verdict", res.evaluated(), new IsEqual<>(false));
    }

    @Test
    void failedKnownDateEvaluationIsNotAVerdict() {
        final CooldownResult res = JdbcCooldownServiceCannotCheckTest.service(
            new Jdbc(true, false)
        ).evaluateWithKnownDate(
            JdbcCooldownServiceCannotCheckTest.request(),
            Optional.of(Instant.now().minus(Duration.ofHours(1)))
        ).join();
        MatcherAssert.assertThat("not blocked", res.blocked(), new IsEqual<>(false));
        MatcherAssert.assertThat("not a verdict", res.evaluated(), new IsEqual<>(false));
    }

    @Test
    void windowIsTheOneInForce() {
        MatcherAssert.assertThat(
            JdbcCooldownServiceCannotCheckTest.service(new Jdbc(true, true))
                .window(JdbcCooldownServiceCannotCheckTest.request()),
            new IsEqual<>(JdbcCooldownServiceCannotCheckTest.WINDOW)
        );
    }

    private static JdbcCooldownService service(final Jdbc jdbc) {
        return JdbcCooldownServiceCannotCheckTest.service(
            jdbc, new CooldownCache(), JdbcCooldownServiceCannotCheckTest.closed()
        );
    }

    private static JdbcCooldownService service(
        final Jdbc jdbc, final CooldownCache cache, final CooldownCircuitBreaker breaker
    ) {
        return new JdbcCooldownService(
            new CooldownSettings(true, JdbcCooldownServiceCannotCheckTest.WINDOW),
            new CooldownRepository(jdbc.source()),
            ForkJoinPool.commonPool(), cache, breaker
        );
    }

    /**
     * A breaker that stays closed for the test.
     * @return Breaker
     */
    private static CooldownCircuitBreaker closed() {
        return new CooldownCircuitBreaker(1000, Duration.ofHours(1), 1);
    }

    private static CooldownRequest request() {
        return new CooldownRequest(
            "npm-proxy", "npm", "left-pad", "1.3.0", "alice", Instant.now()
        );
    }

    /**
     * JDBC stand-in: no block rows; queries and inserts fail on demand.
     */
    private static final class Jdbc {

        /**
         * Whether a query fails.
         */
        private final boolean queries;

        /**
         * Whether an insert fails.
         */
        private final boolean insertsFail;

        /**
         * Inserts asked for.
         */
        private final AtomicInteger inserts = new AtomicInteger();

        /**
         * SQL state of a failed insert, null for none.
         */
        private final String state;

        Jdbc(final boolean queries, final boolean inserts) {
            this(queries, inserts, null);
        }

        Jdbc(final boolean queries, final boolean inserts, final String state) {
            this.queries = queries;
            this.insertsFail = inserts;
            this.state = state;
        }

        DataSource source() {
            return (DataSource) Proxy.newProxyInstance(
                Jdbc.class.getClassLoader(), new Class<?>[]{DataSource.class},
                (proxy, method, args) -> {
                    final Object res;
                    if ("getConnection".equals(method.getName())) {
                        res = this.connection();
                    } else {
                        res = Jdbc.none(method.getReturnType());
                    }
                    return res;
                }
            );
        }

        private Connection connection() {
            return (Connection) Proxy.newProxyInstance(
                Jdbc.class.getClassLoader(), new Class<?>[]{Connection.class},
                (proxy, method, args) -> {
                    final Object res;
                    if (method.getName().startsWith("prepare")) {
                        res = this.statement((String) args[0]);
                    } else {
                        res = Jdbc.none(method.getReturnType());
                    }
                    return res;
                }
            );
        }

        private PreparedStatement statement(final String sql) {
            final boolean insert = sql.trim().toUpperCase(Locale.ROOT).startsWith("INSERT");
            return (PreparedStatement) Proxy.newProxyInstance(
                Jdbc.class.getClassLoader(), new Class<?>[]{PreparedStatement.class},
                (proxy, method, args) -> {
                    final Object res;
                    if ("executeQuery".equals(method.getName())) {
                        if (this.queries) {
                            throw new SQLException("database unavailable");
                        }
                        res = Jdbc.empty();
                    } else if ("executeUpdate".equals(method.getName())) {
                        if (insert) {
                            this.inserts.incrementAndGet();
                        }
                        if (insert && this.insertsFail) {
                            throw new SQLException("insert refused", this.state);
                        }
                        res = 1;
                    } else if ("getGeneratedKeys".equals(method.getName())) {
                        res = Jdbc.empty();
                    } else {
                        res = Jdbc.none(method.getReturnType());
                    }
                    return res;
                }
            );
        }

        private static ResultSet empty() {
            return (ResultSet) Proxy.newProxyInstance(
                Jdbc.class.getClassLoader(), new Class<?>[]{ResultSet.class},
                (proxy, method, args) -> Jdbc.none(method.getReturnType())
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

    /**
     * Inspector that knows one release date, or none.
     */
    private static final class Dated implements CooldownInspector {

        /**
         * Release date, null for none.
         */
        private final Instant date;

        Dated(final Instant date) {
            this.date = date;
        }

        @Override
        public CompletableFuture<Optional<Instant>> releaseDate(
            final String artifact, final String version
        ) {
            return CompletableFuture.completedFuture(Optional.ofNullable(this.date));
        }

        @Override
        public CompletableFuture<List<CooldownDependency>> dependencies(
            final String artifact, final String version
        ) {
            return CompletableFuture.completedFuture(List.of());
        }
    }

    /**
     * Inspector whose release-date lookup fails.
     */
    private static final class Failing implements CooldownInspector {

        @Override
        public CompletableFuture<Optional<Instant>> releaseDate(
            final String artifact, final String version
        ) {
            return CompletableFuture.failedFuture(new IllegalStateException("upstream down"));
        }

        @Override
        public CompletableFuture<List<CooldownDependency>> dependencies(
            final String artifact, final String version
        ) {
            return CompletableFuture.completedFuture(List.of());
        }
    }
}
