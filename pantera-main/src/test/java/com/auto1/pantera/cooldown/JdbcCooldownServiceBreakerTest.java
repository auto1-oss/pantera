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
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ForkJoinPool;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Test;

/**
 * {@link JdbcCooldownService} says when it let a version through without
 * judging it: while its circuit breaker is open the result is allowed but
 * not evaluated, so a caller that must not serve an unchecked version can
 * refuse it. A verdict it really reached stays evaluated.
 *
 * @since 2.2.21
 */
final class JdbcCooldownServiceBreakerTest {

    /**
     * Placeholder data source: none of the paths under test reach JDBC.
     */
    private static final javax.sql.DataSource NULL_DS = new javax.sql.DataSource() {
        @Override public java.sql.Connection getConnection() { return null; }
        @Override public java.sql.Connection getConnection(final String user, final String pass) { return null; }
        @Override public java.io.PrintWriter getLogWriter() { return null; }
        @Override public void setLogWriter(final java.io.PrintWriter out) { }
        @Override public void setLoginTimeout(final int seconds) { }
        @Override public int getLoginTimeout() { return 0; }
        @Override public java.util.logging.Logger getParentLogger() { return null; }
        @Override public <T> T unwrap(final Class<T> iface) { return null; }
        @Override public boolean isWrapperFor(final Class<?> iface) { return false; }
    };

    @Test
    void openBreakerEvaluateIsUnchecked() {
        final CooldownResult res = JdbcCooldownServiceBreakerTest.service(
            JdbcCooldownServiceBreakerTest.open(), true
        ).evaluate(JdbcCooldownServiceBreakerTest.request(), new Dated()).join();
        MatcherAssert.assertThat("not blocked", res.blocked(), new IsEqual<>(false));
        MatcherAssert.assertThat("not evaluated", res.evaluated(), new IsEqual<>(false));
    }

    @Test
    void openBreakerKnownDateIsUnchecked() {
        final CooldownResult res = JdbcCooldownServiceBreakerTest.service(
            JdbcCooldownServiceBreakerTest.open(), true
        ).evaluateWithKnownDate(
            JdbcCooldownServiceBreakerTest.request(), Optional.of(Instant.now())
        ).join();
        MatcherAssert.assertThat("not blocked", res.blocked(), new IsEqual<>(false));
        MatcherAssert.assertThat("not evaluated", res.evaluated(), new IsEqual<>(false));
    }

    @Test
    void cooldownOffIsAnEvaluatedAllow() {
        final CooldownResult res = JdbcCooldownServiceBreakerTest.service(
            JdbcCooldownServiceBreakerTest.open(), false
        ).evaluate(JdbcCooldownServiceBreakerTest.request(), new Dated()).join();
        MatcherAssert.assertThat("not blocked", res.blocked(), new IsEqual<>(false));
        MatcherAssert.assertThat(
            "cooldown off is a verdict", res.evaluated(), new IsEqual<>(true)
        );
    }

    private static JdbcCooldownService service(
        final CooldownCircuitBreaker breaker, final boolean enabled
    ) {
        return new JdbcCooldownService(
            new CooldownSettings(enabled, Duration.ofDays(7)),
            new CooldownRepository(JdbcCooldownServiceBreakerTest.NULL_DS),
            ForkJoinPool.commonPool(), new CooldownCache(), breaker
        );
    }

    /**
     * A breaker that is open and stays open for the test.
     * @return Breaker
     */
    private static CooldownCircuitBreaker open() {
        final CooldownCircuitBreaker breaker =
            new CooldownCircuitBreaker(1, Duration.ofHours(1), 1);
        breaker.recordFailure();
        return breaker;
    }

    private static CooldownRequest request() {
        return new CooldownRequest(
            "terraform-proxy", "tf", "hashicorp/aws", "6.0.0", "alice", Instant.now()
        );
    }

    /**
     * Inspector that dates every version today.
     */
    private static final class Dated implements CooldownInspector {
        @Override
        public CompletableFuture<Optional<Instant>> releaseDate(
            final String artifact, final String version
        ) {
            return CompletableFuture.completedFuture(Optional.of(Instant.now()));
        }

        @Override
        public CompletableFuture<List<CooldownDependency>> dependencies(
            final String artifact, final String version
        ) {
            return CompletableFuture.completedFuture(List.of());
        }
    }
}
